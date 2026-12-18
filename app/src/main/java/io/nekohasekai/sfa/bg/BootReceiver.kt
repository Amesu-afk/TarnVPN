package io.nekohasekai.sfa.bg

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.nekohasekai.sfa.database.Settings
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BootReceiver : BroadcastReceiver() {
    @OptIn(DelicateCoroutinesApi::class)
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
            }

            else -> return
        }
        GlobalScope.launch(Dispatchers.IO) {
            if (Settings.startedByUser && Settings.tarnBootAutostart) {
                CrashReportManager.refresh()
                // Unread crash reports are diagnostics, not a reason to stay unprotected: the
                // old gate here cleared startedByUser and skipped the restore, so one crash
                // left every later boot without a VPN until the user opened the app by hand.
                withContext(Dispatchers.Main) {
                    BoxService.start()
                }
            }
        }
    }
}
