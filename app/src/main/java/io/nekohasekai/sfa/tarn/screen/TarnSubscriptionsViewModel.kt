package io.nekohasekai.sfa.tarn.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.tarn.data.SubscriptionView
import io.nekohasekai.sfa.tarn.data.TarnServerRepository
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.SubscriptionFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TarnSubscriptionRefreshNotice(
    val serverCount: Int,
    val rejectedCount: Int,
    val truncatedCount: Int = 0,
)

data class TarnSubscriptionsUiState(
    val subscriptions: List<SubscriptionView> = emptyList(),
    val loading: Boolean = false,
    /** Ids currently being re-fetched, so each row can show its own spinner. */
    val refreshing: Set<String> = emptySet(),
    /** Auto-update freshness floor, hours — [io.nekohasekai.sfa.database.Settings.tarnSubscriptionIntervalHours]. */
    val intervalHours: Int = 12,
    val error: String? = null,
    val notice: TarnSubscriptionRefreshNotice? = null,
)

class TarnSubscriptionsViewModel : ViewModel() {
    private val _uiState = MutableStateFlow(TarnSubscriptionsUiState())
    val uiState: StateFlow<TarnSubscriptionsUiState> = _uiState.asStateFlow()

    // Server counts come from the profiles table, so a delete/import elsewhere must re-read.
    private val profilesChanged: () -> Unit = { reload() }

    init {
        reload()
        ProfileManager.registerCallback(profilesChanged)
        observeForegroundAutoUpdate()
    }

    override fun onCleared() {
        ProfileManager.unregisterCallback(profilesChanged)
        super.onCleared()
    }

    /**
     * Drives auto-update off the app coming to the foreground rather than a background worker,
     * so nothing polls the network while the app is closed. The initial `true` the flow replays
     * on subscribe covers the app-open case; [TarnServerRepository.refreshDueSubscriptions] gates
     * each subscription on its own staleness, so a foreground return with nothing due is a no-op.
     * `isForeground` is a StateFlow, so it only re-emits on an actual background→foreground change.
     */
    private fun observeForegroundAutoUpdate() {
        viewModelScope.launch {
            AppLifecycleObserver.isForeground
                .filter { it }
                .collect { refreshDue() }
        }
    }

    /** Called after a foreground auto-refresh rewrote profiles, so a running service reloads. */
    var onAutoRefreshed: (suspend () -> Unit)? = null

    private fun refreshDue() {
        viewModelScope.launch {
            val refreshed = runCatching {
                TarnServerRepository.refreshDueSubscriptions { url ->
                    SubscriptionFetcher.fetch(url)
                }
            }.getOrDefault(0)
            if (refreshed > 0) {
                reload()
                // A rotated subscription link/key must reach the active tunnel too, not just
                // the server list: the manual refresh path already reloads the service.
                onAutoRefreshed?.invoke()
            }
        }
    }

    fun reload() {
        viewModelScope.launch {
            _uiState.update { it.copy(loading = true) }
            val subscriptions = runCatching { TarnServerRepository.loadSubscriptions() }
                .getOrDefault(emptyList())
            _uiState.update {
                it.copy(
                    subscriptions = subscriptions,
                    loading = false,
                    intervalHours = Settings.tarnSubscriptionIntervalHours,
                )
            }
        }
    }

    /** Persists the freshness floor and re-runs the due check against it immediately. */
    fun setIntervalHours(hours: Int) {
        Settings.tarnSubscriptionIntervalHours = hours
        _uiState.update { it.copy(intervalHours = Settings.tarnSubscriptionIntervalHours) }
        refreshDue()
    }

    /** Manual trigger for the foreground auto-update path, e.g. after changing the interval. */
    fun refreshDueNow() = refreshDue()

    fun refresh(id: String, onComplete: () -> Unit = {}) {
        if (_uiState.value.refreshing.contains(id)) return
        _uiState.update { it.copy(refreshing = it.refreshing + id) }
        viewModelScope.launch {
            val result = runCatching {
                TarnServerRepository.refreshSubscription(id) { url ->
                    SubscriptionFetcher.fetch(url)
                }
            }
            val outcome = result.getOrNull()
            _uiState.update {
                it.copy(
                    refreshing = it.refreshing - id,
                    // Several rows may refresh at once: a success must not erase another
                    // row's error/notice, and a new refresh must not hide the old one.
                    error = result.exceptionOrNull()?.let { error ->
                        SubscriptionFetcher.errorMessage(Application.application, error)
                    } ?: it.error,
                    notice = outcome?.takeIf { it.rejectedCount > 0 || it.truncatedCount > 0 }?.let {
                        TarnSubscriptionRefreshNotice(it.serverCount, it.rejectedCount, it.truncatedCount)
                    } ?: it.notice,
                )
            }
            // The profiles callback reloads counts on add/remove, but a no-change refresh still
            // bumps lastUpdated with no profile mutation, so pull the new timestamp in directly.
            reload()
            if (result.isSuccess) onComplete()
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            try {
                TarnServerRepository.deleteSubscription(id)
                reload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    fun setAutoUpdate(id: String, enabled: Boolean) {
        // Optimistic: flip the row now, persist underneath, then re-read the stored value so a
        // silently-ignored toggle (e.g. a SAF document can't be polled) snaps back to reality.
        _uiState.update { state ->
            state.copy(
                subscriptions = state.subscriptions.map { view ->
                    if (view.subscription.id == id) {
                        view.copy(subscription = view.subscription.copy(autoUpdate = enabled))
                    } else {
                        view
                    }
                },
            )
        }
        viewModelScope.launch {
            runCatching { TarnServerRepository.setSubscriptionAutoUpdate(id, enabled) }
                .onFailure { error ->
                    _uiState.update { it.copy(error = error.message ?: error.javaClass.simpleName) }
                }
            reload()
        }
    }

    fun dismissError() = _uiState.update { it.copy(error = null, notice = null) }
}
