package io.homewind.karoo

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.widget.TextView

/**
 * Opened by a tap on a field that shows "Wi-Fi off". Turns Wi-Fi on directly and closes at once
 * (allowed because the app targets Android 9, see targetSdk in build.gradle.kts). If the Karoo
 * refuses that, it falls back to the system's Wi-Fi panel, then the Wi-Fi settings, then a hint.
 */
class WifiActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (turnWifiOn()) {
            HomewindRuntime.wifiTurningOn() // the field shows "Turning Wi-Fi on…"
            finish()
            return
        }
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

    private fun turnWifiOn(): Boolean = try {
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION") // works for targetSdk 28
        // Already on but not connected to a network: nothing to switch, the panel below shows the networks.
        val accepted = !wifi.isWifiEnabled && wifi.setWifiEnabled(true)
        Log.d(TAG, "setWifiEnabled(true) accepted=$accepted")
        accepted
    } catch (e: Exception) {
        Log.w(TAG, "cannot turn Wi-Fi on: $e")
        false
    }

    private companion object {
        const val TAG = "HomewindWifi"
    }
}
