package io.nekohasekai.sfa.tarn.data

import android.net.Uri
import android.provider.OpenableColumns
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.compose.screen.configuration.readProfileBytes
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.utils.OlcRtcUri
import io.nekohasekai.sfa.utils.SingBoxConfigParser
import io.nekohasekai.sfa.utils.VlessImporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns stored profiles into server rows and measures how far away they are.
 *
 * Latency here is a plain TCP handshake to the outbound endpoint, measured from the
 * device without going through the tunnel. It is not the same number sing-box's own
 * urltest reports (that one is a full proxied request), but it needs no running service
 * and is what the servers screen shows before you connect.
 */
object TarnServerRepository {

    /** Result shown after manual import; rejected links are never hidden from the user. */
    data class ImportOutcome(
        val serverCount: Int,
        val rejectedCount: Int,
        val truncatedCount: Int = 0,
    )

    /** Outbound types that are plumbing rather than an actual remote server. */
    private val NON_SERVER_TYPES = setOf("selector", "urltest", "direct", "block", "dns")

    /**
     * How stale an auto-update subscription may get before [refreshDueSubscriptions] re-fetches
     * it, from [Settings.tarnSubscriptionIntervalHours]. A server list is not fast-moving, so
     * the default 12 h keeps it current without turning every app open into a network round for
     * each subscription.
     */
    private val autoUpdateIntervalMs: Long
        get() = Settings.tarnSubscriptionIntervalHours * 60L * 60 * 1000

    // One lock for every operation that mutates profile files or rows — repatch, standalone
    // import, subscription refresh, delete, and the plain profile import/update paths in
    // ProfileManager. It serialises writers so two of them never race on the same config file
    // or on the predicted-next file id. Network fetches happen *before* the lock is taken
    // so a slow subscription server never blocks a settings toggle.
    private val mutex = ProfileManager.fileMutex

    // Refresh reads/fetches happen outside [mutex]. A generation per source URL makes a slow
    // older response unable to overwrite a newer one that finished first (manual refresh,
    // auto-update and re-import can otherwise race across ViewModels).
    private val refreshGenerations = ConcurrentHashMap<String, Long>()

    private fun beginRefresh(url: String): Long = synchronized(refreshGenerations) {
        val next = (refreshGenerations[url] ?: 0L) + 1L
        refreshGenerations[url] = next
        next
    }

    private fun isLatestRefresh(url: String, generation: Long): Boolean = refreshGenerations[url] == generation

    suspend fun load(): List<ServerEntry> = withContext(Dispatchers.IO) {
        ProfileManager.list().map { profile -> toEntry(profile) }
    }

    /**
     * Imports a share link or a subscription URL as one profile per server, so each one shows up
     * as its own row — a subscription bundled into a single urltest-group profile (what the
     * advanced "new profile" screen does) would instead collapse it into one row.
     *
     * A subscription URL is *tracked*: it becomes (or reuses) a [Subscription], and each server
     * it produced is tagged with a `.sub` sidecar so the set can later be refreshed and diffed.
     * Re-importing the same URL therefore refreshes in place instead of duplicating everything.
     * A bare pasted link has nothing to poll, so it stays a standalone, untracked server.
     *
     * @return how many server profiles the subscription/link now accounts for.
     */
    suspend fun import(input: String, fetch: (String) -> String): ImportOutcome = withContext(Dispatchers.IO) {
        val trimmed = input.trim()
        if (VlessImporter.isHttpsUrl(trimmed)) {
            importSubscription(normalizeSubscriptionUrl(trimmed), fetch)
        } else {
            val batch = VlessImporter.toSingBoxImportBatch(trimmed, fetch)
            mutex.withLock { writeServerProfiles(batch.servers, subscriptionId = null) }
            ImportOutcome(batch.servers.size, batch.rejectedCount, batch.truncatedCount)
        }
    }

    /**
     * Finds or creates the [Subscription] for [url] (dedup is by URL), then refreshes it. The
     * initial import is just a refresh against an empty existing set — every server is an add.
     */
    private suspend fun importSubscription(url: String, fetch: (String) -> String): ImportOutcome {
        val generation = beginRefresh(url)
        val existing = TarnSubscriptionStore.findByUrl(url)
        // Do not leave an empty, unrefreshable subscription behind when the first request or
        // parse fails. It becomes durable only after every profile has been written safely.
        val subscription = existing ?: Subscription(
            id = Subscription.newId(),
            name = subscriptionName(url),
            url = url,
            lastUpdated = 0L,
            autoUpdate = false,
        )
        val fetched = VlessImporter.toSingBoxImportBatch(url, fetch)
        val serverCount = mutex.withLock {
            if (!isLatestRefresh(url, generation)) return@withLock 0
            applyRefresh(TarnSubscriptionStore.findByUrl(url) ?: subscription, fetched)
        }
        return ImportOutcome(serverCount, fetched.rejectedCount, fetched.truncatedCount)
    }

    /**
     * Imports a config file picked through the system picker as a subscription group:
     * every server is tagged to a file-backed subscription (dedup by the document URI),
     * so the subscriptions screen can drop the whole group in one action — the same way
     * it deletes a URL subscription. Re-picking the same document refreshes the group in
     * place; auto-update stays off because a document may not be re-readable later (SAF
     * grants can lapse), so nothing should ever fetch it on a schedule.
     *
     * [content] is read lazily — at most once per call, outside the repository lock.
     */
    suspend fun importFile(
        uri: Uri,
        name: String?,
        fetch: (String) -> String,
        content: () -> String,
    ): ImportOutcome = withContext(Dispatchers.IO) {
        val url = uri.toString()
        val generation = beginRefresh(url)
        val existing = TarnSubscriptionStore.findByUrl(url)
        // Same safety rule as importSubscription: an unparseable file must not leave an empty
        // group behind. Parse the already-read text once — including on re-import — then apply
        // it to the current group under the lock.
        val subscription = existing ?: Subscription(
            id = Subscription.newId(),
            name = name?.takeIf { it.isNotBlank() } ?: subscriptionName(url),
            url = url,
            lastUpdated = 0L,
            autoUpdate = false,
        )
        val body = content()
        // A picked document is local input; it must never make the app open an HTTP request
        // just because its text happens to be an https:// URL.
        val fetched = VlessImporter.toSingBoxImportBatch(body) {
            error("Network fetch is disabled for local file imports")
        }
        val serverCount = mutex.withLock {
            if (!isLatestRefresh(url, generation)) return@withLock 0
            applyRefresh(TarnSubscriptionStore.findByUrl(url) ?: subscription, fetched)
        }
        ImportOutcome(serverCount, fetched.rejectedCount, fetched.truncatedCount)
    }

    /** Best-effort display name for a picked document ("sub.txt"), null when anonymous. */
    fun documentName(resolver: android.content.ContentResolver, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            cursor.moveToFirst().takeIf { !cursor.isNull(0) }?.let { cursor.getString(0) }
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    /** Keeps a picked document inside the same budget the subscription parser enforces. */
    internal const val MAX_IMPORT_FILE_BYTES = 8L * 1024 * 1024

    /**
     * Reads a picked config document as text. Caps the read at [MAX_IMPORT_FILE_BYTES] and
     * requires the stream to exist, so a revoked grant or a deleted document fails with a
     * message instead of a crash; decoding is UTF-8, where binary junk becomes replacement
     * characters and the parser rejects it as unsupported input.
     */
    internal fun readDocumentText(resolver: android.content.ContentResolver, uri: Uri): String = resolver.openInputStream(uri)?.use { input ->
        String(readProfileBytes(input, MAX_IMPORT_FILE_BYTES), Charsets.UTF_8)
    } ?: throw IllegalArgumentException("Could not open the selected document")

    /** Every stored subscription, each with a live count of the profiles still tagged to it. */
    suspend fun loadSubscriptions(): List<SubscriptionView> = withContext(Dispatchers.IO) {
        val subscriptions = TarnSubscriptionStore.load()
        if (subscriptions.isEmpty()) return@withContext emptyList()
        val counts = HashMap<String, Int>()
        ProfileManager.list().forEach { profile ->
            subscriptionIdOf(File(profile.typed.path))?.let { id ->
                counts[id] = (counts[id] ?: 0) + 1
            }
        }
        subscriptions.map { SubscriptionView(it, counts[it.id] ?: 0) }
    }

    /**
     * Re-fetches a subscription and reconciles it against the profiles already tagged to it,
     * keyed by [connectionKey] so a server that only got renamed keeps its identity — and with
     * it its favourite star, its order, and its measured latency. New keys are created, missing
     * keys are deleted, and a key whose config actually changed is rewritten in place.
     *
     * @return server count and any links the current build could not materialise.
     */
    suspend fun refreshSubscription(
        subscriptionId: String,
        fetch: (String) -> String,
    ): ImportOutcome = refreshSubscriptionOutcome(subscriptionId, fetch)

    private suspend fun refreshSubscriptionOutcome(
        subscriptionId: String,
        fetch: (String) -> String,
    ): ImportOutcome = withContext(Dispatchers.IO) {
        val subscription = mutex.withLock {
            TarnSubscriptionStore.get(subscriptionId)?.also { current ->
                // Stamp the attempt before the network call so a failure also backs off until
                // the next foreground instead of hammering a dead provider on every app open.
                TarnSubscriptionStore.upsert(current.copy(lastAttempt = System.currentTimeMillis()))
            }
        } ?: return@withContext ImportOutcome(serverCount = 0, rejectedCount = 0)
        val generation = beginRefresh(subscription.url)
        // Network first, outside the lock. A file-backed group (a picked document, not an
        // https subscription) re-reads its document instead of fetching over the network.
        val read: () -> String = if (VlessImporter.isHttpsUrl(subscription.url)) {
            { fetch(subscription.url) }
        } else {
            { readDocumentText(Application.application.contentResolver, Uri.parse(subscription.url)) }
        }
        val isRemote = VlessImporter.isHttpsUrl(subscription.url)
        val fetched = VlessImporter.toSingBoxImportBatch(read()) { url ->
            if (isRemote) {
                fetch(url)
            } else {
                error("Network fetch is disabled for local file imports")
            }
        }
        val serverCount = mutex.withLock {
            if (!isLatestRefresh(subscription.url, generation)) return@withLock 0
            val current = TarnSubscriptionStore.get(subscriptionId)
                ?: return@withLock 0
            applyRefresh(current, fetched)
        }
        ImportOutcome(serverCount, fetched.rejectedCount, fetched.truncatedCount)
    }

    private suspend fun applyRefresh(
        subscription: Subscription,
        fetched: VlessImporter.ImportedServerBatch,
    ): Int = withContext(NonCancellable) {
        // Parsing a link/conf into a connection key is not free (AWG conf parsing included);
        // the same link appears both in the fetched batch and in the stored sidecar, so cache
        // it for this pass instead of walking it twice.
        val keyCache = HashMap<String, String>()
        fun keyOf(sourceUri: String): String = keyCache.getOrPut(sourceUri) { connectionKey(sourceUri) }

        // Dedup within the fetched batch; a subscription that lists the same endpoint twice
        // must not create two rows. Last occurrence wins, matching a plain overwrite.
        val newByKey = LinkedHashMap<String, VlessImporter.ImportedServer>()
        fetched.servers.forEach { newByKey[keyOf(it.sourceUri)] = it }

        val existingByKey = LinkedHashMap<String, Profile>()
        var profilesMissingSourceMetadata = 0
        ProfileManager.list().forEach { profile ->
            val file = File(profile.typed.path)
            if (subscriptionIdOf(file) != subscription.id) return@forEach
            val source = runCatching { sidecarFile(file).takeIf { it.isFile }?.readText()?.trim() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            if (source == null) {
                profilesMissingSourceMetadata++
                return@forEach
            }
            existingByKey[keyOf(source)] = profile
        }

        // A `.sub` tag without its original share-link sidecar cannot be reconciled safely:
        // silently skipping it used to leave a ghost profile behind forever, or add a duplicate
        // when the same endpoint arrived again. Preserve the profile and make the refresh fail
        // visibly until the user repairs or removes that broken entry.
        if (profilesMissingSourceMetadata > 0) {
            throw IllegalStateException(
                "Subscription refresh kept $profilesMissingSourceMetadata profile(s) with missing source metadata.",
            )
        }

        var toAdd = newByKey.filterKeys { it !in existingByKey }.values.toList()
        var toRemove = existingByKey.filterKeys { it !in newByKey }.values.toList()

        // A one-server subscription whose link was rotated (new uuid, port, sni or key) is
        // still the same subscription entry. With exactly one old and one new server the
        // mapping is unambiguous, so rewrite the existing profile in place instead of
        // deleting it and adding a look-alike: the selection, the favourite star and the
        // measured latency survive, and the selected-server guard below cannot dead-end a
        // subscription that has no other server to switch to.
        var replacedInPlace: Pair<Profile, VlessImporter.ImportedServer>? = null
        if (shouldReplaceInPlace(existingByKey.keys, newByKey.keys)) {
            // In-place rotation clears the removal list, so the normal partial-response
            // guard below would see missingProfileCount == 0 and allow A -> B even when a
            // second entry C could not be read. Refuse that destructive rewrite until the
            // provider sends a clean response.
            if (fetched.rejectedCount > 0) {
                throw IllegalArgumentException(
                    "Subscription refresh kept the existing single server: " +
                        "${fetched.rejectedCount} link(s) could not be imported.",
                )
            }
            replacedInPlace = existingByKey.values.single() to newByKey.values.single()
            toAdd = emptyList()
            toRemove = emptyList()
        }

        if (toRemove.any { it.id == Settings.selectedProfile }) {
            throw IllegalStateException(Application.application.getString(R.string.tarn_subscription_selected_removed))
        }

        // A provider can briefly send a partial response or start including a link type this
        // build does not support. Those links used to disappear in mapNotNull(), making their
        // former profiles look deliberately removed. Refuse that destructive reconciliation and
        // retain the working list until a clean response arrives.
        if (TarnSubscriptionSafety.keepExistingProfiles(toRemove.size, fetched.rejectedCount, fetched.truncatedCount)) {
            throw IllegalArgumentException(
                "Subscription refresh kept ${toRemove.size} existing server(s): " +
                    "${fetched.rejectedCount} link(s) could not be imported.",
            )
        }

        val rewrites = buildList {
            newByKey.forEach { (key, server) ->
                val profile = existingByKey[key] ?: return@forEach
                val file = File(profile.typed.path)
                val current = file.readText()
                if (current == server.config && sidecarFile(file).readText() == server.sourceUri) {
                    return@forEach
                }
                add(
                    PendingRewrite(
                        profile = profile,
                        file = file,
                        previousConfig = current,
                        previousSource = runCatching { sidecarFile(file).readText() }.getOrNull(),
                        server = server,
                    ),
                )
            }
            replacedInPlace?.let { (profile, server) ->
                val file = File(profile.typed.path)
                add(
                    PendingRewrite(
                        profile = profile,
                        file = file,
                        previousConfig = file.readText(),
                        previousSource = runCatching { sidecarFile(file).readText() }.getOrNull(),
                        server = server,
                    ),
                )
            }
        }

        // Validate *every* future config before changing even one profile file. This turns a
        // malformed entry into a clean failed refresh instead of a half-written subscription.
        validateConfigs(toAdd)
        rewrites.forEach { Libbox.checkConfig(it.server.config) }

        var created = emptyList<Profile>()
        val appliedRewrites = mutableListOf<PendingRewrite>()
        val previousSubscriptions = TarnSubscriptionStore.load()
        var metadataChanged = false
        try {
            // Additions happen before deletion so a recoverable write failure never costs the
            // user a known-good server. The rollback below removes only profiles created here.
            if (toAdd.isNotEmpty()) created = writeServerProfiles(toAdd, subscription.id, persist = false, validate = false)

            rewrites.forEach { rewrite ->
                appliedRewrites += rewrite
                writeAtomically(rewrite.file, rewrite.server.config)
                writeAtomically(sidecarFile(rewrite.file), rewrite.server.sourceUri)
            }

            val renamed = buildList {
                newByKey.forEach { (key, server) ->
                    existingByKey[key]?.takeIf { it.name != server.name }?.let { add(it.apply { name = server.name }) }
                }
                replacedInPlace?.let { (profile, server) ->
                    if (profile.name != server.name) add(profile.apply { name = server.name })
                }
            }
            metadataChanged = true
            TarnSubscriptionStore.upsert(subscription.copy(lastUpdated = System.currentTimeMillis()))
            // This is the commit point. No fallible cleanup may roll back after this succeeds.
            ProfileManager.reconcile(created, renamed, toRemove)
        } catch (error: Throwable) {
            // Best effort restores the old contents; ProfileManager rows for newly-created
            // profiles are rolled back too. The original failure remains the visible one.
            appliedRewrites.asReversed().forEach { rewrite ->
                runCatching { writeAtomically(rewrite.file, rewrite.previousConfig) }
                    .onFailure { error.addSuppressed(it) }
                runCatching {
                    val sourceFile = sidecarFile(rewrite.file)
                    if (rewrite.previousSource == null) {
                        sourceFile.delete()
                    } else {
                        writeAtomically(sourceFile, rewrite.previousSource)
                    }
                }.onFailure { error.addSuppressed(it) }
            }
            created.forEach { deleteProfileFilesQuietly(File(it.typed.path)) }
            if (metadataChanged) {
                runCatching { TarnSubscriptionStore.save(previousSubscriptions) }
                    .onFailure { error.addSuppressed(it) }
            }
            throw error
        }
        runCatching { pruneFavourites(toRemove.map { it.id }) }
        toRemove.forEach { deleteProfileFilesQuietly(File(it.typed.path)) }
        newByKey.size
    }

    private data class PendingRewrite(
        val profile: Profile,
        val file: File,
        val previousConfig: String,
        val previousSource: String?,
        val server: VlessImporter.ImportedServer,
    )

    /** Flips a network subscription's auto-update flag. File groups are manual-only. */
    suspend fun setSubscriptionAutoUpdate(id: String, enabled: Boolean): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            TarnSubscriptionStore.get(id)?.let {
                // A document may not be re-readable after its SAF grant lapses; it must never
                // be fetched on a schedule. Also keep legacy file groups that were accidentally
                // switched on from entering the due list.
                if (enabled && !VlessImporter.isHttpsUrl(it.url)) return@let
                TarnSubscriptionStore.upsert(it.copy(autoUpdate = enabled && VlessImporter.isHttpsUrl(it.url)))
            }
        }
    }

    /**
     * Refreshes every auto-update subscription that has gone stale past [autoUpdateIntervalMs].
     * Meant to be called when the app comes to the foreground: a server list only needs to be
     * fresh when the user is about to pick from it, so there is no background worker draining the
     * battery for it. Each subscription is refreshed independently — one that is offline or gone
     * simply keeps its old `lastUpdated` and stays due for the next foreground.
     *
     * @return how many subscriptions were successfully refreshed.
     */
    suspend fun refreshDueSubscriptions(fetch: (String) -> String): Int = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val due = TarnSubscriptionStore.load().filter {
            it.autoUpdate &&
                VlessImporter.isHttpsUrl(it.url) &&
                now - it.lastUpdated >= autoUpdateIntervalMs &&
                !it.isRetryBackoffActive(now)
        }
        var refreshed = 0
        due.forEach { subscription ->
            try {
                refreshSubscription(subscription.id, fetch)
                refreshed++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed subscription must not stop the other refreshes.
            }
        }
        refreshed
    }

    /** Removes a subscription together with every server it brought in. */
    suspend fun deleteSubscription(id: String): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Once deletion starts, finish removing the subscription metadata even if the
            // screen is closed while its profiles are being removed.
            withContext(NonCancellable) {
                val owned = profilesOwnedBySubscription(ProfileManager.list(), id)
                val subscription = TarnSubscriptionStore.get(id)
                if (owned.isNotEmpty()) deleteProfilesLocked(owned)
                TarnSubscriptionStore.remove(id)
                if (subscription != null && !VlessImporter.isHttpsUrl(subscription.url)) {
                    runCatching {
                        Application.application.contentResolver.releasePersistableUriPermission(
                            Uri.parse(subscription.url),
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
            }
        }
    }

    /**
     * Materialises a batch of parsed servers as profiles, writing the config, the `.vless`
     * source sidecar, and — for subscription members — the `.sub` sidecar that ties the profile
     * back to its subscription. Callers must hold [mutex]; see [import] for the batching rationale.
     */
    private suspend fun writeServerProfiles(
        configs: List<VlessImporter.ImportedServer>,
        subscriptionId: String?,
        persist: Boolean = true,
        validate: Boolean = true,
    ): List<Profile> {
        if (configs.isEmpty()) return emptyList()
        if (validate) validateConfigs(configs)
        val configDirectory = configDirectory()
        // nextFileID()/nextOrder() predict the row a create() is about to insert by reading
        // MAX(...)+1 — correct for one profile, but not re-queryable mid-batch since none of
        // these rows exist yet. Read the starting point once and count up locally instead,
        // then insert the whole batch through createAll() so listeners fire once, not once
        // per server (see its doc comment for why that matters at subscription size).
        var nextFileId = ProfileManager.nextFileID()
        var nextOrder = ProfileManager.nextOrder()
        val profiles = mutableListOf<Profile>()
        val writtenFiles = mutableListOf<File>()
        try {
            configs.forEach { server ->
                val configFile = File(configDirectory, "$nextFileId.json")
                writtenFiles += configFile
                writeAtomically(configFile, server.config)
                writeAtomically(sidecarFile(configFile), server.sourceUri)
                subscriptionId?.let { writeAtomically(subscriptionSidecarFile(configFile), it) }
                profiles += Profile(
                    name = server.name,
                    typed = TypedProfile().apply {
                        type = TypedProfile.Type.Local
                        path = configFile.path
                    },
                ).apply { userOrder = nextOrder }
                nextFileId++
                nextOrder++
            }
            return if (persist) ProfileManager.createAll(profiles) else profiles
        } catch (error: Throwable) {
            writtenFiles.forEach(::deleteProfileFilesQuietly)
            throw error
        }
    }

    private fun validateConfigs(configs: Iterable<VlessImporter.ImportedServer>) {
        configs.forEach { Libbox.checkConfig(it.config) }
    }

    /**
     * Deletes a server profile together with the files behind it. [ProfileManager.delete] only
     * drops the database row, which would leave the config JSON and its sidecars orphaned on disk.
     */
    suspend fun delete(profileId: Long): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val profile = ProfileManager.get(profileId) ?: return@withLock
            deleteProfilesLocked(listOf(profile))
        }
    }

    /**
     * Bulk delete of profiles, their files, and their favourite stars. Caller holds [mutex].
     *
     * The database row is the source of truth for a profile's existence. Delete it before
     * touching its files: a failed Room operation must leave the user's working config intact.
     * A later cleanup failure can at worst leave an unreachable orphan for a future cleanup; it
     * cannot turn a failed refresh into lost server credentials.
     */
    private suspend fun deleteProfilesLocked(profiles: List<Profile>): Unit = withContext(NonCancellable) {
        if (profiles.isEmpty()) return@withContext
        val selectedId = Settings.selectedProfile
        val removesSelected = profiles.any { it.id == selectedId }
        if (removesSelected) {
            // Do not silently keep a deleted profile connected or switch to another server.
            BoxService.stop()
            Settings.selectedProfile = -1L
        }
        try {
            ProfileManager.delete(profiles)
        } catch (error: Throwable) {
            if (removesSelected && Settings.selectedProfile == -1L) Settings.selectedProfile = selectedId
            throw error
        }
        try {
            pruneFavourites(profiles.map { it.id })
        } finally {
            profiles.forEach { profile ->
                deleteProfileFilesQuietly(File(profile.typed.path))
            }
        }
    }

    private fun deleteProfileFilesQuietly(configFile: File) {
        runCatching { sidecarFile(configFile).delete() }
        runCatching { subscriptionSidecarFile(configFile).delete() }
        runCatching { configFile.delete() }
    }

    /** Drops favourite stars for profiles that no longer exist, so the set can't leak forever. */
    private fun pruneFavourites(removedIds: List<Long>) {
        if (removedIds.isEmpty()) return
        val removed = removedIds.map(Long::toString).toSet()
        val current = Settings.tarnFavouriteProfiles
        val pruned = current - removed
        if (pruned.size != current.size) Settings.tarnFavouriteProfiles = pruned
    }

    private fun configDirectory(): File = File(Application.application.filesDir, "configs").also { it.mkdirs() }

    /** A parsed, tag-free outbound keeps profile identity stable across harmless URI rewrites. */
    private fun connectionKey(sourceUri: String): String = TarnLinkIdentity.connectionKey(sourceUri)

    /**
     * A single-server subscription whose share link was rotated by the provider: one stored
     * key, one fetched key, and they differ. The refresh rewrites that profile in place
     * instead of deleting the selected server and adding a new row.
     */
    internal fun shouldReplaceInPlace(existingKeys: Set<String>, newKeys: Set<String>): Boolean = existingKeys.size == 1 && newKeys.size == 1 && existingKeys != newKeys

    private fun subscriptionName(url: String): String = runCatching { android.net.Uri.parse(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url

    /** The subscription id a profile is tagged with, or null for a standalone/imported profile. */
    private fun subscriptionIdOf(configFile: File): String? = runCatching { subscriptionSidecarFile(configFile).takeIf { it.isFile }?.readText()?.trim() }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }

    internal fun profilesOwnedBySubscription(profiles: List<Profile>, id: String): List<Profile> = profiles.filter { subscriptionIdOf(File(it.typed.path)) == id }

    /**
     * The `<id>.vless` file sitting next to a `<id>.json` config, holding the original
     * share link the profile was imported from (see [VlessImporter.rebuildConfig]).
     */
    private fun sidecarFile(configFile: File): File = File(configFile.parentFile, configFile.nameWithoutExtension + ".vless")

    /**
     * The original share link of [profileId], or null when the profile has no sidecar —
     * hand-written JSON and profiles imported as raw configs have nothing to export.
     */
    suspend fun shareLink(profileId: Long): String? = withContext(Dispatchers.IO) {
        val profile = ProfileManager.get(profileId) ?: return@withContext null
        runCatching { sidecarFile(File(profile.typed.path)) }
            .getOrNull()
            ?.takeIf { it.isFile }
            ?.readText()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !SingBoxConfigParser.isSource(it) }
    }

    /** The `<id>.sub` file naming the subscription a profile belongs to; absent when standalone. */
    private fun subscriptionSidecarFile(configFile: File): File = File(configFile.parentFile, configFile.nameWithoutExtension + ".sub")

    /**
     * Rewrites DNS, the tun's IPv6 address, and per-outbound TLS fragmentation of every
     * stored profile to the current settings. All are read once at import time and baked
     * into the file, so a later settings change has to be pushed out explicitly or it would
     * only affect servers added after the change — see [VlessImporter.applySettings] for
     * what does and doesn't get touched.
     */
    suspend fun repatchSettings(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val connectionSettings = VlessImporter.currentConnectionConfigSettings()
            val option = connectionSettings.dnsOption
            val protection = connectionSettings.dnsProtection
            val ipv6 = Settings.tarnIpv6Enabled
            val fragment = Settings.tarnFragmentEnabled
            val quicPolicy = Settings.tarnQuicPolicy
            val tunMtu = Settings.tarnTunMtu
            val tunStack = Settings.tarnTunStack
            val ipStrategy = Settings.tarnIpStrategy
            val dnsRoute = Settings.tarnDnsRoute
            val logLevel = Settings.tarnLogLevel
            val testUrl = Settings.tarnTestUrl
            val sendHostname = Settings.tarnSendHostname
            val ruDirect = Settings.tarnRuDirect
            val remoteDirectDomains = Settings.tarnRuDirectRemoteDomains
            val recordFragment = Settings.tarnRecordFragment
            val tlsFingerprint = Settings.tarnTlsFingerprint
            val directDomains = Settings.tarnDirectDomains
            val validationSlots = Semaphore(4)
            // One profile's validation doesn't depend on another's. The outer mutex keeps
            // rapid setting changes from writing two generations to the same files at once.
            coroutineScope {
                ProfileManager.list().forEach { profile ->
                    launch {
                        validationSlots.withPermit {
                            val file = File(profile.typed.path)
                            if (!file.isFile) return@withPermit
                            val current = runCatching { file.readText() }.getOrNull() ?: return@withPermit
                            // Regenerate from the stored source link when we have one: it always
                            // yields today's config shape, so a settings toggle applies even to a
                            // profile imported by an older build. Fall back to in-place patching
                            // for profiles that predate the sidecar and for raw/hand-written
                            // configs (which have none and must not be rewritten).
                            val fromSource = sidecarFile(file).takeIf { it.isFile }
                                ?.let { runCatching { it.readText() }.getOrNull() }
                                ?.let { VlessImporter.rebuildConfig(it, connectionSettings) }
                            val patched = fromSource ?: VlessImporter.applySettings(
                                configJson = current,
                                option = option,
                                dnsProtection = protection,
                                ipv6Enabled = ipv6,
                                fragmentEnabled = fragment,
                                quicPolicy = quicPolicy,
                                tunMtu = tunMtu,
                                tunStack = tunStack,
                                ipStrategy = ipStrategy,
                                dnsRoute = dnsRoute,
                                logLevel = logLevel,
                                testUrl = testUrl,
                                sendHostname = sendHostname,
                                ruDirect = ruDirect,
                                remoteDirectDomains = remoteDirectDomains,
                                directDomains = directDomains,
                                recordFragment = recordFragment,
                                tlsFingerprint = tlsFingerprint,
                            ) ?: return@withPermit
                            // Many settings toggles (log level, test URL for single-server
                            // profiles) leave a profile's JSON byte-identical. Skip validation
                            // and the file write in that case instead of rewriting every
                            // profile and paying for native checkConfig on each toggle.
                            if (patched == current) return@withPermit
                            // Never replace a working phone profile with JSON rejected by the
                            // bundled core. AtomicFile also restores the old bytes after a crash.
                            Libbox.checkConfig(patched)
                            writeAtomically(file, patched)
                        }
                    }
                }
            }
        }
    }

    private fun writeAtomically(file: File, content: String) = ProfileManager.writeConfigAtomically(file, content)

    private fun toEntry(profile: Profile): ServerEntry {
        val file = File(profile.typed.path)
        val hasSource = sidecarFile(file).isFile
        // One read and JSON parse per profile serves the endpoint, the insecure badge and
        // the managed flag; each used to read+parse the same file again.
        val raw = if (file.isFile) runCatching { file.readText() }.getOrNull() else null
        val config = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        val endpoint = readOlcRtcEndpoint(file, hasSource) ?: readEndpoint(config)
        val insecure = config != null && config.optJSONArray("outbounds")?.let { outbounds ->
            (0 until outbounds.length()).any { index ->
                outbounds.optJSONObject(index)?.optJSONObject("tls")?.optBoolean("insecure") == true
            }
        } == true
        val managed = when {
            !file.isFile -> true
            hasSource -> true
            raw == null -> true
            else -> VlessImporter.isManagedConfig(raw)
        }
        val tag = endpoint?.tag?.takeIf { it.isNotBlank() }
            ?: endpoint?.host
            ?: profile.name.lowercase().replace(' ', '-')
        return ServerEntry(
            profileId = profile.id,
            displayName = profile.name,
            tag = tag,
            countryCode = CountryDetector.detect(profile.name, endpoint?.tag),
            host = endpoint?.host,
            port = endpoint?.port ?: 0,
            protocol = endpoint?.type,
            managed = managed,
            insecureTls = insecure,
        )
    }

    private data class Endpoint(val tag: String?, val host: String?, val port: Int, val type: String?)

    /** olcRTC's real endpoint is negotiated by WebRTC, so a localhost TCP probe is misleading. */
    private fun readOlcRtcEndpoint(file: File, hasSource: Boolean): Endpoint? = runCatching {
        if (!hasSource) return null
        val source = sidecarFile(file).readText().trim()
        if (!OlcRtcUri.isUri(source)) return null
        val olcRtc = OlcRtcUri.parse(source)
        Endpoint(tag = olcRtc.name, host = null, port = 0, type = "olcrtc")
    }.getOrNull()

    /**
     * Pulls the first real outbound out of the profile's already-parsed sing-box config.
     * Profiles that have never been materialised on disk yet simply yield null.
     */
    private fun readEndpoint(config: JSONObject?): Endpoint? {
        if (config == null) return null
        val outbounds = config.optJSONArray("outbounds")
        if (outbounds != null) {
            for (i in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(i) ?: continue
                val type = outbound.optString("type")
                if (type.isBlank() || type in NON_SERVER_TYPES) continue
                val host = outbound.optString("server").takeIf { it.isNotBlank() } ?: continue
                return Endpoint(
                    tag = outbound.optString("tag").takeIf { it.isNotBlank() },
                    host = host,
                    port = outbound.optInt("server_port"),
                    type = type,
                )
            }
        }
        // WireGuard/AmneziaWG endpoints (sing-box 1.13) live outside
        // outbounds; their peer carries the host and port.
        val endpoints = config.optJSONArray("endpoints") ?: return null
        for (i in 0 until endpoints.length()) {
            val endpoint = endpoints.optJSONObject(i) ?: continue
            val type = endpoint.optString("type")
            if (type != "wireguard") continue
            val peer = endpoint.optJSONArray("peers")?.optJSONObject(0) ?: continue
            val host = peer.optString("address").takeIf { it.isNotBlank() } ?: continue
            return Endpoint(
                tag = endpoint.optString("tag").takeIf { it.isNotBlank() },
                host = host,
                port = peer.optInt("port"),
                type = type,
            )
        }
        return null
    }

    /** TCP connect time in milliseconds, or null when the endpoint refuses/times out. */
    suspend fun probe(entry: ServerEntry, timeoutMs: Int = 3000): Int? {
        val status = BoxService.tunnelStatus
        if (status != null && status != Status.Stopped) return null
        val host = entry.host ?: return null
        if (entry.port <= 0) return null
        // The endpoint speaks UDP; a TCP handshake to its port measures
        // nothing and would show a healthy tunnel as unreachable.
        if (entry.protocol == "wireguard") return null
        return tcpConnectLatencyMs(host, entry.port, timeoutMs)
    }

    /**
     * Returns only tags that can honestly be tested by the current command RPC.
     *
     * URLTestOutbound resolves tags inside the already running sing-box instance. Tarn's
     * server rows are separate profile files, so tags belonging to inactive profiles do
     * not exist in that instance and must not be presented as full-test failures. Switching
     * and reloading every profile here would race DashboardViewModel service ownership.
     */
    fun fullTestTargets(
        entries: List<ServerEntry>,
        runningProfileId: Long,
    ): List<TarnFullTestTarget> = entries
        .asSequence()
        .filter { it.profileId == runningProfileId && it.tag.isNotBlank() }
        .map { TarnFullTestTarget(it.profileId, it.tag) }
        .toList()

    fun newFullTestSession(): TarnFullTestSession = TarnFullTestSession()
}
