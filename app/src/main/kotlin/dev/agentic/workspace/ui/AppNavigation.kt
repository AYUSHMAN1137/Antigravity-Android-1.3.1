package dev.agentic.workspace.ui

import androidx.compose.ui.draw.scale

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Launch
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.agentic.core.data.ConversationRepository
import dev.agentic.core.data.KeystoreSecretStorage
import dev.agentic.core.data.ProjectRepository
import dev.agentic.core.model.Message
import dev.agentic.core.model.Role
import dev.agentic.core.network.hub.BackendMode
import dev.agentic.core.network.hub.BackendProvisioningManager
import dev.agentic.core.network.hub.HubConnectionState
import dev.agentic.core.network.hub.LocalBackendLifecycleManager
import dev.agentic.core.network.hub.RemoteHubConnectionManager
import dev.agentic.core.network.jetski.BundleValidationResult
import dev.agentic.core.network.jetski.FrontendUiMode
import dev.agentic.core.network.jetski.JetskiFrontendModeManager
import dev.agentic.core.network.jetski.JetskiWebViewRequestInterceptor
import dev.agentic.core.network.jetski.LanguageServerGrpcWebHandler
import java.io.File
import dev.agentic.feature.agentmanager.AgentManagerScreen
import dev.agentic.feature.browser.BrowserScreen
import dev.agentic.feature.conversations.ConversationsScreen
import dev.agentic.feature.files.FilesScreen
import dev.agentic.feature.projects.ProjectsScreen
import dev.agentic.feature.settings.SettingsScreen
import dev.agentic.feature.terminal.TerminalScreen
import dev.agentic.model.ModelProvider
import dev.agentic.model.ModelRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class Screen(val route: String, val label: String, val icon: ImageVector) {
    data object Chat : Screen("chat", "Chat", Icons.Default.AutoAwesome)
    data object Projects : Screen("projects", "Projects", Icons.Default.FolderOpen)
    data object Files : Screen("files", "Files", Icons.Default.Code)
    data object Agent : Screen("agent", "Agent", Icons.Default.SmartToy)
    data object Terminal : Screen("terminal", "Terminal", Icons.Default.Terminal)
    data object Browser : Screen("browser", "Browser", Icons.Default.Language)
    data object Settings : Screen("settings", "Settings", Icons.Default.Settings)
}

val bottomNavItems = listOf(
    Screen.Chat,
    Screen.Projects,
    Screen.Files,
    Screen.Agent,
    Screen.Terminal,
    Screen.Settings
)

@Composable
fun AppNavigationScaffold(
    projectRepository: ProjectRepository,
    conversationRepository: ConversationRepository,
    secretStorage: KeystoreSecretStorage,
    modeManager: JetskiFrontendModeManager,
    requestInterceptor: JetskiWebViewRequestInterceptor,
    modelProvider: ModelProvider,
    hubConnectionManager: RemoteHubConnectionManager? = null,
    backendLifecycleManager: LocalBackendLifecycleManager? = null,
    rpcHandler: LanguageServerGrpcWebHandler? = null,
    syncManager: dev.agentic.core.network.hub.HubDataSyncManager? = null,
    provisioningManager: dev.agentic.core.network.hub.BackendProvisioningManager? = null,
    navController: NavHostController = rememberNavController()
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val hostState by modeManager.state.collectAsState()
    val hubConnectionState by (hubConnectionManager?.connectionState ?: kotlinx.coroutines.flow.MutableStateFlow(HubConnectionState.Disconnected)).collectAsState()
    val localBackendState by (backendLifecycleManager?.backendState ?: kotlinx.coroutines.flow.MutableStateFlow(LocalBackendLifecycleManager.LocalBackendState.Stopped)).collectAsState()
    val qemuCompatEnabled by (backendLifecycleManager?.qemuModeEnabled ?: kotlinx.coroutines.flow.MutableStateFlow(false)).collectAsState()
    val latestAuthUrl by (backendLifecycleManager?.latestAuthUrl ?: kotlinx.coroutines.flow.MutableStateFlow(null)).collectAsState()

    val bundlePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    modeManager.importBundleFromStream(
                        inputStream = stream,
                        sourceLabel = uri.lastPathSegment ?: "SAF Document"
                    )
                }
            }
        }
    }

    val triggerImportPicker: () -> Unit = {
        bundlePickerLauncher.launch(arrayOf("*/*"))
    }

    val pendingRouteNavigation = androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<String?>(null)
    }

    var showHostSettingsDialog by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(false)
    }

    val hostPrefs = androidx.compose.runtime.remember {
        context.getSharedPreferences("agy_host_prefs", android.content.Context.MODE_PRIVATE)
    }
    var biometricLockEnabled by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(hostPrefs.getBoolean("biometric_lock_enabled", false))
    }
    var isAppUnlocked by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(!hostPrefs.getBoolean("biometric_lock_enabled", false))
    }

    if (biometricLockEnabled && !isAppUnlocked) {
        BiometricLockOverlay(
            onUnlocked = { isAppUnlocked = true }
        )
        return
    }

    var setupSkipped by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(false)
    }

    var setupCompleted by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(
            provisioningManager?.isProvisioned() == true && hostState.hasValidBundle
        )
    }

    var installedBackendVersion by androidx.compose.runtime.remember {
        mutableStateOf(provisioningManager?.getInstalledBackendVersion())
    }
    var bundleReloadSignal by androidx.compose.runtime.remember { mutableIntStateOf(0) }
    var isUpdatingBackend by androidx.compose.runtime.remember { mutableStateOf(false) }
    var activeSwitchVersionLabel by androidx.compose.runtime.remember { mutableStateOf(BackendProvisioningManager.TARGET_UPSTREAM_VERSION) }
    var updateProgressPercent by androidx.compose.runtime.remember { mutableIntStateOf(0) }
    var updateProgressMessage by androidx.compose.runtime.remember { mutableStateOf("") }
    var updateErrorMessage by androidx.compose.runtime.remember { mutableStateOf<String?>(null) }
    var updateBannerDismissed by androidx.compose.runtime.remember { mutableStateOf(false) }
    var emulateLegacyVersion by androidx.compose.runtime.remember {
        mutableStateOf(hostPrefs.getBoolean("emulate_legacy_version", false))
    }

    androidx.compose.runtime.LaunchedEffect(localBackendState, setupCompleted) {
        if (provisioningManager != null) {
            installedBackendVersion = withContext(Dispatchers.IO) {
                provisioningManager.getInstalledBackendVersion()
            }
        }
    }

    val runningLsVersion = (localBackendState as? LocalBackendLifecycleManager.LocalBackendState.Running)
        ?.lsVersion
        ?.takeIf { it.isNotBlank() && it != "unknown" }
    val realInstalledVersion = installedBackendVersion ?: runningLsVersion
    val effectiveInstalledVersion = if (emulateLegacyVersion) {
        BackendProvisioningManager.LEGACY_2321_VERSION
    } else {
        realInstalledVersion
    }
    val activeBackendMode = rpcHandler?.backendMode ?: BackendMode.STANDALONE_IN_APP_BACKEND
    val isUpdateRequired = activeBackendMode == BackendMode.STANDALONE_IN_APP_BACKEND &&
        hostState.activeMode != FrontendUiMode.REMOTE_HOST &&
        provisioningManager?.isProvisioned() == true &&
        !BackendProvisioningManager.isVersionAtLeast(
            effectiveInstalledVersion,
            BackendProvisioningManager.TARGET_UPSTREAM_VERSION
        )

    val switchRuntimeVersion: (String?, String) -> Unit = { downloadUrlOverride, label ->
        if (!isUpdatingBackend && provisioningManager != null) {
            isUpdatingBackend = true
            activeSwitchVersionLabel = label
            updateErrorMessage = null
            updateBannerDismissed = false
            updateProgressPercent = 5
            updateProgressMessage = "Stopping backend & fetching v$label..."
            coroutineScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        backendLifecycleManager?.stopBackend()
                    }
                    val res = provisioningManager.provision(
                        downloadUrlOverride = downloadUrlOverride,
                        forceRedownload = true
                    ) { prog ->
                        coroutineScope.launch(Dispatchers.Main) {
                            updateProgressPercent = prog.percent.coerceIn(0, 94)
                            updateProgressMessage = "${prog.stage}: ${prog.message}"
                        }
                    }
                    if (res.isSuccess) {
                        val bin = res.getOrThrow()
                        updateProgressPercent = 96
                        updateProgressMessage = "Extracting Antigravity $label web UI..."
                        val importRes = withContext(Dispatchers.IO) {
                            bin.inputStream().use { stream ->
                                modeManager.importBundleFromStream(stream, bin.name)
                            }
                        }
                        if (importRes is BundleValidationResult.Valid) {
                            withContext(Dispatchers.IO) {
                                File(context.filesDir, "jetski-bundle.source").writeText(
                                    "${bin.length()}:${bin.lastModified()}"
                                )
                                installedBackendVersion = provisioningManager.getInstalledBackendVersion() ?: label
                            }
                            if (downloadUrlOverride == null) {
                                emulateLegacyVersion = false
                                hostPrefs.edit().putBoolean("emulate_legacy_version", false).apply()
                            }
                            modeManager.switchToMode(FrontendUiMode.IMPORTED_JETSKI_WEB)
                            updateProgressPercent = 99
                            updateProgressMessage = "Restarting backend v${installedBackendVersion ?: label}..."
                            backendLifecycleManager?.restartBackend()
                            bundleReloadSignal += 1
                        } else {
                            updateErrorMessage = "Failed to extract web UI bundle: $importRes"
                        }
                    } else {
                        updateErrorMessage = res.exceptionOrNull()?.message ?: "Download failed"
                    }
                } catch (e: Exception) {
                    updateErrorMessage = e.message ?: "Runtime switch failed"
                } finally {
                    isUpdatingBackend = false
                }
            }
        }
    }

    val performUpdateToLatest: () -> Unit = {
        switchRuntimeVersion(null, BackendProvisioningManager.TARGET_UPSTREAM_VERSION)
    }

    val performDowngradeToLegacy: () -> Unit = {
        emulateLegacyVersion = false
        hostPrefs.edit().putBoolean("emulate_legacy_version", false).apply()
        switchRuntimeVersion(
            BackendProvisioningManager.LEGACY_2321_BACKEND_URL,
            BackendProvisioningManager.LEGACY_2321_VERSION
        )
    }

    if (provisioningManager != null &&
        !setupSkipped &&
        !setupCompleted &&
        hostState.activeMode != FrontendUiMode.REMOTE_HOST &&
        (!provisioningManager.isProvisioned() || !hostState.hasValidBundle)
    ) {
        SetupWizardScreen(
            provisioningManager = provisioningManager,
            modeManager = modeManager,
            backendLifecycleManager = backendLifecycleManager,
            rpcHandler = rpcHandler,
            secretStorage = secretStorage,
            onSetupComplete = { setupCompleted = true },
            onSkipToFallback = { setupSkipped = true }
        )
        return
    }

    if (localBackendState is LocalBackendLifecycleManager.LocalBackendState.Provisioning ||
        localBackendState is LocalBackendLifecycleManager.LocalBackendState.Starting
    ) {
        SettingThingsUpLoadingScreen(state = localBackendState)
        return
    }

    // When Original Jetski Web Frontend or Remote Host is active, render JetskiWebViewHost as the primary UI
    if (hostState.activeMode == FrontendUiMode.IMPORTED_JETSKI_WEB ||
        hostState.activeMode == FrontendUiMode.REMOTE_HOST
    ) {
        var codeSyntaxTheme by androidx.compose.runtime.remember { mutableStateOf(hostPrefs.getString("code_syntax_theme", "Default") ?: "Default") }
        var layoutEmulation by androidx.compose.runtime.remember { mutableStateOf(hostPrefs.getString("layout_emulation", "Auto") ?: "Auto") }
        var showWebPreview by androidx.compose.runtime.remember { mutableStateOf(false) }
        var webPreviewUrl by androidx.compose.runtime.remember { mutableStateOf("http://127.0.0.1:3000") }
        var forwardedPorts by androidx.compose.runtime.remember {
            val saved = hostPrefs.getString("forwarded_ports", null)
                ?.split(",")
                ?.mapNotNull { it.trim().toIntOrNull() }
                ?.filter { it in 1..65535 }
                ?.distinct()
                ?.takeIf { it.isNotEmpty() }
            mutableStateOf(saved ?: dev.agentic.feature.browser.DEFAULT_FORWARDED_PORTS)
        }
        fun persistPorts(next: List<Int>) {
            forwardedPorts = next
            hostPrefs.edit().putString("forwarded_ports", next.joinToString(",")).apply()
        }
        var safSyncTreeUri by androidx.compose.runtime.remember { mutableStateOf(hostPrefs.getString("saf_sync_tree_uri", null)) }
        var safSyncStatusText by androidx.compose.runtime.remember { mutableStateOf<String?>(null) }
        val workspaceRootDir = androidx.compose.runtime.remember(context) { File(context.filesDir, "workspace") }
        val safTreePickerLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
            contract = androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
        ) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
                safSyncTreeUri = uri.toString()
                hostPrefs.edit().putString("saf_sync_tree_uri", uri.toString()).apply()
                safSyncStatusText = "Folder linked"
            }
        }
        val agprojExportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
            contract = androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip")
        ) { uri ->
            if (uri != null) {
                coroutineScope.launch(Dispatchers.IO) {
                    val tmpZip = File(context.cacheDir, "export_${System.currentTimeMillis()}.agproj")
                    val res = runCatching {
                        val stats = dev.agentic.core.network.hub.GitWorkspaceManager.exportWorkspaceArchive(workspaceRootDir, tmpZip)
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            tmpZip.inputStream().use { it.copyTo(out) }
                        }
                        stats
                    }
                    tmpZip.delete()
                    withContext(Dispatchers.Main) {
                        safSyncStatusText = res.fold(
                            onSuccess = { "Exported ${it.fileCount} files (${it.totalBytes / 1024} KB)" },
                            onFailure = { "Export failed: ${it.message}" }
                        )
                    }
                }
            }
        }
        val agprojImportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
            contract = androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                coroutineScope.launch(Dispatchers.IO) {
                    val tmpZip = File(context.cacheDir, "import_${System.currentTimeMillis()}.agproj")
                    val res = runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            tmpZip.outputStream().use { input.copyTo(it) }
                        }
                        dev.agentic.core.network.hub.GitWorkspaceManager.importWorkspaceArchive(tmpZip, workspaceRootDir)
                    }
                    tmpZip.delete()
                    withContext(Dispatchers.Main) {
                        safSyncStatusText = res.fold(
                            onSuccess = { "Imported ${it.fileCount} files into workspace/" },
                            onFailure = { "Import failed: ${it.message}" }
                        )
                    }
                }
            }
        }
        val act = context as? android.app.Activity
        androidx.compose.runtime.LaunchedEffect(layoutEmulation) {
            act?.requestedOrientation = when (layoutEmulation) {
                "Foldable", "Tablet" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                "Phone" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        var isGitAccountLinked by androidx.compose.runtime.remember(showHostSettingsDialog) {
            mutableStateOf(
                !secretStorage.getGitPat().isNullOrBlank() ||
                    !secretStorage.getSshPrivateKey().isNullOrBlank()
            )
        }
        var showPostUpdateGitSignInDialog by androidx.compose.runtime.remember { mutableStateOf(false) }
        var requestedGitLoginReason by androidx.compose.runtime.remember { mutableStateOf<String?>(null) }

        Box(modifier = Modifier.fillMaxSize()) {
            JetskiWebViewHost(
                requestInterceptor = requestInterceptor,
                remoteHostUrl = if (hostState.activeMode == FrontendUiMode.REMOTE_HOST) {
                    hostState.remoteHostUrl
                } else {
                    null
                },
                backendLifecycleManager = backendLifecycleManager,
                rpcHandler = rpcHandler,
                codeSyntaxTheme = codeSyntaxTheme,
                layoutEmulation = layoutEmulation,
                reloadSignal = bundleReloadSignal,
                showWebPreview = showWebPreview,
                webPreviewUrl = webPreviewUrl,
                forwardedPorts = forwardedPorts,
                isGitLinked = isGitAccountLinked,
                onRequestGitLogin = { reason ->
                    if (!isGitAccountLinked && !showPostUpdateGitSignInDialog) {
                        requestedGitLoginReason = reason
                    }
                },
                onAddForwardedPort = { port ->
                    if (port !in forwardedPorts) persistPorts(forwardedPorts + port)
                },
                onOpenWebPreview = { url ->
                    webPreviewUrl = url
                    showWebPreview = true
                },
                onCloseWebPreview = {
                    showWebPreview = false
                },
                onOpenHostControls = {
                    showHostSettingsDialog = true
                },
                onSwitchToFallbackMode = {
                    pendingRouteNavigation.value = null
                    modeManager.switchToMode(FrontendUiMode.NATIVE_JETBOX_FALLBACK)
                }
            )

            if (isUpdateRequired || isUpdatingBackend || updateErrorMessage != null) {
                Surface(
                    color = Color(0xFF191919),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, if (updateErrorMessage != null) Color(0xFFDE5555) else Color(0xFF4285F4)),
                    tonalElevation = 6.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = if (updateErrorMessage != null) Color(0xFFDE5555) else Color(0xFFFFB74D),
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = if (isUpdatingBackend) {
                                    "Switching Antigravity to v$activeSwitchVersionLabel"
                                } else {
                                    "Migration Required: Antigravity ${BackendProvisioningManager.TARGET_UPSTREAM_VERSION}"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White
                            )
                        }
                        if (isUpdatingBackend) {
                            Text(
                                text = updateProgressMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFCCCCCC)
                            )
                            LinearProgressIndicator(
                                progress = { (updateProgressPercent / 100f).coerceIn(0f, 1f) },
                                color = Color(0xFF4285F4),
                                trackColor = Color(0xFF272727),
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            val currentLabel = effectiveInstalledVersion ?: "older version"
                            Text(
                                text = updateErrorMessage
                                    ?: "You are currently on $currentLabel. Please migrate to ${BackendProvisioningManager.TARGET_UPSTREAM_VERSION} to continue.",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (updateErrorMessage != null) Color(0xFFDE5555) else Color(0xFFCCCCCC)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = performUpdateToLatest,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFF4285F4),
                                        contentColor = Color.White
                                    ),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Migrate to ${BackendProvisioningManager.TARGET_UPSTREAM_VERSION}")
                                }
                            }
                        }
                    }
                }
            }

            var permStatus by androidx.compose.runtime.remember {
                mutableStateOf(dev.agentic.core.designsystem.AppPermissionsHelper.getStatus(context))
            }
            var permsPromptDismissed by androidx.compose.runtime.remember {
                mutableStateOf(hostPrefs.getBoolean("perms_prompt_dismissed_v130", false))
            }

            val postUpdatePermsLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions()
            ) {
                val updated = dev.agentic.core.designsystem.AppPermissionsHelper.getStatus(context)
                permStatus = updated
                if (!updated.hasAllFilesAccess) {
                    dev.agentic.core.designsystem.AppPermissionsHelper.launchAllFilesAccessSettings(context)
                }
            }

            val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
            androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
                val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                        permStatus = dev.agentic.core.designsystem.AppPermissionsHelper.getStatus(context)
                        isGitAccountLinked = !secretStorage.getGitPat().isNullOrBlank() ||
                            !secretStorage.getSshPrivateKey().isNullOrBlank()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(obs)
                onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
            }

            val showPermsPopup = !showHostSettingsDialog &&
                !isUpdatingBackend &&
                !(isUpdateRequired && !updateBannerDismissed) &&
                !permStatus.allGranted &&
                !permsPromptDismissed

            if (showPermsPopup) {
                Dialog(onDismissRequest = {
                    permsPromptDismissed = true
                    hostPrefs.edit().putBoolean("perms_prompt_dismissed_v130", true).apply()
                }) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF191919),
                        border = BorderStroke(1.dp, Color(0xFF4285F4).copy(alpha = 0.6f))
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "Needed Permissions",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White
                            )
                            Text(
                                text = "Turn on all needed permissions so Antigravity on Mobile can run smoothly?",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFFCCCCCC)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        permsPromptDismissed = true
                                        hostPrefs.edit().putBoolean("perms_prompt_dismissed_v130", true).apply()
                                    },
                                    border = BorderStroke(1.dp, Color(0xFF333333)),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Close", color = Color(0xFFCCCCCC))
                                }
                                Button(
                                    onClick = {
                                        val missing = dev.agentic.core.designsystem.AppPermissionsHelper.missingRuntimePermissions(context)
                                        if (missing.isNotEmpty()) {
                                            postUpdatePermsLauncher.launch(missing)
                                        } else if (!permStatus.hasAllFilesAccess) {
                                            dev.agentic.core.designsystem.AppPermissionsHelper.launchAllFilesAccessSettings(context)
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFF4285F4),
                                        contentColor = Color.White
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Turn on permissions")
                                }
                            }
                        }
                    }
                }
            }

            val activeGitPromptReason = requestedGitLoginReason
            if (activeGitPromptReason != null &&
                !showHostSettingsDialog &&
                !isUpdatingBackend &&
                !showPermsPopup &&
                !showPostUpdateGitSignInDialog &&
                !isGitAccountLinked
            ) {
                Dialog(onDismissRequest = { requestedGitLoginReason = null }) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF191919),
                        border = BorderStroke(1.dp, Color(0xFF4285F4).copy(alpha = 0.6f))
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "Git Login Required",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White
                            )
                            Text(
                                text = "$activeGitPromptReason needs your Git credentials in PRoot so authentication works automatically.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFFCCCCCC)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { requestedGitLoginReason = null },
                                    border = BorderStroke(1.dp, Color(0xFF333333)),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Not Now", color = Color(0xFFCCCCCC))
                                }
                                Button(
                                    onClick = {
                                        requestedGitLoginReason = null
                                        showPostUpdateGitSignInDialog = true
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFF4285F4),
                                        contentColor = Color.White
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Log in to Git")
                                }
                            }
                        }
                    }
                }
            }

            var availableAppUpdate by androidx.compose.runtime.remember { mutableStateOf<GitHubReleaseUpdate?>(null) }
            var updatePromptDismissed by androidx.compose.runtime.remember { mutableStateOf(false) }
            var isDownloadingAppUpdate by androidx.compose.runtime.remember { mutableStateOf(false) }
            var appUpdateProgress by androidx.compose.runtime.remember { mutableIntStateOf(0) }
            var appUpdateError by androidx.compose.runtime.remember { mutableStateOf<String?>(null) }

            androidx.compose.runtime.LaunchedEffect(Unit) {
                val found = AppReleaseUpdater.checkForLatestStableRelease(context)
                if (found != null) {
                    availableAppUpdate = found
                }
            }

            val pendingAppUpdate = availableAppUpdate
            if (pendingAppUpdate != null &&
                !updatePromptDismissed &&
                !showHostSettingsDialog &&
                !isUpdatingBackend &&
                !(isUpdateRequired && !updateBannerDismissed) &&
                !showPermsPopup &&
                !showPostUpdateGitSignInDialog &&
                activeGitPromptReason == null
            ) {
                AppUpdateAvailableDialog(
                    update = pendingAppUpdate,
                    isDownloading = isDownloadingAppUpdate,
                    downloadProgress = appUpdateProgress,
                    errorMessage = appUpdateError,
                    onUpdateLater = {
                        updatePromptDismissed = true
                        appUpdateError = null
                    },
                    onUpdateNow = {
                        isDownloadingAppUpdate = true
                        appUpdateProgress = 0
                        appUpdateError = null
                        coroutineScope.launch {
                            val res = AppReleaseUpdater.downloadAndLaunchInstaller(
                                context = context,
                                update = pendingAppUpdate,
                                onProgress = { p -> appUpdateProgress = p }
                            )
                            isDownloadingAppUpdate = false
                            res.onFailure { err ->
                                appUpdateError = err.message ?: "Download failed"
                            }
                        }
                    }
                )
            }

            if (showPostUpdateGitSignInDialog) {
                dev.agentic.core.designsystem.GitAccountSignInDialog(
                    onDismiss = { showPostUpdateGitSignInDialog = false },
                    onSignedIn = { acct ->
                        secretStorage.saveGitPat(acct.pat)
                        secretStorage.saveGitUserIdentity(acct.userName, acct.userEmail)
                        isGitAccountLinked = true
                        requestedGitLoginReason = null
                        showPostUpdateGitSignInDialog = false
                        coroutineScope.launch(Dispatchers.IO) {
                            provisioningManager?.let { pm ->
                                if (pm.isProvisioned()) {
                                    dev.agentic.core.network.hub.GitWorkspaceManager.materializeGitCredentials(
                                        rootfsDir = pm.rootfsDir,
                                        pat = secretStorage.getGitPat(),
                                        sshPrivateKey = secretStorage.getSshPrivateKey(),
                                        gitUserName = secretStorage.getGitUserName(),
                                        gitUserEmail = secretStorage.getGitUserEmail()
                                    )
                                }
                            }
                        }
                    }
                )
            }

            if (showHostSettingsDialog) {
                Dialog(
                    onDismissRequest = { showHostSettingsDialog = false },
                    properties = DialogProperties(usePlatformDefaultWidth = false)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        SettingsScreen(
                            onClose = { showHostSettingsDialog = false },
                            codeSyntaxTheme = codeSyntaxTheme,
                            onCodeSyntaxThemeChange = { theme ->
                                codeSyntaxTheme = theme
                                hostPrefs.edit().putString("code_syntax_theme", theme).apply()
                            },
                            biometricLockEnabled = biometricLockEnabled,
                            onBiometricLockChange = { enabled ->
                                biometricLockEnabled = enabled
                                isAppUnlocked = true
                                hostPrefs.edit().putBoolean("biometric_lock_enabled", enabled).apply()
                            },
                            layoutEmulation = layoutEmulation,
                            onLayoutEmulationChange = { mode ->
                                layoutEmulation = mode
                                hostPrefs.edit().putString("layout_emulation", mode).apply()
                            },
                            onTestNotification = {
                                val nm = androidx.core.content.ContextCompat.getSystemService(context, android.app.NotificationManager::class.java)
                                val hasPerm = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU ||
                                    androidx.core.content.ContextCompat.checkSelfPermission(
                                        context,
                                        android.Manifest.permission.POST_NOTIFICATIONS
                                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                if (!hasPerm) {
                                    android.widget.Toast.makeText(context, "Grant notification permission in Android Settings", android.widget.Toast.LENGTH_SHORT).show()
                                    runCatching {
                                        context.startActivity(
                                            android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                                putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                        )
                                    }
                                } else if (nm != null) {
                                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                        nm.createNotificationChannel(
                                            android.app.NotificationChannel(
                                                "antigravity_alerts_v2",
                                                "Antigravity Alerts",
                                                android.app.NotificationManager.IMPORTANCE_HIGH
                                            )
                                        )
                                    }
                                    val launchIntent = android.content.Intent(context, dev.agentic.workspace.MainActivity::class.java).apply {
                                        flags = android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    }
                                    val pi = android.app.PendingIntent.getActivity(
                                        context,
                                        99,
                                        launchIntent,
                                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                                    )
                                    val notif = androidx.core.app.NotificationCompat.Builder(context, "antigravity_alerts_v2")
                                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                                        .setContentTitle("Antigravity")
                                        .setContentText("Test notification: AI response ready!")
                                        .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                                        .setAutoCancel(true)
                                        .setContentIntent(pi)
                                        .build()
                                    nm.notify(9901, notif)
                                    android.widget.Toast.makeText(context, "Test alert sent!", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            },
                            onTestShareSheet = {
                                val sample = "Shared test snippet from Android Share Sheet"
                                dev.agentic.workspace.MainActivity.pendingShareText = sample
                                dev.agentic.workspace.MainActivity.shareTextFlow.tryEmit(sample)
                                showHostSettingsDialog = false
                            },
                            onToggleKeepAliveService = {
                                if (dev.agentic.workspace.service.BackendKeepAliveService.isServiceRunning) {
                                    dev.agentic.workspace.service.BackendKeepAliveService.stop(context)
                                } else {
                                    dev.agentic.workspace.service.BackendKeepAliveService.start(context)
                                }
                            },
                            secretStorage = secretStorage,
                            activeUiModeLabel = hostState.activeMode.displayTitle,
                            hasValidBundle = hostState.hasValidBundle,
                            bundleStatusText = hostState.statusMessage,
                            bundleErrorText = hostState.lastValidationError,
                            remoteHostUrl = hostState.remoteHostUrl,
                            backendMode = rpcHandler?.backendMode ?: BackendMode.STANDALONE_IN_APP_BACKEND,
                            hubConnectionState = hubConnectionState,
                            localBackendState = localBackendState,
                            latestAuthUrl = latestAuthUrl,
                            qemuCompatEnabled = qemuCompatEnabled,
                            onQemuCompatChange = { enabled ->
                                backendLifecycleManager?.setQemuCompatibilityEnabled(enabled)
                                if (backendLifecycleManager?.isRunning() == true) {
                                    coroutineScope.launch {
                                        backendLifecycleManager.restartBackend()
                                    }
                                }
                            },
                            onBackendModeChange = { mode ->
                                rpcHandler?.setBackendMode(mode)
                                when (mode) {
                                    BackendMode.STANDALONE_IN_APP_BACKEND -> {
                                        coroutineScope.launch {
                                            if (backendLifecycleManager?.isRunning() != true) {
                                                backendLifecycleManager?.startBackend()
                                            } else {
                                                backendLifecycleManager.refreshHubStatus()
                                            }
                                            syncManager?.syncAll()
                                        }
                                        bundleReloadSignal++
                                    }
                                    BackendMode.LOCAL_GEMINI_FALLBACK -> {
                                        bundleReloadSignal++
                                    }
                                    BackendMode.ORIGINAL_DESKTOP_HUB -> {
                                        if (hubConnectionState is HubConnectionState.Connected) {
                                            coroutineScope.launch { syncManager?.syncAll() }
                                            bundleReloadSignal++
                                        }
                                    }
                                }
                            },
                            onStartLocalBackend = {
                                coroutineScope.launch {
                                    backendLifecycleManager?.startBackend()
                                }
                            },
                            onStopLocalBackend = {
                                backendLifecycleManager?.stopBackend()
                            },
                            onRestartLocalBackend = {
                                coroutineScope.launch {
                                    backendLifecycleManager?.restartBackend()
                                }
                            },
                            onSignInGoogle = {
                                coroutineScope.launch {
                                    val res = hubConnectionManager?.login("{\"isGcpTos\": true}")
                                    android.util.Log.i("AppNavigation", "Login RPC result: $res")
                                    syncManager?.syncAll()
                                }
                            },
                            onRefreshAccountStatus = {
                                coroutineScope.launch {
                                    val status = backendLifecycleManager?.refreshHubStatus()
                                    android.util.Log.i("AppNavigation", "Refreshed account status: ${status?.userName} (${status?.userEmail})")
                                    syncManager?.syncAll()
                                }
                            },
                            onOpenAuthUrl = { url ->
                                try {
                                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (e: Exception) {
                                    android.util.Log.e("AppNavigation", "Failed to launch browser: ${e.message}")
                                }
                            },
                            initialHubHost = hostPrefs.getString("desktop_hub_host", "10.0.2.2") ?: "10.0.2.2",
                            initialHubPort = hostPrefs.getInt("desktop_hub_port", 57734).toString(),
                            initialHubUseTls = hostPrefs.getBoolean("desktop_hub_tls", false),
                            forwardedPorts = forwardedPorts,
                            onAddForwardedPort = { port ->
                                if (port !in forwardedPorts) persistPorts(forwardedPorts + port)
                            },
                            onRemoveForwardedPort = { port ->
                                persistPorts(forwardedPorts.filterNot { it == port })
                            },
                            onOpenWebPreview = { url ->
                                webPreviewUrl = url
                                showWebPreview = true
                            },
                            onSyncGitCredentialsToRootfs = {
                                coroutineScope.launch(Dispatchers.IO) {
                                    provisioningManager?.let { pm ->
                                        if (pm.isProvisioned()) {
                                            dev.agentic.core.network.hub.GitWorkspaceManager.materializeGitCredentials(
                                                rootfsDir = pm.rootfsDir,
                                                pat = secretStorage.getGitPat(),
                                                sshPrivateKey = secretStorage.getSshPrivateKey(),
                                                gitUserName = secretStorage.getGitUserName(),
                                                gitUserEmail = secretStorage.getGitUserEmail()
                                            )
                                        }
                                    }
                                }
                            },
                            safSyncTreeUri = safSyncTreeUri,
                            safSyncStatusText = safSyncStatusText,
                            onPickSafSyncFolder = { safTreePickerLauncher.launch(null) },
                            onRunSafSync = {
                                val treeStr = safSyncTreeUri
                                if (!treeStr.isNullOrBlank()) {
                                    coroutineScope.launch(Dispatchers.IO) {
                                        val res = runCatching {
                                            dev.agentic.core.network.hub.WorkspaceSafSyncManager.syncBidirectional(
                                                context = context,
                                                localWorkspaceDir = workspaceRootDir,
                                                treeUri = android.net.Uri.parse(treeStr)
                                            )
                                        }
                                        withContext(Dispatchers.Main) {
                                            safSyncStatusText = res.fold(
                                                onSuccess = { "Synced: ${it.pushedFiles} pushed, ${it.pulledFiles} pulled, ${it.skippedFiles} unchanged" },
                                                onFailure = { "SAF sync failed: ${it.message}" }
                                            )
                                        }
                                    }
                                }
                            },
                            onExportAgproj = { agprojExportLauncher.launch("antigravity-workspace.agproj") },
                            onImportAgproj = { agprojImportLauncher.launch(arrayOf("*/*")) },
                            onConnectDesktopHub = { config ->
                                hostPrefs.edit()
                                    .putString("desktop_hub_host", config.host)
                                    .putInt("desktop_hub_port", config.port)
                                    .putBoolean("desktop_hub_tls", config.useTls)
                                    .apply()
                                coroutineScope.launch {
                                    val res = hubConnectionManager?.connect(config)
                                    if (res?.isSuccess == true) {
                                        syncManager?.syncAll()
                                        bundleReloadSignal++
                                    }
                                }
                            },
                            onDisconnectDesktopHub = {
                                hubConnectionManager?.disconnect()
                            },
                            onImportBundleClick = triggerImportPicker,
                            onLaunchJetskiWebClick = {
                                showHostSettingsDialog = false
                                modeManager.switchToMode(FrontendUiMode.IMPORTED_JETSKI_WEB)
                            },
                            onClearBundleClick = {
                                modeManager.clearImportedBundle()
                            },
                            onConnectRemoteHost = { url ->
                                modeManager.activateRemoteHost(url)
                            },
                            onDisableRemoteHost = {
                                modeManager.disableRemoteHost()
                            },
                            installedBackendVersion = effectiveInstalledVersion,
                            targetUpstreamVersion = BackendProvisioningManager.TARGET_UPSTREAM_VERSION,
                            isUpdateRequired = isUpdateRequired,
                            isUpdatingBackend = isUpdatingBackend,
                            updateProgressPercent = updateProgressPercent,
                            updateProgressMessage = updateProgressMessage,
                            updateErrorMessage = updateErrorMessage,
                            onUpdateBackendClick = if (provisioningManager != null) performUpdateToLatest else null,
                            emulateLegacyVersion = emulateLegacyVersion,
                            onEmulateLegacyVersionChange = { enabled ->
                                emulateLegacyVersion = enabled
                                if (enabled) updateBannerDismissed = false
                                hostPrefs.edit().putBoolean("emulate_legacy_version", enabled).apply()
                            },
                            onDowngradeToLegacyClick = if (provisioningManager != null) {
                                {
                                    showHostSettingsDialog = false
                                    performDowngradeToLegacy()
                                }
                            } else null,
                            onPreviewAppUpdateDialog = {
                                showHostSettingsDialog = false
                                updatePromptDismissed = false
                                appUpdateError = null
                                coroutineScope.launch {
                                    val found = AppReleaseUpdater.checkForLatestStableRelease(
                                        context = context,
                                        overrideCurrentVersion = "1.2.0"
                                    )
                                    if (found != null) {
                                        availableAppUpdate = found
                                    } else {
                                        android.widget.Toast.makeText(
                                            context,
                                            "No published GitHub latest release with an APK found.",
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
        return
    }

    androidx.compose.runtime.LaunchedEffect(pendingRouteNavigation.value) {
        val route = pendingRouteNavigation.value ?: return@LaunchedEffect
        while (runCatching { navController.graph }.isFailure) {
            kotlinx.coroutines.yield()
        }
        pendingRouteNavigation.value = null
        navController.navigate(route) {
            launchSingleTop = true
        }
    }

    // Clean-Room Native Jetbox Fallback UI Mode
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    Scaffold(
        topBar = {
            Surface(
                color = Color(0xFF161616),
                contentColor = Color(0xFFCCCCCC),
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.statusBars)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "UI Mode: ${hostState.activeMode.displayTitle}",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFF007ACC),
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = hostState.lastValidationError ?: hostState.statusMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (hostState.lastValidationError != null) {
                                Color(0xFFF14C4C)
                            } else {
                                Color(0xFF888888)
                            },
                            maxLines = 2
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (hostState.hasValidBundle) {
                            Button(
                                onClick = {
                                    modeManager.switchToMode(FrontendUiMode.IMPORTED_JETSKI_WEB)
                                }
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Launch, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Jetski Web")
                            }
                        } else {
                            OutlinedButton(onClick = triggerImportPicker) {
                                Icon(Icons.Default.FileOpen, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Import Bundle")
                            }
                        }
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                bottomNavItems.forEach { screen ->
                    val selected = currentRoute == screen.route
                    NavigationBarItem(
                        icon = { Icon(screen.icon, contentDescription = screen.label) },
                        label = { Text(screen.label) },
                        selected = selected,
                        onClick = {
                            if (currentRoute != screen.route) {
                                navController.navigate(screen.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        },
                        colors = NavigationBarItemDefaults.colors(
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            selectedTextColor = MaterialTheme.colorScheme.primary
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Chat.route,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            composable(Screen.Chat.route) {
                ConversationsScreen(
                    conversationRepository = conversationRepository,
                    onImportBundleClick = triggerImportPicker,
                    onSyncClick = if (syncManager != null) {
                        {
                            coroutineScope.launch {
                                syncManager.syncAll()
                            }
                        }
                    } else null,
                    onSendPrompt = { promptText ->
                        withContext(Dispatchers.IO) {
                            try {
                                val resp = modelProvider.streamCompletion(
                                    request = ModelRequest(
                                        modelId = "gemini-3.8-flash",
                                        messages = listOf(
                                            Message(
                                                id = "user-msg",
                                                conversationId = "conv-welcome",
                                                role = Role.USER,
                                                content = promptText
                                            )
                                        )
                                    ),
                                    tools = emptyList(),
                                    onDelta = {}
                                )
                                resp.text
                            } catch (e: Exception) {
                                "Authentication or Model Provider Error: ${e.message}. Configure your Gemini API key in Settings."
                            }
                        }
                    }
                )
            }
            composable(Screen.Projects.route) {
                ProjectsScreen(projectRepository = projectRepository)
            }
            composable(Screen.Files.route) {
                FilesScreen()
            }
            composable(Screen.Agent.route) {
                AgentManagerScreen()
            }
            composable(Screen.Terminal.route) {
                TerminalScreen(isHostConnected = hostState.activeMode == FrontendUiMode.REMOTE_HOST)
            }
            composable(Screen.Browser.route) {
                BrowserScreen()
            }
            composable(Screen.Settings.route) {
                SettingsScreen(
                    secretStorage = secretStorage,
                    activeUiModeLabel = hostState.activeMode.displayTitle,
                    hasValidBundle = hostState.hasValidBundle,
                    bundleStatusText = hostState.statusMessage,
                    bundleErrorText = hostState.lastValidationError,
                    remoteHostUrl = hostState.remoteHostUrl,
                    backendMode = rpcHandler?.backendMode ?: BackendMode.STANDALONE_IN_APP_BACKEND,
                    hubConnectionState = hubConnectionState,
                    localBackendState = localBackendState,
                    latestAuthUrl = latestAuthUrl,
                    qemuCompatEnabled = qemuCompatEnabled,
                    onQemuCompatChange = { enabled ->
                        backendLifecycleManager?.setQemuCompatibilityEnabled(enabled)
                        if (backendLifecycleManager?.isRunning() == true) {
                            coroutineScope.launch {
                                backendLifecycleManager.restartBackend()
                            }
                        }
                    },
                    onBackendModeChange = { mode ->
                        rpcHandler?.setBackendMode(mode)
                        if (mode == BackendMode.STANDALONE_IN_APP_BACKEND && backendLifecycleManager?.isRunning() != true) {
                            coroutineScope.launch {
                                backendLifecycleManager?.startBackend()
                            }
                        }
                    },
                    onStartLocalBackend = {
                        coroutineScope.launch {
                            backendLifecycleManager?.startBackend()
                        }
                    },
                    onStopLocalBackend = {
                        backendLifecycleManager?.stopBackend()
                    },
                    onRestartLocalBackend = {
                        coroutineScope.launch {
                            backendLifecycleManager?.restartBackend()
                        }
                    },
                    onSignInGoogle = {
                        coroutineScope.launch {
                            val res = hubConnectionManager?.login("{\"isGcpTos\": true}")
                            android.util.Log.i("AppNavigation", "Login RPC result: $res")
                            syncManager?.syncAll()
                        }
                    },
                    onRefreshAccountStatus = {
                        coroutineScope.launch {
                            val status = backendLifecycleManager?.refreshHubStatus()
                            android.util.Log.i("AppNavigation", "Refreshed account status: ${status?.userName} (${status?.userEmail})")
                            syncManager?.syncAll()
                        }
                    },
                    onOpenAuthUrl = { url ->
                        try {
                            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            android.util.Log.e("AppNavigation", "Failed to launch browser: ${e.message}")
                        }
                    },
                            initialHubHost = hostPrefs.getString("desktop_hub_host", "10.0.2.2") ?: "10.0.2.2",
                            initialHubPort = hostPrefs.getInt("desktop_hub_port", 57734).toString(),
                            initialHubUseTls = hostPrefs.getBoolean("desktop_hub_tls", false),
                    onConnectDesktopHub = { config ->
                        hostPrefs.edit()
                            .putString("desktop_hub_host", config.host)
                            .putInt("desktop_hub_port", config.port)
                            .putBoolean("desktop_hub_tls", config.useTls)
                            .apply()
                        coroutineScope.launch {
                            val res = hubConnectionManager?.connect(config)
                            if (res?.isSuccess == true) {
                                syncManager?.syncAll()
                            }
                        }
                    },
                    onDisconnectDesktopHub = {
                        hubConnectionManager?.disconnect()
                    },
                    onImportBundleClick = triggerImportPicker,
                    onLaunchJetskiWebClick = {
                        modeManager.switchToMode(FrontendUiMode.IMPORTED_JETSKI_WEB)
                    },
                    onClearBundleClick = {
                        modeManager.clearImportedBundle()
                    },
                    onConnectRemoteHost = { url ->
                        modeManager.activateRemoteHost(url)
                    },
                    onDisableRemoteHost = {
                        modeManager.disableRemoteHost()
                    }
                )
            }
        }
    }
}

@Composable
fun SettingThingsUpLoadingScreen(
    state: LocalBackendLifecycleManager.LocalBackendState
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF000000))
    ) {
        val googleSans = rememberGoogleSansFamilies()

        val percent = when (state) {
            is LocalBackendLifecycleManager.LocalBackendState.Provisioning -> state.percent.coerceIn(0, 100)
            is LocalBackendLifecycleManager.LocalBackendState.Starting -> 90
            else -> 100
        }

        val animatedProgress by androidx.compose.animation.core.animateFloatAsState(
            targetValue = percent / 100f,
            animationSpec = androidx.compose.animation.core.tween(durationMillis = 400),
            label = "startupProgress"
        )

        val estimatedWaitSec = when {
            percent < 30 -> 15
            percent < 70 -> 8
            percent < 90 -> 4
            else -> 2
        }

        val stageMessage = when (state) {
            is LocalBackendLifecycleManager.LocalBackendState.Provisioning -> {
                val msg = state.message.takeIf { it.isNotBlank() } ?: "Preparing workspace..."
                if (state.stage.isNotBlank()) "$msg â€¢ ${state.stage}" else msg
            }
            is LocalBackendLifecycleManager.LocalBackendState.Starting -> "Starting engine..."
            else -> "Finalizing..."
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 32.dp)
        ) {
            androidx.compose.foundation.Image(
                painter = androidx.compose.ui.res.painterResource(id = dev.agentic.workspace.R.mipmap.ic_launcher_foreground),
                contentDescription = "Antigravity Logo",
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier
                    .size(64.dp)
                    .scale(1.62f)
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "ANTIGRAVITY",
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontFamily = googleSans.bold,
                    letterSpacing = 4.5.sp
                ),
                color = Color.White
            )
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "Loading...",
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = googleSans.medium
                ),
                color = Color(0xFFE2E8F0)
            )
            Spacer(modifier = Modifier.height(16.dp))
            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth(0.75f)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = Color(0xFF4285F4),
                trackColor = Color(0xFF202124)
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "$percent% â€¢ Estimated wait: ~$estimatedWaitSec sec",
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = googleSans.medium
                ),
                color = Color(0xFF9AA0A6)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stageMessage,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = googleSans.regular
                ),
                color = Color(0xFF70757A),
                textAlign = TextAlign.Center
            )
        }

        CyclingLoadingTip(
            fontFamily = googleSans.regular,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 28.dp)
        )
    }
}

@Composable
private fun BiometricLockOverlay(
    onUnlocked: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var errorText by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }

    val triggerPrompt: () -> Unit = {
        errorText = null
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            try {
                val builder = android.hardware.biometrics.BiometricPrompt.Builder(context)
                    .setTitle("Unlock Antigravity")
                    .setSubtitle("Verify your identity to open your workspace")
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    builder.setAllowedAuthenticators(
                        android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                            android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                } else {
                    @Suppress("DEPRECATION")
                    builder.setDeviceCredentialAllowed(true)
                }
                builder.build().authenticate(
                    android.os.CancellationSignal(),
                    context.mainExecutor,
                    object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?) {
                            onUnlocked()
                        }
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            if (errorCode == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS ||
                                errorCode == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT
                            ) {
                                onUnlocked()
                            } else {
                                errorText = errString?.toString() ?: "Authentication canceled"
                            }
                        }
                    }
                )
            } catch (e: Exception) {
                errorText = e.message
            }
        } else {
            onUnlocked()
        }
    }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        triggerPrompt()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF101010)),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                tint = Color(0xFF4285F4),
                modifier = Modifier.size(48.dp)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "Antigravity Locked",
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = errorText ?: "Authenticate to access your workspace",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF888888),
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(20.dp))
            androidx.compose.material3.Button(
                onClick = triggerPrompt,
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF4285F4),
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Unlock")
            }
        }
    }
}
