package io.homewind.karoo.core

import kotlin.math.PI
import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Simulated Zwift ride for the demo mode (settings switch): a 10-minute loop that starts
 * straight at tempo, no warm-up. Power drives everything: heart rate follows it with a lag,
 * the fan follows heart rate and, in Hybrid, power. Plus, minus and mode work on it as on a
 * real Homewind. One [tick] = one second.
 */
class DemoRide(
    var hrMin: Int = 120,
    var hrMax: Int = 160,
    var mode: FanMode = FanMode.HYBRID,
) : LocalSource {
    val ftp = 250
    private var second = 0
    private var hr = 142.0
    private var fan = 40.0

    /** Seconds since start of the current loop. */
    val loopSecond: Int get() = second % LOOP_S

    /** Advances one second and returns the new state. */
    override fun tick(): HomewindState {
        second++
        val p = powerAt(second)
        val target = (92 + 0.26 * p).coerceIn(100.0, 185.0)
        hr += (target - hr) / (if (target > hr) 25.0 else 40.0)
        val hrPct = pct(hr - hrMin, (hrMax - hrMin).toDouble())
        val powerPct = pct(p - 0.55 * ftp, 0.5 * ftp)
        val want = if (mode == FanMode.HYBRID) max(hrPct, powerPct) else hrPct
        // Up quickly in all modes; down quickly in Pure and Hybrid, slowly in Smart (cools down after hard efforts).
        val down = if (mode == FanMode.SMART) 1.0 else 8.0
        fan = if (want > fan) minOf(want, fan + 10) else maxOf(want, fan - down)
        return state()
    }

    /** Current state without advancing. */
    override fun state(): HomewindState {
        val p = powerAt(second)
        val pct = fan.roundToInt().coerceIn(0, 100)
        return HomewindState(
            hrMin = hrMin,
            hrMax = hrMax,
            heartRate = hr.roundToInt(),
            mode = mode,
            effective = mode,
            targetOn = pct > 0,
            targetPct = pct,
            ftpW = ftp,
            fans = listOf(FanDot.ON, FanDot.ON, FanDot.EMPTY, FanDot.EMPTY).map { if (it == FanDot.ON && pct == 0) FanDot.OFF else it },
            fansKnown = true,
            sensors = listOf(
                Sensor("TICKR FIT", SensorType.HR, true, null),
                Sensor("Assioma", SensorType.PWR, true, null),
            ),
            trainer = Trainer(4, true, true, true, true, "Tacx NEO 2T"),
            trainerWasReady = true,
            apps = 1,
            appWasConnected = true,
            bike = BikeMetrics(p, cadenceAt(second), powerValid = true, cadenceValid = true, cadenceFromPowerMeter = true, powerFromTrainer = false),
            cadenceFromPowerMeterSeen = true,
            speedKmh10 = (56.5 * cbrt(p.toDouble())).roundToInt(),
            speedValid = true,
        )
    }

    /** Plus = more wind (range 5 bpm down), minus = less wind; nothing at the 50/200 bpm limits. */
    override fun step(direction: HrStep.Direction) {
        val d = if (direction == HrStep.Direction.PLUS) -HrStep.STEP else HrStep.STEP
        if (hrMin + d < HrStep.HARD_MIN || hrMax + d > HrStep.HARD_MAX) return
        hrMin += d
        hrMax += d
    }

    /** Pure → Smart → Hybrid → Pure; Hybrid is always possible, the ride has power. */
    override fun cycleMode() {
        mode = ModeCycle.next(mode)
    }

    /** Runs the last 10 minutes so the graphs are full from the start: one sample every 2 s. */
    fun prefill(add: (Sample) -> Unit) {
        repeat(LOOP_S) { i ->
            val s = tick()
            if (i % 2 == 1) add(Sample(s.shownPct, s.heartRate))
        }
    }

    companion object {
        const val LOOP_S = 600

        /** Watts at [second]: tempo, 4 × 40/20 s intervals, recovery, sprint, recovery, threshold climb. */
        fun powerAt(second: Int): Int {
            val t = second % LOOP_S
            val base = when {
                t < 150 -> 205
                t < 390 -> if ((t - 150) % 60 < 40) 330 else 170
                t < 420 -> 170
                t < 435 -> 640
                t < 480 -> 160
                else -> 250
            }
            return base + (sin(2 * PI * second / 17.0) * 6).roundToInt()
        }

        fun cadenceAt(second: Int): Int {
            val t = second % LOOP_S
            val base = when {
                t in 420 until 435 -> 108
                t >= 480 -> 82
                powerAt(second) < 180 -> 85
                else -> 91
            }
            return base + (sin(2 * PI * second / 11.0) * 2).roundToInt()
        }

        private fun pct(value: Double, span: Double): Double = (value / span * 100).coerceIn(0.0, 100.0)
    }
}
