// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import java.util.UUID

/**
 * The Homewind brake sensor over Bluetooth LE: an OpenBikeControl button device that only has the
 * brake. Pure parsing and rules, no Android classes.
 */
object BrakeProtocol {
    /** Advertised OpenBikeControl service; other controllers use it too, [MODEL] tells the sensor apart. */
    val SERVICE: UUID = UUID.fromString("d273f680-d548-419d-b9d1-fa0472345229")
    /** Read and notify: button state. */
    val BUTTONS: UUID = UUID.fromString("d273f681-d548-419d-b9d1-fa0472345229")
    val DEVICE_INFO: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    val MODEL_NUMBER: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
    /** Turns notifications on for a characteristic (Bluetooth standard descriptor). */
    val NOTIFY_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Homewind's own service (sensor software 1.1.0 and later): calibration. */
    val CAL_SERVICE: UUID = UUID.fromString("6f0c5a10-3b1e-4c57-9a4d-2e8b71d0c3a6")
    /** Write [CAL_START]; notifies [BrakeCalibration] messages. */
    val CALIBRATION: UUID = UUID.fromString("6f0c5a11-3b1e-4c57-9a4d-2e8b71d0c3a6")
    val CAL_START = byteArrayOf(0x01)

    const val MODEL = "Brake Sensor"

    /** Bluetooth name of the sensor (in the scan response). */
    const val NAME = "Homewind Brake"

    private const val UID_PREFIX = "brake-"

    /** Id of a sensor in the Karoo's sensor list. */
    fun uid(address: String) = UID_PREFIX + address

    /** Bluetooth address from [uid], null when it is not one of ours. */
    fun address(uid: String): String? =
        uid.takeIf { it.startsWith(UID_PREFIX) }?.removePrefix(UID_PREFIX)?.takeIf { ADDRESS.matches(it) }

    private val ADDRESS = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")

    private const val MSG_BUTTONS = 0x01
    private const val BUTTON_BRAKE = 0x1A

    /**
     * Brake strength 0..100 from a button message (01, then pairs of button and value), null when
     * it holds no valid brake value. 0x00 released, 0x01 pressed without a strength (100 %),
     * 0x02..0x65 = 1..100 %. The last brake pair counts.
     */
    fun percent(message: ByteArray): Int? {
        if (message.size < 3 || message[0].toInt() != MSG_BUTTONS) return null
        var result: Int? = null
        var i = 1
        while (i + 1 < message.size) {
            if (message[i].toInt() and 0xFF == BUTTON_BRAKE) {
                when (val v = message[i + 1].toInt() and 0xFF) {
                    0x00 -> result = 0
                    0x01 -> result = 100
                    in 0x02..0x65 -> result = v - 1
                }
            }
            i += 2
        }
        return result
    }

    /** The model number may end with a zero byte or spaces. */
    fun isBrakeSensor(model: ByteArray?): Boolean =
        model != null && String(model, Charsets.UTF_8).trimEnd('\u0000', ' ') == MODEL
}

/** Calibration of 100 %: the sensor takes the strongest pull within a few seconds. */
data class BrakeCalibration(
    val state: State,
    /** Time left to pull. */
    val leftMs: Int = 0,
    /** Strongest pull so far in percent of the calibration before (above 100 = harder). */
    val level: Int = 0,
    /** When the message came in (ms). */
    val at: Long,
) {
    enum class State { RUNNING, DONE, DONE_HIGH, TOO_WEAK, NO_ZERO, NOT_STORED, NO_ANSWER }

    /** What to show at [now]: null = nothing (any more). A sensor that falls silent while running did not answer. */
    fun shown(now: Long): BrakeCalibration? = when {
        state == State.RUNNING && now - at < SILENT_MS -> this
        state == State.RUNNING -> copy(state = State.NO_ANSWER, at = at + SILENT_MS).shown(now)
        now - at < RESULT_MS -> this
        else -> null
    }

    companion object {
        private const val SILENT_MS = 3_000L
        private const val RESULT_MS = 10_000L

        /** 01, state, time left in 0.1 s, level; null when it is no such message or nothing runs. */
        fun parse(message: ByteArray, now: Long): BrakeCalibration? {
            if (message.size < 4 || message[0].toInt() != 0x01) return null
            val state = when (message[1].toInt()) {
                1 -> State.RUNNING
                2 -> State.DONE
                3 -> State.DONE_HIGH
                4 -> State.TOO_WEAK
                5 -> State.NO_ZERO
                6 -> State.NOT_STORED
                else -> return null
            }
            return BrakeCalibration(state, (message[2].toInt() and 0xFF) * 100, message[3].toInt() and 0xFF, now)
        }
    }
}

/**
 * Watches the connection while the brake is held: the sensor sends nothing then, and Android notices
 * a lost link only after seconds. So the state is read again every [askMs]; without any answer for
 * [lostMs] the sensor counts as gone and the brake is released. Times in ms of one clock.
 */
class BrakeWatch(private val askMs: Long = 1_000, private val lostMs: Long = 1_500) {
    private var heardAt = 0L
    private var askedAt = -1L

    enum class Step { WAIT, ASK, LOST }

    /** A notification came in; an open question stays open (only its answer frees the next read). */
    fun heard(now: Long) {
        heardAt = now
    }

    /** The read was answered (also with an error: the sensor is there). */
    fun answered(now: Long) {
        heardAt = now
        askedAt = -1L
    }

    /** A read is on its way; Android takes one request at a time. */
    val asking: Boolean get() = askedAt >= 0

    fun asked(now: Long) {
        askedAt = now
    }

    fun step(now: Long, braking: Boolean): Step = when {
        !braking -> Step.WAIT
        askedAt >= 0 && now - maxOf(askedAt, heardAt) >= lostMs -> Step.LOST
        askedAt < 0 && now - heardAt >= askMs -> Step.ASK
        else -> Step.WAIT
    }

    /** How long to wait for the next event before [step] is asked again (idle: the link is looked at every 5 s). */
    fun waitMs(now: Long, braking: Boolean): Long = when {
        !braking -> IDLE_MS
        askedAt >= 0 -> maxOf(askedAt, heardAt) + lostMs - now
        else -> heardAt + askMs - now
    }.coerceIn(1, IDLE_MS)

    private companion object {
        const val IDLE_MS = 5_000L
    }
}
