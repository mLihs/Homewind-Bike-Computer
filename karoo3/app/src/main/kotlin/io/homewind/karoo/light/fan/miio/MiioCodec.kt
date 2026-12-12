package io.homewind.karoo.light.fan.miio

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Xiaomi miIO packets: 32-byte header (magic 0x2131, length, device id, timestamp, MD5
 * checksum) and an AES-128-CBC payload with key = MD5(token), IV = MD5(key + token).
 * Port of SmartMiFanAsync 3.0.0 `src/internal/MiioCodec.h`.
 */
object MiioCodec {
    const val PORT = 54321
    const val HEADER_SIZE = 32
    const val TOKEN_SIZE = 16

    class KeyIv(val key: ByteArray, val iv: ByteArray)

    fun md5(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("MD5")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    /** 32 hex characters to 16 bytes; null when the text is not a token. */
    fun hexToBytes16(hex: String?): ByteArray? {
        if (hex == null || hex.length != 32) return null
        val out = ByteArray(16)
        for (i in 0 until 16) {
            val hi = nibble(hex[i * 2])
            val lo = nibble(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun nibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> 10 + (c - 'a')
        in 'A'..'F' -> 10 + (c - 'A')
        else -> -1
    }

    fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun computeKeyIv(token: ByteArray): KeyIv {
        val key = md5(token)
        return KeyIv(key, md5(key, token))
    }

    /** The 1.x padding: one NUL byte, then PKCS#7. */
    fun padPlain(plain: ByteArray): ByteArray {
        val raw = plain.size + 1
        val pad = 16 - raw % 16
        val out = ByteArray(raw + pad)
        plain.copyInto(out)
        out.fill(pad.toByte(), raw, out.size)
        return out
    }

    /** Length without the PKCS#7 padding; 0 when the padding is wrong. */
    fun pkcs7Unpad(buffer: ByteArray, len: Int = buffer.size): Int {
        if (len == 0) return 0
        val pad = buffer[len - 1].toInt() and 0xFF
        if (pad == 0 || pad > 16 || pad > len) return 0
        for (i in 0 until pad) if ((buffer[len - 1 - i].toInt() and 0xFF) != pad) return 0
        return len - pad
    }

    fun encrypt(k: KeyIv, plain: ByteArray): ByteArray = aes(Cipher.ENCRYPT_MODE, k).doFinal(padPlain(plain))

    /** The plain text, or null when the length or the padding is wrong (wrong token). */
    fun decrypt(k: KeyIv, data: ByteArray, offset: Int = 0, len: Int = data.size - offset): ByteArray? {
        if (len <= 0 || len % 16 != 0) return null
        val raw = try {
            aes(Cipher.DECRYPT_MODE, k).doFinal(data, offset, len)
        } catch (e: Exception) {
            return null
        }
        val n = pkcs7Unpad(raw)
        return if (n == 0) null else raw.copyOf(n)
    }

    private fun aes(mode: Int, k: KeyIv): Cipher =
        Cipher.getInstance("AES/CBC/NoPadding").apply { init(mode, SecretKeySpec(k.key, "AES"), IvParameterSpec(k.iv)) }

    /** Header without checksum. [ts]: the device timestamp (unsigned 32 bit). */
    fun buildHeader(totalLen: Int, deviceId: ByteArray, ts: Long): ByteArray {
        val h = ByteArray(HEADER_SIZE)
        h[0] = 0x21
        h[1] = 0x31
        h[2] = (totalLen shr 8).toByte()
        h[3] = totalLen.toByte()
        deviceId.copyInto(h, 8, 0, 4)
        h[12] = (ts shr 24).toByte()
        h[13] = (ts shr 16).toByte()
        h[14] = (ts shr 8).toByte()
        h[15] = ts.toByte()
        return h
    }

    /** A complete packet for [json]: header, checksum = MD5(header[0..16] + token + cipher), payload. */
    fun buildPacket(token: ByteArray, k: KeyIv, deviceId: ByteArray, ts: Long, json: String): ByteArray {
        val cipher = encrypt(k, json.toByteArray(Charsets.UTF_8))
        val header = buildHeader(HEADER_SIZE + cipher.size, deviceId, ts)
        md5(header.copyOf(16), token, cipher).copyInto(header, 16)
        return header + cipher
    }

    fun verifyChecksum(packet: ByteArray, len: Int, token: ByteArray): Boolean {
        if (len < HEADER_SIZE) return false
        val expect = md5(packet.copyOf(16), token, packet.copyOfRange(HEADER_SIZE, len))
        return expect.contentEquals(packet.copyOfRange(16, 32))
    }

    private fun be16(p: ByteArray, at: Int): Int = ((p[at].toInt() and 0xFF) shl 8) or (p[at + 1].toInt() and 0xFF)

    fun be32(p: ByteArray, at: Int): Long =
        ((p[at].toLong() and 0xFF) shl 24) or ((p[at + 1].toLong() and 0xFF) shl 16) or
            ((p[at + 2].toLong() and 0xFF) shl 8) or (p[at + 3].toLong() and 0xFF)

    /** The timestamp of a packet whose magic and length field are right; null otherwise. */
    fun parseHeader(packet: ByteArray, len: Int): Long? {
        if (len < HEADER_SIZE) return null
        if (be16(packet, 0) != 0x2131) return null
        if (be16(packet, 2) != len) return null
        return be32(packet, 12)
    }

    /** The hello packet: magic, length 32, the rest 0xFF. */
    fun hello(): ByteArray = ByteArray(HEADER_SIZE) { 0xFF.toByte() }.also {
        it[0] = 0x21
        it[1] = 0x31
        it[2] = 0x00
        it[3] = 0x20
    }

    fun isHelloReply(rx: ByteArray, len: Int): Boolean =
        len == 32 && rx[0] == 0x21.toByte() && rx[1] == 0x31.toByte() && rx[2] == 0x00.toByte() && rx[3] == 0x20.toByte()

    /** Value of `"key":"…"`; null when the key is missing. */
    fun jsonExtractString(json: String, key: String): String? {
        val pattern = "\"$key\":\""
        val start = json.indexOf(pattern)
        if (start < 0) return null
        val from = start + pattern.length
        val end = json.indexOf('"', from)
        if (end < 0) return null
        return json.substring(from, end)
    }

    /** Value of `"key":123` or `"key":"123"`; 0 when missing. */
    fun jsonExtractUint(json: String, key: String): Long {
        jsonExtractString(json, key)?.let { return leadingUint(it) }
        val pattern = "\"$key\":"
        val start = json.indexOf(pattern)
        if (start < 0) return 0
        return leadingUint(json.substring(start + pattern.length).trimStart(' ', '\t'))
    }

    private fun leadingUint(s: String): Long = s.takeWhile { it in '0'..'9' }.take(18).toLongOrNull() ?: 0

    /** The device answered with an error object or a non-zero code. */
    fun jsonHasError(json: String): Boolean {
        if (json.contains("\"error\"")) return true
        val at = json.indexOf("\"code\":")
        if (at < 0) return false
        val rest = json.substring(at + 7).trimStart(' ', '\t')
        return rest.isNotEmpty() && rest[0] != '0'
    }

    /** Device id bytes as the number the Xiaomi cloud calls `did`. */
    fun didFromDeviceId(deviceId: ByteArray): Long = be32(deviceId, 0)
}

/**
 * Supported Xiaomi fans and where their speed property lives (MIoT siid/piid). Port of
 * SmartMiFanAsync 3.0.0 `SmartMiFanInternal.h` (`modelStringToType`, `getSpeedParamsByType`).
 */
object XiaomiCatalog {
    enum class Type { UNKNOWN, ZHIMI_FAN_ZA5, ZHIMI_FAN_ZA4, ZHIMI_FAN_V3, DMAKER_FAN_1C, DMAKER_FAN_P5, DMAKER_FAN_P9, DMAKER_FAN_P10, DMAKER_FAN_P11, XIAOMI_FAN_P76, XIAOMI_FAN_P85 }

    /** [level]: the model takes fan levels 1..3 instead of percent. */
    data class SpeedParams(val siid: Int, val piid: Int, val level: Boolean = false)

    const val POWER_SIID = 2
    const val POWER_PIID = 1

    /** By the last three characters of the model name, as the library does. */
    fun type(model: String?): Type {
        if (model == null || model.length < 3) return Type.UNKNOWN
        return when (model.takeLast(3)) {
            "za5" -> Type.ZHIMI_FAN_ZA5
            "za4", "za3" -> Type.ZHIMI_FAN_ZA4
            ".v3", ".v2" -> Type.ZHIMI_FAN_V3
            ".1c" -> Type.DMAKER_FAN_1C
            ".p5" -> Type.DMAKER_FAN_P5
            ".p8", ".p9" -> Type.DMAKER_FAN_P9
            "p10", "p18" -> Type.DMAKER_FAN_P10
            "p11", "p15", "p30", "p33", "220" -> Type.DMAKER_FAN_P11
            "p70", "p76" -> Type.XIAOMI_FAN_P76
            "p85" -> Type.XIAOMI_FAN_P85
            else -> Type.UNKNOWN
        }
    }

    fun speedParams(type: Type): SpeedParams = when (type) {
        Type.DMAKER_FAN_1C -> SpeedParams(2, 2, level = true)
        Type.DMAKER_FAN_P9 -> SpeedParams(2, 11)
        Type.DMAKER_FAN_P10 -> SpeedParams(2, 10)
        Type.DMAKER_FAN_P11, Type.DMAKER_FAN_P5 -> SpeedParams(2, 6)
        Type.XIAOMI_FAN_P76 -> SpeedParams(2, 5)
        Type.XIAOMI_FAN_P85 -> SpeedParams(11, 6)
        Type.ZHIMI_FAN_ZA5, Type.ZHIMI_FAN_ZA4, Type.ZHIMI_FAN_V3, Type.UNKNOWN -> SpeedParams(6, 8)
    }

    /**
     * Models the fan setup offers, as Homewind does (`xiaomiModelSupported`): the three fan
     * families, without the Smart Standing Fan 2 Lite (`dmaker.fan.1c`, three speed levels only).
     */
    fun supported(model: String?): Boolean {
        if (model == null || model == "dmaker.fan.1c") return false
        return model.startsWith("dmaker.fan.") || model.startsWith("zhimi.fan.") || model.startsWith("xiaomi.fan.")
    }

    /** A 32-hex token (`xiaomiTokenValid`). */
    fun tokenValid(token: String?): Boolean = MiioCodec.hexToBytes16(token) != null

    fun powerJson(id: Long, on: Boolean): String =
        "{\"id\":$id,\"method\":\"set_properties\",\"params\":[{\"siid\":$POWER_SIID,\"piid\":$POWER_PIID,\"value\":$on}]}"

    /** Speed 1..100 %; level models get 1 (≤ 33 %), 2 (≤ 66 %) or 3. */
    fun speedJson(id: Long, type: Type, pct: Int): String {
        val p = speedParams(type)
        val clamped = pct.coerceIn(1, 100)
        val value = if (p.level) (if (clamped > 66) 3 else if (clamped > 33) 2 else 1) else clamped
        return "{\"id\":$id,\"method\":\"set_properties\",\"params\":[{\"siid\":${p.siid},\"piid\":${p.piid},\"value\":$value}]}"
    }

    fun infoJson(id: Long): String = "{\"id\":$id,\"method\":\"miIO.info\"}"
}
