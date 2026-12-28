package io.homewind.karoo

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.view.Window
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.ForegroundColorSpan
import android.graphics.Typeface
import android.view.View
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import io.homewind.karoo.core.SettingsRules
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.light.setup.FanStore
import io.homewind.karoo.net.HomewindHttp
import io.homewind.karoo.net.WifiWatcher
import io.homewind.karoo.shift.BrakeCalibration
import io.homewind.karoo.shift.BrakeLink
import io.homewind.karoo.shift.BrakeRuntime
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
 * mode's page; the mode in use is framed green. A tap on the other tile asks "Use <mode>?" (popup).
 * Virtual Ride Control is part of the tile in use, inside its green frame; below: Diagnosis & Demo.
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
    private lateinit var rideApps: LinearLayout
    private lateinit var rideAppRow: LinearLayout
    private var steerBody: View? = null
    private lateinit var ride: LinearLayout
    private lateinit var rideBody: LinearLayout
    private var steerStatus: TextView? = null
    private lateinit var brakePart: LinearLayout
    private lateinit var brakeBody: LinearLayout
    private lateinit var brakeStatus: TextView
    private lateinit var brakeHint: TextView
    private lateinit var brakeButton: TextView
    private lateinit var brakeForget: TextView
    private lateinit var brakeCalibrate: TextView
    private var fromButton = false
    private var rationaleBefore = false
    private lateinit var demoBanner: TextView
    private var useDialog: Dialog? = null
    private var liveTestRunning = false
    private var liveTick: Runnable? = null
    private var shiftTick: Runnable? = null
    private var tilesShown: Any? = null
    private var deviceState = State.NONE
    private var checking = false
    /** What the last device check was for: address and Wi-Fi state, and when. */
    private var checkedFor: Pair<String?, Boolean>? = null
    private var checkedAt = 0L
    private var steerSwitch: Switch? = null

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

        // Virtual Ride Control: part of the tile of the mode in use (showTiles puts it there).
        // Homewind Karoo: the Karoo's own OBC / Zwift server; Companion: through Homewind.
        // Layout: header with the main switch; when on: status, ride app (Karoo mode), Steering,
        // Control without recording, each part under a thin divider.
        ride = kit.column().apply { setPadding(kit.dp(12), 0, kit.dp(12), kit.dp(12)) }
        ride.addView(kit.divider(), kit.dividerBlock(0, 4))
        ride.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(kit.infoRow("Virtual Ride Control", Info.RIDE_CONTROL, size = 16f, top = 0), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                // The one main switch (Prefs.virtualShifting): shifting and, with Steering, steering.
                addView(
                    Switch(this@SettingsActivity).apply {
                        contentDescription = "Virtual Ride Control"
                        minHeight = kit.dp(48)
                        isChecked = Prefs.virtualShifting(this@SettingsActivity).value
                        setOnCheckedChangeListener { _, on ->
                            Prefs.setVirtualShifting(this@SettingsActivity, on)
                            rideBody.visibility = if (on) View.VISIBLE else View.GONE
                        }
                    },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = kit.dp(8) },
                )
            },
        )
        rideBody = kit.column()
        rideBody.visibility = if (Prefs.virtualShifting(this).value) View.VISIBLE else View.GONE
        ride.addView(rideBody)

        // Status: badge, below it what to do.
        shiftStatus = kit.badge()
        rideBody.addView(shiftStatus, kit.badgeBlock(2))
        shiftDetail = kit.text("", 13f, color = MUTED)
        rideBody.addView(shiftDetail, kit.block(4))

        // Ride app, Homewind Karoo only: which app the Karoo's own server serves (in Companion mode
        // the app is set on Homewind). Zwift: how it shows up and the steps after every Zwift start.
        zwiftHint = kit.text("", 13f, color = MUTED).apply { text = zwiftSteps() }
        rideAppRow = kit.column()
        drawRideApp()
        rideApps = kit.column().apply {
            addView(kit.divider(), kit.dividerBlock(12, 10))
            addView(kit.sectionLabel("Ride app"))
            addView(rideAppRow, kit.block(6))
            addView(zwiftHint, kit.block(2))
        }
        rideBody.addView(rideApps)

        // Steering with the Karoo: bar angle → steering in the connected app.
        if (SteerRuntime.available(this)) {
            rideBody.addView(kit.divider(), kit.dividerBlock(12, 4))
            steerSwitch = switch("Steering", Prefs.steering(this).value) {
                Prefs.setSteering(this, it)
                showSteerStatus()
            }
            rideBody.addView(steerSwitch)
            steerStatus = kit.badge()
            steerBody = kit.column().apply {
                addView(steerStatus, kit.badgeBlock(0))
                addView(kit.button("Set straight") { SteerRuntime.setStraight() }, kit.block(10))
            }
            rideBody.addView(steerBody)
        }

        // Brake sensor over Bluetooth, Homewind Karoo only (Homewind has no brake yet).
        brakePart = kit.column().apply {
            addView(kit.divider(), kit.dividerBlock(12, 4))
            addView(switch("Brake sensor (beta)", Prefs.brake(this@SettingsActivity).value) {
                Prefs.setBrake(this@SettingsActivity, it)
                if (it) askNearby()
                showBrakeStatus()
            })
            brakeStatus = kit.badge()
            brakeHint = kit.hint("")
            brakeButton = kit.button("Search again") {
                if (nearbyGranted()) BrakeRuntime.searchAgain() else {
                    fromButton = true
                    askNearby()
                }
            }
            brakeCalibrate = kit.button("Calibrate") { BrakeRuntime.calibrate() }
            brakeForget = kit.button("Forget sensor") {
                BrakeRuntime.forget(this@SettingsActivity)
                showBrakeStatus()
            }
            brakeBody = kit.column().apply {
                addView(brakeStatus, kit.badgeBlock(0))
                addView(brakeHint, kit.block(4))
                addView(brakeButton, kit.block(10))
                addView(brakeCalibrate, kit.block(10))
                addView(brakeForget, kit.block(8))
            }
            addView(brakeBody)
        }
        rideBody.addView(brakePart)

        // Off (default): only during a recorded ride. On: also without recording (ride app records).
        rideBody.addView(kit.divider(), kit.dividerBlock(12, 4))
        rideBody.addView(switch("Control without recording", Prefs.controlWithoutRecording(this).value) {
            Prefs.setControlWithoutRecording(this, it)
        })
        rideBody.addView(kit.hint("For indoor rides that MyWhoosh or Zwift records. Off: only during a ride recorded on the Karoo."))

        // Diagnosis & Demo: one card low on the page; each part under a thin divider.
        val tools = kit.section()
        root.addView(tools, kit.block(20))
        tools.addView(kit.infoRow("Diagnosis & Demo", Info.DIAGNOSIS, size = 17f, top = 0))
        tools.addView(kit.divider(), kit.dividerBlock(4, 4))
        tools.addView(
            switch("Demo mode", Prefs.demoMode(this).value) { on ->
                Prefs.setDemoMode(this, on)
                HomewindRuntime.reconnect() // switch the fields between simulation and Homewind
                showDemoBanner()
            },
        )
        tools.addView(kit.hint("All fields show a simulated ride. No fans are controlled."))
        // Live view of the same connection the data fields use (Homewind Companion only).
        deviceDiagnosis = kit.column()
        tools.addView(deviceDiagnosis)
        deviceDiagnosis.addView(kit.divider(), kit.dividerBlock(12, 12))
        deviceDiagnosis.addView(kit.button("Live test (12 s)") { liveTest() })
        deviceDiagnosis.addView(kit.hint("Shows what Homewind sends, or why the connection fails."), kit.block(4))
        diag = kit.text("", 14f).apply { visibility = View.GONE }
        deviceDiagnosis.addView(diag, kit.block(6))
        tools.addView(kit.divider(), kit.dividerBlock(12, 4))
        tools.addView(switch("Shift log to file", Prefs.shiftLogToFile(this).value) { Prefs.setShiftLogToFile(this, it) })
        tools.addView(kit.hint("Writes the Virtual Ride Control log, for diagnosis."))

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

    /** MyWhoosh | Zwift as one row of two (Homewind Karoo mode only); redrawn on a pick. */
    private fun drawRideApp() {
        rideAppRow.removeAllViews()
        val apps = listOf(Prefs.RideApp.OBC, Prefs.RideApp.ZWIFT)
        rideAppRow.addView(
            kit.segments(listOf("MyWhoosh", "Zwift"), apps.indexOf(Prefs.rideApp(this).value)) { i ->
                Prefs.setRideApp(this, apps[i])
                drawRideApp()
                showShiftStatus()
            },
        )
    }

    private fun switch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        textSize = 16f
        setTextColor(Color.WHITE)
        minHeight = kit.dp(48)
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
        (ride.parent as? ViewGroup)?.removeView(ride)
        // The tile in use is not a card of its own: one green frame goes around it and Virtual
        // Ride Control below it. The other tile is a plain card, with some space between the two.
        // A tap on the tile in use opens its page; a tap on the other tile asks first (popup).
        val companionTile = kit.tile(ModePage.COMPANION, companionBadge(), inUse = !karoo, framed = karoo, icon = R.drawable.ic_homewind) {
            if (karoo) askUse(companionTile = true) else open(companionTile = true)
        }
        val karooTile = kit.tile(ModePage.KAROO, karooBadge(), inUse = karoo, framed = !karoo, icon = R.drawable.ic_karoo) {
            if (karoo) open(companionTile = false) else askUse(companionTile = false)
        }
        tiles.addView(if (karoo) companionTile else withRide(companionTile), kit.block(8))
        tiles.addView(if (karoo) withRide(karooTile) else karooTile, kit.block(14))
        deviceDiagnosis.visibility = if (karoo) View.GONE else View.VISIBLE
    }

    /** [tile] (the mode in use) with the Virtual Ride Control part below it, one framed card. */
    private fun withRide(tile: View) = kit.column().apply {
        background = GradientDrawable().apply {
            setColor(ViewKit.SECTION)
            cornerRadius = kit.dp(10).toFloat()
            setStroke(kit.dp(3), ViewKit.GREEN)
        }
        setPadding(kit.dp(3), kit.dp(3), kit.dp(3), kit.dp(3)) // inside the stroke
        addView(tile)
        addView(ride)
    }

    /**
     * The tile of the mode that is not in use was tapped: "Use <mode>?" with what the switch does,
     * then "Use this mode", "Open settings" (the page, without switching) or Cancel. Companion
     * without a device: "Set up Homewind" comes first (no switch yet).
     */
    private fun askUse(companionTile: Boolean) {
        val name = if (companionTile) ModePage.COMPANION else ModePage.KAROO
        val needsSetup = companionTile && Prefs.host(this) == null
        if (useDialog?.isShowing == true) return // double tap
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = kit.column().apply {
            background = kit.rounded(ViewKit.DIALOG, 12)
            setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(14))
        }
        box.addView(kit.title(if (needsSetup) "Set up $name?" else "Use $name?"))
        box.addView(
            kit.text(
                when {
                    needsSetup -> "No Homewind device is set up yet. Connect one first; Homewind Karoo stays in use until you switch."
                    companionTile -> "${ModePage.KAROO} stops and its fans switch off at once. The Homewind device controls the fans then."
                    else -> "This Karoo then controls the fans itself. The connection to the Homewind device ends."
                },
                14f,
            ),
            kit.block(4),
        )
        if (!needsSetup) box.addView(kit.warn("Set up each fan in one mode only."), kit.block(2))
        if (needsSetup) {
            box.addView(kit.button("Set up Homewind", primary = true) { dialog.dismiss(); open(companionTile = true) }, kit.block(12))
        } else {
            box.addView(
                kit.button("Use this mode", primary = true) {
                    Modes.use(this, karoo = !companionTile)
                    dialog.dismiss()
                    showTiles()
                    showShiftStatus()
                },
                kit.block(12),
            )
            box.addView(kit.button("Open settings") { dialog.dismiss(); open(companionTile) }.apply { minHeight = kit.dp(48) }, kit.block(8))
        }
        box.addView(
            kit.button("Cancel") { dialog.dismiss() }.apply { minHeight = kit.dp(48) },
            kit.block(8),
        )
        // The screen is only 400 dp high: scrolls if it does not fit (large font setting).
        dialog.setContentView(ScrollView(this).apply { addView(box) })
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(resources.displayMetrics.widthPixels - kit.dp(24), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        useDialog = dialog
    }

    /** Opens a mode's page (or Connect Homewind while no device is saved). */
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
        if (host != checkedFor?.first) deviceState = State.CHECKING // another device: nothing known yet
        checkedFor = host to WifiWatcher.up.value
        checkedAt = SystemClock.elapsedRealtime()
        if (host == null) {
            deviceState = State.NONE
            showTiles()
            return
        }
        if (checking) return
        checking = true
        if (deviceState == State.NONE) deviceState = State.CHECKING
        showTiles()
        thread {
            val (info, _) = HomewindHttp.testConnection(host)
            runOnUiThread {
                checking = false
                if (isDestroyed) return@runOnUiThread
                if (Prefs.host(this) != host) { // device changed meanwhile: this answer is for the old one
                    checkSaved()
                    return@runOnUiThread
                }
                deviceState = if (info != null) State.OK else State.FAIL
                if (info != null && info.hostname != null && info.hostname != Prefs.name(this)) Prefs.save(this, host, info.hostname)
                showTiles()
            }
        }
    }

    /** While the screen is open: again after a change of Wi-Fi or address, and every 5 s while there is no answer. */
    private fun recheck() {
        val now = Prefs.host(this) to WifiWatcher.up.value
        val retry = deviceState == State.FAIL && now.second && SystemClock.elapsedRealtime() - checkedAt >= 5_000
        if (now != checkedFor || retry) checkSaved()
    }

    private fun showDemoBanner() {
        demoBanner.visibility = if (Prefs.demoMode(this).value) View.VISIBLE else View.GONE
    }

    /**
     * Opens the same connection the data fields use and shows what arrives, or why
     * it fails. Reads /api/v1/state; only older firmware takes a WebSocket slot for 12 s.
     */
    private fun liveTest() {
        diag.visibility = View.VISIBLE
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
        BrakeRuntime.attach(this)
        ShiftRuntime.acquire(ShiftRuntime.SETTINGS)
        karooFans = FanStore.fanCount(this)
        steerSwitch?.isChecked = Prefs.steering(this).value // may have been changed from the field
        tilesShown = null
        checkSaved()
        val tick = object : Runnable {
            override fun run() {
                recheck()
                showTiles()
                showShiftStatus()
                shiftStatus.postDelayed(this, if (Prefs.steering(this@SettingsActivity).value || Prefs.brake(this@SettingsActivity).value) 250 else 1_000)
            }
        }
        shiftTick = tick
        shiftStatus.post(tick)
    }

    override fun onStop() {
        useDialog?.dismiss() // never outlives the screen
        useDialog = null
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
        val runs = when (info?.proto) { "zwift" -> "Homewind runs Zwift."; "obc" -> "Homewind runs MyWhoosh (OpenBikeControl)."; else -> "Through Homewind." }
        // Badge as on the start tiles; the how-to goes in the muted line below.
        val companion = !Prefs.lightMode(this).value
        val (label, color, detail) = if (companion && !viaHomewind) {
            Triple("Off", ViewKit.BADGE_GREY, "No Homewind device? Use Homewind Karoo mode to shift and steer. Or connect a Homewind first.")
        } else if (viaHomewind) when {
            // Companion: Homewind is the controller, the Karoo sends to it.
            s.kind == RideState.Kind.OFF && !Prefs.virtualShifting(this).value -> Triple("Off", ViewKit.BADGE_GREY, "")
            ShiftRuntime.homewindWithoutFeature -> Triple("Needs a Homewind update", ORANGE, "Your Homewind has no Virtual Ride Control yet. Update Homewind, or use Homewind Karoo mode to shift and steer without it.")
            info != null && info.rc == CompanionProtocol.Rc.OFF -> Triple("Off on Homewind", ViewKit.BADGE_GREY, "Turn on Virtual Ride Control on Homewind.")
            ShiftRuntime.homewindSilent && s.kind != RideState.Kind.NO_WIFI -> Triple("Homewind not reachable", ORANGE, "Through Homewind.")
            info != null && !info.karooInput -> Triple("Homewind uses its Touch", ViewKit.BADGE_GREY, "Set the input to Karoo on Homewind to shift from here.")
            s.kind == RideState.Kind.OFF -> Triple("Off", ViewKit.BADGE_GREY, "Through Homewind.")
            s.kind == RideState.Kind.NO_WIFI && info?.rc == CompanionProtocol.Rc.NOWIFI -> Triple("Homewind: no Wi-Fi", ORANGE, "Through Homewind.")
            s.kind == RideState.Kind.NO_WIFI -> Triple("Wi-Fi off", ORANGE, "Turn Wi-Fi on to connect.")
            s.kind == RideState.Kind.APP -> Triple("Connected: ${s.text}", GREEN, runs)
            s.kind == RideState.Kind.LOST -> Triple("Connection lost", ORANGE, "Reconnect $app to Homewind.")
            info == null || !info.sess -> Triple("Connecting to Homewind", ViewKit.BADGE_GREY, "Through Homewind.")
            else -> Triple("Waiting for $app", ViewKit.BADGE_GREY, "$runs Connect $app to Homewind.")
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
        brakePart.visibility = if (companion) View.GONE else View.VISIBLE
        showSteerStatus()
        showBrakeStatus()
    }

    private fun showBrakeStatus() {
        val on = Prefs.brake(this).value
        brakeBody.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return
        val pct = BrakeRuntime.percent.value
        val status = BrakeRuntime.status.value
        val cal = if (status == BrakeLink.Status.CONNECTED) BrakeRuntime.calibration?.shown(SystemClock.elapsedRealtime()) else null
        val (label, color, hint) = if (cal != null) calibrationText(cal) else when (status) {
            BrakeLink.Status.OFF -> Triple("Off", ViewKit.BADGE_GREY, "Runs with Virtual Ride Control.")
            BrakeLink.Status.NO_BLUETOOTH -> Triple("No Bluetooth", ORANGE, "")
            BrakeLink.Status.BLUETOOTH_OFF -> Triple("Bluetooth is off", ORANGE, "Turn Bluetooth on in the Karoo settings.")
            BrakeLink.Status.NEEDS_PERMISSION -> Triple("Needs permission", ORANGE, "Allow \"Nearby devices\" so that Homewind can find the sensor.")
            BrakeLink.Status.SEARCHING -> Triple("Searching…", ViewKit.BADGE_GREY, "Turn the brake sensor on. You can also add it in the Karoo's own Sensors list.")
            BrakeLink.Status.CONNECTING -> Triple("Connecting…", ViewKit.BADGE_GREY, "")
            BrakeLink.Status.CONNECTED -> Triple(
                if (pct > 0) "Brake $pct %" else "Connected", GREEN,
                if (ShiftRuntime.appWithoutBrake) "The connected app takes no brake." else "",
            )
        }
        kit.setBadge(brakeStatus, label, color)
        brakeHint.text = hint
        brakeHint.visibility = if (hint.isEmpty()) View.GONE else View.VISIBLE
        brakeForget.visibility = if (Prefs.brakeSensor(this) != null) View.VISIBLE else View.GONE
        // Only where a search helps, or the permission is missing.
        val searching = status == BrakeLink.Status.SEARCHING || status == BrakeLink.Status.NEEDS_PERMISSION
        brakeCalibrate.visibility =
            if (status == BrakeLink.Status.CONNECTED && BrakeRuntime.canCalibrate && cal?.state != BrakeCalibration.State.RUNNING) View.VISIBLE else View.GONE
        brakeButton.visibility = if (searching) View.VISIBLE else View.GONE
        brakeButton.text = if (nearbyGranted()) "Search again" else "Allow"
    }

    private fun calibrationText(c: BrakeCalibration): Triple<String, Int, String> = when (c.state) {
        BrakeCalibration.State.RUNNING -> Triple("Pull the brake · ${(c.leftMs + 999) / 1_000} s", ORANGE, "As hard as 100 % should be. Strongest pull: ${if (c.level > 250) "over 250" else "${c.level}"} % of before.")
        BrakeCalibration.State.DONE -> Triple("Calibrated", GREEN, "Your pull is 100 % now.")
        BrakeCalibration.State.DONE_HIGH -> Triple("Calibrated", GREEN, "Your pull is 100 % now. It is close to the sensor's limit.")
        BrakeCalibration.State.TOO_WEAK -> Triple("Not calibrated", ORANGE, "The pull was too weak. The old value stays.")
        BrakeCalibration.State.NO_ZERO -> Triple("Not calibrated", ORANGE, "Let go of the brake, then calibrate again.")
        BrakeCalibration.State.NOT_STORED -> Triple("Calibrated until power off", ORANGE, "The sensor could not store the value.")
        BrakeCalibration.State.NO_ANSWER -> Triple("Not calibrated", ORANGE, "The sensor did not answer. Try again.")
    }

    private fun nearbyGranted() =
        checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED

    /** Android 12 lets an app search for Bluetooth devices only with this permission ("Nearby devices"). */
    private fun askNearby() {
        if (nearbyGranted()) return
        rationaleBefore = shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_SCAN)
        requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_SCAN), REQUEST_NEARBY)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isEmpty()) return // interrupted, or a second request while the first is open
        // Refused twice before: Android shows no dialog any more, only the app's own page can allow it.
        if (requestCode == REQUEST_NEARBY && !nearbyGranted() && fromButton && !rationaleBefore && !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_SCAN)) {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
        }
        fromButton = false
        if (requestCode == REQUEST_NEARBY && nearbyGranted()) BrakeRuntime.searchAgain()
    }

    private fun showSteerStatus() {
        val view = steerStatus ?: return
        // Status and "Set straight" only while Steering is on.
        steerBody?.visibility = if (Prefs.steering(this).value) View.VISIBLE else View.GONE
        val st = SteerRuntime.status.value
        val (label, color) = when {
            !Prefs.steering(this).value -> "Off" to ViewKit.BADGE_GREY
            !st.running -> "Waits for a connected app" to ViewKit.BADGE_GREY
            else -> {
                val a = st.angle.roundToInt()
                val key = when (st.dir) { SteerDir.LEFT -> "  ◀ LEFT"; SteerDir.RIGHT -> "  RIGHT ▶"; SteerDir.NONE -> "" }
                "${if (a > 0) "+" else ""}$a°$key" to GREEN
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
        private const val REQUEST_NEARBY = 1
        private const val LIVE_TEST = "settings-live-test"
        private const val ORANGE = ViewKit.ORANGE
        private const val GREEN = ViewKit.GREEN
        private const val MUTED = ViewKit.MUTED
    }
}
