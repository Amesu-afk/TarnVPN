package io.nekohasekai.sfa.utils

import io.nekohasekai.sfa.tarn.data.TarnLinkIdentity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Providers that serve a complete sing-box config instead of share links must import as
 * normal server rows. Chains such as VLESS over a MASQUE (Cloudflare WARP) detour keep the
 * transit outbound and exclude both endpoints from the TUN route.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VlessImporterSingBoxConfigTest {

    private fun sampleConfig(): String = """
        {
          "log": {"level": "warn"},
          "dns": {
            "servers": [
              {"tag": "doh", "type": "https", "server": "1.1.1.1", "detour": "proxy"},
              {"tag": "local", "type": "local"}
            ],
            "final": "doh",
            "strategy": "ipv4_only"
          },
          "inbounds": [
            {
              "type": "tun",
              "tag": "tun-in",
              "stack": "gvisor",
              "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"],
              "mtu": 9000,
              "auto_route": true,
              "strict_route": true,
              "route_exclude_address": ["203.0.113.10/32", "198.51.100.20/32"]
            }
          ],
          "outbounds": [
            {
              "type": "vless",
              "tag": "proxy",
              "server": "203.0.113.10",
              "server_port": 443,
              "uuid": "11111111-2222-3333-4444-555555555555",
              "flow": "xtls-rprx-vision",
              "tls": {
                "enabled": true,
                "server_name": "www.example.com",
                "utls": {"enabled": true, "fingerprint": "firefox"},
                "reality": {
                  "enabled": true,
                  "public_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                  "short_id": "9032"
                }
              },
              "detour": "warp"
            },
            {
              "type": "masque",
              "tag": "warp",
              "server": "198.51.100.20",
              "server_port": 443,
              "profile": "cloudflare",
              "vhttp": "h2",
              "private_key": "dummy-private-key",
              "public_key": "dummy-public-key",
              "ip": "172.16.0.2/32",
              "ipv6": "2606:4700:110:8b45:fae3:56ee:5651:f4af/128",
              "tls": {"enabled": true, "server_name": "www.cloudflare.com"}
            },
            {"type": "direct", "tag": "direct"}
          ],
          "route": {
            "rules": [
              {"action": "sniff", "network": "tcp", "override_destination": true},
              {"action": "sniff", "network": "udp"},
              {"protocol": "dns", "action": "hijack-dns"},
              {"ip_is_private": true, "outbound": "direct"}
            ],
            "final": "proxy",
            "auto_detect_interface": true,
            "default_domain_resolver": "local"
          },
          "experimental": {"cache_file": {"enabled": true, "store_dns": false}}
        }
    """.trimIndent()

    private fun outboundsOf(config: JSONObject): List<JSONObject> {
        val array = config.getJSONArray("outbounds")
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun importSingle(body: String): VlessImporter.ImportedServer {
        val batch = VlessImporter.toSingBoxImportBatch(body) { error("unexpected fetch") }
        assertTrue(batch.issues.toString(), batch.issues.isEmpty())
        return batch.servers.single()
    }

    @Test
    fun `imports a complete sing-box config with its detour chain`() {
        val server = importSingle(sampleConfig())

        assertEquals("203.0.113.10:443", server.name)
        val config = JSONObject(server.config)
        val outbounds = outboundsOf(config)
        val vless = outbounds.single { it.getString("type") == "vless" }
        val masque = outbounds.single { it.getString("type") == "masque" }
        assertEquals(server.name, vless.getString("tag"))
        assertEquals(masque.getString("tag"), vless.getString("detour"))
        assertEquals("h2", masque.getString("vhttp"))
        assertEquals(vless.getString("tag"), config.getJSONObject("route").getString("final"))

        val tun = config.getJSONArray("inbounds").getJSONObject(0)
        val excludes = tun.getJSONArray("route_exclude_address").let { array ->
            (0 until array.length()).map(array::getString)
        }
        assertTrue(excludes.contains("203.0.113.10/32"))
        assertTrue(excludes.contains("198.51.100.20/32"))
        assertTrue(VlessImporter.isManagedConfig(server.config))
    }

    @Test
    fun `config source rebuilds the chain and ignores display tags in identity`() {
        val server = importSingle(sampleConfig())

        val rebuilt = VlessImporter.rebuildConfig(server.sourceUri)
        assertTrue(rebuilt != null)
        val rebuiltOutbounds = outboundsOf(JSONObject(rebuilt!!))
        assertTrue(rebuiltOutbounds.any { it.getString("type") == "masque" && it.optString("vhttp") == "h2" })

        val renamed = sampleConfig()
            .replace("\"tag\": \"proxy\"", "\"tag\": \"Germany\"")
            .replace("\"final\": \"proxy\"", "\"final\": \"Germany\"")
        val renamedServer = importSingle(renamed)
        assertEquals("Germany", renamedServer.name)
        assertEquals(
            TarnLinkIdentity.connectionKey(server.sourceUri),
            TarnLinkIdentity.connectionKey(renamedServer.sourceUri),
        )

        val differentWarp = sampleConfig().replace("198.51.100.20", "198.51.100.21")
        val differentServer = importSingle(differentWarp)
        assertNotEquals(
            TarnLinkIdentity.connectionKey(server.sourceUri),
            TarnLinkIdentity.connectionKey(differentServer.sourceUri),
        )
    }

    @Test
    fun `managed repatch keeps the detour outbound intact`() {
        val server = importSingle(sampleConfig())

        val patched = VlessImporter.applyCurrentSettings(server.config)

        assertTrue(patched != null)
        val outbounds = outboundsOf(JSONObject(patched!!))
        val vless = outbounds.single { it.getString("type") == "vless" }
        val masque = outbounds.single { it.getString("type") == "masque" }
        assertEquals(masque.getString("tag"), vless.getString("detour"))
        assertEquals("h2", masque.getString("vhttp"))
    }

    @Test
    fun `imports selector members as separate servers`() {
        val body = """
            {"route":{"final":"proxy"},"outbounds":[
              {"type":"selector","tag":"proxy","outbounds":["de","nl"],"default":"de"},
              {"type":"vless","tag":"de","server":"de.example.com","server_port":443,"uuid":"11111111-2222-3333-4444-555555555555"},
              {"type":"vless","tag":"nl","server":"nl.example.com","server_port":443,"uuid":"11111111-2222-3333-4444-555555555555"},
              {"type":"direct","tag":"direct"}
            ]}
        """.trimIndent()

        val batch = VlessImporter.toSingBoxImportBatch(body) { error("unexpected fetch") }

        assertEquals(listOf("de", "nl"), batch.servers.map { it.name })
        batch.servers.forEach { server ->
            val config = JSONObject(server.config)
            assertEquals(server.name, config.getJSONObject("route").getString("final"))
        }
    }

    @Test
    fun `reserved detour tags are renamed and stay referenced`() {
        val body = """
            {"route":{"final":"germany"},"outbounds":[
              {"type":"vless","tag":"germany","server":"203.0.113.10","server_port":443,"uuid":"11111111-2222-3333-4444-555555555555","detour":"proxy"},
              {"type":"masque","tag":"proxy","server":"198.51.100.20","server_port":443,"vhttp":"h2","tls":{"enabled":true,"server_name":"www.cloudflare.com"}},
              {"type":"direct","tag":"direct"}
            ]}
        """.trimIndent()

        val server = importSingle(body)
        val outbounds = outboundsOf(JSONObject(server.config))
        val vless = outbounds.single { it.getString("type") == "vless" }
        val detourTag = vless.getString("detour")
        val masque = outbounds.single { it.getString("type") == "masque" }
        assertEquals(detourTag, masque.getString("tag"))
        assertNotEquals("proxy", detourTag)
    }

    @Test
    fun `xhttp session id knobs from a provider config use the core's spelling`() {
        val body = """
            {"route":{"final":"proxy"},"outbounds":[
              {"type":"vless","tag":"proxy","server":"203.0.113.10","server_port":443,
               "uuid":"11111111-2222-3333-4444-555555555555",
               "tls":{"enabled":true,"server_name":"example.com"},
               "transport":{"type":"xhttp","path":"/x","mode":"packet-up",
                 "session_id_table":"Base62","session_id_length":"16-32"}},
              {"type":"direct","tag":"direct"}
            ]}
        """.trimIndent()

        val server = importSingle(body)
        fun transportOf(config: String): JSONObject = outboundsOf(JSONObject(config))
            .single { it.getString("type") == "vless" }
            .getJSONObject("transport")

        val transport = transportOf(server.config)
        assertEquals("Base62", transport.optString("session_table"))
        assertEquals("16-32", transport.optString("session_length"))
        assertFalse(transport.has("session_id_table"))
        assertFalse(transport.has("session_id_length"))

        val rebuilt = VlessImporter.rebuildConfig(server.sourceUri)
        assertTrue(rebuilt != null)
        val rebuiltTransport = transportOf(rebuilt!!)
        assertEquals("Base62", rebuiltTransport.optString("session_table"))
        assertEquals("16-32", rebuiltTransport.optString("session_length"))
        assertFalse(rebuiltTransport.has("session_id_table"))
        assertFalse(rebuiltTransport.has("session_id_length"))
    }

    @Test
    fun `a lone session id length in a provider config falls back to the uuid`() {
        val body = """
            {"route":{"final":"proxy"},"outbounds":[
              {"type":"vless","tag":"proxy","server":"203.0.113.10","server_port":443,
               "uuid":"11111111-2222-3333-4444-555555555555",
               "tls":{"enabled":true,"server_name":"example.com"},
               "transport":{"type":"xhttp","path":"/x","session_id_length":"16-32"}},
              {"type":"direct","tag":"direct"}
            ]}
        """.trimIndent()

        val transport = outboundsOf(JSONObject(importSingle(body).config))
            .single { it.getString("type") == "vless" }
            .getJSONObject("transport")
        assertFalse(transport.has("session_table"))
        assertFalse(transport.has("session_length"))
        assertFalse(transport.has("session_id_length"))
    }

    @Test
    fun `a config without a usable server still reports the unsupported format`() {
        val error = assertThrows(UnsupportedSubscriptionFormatException::class.java) {
            VlessImporter.inspectSubscriptionBody("""{"outbounds":[{"type":"direct","tag":"direct"}]}""")
        }
        assertTrue(error.message!!.contains("sing-box JSON"))
    }
}
