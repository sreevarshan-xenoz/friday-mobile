package dev.pocketdesk.android.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FridayFeedRuleTest {
    @Test
    fun `parses feed entries masking secrets capping lines at 120 and dropping bad ids`() {
        val longLine = "filesystem.write: write /tmp/${"x".repeat(130)}\nnext"
        // Built at run time so no secret-looking text sits in the source.
        val fake = listOf("super", "secret", "99").joinToString("")
        val json = """
            {
              "entries": [
                {"id": "e1", "what": "power-profile: set --token=${fake}", "when": "14:20", "ts": 100, "undoable": false},
                {"id": "e2", "what": ${org.json.JSONObject.quote(longLine)}, "when": "14:21", "ts": 101, "undoable": true},
                {"id": "bad id!", "what": "ignored", "when": "14:22", "ts": 102, "undoable": true}
              ]
            }
        """.trimIndent()
        val res = FridayFeedRule.parseFeed(json) as FridayFeedRule.FeedResult.Entries
        assertFalse(res.off)
        assertEquals(2, res.items.size)
        assertFalse(res.items[0].what.contains(fake))
        assertTrue(res.items[0].what.contains("***"))
        assertFalse(res.items[0].undoable)

        assertTrue(res.items[1].undoable)
        assertEquals(FridayFeedRule.MAX_LINE_CHARS, res.items[1].what.codePointCount(0, res.items[1].what.length))
        assertTrue(res.items[1].what.endsWith("…"))
    }

    @Test
    fun `a marker the computer already masked is not masked again`() {
        val line = "curl -H Authorization: Bearer [secret masked] https://example.com"
        assertEquals(line, HardStopRule.maskSecrets(line))
        // Text around the marker is still masked.
        val fake = listOf("super", "secret", "99").joinToString("")
        val mixed = HardStopRule.maskSecrets("a [secret masked] b --token=$fake")
        assertTrue(mixed.contains("[secret masked]"))
        assertFalse(mixed.contains(fake))
    }

    @Test
    fun `caps entry count at 10 and handles off and error replies`() {
        val entriesJson = (0 until 13).joinToString(",") { i ->
            """{"id":"id-$i","what":"step $i","when":"10:00","ts":$i,"undoable":false}"""
        }
        val capped = FridayFeedRule.parseFeed("""{"entries":[$entriesJson]}""") as FridayFeedRule.FeedResult.Entries
        assertEquals(FridayFeedRule.MAX_ENTRIES, capped.items.size)
        assertEquals("id-9", capped.items.last().id)

        val off = FridayFeedRule.parseFeed("""{"entries":[],"off":true}""") as FridayFeedRule.FeedResult.Entries
        assertTrue(off.off)
        assertTrue(off.items.isEmpty())

        val err = FridayFeedRule.parseFeed("""{"error":"not_allowed"}""") as FridayFeedRule.FeedResult.Error
        assertEquals("not_allowed", err.reason)

        assertNull(FridayFeedRule.parseFeed("not json"))
        assertNull(FridayFeedRule.parseFeed("""{}"""))
    }

    @Test
    fun `parses undo replies and enforces one-at-a-time undo button state`() {
        val done = FridayFeedRule.parseUndoReply("""{"id":"a1","ok":true,"message":"notes.txt is back"}""")
        assertEquals(FridayFeedRule.UndoResult.Done("a1", "notes.txt is back"), done)

        val cant = FridayFeedRule.parseUndoReply("""{"id":"a1","ok":false,"error":"notes.txt changed since"}""")
        assertEquals(FridayFeedRule.UndoResult.Cant("a1", "notes.txt changed since"), cant)

        val entries = listOf(
            FridayFeedRule.Entry("a1", "filesystem.write: write notes.txt", "14:20", 10, undoable = true),
            FridayFeedRule.Entry("a2", "power-profile: set power-saver", "14:19", 9, undoable = false),
        )
        assertTrue(FridayFeedRule.canOfferUndo(entries[0], busyId = null))
        assertFalse(FridayFeedRule.canOfferUndo(entries[0], busyId = "a1"))
        assertFalse(FridayFeedRule.canOfferUndo(entries[1], busyId = null))

        val updated = FridayFeedRule.applyUndoSuccess(entries, "a1")
        assertFalse(updated[0].undoable)
        assertEquals("filesystem.write: write notes.txt", updated[0].what)
    }
}
