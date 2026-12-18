package com.karplayer.player

/** Main-thread lifetime of one prepared media source, including automatic retries. */
internal class SessionGeneration {
    var current = 0L
        private set

    fun invalidate() { current++ }
    fun isCurrent(token: Long) = token == current
}

internal fun needsRecovery(
    state: PlayerState,
    advancing: Boolean,
    receiving: Boolean,
    paused: Boolean,
    gapMs: Long,
    maxBufferMs: Int
): Boolean {
    if (paused || state == PlayerState.CONNECTING || state == PlayerState.RECONNECTING) return false
    // Allow normal extractor overshoot before discarding a live connection.
    if (gapMs > maxBufferMs.coerceAtLeast(150) + 1_000L) return true
    return !advancing && !receiving
}
