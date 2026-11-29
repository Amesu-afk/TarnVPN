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
}
