package io.nubit.mobile.session

import io.nubit.mobile.core.Permissions

/**
 * A signed-in user on one tenant.
 *
 * @property id tells this session from any other on the device; what began under another id must not touch it.
 * @property refreshToken null for backends that only give an access token.
 */
public class Session internal constructor(
    public val id: String,
    public val tenant: Tenant,
    public val accessToken: String,
    public val refreshToken: String?,
    public val branchId: String?,
    public val permissions: Permissions,
) {
    internal fun copy(
        accessToken: String = this.accessToken,
        refreshToken: String? = this.refreshToken,
        branchId: String? = this.branchId,
        permissions: Permissions = this.permissions,
    ) = Session(id, tenant, accessToken, refreshToken, branchId, permissions)

    /** Without the tokens, so a session can be logged by mistake. */
    override fun toString(): String = "Session(id=$id, tenant=$tenant, branchId=$branchId)"
}

public sealed interface SessionState {
    /** [SessionManager.restore] has not finished: show the splash, not the login. */
    public data object Loading : SessionState

    /** [reason] is null when nobody had signed in. */
    public data class SignedOut(val reason: EndReason? = null) : SessionState

    public class SignedIn(public val session: Session) : SessionState
}

public enum class EndReason {
    /** The user signed out or changed company. */
    SignedOut,

    /** The server no longer accepts the session. */
    Expired,
}

/** A refresh token the server still has to revoke, and the tenant that issued it. */
public class PendingLogout internal constructor(public val tenant: Tenant, public val refreshToken: String)
