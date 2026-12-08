package com.astra.player.player

import kotlin.math.abs

/**
 * Completion-driven (in-flight gated) seek coalescer for smooth real-time video scrubbing.
 *
 * Unlike blind fixed-interval timers that flush the decoder right before a frame finishes,
 * this coalescer dispatches the first target immediately, merges all intermediate drag positions
 * while a frame is decoding, and dispatches the latest position the instant the previous frame
 * settles (or a safety watchdog fires).
 */
class ScrubSeekCoalescer(
    private val minStepMs: Long = 150L,
) {
    @Volatile
    var isScrubbing: Boolean = false
        private set
    @Volatile
    var isSeekInFlight: Boolean = false
        private set
    @Volatile
    var lastDispatchedMs: Long = -1L
        private set
    @Volatile
    var pendingMs: Long = -1L
        private set

    fun begin() {
        isScrubbing = true
        isSeekInFlight = false
        lastDispatchedMs = -1L
        pendingMs = -1L
    }

    /**
     * Records a new drag position. Returns the timestamp to seek immediately if no seek is in
     * flight, or `null` if it was coalesced into [pendingMs] to wait for the current frame.
     */
    fun request(targetMs: Long): Long? {
        if (!isScrubbing) return null
        val clamped = targetMs.coerceAtLeast(0L)
        if (!isSeekInFlight) {
            if (lastDispatchedMs >= 0L && abs(clamped - lastDispatchedMs) < minStepMs) {
                return null
            }
            isSeekInFlight = true
            lastDispatchedMs = clamped
            pendingMs = -1L
            return clamped
        }
        pendingMs = clamped
        return null
    }

    /**
     * Called when the decoder renders / settles the in-flight scrub frame (or watchdog expires).
     * Returns the latest coalesced target if one is waiting, otherwise marks the pipeline idle.
     */
    fun onSeekSettled(): Long? {
        if (!isScrubbing) {
            isSeekInFlight = false
            pendingMs = -1L
            return null
        }
        val next = pendingMs
        if (next >= 0L && (lastDispatchedMs < 0L || abs(next - lastDispatchedMs) >= minStepMs)) {
            pendingMs = -1L
            isSeekInFlight = true
            lastDispatchedMs = next
            return next
        }
        pendingMs = -1L
        isSeekInFlight = false
        return null
    }

    fun end() {
        isScrubbing = false
        isSeekInFlight = false
        lastDispatchedMs = -1L
        pendingMs = -1L
    }
}
