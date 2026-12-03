package dev.pocketdesk.android.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskShareRuleTest {
    @Test
    fun extractsAndTrimsPlainTextAndLinks() {
        val text = AskShareRule.extract(
            action = AskShareRule.ACTION_SEND,
            mimeType = "text/plain",
            hasStream = false,
            text = "  https://example.com/article?a=1 \n\t ",
        )
        assertEquals(AskShareRule.Extracted.Text("https://example.com/article?a=1"), text)

        val withCharset = AskShareRule.extract(
            action = AskShareRule.ACTION_SEND,
            mimeType = "text/plain; charset=utf-8",
            hasStream = false,
            text = "\r\n  First line\r\nSecond line  \n",
        )
        assertEquals(AskShareRule.Extracted.Text("First line\nSecond line"), withCharset)
    }

    @Test
    fun fallsBackToSubjectOnlyWhenTextIsBlank() {
        val fromSubject = AskShareRule.extract(
            action = AskShareRule.ACTION_SEND,
            mimeType = "text/plain",
            hasStream = false,
            text = "   ",
            subject = "  Shared title  ",
        )
        assertEquals(AskShareRule.Extracted.Text("Shared title"), fromSubject)

        val prefersText = AskShareRule.extract(
            action = AskShareRule.ACTION_SEND,
            mimeType = "text/plain",
            hasStream = false,
            text = "https://example.com",
            subject = "Ignored title",
        )
        assertEquals(AskShareRule.Extracted.Text("https://example.com"), prefersText)
    }

    @Test
    fun rejectsBlankAndStripsControlAndBidiCharacters() {
        assertEquals(
            AskShareRule.Extracted.Empty,
            AskShareRule.extract(AskShareRule.ACTION_SEND, "text/plain", false, " \n\t "),
        )
        assertEquals(
            AskShareRule.Extracted.Empty,
            AskShareRule.extract(AskShareRule.ACTION_SEND, "text/plain", false, null, null),
        )
        assertNull(AskShareRule.clean("\u0007\u202E\u2066"))
        assertEquals("pay cod.exex", AskShareRule.clean("  pay \u202Ecod.exe\u2066x\u2069\u0007  "))
    }

    @Test
    fun enforcesLengthCapWithEllipsis() {
        val long = "a".repeat(AskShareRule.MAX_CHARS + 500)
        val extracted = AskShareRule.extract(
            action = AskShareRule.ACTION_SEND,
            mimeType = "text/plain",
            hasStream = false,
            text = long,
        ) as AskShareRule.Extracted.Text
        assertEquals(AskShareRule.MAX_CHARS, extracted.text.length)
        assertTrue(extracted.text.endsWith("…"))

        val exact = "b".repeat(AskShareRule.MAX_CHARS)
        val exactExtracted = AskShareRule.extract(
            action = AskShareRule.ACTION_SEND,
            mimeType = "text/plain",
            hasStream = false,
            text = exact,
        ) as AskShareRule.Extracted.Text
        assertEquals(exact, exactExtracted.text)

        val trimmedBoundary = AskShareRule.clean("word   " + "x".repeat(20), maxChars = 8)
        assertEquals("word…", trimmedBoundary)
    }

    @Test
    fun rejectsFilesImagesAndUnsupportedActions() {
        assertEquals(
            AskShareRule.Extracted.Unsupported,
            AskShareRule.extract(AskShareRule.ACTION_SEND, "image/png", false, "caption"),
        )
        assertEquals(
            AskShareRule.Extracted.Unsupported,
            AskShareRule.extract(AskShareRule.ACTION_SEND, "text/plain", hasStream = true, "https://example.com"),
        )
        assertEquals(
            AskShareRule.Extracted.Unsupported,
            AskShareRule.extract("android.intent.action.SEND_MULTIPLE", "text/plain", false, "hello"),
        )
        assertEquals(
            AskShareRule.Extracted.Unsupported,
            AskShareRule.extract(AskShareRule.ACTION_SEND, "*/*", false, "hello"),
        )
    }

    @Test
    fun previewCollapsesLinesAndCapsLength() {
        assertEquals("one two three", AskShareRule.preview("  one\n\ttwo   three  "))
        val longPreview = AskShareRule.preview("word ".repeat(50), maxChars = 20)
        assertTrue(longPreview.length <= 20)
        assertTrue(longPreview.endsWith("…"))
    }
}
