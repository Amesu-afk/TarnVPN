package io.nekohasekai.sfa.utils

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClientConfigSanitizerTest {
    private fun safeTun(): JSONObject = JSONObject().apply {
        put("type", "tun")
        put("tag", "tun-in")
        put("auto_route", true)
        put("strict_route", true)
        put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
    }

    @Test
    fun `open proxy and debug listeners are rejected`() {
        val openProxy = JSONObject().apply {
            put("inbounds", JSONArray().put(JSONObject().put("type", "mixed").put("listen", "0.0.0.0")))
        }
        assertThrows(IllegalArgumentException::class.java) { ClientConfigSanitizer.sanitize(openProxy.toString()) }

        val debug = JSONObject().apply {
            put("experimental", JSONObject().put("debug", JSONObject().put("listen", "0.0.0.0:6060")))
        }
        assertThrows(IllegalArgumentException::class.java) { ClientConfigSanitizer.sanitize(debug.toString()) }

        val clash = JSONObject().apply {
            put("experimental", JSONObject().put("clash_api", JSONObject().put("external_controller", "0.0.0.0:9090")))
        }
        assertThrows(IllegalArgumentException::class.java) { ClientConfigSanitizer.sanitize(clash.toString()) }

        val v2ray = JSONObject().apply {
            put("experimental", JSONObject().put("v2ray_api", JSONObject().put("listen", "0.0.0.0:10085")))
        }
        assertThrows(IllegalArgumentException::class.java) { ClientConfigSanitizer.sanitize(v2ray.toString()) }
    }

    @Test
    fun `case variants cannot bypass listener or experimental guards`() {
        val mixed = """{"Inbounds":[{"Type":"mixed","Listen":"0.0.0.0"}]}"""
        assertThrows(IllegalArgumentException::class.java) { ClientConfigSanitizer.sanitize(mixed) }

        val debug = """{"Experimental":{"Debug":{"Listen":"0.0.0.0:6060"}}}"""
        assertThrows(IllegalArgumentException::class.java) { ClientConfigSanitizer.sanitize(debug) }

        val duplicate = """{"inbounds":[],"Inbounds":[{"type":"mixed","listen":"0.0.0.0"}]}"""
        assertThrows(IllegalArgumentException::class.java) { ClientConfigSanitizer.sanitize(duplicate) }
    }

    @Test
    fun `safe case variant fields are canonicalized for later patching`() {
        val raw = """
            {
              "Inbounds": [{
                "Type": "tun",
                "Tag": "tun-in",
                "Auto_Route": true,
                "Strict_Route": true,
                "Address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"]
              }],
              "Experimental": {"Cache_File": {"Store_DNS": true}},
              "DNS": {"Optimistic": {"Timeout": "24h"}}
            }
        """.trimIndent()
        val sanitized = JSONObject(ClientConfigSanitizer.sanitize(raw))
        assertEquals("tun", sanitized.getJSONArray("inbounds").getJSONObject(0).getString("type"))
        assertFalse(sanitized.getJSONObject("experimental").getJSONObject("cache_file").getBoolean("store_dns"))
        assertEquals("1h", sanitized.getJSONObject("dns").getJSONObject("optimistic").getString("timeout"))
    }

    @Test
    fun `raw tun must capture both address families with strict routing`() {
        val noIpv6 = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun().put("address", JSONArray().put("172.19.0.1/30"))))
        }
        assertThrows(IllegalArgumentException::class.java) { ClientConfigSanitizer.sanitize(noIpv6.toString()) }

        val noAutoRoute = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun().put("auto_route", false)))
        }
        assertThrows(IllegalArgumentException::class.java) { ClientConfigSanitizer.sanitize(noAutoRoute.toString()) }
    }

    @Test
    fun `safe tun and authenticated loopback app proxy are accepted`() {
        val appProxy = JSONObject().apply {
            put("type", "socks")
            put("tag", VlessImporter.APP_PROXY_TAG)
            put("listen", "127.0.0.1")
            put("users", JSONArray().put(JSONObject().put("username", "u").put("password", "p")))
        }
        val config = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun()).put(appProxy))
            put("experimental", JSONObject().put("cache_file", JSONObject().put("store_dns", true)))
            put("dns", JSONObject().put("optimistic", JSONObject().put("timeout", "24h")))
        }
        val sanitized = JSONObject(ClientConfigSanitizer.sanitize(config.toString()))
        assertTrue(sanitized.getJSONArray("inbounds").length() == 2)
        assertFalse(sanitized.getJSONObject("experimental").getJSONObject("cache_file").getBoolean("store_dns"))
        assertEquals("1h", sanitized.getJSONObject("dns").getJSONObject("optimistic").getString("timeout"))

        val emptyCredentials = JSONObject().apply {
            put("inbounds", JSONArray().put(appProxy.put("users", JSONArray().put(JSONObject()))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(emptyCredentials.toString())
        }
    }

    @Test
    fun `raw route final direct and broad TUN exclusions are rejected`() {
        val directFinal = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun()))
            put("route", JSONObject().put("final", "direct"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(directFinal.toString())
        }

        val broadExclude = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun().put("route_exclude_address", JSONArray().put("10.0.0.0/0"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(broadExclude.toString())
        }

        val defaultRouteExclude = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun().put("route_exclude_address", JSONArray().put("::/0"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(defaultRouteExclude.toString())
        }
    }

    @Test
    fun `narrow endpoint exclusions pass and package capture narrowing is stripped`() {
        val config = JSONObject().apply {
            put(
                "inbounds",
                JSONArray().put(
                    safeTun()
                        .put("route_exclude_address", JSONArray().put("203.0.113.7/32").put("2001:db8::1/128"))
                        .put("exclude_package", JSONArray().put("com.example.bank"))
                        .put("include_package", JSONArray().put("com.example.only")),
                ),
            )
            put("route", JSONObject().put("final", "proxy").put("auto_detect_interface", false))
        }
        val sanitized = JSONObject(ClientConfigSanitizer.sanitize(config.toString()))
        val tun = sanitized.getJSONArray("inbounds").getJSONObject(0)
        assertEquals(2, tun.getJSONArray("route_exclude_address").length())
        assertFalse(tun.has("exclude_package"))
        assertFalse(tun.has("include_package"))
        assertTrue(sanitized.getJSONObject("route").getBoolean("auto_detect_interface"))
    }

    @Test
    fun `tls insecure opt-outs are stripped from raw configs`() {
        val config = JSONObject().apply {
            put(
                "outbounds",
                JSONArray().put(
                    JSONObject()
                        .put("type", "vless")
                        .put("tls", JSONObject().put("enabled", true).put("insecure", true)),
                ).put(
                    JSONObject()
                        .put("type", "openconnect")
                        .put("allow_insecure_crypto", true),
                ),
            )
        }
        val sanitized = JSONObject(ClientConfigSanitizer.sanitize(config.toString()))
        val outbounds = sanitized.getJSONArray("outbounds")
        assertFalse(outbounds.getJSONObject(0).getJSONObject("tls").has("insecure"))
        assertFalse(outbounds.getJSONObject(1).has("allow_insecure_crypto"))
        assertEquals("vless", outbounds.getJSONObject(0).getString("type"))
    }

    @Test
    fun `route final resolving to a direct outbound and broad direct rules are rejected`() {
        val directTaggedFinal = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun()))
            put("outbounds", JSONArray().put(JSONObject().put("type", "direct").put("tag", "bypass")))
            put("route", JSONObject().put("final", "bypass"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(directTaggedFinal.toString())
        }

        fun withRule(rule: JSONObject): String = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun()))
            put("route", JSONObject().put("rules", JSONArray().put(rule)))
        }.toString()

        val broadRules = listOf(
            JSONObject().put("outbound", "direct"),
            JSONObject().put("network", "tcp").put("outbound", "direct"),
            JSONObject().put("inbound", JSONArray().put("tun-in")).put("outbound", "direct"),
            JSONObject().put("domain_suffix", JSONArray().put(".ru")).put("invert", true).put("outbound", "direct"),
        )
        for (rule in broadRules) {
            assertThrows(rule.toString(), IllegalArgumentException::class.java) {
                ClientConfigSanitizer.sanitize(withRule(rule))
            }
        }

        val narrowRule = JSONObject().put("ip_is_private", true).put("outbound", "direct")
        ClientConfigSanitizer.sanitize(withRule(narrowRule))
    }

    @Test
    fun `log output is stripped and external rule sets are rejected`() {
        val config = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun()))
            put(
                "log",
                JSONObject().put("level", "info")
                    .put("output", "/data/data/app.tarnvpn/files/configs/own.json"),
            )
        }
        val sanitized = JSONObject(ClientConfigSanitizer.sanitize(config.toString()))
        assertFalse(sanitized.getJSONObject("log").has("output"))

        val remoteSet = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun()))
            put(
                "route",
                JSONObject().put(
                    "rule_set",
                    JSONArray().put(
                        JSONObject().put("type", "remote").put("tag", "x")
                            .put("url", "https://example.com/list.srs"),
                    ),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(remoteSet.toString())
        }

        val localSet = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun()))
            put(
                "route",
                JSONObject().put(
                    "rule_set",
                    JSONArray().put(JSONObject().put("type", "local").put("tag", "x").put("path", "/etc/hosts")),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(localSet.toString())
        }
    }

    @Test
    fun `malformed TUN exclusions and addresses are rejected`() {
        for (entry in listOf("10.0.0.0/0 ", "x/0", "999.1.1.1/24", "10.0.0.0/33", "0.0.0.0/0x")) {
            val config = JSONObject().apply {
                put("inbounds", JSONArray().put(safeTun().put("route_exclude_address", JSONArray().put(entry))))
            }
            assertThrows(entry, IllegalArgumentException::class.java) {
                ClientConfigSanitizer.sanitize(config.toString())
            }
        }

        val badV4 = JSONObject().apply {
            put("inbounds", JSONArray().put(safeTun().put("address", JSONArray().put("999.0.0.1/30"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(badV4.toString())
        }

        val badV6 = JSONObject().apply {
            put(
                "inbounds",
                JSONArray().put(
                    safeTun().put("address", JSONArray().put("172.19.0.1/30").put("gggg::1/126")),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(badV6.toString())
        }
    }

    @Test
    fun `VPN profiles require a TUN inbound when requested`() {
        val appProxy = JSONObject().apply {
            put("type", "socks")
            put("tag", VlessImporter.APP_PROXY_TAG)
            put("listen", "127.0.0.1")
            put("users", JSONArray().put(JSONObject().put("username", "u").put("password", "p")))
        }
        val config = JSONObject().put("inbounds", JSONArray().put(appProxy))
        ClientConfigSanitizer.sanitize(config.toString())
        assertThrows(IllegalArgumentException::class.java) {
            ClientConfigSanitizer.sanitize(config.toString(), requireTun = true)
        }

        val withTun = JSONObject().put("inbounds", JSONArray().put(safeTun()).put(appProxy))
        ClientConfigSanitizer.sanitize(withTun.toString(), requireTun = true)
    }
}
