package io.homewind.karoo

import android.app.Activity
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
import io.homewind.karoo.core.HostAddress
import io.homewind.karoo.core.SystemInfo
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
    private lateinit var obcLog: TextView
    private lateinit var demoBanner: TextView
    private lateinit var probe: SensorProbe
    private lateinit var sensorOut: TextView
    private var sensorTick: Runnable? = null
    private lateinit var steering: SteeringProbe
    private lateinit var steerOut: TextView
    private lateinit var steerButton: TextView
    private var steerTick: Runnable? = null
    private var shiftTick: Runnable? = null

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
        root.addView(card, block(top = 4))

        // 1: search.
        root.addView(heading("Find Homewind"))
        root.addView(text("Karoo and Homewind must be on the same Wi-Fi network.", 13f, color = MUTED))
        root.addView(button("Search", primary = true) { search() }, block(top = 6))
        found = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(found)

        // 2: type the address.
        root.addView(heading("Or type the address"))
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
        root.addView(hostField, block(top = 6))
        root.addView(button("Test and save", primary = false) { testAndSave(Prefs.normalize(hostField.text.toString()), null) }, block(top = 8))
        message = text("", 14f, color = ORANGE)
        root.addView(message)

        // Diagnosis: live view of the same connection the data fields use.
        root.addView(heading("Diagnosis"))
        root.addView(text("Shows interface, mode, fan speed, HR range and fans for 12 s, or why the connection fails.", 13f, color = MUTED))
        root.addView(button("Live test (12 s)", primary = false) { liveTest() }, block(top = 6))
        diag = text("", 14f)
        root.addView(diag)

        // Motion sensors: is there a gyroscope, and what do the sensors show while steering?
        root.addView(heading("Motion sensors"))
        root.addView(text("For steering tests: which sensors the Karoo has, and their live values while you turn the bar. Angles start at 0 when you tap.", 13f, color = MUTED))
        probe = SensorProbe(this)
        sensorOut = text(probe.summary(), 13f)
        root.addView(sensorOut)
        root.addView(button("Live values (30 s)", primary = false) { liveSensors() }, block(top = 6))

        // Steering test: bar angle from gyroscope + accelerometer, on the bike in the trainer.
        root.addView(heading("Steering test"))
        steering = SteeringProbe(this)
        root.addView(
            text(
                if (steering.available)
                    "On the bike in the trainer: hold the bar straight, tap Start, then Set straight. Turn left and right, then ride a few minutes holding the bar straight and read Mean (10 s). Runs up to 10 minutes. Stop and Start again resets straight."
                else "This Karoo has no game rotation vector sensor.",
                13f,
                color = MUTED,
            ),
        )
        steerOut = text("", 16f).apply { typeface = Typeface.MONOSPACE }
        root.addView(steerOut)
        val steerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        steerButton = button("Start", primary = false) { toggleSteering() }
        steerRow.addView(steerButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        steerRow.addView(button("Set straight", primary = false) { steering.setStraight() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (steering.available) root.addView(steerRow, block(top = 6))

        // Demo mode: a simulated ride for demos and photos.
        root.addView(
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
        root.addView(
            text("All Homewind fields show a 10-minute ride with intervals and a sprint, for demos and photos. No Homewind or Wi-Fi needed. Plus, minus and mode work on it.", 13f, color = MUTED),
        )

        // Virtual Shifting (direct OBC mode): works without a Homewind; its own switch.
        root.addView(heading("Virtual Shifting"))
        root.addView(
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
        root.addView(
            text(
                "For MyWhoosh and other OpenBikeControl apps. Enable OpenBikeControl in the app and accept Homewind Karoo. " +
                    "Works with AXS bonus buttons and Blips, not with the plain shift paddles.",
                13f,
                color = MUTED,
            ),
        )
        root.addView(text("In a ride: open the ride app, turn Wi-Fi on, then connect in the app.", 13f, color = MUTED))
        shiftStatus = text("", 14f, bold = true)
        root.addView(shiftStatus)
        // Steering with the Karoo (beta): bar angle → steer keys in the connected app.
        if (SteerRuntime.available(this)) {
            root.addView(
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
            root.addView(
                text(
                    "Turn the bar about 10° to steer left or right in MyWhoosh. Straight is where the bar is when the app connects; " +
                        "it follows slowly while you ride straight. Needs Virtual Shifting and a connected app.",
                    13f,
                    color = MUTED,
                ),
            )
            steerStatus = text("", 14f, bold = true)
            root.addView(steerStatus)
            root.addView(button("Set straight", primary = false) { SteerRuntime.setStraight() }, block(top = 6))
        }
        // Test keys: every OBC key from here, with the log below on the same screen.
        root.addView(text("Test keys (sent to the connected app):", 13f, color = MUTED), block(top = 8))
        val tests = listOf(
            listOf("▲ Up" to 0x10, "▼ Down" to 0x11, "◀ Left" to 0x12, "▶ Right" to 0x13),
            listOf("OK" to 0x14, "Back" to 0x15, "Menu" to 0x16, "Home" to 0x17),
            listOf("Camera" to 0x40, "Steer ◀ 1 s" to -0x18, "Steer ▶ 1 s" to -0x19),
        )
        for (row in tests) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.forEachIndexed { i, (label, code) ->
                val b = button(label, primary = false) {
                    // Negative: steer key, held 1 s.
                    if (code < 0) ShiftRuntime.tapButton(-code, holdMs = 1_000) else ShiftRuntime.tapButton(code)
                }.apply { textSize = 12f }
                line.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(4) })
            }
            root.addView(line, block(top = 4))
        }
        root.addView(text("Last OpenBikeControl messages (TX = sent to the app):", 13f, color = MUTED), block(top = 8))
        obcLog = text("", 11f, color = MUTED).apply { typeface = Typeface.MONOSPACE }
        root.addView(obcLog)
        root.addView(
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

        // Saved address: check it right away, so the card says whether it works.
        val saved = Prefs.host(this)
        if (saved == null) showCard(State.NONE) else testAndSave(saved, Prefs.name(this))
    }

    private fun showDemoBanner() {
        demoBanner.visibility = if (Prefs.demoMode(this).value) View.VISIBLE else View.GONE
    }

    private enum class State { NONE, CHECKING, OK, FAIL }

    private fun showCard(state: State, host: String = "", info: String = "", device: SystemInfo? = null) {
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
        val tick = object : Runnable {
            override fun run() {
                showShiftStatus()
                shiftStatus.postDelayed(this, if (Prefs.steering(this@SettingsActivity).value) 200 else 1_000)
            }
        }
        shiftTick = tick
        shiftStatus.post(tick)
    }

    /** Shows the motion sensor values for 30 s, five times a second. */
    private fun liveSensors() {
        stopSensors()
        probe.start()
        val until = System.currentTimeMillis() + 30_000
        val tick = object : Runnable {
            override fun run() {
                if (System.currentTimeMillis() > until) {
                    stopSensors()
                    sensorOut.text = probe.summary()
                    return
                }
                sensorOut.text = probe.live()
                sensorOut.postDelayed(this, 200)
            }
        }
        sensorTick = tick
        sensorOut.post(tick)
    }

    private fun toggleSteering() {
        if (steerTick != null) { stopSteering(); return }
        steering.start()
        steerButton.text = "Stop"
        // The screen stays on while the test runs.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val until = System.currentTimeMillis() + 10 * 60_000
        val tick = object : Runnable {
            override fun run() {
                steerOut.text = steering.text()
                if (System.currentTimeMillis() > until) { stopSteering(); return }
                steerOut.postDelayed(this, 100)
            }
        }
        steerTick = tick
        steerOut.post(tick)
    }

    private fun stopSteering() {
        steerTick?.let { steerOut.removeCallbacks(it) }
        steerTick = null
        steering.stop()
        steerButton.text = "Start"
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun stopSensors() {
        sensorTick?.let { sensorOut.removeCallbacks(it) }
        sensorTick = null
        probe.stop()
    }

    override fun onStop() {
        stopSensors()
        stopSteering()
        shiftTick?.let { shiftStatus.removeCallbacks(it) }
        shiftTick = null
        ShiftRuntime.release(ShiftRuntime.SETTINGS)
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
        obcLog.text = ShiftLog.recent().filter { !it.contains("keep-alives so far") }.joinToString("\n").ifEmpty { "–" }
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

        /** QR code in the Connected card: small enough that the whole card fits the Karoo 3 screen without scrolling. */
        private const val QR_DP = 160

        // Homewind colours, as in the fields.
        private const val GREEN = 0xFF06BB60.toInt()
        private const val ORANGE = 0xFFFC9300.toInt()
        private const val PINK = 0xFFF00F66.toInt()
        private const val CONTROL = 0xFF1E1E2A.toInt()
        private const val MUTED = 0xB3FFFFFF.toInt()
    }
}
