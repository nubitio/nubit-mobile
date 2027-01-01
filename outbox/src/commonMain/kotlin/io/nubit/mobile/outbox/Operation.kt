package io.nubit.mobile.outbox

import kotlin.time.Instant

/**
 * Whose operations: they are sent only from a session of the same [tenant] and [lane].
 *
 * @property lane what else the server takes from the session, such as the branch or the user. An operation sent from
 * another lane would be recorded in the wrong place.
 */
public data class OutboxScope(val tenant: String, val lane: String = "")

/** Something done without connection that the server does not have yet. */
public data class Operation(
    /** Sent as `Idempotency-Key`, the same on every attempt: the server answers a repeat with what it already did. */
    val key: String,
    val scope: OutboxScope,
    /** What it is, in the app's words: `payment`, `sale`... */
    val kind: String,
    /** What is sent, exactly as it was queued. */
    val body: String,
    val createdAt: Instant,
    /** The operation that must reach the server before this one. */
    val dependsOn: String? = null,
    /** What the server answered to [dependsOn], as its [Delivery.Delivered.result]. Only while sending. */
    val dependencyResult: String? = null,
    val status: Status = Status.Pending,
    /** Times it was sent. Above zero, the server may already have it. */
    val attempts: Int = 0,
    /** Why it was refused, or what stopped the last attempt; null when nobody said. */
    val error: String? = null,
) {
    public enum class Status {
        Pending,

        /** The server will not take it as it is. It waits for a person: [Outbox.retry] or [Outbox.discard]. */
        Refused,
    }

    // The body has personal data: it stays out of the logs.
    override fun toString(): String = "Operation(key=$key, kind=$kind, status=$status, attempts=$attempts)"

    public companion object {
        /**
         * The [error] of an operation whose content was sealed and cannot be opened on this device any more: the key
         * was lost, or the file was changed by hand. It is never sent; only [Outbox.discard] is left.
         */
        public const val UNREADABLE: String = "nubit.outbox.unreadable"
    }
}
