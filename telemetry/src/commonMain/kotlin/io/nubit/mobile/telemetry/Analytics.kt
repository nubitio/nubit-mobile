package io.nubit.mobile.telemetry

import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Which provider the company's server chose and how to reach it.
 *
 * @property key public: it ships to every phone.
 */
public class AnalyticsSettings(
    public val provider: String,
    public val key: String,
    public val host: String,
    public val tenant: String,
)

/**
 * An analytics provider. Everything specific to one (its SDK, its keys, how it masks a recording) stays in its
 * implementation: to change provider, write another and bind it. The events, the screens and when to record do not
 * change.
 */
public interface AnalyticsSink {
    /** The provider this one talks to, as the server names it; another provider's key is never used with it. */
    public val provider: String

    /** Sets the provider up and names the person. */
    public fun start(settings: AnalyticsSettings, distinctId: String)

    /** May be called from any thread. */
    public fun capture(name: String, properties: Map<String, Any>)

    public fun screen(name: String)

    /** Records the screen (masked) while on, inside a [flow]; off stops it. A provider without it does nothing. */
    public fun record(on: Boolean, flow: String?)

    /** On sign-out: the next person on this phone starts as someone new. */
    public fun reset()

    public object None : AnalyticsSink {
        override val provider: String = "none"

        override fun start(settings: AnalyticsSettings, distinctId: String): Unit = Unit

        override fun capture(name: String, properties: Map<String, Any>): Unit = Unit

        override fun screen(name: String): Unit = Unit

        override fun record(on: Boolean, flow: String?): Unit = Unit

        override fun reset(): Unit = Unit
    }
}

/**
 * What an app tells product analytics, in its own vocabulary: each app declares its events as subclasses.
 *
 * Properties are kinds, counts and flags. Never an amount, a name, a document number, an id or a message from the
 * server: those can carry a customer's data.
 */
public open class AnalyticsEvent(public val name: String, public val properties: Map<String, Any> = emptyMap())

/** Where a screen's logic reports what happened; [ProductAnalytics] in the app, [None] in its tests. */
public fun interface AnalyticsEvents {
    public fun capture(event: AnalyticsEvent)

    public companion object {
        public val None: AnalyticsEvents = AnalyticsEvents { }
    }
}

/**
 * What an app does with its analytics, whatever the provider: events and screens of the signed-in person, and
 * recordings only inside the flows support needs to watch, and [recordingTail] more after leaving one.
 *
 * The person is `<tenant>:<user id>`: no name or e-mail leaves the app. Before [start], and when the server chose a
 * provider this build does not have, everything is dropped. Properties go through [redactor].
 *
 * Call it from the main thread, except [capture].
 */
public class ProductAnalytics(
    private val sink: AnalyticsSink,
    private val scope: CoroutineScope,
    private val recordingTail: Duration = 2.minutes,
    private val redactor: Redactor = Redactor.Default,
) : AnalyticsEvents {
    @Volatile
    private var startedAs: String? = null

    @Volatile
    private var sending = false
    private var screen: String? = null
    private var flow: String? = null
    private var recording = false
    private var stop: Job? = null

    public val started: Boolean get() = startedAs != null

    public fun start(settings: AnalyticsSettings, userId: String) {
        val distinctId = "${settings.tenant}:$userId"
        if (startedAs == distinctId) return
        startedAs = distinctId
        sending = settings.provider == sink.provider
        if (!sending) return
        sink.start(settings, distinctId)
        screen?.let(sink::screen)
        apply()
    }

    override fun capture(event: AnalyticsEvent) {
        if (!sending) return
        val properties = buildMap { event.properties.forEach { (key, value) -> redactor.redact(key, value)?.let { put(key, it) } } }
        sink.capture(event.name, properties)
    }

    /** The screen in front of the person, by a name the app gives it, or null for none. */
    public fun setScreen(name: String?) {
        if (name == screen) return
        screen = name
        if (sending && name != null) sink.screen(name)
    }

    /** The flow on screen, or null: recording runs only inside one. */
    public fun setRecordedFlow(flow: String?) {
        if (flow == this.flow) return
        this.flow = flow
        apply()
    }

    /** On sign-out. */
    public fun reset() {
        screen = null
        if (startedAs == null) return
        stop?.cancel()
        stop = null
        recording = false
        startedAs = null
        if (sending) sink.reset()
        sending = false
    }

    private fun apply() {
        if (!sending) return
        val current = flow
        if (current != null) {
            stop?.cancel()
            stop = null
            recording = true
            sink.record(on = true, flow = current)
            return
        }
        if (recording && stop == null) {
            stop = scope.launch {
                delay(recordingTail)
                stop = null
                if (flow == null && sending) {
                    recording = false
                    sink.record(on = false, flow = null)
                }
            }
        }
    }
}
