package io.homewind.karoo

import android.content.Context
import io.homewind.karoo.core.CompanionSettings
import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.HomewindState
import io.homewind.karoo.core.HwPost
import io.homewind.karoo.core.LatestQueue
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

    /** A change is on its way to the device. */
    fun busy(): Boolean

    /** Values are shown but cannot be changed here (Companion page while Homewind Karoo is in use). */
    fun readOnly(): Boolean = false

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
            runsAs = when {
                s.mode != FanMode.HYBRID -> s.mode
                hybrid != HybridBlock.NONE -> FanMode.SMART
                // In a ride: what the engine really runs (Smart while the power meter does not deliver).
                else -> HomewindRuntime.field.value.takeIf { it.light && LightRuntime.riding }?.hw?.effective ?: s.mode
            },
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

    /** Cool-down the device confirmed in this session; its state API does not report the value. */
    @Volatile private var cooldownSet: Int? = null

    // What is being sent right now. The page shows it with "Sending…", so several quick taps on
    // + or − add up; when the request is done the page is back to what the device reports.
    @Volatile private var sendingRange: HrRange? = null
    @Volatile private var sendingFtp: Int? = null

    /** The device answered the last poll. */
    val reachable: Boolean get() = hw != null

    /** Why there are no values, or "" when the device answers. */
    val problem: String get() = if (hw != null) "" else why

    override val companion = true

    /** While Homewind Karoo is in use the device is only shown: "Use this mode" comes first. */
    override fun readOnly() = Prefs.lightMode(app).value

    override fun values(): SettingsPort.Values? {
        val s = hw ?: return null
        val mode = s.mode ?: return null
        val min = s.hrMin ?: return null
        val max = s.hrMax ?: return null
        val range = sendingRange ?: HrRange(min, max)
        val ftp = sendingFtp ?: s.ftpW?.takeIf { it > 0 }
        val profile = LightRuntime.profile.value
        return SettingsPort.Values(
            mode = mode,
            runsAs = s.effective ?: mode,
            cooldown = s.cooldown ?: cooldownSet,
            range = range,
            ftp = ftp,
            hybrid = SettingsRules.companionHybridBlock(s),
            hrFromKaroo = profile != null && HrRange.fromZones(profile.hrZones) == range,
            ftpFromKaroo = profile != null && FanModeRules.ftpUsed(profile.ftp) != null && FanModeRules.ftpUsed(profile.ftp) == ftp,
        )
    }

    override fun unknown() = why
    override fun message() = if (writes.busy) "Sending…" to false else note
    override fun busy() = writes.busy

    override fun start() {
        HomewindRuntime.attach(app) // Wi-Fi state for the error texts
        if (io != null) return
        note = null
        io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "homewind-companion-settings").apply { isDaemon = true } }
            .also { it.scheduleWithFixedDelay({ runCatching { poll() } }, 0, POLL_MS, TimeUnit.MILLISECONDS) }
    }

    /** Ends the polling. A change that is on its way is still sent: writes run on their own thread. */
    override fun stop() {
        io?.shutdownNow()
        io = null
    }

    /** One at a time (polling thread and writer thread): a slower, older read can never replace a newer one. */
    @Synchronized
    private fun poll() {
        val host = Prefs.host(app)
        if (host == null) {
            hw = null
            why = "No device set up. Tap Set up Homewind."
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

    /**
     * Sends one change, then reads the state again, so the page shows what the device really has.
     * Changes run one after the other; of several to the same thing ([key]) that wait, only the
     * newest is sent.
     */
    private fun send(key: String, after: () -> Unit = {}, action: (CompanionSettings) -> SetResult) {
        if (readOnly()) return
        writes.submit(key) {
            try {
                // Checked again when its turn comes: after "Use this mode" on the Karoo page nothing goes to the device.
                if (readOnly()) return@submit
                val host = Prefs.host(app)
                val result = if (host == null) SetResult.Failed("No device set up") else action(CompanionSettings(HwPost { path, query -> HomewindHttp.post(host, path, *query.toTypedArray()) }))
                note = when (result) {
                    is SetResult.Ok -> result.note.takeIf { it.isNotEmpty() }?.let { it to false }
                    is SetResult.Failed -> result.message to true
                }
                poll()
                HomewindRuntime.refreshSoon() // the ride fields follow without waiting for their next poll
            } catch (e: Exception) {
                note = "Change failed" to true
            } finally {
                after() // the device was read again (or the change did not go out)
            }
        }
    }

    private fun current(): HrRange? = hw?.let { s -> if (s.hrMin != null && s.hrMax != null) HrRange(s.hrMin, s.hrMax) else null }

    override fun setMode(mode: FanMode) = send("mode") { it.setMode(mode) }

    override fun setCooldown(cooldown: Int) = send("cooldown") { c -> c.setCooldown(cooldown).also { if (it is SetResult.Ok) cooldownSet = cooldown } }

    override fun setRange(range: HrRange) {
        if (readOnly()) return
        // The value stays up until the change of this very tap is through; a newer tap (also back to
        // the same value) replaces this change in the queue and clears after its own.
        val tap = taps.incrementAndGet()
        rangeTap = tap
        sendingRange = range
        send("range", after = { if (rangeTap == tap) sendingRange = null }) { c -> c.setRange(range, current()) }
    }

    override fun setFtp(ftp: Int) {
        if (readOnly()) return
        val tap = taps.incrementAndGet()
        ftpTap = tap
        sendingFtp = ftp
        send("ftp", after = { if (ftpTap == tap) sendingFtp = null }) { c -> c.setFtp(ftp) }
    }

    private val taps = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var rangeTap = 0
    @Volatile private var ftpTap = 0

    /** "Use from Karoo" replaces a waiting manual value: that one is no longer shown as on its way. */
    private fun dropSending(range: Boolean) {
        val tap = taps.incrementAndGet()
        if (range) {
            rangeTap = tap
            sendingRange = null
        } else {
            ftpTap = tap
            sendingFtp = null
        }
    }

    override fun hrFromKaroo() {
        dropSending(range = true)
        send("range") { it.hrFromKaroo(LightRuntime.profile.value?.hrZones, current()) }
    }

    override fun ftpFromKaroo() {
        dropSending(range = false)
        send("ftp") { c ->
            val p = LightRuntime.profile.value
            c.ftpFromKaroo(p?.ftp, profileRead = p != null)
        }
    }

    /** One thread for the writes of all pages; it is never stopped, so closing a page loses no change. */
    private val writes = LatestQueue { work -> WRITER.execute { work() } }

    private companion object {
        val WRITER: java.util.concurrent.ExecutorService =
            Executors.newSingleThreadExecutor { r -> Thread(r, "homewind-companion-write").apply { isDaemon = true } }
        const val POLL_MS = 2_000L
    }
}
