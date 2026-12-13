package io.homewind.karoo.light.setup

/** One HTTPS request of a cloud login. [body]: null = no body; "" = an empty body (POST). */
class CloudRequest(
    val method: String = "GET",
    val url: String,
    val headers: List<Pair<String, String>> = emptyList(),
    val body: String? = null,
    val timeoutMs: Int = 15_000,
) {
    /** Never prints the address or the headers: they carry tokens. */
    override fun toString(): String = "CloudRequest($method ${CloudUrl.host(url)})"
}

class CloudResponse(
    /** HTTP status, or [NO_CONNECTION], [TIMEOUT], [UNREADABLE]. */
    val status: Int,
    val headers: List<Pair<String, String>> = emptyList(),
    val body: ByteArray = ByteArray(0),
) {
    fun header(name: String): String? = headers.lastOrNull { it.first.equals(name, ignoreCase = true) }?.second

    fun headers(name: String): List<String> = headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

    val text: String get() = String(body, Charsets.UTF_8)

    companion object {
        const val NO_CONNECTION = -1
        const val TIMEOUT = -2
        const val UNREADABLE = -3

        /** A request did not go out because it was not for an HTTPS address. */
        const val REFUSED = -4
    }
}

/**
 * HTTPS client of the cloud logins: one request at a time, HTTPS only, redirects are never
 * followed (the login follows them by hand and collects every `Set-Cookie`).
 */
interface CloudHttp {
    fun perform(request: CloudRequest): CloudResponse
}

/** URL helpers of the login flows. Port of the firmware's `FsHttp.cpp` (`splitUrl`, `resolveUrl`). */
object CloudUrl {
    /** Host of an `https://host[:port]/…` address in lower case; null when the address has none or carries user info. */
    fun host(url: String): String? {
        val n = url.indexOf('#').let { if (it < 0) url.length else it }
        val p = url.indexOf("://")
        if (p < 0 || p >= n) return null
        val early = url.indexOfAny(charArrayOf('/', '?'))
        if (early in 0 until p) return null
        val start = p + 3
        val end = url.indexOfAny(charArrayOf('/', '?'), start).let { if (it < 0 || it > n) n else it }
        val out = StringBuilder()
        for (k in start until end) {
            val c = url[k]
            if (c == '@') return null // no user info in URLs we follow
            if (c == ':') break
            out.append(c.lowercaseChar())
        }
        return out.toString().ifEmpty { null }
    }

    fun isHttps(url: String): Boolean = url.startsWith("https://") && host(url) != null

    /** HTTPS, and the host is one of [domains] or a subdomain of one. */
    fun isHttpsIn(url: String, domains: List<String>): Boolean {
        if (!isHttps(url)) return false
        val h = host(url)?.trimEnd('.') ?: return false
        return domains.any { h == it || h.endsWith(".$it") }
    }

    /** Resolves a `Location` header against the URL it came from. */
    fun resolve(base: String, location: String): String {
        val loc = location.substringBefore('#')
        // Absolute only if the scheme comes before any '/' or '?': "/a?next=https://x" is a path.
        val scheme = loc.indexOf("://")
        if (scheme >= 0) {
            val first = loc.indexOfAny(charArrayOf('/', '?'))
            if (first < 0 || first > scheme) return loc
        }
        val p = base.indexOf("://")
        if (p < 0) return loc
        if (loc.startsWith("//")) return base.substring(0, p + 1) + loc
        val hostEnd = base.indexOfAny(charArrayOf('/', '?', '#'), p + 3)
        val origin = if (hostEnd < 0) base else base.substring(0, hostEnd)
        if (loc.startsWith("/")) return origin + loc
        var path = "/"
        if (hostEnd >= 0 && base[hostEnd] == '/') {
            val rest = base.substring(hostEnd)
            val q = rest.indexOfAny(charArrayOf('?', '#'))
            path = if (q < 0) rest else rest.substring(0, q)
        }
        return when {
            loc.isEmpty() -> origin + path
            loc.startsWith("?") -> origin + path + loc // same path, new query
            else -> origin + path.substring(0, path.lastIndexOf('/') + 1) + loc
        }
    }
}

/**
 * Cookies of one login. Port of the firmware's `CookieJar`: a server may set cookies for its own
 * host or a parent domain (not a bare TLD); expired cookies are dropped; values are never logged.
 */
class CookieJar {
    private class Cookie(val name: String, val value: String, val domain: String, val hostOnly: Boolean)

    private val items = ArrayList<Cookie>()

    val size: Int get() = items.size

    /** [host]: the host the response came from. */
    fun setFromHeader(host: String, raw: String) {
        val h = host.lowercase()
        if (h.isEmpty()) return
        val parts = raw.split(';')
        val pair = parts[0].trim(' ', '\t')
        val eq = pair.indexOf('=')
        if (eq <= 0) return
        val name = pair.substring(0, eq).trim(' ', '\t')
        val value = pair.substring(eq + 1).trim(' ', '\t')
        if (name.length >= NAME_MAX || value.length >= VALUE_MAX) return
        var domain = h
        var hostOnly = true
        var expired = false
        for (attr in parts.drop(1)) {
            val a = attr.trim(' ', '\t')
            val aeq = a.indexOf('=')
            val key = (if (aeq < 0) a else a.substring(0, aeq)).trim(' ', '\t').lowercase()
            val v = if (aeq < 0) "" else a.substring(aeq + 1).trim(' ', '\t')
            when {
                key == "domain" && v.isNotEmpty() -> {
                    val d = v.removePrefix(".").lowercase()
                    // Only the own domain or a parent, and never a bare TLD.
                    if (!domainMatches(h, d) || !d.contains('.')) return
                    domain = d
                    hostOnly = false
                }
                key == "max-age" -> v.toLongOrNull()?.let { if (it <= 0) expired = true }
                key == "expires" -> {
                    // Good enough for "delete this cookie": a four-digit year in the past.
                    Regex("(?<!\\d)\\d{4}(?!\\d)").find(v)?.value?.toIntOrNull()?.let { if (it < 2020) expired = true }
                }
            }
        }
        items.removeAll { it.name == name && it.domain == domain && it.hostOnly == hostOnly }
        if (!expired && items.size < MAX_COOKIES) items += Cookie(name, value, domain, hostOnly)
    }

    /** The `Cookie` header for [host]: what a browser would send, then [extra] (extra wins on equal names). */
    fun headerFor(host: String, extra: List<Pair<String, String>> = emptyList()): String {
        val h = host.lowercase()
        val out = ArrayList<String>()
        for (c in items) {
            if (if (c.hostOnly) h != c.domain else !domainMatches(h, c.domain)) continue
            if (extra.any { it.first == c.name }) continue
            out += "${c.name}=${c.value}"
        }
        extra.forEach { out += "${it.first}=${it.second}" }
        return out.joinToString("; ")
    }

    /** Value of the cookie set last under [name]. */
    fun get(name: String): String? = items.lastOrNull { it.name == name }?.value

    fun clear() = items.clear()

    private fun domainMatches(host: String, domain: String): Boolean =
        host == domain || (host.length > domain.length && host.endsWith(domain) && host[host.length - domain.length - 1] == '.')

    private companion object {
        const val MAX_COOKIES = 24
        const val NAME_MAX = 64
        const val VALUE_MAX = 1024
    }
}
