// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import kotlinx.coroutines.flow.StateFlow

/**
 * Where a shift goes. Step 1: [DirectObcTarget] (the Karoo is the OBC controller itself).
 * Step 2 adds a target that shifts through Homewind; [stop] lets direct mode stop announcing then.
 */
interface ShiftTarget {
    val state: StateFlow<ShiftState>
    fun start()
    fun stop()
    suspend fun shift(dir: ShiftDir): ShiftResult
}

enum class ShiftResult {
    /** Press (and release) went out to at least one app. */
    SENT,
    /** Running, but no app connected. */
    NO_APP,
    /** Target not started (switch off, or no ride and no field/settings open). */
    OFF,
    /** An app was connected but the press could not be written. */
    FAILED,
}

data class ShiftState(val kind: Kind, val app: String? = null) {
    enum class Kind {
        /** Switch off (or target stopped). */
        OFF,
        /** Karoo not on Wi-Fi. */
        NO_WIFI,
        /** Server running, no app since start. */
        WAITING,
        /** At least one app connected. */
        APP,
        /** An app was connected, now none is. */
        LOST,
    }

    /** Field text: Off, Wi-Fi off, No App, the app name, Reconnect. */
    val text: String
        get() = when (kind) {
            Kind.OFF -> "Off"
            Kind.NO_WIFI -> "Wi-Fi off"
            Kind.WAITING -> "No App"
            Kind.APP -> app ?: ObcFrames.GENERIC_APP
            Kind.LOST -> "Reconnect"
        }

    companion object {
        val OFF = ShiftState(Kind.OFF)
        val NO_WIFI = ShiftState(Kind.NO_WIFI)
        val WAITING = ShiftState(Kind.WAITING)
        val LOST = ShiftState(Kind.LOST)
        fun app(name: String) = ShiftState(Kind.APP, name)
    }
}

/** mDNS announcement of the OBC service; an interface so the server runs in JVM tests without Android. */
interface ServiceAnnouncer {
    /** Announces the service on [port]; replaces an earlier announcement. */
    fun announce(port: Int)

    /** Withdraws the announcement (no-op when none). */
    fun withdraw()
}
