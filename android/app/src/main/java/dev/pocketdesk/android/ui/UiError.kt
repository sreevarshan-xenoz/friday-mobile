package dev.pocketdesk.android.ui

import androidx.annotation.StringRes
import dev.pocketdesk.android.R

/**
 * The bridge reports failures as raw Rust strings ("Connection failed: ...
 * Connection refused (os error 111)", certificate noise, server-declined
 * bodies). Users should never see those — map the known shapes to a
 * friendly message and log the raw text instead.
 */
@StringRes
fun humanizeError(raw: String): Int {
    val l = raw.lowercase()
    return when {
        // A key that changed is said first: the race of roads joins the
        // home road's reason with the internet road's, often a timeout (P-2).
        KEY_CHANGED_RAW in l || KEY_CHANGED_REASON in l -> R.string.err_trust_mismatch
        "connection refused" in l -> R.string.err_host_unreachable
        "timed out" in l || "timeout" in l -> R.string.err_timeout
        "no cached wan identity" in l -> R.string.err_lan_only
        // The far side closed during the handshake: nothing there to judge.
        HANDSHAKE_CLOSED in l -> R.string.err_host_unreachable
        "certificate" in l || "untrusted" in l || "handshake" in l ->
            R.string.err_trust_mismatch
        "session refused" in l -> R.string.err_session_refused
        // The computer's permissions turned the session down: say which.
        "input not allowed" in l -> R.string.err_input_not_allowed
        "sound not allowed" in l -> R.string.err_sound_not_allowed
        "permissions changed" in l -> R.string.err_permissions_changed
        // The computer ended the session: it no longer pairs this phone.
        "not paired" in l -> R.string.err_unpaired
        // The computer ended it: its encoder gave up, or its own reasons;
        // not a dropped link (S2).
        "encoder failed" in l -> R.string.err_encoder_failed
        "session ended" in l -> R.string.err_session_ended
        "declined" in l || "pairing" in l || PIN.containsMatchIn(l) -> R.string.err_pairing_declined
        "not connected" in l || "disconnected" in l || "closed" in l || "reset" in l ->
            R.string.err_link_dropped
        else -> R.string.err_generic
    }
}

/** Does this failure call for the "pair again" escape hatch? */
fun errorSuggestsRepair(raw: String): Boolean {
    val l = raw.lowercase()
    // A changed key first: the race of roads joins the home road's words
    // with the internet road's, which may be a closed handshake (P-2).
    if (KEY_CHANGED_RAW in l || KEY_CHANGED_REASON in l) return true
    if (HANDSHAKE_CLOSED in l) return false
    return "certificate" in l || "untrusted" in l || "handshake" in l ||
        "declined" in l || PIN.containsMatchIn(l) || "session refused" in l || "not paired" in l
}

/**
 * A handshake the far side closed (a tunnel with nothing behind it, a server
 * stopping): nothing answered, never a changed certificate. tokio-rustls's
 * words for it; a certificate it refuses reads "invalid peer certificate".
 */
private const val HANDSHAKE_CLOSED = "handshake eof"

/** The core's words when the pinned certificate no longer matches ([CertManager]'s verifier). */
private const val KEY_CHANGED_RAW = "has changed since the last connection"

/** What the session screen says when the compare-only check finds the computer's key changed (P-2). */
const val KEY_CHANGED_REASON = "certificate changed: this computer's key no longer matches"

/**
 * The reason for a session still connecting whose [identity] (the bridge's
 * compare-only check) says the key changed: the dial itself can take as long
 * as the internet road's timeout to say so. Null for any other answer.
 */
fun keyChangedReason(identity: String?): String? = if (identity == "changed") KEY_CHANGED_REASON else null

/**
 * Once the session screen says the key changed, the dial still running
 * behind it must not paint over that card (P-2): a late Up or another Down
 * is ignored until the person acts (Retry puts the status back to Connecting).
 */
object KeyChangedCard {
    fun shown(current: dev.pocketdesk.android.stream.StreamStatus): Boolean =
        current is dev.pocketdesk.android.stream.StreamStatus.Down && current.reason == KEY_CHANGED_REASON

    /** The status after [incoming] is reported while [current] is on screen. */
    fun accept(
        current: dev.pocketdesk.android.stream.StreamStatus,
        incoming: dev.pocketdesk.android.stream.StreamStatus,
    ): dev.pocketdesk.android.stream.StreamStatus = if (shown(current)) current else incoming
}

/** "pin" as a word, not inside "ping", "mapping" or "stopping". */
private val PIN = Regex("""\bpin\b""")
