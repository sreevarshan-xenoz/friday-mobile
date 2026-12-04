package dev.pocketdesk.android.pair

/**
 * What follows a successful pairing (kept apart from Compose so it is
 * tested): pairing saves the computer and returns to Home with a plain line
 * telling the person to tap Connect; it never opens or retries a screen
 * session by itself (a computer that has not granted screen-peek would
 * turn the session down, and one that has would stream unasked).
 */
object AfterPairing {
    /** Where the app goes once pairing finishes. */
    enum class Next {
        /** Return to Home with the paired notice; never open or retry a session. */
        RETURN_TO_HOME,
    }

    /** What to do after pairing finishes (from a pairing code or the PIN sheet). */
    fun nextAfterPairing(): Next = Next.RETURN_TO_HOME

    /**
     * Whether a session screen's stream should start or retry by itself:
     * never after pairing just completed ([pairedInSession] = true), while an
     * existing live session's own reconnect on a dropped link
     * ([autoReconnect] and [retryable]) stays unchanged.
     */
    fun shouldAutoRetryStream(
        pairedInSession: Boolean,
        autoReconnect: Boolean,
        retryable: Boolean,
    ): Boolean = !pairedInSession && autoReconnect && retryable
}
