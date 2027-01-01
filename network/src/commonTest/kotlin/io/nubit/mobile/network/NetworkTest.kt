package io.nubit.mobile.network

import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.header
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import io.nubit.mobile.telemetry.RecordingTracer
import io.nubit.mobile.telemetry.FinishedSpan
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.nubit.mobile.core.ApiError
import io.nubit.mobile.core.ApiErrorDecoder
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
    fun aServerThatSaysWhenToComeBackIsHeard() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val busy = sessionHttpClient(
            sessions,
            base = server {
                respond("""{"detail":"Request in progress"}""", HttpStatusCode.Conflict, headersOf(HttpHeaders.RetryAfter, "1"))
            },
        )
        val taken = sessionHttpClient(sessions, base = server { respond("""{"detail":"Taken"}""", HttpStatusCode.Conflict) })

        assertEquals(ApiError.Http(409, "Request in progress", retryAfterSeconds = 1), apiCall<Item> { busy.post("api/items") }.errorOrNull())
        assertEquals(ApiError.Http(409, "Taken"), apiCall<Item> { taken.post("api/items") }.errorOrNull())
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
    fun anotherBackendRenewsItsOwnWay() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val identity = TokenRenewer { client, session, refreshToken ->
            assertEquals(acme, session.tenant)
            val answer = client.post("https://id.example.com/token") { setBody("refresh_token=$refreshToken") }
            if (answer.status == HttpStatusCode.OK) TokenRefresh.Renewed("a2", "r2") else TokenRefresh.Refused
        }
        val client = sessionHttpClient(
            sessions,
            renewer = identity,
            base = server {
                delay(10)
                when {
                    it.url.host == "id.example.com" -> {
                        assertNull(it.token)
                        assertNull(it.headers["X-Branch-Id"])
                        assertEquals("refresh_token=r1", it.body.toByteArray().decodeToString())
                        respond("{}")
                    }
                    it.token == "Bearer a2" -> respond("""{"id":1}""")
                    else -> respond("", HttpStatusCode.Unauthorized)
                }
            },
        )

        val answers = List(5) { async { apiCall<Item> { client.get("api/items/1") } } }.awaitAll()

        assertEquals(List(5) { Outcome.Success(Item(1)) }, answers)
        assertEquals(1, requests.count { it.url.host == "id.example.com" })
        assertEquals(0, renewals)
        assertEquals("r2", sessions.current?.refreshToken)
    }

    @Test
    fun aRenewerThatFailsDoesNotEndTheSession() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        var answer: () -> TokenRefresh = { error("the app's renewer broke") }
        val client = sessionHttpClient(
            sessions,
            renewer = TokenRenewer { _, _, _ -> answer() },
            base = server { respond("", HttpStatusCode.Unauthorized) },
        )

        assertEquals(ApiError.Offline, apiCall<Item> { client.get("api/items/1") }.errorOrNull())
        assertEquals("r1", sessions.current?.refreshToken)

        answer = { TokenRefresh.Refused }
        assertIs<ApiError.Unauthorized>(apiCall<Item> { client.get("api/items/1") }.errorOrNull())
        assertEquals(SessionState.SignedOut(EndReason.Expired), sessions.state.value)
    }

    @Test
    fun withoutARenewerThe401EndsTheSession() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val client = sessionHttpClient(sessions, renewer = null, base = server { respond("", HttpStatusCode.Unauthorized) })

        apiCall<Item> { client.get("api/items/1") }

        assertEquals(1, requests.size)
        assertEquals(SessionState.SignedOut(EndReason.Expired), sessions.state.value)
    }

    @Test
    fun anotherBackendsErrorsAreReadItsOwnWay() = runTest {
        val client = server { respond("Ya registrado", HttpStatusCode.Conflict) }
        val plainText = ApiErrorDecoder { status, body ->
            if (status == 409) ApiError.Invalid(body, emptyList()) else ApiError.fromResponse(status, body)
        }

        val refused = apiCall<Item>(plainText) { client.get("https://acme.lency.app/api/items") }
        val broken = apiCall<Item>({ _, _ -> error("the app's decoder broke") }) { client.get("https://acme.lency.app/api/items") }

        assertEquals(ApiError.Invalid("Ya registrado", emptyList()), refused.errorOrNull())
        assertIs<ApiError.Unexpected>(broken.errorOrNull())
        assertEquals(ApiError.Http(409, null), apiCall<Item> { client.get("https://acme.lency.app/api/items") }.errorOrNull())
    }

    @Test
    fun everyRequestToTheTenantHasItsOwnIdAndItsSpan() = runTest {
        val spans = mutableListOf<FinishedSpan>()
        val sessions = manager()
        sessions.start(acme, "the-session-token", "r1")
        val client = sessionHttpClient(
            sessions,
            base = server { if (it.url.encodedPath.endsWith("/9")) respondError(HttpStatusCode.BadGateway) else respond("{}") },
            tracer = RecordingTracer({ spans += it }),
            userAgent = "Lency/1.4.0 (android)",
        )

        client.get("api/sales/4512/lines?customer=44556677")
        client.get("api/sales/9") { header(REQUEST_ID_HEADER, "from-the-app") }

        val ids = requests.map { it.headers[REQUEST_ID_HEADER] }
        assertTrue(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}").matches(ids[0]!!))
        assertEquals("from-the-app", ids[1])
        assertEquals(spans.map { it.context.traceparent }, requests.map { it.headers[TRACEPARENT_HEADER] })
        assertEquals(setOf("Lency/1.4.0 (android)"), requests.map { it.headers[HttpHeaders.UserAgent] }.toSet())
        assertEquals(listOf("HTTP GET", "HTTP GET"), spans.map { it.name })
        assertEquals(
            mapOf<String, Any>(
                "http.request.method" to "GET",
                "url.path" to "/api/sales/{id}/lines",
                "server.address" to "acme.lency.app",
                "nubit.request.id" to ids[0]!!,
                "http.response.status_code" to 200,
            ),
            spans[0].attributes,
        )
        assertEquals(listOf(false, true), spans.map { it.failed })
        assertTrue(spans.none { span -> span.attributes.values.any { "the-session-token" in it.toString() || "44556677" in it.toString() } })
    }

    @Test
    fun nothingOfTheTraceGoesToAnotherServer() = runTest {
        val spans = mutableListOf<FinishedSpan>()
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val client = sessionHttpClient(sessions, base = server { respond("{}") }, tracer = RecordingTracer({ spans += it }), userAgent = "Lency")

        client.get("https://maps.example.com/geocode")
        client.get("api/items")

        assertEquals(listOf(null, spans.single().context.traceparent), requests.map { it.headers[TRACEPARENT_HEADER] })
        assertNull(requests[0].headers[REQUEST_ID_HEADER])
        assertNotEquals("Lency", requests[0].headers[HttpHeaders.UserAgent])
    }

    @Test
    fun aRenewedRequestIsOneSpanAndOneId() = runTest {
        val spans = mutableListOf<FinishedSpan>()
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val client = sessionHttpClient(
            sessions,
            base = server {
                when {
                    it.url.encodedPath == "/api/auth/refresh" -> respond("""{"token":"a2","refreshToken":"r2"}""")
                    it.token == "Bearer a1" -> respondError(HttpStatusCode.Unauthorized)
                    else -> respond("{}")
                }
            },
            tracer = RecordingTracer({ spans += it }),
        )

        client.get("api/items")

        val sent = requests.filter { it.url.encodedPath == "/api/items" }
        assertEquals(listOf("Bearer a1", "Bearer a2"), sent.map { it.token })
        assertEquals(1, sent.map { it.headers[REQUEST_ID_HEADER] }.toSet().size)
        assertEquals(true, spans.single().attributes["nubit.session.renewed"])
        assertEquals(200, spans.single().attributes["http.response.status_code"])
        // The renewal goes without the session's client: it is not traced and carries no id.
        assertNull(requests.single { it.url.encodedPath == "/api/auth/refresh" }.headers[TRACEPARENT_HEADER])
    }

    @Test
    fun withoutATracerARequestStillHasItsId() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        val client = sessionHttpClient(sessions, base = server { respond("{}") })

        client.get("api/items")

        assertNotNull(requests.single().headers[REQUEST_ID_HEADER])
        assertNull(requests.single().headers[TRACEPARENT_HEADER])
    }

    @Test
    fun theOutboxIsAskedAgainOnlyWhenTheNetworkComesBack() = runTest {
        val state = MutableStateFlow(true)
        val connectivity = object : Connectivity {
            override val online = state
        }
        var asked = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { connectivity.whenBack { asked++ } }

        assertEquals(0, asked)
        state.value = false
        assertEquals(0, asked)
        state.value = true
        assertEquals(1, asked)
        state.value = false
        state.value = true
        assertEquals(2, asked)
        assertTrue(Connectivity.Unknown.online.value)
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
    fun aSignInCarriesWhatThePhoneAttestsForANewNonce() = runTest {
        val sessions = manager()
        var nonces = 0
        val backend = server {
            when (it.url.encodedPath) {
                "/api/auth/attestation/nonce" -> respond("""{"nonce":"n-${++nonces}"}""")
                else -> respond("""{"token":"a1","refreshToken":"r1"}""")
            }
        }
        val contract = AuthContract(noncePath = "api/auth/attestation/nonce")
        suspend fun loginBody(with: AuthContract = contract, attestor: DeviceAttestor?): String {
            requests.clear()
            Authenticator(sessions, with, backend, attestor = attestor).signIn(acme, "ana", "secret")
            return requests.last().body.toByteArray().decodeToString()
        }

        assertEquals(
            """{"username":"ana","password":"secret","attestation":{"nonce":"n-1","platform":"android","statement":"chain-for-n-1"}}"""
                .replace("android", platformClientType),
            loginBody { "chain-for-$it" },
        )
        assertEquals(listOf("/api/auth/attestation/nonce", "/api/auth/login"), requests.map { it.url.encodedPath })
        // Each sign-in asks for its own nonce.
        assertTrue("n-2" in loginBody { "chain-for-$it" })

        // A phone that cannot attest, or an attestor that breaks, signs in without: the server decides.
        val plain = """{"username":"ana","password":"secret"}"""
        assertEquals(plain, loginBody { null })
        assertEquals(plain, loginBody { error("No hardware key") })
        assertIs<SessionState.SignedIn>(sessions.state.value)
        // No attestor, or a backend that asks for none: nothing is asked.
        assertEquals(plain, loginBody(attestor = null))
        assertEquals(1, requests.size)
        assertEquals(plain, loginBody(AuthContract()) { "chain" })
        assertEquals(1, requests.size)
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
