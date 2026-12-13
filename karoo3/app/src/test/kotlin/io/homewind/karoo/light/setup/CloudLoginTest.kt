package io.homewind.karoo.light.setup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cloud logins against the reference: the known-answer vectors of the firmware's
 * `FsSelfTest.cpp` and the flows of `tools/fan_setup_host/test_fansetup.py` on [FakeCloud].
 */
class CloudLoginTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    // ---- FsSelfTest vectors ----------------------------------------------------------------------

    @Test
    fun hashesRc4Base64() {
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", hex(SetupCrypto.sha1("abc".toByteArray())))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex(SetupCrypto.sha256("abc".toByteArray())))
        assertEquals("bbf316e8d940af0ad3", hex(SetupCrypto.Rc4("Key".toByteArray()).process("Plaintext".toByteArray())))
        assertEquals("Zm9vYmFy", SetupCrypto.b64encode("foobar".toByteArray()))
        assertEquals("Zm8=", SetupCrypto.b64encode("fo".toByteArray()))
        assertArrayEquals("fooba".toByteArray(), SetupCrypto.b64decode("Zm9v\nYmE="))
        assertArrayEquals("fooba".toByteArray(), SetupCrypto.b64decode("Zm9vYmE")) // padding optional
        assertNull(SetupCrypto.b64decode("Zm9v*YmE="))
        assertNull(SetupCrypto.b64decode("Zm8=Zm8="))
    }

    @Test
    fun xiaomiSignatureVectors() {
        val signedNonce = XiaomiSign.signedNonce("AAECAwQFBgcICQoLDA0ODw==", "ZGVmZ2hpamtsbW5v")
        assertEquals("+JfC+ScjV+jXa9PgCRtBpAfTWAAwPFTV0LabBt47GcA=", signedNonce)
        val data = "{\"fg\": true, \"fetch_share\": true, \"fetch_share_dev\": true, \"limit\": 300, \"app_ver\": 7}"
        val hash = XiaomiSign.signature("POST", "/v2/homeroom/gethome", signedNonce, listOf("data" to data))
        val encData = XiaomiSign.rc4(signedNonce, data)
        val encHash = XiaomiSign.rc4(signedNonce, hash)
        assertEquals("cBCLsMSd1TFFVDZ6EfccWKjt/tYBXTO5NFDcZ9/bPyRAlXCNBxHGyTF7ogRnoI7JFh+t6NKVB7fIV0/FUMof2ABEmd4BsajhF9Z6ai9/jVWX6bZLdi8=", encData)
        assertEquals("ZUXdtoHkrCIcSh4mYb4DDO663tk7XDT9JBaBeg==", encHash)
        assertEquals("t4cmpnUQATf3dA6DtVHX7Nuu3HQ=", XiaomiSign.signature("POST", "/v2/homeroom/gethome", signedNonce, listOf("data" to encData, "rc4_hash__" to encHash)))
        assertEquals(data, XiaomiSign.decode(signedNonce, encData))
        assertEquals("", XiaomiSign.signedNonce("not base64 !", "ZGVmZ2hpamtsbW5v"))
    }

    @Test
    fun dysonCredentialVector() {
        val expected = "A".repeat(86) + "=="
        assertEquals(
            expected,
            DysonCloud.decryptCredential(
                "FC6t0oi56dNa/s4Vn/TDUTZ8Uc8BU+KXNOtPfXs+JaGzeizgpF2XwG3/PMjWz51PbG1yQB2e/C3LQ6jqFrwf8xNgnrdT7gkgIx" +
                    "mknCeSt0BU90+/I8pf2soGVlXaMfhOyjoSYNnwqsAVVQgIMtALsNxrefWuruVrWGBQE0UD5eLhROg67nuLCCQaY1OZFGIr",
            ),
        )
        assertNull(DysonCloud.decryptCredential("QUJDREVGR0hJSktMTU5PUA==")) // one block of garbage
        assertNull(DysonCloud.decryptCredential("QUJD")) // not a multiple of 16
        assertNull(DysonCloud.decryptCredential("***"))
    }

    // ---- Helpers ---------------------------------------------------------------------------------

    @Test
    fun urlsAndEscaping() {
        assertEquals("a%2Fb%2Bc%3D%20%C3%A4-_.~", SetupCrypto.urlEncode("a/b+c= ä-_.~"))
        assertEquals("p\\\"a\\\\b\\u000a", SetupCrypto.jsonEscape("p\"a\\b\n"))
        assertEquals("sts.api.io.mi.com", CloudUrl.host("https://STS.api.io.mi.com:443/sts?x=1"))
        assertEquals("a.b", CloudUrl.host("https://a.b"))
        assertNull(CloudUrl.host("https://user@evil.example/"))
        assertNull(CloudUrl.host("/path?next=https://x.y/"))
        assertTrue(CloudUrl.isHttps("https://account.xiaomi.com/x"))
        assertFalse(CloudUrl.isHttps("http://account.xiaomi.com/x"))
        val base = "https://sts.api.io.mi.com/a/b?q=1"
        assertEquals("https://sts.api.io.mi.com/sts2?step=2", CloudUrl.resolve(base, "/sts2?step=2"))
        assertEquals("https://other.mi.com/x", CloudUrl.resolve(base, "https://other.mi.com/x#frag"))
        assertEquals("https://cdn.mi.com/y", CloudUrl.resolve(base, "//cdn.mi.com/y"))
        assertEquals("https://sts.api.io.mi.com/a/c", CloudUrl.resolve(base, "c"))
        assertEquals("https://sts.api.io.mi.com/a/b?z=2", CloudUrl.resolve(base, "?z=2"))
        assertEquals("https://sts.api.io.mi.com/a?next=https://x.y/", CloudUrl.resolve(base, "/a?next=https://x.y/"))
    }

    @Test
    fun cookieJarRules() {
        val jar = CookieJar()
        jar.setFromHeader("sts.api.io.mi.com", "hop1=h1value; Domain=.mi.com; Path=/")
        jar.setFromHeader("sts.api.io.mi.com", "old=EXPIRED; Domain=mi.com; Path=/; Expires=Thu, 01-Dec-1994 16:00:00 GMT")
        jar.setFromHeader("sts.api.io.mi.com", "gone=1; Domain=mi.com; Max-Age=0")
        jar.setFromHeader("sts.api.io.mi.com", "foreign=1; Domain=example.org") // not its own domain
        jar.setFromHeader("sts.api.io.mi.com", "tld=1; Domain=com") // bare TLD
        jar.setFromHeader("sts.api.io.mi.com", "stsOnly=1; Path=/") // host only
        jar.setFromHeader("account.xiaomi.com", "uLocale=en_GB; Domain=.xiaomi.com")
        assertEquals(3, jar.size)
        assertEquals("hop1=h1value", jar.headerFor("de.api.io.mi.com"))
        assertEquals("hop1=h1value; stsOnly=1", jar.headerFor("STS.api.io.mi.com"))
        assertEquals("uLocale=en_GB", jar.headerFor("c3.lp.account.xiaomi.com"))
        assertEquals("", jar.headerFor("notmi.com"))
        // Extra cookies win on equal names and come last.
        assertEquals("userId=1; x=2", jar.headerFor("example.org", listOf("userId" to "1", "x" to "2")))
        jar.setFromHeader("sts.api.io.mi.com", "userId=WRONG; Domain=.mi.com")
        assertEquals("hop1=h1value; userId=1", jar.headerFor("de.api.io.mi.com", listOf("userId" to "1")))
        // Same name, domain and scope: replaced; then deleted by Max-Age=0.
        jar.setFromHeader("sts.api.io.mi.com", "hop1=second; Domain=mi.com")
        assertEquals("second", jar.get("hop1"))
        jar.setFromHeader("sts.api.io.mi.com", "hop1=x; Domain=mi.com; Max-Age=0")
        assertNull(jar.get("hop1"))
        jar.clear()
        assertEquals(0, jar.size)
    }

    @Test
    fun jsonReader() {
        val v = MiniJson.parse(" {\"a\": [1, 2.5e3, {\"x\": \"}\\\"\\u00e4\"}], \"b\": true, \"c\": null, \"n\": -7} trailing")
        assertEquals("1", MiniJson.text(MiniJson.list(MiniJson.path(v, "a"))!![0]))
        assertEquals("2.5e3", MiniJson.text(MiniJson.list(MiniJson.path(v, "a"))!![1]))
        assertEquals("}\"ä", MiniJson.path(MiniJson.list(MiniJson.path(v, "a"))!![2], "x"))
        assertEquals(true, MiniJson.path(v, "b"))
        assertEquals("-7", MiniJson.text(MiniJson.path(v, "n")))
        assertNull(MiniJson.path(v, "c"))
        assertNull(MiniJson.path(v, "a", "x"))
        assertFalse(MiniJson.valid("{\"a\": "))
        assertFalse(MiniJson.valid(""))
        assertFalse(MiniJson.valid("[".repeat(500)))
        assertTrue(MiniJson.valid("null"))
        assertEquals("\uD83C\uDF2C", MiniJson.parse("\"\\ud83c\\udf2c\""))
    }

    // ---- Xiaomi flow -------------------------------------------------------------------------------

    private fun xiaomiLogin(cloud: FakeCloud): Pair<XiaomiCloud, Int> {
        val x = XiaomiCloud(cloud)
        val qr = x.start().getOrThrow()
        assertTrue(qr.qrImageUrl.startsWith("https://account.xiaomi.com/longPolling/qr?"))
        assertTrue(qr.loginUrl.startsWith("https://account.xiaomi.com/longPolling/login?"))
        assertEquals(30, qr.timeoutS)
        var polls = 0
        while (true) {
            polls++
            val (r, err) = x.pollLogin()
            if (r == XiaomiCloud.Poll.PENDING) continue
            assertEquals(err, XiaomiCloud.Poll.DONE, r)
            break
        }
        assertNull(x.fetchServiceToken())
        assertTrue(x.loggedIn)
        return x to polls
    }

    @Test
    fun xiaomiQrLoginAndFanList() {
        val cloud = FakeCloud()
        val (x, polls) = xiaomiLogin(cloud)
        assertEquals(4, polls) // a 502, a timeout and an empty answer all mean "keep waiting"
        val fans = ArrayList<XiaomiCloud.Fan>()
        val regions = LinkedHashMap<String, XiaomiCloud.RegionResult>()
        var seen = 0
        for (server in XiaomiCloud.SERVERS) {
            val r = x.fansOnServer(server, fans)
            regions[server] = r
            seen += r.devicesSeen
        }
        assertEquals(emptyList<String>(), cloud.problems)
        val byDid = fans.associateBy { it.did }
        assertEquals(listOf("111", "121", "131"), byDid.keys.sorted()) // no lamp, no sensor, no broken token, no duplicates
        assertEquals(XiaomiCloud.Fan("111", "Wohnzimmer Lüfter \uD83C\uDF2C", "dmaker.fan.p33", FakeCloud.TOKEN_1, "192.168.1.50", "de", true), byDid["111"])
        assertEquals(FakeCloud.TOKEN_2.lowercase(), byDid.getValue("121").token)
        assertEquals("zhimi.fan.za5", byDid.getValue("121").name) // empty name -> model
        assertEquals("Geteilter \"Lüfter\"\\n", byDid.getValue("131").name) // shared home, other owner
        assertEquals("10.0.0.7", byDid.getValue("131").ip)
        assertEquals(8, seen)
        assertEquals(XiaomiCloud.Region.OK, regions.getValue("de").result)
        assertEquals(XiaomiCloud.Region.OK, regions.getValue("sg").result)
        assertEquals(XiaomiCloud.Region.OK, regions.getValue("cn").result)
        assertEquals(XiaomiCloud.Region.NETWORK, regions.getValue("ru").result) // answer cut in the middle
        assertTrue(regions.getValue("ru").error!!.contains("unreadable"))
        assertEquals(XiaomiCloud.Region.REFUSED, regions.getValue("i2").result)
        assertTrue(regions.getValue("i2").error!!.contains("401"))
        assertEquals(XiaomiCloud.Region.NETWORK, regions.getValue("us").result)
        assertEquals(XiaomiCloud.Region.NETWORK, regions.getValue("tw").result)
        assertTrue(regions.getValue("tw").error!!.contains("unreadable"))
        assertEquals(XiaomiCloud.Region.OK, regions.getValue("in").result)
        assertTrue(regions.getValue("in").error!!.contains("code 3"))
        assertEquals(4, cloud.apiCalls.count { it.endsWith("home_device_list") }) // de: 3 homes, sg: 1
        // Nothing of a fan's printed form shows its token.
        assertFalse(fans.joinToString().contains(FakeCloud.TOKEN_1))
        x.wipe()
        assertFalse(x.loggedIn)
        assertEquals(XiaomiCloud.Region.REFUSED, x.fansOnServer("de", fans).result)
    }

    @Test
    fun xiaomiNeverScannedKeepsPending() {
        val cloud = FakeCloud().apply { lpScript = null }
        val x = XiaomiCloud(cloud)
        x.start().getOrThrow()
        repeat(3) { assertEquals(XiaomiCloud.Poll.PENDING, x.pollLogin().first) }
        assertTrue(cloud.apiCalls.isEmpty())
        assertFalse(x.loggedIn)
    }

    @Test
    fun xiaomiPlainHttpLocationIsRefused() {
        val cloud = FakeCloud().apply {
            lpScript = emptyList()
            location = FakeCloud.LOCATION.replace("https://", "http://")
        }
        val x = XiaomiCloud(cloud)
        x.start().getOrThrow()
        val (r, err) = x.pollLogin()
        assertEquals(XiaomiCloud.Poll.FAILED, r)
        assertTrue(err!!.contains("incomplete"))
        assertTrue(cloud.apiCalls.isEmpty())
        assertTrue(cloud.urls.all { it.startsWith("https://") })
    }

    /** Review: the redirects after the login are followed inside Xiaomi's domains only. */
    @Test
    fun xiaomiRedirectsOutsideXiaomiAreRefused() {
        fun loggedInUpToRedirects(cloud: FakeCloud): XiaomiCloud {
            val x = XiaomiCloud(cloud)
            x.start().getOrThrow()
            while (true) {
                val (r, err) = x.pollLogin()
                if (r == XiaomiCloud.Poll.PENDING) continue
                assertEquals(err, XiaomiCloud.Poll.DONE, r)
                return x
            }
        }
        for (target in listOf("https://sts.example.org/steal?x=1", "https://mi.com.example.org/sts2", "https://notmi.com/sts2", "https://xiaomi.com@example.org/sts2")) {
            val cloud = FakeCloud().apply { stsRedirect = target }
            val x = loggedInUpToRedirects(cloud)
            val err = x.fetchServiceToken()
            assertTrue("$target: $err", err != null && (err.contains("refused") || err.contains("unusable")))
            assertFalse(x.loggedIn)
            assertTrue(cloud.urls.none { it.contains("example.org") || it.contains("notmi.com") }) // never asked, no cookie sent there
        }
        // The first address of the chain is checked the same way.
        val cloud = FakeCloud().apply { location = "https://sts.example.org/sts?d=wb_1" }
        val err = loggedInUpToRedirects(cloud).fetchServiceToken()
        assertTrue(err, err!!.contains("refused"))
        assertTrue(cloud.urls.none { it.contains("example.org") })

        assertTrue(CloudUrl.isHttpsIn("https://sts.api.io.mi.com/sts", XiaomiCloud.REDIRECT_DOMAINS))
        assertTrue(CloudUrl.isHttpsIn("https://account.xiaomi.com/x", XiaomiCloud.REDIRECT_DOMAINS))
        assertTrue(CloudUrl.isHttpsIn("https://MI.com/x", XiaomiCloud.REDIRECT_DOMAINS))
        assertFalse(CloudUrl.isHttpsIn("http://account.xiaomi.com/x", XiaomiCloud.REDIRECT_DOMAINS))
        assertFalse(CloudUrl.isHttpsIn("https://xiaomi.com.evil.net/x", XiaomiCloud.REDIRECT_DOMAINS))
        assertFalse(CloudUrl.isHttpsIn("https://evilxiaomi.com/x", XiaomiCloud.REDIRECT_DOMAINS))
    }

    @Test
    fun xiaomiLoginAnswersWithoutUsableQrAreRefused() {
        for (answer in listOf(
            "{\"loginUrl\": \"l\", \"qr\": \"http://account.xiaomi.com/q\", \"lp\": \"${FakeCloud.LP_URL}\"}", // QR image over plain HTTP
            "{\"loginUrl\": \"l\", \"qr\": \"https://account.xiaomi.com/q\", \"lp\": \"http://c3.lp.account.xiaomi.com/lp\"}",
            "{\"loginUrl\": \"\", \"qr\": \"https://account.xiaomi.com/q\", \"lp\": \"${FakeCloud.LP_URL}\"}",
            "{\"qr\": \"https://account.xiaomi.com/q\"",
        )) {
            val cloud = FakeCloud().apply { loginUrlAnswer = answer }
            val x = XiaomiCloud(cloud)
            val r = x.start()
            assertTrue(answer, r.isFailure)
            assertEquals(XiaomiCloud.Poll.FAILED, x.pollLogin().first) // no login started
        }
    }

    @Test
    fun xiaomiStopRequestEndsTheListEarly() {
        val cloud = FakeCloud()
        val (x, _) = xiaomiLogin(cloud)
        x.stopRequested = true
        val fans = ArrayList<XiaomiCloud.Fan>()
        assertEquals(XiaomiCloud.Region.OK, x.fansOnServer("de", fans).result)
        assertTrue(fans.isEmpty())
        assertEquals(listOf("de/app/v2/homeroom/gethome"), cloud.apiCalls)
    }

    // ---- Dyson flow --------------------------------------------------------------------------------

    @Test
    fun dysonLoginAndManifest() {
        val cloud = FakeCloud()
        val d = DysonCloud(cloud)
        assertTrue(d.requestCode(FakeCloud.DYSON_EMAIL).ok)
        assertTrue(d.verify(FakeCloud.DYSON_EMAIL, FakeCloud.DYSON_CODE, FakeCloud.DYSON_PASSWORD).ok)
        assertTrue(d.loggedIn)
        val (step, list) = d.manifest()
        assertTrue(step.ok)
        assertEquals(emptyList<String>(), cloud.problems)
        assertEquals(
            listOf(
                "GET /v1/provisioningservice/application/Android/version", "POST /v3/userregistration/email/userstatus",
                "POST /v3/userregistration/email/auth", "POST /v3/userregistration/email/verify", "GET /v3/manifest",
            ),
            cloud.dysonCalls,
        )
        val devices = list.associateBy { it.serial }
        assertEquals(5, devices.size)
        assertEquals(
            DysonCloud.Device("Schlafzimmer ☃ \"Lüfter\"", "TP09", "Y5D-EU-RFA0001A", "438", "438E", FakeCloud.CRED_A, DysonCloud.Support.OK),
            devices["Y5D-EU-RFA0001A"],
        )
        assertEquals(88, devices.getValue("Y5D-EU-RFA0001A").credential.length)
        val hp07 = devices.getValue("A1B-EU-HP00002B")
        assertEquals(FakeCloud.CRED_B, hp07.credential)
        assertEquals("Dyson A1B-EU-HP00002B", hp07.name)
        assertEquals(DysonCloud.Support.OK, hp07.support)
        val robot = devices.getValue("R2D-EU-VAC0003C") // data after the JSON does not break the decryption
        assertEquals(FakeCloud.CRED_C, robot.credential)
        assertEquals(DysonCloud.Support.UNSUPPORTED, robot.support)
        assertFalse(robot.usable)
        assertEquals(DysonCloud.Support.NO_MQTT, devices.getValue("V15-EU-LEC0004D").support)
        assertEquals("", devices.getValue("V15-EU-LEC0004D").credential)
        assertEquals(DysonCloud.Support.DECRYPT_FAILED, devices.getValue("B1G-EU-BAD0005E").support)
        assertEquals(listOf("Y5D-EU-RFA0001A", "A1B-EU-HP00002B"), list.filter { it.usable }.map { it.serial }) // only fans Homewind can drive
        assertFalse(list.joinToString().contains(FakeCloud.CRED_A))
        assertTrue(cloud.urls.none { it.contains("iot-credentials") })
        d.wipe()
        assertFalse(d.loggedIn)
        assertEquals(0, d.manifest().first.status)
    }

    @Test
    fun dysonInactiveAccountStopsBeforeTheCodeMail() {
        val cloud = FakeCloud().apply { dysonAccountStatus = "UNREGISTERED" }
        val step = DysonCloud(cloud).requestCode(FakeCloud.DYSON_EMAIL)
        assertFalse(step.ok)
        assertTrue(step.error!!.contains("UNREGISTERED"))
        assertFalse("POST /v3/userregistration/email/auth" in cloud.dysonCalls)
    }

    @Test
    fun dysonWrongCodeIsReported() {
        val cloud = FakeCloud()
        val d = DysonCloud(cloud)
        assertTrue(d.requestCode(FakeCloud.DYSON_EMAIL).ok)
        val step = d.verify(FakeCloud.DYSON_EMAIL, "000000", FakeCloud.DYSON_PASSWORD)
        assertEquals(401, step.status)
        assertTrue(step.error!!.contains("wrong"))
        assertFalse(d.loggedIn)
        assertFalse("GET /v3/manifest" in cloud.dysonCalls)
    }

    @Test
    fun dysonVerifyNeedsACodeRequestFirst() {
        val step = DysonCloud(FakeCloud()).verify(FakeCloud.DYSON_EMAIL, FakeCloud.DYSON_CODE, FakeCloud.DYSON_PASSWORD)
        assertEquals(0, step.status)
        assertTrue(step.error!!.contains("request a code"))
    }

    @Test
    fun dysonSupportByProductType() {
        assertEquals(DysonCloud.Support.OK, DysonCloud.support("438E"))
        assertEquals(DysonCloud.Support.OK, DysonCloud.support("527K"))
        assertEquals(DysonCloud.Support.OK, DysonCloud.support("358"))
        assertEquals(DysonCloud.Support.EXPERIMENTAL, DysonCloud.support("520"))
        assertEquals(DysonCloud.Support.UNSUPPORTED, DysonCloud.support("475")) // Pure Cool Link: fmod, not fpwr
        assertEquals(DysonCloud.Support.NO_MQTT, DysonCloud.support(""))
    }
}
