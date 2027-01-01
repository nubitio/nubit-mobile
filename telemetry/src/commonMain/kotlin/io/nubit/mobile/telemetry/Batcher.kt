package io.nubit.mobile.telemetry

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Sends telemetry in groups, off the thread that produced it. What every exporter of the library is built on.
 *
 * Telemetry never costs the app: [add] returns at once, at most [capacity] items wait (the oldest go first when there
 * are more), and a group that [send] could not deliver is dropped, not retried.
 *
 * @param send may throw: whatever it throws, the group is gone.
 */
public class Batcher<T : Any>(
    scope: CoroutineScope,
    private val size: Int = 64,
    private val interval: Duration = 10.seconds,
    capacity: Int = 512,
    private val send: suspend (List<T>) -> Unit,
) {
    private class Flush(val done: CompletableDeferred<Unit>)

    // A flush that is dropped or lost must not leave its caller waiting.
    private val queue = Channel<Any>(capacity, BufferOverflow.DROP_OLDEST) { (it as? Flush)?.done?.complete(Unit) }

    init {
        scope.launch { run() }
    }

    public fun add(item: T) {
        queue.trySend(item)
    }

    /** Sends what is waiting now: before the app goes to the background. */
    public suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        queue.send(Flush(done))
        done.await()
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun run() {
        val group = mutableListOf<T>()
        while (true) {
            val first = queue.receive()
            // A group goes out when it is full, when it has waited long enough or when someone asks.
            val flush = first as? Flush ?: run {
                group += first as T
                withTimeoutOrNull(interval) {
                    var asked: Flush? = null
                    while (asked == null && group.size < size) {
                        val next = queue.receive()
                        if (next is Flush) asked = next else group += next as T
                    }
                    asked
                }
            }
            try {
                if (group.isNotEmpty()) {
                    val sending = group.toList()
                    group.clear()
                    deliver(sending)
                }
            } finally {
                flush?.done?.complete(Unit)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever went wrong, telemetry is not worth a crash.
    private suspend fun deliver(group: List<T>) {
        try {
            send(group)
        } catch (e: Exception) {
            // Dropped. A timeout inside send is a cancellation too: this one stops only when its own scope does.
            currentCoroutineContext().ensureActive()
        }
    }
}
