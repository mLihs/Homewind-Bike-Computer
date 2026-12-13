package io.homewind.karoo.light.setup

import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Fake Xiaomi and Dyson cloud for the unit tests of the cloud logins, after the firmware repo's
 * `tools/fan_setup_host/fake_cloud.py`: every request is checked the way the real clouds would
 * care about (signature, RC4, cookies, headers, bodies); problems are collected in [problems].
 * All accounts, tokens and credentials here are made-up test values.
 */
class FakeCloud : CloudHttp {
    val problems = ArrayList<String>()
    var lpCalls = 0

    /** What the long poll does before the login arrives; null = never scanned. */
    var lpScript: List<String>? = listOf("502", "hang", "empty")
    var location = LOCATION

    /** The first hop after the login answers with this redirect instead of the usual one. */
    var stsRedirect: String? = null
    var dysonAccountStatus = "ACTIVE"
    val apiCalls = ArrayList<String>()
    val dysonCalls = ArrayList<String>()
    private var dysonProvisioned = false
    var loginUrlAnswer: String? = null
    val urls = ArrayList<String>()

    private fun reply(status: Int, body: String = "", vararg headers: Pair<String, String>) =
        CloudResponse(status, headers.toList(), body.toByteArray(Charsets.UTF_8))

    private fun query(q: String): List<Pair<String, String>> =
        if (q.isEmpty()) emptyList() else q.split('&').map { p ->
            val eq = p.indexOf('=')
            val k = if (eq < 0) p else p.substring(0, eq)
            val v = if (eq < 0) "" else p.substring(eq + 1)
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }

    private fun cookies(req: CloudRequest): Map<String, String> =
        (header(req, "Cookie") ?: "").split(';').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq < 0) null else part.substring(0, eq).trim() to part.substring(eq + 1)
        }.toMap()

    private fun header(req: CloudRequest, name: String) = req.headers.lastOrNull { it.first.equals(name, true) }?.second

    override fun perform(request: CloudRequest): CloudResponse {
        urls += request.url
        if (!request.url.startsWith("https://")) {
            problems += "not https: ${request.url}"
            return CloudResponse(CloudResponse.REFUSED)
        }
        val rest = request.url.removePrefix("https://")
        val slash = rest.indexOf('/')
        val host = if (slash < 0) rest else rest.substring(0, slash)
        val pathQuery = if (slash < 0) "/" else rest.substring(slash)
        val path = pathQuery.substringBefore('?')
        val q = pathQuery.substringAfter('?', "")
        if (header(request, "Accept-Encoding") != "identity") problems += "$host$path: Accept-Encoding is not identity"
        if (host in setOf("account.xiaomi.com", "c3.lp.account.xiaomi.com", "sts.api.io.mi.com")) {
            if (header(request, "User-Agent")?.startsWith("python-requests/") != true) problems += "$host$path: login steps use the requests agent"
        }
        return when {
            host == "account.xiaomi.com" && path == "/longPolling/loginUrl" -> xiaomiLoginUrl(q)
            host == "c3.lp.account.xiaomi.com" -> xiaomiLongPoll(request, pathQuery)
            host == "sts.api.io.mi.com" -> xiaomiSts(request, path, q, pathQuery)
            host == "api.io.mi.com" || (host.endsWith(".api.io.mi.com") && host.substringBefore('.') in XiaomiCloud.SERVERS) ->
                xiaomiApi(request, host, path, q)
            host == "appapi.cp.dyson.com" -> dyson(request, path, q)
            else -> {
                problems += "unexpected host $host$pathQuery"
                reply(404)
            }
        }
    }

    // ---- Xiaomi ------------------------------------------------------------------------------

    private fun xiaomiLoginUrl(q: String): CloudResponse {
        val params = query(q).toMap()
        val expected = mapOf(
            "_qrsize" to "480", "qs" to "%3Fsid%3Dxiaomiio%26_json%3Dtrue", "callback" to "https://sts.api.io.mi.com/sts",
            "_hasLogo" to "false", "sid" to "xiaomiio", "serviceParam" to "", "_locale" to "en_GB",
        )
        for ((k, v) in expected) if (params[k] != v) problems += "loginUrl param $k=${params[k]}"
        if (kotlin.math.abs((params["_dc"]?.toLongOrNull() ?: 0) - System.currentTimeMillis()) > 30_000) problems += "loginUrl _dc is not the current time"
        val data = loginUrlAnswer ?: (
            "{\"loginUrl\": \"https://account.xiaomi.com/longPolling/login?ticket=lp_abc&dc=c3&sid=xiaomiio\", " +
                "\"qr\": \"https://account.xiaomi.com/longPolling/qr?ticket=lp_abc&size=480\", \"lp\": \"$LP_URL\", \"timeout\": 30, \"code\": 0}"
            )
        return reply(200, "&&&START&&&$data", "Set-Cookie" to "deviceId=dev123; Path=/", "Set-Cookie" to "uLocale=en_GB; Domain=.xiaomi.com; Path=/")
    }

    private fun xiaomiLongPoll(req: CloudRequest, pathQuery: String): CloudResponse {
        if (pathQuery != LP_URL.substringAfter("xiaomi.com")) problems += "long poll URL changed: $pathQuery"
        val c = cookies(req)
        if ("uLocale" !in c || "deviceId" in c) problems += "long poll cookies wrong: ${c.keys.sorted()}"
        lpCalls++
        val script = lpScript
        val step = if (script == null) "hang" else if (lpCalls <= script.size) script[lpCalls - 1] else "login"
        return when (step) {
            "502" -> reply(502, "bad gateway")
            "empty" -> reply(200, "") // headers, no body yet
            "hang" -> CloudResponse(CloudResponse.TIMEOUT) // longer than the client's poll timeout
            else -> reply(
                200,
                "&&&START&&&{\"userId\": $USER_ID, \"ssecurity\": \"$SSECURITY\", \"cUserId\": \"cU-abc\", \"passToken\": \"${"pT".repeat(40)}\", " +
                    "\"location\": \"$location\", \"psecurity\": \"x\", \"nonce\": 1234, \"qs\": \"%3Fsid%3Dxiaomiio\", \"code\": 0, \"desc\": \"ok\"}",
                "Set-Cookie" to "passToken=pt1; Domain=account.xiaomi.com; Path=/",
            )
        }
    }

    private fun xiaomiSts(req: CloudRequest, path: String, q: String, pathQuery: String): CloudResponse {
        if (path == "/sts") {
            if (pathQuery != LOCATION.substringAfter("mi.com")) problems += "sts URL changed: $pathQuery"
            if (header(req, "Content-Type") != "application/x-www-form-urlencoded") problems += "sts without the content-type header"
            return reply(
                302, "",
                "Location" to (stsRedirect ?: "/sts2?step=2&x=1%2F2"),
                "Set-Cookie" to "hop1=h1value; Domain=.mi.com; Path=/",
                "Set-Cookie" to "old=EXPIRED; Domain=mi.com; Path=/; Expires=Thu, 01-Dec-1994 16:00:00 GMT",
                "Set-Cookie" to "gone=1; Domain=mi.com; Max-Age=0",
                "Set-Cookie" to "foreign=1; Domain=example.org",
            )
        }
        if (path == "/sts2") {
            if (cookies(req)["hop1"] != "h1value") problems += "sts2: cookie from the first hop missing"
            if (q != "step=2&x=1%2F2") problems += "sts2 query changed: $q"
            return reply(
                200, "ok",
                "Set-Cookie" to "serviceToken=$SERVICE_TOKEN; Domain=.mi.com; Path=/; HttpOnly",
                "Set-Cookie" to "stsOnly=1; Path=/",
                "set-cookie" to "userId=WRONG-FROM-JAR; Domain=.mi.com",
            )
        }
        return reply(404)
    }

    private fun xiaomiApi(req: CloudRequest, host: String, path: String, q: String): CloudResponse {
        val server = if (host == "api.io.mi.com") "cn" else host.substringBefore('.')
        val where = "$server$path"
        apiCalls += where
        when (server) {
            "us" -> return CloudResponse(CloudResponse.NO_CONNECTION) // network trouble: dropped without an answer
            "i2" -> return reply(401, "auth")
            "tw" -> return reply(200, "this is not base64 !!!")
        }
        if (req.method != "POST" || req.body != "") problems += "$where: expected POST with an empty body"
        for ((name, value) in mapOf("User-Agent" to null, "Content-Type" to "application/x-www-form-urlencoded", "x-xiaomi-protocal-flag-cli" to "PROTOCAL-HTTP2", "MIOT-ENCRYPT-ALGORITHM" to "ENCRYPT-RC4")) {
            val got = header(req, name)
            if (got == null || (value != null && got != value)) problems += "$where: header $name=$got"
        }
        if (header(req, "User-Agent")?.contains("APP/com.xiaomi.mihome") != true) problems += "$where: user agent"
        val c = cookies(req)
        val want = mapOf(
            "userId" to USER_ID, "serviceToken" to SERVICE_TOKEN, "yetAnotherServiceToken" to SERVICE_TOKEN, "locale" to "en_GB",
            "timezone" to "GMT+02:00", "is_daylight" to "1", "dst_offset" to "3600000", "channel" to "MI_APP_STORE", "hop1" to "h1value",
        )
        for ((name, value) in want) if (c[name] != value) problems += "$where: cookie $name wrong or missing"
        for (name in listOf("deviceId", "uLocale", "old", "gone", "foreign", "stsOnly", "passToken")) if (name in c) problems += "$where: cookie $name must not be sent here"
        val sent = (header(req, "Cookie") ?: "").split(';').map { it.trim().substringBefore('=') }
        if (sent.size != sent.toSet().size) problems += "$where: a cookie was sent twice: $sent"

        val params = query(q)
        if (params.map { it.first } != listOf("data", "rc4_hash__", "signature", "ssecurity", "_nonce")) {
            problems += "$where: params ${params.map { it.first }}"
            return reply(400)
        }
        val p = params.toMap()
        if (p["ssecurity"] != SSECURITY) problems += "$where: ssecurity"
        val nonceRaw = Base64.getDecoder().decode(p.getValue("_nonce"))
        val minute = ((nonceRaw[8].toLong() and 0xFF) shl 24) or ((nonceRaw[9].toLong() and 0xFF) shl 16) or ((nonceRaw[10].toLong() and 0xFF) shl 8) or (nonceRaw[11].toLong() and 0xFF)
        if (nonceRaw.size != 12 || kotlin.math.abs(minute - System.currentTimeMillis() / 60_000) > 1) problems += "$where: nonce does not carry the current minute"
        val snonce = signedNonce(p.getValue("_nonce"))
        if (p["signature"] != encSignature(path, snonce, listOf("data" to p.getValue("data"), "rc4_hash__" to p.getValue("rc4_hash__")))) problems += "$where: signature"
        val key = Base64.getDecoder().decode(snonce)
        val data = String(rc4(key, Base64.getDecoder().decode(p.getValue("data"))), Charsets.UTF_8)
        val rc4Hash = String(rc4(key, Base64.getDecoder().decode(p.getValue("rc4_hash__"))), Charsets.UTF_8)
        if (rc4Hash != encSignature(path, snonce, listOf("data" to data))) problems += "$where: rc4_hash__"

        val answer: String = when (path) {
            "/app/v2/homeroom/gethome" -> {
                if (data != "{\"fg\": true, \"fetch_share\": true, \"fetch_share_dev\": true, \"limit\": 300, \"app_ver\": 7}") problems += "$where: data $data"
                when (server) {
                    "in" -> "{\"code\": 3, \"message\": \"auth err\"}"
                    "de" -> "{\"code\": 0, \"message\": \"ok\", \"result\": {\"homelist\": [{\"id\": \"1001\", \"name\": \"Zuhause\"}, {\"id\": 1002}], \"has_more\": false}}"
                    "sg" -> "{\"code\": 0, \"message\": \"ok\", \"result\": {\"homelist\": [{\"id\": 5001}], \"has_more\": false}}"
                    "cn" -> "{\"code\": 0, \"message\": \"ok\", \"result\": {\"homelist\": [], \"has_more\": false}}"
                    "ru" -> "{\"code\": 0, \"message\": \"ok\", \"result\": {\"homelist\": null, \"has_more\": false}}"
                    else -> "{\"code\": 0, \"message\": \"ok\", \"result\": {}}"
                }
            }
            "/app/v2/user/get_device_cnt" -> {
                if (data != "{ \"fetch_own\": true, \"fetch_share\": true}") problems += "$where: data $data"
                if (server == "de") "{\"code\": 0, \"result\": {\"own\": {\"count\": 3}, \"share\": {\"share_family\": [{\"home_id\": 2001, \"home_owner\": 777}]}}}"
                else "{\"code\": 0, \"result\": {\"own\": {\"count\": 3}, \"share\": null}}"
            }
            "/app/v2/home/home_device_list" -> {
                val home = Regex("\"home_id\": (\\d+)").find(data)?.groupValues?.get(1) ?: ""
                val owner = if (home == "2001") "777" else USER_ID
                val expected = "{\"home_owner\": $owner,\"home_id\": $home,  \"limit\": 200,  \"get_split_device\": true, \"support_smart_home\": true}"
                if (data != expected) problems += "$where: data $data"
                "{\"code\": 0, \"message\": \"ok\", \"result\": {\"device_info\": ${DEVICES["$server/$home"] ?: "null"}, \"has_more\": false, \"max_did\": \"\"}}"
            }
            else -> {
                problems += "$where: unknown path"
                return reply(404)
            }
        }
        var encrypted = rc4(key, answer.toByteArray(Charsets.UTF_8))
        if (server == "ru") encrypted = encrypted.copyOf(encrypted.size / 2) // connection cut in the middle of the answer
        return reply(200, Base64.getEncoder().encodeToString(encrypted))
    }

    // ---- Dyson ---------------------------------------------------------------------------------

    private fun dyson(req: CloudRequest, path: String, q: String): CloudResponse {
        dysonCalls += "${req.method} $path"
        if (path.contains("iot-credentials")) problems += "Dyson: iot-credentials must never be called"
        if (header(req, "User-Agent") != DYSON_UA) return reply(429, "error code: 1015")
        val query = query(q).toMap()
        if (path == "/v1/provisioningservice/application/Android/version" && req.method == "GET") {
            dysonProvisioned = true
            return reply(200, "\"5.0.21061\"")
        }
        if (!dysonProvisioned) {
            problems += "Dyson $path before provisioning"
            return reply(401)
        }
        if (path.startsWith("/v3/userregistration/email/") && req.method == "POST") {
            if (header(req, "Content-Type") != "application/json") problems += "Dyson $path: content type"
            val payload = MiniJson.obj(MiniJson.parse(req.body.orEmpty()))
            if (payload == null) {
                problems += "Dyson $path: body is not JSON: ${req.body}"
                return reply(400)
            }
            when (path.substringAfterLast('/')) {
                "userstatus" -> {
                    if (query != mapOf("country" to "DE") || payload != mapOf("email" to DYSON_EMAIL)) problems += "Dyson userstatus: $query $payload"
                    return reply(200, "{\"accountStatus\": \"$dysonAccountStatus\", \"authenticationMethod\": \"EMAIL_PWD_2FA\"}")
                }
                "auth" -> {
                    if (query != mapOf("country" to "DE", "culture" to "de-DE") || payload != mapOf("email" to DYSON_EMAIL)) problems += "Dyson auth: $query $payload"
                    return reply(200, "{\"challengeId\": \"$CHALLENGE\"}")
                }
                "verify" -> {
                    if (query != mapOf("country" to "DE", "culture" to "de-DE")) problems += "Dyson verify query: $query"
                    if (payload.keys != setOf("challengeId", "email", "otpCode", "password")) problems += "Dyson verify keys: ${payload.keys.sorted()}"
                    if (payload["challengeId"] != CHALLENGE || payload["email"] != DYSON_EMAIL) problems += "Dyson verify: challenge or email"
                    if (payload["otpCode"] != DYSON_CODE || payload["password"] != DYSON_PASSWORD) return reply(401, "{\"Message\":\"Unable to authenticate user.\"}")
                    return reply(200, "{\"account\": \"f0f0f0f0-0000-4000-8000-000000000001\", \"token\": \"$DYSON_TOKEN\", \"tokenType\": \"Bearer\"}")
                }
            }
        }
        if (path == "/v3/manifest" && req.method == "GET") {
            if (header(req, "Authorization") != "Bearer $DYSON_TOKEN") return reply(401)
            return reply(200, DYSON_MANIFEST)
        }
        problems += "Dyson: unexpected ${req.method} $path"
        return reply(404)
    }

    companion object {
        val SSECURITY: String = Base64.getEncoder().encodeToString(ByteArray(16) { (40 + it).toByte() })
        const val USER_ID = "6400112233"
        val SERVICE_TOKEN = "sT0k/en+with=odd+chars/" + "x".repeat(180) + "=="
        const val LP_URL = "https://c3.lp.account.xiaomi.com/lp/s?t=abc&k=1%2F2"
        const val LOCATION = "https://sts.api.io.mi.com/sts?d=wb_1&ticket=0&sign=a%2Fb%2Bc%3D&_userIdNeedEncrypt=true"
        const val DYSON_UA = "okhttp/4.12.0"
        val DYSON_TOKEN = "DYSON-BEARER-" + "t".repeat(40)
        const val DYSON_EMAIL = "martin+test@example.org"
        const val DYSON_CODE = "123456"
        const val DYSON_PASSWORD = "pä\"ss\\wörd €1"
        const val CHALLENGE = "3b1f0a52-0000-4000-8000-1234567890ab"

        const val TOKEN_1 = "00112233445566778899aabbccddeeff"
        const val TOKEN_2 = "FFEEDDCCBBAA99887766554433221100"
        const val TOKEN_3 = "0123456789abcdef0123456789abcdef"

        fun rc4(key: ByteArray, data: ByteArray): ByteArray {
            val s = IntArray(256) { it }
            var j = 0
            for (i in 0 until 256) {
                j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 255
                val t = s[i]; s[i] = s[j]; s[j] = t
            }
            var i = 0
            j = 0
            val input = ByteArray(1024) + data
            val out = ByteArray(input.size)
            for (k in input.indices) {
                i = (i + 1) and 255
                j = (j + s[i]) and 255
                val t = s[i]; s[i] = s[j]; s[j] = t
                out[k] = (input[k].toInt() xor s[(s[i] + s[j]) and 255]).toByte()
            }
            return out.copyOfRange(1024, out.size)
        }

        fun signedNonce(nonce: String): String = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(SSECURITY) + Base64.getDecoder().decode(nonce)),
        )

        fun encSignature(path: String, snonce: String, params: List<Pair<String, String>>): String {
            val parts = listOf("POST", path.replaceFirst("/app/", "/")) + params.map { "${it.first}=${it.second}" } + snonce
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(parts.joinToString("&").toByteArray()))
        }

        fun sha512b64(s: String): String = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-512").digest(s.toByteArray()))

        val CRED_A = sha512b64("tp09")
        val CRED_B = sha512b64("hp07")
        val CRED_C = sha512b64("vac")

        fun dysonEncrypt(serial: String, credential: String, tail: String = "", padByte: Int? = null): String {
            var plain = "{\"serial\":\"$serial\",\"apPasswordHash\":\"$credential\"}".toByteArray() + tail.toByteArray()
            val pad = 16 - plain.size % 16
            plain += ByteArray(pad) { (padByte ?: pad).toByte() }
            val c = Cipher.getInstance("AES/CBC/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES"), IvParameterSpec(ByteArray(16)))
            return Base64.getEncoder().encodeToString(c.doFinal(plain))
        }

        val DYSON_MANIFEST: String = "[" + listOf(
            "{\"category\": \"ec\", \"connectionCategory\": \"lecAndWifi\", \"model\": \"TP09\", \"name\": \"Schlafzimmer ☃ \\\"Lüfter\\\"\", " +
                "\"serialNumber\": \"Y5D-EU-RFA0001A\", \"type\": \"438\", \"variant\": \"K\", \"connectedConfiguration\": {" +
                "\"firmware\": {\"version\": \"438MPF.00.01.007.0002\", \"autoUpdateEnabled\": true, \"capabilities\": [\"AdvanceOscillationDay1\", \"Scheduling\"]}, " +
                "\"mqtt\": {\"localBrokerCredentials\": \"${dysonEncrypt("Y5D-EU-RFA0001A", CRED_A)}\", \"mqttRootTopicLevel\": \"438E\", \"remoteBrokerType\": \"wss\"}}}",
            // trailing bytes in the old style (backspace), not PKCS#7
            "{\"category\": \"ec\", \"connectionCategory\": \"wifiOnly\", \"model\": \"HP07\", \"name\": null, \"serialNumber\": \"A1B-EU-HP00002B\", \"type\": \"527\", " +
                "\"connectedConfiguration\": {\"firmware\": {\"version\": \"x\"}, " +
                "\"mqtt\": {\"localBrokerCredentials\": \"${dysonEncrypt("A1B-EU-HP00002B", CRED_B, padByte = 8)}\", \"mqttRootTopicLevel\": \"527K\"}}}",
            // more data after the first JSON object
            "{\"category\": \"robot\", \"model\": \"RB03\", \"name\": \"Sauger\", \"serialNumber\": \"R2D-EU-VAC0003C\", \"type\": \"277\", \"variant\": null, " +
                "\"connectedConfiguration\": {\"mqtt\": {\"localBrokerCredentials\": \"${dysonEncrypt("R2D-EU-VAC0003C", CRED_C, tail = "{\"more\":[1,2,{\"x\":\"}\"}]}")}\", \"mqttRootTopicLevel\": \"277\"}}}",
            "{\"category\": \"flrc\", \"connectionCategory\": \"lecOnly\", \"model\": \"V15\", \"name\": \"Akkusauger\", \"serialNumber\": \"V15-EU-LEC0004D\", \"type\": \"X\", \"connectedConfiguration\": null}",
            "{\"category\": \"ec\", \"model\": \"BP02\", \"name\": \"Kaputt\", \"serialNumber\": \"B1G-EU-BAD0005E\", \"type\": \"664\", " +
                "\"connectedConfiguration\": {\"mqtt\": {\"localBrokerCredentials\": \"QUJDREVGR0hJSktMTU5PUA==\", \"mqttRootTopicLevel\": \"664\"}}}",
        ).joinToString(", ") + "]"

        val DEVICES = mapOf(
            "de/1001" to "[" +
                "{\"did\": \"111\", \"token\": \"$TOKEN_1\", \"longitude\": \"0\", \"name\": \"Wohnzimmer Lüfter \\ud83c\\udf2c\", \"model\": \"dmaker.fan.p33\", " +
                "\"localip\": \"192.168.1.50\", \"isOnline\": true, \"extra\": {\"isSetPincode\": 0, \"nested\": {\"model\": \"zhimi.fan.fake\", \"token\": \"x\"}}, " +
                "\"prop\": {\"list\": [1, 2, {\"did\": \"999\"}]}, \"desc\": \"${"j".repeat(6000)}\"}, " +
                "{\"did\": \"112\", \"token\": \"${"aa".repeat(16)}\", \"name\": \"Lampe\", \"model\": \"yeelink.light.color3\", \"localip\": \"192.168.1.51\", \"isOnline\": true}, " +
                "{\"did\": \"113\", \"token\": \"kurz\", \"name\": \"Kaputter Token\", \"model\": \"zhimi.fan.za5\", \"localip\": \"\", \"isOnline\": false}, " +
                "{\"did\": \"blt.3.abc\", \"token\": \"${"bb".repeat(12)}\", \"name\": \"Sensor\", \"model\": \"lumi.sensor_ht\", \"isOnline\": false}]",
            "de/1002" to "[" +
                "{\"did\": \"121\", \"token\": \"$TOKEN_2\", \"name\": \"\", \"model\": \"zhimi.fan.za5\", \"localip\": \"192.168.1.60\", \"isOnline\": false}, " +
                "{\"did\": \"111\", \"token\": \"$TOKEN_1\", \"name\": \"Doppelt\", \"model\": \"dmaker.fan.p33\", \"localip\": \"192.168.1.50\", \"isOnline\": true}]",
            "de/2001" to "[{\"did\": \"131\", \"token\": \"$TOKEN_3\", \"name\": \"Geteilter \\\"Lüfter\\\"\\\\n\", \"model\": \"xiaomi.fan.p70\", \"localip\": \"10.0.0.7\", \"isOnline\": true}]",
            "sg/5001" to "[{\"did\": \"111\", \"token\": \"$TOKEN_1\", \"name\": \"Gleicher in anderer Region\", \"model\": \"dmaker.fan.p33\", \"isOnline\": true}]",
        )
    }
}
