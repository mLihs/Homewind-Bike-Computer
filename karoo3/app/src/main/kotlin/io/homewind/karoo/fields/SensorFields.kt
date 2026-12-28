package io.homewind.karoo.fields

import android.content.Context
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
import io.homewind.karoo.Prefs
import io.homewind.karoo.QrActivity
import io.homewind.karoo.R
import io.homewind.karoo.SettingsActivity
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
import io.homewind.karoo.ui.ORANGE
import io.homewind.karoo.ui.POWER_ON
import io.homewind.karoo.ui.Rounded
import io.homewind.karoo.ui.SPEED_ON
import io.homewind.karoo.ui.Value
import io.homewind.karoo.ui.Waiting
import io.homewind.karoo.ui.bold
import io.homewind.karoo.ui.fitSp
import io.homewind.karoo.ui.modeLine
import io.homewind.karoo.ui.small
import io.homewind.karoo.shift.ShiftRuntime
import io.homewind.ridecontrol.core.RideState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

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
 * "Homewind apps": Homewind.io next to the icon, on the right the mode and what is connected, the
 * badges at the bottom (Touch colours).
 *
 * - Companion: apps (by name when ride control knows it) and trainer; wide cell: trainer speed on the
 *   left. Tap opens the QR code of the web UI.
 * - Homewind Karoo: the app connected to Virtual Ride Control. Tap opens the settings.
 *
 * The wide layout has two layers, left and right, so that the lines on the right take no height from
 * the value on the left: both fit into the 73 dp of a row on the Karoo 3.
 */
class AppsField(extension: String) : HomewindGraphicField(extension, "homewind-apps") {
    override val contentInLight = true

    /** Why ride control is off ("Starts with the ride"); the same for every view of this field. */
    @Volatile private var offHint: String? = null

    override fun extra(context: Context): Flow<Any> =
        combine(ShiftRuntime.state, ShiftRuntime.offHints(context)) { ride, hint ->
            offHint = hint
            ride to hint
        }

    override fun renderKey(state: HomewindRuntime.FieldState): Any =
        listOf(state.link, state.error, state.light, state.hw.apps, state.hw.trainer, Display.appBadge(state.hw), Display.trainerBadge(state.hw), Display.speed(state.hw))

    @Composable
    override fun Content(config: ViewConfig, state: HomewindRuntime.FieldState) {
        val context = LocalContext.current
        val density = context.resources.displayMetrics.density
        val wide = config.viewSize.first / density >= WIDE_DP
        val roomForMode = wide || config.viewSize.second / density >= MODE_LINE_DP
        val karoo = if (config.preview) Prefs.lightMode(context).value && !Prefs.demoMode(context).value else state.light
        val ride = if (config.preview) RideState(RideState.Kind.APP, "Zwift") else ShiftRuntime.state.value
        val open = if (karoo) actionStartActivity<SettingsActivity>() else actionStartActivity<QrActivity>()
        Rounded(BACKGROUND, GlanceModifier.fillMaxSize().tap(open)) {
            if (wide) {
                Layer {
                    Brand(config, density)
                    Spacer(GlanceModifier.defaultWeight())
                    // No bottom padding: the line box of a large value already leaves about 8 dp.
                    if (karoo) RideApp(config, density, ride) else Speed(state)
                }
                Layer { Details(config, state, ride, karoo, roomForMode, wide = true) }
            } else {
                Layer {
                    Brand(config, density)
                    Details(config, state, ride, karoo, roomForMode, wide = false)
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

    /** Right side: mode and what is connected; the badges at the bottom, 8 dp from the edge as on the right. */
    @Composable
    private fun ColumnScope.Details(config: ViewConfig, state: HomewindRuntime.FieldState, ride: RideState, karoo: Boolean, mode: Boolean, wide: Boolean) {
        val line = GlanceModifier.fillMaxWidth()
        if (mode) modeLine()?.let { Text(it, style = small(TextAlign.End), maxLines = 1, modifier = line) }
        val detail = when {
            !karoo -> companionDetail(state, ride)
            ride.kind == RideState.Kind.OFF && !config.preview -> offHint ?: if (wide) "Ride Control" else "Ride Control off"
            wide -> "Ride Control" // its app stands large on the left
            else -> ride.text
        }
        val density = LocalContext.current.resources.displayMetrics.density
        val sp = fitSp(LocalContext.current, detail, config.viewSize.first - 16 * density, 12, minSp = 9)
        Text(detail, style = small(TextAlign.End).copy(fontSize = sp.sp), maxLines = 1, modifier = line)
        Spacer(GlanceModifier.defaultWeight())
        Row(modifier = GlanceModifier.fillMaxWidth().padding(bottom = 8.dp)) {
            Spacer(GlanceModifier.defaultWeight())
            BadgeChip("APP", if (karoo || rideAppName(ride) != null) rideBadge(ride) else Display.appBadge(state.hw), dense = true)
            val trainer = if (karoo) Badge.HIDDEN else Display.trainerBadge(state.hw)
            if (trainer != Badge.HIDDEN) {
                Spacer(GlanceModifier.width(4.dp))
                BadgeChip("Trainer", trainer, dense = true)
            }
        }
    }

    /** "Zwift · Tacx NEO 2T"; without a name from ride control "1 app · …". */
    private fun companionDetail(state: HomewindRuntime.FieldState, ride: RideState): String = buildList {
        val name = rideAppName(ride)
        val apps = state.hw.apps ?: 0
        when {
            name != null && apps <= 1 -> add(name)
            state.hw.apps != null -> add(if (apps == 1) "1 app" else "$apps apps")
        }
        state.hw.trainer?.takeIf { it.mirror }?.name?.ifBlank { null }?.let { add(it) }
    }.joinToString(" · ")

    /** Name of the app connected to ride control, null without one. */
    private fun rideAppName(ride: RideState): String? =
        ride.app?.takeIf { ride.kind == RideState.Kind.APP && it != RideState.GENERIC_APP }

    private fun rideBadge(ride: RideState): Badge = when (ride.kind) {
        RideState.Kind.APP -> Badge.GREEN
        RideState.Kind.LOST -> Badge.ORANGE
        else -> Badge.GREY
    }

    /** Homewind Karoo: the connected app, or why there is none; as large as fits next to the badge. */
    @Composable
    private fun RideApp(config: ViewConfig, density: Float, ride: RideState) {
        val sp = fitSp(LocalContext.current, ride.text, config.viewSize.first - (16 + 50) * density, 28)
        val color = when (ride.kind) {
            RideState.Kind.APP -> GREEN
            RideState.Kind.LOST -> ORANGE
            else -> MUTED
        }
        Text(
            ride.text,
            style = bold(sp, TextAlign.Start).copy(color = ColorProvider(color)),
            maxLines = 1,
            modifier = GlanceModifier.padding(bottom = 3.dp),
        )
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
