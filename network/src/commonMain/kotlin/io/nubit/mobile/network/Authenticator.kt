package io.nubit.mobile.network

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.nubit.mobile.core.ApiError
import io.nubit.mobile.core.Outcome
import io.nubit.mobile.core.Permissions
import io.nubit.mobile.session.Session
import io.nubit.mobile.session.SessionManager
import io.nubit.mobile.session.Tenant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonArray
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Signs in and out of a Nubit backend. */
public class Authenticator(
    private val sessions: SessionManager,
    private val contract: AuthContract = AuthContract(),
    base: HttpClient = platformHttpClient(),
    timeout: Duration = 30.seconds,
    private val attestor: DeviceAttestor? = null,
) {
    private val client = base.withTimeout(timeout)

    public suspend fun signIn(tenant: Tenant, username: String, password: String): Outcome<Session, ApiError> =
        signIn(
            tenant,
            buildJsonObject {
                put("username", username)
                put("password", password)
            },
        )

    /** For backends whose login takes other fields ("email", "branchId"). */
    public suspend fun signIn(tenant: Tenant, credentials: JsonObject): Outcome<Session, ApiError> {
        val attestation = attest(tenant)
        val answer = apiCall<JsonObject> {
            client.post("${tenant.origin}/${contract.loginPath}") {
                header(CLIENT_TYPE_HEADER, platformClientType)
                jsonBody(if (attestation == null) credentials else JsonObject(credentials + ("attestation" to attestation)))
            }
        }
        return when (answer) {
            is Outcome.Failure -> answer
            is Outcome.Success -> start(tenant, answer.value)
        }
    }

    /**
     * The statement of the phone for a new nonce, or null: no attestor, a backend that asks for none, no connection
     * or a phone that cannot give one. The server decides what a sign-in without it is worth.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever an app's attestor throws, the sign-in goes on without.
    private suspend fun attest(tenant: Tenant): JsonObject? {
        val path = contract.noncePath ?: return null
        val attestor = attestor ?: return null
        val issued = apiCall<JsonObject> {
            client.post("${tenant.origin}/$path") { header(CLIENT_TYPE_HEADER, platformClientType) }
        }
        val nonce = ((issued as? Outcome.Success)?.value?.get("nonce") as? JsonPrimitive)?.contentOrNull ?: return null
        val statement = try {
            attestor.attest(nonce)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null
        return buildJsonObject {
            put("nonce", nonce)
            put("platform", platformClientType)
            put("statement", statement)
        }
    }

    /** Ends the session here at once, and on the server now or when there is a connection. */
    public suspend fun signOut() {
        sessions.signOut()
        flushLogouts()
    }

    /** Sends the sign-outs the server has not heard of. Call it when the app comes to the front. */
    public suspend fun flushLogouts() {
        val path = contract.logoutPath
        sessions.flushLogouts { pending ->
            if (path == null) return@flushLogouts true
            val answer = apiCall<Unit> {
                client.post("${pending.tenant.origin}/$path") {
                    header(CLIENT_TYPE_HEADER, platformClientType)
                    jsonBody(RefreshRequest(pending.refreshToken))
                }
            }
            // A refusal will not change by asking again; a server that is down may.
            val error = (answer as? Outcome.Failure)?.error
            error !is ApiError.Offline && (error as? ApiError.Http)?.let { it.status >= 500 } != true
        }
    }

    private suspend fun start(tenant: Tenant, answer: JsonObject): Outcome<Session, ApiError> {
        val token = answer.text("token")
            ?: return Outcome.Failure(ApiError.Unexpected(IllegalStateException("The login answer has no token")))
        val permissions = (answer["user"] as? JsonObject)?.get("permissions") as? JsonArray
        return Outcome.Success(
            sessions.start(
                tenant = tenant,
                accessToken = token,
                refreshToken = answer.text("refreshToken"),
                branchId = (answer["branch"] as? JsonObject)?.text("id"),
                permissions = Permissions.of(permissions?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }),
            ),
        )
    }

    private fun JsonObject.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
}
