package io.homewind.karoo.core

import io.homewind.karoo.light.logic.FanConst
import io.homewind.karoo.light.logic.FanModeRules
import io.homewind.karoo.light.logic.HrRange
import io.homewind.karoo.light.logic.HybridBlock

/**
 * Rules of the settings screens (decisions 2026-12-13), without Android: plus/minus steps,
 * which page a start tile opens, the status line of the "Homewind Karoo" page.
 */
object SettingsRules {
    /** Plus and minus change heart rate by 5 bpm and FTP by 5 W. */
    const val STEP = 5

    /** [value] one step up ([dir] > 0) or down, landing on a multiple of [STEP]. */
    private fun stepped(value: Int, dir: Int): Int =
        if (dir > 0) Math.floorDiv(value, STEP) * STEP + STEP else Math.floorDiv(value + STEP - 1, STEP) * STEP - STEP

    /** HR min one step; limits as before: 50..max − 10. */
    fun hrMinStep(range: HrRange, dir: Int): HrRange = range.withMin(stepped(range.min, dir))

    /** HR max one step; limits as before: min + 10..200. */
    fun hrMaxStep(range: HrRange, dir: Int): HrRange = range.withMax(stepped(range.max, dir))

    /** FTP one step, 100..500 W. */
    fun ftpStep(ftp: Int, dir: Int): Int = stepped(ftp, dir).coerceIn(FanConst.FTP_MIN_W, FanConst.FTP_MAX_W)

    enum class Page { COMPANION, CONNECT, KAROO }

    /**
     * A tap on a start tile only opens a page; it never changes the mode. Without a device set
     * up the Companion tile goes straight to "Connect Homewind".
     */
    fun tileOpens(companionTile: Boolean, deviceSetUp: Boolean): Page = when {
        !companionTile -> Page.KAROO
        deviceSetUp -> Page.COMPANION
        else -> Page.CONNECT
    }

    /** The page of the mode that is not active shows "Use this mode". */
    fun showsUseThisMode(page: Page, karooModeActive: Boolean): Boolean = when (page) {
        Page.KAROO -> !karooModeActive
        Page.COMPANION, Page.CONNECT -> karooModeActive
    }

    /** The mode after "Use this mode" on [page]: true = Homewind Karoo. The only way the mode changes. */
    fun modeAfterUse(page: Page): Boolean = page == Page.KAROO

    enum class Tone { GOOD, NORMAL, WARN, MUTED }

    /** What the Karoo page knows about the engine; [fans] = fans switched on in the setup. */
    data class KarooNow(
        val active: Boolean,
        val demo: Boolean = false,
        val engine: Boolean = false,
        val link: Link = Link.IDLE,
        val fans: Int = 0,
        val lost: Int = 0,
        val switchOn: Boolean = true,
        val riding: Boolean = false,
        val controlling: Boolean = false,
        val pct: Int = 0,
        val heartRate: Int? = null,
    )

    /** One line under the title of the "Homewind Karoo" page. */
    fun karooStatus(n: KarooNow): Pair<String, Tone> = when {
        !n.active -> "Not in use" to Tone.MUTED
        n.demo -> "Demo mode is on" to Tone.WARN
        n.fans == 0 || n.link == Link.NO_FANS -> "No fans set up" to Tone.WARN
        !n.engine -> "Starting…" to Tone.MUTED
        n.link == Link.WIFI_OFF -> "Wi-Fi off" to Tone.WARN
        !n.switchOn -> "Fans switched off" to Tone.WARN
        !n.riding || !n.controlling -> "Ready – starts with your ride" to Tone.NORMAL
        n.lost >= n.fans -> "Fans not reachable" to Tone.WARN
        n.heartRate == null -> "No HR" to Tone.WARN
        else -> "Controlling fans · ${n.pct} %" + (if (n.lost > 0) " · ${n.lost} not reachable" else "") to (if (n.lost > 0) Tone.WARN else Tone.GOOD)
    }

    /** State of one fan in the list of the Karoo page. */
    fun fanStatus(enabled: Boolean, engine: Boolean, dot: FanDot?): Pair<String, Tone> = when {
        !enabled -> "Switched off in setup" to Tone.MUTED
        !engine || dot == null || dot == FanDot.EMPTY -> "Not checked yet" to Tone.MUTED
        dot == FanDot.ERROR -> "Not reachable" to Tone.WARN
        dot == FanDot.ON -> "Running" to Tone.GOOD
        else -> "Off" to Tone.NORMAL
    }

    /**
     * Why a Homewind Companion would refuse Hybrid, from its state (firmware
     * `hybridBlockReason`): no HR sensor, no power sensor or trainer, HR range under 30 bpm.
     */
    fun companionHybridBlock(hw: HomewindState): HybridBlock {
        val sensors = hw.sensors
        val min = hw.hrMin
        val max = hw.hrMax
        return when {
            sensors != null && sensors.none { it.type == SensorType.HR } -> HybridBlock.NO_HR_SENSOR
            sensors != null && sensors.none { it.type == SensorType.PWR } && hw.trainer == null -> HybridBlock.NO_POWER_SOURCE
            min != null && max != null && !HrRange(min, max).hybridSpanOk -> HybridBlock.HR_SPAN_TOO_SMALL
            else -> HybridBlock.NONE
        }
    }
}

/** POST to a Homewind Companion: (status, body), or null when it does not answer. */
fun interface HwPost {
    fun post(path: String, query: List<Pair<String, String>>): Pair<Int, String>?
}

/** Result of a change sent to the Homewind Companion. Nothing is assumed locally: the page shows what the device reports. */
sealed class SetResult {
    /** The device took it. [range]: the HR range it answered with. */
    data class Ok(val range: HrRange? = null, val note: String = "") : SetResult()

    data class Failed(val message: String) : SetResult()
}

/**
 * Mode, cool-down, HR range and FTP of a Homewind Companion, set from the Karoo through the
 * device's existing API (`fanmode/set`, `heartrate/setmin`, `heartrate/setmax`).
 */
class CompanionSettings(private val http: HwPost) {

    fun setMode(mode: FanMode): SetResult = fanMode("mode" to mode.api)

    fun setCooldown(cooldown: Int): SetResult =
        if (FanConst.cooldownValid(cooldown)) fanMode("cooldown" to cooldown.toString()) else SetResult.Failed("Invalid cool-down")

    /** FTP in W; the device takes 100..500. */
    fun setFtp(ftp: Int): SetResult = fanMode("ftp" to ftp.coerceIn(FanConst.FTP_MIN_W, FanConst.FTP_MAX_W).toString())

    private fun fanMode(param: Pair<String, String>): SetResult = result(http.post(ModeCycle.SET_MODE, listOf(param))) { SetResult.Ok() }

    /**
     * Sets both ends. The device clamps each call against the other end (gap 10), so the order
     * matters: when the range moves up, max goes first. [current] unknown: max, min, max.
     */
    fun setRange(target: HrRange, current: HrRange?): SetResult {
        if (!HrRange.valid(target.min, target.max)) return SetResult.Failed("Invalid heart rate range")
        val max = HrStep.SET_MAX to target.max
        val min = HrStep.SET_MIN to target.min
        val calls = when {
            current == null -> listOf(max, min, max)
            target.max >= current.max -> listOf(max, min)
            else -> listOf(min, max)
        }.filter { (path, value) ->
            // A value that is already there needs no call.
            current == null || value != (if (path == HrStep.SET_MAX) current.max else current.min)
        }
        var last: HrRange? = current
        for ((path, value) in calls) {
            val r = result(http.post(path, listOf("value" to value.toString()))) { body ->
                val p = HrStep.parseRange(body) ?: return@result SetResult.Failed("Unexpected answer from the device")
                SetResult.Ok(HrRange(p.first, p.second))
            }
            if (r !is SetResult.Ok) return r
            last = r.range
        }
        return if (last == target) SetResult.Ok(last) else SetResult.Failed("Device keeps ${last?.min}–${last?.max} bpm")
    }

    /**
     * "Use from Karoo" for the heart rate range: start of zone 2 to end of zone 4 of the Karoo
     * profile (fallbacks and clamps as in [HrRange.fromZones]), copied into the device once.
     */
    fun hrFromKaroo(zones: List<Pair<Int, Int>>?, current: HrRange?): SetResult {
        if (zones == null) return SetResult.Failed(NO_PROFILE)
        val range = HrRange.fromZones(zones)
        return when (val r = setRange(range, current)) {
            is SetResult.Ok -> SetResult.Ok(r.range, "Copied to the device: ${range.min}–${range.max} bpm")
            is SetResult.Failed -> r
        }
    }

    /** "Use from Karoo" for FTP: the profile's FTP (100..500 W), copied into the device once. */
    fun ftpFromKaroo(profileFtp: Int?, profileRead: Boolean = true): SetResult {
        if (!profileRead) return SetResult.Failed(NO_PROFILE)
        val ftp = FanModeRules.ftpUsed(profileFtp) ?: return SetResult.Failed("No FTP in your Karoo profile")
        return when (val r = setFtp(ftp)) {
            is SetResult.Ok -> SetResult.Ok(note = "Copied to the device: $ftp W")
            is SetResult.Failed -> r
        }
    }

    private inline fun result(r: Pair<Int, String>?, ok: (String) -> SetResult): SetResult = when {
        r == null -> SetResult.Failed(OFFLINE)
        r.first in 200..299 -> ok(r.second)
        else -> SetResult.Failed(reason(r.first, r.second))
    }

    companion object {
        const val OFFLINE = "Device not reachable. Nothing changed."
        const val NO_PROFILE = "Karoo profile not read yet"

        /** Text for a refusal of the device. */
        fun reason(status: Int, body: String): String = when {
            "no_hr_sensor" in body -> "Hybrid needs a heart rate sensor on the device"
            "no_power_source" in body -> "Hybrid needs a power sensor or trainer on the device"
            "hr_span_too_small" in body -> "Hybrid needs an HR range of 30 bpm or more"
            status == 409 || status == 503 -> "Device is busy (update or maintenance). Try again."
            status == 403 || status == 404 -> "Needs newer Homewind firmware"
            else -> "Device refused (HTTP $status)"
        }
    }
}

/**
 * Runs changes one after the other on [runner] and keeps, per [submit] key, only the newest one
 * that has not started yet: quick taps while a request is on its way end in one more request
 * with the last value, none is lost and none is sent twice. [busy] is true from a submit until
 * everything has run; a runner that refuses or loses the work cannot leave it stuck ([reset]).
 */
class LatestQueue(private val runner: (() -> Unit) -> Unit) {
    private val lock = Any()
    private val waiting = LinkedHashMap<String, () -> Unit>()
    private var running = false

    /** Counts runs, so a drain that was cut off ([reset]) does not go on. */
    private var generation = 0

    val busy: Boolean get() = synchronized(lock) { running || waiting.isNotEmpty() }

    fun submit(key: String, action: () -> Unit) {
        val gen = synchronized(lock) {
            waiting[key] = action
            if (running) return
            running = true
            generation
        }
        try {
            runner { drain(gen) }
        } catch (e: Exception) {
            reset()
        }
    }

    private fun drain(gen: Int) {
        while (true) {
            val next = synchronized(lock) {
                if (gen != generation) return
                val key = waiting.keys.firstOrNull()
                if (key == null) {
                    running = false
                    return
                }
                waiting.remove(key)
            } ?: return
            try {
                next()
            } catch (e: Exception) {
                // one failed change must not stop the ones after it
            }
        }
    }

    /** Drops what has not started and is no longer busy (the page went away, the runner was stopped). */
    fun reset() {
        synchronized(lock) {
            waiting.clear()
            running = false
            generation++
        }
    }
}
