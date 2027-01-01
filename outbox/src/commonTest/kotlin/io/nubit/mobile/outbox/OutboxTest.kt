package io.nubit.mobile.outbox

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.nubit.mobile.core.ApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class OutboxTest {
    private var now = Instant.fromEpochMilliseconds(1_800_000_000_000)
    private val clock = object : Clock {
        override fun now() = now
    }
    private val scope = OutboxScope("acme", "ana")
    private val sent = mutableListOf<Operation>()

    private fun TestScope.outbox() =
        Outbox(BundledSQLiteDriver(), ":memory:", clock, UnconfinedTestDispatcher(testScheduler))

    /** Answers by body; what is not here is delivered. */
    private fun sender(vararg answers: Pair<String, Delivery>) = OperationSender {
        sent += it
        answers.toMap()[it.body] ?: Delivery.Delivered()
    }

    private val sentBodies get() = sent.map { it.body }

    @Test
    fun sendsInOrderAndEmptiesTheQueue() = runTest {
        val outbox = outbox()
        listOf("1", "2", "3").forEach { outbox.enqueue(scope, "payment", it) }

        assertEquals(DeliveryReport(3, 0, 0, false), outbox.deliver(scope, sender()))
        assertEquals(listOf("1", "2", "3"), sentBodies)
        assertEquals(emptyList(), outbox.pending("acme"))
        assertEquals(DeliveryReport(0, 0, 0, false), outbox.deliver(scope, sender()))
    }

    @Test
    fun everyAttemptCarriesTheSameKey() = runTest {
        val outbox = outbox()
        val key = outbox.enqueue(scope, "payment", "1")

        val report = outbox.deliver(scope, sender("1" to Delivery.NotNow("no signal")))
        assertEquals(DeliveryReport(0, 0, 0, true), report)
        val left = outbox.pending("acme").single()
        assertEquals(Operation.Status.Pending to "no signal", left.status to left.error)
        outbox.deliver(scope, sender())

        assertEquals(listOf(key, key), sent.map { it.key })
    }

    @Test
    fun withoutConnectionTheRoundStopsAndKeepsTheOrder() = runTest {
        val outbox = outbox()
        listOf("1", "2").forEach { outbox.enqueue(scope, "payment", it) }

        assertTrue(outbox.deliver(scope, sender("1" to Delivery.NotNow(null))).retryLater)
        assertEquals(listOf("1"), sentBodies)
        outbox.deliver(scope, sender())
        assertEquals(listOf("1", "1", "2"), sentBodies)
    }

    @Test
    fun aFailureOfTheSenderLosesNothing() = runTest {
        val outbox = outbox()
        outbox.enqueue(scope, "payment", "1")

        assertTrue(outbox.deliver(scope) { error("bug") }.retryLater)
        assertEquals("bug", outbox.pending("acme").single().error)
    }

    @Test
    fun aRefusedOneDoesNotStopTheRest() = runTest {
        val outbox = outbox()
        val key = outbox.enqueue(scope, "payment", "bad")
        outbox.enqueue(scope, "payment", "good")

        assertEquals(DeliveryReport(1, 1, 0, false), outbox.deliver(scope, sender("bad" to Delivery.Refused("closed"))))
        val refused = outbox.pending("acme").single()
        assertEquals(Operation.Status.Refused to "closed", refused.status to refused.error)

        outbox.deliver(scope, sender())
        assertEquals(listOf("bad", "good"), sentBodies, "it is not sent again on its own")
        assertTrue(outbox.retry(key))
        outbox.deliver(scope, sender())
        assertEquals(emptyList(), outbox.pending("acme"))
    }

    @Test
    fun aDependentGetsTheAnswerOfTheOther() = runTest {
        val outbox = outbox()
        val loan = outbox.enqueue(scope, "loan", "loan")
        outbox.enqueue(scope, "payment", "payment", dependsOn = loan)

        outbox.deliver(scope, sender("loan" to Delivery.Delivered("remote-7")))
        // Also one queued when the loan had already gone.
        outbox.enqueue(scope, "payment", "late", dependsOn = loan)
        outbox.deliver(scope, sender())

        assertEquals(listOf(null, "remote-7", "remote-7"), sent.map { it.dependencyResult })
    }

    @Test
    fun aDependentWaitsWhileTheOtherIsRefused() = runTest {
        val outbox = outbox()
        val loan = outbox.enqueue(scope, "loan", "loan")
        outbox.enqueue(scope, "payment", "payment", dependsOn = loan)
        outbox.enqueue(scope, "expense", "expense")

        val report = outbox.deliver(scope, sender("loan" to Delivery.Refused(null)))
        assertEquals(DeliveryReport(delivered = 1, refused = 1, waiting = 1, retryLater = false), report)
        assertEquals(listOf("loan", "expense"), sentBodies)
        assertFalse(outbox.discard(loan), "a payment depends on it")

        outbox.retry(loan)
        outbox.deliver(scope, sender("loan" to Delivery.Delivered("7")))
        assertEquals(listOf("loan", "expense", "loan", "payment"), sentBodies)
    }

    @Test
    fun aDependencyHasToBeInTheSameScope() = runTest {
        val outbox = outbox()
        val loan = outbox.enqueue(scope, "loan", "loan")
        assertFailsWith<IllegalArgumentException> { outbox.enqueue(scope, "payment", "x", dependsOn = "nothing") }
        assertFailsWith<IllegalArgumentException> {
            outbox.enqueue(scope.copy(tenant = "other"), "payment", "x", dependsOn = loan)
        }
        assertEquals(1, outbox.pending("acme").size)
    }

    @Test
    fun queueingAKeyAgainChangesNothing() = runTest {
        val outbox = outbox()
        repeat(2) { outbox.enqueue(scope, "payment", "$it", key = "k") }
        outbox.deliver(scope, sender())
        outbox.enqueue(scope, "payment", "again", key = "k")
        outbox.deliver(scope, sender())

        assertEquals(listOf("0"), sentBodies)
    }

    @Test
    fun sendsOnlyWhatIsOfTheSession() = runTest {
        val outbox = outbox()
        outbox.enqueue(scope, "payment", "ana")
        outbox.enqueue(scope.copy(lane = "luis"), "payment", "luis")
        outbox.enqueue(OutboxScope("other", "ana"), "payment", "other")

        outbox.deliver(scope, sender())
        assertEquals(listOf("ana"), sentBodies)
        assertEquals(listOf("luis"), outbox.pending("acme").map { it.body })

        outbox.moveTenant("acme", "acme.new")
        assertEquals(listOf("luis"), outbox.pending("acme.new").map { it.body })
        assertEquals(1, outbox.pending("other").size)
    }

    @Test
    fun onlyWhatTheServerDoesNotHaveIsDiscarded() = runTest {
        val outbox = outbox()
        val fresh = outbox.enqueue(scope, "payment", "fresh")
        assertTrue(outbox.discard(fresh))

        val tried = outbox.enqueue(scope, "payment", "tried")
        outbox.deliver(scope, sender("tried" to Delivery.NotNow(null)))
        assertFalse(outbox.discard(tried), "the answer may be what was lost")
        outbox.deliver(scope, sender("tried" to Delivery.Refused(null)))
        assertTrue(outbox.discard(tried))
        assertFalse(outbox.retry(tried))
    }

    @Test
    fun whatIsBeingSentCannotBeDiscarded() = runTest {
        val outbox = outbox()
        val key = outbox.enqueue(scope, "payment", "1")
        outbox.deliver(scope) {
            assertFalse(outbox.discard(key))
            Delivery.Delivered()
        }
        assertEquals(emptyList(), outbox.pending("acme"))
    }

    @Test
    fun aRoundCutShortIsSentAgain() = runTest {
        val outbox = outbox()
        val key = outbox.enqueue(scope, "payment", "1")
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            outbox.deliver(scope) {
                sent += it
                CompletableDeferred<Delivery>().await()
            }
        }
        runCurrent()
        job.cancelAndJoin()

        assertEquals(1, outbox.pending("acme").single().attempts)
        outbox.deliver(scope, sender())
        assertEquals(listOf(key, key), sent.map { it.key })
    }

    @Test
    fun twoRoundsAtOnceSendOnce() = runTest {
        val outbox = outbox()
        outbox.enqueue(scope, "payment", "1")
        val gate = CompletableDeferred<Unit>()
        val rounds = List(2) {
            async {
                outbox.deliver(scope) {
                    sent += it
                    gate.await()
                    Delivery.Delivered()
                }
            }
        }
        runCurrent()
        // Queueing does not wait for the round.
        outbox.enqueue(scope, "payment", "2")
        gate.complete(Unit)

        assertEquals(2, rounds.sumOf { it.await().delivered })
        assertEquals(listOf("1", "2"), sentBodies)
    }

    @Test
    fun observeFollowsTheQueue() = runTest {
        val outbox = outbox()
        assertEquals(emptyList(), outbox.observe("acme").first())
        val seen = mutableListOf<Int>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { outbox.observe("acme").collect { seen += it.size } }
        outbox.enqueue(scope, "payment", "1")
        runCurrent()
        outbox.deliver(scope, sender())
        runCurrent()

        assertEquals(0, seen.first())
        assertTrue(1 in seen)
        assertEquals(0, seen.last())
    }

    @Test
    fun whatWasDeliveredIsForgottenInTheEnd() = runTest {
        val outbox = outbox()
        val loan = outbox.enqueue(scope, "loan", "loan")
        outbox.deliver(scope, sender())
        now += 31.days
        outbox.deliver(scope, sender())

        assertFailsWith<IllegalArgumentException> { outbox.enqueue(scope, "payment", "x", dependsOn = loan) }
    }

    @Test
    fun onlyWhatIsWrongWithTheOperationRefusesIt() {
        val body = """{"detail":"No"}"""
        listOf(400, 403, 404, 409, 422).forEach {
            assertEquals(Delivery.Refused("No"), Delivery.of(ApiError.fromResponse(it, body)), "$it")
        }
        listOf(302, 401, 402, 408, 425, 429, 500, 503).forEach {
            assertIs<Delivery.NotNow>(Delivery.of(ApiError.fromResponse(it, body)), "$it")
        }
        assertIs<Delivery.NotNow>(Delivery.of(ApiError.Offline))
    }

    @Test
    fun aConflictThatSaysWhenToComeBackIsNotARefusal() {
        // The same key while its first request is still being handled: the server has it, or will.
        assertIs<Delivery.NotNow>(Delivery.of(ApiError.Http(409, "Request in progress", retryAfterSeconds = 1)))
        assertEquals(Delivery.Refused("Taken"), Delivery.of(ApiError.Http(409, "Taken")))
    }

    @Test
    fun theBodyStaysOutOfTheLogs() = runTest {
        val outbox = outbox()
        outbox.enqueue(scope, "payment", "secret")
        assertFalse("secret" in outbox.pending("acme").toString())
    }

    @Test
    fun theRunnerWaitsLongerEachTimeAndTriesAtOnceWhenAsked() = runTest {
        var rounds = 0
        var online = false
        val runner = OutboxRunner(backgroundScope, firstRetry = 15.seconds, lastRetry = 1.minutes) {
            rounds++
            DeliveryReport(0, 0, 0, retryLater = !online)
        }
        runCurrent()
        assertEquals(0, rounds)

        runner.request()
        runCurrent()
        assertEquals(1, rounds)
        for (wait in listOf(15, 30, 60, 60)) {
            val before = rounds
            advanceTimeBy(wait.seconds - 1.seconds)
            runCurrent()
            assertEquals(before, rounds)
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(before + 1, rounds)
        }

        online = true
        runner.request()
        runCurrent()
        assertEquals(6, rounds)
        advanceTimeBy(1.days)
        assertEquals(6, rounds, "with nothing left it stops")
    }
}
