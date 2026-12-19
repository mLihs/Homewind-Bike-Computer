// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Bar angle → how long the steer key is pressed per [periodMs] (pure logic, no Android).
 *
 * OBC has only on/off steer keys, so a stronger bar angle is shown as a longer press per period:
 * from [startDeg] (the press threshold of [SteerLogic]) the key is pressed [minDuty] of the time,
 * rising linearly to held all the time at [fullDeg]. Below [startDeg] (inside the release
 * hysteresis) it stays at [minDuty].
 */
class SteerPulse(
    val startDeg: Double = START_DEG,
    val fullDeg: Double = FULL_DEG,
    val minDuty: Double = MIN_DUTY,
    val periodMs: Long = PERIOD_MS,
) {
    init {
        require(fullDeg > startDeg && minDuty in 0.0..1.0 && periodMs > 0)
    }

    /** Pressed time within one period for [angleDeg] (sign ignored); [periodMs] = held. */
    fun onMs(angleDeg: Double): Long {
        val a = abs(angleDeg)
        if (a >= fullDeg) return periodMs
        val f = ((a - startDeg) / (fullDeg - startDeg)).coerceIn(0.0, 1.0)
        val duty = minDuty + (1.0 - minDuty) * f
        return (duty * periodMs).roundToLong().coerceIn(1L, periodMs)
    }

    companion object {
        const val START_DEG = SteerTuning.BAR_PRESS_DEG
        const val RELEASE_DEG = SteerTuning.BAR_RELEASE_DEG
        const val FULL_DEG = SteerTuning.BAR_FULL_DEG
        const val MIN_DUTY = SteerTuning.PULSE_MIN_DUTY
        const val PERIOD_MS = SteerTuning.PULSE_PERIOD_MS
    }
}
