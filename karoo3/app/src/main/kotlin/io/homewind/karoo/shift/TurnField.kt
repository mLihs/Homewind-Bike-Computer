// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.os.RemoteException
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.glance.layout.Box
import androidx.glance.layout.Row
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.unit.ColorProvider
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.internal.ViewEmitter
import io.hammerhead.karooext.models.UpdateGraphicConfig
import io.hammerhead.karooext.models.ViewConfig
import io.homewind.karoo.R
import io.homewind.karoo.fields.HomewindGraphicField
import io.homewind.karoo.ui.BACKGROUND
import io.homewind.karoo.ui.CONTROL_RADIUS
import io.homewind.karoo.ui.FieldKey
import io.homewind.karoo.ui.POWER_ON
import io.homewind.karoo.ui.Rounded
import io.homewind.karoo.ui.Taps
import io.homewind.karoo.ui.fieldKey
import io.homewind.karoo.ui.tap
import io.homewind.ridecontrol.core.RideState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID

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
