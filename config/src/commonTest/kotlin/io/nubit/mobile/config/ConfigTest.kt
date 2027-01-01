package io.nubit.mobile.config

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.nubit.mobile.core.ApiError
import io.nubit.mobile.core.Outcome
import io.nubit.mobile.core.errorOrNull
import io.nubit.mobile.network.sessionHttpClient
import io.nubit.mobile.session.SecureStore
import io.nubit.mobile.session.SessionManager
import io.nubit.mobile.session.TenantPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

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
private data class Settings(val ticketLineWidth: Int = 32, val blindCount: Boolean = false)

@OptIn(ExperimentalCoroutinesApi::class)
class ConfigTest {
    private val policy = TenantPolicy(setOf("example.app"))
    private val acme = policy.resolve("https://acme.example.app")!!
    private val globex = policy.resolve("https://globex.example.app")!!
    private val requests = mutableListOf<HttpRequestData>()

    /** What the server answers; null is a server that cannot be reached. */
    private var answer: String? = """
        {"settings":{"ticketLineWidth":48,"blindCount":true},"business":{"name":"Acme"},
         "telemetry":{"key":"phc_key","host":"https://eu.i.posthog.com","tenant":"acme"}}
    """.trimIndent()
    private val server = HttpClient(
        MockEngine { request ->
            requests += request
            answer?.let { respond(it, headers = headersOf(HttpHeaders.ContentType, "application/json")) }
                ?: respondError(HttpStatusCode.ServiceUnavailable)
        },
    )

    private fun TestScope.sessions(vararg cleaners: RuntimeConfigSource) =
        SessionManager(MemoryStore(), policy, cleaners.toList(), UnconfinedTestDispatcher(testScheduler))

    private fun config(text: String) = RuntimeConfig(Json.parseToJsonElement(text).jsonObject)

    @Test
    fun theConfigIsReadByPathAndAMissingKeyIsNotAnError() {
        val config = config("""{"settings":{"ticketLineWidth":48,"blindCount":true,"label":"Caja"},"flags":["a"]}""")

        assertEquals(48, config.int("settings.ticketLineWidth"))
        assertEquals("Caja", config.string("settings.label"))
        assertTrue(config.boolean("settings.blindCount"))
        assertEquals(Settings(48, true), config.decode("settings", Settings.serializer()))
        assertNull(config.int("settings.missing"))
        assertNull(config.string("settings.ticketLineWidth"))
        assertNull(config.string("flags.0"))
        assertTrue(config.boolean("nothing.here", default = true))
        assertNull(config.decode("flags", Settings.serializer()))
        assertNull(config.analytics())
        assertNull(RuntimeConfig.Empty.element("settings"))
    }

    @Test
    fun theLastAnswerIsThereWithoutConnection() = runTest {
        val store = MemoryStore()
        val sessions = sessions()
        val session = sessions.start(acme, "a1", "r1")
        val source = RuntimeConfigSource(sessionHttpClient(sessions, base = server), store)

        assertEquals(RuntimeConfig.Empty, source.restore(acme))
        val fresh = assertIs<Outcome.Success<RuntimeConfig>>(source.refresh(session)).value
        assertEquals(48, fresh.int("settings.ticketLineWidth"))
        assertEquals("https://acme.example.app/api/runtime-config", requests.single().url.toString())
        assertEquals("Bearer a1", requests.single().headers[HttpHeaders.Authorization])
        val analytics = fresh.analytics()!!
        assertEquals(listOf("posthog", "phc_key", "https://eu.i.posthog.com", "acme"), listOf(analytics.provider, analytics.key, analytics.host, analytics.tenant))

        // The app opens again, with no connection.
        answer = null
        val reopened = RuntimeConfigSource(sessionHttpClient(sessions, base = server), store)
        assertEquals(fresh, reopened.restore(acme))
        assertIs<ApiError.Http>(reopened.refresh(session).errorOrNull())
        assertEquals(fresh, reopened.config.value)
    }

    @Test
    fun oneCompanysConfigIsNeverAnothers() = runTest {
        val store = MemoryStore()
        val source = RuntimeConfigSource(HttpClient(MockEngine { respond("{}") }), store)
        val sessions = sessions(source)
        val first = sessions.start(acme, "a1", "r1")
        val client = sessionHttpClient(sessions, base = server)
        val live = RuntimeConfigSource(client, store)
        live.refresh(first)

        // Kept for acme: globex does not start with it.
        assertEquals(RuntimeConfig.Empty, RuntimeConfigSource(client, store).restore(globex))

        // Signing out erases it, through the session's cleaners.
        sessions.signOut()
        assertNull(store.read("runtime_config"))
        assertEquals(RuntimeConfig.Empty, RuntimeConfigSource(client, store).restore(acme))

        // An answer asked for with a session that is no longer the current one is not sent with the new one's token.
        val second = sessions.start(globex, "g1", "r1")
        requests.clear()
        live.refresh(first)
        assertEquals(listOf<String?>(null), requests.map { it.headers[HttpHeaders.Authorization] })
        assertEquals("https://acme.example.app/api/runtime-config", requests.single().url.toString())
        assertEquals("globex", second.tenant.origin.substringAfter("//").substringBefore("."))
    }

    private val app = InstalledApp("com.acme.app", "1.4.0", 140, platform = "android", deviceId = "d-1")

    private fun store(answer: String?) = HttpClient(
        MockEngine { request ->
            requests += request
            answer?.let { respond(it, headers = headersOf(HttpHeaders.ContentType, "application/json")) }
                ?: respondError(HttpStatusCode.BadGateway)
        },
    )

    private fun release(mandatory: Boolean) =
        """{"updateAvailable":true,"release":{"id":9,"version":"1.5.0","versionCode":150,"changelog":"Mejoras","mandatory":$mandatory,
           "sha256":"abc","size":1024,"downloadUrl":"https://apps.example.com/d/9"},"client":{"currentVersionCode":140}}"""

    @Test
    fun theStoreSaysWhetherThereIsSomethingNewerAndWhetherItIsMandatory() = runTest {
        val update = AppUpdate("1.5.0", 150, "Mejoras", "https://apps.example.com/d/9", "abc", 1024)

        assertEquals(AppControl.UpdateAvailable(update), AppStoreControl(store(release(false)), "https://apps.example.com/").check(app))
        assertEquals(
            "https://apps.example.com/api/v1/update-check/com.acme.app?currentVersion=1.4.0&currentVersionCode=140&channel=stable&platform=android&deviceId=d-1",
            requests.single().url.toString(),
        )
        assertNull(requests.single().headers[HttpHeaders.Authorization])
        assertEquals(AppControl.UpdateRequired(update), AppStoreControl(store(release(true)), "https://apps.example.com").check(app))
        assertEquals(
            AppControl.Ok,
            AppStoreControl(store("""{"updateAvailable":false,"reason":"no_published_release"}"""), "https://apps.example.com").check(app),
        )
        assertNull(AppStoreControl(store(null), "https://apps.example.com").check(app))
    }

    @Test
    fun theStoreCanCloseTheAppOnEveryPhone() = runTest {
        val closed = """"maintenance":{"enabled":true,"title":"Volvemos pronto","message":"A las 3"}"""
        val maintenance = AppControl.Maintenance("Volvemos pronto", "A las 3")

        // Whatever else the store says: nothing new, or an update waiting.
        assertEquals(maintenance, AppStoreControl(store("""{"updateAvailable":false,"reason":"no_published_release",$closed}"""), "https://apps.example.com").check(app))
        assertEquals(maintenance, AppStoreControl(store(release(true).dropLast(1) + ",$closed}"), "https://apps.example.com").check(app))
        assertEquals(AppControl.Maintenance(null, null), AppStoreControl(store("""{"maintenance":{"enabled":true}}"""), "https://apps.example.com").check(app))
        assertEquals(AppControl.Ok, AppStoreControl(store("""{"updateAvailable":false,"maintenance":{"enabled":false}}"""), "https://apps.example.com").check(app))
    }

    @Test
    fun onIosTheStoreAnswersWithWhatIsInTheAppStore() = runTest {
        val ios = InstalledApp("com.acme.app", "1.3.0", 11, platform = "ios")
        val answer = """{"updateAvailable":true,"release":{"version":"1.4.0","versionCode":14,"mandatory":true,"downloadUrl":"https://apps.apple.com/app/id123"}}"""

        val control = AppStoreControl(store(answer), "https://apps.example.com").check(ios)

        assertEquals(AppControl.UpdateRequired(AppUpdate("1.4.0", 14, downloadUrl = "https://apps.apple.com/app/id123")), control)
        assertEquals("ios", requests.single().url.parameters["platform"])
        assertEquals("11", requests.single().url.parameters["currentVersionCode"])
    }

    @Test
    fun theCompanysServerCanCloseTheAppOrAskForAMinimum() = runTest {
        var config = RuntimeConfig.Empty
        val control = RuntimeConfigControl { config }

        assertNull(control.check(app))
        config = config("""{"settings":{}}""")
        assertNull(control.check(app))
        config = config("""{"app":{}}""")
        assertEquals(AppControl.Ok, control.check(app))
        config = config("""{"app":{"minVersionCode":{"android":140,"ios":200}}}""")
        assertEquals(AppControl.Ok, control.check(app))
        assertEquals(AppControl.UpdateRequired(null), control.check(InstalledApp("com.acme.app", "1.4.0", 140, platform = "ios")))
        config = config("""{"app":{"minVersionCode":{"android":141},"maintenance":{"enabled":true,"title":"Volvemos pronto","message":"A las 3"}}}""")
        assertEquals(AppControl.Maintenance("Volvemos pronto", "A las 3"), control.check(app))
    }

    @Test
    fun theStrictestAnswerWinsAndNoAnswerLocksNobodyOut() = runTest {
        val answers = mutableListOf<AppControl?>(null, null)
        val sources = List(2) { index -> AppControlSource { answers[index] } }
        val gate = AppControlGate(app, sources + AppControlSource { error("A source of the app that breaks") }, MemoryStore())

        assertEquals(AppControl.Ok, gate.restore())
        assertEquals(AppControl.Ok, gate.refresh())

        val update = AppUpdate("1.5.0", 150)
        answers[0] = AppControl.UpdateAvailable(update)
        answers[1] = AppControl.Ok
        assertEquals(AppControl.UpdateAvailable(update), gate.refresh())

        answers[1] = AppControl.Maintenance(null, null)
        assertEquals(AppControl.Maintenance(null, null), gate.refresh())
        assertEquals(AppControl.Maintenance(null, null), gate.state.value)

        // A source that stops answering keeps what it said; the other one changes its mind.
        answers[0] = null
        answers[1] = AppControl.Ok
        assertEquals(AppControl.UpdateAvailable(update), gate.refresh())
    }

    @Test
    fun aRequiredUpdateIsNotAvoidedByGoingOffline() = runTest {
        val store = MemoryStore()
        var answer: AppControl? = AppControl.UpdateRequired(AppUpdate("1.5.0", 150))
        val sources = listOf(AppControlSource { answer })
        assertIs<AppControl.UpdateRequired>(AppControlGate(app, sources, store).refresh())

        // The app opens again with no connection.
        answer = null
        val reopened = AppControlGate(app, sources, store)
        assertEquals(AppControl.UpdateRequired(null), reopened.restore())
        assertEquals(AppControl.UpdateRequired(null), reopened.refresh())

        // Once updated, what was kept for the old version says nothing.
        val updated = InstalledApp("com.acme.app", "1.5.0", 150, platform = "android")
        assertEquals(AppControl.Ok, AppControlGate(updated, sources, store).restore())

        // And the server can take it back.
        answer = AppControl.Ok
        assertEquals(AppControl.Ok, reopened.refresh())
        assertEquals(AppControl.Ok, AppControlGate(app, sources, store).restore())
    }

    @Test
    fun aMaintenanceIsNotRemembered() = runTest {
        val store = MemoryStore()
        var answer: AppControl? = AppControl.Maintenance("Volvemos pronto", null)
        val sources = listOf(AppControlSource { answer })
        assertIs<AppControl.Maintenance>(AppControlGate(app, sources, store).refresh())

        answer = null
        assertEquals(AppControl.Ok, AppControlGate(app, sources, store).restore())
    }
}
