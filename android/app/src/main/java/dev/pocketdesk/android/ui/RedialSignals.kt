package dev.pocketdesk.android.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide triggers that tell live sessions and control loops to redial
 * immediately instead of waiting out a reconnect backoff timer.
 */
object RedialSignals {
    enum class Reason {
        /** Default network changed, came back after loss, or switched transports. */
        NETWORK,

        /** The phone was unlocked (`Intent.ACTION_USER_PRESENT`). */
        UNLOCK,

        /** The computer announced itself again (mDNS resume) or its control link came back. */
        RESUME,
    }

    data class Event(
        val seq: Long,
        val reason: Reason,
        val address: String? = null,
    )

    private val nextSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val mutable = MutableStateFlow(Event(0L, Reason.NETWORK))
    val events: StateFlow<Event> = mutable.asStateFlow()

    fun currentSeq(): Long = mutable.value.seq

    fun notifyNetworkChanged() {
        mutable.value = Event(nextSeq.incrementAndGet(), Reason.NETWORK)
    }

    fun notifyScreenUnlocked() {
        mutable.value = Event(nextSeq.incrementAndGet(), Reason.UNLOCK)
    }

    fun notifyComputerResumed(address: String? = null) {
        mutable.value = Event(nextSeq.incrementAndGet(), Reason.RESUME, address)
        // The link is back: the walk-away card need not wait for the next 60 s retry.
        dev.pocketdesk.android.ask.WalkAway.linkBack(address)
    }
}

/**
 * Pure redial rules for live sessions, kept apart from Compose/Android so unit
 * tests exercise every trigger and state transition directly.
 */
object RedialPolicy {
    /** Cooldown before tearing down an already-healthy live stream on network switch. */
    const val NETWORK_LIVE_COOLDOWN_MS = 3_000L

    /** Cooldown before cancelling an in-flight dial on a network switch. */
    const val NETWORK_CONNECTING_COOLDOWN_MS = 1_000L

    /**
     * A redial just started for this host absorbs any other trigger this soon
     * (a network change and the control link coming back land ~70 ms apart),
     * so only one dial runs.
     */
    const val REDIAL_ABSORB_MS = 1_000L

    /**
     * Whether a screen-streaming session at [targetAddress] should redial right
     * now when [reason] fires (optionally scoped to [eventAddress]).
     */
    fun shouldRedialStream(
        reason: RedialSignals.Reason,
        targetAddress: String,
        eventAddress: String?,
        isUp: Boolean,
        isConnecting: Boolean,
        isQuiet: Boolean,
        retryable: Boolean,
        nowMs: Long,
        lastRedialMs: Long,
    ): Boolean {
        if (eventAddress != null && eventAddress != targetAddress) return false
        val elapsed = nowMs - lastRedialMs
        return when (reason) {
            RedialSignals.Reason.NETWORK -> when {
                isUp && !isQuiet -> elapsed >= NETWORK_LIVE_COOLDOWN_MS
                isConnecting -> elapsed >= NETWORK_CONNECTING_COOLDOWN_MS
                isUp -> true
                else -> retryable && elapsed >= REDIAL_ABSORB_MS
            }
            RedialSignals.Reason.UNLOCK, RedialSignals.Reason.RESUME -> when {
                isUp && isQuiet -> elapsed >= REDIAL_ABSORB_MS
                isUp || isConnecting -> false
                else -> retryable && elapsed >= REDIAL_ABSORB_MS
            }
        }
    }

    /**
     * Whether a remote or sound session should stop and redial immediately (or
     * wake out of its backoff timer) on [reason].
     */
    fun shouldRedialSession(
        reason: RedialSignals.Reason,
        targetAddress: String,
        eventAddress: String?,
        isReadyOrWaiting: Boolean,
        isConnecting: Boolean,
        retryable: Boolean,
        nowMs: Long,
        lastRedialMs: Long,
    ): Boolean {
        if (eventAddress != null && eventAddress != targetAddress) return false
        val elapsed = nowMs - lastRedialMs
        return when (reason) {
            RedialSignals.Reason.NETWORK -> when {
                isReadyOrWaiting -> elapsed >= NETWORK_LIVE_COOLDOWN_MS
                isConnecting -> elapsed >= NETWORK_CONNECTING_COOLDOWN_MS
                else -> retryable && elapsed >= REDIAL_ABSORB_MS
            }
            RedialSignals.Reason.UNLOCK, RedialSignals.Reason.RESUME ->
                !isReadyOrWaiting && !isConnecting && retryable && elapsed >= REDIAL_ABSORB_MS
        }
    }
}
