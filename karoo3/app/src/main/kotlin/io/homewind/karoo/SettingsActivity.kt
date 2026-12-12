package io.homewind.karoo

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import io.homewind.karoo.core.FanDot
import io.homewind.karoo.core.HostAddress
import io.homewind.karoo.core.Link
import io.homewind.karoo.core.SystemInfo
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.light.setup.FanStore
import io.homewind.karoo.light.setup.FansActivity
import io.homewind.karoo.light.setup.LightControls
import io.homewind.karoo.net.HomewindHttp
import io.homewind.karoo.shift.ShiftLog
import io.homewind.karoo.shift.ShiftRuntime
import io.homewind.karoo.shift.SteerDir
import io.homewind.karoo.shift.SteerRuntime
import io.homewind.karoo.shift.ShiftState
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Setup on the Karoo: search Homewind with mDNS or type its IP address, test, save.
 * Plain views, no extra UI libraries.
 *
 * The card at the top always says where things stand (not set up, checking, connected,
 * saved but no answer) and what to do next; colours as in the fields: green = good,
 * orange = needs attention. A found Homewind is tested and saved with one tap.
 */
class SettingsActivity : Activity() {
    private lateinit var scroll: ScrollView
    private lateinit var hostField: EditText
    private lateinit var card: LinearLayout
    private lateinit var cardTitle: TextView
    private lateinit var cardDetail: TextView
    private lateinit var message: TextView
    private lateinit var diag: TextView
    private lateinit var found: LinearLayout
    private lateinit var qrLabel: TextView
    private lateinit var qr: ImageView
    private var discovery: Discovery? = null
    private val results = LinkedHashMap<String, String>() // host → name, in the order found
    private var liveTestRunning = false
    private var testing = false
    private var searchTimeout: Runnable? = null
    private var liveTick: Runnable? = null
    private lateinit var shiftStatus: TextView
    private var steerStatus: TextView? = null
    private lateinit var demoBanner: TextView
    private var shiftTick: Runnable? = null

    // Homewind Light: "Fans controlled by" and its own section; the device sections hide while it is on.
    private lateinit var deviceSection: LinearLayout
    private lateinit var deviceDiagnosis: LinearLayout
    private lateinit var lightSection: LinearLayout
    private lateinit var modeButtons: LinearLayout
    private var lightStatus: TextView? = null
    private var lightControls: LightControls? = null
    private var lightHeld = false
    private var tilesShown: Any? = null
    private var deviceState = State.NONE

    /** Fans set up for Homewind Light (for the tile badge); read when the screen comes to the front. */
    private var lightFans = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, pad)
            setBackgroundColor(Color.BLACK)
        }
        root.addView(text("Homewind", 20f, bold = true))

        // Status card.
        cardTitle = text("", 18f, bold = true)
        cardDetail = text("", 14f)
        qrLabel = text("Scan to open Homewind on your phone:", 13f, bold = true, color = Color.BLACK).apply { setPadding(0, dp(6), 0, 0) }
        qr = ImageView(this)
        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(8))
            gravity = Gravity.CENTER_HORIZONTAL
            cardTitle.gravity = Gravity.CENTER
            cardDetail.gravity = Gravity.CENTER
            qrLabel.gravity = Gravity.CENTER
            addView(cardTitle, block(top = 0))
            addView(cardDetail, block(top = 0))
            // Connected: the QR code to the Homewind web UI sits right here, as the way on to the settings.
            addView(qrLabel, block(top = 0))
            addView(qr, LinearLayout.LayoutParams(dp(QR_DP), dp(QR_DP)).apply { topMargin = dp(4); bottomMargin = dp(4); gravity = Gravity.CENTER_HORIZONTAL })
            setOnClickListener { Prefs.host(this@SettingsActivity)?.let { testAndSave(it, Prefs.name(this@SettingsActivity)) } }
        }
        // Demo mode on: say so at the very top, the fields do not show Homewind then.
        demoBanner = text("DEMO MODE ON · fields show a simulated ride. Turn it off under Diagnosis.", 14f, bold = true, color = Color.BLACK).apply {
            background = rounded(ORANGE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            gravity = Gravity.CENTER
        }
        root.addView(demoBanner, block(top = 4))
        showDemoBanner()

        // Start: two mode tiles with a status badge each. A Homewind device controls the fans, or
        // this Karoo itself (Homewind Light). Tapping a tile selects the mode; its settings follow below.
        modeButtons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(modeButtons)

        // Everything that needs a Homewind device; hidden while Homewind Light is on.
        deviceSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(deviceSection)
        deviceSection.addView(card, block(top = 12))

        // 1: search.
        deviceSection.addView(heading("Find Homewind"))
        deviceSection.addView(text("Karoo and Homewind must be on the same Wi-Fi network.", 13f, color = MUTED))
        deviceSection.addView(button("Search", primary = true) { search() }, block(top = 6))
        found = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        deviceSection.addView(found)

        // 2: type the address.
        deviceSection.addView(heading("Or type the address"))
        hostField = EditText(this).apply {
            hint = "192.168.1.20"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            textSize = 18f
            setTextColor(Color.WHITE)
            setHintTextColor(MUTED)
            background = rounded(CONTROL)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setText(Prefs.host(this@SettingsActivity).orEmpty())
        }
        deviceSection.addView(hostField, block(top = 6))
        deviceSection.addView(button("Test and save", primary = false) { testAndSave(Prefs.normalize(hostField.text.toString()), null) }, block(top = 8))
        message = text("", 14f, color = ORANGE)
        deviceSection.addView(message)

        // Homewind Light: fans, mode, HR range, cool-down. Built when Light is switched on.
        lightSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(lightSection)

        // Extras (both modes) come before diagnosis and demo, which stay low on the page.
        val extras = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(extras)
        val low = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(low)

        // Diagnosis: live view of the same connection the data fields use.
        low.addView(heading("Diagnosis and demo"))
        deviceDiagnosis = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        low.addView(deviceDiagnosis)
        deviceDiagnosis.addView(text("Shows interface, mode, fan speed, HR range and fans for 12 s, or why the connection fails.", 13f, color = MUTED))
        deviceDiagnosis.addView(button("Live test (12 s)", primary = false) { liveTest() }, block(top = 6))
        diag = text("", 14f)
        deviceDiagnosis.addView(diag)

        // Demo mode: a simulated ride for demos and photos.
        low.addView(
            Switch(this).apply {
                text = "Demo mode (simulated Zwift ride)"
                textSize = 17f
                setTextColor(Color.WHITE)
                minHeight = dp(48)
                isChecked = Prefs.demoMode(this@SettingsActivity).value
                setOnCheckedChangeListener { _, on ->
                    Prefs.setDemoMode(this@SettingsActivity, on)
                    HomewindRuntime.reconnect() // switch the fields between simulation and Homewind
                    showDemoBanner()
                }
            },
            block(top = 12),
        )
        low.addView(
            text("All Homewind fields show a 10-minute ride with intervals and a sprint, for demos and photos. No Homewind or Wi-Fi needed. Plus, minus and mode work on it.", 13f, color = MUTED),
        )

        // Virtual Shifting (direct OBC mode): works without a Homewind; its own switch.
        extras.addView(heading("Extras"))
        extras.addView(text("Virtual Shifting and Steering work in both modes.", 13f, color = MUTED))
        extras.addView(
            Switch(this).apply {
                text = "Virtual Shifting (direct)"
                textSize = 17f
                setTextColor(Color.WHITE)
                minHeight = dp(48)
                isChecked = Prefs.virtualShifting(this@SettingsActivity).value
                setOnCheckedChangeListener { _, on -> Prefs.setVirtualShifting(this@SettingsActivity, on) }
            },
            block(top = 4),
        )
        extras.addView(
            text(
                "For MyWhoosh and other OpenBikeControl apps. Enable OpenBikeControl in the app and accept Homewind Karoo. " +
                    "Works with AXS bonus buttons and Blips, not with the plain shift paddles.",
                13f,
                color = MUTED,
            ),
        )
        extras.addView(text("In a ride: open the ride app, turn Wi-Fi on, then connect in the app.", 13f, color = MUTED))
        shiftStatus = text("", 14f, bold = true)
        extras.addView(shiftStatus)
        // Steering with the Karoo (beta): bar angle → steer keys in the connected app.
        if (SteerRuntime.available(this)) {
            extras.addView(
                Switch(this).apply {
                    text = "Steering with the Karoo (beta)"
                    textSize = 17f
                    setTextColor(Color.WHITE)
                    minHeight = dp(48)
                    isChecked = Prefs.steering(this@SettingsActivity).value
                    setOnCheckedChangeListener { _, on -> Prefs.setSteering(this@SettingsActivity, on) }
                },
                block(top = 12),
            )
            extras.addView(
                text(
                    "Turn the bar about 10° to steer left or right in MyWhoosh. Straight is where the bar is when the app connects; " +
                        "it follows slowly while you ride straight. Needs Virtual Shifting and a connected app.",
                    13f,
                    color = MUTED,
                ),
            )
            steerStatus = text("", 14f, bold = true)
            extras.addView(steerStatus)
            extras.addView(button("Set straight", primary = false) { SteerRuntime.setStraight() }, block(top = 6))
        }
        low.addView(
            Switch(this).apply {
                text = "Shift log to file (diagnosis)"
                textSize = 14f
                setTextColor(MUTED)
                minHeight = dp(48)
                isChecked = Prefs.shiftLogToFile(this@SettingsActivity).value
                setOnCheckedChangeListener { _, on -> Prefs.setShiftLogToFile(this@SettingsActivity, on) }
            },
            block(top = 4),
        )

        scroll = ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(root) }
        setContentView(scroll)

        showMode()
        // Saved address: check it right away, so the card says whether it works (device mode only).
        checkSaved() // in both modes: the Homewind tile shows whether the saved device answers
    }

    private fun checkSaved() {
        val saved = Prefs.host(this)
        if (saved == null) showCard(State.NONE) else testAndSave(saved, Prefs.name(this))
    }

    // ---- Modes: Homewind (device) and Homewind Light --------------------------------------------

    /** The two mode tiles with their status badges, and the settings of the chosen mode below them. */
    private fun showMode() {
        val light = Prefs.lightMode(this).value
        tilesShown = null
        showTiles()
        deviceSection.visibility = if (light) View.GONE else View.VISIBLE
        deviceDiagnosis.visibility = deviceSection.visibility
        lightSection.visibility = if (light) View.VISIBLE else View.GONE
        if (light) {
            buildLight()
        } else {
            lightSection.removeAllViews()
            lightStatus = null
            lightControls = null
        }
    }

    /** Badge of the Homewind tile: is the saved device reachable? */
    private fun deviceBadge(): Pair<String, Int> = when (deviceState) {
        State.OK -> "Connected" to GREEN
        State.FAIL -> "Not reachable" to ORANGE
        State.CHECKING -> "Checking…" to BADGE_GREY
        State.NONE -> "Not set up" to BADGE_GREY
    }

    /** Badge of the Homewind Light tile. */
    private fun lightBadge(): Pair<String, Int> = when {
        lightFans == 0 -> "No fans set up" to BADGE_GREY
        Prefs.lightMode(this).value && LightRuntime.controlling -> "Controlling fans" to GREEN
        else -> "Ready" to Color.WHITE
    }

    /** Redraws the tiles when the chosen mode or a badge changed. */
    private fun showTiles() {
        val light = Prefs.lightMode(this).value
        val key = listOf(light, deviceBadge(), lightBadge())
        if (key == tilesShown) return
        tilesShown = key
        modeButtons.removeAllViews()
        modeButtons.addView(tile("Homewind", "A Homewind device controls the fans", deviceBadge(), !light) { setLight(false) }, block(top = 6))
        modeButtons.addView(tile("Homewind Light", "This Karoo controls Xiaomi or Dyson fans", lightBadge(), light) { setLight(true) }, block(top = 8))
    }

    private fun setLight(on: Boolean) {
        if (Prefs.lightMode(this).value == on) return
        Prefs.setLightMode(this, on)
        // Switch the source: device connection or the Light engine (its fans go off when it ends).
        // Leaving Light: let go first, so no device connection is opened just for this screen.
        if (on) {
            HomewindRuntime.reconnect()
            holdLight()
        } else {
            holdLight()
            HomewindRuntime.reconnect()
        }
        showMode()
        scroll.smoothScrollTo(0, 0)
    }

    /** In Light the open settings screen keeps the engine running, for the status only: fans are controlled in a ride. */
    private fun holdLight() {
        val want = Prefs.lightMode(this).value
        if (want && !lightHeld) HomewindRuntime.acquire(this, LIGHT_SETTINGS)
        if (!want && lightHeld) HomewindRuntime.release(LIGHT_SETTINGS)
        lightHeld = want
    }

    /** A big mode tile: name and what it is on the left, the status badge on the right; the chosen one is framed. */
    private fun tile(title: String, detail: String, badge: Pair<String, Int>, selected: Boolean, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(CONTROL)
            cornerRadius = dp(10).toFloat()
            if (selected) setStroke(dp(3), GREEN)
        }
        setPadding(dp(14), dp(12), dp(14), dp(12))
        minimumHeight = dp(84)
        val top = LinearLayout(this@SettingsActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text(title, 19f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(
                text(badge.first, 13f, bold = true, color = Color.BLACK).apply {
                    background = GradientDrawable().apply { setColor(badge.second); cornerRadius = dp(6).toFloat() }
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                },
            )
        }
        addView(top)
        addView(text(if (selected) "$detail · selected" else detail, 13f, color = MUTED))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun buildLight() {
        val section = lightSection
        section.removeAllViews()
        section.addView(heading("Homewind Light"))
        lightStatus = text("", 14f, bold = true)
        section.addView(lightStatus)
        section.addView(
            text(
                "Fans are controlled while a ride is recorded (also while it is paused). After the ride they cool down and switch off. " +
                    "The field or button \"Fans on/off\" switches fan control off and on; every ride starts with on.",
                13f, color = MUTED,
            ),
        )
        section.addView(button("Fans", primary = true) { startActivity(Intent(this, FansActivity::class.java)) }, block(top = 8))
        section.addView(text("Brand, up to four fans, login to your Xiaomi or Dyson account, test.", 13f, color = MUTED))
        section.addView(
            text(
                "If a Homewind device controls the same fans, turn it off or remove the fans there. Two controllers fight over the fan speed.",
                13f, color = ORANGE,
            ),
        )

        // Mode, HR range, FTP and cool-down; also on the ride page through the field "Homewind Light settings".
        val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        section.addView(details)
        lightControls = LightControls(this, details).also { it.refresh() }

        section.addView(heading("Good to know"))
        section.addView(
            text(
                "Wi-Fi: the Karoo turns Wi-Fi off when a ride starts. Tap a Homewind field that says Wi-Fi off to turn it back on; " +
                    "the fans only get commands while Wi-Fi is on.\n" +
                    "If the Karoo ends the app during a ride, the fans keep their last speed until Homewind starts again.\n" +
                    "Fields for a Homewind device's sensors, apps and trainer show Homewind device in this mode.",
                13f, color = MUTED,
            ),
        )
        section.addView(
            text(
                "Xiaomi and Dyson are reached through unofficial cloud interfaces, for the login only; you log in yourself, there is no Homewind server in between. " +
                    "In a ride the Karoo talks to the fans directly on your Wi-Fi.",
                13f, color = MUTED,
            ),
        )
    }

    /** One line: what Homewind Light does right now; and the tile badges. */
    private fun showLightStatus() {
        showTiles()
        val view = lightStatus ?: return
        if (!Prefs.lightMode(this).value) return
        lightControls?.refresh()
        val f = HomewindRuntime.field.value
        val hw = f.hw
        val (label, color) = when {
            Prefs.demoMode(this).value -> "Demo mode is on: Homewind Light is paused." to ORANGE
            !f.light -> "Starting…" to MUTED
            f.link == Link.NO_FANS -> "No fans set up yet. Tap Fans." to ORANGE
            f.link == Link.WIFI_OFF -> "Wi-Fi off: the fans get no commands." to ORANGE
            !f.fansOn -> "Fans switched off (field or button \"Fans on/off\")." to ORANGE
            !LightRuntime.controlling -> {
                val fans = hw.fans.count { it != FanDot.EMPTY }
                "Ready: $fans fan" + (if (fans == 1) "" else "s") + ". Control starts with the ride." to Color.WHITE
            }
            else -> {
                val fans = hw.fans.filter { it != FanDot.EMPTY }
                val lost = fans.count { it == FanDot.ERROR }
                val fanText = "Controlling ${fans.size} fan" + (if (fans.size == 1) "" else "s") + (if (lost > 0) " ($lost not reachable)" else "")
                val hr = hw.heartRate?.let { "HR $it" } ?: "no heart rate"
                "$fanText · ${hw.shownPct} % · $hr" to (if (lost > 0 || hw.heartRate == null) ORANGE else GREEN)
            }
        }
        view.text = label
        view.setTextColor(color)
    }

    private fun showDemoBanner() {
        demoBanner.visibility = if (Prefs.demoMode(this).value) View.VISIBLE else View.GONE
    }

    private enum class State { NONE, CHECKING, OK, FAIL }

    private fun showCard(state: State, host: String = "", info: String = "", device: SystemInfo? = null) {
        deviceState = state
        showTiles()
        val name = Prefs.name(this)?.let { "$it · " } ?: ""
        // Host name as the device reports it (Homewind 2.2 and later), then the IP address.
        val address = listOfNotNull(device?.mdnsName ?: Prefs.name(this), host).distinct().joinToString("\n")
        val (color, title, detail) = when (state) {
            State.NONE -> Triple(CONTROL, "Not set up", "Tap Search, or type Homewind's address below.")
            State.CHECKING -> Triple(CONTROL, "Checking…", host)
            State.OK -> Triple(GREEN, "Connected to ${device?.label ?: "Homewind"}", address)
            State.FAIL -> Triple(ORANGE, "No answer", "$name$host is saved but does not answer.\n$info\nCheck that Homewind is on and on the same Wi-Fi network. Tap here to check again.")
        }
        val onColor = if (state == State.OK || state == State.FAIL) Color.BLACK else Color.WHITE
        card.background = rounded(color)
        cardTitle.text = title
        cardTitle.setTextColor(onColor)
        cardDetail.text = detail
        cardDetail.setTextColor(onColor)
        val showQr = state == State.OK
        qrLabel.visibility = if (showQr) View.VISIBLE else View.GONE
        qr.visibility = qrLabel.visibility
        if (showQr) qr.setImageBitmap(Qr.bitmap(Qr.webUiUrl(host), dp(QR_DP), light = 0)) // black on the green card
    }

    private fun search() {
        results.clear()
        found.removeAllViews()
        val searching = text("Searching…", 14f, color = MUTED)
        found.addView(searching)
        discovery?.stop()
        discovery = Discovery(this) { name, host ->
            results[host] = name
            showResults()
        }.also { it.start() }
        // Nothing found: the router may block multicast; the IP field stays the fallback.
        searchTimeout?.let { found.removeCallbacks(it) } // a second search restarts the 8 s
        val timeout = Runnable {
            discovery?.stop()
            if (results.isEmpty()) {
                found.removeAllViews()
                found.addView(text("Nothing found. Type the address below; the Homewind web UI or your router shows it.", 14f, color = ORANGE))
            }
        }
        searchTimeout = timeout
        found.postDelayed(timeout, 8_000)
    }

    /** One entry per found Homewind: name, address, and whether it is the saved one. A tap tests and saves it. */
    private fun showResults() {
        found.removeAllViews()
        val saved = Prefs.host(this)
        results.forEach { (host, name) ->
            val isSaved = host == saved
            val entry = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(CONTROL)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                addView(text(name, 16f, bold = true))
                addView(text(host, 14f, color = MUTED))
                addView(text(if (isSaved) "\u2713 Saved" else "Tap to use this Homewind", 14f, bold = true, color = if (isSaved) GREEN else PINK))
                setOnClickListener { testAndSave(host, name) }
            }
            found.addView(entry, block(top = 8))
        }
    }

    /** Tests [input]; saves it when Homewind answers. The saved address stays when a new one fails. */
    private fun testAndSave(input: String, name: String?) {
        if (testing) { message.text = "Still checking, one moment…"; return }
        val host = Prefs.normalize(input)
        message.text = ""
        if (host.isEmpty()) { message.text = "Enter an address."; return }
        if (!HostAddress.isValid(host)) { message.text = "Not a valid address. Enter the IP, e.g. 192.168.1.20."; return }
        val saved = Prefs.host(this)
        testing = true
        showCard(State.CHECKING, host)
        // The result shows in the card at the top: bring it into view and close the keyboard.
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(hostField.windowToken, 0)
        scroll.smoothScrollTo(0, 0)
        thread {
            val (info, error) = HomewindHttp.testConnection(host)
            runOnUiThread {
                testing = false
                if (isDestroyed) return@runOnUiThread
                if (info != null) {
                    // Name for the saved entry: what the device reports, else the name the search found.
                    val newName = info.hostname ?: name ?: results[host] ?: Prefs.name(this).takeIf { saved == host }
                    // Only a changed address restarts the connection; a re-check must not reset running fields.
                    if (host != saved || newName != Prefs.name(this)) Prefs.save(this, host, newName)
                    if (host != saved) HomewindRuntime.reconnect()
                    showCard(State.OK, host, device = info)
                    hostField.setText(host)
                } else if (host == saved) {
                    showCard(State.FAIL, host, error.orEmpty())
                } else {
                    // A new address that does not answer is not saved; the card goes back to the saved one.
                    message.text = "Not saved: no answer from $host.\n$error" + (saved?.let { "\nStill saved: $it" } ?: "")
                    if (saved == null) showCard(State.NONE) else showCard(State.FAIL.takeIf { lastSavedFailed } ?: State.OK, saved, lastInfo, lastDevice)
                }
                if (info != null || host == saved) { lastSavedFailed = info == null; lastInfo = error.orEmpty(); lastDevice = info }
                if (results.isNotEmpty()) showResults()
            }
        }
    }

    private var lastSavedFailed = false
    private var lastInfo = ""
    private var lastDevice: SystemInfo? = null

    /**
     * Opens the same connection the data fields use and shows what arrives, or why
     * it fails. Reads /api/v1/state; only older firmware takes a WebSocket slot for 12 s.
     */
    private fun liveTest() {
        if (Prefs.host(this) == null) {
            diag.text = "Save an address first."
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

    // The settings screen keeps direct mode running while it is open (switch on), so the app can connect here.
    override fun onStart() {
        super.onStart()
        ShiftRuntime.attach(this)
        SteerRuntime.attach(this)
        ShiftRuntime.acquire(ShiftRuntime.SETTINGS)
        holdLight()
        lightFans = FanStore.fanCount(this)
        val tick = object : Runnable {
            override fun run() {
                showLightStatus()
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
        if (lightHeld) HomewindRuntime.release(LIGHT_SETTINGS)
        lightHeld = false
        super.onStop()
    }

    private fun showShiftStatus() {
        val s = ShiftRuntime.state.value
        val port = ShiftRuntime.port()
        val (label, color) = when (s.kind) {
            ShiftState.Kind.OFF -> "Off" to MUTED
            ShiftState.Kind.NO_WIFI -> "Wi-Fi off" to ORANGE
            ShiftState.Kind.WAITING -> "Waiting for the app (Homewind Karoo" + (if (port > 0) ", port $port" else "") + ")" to Color.WHITE
            ShiftState.Kind.APP -> "Connected: ${s.text}" to GREEN
            ShiftState.Kind.LOST -> "Connection lost: reconnect in the app" to ORANGE
        }
        shiftStatus.text = label
        shiftStatus.setTextColor(color)
        showSteerStatus()
    }

    private fun showSteerStatus() {
        val view = steerStatus ?: return
        val st = SteerRuntime.status.value
        val (label, color) = when {
            !Prefs.steering(this).value -> "Steering off" to MUTED
            !Prefs.virtualShifting(this).value -> "Steering needs Virtual Shifting" to ORANGE
            !st.running -> "Steering waits for a connected app" to MUTED
            else -> {
                val a = st.angle.roundToInt()
                val key = when (st.dir) { SteerDir.LEFT -> "  ◀ LEFT"; SteerDir.RIGHT -> "  RIGHT ▶"; SteerDir.NONE -> "" }
                "Steering ${if (a > 0) "+" else ""}$a°$key" to GREEN
            }
        }
        view.text = label
        view.setTextColor(color)
    }

    override fun onDestroy() {
        if (liveTestRunning) HomewindRuntime.release(LIVE_TEST)
        searchTimeout?.let { found.removeCallbacks(it) }
        liveTick?.let { diag.removeCallbacks(it) }
        discovery?.stop()
        super.onDestroy()
    }

    private fun text(value: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun heading(value: String) = text(value, 16f, bold = true).apply { setPadding(0, dp(22), 0, dp(2)) }

    /** Primary = the next step (pink), secondary = dark. Own drawing, so it does not take the Karoo's grey theme. */
    private fun button(label: String, primary: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 17f
        setTextColor(Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        background = rounded(if (primary) PINK else CONTROL)
        minHeight = dp(48)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun rounded(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(8).toFloat() }

    private fun block(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val LIVE_TEST = "settings-live-test"
        private const val LIGHT_SETTINGS = "settings-light"

        /** QR code in the Connected card: small enough that the whole card fits the Karoo 3 screen without scrolling. */
        private const val QR_DP = 160

        // Homewind colours, as in the fields.
        private const val GREEN = 0xFF06BB60.toInt()
        private const val ORANGE = 0xFFFC9300.toInt()
        private const val PINK = 0xFFF00F66.toInt()
        private const val CONTROL = 0xFF1E1E2A.toInt()
        private const val MUTED = 0xB3FFFFFF.toInt()
        private const val BADGE_GREY = 0xFF9A9AA6.toInt()
    }
}
