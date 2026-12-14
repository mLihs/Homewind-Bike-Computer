package io.homewind.karoo.core

/** Badge colours as on the Touch (concept V2, "Badges"). */
enum class Badge { GREEN, ORANGE, GREY, HIDDEN }

enum class RowStatus { ACTIVE, DISCONNECTED, NOT_CONFIGURED }

/** One sensor row: heart rate, power or cadence. [value] is null unless ACTIVE. */
data class SensorRow(val status: RowStatus, val name: String?, val value: Int?)

/**
 * The Touch display rules (concept V2), applied to the WebSocket state so the
 * Karoo shows the same as the Homewind Touch.
 */
object Display {

    /** Short text a field shows instead of its content while [link] is not [Link.CONNECTED]. */
    fun linkText(link: Link): String = when (link) {
        Link.NOT_CONFIGURED -> "Set up"
        Link.IDLE, Link.CONNECTING, Link.CONNECTED -> "…"
        Link.WIFI_OFF -> "Wi-Fi off"
        Link.UNREACHABLE -> "Offline"
        Link.FULL -> "Web UI full"
        Link.BUSY -> "Busy"
        Link.NO_FANS -> "No fans"
        Link.NO_HR -> "No HR"
    }

    /** Bold title of a field's header. */
    const val BRAND = "Homewind.io"

    /** The line under the title: the mode in use. Demo mode is neither, so there is none. */
    fun modeLine(karoo: Boolean, demo: Boolean = false): String? = when {
        demo -> null
        karoo -> "Karoo Mode"
        else -> "Companion Mode"
    }

    /**
     * Header over a field's connection text: the title and the mode line where the cell is high
     * enough for both ([roomForTwo]), else only the mode line. Demo: only the title.
     */
    fun headerLines(karoo: Boolean, demo: Boolean, roomForTwo: Boolean): List<String> {
        val mode = modeLine(karoo, demo) ?: return listOf(BRAND)
        return if (roomForTwo) listOf(BRAND, mode) else listOf(mode)
    }

    /** Text of the fields that only exist with a Homewind device (apps, sensors, speed) while Homewind Light runs. */
    const val DEVICE_ONLY = "Companion only"

    /**
     * Trainer badge: green = mirrored and ready; orange = was ready while we were
     * connected, now not; grey = mirrored, not ready yet; hidden = no trainer set up,
     * paused, or not mirrored this boot.
     */
    fun trainerBadge(s: HomewindState): Badge {
        val t = s.trainer ?: return Badge.HIDDEN
        return when {
            !t.mirror -> Badge.HIDDEN
            t.ready -> Badge.GREEN
            s.trainerWasReady -> Badge.ORANGE
            else -> Badge.GREY
        }
    }

    /** APP badge: green = an app is connected; orange = it dropped; grey = none yet. */
    fun appBadge(s: HomewindState): Badge = when {
        s.apps == null -> Badge.HIDDEN
        s.apps > 0 -> Badge.GREEN
        s.appWasConnected -> Badge.ORANGE
        else -> Badge.GREY
    }

    private fun sensor(s: HomewindState, type: SensorType): Sensor? = s.sensors?.firstOrNull { it.type == type }

    private fun trainerName(s: HomewindState): String = s.trainer?.name?.ifBlank { null } ?: "Trainer"

    private fun mirrored(s: HomewindState): Boolean = s.trainer?.mirror == true

    fun heartRate(s: HomewindState): SensorRow {
        val hr = sensor(s, SensorType.HR) ?: return SensorRow(RowStatus.NOT_CONFIGURED, null, null)
        return if (hr.connected) SensorRow(RowStatus.ACTIVE, hr.name, s.heartRate ?: 0)
        else SensorRow(RowStatus.DISCONNECTED, hr.name, null)
    }

    /** Power: the power meter while it delivers, otherwise the trainer (BIKE_METRICS bit 3). */
    fun power(s: HomewindState): SensorRow {
        val pm = sensor(s, SensorType.PWR)
        if (pm == null && !mirrored(s)) return SensorRow(RowStatus.NOT_CONFIGURED, null, null)
        val b = s.bike
        val name = if (b?.powerFromTrainer == true || pm == null) trainerName(s) else pm.name
        return if (b != null && b.powerValid) SensorRow(RowStatus.ACTIVE, name, b.powerW)
        else SensorRow(RowStatus.DISCONNECTED, name, null)
    }

    /**
     * Trainer speed (Homewind 2.2 `speed=`, 0.1 km/h in [SensorRow.value]), named after the
     * trainer. The row exists while Homewind reports speed and mirrors a trainer.
     */
    fun speed(s: HomewindState): SensorRow {
        val v = s.speedKmh10
        if (v == null || !mirrored(s)) return SensorRow(RowStatus.NOT_CONFIGURED, null, null)
        val name = trainerName(s)
        return if (s.speedValid) SensorRow(RowStatus.ACTIVE, name, v) else SensorRow(RowStatus.DISCONNECTED, name, null)
    }

    /** "32.4" from 324 (0.1 km/h). */
    fun speedText(kmh10: Int): String = "${kmh10 / 10}.${kmh10 % 10}"

    /**
     * Cadence: CSC sensor, else power meter (once it delivered cadence), else trainer.
     * The row exists while one of these sources exists.
     */
    fun cadence(s: HomewindState): SensorRow {
        val csc = sensor(s, SensorType.CSC)
        val pm = sensor(s, SensorType.PWR)
        val name = when {
            csc != null -> csc.name
            pm != null && (s.cadenceFromPowerMeterSeen || s.bike?.cadenceFromPowerMeter == true) -> pm.name
            mirrored(s) -> trainerName(s)
            else -> return SensorRow(RowStatus.NOT_CONFIGURED, null, null)
        }
        val b = s.bike
        return if (b != null && b.cadenceValid) SensorRow(RowStatus.ACTIVE, name, b.cadenceRpm)
        else SensorRow(RowStatus.DISCONNECTED, name, null)
    }
}
