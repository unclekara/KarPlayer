package com.karplayer.player

import android.util.Log
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Estimate playback lag from a relay timestamp and the buffered media duration.
 * Proportional correction tapers near the target and is capped by the user.
 * A narrower exit threshold prevents chatter around the deadband.
 * [checkStaleness] restores normal speed when marks stop arriving.
 */
class PlayerSyncController(
    private val player: ExoPlayer,
    config: SeiSyncConfig
) {

    data class SeiSyncConfig(
        val targetLagMs: Long,
        val deadbandMs: Long,
        val maxSpeedAdjustPct: Int,
        val clockOffsetMs: Long = 0L
    )

    enum class State { NO_SEI, LOCKED, CATCHING_UP, SLOWING_DOWN }

    @Volatile var config: SeiSyncConfig = config
        private set

    private val _state = MutableStateFlow(State.NO_SEI)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _measuredLagMs = MutableStateFlow<Long?>(null)
    val measuredLagMs: StateFlow<Long?> = _measuredLagMs.asStateFlow()

    @Volatile private var lastSeiAtMonoNs: Long = 0L
    private var seiDebugCount: Long = 0L
    private var lastDebugLogAtMonoNs: Long = 0L
    private var lastDebugState: State? = null

    /**
     * Called by the data-source layer for every SEI timestamp parsed out of
     * the stream. [seiMicros] is UTC microseconds from the relay's wall
     * clock.
     */
    fun onSeiTimestamp(seiMicros: Long, receivedNs: Long = System.nanoTime()) {
        // Both positions and wall time are sampled on the application thread.
        // Ignore markers stuck in its queue or older than the last sample.
        if (System.nanoTime() - receivedNs > MAX_QUEUE_NS ||
            (lastSeiAtMonoNs != 0L && receivedNs <= lastSeiAtMonoNs)) return
        val nowMicros = System.currentTimeMillis() * 1000L
        val rawLagMs = (nowMicros - seiMicros) / 1000L
        val edgeLagMs = rawLagMs - config.clockOffsetMs
        val playerGapMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)
        val lagMs = edgeLagMs + playerGapMs
        _measuredLagMs.value = lagMs
        val intervalMs = (receivedNs - lastSeiAtMonoNs) / 1_000_000L
        val fresh = lastSeiAtMonoNs != 0L && intervalMs in 0..STALE_MS
        lastSeiAtMonoNs = receivedNs
        val previous = if (fresh) _state.value else State.NO_SEI
        val decision = decideSpeed(lagMs, config, previous, if (fresh) intervalMs else 0L)
        applySpeed(decision.speed)
        _state.value = decision.state
        logSeiDebugIfNeeded(seiMicros, nowMicros, rawLagMs, edgeLagMs, playerGapMs, lagMs, decision)
    }

    /** Detects SEI silence — if more than [STALE_MS] passed without a fresh
     *  mark we drop to NO_SEI and restore neutral speed. Cheap to call from
     *  a 1-second timer. */
    fun checkStaleness() {
        if (lastSeiAtMonoNs == 0L) return
        if ((System.nanoTime() - lastSeiAtMonoNs) > STALE_NS) {
            if (_state.value != State.NO_SEI) {
                applySpeed(1.0f)
                _measuredLagMs.value = null
                _state.value = State.NO_SEI
            }
        }
    }

    /** Drop accumulated state. Called from PlayerManager on disconnect. */
    fun reset() {
        lastSeiAtMonoNs = 0L
        seiDebugCount = 0L
        lastDebugLogAtMonoNs = 0L
        lastDebugState = null
        _measuredLagMs.value = null
        if (_state.value != State.NO_SEI) {
            _state.value = State.NO_SEI
        }
        applySpeed(1.0f)
    }

    fun updateConfig(newConfig: SeiSyncConfig) {
        config = newConfig
    }

    fun updateClockOffset(clockOffsetMs: Long) {
        config = config.copy(clockOffsetMs = clockOffsetMs)
    }

    private fun applySpeed(speed: Float) {
        val current = player.playbackParameters.speed
        if (abs(current - speed) > 0.001f) {
            player.playbackParameters = PlaybackParameters(speed)
        }
    }

    private fun logSeiDebugIfNeeded(
        seiMicros: Long,
        nowMicros: Long,
        rawLagMs: Long,
        edgeLagMs: Long,
        playerGapMs: Long,
        lagMs: Long,
        decision: SpeedDecision
    ) {
        seiDebugCount += 1
        val monoNs = System.nanoTime()
        val stateChanged = lastDebugState != decision.state
        val elapsedSinceLogMs = (monoNs - lastDebugLogAtMonoNs) / 1_000_000L
        val shouldLog = seiDebugCount <= INITIAL_DEBUG_LOGS ||
                stateChanged ||
                elapsedSinceLogMs >= DEBUG_LOG_INTERVAL_MS
        if (!shouldLog) return

        lastDebugLogAtMonoNs = monoNs
        lastDebugState = decision.state

        val targetMs = config.targetLagMs
        val deltaMs = lagMs - targetMs
        val clockOffsetMs = config.clockOffsetMs
        val relayMs = seiMicros / 1000L
        val phoneMs = nowMicros / 1000L
        Log.i(
            TAG,
            "seiSync: count=$seiDebugCount state=${decision.state} " +
                    "lag=${lagMs}ms edgeLag=${edgeLagMs}ms rawLag=${rawLagMs}ms " +
                    "clockOffset=${clockOffsetMs}ms " +
                    "target=${targetMs}ms delta=${deltaMs}ms " +
                    "phoneMs=$phoneMs relayMs=$relayMs speed=${"%.3f".format(decision.speed)} " +
                    "pos=${player.currentPosition}ms buffered=${player.bufferedPosition}ms " +
                    "gap=${playerGapMs}ms playState=${player.playbackState} playing=${player.isPlaying}"
        )
    }

    companion object {
        private const val TAG = "KarPlayer"

        /** How long to wait for a fresh SEI before declaring the stream
         *  un-timecoded (relay sends one per I-frame; GOP of ≥ 4 s would be
         *  unusual). */
        const val STALE_MS: Long = 5_000L
        private const val MAX_QUEUE_NS = 1_000_000_000L
        private const val STALE_NS: Long = STALE_MS * 1_000_000L
        private const val INITIAL_DEBUG_LOGS: Int = 10
        private const val DEBUG_LOG_INTERVAL_MS: Long = 1_000L

        data class SpeedDecision(val speed: Float, val state: State)

        internal fun decideSpeed(
            lagMs: Long,
            cfg: SeiSyncConfig,
            previous: State = State.NO_SEI,
            intervalMs: Long = 0L
        ): SpeedDecision {
            val delta = lagMs - cfg.targetLagMs
            val continuing = (delta > 0 && previous == State.CATCHING_UP) ||
                (delta < 0 && previous == State.SLOWING_DOWN)
            val threshold = if (continuing) cfg.deadbandMs * 3 / 4 else cfg.deadbandMs
            val cap = cfg.maxSpeedAdjustPct.coerceIn(0, 50) / 100f
            // Correct at most half the error per observed GOP. The 4 s
            // minimum also limits the first step before a GOP is known.
            val horizonMs = maxOf(4_000L, 2 * intervalMs)
            val speed = if (abs(delta) <= threshold) 1f else
                1f + (delta.toFloat() / horizonMs).coerceIn(-cap, cap)
            val state = when {
                speed > 1.0f -> State.CATCHING_UP
                speed < 1.0f -> State.SLOWING_DOWN
                else -> State.LOCKED
            }
            return SpeedDecision(speed, state)
        }
    }
}
