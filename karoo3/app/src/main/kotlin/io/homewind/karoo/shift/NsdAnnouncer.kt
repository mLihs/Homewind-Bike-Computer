// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager

/**
 * Announces the Karoo as OBC controller with Android's NsdManager (mDNS / DNS-SD):
 * `Homewind Karoo._openbikecontrol._tcp` with the TXT fields of the spec (`MDNS.md`).
 *
 * - A new [NsdManager.RegistrationListener] per registration; the old one is unregistered first.
 * - Android may rename the instance on a name conflict ("Homewind Karoo (2)"): the name it
 *   registered is logged in [NsdManager.RegistrationListener.onServiceRegistered].
 * - The mDNS host name is the system's (`setHost` is ignored on Android 12). Check from a Mac:
 *   `dns-sd -B _openbikecontrol._tcp` and `dns-sd -L "Homewind Karoo" _openbikecontrol._tcp`.
 * - Holds a Wi-Fi multicast lock while announced (as [io.homewind.karoo.Discovery] does).
 */
class NsdAnnouncer(
    context: Context,
    /** Unique and stable per install (TXT `id`). */
    private val deviceId: String,
    private val log: (String) -> Unit,
) : ServiceAnnouncer {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val multicastLock = context.applicationContext.getSystemService(WifiManager::class.java)
        .createMulticastLock("homewind-shift")
        .apply { setReferenceCounted(false) }
    private var listener: NsdManager.RegistrationListener? = null

    @Synchronized
    override fun announce(port: Int) {
        withdraw()
        runCatching { multicastLock.acquire() }.onFailure { log("multicast lock failed: $it") }
        val info = NsdServiceInfo().apply {
            serviceName = NAME
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("version", "1")
            setAttribute("id", deviceId)
            setAttribute("name", NAME)
            setAttribute("service-uuids", SERVICE_UUID)
            setAttribute("manufacturer", "Homewind")
            setAttribute("model", "Karoo 3")
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) =
                log("mDNS registered as \"${serviceInfo.serviceName}\" $SERVICE_TYPE port $port")

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) =
                log("mDNS registration failed: $errorCode")

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) =
                log("mDNS unregistered \"${serviceInfo.serviceName}\"")

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) =
                log("mDNS unregistration failed: $errorCode")
        }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            listener = l
        } catch (e: Exception) {
            log("mDNS register threw: $e")
        }
    }

    @Synchronized
    override fun withdraw() {
        listener?.let { l -> runCatching { nsd.unregisterService(l) }.onFailure { log("mDNS unregister threw: $it") } }
        listener = null
        runCatching { if (multicastLock.isHeld) multicastLock.release() }
    }

    companion object {
        const val NAME = "Homewind Karoo"
        const val SERVICE_TYPE = "_openbikecontrol._tcp"

        /** OBC service UUID (TXT `service-uuids`). */
        const val SERVICE_UUID = "d273f680-d548-419d-b9d1-fa0472345229"
    }
}
