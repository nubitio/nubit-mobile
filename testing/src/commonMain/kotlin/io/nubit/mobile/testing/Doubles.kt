package io.nubit.mobile.testing

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.nubit.mobile.outbox.DeviceOutboxCipher
import io.nubit.mobile.outbox.OutboxCipher
import io.nubit.mobile.session.SecureStore
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** The app's secure storage, in memory: what `AndroidSecureStore` and `KeychainSecureStore` are on a phone. */
public class MemorySecureStore : SecureStore {
    private val values = mutableMapOf<String, String>()

    override fun read(key: String): String? = values[key]

    override fun write(key: String, value: String) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }
}

/** A clock that only moves when the test says so. */
public class MutableClock(public var instant: Instant = Instant.fromEpochMilliseconds(1_800_000_000_000)) : Clock {
    override fun now(): Instant = instant

    public fun advance(by: Duration) {
        instant += by
    }
}

/**
 * A server that lives in the test: it keeps what it is sent and answers what [answer] says.
 *
 * Give its [client] as `base` to `sessionHttpClient` and `Authenticator`.
 */
public class FakeBackend(private val answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) {
    private val received = mutableListOf<HttpRequestData>()

    /** Every request so far, in order. */
    public val requests: List<HttpRequestData> get() = received.toList()

    public val client: HttpClient = HttpClient(
        MockEngine {
            received += it
            answer(it)
        },
    )
}

/** Answers [body] as JSON. */
public fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK): HttpResponseData =
    respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

/** What a request carried, as text. */
public suspend fun HttpRequestData.text(): String = body.toByteArray().decodeToString()

/** The real cipher of `outbox`, with its key kept in memory: gone with the test. */
public fun memoryOutboxCipher(): OutboxCipher {
    var key: String? = null
    return DeviceOutboxCipher(read = { key }, write = { key = it })
}
