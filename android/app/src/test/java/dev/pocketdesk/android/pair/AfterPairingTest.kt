package dev.pocketdesk.android.pair

import dev.pocketdesk.android.ui.AutoReconnect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AfterPairingTest {
    @Test
    fun afterPairingReturnsToHomeWithNoAutoSession() {
        assertEquals(AfterPairing.Next.RETURN_TO_HOME, AfterPairing.nextAfterPairing())
        assertFalse(
            AfterPairing.shouldAutoRetryStream(
                pairedInSession = true,
                autoReconnect = true,
                retryable = true,
            ),
        )
        assertFalse(
            AfterPairing.shouldAutoRetryStream(
                pairedInSession = true,
                autoReconnect = false,
                retryable = true,
            ),
        )
        assertFalse(
            AfterPairing.shouldAutoRetryStream(
                pairedInSession = true,
                autoReconnect = true,
                retryable = AutoReconnect.retryable("stalled"),
            ),
        )
    }

    @Test
    fun existingSessionReconnectIsUnchanged() {
        assertTrue(
            AfterPairing.shouldAutoRetryStream(
                pairedInSession = false,
                autoReconnect = true,
                retryable = AutoReconnect.retryable("stalled"),
            ),
        )
        assertFalse(
            AfterPairing.shouldAutoRetryStream(
                pairedInSession = false,
                autoReconnect = false,
                retryable = AutoReconnect.retryable("stalled"),
            ),
        )
        assertFalse(
            AfterPairing.shouldAutoRetryStream(
                pairedInSession = false,
                autoReconnect = true,
                retryable = AutoReconnect.retryable("stream closed by the desktop: session refused"),
            ),
        )
    }
}
