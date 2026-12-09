package io.homewind.karoo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoRideTest {
    @Test fun startsAtTempoWithoutWarmUp() {
        assertTrue(DemoRide.powerAt(1) in 195..215)
        assertTrue(DemoRide().tick().heartRate!! >= 135)
    }

    @Test fun profileHasIntervalsAndSprint() {
        assertTrue(DemoRide.powerAt(160) > 300) // interval on
        assertTrue(DemoRide.powerAt(200) < 200) // interval off
        assertTrue(DemoRide.powerAt(425) > 600) // sprint
        assertEquals(DemoRide.powerAt(10).toDouble(), DemoRide.powerAt(10 + DemoRide.LOOP_S).toDouble(), 12.0) // loop repeats (wobble aside)
    }

    @Test fun valuesStayInRange() {
        val ride = DemoRide()
        repeat(3 * DemoRide.LOOP_S) {
            val s = ride.tick()
            assertTrue(s.shownPct in 0..100)
            assertTrue(s.heartRate!! in 100..185)
            assertTrue(s.bike!!.cadenceRpm in 70..115)
            assertTrue(s.speedKmh10!! in 250..520)
        }
    }

    @Test fun hybridReactsToPowerBeforeHeartRate() {
        val hybrid = DemoRide(mode = FanMode.HYBRID)
        val pure = DemoRide(mode = FanMode.PURE)
        repeat(156) { hybrid.tick(); pure.tick() } // a few seconds into the first interval, HR still rising
        assertTrue(hybrid.state().shownPct > pure.state().shownPct)
    }

    @Test fun smartEasesOffSlowly() {
        val smart = DemoRide(mode = FanMode.SMART)
        val pure = DemoRide(mode = FanMode.PURE)
        repeat(470) { smart.tick(); pure.tick() } // recovery after the sprint
        assertTrue(smart.state().shownPct >= pure.state().shownPct)
    }

    @Test fun keysAndModeWork() {
        val ride = DemoRide(hrMin = 55, hrMax = 95)
        ride.step(HrStep.Direction.PLUS)
        assertEquals(50, ride.hrMin)
        ride.step(HrStep.Direction.PLUS) // at the lower limit: nothing
        assertEquals(50, ride.hrMin)
        ride.step(HrStep.Direction.MINUS)
        assertEquals(95, ride.hrMax)
        ride.cycleMode()
        assertEquals(FanMode.PURE, ride.mode)
    }

    @Test fun prefillFillsTenMinutesOfGraph() {
        val samples = mutableListOf<Sample>()
        DemoRide().prefill { samples += it }
        assertEquals(300, samples.size)
        assertTrue(samples.all { it.fanPct != null && it.hr != null })
    }
}
