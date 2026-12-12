package io.homewind.karoo.light.setup

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Crypto helpers of the fan setup's cloud logins. Port of the Homewind firmware's
 * `src/fansetup/FsCrypto.*`; checked against the firmware's known-answer vectors (`FsSelfTest`).
 */
object SetupCrypto {
    fun b64encode(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

    /** Standard alphabet, padding optional, whitespace ignored; null on any other character. */
    fun b64decode(text: String): ByteArray? {
        val clean = StringBuilder(text.length)
        var ended = false
        for (c in text) {
            when {
                c == '\r' || c == '\n' || c == ' ' || c == '\t' -> Unit
                c == '=' -> ended = true
                ended -> return null // data after the padding
                c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' -> clean.append(c)
                else -> return null
            }
        }
        if (clean.length % 4 == 1) clean.setLength(clean.length - 1) // a lone 6 bits carry no byte
        return try {
            Base64.getDecoder().decode(clean.toString())
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /** [data] must be a multiple of 16 bytes; no padding handling. Null on failure. */
    fun aes256cbcDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray? {
        if (data.isEmpty() || data.size % 16 != 0) return null
        return try {
            Cipher.getInstance("AES/CBC/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }.doFinal(data)
        } catch (e: Exception) {
            null
        }
    }

    /** RC4 (the Xiaomi cloud API still uses it). */
    class Rc4(key: ByteArray) {
        private val s = IntArray(256) { it }
        private var i = 0
        private var j = 0

        init {
            if (key.isNotEmpty()) {
                var jj = 0
                for (k in 0 until 256) {
                    jj = (jj + s[k] + (key[k % key.size].toInt() and 0xFF)) and 0xFF
                    val t = s[k]
                    s[k] = s[jj]
                    s[jj] = t
                }
            }
        }

        fun process(data: ByteArray): ByteArray {
            val out = ByteArray(data.size)
            for (k in data.indices) out[k] = (data[k].toInt() xor next()).toByte()
            return out
        }

        /** Drops [len] bytes of the key stream. */
        fun skip(len: Int) = repeat(len) { next() }

        private fun next(): Int {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val t = s[i]
            s[i] = s[j]
            s[j] = t
            return s[(s[i] + s[j]) and 0xFF]
        }
    }

    /** Percent-encodes everything but letters, digits and `-_.~` (UTF-8 bytes, upper-case hex). */
    fun urlEncode(s: String): String {
        val out = StringBuilder(s.length + 16)
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code || c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code) {
                out.append(c.toChar())
            } else {
                out.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
            }
        }
        return out.toString()
    }

    /** Escapes `"`, `\` and control characters for a JSON string. */
    fun jsonEscape(s: String): String {
        val out = StringBuilder(s.length + 8)
        for (c in s) {
            when {
                c == '"' || c == '\\' -> out.append('\\').append(c)
                c < ' ' -> out.append("\\u%04x".format(c.code))
                else -> out.append(c)
            }
        }
        return out.toString()
    }
}

/**
 * Small JSON reader for the cloud answers (objects as [Map], arrays as [List], strings, [Num]
 * for numbers with their text kept, booleans, null). Reads the first value of the text and
 * ignores what follows, which the Dyson credential needs (padding bytes after the object).
 */
object MiniJson {
    /** A number as it stood in the text ("1002", "1.5e3"). */
    data class Num(val text: String)

    private const val MAX_DEPTH = 64

    /** The first JSON value in [text]; null when it is not valid JSON (or the value is `null`, see [valid]). */
    fun parse(text: String): Any? = try {
        Parser(text).apply { skipWs() }.value(0)
    } catch (e: Exception) {
        null
    }

    /** True when [text] starts with a complete JSON value. */
    fun valid(text: String): Boolean = try {
        Parser(text).apply { skipWs() }.value(0)
        true
    } catch (e: Exception) {
        false
    }

    /** Text of a scalar: strings as they are, numbers and booleans as written; null for objects, arrays and null. */
    fun text(v: Any?): String? = when (v) {
        is String -> v
        is Num -> v.text
        is Boolean -> v.toString()
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    fun obj(v: Any?): Map<String, Any?>? = v as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun list(v: Any?): List<Any?>? = v as? List<Any?>

    /** Walks nested objects: `path(root, "result", "share", "share_family")`. */
    fun path(root: Any?, vararg keys: String): Any? {
        var cur = root
        for (k in keys) cur = obj(cur)?.get(k) ?: return null
        return cur
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun skipWs() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        private fun fail(): Nothing = throw IllegalArgumentException("bad JSON at $i")

        fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH || i >= s.length) fail()
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else fail()
            }
        }

        private fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) fail()
            i += word.length
            return v
        }

        private fun num(): Num {
            val start = i
            while (i < s.length && (s[i] in '0'..'9' || s[i] == '-' || s[i] == '+' || s[i] == '.' || s[i] == 'e' || s[i] == 'E')) i++
            if (i == start || i - start > 64) fail()
            return Num(s.substring(start, i))
        }

        private fun str(): String {
            i++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (i >= s.length) fail()
                val c = s[i++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        if (i >= s.length) fail()
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail()
                                out.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: fail())
                                i += 4
                            }
                            else -> fail()
                        }
                    }
                    else -> out.append(c)
                }
            }
        }

        private fun obj(depth: Int): Map<String, Any?> {
            i++
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') {
                i++
                return out
            }
            while (true) {
                skipWs()
                if (i >= s.length || s[i] != '"') fail()
                val key = str()
                skipWs()
                if (i >= s.length || s[i] != ':') fail()
                i++
                skipWs()
                out[key] = value(depth + 1)
                skipWs()
                if (i >= s.length) fail()
                when (s[i++]) {
                    ',' -> Unit
                    '}' -> return out
                    else -> fail()
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            i++
            val out = ArrayList<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') {
                i++
                return out
            }
            while (true) {
                skipWs()
                out += value(depth + 1)
                skipWs()
                if (i >= s.length) fail()
                when (s[i++]) {
                    ',' -> Unit
                    ']' -> return out
                    else -> fail()
                }
            }
        }
    }
}
