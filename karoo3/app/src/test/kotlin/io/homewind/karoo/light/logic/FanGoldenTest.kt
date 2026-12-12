package io.homewind.karoo.light.logic

import io.homewind.karoo.core.FanMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays the traces written by `karoo3/tools/light_golden/gen_fan_golden.cpp` from the Homewind
 * firmware's `FanBlend.h` and command stage: the Kotlin port must give the same output for
 * every second of every scenario.
 */
class FanGoldenTest {
    private class Row(line: String) {
        private val n = line.split(' ').filter { it != "|" && it.isNotEmpty() }.map { it.toInt() }
        val t = n[0]
        val mode = FanMode.fromWire(n[1])!!
        val minHr = n[2]
        val maxHr = n[3]
        val ftp = n[4]
        val cooldown = n[5]
        val powerConfigured = n[6] == 1
        val sample = n[7] == 1
        val watts = n[8]
        val hr = n[9]
        val cadence = n[10]
        val hrValid = n[11] == 1
        val hrUsed = n[12]
        val fresh = n[13] == 1
        val out = FanBlendOutput(
            failsafe = n[14] == 1,
            failsafeEntered = n[15] == 1,
            on = n[16] == 1,
            pct = n[17],
            dominant = FanDominant.entries[n[18]],
            effective = FanMode.fromWire(n[19])!!,
            reason = FanModeReason.entries[n[20]],
            power = FanPowerState.entries[n[21]],
        )
        val sentOn = n[22] == 1
        val sentPct = n[23]
        val commands = n[24]
        val forcedOff = n[25] == 1
    }

    private fun scenarios(): Map<String, List<Row>> {
        val text = checkNotNull(javaClass.getResourceAsStream("/light/fan_golden.txt")) { "fan_golden.txt missing" }
            .bufferedReader().readLines()
        val all = LinkedHashMap<String, MutableList<Row>>()
        var current: MutableList<Row>? = null
        for (line in text) {
            if (line.startsWith("# ")) current = all.getOrPut(line.substring(2)) { mutableListOf() }
            else if (line.isNotBlank()) current!!.add(Row(line))
        }
        return all
    }

    @Test
    fun fanBlendMatchesTheFirmware() {
        val all = scenarios()
        assertTrue(all.size >= 20)
        for ((name, rows) in all) {
            val blend = FanBlend()
            var mode = FanMode.PURE
            var lastMin = 0
            var lastMax = 0
            var sentOn = false
            var sentPct = 0
            for (r in rows) {
                val now = T0 + r.t * 1000L
                if (r.sample) blend.onPowerSample(now, r.watts, r.ftp)
                if (r.cadence > 0) blend.onCadence(now, r.cadence)
                // What the command stage does around update(): release on a range change, seed on entering Smart/Hybrid.
                if (r.minHr != lastMin || r.maxHr != lastMax) {
                    if (lastMax != 0) blend.releaseHold()
                    lastMin = r.minHr
                    lastMax = r.maxHr
                }
                if (r.mode != mode) {
                    if (r.mode != FanMode.PURE) blend.seed(sentOn, sentPct, FanConst.MAX_SPEED_PCT)
                    mode = r.mode
                }
                val out = blend.update(
                    now,
                    FanBlendInput(
                        mode = r.mode, ftpW = r.ftp, minHr = r.minHr, maxHr = r.maxHr, cooldown = r.cooldown,
                        hrValid = r.hrValid, hrUsed = r.hrUsed,
                        powerConfigured = r.mode == FanMode.HYBRID && r.powerConfigured, powerFresh = r.fresh,
                    ),
                )
                assertEquals("$name t=${r.t}", r.out, out)
                sentOn = r.sentOn
                sentPct = r.sentPct
            }
        }
    }

    @Test
    fun fanControlMatchesTheFirmware() {
        for ((name, rows) in scenarios()) {
            val control = FanControl()
            var hadHr = false
            for (r in rows) {
                val now = T0 + r.t * 1000L
                val settings = FanSettings(r.mode, HrRange(r.minHr, r.maxHr), r.ftp, r.cooldown, r.powerConfigured)
                if (r.sample) control.onPower(r.watts, now, r.ftp)
                if (r.cadence > 0) control.onCadence(r.cadence, now)
                if (r.hr < 0) {
                    if (hadHr) control.onHeartRateLost()
                    hadHr = false
                } else {
                    control.onHeartRate(r.hr)
                    hadHr = true
                }
                val command = control.loop(now, settings, fansPresent = true)
                val status = control.status(settings)
                val at = "$name t=${r.t}"
                assertEquals(at, r.sentOn, status.targetOn)
                assertEquals(at, r.sentPct, status.targetPct)
                assertEquals(at, r.commands > 0, command != null)
                assertEquals(at, r.forcedOff, command?.force == true)
                assertEquals(at, r.hrUsed, if (status.hrValid) status.hrUsed else 0)
                assertEquals(at, r.out.effective, status.effective)
                assertEquals(at, r.out.failsafe, status.failsafe)
                if (command != null) {
                    assertEquals(at, r.sentOn, command.on)
                    assertEquals(at, r.sentPct, command.pct)
                }
            }
        }
    }

    private companion object {
        const val T0 = 1_000_000L
    }
}
