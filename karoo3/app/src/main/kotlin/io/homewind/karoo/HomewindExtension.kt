package io.homewind.karoo

import android.util.Log
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.extension.KarooExtension
import io.hammerhead.karooext.internal.Emitter
import io.hammerhead.karooext.models.Device
import io.hammerhead.karooext.models.DeviceEvent
import io.hammerhead.karooext.models.InRideAlert
import io.hammerhead.karooext.models.ReleaseBluetooth
import io.hammerhead.karooext.models.RequestBluetooth
import io.hammerhead.karooext.models.RideState
import io.hammerhead.karooext.models.SystemNotification
import io.homewind.karoo.core.HrStep
import io.homewind.karoo.fields.AppsField
import io.homewind.karoo.fields.ControlField
import io.homewind.karoo.fields.FanColorField
import io.homewind.karoo.fields.FanSpeedField
import io.homewind.karoo.fields.FansSwitchField
import io.homewind.karoo.fields.LightSettingsField
import io.homewind.karoo.fields.GraphField
import io.homewind.karoo.fields.KeysField
import io.homewind.karoo.fields.ModeField
import io.homewind.karoo.fields.SensorsField
import io.homewind.karoo.fields.StatusField
import io.homewind.karoo.fields.cadenceField
import io.homewind.karoo.fields.hrField
import io.homewind.karoo.fields.powerField
import io.homewind.karoo.fields.speedField
import io.homewind.karoo.light.LightRuntime
import io.homewind.ridecontrol.core.ShiftDir
import io.homewind.karoo.shift.BrakeBarField
import io.homewind.karoo.shift.BrakeDevice
import io.homewind.karoo.shift.BrakeField
import io.homewind.karoo.shift.BrakeRuntime
import io.homewind.karoo.shift.SteerBarField
import io.homewind.karoo.shift.SteerField
import io.homewind.karoo.shift.TurnField
import io.homewind.karoo.shift.ShiftField
import io.homewind.karoo.shift.ShiftRuntime
import io.homewind.karoo.shift.SteerRuntime

/**
 * Homewind for Karoo 3 (Homewind 2.2 state API; 2.0/2.1 over the WebSocket).
 *
 * Bonus actions (map them to AXS bonus buttons or Wireless Blips on the Karoo):
 * - `plus`  more wind: HR range −5 bpm
 * - `minus` less wind: HR range +5 bpm
 * - `mode`  Pure → Smart → Hybrid → Pure (Hybrid skipped when Homewind rejects it)
 * - `shift_up`, `shift_down` Virtual Shifting (direct OBC mode, see [ShiftRuntime]); works without Homewind
 */
class HomewindExtension : KarooExtension(EXTENSION_ID, BuildConfig.VERSION_NAME) {
    private lateinit var karoo: KarooSystemService
    private var rideConsumer: String? = null

    override val types by lazy {
        listOf(
            StatusField(EXTENSION_ID),
            FanColorField(EXTENSION_ID),
            ControlField(EXTENSION_ID),
            KeysField(EXTENSION_ID),
            ModeField(EXTENSION_ID),
            FansSwitchField(EXTENSION_ID),
            LightSettingsField(EXTENSION_ID),
            FanSpeedField(EXTENSION_ID, applicationContext),
            AppsField(EXTENSION_ID),
            SensorsField(EXTENSION_ID),
            hrField(EXTENSION_ID),
            powerField(EXTENSION_ID),
            cadenceField(EXTENSION_ID),
            speedField(EXTENSION_ID),
            GraphField(EXTENSION_ID, "homewind-graph", GraphRenderer.Style.TWO_COLOR),
            GraphField(EXTENSION_ID, "homewind-graph-zones", GraphRenderer.Style.ZONES),
            ShiftField(EXTENSION_ID),
            SteerField(EXTENSION_ID),
            BrakeField(EXTENSION_ID),
            BrakeBarField(EXTENSION_ID),
            SteerBarField(EXTENSION_ID),
            TurnField(EXTENSION_ID),
        )
    }

    override fun onCreate() {
        super.onCreate()
        HomewindRuntime.attach(this)
        // Virtual Shifting: watches its switch only; nothing of it starts while the switch is off.
        isolated { ShiftRuntime.attach(this) }
        isolated { SteerRuntime.attach(this) }
        isolated { BrakeRuntime.attach(this) }
        // Homewind Light: only notes the service start; nothing of it runs while Light is off.
        light { LightRuntime.onServiceStart(this) }
        karoo = KarooSystemService(this)
        karoo.connect { connected ->
            // One connection for the whole app: Light's engine reads its streams through this instance.
            light { LightRuntime.onKarooConnection(karoo, connected) }
            if (!connected) {
                isolated { BrakeRuntime.setLease(null) }
                return@connect
            }
            // Brake sensor: the Karoo turns Bluetooth on (and keeps it on) while it is needed.
            isolated {
                BrakeRuntime.setLease { on ->
                    karoo.dispatch(if (on) RequestBluetooth(BRAKE_BLUETOOTH) else ReleaseBluetooth(BRAKE_BLUETOOTH))
                }
            }
            rideConsumer?.let { karoo.removeConsumer(it) }
            rideConsumer = karoo.addConsumer<RideState> { state ->
                // Before acquire: after a process death the first ride state decides whether fans are switched off.
                light { LightRuntime.onRideState(this, state !is RideState.Idle) }
                // Keep the connection during a ride even when no Homewind field is on screen,
                // so the buttons answer at once. Idle → slot freed for the browsers.
                when (state) {
                    is RideState.Recording, is RideState.Paused -> HomewindRuntime.acquire(this, RIDE)
                    is RideState.Idle -> HomewindRuntime.release(RIDE)
                }
                isolated { ShiftRuntime.setRecording(state !is RideState.Idle) }
            }
        }
        HomewindRuntime.alertSink = { title, detail ->
            val sent = karoo.dispatch(
                InRideAlert(
                    id = "homewind",
                    icon = R.drawable.ic_homewind,
                    title = title,
                    detail = detail,
                    autoDismissMs = 3_000L,
                    backgroundColor = R.color.alert_background,
                    textColor = R.color.alert_text,
                ),
            )
            if (!sent) Log.d(TAG, "alert dropped (Karoo system not connected): $title $detail")
        }
        // Homewind Light: own alert id as well.
        LightRuntime.alertSink = { title, detail ->
            val sent = karoo.dispatch(
                InRideAlert(
                    id = LIGHT_ALERT_ID,
                    icon = R.drawable.ic_fan,
                    title = title,
                    detail = detail,
                    autoDismissMs = 5_000L,
                    backgroundColor = R.color.alert_background,
                    textColor = R.color.alert_text,
                ),
            )
            if (!sent) Log.d(TAG, "light alert dropped (Karoo system not connected): $title $detail")
        }
        // Own alert id, so shift alerts do not replace fan alerts.
        ShiftRuntime.alertSink = { title, detail ->
            val sent = karoo.dispatch(
                InRideAlert(
                    id = SHIFT_ALERT_ID,
                    icon = R.drawable.ic_shift,
                    title = title,
                    detail = detail,
                    autoDismissMs = 3_000L,
                    backgroundColor = R.color.alert_background,
                    textColor = R.color.alert_text,
                ),
            )
            if (!sent) Log.d(TAG, "shift alert dropped (Karoo system not connected): $title $detail")
        }
    }

    override fun onDestroy() {
        HomewindRuntime.alertSink = null
        ShiftRuntime.alertSink = null
        LightRuntime.alertSink = null
        isolated { ShiftRuntime.shutdown() }
        isolated { brakeDevice.cancelAll() }
        isolated { BrakeRuntime.setLease(null) }
        isolated { karoo.dispatch(ReleaseBluetooth(BRAKE_BLUETOOTH)) }
        rideConsumer?.let { karoo.removeConsumer(it) }
        karoo.disconnect()
        HomewindRuntime.releaseAll() // in Light: ends the engine, the fans are switched off at once
        light { LightRuntime.onKarooGone() }
        super.onDestroy()
    }

    private val brakeDevice by lazy {
        BrakeDevice(applicationContext, EXTENSION_ID) {
            karoo.dispatch(
                SystemNotification(
                    id = "homewind-brake-permission",
                    header = "Homewind brake sensor",
                    message = "To find it, open Homewind, turn on \"Brake sensor\" and allow \"Nearby devices\".",
                ),
            )
        }
    }

    /** The Karoo's sensor list searches: offer the Homewind brake sensor. */
    override fun startScan(emitter: Emitter<Device>) = isolated { brakeDevice.scan(emitter) }

    override fun connectDevice(uid: String, emitter: Emitter<DeviceEvent>) = isolated { brakeDevice.connect(uid, emitter) }

    override fun onBonusAction(actionId: String) {
        Log.d(TAG, "onBonusAction $actionId")
        when (actionId) {
            ACTION_PLUS -> HomewindActions.step(HrStep.Direction.PLUS)
            ACTION_MINUS -> HomewindActions.step(HrStep.Direction.MINUS)
            ACTION_MODE -> HomewindActions.cycleMode()
            ACTION_FANS -> HomewindActions.toggleFans()
            // Only queues; sending happens on the shift dispatcher, never on this binder thread.
            ACTION_SHIFT_UP -> isolated { ShiftRuntime.enqueue(ShiftDir.UP) }
            ACTION_SHIFT_DOWN -> isolated { ShiftRuntime.enqueue(ShiftDir.DOWN) }
            else -> Log.w(TAG, "unknown action $actionId")
        }
    }

    /** A fault in Virtual Shifting must not affect the fan and sensor features. */
    private inline fun isolated(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "virtual shifting failed", e)
        }
    }

    /** A fault in Homewind Light must not affect the device mode, Virtual Shifting or Steering. */
    private inline fun light(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "homewind light failed", e)
        }
    }

    companion object {
        private const val TAG = "HomewindExtension"
        const val EXTENSION_ID = "homewind"
        private const val RIDE = "ride"
        const val ACTION_PLUS = "plus"
        const val ACTION_MINUS = "minus"
        const val ACTION_MODE = "mode"
        const val ACTION_FANS = "fans_toggle"
        const val ACTION_SHIFT_UP = "shift_up"
        const val ACTION_SHIFT_DOWN = "shift_down"
        private const val SHIFT_ALERT_ID = "homewind-shift"
        private const val LIGHT_ALERT_ID = "homewind-light"
        private const val BRAKE_BLUETOOTH = "homewind-brake"
    }
}
