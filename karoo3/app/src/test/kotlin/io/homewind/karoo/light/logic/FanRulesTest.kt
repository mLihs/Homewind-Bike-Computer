package io.homewind.karoo.light.logic

import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.HrLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FanRulesTest {
    @Test
    fun rangeLimitsAndGap() {
        assertTrue(HrRange.valid(50, 60))
        assertFalse(HrRange.valid(49, 100))
        assertFalse(HrRange.valid(100, 201))
        assertFalse(HrRange.valid(100, 109))
        // requestMin / requestMax clamp against the other end.
        assertEquals(HrRange(150, 160), HrRange(80, 160).withMin(155))
        assertEquals(HrRange(50, 160), HrRange(80, 160).withMin(10))
        assertEquals(HrRange(80, 90), HrRange(80, 160).withMax(85))
        assertEquals(HrRange(80, 200), HrRange(80, 160).withMax(240))
        assertEquals(HrRange(50, 60), HrRange.clamped(0, 0))
        assertEquals(HrRange(190, 200), HrRange.clamped(300, 300))
    }

    @Test
    fun shiftKeepsTheSpanAndStopsAtTheLimits() {
        assertEquals(HrRange(75, 155), HrRange(80, 160).shifted(-1))
        assertEquals(HrRange(85, 165), HrRange(80, 160).shifted(1))
        assertNull(HrRange(52, 132).shifted(-1))
        assertNull(HrRange(120, 198).shifted(1))
        assertEquals(HrLimit.MIN, HrRange(52, 132).limit)
        assertEquals(HrLimit.MAX, HrRange(120, 198).limit)
        assertEquals(HrLimit.NONE, HrRange(55, 195).limit)
        assertEquals(HrRange(50, 130), HrRange(55, 135).shifted(-1))
    }

    @Test
    fun rangeFromProfileZones() {
        val zones = listOf(0 to 113, 114 to 132, 133 to 151, 152 to 170, 171 to 190)
        assertEquals(HrRange(114, 170), HrRange.fromZones(zones))
        assertEquals(HrRange.DEFAULT, HrRange.fromZones(emptyList()))
        assertEquals(HrRange.DEFAULT, HrRange.fromZones(zones.take(3)))
        assertEquals(HrRange.DEFAULT, HrRange.fromZones(List(5) { 0 to 0 }))
        // Out of range: clamped, gap enforced.
        assertEquals(HrRange(50, 200), HrRange.fromZones(listOf(0 to 20, 30 to 40, 50 to 60, 70 to 230)))
        assertEquals(HrRange(190, 200), HrRange.fromZones(listOf(0 to 200, 210 to 220, 221 to 230, 231 to 240)))
    }

    @Test
    fun ftpComesFromTheProfileInTheFirmwareRange() {
        assertNull(FanModeRules.ftpUsed(null))
        assertNull(FanModeRules.ftpUsed(0))
        assertEquals(100, FanModeRules.ftpUsed(60))
        assertEquals(250, FanModeRules.ftpUsed(250))
        assertEquals(500, FanModeRules.ftpUsed(640))
    }

    @Test
    fun aManualFtpWinsOverTheProfile() {
        assertEquals(250, FanModeRules.ftpChoice(0, 250)) // "From Karoo profile"
        assertNull(FanModeRules.ftpChoice(0, null))
        assertEquals(0, FanModeRules.ftpChoice(0, 0))
        assertEquals(300, FanModeRules.ftpChoice(300, 250))
        assertEquals(300, FanModeRules.ftpChoice(300, null)) // Hybrid works without an FTP in the profile
        assertEquals(500, FanModeRules.ftpUsed(FanModeRules.ftpChoice(900, 250)))
        assertEquals(HybridBlock.NONE, FanModeRules.hybridBlock(HrRange(110, 170), FanModeRules.ftpChoice(280, 0), true, true))
    }

    /** Bug on beta.98: outside a ride nothing streams, and Hybrid said "No heart rate sensor". */
    @Test
    fun hybridAsksForSavedSensorsNotForConnectedOnes() {
        val strap = SavedSensor("HRM-Dual", enabled = true, hr = true)
        val meter = SavedSensor("Assioma", enabled = true, power = true, cadence = true)
        val trainer = SavedSensor("NEO 2T", enabled = true, power = true)
        val wide = HrRange(110, 170)
        fun block(saved: List<SavedSensor>?, ftp: Int? = 250, hrStreams: Boolean = false, powerStreams: Boolean = false) = FanModeRules.hybridBlock(
            wide, ftp, SavedSensors.configured(saved, SensorKind.HR, hrStreams), SavedSensors.configured(saved, SensorKind.POWER, powerStreams),
        )
        // Saved and enabled is enough; nothing streams outside a ride.
        assertEquals(HybridBlock.NONE, block(listOf(strap, meter)))
        assertEquals(HybridBlock.NONE, block(listOf(strap, trainer))) // a trainer is a power source
        // Nothing saved for one of them.
        assertEquals(HybridBlock.NO_HR_SENSOR, block(listOf(meter)))
        assertEquals(HybridBlock.NO_POWER_SOURCE, block(listOf(strap)))
        assertEquals(HybridBlock.NO_HR_SENSOR, block(emptyList()))
        // A sensor that is switched off in the Karoo's list does not count.
        assertEquals(HybridBlock.NO_HR_SENSOR, block(listOf(strap.copy(enabled = false), meter)))
        assertEquals(HybridBlock.NO_POWER_SOURCE, block(listOf(strap, meter.copy(enabled = false))))
        assertEquals(HybridBlock.NONE, block(listOf(strap, meter.copy(enabled = false), trainer)))
        // FTP 0 or none blocks, whatever is saved.
        assertEquals(HybridBlock.NO_FTP, block(listOf(strap, meter), ftp = 0))
        assertEquals(HybridBlock.NO_FTP, block(listOf(strap, meter), ftp = null))
        // A source that delivers right now counts even if the list does not name it.
        assertEquals(HybridBlock.NONE, block(listOf(meter), hrStreams = true))
        assertEquals(HybridBlock.NONE, block(listOf(strap), powerStreams = true))
        // The Karoo's list is not known yet: not checked.
        assertEquals(HybridBlock.NONE, block(null))

        assertEquals(listOf("HRM-Dual"), SavedSensors.names(listOf(strap, meter), SensorKind.HR))
        assertEquals(listOf("Assioma"), SavedSensors.names(listOf(strap, meter, trainer.copy(enabled = false)), SensorKind.POWER))
        assertEquals(listOf("Assioma"), SavedSensors.names(listOf(strap, meter), SensorKind.CADENCE))
        assertNull(SavedSensors.names(null, SensorKind.HR))
    }

    @Test
    fun sensorLinesOfTheKarooPage() {
        val strap = SavedSensor("HRM-Dual", enabled = true, hr = true)
        val saved = listOf(strap, SavedSensor("", enabled = true, power = true))
        assertEquals("HRM-Dual · saved" to false, SavedSensors.row(saved, SensorKind.HR, streaming = false))
        assertEquals("HRM-Dual · connected" to false, SavedSensors.row(saved, SensorKind.HR, streaming = true))
        assertEquals("Sensor · saved" to false, SavedSensors.row(saved, SensorKind.POWER, streaming = false))
        assertEquals("none saved – add it in the Karoo sensor settings" to true, SavedSensors.row(listOf(strap), SensorKind.POWER, streaming = false))
        assertEquals("connected" to false, SavedSensors.row(listOf(strap), SensorKind.POWER, streaming = true))
        assertEquals("Reading the Karoo's sensors…" to false, SavedSensors.row(null, SensorKind.HR, streaming = false))
    }

    @Test
    fun hybridIsSkippedWhileBlocked() {
        val wide = HrRange(110, 170)
        assertEquals(HybridBlock.NONE, FanModeRules.hybridBlock(wide, 250, true, true))
        assertEquals(HybridBlock.NONE, FanModeRules.hybridBlock(wide, 250, null, null))
        assertEquals(HybridBlock.NO_HR_SENSOR, FanModeRules.hybridBlock(wide, 250, false, true))
        assertEquals(HybridBlock.NO_POWER_SOURCE, FanModeRules.hybridBlock(wide, 250, true, false))
        assertEquals(HybridBlock.NO_FTP, FanModeRules.hybridBlock(wide, 0, true, true))
        assertEquals(HybridBlock.HR_SPAN_TOO_SMALL, FanModeRules.hybridBlock(HrRange(140, 165), 250, true, true))

        assertEquals(FanMode.SMART, FanModeRules.nextMode(FanMode.PURE, HybridBlock.NO_FTP))
        assertEquals(FanMode.HYBRID, FanModeRules.nextMode(FanMode.SMART, HybridBlock.NONE))
        assertEquals(FanMode.PURE, FanModeRules.nextMode(FanMode.SMART, HybridBlock.NO_FTP))
        assertEquals(FanMode.PURE, FanModeRules.nextMode(FanMode.HYBRID, HybridBlock.NONE))
    }

    @Test
    fun cooldownLabels() {
        assertEquals(listOf("XS", "S", "M", "L", "XL"), (-2..2).map { FanModeRules.cooldownLabel(it) })
    }

    // ---- FanControl: Pure law and fail-safe ----------------------------------------------------

    private fun pure(range: HrRange = HrRange(100, 160)) = FanSettings(FanMode.PURE, range)

    @Test
    fun pureFollowsTheRangeLinearly() {
        val c = FanControl()
        val s = pure()
        var now = 0L
        fun run(hr: Int, seconds: Int): FanStatus {
            repeat(seconds) {
                c.onHeartRate(hr)
                c.loop(now, s, true)
                now += 1000
            }
            return c.status(s)
        }
        assertFalse(run(90, 10).targetOn) // below the range: off
        val low = run(100, 10)
        assertTrue(low.targetOn)
        assertEquals(1, low.targetPct) // at least 1 % while on
        assertEquals(47, run(130, 10).targetPct) // 30 / 60 × 95
        assertEquals(95, run(160, 10).targetPct)
        assertEquals(95, run(185, 10).targetPct)
        assertFalse(run(90, 10).targetOn)
    }

    @Test
    fun commandsComeAtMostEveryThreeSecondsWithDeadband() {
        val c = FanControl()
        val s = pure()
        val sent = mutableListOf<Pair<Long, FanCommand>>()
        var now = 0L
        fun step(hr: Int) {
            c.onHeartRate(hr)
            c.loop(now, s, true)?.let { sent += now to it }
            now += 1000
        }
        repeat(5) { step(130) }
        repeat(30) { step(131) } // +1 bpm = +1.6 %: inside the deadband
        assertEquals(1, sent.size)
        repeat(10) { step(140) }
        assertEquals(FanCommand(true, 63), sent.last().second) // 40 / 60 × 95
        assertTrue(sent.zipWithNext().all { (a, b) -> b.first - a.first >= 3000 })
    }

    @Test
    fun noCommandsWithoutFans() {
        val c = FanControl()
        var now = 0L
        repeat(20) {
            c.onHeartRate(150)
            assertNull(c.loop(now, pure(), fansPresent = false))
            now += 1000
        }
        // The fans appear: the target goes out on the next loop.
        c.sendSoon()
        assertEquals(FanCommand(true, 79), c.loop(now, pure(), fansPresent = true))
    }

    @Test
    fun hrLossSwitchesOffAndRepeatsOnce() {
        for (mode in FanMode.entries) {
            val c = FanControl()
            val s = FanSettings(mode, HrRange(100, 160))
            var now = 0L
            repeat(20) {
                c.onHeartRate(150)
                c.loop(now, s, true)
                now += 1000
            }
            assertTrue(c.status(s).targetOn)
            c.onHeartRateLost()
            val offs = mutableListOf<Long>()
            val lostAt = now
            repeat(40) {
                c.loop(now, s, true)?.let { cmd ->
                    assertFalse(cmd.on)
                    assertTrue(cmd.force)
                    offs += now - lostAt
                }
                now += 1000
            }
            assertEquals("$mode", 2, offs.size)
            assertTrue("$mode ${offs[0]}", offs[0] <= 5000)
            assertTrue("$mode", offs[1] - offs[0] in 10_000..15_000)
            assertFalse(c.status(s).targetOn)
        }
    }

    @Test
    fun fansNeverSwitchedOnAreLeftAloneWithoutHr() {
        for (mode in FanMode.entries) {
            val c = FanControl()
            val s = FanSettings(mode, HrRange(100, 160))
            for (t in 0 until 60) assertNull("$mode", c.loop(t * 1000L, s, true))
        }
    }

    @Test
    fun movingTheRangeIsSentAtOnce() {
        val c = FanControl()
        var s = pure(HrRange(100, 160))
        var now = 0L
        repeat(10) {
            c.onHeartRate(130)
            c.loop(now, s, true)
            now += 1000
        }
        // The last command went out at t = 9 s; the next tick would be t = 12 s.
        s = pure(HrRange(95, 155))
        c.onHeartRate(130)
        assertEquals(FanCommand(true, 55), c.loop(now, s, true))
    }

    // ---- Stop ramp -----------------------------------------------------------------------------

    @Test
    fun stopRampFallsAtTheCooldownRateThenOff() {
        // Cool-down 0: 20 % of 95 = 19 points per minute.
        val ramp = StopRamp(0, 95, 0)
        assertEquals(95, ramp.pctAt(0))
        assertEquals(76, ramp.pctAt(60_000))
        assertEquals(57, ramp.pctAt(120_000))
        assertNull(ramp.pctAt(222_000)) // at the fan minimum of 25 %: off
        // Slowest cool-down: ends by time after 5 minutes.
        val slow = StopRamp(0, 95, 2)
        assertEquals(48, slow.pctAt(299_000))
        assertNull(slow.pctAt(300_000))
        // Fastest: 28.5 points per minute, about 2.5 minutes from 95 %.
        val fast = StopRamp(0, 95, -2)
        assertTrue(fast.pctAt(145_000) != null)
        assertNull(fast.pctAt(150_000))
        // Already at or under the minimum: off at once.
        assertNull(StopRamp(0, 25, 0).pctAt(0))
        assertNull(StopRamp(0, 10, 0).pctAt(0))
        // Pure has no cool-down of its own.
        assertEquals(0, StopRamp.cooldownFor(FanMode.PURE, 2))
        assertEquals(2, StopRamp.cooldownFor(FanMode.SMART, 2))
    }
}
