package io.homewind.karoo.fields

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.toArgb
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.layout.ContentScale
import androidx.glance.LocalContext
import androidx.glance.action.actionStartActivity
import io.homewind.karoo.ui.tap
import io.homewind.karoo.ui.Taps
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ColumnScope
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.unit.ColorProvider
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.models.ViewConfig
import io.homewind.karoo.HomewindRuntime
import io.homewind.karoo.QrActivity
import io.homewind.karoo.R
import io.homewind.karoo.core.Badge
import io.homewind.karoo.core.Display
import io.homewind.karoo.core.HomewindState
import io.homewind.karoo.core.RowStatus
import io.homewind.karoo.core.SensorRow
import io.homewind.karoo.ui.BACKGROUND
import io.homewind.karoo.ui.BadgeChip
import io.homewind.karoo.ui.CADENCE_ON
import io.homewind.karoo.ui.Card
import io.homewind.karoo.ui.GREEN
import io.homewind.karoo.ui.HR_ON
import io.homewind.karoo.ui.Icon
import io.homewind.karoo.ui.MUTED
import io.homewind.karoo.ui.Message
import io.homewind.karoo.ui.POWER_ON
import io.homewind.karoo.ui.Rounded
import io.homewind.karoo.ui.SPEED_ON
import io.homewind.karoo.ui.Value
import io.homewind.karoo.ui.Waiting
import io.homewind.karoo.ui.bold
import io.homewind.karoo.ui.fitSp
import io.homewind.karoo.ui.modeLine
import io.homewind.karoo.ui.small

internal enum class Kind(val icon: Int, val color: Color, val title: String, val unit: String) {
    HR(R.drawable.ic_heart, HR_ON, "HR", ""),
    POWER(R.drawable.ic_bolt, POWER_ON, "Power", " W"),
    CADENCE(R.drawable.ic_crank, CADENCE_ON, "Cadence", " rpm"),
    SPEED(R.drawable.ic_speed, SPEED_ON, "Speed", " km/h");

    fun row(hw: HomewindState): SensorRow = when (this) {
        HR -> Display.heartRate(hw)
        POWER -> Display.power(hw)
        CADENCE -> Display.cadence(hw)
        SPEED -> Display.speed(hw)
    }

    /** Value text of an active row; speed comes in 0.1 km/h. */
    fun valueText(value: Int?): String = when (this) {
        SPEED -> value?.let { Display.speedText(it) } ?: ""
        else -> "${value ?: ""}"
    }
}

/** Rows of the combined field: three fit, a fourth is cut off. Speed has its own field and sits in the wide Apps field. */
private val COMBINED = listOf(Kind.HR, Kind.POWER, Kind.CADENCE)


/** "Homewind sensors": one line per set-up sensor: icon, source name, value in the sensor colour. */
class SensorsField(extension: String) : HomewindGraphicField(extension, "homewind-sensors") {
    override val deviceOnly = true // Homewind's sensors; Homewind Light reads the Karoo's own

    override fun renderKey(state: HomewindRuntime.FieldState): Any =
        listOf(state.link, state.error, state.light, state.hw.sensors == null) + COMBINED.map { it.row(state.hw) }

    @Composable
    override fun Content(config: ViewConfig, state: HomewindRuntime.FieldState) {
        if (state.hw.sensors == null) { Waiting(); return }
        val rows = COMBINED.map { it to it.row(state.hw) }.filter { it.second.status != RowStatus.NOT_CONFIGURED }
        if (rows.isEmpty()) { Message("No sensors"); return }
        // Drawn into a bitmap: shared baseline for name and value, icons centred, see [SensorsRenderer].
        val bitmap = SensorsRenderer.render(
            LocalContext.current,
            config.viewSize.first,
            config.viewSize.second,
            rows.map { (kind, r) ->
                SensorsRenderer.Line(kind.icon, kind.color.toArgb(), r.name ?: "", sensorValue(kind, r, state.hw), r.status == RowStatus.ACTIVE)
            },
            MUTED.toArgb(),
        )
        Image(
            provider = ImageProvider(bitmap),
            contentDescription = null,
            modifier = GlanceModifier.fillMaxSize(),
            contentScale = ContentScale.FillBounds,
        )
    }
}

/** One sensor as a Karoo-style card: "Homewind HR", "Homewind power", "Homewind cadence". */
private class SingleSensorField(extension: String, typeId: String, private val kind: Kind) :
    HomewindGraphicField(extension, typeId) {
    override val deviceOnly = true

    override fun renderKey(state: HomewindRuntime.FieldState): Any =
        listOf(state.link, state.error, state.light, state.hw.sensors == null, kind.row(state.hw))

    @Composable
    override fun Content(config: ViewConfig, state: HomewindRuntime.FieldState) {
        if (state.hw.sensors == null) { Waiting(); return }
        val r = kind.row(state.hw)
        val active = r.status == RowStatus.ACTIVE
        Card(kind.icon, if (active) kind.color else MUTED, kind.title, config = config) {
            Row(modifier = GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Text(r.name ?: "", style = small(TextAlign.Start), maxLines = 1, modifier = GlanceModifier.defaultWeight())
                if (active) Value(sensorValue(kind, r, state.hw), kind.color, config)
                else Text(sensorValue(kind, r, state.hw), style = bold(16, TextAlign.End).copy(color = ColorProvider(MUTED)), maxLines = 1)
            }
        }
    }
}

fun hrField(extension: String): DataTypeImpl = SingleSensorField(extension, "homewind-hr", Kind.HR)
fun powerField(extension: String): DataTypeImpl = SingleSensorField(extension, "homewind-power", Kind.POWER)
fun cadenceField(extension: String): DataTypeImpl = SingleSensorField(extension, "homewind-cadence", Kind.CADENCE)
fun speedField(extension: String): DataTypeImpl = SingleSensorField(extension, "homewind-speed", Kind.SPEED)

private fun sensorValue(kind: Kind, r: SensorRow, hw: HomewindState): String = when (r.status) {
    RowStatus.ACTIVE -> "${kind.valueText(r.value)}${kind.unit}"
    RowStatus.DISCONNECTED -> "Disconnected"
    RowStatus.NOT_CONFIGURED -> when {
        kind != Kind.SPEED -> "Not set up"
        hw.speedKmh10 == null -> "Homewind 2.2" // speed needs the state API
        else -> "No trainer"
    }
}

/** From this width the Apps field counts as wide (full-width cell on the Karoo 3). */
private const val WIDE_DP = 240

/** Below this height a narrow cell has no room for the mode line. */
private const val MODE_LINE_DP = 92

/**
 * "Homewind apps": Homewind.io next to the icon, mode, apps and trainer on the right, the badges APP
 * and Trainer at the bottom (Touch colours); tap opens the QR code. Wide cell: trainer speed on the
 * left. The wide layout has two layers, left and right, so that the lines on the right take no height
 * from the speed: both fit into the 73 dp of a row on the Karoo 3.
 */
class AppsField(extension: String) : HomewindGraphicField(extension, "homewind-apps") {
    override val deviceOnly = true // apps and trainer exist with a Homewind device only

    override fun renderKey(state: HomewindRuntime.FieldState): Any =
        listOf(state.link, state.error, state.light, state.hw.apps, state.hw.trainer, Display.appBadge(state.hw), Display.trainerBadge(state.hw), Display.speed(state.hw))

    @Composable
    override fun Content(config: ViewConfig, state: HomewindRuntime.FieldState) {
        val density = LocalContext.current.resources.displayMetrics.density
        val wide = config.viewSize.first / density >= WIDE_DP
        val roomForMode = wide || config.viewSize.second / density >= MODE_LINE_DP
        Rounded(BACKGROUND, GlanceModifier.fillMaxSize().tap(actionStartActivity<QrActivity>())) {
            if (wide) {
                Layer {
                    Brand(config, density)
                    Spacer(GlanceModifier.defaultWeight())
                    // No bottom padding: the line box of the 36 sp value already leaves about 8 dp.
                    Speed(state)
                }
                Layer { Details(state, roomForMode) }
            } else {
                Layer {
                    Brand(config, density)
                    Details(state, roomForMode)
                }
            }
        }
    }

    @Composable
    private fun Layer(content: @Composable ColumnScope.() -> Unit) {
        Column(modifier = GlanceModifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 4.dp), content = content)
    }

    @Composable
    private fun Brand(config: ViewConfig, density: Float) {
        val text = Display.BRAND.uppercase()
        val sp = fitSp(LocalContext.current, text, config.viewSize.first - (16 + 18 + 6) * density, 15)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(R.drawable.ic_fan, GREEN)
            Spacer(GlanceModifier.width(6.dp))
            Text(text, style = bold(sp, TextAlign.Start), maxLines = 1)
        }
    }

    /** Right side: mode, apps and trainer name; the badges at the bottom, 8 dp from the edge as on the right. */
    @Composable
    private fun ColumnScope.Details(state: HomewindRuntime.FieldState, mode: Boolean) {
        val line = GlanceModifier.fillMaxWidth()
        if (mode) modeLine()?.let { Text(it, style = small(TextAlign.End), maxLines = 1, modifier = line) }
        val detail = buildList {
            state.hw.apps?.let { add(if (it == 1) "1 app" else "$it apps") }
            state.hw.trainer?.takeIf { it.mirror }?.name?.ifBlank { null }?.let { add(it) }
        }.joinToString(" · ")
        Text(detail, style = small(TextAlign.End), maxLines = 1, modifier = line)
        Spacer(GlanceModifier.defaultWeight())
        Row(modifier = GlanceModifier.fillMaxWidth().padding(bottom = 8.dp)) {
            Spacer(GlanceModifier.defaultWeight())
            BadgeChip("APP", Display.appBadge(state.hw))
            val trainer = Display.trainerBadge(state.hw)
            if (trainer != Badge.HIDDEN) {
                Spacer(GlanceModifier.width(6.dp))
                BadgeChip("Trainer", trainer)
            }
        }
    }

    /** Trainer speed: value large, unit small next to it. */
    @Composable
    private fun Speed(state: HomewindRuntime.FieldState) {
        val speed = Display.speed(state.hw)
        if (speed.status == RowStatus.NOT_CONFIGURED) return
        val active = speed.status == RowStatus.ACTIVE
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                if (active) Kind.SPEED.valueText(speed.value) else "–",
                style = bold(if (active) 36 else 16, TextAlign.Start)
                    .copy(color = ColorProvider(if (active) Kind.SPEED.color else MUTED)),
                maxLines = 1,
            )
            if (active) Text(
                " km/h",
                style = bold(16, TextAlign.Start).copy(color = ColorProvider(Kind.SPEED.color)),
                maxLines = 1,
                modifier = GlanceModifier.padding(bottom = 5.dp),
            )
        }
    }
}
