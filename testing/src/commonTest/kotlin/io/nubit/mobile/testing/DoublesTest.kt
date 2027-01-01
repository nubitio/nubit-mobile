package io.nubit.mobile.testing

import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.nubit.mobile.core.ApiError
import io.nubit.mobile.core.Outcome
import io.nubit.mobile.core.errorOrNull
import io.nubit.mobile.network.Authenticator
import io.nubit.mobile.network.apiCall
import io.nubit.mobile.network.sessionHttpClient
import io.nubit.mobile.session.SessionManager
import io.nubit.mobile.session.SessionState
import io.nubit.mobile.session.TenantPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class DoublesTest {
    private val policy = TenantPolicy(setOf("example.app"))
    private val acme = policy.resolve("https://acme.example.app")!!

    @Test
    fun anAppSignsInAndAsksWithoutAServer() = runTest {
        val backend = FakeBackend {
            when (it.url.encodedPath) {
                "/api/auth/login" ->
                    if ("right" in it.text()) json("""{"token":"a1","refreshToken":"r1"}""") else json("{}", HttpStatusCode.Unauthorized)
                else -> json("""{"id":7}""")
            }
        }
        val sessions = SessionManager(MemorySecureStore(), policy, io = UnconfinedTestDispatcher(testScheduler))
        sessions.restore()
        val authenticator = Authenticator(sessions, base = backend.client)
        val client = sessionHttpClient(sessions, base = backend.client)

        assertIs<ApiError.Unauthorized>(authenticator.signIn(acme, "ana", "wrong").errorOrNull())
        assertIs<SessionState.SignedOut>(sessions.state.value)
        assertIs<Outcome.Success<*>>(authenticator.signIn(acme, "ana", "right"))

        val item = apiCall<JsonObject> { client.get("api/items/7") }
        assertEquals(Outcome.Success(JsonObject(mapOf("id" to JsonPrimitive(7)))), item)
        assertEquals("Bearer a1", backend.requests.last().headers[HttpHeaders.Authorization])
        assertEquals(3, backend.requests.size)
    }

    @Test
    fun theSessionIsFoundAgainInTheSameStore() = runTest {
        val store = MemorySecureStore()
        SessionManager(store, policy, io = UnconfinedTestDispatcher(testScheduler)).start(acme, "a1", "r1")

        val reopened = SessionManager(store, policy, io = UnconfinedTestDispatcher(testScheduler))
        reopened.restore()

        assertEquals("a1", reopened.current?.accessToken)
    }

    @Test
    fun theClockMovesOnlyWhenTold() {
        val clock = MutableClock()
        val start = clock.now()

        assertEquals(start, clock.now())
        clock.advance(5.minutes)
        assertEquals(start + 5.minutes, clock.now())
    }

    @Test
    fun theCipherIsTheRealOne() {
        val cipher = memoryOutboxCipher()
        val sealed = cipher.seal("secret", "k1/body")

        assertNotEquals("secret", sealed)
        assertEquals("secret", cipher.open(sealed, "k1/body"))
    }
}
