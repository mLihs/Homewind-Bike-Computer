// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// The Zwift network transport on the shared core TcpServer: one client (a new one
// replaces the old one), NetCore and the Controller run on the server's thread.
//
//  - Other threads never touch the Controller directly: they use post() or call(),
//    which run the block on that thread. Both refuse work while the transport is
//    stopped or stopping. ZwiftTarget does this for you.
//  - Exceptions on the thread are caught and counted (errorCount); the thread keeps running.
//  - Writes are non-blocking and buffered (SendBuffer); the connection is closed when the
//    backlog exceeds sendCapBytes or makes no progress for sendStallMs (the ESP32's write
//    waits with a timeout instead; NETWORK.md section 3: a failed write closes).
//  - stop(): one last controller pass (so a release given just before goes out), backlog
//    flush up to 200 ms, close, withdraw the announcement.
package io.homewind.ridecontrol.zwift.net

import io.homewind.ridecontrol.core.AnnouncementState
import io.homewind.ridecontrol.core.Announcer
import io.homewind.ridecontrol.core.NoopAnnouncer
import io.homewind.ridecontrol.core.TcpServer
import io.homewind.ridecontrol.zwift.controller.Controller
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class TcpNetTransport(
    val controller: Controller,
    val config: NetConfig = NetConfig(),
    private val identity: DeviceIdentity,
    announcer: Announcer = NoopAnnouncer(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    tickMs: Long = 5,
    private val log: ((String) -> Unit)? = null,
    sendCapBytes: Int = 16 * 1024,
    sendStallMs: Long = 2000,
    /** SO_SNDBUF for the client socket; null = system default (tests set a small one). */
    socketSendBufferBytes: Int? = null,
    /** Which peers are accepted. Default: NetConfig.localOnly (tests pass their own). */
    peerFilter: (java.net.InetAddress) -> Boolean = if (config.localOnly) TcpServer.Companion::localPeer else { _ -> true },
) {
    init {
        // One address source: the info answer and manufacturer data use controller.config.addr.
        require(identity.addr.contentEquals(controller.config.addr)) {
            "DeviceIdentity.addr must equal the Controller's Config.addr"
        }
    }

    val core = NetCore(controller, config, log)

    /** running / client / ready as one flow (emits on every change). */
    data class Status(val running: Boolean = false, val clientConnected: Boolean = false, val ready: Boolean = false)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Snapshots written by the transport thread, safe to read from any thread. */
    @Volatile var ready = false
        private set
    @Volatile var clientConnected = false
        private set

    /** NetCore's view of one server client. */
    private class ClientLink(val client: TcpServer.Client) : Link {
        override fun write(data: ByteArray): Int = if (client.write(data)) data.size else 0
        override fun close() = client.close("closed by the device")
    }

    private val handler = object : TcpServer.Handler {
        private var lastTick = Long.MIN_VALUE

        override fun onStart(port: Int) { lastTick = Long.MIN_VALUE }

        override fun onConnect(client: TcpServer.Client) {
            val l = ClientLink(client)
            client.attachment = l
            core.onClientConnected(l, client.peer)
        }

        override fun onBytes(client: TcpServer.Client, data: ByteArray, offset: Int, length: Int) {
            (client.attachment as? Link)?.let { core.onBytes(it, data, offset, length) }
        }

        override fun onDisconnect(client: TcpServer.Client, reason: String) {
            (client.attachment as? Link)?.let { core.dropLink(it, reason) }
        }

        override fun onTick(nowMs: Long) {
            if (nowMs != lastTick) {
                lastTick = nowMs
                core.loop(nowMs)
            }
            publish()
        }

        override fun onStopping(nowMs: Long) = core.loop(nowMs)

        override fun onStopped() {
            core.drop("transport stopped")
            ready = false
            clientConnected = false
            _status.value = Status()
        }
    }

    val server = TcpServer(
        handler,
        TcpServer.Config(
            port = config.port,
            maxClients = 1,
            replaceOldest = true,   // a refused peer is closed before this applies
            peerFilter = peerFilter,
            acceptLimit = config.acceptLimit,
            acceptWindowMs = config.acceptWindowMs,
            countRefused = false,   // a Zwift that keeps retrying must get back in once the window has room
            socketSendBufferBytes = socketSendBufferBytes,
            sendCapBytes = sendCapBytes,
            sendStallMs = sendStallMs,
            tickMs = tickMs,
            threadName = "hrc-net",
        ),
        announcer,
        { port -> buildAnnouncement(controller.config, config, port, identity.serialNumber, identity.macAddress) },
        clock,
        log?.let { l -> { s: String -> l("NET $s") } },
    )

    val announcementState: AnnouncementState get() = server.announcementState
    val announcementDetail: String? get() = server.announcementDetail
    val errorCount: Long get() = server.errorCount
    val boundPort: Int get() = server.boundPort
    val running: Boolean get() = server.running
    val onTransportThread: Boolean get() = server.onServerThread

    private fun publish() {
        ready = controller.ready
        clientConnected = core.clientConnected
        _status.value = Status(running = true, clientConnected = clientConnected, ready = ready)
    }

    /** See TcpServer.start (bind, thread, announcement). */
    fun start() {
        server.start()
        if (_status.value == Status()) _status.value = Status(running = true)
    }

    /** See TcpServer.stop. */
    fun stop() = server.stop()

    fun post(block: () -> Unit): Boolean = server.post(block)

    fun <T> call(timeoutMs: Long = 1000, block: () -> T): T? = server.call(timeoutMs, block)

    /** See NetCore.setTrainerData. False if stopped. */
    fun setTrainerData(powerW: Int, cadenceRpm: Int) = post { core.setTrainerData(powerW, cadenceRpm) }
}
