package io.nubit.mobile.session

import io.nubit.mobile.core.Permissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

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
class SessionTest {
    private val policy = TenantPolicy(setOf("lency.app", "nubit.site"))
    private val acme = policy.resolve("https://acme.lency.app")!!
    private val other = policy.resolve("https://other.lency.app")!!
    private val store = MemoryStore()
    private var cleaned = 0

    private fun TestScope.manager(cleaners: List<UserDataCleaner> = listOf(UserDataCleaner { cleaned++ })) =
        SessionManager(store, policy, cleaners, UnconfinedTestDispatcher(testScheduler))

    @Test
    fun onlyOurServersAreTenants() {
        assertEquals("https://acme.lency.app", policy.resolve(" HTTPS://Acme.lency.app:443/ ")?.origin)
        assertEquals("https://acme.lency.app", policy.fromSlug("Acme")?.origin)
        listOf(
            "http://acme.lency.app",
            "https://lency.app",
            "https://evillency.app",
            "https://acme.lency.app.evil.com",
            "https://acme.lency.app@evil.com",
            "https://evil.com/.lency.app",
            "https://evil.com#.lency.app",
            "https://acme.lency.app:8443",
            "https://acme.lency.app/api",
            "https://-a.lency.app",
            "",
        ).forEach { assertNull(policy.resolve(it), it) }
        assertNull(policy.fromSlug("evil.com/"))
        val debug = TenantPolicy(setOf("lency.app"), setOf("http://10.0.2.2:8000"))
        assertEquals("http://10.0.2.2:8000", debug.resolve("http://10.0.2.2:8000/")?.origin)
    }

    @Test
    fun aSessionSurvivesTheAppClosing() = runTest {
        val session = manager().start(acme, "a1", "r1", "7", Permissions.of(listOf("sales.view")))

        val reopened = manager()
        assertIs<SessionState.Loading>(reopened.state.value)
        reopened.restore()

        val restored = assertNotNull(reopened.current)
        assertEquals(session.id, restored.id)
        assertEquals(acme, restored.tenant)
        assertEquals("a1", restored.accessToken)
        assertEquals("r1", restored.refreshToken)
        assertEquals("7", restored.branchId)
        assertEquals(session.permissions, restored.permissions)
    }

    @Test
    fun aStoredSessionThatCannotBeUsedIsSignedOut() = runTest {
        store.values["session"] = "not json"
        manager().run {
            restore()
            assertEquals(SessionState.SignedOut(), state.value)
        }
        store.values["session"] = """{"id":"1","tenant":"https://evil.com","accessToken":"a"}"""
        manager().run {
            restore()
            assertNull(current)
        }
    }

    @Test
    fun whatArrivesForAnotherSessionIsDropped() = runTest {
        val sessions = manager()
        val first = sessions.start(acme, "a1", "r1")
        sessions.start(other, "b1", "s1")

        assertNull(sessions.renew(first.id, "a2", "r2"))
        sessions.expire(first.id)

        assertEquals("b1", sessions.current?.accessToken)
        assertEquals(1, cleaned)
    }

    @Test
    fun renewingKeepsTheRefreshTokenWhenTheServerSendsNone() = runTest {
        val sessions = manager()
        val session = sessions.start(acme, "a1", "r1")
        assertEquals("r1", sessions.renew(session.id, "a2", null)?.refreshToken)
    }

    @Test
    fun signingOutLeavesNothingAndIsRevokedLater() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")
        sessions.signOut()

        assertEquals(SessionState.SignedOut(EndReason.SignedOut), sessions.state.value)
        assertEquals(1, cleaned)
        assertFalse("session" in store.values)

        val sent = mutableListOf<String>()
        sessions.flushLogouts { sent += it.refreshToken; false }
        sessions.flushLogouts { sent += it.refreshToken; true }
        sessions.flushLogouts { sent += it.refreshToken; true }
        assertEquals(listOf("r1", "r1"), sent)
        assertEquals(emptyMap(), store.values)
    }

    @Test
    fun inDevelopmentAnyServerCanBeATenant() {
        val development = TenantPolicy(setOf("lency.app"), anyHostInDevelopment = true)

        assertEquals("https://staging.example.com", development.resolve("https://Staging.example.com/")?.origin)
        assertEquals("http://10.0.2.2:8000", development.resolve("http://10.0.2.2:8000/")?.origin)
        assertEquals("http://localhost", development.resolve("http://localhost")?.origin)
        listOf(
            "http://staging.example.com",
            "http://192.168.1.20:8000",
            "http://localhost:0",
            "http://localhost:70000",
            "https://staging.example.com/api",
            "https://user@staging.example.com",
            "https://staging.example.com:8443",
        ).forEach { assertNull(development.resolve(it), it) }
        assertNull(policy.resolve("https://staging.example.com"))
        assertNull(policy.resolve("http://localhost:8000"))
    }

    @Test
    fun aServerThatMovesTakesItsSessionAndItsSignOutsAlong() = runTest {
        val before = manager()
        before.start(acme, "a0", "r0")
        before.signOut()
        before.start(acme, "a1", "r1")
        // The next version no longer talks to lency.app.
        val moved = TenantPolicy(setOf("nubit.site"))
        val sessions = SessionManager(store, moved, emptyList(), UnconfinedTestDispatcher(testScheduler))

        sessions.moveTenant { it.replace(".lency.app", ".nubit.site").takeIf { to -> to != it } }
        sessions.restore()

        assertEquals("https://acme.nubit.site", sessions.current?.tenant?.origin)
        assertEquals("a1", sessions.current?.accessToken)
        val revoked = mutableListOf<String>()
        sessions.flushLogouts { revoked += "${it.tenant.origin} ${it.refreshToken}"; true }
        assertEquals(listOf("https://acme.nubit.site r0"), revoked)
    }

    @Test
    fun aMoveIsSeenByWhoIsAlreadySignedIn() = runTest {
        val sessions = manager()
        val session = sessions.start(acme, "a1", "r1")

        sessions.moveTenant { "https://acme.nubit.site" }

        assertEquals("https://acme.nubit.site", sessions.current?.tenant?.origin)
        assertEquals(session.id, sessions.current?.id)
        assertEquals("a2", sessions.renew(session.id, "a2", null)?.accessToken)
    }

    @Test
    fun aMoveToWhereTheAppMayNotGoIsIgnored() = runTest {
        val sessions = manager()
        sessions.start(acme, "a1", "r1")

        sessions.moveTenant { "https://acme.evil.com" }
        sessions.moveTenant { null }

        assertEquals(acme, sessions.current?.tenant)
        assertEquals(0, cleaned)
    }

    @Test
    fun anExpiredSessionHasNothingToRevoke() = runTest {
        val sessions = manager()
        sessions.expire(sessions.start(acme, "a1", "r1").id)
        assertEquals(SessionState.SignedOut(EndReason.Expired), sessions.state.value)
        assertEquals(emptyMap(), store.values)
    }

    @Test
    fun aCleanerThatFailsDoesNotKeepTheSession() = runTest {
        val sessions = manager(listOf(UserDataCleaner { error("locked") }, UserDataCleaner { cleaned++ }))
        sessions.start(acme, "a1")
        sessions.signOut()
        assertNull(sessions.current)
        assertEquals(1, cleaned)
    }

    @Test
    fun aSessionDoesNotPrintItsTokens() = runTest {
        val text = manager().start(acme, "secret-a", "secret-r").toString()
        assertFalse("secret" in text, text)
    }
}
