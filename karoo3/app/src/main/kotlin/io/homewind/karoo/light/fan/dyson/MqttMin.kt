package io.homewind.karoo.light.fan.dyson

/**
 * Minimal MQTT 3.1.1 client codec for the local broker of a Dyson fan: CONNECT, PUBLISH QoS 1,
 * PINGREQ, DISCONNECT, and parsing of CONNACK, PUBACK, PINGRESP. Port of the Homewind
 * firmware's `tools/dyson_probe/mqtt_min.h` (the same codec as DysonFanAsync's `DysonMqtt.h`).
 * No third-party MQTT library.
 */
object MqttMin {
    enum class RxKind { NONE, CONNACK, PUBACK, PINGRESP, OTHER }

    /** One received packet. [consumed]: its length in bytes; 0 = not complete yet. */
    data class RxEvent(val kind: RxKind = RxKind.NONE, val connackCode: Int = 0, val packetId: Int = 0, val consumed: Int = 0)

    /** Remaining length as 1–4 bytes, 7 bits each. */
    fun encodeRemainingLength(n: Int): ByteArray {
        require(n in 0..268_435_455) { "remaining length out of range" }
        val out = ArrayList<Byte>(4)
        var rest = n
        do {
            var digit = rest % 128
            rest /= 128
            if (rest > 0) digit = digit or 0x80
            out += digit.toByte()
        } while (rest > 0)
        return out.toByteArray()
    }

    /** (value, index after the length field), or null when the field is incomplete or longer than 4 bytes. */
    fun decodeRemainingLength(buf: ByteArray, len: Int, offset: Int): Pair<Int, Int>? {
        var multiplier = 1
        var value = 0
        var pos = offset
        while (true) {
            if (pos >= len) return null
            val encoded = buf[pos++].toInt() and 0xFF
            value += (encoded and 127) * multiplier
            if (encoded and 128 == 0) break
            multiplier *= 128
            if (multiplier > 128 * 128 * 128) return null
        }
        return value to pos
    }

    private fun str(s: String): ByteArray {
        val b = s.toByteArray(Charsets.UTF_8)
        require(b.size <= 0xFFFF) { "string too long" }
        return byteArrayOf((b.size shr 8).toByte(), b.size.toByte()) + b
    }

    /** CONNECT with user name, password and clean session (a Dyson answers CONNACK 3 without clean session). */
    fun buildConnect(clientId: String, username: String, password: String, keepaliveSec: Int): ByteArray {
        val vh = str("MQTT") +
            byteArrayOf(4, 0xC2.toByte(), (keepaliveSec shr 8).toByte(), keepaliveSec.toByte()) +
            str(clientId) + str(username) + str(password)
        return byteArrayOf(0x10) + encodeRemainingLength(vh.size) + vh
    }

    fun buildPublishQos1(topic: String, payload: ByteArray, packetId: Int): ByteArray {
        val body = str(topic) + byteArrayOf((packetId shr 8).toByte(), packetId.toByte()) + payload
        return byteArrayOf(0x32) + encodeRemainingLength(body.size) + body
    }

    fun buildPingReq(): ByteArray = byteArrayOf(0xC0.toByte(), 0x00)

    fun buildDisconnect(): ByteArray = byteArrayOf(0xE0.toByte(), 0x00)

    /** The first packet in [buf] when it is complete; else an event with [RxEvent.consumed] 0. */
    fun poll(buf: ByteArray, len: Int): RxEvent {
        if (len < 2) return RxEvent()
        val (rem, pos) = decodeRemainingLength(buf, len, 1) ?: return RxEvent()
        val total = pos + rem
        if (len < total) return RxEvent()
        val type = (buf[0].toInt() and 0xFF) shr 4
        return when {
            type == 2 && rem >= 2 -> RxEvent(RxKind.CONNACK, connackCode = buf[pos + 1].toInt() and 0xFF, consumed = total)
            type == 4 && rem >= 2 -> RxEvent(RxKind.PUBACK, packetId = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF), consumed = total)
            type == 13 -> RxEvent(RxKind.PINGRESP, consumed = total)
            else -> RxEvent(RxKind.OTHER, consumed = total)
        }
    }
}
