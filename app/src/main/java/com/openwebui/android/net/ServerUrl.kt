package com.openwebui.android.net

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Normalizes user-entered server addresses: defaults to HTTPS, never stores a trailing slash,
 * drops any query/fragment and rejects URLs with embedded credentials (N1, D2).
 */
object ServerUrl {
    fun normalize(input: String?): String? {
        val trimmed = input?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val hasHttpScheme = trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        val explicitScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*://").find(trimmed)
        if (explicitScheme != null && !hasHttpScheme) return null
        val withScheme = if (hasHttpScheme) trimmed else "https://$trimmed"
        val parsed = withScheme.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        val clean = parsed.newBuilder()
            .encodedQuery(null)
            .encodedFragment(null)
            .build()
        return clean.toString().trimEnd('/')
    }

    /**
     * Plain HTTP is allowed only for a server on the local network (N1). Returns true for
     * localhost, loopback, private IPv4 (10/8, 172.16/12, 192.168/16, 169.254/16), carrier-grade
     * NAT/Tailscale ranges (100.64/10), mDNS `.local` names, and IPv6 loopback/link-local/ULA.
     */
    fun isLocalNetworkHttp(normalizedUrl: String): Boolean {
        val url = normalizedUrl.toHttpUrlOrNull() ?: return false
        if (url.scheme != "http") return false
        val host = url.host.lowercase().removePrefix("[").removeSuffix("]")
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".localhost")) return true
        if (host.contains(':')) {
            return host == "::1" ||
                host == "0:0:0:0:0:0:0:1" ||
                host.startsWith("fe80:") ||
                host.startsWith("fc") ||
                host.startsWith("fd")
        }
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return when {
            octets[0] == 10 -> true
            octets[0] == 127 -> true
            octets[0] == 192 && octets[1] == 168 -> true
            octets[0] == 172 && octets[1] in 16..31 -> true
            octets[0] == 169 && octets[1] == 254 -> true
            octets[0] == 100 && octets[1] in 64..127 -> true
            else -> false
        }
    }
}
