package io.nekohasekai.sfa

import android.app.Application
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.sfa.bg.AppChangeReceiver
import io.nekohasekai.sfa.bg.ConfigRedaction
import io.nekohasekai.sfa.bg.CrashReportManager
import io.nekohasekai.sfa.bg.OOMReportManager
import io.nekohasekai.sfa.bg.UpdateProfileWork
import io.nekohasekai.sfa.bg.WatchdogWork
import io.nekohasekai.sfa.constant.Bugs
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.AppProxy
import io.nekohasekai.sfa.utils.HookModuleUpdateNotifier
import io.nekohasekai.sfa.utils.HookStatusClient
import io.nekohasekai.sfa.utils.PrivilegeSettingsClient
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import io.nekohasekai.sfa.Application as BoxApplication

class Application : Application() {
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        application = this
    }

    override fun onCreate() {
        super.onCreate()
        AppLifecycleObserver.register(this)

//        Seq.setContext(this)
        runCatching {
            Libbox.setLocale(Locale.getDefault().toLanguageTag())
        }.onFailure {
            Log.d("Application", "set locale: ${it.message}")
        }
        runCatching { HookStatusClient.register(this) }
            .onFailure { Log.w("Application", "hook status register failed", it) }
        runCatching { PrivilegeSettingsClient.register(this) }
            .onFailure { Log.w("Application", "privilege settings register failed", it) }

        val baseDir = filesDir
        baseDir.mkdirs()
        val workingDir = WorkingDirectory.resolve(baseDir)
        val tempDir = cacheDir
        tempDir.mkdirs()
        // Bring reports/logs/pending crash snapshots from the old external working directory
        // into app-private storage before any manager scans them. Symlinks are dropped, not
        // followed, so an older-platform storage writer cannot redirect the move.
        WorkingDirectory.migrateLegacyDirectory(getExternalFilesDir(null), workingDir)
        // A native crash can leave the latest raw snapshot outside a report directory.
        // CrashReportManager archives it with redaction before deleting the original.
        CrashReportManager.install(workingDir, baseDir)
        OOMReportManager.install(workingDir)
        // Native crash/OOM snapshots are written before any UI opens. Sanitize the report
        // directories off the main thread once the process is up; report readers also redact
        // defensively before exposing content.
        val crashReportsDir = File(workingDir, CrashReportManager.CRASH_REPORTS_DIR_NAME)
        val oomReportsDir = File(workingDir, OOMReportManager.OOM_REPORTS_DIR_NAME)
        // Must run before any CommandServer or checkConfig can be reached from Always-on,
        // BOOT_COMPLETED, a tile tap or a stale sticky restart — they do not wait for a
        // background initializer. Setup only stores process-global paths and redirects stderr.
        runCatching {
            setupLibbox(baseDir, workingDir, tempDir)
        }.onFailure {
            Log.e("Application", "libbox setup failed", it)
        }
        // An OOM kill before the next start leaves the recorder's draft in oom_draft; promote
        // it into oom_reports before any UI can scan reports, or it stays invisible forever.
        runCatching { Libbox.promoteOOMDraft() }
            .onFailure { Log.w("Application", "oom draft promote failed", it) }

        val exceptionHandler = CoroutineExceptionHandler { _, e ->
            Log.w("Application", "startup task failed", e)
        }
        @Suppress("OPT_IN_USAGE")
        GlobalScope.launch(Dispatchers.IO + exceptionHandler) {
            runCatching { ConfigRedaction.redactReports(crashReportsDir) }
                .onFailure { Log.w("Application", "crash report redaction failed", it) }
            runCatching { ConfigRedaction.redactReports(oomReportsDir) }
                .onFailure { Log.w("Application", "oom report redaction failed", it) }
            runCatching { AppProxy.ensure() }.onFailure { Log.w("Application", "app proxy init failed", it) }
            runCatching { UpdateProfileWork.reconfigureUpdater() }.onFailure { Log.w("Application", "profile updater init failed", it) }
            runCatching { WatchdogWork.reconfigure() }.onFailure { Log.w("Application", "watchdog init failed", it) }
            runCatching { HookModuleUpdateNotifier.sync(this@Application) }.onFailure { Log.w("Application", "hook notifier init failed", it) }
        }

        if (Vendor.isPerAppProxyAvailable()) {
            ContextCompat.registerReceiver(
                this,
                AppChangeReceiver(),
                IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addDataScheme("package")
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    fun reloadSetupOptions() {
        val baseDir = filesDir
        val workingDir = WorkingDirectory.resolve(baseDir)
        val tempDir = cacheDir
        Libbox.reloadSetupOptions(createSetupOptions(baseDir, workingDir, tempDir))
    }

    private fun setupLibbox(baseDir: File, workingDir: File, tempDir: File) {
        Libbox.setup(createSetupOptions(baseDir, workingDir, tempDir))
    }

    private fun createSetupOptions(baseDir: File, workingDir: File, tempDir: File): SetupOptions = SetupOptions().also {
        it.basePath = baseDir.path
        it.workingPath = workingDir.path
        it.tempPath = tempDir.path
        it.fixAndroidStack = Bugs.fixAndroidStack
        it.logMaxLines = 3000
        it.debug = BuildConfig.DEBUG
        it.crashReportSource = "Application"
        it.oomKillerEnabled = Settings.oomKillerEnabled
        it.oomKillerDisabled = Settings.oomKillerDisabled
        it.oomMemoryLimit = Settings.oomMemoryLimitMB.toLong() * 1024L * 1024L
    }

    companion object {
        lateinit var application: BoxApplication
        val notification by lazy { application.getSystemService<NotificationManager>()!! }
        val connectivity by lazy { application.getSystemService<ConnectivityManager>()!! }
        val packageManager by lazy { application.packageManager }
        val powerManager by lazy { application.getSystemService<PowerManager>()!! }
        val notificationManager by lazy { application.getSystemService<NotificationManager>()!! }
        val wifiManager by lazy { application.getSystemService<WifiManager>()!! }
        val clipboard by lazy { application.getSystemService<ClipboardManager>()!! }
    }
}
