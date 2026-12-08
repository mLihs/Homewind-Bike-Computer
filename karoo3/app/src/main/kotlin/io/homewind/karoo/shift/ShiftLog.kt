// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.util.Log

/** Shift log: logcat tag `HomewindShift` (`adb logcat -s HomewindShift`). */
object ShiftLog {
    private const val TAG = "HomewindShift"

    fun d(message: String) {
        Log.d(TAG, message)
    }

    fun e(message: String, error: Throwable) {
        Log.e(TAG, message, error)
    }
}
