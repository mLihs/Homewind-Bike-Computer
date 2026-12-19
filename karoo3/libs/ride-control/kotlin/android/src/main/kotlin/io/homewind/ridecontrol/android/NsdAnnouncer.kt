// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// Not compiled against the Android SDK here (none available) and never run on a Karoo or
// any Android device; written from the Android NsdManager documentation. Compiled and tested
// on the JVM against small API stubs (android/src/jvmStubs, tests in android/src/test; run by
// tools/build-offline.sh).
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
// clash; if neither arrives within unregisterTimeoutMs (5 s), it is registered anyway.
// Results are reported through the AnnouncerListener. Nothing throws out of NsdManager's
// callbacks: a registration that fails there (e.g. a TXT value too long) is reported FAILED;
// only start() itself rethrows (the transport catches it).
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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class NsdAnnouncer(
    context: Context,
    /** How long a withdrawal may take before a waiting start() registers anyway. */
    private val unregisterTimeoutMs: Long = UNREGISTER_TIMEOUT_MS,
) : Announcer {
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
            registerLocked(announcement, rethrow = true)
        }
    }

    override fun stop() {
        synchronized(lock) {
            next = null
            if (active != null && !unregistering) unregisterLocked()
        }
        runCatching { if (multicastLock.isHeld) multicastLock.release() }
    }

    /**
     * Registers [a]. A failure (setAttribute or registerService throwing) is reported FAILED and
     * leaves nothing active; it is rethrown only when [rethrow] (start()), never on NsdManager's
     * callback thread, where it would end the app.
     */
    private fun registerLocked(a: Announcement, rethrow: Boolean = false) {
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
            override fun onServiceUnregistered(info: NsdServiceInfo) = unregistered(this, null)
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "unregistration failed: $errorCode")
                unregistered(this, null)
            }
        }
        active = l
        report(AnnouncementState.REGISTERING, a.instance)
        try {
            // Inside the try: setAttribute throws for a TXT entry Android does not take (e.g. too long).
            val info = NsdServiceInfo().apply {
                serviceName = a.instance
                serviceType = a.serviceType
                port = a.port
                for ((k, v) in a.txt) setAttribute(k, v)
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: RuntimeException) {
            Log.w(TAG, "register failed: $e")
            active = null
            report(AnnouncementState.FAILED, e.toString())
            if (rethrow) throw e
        }
    }

    private fun unregisterLocked() {
        val l = active ?: return
        unregistering = true
        try {
            nsd.unregisterService(l)
        } catch (e: RuntimeException) {
            // IllegalArgumentException: not registered (registration failed); anything else: the
            // withdrawal did not start. Either way no callback will come: nothing to wait for.
            Log.w(TAG, "unregister: $e")
            active = null
            unregistering = false
            report(AnnouncementState.STOPPED, null)
            return
        }
        // A lost onServiceUnregistered / onUnregistrationFailed must not block later starts.
        timer.schedule(Runnable { unregistered(l, "unregistration timed out") }, unregisterTimeoutMs, TimeUnit.MILLISECONDS)
    }

    /** The withdrawal of [l] is over (callback, or [timeout] reason): register a waiting start(). */
    private fun unregistered(l: NsdManager.RegistrationListener, timeout: String?) {
        synchronized(lock) {
            if (active !== l || !unregistering) return
            if (timeout != null) Log.w(TAG, timeout)
            active = null
            unregistering = false
            report(AnnouncementState.STOPPED, timeout)
            next?.let { next = null; registerLocked(it) }
        }
    }

    companion object {
        const val UNREGISTER_TIMEOUT_MS = 5_000L
        private const val TAG = "HrcNsd"
        // One daemon thread for the withdrawal timeouts of all announcers.
        private val timer: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "hrc-nsd-timeout").apply { isDaemon = true } }
        }
    }
}
