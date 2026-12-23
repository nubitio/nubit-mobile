package io.nubit.mobile.outbox

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Sends while the app is open, waiting twice as long each time the server cannot be reached.
 *
 * With the app closed, Android's WorkManager or iOS's background tasks do it, each app with its own: they call the same
 * [Outbox], which takes one round at a time.
 *
 * @param deliver a round: [Outbox.deliver] for the current session, or null when nobody is signed in.
 */
public class OutboxRunner(
    scope: CoroutineScope,
    private val firstRetry: Duration = 15.seconds,
    private val lastRetry: Duration = 15.minutes,
    private val deliver: suspend () -> DeliveryReport?,
) {
    private val requests = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch { for (request in requests) deliverAll() }
    }

    /** Sends now: call it after queueing, when the connection is back and when the app comes to the front. */
    public fun request() {
        requests.trySend(Unit)
    }

    private suspend fun deliverAll() {
        var wait = firstRetry
        while (deliver()?.retryLater == true) {
            val asked = withTimeoutOrNull(wait) { requests.receive() } != null
            wait = if (asked) firstRetry else (wait * 2).coerceAtMost(lastRetry)
        }
    }
}
