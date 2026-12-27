// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.ridecontrol.obc

import io.homewind.ridecontrol.core.NavDir
import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.ShiftDir
import io.homewind.ridecontrol.core.SteerDir

/**
 * OpenBikeControl (OBC) messages over TCP, from the spec (`PROTOCOL.md`, `MDNS.md`) and the
 * MyWhoosh 5.7.0 captures of 2026-12-07/08.
 *
 * Ported unchanged from the Karoo app (karoo3/.../shift/ObcFrames.kt, 2026-12-19); navigation,
 * select and back IDs added from the spec's button table (PROTOCOL.md: 0x10 up, 0x11 down,
 * 0x12 left, 0x13 right, 0x14 select/confirm, 0x15 back/cancel).
 *
 * Device → app (what the Karoo sends):
 * - `01 <button> <state>` button state; shift up `01 01 01` / `01 01 00`, down `01 02 01` / `01 02 00`,
 * - `02 FF 01` status: no battery, connected and ready.
 *
 * App → device (what the Karoo reads; a stream, messages may be split or combined):
 * - `04` app info: version, length + app id, length + app version, count + button ids,
 * - `03` haptic, 4 bytes (skipped),
 * - `00` one byte every 4 s from MyWhoosh (keep-alive, not in the spec; counted only).
 */
object ObcFrames {
    const val TYPE_KEEP_ALIVE = 0x00
    const val TYPE_BUTTON = 0x01
    const val TYPE_STATUS = 0x02
    const val TYPE_HAPTIC = 0x03
    const val TYPE_APP_INFO = 0x04

    const val BUTTON_SHIFT_UP = 0x01
    const val BUTTON_SHIFT_DOWN = 0x02

    /** Spec: 0x18 steer left, 0x19 steer right (MyWhoosh 5.7.0 lists both). */
    const val BUTTON_STEER_LEFT = 0x18
    const val BUTTON_STEER_RIGHT = 0x19

    /** Spec button table (PROTOCOL.md, navigation range 0x10-0x1F). Not yet tried with an app. */
    const val BUTTON_NAV_UP = 0x10
    const val BUTTON_NAV_DOWN = 0x11
    const val BUTTON_NAV_LEFT = 0x12
    const val BUTTON_NAV_RIGHT = 0x13
    const val BUTTON_SELECT = 0x14
    const val BUTTON_BACK = 0x15

    /** Spec: brake with strength: 0x00 released, 0x02..0x65 = 1..100 % (value - 1). MyWhoosh 5.7.0 does not list it. */
    const val BUTTON_BRAKE = 0x1A

    private const val PRESSED = 0x01
    private const val RELEASED = 0x00
    private const val NO_BATTERY = 0xFF
    private const val READY = 0x01

    /** Haptic command: type + pattern, duration, intensity. */
    const val HAPTIC_LENGTH = 4

    /** Shown when the app sent no (usable) app id. */
    const val GENERIC_APP = RideState.GENERIC_APP

    /** Longest app name shown in the field. */
    const val MAX_NAME = 32

    fun press(dir: ShiftDir): ByteArray = button(buttonId(dir), PRESSED)

    fun release(dir: ShiftDir): ByteArray = button(buttonId(dir), RELEASED)

    /** Any button id pressed or released (navigation keys on the OBC fields). */
    fun button(id: Int, pressed: Boolean): ByteArray = button(id, if (pressed) PRESSED else RELEASED)

    /** Steer key held ([pressed]) or let go; [dir] must not be NONE. */
    fun steer(dir: SteerDir, pressed: Boolean): ByteArray = button(
        when (dir) {
            SteerDir.LEFT -> BUTTON_STEER_LEFT
            SteerDir.RIGHT -> BUTTON_STEER_RIGHT
            SteerDir.NONE -> throw IllegalArgumentException("no steer key for NONE")
        },
        if (pressed) PRESSED else RELEASED,
    )

    /** Brake strength 0..100 %; 0 = released. */
    fun brake(percent: Int): ByteArray = button(BUTTON_BRAKE, percent.coerceIn(0, 100).let { if (it == 0) RELEASED else it + 1 })

    fun status(): ByteArray = byteArrayOf(TYPE_STATUS.toByte(), NO_BATTERY.toByte(), READY.toByte())

    fun buttonId(dir: ShiftDir): Int = when (dir) {
        ShiftDir.UP -> BUTTON_SHIFT_UP
        ShiftDir.DOWN -> BUTTON_SHIFT_DOWN
    }

    fun buttonId(dir: NavDir): Int = when (dir) {
        NavDir.UP -> BUTTON_NAV_UP
        NavDir.DOWN -> BUTTON_NAV_DOWN
        NavDir.LEFT -> BUTTON_NAV_LEFT
        NavDir.RIGHT -> BUTTON_NAV_RIGHT
    }

    private fun button(id: Int, state: Int) = byteArrayOf(TYPE_BUTTON.toByte(), id.toByte(), state.toByte())

    /**
     * Name for the field: the app id with printable ASCII only, at most [MAX_NAME] characters;
     * known ids get their brand spelling. Null or nothing left → [GENERIC_APP].
     */
    fun displayName(appId: String?): String {
        val clean = appId.orEmpty().filter { it.code in 0x20..0x7E }.trim().take(MAX_NAME)
        if (clean.isEmpty()) return GENERIC_APP
        return KNOWN_APPS[clean.lowercase()] ?: clean
    }

    private val KNOWN_APPS = mapOf("mywhoosh" to "MyWhoosh")

    /** Hex for the log: "01 01 01". */
    fun hex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String =
        (offset until offset + length).joinToString(" ") { "%02X".format(bytes[it].toInt() and 0xFF) }
}

/** A message the app sent, as far as the Karoo cares. */
sealed class ObcMessage {
    data class AppInfo(val version: Int, val appId: String, val appVersion: String, val buttons: List<Int>) : ObcMessage()

    /** `0x00` from MyWhoosh every 4 s. */
    data object KeepAlive : ObcMessage()

    data class Haptic(val pattern: Int, val duration: Int, val intensity: Int) : ObcMessage()

    /** Type byte the Karoo does not know; the rest of the chunk and any partial message were dropped. */
    data class Unknown(val type: Int, val dropped: Int) : ObcMessage()

    /** More than the buffer cap waits for the end of one message: close the connection. */
    data class Overflow(val buffered: Int) : ObcMessage()
}

/**
 * Streaming parser for app → device bytes. Feed every chunk read from the socket; messages
 * split over chunks are kept until complete, several messages in one chunk all come out.
 *
 * All lengths are read from the bytes: the spec says 0–32 for the app id and version, but
 * a length byte can declare up to 255, so one app info can be 3 + 255 + 1 + 255 + 1 + 255 = 770 bytes.
 *
 * Unknown type: the rest of the chunk and any buffered partial message are dropped, the
 * connection stays. More than [maxBuffer] bytes waiting for one message: [ObcMessage.Overflow],
 * after which the parser drops everything (the caller closes the connection).
 */
class ObcParser(private val maxBuffer: Int = DEFAULT_MAX_BUFFER) {
    private var buf = ByteArray(maxBuffer)
    private var len = 0
    private var failed = false

    /** Bytes waiting for the rest of a message. */
    val buffered: Int get() = len

    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<ObcMessage> {
        if (failed || length <= 0) return emptyList()
        val out = mutableListOf<ObcMessage>()
        var pos = offset
        val end = offset + length
        while (pos < end) {
            // Copy as much as fits, parse, repeat: a chunk larger than the buffer still parses.
            val n = minOf(end - pos, buf.size - len)
            if (n == 0) {
                failed = true
                out += ObcMessage.Overflow(len)
                len = 0
                return out
            }
            System.arraycopy(chunk, pos, buf, len, n)
            len += n
            pos += n
            val unknown = parseBuffered(out)
            if (unknown != null) {
                // Drop the rest of this chunk too.
                out += ObcMessage.Unknown(unknown.first, unknown.second + (end - pos))
                return out
            }
        }
        if (len >= maxBuffer) {
            failed = true
            out += ObcMessage.Overflow(len)
            len = 0
        }
        return out
    }

    /** Parses complete messages from the front of the buffer; returns (type, dropped bytes) on an unknown type. */
    private fun parseBuffered(out: MutableList<ObcMessage>): Pair<Int, Int>? {
        var start = 0
        while (start < len) {
            val type = u8(start)
            val size = when (type) {
                ObcFrames.TYPE_KEEP_ALIVE -> 1
                ObcFrames.TYPE_HAPTIC -> ObcFrames.HAPTIC_LENGTH
                ObcFrames.TYPE_APP_INFO -> appInfoLength(start)
                else -> {
                    val dropped = len - start
                    len = 0
                    return type to dropped
                }
            } ?: break // incomplete: wait for more bytes
            if (start + size > len) break
            out += decode(type, start, size)
            start += size
        }
        // Keep the partial message at the front.
        if (start > 0) {
            System.arraycopy(buf, start, buf, 0, len - start)
            len -= start
        }
        return null
    }

    /** Total length of the app info at [start], or null while its length bytes are not all here. */
    private fun appInfoLength(start: Int): Int? {
        var p = start + 2 // type, version
        if (p >= len) return null
        p += 1 + u8(p) // app id
        if (p >= len) return null
        p += 1 + u8(p) // app version
        if (p >= len) return null
        p += 1 + u8(p) // buttons
        return p - start
    }

    private fun decode(type: Int, start: Int, size: Int): ObcMessage = when (type) {
        ObcFrames.TYPE_KEEP_ALIVE -> ObcMessage.KeepAlive
        ObcFrames.TYPE_HAPTIC -> ObcMessage.Haptic(u8(start + 1), u8(start + 2), u8(start + 3))
        else -> {
            var p = start + 1
            val version = u8(p++)
            val idLen = u8(p++)
            val id = String(buf, p, idLen, Charsets.UTF_8); p += idLen
            val verLen = u8(p++)
            val ver = String(buf, p, verLen, Charsets.UTF_8); p += verLen
            val count = u8(p++)
            val buttons = (0 until count).map { u8(p + it) }
            check(p + count == start + size)
            ObcMessage.AppInfo(version, id, ver, buttons)
        }
    }

    private fun u8(i: Int) = buf[i].toInt() and 0xFF

    companion object {
        /** About 1 KB; the largest legal message (app info) is 770 bytes. */
        const val DEFAULT_MAX_BUFFER = 1024
    }
}
