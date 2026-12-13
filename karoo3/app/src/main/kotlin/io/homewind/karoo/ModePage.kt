package io.homewind.karoo

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import io.homewind.karoo.core.FanDot
import io.homewind.karoo.core.SettingsRules
import io.homewind.karoo.core.SettingsRules.Tone
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.light.setup.FanStore
import io.homewind.karoo.light.setup.FansActivity
import io.homewind.karoo.shift.ShiftRuntime
import io.homewind.karoo.ui.ViewKit

/**
 * The page of one mode: "Homewind Karoo" (this Karoo controls the fans) or "Homewind Companion"
 * (a Homewind device does). Top: status line, "Use this mode" on the page of the mode that is
 * not in use, and on the Karoo page the fans on/off switch. Middle: [SettingsControls]. Bottom
 * ([full] only): the fans with their state and "Setup fans", or the device with its QR code and
 * "Setup".
 *
 * Without [full] it is the compact screen the settings field opens in a ride.
 */
class ModePage(private val activity: Activity, private val karoo: Boolean, private val full: Boolean) {
    private val kit = ViewKit(activity)
    private val port: SettingsPort = if (karoo) KarooPort(activity) else CompanionPort(activity)
    private val head = kit.column()
    private val box = kit.column()
    private val foot = kit.column()
    private lateinit var scroll: ScrollView
    private val controls = SettingsControls(kit, box, port) { overlay ->
        val v = if (overlay) View.GONE else View.VISIBLE
        head.visibility = v
        foot.visibility = v
        scroll.scrollTo(0, 0)
    }
    private var headShown: Any? = null
    private var footShown: Any? = null
    private var held = false
    private var tick: Runnable? = null

    /** Own keys: a page that closes must not take the hold of the one that opens. */
    private val holdKey = "settings-page-" + System.identityHashCode(this)

    private val title = if (karoo) KAROO else COMPANION

    private fun inUse() = Prefs.lightMode(activity).value == karoo

    fun create() {
        val root = kit.root()
        root.addView(head)
        root.addView(box)
        root.addView(foot)
        scroll = ScrollView(activity).apply { setBackgroundColor(Color.BLACK); addView(root) }
        activity.setContentView(scroll)
    }

    fun start() {
        port.start()
        if (karoo && full) LightRuntime.watchSensors(holdKey)
        hold()
        // Virtual Shifting stays up while the pages behind the start screen are open (as in 1.6.2, one screen).
        if (full) {
            ShiftRuntime.attach(activity)
            ShiftRuntime.acquire(holdKey)
        }
        val t = object : Runnable {
            override fun run() {
                refresh()
                scroll.postDelayed(this, 1_000)
            }
        }
        tick = t
        scroll.post(t)
    }

    fun stop() {
        tick?.let { scroll.removeCallbacks(it) }
        tick = null
        port.stop()
        if (karoo && full) LightRuntime.unwatchSensors(holdKey)
        if (full) ShiftRuntime.release(holdKey)
        if (held) HomewindRuntime.release(holdKey)
        held = false
    }

    /** Back closes an open overlay first. */
    fun back(): Boolean = controls.back()

    /** While the Karoo page is open the engine runs, for the fans' state only: it controls them in a ride. */
    private fun hold() {
        val want = karoo && inUse()
        if (want && !held) HomewindRuntime.acquire(activity, holdKey)
        if (!want && held) HomewindRuntime.release(holdKey)
        held = want
    }

    private fun refresh() {
        head()
        controls.refresh()
        if (full) foot() else if (footShown == null) {
            footShown = true
            foot.addView(kit.button("Close") { activity.finishAndRemoveTask() }, kit.block(20))
        }
    }

    // ---- Top ---------------------------------------------------------------------------------

    private fun karooNow(): SettingsRules.KarooNow {
        val f = HomewindRuntime.field.value
        val fans = FanStore.entries(activity).second
        val engine = f.light
        return SettingsRules.KarooNow(
            active = inUse(),
            demo = Prefs.demoMode(activity).value,
            engine = engine,
            link = f.link,
            fans = fans.count { it?.enabled == true },
            lost = if (engine) fans.indices.count { fans[it]?.enabled == true && f.hw.fans.getOrNull(it) == FanDot.ERROR } else 0,
            switchOn = LightRuntime.fansOn.value,
            riding = LightRuntime.riding,
            controlling = LightRuntime.controlling,
            pct = f.hw.shownPct,
            heartRate = f.hw.heartRate,
        )
    }

    private fun companionStatus(): Pair<String, Tone> {
        val p = port as CompanionPort
        val host = Prefs.host(activity)
        return when {
            host == null -> "No device set up" to Tone.WARN
            p.reachable -> "Connected · ${Prefs.name(activity) ?: host}" to Tone.GOOD
            else -> p.problem to (if (p.problem == "Checking…") Tone.MUTED else Tone.WARN)
        }
    }

    private fun head() {
        val status = if (karoo) SettingsRules.karooStatus(karooNow()) else companionStatus()
        val use = inUse()
        val demo = Prefs.demoMode(activity).value
        val switchOn = LightRuntime.fansOn.value
        val riding = LightRuntime.riding
        val key = listOf(status, use, demo, switchOn, riding)
        if (key == headShown) return
        headShown = key
        head.removeAllViews()
        head.addView(kit.title(title))
        head.addView(kit.text(status.first, 15f, bold = true, color = kit.color(status.second)))
        if (karoo && status.first == "No HR") head.addView(kit.hint("Check that the sensor is on in your ride profile."))
        if (demo) head.addView(kit.banner("DEMO MODE ON · fields show a simulated ride"), kit.block(4))
        if (!use) {
            head.addView(
                kit.button("Use this mode", primary = true) {
                    Modes.use(activity, karoo)
                    hold()
                    headShown = null
                    refresh()
                },
                kit.block(10),
            )
            head.addView(
                kit.hint(
                    if (karoo) "$COMPANION is in use. Only one controls the fans: switching ends the connection to the device."
                    else "$KAROO is in use. Switching turns its fans off at once; the device controls the fans then.",
                ),
            )
        } else if (karoo) {
            head.addView(
                kit.segments(listOf("Fans ON", "Fans OFF"), if (switchOn) 0 else 1) { i ->
                    if ((i == 0) != LightRuntime.fansOn.value) LightRuntime.toggleFans()
                    refresh()
                },
                kit.block(10),
            )
            head.addView(
                kit.hint(
                    (if (switchOn) "OFF switches the fans off at once; they stay off." else "Fans stay off until you switch them on.") +
                        " Every ride starts with ON." + (if (riding) "" else " Outside a ride the fans are off: they start with your ride."),
                ),
            )
        }
    }

    // ---- Bottom -------------------------------------------------------------------------------

    private fun foot() {
        if (karoo) fans() else device()
    }

    private fun openFans(slot: Int? = null) {
        activity.startActivity(Intent(activity, FansActivity::class.java).apply { if (slot != null) putExtra(FansActivity.EXTRA_SLOT, slot) })
    }

    private fun fans() {
        val f = HomewindRuntime.field.value
        val (brand, entries) = FanStore.entries(activity)
        val engine = f.light && inUse()
        val dots = if (engine) f.hw.fans else emptyList()
        val sensorRows = LightRuntime.sensorRows()
        val key = listOf(brand, entries, engine, dots, sensorRows)
        if (key == footShown) return
        footShown = key
        foot.removeAllViews()
        // The Karoo's own sensors, read-only: what Hybrid's preconditions are judged by.
        foot.addView(kit.heading("Sensors"))
        for ((kind, text, missing) in sensorRows) {
            foot.addView(
                kit.card(kind.label, text, detailColor = if (missing) ViewKit.ORANGE else Color.WHITE, dot = if (missing) ViewKit.ORANGE else if (text.endsWith("connected")) ViewKit.GREEN else ViewKit.BADGE_GREY, onClick = null),
                kit.block(8),
            )
        }
        foot.addView(kit.hint("Sensors are added in the Karoo's sensor settings and must be switched on in the ride profile you use with Homewind. Hybrid needs a heart rate sensor and a power meter (or trainer); they connect when you ride."))
        foot.addView(kit.heading("Fans"))
        val set = entries.withIndex().filter { it.value != null }
        if (set.isEmpty()) {
            foot.addView(kit.warn("No fans set up yet. Add up to four Xiaomi or Dyson fans."))
        }
        for ((i, e) in set) {
            val (label, tone) = SettingsRules.fanStatus(e!!.enabled, engine, dots.getOrNull(i))
            foot.addView(
                kit.card(e.label, "${brand.label} · $label", detailColor = kit.color(tone), dot = if (tone == Tone.MUTED || tone == Tone.NORMAL) ViewKit.BADGE_GREY else kit.color(tone)) { openFans(i) },
                kit.block(8),
            )
        }
        foot.addView(kit.button("Setup fans", primary = set.isEmpty()) { openFans() }, kit.block(10))
        if (set.any { SettingsRules.fanStatus(it.value!!.enabled, engine, dots.getOrNull(it.index)).first == "Not reachable" }) {
            foot.addView(kit.warn("A fan does not answer: is it plugged in and on the same Wi-Fi? Tap it to test or find it again."))
        }

        foot.addView(kit.heading("Good to know"))
        foot.addView(kit.hint("Fans start when a ride is recorded (also while it is paused). After the ride they cool down and switch off."))
        foot.addView(kit.hint("The Karoo turns Wi-Fi off when a ride starts. Tap a Homewind field that says Wi-Fi off to turn it back on; without Wi-Fi the fans get no commands."))
        foot.addView(kit.hint("Without heart rate the fans go off. If a field says No HR in a ride, check that the sensor is on in your ride profile."))
        foot.addView(kit.warn("If a $COMPANION drives the same fans, remove them there. Two controllers fight over the fan speed."))
        foot.addView(kit.hint("If the Karoo ends the app during a ride, the fans keep their last speed until Homewind starts again."))
        foot.addView(kit.hint("The fields for sensors, apps and trainer need a $COMPANION."))
    }

    private fun device() {
        val p = port as CompanionPort
        val host = Prefs.host(activity)
        val name = Prefs.name(activity)
        val key = listOf(host, name, p.reachable, p.problem)
        if (key == footShown) return
        footShown = key
        foot.removeAllViews()
        foot.addView(kit.heading("Homewind Device"))
        if (host == null) {
            foot.addView(kit.warn("No device set up yet."))
        } else {
            foot.addView(
                kit.card(name ?: "Homewind", if (p.reachable) host else "$host · ${p.problem}", detailColor = if (p.reachable) ViewKit.MUTED else ViewKit.ORANGE, dot = if (p.reachable) ViewKit.GREEN else ViewKit.ORANGE, onClick = null),
                kit.block(6),
            )
            if (p.reachable) {
                val size = kit.dp(QR_DP)
                foot.addView(kit.hint("Scan to open the device's web UI on your phone: sensors, fans, updates."), kit.block(6))
                foot.addView(
                    ImageView(activity).apply { setImageBitmap(Qr.bitmap(Qr.webUiUrl(host), size)) },
                    LinearLayout.LayoutParams(size, size).apply { topMargin = kit.dp(6); gravity = Gravity.CENTER_HORIZONTAL },
                )
            }
        }
        foot.addView(kit.button("Setup", primary = host == null) { activity.startActivity(Intent(activity, ConnectActivity::class.java)) }, kit.block(10))
        foot.addView(kit.hint("Search for a device or type its address."))

        foot.addView(kit.heading("Good to know"))
        foot.addView(kit.hint("Karoo and device must be on the same Wi-Fi. The Karoo turns Wi-Fi off when a ride starts; tap a Homewind field that says Wi-Fi off to turn it back on."))
        foot.addView(kit.hint("Changes made here go to the device at once. Its web UI and touch display show them too."))
        foot.addView(kit.warn("If $KAROO drives the same fans, only use one of the two. Two controllers fight over the fan speed."))
    }

    companion object {
        const val KAROO = "Homewind Karoo"
        const val COMPANION = "Homewind Companion"
        private const val QR_DP = 160
    }
}

/** Page "Homewind Karoo": mode, cooldown, heart rate, FTP, the fans and their setup. */
class KarooActivity : Activity() {
    private lateinit var page: ModePage

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = ModePage(this, karoo = true, full = true).also { it.create() }
    }

    override fun onStart() {
        super.onStart()
        page.start()
    }

    override fun onStop() {
        page.stop()
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!page.back()) finish()
    }
}

/** Page "Homewind Companion": the device's mode, cooldown, heart rate and FTP, its QR code and "Setup". */
class CompanionActivity : Activity() {
    private lateinit var page: ModePage

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = ModePage(this, karoo = false, full = true).also { it.create() }
    }

    override fun onStart() {
        super.onStart()
        page.start()
    }

    override fun onStop() {
        page.stop()
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!page.back()) finish()
    }
}
