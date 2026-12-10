// Written from the OpenBikeControl specification (MIT); contains no third-party implementation code.
package io.homewind.karoo.shift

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
import androidx.glance.action.actionParametersOf
import io.homewind.karoo.ui.tap
import io.homewind.karoo.ui.Taps
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ColumnScope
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
import io.homewind.karoo.fields.HomewindGraphicField
import io.homewind.karoo.ui.BACKGROUND
import io.homewind.karoo.ui.CADENCE_ON
import io.homewind.karoo.ui.CONTROL_RADIUS
import io.homewind.karoo.ui.GREEN
import io.homewind.karoo.ui.HR_ON
import io.homewind.karoo.ui.ORANGE
import io.homewind.karoo.ui.POWER_ON
import io.homewind.karoo.ui.Rounded
import io.homewind.karoo.ui.SPEED_ON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/** One OBC button on a field: spec id, label, key colour. */
data class ObcKey(val id: Int, val label: String, val color: Color, val dark: Boolean = false)

/**
 * Fields with OpenBikeControl navigation keys for MyWhoosh (Virtual Shifting must be on and an
 * app connected). A tap sends press, 100 ms, release; without an app the keys look dimmed and a
 * tap shows the same alert as a shift.
 *
 * - [Kind.PAD]: cross of Up / Left / OK / Right / Down, fills the cell (square cell: half width, two rows).
 * - [Kind.MENU]: Back, Menu, Home, in a row when the cell is wider than high, else stacked.
 * - [Kind.VIEW]: Camera view (next camera in the app).
 */
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class ObcKeysField(extension: String, private val kind: Kind) : DataTypeImpl(extension, kind.typeId) {
    enum class Kind(val typeId: String) {
        PAD("homewind-obc-pad"),
        MENU("homewind-obc-menu"),
        VIEW("homewind-obc-view"),
    }

    private val glance = GlanceRemoteViews()

    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        runCatching { emitter.onNext(UpdateGraphicConfig(showHeader = false)) }
        val key = "view:$typeId:${UUID.randomUUID()}"
        if (!config.preview) {
            ShiftRuntime.attach(context)
            ShiftRuntime.acquire(key)
        }
        val job = ShiftRuntime.scope.launch(Dispatchers.Default) {
            if (config.preview) {
                render(context, config, emitter, active = true)
                return@launch
            }
            var last: Boolean? = null
            ShiftRuntime.state.collect { state ->
                val active = state.kind == ShiftState.Kind.APP
                if (active != last) {
                    if (!render(context, config, emitter, active)) throw CancellationException("host gone")
                    last = active
                    delay(HomewindGraphicField.MIN_RENDER_MS)
                }
            }
        }
        if (!config.preview) job.invokeOnCompletion { ShiftRuntime.release(key) }
        emitter.setCancellable { job.cancel() }
    }

    private suspend fun render(context: Context, config: ViewConfig, emitter: ViewEmitter, active: Boolean): Boolean {
        return try {
            val result = glance.compose(context, DpSize.Unspecified) { Taps(!config.preview) { Content(config, active) } }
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
    private fun Content(config: ViewConfig, active: Boolean) {
        Rounded(BACKGROUND, GlanceModifier.fillMaxSize()) {
            when (kind) {
                Kind.PAD -> Pad(active)
                Kind.MENU -> Strip(MENU_KEYS, config, active)
                Kind.VIEW -> Strip(VIEW_KEYS, config, active)
            }
        }
    }

    @Composable
    private fun Pad(active: Boolean) {
        Column(GlanceModifier.fillMaxSize()) {
            PadRow(null, UP, null, active)
            PadRow(LEFT, OK, RIGHT, active)
            PadRow(null, DOWN, null, active)
        }
    }

    @Composable
    private fun ColumnScope.PadRow(a: ObcKey?, b: ObcKey?, c: ObcKey?, active: Boolean) {
        Row(GlanceModifier.fillMaxWidth().defaultWeight()) {
            for (k in listOf(a, b, c)) {
                val m = GlanceModifier.defaultWeight().fillMaxHeight()
                if (k == null) Box(m) {} else KeyBox(k, m, active, 22)
            }
        }
    }

    @Composable
    private fun Strip(keys: List<ObcKey>, config: ViewConfig, active: Boolean) {
        val wide = config.viewSize.first >= config.viewSize.second
        if (wide) {
            Row(GlanceModifier.fillMaxSize()) {
                keys.forEach { KeyBox(it, GlanceModifier.defaultWeight().fillMaxHeight(), active, 16) }
            }
        } else {
            Column(GlanceModifier.fillMaxSize()) {
                keys.forEach { KeyBox(it, GlanceModifier.defaultWeight().fillMaxWidth(), active, 16) }
            }
        }
    }

    @Composable
    private fun KeyBox(key: ObcKey, modifier: GlanceModifier, active: Boolean, textSp: Int) {
        val tap = actionRunCallback<ObcKeyAction>(actionParametersOf(ObcKeyAction.BUTTON to key.id))
        // Without an app: same colour at about 25 %, still tappable (shows the alert).
        val bg = if (active) key.color else key.color.copy(alpha = 0.25f)
        val fg = if (key.dark && active) Color.Black else Color.White
        Box(modifier = modifier.padding(2.dp)) {
            Rounded(bg, GlanceModifier.fillMaxSize().tap(tap), CONTROL_RADIUS) {
                Text(
                    key.label,
                    style = TextStyle(color = ColorProvider(fg), fontSize = textSp.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center),
                    maxLines = 1,
                )
            }
        }
    }

    companion object {
        val UP = ObcKey(0x10, "▲\uFE0E", SPEED_ON, dark = true)
        val DOWN = ObcKey(0x11, "▼\uFE0E", CADENCE_ON)
        val LEFT = ObcKey(0x12, "◀\uFE0E", POWER_ON)
        val RIGHT = ObcKey(0x13, "▶\uFE0E", HR_ON)
        val OK = ObcKey(0x14, "OK", GREEN, dark = true)
        val MENU_KEYS = listOf(
            ObcKey(0x15, "Back", ORANGE, dark = true),
            ObcKey(0x16, "Menu", POWER_ON),
            ObcKey(0x17, "Home", CADENCE_ON),
        )
        val VIEW_KEYS = listOf(ObcKey(0x40, "Camera", SPEED_ON, dark = true))

        /** Ids a field may send; a tap with any other id is ignored. */
        val ALLOWED: Set<Int> = (listOf(UP, DOWN, LEFT, RIGHT, OK) + MENU_KEYS + VIEW_KEYS).map { it.id }.toSet()
    }
}

/** Key tap: only queues on the shift scope, like the shift keys. */
class ObcKeyAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val id = parameters[BUTTON]
        ShiftRuntime.attach(context)
        ShiftLog.d("key tap ${id?.let { "%02X".format(it) } ?: "without id"}")
        if (id == null || id !in ObcKeysField.ALLOWED) return
        ShiftRuntime.tapButton(id)
    }

    companion object {
        val BUTTON = ActionParameters.Key<Int>("obc_button")
    }
}
