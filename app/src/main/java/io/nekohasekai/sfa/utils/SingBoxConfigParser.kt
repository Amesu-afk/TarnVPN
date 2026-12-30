package io.nekohasekai.sfa.utils

import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns a complete sing-box JSON configuration into Tarn servers.
 *
 * Providers that do not offer a share-link list sometimes serve a full config instead: a
 * selector/urltest group over concrete outbounds, or a chain such as VLESS over a MASQUE
 * (Cloudflare WARP) detour. Each concrete leaf outbound becomes one server carrying the
 * detour chain it needs; the config's own TUN, DNS and routing blocks are replaced by the
 * managed generator because those are the app's responsibility.
 */
internal object SingBoxConfigParser {

    data class ConfigIssue(val source: String, val reason: String)

    data class ParseResult(
        val servers: List<ProxyUriParser.ParsedOutbound>,
        val issues: List<ConfigIssue>,
    )

    private const val SOURCE_KEY = "tarnImport"
    private const val SOURCE_VALUE = "sing-box"
    private const val SOURCE_OUTBOUND = "outbound"
    private const val SOURCE_DETOURS = "detours"

    private val GROUP_TYPES = setOf("selector", "urltest")
    private val SERVER_TYPES = setOf(
        "vless", "trojan", "shadowsocks", "vmess", "hysteria2", "tuic", "anytls",
        "socks", "http", "masque", "wireguard",
    )
    private val RESERVED_TAGS = setOf("direct", "proxy", "block", "dns")
    private val GENERIC_TAGS = setOf("proxy", "direct", "block", "dns", "server", "outbound", "main")

    private fun str(obj: JSONObject, key: String): String = (obj.opt(key) as? String).orEmpty().trim()

    /** True for a JSON object carrying an outbounds (or endpoints) array. */
    fun looksLikeConfig(body: String): Boolean {
        val text = body.trim().removePrefix("\uFEFF").trim()
        if (!text.startsWith("{")) return false
        return runCatching {
            val root = JSONObject(text)
            root.optJSONArray("outbounds") != null || root.optJSONArray("endpoints") != null
        }.getOrDefault(false)
    }

    fun parse(body: String): ParseResult {
        val text = body.trim().removePrefix("\uFEFF").trim()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return ParseResult(emptyList(), emptyList())
        val entries = LinkedHashMap<String, JSONObject>()
        fun register(array: JSONArray?) {
            if (array == null) return
            for (index in 0 until array.length()) {
                val outbound = array.optJSONObject(index) ?: continue
                if (str(outbound, "type").isEmpty()) continue
                val tag = str(outbound, "tag").ifBlank { defaultTag(outbound) }
                if (tag.isBlank() || entries.containsKey(tag)) continue
                entries[tag] = outbound
            }
        }
        register(root.optJSONArray("outbounds"))
        register(root.optJSONArray("endpoints"))
        if (entries.isEmpty()) return ParseResult(emptyList(), emptyList())

        val issues = mutableListOf<ConfigIssue>()
        val leafTags = LinkedHashSet<String>()
        val routeFinal = root.optJSONObject("route")?.let { str(it, "final") }.orEmpty()
        if (routeFinal.isNotEmpty()) {
            if (routeFinal == "direct" || routeFinal == "block") {
                return ParseResult(emptyList(), listOf(ConfigIssue(routeFinal, "Configuration routes traffic to $routeFinal")))
            }
            expand(routeFinal, entries, mutableSetOf(), leafTags)
            if (leafTags.isEmpty()) {
                val reason = if (!entries.containsKey(routeFinal)) {
                    "route.final references missing outbound '$routeFinal'"
                } else {
                    "route.final '$routeFinal' has no usable server outbounds"
                }
                return ParseResult(emptyList(), listOf(ConfigIssue(routeFinal, reason)))
            }
        } else {
            // No explicit final: import every concrete server that is not merely a detour
            // helper for another outbound.
            val detourTargets = entries.values.mapNotNullTo(mutableSetOf()) { outbound ->
                str(outbound, "detour").takeIf { it.isNotEmpty() }
            }
            for ((tag, outbound) in entries) {
                val type = str(outbound, "type").lowercase()
                if (type in GROUP_TYPES) {
                    expand(tag, entries, mutableSetOf(), leafTags)
                } else if (tag !in detourTargets) {
                    expand(tag, entries, mutableSetOf(), leafTags)
                }
            }
        }

        val servers = mutableListOf<ProxyUriParser.ParsedOutbound>()
        for (leafTag in leafTags) {
            val leaf = entries[leafTag] ?: continue
            if (!isServerOutbound(leaf)) continue
            val chainTags = mutableListOf<String>()
            val seen = mutableSetOf(leafTag)
            var next = str(leaf, "detour")
            var missing: String? = null
            while (next.isNotEmpty()) {
                if (!seen.add(next)) {
                    missing = next
                    break
                }
                val target = entries[next]
                if (target == null || !isServerOutbound(target)) {
                    missing = next
                    break
                }
                chainTags += next
                next = str(target, "detour")
            }
            if (missing != null) {
                issues += ConfigIssue(leafTag, "Missing or unsupported detour outbound '$missing'")
                continue
            }
            servers += buildServer(leafTag, leaf, chainTags, entries)
        }
        return ParseResult(servers, issues)
    }

    fun isSource(source: String): Boolean {
        val root = parseSourceRoot(source) ?: return false
        return root.optJSONObject(SOURCE_OUTBOUND) != null
    }

    fun parseSource(source: String): ProxyUriParser.ParsedOutbound? {
        val root = parseSourceRoot(source) ?: return null
        val outbound = root.optJSONObject(SOURCE_OUTBOUND) ?: return null
        val tag = str(outbound, "tag").ifBlank { defaultTag(outbound) }
        if (tag.isBlank()) return null
        val primary = copy(outbound).apply {
            put("tag", tag)
            normalizeXhttpSession(this)
        }
        val detours = (0 until (root.optJSONArray(SOURCE_DETOURS)?.length() ?: 0)).mapNotNull { index ->
            root.optJSONArray(SOURCE_DETOURS)?.optJSONObject(index)?.let { raw ->
                copy(raw).also(::normalizeXhttpSession)
            }
        }
        return ProxyUriParser.ParsedOutbound(tag, primary, source, detours)
    }

    /**
     * Connection-relevant identity of a stored config source: display tags and the detour
     * wiring are dropped because the ordered detour list already carries the chain.
     */
    fun sourceIdentity(source: String): JSONObject? {
        val root = parseSourceRoot(source) ?: return null
        val outbound = root.optJSONObject(SOURCE_OUTBOUND) ?: return null
        val detours = root.optJSONArray(SOURCE_DETOURS)
        return JSONObject().apply {
            put("outbound", identityObject(outbound))
            if (detours != null && detours.length() > 0) {
                put(
                    "detours",
                    JSONArray().also { array ->
                        for (index in 0 until detours.length()) {
                            detours.optJSONObject(index)?.let { array.put(identityObject(it)) }
                        }
                    },
                )
            }
        }
    }

    private fun parseSourceRoot(source: String): JSONObject? {
        val text = source.trim().removePrefix("\uFEFF").trim()
        if (!text.startsWith("{")) return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optString(SOURCE_KEY) != SOURCE_VALUE) return null
        return root
    }

    private fun copy(obj: JSONObject): JSONObject = JSONObject().also { target ->
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            target.put(key, copyValue(obj.opt(key)))
        }
    }

    private fun copyValue(value: Any?): Any? = when (value) {
        null -> null
        is JSONObject -> copy(value)
        is JSONArray -> JSONArray().also { array ->
            for (index in 0 until value.length()) {
                array.put(copyValue(value.opt(index)))
            }
        }
        else -> if (value === JSONObject.NULL) JSONObject.NULL else value
    }

    private val SESSION_TABLE_KEYS = setOf("sessiontable", "sessionidtable")
    private val SESSION_LENGTH_KEYS = setOf("sessionlength", "sessionidlength")

    /**
     * Rewrites the xhttp session-id knobs to the bundled core's spelling. Panels (3x-ui)
     * and Xray configs use `session_id_table` / `session_id_length` (Xray's
     * sessionIDTable/sessionIDLength), while the core's option layer accepts only
     * `session_table` / `session_length`; its strict decoder fails the whole import with
     * `unknown field "session_id_length"` at Libbox.checkConfig otherwise. The transport
     * also rejects a pair with one half set, while Xray silently falls back to the default
     * UUID in that case, so a lone knob is dropped. Callers pass a private copy.
     */
    private fun normalizeXhttpSession(outbound: JSONObject) {
        val transport = outbound.optJSONObject("transport") ?: return
        if (!str(transport, "type").equals("xhttp", ignoreCase = true)) return
        val keys = transport.keys().asSequence().toList()
        fun folded(key: String): String = key.lowercase().filter { it.isLetterOrDigit() }
        val tableKeys = keys.filter { folded(it) in SESSION_TABLE_KEYS }
        val lengthKeys = keys.filter { folded(it) in SESSION_LENGTH_KEYS }
        if (tableKeys.isEmpty() && lengthKeys.isEmpty()) return
        val table = tableKeys.firstNotNullOfOrNull { scalarText(transport.opt(it)) }
        val length = lengthKeys.firstNotNullOfOrNull { scalarText(transport.opt(it)) }
        (tableKeys + lengthKeys).forEach(transport::remove)
        if (table != null && length != null) {
            transport.put("session_table", table)
            transport.put("session_length", length)
        }
    }

    private fun scalarText(value: Any?): String? {
        return when (value) {
            null, JSONObject.NULL -> null
            is String -> value.trim().takeIf { it.isNotEmpty() }
            is Number -> value.toString()
            is JSONArray -> when (value.length()) {
                0 -> null
                1 -> scalarText(value.opt(0))
                else -> {
                    val from = scalarText(value.opt(0)) ?: return null
                    val to = scalarText(value.opt(1)) ?: from
                    "$from-$to"
                }
            }
            else -> null
        }
    }

    private fun identityObject(raw: JSONObject): JSONObject = copy(raw).apply {
        remove("tag")
        remove("detour")
        normalizeXhttpSession(this)
    }

    private fun expand(
        tag: String,
        entries: Map<String, JSONObject>,
        path: MutableSet<String>,
        out: MutableSet<String>,
    ) {
        if (!path.add(tag)) return
        val outbound = entries[tag]
        if (outbound != null) {
            val type = str(outbound, "type").lowercase()
            if (type in GROUP_TYPES) {
                val members = outbound.optJSONArray("outbounds")
                if (members != null) {
                    for (index in 0 until members.length()) {
                        val member = members.optString(index).trim()
                        if (member.isNotEmpty()) expand(member, entries, path, out)
                    }
                }
            } else if (isServerOutbound(outbound)) {
                out += tag
            }
        }
        path.remove(tag)
    }

    private fun isServerOutbound(outbound: JSONObject): Boolean {
        val type = str(outbound, "type").lowercase()
        if (type !in SERVER_TYPES) return false
        if (type == "wireguard") {
            val peers = outbound.optJSONArray("peers") ?: return false
            for (index in 0 until peers.length()) {
                val peer = peers.optJSONObject(index) ?: continue
                if (str(peer, "address").isNotEmpty()) return true
            }
            return false
        }
        val server = str(outbound, "server")
        val port = outbound.optInt("server_port")
        return server.isNotEmpty() && port in 1..65535
    }

    private fun defaultTag(outbound: JSONObject): String {
        if (str(outbound, "type").lowercase() == "wireguard") {
            val peer = outbound.optJSONArray("peers")?.optJSONObject(0)
            val host = peer?.let { str(it, "address") }.orEmpty()
            val port = peer?.optInt("port") ?: 0
            if (host.isNotEmpty()) return if (port > 0) "$host:$port" else host
        }
        val host = str(outbound, "server")
        val port = outbound.optInt("server_port")
        if (host.isNotEmpty() && port > 0) return "$host:$port"
        return ""
    }

    private fun primaryTag(rawTag: String, outbound: JSONObject): String {
        val trimmed = rawTag.trim()
        if (trimmed.isNotEmpty() && trimmed.lowercase() !in GENERIC_TAGS) return trimmed
        return defaultTag(outbound).ifEmpty { trimmed.ifEmpty { "server" } }
    }

    private fun uniqueTag(preferred: String, used: MutableSet<String>): String {
        val cleaned = preferred.trim().ifEmpty { "server" }
        if (cleaned.lowercase() !in RESERVED_TAGS && used.add(cleaned)) return cleaned
        var candidate = "server-$cleaned"
        if (candidate.lowercase() in RESERVED_TAGS) candidate = "server"
        if (used.add(candidate)) return candidate
        var index = 2
        while (!used.add("$candidate-$index")) index++
        return "$candidate-$index"
    }

    private fun buildServer(
        leafTag: String,
        leaf: JSONObject,
        chainTags: List<String>,
        entries: Map<String, JSONObject>,
    ): ProxyUriParser.ParsedOutbound {
        val used = mutableSetOf<String>()
        val tagMap = LinkedHashMap<String, String>()
        tagMap[leafTag] = uniqueTag(primaryTag(leafTag, leaf), used)
        chainTags.forEach { tag -> tagMap[tag] = uniqueTag(tag, used) }

        val primary = copy(leaf).apply {
            put("tag", tagMap.getValue(leafTag))
            normalizeXhttpSession(this)
        }
        val detours = chainTags.map { tag ->
            copy(entries.getValue(tag)).apply {
                put("tag", tagMap.getValue(tag))
                normalizeXhttpSession(this)
            }
        }
        // Strip certificate opt-outs at import time too. BoxService strips them again before
        // every start, but keeping `insecure` on disk made the stored profile and the
        // "TLS not verified" badge disagree with what the core actually ran.
        ClientConfigSanitizer.stripInsecureKeys(primary)
        detours.forEach(ClientConfigSanitizer::stripInsecureKeys)
        fun remapDetour(outbound: JSONObject) {
            val target = str(outbound, "detour")
            if (target.isEmpty()) return
            val renamed = tagMap[target]
            if (renamed != null) outbound.put("detour", renamed) else outbound.remove("detour")
        }
        remapDetour(primary)
        detours.forEach(::remapDetour)

        val sourceRoot = JSONObject().apply {
            put(SOURCE_KEY, SOURCE_VALUE)
            put(SOURCE_OUTBOUND, copy(primary))
            put(
                SOURCE_DETOURS,
                JSONArray().also { array -> detours.forEach { array.put(copy(it)) } },
            )
        }
        return ProxyUriParser.ParsedOutbound(
            tag = tagMap.getValue(leafTag),
            json = copy(primary),
            sourceUri = sourceRoot.toString(),
            detours = detours.map(::copy),
        )
    }
}
