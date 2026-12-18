package io.nekohasekai.sfa.utils

import io.nekohasekai.sfa.bg.EXCLUDED_OWNER_USER
import io.nekohasekai.sfa.bg.UNKNOWN_OWNER_USER
import io.nekohasekai.sfa.database.Settings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The connected profile is whatever the importer generated for the selected share link.
 * These tests pin the sniff split, the QUIC policy and the TUN stack in that generated
 * config: UDP keeps the dialed address (the "send IPv6 packet to IPv4 connection" failure),
 * QUIC stays available for the YouTube client, and the TUN runs on gVisor вЂ” the default
 * `mixed` stack hands TCP to a system-stack NAT that does not deliver under VpnService.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VlessImporterGeneratedConfigTest {

    private fun generated(uri: String): JSONObject {
        val batch = VlessImporter.toSingBoxImportBatch(uri) { "" }
        val config = batch.servers.single().config
        File(System.getProperty("java.io.tmpdir"), "generated-config.json").writeText(config)
        return JSONObject(config)
    }

    private fun sampleUri(): String = "vless://11111111-2222-3333-4444-555555555555@185.28.175.193:443" +
        "?type=xhttp&security=reality&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "&fp=chrome&sni=example.com&path=%2Fx#TestMiami-Test"

    private fun sniffRules(config: JSONObject): List<JSONObject> {
        val rules = config.getJSONObject("route").getJSONArray("rules")
        return (0 until rules.length()).mapNotNull { rules.optJSONObject(it) }
            .filter { it.optString("action") == "sniff" }
    }

    @Test
    fun `sniffing keeps the hostname for TCP and the address for UDP`() {
        val rules = sniffRules(generated(sampleUri()))
        val tcp = rules.firstOrNull { it.optString("network") == "tcp" }
        val udp = rules.firstOrNull { it.optString("network") == "udp" }
        assertTrue("TCP sniff rule is missing", tcp != null && tcp.optBoolean("override_destination"))
        assertTrue("UDP sniff rule is missing", udp != null)
        assertFalse(
            "UDP must keep the dialed address, otherwise an IPv6 reply cannot be written back",
            udp!!.optBoolean("override_destination"),
        )
    }

    @Test
    fun `an imported profile keeps QUIC available by default`() {
        val config = generated(sampleUri())
        val rejects = config.getJSONObject("route").getJSONArray("rules")
            .let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } }
            .filter { it.optString("action") == "reject" && it.optInt("port") == 443 }
        assertTrue("auto must leave QUIC alone for the YouTube client", rejects.isEmpty())
    }

    @Test
    fun `an imported profile scopes generated destination rules to the tun`() {
        val rules = routeRules(generated(sampleUri()))
        fun strings(rule: JSONObject, key: String): List<String> = rule.optJSONArray(key)
            ?.let { array -> (0 until array.length()).map(array::optString) }
            .orEmpty()
        val direct = rules.first { it.has("domain_suffix") && it.optString("outbound") == "direct" }
        assertEquals(listOf("tun-in"), strings(direct, "inbound"))
        val resolve = rules.first { it.optString("action") == "resolve" }
        assertEquals(listOf("tun-in"), strings(resolve, "inbound"))
    }

    @Test
    fun `an imported profile runs the tun on the selected stack`() {
        val previous = Settings.tarnTunStack
        try {
            Settings.tarnTunStack = Settings.TUN_STACK_GVISOR
            val gvisorTun = generated(sampleUri()).getJSONArray("inbounds").getJSONObject(0)
            assertTrue("expected a tun inbound", gvisorTun.optString("type") == "tun")
            assertTrue("gVisor is not the default stack", gvisorTun.optString("stack") == "gvisor")

            Settings.tarnTunStack = Settings.TUN_STACK_MIXED
            val mixedTun = generated(sampleUri()).getJSONArray("inbounds").getJSONObject(0)
            assertTrue("mixed selection was not written", mixedTun.optString("stack") == "mixed")
        } finally {
            Settings.tarnTunStack = previous
        }
    }

    private fun routeRules(config: JSONObject): List<JSONObject> = config.getJSONObject("route")
        .getJSONArray("rules")
        .let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } }

    private fun dnsRules(config: JSONObject): List<JSONObject> = config.getJSONObject("dns")
        .getJSONArray("rules")
        .let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } }

    private fun JSONArray.hasMarker(marker: String): Boolean = (0 until length()).any { optString(it) == marker }

    private fun List<JSONObject>.ownerMarkers(): Set<String> {
        val markers = mutableSetOf<String>()
        forEach { rule ->
            rule.optJSONArray("user")?.let { users ->
                if (users.hasMarker(UNKNOWN_OWNER_USER)) markers += UNKNOWN_OWNER_USER
                if (users.hasMarker(EXCLUDED_OWNER_USER)) markers += EXCLUDED_OWNER_USER
            }
            rule.optJSONArray("package_name")?.let { packages ->
                if (packages.hasMarker(UNKNOWN_OWNER_USER)) markers += UNKNOWN_OWNER_USER
                if (packages.hasMarker(EXCLUDED_OWNER_USER)) markers += EXCLUDED_OWNER_USER
            }
        }
        return markers
    }

    @Test
    fun `apps outside the tunnel cannot use the proxy through tun0`() {
        val config = generated(sampleUri())
        val rules = routeRules(config)
        val unknown = rules.filter {
            it.optJSONArray("user")?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                it.optJSONArray("package_name")?.hasMarker(UNKNOWN_OWNER_USER) == true
        }
        val excluded = rules.filter {
            it.optJSONArray("user")?.hasMarker(EXCLUDED_OWNER_USER) == true ||
                it.optJSONArray("package_name")?.hasMarker(EXCLUDED_OWNER_USER) == true
        }
        assertTrue("global mode must keep unknown flows on the protected final route", unknown.isEmpty())
        assertEquals("both owner matchers need an excluded-owner rule", 2, excluded.size)
        assertEquals(setOf(EXCLUDED_OWNER_USER), rules.ownerMarkers())
        val dnsGuards = dnsRules(config).filter {
            it.optJSONArray("user")?.hasMarker(EXCLUDED_OWNER_USER) == true ||
                it.optJSONArray("package_name")?.hasMarker(EXCLUDED_OWNER_USER) == true
        }
        assertEquals(2, dnsGuards.size)
        assertTrue(dnsGuards.all { it.optString("action") == "reject" })
        assertTrue(
            "global DNS must not reject unknown owners",
            dnsRules(config).none {
                it.optJSONArray("user")?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                    it.optJSONArray("package_name")?.hasMarker(UNKNOWN_OWNER_USER) == true
            },
        )
        val hijackIndex = rules.indexOfFirst { it.optString("action") == "hijack-dns" }
        for (rule in excluded) {
            assertTrue(
                "excluded-owner guard must only apply to the TUN",
                rule.optJSONArray("inbound")?.optString(0) == "tun-in",
            )
            assertTrue(
                "excluded packages must be rejected, not proxied or sent direct",
                rule.optString("action") == "reject" && rule.optBoolean("no_drop"),
            )
            assertTrue(
                "excluded-owner guard must follow DNS hijack so plain DNS keeps resolving",
                hijackIndex >= 0 && hijackIndex < rules.indexOf(rule),
            )
        }
        assertTrue(
            "the guard must not freeze a package-list snapshot in the profile",
            rules.none { rule ->
                val packages = rule.optJSONArray("package_name") ?: return@none false
                packages.length() > 0 &&
                    !packages.hasMarker(UNKNOWN_OWNER_USER) &&
                    !packages.hasMarker(EXCLUDED_OWNER_USER)
            },
        )
    }

    @Test
    fun `split mode rejects unattributed tun flows`() {
        val previous = Settings.perAppProxyEnabled
        try {
            Settings.perAppProxyEnabled = true
            val config = generated(sampleUri())
            val unknown = routeRules(config).filter {
                it.optJSONArray("user")?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                    it.optJSONArray("package_name")?.hasMarker(UNKNOWN_OWNER_USER) == true
            }
            assertEquals(2, unknown.size)
            assertTrue(
                "split mode must not let an explicit VPN bind return any IP",
                unknown.all { it.optString("action") == "reject" && it.optBoolean("no_drop") },
            )
            val unknownDns = dnsRules(config).filter {
                it.optJSONArray("user")?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                    it.optJSONArray("package_name")?.hasMarker(UNKNOWN_OWNER_USER) == true
            }
            assertEquals(2, unknownDns.size)
            assertTrue(unknownDns.all { it.optString("action") == "reject" })
            assertFalse(config.getJSONObject("experimental").getJSONObject("cache_file").getBoolean("store_dns"))
            assertEquals("1h", config.getJSONObject("dns").getJSONObject("optimistic").getString("timeout"))
        } finally {
            Settings.perAppProxyEnabled = previous
        }
    }

    @Test
    fun `repatch replaces the alpha package snapshot with runtime marker rules`() {
        val config = generated(sampleUri())
        val route = config.getJSONObject("route")
        val oldRules = route.getJSONArray("rules")
        val retained = JSONArray()
        for (index in 0 until oldRules.length()) {
            val rule = oldRules.optJSONObject(index) ?: continue
            val users = rule.optJSONArray("user")
            val packages = rule.optJSONArray("package_name")
            val markerRule = users?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                users?.hasMarker(EXCLUDED_OWNER_USER) == true ||
                packages?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                packages?.hasMarker(EXCLUDED_OWNER_USER) == true
            if (!markerRule) retained.put(rule)
        }
        retained.put(
            JSONObject()
                .put("inbound", JSONArray().put("tun-in"))
                .put("package_name", JSONArray().put("com.chrome").put("app.tarnvpn"))
                .put("action", "reject")
                .put("no_drop", true),
        )
        retained.put(
            JSONObject()
                .put("domain_suffix", JSONArray().put("tracker.example"))
                .put("action", "reject"),
        )
        route.put("rules", retained)

        val patched = VlessImporter.applyCurrentSettings(config.toString())
        assertTrue("managed profile was not patched", patched != null)
        val rules = routeRules(JSONObject(patched!!))
        assertEquals(setOf(EXCLUDED_OWNER_USER), rules.ownerMarkers())
        assertTrue(
            "stale alpha.1 package snapshot survived repatch",
            rules.none { it.optJSONArray("package_name")?.hasMarker("com.chrome") == true },
        )
        assertTrue(
            "user reject rules must survive repatch",
            rules.any {
                it.optString("action") == "reject" &&
                    it.optJSONArray("domain_suffix")?.hasMarker("tracker.example") == true
            },
        )
    }

    @Test
    fun `managed guard precedes an earlier proxy rule`() {
        val config = generated(sampleUri())
        val route = config.getJSONObject("route")
        val proxyTag = route.optString("final")
        val oldRules = route.getJSONArray("rules")
        val reordered = JSONArray().put(JSONObject().put("outbound", proxyTag))
        for (index in 0 until oldRules.length()) {
            reordered.put(oldRules.optJSONObject(index))
        }
        route.put("rules", reordered)

        val patched = VlessImporter.applyCurrentSettings(config.toString())
        assertTrue("managed profile was not patched", patched != null)
        val rules = routeRules(JSONObject(patched!!))
        val guardIndex = rules.indexOfFirst {
            it.optJSONArray("user")?.hasMarker(EXCLUDED_OWNER_USER) == true ||
                it.optJSONArray("package_name")?.hasMarker(EXCLUDED_OWNER_USER) == true
        }
        val proxyIndex = rules.indexOfFirst { it.optString("outbound") == proxyTag }
        assertTrue(
            "an earlier proxy rule must not bypass the split-tunnel guard",
            guardIndex >= 0 && proxyIndex >= 0 && guardIndex < proxyIndex,
        )
    }

    @Test
    fun `user catch-all direct route survives an empty generated direct list`() {
        val previousRuDirect = Settings.tarnRuDirect
        val previousDomains = Settings.tarnDirectDomains
        try {
            Settings.tarnRuDirect = false
            Settings.tarnDirectDomains = emptySet()
            val config = generated(sampleUri())
            val route = config.getJSONObject("route")
            route.getJSONArray("rules").put(JSONObject().put("outbound", "direct"))
            val patched = VlessImporter.applyCurrentSettings(config.toString())
            assertTrue("managed profile was not patched", patched != null)
            assertTrue(
                "user catch-all direct rule must not be mistaken for a generated suffix rule",
                routeRules(JSONObject(patched!!)).any { it.length() == 1 && it.optString("outbound") == "direct" },
            )
        } finally {
            Settings.tarnRuDirect = previousRuDirect
            Settings.tarnDirectDomains = previousDomains
        }
    }

    @Test
    fun `raw tun profiles receive an idempotent in-memory guard`() {
        val raw = JSONObject().apply {
            put(
                "inbounds",
                JSONArray().put(
                    JSONObject().put("type", "tun").put("auto_route", true),
                ),
            )
            put(
                "route",
                JSONObject().put(
                    "rules",
                    JSONArray().put(JSONObject().put("protocol", "dns").put("action", "hijack-dns")),
                ),
            )
        }
        val guarded = VlessImporter.applySplitTunnelGuard(raw.toString())
        assertTrue("raw TUN profile was not guarded", guarded != null)
        val config = JSONObject(guarded!!)
        assertEquals("tarn-tun-1", config.getJSONArray("inbounds").getJSONObject(0).optString("tag"))
        val rules = routeRules(config)
        assertEquals(setOf(UNKNOWN_OWNER_USER, EXCLUDED_OWNER_USER), rules.ownerMarkers())
        assertTrue(
            "raw guard must precede arbitrary routing rules",
            rules.first().optJSONArray("user")?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                rules.first().optJSONArray("package_name")?.hasMarker(UNKNOWN_OWNER_USER) == true,
        )
        val guardRules = rules.filter {
            it.optJSONArray("user")?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                it.optJSONArray("user")?.hasMarker(EXCLUDED_OWNER_USER) == true ||
                it.optJSONArray("package_name")?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                it.optJSONArray("package_name")?.hasMarker(EXCLUDED_OWNER_USER) == true
        }
        assertTrue(
            "raw guard must address the tagged TUN",
            guardRules.all { it.optJSONArray("inbound")?.hasMarker("tarn-tun-1") == true },
        )
        val rawUnknown = guardRules.filter {
            it.optJSONArray("user")?.hasMarker(UNKNOWN_OWNER_USER) == true ||
                it.optJSONArray("package_name")?.hasMarker(UNKNOWN_OWNER_USER) == true
        }
        assertEquals(2, rawUnknown.size)
        assertTrue(
            "raw unknown owners must be rejected because outbound tags are arbitrary",
            rawUnknown.all { it.optString("action") == "reject" && it.optBoolean("no_drop") },
        )
        assertNull("second guard pass must not rewrite the config", VlessImporter.applySplitTunnelGuard(guarded))
    }

    @Test
    fun `proxy-only profiles receive the authenticated app proxy inbound`() {
        val previousPort = Settings.tarnAppProxyPort
        val previousUser = Settings.tarnAppProxyUser
        val previousPassword = Settings.tarnAppProxyPassword
        try {
            Settings.tarnAppProxyPort = 45678
            Settings.tarnAppProxyUser = "user"
            Settings.tarnAppProxyPassword = "password"
            val raw = JSONObject().put(
                "outbounds",
                JSONArray().put(JSONObject().put("type", "direct").put("tag", "direct")),
            )
            val guarded = VlessImporter.applySplitTunnelGuard(raw.toString())
            assertTrue("proxy-only profile was not patched", guarded != null)
            val inbound = JSONObject(guarded!!).getJSONArray("inbounds").getJSONObject(0)
            assertEquals("socks", inbound.optString("type"))
            assertEquals(VlessImporter.APP_PROXY_TAG, inbound.optString("tag"))
            assertEquals("127.0.0.1", inbound.optString("listen"))
            assertTrue(inbound.getJSONArray("users").length() > 0)
        } finally {
            Settings.tarnAppProxyPort = previousPort
            Settings.tarnAppProxyUser = previousUser
            Settings.tarnAppProxyPassword = previousPassword
        }
    }

    @Test
    fun `block policy rejects UDP 443 before sniffing`() {
        val previous = Settings.tarnQuicPolicy
        try {
            Settings.tarnQuicPolicy = Settings.QUIC_POLICY_BLOCK
            val rules = generated(sampleUri()).getJSONObject("route").getJSONArray("rules")
                .let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } }
            val udpRejectIndex = rules.indexOfFirst {
                it.optString("action") == "reject" && it.optInt("port") == 443 && it.optString("network") == "udp"
            }
            val udpSniffIndex = rules.indexOfFirst {
                it.optString("action") == "sniff" && it.optString("network") == "udp"
            }
            assertTrue("UDP/443 reject is missing", udpRejectIndex >= 0)
            assertTrue(
                "UDP/443 reject must precede UDP sniff or PreMatch never reaches it",
                udpSniffIndex < 0 || udpRejectIndex < udpSniffIndex,
            )
            assertTrue(
                "reject must keep no_drop under Shorts scroll",
                rules[udpRejectIndex].optBoolean("no_drop"),
            )
        } finally {
            Settings.tarnQuicPolicy = previous
        }
    }
}
