package io.homewind.karoo.light.logic

import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.HrLimit

/**
 * The heart-rate range the fan follows, with the rules of the Homewind firmware's
 * `HeartRateSettings`: limits 50..200 bpm, max − min ≥ 10, plus/minus shifts both ends by
 * 5 bpm with the span unchanged.
 */
data class HrRange(val min: Int, val max: Int) {
    val span: Int get() = max - min

    /** `requestMin`: min is clamped to 50..max − 10; max stays. */
    fun withMin(value: Int): HrRange = HrRange(value.coerceIn(HARD_MIN, max - MIN_GAP), max)

    /** `requestMax`: max is clamped to min + 10..200; min stays. */
    fun withMax(value: Int): HrRange = HrRange(min, value.coerceIn(min + MIN_GAP, HARD_MAX))

    /**
     * `requestShift`: [steps] × 5 bpm, negative = more wind (range down). Null when the step would
     * cross 50 or 200; the range stays then.
     */
    fun shifted(steps: Int): HrRange? {
        val delta = steps * SHIFT_STEP
        return if (min + delta >= HARD_MIN && max + delta <= HARD_MAX) HrRange(min + delta, max + delta) else null
    }

    /** Plus (more wind) would change nothing (`plusAtLimit`). */
    val plusAtLimit: Boolean get() = min < HARD_MIN + SHIFT_STEP

    /** Minus (less wind) would change nothing (`minusAtLimit`). */
    val minusAtLimit: Boolean get() = max > HARD_MAX - SHIFT_STEP

    /** For the fields: which key is inactive. */
    val limit: HrLimit
        get() = when {
            plusAtLimit -> HrLimit.MIN
            minusAtLimit -> HrLimit.MAX
            else -> HrLimit.NONE
        }

    /** Hybrid needs at least 30 bpm between min and max. */
    val hybridSpanOk: Boolean get() = max > min && span >= FanConst.MIN_SPAN_BPM

    companion object {
        const val HARD_MIN = 50
        const val HARD_MAX = 200
        const val MIN_GAP = 10
        const val SHIFT_STEP = 5
        val DEFAULT = HrRange(80, 160)

        /** `validateRange`. */
        fun valid(min: Int, max: Int): Boolean =
            min in HARD_MIN..HARD_MAX && max in HARD_MIN..HARD_MAX && max >= min + MIN_GAP

        /** Any two numbers made valid: clamped to 50..200 with the gap of 10 enforced. */
        fun clamped(min: Int, max: Int): HrRange {
            val lo = min.coerceIn(HARD_MIN, HARD_MAX - MIN_GAP)
            return HrRange(lo, max.coerceIn(lo + MIN_GAP, HARD_MAX))
        }

        /**
         * Initial range from the Karoo profile's heart-rate zones: start of zone 2 to end of
         * zone 4 (decision 2026-12-12). [zones]: (min, max) per zone, zone 1 first. Zones missing
         * or invalid: the firmware defaults 80/160.
         */
        fun fromZones(zones: List<Pair<Int, Int>>): HrRange {
            if (zones.size < 4) return DEFAULT
            val lo = zones[1].first
            val hi = zones[3].second
            if (lo <= 0 || hi <= lo) return DEFAULT
            return clamped(lo, hi)
        }
    }
}

/** A sensor saved in the Karoo's sensor list (karoo-ext `SavedDevices`), reduced to what Homewind needs. */
data class SavedSensor(val name: String, val enabled: Boolean, val hr: Boolean = false, val power: Boolean = false, val cadence: Boolean = false)

enum class SensorKind(val label: String) { HR("Heart rate"), POWER("Power"), CADENCE("Cadence") }

/**
 * Which sources are set up on the Karoo. As in the firmware (decision 2026-11-08) Hybrid asks
 * for configured sources, not connected ones: a saved, enabled sensor counts also while it is
 * asleep. What is missing at run time only makes Hybrid behave like Smart.
 */
object SavedSensors {
    /** Names of the enabled saved sensors that deliver [kind]; null while the Karoo's list is not known. */
    fun names(saved: List<SavedSensor>?, kind: SensorKind): List<String>? = saved?.filter {
        it.enabled && when (kind) {
            SensorKind.HR -> it.hr
            SensorKind.POWER -> it.power
            SensorKind.CADENCE -> it.cadence
        }
    }?.map { it.name.ifBlank { "Sensor" } }

    /**
     * A source for [kind] is set up: an enabled saved sensor, or one that delivers right now
     * ([streaming]). Null = the list is not known (not checked then).
     */
    fun configured(saved: List<SavedSensor>?, kind: SensorKind, streaming: Boolean = false): Boolean? = when {
        streaming -> true
        else -> names(saved, kind)?.isNotEmpty()
    }

    /** Line of the "Sensors" section: the names with "connected" (delivering in a ride) or "saved"; true = something is missing. */
    fun row(saved: List<SavedSensor>?, kind: SensorKind, streaming: Boolean): Pair<String, Boolean> {
        val names = names(saved, kind)
        return when {
            names == null -> (if (streaming) "connected" else "Reading the Karoo's sensors…") to false
            names.isEmpty() -> (if (streaming) "connected" else "none saved – add it in the Karoo sensor settings") to !streaming
            else -> names.joinToString(", ") + (if (streaming) " · connected" else " · saved") to false
        }
    }
}

/** Why Hybrid cannot be selected; the mode switch skips it then (firmware `hybridBlockReason`). */
enum class HybridBlock(val text: String) {
    NONE(""),
    NO_HR_SENSOR("No heart rate sensor"),
    NO_POWER_SOURCE("No power sensor"),
    NO_FTP("No FTP set"),
    HR_SPAN_TOO_SMALL("HR range under 30 bpm"),
}

object FanModeRules {
    /** An FTP as the fan logic uses it: 100..500 W; null when there is none. */
    fun ftpUsed(ftp: Int?): Int? =
        ftp?.takeIf { it > 0 }?.coerceIn(FanConst.FTP_MIN_W, FanConst.FTP_MAX_W)

    /**
     * Which FTP counts (decision 4, revised 2026-12-12): the manual value when one is set
     * ([manualFtp] > 0), else the Karoo profile's.
     */
    fun ftpChoice(manualFtp: Int, profileFtp: Int?): Int? = if (manualFtp > 0) manualFtp else profileFtp

    /**
     * [hrSensor] / [powerSource]: a source is set up on the Karoo ([SavedSensors.configured]: saved
     * and enabled, it need not be connected); null = not known, not checked.
     */
    fun hybridBlock(range: HrRange, profileFtp: Int?, hrSensor: Boolean?, powerSource: Boolean?): HybridBlock = when {
        hrSensor == false -> HybridBlock.NO_HR_SENSOR
        powerSource == false -> HybridBlock.NO_POWER_SOURCE
        ftpUsed(profileFtp) == null -> HybridBlock.NO_FTP
        !range.hybridSpanOk -> HybridBlock.HR_SPAN_TOO_SMALL
        else -> HybridBlock.NONE
    }

    /** Pure → Smart → Hybrid → Pure; Hybrid is skipped while [block] is set. */
    fun nextMode(current: FanMode, block: HybridBlock): FanMode {
        val next = when (current) {
            FanMode.PURE -> FanMode.SMART
            FanMode.SMART -> FanMode.HYBRID
            FanMode.HYBRID -> FanMode.PURE
        }
        return if (next == FanMode.HYBRID && block != HybridBlock.NONE) FanMode.PURE else next
    }

    val COOLDOWN_LABELS = listOf("XS", "S", "M", "L", "XL")

    /** Cool-down −2..+2 as XS…XL. */
    fun cooldownLabel(cooldown: Int): String =
        COOLDOWN_LABELS[cooldown.coerceIn(FanConst.COOLDOWN_MIN, FanConst.COOLDOWN_MAX) - FanConst.COOLDOWN_MIN]
}
