package dev.pocketdesk.android.ui

import dev.pocketdesk.android.R
import dev.pocketdesk.android.stream.StreamStatus
import dev.pocketdesk.android.stream.StreamTransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlainErrorTest {
    @Test
    fun theBridgesOwnTextBecomesAPlainSentence() {
        val cases = mapOf(
            "Connection failed: Connection refused (os error 111)" to R.string.err_host_unreachable,
            "connect timed out after 10s" to R.string.err_timeout,
            "TLS handshake failed: invalid peer certificate" to R.string.err_trust_mismatch,
            "quic::ConnectionError::ApplicationClosed" to R.string.err_link_dropped,
            "Failed to create endpoint: bind" to R.string.err_generic,
            "Connection not available after connect" to R.string.err_generic,
        )
        for ((raw, expected) in cases) {
            assertEquals(raw, Plain.Res(expected), plainError(raw))
        }
    }

    /**
     * A handshake the far side closed is nothing answering (a tunnel with
     * nothing behind it, a server stopping), never a changed certificate:
     * "pair again" would send the owner the wrong way.
     */
    @Test
    fun aHandshakeClosedOnIsNothingAnsweringNotATrustMismatch() {
        val raw = "Connection failed: connection to 127.0.0.1:1716 failed: TLS: tls handshake eof"
        assertEquals(Plain.Res(R.string.err_host_unreachable), plainError(raw))
        assertFalse(errorSuggestsRepair(raw))
        assertEquals(Plain.Res(R.string.err_trust_mismatch), plainError("TLS handshake failed: invalid peer certificate"))
        assertTrue(errorSuggestsRepair("TLS handshake failed: invalid peer certificate"))
    }

    /**
     * A computer whose key changed is told as such even when the internet
     * road's timeout comes with it in the race's joined reason (P-2), and
     * the way out, Pair again, is offered.
     */
    @Test
    fun aChangedKeyIsSaidEvenBesideATimeout() {
        val raw = "LAN: Certificate for 192.0.2.7:4716 has changed since the last connection. " +
            "This could be a man-in-the-middle attack. · WAN: connect timed out after 20s"
        assertEquals(R.string.err_trust_mismatch, humanizeError(raw))
        assertTrue(errorSuggestsRepair(raw))
        // A timeout alone stays a timeout, with no Pair again.
        assertEquals(R.string.err_timeout, humanizeError("connect timed out after 10s"))
        assertFalse(errorSuggestsRepair("connect timed out after 10s"))
    }

    /** Pair again stays offered beside a closed handshake on the other road (P-2). */
    @Test
    fun aChangedKeyBesideAClosedHandshakeStillOffersPairAgain() {
        val raw = "LAN: Certificate for 192.0.2.7:4716 has changed since the last connection. · WAN: tls handshake eof"
        assertTrue(errorSuggestsRepair(raw))
        // Without the key-changed words, a closed handshake is still nothing answering.
        assertFalse(errorSuggestsRepair("LAN: tls handshake eof · WAN: tls handshake eof"))
        // The words that replace the changed-key reason need no "certificate" in them.
        assertTrue(errorSuggestsRepair(KEY_CHANGED_REASON))
        val withoutCertificate = "LAN: has changed since the last connection · WAN: tls handshake eof"
        assertTrue(errorSuggestsRepair(withoutCertificate))
    }

    /** The changed-key card is not painted over by the dial behind it (P-2). */
    @Test
    fun theChangedKeyCardStaysUntilThePersonActs() {
        val card = StreamStatus.Down(KEY_CHANGED_REASON)
        assertTrue(KeyChangedCard.shown(card))
        // A late Up, another Down, or Connecting from the old dial: ignored.
        for (late in listOf(
            StreamStatus.Up(StreamTransportKind.Wan),
            StreamStatus.Down("LAN: x · WAN: timed out"),
            StreamStatus.Connecting,
        )) {
            assertEquals(card, KeyChangedCard.accept(card, late))
        }
        // Any other card gives way as before; Retry resets to Connecting first.
        val other = StreamStatus.Down("timed out")
        assertFalse(KeyChangedCard.shown(other))
        assertEquals(StreamStatus.Connecting, KeyChangedCard.accept(other, StreamStatus.Connecting))
        assertEquals(StreamStatus.Up(StreamTransportKind.Lan), KeyChangedCard.accept(StreamStatus.Connecting, StreamStatus.Up(StreamTransportKind.Lan)))
    }

    /** The compare-only check's answer, as the session screen's reason (P-2). */
    @Test
    fun theIdentityCheckSaysChangedOnlyWhenChanged() {
        val reason = keyChangedReason("changed")
        assertEquals(KEY_CHANGED_REASON, reason)
        assertEquals(R.string.err_trust_mismatch, humanizeError(reason!!))
        assertTrue(errorSuggestsRepair(reason))
        for (other in listOf("matches", "not_pinned", "not_pocketdesk", "closed", "failed", null)) {
            assertEquals(other, null, keyChangedReason(other))
        }
    }

    /** A session the computer's permissions turned down says which switch (N5). */
    @Test
    fun aRefusalForWantOfAPermissionNamesIt() {
        assertEquals(
            R.string.err_input_not_allowed,
            humanizeError("stream closed by the desktop: input not allowed"),
        )
        assertEquals(
            R.string.err_sound_not_allowed,
            humanizeError("stream closed by the desktop: sound not allowed"),
        )
        // The owner narrowed what the phone may do during the session.
        assertEquals(R.string.err_permissions_changed, humanizeError("permissions changed"))
    }

    /** S2: the computer unpaired the phone mid-session; not a dropped link. */
    @Test
    fun aSessionEndedForWantOfPairingSaysSoAndOffersPairing() {
        val raw = "stream closed by the desktop: not paired"
        assertEquals(R.string.err_unpaired, humanizeError(raw))
        assertTrue(errorSuggestsRepair(raw))
        // The remote and the sound session pass the bare reason.
        assertEquals(R.string.err_unpaired, humanizeError("not paired"))
        // The gate's refusal names pairing too, and keeps its own words.
        assertEquals(
            R.string.err_session_refused,
            humanizeError("session refused: the device is not paired, or the owner did not approve it"),
        )
        // A plain end is still a dropped link.
        assertEquals(R.string.err_link_dropped, humanizeError("stream closed by the desktop: closed"))
    }

    /**
     * S2: a session the computer ended is not a dropped link: its encoder
     * gave up, or it ended it for its own reasons; and neither offers Pair again.
     */
    @Test
    fun aSessionTheComputerEndedSaysSo() {
        val failed = "stream closed by the desktop: encoder failed"
        assertEquals(R.string.err_encoder_failed, humanizeError(failed))
        assertFalse(errorSuggestsRepair(failed))
        val ended = "stream closed by the desktop: session ended"
        assertEquals(R.string.err_session_ended, humanizeError(ended))
        assertFalse(errorSuggestsRepair(ended))
        // The phone's own words for a stall stay a dropped link.
        assertEquals(R.string.err_link_dropped, humanizeError("video feed stalled — connection closed"))
    }

    @Test
    fun aSentenceForAPersonIsKept() {
        for (said in listOf(
            "The computer refused the folder: files over the internet are off on that computer",
            "Allow or deny it in the Pocketdesk app.",
            "This file is hidden.",
        )) {
            assertEquals(Plain.Sentence(said), plainError(said))
        }
    }

    /** The app's and the computer's own lowercase sentences (U2 review). */
    @Test
    fun aLowercaseSentenceForAPersonIsKeptWithACapital() {
        val cases = mapOf(
            "wake is off for this computer" to "Wake is off for this computer",
            "another phone holds privacy mode" to "Another phone holds privacy mode",
            "this phone already trusts a different computer at 192.0.2.1; remove it first" to
                "This phone already trusts a different computer at 192.0.2.1; remove it first",
            "screen lock is not supported on this OS yet" to "Screen lock is not supported on this OS yet",
        )
        for ((said, shown) in cases) {
            assertEquals(Plain.Sentence(shown), plainError(said))
        }
    }

    @Test
    fun nothingSaidIsTheGenericLine() {
        assertEquals(Plain.Res(R.string.err_generic), plainError(null))
        assertEquals(Plain.Res(R.string.err_generic), plainError("  "))
    }

    /**
     * The computer's refusals on the Bluetooth road say what waits, in the
     * app's own words and language.
     */
    @Test
    fun aBluetoothRefusalIsSaidInTheAppsWords() {
        assertEquals(
            Plain.Res(R.string.err_waits_for_wifi),
            plainError("The computer refused the file: over 8 MiB over Bluetooth: the file waits for Wi-Fi"),
        )
        assertEquals(
            Plain.Res(R.string.err_waits_for_wifi),
            plainError("The computer refused the download: over 8 MiB over Bluetooth: the file waits for Wi-Fi"),
        )
        assertEquals(
            Plain.Res(R.string.err_bluetooth_one_at_a_time),
            plainError("The computer refused the file: one file at a time over Bluetooth: try again once the other has crossed"),
        )
    }
}

