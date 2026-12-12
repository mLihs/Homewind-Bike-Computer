package io.homewind.karoo.light.fan

import io.homewind.karoo.core.FanDot
import io.homewind.karoo.light.fan.miio.MiioCodec
import io.homewind.karoo.light.fan.miio.MiioErr
import io.homewind.karoo.light.fan.miio.MiioSession
import io.homewind.karoo.light.fan.miio.XiaomiCatalog
import io.homewind.karoo.light.fan.miio.XiaomiLink
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

class MiioTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // ---- Codec: the cases of SmartMiFanAsync test/miio_codec_test.cpp, plus fixed vectors -------

    @Test
    fun tokenHex() {
        val tok = MiioCodec.hexToBytes16(TOKEN)!!
        assertEquals(0x00.toByte(), tok[0])
        assertEquals(0xff.toByte(), tok[15])
        assertNull(MiioCodec.hexToBytes16("00112233445566778899aabbccddeeGG"))
        assertNull(MiioCodec.hexToBytes16("0011"))
        assertNull(MiioCodec.hexToBytes16(null))
        assertEquals(TOKEN, MiioCodec.bytesToHex(tok))
        assertNotNull(MiioCodec.hexToBytes16(TOKEN.uppercase()))
    }

    @Test
    fun keyIvAndPacketMatchReferenceVectors() {
        // Vectors made with hashlib (MD5) and openssl (AES-128-CBC), independent of this code.
        val tok = MiioCodec.hexToBytes16(TOKEN)!!
        val k = MiioCodec.computeKeyIv(tok)
        assertEquals("6e8311168ee16d6aa1aa48c64145003c", MiioCodec.bytesToHex(k.key))
        assertEquals("6f434fa9acd75da73e5fb999f641cda2", MiioCodec.bytesToHex(k.iv))
        val json = "{\"id\":7,\"method\":\"miIO.info\"}"
        val cipher = MiioCodec.encrypt(k, json.toByteArray())
        assertEquals("7fe3a69e29c435227b660672ab46b6d97aa7f79bc75066de80843bcf068583fd", MiioCodec.bytesToHex(cipher))
        val packet = MiioCodec.buildPacket(tok, k, byteArrayOf(1, 2, 3, 4), 0x11223344, json)
        assertEquals(
            "21310040000000000102030411223344c86f2c3ee65e5ca3f5d38fe4325ba810" +
                "7fe3a69e29c435227b660672ab46b6d97aa7f79bc75066de80843bcf068583fd",
            MiioCodec.bytesToHex(packet),
        )
        assertTrue(MiioCodec.verifyChecksum(packet, packet.size, tok))
        assertEquals(0x11223344L, MiioCodec.parseHeader(packet, packet.size))
        packet[40] = (packet[40] + 1).toByte()
        assertFalse(MiioCodec.verifyChecksum(packet, packet.size, tok))
        assertNull(MiioCodec.parseHeader(packet, packet.size - 1)) // length field does not match
    }

    @Test
    fun encryptDecryptRoundTrip() {
        val k = MiioCodec.computeKeyIv(MiioCodec.hexToBytes16(TOKEN)!!)
        val json = "{\"id\":7,\"method\":\"miIO.info\"}"
        val cipher = MiioCodec.encrypt(k, json.toByteArray())
        assertTrue(cipher.isNotEmpty() && cipher.size % 16 == 0)
        val plain = MiioCodec.decrypt(k, cipher)!!
        assertEquals(json, String(plain).trimEnd('\u0000'))
        assertEquals(0.toByte(), plain.last()) // the NUL before the padding stays in the payload
        // Wrong key: padding check fails (or the text is garbage).
        val other = MiioCodec.computeKeyIv(MiioCodec.hexToBytes16("ffeeddccbbaa99887766554433221100")!!)
        val wrong = MiioCodec.decrypt(other, cipher)
        assertTrue(wrong == null || !String(wrong).startsWith("{"))
        assertNull(MiioCodec.decrypt(k, cipher, 0, 15))
    }

    @Test
    fun padding() {
        assertEquals(16, MiioCodec.padPlain(ByteArray(14)).size)
        assertEquals(32, MiioCodec.padPlain(ByteArray(15)).size) // NUL fills the block: a whole block of padding
        val buf = ByteArray(32) { if (it < 16) 0xAB.toByte() else 0x10 }
        assertEquals(16, MiioCodec.pkcs7Unpad(buf))
        assertEquals(0, MiioCodec.pkcs7Unpad(ByteArray(8) { 0x03 }.also { it[6] = 0x07 }, 8)) // not three times 0x03
        assertEquals(5, MiioCodec.pkcs7Unpad(ByteArray(8) { 0x03 }, 8))
        assertEquals(0, MiioCodec.pkcs7Unpad(ByteArray(16), 16)) // pad byte 0
    }

    @Test
    fun helloPackets() {
        val hello = MiioCodec.hello()
        assertArrayEquals(hex("21310020"), hello.copyOf(4))
        assertTrue(hello.drop(4).all { it == 0xFF.toByte() })
        assertTrue(MiioCodec.isHelloReply(hello, 32))
        assertFalse(MiioCodec.isHelloReply(hello, 16))
    }

    @Test
    fun jsonHelpers() {
        val info = "{\"id\":9,\"result\":{\"model\":\"dmaker.fan.p5\",\"fw_ver\":\"1.2.3\",\"hw_ver\":\"ESP32\"}}"
        assertEquals("dmaker.fan.p5", MiioCodec.jsonExtractString(info, "model"))
        assertNull(MiioCodec.jsonExtractString(info, "missing"))
        assertEquals(9L, MiioCodec.jsonExtractUint(info, "id"))
        assertEquals(12L, MiioCodec.jsonExtractUint("{\"id\": 12 ,\"x\":1}", "id"))
        assertEquals(0L, MiioCodec.jsonExtractUint("{}", "id"))
        assertFalse(MiioCodec.jsonHasError(info))
        assertTrue(MiioCodec.jsonHasError("{\"id\":1,\"error\":{\"code\":-9999}}"))
        assertTrue(MiioCodec.jsonHasError("{\"id\":1,\"code\":1}"))
        assertFalse(MiioCodec.jsonHasError("{\"id\":1,\"code\":0}"))
        assertEquals(0x01020304L, MiioCodec.didFromDeviceId(byteArrayOf(1, 2, 3, 4)))
    }

    // ---- Catalog ---------------------------------------------------------------------------------

    @Test
    fun catalog() {
        fun params(model: String) = XiaomiCatalog.speedParams(XiaomiCatalog.type(model))
        assertEquals(XiaomiCatalog.SpeedParams(6, 8), params("zhimi.fan.za5"))
        assertEquals(XiaomiCatalog.SpeedParams(6, 8), params("zhimi.fan.v3"))
        assertEquals(XiaomiCatalog.SpeedParams(2, 6), params("dmaker.fan.p5"))
        assertEquals(XiaomiCatalog.SpeedParams(2, 11), params("dmaker.fan.p9"))
        assertEquals(XiaomiCatalog.SpeedParams(2, 11), params("dmaker.fan.p8"))
        assertEquals(XiaomiCatalog.SpeedParams(2, 10), params("dmaker.fan.p10"))
        assertEquals(XiaomiCatalog.SpeedParams(2, 10), params("dmaker.fan.p18"))
        for (m in listOf("p11", "p15", "p30", "p33", "p220")) assertEquals(m, XiaomiCatalog.SpeedParams(2, 6), params("dmaker.fan.$m"))
        assertEquals(XiaomiCatalog.SpeedParams(2, 5), params("xiaomi.fan.p76"))
        assertEquals(XiaomiCatalog.SpeedParams(11, 6), params("xiaomi.fan.p85"))
        assertEquals(XiaomiCatalog.SpeedParams(2, 2, level = true), params("dmaker.fan.1c"))
        assertEquals(XiaomiCatalog.SpeedParams(6, 8), params("something.else"))

        assertTrue(XiaomiCatalog.supported("zhimi.fan.za5"))
        assertTrue(XiaomiCatalog.supported("dmaker.fan.p33"))
        assertTrue(XiaomiCatalog.supported("xiaomi.fan.p85"))
        assertFalse(XiaomiCatalog.supported("dmaker.fan.1c")) // Smart Standing Fan 2 Lite
        assertFalse(XiaomiCatalog.supported("zhimi.airpurifier.m1"))
        assertFalse(XiaomiCatalog.supported(null))

        assertEquals(
            "{\"id\":3,\"method\":\"set_properties\",\"params\":[{\"siid\":2,\"piid\":1,\"value\":true}]}",
            XiaomiCatalog.powerJson(3, true),
        )
        assertEquals(
            "{\"id\":4,\"method\":\"set_properties\",\"params\":[{\"siid\":6,\"piid\":8,\"value\":42}]}",
            XiaomiCatalog.speedJson(4, XiaomiCatalog.Type.ZHIMI_FAN_ZA5, 42),
        )
        assertTrue(XiaomiCatalog.speedJson(5, XiaomiCatalog.Type.ZHIMI_FAN_ZA5, 0).contains("\"value\":1}"))
        assertTrue(XiaomiCatalog.speedJson(5, XiaomiCatalog.Type.DMAKER_FAN_1C, 50).contains("\"value\":2}"))
    }

    // ---- Session against the fake fan (UDP loopback) -------------------------------------------

    private fun session(fan: FakeMiioFan, token: String = TOKEN, ttlMs: Long = 60_000, clock: () -> Long = { System.nanoTime() / 1_000_000 }) =
        MiioSession(LightNet.Default, fan.ip, token, "zhimi.fan.za5", fan.port, ttlMs, clock)

    @Test
    fun handshakeInfoAndCommands() {
        FakeMiioFan().use { fan ->
            val s = session(fan)
            assertNull(s.hello())
            assertEquals(0x01020304L, s.did)
            val info = s.info().getOrThrow()
            assertEquals("zhimi.fan.za5", info.model)
            assertEquals("2.0.0", info.fwVer)
            assertNull(s.setPower(true))
            assertNull(s.setSpeed(40))
            assertEquals(true, fan.power)
            assertEquals(40, fan.speed)
            assertEquals(1, fan.hellos) // one handshake covers the requests within the TTL
            assertTrue(fan.requests[1].contains("\"siid\":2,\"piid\":1,\"value\":true"))
            assertTrue(fan.requests[2].contains("\"siid\":6,\"piid\":8,\"value\":40"))
            s.close()
        }
    }

    @Test
    fun handshakeIsRepeatedAfterTheTtl() {
        FakeMiioFan().use { fan ->
            var now = 0L
            // The fake clock only steps when asked; socket timeouts stay real.
            val s = MiioSession(LightNet.Default, fan.ip, TOKEN, "zhimi.fan.za5", fan.port, 60_000) { now + System.nanoTime() / 1_000_000 }
            assertNull(s.setPower(true))
            assertEquals(1, fan.hellos)
            now += 59_000
            assertNull(s.setSpeed(30))
            assertEquals(1, fan.hellos)
            now += 2_000
            assertNull(s.setSpeed(31))
            assertEquals(2, fan.hellos)
            s.close()
        }
    }

    @Test
    fun wrongTokenIsAnAuthLikeTimeoutAndNoCommandArrives() {
        FakeMiioFan().use { fan ->
            val s = session(fan, token = "ffeeddccbbaa99887766554433221100")
            assertNull(s.hello()) // the hello needs no token
            assertEquals(MiioErr.TIMEOUT, s.setPower(true)) // a real fan does not answer a wrong checksum
            assertTrue(fan.requests.isEmpty())
            s.close()
        }
    }

    @Test
    fun lostRequestIsRetriedThroughANewHandshake() {
        FakeMiioFan().use { fan ->
            val s = session(fan)
            assertNull(s.hello())
            fan.dropRequests = 1
            assertNull(s.setPower(true))
            assertEquals(2, fan.hellos)
            assertEquals(true, fan.power)
            s.close()
        }
    }

    @Test
    fun deviceErrorIsReportedNotFatal() {
        FakeMiioFan().use { fan ->
            fan.deviceError = true
            val s = session(fan)
            val reply = s.request { XiaomiCatalog.powerJson(it, true) }.getOrThrow()
            assertTrue(reply.deviceError)
            assertNull(s.setPower(true))
            s.close()
        }
    }

    @Test
    fun silentFanTimesOut() {
        FakeMiioFan().use { fan ->
            fan.silent = true
            val s = session(fan)
            val start = System.nanoTime()
            assertEquals(MiioErr.TIMEOUT, s.hello())
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue("$ms ms", ms in 1900..4000) // 4 × 500 ms
            s.close()
        }
    }

    @Test
    fun anotherDeviceAtTheAddressIsRejected() {
        val first = FakeMiioFan()
        val s = session(first)
        assertNull(s.hello())
        val port = first.port
        first.close()
        // Same address and port, other device id.
        var other: FakeMiioFan? = null
        repeat(50) {
            if (other == null) {
                val f = FakeMiioFan(deviceId = byteArrayOf(9, 9, 9, 9))
                if (f.port == port) other = f else f.close()
            }
        }
        // Ports are handed out by the system; only check when the same one came back.
        other?.use { assertEquals(MiioErr.WRONG_DEVICE, s.hello()) }
        s.close()
    }

    // ---- Driver ----------------------------------------------------------------------------------

    /** Broadcasts go to the given loopback addresses. */
    private class LoopNet(private val targets: List<String>) : LightNet {
        override fun udpSocket(): DatagramSocket = DatagramSocket()
        override fun tcpSocket(): Socket = Socket()
        override fun broadcastAddresses(): List<InetAddress> = targets.map { InetAddress.getByName(it) }
    }

    private fun waitFor(what: String, timeoutMs: Long = 8000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout: $what")
            Thread.sleep(20)
        }
    }

    @Test
    fun driverSendsOnlyChangesAndShowsDots() = runBlocking {
        FakeMiioFan().use { a ->
            FakeMiioFan(model = "dmaker.fan.p5", deviceId = byteArrayOf(5, 6, 7, 8)).use { b ->
                val links = listOf<FanLink?>(
                    XiaomiLink(LightNet.Default, a.ip, TOKEN, "zhimi.fan.za5", 0, a.port),
                    null,
                    XiaomiLink(LightNet.Default, b.ip, TOKEN, "dmaker.fan.p5", 0, b.port),
                    null,
                )
                val driver = SlotFanDriver(links, pollMs = 50)
                assertEquals(listOf(FanDot.OFF, FanDot.EMPTY, FanDot.OFF, FanDot.EMPTY), driver.dots.value)
                assertTrue(driver.apply(40, true))
                assertEquals(listOf(FanDot.ON, FanDot.EMPTY, FanDot.ON, FanDot.EMPTY), driver.dots.value)
                assertEquals(40, a.speed)
                assertEquals(40, b.speed)
                assertTrue(b.requests.last().contains("\"siid\":2,\"piid\":6,\"value\":40"))
                val before = a.requests.size
                assertTrue(driver.apply(40, true)) // nothing changed: nothing sent
                assertEquals(before, a.requests.size)
                assertTrue(driver.apply(55, true)) // speed only, no second power command
                assertEquals(before + 1, a.requests.size)
                assertTrue(driver.apply(0, false))
                assertEquals(false, a.power)
                assertEquals(listOf(FanDot.OFF, FanDot.EMPTY, FanDot.OFF, FanDot.EMPTY), driver.dots.value)
                val offs = a.requests.size
                assertTrue(driver.apply(0, false, force = true)) // fail-safe OFF is sent again
                assertEquals(offs + 1, a.requests.size)
                val test = driver.test(0)
                assertTrue(test.ok)
                assertTrue(test.message.contains("zhimi.fan.za5"))
                assertFalse(driver.test(1).ok)
                driver.stop()
                assertFalse(driver.apply(30, true))
            }
        }
    }

    @Test
    fun unpluggedFanShowsErrorAndGetsTheTargetWhenBack() = runBlocking {
        FakeMiioFan().use { a ->
            FakeMiioFan(deviceId = byteArrayOf(5, 6, 7, 8)).use { b ->
                val links = listOf<FanLink?>(
                    XiaomiLink(LoopNet(emptyList()), a.ip, TOKEN, "zhimi.fan.za5", 0, a.port),
                    XiaomiLink(LoopNet(emptyList()), b.ip, TOKEN, "zhimi.fan.za5", 0, b.port),
                )
                val driver = SlotFanDriver(links, retryMs = 300, slowRetryMs = 300, pollMs = 50)
                assertTrue(driver.apply(40, true))
                b.silent = true
                assertFalse(driver.apply(50, true)) // b does not acknowledge; a is not held up for long
                assertEquals(50, a.speed)
                assertEquals(listOf(FanDot.ON, FanDot.ERROR, FanDot.EMPTY, FanDot.EMPTY), driver.dots.value)
                assertEquals(FanErr.TIMEOUT, driver.error(1))
                assertFalse(driver.apply(60, true))
                b.silent = false
                b.power = null
                waitFor("fan b back", 20_000) { driver.dots.value[1] == FanDot.ON }
                waitFor("target sent to b") { b.speed == 60 }
                assertEquals(true, b.power) // power state was unknown: sent again
                assertTrue(driver.apply(60, true))
                driver.stop()
            }
        }
    }

    @Test
    fun fanWithANewAddressIsFoundByBroadcast() = runBlocking {
        // The fan answers on 127.0.0.2; the stored address 127.0.0.1 has nobody on that port.
        assumeTrue(FakeMiioFan.secondLoopback("127.0.0.2"))
        FakeMiioFan(host = "127.0.0.2").use { fan ->
            val found = mutableListOf<Pair<Int, String>>()
            val link = XiaomiLink(LoopNet(listOf("127.0.0.2")), "127.0.0.1", TOKEN, "zhimi.fan.za5", 0x01020304, fan.port)
            val driver = SlotFanDriver(listOf(link), onIpFound = { slot, ip -> synchronized(found) { found += slot to ip } }, pollMs = 50)
            waitFor("found", 20_000) { driver.dots.value[0] == FanDot.OFF && synchronized(found) { found.isNotEmpty() } }
            assertEquals(listOf(0 to "127.0.0.2"), synchronized(found) { found.toList() })
            assertTrue(driver.apply(33, true))
            assertEquals(33, fan.speed)
            driver.stop()
        }
    }

    @Test
    fun aFanWithAnotherTokenIsNotTakenOver() {
        assumeTrue(FakeMiioFan.secondLoopback("127.0.0.2"))
        FakeMiioFan(tokenHex = "ffeeddccbbaa99887766554433221100", host = "127.0.0.2").use { fan ->
            val link = XiaomiLink(LoopNet(listOf("127.0.0.2")), "127.0.0.1", TOKEN, "zhimi.fan.za5", 0, fan.port)
            assertNull(link.locate())
            assertEquals("127.0.0.1", link.ip)
            link.close()
        }
    }

    @Test
    fun driverFactoryLeavesOutDisabledFans() {
        val fans = listOf(
            FanConfig("A", "zhimi.fan.za5", "127.0.0.1", TOKEN),
            null,
            FanConfig("C", "zhimi.fan.za5", "127.0.0.1", TOKEN, enabled = false),
            FanConfig("D", "zhimi.fan.za5", "127.0.0.1", "not a token"),
        )
        val driver = FanDrivers.create(FanBrand.XIAOMI, fans, LoopNet(emptyList()))
        assertEquals(listOf(FanDot.OFF, FanDot.EMPTY, FanDot.OFF, FanDot.EMPTY), driver.dots.value)
        driver.stop()
        assertTrue(FanDrivers.present(fans))
        assertFalse(FanDrivers.present(listOf(null, fans[2])))
        assertFalse(fans[0].toString().contains(TOKEN))
    }

    private companion object {
        const val TOKEN = FakeMiioFan.TOKEN
    }
}
