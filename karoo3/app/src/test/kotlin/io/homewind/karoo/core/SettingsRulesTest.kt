package io.homewind.karoo.core

import io.homewind.karoo.light.logic.HrRange
import io.homewind.karoo.light.logic.HybridBlock
import io.homewind.karoo.core.SettingsRules.KarooNow
import io.homewind.karoo.core.SettingsRules.Page
import io.homewind.karoo.core.SettingsRules.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Homewind Companion as far as the settings calls go: clamps like the firmware, records every call. */
private class FakeCompanion(var min: Int = 80, var max: Int = 160) : HwPost {
    val calls = ArrayList<String>()
    var online = true
    var mode = "pure"
    var ftp = 200
    var cooldown = 0
    var hybridBlock: String? = null
    var busy = false

    override fun post(path: String, query: List<Pair<String, String>>): Pair<Int, String>? {
        if (!online) return null
        calls += path.substringAfter("/action/") + "?" + query.joinToString("&") { "${it.first}=${it.second}" }
        if (busy) return 503 to "ERR:System not ready"
        val q = query.toMap()
        return when (path) {
            HrStep.SET_MIN -> {
                min = q.getValue("value").toInt().coerceIn(50, max - 10)
                200 to "{\"min\":$min,\"max\":$max}"
            }
            HrStep.SET_MAX -> {
                max = q.getValue("value").toInt().coerceIn(min + 10, 200)
                200 to "{\"min\":$min,\"max\":$max}"
            }
            ModeCycle.SET_MODE -> {
                q["mode"]?.let {
                    if (it == "hybrid" && hybridBlock != null) return 409 to "{\"ok\":false,\"error\":\"$hybridBlock\"}"
                    mode = it
                }
                q["ftp"]?.let { ftp = it.toInt().coerceIn(100, 500) }
                q["cooldown"]?.let { cooldown = it.toInt() }
                200 to "{\"ok\":true}"
            }
            else -> 404 to "Not found"
        }
    }
}

class SettingsRulesTest {
    @Test
    fun plusAndMinusStepFiveWithTheOldLimits() {
        val r = HrRange(75, 160)
        assertEquals(HrRange(80, 160), SettingsRules.hrMinStep(r, +1))
        assertEquals(HrRange(70, 160), SettingsRules.hrMinStep(r, -1))
        assertEquals(HrRange(75, 165), SettingsRules.hrMaxStep(r, +1))
        assertEquals(HrRange(75, 155), SettingsRules.hrMaxStep(r, -1))
        // A value off the grid (from the profile's zones) lands on it with the first step.
        assertEquals(HrRange(125, 171), SettingsRules.hrMinStep(HrRange(123, 171), +1))
        assertEquals(HrRange(120, 171), SettingsRules.hrMinStep(HrRange(123, 171), -1))
        assertEquals(HrRange(123, 175), SettingsRules.hrMaxStep(HrRange(123, 171), +1))
        assertEquals(HrRange(123, 170), SettingsRules.hrMaxStep(HrRange(123, 171), -1))
        // Limits 50..200 and the gap of 10.
        assertEquals(HrRange(50, 160), SettingsRules.hrMinStep(HrRange(50, 160), -1))
        assertEquals(HrRange(75, 200), SettingsRules.hrMaxStep(HrRange(75, 200), +1))
        assertEquals(HrRange(150, 160), SettingsRules.hrMinStep(HrRange(150, 160), +1))
        assertEquals(HrRange(150, 160), SettingsRules.hrMaxStep(HrRange(150, 160), -1))
    }

    @Test
    fun ftpStepsFiveWattsBetween100And500() {
        assertEquals(225, SettingsRules.ftpStep(220, +1))
        assertEquals(215, SettingsRules.ftpStep(220, -1))
        assertEquals(240, SettingsRules.ftpStep(237, +1))
        assertEquals(235, SettingsRules.ftpStep(237, -1))
        assertEquals(100, SettingsRules.ftpStep(100, -1))
        assertEquals(500, SettingsRules.ftpStep(500, +1))
        assertEquals(100, SettingsRules.ftpStep(40, -1))
    }

    @Test
    fun aTileOnlyOpensItsPageAndTheModeChangesOnlyWithUseThisMode() {
        assertEquals(Page.KAROO, SettingsRules.tileOpens(companionTile = false, deviceSetUp = false))
        assertEquals(Page.COMPANION, SettingsRules.tileOpens(companionTile = true, deviceSetUp = true))
        assertEquals(Page.CONNECT, SettingsRules.tileOpens(companionTile = true, deviceSetUp = false)) // no device yet: straight to Connect
        // The other mode's page offers the switch; the active one does not.
        assertTrue(SettingsRules.showsUseThisMode(Page.KAROO, karooModeActive = false))
        assertFalse(SettingsRules.showsUseThisMode(Page.KAROO, karooModeActive = true))
        assertTrue(SettingsRules.showsUseThisMode(Page.COMPANION, karooModeActive = true))
        assertFalse(SettingsRules.showsUseThisMode(Page.COMPANION, karooModeActive = false))
        // Never both: the button sets exactly the page's mode.
        assertTrue(SettingsRules.modeAfterUse(Page.KAROO))
        assertFalse(SettingsRules.modeAfterUse(Page.COMPANION))
    }

    @Test
    fun statusLineOfTheKarooPage() {
        val riding = KarooNow(active = true, engine = true, link = Link.CONNECTED, fans = 2, riding = true, controlling = true, pct = 62, heartRate = 140)
        assertEquals("Controlling fans · 62 %" to Tone.GOOD, SettingsRules.karooStatus(riding))
        assertEquals("Ready – starts with your ride" to Tone.NORMAL, SettingsRules.karooStatus(riding.copy(riding = false, controlling = false)))
        assertEquals("Wi-Fi off" to Tone.WARN, SettingsRules.karooStatus(riding.copy(link = Link.WIFI_OFF)))
        assertEquals("No HR" to Tone.WARN, SettingsRules.karooStatus(riding.copy(heartRate = null)))
        assertEquals("No fans set up" to Tone.WARN, SettingsRules.karooStatus(riding.copy(fans = 0)))
        assertEquals("Fans switched off" to Tone.WARN, SettingsRules.karooStatus(riding.copy(switchOn = false)))
        assertEquals("Fans not reachable" to Tone.WARN, SettingsRules.karooStatus(riding.copy(lost = 2)))
        assertEquals("Controlling fans · 62 % · 1 not reachable" to Tone.WARN, SettingsRules.karooStatus(riding.copy(lost = 1)))
        assertEquals("Demo mode is on", SettingsRules.karooStatus(riding.copy(demo = true)).first)
        assertEquals("Not in use", SettingsRules.karooStatus(riding.copy(active = false)).first)
    }

    @Test
    fun fieldHeaderIsTheTitleWithTheModeLineUnderIt() {
        assertEquals("Companion Mode", Display.modeLine(karoo = false))
        assertEquals("Karoo Mode", Display.modeLine(karoo = true))
        assertEquals(null, Display.modeLine(karoo = true, demo = true)) // demo is neither mode
        // Over a field's connection text: both lines where the cell is high enough, else only the mode.
        assertEquals(listOf("Homewind.io", "Companion Mode"), Display.headerLines(karoo = false, demo = false, roomForTwo = true))
        assertEquals(listOf("Homewind.io", "Karoo Mode"), Display.headerLines(karoo = true, demo = false, roomForTwo = true))
        assertEquals(listOf("Karoo Mode"), Display.headerLines(karoo = true, demo = false, roomForTwo = false))
        assertEquals(listOf("Homewind.io"), Display.headerLines(karoo = false, demo = true, roomForTwo = true))
        assertEquals(listOf("Homewind.io"), Display.headerLines(karoo = false, demo = true, roomForTwo = false))
    }

    @Test
    fun fanListStates() {
        assertEquals("Running" to Tone.GOOD, SettingsRules.fanStatus(true, true, FanDot.ON))
        assertEquals("Off" to Tone.NORMAL, SettingsRules.fanStatus(true, true, FanDot.OFF))
        assertEquals("Not reachable" to Tone.WARN, SettingsRules.fanStatus(true, true, FanDot.ERROR))
        assertEquals("Switched off in setup", SettingsRules.fanStatus(false, true, FanDot.OFF).first)
        assertEquals("Not checked yet", SettingsRules.fanStatus(true, false, FanDot.OFF).first)
    }

    @Test
    fun hybridBlockOfACompanionFromItsState() {
        val hr = Sensor("H10", SensorType.HR, connected = true, battery = null)
        val pwr = Sensor("Assioma", SensorType.PWR, connected = true, battery = null)
        val base = HomewindState(hrMin = 80, hrMax = 160)
        assertEquals(HybridBlock.NONE, SettingsRules.companionHybridBlock(base.copy(sensors = listOf(hr, pwr))))
        assertEquals(HybridBlock.NO_HR_SENSOR, SettingsRules.companionHybridBlock(base.copy(sensors = listOf(pwr))))
        assertEquals(HybridBlock.NO_POWER_SOURCE, SettingsRules.companionHybridBlock(base.copy(sensors = listOf(hr))))
        assertEquals(HybridBlock.HR_SPAN_TOO_SMALL, SettingsRules.companionHybridBlock(base.copy(sensors = listOf(hr, pwr), hrMax = 100)))
        assertEquals(HybridBlock.NONE, SettingsRules.companionHybridBlock(base)) // sensors not reported: the device decides
    }

    // ---- Writes to the device: one after the other, the newest value wins, never stuck -------

    @Test
    fun tapsWhileARequestRunsEndInOneMoreRequestWithTheLastValue() {
        val jobs = ArrayDeque<() -> Unit>()
        val q = LatestQueue { jobs.addLast(it) }
        val sent = ArrayList<String>()
        q.submit("range") {
            sent += "range 85"
            // While this request is on its way the rider taps + three times and changes the mode.
            q.submit("range") { sent += "range 90" }
            q.submit("mode") { sent += "mode smart" }
            q.submit("range") { sent += "range 95" }
            q.submit("range") { sent += "range 100" }
            assertTrue(q.busy)
        }
        assertTrue(q.busy)
        assertEquals(1, jobs.size)
        jobs.removeFirst()()
        assertEquals(listOf("range 85", "range 100", "mode smart"), sent) // nothing dropped, nothing sent twice
        assertFalse(q.busy)
        assertTrue(jobs.isEmpty())
        // A failing change does not stop the next one or leave the queue busy.
        q.submit("a") { error("boom") }
        q.submit("b") { sent += "b" }
        jobs.removeFirst()()
        assertEquals("b", sent.last())
        assertFalse(q.busy)
    }

    /** Review: a page that stops must not leave "Sending…" up for ever. */
    @Test
    fun aRunnerThatRefusesOrLosesTheWorkDoesNotLeaveTheQueueBusy() {
        val refused = LatestQueue { throw java.util.concurrent.RejectedExecutionException("shut down") }
        refused.submit("mode") { }
        assertFalse(refused.busy)

        // Work that was handed over and then discarded (executor stopped): reset, and the queue works again.
        val jobs = ArrayDeque<() -> Unit>()
        val q = LatestQueue { jobs.addLast(it) }
        val ran = ArrayList<String>()
        q.submit("mode") { ran += "lost" }
        assertTrue(q.busy)
        val discarded = jobs.removeFirst()
        q.reset()
        assertFalse(q.busy)
        q.submit("mode") { ran += "new" }
        jobs.removeFirst()()
        assertEquals(listOf("new"), ran)
        assertFalse(q.busy)
        discarded() // a cut-off run that wakes up later does nothing
        assertEquals(listOf("new"), ran)
        assertFalse(q.busy)
    }

    // ---- Companion: the Karoo sets the device through its API -------------------------------

    @Test
    fun modeCooldownAndFtpGoThroughFanmodeSet() {
        val dev = FakeCompanion()
        val c = CompanionSettings(dev)
        assertEquals(SetResult.Ok(), c.setMode(FanMode.SMART))
        assertEquals(SetResult.Ok(), c.setCooldown(2))
        assertEquals(SetResult.Ok(), c.setFtp(245))
        assertEquals(listOf("fanmode/set?mode=smart", "fanmode/set?cooldown=2", "fanmode/set?ftp=245"), dev.calls)
        assertEquals(Triple("smart", 245, 2), Triple(dev.mode, dev.ftp, dev.cooldown))
        assertEquals(SetResult.Ok(), c.setFtp(900))
        assertEquals("fanmode/set?ftp=500", dev.calls.last())
        assertTrue(c.setCooldown(3) is SetResult.Failed)
        // Hybrid refused by the device: its reason, nothing else.
        dev.hybridBlock = "no_power_source"
        assertEquals(SetResult.Failed("Hybrid needs a power sensor or trainer on the device"), c.setMode(FanMode.HYBRID))
        assertEquals("smart", dev.mode)
    }

    @Test
    fun rangeIsSetInTheOrderTheDeviceClampAllows() {
        // Up: max first, else min would be clamped to max − 10.
        var dev = FakeCompanion(80, 160)
        assertEquals(SetResult.Ok(HrRange(165, 190)), CompanionSettings(dev).setRange(HrRange(165, 190), HrRange(80, 160)))
        assertEquals(listOf("heartrate/setmax?value=190", "heartrate/setmin?value=165"), dev.calls)
        // Down: min first.
        dev = FakeCompanion(150, 190)
        assertEquals(SetResult.Ok(HrRange(60, 100)), CompanionSettings(dev).setRange(HrRange(60, 100), HrRange(150, 190)))
        assertEquals(listOf("heartrate/setmin?value=60", "heartrate/setmax?value=100"), dev.calls)
        // One end only: one call. Nothing to change: none.
        dev = FakeCompanion(80, 160)
        assertEquals(SetResult.Ok(HrRange(85, 160)), CompanionSettings(dev).setRange(HrRange(85, 160), HrRange(80, 160)))
        assertEquals(listOf("heartrate/setmin?value=85"), dev.calls)
        assertEquals(SetResult.Ok(HrRange(85, 160)), CompanionSettings(dev).setRange(HrRange(85, 160), HrRange(85, 160)))
        assertEquals(1, dev.calls.size)
        // Current range not known: max, min, max reaches any target.
        for ((from, to) in listOf(HrRange(80, 160) to HrRange(170, 200), HrRange(170, 200) to HrRange(50, 60), HrRange(50, 60) to HrRange(120, 165))) {
            dev = FakeCompanion(from.min, from.max)
            assertEquals(SetResult.Ok(to), CompanionSettings(dev).setRange(to, null))
            assertEquals(to, HrRange(dev.min, dev.max))
        }
        assertTrue(CompanionSettings(dev).setRange(HrRange(100, 105), null) is SetResult.Failed)
    }

    @Test
    fun useFromKarooCopiesTheProfileIntoTheDeviceOnce() {
        val zones = listOf(90 to 110, 111 to 130, 131 to 150, 151 to 170, 171 to 190)
        val dev = FakeCompanion(80, 160)
        val c = CompanionSettings(dev)
        // Zone 2 start = min, zone 4 end = max.
        assertEquals(SetResult.Ok(HrRange(111, 170), "Copied to the device: 111–170 bpm"), c.hrFromKaroo(zones, HrRange(80, 160)))
        assertEquals(111 to 170, dev.min to dev.max)
        assertEquals(SetResult.Ok(note = "Copied to the device: 250 W"), c.ftpFromKaroo(250))
        assertEquals(250, dev.ftp)
        // Copied once: nothing more is sent on its own.
        assertEquals(3, dev.calls.size)
        // Fallbacks and clamps as on the Karoo itself.
        assertEquals(SetResult.Ok(HrRange(80, 160), "Copied to the device: 80–160 bpm"), c.hrFromKaroo(emptyList(), HrRange(111, 170)))
        assertEquals(SetResult.Ok(note = "Copied to the device: 500 W"), c.ftpFromKaroo(640))
        // Nothing to copy: said so, the device is not touched.
        val before = dev.calls.size
        assertEquals(SetResult.Failed("No FTP in your Karoo profile"), c.ftpFromKaroo(0))
        assertEquals(SetResult.Failed(CompanionSettings.NO_PROFILE), c.hrFromKaroo(null, null))
        assertEquals(SetResult.Failed(CompanionSettings.NO_PROFILE), c.ftpFromKaroo(null, profileRead = false))
        assertEquals(before, dev.calls.size)
    }

    @Test
    fun anOfflineOrBusyDeviceGivesAMessageAndNoFakeState() {
        val dev = FakeCompanion(80, 160)
        val c = CompanionSettings(dev)
        dev.online = false
        val offline = SetResult.Failed(CompanionSettings.OFFLINE)
        assertEquals(offline, c.setMode(FanMode.HYBRID))
        assertEquals(offline, c.setCooldown(1))
        assertEquals(offline, c.setFtp(300))
        assertEquals(offline, c.setRange(HrRange(100, 150), HrRange(80, 160)))
        assertEquals(offline, c.hrFromKaroo(listOf(1 to 2, 100 to 120, 121 to 140, 141 to 165), null))
        assertEquals(offline, c.ftpFromKaroo(250))
        assertEquals(listOf("pure", 200, 0, 80, 160), listOf(dev.mode, dev.ftp, dev.cooldown, dev.min, dev.max))
        dev.online = true
        dev.busy = true
        assertEquals(SetResult.Failed("Device is busy (update or maintenance). Try again."), c.setFtp(300))
        assertEquals("Needs newer Homewind firmware", CompanionSettings.reason(404, "Not found"))
        assertEquals("Device refused (HTTP 500)", CompanionSettings.reason(500, "ERR"))
    }
}
