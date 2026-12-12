package io.homewind.karoo.light

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import io.homewind.karoo.light.fan.LightNet
import io.homewind.karoo.net.WifiWatcher
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Sockets and searches on the Karoo's Wi-Fi network: sockets are bound to the Wi-Fi [android.net.Network]
 * of [WifiWatcher], broadcasts and mDNS run with a multicast lock (pattern of [io.homewind.karoo.Discovery]).
 */
class AndroidLightNet(context: Context) : LightNet {
    private val app = context.applicationContext

    private val multicastLock by lazy {
        (app.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createMulticastLock("homewind-light")
            .apply { setReferenceCounted(true) }
    }

    override fun udpSocket(): DatagramSocket = DatagramSocket().also { s ->
        WifiWatcher.network?.let { n -> runCatching { n.bindSocket(s) }.onFailure { LightLog.d("bind udp failed: ${it.javaClass.simpleName}") } }
    }

    override fun tcpSocket(): Socket = Socket().also { s ->
        WifiWatcher.network?.let { n -> runCatching { n.bindSocket(s) }.onFailure { LightLog.d("bind tcp failed: ${it.javaClass.simpleName}") } }
    }

    override fun broadcastAddresses(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        out += InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1))
        runCatching {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val links = WifiWatcher.network?.let { cm.getLinkProperties(it) }?.linkAddresses.orEmpty()
            for (la in links) {
                val a = la.address as? Inet4Address ?: continue
                val prefix = la.prefixLength
                if (prefix !in 1..30) continue
                val ip = ByteBuffer.wrap(a.address).int
                val hostBits = (1 shl (32 - prefix)) - 1
                out += InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(ip or hostBits).array())
            }
        }
        return out.toList()
    }

    override fun <T> withMulticast(block: () -> T): T {
        runCatching { multicastLock.acquire() }
        try {
            return block()
        } finally {
            runCatching { if (multicastLock.isHeld) multicastLock.release() }
        }
    }

    @Suppress("DEPRECATION") // resolveService is fine on the Karoo's Android version
    override fun resolveMdns(serviceType: String, timeoutMs: Long, match: (instanceName: String) -> Boolean): String? = withMulticast {
        val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
        val main = Handler(Looper.getMainLooper())
        val result = AtomicReference<String?>(null)
        val done = CountDownLatch(1)
        fun resolve(info: NsdServiceInfo, triesLeft: Int) {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    // One resolve at a time on this Android version: try again shortly.
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && triesLeft > 0 && done.count > 0) {
                        main.postDelayed({ if (done.count > 0) runCatching { resolve(info, triesLeft - 1) } }, 500)
                    }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val ip = (serviceInfo.host as? Inet4Address)?.hostAddress ?: return // the fans are IPv4 only
                    if (result.compareAndSet(null, ip)) done.countDown()
                }
            })
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                LightLog.d("mDNS search failed: $errorCode")
                done.countDown()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                if (result.get() == null && match(name)) runCatching { resolve(serviceInfo, 4) }
            }
        }
        try {
            nsd.discoverServices("$serviceType.", NsdManager.PROTOCOL_DNS_SD, listener)
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            LightLog.d("mDNS search failed: ${e.javaClass.simpleName}")
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
            main.removeCallbacksAndMessages(null)
        }
        result.get()
    }
}
