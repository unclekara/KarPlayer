package com.karplayer.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionGenerationTest {
    @Test
    fun callbacksFromEarlierConnectionsAreIgnored() {
        val sessions = SessionGeneration()
        val first = sessions.current
        sessions.invalidate()
        val second = sessions.current
        sessions.invalidate()
        assertFalse(sessions.isCurrent(first))
        assertFalse(sessions.isCurrent(second))
        assertTrue(sessions.isCurrent(sessions.current))
    }

    @Test
    fun resumePreservesHealthyStreamsAndPendingConnections() {
        assertFalse(needsRecovery(PlayerState.PLAYING, true, false, false, 300, 600))
        assertFalse(needsRecovery(PlayerState.BUFFERING, false, true, false, 0, 600))
        assertFalse(needsRecovery(PlayerState.CONNECTING, false, false, false, 0, 600))
        assertFalse(needsRecovery(PlayerState.RECONNECTING, false, false, false, 0, 600))
        assertFalse(needsRecovery(PlayerState.PLAYING, false, false, true, 0, 600))
        assertTrue(needsRecovery(PlayerState.PLAYING, false, false, false, 300, 600))
        assertTrue(needsRecovery(PlayerState.PLAYING, true, true, false, 1800, 600))
    }
}
