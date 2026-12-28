package io.homewind.karoo

import android.content.Context
import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.HostAddress
import io.homewind.karoo.light.logic.FanConst
import io.homewind.karoo.light.logic.HrRange
import io.homewind.ridecontrol.zwift.net.DeviceIdentity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** Stored Homewind address: IP or host name, optionally with ":port"; Virtual Shifting settings. */
object Prefs {
    private const val FILE = "homewind"
    private const val KEY_HOST = "host"
    private const val KEY_NAME = "name"

    fun host(context: Context): String? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_HOST, null)?.takeIf { HostAddress.isValid(it) }

    /** Host name the device reports (`hostname=` in system/info, e.g. "homewind-1a2b3c4d"), else the mDNS service name the search found. */
    fun name(context: Context): String? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_NAME, null)

    fun save(context: Context, host: String, name: String?) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_HOST, normalize(host))
            .putString(KEY_NAME, name)
            .apply()
        hostFlow(context).value = host(context) ?: normalize(host).takeIf { HostAddress.isValid(it) }
    }

    /** [host] as a flow (ride control watches it to pick direct mode or Homewind). */
    fun hostState(context: Context): StateFlow<String?> = hostFlow(context).asStateFlow()

    private var hostStateFlow: MutableStateFlow<String?>? = null

    @Synchronized
    private fun hostFlow(context: Context): MutableStateFlow<String?> =
        hostStateFlow ?: MutableStateFlow(host(context)).also { hostStateFlow = it }

    /** Accepts "192.168.1.20", "http://192.168.1.20/" or "homewind-x.local:80". */
    fun normalize(input: String): String = HostAddress.normalize(input)

    // ---- Demo mode: a simulated Zwift ride instead of Homewind (for demos and photos) ---------

    private const val KEY_DEMO = "demo_mode"
    private var demo: MutableStateFlow<Boolean>? = null

    fun demoMode(context: Context): StateFlow<Boolean> = demoFlow(context).asStateFlow()

    fun setDemoMode(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_DEMO, on).apply()
        demoFlow(context).value = on
    }

    @Synchronized
    private fun demoFlow(context: Context): MutableStateFlow<Boolean> =
        demo ?: MutableStateFlow(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_DEMO, false)).also { demo = it }

    // ---- Virtual Shifting (direct OBC mode); independent of the Homewind address --------------

    private const val KEY_SHIFTING = "virtual_shifting"
    private const val KEY_SHIFT_LOG = "shift_log_file"
    private const val KEY_OBC_ID = "obc_id"

    private var shifting: MutableStateFlow<Boolean>? = null
    private var shiftLog: MutableStateFlow<Boolean>? = null

    /** Main switch "Virtual Ride Control" (in the tile of the mode in use), default off; process-wide, so the running service reacts. */
    fun virtualShifting(context: Context): StateFlow<Boolean> = shiftingFlow(context).asStateFlow()

    fun setVirtualShifting(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_SHIFTING, on).apply()
        shiftingFlow(context).value = on
    }

    /** Debug switch: shift log also to a file in the app's external files dir. */
    fun shiftLogToFile(context: Context): StateFlow<Boolean> = shiftLogFlow(context).asStateFlow()

    fun setShiftLogToFile(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_SHIFT_LOG, on).apply()
        shiftLogFlow(context).value = on
    }

    @Synchronized
    private fun shiftingFlow(context: Context): MutableStateFlow<Boolean> =
        shifting ?: MutableStateFlow(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_SHIFTING, false)).also { shifting = it }

    @Synchronized
    private fun shiftLogFlow(context: Context): MutableStateFlow<Boolean> =
        shiftLog ?: MutableStateFlow(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_SHIFT_LOG, false)).also { shiftLog = it }

    // ---- Steering with the Karoo (beta): needs Virtual Shifting ---------------------------------

    private const val KEY_STEERING = "steering"
    private var steeringFlow: MutableStateFlow<Boolean>? = null

    fun steering(context: Context): StateFlow<Boolean> = steerFlow(context).asStateFlow()

    fun setSteering(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_STEERING, on).apply()
        steerFlow(context).value = on
    }

    @Synchronized
    private fun steerFlow(context: Context): MutableStateFlow<Boolean> =
        steeringFlow ?: MutableStateFlow(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_STEERING, false)).also { steeringFlow = it }

    // ---- Brake sensor over Bluetooth (beta): needs Virtual Ride Control in Homewind Karoo mode ----

    private const val KEY_BRAKE = "brake_sensor"
    private const val KEY_BRAKE_ADDRESS = "brake_sensor_address"
    private var brakeFlow: MutableStateFlow<Boolean>? = null

    fun brake(context: Context): StateFlow<Boolean> = brakeState(context).asStateFlow()

    /** The switch was set once (by the rider or by adding a sensor in the Karoo's list). */
    fun brakeChosen(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).contains(KEY_BRAKE)

    fun setBrake(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_BRAKE, on).apply()
        brakeState(context).value = on
    }

    @Synchronized
    private fun brakeState(context: Context): MutableStateFlow<Boolean> =
        brakeFlow ?: MutableStateFlow(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_BRAKE, false)).also { brakeFlow = it }

    /** Bluetooth address of the sensor connected last, null = none yet. */
    fun brakeSensor(context: Context): String? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_BRAKE_ADDRESS, null)

    fun setBrakeSensor(context: Context, address: String?) {
        if (brakeSensor(context) != address) {
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_BRAKE_ADDRESS, address).apply()
        }
    }

    /** How long the brake bar and the steering bar glide to a new value, in ms; one setting for both. */
    val BAR_STEPS = listOf(200, 500, 1_000)
    private const val KEY_BAR_STEP = "bar_step_ms"
    private var barStepFlow: MutableStateFlow<Int>? = null

    fun barStep(context: Context): StateFlow<Int> = barStepState(context).asStateFlow()

    /** Tap on the brake bar field: 0.2 → 0.5 → 1 → 0.2 s. Returns the new value. */
    @Synchronized
    fun nextBarStep(context: Context): Int {
        val flow = barStepState(context)
        val next = BAR_STEPS[(BAR_STEPS.indexOf(flow.value) + 1) % BAR_STEPS.size]
        setBarStep(context, next)
        return next
    }

    @Synchronized
    fun setBarStep(context: Context, ms: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY_BAR_STEP, ms).apply()
        barStepState(context).value = ms
    }

    fun barStepLabel(ms: Int): String = if (ms >= 1_000) "${ms / 1_000} s" else "0.${ms / 100} s"

    @Synchronized
    private fun barStepState(context: Context): MutableStateFlow<Int> =
        barStepFlow ?: MutableStateFlow(
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_BAR_STEP, BAR_STEPS[0]).takeIf { it in BAR_STEPS } ?: BAR_STEPS[0],
        ).also { barStepFlow = it }

    // ---- Homewind Light: the Karoo controls the fans itself (no Homewind device) ---------------

    private const val KEY_LIGHT = "light_mode"
    private const val KEY_LIGHT_FAN_MODE = "light_fan_mode"
    private const val KEY_LIGHT_HR_MIN = "light_hr_min"
    private const val KEY_LIGHT_HR_MAX = "light_hr_max"
    private const val KEY_LIGHT_COOLDOWN = "light_cooldown"
    private const val KEY_LIGHT_ACTIVE = "light_engine_active"
    private const val KEY_LIGHT_FTP = "light_ftp"
    private const val KEY_LIGHT_OFF_RIDE = "light_fans_off_ride"
    private var lightFtpFlow: MutableStateFlow<Int>? = null

    private var light: MutableStateFlow<Boolean>? = null
    private var lightFanModeFlow: MutableStateFlow<FanMode>? = null
    private var lightRangeFlow: MutableStateFlow<HrRange?>? = null
    private var lightCooldownFlow: MutableStateFlow<Int>? = null

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** "Fans controlled by": false = a Homewind device (default), true = this Karoo (Homewind Light). */
    fun lightMode(context: Context): StateFlow<Boolean> = lightFlow(context).asStateFlow()

    fun setLightMode(context: Context, on: Boolean) {
        // commit: the mode decides who controls the fans; it must not be lost with a process kill right after the switch.
        prefs(context).edit().putBoolean(KEY_LIGHT, on).commit()
        lightFlow(context).value = on
    }

    @Synchronized
    private fun lightFlow(context: Context): MutableStateFlow<Boolean> =
        light ?: MutableStateFlow(prefs(context).getBoolean(KEY_LIGHT, false)).also { light = it }

    /** Fan mode in Light: Pure (default), Smart or Hybrid. */
    fun lightFanMode(context: Context): StateFlow<FanMode> = lightFanModeState(context).asStateFlow()

    fun setLightFanMode(context: Context, mode: FanMode) {
        prefs(context).edit().putInt(KEY_LIGHT_FAN_MODE, mode.wire).apply()
        lightFanModeState(context).value = mode
    }

    @Synchronized
    private fun lightFanModeState(context: Context): MutableStateFlow<FanMode> =
        lightFanModeFlow ?: MutableStateFlow(FanMode.fromWire(prefs(context).getInt(KEY_LIGHT_FAN_MODE, FanMode.PURE.wire)) ?: FanMode.PURE)
            .also { lightFanModeFlow = it }

    /**
     * HR range in Light; null until it was set for the first time (from the Karoo profile's HR
     * zones, or by the rider). A stored pair that breaks the rules (50..200, gap 10) counts as not set.
     */
    fun lightRange(context: Context): StateFlow<HrRange?> = lightRangeState(context).asStateFlow()

    fun setLightRange(context: Context, range: HrRange) {
        if (!HrRange.valid(range.min, range.max)) return
        prefs(context).edit().putInt(KEY_LIGHT_HR_MIN, range.min).putInt(KEY_LIGHT_HR_MAX, range.max).apply()
        lightRangeState(context).value = range
    }

    @Synchronized
    private fun lightRangeState(context: Context): MutableStateFlow<HrRange?> =
        lightRangeFlow ?: run {
            val p = prefs(context)
            val min = p.getInt(KEY_LIGHT_HR_MIN, 0)
            val max = p.getInt(KEY_LIGHT_HR_MAX, 0)
            MutableStateFlow(if (HrRange.valid(min, max)) HrRange(min, max) else null).also { lightRangeFlow = it }
        }

    /** Cool-down −2..+2 (XS..XL) of Smart and Hybrid in Light, default 0. */
    fun lightCooldown(context: Context): StateFlow<Int> = lightCooldownState(context).asStateFlow()

    fun setLightCooldown(context: Context, cooldown: Int) {
        if (!FanConst.cooldownValid(cooldown)) return
        prefs(context).edit().putInt(KEY_LIGHT_COOLDOWN, cooldown).apply()
        lightCooldownState(context).value = cooldown
    }

    @Synchronized
    private fun lightCooldownState(context: Context): MutableStateFlow<Int> =
        lightCooldownFlow ?: MutableStateFlow(prefs(context).getInt(KEY_LIGHT_COOLDOWN, 0).takeIf { FanConst.cooldownValid(it) } ?: 0)
            .also { lightCooldownFlow = it }

    /**
     * FTP for Hybrid in Light: 0 = from the Karoo profile (default), else a manual value in watts
     * (100..500), which then wins over the profile (decision 4, revised 2026-12-12).
     */
    fun lightFtp(context: Context): StateFlow<Int> = lightFtpState(context).asStateFlow()

    fun setLightFtp(context: Context, watts: Int) {
        val v = if (watts <= 0) 0 else watts.coerceIn(FanConst.FTP_MIN_W, FanConst.FTP_MAX_W)
        prefs(context).edit().putInt(KEY_LIGHT_FTP, v).apply()
        lightFtpState(context).value = v
    }

    @Synchronized
    private fun lightFtpState(context: Context): MutableStateFlow<Int> =
        lightFtpFlow ?: MutableStateFlow(prefs(context).getInt(KEY_LIGHT_FTP, 0).let { if (it <= 0) 0 else it.coerceIn(FanConst.FTP_MIN_W, FanConst.FTP_MAX_W) })
            .also { lightFtpFlow = it }

    /**
     * The rider switched fan control OFF in the ride that is being recorded. Survives a process
     * kill (commit), so a restart in the same ride keeps OFF; cleared when the ride ends.
     */
    fun lightFansOffInRide(context: Context): Boolean = prefs(context).getBoolean(KEY_LIGHT_OFF_RIDE, false)

    fun setLightFansOffInRide(context: Context, off: Boolean) {
        if (lightFansOffInRide(context) != off) prefs(context).edit().putBoolean(KEY_LIGHT_OFF_RIDE, off).commit()
    }

    /**
     * Set while the Light engine runs and until its fans were switched off; survives a process
     * kill, so the next start knows that fans may still be running. Written at once (commit).
     */
    fun lightEngineActive(context: Context): Boolean = prefs(context).getBoolean(KEY_LIGHT_ACTIVE, false)

    fun setLightEngineActive(context: Context, active: Boolean) {
        if (lightEngineActive(context) != active) prefs(context).edit().putBoolean(KEY_LIGHT_ACTIVE, active).commit()
    }

    // ---- Ride app for Virtual Shifting and steering: OpenBikeControl (MyWhoosh ...) or Zwift ----

    /** Which protocol Virtual Shifting speaks; one at a time. */
    enum class RideApp { OBC, ZWIFT }

    private const val KEY_RIDE_APP = "ride_app"
    private var rideAppState: MutableStateFlow<RideApp>? = null

    fun rideApp(context: Context): StateFlow<RideApp> = rideAppFlow(context).asStateFlow()

    fun setRideApp(context: Context, app: RideApp) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_RIDE_APP, app.name).apply()
        rideAppFlow(context).value = app
    }

    @Synchronized
    private fun rideAppFlow(context: Context): MutableStateFlow<RideApp> =
        rideAppState ?: MutableStateFlow(
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_RIDE_APP, null)
                ?.let { v -> RideApp.entries.firstOrNull { it.name == v } } ?: RideApp.OBC,
        ).also { rideAppState = it }

    private const val KEY_INDOOR = "control_without_recording"
    private var indoorState: MutableStateFlow<Boolean>? = null

    /**
     * "Control without recording" (default off): Virtual Shifting also runs without a Karoo ride
     * recording, while a Homewind field is shown or an app is connected (riding with the ride
     * app recording). Off: only during a recording or paused ride, and in the settings for pairing.
     */
    fun controlWithoutRecording(context: Context): StateFlow<Boolean> = indoorFlow(context).asStateFlow()

    fun setControlWithoutRecording(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_INDOOR, on).apply()
        indoorFlow(context).value = on
    }

    @Synchronized
    private fun indoorFlow(context: Context): MutableStateFlow<Boolean> =
        indoorState ?: MutableStateFlow(
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_INDOOR, false),
        ).also { indoorState = it }

    private const val KEY_ZWIFT_ID = "zwift_identity"

    /**
     * The Karoo's identity for Zwift (address, serial base, MAC text), created once and kept:
     * Zwift remembers a device by it, a new one has to be paired again.
     * Stored as "<addr 12 hex>;<serial>;<mac>".
     */
    @Synchronized
    fun zwiftIdentity(context: Context): DeviceIdentity {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        prefs.getString(KEY_ZWIFT_ID, null)?.let { parseIdentity(it) }?.let { return it }
        val id = DeviceIdentity.random()
        val text = id.addr.joinToString("") { "%02X".format(it.toInt() and 0xFF) } + ";" + id.serialNumber + ";" + id.macAddress
        prefs.edit().putString(KEY_ZWIFT_ID, text).apply()
        return id
    }

    private fun parseIdentity(text: String): DeviceIdentity? = runCatching {
        val (addrHex, serial, mac) = text.split(";")
        require(addrHex.length == 12)
        val addr = ByteArray(6) { i -> addrHex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        DeviceIdentity(addr, serial.toLong(), mac)
    }.getOrNull()

    /** OBC device id (mDNS TXT `id`): random, made once per install, then stable. */
    @Synchronized
    fun obcDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        prefs.getString(KEY_OBC_ID, null)?.let { return it }
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        prefs.edit().putString(KEY_OBC_ID, id).apply()
        return id
    }
}
