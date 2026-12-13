package io.homewind.karoo

import android.content.Context
import io.homewind.karoo.core.CompanionSettings
import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.HomewindState
import io.homewind.karoo.core.HwPost
import io.homewind.karoo.core.NetError
import io.homewind.karoo.core.SetResult
import io.homewind.karoo.core.SettingsRules
import io.homewind.karoo.core.StateParser
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.light.RiderProfile
import io.homewind.karoo.light.logic.FanConst
import io.homewind.karoo.light.logic.FanModeRules
import io.homewind.karoo.light.logic.HrRange
import io.homewind.karoo.light.logic.HybridBlock
import io.homewind.karoo.net.HomewindHttp
import io.homewind.karoo.net.WifiWatcher
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Mode, cool-down, heart rate range and FTP as the settings pages show and change them.
 * Two sources: this Karoo ([KarooPort], stored here) and a Homewind Companion
 * ([CompanionPort], read from and written to the device).
 */
interface SettingsPort {
    data class Values(
        val mode: FanMode,
        /** What really runs (Hybrid without its preconditions runs as Smart). */
        val runsAs: FanMode,
        /** Null: not reported (Companion with the state API). */
        val cooldown: Int?,
        val range: HrRange,
        /** FTP in use; null = none. */
        val ftp: Int?,
        val hybrid: HybridBlock,
        /** The range equals what "Use from Karoo" gives. */
        val hrFromKaroo: Boolean,
        val ftpFromKaroo: Boolean,
    )

    /** True: values live on a Homewind Companion; "Use from Karoo" copies into the device once. */
    val companion: Boolean

    /** Null while the values are not known; [unknown] says why. */
    fun values(): Values?

    fun unknown(): String

    /** Result of the last action: text, and whether it is an error. */
    fun message(): Pair<String, Boolean>?

    /** A change is on its way to the device; further taps wait. */
    fun busy(): Boolean

    fun profile(): RiderProfile? = LightRuntime.profile.value

    fun setMode(mode: FanMode)
    fun setCooldown(cooldown: Int)
    fun setRange(range: HrRange)
    fun setFtp(ftp: Int)
    fun hrFromKaroo()
    fun ftpFromKaroo()
    fun start() {}
    fun stop() {}
}

/** Homewind Karoo: the settings are stored on this Karoo and the running engine follows at once. */
class KarooPort(context: Context) : SettingsPort {
    private val app = context.applicationContext
    private var note: Pair<String, Boolean>? = null

    override val companion = false

    override fun values(): SettingsPort.Values {
        val s = LightRuntime.settings(app)
        val hybrid = LightRuntime.hybridBlock(app)
        val profile = LightRuntime.profile.value
        return SettingsPort.Values(
            mode = s.mode,
            runsAs = if (s.mode == FanMode.HYBRID && hybrid != HybridBlock.NONE) FanMode.SMART else s.mode,
            cooldown = s.cooldown,
            range = s.range,
            ftp = FanModeRules.ftpUsed(s.ftpW),
            hybrid = hybrid,
            hrFromKaroo = Prefs.lightRange(app).value == null || (profile != null && HrRange.fromZones(profile.hrZones) == s.range),
            ftpFromKaroo = Prefs.lightFtp(app).value == 0,
        )
    }

    override fun unknown() = ""
    override fun message() = note
    override fun busy() = false

    override fun setMode(mode: FanMode) {
        // Hybrid stays unselected while it is blocked; the page shows the reason.
        if (mode == FanMode.HYBRID && LightRuntime.hybridBlock(app) != HybridBlock.NONE) return
        Prefs.setLightFanMode(app, mode)
    }

    override fun setCooldown(cooldown: Int) = Prefs.setLightCooldown(app, cooldown)

    override fun setRange(range: HrRange) {
        note = null
        Prefs.setLightRange(app, range)
    }

    override fun setFtp(ftp: Int) = Prefs.setLightFtp(app, ftp.coerceIn(FanConst.FTP_MIN_W, FanConst.FTP_MAX_W))

    override fun hrFromKaroo() {
        note = if (LightRuntime.rangeFromProfile(app)) {
            val r = LightRuntime.settings(app).range
            "Taken from your Karoo profile: ${r.min}–${r.max} bpm" to false
        } else {
            CompanionSettings.NO_PROFILE to true
        }
    }

    /** FTP follows the Karoo profile again. */
    override fun ftpFromKaroo() = Prefs.setLightFtp(app, 0)
}

/**
 * Homewind Companion: the page shows what the device reports (`GET /api/v1/state`, every 2 s
 * while it is open) and sends each change to it. Nothing is kept or assumed on the Karoo: when
 * the device does not answer, the page says so and shows no values.
 */
class CompanionPort(context: Context) : SettingsPort {
    private val app = context.applicationContext
    private var io: ScheduledExecutorService? = null

    @Volatile private var hw: HomewindState? = null
    @Volatile private var why = "Checking…"
    @Volatile private var note: Pair<String, Boolean>? = null
    @Volatile private var working = false

    /** Cool-down the device confirmed in this session; its state API does not report the value. */
    @Volatile private var cooldownSet: Int? = null

    /** The device answered the last poll. */
    val reachable: Boolean get() = hw != null

    /** Why there are no values, or "" when the device answers. */
    val problem: String get() = if (hw != null) "" else why

    override val companion = true

    override fun values(): SettingsPort.Values? {
        val s = hw ?: return null
        val mode = s.mode ?: return null
        val min = s.hrMin ?: return null
        val max = s.hrMax ?: return null
        val range = HrRange(min, max)
        val profile = LightRuntime.profile.value
        return SettingsPort.Values(
            mode = mode,
            runsAs = s.effective ?: mode,
            cooldown = s.cooldown ?: cooldownSet,
            range = range,
            ftp = s.ftpW?.takeIf { it > 0 },
            hybrid = SettingsRules.companionHybridBlock(s),
            hrFromKaroo = profile != null && HrRange.fromZones(profile.hrZones) == range,
            ftpFromKaroo = profile != null && FanModeRules.ftpUsed(profile.ftp) != null && FanModeRules.ftpUsed(profile.ftp) == s.ftpW,
        )
    }

    override fun unknown() = why
    override fun message() = if (working) "Sending…" to false else note
    override fun busy() = working

    override fun start() {
        HomewindRuntime.attach(app) // Wi-Fi state for the error texts
        if (io != null) return
        io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "homewind-companion-settings").apply { isDaemon = true } }
            .also { it.scheduleWithFixedDelay({ runCatching { poll() } }, 0, POLL_MS, TimeUnit.MILLISECONDS) }
    }

    override fun stop() {
        io?.shutdownNow()
        io = null
    }

    private fun poll() {
        val host = Prefs.host(app)
        if (host == null) {
            hw = null
            why = "No device set up. Tap Setup."
            return
        }
        try {
            val (status, body) = HomewindHttp.get(host, StateParser.PATH)
            val parsed = if (status == 200) StateParser.parse(body, hw ?: HomewindState()) else null
            hw = parsed
            if (parsed == null) {
                why = when (status) {
                    503 -> NetError.busy(body).text
                    404 -> "This device needs Homewind firmware 2.3 or newer for settings on the Karoo."
                    else -> "Unexpected answer from the device (HTTP $status)."
                }
            }
        } catch (e: Exception) {
            hw = null
            why = if (!WifiWatcher.up.value) "Wi-Fi off. Turn Wi-Fi on to reach the device." else "Device not reachable. Is it on, and on the same Wi-Fi?"
        }
    }

    /** Sends one change, then reads the state again, so the page shows what the device really has. */
    private fun send(action: (CompanionSettings, String) -> SetResult) {
        val exec = io ?: return
        if (working) return
        working = true
        exec.execute {
            try {
                val host = Prefs.host(app)
                val result = if (host == null) SetResult.Failed("No device set up") else action(CompanionSettings(HwPost { path, query -> HomewindHttp.post(host, path, *query.toTypedArray()) }), host)
                note = when (result) {
                    is SetResult.Ok -> result.note.takeIf { it.isNotEmpty() }?.let { it to false }
                    is SetResult.Failed -> result.message to true
                }
                poll()
                HomewindRuntime.refreshSoon() // the ride fields follow without waiting for their next poll
            } catch (e: Exception) {
                note = "Change failed" to true
            } finally {
                working = false
            }
        }
    }

    private fun current(): HrRange? = hw?.let { s -> if (s.hrMin != null && s.hrMax != null) HrRange(s.hrMin, s.hrMax) else null }

    override fun setMode(mode: FanMode) = send { c, _ -> c.setMode(mode) }

    override fun setCooldown(cooldown: Int) = send { c, _ -> c.setCooldown(cooldown).also { if (it is SetResult.Ok) cooldownSet = cooldown } }

    override fun setRange(range: HrRange) = send { c, _ -> c.setRange(range, current()) }

    override fun setFtp(ftp: Int) = send { c, _ -> c.setFtp(ftp) }

    override fun hrFromKaroo() = send { c, _ -> c.hrFromKaroo(LightRuntime.profile.value?.hrZones, current()) }

    override fun ftpFromKaroo() = send { c, _ ->
        val p = LightRuntime.profile.value
        c.ftpFromKaroo(p?.ftp, profileRead = p != null)
    }

    private companion object {
        const val POLL_MS = 2_000L
    }
}
