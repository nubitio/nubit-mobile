package io.nubit.mobile.security

import io.nubit.mobile.telemetry.FinishedSpan
import io.nubit.mobile.telemetry.LogLevel
import io.nubit.mobile.telemetry.Logger
import io.nubit.mobile.telemetry.RecordingTracer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SecurityTest {
    private val spans = mutableListOf<FinishedSpan>()
    private val lines = mutableListOf<String>()
    private val logger = object : Logger {
        override fun log(level: LogLevel, tag: String, message: String, error: Throwable?) {
            lines += "$level $tag $message"
        }
    }

    private fun reporter(check: DeviceCheck) = DeviceCheckReporter(check, RecordingTracer({ spans += it }), logger)

    @Test
    fun whatTheCheckFindsIsReportedAndBlocksNothing() = runTest {
        val signals = reporter { DeviceSignals(trusted = false, findings = setOf("root", "hooking")) }.run()

        assertEquals(false to setOf("root", "hooking"), signals.trusted to signals.findings)
        assertEquals("device.check", spans.single().name)
        assertEquals(
            mapOf<String, Any>("device.trusted" to false, "device.finding.root" to true, "device.finding.hooking" to true),
            spans.single().attributes,
        )
        assertEquals(listOf("Warn security Device not trusted: hooking, root"), lines)
    }

    @Test
    fun aTrustedPhoneIsASpanAndNoWarning() = runTest {
        assertTrue(reporter(DeviceCheck.None).run().trusted)

        assertEquals(mapOf<String, Any>("device.trusted" to true), spans.single().attributes)
        assertTrue(lines.isEmpty())
    }

    @Test
    fun aCheckThatBreaksDoesNotBreakTheApp() = runTest {
        val signals = reporter { error("The native library did not load") }.run()

        assertEquals(true to setOf(DeviceCheckReporter.CHECK_FAILED), signals.trusted to signals.findings)
        assertEquals(true, spans.single().attributes["device.finding.check_failed"])
        assertEquals(false, spans.single().failed)
        assertTrue(DeviceCheckReporter(DeviceCheck { DeviceSignals(false, setOf("root")) }).run().findings == setOf("root"))
    }
}
