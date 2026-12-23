package io.homewind.karoo

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import io.homewind.karoo.core.FanDot
import io.homewind.karoo.core.SettingsRules
import io.homewind.karoo.core.SettingsRules.Tone
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.light.setup.FanStore
import io.homewind.karoo.light.setup.FansActivity
import io.homewind.karoo.shift.ShiftRuntime
import io.homewind.karoo.ui.Info
import io.homewind.karoo.ui.ViewKit

/**
 * The page of one mode: "Homewind Karoo" (this Karoo controls the fans) or "Homewind Companion"
 * (a Homewind device does). A plain settings page, same build for both (layout 2026-12-21): title
 * and status line ("In use" for the mode in use; the mode is chosen on the start screen), then
 * section cards. Karoo: Fans (ON / OFF, the fans, "Setup fans"), Fan control ([SettingsControls]),
 * Sensors. Companion: Homewind device first (state, "In use", web interface QR, "Change device";
 * no status line, the card says it), then Fan control.
 *
 * Without [full] it is the compact screen the settings field opens in a ride.
 */
class ModePage(private val activity: Activity, private val karoo: Boolean, private val full: Boolean) {
    private val kit = ViewKit(activity)
    private val port: SettingsPort = if (karoo) KarooPort(activity) else CompanionPort(activity)
    private val head = kit.column()
    /** Between the head and the shared controls: on the Karoo page the fans card. */
    private val mid = kit.column()
    /** The shared controls; on the full pages a section card "Fan control". */
    private val box = if (full) kit.section() else kit.column()
    private val foot = kit.column()
    private lateinit var scroll: ScrollView
    private val controls = SettingsControls(kit, box, port, explain = full) { overlay ->
        val v = if (overlay) View.GONE else View.VISIBLE
        head.visibility = v
        mid.visibility = v
        foot.visibility = v
        scroll.scrollTo(0, 0)
    }
    private var headShown: Any? = null
    private var footShown: Any? = null
    private var midShown: Any? = null
    private var held = false
    private var tick: Runnable? = null

    /** Own keys: a page that closes must not take the hold of the one that opens. */
    private val holdKey = "settings-page-" + System.identityHashCode(this)

    private val title = if (karoo) KAROO else COMPANION

    private fun inUse() = Prefs.lightMode(activity).value == karoo

    fun create() {
        val root = kit.root()
        root.addView(head)
        root.addView(mid)
        root.addView(box, kit.block(if (full) 12 else 0))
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
        if (full) {
            if (karoo) {
                fans()
                sensors()
            } else {
                device()
            }
        } else if (footShown == null) {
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

    private fun head() {
        val status = if (karoo) SettingsRules.karooStatus(karooNow()) else null
        val use = inUse()
        val demo = Prefs.demoMode(activity).value
        val switchOn = LightRuntime.fansOn.value
        val key = listOf(status, use, demo, switchOn)
        if (key == headShown) return
        headShown = key
        head.removeAllViews()
        // The mode is chosen on the start screen (popup on the other tile); this page only shows it.
        head.addView(kit.infoRow(title, if (!full) null else if (karoo) Info.KAROO else Info.COMPANION, size = if (full) 17f else 20f, top = 0))
        // Companion: the device card right below says the same (state, "In use"), so no status line.
        if (status != null) {
            // "Ready – starts with your ride" does not fit beside "In use" on 240 dp: second half below.
            val parts = status.first.split(" – ", limit = 2)
            head.addView(kit.statusLine(parts[0], kit.color(status.second), inUse = use))
            if (parts.size > 1) head.addView(kit.hint(parts[1].replaceFirstChar { it.uppercase() } + "."))
        }
        if (status?.first == "No HR") head.addView(kit.hint("Check that the sensor is on in your ride profile."))
        if (demo) head.addView(kit.banner("DEMO MODE ON · fields show a simulated ride"), kit.block(4))
        // In a ride (compact screen) there is no Fans card: the switch sits right here.
        if (!full && karoo && use) head.addView(fansSwitch(switchOn), kit.block(8))
    }

    private fun fansSwitch(on: Boolean) = kit.segments(listOf("Fans ON", "Fans OFF"), if (on) 0 else 1) { i ->
        if ((i == 0) != LightRuntime.fansOn.value) LightRuntime.toggleFans()
        refresh()
    }

    // ---- Cards below the head ------------------------------------------------------------------

    private fun openFans(slot: Int? = null) {
        activity.startActivity(Intent(activity, FansActivity::class.java).apply { if (slot != null) putExtra(FansActivity.EXTRA_SLOT, slot) })
    }

    /** Karoo page, first card: Fans ON / OFF (mode in use), the fans with their state, "Setup fans". */
    private fun fans() {
        val f = HomewindRuntime.field.value
        val (brand, entries) = FanStore.entries(activity)
        val use = inUse()
        val engine = f.light && use
        val dots = if (engine) f.hw.fans else emptyList()
        val switchOn = LightRuntime.fansOn.value
        val key = listOf(brand, entries, engine, dots, use, switchOn)
        if (key == midShown) return
        midShown = key
        mid.removeAllViews()
        val card = kit.section()
        mid.addView(card, kit.block(12))
        card.addView(kit.sectionLabel("Fans"))
        if (use) {
            card.addView(fansSwitch(switchOn), kit.block(8))
        }
        val set = entries.withIndex().filter { it.value != null }
        if (set.isEmpty()) card.addView(kit.warn("No fans set up yet."), kit.block(8))
        set.forEachIndexed { n, (i, e) ->
            if (n > 0) card.addView(kit.divider(), kit.dividerBlock(0))
            val (label, tone) = SettingsRules.fanStatus(e!!.enabled, engine, dots.getOrNull(i))
            card.addView(
                kit.card(e.label, "${brand.label} · $label", detailColor = kit.color(tone), dot = if (tone == Tone.MUTED || tone == Tone.NORMAL) ViewKit.BADGE_GREY else kit.color(tone), plain = true) { openFans(i) },
                kit.block(if (n == 0) 6 else 0),
            )
        }
        card.addView(kit.button("Setup fans", primary = set.isEmpty()) { openFans() }, kit.block(10))
        if (set.any { SettingsRules.fanStatus(it.value!!.enabled, engine, dots.getOrNull(it.index)).first == "Not reachable" }) {
            card.addView(kit.warn("A fan does not answer. Tap it to test."), kit.block(4))
        }
    }

    /** Karoo page, last card: the Karoo's own sensors, read-only (what Hybrid's preconditions are judged by). */
    private fun sensors() {
        val sensorRows = LightRuntime.sensorRows()
        if (sensorRows == footShown) return
        footShown = sensorRows
        foot.removeAllViews()
        val card = kit.section()
        foot.addView(card, kit.block(12))
        card.addView(kit.cardHeader("Sensors", Info.SENSORS))
        sensorRows.forEachIndexed { n, (kind, text, missing) ->
            if (n > 0) card.addView(kit.divider(), kit.dividerBlock(0))
            card.addView(
                kit.card(kind.label, text, detailColor = if (missing) ViewKit.ORANGE else ViewKit.MUTED, dot = if (missing) ViewKit.ORANGE else if (text.endsWith("connected")) ViewKit.GREEN else ViewKit.BADGE_GREY, plain = true, onClick = null),
            )
        }
    }

    /**
     * Companion page, first card: the device with its state and "In use", its web interface (QR
     * code) and "Change device". Takes the place of a status line (same information).
     */
    private fun device() {
        val p = port as CompanionPort
        val host = Prefs.host(activity)
        val name = Prefs.name(activity)
        val use = inUse()
        val key = listOf(host, name, p.reachable, p.problem, use)
        if (key == midShown) return
        midShown = key
        mid.removeAllViews()
        val card = kit.section()
        mid.addView(card, kit.block(8))
        card.addView(kit.cardHeader("Homewind device", Info.DEVICE))
        if (host == null) {
            card.addView(kit.warn("No device set up yet."), kit.block(6))
            card.addView(kit.button("Set up Homewind", primary = true) { activity.startActivity(Intent(activity, ConnectActivity::class.java)) }, kit.block(10))
            return
        }
        val checking = p.problem == "Checking…"
        card.addView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    kit.card(
                        name ?: "Homewind",
                        if (p.reachable) host else p.problem, // green dot = connected; one line on 240 dp
                        detailColor = if (p.reachable || checking) ViewKit.MUTED else ViewKit.ORANGE,
                        dot = if (p.reachable) ViewKit.GREEN else if (checking) ViewKit.BADGE_GREY else ViewKit.ORANGE,
                        plain = true,
                        onClick = null,
                    ),
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                if (use) addView(kit.text("In use", 13f, bold = true, color = ViewKit.GREEN))
            },
            kit.block(4),
        )
        card.addView(kit.divider(), kit.dividerBlock(0))
        // The QR code of the web interface opens full screen (was drawn on this page).
        card.addView(kit.card("Web interface", "Show the QR code", plain = true) { activity.startActivity(Intent(activity, QrActivity::class.java)) })
        card.addView(kit.divider(), kit.dividerBlock(0))
        card.addView(kit.card("Change device", "Connect another Homewind", plain = true) { activity.startActivity(Intent(activity, ConnectActivity::class.java)) })
    }

    companion object {
        const val KAROO = "Homewind Karoo"
        const val COMPANION = "Homewind Companion"
    }
}

/** Page "Homewind Karoo": the fans, then mode, cooldown, heart rate and FTP, then the sensors. */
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

/** Page "Homewind Companion": the device, then its mode, cooldown, heart rate and FTP. */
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
