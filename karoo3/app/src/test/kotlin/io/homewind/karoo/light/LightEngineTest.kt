package io.homewind.karoo.light

import io.homewind.karoo.core.DemoRide
import io.homewind.karoo.core.FanDot
import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.HrLimit
import io.homewind.karoo.core.HrStep
import io.homewind.karoo.core.Link
import io.homewind.karoo.light.fan.FanDriver
import io.homewind.karoo.light.fan.FanTestResult
import io.homewind.karoo.light.logic.HrRange
import io.homewind.karoo.light.logic.HybridBlock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class LightEngineTest {
    private class FakeDriver : FanDriver {
        data class Call(val on: Boolean, val pct: Int, val force: Boolean)

        val calls = CopyOnWriteArrayList<Call>()
        override val dots = MutableStateFlow(listOf(FanDot.OFF, FanDot.OFF, FanDot.EMPTY, FanDot.EMPTY))
        @Volatile var ack = true
        @Volatile var retries = 0
        @Volatile var stopped = false

        /** How long a fan takes to answer. */
        @Volatile var delayMs = 0L

        override suspend fun apply(targetPct: Int, on: Boolean, force: Boolean): Boolean {
            calls += Call(on, if (on) targetPct else 0, force)
            if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
            if (ack) dots.value = dots.value.map { if (it == FanDot.EMPTY) it else if (on) FanDot.ON else FanDot.OFF }
            return ack
        }

        override suspend fun test(slot: Int) = FanTestResult(true, "ok")
        override fun retryNow() { retries++ }
        override fun stop() { stopped = true }

        val last: Call? get() = calls.lastOrNull()
    }

    /** Streams deliver all the time (every reading is stamped "now") unless one is made [quiet]. */
    private class Sensors(private val clock: () -> Long) : LightSensors {
        @Volatile var hr = SensorReading()
        @Volatile var pw = SensorReading(StreamStatus.NOT_AVAILABLE)
        @Volatile var cad = SensorReading(StreamStatus.NOT_AVAILABLE)

        /** Streams that stopped delivering: their last reading keeps its old time. */
        val quiet = HashMap<String, Long>()
        private fun stamp(name: String, r: SensorReading) = r.copy(atMs = quiet[name] ?: clock())
        override fun heartRate() = stamp("hr", hr)
        override fun power() = stamp("pw", pw)
        override fun cadence() = stamp("cad", cad)
        // What is saved on the Karoo (null = not known).
        @Volatile var hrSaved: Boolean? = true
        @Volatile var powerSaved: Boolean? = false
        override fun hrConfigured() = hrSaved
        override fun powerConfigured() = powerSaved
        fun hr(bpm: Int?) { hr = if (bpm == null) SensorReading(StreamStatus.SEARCHING) else SensorReading(StreamStatus.STREAMING, bpm) }
        fun power(w: Int) { pw = SensorReading(StreamStatus.STREAMING, w) }
    }

    private class Store(@Volatile var value: LightSettings) : LightSettingsStore {
        override fun settings() = value
        override fun setRange(range: HrRange) { value = value.copy(range = range) }
        override fun setMode(mode: FanMode) { value = value.copy(mode = mode) }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var now = 1_000_000L
    private var wifi = true
    private var riding = true
    private var fansOn = true
    private val sensors = Sensors { now }
    private val store = Store(LightSettings(FanMode.PURE, HrRange(100, 160), 0, 250))
    private val driver = FakeDriver()
    private var lost = 0
    private var rampDone = 0
    private val engine = LightEngine(sensors, store, { wifi }, scope, { now }, object : LightEngine.Listener {
        override fun onAllFansLost() { lost++ }
        override fun onRampDone() { rampDone++ }
    }, { riding }, { fansOn }).also { it.setDriver(driver, setOf(0, 1)) }

    /** The ride ends: the cool-down starts with the next tick. */
    private fun endRide() {
        riding = false
        tick()
        assertTrue(engine.beginStop())
    }

    @After
    fun tearDown() = scope.cancel()

    /** One second: tick, then let the sender coroutine deliver. */
    private fun tick(n: Int = 1) = repeat(n) {
        engine.tick()
        now += 1000
        settle()
    }

    private fun settle() = runBlocking {
        // The sender runs on another thread; give it a moment to drain.
        var quiet = 0
        var size = driver.calls.size
        while (quiet < 3) {
            kotlinx.coroutines.delay(2)
            if (driver.calls.size == size) quiet++ else { quiet = 0; size = driver.calls.size }
        }
    }

    @Test
    fun followsHeartRateAndFillsTheState() {
        sensors.hr(130)
        tick(5)
        val s = engine.state()
        assertEquals(Link.CONNECTED, engine.link())
        assertEquals(FanMode.PURE, s.mode)
        assertEquals(FanMode.PURE, s.effective)
        assertEquals(100, s.hrMin)
        assertEquals(160, s.hrMax)
        assertEquals(HrLimit.NONE, s.limit)
        assertEquals(130, s.heartRate)
        assertTrue(s.targetOn)
        assertEquals(47, s.targetPct)
        assertEquals(47, s.shownPct)
        assertEquals(250, s.ftpW)
        assertEquals(0, s.cooldown)
        assertTrue(s.fansKnown)
        assertEquals(listOf(FanDot.ON, FanDot.ON, FanDot.EMPTY, FanDot.EMPTY), s.fans)
        assertEquals(FakeDriver.Call(true, 47, false), driver.last)
        assertTrue(engine.fansMaybeOn)
    }

    @Test
    fun linkStatesWifiFansHr() {
        tick()
        assertEquals(Link.NO_HR, engine.link()) // HR stream not streaming
        assertTrue(driver.calls.isEmpty()) // fans nobody switched on are left alone
        sensors.hr(150)
        tick(4)
        assertEquals(Link.CONNECTED, engine.link())
        wifi = false
        tick()
        assertEquals(Link.WIFI_OFF, engine.link())
        wifi = true
        engine.setDriver(null, emptySet())
        tick()
        assertEquals(Link.NO_FANS, engine.link())
        assertFalse(engine.fansPresent)
    }

    @Test
    fun noCommandsWhileWifiIsDownThenTheLastOneIsSent() {
        sensors.hr(120)
        tick(4)
        val before = driver.calls.size
        wifi = false
        sensors.hr(150)
        tick(12)
        assertEquals(before, driver.calls.size)
        assertTrue(engine.hasUnsent)
        wifi = true
        tick()
        assertEquals(before + 1, driver.calls.size)
        assertEquals(1, driver.retries) // unreachable fans are tried at once
        assertTrue(driver.last!!.on)
        assertEquals(engine.state().targetPct, driver.last!!.pct)
        assertFalse(engine.hasUnsent)
    }

    @Test
    fun hrLossSwitchesOffAndAnOffOwedOverAWifiGapIsDelivered() {
        sensors.hr(150)
        tick(5)
        assertTrue(engine.fansMaybeOn)
        wifi = false
        sensors.hr(null)
        tick(8)
        assertFalse(engine.state().targetOn)
        assertTrue(engine.hasUnsent) // the OFF waits for Wi-Fi
        assertTrue(engine.fansMaybeOn)
        wifi = true
        tick()
        assertEquals(FakeDriver.Call(false, 0, true), driver.last)
        assertFalse(engine.fansMaybeOn) // acknowledged: nothing owed any more
        tick()
        assertEquals(Link.NO_HR, engine.link())
    }

    @Test
    fun offCountsOnlyWhenEveryFanAcknowledged() {
        sensors.hr(150)
        tick(5)
        driver.ack = false
        sensors.hr(null)
        tick(8)
        assertFalse(driver.last!!.on)
        assertTrue(engine.fansMaybeOn)
    }

    @Test
    fun plusMinusAndModeChangeTheStoredSettings() {
        sensors.hr(130)
        tick(4)
        engine.step(HrStep.Direction.PLUS) // more wind: range down
        assertEquals(HrRange(95, 155), store.value.range)
        tick() // sent at once, not at the next 3 s tick
        assertEquals(55, driver.last!!.pct)
        engine.step(HrStep.Direction.MINUS)
        engine.step(HrStep.Direction.MINUS)
        assertEquals(HrRange(105, 165), store.value.range)

        // No power source saved on the Karoo: Hybrid is skipped.
        assertEquals(HybridBlock.NO_POWER_SOURCE, engine.hybridBlock())
        engine.cycleMode()
        assertEquals(FanMode.SMART, store.value.mode)
        engine.cycleMode()
        assertEquals(FanMode.PURE, store.value.mode)
        // A power meter is saved but does not deliver (asleep, or no ride yet): Hybrid can be chosen and runs as Smart.
        sensors.powerSaved = true
        assertEquals(HybridBlock.NONE, engine.hybridBlock())
        engine.cycleMode()
        engine.cycleMode()
        assertEquals(FanMode.HYBRID, store.value.mode)
        tick(3)
        assertEquals(FanMode.SMART, engine.state().effective)
        // It delivers: Hybrid runs.
        sensors.power(200)
        tick(3)
        assertEquals(FanMode.HYBRID, engine.state().effective)
        // The heart rate strap is saved but silent: still selectable (the fans are off without heart rate, as before).
        sensors.hrSaved = true
        assertEquals(HybridBlock.NONE, engine.hybridBlock())
        sensors.hrSaved = false
        assertEquals(HybridBlock.NO_HR_SENSOR, engine.hybridBlock())
        sensors.hrSaved = true
        // FTP gone from the profile: Hybrid runs as Smart and is blocked.
        store.value = store.value.copy(ftpW = 0)
        tick(2)
        assertEquals(FanMode.HYBRID, engine.state().mode)
        assertEquals(FanMode.SMART, engine.state().effective)
        assertNull(engine.state().ftpW)
        assertEquals(HybridBlock.NO_FTP, engine.hybridBlock())
        // Limits: at 50 bpm plus changes nothing.
        store.value = store.value.copy(range = HrRange(52, 112))
        engine.step(HrStep.Direction.PLUS)
        assertEquals(HrRange(52, 112), store.value.range)
        tick()
        assertEquals(HrLimit.MIN, engine.state().limit)
    }

    @Test
    fun actionsWithoutAnEngineOnlyChangeTheStoredSetting() {
        val s = Store(LightSettings(FanMode.SMART, HrRange(100, 160), 0, 250))
        LightActions.step(s, HrStep.Direction.MINUS)
        assertEquals(HrRange(105, 165), s.value.range)
        LightActions.cycleMode(s, null) // sensors unknown: only FTP and span are checked
        assertEquals(FanMode.HYBRID, s.value.mode)
        val narrow = Store(LightSettings(FanMode.SMART, HrRange(140, 160), 0, 250))
        LightActions.cycleMode(narrow, null)
        assertEquals(FanMode.PURE, narrow.value.mode)
    }

    @Test
    fun stopRampCoolsDownThenSwitchesOff() {
        store.value = store.value.copy(mode = FanMode.SMART, cooldown = 0)
        sensors.hr(160)
        tick(6)
        assertEquals(95, engine.state().targetPct)
        endRide()
        assertTrue(engine.stopping)
        val start = driver.calls.size
        var seconds = 0
        while (engine.stopping && seconds < 400) {
            tick()
            seconds++
        }
        // 95 % → 25 % at 19 points per minute: about 3.7 minutes.
        assertTrue("$seconds s", seconds in 215..230)
        assertEquals(1, rampDone)
        val ramp = driver.calls.drop(start)
        assertEquals(FakeDriver.Call(false, 0, true), ramp.last())
        val speeds = ramp.dropLast(1)
        assertTrue(speeds.all { it.on })
        assertTrue(speeds.zipWithNext().all { (a, b) -> b.pct < a.pct && a.pct - b.pct <= 4 }) // small steps down
        assertTrue(speeds.last().pct in 26..29)
        assertFalse(engine.fansMaybeOn)
        assertFalse(engine.state().targetOn)
        assertFalse(engine.beginStop()) // fans are off: nothing to ramp
    }

    // ---- Decisions 2026-12-12 afternoon: ride-only control, one on/off switch ---------------------

    @Test
    fun fansAreControlledOnlyDuringARide() {
        riding = false
        sensors.hr(160)
        tick(30) // a field or the settings screen is open: status only
        assertTrue(driver.calls.isEmpty())
        assertFalse(engine.state().targetOn)
        assertEquals(160, engine.state().heartRate)
        assertEquals(Link.CONNECTED, engine.link())
        assertFalse(engine.fansMaybeOn)
        assertFalse(engine.beginStop()) // nothing to cool down
        riding = true // recording (or paused)
        tick(2)
        assertEquals(FakeDriver.Call(true, 95, false), driver.last)
        riding = false // ride ended, the field stays open: cool-down, then off, and it stays off
        tick()
        assertTrue(engine.stopping)
        var seconds = 0
        while (engine.stopping && seconds++ < 400) tick()
        assertEquals(FakeDriver.Call(false, 0, true), driver.last)
        val calls = driver.calls.size
        tick(120)
        assertEquals(calls, driver.calls.size)
        riding = true // next ride
        tick(2)
        assertEquals(FakeDriver.Call(true, 95, false), driver.last)
    }

    @Test
    fun withoutHeartRateOutsideARideTheFieldDoesNotSayNoHr() {
        riding = false
        tick(3)
        assertEquals(Link.CONNECTED, engine.link())
        riding = true
        tick(2)
        assertEquals(Link.NO_HR, engine.link())
    }

    @Test
    fun switchOffIsImmediateAndStaysOffUntilSwitchedOn() {
        store.value = store.value.copy(mode = FanMode.SMART)
        sensors.hr(160)
        tick(6)
        assertEquals(FakeDriver.Call(true, 95, false), driver.last)
        fansOn = false
        tick()
        assertEquals(FakeDriver.Call(false, 0, true), driver.last) // at once, no ramp
        assertFalse(engine.stopping)
        assertFalse(engine.state().targetOn)
        val calls = driver.calls.size
        tick(120)
        assertEquals(calls, driver.calls.size) // stays off although HR calls for full speed
        assertFalse(engine.fansMaybeOn)
        fansOn = true
        tick(2)
        assertEquals(FakeDriver.Call(true, 95, false), driver.last)
    }

    @Test
    fun switchedOffRideEndsWithoutACooldownAndSwitchOffEndsACooldown() {
        sensors.hr(160)
        tick(6)
        fansOn = false
        tick(2)
        riding = false
        tick(3)
        assertFalse(engine.stopping) // fans were off already
        assertEquals(0, rampDone)

        fansOn = true
        riding = true
        tick(6)
        endRide()
        tick(20)
        assertTrue(engine.stopping)
        fansOn = false // off during the cool-down: off at once
        tick()
        assertFalse(engine.stopping)
        assertEquals(FakeDriver.Call(false, 0, true), driver.last)
        assertEquals(1, rampDone)
        assertTrue(engine.stoppedAfterRamp)
    }

    @Test
    fun theSwitchResetsToOnAtEveryRideStart() {
        val sw = FanSwitch()
        assertTrue(sw.on.value)
        sw.onRide(true)
        assertFalse(sw.toggle())
        sw.onRide(true) // paused and resumed: the same ride, the switch stays
        assertFalse(sw.on.value)
        sw.onRide(false)
        assertFalse(sw.on.value) // after the ride it is still off…
        sw.onRide(true)
        assertTrue(sw.on.value) // …and the next ride starts with ON
        assertFalse(sw.toggle())
        assertTrue(sw.toggle())
        // Switched off before a ride: the ride start still sets ON.
        sw.onRide(false)
        sw.toggle()
        sw.onRide(true)
        assertTrue(sw.on.value)
    }

    /** Review: a process death mid-ride after the rider switched OFF must not switch the fans back on. */
    @Test
    fun switchedOffSurvivesAProcessRestartInTheSameRide() {
        var marker = false
        val saved = ArrayList<Boolean>()
        fun newProcess() = FanSwitch({ marker }, { marker = it; saved += it })
        val first = newProcess()
        first.onRide(true)
        assertFalse(first.toggle())
        assertTrue(marker) // persisted at the moment of switching off
        // The process dies and restarts; the Karoo still records.
        val second = newProcess()
        second.onRide(true)
        assertFalse(second.on.value)
        second.onRide(true) // paused / resumed
        assertFalse(second.on.value)
        // Switching on again clears the marker; so does the end of the ride.
        assertTrue(second.toggle())
        assertFalse(marker)
        second.toggle()
        assertTrue(marker)
        second.onRide(false)
        assertFalse(marker)
        second.onRide(true) // a new ride: ON
        assertTrue(second.on.value)

        // Restart after the ride ended in between (first state Idle): the marker is cleared, the next ride starts ON.
        marker = true
        val third = newProcess()
        third.onRide(false)
        assertFalse(marker)
        third.onRide(true)
        assertTrue(third.on.value)
        // OFF outside a ride is not carried into a ride or a restart.
        val fourth = newProcess()
        fourth.onRide(false)
        fourth.toggle()
        assertFalse(marker)
        // With bind() as the runtime uses it.
        val bound = FanSwitch()
        marker = true
        bound.bind({ marker }, { marker = it })
        bound.onRide(true)
        assertFalse(bound.on.value)
    }

    /** Review: a save during a ride must not blip the fans that stay in the list. */
    @Test
    fun aNewDriverAfterASaveGetsTheTargetWithoutAnOffRound() {
        sensors.hr(150)
        tick(6)
        val second = FakeDriver()
        engine.setDriver(null, emptySet()) // paused for the swap
        tick()
        engine.setDriver(second, setOf(0, 1))
        engine.assumeFansRunning()
        tick(10)
        assertEquals(listOf(FakeDriver.Call(true, 79, false)), second.calls.toList()) // the target again, no OFF
        assertTrue(driver.calls.none { !it.on }) // and none to the old driver's fans either
        // Without a reason to run (HR gone) the kept fans do go off.
        val third = FakeDriver()
        sensors.hr(null)
        engine.setDriver(third, setOf(0, 1))
        engine.assumeFansRunning()
        tick(10)
        assertTrue(third.calls.isNotEmpty() && third.calls.none { it.on })
    }

    @Test
    fun rapidSavesBecomeOneAndEveryCallerHearsTheResult() = runBlocking {
        val savedItems = CopyOnWriteArrayList<Int>()
        val results = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        val c = SaveCoalescer<Int>(scope, settleMs = 50) { item ->
            kotlinx.coroutines.delay(100)
            savedItems += item
            item != 13
        }
        for (i in 1..5) c.submit(i) { ok -> results += i to ok } // five quick taps
        kotlinx.coroutines.delay(600)
        assertEquals(listOf(5), savedItems.toList()) // one save, the newest list
        assertEquals(5, results.size)
        assertTrue(results.all { it.second })
        // A change that arrives while a save runs is saved after it, not lost.
        c.submit(6)
        kotlinx.coroutines.delay(80)
        c.submit(7)
        c.submit(13) { ok -> results += 13 to ok }
        kotlinx.coroutines.delay(700)
        assertEquals(listOf(5, 6, 13), savedItems.toList())
        assertEquals(13 to false, results.last())
        c.submit(8)
        kotlinx.coroutines.delay(400)
        assertEquals(8, savedItems.last())
        // merge: what the waiting change started from is kept (here: the first of the merged items, times 100).
        val merged = CopyOnWriteArrayList<Int>()
        val m = SaveCoalescer<Int>(scope, settleMs = 50, merge = { waiting, newer -> waiting / 100 * 100 + newer % 100 }) { merged += it; true }
        m.submit(101); m.submit(202); m.submit(303)
        kotlinx.coroutines.delay(300)
        assertEquals(listOf(103), merged.toList())
    }

    @Test
    fun aRideStartingWithFansLeftRunningAndNoHeartRateSwitchesThemOff() {
        riding = false
        engine.assumeFansRunning()
        tick(8)
        assertEquals(listOf(FakeDriver.Call(false, 0, true)), driver.calls.toList()) // also outside a ride
    }

    /** Review C1: after the ramp the fans stay off although the rider's heart rate still calls for them. */
    @Test
    fun afterTheStopRampNothingSwitchesTheFansOnAgain() {
        store.value = store.value.copy(mode = FanMode.SMART)
        sensors.hr(160)
        tick(6)
        endRide()
        var seconds = 0
        while (engine.stopping && seconds++ < 400) tick()
        assertEquals(1, rampDone)
        assertTrue(engine.stoppedAfterRamp)
        val calls = driver.calls.size
        assertEquals(FakeDriver.Call(false, 0, true), driver.last)
        tick(30) // the loop may live on for a moment: HR is still 160
        assertEquals(calls, driver.calls.size)
        assertFalse(engine.state().targetOn)
        assertEquals(0, engine.state().shownPct)
        assertFalse(engine.beginStop()) // no second ramp
        tick(300)
        assertEquals(calls, driver.calls.size)
        assertEquals(1, rampDone)
        assertFalse(engine.fansMaybeOn)
        // Somebody needs the fans again (ride, field): normal control is back.
        riding = true
        tick(2)
        assertFalse(engine.stoppedAfterRamp)
        assertEquals(FakeDriver.Call(true, 95, false), driver.last)
    }

    @Test
    fun theSameHoldsInPureAndWithWifiDownAtTheEndOfTheRamp() {
        sensors.hr(150)
        tick(6)
        endRide()
        tick(120)
        wifi = false
        var seconds = 0
        while (engine.stopping && seconds++ < 400) tick()
        assertTrue(engine.stoppedAfterRamp)
        assertTrue(engine.hasUnsent) // the OFF waits for Wi-Fi
        assertTrue(engine.fansMaybeOn)
        tick(20)
        wifi = true
        tick(20)
        assertEquals(FakeDriver.Call(false, 0, true), driver.last)
        assertFalse(engine.fansMaybeOn)
        assertTrue(driver.calls.takeLast(1).none { it.on })
    }

    // ---- Review M3: a stream that stops delivering -------------------------------------------------

    // ---- Log: one line per state transition, never per tick -------------------------------------

    /** Runs [block] and returns what the engine logged meanwhile. */
    private fun logged(block: () -> Unit): List<String> {
        val lines = CopyOnWriteArrayList<String>()
        val before = LightLog.sink
        LightLog.sink = { lines += it }
        try {
            block()
        } finally {
            LightLog.sink = before
        }
        // Lines of the fan driver and the sender are not the engine's transitions.
        return lines.filterNot { it.startsWith("fan ") }
    }

    @Test
    fun rideSwitchAndCoolDownAreLoggedOncePerTransition() {
        riding = false
        tick()
        val start = logged {
            riding = true
            sensors.hr(150)
            tick(8)
        }
        assertEquals(listOf("ride: started → fan control on"), start.filter { it.startsWith("ride") })
        assertTrue(start.toString(), start.none { it.startsWith("HR") }) // heart rate was there from the start
        // Steady riding: nothing is logged, however long.
        assertEquals(emptyList<String>(), logged { tick(40) })

        // End of the ride: cool-down, then OFF; each said once.
        val end = logged {
            riding = false
            tick()
            assertTrue(engine.beginStop())
            tick(400)
        }
        assertEquals(1, end.count { it.startsWith("ride: ended → cool-down from ") })
        assertEquals(listOf("cool-down: finished → OFF sent"), end.filter { it.startsWith("cool-down") })
        assertEquals(2, end.count { it.startsWith("ride") || it.startsWith("cool-down") })

        // A new ride during a cool-down cancels it.
        riding = true
        tick(8)
        riding = false
        tick(3)
        assertTrue(engine.stopping)
        val again = logged {
            riding = true
            tick(2)
        }
        assertTrue(again.toString(), again.any { it.startsWith("cool-down: cancelled by a new ride at ") })
        assertTrue(again.contains("ride: started → fan control on"))

        // The switch during a cool-down, and a ride that starts with the switch off.
        riding = false
        tick(3)
        assertEquals(listOf("cool-down: ended by the switch → OFF sent"), logged { fansOn = false; tick(3) })
        assertEquals(listOf("ride: started → fans stay off (switch OFF)"), logged { riding = true; tick(3) }.filter { it.startsWith("ride") })
        // A ride that ends with the fans already off.
        assertEquals(listOf("ride: ended → fans are off"), logged { riding = false; tick(3) })
    }

    @Test
    fun settingsModeHeartRateAndWifiChangesAreLogged() {
        val first = logged {
            sensors.hr(150)
            tick(6)
        }
        assertTrue(first.toString(), first.contains("settings: Pure, HR 100–160, FTP 250 W, cooldown M"))
        // Settings: one line per value that changed, with the new value.
        assertEquals(listOf("HR range: 95–155 (was 100–160)"), logged { engine.step(HrStep.Direction.PLUS); tick(2) })
        assertEquals(listOf("cooldown: XL (was M)"), logged { store.value = store.value.copy(cooldown = 2); tick(2) })
        assertEquals(listOf("FTP: 300 W (was 250 W)"), logged { store.value = store.value.copy(ftpW = 300); tick(2) })
        assertEquals(listOf("mode: Pure → Smart"), logged { store.value = store.value.copy(mode = FanMode.SMART); tick(2) })

        // Hybrid without power data runs as Smart; said once, and once more when it is Hybrid again.
        sensors.powerSaved = true
        val hybrid = logged { store.value = store.value.copy(mode = FanMode.HYBRID); tick(6) }
        assertEquals(listOf("mode: Smart → Hybrid", "mode: Hybrid runs as Smart (no power data)"), hybrid)
        assertEquals(listOf("mode: Hybrid runs as Hybrid again"), logged { sensors.power(200); tick(6) })
        assertEquals(emptyList<String>(), logged { tick(20) })
        assertEquals(listOf("FTP: none (was 300 W)", "mode: Hybrid runs as Smart (no FTP)"), logged { store.value = store.value.copy(ftpW = 0); tick(6) })
        store.value = store.value.copy(mode = FanMode.PURE, ftpW = 250)
        tick(3)

        // Heart rate fail-safe: entered and left, once each.
        assertEquals(listOf("HR: none → fans off (fail-safe)"), logged { sensors.hr(null); tick(12) })
        assertEquals(listOf("HR: back (140 bpm)"), logged { sensors.hr(140); tick(8) })

        // Wi-Fi as the engine sees it.
        assertEquals(listOf("Wi-Fi: down → commands wait"), logged { wifi = false; tick(5) })
        assertEquals(listOf("Wi-Fi: up → commands go out again"), logged { wifi = true; tick(5) })
    }

    @Test
    fun theFansSwitchAndTheRideStateAreLogged() {
        val sw = FanSwitch()
        assertEquals(listOf("fans switch: OFF (outside a ride)", "fans switch: reset to ON (ride start)"), logged { sw.toggle(); sw.onRide(true) })
        assertEquals(listOf("fans switch: OFF", "fans switch: ON"), logged { sw.toggle(); sw.toggle() })
        assertEquals(emptyList<String>(), logged { sw.onRide(true); sw.onRide(false); sw.onRide(true) }) // ON stays ON: nothing to say
        val restarted = FanSwitch({ true }, {})
        assertEquals(listOf("fans switch: stays OFF (same ride after a restart)"), logged { restarted.onRide(true) })

        val ride = RideLog()
        val phases = listOf(RideLog.Phase.IDLE, RideLog.Phase.IDLE, RideLog.Phase.RECORDING, RideLog.Phase.RECORDING, RideLog.Phase.PAUSED, RideLog.Phase.RECORDING, RideLog.Phase.PAUSED, RideLog.Phase.IDLE)
        assertEquals(
            listOf("ride: none (at start)", "ride: recording started", "ride: paused", "ride: resumed", "ride: paused", "ride: recording ended"),
            phases.mapNotNull { ride.line(it) },
        )
        assertEquals("ride: recording (at start)", RideLog().line(RideLog.Phase.RECORDING)) // the process restarted mid-ride
    }

    @Test
    fun theStreamStateDecidesLossAndAQuietStreamOnlyAfterTheBackstop() {
        sensors.hr(150)
        tick(6)
        assertTrue(engine.state().targetOn)
        // Still "Streaming" but no new events (a steady value): nothing happens for 10 s.
        sensors.quiet["hr"] = now
        tick(9)
        assertTrue(engine.state().targetOn)
        assertEquals(150, engine.state().heartRate)
        tick(8) // backstop: 10 s without any event, then the fail-safe check
        assertFalse(engine.state().targetOn)
        assertNull(engine.state().heartRate)
        assertEquals(FakeDriver.Call(false, 0, true), driver.last)
        assertEquals(Link.NO_HR, engine.link())
        sensors.quiet.remove("hr")
        tick(5)
        assertTrue(engine.state().targetOn)
        // The Karoo says Searching: lost at once (Pure checks the fail-safe every 5 s).
        sensors.hr(null)
        tick(6)
        assertFalse(engine.state().targetOn)
        assertEquals(Link.NO_HR, engine.link())
    }

    @Test
    fun powerLossByStreamStateAtOnceAndByQuietStreamAfterTheBackstop() {
        store.value = LightSettings(FanMode.HYBRID, HrRange(110, 170), 0, 250)
        sensors.hr(120)
        sensors.power(250)
        tick(30)
        assertEquals(FanMode.HYBRID, engine.state().effective)
        // Steady ERG power without new events: still Hybrid after 9 s.
        sensors.quiet["pw"] = now
        tick(9)
        assertEquals(FanMode.HYBRID, engine.state().effective)
        tick(6) // 10 s without events, then the 3 s of the logic
        assertEquals(FanMode.SMART, engine.state().effective)
        sensors.quiet.remove("pw")
        tick(2)
        assertEquals(FanMode.HYBRID, engine.state().effective)
        // Searching: stale after the logic's 3 s.
        sensors.pw = SensorReading(StreamStatus.SEARCHING)
        tick(5)
        assertEquals(FanMode.SMART, engine.state().effective)
    }

    @Test
    fun streamIntervalStatsGiveOneLinePerPeriod() {
        val stats = StreamStats("HEART_RATE", periodMs = 10_000)
        var t = 1_000L
        val lines = ArrayList<String>()
        for (gap in listOf(1000L, 1000, 1000, 4000, 1000, 1000, 1000, 1000)) {
            stats.event(t)?.let { lines += it }
            t += gap
        }
        stats.event(t)?.let { lines += it }
        assertEquals(listOf("stream HEART_RATE interval: 7 intervals, min 1000 ms, avg 1428 ms, max 4000 ms"), lines) // after 10 s
        stats.reset()
        assertNull(stats.event(t + 50_000)) // the gap across a loss is not an interval
    }

    // ---- Review I1 / M2: the OFF that is owed --------------------------------------------------------

    @Test
    fun owedOffKeepsRetryingWithBackoffUntilEveryFanAcknowledged() = runBlocking {
        val d = FakeDriver().apply { ack = false }
        // The fans come back after the fifth try.
        Thread {
            while (d.calls.size < 5) Thread.sleep(2)
            d.ack = true
        }.apply { isDaemon = true; start() }
        val start = System.nanoTime()
        assertTrue(FanOff.send(d, windowMs = 5_000, retryMs = 20, maxRetryMs = 80))
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue(d.calls.size >= 6)
        assertTrue(d.calls.none { it.on })
        assertTrue(d.calls.first().force)
        assertTrue(d.calls.drop(1).none { it.force }) // fans that acknowledged get no second OFF
        assertTrue(d.retries >= 5) // unreachable fans are tried again each time
        assertTrue("$ms ms", ms >= 20 + 40 + 80 + 80) // 20, 40, 80, 80, …
    }

    @Test
    fun owedOffEndsWithTheWindowOrWhenTheFansAreSomebodyElses() = runBlocking {
        val never = FakeDriver().apply { ack = false }
        assertFalse(FanOff.send(never, windowMs = 300, retryMs = 20, maxRetryMs = 40))
        assertTrue(never.calls.size >= 4)

        val taken = FakeDriver().apply { ack = false }
        var asked = 0
        assertFalse(FanOff.send(taken, windowMs = 5_000, retryMs = 10) { ++asked >= 2 })
        assertEquals(2, taken.calls.size) // the first OFF always goes out; then it stops when a device took over

        // Review: a device that is already connected when the OFF is due does not spare the fans their one forced OFF.
        val already = FakeDriver().apply { ack = false }
        assertFalse(FanOff.send(already, windowMs = 5_000, retryMs = 10) { true })
        assertEquals(listOf(FakeDriver.Call(false, 0, true)), already.calls.toList())
        val answered = FakeDriver()
        assertTrue(FanOff.send(answered, windowMs = 5_000, retryMs = 10) { true })
        assertEquals(1, answered.calls.size)
    }

    /** Review: an ON the tick has queued while an OFF was on its way must leave the fans "maybe on". */
    @Test
    fun anOffAcknowledgedWhileAnOnWaitsForWifiDoesNotCountAsOff() {
        sensors.hr(150)
        tick(6)
        assertTrue(engine.fansMaybeOn)
        // HR lost: OFF goes out; the driver answers slowly.
        driver.delayMs = 1_500
        sensors.hr(null)
        tick(8)
        // Meanwhile Wi-Fi drops and the heart rate is back: the ON is queued but cannot be sent.
        wifi = false
        sensors.hr(150)
        tick(8)
        driver.delayMs = 0
        assertEquals(FakeDriver.Call(false, 0, false).on, driver.last!!.on) // the OFF is the last command that left
        Thread.sleep(1_800) // the slow OFF is acknowledged now
        assertTrue(engine.fansMaybeOn)
    }

    @Test
    fun pureUsesCooldownZeroForTheRampAndLowSpeedsGoOffAtOnce() {
        store.value = store.value.copy(cooldown = 2) // would be 10 %/min in Smart
        sensors.hr(160)
        tick(6)
        endRide()
        tick(61)
        assertTrue(engine.state().targetPct in 76..78) // 95 − 19 after one minute, in 3-point steps
        riding = true
        tick()

        sensors.hr(110) // 15 %: under the fan minimum of the ramp
        tick(10)
        assertEquals(15, engine.state().targetPct)
        riding = false
        tick()
        assertFalse(engine.stopping)
        assertEquals(FakeDriver.Call(false, 0, true), driver.last)
    }

    @Test
    fun aRideStartingDuringTheRampTakesOver() {
        store.value = store.value.copy(mode = FanMode.SMART)
        sensors.hr(160)
        tick(6)
        endRide()
        tick(60)
        val pct = engine.state().targetPct
        assertTrue(pct in 74..78)
        riding = true
        tick(2)
        assertFalse(engine.stopping)
        // HR still calls for 95 %: normal control goes back up from the ramp's speed.
        assertEquals(95, engine.state().targetPct)
        assertEquals(FakeDriver.Call(true, 95, false), driver.last)
        assertEquals(0, rampDone)
    }

    @Test
    fun allFansLostIsReportedOnce() {
        sensors.hr(150)
        tick(4)
        driver.dots.value = listOf(FanDot.ERROR, FanDot.ON, FanDot.EMPTY, FanDot.EMPTY)
        tick()
        assertEquals(0, lost)
        driver.dots.value = listOf(FanDot.ERROR, FanDot.ERROR, FanDot.EMPTY, FanDot.EMPTY)
        tick(3)
        assertEquals(1, lost)
        driver.dots.value = listOf(FanDot.ON, FanDot.ERROR, FanDot.EMPTY, FanDot.EMPTY)
        tick()
        driver.dots.value = listOf(FanDot.ERROR, FanDot.ERROR, FanDot.EMPTY, FanDot.EMPTY)
        tick()
        assertEquals(2, lost)
    }

    @Test
    fun fansLeftRunningFromBeforeAreSwitchedOffWhenNothingCallsForThem() {
        // Process death in a ride, or an OFF still owed: the engine starts and nobody has a heart rate.
        engine.assumeFansRunning()
        assertTrue(engine.fansMaybeOn)
        tick(4)
        assertTrue(driver.calls.isEmpty()) // the sensors get a few seconds first
        tick(3)
        assertEquals(listOf(FakeDriver.Call(false, 0, true)), driver.calls.toList())
        assertFalse(engine.fansMaybeOn)
        tick(20)
        assertEquals(1, driver.calls.size) // once
    }

    @Test
    fun fansLeftRunningAreTakenOverWithoutAnOffWhenTheRideGoesOn() {
        engine.assumeFansRunning()
        sensors.hr(150)
        tick(10)
        assertEquals(listOf(FakeDriver.Call(true, 79, false)), driver.calls.toList())
    }

    @Test
    fun newDriverAfterSaveGetsTheTarget() {
        sensors.hr(130)
        tick(5)
        val second = FakeDriver()
        engine.setDriver(second, setOf(0))
        tick()
        assertEquals(FakeDriver.Call(true, 47, false), second.last)
    }

    /** End to end with the demo ride as the rider: power and heart rate in, fan commands out. */
    @Test
    fun demoRideDrivesTheFansInHybrid() {
        store.value = LightSettings(FanMode.HYBRID, HrRange(120, 160), 0, 250)
        val ride = DemoRide(120, 160, FanMode.HYBRID)
        val perSecond = ArrayList<Int>()
        repeat(DemoRide.LOOP_S) { t ->
            val rider = ride.tick()
            sensors.hr(rider.heartRate)
            sensors.power(rider.bike!!.powerW)
            sensors.cad = SensorReading(StreamStatus.STREAMING, rider.bike!!.cadenceRpm)
            engine.tick()
            now += 1000
            if (t % 20 == 0) settle()
            perSecond += engine.state().shownPct
        }
        settle()
        val s = engine.state()
        assertEquals(FanMode.HYBRID, s.effective)
        assertEquals(Link.CONNECTED, engine.link())
        // Tempo: fans on in the middle of the range; intervals and the sprint push them up.
        assertTrue(perSecond[140] in 25..80)
        assertTrue(perSecond.subList(160, 390).max() >= 85)
        assertTrue(perSecond.subList(420, 445).max() >= 90) // sprint
        assertTrue(perSecond.all { it == 0 || it in 25..95 }) // Smart/Hybrid minimum 25 %, maximum 95 %
        // Commands: never closer than 3 s, never a jump down faster than the cool-down allows (20 %/min ≈ 1 point/3 s + deadband).
        val on = driver.calls.filter { it.on }
        assertTrue(on.size in 20..200)
        assertTrue(on.zipWithNext().all { (a, b) -> a.pct - b.pct <= 6 })
        assertTrue(engine.fansMaybeOn)
    }
}
