package dev.pocketdesk.android.ask

import dev.pocketdesk.android.R
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardStopRuleTest {
    @Test
    fun payloadParsesWithAndWithoutHardStop() {
        val withStop = JSONObject()
            .put("host", "192.0.2.7")
            .put("port", 1716)
            .put("id", "ask-1")
            .put("question", "Pay invoice?")
            .put("expires_unix", 2_000L)
            .put(
                "stop",
                JSONObject()
                    .put("kind", "spend")
                    .put("details", JSONArray(listOf("Amount: $49.00", "Payee: Acme Corp"))),
            )
        val withoutStop = JSONObject()
            .put("host", "192.0.2.7")
            .put("port", 1716)
            .put("id", "ask-2")
            .put("question", "Deploy now?")
            .put("expires_unix", 2_100L)

        val payloads = HardStopRule.parsePayloads(JSONArray(listOf(withStop, withoutStop)).toString())
        assertEquals(2, payloads.size)
        assertNotNull(payloads[0].stop)
        assertNull(payloads[1].stop)

        val stop = HardStopRule.parse(payloads[0].stop)!!
        assertEquals(HardStopRule.Kind.Spend, stop.kind)
        assertEquals(listOf("Amount: $49.00", "Payee: Acme Corp"), stop.details)
        assertNull(HardStopRule.parse(payloads[1].stop))
    }

    @Test
    fun missingOrMalformedStopIsIgnored() {
        assertNull(HardStopRule.parse(null))
        assertNull(HardStopRule.parse(""))
        assertNull(HardStopRule.parse("not json"))
        assertNull(HardStopRule.parse("""{"kind":"unknown","details":["x"]}"""))
        assertNull(HardStopRule.parse("""{"kind":"send","details":"not-an-array"}"""))

        val emptyDetails = HardStopRule.parse("""{"kind":"install"}""")!!
        assertEquals(HardStopRule.Kind.Install, emptyDetails.kind)
        assertTrue(emptyDetails.details.isEmpty())
    }

    @Test
    fun oversizeDetailLinesAndLineCountAreTruncated() {
        val oversize = "x".repeat(HardStopRule.MAX_LINE_CHARS + 50)
        val lines = listOf(oversize) + (1..15).map { "line $it" }
        val json = JSONObject()
            .put("kind", "delete")
            .put("details", JSONArray(lines))
            .toString()

        val stop = HardStopRule.parse(json)!!
        assertEquals(HardStopRule.Kind.Delete, stop.kind)
        assertEquals(HardStopRule.MAX_LINES, stop.details.size)
        assertEquals(HardStopRule.MAX_LINE_CHARS, stop.details[0].length)
        assertTrue(stop.details[0].endsWith("…"))
        assertEquals("line ${HardStopRule.MAX_LINES - 1}", stop.details.last())

        val multiline = JSONObject()
            .put("kind", "delete")
            .put("details", JSONArray(listOf("/tmp/a.txt (12 B)\n- old\n+ new\n\n\u001B[31m+ red\u001B[0m")))
            .toString()
        assertEquals(
            listOf("/tmp/a.txt (12 B)", "- old", "+ new", "+ red"),
            HardStopRule.parse(multiline)!!.details,
        )
    }

    @Test
    fun secretsAreMaskedWhileNormalDetailsStayIntact() {
        val cases = listOf(
            "curl -H 'Authorization: " + "Bearer " + "t".repeat(12) + "' https://api.example.com" to
                "curl -H 'Authorization: Bearer ***' https://api.example.com",
            "psql postgres" + "://" + "alice:" + "p".repeat(10) + "@db.internal:5432/app" to
                "psql postgres://alice:***@db.internal:5432/app",
            "deploy --password=${"x".repeat(8)} --token ${"gh" + "p_"}${"a".repeat(36)}" to
                "deploy --password=*** --token ***",
            "+ API_KEY=\"${"sk" + "-proj-"}${"b".repeat(30)}\"" to
                "+ API_KEY=\"***\"",
            "key=" + "AK" + "IA" + "A".repeat(16) + " xo" + "xb-" + "1".repeat(10) to
                "key=*** ***",
            "-----" + "BEGIN " + "OPENSSH " + "PRIVATE " + "KEY-----" to
                "***",
            "Amount: $49.00" to "Amount: $49.00",
            "Payee: Acme Corp" to "Payee: Acme Corp",
            "Recipient: alice@example.com" to "Recipient: alice@example.com",
            "Subject: Your password reset" to "Subject: Your password reset",
            "sudo pacman -Syu" to "sudo pacman -Syu",
        )
        for ((input, expected) in cases) {
            assertEquals(expected, HardStopRule.maskSecrets(input))
        }
    }

    @Test
    fun renderTextIncludesStopKindAndMaskedDetailsForAllFourStops() {
        assertEquals(R.string.hard_stop_spend, HardStopRule.labelRes(HardStopRule.Kind.Spend))
        assertEquals(R.string.hard_stop_send, HardStopRule.labelRes(HardStopRule.Kind.Send))
        assertEquals(R.string.hard_stop_delete, HardStopRule.labelRes(HardStopRule.Kind.Delete))
        assertEquals(R.string.hard_stop_install, HardStopRule.labelRes(HardStopRule.Kind.Install))

        val spend = HardStopRule.parse(
            """{"kind":"spend","details":["Amount: $49.00","Payee: Acme Corp"]}""",
        )!!
        assertEquals(
            "Hard stop: Spending money\nAmount: $49.00\nPayee: Acme Corp",
            HardStopRule.renderText("Hard stop: Spending money", spend),
        )

        val send = HardStopRule.parse(
            """{"kind":"send","details":["Recipient: alice@example.com","Subject: Q4 report"]}""",
        )!!
        assertEquals(
            "Hard stop: Sending as you\nRecipient: alice@example.com\nSubject: Q4 report",
            HardStopRule.renderText("Hard stop: Sending as you", send),
        )

        val delete = HardStopRule.parse(
            """{"kind":"delete","details":["File: /home/user/notes.txt (4 KB)","- old line","+ API_KEY=${"sk" + "-proj-"}${"b".repeat(30)}"]}""",
        )!!
        val renderedDelete = HardStopRule.renderText("Hard stop: Deleting or overwriting", delete)
        assertTrue(renderedDelete.startsWith("Hard stop: Deleting or overwriting\n"))
        assertTrue(renderedDelete.contains("File: /home/user/notes.txt (4 KB)"))
        assertTrue(renderedDelete.contains("+ API_KEY=***"))
        assertFalse(renderedDelete.contains("sk-proj-"))

        val install = HardStopRule.parse(
            """{"kind":"install","details":[]}""",
        )!!
        assertEquals(
            "Hard stop: Installing or sudo\nNo extra details provided.",
            HardStopRule.renderText("Hard stop: Installing or sudo", install, "No extra details provided."),
        )
        assertEquals(
            "Approve?\nHard stop: Spending money\nAmount: $49.00\nPayee: Acme Corp",
            HardStopRule.notificationText("Hard stop: Spending money", spend, "Approve?"),
        )
        assertEquals(
            "Hard stop: Spending money: Amount: $49.00",
            HardStopRule.logSummary("Hard stop: Spending money", spend, "Approve?"),
        )
    }
}
