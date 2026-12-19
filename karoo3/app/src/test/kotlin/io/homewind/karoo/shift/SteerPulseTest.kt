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

    @Test
    fun logicThresholdsMatchThePulse() {
        val logic = SteerLogic(pressDeg = SteerPulse.START_DEG, releaseDeg = SteerPulse.RELEASE_DEG)
        assertEquals(SteerDir.NONE, logic.dir)
    }
}
