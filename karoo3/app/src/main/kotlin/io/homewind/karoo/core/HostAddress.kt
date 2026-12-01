package io.homewind.karoo.core

/**
 * The Homewind address the user types or the search finds: an IPv4 address or host name,
 * optionally with ":port". Anything else (spaces, paths, "user@", IPv6) is rejected, so the
 * address can be put into "http://<host>/..." without building a different or invalid URL.
 */
object HostAddress {
    private val VALID = Regex("^[A-Za-z0-9]([A-Za-z0-9.-]{0,252})(:[0-9]{1,5})?$")

    /** Strips "http://", "https://" and trailing slashes: "http://192.168.1.20/" → "192.168.1.20". */
    fun normalize(input: String): String =
        input.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')

    fun isValid(host: String): Boolean {
        if (!VALID.matches(host) || ".." in host) return false
        val port = host.substringAfter(':', "")
        return port.isEmpty() || port.toInt() in 1..65535
    }
}
