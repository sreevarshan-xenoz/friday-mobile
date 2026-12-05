package dev.pocketdesk.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedialSignalsTest {
    @Test
    fun `network change redials a live stream (including PiP) after cooldown`() {
        assertFalse(
            RedialPolicy.shouldRedialStream(
                reason = RedialSignals.Reason.NETWORK,
                targetAddress = "192.0.2.10",
                eventAddress = null,
                isUp = true,
                isConnecting = false,
                isQuiet = false,
                retryable = false,
                nowMs = 5_000L,
                lastRedialMs = 3_000L,
            ),
        )
        assertTrue(
            RedialPolicy.shouldRedialStream(
                reason = RedialSignals.Reason.NETWORK,
                targetAddress = "192.0.2.10",
                eventAddress = null,
                isUp = true,
                isConnecting = false,
                isQuiet = false,
                retryable = false,
                nowMs = 6_000L,
                lastRedialMs = 3_000L,
            ),
        )
    }

    @Test
    fun `network change redials a down retryable stream immediately with no cooldown`() {
        assertTrue(
            RedialPolicy.shouldRedialStream(
                reason = RedialSignals.Reason.NETWORK,
                targetAddress = "192.0.2.10",
                eventAddress = null,
                isUp = false,
                isConnecting = false,
                isQuiet = false,
                retryable = true,
                nowMs = 2_100L,
                lastRedialMs = 1_000L,
            ),
        )
        assertFalse(
            RedialPolicy.shouldRedialStream(
                reason = RedialSignals.Reason.NETWORK,
                targetAddress = "192.0.2.10",
                eventAddress = null,
                isUp = false,
                isConnecting = false,
                isQuiet = false,
                retryable = false,
                nowMs = 10_000L,
                lastRedialMs = 0L,
            ),
        )
    }

    @Test
    fun `a second trigger right after a redial started is absorbed`() {
        for (reason in RedialSignals.Reason.values()) {
            assertFalse(
                "stream, $reason",
                RedialPolicy.shouldRedialStream(
                    reason = reason,
                    targetAddress = "192.0.2.10",
                    eventAddress = null,
                    isUp = false,
                    isConnecting = false,
                    isQuiet = false,
                    retryable = true,
                    nowMs = 5_070L,
                    lastRedialMs = 5_000L,
                ),
            )
            assertFalse(
                "session, $reason",
                RedialPolicy.shouldRedialSession(
                    reason = reason,
                    targetAddress = "192.0.2.10",
                    eventAddress = null,
                    isReadyOrWaiting = false,
                    isConnecting = false,
                    retryable = true,
                    nowMs = 5_070L,
                    lastRedialMs = 5_000L,
                ),
            )
        }
    }

    @Test
    fun `network change cancels a stuck connecting dial after short cooldown`() {
        assertFalse(
            RedialPolicy.shouldRedialStream(
                reason = RedialSignals.Reason.NETWORK,
                targetAddress = "192.0.2.10",
                eventAddress = null,
                isUp = false,
                isConnecting = true,
                isQuiet = false,
                retryable = false,
                nowMs = 1_500L,
                lastRedialMs = 1_000L,
            ),
        )
        assertTrue(
            RedialPolicy.shouldRedialStream(
                reason = RedialSignals.Reason.NETWORK,
                targetAddress = "192.0.2.10",
                eventAddress = null,
                isUp = false,
                isConnecting = true,
                isQuiet = false,
                retryable = false,
                nowMs = 2_000L,
                lastRedialMs = 1_000L,
            ),
        )
    }

    @Test
    fun `screen unlock and computer resume wake down or quiet streams without interrupting healthy ones`() {
        for (reason in listOf(RedialSignals.Reason.UNLOCK, RedialSignals.Reason.RESUME)) {
            assertFalse(
                "healthy live stream stays up on $reason",
                RedialPolicy.shouldRedialStream(
                    reason = reason,
                    targetAddress = "192.0.2.10",
                    eventAddress = null,
                    isUp = true,
                    isConnecting = false,
                    isQuiet = false,
                    retryable = false,
                    nowMs = 10_000L,
                    lastRedialMs = 0L,
                ),
            )
            assertTrue(
                "quiet stream redials on $reason",
                RedialPolicy.shouldRedialStream(
                    reason = reason,
                    targetAddress = "192.0.2.10",
                    eventAddress = null,
                    isUp = true,
                    isConnecting = false,
                    isQuiet = true,
                    retryable = false,
                    nowMs = 10_000L,
                    lastRedialMs = 0L,
                ),
            )
            assertTrue(
                "down retryable stream wakes timer on $reason",
                RedialPolicy.shouldRedialStream(
                    reason = reason,
                    targetAddress = "192.0.2.10",
                    eventAddress = null,
                    isUp = false,
                    isConnecting = false,
                    isQuiet = false,
                    retryable = true,
                    nowMs = 10_000L,
                    lastRedialMs = 0L,
                ),
            )
        }
    }

    @Test
    fun `resume events for another computer are ignored`() {
        assertFalse(
            RedialPolicy.shouldRedialStream(
                reason = RedialSignals.Reason.RESUME,
                targetAddress = "192.0.2.10",
                eventAddress = "192.0.2.20",
                isUp = false,
                isConnecting = false,
                isQuiet = false,
                retryable = true,
                nowMs = 10_000L,
                lastRedialMs = 0L,
            ),
        )
        assertTrue(
            RedialPolicy.shouldRedialStream(
                reason = RedialSignals.Reason.RESUME,
                targetAddress = "192.0.2.10",
                eventAddress = "192.0.2.10",
                isUp = false,
                isConnecting = false,
                isQuiet = false,
                retryable = true,
                nowMs = 10_000L,
                lastRedialMs = 0L,
            ),
        )
    }

    @Test
    fun `remote and sound session policy mirrors stream triggers`() {
        assertTrue(
            RedialPolicy.shouldRedialSession(
                reason = RedialSignals.Reason.NETWORK,
                targetAddress = "192.0.2.10",
                eventAddress = null,
                isReadyOrWaiting = true,
                isConnecting = false,
                retryable = false,
                nowMs = 10_000L,
                lastRedialMs = 5_000L,
            ),
        )
        assertFalse(
            RedialPolicy.shouldRedialSession(
                reason = RedialSignals.Reason.UNLOCK,
                targetAddress = "192.0.2.10",
                eventAddress = null,
                isReadyOrWaiting = true,
                isConnecting = false,
                retryable = true,
                nowMs = 10_000L,
                lastRedialMs = 0L,
            ),
        )
        assertTrue(
            RedialPolicy.shouldRedialSession(
                reason = RedialSignals.Reason.RESUME,
                targetAddress = "192.0.2.10",
                eventAddress = "192.0.2.10",
                isReadyOrWaiting = false,
                isConnecting = false,
                retryable = true,
                nowMs = 10_000L,
                lastRedialMs = 0L,
            ),
        )
    }

    @Test
    fun `signals advance sequence numbers monotonically with reason and address`() {
        val before = RedialSignals.currentSeq()
        RedialSignals.notifyNetworkChanged()
        val afterNet = RedialSignals.events.value
        assertEquals(before + 1, afterNet.seq)
        assertEquals(RedialSignals.Reason.NETWORK, afterNet.reason)

        RedialSignals.notifyScreenUnlocked()
        val afterUnlock = RedialSignals.events.value
        assertEquals(afterNet.seq + 1, afterUnlock.seq)
        assertEquals(RedialSignals.Reason.UNLOCK, afterUnlock.reason)

        RedialSignals.notifyComputerResumed("192.0.2.10")
        val afterResume = RedialSignals.events.value
        assertEquals(afterUnlock.seq + 1, afterResume.seq)
        assertEquals(RedialSignals.Reason.RESUME, afterResume.reason)
        assertEquals("192.0.2.10", afterResume.address)
    }
}
