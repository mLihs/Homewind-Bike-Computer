// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// Port of src/zcb_protocol.* (identity, info and parameter answers, write
// classification, Session). No Android or network dependency.
// Not ported: IndicationQueue (BLE only; NETWORK.md section 5: not used on the
// network path) and buildServiceData (BLE advertising only).
package io.homewind.ridecontrol.zwift.protocol

const val COMPANY_ID = 0x094A          // manufacturer data, little endian
const val MSG_INFO_RESPONSE = 0x3C     // first byte of the info response
const val RIDE_ON_LEN = 6              // ASCII "RideOn"
const val RIDE_ON_SUFFIX_LEN = 2       // short suffix without key material
const val MAX_FRAME = 96               // largest frame built
const val WRITE_COPY_MAX = 64          // bytes of a write that are kept

private val RIDE_ON = "RideOn".toByteArray(Charsets.US_ASCII)

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

/** Bounded byte writer: every put returns false (and changes nothing) if it does not fit. */
class FrameWriter(val cap: Int) {
    private val buf = ByteArray(cap)
    var pos = 0
        private set

    fun put(b: Int): Boolean {
        if (pos >= cap) return false
        buf[pos++] = b.toByte()
        return true
    }

    fun putAll(data: ByteArray): Boolean {
        if (cap - pos < data.size) return false
        data.copyInto(buf, pos)
        pos += data.size
        return true
    }

    /** Appends a protobuf varint of an unsigned 32-bit value. */
    fun putVarint(value: Int): Boolean {
        val enc = encodeVarint32(value)
        return putAll(enc)
    }

    /** Length-delimited field with a one-byte tag. */
    fun putBytesField(tag: Int, data: ByteArray): Boolean {
        val start = pos
        if (put(tag) && putVarint(data.size) && putAll(data)) return true
        pos = start
        return false
    }

    fun putVarintField(tag: Int, value: Int): Boolean {
        val start = pos
        if (put(tag) && putVarint(value)) return true
        pos = start
        return false
    }

    fun toByteArray(): ByteArray = buf.copyOf(pos)
}

/** Protobuf varint of value read as unsigned 32 bits (1 to 5 bytes). */
fun encodeVarint32(value: Int): ByteArray {
    val tmp = ByteArray(5)
    var v = value
    var n = 0
    do {
        var b = v and 0x7F
        v = v ushr 7
        if (v != 0) b = b or 0x80
        tmp[n++] = b.toByte()
    } while (v != 0)
    return tmp.copyOf(n)
}

/** Result of [readVarint32]: value (unsigned 32 bits in a Long) and the position after it. */
data class VarintRead(val value: Long, val next: Int)

/** Reads a varint of at most 32 bits from data[pos until len]; null on truncation or overflow. */
fun readVarint32(data: ByteArray, len: Int, pos: Int): VarintRead? {
    var p = pos
    var value = 0L
    var shift = 0
    while (shift < 35) {
        if (p >= len) return null
        val b = data[p++].toInt() and 0xFF
        if (shift == 28 && (b and 0xF0) != 0) return null   // more than 32 bits, or a 6th byte
        value = value or ((b and 0x7F).toLong() shl shift)
        if (b and 0x80 == 0) return VarintRead(value and 0xFFFFFFFFL, p)
        shift += 7
    }
    return null
}

/** Protobuf sint32 (zigzag) of v, as an unsigned 32-bit value in an Int. */
fun zigzag32(v: Int): Int = (v shl 1) xor (v shr 31)

/** "AA BB CC" for at most maxBytes bytes, " ..(+N)" when longer (for logs). */
fun formatHex(data: ByteArray?, len: Int = data?.size ?: 0, maxBytes: Int = Int.MAX_VALUE): String {
    if (data == null || len <= 0) return ""
    val shown = minOf(len, maxBytes)
    val sb = StringBuilder()
    for (i in 0 until shown) {
        if (i > 0) sb.append(' ')
        sb.append(String.format("%02X", data[i].toInt() and 0xFF))
    }
    if (len > shown) sb.append(" ..(+").append(len - shown).append(')')
    return sb.toString()
}

private fun hex2(b: Int) = String.format("%02X", b and 0xFF)

// ---------------------------------------------------------------------------
// identity
// ---------------------------------------------------------------------------

/**
 * @param name advertised name (null allowed only for [deriveAddress]-style uses; the info answer needs one)
 * @param deviceId 9 = Click, 8 = Ride (left), 7 = right
 * @param addr 6 bytes in printed order (addr[0] is the first octet)
 */
class Identity(val name: String?, val deviceId: Int, addr: ByteArray) {
    val addr: ByteArray = addr.copyOf(6)
}

/**
 * Static random address (two top bits set) from a base MAC so that every name,
 * every device ID and every salt gives a different address. Byte-identical to
 * zcb::deriveAddress; the name is hashed as its UTF-8 bytes.
 */
fun deriveAddress(baseMac: ByteArray, name: String?, deviceId: Int, salt: Int): ByteArray {
    require(baseMac.size >= 6)
    val out = IntArray(6) { baseMac[it].toInt() and 0xFF }
    // 16-bit hash of the name (FNV-1a, folded)
    var h = 0x811C9DC5.toInt()
    if (name != null) for (b in name.toByteArray(Charsets.UTF_8)) {
        h = h xor (b.toInt() and 0xFF)
        h *= 16777619
    }
    val h16 = (h xor (h ushr 16)) and 0xFFFF
    out[1] = out[1] xor (h16 ushr 8)
    out[2] = out[2] xor (h16 and 0xFF)
    out[3] = out[3] xor (deviceId and 0xFF)
    out[4] = out[4] xor (salt and 0xFF)
    out[0] = out[0] or 0xC0
    // The 46 random bits must be neither all 0 nor all 1 (Bluetooth Core, Vol 6 Part B 1.3.2.1).
    var allZero = (out[0] and 0x3F) == 0x00
    var allOne = (out[0] and 0x3F) == 0x3F
    for (i in 1 until 6) {
        allZero = allZero && out[i] == 0x00
        allOne = allOne && out[i] == 0xFF
    }
    if (allZero || allOne) out[5] = out[5] xor 0x01
    return ByteArray(6) { out[it].toByte() }
}

/** Manufacturer data: 4A 09 <device ID> <short address, 2 bytes>. */
fun buildManufacturerData(id: Identity, shortAddrSwapped: Boolean = false): ByteArray {
    val a4 = id.addr[4]
    val a5 = id.addr[5]
    return byteArrayOf(
        (COMPANY_ID and 0xFF).toByte(), (COMPANY_ID ushr 8).toByte(), id.deviceId.toByte(),
        if (shortAddrSwapped) a5 else a4, if (shortAddrSwapped) a4 else a5,
    )
}

/** The TXT value `manufacturer-data`: 10 uppercase hex digits (NETWORK.md section 2). */
fun manufacturerDataHex(id: Identity): String =
    buildManufacturerData(id).joinToString("") { hex2(it.toInt()) }

// ---------------------------------------------------------------------------
// responses
// ---------------------------------------------------------------------------

class InfoFields(
    field2: ByteArray,
    val hardware: String?,
    val field9: Int,
    val field10: Int,
    /** Long form as in the maintainer's network capture: adds fields 1, 8 and 11. */
    val longForm: Boolean = false,
    val field1: Int = 0,
    field8: ByteArray = ByteArray(4),
) {
    val field2: ByteArray = field2.copyOf(4)
    val field8: ByteArray = field8.copyOf(4)
}

/**
 * Info response: 3C 08 00 12 <n> 0A <n> { [08 field1] 12 04 .. | 1A name | 32 serial |
 * 3A hardware | [42 field8] | 48 field9 | 50 field10 | [5A addr hex] }.
 * Null if it does not fit in cap (inner messages are limited to [MAX_FRAME] as in C++).
 */
fun buildInfoResponse(id: Identity, f: InfoFields, cap: Int = MAX_FRAME): ByteArray? {
    val name = id.name ?: return null
    val hardware = f.hardware ?: return null
    val serial = hex2(id.deviceId) + "-" + id.addr.joinToString("") { hex2(it.toInt()) }
    val serialBytes = serial.toByteArray(Charsets.US_ASCII)

    val inner = FrameWriter(MAX_FRAME)
    if (f.longForm && !inner.putVarintField(0x08, f.field1)) return null
    if (!inner.putBytesField(0x12, f.field2)) return null
    if (!inner.putBytesField(0x1A, name.toByteArray(Charsets.UTF_8))) return null
    if (!inner.putBytesField(0x32, serialBytes)) return null
    if (!inner.putBytesField(0x3A, hardware.toByteArray(Charsets.UTF_8))) return null
    if (f.longForm && !inner.putBytesField(0x42, f.field8)) return null
    if (!inner.putVarintField(0x48, f.field9)) return null
    if (!inner.putVarintField(0x50, f.field10)) return null
    if (f.longForm && !inner.putBytesField(0x5A, serialBytes.copyOfRange(3, 15))) return null

    val mid = FrameWriter(MAX_FRAME)
    if (!mid.putBytesField(0x0A, inner.toByteArray())) return null

    if (cap < 3) return null
    val out = FrameWriter(cap)
    out.put(MSG_INFO_RESPONSE); out.put(0x08); out.put(0x00)
    if (!out.putBytesField(0x12, mid.toByteArray())) return null
    return out.toByteArray()
}

const val BATTERY_FORMATS = 4

/** The periodic message (BLE idle). format 0: <id>; 1: <id> 08 <lvl>; 2: <id> <lvl>; 3: <id> 10 <lvl>. */
fun buildPeriodic(id: Int, format: Int, level: Int): ByteArray {
    val l = level.coerceAtMost(100)
    return when (format) {
        1 -> byteArrayOf(id.toByte(), 0x08, l.toByte())
        2 -> byteArrayOf(id.toByte(), l.toByte())
        3 -> byteArrayOf(id.toByte(), 0x10, l.toByte())
        else -> byteArrayOf(id.toByte())
    }
}

/** Parameter response without payload: 3C 08 <id varint>. Null if cap is too small. */
fun buildParamResponse(paramId: Int, cap: Int = MAX_FRAME): ByteArray? {
    if (cap < 2) return null
    val w = FrameWriter(cap)
    w.put(MSG_INFO_RESPONSE)
    if (!w.putVarintField(0x08, paramId)) return null
    return w.toByteArray()
}

// Payloads per parameter ID from the maintainer's own capture (2026-12-18):
// answer = 3C 08 <id> 12 <len> <payload>.
private val PARAM_10 = byteArrayOf(0x08, 0x00)
private val PARAM_400 = byteArrayOf(0x08, 0xFF.toByte(), 0xFF.toByte(), 0x03, 0x10, 0x03)
private val PARAM_303 = byteArrayOf(0x08, 0x00, 0x10, 0x64, 0x18, 0x00, 0x20, 0x00)

/** Mode 2: captured payloads for 0x10, 0x400, 0x303; other IDs get the empty echo. */
fun buildParamResponseCaptured(paramId: Int, cap: Int = MAX_FRAME): ByteArray? {
    val payload = when (paramId) {
        0x10 -> PARAM_10
        0x400 -> PARAM_400
        0x303 -> PARAM_303
        else -> null
    }
    val head = buildParamResponse(paramId, cap) ?: return null
    if (payload == null) return head
    if (head.size + 2 + payload.size > cap) return null
    return head + byteArrayOf(0x12, payload.size.toByte()) + payload
}

// ---------------------------------------------------------------------------
// control point
// ---------------------------------------------------------------------------

enum class WriteKind(val label: String) {
    Empty("empty"),
    RideOn("RideOn"),
    RideOnShortSuffix("RideOn+2 bytes"),   // "RideOn" + exactly 2 bytes (seen from Zwift: 02 04)
    RideOnWithPayload("RideOn+payload"),   // any other length: encrypted handshake
    InfoRequest("info request"),           // 00 08 00
    ParamRequest("parameter request"),     // 00 08 <varint != 0>
    Unknown("unknown"),
}

data class WriteClass(val kind: WriteKind, val paramId: Long = 0)

/** data holds the first copiedLen bytes of a write that was totalLen bytes long. */
fun classifyWrite(data: ByteArray?, copiedLen: Int, totalLen: Int): WriteClass {
    val total = maxOf(totalLen, copiedLen)
    if (total == 0) return WriteClass(WriteKind.Empty)
    if (data == null || copiedLen == 0) return WriteClass(WriteKind.Unknown)

    if (copiedLen >= RIDE_ON_LEN && (0 until RIDE_ON_LEN).all { data[it] == RIDE_ON[it] }) {
        val k = when (total) {
            RIDE_ON_LEN -> WriteKind.RideOn
            RIDE_ON_LEN + RIDE_ON_SUFFIX_LEN -> WriteKind.RideOnShortSuffix
            else -> WriteKind.RideOnWithPayload
        }
        return WriteClass(k)
    }
    // A request is only recognised when the whole write is available.
    if (copiedLen != total) return WriteClass(WriteKind.Unknown)
    if (data[0].toInt() == 0x00 && copiedLen >= 3 && data[1].toInt() == 0x08) {
        val r = readVarint32(data, copiedLen, 2)
        if (r != null && r.next == copiedLen) {
            return WriteClass(if (r.value == 0L) WriteKind.InfoRequest else WriteKind.ParamRequest, r.value)
        }
    }
    return WriteClass(WriteKind.Unknown)
}

fun classifyWrite(data: ByteArray): WriteClass = classifyWrite(data, data.size, data.size)

// ---------------------------------------------------------------------------
// session
// ---------------------------------------------------------------------------

data class SessionConfig(
    val identity: Identity,
    val info: InfoFields,
    /** 0 = none, 1 = empty echo, 2 = captured payloads */
    val paramResponseMode: Int = 0,
    /** "RideOn" + 2 bytes: 0 = stop like an encrypted handshake, 1 = answer "RideOn" */
    val rideOnSuffixMode: Int = 0,
    val idleMessageId: Int = 0,
    /** 0 = off */
    val idleIntervalMs: Long = 0,
    val batteryFormat: Int = 0,
    val batteryLevel: Int = 0,
)

class Reply(
    val kind: WriteKind,
    /** true: send [data] on the response characteristic (0004) */
    val indicate: Boolean = false,
    /** true: this write triggered the encrypted-handshake stop */
    val encryptedStop: Boolean = false,
    /** true: an answer was due but could not be built */
    val buildFailed: Boolean = false,
    val data: ByteArray = ByteArray(0),
)

class Counters {
    var writes = 0L; internal set
    var rideOn = 0L; internal set
    var rideOnSuffix = 0L; internal set
    var infoRequests = 0L; internal set
    var paramRequests = 0L; internal set
    var unknownWrites = 0L; internal set
    var idleSent = 0L; internal set
}

/**
 * Decides what the peripheral does. No link and no clock of its own: the
 * caller passes events and the current time. Not thread-safe: call from one thread.
 */
class Session(config: SessionConfig) {
    private var cfg = config
    val counters = Counters()
    var connected = false; private set
    var handshakeDone = false; private set
    var measurementSubscribed = false; private set
    var responseSubscribed = false; private set
    /** Stays set until the object is discarded (C++: until reboot). */
    var encryptedStop = false; private set
    private var idleArmed = false
    private var lastIdleMs = 0L

    val batteryFormat get() = cfg.batteryFormat
    val batteryLevel get() = cfg.batteryLevel

    fun onConnect() {
        connected = true
        handshakeDone = false
        measurementSubscribed = false
        responseSubscribed = false
        idleArmed = false
    }

    fun onDisconnect() {
        connected = false
        handshakeDone = false
        measurementSubscribed = false
        responseSubscribed = false
        idleArmed = false
    }

    fun onMeasurementSubscription(subscribed: Boolean) {
        measurementSubscribed = subscribed
        if (!subscribed) idleArmed = false
    }

    fun onResponseSubscription(subscribed: Boolean) {
        responseSubscribed = subscribed
    }

    fun onWrite(data: ByteArray?, copiedLen: Int, totalLen: Int): Reply {
        val wc = classifyWrite(data, copiedLen, totalLen)
        counters.writes++

        val stop = wc.kind == WriteKind.RideOnWithPayload ||
            (wc.kind == WriteKind.RideOnShortSuffix && cfg.rideOnSuffixMode != 1)
        if (stop) {
            encryptedStop = true
            handshakeDone = false
            idleArmed = false
            return Reply(wc.kind, encryptedStop = true)
        }
        if (encryptedStop) {
            if (wc.kind == WriteKind.Unknown || wc.kind == WriteKind.Empty) counters.unknownWrites++
            return Reply(wc.kind)
        }
        return when (wc.kind) {
            WriteKind.RideOnShortSuffix, WriteKind.RideOn -> {
                if (wc.kind == WriteKind.RideOnShortSuffix) counters.rideOnSuffix++
                counters.rideOn++
                Reply(wc.kind, indicate = true, data = RIDE_ON.copyOf())
            }
            WriteKind.InfoRequest -> {
                counters.infoRequests++
                val d = buildInfoResponse(cfg.identity, cfg.info, MAX_FRAME)
                Reply(wc.kind, indicate = d != null, buildFailed = d == null, data = d ?: ByteArray(0))
            }
            WriteKind.ParamRequest -> {
                counters.paramRequests++
                if (cfg.paramResponseMode == 1 || cfg.paramResponseMode == 2) {
                    val id = wc.paramId.toInt()
                    val d = if (cfg.paramResponseMode == 2) buildParamResponseCaptured(id) else buildParamResponse(id)
                    Reply(wc.kind, indicate = d != null, buildFailed = d == null, data = d ?: ByteArray(0))
                } else {
                    Reply(wc.kind)
                }
            }
            else -> {
                counters.unknownWrites++
                Reply(wc.kind)
            }
        }
    }

    fun onWrite(data: ByteArray): Reply = onWrite(data, data.size, data.size)

    /** Call when the RideOn answer was handed to the link; only then the handshake counts as done. */
    fun onRideOnAnswered() {
        if (connected && !encryptedStop) handshakeDone = true
    }

    /** The periodic message if one is due at nowMs (BLE path), else null. */
    fun idleDue(nowMs: Long): ByteArray? {
        val active = connected && handshakeDone && measurementSubscribed && !encryptedStop && cfg.idleIntervalMs > 0
        if (!active) {
            idleArmed = false
            return null
        }
        if (!idleArmed) {
            idleArmed = true
            lastIdleMs = nowMs
            return null
        }
        if (nowMs - lastIdleMs < cfg.idleIntervalMs) return null
        val msg = buildPeriodic(cfg.idleMessageId, cfg.batteryFormat, cfg.batteryLevel)
        lastIdleMs = nowMs
        counters.idleSent++
        return msg
    }

    fun setBattery(format: Int, level: Int) {
        cfg = cfg.copy(
            batteryFormat = if (format in 0 until BATTERY_FORMATS) format else 0,
            batteryLevel = level.coerceIn(0, 100),
        )
    }
}
