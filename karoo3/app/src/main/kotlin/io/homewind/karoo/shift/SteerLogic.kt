package io.homewind.karoo.shift

import kotlin.math.abs

enum class SteerDir { NONE, LEFT, RIGHT }

/**
 * Bar angle → steer key, from the Karoo heading (degrees, from the game rotation vector).
 * Pure logic, no Android; measured on the bike 2026-12-09 (noise ≤0.2°, drift <1° in 7 min,
 * trainer turning ~2° in standing sprints).
 *
 * - Straight = the heading after a short warm-up ([warmupMs]) once the sensor starts.
 * - Press at [pressDeg], release below [releaseDeg] (hysteresis, no flutter).
 * - Recentre: after [settleMs] inside ±[deadbandDeg], "straight" follows the bar slowly
 *   (time constant [recentreTauMs]); catches drift and a trainer that turned on the mat.
 *   Never while a key is held.
 * - A gap of more than [gapMs] between samples restarts the settle time.
 *
 * Right = positive.
 */
class SteerLogic(
    private val pressDeg: Double = PRESS_DEG,
    private val releaseDeg: Double = RELEASE_DEG,
    private val deadbandDeg: Double = DEADBAND_DEG,
    private val settleMs: Long = SETTLE_MS,
    private val recentreTauMs: Double = RECENTRE_TAU_MS,
    private val gapMs: Long = GAP_MS,
    private val warmupMs: Long = WARMUP_MS,
) {
    /** Time of the first sample; during [warmupMs] the fused heading still settles. */
    private var firstMs = -1L

    private var centre: Double? = null
    private var lastHeading = 0.0
    private var lastMs = 0L
    private var quietSince = -1L

    var dir: SteerDir = SteerDir.NONE
        private set

    /** Last angle relative to straight; 0 before the first sample. */
    var angle: Double = 0.0
        private set

    /** Feeds one heading; returns the key state after it. */
    fun update(heading: Double, nowMs: Long): SteerDir {
        if (firstMs < 0) firstMs = nowMs
        if (nowMs - firstMs < warmupMs) {
            // Sensor fusion still settling after start: straight follows the heading, no key.
            centre = null
        }
        val c = centre
        if (c == null) {
            centre = heading
            lastHeading = heading
            lastMs = nowMs
            quietSince = nowMs
            angle = 0.0
            return dir
        }
        val dt = nowMs - lastMs
        lastMs = nowMs
        lastHeading = heading
        var a = wrap(c - heading)

        if (dt > gapMs) quietSince = nowMs
        if (dir == SteerDir.NONE && abs(a) < deadbandDeg) {
            if (quietSince < 0) quietSince = nowMs
            if (nowMs - quietSince >= settleMs && dt in 1..gapMs) {
                val k = (dt / recentreTauMs).coerceAtMost(1.0)
                centre = wrap(c - a * k)
                a -= a * k
            }
        } else {
            quietSince = -1L
        }
        angle = a

        dir = when (dir) {
            SteerDir.NONE -> when {
                a >= pressDeg -> SteerDir.RIGHT
                a <= -pressDeg -> SteerDir.LEFT
                else -> SteerDir.NONE
            }
            SteerDir.RIGHT -> when {
                a <= -pressDeg -> SteerDir.LEFT
                a < releaseDeg -> SteerDir.NONE
                else -> SteerDir.RIGHT
            }
            SteerDir.LEFT -> when {
                a >= pressDeg -> SteerDir.RIGHT
                a > -releaseDeg -> SteerDir.NONE
                else -> SteerDir.LEFT
            }
        }
        return dir
    }

    /** The current bar position becomes straight; a held key is let go. */
    fun setStraight() {
        if (centre != null) centre = lastHeading
        angle = 0.0
        dir = SteerDir.NONE
        quietSince = lastMs
    }

    /** Forget everything; the next heading is straight. */
    fun reset() {
        firstMs = -1L
        centre = null
        angle = 0.0
        dir = SteerDir.NONE
        quietSince = -1L
    }

    companion object {
        const val PRESS_DEG = 10.0
        const val RELEASE_DEG = 7.0
        const val DEADBAND_DEG = 3.0
        const val SETTLE_MS = 3_000L
        const val RECENTRE_TAU_MS = 5_000.0
        const val GAP_MS = 500L
        /** Measured 2026-12-10: right after start the heading jumped >10° and held Left at once. */
        const val WARMUP_MS = 1_500L

        fun wrap(d: Double): Double = ((d % 360) + 540) % 360 - 180
    }
}
