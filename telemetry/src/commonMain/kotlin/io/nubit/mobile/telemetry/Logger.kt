package io.nubit.mobile.telemetry

import kotlin.time.Clock
import kotlin.time.Instant

public enum class LogLevel { Debug, Info, Warn, Error }

/**
 * Where an app writes its logs. The library itself never writes one: it returns what happened, and the app decides
 * what is worth a line.
 */
public interface Logger {
    public fun log(level: LogLevel, tag: String, message: String, error: Throwable? = null)

    public object None : Logger {
        override fun log(level: LogLevel, tag: String, message: String, error: Throwable?): Unit = Unit
    }
}

public fun Logger.debug(tag: String, message: String): Unit = log(LogLevel.Debug, tag, message)

public fun Logger.info(tag: String, message: String): Unit = log(LogLevel.Info, tag, message)

public fun Logger.warn(tag: String, message: String, error: Throwable? = null): Unit = log(LogLevel.Warn, tag, message, error)

public fun Logger.error(tag: String, message: String, error: Throwable? = null): Unit = log(LogLevel.Error, tag, message, error)

/** A log line on its way out of the phone. Of its error it keeps the type and the message, never the answer quoted. */
public class LogRecord(
    public val time: Instant,
    public val level: LogLevel,
    public val tag: String,
    public val message: String,
    public val errorType: String?,
    public val errorMessage: String?,
)

/** Takes each line as it is written. It must not block and must not throw. */
public fun interface LogExporter {
    public fun export(record: LogRecord)
}

/**
 * Sends lines of [minLevel] and above to [exporter], and every line to [local] (the console of a debug build).
 */
public class ExportingLogger(
    private val exporter: LogExporter,
    private val minLevel: LogLevel = LogLevel.Warn,
    private val local: Logger = Logger.None,
    private val clock: Clock = Clock.System,
) : Logger {
    override fun log(level: LogLevel, tag: String, message: String, error: Throwable?) {
        local.log(level, tag, message, error)
        if (level < minLevel) return
        exporter.export(
            LogRecord(
                time = clock.now(),
                level = level,
                tag = tag,
                message = withoutPayload(message).take(MESSAGE_LIMIT),
                errorType = error?.let { it::class.simpleName ?: "Throwable" },
                errorMessage = error?.message?.let { withoutPayload(it).take(MESSAGE_LIMIT) },
            ),
        )
    }

    private companion object {
        const val MESSAGE_LIMIT = 1024
    }
}

/**
 * Where failures the person did not see go: Crashlytics, Sentry, or [None]. Each app binds its provider; the Swift
 * side of one lives in the app.
 */
public interface CrashReporter {
    /** An error the app recovered from. */
    public fun record(error: Throwable, context: Map<String, Any> = emptyMap())

    /** What happened just before, to read next to the crash. Nothing of a customer. */
    public fun breadcrumb(message: String)

    /** Who had the app open: an opaque id, never a name or an e-mail. Null on sign-out. */
    public fun setUser(id: String?)

    public object None : CrashReporter {
        override fun record(error: Throwable, context: Map<String, Any>): Unit = Unit

        override fun breadcrumb(message: String): Unit = Unit

        override fun setUser(id: String?): Unit = Unit
    }
}
