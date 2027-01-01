package io.nubit.mobile.telemetry

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalCoroutinesApi::class)
class TelemetryTest {
    private val spans = mutableListOf<FinishedSpan>()
    private val tracer = RecordingTracer({ spans += it }, random = Random(7))

    @Test
    fun aSpanInsideAnotherIsItsChild() = runTest {
        val answer = tracer.trace("sale", mapOf("lines" to 3)) { outer ->
            assertEquals(outer.context?.spanId, currentSpan()?.spanId)
            tracer.trace("print") { inner ->
                inner.set("copies", 2)
                assertEquals(outer.context?.traceId, inner.context?.traceId)
            }
            // Another coroutine started inside is part of the same trace.
            coroutineScope { async { tracer.trace("sync") { } }.await() }
            "done"
        }

        assertEquals("done", answer)
        assertNull(currentSpan())
        assertEquals(listOf("print", "sync", "sale"), spans.map { it.name })
        val sale = spans.last()
        assertNull(sale.parentSpanId)
        assertEquals(mapOf<String, Any>("lines" to 3), sale.attributes)
        assertEquals(listOf(sale.context.spanId, sale.context.spanId), spans.take(2).map { it.parentSpanId })
        assertEquals(setOf(sale.context.traceId), spans.map { it.context.traceId }.toSet())
        assertEquals(3, spans.map { it.context.spanId }.toSet().size)
        assertTrue(Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-01").matches(sale.context.traceparent))
        assertTrue(spans.none { it.failed })
    }

    @Test
    fun twoTracesDoNotShareAnId() = runTest {
        tracer.trace("one") { }
        tracer.trace("two") { }

        assertNotEquals(spans[0].context.traceId, spans[1].context.traceId)
    }

    @Test
    fun aBlockThatThrowsIsRecordedWithoutWhatItQuotes() = runTest {
        val error = IllegalStateException("Unexpected JSON token at offset 4\nJSON input: {\"dni\":\"44556677\"}")

        assertFailsWith<IllegalStateException> { tracer.trace("load") { throw error } }

        val span = spans.single()
        assertTrue(span.failed)
        assertEquals("IllegalStateException", span.attributes["exception.type"])
        assertEquals("Unexpected JSON token at offset 4\nJSON input: <omitted>", span.attributes["exception.message"])
    }

    @Test
    fun aCancelledBlockIsNotAFailure() = runTest {
        val job = launch { tracer.trace("wait") { awaitCancellation() } }
        runCurrent()
        job.cancelAndJoin()

        assertEquals(mapOf<String, Any>("cancelled" to true), spans.single().attributes)
        assertFalse(spans.single().failed)
    }

    @Test
    fun whatNamesAPersonOrASecretDoesNotLeave() = runTest {
        tracer.trace(
            "request",
            mapOf(
                "http.request.method" to "GET",
                "user.email" to "ana@example.com",
                "Authorization" to "Bearer abc",
                "note" to "sent with bearer abc.def-ghi",
                "jwt" to "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig",
                "long" to "x".repeat(1000),
                "items" to listOf("not", "a", "scalar"),
                "ok" to true,
                "server.address" to "acme.example.app",
                "service.name" to "skeleton",
                "structure" to "tree",
                "customerName" to "Ana",
                "customer.ruc" to "20123456789",
                "api-key" to "k",
                "card_last4" to "4242",
            ),
        ) { }

        val attributes = spans.single().attributes
        assertEquals("GET", attributes["http.request.method"])
        assertEquals(Redactor.REDACTED, attributes["user.email"])
        assertEquals(Redactor.REDACTED, attributes["Authorization"])
        assertEquals(Redactor.REDACTED, attributes["note"])
        assertEquals(Redactor.REDACTED, attributes["jwt"])
        assertEquals(256, (attributes["long"] as String).length)
        assertFalse("items" in attributes)
        assertEquals(true, attributes["ok"])
        assertEquals(listOf<Any?>("acme.example.app", "skeleton", "tree"), listOf("server.address", "service.name", "structure").map { attributes[it] })
        assertEquals(
            setOf<Any?>(Redactor.REDACTED),
            listOf("customerName", "customer.ruc", "api-key", "card_last4").map { attributes[it] }.toSet(),
        )
    }

    @Test
    fun aPathIsCountedWithoutItsIds() {
        assertEquals("/api/sales/{id}/lines", "/api/sales/4512/lines?customer=7".withoutIds())
        assertEquals("/api/leads/{id}", "/api/leads/0f8fad5b-d9cb-469f-a165-70867728950e".withoutIds())
        assertEquals("/api/files/{id}", "/api/files/9f86d081884c7d659a2feae0c55ad015".withoutIds())
        assertEquals("api/products", "api/products#top".withoutIds())
        assertEquals("/api/v1/update-check/com.acme.app", "/api/v1/update-check/com.acme.app".withoutIds())
    }

    @Test
    fun withNoTracerTheBlockRunsTheSame() = runTest {
        assertEquals(5, Tracer.None.trace("anything") { span -> span.set("a", 1).let { span.context?.hashCode() ?: 5 } })
    }

    @Test
    fun onlyWhatMattersIsSentFromTheLog() {
        val sent = mutableListOf<LogRecord>()
        val local = mutableListOf<String>()
        val logger = ExportingLogger(
            exporter = { sent += it },
            local = object : Logger {
                override fun log(level: LogLevel, tag: String, message: String, error: Throwable?) {
                    local += "$level $tag $message"
                }
            },
            clock = FixedClock,
        )

        logger.debug("sync", "started")
        logger.info("sync", "42 rows")
        logger.warn("sync", "slow")
        logger.error("sync", "failed", IllegalArgumentException("JSON input: {\"name\":\"Ana\"}"))

        assertEquals(listOf("Debug sync started", "Info sync 42 rows", "Warn sync slow", "Error sync failed"), local)
        assertEquals(listOf(LogLevel.Warn, LogLevel.Error), sent.map { it.level })
        assertEquals("IllegalArgumentException" to "JSON input: <omitted>", sent.last().errorType to sent.last().errorMessage)
        assertEquals(FixedClock.now(), sent.last().time)
    }

    private class Sink : AnalyticsSink {
        val calls = mutableListOf<String>()
        override val provider = "posthog"

        override fun start(settings: AnalyticsSettings, distinctId: String) {
            calls += "start $distinctId"
        }

        override fun capture(name: String, properties: Map<String, Any>) {
            calls += "capture $name $properties"
        }

        override fun screen(name: String) {
            calls += "screen $name"
        }

        override fun record(on: Boolean, flow: String?) {
            calls += "record $on $flow"
        }

        override fun reset() {
            calls += "reset"
        }
    }

    private class SaleCompleted(lines: Int, customer: String) :
        AnalyticsEvent("sale_completed", mapOf("lines" to lines, "customer_name" to customer))

    private fun settings(provider: String = "posthog") = AnalyticsSettings(provider, "phc_key", "https://eu.posthog.com", "acme")

    @Test
    fun analyticsKnowsThePersonOnlyByAnOpaqueIdAndDropsWhatComesBefore() = runTest {
        val sink = Sink()
        val analytics = ProductAnalytics(sink, backgroundScope)

        analytics.capture(SaleCompleted(1, "Ana"))
        analytics.setScreen("home")
        assertEquals(emptyList(), sink.calls)
        assertFalse(analytics.started)

        analytics.start(settings(), "17")
        analytics.start(settings(), "17")
        analytics.capture(SaleCompleted(2, "Ana"))
        analytics.setScreen("home")
        analytics.setScreen("sale")
        analytics.reset()
        analytics.capture(SaleCompleted(3, "Ana"))

        assertEquals(
            listOf(
                "start acme:17",
                "screen home",
                "capture sale_completed {lines=2, customer_name=[redacted]}",
                "screen sale",
                "reset",
            ),
            sink.calls,
        )
    }

    @Test
    fun aProviderThisBuildDoesNotHaveGetsNothing() = runTest {
        val sink = Sink()
        val analytics = ProductAnalytics(sink, backgroundScope)

        analytics.start(settings(provider = "mixpanel"), "17")
        analytics.capture(SaleCompleted(1, "Ana"))
        analytics.setRecordedFlow("checkout")
        analytics.reset()

        assertTrue(analytics.started.not())
        assertEquals(emptyList(), sink.calls)
    }

    @Test
    fun recordingRunsInsideAFlowAndALittleAfter() = runTest {
        val sink = Sink()
        val analytics = ProductAnalytics(sink, backgroundScope, recordingTail = 2.minutes)
        analytics.start(settings(), "17")
        sink.calls.clear()

        analytics.setRecordedFlow("checkout")
        analytics.setRecordedFlow(null)
        advanceTimeBy(1.minutes)
        assertEquals(listOf("record true checkout"), sink.calls)

        // Back in a flow before the tail ends: it never stopped.
        analytics.setRecordedFlow("refund")
        analytics.setRecordedFlow(null)
        advanceTimeBy(1.minutes)
        assertEquals(listOf("record true checkout", "record true refund"), sink.calls)

        advanceTimeBy(1.minutes + 1.seconds)
        assertEquals("record false null", sink.calls.last())
    }

    @Test
    fun telemetryGoesOutInGroupsAndNeverCostsTheApp() = runTest {
        val groups = mutableListOf<List<Int>>()
        var failing = false
        val batcher = Batcher<Int>(backgroundScope, size = 3, interval = 10.seconds, capacity = 5) {
            if (failing) error("The collector is down")
            groups += it
        }
        runCurrent()

        // Full: it goes at once.
        listOf(1, 2, 3).forEach(batcher::add)
        runCurrent()
        assertEquals(listOf(listOf(1, 2, 3)), groups)

        // Not full: it goes when it has waited long enough.
        batcher.add(4)
        advanceTimeBy(9.seconds)
        assertEquals(1, groups.size)
        advanceTimeBy(2.seconds)
        assertEquals(listOf(4), groups.last())

        // Or when asked.
        batcher.add(5)
        batcher.flush()
        assertEquals(listOf(5), groups.last())
        batcher.flush()
        assertEquals(3, groups.size)

        // A group that cannot be delivered is dropped, and the next one goes.
        failing = true
        batcher.add(6)
        batcher.flush()
        failing = false
        batcher.add(7)
        batcher.flush()
        assertEquals(listOf(7), groups.last())
    }

    @Test
    fun whenTooMuchWaitsTheOldestGoesFirst() = runTest {
        val groups = mutableListOf<List<Int>>()
        val batcher = Batcher<Int>(backgroundScope, size = 100, capacity = 3) { groups += it }

        // Nothing is running yet: only three can wait.
        (1..10).forEach(batcher::add)
        runCurrent()
        batcher.flush()

        assertEquals(listOf(8, 9, 10), groups.flatten())
    }

    @Test
    fun aSendThatTimesOutDoesNotStopTheRest() = runTest {
        val groups = mutableListOf<List<Int>>()
        val batcher = Batcher<Int>(backgroundScope) {
            if (1 in it) withTimeout(1.seconds) { awaitCancellation() }
            groups += it
        }

        batcher.add(1)
        batcher.flush()
        batcher.add(2)
        batcher.flush()

        assertEquals(listOf(listOf(2)), groups)
    }
}

private object FixedClock : kotlin.time.Clock {
    override fun now() = kotlin.time.Instant.fromEpochMilliseconds(1_800_000_000_000)
}
