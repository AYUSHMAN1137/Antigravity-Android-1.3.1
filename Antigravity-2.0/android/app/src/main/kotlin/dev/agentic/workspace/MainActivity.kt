package dev.agentic.workspace

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import dev.agentic.core.data.InMemoryConversationRepository
import dev.agentic.core.data.InMemoryProjectRepository
import dev.agentic.core.data.KeystoreSecretStorage
import dev.agentic.core.designsystem.AgenticTheme
import dev.agentic.core.network.GeminiModelProvider
import dev.agentic.core.network.hub.BackendMode
import dev.agentic.core.network.hub.RemoteHubConnectionManager
import dev.agentic.core.network.hub.RemoteHubProxyHandler
import dev.agentic.core.network.jetski.JetskiAppConfig
import dev.agentic.core.network.jetski.JetskiFrontendModeManager
import dev.agentic.core.network.jetski.JetskiWebViewRequestInterceptor
import dev.agentic.core.network.jetski.LanguageServerGrpcWebHandler
import dev.agentic.workspace.ui.AppNavigationScaffold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

class MainActivity : ComponentActivity() {

    companion object {
        @Volatile
        var pendingDeepLink: String? = null
        val deepLinkFlow = kotlinx.coroutines.flow.MutableSharedFlow<String>(
            replay = 1,
            extraBufferCapacity = 4
        )
        @Volatile
        var pendingShareText: String? = null
        val shareTextFlow = kotlinx.coroutines.flow.MutableSharedFlow<String>(
            replay = 1,
            extraBufferCapacity = 4
        )
        @Volatile
        private var activeActivityRef: java.lang.ref.WeakReference<MainActivity>? = null

        private class ProcessRuntime(
            val projectRepository: InMemoryProjectRepository,
            val conversationRepository: InMemoryConversationRepository,
            val secretStorage: KeystoreSecretStorage,
            val modelProvider: GeminiModelProvider,
            val csrfToken: String,
            val hubConnectionManager: RemoteHubConnectionManager,
            val rpcHandler: LanguageServerGrpcWebHandler,
            val syncManager: dev.agentic.core.network.hub.HubDataSyncManager,
            val modeManager: JetskiFrontendModeManager,
            val requestInterceptor: JetskiWebViewRequestInterceptor,
            val isBundleReadyState: androidx.compose.runtime.MutableState<Boolean>
        )

        @Volatile
        private var sharedRuntime: ProcessRuntime? = null
        private val runtimeLock = Any()
    }

    private val TAG = "MainActivity"
    private var dataSyncManager: dev.agentic.core.network.hub.HubDataSyncManager? = null
    @Volatile
    private var lastSyncedSessionKey: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeActivityRef = java.lang.ref.WeakReference(this)
        dev.agentic.core.designsystem.HapticEngine.init(applicationContext)
        enableEdgeToEdge()
        // Keep system navigation bar transparent so Antigravity renders seamlessly behind the gesture pill
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        val runtime = synchronized(runtimeLock) {
            sharedRuntime ?: run {
                val projectRepository = InMemoryProjectRepository()
                val conversationRepository = InMemoryConversationRepository()
                val secretStorage = KeystoreSecretStorage(applicationContext)

                val modelProvider = GeminiModelProvider(
                    apiKeyProvider = { secretStorage.getApiKey("gemini") },
                    allowDemoFallbackWhenKeyMissing = false
                )

                val csrfToken = "ag-android-${UUID.randomUUID()}"
                val workspaceRoot = File(filesDir, "workspace")

                val conversationCache = dev.agentic.core.network.hub.ConversationCacheStore(
                    File(filesDir, "zero_project_cache.json")
                )
                val hubConnectionManager = RemoteHubConnectionManager()
                val hubProxyHandler = RemoteHubProxyHandler(
                    connectionManager = hubConnectionManager,
                    conversationCache = conversationCache
                )

                val hostPrefs = applicationContext.getSharedPreferences("agy_host_prefs", MODE_PRIVATE)
                val useDebugFallback = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
                    intent?.getBooleanExtra("debug_fallback", false) == true
                // Antigravity 2.0 is bridge-only: the agent always runs on the laptop via bridge.py.
                val initialMode = if (useDebugFallback) BackendMode.LOCAL_GEMINI_FALLBACK else BackendMode.ORIGINAL_DESKTOP_HUB

                val rpcHandler = LanguageServerGrpcWebHandler(
                    modelProvider = modelProvider,
                    isAuthenticatedProvider = { secretStorage.hasApiKey("gemini") || useDebugFallback },
                    csrfToken = csrfToken,
                    workspaceRootDir = workspaceRoot,
                    hubProxyHandler = hubProxyHandler,
                    initialBackendMode = initialMode,
                    conversationCache = conversationCache
                )

                val syncManager = dev.agentic.core.network.hub.HubDataSyncManager(
                    hubConnectionManager = hubConnectionManager,
                    projectRepository = projectRepository,
                    conversationRepository = conversationRepository,
                    rpcHandler = rpcHandler
                )

                val bundledFile = File(filesDir, "jetski-bundle.zip")
                val candidateFiles = buildList {
                    getExternalFilesDir(null)?.let { extDir ->
                        add(File(extDir, "jetski-bundle.zip"))
                        add(File(extDir, "jetski-web.zip"))
                        add(File(extDir, "language_server.exe"))
                    }
                    add(File("/sdcard/Download/jetski-web.zip"))
                    add(File("/sdcard/Download/language_server.exe"))
                }

                val modeManager = JetskiFrontendModeManager(
                    bundleStorageFile = bundledFile,
                    candidateDiscoveryFiles = candidateFiles
                )
                val isBundleReadyState = androidx.compose.runtime.mutableStateOf(false)

                val requestInterceptor = JetskiWebViewRequestInterceptor(
                    bundleProvider = { modeManager.currentBundle() },
                    rpcHandler = rpcHandler,
                    appConfig = JetskiAppConfig(csrfToken = csrfToken)
                )

                ProcessRuntime(
                    projectRepository = projectRepository,
                    conversationRepository = conversationRepository,
                    secretStorage = secretStorage,
                    modelProvider = modelProvider,
                    csrfToken = csrfToken,
                    hubConnectionManager = hubConnectionManager,
                    rpcHandler = rpcHandler,
                    syncManager = syncManager,
                    modeManager = modeManager,
                    requestInterceptor = requestInterceptor,
                    isBundleReadyState = isBundleReadyState
                ).also { created ->
                    sharedRuntime = created
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                        val assetLen = runCatching { assets.openFd("jetski-bundle.zip").length }.getOrDefault(-1L)
                        if (assetLen > 0L && (!bundledFile.exists() || bundledFile.length() == 0L || bundledFile.length() != assetLen)) {
                            try {
                                assets.open("jetski-bundle.zip").use { input ->
                                    bundledFile.outputStream().use { output ->
                                        input.copyTo(output)
                                    }
                                }
                                Log.i(TAG, "Extracted bundled Jetski assets from APK to ${bundledFile.path} (${bundledFile.length()} bytes)")
                            } catch (e: Exception) {
                                Log.w(TAG, "Bundled jetski-bundle.zip not present in assets or extraction failed: ${e.message}")
                            }
                        }
                        modeManager.initializeFromStorage()
                        if (modeManager.currentBundle() != null) {
                            modeManager.switchToMode(dev.agentic.core.network.jetski.FrontendUiMode.IMPORTED_JETSKI_WEB)
                        }
                        isBundleReadyState.value = true
                    }

                    // One-time cleanup of leftovers from the removed on-device (PRoot) engine.
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                        cleanupLegacyOnDeviceEngineFiles()
                    }

                    // Auto-connect to the saved Laptop Companion bridge
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                        if (rpcHandler.backendMode == BackendMode.ORIGINAL_DESKTOP_HUB) {
                            val hHost = hostPrefs.getString("desktop_hub_host", null)
                            val hPort = hostPrefs.getInt("desktop_hub_port", 58999)
                            val hTls = hostPrefs.getBoolean("desktop_hub_tls", false)
                            val hToken = secretStorage.getDesktopHubToken()
                            if (!hHost.isNullOrBlank() && !hToken.isNullOrBlank()) {
                                val savedCfg = dev.agentic.core.network.hub.DesktopHubConfig(
                                    host = hHost.trim(),
                                    port = hPort,
                                    csrfToken = hToken.trim(),
                                    useTls = hTls
                                )
                                val fastReachable = if (conversationCache.hasDesktopOfflineCache()) {
                                    hubConnectionManager.probeBridgeReachable(savedCfg)
                                } else {
                                    true
                                }
                                if (fastReachable) {
                                    Log.i(TAG, "Auto-connecting to Laptop Companion Bridge at $hHost:$hPort...")
                                    var res = dev.agentic.core.network.hub.LaptopBridgeClient.connectAndSyncBundle(
                                        context = applicationContext,
                                        hubConnectionManager = hubConnectionManager,
                                        modeManager = modeManager,
                                        rpcHandler = rpcHandler,
                                        host = hHost,
                                        port = hPort,
                                        pairingToken = hToken,
                                        useTls = hTls
                                    )
                                    if (res.isFailure && !conversationCache.hasDesktopOfflineCache()) {
                                        Log.w(TAG, "Initial Laptop Companion auto-connect failed (${res.exceptionOrNull()?.message}); retrying once...")
                                        kotlinx.coroutines.delay(1500)
                                        res = dev.agentic.core.network.hub.LaptopBridgeClient.connectAndSyncBundle(
                                            context = applicationContext,
                                            hubConnectionManager = hubConnectionManager,
                                            modeManager = modeManager,
                                            rpcHandler = rpcHandler,
                                            host = hHost,
                                            port = hPort,
                                            pairingToken = hToken,
                                            useTls = hTls
                                        )
                                    }
                                    if (res.isSuccess) {
                                        Log.i(TAG, "Laptop Companion connected; syncing laptop sessions...")
                                        triggerInitialSessionSync(syncManager)
                                    } else {
                                        Log.w(TAG, "Laptop Companion auto-connect failed: ${res.exceptionOrNull()?.message}")
                                    }
                                } else {
                                    Log.i(TAG, "Laptop unreachable at $hHost:$hPort; offline cache ready — entering offline browse mode cleanly.")
                                    hubConnectionManager.markOfflineError(
                                        savedCfg,
                                        "Laptop unreachable at $hHost:$hPort. Showing offline cache."
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val projectRepository = runtime.projectRepository
        val conversationRepository = runtime.conversationRepository
        val secretStorage = runtime.secretStorage
        val modelProvider = runtime.modelProvider
        val csrfToken = runtime.csrfToken
        val hubConnectionManager = runtime.hubConnectionManager
        val rpcHandler = runtime.rpcHandler
        val syncManager = runtime.syncManager
        val modeManager = runtime.modeManager
        val isBundleReadyState = runtime.isBundleReadyState
        val requestInterceptor = runtime.requestInterceptor
        dataSyncManager = syncManager

        // Monitor battery & thermal status for power-aware background sync deferral (Phase 4.2 / v1.3.0)
        try {
            val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus: Intent? = registerReceiver(null, batteryFilter)
            val level: Int = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale: Int = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val status: Int = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val batteryPct = if (level >= 0 && scale > 0) (level * 100 / scale) else 100
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            val thermalStatus = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q && pm != null) {
                pm.currentThermalStatus
            } else 0
            syncManager.updatePowerAndThermalState(batteryPct, isCharging, thermalStatus)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q && pm != null) {
                pm.addThermalStatusListener { nextThermal ->
                    syncManager.updatePowerAndThermalState(batteryPct, isCharging, nextThermal)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Battery/thermal status check skipped: ${e.message}")
        }

        // Smart incremental Top-30 + Pending Queue sync + Outbox replay for Laptop Companion mode
        val activeProxy = rpcHandler.hubProxyHandler
        val smartOfflineSync = dev.agentic.core.network.hub.SmartOfflineCacheSync(
            connectionManager = hubConnectionManager,
            conversationCache = activeProxy?.conversationCache ?: dev.agentic.core.network.hub.ConversationCacheStore(File(filesDir, "zero_project_cache.json"))
        )
        var activeSyncJob: kotlinx.coroutines.Job? = null
        var syncQueuedFollowUp = false
        var lastSmartSyncFinishedAtMs = 0L
        fun scheduleNonCancellingSmartSync(refreshFromHub: Boolean) {
            if (rpcHandler.backendMode != BackendMode.ORIGINAL_DESKTOP_HUB ||
                !hubConnectionManager.isDesktopReachable.value
            ) return
            if (activeSyncJob?.isActive == true) {
                syncQueuedFollowUp = true
                return
            }
            val now = System.currentTimeMillis()
            val waitMs = if (!refreshFromHub && (now - lastSmartSyncFinishedAtMs) < 10_000L) 10_000L - (now - lastSmartSyncFinishedAtMs) else 350L
            activeSyncJob = lifecycleScope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(waitMs)
                do {
                    syncQueuedFollowUp = false
                    smartOfflineSync.syncPendingAndTopRecent(
                        maxRecent = dev.agentic.core.network.hub.SmartOfflineCacheSync.DEFAULT_TOP_RECENT_COUNT,
                        refreshSummariesFromHub = refreshFromHub
                    )
                    lastSmartSyncFinishedAtMs = System.currentTimeMillis()
                } while (syncQueuedFollowUp && hubConnectionManager.isDesktopReachable.value)
            }
        }
        activeProxy?.onSummariesChanged = {
            scheduleNonCancellingSmartSync(refreshFromHub = false)
        }

        // Flush outbox + sync pending/top-30 whenever Desktop Hub transitions back to reachable
        lifecycleScope.launch {
            var lastEpochSeen = 0L
            hubConnectionManager.connectionEpoch.collect { epoch ->
                if (epoch > lastEpochSeen &&
                    rpcHandler.backendMode == BackendMode.ORIGINAL_DESKTOP_HUB &&
                    hubConnectionManager.isDesktopReachable.value
                ) {
                    lastEpochSeen = epoch
                    launch(Dispatchers.IO) {
                        val flushed = activeProxy?.flushOfflineOutbox() ?: 0
                        if (flushed > 0) {
                            Log.i(TAG, "Flushed $flushed offline outbox message(s) after reconnect")
                        }
                        scheduleNonCancellingSmartSync(refreshFromHub = true)
                    }
                }
            }
        }

        // Lightweight background reconnect probe when Desktop Hub is unreachable in ORIGINAL_DESKTOP_HUB
        lifecycleScope.launch {
            val prefs = applicationContext.getSharedPreferences("agy_host_prefs", MODE_PRIVATE)
            while (true) {
                kotlinx.coroutines.delay(6000)
                if (rpcHandler.backendMode == BackendMode.ORIGINAL_DESKTOP_HUB &&
                    !hubConnectionManager.isDesktopReachable.value &&
                    hubConnectionManager.connectionState.value !is dev.agentic.core.network.hub.HubConnectionState.Connecting
                ) {
                    val cfg = hubConnectionManager.getActiveConfig() ?: run {
                        val h = prefs.getString("desktop_hub_host", null)
                        val p = prefs.getInt("desktop_hub_port", 58999)
                        val t = prefs.getBoolean("desktop_hub_tls", false)
                        val tok = secretStorage.getDesktopHubToken()
                        if (!h.isNullOrBlank() && !tok.isNullOrBlank()) {
                            dev.agentic.core.network.hub.DesktopHubConfig(h.trim(), p, tok.trim(), useTls = t)
                        } else null
                    }
                    if (cfg != null) {
                        val reachable = hubConnectionManager.probeBridgeReachable(cfg)
                        if (reachable && modeManager.currentBundle() == null) {
                            dev.agentic.core.network.hub.LaptopBridgeClient.connectAndSyncBundle(
                                context = applicationContext,
                                hubConnectionManager = hubConnectionManager,
                                modeManager = modeManager,
                                rpcHandler = rpcHandler,
                                host = cfg.host,
                                port = cfg.port,
                                pairingToken = cfg.csrfToken,
                                useTls = cfg.useTls
                            )
                        }
                    }
                }
            }
        }

        // Trigger data sync once per newly connected/authenticated Hub session
        lifecycleScope.launch {
            hubConnectionManager.connectionState.collect { state ->
                if (state is dev.agentic.core.network.hub.HubConnectionState.Connected) {
                    val sessionKey = "${state.config.host}:${state.config.port}:${state.status.userEmail.orEmpty()}"
                    if (sessionKey != lastSyncedSessionKey) {
                        lastSyncedSessionKey = sessionKey
                        Log.i(TAG, "Hub connected; triggering automated auth load data synchronization...")
                        triggerInitialSessionSync(syncManager)
                    }
                } else if (state is dev.agentic.core.network.hub.HubConnectionState.Disconnected) {
                    lastSyncedSessionKey = null
                }
            }
        }

        setContent {
            AgenticTheme {
                val isBundleReady by isBundleReadyState
                if (!isBundleReady) {
                    dev.agentic.workspace.ui.SettingThingsUpLoadingScreen()
                } else {
                    AppNavigationScaffold(
                        projectRepository = projectRepository,
                        conversationRepository = conversationRepository,
                        secretStorage = secretStorage,
                        modeManager = modeManager,
                        requestInterceptor = requestInterceptor,
                        modelProvider = modelProvider,
                        hubConnectionManager = hubConnectionManager,
                        rpcHandler = rpcHandler,
                        syncManager = syncManager
                    )
                }
            }
        }

        // Handle initial intent if launched via deep link
        handleDeepLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLink(intent)
    }

    private fun handleDeepLink(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim()
            val combined = listOfNotNull(
                subject?.takeIf { it.isNotBlank() },
                sharedText?.takeIf { it.isNotBlank() }
            ).joinToString("\n")
            if (combined.isNotBlank()) {
                Log.i(TAG, "Received ACTION_SEND text (${combined.length} chars)")
                pendingShareText = combined
                shareTextFlow.tryEmit(combined)
            }
            return
        }
        val uri = intent?.data ?: return
        val fullUri = uri.toString()
        Log.i(TAG, "Received deep-link URI: ${uri.scheme}://${uri.host}${uri.path}")
        if (uri.scheme.equals("antigravity", ignoreCase = true)) {
            val queryKeys = uri.queryParameterNames.joinToString(", ")
            Log.i(TAG, "Antigravity deep-link query parameter keys: $queryKeys")
            pendingDeepLink = fullUri
            deepLinkFlow.tryEmit(fullUri)
        }
    }

    override fun onResume() {
        super.onResume()
        sharedRuntime?.let { rt ->
            if (rt.rpcHandler.backendMode == BackendMode.ORIGINAL_DESKTOP_HUB &&
                !rt.hubConnectionManager.isDesktopReachable.value &&
                rt.hubConnectionManager.connectionState.value !is dev.agentic.core.network.hub.HubConnectionState.Connecting
            ) {
                lifecycleScope.launch(Dispatchers.IO) {
                    val prefs = applicationContext.getSharedPreferences("agy_host_prefs", MODE_PRIVATE)
                    val cfg = rt.hubConnectionManager.getActiveConfig() ?: run {
                        val h = prefs.getString("desktop_hub_host", null)
                        val p = prefs.getInt("desktop_hub_port", 58999)
                        val t = prefs.getBoolean("desktop_hub_tls", false)
                        val tok = rt.secretStorage.getDesktopHubToken()
                        if (!h.isNullOrBlank() && !tok.isNullOrBlank()) {
                            dev.agentic.core.network.hub.DesktopHubConfig(h.trim(), p, tok.trim(), useTls = t)
                        } else null
                    }
                    if (cfg != null) {
                        rt.hubConnectionManager.probeBridgeReachable(cfg)
                    }
                }
            }
        }
    }

    /**
     * The on-device PRoot engine was removed in the bridge-only build. Older installs still hold
     * ~740 MB under files/rootfs (Debian + language_server) plus temp/download leftovers; delete
     * them once. Chat cache (files/opened_chat_cache), the Jetski bundle and preferences are kept.
     */
    private fun cleanupLegacyOnDeviceEngineFiles() {
        val prefs = applicationContext.getSharedPreferences("agy_host_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("legacy_ondevice_cleanup_done_v1", false)) return
        val targets = listOf(
            File(filesDir, "rootfs"),
            File(filesDir, "tmp"),
            File(filesDir, "language_server-linux-arm64"),
            File(filesDir, "jetski-bundle.source"),
            File(cacheDir, "language_server-linux-arm64"),
            File(cacheDir, "imported_language_server.tmp"),
            File(cacheDir, "python-standalone.tar.gz.tmp"),
            File(cacheDir, "rootfs.tar.gz")
        )
        var freedBytes = 0L
        for (target in targets) {
            val path = target.toPath()
            if (!java.nio.file.Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
            val size = deleteTreeWithoutFollowingLinks(path)
            freedBytes += size
            Log.i(TAG, "Legacy on-device cleanup: ${target.name} freed ${size / 1024 / 1024} MB")
        }
        prefs.edit().putBoolean("legacy_ondevice_cleanup_done_v1", true).apply()
        Log.i(TAG, "Legacy on-device cleanup finished; freed ~${freedBytes / 1024 / 1024} MB")
    }

    /**
     * Deletes [root] recursively WITHOUT following symlinks. The old rootfs contains links that point
     * outside the tree (e.g. workspace links into /storage/emulated/0); following them would delete the
     * user's real files. Files.walkFileTree never follows links by default — a link is removed as itself.
     */
    private fun deleteTreeWithoutFollowingLinks(root: java.nio.file.Path): Long {
        var bytes = 0L
        runCatching {
            java.nio.file.Files.walkFileTree(root, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun preVisitDirectory(
                    dir: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes
                ): java.nio.file.FileVisitResult {
                    runCatching { dir.toFile().setWritable(true, true) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes
                ): java.nio.file.FileVisitResult {
                    if (attrs.isRegularFile) bytes += attrs.size()
                    runCatching { java.nio.file.Files.deleteIfExists(file) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: java.nio.file.Path,
                    exc: java.io.IOException
                ): java.nio.file.FileVisitResult {
                    runCatching { java.nio.file.Files.deleteIfExists(file) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    dir: java.nio.file.Path,
                    exc: java.io.IOException?
                ): java.nio.file.FileVisitResult {
                    runCatching { java.nio.file.Files.deleteIfExists(dir) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            })
        }.onFailure { Log.w(TAG, "Legacy cleanup of $root incomplete: ${it.message}") }
        return bytes
    }

    private suspend fun triggerInitialSessionSync(syncManager: dev.agentic.core.network.hub.HubDataSyncManager) {
        val firstSummary = syncManager.syncAll(force = false).getOrNull() ?: return
        if (firstSummary.genuineConversationsCount == 0 && firstSummary.genuineProjectsCount == 0) {
            Log.i(TAG, "Sync 1 returned 0 conversations & 0 real projects; running Sync 2 after settle delay")
            kotlinx.coroutines.delay(1800)
            syncManager.syncAll(force = true)
        } else {
            Log.i(
                TAG,
                "Sync 1 already loaded ${firstSummary.genuineConversationsCount} conversations and " +
                    "${firstSummary.genuineProjectsCount} projects; skipping Sync 2"
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing && activeActivityRef?.get() === this) {
            activeActivityRef = null
            dev.agentic.workspace.service.BackendKeepAliveService.stop(applicationContext)
            sharedRuntime = null
        }
    }
}
