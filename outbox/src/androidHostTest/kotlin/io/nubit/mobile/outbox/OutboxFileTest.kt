package io.nubit.mobile.outbox

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class OutboxFileTest {
    private val file = File.createTempFile("outbox", ".sqlite").also { it.delete() }
    private val scope = OutboxScope("acme")

    private fun open() = Outbox(BundledSQLiteDriver(), file.path)

    @AfterTest
    fun clean() {
        file.delete()
    }

    @Test
    fun theQueueSurvivesClosingTheApp() = runTest {
        val key = open().enqueue(scope, "payment", "ñandú")
        val found = open().pending("acme").single()
        assertEquals(key to "ñandú", found.key to found.body)
    }

    @Test
    fun aDeliveredBodyIsNotKept() = runTest {
        val outbox = open()
        outbox.enqueue(scope, "payment", "body-of-the-payment")
        outbox.deliver(scope) { Delivery.Delivered() }
        BundledSQLiteDriver().open(file.path).use { db ->
            db.prepare("SELECT COUNT(*) FROM operation WHERE body <> ''").use {
                it.step()
                assertEquals(0L, it.getLong(0))
            }
        }
    }

    /** Every body, result and error in the file, as SQLite has them. */
    private fun stored(): List<String> = BundledSQLiteDriver().open(file.path).use { db ->
        db.prepare("SELECT body, result, error FROM operation").use { row ->
            buildList {
                while (row.step()) (0..2).forEach { if (!row.isNull(it)) add(row.getText(it)) }
            }
        }
    }

    @Test
    fun aSealedFileShowsNothingOfWhatItCarries() = runTest {
        val outbox = Outbox(BundledSQLiteDriver(), file.path, cipher = MemoryVault().cipher())
        val loan = outbox.enqueue(scope, "loan", "body-of-the-loan")
        outbox.enqueue(scope, "payment", "body-of-the-payment", dependsOn = loan)
        outbox.enqueue(scope, "payment", "body-of-the-refused")
        outbox.enqueue(scope, "payment", "body-of-the-late")
        outbox.deliver(scope) {
            when (it.body) {
                "body-of-the-loan" -> Delivery.Delivered(result = "result-of-the-loan")
                "body-of-the-payment" -> Delivery.Delivered()
                "body-of-the-refused" -> Delivery.Refused("reason-of-the-refusal")
                else -> Delivery.NotNow("reason-of-the-wait")
            }
        }

        val stored = stored()
        assertEquals(5, stored.count { it.isNotEmpty() })
        assertTrue(stored.all { it.isEmpty() || it.startsWith("nubit-sealed:1:") })
        assertTrue(stored.none { "body-of" in it || "result-of" in it || "reason-of" in it })
    }

    @Test
    fun whatWasQueuedBeforeTheCipherIsStillSent() = runTest {
        open().enqueue(scope, "payment", "before")
        val sealed = Outbox(BundledSQLiteDriver(), file.path, cipher = MemoryVault().cipher())
        sealed.enqueue(scope, "payment", "after")
        val sent = mutableListOf<String>()

        sealed.deliver(scope) {
            sent += it.body
            Delivery.Refused("no")
        }

        assertEquals(listOf("before", "after"), sent)
        assertEquals(listOf("no", "no"), sealed.pending("acme").map { it.error })
    }

    @Test
    fun aSealedFileWithoutItsCipherSendsNothing() = runTest {
        Outbox(BundledSQLiteDriver(), file.path, cipher = MemoryVault().cipher()).enqueue(scope, "payment", "sealed")

        val report = open().deliver(scope) { error("Nothing can be sent") }

        assertEquals(DeliveryReport(0, 1, 0, false), report)
        assertEquals(Operation.UNREADABLE, open().pending("acme").single().error)
    }

    @Test
    fun aFileFromANewerVersionIsLeftAlone() = runTest {
        open().enqueue(scope, "payment", "1")
        BundledSQLiteDriver().open(file.path).use { it.execSQL("PRAGMA user_version = 9") }

        assertFailsWith<IllegalStateException> { open().pending("acme") }
        assertFalse(file.length() == 0L)
    }
}
