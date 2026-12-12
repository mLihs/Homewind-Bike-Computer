package io.homewind.karoo.core

/**
 * A source of the Homewind state that lives on the Karoo itself instead of a Homewind device:
 * the simulated ride of the demo mode ([DemoRide]) and Homewind Light (the Karoo controls the
 * fans). The runtime runs one source, [tick]s it once a second and shows its state in the
 * fields; plus, minus and mode act on it instead of going out over HTTP.
 */
interface LocalSource {
    /** Advances one second and returns the new state. */
    fun tick(): HomewindState

    /** Current state without advancing. */
    fun state(): HomewindState

    /** Plus = more wind (HR range 5 bpm down), minus = less wind; nothing at the 50/200 bpm limits. */
    fun step(direction: HrStep.Direction)

    /** Pure → Smart → Hybrid → Pure; Hybrid is skipped when it cannot run. */
    fun cycleMode()

    /** What the fields show: [Link.CONNECTED] = the state, anything else = that text. */
    fun link(): Link = Link.CONNECTED

    /** The source is no longer used. */
    fun stop() {}
}
