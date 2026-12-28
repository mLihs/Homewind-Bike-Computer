// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// Port of src/hrc_controller.* for the network path (NETWORK.md): session,
// buttons, analog paddles, idle key frame. No Android or network dependency.
//
// Threading: not thread-safe. The transport calls every method (link events,
// commands, loop) from one thread; see NetTransport for how commands from other
// threads get there.
package io.homewind.ridecontrol.zwift.controller

import io.homewind.ridecontrol.core.SteerDir
import io.homewind.ridecontrol.zwift.buttons.ANALOG_COUNT
import io.homewind.ridecontrol.zwift.buttons.ANALOG_MAX
import io.homewind.ridecontrol.zwift.buttons.ButtonConfig
import io.homewind.ridecontrol.zwift.buttons.ButtonEngine
import io.homewind.ridecontrol.zwift.buttons.Cmd
import io.homewind.ridecontrol.zwift.buttons.buildKeyFrame
import io.homewind.ridecontrol.zwift.protocol.Identity
import io.homewind.ridecontrol.zwift.protocol.InfoFields
import io.homewind.ridecontrol.zwift.protocol.Reply
import io.homewind.ridecontrol.zwift.protocol.Session
import io.homewind.ridecontrol.zwift.protocol.SessionConfig
import io.homewind.ridecontrol.zwift.protocol.WriteKind
import io.homewind.ridecontrol.zwift.protocol.encodeVarint32
import io.homewind.ridecontrol.zwift.protocol.zigzag32

/**
 * @param name the name in the info answer, "Homewind". Zwift accepts at most 12 characters there
 *   (device tests 2026-12-20: 12 work, 13 and more: trainer listed, controller not); a longer
 *   one is cut. Zwift shows the mDNS instance instead (NetConfig.instance).
 * @param nameSuffix append " A3F2" (addr[4], addr[5], upper-case hex) to the name in the info
 *   answer; the base is cut (at a character boundary) so that 12 bytes hold. The instance has
 *   its own switch (NetConfig.instanceSuffix).
 * @param deviceId 8 = Ride (measured)
 * @param addr deriveAddress(...) on the ESP32; on Android a stable random 6-byte value per device
 * @param pressMs tap length
 * @param gapMs pause between taps
 */
data class Config(
    val name: String = DEFAULT_NAME,
    val nameSuffix: Boolean = false,
    val deviceId: Int = 8,
    val addr: ByteArray = ByteArray(6),
    val pressMs: Long = 100,
    val gapMs: Long = 50,
) {
    /** The name Zwift gets in the info answer: [name], cut to [NET_INFO_NAME_MAX] bytes, with the suffix if [nameSuffix]. */
    val displayName: String get() = if (nameSuffix) suffixedName(name, addr, NET_INFO_NAME_MAX) else cutUtf8(name, NET_INFO_NAME_MAX)

    companion object {
        const val DEFAULT_NAME = "Homewind"   // the info answer's name; Zwift shows the mDNS instance
        /** What Zwift accepts in the info answer over the network (device tests 2026-12-20), in UTF-8 bytes. */
        const val NET_INFO_NAME_MAX = 12
    }
}

/**
 * "<base> XXXX" with XXXX = addr[4] addr[5] in upper-case hex, at most [maxBytes] UTF-8 bytes: the
 * base is cut at a character boundary, never the suffix (as hrc::suffixedName in C++).
 */
fun suffixedName(base: String, addr: ByteArray, maxBytes: Int): String {
    val suffix = " %02X%02X".format(addr[4].toInt() and 0xFF, addr[5].toInt() and 0xFF)
    return cutUtf8(base, maxOf(0, maxBytes - suffix.length)) + suffix
}

/** [s] cut to at most [maxBytes] UTF-8 bytes, at a character boundary. */
fun cutUtf8(s: String, maxBytes: Int): String {
    var cut = s
    while (cut.toByteArray(Charsets.UTF_8).size > maxBytes) cut = cut.substring(0, cut.offsetByCodePoints(cut.length, -1))
    return cut
}

const val PADDLE_LEFT = 0
const val PADDLE_RIGHT = 1
const val ANALOG_FULL = 100

private const val RETRY_MS = 20L       // a refused frame is repeated this often
private const val HELD = Long.MAX_VALUE // duration of a held movement: never ends by itself
private const val NET_IDLE_MS = 5000L  // NETWORK.md section 5, step 9

/** Network analog entries after the button map: 1A <n> 08 <location> 10 <zigzag>, one per location in mask. */
fun buildKeyFrameField3(pressedMask: Int, values: IntArray?, locationMask: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    out.write(buildKeyFrame(pressedMask, false))
    for (loc in 0 until ANALOG_COUNT) {
        if (locationMask and (1 shl loc) == 0) continue
        val v = (values?.get(loc) ?: 0).coerceIn(-ANALOG_MAX, ANALOG_MAX)
        val enc = encodeVarint32(zigzag32(v))
        out.write(0x1A)
        out.write(3 + enc.size)
        out.write(0x08)
        out.write(loc)
        out.write(0x10)
        out.write(enc)
    }
    return out.toByteArray()
}

/** The session configuration NETWORK.md section 5 lists for this path. */
fun networkSessionConfig(c: Config) = SessionConfig(
    identity = Identity(c.displayName, c.deviceId, c.addr),
    info = InfoFields(
        field2 = byteArrayOf(0x00, 0x00, 0x01, 0x01),
        hardware = "B.0",
        field9 = 1,
        field10 = c.deviceId,
        longForm = true,
        field1 = 0x203,
        field8 = byteArrayOf(0x08, 0x02, 0x10, 0x01),
    ),
    paramResponseMode = 2,
    rideOnSuffixMode = 1,
    idleMessageId = 0x19,
    idleIntervalMs = 0,   // the controller sends its own idle frame
    batteryFormat = 3,
    batteryLevel = 100,
)

private const val BRAKE_PADDLES = (1 shl PADDLE_LEFT) or (1 shl PADDLE_RIGHT)

class Controller(val config: Config = Config()) {
    /** The transport's send function; false = not sent (the controller retries). */
    fun interface Output {
        fun notifyMeasurement(data: ByteArray): Boolean
    }

    val session = Session(networkSessionConfig(config))
    val buttons = ButtonEngine(ButtonConfig(config.pressMs, config.gapMs))

    private val analog = IntArray(ANALOG_COUNT)
    private val analogEnd = LongArray(ANALOG_COUNT)
    private var analogActive = 0        // bit i: a movement on location i is running
    private var analogStartPending = 0  // bit i: started, end time not yet absolute
    private var analogChanged = false   // a frame with the new analog state is due
    private var releaseEnded = 0        // locations ended by releaseAll(), sent with 0 once
    private var analogStop = 0          // bit i: a held movement ends with the next loop()
    private var steerHeld = -1          // location held by steer(), -1 = none
    private var brakeHeld = 0           // holdBrake(1..100): the strength in percent, see BrakePulse
    private val brakePulse = BrakePulse()
    private var brakePending = false    // holdBrake(1..100) waits until both paddles are free
    private var brakeEnding = false     // holdBrake(0): the paddles end with the next loop()

    private var pending: ByteArray? = null
    private var pendingRetryMs = 0L
    private var idleLastMs = 0L
    private var idleArmed = false
    var framesSent = 0L; private set
    var framesFailed = 0L; private set

    /** Handshake done, 0002 enabled, no encrypted stop. */
    val ready: Boolean
        get() = session.connected && session.handshakeDone && session.measurementSubscribed && !session.encryptedStop

    // --- link events -------------------------------------------------------------

    fun onConnect() {
        resetSilent()
        idleArmed = false
        session.onConnect()
    }

    fun onDisconnect() {
        session.onDisconnect()
        resetSilent()
        idleArmed = false
    }

    fun onMeasurementSubscription(on: Boolean) {
        session.onMeasurementSubscription(on)
        if (!on) resetSilent()
        // Re-enabled on the same connection: send the current (released) state once.
        else if (session.handshakeDone) analogChanged = true
    }

    fun onResponseSubscription(on: Boolean) = session.onResponseSubscription(on)

    /** One write on 0003. Send reply.data on 0004 if reply.indicate. */
    fun onWrite(data: ByteArray?, copiedLen: Int, totalLen: Int): Reply {
        val r = session.onWrite(data, copiedLen, totalLen)
        if (r.encryptedStop) resetSilent()
        return r
    }

    fun onWrite(data: ByteArray): Reply = onWrite(data, data.size, data.size)

    /** Call after the reply of this kind was handed to the link. Completes the handshake after RideOn. */
    fun responseSent(kind: WriteKind) {
        if (kind == WriteKind.RideOn || kind == WriteKind.RideOnShortSuffix) session.onRideOnAnswered()
    }

    // --- commands (dropped by loop() while not ready) -------------------------------

    /** One press, pressMs, release. */
    fun tap(c: Cmd): Boolean = buttons.tap(c)

    /** Press and keep / release. */
    fun hold(c: Cmd, on: Boolean): Boolean {
        if (buttons.held(c) == on) return true
        buttons.toggleHold(c)
        return buttons.held(c) == on
    }

    /** Paddle movement: value -100..100 for durationMs, then back to 0. One movement per location. */
    fun analog(location: Int, value: Int, durationMs: Long): Boolean {
        if (location !in 0 until ANALOG_COUNT || value == 0 || durationMs <= 0) return false
        if (analogActive and (1 shl location) != 0) return false
        analog[location] = value.coerceIn(-ANALOG_MAX, ANALOG_MAX)
        analogEnd[location] = durationMs   // made absolute by the next loop()
        analogActive = analogActive or (1 shl location)
        analogStartPending = analogStartPending or (1 shl location)
        return true
    }

    /**
     * Held paddle: value -100..100 until [endAnalog]. Same frames as a timed movement
     * (the value once, the 0 entry once at the end; idle and key frames carry the entry).
     */
    fun holdAnalog(location: Int, value: Int): Boolean = analog(location, value, HELD)

    /** Ends a held (or timed) movement on location with the next loop(); not yet sent: dropped silently. */
    fun endAnalog(location: Int) {
        if (location !in 0 until ANALOG_COUNT) return
        val bit = 1 shl location
        if (analogStartPending and bit != 0) {
            analogStartPending = analogStartPending and bit.inv()
            analogActive = analogActive and bit.inv()
            analog[location] = 0
        } else if (analogActive and bit != 0) {
            analogStop = analogStop or bit
        }
        if (steerHeld == location) steerHeld = -1
    }

    /**
     * Held steering: LEFT holds the left paddle at -100, RIGHT the right paddle at +100, until
     * steer(NONE) or the other direction (then both changes go out in one frame).
     * Precedence: the held steer takes its paddle over from a timed movement, a brake or a hold
     * that is just ending on the same paddle (no 0 entry in between); the other paddle is not
     * touched. While [braking] a direction is refused (false); the brake has priority.
     */
    fun steer(dir: SteerDir): Boolean = steer(dir, ANALOG_FULL)

    /**
     * Like [steer], with the paddle value [magnitude] (1..100, the sign follows the side). The
     * held paddle takes a new magnitude in place: one frame with the new value, no 0 entry.
     */
    fun steer(dir: SteerDir, magnitude: Int): Boolean {
        val loc = when (dir) {
            SteerDir.LEFT -> PADDLE_LEFT
            SteerDir.RIGHT -> PADDLE_RIGHT
            SteerDir.NONE -> -1
        }
        if (loc >= 0 && braking) return false
        val value = if (loc < 0) 0 else magnitude.coerceIn(1, ANALOG_FULL) * (if (dir == SteerDir.LEFT) -1 else 1)
        if (loc == steerHeld) {
            if (loc >= 0 && analog[loc] != value) {
                analog[loc] = value
                if (analogStartPending and (1 shl loc) == 0) analogChanged = true
            }
            return true
        }
        if (steerHeld >= 0) endAnalog(steerHeld)
        if (loc < 0) return true
        val bit = 1 shl loc
        if (analogActive and bit != 0) {
            // Take the running movement over: same paddle, now held at value.
            analogStop = analogStop and bit.inv()
            analogEnd[loc] = HELD
            if (analog[loc] != value) {
                analog[loc] = value
                if (analogStartPending and bit == 0) analogChanged = true
            }
        } else {
            holdAnalog(loc, value)
        }
        steerHeld = loc
        return true
    }

    /** No tap is queued or pressed, the last button change was reported and its frame went out. */
    val buttonsSettled: Boolean get() = buttons.settled && pending == null

    /** The paddle held by [steer]. */
    val heldSteer: SteerDir
        get() = when (steerHeld) {
            PADDLE_LEFT -> SteerDir.LEFT
            PADDLE_RIGHT -> SteerDir.RIGHT
            else -> SteerDir.NONE
        }

    fun steerLeft(ms: Long = 300) = analog(PADDLE_LEFT, -ANALOG_FULL, ms)
    fun steerRight(ms: Long = 300) = analog(PADDLE_RIGHT, ANALOG_FULL, ms)

    /** Both paddles inward (left +100, right -100). */
    fun brake(ms: Long = 300): Boolean {
        if (analogActive and ((1 shl PADDLE_LEFT) or (1 shl PADDLE_RIGHT)) != 0) return false
        analog(PADDLE_LEFT, ANALOG_FULL, ms)
        analog(PADDLE_RIGHT, -ANALOG_FULL, ms)
        return true
    }

    /** The brake is held, waits for its paddles, or its end is not sent yet: no steering now. */
    val braking: Boolean get() = brakeHeld > 0 || brakeEnding

    /** The strength of [holdBrake] in force, 0 = released. */
    val heldBrake: Int get() = brakeHeld

    /**
     * Held brake with the strength [percent] (1..100) until holdBrake(0): paddles inward (left +[percent],
     * right -[percent]), pulsed as [BrakePulse] says; a new strength counts from the next pass on. A paddle in
     * use (steering, a timed movement) ends first with its own 0 entry, the brake follows in the next
     * pass: the value never jumps from outward to inward. Ends a held steer; the caller steers again
     * once [braking] is false.
     */
    fun holdBrake(percent: Int): Boolean {
        val v = percent.coerceIn(0, ANALOG_FULL)
        if (v == brakeHeld) return true
        if (v > 0 && brakeHeld > 0) {
            brakeHeld = v
        } else if (v > 0) {
            brakeHeld = v
            brakePending = true
            endAnalog(PADDLE_LEFT)
            endAnalog(PADDLE_RIGHT)
        } else {
            brakeHeld = 0
            if (brakePending) {
                brakePending = false   // never went out
            } else {
                endAnalog(PADDLE_LEFT)
                endAnalog(PADDLE_RIGHT)
            }
            brakeEnding = analogActive and BRAKE_PADDLES != 0
        }
        return true
    }

    /** Releases every button and paddle; while ready Zwift gets the release frame (0 entry per moving paddle). */
    fun releaseAll() {
        if (!ready) {
            resetSilent()
            return
        }
        buttons.abort()
        for (loc in 0 until ANALOG_COUNT)
            if ((analogActive or analogStartPending) and (1 shl loc) != 0) analog[loc] = 0
        releaseEnded = releaseEnded or (analogActive and analogStartPending.inv())
        analogActive = 0
        analogStartPending = 0
        analogStop = 0
        steerHeld = -1
        clearBrake()
        analogChanged = true
    }

    /** Both paddles belong to the brake while it is held; one that pauses is sent with 0. True: a value changed. */
    private fun setBrakePaddles(): Boolean {
        val l = if (brakePulse.left) brakeHeld else 0
        val r = if (brakePulse.right) -brakeHeld else 0
        if (analog[PADDLE_LEFT] == l && analog[PADDLE_RIGHT] == r) return false
        analog[PADDLE_LEFT] = l
        analog[PADDLE_RIGHT] = r
        return true
    }

    private fun clearBrake() {
        brakeHeld = 0
        brakePending = false
        brakeEnding = false
    }

    private fun resetSilent() {
        buttons.abort()
        analog.fill(0)
        analogActive = 0
        analogStartPending = 0
        analogStop = 0
        steerHeld = -1
        clearBrake()
        analogChanged = false
        releaseEnded = 0
        pending = null
        while (buttons.poll(0) != null) { /* drop the release; nothing is pressed on the link side */ }
    }

    private fun buildFrame(mask: Int, field3Locations: Int): ByteArray =
        buildKeyFrameField3(mask, analog, analogActive or field3Locations)

    private fun sendPending(nowMs: Long, out: Output): Boolean {
        val p = pending ?: return true
        if (nowMs - pendingRetryMs < 0) return false
        if (out.notifyMeasurement(p)) {
            framesSent++
            pending = null
            return true
        }
        framesFailed++
        // A failed send may have closed the link; resetSilent() then already dropped the frame.
        pendingRetryMs = nowMs + RETRY_MS
        return false
    }

    /** Every pass (a few ms apart). Sends frames through out. */
    fun loop(nowMs: Long, out: Output) {
        if (!ready) {
            if (analogActive != 0 || analogStartPending != 0 || braking || !buttons.idle || buttons.pressedMask != 0 || pending != null)
                resetSilent()   // holds too: nothing given before readiness survives
            idleArmed = false
            return
        }

        // A frame the link refused goes first; the next change waits for it.
        if (!sendPending(nowMs, out)) return

        var ended = releaseEnded
        releaseEnded = 0

        if (brakePending && analogActive and BRAKE_PADDLES == 0) {
            brakePending = false
            holdAnalog(PADDLE_LEFT, brakeHeld)
            holdAnalog(PADDLE_RIGHT, -brakeHeld)
            brakePulse.start(brakeHeld, nowMs)
            setBrakePaddles()
        } else if (brakeHeld > 0 && !brakePending) {
            brakePulse.update(brakeHeld, nowMs)
            if (setBrakePaddles()) analogChanged = true
        }

        for (loc in 0 until ANALOG_COUNT) {
            val bit = 1 shl loc
            if (analogStartPending and bit != 0) {
                analogEnd[loc] = if (analogEnd[loc] == HELD) HELD else nowMs + analogEnd[loc]
                analogStartPending = analogStartPending and bit.inv()
                analogChanged = true
            } else if (analogActive and bit != 0 && (analogStop and bit != 0 || nowMs - analogEnd[loc] >= 0)) {
                analogStop = analogStop and bit.inv()
                analog[loc] = 0
                analogActive = analogActive and bit.inv()
                ended = ended or bit
                analogChanged = true
            }
        }

        if (brakeEnding && analogActive and BRAKE_PADDLES == 0) brakeEnding = false

        // Up to four changes per pass; a refused frame stops the pass and is repeated first next time.
        var i = 0
        while (i < 4 && pending == null) {
            i++
            val change = buttons.poll(nowMs)
            val mask = change ?: buttons.pressedMask
            if (change == null && !analogChanged) break
            pending = buildFrame(mask, ended)
            pendingRetryMs = nowMs
            analogChanged = false
            ended = 0
            sendPending(nowMs, out)
        }

        if (!idleArmed) {    // the interval starts with readiness; frames do not restart it
            idleArmed = true
            idleLastMs = nowMs
            return
        }
        if (nowMs - idleLastMs >= NET_IDLE_MS && pending == null) {
            idleLastMs = nowMs
            pending = buildFrame(buttons.pressedMask, 0)
            pendingRetryMs = nowMs
            sendPending(nowMs, out)
        }
    }
}
