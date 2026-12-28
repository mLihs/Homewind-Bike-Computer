package io.homewind.ridecontrol.zwift.controller

/**
 * Brake strength for Zwift, which knows a paddle inward only as on or off (measured 2026-12-28: a
 * light and a full value brake the same). The strength still goes out as the paddle value, and on top
 * of it as time and number of paddles:
 *
 *  - 1..[ONE_FULL] %: the right paddle, pressed for a growing part of each [PERIOD_MS], held at the end
 *  - up to [BOTH_FULL] %: the right paddle held, the left one pulsed the same way
 *  - from [BOTH_FULL] %: both held
 *
 * No press and no pause is shorter than [MIN_MS], also while the strength changes (a
 * release always goes out at once, and the next braking presses at once). One paddle alone is
 * reported to brake less than both; how the steps feel in Zwift is to be tested. No threads or timers:
 * [update] is called every pass.
 */
internal class BrakePulse {
    /** A paddle is inward now. */
    var right = false; private set
    var left = false; private set
    private var startMs = 0L
    private var rightAt = 0L
    private var leftAt = 0L

    /** A new braking begins: a press at once, whatever the strength. */
    fun start(percent: Int, nowMs: Long) {
        startMs = nowMs
        right = true
        left = onMs(percent, ONE_FULL, BOTH_FULL) > 0
        rightAt = nowMs
        leftAt = if (left) nowMs else nowMs - MIN_MS   // the second paddle may join at once
    }

    fun update(percent: Int, nowMs: Long) {
        val phase = (nowMs - startMs) % PERIOD_MS
        val r = phase < onMs(percent, 0, ONE_FULL)
        val l = phase < onMs(percent, ONE_FULL, BOTH_FULL)
        if (r != right && nowMs - rightAt >= MIN_MS) { right = r; rightAt = nowMs }
        if (l != left && nowMs - leftAt >= MIN_MS) { left = l; leftAt = nowMs }
    }

    companion object {
        const val PERIOD_MS = 500L
        const val MIN_MS = 100L
        const val ONE_FULL = 50
        const val BOTH_FULL = 90

        /** Pressed time per period: 0 up to [from] %, then [MIN_MS] up to a pause of [MIN_MS], the whole period from [to] %. */
        fun onMs(percent: Int, from: Int, to: Int): Long {
            if (percent <= from) return 0
            if (percent >= to) return PERIOD_MS
            return MIN_MS + (PERIOD_MS - 2 * MIN_MS) * (percent - from) / (to - from)   // leaves a pause of MIN_MS
        }
    }
}
