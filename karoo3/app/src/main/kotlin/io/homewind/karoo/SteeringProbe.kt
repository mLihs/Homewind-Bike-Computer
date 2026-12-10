package io.homewind.karoo

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Steering test (diagnosis): bar angle from the game rotation vector (gyroscope + accelerometer,
 * no magnetometer, so the trainer's magnets do not disturb it).
 *
 * The angle is the direction of the Karoo's x axis (left to right across the screen) in the
 * horizontal plane. That axis turns with the bar and stays roughly level however steep the
 * Karoo is mounted, so the mount angle does not matter. Right = positive.
 */
class SteeringProbe(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    val available: Boolean get() = sensor != null

    private val r = FloatArray(9)
    private var heading: Double? = null
    private var centre = 0.0
    private var startMs = 0L
    private var events = 0
    private var lastRateMs = 0L
    private var rate = 0

    /** Recent angles for the noise and hold values: (time ms, angle). */
    private val recent = ArrayDeque<Pair<Long, Double>>()
    private var minAngle = 0.0
    private var maxAngle = 0.0

    fun start() {
        heading = null
        recent.clear()
        events = 0
        rate = 0
        startMs = System.currentTimeMillis()
        lastRateMs = startMs
        minAngle = 0.0; maxAngle = 0.0
        sensor?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() {
        sm?.unregisterListener(this)
    }

    /** The current bar position becomes 0°. */
    fun setStraight() {
        heading?.let { centre = it }
        recent.clear()
        minAngle = 0.0; maxAngle = 0.0
    }

    /** Angle in degrees relative to "straight", right positive; null before the first value. */
    fun angle(): Double? = heading?.let { wrap(centre - it) }

    fun text(): String {
        val a = angle() ?: return "Waiting for the sensor…"
        val now = System.currentTimeMillis()
        val last2 = recent.filter { now - it.first <= 2_000 }.map { it.second }
        val last10 = recent.filter { now - it.first <= 10_000 }.map { it.second }
        val noise = std(last2)
        val hold = if (last10.isEmpty()) 0.0 else last10.average()
        val t = (now - startMs) / 1000
        return buildString {
            appendLine("Steer  ${sign(a)}°  ${if (a > 1) "R" else if (a < -1) "L" else ""}")
            appendLine(bar(a))
            appendLine("Min ${sign(minAngle)}°  Max ${sign(maxAngle)}°")
            appendLine("Noise (2 s) ±${"%.1f".format(noise)}°")
            appendLine("Mean (10 s) ${"%.1f".format(hold)}°  ← hold the bar straight: this is the drift")
            append("Time ${t / 60}:${"%02d".format(t % 60)}  ·  $rate Hz")
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        // Pass the values as they come: with only 3 values Android computes the 4th itself.
        SensorManager.getRotationMatrixFromVector(r, if (event.values.size > 4) event.values.copyOf(4) else event.values)
        // Device x axis in world coordinates = first column of r; its horizontal direction.
        val h = Math.toDegrees(atan2(r[3].toDouble(), r[0].toDouble()))
        if (heading == null) centre = h
        heading = h
        val a = wrap(centre - h)
        val now = System.currentTimeMillis()
        recent.addLast(now to a)
        while (recent.isNotEmpty() && now - recent.first().first > 10_000) recent.removeFirst()
        if (a < minAngle) minAngle = a
        if (a > maxAngle) maxAngle = a
        events++
        if (now - lastRateMs >= 1_000) {
            rate = events
            events = 0
            lastRateMs = now
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    private companion object {
        fun wrap(d: Double): Double = ((d % 360) + 540) % 360 - 180

        fun sign(d: Double): String = (if (d > 0) "+" else "") + d.roundToInt()

        fun std(v: List<Double>): Double {
            if (v.size < 2) return 0.0
            val m = v.average()
            return sqrt(v.sumOf { (it - m) * (it - m) } / v.size)
        }

        /** Text bar from −30° to +30°, one character per 3°. */
        fun bar(a: Double): String {
            val half = 10
            val pos = (a / 3).roundToInt().coerceIn(-half, half)
            return buildString {
                append("L ")
                for (i in -half..half) append(if (i == pos) '●' else if (i == 0) '|' else '·')
                append(" R")
            }.let { if (abs(a) > 30) "$it  (beyond ±30°)" else it }
        }
    }
}
