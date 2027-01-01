package io.nubit.mobile.outbox

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** Where a test keeps the cipher's key: what the app's secure storage does. */
internal class MemoryVault {
    var stored: String? = null
    var writes = 0

    fun cipher() = DeviceOutboxCipher(read = { stored }, write = {
        stored = it
        writes++
    })
}

@OptIn(ExperimentalCoroutinesApi::class)
class OutboxCipherTest {
    private val scope = OutboxScope("acme", "ana")
    private val sent = mutableListOf<Operation>()

    private fun TestScope.outbox(cipher: OutboxCipher?) = Outbox(
        BundledSQLiteDriver(),
        ":memory:",
        io = UnconfinedTestDispatcher(testScheduler),
        cipher = cipher,
    )

    @Test
    fun whatIsSealedOpensOnlyWithItsKeyAndItsPlace() {
        val vault = MemoryVault()
        val cipher = vault.cipher()

        for (text in listOf("", "a", """{"dni":"ñandú","monto":1500}""", "x".repeat(5000))) {
            val sealed = cipher.seal(text, "k1/body")
            assertEquals(text, cipher.open(sealed, "k1/body"))
            assertFalse(text.length > 3 && text in sealed)
            assertNotEquals(sealed, cipher.seal(text, "k1/body"))
            assertFails { cipher.open(sealed, "k2/body") }
            assertFails { cipher.open(sealed, "k1/error") }
            assertFails { MemoryVault().cipher().open(sealed, "k1/body") }
        }
        val sealed = cipher.seal("secret", "k1/body")
        for (index in sealed.indices) {
            val changed = sealed.replaceRange(index, index + 1, if (sealed[index] == 'A') "B" else "A")
            assertFails { cipher.open(changed, "k1/body") }
        }
        assertFails { cipher.open("", "k1/body") }
        assertFails { cipher.open("not sealed", "k1/body") }
    }

    @Test
    fun theKeyIsMadeOnceAndFoundAgain() {
        val vault = MemoryVault()
        val sealed = vault.cipher().seal("secret", "k1/body")

        assertEquals("secret", vault.cipher().open(sealed, "k1/body"))
        assertEquals(1, vault.writes)
    }

    @Test
    fun whatIsSealedIsSentAsItWasQueued() = runTest {
        val outbox = outbox(MemoryVault().cipher())
        val loan = outbox.enqueue(scope, "loan", "the-loan")
        outbox.enqueue(scope, "payment", "the-payment", dependsOn = loan)
        outbox.enqueue(scope, "payment", "the-duplicate")

        val report = outbox.deliver(scope) {
            sent += it
            when (it.body) {
                "the-loan" -> Delivery.Delivered(result = "L-1")
                "the-duplicate" -> Delivery.Refused("Ya registrado")
                else -> Delivery.Delivered()
            }
        }

        assertEquals(DeliveryReport(2, 1, 0, false), report)
        assertEquals(listOf("the-loan", "the-payment", "the-duplicate"), sent.map { it.body })
        assertEquals("L-1", sent[1].dependencyResult)
        val refused = outbox.pending("acme").single()
        assertEquals("the-duplicate" to "Ya registrado", refused.body to refused.error)
    }

    @Test
    fun withoutItsKeyAnOperationIsSetAsideAndNeverSent() = runTest {
        var vault = MemoryVault()
        val cipher = object : OutboxCipher {
            override fun seal(plain: String, context: String) = vault.cipher().seal(plain, context)

            override fun open(sealed: String, context: String) = vault.cipher().open(sealed, context)
        }
        val outbox = outbox(cipher)
        val lost = outbox.enqueue(scope, "payment", "before")
        vault = MemoryVault()
        val waiting = outbox.enqueue(scope, "payment", "depends-on-it", dependsOn = lost)
        outbox.enqueue(scope, "payment", "after")

        val report = outbox.deliver(scope) {
            sent += it
            Delivery.Delivered()
        }

        assertEquals(DeliveryReport(1, 1, 1, false), report)
        assertEquals(listOf("after"), sent.map { it.body })
        val left = outbox.pending("acme").associateBy { it.key }
        assertEquals(Operation.Status.Refused, left.getValue(lost).status)
        assertEquals(Operation.UNREADABLE, left.getValue(lost).error)
        assertEquals("", left.getValue(lost).body)
        assertEquals(Operation.Status.Pending, left.getValue(waiting).status)

        assertTrue(outbox.retry(lost))
        assertEquals(DeliveryReport(0, 1, 1, false), outbox.deliver(scope) { error("Nothing can be sent") })
        assertTrue(outbox.discard(waiting))
        assertTrue(outbox.discard(lost))
        assertEquals(emptyList(), outbox.pending("acme"))
    }
}
