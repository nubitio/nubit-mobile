package io.nubit.mobile.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.nubit.mobile.core.ApiError
import io.nubit.mobile.core.Outcome
import io.nubit.mobile.core.errorOrNull
import io.nubit.mobile.core.getOrNull
import io.nubit.mobile.session.EndReason
import io.nubit.mobile.session.SecureStore
import io.nubit.mobile.session.SessionManager
import io.nubit.mobile.session.SessionState
import io.nubit.mobile.session.TenantPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.Serializable

private class MemoryStore : SecureStore {
    val values = mutableMapOf<String, String>()

    override fun read(key: String): String? = values[key]

    override fun write(key: String, value: String) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }
}

@Serializable
private data class Item(val id: Int)

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkTest {
    private val policy = TenantPolicy(setOf("lency.app"))
    private val acme = policy.resolve("https://acme.lency.app")!!
    private val other = policy.resolve("https://other.lency.app")!!
    private val requests = mutableListOf<HttpRequestData>()

    private fun TestScope.manager() =
        SessionManager(MemoryStore(), policy, io = UnconfinedTestDispatcher(testScheduler))

    private fun server(answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        HttpClient(MockEngine { requests += it; answer(it) })

    private val HttpRequestData.token get() = headers[HttpHeaders.Authorization]
    private val renewals get() = requests.count { it.url.encodedPath == "/api/auth/refresh" }

    @Test
    fun requestsGoToTheTenantWithTheSession() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1", branchId = "7")
        val client = sessionHttpClient(sessions, base = server { respond("""{"id":3,"new":true}""") })

        assertEquals(Outcome.Success(Item(3)), apiCall<Item> { client.get("api/items/3") })

        val sent = requests.single()
        assertEquals("https://acme.lency.app/api/items/3", sent.url.toString())
        assertEquals("Bearer a1", sent.token)
        assertEquals("7", sent.headers["X-Branch-Id"])
        assertTrue(sent.headers["X-Client-Type"] in setOf("android", "ios"))
    }

    @Test
    fun theTokenNeverGoesToAnotherServer() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1", branchId = "7")
        val client = sessionHttpClient(sessions, base = server { respond("", HttpStatusCode.Unauthorized) })

        client.get("https://files.example.com/logo.png")
        client.get("http://acme.lency.app/api/items")

        assertEquals(2, requests.size)
        requests.forEach {
            assertNull(it.token)
            assertNull(it.headers["X-Branch-Id"])
        }
        assertEquals("a1", sessions.current?.accessToken)
    }

    @Test
    fun manyRequestsRenewTheTokenOnce() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val client = sessionHttpClient(
            sessions,
            base = server {
                delay(10)
                when {
                    it.url.encodedPath == "/api/auth/refresh" -> {
                        assertNull(it.token)
                        assertEquals("""{"refreshToken":"r1"}""", it.body.toByteArray().decodeToString())
                        respond("""{"token":"a2","refreshToken":"r2"}""")
                    }
                    it.token == "Bearer a2" -> respond("""{"id":1}""")
                    else -> respond("", HttpStatusCode.Unauthorized)
                }
            },
        )

        val answers = List(5) { async { apiCall<Item> { client.get("api/items/1") } } }.awaitAll()

        assertEquals(List(5) { Outcome.Success(Item(1)) }, answers)
        assertEquals(1, renewals)
        assertEquals("r2", sessions.current?.refreshToken)
    }

    @Test
    fun withoutConnectionTheUserStaysSignedIn() = runTest {
        for (down in listOf<suspend MockRequestHandleScope.() -> HttpResponseData>(
            { throw IOException("no route") },
            { respond("", HttpStatusCode.ServiceUnavailable) },
            { respond("<html>captive portal</html>") },
        )) {
            val sessions = manager()
            sessions.start(acme, "a1", "r1")
            val client = sessionHttpClient(
                sessions,
                base = server {
                    if (it.url.encodedPath == "/api/auth/refresh") down() else respond("", HttpStatusCode.Unauthorized)
                },
            )

            assertEquals(ApiError.Offline, apiCall<Item> { client.get("api/items/1") }.errorOrNull())
            assertEquals("r1", sessions.current?.refreshToken)
        }
    }

    @Test
    fun onlyARefusalIsARefusal() = runTest {
        suspend fun refresh(status: HttpStatusCode, body: String = "") =
            server { respond(body, status) }.refreshTokens("https://acme.lency.app/api/auth/refresh", "r1", "android")

        listOf(400, 401, 403).forEach { assertEquals(TokenRefresh.Refused, refresh(HttpStatusCode.fromValue(it))) }
        listOf(404, 429, 500, 503).forEach { assertIs<TokenRefresh.Unavailable>(refresh(HttpStatusCode.fromValue(it))) }
        assertIs<TokenRefresh.Unavailable>(refresh(HttpStatusCode.OK, """{"token":""}"""))
        val renewed = assertIs<TokenRefresh.Renewed>(refresh(HttpStatusCode.OK, """{"token":"a2","refreshToken":""}"""))
        assertEquals("a2", renewed.accessToken)
        assertNull(renewed.refreshToken)
        assertTrue(requests.all { it.headers["X-Client-Type"] == "android" })
    }

    @Test
    fun aRefusedRenewalEndsTheSession() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val client = sessionHttpClient(sessions, base = server { respond("", HttpStatusCode.Unauthorized) })

        assertIs<ApiError.Unauthorized>(apiCall<Item> { client.get("api/items/1") }.errorOrNull())
        assertEquals(SessionState.SignedOut(EndReason.Expired), sessions.state.value)
        assertEquals(2, requests.size)

        assertIs<ApiError.Unauthorized>(apiCall<Item> { client.get("api/items/1") }.errorOrNull())
        assertEquals(2, requests.size)
    }

    @Test
    fun aBackendThatDoesNotRenewEndsOnThe401() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1")
        val lency = AuthContract(loginPath = "api/auth", refreshPath = null, logoutPath = null)
        val client = sessionHttpClient(sessions, lency, server { respond("", HttpStatusCode.Unauthorized) })

        apiCall<Item> { client.get("api/items/1") }

        assertEquals(1, requests.size)
        assertNull(sessions.current)
    }

    @Test
    fun anAnswerForTheCompanyLeftBehindIsNotDelivered() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val client = sessionHttpClient(
            sessions,
            base = server {
                sessions.start(other, "b1", "s1")
                respond("""{"id":1}""")
            },
        )

        assertNull(apiCall<Item> { client.get("api/items/1") }.getOrNull())
        assertEquals("b1", sessions.current?.accessToken)
    }

    @Test
    fun signingInStartsTheSession() = runTest {
        val sessions = manager()
        val authenticator = Authenticator(
            sessions,
            base = server {
                respond("""{"token":"a1","refreshToken":"r1","user":{"userId":1,"permissions":["sales.view"]},"branch":{"id":7}}""")
            },
        )

        val session = authenticator.signIn(acme, "ana", "clave").getOrNull()!!

        assertEquals("https://acme.lency.app/api/auth/login", requests.single().url.toString())
        assertEquals("""{"username":"ana","password":"clave"}""", requests.single().body.toByteArray().decodeToString())
        assertEquals("7", session.branchId)
        assertTrue(session.permissions.can("sales.view") && !session.permissions.can("sales.void"))
        assertEquals(session.id, sessions.current?.id)
    }

    @Test
    fun wrongCredentialsStartNothing() = runTest {
        val sessions = manager()
        sessions.restore()
        val authenticator = Authenticator(
            sessions,
            base = server { respond("""{"detail":"Credenciales inválidas"}""", HttpStatusCode.Unauthorized) },
        )

        assertEquals(ApiError.Unauthorized("Credenciales inválidas"), authenticator.signIn(acme, "ana", "x").errorOrNull())
        assertEquals(SessionState.SignedOut(), sessions.state.value)
    }

    @Test
    fun signingOutOfflineReachesTheServerLater() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        var online = false
        val authenticator = Authenticator(
            sessions,
            base = server { if (online) respond("", HttpStatusCode.NoContent) else throw IOException("no route") },
        )

        authenticator.signOut()
        assertNull(sessions.current)
        online = true
        authenticator.flushLogouts()
        authenticator.flushLogouts()

        assertEquals(List(2) { "/api/auth/logout" }, requests.map { it.url.encodedPath })
    }

    @Test
    fun aPostIsSentAgainWithItsBody() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val bodies = mutableListOf<String>()
        val client = sessionHttpClient(
            sessions,
            base = server {
                if (it.url.encodedPath == "/api/auth/refresh") return@server respond("""{"token":"a2"}""")
                bodies += it.body.toByteArray().decodeToString()
                respond("", if (it.token == "Bearer a2") HttpStatusCode.Created else HttpStatusCode.Unauthorized)
            },
        )

        assertEquals(Outcome.Success(Unit), apiCall<Unit> { client.post("api/items") { jsonBody(Item(9)) } })
        assertEquals(List(2) { """{"id":9}""" }, bodies)
    }
}
