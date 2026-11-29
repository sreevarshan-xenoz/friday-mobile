package dev.pocketdesk.android.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskChatRuleTest {
    private fun turn(q: String, a: String) = AskChatRule.Turn(q, a)

    @Test
    fun theFirstAskQuotesWhatWasSharedOrNothing() {
        assertEquals("a link", AskChatRule.context("a link", emptyList()))
        assertEquals(AskChatRule.NO_CONTEXT, AskChatRule.context(null, emptyList()))
        assertEquals(AskChatRule.NO_CONTEXT, AskChatRule.context("  ", emptyList()))
    }

    @Test
    fun aFollowUpCarriesTheEarlierExchangesOldestFirst() {
        val c = AskChatRule.context(null, listOf(turn(" one? ", " first "), turn("two?", "second")))
        assertEquals("Earlier in this chat:\nQ: one?\nA: first\n\nQ: two?\nA: second", c)
    }

    @Test
    fun aFollowUpAboutSharedTextKeepsTheText() {
        val c = AskChatRule.context("the link", listOf(turn("why?", "because")))
        assertTrue(c.startsWith("Shared text:\nthe link\n\nEarlier in this chat:\n"))
        assertTrue(c.endsWith("A: because"))
    }

    @Test
    fun aLongChatKeepsTheLatestThatFit() {
        val history = (1..20).map { turn("question $it", "x".repeat(2000)) }
        val c = AskChatRule.context("s".repeat(5000), history)
        assertTrue(c.length <= AskChatRule.CONTEXT_BUDGET)
        assertTrue(c.contains("question 20"))
        assertFalse(c.contains("question 1\n"))
    }

    @Test
    fun sendingNeedsWordsOrASharedTextOnTheFirstAsk() {
        assertFalse(AskChatRule.canSend("  ", null, firstAsk = true))
        assertTrue(AskChatRule.canSend("hi", null, firstAsk = false))
        assertTrue(AskChatRule.canSend("", "shared", firstAsk = true))
        assertFalse(AskChatRule.canSend("", "shared", firstAsk = false))
        assertNull(AskChatRule.question("   "))
        assertEquals("hi", AskChatRule.question(" hi "))
    }
}
