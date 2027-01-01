package io.nubit.mobile.security

import io.nubit.mobile.telemetry.Logger
import io.nubit.mobile.telemetry.Tracer
import io.nubit.mobile.telemetry.warn
import kotlinx.coroutines.CancellationException

/**
 * What a check found of the phone and of the app installed on it.
 *
 * @property trusted nothing was found that says the app or the phone was tampered with.
 * @property findings each thing found, by a short name (`root`, `hooking`, `signature`): never a value of the phone.
 */
public class DeviceSignals(public val trusted: Boolean, public val findings: Set<String> = emptySet()) {
    override fun toString(): String = "DeviceSignals(trusted=$trusted, findings=$findings)"

    public companion object {
        public val Trusted: DeviceSignals = DeviceSignals(true)
    }
}

/**
 * Looks at the phone. Takya on Android (`security-takya`); nothing on iOS, where an app cannot look.
 *
 * It only says what it found. What to do about it is a decision of each build (Takya's policy) and of the server.
 */
public fun interface DeviceCheck {
    public suspend fun check(): DeviceSignals

    public companion object {
        /** Where there is nothing to look with: every phone is trusted. */
        public val None: DeviceCheck = DeviceCheck { DeviceSignals.Trusted }
    }
}

/**
 * Runs a [DeviceCheck] and tells telemetry what it found: a span named `device.check` with one flag per finding, and
 * a warning in the log when the phone is not trusted.
 *
 * It blocks nothing and never throws: a check that breaks is reported as the finding `check_failed` on a phone that
 * stays trusted.
 */
public class DeviceCheckReporter(
    private val check: DeviceCheck,
    private val tracer: Tracer = Tracer.None,
    private val logger: Logger = Logger.None,
) {
    @Suppress("TooGenericExceptionCaught") // Whatever the check throws, the app goes on.
    public suspend fun run(): DeviceSignals = tracer.trace("device.check") { span ->
        val signals = try {
            check.check()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DeviceSignals(trusted = true, findings = setOf(CHECK_FAILED))
        }
        span.set("device.trusted", signals.trusted)
        signals.findings.forEach { span.set("device.finding.$it", true) }
        if (!signals.trusted) logger.warn("security", "Device not trusted: ${signals.findings.sorted().joinToString()}")
        signals
    }

    public companion object {
        public const val CHECK_FAILED: String = "check_failed"
    }
}
