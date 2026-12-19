// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.ridecontrol.obc

import io.homewind.ridecontrol.core.TcpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Ported from the Karoo app (karoo3/.../shift/ObcServer.kt, 2026-12-19). The OBC protocol side is
 * unchanged; the socket I/O now runs on the library's shared [TcpServer] (one thread, one
 * selector; status, press and release frames never interleave). Differences to the Karoo app's
 * own I/O loop (kotlin/README.md):
 * - a frame the socket does not take at once is buffered (up to 16 KB, 2 s without progress)
 *   instead of closing the client at once;
 * - an exception in the OBC handling is caught and counted ([errorCount]); the server keeps running.
 * Added: [Status.buttons] and [Status.clientIds].
 *
 * OBC TCP server: MyWhoosh (or another OBC app) connects as client after finding the device by mDNS.
 * Callers post work with [send] / [closeClients] and get the result back as a suspend call.
 *
 * - Up to [maxClients] apps at once; every frame goes to all of them (spec: multiple connections).
 *   A third connection is closed at once.
 * - Status `02 FF 01` on connect and every [statusIntervalMs].
 * - RX watchdog: once a client sent a `0x00` keep-alive, no bytes for [watchdogMs] closes it
 *   (half-open connections after a Wi-Fi drop or when MyWhoosh switches controller).
 *   Clients that never send keep-alives are never closed for silence.
 * - Only local peers ([peerFilter]); at most [acceptLimit] connections per [acceptWindowMs].
 */
class ObcServer(
    private val preferredPort: Int = DEFAULT_PORT,
    private val maxClients: Int = MAX_CLIENTS,
    private val statusIntervalMs: Long = STATUS_INTERVAL_MS,
    private val watchdogMs: Long = WATCHDOG_MS,
    private val acceptLimit: Int = ACCEPT_LIMIT,
    private val acceptWindowMs: Long = ACCEPT_WINDOW_MS,
    private val peerFilter: (InetAddress) -> Boolean = Companion::isLocalPeer,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val log: (String) -> Unit = {},
    sendCapBytes: Int = 16 * 1024,
    sendStallMs: Long = 2_000,
    /** SO_SNDBUF for client sockets; null = system default (tests set a small one). */
    socketSendBufferBytes: Int? = null,
) {
    data class Status(
        val running: Boolean = false,
        val port: Int = 0,
        val clients: Int = 0,
        /** App id of a connected client that sent app info (0x04); null = none did. */
        val appId: String? = null,
        /** Connections accepted since start; rises on every new app, even when one leaves at once. */
        val connects: Long = 0,
        /** Union of the button ids the connected apps listed in app info; null = no app sent a list. */
        val buttons: Set<Int>? = null,
        /** Ids of the connected clients (as used by [send]'s `only`); unique, never reused after a restart. */
        val clientIds: Set<Long> = emptySet(),
        /** The button list of each connected client that sent one. */
        val buttonsByClient: Map<Long, Set<Int>> = emptyMap(),
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /** OBC state of one connection (the server client's attachment). */
    private class ObcClient(now: Long) {
        val parser = ObcParser()
        var appId: String? = null
        var buttons: List<Int>? = null
        var keepAliveSeen = false
        var keepAlives = 0L
        var lastRx = now
        var nextStatusAt = 0L
    }

    private val TcpServer.Client.obc: ObcClient get() = attachment as ObcClient

    private val handler: TcpServer.Handler = object : TcpServer.Handler {
        override fun onConnect(client: TcpServer.Client) {
            val now = clock()
            client.attachment = ObcClient(now)
            log("client ${client.id} connected from ${client.peer} (${server.clients.size}/$maxClients)")
            if (write(client, ObcFrames.status())) client.obc.nextStatusAt = now + statusIntervalMs
            publish()
        }

        override fun onBytes(client: TcpServer.Client, data: ByteArray, offset: Int, length: Int) {
            val c = client.obc
            c.lastRx = clock()
            val messages = c.parser.feed(data, offset, length)
            if (messages.any { it != ObcMessage.KeepAlive }) {
                log("RX client ${client.id} $length bytes: ${ObcFrames.hex(data, offset, minOf(length, LOG_BYTES))}${if (length > LOG_BYTES) " …" else ""}")
            }
            for (m in messages) {
                when (m) {
                    is ObcMessage.AppInfo -> {
                        c.appId = m.appId
                        c.buttons = m.buttons
                        log("client ${client.id} app info: id=${m.appId} version=${m.appVersion} format=${m.version} buttons=${m.buttons.joinToString(" ") { "%02X".format(it) }}")
                        publish()
                    }
                    ObcMessage.KeepAlive -> {
                        c.keepAlives++
                        c.keepAliveSeen = true
                    }
                    is ObcMessage.Haptic -> log("client ${client.id} haptic skipped")
                    is ObcMessage.Unknown -> log("client ${client.id} unknown type %02X, dropped %d bytes".format(m.type, m.dropped))
                    is ObcMessage.Overflow -> {
                        client.close("buffer cap reached (${m.buffered} bytes)")
                        return
                    }
                }
            }
        }

        override fun onDisconnect(client: TcpServer.Client, reason: String) {
            val c = client.attachment as? ObcClient
            log("client ${client.id} (${client.peer}) closed: $reason; keep-alives ${c?.keepAlives ?: 0}")
            publish()
        }

        override fun onTick(nowMs: Long) {
            for (client in server.clients) {
                val c = client.obc
                if (c.keepAliveSeen && nowMs - c.lastRx > watchdogMs) {
                    client.close("no data for ${nowMs - c.lastRx} ms after keep-alives")
                    continue
                }
                if (nowMs >= c.nextStatusAt) {
                    log("client ${client.id} keep-alives so far: ${c.keepAlives}")
                    if (write(client, ObcFrames.status())) c.nextStatusAt = nowMs + statusIntervalMs
                }
            }
        }

        override fun onStopped() {
            // Also after a fatal end of the I/O thread: no stale "running" with old clients.
            _status.value = Status()
            log("server stopped")
        }
    }

    private val server: TcpServer = TcpServer(
        handler,
        TcpServer.Config(
            port = preferredPort,
            fallbackToEphemeral = true,
            maxClients = maxClients,
            replaceOldest = false,
            peerFilter = peerFilter,
            acceptLimit = acceptLimit,
            acceptWindowMs = acceptWindowMs,
            tcpKeepAlive = true,
            socketSendBufferBytes = socketSendBufferBytes,
            sendCapBytes = sendCapBytes,
            sendStallMs = sendStallMs,
            tickMs = TICK_MS,
            finalFlushMs = 200,
            threadName = "homewind-obc-io",
            joinMs = STOP_JOIN_MS,
        ),
        clock = clock,
        log = log,
    )

    /** Exceptions caught on the I/O thread since construction. */
    val errorCount: Long get() = server.errorCount

    private val lock = Any()

    /**
     * Binds [preferredPort] (if busy: a port the system chooses) and starts the I/O thread.
     * Returns the bound port. Already running: returns the current port.
     * @throws java.io.IOException when no port can be bound.
     */
    fun start(): Int {
        synchronized(lock) {
            if (server.running) return server.boundPort
            val port = server.start()
            log("server listening on port $port" + if (port != preferredPort) " (preferred $preferredPort busy)" else "")
            _status.value = Status(running = true, port = port)
            return port
        }
    }

    /** Closes all clients and the listening socket; waits briefly for the I/O thread. */
    fun stop() {
        synchronized(lock) {
            server.stop()
            _status.value = Status()
        }
    }

    /**
     * Writes [frame] to every connected client, or only to the ids in [only] that are still
     * connected. Returns the ids it was written to (empty when not running or no client).
     */
    suspend fun send(frame: ByteArray, only: Set<Long>? = null): Set<Long> = sendQueued(frame, only)?.await() ?: emptySet()

    /**
     * Like [send], but returns as soon as the write is queued on the I/O thread (null when not
     * running): work posted after this call, e.g. a [sendLater], goes out after it.
     */
    fun sendQueued(frame: ByteArray, only: Set<Long>? = null): kotlinx.coroutines.Deferred<Set<Long>>? {
        val done = CompletableDeferred<Set<Long>>()
        val posted = server.post {
            try {
                val sent = mutableSetOf<Long>()
                for (c in server.clients) {
                    if (only != null && c.id !in only) continue
                    if (write(c, frame)) sent += c.id
                }
                done.complete(sent)
            } finally {
                done.complete(emptySet())   // no effect when already completed
            }
        }
        return if (posted) done else null
    }

    /**
     * Like [send], without waiting: queued on the I/O thread (ahead of a stop() that follows).
     * False when not running.
     */
    fun sendLater(frame: ByteArray, only: Set<Long>? = null): Boolean = server.post {
        for (c in server.clients) if (only == null || c.id in only) write(c, frame)
    }

    /** Closes all client connections; the server keeps listening. */
    fun closeClients(reason: String) {
        server.post { server.clients.forEach { it.close(reason) } }
    }

    /** Writes one whole frame (buffered if the socket does not take it at once). */
    private fun write(c: TcpServer.Client, frame: ByteArray): Boolean {
        if (!c.write(frame)) return false
        log("TX client ${c.id}: ${ObcFrames.hex(frame)}")
        return true
    }

    private fun publish() {
        if (!server.running) return
        val clients = server.clients
        val appId = clients.firstNotNullOfOrNull { (it.attachment as? ObcClient)?.appId }
        val lists = clients.mapNotNull { (it.attachment as? ObcClient)?.buttons }
        val buttons = if (lists.isEmpty()) null else lists.flatten().toSet()
        _status.value = Status(
            running = true, port = server.boundPort, clients = clients.size, appId = appId,
            connects = server.connects, buttons = buttons, clientIds = clients.map { it.id }.toSet(),
            buttonsByClient = clients.mapNotNull { c -> (c.attachment as? ObcClient)?.buttons?.let { c.id to it.toSet() } }.toMap(),
        )
    }

    companion object {
        /** IANA user range, inside the unassigned block 47101–47556 (maintainer decision 2026-12-08). */
        const val DEFAULT_PORT = 47110
        const val MAX_CLIENTS = 2
        const val STATUS_INTERVAL_MS = 30_000L
        const val WATCHDOG_MS = 12_000L
        const val ACCEPT_LIMIT = 5
        const val ACCEPT_WINDOW_MS = 10_000L

        /** Selector wake-up for status and watchdog checks. */
        private const val TICK_MS = 250L
        private const val STOP_JOIN_MS = 1_000L
        private const val LOG_BYTES = 64

        /** Site-local (10/8, 172.16/12, 192.168/16), link-local (169.254/16, fe80::/10) or IPv6 ULA (fc00::/7). */
        fun isLocalPeer(address: InetAddress): Boolean =
            address.isSiteLocalAddress || address.isLinkLocalAddress ||
                (address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC)
    }
}
