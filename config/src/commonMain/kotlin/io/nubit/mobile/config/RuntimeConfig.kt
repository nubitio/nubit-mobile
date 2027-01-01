package io.nubit.mobile.config

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.nubit.mobile.core.ApiError
import io.nubit.mobile.core.Outcome
import io.nubit.mobile.core.map
import io.nubit.mobile.network.NubitJson
import io.nubit.mobile.network.apiCall
import io.nubit.mobile.session.SecureStore
import io.nubit.mobile.session.Session
import io.nubit.mobile.session.Tenant
import io.nubit.mobile.session.UserDataCleaner
import io.nubit.mobile.telemetry.AnalyticsSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * What a company's server tells its apps at run time (`GET /api/runtime-config` of `nubitio/admin-bundle`): free-form
 * JSON, each backend with its own keys. So that turning something on or off needs no new build of the app.
 */
public class RuntimeConfig(public val json: JsonObject) {
    /** The value at a dotted path (`settings.ticketLineWidth`), or null. */
    public fun element(path: String): JsonElement? =
        path.split('.').fold<String, JsonElement?>(json) { at, key -> (at as? JsonObject)?.get(key) }

    public fun string(path: String): String? = (element(path) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    public fun int(path: String): Int? = (element(path) as? JsonPrimitive)?.intOrNull

    public fun boolean(path: String, default: Boolean = false): Boolean =
        (element(path) as? JsonPrimitive)?.booleanOrNull ?: default

    /** The part at [path] as the app's own type, or null when it is missing or has another shape. */
    public fun <T> decode(path: String, deserializer: DeserializationStrategy<T>): T? {
        val element = element(path) ?: return null
        return try {
            NubitJson.decodeFromJsonElement(deserializer, element)
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /**
     * Product analytics as the server has them (`telemetry`: key, host, tenant and, if not PostHog, provider), or
     * null when it has them off.
     */
    public fun analytics(): AnalyticsSettings? {
        val key = string("telemetry.key") ?: return null
        val host = string("telemetry.host") ?: return null
        val tenant = string("telemetry.tenant") ?: return null
        return AnalyticsSettings(string("telemetry.provider") ?: "posthog", key, host, tenant)
    }

    override fun equals(other: Any?): Boolean = other is RuntimeConfig && other.json == json

    override fun hashCode(): Int = json.hashCode()

    // It may carry the company's data.
    override fun toString(): String = "RuntimeConfig(${json.keys})"

    public companion object {
        /** Before the first answer: every key is missing. */
        public val Empty: RuntimeConfig = RuntimeConfig(JsonObject(emptyMap()))
    }
}

/**
 * The runtime config of the company signed in to. The last answer is kept on the phone, so the app starts the same
 * without connection, and is erased when the session ends: add this to the cleaners of `SessionManager`.
 *
 * @param client the session's.
 * @param store where the last answer is kept. It may carry the company's data: the app's secure storage.
 */
public class RuntimeConfigSource(
    private val client: HttpClient,
    private val store: SecureStore,
    private val path: String = "api/runtime-config",
) : UserDataCleaner {
    private val _config = MutableStateFlow(RuntimeConfig.Empty)

    /** [RuntimeConfig.Empty] until [restore] or [refresh] finds one. */
    public val config: StateFlow<RuntimeConfig> = _config.asStateFlow()

    /** What the phone kept of [tenant]: call it when the app starts with a session. */
    public fun restore(tenant: Tenant): RuntimeConfig {
        val kept = store.read(KEY)?.let(::decode)?.takeIf { it.tenant == tenant.origin }
        return RuntimeConfig(kept?.config ?: JsonObject(emptyMap())).also { _config.value = it }
    }

    /** Asks the server. When it cannot be reached, what there was stays. */
    public suspend fun refresh(session: Session): Outcome<RuntimeConfig, ApiError> {
        // The full address: if another company signed in meanwhile, this is not sent with its session.
        val answer = apiCall<JsonObject> { client.get("${session.tenant.origin}/$path") }
        return answer.map { json ->
            store.write(KEY, NubitJson.encodeToString(Kept.serializer(), Kept(session.tenant.origin, json)))
            RuntimeConfig(json).also { _config.value = it }
        }
    }

    override suspend fun clear() {
        store.remove(KEY)
        _config.value = RuntimeConfig.Empty
    }

    private fun decode(text: String): Kept? = try {
        NubitJson.decodeFromString(Kept.serializer(), text)
    } catch (e: SerializationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    @Serializable
    private class Kept(val tenant: String, val config: JsonObject)

    private companion object {
        const val KEY = "runtime_config"
    }
}
