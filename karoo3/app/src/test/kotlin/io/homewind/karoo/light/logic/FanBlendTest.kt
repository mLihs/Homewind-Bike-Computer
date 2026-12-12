package io.homewind.karoo.light.logic

import io.homewind.karoo.core.FanMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The cases of the Homewind firmware's `tests/fan_blend_test.cpp`, on the Kotlin port.
 * The command stage in [Rig] mirrors `FanHRAdapter` (3 s tick, 3 % deadband, OFF at once on fail-safe).
 */
class FanBlendTest {
    private data class Cmd(val t: Int, val on: Boolean, val pct: Int)

    /** HR = 95 + 70 × P/FTP, 8 s delay, τ 60 s up / 120 s down. */
    private class HrModel {
        private val buf = ArrayDeque(List(8) { 0.0 })
        private var hr = 95.0

        fun step(w: Double): Int {
            buf.addLast(w)
            val pd = buf.removeFirst()
            val target = 95.0 + 70.0 * min(pd, 1.2 * FTP) / FTP
            val tau = if (target > hr) 60.0 else 120.0
            hr += (target - hr) * (1.0 - exp(-1.0 / tau))
            return (hr + 0.5).toInt()
        }
    }

    private class Rig(mode: FanMode, minHr: Int = 110, maxHr: Int = 170) {
        val blend = FanBlend()
        var input = FanBlendInput(mode = mode, ftpW = FTP, minHr = minHr, maxHr = maxHr, maxPct = MAX, powerConfigured = true)
        private val hrBuf = ArrayDeque<Int>()
        val cmds = mutableListOf<Cmd>()
        var last = FanBlendOutput()
        private var sentOn = false
        private var sent = 0
        private var lastTick = -1000
        var failsafeEdges = 0

        private fun send(t: Int, on: Boolean, pct: Int) {
            sentOn = on
            sent = if (on) pct else 0
            cmds += Cmd(t, on, sent)
        }

        /** [hr]: [NO_HR] = HR missing. [fresh]: a new power sample this second. */
        fun step(t: Int, watts: Double, fresh: Boolean, hr: Int, cadence: Int = 0) {
            val now = T0 + t * 1000L
            if (fresh) blend.onPowerSample(now, watts.roundToInt(), input.ftpW)
            if (cadence > 0) blend.onCadence(now, cadence)
            input = if (hr == NO_HR) {
                hrBuf.clear()
                input.copy(hrValid = false, hrUsed = 0)
            } else {
                hrBuf.addLast(hr)
                if (hrBuf.size > 5) hrBuf.removeFirst()
                input.copy(hrValid = true, hrUsed = (hrBuf.sum() + hrBuf.size / 2) / hrBuf.size)
            }
            input = input.copy(powerFresh = fresh)
            last = blend.update(now, input)
            if (last.failsafeEntered) failsafeEdges++
            if (last.failsafe) {
                if (sentOn) send(t, false, 0)
                return
            }
            if (t - lastTick < 3) return
            lastTick = t
            if (!last.on) {
                if (sentOn) send(t, false, 0)
                return
            }
            val db = if (last.pct <= 3 || sent <= 3) 1 else 3
            if (!sentOn || abs(last.pct - sent) >= db) send(t, true, last.pct)
        }

        fun sentAt(t: Int): Int {
            var pct = 0
            for (c in cmds) {
                if (c.t > t) break
                pct = if (c.on) c.pct else 0
            }
            return pct
        }

        fun offAfter(t0: Int): Int = cmds.firstOrNull { !it.on && it.t >= t0 }?.let { it.t - t0 } ?: -1
    }

    private enum class HrSrc { MODEL, MISSING, LOW }

    private fun ride(
        mode: FanMode, p: List<Double>, src: HrSrc, staleFrom: Int = -1, cadence: List<Int>? = null,
        minHr: Int = 110, maxHr: Int = 170,
    ): Rig {
        val rig = Rig(mode, minHr, maxHr)
        val model = HrModel()
        for (t in p.indices) {
            val m = model.step(p[t])
            val hr = when (src) { HrSrc.MODEL -> m; HrSrc.LOW -> 100; HrSrc.MISSING -> NO_HR }
            rig.step(t, p[t], staleFrom < 0 || t < staleFrom, hr, cadence?.get(t) ?: 0)
        }
        return rig
    }

    private fun midRide(mode: FanMode, powerOffFrom: Int, powerOffTo: Int, hrOffFrom: Int, stopAt: Int, end: Int): Rig {
        val rig = Rig(mode, 110, 190)
        val model = HrModel()
        for (t in 0 until end) {
            val w = if (t < stopAt) FTP.toDouble() else 0.0
            val hr = model.step(w)
            rig.step(t, w, !(t >= powerOffFrom && t < powerOffTo), if (t < hrOffFrom) hr else NO_HR)
        }
        return rig
    }

    private fun largestStep(rig: Rig, from: Int, to: Int, up: Boolean): Int =
        (from until to).maxOf { t -> (rig.sentAt(t + 1) - rig.sentAt(t)).let { if (up) it else -it } }.coerceAtLeast(0)

    private fun cmdsFrom(rig: Rig, t0: Int) = rig.cmds.filter { it.t >= t0 }

    @Test
    fun stepResponse() {
        val rig = Rig(FanMode.HYBRID)
        val p = seg(120 to 150.0, 60 to 300.0)
        var t95 = -1
        for (t in p.indices) {
            rig.step(t, p[t], true, NO_HR)
            val target = 150 + 0.95 * (min(300.0, 1.05 * FTP) - 150)
            if (t >= 120 && t95 < 0 && rig.blend.powerFiltered >= target) t95 = t - 120
        }
        assertTrue(t95 in 0..13)
    }

    @Test
    fun sampleGaps() {
        val b = FanBlend()
        b.onPowerSample(T0, 0, FTP)
        var t = 0L
        var err = 0f
        for (g in intArrayOf(1, 7, 12, 3, 9, 2, 12, 5, 11, 4)) {
            t += g * 1000L
            b.onPowerSample(T0 + t, 200, FTP)
            val expect = 200.0f * (1.0f - exp(-t.toFloat() / 4000.0f))
            err = max(err, abs(b.powerFiltered - expect))
        }
        assertTrue(err < 0.5f)
    }

    @Test
    fun sprint() {
        val rig = Rig(FanMode.HYBRID)
        val p = seg(900 to 150.0, 10 to 800.0, 240 to 150.0)
        var back = -1
        var peak = 0f
        for (t in p.indices) {
            rig.step(t, p[t], true, 100)
            peak = max(peak, rig.blend.powerFiltered)
            if (t > 910 && back < 0 && rig.blend.powerFiltered < FanConst.MIN_W_FACTOR * FTP) back = t - 910
        }
        assertTrue(peak > FanConst.MIN_W_FACTOR * FTP) // the sprint did raise the filtered power
        assertTrue(peak <= FanConst.MAX_W_FACTOR * FTP + 0.01f) // clamped to maxW
        assertTrue(back in 10..90)
    }

    @Test
    fun afterBlock() {
        val model = ride(FanMode.HYBRID, block(), HrSrc.MODEL)
        assertTrue(model.sentAt(360) >= 55)

        val low = ride(FanMode.HYBRID, block(), HrSrc.LOW)
        assertTrue(low.sentAt(300) >= 80)
        val fallTick = FanConst.FALL_RATE_PER_MIN * MAX / 60.0 * 3
        for (t in 300 until 599) {
            val a = low.sentAt(t)
            val b = low.sentAt(t + 1)
            assertFalse("t=$t", a - b > fallTick + 3 && !(b == 0 && a <= FanConst.MIN_SPEED_PCT + 3))
        }
        assertEquals(0, low.sentAt(599))
    }

    /** Cool-down −2..+2 sets the fall rate: 30 / 25 / 20 / 15 / 10 % of full scale per minute. */
    @Test
    fun cooldown() {
        assertEquals(FanConst.FALL_RATE_PER_MIN, FanConst.fallRatePerMin(0), 1e-6f)
        assertEquals(0.30f, FanConst.fallRatePerMin(-2), 1e-6f)
        assertEquals(0.10f, FanConst.fallRatePerMin(2), 1e-6f)
        assertEquals(0.10f, FanConst.fallRatePerMin(5), 1e-6f) // clamped
        var prevOff = -1
        for (c in FanConst.COOLDOWN_MIN..FanConst.COOLDOWN_MAX) {
            val rig = Rig(FanMode.HYBRID)
            rig.input = rig.input.copy(cooldown = c)
            val p = seg(60 to 0.0, 240 to FTP.toDouble(), 600 to 0.0)
            for (t in p.indices) rig.step(t, p[t], true, 100)
            val drop = (rig.sentAt(300) - rig.sentAt(360)).toDouble()
            val expect = FanConst.fallRatePerMin(c) * MAX
            assertTrue(abs(drop - expect) <= 2) // 3 s ticks and 3 % deadband steps
            val off = rig.offAfter(300)
            assertTrue(off > prevOff) // longer cool-down switches off later
            prevOff = off
        }
    }

    @Test
    fun powerDropoutMidRide() {
        // Power meter disconnected 600..900 s: Smart behaviour without a drop faster than the fall rate;
        // when it is back, the fans behave as for a meter connected at that moment.
        val rig = midRide(FanMode.HYBRID, 600, 900, NEVER, NEVER, 1200)
        val smart = midRide(FanMode.SMART, 600, 900, NEVER, NEVER, 1200)
        val late = midRide(FanMode.HYBRID, 0, 900, NEVER, NEVER, 1200)
        val fallTick = FanConst.FALL_RATE_PER_MIN * MAX / 60.0 * 3
        assertTrue(rig.sentAt(599) > smart.sentAt(599) + 10) // power dominated before the dropout
        assertTrue(largestStep(rig, 599, 899, false) <= fallTick + 3)
        assertTrue(abs(rig.sentAt(899) - smart.sentAt(899)) <= 3)
        assertEquals(cmdsFrom(late, 900), cmdsFrom(rig, 900))
        assertTrue(abs(rig.sentAt(1199) - rig.sentAt(599)) <= 1)
    }

    @Test
    fun hrLossWhilePedalling() {
        // HR lost at 600 s while pedalling: the fans run as in a ride without HR; fail-safe only
        // when pedalling stops (900 s, the trainer keeps sending 0 W).
        val rig = midRide(FanMode.HYBRID, NEVER, NEVER, 600, 900, 1100)
        val noHr = midRide(FanMode.HYBRID, NEVER, NEVER, 0, 900, 1100)
        assertEquals(noHr.cmds, rig.cmds)
        assertTrue(rig.offAfter(600) in 359..364)
        assertEquals(1, rig.failsafeEdges)
    }

    @Test
    fun dismount() {
        for (stale in listOf(false, true)) {
            // HR and pedalling end together at 900 s; the trainer keeps sending 0 W or stops sending.
            val gone = midRide(FanMode.HYBRID, if (stale) 900 else NEVER, NEVER, 900, 900, 1100)
            assertTrue(gone.offAfter(900) in 59..64)
            assertEquals(1, gone.failsafeEdges)
            assertEquals(0, gone.sentAt(1099))
            // Strap still connected: no fail-safe; the fall rate, then the HR hold band, switches off.
            val strapOn = midRide(FanMode.HYBRID, if (stale) 900 else NEVER, NEVER, NEVER, 900, 1500)
            assertEquals(0, strapOn.failsafeEdges)
            assertTrue(strapOn.offAfter(900) > 200)
        }
    }

    @Test
    fun presenceEnds() {
        val fresh = ride(FanMode.HYBRID, block(), HrSrc.MISSING)
        assertTrue(fresh.offAfter(300) in 59..64)
        val stale = ride(FanMode.HYBRID, block(), HrSrc.MISSING, 300)
        assertTrue(stale.offAfter(300) in 59..64)
    }

    @Test
    fun cadencePresence() {
        val cad = List(600) { if (it < 420) 80 else 0 }
        val meter = ride(FanMode.HYBRID, block(), HrSrc.MISSING, -1, cad)
        assertTrue(meter.offAfter(300) in 179..184)
        val csc = ride(FanMode.HYBRID, block(), HrSrc.MISSING, 300, cad)
        assertTrue(csc.offAfter(300) in 179..184)
    }

    @Test
    fun coasting() {
        val p = seg(120 to 200.0, 10 to 0.0, 60 to 200.0)
        val fresh = ride(FanMode.HYBRID, p, HrSrc.MISSING)
        assertTrue(fresh.sentAt(119) > 0)
        assertTrue(fresh.offAfter(60) < 0)
        val stale = Rig(FanMode.HYBRID)
        for (t in p.indices) stale.step(t, p[t], !(t >= 120 && t < 130), NO_HR)
        assertTrue(stale.sentAt(119) > 0)
        assertTrue(stale.offAfter(60) < 0)
    }

    @Test
    fun intervalBand() {
        val rig = ride(FanMode.HYBRID, intervals3030(), HrSrc.MISSING)
        val sent = (240 until 660).map { rig.sentAt(it) }
        assertTrue(sent.max() - sent.min() <= 20)
        assertTrue(sent.min() >= FanConst.MIN_SPEED_PCT)
    }

    /** While Hold, a new effort above the held level raises the fan within one tick and never drops first. */
    @Test
    fun holdReact() {
        val p = seg(60 to 0.5 * FTP).toMutableList()
        repeat(5) { p += seg(30 to 1.4 * FTP, 30 to 0.4 * FTP) }
        // HR below minHR: power alone drives the fan, so Hold is the pure fall rate.
        val rig = ride(FanMode.HYBRID, p, HrSrc.LOW)
        for (i in 1 until 5) {
            val rise = 60 + i * 60
            val base = rig.sentAt(rise - 1)
            assertTrue(base > FanConst.MIN_SPEED_PCT)
            val window = (rise..rise + 6).map { rig.sentAt(it) }
            assertTrue(window.min() >= base) // no drop before the rise
            assertTrue(window.indexOfFirst { it > base } in 0..3) // ≤ one command tick
        }

        fun spikeIgnored(lead: (Rig) -> Unit, hr: Int, watts: Double) {
            val rig2 = Rig(FanMode.HYBRID)
            lead(rig2)
            val t0 = 180
            val base = rig2.sentAt(t0 - 1)
            for (t in t0 until t0 + 3) rig2.step(t, 400.0, true, hr)
            for (t in t0 + 3 until 240) rig2.step(t, watts, true, hr)
            assertTrue((t0 until 240).maxOf { rig2.sentAt(it) } <= base)
        }
        // A short spike at the HR level stays ignored.
        spikeIgnored({ r -> for (t in 0 until 180) r.step(t, 100.0, true, 130); assertTrue(r.sentAt(179) >= FanConst.MIN_SPEED_PCT) }, 130, 100.0)
        // Same spike right after the smoothed HR fell by 1 bpm: the fall rate holds the fan, but
        // power never led, so the spike stays ignored.
        spikeIgnored({ r ->
            for (t in 0 until 177) r.step(t, 100.0, true, 131)
            for (t in 177 until 180) r.step(t, 100.0, true, 130)
            assertEquals(FanDominant.HOLD, r.last.dominant)
        }, 130, 100.0)
        // Near minHR with power never on the map: the 0.02 margin must not seed.
        spikeIgnored({ r ->
            for (t in 0 until 177) r.step(t, 100.0, true, 111)
            for (t in 177 until 180) r.step(t, 100.0, true, 110)
        }, 110, 100.0)

        // After a 4-min FTP block the HR model can sit slightly above s_pw; the next sprint must
        // still seed because power had reached the held level.
        for (recW in listOf(0.4 * FTP, 0.0)) {
            val afterBlock = seg(60 to 0.0, 240 to FTP.toDouble(), 120 to recW, 10 to 2.0 * FTP, 60 to 0.4 * FTP)
            val blockRig = ride(FanMode.HYBRID, afterBlock, HrSrc.MODEL)
            val sprint = 420
            val held = blockRig.sentAt(sprint - 1)
            assertTrue(held > FanConst.MIN_SPEED_PCT)
            val window = (sprint..sprint + 6).map { blockRig.sentAt(it) }
            assertTrue(window.min() >= held)
            assertTrue(window.indexOfFirst { it > held } in 0..3)
        }

        // An early surge must not leave a peak that seeds a later HR-only Hold.
        val stale = Rig(FanMode.HYBRID)
        for (t in 0 until 30) stale.step(t, 300.0, true, 140)
        for (t in 30 until 130) stale.step(t, 200.0, true, 152)
        for (t in 130 until 133) stale.step(t, 200.0, true, 151)
        assertEquals(FanDominant.HOLD, stale.last.dominant)
        val staleBase = stale.sentAt(132)
        for (t in 133 until 136) stale.step(t, 400.0, true, 151)
        for (t in 136 until 190) stale.step(t, 200.0, true, 151)
        assertTrue((133 until 190).maxOf { stale.sentAt(it) } <= staleBase)
    }

    @Test
    fun smartShaping() {
        val rig = Rig(FanMode.SMART)
        val model = HrModel()
        val p = block()
        var hrAt420 = 0
        for (t in p.indices) {
            rig.step(t, p[t], true, model.step(p[t]))
            if (t == 420) hrAt420 = rig.input.hrUsed
        }
        val unshaped = max(if (hrAt420 >= 110) (hrAt420 - 110) * MAX / 60 else 0, FanConst.MIN_SPEED_PCT)
        assertTrue(rig.sentAt(420) >= unshaped + 10)
    }

    @Test
    fun failsafe() {
        val smart = Rig(FanMode.SMART)
        for (t in 0 until 150) smart.step(t, 0.0, true, if (t < 100) 130 else NO_HR)
        assertEquals(0, smart.offAfter(100))
        assertEquals(1, smart.failsafeEdges)
        assertEquals(FanDominant.FAILSAFE, smart.last.dominant)

        val hybrid = ride(FanMode.HYBRID, seg(300 to FTP.toDouble(), 120 to 0.0, 60 to 100.0), HrSrc.MISSING)
        assertTrue(hybrid.offAfter(300) >= 0)
        assertFalse(hybrid.cmds.any { it.t >= 420 && it.on })
    }

    @Test
    fun seed() {
        val rig = Rig(FanMode.SMART)
        rig.input = rig.input.copy(hrValid = true, hrUsed = 130)
        rig.blend.seed(true, 69, MAX)
        rig.blend.update(T0, rig.input) // first update: no elapsed time
        rig.step(1, 0.0, true, 130)
        assertTrue(rig.last.on)
        assertTrue(rig.last.pct in 67..69)
        assertEquals(FanDominant.HOLD, rig.last.dominant)

        // Seed after a long gap since the last update: the gap must not eat the seed.
        val gap = Rig(FanMode.SMART)
        gap.step(0, 0.0, true, 130)
        gap.blend.seed(true, 69, MAX)
        gap.step(3600, 0.0, true, 130)
        assertTrue(gap.last.pct in 67..69)
        assertEquals(FanDominant.HOLD, gap.last.dominant)
    }

    /** Minus: the range moves up, the fan follows at once instead of the cool-down rate. */
    @Test
    fun releaseHold() {
        for (mode in listOf(FanMode.SMART, FanMode.HYBRID)) {
            val held = Rig(mode)
            val released = Rig(mode)
            for (t in 0 until 60) {
                held.step(t, 0.0, false, 150)
                released.step(t, 0.0, false, 150)
            }
            assertTrue(held.last.pct in 60..66)
            held.input = held.input.copy(minHr = 130, maxHr = 190)
            released.input = released.input.copy(minHr = 130, maxHr = 190)
            released.blend.releaseHold()
            held.step(60, 0.0, false, 150)
            released.step(60, 0.0, false, 150)
            assertEquals(FanDominant.HOLD, held.last.dominant)
            assertTrue(held.last.pct >= 60)
            assertEquals(FanDominant.HR, released.last.dominant)
            assertTrue(released.last.pct in 30..34)
            // One-shot: later drops fall at the cool-down rate again.
            released.input = released.input.copy(minHr = 140, maxHr = 200)
            released.step(61, 0.0, false, 150)
            assertEquals(FanDominant.HOLD, released.last.dominant)
        }
    }

    @Test
    fun holdBand() {
        // From ON, HR 107 (minHR 110, margin 5) holds the fan for minutes.
        val on = Rig(FanMode.SMART)
        for (t in 0 until 60) on.step(t, 0.0, true, 140)
        for (t in 60 until 600) on.step(t, 0.0, true, 107)
        assertTrue(on.last.on)
        assertTrue(on.sentAt(599) >= FanConst.MIN_SPEED_PCT && on.sentAt(599) < FanConst.MIN_SPEED_PCT + 3)
        // From OFF, HR 107 does not switch it on.
        val off = Rig(FanMode.SMART)
        for (t in 0 until 120) off.step(t, 0.0, true, 107)
        assertFalse(off.last.on)
        assertTrue(off.cmds.isEmpty())
        // HR exactly minHR switches on.
        val edge = Rig(FanMode.SMART)
        edge.step(0, 0.0, true, 110)
        assertTrue(edge.last.on)
        assertEquals(FanConst.MIN_SPEED_PCT, edge.last.pct)
        // A bounce into the band restarts the 30 s OFF timer (HR is a 5-sample mean).
        val bounce = Rig(FanMode.SMART)
        for (t in 0 until 10) bounce.step(t, 0.0, true, 120)
        for (t in 10 until 30) bounce.step(t, 0.0, true, 100)
        for (t in 30 until 38) bounce.step(t, 0.0, true, 107)
        for (t in 38 until 60) bounce.step(t, 0.0, true, 100)
        assertTrue(bounce.last.on) // without the restart it would be OFF from t = 40
        for (t in 60 until 80) bounce.step(t, 0.0, true, 100)
        assertFalse(bounce.last.on)
    }

    @Test
    fun staleDecay() {
        val rig = Rig(FanMode.HYBRID)
        for (t in 0 until 120) rig.step(t, 200.0, true, 130)
        val before = rig.blend.powerFiltered
        for (t in 120 until 150) rig.step(t, 0.0, false, 130)
        val expect = before * exp(-30.0f / FanConst.TAU_DOWN_S) // from the last sample at t = 119
        assertTrue(abs(rig.blend.powerFiltered - expect) < 1.0f)
        rig.step(150, 0.0, true, 130)
        assertTrue(rig.blend.powerFiltered < expect)
    }

    @Test
    fun presencePreconditions() {
        for (variant in 0..1) {
            val rig = Rig(FanMode.HYBRID, 110, if (variant == 0) 170 else 130)
            rig.input = rig.input.copy(powerConfigured = variant != 0)
            for (t in 0 until 30) rig.step(t, 200.0, true, 130)
            rig.step(30, 200.0, true, NO_HR)
            assertTrue(rig.last.failsafe)
            assertTrue(rig.last.failsafeEntered)
        }
    }

    @Test
    fun powerDominant() {
        val rig = Rig(FanMode.HYBRID)
        for (t in 0 until 30) rig.step(t, FTP.toDouble(), true, 115)
        assertEquals(FanDominant.POWER, rig.last.dominant)
        assertTrue(rig.last.pct > 60)
    }

    @Test
    fun ftpZero() {
        val rig = Rig(FanMode.HYBRID)
        rig.input = rig.input.copy(ftpW = 0)
        for (t in 0 until 30) rig.step(t, 40.0, true, 100)
        assertFalse(rig.last.on)
    }

    @Test
    fun olderSampleTimestamp() {
        val b = FanBlend()
        val input = FanBlendInput(mode = FanMode.HYBRID, ftpW = FTP, hrValid = true, hrUsed = 130, powerConfigured = true, powerFresh = false)
        b.onPowerSample(T0, 0, FTP)
        b.update(T0 + 5000, input)
        b.onPowerSample(T0 + 4999, 250, FTP) // 1 ms older than the last decay point
        assertTrue(b.powerFiltered < 1.0f)
    }

    @Test
    fun presenceExpires() {
        // Pedalling once, then HR missing for longer than the presence time: no second fail-safe edge.
        val rig = Rig(FanMode.HYBRID)
        for (t in 0 until 10) rig.step(t, 200.0, true, 130)
        for (t in 10 until 400) rig.step(t, 0.0, false, NO_HR)
        assertEquals(1, rig.failsafeEdges)
    }

    @Test
    fun spanTooSmall() {
        val hybrid = ride(FanMode.HYBRID, block(), HrSrc.MODEL, -1, null, 140, 165)
        val smart = ride(FanMode.SMART, block(), HrSrc.MODEL, -1, null, 140, 165)
        assertEquals(smart.cmds, hybrid.cmds)
        assertEquals(FanMode.SMART, hybrid.last.effective)
        assertEquals(FanModeReason.SPAN_TOO_SMALL, hybrid.last.reason)
    }

    @Test
    fun effectiveMode() {
        val rig = Rig(FanMode.HYBRID)
        rig.step(0, 200.0, true, 130)
        assertEquals(FanMode.HYBRID, rig.last.effective)
        assertEquals(FanModeReason.NONE, rig.last.reason)
        assertEquals(FanPowerState.PEDALLING, rig.last.power)
        rig.step(1, 10.0, true, 130)
        assertEquals(FanPowerState.IDLE, rig.last.power)
        rig.step(2, 10.0, true, 130, 60)
        assertEquals(FanPowerState.PEDALLING, rig.last.power)
        rig.step(6, 0.0, false, 130)
        assertEquals(FanMode.SMART, rig.last.effective)
        assertEquals(FanModeReason.NO_POWER, rig.last.reason)
        assertEquals(FanPowerState.NONE, rig.last.power)
        rig.input = rig.input.copy(powerConfigured = false)
        rig.step(7, 200.0, true, 130)
        assertEquals(FanMode.SMART, rig.last.effective)
        assertEquals(FanModeReason.NO_POWER, rig.last.reason)
    }

    @Test
    fun ftpChange() {
        val rig = Rig(FanMode.HYBRID)
        for (t in 0 until 240) rig.step(t, FTP.toDouble(), true, 100)
        val pff = rig.blend.powerFiltered
        val before = rig.last.pct
        rig.input = rig.input.copy(ftpW = 350)
        rig.step(240, FTP.toDouble(), true, 100)
        assertTrue(abs(rig.blend.powerFiltered - pff) < 1.0f)
        assertTrue(rig.last.pct >= before - 1)
    }

    @Test
    fun implausiblePower() {
        val b = FanBlend()
        b.onPowerSample(T0, 200, FTP)
        val pff = b.powerFiltered
        b.onPowerSample(T0 + 1000, -5, FTP)
        b.onPowerSample(T0 + 2000, 3000, FTP)
        assertEquals(pff, b.powerFiltered)
    }

    @Test
    fun equalReadingsCount() {
        val b = FanBlend()
        b.onPowerSample(T0, 0, FTP)
        b.onPowerSample(T0 + 1000, 200, FTP)
        val first = b.powerFiltered
        b.onPowerSample(T0 + 2000, 200, FTP)
        assertTrue(b.powerFiltered > first)
    }

    private companion object {
        const val FTP = 250
        const val T0 = 5_000_000L
        const val NO_HR = -1
        const val MAX = 95
        const val NEVER = 1 shl 30

        fun seg(vararg parts: Pair<Int, Double>): List<Double> = parts.flatMap { (n, w) -> List(n) { w } }

        fun block(): List<Double> = seg(60 to 0.0, 240 to FTP.toDouble(), 300 to 0.0) // ends at t = 300

        fun intervals3030(): List<Double> {
            val p = seg(60 to 0.0).toMutableList()
            repeat(10) { p += seg(30 to 1.4 * FTP, 30 to 0.4 * FTP) }
            var lcg = 1L
            return p.map { w ->
                lcg = (lcg * 1664525L + 1013904223L) and 0xFFFFFFFFL
                val r = (lcg shr 8).toDouble() / 16777216.0 // 0..1
                w * (1.0 + (r * 2.0 - 1.0) * 0.06)
            }
        }
    }
}
