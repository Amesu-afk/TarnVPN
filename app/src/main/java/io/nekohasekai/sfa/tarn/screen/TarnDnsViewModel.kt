package io.nekohasekai.sfa.tarn.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.tarn.data.DnsOption
import io.nekohasekai.sfa.tarn.data.Latency
import io.nekohasekai.sfa.tarn.data.TarnDns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TarnDnsUiState(
    val options: List<DnsOption> = TarnDns.OPTIONS,
    val pings: Map<String, Latency> = emptyMap(),
)

/**
 * Measures the same TCP-connect latency the servers screen uses, but against each
 * resolver's DoH port — so the two numbers on screen mean the same thing and a user can
 * compare "how far is my server" against "how far is my DNS" directly.
 */
class TarnDnsViewModel : ViewModel() {
    private val _uiState = MutableStateFlow(TarnDnsUiState())
    val uiState: StateFlow<TarnDnsUiState> = _uiState.asStateFlow()

    init {
        probeAll()
    }

    fun probeAll() {
        val options = _uiState.value.options
        // byId() falls back to DEFAULT when no valid custom address is saved — the id
        // check is what tells "a real custom entry" apart from that fallback.
        val custom = TarnDns.byId(TarnDns.CUSTOM_ID).takeIf { it.id == TarnDns.CUSTOM_ID }
        val allOptions = options + listOfNotNull(custom)

        val status = BoxService.tunnelStatus
        if (status != null && status != Status.Stopped) {
            // Direct TCP probing is unavailable while the tunnel captures traffic. Show
            // "unavailable" instead of an endless "probing" spinner on every resolver.
            _uiState.update { it.copy(pings = allOptions.associate { o -> o.id to Latency.Unknown }) }
            return
        }

        val probing = allOptions.associate { o -> o.id to Latency.Probing }
        _uiState.update { it.copy(pings = probing) }

        allOptions.forEach { option ->
            viewModelScope.launch {
                val millis = TarnDns.probe(option)
                val latency = millis?.let { Latency.Ok(it) } ?: Latency.Unreachable
                _uiState.update { it.copy(pings = it.pings + (option.id to latency)) }
            }
        }
    }
}
