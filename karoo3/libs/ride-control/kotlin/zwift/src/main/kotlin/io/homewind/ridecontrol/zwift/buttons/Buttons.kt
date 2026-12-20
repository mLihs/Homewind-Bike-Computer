// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// Port of src/zcb_buttons.*: the measured button map, key frames and the
// button state machine for taps and holds.
// Not ported (test-sketch aids, not used by the controller): the shift and
// button test scripts, RideSchedule, the serial console keys.
package io.homewind.ridecontrol.zwift.buttons

import io.homewind.ridecontrol.zwift.protocol.encodeVarint32
import io.homewind.ridecontrol.zwift.protocol.zigzag32

/**
 * Button map bits, measured on the device on 2026-12-17 (16 bits without a gap).
 * In the frame a bit that is 0 means "pressed"; masks in this API use 1 = pressed.
 */
object Btn {
    const val LEFT = 0x0001
    const val UP = 0x0002
    const val RIGHT = 0x0004
    const val DOWN = 0x0008
    const val A = 0x0010
    const val B = 0x0020
    const val Y = 0x0040
    const val Z = 0x0080
    const val SHIFT_UP_L = 0x0100   // left shifter 1 (Zwift: shifts down)
    const val SHIFT_DN_L = 0x0200   // left shifter 2 (Zwift: shifts down)
    const val POWER_UP_L = 0x0400
    const val ON_OFF_L = 0x0800
    const val SHIFT_UP_R = 0x1000   // right shifter 1 (Zwift: shifts up)
    const val SHIFT_DN_R = 0x2000   // right shifter 2 (Zwift: shifts up)
    const val POWER_UP_R = 0x4000
    const val ON_OFF_R = 0x8000
}

const val MSG_KEYS = 0x23        // first byte of a key notification
const val KEY_FRAME_MAX = 40     // 1 + 1 + 5 + 2 + 4 x 7 = 37 bytes at most
const val ANALOG_COUNT = 4       // analog locations 0..3 (0 = left lever, 1 = right lever)
const val ANALOG_MAX = 100       // documented value range: -100 .. 100

/**
 * Key notification: 23 08 <varint of ~pressedMask> and, with analog, 12 <n> followed by
 * one entry "0A <n> 08 <location> 10 <zigzag value>" per location 0..3 (BLE format).
 * analog == null means all 0.
 */
fun buildKeyFrame(pressedMask: Int, withAnalog: Boolean = false, analog: IntArray? = null): ByteArray {
    val head = byteArrayOf(MSG_KEYS.toByte(), 0x08) + encodeVarint32(pressedMask.inv())
    if (!withAnalog) return head
    val group = java.io.ByteArrayOutputStream()
    for (location in 0 until ANALOG_COUNT) {
        val v = (analog?.get(location) ?: 0).coerceIn(-ANALOG_MAX, ANALOG_MAX)
        val value = encodeVarint32(zigzag32(v))
        group.write(0x0A)
        group.write(3 + value.size)
        group.write(0x08)
        group.write(location)
        group.write(0x10)
        group.write(value)
    }
    val g = group.toByteArray()
    return head + byteArrayOf(0x12, g.size.toByte()) + g
}

/** The commands of the controller. */
enum class Cmd(val label: String, private val bitMain: Int, private val bitAlt: Int) {
    // Measured (2026-12-17): on the Ride the side is the direction. Both right-side
    // shift buttons shift up, both left-side ones shift down.
    ShiftUp("shift up", Btn.SHIFT_DN_R, Btn.SHIFT_UP_R),
    ShiftDown("shift down", Btn.SHIFT_DN_L, Btn.SHIFT_UP_L),
    Left("LEFT", Btn.LEFT, Btn.LEFT),
    Right("RIGHT", Btn.RIGHT, Btn.RIGHT),
    Up("UP", Btn.UP, Btn.UP),
    Down("DOWN", Btn.DOWN, Btn.DOWN),
    A("A", Btn.A, Btn.A),
    B("B", Btn.B, Btn.B),
    Y("Y", Btn.Y, Btn.Y),
    Z("Z", Btn.Z, Btn.Z),
    PowerUp("power-up", Btn.POWER_UP_R, Btn.POWER_UP_L),
    OnOff("on/off", Btn.ON_OFF_R, Btn.ON_OFF_L);

    /** alt = false: shift up 0x2000, shift down 0x200, power-up 0x4000, on/off 0x8000; alt = true: the second button. */
    fun bit(alt: Boolean): Int = if (alt) bitAlt else bitMain
}

data class ButtonConfig(val pressMs: Long, val gapMs: Long)

enum class TapResult { Pending, Started, Dropped }

/**
 * Turns commands into a sequence of button-map states. The caller polls it with
 * the current time and sends one key frame per reported change.
 *  - tap(): press, pressMs, release; taps are queued and never overlap; gapMs between taps.
 *  - toggleHold(): press and keep, or release, independent of taps.
 * Not thread-safe: call from one thread.
 */
class ButtonEngine(private val cfg: ButtonConfig) {
    companion object { const val QUEUE_LEN = 16 }

    /** Selects the second button for shift, power-up and on/off (see [Cmd.bit]). */
    var leftSide = false

    private val queue = arrayOfNulls<Cmd>(QUEUE_LEN)   // null = raw entry
    private val queueRaw = IntArray(QUEUE_LEN)
    private var queueHead = 0
    private var queueCount = 0
    private var trackAhead = 0
    private var trackResult = TapResult.Pending
    var rawTapCount = 0L; private set

    private var tapActive = false
    private var tapBit = 0
    private var tapPressMs = 0L
    private var everReleased = false
    private var lastReleaseMs = 0L

    private var holdMask = 0
    private var reportedMask = 0
    private val counts = LongArray(Cmd.entries.size)

    /** Queues one tap. False if the queue is full or the button is held. */
    fun tap(c: Cmd): Boolean {
        if (queueCount >= QUEUE_LEN || held(c)) return false
        val slot = (queueHead + queueCount) % QUEUE_LEN
        queue[slot] = c
        queueRaw[slot] = 0
        queueCount++
        return true
    }

    /** Like tap(); the result can be read once with [takeTracked]. One tracked tap at a time. */
    fun tapTracked(c: Cmd): Boolean {
        if (!tap(c)) return false
        trackAhead = queueCount
        trackResult = TapResult.Pending
        return true
    }

    fun takeTracked(): TapResult {
        val r = trackResult
        trackResult = TapResult.Pending
        return r
    }

    /** Queues one tap of a raw button-map mask (any bits). */
    fun tapRaw(mask: Int): Boolean {
        if (mask == 0 || queueCount >= QUEUE_LEN || (holdMask and mask) != 0) return false
        val slot = (queueHead + queueCount) % QUEUE_LEN
        queue[slot] = null
        queueRaw[slot] = mask
        queueCount++
        return true
    }

    private fun dropQueue() {
        queueCount = 0
        queueHead = 0
        if (trackAhead > 0) {
            trackAhead = 0
            trackResult = TapResult.Dropped
        }
    }

    /** Toggles a held button; returns the new state (true = held). */
    fun toggleHold(c: Cmd): Boolean {
        val bit = c.bit(leftSide)
        val both = c.bit(true) or c.bit(false)
        if (holdMask and both != 0) {
            // Released before the press was ever reported: it never happened.
            if (reportedMask and both == 0 && counts[c.ordinal] > 0) counts[c.ordinal]--
            holdMask = holdMask and both.inv()
            return false
        }
        holdMask = holdMask or bit
        if (reportedMask and both == 0) counts[c.ordinal]++
        return true
    }

    fun held(c: Cmd): Boolean = holdMask and (c.bit(true) or c.bit(false)) != 0

    /** Stops everything and releases all buttons (taps and holds). */
    fun abort() {
        dropQueue()
        tapActive = false
        tapBit = 0
        holdMask = 0
    }

    val pressedMask: Int get() = holdMask or (if (tapActive) tapBit else 0)
    val idle: Boolean get() = !tapActive && queueCount == 0

    /** Idle and the current mask was reported by poll(). */
    val settled: Boolean get() = idle && pressedMask == reportedMask

    /** The new mask if the button map differs from the one reported last, else null. At most one change per call. */
    fun poll(nowMs: Long): Int? {
        if (tapActive) {
            if (nowMs - tapPressMs >= cfg.pressMs) {
                tapActive = false
                everReleased = true
                lastReleaseMs = nowMs
            }
        } else if (pressedMask != reportedMask) {
            // A hold change has not been reported yet: report it first.
        } else if (!everReleased || nowMs - lastReleaseMs >= cfg.gapMs) {
            if (queueCount > 0) {
                var tracked = false
                if (trackAhead > 0 && --trackAhead == 0) tracked = true
                val c = queue[queueHead]
                val raw = queueRaw[queueHead]
                queueHead = (queueHead + 1) % QUEUE_LEN
                queueCount--
                val bit = c?.bit(leftSide) ?: raw
                // Held after the tap was queued: the tap could not be seen, dropped.
                val have = holdMask and bit == 0
                if (tracked) trackResult = if (have) TapResult.Started else TapResult.Dropped
                if (have) {
                    tapActive = true
                    tapPressMs = nowMs
                    tapBit = bit
                    if (c != null) counts[c.ordinal]++ else rawTapCount++
                }
            }
        }
        val now = pressedMask
        if (now == reportedMask) return null
        reportedMask = now
        return now
    }

    fun pressCount(c: Cmd): Long = counts[c.ordinal]

    fun resetCounts() {
        counts.fill(0)
        rawTapCount = 0
    }
}
