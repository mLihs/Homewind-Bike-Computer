package io.homewind.karoo.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.homewind.karoo.core.SettingsRules.Tone

/**
 * Plain views for the settings screens, drawn by hand so they do not take the Karoo's grey
 * theme. Touch targets are 56 dp high: the Karoo is used with gloves and on the bike.
 */
class ViewKit(private val context: Context) {
    fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    /** The root of a page: black, padded. */
    fun root() = column().apply {
        setPadding(dp(14), dp(8), dp(14), dp(16)) // the Karoo 3 screen is 240 x 400 dp
        setBackgroundColor(Color.BLACK)
    }

    /** A section card: light grey on the black page, padded; children go inside. */
    fun section() = column().apply {
        background = rounded(SECTION, 10)
        setPadding(dp(12), dp(10), dp(12), dp(12))
    }

    fun block(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    fun text(value: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(3), 0, dp(3))
    }

    fun title(value: String) = text(value, 20f, bold = true)

    fun heading(value: String) = text(value, 16f, bold = true).apply { setPadding(0, dp(18), 0, dp(2)) }

    /**
     * A heading whose whole row opens [info] (ⓘ at the right, row at least 48 dp high). Without
     * [info] it is a plain heading (ride page: no explanations).
     */
    fun infoRow(label: String, info: Info?, size: Float = 16f, top: Int = 10): View {
        if (info == null) return if (size >= 20f) title(label) else heading(label)
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(0, dp(top), 0, 0)
            addView(text(label, size, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            // Drawn, not a font glyph: the Karoo's font may lack ⓘ.
            addView(
                TextView(context).apply {
                    text = "i"
                    textSize = 15f
                    setTextColor(MUTED)
                    setTypeface(Typeface.SERIF, Typeface.BOLD_ITALIC)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(2), MUTED)
                    }
                },
                LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(8) },
            )
            isClickable = true
            contentDescription = "$label, info"
            setOnClickListener { info.show(context) }
        }
    }

    /** Help text under a control. */
    fun hint(value: String) = text(value, 13f, color = MUTED)

    /** Something the rider should know or do. */
    fun warn(value: String) = text(value, 13f, bold = true, color = ORANGE)

    fun color(tone: Tone): Int = when (tone) {
        Tone.GOOD -> GREEN
        Tone.NORMAL -> Color.WHITE
        Tone.WARN -> ORANGE
        Tone.MUTED -> MUTED
    }

    fun rounded(color: Int, radius: Int = 8) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    /** Primary = the next step (pink). A disabled button is dimmed and does nothing. */
    fun button(label: String, primary: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 17f
        setTextColor(Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        background = rounded(if (primary) PINK else CONTROL)
        minHeight = dp(56)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        if (enabled) {
            isClickable = true
            setOnClickListener { onClick() }
        } else {
            alpha = DISABLED_ALPHA
        }
    }

    /** One row of equal buttons, one selected (−1 = none). [disabled] ones are dimmed and do nothing. */
    fun segments(labels: List<String>, selected: Int, disabled: Set<Int> = emptySet(), onPick: (Int) -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false // a label with two lines must not push its button down
        labels.forEachIndexed { i, label ->
            addView(
                TextView(context).apply {
                    text = label
                    textSize = 15f
                    setTextColor(if (i == selected) Color.BLACK else Color.WHITE)
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    background = rounded(if (i == selected) GREEN else CONTROL)
                    minHeight = dp(56)
                    if (i in disabled) {
                        alpha = DISABLED_ALPHA
                    } else {
                        isClickable = true
                        setOnClickListener { onPick(i) }
                    }
                },
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { if (i > 0) marginStart = dp(6) },
            )
        }
    }

    /** Label on its own line, below it "−  110 bpm  +": beside each other they do not fit in a card on 240 dp. */
    fun stepper(label: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit) = column().apply {
        addView(text(label, 15f, bold = true))
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(button("−") { onMinus() }, LinearLayout.LayoutParams(dp(56), WRAP_CONTENT))
                addView(text(value, 17f, bold = true).apply { gravity = Gravity.CENTER; maxLines = 1 }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(button("+") { onPlus() }, LinearLayout.LayoutParams(dp(56), WRAP_CONTENT))
            },
            block(4),
        )
    }

    /** A card that opens something: title, value line, "›" on the right. [dot]: a status dot before the title. */
    fun card(title: String, detail: String, detailColor: Int = MUTED, dot: Int? = null, plain: Boolean = false, onClick: (() -> Unit)?) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        // plain: a row inside a section card (no background of its own).
        if (plain) setPadding(0, dp(4), 0, dp(4)) else {
            background = rounded(CONTROL)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        minimumHeight = dp(if (plain) 52 else 60)
        if (dot != null) {
            addView(
                View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(dot) } },
                LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(10) },
            )
        }
        addView(
            column().apply {
                addView(text(title, 16f, bold = true))
                addView(text(detail, 14f, color = detailColor))
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        if (onClick != null) {
            addView(text("›", 24f, bold = true, color = MUTED))
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    /**
     * A big start tile: the name, below it the status badge and, for the mode in use, "In use".
     * [framed] false: no own card (the caller frames it together with what hangs below it).
     */
    fun tile(title: String, status: Pair<String, Int>, inUse: Boolean, framed: Boolean = true, icon: Int? = null, onClick: () -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (framed) background = rounded(SECTION, 10)
        setPadding(dp(12), dp(12), dp(12), dp(14))
        if (icon != null) {
            addView(
                ImageView(context).apply {
                    setImageResource(icon)
                    setColorFilter(if (inUse) GREEN else MUTED)
                },
                LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) },
            )
        }
        addView(
            column().apply {
                addView(text(title, 16f, bold = true))
                addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(badge().also { setBadge(it, status.first, status.second) })
                        if (inUse) {
                            addView(
                                text("In use", 13f, bold = true, color = GREEN),
                                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(10) },
                            )
                        }
                    },
                    block(6),
                )
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        addView(text("›", 24f, bold = true, color = MUTED)) // opens the mode's page
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** Small caps label at the top of a section card. */
    fun sectionLabel(value: String) = text(value.uppercase(), 12f, bold = true, color = MUTED).apply { letterSpacing = 0.08f }

    /** [sectionLabel] with one ⓘ for the whole card; the row opens [info]. Without [info]: the label alone. */
    fun cardHeader(label: String, info: Info?): View {
        if (info == null) return sectionLabel(label)
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
            addView(sectionLabel(label), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(
                TextView(context).apply {
                    text = "i"
                    textSize = 15f
                    setTextColor(MUTED)
                    setTypeface(Typeface.SERIF, Typeface.BOLD_ITALIC)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(2), MUTED)
                    }
                },
                LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(8) },
            )
            isClickable = true
            contentDescription = "$label, info"
            setOnClickListener { info.show(context) }
        }
    }

    /** Status line of a page: coloured dot, text, and "In use" at the right for the mode in use. */
    fun statusLine(value: String, color: Int, inUse: Boolean) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) } },
            LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) },
        )
        addView(text(value, 15f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (inUse) addView(text("In use", 13f, bold = true, color = GREEN))
    }

    /** Half-width value tile ("Heart rate · bpm" / "120–175"); two of them go in [pair]. */
    fun halfTile(label: String, value: String, valueColor: Int = Color.WHITE, onClick: (() -> Unit)?) = column().apply {
        background = rounded(CONTROL)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(8), dp(10), dp(8))
        minimumHeight = dp(60)
        addView(text(label, 13f, color = MUTED).apply { setPadding(0, 0, 0, 0); maxLines = 1 })
        addView(text(value, 16f, bold = true, color = valueColor).apply { setPadding(0, 0, 0, 0); maxLines = 1 })
        if (onClick != null) {
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    /** Two views side by side, equal widths. */
    fun pair(left: View, right: View) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
        addView(left, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(right, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
    }

    /** A thin line between the parts of a card; [top] / [bottom] dp around it. */
    fun divider() = View(context).apply { setBackgroundColor(DIVIDER) }

    fun dividerBlock(top: Int, bottom: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }

    /** Status badge as on the start tiles: black text on a small coloured label, as wide as its text. */
    fun badge() = text("", 13f, bold = true, color = Color.BLACK).apply {
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }

    fun setBadge(view: TextView, label: String, color: Int) {
        view.text = label
        view.background = rounded(color, 6)
    }

    /** Layout for a [badge] in a column: its own width, [top] dp above. */
    fun badgeBlock(top: Int) = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    /** Black text on a coloured bar. */
    fun banner(value: String, color: Int = ORANGE) = text(value, 14f, bold = true, color = Color.BLACK).apply {
        background = rounded(color)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        gravity = Gravity.CENTER
    }

    companion object {
        // Homewind colours, as in the fields.
        const val GREEN = 0xFF06BB60.toInt()
        const val ORANGE = 0xFFFC9300.toInt()
        const val PINK = 0xFFF00F66.toInt()
        const val CONTROL = 0xFF2A2A38.toInt() // buttons and tiles; must stand out from SECTION and DIALOG
        const val DIALOG = 0xFF1E1E2A.toInt()
        const val SECTION = 0xFF16161A.toInt() // section card, a little lighter than the black page
        const val MUTED = 0xB3FFFFFF.toInt()
        const val DIVIDER = 0x26FFFFFF
        const val BADGE_GREY = 0xFF9A9AA6.toInt()
        private const val DISABLED_ALPHA = 0.35f
    }
}
