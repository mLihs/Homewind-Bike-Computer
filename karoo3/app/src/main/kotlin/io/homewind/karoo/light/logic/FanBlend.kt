package io.homewind.karoo.light.logic

import io.homewind.karoo.core.FanMode
import kotlin.math.exp

/** What decides the fan speed right now. */
enum class FanDominant { HR, POWER, HOLD, FAILSAFE }

enum class FanPowerState { NONE, IDLE, PEDALLING }

/** Why Hybrid runs as Smart. */
enum class FanModeReason { NONE, NO_POWER, SPAN_TOO_SMALL }

/** Constants of the Homewind fan logic (firmware `FanBlend.h`, `FanHRAdapter.h`, `FanModeBlob.h`). */
object FanConst {
    const val TAU_UP_S = 4.0f
    const val TAU_DOWN_S = 30.0f
    const val MIN_W_FACTOR = 0.72f // × FTP
    const val MAX_W_FACTOR = 1.05f // × FTP
    const val FALL_RATE_PER_MIN = 0.20f // fraction of full scale per minute, cool-down 0
    const val FALL_RATE_STEP_PER_MIN = 0.05f // per cool-down level, longer = slower fall
    const val COOLDOWN_MIN = -2
    const val COOLDOWN_MAX = 2
    const val MIN_SPEED_PCT = 25
    const val OFF_HR_MARGIN_BPM = 5
    const val OFF_HOLD_MS = 30_000L
    const val PRESENCE_W = 30
    const val PRESENCE_HOLD_MS = 60_000L
    const val MIN_SPAN_BPM = 30
    const val MAX_PLAUSIBLE_W = 2500

    /** The first sample steps the filter as if one second had passed, so it does not jump to the first reading. */
    const val FIRST_SAMPLE_DT_MS = 1000L

    /** A power or cadence value older than this is stale (`kBikeStaleMs`). */
    const val BIKE_STALE_MS = 3000L

    /** Highest fan speed Homewind sends (`HW_FAN_MAX_SPEED_PERCENT`). */
    const val MAX_SPEED_PCT = 95

    /** FTP range of the firmware (`kFanFtpMinW`/`kFanFtpMaxW`/`kFanFtpDefaultW`). */
    const val FTP_MIN_W = 100
    const val FTP_MAX_W = 500
    const val FTP_DEFAULT_W = 200

    /** Command stage (`FanHRAdapter.h`). */
    const val SMOOTH_N = 5
    const val SPEED_DEADBAND_PCT = 3
    const val UPDATE_INTERVAL_MS = 3000L
    const val FAILSAFE_REASSERT_MS = 10_000L
    const val FAILSAFE_CHECK_INTERVAL_MS = 5000L
    const val HR_PLAUSIBLE_MIN = 30
    const val HR_PLAUSIBLE_MAX = 250

    fun cooldownValid(cooldown: Int): Boolean = cooldown in COOLDOWN_MIN..COOLDOWN_MAX

    /** Cool-down −2..+2: 30 / 25 / 20 / 15 / 10 % of full scale per minute. */
    fun fallRatePerMin(cooldown: Int): Float {
        val c = cooldown.coerceIn(COOLDOWN_MIN, COOLDOWN_MAX)
        return FALL_RATE_PER_MIN - FALL_RATE_STEP_PER_MIN * c.toFloat()
    }
}

data class FanBlendInput(
    val mode: FanMode = FanMode.PURE,
    val ftpW: Int = FanConst.FTP_DEFAULT_W,
    val minHr: Int = 80,
    val maxHr: Int = 160,
    val maxPct: Int = FanConst.MAX_SPEED_PCT,
    /** [FanConst.COOLDOWN_MIN]..[FanConst.COOLDOWN_MAX], see [FanConst.fallRatePerMin]. */
    val cooldown: Int = 0,
    val hrValid: Boolean = false,
    /** Smoothed heart rate. */
    val hrUsed: Int = 0,
    /** A power source is set up. */
    val powerConfigured: Boolean = false,
    /** Last power sample not older than [FanConst.BIKE_STALE_MS]; false when not configured. */
    val powerFresh: Boolean = false,
)

data class FanBlendOutput(
    /** Fans must be OFF (HR missing, no Hybrid presence). */
    val failsafe: Boolean = false,
    /** Rising edge in this update. */
    val failsafeEntered: Boolean = false,
    val on: Boolean = false,
    /** Command while on, [FanConst.MIN_SPEED_PCT]..maxPct. */
    val pct: Int = 0,
    val dominant: FanDominant = FanDominant.HR,
    val effective: FanMode = FanMode.PURE,
    val reason: FanModeReason = FanModeReason.NONE,
    val power: FanPowerState = FanPowerState.NONE,
)

/**
 * Control law of the Smart and Hybrid fan modes: power filter, HR/power combiner, output
 * shaping, presence and the fail-safe state. Port of the Homewind firmware's
 * `src/core/FanBlend.h` (same arithmetic in 32-bit floats, so the firmware's traces replay
 * exactly, see `FanBlendGoldenTest`). The Pure law and the command stage are in [FanControl].
 *
 * Times are milliseconds of any monotonic clock.
 */
class FanBlend {
    private var pFf = 0.0f
    private var sPrev = 0.0f
    private var filterMs = 0L
    private var updateMs = 0L
    private var lastPedalMs = 0L
    private var lastCadenceMs = 0L
    private var belowSince = 0L
    private var lastW = 0
    private var filterValid = false
    private var updateValid = false
    private var pedalled = false
    private var cadenceSeen = false
    private var belowSinceValid = false
    private var on = false
    private var failsafe = false
    private var holding = false // Hold that power had reached; see onPowerSample()
    private var releaseHold = false
    private var maxPw = 0.0f // peak s_pw outside Hold; ages at the fall rate

    /** Filtered power in watts. */
    val powerFiltered: Float get() = pFf

    /** Call once per new power sample. [nowMs]: sample time, on the clock [update] is called with. */
    fun onPowerSample(nowMs: Long, watts: Int, ftpW: Int) {
        if (watts < 0 || watts > FanConst.MAX_PLAUSIBLE_W) return
        val maxW = FanConst.MAX_W_FACTOR * ftpW.toFloat()
        val input = if (watts > maxW) maxW else watts.toFloat()
        // While the fall rate holds a level that power had reached, the filter has decayed to the
        // recovery power. A new effort above that level would otherwise climb from there first.
        // Seed at the power of the held level, then filter as usual. A Hold from HR alone stays unseeded.
        if (holding) {
            val lo = FanConst.MIN_W_FACTOR * ftpW.toFloat()
            val pEq = lo + sPrev * (maxW - lo)
            if (input > pEq && pFf < pEq) pFf = pEq
        }
        val dtMs = if (filterValid) elapsed(nowMs, filterMs) else FanConst.FIRST_SAMPLE_DT_MS
        val tau = if (input > pFf) FanConst.TAU_UP_S else FanConst.TAU_DOWN_S
        pFf += (input - pFf) * alpha(dtMs, tau)
        filterMs = nowMs
        filterValid = true
        lastW = watts
        if (watts > FanConst.PRESENCE_W) markPedalling(nowMs)
    }

    /** Call once per new cadence value, from any source; rpm > 0 counts as pedalling. */
    fun onCadence(nowMs: Long, rpm: Int) {
        if (rpm > 0) {
            markPedalling(nowMs)
            lastCadenceMs = nowMs
            cadenceSeen = true
        }
    }

    /** Entering Smart/Hybrid while the fans run: start from the speed last sent. */
    fun seed(sentOn: Boolean, sentPct: Int, maxPct: Int) {
        on = sentOn
        sPrev = if (sentOn && maxPct > 0) sentPct.toFloat() / maxPct else 0.0f
        belowSinceValid = false
        holding = false // first update() may Hold; seed only if power had reached it
        maxPw = 0.0f
        updateValid = false // the next update() starts from the seed, not from an old timestamp
    }

    /** The rider moved the HR range: the next [update] follows the curve at once instead of falling at the cool-down rate. */
    fun releaseHold() {
        releaseHold = true
    }

    fun update(nowMs: Long, input: FanBlendInput): FanBlendOutput {
        val release = releaseHold
        releaseHold = false
        val dtMs = if (updateValid) elapsed(nowMs, updateMs) else 0L
        updateMs = nowMs
        updateValid = true

        if (!input.powerFresh && filterValid) {
            pFf *= exp(-elapsed(nowMs, filterMs).toFloat() / (FanConst.TAU_DOWN_S * 1000.0f))
            filterMs = nowMs
        }
        if (pedalled && elapsed(nowMs, lastPedalMs) > FanConst.PRESENCE_HOLD_MS) pedalled = false
        if (cadenceSeen && elapsed(nowMs, lastCadenceMs) > FanConst.BIKE_STALE_MS) cadenceSeen = false

        val spanOk = input.maxHr > input.minHr && input.maxHr - input.minHr >= FanConst.MIN_SPAN_BPM
        val hybrid = input.mode == FanMode.HYBRID && input.powerConfigured && spanOk
        val presence = hybrid && pedalled
        val power = when {
            !input.powerFresh -> FanPowerState.NONE
            lastW > FanConst.PRESENCE_W || cadenceSeen -> FanPowerState.PEDALLING
            else -> FanPowerState.IDLE
        }
        var effective = input.mode
        var reason = FanModeReason.NONE
        if (input.mode == FanMode.HYBRID && !(hybrid && input.powerFresh)) {
            effective = FanMode.SMART
            reason = if (spanOk) FanModeReason.NO_POWER else FanModeReason.SPAN_TOO_SMALL
        }

        if (!input.hrValid && !presence) {
            val entered = !failsafe
            failsafe = true
            on = false
            sPrev = 0.0f
            belowSinceValid = false
            holding = false
            maxPw = 0.0f
            return FanBlendOutput(
                failsafe = true, failsafeEntered = entered, dominant = FanDominant.FAILSAFE,
                effective = effective, reason = reason, power = power,
            )
        }
        failsafe = false

        val hrOn = input.hrValid && input.hrUsed >= input.minHr
        val sHr = if (hrOn) ramp(input.hrUsed.toFloat(), input.minHr.toFloat(), input.maxHr.toFloat()) else 0.0f
        var sPw = 0.0f
        if (hybrid && input.powerFresh) {
            sPw = ramp(pFf, FanConst.MIN_W_FACTOR * input.ftpW, FanConst.MAX_W_FACTOR * input.ftpW)
        }
        val sRaw = if (sHr > sPw) sHr else sPw
        var s = sRaw
        if (release) maxPw = 0.0f
        val dominant: FanDominant
        if (sRaw >= sPrev || release) {
            dominant = if (sRaw == sHr) FanDominant.HR else FanDominant.POWER
        } else {
            val floor = sPrev - FanConst.fallRatePerMin(input.cooldown) * dtMs.toFloat() / 60000.0f
            if (floor > sRaw) {
                s = floor
                dominant = FanDominant.HOLD
            } else {
                dominant = if (sRaw == sHr) FanDominant.HR else FanDominant.POWER
            }
        }
        sPrev = s
        // Seed a Hold only if power had reached the held level (not an HR wobble). Track peak s_pw
        // outside Hold; age it at the fall rate so an old surge does not seed a later HR Hold.
        if (dominant != FanDominant.HOLD) {
            if (sPw > maxPw) {
                maxPw = sPw
            } else {
                if (maxPw > s) maxPw = s // drop with the output; then age at the fall rate
                val decay = FanConst.fallRatePerMin(input.cooldown) * dtMs.toFloat() / 60000.0f
                maxPw = if (maxPw > decay) maxPw - decay else 0.0f
            }
        }
        holding = dominant == FanDominant.HOLD && maxPw > 0.0f && maxPw + 0.02f >= sPrev

        if (hrOn || sPw > 0.0f) {
            on = true
            belowSinceValid = false
        } else if (on) {
            val hrLow = !input.hrValid || input.hrUsed + FanConst.OFF_HR_MARGIN_BPM < input.minHr
            if (hrLow && s * input.maxPct <= FanConst.MIN_SPEED_PCT) {
                if (!belowSinceValid) {
                    belowSince = nowMs
                    belowSinceValid = true
                }
                if (nowMs - belowSince >= FanConst.OFF_HOLD_MS) on = false
            } else {
                belowSinceValid = false
            }
        }
        if (!on) {
            sPrev = 0.0f
            holding = false
            maxPw = 0.0f
        }

        var pct = 0
        if (on) {
            val p = (s * input.maxPct + 0.5f).toInt()
            pct = if (p < FanConst.MIN_SPEED_PCT) FanConst.MIN_SPEED_PCT else p
        }
        return FanBlendOutput(
            failsafe = false, failsafeEntered = false, on = on, pct = pct, dominant = dominant,
            effective = effective, reason = reason, power = power,
        )
    }

    private fun markPedalling(nowMs: Long) {
        lastPedalMs = nowMs
        pedalled = true
    }

    private companion object {
        fun alpha(dtMs: Long, tauS: Float): Float = 1.0f - exp(-dtMs.toFloat() / (tauS * 1000.0f))

        /** A timestamp slightly older than the last one counts as 0. */
        fun elapsed(nowMs: Long, thenMs: Long): Long = (nowMs - thenMs).coerceAtLeast(0L)

        fun ramp(x: Float, lo: Float, hi: Float): Float {
            if (hi <= lo) return 0.0f
            val r = (x - lo) / (hi - lo)
            return if (r < 0.0f) 0.0f else if (r > 1.0f) 1.0f else r
        }
    }
}
