package io.nekohasekai.sfa.bg

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConfigRedactionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `protocol secrets and header values are redacted at every level`() {
        val redacted = ConfigRedaction.redactConfig(
            """
            {
              "outbounds": [{
                "type": "vless",
                "server": "example.com",
                "uuid": "live-uuid",
                "encryption": "mlkem768x25519plus",
                "auth_key": "auth-secret",
                "private_key_passphrase": "passphrase-secret",
                "tls": {
                  "private_key": "private-key",
                  "headers": {
                    "Authorization": "Bearer secret",
                    "X-Custom-Credential": "custom-secret",
                    "Host": "example.com"
                  }
                },
                "transport": {"headers": {"X-API-Key": "api-secret"}}
              }],
              "route": {"rules": [{"action": "reject", "password": "rule-secret"}]}
            }
            """.trimIndent(),
        )
        val root = JSONObject(redacted)
        val outbound = root.getJSONArray("outbounds").getJSONObject(0)
        val tls = outbound.getJSONObject("tls")

        assertEquals("example.com", outbound.getString("server"))
        assertEquals("reject", root.getJSONObject("route").getJSONArray("rules").getJSONObject(0).getString("action"))
        listOf("live-uuid", "auth-secret", "passphrase-secret", "private-key", "Bearer secret", "custom-secret", "api-secret", "rule-secret")
            .forEach { secret -> assertFalse("Leaked secret: $secret", redacted.contains(secret)) }
        listOf("uuid", "encryption", "auth_key", "private_key_passphrase")
            .forEach { key -> assertEquals("redacted", outbound.optString(key)) }
        assertEquals("redacted", tls.getString("private_key"))
        assertEquals(
            "redacted",
            root.getJSONObject("route").getJSONArray("rules").getJSONObject(0).getString("password"),
        )
        assertEquals("redacted", tls.getJSONObject("headers").getString("Authorization"))
        assertEquals("redacted", tls.getJSONObject("headers").getString("X-Custom-Credential"))
        assertEquals("redacted", outbound.getJSONObject("transport").getJSONObject("headers").getString("X-API-Key"))
    }

    @Test
    fun `transport paths plugin options and URL credentials are redacted`() {
        val redacted = ConfigRedaction.redactConfig(
            """
            {
              "outbounds": [{
                "type": "vless",
                "transport": {"type": "ws", "path": "/ws/live-token"},
                "plugin_opts": "shadow-tls;password=live-password"
              }],
              "dns": {"servers": [{"address": "https://user:pass@example.com/dns-query?token=live-token"}]}
            }
            """.trimIndent(),
        )
        val root = JSONObject(redacted)
        val outbound = root.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("redacted", outbound.getJSONObject("transport").getString("path"))
        assertEquals("redacted", outbound.getString("plugin_opts"))
        assertEquals("https://example.com", root.getJSONObject("dns").getJSONArray("servers").getJSONObject(0).getString("address"))
        assertFalse(redacted.contains("live-token"))
        assertFalse(redacted.contains("live-password"))
    }

    @Test
    fun `malformed and non HTTP URLs fail closed`() {
        val redacted = ConfigRedaction.redactConfig(
            """
            {
              "download_url": "https://user:pass@example.com/bad path?token=live-token",
              "server_url": "socks5://user:pass@example.com:1080/private",
              "control_url": "https:user:pass@example.com/private"
            }
            """.trimIndent(),
        )
        val root = JSONObject(redacted)
        assertEquals("redacted", root.getString("download_url"))
        assertEquals("redacted", root.getString("server_url"))
        assertEquals("redacted", root.getString("control_url"))
        assertFalse(redacted.contains("live-token"))
        assertFalse(redacted.contains("user:pass"))
    }

    @Test
    fun `JVM crash snapshot is redacted before the report file is written`() {
        val reportDir = temporaryFolder.newFolder("report")
        val raw = """{"outbounds":[{"uuid":"live-secret","server":"example.com"}]}"""

        ConfigRedaction.writeRedactedConfig(reportDir, raw)

        val written = File(reportDir, "configuration.json").readText()
        assertFalse(written.contains("live-secret"))
        assertTrue(written.contains("example.com"))
        assertTrue(File(reportDir, ConfigRedaction.MARKER_FILE_NAME).isFile)
    }

    @Test
    fun `reports marked by an older redaction version are sanitized again`() {
        val reportDir = temporaryFolder.newFolder("old-report")
        File(reportDir, "configuration.json").writeText(
            """{"outbounds":[{"transport":{"path":"/ws/live-token"}}]}""",
        )
        File(reportDir, ".config-redacted").createNewFile()

        ConfigRedaction.redactReport(reportDir)

        val written = File(reportDir, "configuration.json").readText()
        assertFalse(written.contains("live-token"))
        assertTrue(File(reportDir, ConfigRedaction.MARKER_FILE_NAME).isFile)
    }

    @Test
    fun `log text credentials are redacted`() {
        val redacted = ConfigRedaction.redactLogText(
            """
            INFO outbound password=hunter2 token: live-token
            Authorization: Bearer secret-token-value
            GET https://user:pass@example.com/path?token=live-token&ok=1
            uuid=12345678-1234-1234-1234-123456789abc connected
            """.trimIndent(),
        )
        assertFalse(redacted.contains("hunter2"))
        assertFalse(redacted.contains("live-token"))
        assertFalse(redacted.contains("secret-token-value"))
        assertFalse(redacted.contains("user:pass"))
        assertFalse(redacted.contains("12345678-1234-1234-1234-123456789abc"))
        assertTrue(redacted.contains("ok=1"))
        assertTrue(redacted.contains("connected"))
    }

    @Test
    fun `share links and bare header arrays are redacted`() {
        val log = ConfigRedaction.redactLogText(
            "dial vless://uuid-secret@example.com:443?security=tls#node and trojan://pass-secret@host:443 failed",
        )
        assertFalse(log.contains("uuid-secret"))
        assertFalse(log.contains("pass-secret"))
        assertTrue(log.contains("vless://redacted"))
        assertTrue(log.contains("trojan://redacted"))

        val redacted = ConfigRedaction.redactConfig(
            """{"tls":{"headers":["Bearer header-secret","plain-secret"]},"outbounds":[{"transport":{"headers":["X-secret"]}}]}""",
        )
        assertFalse(redacted.contains("header-secret"))
        assertFalse(redacted.contains("plain-secret"))
        assertFalse(redacted.contains("X-secret"))
    }

    @Test
    fun `go log in a report is scrubbed even when the config was already redacted`() {
        val reportDir = temporaryFolder.newFolder("report")
        ConfigRedaction.writeRedactedConfig(reportDir, """{"outbounds":[{"uuid":"live-secret"}]}""")
        File(reportDir, "go.log").writeText("dial password=hunter2 via example.com")

        ConfigRedaction.redactReport(reportDir)

        val log = File(reportDir, "go.log").readText()
        assertFalse(log.contains("hunter2"))
        assertTrue(log.contains("example.com"))
        assertFalse(File(reportDir, "configuration.json").readText().contains("live-secret"))
    }

    @Test
    fun `invalid JSON never falls back to writing a raw configuration`() {
        val reportDir = temporaryFolder.newFolder("report")
        val raw = """{"uuid":"live-secret""""

        assertThrows(Exception::class.java) {
            ConfigRedaction.writeRedactedConfig(reportDir, raw)
        }
        assertFalse(File(reportDir, "configuration.json").exists())

        File(reportDir, "configuration.json").writeText(raw)
        ConfigRedaction.redactReport(reportDir)
        assertFalse(File(reportDir, "configuration.json").exists())
    }
}
