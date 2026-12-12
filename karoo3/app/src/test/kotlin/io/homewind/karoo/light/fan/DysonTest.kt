package io.homewind.karoo.light.fan

import io.homewind.karoo.core.FanDot
import io.homewind.karoo.light.fan.dyson.DysonLink
import io.homewind.karoo.light.fan.dyson.DysonProtocol
import io.homewind.karoo.light.fan.dyson.MqttMin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

class DysonTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // ---- MQTT codec: the cases of the firmware's tests/dyson_mqtt_min_test.cpp -------------------

    @Test
    fun remainingLengthRoundTrip() {
        for (n in listOf(0, 1, 127, 128, 200, 16383, 16384, 2_097_151)) {
            val enc = MqttMin.encodeRemainingLength(n)
            assertTrue(enc.isNotEmpty())
            val buf = byteArrayOf(0x10) + enc
            assertEquals(n to 1 + enc.size, MqttMin.decodeRemainingLength(buf, buf.size, 1))
        }
        assertEquals(1, MqttMin.encodeRemainingLength(127).size)
        assertEquals(2, MqttMin.encodeRemainingLength(128).size)
        // Incomplete, and longer than four bytes.
        assertNull(MqttMin.decodeRemainingLength(bytes(0x10, 0x80), 2, 1))
        assertNull(MqttMin.decodeRemainingLength(bytes(0x10, 0x80, 0x80, 0x80, 0x80, 0x01), 6, 1))
    }

    @Test
    fun pctToStage() {
        assertEquals(0, DysonProtocol.pctToStage(0))
        assertEquals(1, DysonProtocol.pctToStage(1))
        assertEquals(1, DysonProtocol.pctToStage(9))
        assertEquals(1, DysonProtocol.pctToStage(10))
        assertEquals(2, DysonProtocol.pctToStage(11))
        assertEquals(5, DysonProtocol.pctToStage(50))
        assertEquals(10, DysonProtocol.pctToStage(95))
        assertEquals(10, DysonProtocol.pctToStage(100))
    }

    @Test
    fun connectWith88CharPassword() {
        // An 88-character password makes the remaining length two bytes.
        val pass = CharArray(88) { if (it % 2 == 1) 'A' else 'a' }.concatToString()
        val pkt = MqttMin.buildConnect("hw-aabbccdd-0", "NK6-EU-P0PROBE01", pass, 30)
        assertEquals(0x10.toByte(), pkt[0])
        val (rem, pos) = MqttMin.decodeRemainingLength(pkt, pkt.size, 1)!!
        assertTrue(rem > 127)
        assertEquals(3, pos) // 1 type byte + 2 length bytes
        assertEquals(pkt.size, pos + rem)
        assertEquals("MQTT", String(pkt, pos + 2, 4))
        assertEquals(4.toByte(), pkt[pos + 6]) // protocol level 3.1.1
        assertEquals(0xC2.toByte(), pkt[pos + 7]) // user + password + clean session
        assertEquals(bytes(0, 30).toList(), pkt.copyOfRange(pos + 8, pos + 10).toList())
        assertEquals(1 + 2 + (2 + 4) + 4 + (2 + 13) + (2 + 16) + (2 + 88), pkt.size)
    }

    @Test
    fun publishQos1AndPoll() {
        val topic = "438/NK6-EU-P0PROBE01/command"
        val body = "{\"msg\":\"STATE-SET\",\"data\":{\"fpwr\":\"ON\",\"auto\":\"OFF\",\"fnsp\":\"0005\"}}"
        val pkt = MqttMin.buildPublishQos1(topic, body.toByteArray(), 7)
        assertEquals(0x32.toByte(), pkt[0])
        val (rem, pos) = MqttMin.decodeRemainingLength(pkt, pkt.size, 1)!!
        assertEquals(2 + topic.length + 2 + body.length, rem)
        assertEquals(topic, String(pkt, pos + 2, topic.length))
        assertEquals(bytes(0, 7).toList(), pkt.copyOfRange(pos + 2 + topic.length, pos + 4 + topic.length).toList())
        assertEquals(body, String(pkt, pos + 4 + topic.length, body.length))

        assertEquals(MqttMin.RxEvent(MqttMin.RxKind.PUBACK, packetId = 7, consumed = 4), MqttMin.poll(bytes(0x40, 0x02, 0x00, 0x07), 4))
        assertEquals(MqttMin.RxEvent(MqttMin.RxKind.CONNACK, connackCode = 0, consumed = 4), MqttMin.poll(bytes(0x20, 0x02, 0x00, 0x00), 4))
        assertEquals(4, MqttMin.poll(bytes(0x20, 0x02, 0x00, 0x04), 4).connackCode) // bad user
        assertEquals(MqttMin.RxEvent(MqttMin.RxKind.PINGRESP, consumed = 2), MqttMin.poll(bytes(0xD0, 0x00), 2))
        assertEquals(MqttMin.RxKind.OTHER, MqttMin.poll(bytes(0x90, 0x03, 0x00, 0x01, 0x00), 5).kind) // SUBACK
        assertEquals(bytes(0xC0, 0x00).toList(), MqttMin.buildPingReq().toList())
        assertEquals(bytes(0xE0, 0x00).toList(), MqttMin.buildDisconnect().toList())
    }

    @Test
    fun pollIncomplete() {
        assertEquals(MqttMin.RxEvent(), MqttMin.poll(bytes(0x20, 0x02), 2)) // payload missing
        assertEquals(MqttMin.RxEvent(), MqttMin.poll(bytes(0x20), 1))
        // Two packets in one read: the first is returned with its own length.
        assertEquals(4, MqttMin.poll(bytes(0x20, 0x02, 0x00, 0x00, 0x40, 0x02, 0x00, 0x01), 8).consumed)
    }

    // ---- Protocol: the STATE-SET messages of DysonFanAsync 0.3.0 -----------------------------------

    @Test
    fun stateSetMessages() {
        val head = "{\"msg\":\"STATE-SET\",\"time\":\"2026-01-01T00:00:00Z\",\"mode-reason\":\"LAPP\",\"data\":{"
        assertEquals("$head\"fpwr\":\"OFF\",\"auto\":\"OFF\"}}", DysonProtocol.stateSet(0, false))
        assertEquals("$head\"fpwr\":\"ON\",\"auto\":\"OFF\",\"oson\":\"OFF\"}}", DysonProtocol.stateSet(1, true))
        assertEquals("$head\"fpwr\":\"ON\",\"auto\":\"OFF\",\"oson\":\"OFF\",\"fnsp\":\"0006\"}}", DysonProtocol.stateSet(6, false))
        assertTrue(DysonProtocol.stateSet(10, false).contains("\"fnsp\":\"0010\""))
        assertEquals("438E/K3G-EU-PNA4034A/command", DysonProtocol.commandTopic("438E", "K3G-EU-PNA4034A"))
    }

    /** The cases of the firmware's tests/dyson_mdns_name_test.cpp. */
    @Test
    fun mdnsInstanceName() {
        assertTrue(DysonProtocol.instanceMatches("438_K3G-EU-PNA4034A", "K3G-EU-PNA4034A"))
        assertTrue(DysonProtocol.instanceMatches("438E_k3g-eu-pna4034a", "K3G-EU-PNA4034A")) // DNS names ignore case
        assertFalse(DysonProtocol.instanceMatches("438_K3G-EU-PNA4034B", "K3G-EU-PNA4034A"))
        assertFalse(DysonProtocol.instanceMatches("438_K3G-EU-PNA4034A1", "K3G-EU-PNA4034A"))
        assertFalse(DysonProtocol.instanceMatches("438_K3G-EU-PNA4034", "K3G-EU-PNA4034A"))
        assertFalse(DysonProtocol.instanceMatches("K3G-EU-PNA4034A", "K3G-EU-PNA4034A")) // no prefix
        assertFalse(DysonProtocol.instanceMatches("_K3G-EU-PNA4034A", "K3G-EU-PNA4034A"))
        assertFalse(DysonProtocol.instanceMatches("438_K3G EU", "K3G EU"))
        assertFalse(DysonProtocol.instanceMatches(null, "K3G-EU-PNA4034A"))
        assertFalse(DysonProtocol.instanceMatches("438_K3G-EU-PNA4034A", ""))
    }

    @Test
    fun storedFieldsAreChecked() {
        assertTrue(DysonProtocol.serialValid("K3G-EU-PNA4034A"))
        assertFalse(DysonProtocol.serialValid("K3G/EU"))
        assertFalse(DysonProtocol.serialValid(""))
        assertTrue(DysonProtocol.productTypeValid("438E"))
        assertFalse(DysonProtocol.productTypeValid("438/#"))
        assertTrue(DysonProtocol.credentialValid(FakeDysonBroker.CREDENTIAL))
        assertFalse(DysonProtocol.credentialValid("with space"))
        assertFalse(DysonProtocol.credentialValid("x".repeat(96)))
    }

    // ---- Link and driver against the fake broker --------------------------------------------------

    private fun link(b: FakeDysonBroker, cred: String = FakeDysonBroker.CREDENTIAL, product: String = FakeDysonBroker.PRODUCT, net: LightNet = LightNet.Default, ip: String = b.ip) =
        DysonLink(net, ip, FakeDysonBroker.SERIAL, product, cred, "hwk-test-0", b.port)

    @Test
    fun connectAndCommands() {
        FakeDysonBroker().use { b ->
            val l = link(b)
            assertNull(l.connect())
            assertEquals(listOf("hwk-test-0"), b.clientIds.toList())
            assertNull(l.set(true, 55, null))
            // Power first, then the speed; both to <product>/<serial>/command.
            assertEquals(2, b.commands.size)
            assertTrue(b.commands.all { it.applied })
            assertEquals(DysonProtocol.stateSet(1, true), b.commands[0].body)
            assertEquals(DysonProtocol.stateSet(6, false), b.commands[1].body)
            assertEquals(true, b.power)
            assertEquals(6, b.stage)
            assertNull(l.set(true, 58, true)) // same stage: nothing on the wire
            assertEquals(2, b.commands.size)
            assertNull(l.set(true, 61, true))
            assertEquals(3, b.commands.size)
            assertEquals(7, b.stage)
            assertNull(l.set(false, 0, true))
            assertEquals(false, b.power)
            assertEquals(DysonProtocol.stateSet(0, false), b.commands.last().body)
            assertNull(l.set(true, 61, false)) // on again at the stage the fan still has: power only, as the library does
            assertEquals(5, b.commands.size)
            assertEquals(DysonProtocol.stateSet(1, true), b.commands.last().body)
            assertNull(l.set(true, 75, true))
            assertEquals(8, b.stage)
            assertEquals(1, b.connects)
            l.close()
            Thread.sleep(100)
            assertEquals(1, b.disconnects)
        }
    }

    @Test
    fun wrongCredentialIsAuth() {
        FakeDysonBroker().use { b ->
            val l = link(b, cred = "wrong")
            assertEquals(FanErr.AUTH, l.connect())
            val check = l.check()
            assertFalse(check.ok)
            assertEquals("Credential rejected", check.message)
            assertTrue(b.commands.isEmpty())
        }
    }

    @Test
    fun noListenerIsUnreachable() {
        val b = FakeDysonBroker()
        val port = b.port
        b.close()
        val l = DysonLink(LightNet.Default, "127.0.0.1", FakeDysonBroker.SERIAL, "438E", FakeDysonBroker.CREDENTIAL, "hwk-test-0", port)
        assertEquals(FanErr.UNREACHABLE, l.connect())
        assertEquals(FanErr.UNREACHABLE, l.set(true, 40, null))
    }

    @Test
    fun missingPubackIsATimeoutAndTheLinkReconnects() {
        FakeDysonBroker().use { b ->
            val l = link(b)
            assertNull(l.connect())
            b.swallowPublish = true
            assertEquals(FanErr.TIMEOUT, l.set(true, 40, null))
            b.swallowPublish = false
            assertNull(l.set(true, 40, null)) // connects again by itself
            assertEquals(2, b.connects)
            assertEquals(4, b.stage)
            l.close()
        }
    }

    @Test
    fun wrongProductTypeGetsPubackButIsIgnoredByTheFan() {
        FakeDysonBroker().use { b ->
            val l = link(b, product = "438") // the mDNS prefix instead of the account's type
            assertNull(l.set(true, 40, null))
            assertTrue(b.commands.none { it.applied })
            assertNull(b.power)
            l.close()
        }
    }

    @Test
    fun droppedConnectionIsNoticedWhileIdle() {
        FakeDysonBroker().use { b ->
            val l = link(b)
            assertNull(l.connect())
            assertNull(l.idle())
            b.dropClients()
            Thread.sleep(100)
            assertEquals(FanErr.UNREACHABLE, l.idle())
            assertNull(l.connect())
            l.close()
        }
    }

    @Test
    fun keepAlivePing() {
        FakeDysonBroker().use { b ->
            var skew = 0L
            val l = DysonLink(LightNet.Default, b.ip, FakeDysonBroker.SERIAL, "438E", FakeDysonBroker.CREDENTIAL, "hwk-test-0", b.port) { skew + System.nanoTime() / 1_000_000 }
            assertNull(l.connect())
            assertNull(l.idle())
            assertEquals(0, b.pings)
            skew += 24_000
            assertNull(l.idle())
            assertEquals(0, b.pings)
            skew += 2_000 // 25 s without sending
            assertNull(l.idle())
            assertEquals(1, b.pings)
            assertNull(l.idle())
            assertEquals(1, b.pings)
            l.close()
        }
    }

    private class MdnsNet(private val answers: Map<String, String>) : LightNet {
        override fun udpSocket(): DatagramSocket = DatagramSocket()
        override fun tcpSocket(): Socket = Socket()
        override fun broadcastAddresses(): List<InetAddress> = emptyList()
        override fun resolveMdns(serviceType: String, timeoutMs: Long, match: (instanceName: String) -> Boolean): String? {
            check(serviceType == "_dyson_mqtt._tcp")
            return answers.entries.firstOrNull { match(it.key) }?.value
        }
    }

    private fun waitFor(what: String, timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout: $what")
            Thread.sleep(20)
        }
    }

    @Test
    fun driverFindsANewAddressByMdnsAndSendsTheTarget() = runBlocking {
        // The stored address 127.0.0.3 has no broker; mDNS knows the fan at 127.0.0.2.
        assumeTrue(FakeMiioFan.secondLoopback("127.0.0.2", "127.0.0.3"))
        FakeDysonBroker(host = "127.0.0.2").use { b ->
            val net = MdnsNet(mapOf("438_OTHER-SERIAL" to "127.0.0.9", "438_${FakeDysonBroker.SERIAL.lowercase()}" to "127.0.0.2"))
            val found = CopyOnWriteArrayListOfPairs()
            val driver = SlotFanDriver(listOf(link(b, net = net, ip = "127.0.0.3")), onIpFound = { slot, ip -> found.add(slot to ip) }, pollMs = 50)
            waitFor("found") { found.isNotEmpty() && driver.dots.value[0] == FanDot.OFF }
            assertEquals(listOf(0 to "127.0.0.2"), found.toList())
            assertTrue(driver.apply(95, true))
            assertEquals(10, b.stage)
            assertEquals(listOf(FanDot.ON, FanDot.EMPTY, FanDot.EMPTY, FanDot.EMPTY), driver.dots.value)
            // The fan drops the connection: ERROR, then back, and the target is sent again.
            val before = b.commands.size
            b.dropClients()
            waitFor("reconnected") { b.connects >= 2 && b.commands.size >= before + 2 }
            assertEquals(10, b.stage)
            waitFor("dot on") { driver.dots.value[0] == FanDot.ON }
            assertTrue(driver.apply(0, false))
            assertEquals(false, b.power)
            driver.stop()
            waitFor("disconnect") { b.disconnects >= 1 }
        }
    }

    private class CopyOnWriteArrayListOfPairs : java.util.concurrent.CopyOnWriteArrayList<Pair<Int, String>>()

    @Test
    fun factoryBuildsDysonLinksAndChecksTheEntries() {
        val good = FanConfig("TP09", "TP09", "127.0.0.1", FakeDysonBroker.CREDENTIAL, id = FakeDysonBroker.SERIAL, type = "438E")
        val driver = FanDrivers.create(FanBrand.DYSON, listOf(good, good.copy(type = "43/8"), good.copy(id = ""), null), LightNet.Default)
        assertEquals(listOf(FanDot.OFF, FanDot.EMPTY, FanDot.EMPTY, FanDot.EMPTY), driver.dots.value)
        driver.stop()
    }
}
