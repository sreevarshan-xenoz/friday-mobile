package dev.pocketdesk.android.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AwaySummaryRuleTest {
    private val piece = { kind: AwaySummaryRule.Kind, n: Int ->
        val one = n == 1
        when (kind) {
            AwaySummaryRule.Kind.ANSWERS -> "$n ${if (one) "answer" else "answers"} ready"
            AwaySummaryRule.Kind.ALERTS -> "$n ${if (one) "alert" else "alerts"} missed"
            AwaySummaryRule.Kind.ASKS -> if (one) "$n question needs you" else "$n questions need you"
            AwaySummaryRule.Kind.APPROVALS -> "$n ${if (one) "approval" else "approvals"} missed"
            AwaySummaryRule.Kind.ACTIONS -> "$n ${if (one) "thing" else "things"} FRIDAY did"
        }
    }
    private val lead = { s: String -> "While you were away: $s" }

    @Test
    fun `asks only after 15 minutes apart`() {
        val t = 10_000_000L
        assertFalse(AwaySummaryRule.shouldAsk(0L, t))
        assertFalse(AwaySummaryRule.shouldAsk(t - AwaySummaryRule.AWAY_MS + 1, t))
        assertTrue(AwaySummaryRule.shouldAsk(t - AwaySummaryRule.AWAY_MS, t))
        assertTrue(AwaySummaryRule.shouldAsk(t - 3 * AwaySummaryRule.AWAY_MS, t))
        // A clock set back is not a gap.
        assertFalse(AwaySummaryRule.shouldAsk(t + 5_000L, t))
    }

    @Test
    fun `words the non-zero counts in a fixed order with singular and plural`() {
        val counts = AwaySummaryRule.Counts(answersReady = 2, alertsMissed = 0, asksWaiting = 1, approvalsMissed = 0)
        assertEquals(
            "While you were away: 2 answers ready, 1 question needs you",
            AwaySummaryRule.text(counts, piece, lead),
        )
        val all = AwaySummaryRule.Counts(1, 3, 2, 1, 4)
        assertEquals(
            "While you were away: 1 answer ready, 3 alerts missed, 2 questions need you, 1 approval missed, 4 things FRIDAY did",
            AwaySummaryRule.text(all, piece, lead),
        )
        assertTrue(AwaySummaryRule.opensFeed(all))
        assertFalse(AwaySummaryRule.opensFeed(counts))
    }

    @Test
    fun `says nothing when every count is zero`() {
        val none = AwaySummaryRule.Counts(0, 0, 0, 0)
        assertTrue(none.isEmpty())
        assertNull(AwaySummaryRule.text(none, piece, lead))
    }

    @Test
    fun `parses the computer's reply and ignores what it cannot read`() {
        assertEquals(
            AwaySummaryRule.Counts(2, 0, 1, 0, 5),
            AwaySummaryRule.parse("""{"answers_ready":2,"alerts_missed":0,"asks_waiting":1,"approvals_missed":0,"actions_done":5}"""),
        )
        // Old server without actions_done still parses cleanly.
        assertEquals(
            AwaySummaryRule.Counts(2, 0, 1, 0, 0),
            AwaySummaryRule.parse("""{"answers_ready":2,"alerts_missed":0,"asks_waiting":1,"approvals_missed":0}"""),
        )
        // A missing count is 0, a negative one too.
        assertEquals(AwaySummaryRule.Counts(3, 0, 0, 0, 0), AwaySummaryRule.parse("""{"answers_ready":3,"asks_waiting":-4}"""))
        // Not a summary at all.
        assertNull(AwaySummaryRule.parse("""{"error":"failed"}"""))
        assertNull(AwaySummaryRule.parse("not json"))
    }
}
