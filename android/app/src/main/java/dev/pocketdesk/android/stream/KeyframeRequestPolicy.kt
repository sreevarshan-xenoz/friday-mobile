package dev.pocketdesk.android.stream

/**
 * Decides when the video decoder should ask the server for a fresh IDR
 * keyframe, and throttles repeated asks so a burst of P-frames after a
 * dropped frame or resume does not flood the control channel.
 *
 * Kept apart from Android / MediaCodec so it is unit-tested on the JVM.
 */
class KeyframeRequestPolicy(
    private val minIntervalMs: Long = DEFAULT_INTERVAL_MS,
) {
    /**
     * True until a keyframe arrives at stream start, and again whenever the
     * decoder loses its reference or the session resumes.
     */
    var awaitingKeyframe: Boolean = true
        private set

    private var lastAskMs: Long? = null

    /**
     * The decoder lost its reference (input buffer timeout, re-seed failure)
     * or the session resumed: mark awaiting and return whether to ask now.
     */
    fun onLostReference(nowMs: Long): Boolean {
        awaitingKeyframe = true
        return tryAsk(nowMs)
    }

    /**
     * A non-keyframe was skipped while awaiting a keyframe: ask again only if
     * the cooldown has elapsed.
     */
    fun onSkippedNonKeyframe(nowMs: Long): Boolean {
        if (!awaitingKeyframe) return false
        return tryAsk(nowMs)
    }

    /** A keyframe arrived: the reference chain is whole again. */
    fun onKeyframe() {
        awaitingKeyframe = false
    }

    private fun tryAsk(nowMs: Long): Boolean {
        val prev = lastAskMs
        if (prev != null && nowMs - prev < minIntervalMs) {
            return false
        }
        lastAskMs = nowMs
        return true
    }

    companion object {
        /** Matches `IDR_REQUEST_INTERVAL` in core `client.rs` (250 ms). */
        const val DEFAULT_INTERVAL_MS = 250L
    }
}
