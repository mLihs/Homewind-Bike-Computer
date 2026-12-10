package io.homewind.karoo

import android.content.Context
import io.homewind.karoo.core.HostAddress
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
    }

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

    /** Switch "Virtual Shifting (direct)", default off; process-wide, so the running service reacts. */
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
