package io.nubit.mobile.outbox

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** How long a delivered operation is remembered, without its body, for those that may still depend on it. */
internal val RECEIPTS_KEPT = 30.days

/** An operation about to be sent, and its place in the queue. */
internal class Queued(val position: Long, val operation: Operation)

/** The queue in SQLite. Not safe for several threads: [Outbox] takes care of it. */
internal class OperationTable(private val db: SQLiteConnection) {

    init {
        val version = query("PRAGMA user_version") { getLong(0) }.single()
        check(version <= VERSION) { "The outbox was made by a newer version of the app" }
        if (version < VERSION) {
            transaction {
                db.execSQL(CREATE_TABLE)
                db.execSQL(CREATE_INDEX)
                db.execSQL("PRAGMA user_version = $VERSION")
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // It is thrown again.
    fun <T> transaction(block: () -> T): T {
        db.execSQL("BEGIN IMMEDIATE")
        try {
            return block().also { db.execSQL("COMMIT") }
        } catch (e: Throwable) {
            db.execSQL("ROLLBACK")
            throw e
        }
    }

    fun insert(operation: Operation) = update(
        "INSERT INTO operation (key, tenant, lane, kind, body, depends_on, created_at, status) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, '$PENDING')",
        operation.key,
        operation.scope.tenant,
        operation.scope.lane,
        operation.kind,
        operation.body,
        operation.dependsOn,
        operation.createdAt.toEpochMilliseconds(),
    )

    fun exists(key: String): Boolean = query("SELECT 1 FROM operation WHERE key = ?", key) { true }.isNotEmpty()

    fun exists(key: String, scope: OutboxScope): Boolean =
        query("SELECT 1 FROM operation WHERE key = ? AND tenant = ? AND lane = ?", key, scope.tenant, scope.lane) { true }
            .isNotEmpty()

    fun undelivered(tenant: String): List<Operation> =
        query("$SELECT WHERE o.tenant = ? AND o.status <> '$DELIVERED' ORDER BY o.position", tenant) { queued().operation }

    /** The next one that can go: pending, and with what it depends on already delivered. */
    fun next(scope: OutboxScope, after: Long): Queued? = query(
        "$SELECT WHERE o.tenant = ? AND o.lane = ? AND o.status = '$PENDING' AND o.position > ? " +
            "AND (o.depends_on IS NULL OR d.status = '$DELIVERED') ORDER BY o.position LIMIT 1",
        scope.tenant,
        scope.lane,
        after,
    ) { queued() }.firstOrNull()

    fun waiting(scope: OutboxScope): Int = query(
        "SELECT COUNT(*) FROM operation o JOIN operation d ON d.key = o.depends_on " +
            "WHERE o.tenant = ? AND o.lane = ? AND o.status = '$PENDING' AND d.status <> '$DELIVERED'",
        scope.tenant,
        scope.lane,
    ) { getLong(0).toInt() }.single()

    fun markSent(key: String) = update("UPDATE operation SET attempts = attempts + 1 WHERE key = ?", key)

    /** The body goes: the server has it now, and it carries personal data. */
    fun markDelivered(key: String, result: String?, at: Instant) = update(
        "UPDATE operation SET status = '$DELIVERED', body = '', error = NULL, result = ?, delivered_at = ? WHERE key = ?",
        result,
        at.toEpochMilliseconds(),
        key,
    )

    fun markRefused(key: String, reason: String?) =
        update("UPDATE operation SET status = '$REFUSED', error = ? WHERE key = ?", reason, key)

    fun markNotNow(key: String, reason: String?) = update("UPDATE operation SET error = ? WHERE key = ?", reason, key)

    fun retry(key: String): Boolean =
        changed("UPDATE operation SET status = '$PENDING' WHERE key = ? AND status = '$REFUSED'", key)

    fun discard(key: String): Boolean = changed(
        "DELETE FROM operation WHERE key = ? AND (status = '$REFUSED' OR (status = '$PENDING' AND attempts = 0)) " +
            "AND NOT EXISTS (SELECT 1 FROM operation d WHERE d.depends_on = operation.key AND d.status <> '$DELIVERED')",
        key,
    )

    fun moveTenant(from: String, to: String) = update("UPDATE operation SET tenant = ? WHERE tenant = ?", to, from)

    fun forgetDelivered(before: Instant) = update(
        "DELETE FROM operation WHERE status = '$DELIVERED' AND delivered_at < ? " +
            "AND NOT EXISTS (SELECT 1 FROM operation d WHERE d.depends_on = operation.key AND d.status <> '$DELIVERED')",
        before.toEpochMilliseconds(),
    )

    private fun changed(sql: String, vararg values: Any?): Boolean {
        update(sql, *values)
        return query("SELECT changes()") { getLong(0) }.single() > 0
    }

    private fun update(sql: String, vararg values: Any?) {
        db.prepare(sql).use { statement ->
            statement.bind(values)
            statement.step()
        }
    }

    private fun <T> query(sql: String, vararg values: Any?, row: SQLiteStatement.() -> T): List<T> =
        db.prepare(sql).use { statement ->
            statement.bind(values)
            buildList { while (statement.step()) add(statement.row()) }
        }

    private fun SQLiteStatement.bind(values: Array<out Any?>) = values.forEachIndexed { index, value ->
        when (value) {
            null -> bindNull(index + 1)
            is Long -> bindLong(index + 1, value)
            else -> bindText(index + 1, value as String)
        }
    }

    @Suppress("MagicNumber") // The columns of SELECT, in order.
    private fun SQLiteStatement.queued() = Queued(
        position = getLong(0),
        operation = Operation(
            key = getText(1),
            scope = OutboxScope(getText(2), getText(3)),
            kind = getText(4),
            body = getText(5),
            createdAt = Instant.fromEpochMilliseconds(getLong(6)),
            dependsOn = textOrNull(7),
            dependencyResult = textOrNull(8),
            status = if (getText(9) == REFUSED) Operation.Status.Refused else Operation.Status.Pending,
            attempts = getLong(10).toInt(),
            error = textOrNull(11),
        ),
    )

    private fun SQLiteStatement.textOrNull(column: Int): String? = if (isNull(column)) null else getText(column)

    private companion object {
        const val VERSION = 1L
        const val PENDING = "pending"
        const val REFUSED = "refused"
        const val DELIVERED = "delivered"

        const val SELECT = "SELECT o.position, o.key, o.tenant, o.lane, o.kind, o.body, o.created_at, o.depends_on, " +
            "d.result, o.status, o.attempts, o.error FROM operation o LEFT JOIN operation d ON d.key = o.depends_on"

        // A change here needs a migration: these rows exist nowhere else.
        val CREATE_TABLE = """
            CREATE TABLE operation (
                position INTEGER PRIMARY KEY AUTOINCREMENT,
                key TEXT NOT NULL UNIQUE,
                tenant TEXT NOT NULL,
                lane TEXT NOT NULL,
                kind TEXT NOT NULL,
                body TEXT NOT NULL,
                depends_on TEXT,
                created_at INTEGER NOT NULL,
                status TEXT NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                error TEXT,
                result TEXT,
                delivered_at INTEGER
            )
        """.trimIndent()
        const val CREATE_INDEX = "CREATE INDEX operation_queue ON operation (tenant, lane, status, position)"
    }
}
