package io.nubit.mobile.telemetry

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Which trace a span belongs to and which span it is, as W3C Trace Context names them. */
public class SpanContext(public val traceId: String, public val spanId: String) {
    /** The value of the `traceparent` header: the server continues the same trace. */
    public val traceparent: String get() = "00-$traceId-$spanId-01"
}

/** The span of a traced block. */
public interface Span {
    /** Null where tracing is off. */
    public val context: SpanContext?

    /** @param value a String, Long, Int, Double or Boolean. It goes through the tracer's [Redactor]. */
    public fun set(key: String, value: Any)

    /** Marks the span as failed. A block that throws is marked by itself. */
    public fun fail(error: Throwable? = null)

    public object None : Span {
        override val context: SpanContext? get() = null

        override fun set(key: String, value: Any): Unit = Unit

        override fun fail(error: Throwable?): Unit = Unit
    }
}

/** Where spans go. [None] until an app sets one: the library works the same without. */
public interface Tracer {
    /** Runs [block] inside a span. A span started inside another one is its child. */
    public suspend fun <T> trace(name: String, attributes: Map<String, Any> = emptyMap(), block: suspend (Span) -> T): T

    public object None : Tracer {
        override suspend fun <T> trace(name: String, attributes: Map<String, Any>, block: suspend (Span) -> T): T =
            block(Span.None)
    }
}

/**
 * A span that has ended.
 *
 * @property parentSpanId null for the first span of a trace.
 * @property failed the block threw, or [Span.fail] was called.
 */
public class FinishedSpan(
    public val name: String,
    public val context: SpanContext,
    public val parentSpanId: String?,
    public val start: Instant,
    public val end: Instant,
    public val attributes: Map<String, Any>,
    public val failed: Boolean,
)

/** Takes each span as it ends. It must not block and must not throw: it runs where the traced block ran. */
public fun interface SpanExporter {
    public fun export(span: FinishedSpan)
}

/**
 * A tracer with no SDK behind it: the same on Android and iOS. It keeps nothing; every span goes to [exporter] when
 * it ends.
 *
 * Of an exception it records the type and the message, without what a JSON error quotes of the answer it could not
 * read.
 */
public class RecordingTracer(
    private val exporter: SpanExporter,
    private val redactor: Redactor = Redactor.Default,
    private val clock: Clock = Clock.System,
    private val random: Random = Random.Default,
) : Tracer {
    override suspend fun <T> trace(name: String, attributes: Map<String, Any>, block: suspend (Span) -> T): T {
        val parent = currentCoroutineContext()[ActiveSpan]?.context
        val span = Recording(name, SpanContext(parent?.traceId ?: hex(TRACE_ID_BYTES), hex(SPAN_ID_BYTES)), parent?.spanId)
        attributes.forEach { (key, value) -> span.set(key, value) }
        try {
            return withContext(ActiveSpan(span.context)) { block(span) }
        } catch (e: CancellationException) {
            span.set("cancelled", true)
            throw e
        } catch (e: Throwable) {
            span.fail(e)
            throw e
        } finally {
            exporter.export(span.finish())
        }
    }

    private fun hex(bytes: Int): String = random.nextBytes(bytes).joinToString("") { (it.toInt() and BYTE).toString(HEX).padStart(2, '0') }

    private inner class Recording(val name: String, override val context: SpanContext, val parentSpanId: String?) : Span {
        private val start = clock.now()

        // A block may set attributes from several threads.
        private val attributes = MutableStateFlow<Map<String, Any>>(emptyMap())
        private val failed = MutableStateFlow(false)

        override fun set(key: String, value: Any) {
            val safe = redactor.redact(key, value) ?: return
            attributes.update { it + (key to safe) }
        }

        override fun fail(error: Throwable?) {
            failed.value = true
            if (error == null) return
            attributes.update {
                it + mapOf(
                    "exception.type" to (error::class.simpleName ?: "Throwable"),
                    "exception.message" to withoutPayload(error.message.orEmpty()).take(MESSAGE_LIMIT),
                )
            }
        }

        fun finish() = FinishedSpan(name, context, parentSpanId, start, clock.now(), attributes.value, failed.value)
    }

    private companion object {
        const val TRACE_ID_BYTES = 16
        const val SPAN_ID_BYTES = 8
        const val BYTE = 0xff
        const val HEX = 16
        const val MESSAGE_LIMIT = 512
    }
}

/** The span a coroutine is running in. */
private class ActiveSpan(val context: SpanContext) : AbstractCoroutineContextElement(ActiveSpan) {
    companion object Key : CoroutineContext.Key<ActiveSpan>
}

/** The span this coroutine runs in, or null: what a log line or a crash report can name to be found next to it. */
public suspend fun currentSpan(): SpanContext? = currentCoroutineContext()[ActiveSpan]?.context
