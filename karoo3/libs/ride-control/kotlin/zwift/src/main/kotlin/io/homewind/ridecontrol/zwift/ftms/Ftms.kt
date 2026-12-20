// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// Port of src/ftms_codec.* (written from the Bluetooth SIG Fitness Machine
// Service specification): the values of the door-opener trainer.
package io.homewind.ridecontrol.zwift.ftms

const val SVC_FITNESS_MACHINE = 0x1826
const val CHR_FEATURE = 0x2ACC          // read
const val CHR_INDOOR_BIKE_DATA = 0x2AD2 // notify
const val CHR_RESISTANCE_RANGE = 0x2AD6 // read
const val CHR_POWER_RANGE = 0x2AD8      // read
const val CHR_CONTROL_POINT = 0x2AD9    // write, indicate (notify over WFTNP)
const val CHR_STATUS = 0x2ADA           // notify

const val OP_REQUEST_CONTROL = 0x00
const val OP_RESET = 0x01
const val OP_SET_RESISTANCE = 0x04
const val OP_SET_POWER = 0x05
const val OP_START = 0x07
const val OP_STOP = 0x08
const val OP_SET_SIMULATION = 0x11
const val OP_RESPONSE = 0x80

const val RES_SUCCESS = 0x01
const val RES_NOT_SUPPORTED = 0x02
const val RES_INVALID_PARAM = 0x03
const val RES_NOT_PERMITTED = 0x05

private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
private fun le32(v: Int) = le16(v and 0xFFFF) + le16(v ushr 16)
private fun get16s(d: ByteArray, off: Int): Int =
    ((d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8)).toShort().toInt()

/** Fitness Machine Feature: 82 40 00 00 0C 20 00 00. */
fun buildFeature(): ByteArray =
    le32((1 shl 1) or (1 shl 7) or (1 shl 14)) + le32((1 shl 2) or (1 shl 3) or (1 shl 13))

/** 0 / 25.5 / 0.1 (uint16 LE each). */
fun buildResistanceRange(): ByteArray = le16(0) + le16(255) + le16(1)

/** 0 / 2000 / 1 W. */
fun buildPowerRange(): ByteArray = le16(0) + le16(2000) + le16(1)

/** Indoor Bike Data: flags 44 00, speed (0.01 km/h), cadence (0.5 rpm), power (W, int16). 8 bytes. */
fun buildIndoorBikeData(speedCentiKmh: Int, cadenceHalfRpm: Int, powerW: Int): ByteArray =
    le16((1 shl 2) or (1 shl 6)) + le16(speedCentiKmh and 0xFFFF) + le16(cadenceHalfRpm and 0xFFFF) + le16(powerW and 0xFFFF)

/** Speed on the flat for 75 kg + 8 kg, in 0.01 km/h (same integer bisection as the C++). */
fun speedForPower(powerW: Int): Int {
    if (powerW <= 0) return 0
    var lo = 0L
    var hi = 30000L
    val target = powerW.toLong() * 100000000000L
    while (hi - lo > 1) {
        val mid = (lo + hi) / 2
        val p = 19L * mid * mid * mid + 330L * mid * 1000000L
        if (p <= target) lo = mid else hi = mid
    }
    return ((lo * 36L) / 100L).toInt() and 0xFFFF
}

/** What a control point write asks for and how it is answered. */
class ControlResult(
    /** 80 <op> <result>; empty for an empty write (nothing to answer) */
    val response: ByteArray = ByteArray(0),
    /** Fitness Machine Status notification to send after the response; empty = none */
    val status: ByteArray = ByteArray(0),
    val hasTargetPower: Boolean = false,
    val targetPowerW: Int = 0,
    val clearTarget: Boolean = false,
    val hasGrade: Boolean = false,
    val gradeCentiPct: Int = 0,
    val controlGranted: Boolean = false,
    val controlReleased: Boolean = false,
)

/** hasControl: Request Control was granted on this connection before. */
fun handleControlPoint(data: ByteArray, hasControl: Boolean): ControlResult {
    if (data.isEmpty()) return ControlResult()
    val len = data.size
    val op = data[0].toInt() and 0xFF
    var result = RES_SUCCESS
    var status = ByteArray(0)
    var granted = false
    var released = false
    var clear = false
    var hasPower = false
    var power = 0
    var hasGrade = false
    var grade = 0
    when (op) {
        OP_REQUEST_CONTROL -> if (len != 1) result = RES_INVALID_PARAM else granted = true
        OP_RESET -> when {
            len != 1 -> result = RES_INVALID_PARAM
            !hasControl -> result = RES_NOT_PERMITTED
            else -> { released = true; clear = true; status = byteArrayOf(0x01) }
        }
        OP_START -> when {
            len != 1 -> result = RES_INVALID_PARAM
            !hasControl -> result = RES_NOT_PERMITTED
            else -> status = byteArrayOf(0x04)
        }
        OP_STOP -> when {
            len != 2 || (data[1].toInt() != 0x01 && data[1].toInt() != 0x02) -> result = RES_INVALID_PARAM
            !hasControl -> result = RES_NOT_PERMITTED
            else -> status = byteArrayOf(0x02, data[1])
        }
        OP_SET_RESISTANCE -> when {
            len != 2 && len != 3 -> result = RES_INVALID_PARAM
            !hasControl -> result = RES_NOT_PERMITTED
            else -> { clear = true; status = byteArrayOf(0x07, data[1]) }
        }
        OP_SET_POWER -> {
            if (len != 3) {
                result = RES_INVALID_PARAM
            } else {
                val w = get16s(data, 1)
                when {
                    w < 0 || w > 2000 -> result = RES_INVALID_PARAM
                    !hasControl -> result = RES_NOT_PERMITTED
                    else -> { hasPower = true; power = w; status = byteArrayOf(0x08, data[1], data[2]) }
                }
            }
        }
        OP_SET_SIMULATION -> when {
            len != 7 -> result = RES_INVALID_PARAM
            !hasControl -> result = RES_NOT_PERMITTED
            else -> {
                clear = true; hasGrade = true; grade = get16s(data, 3)
                status = byteArrayOf(0x12) + data.copyOfRange(1, 7)
            }
        }
        else -> result = RES_NOT_SUPPORTED
    }
    return ControlResult(
        response = byteArrayOf(OP_RESPONSE.toByte(), op.toByte(), result.toByte()),
        status = status,
        hasTargetPower = hasPower, targetPowerW = power, clearTarget = clear,
        hasGrade = hasGrade, gradeCentiPct = grade,
        controlGranted = granted, controlReleased = released,
    )
}
