// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

/**
 * All values that shape steering, in one place (tuned on the bike with MyWhoosh 5.7.0,
 * 2026-12-19; README "Steering"). Change them here only.
 *
 * Bar (Karoo motion sensor): OBC steer keys are on/off, so a stronger angle presses the key
 * longer per [PULSE_PERIOD_MS] (pulse width): [PULSE_MIN_DUTY] at [BAR_PRESS_DEG], rising
 * linearly to held all the time at [BAR_FULL_DEG].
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

    /** Part of each period the key is pressed at [BAR_PRESS_DEG] (0.25 = 100 of 400 ms). */
    const val PULSE_MIN_DUTY = 0.25

    /** Length of one press/pause period. */
    const val PULSE_PERIOD_MS = 400L

    /**
     * While no key is held and the bar stays inside ±this angle, "straight" follows the bar
     * slowly (sensor drift, trainer turned on the mat). Equal to [BAR_PRESS_DEG], so an offset
     * below the press angle is always taken back.
     */
    const val BAR_RECENTRE_DEG = BAR_PRESS_DEG

    // ---- field keys --------------------------------------------------------------------------
    /** Presses per tap on ◀ / ▶. */
    const val TAP_COUNT = 3

    /** Length of each press. */
    const val TAP_HOLD_MS = 500L

    /** Pause between the presses (skipped when a new tap comes). */
    const val TAP_GAP_MS = 200L
}
