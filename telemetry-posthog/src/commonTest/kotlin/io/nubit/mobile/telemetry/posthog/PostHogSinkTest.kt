package io.nubit.mobile.telemetry.posthog

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.nubit.mobile.telemetry.AnalyticsEvent
import io.nubit.mobile.telemetry.AnalyticsSettings
import io.nubit.mobile.telemetry.ProductAnalytics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class PostHogSinkTest {
    private val sent = mutableListOf<Pair<String, JsonObject>>()
    private val client = HttpClient(
        MockEngine { request ->
            sent += request.url.toString() to Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            respond("{}")
        },
    )
    private val clock = object : Clock {
        override fun now() = Instant.parse("2027-01-01T15:00:00Z")
    }

    private class SaleCompleted(lines: Int, offline: Boolean) :
        AnalyticsEvent("sale_completed", mapOf("lines" to lines, "offline" to offline, "payment" to "cash"))

    @Test
    fun eventsGoToTheCompanysPostHogUnderAnOpaquePerson() = runTest {
        val sink = PostHogSink(client, backgroundScope, common = mapOf("app" to "ios", "app_version" to "1.2.0"), clock = clock)
        val analytics = ProductAnalytics(sink, backgroundScope)

        analytics.capture(SaleCompleted(1, false))
        analytics.start(AnalyticsSettings(PostHogSink.PROVIDER, "phc_key", "https://eu.i.posthog.com/", "acme"), "17")
        analytics.setScreen("sale")
        analytics.setRecordedFlow("checkout")
        analytics.capture(SaleCompleted(3, true))
        sink.flush()

        val (url, body) = sent.single()
        assertEquals("https://eu.i.posthog.com/batch/", url)
        assertEquals("phc_key", body.getValue("api_key").jsonPrimitive.content)
        val batch = body.getValue("batch").jsonArray.map { it.jsonObject }
        assertEquals(listOf("\$screen", "sale_completed"), batch.map { it.getValue("event").jsonPrimitive.content })
        assertEquals(setOf("acme:17"), batch.map { it.getValue("distinct_id").jsonPrimitive.content }.toSet())
        assertEquals("2027-01-01T15:00:00Z", batch[0].getValue("timestamp").jsonPrimitive.content)
        assertEquals(
            """{"tenant":"acme","${'$'}groups":{"company":"acme"},"app":"ios","app_version":"1.2.0","${'$'}screen_name":"sale"}""",
            batch[0].getValue("properties").toString(),
        )
        assertEquals(
            """{"tenant":"acme","${'$'}groups":{"company":"acme"},"app":"ios","app_version":"1.2.0","recorded_flow":"checkout","lines":3,"offline":true,"payment":"cash"}""",
            batch[1].getValue("properties").toString(),
        )
    }

    @Test
    fun afterSignOutNothingIsSentAndTheNextPersonIsSomeoneElse() = runTest {
        val sink = PostHogSink(client, backgroundScope, clock = clock)
        val analytics = ProductAnalytics(sink, backgroundScope)
        val settings = AnalyticsSettings(PostHogSink.PROVIDER, "phc_key", "https://eu.i.posthog.com", "acme")

        analytics.start(settings, "17")
        analytics.capture(SaleCompleted(1, false))
        analytics.reset()
        analytics.capture(SaleCompleted(2, false))
        analytics.start(AnalyticsSettings(PostHogSink.PROVIDER, "phc_other", "https://us.i.posthog.com", "globex"), "4")
        analytics.capture(SaleCompleted(3, false))
        sink.flush()

        assertEquals(listOf("https://eu.i.posthog.com/batch/", "https://us.i.posthog.com/batch/"), sent.map { it.first })
        val people = sent.map { (_, body) -> body.getValue("batch").jsonArray.map { it.jsonObject.getValue("distinct_id").jsonPrimitive.content } }
        assertEquals(listOf(listOf("acme:17"), listOf("globex:4")), people)
        assertEquals(listOf("phc_key", "phc_other"), sent.map { it.second.getValue("api_key").jsonPrimitive.content })
    }
}
