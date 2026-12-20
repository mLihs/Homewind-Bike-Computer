// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import io.homewind.karoo.Prefs
import io.homewind.karoo.ui.FieldKey
import io.homewind.karoo.ui.fieldKey
import io.homewind.ridecontrol.core.RideState
import android.content.Context
import android.os.RemoteException
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.Action
import androidx.glance.action.actionStartActivity
import io.homewind.karoo.ui.tap
import io.homewind.karoo.ui.Taps
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.internal.ViewEmitter
import io.hammerhead.karooext.models.UpdateGraphicConfig
import io.hammerhead.karooext.models.ViewConfig
import io.homewind.karoo.R
import io.homewind.karoo.WifiActivity
import io.homewind.karoo.fields.HomewindGraphicField
import io.homewind.karoo.ui.BACKGROUND
import io.homewind.karoo.ui.CONTROL
import io.homewind.karoo.ui.CONTROL_RADIUS
import io.homewind.karoo.ui.GREEN
import io.homewind.karoo.ui.KEY_INACTIVE
import io.homewind.karoo.ui.ORANGE
import io.homewind.karoo.ui.Rounded
import io.homewind.karoo.ui.bold
import io.homewind.karoo.ui.small
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import java.util.UUID

/**
 * "Virtual Shifting": state text (Off, Wi-Fi off, No App, app name, Reconnect) and the keys
 * "−" (Shift Down) and "+" (Shift Up). No gear counter: OBC returns no gear number.
 *
 * Its own [DataTypeImpl], not [HomewindGraphicField]: that one holds a Homewind connection and
 * shows "Set up"/"Offline" without one, which is wrong in direct mode. Same look (colours,
 * [Rounded], keys) and the same render throttle ([HomewindGraphicField.MIN_RENDER_MS]).
 */
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class ShiftField(extension: String) : DataTypeImpl(extension, TYPE_ID) {
    private val glance = GlanceRemoteViews()

    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        runCatching { emitter.onNext(UpdateGraphicConfig(showHeader = false)) }
        val key = "view:$typeId:${UUID.randomUUID()}"
        if (!config.preview) {
            ShiftRuntime.attach(context)
            ShiftRuntime.acquire(key) // the open field keeps direct mode running (switch on)
        }
        // Shift scope (supervised, own handler); drawing off the shift thread.
        val job = ShiftRuntime.scope.launch(Dispatchers.Default) {
            if (config.preview) {
                // Field picker: example state, no server.
                render(context, config, emitter, RideState.app("MyWhoosh"), false)
                return@launch
            }
            // StateFlow is conflated already: a slow render sees only the newest state.
            // The hint depends on the switch and the setting too, so redraw when they change.
            combine(
                ShiftRuntime.state,
                Prefs.virtualShifting(context),
                Prefs.controlWithoutRecording(context),
            ) { state, on, indoor -> state to (on && !indoor) }
                .distinctUntilChanged()
                .collect { (state, waitsForRide) ->
                    if (!render(context, config, emitter, state, waitsForRide)) throw CancellationException("host gone")
                    delay(HomewindGraphicField.MIN_RENDER_MS)
                }
        }
        if (!config.preview) job.invokeOnCompletion { ShiftRuntime.release(key) }
        emitter.setCancellable { job.cancel() }
    }

    /** Draws [state]; false when the Karoo is gone and the view should stop. */
    private suspend fun render(context: Context, config: ViewConfig, emitter: ViewEmitter, state: RideState, waitsForRide: Boolean): Boolean {
        return try {
            val result = glance.compose(context, DpSize.Unspecified) { Taps(!config.preview) { Content(config, state, waitsForRide) } }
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
    private fun Content(config: ViewConfig, state: RideState, waitsForRide: Boolean) {
        val widthDp = config.viewSize.first / LocalContext.current.resources.displayMetrics.density
        val active = state.kind == RideState.Kind.APP
        val down = fieldKey(FieldKey.SHIFT_DOWN)
        val up = fieldKey(FieldKey.SHIFT_UP)
        Rounded(BACKGROUND, GlanceModifier.fillMaxSize()) {
            if (widthDp >= WIDE_DP) {
                // Wide: − | state | +
                Row(modifier = GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    ShiftKey(R.drawable.ic_minus, down, GlanceModifier.width(56.dp).fillMaxHeight(), active)
                    StateLabel(state, waitsForRide, GlanceModifier.defaultWeight().fillMaxHeight())
                    ShiftKey(R.drawable.ic_plus, up, GlanceModifier.width(56.dp).fillMaxHeight(), active)
                }
            } else {
                // Narrow: state on top, the two keys below.
                Column(modifier = GlanceModifier.fillMaxSize()) {
                    StateLabel(state, waitsForRide, GlanceModifier.fillMaxWidth())
                    Row(modifier = GlanceModifier.defaultWeight().fillMaxWidth()) {
                        ShiftKey(R.drawable.ic_minus, down, GlanceModifier.defaultWeight().fillMaxHeight(), active)
                        ShiftKey(R.drawable.ic_plus, up, GlanceModifier.defaultWeight().fillMaxHeight(), active)
                    }
                }
            }
        }
    }

    @Composable
    private fun StateLabel(state: RideState, waitsForRide: Boolean, modifier: GlanceModifier) {
        // Wi-Fi off: a tap on the text opens WifiActivity (turns Wi-Fi on), as on the other fields.
        val tappable = if (state.kind == RideState.Kind.NO_WIFI) modifier.tap(actionStartActivity<WifiActivity>()) else modifier
        Column(
            modifier = tappable.padding(horizontal = 2.dp, vertical = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(TITLE, style = small(), maxLines = 1)
            val color = when (state.kind) {
                RideState.Kind.APP -> GREEN
                RideState.Kind.LOST -> ORANGE
                else -> Color.White
            }
            Text(state.text, style = bold(18).copy(color = ColorProvider(color)), maxLines = 1)
            if (state.kind == RideState.Kind.OFF && waitsForRide) {
                // Direct mode waits for a recorded ride ("Control without recording" is off).
                Text("Starts with the ride", style = small(), maxLines = 1)
            }
            if (state.kind == RideState.Kind.NO_WIFI) {
                Text(
                    "Tap to turn Wi-Fi on",
                    style = TextStyle(color = ColorProvider(GREEN), fontSize = 12.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center),
                    maxLines = 1,
                )
            }
        }
    }

    /**
     * Shift key. Without an app it looks disabled (icon at about 25 %) but still takes the tap,
     * which then shows "No app connected" like a bonus action.
     */
    @Composable
    private fun ShiftKey(icon: Int, action: Action, modifier: GlanceModifier, active: Boolean) {
        Box(modifier = modifier.padding(2.dp)) {
            Rounded(CONTROL, GlanceModifier.fillMaxSize().tap(action), CONTROL_RADIUS) {
                Image(
                    provider = ImageProvider(icon),
                    contentDescription = null,
                    modifier = GlanceModifier.size(24.dp),
                    colorFilter = ColorFilter.tint(ColorProvider(if (active) Color.White else KEY_INACTIVE)),
                )
            }
        }
    }

    companion object {
        const val TYPE_ID = "homewind-shift"
        private const val TITLE = "Virtual Shifting"

        /** From this cell width (dp) the keys sit left and right of the state. */
        private const val WIDE_DP = 240f
    }
}
