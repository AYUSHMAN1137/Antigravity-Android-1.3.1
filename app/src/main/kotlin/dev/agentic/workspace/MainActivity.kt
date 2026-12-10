package dev.agentic.workspace

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.net.Uri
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
import dev.agentic.core.network.hub.LocalBackendLifecycleManager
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
            val lifecycleManager: LocalBackendLifecycleManager,
            val rpcHandler: LanguageServerGrpcWebHandler,
            val syncManager: dev.agentic.core.network.hub.HubDataSyncManager,
            val provisioningManager: dev.agentic.core.network.hub.BackendProvisioningManager,
            val modeManager: JetskiFrontendModeManager,
            val requestInterceptor: JetskiWebViewRequestInterceptor,
            val isBundleReadyState: androidx.compose.runtime.MutableState<Boolean>
        )

        @Volatile
        private var sharedRuntime: ProcessRuntime? = null
        private val runtimeLock = Any()
    }

    private val TAG = "MainActivity"
    private var backendLifecycleManager: LocalBackendLifecycleManager? = null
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

                val lifecycleManager = LocalBackendLifecycleManager(
                    context = applicationContext,
                    hubConnectionManager = hubConnectionManager
                )

                val useDebugFallback = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
                    intent?.getBooleanExtra("debug_fallback", false) == true
                val initialMode = if (useDebugFallback) BackendMode.LOCAL_GEMINI_FALLBACK else BackendMode.STANDALONE_IN_APP_BACKEND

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

                val provisioningManager = dev.agentic.core.network.hub.BackendProvisioningManager(applicationContext)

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
                    lifecycleManager = lifecycleManager,
                    rpcHandler = rpcHandler,
                    syncManager = syncManager,
                    provisioningManager = provisioningManager,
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
                        val bundleSourceFile = File(filesDir, "jetski-bundle.source")
                        if (provisioningManager.isProvisioned()) {
                            val expectedSourceTag = "${provisioningManager.backendBinary.length()}:${provisioningManager.backendBinary.lastModified()}"
                            val currentSourceTag = runCatching { bundleSourceFile.readText().trim() }.getOrNull()
                            if (modeManager.currentBundle() == null || currentSourceTag != expectedSourceTag) {
                                runCatching {
                                    provisioningManager.backendBinary.inputStream().use { stream ->
                                        modeManager.importBundleFromStream(stream, provisioningManager.backendBinary.name)
                                    }
                                    bundleSourceFile.writeText(expectedSourceTag)
                                    Log.i(TAG, "Synchronized jetski-bundle.zip from provisioned backend ($expectedSourceTag)")
                                }
                            }
                        }
                        if (modeManager.currentBundle() != null) {
                            modeManager.switchToMode(dev.agentic.core.network.jetski.FrontendUiMode.IMPORTED_JETSKI_WEB)
                        }
                        isBundleReadyState.value = true
                    }

                    // Automatically start standalone on-device engine only when already provisioned
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                        if (provisioningManager.isProvisioned()) {
                            runCatching {
                                dev.agentic.core.network.hub.GitWorkspaceManager.materializeGitCredentials(
                                    rootfsDir = provisioningManager.rootfsDir,
                                    pat = secretStorage.getGitPat(),
                                    sshPrivateKey = secretStorage.getSshPrivateKey(),
                                    gitUserName = secretStorage.getGitUserName(),
                                    gitUserEmail = secretStorage.getGitUserEmail()
                                )
                            }
                        }
                        if (rpcHandler.backendMode == BackendMode.STANDALONE_IN_APP_BACKEND && provisioningManager.isProvisioned()) {
                            Log.i(TAG, "Mode B active: auto-starting standalone on-device backend...")
                            val result = lifecycleManager.startBackend()
                            if (result.isSuccess) {
                                Log.i(TAG, "Backend started successfully; triggering immediate first-boot data sync")
                                triggerInitialSessionSync(syncManager)
                            } else if (result.isFailure) {
                                val err = result.exceptionOrNull()
                                Log.w(TAG, "Backend start failed (${err?.message}); keeping standalone backend mode")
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
        val lifecycleManager = runtime.lifecycleManager
        val rpcHandler = runtime.rpcHandler
        val syncManager = runtime.syncManager
        val provisioningManager = runtime.provisioningManager
        val modeManager = runtime.modeManager
        val isBundleReadyState = runtime.isBundleReadyState
        val requestInterceptor = runtime.requestInterceptor
        backendLifecycleManager = lifecycleManager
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

        // Keep foreground service active whenever the on-device backend is starting or running
        // so Android does not throttle or abort language_server's outbound cloud streams.
        lifecycleScope.launch {
            lifecycleManager.backendState.collect { state ->
                when (state) {
                    is LocalBackendLifecycleManager.LocalBackendState.Starting,
                    is LocalBackendLifecycleManager.LocalBackendState.Running -> {
                        dev.agentic.workspace.service.BackendKeepAliveService.start(applicationContext)
                    }
                    is LocalBackendLifecycleManager.LocalBackendState.Stopped,
                    is LocalBackendLifecycleManager.LocalBackendState.Error -> {
                        dev.agentic.workspace.service.BackendKeepAliveService.stop(applicationContext)
                    }
                    else -> Unit
                }
            }
        }

        // Monitor for Google OAuth authorization URLs and launch user browser automatically
        lifecycleScope.launch {
            lifecycleManager.latestAuthUrl.collect { authUrl ->
                if (!authUrl.isNullOrBlank()) {
                    Log.i(TAG, "Received Google OAuth authorization URL: $authUrl")
                    try {
                        dev.agentic.workspace.service.BackendKeepAliveService.start(applicationContext)
                        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(browserIntent)
                        Log.i(TAG, "Successfully launched browser for Google authentication")
                        lifecycleManager.clearAuthUrl()
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to launch browser intent for authorization URL: ${e.message}", e)
                    }
                }
            }
        }

        setContent {
            AgenticTheme {
                val isBundleReady by isBundleReadyState
                if (!isBundleReady) {
                    dev.agentic.workspace.ui.SettingThingsUpLoadingScreen(
                        state = LocalBackendLifecycleManager.LocalBackendState.Starting("Preparing Antigravity workspace...")
                    )
                } else {
                    AppNavigationScaffold(
                        projectRepository = projectRepository,
                        conversationRepository = conversationRepository,
                        secretStorage = secretStorage,
                        modeManager = modeManager,
                        requestInterceptor = requestInterceptor,
                        modelProvider = modelProvider,
                        hubConnectionManager = hubConnectionManager,
                        backendLifecycleManager = lifecycleManager,
                        rpcHandler = rpcHandler,
                        syncManager = syncManager,
                        provisioningManager = provisioningManager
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
        // When returning to app (e.g. from browser authentication), refresh Hub status
        backendLifecycleManager?.let { mgr ->
            if (mgr.isRunning()) {
                lifecycleScope.launch(Dispatchers.IO) {
                    val status = mgr.refreshHubStatus()
                    if (status != null && !status.userName.isNullOrBlank()) {
                        val cfg = dataSyncManager?.let {
                            mgr.let { m -> (m.backendState.value as? LocalBackendLifecycleManager.LocalBackendState.Running)?.hubConfig }
                        }
                        val sessionKey = "${cfg?.host.orEmpty()}:${cfg?.port ?: 0}:${status.userEmail.orEmpty()}"
                        if (sessionKey != lastSyncedSessionKey) {
                            lastSyncedSessionKey = sessionKey
                            Log.i(TAG, "Authenticated user session active: ${status.userName} (${status.userEmail})")
                            dataSyncManager?.let { triggerInitialSessionSync(it) }
                        }
                    }
                }
            }
        }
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
            Log.i(TAG, "MainActivity is finishing; shutting down standalone backend to avoid orphans...")
            dev.agentic.workspace.service.BackendKeepAliveService.stop(applicationContext)
            backendLifecycleManager?.stopBackend()
            sharedRuntime = null
        } else if (isFinishing) {
            Log.i(TAG, "Superseded MainActivity finishing; keeping active backend alive")
        }
    }
}
