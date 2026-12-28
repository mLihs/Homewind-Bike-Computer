// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.RemoteException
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
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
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
import io.homewind.karoo.ui.tap
import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.SteerDir
import io.homewind.ridecontrol.zwift.ZwiftTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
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

    /** Full-cell bar with icon and title on top and the [value] at the bottom right (empty = none). */
    @Composable
    protected fun BarCard(config: ViewConfig, bar: Bitmap, icon: Int, title: String, value: String, valueColor: Color, modifier: GlanceModifier = GlanceModifier) {
        Rounded(BACKGROUND, modifier.fillMaxSize()) {
            Image(ImageProvider(bar), contentDescription = null, modifier = GlanceModifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            Column(GlanceModifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp)) {
                Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, Color.White)
                    Spacer(GlanceModifier.defaultWeight())
                    Text(title, style = bold(13, TextAlign.End), maxLines = 1)
                }
                Spacer(GlanceModifier.defaultWeight())
                Row(GlanceModifier.fillMaxWidth()) {
                    Spacer(GlanceModifier.defaultWeight())
                    // Low cells: title line and value must both fit.
                    val heightDp = config.viewSize.second / LocalContext.current.resources.displayMetrics.density
                    if (value.isNotEmpty()) Value(value, valueColor, config, max = ((heightDp - 34) / 1.35f).toInt().coerceIn(12, 32))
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

    /** From the left edge to [percent]; [mark]: thin line at the percent where the app starts to brake. */
    fun fromLeft(config: ViewConfig, density: Float, percent: Int, color: Color, mark: Int?): Bitmap = canvas(config, { c, p, w, h, d ->
        p.color = color.toArgb()
        c.drawRect(0f, 0f, w * percent.coerceIn(0, 100) / 100f, h, p)
        if (mark != null) {
            p.color = MUTED.toArgb()
            val x = w * mark / 100f
            c.drawRect(x - d / 2, 0f, x + d / 2, h, p)
        }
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

/** "Brake bar": fills from the left with the brake strength. */
class BrakeBarField(extension: String) : RideControlField(extension, TYPE_ID) {
    /** [goesOut]: the Karoo is the controller and an app is connected; otherwise the bar stays grey. */
    private data class View(val percent: Int, val text: String, val live: Boolean, val zwift: Boolean, val goesOut: Boolean)

    override suspend fun run(context: Context, config: ViewConfig, draw: suspend (@Composable () -> Unit) -> Unit) {
        // One drawing per second: a short press in between shows with its highest value.
        val peak = AtomicInteger(0)
        fun view(p: Int): View {
            val goesOut = Prefs.lightMode(context).value && ShiftRuntime.state.value.kind == RideState.Kind.APP && !ShiftRuntime.appWithoutBrake
            val zwift = Prefs.lightMode(context).value && Prefs.rideApp(context).value == Prefs.RideApp.ZWIFT
            return when {
                !Prefs.brake(context).value -> View(0, "OFF", false, zwift, goesOut)
                BrakeRuntime.status.value == BrakeLink.Status.CONNECTED -> View(p, "$p %", true, zwift, goesOut)
                BrakeRuntime.status.value == BrakeLink.Status.NEEDS_PERMISSION -> View(0, "Open app", false, zwift, goesOut)
                else -> View(0, "No sensor", false, zwift, goesOut)
            }
        }
        var shown: View? = null
        combine(
            BrakeRuntime.percent.onEach { p -> peak.updateAndGet { maxOf(it, p) } },
            BrakeRuntime.status, Prefs.brake(context), Prefs.rideApp(context), ShiftRuntime.state,
        ) { p, _, _, _, _ -> p }.conflate().collect {
            while (true) {
                val now = BrakeRuntime.percent.value
                val v = view(maxOf(now, peak.getAndSet(0)))
                if (v != shown) {
                    draw { Content(config, v) }
                    shown = v
                }
                // The highest value was shown, the lever is elsewhere by now: draw that too.
                if (view(BrakeRuntime.percent.value) == v) break
            }
        }
    }

    @Composable
    override fun Preview(config: ViewConfig) = Content(config, View(60, "60 %", true, false, goesOut = true))

    @Composable
    private fun Content(config: ViewConfig, v: View) {
        val on = ZwiftTarget.BRAKE_ON_PERCENT
        val color = if (!v.goesOut || v.zwift && v.percent < on) BADGE_GREY else HR_ON // grey: the app does not brake
        val density = LocalContext.current.resources.displayMetrics.density
        BarCard(
            config, BarRenderer.fromLeft(config, density, v.percent, color, if (v.zwift && v.live) on else null),
            R.drawable.ic_brake, "BRAKE", v.text, if (v.live) Color.White else MUTED,
        )
    }

    companion object {
        const val TYPE_ID = "homewind-brake-bar"
    }
}

/**
 * "Steering bar": fills from the middle to the side the bar is turned to, full at
 * [SteerTuning.BAR_SHOWN_DEG]; green while it steers. Tap = the current position is straight, double
 * tap = steering off, tap while off = on; the field flashes for each. Data fields know no long press.
 */
class SteerBarField(extension: String) : RideControlField(extension, TYPE_ID) {
    private data class View(val angle: Int, val text: String, val live: Boolean, val dir: SteerDir)

    override suspend fun run(context: Context, config: ViewConfig, draw: suspend (@Composable () -> Unit) -> Unit) {
        var flashed = SteerRuntime.flash.value
        var shown: View? = null
        fun view(): View {
            val st = SteerRuntime.status.value
            val a = st.angle.roundToInt()
            return when {
                !Prefs.steering(context).value -> View(0, "OFF", false, SteerDir.NONE)
                st.running -> View(a, "", true, st.dir) // the bar says it all, no number
                ShiftRuntime.state.value.kind != RideState.Kind.APP -> View(0, "No app", false, SteerDir.NONE)
                else -> View(0, "…", false, SteerDir.NONE)
            }
        }
        combine(Prefs.steering(context), ShiftRuntime.state, SteerRuntime.status, SteerRuntime.flash) { _, _, _, flash -> flash }
            .conflate().collect { flash ->
            if (flash != flashed) {
                flashed = flash
                shown = null
                flash?.let { draw { Flash(config, it.kind) } }
            }
            val v = view() // the newest, also after the flash
            if (v != shown) {
                draw { Content(config, v) }
                shown = v
            }
        }
    }

    @Composable
    override fun Preview(config: ViewConfig) = Content(config, View(8, "", true, SteerDir.RIGHT))

    @Composable
    private fun Content(config: ViewConfig, v: View) {
        val density = LocalContext.current.resources.displayMetrics.density
        BarCard(
            config, BarRenderer.fromMiddle(config, density, v.angle / SteerTuning.BAR_SHOWN_DEG, if (v.dir == SteerDir.NONE) BADGE_GREY else GREEN),
            R.drawable.ic_steer, "STEERING", v.text, if (v.live) Color.White else MUTED,
            GlanceModifier.tap(fieldKey(FieldKey.STEER_BAR)),
        )
    }

    /** The whole cell lights up for one drawing. */
    @Composable
    private fun Flash(config: ViewConfig, kind: BarTap.Action) {
        val (color, text) = when (kind) {
            BarTap.Action.ON -> GREEN to "ON"
            BarTap.Action.OFF -> HR_ON to "OFF"
            else -> POWER_ON to "STRAIGHT"
        }
        Rounded(color, GlanceModifier.fillMaxSize().tap(fieldKey(FieldKey.STEER_BAR))) {
            Value(text, Color.White, config, max = 32)
        }
    }

    companion object {
        const val TYPE_ID = "homewind-steer-bar"
    }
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
