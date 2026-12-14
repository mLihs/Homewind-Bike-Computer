package io.homewind.karoo.light.fan

import io.homewind.karoo.core.FanDot
import io.homewind.karoo.light.LightLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * [FanDriver] for both brands: one [FanLink] per slot, each slot's I/O serialised, the slots in
 * parallel on the driver's own threads (one fan that does not answer does not delay the others).
 *
 * A fan that fails gets the dot ERROR and is tried again: 15 s apart for the first
 * [FAST_RETRIES] tries (the firmware's recovery interval), then every 60 s, and at once after
 * [retryNow]. When its stored address does not answer, the fan is searched on the network
 * ([FanLink.locate]) and a new address is reported through [onIpFound]. A fan that is back
 * gets the last target.
 *
 * [links]: one entry per slot, null = free or switched off in the setup.
 */
internal class SlotFanDriver(
    links: List<FanLink?>,
    /** Slots that are set up but switched off ("on/off" per fan): dot OFF, never driven. */
    private val disabled: Set<Int> = emptySet(),
    private val onIpFound: (slot: Int, ip: String) -> Unit = { _, _ -> },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val retryMs: Long = RETRY_MS,
    private val slowRetryMs: Long = SLOW_RETRY_MS,
    private val pollMs: Long = 1_000L,
    private val closeWaitMs: Long = 8_000L,
) : FanDriver {
    private class Slot(val link: FanLink) {
        val mutex = Mutex()
        @Volatile var reachable: Boolean? = null // null = not tried yet
        @Volatile var sentOn: Boolean? = null // last acknowledged power state; null = unknown
        @Volatile var sentPct: Int = 0
        @Volatile var failures = 0
        @Volatile var nextRetryAt = 0L
        @Volatile var err: FanErr? = null
    }

    private data class Target(val on: Boolean, val pct: Int)

    private val slots: List<Slot?> = List(FAN_SLOTS) { i -> links.getOrNull(i)?.let { Slot(it) } }
    private val executor: ExecutorCoroutineDispatcher = Executors.newFixedThreadPool(FAN_SLOTS) { r ->
        Thread(r, "homewind-light-fan").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + executor)
    @Volatile private var target: Target? = null
    @Volatile private var stopped = false

    private val _dots = MutableStateFlow(List(FAN_SLOTS) { i -> if (slots[i] != null || i in disabled) FanDot.OFF else FanDot.EMPTY })
    override val dots: StateFlow<List<FanDot>> = _dots.asStateFlow()

    init {
        scope.launch { recoveryLoop() }
    }

    /** Calls that still need the driver's threads; [stop] lets them finish before the threads go. */
    private val calls = AtomicInteger(0)

    private inline fun <T> inCall(block: () -> T): T {
        calls.incrementAndGet()
        try {
            return block()
        } finally {
            calls.decrementAndGet()
        }
    }

    private fun publish() {
        _dots.value = List(FAN_SLOTS) { i ->
            val s = slots[i]
            when {
                s == null -> if (i in disabled) FanDot.OFF else FanDot.EMPTY
                s.reachable == false -> FanDot.ERROR
                s.sentOn == true -> FanDot.ON
                else -> FanDot.OFF
            }
        }
    }

    override suspend fun apply(targetPct: Int, on: Boolean, force: Boolean): Boolean {
        val t = Target(on, if (on) targetPct else 0)
        return inCall {
            // Checked inside the call count: stop() waits for counted calls before it closes the threads.
            if (stopped) return false
            target = t
            withContext(executor) {
                slots.filterNotNull().map { s -> async { s.mutex.withLock { send(s, t, force) } } }.awaitAll().all { it }
            }
        }
    }

    /** Brings one fan to [t]. False when it did not acknowledge. Call with the slot's mutex held. */
    private fun send(s: Slot, t: Target, force: Boolean): Boolean {
        if (stopped) return false
        if (s.reachable == false) return false // the recovery loop brings it back and sends the target
        if (!force && s.sentOn == t.on && (!t.on || s.sentPct == t.pct)) return true
        val started = clock()
        val err = s.link.set(t.on, t.pct, s.sentOn)
        LightLog.d("fan ${s.link.ip}: ${if (t.on) "${t.pct} %" else "off"} -> ${err?.name ?: "ok"} (${clock() - started} ms)")
        if (err == null) {
            s.sentOn = t.on
            s.sentPct = t.pct
            markReachable(s)
            return true
        }
        markFailed(s, err)
        return false
    }

    private fun markReachable(s: Slot) {
        s.reachable = true
        s.failures = 0
        s.err = null
        publish()
    }

    private fun markFailed(s: Slot, err: FanErr) {
        s.reachable = false
        s.sentOn = null // unknown once it is back
        s.err = err
        s.failures++
        s.nextRetryAt = clock() + if (s.failures <= FAST_RETRIES && err != FanErr.AUTH) retryMs else slowRetryMs
        publish()
    }

    /** First contact for every fan, then the retries for fans that do not answer. */
    private suspend fun recoveryLoop() {
        while (scope.isActive && !stopped) {
            slots.forEachIndexed { index, s ->
                if (s == null) return@forEachIndexed
                if (s.mutex.isLocked) return@forEachIndexed
                val due = s.reachable == null || (s.reachable == false && clock() >= s.nextRetryAt)
                if (due) scope.launch { s.mutex.withLock { recover(index, s) } }
                else if (s.reachable == true) scope.launch { s.mutex.withLock { keepAlive(index, s) } }
            }
            delay(pollMs)
        }
    }

    private fun keepAlive(index: Int, s: Slot) {
        if (stopped || s.reachable != true) return
        val err = s.link.idle() ?: return
        LightLog.d("fan ${s.link.ip} (slot ${index + 1}): lost, ${err.name}")
        markFailed(s, err)
        s.nextRetryAt = 0L // try to get it back at once, then at the retry interval
    }

    private fun recover(index: Int, s: Slot) {
        if (stopped || s.reachable == true) return
        if (s.reachable == false && clock() < s.nextRetryAt) return
        var err = s.link.connect()
        if (err != null && err != FanErr.AUTH) {
            // The stored address does not answer: the fan may have a new one.
            val found = runCatching { s.link.locate() }.getOrNull()
            if (found != null) {
                runCatching { onIpFound(index, found) }
                err = s.link.connect()
            }
        }
        if (err != null) {
            if (s.reachable != false || s.failures < 2) LightLog.d("fan ${s.link.ip} (slot ${index + 1}): ${err.name}")
            markFailed(s, err)
            return
        }
        LightLog.d("fan ${s.link.ip} (slot ${index + 1}): reachable")
        markReachable(s)
        target?.let { send(s, it, force = true) }
    }

    override suspend fun test(slot: Int): FanTestResult {
        val s = slots.getOrNull(slot) ?: return FanTestResult(false, "No fan in this slot")
        return inCall {
            if (stopped) return FanTestResult(false, "Stopped")
            withContext(executor) {
            s.mutex.withLock {
                val wasLost = s.reachable == false
                val result = s.link.check()
                if (result.ok) {
                    markReachable(s)
                    // A fan that was lost and answers the test is back: it gets the target like after a retry.
                    if (wasLost) target?.let { send(s, it, force = true) }
                }
                result
            }
            }
        }
    }

    override fun retryNow() {
        slots.forEach { s -> if (s != null && s.reachable == false) s.nextRetryAt = 0L }
    }

    /** Error of a slot for the setup screen; null = fine or not tried. */
    fun error(slot: Int): FanErr? = slots.getOrNull(slot)?.takeIf { it.reachable == false }?.err

    override fun stop() {
        if (stopped) return
        stopped = true
        scope.cancel()
        // Close the links on the driver's threads once running I/O has ended, then the threads.
        val closer = Thread({
            for (s in slots.filterNotNull()) {
                // Under the slot's mutex, so a DISCONNECT never lands inside a command that is still
                // being written; a slot stuck in I/O is closed anyway after the wait (that ends its I/O).
                val closed = runCatching {
                    runBlocking { withTimeoutOrNull(closeWaitMs) { s.mutex.withLock { s.link.close() } } }
                }.getOrNull()
                if (closed == null) runCatching { s.link.close() }
            }
            // A call that was running ends now (its I/O is closed); it still needs a thread to return on.
            val end = System.nanoTime() + 2_000_000_000L
            while (calls.get() > 0 && System.nanoTime() < end) Thread.sleep(10)
            executor.close()
        }, "homewind-light-fan-stop")
        closer.isDaemon = true
        closer.start()
    }

    companion object {
        /** `HW_FAN_AUTO_RECOVERY_RETRY_INTERVAL_MS`. */
        const val RETRY_MS = 15_000L
        const val SLOW_RETRY_MS = 60_000L

        /** `HW_FAN_AUTO_RECOVERY_MAX_ATTEMPTS`: after these the firmware stops; Light goes on slowly. */
        const val FAST_RETRIES = 3
    }
}
