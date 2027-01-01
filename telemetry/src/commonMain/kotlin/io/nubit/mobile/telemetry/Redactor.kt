package io.nubit.mobile.telemetry

/**
 * What may leave the phone in a span or an event. Telemetry is read by people who must not see a customer's data.
 */
public fun interface Redactor {
    /** The value to record under [key], or null to leave it out. */
    public fun redact(key: String, value: Any): Any?

    public companion object {
        public const val REDACTED: String = "[redacted]"

        /**
         * Hides what a key names as a secret or as a person's data, hides anything that looks like a token whatever
         * its key, cuts long texts, and drops what is not a text, a number or a flag.
         *
         * A key is read as its words (`customer_name`, `customerName` and `customer.name` are the same), so
         * `server.address` and `service.name` pass and `user.email` does not.
         */
        public val Default: Redactor = Redactor { key, value ->
            when {
                sensitive(key) -> REDACTED
                value is String -> if (TOKEN.containsMatchIn(value)) REDACTED else value.take(TEXT_LIMIT)
                value is Number || value is Boolean -> value
                else -> null
            }
        }

        private const val TEXT_LIMIT = 256

        /** Anywhere in the key, whatever separates its words. */
        private val PARTS = listOf(
            "password", "passwd", "secret", "token", "authorization", "cookie", "apikey", "email", "phone", "document",
            "customer", "username", "fullname", "firstname", "lastname", "birth",
        )

        /** Only as a whole word: `ruc` is not in `structure`. */
        private val WORDS = setOf("dni", "ruc", "card", "iban", "street", "ssn")

        private fun sensitive(key: String): Boolean {
            val words = buildString {
                key.forEachIndexed { index, char ->
                    // customerName is customer name.
                    if (char.isUpperCase() && index > 0 && key[index - 1].isLowerCase()) append(' ')
                    append(if (char.isLetterOrDigit()) char.lowercaseChar() else ' ')
                }
            }.split(' ').filter { it.isNotEmpty() }
            val joined = words.joinToString("")
            return PARTS.any { it in joined } || words.any { it in WORDS }
        }

        // A JWT, or an Authorization header's value.
        private val TOKEN = Regex("""eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}|(?i)\bbearer\s+\S+""")
    }
}

private val ID_SEGMENT = Regex(
    """^(\d+|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|[0-9a-fA-F]{16,}|[0-9A-HJKMNP-TV-Z]{26})$""",
)

/**
 * A path as telemetry may carry it: `/api/sales/4512/lines?customer=7` is `/api/sales/{id}/lines`. An id says which
 * sale or which person, and a thousand different paths cannot be counted together.
 */
public fun String.withoutIds(): String =
    substringBefore('?').substringBefore('#').split('/').joinToString("/") { if (ID_SEGMENT.matches(it)) "{id}" else it }

// [\s\S]: any character, line breaks too. The option that makes a dot do that is not in common Kotlin.
private val JSON_INPUT = Regex("JSON input:[\\s\\S]*?(?=\\n\\s+at |\\nCaused by: |$)")

/** A JSON error quotes the answer it could not read, with the customers in it: that part is taken out. */
public fun withoutPayload(text: String): String = text.replace(JSON_INPUT, "JSON input: <omitted>")
