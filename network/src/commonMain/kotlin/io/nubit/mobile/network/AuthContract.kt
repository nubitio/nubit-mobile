package io.nubit.mobile.network

/**
 * Where a backend signs in, renews and signs out, relative to the tenant. The defaults are `nubitio/admin-bundle`'s.
 *
 * @property refreshPath null when the backend does not renew sessions: a 401 then ends it.
 * @property logoutPath null when the backend has nothing to revoke.
 * @property noncePath where the backend gives the single-use value a [DeviceAttestor] signs, as `{"nonce": "…"}`:
 *   `api/auth/attestation-nonce` in `nubitio/admin-bundle` when its device attestation is on. Null, the default, for
 *   a backend that does not verify attestations: none is then asked of the phone.
 */
public data class AuthContract(
    val loginPath: String = "api/auth/login",
    val refreshPath: String? = "api/auth/refresh",
    val logoutPath: String? = "api/auth/logout",
    val branchHeader: String = "X-Branch-Id",
    val noncePath: String? = null,
)

/**
 * Proves to the server that a sign-in comes from the real app on a real phone: Android Key Attestation (Takya's
 * `security-takya`) or App Attest on iOS. Optional: without one, sign-in is as before.
 *
 * The phone only produces the statement. Whether it is good, and what to do when it is not, is the server's.
 */
public fun interface DeviceAttestor {
    /**
     * @param nonce what the server just issued: the statement is bound to it, so an old one cannot be sent again.
     * @return the statement as text, or null when this phone cannot give one. The sign-in then goes without.
     */
    public suspend fun attest(nonce: String): String?
}
