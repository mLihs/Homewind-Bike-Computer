package io.homewind.karoo.ui

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.Action
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import io.hammerhead.karooext.models.ViewConfig
import io.homewind.karoo.HomewindRuntime
import io.homewind.karoo.Prefs
import io.homewind.karoo.core.Badge
import io.homewind.karoo.core.Display
import io.homewind.karoo.core.FanDot
import io.homewind.karoo.core.HomewindState
import io.homewind.karoo.core.Link
import io.homewind.karoo.fields.ModeAction

/**
 * Karoo-style card: header with a small icon on the left and the title in capitals on
 * the right, content (usually the value, right-aligned) at the bottom.
 */
@Composable
internal fun Card(
    icon: Int,
    iconColor: Color,
    title: String,
    background: Color = BACKGROUND,
    titleColor: Color = Color.White,
    modifier: GlanceModifier = GlanceModifier,
    bottom: Dp = 4.dp,
    config: ViewConfig? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    // Title shrinks to fit next to the icon instead of being cut off ("FAN · HYBRID" in a half-width cell).
    val titleText = title.uppercase()
    val titleSp = config?.let {
        val d = context.resources.displayMetrics.density
        fitSp(context, titleText, it.viewSize.first - (16 + 18 + 6) * d, 15)
    } ?: 15
    Rounded(background, modifier.fillMaxSize()) {
        Column(modifier = GlanceModifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = bottom)) {
            Row(modifier = GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, iconColor)
                Spacer(GlanceModifier.defaultWeight())
                Text(titleText, style = bold(titleSp, TextAlign.End).copy(color = ColorProvider(titleColor)), maxLines = 1)
            }
            Spacer(GlanceModifier.defaultWeight())
            content()
        }
    }
}

@Composable
internal fun Icon(icon: Int, color: Color, size: Dp = 18.dp) {
    Image(
        provider = ImageProvider(icon),
        contentDescription = null,
        modifier = GlanceModifier.size(size),
        colorFilter = ColorFilter.tint(ColorProvider(color)),
    )
}

/** The big value, right-aligned like the Karoo's own fields. */
@Composable
internal fun Value(text: String, color: Color, config: ViewConfig, max: Int = 40, reserveDp: Int = 0) {
    // As large as the Karoo's own value, but never wider than the cell ("100 %" in a half-width cell).
    val context = LocalContext.current
    val d = context.resources.displayMetrics.density
    val sp = fitSp(context, text, config.viewSize.first - (16 + reserveDp) * d, minOf(config.textSize, max))
    Text(
        text,
        style = TextStyle(color = ColorProvider(color), fontSize = sp.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End),
        maxLines = 1,
    )
}

/**
 * Largest size from [maxSp] down to [minSp] at which [text], bold, fits [widthPx] on one line.
 * Measured with the system bold font, with 6 % slack for the difference to Glance's rendering.
 */
internal fun fitSp(context: Context, text: String, widthPx: Float, maxSp: Int, minSp: Int = 10): Int {
    val paint = Paint().apply { typeface = Typeface.DEFAULT_BOLD }
    @Suppress("DEPRECATION") // scaledDensity: sp to px on the Karoo's Android 12
    val scale = context.resources.displayMetrics.scaledDensity
    var sp = maxSp
    while (sp > minSp) {
        paint.textSize = sp * scale
        if (paint.measureText(text) * 1.06f <= widthPx) break
        sp--
    }
    return sp
}

/** Shown instead of the field content while there is no live connection. */
@Composable
internal fun LinkBlock(state: HomewindRuntime.FieldState) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(modeLabel(), style = small(), maxLines = 1)
        Text(
            text = Display.linkText(state.link),
            style = bold(18),
            maxLines = 1,
        )
        if (state.link == Link.WIFI_OFF) {
            // The whole field is a button here: say so, and say what happens after the tap.
            Text(
                state.error ?: "Tap to turn Wi-Fi on",
                style = TextStyle(color = ColorProvider(GREEN), fontSize = 12.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center),
                maxLines = 2,
            )
        } else if (state.link in DETAIL_LINKS) {
            state.error?.let {
                Text(it, style = TextStyle(color = ColorProvider(MUTED), fontSize = 9.sp, textAlign = TextAlign.Center), maxLines = 2)
            }
        }
    }
}

private val DETAIL_LINKS = setOf(Link.UNREACHABLE, Link.FULL, Link.WIFI_OFF, Link.BUSY)

@Composable
internal fun Waiting() = Message("…")

@Composable
internal fun Message(text: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(modeLabel(), style = small(), maxLines = 1)
        Text(text, style = bold(18), maxLines = 1)
    }
}

@Composable
internal fun FanPercent(hw: HomewindState, size: Int) {
    Text(
        text = "${hw.shownPct} %",
        style = TextStyle(
            color = ColorProvider(if (hw.shownPct > 0) GREEN else Color.White),
            fontSize = size.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        ),
        maxLines = 1,
    )
}

@Composable
internal fun Dots(hw: HomewindState) {
    Row {
        hw.fans.forEachIndexed { i, dot ->
            Text(
                text = if (i == 0) "●" else " ●",
                style = TextStyle(color = ColorProvider(dotColor(dot)), fontSize = 12.sp),
            )
        }
    }
}

@Composable
internal fun ModeButton(hw: HomewindState, modifier: GlanceModifier) {
    Rounded(CONTROL, modifier.height(28.dp).tap(actionRunCallback<ModeAction>()), CONTROL_RADIUS) {
        Text(modeLabel(hw), style = bold(14), maxLines = 1)
    }
}

/** Plus/minus key; [enabled] false at the HR limit: icon at about 25 %, no tap (decided 2026-11-21). */
@Composable
internal fun Key(icon: Int, action: Action, modifier: GlanceModifier, enabled: Boolean = true) {
    Box(modifier = modifier.padding(2.dp)) {
        val base = GlanceModifier.fillMaxSize()
        Rounded(CONTROL, if (enabled) base.tap(action) else base, CONTROL_RADIUS) {
            Image(
                provider = ImageProvider(icon),
                contentDescription = null,
                modifier = GlanceModifier.size(24.dp),
                colorFilter = ColorFilter.tint(ColorProvider(if (enabled) Color.White else KEY_INACTIVE)),
            )
        }
    }
}

@Composable
internal fun BadgeChip(label: String, badge: Badge) {
    val color = when (badge) {
        Badge.GREEN -> GREEN
        Badge.ORANGE -> ORANGE
        Badge.GREY, Badge.HIDDEN -> BADGE_GREY
    }
    Rounded(color, GlanceModifier, CONTROL_RADIUS) {
        // Touch concept: black text on the badge colour.
        Box(modifier = GlanceModifier.padding(horizontal = 8.dp, vertical = 3.dp)) {
            Text(label, style = TextStyle(color = ColorProvider(Color.Black), fontSize = 14.sp, fontWeight = FontWeight.Bold), maxLines = 1)
        }
    }
}

/**
 * False while the Karoo shows the field as a preview (field picker, page editor): taps must
 * reach the Karoo there (select, remove a field), so no field action is attached.
 */
internal val LocalTapsEnabled = staticCompositionLocalOf { true }

/** [clickable] only outside previews; use this for every field action. */
@Composable
internal fun GlanceModifier.tap(action: Action): GlanceModifier =
    if (LocalTapsEnabled.current) clickable(action) else this

/** Width of the field's cell in px; 0 = not known. For texts that have a short form for narrow cells. */
internal val LocalFieldWidthPx = staticCompositionLocalOf { 0 }

/** Field content with taps on (ride) or off (preview); [widthPx]: the cell's width. */
@Composable
internal fun Taps(enabled: Boolean, widthPx: Int = 0, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalTapsEnabled provides enabled, LocalFieldWidthPx provides widthPx) { content() }
}

/**
 * Small label of a field: the mode in use, "Homewind Companion" or "Homewind Karoo" where the
 * cell is wide enough at the label's 12 sp, else "Companion" / "Karoo".
 */
@Composable
internal fun modeLabel(): String {
    val context = LocalContext.current
    val width = LocalFieldWidthPx.current
    return Display.modeName(Prefs.lightMode(context).value, Prefs.demoMode(context).value) { name ->
        width <= 0 || textWidthPx(context, name, 12, bold = false) * 1.06f <= width - 16 * context.resources.displayMetrics.density
    }
}

/** Card title for the mode in use: the full name while it fits at 12 sp or more, else the short one. */
internal fun modeTitle(context: Context, config: ViewConfig, karoo: Boolean): String {
    val d = context.resources.displayMetrics.density
    val room = config.viewSize.first - (16 + 18 + 6) * d
    return Display.modeName(karoo) { name -> textWidthPx(context, name.uppercase(), 12, bold = true) * 1.06f <= room }
}

private fun textWidthPx(context: Context, text: String, sp: Int, bold: Boolean): Float {
    val paint = Paint().apply { typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT }
    @Suppress("DEPRECATION") // scaledDensity: sp to px on the Karoo's Android 12
    paint.textSize = sp * context.resources.displayMetrics.scaledDensity
    return paint.measureText(text)
}

/** Coloured background with rounded corners (Glance cornerRadius, Android 12+; Karoo 3 runs Android 12). */
@Composable
internal fun Rounded(
    color: Color,
    modifier: GlanceModifier,
    radius: Dp = CELL_RADIUS,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier.cornerRadius(radius).background(ColorProvider(color)),
        contentAlignment = Alignment.Center,
    ) { content() }
}

internal fun modeLabel(hw: HomewindState): String = (hw.effective ?: hw.mode)?.label ?: ""

internal fun small(align: TextAlign = TextAlign.Center) =
    TextStyle(color = ColorProvider(MUTED), fontSize = 12.sp, textAlign = align)

internal fun bold(size: Int, align: TextAlign = TextAlign.Center) =
    TextStyle(color = ColorProvider(Color.White), fontSize = size.sp, fontWeight = FontWeight.Bold, textAlign = align)

private fun dotColor(dot: FanDot): Color = when (dot) {
    FanDot.ON -> GREEN
    FanDot.OFF -> Color.White
    FanDot.ERROR -> ORANGE
    FanDot.EMPTY -> EMPTY
}
