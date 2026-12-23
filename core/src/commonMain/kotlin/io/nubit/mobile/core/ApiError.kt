package io.nubit.mobile.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Why a call to a Nubit backend failed. [message] is the server's own words, when it gave any. */
public sealed interface ApiError {
    public val message: String? get() = null

    /** The server was not reached, or did not answer in time. What was asked may still have been done. */
    public data object Offline : ApiError

    /** 401: the session is over, or the credentials were refused. */
    public data class Unauthorized(override val message: String?) : ApiError

    /** 402: the company can only pay (trial over, or subscription suspended). */
    public data class PaymentRequired(override val message: String?) : ApiError

    /** 403: the role may not do it. */
    public data class Forbidden(override val message: String?) : ApiError

    /** The server refused the data; [violations] says which fields. */
    public data class Invalid(override val message: String?, val violations: List<Violation>) : ApiError

    public data class Http(val status: Int, override val message: String?) : ApiError

    /** The answer was not what the app expected. */
    public data class Unexpected(val cause: Throwable) : ApiError

    public companion object {
        /** Reads API Platform's error body (RFC 7807 or Hydra). A body that is not JSON only loses the message. */
        public fun fromResponse(status: Int, body: String): ApiError {
            val json = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            val message = listOf("detail", "hydra:description", "message", "error")
                .firstNotNullOfOrNull { json?.text(it) }
            val violations = (json?.get("violations") as? JsonArray).orEmpty().mapNotNull { item ->
                (item as? JsonObject)?.let { Violation(it.text("propertyPath").orEmpty(), it.text("message").orEmpty()) }
            }
            return when {
                status == 401 -> Unauthorized(message)
                status == 402 -> PaymentRequired(message)
                status == 403 -> Forbidden(message)
                status == 422 || violations.isNotEmpty() -> Invalid(message, violations)
                else -> Http(status, message)
            }
        }

        private fun JsonObject.text(key: String): String? =
            (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }
}

public data class Violation(val field: String, val message: String)
