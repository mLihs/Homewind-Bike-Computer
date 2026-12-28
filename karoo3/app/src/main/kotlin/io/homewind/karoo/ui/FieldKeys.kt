package io.homewind.karoo.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.glance.LocalContext
import androidx.glance.action.Action
import androidx.glance.appwidget.action.actionSendBroadcast
import io.homewind.karoo.HomewindActions
import io.homewind.karoo.HomewindRuntime
import io.homewind.karoo.Prefs
import io.homewind.karoo.core.HrStep
import io.homewind.karoo.shift.ShiftLog
import io.homewind.karoo.shift.ShiftRuntime
import io.homewind.karoo.shift.SteerRuntime
import io.homewind.ridecontrol.core.ShiftDir
import io.homewind.ridecontrol.core.SteerDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The keys on the graphical data fields.
 *
 * Why not Glance's actionRunCallback: every field is composed with GlanceRemoteViews, which uses
 * the same (invalid) app widget id for all of them. A callback's PendingIntent then only differs
 * by the view id, and keys at the same place in two fields (Shift "−" and Steer "◀") get the
 * same PendingIntent: the field drawn last wins, and a tap on one key runs the other field's
 * action. Each key here is a broadcast to [FieldKeyReceiver] with its own data URI, so every
 * key has its own PendingIntent whatever field it sits in.
 */
enum class FieldKey {
    FAN_PLUS, FAN_MINUS, FAN_MODE, FANS_SWITCH,
    SHIFT_UP, SHIFT_DOWN,
    STEER_LEFT, STEER_RIGHT, STEER_TOGGLE, STEER_STRAIGHT, STEER_BAR,
    TURN_LEFT, TURN_RIGHT, BAR_STEP;

    val uri: Uri get() = Uri.parse("$SCHEME:${name.lowercase()}")

    companion object {
        const val SCHEME = "homewind-key"

        fun of(uri: Uri?): FieldKey? =
            if (uri?.scheme != SCHEME) null
            else entries.firstOrNull { it.name.lowercase() == uri.schemeSpecificPart }
    }
}

/** Click action for [key]; use it instead of actionRunCallback on every field. */
@Composable
fun fieldKey(key: FieldKey): Action =
    actionSendBroadcast(Intent(LocalContext.current, FieldKeyReceiver::class.java).setData(key.uri))

/** Runs the field keys (manifest, not exported). Same behaviour as the former ActionCallbacks. */
class FieldKeyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = FieldKey.of(intent.data) ?: run {
            Log.w(TAG, "unknown field key ${intent.data}")
            return
        }
        val ctx = context.applicationContext
        val pending = goAsync()
        scope.launch {
            try {
                run(ctx, key)
            } catch (e: Throwable) {
                Log.w(TAG, "field key $key failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun run(ctx: Context, key: FieldKey) {
        when (key) {
            FieldKey.FAN_PLUS -> fan(ctx) { HomewindActions.step(HrStep.Direction.PLUS) }
            FieldKey.FAN_MINUS -> fan(ctx) { HomewindActions.step(HrStep.Direction.MINUS) }
            FieldKey.FAN_MODE -> fan(ctx) { HomewindActions.cycleMode() }
            FieldKey.FANS_SWITCH -> fan(ctx) { HomewindActions.toggleFans() }
            FieldKey.SHIFT_UP -> shift(ctx, ShiftDir.UP)
            FieldKey.SHIFT_DOWN -> shift(ctx, ShiftDir.DOWN)
            FieldKey.STEER_LEFT -> steer(ctx, SteerDir.LEFT)
            FieldKey.STEER_RIGHT -> steer(ctx, SteerDir.RIGHT)
            FieldKey.STEER_BAR -> {
                SteerRuntime.attach(ctx)
                SteerRuntime.tapBar(ctx)
            }
            FieldKey.BAR_STEP -> ShiftLog.d("bars: step ${Prefs.nextBarStep(ctx)} ms")
            FieldKey.TURN_LEFT -> junction(ctx, SteerDir.LEFT)
            FieldKey.TURN_RIGHT -> junction(ctx, SteerDir.RIGHT)
            FieldKey.STEER_TOGGLE -> {
                SteerRuntime.attach(ctx)
                val on = !Prefs.steering(ctx).value
                Prefs.setSteering(ctx, on)
                ShiftLog.d("steer field: steering ${if (on) "on" else "off"}")
            }
            FieldKey.STEER_STRAIGHT -> {
                SteerRuntime.attach(ctx)
                SteerRuntime.setStraight()
                ShiftLog.d("steer field: set straight")
            }
        }
    }

    private inline fun fan(ctx: Context, block: () -> Unit) {
        HomewindRuntime.attach(ctx)
        block()
    }

    private fun shift(ctx: Context, dir: ShiftDir) {
        ShiftRuntime.attach(ctx)
        ShiftRuntime.enqueue(dir)
    }

    private fun steer(ctx: Context, dir: SteerDir) {
        ShiftRuntime.attach(ctx)
        SteerRuntime.attach(ctx)
        SteerRuntime.tapSteer(dir)
    }

    private fun junction(ctx: Context, dir: SteerDir) {
        ShiftRuntime.attach(ctx)
        SteerRuntime.attach(ctx)
        ShiftRuntime.junction(dir)
    }

    private companion object {
        const val TAG = "HomewindKeys"
        /** Off the main thread, like Glance's own callback receiver. */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
