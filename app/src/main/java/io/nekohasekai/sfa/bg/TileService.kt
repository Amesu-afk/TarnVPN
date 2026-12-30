package io.nekohasekai.sfa.bg

import android.app.KeyguardManager
import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import io.nekohasekai.sfa.constant.Status
import kotlinx.coroutines.Job

@RequiresApi(24)
class TileService :
    TileService(),
    ServiceConnection.Callback {
    private val connection = ServiceConnection(this, this)
    private var serviceStartJob: Job? = null
    private var listening = false

    override fun onServiceStatusChanged(status: Status) {
        // The callback can arrive after onStopListening(), when qsTile is already null. The
        // binding still has to be released or it keeps VpnService (and its NetworkAgent) alive.
        if (status == Status.Stopped) connection.disconnect()
        qsTile?.apply {
            state =
                when (status) {
                    // Transitional states count as active rather than unavailable: the system
                    // swallows clicks on an unavailable tile, and this tile is the fallback way
                    // to stop a service whose own UI has gone quiet.
                    Status.Started, Status.Starting, Status.Stopping -> Tile.STATE_ACTIVE
                    Status.Stopped -> Tile.STATE_INACTIVE
                }
            updateTile()
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        connection.connect()
    }

    override fun onStopListening() {
        listening = false
        serviceStartJob?.cancel()
        serviceStartJob = null
        connection.disconnect()
        super.onStopListening()
    }

    override fun onDestroy() {
        listening = false
        serviceStartJob?.cancel()
        serviceStartJob = null
        connection.disconnect()
        super.onDestroy()
    }

    override fun onClick() {
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguardManager.isKeyguardLocked) {
            unlockAndRun {
                toggleService()
            }
        } else {
            toggleService()
        }
    }

    private fun toggleService() {
        // After a Stopped callback the binding is released, so connection.status reads as
        // Stopped even when the service was started again from the app or the watchdog.
        // The process-wide mirror knows better and prevents a duplicate start.
        val status =
            connection.status.takeIf { it != Status.Stopped }
                ?: BoxService.tunnelStatus
                ?: connection.status
        when (status) {
            Status.Stopped -> {
                serviceStartJob?.cancel()
                serviceStartJob = BoxService.start(
                    onStarted = {
                        if (listening && !connection.isBound) connection.connect()
                    },
                )
            }
            // A transitional state stops too, so the tile stays a way out when the app's own
            // button is out of reach. The service treats a repeat as "force it".
            Status.Started, Status.Starting, Status.Stopping -> BoxService.stop()
        }
    }
}
