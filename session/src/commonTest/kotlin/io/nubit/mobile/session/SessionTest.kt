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
