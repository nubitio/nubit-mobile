package io.nubit.mobile.outbox

import androidx.sqlite.SQLiteDriver
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What was done without connection, kept on the device until the server has it.
 *
 * It lives in a file of its own because it exists nowhere else: do not delete it when the session ends or the company
 * changes. Create only one for the file, and share it between the screens and the background job.
 *
 * @param driver the app's SQLite: `BundledSQLiteDriver()`, or `AndroidSQLiteDriver()`.
 * @param path the full path of the file. Its folder must exist.
 * @param cipher seals what each operation carries while it waits; null keeps it as the app gave it. Adding one later
 *   is safe: what was already queued is still sent.
 */
public class Outbox(
    driver: SQLiteDriver,
    path: String,
    private val clock: Clock = Clock.System,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    cipher: OutboxCipher? = null,
) {
    private val table by lazy { OperationTable(driver.open(path), cipher) }
    private val lock = Mutex()
    private val sending = Mutex()
    private val changes = MutableStateFlow(0)

    /** What the server does not have yet from [tenant], in every lane, in the order it was done. */
    public fun observe(tenant: String): Flow<List<Operation>> =
        changes.map { read { undelivered(tenant) } }.distinctUntilChanged()

    public suspend fun pending(tenant: String): List<Operation> = read { undelivered(tenant) }

    /**
     * Queues an operation. When this returns, it is saved.
     *
     * Queueing a [key] again changes nothing, so an app that keeps its own record can store the key there and queue
     * again whatever it is not sure about. If the operation was first tried online, use the key of that attempt.
     *
     * @param dependsOn the key of an operation of the same [scope], queued before.
     */
    public suspend fun enqueue(
        scope: OutboxScope,
        kind: String,
        body: String,
        key: String = newKey(),
        dependsOn: String? = null,
    ): String {
        write {
            if (!exists(key)) {
                require(dependsOn == null || exists(dependsOn, scope)) { "It depends on an operation that is not here" }
                insert(Operation(key, scope, kind, body, clock.now(), dependsOn))
            }
        }
        return key
    }

    /**
     * Sends what [scope] has pending, one at a time and in order. A refused operation is set aside with those that
     * depend on it, and the rest goes on; one that cannot go now stops the round.
     *
     * Calls at the same time take turns.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever failed, the operation has to stay in the queue.
    public suspend fun deliver(scope: OutboxScope, sender: OperationSender): DeliveryReport = sending.withLock {
        var delivered = 0
        var refused = 0
        var last = 0L
        while (true) {
            // Noted before sending: from here on, the server may have it.
            val next = write {
                next(scope, after = last)?.also {
                    if (it.readable) markSent(it.operation.key) else markUnreadable(it.operation.key)
                }
            } ?: break
            last = next.position
            val key = next.operation.key
            if (!next.readable) {
                refused++
                continue
            }
            val delivery = try {
                sender.send(next.operation)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Delivery.NotNow(e.message)
            }
            when (delivery) {
                is Delivery.Delivered -> {
                    write { markDelivered(key, delivery.result, clock.now()) }
                    delivered++
                }
                is Delivery.Refused -> {
                    write { markRefused(key, delivery.reason) }
                    refused++
                }
                is Delivery.NotNow -> {
                    write { markNotNow(key, delivery.reason) }
                    return@withLock DeliveryReport(delivered, refused, waiting = read { waiting(scope) }, retryLater = true)
                }
            }
        }
        write { forgetDelivered(before = clock.now() - RECEIPTS_KEPT) }
        DeliveryReport(delivered, refused, waiting = read { waiting(scope) }, retryLater = false)
    }

    /** Puts a refused operation back in its place in the queue, once what the server said is fixed. */
    public suspend fun retry(key: String): Boolean = write { retry(key) }

    /**
     * Gives an operation up for good. False when it cannot be: the server may already have it, or another operation
     * depends on it.
     */
    public suspend fun discard(key: String): Boolean = write { discard(key) }

    /** Hands what is queued under one tenant to another: the same company, on a new address. */
    public suspend fun moveTenant(from: String, to: String): Unit = write { moveTenant(from, to) }

    private suspend fun <T> read(block: OperationTable.() -> T): T = withContext(io) { lock.withLock { table.block() } }

    /** Not cancelled halfway: what the server answered has to be noted. */
    private suspend fun <T> write(block: OperationTable.() -> T): T = withContext(NonCancellable + io) {
        lock.withLock { table.transaction { block(table) } }.also { changes.update { it + 1 } }
    }

    public companion object {
        @OptIn(ExperimentalUuidApi::class)
        public fun newKey(): String = Uuid.random().toString()
    }
}
