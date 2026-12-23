package io.nubit.mobile.outbox

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    @Test
    fun aFileFromANewerVersionIsLeftAlone() = runTest {
        open().enqueue(scope, "payment", "1")
        BundledSQLiteDriver().open(file.path).use { it.execSQL("PRAGMA user_version = 9") }

        assertFailsWith<IllegalStateException> { open().pending("acme") }
        assertFalse(file.length() == 0L)
    }
}
