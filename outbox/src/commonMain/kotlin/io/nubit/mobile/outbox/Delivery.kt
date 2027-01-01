package io.nubit.mobile.outbox

import io.nubit.mobile.core.ApiError

/** The header that carries [Operation.key]. */
public const val IDEMPOTENCY_HEADER: String = "Idempotency-Key"

/** What came of sending one operation. */
public sealed interface Delivery {
    /**
     * The server has it, done now or on an earlier attempt.
     *
     * @property result what the operations that depend on this one need, such as the id the server gave it.
     */
    public data class Delivered(val result: String? = null) : Delivery

    /** The server will not take it as it is. The rest of the queue goes on. */
    public data class Refused(val reason: String?) : Delivery

    /** Nothing wrong with the operation: no connection, a server that is down, a session that is over. */
    public data class NotNow(val reason: String?) : Delivery

    public companion object {
        /** Tells a refusal of this operation from something that would stop any other too. */
        public fun of(error: ApiError): Delivery = when (error) {
            is ApiError.Forbidden, is ApiError.Invalid -> Refused(error.message)
            is ApiError.Http ->
                // A server that says when to come back is not refusing: a 409 with `Retry-After` is how a backend
                // answers a key whose first request is still being handled.
                if (error.status in CLIENT_ERRORS && error.status !in PASSING && error.retryAfterSeconds == null) {
                    Refused(error.message)
                } else {
                    NotNow(error.message)
                }
            ApiError.Offline,
            is ApiError.Unauthorized,
            is ApiError.PaymentRequired,
            is ApiError.Unexpected,
            -> NotNow(error.message)
        }

        private val CLIENT_ERRORS = 400..499

        /** Session over, company suspended, time out, too early and too many requests. */
        private val PASSING = setOf(401, 402, 408, 425, 429)
    }
}

/**
 * Sends one operation, with its key in [IDEMPOTENCY_HEADER].
 *
 * If the app keeps the server's answer (an id), save it here, before returning [Delivery.Delivered]: if the app closes
 * in between, the operation is sent again and the server repeats the answer.
 */
public fun interface OperationSender {
    public suspend fun send(operation: Operation): Delivery
}

/**
 * How a round of sending went.
 *
 * @property waiting operations left because the one they depend on was refused.
 * @property retryLater it stopped before the end: ask again in a while.
 */
public data class DeliveryReport(
    val delivered: Int,
    val refused: Int,
    val waiting: Int,
    val retryLater: Boolean,
)
