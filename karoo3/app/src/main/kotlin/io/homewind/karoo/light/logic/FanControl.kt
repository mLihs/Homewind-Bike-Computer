package io.homewind.karoo.light.logic

import io.homewind.karoo.core.FanMode

/** One command for all fans. [force]: send even when it repeats the last one (fail-safe OFF). */
data class FanCommand(val on: Boolean, val pct: Int, val force: Boolean = false)

/** The settings the fan logic runs on; read fresh for every [FanControl.loop]. */
data class FanSettings(
    val mode: FanMode = FanMode.PURE,
    val range: HrRange = HrRange.DEFAULT,
    /** FTP in watts as [FanModeRules.ftpUsed] gives it; null = none in the Karoo profile. */
    val ftpW: Int? = null,
    /** −2..+2 (XS..XL). */
    val cooldown: Int = 0,
    /** A power source is set up and an FTP is known (Hybrid can use power). */
    val powerConfigured: Boolean = false,
)

/** What the logic decided in one loop, for the display. */
data class FanStatus(
    val mode: FanMode = FanMode.PURE,
    val effective: FanMode = FanMode.PURE,
    val reason: FanModeReason = FanModeReason.NONE,
    /** The command last given to the fans. */
    val targetOn: Boolean = false,
    val targetPct: Int = 0,
    val dominant: FanDominant = FanDominant.HR,
    val power: FanPowerState = FanPowerState.NONE,
    val failsafe: Boolean = false,
    val hrValid: Boolean = false,
    /** Smoothed heart rate the fan follows; 0 without HR. */
    val hrUsed: Int = 0,
)

/**
 * Heart rate (and power in Hybrid) to fan commands: port of the Homewind firmware's
 * `FanHRAdapter`. HR smoothing over 5 samples, the Pure law (linear over the HR range, OFF
 * below it), [FanBlend] for Smart and Hybrid, the command stage (one command per 3 s,
 * 3 % deadband) and the HR fail-safe (OFF when the HR is lost, repeated once after 10 s).
 *
 * The firmware tracks what each fan acknowledged; here one sent state covers all fans and the
 * fan driver brings single fans back to it. Not thread-safe: call from one thread.
 * Times are milliseconds of any monotonic clock.
 */
class FanControl(private val maxPct: Int = FanConst.MAX_SPEED_PCT) {
    private val blend = FanBlend()
    private var blendOut = FanBlendOutput()
    private var fanMode = FanMode.PURE

    // HR smoothing
    private val hrBuf = IntArray(FanConst.SMOOTH_N)
    private var hrCount = 0
    private var hrIndex = 0
    private var hrValid = false
    private var hrUsed = 0
    private var everHadHr = false

    // Power
    private var powerSampleMs = 0L
    private var powerSampleValid = false

    // Target and command stage
    private var targetOn = false
    private var targetPct = 0
    private var sentOn = false
    private var sentPct = 0
    private var switchedOn = false // the last power command from here was ON
    private var lastControlMs = NEVER
    private var sendNow = false
    private var rangeMin = 0
    private var rangeMax = 0

    // Pure fail-safe
    private var lastHrValidState = true
    private var pureEverHadHr = false
    private var reassertPending = false
    private var reassertSent = false
    private var disconnectAtMs = 0L
    private var lastFailsafeCheck = NEVER

    // Smart/Hybrid fail-safe
    private var blendReassertPending = false
    private var blendFailsafeMs = 0L

    private var out: FanCommand? = null

    /** A new heart-rate sample; implausible values (outside 30..250) are ignored. */
    fun onHeartRate(bpm: Int) {
        if (bpm < FanConst.HR_PLAUSIBLE_MIN || bpm > FanConst.HR_PLAUSIBLE_MAX) return
        hrValid = true
        everHadHr = true
        hrBuf[hrIndex] = bpm
        hrIndex = (hrIndex + 1) % FanConst.SMOOTH_N
        if (hrCount < FanConst.SMOOTH_N) hrCount++
        var sum = 0
        for (i in 0 until hrCount) sum += hrBuf[i]
        hrUsed = (sum + hrCount / 2) / hrCount
    }

    /** The heart-rate source is gone. */
    fun onHeartRateLost() {
        hrValid = false
        hrUsed = 0
        hrCount = 0
        hrIndex = 0
        targetOn = false
        targetPct = 0
    }

    /** A new power sample taken at [sampleMs]. */
    fun onPower(watts: Int, sampleMs: Long, ftpW: Int?) {
        if (watts < 0 || watts > FanConst.MAX_PLAUSIBLE_W) return
        blend.onPowerSample(sampleMs, watts, ftpW ?: FanConst.FTP_DEFAULT_W)
        powerSampleMs = sampleMs
        powerSampleValid = true
    }

    /** A new cadence value taken at [sampleMs]. */
    fun onCadence(rpm: Int, sampleMs: Long) = blend.onCadence(sampleMs, rpm)

    /** The next [loop] sends the target without waiting for the 3 s tick (fans just came up). */
    fun sendSoon() {
        sendNow = true
    }

    /**
     * The fans were switched by somebody else (stop ramp, pending OFF): take [on]/[pct] as the
     * state last sent, so the next command starts from it.
     */
    fun assumeSent(on: Boolean, pct: Int) {
        sentOn = on
        sentPct = if (on) pct else 0
        if (!on) switchedOn = false
    }

    /**
     * Normal control takes over again after the stop ramp was cancelled at [pct]: Smart and
     * Hybrid continue from that speed, and the next [loop] sends the target at once.
     */
    fun resume(on: Boolean, pct: Int) {
        assumeSent(on, pct)
        if (on) switchedOn = true
        blend.seed(sentOn, sentPct, maxPct)
        sendNow = true
    }

    /**
     * One control step; call about once per second. [fansPresent]: at least one fan is set up.
     * Returns the command to send now, or null.
     */
    fun loop(nowMs: Long, s: FanSettings, fansPresent: Boolean): FanCommand? {
        out = null
        if (s.range.min != rangeMin || s.range.max != rangeMax) {
            if (rangeMax != 0) {
                // The rider moved the range: follow at once.
                sendNow = true
                blend.releaseHold()
            }
            rangeMin = s.range.min
            rangeMax = s.range.max
        }
        if (blendLoop(nowMs, s, fansPresent)) return out

        if (!hrValid) {
            // Pure without HR: only the fail-safe, checked every 5 s as in the firmware.
            if (lastFailsafeCheck == NEVER || nowMs - lastFailsafeCheck >= FanConst.FAILSAFE_CHECK_INTERVAL_MS) {
                lastFailsafeCheck = nowMs
                applyControl(nowMs, fansPresent)
            }
            return out
        }
        updatePureTarget(s.range)
        applyControl(nowMs, fansPresent)
        return out
    }

    fun status(s: FanSettings): FanStatus = FanStatus(
        mode = s.mode,
        effective = blendOut.effective,
        reason = blendOut.reason,
        targetOn = sentOn,
        targetPct = sentPct,
        // Pure has no output shaping: the target follows HR or is the fail-safe.
        dominant = if (fanMode == FanMode.PURE) (if (blendOut.failsafe) FanDominant.FAILSAFE else FanDominant.HR) else blendOut.dominant,
        power = blendOut.power,
        failsafe = blendOut.failsafe,
        hrValid = hrValid,
        hrUsed = hrUsed,
    )

    /** The Pure law: OFF below min, linear 0..max % over the range (at least 1 % while on), max % above. */
    private fun updatePureTarget(range: HrRange) {
        if (!hrValid || hrUsed == 0 || hrUsed < range.min) {
            targetOn = false
            targetPct = 0
        } else if (hrUsed <= range.max) {
            val speed = ((hrUsed - range.min) * maxPct / (range.max - range.min)).coerceIn(0, maxPct)
            targetOn = true
            targetPct = if (speed == 0) 1 else speed
        } else {
            targetOn = true
            targetPct = maxPct
        }
    }

    /** Pure: fail-safe on HR loss, else the command stage. */
    private fun applyControl(nowMs: Long, fansPresent: Boolean) {
        if (!hrValid) {
            if (lastHrValidState) {
                lastHrValidState = false
                // Only when the HR was there before: fans nobody switched on from here are left alone.
                if (pureEverHadHr) {
                    powerOffAll()
                    reassertPending = true
                    reassertSent = false
                    disconnectAtMs = nowMs
                } else {
                    reassertPending = false
                    reassertSent = false
                }
            } else if (reassertPending && !reassertSent && nowMs - disconnectAtMs >= FanConst.FAILSAFE_REASSERT_MS) {
                powerOffAll()
                reassertSent = true
                reassertPending = false
            }
            return
        }
        if (!lastHrValidState) {
            lastHrValidState = true
            reassertPending = false
            reassertSent = false
        }
        pureEverHadHr = true
        sendTargets(nowMs, fansPresent)
    }

    /** Command stage for the target (all modes): 3 s tick, deadband. */
    private fun sendTargets(nowMs: Long, fansPresent: Boolean) {
        if (!fansPresent) return
        if (!sendNow && lastControlMs != NEVER && nowMs - lastControlMs < FanConst.UPDATE_INTERVAL_MS) return
        sendNow = false
        lastControlMs = nowMs
        if (!targetOn) {
            if (sentOn) send(FanCommand(false, 0))
            return
        }
        val diff = kotlin.math.abs(targetPct - sentPct)
        // Near the bottom (0–3 %) the deadband is 1 %.
        val deadband = if (targetPct <= 3 || sentPct <= 3) 1 else FanConst.SPEED_DEADBAND_PCT
        if (!sentOn || diff >= deadband) send(FanCommand(true, if (targetPct == 0) 1 else targetPct))
    }

    private fun send(command: FanCommand) {
        sentOn = command.on
        sentPct = if (command.on) command.pct else 0
        switchedOn = command.on
        out = command
    }

    private fun powerOffAll() = send(FanCommand(false, 0, force = true))

    /** Runs in all modes (the blend state stays current); false in Pure, so the Pure path runs. */
    private fun blendLoop(nowMs: Long, s: FanSettings, fansPresent: Boolean): Boolean {
        val mode = s.mode
        if (mode != fanMode) {
            if (mode != FanMode.PURE) {
                blend.seed(sentOn, sentPct, maxPct)
            } else {
                // Pure's fail-safe tracking was idle in Smart/Hybrid: take over the current HR state,
                // so Pure neither misses a later HR loss nor repeats an OFF already sent.
                lastHrValidState = hrValid
                pureEverHadHr = everHadHr
                reassertPending = false
                reassertSent = false
                // Pure has no target without HR; fans switched on by Hybrid on power must not keep running.
                if (!hrValid && switchedOn) powerOffAll()
            }
            fanMode = mode
        }
        if (powerSampleValid && nowMs - powerSampleMs > FanConst.BIKE_STALE_MS) powerSampleValid = false

        blendOut = blend.update(
            nowMs,
            FanBlendInput(
                mode = mode,
                ftpW = s.ftpW ?: FanConst.FTP_DEFAULT_W,
                minHr = s.range.min,
                maxHr = s.range.max,
                maxPct = maxPct,
                cooldown = s.cooldown,
                hrValid = hrValid && hrUsed > 0,
                hrUsed = hrUsed,
                powerConfigured = mode == FanMode.HYBRID && s.powerConfigured,
                powerFresh = powerSampleValid,
            ),
        )
        if (mode == FanMode.PURE) return false

        if (blendOut.failsafe) {
            targetOn = false
            targetPct = 0
            if (blendOut.failsafeEntered) {
                blendReassertPending = false
                // HR lost, no Hybrid presence. OFF also without HR so far if the fans were switched on from here.
                if (everHadHr || switchedOn) {
                    powerOffAll()
                    blendReassertPending = true
                    blendFailsafeMs = nowMs
                }
            } else if (blendReassertPending && nowMs - blendFailsafeMs >= FanConst.FAILSAFE_REASSERT_MS) {
                powerOffAll()
                blendReassertPending = false
            }
            return true
        }
        blendReassertPending = false
        targetOn = blendOut.on
        targetPct = if (blendOut.on) blendOut.pct else 0
        sendTargets(nowMs, fansPresent)
        return true
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE
    }
}

/**
 * Stop ramp (maintainer decision 2026-12-12; the firmware has none): after a ride the fans fall
 * at the cool-down's rate to the fan minimum, then go off; at the latest after [MAX_MS].
 * Pure has no fall rate and uses cool-down 0 (20 % of full scale per minute).
 */
class StopRamp(
    private val startMs: Long,
    private val startPct: Int,
    cooldown: Int,
    private val maxPct: Int = FanConst.MAX_SPEED_PCT,
) {
    private val ratePerMin = FanConst.fallRatePerMin(cooldown) * maxPct

    /** Fan speed at [nowMs]; null = the ramp is over, switch the fans off. */
    fun pctAt(nowMs: Long): Int? {
        val dt = (nowMs - startMs).coerceAtLeast(0L)
        if (dt >= MAX_MS) return null
        val pct = (startPct - ratePerMin * dt / 60000.0f + 0.5f).toInt()
        return if (pct <= FanConst.MIN_SPEED_PCT) null else pct
    }

    companion object {
        const val MAX_MS = 5 * 60_000L

        /** Cool-down setting the ramp uses in [mode]. */
        fun cooldownFor(mode: FanMode, cooldown: Int): Int = if (mode == FanMode.PURE) 0 else cooldown
    }
}
