// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.SteerDir
import android.content.Context
import android.os.RemoteException
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.internal.ViewEmitter
import io.hammerhead.karooext.models.UpdateGraphicConfig
import io.hammerhead.karooext.models.ViewConfig
import io.homewind.karoo.Prefs
import io.homewind.karoo.fields.HomewindGraphicField
import io.homewind.karoo.ui.BACKGROUND
import io.homewind.karoo.ui.CONTROL
import io.homewind.karoo.ui.CONTROL_RADIUS
import io.homewind.karoo.ui.GREEN
import io.homewind.karoo.ui.MUTED
import io.homewind.karoo.ui.ORANGE
import io.homewind.karoo.ui.Rounded
import io.homewind.karoo.ui.Taps
import io.homewind.karoo.ui.tap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Steering field for MyWhoosh (OpenBikeControl):
 *
 * - ◀ / ▶ outer keys: steer left / right, held 800 ms like BikeControl (turn at the junction).
 * - Middle top: ON / OFF for steering with the Karoo (same setting as in the app settings).
 *   Glance fields only support taps, no long press, so on/off is its own key.
 * - Middle bottom: bar angle (or why steering waits); tap = set straight.
 */
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class SteerField(extension: String) : DataTypeImpl(extension, TYPE_ID) {
    private val glance = GlanceRemoteViews()

    /** What the field shows; angle in whole degrees so small noise does not re-render. */
    private data class View(val on: Boolean, val text: String, val color: Color, val dir: SteerDir, val app: Boolean = false)

    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        runCatching { emitter.onNext(UpdateGraphicConfig(showHeader = false)) }
        val key = "view:$typeId:${UUID.randomUUID()}"
        if (!config.preview) {
            ShiftRuntime.attach(context)
            SteerRuntime.attach(context)
            ShiftRuntime.acquire(key)
        }
        val job = ShiftRuntime.scope.launch(Dispatchers.Default) {
            if (config.preview) {
                render(context, config, emitter, View(true, "+12°", GREEN, SteerDir.RIGHT, app = true))
                return@launch
            }
            combine(Prefs.steering(context), Prefs.virtualShifting(context), ShiftRuntime.state, SteerRuntime.status) { on, shifting, shift, st ->
                val app = shifting && shift.kind == RideState.Kind.APP
                when {
                    !on -> View(false, "Steering off", MUTED, SteerDir.NONE, app)
                    !shifting -> View(true, "Needs Virtual Shifting", ORANGE, SteerDir.NONE)
                    shift.kind != RideState.Kind.APP || !st.running -> View(true, if (app) "Waiting for sensor" else "Waiting for app", MUTED, SteerDir.NONE, app)
                    else -> {
                        val a = st.angle.roundToInt()
                        View(true, "${if (a > 0) "+" else ""}$a°", GREEN, st.dir, app)
                    }
                }
            }.distinctUntilChanged().conflate().collect { view ->
                if (!render(context, config, emitter, view)) throw CancellationException("host gone")
                delay(HomewindGraphicField.MIN_RENDER_MS)
            }
        }
        if (!config.preview) job.invokeOnCompletion { ShiftRuntime.release(key) }
        emitter.setCancellable { job.cancel() }
    }

    private suspend fun render(context: Context, config: ViewConfig, emitter: ViewEmitter, view: View): Boolean {
        return try {
            val result = glance.compose(context, DpSize.Unspecified) { Taps(!config.preview) { Content(config, view) } }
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
    }

    @Composable
    private fun Content(config: ViewConfig, view: View) {
        // [◀]  [ON/OFF over angle]  [▶] — the outer keys are the junction steer keys,
        // dimmed without an app (a tap then shows the no-app alert).
        val steerBg = if (view.app) STEER_KEY else STEER_KEY.copy(alpha = 0.25f)
        val narrow = config.viewSize.first < config.viewSize.second * 2
        Rounded(BACKGROUND, GlanceModifier.fillMaxSize()) {
            Row(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Key("◀\uFE0E", steerBg, Color.White, actionRunCallback<SteerLeftAction>(), GlanceModifier.defaultWeight().fillMaxHeight(), 26)
                Column(GlanceModifier.defaultWeight().fillMaxHeight()) {
                    Key(if (view.on) "ON" else "OFF", if (view.on) GREEN else CONTROL, if (view.on) Color.Black else Color.White,
                        actionRunCallback<SteerToggleAction>(), GlanceModifier.defaultWeight().fillMaxWidth(), 14)
                    Status(view, narrow, GlanceModifier.defaultWeight().fillMaxWidth().tap(actionRunCallback<SteerStraightAction>()))
                }
                Key("▶\uFE0E", steerBg, Color.White, actionRunCallback<SteerRightAction>(), GlanceModifier.defaultWeight().fillMaxHeight(), 26)
            }
        }
    }

    @Composable
    private fun Key(label: String, bg: Color, fg: Color, action: androidx.glance.action.Action, modifier: GlanceModifier, sizeSp: Int) {
        Box(modifier = modifier.padding(2.dp)) {
            Rounded(bg, GlanceModifier.fillMaxSize().tap(action), CONTROL_RADIUS) {
                Text(label, style = TextStyle(color = ColorProvider(fg), fontSize = sizeSp.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center), maxLines = 1)
            }
        }
    }

    /** Angle, or why steering waits; tap = set straight. Arrow shows the key the bar holds. */
    @Composable
    private fun Status(view: View, narrow: Boolean, modifier: GlanceModifier) {
        val arrowL = if (view.dir == SteerDir.LEFT) "◀\uFE0E" else ""
        val arrowR = if (view.dir == SteerDir.RIGHT) "▶\uFE0E" else ""
        val big = view.text.endsWith("°")
        Box(modifier = modifier.padding(2.dp), contentAlignment = Alignment.Center) {
            Text(
                arrowL + view.text + arrowR,
                style = TextStyle(
                    color = ColorProvider(view.color),
                    fontSize = if (big) (if (narrow) 15.sp else 20.sp) else (if (narrow) 9.sp else 11.sp),
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                ),
                maxLines = if (big) 1 else 2,
            )
        }
    }

    companion object {
        const val TYPE_ID = "homewind-steer"
        private val STEER_KEY = io.homewind.karoo.ui.POWER_ON
    }
}

/** ◀ key: steer left, held like a long press. */
class SteerLeftAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        ShiftRuntime.attach(context)
        SteerRuntime.attach(context)
        SteerRuntime.tapSteer(SteerDir.LEFT)
    }
}

/** ▶ key: steer right, held like a long press. */
class SteerRightAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        ShiftRuntime.attach(context)
        SteerRuntime.attach(context)
        SteerRuntime.tapSteer(SteerDir.RIGHT)
    }
}

/** ON / OFF key: the same setting as the switch in the settings. */
class SteerToggleAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        SteerRuntime.attach(context)
        val on = !Prefs.steering(context).value
        Prefs.setSteering(context, on)
        ShiftLog.d("steer field: steering ${if (on) "on" else "off"}")
    }
}

/** STRAIGHT key: the current bar position becomes straight. */
class SteerStraightAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        SteerRuntime.attach(context)
        SteerRuntime.setStraight()
        ShiftLog.d("steer field: set straight")
    }
}
