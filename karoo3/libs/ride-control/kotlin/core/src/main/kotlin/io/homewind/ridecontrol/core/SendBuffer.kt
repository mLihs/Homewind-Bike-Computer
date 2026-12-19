// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// Outgoing bytes of one non-blocking TCP connection. The ESP32's client write
// waits (with a timeout) when the send buffer is full; a non-blocking channel
// returns at once. So whole messages that the socket did not take are kept here,
// in order (framing intact), and written when the channel is writable again.
// The connection is given up when the backlog exceeds capBytes or makes no
// progress for stallMs (NETWORK.md section 3: a failed write closes).
package io.homewind.ridecontrol.core

import java.io.IOException
import java.nio.ByteBuffer

class SendBuffer(
    private val capBytes: Int = 16 * 1024,
    private val stallMs: Long = 2000,
) {
    /** Writes as much of buf as the socket takes now; returns the count; throws on a broken connection. */
    fun interface Sink {
        @Throws(IOException::class)
        fun write(buf: ByteBuffer): Int
    }

    private val queue = ArrayDeque<ByteBuffer>()
    var pendingBytes = 0
        private set
    private var lastProgressMs = 0L

    val hasPending: Boolean get() = queue.isNotEmpty()

    /**
     * Accepts a whole message. Returns data.size when it was written or buffered,
     * 0 when the backlog would exceed capBytes, -1 when the connection failed.
     */
    fun offer(data: ByteArray, nowMs: Long, sink: Sink): Int {
        if (queue.isNotEmpty()) {
            if (pendingBytes + data.size > capBytes) return 0
            queue.addLast(ByteBuffer.wrap(data.copyOf()))
            pendingBytes += data.size
            return data.size
        }
        val bb = ByteBuffer.wrap(data.copyOf())
        try {
            sink.write(bb)
        } catch (e: IOException) {
            return -1
        }
        if (bb.hasRemaining()) {
            if (bb.remaining() > capBytes) return 0
            queue.addLast(bb)
            pendingBytes = bb.remaining()
            lastProgressMs = nowMs
        }
        return data.size
    }

    /** Writes buffered bytes (on OP_WRITE). Returns false if the connection failed. */
    fun flush(nowMs: Long, sink: Sink): Boolean {
        while (queue.isNotEmpty()) {
            val bb = queue.first()
            val before = bb.remaining()
            val n = try { sink.write(bb) } catch (e: IOException) { return false }
            if (n > 0) {
                pendingBytes -= before - bb.remaining()
                lastProgressMs = nowMs
            }
            if (bb.hasRemaining()) return true
            queue.removeFirst()
        }
        return true
    }

    /** True when bytes have waited stallMs without any progress. */
    fun stalled(nowMs: Long): Boolean = queue.isNotEmpty() && nowMs - lastProgressMs >= stallMs

    fun clear() {
        queue.clear()
        pendingBytes = 0
    }
}
