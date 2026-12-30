package io.nekohasekai.sfa.tarn.screen

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.nekohasekai.mobile.Mobile
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.tarn.data.Latency
import io.nekohasekai.sfa.tarn.data.ServerEntry
import io.nekohasekai.sfa.tarn.data.TarnFullTestResult
import io.nekohasekai.sfa.tarn.data.TarnFullTestSession
import io.nekohasekai.sfa.tarn.data.TarnServerRepository
import io.nekohasekai.sfa.tarn.data.regionalFlag
import io.nekohasekai.sfa.utils.SubscriptionFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** One country chip: its code, flag, and how many loaded servers carry it. */
data class TarnCountryOption(val code: String, val flag: String, val count: Int)

/** Successful-but-partial subscription imports stay visible instead of looking like a clean run. */
data class TarnImportNotice(val serverCount: Int, val rejectedCount: Int, val truncatedCount: Int = 0)

data class TarnServersUiState(
    val servers: List<ServerEntry> = emptyList(),
    val latencies: Map<Long, Latency> = emptyMap(),
    val favourites: Set<Long> = emptySet(),
    val query: String = "",
    val recommendedOnly: Boolean = true,
    /** ISO code the country chip row has narrowed to, or null for "all countries". */
    val countryFilter: String? = null,
    val loading: Boolean = false,
    val importing: Boolean = false,
    val importError: String? = null,
    val importNotice: TarnImportNotice? = null,
    val fullTests: Map<Long, TarnFullTestResult> = emptyMap(),
    val fullTestRunning: Boolean = false,
    val fullTestNotice: String? = null,
    val suggestedTcpFailoverProfileId: Long? = null,
) {
    private val countryOptionsCache = lazy {
        servers
            .mapNotNull { it.countryCode }
            .groupingBy { it }
            .eachCount()
            .map { (code, count) -> TarnCountryOption(code, regionalFlag(code), count) }
            .sortedWith(compareByDescending<TarnCountryOption> { it.count }.thenBy { it.code })
    }

    /**
     * The countries present across all loaded servers, most-populated first, for the chip row.
     * Independent of the search box and the recommended toggle so the chips don't shuffle as the
     * user types or stars a server. Computed once per immutable state snapshot.
     */
    val countryOptions: List<TarnCountryOption>
        get() = countryOptionsCache.value

    private val visibleServersCache = lazy {
        val trimmed = query.trim()
        val matched = servers.filter { server ->
            trimmed.isEmpty() ||
                server.displayName.contains(trimmed, ignoreCase = true) ||
                server.tag.contains(trimmed, ignoreCase = true)
        }
        val scoped = when {
            // A chosen country shows every server there, sorted by speed — the recommended
            // shortlist would otherwise hide the slower ones the user is trying to browse.
            // During a search the chip row is hidden, so the filter must not keep narrowing
            // results out of sight.
            countryFilter != null && trimmed.isEmpty() -> matched.filter { it.countryCode == countryFilter }
            // "Recommended" means starred or known-reachable. While probes are still in
            // flight that set can be empty, so fall back to everything rather than
            // flashing an empty screen at the user.
            recommendedOnly && trimmed.isEmpty() -> {
                val shortlist = matched.filter {
                    favourites.contains(it.profileId) || latencyOf(it) != null
                }
                shortlist.ifEmpty { matched }
            }
            else -> matched
        }
        // Starred first, then quickest, then unmeasured, then alphabetical.
        scoped.sortedWith(
            compareByDescending<ServerEntry> { favourites.contains(it.profileId) }
                .thenBy { latencyOf(it) ?: Int.MAX_VALUE }
                .thenBy { it.displayName },
        )
    }

    /** Rows after the tab, the country chip, the search box and the sort have all had their say. */
    val visibleServers: List<ServerEntry>
        get() = visibleServersCache.value

    private val fastestReachableCache = lazy {
        servers.filter { latencyOf(it) != null }.minByOrNull { latencyOf(it)!! }
    }

    /** The reachable server with the lowest measured ping, or null while nothing is known yet. */
    val fastestReachable: ServerEntry?
        get() = fastestReachableCache.value

    val suggestedTcpFailover: ServerEntry?
        get() = suggestedTcpFailoverProfileId?.let { id -> servers.firstOrNull { it.profileId == id } }

    private fun latencyOf(server: ServerEntry): Int? = (latencies[server.profileId] as? Latency.Ok)?.millis
}

class TarnServersViewModel : ViewModel() {
    private val _uiState = MutableStateFlow(TarnServersUiState())
    val uiState: StateFlow<TarnServersUiState> = _uiState.asStateFlow()

    private val profilesChanged: () -> Unit = { refresh() }
    private var probeJob: Job? = null
    private var screenVisible = false
    private var lastProbedSignature: String? = null
    private var fullTestJob: Job? = null
    private var fullTestSession: TarnFullTestSession? = null
    private var fullTestGeneration = 0L

    init {
        _uiState.update { it.copy(favourites = readFavourites()) }
        // Do not ping every server while the app is still on the dashboard: the server list is
        // what needs the numbers, and the first frame stays free of background network work.
        refresh(probe = false)
        ProfileManager.registerCallback(profilesChanged)
    }

    override fun onCleared() {
        probeJob?.cancel()
        fullTestGeneration++
        fullTestJob?.cancel()
        fullTestSession?.let { session -> CoroutineScope(Dispatchers.IO).launch { session.cancel() } }
        fullTestJob = null
        fullTestSession = null
        ProfileManager.unregisterCallback(profilesChanged)
        super.onCleared()
    }

    /** Called from the servers route lifecycle; starts probing only once the list is visible. */
    fun setScreenVisible(visible: Boolean) {
        screenVisible = visible
        if (visible) probeAll()
    }

    /** Re-measure after the tunnel comes up or goes down, but only while the list is on screen. */
    fun onServiceStatusChanged() {
        if (screenVisible) probeAll(force = true)
    }

    fun refresh(probe: Boolean = true) {
        viewModelScope.launch {
            _uiState.update { it.copy(loading = true) }
            val servers = runCatching { TarnServerRepository.load() }.getOrDefault(emptyList())
            _uiState.update { state ->
                state.copy(
                    servers = servers,
                    loading = false,
                    // Drop readings for profiles that no longer exist. A refresh may also
                    // rewrite a profile in place (same id, new endpoint), so stale failover
                    // suggestions must never survive it.
                    latencies = state.latencies.filterKeys { id -> servers.any { it.profileId == id } },
                    // Keep completed full-test results for profiles that still exist; an
                    // unrelated subscription import or auto-update callback used to wipe the
                    // result the user was reading. Removed profiles are dropped.
                    fullTests = state.fullTests.filterKeys { id -> servers.any { it.profileId == id } },
                    suggestedTcpFailoverProfileId = null,
                    // Clear a country filter whose last server just went away, or it would show
                    // an empty list with no obvious way back.
                    countryFilter = state.countryFilter
                        ?.takeIf { code -> servers.any { it.countryCode == code } },
                )
            }
            if (probe && screenVisible) probeAll()
        }
    }

    /**
     * Probes up to 12 servers at once and publishes the results together to keep sorting stable.
     *
     * A new probe supersedes any still in flight: without that, a slow reading from an earlier
     * call could land after a fresh one and overwrite it with a stale value. Cancelling the
     * parent job cancels the per-server children, so a superseded probe never reaches its
     * `_uiState.update` — the blocking connect it left in the IO pool just has its result dropped
     * at the `withContext` boundary.
     */
    fun probeAll(force: Boolean = false) {
        val status = BoxService.tunnelStatus
        if (status != null && status != Status.Stopped) {
            // Probing needs a direct TCP handshake. Cancel whatever is still in flight and
            // turn unfinished rows into "unknown" instead of publishing a false "unreachable"
            // for every server that had not answered yet.
            probeJob?.cancel()
            probeJob = null
            lastProbedSignature = null
            _uiState.update { state ->
                state.copy(
                    latencies = state.latencies.mapValues { (_, latency) ->
                        if (latency == Latency.Probing) Latency.Unknown else latency
                    },
                )
            }
            return
        }
        val servers = _uiState.value.servers
        if (servers.isEmpty()) {
            probeJob?.cancel()
            probeJob = null
            lastProbedSignature = null
            return
        }
        val signature = servers.joinToString("\n") { "${it.profileId}|${it.host}|${it.port}|${it.protocol}" }
        val state = _uiState.value
        val allMeasured = servers.all { server ->
            val latency = state.latencies[server.profileId]
            latency != null && latency != Latency.Probing
        }
        // Re-entering the screen with the exact same endpoints must reuse the finished
        // numbers; a changed endpoint or new profile changes the signature and probes again.
        if (!force && signature == lastProbedSignature && (probeJob?.isActive == true || allMeasured)) return
        probeJob?.cancel()
        _uiState.update { current ->
            current.copy(
                latencies = servers.associate {
                    it.profileId to if (it.protocol == "olcrtc" || it.protocol == "wireguard") {
                        Latency.Unknown
                    } else {
                        Latency.Probing
                    }
                },
            )
        }
        lastProbedSignature = signature
        probeJob = viewModelScope.launch {
            val semaphore = Semaphore(12)
            val results = servers.filter { it.protocol != "olcrtc" && it.protocol != "wireguard" }.map { server ->
                async {
                    semaphore.withPermit {
                        val millis = TarnServerRepository.probe(server)
                        server.profileId to (millis?.let { Latency.Ok(it) } ?: Latency.Unreachable)
                    }
                }
            }.awaitAll().toMap()
            _uiState.update { it.copy(latencies = it.latencies + results) }
        }
    }

    /** Shows only the selected, connected olcRTC carrier's real control-stream RTT. */
    fun updateOlcRtcLatency(profileId: Long, connected: Boolean) {
        if (_uiState.value.servers.none { it.profileId == profileId && it.protocol == "olcrtc" }) return
        val rtt = if (connected) Mobile.getControlRTTMillis() else -1
        val latency = when {
            !connected -> Latency.Unknown
            rtt < 0 -> Latency.Probing
            else -> Latency.Ok(rtt.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
        _uiState.update { it.copy(latencies = it.latencies + (profileId to latency)) }
    }

    /**
     * Imports a pasted share link, WireGuard/AmneziaWG .conf or vpn:// config, or
     * subscription URL. Each server in it becomes its
     * own profile (see [TarnServerRepository.import]), and [refresh] via the
     * [ProfileManager] callback picks the new rows up and probes them the moment they land.
     */
    fun importServers(input: String, onComplete: () -> Unit = {}) {
        _uiState.update { it.copy(importing = true, importError = null, importNotice = null) }
        viewModelScope.launch {
            val result = runCatching {
                TarnServerRepository.import(input) { url ->
                    SubscriptionFetcher.fetch(url)
                }
            }
            applyImportOutcome(result, onComplete)
        }
    }

    /**
     * Imports a config file picked through the system file picker: a share-link list
     * (plain or base64), a WireGuard/AmneziaWG .conf, or a subscription dump saved from
     * somewhere else. The content is read once here and handed to the same import
     * pipeline as [importServers]; the size cap matches [VlessImporter] so an absurdly
     * large file fails with a clear message instead of an OOM.
     */

    /**
     * Imports a picked config file as a subscription group (see [TarnServerRepository
     * .importFile]): the servers screen then offers "delete" for the whole group on the
     * subscriptions screen, and re-picking the same document refreshes it in place.
     */
    fun importFile(uri: Uri, onComplete: () -> Unit = {}) {
        _uiState.update { it.copy(importing = true, importError = null, importNotice = null) }
        viewModelScope.launch {
            val read = runCatching {
                withContext(Dispatchers.IO) {
                    // Keep the read grant for later manual refreshes of the same document.
                    runCatching {
                        Application.application.contentResolver.takePersistableUriPermission(
                            uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                    TarnServerRepository.readDocumentText(Application.application.contentResolver, uri)
                }
            }
            if (read.isFailure) {
                releaseDocumentPermission(uri)
                _uiState.update {
                    it.copy(
                        importing = false,
                        importError = Application.application.getString(R.string.tarn_servers_file_unreadable),
                    )
                }
                return@launch
            }
            val text = read.getOrThrow()
            val result = runCatching {
                val name = withContext(Dispatchers.IO) {
                    TarnServerRepository.documentName(Application.application.contentResolver, uri)
                }
                TarnServerRepository.importFile(uri, name, { url -> SubscriptionFetcher.fetch(url) }) { text }
            }
            if (result.isFailure) releaseDocumentPermission(uri)
            applyImportOutcome(result, onComplete)
        }
    }

    private fun releaseDocumentPermission(uri: Uri) {
        runCatching {
            Application.application.contentResolver.releasePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
    }

    private fun applyImportOutcome(result: Result<TarnServerRepository.ImportOutcome>, onComplete: () -> Unit = {}) {
        val outcome = result.getOrNull()
        _uiState.update {
            it.copy(
                importing = false,
                importError = result.exceptionOrNull()?.let { error ->
                    SubscriptionFetcher.errorMessage(Application.application, error)
                },
                importNotice = outcome?.takeIf { it.rejectedCount > 0 || it.truncatedCount > 0 }?.let {
                    TarnImportNotice(it.serverCount, it.rejectedCount, it.truncatedCount)
                },
            )
        }
        if (result.isSuccess) onComplete()
    }

    fun dismissImportError() = _uiState.update { it.copy(importError = null, importNotice = null) }

    /**
     * Deletes a server profile and the files behind it. [ProfileManager] fires its change
     * callback on delete, which [refresh] is subscribed to, so the row disappears on its own.
     */
    fun deleteServer(profileId: Long) {
        viewModelScope.launch {
            try {
                TarnServerRepository.delete(profileId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(importError = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    /**
     * Runs a real proxied HTTPS request for the selected profile that is already loaded by
     * the service. Other profile rows keep their independent TCP readings: the command RPC
     * cannot see their outbound tags until those profiles are selected and reloaded.
     */
    fun runFullTest(runningProfileId: Long, serviceStarted: Boolean) {
        if (fullTestJob?.isActive == true) return
        if (!serviceStarted) {
            _uiState.update {
                it.copy(
                    fullTestNotice = null,
                    suggestedTcpFailoverProfileId = null,
                )
            }
            return
        }

        val targets = TarnServerRepository.fullTestTargets(_uiState.value.servers, runningProfileId)
        if (targets.isEmpty()) {
            _uiState.update {
                it.copy(
                    fullTestNotice = null,
                    suggestedTcpFailoverProfileId = null,
                )
            }
            return
        }

        val session = TarnServerRepository.newFullTestSession()
        val generation = ++fullTestGeneration
        fullTestSession = session
        _uiState.update { state ->
            state.copy(
                fullTests = targets.associate { it.profileId to TarnFullTestResult.Testing },
                fullTestRunning = true,
                fullTestNotice = null,
                suggestedTcpFailoverProfileId = null,
            )
        }

        val testUrl = Settings.tarnTestUrl
        val timeoutMs = Settings.tarnTestTimeoutSeconds * 1_000
        val attempts = Settings.tarnTestRetries
        fullTestJob = viewModelScope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    session.run(targets, testUrl, timeoutMs, attempts)
                }
                if (generation != fullTestGeneration) return@launch

                val currentPassed = results[runningProfileId] is TarnFullTestResult.Success
                val suggestion = if (!currentPassed && Settings.tarnAutoFailover) {
                    fastestTcpFallback(excludingProfileId = runningProfileId)
                } else {
                    null
                }
                _uiState.update {
                    it.copy(
                        fullTests = results,
                        fullTestRunning = false,
                        fullTestNotice = null,
                        suggestedTcpFailoverProfileId = suggestion?.profileId,
                    )
                }
            } catch (exception: CancellationException) {
                // cancelFullTest owns the visible terminal state and increments generation.
                throw exception
            } catch (exception: Exception) {
                if (generation != fullTestGeneration) return@launch
                val message = exception.message?.lineSequence()?.firstOrNull()?.take(240)
                    ?: exception.javaClass.simpleName
                _uiState.update {
                    it.copy(
                        fullTests = targets.associate { target ->
                            target.profileId to TarnFullTestResult.Failed(message, attempts)
                        },
                        fullTestRunning = false,
                        fullTestNotice = null,
                        suggestedTcpFailoverProfileId = if (Settings.tarnAutoFailover) {
                            fastestTcpFallback(excludingProfileId = runningProfileId)?.profileId
                        } else {
                            null
                        },
                    )
                }
            } finally {
                if (generation == fullTestGeneration) {
                    fullTestSession = null
                    fullTestJob = null
                    _uiState.update { it.copy(fullTestRunning = false) }
                }
            }
        }
    }

    fun cancelFullTest() {
        val job = fullTestJob
        if (job?.isActive != true) return
        val session = fullTestSession
        fullTestGeneration++
        fullTestJob = null
        fullTestSession = null
        job.cancel()
        _uiState.update { state ->
            state.copy(
                fullTests = state.fullTests.mapValues { (_, result) ->
                    if (result is TarnFullTestResult.Testing) TarnFullTestResult.Cancelled else result
                },
                fullTestRunning = false,
                fullTestNotice = null,
                suggestedTcpFailoverProfileId = null,
            )
        }
        // Coroutine cancellation alone cannot interrupt a synchronous gomobile call.
        viewModelScope.launch(Dispatchers.IO) { session?.cancel() }
    }

    fun clearFullTest() {
        if (fullTestJob?.isActive == true) {
            val session = fullTestSession
            fullTestGeneration++
            fullTestJob?.cancel()
            fullTestJob = null
            fullTestSession = null
            viewModelScope.launch(Dispatchers.IO) { session?.cancel() }
        }
        _uiState.update {
            it.copy(
                fullTests = emptyMap(),
                fullTestRunning = false,
                fullTestNotice = null,
                suggestedTcpFailoverProfileId = null,
            )
        }
    }

    fun setQuery(value: String) = _uiState.update { it.copy(query = value) }

    fun setRecommendedOnly(value: Boolean) = _uiState.update { it.copy(recommendedOnly = value) }

    /** Toggles the country chip: tapping the active one clears it back to "all countries". */
    fun setCountryFilter(code: String?) = _uiState.update {
        it.copy(countryFilter = if (it.countryFilter == code) null else code)
    }

    fun toggleFavourite(profileId: Long) {
        val current = _uiState.value.favourites
        val updated = if (current.contains(profileId)) current - profileId else current + profileId
        _uiState.update { it.copy(favourites = updated) }
        Settings.tarnFavouriteProfiles = updated.map(Long::toString).toSet()
    }

    private fun readFavourites(): Set<Long> = Settings.tarnFavouriteProfiles.mapNotNull(String::toLongOrNull).toSet()

    /** TCP-only suggestion; it is never applied automatically as a successful full test. */
    private fun fastestTcpFallback(excludingProfileId: Long): ServerEntry? = _uiState.value.servers
        .asSequence()
        .filter { it.profileId != excludingProfileId }
        .mapNotNull { server ->
            val millis = (_uiState.value.latencies[server.profileId] as? Latency.Ok)?.millis
            millis?.let { server to it }
        }
        .minByOrNull { (_, millis) -> millis }
        ?.first
}
