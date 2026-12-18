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

    /**
     * Whether a question from a computer that is not the phone's own gets a
     * quiet notice (P-3): the phone answers only its own computer's, so the
     * rest was dropped unseen. Only while it still waits, and with the switch on.
     */
    fun otherComputerNotice(on: Boolean, ownComputer: Boolean, expiresUnix: Long, nowUnix: Long): Boolean =
        on && !ownComputer && nowUnix < expiresUnix

    /** How long the question still waits, in milliseconds; 0 once its time is up (P-8). */
    fun millisLeft(expiresUnix: Long, nowMs: Long): Long = (expiresUnix * 1000 - nowMs).coerceAtLeast(0)

    /** Whether Yes may be said: only behind a lock the phone has. */
    fun mayAnswerYes(deviceSecure: Boolean): Boolean = deviceSecure

    /** The answer's body, or null for an id the computer would not take. */
    fun body(id: String, yes: Boolean): String? =
        if (ID.matches(id)) """{"id":"$id","answer":"${if (yes) "yes" else "no"}"}""" else null
}
