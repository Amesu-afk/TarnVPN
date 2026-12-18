package io.nekohasekai.sfa.tarn.data

import io.nekohasekai.sfa.utils.AwgConfParser
import io.nekohasekai.sfa.utils.OlcRtcUri
import io.nekohasekai.sfa.utils.ProxyUriParser
import io.nekohasekai.sfa.utils.SingBoxConfigParser
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stable identity for a share link stored by Tarn subscriptions.
 *
 * Subscription providers regularly rewrite harmless URL details such as the display fragment,
 * query ordering, percent encoding, or an omitted default port. Comparing the raw URI made Tarn
 * delete and recreate the same server, losing its favourite state and measured history. A parsed
 * outbound contains the connection-relevant data only; its tag is deliberately removed before a
 * deterministic JSON form is built.
 */
internal object TarnLinkIdentity {

    fun connectionKey(sourceUri: String): String {
        SingBoxConfigParser.sourceIdentity(sourceUri)?.let { return canonicalJson(it) }
        // olcRTC materialises to the same local SOCKS outbound for every provider. Using that
        // outbound as identity therefore merged distinct rooms during subscription refresh.
        runCatching { OlcRtcUri.parse(sourceUri) }.getOrNull()?.let { profile ->
            return canonicalJson(
                JSONObject()
                    .put("type", "olcrtc")
                    .put("provider", profile.provider)
                    .put("transport", profile.transport)
                    .put("room", profile.room)
                    .put("key", profile.key)
                    .put("client_id", profile.clientId)
                    .put("dns", profile.dnsServer)
                    .put("keepalive", profile.keepaliveSeconds)
                    .put("options", JSONObject(profile.options)),
            )
        }
        // WireGuard/AmneziaWG sources are wg-quick text, not share links; the
        // endpoint body is the connection-relevant identity, exactly like a
        // parsed outbound below. The vpn:// importer stores the extracted
        // .conf as the source, so one source is one container.
        if (AwgConfParser.isAwgInput(sourceUri)) {
            val awg = runCatching { AwgConfParser.parse(sourceUri).first().json }.getOrNull()
            if (awg != null) {
                awg.remove("tag")
                return canonicalJson(awg)
            }
        }
        val parsed = runCatching { ProxyUriParser.parse(sourceUri, fragmentEnabled = false).json }.getOrNull()
            ?: return sourceUri.substringBefore('#').trim()
        parsed.remove("tag")
        return canonicalJson(parsed)
    }

    private fun canonicalJson(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> {
            val keys = mutableListOf<String>()
            val iterator = value.keys()
            while (iterator.hasNext()) keys += iterator.next()
            keys.sort()
            keys.joinToString(prefix = "{", postfix = "}") { key ->
                "${JSONObject.quote(key)}:${canonicalJson(value.opt(key))}"
            }
        }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { index ->
            canonicalJson(value.opt(index))
        }
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> JSONObject.quote(value.toString())
    }
}
