package io.nubit.mobile.telemetry.posthog

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import io.nubit.mobile.telemetry.AnalyticsSettings
import io.nubit.mobile.telemetry.AnalyticsSink
import io.nubit.mobile.telemetry.Batcher
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * PostHog's events and screens over its HTTP API, with the app's own Ktor: the same on Android and iOS, and no SDK.
 *
 * It does not record the screen: [record] only tags the events with the flow. An app that needs recordings binds a
 * sink made with PostHog's own SDK on that platform.
 *
 * @param client a plain one, not the session's: PostHog must never get the session's token.
 * @param common sent with every event: `app` (android, ios), `app_version`, `build_type`.
 */
public class PostHogSink(
    private val client: HttpClient,
    scope: CoroutineScope,
    private val common: Map<String, String> = emptyMap(),
    private val clock: Clock = Clock.System,
    batchSize: Int = 32,
    interval: Duration = 15.seconds,
) : AnalyticsSink {
    private class Target(val host: String, val key: String, val distinctId: String, val tenant: String)

    private class Event(val target: Target, val name: String, val properties: Map<String, Any>, val time: Instant, val flow: String?)

    @Volatile
    private var target: Target? = null

    @Volatile
    private var flow: String? = null
    private val events = Batcher<Event>(scope, batchSize, interval) { group ->
        // Someone else may have signed in, on another company, while these waited.
        group.groupBy { it.target }.forEach { (target, own) -> send(target, own) }
    }

    override val provider: String = PROVIDER

    override fun start(settings: AnalyticsSettings, distinctId: String) {
        target = Target(settings.host.trimEnd('/'), settings.key, distinctId, settings.tenant)
    }

    override fun capture(name: String, properties: Map<String, Any>) {
        val current = target ?: return
        events.add(Event(current, name, properties, clock.now(), flow))
    }

    override fun screen(name: String): Unit = capture("\$screen", mapOf("\$screen_name" to name))

    override fun record(on: Boolean, flow: String?) {
        this.flow = if (on) flow else null
    }

    override fun reset() {
        target = null
        flow = null
    }

    /** Sends what is waiting: call it when the app goes to the background. */
    public suspend fun flush(): Unit = events.flush()

    private suspend fun send(target: Target, events: List<Event>) {
        val body = buildJsonObject {
            put("api_key", target.key)
            putJsonArray("batch") {
                events.forEach { event ->
                    addJsonObject {
                        put("event", event.name)
                        put("distinct_id", target.distinctId)
                        put("timestamp", event.time.toString())
                        putJsonObject("properties") {
                            put("tenant", target.tenant)
                            putJsonObject("\$groups") { put("company", target.tenant) }
                            common.forEach { (key, value) -> put(key, value) }
                            event.flow?.let { put("recorded_flow", it) }
                            event.properties.forEach { (key, value) ->
                                when (value) {
                                    is Boolean -> put(key, value)
                                    is Number -> put(key, value)
                                    else -> put(key, value.toString())
                                }
                            }
                        }
                    }
                }
            }
        }
        client.post("${target.host}/batch/") { setBody(TextContent(body.toString(), ContentType.Application.Json)) }
    }

    public companion object {
        /** The name the server gives this provider in the runtime config. */
        public const val PROVIDER: String = "posthog"
    }
}
