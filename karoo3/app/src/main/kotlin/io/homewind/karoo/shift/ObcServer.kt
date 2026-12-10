// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

/**
 * OBC TCP server: MyWhoosh (or another OBC app) connects as client after finding the Karoo by mDNS.
 *
 * All socket I/O (accept, read, every write) runs on one thread with one selector, so status,
 * press and release frames never interleave and nothing blocks the binder or main thread.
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
) {
    data class Status(
        val running: Boolean = false,
        val port: Int = 0,
        val clients: Int = 0,
        /** App id of a connected client that sent app info (0x04); null = none did. */
        val appId: String? = null,
        /** Connections accepted since start; rises on every new app, even when one leaves at once. */
        val connects: Long = 0,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private class Client(val id: Long, val channel: SocketChannel, val peer: String, now: Long) {
        val parser = ObcParser()
        var appId: String? = null
        var keepAliveSeen = false
        var keepAlives = 0L
        var lastRx = now
        var nextStatusAt = 0L
    }

    private val lock = Any()

    /** The running server; null when stopped. A new [start] gets a new session, so an old loop never touches it. */
    private var session: Session? = null

    /**
     * Binds [preferredPort] (if busy: a port the system chooses) and starts the I/O thread.
     * Returns the bound port. Already running: returns the current port.
     * @throws IOException when no port can be bound.
     */
    fun start(): Int {
        synchronized(lock) {
            session?.let { return it.port }
            val server = bind()
            val sel = try {
                Selector.open().also {
                    server.configureBlocking(false)
                    server.register(it, SelectionKey.OP_ACCEPT)
                }
            } catch (e: IOException) {
                server.close()
                throw e
            }
            val s = Session(server, sel, server.socket().localPort)
            log("server listening on port ${s.port}" + if (s.port != preferredPort) " (preferred $preferredPort busy)" else "")
            session = s
            _status.value = Status(running = true, port = s.port)
            s.thread.start()
            return s.port
        }
    }

    /** Closes all clients and the listening socket; waits briefly for the I/O thread. */
    fun stop() {
        val s = synchronized(lock) {
            session.also {
                session = null
                _status.value = Status()
            }
        } ?: return
        s.selector.wakeup()
        if (s.thread !== Thread.currentThread()) s.thread.join(STOP_JOIN_MS)
    }

    /**
     * Writes [frame] to every connected client, or only to the ids in [only] that are still
     * connected. Returns the ids it was written to (empty when not running or no client).
     */
    suspend fun send(frame: ByteArray, only: Set<Long>? = null): Set<Long> {
        val done = CompletableDeferred<Set<Long>>()
        post(onNotRunning = { done.complete(emptySet()) }) { s ->
            val sent = mutableSetOf<Long>()
            for (c in s.clients.values.toList()) {
                if (only != null && c.id !in only) continue
                if (s.write(c, frame)) sent += c.id
            }
            done.complete(sent)
        }
        return done.await()
    }

    /** Closes all client connections; the server keeps listening. */
    fun closeClients(reason: String) {
        post(onNotRunning = {}) { s -> s.clients.values.toList().forEach { s.close(it, reason) } }
    }

    private fun post(onNotRunning: () -> Unit, command: (Session) -> Unit) {
        synchronized(lock) {
            val s = session
            if (s == null) {
                onNotRunning()
                return
            }
            // Runs on the I/O thread; if the loop ends first, it runs there with no clients left.
            s.commands.addLast { runCatching { command(s) }.onFailure { onNotRunning() } }
            s.selector.wakeup()
        }
    }

    private fun bind(): ServerSocketChannel {
        val preferred = ServerSocketChannel.open()
        try {
            preferred.setOption(StandardSocketOptions.SO_REUSEADDR, true)
            preferred.bind(InetSocketAddress(preferredPort))
            return preferred
        } catch (e: IOException) {
            preferred.close()
            log("port $preferredPort busy ($e), binding a system-chosen port")
        }
        val fallback = ServerSocketChannel.open()
        try {
            fallback.bind(InetSocketAddress(0))
        } catch (e: IOException) {
            fallback.close()
            throw e
        }
        return fallback
    }

    // ---- I/O thread ----------------------------------------------------------------------------

    private inner class Session(val server: ServerSocketChannel, val selector: Selector, val port: Int) {
        val thread = Thread(::loop, "homewind-obc-io").apply { isDaemon = true }
        val commands = ArrayDeque<() -> Unit>() // guarded by lock

        // Only touched on this session's I/O thread.
        val clients = LinkedHashMap<Long, Client>()
        private val acceptTimes = ArrayDeque<Long>()
        private var nextId = 1L
        private val readBuffer = ByteBuffer.allocate(READ_BUFFER)

        private fun current() = synchronized(lock) { session === this }

        private fun loop() {
            try {
                while (current()) {
                    selector.select(TICK_MS)
                    runCommands()
                    val keys = selector.selectedKeys().iterator()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        keys.remove()
                        if (!key.isValid) continue
                        if (key.isAcceptable) accept() else if (key.isReadable) read(key.attachment() as Client)
                    }
                    housekeeping()
                }
            } catch (e: Exception) {
                log("server loop failed: $e")
            } finally {
                clients.values.toList().forEach { close(it, "server stopped") }
                runCatching { server.close() }
                runCatching { selector.close() }
                val wasCurrent = synchronized(lock) {
                    (session === this).also { if (it) session = null }
                }
                runCommands() // pending sends complete with no clients
                if (wasCurrent || synchronized(lock) { session == null }) _status.value = Status()
                log("server on port $port stopped")
            }
        }

        private fun runCommands() {
            while (true) {
                val cmd = synchronized(lock) { commands.removeFirstOrNull() } ?: return
                cmd()
            }
        }

        private fun accept() {
            val ch = server.accept() ?: return
            val now = clock()
            val address = (runCatching { ch.remoteAddress }.getOrNull() as? InetSocketAddress)?.address
            val peer = address?.hostAddress ?: "?"
            while (acceptTimes.isNotEmpty() && now - acceptTimes.first() >= acceptWindowMs) acceptTimes.removeFirst()
            acceptTimes.addLast(now)
            val reject = when {
                acceptTimes.size > acceptLimit -> "too many connections (rate limit)"
                address == null || !peerFilter(address) -> "peer not on the local network"
                clients.size >= maxClients -> "all $maxClients slots taken"
                else -> null
            }
            if (reject != null) {
                log("rejected $peer: $reject")
                runCatching { ch.close() }
                return
            }
            try {
                ch.configureBlocking(false)
                ch.setOption(StandardSocketOptions.TCP_NODELAY, true)
                ch.setOption(StandardSocketOptions.SO_KEEPALIVE, true)
                val c = Client(nextId++, ch, peer, now)
                ch.register(selector, SelectionKey.OP_READ, c)
                clients[c.id] = c
                log("client ${c.id} connected from $peer (${clients.size}/$maxClients)")
                if (write(c, ObcFrames.status())) c.nextStatusAt = now + statusIntervalMs
                publish()
            } catch (e: IOException) {
                log("accept of $peer failed: $e")
                runCatching { ch.close() }
            }
        }

        private fun read(c: Client) {
            readBuffer.clear()
            val n = try {
                c.channel.read(readBuffer)
            } catch (e: IOException) {
                close(c, "read failed: $e")
                return
            }
            if (n < 0) {
                close(c, "closed by the app")
                return
            }
            if (n == 0) return
            c.lastRx = clock()
            val bytes = readBuffer.array()
            val messages = c.parser.feed(bytes, 0, n)
            if (messages.any { it != ObcMessage.KeepAlive }) {
                log("RX client ${c.id} $n bytes: ${ObcFrames.hex(bytes, 0, minOf(n, LOG_BYTES))}${if (n > LOG_BYTES) " …" else ""}")
            }
            for (m in messages) {
                when (m) {
                    is ObcMessage.AppInfo -> {
                        c.appId = m.appId
                        log("client ${c.id} app info: id=${m.appId} version=${m.appVersion} format=${m.version} buttons=${m.buttons.joinToString(" ") { "%02X".format(it) }}")
                        publish()
                    }
                    ObcMessage.KeepAlive -> {
                        c.keepAlives++
                        c.keepAliveSeen = true
                    }
                    is ObcMessage.Haptic -> log("client ${c.id} haptic skipped")
                    is ObcMessage.Unknown -> log("client ${c.id} unknown type %02X, dropped %d bytes".format(m.type, m.dropped))
                    is ObcMessage.Overflow -> {
                        close(c, "buffer cap reached (${m.buffered} bytes)")
                        return
                    }
                }
            }
        }

        private fun housekeeping() {
            val now = clock()
            for (c in clients.values.toList()) {
                if (c.keepAliveSeen && now - c.lastRx > watchdogMs) {
                    close(c, "no data for ${now - c.lastRx} ms after keep-alives")
                    continue
                }
                if (now >= c.nextStatusAt) {
                    log("client ${c.id} keep-alives so far: ${c.keepAlives}")
                    if (write(c, ObcFrames.status())) c.nextStatusAt = now + statusIntervalMs
                }
            }
        }

        /** Writes one whole frame; a frame that does not fit at once means the peer is stuck: close it. */
        fun write(c: Client, frame: ByteArray): Boolean {
            val buf = ByteBuffer.wrap(frame)
            try {
                c.channel.write(buf)
            } catch (e: IOException) {
                close(c, "write failed: $e")
                return false
            }
            if (buf.hasRemaining()) {
                close(c, "send buffer full")
                return false
            }
            log("TX client ${c.id}: ${ObcFrames.hex(frame)}")
            return true
        }

        fun close(c: Client, reason: String) {
            if (clients.remove(c.id) == null) return
            runCatching { c.channel.close() }
            log("client ${c.id} (${c.peer}) closed: $reason; keep-alives ${c.keepAlives}")
            publish()
        }

        private fun publish() {
            if (!current()) return
            val appId = clients.values.firstNotNullOfOrNull { it.appId }
            _status.value = Status(running = true, port = port, clients = clients.size, appId = appId, connects = nextId - 1)
        }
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
        private const val READ_BUFFER = 1024
        private const val STOP_JOIN_MS = 1_000L
        private const val LOG_BYTES = 64

        /** Site-local (10/8, 172.16/12, 192.168/16), link-local (169.254/16, fe80::/10) or IPv6 ULA (fc00::/7). */
        fun isLocalPeer(address: InetAddress): Boolean =
            address.isSiteLocalAddress || address.isLinkLocalAddress ||
                (address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC)
    }
}
