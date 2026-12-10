package io.homewind.karoo

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.roundToInt

/**
 * Diagnosis for steering: which motion sensors the Karoo has (is there a gyroscope?) and their
 * live values while the bar is turned on the trainer. Read-only, nothing is sent anywhere.
 */
class SensorProbe(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(SensorManager::class.java)

    private val gyro: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accel: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val mag: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    private val game: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    private val gyroRate = FloatArray(3)
    private val gyroAngle = DoubleArray(3) // integrated since start, degrees
    private var gyroLastNs = 0L
    private val accelValue = FloatArray(3)
    private val magValue = FloatArray(3)
    private val gameValue = FloatArray(5)
    private var haveAccel = false
    private var haveMag = false
    private var haveGame = false
    private var gameYaw0: Double? = null
    private var heading0: Double? = null

    /** One line per motion sensor, then every sensor the system lists. */
    fun summary(): String {
        if (sm == null) return "No sensor service."
        fun line(label: String, s: Sensor?) =
            if (s == null) "$label: no" else "$label: yes (${s.name}, ${s.vendor})"
        val all = sm.getSensorList(Sensor.TYPE_ALL)
        return buildString {
            appendLine(line("Gyroscope", gyro))
            appendLine(line("Accelerometer", accel))
            appendLine(line("Magnetometer", mag))
            appendLine(line("Game rotation vector", game))
            appendLine()
            appendLine("All sensors (${all.size}):")
            all.forEach { appendLine("· ${it.stringType.removePrefix("android.sensor.")}: ${it.name}") }
        }.trimEnd()
    }

    fun start() {
        gyroAngle.fill(0.0)
        gyroRate.fill(0f)
        gameValue.fill(0f)
        gyroLastNs = 0L
        gameYaw0 = null
        heading0 = null
        haveAccel = false; haveMag = false; haveGame = false
        listOfNotNull(gyro, accel, mag, game).forEach { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() {
        sm?.unregisterListener(this)
    }

    /** Current values; angles are relative to the moment the live view started. */
    fun live(): String = buildString {
        if (gyro != null) {
            appendLine("Gyro rate °/s  x ${deg(gyroRate[0])}  y ${deg(gyroRate[1])}  z ${deg(gyroRate[2])}")
            appendLine("Gyro angle °   x ${gyroAngle[0].roundToInt()}  y ${gyroAngle[1].roundToInt()}  z ${gyroAngle[2].roundToInt()}")
        } else {
            appendLine("Gyro: none")
        }
        if (haveAccel) appendLine("Accel m/s²  x ${f(accelValue[0])}  y ${f(accelValue[1])}  z ${f(accelValue[2])}")
        if (haveAccel && haveMag) {
            val r = FloatArray(9)
            val o = FloatArray(3)
            if (SensorManager.getRotationMatrix(r, null, accelValue, magValue)) {
                SensorManager.getOrientation(upright(r), o)
                val h = Math.toDegrees(o[0].toDouble())
                if (heading0 == null) heading0 = h
                appendLine("Compass heading °  ${h.roundToInt()}  (change ${wrap(h - heading0!!).roundToInt()})")
            }
        }
        if (haveMag) appendLine("Magnetic field µT  x ${f(magValue[0])}  y ${f(magValue[1])}  z ${f(magValue[2])}")
        if (haveGame) {
            val r = FloatArray(9)
            val o = FloatArray(3)
            SensorManager.getRotationMatrixFromVector(r, gameValue)
            SensorManager.getOrientation(upright(r), o)
            val yaw = Math.toDegrees(o[0].toDouble())
            if (gameYaw0 == null) gameYaw0 = yaw
            appendLine("Game rotation yaw °  change ${wrap(yaw - gameYaw0!!).roundToInt()}")
        }
    }.trimEnd()

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                if (gyroLastNs != 0L) {
                    val dt = (event.timestamp - gyroLastNs) / 1e9
                    for (i in 0..2) gyroAngle[i] += Math.toDegrees(event.values[i].toDouble()) * dt
                }
                gyroLastNs = event.timestamp
                event.values.copyInto(gyroRate, endIndex = 3)
            }
            Sensor.TYPE_ACCELEROMETER -> { event.values.copyInto(accelValue, endIndex = 3); haveAccel = true }
            Sensor.TYPE_MAGNETIC_FIELD -> { event.values.copyInto(magValue, endIndex = 3); haveMag = true }
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                gameValue.fill(0f)
                event.values.copyInto(gameValue, endIndex = minOf(event.values.size, gameValue.size))
                haveGame = true
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    /** The Karoo stands steep on the bar: remap so the heading does not jump near 90° pitch. */
    private fun upright(r: FloatArray): FloatArray {
        val out = FloatArray(9)
        return if (SensorManager.remapCoordinateSystem(r, SensorManager.AXIS_X, SensorManager.AXIS_Z, out)) out else r
    }

    private fun deg(rad: Float) = Math.toDegrees(rad.toDouble()).roundToInt()
    private fun f(v: Float) = "%.2f".format(v)
    private fun wrap(d: Double): Double = ((d + 540) % 360) - 180
}
