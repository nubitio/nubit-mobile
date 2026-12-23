package io.nubit.mobile.network

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.nubit.mobile.core.ApiError
import io.nubit.mobile.core.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/** The JSON of every Nubit backend: fields the app does not know are ignored, so the server can add them. */
public val NubitJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

/** Runs [request] and reads its answer as [T] ([Unit] ignores the body). Only cancellation is thrown. */
public suspend inline fun <reified T> apiCall(noinline request: suspend () -> HttpResponse): Outcome<T, ApiError> =
    if (T::class == Unit::class) {
        apiCall(request) { Unit as T }
    } else {
        val serializer: DeserializationStrategy<T> = NubitJson.serializersModule.serializer<T>()
        apiCall(request) { NubitJson.decodeFromString(serializer, it) }
    }

@PublishedApi
@Suppress("TooGenericExceptionCaught") // Every failure is part of the answer.
internal suspend fun <T> apiCall(request: suspend () -> HttpResponse, decode: (String) -> T): Outcome<T, ApiError> = try {
    val response = request()
    val body = response.bodyAsText()
    if (response.status.isSuccess()) {
        Outcome.Success(decode(body))
    } else {
        Outcome.Failure(ApiError.fromResponse(response.status.value, body))
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Outcome.Failure(
        when {
            e.isConnectionFailure() -> ApiError.Offline
            e is SessionEndedException -> ApiError.Unauthorized(null)
            else -> ApiError.Unexpected(e)
        },
    )
}

/** Sends [value] as JSON. */
public inline fun <reified T> HttpRequestBuilder.jsonBody(value: T): Unit = jsonBody(NubitJson.serializersModule.serializer<T>(), value)

public fun <T> HttpRequestBuilder.jsonBody(serializer: SerializationStrategy<T>, value: T) {
    contentType(ContentType.Application.Json)
    setBody(NubitJson.encodeToString(serializer, value))
}

internal fun Throwable.isConnectionFailure(): Boolean = this is IOException || this is HttpRequestTimeoutException
