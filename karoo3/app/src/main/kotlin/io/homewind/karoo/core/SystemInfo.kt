package io.homewind.karoo.core

/**
 * `GET /api/v1/system/info`: `key=value` lines. [hostname] (`homewind-<8 hex>`, the DHCP and
 * mDNS name) comes with Homewind 2.2; older firmware has only name and version.
 */
data class SystemInfo(val name: String?, val version: String?, val hostname: String?) {
    /** "Homewind 2.7.0", or what is known of it. */
    val label: String get() = listOfNotNull(name, version).joinToString(" ").ifEmpty { "Homewind" }

    /** The mDNS host name as the device reports it, with the ".local" suffix of mDNS. */
    val mdnsName: String? get() = hostname?.let { if (it.endsWith(".local")) it else "$it.local" }

    companion object {
        fun parse(body: String): SystemInfo {
            val kv = HashMap<String, String>()
            for (raw in body.lineSequence()) {
                val line = raw.trim()
                val eq = line.indexOf('=')
                if (eq > 0) kv[line.substring(0, eq)] = line.substring(eq + 1).trim()
            }
            fun value(key: String) = kv[key]?.takeIf { it.isNotEmpty() }
            return SystemInfo(value("name"), value("version"), value("hostname"))
        }
    }
}
