package io.homewind.karoo.light.setup

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import io.homewind.karoo.Prefs
import io.homewind.karoo.core.FanMode
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.light.logic.FanConst
import io.homewind.karoo.light.logic.FanModeRules
import io.homewind.karoo.light.logic.HrRange
import io.homewind.karoo.light.logic.HybridBlock

/**
 * The ride-relevant settings of Homewind Light as plain views: fan mode, heart rate range
 * (limits 50..200, gap 10, "Take from Karoo profile"), FTP (from the Karoo profile or a manual
 * value) and cool-down. Every change is stored at once and the running engine follows.
 * Used by the app's settings screen and by the compact screen the "Homewind Light settings"
 * field opens during a ride ([LightSettingsActivity]).
 */
class LightControls(private val activity: Activity, private val box: LinearLayout) {
    private var shown: Any? = null

    /** Redraws when a value changed (also from plus, minus, mode in a ride). Call about once a second. */
    fun refresh() {
        val s = LightRuntime.settings(activity)
        val hybrid = LightRuntime.hybridBlock(activity)
        val rangeSet = Prefs.lightRange(activity).value != null
        val profile = LightRuntime.profile.value
        val manualFtp = Prefs.lightFtp(activity).value
        val key = listOf(s, hybrid, rangeSet, profile, manualFtp)
        if (key == shown) return
        shown = key
        box.removeAllViews()

        box.addView(heading("Fan mode"))
        val modes = FanMode.entries.toList()
        box.addView(
            segments(modes.map { it.label }, modes.indexOf(s.mode)) { i ->
                // Hybrid stays unselected while it is blocked; the reason is shown below.
                if (!(modes[i] == FanMode.HYBRID && LightRuntime.hybridBlock(activity) != HybridBlock.NONE)) Prefs.setLightFanMode(activity, modes[i])
                refresh()
            },
            block(4),
        )
        box.addView(
            text(
                when (s.mode) {
                    FanMode.PURE -> "Pure: the fan follows your heart rate directly."
                    FanMode.SMART -> "Smart: follows heart rate, and cools down slowly after hard efforts."
                    FanMode.HYBRID -> "Hybrid: like Smart, and power raises the fan before the heart rate follows."
                },
                13f, color = MUTED,
            ),
        )
        if (hybrid != HybridBlock.NONE) {
            box.addView(text("Hybrid is not available: ${hybrid.text}." + (if (s.mode == FanMode.HYBRID) " It runs as Smart." else ""), 13f, bold = true, color = ORANGE))
        }

        box.addView(heading("Heart rate range"))
        box.addView(stepper("From", "${s.range.min} bpm", { setRange(s.range.withMin(s.range.min - 5)) }, { setRange(s.range.withMin(s.range.min + 5)) }), block(6))
        box.addView(stepper("To", "${s.range.max} bpm", { setRange(s.range.withMax(s.range.max - 5)) }, { setRange(s.range.withMax(s.range.max + 5)) }), block(6))
        box.addView(text("The fan starts at the lower value and reaches full speed at the upper one.", 13f, color = MUTED))
        if (!rangeSet) box.addView(text("Not set yet: taken from the heart rate zones of your Karoo profile as soon as the profile is read (else 80 to 160).", 13f, color = MUTED))
        if (!s.range.hybridSpanOk) box.addView(text("Under 30 bpm between the two values: Hybrid is not available.", 13f, color = ORANGE))
        box.addView(
            button(if (profile == null) "Take from Karoo profile (not read yet)" else "Take from Karoo profile") {
                LightRuntime.rangeFromProfile(activity)
                refresh()
            },
            block(6),
        )

        box.addView(heading("FTP (Hybrid)"))
        val profileFtp = profile?.ftp ?: 0
        box.addView(
            segments(listOf("From Karoo profile", "Manual"), if (manualFtp > 0) 1 else 0) { i ->
                if (i == 0) Prefs.setLightFtp(activity, 0)
                else if (Prefs.lightFtp(activity).value == 0) Prefs.setLightFtp(activity, FanModeRules.ftpUsed(profileFtp) ?: FanConst.FTP_DEFAULT_W)
                refresh()
            },
            block(4),
        )
        if (manualFtp > 0) {
            box.addView(stepper("FTP", "$manualFtp W", { Prefs.setLightFtp(activity, manualFtp - 5); refresh() }, { Prefs.setLightFtp(activity, manualFtp + 5); refresh() }), block(6))
            box.addView(text("Manual value, 100 to 500 W. It is used instead of the Karoo profile.", 13f, color = MUTED))
        } else {
            val used = FanModeRules.ftpUsed(profileFtp)
            box.addView(
                text(
                    when {
                        profile == null -> "Karoo profile not read yet."
                        used == null -> "No FTP in your Karoo profile: set it there, or choose Manual."
                        used != profileFtp -> "$used W is used (your Karoo profile says $profileFtp W; the range is 100 to 500 W)."
                        else -> "$used W, from your Karoo profile."
                    },
                    14f, color = if (profile != null && used == null) ORANGE else Color.WHITE,
                ),
            )
        }

        box.addView(heading("Cool-down (Smart, Hybrid)"))
        box.addView(
            segments(FanModeRules.COOLDOWN_LABELS, s.cooldown - FanConst.COOLDOWN_MIN) { i ->
                Prefs.setLightCooldown(activity, i + FanConst.COOLDOWN_MIN)
                refresh()
            },
            block(4),
        )
        box.addView(text("How slowly the fan falls after an effort: XS fast to XL slow. Also the speed of the cool-down after a ride.", 13f, color = MUTED))
    }

    private fun setRange(range: HrRange) {
        Prefs.setLightRange(activity, range)
        refresh()
    }

    // ---- Views: large touch targets for the Karoo ------------------------------------------------

    private fun text(value: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun heading(value: String) = text(value, 16f, bold = true).apply { setPadding(0, dp(18), 0, dp(2)) }

    private fun rounded(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(8).toFloat() }

    private fun button(label: String, onClick: () -> Unit) = TextView(activity).apply {
        text = label
        textSize = 17f
        setTextColor(Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        background = rounded(CONTROL)
        minHeight = dp(56)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** One row of equal buttons, one selected. */
    private fun segments(labels: List<String>, selected: Int, onPick: (Int) -> Unit) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        labels.forEachIndexed { i, label ->
            addView(
                TextView(activity).apply {
                    text = label
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    background = rounded(if (i == selected) GREEN else CONTROL)
                    minHeight = dp(56)
                    isClickable = true
                    setOnClickListener { onPick(i) }
                },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(6) },
            )
        }
    }

    /** "From   −  110 bpm  +". */
    private fun stepper(label: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(text(label, 16f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(button("−") { onMinus() }, LinearLayout.LayoutParams(dp(64), WRAP_CONTENT))
        addView(text(value, 17f, bold = true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(100), WRAP_CONTENT))
        addView(button("+") { onPlus() }, LinearLayout.LayoutParams(dp(64), WRAP_CONTENT))
    }

    private fun block(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private companion object {
        const val GREEN = 0xFF06BB60.toInt()
        const val ORANGE = 0xFFFC9300.toInt()
        const val CONTROL = 0xFF1E1E2A.toInt()
        const val MUTED = 0xB3FFFFFF.toInt()
    }
}

/**
 * Compact Homewind Light settings for the ride: opened by a tap on the "Homewind Light settings"
 * field, back returns to the ride. Changes apply at once.
 */
class LightSettingsActivity : Activity() {
    private var controls: LightControls? = null
    private var tick: Runnable? = null
    private lateinit var box: LinearLayout

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (16 * d).toInt())
            setBackgroundColor(Color.BLACK)
        }
        root.addView(
            TextView(this).apply {
                text = "Homewind Light"
                textSize = 20f
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(box)
        if (Prefs.lightMode(this).value) {
            controls = LightControls(this, box)
        } else {
            box.addView(
                TextView(this).apply {
                    text = "Homewind Light only. Fans are controlled by a Homewind device; change its settings in the Homewind web UI."
                    textSize = 15f
                    setTextColor(0xB3FFFFFF.toInt())
                    setPadding(0, (12 * d).toInt(), 0, 0)
                },
            )
        }
        root.addView(
            TextView(this).apply {
                text = "Close"
                textSize = 17f
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply { setColor(0xFF1E1E2A.toInt()); cornerRadius = 8 * d }
                minHeight = (56 * d).toInt()
                isClickable = true
                setOnClickListener { finishAndRemoveTask() }
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (20 * d).toInt() },
        )
        setContentView(android.widget.ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(root) })
    }

    override fun onStart() {
        super.onStart()
        val t = object : Runnable {
            override fun run() {
                controls?.refresh()
                box.postDelayed(this, 1_000)
            }
        }
        tick = t
        box.post(t)
    }

    override fun onStop() {
        tick?.let { box.removeCallbacks(it) }
        tick = null
        super.onStop()
    }
}
