package dev.pocketdesk.android.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskRuleTest {
    @Test
    fun onlyTheOwnComputersWaitingQuestionIsOffered() {
        assertEquals(AskRule.Decision.Offer, AskRule.decide(on = true, ownComputer = true, expiresUnix = 120, nowUnix = 100))
        assertEquals(AskRule.Decision.Off, AskRule.decide(on = false, ownComputer = true, expiresUnix = 120, nowUnix = 100))
        assertEquals(
            AskRule.Decision.NotOwnComputer,
            AskRule.decide(on = true, ownComputer = false, expiresUnix = 120, nowUnix = 100),
        )
        assertEquals(AskRule.Decision.Expired, AskRule.decide(on = true, ownComputer = true, expiresUnix = 120, nowUnix = 120))
    }

    @Test
    fun yesTakesALockAndNoDoesNot() {
        assertTrue(AskRule.mayAnswerYes(deviceSecure = true))
        assertFalse(AskRule.mayAnswerYes(deviceSecure = false))
    }

    @Test
    fun theAnswerNamesItsQuestionAndNothingElse() {
        assertEquals("""{"id":"q-1","answer":"yes"}""", AskRule.body("q-1", yes = true))
        assertEquals("""{"id":"q-1","answer":"no"}""", AskRule.body("q-1", yes = false))
        assertNull(AskRule.body("""q","answer":"yes""", yes = false))
        assertNull(AskRule.body("", yes = true))
    }

    @Test
    fun `another computer's question that still waits gets a notice once a day, not an answer box (P-3)`() {
        val day = AskRule.NOTICE_REST_MS
        fun notice(
            on: Boolean = true,
            own: Boolean = false,
            hasOwn: Boolean = true,
            expires: Long = 120,
            now: Long = 100,
            last: Long? = null,
            nowMs: Long = 10 * day,
        ) = AskRule.otherComputerNotice(on, own, hasOwn, expires, now, last, nowMs)
        assertEquals(true, notice())
        // Its own computer's is offered, not noticed; off or expired says nothing.
        assertEquals(false, notice(own = true))
        assertEquals(false, notice(on = false))
        assertEquals(false, notice(now = 120))
        // No own computer picked: the sentence "the computer it works with" would be wrong.
        assertEquals(false, notice(hasOwn = false))
        // Once in a day for each computer, however many times it asks again.
        assertEquals(false, notice(last = 10 * day - 1_000))
        assertEquals(false, notice(last = 9 * day + 1))
        assertEquals(true, notice(last = 9 * day))
        // A clock set back is not "recent".
        assertEquals(true, notice(last = 11 * day))
        // The answer box itself stays the own computer's alone.
        assertEquals(
            AskRule.Decision.NotOwnComputer,
            AskRule.decide(on = true, ownComputer = false, expiresUnix = 120, nowUnix = 100),
        )
    }

    @Test
    fun `the buttons wait only as long as the question does (P-8)`() {
        assertEquals(20_000L, AskRule.millisLeft(expiresUnix = 120, nowMs = 100_000))
        assertEquals(0L, AskRule.millisLeft(expiresUnix = 120, nowMs = 120_000))
        assertEquals(0L, AskRule.millisLeft(expiresUnix = 120, nowMs = 500_000))
    }
}
