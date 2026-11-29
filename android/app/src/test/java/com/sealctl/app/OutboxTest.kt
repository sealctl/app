package com.sealctl.app

import com.sealctl.core.app.GrantRecord
import com.sealctl.relay.RateLimitedException
import com.sealctl.relay.RelayException
import com.sealctl.relay.UnavailableException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The outbox of locks and notices (SPEC.md 8.1, 9.6, 11.9), with a scripted relay and clock. */
class OutboxTest {
    private var clock = 1_795_266_000_000L
    private val sent = mutableListOf<String>()
    private val delivered = mutableListOf<String>()
    private val wakes = mutableListOf<Long>()
    private var live = setOf("m1", "m2")
    /** What the relay answers next; null: it takes the message. */
    private val answers = ArrayDeque<Exception?>()
    private val dir: File = Files.createTempDirectory("outbox").toFile()

    private fun outbox(file: File? = File(dir, "outbox.json")) = Outbox(
        file = file,
        now = { clock },
        post = { o, _ -> answers.removeFirstOrNull()?.let { throw it }; sent += o.id },
        live = { it in live },
        delivered = { delivered += it.id },
        wake = { wakes += it },
        clock = { clock },
        random = { 0.5 },
    )

    private fun lock(id: String, machine: String = "m1", grant: GrantRecord? = null) = Outgoing(id, machine, "sealed-$id", true, clock, grant)
    private fun notice(id: String, machine: String = "m1") = Outgoing(id, machine, "sealed-$id", false, clock)
    private fun maintenance(secs: Long) = UnavailableException(clock + secs * 1000, 503, "maintenance", JsonObject(emptyMap()))

    @Test
    fun aMessageTheRelayTakesIsNotKept() = runTest {
        val box = outbox()
        assertEquals(Outbox.Result.SENT, box.send(lock("a"), userTapped = false))
        assertEquals(listOf("a"), sent)
        assertTrue(box.pending().isEmpty())
    }

    @Test
    fun maintenanceKeepsItUntilRetryAfter() = runTest {
        val box = outbox()
        answers += maintenance(120)
        assertEquals(Outbox.Result.QUEUED, box.send(lock("a"), userTapped = false))
        assertEquals(listOf(120_000L), wakes)
        // Too early: nothing is sent, and it asks to be woken when the wait is over.
        clock += 60_000
        box.flush()
        assertTrue(sent.isEmpty())
        assertEquals(60_000L, wakes.last())
        // What the app sends by itself meanwhile waits too, without a call.
        assertEquals(Outbox.Result.QUEUED, box.send(notice("n"), userTapped = false))
        assertTrue(sent.isEmpty())
        clock += 60_000
        box.flush()
        assertEquals(listOf("a", "n"), sent)
        assertEquals(listOf("a", "n"), delivered)
        assertTrue(box.pending().isEmpty())
    }

    @Test
    fun noAnswerBacksOffDoubling() = runTest {
        val box = outbox()
        answers += IOException("offline")
        box.send(notice("n"), userTapped = false)
        assertEquals(10_000L, wakes.last())
        clock += 10_000
        answers += RelayException(502, "http_502")
        box.flush()
        assertEquals(20_000L, wakes.last())
        clock += 20_000
        answers += RateLimitedException(clock + 600_000, "phone", JsonObject(emptyMap()))
        box.flush()
        // The rate-limit window, not the backoff.
        assertEquals(600_000L, wakes.last())
        clock += 600_000
        box.flush()
        assertEquals(listOf("n"), sent)
    }

    @Test
    fun aTappedLockGoesAtOnceDuringTheWait() = runTest {
        val box = outbox()
        answers += maintenance(120)
        box.send(lock("a"), userTapped = false)
        // The relay is back early; the person taps Lock now.
        assertEquals(Outbox.Result.SENT, box.send(lock("b"), userTapped = true))
        // The later lock covers the queued one, which counts as delivered (its allowance too).
        assertEquals(listOf("b"), sent)
        assertEquals(listOf("a"), delivered)
        assertTrue(box.pending().isEmpty())
    }

    @Test
    fun aNoticeWaitsBehindTheMachinesQueueALockDoesNot() = runTest {
        val box = outbox()
        answers += IOException("offline")
        box.send(notice("n1"), userTapped = false)
        clock += 10_000
        // The relay is back: a lock for the same machine goes at once and the queue follows.
        assertEquals(Outbox.Result.SENT, box.send(lock("l"), userTapped = false))
        assertEquals(0L, wakes.last())
        // A notice for that machine goes behind the queued one, in order.
        assertEquals(Outbox.Result.QUEUED, box.send(notice("n2"), userTapped = false))
        box.flush()
        assertEquals(listOf("l", "n1", "n2"), sent)
        // Another machine's notice does not wait.
        assertEquals(Outbox.Result.SENT, box.send(notice("n3", "m2"), userTapped = false))
    }

    /**
     * The first notice's post is held open (gated), a second notice for the same machine is
     * sent meanwhile, then the first post fails: the second waits behind the first the whole
     * time, and both are delivered in order, first then second.
     */
    @Test
    fun firstNoticePostHeldOpenThenFailedSecondWaitsAndBothGoInOrder() = runTest {
        val gate = CompletableDeferred<Unit>()
        val posts = mutableListOf<String>()
        val box = Outbox(
            file = File(dir, "outbox.json"), now = { clock },
            post = { o, _ ->
                posts += o.id
                // The first try of n1: held open until the gate opens, then it fails.
                if (posts.size == 1) { gate.await(); throw IOException("the response was lost") }
                sent += o.id
            },
            live = { it in live }, delivered = { delivered += it.id }, wake = { wakes += it }, clock = { clock }, random = { 0.5 },
        )
        // 1. n1's post starts and is held open.
        val n1 = async { box.send(notice("n1"), userTapped = false) }
        testScheduler.runCurrent()
        assertEquals("n1's post is held open", listOf("n1"), posts)
        // 2. n2 for the same machine is queued behind n1, not posted.
        assertEquals(Outbox.Result.QUEUED, box.send(notice("n2"), userTapped = false))
        box.flush()
        assertEquals("n2 is not posted while n1 is on its way", listOf("n1"), posts)
        // 3. n1's post fails: n1 stays first in the queue, n2 behind it.
        gate.complete(Unit)
        assertEquals(Outbox.Result.QUEUED, n1.await())
        assertEquals(listOf("n1", "n2"), box.pending().map { it.id })
        // 4. After the backoff both are delivered, in order.
        clock += 10_000
        box.flush()
        assertEquals(listOf("n1", "n1", "n2"), posts)
        assertEquals(listOf("n1", "n2"), sent)
        assertEquals(listOf("n1", "n2"), delivered)
        assertTrue(box.pending().isEmpty())
    }

    /**
     * Post now or queue is decided once. Here the wait ends exactly as a notice is sent, and any
     * later reading of the clock in the same send says the wait is still on (as a failure
     * elsewhere moving the wait would): the notice is posted once, is not left queued or on its
     * way, and the machine's next notice goes at once.
     */
    @Test
    fun postNowOrQueueIsDecidedOnceWhenTheWaitMovesDuringSend() = runTest {
        var reads = 0
        var flip = false
        val posts = mutableListOf<String>()
        val box = Outbox(
            file = File(dir, "outbox.json"), now = { clock },
            post = { o, _ -> posts += o.id; answers.removeFirstOrNull()?.let { throw it } },
            live = { it in live }, delivered = { delivered += it.id }, wake = { wakes += it },
            // After the first reading in a flipped send, the wait looks not over yet.
            clock = { if (flip && reads++ >= 1) clock - 1 else clock }, random = { 0.5 },
        )
        // Another machine's lock meets maintenance: the wait runs to clock + 60 s.
        answers += maintenance(60)
        assertEquals(Outbox.Result.QUEUED, box.send(lock("l", "m2"), userTapped = false))
        posts.clear()
        // The wait ends now; the send reads the clock once to decide.
        clock += 60_000
        flip = true
        assertEquals(Outbox.Result.SENT, box.send(notice("n1"), userTapped = false))
        flip = false
        assertEquals("posted once", listOf("n1"), posts)
        assertEquals("only the other machine's lock waits", listOf("l"), box.pending().map { it.id })
        // Nothing is left on its way for m1: its next notice goes at once.
        assertEquals(Outbox.Result.SENT, box.send(notice("n2"), userTapped = false))
        assertEquals(listOf("n1", "n2"), posts)
    }

    @Test
    fun oneLockPerMachineKeepingItsAllowance() = runTest {
        val box = outbox()
        val g = GrantRecord("m1", "p1", 5u, 9u, false)
        answers += IOException("offline")
        box.send(lock("a", grant = g), userTapped = false)
        box.send(lock("b"), userTapped = false)
        assertEquals(listOf("b"), box.pending().map { it.id })
        assertEquals(g, box.pending().single().grant)
    }

    @Test
    fun finalAnswersAndObsoleteMessagesAreDropped() = runTest {
        val box = outbox()
        answers += RelayException(404, "not_paired")
        assertEquals(Outbox.Result.REFUSED, box.send(lock("a"), userTapped = false))
        assertTrue(box.pending().isEmpty())
        answers += IOException("offline")
        box.send(notice("n1"), userTapped = false)
        answers += IOException("offline")
        box.send(notice("n2", "m2"), userTapped = false)
        // Unpaired since, and a day old: neither matters any more.
        live = setOf("m2")
        clock += Outbox.MAX_AGE_MS + 1
        box.flush()
        assertTrue(sent.isEmpty())
        assertTrue(box.pending().isEmpty())
        // A 401 (the clock) and a 408 are tried again.
        assertTrue(!Outbox.isFinal(RelayException(401, "clock_skew")))
        assertTrue(!Outbox.isFinal(RelayException(408, "http_408")))
        assertTrue(Outbox.isFinal(RelayException(403, "forbidden")))
    }

    @Test
    fun keptAcrossARestart() = runTest {
        val g = GrantRecord("m1", "p1", 5u, 9u, false)
        answers += maintenance(30)
        outbox().send(lock("a", grant = g), userTapped = false)
        val again = outbox()
        assertEquals(listOf(lock("a", grant = g)), again.pending())
        // A new process tries at once.
        again.flush()
        assertEquals(listOf("a"), sent)
        assertTrue(outbox().pending().isEmpty())
    }
}
