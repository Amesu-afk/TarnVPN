package io.nekohasekai.sfa.bg

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import go.Seq
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.MainActivity
import io.nekohasekai.sfa.constant.Action
import io.nekohasekai.sfa.constant.Alert
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.AppProxy
import io.nekohasekai.sfa.utils.ClientConfigSanitizer
import io.nekohasekai.sfa.utils.RuDirectDomainUpdater
import io.nekohasekai.sfa.utils.VlessImporter
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class BoxService(private val service: Service, private val platformInterface: PlatformInterface) : CommandServerHandler {
    companion object {
        private const val PROFILE_UPDATE_INTERVAL = 15L * 60 * 1000 // 15 minutes in milliseconds
        private const val TAG = "BoxService"

        /**
         * How long a stop waits for the orderly shutdown before forcing the service into
         * [Status.Stopped] anyway. Long enough for a healthy close (which is well under a
         * second) plus a slow one, short enough that a user who pressed disconnect is not left
         * staring at a dead button.
         */
        private const val STOP_GRACE_PERIOD_MS = 5_000L

        private const val OLCRTC_WATCHDOG_INTERVAL_MS = 3_000L
        private const val OLCRTC_RETRY_MIN_MS = 5_000L
        private const val OLCRTC_RETRY_MAX_MS = 60_000L

        /**
         * 1 — browser auto-add first shipped with the flag consumed before its guards; 2 —
         * one-shot repair run for installs that lost that flag without ever adding a browser.
         */
        private const val BROWSER_MIGRATION_VERSION = 2

        private val tunnelStatusLock = Any()
        private var tunnelStatusOwner: Any? = null
        private val tunnelStatusListeners = CopyOnWriteArrayList<(Status?) -> Unit>()

        /** Process-local observers (the Activity) so external starts update a live UI. */
        fun addTunnelStatusListener(listener: (Status?) -> Unit) {
            tunnelStatusListeners.add(listener)
        }

        fun removeTunnelStatusListener(listener: (Status?) -> Unit) {
            tunnelStatusListeners.remove(listener)
        }

        private fun publishTunnelStatus(status: Status?) {
            tunnelStatusListeners.toList().forEach { listener ->
                runCatching { listener(status) }
            }
        }

        // Network monitor and olcRTC are process-global even though each Android Service
        // instance owns a BoxService. Serialize their start/stop across service replacement,
        // and let only the latest started instance tear them down.
        private val runtimeResourcesMutex = Mutex()

        @Volatile
        private var runtimeResourcesOwner: Any? = null

        @OptIn(DelicateCoroutinesApi::class)
        fun start(onStarted: (() -> Unit)? = null, onFailed: (() -> Unit)? = null): Job = GlobalScope.launch(Dispatchers.Main) {
            // A live service already owns this process; avoid a 15-second network-barrier
            // wait (and a duplicate start) when the tile/watchdog/UI asks while it is up.
            val current = tunnelStatus
            if (current == Status.Starting || current == Status.Started) {
                onStarted?.invoke()
                return@launch
            }
            // The barrier polls ConnectivityManager for up to 15 s but touches no UI, so run
            // it on IO instead of dispatching binder calls from the main thread every 100 ms.
            val barrierPassed = withContext(Dispatchers.IO) { VpnNetworkBarrier.awaitNoVpn() }
            if (!barrierPassed) {
                onFailed?.invoke()
                return@launch
            }
            ensureActive()
            try {
                startNow()
            } catch (e: Exception) {
                // Android 12+ rejects a foreground-service start from a background caller
                // (ForegroundServiceStartNotAllowedException); report it instead of letting it
                // escape this coroutine as an uncaught crash.
                Log.w(TAG, "start foreground service failed", e)
                onFailed?.invoke()
                return@launch
            }
            ensureActive()
            onStarted?.invoke()
        }

        private suspend fun startNow() {
            val intent =
                withContext(Dispatchers.IO) {
                    Intent(Application.application, Settings.serviceClass())
                }
            ContextCompat.startForegroundService(Application.application, intent)
        }

        fun stop() {
            Application.application.sendBroadcast(
                Intent(Action.SERVICE_CLOSE).setPackage(
                    Application.application.packageName,
                ),
            )
        }

        /**
         * Latest status any live service instance has reported, or null when no service
         * instance is alive in this process. The watchdog task may run in the same process
         * (its normal schedule) or in a fresh one after a crash took the old process down;
         * this mirror is what lets it tell a live tunnel from a dead one in either case.
         */
        @Volatile
        var tunnelStatus: Status? = null
            private set
    }

    private val tunDescriptors = TunDescriptorStore()

    private val status = MutableLiveData(Status.Stopped)
    private val binder = ServiceBinder(status)
    private val notification = ServiceNotification(status, service)
    private val olcRtcRuntime = OlcRtcRuntimeController(service)

    @Volatile
    private var commandServer: CommandServer? = null
    private val commandServerLifecycleLock = Any()
    private val serviceReloadMutex = Mutex()

    // Gomobile wrappers may share value equality; only the exact Java instance owns this close.
    private val closedServers = Collections.newSetFromMap(IdentityHashMap<CommandServer, Boolean>())

    // Watchdog coordination: every status change is published to the companion mirror so a
    // WorkManager task in this or a fresh process can distinguish "tunnel up" from "process
    // died". The observer must be attached on the main thread — BoxService is constructed
    // inside Service.onCreate — and is detached in onDestroy so a replaced instance cannot
    // keep publishing through a reference the system dropped.
    private val tunnelStatusOwnerToken = Any()
    private val tunnelStatusObserver =
        Observer<Status> {
            synchronized(tunnelStatusLock) {
                tunnelStatusOwner = tunnelStatusOwnerToken
                tunnelStatus = it
            }
            publishTunnelStatus(it)
        }

    private fun clearTunnelStatus() {
        val cleared = synchronized(tunnelStatusLock) {
            if (tunnelStatusOwner === tunnelStatusOwnerToken) {
                tunnelStatusOwner = null
                tunnelStatus = null
                true
            } else {
                false
            }
        }
        if (cleared) publishTunnelStatus(null)
    }

    init {
        status.observeForever(tunnelStatusObserver)
    }

    // Reap stale transports without rebuilding the VPN interface. Screen and idle
    // events also cover a lost NAT mapping on an unchanged default Wi-Fi network.
    private val recoveryListenerKey = Any()
    private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var destroyed = false

    @Volatile
    private var shuttingDown = false

    @Volatile
    private var cleanupJob: Job? = null
    private var pendingStartIntent: Intent? = null
    private var pendingStartToken = 0L
    private var startRequestToken = 0L

    private val lifecycleGeneration = AtomicLong(0L)
    private val lifecycleLock = Any()

    private fun isCurrentGeneration(generation: Long): Boolean = lifecycleGeneration.get() == generation && !destroyed && !shuttingDown

    private fun queueStart(intent: Intent): Int = synchronized(lifecycleLock) {
        pendingStartIntent = intent
        pendingStartToken = ++startRequestToken
        Service.START_STICKY
    }

    private fun cancelPendingStart() {
        synchronized(lifecycleLock) {
            pendingStartIntent = null
            startRequestToken++
        }
    }

    private fun claimShutdown(generation: Long): Long? = synchronized(lifecycleLock) {
        if (!isCurrentGeneration(generation)) return@synchronized null
        lifecycleGeneration.incrementAndGet().also { shuttingDown = true }
    }

    private fun closeServer(server: CommandServer) {
        val serverId = System.identityHashCode(server)
        val firstClose = synchronized(closedServers) { closedServers.add(server) }
        Log.i(TAG, "closeServer server=$serverId firstClose=$firstClose generation=${lifecycleGeneration.get()}")
        if (!firstClose) return
        synchronized(commandServerLifecycleLock) {
            closeService(server)
            runCatching { server.close() }
        }
        synchronized(lifecycleLock) {
            if (commandServer === server) commandServer = null
        }
        Log.i(TAG, "closeServer completed server=$serverId generation=${lifecycleGeneration.get()}")
    }

    private fun releaseStaleServer(server: CommandServer) {
        closeServer(server)
        closeFileDescriptor()
    }

    fun setFileDescriptor(pfd: ParcelFileDescriptor): Int = synchronized(lifecycleLock) {
        Log.i(TAG, "setFileDescriptor fd=${pfd.fd} generation=${lifecycleGeneration.get()} shuttingDown=$shuttingDown destroyed=$destroyed")
        if (destroyed || shuttingDown) {
            runCatching { pfd.close() }
            error("android: stale tun file descriptor")
        }
        tunDescriptors.install(pfd)
    }

    private fun closeTunAnchor() {
        val descriptor = synchronized(lifecycleLock) { tunDescriptors.anchor }
        Log.i(TAG, "closeTunAnchor descriptor=${descriptor?.let { System.identityHashCode(it) }} generation=${lifecycleGeneration.get()} shuttingDown=$shuttingDown destroyed=$destroyed")
        synchronized(lifecycleLock) { tunDescriptors.closeAnchor() }
    }

    private fun closeFileDescriptor() {
        val descriptor = synchronized(lifecycleLock) { tunDescriptors.handoff }
        Log.i(TAG, "closeFileDescriptor descriptor=${descriptor?.let { System.identityHashCode(it) }} generation=${lifecycleGeneration.get()} shuttingDown=$shuttingDown destroyed=$destroyed")
        synchronized(lifecycleLock) { tunDescriptors.close() }
    }

    // Reset on every start: a bound client (the activity binds with BIND_AUTO_CREATE) keeps
    // the Service object alive across stopSelf(), so the same BoxService instance serves the
    // next connection, and a leftover flag would turn its first stop into a forced one.
    @Volatile
    private var stopRequested = false
    private var recoveryListenerRegistered = false
    private var recoveryListenerInitialized = false
    private var recoveryNetwork: Network? = null
    private val wakeRecoveryPolicy = WakeRecoveryPolicy()
    private val networkRecovery = NetworkRecoveryScheduler(recoveryScope, SystemClock::elapsedRealtime) { reason ->
        recoverNetwork(reason)
    }

    @Volatile
    private var olcRtcWatchdogJob: Job? = null

    private var receiverRegistered = false
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Action.SERVICE_CLOSE -> {
                        stopService()
                    }

                    Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON,
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED,
                    PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED,
                    -> {
                        serviceUpdateIdleMode()
                    }
                }
            }
        }

    private fun startCommandServer(generation: Long): CommandServer? = synchronized(commandServerLifecycleLock) {
        if (!isCurrentGeneration(generation)) return@synchronized null
        val server = CommandServer(this, platformInterface)
        try {
            server.start()
        } catch (e: Exception) {
            runCatching { server.close() }
            throw e
        }
        val published = synchronized(lifecycleLock) {
            if (isCurrentGeneration(generation)) {
                commandServer = server
                true
            } else {
                false
            }
        }
        if (published) {
            Log.i(TAG, "startCommandServer published server=${System.identityHashCode(server)} generation=$generation")
            server
        } else {
            runCatching { closeService(server) }
            runCatching { server.close() }
            null
        }
    }

    private var lastProfileName = ""

    /**
     * Browsers that do not necessarily answer a generic ACTION_VIEW query (or are installed
     * but not the current default). Kept explicit on top of the intent query so a browser the
     * user opens by its own icon is still covered.
     */
    private val BROWSER_PACKAGES = listOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "com.yandex.browser",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.sec.android.app.sbrowser",
        "com.duckduckgo.mobile.android",
        "com.vivaldi.browser",
        "com.kiwibrowser.browser",
    )

    private fun installedBrowserPackages(): Set<String> {
        val packages = linkedSetOf<String>()
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/"))
            Application.application.packageManager
                .queryIntentActivities(intent, PackageManager.MATCH_ALL)
                .forEach { info ->
                    val packageName = info.activityInfo?.packageName ?: return@forEach
                    if (packageName != Application.application.packageName) {
                        packages += packageName
                    }
                }
        }
        for (packageName in BROWSER_PACKAGES) {
            runCatching {
                Application.application.packageManager.getApplicationInfo(packageName, 0)
                packages += packageName
            }
        }
        return packages
    }

    /**
     * Include mode is the one setting that can make the VPN look connected while every web
     * page bypasses it: only the selected packages are captured, and a list of Telegram and
     * YouTube has no browser in it. Add the installed browsers once, then leave the list
     * alone so a deliberate removal stays removed.
     *
     * The version marker exists because the first release of this migration could spend its
     * one-shot flag on an empty list (before the later check), leaving those installs without
     * a browser forever. Version 0–1 means "not repaired yet"; only a completed run at
     * [BROWSER_MIGRATION_VERSION] suppresses a later re-add.
     */
    private fun ensureBrowserInPerAppInclude() {
        if (!Vendor.isPerAppProxyAvailable() || !Settings.perAppProxyEnabled) return
        if (Settings.getEffectivePerAppProxyMode() != Settings.PER_APP_PROXY_INCLUDE) return
        if (Settings.perAppProxyBrowserMigrationVersion >= BROWSER_MIGRATION_VERSION) return
        val current = Settings.perAppProxyList
        if (current.isEmpty()) return
        val browsers = installedBrowserPackages()
        if (browsers.isEmpty()) return
        if (current.none { it in browsers }) {
            Settings.perAppProxyList = current + browsers
            GlobalScope.launch(Dispatchers.Main) {
                Toast.makeText(
                    service,
                    service.getString(R.string.tarn_per_app_browser_added),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        Settings.perAppProxyBrowserMigrationVersion = BROWSER_MIGRATION_VERSION
    }

    /**
     * Publishes one exact per-app selection to both Android and the core owner classifier.
     * The config guard is static, so using the same snapshot here prevents browser migration
     * or a settings change from producing different allow/exclude decisions in the two layers.
     */
    private fun configurePerAppSelection(options: OverrideOptions): SplitTunnelPolicy.State {
        val ownPackage = Application.application.packageName
        if (!Vendor.isPerAppProxyAvailable() || !Settings.perAppProxyEnabled) {
            val excluded = setOf(ownPackage)
            options.excludePackage = PlatformInterfaceWrapper.StringArray(excluded.iterator())
            return SplitTunnelPolicy.State(allowedPackages = null, excludedPackages = excluded)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            error("Split tunneling requires Android 10 or newer")
        }
        ensureBrowserInPerAppInclude()
        val mode = Settings.getEffectivePerAppProxyMode()
        val appList = Settings.getEffectivePerAppProxyList()
        if (mode == Settings.PER_APP_PROXY_INCLUDE) {
            val selectedApps = appList - ownPackage
            if (selectedApps.isEmpty()) {
                // An empty include list means "all apps" to VpnService, which would pull the
                // VPN app itself back in. Fall back to global mode with only the app excluded.
                val excluded = setOf(ownPackage)
                options.excludePackage = PlatformInterfaceWrapper.StringArray(excluded.iterator())
                return SplitTunnelPolicy.State(allowedPackages = null, excludedPackages = excluded)
            }
            options.includePackage = PlatformInterfaceWrapper.StringArray(selectedApps.iterator())
            return SplitTunnelPolicy.State(allowedPackages = selectedApps, excludedPackages = emptySet())
        }
        val excluded = appList + ownPackage
        options.excludePackage = PlatformInterfaceWrapper.StringArray(excluded.iterator())
        return SplitTunnelPolicy.State(allowedPackages = null, excludedPackages = excluded)
    }

    /**
     * The config to actually run for [profile]. A Tarn profile keeps the share link it was
     * imported from in a `.vless` sidecar next to the config, so the config is regenerated
     * with the current generator at every connect; policies that only exist in newly written
     * configs (QUIC rejection, endpoint exclusion, DNS shape) would otherwise stay frozen at
     * whatever the installing build produced. Raw profiles have no sidecar and fall back to
     * the stored file patched in place.
     */
    private fun currentProfileContent(profile: Profile, stored: String): String {
        // Every client profile that reaches the core must actually capture traffic through a
        // TUN. A profile without one (proxy-only or app-proxy-only) must fail visibly instead
        // of starting "Connected" with nothing captured.
        val requireTun = true
        val file = File(profile.typed.path)
        val source = runCatching {
            File(file.parentFile, file.nameWithoutExtension + ".vless")
                .takeIf { it.isFile }?.readText()?.trim()
        }.getOrNull()
        val managed = VlessImporter.isManagedConfig(stored)
        val prepared = if (managed) stored else ClientConfigSanitizer.sanitize(stored, requireTun)
        var fallback = VlessImporter.applyCurrentSettings(prepared) ?: prepared
        fallback = VlessImporter.applyTunStack(fallback) ?: fallback
        fallback = VlessImporter.applySplitTunnelGuard(fallback) ?: fallback
        fallback = ClientConfigSanitizer.sanitize(fallback, requireTun)
        if (!source.isNullOrEmpty()) {
            VlessImporter.rebuildConfig(source)?.let { generated ->
                val safeGenerated = ClientConfigSanitizer.sanitize(generated, requireTun)
                val guarded = VlessImporter.applySplitTunnelGuard(safeGenerated) ?: safeGenerated
                return validatedConfig(guarded, fallback, "regenerated")
            }
        }
        if (fallback != stored) {
            return validatedConfig(fallback, fallback, "patched")
        }
        return stored
    }

    /**
     * An in-memory rewrite is not protected by the import path's checkConfig, and a
     * sidecar can outlive the core that knows its fields. A candidate may fall back to the
     * already-guarded shape, but never to an unguarded stored config: the split-tunnel guard
     * is a security invariant and a rejected guard must stop the start instead of leaking.
     */
    private fun validatedConfig(candidate: String, fallback: String, kind: String): String {
        try {
            Libbox.checkConfig(candidate)
            return candidate
        } catch (e: Exception) {
            Log.w("BoxService", "$kind config rejected by bundled core, trying guarded fallback", e)
        }
        return try {
            Libbox.checkConfig(fallback)
            fallback
        } catch (e: Exception) {
            throw IllegalStateException("$kind config and guarded fallback were rejected", e)
        }
    }

    private suspend fun startService(generation: Long, server: CommandServer) {
        if (!isCurrentGeneration(generation)) {
            releaseStaleServer(server)
            return
        }
        AppProxy.beginReload()
        try {
            AppProxy.rotate()
        } catch (e: Exception) {
            stopAndAlert(generation, server, Alert.CreateService, e.message)
            return
        }
        if (!isCurrentGeneration(generation)) {
            releaseStaleServer(server)
            AppProxy.endReload()
            return
        }
        try {
            val selectedProfileId = Settings.selectedProfile
            if (selectedProfileId == -1L) {
                stopAndAlert(generation, server, Alert.EmptyConfiguration)
                return
            }

            val profile = ProfileManager.get(selectedProfileId)
            if (profile == null) {
                stopAndAlert(generation, server, Alert.EmptyConfiguration)
                return
            }

            var content = File(profile.typed.path).readText()
            if (content.isBlank()) {
                stopAndAlert(generation, server, Alert.EmptyConfiguration)
                return
            }

            val options = OverrideOptions().apply { autoRedirect = Settings.autoRedirect }
            val selection = configurePerAppSelection(options)

            // Profiles are stored as the generator output from the time they were imported.
            // Revalidate the maintained direct list before the tunnel exists, then regenerate
            // (or patch) the config in memory so this connection receives today's policy
            // immediately — a stored config written by alpha.79, for example, has no QUIC
            // rejection rule at all.
            val updatedRuDirectDomainCount =
                if (Settings.tarnRuDirect && VlessImporter.isManagedConfig(content)) {
                    RuDirectDomainUpdater.refresh()
                } else {
                    null
                }
            content = currentProfileContent(profile, content)

            lastProfileName = profile.name
            withContext(Dispatchers.Main) {
                updatedRuDirectDomainCount?.let { domainCount ->
                    Toast.makeText(
                        service,
                        service.getString(R.string.tarn_ru_direct_database_updated, domainCount),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                notification.show(lastProfileName, R.string.status_starting)
            }

            var resourcesStarted = false
            try {
                runtimeResourcesMutex.withLock {
                    if (!isCurrentGeneration(generation) || runtimeResourcesOwner !== platformInterface) {
                        releaseStaleServer(server)
                        AppProxy.endReload()
                        return@withLock
                    }
                    DefaultNetworkMonitor.start(platformInterface)
                    val olcRtcEndpoint = olcRtcRuntime.startForProfile(File(profile.typed.path))
                    if (!isCurrentGeneration(generation) || runtimeResourcesOwner !== platformInterface) {
                        releaseStaleServer(server)
                        AppProxy.endReload()
                        return@withLock
                    }
                    // Fresh start: there is no previous tun0 to stay compatible with, so publish
                    // the exact selection instead of intersecting with a stale fail-closed state.
                    SplitTunnelPolicy.update(selection)
                    // The reserved app-proxy port is released only here, milliseconds
                    // before the core binds it — see AppProxy's squatting window note.
                    AppProxy.releaseReservation()
                    server.startOrReloadService(
                        OlcRtcRuntimeController.applyLocalEndpoint(content, olcRtcEndpoint),
                        options,
                    )
                    if (!isCurrentGeneration(generation) || runtimeResourcesOwner !== platformInterface) {
                        releaseStaleServer(server)
                        AppProxy.endReload()
                        return@withLock
                    }
                    SplitTunnelPolicy.update(selection)
                    AppProxy.markReady()
                    AppProxy.endReload()
                    resourcesStarted = true
                }
            } catch (e: Exception) {
                stopAndAlert(generation, server, Alert.CreateService, e.message)
                return
            }
            if (!resourcesStarted) return

            if (server.needWIFIState()) {
                stopAndAlert(
                    generation,
                    server,
                    Alert.StartService,
                    service.getString(R.string.error_wifi_state_unavailable),
                )
                return
            }

            val started = withContext(Dispatchers.Main) {
                if (!isCurrentGeneration(generation)) {
                    false
                } else {
                    status.value = Status.Started
                    notification.show(lastProfileName, R.string.status_started)
                    true
                }
            }
            if (!started) {
                releaseStaleServer(server)
                return
            }
            syncNetworkRecovery()
            syncOlcRtcWatchdog()
            notification.start()
        } catch (e: Exception) {
            stopAndAlert(generation, server, Alert.StartService, e.message)
            return
        }
    }

    /**
     * The other door into shutdown: libbox calls this when a command client asks the service
     * to stop. It is the same event as the user pressing disconnect and must end in the same
     * place, so it goes through the same code.
     *
     * It used to have a teardown of its own that left the status at `Starting` with
     * `shuttingDown` latched on and no `stopSelf()` — a state with no exit, exactly the trap
     * [stopService] was fixed for. Nothing reaches it today (the libbox command client has no
     * stop call), which is precisely why it was worth removing rather than leaving armed.
     */
    override fun serviceStop() {
        runBlocking {
            withContext(Dispatchers.Main) { stopService() }
        }
    }

    override fun serviceReload() {
        runBlocking {
            serviceReload0()
        }
    }

    suspend fun serviceReload0() {
        serviceReloadMutex.withLock { serviceReloadLocked() }
    }

    private suspend fun serviceReloadLocked() {
        if (destroyed || shuttingDown || status.value != Status.Started || runtimeResourcesOwner !== platformInterface) return
        val generation = lifecycleGeneration.get()
        val server = commandServer ?: return
        AppProxy.beginReload()
        try {
            AppProxy.rotate()
        } catch (e: Exception) {
            stopAndAlert(generation, server, Alert.CreateService, e.message)
            return
        }
        if (!isCurrentGeneration(generation)) {
            releaseStaleServer(server)
            AppProxy.endReload()
            return
        }
        val selectedProfileId = Settings.selectedProfile
        if (selectedProfileId == -1L) {
            stopAndAlert(generation, server, Alert.EmptyConfiguration)
            return
        }

        val profile = ProfileManager.get(selectedProfileId)
        if (profile == null) {
            stopAndAlert(generation, server, Alert.EmptyConfiguration)
            return
        }

        var content = try {
            File(profile.typed.path).readText()
        } catch (e: java.io.IOException) {
            stopAndAlert(generation, server, Alert.CreateService, e.message)
            return
        }
        if (content.isBlank()) {
            stopAndAlert(generation, server, Alert.EmptyConfiguration)
            return
        }
        val options = OverrideOptions().apply { autoRedirect = Settings.autoRedirect }
        val selection = try {
            configurePerAppSelection(options)
        } catch (e: Exception) {
            stopAndAlert(generation, server, Alert.CreateService, e.message)
            return
        }
        // A recovery reload must retain the cached list that was applied at connection time.
        try {
            content = currentProfileContent(profile, content)
        } catch (e: Exception) {
            stopAndAlert(generation, server, Alert.CreateService, e.message)
            return
        }
        lastProfileName = profile.name
        var resourcesReloaded = false
        try {
            runtimeResourcesMutex.withLock {
                if (!isCurrentGeneration(generation) || runtimeResourcesOwner !== platformInterface) {
                    releaseStaleServer(server)
                    return@withLock
                }
                val olcRtcEndpoint = olcRtcRuntime.startForProfile(File(profile.typed.path))
                if (!isCurrentGeneration(generation) || runtimeResourcesOwner !== platformInterface) {
                    releaseStaleServer(server)
                    AppProxy.endReload()
                    return@withLock
                }
                SplitTunnelPolicy.updateTransitional(selection)
                AppProxy.releaseReservation()
                server.startOrReloadService(
                    OlcRtcRuntimeController.applyLocalEndpoint(content, olcRtcEndpoint),
                    options,
                )
                if (!isCurrentGeneration(generation) || runtimeResourcesOwner !== platformInterface) {
                    releaseStaleServer(server)
                    return@withLock
                }
                SplitTunnelPolicy.update(selection)
                AppProxy.markReady()
                AppProxy.endReload()
                resourcesReloaded = true
            }
        } catch (e: Exception) {
            stopAndAlert(generation, server, Alert.CreateService, e.message)
            return
        }
        if (!resourcesReloaded) return

        if (server.needWIFIState()) {
            stopAndAlert(
                generation,
                server,
                Alert.StartService,
                service.getString(R.string.error_wifi_state_unavailable),
            )
            return
        }
        syncNetworkRecovery()
        syncOlcRtcWatchdog()
    }

    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun syncNetworkRecovery() {
        if (destroyed || shuttingDown || !Settings.tarnNetworkRecovery) {
            stopNetworkRecovery()
            return
        }
        if (recoveryListenerRegistered) return

        recoveryListenerInitialized = false
        recoveryNetwork = null
        recoveryListenerRegistered = true
        try {
            DefaultNetworkListener.start(recoveryListenerKey) listener@{ network ->
                val previous = recoveryNetwork
                recoveryNetwork = network
                if (!recoveryListenerInitialized) {
                    recoveryListenerInitialized = true
                    return@listener
                }
                if (network == null || network == previous) return@listener

                networkRecovery.request("network:$network", 1200L)
            }
        } catch (e: Exception) {
            recoveryListenerRegistered = false
            Log.w(TAG, "network recovery listener failed", e)
        }
    }

    private suspend fun stopNetworkRecovery() {
        networkRecovery.cancel()
        wakeRecoveryPolicy.reset(Application.powerManager.isInteractive, SystemClock.elapsedRealtime())
        recoveryListenerInitialized = false
        recoveryNetwork = null
        if (!recoveryListenerRegistered) return
        recoveryListenerRegistered = false
        withContext(NonCancellable) {
            runCatching { DefaultNetworkListener.stop(recoveryListenerKey) }
                .onFailure { Log.w(TAG, "network recovery listener stop failed", it) }
        }
    }

    override fun getSystemProxyStatus(): SystemProxyStatus? {
        val status = SystemProxyStatus()
        if (service is VPNService) {
            status.available = service.systemProxyAvailable
            status.enabled = service.systemProxyEnabled
        }
        return status
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) {
        serviceReload()
    }

    private fun serviceUpdateIdleMode() {
        val power = Application.powerManager
        val deepIdle = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && power.isDeviceIdleMode
        val lightIdle = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && power.isDeviceLightIdleMode
        val needsRecovery = wakeRecoveryPolicy.update(power.isInteractive, deepIdle, lightIdle, SystemClock.elapsedRealtime())
        // The broadcast lands on main; a native closeService() in closeServer() holds
        // commandServerLifecycleLock and can take seconds. Do the locked pause/wake on IO so
        // the main thread never blocks behind teardown.
        recoveryScope.launch {
            synchronized(commandServerLifecycleLock) {
                val current = commandServer ?: return@synchronized
                if (destroyed || shuttingDown || status.value != Status.Started) return@synchronized
                runCatching { if (deepIdle) current.pause() else current.wake() }
                    .onFailure { Log.w(TAG, "idle mode update failed", it) }
            }
        }
        if (needsRecovery && Settings.tarnNetworkRecovery) {
            // Closing stale sockets needs no radio reassociation delay. Applications
            // can immediately establish fresh streams when the screen becomes active.
            networkRecovery.request("idle-wake", 0L, wake = true)
        }
    }

    private suspend fun recoverNetwork(reason: String): Boolean = serviceReloadMutex.withLock {
        val server = commandServer ?: return@withLock false
        if (
            destroyed || shuttingDown || !Settings.tarnNetworkRecovery ||
            status.value != Status.Started || runtimeResourcesOwner !== platformInterface
        ) {
            return@withLock false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Application.powerManager.isDeviceIdleMode) return@withLock false
        val startedAt = SystemClock.elapsedRealtime()
        try {
            var recovered = false
            runtimeResourcesMutex.withLock {
                if (destroyed || shuttingDown || runtimeResourcesOwner !== platformInterface) return@withLock
                // An exited external carrier needs reconstruction; ordinary transports
                // and DNS can recover through the existing native network-reset path.
                if (olcRtcRuntime.needsRestart()) {
                    olcRtcRuntime.restartIfDead()
                }
                server.resetNetwork()
                recovered = true
            }
            if (!recovered) return@withLock false
            Log.i(TAG, "network recovery cause=$reason elapsed=${SystemClock.elapsedRealtime() - startedAt}ms")
            true
        } catch (e: Exception) {
            Log.w(TAG, "network recovery cause=$reason failed after ${SystemClock.elapsedRealtime() - startedAt}ms", e)
            false
        }
    }

    // An olcRTC carrier can exit on its own: the conference ends, or the carrier runs out of
    // reconnect attempts. Its local SOCKS listener goes with it, and sing-box keeps routing
    // into a closed port — the VPN shows Connected with no internet, and nothing but a network
    // change used to bring it back. Polling is enough here: the check is a mutex read, and the
    // carrier's own reconnects already cover everything short of a full exit.
    private fun syncOlcRtcWatchdog() {
        if (!olcRtcRuntime.hasSession) {
            // Not an olcRTC profile: no timer waking the device every few seconds for nothing.
            olcRtcWatchdogJob?.cancel()
            olcRtcWatchdogJob = null
            return
        }
        if (olcRtcWatchdogJob?.isActive == true) return
        olcRtcWatchdogJob = recoveryScope.launch {
            var retryDelay = OLCRTC_RETRY_MIN_MS
            while (isActive) {
                delay(OLCRTC_WATCHDOG_INTERVAL_MS)
                if (destroyed || shuttingDown || status.value != Status.Started) continue
                if (!olcRtcRuntime.needsRestart()) {
                    retryDelay = OLCRTC_RETRY_MIN_MS
                    continue
                }
                Log.w(TAG, "olcRTC carrier exited, restarting it")
                // The reload mutex keeps this from racing a reload or the orderly stop, which
                // both start or stop the same process-wide runtime.
                val result = runCatching {
                    serviceReloadMutex.withLock {
                        runtimeResourcesMutex.withLock {
                            if (!shuttingDown && runtimeResourcesOwner === platformInterface) {
                                olcRtcRuntime.restartIfDead()
                            }
                        }
                    }
                }
                result.exceptionOrNull()?.let {
                    // The server side may still be coming back (a systemd restart, a new
                    // conference). Keep the tunnel up and retry, backing off.
                    Log.w(TAG, "olcRTC restart failed, retrying in ${retryDelay}ms", it)
                    delay(retryDelay)
                    retryDelay = (retryDelay * 2).coerceAtMost(OLCRTC_RETRY_MAX_MS)
                }
            }
        }
    }

    private fun stopOlcRtcWatchdog() {
        olcRtcWatchdogJob?.cancel()
        olcRtcWatchdogJob = null
    }

    private fun stopOlcRtc(failureMessage: String) {
        stopOlcRtcWatchdog()
        runCatching { olcRtcRuntime.stop() }
            .onFailure { Log.w(TAG, failureMessage, it) }
    }

    internal suspend fun closeRuntimeResources(server: CommandServer?, olcRtcFailureMessage: String) {
        runtimeResourcesMutex.withLock {
            try {
                server?.let(::closeServer)
            } finally {
                try {
                    closeFileDescriptor()
                    stopNetworkRecovery()
                } finally {
                    runCatching { DefaultNetworkMonitor.stop(platformInterface) }
                        .onFailure { Log.w(TAG, "default network monitor stop failed", it) }
                    stopOlcRtcWatchdog()
                    if (runtimeResourcesOwner === platformInterface || runtimeResourcesOwner == null) {
                        stopOlcRtc(olcRtcFailureMessage)
                        if (runtimeResourcesOwner === platformInterface) runtimeResourcesOwner = null
                    }
                }
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun stopService() {
        // A stop always wins over a start queued behind cleanup, even when the UI already
        // reports Stopped and only the asynchronous teardown is still running.
        cancelPendingStart()
        // Anything but Stopped, on purpose. This used to insist on Started, which made every
        // other state a trap: a start wedged inside libbox left the status at Starting with
        // the tunnel up, and then no stop request — button, notification, revoke — did
        // anything at all, because they all end up here.
        Log.i(TAG, "stopService status=${status.value} generation=${lifecycleGeneration.get()} stopRequested=$stopRequested server=${commandServer?.let { System.identityHashCode(it) }} descriptor=${tunDescriptors.handoff?.let { System.identityHashCode(it) }}")
        if (status.value == Status.Stopped) return
        // Wakes a blocking olcRTC waitReady (up to 60 s) that otherwise keeps the reload and
        // runtime mutexes busy long after the user asked to stop.
        GlobalScope.launch(Dispatchers.IO) { runCatching { olcRtcRuntime.interrupt() } }
        val stopGeneration = synchronized(lifecycleLock) {
            // Claim the deliberate stop synchronously, before the async graceful
            // teardown below. Previously startedByUser was cleared only in
            // terminate()/stopAndAlert(), so a process kill during the grace
            // period let the sticky restart / watchdog resurrect a tunnel the
            // user had just switched off. Every caller of stopService() is a
            // deliberate-stop path (button via SERVICE_CLOSE, serviceStop,
            // onRevoke), so clearing here cannot resurrect-suppress a reload.
            Settings.startedByUser = false
            lifecycleGeneration.incrementAndGet().also { shuttingDown = true }
        }
        AppProxy.markNotReady()
        if (stopRequested) {
            // Asked again while the first stop is still unwinding. The user is telling us the
            // orderly path is not getting there; take the terminal state now rather than
            // waiting out a grace period that has evidently already failed them.
            Log.w(TAG, "stop requested again while stopping, forcing shutdown")
            terminate()
            return
        }
        stopRequested = true
        status.value = Status.Stopping
        // The receiver stays registered until terminate(): unregistering it here left a
        // second SERVICE_CLOSE with nowhere to go, so a stop that got stuck could not even
        // be repeated.
        notification.close()
        GlobalScope.launch(Dispatchers.IO) {
            // The graceful shutdown runs as its own job so the wait below can give up on it.
            // It used to be inline, and then a reload holding serviceReloadMutex could keep the
            // shutdown queued forever, with the status stuck at Stopping and no way left to
            // turn the VPN off at all. This app reloads on every settings change and on network
            // handover, so that window is not rare.
            val graceful = GlobalScope.launch(Dispatchers.IO) {
                serviceReloadMutex.withLock {
                    if (stopGeneration != lifecycleGeneration.get() || destroyed) return@withLock
                    val server = synchronized(lifecycleLock) { commandServer.also { commandServer = null } }
                    Log.i(TAG, "graceful stop acquired generation=$stopGeneration server=${server?.let { System.identityHashCode(it) }} descriptor=${tunDescriptors.handoff?.let { System.identityHashCode(it) }}")
                    closeRuntimeResources(server, "olcRTC stop failed")
                }
            }
            // join() is what makes the bound real. Wrapping the cleanup itself in
            // withTimeoutOrNull would not: closeService() ends up in a blocking native call,
            // and coroutine cancellation cannot interrupt one — the timeout would only fire
            // after it returned anyway. Waiting on a separate job can be abandoned.
            if (withTimeoutOrNull(STOP_GRACE_PERIOD_MS) { graceful.join() } == null) {
                Log.w(TAG, "graceful stop still running after ${STOP_GRACE_PERIOD_MS}ms, forcing shutdown")
            }
            // Reached on both paths on purpose: whatever happened to the cleanup, the service
            // must end up in a terminal state the UI can act on.
            withContext(Dispatchers.Main) {
                if (stopGeneration == lifecycleGeneration.get() && !destroyed) {
                    terminate()
                }
            }
        }
    }

    /**
     * The terminal state, and the only place that produces it. Idempotent, main thread only:
     * both the orderly stop and a forced one land here, and a forced one can arrive while the
     * orderly one is still queued behind a wedged reload.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun terminate() {
        if (status.value == Status.Stopped) return
        val (terminationGeneration, server) = synchronized(lifecycleLock) {
            val currentServer = commandServer
            shuttingDown = true
            Settings.startedByUser = false
            commandServer = null
            lifecycleGeneration.incrementAndGet() to currentServer
        }
        Log.i(TAG, "terminate generation=$terminationGeneration server=${server?.let { System.identityHashCode(it) }} descriptor=${tunDescriptors.handoff?.let { System.identityHashCode(it) }}")
        AppProxy.markNotReady()
        AppProxy.endReload()
        closeTunAnchor()
        if (receiverRegistered) {
            service.unregisterReceiver(receiver)
            receiverRegistered = false
        }
        val cleanup =
            GlobalScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                serviceReloadMutex.withLock {
                    closeRuntimeResources(server, "forced olcRTC stop failed")
                }
            }
        synchronized(lifecycleLock) { cleanupJob = cleanup }
        val startWasQueued = synchronized(lifecycleLock) {
            pendingStartIntent != null && pendingStartToken == startRequestToken
        }
        cleanup.invokeOnCompletion {
            GlobalScope.launch(Dispatchers.Main) {
                val pending = synchronized(lifecycleLock) {
                    if (cleanupJob === cleanup) cleanupJob = null
                    val token = pendingStartToken
                    val intent = pendingStartIntent
                    pendingStartIntent = null
                    if (token == startRequestToken) intent else null
                }
                if (pending != null && status.value == Status.Stopped && !destroyed) {
                    onStartCommand(pending)
                } else if (startWasQueued && pending == null && status.value == Status.Stopped && !destroyed) {
                    // The queued start was cancelled while cleanup ran; finish the stop that
                    // terminate() deliberately deferred so the service is not left running
                    // without a foreground notification.
                    service.stopSelf()
                }
            }
        }
        status.value = Status.Stopped
        // A start queued while Stopping must keep the service alive for the replay above;
        // stopSelf() here would let the system destroy it before the queued intent runs.
        if (!startWasQueued) service.stopSelf()
        cleanup.start()
    }

    private fun closeService(server: CommandServer) {
        runCatching {
            server.closeService()
        }.onFailure {
            Log.w(TAG, "native closeService failed server=${System.identityHashCode(server)}", it)
            server.setError("android: close service: ${it.message}")
        }
    }

    private suspend fun stopAndAlert(
        generation: Long,
        server: CommandServer?,
        type: Alert,
        message: String? = null,
    ) {
        val shutdownGeneration = claimShutdown(generation)
        if (shutdownGeneration == null) {
            if (server != null) releaseStaleServer(server)
            return
        }
        cancelPendingStart()
        AppProxy.markNotReady()
        AppProxy.endReload()
        Settings.startedByUser = false
        closeRuntimeResources(server, "olcRTC stop after start failure failed")
        if (shutdownGeneration != lifecycleGeneration.get() || destroyed) return
        withContext(Dispatchers.Main) {
            if (shutdownGeneration != lifecycleGeneration.get() || destroyed) return@withContext
            if (receiverRegistered) {
                service.unregisterReceiver(receiver)
                receiverRegistered = false
            }
            notification.close()
            binder.broadcast { callback ->
                callback.onServiceAlert(type.ordinal, message)
            }
            status.value = Status.Stopped
            service.stopSelf()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    internal fun onStartCommand(intent: Intent?): Int {
        if (intent != null) {
            when (status.value) {
                Status.Starting, Status.Started -> return Service.START_STICKY
                else -> {
                    // startForegroundService() starts the five-second foreground-notification
                    // timer before this call. Show it now, including when the request is queued
                    // behind an async cleanup, or Android kills the service / raises an ANR.
                    notification.show(lastProfileName, R.string.status_starting)
                    if (status.value == Status.Stopping || cleanupJob != null) {
                        return queueStart(intent)
                    }
                }
            }
        } else {
            if (status.value != Status.Stopped) return Service.START_STICKY
            // A start the system performed on its own (process killed, service recreated)
            // arrives with a null intent. Resurrect the tunnel only if the user last had it
            // up: stopService() claims a deliberate stop synchronously (and terminate() /
            // stopAndAlert() clear it as well), so a deliberate disconnect is never brought
            // back behind the user's back — even if the process dies mid-teardown.
            if (!Settings.startedByUser) {
                service.stopSelf()
                return Service.START_NOT_STICKY
            }
            notification.show(lastProfileName, R.string.status_starting)
        }
        runtimeResourcesOwner = platformInterface
        synchronized(closedServers) { closedServers.clear() }
        val generation = synchronized(lifecycleLock) {
            startRequestToken++
            lifecycleGeneration.incrementAndGet().also {
                stopRequested = false
                shuttingDown = false
            }
        }
        status.value = Status.Starting
        wakeRecoveryPolicy.reset(Application.powerManager.isInteractive, SystemClock.elapsedRealtime())

        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                service,
                receiver,
                IntentFilter().apply {
                    addAction(Action.SERVICE_CLOSE)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        addAction(PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED)
                    }
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }

        GlobalScope.launch(Dispatchers.IO) {
            serviceReloadMutex.withLock {
                val server = try {
                    startCommandServer(generation)
                } catch (e: Exception) {
                    if (isCurrentGeneration(generation)) {
                        stopAndAlert(generation, null, Alert.StartCommandServer, e.message)
                    }
                    return@withLock
                } ?: return@withLock
                if (!isCurrentGeneration(generation) || runtimeResourcesOwner !== platformInterface) {
                    releaseStaleServer(server)
                    return@withLock
                }
                startService(generation, server)
                synchronized(lifecycleLock) {
                    if (isCurrentGeneration(generation)) Settings.startedByUser = true
                }
            }
        }
        return Service.START_STICKY
    }

    internal fun onBind(): IBinder = binder

    internal fun onDestroy() {
        synchronized(lifecycleLock) {
            lifecycleGeneration.incrementAndGet()
            destroyed = true
            shuttingDown = true
            pendingStartIntent = null
            startRequestToken++
            // Deliberately NOT clearing startedByUser: a system-initiated destroy
            // (process kill under memory pressure) must leave the flag set so the
            // sticky restart, watchdog and boot receiver can bring the tunnel
            // back. A user-initiated stop already cleared it in stopService() /
            // terminate() before onDestroy() runs, so this cannot resurrect a
            // tunnel the user switched off.
        }
        AppProxy.markNotReady()
        AppProxy.endReload()
        if (receiverRegistered) {
            runCatching { service.unregisterReceiver(receiver) }
            receiverRegistered = false
        }
        runCatching { notification.close() }
        runCatching { status.removeObserver(tunnelStatusObserver) }
            .onFailure { Log.w(TAG, "tunnel status observer detach failed", it) }
        clearTunnelStatus()
        // Main must not block on the reload mutex: an in-flight start/reload may be waiting
        // for Dispatchers.Main. The IO coroutine serializes native teardown behind it.
        GlobalScope.launch(Dispatchers.IO) {
            serviceReloadMutex.withLock {
                val server = synchronized(lifecycleLock) { commandServer.also { commandServer = null } }
                closeRuntimeResources(server, "olcRTC destroy stop failed")
            }
            recoveryScope.cancel()
            binder.close()
        }
    }

    internal fun onRevoke() {
        stopService()
    }

    internal fun sendNotification(notification: Notification) {
        val builder =
            NotificationCompat.Builder(service, notification.identifier).setShowWhen(false)
                .setContentTitle(notification.title).setContentText(notification.body)
                .setOnlyAlertOnce(true).setSmallIcon(R.drawable.ic_menu)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        if (!notification.subtitle.isNullOrBlank()) {
            builder.setContentInfo(notification.subtitle)
        }
        if (!notification.openURL.isNullOrBlank()) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(
                        service,
                        MainActivity::class.java,
                    ).apply {
                        setAction(Action.OPEN_URL).setData(Uri.parse(notification.openURL))
                        setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    },
                    ServiceNotification.flags,
                ),
            )
        }
        GlobalScope.launch(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Application.notification.createNotificationChannel(
                    NotificationChannel(
                        notification.identifier,
                        notification.typeName,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            Application.notification.notify(notification.typeID, builder.build())
        }
    }

    internal fun cancelNotification(identifier: String, typeID: Int) {
        GlobalScope.launch(Dispatchers.Main) {
            // sendNotification() posts without a tag, so cancelling by id is the
            // matching call; identifier is only the channel name there.
            Application.notification.cancel(typeID)
        }
    }

    override fun triggerNativeCrash() {
        Thread {
            Thread.sleep(200)
            throw RuntimeException("debug native crash")
        }.start()
    }

    override fun writeDebugMessage(message: String?) {
        Log.d("sing-box", message!!)
    }

    override fun connectSSHAgent(): Int = -1
}
