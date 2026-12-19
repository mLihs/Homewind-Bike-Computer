// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import io.homewind.ridecontrol.core.SteerDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SteerPulseTest {
    private val p = SteerPulse()

    @Test
    fun startAngleGivesMinimumDuty() {
        assertEquals(100L, p.onMs(4.0))
        assertEquals(100L, p.onMs(-4.0))
    }

    @Test
    fun insideReleaseHysteresisStaysAtMinimum() {
        assertEquals(100L, p.onMs(3.5))
    }

    @Test
    fun fullAngleAndBeyondIsHeld() {
        assertEquals(400L, p.onMs(12.0))
        assertEquals(400L, p.onMs(-30.0))
    }

    @Test
    fun midAngleIsLinear() {
        // 8° = halfway: 0.25 + 0.75 * 0.5 = 0.625 of 400 ms
        assertEquals(250L, p.onMs(8.0))
    }

    @Test
    fun strongerAngleNeverPressesShorter() {
        var last = 0L
        var a = 0.0
        while (a <= 20.0) {
            val on = p.onMs(a)
            assertTrue("$a°: $on < $last", on >= last)
            last = on
            a += 0.25
        }
    }

    /** SteerLogic as SteerRuntime builds it for the pulses (press 4°, release 3°, deadband 4°). */
    private fun logic() = SteerLogic(
        pressDeg = SteerTuning.BAR_PRESS_DEG,
        releaseDeg = SteerTuning.BAR_RELEASE_DEG,
        deadbandDeg = SteerTuning.BAR_RECENTRE_DEG,
    )

    /** Feeds [heading] every 20 ms from [t] for [ms]; returns the time after. Angle = -heading. */
    private fun SteerLogic.feed(heading: Double, t: Long, ms: Long): Long {
        var now = t
        while (now < t + ms) {
            update(heading, now)
            now += 20
        }
        return now
    }

    @Test
    fun pressesAtFourAndReleasesBelowThree() {
        val l = logic()
        var t = l.feed(0.0, 0, 2_000)            // warm-up, straight
        t = l.feed(-3.8, t, 200)
        assertEquals(SteerDir.NONE, l.dir)
        t = l.feed(-4.2, t, 200)
        assertEquals(SteerDir.RIGHT, l.dir)
        t = l.feed(-3.2, t, 200)                 // inside the hysteresis
        assertEquals(SteerDir.RIGHT, l.dir)
        l.feed(-2.8, t, 200)
        assertEquals(SteerDir.NONE, l.dir)
    }

    @Test
    fun offsetBetweenReleaseAndPressIsRecentred() {
        val l = logic()
        var t = l.feed(0.0, 0, 2_000)
        t = l.feed(-3.5, t, 20_000)              // 3.5° offset held still: becomes straight
        assertTrue("angle ${l.angle}", kotlin.math.abs(l.angle) < 1.0)
        t = l.feed(-3.5 - 3.8, t, 200)           // 3.8° more: still straight
        assertEquals(SteerDir.NONE, l.dir)
        l.feed(-3.5 - 4.2, t, 200)               // a full 4° more is needed to press
        assertEquals(SteerDir.RIGHT, l.dir)
    }
}
