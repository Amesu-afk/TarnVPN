package io.nekohasekai.sfa.tarn.data

import android.net.Uri
import android.util.AtomicFile
import io.nekohasekai.sfa.Application
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Dedup/fetch key for a subscription URL. Case and an explicit default port do not make two
 * URLs different, and the fragment is never sent over HTTP — keeping it used to let
 * `https://host/sub#1` and `...#2` create two subscriptions with duplicate profiles.
 */
internal fun normalizeSubscriptionUrl(raw: String): String {
    val trimmed = raw.trim()
    val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return trimmed
    val scheme = uri.scheme?.lowercase(Locale.US) ?: return trimmed
    val host = uri.host?.lowercase(Locale.US)
    if (host.isNullOrEmpty()) return trimmed
    val defaultPort = when (scheme) {
        "https" -> 443
        "http" -> 80
        else -> -1
    }
    val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
    val userInfo = uri.encodedUserInfo?.let { "$it@" }.orEmpty()
    val path = uri.encodedPath.orEmpty()
    val query = uri.encodedQuery?.let { "?$it" }.orEmpty()
    return "$scheme://$userInfo$host$port$path$query"
}

/**
 * A tracked subscription: an HTTPS URL that expands to many servers, remembered so it can be
 * refreshed later. A standalone pasted link is NOT a subscription — it has no URL to poll and
 * gets no [Subscription] and no `.sub` sidecar.
 *
 * Stored by [TarnSubscriptionStore] as a small JSON file, deliberately outside the SFA Room
 * schema. The shell already keeps its own state that way — favourites in Settings, each
 * profile's source link in a `.vless` sidecar — so subscriptions follow suit: no database
 * migration to get wrong, and nothing upstream to conflict with on a merge.
 */
data class Subscription(
    /** Stable across refreshes; the `.sub` sidecar on each profile points back here. */
    val id: String,
    /** User-facing label; defaults to the URL host at import time. */
    val name: String,
    /** The https:// URL. Also the dedup key: importing the same URL refreshes in place. */
    val url: String,
    /** Epoch millis of the last successful refresh, or 0 when never fetched. */
    val lastUpdated: Long,
    val autoUpdate: Boolean,
    /**
     * Epoch millis of the last refresh attempt (successful or not). When an attempt failed,
     * [lastAttempt] is newer than [lastUpdated] and keeps the next foreground retry at bay.
     */
    val lastAttempt: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("url", url)
        .put("lastUpdated", lastUpdated)
        .put("autoUpdate", autoUpdate)
        .put("lastAttempt", lastAttempt)

    companion object {
        fun fromJson(o: JSONObject): Subscription? {
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
            val url = o.optString("url").takeIf { it.isNotBlank() } ?: return null
            return Subscription(
                id = id,
                name = o.optString("name").ifBlank { url },
                url = url,
                lastUpdated = o.optLong("lastUpdated", 0L),
                autoUpdate = o.optBoolean("autoUpdate", false),
                lastAttempt = o.optLong("lastAttempt", 0L),
            )
        }

        fun newId(): String = UUID.randomUUID().toString()
    }
}

/**
 * Persists the subscription list to a single JSON file under filesDir. Every mutation reads,
 * edits, and writes the whole list — the list is a handful of entries, so this stays simple and
 * atomic rather than clever. Methods are synchronized against each other; the repository still
 * holds its own mutex around the wider profile+file mutation so a refresh and a save never
 * interleave.
 */
object TarnSubscriptionStore {
    private val file: File
        get() = File(Application.application.filesDir, "subscriptions.json")

    @Synchronized
    fun load(): List<Subscription> {
        val f = file
        val backup = File(f.path + ".bak")
        if (!f.isFile && !backup.isFile) return emptyList()
        // AtomicFile only restores .bak when the main file is missing. A corrupt main file
        // used to throw from JSONArray() and take the whole subscriptions screen down; parse
        // the main file defensively and fall back to the backup copy.
        parseStore(f)?.let { return it }
        parseStore(backup)?.let { return it }
        return emptyList()
    }

    private fun parseStore(file: File): List<Subscription>? {
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText()
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { i ->
                array.optJSONObject(i)?.let(Subscription::fromJson)
            }
        }.getOrNull()
    }

    @Synchronized
    fun save(subscriptions: List<Subscription>) {
        val array = JSONArray()
        subscriptions.forEach { array.put(it.toJson()) }
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(array.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (exception: Exception) {
            atomic.failWrite(output)
            throw exception
        }
    }

    @Synchronized
    fun get(id: String): Subscription? = load().firstOrNull { it.id == id }

    @Synchronized
    fun findByUrl(url: String): Subscription? {
        val key = normalizeSubscriptionUrl(url)
        return load().firstOrNull { normalizeSubscriptionUrl(it.url) == key }
    }

    @Synchronized
    fun upsert(subscription: Subscription) {
        val list = load().toMutableList()
        val index = list.indexOfFirst { it.id == subscription.id }
        if (index >= 0) list[index] = subscription else list.add(subscription)
        save(list)
    }

    @Synchronized
    fun remove(id: String) {
        save(load().filterNot { it.id == id })
    }
}

/** Failed auto-update attempts are retried no sooner than this (15 minutes). */
internal const val SUBSCRIPTION_RETRY_BACKOFF_MS = 15 * 60_000L

/**
 * True when the last refresh attempt failed (no newer successful `lastUpdated`) and the retry
 * delay has not elapsed yet. A successful refresh has `lastUpdated >= lastAttempt`, so it is
 * governed by the normal auto-update interval instead.
 */
internal fun Subscription.isRetryBackoffActive(
    now: Long,
    retryDelayMs: Long = SUBSCRIPTION_RETRY_BACKOFF_MS,
): Boolean {
    if (lastAttempt <= lastUpdated) return false
    return (now - lastAttempt).coerceAtLeast(0L) < retryDelayMs
}

/** A subscription plus the live count of profiles that still carry its `.sub` sidecar. */
data class SubscriptionView(
    val subscription: Subscription,
    val serverCount: Int,
)
