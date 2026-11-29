package dev.pocketdesk.android.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskChatRuleTest {
    @Test
    fun theFirstAskQuotesWhatWasSharedOrNothing() {
        assertEquals("a link", AskChatRule.context("a link", null))
        assertEquals(AskChatRule.NO_CONTEXT, AskChatRule.context(null, null))
        assertEquals(AskChatRule.NO_CONTEXT, AskChatRule.context("  ", null))
    }

    @Test
    fun aFollowUpCarriesTheExchangeBeforeIt() {
        val c = AskChatRule.context(null, AskChatRule.Turn(" why? ", " because "))
        assertEquals("Earlier in this chat you were asked: why?\nYou answered: because", c)
        // A follow-up about shared text keeps the text.
        val s = AskChatRule.context("the link", AskChatRule.Turn("why?", "because"))
        assertTrue(s.startsWith("Shared text:\nthe link\n\n"))
        assertTrue(s.endsWith("You answered: because"))
    }

    @Test
    fun aLongAnswerIsCut() {
        val c = AskChatRule.context(null, AskChatRule.Turn("q", "x".repeat(5000)))
        assertTrue(c.endsWith("…"))
        assertTrue(c.length < 1700)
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
