package io.nubit.mobile.network

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** What came of asking for new tokens. Only [Refused] is a reason to end the session. */
public sealed interface TokenRefresh {
    /** @property refreshToken null when the server sent none: the one there was is still good. */
    public class Renewed(public val accessToken: String, public val refreshToken: String?) : TokenRefresh

    /** The server does not accept the refresh token any more. */
    public data object Refused : TokenRefresh

    /** No connection, a server that is down or an answer that is not the backend's. Try again later. */
    public class Unavailable(public val cause: Throwable) : TokenRefresh
}

/**
 * Asks [url] for new tokens. [sessionHttpClient] does it on its own; this is for apps that keep the session themselves.
 *
 * It is not cancelled halfway: the server replaces the refresh token as it answers, and an answer nobody saves would
 * lose the session. The client's timeout is what limits it. For the same reason, save the tokens without cancellation.
 *
 * @param clientType the `X-Client-Type` the backend knows the app by.
 */
@Suppress("TooGenericExceptionCaught") // Whatever went wrong on the way, the server has not refused anything.
public suspend fun HttpClient.refreshTokens(
    url: String,
    refreshToken: String,
    clientType: String = platformClientType,
): TokenRefresh = withContext(NonCancellable) {
    try {
        val response = post(url) {
            header(CLIENT_TYPE_HEADER, clientType)
            jsonBody(RefreshRequest(refreshToken))
        }
        when {
            response.status.isSuccess() -> {
                val tokens = NubitJson.decodeFromString<RefreshResponse>(response.bodyAsText())
                if (tokens.token.isBlank()) {
                    TokenRefresh.Unavailable(IllegalStateException("The answer has no token"))
                } else {
                    TokenRefresh.Renewed(tokens.token, tokens.refreshToken?.takeIf { it.isNotBlank() })
                }
            }
            response.status in REFUSALS -> TokenRefresh.Refused
            else -> TokenRefresh.Unavailable(IllegalStateException("HTTP ${response.status.value}"))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TokenRefresh.Unavailable(e)
    }
}

private val REFUSALS = setOf(HttpStatusCode.BadRequest, HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden)

@Serializable
internal data class RefreshRequest(val refreshToken: String)

@Serializable
private data class RefreshResponse(val token: String, val refreshToken: String? = null)
