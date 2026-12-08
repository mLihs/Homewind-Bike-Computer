// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Socket

class DirectObcTargetTest {
    private class FakeAnnouncer : ServiceAnnouncer {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        override fun announce(port: Int) { events += "announce $port" }
        override fun withdraw() { events += "withdraw" }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wifi = MutableStateFlow(true)
    private val announcer = FakeAnnouncer()
    private val server = ObcServer(preferredPort = 0, peerFilter = { true })
    private val target = DirectObcTarget(server, announcer, wifi, scope, retryMs = 100)
    private val sockets = mutableListOf<Socket>()

    @After fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        target.stop()
        scope.cancel()
    }

    private fun eventually(timeoutMs: Long = 3_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (check()) return
            Thread.sleep(20)
        }
        assertTrue("condition not met: state=${target.state.value} announcer=${announcer.events}", check())
    }

    private fun connect(): Socket {
        eventually { server.status.value.running } // "No App" shows already while the server binds
        val port = server.status.value.port
        return Socket(InetAddress.getLoopbackAddress(), port).apply {
            soTimeout = 2_000
            sockets += this
            readBytes(3) // status
        }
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

    @Test fun offUntilStarted() = runBlocking {
        assertEquals(ShiftState.OFF, target.state.value)
        assertEquals(ShiftResult.OFF, target.shift(ShiftDir.UP))
        assertTrue(announcer.events.isEmpty())
    }

    @Test fun waitingThenAppThenLost() {
        target.start()
        eventually { target.state.value == ShiftState.WAITING && announcer.events.isNotEmpty() }
        assertEquals("announce ${server.status.value.port}", announcer.events.last())
        assertEquals("No App", target.state.value.text)

        val app = connect()
        eventually { target.state.value == ShiftState.app("App") }
        app.getOutputStream().write(byteArrayOf(0x04, 0x01, 0x08) + "mywhoosh".toByteArray() + byteArrayOf(0x00, 0x00))
        eventually { target.state.value == ShiftState.app("MyWhoosh") }

        app.close()
        eventually { target.state.value == ShiftState.LOST }
        assertEquals("Reconnect", target.state.value.text)
    }

    @Test fun noAppWithoutClient() = runBlocking {
        target.start()
        eventually { target.state.value == ShiftState.WAITING }
        assertEquals(ShiftResult.NO_APP, target.shift(ShiftDir.UP))
    }

    @Test fun shiftSendsPressThenRelease() = runBlocking {
        target.start()
        eventually { target.state.value == ShiftState.WAITING }
        val app = connect()
        eventually { target.state.value.kind == ShiftState.Kind.APP }
        val t0 = System.nanoTime()
        assertEquals(ShiftResult.SENT, target.shift(ShiftDir.UP))
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue("press → release pause ($elapsedMs ms)", elapsedMs >= DirectObcTarget.RELEASE_DELAY_MS)
        assertArrayEquals(byteArrayOf(0x01, 0x01, 0x01, 0x01, 0x01, 0x00), app.readBytes(6))
        assertEquals(ShiftResult.SENT, target.shift(ShiftDir.DOWN))
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x01, 0x01, 0x02, 0x00), app.readBytes(6))
    }

    @Test fun wifiDownClosesClientsAndWithdraws() = runBlocking {
        target.start()
        eventually { target.state.value == ShiftState.WAITING }
        val app = connect()
        eventually { target.state.value.kind == ShiftState.Kind.APP }

        wifi.value = false
        eventually { target.state.value == ShiftState.NO_WIFI }
        eventually { !server.status.value.running }
        assertEquals(-1, app.getInputStream().read())
        assertEquals("withdraw", announcer.events.last())
        assertEquals(ShiftResult.NO_APP, target.shift(ShiftDir.UP))

        // Wi-Fi back: server and announcement again; the app was there before → "Reconnect".
        wifi.value = true
        eventually { server.status.value.running }
        eventually { target.state.value == ShiftState.LOST }
        eventually { announcer.events.last().startsWith("announce ") }
    }

    @Test fun startsWithWifiOff() {
        wifi.value = false
        target.start()
        eventually { target.state.value == ShiftState.NO_WIFI }
        assertTrue(!server.status.value.running)
        wifi.value = true
        eventually { target.state.value == ShiftState.WAITING }
    }

    @Test fun stopEndsEverything() = runBlocking {
        target.start()
        eventually { target.state.value == ShiftState.WAITING }
        val app = connect()
        eventually { target.state.value.kind == ShiftState.Kind.APP }
        target.stop()
        assertEquals(ShiftState.OFF, target.state.value)
        assertEquals(-1, app.getInputStream().read())
        assertEquals("withdraw", announcer.events.last())
        assertEquals(ShiftResult.OFF, target.shift(ShiftDir.UP))

        // Start again: "No App" (lost is per start).
        target.start()
        eventually { target.state.value == ShiftState.WAITING }
    }
}
