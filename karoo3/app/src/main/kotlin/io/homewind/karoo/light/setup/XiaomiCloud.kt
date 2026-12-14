package io.homewind.karoo.light.setup

import io.homewind.karoo.light.fan.miio.XiaomiCatalog
import java.security.SecureRandom

/** Signature helpers of the Xiaomi cloud API; public for the known-answer tests. */
object XiaomiSign {
    /** base64(SHA-256(ssecurity + nonce)), both given as base64. Empty when an input is not base64. */
    fun signedNonce(ssecurityB64: String, nonceB64: String): String {
        val a = SetupCrypto.b64decode(ssecurityB64) ?: return ""
        val b = SetupCrypto.b64decode(nonceB64) ?: return ""
        return SetupCrypto.b64encode(SetupCrypto.sha256(a + b))
    }

    /** base64(SHA-1("METHOD&path&name=value&…&signedNonce")). */
    fun signature(method: String, path: String, signedNonce: String, params: List<Pair<String, String>>): String {
        val s = buildString {
            append(method).append('&').append(path)
            for ((k, v) in params) append('&').append(k).append('=').append(v)
            append('&').append(signedNonce)
        }
        return SetupCrypto.b64encode(SetupCrypto.sha1(s.toByteArray(Charsets.UTF_8)))
    }

    private fun cipher(signedNonceB64: String): SetupCrypto.Rc4 =
        SetupCrypto.Rc4(SetupCrypto.b64decode(signedNonceB64) ?: ByteArray(0)).also { it.skip(1024) }

    /** RC4 with the signed nonce as key and the first 1024 key-stream bytes dropped; base64 out. */
    fun rc4(signedNonceB64: String, plain: String): String =
        SetupCrypto.b64encode(cipher(signedNonceB64).process(plain.toByteArray(Charsets.UTF_8)))

    /** An API answer: base64 text → RC4 → text. Null when the body is not base64. */
    fun decode(signedNonceB64: String, bodyB64: String): String? {
        val raw = SetupCrypto.b64decode(bodyB64) ?: return null
        return String(cipher(signedNonceB64).process(raw), Charsets.UTF_8)
    }
}

/**
 * Xiaomi cloud: QR login and fan list. The Karoo shows the QR code of the login URL, the user
 * scans it with Mi Home, the app long-polls until the login arrives, then reads the fans of the
 * account with their miIO tokens. Unofficial interface; each user logs in themselves, there is
 * no Homewind server in between.
 *
 * Port of the Homewind firmware's `src/fansetup/FsXiaomi.*` (which follows `xiaomi_cloud.py` of
 * the Xiaomi-cloud-tokens-extractor, MIT, see THIRD_PARTY_NOTICES). Secrets (`ssecurity`,
 * `serviceToken`, cookies) live only in this object, are never logged and are dropped by [wipe].
 *
 * Blocking; one call at a time.
 */
class XiaomiCloud(
    private val http: CloudHttp,
    private val random: SecureRandom = SecureRandom(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    data class Qr(val qrImageUrl: String, val loginUrl: String, val timeoutS: Int)

    /** One fan of the account. [token]: 32 hex, lower case; shown nowhere. */
    data class Fan(val did: String, val name: String, val model: String, val token: String, val ip: String, val server: String, val online: Boolean) {
        override fun toString(): String = "Fan(did=$did, name=$name, model=$model, ip=$ip, server=$server, online=$online)"
    }

    enum class Poll { PENDING, DONE, FAILED }

    enum class Region { OK, REFUSED, NETWORK }

    class RegionResult(val result: Region, val devicesSeen: Int, val error: String?)

    var pollTimeoutMs = 10_000
    var apiTimeoutMs = 12_000

    /** Set to end [fetchServiceToken] and [fansOnServer] early; fans found so far stay. */
    @Volatile var stopRequested = false

    private val jar = CookieJar()
    private val agent: String = run {
        // Same shape as the Mi Home app agent the reference sends.
        val r = ByteArray(31).also { random.nextBytes(it) }
        buildString {
            for (k in 0 until 18) append('a' + (r[13 + k].toInt() and 0xFF) % 26)
            append('-')
            for (k in 0 until 13) append('A' + (r[k].toInt() and 0xFF) % 5)
            append(" APP/com.xiaomi.mihome APPV/10.5.201")
        }
    }
    private var lpUrl = ""
    private var location = ""
    private var userId = ""
    private var ssecurity = ""
    private var serviceToken = ""

    val loggedIn: Boolean get() = serviceToken.isNotEmpty() && ssecurity.isNotEmpty() && userId.isNotEmpty()

    /** Drops every secret of the session. */
    fun wipe() {
        lpUrl = ""
        location = ""
        userId = ""
        ssecurity = ""
        serviceToken = ""
        jar.clear()
    }

    private fun parseLogin(body: String): Map<String, Any?>? {
        // Login answers start with "&&&START&&&" and are small.
        val text = body.removePrefix("&&&START&&&")
        if (text.length > MAX_LOGIN_BODY) return null
        return MiniJson.obj(MiniJson.parse(text))
    }

    private fun collectCookies(host: String, response: CloudResponse) {
        response.headers("Set-Cookie").forEach { jar.setFromHeader(host, it) }
    }

    private fun httpError(step: String, status: Int): String =
        "Xiaomi $step: " + if (status < 0) "no connection" else "HTTP $status"

    /**
     * Xiaomi's own QR image for [qr] (PNG/JPEG bytes), as the firmware shows it in the browser.
     * Mi Home on Android may refuse a code drawn from `loginUrl` alone; the image is what Xiaomi
     * intends to be scanned. Null if it cannot be loaded; the caller then draws the code itself.
     */
    fun qrImage(qr: Qr): ByteArray? {
        if (!CloudUrl.isHttps(qr.qrImageUrl)) return null
        val res = http.perform(CloudRequest(url = qr.qrImageUrl, headers = listOf("User-Agent" to LOGIN_AGENT)))
        if (res.status != 200 || res.body.isEmpty() || res.body.size > QR_IMAGE_MAX) return null
        return res.body
    }

    /** Asks Xiaomi for a login QR code. Failure carries a message for the user. */
    fun start(): Result<Qr> {
        wipe()
        val url = "https://account.xiaomi.com/longPolling/loginUrl?_qrsize=480&qs=" +
            SetupCrypto.urlEncode("%3Fsid%3Dxiaomiio%26_json%3Dtrue") +
            "&callback=" + SetupCrypto.urlEncode("https://sts.api.io.mi.com/sts") +
            "&_hasLogo=false&sid=xiaomiio&serviceParam=&_locale=en_GB&_dc=" + nowMillis()
        val res = http.perform(CloudRequest(url = url, headers = listOf("User-Agent" to LOGIN_AGENT, "Accept-Encoding" to "identity")))
        if (res.status != 200) return Result.failure(CloudException(httpError("loginUrl", res.status)))
        collectCookies("account.xiaomi.com", res)
        val login = parseLogin(res.text)
        val qr = MiniJson.text(login?.get("qr")).orEmpty()
        val lp = MiniJson.text(login?.get("lp")).orEmpty()
        val loginUrl = MiniJson.text(login?.get("loginUrl")).orEmpty()
        if (login == null || !CloudUrl.isHttps(qr) || !CloudUrl.isHttps(lp) || loginUrl.isEmpty() ||
            qr.length >= URL_MAX || lp.length >= LP_MAX || loginUrl.length >= URL_MAX
        ) {
            return Result.failure(CloudException("Xiaomi loginUrl: answer without a usable QR code"))
        }
        var timeout = MiniJson.text(login["timeout"])?.toIntOrNull() ?: 120
        if (timeout <= 0 || timeout > 600) timeout = 120
        lpUrl = lp
        return Result.success(Qr(qr, loginUrl, timeout))
    }

    /** One long-poll request (about [pollTimeoutMs]). Call until it is not PENDING or the QR code timed out. */
    fun pollLogin(): Pair<Poll, String?> {
        val host = CloudUrl.host(lpUrl) ?: return Poll.FAILED to "no login started"
        val headers = mutableListOf("User-Agent" to LOGIN_AGENT, "Accept-Encoding" to "identity")
        jar.headerFor(host).takeIf { it.isNotEmpty() }?.let { headers += "Cookie" to it }
        val res = http.perform(CloudRequest(url = lpUrl, headers = headers, timeoutMs = pollTimeoutMs))
        if (res.status == CloudResponse.TIMEOUT) return Poll.PENDING to null // not scanned yet
        if (res.status == CloudResponse.NO_CONNECTION || res.status == CloudResponse.REFUSED) return Poll.FAILED to "Xiaomi long poll: no connection"
        if (res.status != 200) return Poll.PENDING to null // the reference keeps polling on any other status
        collectCookies(host, res)
        val body = res.text
        if (body.removePrefix("&&&START&&&").length > MAX_LOGIN_BODY) return Poll.FAILED to "Xiaomi long poll: answer too long"
        // Headers came, the body did not (or not all of it): Xiaomi is still waiting for the scan.
        val login = parseLogin(body) ?: return Poll.PENDING to null
        val user = MiniJson.text(login["userId"]).orEmpty()
        val sec = MiniJson.text(login["ssecurity"]).orEmpty()
        val loc = MiniJson.text(login["location"]).orEmpty()
        val ok = user.length in 1..20 && user.all { it in '0'..'9' } && sec.isNotEmpty() && sec.length < 128 &&
            CloudUrl.isHttps(loc) && loc.length < LOCATION_MAX
        if (!ok) {
            val code = MiniJson.text(login["code"]).orEmpty()
            return Poll.FAILED to "Xiaomi long poll: answer incomplete" + if (code.isNotEmpty()) " (code $code)" else ""
        }
        userId = user
        ssecurity = sec
        location = loc
        return Poll.DONE to null
    }

    /** Follows the redirects after the login by hand and keeps the `serviceToken` cookie. Null = ok, else the error. */
    fun fetchServiceToken(): String? {
        var url = location
        repeat(MAX_HOPS) {
            if (stopRequested) return "Cancelled"
            val host = CloudUrl.host(url)
            if (!CloudUrl.isHttps(url) || host == null) return "Xiaomi serviceToken: unusable address"
            val headers = mutableListOf(
                "User-Agent" to LOGIN_AGENT, "Accept-Encoding" to "identity", "Content-Type" to "application/x-www-form-urlencoded",
            )
            jar.headerFor(host).takeIf { it.isNotEmpty() }?.let { headers += "Cookie" to it }
            val res = http.perform(CloudRequest(url = url, headers = headers))
            if (res.status >= 0) collectCookies(host, res)
            val next = res.header("Location")
            if (res.status in 300..399 && !next.isNullOrEmpty()) {
                url = CloudUrl.resolve(url, next)
                if (url.length >= LOCATION_MAX) return "Xiaomi serviceToken: too many redirects"
                return@repeat
            }
            if (res.status != 200) return httpError("serviceToken", res.status)
            val token = jar.get("serviceToken")
            if (token.isNullOrEmpty()) return "Xiaomi serviceToken: cookie missing"
            serviceToken = token
            location = ""
            return null
        }
        return "Xiaomi serviceToken: too many redirects"
    }

    private class ApiResult(val status: Int, val json: Any?, val code: String, val message: String)

    private fun apiCall(server: String, path: String, dataJson: String): ApiResult {
        val host = (if (server != "cn") "$server." else "") + "api.io.mi.com"
        // Nonce: 8 random bytes and the minutes since 1970, big-endian.
        val nonceRaw = ByteArray(12)
        random.nextBytes(nonceRaw)
        val minutes = (nowMillis() / 60_000L).toInt()
        nonceRaw[8] = (minutes ushr 24).toByte()
        nonceRaw[9] = (minutes ushr 16).toByte()
        nonceRaw[10] = (minutes ushr 8).toByte()
        nonceRaw[11] = minutes.toByte()
        val nonce = SetupCrypto.b64encode(nonceRaw)
        val signedNonce = XiaomiSign.signedNonce(ssecurity, nonce)

        // The signature covers the path without "/app".
        val hash = XiaomiSign.signature("POST", path, signedNonce, listOf("data" to dataJson))
        val data = XiaomiSign.rc4(signedNonce, dataJson)
        val sig = XiaomiSign.rc4(signedNonce, hash)
        val signature = XiaomiSign.signature("POST", path, signedNonce, listOf("data" to data, "rc4_hash__" to sig))

        val url = "https://$host/app$path?data=${SetupCrypto.urlEncode(data)}&rc4_hash__=${SetupCrypto.urlEncode(sig)}" +
            "&signature=${SetupCrypto.urlEncode(signature)}&ssecurity=${SetupCrypto.urlEncode(ssecurity)}&_nonce=${SetupCrypto.urlEncode(nonce)}"
        val cookie = jar.headerFor(
            host,
            listOf(
                "userId" to userId, "yetAnotherServiceToken" to serviceToken, "serviceToken" to serviceToken, "locale" to "en_GB",
                "timezone" to "GMT+02:00", "is_daylight" to "1", "dst_offset" to "3600000", "channel" to "MI_APP_STORE",
            ),
        )
        val res = http.perform(
            CloudRequest(
                method = "POST", url = url, timeoutMs = apiTimeoutMs,
                body = "", // empty body, everything travels in the query as in the reference
                headers = listOf(
                    "Accept-Encoding" to "identity", "User-Agent" to agent, "Content-Type" to "application/x-www-form-urlencoded",
                    "x-xiaomi-protocal-flag-cli" to "PROTOCAL-HTTP2", "MIOT-ENCRYPT-ALGORITHM" to "ENCRYPT-RC4", "Cookie" to cookie,
                ),
            ),
        )
        if (res.status != 200) return ApiResult(res.status, null, "", "")
        collectCookies(host, res)
        val text = XiaomiSign.decode(signedNonce, res.text) ?: return ApiResult(CloudResponse.UNREADABLE, null, "", "")
        val json = MiniJson.obj(MiniJson.parse(text)) ?: return ApiResult(CloudResponse.UNREADABLE, null, "", "")
        return ApiResult(200, json, MiniJson.text(json["code"]).orEmpty(), MiniJson.text(json["message"]).orEmpty().take(120))
    }

    private fun digits(s: String?): Boolean = s != null && s.length in 1..20 && s.all { it in '0'..'9' }

    /**
     * Adds the supported fans of one region to [out] (at most [MAX_FANS]; the same fan in another
     * home or region is added once). [RegionResult.devicesSeen] counts every device in the answers.
     */
    fun fansOnServer(server: String, out: MutableList<Fan>): RegionResult {
        if (!loggedIn) return RegionResult(Region.REFUSED, 0, "not logged in")
        var error: String? = null
        var seen = 0
        val homes = ArrayList<Pair<String, String>>() // id, owner

        val home = apiCall(server, "/v2/homeroom/gethome", "{\"fg\": true, \"fetch_share\": true, \"fetch_share_dev\": true, \"limit\": 300, \"app_ver\": 7}")
        if (home.status == CloudResponse.UNREADABLE) return RegionResult(Region.NETWORK, 0, "$server: answer unreadable")
        if (home.status < 0) return RegionResult(Region.NETWORK, 0, "$server: no connection")
        if (home.status != 200) return RegionResult(Region.REFUSED, 0, "$server: HTTP ${home.status}")
        if (home.code.isNotEmpty() && home.code != "0") error = "$server: Xiaomi reports code ${home.code} ${home.message}"
        MiniJson.list(MiniJson.path(home.json, "result", "homelist"))?.forEach { h ->
            val id = MiniJson.text(MiniJson.obj(h)?.get("id"))
            if (homes.size < MAX_HOMES && digits(id) && digits(userId)) homes += id!! to userId
        }

        // Shared homes. A failure here is not fatal, the reference treats it the same way.
        if (stopRequested) return RegionResult(Region.OK, seen, error)
        val shared = apiCall(server, "/v2/user/get_device_cnt", "{ \"fetch_own\": true, \"fetch_share\": true}")
        MiniJson.list(MiniJson.path(shared.json, "result", "share", "share_family"))?.forEach { h ->
            val o = MiniJson.obj(h)
            val id = MiniJson.text(o?.get("home_id"))
            val owner = MiniJson.text(o?.get("home_owner"))
            if (homes.size < MAX_HOMES && digits(id) && digits(owner)) homes += id!! to owner!!
        }

        for ((id, owner) in homes) {
            if (stopRequested) break
            val devices = apiCall(server, "/v2/home/home_device_list", "{\"home_owner\": $owner,\"home_id\": $id,  \"limit\": 200,  \"get_split_device\": true, \"support_smart_home\": true}")
            MiniJson.list(MiniJson.path(devices.json, "result", "device_info"))?.forEach { d ->
                val o = MiniJson.obj(d) ?: return@forEach
                seen++
                val model = MiniJson.text(o["model"]).orEmpty().take(39)
                val token = MiniJson.text(o["token"]).orEmpty()
                if (!XiaomiCatalog.supported(model) || !XiaomiCatalog.tokenValid(token)) return@forEach
                val did = MiniJson.text(o["did"]).orEmpty().take(23)
                val lower = token.lowercase()
                // Same fan, other home or region.
                if (out.any { if (did.isNotEmpty()) it.did == did else it.token == lower }) return@forEach
                if (out.size >= MAX_FANS) return@forEach
                out += Fan(
                    did = did,
                    name = MiniJson.text(o["name"]).orEmpty().take(63).ifEmpty { model },
                    model = model,
                    token = lower,
                    ip = MiniJson.text(o["localip"]).orEmpty().take(15),
                    server = server,
                    online = o["isOnline"] == true,
                )
            }
        }
        return RegionResult(Region.OK, seen, error)
    }

    companion object {
        /** Upper bound for Xiaomi's QR image (480 px PNG is a few KB). */
        const val QR_IMAGE_MAX = 512 * 1024
        /** Regions, Europe first. */
        val SERVERS = listOf("de", "i2", "us", "sg", "ru", "in", "tw", "cn")

        const val MAX_FANS = 20
        private const val MAX_HOMES = 16
        private const val MAX_HOPS = 6
        private const val MAX_LOGIN_BODY = 8192
        private const val URL_MAX = 512
        private const val LP_MAX = 1024
        private const val LOCATION_MAX = 2048

        /** The reference's QR login runs with the plain requests agent; only the API calls use the Mi Home one. */
        private const val LOGIN_AGENT = "python-requests/2.32.3"
    }
}

/** A cloud step failed; the message is for the user and carries no secret. */
class CloudException(message: String) : Exception(message)
