package io.nekohasekai.sfa.utils

import io.nekohasekai.sfa.database.Settings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A subscription serving the same server twice — once on its IPv4 literal, once on IPv6 —
 * must import as ONE dual-stack profile: the outbound dials a local hosts name that
 * resolves to both addresses, IPv6 first, so the dialer picks whichever family the
 * current network can reach. The pair survives repatch because it is encoded in the
 * profile's source URI (`tarn_alt_ip`), which is what [VlessImporter.rebuildConfig]
 * regenerates from.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VlessImporterDualStackTest {

    private val v4 = "185.28.175.193"
    private val v6 = "2604:a00:3:2c:216:3eff:fe3a:bf1b"

    private fun uri(
        address: String,
        remark: String,
        sni: String = "example.com",
        sid: String = "ab12",
    ): String = "vless://11111111-2222-3333-4444-555555555555@$address:8443" +
        "?type=xhttp&security=reality&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "&fp=firefox&sni=$sni&sid=$sid&path=%2Fx#$remark"

    private fun v4Uri(): String = uri(v4, "TestDual")

    // The panel randomizes SNI and short-id per generated link, so the pair must still
    // merge even when the two links disagree on both.
    private fun v6Uri(): String = uri("[$v6]", "TestDual-v6", sni = "other.example.com", sid = "cd34")

    private fun proxyOutbound(config: JSONObject): JSONObject {
        val outbounds = config.getJSONArray("outbounds")
        return (0 until outbounds.length())
            .mapNotNull { outbounds.optJSONObject(it) }
            .first { it.optString("type") == "vless" }
    }

    private fun hostsPredefined(config: JSONObject): JSONObject? {
        val servers = config.getJSONObject("dns").getJSONArray("servers")
        return (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("tag") == "hosts" }
            ?.optJSONObject("predefined")
    }

    private fun tunExcludes(config: JSONObject): List<String> {
        val inbound = config.getJSONArray("inbounds").getJSONObject(0)
        val excludes = inbound.optJSONArray("route_exclude_address") ?: return emptyList()
        return (0 until excludes.length()).map(excludes::optString)
    }

    @Test
    fun `v4 and v6 links for one server merge into a dual-stack profile`() {
        val batch = VlessImporter.toSingBoxImportBatch(v4Uri() + "\n" + v6Uri()) { "" }
        assertEquals(1, batch.servers.size)
        val imported = batch.servers.single()
        assertEquals("TestDual", imported.name)
        // The marker must sit in the query, before the #fragment: after the fragment it
        // becomes part of the display tag and is lost on the next rebuild.
        assertTrue(imported.sourceUri.substringBefore('#').contains("tarn_alt_ip=$v4"))
        assertEquals("TestDual-v6", imported.sourceUri.substringAfter('#'))

        val config = JSONObject(imported.config)
        val outbound = proxyOutbound(config)
        assertEquals("tarn-dual-0.local", outbound.getString("server"))
        assertFalse("marker must not reach the core", outbound.has("_tarnDualAlt"))
        val resolver = outbound.getJSONObject("domain_resolver")
        assertEquals("hosts", resolver.getString("server"))
        assertEquals("prefer_ipv6", resolver.getString("strategy"))

        val predefined = hostsPredefined(config)
        val addresses = predefined!!.getJSONArray("tarn-dual-0.local")
        assertEquals(2, addresses.length())
        assertEquals(v6, addresses.getString(0))
        assertEquals(v4, addresses.getString(1))

        val excludes = tunExcludes(config)
        assertTrue(excludes.contains("$v4/32"))
        assertTrue(excludes.contains("$v6/128"))
    }

    @Test
    fun `rebuilding the merged profile from its stored source keeps dual-stack`() {
        val batch = VlessImporter.toSingBoxImportBatch(v4Uri() + "\n" + v6Uri()) { "" }
        val rebuilt = JSONObject(VlessImporter.rebuildConfig(batch.servers.single().sourceUri)!!)
        assertEquals("tarn-dual-0.local", proxyOutbound(rebuilt).getString("server"))
        assertTrue(hostsPredefined(rebuilt)!!.has("tarn-dual-0.local"))
    }

    @Test
    fun `an ipv6 literal keeps its bare address without brackets`() {
        val batch = VlessImporter.toSingBoxImportBatch(v6Uri()) { "" }
        val config = JSONObject(batch.servers.single().config)
        assertEquals(v6, proxyOutbound(config).getString("server"))
    }

    @Test
    fun `a user link carrying tarn_alt_ip is not trusted and loses the marker`() {
        val uri = v6Uri().replace("#", "&tarn_alt_ip=$v4#")
        val batch = VlessImporter.toSingBoxImportBatch(uri) { "" }
        val imported = batch.servers.single()
        val config = JSONObject(imported.config)
        assertEquals(v6, proxyOutbound(config).getString("server"))
        assertEquals(null, hostsPredefined(config))
        assertFalse("marker must not survive in stored user source", imported.sourceUri.contains("tarn_alt_ip", ignoreCase = true))
    }

    @Test
    fun `an unpaired ipv4 link stays a literal outbound`() {
        val batch = VlessImporter.toSingBoxImportBatch(v4Uri()) { "" }
        val config = JSONObject(batch.servers.single().config)
        assertEquals(v4, proxyOutbound(config).getString("server"))
        assertEquals(null, hostsPredefined(config))
    }

    @Test
    fun `disabling the setting keeps the pair as two profiles`() {
        val previous = Settings.tarnDualStackEnabled
        try {
            Settings.tarnDualStackEnabled = false
            val batch = VlessImporter.toSingBoxImportBatch(v4Uri() + "\n" + v6Uri()) { "" }
            assertEquals(2, batch.servers.size)
        } finally {
            Settings.tarnDualStackEnabled = previous
        }
    }
}
