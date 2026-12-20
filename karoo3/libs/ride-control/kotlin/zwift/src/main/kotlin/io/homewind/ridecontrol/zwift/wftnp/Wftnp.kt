// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// Port of src/wftnp_codec.* (written from the WFTNP description,
// github.com/elfrances/wahoo-fitness-tnp, README): GATT-like messages over one
// TCP connection. No network dependency.
package io.homewind.ridecontrol.zwift.wftnp

const val VERSION = 1
const val HEADER_LEN = 6
const val UUID_LEN = 16
const val MAX_DATA = 512   // larger requests are refused (connection closed)

object MsgType {
    const val DISCOVER_SERVICES = 1
    const val DISCOVER_CHARS = 2
    const val READ = 3
    const val WRITE = 4
    const val ENABLE_NOTIFY = 5
    const val NOTIFICATION = 6
}

object RespCode {
    const val OK = 0
    const val INVALID_TYPE = 1
    const val GENERIC_ERROR = 2
    const val SERVICE_NOT_FOUND = 3
    const val CHAR_NOT_FOUND = 4
    const val NOT_SUPPORTED = 5
    const val WRITE_FAILED = 6
}

object Prop {
    const val READ = 0x01
    const val WRITE = 0x02
    const val NOTIFY = 0x04
}

/** All fields unsigned: version, type, seq, resp 0..255, len 0..65535 (big endian on the wire). */
data class Header(val version: Int, val type: Int, val seq: Int, val resp: Int, val len: Int)

// Bluetooth base UUID 0000xxxx-0000-1000-8000-00805F9B34FB
private val BASE = byteArrayOf(
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00,
    0x80.toByte(), 0x00, 0x00, 0x80.toByte(), 0x5F, 0x9B.toByte(), 0x34, 0xFB.toByte(),
)

/** 128-bit UUIDs are sent in the order they are written. */
fun uuidFrom16(uuid16: Int): ByteArray {
    val out = BASE.copyOf()
    out[2] = (uuid16 ushr 8).toByte()
    out[3] = uuid16.toByte()
    return out
}

private fun hexVal(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

/** Parses "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"; null on a bad string. */
fun uuidFromString(s: String?): ByteArray? {
    if (s == null || s.length != 36) return null
    val out = ByteArray(UUID_LEN)
    var n = 0
    var i = 0
    while (i < s.length) {
        if (s[i] == '-') {
            if (i != 8 && i != 13 && i != 18 && i != 23) return null
            i++
            continue
        }
        val hi = hexVal(s[i])
        if (hi < 0 || i + 1 >= s.length) return null
        val lo = hexVal(s[i + 1])
        if (lo < 0 || n >= UUID_LEN) return null
        out[n++] = (hi shl 4 or lo).toByte()
        i += 2
    }
    return if (n == UUID_LEN) out else null
}

fun writeHeader(h: Header): ByteArray = byteArrayOf(
    h.version.toByte(), h.type.toByte(), h.seq.toByte(), h.resp.toByte(), (h.len ushr 8).toByte(), h.len.toByte(),
)

fun readHeader(b: ByteArray, off: Int = 0): Header = Header(
    b[off].toInt() and 0xFF, b[off + 1].toInt() and 0xFF, b[off + 2].toInt() and 0xFF, b[off + 3].toInt() and 0xFF,
    ((b[off + 4].toInt() and 0xFF) shl 8) or (b[off + 5].toInt() and 0xFF),
)

/** Collects bytes from the TCP stream and hands out complete messages. */
class Framer {
    private val buf = ByteArray(HEADER_LEN + MAX_DATA)
    private var have = 0
    var complete = false; private set
    /** Bad version or too long: close the connection. */
    var error = false; private set
    var header = Header(0, 0, 0, 0, 0); private set

    fun reset() {
        have = 0
        complete = false
        error = false
        header = Header(0, 0, 0, 0, 0)
    }

    /** Adds bytes; returns the number taken (stops at the end of a complete message). */
    fun feed(data: ByteArray, off: Int = 0, len: Int = data.size - off): Int {
        if (complete || error) return 0
        var taken = 0
        while (taken < len && !complete && !error) {
            if (have < HEADER_LEN) {
                buf[have++] = data[off + taken++]
                if (have == HEADER_LEN) {
                    header = readHeader(buf)
                    if (header.version != VERSION || header.len > MAX_DATA) error = true
                    else if (header.len == 0) complete = true
                }
                continue
            }
            val need = HEADER_LEN + header.len - have
            val n = minOf(len - taken, need)
            System.arraycopy(data, off + taken, buf, have, n)
            have += n
            taken += n
            if (have == HEADER_LEN + header.len) complete = true
        }
        return taken
    }

    /** The data of the complete message (a copy). */
    fun data(): ByteArray = buf.copyOfRange(HEADER_LEN, HEADER_LEN + header.len)

    /** Call after the complete message was handled. */
    fun consume() {
        have = 0
        complete = false
    }
}

// --- device model -----------------------------------------------------------------

class Characteristic(uuid: ByteArray, val props: Int, val id: Int) {
    val uuid: ByteArray = uuid.copyOf()
}

class Service(uuid: ByteArray, val chars: List<Characteristic>) {
    val uuid: ByteArray = uuid.copyOf()
}

class Gatt(val services: List<Service>) {
    fun findChar(uuid: ByteArray, off: Int = 0): Characteristic? =
        services.firstNotNullOfOrNull { s -> s.chars.firstOrNull { uuidAt(uuid, off, it.uuid) } }

    fun findService(uuid: ByteArray, off: Int = 0): Service? = services.firstOrNull { uuidAt(uuid, off, it.uuid) }

    fun charById(id: Int): Characteristic? = services.firstNotNullOfOrNull { s -> s.chars.firstOrNull { it.id == id } }

    private fun uuidAt(b: ByteArray, off: Int, u: ByteArray): Boolean {
        if (b.size - off < UUID_LEN) return false
        for (i in 0 until UUID_LEN) if (b[off + i] != u[i]) return false
        return true
    }
}

enum class Action { None, Read, Write, Enable }

/** What a request asks the device to do (besides the answer). */
class Request(
    val action: Action = Action.None,
    val charId: Int = 0,
    /** Write: the bytes written */
    val value: ByteArray = ByteArray(0),
    /** Enable: true = on */
    val enable: Boolean = false,
)

/** answer is null only for Read: the caller builds it with [finishRead]. */
class Handled(val request: Request, val answer: ByteArray?)

private fun answer(type: Int, seq: Int, code: Int, uuid: ByteArray?): ByteArray {
    val dataLen = if (uuid != null) UUID_LEN else 0
    val h = writeHeader(Header(VERSION, type, seq, code, dataLen))
    return if (uuid != null) h + uuid.copyOf(UUID_LEN) else h
}

/**
 * Handles one complete request (data = the message's data, header.len bytes).
 * For Write and Enable the caller applies the action after sending the answer.
 */
fun handle(gatt: Gatt, h: Header, data: ByteArray): Handled {
    val none = Request()
    fun uuidOf() = data.copyOf(UUID_LEN)
    return when (h.type) {
        MsgType.DISCOVER_SERVICES -> {
            if (h.len != 0) return Handled(none, answer(h.type, h.seq, RespCode.GENERIC_ERROR, null))
            val dataLen = gatt.services.size * UUID_LEN
            var out = writeHeader(Header(VERSION, h.type, h.seq, RespCode.OK, dataLen))
            for (s in gatt.services) out += s.uuid
            Handled(none, out)
        }
        MsgType.DISCOVER_CHARS -> {
            if (h.len != UUID_LEN) return Handled(none, answer(h.type, h.seq, RespCode.GENERIC_ERROR, null))
            val svc = gatt.findService(data)
                ?: return Handled(none, answer(h.type, h.seq, RespCode.SERVICE_NOT_FOUND, uuidOf()))
            val dataLen = UUID_LEN + svc.chars.size * (UUID_LEN + 1)
            var out = writeHeader(Header(VERSION, h.type, h.seq, RespCode.OK, dataLen)) + svc.uuid
            for (c in svc.chars) out += c.uuid + byteArrayOf(c.props.toByte())
            Handled(none, out)
        }
        MsgType.READ -> {
            if (h.len != UUID_LEN) return Handled(none, answer(h.type, h.seq, RespCode.GENERIC_ERROR, null))
            val ch = gatt.findChar(data)
                ?: return Handled(none, answer(h.type, h.seq, RespCode.CHAR_NOT_FOUND, uuidOf()))
            if (ch.props and Prop.READ == 0) return Handled(none, answer(h.type, h.seq, RespCode.NOT_SUPPORTED, uuidOf()))
            Handled(Request(Action.Read, ch.id), null)
        }
        MsgType.WRITE -> {
            if (h.len < UUID_LEN) return Handled(none, answer(h.type, h.seq, RespCode.GENERIC_ERROR, null))
            val ch = gatt.findChar(data)
                ?: return Handled(none, answer(h.type, h.seq, RespCode.CHAR_NOT_FOUND, uuidOf()))
            if (ch.props and Prop.WRITE == 0) return Handled(none, answer(h.type, h.seq, RespCode.NOT_SUPPORTED, uuidOf()))
            Handled(
                Request(Action.Write, ch.id, value = data.copyOfRange(UUID_LEN, h.len)),
                answer(h.type, h.seq, RespCode.OK, uuidOf()),
            )
        }
        MsgType.ENABLE_NOTIFY -> {
            if (h.len != UUID_LEN + 1) return Handled(none, answer(h.type, h.seq, RespCode.GENERIC_ERROR, null))
            val ch = gatt.findChar(data)
                ?: return Handled(none, answer(h.type, h.seq, RespCode.CHAR_NOT_FOUND, uuidOf()))
            if (ch.props and Prop.NOTIFY == 0) return Handled(none, answer(h.type, h.seq, RespCode.NOT_SUPPORTED, uuidOf()))
            Handled(
                Request(Action.Enable, ch.id, enable = data[UUID_LEN].toInt() != 0),
                answer(h.type, h.seq, RespCode.OK, uuidOf()),
            )
        }
        else -> Handled(none, answer(h.type, h.seq, RespCode.INVALID_TYPE, null))
    }
}

/** Answer to a read: header + UUID + value. Null if the data would exceed 65535 bytes. */
fun finishRead(seq: Int, uuid: ByteArray, value: ByteArray): ByteArray? {
    val dataLen = UUID_LEN + value.size
    if (dataLen > 0xFFFF) return null
    return writeHeader(Header(VERSION, MsgType.READ, seq, RespCode.OK, dataLen)) + uuid.copyOf(UUID_LEN) + value
}

/** Notification (type 6): header + UUID + value; response code 0. Null if too long. */
fun buildNotification(seq: Int, uuid: ByteArray, value: ByteArray): ByteArray? {
    val dataLen = UUID_LEN + value.size
    if (dataLen > 0xFFFF) return null
    return writeHeader(Header(VERSION, MsgType.NOTIFICATION, seq, RespCode.OK, dataLen)) + uuid.copyOf(UUID_LEN) + value
}
