package io.homewind.karoo.light.setup

import android.app.Activity
import android.os.Bundle
import io.homewind.karoo.ModePage
import io.homewind.karoo.Prefs

/**
 * Compact settings for the ride: opened by a tap on the "Homewind settings" field, Close
 * returns to the ride. Shows the page of the mode in use without its lower part: Homewind
 * Karoo without the fans, Homewind Companion without the device section. Changes apply at once.
 */
class LightSettingsActivity : Activity() {
    private lateinit var page: ModePage

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = ModePage(this, karoo = Prefs.lightMode(this).value, full = false).also { it.create() }
    }

    override fun onStart() {
        super.onStart()
        page.start()
    }

    override fun onStop() {
        page.stop()
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!page.back()) finishAndRemoveTask()
    }
}
