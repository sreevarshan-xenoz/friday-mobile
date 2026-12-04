package dev.pocketdesk.android.ask

import dev.pocketdesk.android.HostStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskOutboxRuleTest {
    private fun entry(
        id: String,
        atMs: Long,
        address: String = "192.0.2.10",
        port: Int = 1716,
        pairedId: String? = "pc-one",
        text: String = AskChatRule.NO_CONTEXT,
        question: String? = "Question $id",
    ): AskOutboxRule.Entry = AskOutboxRule.createEntry(
        id = id,
        address = address,
        port = port,
        pairedId = pairedId,
        text = text,
        question = question,
        displayText = question ?: text,
        nowMs = atMs,
    )!!

    @Test
    fun `queues oldest first and enforces 5-item cap`() {
        var state = AskOutboxRule.State()
        val times = listOf(3_000L, 1_000L, 5_000L, 2_000L, 4_000L)
        for ((index, t) in times.withIndex()) {
            val res = AskOutboxRule.enqueue(state, entry("id-$t", t), nowMs = 5_000L + index)
            assertTrue(res is AskOutboxRule.EnqueueResult.Queued)
            state = (res as AskOutboxRule.EnqueueResult.Queued).state
        }
        assertEquals(AskOutboxRule.MAX_WAITING, state.queue.size)
        assertEquals(
            listOf("id-1000", "id-2000", "id-3000", "id-4000", "id-5000"),
            state.queue.map { it.id },
        )

        val sixth = AskOutboxRule.enqueue(state, entry("id-6", 6_000L), nowMs = 6_000L)
        assertTrue(sixth is AskOutboxRule.EnqueueResult.Full)
        assertEquals(5, (sixth as AskOutboxRule.EnqueueResult.Full).state.queue.size)
    }

    @Test
    fun `expires entries at 10 minutes and leaves nothing stored past expiry`() {
        val base = 100_000L
        var state = AskOutboxRule.State()
        state = (AskOutboxRule.enqueue(state, entry("q1", base), base) as AskOutboxRule.EnqueueResult.Queued).state
        state = (AskOutboxRule.enqueue(state, entry("q2", base + 60_000L), base + 60_000L) as AskOutboxRule.EnqueueResult.Queued).state

        // Just before q1's 10-minute expiry: both stay.
        val before = AskOutboxRule.prune(state, base + AskOutboxRule.EXPIRY_MS - 1L)
        assertTrue(before.expired.isEmpty())
        assertEquals(listOf("q1", "q2"), before.state.queue.map { it.id })

        // At q1's 10-minute expiry: q1 is dropped, q2 stays.
        val atQ1 = AskOutboxRule.prune(state, base + AskOutboxRule.EXPIRY_MS)
        assertEquals(listOf("q1"), atQ1.expired.map { it.id })
        assertEquals(listOf("q2"), atQ1.state.queue.map { it.id })

        // Past q2's expiry: nothing remains.
        val afterAll = AskOutboxRule.prune(atQ1.state, base + 60_000L + AskOutboxRule.EXPIRY_MS)
        assertEquals(listOf("q2"), afterAll.expired.map { it.id })
        assertTrue(afterAll.state.queue.isEmpty())
        assertTrue(afterAll.state.sent.isEmpty())
    }

    @Test
    fun `expired slot frees cap for a new question`() {
        val base = 10_000L
        var state = AskOutboxRule.State()
        for (i in 1..5) {
            state = (AskOutboxRule.enqueue(state, entry("q$i", base + i * 1_000L), base + i * 1_000L)
                as AskOutboxRule.EnqueueResult.Queued).state
        }
        val atExpiryOfQ1 = base + 1_000L + AskOutboxRule.EXPIRY_MS
        val res = AskOutboxRule.enqueue(state, entry("q6", atExpiryOfQ1), atExpiryOfQ1)
        assertTrue(res is AskOutboxRule.EnqueueResult.Queued)
        val queued = res as AskOutboxRule.EnqueueResult.Queued
        assertEquals(listOf("q1"), queued.expired.map { it.id })
        assertEquals(listOf("q2", "q3", "q4", "q5", "q6"), queued.state.queue.map { it.id })
    }

    @Test
    fun `dedupes sent ids before sending and cleans up on answer or explicit failure`() {
        val t = 50_000L
        var state = AskOutboxRule.State()
        state = (AskOutboxRule.enqueue(state, entry("q1", t), t) as AskOutboxRule.EnqueueResult.Queued).state
        state = (AskOutboxRule.enqueue(state, entry("q2", t + 1_000L), t + 1_000L) as AskOutboxRule.EnqueueResult.Queued).state

        // Duplicate id in queue is refused.
        assertTrue(AskOutboxRule.enqueue(state, entry("q1", t + 2_000L), t + 2_000L) is AskOutboxRule.EnqueueResult.Duplicate)

        // Pick oldest and record sent before sending.
        val next1 = AskOutboxRule.nextToSend(state, t + 2_000L)
        assertEquals("q1", next1.next?.id)
        state = AskOutboxRule.markSent(next1.state, "q1", t + 2_000L)
        assertEquals(listOf("q1"), state.sent.map { it.id })

        // While q1 is in-flight, nextToSend skips q1 and would return q2 (or retry never picks q1).
        val next2 = AskOutboxRule.nextToSend(state, t + 2_100L)
        assertEquals("q2", next2.next?.id)

        // Unreachable keeps q1 in queue and removes the sent marker so reconnect can retry it.
        val unreachable = AskOutboxRule.finishSent(state, "q1", AskOutboxRule.SendOutcome.UNREACHABLE, t + 3_000L)
        assertEquals(listOf("q1", "q2"), unreachable.state.queue.map { it.id })
        assertTrue(unreachable.state.sent.isEmpty())

        // Mark sent again and succeed: removes both item and sent marker.
        state = AskOutboxRule.markSent(unreachable.state, "q1", t + 4_000L)
        val answered = AskOutboxRule.finishSent(state, "q1", AskOutboxRule.SendOutcome.ANSWERED, t + 5_000L)
        assertEquals(listOf("q2"), answered.state.queue.map { it.id })
        assertTrue(answered.state.sent.isEmpty())

        // Explicit failure removes both item and sent marker.
        state = AskOutboxRule.markSent(answered.state, "q2", t + 6_000L)
        val failed = AskOutboxRule.finishSent(state, "q2", AskOutboxRule.SendOutcome.EXPLICIT_FAILURE, t + 7_000L)
        assertTrue(failed.state.queue.isEmpty())
        assertTrue(failed.state.sent.isEmpty())
    }

    @Test
    fun `ambiguous failure and orphaned in-flight markers never retry and vanish at expiry`() {
        val t = 20_000L
        var state = AskOutboxRule.State()
        state = (AskOutboxRule.enqueue(state, entry("q1", t), t) as AskOutboxRule.EnqueueResult.Queued).state
        state = (AskOutboxRule.enqueue(state, entry("q2", t + 1_000L), t + 1_000L) as AskOutboxRule.EnqueueResult.Queued).state

        // Ambiguous failure (e.g. timed_out / connection dropped after sending):
        // removes q1 from queue, retains sent marker until expiry so q1 cannot be re-queued/asked twice.
        state = AskOutboxRule.markSent(state, "q1", t + 2_000L)
        val ambiguous = AskOutboxRule.finishSent(state, "q1", AskOutboxRule.SendOutcome.AMBIGUOUS_FAILURE, t + 3_000L)
        state = ambiguous.state
        assertEquals(listOf("q2"), state.queue.map { it.id })
        assertEquals(listOf("q1"), state.sent.map { it.id })
        assertTrue(AskOutboxRule.enqueue(state, entry("q1", t + 4_000L), t + 4_000L) is AskOutboxRule.EnqueueResult.Duplicate)

        // Simulate process restart while q2 was in-flight: q2 is still in queue and sent, not in activeInFlightIds.
        state = AskOutboxRule.markSent(state, "q2", t + 4_000L)
        val dropped = AskOutboxRule.dropOrphanedSent(state, activeInFlightIds = emptySet(), nowMs = t + 5_000L)
        assertEquals(listOf("q2"), dropped.droppedOrphans.map { it.id })
        assertTrue(dropped.state.queue.isEmpty())
        assertEquals(listOf("q1", "q2"), dropped.state.sent.map { it.id })

        // Past expiry, all sent markers are purged too.
        val cleaned = AskOutboxRule.prune(dropped.state, t + 1_000L + AskOutboxRule.EXPIRY_MS)
        assertTrue(cleaned.state.sent.isEmpty())
    }

    @Test
    fun `cancel removes waiting item`() {
        val t = 10_000L
        var state = AskOutboxRule.State()
        state = (AskOutboxRule.enqueue(state, entry("q1", t), t) as AskOutboxRule.EnqueueResult.Queued).state
        state = (AskOutboxRule.enqueue(state, entry("q2", t + 500L), t + 500L) as AskOutboxRule.EnqueueResult.Queued).state

        val cancelled = AskOutboxRule.cancel(state, "q1", t + 1_000L)
        assertEquals("q1", cancelled.removed?.id)
        assertEquals(listOf("q2"), cancelled.state.queue.map { it.id })
        assertNull(AskOutboxRule.cancel(cancelled.state, "missing", t + 1_000L).removed)
    }

    @Test
    fun `classifies bridge errors accurately`() {
        assertEquals(AskOutboxRule.SendOutcome.ANSWERED, AskOutboxRule.classifyError(null))
        assertEquals(AskOutboxRule.SendOutcome.UNREACHABLE, AskOutboxRule.classifyError("Connection failed: Connection refused (os error 111)"))
        assertEquals(AskOutboxRule.SendOutcome.UNREACHABLE, AskOutboxRule.classifyError("Network is unreachable"))
        assertEquals(AskOutboxRule.SendOutcome.EXPLICIT_FAILURE, AskOutboxRule.classifyError("not_allowed"))
        assertEquals(AskOutboxRule.SendOutcome.EXPLICIT_FAILURE, AskOutboxRule.classifyError("not_running"))
        assertEquals(AskOutboxRule.SendOutcome.EXPLICIT_FAILURE, AskOutboxRule.classifyError("not_installed"))
        assertEquals(AskOutboxRule.SendOutcome.EXPLICIT_FAILURE, AskOutboxRule.classifyError("needs_confirmation"))
        assertEquals(AskOutboxRule.SendOutcome.EXPLICIT_FAILURE, AskOutboxRule.classifyError("Still answering the last one"))
        assertEquals(AskOutboxRule.SendOutcome.AMBIGUOUS_FAILURE, AskOutboxRule.classifyError("timed_out"))
        assertEquals(AskOutboxRule.SendOutcome.AMBIGUOUS_FAILURE, AskOutboxRule.classifyError("Timeout waiting for kdeconnect.pocketdesk.friday_answer response"))
        assertEquals(AskOutboxRule.SendOutcome.AMBIGUOUS_FAILURE, AskOutboxRule.classifyError("Connection closed by peer"))
        assertEquals(AskOutboxRule.SendOutcome.AMBIGUOUS_FAILURE, AskOutboxRule.classifyError("Failed to send kdeconnect.pocketdesk.friday_answer query: broken pipe"))
    }

    @Test
    fun `validates target host and pairing before sending`() {
        val e = entry("q1", 1_000L, address = "192.0.2.10", port = 1716, pairedId = "pc-one")
        val hosts = listOf(HostStore.Host("192.0.2.10", 4716, 1716))
        assertTrue(AskOutboxRule.isHostValid(e, hosts, { "pc-one" }, { false }))
        assertFalse(AskOutboxRule.isHostValid(e, emptyList(), { "pc-one" }, { false }))
        assertFalse(AskOutboxRule.isHostValid(e, hosts, { "pc-two" }, { false }))
        assertFalse(AskOutboxRule.isHostValid(e, hosts, { "pc-one" }, { true }))
    }

    @Test
    fun `encodes and decodes state cleanly and rejects corrupt json`() {
        val e1 = entry("q1", 10_000L, text = "https://example.com", question = null)
        val e2 = entry("q2", 20_000L, text = AskChatRule.NO_CONTEXT, question = "How is disk?")
        val state = AskOutboxRule.State(
            queue = listOf(e1, e2),
            sent = listOf(AskOutboxRule.SentMarker("q2", 20_000L + AskOutboxRule.EXPIRY_MS)),
        )
        val encoded = AskOutboxRule.encode(state)
        val decoded = AskOutboxRule.decode(encoded)
        assertEquals(state, decoded)
        assertEquals(AskOutboxRule.State(), AskOutboxRule.decode("{not-json"))
        assertEquals(AskOutboxRule.State(), AskOutboxRule.decode(null))
        assertNotNull(AskOutboxRule.createEntry("id", "192.0.2.10", 1716, null, "hi", null, "hi", 1L))
        assertNull(AskOutboxRule.createEntry("", "192.0.2.10", 1716, null, "hi", null, "hi", 1L))
    }

    @Test
    fun `a lost reply is retried only when the computer replays by request id`() {
        val e = entry("req-1", 1_000L)
        var state = (AskOutboxRule.enqueue(AskOutboxRule.State(), e, 1_000L) as AskOutboxRule.EnqueueResult.Queued).state
        state = AskOutboxRule.markSent(state, e.id, 1_100L)

        val old = AskOutboxRule.finishSent(state, e.id, AskOutboxRule.SendOutcome.AMBIGUOUS_FAILURE, 1_200L)
        assertTrue(old.state.queue.isEmpty())
        assertEquals(listOf(e.id), old.state.sent.map { it.id })

        val aware = AskOutboxRule.finishSent(state, e.id, AskOutboxRule.SendOutcome.AMBIGUOUS_FAILURE, 1_200L, idAware = true)
        assertEquals(listOf(e.id), aware.state.queue.map { it.id })
        assertTrue(aware.state.sent.isEmpty())
        assertNull(aware.removedEntry)
        assertEquals(e.id, AskOutboxRule.nextToSend(aware.state, 1_300L).next?.id)
        // It still expires at 10 minutes.
        assertEquals(listOf(e.id), AskOutboxRule.prune(aware.state, 1_000L + AskOutboxRule.EXPIRY_MS).expired.map { it.id })

        // An explicit failure is never retried, id or not.
        val explicit = AskOutboxRule.finishSent(state, e.id, AskOutboxRule.SendOutcome.EXPLICIT_FAILURE, 1_200L, idAware = true)
        assertTrue(explicit.state.queue.isEmpty())
    }
}
