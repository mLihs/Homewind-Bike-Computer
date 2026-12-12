package io.homewind.karoo.light.setup

/**
 * Dyson cloud: e-mail code login and the device list with the local MQTT credentials.
 * Unofficial interface; each user logs in themselves, there is no Homewind server in between.
 *
 * Port of the Homewind firmware's `src/fansetup/FsDyson.*`. The firmware's login and MQTT
 * control were written from the behaviour documented by opendyson and libdyson-rest (no code
 * copied); this port was made from the firmware only. `/v2/authorize/iot-credentials` is never
 * called. The password, the mail code and the bearer token live only in this object's calls,
 * are never logged and are dropped by [wipe].
 *
 * Blocking; one call at a time.
 */
class DysonCloud(
    private val http: CloudHttp,
    /** Country of the Dyson account, two capital letters. */
    private val country: String = "DE",
    /** Language-country, e.g. "de-DE". */
    private val culture: String = "de-DE",
) {
    enum class Support { OK, EXPERIMENTAL, UNSUPPORTED, NO_MQTT, DECRYPT_FAILED }

    /** One device of the account. [credential]: the local MQTT password; shown nowhere. */
    data class Device(
        val name: String,
        val model: String,
        val serial: String,
        val type: String,
        /** The type that goes into the MQTT topic (`mqttRootTopicLevel`). */
        val mqttType: String,
        val credential: String,
        val support: Support,
    ) {
        /** A fan Homewind can drive. */
        val usable: Boolean get() = support == Support.OK || support == Support.EXPERIMENTAL

        override fun toString(): String = "Device(name=$name, model=$model, serial=$serial, type=$type, mqttType=$mqttType, support=$support)"
    }

    /** [status]: HTTP status of the failing step, 200 on success, 0 for other failures. */
    class Step(val status: Int, val error: String?) {
        val ok: Boolean get() = status == 200
    }

    var timeoutMs = 15_000

    /** Set to end [requestCode] early. */
    @Volatile var stopRequested = false

    private var provisioned = false
    private var challengeId = ""
    private var token = ""

    val loggedIn: Boolean get() = token.isNotEmpty()

    fun wipe() {
        token = ""
        challengeId = ""
    }

    private fun call(method: String, path: String, query: String, jsonBody: String?, bearer: Boolean): CloudResponse {
        val base = if (country == "CN") "https://appapi.cp.dyson.cn" else "https://appapi.cp.dyson.com"
        val headers = mutableListOf("User-Agent" to USER_AGENT, "Accept" to "*/*", "Accept-Encoding" to "identity")
        if (bearer) headers += "Authorization" to "Bearer $token"
        if (jsonBody != null) headers += "Content-Type" to "application/json"
        return http.perform(CloudRequest(method = method, url = base + path + query, headers = headers, body = jsonBody, timeoutMs = timeoutMs))
    }

    private fun describe(step: String, status: Int): String = buildString {
        append("Dyson ").append(step).append(": ")
        append(
            when (status) {
                CloudResponse.NO_CONNECTION, CloudResponse.REFUSED -> "no connection"
                CloudResponse.TIMEOUT -> "no answer"
                else -> "HTTP $status"
            },
        )
        if (status == 429) append(" (too many attempts or user agent blocked)")
        if (status == 401) append(" (code or password wrong)")
    }

    private fun field(res: CloudResponse, key: String, max: Int): String? =
        MiniJson.text(MiniJson.obj(MiniJson.parse(res.text))?.get(key))?.takeIf { it.isNotEmpty() && it.length < max }

    /** Asks Dyson to mail the login code to [email]. */
    fun requestCode(email: String): Step {
        wipe()
        if (!provisioned) {
            val res = call("GET", "/v1/provisioningservice/application/Android/version", "", null, false)
            if (res.status != 200) return Step(res.status, describe("provisioning", res.status))
            provisioned = true
        }
        if (stopRequested) return Step(0, "Cancelled")
        val body = "{\"email\":\"${SetupCrypto.jsonEscape(email)}\"}"
        val status = call("POST", "/v3/userregistration/email/userstatus", "?country=${SetupCrypto.urlEncode(country)}", body, false)
        if (status.status != 200) return Step(status.status, describe("account status", status.status))
        val account = field(status, "accountStatus", 32).orEmpty()
        if (account != "ACTIVE") return Step(0, "Dyson: account not active ($account)")
        if (stopRequested) return Step(0, "Cancelled")
        val auth = call(
            "POST", "/v3/userregistration/email/auth",
            "?country=${SetupCrypto.urlEncode(country)}&culture=${SetupCrypto.urlEncode(culture)}", body, false,
        )
        if (auth.status != 200) return Step(auth.status, describe("request code", auth.status))
        challengeId = field(auth, "challengeId", 128) ?: return Step(0, "Dyson: answer without challengeId")
        return Step(200, null)
    }

    /** Logs in with the mailed [code] and the account [password]. */
    fun verify(email: String, code: String, password: String): Step {
        if (challengeId.isEmpty()) return Step(0, "Dyson: request a code first")
        val body = "{\"challengeId\":\"${SetupCrypto.jsonEscape(challengeId)}\",\"email\":\"${SetupCrypto.jsonEscape(email)}\"," +
            "\"otpCode\":\"${SetupCrypto.jsonEscape(code)}\",\"password\":\"${SetupCrypto.jsonEscape(password)}\"}"
        val res = call(
            "POST", "/v3/userregistration/email/verify",
            "?country=${SetupCrypto.urlEncode(country)}&culture=${SetupCrypto.urlEncode(culture)}", body, false,
        )
        if (res.status != 200) return Step(res.status, describe("login", res.status))
        token = field(res, "token", 2048) ?: return Step(0, "Dyson: answer without token")
        return Step(200, null)
    }

    /** The devices of the account, at most [MAX_DEVICES]. */
    fun manifest(): Pair<Step, List<Device>> {
        if (token.isEmpty()) return Step(0, "Dyson: not logged in") to emptyList()
        val res = call("GET", "/v3/manifest", "", null, true)
        if (res.status != 200) return Step(res.status, describe("device list", res.status)) to emptyList()
        val list = MiniJson.list(MiniJson.parse(res.text)) ?: return Step(0, "Dyson device list: answer unreadable") to emptyList()
        val out = ArrayList<Device>()
        for (item in list) {
            val o = MiniJson.obj(item) ?: continue
            // Strings only, as in the firmware: a null name gets the default below.
            fun str(v: Any?, max: Int) = (v as? String).orEmpty().take(max)
            val serial = str(o["serialNumber"], 23)
            if (serial.isEmpty()) continue // nothing to address the device by
            val mqtt = MiniJson.obj(MiniJson.path(o, "connectedConfiguration", "mqtt"))
            val mqttType = str(mqtt?.get("mqttRootTopicLevel"), 7)
            val encrypted = (mqtt?.get("localBrokerCredentials") as? String).orEmpty()
            var support = support(mqttType)
            var credential = ""
            if (encrypted.isEmpty()) {
                support = Support.NO_MQTT
            } else {
                val c = if (encrypted.length < 512) decryptCredential(encrypted) else null
                if (c == null) support = Support.DECRYPT_FAILED else credential = c
            }
            if (out.size < MAX_DEVICES) {
                out += Device(
                    name = str(o["name"], 63).ifEmpty { "Dyson $serial" },
                    model = str(o["model"], 15),
                    serial = serial,
                    type = str(o["type"], 7),
                    mqttType = mqttType,
                    credential = credential,
                    support = support,
                )
            }
        }
        return Step(200, null) to out
    }

    companion object {
        const val MAX_DEVICES = 10
        const val USER_AGENT = "okhttp/4.12.0"

        /**
         * Which product types Homewind's commands fit. 438, 527, 358 switch with `fpwr`; 520 is
         * untested; the Link models (475, 455, 469) switch with `fmod`, which Homewind does not send.
         */
        fun support(mqttType: String): Support = when {
            mqttType.isEmpty() -> Support.NO_MQTT
            mqttType.startsWith("438") || mqttType.startsWith("527") || mqttType.startsWith("358") -> Support.OK
            mqttType.startsWith("520") -> Support.EXPERIMENTAL
            else -> Support.UNSUPPORTED
        }

        /**
         * `localBrokerCredentials` (base64) to the local MQTT password (`apPasswordHash`):
         * AES-256-CBC with the fixed key 1..32 and a zero IV. Tolerates any padding and data
         * after the JSON object. Null when it cannot be read.
         */
        fun decryptCredential(encryptedB64: String): String? {
            val enc = SetupCrypto.b64decode(encryptedB64) ?: return null
            if (enc.isEmpty() || enc.size % 16 != 0 || enc.size > 384) return null
            val key = ByteArray(32) { (it + 1).toByte() }
            val plain = SetupCrypto.aes256cbcDecrypt(key, ByteArray(16), enc) ?: return null
            // The first JSON object is what counts; padding bytes or more data behind it are ignored.
            val json = MiniJson.obj(MiniJson.parse(String(plain, Charsets.ISO_8859_1))) ?: return null
            val hash = json["apPasswordHash"] as? String ?: return null
            return hash.takeIf { it.isNotEmpty() && it.length < 96 }
        }
    }
}
