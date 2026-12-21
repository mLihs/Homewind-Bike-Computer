package io.homewind.karoo

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.ForegroundColorSpan
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import io.homewind.karoo.core.SettingsRules
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.light.setup.FanStore
import io.homewind.karoo.net.HomewindHttp
import io.homewind.karoo.net.WifiWatcher
import io.homewind.karoo.shift.CompanionProtocol
import io.homewind.karoo.shift.ShiftRuntime
import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.SteerDir
import io.homewind.karoo.shift.SteerRuntime
import io.homewind.karoo.ui.Info
import io.homewind.karoo.ui.ViewKit
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Start screen "Homewind": two tiles, one per mode, each with a status badge. A tap opens the
 * mode's page; the mode in use is framed green and changes only with "Use this mode" on a page.
 * Below: Virtual Ride Control (Virtual Shifting, ride app, Steering) on a grey card, then Diagnosis & Demo.
 * Plain views, no extra UI libraries.
 */
class SettingsActivity : Activity() {
    private val kit by lazy { ViewKit(this) }
    private lateinit var scroll: ScrollView
    private lateinit var tiles: LinearLayout
    private lateinit var diag: TextView
    private lateinit var deviceDiagnosis: LinearLayout
    private lateinit var shiftStatus: TextView
    private lateinit var shiftDetail: TextView
    private lateinit var zwiftHint: TextView
    private lateinit var rideApps: RadioGroup
    private var steerStatus: TextView? = null
    private lateinit var demoBanner: TextView
    private var liveTestRunning = false
    private var liveTick: Runnable? = null
    private var shiftTick: Runnable? = null
    private var tilesShown: Any? = null
    private var deviceState = State.NONE
    private var checking = false

    /** Fans set up for Homewind Karoo (for the tile badge); read when the screen comes to the front. */
    private var karooFans = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = kit.root()
        root.addView(kit.infoRow("Homewind", Info.START, size = 20f, top = 0))

        // Demo mode on: say so at the very top, the fields do not show Homewind then.
        demoBanner = kit.banner("DEMO MODE ON · no fans are controlled")
        root.addView(demoBanner, kit.block(4))
        showDemoBanner()

        tiles = kit.column()
        root.addView(tiles)

        // Virtual Ride Control (both modes): its own section on a light grey card.
        val ride = kit.section()
        root.addView(ride, kit.block(16))
        ride.addView(kit.infoRow("Virtual Ride Control", Info.RIDE_CONTROL, top = 0))
        ride.addView(switch("Virtual Shifting (direct)", Prefs.virtualShifting(this).value) { Prefs.setVirtualShifting(this, it) }, kit.block(4))
        // Which app the Karoo shifts and steers in: OpenBikeControl apps (MyWhoosh ...) or Zwift.
        // The ride app choice is for the Karoo's own server (Homewind Karoo mode); in Companion mode
        // the app is set on Homewind.
        rideApps = rideAppChoice()
        ride.addView(rideApps, kit.block(4))
        // Zwift: how it shows up and the steps after every Zwift start (shown while Zwift is chosen).
        zwiftHint = kit.text("", 13f, color = MUTED).apply { text = zwiftSteps() }
        ride.addView(zwiftHint, kit.block(2))
        // Off (default): only during a recorded ride. On: also without recording (ride app records).
        ride.addView(switch("Control without recording (indoor)", Prefs.controlWithoutRecording(this).value, small = true) {
            Prefs.setControlWithoutRecording(this, it)
        }, kit.block(4))
        shiftStatus = kit.badge()
        ride.addView(shiftStatus, kit.badgeBlock(10))
        shiftDetail = kit.text("", 13f, color = MUTED)
        ride.addView(shiftDetail, kit.block(4))
        // Steering with the Karoo (beta): bar angle → steer keys in the connected app.
        if (SteerRuntime.available(this)) {
            ride.addView(switch("Steering with the Karoo", Prefs.steering(this).value) { Prefs.setSteering(this, it) }, kit.block(12))
            steerStatus = kit.badge()
            ride.addView(steerStatus, kit.badgeBlock(8))
            ride.addView(kit.button("Set straight") { SteerRuntime.setStraight() }, kit.block(6))
        }

        // Diagnosis & Demo stay low on the page.
        root.addView(kit.infoRow("Diagnosis & Demo", Info.DIAGNOSIS))
        root.addView(
            switch("Demo mode (simulated Zwift ride)", Prefs.demoMode(this).value) { on ->
                Prefs.setDemoMode(this, on)
                HomewindRuntime.reconnect() // switch the fields between simulation and Homewind
                showDemoBanner()
            },
            kit.block(4),
        )
        // Live view of the same connection the data fields use (Homewind Companion only).
        deviceDiagnosis = kit.column()
        root.addView(deviceDiagnosis)
        deviceDiagnosis.addView(kit.button("Live test (12 s)") { liveTest() }, kit.block(12))
        diag = kit.text("", 14f)
        deviceDiagnosis.addView(diag)
        root.addView(switch("Shift log to file (diagnosis)", Prefs.shiftLogToFile(this).value, small = true) { Prefs.setShiftLogToFile(this, it) }, kit.block(4))

        scroll = ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(root) }
        setContentView(scroll)
        showTiles()
    }

    /** "Shows up in Zwift as **Homewind Karoo XXXX**." plus the steps after every Zwift start. */
    private fun zwiftSteps(): CharSequence {
        val name = ShiftRuntime.zwiftName(this)
        return SpannableStringBuilder("Shows up in Zwift as ").apply {
            val start = length
            append(name)
            setSpan(StyleSpan(Typeface.BOLD), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(Color.WHITE), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append(". After every Zwift start: pick it as trainer, then under Controls, then your normal trainer again.")
        }
    }

    private fun rideAppChoice() = RadioGroup(this).apply {
        orientation = RadioGroup.VERTICAL
        val options = listOf(
            Prefs.RideApp.OBC to "MyWhoosh and other OpenBikeControl apps",
            Prefs.RideApp.ZWIFT to "Zwift",
        )
        val current = Prefs.rideApp(this@SettingsActivity).value
        for ((app, label) in options) {
            addView(RadioButton(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = label
                textSize = 16f
                setTextColor(Color.WHITE)
                minHeight = kit.dp(48)
                isChecked = app == current
                setOnCheckedChangeListener { _, on -> if (on) Prefs.setRideApp(this@SettingsActivity, app) }
            })
        }
    }

    private fun switch(label: String, checked: Boolean, small: Boolean = false, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        textSize = if (small) 14f else 17f
        setTextColor(if (small) ViewKit.MUTED else Color.WHITE)
        minHeight = kit.dp(56)
        isChecked = checked
        setOnCheckedChangeListener { _, on -> onChange(on) }
    }

    // ---- The two modes ---------------------------------------------------------------------

    private enum class State { NONE, CHECKING, OK, FAIL }

    /** Badge of the Companion tile: is the saved device reachable? */
    private fun companionBadge(): Pair<String, Int> = when (deviceState) {
        State.OK -> "Connected" to ViewKit.GREEN
        State.FAIL -> (if (WifiWatcher.up.value) "Not reachable" else "Wi-Fi off") to ViewKit.ORANGE
        State.CHECKING -> "Checking…" to ViewKit.BADGE_GREY
        State.NONE -> "Not set up" to ViewKit.BADGE_GREY
    }

    /** Badge of the Karoo tile. */
    private fun karooBadge(): Pair<String, Int> = when {
        karooFans == 0 -> "No fans set up" to ViewKit.BADGE_GREY
        Prefs.lightMode(this).value && LightRuntime.controlling -> "Controlling fans" to ViewKit.GREEN
        else -> "Ready" to Color.WHITE
    }

    /** Redraws the tiles when the mode in use or a badge changed. */
    private fun showTiles() {
        val karoo = Prefs.lightMode(this).value
        val key = listOf(karoo, companionBadge(), karooBadge())
        if (key == tilesShown) return
        tilesShown = key
        tiles.removeAllViews()
        tiles.addView(
            kit.tile(ModePage.COMPANION, "", companionBadge(), !karoo) { open(companionTile = true) },
            kit.block(6),
        )
        tiles.addView(
            kit.tile(ModePage.KAROO, "", karooBadge(), karoo) { open(companionTile = false) },
            kit.block(8),
        )
        deviceDiagnosis.visibility = if (karoo) View.GONE else View.VISIBLE
    }

    /** A tile only opens its page; the mode changes with "Use this mode" there. */
    private fun open(companionTile: Boolean) {
        when (SettingsRules.tileOpens(companionTile, deviceSetUp = Prefs.host(this) != null)) {
            SettingsRules.Page.KAROO -> startActivity(Intent(this, KarooActivity::class.java))
            SettingsRules.Page.COMPANION -> startActivity(Intent(this, CompanionActivity::class.java))
            SettingsRules.Page.CONNECT -> startActivity(Intent(this, ConnectActivity::class.java).putExtra(ConnectActivity.EXTRA_OPEN_PAGE, true))
        }
    }

    /** Asks the saved device once, for the tile badge. */
    private fun checkSaved() {
        val host = Prefs.host(this)
        if (host == null) {
            deviceState = State.NONE
            showTiles()
            return
        }
        if (checking) return
        checking = true
        if (deviceState != State.OK) deviceState = State.CHECKING
        showTiles()
        thread {
            val (info, _) = HomewindHttp.testConnection(host)
            runOnUiThread {
                checking = false
                if (isDestroyed) return@runOnUiThread
                deviceState = if (info != null) State.OK else State.FAIL
                if (info != null && info.hostname != null && info.hostname != Prefs.name(this)) Prefs.save(this, host, info.hostname)
                showTiles()
            }
        }
    }

    private fun showDemoBanner() {
        demoBanner.visibility = if (Prefs.demoMode(this).value) View.VISIBLE else View.GONE
    }

    /**
     * Opens the same connection the data fields use and shows what arrives, or why
     * it fails. Reads /api/v1/state; only older firmware takes a WebSocket slot for 12 s.
     */
    private fun liveTest() {
        if (Prefs.host(this) == null) {
            diag.text = "Set up a Homewind Companion first."
            return
        }
        if (liveTestRunning) return
        liveTestRunning = true
        HomewindRuntime.acquire(this, LIVE_TEST)
        val start = System.currentTimeMillis()
        val tick = object : Runnable {
            override fun run() {
                val seconds = (System.currentTimeMillis() - start) / 1000
                val done = seconds >= 12
                diag.text = describe(HomewindRuntime.field.value) + if (done) "\nTest finished." else "\n($seconds s)"
                if (done) {
                    HomewindRuntime.release(LIVE_TEST)
                    liveTestRunning = false
                } else {
                    diag.postDelayed(this, 500)
                }
            }
        }
        liveTick = tick
        diag.post(tick)
    }

    private fun describe(s: HomewindRuntime.FieldState): String {
        val hw = s.hw
        return buildString {
            append("Connection: ").append(s.link)
            append(" · ").append(
                when (s.api) {
                    HomewindRuntime.Api.STATE -> "state API"
                    HomewindRuntime.Api.WEBSOCKET -> "WebSocket"
                    HomewindRuntime.Api.UNKNOWN -> "probing"
                },
            )
            s.error?.let { append("\nLast error: ").append(it) }
            append("\nMode: ").append(hw.mode?.label ?: "–")
            hw.effective?.takeIf { it != hw.mode }?.let { append(" (runs as ").append(it.label).append(")") }
            append("\nFan: ").append(if (hw.hasFanControl) "${hw.shownPct} %" else "–")
            append("\nHR range: ").append(if (hw.hrMin != null) "${hw.hrMin}–${hw.hrMax}" else "–")
            append("\nFans: ").append(if (hw.fansKnown) hw.fans.joinToString(" ") { it.name.lowercase() } else "–")
        }
    }

    // The start screen keeps direct mode running while it is open (switch on), so the app can connect here.
    override fun onStart() {
        super.onStart()
        HomewindRuntime.attach(this)
        ShiftRuntime.attach(this)
        SteerRuntime.attach(this)
        ShiftRuntime.acquire(ShiftRuntime.SETTINGS)
        karooFans = FanStore.fanCount(this)
        tilesShown = null
        checkSaved()
        val tick = object : Runnable {
            override fun run() {
                showTiles()
                showShiftStatus()
                shiftStatus.postDelayed(this, if (Prefs.steering(this@SettingsActivity).value) 250 else 1_000)
            }
        }
        shiftTick = tick
        shiftStatus.post(tick)
    }

    override fun onStop() {
        shiftTick?.let { shiftStatus.removeCallbacks(it) }
        shiftTick = null
        ShiftRuntime.release(ShiftRuntime.SETTINGS)
        super.onStop()
    }

    private fun showShiftStatus() {
        val s = ShiftRuntime.state.value
        val port = ShiftRuntime.port()
        val viaHomewind = ShiftRuntime.route.value == ShiftRuntime.Route.HOMEWIND
        val zwift = !viaHomewind && Prefs.rideApp(this).value == Prefs.RideApp.ZWIFT
        val info = if (viaHomewind) ShiftRuntime.companionInfo() else null
        val app = when (info?.proto) { "zwift" -> "Zwift"; "obc" -> "MyWhoosh"; else -> "the app" }
        // Badge as on the start tiles; the how-to goes in the muted line below.
        val companion = !Prefs.lightMode(this).value
        val (label, color, detail) = if (companion && !viaHomewind) {
            Triple("Off", ViewKit.BADGE_GREY, "Connect a Homewind first, or use Homewind Karoo mode to shift and steer without one.")
        } else if (viaHomewind) when {
            // Companion: Homewind is the controller, the Karoo sends to it.
            s.kind == RideState.Kind.OFF && !Prefs.virtualShifting(this).value -> Triple("Off", ViewKit.BADGE_GREY, "")
            ShiftRuntime.homewindWithoutFeature -> Triple("Needs a Homewind update", ORANGE, "Your Homewind has no Virtual Ride Control yet. Update Homewind, then shift and steer through it.")
            info != null && info.rc == CompanionProtocol.Rc.OFF -> Triple("Off on Homewind", ViewKit.BADGE_GREY, "Turn on Virtual Ride Control on Homewind.")
            !ShiftRuntime.homewindReachable && s.kind != RideState.Kind.NO_WIFI -> Triple("Homewind not reachable", ORANGE, "Through Homewind.")
            info != null && !info.karooInput -> Triple("Homewind uses its Touch", ViewKit.BADGE_GREY, "Set the input to Karoo on Homewind to shift from here.")
            s.kind == RideState.Kind.OFF -> Triple("Off", ViewKit.BADGE_GREY, "Through Homewind.")
            s.kind == RideState.Kind.NO_WIFI && info?.rc == CompanionProtocol.Rc.NOWIFI -> Triple("Homewind: no Wi-Fi", ORANGE, "Through Homewind.")
            s.kind == RideState.Kind.NO_WIFI -> Triple("Wi-Fi off", ORANGE, "Turn Wi-Fi on to connect.")
            s.kind == RideState.Kind.APP -> Triple("Connected: ${s.text}", GREEN, "Through Homewind.")
            s.kind == RideState.Kind.LOST -> Triple("Connection lost", ORANGE, "Reconnect $app to Homewind.")
            info == null || !info.sess -> Triple("Connecting to Homewind", ViewKit.BADGE_GREY, "Through Homewind.")
            else -> Triple("Waiting for $app", ViewKit.BADGE_GREY, "Through Homewind: connect $app to Homewind.")
        } else when (s.kind) {
            RideState.Kind.OFF -> Triple("Off", ViewKit.BADGE_GREY, "")
            RideState.Kind.NO_WIFI -> Triple("Wi-Fi off", ORANGE, "Turn Wi-Fi on to connect.")
            RideState.Kind.WAITING ->
                if (zwift) {
                    Triple("Waiting for Zwift", ViewKit.BADGE_GREY, "") // the steps are under the ride app choice
                } else {
                    Triple(
                        "Waiting for the app", ViewKit.BADGE_GREY,
                        "Controller \"Homewind Karoo\"" + (if (port > 0) ", port $port" else ""),
                    )
                }
            RideState.Kind.APP -> Triple("Connected: ${s.text}", GREEN, "")
            RideState.Kind.LOST -> Triple("Connection lost", ORANGE, "Reconnect in the app.")
        }
        kit.setBadge(shiftStatus, label, color)
        zwiftHint.visibility = if (zwift) View.VISIBLE else View.GONE
        rideApps.visibility = if (companion) View.GONE else View.VISIBLE
        shiftDetail.text = detail
        shiftDetail.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
        showSteerStatus()
    }

    private fun showSteerStatus() {
        val view = steerStatus ?: return
        val st = SteerRuntime.status.value
        val (label, color) = when {
            !Prefs.steering(this).value -> "Steering off" to ViewKit.BADGE_GREY
            !Prefs.virtualShifting(this).value -> "Steering needs Virtual Shifting" to ORANGE
            !st.running -> "Steering waits for a connected app" to ViewKit.BADGE_GREY
            else -> {
                val a = st.angle.roundToInt()
                val key = when (st.dir) { SteerDir.LEFT -> "  ◀ LEFT"; SteerDir.RIGHT -> "  RIGHT ▶"; SteerDir.NONE -> "" }
                "Steering ${if (a > 0) "+" else ""}$a°$key" to GREEN
            }
        }
        kit.setBadge(view, label, color)
    }

    override fun onDestroy() {
        if (liveTestRunning) HomewindRuntime.release(LIVE_TEST)
        liveTick?.let { diag.removeCallbacks(it) }
        super.onDestroy()
    }

    companion object {
        private const val LIVE_TEST = "settings-live-test"
        private const val ORANGE = ViewKit.ORANGE
        private const val GREEN = ViewKit.GREEN
        private const val MUTED = ViewKit.MUTED
    }
}
