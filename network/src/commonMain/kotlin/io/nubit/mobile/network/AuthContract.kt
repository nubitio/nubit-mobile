package io.nubit.mobile.network

/**
 * Where a backend signs in, renews and signs out, relative to the tenant. The defaults are `nubitio/admin-bundle`'s.
 *
 * @property refreshPath null when the backend does not renew sessions: a 401 then ends it.
 * @property logoutPath null when the backend has nothing to revoke.
 */
public data class AuthContract(
    val loginPath: String = "api/auth/login",
    val refreshPath: String? = "api/auth/refresh",
    val logoutPath: String? = "api/auth/logout",
    val branchHeader: String = "X-Branch-Id",
)
