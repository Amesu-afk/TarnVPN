package io.nekohasekai.sfa.utils

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL

/**
 * Host guards for the app's own HTTP clients. A hostile subscription can answer with a
 * redirect to loopback/LAN; without a check the app would fetch the user's local services.
 * Direct requests resolve the host on this device and reject private answers. Tunneled
 * requests deliberately hand the hostname to the core (the device must not resolve it while
 * the VPN is up): they reject literal/local names here, and the generated config keeps the
 * app-proxy loopback outside the `ip_is_private -> direct` rule so a domain resolving to a
 * LAN address is dialed by the exit, never by this device.
 */
internal object UrlGuard {
    private val IPV4 = Regex("^(?:\\d{1,3}\\.){3}\\d{1,3}$")

    /** User-supplied URLs may live on the LAN; only scheme/host/port/userinfo are checked. */
    fun validateBasicTarget(target: URL) {
        require(target.protocol.equals("https", ignoreCase = true)) { "HTTPS required" }
        require(target.userInfo == null) { "Credentials in URL are not allowed" }
        require(target.host.isNotBlank()) { "Missing host" }
        require(target.port == -1 || target.port in 1..65535) { "Invalid port" }
    }

    /** Redirect targets come from the remote server: resolve and refuse loopback/LAN hosts. */
    fun validateRedirectTarget(target: URL) {
        validateBasicTarget(target)
        val host = bareHost(target.host)
        require(!isLocalName(host)) { "Local host is not allowed" }
        val addresses = try {
            InetAddress.getAllByName(host)
        } catch (e: Exception) {
            throw IllegalArgumentException("Host cannot be resolved: $host", e)
        }
        require(addresses.isNotEmpty()) { "Host cannot be resolved: $host" }
        for (address in addresses) {
            if (isBlockedAddress(address)) {
                throw IllegalArgumentException("Private or local address is not allowed")
            }
        }
    }

    fun validateTunnelTarget(target: URL) {
        validateBasicTarget(target)
        val host = bareHost(target.host)
        require(!isLocalName(host)) { "Local host is not allowed" }
        if (!looksLikeIpLiteral(host)) return
        val address = try {
            InetAddress.getByName(host)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid IP literal: $host", e)
        }
        if (isBlockedAddress(address)) {
            throw IllegalArgumentException("Private or local address is not allowed")
        }
    }

    private fun bareHost(host: String): String = host.removeSurrounding("[", "]")

    private fun isLocalName(host: String): Boolean = host.equals("localhost", ignoreCase = true) || host.endsWith(".localhost", ignoreCase = true)

    private fun looksLikeIpLiteral(host: String): Boolean = host.contains(':') || IPV4.matches(host)

    private fun isBlockedAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return true
        }
        val bytes = address.address
        when (address) {
            is Inet4Address -> {
                if (bytes.size == 4) {
                    val first = bytes[0].toInt() and 0xFF
                    // 0.0.0.0/8 ("this network") and 100.64.0.0/10 (CGNAT).
                    if (first == 0) return true
                    if (first == 100 && (bytes[1].toInt() and 0xFF) in 64..127) return true
                }
            }
            is Inet6Address -> {
                if (bytes.size == 16) {
                    // IPv6 unique local fc00::/7.
                    if ((bytes[0].toInt() and 0xFE) == 0xFC) return true
                    // IPv4-mapped ::ffff:a.b.c.d.
                    if (bytes.copyOfRange(0, 10).all { it == 0.toByte() } &&
                        (bytes[10].toInt() and 0xFF) == 0xFF &&
                        (bytes[11].toInt() and 0xFF) == 0xFF
                    ) {
                        val embedded = InetAddress.getByAddress(bytes.copyOfRange(12, 16))
                        if (isBlockedAddress(embedded)) return true
                    }
                }
            }
        }
        return false
    }
}
