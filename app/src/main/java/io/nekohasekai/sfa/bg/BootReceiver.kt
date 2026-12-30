package io.nekohasekai.sfa.bg

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import io.nekohasekai.sfa.database.Settings
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "BootReceiver"
    }

    @OptIn(DelicateCoroutinesApi::class)
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
            }

            else -> return
        }
        if (!Settings.startedByUser || !Settings.tarnBootAutostart) return
        // Start the foreground service synchronously while the broadcast still holds the
        // FGS-start allowlist. Launching it from an async coroutine after onReceive returns
        // lost that allowance and could be killed before the VPN came up. Nothing here is a
        // reason to skip the restore (unread crash reports used to gate it).
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, Settings.serviceClass()),
            )
        } catch (e: Exception) {
            Log.w(TAG, "boot autostart failed", e)
            return
        }
        GlobalScope.launch(Dispatchers.IO) {
            runCatching { CrashReportManager.refresh() }
                .onFailure { Log.w(TAG, "boot crash report refresh failed", it) }
        }
    }
}
