package io.homewind.karoo

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.widget.TextView

/**
 * Opened by a tap on a field that shows "Wi-Fi off". Tries the system's Wi-Fi panel, then the
 * Wi-Fi settings; if the Karoo offers neither, it shows where to turn Wi-Fi on. An app cannot
 * turn Wi-Fi on itself (Android 10 and later).
 */
class WifiActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        for (action in listOf(Settings.Panel.ACTION_WIFI, Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS)) {
            try {
                startActivity(Intent(action))
                Log.d(TAG, "opened $action")
                finish()
                return
            } catch (e: Exception) { // not present on this device, or not allowed
                Log.w(TAG, "cannot open $action: $e")
            }
        }
        setContentView(
            TextView(this).apply {
                text = "Wi-Fi is off.\n\nSwipe down from the top of the screen and turn Wi-Fi on.\n\nTap to close."
                textSize = 20f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.BLACK)
                gravity = Gravity.CENTER
                setPadding(32, 32, 32, 32)
                setOnClickListener { finishAndRemoveTask() }
            },
        )
    }

    private companion object {
        const val TAG = "HomewindWifi"
    }
}
