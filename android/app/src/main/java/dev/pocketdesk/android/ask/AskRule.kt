package dev.pocketdesk.android.ask

/**
 * The rules for a question the computer puts to this phone (BF3), kept apart
 * from Android so they are tested. No is one tap: it can only stop
 * something. Yes takes the phone's fingerprint or screen lock, so a phone
 * with no lock cannot say Yes.
 */
object AskRule {
    /** The answer's packet. */
    const val ANSWER = "kdeconnect.pocketdesk.ask_answer"

    enum class Decision { Offer, Off, NotOwnComputer, Expired }

    private val ID = Regex("^[A-Za-z0-9-]{1,64}$")

    fun decide(on: Boolean, ownComputer: Boolean, expiresUnix: Long, nowUnix: Long): Decision = when {
        !on -> Decision.Off
        !ownComputer -> Decision.NotOwnComputer
        nowUnix >= expiresUnix -> Decision.Expired
        else -> Decision.Offer
    }

    /** How long a computer's notice rests after it was posted (P-3). */
    const val NOTICE_REST_MS = 24 * 60 * 60 * 1000L

    /**
     * Whether a question from a computer that is not the phone's own gets a
     * quiet notice (P-3): the phone answers only its own computer's, so the
     * rest was dropped unseen. Only while it still waits, with the switch on
     * and an own computer to name, and at most once in [NOTICE_REST_MS] for
     * each computer ([lastNoticeMs]: when it was last noticed, wall clock):
     * a computer's question comes again on each reconnect.
     */
    fun otherComputerNotice(
        on: Boolean,
        ownComputer: Boolean,
        hasOwn: Boolean,
        expiresUnix: Long,
        nowUnix: Long,
        lastNoticeMs: Long?,
        nowMs: Long,
    ): Boolean = on && hasOwn && !ownComputer && nowUnix < expiresUnix &&
        (lastNoticeMs == null || nowMs < lastNoticeMs || nowMs - lastNoticeMs >= NOTICE_REST_MS)

    /** How long the question still waits, in milliseconds; 0 once its time is up (P-8). */
    fun millisLeft(expiresUnix: Long, nowMs: Long): Long = (expiresUnix * 1000 - nowMs).coerceAtLeast(0)

    /** Whether the question's time is up, by the wall clock (P-8). */
    fun expired(expiresUnix: Long, nowMs: Long): Boolean = nowMs / 1000 >= expiresUnix

    /**
     * How long to sleep before looking at the clock again (P-8): a coroutine
     * delay counts the time the CPU runs, not the wall clock, so one long
     * delay to the expiry would let a phone that slept show buttons past
     * it. A second at most, less when the end is nearer.
     */
    fun nextLookMs(expiresUnix: Long, nowMs: Long): Long = millisLeft(expiresUnix, nowMs).coerceIn(50L, 1_000L)

    /** Whether Yes may be said: only behind a lock the phone has. */
    fun mayAnswerYes(deviceSecure: Boolean): Boolean = deviceSecure

    /** The answer's body, or null for an id the computer would not take. */
    fun body(id: String, yes: Boolean): String? =
        if (ID.matches(id)) """{"id":"$id","answer":"${if (yes) "yes" else "no"}"}""" else null
}
