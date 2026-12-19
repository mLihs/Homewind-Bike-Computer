// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import io.homewind.karoo.Prefs
import io.homewind.ridecontrol.core.RideResult
import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.RideTarget
import io.homewind.ridecontrol.core.SteerDir
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Steering with the Karoo (beta): the bar angle from the game rotation vector holds the OBC
 * steer keys 0x18 / 0x19 in the connected app (MyWhoosh).
 *
 * Runs only while the steering switch is on, Virtual Shifting is on and an app is connected;
 * otherwise the sensor is off. Sensor events come on their own thread; every bar change goes
 * through [keys] (a FIFO mutex around the session check and the call), so changes keep their
 * order and a change from a stopped sensor session never goes out.
 *
 * The key itself is held by the ride control target ([ShiftRuntime.steer] / [ShiftRuntime.turn]):
 * it presses it for an app that connects while another stays connected, follows the field key's
 * ownership model (800 ms, the bar takes over) and releases a held key on stop. When the last app
 * goes (Wi-Fi off, app closed) the sensor stops and lets go; the bar presses again once it is back.
 */
object SteerRuntime : SensorEventListener {
    private val lock = Any()
    @Volatile private var attached = false
    private var sm: SensorManager? = null

    // Guarded by lock.
    private var thread: HandlerThread? = null
    private val logic = SteerLogic()
    private var lastDir = SteerDir.NONE
    /** Rises on every sensor start and stop; a key change from an older session is dropped. */
    private var session = 0L
    private val r = FloatArray(9)
    private val v4 = FloatArray(4)

    /** Serialises bar changes (session check and call), in the order the sensor gave them. */
    private val keys = Mutex()

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    data class Status(val running: Boolean = false, val angle: Double = 0.0, val dir: SteerDir = SteerDir.NONE)

    fun attach(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (attached) return
            attached = true
        }
        sm = ctx.getSystemService(SensorManager::class.java)
        ShiftRuntime.scope.launch {
            combine(Prefs.steering(ctx), Prefs.virtualShifting(ctx), ShiftRuntime.state) { steer, shifting, s ->
                steer && shifting && s.kind == RideState.Kind.APP
            }.distinctUntilChanged().collect { on -> if (on) startSensor() else stopSensor() }
        }
    }

    /** The current bar position becomes straight (settings button). */
    fun setStraight() {
        synchronized(lock) {
            logic.setStraight()
            lastDir = SteerDir.NONE
            if (thread != null) _status.value = Status(true, 0.0, SteerDir.NONE)
        }
        ShiftRuntime.scope.launch { apply(SteerDir.NONE) }
    }

    /**
     * Steer key from the field: held [RideTarget.TURN_HOLD_MS] like a long press (MyWhoosh turns
     * at the next junction). The target drops it (FAILED) during another field key or while the
     * bar holds a steer key; the bar may take the key over during the hold.
     */
    fun tapSteer(dir: SteerDir) {
        if (dir == SteerDir.NONE) return
        ShiftRuntime.scope.launch {
            when (val r = ShiftRuntime.turn(dir)) {
                RideResult.SENT -> ShiftLog.d("steer key $dir held ${RideTarget.TURN_HOLD_MS} ms")
                RideResult.FAILED -> ShiftLog.d("steer key $dir skipped (field key running, bar holds a key, or not sent)")
                RideResult.NO_APP, RideResult.OFF -> ShiftRuntime.notifySteer(r)
            }
        }
    }

    fun available(context: Context): Boolean =
        context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null

    private suspend fun startSensor() {
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (sensor == null) {
            ShiftLog.d("steer: no game rotation vector")
            return
        }
        synchronized(lock) {
            if (thread != null) return
            logic.reset()
            lastDir = SteerDir.NONE
            session++
            val t = HandlerThread("homewind-steer").also { it.start() }
            thread = t // before registering: the first event may come at once
            if (sm?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, Handler(t.looper)) != true) {
                thread = null
                t.quitSafely()
                ShiftLog.d("steer: sensor registration failed")
                return
            }
            _status.value = Status(running = true)
        }
        ShiftLog.d("steer: sensor on")
    }

    private suspend fun stopSensor() {
        synchronized(lock) {
            val t = thread ?: return@synchronized
            sm?.unregisterListener(this)
            t.quitSafely()
            thread = null
            session++
            lastDir = SteerDir.NONE
            _status.value = Status()
            ShiftLog.d("steer: sensor off")
        }
        apply(SteerDir.NONE)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val changed: SteerDir?
        val sess: Long
        synchronized(lock) {
            if (thread == null) return
            val values = if (event.values.size > 4) event.values.copyInto(v4, 0, 0, 4) else event.values
            SensorManager.getRotationMatrixFromVector(r, values)
            // Device x axis (left to right across the screen) in the horizontal plane.
            val heading = Math.toDegrees(atan2(r[3].toDouble(), r[0].toDouble()))
            // Sensor time (ns): correct spacing even when the sensor hub delivers in bursts.
            val dir = logic.update(heading, event.timestamp / 1_000_000)
            val angle = logic.angle
            val prev = _status.value
            if (prev.dir != dir || abs(prev.angle - angle) >= 0.5) _status.value = Status(true, angle, dir)
            changed = if (dir != lastDir) dir else null
            lastDir = dir
            sess = session
        }
        if (changed != null) ShiftRuntime.scope.launch { apply(changed, sess) }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    /** Hands the bar's direction to the target (NONE lets go). */
    private suspend fun apply(dir: SteerDir, from: Long? = null) {
        keys.withLock {
            // A press queued before the sensor stopped must not go out after the final release,
            // nor in a later session.
            val (running, current) = synchronized(lock) { (thread != null) to session }
            if (from != null && from != current) return@withLock
            val target = if (running) dir else SteerDir.NONE
            val r = ShiftRuntime.steer(target)
            ShiftLog.d("steer: $target $r")
        }
    }
}
