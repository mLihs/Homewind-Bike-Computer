// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

/**
 * All values that shape steering, in one place (tuned on the bike with MyWhoosh 5.7.0,
 * 2026-12-19; README "Steering"). Change them here only.
 *
 * Bar (Karoo motion sensor): the angle becomes a strength ([strength]); on OBC the library's
 * ObcTarget presses the key [PULSE_MIN_DUTY] of each [PULSE_PERIOD_MS] at strength 0 ([BAR_PRESS_DEG]),
 * rising linearly to held all the time at strength 1 ([BAR_FULL_DEG]).
 *
 * Field keys ◀ ▶: a tap presses [TAP_COUNT] times for [TAP_HOLD_MS] with [TAP_GAP_MS] between.
 */
object SteerTuning {
    // ---- bar ---------------------------------------------------------------------------------
    /** Steering starts at this angle (degrees from straight). */
    const val BAR_PRESS_DEG = 4.0

    /** Steering stops below this angle (hysteresis against flutter). */
    const val BAR_RELEASE_DEG = 3.0

    /** From this angle the key is held all the time (full steering). */
    const val BAR_FULL_DEG = 12.0

    /** OBC: part of each period the key is pressed at strength 0 (0.25 = 100 of 400 ms). */
    const val PULSE_MIN_DUTY = 0.25

    /** OBC: length of one press/pause period. */
    const val PULSE_PERIOD_MS = 400L

    /**
     * While no key is held and the bar stays inside ±this angle, "straight" follows the bar
     * slowly (sensor drift, trainer turned on the mat). Equal to [BAR_PRESS_DEG], so an offset
     * below the press angle is always taken back.
     */
    const val BAR_RECENTRE_DEG = BAR_PRESS_DEG

    /** The strength is sent again when it moved this much (0..1); a new direction always. */
    const val STRENGTH_STEP = 0.05

    /**
     * Bar angle → steering strength for RideTarget.steer(dir, strength): 0.0 at [BAR_PRESS_DEG]
     * (and inside the release hysteresis below it), rising linearly to 1.0 at [BAR_FULL_DEG].
     */
    fun strength(angleDeg: Double): Double =
        ((kotlin.math.abs(angleDeg) - BAR_PRESS_DEG) / (BAR_FULL_DEG - BAR_PRESS_DEG)).coerceIn(0.0, 1.0)

    // ---- field keys --------------------------------------------------------------------------
    /** Presses per tap on ◀ / ▶. */
    const val TAP_COUNT = 3

    /** Length of each press. */
    const val TAP_HOLD_MS = 500L

    /** Pause between the presses (skipped when a new tap comes). */
    const val TAP_GAP_MS = 200L
}
