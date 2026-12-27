// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// One non-blocking TCP server (java.nio) for both protocols (RIDE_CONTROL_LIB_SPEC.md
// section 3). Built from the hardened Zwift transport; the protocol plugs in a Handler.
// Each protocol gets its own instance (own port, own announcement).
//
// Threading model:
//  - Each start() creates a run: its own selector, server socket, task queue and
//    thread. That thread owns the client sockets and calls every Handler method.
//  - Other threads use post() / call(), which run the block on that thread. Both
//    refuse work while stopped or stopping; a task that post() accepted always runs.
//  - An exception in a task, a socket event, the handler, the announcer or a pass is
//    caught, logged and counted (errorCount); the thread keeps running.
//  - Writes are non-blocking. What a socket does not take is buffered (SendBuffer) and
//    written on OP_WRITE; the client is closed when its backlog exceeds sendCapBytes or
//    makes no progress for sendStallMs.
//  - stop(): Handler.onStopping (last chance to send releases), up to finalFlushMs for
//    backlogs to drain, close all clients, withdraw the announcement, close the server.
package io.homewind.ridecontrol.core

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class TcpServer(
    private val handler: Handler,
    private val config: Config = Config(),
    private val announcer: Announcer? = null,
    /** The announcement for the bound port; null = announce nothing. */
    private val announcementFor: (port: Int) -> Announcement? = { null },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val log: ((String) -> Unit)? = null,
) {
    data class Config(
        /** Port to bind; 0 = a port the system chooses. */
        val port: Int = 0,
        /** The port is busy: bind a system-chosen port instead of failing (OBC). */
        val fallbackToEphemeral: Boolean = false,
        val maxClients: Int = 1,
        /** All slots taken: true = the oldest client is closed for the new one (Zwift); false = the new one is closed (OBC). */
        val replaceOldest: Boolean = true,
        /** Only these peers are accepted. */
        val peerFilter: (InetAddress) -> Boolean = { true },
        /** At most acceptLimit connections (accepted or rejected) per acceptWindowMs; 0 = no limit. */
        val acceptLimit: Int = 0,
        val acceptWindowMs: Long = 10_000,
        /** false: only accepted connections count, so a client that keeps retrying cannot keep itself locked out. */
        val countRefused: Boolean = true,
        val tcpKeepAlive: Boolean = false,
        /** SO_SNDBUF for client sockets; null = system default (tests set a small one). */
        val socketSendBufferBytes: Int? = null,
        val sendCapBytes: Int = 16 * 1024,
        val sendStallMs: Long = 2_000,
        /** Handler.onTick at least this often. */
        val tickMs: Long = 5,
        /** On stop: how long backlogs may drain before the clients are closed. */
        val finalFlushMs: Long = 200,
        val threadName: String = "hrc-tcp",
        /** How long stop() and a following start() wait for the old thread. */
        val joinMs: Long = 3_000,
    )

    /** The protocol side. Every method runs on the server thread. */
    interface Handler {
        fun onStart(port: Int) {}
        fun onConnect(client: Client) {}
        fun onBytes(client: Client, data: ByteArray, offset: Int, length: Int) {}
        /** Called once per client, whoever closed it. */
        fun onDisconnect(client: Client, reason: String) {}
        /** Every pass of the loop (about every tickMs). */
        fun onTick(nowMs: Long) {}
        /** stop(): the clients are still open; send what must go out (releases). */
        fun onStopping(nowMs: Long) {}
        /** The run ended; no client is open any more. */
        fun onStopped() {}
    }

    /** One connection. Use only on the server thread. */
    inner class Client internal constructor(
        val id: Long,
        val peer: String,
        internal val ch: SocketChannel,
        internal val key: SelectionKey,
        private val run: Run,
    ) {
        internal val out = SendBuffer(config.sendCapBytes, config.sendStallMs)
        private val sink = SendBuffer.Sink { ch.write(it) }
        var closed = false
            internal set

        /** Protocol state of this client. */
        var attachment: Any? = null

        /** Bytes waiting in the backlog. */
        val pendingBytes: Int get() = out.pendingBytes

        /**
         * Writes one whole message, or buffers what the socket does not take now.
         * False when the client is closed, its backlog would exceed the cap or the
         * connection failed; the client is then closed (reason given to onDisconnect).
         */
        fun write(data: ByteArray): Boolean {
            if (closed || !ch.isOpen) return false
            val n = out.offer(data, clock(), sink)
            if (n != data.size) {
                closeClient(run, this, if (n == 0) "send backlog full" else "write failed")
                return false
            }
            if (out.hasPending && key.isValid) key.interestOps(SelectionKey.OP_READ or SelectionKey.OP_WRITE)
            return true
        }

        internal fun flush(): Boolean {
            val ok = out.flush(clock(), sink)
            if (ok && !out.hasPending && key.isValid) key.interestOps(SelectionKey.OP_READ)
            return ok
        }

        fun close(reason: String) = closeClient(run, this, reason)
    }

    internal class Run(val selector: Selector, val server: ServerSocketChannel, val port: Int) {
        val tasks = ConcurrentLinkedQueue<Runnable>()
        @Volatile var active = true
        @Volatile var stopping = false
        @Volatile var closed = false
        val qlock = Any()
        var announcerStarted = false
        val clients = LinkedHashMap<Long, TcpServer.Client>()   // only on the thread
        val acceptTimes = ArrayDeque<Long>()
        var accepted = 0L
        lateinit var thread: Thread
    }

    private val lock = Any()
    private val runRef = AtomicReference<Run?>(null)
    private val errors = AtomicLong(0)
    /** Client ids are unique for the life of this server object, never reused by a later run. */
    private val nextClientId = AtomicLong(1)

    @Volatile var announcementState = AnnouncementState.STOPPED
        private set
    @Volatile var announcementDetail: String? = null
        private set

    val errorCount: Long get() = errors.get()
    val boundPort: Int get() = runRef.get()?.port ?: -1
    val running: Boolean get() = runRef.get()?.let { !it.stopping } ?: false
    val onServerThread: Boolean get() = runRef.get()?.let { Thread.currentThread() === it.thread } ?: false

    private fun logLine(s: String) = log?.invoke(s)

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            errors.incrementAndGet()
            logLine("ERROR in $what: $e")
        }
    }

    /** Counts an error caught by a handler (shows in errorCount). */
    fun countError(what: String, e: Throwable) {
        errors.incrementAndGet()
        logLine("ERROR in $what: $e")
    }

    /**
     * Binds the port and starts the thread and the announcement; returns the bound port.
     * Already running: returns the current port. A previous run that is still stopping is
     * waited for (joinMs); IllegalStateException if it does not end or if called on its thread.
     * @throws IOException when no port can be bound.
     */
    fun start(): Int {
        synchronized(lock) {
            val old = runRef.get()
            if (old != null) {
                if (!old.stopping) return old.port
                check(Thread.currentThread() !== old.thread) { "start() on the server thread while it stops" }
                old.thread.join(config.joinMs)
                check(!old.thread.isAlive) { "the previous server thread did not end" }
                runRef.compareAndSet(old, null)
            }
            val srv = bind()
            val sel = try {
                Selector.open().also {
                    srv.configureBlocking(false)
                    srv.register(it, SelectionKey.OP_ACCEPT)
                }
            } catch (e: IOException) {
                srv.close()
                throw e
            }
            val run = Run(sel, srv, srv.socket().localPort)
            run.thread = Thread({ runLoop(run) }, config.threadName)
            run.thread.isDaemon = true
            runRef.set(run)
            run.tasks.add(Runnable { guarded("onStart") { handler.onStart(run.port) } })
            run.tasks.add(Runnable { startAnnouncer(run) })
            run.thread.start()
            return run.port
        }
    }

    private fun bind(): ServerSocketChannel {
        val preferred = ServerSocketChannel.open()
        try {
            preferred.socket().reuseAddress = true
            preferred.bind(InetSocketAddress(config.port))
            return preferred
        } catch (e: IOException) {
            preferred.close()
            if (!config.fallbackToEphemeral || config.port == 0) throw e
            logLine("port ${config.port} busy ($e), binding a system-chosen port")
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

    /** See the class comment. Waits up to joinMs for the thread (not when called on it). */
    fun stop() {
        val run: Run
        synchronized(lock) {
            run = runRef.get() ?: return
            synchronized(run.qlock) {
                if (!run.stopping && !run.closed) {
                    run.stopping = true
                    run.tasks.add(Runnable { stopRun(run) })   // after every task accepted so far
                }
            }
            run.selector.wakeup()
        }
        if (Thread.currentThread() !== run.thread) run.thread.join(config.joinMs)
    }

    /** Runs block on the server thread (soon, in order). False if stopped or stopping. */
    fun post(block: () -> Unit): Boolean {
        val run = runRef.get() ?: return false
        return enqueue(run, Runnable(block))
    }

    private fun enqueue(run: Run, r: Runnable): Boolean {
        synchronized(run.qlock) {
            if (run.stopping || run.closed) return false
            run.tasks.add(r)
        }
        run.selector.wakeup()
        return true
    }

    /**
     * Runs block on the server thread and returns its result (directly when already there).
     * Null, without throwing, if stopped or stopping, the block threw, or no result in timeoutMs.
     */
    fun <T> call(timeoutMs: Long = 1000, block: () -> T): T? {
        val run = runRef.get() ?: return null
        if (Thread.currentThread() === run.thread) {
            return try { block() } catch (e: Exception) { countError("call", e); null }
        }
        val task = FutureTask(Callable(block))
        if (!enqueue(run, task)) return null
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            task.cancel(false)
            if (e !is java.util.concurrent.CancellationException) countError("call", e)
            null
        }
    }

    /** The open clients of the current run, oldest first. Only on the server thread. */
    val clients: List<Client> get() = runRef.get()?.clients?.values?.toList() ?: emptyList()

    /** Connections accepted since start() (only on the server thread). */
    val connects: Long get() = runRef.get()?.accepted ?: 0L

    // --- server thread -----------------------------------------------------------------

    private fun startAnnouncer(run: Run) {
        val a = announcer ?: return
        val ann = try {
            announcementFor(run.port)
        } catch (e: Exception) {
            countError("announcement", e)
            null
        } ?: return
        a.setListener { s, d -> announcementState = s; announcementDetail = d }
        announcementState = AnnouncementState.REGISTERING
        announcementDetail = null
        run.announcerStarted = true
        try {
            a.start(ann)
        } catch (e: Exception) {
            countError("announcer start", e)
            announcementState = AnnouncementState.FAILED
            announcementDetail = e.toString()
        }
    }

    private fun stopAnnouncer(run: Run) {
        if (!run.announcerStarted) return
        run.announcerStarted = false
        guarded("announcer stop") { announcer?.stop() }
    }

    private fun stopRun(run: Run) {
        guarded("onStopping") { handler.onStopping(clock()) }
        // Releases may sit behind a backlog: give the sockets up to finalFlushMs to take them.
        guarded("final flush") {
            val end = clock() + config.finalFlushMs
            while (clock() < end) {
                val waiting = run.clients.values.filter { !it.closed && it.out.hasPending }
                if (waiting.isEmpty()) break
                for (c in waiting) if (!c.flush()) closeClient(run, c, "write failed")
                Thread.sleep(5)
            }
        }
        for (c in run.clients.values.toList()) guarded("close") { closeClient(run, c, "server stopped") }
        stopAnnouncer(run)
        run.active = false
    }

    private fun closeClient(run: Run, c: Client, reason: String) {
        if (c.closed) return
        c.closed = true
        c.out.clear()
        c.key.cancel()
        try { c.ch.close() } catch (_: IOException) {}
        run.clients.remove(c.id)
        logLine("client ${c.id} (${c.peer}) closed: $reason")
        guarded("onDisconnect") { handler.onDisconnect(c, reason) }
    }

    private fun runLoop(run: Run) {
        val buf = ByteBuffer.allocate(4096)
        try {
            while (run.active) {
                try {
                    run.selector.select(config.tickMs)
                } catch (e: IOException) {
                    countError("select", e)
                }
                while (run.active) {
                    val r = run.tasks.poll() ?: break
                    guarded("task") { r.run() }
                }
                if (!run.active) break
                val it = run.selector.selectedKeys().iterator()
                while (it.hasNext()) {
                    val key = it.next()
                    it.remove()
                    guarded("socket event") {
                        if (!key.isValid) return@guarded
                        if (key.isAcceptable) accept(run)
                        else {
                            val c = key.attachment() as Client
                            if (key.isWritable && !c.flush()) closeClient(run, c, "write failed")
                            if (!c.closed && key.isValid && key.isReadable) read(run, c, buf)
                        }
                    }
                }
                guarded("pass") {
                    val now = clock()
                    for (c in run.clients.values.toList()) {
                        if (c.out.stalled(now)) {
                            logLine("WARN client ${c.id} send stalled, ${c.out.pendingBytes} bytes waiting")
                            closeClient(run, c, "send stalled")
                        }
                    }
                    handler.onTick(now)
                }
            }
        } catch (t: Throwable) {
            countError("server thread (fatal)", t)
        } finally {
            // After an abnormal end: not running from the first moment on (running, post), so no
            // one takes the dying run for a live one while its clients and socket are closed.
            synchronized(run.qlock) { run.stopping = true }
            for (c in run.clients.values.toList()) guarded("close") { closeClient(run, c, "server stopped") }
            stopAnnouncer(run)
            try { run.server.close() } catch (_: IOException) {}
            try { run.selector.close() } catch (_: IOException) {}
            // From here on nothing is accepted; whatever was accepted still runs (only
            // possible after an abnormal end, since stop() queues its task last).
            synchronized(run.qlock) {
                run.closed = true
                run.stopping = true
            }
            while (true) {
                val r = run.tasks.poll() ?: break
                guarded("task after end") { r.run() }
            }
            guarded("onStopped") { handler.onStopped() }
            runRef.compareAndSet(run, null)
        }
    }

    private fun accept(run: Run) {
        val ch = run.server.accept() ?: return
        val now = clock()
        val address = (runCatching { ch.remoteAddress }.getOrNull() as? InetSocketAddress)?.address
        val peer = address?.hostAddress ?: "?"
        val limit = minOf(config.acceptLimit, MAX_ACCEPT_LIMIT)   // as the C++ server
        if (limit > 0) {
            while (run.acceptTimes.isNotEmpty() && now - run.acceptTimes.first() >= config.acceptWindowMs) run.acceptTimes.removeFirst()
        }
        val reject = when {
            limit > 0 && run.acceptTimes.size >= limit -> "too many connections (rate limit)"
            address == null -> "peer address unknown"
            !config.peerFilter(address) -> "peer not on the local network"
            run.clients.size >= config.maxClients && !config.replaceOldest -> "all ${config.maxClients} slots taken"
            else -> null
        }
        val slotsFull = reject != null && reject.startsWith("all ")
        if (limit > 0 && (reject == null || slotsFull || config.countRefused) && run.acceptTimes.size < MAX_ACCEPT_LIMIT + 1) run.acceptTimes.addLast(now)
        if (reject != null) {
            logLine("rejected $peer: $reject")
            runCatching { ch.close() }
            return
        }
        while (run.clients.size >= config.maxClients) {
            closeClient(run, run.clients.values.first(), "replaced by a new connection")
        }
        try {
            ch.configureBlocking(false)
            ch.setOption(StandardSocketOptions.TCP_NODELAY, true)
            if (config.tcpKeepAlive) ch.setOption(StandardSocketOptions.SO_KEEPALIVE, true)
            config.socketSendBufferBytes?.let { ch.setOption(StandardSocketOptions.SO_SNDBUF, it) }
            val key = ch.register(run.selector, SelectionKey.OP_READ)
            val c = Client(nextClientId.getAndIncrement(), peer, ch, key, run)
            run.accepted++
            key.attach(c)
            run.clients[c.id] = c
            logLine("client ${c.id} connected from $peer (${run.clients.size}/${config.maxClients})")
            guarded("onConnect") { handler.onConnect(c) }
        } catch (e: IOException) {
            logLine("accept of $peer failed: $e")
            runCatching { ch.close() }
        }
    }

    private fun read(run: Run, c: Client, buf: ByteBuffer) {
        buf.clear()
        val n = try {
            c.ch.read(buf)
        } catch (e: IOException) {
            closeClient(run, c, "read failed: $e")
            return
        }
        if (n < 0) {
            closeClient(run, c, "closed by the app")
            return
        }
        if (n > 0) guarded("onBytes") { handler.onBytes(c, buf.array(), 0, n) }
    }

    companion object {
        /** The accept limit's upper bound (the C++ server keeps this many times). */
        const val MAX_ACCEPT_LIMIT = 8

        /**
         * A peer on the local network: site-local (10/8, 172.16/12, 192.168/16), link-local
         * (169.254/16, fe80::/10), IPv6 unique local (fc00::/7) or loopback. For [Config.peerFilter].
         */
        fun localPeer(address: InetAddress): Boolean =
            address.isSiteLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress ||
                (address is java.net.Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC)
    }
}
