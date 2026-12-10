// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.util.Log
import io.homewind.karoo.Prefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Shift log: RX/TX, connections, state changes and alerts (keep-alives counted only).
 * Always to logcat, tag `HomewindShift` (`adb logcat -v time -s HomewindShift`). With the debug
 * switch in the settings also, with timestamps, to `shift-log.txt` in the app's external files dir
 * (`adb pull /sdcard/Android/data/io.homewind.karoo/files/shift-log.txt`); rotated at [MAX_BYTES].
 */
object ShiftLog {
    private const val TAG = "HomewindShift"
    private const val FILE_NAME = "shift-log.txt"
    private const val MAX_BYTES = 1_000_000L

    @Volatile private var file: File? = null
    @Volatile private var context: Context? = null

    /** File writes off the calling thread (the socket thread must not wait for storage). */
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "homewind-shift-log").apply { isDaemon = true } }

    fun init(context: Context) {
        val ctx = context.applicationContext
        this.context = ctx
        file = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, FILE_NAME)
    }

    private val recent = ArrayDeque<String>()
    private const val RECENT = 14
    private val TIME = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("HH:mm:ss", Locale.US)
    }

    /** Last lines for the settings screen (diagnosis without adb). */
    fun recent(): List<String> = synchronized(recent) { recent.toList() }

    fun d(message: String) {
        Log.d(TAG, message)
        synchronized(recent) {
            recent.addLast("${TIME.get()!!.format(Date())} $message")
            while (recent.size > RECENT) recent.removeFirst()
        }
        toFile(message)
    }

    fun e(message: String, error: Throwable) {
        Log.e(TAG, message, error)
        toFile("$message: $error")
    }

    private fun toFile(message: String) {
        val ctx = context ?: return
        if (!Prefs.shiftLogToFile(ctx).value) return
        val target = file ?: return
        val at = System.currentTimeMillis()
        writer.execute {
            runCatching {
                if (target.length() > MAX_BYTES) target.renameTo(File(target.parentFile, "$FILE_NAME.1"))
                target.appendText("${FORMAT.get()!!.format(Date(at))} $message\n")
            }
        }
    }

    private val FORMAT = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }
}
