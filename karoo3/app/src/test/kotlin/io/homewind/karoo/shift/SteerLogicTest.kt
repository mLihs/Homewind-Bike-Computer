// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import io.homewind.ridecontrol.core.SteerDir
import io.homewind.ridecontrol.obc.ObcFrames
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SteerLogicTest {
    /** Logic without warm-up, so the tests start at once (warm-up has its own test). */
    private fun SteerLogic() = io.homewind.karoo.shift.SteerLogic(warmupMs = 0, warmupSamples = 0)

    /** Feeds heading = start − angle (right positive) at 50 Hz for [ms]; returns the last key. */
    private fun SteerLogic.hold(angle: Double, fromMs: Long, ms: Long, start: Double = 40.0): SteerDir {
        var t = fromMs
        var d = dir
        while (t < fromMs + ms) { d = update(start - angle, t); t += 20 }
        return d
    }

    @Test fun firstSampleIsStraight() {
        val l = SteerLogic()
        assertEquals(SteerDir.NONE, l.update(123.0, 0))
        assertEquals(0.0, l.angle, 1e-9)
    }

    @Test fun pressAtTenReleaseBelowSeven() {
        val l = SteerLogic()
        l.update(40.0, 0)
        assertEquals(SteerDir.NONE, l.hold(9.0, 20, 200))
        assertEquals(SteerDir.RIGHT, l.hold(10.5, 220, 100))
        assertEquals(SteerDir.RIGHT, l.hold(8.0, 320, 100)) // hysteresis
        assertEquals(SteerDir.NONE, l.hold(6.0, 420, 100))
        assertEquals(SteerDir.LEFT, l.hold(-12.0, 520, 100))
        assertEquals(SteerDir.LEFT, l.hold(-7.5, 620, 100))
        assertEquals(SteerDir.NONE, l.hold(-6.5, 720, 100))
    }

    @Test fun rightToLeftDirectly() {
        val l = SteerLogic()
        l.update(40.0, 0)
        assertEquals(SteerDir.RIGHT, l.hold(15.0, 20, 60))
        assertEquals(SteerDir.LEFT, l.hold(-15.0, 80, 60))
    }

    @Test fun wrapsAcross180() {
        val l = SteerLogic()
        l.update(175.0, 0)
        assertEquals(SteerDir.RIGHT, l.update(160.0, 20))
        assertEquals(15.0, l.angle, 1e-6)
        assertEquals(SteerDir.LEFT, l.update(-170.0, 40)) // 175 → −170 is 15° to the left
        assertEquals(-15.0, l.angle, 1e-6)
    }

    @Test fun recentresSlowlyInsideDeadband() {
        val l = SteerLogic()
        l.update(40.0, 0)
        // Trainer turned 2.5°: stays straight-ish, then follows.
        l.hold(2.5, 20, 2_900)
        assertTrue(l.angle > 2.4)
        l.hold(2.5, 2_920, 20_000)
        assertTrue("angle ${l.angle}", kotlin.math.abs(l.angle) < 0.2)
        assertEquals(SteerDir.NONE, l.dir)
    }

    @Test fun noRecentreOutsideDeadbandOrWhileHeld() {
        val l = SteerLogic()
        l.update(40.0, 0)
        l.hold(5.0, 20, 20_000)
        assertEquals(5.0, l.angle, 1e-6)
        l.hold(12.0, 20_020, 5_000)
        assertEquals(12.0, l.angle, 1e-6)
        assertEquals(SteerDir.RIGHT, l.dir)
    }

    @Test fun gapRestartsSettleTime() {
        val l = SteerLogic()
        l.update(40.0, 0)
        l.hold(2.0, 20, 2_500)
        l.update(38.0, 3_500) // 1 s gap
        l.hold(2.0, 3_520, 2_500)
        assertEquals(2.0, l.angle, 1e-6)
    }

    @Test fun setStraightReleases() {
        val l = SteerLogic()
        l.update(40.0, 0)
        l.hold(20.0, 20, 100)
        l.setStraight()
        assertEquals(SteerDir.NONE, l.dir)
        assertEquals(SteerDir.NONE, l.hold(20.0, 120, 100))
        assertEquals(0.0, l.angle, 1e-6)
    }

    @Test fun steerFrames() {
        assertArrayEquals(byteArrayOf(0x01, 0x18, 0x01), ObcFrames.steer(SteerDir.LEFT, true))
        assertArrayEquals(byteArrayOf(0x01, 0x18, 0x00), ObcFrames.steer(SteerDir.LEFT, false))
        assertArrayEquals(byteArrayOf(0x01, 0x19, 0x01), ObcFrames.steer(SteerDir.RIGHT, true))
        assertArrayEquals(byteArrayOf(0x01, 0x19, 0x00), ObcFrames.steer(SteerDir.RIGHT, false))
    }

    @Test fun buttonFrames() {
        assertArrayEquals(byteArrayOf(0x01, 0x10, 0x01), ObcFrames.button(0x10, true))
        assertArrayEquals(byteArrayOf(0x01, 0x40, 0x00), ObcFrames.button(0x40, false))
    }

    @Test fun warmupIgnoresStartJump() {
        val l = io.homewind.karoo.shift.SteerLogic(warmupMs = 1_500, warmupSamples = 0)
        l.update(40.0, 0)
        assertEquals(SteerDir.NONE, l.update(20.0, 500)) // 20° jump while settling
        assertEquals(SteerDir.NONE, l.hold(0.0, 520, 1_200, start = 20.0))
        assertEquals(0.0, l.angle, 1e-6)
        assertEquals(SteerDir.RIGHT, l.hold(12.0, 1_720, 100, start = 20.0))
    }

    @Test fun stuckOffsetRecentres() {
        val l = SteerLogic()
        l.update(40.0, 0)
        assertEquals(SteerDir.LEFT, l.hold(-12.0, 20, 7_000)) // held, not moving
        assertEquals(SteerDir.NONE, l.hold(-12.0, 7_020, 2_000)) // after 8 s: new straight
        assertEquals(0.0, l.angle, 1e-6)
    }

    @Test fun movingHoldStaysPressed() {
        val l = SteerLogic()
        l.update(40.0, 0)
        var t = 20L
        repeat(10) { i -> assertEquals(SteerDir.LEFT, l.hold(if (i % 2 == 0) -12.0 else -14.0, t, 1_000)); t += 1_000 }
    }

    @Test fun warmupNeedsSamples() {
        val l = io.homewind.karoo.shift.SteerLogic(warmupMs = 0, warmupSamples = 5)
        l.update(40.0, 0)
        l.update(20.0, 2_000) // late, batched sample: still warm-up
        assertEquals(0.0, l.angle, 1e-6)
    }
}
