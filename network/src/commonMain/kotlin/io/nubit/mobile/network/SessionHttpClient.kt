package io.nubit.mobile.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.nubit.mobile.session.Session
import io.nubit.mobile.session.SessionManager
import io.nubit.mobile.telemetry.Tracer
import io.nubit.mobile.telemetry.withoutIds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException

/** The request had no session to go with, or its session ended while it was on its way. */
public class SessionEndedException : IllegalStateException("The session has ended")

/** The access token has expired and the server could not be reached to renew it. The session is still good. */
public class RenewalUnavailableException(cause: Throwable) :
    IOException("The session could not be renewed now", cause)

/**
 * How a backend gives a session new tokens. `nubitio/admin-bundle` needs none: [AuthContract.refreshPath] is enough.
 * Write one for a backend that renews somewhere else or in another shape, such as an OAuth 2 token endpoint.
 *
 * It is called once however many requests wait, and never cancelled halfway, so what the server answers is always
 * saved. Only [TokenRefresh.Refused] ends the session; a renewer that throws is taken as [TokenRefresh.Unavailable].
 */
public fun interface TokenRenewer {
    /**
     * @param client has no session of its own: nothing is added to what the renewer sends. Send [refreshToken] only to
     *   the server that issued it.
     */
    public suspend fun renew(client: HttpClient, session: Session, refreshToken: String): TokenRefresh
}

/**
 * A client that speaks for the signed-in user. Relative paths go to the tenant; the token and the branch are only
 * ever sent to it.
 *
 * On a 401 it renews the tokens once, however many requests are waiting, and sends the request again. Only a refusal
 * from the server ends the session: with no connection the user stays signed in and the call fails as offline.
 *
 * Every request to the tenant carries an `X-Request-Id` of its own, the one to look for in the server's logs, and is
 * a span of [tracer]: the server continues the trace from the `traceparent` header. The span has the method, the path
 * without its ids and the status; never the query, a header or a body.
 *
 * @param renewer how the tokens are renewed; the contract's refresh path unless another is given. Null for a backend
 *   that does not renew: a 401 then ends the session.
 * @param tracer where the spans go; none unless the app gives one.
 * @param userAgent what the server's logs call this app, such as `Lency/1.4.0 (android)`. The platform's own if null.
 */
public fun sessionHttpClient(
    sessions: SessionManager,
    contract: AuthContract = AuthContract(),
    base: HttpClient = platformHttpClient(),
    timeout: Duration = 30.seconds,
    renewer: TokenRenewer? = contract.renewer(),
    tracer: Tracer = Tracer.None,
    userAgent: String? = null,
): HttpClient {
    val plain = base.withTimeout(timeout)
    val renewal = TokenRenewal(sessions, renewer, plain)
    val client = plain.config {
        defaultRequest { sessions.current?.let { url(it.tenant.origin + "/") } }
    }
    client.plugin(HttpSend).intercept { request ->
        val session = sessions.current ?: throw SessionEndedException()
        if (!request.isFor(session)) return@intercept execute(request)

        val requestId = request.identify(userAgent)
        tracer.trace("HTTP ${request.method.value}", request.describe(requestId)) { span ->
            span.context?.let { request.headers[TRACEPARENT_HEADER] = it.traceparent }
            request.sign(session, contract)
            var call = execute(request)
            if (sessions.current?.id != session.id) throw SessionEndedException()
            if (call.response.status == HttpStatusCode.Unauthorized) {
                val renewed = renewal.renew(session)
                if (renewed != null) {
                    span.set("nubit.session.renewed", true)
                    request.sign(renewed, contract)
                    call = execute(request)
                    if (call.response.status == HttpStatusCode.Unauthorized) sessions.expire(session.id)
                }
            }
            span.set("http.response.status_code", call.response.status.value)
            if (call.response.status.value >= SERVER_ERRORS) span.fail()
            call
        }
    }
    return client
}

/** The header the server logs each request under. */
public const val REQUEST_ID_HEADER: String = "X-Request-Id"

/** W3C Trace Context: which trace and span a request belongs to. */
public const val TRACEPARENT_HEADER: String = "traceparent"

private const val SERVER_ERRORS = 500

/** Gives the request its id, unless the app already gave it one, and says which app sends it. */
@OptIn(ExperimentalUuidApi::class)
private fun HttpRequestBuilder.identify(userAgent: String?): String {
    val id = headers[REQUEST_ID_HEADER] ?: Uuid.random().toString().also { headers[REQUEST_ID_HEADER] = it }
    if (userAgent != null && headers[HttpHeaders.UserAgent] == null) headers[HttpHeaders.UserAgent] = userAgent
    return id
}

/** What a span may say of a request. */
private fun HttpRequestBuilder.describe(requestId: String): Map<String, Any> = mapOf(
    "http.request.method" to method.value,
    "url.path" to url.build().encodedPath.withoutIds(),
    "server.address" to url.host,
    "nubit.request.id" to requestId,
)

internal fun HttpClient.withTimeout(timeout: Duration): HttpClient = config {
    install(HttpTimeout) {
        connectTimeoutMillis = timeout.inWholeMilliseconds
        requestTimeoutMillis = timeout.inWholeMilliseconds
        socketTimeoutMillis = timeout.inWholeMilliseconds
    }
}

/** `nubitio/admin-bundle`'s renewal, or none when the contract has no path for it. */
internal fun AuthContract.renewer(): TokenRenewer? = refreshPath?.let { path ->
    TokenRenewer { client, session, refreshToken -> client.refreshTokens("${session.tenant.origin}/$path", refreshToken) }
}

internal class TokenRenewal(
    private val sessions: SessionManager,
    private val renewer: TokenRenewer?,
    private val client: HttpClient,
) {
    private val lock = Mutex()

    /** The session with new tokens; null once it has ended. */
    suspend fun renew(stale: Session): Session? = lock.withLock {
        val current = sessions.current?.takeIf { it.id == stale.id } ?: return@withLock null
        // Another request renewed it while this one waited.
        if (current.accessToken != stale.accessToken) return@withLock current
        val refreshToken = current.refreshToken
        if (renewer == null || refreshToken == null) {
            sessions.expire(current.id)
            return@withLock null
        }
        // The new tokens must be saved once the server has given them.
        withContext(NonCancellable) {
            when (val answer = renewer.ask(client, current, refreshToken)) {
                is TokenRefresh.Renewed -> sessions.renew(current.id, answer.accessToken, answer.refreshToken)
                TokenRefresh.Refused -> {
                    sessions.expire(current.id)
                    null
                }
                is TokenRefresh.Unavailable -> throw RenewalUnavailableException(answer.cause)
            }
        }
    }
}

@Suppress("TooGenericExceptionCaught") // Whatever an app's renewer throws, the server has not refused anything.
private suspend fun TokenRenewer.ask(client: HttpClient, session: Session, refreshToken: String): TokenRefresh = try {
    renew(client, session, refreshToken)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    TokenRefresh.Unavailable(e)
}

private fun HttpRequestBuilder.isFor(session: Session): Boolean {
    val target = url.build()
    val tenant = Url(session.tenant.origin)
    return target.protocol == tenant.protocol && target.host == tenant.host && target.port == tenant.port
}

private fun HttpRequestBuilder.sign(session: Session, contract: AuthContract) {
    headers[HttpHeaders.Authorization] = "Bearer ${session.accessToken}"
    headers[CLIENT_TYPE_HEADER] = platformClientType
    session.branchId?.let { headers[contract.branchHeader] = it }
}

internal const val CLIENT_TYPE_HEADER = "X-Client-Type"
