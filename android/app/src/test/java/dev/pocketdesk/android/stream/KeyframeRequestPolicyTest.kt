package dev.pocketdesk.android.stream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyframeRequestPolicyTest {
    @Test
    fun startsAwaitingAndThrottlesSkippedDeltaAsks() {
        val policy = KeyframeRequestPolicy(minIntervalMs = 250)
        assertTrue(policy.awaitingKeyframe)

        // First skipped P-frame at t=0 asks immediately.
        assertTrue(policy.onSkippedNonKeyframe(nowMs = 0))
        // Bursts inside the cooldown do not re-ask.
        assertFalse(policy.onSkippedNonKeyframe(nowMs = 50))
        assertFalse(policy.onSkippedNonKeyframe(nowMs = 249))
        // Once the cooldown has elapsed, it asks again.
        assertTrue(policy.onSkippedNonKeyframe(nowMs = 250))

        // A keyframe arrives and clears awaitingKeyframe.
        policy.onKeyframe()
        assertFalse(policy.awaitingKeyframe)
        assertFalse(policy.onSkippedNonKeyframe(nowMs = 1_000))
    }

    @Test
    fun lostReferenceReArmsAwaitingAndRespectsCooldown() {
        val policy = KeyframeRequestPolicy(minIntervalMs = 250)
        policy.onKeyframe()
        assertFalse(policy.awaitingKeyframe)

        assertTrue(policy.onLostReference(nowMs = 100))
        assertTrue(policy.awaitingKeyframe)

        // Second loss immediately after is throttled, but keeps awaitingKeyframe set.
        assertFalse(policy.onLostReference(nowMs = 200))
        assertTrue(policy.awaitingKeyframe)

        // Next skipped delta after cooldown asks again.
        assertTrue(policy.onSkippedNonKeyframe(nowMs = 350))

        policy.onKeyframe()
        assertFalse(policy.awaitingKeyframe)
    }
}
