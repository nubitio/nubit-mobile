package io.nubit.mobile.telemetry.otlp

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.nubit.mobile.telemetry.ExportingLogger
import io.nubit.mobile.telemetry.RecordingTracer
import io.nubit.mobile.telemetry.error
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class OtlpExporterTest {
    private class Sent(val url: String, val authorization: String?, val contentType: String?, val body: JsonObject)

    private val sent = mutableListOf<Sent>()
    private var down = false
    private var endpoint: OtlpEndpoint? = OtlpEndpoint("https://acme.example.app/api/telemetry/", mapOf("Authorization" to "Bearer a1"))
    private val clock = object : Clock {
        var now = Instant.fromEpochSeconds(1_800_000_000, 5)

        override fun now() = now
    }
    private val client = HttpClient(
        MockEngine { request ->
            if (down) return@MockEngine respondError(HttpStatusCode.BadGateway)
            sent += Sent(
                request.url.toString(),
                request.headers[HttpHeaders.Authorization],
                request.body.contentType?.toString(),
                Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject,
            )
            respond("{}")
        },
    )

    private fun TestScope.exporter() = OtlpExporter(
        client,
        backgroundScope,
        resource = mapOf("service.name" to "skeleton-android", "service.version" to "1.2.0"),
    ) { endpoint }

    private fun JsonObject.attributes(): Map<String, String> = getValue("attributes").jsonArray.associate {
        it.jsonObject.getValue("key").jsonPrimitive.content to it.jsonObject.getValue("value").jsonObject.toString()
    }

    @Test
    fun spansLeaveAsOtlpWithTheSessionOfTheMoment() = runTest {
        val exporter = exporter()
        val tracer = RecordingTracer(exporter, clock = clock, random = Random(3))

        tracer.trace("HTTP GET", mapOf("http.request.method" to "GET", "http.response.status_code" to 200, "ok" to true, "ratio" to 0.5)) {
            clock.now = Instant.fromEpochSeconds(1_800_000_001, 7)
            tracer.trace("decode") { }
        }
        assertFailsWith<IllegalStateException> { tracer.trace("broken") { error("no") } }
        exporter.flush()

        val request = sent.single()
        assertEquals("https://acme.example.app/api/telemetry/v1/traces", request.url)
        assertEquals("Bearer a1", request.authorization)
        assertEquals("application/json", request.contentType)
        val resourceSpans = request.body.getValue("resourceSpans").jsonArray.single().jsonObject
        assertEquals(
            mapOf("service.name" to """{"stringValue":"skeleton-android"}""", "service.version" to """{"stringValue":"1.2.0"}"""),
            resourceSpans.getValue("resource").jsonObject.attributes(),
        )
        val spans = resourceSpans.getValue("scopeSpans").jsonArray.single().jsonObject.getValue("spans").jsonArray.map { it.jsonObject }
        val (decode, http, broken) = spans
        assertEquals(listOf("decode", "HTTP GET", "broken"), spans.map { it.getValue("name").jsonPrimitive.content })
        assertEquals(http.getValue("spanId"), decode.getValue("parentSpanId"))
        assertEquals(http.getValue("traceId"), decode.getValue("traceId"))
        assertFalse("parentSpanId" in http)
        assertEquals(listOf(1, 3, 1), spans.map { it.getValue("kind").jsonPrimitive.content.toInt() })
        assertEquals("1800000000000000005", http.getValue("startTimeUnixNano").jsonPrimitive.content)
        assertEquals("1800000001000000007", http.getValue("endTimeUnixNano").jsonPrimitive.content)
        assertTrue(http.getValue("startTimeUnixNano").jsonPrimitive.isString)
        assertEquals(
            mapOf(
                "http.request.method" to """{"stringValue":"GET"}""",
                "http.response.status_code" to """{"intValue":"200"}""",
                "ok" to """{"boolValue":true}""",
                "ratio" to """{"doubleValue":0.5}""",
            ),
            http.attributes(),
        )
        assertFalse("status" in http)
        assertEquals("""{"code":2}""", broken.getValue("status").toString())
        assertEquals("""{"stringValue":"IllegalStateException"}""", broken.attributes()["exception.type"])
    }

    @Test
    fun logsLeaveTheSameWay() = runTest {
        val exporter = exporter()
        val logger = ExportingLogger(exporter, clock = clock)

        logger.error("sync", "Could not send", IllegalArgumentException("bad row"))
        exporter.flush()

        val request = sent.single()
        assertEquals("https://acme.example.app/api/telemetry/v1/logs", request.url)
        val record = request.body.getValue("resourceLogs").jsonArray.single().jsonObject
            .getValue("scopeLogs").jsonArray.single().jsonObject.getValue("logRecords").jsonArray.single().jsonObject
        assertEquals("1800000000000000005", record.getValue("timeUnixNano").jsonPrimitive.content)
        assertEquals("17" to "ERROR", record.getValue("severityNumber").toString() to record.getValue("severityText").jsonPrimitive.content)
        assertEquals("""{"stringValue":"Could not send"}""", record.getValue("body").toString())
        assertEquals(
            mapOf(
                "log.tag" to """{"stringValue":"sync"}""",
                "exception.type" to """{"stringValue":"IllegalArgumentException"}""",
                "exception.message" to """{"stringValue":"bad row"}""",
            ),
            record.attributes(),
        )
    }

    @Test
    fun withNobodySignedInOrNoCollectorNothingIsKeptAndNothingBreaks() = runTest {
        val exporter = exporter()
        val tracer = RecordingTracer(exporter)

        endpoint = null
        tracer.trace("signed out") { }
        exporter.flush()
        endpoint = OtlpEndpoint("https://acme.example.app/api/telemetry")
        down = true
        tracer.trace("collector down") { }
        exporter.flush()
        down = false
        tracer.trace("back") { }
        exporter.flush()

        val names = sent.single().body.toString()
        assertTrue("back" in names)
        assertFalse("signed out" in names || "collector down" in names)
        assertEquals(null, sent.single().authorization)
    }
}
