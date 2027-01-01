package io.nubit.mobile.session

import io.nubit.mobile.core.Permissions
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Deletes what a user leaves on the device: databases, cached settings, files. */
public fun interface UserDataCleaner {
    public suspend fun clear()
}

/**
 * The one owner of the session: who is signed in, on which tenant, with which tokens.
 *
 * The session is stored as a single value, so it is never half written. Changes go one at a time and those that come
 * from a request name the session they belong to: an answer that arrives after the user changed company is dropped.
 *
 * @param cleaners run every time a session ends, whatever the reason.
 */
public class SessionManager(
    private val store: SecureStore,
    private val policy: TenantPolicy,
    private val cleaners: List<UserDataCleaner> = emptyList(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Mutex()
    private val _state = MutableStateFlow<SessionState>(SessionState.Loading)
    public val state: StateFlow<SessionState> = _state.asStateFlow()

    public val current: Session? get() = (_state.value as? SessionState.SignedIn)?.session

    /** Reads the stored session. Call it once when the app starts; later calls do nothing. */
    public suspend fun restore(): Unit = change {
        if (_state.value != SessionState.Loading) return@change
        val session = store.read(KEY_SESSION)?.let(::decodeSession)
        _state.value = session?.let { SessionState.SignedIn(it) } ?: SessionState.SignedOut()
    }

    /** Starts a session, ending the one there was. */
    @OptIn(ExperimentalUuidApi::class)
    public suspend fun start(
        tenant: Tenant,
        accessToken: String,
        refreshToken: String? = null,
        branchId: String? = null,
        permissions: Permissions = Permissions.Unknown,
    ): Session = change {
        require(accessToken.isNotBlank()) { "A session needs an access token" }
        val previous = current ?: store.read(KEY_SESSION)?.let(::decodeSession)
        if (previous != null) finish(previous, EndReason.SignedOut)
        val session = Session(
            id = Uuid.random().toString(),
            tenant = tenant,
            accessToken = accessToken,
            refreshToken = refreshToken?.takeIf { it.isNotBlank() },
            branchId = branchId,
            permissions = permissions,
        )
        save(session)
        session
    }

    /** Keeps the renewed tokens; null when [sessionId] is no longer the session. */
    public suspend fun renew(sessionId: String, accessToken: String, refreshToken: String?): Session? =
        update(sessionId) { it.copy(accessToken = accessToken, refreshToken = refreshToken ?: it.refreshToken) }

    public suspend fun selectBranch(sessionId: String, branchId: String?): Session? =
        update(sessionId) { it.copy(branchId = branchId) }

    public suspend fun updatePermissions(sessionId: String, permissions: Permissions): Session? =
        update(sessionId) { it.copy(permissions = permissions) }

    /** Ends the session on the device. The server is told later, by [flushLogouts]: signing out works offline. */
    public suspend fun signOut(): Unit = change { current?.let { finish(it, EndReason.SignedOut) } }

    /** Ends [sessionId] because the server refuses it. Does nothing if it is no longer the session. */
    public suspend fun expire(sessionId: String): Unit = change {
        current?.takeIf { it.id == sessionId }?.let { finish(it, EndReason.Expired) }
    }

    /**
     * Sends the pending revocations with [revoke], which answers false to keep one for the next time (the server was
     * not reached). Call it when the app comes to the front and after signing out.
     */
    public suspend fun flushLogouts(revoke: suspend (PendingLogout) -> Boolean) {
        val pending = change { readPending() }
        val done = pending.filter { entry ->
            val tenant = policy.resolve(entry.tenant) ?: return@filter true
            revoke(PendingLogout(tenant, entry.refreshToken))
        }
        if (done.isNotEmpty()) change { writePending(readPending() - done.toSet()) }
    }

    /**
     * Follows a server that changed its address: the session and the sign-outs still to send go to what [moved]
     * answers for their origin; null leaves one where it is, and so does an address this app may not talk to.
     *
     * Call it before [restore], so a session on an address the policy no longer accepts is moved and not dropped.
     */
    public suspend fun moveTenant(moved: (String) -> String?): Unit = change {
        val target = { origin: String -> moved(origin)?.let(policy::resolve)?.origin?.takeIf { it != origin } }
        val stored = store.read(KEY_SESSION)
            ?.let { runCatching { json.decodeFromString(StoredSession.serializer(), it) }.getOrNull() }
        val origin = stored?.let { target(it.tenant) }
        if (stored != null && origin != null) {
            val raw = json.encodeToString(StoredSession.serializer(), stored.copy(tenant = origin))
            store.write(KEY_SESSION, raw)
            if (current?.id == stored.id) decodeSession(raw)?.let { _state.value = SessionState.SignedIn(it) }
        }
        val pending = readPending()
        val retargeted = pending.map { entry -> target(entry.tenant)?.let { entry.copy(tenant = it) } ?: entry }
        if (retargeted != pending) writePending(retargeted.distinct())
    }

    /** One change at a time, and never half done because a screen closed. */
    private suspend fun <T> change(block: suspend () -> T): T =
        withContext(NonCancellable + io) { lock.withLock { block() } }

    private suspend fun update(sessionId: String, transform: (Session) -> Session): Session? = change {
        current?.takeIf { it.id == sessionId }?.let(transform)?.also(::save)
    }

    private fun save(session: Session) {
        store.write(KEY_SESSION, json.encodeToString(StoredSession.serializer(), session.toStored()))
        _state.value = SessionState.SignedIn(session)
    }

    @Suppress("TooGenericExceptionCaught") // One cleaner that fails must not keep the session nor stop the others.
    private suspend fun finish(session: Session, reason: EndReason) {
        // The credentials go first: if the app dies here, it starts signed out.
        store.remove(KEY_SESSION)
        if (reason == EndReason.SignedOut && session.refreshToken != null) {
            val entry = StoredLogout(session.tenant.origin, session.refreshToken)
            // Not keeping it is no reason to stay signed in: the token expires on its own.
            val _ = runCatching { writePending((readPending() + entry).takeLast(MAX_PENDING)) }
        }
        for (cleaner in cleaners) {
            try {
                cleaner.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        _state.value = SessionState.SignedOut(reason)
    }

    private fun decodeSession(raw: String): Session? {
        val stored = runCatching { json.decodeFromString(StoredSession.serializer(), raw) }.getOrNull() ?: return null
        // The allowed domains may have changed with an update.
        val tenant = policy.resolve(stored.tenant) ?: return null
        return Session(
            stored.id,
            tenant,
            stored.accessToken,
            stored.refreshToken,
            stored.branchId,
            Permissions.of(stored.permissions),
        )
    }

    private fun readPending(): List<StoredLogout> = store.read(KEY_LOGOUTS)
        ?.let { runCatching { json.decodeFromString<List<StoredLogout>>(it) }.getOrNull() }
        .orEmpty()

    private fun writePending(entries: List<StoredLogout>) =
        if (entries.isEmpty()) store.remove(KEY_LOGOUTS) else store.write(KEY_LOGOUTS, json.encodeToString(entries))

    private fun Session.toStored() =
        StoredSession(id, tenant.origin, accessToken, refreshToken, branchId, permissions.toList())

    private companion object {
        const val KEY_SESSION = "session"
        const val KEY_LOGOUTS = "pending_logouts"
        const val MAX_PENDING = 5
        val json = Json { ignoreUnknownKeys = true }
    }
}

@Serializable
private data class StoredSession(
    val id: String,
    val tenant: String,
    val accessToken: String,
    val refreshToken: String? = null,
    val branchId: String? = null,
    val permissions: List<String>? = null,
)

@Serializable
private data class StoredLogout(val tenant: String, val refreshToken: String)
