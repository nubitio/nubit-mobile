package io.nubit.mobile.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.nubit.mobile.core.ApiError
import io.nubit.mobile.core.Outcome
import io.nubit.mobile.core.errorOrNull
import io.nubit.mobile.network.sessionHttpClient
import io.nubit.mobile.session.SecureStore
import io.nubit.mobile.session.SessionManager
import io.nubit.mobile.session.TenantPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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

@OptIn(ExperimentalCoroutinesApi::class)
class PushTest {
    private class Sent(val method: String, val url: String, val token: String?, val body: String)

    private val policy = TenantPolicy(setOf("example.app"))
    private val acme = policy.resolve("https://acme.example.app")!!
    private val sent = mutableListOf<Sent>()
    private var down = false
    private val server = HttpClient(
        MockEngine { request ->
            if (down) return@MockEngine respondError(HttpStatusCode.ServiceUnavailable)
            sent += Sent(request.method.value, request.url.toString(), request.headers[HttpHeaders.Authorization], request.body.toByteArray().decodeToString())
            respond("", HttpStatusCode.NoContent)
        },
    )

    @Test
    fun thePhoneIsRegisteredOncePerSessionAndToken() = runTest {
        val store = MemoryStore()
        val registrar = PushRegistrar(HttpClient(MockEngine { respond("") }), store, "android", "pe.nubit.app")
        val sessions = SessionManager(MemoryStore(), policy, listOf(registrar), UnconfinedTestDispatcher(testScheduler))
        val live = PushRegistrar(sessionHttpClient(sessions, base = server), store, "android", "pe.nubit.app")
        val ana = sessions.start(acme, "a1", "r1")

        assertEquals(Outcome.Success(true), live.register(ana, PushToken("t-1", "fcm")))
        assertEquals(Outcome.Success(false), live.register(ana, PushToken("t-1", "fcm")))
        assertEquals(Outcome.Success(true), live.register(ana, PushToken("t-2", "fcm")))

        assertEquals(listOf("POST", "POST"), sent.map { it.method })
        assertEquals(setOf("https://acme.example.app/api/push-devices"), sent.map { it.url }.toSet())
        assertEquals(setOf<String?>("Bearer a1"), sent.map { it.token }.toSet())
        val bodies = sent.map { Json.parseToJsonElement(it.body).jsonObject }
        assertEquals(listOf("t-1", "t-2"), bodies.map { it.getValue("token").jsonPrimitive.content })
        assertEquals("""{"provider":"fcm","platform":"android","app":"pe.nubit.app"}""", kotlinx.serialization.json.JsonObject(bodies[0] - "installationId" - "token").toString())
        val installation = bodies.map { it.getValue("installationId").jsonPrimitive.content }.toSet().single()

        // Someone else signs in on the same phone: the same installation, registered again for them.
        sessions.signOut()
        val luis = sessions.start(acme, "b1", "r2")
        assertEquals(Outcome.Success(true), live.register(luis, PushToken("t-2", "fcm")))
        assertEquals("Bearer b1", sent.last().token)
        assertEquals(installation, Json.parseToJsonElement(sent.last().body).jsonObject.getValue("installationId").jsonPrimitive.content)
    }

    @Test
    fun whatTheServerDidNotHearIsAskedAgain() = runTest {
        val sessions = SessionManager(MemoryStore(), policy, io = UnconfinedTestDispatcher(testScheduler))
        val registrar = PushRegistrar(sessionHttpClient(sessions, base = server), MemoryStore(), "ios", "pe.nubit.app")
        val session = sessions.start(acme, "a1", "r1")

        down = true
        assertIs<ApiError.Http>(registrar.register(session, PushToken("t-1", "apns")).errorOrNull())
        down = false
        assertEquals(Outcome.Success(true), registrar.register(session, PushToken("t-1", "apns")))
    }

    @Test
    fun beforeSigningOutThePhoneIsTakenOffTheServer() = runTest {
        val sessions = SessionManager(MemoryStore(), policy, io = UnconfinedTestDispatcher(testScheduler))
        val registrar = PushRegistrar(sessionHttpClient(sessions, base = server), MemoryStore(), "android", "pe.nubit.app")
        val session = sessions.start(acme, "a1", "r1")

        // Never registered: there is nothing to take off.
        assertEquals(Outcome.Success(Unit), registrar.unregister(session))
        assertTrue(sent.isEmpty())

        registrar.register(session, PushToken("t-1", "fcm"))
        val installation = Json.parseToJsonElement(sent.single().body).jsonObject.getValue("installationId").jsonPrimitive.content
        assertEquals(Outcome.Success(Unit), registrar.unregister(session))
        assertEquals("DELETE" to "https://acme.example.app/api/push-devices/$installation", sent.last().method to sent.last().url)

        // Off the server: the same token registers again.
        assertEquals(Outcome.Success(true), registrar.register(session, PushToken("t-1", "fcm")))
    }

    @Test
    fun aNotificationOpensWhatItsLinkSays() {
        assertEquals("lency://sales/12", PushMessage(mapOf("link" to "lency://sales/12", "title" to "Venta")).link)
        assertNull(PushMessage(mapOf("title" to "Hola")).link)
        assertNull(PushMessage(mapOf("link" to " ")).link)
        assertFalse("t-1" in PushToken("t-1", "fcm").toString())
    }
}
