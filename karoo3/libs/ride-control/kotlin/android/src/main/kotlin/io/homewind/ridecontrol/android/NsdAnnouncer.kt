// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// UNTESTED: not compiled in this repository (no Android SDK) and never run on a
// Karoo or any Android device. Written from the Android NsdManager documentation.
//
// Announces a service with Android's NsdManager, for both protocols: Zwift
// (`_wahoo-fitness-tnp._tcp`, NETWORK.md section 2) and OBC (`_openbikecontrol._tcp`,
// TXT from ObcAnnouncement). Use one instance per service. Holds a Wi-Fi multicast lock
// while announced, as the Karoo app's own NsdAnnouncer does.
// Open points: whether NsdManager accepts the 17-character service name
// "wahoo-fitness-tnp" (RFC 6763 allows 15; ESP-IDF and Apple accept it); the
// host name cannot be set (NsdManager uses the device's own); behaviour behind
// Wi-Fi repeaters.
//
// NsdManager unregisters asynchronously. A start() that comes while the previous
// registration is still being withdrawn is kept and registered once
// onServiceUnregistered (or onUnregistrationFailed) has arrived, so the two do not
// clash. Results are reported through the AnnouncerListener.
package io.homewind.ridecontrol.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import android.net.wifi.WifiManager
import io.homewind.ridecontrol.core.Announcement
import io.homewind.ridecontrol.core.AnnouncementState
import io.homewind.ridecontrol.core.Announcer
import io.homewind.ridecontrol.core.AnnouncerListener

class NsdAnnouncer(context: Context) : Announcer {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val multicastLock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        .createMulticastLock("homewind-ride-control")
        .apply { setReferenceCounted(false) }
    private val lock = Any()
    private var active: NsdManager.RegistrationListener? = null   // registered or registering
    private var unregistering = false                              // waiting for the callback
    private var next: Announcement? = null                         // start() that waits for it
    @Volatile private var listener: AnnouncerListener? = null

    override fun setListener(listener: AnnouncerListener?) { this.listener = listener }

    private fun report(s: AnnouncementState, detail: String?) = listener?.onAnnouncementState(s, detail)

    override fun start(announcement: Announcement) {
        runCatching { multicastLock.acquire() }.onFailure { Log.w(TAG, "multicast lock failed: $it") }
        synchronized(lock) {
            if (active != null && !unregistering) unregisterLocked()
            if (unregistering) {
                next = announcement
                return
            }
            registerLocked(announcement)
        }
    }

    override fun stop() {
        synchronized(lock) {
            next = null
            if (active != null && !unregistering) unregisterLocked()
        }
        runCatching { if (multicastLock.isHeld) multicastLock.release() }
    }

    private fun registerLocked(a: Announcement) {
        val info = NsdServiceInfo().apply {
            serviceName = a.instance
            serviceType = a.serviceType
            port = a.port
            for ((k, v) in a.txt) setAttribute(k, v)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                // NsdManager may rename the instance on a conflict; Zwift then shows the new name.
                Log.i(TAG, "registered as \"${info.serviceName}\"")
                // A late callback of a registration that was replaced or is being withdrawn changes nothing.
                synchronized(lock) {
                    if (active !== this || unregistering) return
                    report(AnnouncementState.REGISTERED, info.serviceName)
                }
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "registration failed: $errorCode")
                synchronized(lock) {
                    if (active !== this) return
                    active = null
                    unregistering = false
                    report(AnnouncementState.FAILED, "registration failed: $errorCode")
                    next?.let { next = null; registerLocked(it) }
                }
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = unregistered(this)
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "unregistration failed: $errorCode")
                unregistered(this)
            }
        }
        active = l
        report(AnnouncementState.REGISTERING, a.instance)
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: RuntimeException) {
            active = null
            report(AnnouncementState.FAILED, e.toString())
            throw e
        }
    }

    private fun unregisterLocked() {
        val l = active ?: return
        unregistering = true
        try {
            nsd.unregisterService(l)
        } catch (e: IllegalArgumentException) {
            // not registered (registration failed): nothing to wait for
            active = null
            unregistering = false
            report(AnnouncementState.STOPPED, null)
        }
    }

    private fun unregistered(l: NsdManager.RegistrationListener) {
        synchronized(lock) {
            if (active !== l) return
            active = null
            unregistering = false
            report(AnnouncementState.STOPPED, null)
            next?.let { next = null; registerLocked(it) }
        }
    }

    private companion object { const val TAG = "HrcNsd" }
}
