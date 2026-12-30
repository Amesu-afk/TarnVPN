package io.nekohasekai.sfa.bg

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.Locale

/**
 * Crash and OOM reports keep a copy of the running config next to the logs — the most useful
 * artifact for a support thread, and the one that carries live credentials: VLESS UUIDs,
 * TLS/obfs passwords, WireGuard private keys. Those copies live on app-external storage and
 * are reachable through the Documents provider and USB tooling, so a report must not keep
 * anything that can still authenticate.
 *
 * Every structural field (tags, ports, hosts, transport shape — the parts actually needed to
 * reproduce a bug) stays; the values that log in are replaced with [REDACTED]. The marker
 * file makes the rewrite one-shot, so the files keep their original formatting when nothing
 * had to be masked.
 */
object ConfigRedaction {
    const val MARKER_FILE_NAME = ".config-redacted-v2"
    private const val REDACTED = "redacted"

    /**
     * Field names whose string values authenticate a session or a device. Matched
     * case-insensitively at every nesting level, so `tls.headers.Authorization` is covered
     * as well as a top-level `password`.
     */
    private val SECRET_KEYS = setOf(
        "uuid",
        "password",
        "psk",
        "pre_shared_key",
        "private_key",
        "private_key_passphrase",
        "short_id",
        "obfs_password",
        "auth",
        "auth_str",
        "auth_key",
        "encryption",
        "token",
        "secret",
        "api_key",
        "x_api_key",
        "x_auth_token",
        "authorization",
        "proxy_authorization",
        "authentication",
        "cookie",
        "username",
        "path",
        "plugin_opts",
        "query",
        "fragment",
    )

    private val URL_KEYS = setOf("address", "url", "download_url", "server_url", "control_url")

    fun redactConfig(json: String): String {
        val root = JSONObject(json)
        redactObject(root)
        return root.toString(2)
    }

    /**
     * Best-effort owner-only permissions (0600 files / 0700 directories). Report
     * directories can live on app-external storage where POSIX modes are emulated
     * or ignored; every call is guarded so a filesystem that refuses chmod never
     * breaks report handling — the redaction above is the load-bearing control,
     * this is defense in depth for the window before the next app start.
     */
    fun restrictPermissions(file: File, directory: Boolean = false) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            if (!directory) file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
            if (directory) file.setExecutable(true, true)
        }
    }

    /**
     * Credential-shaped patterns that can appear in free-form log text (core logs,
     * exception messages): assignments, bearer tokens, URL userinfo, share-link
     * credentials and sensitive query parameters. Applied to log/metadata files in a
     * report; idempotent. Precompiled once — redactReport runs on every startup pass.
     */
    private val AUTHORIZATION_PATTERN = Regex("(?i)(authorization\\s*[:=]\\s*)(?:bearer\\s+)?\\S+")
    private val BEARER_PATTERN = Regex("(?i)(bearer\\s+)\\S+")
    private val ASSIGNMENT_PATTERN = Regex(
        "(?i)\\b(password|passwd|pwd|token|secret|api[_-]?key|uuid|psk|private[_-]?key)(\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s&]+)",
    )
    private val QUERY_SECRET_PATTERN = Regex("(?i)([?&](?:token|password|passwd|api[_-]?key|secret|auth)=)[^&\\s\"']+")
    private val URL_USERINFO_PATTERN = Regex("(?i)(https?://)[^/\\s:@\"']+:[^/\\s@\"']+@")
    private val SHARE_LINK_PATTERN = Regex(
        "(?i)\\b(?:vless|trojan|ss|vmess|hysteria2|hy2|tuic|anytls|socks|olcrtc|wireguard|awg)://[^\\s\"'<>]+",
    )

    fun redactLogText(text: String): String {
        var result = text
        result = AUTHORIZATION_PATTERN.replace(result) { "${it.groupValues[1]}redacted" }
        result = BEARER_PATTERN.replace(result) { "${it.groupValues[1]}redacted" }
        result = ASSIGNMENT_PATTERN.replace(result) {
            "${it.groupValues[1]}${it.groupValues[2]}redacted"
        }
        result = QUERY_SECRET_PATTERN.replace(result) { "${it.groupValues[1]}redacted" }
        result = URL_USERINFO_PATTERN.replace(result) { "${it.groupValues[1]}redacted@" }
        // Share links carry their credential in the userinfo or in a base64 payload: keep
        // only the scheme so a support log still shows which protocol was involved.
        result = SHARE_LINK_PATTERN.replace(result) {
            val schemeEnd = it.value.indexOf("://") + 3
            it.value.substring(0, schemeEnd) + "redacted"
        }
        return result
    }

    /** Writes only the redacted JSON; callers must never copy the raw config first. */
    fun writeRedactedConfig(reportDir: File, json: String) {
        val redacted = redactConfig(json)
        val target = File(reportDir, "configuration.json")
        target.writeText(redacted)
        restrictPermissions(target)
        val marker = File(reportDir, MARKER_FILE_NAME)
        marker.createNewFile()
        restrictPermissions(marker)
        restrictPermissions(reportDir, directory = true)
    }

    fun redactReport(reportDir: File) {
        val config = File(reportDir, "configuration.json")
        val marker = File(reportDir, MARKER_FILE_NAME)
        if (config.isFile && !marker.exists()) {
            runCatching {
                writeRedactedConfig(reportDir, config.readText())
            }.onFailure {
                // A malformed snapshot must not survive merely because it could not be parsed.
                config.delete()
            }
        }
        // Logs and metadata were never passed through the JSON redactor, and a
        // marker from an older run says nothing about them: scrub them on every
        // pass (the patterns are idempotent) and tighten modes on the whole dir.
        for (name in listOf("go.log", "jvm.log", "metadata.json")) {
            val logFile = File(reportDir, name)
            if (!logFile.isFile) continue
            runCatching {
                val original = logFile.readText()
                val redacted = redactLogText(original)
                if (redacted != original) logFile.writeText(redacted)
            }
            restrictPermissions(logFile)
        }
        restrictPermissions(reportDir, directory = true)
    }

    /** Covers reports written by the core itself, which never pass through the app. */
    fun redactReports(reportsDir: File) {
        val directories = reportsDir.listFiles { file -> file.isDirectory } ?: return
        directories.forEach(::redactReport)
    }

    /**
     * Copies the direct regular files of a report directory without following symlinks and
     * optionally filtering by name. Report directories live on app-external storage where
     * another app could plant a link to a private file before a crash report is archived.
     */
    fun copyReportFiles(source: File, destination: File, allow: (File) -> Boolean = { true }) {
        destination.mkdirs()
        val sourceCanonical = runCatching { source.canonicalFile }.getOrNull() ?: return
        source.listFiles()?.forEach { file ->
            if (!file.isFile || !allow(file)) return@forEach
            val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return@forEach
            if (canonical.parentFile != sourceCanonical) return@forEach
            canonical.copyTo(File(destination, file.name), overwrite = true)
        }
    }

    private fun redactObject(obj: JSONObject, redactAllValues: Boolean = false) {
        val keys = obj.keys().asSequence().toList()
        for (key in keys) {
            val normalizedKey = normalizeKey(key)
            // Headers can be an object or a bare array of strings; both must mask every value.
            val redactChildren = redactAllValues ||
                normalizedKey == "header" ||
                normalizedKey == "headers" ||
                normalizedKey.endsWith("_headers")
            when (val value = obj.opt(key)) {
                is JSONObject -> redactObject(value, redactChildren)
                is JSONArray -> redactArray(value, redactChildren)
                is String -> if (value.isNotEmpty()) {
                    when {
                        redactAllValues || normalizedKey in SECRET_KEYS -> obj.put(key, REDACTED)
                        normalizedKey in URL_KEYS -> obj.put(key, redactUrl(value))
                    }
                }
            }
        }
    }

    private fun redactArray(array: JSONArray, redactAllValues: Boolean = false) {
        for (index in 0 until array.length()) {
            when (val value = array.opt(index)) {
                is JSONObject -> redactObject(value, redactAllValues)
                is JSONArray -> redactArray(value, redactAllValues)
                // Header arrays are usually [{"name":"Authorization","value":"..."}], but a
                // bare string list (`headers: ["Bearer ..."]`) must not slip through unmasked.
                is String -> if (redactAllValues && value.isNotEmpty()) array.put(index, REDACTED)
            }
        }
    }

    private fun redactUrl(value: String): String = runCatching {
        val uri = URI(value)
        if (
            (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
            !uri.host.isNullOrEmpty()
        ) {
            URI(uri.scheme, null, uri.host, uri.port, null, null, null).toASCIIString()
        } else {
            REDACTED
        }
    }.getOrDefault(REDACTED)

    private fun normalizeKey(key: String): String = key.lowercase(Locale.US).replace('-', '_')
}
