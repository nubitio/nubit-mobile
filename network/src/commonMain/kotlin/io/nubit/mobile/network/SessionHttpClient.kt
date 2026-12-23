package io.nubit.mobile.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.isSuccess
import io.nubit.mobile.session.Session
import io.nubit.mobile.session.SessionManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.serialization.Serializable

/** The request had no session to go with, or its session ended while it was on its way. */
public class SessionEndedException : IllegalStateException("The session has ended")

/** The access token has expired and the server could not be reached to renew it. The session is still good. */
public class RenewalUnavailableException : IOException("The session could not be renewed now")

/**
 * A client that speaks for the signed-in user. Relative paths go to the tenant; the token and the branch are only
 * ever sent to it.
 *
 * On a 401 it renews the tokens once, however many requests are waiting, and sends the request again. Only a refusal
 * from the server ends the session: with no connection the user stays signed in and the call fails as offline.
 */
public fun sessionHttpClient(
    sessions: SessionManager,
    contract: AuthContract = AuthContract(),
    base: HttpClient = platformHttpClient(),
    timeout: Duration = 30.seconds,
): HttpClient {
    val plain = base.withTimeout(timeout)
    val renewal = TokenRenewal(sessions, contract, plain)
    val client = plain.config {
        defaultRequest { sessions.current?.let { url(it.tenant.origin + "/") } }
    }
    client.plugin(HttpSend).intercept { request ->
        val session = sessions.current ?: throw SessionEndedException()
        if (!request.isFor(session)) return@intercept execute(request)

        request.sign(session, contract)
        val call = execute(request)
        if (sessions.current?.id != session.id) throw SessionEndedException()
        if (call.response.status != HttpStatusCode.Unauthorized) return@intercept call

        val renewed = renewal.renew(session) ?: return@intercept call
        request.sign(renewed, contract)
        val retried = execute(request)
        if (retried.response.status == HttpStatusCode.Unauthorized) sessions.expire(session.id)
        retried
    }
    return client
}

internal fun HttpClient.withTimeout(timeout: Duration): HttpClient = config {
    install(HttpTimeout) {
        connectTimeoutMillis = timeout.inWholeMilliseconds
        requestTimeoutMillis = timeout.inWholeMilliseconds
        socketTimeoutMillis = timeout.inWholeMilliseconds
    }
}

internal class TokenRenewal(
    private val sessions: SessionManager,
    private val contract: AuthContract,
    private val client: HttpClient,
) {
    private val lock = Mutex()

    /** The session with new tokens; null once it has ended. */
    suspend fun renew(stale: Session): Session? = lock.withLock {
        val current = sessions.current?.takeIf { it.id == stale.id } ?: return@withLock null
        // Another request renewed it while this one waited.
        if (current.accessToken != stale.accessToken) return@withLock current
        val refreshToken = current.refreshToken
        if (contract.refreshPath == null || refreshToken == null) {
            sessions.expire(current.id)
            return@withLock null
        }
        // The server replaces the refresh token as it answers: leaving halfway would lose the session.
        withContext(NonCancellable) { request(current, contract.refreshPath, refreshToken) }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever went wrong on the way, the server has not refused anything.
    private suspend fun request(session: Session, path: String, refreshToken: String): Session? {
        val tokens = try {
            val response = client.post("${session.tenant.origin}/$path") {
                header(CLIENT_TYPE_HEADER, clientType)
                jsonBody(RefreshRequest(refreshToken))
            }
            when {
                response.status.isSuccess() -> NubitJson.decodeFromString<RefreshResponse>(response.bodyAsText())
                response.status in REFUSALS -> null
                else -> throw RenewalUnavailableException()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw RenewalUnavailableException()
        }
        if (tokens == null) {
            sessions.expire(session.id)
            return null
        }
        return sessions.renew(session.id, tokens.token, tokens.refreshToken)
    }

    private companion object {
        val REFUSALS = setOf(HttpStatusCode.BadRequest, HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden)
    }
}

private fun HttpRequestBuilder.isFor(session: Session): Boolean {
    val target = url.build()
    val tenant = Url(session.tenant.origin)
    return target.protocol == tenant.protocol && target.host == tenant.host && target.port == tenant.port
}

private fun HttpRequestBuilder.sign(session: Session, contract: AuthContract) {
    headers[HttpHeaders.Authorization] = "Bearer ${session.accessToken}"
    headers[CLIENT_TYPE_HEADER] = clientType
    session.branchId?.let { headers[contract.branchHeader] = it }
}

internal const val CLIENT_TYPE_HEADER = "X-Client-Type"

@Serializable
internal data class RefreshRequest(val refreshToken: String)

@Serializable
private data class RefreshResponse(val token: String, val refreshToken: String? = null)
