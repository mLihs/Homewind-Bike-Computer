// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.RemoteException
import android.os.SystemClock
import android.util.TypedValue
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.unit.ColorProvider
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.internal.ViewEmitter
import io.hammerhead.karooext.models.UpdateGraphicConfig
import io.hammerhead.karooext.models.ViewConfig
import io.homewind.karoo.Prefs
import io.homewind.karoo.R
import io.homewind.karoo.fields.HomewindGraphicField
import io.homewind.karoo.ui.BACKGROUND
import io.homewind.karoo.ui.BADGE_GREY
import io.homewind.karoo.ui.CONTROL
import io.homewind.karoo.ui.CONTROL_RADIUS
import io.homewind.karoo.ui.FieldKey
import io.homewind.karoo.ui.GREEN
import io.homewind.karoo.ui.HR_ON
import io.homewind.karoo.ui.Icon
import io.homewind.karoo.ui.MUTED
import io.homewind.karoo.ui.POWER_ON
import io.homewind.karoo.ui.Rounded
import io.homewind.karoo.ui.Taps
import io.homewind.karoo.ui.Value
import io.homewind.karoo.ui.bold
import io.homewind.karoo.ui.fieldKey
import io.homewind.karoo.ui.fitSp
import io.homewind.karoo.ui.tap
import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.zwift.ZwiftTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Shared frame of the ride control fields below: keeps ride control needed while the field is open,
 * draws with Glance and ends when the Karoo is gone.
 *
 * The Karoo takes one drawing per second ([HomewindGraphicField.MIN_RENDER_MS]); [draw] waits that
 * long, so a loop around it always continues with the newest value.
 */
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
abstract class RideControlField(extension: String, typeId: String) : DataTypeImpl(extension, typeId) {
    private val glance = GlanceRemoteViews()

    /** Draws until cancelled; not called in the field picker ([preview]). */
    protected abstract suspend fun run(context: Context, config: ViewConfig, draw: suspend (@Composable () -> Unit) -> Unit)

    @Composable
    protected abstract fun Preview(config: ViewConfig)

    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        runCatching { emitter.onNext(UpdateGraphicConfig(showHeader = false)) }
        val key = "view:$typeId:${UUID.randomUUID()}"
        if (!config.preview) {
            ShiftRuntime.attach(context)
            SteerRuntime.attach(context)
            BrakeRuntime.attach(context)
            ShiftRuntime.acquire(key)
        }
        val job = ShiftRuntime.scope.launch(Dispatchers.Default) {
            if (config.preview) {
                render(context, config, emitter) { Preview(config) }
            } else {
                run(context, config) { content ->
                    if (!render(context, config, emitter, content)) throw CancellationException("host gone")
                    delay(HomewindGraphicField.MIN_RENDER_MS)
                }
            }
        }
        if (!config.preview) job.invokeOnCompletion { ShiftRuntime.release(key) }
        emitter.setCancellable { job.cancel() }
    }

    private suspend fun render(context: Context, config: ViewConfig, emitter: ViewEmitter, content: @Composable () -> Unit): Boolean = try {
        val result = glance.compose(context, DpSize.Unspecified) { Taps(!config.preview, config.viewSize.second) { content() } }
        emitter.updateView(result.remoteViews)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: RemoteException) {
        ShiftLog.d("host gone, stopping $typeId: $e")
        false
    } catch (e: Exception) {
        ShiftLog.e("render failed for $typeId", e)
        true
    }

    /** Low cells: title line and value must both fit. */
    protected fun valueSp(config: ViewConfig, density: Float): Int =
        ((config.viewSize.second / density - 34) / 1.35f).toInt().coerceIn(12, 32)

    /** Full-cell bar with icon and title on top and the [value] at the bottom right (empty = none). */
    @Composable
    protected fun BarCard(
        config: ViewConfig,
        icon: Int,
        title: String,
        value: String,
        valueColor: Color,
        modifier: GlanceModifier = GlanceModifier,
        bar: @Composable () -> Unit,
    ) {
        Rounded(BACKGROUND, modifier.fillMaxSize()) {
            bar()
            Column(GlanceModifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp)) {
                Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, Color.White)
                    Spacer(GlanceModifier.defaultWeight())
                    Text(title, style = bold(13, TextAlign.End), maxLines = 1)
                }
                Spacer(GlanceModifier.defaultWeight())
                Row(GlanceModifier.fillMaxWidth()) {
                    Spacer(GlanceModifier.defaultWeight())
                    val density = LocalContext.current.resources.displayMetrics.density
                    if (value.isNotEmpty()) Value(value, valueColor, config, max = valueSp(config, density))
                }
            }
        }
    }
}

/** Bars as bitmaps of the cell's width and one pixel height, stretched by the field: tiny over binder. */
internal object BarRenderer {
    private fun canvas(config: ViewConfig, draw: (Canvas, Paint, Float, Float, Float) -> Unit, density: Float): Bitmap {
        val w = config.viewSize.first.coerceAtLeast(1)
        val h = 1
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        val c = Canvas(bmp)
        c.drawColor(CONTROL.toArgb())
        draw(c, Paint(), w.toFloat(), h.toFloat(), density)
        return bmp
    }

    /** From the left edge to [percent]. */
    fun fromLeft(config: ViewConfig, density: Float, percent: Int, color: Color): Bitmap = canvas(config, { c, p, w, h, _ ->
        p.color = color.toArgb()
        c.drawRect(0f, 0f, w * percent.coerceIn(0, 100) / 100f, h, p)
    }, density)

    /** From the middle to the side: [part] -1.0 (full left) .. 1.0 (full right). */
    fun fromMiddle(config: ViewConfig, density: Float, part: Double, color: Color): Bitmap = canvas(config, { c, p, w, h, d ->
        val mid = w / 2
        val end = mid + (mid * part.coerceIn(-1.0, 1.0)).toFloat()
        p.color = color.toArgb()
        c.drawRect(minOf(mid, end), 0f, maxOf(mid, end), h, p)
        p.color = Color.White.toArgb()
        c.drawRect(mid - d, 0f, mid + d, h, p)
    }, density)
}

/**
 * A bar that glides although the Karoo takes one drawing per second ([BarPlayback]); how finely it
 * follows is one setting for all bars ([Prefs.barStep]).
 */
abstract class GlidingBarField(
    extension: String,
    typeId: String,
    private val icon: Int,
    private val title: String,
    private val key: FieldKey,
    private val keepPeaks: Boolean,
) : RideControlField(extension, typeId) {
    /** [text] replaces the bar while it is not [live]; [active]: the app gets the value (coloured bar), [zwift]: it is Zwift. */
    protected data class Look(val text: String, val live: Boolean, val active: Boolean = true, val zwift: Boolean = false)

    /** Light up the whole cell for one drawing; a new [id] is a new one. */
    protected data class Flash(val id: Any, val color: Color, val text: String)

    private data class Shown(val look: Look, val frames: List<BarPlayback.Frame>)

    /** The value to show, in percent of the bar. */
    protected abstract fun values(context: Context): Flow<Int>

    /** Emits when [look] or [flash] may have changed. */
    protected abstract fun changes(context: Context): Flow<Any?>
    protected abstract fun look(context: Context): Look
    protected abstract fun flash(context: Context): Flash?
    protected abstract fun bar(config: ViewConfig, density: Float, value: Int, look: Look): Bitmap
    protected open fun number(value: Int): String = ""
    protected abstract val example: Int

    override suspend fun run(context: Context, config: ViewConfig, draw: suspend (@Composable () -> Unit) -> Unit) {
        val playback = BarPlayback(keepPeaks)
        var shown: Shown? = null
        var flashed = flash(context)
        var drawnTo = 0L
        val latest = AtomicInteger(0)
        combine(
            values(context).onEach {
                latest.set(it)
                playback.record(SystemClock.elapsedRealtime(), it)
            }, changes(context),
        ) { _, _ -> }.conflate().collect {
            while (true) {
                val flash = flash(context)
                if (flash != flashed) {
                    flashed = flash
                    shown = null
                    flash?.let { draw { Lit(config, it) } }
                }
                val look = look(context)
                val frames = if (look.live) {
                    var from = drawnTo
                    if ((shown?.frames?.size ?: 1) <= 1) {
                        // Nothing moved until now: wait a moment for the first values, then follow. A
                        // movement that began during the last drawing has waited long enough.
                        val now = SystemClock.elapsedRealtime()
                        from = playback.waitingSince() ?: now
                        delay((from + START_MS - now).coerceIn(0, START_MS))
                    }
                    playback.record(SystemClock.elapsedRealtime(), latest.get()) // came before the sensor counted as live
                    drawnTo = SystemClock.elapsedRealtime()
                    playback.next(from, drawnTo, Prefs.barStep(context).value.toLong())
                } else {
                    playback.reset()
                    listOf(BarPlayback.Frame(0, 0))
                }
                val next = Shown(look, frames)
                if (next != shown || frames.size > 1) {
                    draw { Content(config, next) }
                    // The still picture after a movement goes out twice: if one got lost, the Karoo would
                    // play the last movement again and again.
                    if (frames.size <= 1 && (shown?.frames?.size ?: 1) > 1 && playback.waitingSince() == null) draw { Content(config, next) }
                    shown = next
                }
                if (frames.size <= 1 && flash(context) == flashed && look(context) == look) break
            }
        }
    }

    @Composable
    override fun Preview(config: ViewConfig) =
        Content(config, Shown(Look("", live = true), listOf(BarPlayback.Frame(example, example))))

    @Composable
    private fun Content(config: ViewConfig, shown: Shown) {
        val context = LocalContext.current
        val density = context.resources.displayMetrics.density
        BarCard(config, icon, title, shown.look.text, MUTED, GlanceModifier.tap(fieldKey(key))) {
            AndroidRemoteViews(frames(context, config, density, shown), GlanceModifier.fillMaxSize())
        }
    }

    private fun frames(context: Context, config: ViewConfig, density: Float, shown: Shown): RemoteViews {
        // One size for every value, so the number does not jump.
        val sp = fitSp(context, "100 %", config.viewSize.first - 16 * density, valueSp(config, density))
        val bars = HashMap<Int, Bitmap>()
        fun view(f: BarPlayback.Frame) = RemoteViews(context.packageName, R.layout.field_bar_frame).apply {
            setImageViewBitmap(R.id.bar_image, bars.getOrPut(f.bar) { bar(config, density, f.bar, shown.look) })
            setTextViewText(R.id.bar_number, if (shown.look.live) number(f.number) else "")
            setTextViewTextSize(R.id.bar_number, TypedValue.COMPLEX_UNIT_SP, sp.toFloat())
        }
        // Still: no flipper, so nothing ticks on the Karoo.
        shown.frames.singleOrNull()?.let { return view(it) }
        return RemoteViews(context.packageName, R.layout.field_bar).apply {
            removeAllViews(R.id.bar_frames)
            shown.frames.forEach { addView(R.id.bar_frames, view(it)) }
        }
    }

    @Composable
    private fun Lit(config: ViewConfig, flash: Flash) {
        Rounded(flash.color, GlanceModifier.fillMaxSize().tap(fieldKey(key))) {
            Value(flash.text, Color.White, config, max = 32)
        }
    }

    private companion object {
        /** Time for the first values of a movement before it is drawn. */
        const val START_MS = 200L
    }
}

/** "Brake bar": fills from the left with the brake strength. Tap: how finely the bars follow, 0.2 / 0.5 / 1 s. */
class BrakeBarField(extension: String) :
    GlidingBarField(extension, "homewind-brake-bar", R.drawable.ic_brake, "BRAKE", FieldKey.BAR_STEP, keepPeaks = true) {
    override val example = 60

    override fun values(context: Context): Flow<Int> = BrakeRuntime.percent

    override fun changes(context: Context): Flow<Any?> =
        combine(BrakeRuntime.status, Prefs.brake(context), Prefs.barStep(context), ShiftRuntime.state) { a, b, c, d -> listOf(a, b, c, d) }

    override fun look(context: Context): Look {
        val karoo = Prefs.lightMode(context).value
        val status = BrakeRuntime.status.value
        val live = Prefs.brake(context).value && status == BrakeLink.Status.CONNECTED
        val text = when {
            live -> ""
            !Prefs.brake(context).value -> "OFF"
            status == BrakeLink.Status.NEEDS_PERMISSION -> "Open app"
            else -> "No sensor"
        }
        val active = karoo && ShiftRuntime.state.value.kind == RideState.Kind.APP && !ShiftRuntime.appWithoutBrake
        return Look(text, live, active, zwift = karoo && Prefs.rideApp(context).value == Prefs.RideApp.ZWIFT)
    }

    override fun flash(context: Context): Flash {
        val step = Prefs.barStep(context).value
        return Flash(step, POWER_ON, Prefs.barStepLabel(step))
    }

    /** Grey: the app does not brake. */
    override fun bar(config: ViewConfig, density: Float, value: Int, look: Look): Bitmap {
        val grey = !look.active || look.zwift && value < ZwiftTarget.BRAKE_ON_PERCENT
        return BarRenderer.fromLeft(config, density, value, if (grey) BADGE_GREY else HR_ON)
    }

    override fun number(value: Int) = "$value %"
}

/**
 * "Steering bar": fills from the middle to the side the bar is turned to, full at
 * [SteerTuning.BAR_SHOWN_DEG]; green while it steers. Tap = the current position is straight, double
 * tap = steering off, tap while off = on; the field flashes for each. Data fields know no long press.
 */
class SteerBarField(extension: String) :
    GlidingBarField(extension, "homewind-steer-bar", R.drawable.ic_steer, "STEERING", FieldKey.STEER_BAR, keepPeaks = false) {
    override val example = 32

    /** Whole degrees: small noise does not draw again; the frames in between are finer. */
    override fun values(context: Context): Flow<Int> =
        SteerRuntime.status.map { percent(it.angle.roundToInt().toDouble()) }.distinctUntilChanged()

    override fun changes(context: Context): Flow<Any?> =
        combine(Prefs.steering(context), SteerRuntime.status.map { it.running }.distinctUntilChanged(), SteerRuntime.flash) { a, b, c -> Triple(a, b, c) }

    override fun look(context: Context): Look = when {
        !Prefs.steering(context).value -> Look("OFF", live = false)
        else -> Look("", live = SteerRuntime.status.value.running) // no app yet: other fields say so
    }

    override fun flash(context: Context): Flash? = SteerRuntime.flash.value?.let {
        when (it.kind) {
            BarTap.Action.ON -> Flash(it, GREEN, "ON")
            BarTap.Action.OFF -> Flash(it, HR_ON, "OFF")
            else -> Flash(it, POWER_ON, "STRAIGHT")
        }
    }

    override fun bar(config: ViewConfig, density: Float, value: Int, look: Look): Bitmap {
        val steers = abs(value) >= percent(SteerTuning.BAR_PRESS_DEG)
        return BarRenderer.fromMiddle(config, density, value / 100.0, if (steers) GREEN else BADGE_GREY)
    }

    private fun percent(degrees: Double): Int = (degrees / SteerTuning.BAR_SHOWN_DEG * 100).roundToInt().coerceIn(-100, 100)
}

/** "Turn left / right": two arrows only. What they do: [ShiftRuntime.junction]. */
class TurnField(extension: String) : RideControlField(extension, TYPE_ID) {
    override suspend fun run(context: Context, config: ViewConfig, draw: suspend (@Composable () -> Unit) -> Unit) {
        ShiftRuntime.state.map { it.kind == RideState.Kind.APP }.distinctUntilChanged().conflate().collect { app ->
            draw { Content(app) }
        }
    }

    @Composable
    override fun Preview(config: ViewConfig) = Content(true)

    @Composable
    private fun Content(app: Boolean) {
        Rounded(BACKGROUND, GlanceModifier.fillMaxSize()) {
            Row(GlanceModifier.fillMaxSize()) {
                Arrow(R.drawable.ic_turn_left, FieldKey.TURN_LEFT, app, GlanceModifier.defaultWeight().fillMaxHeight())
                Arrow(R.drawable.ic_turn_right, FieldKey.TURN_RIGHT, app, GlanceModifier.defaultWeight().fillMaxHeight())
            }
        }
    }

    /** Dimmed without an app; the tap then still shows why nothing happens. */
    @Composable
    private fun Arrow(icon: Int, key: FieldKey, app: Boolean, modifier: GlanceModifier) {
        Box(modifier.padding(2.dp)) {
            Rounded(if (app) POWER_ON else POWER_ON.copy(alpha = 0.25f), GlanceModifier.fillMaxSize().tap(fieldKey(key)), CONTROL_RADIUS) {
                Image(
                    ImageProvider(icon), contentDescription = null, modifier = GlanceModifier.size(40.dp),
                    colorFilter = ColorFilter.tint(ColorProvider(Color.White)),
                )
            }
        }
    }

    companion object {
        const val TYPE_ID = "homewind-turn"
    }
}
