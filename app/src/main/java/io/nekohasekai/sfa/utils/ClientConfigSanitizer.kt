package io.nekohasekai.sfa.utils

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

/**
 * Fail-closed validation for profiles that do not come from Tarn's own generator.
 *
 * A sing-box config can start arbitrary network services. Accepting those in a VPN client
 * turns a malicious imported or remotely updated profile into an open LAN proxy or an
 * unauthenticated pprof endpoint. Only TUN inbounds and the app-owned authenticated loopback
 * SOCKS inbound are allowed, and TUN capture must cover both IPv4 and IPv6.
 *
 * Field lookup is case-insensitive because sing-box's JSON decoder accepts `Inbounds`,
 * `Experimental`, and other case variants. Duplicate protected keys are rejected instead of
 * allowing a sanitizer/core interpretation mismatch.
 */
object ClientConfigSanitizer {
    private val IPV4 = Regex("^(?:\\d{1,3}\\.){3}\\d{1,3}$")
    private val NUMERIC_SEGMENT = Regex("^\\d{1,3}$")
    private val IPV6_LITERAL = Regex("^[0-9A-Fa-f:.]+$")

    /** Matchers narrow enough that a rule sending them direct cannot bypass the whole VPN. */
    private val ROUTE_RULE_NARROW_KEYS = setOf(
        "domain", "domain_suffix", "domain_keyword", "domain_regex", "geosite",
        "geoip", "source_geoip", "ip_cidr", "source_ip_cidr", "ip_is_private",
        "port", "port_range", "source_port", "source_port_range",
        "process_name", "package_name", "user", "rule_set", "query_type",
        "domain_type", "method", "host", "path", "protocol",
    )

    fun sanitize(configJson: String, requireTun: Boolean = false): String {
        val config = JSONObject(configJson)
        canonicalizeKey(config, "experimental")?.let {
            val experimental = config.optJSONObject(it)
                ?: throw IllegalArgumentException("experimental must be an object")
            val keys = experimental.keys().asSequence().toList()
            if (keys.any { it.lowercase() != "cache_file" }) {
                throw IllegalArgumentException("Only experimental.cache_file is allowed in client profiles")
            }
            if (keys.size > 1) throw IllegalArgumentException("Duplicate experimental.cache_file keys")
            keys.singleOrNull()?.let {
                canonicalizeKey(experimental, "cache_file")
                val cache = experimental.optJSONObject("cache_file")
                    ?: throw IllegalArgumentException("experimental.cache_file must be an object")
                if (singleKey(cache, "path") != null) {
                    throw IllegalArgumentException("Custom cache_file.path is not allowed")
                }
                replaceKey(cache, "store_dns", false)
            }
        }
        canonicalizeKey(config, "dns")?.let {
            val dns = config.optJSONObject(it)
                ?: throw IllegalArgumentException("dns must be an object")
            canonicalizeKey(dns, "optimistic")?.let {
                val optimistic = dns.optJSONObject("optimistic")
                    ?: throw IllegalArgumentException("dns.optimistic must be an object")
                replaceKey(optimistic, "timeout", "1h")
            }
            // Note: dns.final=local is NOT rejected here — the managed generator emits
            // it when the user explicitly turns DNS protection off in settings, which
            // is informed consent, unlike a raw profile silently choosing it.
        }
        canonicalizeKey(config, "log")?.let {
            val log = config.optJSONObject(it)
                ?: throw IllegalArgumentException("log must be an object")
            // A profile must not redirect the core's log somewhere of its choosing — that
            // path could overwrite the app's own configs or subscriptions.
            removeKey(log, "output")
        }
        canonicalizeKey(config, "route")?.let {
            val route = config.optJSONObject(it)
                ?: throw IllegalArgumentException("route must be an object")
            val directTags = directOutboundTags(config)
            // A raw/remote profile whose default route is direct would show
            // "Connected" while every byte bypasses the tunnel. The managed
            // generator never emits this (its final is the proxy/tag).
            if (isDirectTarget(stringValue(route, "final"), directTags)) {
                throw IllegalArgumentException("route.final=direct is not allowed in client profiles")
            }
            validateRouteRules(route, directTags)
            singleKey(route, "rule_set")?.let { key ->
                val sets = route.optJSONArray(key)
                    ?: throw IllegalArgumentException("route.rule_set must be an array")
                for (index in 0 until sets.length()) {
                    val set = sets.optJSONObject(index)
                        ?: throw IllegalArgumentException("route.rule_set entries must be objects")
                    if (stringValue(set, "url").isNotBlank() || stringValue(set, "path").isNotBlank()) {
                        throw IllegalArgumentException("External route.rule_set is not allowed in client profiles")
                    }
                }
            }
            // Hostname endpoints must resolve via the detected interface, not the
            // system resolver, or the endpoint hostname leaks before connect.
            replaceKey(route, "auto_detect_interface", true)
        }
        stripInsecureKeys(config)
        var hasTunInbound = false
        canonicalizeKey(config, "inbounds")?.let {
            val inbounds = config.optJSONArray(it)
                ?: throw IllegalArgumentException("inbounds must be an array")
            for (index in 0 until inbounds.length()) {
                val inbound = inbounds.optJSONObject(index)
                    ?: throw IllegalArgumentException("inbounds entries must be objects")
                when (stringValue(inbound, "type")) {
                    "tun" -> {
                        validateTun(inbound)
                        hasTunInbound = true
                    }
                    "socks" -> validateAppProxy(inbound)
                    else -> throw IllegalArgumentException(
                        "Unsupported inbound type '${stringValue(inbound, "type")}': only TUN and app-proxy are allowed",
                    )
                }
            }
        }
        if (requireTun && !hasTunInbound) {
            // A VPN-service profile without a TUN inbound would start "Connected" while
            // capturing nothing — reject it instead of pretending protection exists.
            throw IllegalArgumentException("A VPN profile requires a TUN inbound")
        }
        return config.toString(2)
    }

    private fun directOutboundTags(config: JSONObject): Set<String> {
        val tags = mutableSetOf("direct", "block")
        val outbounds = config.optJSONArray("outbounds") ?: return tags
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            val type = stringValue(outbound, "type").lowercase()
            if (type == "direct" || type == "block") {
                val tag = stringValue(outbound, "tag")
                if (tag.isNotEmpty()) tags += tag
            }
        }
        return tags
    }

    private fun isDirectTarget(tag: String, directTags: Set<String>): Boolean = tag.equals("direct", ignoreCase = true) ||
        tag.equals("block", ignoreCase = true) ||
        tag in directTags

    private fun validateRouteRules(route: JSONObject, directTags: Set<String>) {
        val key = singleKey(route, "rules") ?: return
        val rules = route.optJSONArray(key)
            ?: throw IllegalArgumentException("route.rules must be an array")
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index)
                ?: throw IllegalArgumentException("route.rules entries must be objects")
            val target = stringValue(rule, "outbound")
            if (target.isEmpty() || !isDirectTarget(target, directTags)) continue
            val logical = singleKey(rule, "rules") != null || singleKey(rule, "mode") != null
            val narrowed = !logical && !booleanValue(rule, "invert") &&
                ROUTE_RULE_NARROW_KEYS.any { matcher -> singleKey(rule, matcher) != null }
            if (!narrowed) {
                throw IllegalArgumentException(
                    "route.rules may not send broad traffic to '$target' in a client profile",
                )
            }
        }
    }

    private fun validateTun(inbound: JSONObject) {
        canonicalizeKey(inbound, "type")
        canonicalizeKey(inbound, "tag")
        canonicalizeKey(inbound, "auto_route")
        canonicalizeKey(inbound, "strict_route")
        canonicalizeKey(inbound, "address")
        if (stringValue(inbound, "tag").isBlank()) throw IllegalArgumentException("TUN inbound requires a tag")
        if (!booleanValue(inbound, "auto_route")) {
            throw IllegalArgumentException("TUN inbound must enable auto_route")
        }
        if (!booleanValue(inbound, "strict_route")) {
            throw IllegalArgumentException("TUN inbound must enable strict_route")
        }
        val addresses = inbound.optJSONArray("address")
            ?: throw IllegalArgumentException("TUN inbound address must be an array")
        var hasIpv4 = false
        var hasIpv6 = false
        for (index in 0 until addresses.length()) {
            val address = addresses.optString(index).trim().substringBefore('/')
            hasIpv4 = hasIpv4 || isValidIpv4(address)
            hasIpv6 = hasIpv6 || isValidIpv6(address)
        }
        if (!hasIpv4 || !hasIpv6) {
            throw IllegalArgumentException("TUN inbound must include both IPv4 and IPv6 addresses")
        }
        // Package capture narrowing is the app's per-app setting, applied at the
        // Android VpnService layer — a config must not quietly exempt packages
        // from capture (or force-include ones the user excluded).
        removeKey(inbound, "include_package")
        removeKey(inbound, "exclude_package")
        // route_exclude_address is legitimate for single proxy-endpoint addresses
        // (the managed generator emits exactly those) but a broad range turns the
        // TUN into a sieve: reject anything wider than a /8.
        singleKey(inbound, "route_exclude_address")?.let { key ->
            val excludes = inbound.optJSONArray(key)
                ?: throw IllegalArgumentException("route_exclude_address must be an array")
            for (index in 0 until excludes.length()) {
                validateExcludeAddress(excludes.optString(index))
            }
        }
    }

    private fun validateExcludeAddress(raw: String) {
        val entry = raw.trim()
        val slash = entry.indexOf('/')
        val address: String
        val prefix: Int
        if (slash >= 0) {
            address = entry.substring(0, slash)
            val prefixText = entry.substring(slash + 1)
            if (!NUMERIC_SEGMENT.matches(prefixText)) {
                throw IllegalArgumentException("route_exclude_address entry '$raw' has an invalid prefix")
            }
            prefix = prefixText.toInt()
        } else {
            address = entry
            prefix = if (isValidIpv4(address)) 32 else 128
        }
        val maxPrefix = when {
            isValidIpv4(address) -> 32
            isValidIpv6(address) -> 128
            else -> throw IllegalArgumentException("route_exclude_address entry '$raw' is not an IP address or CIDR")
        }
        if (prefix < 0 || prefix > maxPrefix) {
            throw IllegalArgumentException("route_exclude_address entry '$raw' has an out-of-range prefix")
        }
        if (prefix < 8) {
            throw IllegalArgumentException("route_exclude_address entry '$raw' is too broad for a client profile")
        }
    }

    private fun isValidIpv4(value: String): Boolean {
        if (!IPV4.matches(value)) return false
        return value.split('.').all { part -> part.toInt() in 0..255 }
    }

    private fun isValidIpv6(value: String): Boolean {
        if (!value.contains(':') || !IPV6_LITERAL.matches(value)) return false
        return try {
            InetAddress.getByName(value).address.size == 16
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Removes TLS verification opt-outs (`tls.insecure`, OpenConnect
     * `allow_insecure_crypto`) wherever they appear. A full-JSON profile is
     * third-party input just like a share link; honoring its request to skip
     * certificate validation would let a hostile provider MITM the tunnel.
     * Endpoints with valid certificates are unaffected.
     */
    internal fun stripInsecureKeys(node: Any?) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys().asSequence().toList()
                for (key in keys) {
                    if (key.equals("insecure", ignoreCase = true) ||
                        key.equals("allow_insecure_crypto", ignoreCase = true)
                    ) {
                        node.remove(key)
                    } else {
                        stripInsecureKeys(node.opt(key))
                    }
                }
            }

            is JSONArray -> {
                for (index in 0 until node.length()) {
                    stripInsecureKeys(node.opt(index))
                }
            }
        }
    }

    private fun validateAppProxy(inbound: JSONObject) {
        canonicalizeKey(inbound, "type")
        canonicalizeKey(inbound, "tag")
        canonicalizeKey(inbound, "listen")
        canonicalizeKey(inbound, "users")
        if (stringValue(inbound, "tag") != VlessImporter.APP_PROXY_TAG) {
            throw IllegalArgumentException("Only the app-owned app-proxy SOCKS inbound is allowed")
        }
        if (stringValue(inbound, "listen") != "127.0.0.1") {
            throw IllegalArgumentException("app-proxy must listen on 127.0.0.1")
        }
        val users = inbound.optJSONArray("users")
        if (users == null || users.length() == 0) {
            throw IllegalArgumentException("app-proxy requires authentication")
        }
        for (index in 0 until users.length()) {
            val user = users.optJSONObject(index)
                ?: throw IllegalArgumentException("app-proxy users must be objects")
            canonicalizeKey(user, "username")
            canonicalizeKey(user, "password")
            if (stringValue(user, "username").isEmpty() || stringValue(user, "password").isEmpty()) {
                throw IllegalArgumentException("app-proxy requires non-empty credentials")
            }
        }
    }

    private fun canonicalizeKey(obj: JSONObject, name: String): String? {
        val key = singleKey(obj, name) ?: return null
        if (key != name) {
            val value = obj.remove(key)
            obj.put(name, value)
        }
        return name
    }

    private fun singleKey(obj: JSONObject, name: String): String? {
        val matches = obj.keys().asSequence().filter { it.equals(name, ignoreCase = true) }.toList()
        if (matches.size > 1) throw IllegalArgumentException("Duplicate JSON key '$name'")
        return matches.singleOrNull()
    }

    private fun stringValue(obj: JSONObject, name: String): String = singleKey(obj, name)?.let(obj::optString).orEmpty()

    private fun booleanValue(obj: JSONObject, name: String): Boolean = singleKey(obj, name)?.let(obj::optBoolean) ?: false

    private fun replaceKey(obj: JSONObject, name: String, value: Any) {
        obj.keys().asSequence().filter { it.equals(name, ignoreCase = true) }.toList().forEach(obj::remove)
        obj.put(name, value)
    }

    private fun removeKey(obj: JSONObject, name: String) {
        obj.keys().asSequence().filter { it.equals(name, ignoreCase = true) }.toList().forEach(obj::remove)
    }
}
