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
    fun `another computer's question that still waits gets a notice, not an answer box (P-3)`() {
        assertEquals(true, AskRule.otherComputerNotice(on = true, ownComputer = false, expiresUnix = 120, nowUnix = 100))
        // Its own computer's is offered, not noticed; off or expired says nothing.
        assertEquals(false, AskRule.otherComputerNotice(on = true, ownComputer = true, expiresUnix = 120, nowUnix = 100))
        assertEquals(false, AskRule.otherComputerNotice(on = false, ownComputer = false, expiresUnix = 120, nowUnix = 100))
        assertEquals(false, AskRule.otherComputerNotice(on = true, ownComputer = false, expiresUnix = 120, nowUnix = 120))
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
