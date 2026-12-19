// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import io.homewind.ridecontrol.core.SteerDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SteerTuningTest {
    @Test
    fun strengthIsZeroAtThePressAngle() {
        assertEquals(0.0, SteerTuning.strength(4.0), 1e-9)
        assertEquals(0.0, SteerTuning.strength(-4.0), 1e-9)
        assertEquals(0.0, SteerTuning.strength(3.5), 1e-9)   // inside the release hysteresis
    }

    @Test
    fun strengthIsLinearToFullAtTwelve() {
        assertEquals(0.5, SteerTuning.strength(8.0), 1e-9)
        assertEquals(1.0, SteerTuning.strength(12.0), 1e-9)
        assertEquals(1.0, SteerTuning.strength(-30.0), 1e-9)
    }

    @Test
    fun strongerAngleNeverGivesLessStrength() {
        var last = 0.0
        var a = 0.0
        while (a <= 20.0) {
            val s = SteerTuning.strength(a)
            assertTrue("$a°: $s < $last", s >= last)
            last = s
            a += 0.25
        }
    }

    @Test
    fun strengthStepReachesExactEnds() {
        assertEquals(0.0, SteerTuning.strengthStep(4.0), 0.0)
        assertEquals(0.0, SteerTuning.strengthStep(4.1), 0.0)
        assertEquals(1.0, SteerTuning.strengthStep(11.9), 0.0)   // 0.9875 rounds to full
        assertEquals(1.0, SteerTuning.strengthStep(25.0), 0.0)
        assertEquals(0.5, SteerTuning.strengthStep(8.0), 0.0)
    }

    @Test
    fun anyRampEndsAtExactlyFull() {
        // Whatever the samples on the way, the last step at >= 12° is exactly 1.0 (held).
        var a = 4.0
        var last = -1.0
        while (a < 12.0) {
            last = SteerTuning.strengthStep(a)
            a += 0.37
        }
        assertTrue(last <= 1.0)
        assertEquals(1.0, SteerTuning.strengthStep(a), 0.0)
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
