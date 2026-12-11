package io.nekohasekai.sfa.utils

import android.util.Log
import io.nekohasekai.sfa.database.Settings
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.IDN
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/**
 * Refreshes the maintained list of Russian services which must stay outside the tunnel.
 *
 * The request is made before the VPN starts, so it uses the phone's normal network rather than
 * the proxy being configured. A bad, oversized, or unavailable response never prevents a VPN
 * connection: [Settings.tarnRuDirectRemoteDomains] is replaced only after the complete list has
 * passed validation, and the built-in direct list always remains available.
 *
 * The fetch is on the connect path, so it is gated to at most once per refresh interval:
 * a connect inside that window skips the network entirely and rides the cached list (which
 * `applyCurrentSettings` applies on every start anyway). Without the gate every manual connect
 * paid a full round-trip to raw.githubusercontent.com — up to the connect timeout when that host
 * is blocked or throttled, which it routinely is inside the region this list is for.
 */
object RuDirectDomainUpdater {
    private const val TAG = "RuDirectDomainUpdater"

    // Pinned to an immutable commit with its expected SHA-256. The list decides which
    // hostnames bypass the tunnel and resolve from the real address, so a compromised
    // upstream must not be able to widen it silently: TLS alone does not authenticate
    // the *contents* against a hostile or hijacked source repository. Bumping the
    // list is a deliberate code change (new commit + new hash), not a background
    // mutation. The built-in suffix list in VlessImporter covers the services that
    // matter most if this snapshot ages, so freezing it costs little.
    private const val SOURCE_COMMIT = "e89e5a8957989faefadd37df303f44b669716d52"
    private const val SOURCE_URL =
        "https://raw.githubusercontent.com/itdoginfo/allow-domains/$SOURCE_COMMIT/Russia/outside-raw.lst"
    private const val SOURCE_SHA256 =
        "1eea61579a34f125cc079f20c55398199ba407efcc3ee87023bee5e4a9ca2671"
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 3_000
    private const val OVERALL_TIMEOUT_MS = 8_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_RESPONSE_BYTES = 256 * 1024
    private const val MAX_DOMAINS = 4_096

    /**
     * A successful validation can wait 12h because the list moves slowly. A failed attempt gets
     * a shorter retry window: otherwise one temporary GitHub outage leaves a new installation
     * with an empty remote cache for half a day.
     */
    private const val SUCCESS_REFRESH_INTERVAL_MS = 12L * 60 * 60 * 1000
    private const val FAILURE_RETRY_INTERVAL_MS = 15L * 60 * 1000

    private val domainLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    /**
     * Fetches the pinned snapshot when a refresh is due; failures preserve the last good set.
     *
     * @return the number of domains only when the cached routing list changed; otherwise `null`.
     */
    fun refresh(): Int? {
        if (!Settings.tarnRuDirect) return null
        val now = System.currentTimeMillis()
        // Skip the network on connects inside the window. A negative delta (the clock moved back)
        // is treated as due rather than as a 12h-into-the-future lockout.
        val lastAttempt = Settings.tarnRuDirectRemoteDomainsLastRefresh
        val sinceLast = now - lastAttempt
        if (sinceLast in 0 until refreshIntervalMs(lastAttempt, Settings.tarnRuDirectRemoteDomainsLastSuccess)) {
            return null
        }
        // Mark the attempt up front, before the request can throw or time out, so a blocked or
        // unreachable source is retried once per window instead of taxing every connect. A
        // completed attempt of any outcome — 200, 304, or failure — starts a fresh window.
        Settings.tarnRuDirectRemoteDomainsLastRefresh = now
        // The fetch happens before the VPN starts, so it cannot use HTTPClient's
        // tunneled path; it carries the same protections by hand instead: HTTPS only,
        // manual redirects with an overall deadline, a byte cap, and — the part TLS
        // cannot give — a SHA-256 pin on the exact pinned-commit content. A response
        // whose hash differs is rejected whole and the cached list survives.
        val deadlineNanos = System.nanoTime() + OVERALL_TIMEOUT_MS * 1_000_000L
        try {
            var target = URL(SOURCE_URL)
            var redirects = 0
            while (true) {
                val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0) {
                    Log.w(TAG, "Russian-services update timed out; using cached list")
                    return null
                }
                val connection = target.openConnection() as? HttpsURLConnection
                if (connection == null) {
                    Log.w(TAG, "Russian-services update is not HTTPS; using cached list")
                    return null
                }
                try {
                    connection.requestMethod = "GET"
                    connection.connectTimeout = minOf(CONNECT_TIMEOUT_MS.toLong(), remainingMs).toInt()
                    connection.readTimeout = minOf(READ_TIMEOUT_MS.toLong(), remainingMs).toInt()
                    connection.useCaches = false
                    connection.instanceFollowRedirects = false
                    connection.setRequestProperty("Accept", "text/plain")
                    connection.setRequestProperty("Cache-Control", "no-cache")

                    when (connection.responseCode) {
                        HttpURLConnection.HTTP_OK -> {
                            val body = readResponse(connection, deadlineNanos)
                            if (!sha256Hex(body).equals(SOURCE_SHA256, ignoreCase = true)) {
                                Log.w(TAG, "Russian-services list hash mismatch; using cached list")
                                return null
                            }
                            val domains = parseDomainList(body.toString(Charsets.UTF_8))
                            if (domains == null) {
                                Log.w(TAG, "rejected invalid Russian-services list; using cached list")
                                return null
                            }
                            val changed = Settings.tarnRuDirectRemoteDomains != domains
                            if (changed) {
                                Settings.tarnRuDirectRemoteDomains = domains
                            }
                            Settings.tarnRuDirectRemoteDomainsLastSuccess = now
                            if (changed) {
                                Log.i(TAG, "updated Russian-services list: ${domains.size} domains")
                                return domains.size
                            }
                            Log.d(TAG, "Russian-services list content is unchanged")
                            return null
                        }

                        HttpURLConnection.HTTP_MOVED_PERM,
                        HttpURLConnection.HTTP_MOVED_TEMP,
                        HttpURLConnection.HTTP_SEE_OTHER,
                        307,
                        308,
                        -> {
                            if (++redirects > MAX_REDIRECTS) {
                                Log.w(TAG, "Russian-services update redirect loop; using cached list")
                                return null
                            }
                            val location = connection.getHeaderField("Location")
                            val next = location?.let { URL(target, it) }
                            if (next == null || !next.protocol.equals("https", ignoreCase = true)) {
                                Log.w(TAG, "Russian-services update insecure redirect; using cached list")
                                return null
                            }
                            target = next
                        }

                        else -> {
                            Log.w(
                                TAG,
                                "Russian-services update returned HTTP ${connection.responseCode}; using cached list",
                            )
                            return null
                        }
                    }
                } finally {
                    connection.disconnect()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Russian-services update failed; using cached list", e)
            return null
        }
    }

    internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    /** Exposed for regression tests; an old install has no success timestamp yet. */
    internal fun refreshIntervalMs(lastAttempt: Long, lastSuccess: Long): Long = if (lastSuccess > 0L && lastSuccess >= lastAttempt) {
        SUCCESS_REFRESH_INTERVAL_MS
    } else {
        FAILURE_RETRY_INTERVAL_MS
    }

    private fun readResponse(connection: HttpsURLConnection, deadlineNanos: Long): ByteArray {
        // contentLength, not contentLengthLong: the latter is API 24 and this app ships to 23,
        // where it is a NoSuchMethodError rather than a compile error. The Int cannot overflow
        // anything that matters here — a body past 2GB reports -1, which the streaming cap below
        // catches after 256KB anyway, and that cap is what actually bounds the read.
        val declaredLength = connection.contentLength
        require(declaredLength <= MAX_RESPONSE_BYTES) { "Russian-services list is too large" }
        val body = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val buffer = ByteArray(8 * 1024)
            while (true) {
                require(System.nanoTime() < deadlineNanos) { "Russian-services list timed out" }
                val count = input.read(buffer)
                if (count < 0) break
                require(body.size() + count <= MAX_RESPONSE_BYTES) { "Russian-services list is too large" }
                body.write(buffer, 0, count)
            }
        }
        return body.toByteArray()
    }

    /**
     * Parses the provider's one-domain-per-line format strictly. Rejecting a whole malformed
     * response is safer than silently treating an error page or a changed format as routing
     * data. Source entries are ASCII/punycode host names, never URLs or routing directives.
     */
    internal fun parseDomainList(body: String): Set<String>? {
        val domains = linkedSetOf<String>()
        for (rawLine in body.lineSequence()) {
            val value = rawLine.trim()
            if (value.isEmpty() || value.startsWith('#')) continue
            if (value.length > 253 || value.any { it.isWhitespace() }) return null
            val ascii = runCatching {
                IDN.toASCII(value.trimEnd('.'), IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
            }.getOrNull() ?: return null
            val labels = ascii.split('.')
            if (labels.size < 2 || labels.any { !domainLabel.matches(it) }) return null
            domains += ascii
            if (domains.size > MAX_DOMAINS) return null
        }
        return domains.takeIf { it.isNotEmpty() }
    }
}
