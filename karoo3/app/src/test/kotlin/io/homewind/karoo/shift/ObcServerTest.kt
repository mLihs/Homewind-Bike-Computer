// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/** JVM tests with loopback sockets; the "app" is a plain [Socket]. */
class ObcServerTest {
    private val servers = mutableListOf<ObcServer>()
    private val sockets = mutableListOf<Socket>()
    private val logLines = java.util.Collections.synchronizedList(mutableListOf<String>())

    private fun server(
        peerFilter: (InetAddress) -> Boolean = { true },
        watchdogMs: Long = ObcServer.WATCHDOG_MS,
        statusIntervalMs: Long = ObcServer.STATUS_INTERVAL_MS,
        acceptLimit: Int = ObcServer.ACCEPT_LIMIT,
        preferredPort: Int = 0,
    ) = ObcServer(
        preferredPort = preferredPort,
        watchdogMs = watchdogMs,
        statusIntervalMs = statusIntervalMs,
        acceptLimit = acceptLimit,
        peerFilter = peerFilter,
        log = { logLines += it },
    ).also { servers += it }

    private fun connect(port: Int) = Socket(InetAddress.getLoopbackAddress(), port).apply {
        soTimeout = 2_000
        tcpNoDelay = true
        sockets += this
    }

    private fun Socket.readBytes(n: Int): ByteArray {
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = getInputStream().read(out, got, n - got)
            if (r < 0) throw IOException("closed after $got bytes")
            got += r
        }
        return out
    }

    /** True when the server closed this socket (EOF) within the timeout. */
    private fun Socket.closedByServer(): Boolean = try {
        getInputStream().read() < 0
    } catch (e: SocketTimeoutException) {
        false
    } catch (e: IOException) {
        true // reset
    }

    private fun Socket.quiet(ms: Int): Boolean {
        soTimeout = ms
        return try {
            getInputStream().read()
            false
        } catch (e: SocketTimeoutException) {
            true
        } finally {
            soTimeout = 2_000
        }
    }

    private fun eventually(timeoutMs: Long = 3_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (check()) return
            Thread.sleep(20)
        }
        assertTrue("condition not met in $timeoutMs ms; log:\n${logLines.joinToString("\n")}", check())
    }

    private val status = byteArrayOf(0x02, 0xFF.toByte(), 0x01)
    private val myWhoosh = byteArrayOf(0x04, 0x01, 0x08) + "mywhoosh".toByteArray() + byteArrayOf(0x05) + "5.7.0".toByteArray() + byteArrayOf(0x02, 0x01, 0x02)

    @After fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        servers.forEach { it.stop() }
    }

    @Test fun statusOnConnect() {
        val s = server()
        val port = s.start()
        val app = connect(port)
        assertArrayEquals(status, app.readBytes(3))
        eventually { s.status.value.clients == 1 }
        assertTrue(s.status.value.running)
        assertEquals(port, s.status.value.port)
    }

    @Test fun statusRepeats() {
        val s = server(statusIntervalMs = 300)
        val app = connect(s.start())
        assertArrayEquals(status, app.readBytes(3))
        assertArrayEquals(status, app.readBytes(3))
        assertArrayEquals(status, app.readBytes(3))
    }

    @Test fun twoClientsGetEveryFrameThirdIsRejected() = runBlocking {
        val s = server()
        val port = s.start()
        val a = connect(port)
        val b = connect(port)
        a.readBytes(3)
        b.readBytes(3)
        eventually { s.status.value.clients == 2 }
        val c = connect(port)
        assertTrue("third client closed", c.closedByServer())
        assertEquals(2, s.status.value.clients)

        val ids = s.send(ObcFrames.press(ShiftDir.UP))
        assertEquals(2, ids.size)
        assertArrayEquals(ObcFrames.press(ShiftDir.UP), a.readBytes(3))
        assertArrayEquals(ObcFrames.press(ShiftDir.UP), b.readBytes(3))
    }

    @Test fun slotFreesWhenClientLeaves() {
        val s = server()
        val port = s.start()
        val a = connect(port)
        connect(port).readBytes(3)
        a.readBytes(3)
        eventually { s.status.value.clients == 2 }
        a.close()
        eventually { s.status.value.clients == 1 }
        connect(port).readBytes(3)
        eventually { s.status.value.clients == 2 }
    }

    @Test fun appInfoSplitOverWrites() {
        val s = server()
        val app = connect(s.start())
        app.readBytes(3)
        val out = app.getOutputStream()
        out.write(myWhoosh, 0, 5)
        out.flush()
        Thread.sleep(50)
        assertEquals(null, s.status.value.appId)
        out.write(myWhoosh, 5, myWhoosh.size - 5)
        out.flush()
        eventually { s.status.value.appId == "mywhoosh" }
    }

    @Test fun keepAlivesAndAppInfoCombined() {
        val s = server()
        val app = connect(s.start())
        app.readBytes(3)
        app.getOutputStream().write(byteArrayOf(0x00) + myWhoosh + byteArrayOf(0x00, 0x03, 0x01, 0x00, 0x00))
        eventually { s.status.value.appId == "mywhoosh" }
        assertEquals(1, s.status.value.clients)
    }

    @Test fun unknownTypeKeepsConnection() {
        val s = server()
        val app = connect(s.start())
        app.readBytes(3)
        app.getOutputStream().write(byteArrayOf(0x7E, 0x01, 0x02))
        Thread.sleep(100)
        app.getOutputStream().write(myWhoosh)
        eventually { s.status.value.appId == "mywhoosh" }
        assertEquals(1, s.status.value.clients)
    }

    @Test fun watchdogClosesSilentClientAfterKeepAlive() {
        val s = server(watchdogMs = 400)
        val app = connect(s.start())
        app.readBytes(3)
        app.getOutputStream().write(byteArrayOf(0x00))
        eventually { s.status.value.clients == 1 }
        assertTrue(app.closedByServer())
        eventually { s.status.value.clients == 0 }
    }

    @Test fun keepAlivesKeepClientOpen() {
        val s = server(watchdogMs = 400)
        val app = connect(s.start())
        app.readBytes(3)
        repeat(8) {
            app.getOutputStream().write(byteArrayOf(0x00))
            Thread.sleep(150)
        }
        assertEquals(1, s.status.value.clients)
    }

    @Test fun noWatchdogWithoutKeepAlive() {
        // Apps that never send keep-alives (not in the spec) are not closed for silence.
        val s = server(watchdogMs = 200)
        val app = connect(s.start())
        app.readBytes(3)
        assertTrue(app.quiet(800))
        assertEquals(1, s.status.value.clients)
    }

    @Test fun peerFilterRejects() {
        val s = server(peerFilter = { false })
        val app = connect(s.start())
        assertTrue(app.closedByServer())
        assertEquals(0, s.status.value.clients)
    }

    @Test fun defaultPeerFilter() {
        fun local(a: String) = ObcServer.isLocalPeer(InetAddress.getByName(a))
        assertTrue(local("192.168.178.20"))
        assertTrue(local("10.0.0.5"))
        assertTrue(local("172.16.1.1"))
        assertTrue(local("169.254.10.1"))
        assertTrue(local("fe80::1"))
        assertTrue(local("fd12:3456::1"))
        assertFalse(local("8.8.8.8"))
        assertFalse(local("2001:db8::1"))
        assertFalse(local("127.0.0.1"))
    }

    @Test fun acceptRateLimit() {
        val s = server(acceptLimit = 2)
        val port = s.start()
        val a = connect(port)
        a.readBytes(3)
        a.close()
        val b = connect(port)
        b.readBytes(3)
        b.close()
        val c = connect(port)
        assertTrue("third connection within the window is closed", c.closedByServer())
    }

    @Test fun releaseOnlyToClientsThatGotThePress() = runBlocking {
        val s = server()
        val port = s.start()
        val a = connect(port)
        a.readBytes(3)
        eventually { s.status.value.clients == 1 }
        val pressed = s.send(ObcFrames.press(ShiftDir.DOWN))
        assertArrayEquals(ObcFrames.press(ShiftDir.DOWN), a.readBytes(3))
        // The app goes away between press and release, a new one connects.
        a.close()
        eventually { s.status.value.clients == 0 }
        val b = connect(port)
        b.readBytes(3)
        eventually { s.status.value.clients == 1 }
        val released = s.send(ObcFrames.release(ShiftDir.DOWN), only = pressed)
        assertEquals(emptySet<Long>(), released)
        assertTrue("new client got no release", b.quiet(300))
    }

    @Test fun pressAndReleaseAreSeparateFrames() = runBlocking {
        val s = server()
        val app = connect(s.start())
        app.readBytes(3)
        eventually { s.status.value.clients == 1 }
        val ids = s.send(ObcFrames.press(ShiftDir.UP))
        s.send(ObcFrames.release(ShiftDir.UP), only = ids)
        assertArrayEquals(byteArrayOf(0x01, 0x01, 0x01, 0x01, 0x01, 0x00), app.readBytes(6))
    }

    @Test fun closeClientsKeepsListening() {
        val s = server()
        val port = s.start()
        val a = connect(port)
        a.readBytes(3)
        eventually { s.status.value.clients == 1 }
        s.closeClients("test")
        assertTrue(a.closedByServer())
        eventually { s.status.value.clients == 0 }
        assertTrue(s.status.value.running)
        connect(port).readBytes(3)
    }

    @Test fun stopClosesEverything() = runBlocking {
        val s = server()
        val port = s.start()
        val a = connect(port)
        a.readBytes(3)
        s.stop()
        assertTrue(a.closedByServer())
        assertFalse(s.status.value.running)
        assertEquals(emptySet<Long>(), s.send(ObcFrames.press(ShiftDir.UP)))
        // Restart works, on a new session.
        val port2 = s.start()
        connect(port2).readBytes(3)
        eventually { s.status.value.clients == 1 }
        assertTrue(port2 > 0 && port > 0)
    }

    @Test fun busyPortFallsBack() {
        ServerSocket(0).use { taken ->
            val s = server(preferredPort = taken.localPort)
            val port = s.start()
            assertNotEquals(taken.localPort, port)
            connect(port).readBytes(3)
        }
    }

    @Test fun preferredPortIsUsedWhenFree() {
        val free = ServerSocket(0).use { it.localPort }
        val s = server(preferredPort = free)
        assertEquals(free, s.start())
    }

    @Test fun startTwiceReturnsSamePort() {
        val s = server()
        assertEquals(s.start(), s.start())
    }
}
