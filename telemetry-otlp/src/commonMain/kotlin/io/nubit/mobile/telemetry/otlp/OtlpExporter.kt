package io.nubit.mobile.telemetry.otlp

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import io.nubit.mobile.telemetry.Batcher
import io.nubit.mobile.telemetry.FinishedSpan
import io.nubit.mobile.telemetry.LogExporter
import io.nubit.mobile.telemetry.LogLevel
import io.nubit.mobile.telemetry.LogRecord
import io.nubit.mobile.telemetry.SpanExporter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Where to send now.
 *
 * @property url the collector, without the signal: `/v1/traces` and `/v1/logs` are added to it.
 * @property headers what the collector asks for, such as the session's token.
 */
public class OtlpEndpoint(public val url: String, public val headers: Map<String, String> = emptyMap()) {
    // The headers carry a token.
    override fun toString(): String = "OtlpEndpoint($url)"
}

/**
 * Sends spans and logs as OTLP over HTTP, in JSON, with the app's own Ktor: no OpenTelemetry SDK, the same on
 * Android and iOS.
 *
 * [endpoint] is asked at each group, so a renewed token or another company is taken at once. While it answers null
 * (nobody signed in) what was collected is dropped. Nothing is retried and nothing is kept on disk.
 *
 * @param client a plain one. Not the session's: its requests would be traced, and those traces sent, without end.
 * @param resource what every span says of the app: `service.name`, `service.version`, `os.name`.
 */
public class OtlpExporter(
    private val client: HttpClient,
    scope: CoroutineScope,
    resource: Map<String, String>,
    private val scopeName: String = "io.nubit.mobile",
    batchSize: Int = 64,
    interval: Duration = 10.seconds,
    private val endpoint: suspend () -> OtlpEndpoint?,
) : SpanExporter, LogExporter {
    private val resource = attributes(resource)
    private val spans = Batcher<FinishedSpan>(scope, batchSize, interval) { post("v1/traces", tracesBody(it)) }
    private val logs = Batcher<LogRecord>(scope, batchSize, interval) { post("v1/logs", logsBody(it)) }

    override fun export(span: FinishedSpan): Unit = spans.add(span)

    override fun export(record: LogRecord): Unit = logs.add(record)

    /** Sends what is waiting: call it when the app goes to the background. */
    public suspend fun flush() {
        spans.flush()
        logs.flush()
    }

    private suspend fun post(signal: String, body: String) {
        val target = endpoint() ?: return
        client.post("${target.url.trimEnd('/')}/$signal") {
            target.headers.forEach { (name, value) -> header(name, value) }
            setBody(TextContent(body, ContentType.Application.Json))
        }
    }

    private fun tracesBody(spans: List<FinishedSpan>): String = buildJsonObject {
        putJsonArray("resourceSpans") {
            addJsonObject {
                putJsonObject("resource") { put("attributes", resource) }
                putJsonArray("scopeSpans") {
                    addJsonObject {
                        putJsonObject("scope") { put("name", scopeName) }
                        putJsonArray("spans") { spans.forEach { span -> addJsonObject { span(span) } } }
                    }
                }
            }
        }
    }.toString()

    private fun JsonObjectBuilder.span(span: FinishedSpan) {
        put("traceId", span.context.traceId)
        put("spanId", span.context.spanId)
        span.parentSpanId?.let { put("parentSpanId", it) }
        put("name", span.name)
        put("kind", if (HTTP_METHOD in span.attributes) KIND_CLIENT else KIND_INTERNAL)
        put("startTimeUnixNano", span.start.nanos())
        put("endTimeUnixNano", span.end.nanos())
        put("attributes", attributes(span.attributes))
        if (span.failed) putJsonObject("status") { put("code", STATUS_ERROR) }
    }

    private fun logsBody(records: List<LogRecord>): String = buildJsonObject {
        putJsonArray("resourceLogs") {
            addJsonObject {
                putJsonObject("resource") { put("attributes", resource) }
                putJsonArray("scopeLogs") {
                    addJsonObject {
                        putJsonObject("scope") { put("name", scopeName) }
                        putJsonArray("logRecords") { records.forEach { record -> addJsonObject { log(record) } } }
                    }
                }
            }
        }
    }.toString()

    private fun JsonObjectBuilder.log(record: LogRecord) {
        put("timeUnixNano", record.time.nanos())
        put("severityNumber", record.level.severity())
        put("severityText", record.level.name.uppercase())
        putJsonObject("body") { put("stringValue", record.message) }
        put(
            "attributes",
            attributes(
                buildMap {
                    put("log.tag", record.tag)
                    record.errorType?.let { put("exception.type", it) }
                    record.errorMessage?.let { put("exception.message", it) }
                },
            ),
        )
    }

    private companion object {
        const val HTTP_METHOD = "http.request.method"
        const val KIND_INTERNAL = 1
        const val KIND_CLIENT = 3
        const val STATUS_ERROR = 2
    }
}

/** OTLP writes 64-bit numbers as text: JSON cannot hold them exactly. */
private fun Instant.nanos(): String = (epochSeconds * NANOS_PER_SECOND + nanosecondsOfSecond).toString()

private const val NANOS_PER_SECOND = 1_000_000_000L

@Suppress("MagicNumber") // OpenTelemetry's severity numbers.
private fun LogLevel.severity(): Int = when (this) {
    LogLevel.Debug -> 5
    LogLevel.Info -> 9
    LogLevel.Warn -> 13
    LogLevel.Error -> 17
}

private fun attributes(values: Map<String, Any>): JsonArray = buildJsonArray {
    values.forEach { (key, value) ->
        addJsonObject {
            put("key", key)
            putJsonObject("value") {
                when (value) {
                    is Boolean -> put("boolValue", value)
                    is Int, is Long, is Short, is Byte -> put("intValue", value.toString())
                    is Number -> put("doubleValue", value.toDouble())
                    else -> put("stringValue", value.toString())
                }
            }
        }
    }
}
