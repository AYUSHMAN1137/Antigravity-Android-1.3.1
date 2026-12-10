package dev.agentic.feature.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Launch
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentic.core.data.KeystoreSecretStorage
import dev.agentic.core.network.hub.BackendMode
import dev.agentic.core.network.hub.DesktopHubConfig
import dev.agentic.core.network.hub.DesktopHubDiscovery
import dev.agentic.core.network.hub.HubConnectionState
import dev.agentic.core.network.hub.LocalBackendLifecycleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val AgBackground = Color(0xFF101010)
private val AgCard = Color(0xFF191919)
private val AgCardBorder = Color(0xFF222222)
private val AgMutedSurface = Color(0xFF151515)
private val AgSecondary = Color(0xFF272727)
private val AgForeground = Color(0xFFCCCCCC)
private val AgMutedText = Color(0xFF888888)
private val AgSubtleText = Color(0xFF6E6E6E)
private val AgAccentBlue = Color(0xFF4285F4)
private val AgSuccess = Color(0xFF4EC9B0)
private val AgError = Color(0xFFDE5555)

@Composable
fun SettingsScreen(
    secretStorage: KeystoreSecretStorage? = null,
    activeUiModeLabel: String = "Clean-Room Native Jetbox Fallback",
    hasValidBundle: Boolean = false,
    bundleStatusText: String = "No Jetski Web bundle imported.",
    bundleErrorText: String? = null,
    remoteHostUrl: String? = null,
    backendMode: BackendMode = BackendMode.STANDALONE_IN_APP_BACKEND,
    hubConnectionState: HubConnectionState = HubConnectionState.Disconnected,
    localBackendState: LocalBackendLifecycleManager.LocalBackendState = LocalBackendLifecycleManager.LocalBackendState.Stopped,
    latestAuthUrl: String? = null,
    qemuCompatEnabled: Boolean = false,
    onQemuCompatChange: ((Boolean) -> Unit)? = null,
    onBackendModeChange: ((BackendMode) -> Unit)? = null,
    onStartLocalBackend: (() -> Unit)? = null,
    onStopLocalBackend: (() -> Unit)? = null,
    onRestartLocalBackend: (() -> Unit)? = null,
    onSignInGoogle: (() -> Unit)? = null,
    onRefreshAccountStatus: (() -> Unit)? = null,
    onOpenAuthUrl: ((String) -> Unit)? = null,
    onConnectDesktopHub: ((DesktopHubConfig) -> Unit)? = null,
    onDisconnectDesktopHub: (() -> Unit)? = null,
    onImportBundleClick: (() -> Unit)? = null,
    onLaunchJetskiWebClick: (() -> Unit)? = null,
    onClearBundleClick: (() -> Unit)? = null,
    onConnectRemoteHost: ((String) -> Unit)? = null,
    onDisableRemoteHost: (() -> Unit)? = null,
    codeSyntaxTheme: String = "Default",
    onCodeSyntaxThemeChange: ((String) -> Unit)? = null,
    biometricLockEnabled: Boolean = false,
    onBiometricLockChange: ((Boolean) -> Unit)? = null,
    layoutEmulation: String = "Auto",
    onLayoutEmulationChange: ((String) -> Unit)? = null,
    onTestNotification: (() -> Unit)? = null,
    onTestShareSheet: (() -> Unit)? = null,
    onToggleKeepAliveService: (() -> Unit)? = null,
    installedBackendVersion: String? = null,
    targetUpstreamVersion: String = "2.38.0",
    isUpdateRequired: Boolean = false,
    isUpdatingBackend: Boolean = false,
    updateProgressPercent: Int = 0,
    updateProgressMessage: String = "",
    updateErrorMessage: String? = null,
    onUpdateBackendClick: (() -> Unit)? = null,
    emulateLegacyVersion: Boolean = false,
    onEmulateLegacyVersionChange: ((Boolean) -> Unit)? = null,
    onDowngradeToLegacyClick: (() -> Unit)? = null,
    onPreviewAppUpdateDialog: (() -> Unit)? = null,
    initialHubHost: String = "10.0.2.2",
    initialHubPort: String = "57734",
    initialHubUseTls: Boolean = false,
    forwardedPorts: List<Int> = listOf(3000, 5173, 8080, 8000, 4200),
    onAddForwardedPort: ((Int) -> Unit)? = null,
    onRemoveForwardedPort: ((Int) -> Unit)? = null,
    onOpenWebPreview: ((String) -> Unit)? = null,
    onSyncGitCredentialsToRootfs: (() -> Unit)? = null,
    safSyncTreeUri: String? = null,
    safSyncStatusText: String? = null,
    onPickSafSyncFolder: (() -> Unit)? = null,
    onRunSafSync: (() -> Unit)? = null,
    onExportAgproj: (() -> Unit)? = null,
    onImportAgproj: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null
) {
    val scrollState = rememberScrollState()

    val googleSans = remember {
        val tf = runCatching {
            val file = File("/product/fonts/GoogleSans-Regular.ttf")
            if (file.exists() && file.canRead()) android.graphics.Typeface.createFromFile(file)
            else android.graphics.Typeface.create("google-sans", android.graphics.Typeface.NORMAL)
        }.getOrNull()
        if (tf != null) FontFamily(tf) else FontFamily.SansSerif
    }

    var apiKeyInput by remember {
        mutableStateOf(secretStorage?.getApiKey("gemini") ?: "")
    }
    var keyStatusMessage by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var isTestingApiKey by remember { mutableStateOf(false) }
    var showApiKey by remember { mutableStateOf(false) }

    var hubHost by remember(initialHubHost) { mutableStateOf(initialHubHost) }
    var hubPort by remember(initialHubPort) { mutableStateOf(initialHubPort) }
    var hubCsrfToken by remember { mutableStateOf("") }
    var hubUseTls by remember(initialHubUseTls) { mutableStateOf(initialHubUseTls) }
    var hubPinnedCert by remember { mutableStateOf("") }
    var showHubCsrf by remember { mutableStateOf(false) }

    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val hubDiscovery = remember(context) { DesktopHubDiscovery(context) }
    val discoveredHubs by hubDiscovery.discoveredHubs.collectAsState()

    androidx.compose.runtime.DisposableEffect(backendMode) {
        if (backendMode == BackendMode.ORIGINAL_DESKTOP_HUB) {
            hubDiscovery.startDiscovery()
        } else {
            hubDiscovery.stopDiscovery()
        }
        onDispose { hubDiscovery.stopDiscovery() }
    }

    val textFieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = AgAccentBlue,
        unfocusedBorderColor = AgCardBorder,
        focusedLabelColor = AgAccentBlue,
        unfocusedLabelColor = AgMutedText,
        focusedTextColor = Color.White,
        unfocusedTextColor = AgForeground,
        cursorColor = AgAccentBlue
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AgBackground)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Google-themed minimal top header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "Host Settings",
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontFamily = googleSans,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = Color.White
                    )
                    Text(
                        text = activeUiModeLabel,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                        color = AgMutedText
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val (badgeText, badgeColor) = when (localBackendState) {
                        is LocalBackendLifecycleManager.LocalBackendState.Running -> "Running" to AgSuccess
                        is LocalBackendLifecycleManager.LocalBackendState.Starting,
                        is LocalBackendLifecycleManager.LocalBackendState.Provisioning -> "Starting" to AgAccentBlue
                        is LocalBackendLifecycleManager.LocalBackendState.Error -> "Error" to AgError
                        is LocalBackendLifecycleManager.LocalBackendState.Stopped -> "Stopped" to AgMutedText
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = badgeColor.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.35f))
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = googleSans,
                                fontWeight = FontWeight.Medium
                            ),
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }

                    if (onClose != null) {
                        Surface(
                            shape = CircleShape,
                            color = AgSecondary,
                            modifier = Modifier
                                .size(34.dp)
                                .clickable { onClose() }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Close",
                                    tint = AgForeground,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = AgCardBorder, thickness = 1.dp)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Card 1: On-Device Runtime & Account
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = AgCard,
                    border = BorderStroke(1.dp, AgCardBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Memory,
                                    contentDescription = null,
                                    tint = AgAccentBlue,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Runtime & Account",
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontFamily = googleSans,
                                        fontWeight = FontWeight.SemiBold
                                    ),
                                    color = Color.White
                                )
                            }

                            if (localBackendState is LocalBackendLifecycleManager.LocalBackendState.Running &&
                                onRefreshAccountStatus != null
                            ) {
                                IconButton(
                                    onClick = { onRefreshAccountStatus.invoke() },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = "Refresh status",
                                        tint = AgMutedText,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }

                        when (localBackendState) {
                            is LocalBackendLifecycleManager.LocalBackendState.Running -> {
                                val status = localBackendState.hubStatus
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = AgMutedSurface,
                                    border = BorderStroke(1.dp, AgCardBorder),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        if (status != null && !status.userName.isNullOrBlank()) {
                                            Text(
                                                text = "${status.userName}${if (!status.userEmail.isNullOrBlank()) " (${status.userEmail})" else ""}",
                                                style = MaterialTheme.typography.bodyMedium.copy(
                                                    fontFamily = googleSans,
                                                    fontWeight = FontWeight.Medium
                                                ),
                                                color = Color.White
                                            )
                                            if (!status.planName.isNullOrBlank()) {
                                                Text(
                                                    text = "Plan: ${status.planName}",
                                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                                    color = AgSuccess
                                                )
                                            }
                                        } else {
                                            Text(
                                                text = "Not signed in to Google",
                                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                                color = AgMutedText
                                            )
                                        }

                                        val memStr = if (localBackendState.memoryRssKb > 0) {
                                            " • ${localBackendState.memoryRssKb / 1024} MB RAM"
                                        } else ""
                                        Text(
                                            text = "Port ${localBackendState.port} • v${localBackendState.lsVersion}$memStr",
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                            color = AgSubtleText
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (status == null || status.userName.isNullOrBlank()) {
                                        Button(
                                            onClick = { onSignInGoogle?.invoke() },
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = AgAccentBlue,
                                                contentColor = Color.White
                                            ),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(Icons.Default.AccountCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("Sign in", fontFamily = googleSans)
                                        }
                                    }

                                    OutlinedButton(
                                        onClick = { onRestartLocalBackend?.invoke() },
                                        border = BorderStroke(1.dp, AgCardBorder),
                                        shape = RoundedCornerShape(10.dp),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = AgForeground),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Restart", fontFamily = googleSans)
                                    }
                                }
                            }

                            is LocalBackendLifecycleManager.LocalBackendState.Provisioning -> {
                                Text(
                                    text = "${localBackendState.stage}: ${localBackendState.message}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                    color = AgAccentBlue
                                )
                                LinearProgressIndicator(
                                    progress = { (localBackendState.percent / 100f).coerceIn(0f, 1f) },
                                    color = AgAccentBlue,
                                    trackColor = AgSecondary,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            is LocalBackendLifecycleManager.LocalBackendState.Starting -> {
                                Text(
                                    text = localBackendState.message,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                    color = AgAccentBlue
                                )
                                LinearProgressIndicator(
                                    color = AgAccentBlue,
                                    trackColor = AgSecondary,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            is LocalBackendLifecycleManager.LocalBackendState.Error -> {
                                Text(
                                    text = localBackendState.message,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                    color = AgError
                                )
                                Button(
                                    onClick = { onStartLocalBackend?.invoke() },
                                    colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Retry Backend", fontFamily = googleSans)
                                }
                            }

                            is LocalBackendLifecycleManager.LocalBackendState.Stopped -> {
                                Text(
                                    text = "On-device language server is stopped.",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                    color = AgMutedText
                                )
                                Button(
                                    onClick = { onStartLocalBackend?.invoke() },
                                    colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Start Backend", fontFamily = googleSans)
                                }
                            }
                        }

                        if (onUpdateBackendClick != null) {
                            HorizontalDivider(color = AgCardBorder, thickness = 1.dp)
                            val versionSummary = if (!installedBackendVersion.isNullOrBlank()) {
                                "Installed v$installedBackendVersion • Latest v$targetUpstreamVersion"
                            } else {
                                "Latest supported version: v$targetUpstreamVersion"
                            }
                            Text(
                                text = versionSummary,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                color = if (isUpdateRequired) Color(0xFFFFB74D) else AgMutedText
                            )
                            if (isUpdateRequired && !isUpdatingBackend) {
                                Text(
                                    text = "You are not on Antigravity v$targetUpstreamVersion. Please update to get the latest features and mobile compatibility fixes.",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                    color = Color(0xFFFFCC80)
                                )
                            }
                            if (isUpdatingBackend) {
                                Text(
                                    text = updateProgressMessage.ifBlank { "Updating to v$targetUpstreamVersion..." },
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                    color = AgAccentBlue
                                )
                                LinearProgressIndicator(
                                    progress = { (updateProgressPercent / 100f).coerceIn(0f, 1f) },
                                    color = AgAccentBlue,
                                    trackColor = AgSecondary,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else if (isUpdateRequired) {
                                Button(
                                    onClick = { onUpdateBackendClick.invoke() },
                                    colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Update to v$targetUpstreamVersion", fontFamily = googleSans)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { onUpdateBackendClick.invoke() },
                                    border = BorderStroke(1.dp, AgCardBorder),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AgForeground),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Reinstall / Refresh v$targetUpstreamVersion Runtime", fontFamily = googleSans)
                                }
                            }
                            if (!updateErrorMessage.isNullOrBlank()) {
                                Text(
                                    text = updateErrorMessage,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                    color = AgError
                                )
                            }
                        }

                        if (!latestAuthUrl.isNullOrBlank()) {
                            Button(
                                onClick = { onOpenAuthUrl?.invoke(latestAuthUrl) },
                                colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Launch, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Authorize Google Account in Browser", fontFamily = googleSans)
                            }
                        }

                        if (onQemuCompatChange != null) {
                            HorizontalDivider(color = AgCardBorder, thickness = 1.dp)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text(
                                        text = "ARMv8.0 Compatibility (QEMU)",
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = googleSans,
                                            fontWeight = FontWeight.Medium
                                        ),
                                        color = Color.White
                                    )
                                    Text(
                                        text = "Emulates LSE atomics for older ARM64 CPUs.",
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                        color = AgMutedText
                                    )
                                }
                                Switch(
                                    checked = qemuCompatEnabled,
                                    onCheckedChange = { onQemuCompatChange.invoke(it) },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color.White,
                                        checkedTrackColor = AgAccentBlue,
                                        uncheckedThumbColor = AgMutedText,
                                        uncheckedTrackColor = AgSecondary
                                    )
                                )
                            }
                        }

                        if (onBiometricLockChange != null) {
                            HorizontalDivider(color = AgCardBorder, thickness = 1.dp)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text(
                                        text = "Biometric App Lock",
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = googleSans,
                                            fontWeight = FontWeight.Medium
                                        ),
                                        color = Color.White
                                    )
                                    Text(
                                        text = "Require fingerprint, face, or device PIN on launch.",
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                        color = AgMutedText
                                    )
                                }
                                Switch(
                                    checked = biometricLockEnabled,
                                    onCheckedChange = { onBiometricLockChange.invoke(it) },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color.White,
                                        checkedTrackColor = AgAccentBlue,
                                        uncheckedThumbColor = AgMutedText,
                                        uncheckedTrackColor = AgSecondary
                                    )
                                )
                            }
                        }
                    }
                }

                // Card 2 (Backend Mode) removed per user request

                if (onCodeSyntaxThemeChange != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = AgCard,
                        border = BorderStroke(1.dp, AgCardBorder)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Key,
                                    contentDescription = null,
                                    tint = AgAccentBlue,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Code Block Theme",
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontFamily = googleSans,
                                        fontWeight = FontWeight.SemiBold
                                    ),
                                    color = Color.White
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf("Default", "GitHub Dark", "One Dark", "Monokai").forEach { theme ->
                                    val selected = codeSyntaxTheme == theme
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (selected) AgAccentBlue.copy(alpha = 0.2f) else AgMutedSurface,
                                        border = BorderStroke(1.dp, if (selected) AgAccentBlue else AgCardBorder),
                                        modifier = Modifier
                                            .weight(1f)
                                            .clickable { onCodeSyntaxThemeChange.invoke(theme) }
                                    ) {
                                        Text(
                                            text = theme.replace(" ", "\n"),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = googleSans,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                            ),
                                            color = if (selected) Color.White else AgForeground,
                                            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Card 3: Web Bundle
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = AgCard,
                    border = BorderStroke(1.dp, AgCardBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Language,
                                contentDescription = null,
                                tint = AgAccentBlue,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Web Frontend Bundle",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = googleSans,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = Color.White
                            )
                        }

                        Text(
                            text = bundleStatusText,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                            color = AgMutedText
                        )

                        if (!bundleErrorText.isNullOrBlank()) {
                            Text(
                                text = bundleErrorText,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                color = AgError
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { onImportBundleClick?.invoke() },
                                border = BorderStroke(1.dp, AgCardBorder),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = AgForeground),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Import Bundle", fontFamily = googleSans)
                            }

                            if (hasValidBundle && onClearBundleClick != null) {
                                OutlinedButton(
                                    onClick = { onClearBundleClick.invoke() },
                                    border = BorderStroke(1.dp, AgCardBorder),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AgError)
                                ) {
                                    Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Clear", fontFamily = googleSans)
                                }
                            }
                        }

                        if (onClose == null && hasValidBundle && onLaunchJetskiWebClick != null) {
                            Button(
                                onClick = { onLaunchJetskiWebClick.invoke() },
                                colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Launch, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Open Jetski Web", fontFamily = googleSans)
                            }
                        }
                    }
                }

                // Card 3.5: Testing & Emulation
                if (onLayoutEmulationChange != null || onTestNotification != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = AgCard,
                        border = BorderStroke(1.dp, AgCardBorder)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Testing & Emulation",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = googleSans,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = Color.White
                            )
                            if (onLayoutEmulationChange != null) {
                                Text(
                                    text = "Display Layout Emulation",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                    color = AgMutedText
                                )
                                Text(
                                    text = "Auto switches to Tablet in landscape and Phone in portrait.",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                    color = AgSubtleText
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    listOf("Auto", "Phone", "Foldable", "Tablet").forEach { mode ->
                                        val selected = layoutEmulation == mode
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (selected) AgAccentBlue.copy(alpha = 0.2f) else AgMutedSurface,
                                            border = BorderStroke(1.dp, if (selected) AgAccentBlue else AgCardBorder),
                                            modifier = Modifier
                                                .weight(1f)
                                                .clickable { onLayoutEmulationChange.invoke(mode) }
                                        ) {
                                            Text(
                                                text = mode,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontFamily = googleSans,
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                                ),
                                                color = if (selected) Color.White else AgForeground,
                                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (onTestNotification != null) {
                                    OutlinedButton(
                                        onClick = { onTestNotification.invoke() },
                                        border = BorderStroke(1.dp, AgCardBorder),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Test Alert", fontFamily = googleSans, color = AgForeground, fontSize = 12.sp)
                                    }
                                }
                                if (onTestShareSheet != null) {
                                    OutlinedButton(
                                        onClick = { onTestShareSheet.invoke() },
                                        border = BorderStroke(1.dp, AgCardBorder),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Test Share", fontFamily = googleSans, color = AgForeground, fontSize = 12.sp)
                                    }
                                }
                            }
                            if (onToggleKeepAliveService != null) {
                                OutlinedButton(
                                    onClick = { onToggleKeepAliveService.invoke() },
                                    border = BorderStroke(1.dp, AgCardBorder),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Toggle Keep-Alive Notification / QS Tile", fontFamily = googleSans, color = AgForeground, fontSize = 12.sp)
                                }
                            }
                            if (onEmulateLegacyVersionChange != null) {
                                HorizontalDivider(color = AgCardBorder, thickness = 1.dp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                        Text(
                                            text = "Emulate Older Version (2.32.1)",
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontFamily = googleSans,
                                                fontWeight = FontWeight.Medium
                                            ),
                                            color = Color.White
                                        )
                                        Text(
                                            text = "Tricks the app into thinking an older runtime is installed to test the update prompt.",
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                            color = AgMutedText
                                        )
                                    }
                                    Switch(
                                        checked = emulateLegacyVersion,
                                        onCheckedChange = { onEmulateLegacyVersionChange.invoke(it) },
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color.White,
                                            checkedTrackColor = AgAccentBlue,
                                            uncheckedThumbColor = AgMutedText,
                                            uncheckedTrackColor = AgSecondary
                                        )
                                    )
                                }
                            }
                            if (onDowngradeToLegacyClick != null) {
                                OutlinedButton(
                                    onClick = { onDowngradeToLegacyClick.invoke() },
                                    enabled = !isUpdatingBackend,
                                    border = BorderStroke(1.dp, AgCardBorder),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = if (isUpdatingBackend) "Switching runtime..." else "Downgrade to 2.32.1 (Google Archive)",
                                        fontFamily = googleSans,
                                        color = AgForeground,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                            if (onPreviewAppUpdateDialog != null) {
                                OutlinedButton(
                                    onClick = { onPreviewAppUpdateDialog.invoke() },
                                    border = BorderStroke(1.dp, AgAccentBlue.copy(alpha = 0.55f)),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "Test Live GitHub Updater (Simulate v1.2.0)",
                                        fontFamily = googleSans,
                                        color = AgAccentBlue,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }
                }

                // Card 4: Storage & Cache
                var cacheMb by remember { mutableStateOf<Double?>(null) }
                var filesMb by remember { mutableStateOf<Double?>(null) }
                var cacheClearedMsg by remember { mutableStateOf<String?>(null) }
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    withContext(Dispatchers.IO) {
                        fun dirSize(f: File): Long = if (!f.exists()) 0L else if (f.isFile) f.length() else (f.listFiles()?.sumOf { dirSize(it) } ?: 0L)
                        cacheMb = dirSize(context.cacheDir) / (1024.0 * 1024.0)
                        filesMb = dirSize(context.filesDir) / (1024.0 * 1024.0)
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = AgCard,
                    border = BorderStroke(1.dp, AgCardBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Storage & Cache",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = googleSans,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = Color.White
                            )
                            Text(
                                text = if (cacheMb != null && filesMb != null) {
                                    String.format("Cache %.1f MB • Data %.0f MB", cacheMb, filesMb)
                                } else "Calculating...",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                color = AgMutedText
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                                    withContext(Dispatchers.Main) {
                                        cacheMb = 0.0
                                        cacheClearedMsg = "Temporary caches cleared"
                                    }
                                }
                            },
                            border = BorderStroke(1.dp, AgCardBorder),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AgForeground),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Clear Safe Caches", fontFamily = googleSans)
                        }
                        if (cacheClearedMsg != null) {
                            Text(
                                text = cacheClearedMsg!!,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                color = AgSuccess
                            )
                        }
                    }
                }

                // Web Preview & Local Port Forwarding Card
                if (onOpenWebPreview != null || onAddForwardedPort != null) {
                    var newPortText by remember { mutableStateOf("") }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = AgCard,
                        border = BorderStroke(1.dp, AgCardBorder)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Split Web Preview & Local Ports",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = googleSans,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = Color.White
                            )
                            Text(
                                text = "Tap a forwarded localhost port to preview local dev servers side-by-side.",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                color = AgMutedText
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                forwardedPorts.forEach { port ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = AgMutedSurface,
                                        border = BorderStroke(1.dp, AgCardBorder)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)
                                        ) {
                                            Text(
                                                text = ":$port",
                                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                                                color = Color.White,
                                                modifier = Modifier.clickable {
                                                    onOpenWebPreview?.invoke("http://127.0.0.1:$port")
                                                    onClose?.invoke()
                                                }
                                            )
                                            if (onRemoveForwardedPort != null && forwardedPorts.size > 1) {
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Icon(
                                                    imageVector = Icons.Default.Close,
                                                    contentDescription = "Remove port $port",
                                                    tint = AgMutedText,
                                                    modifier = Modifier
                                                        .size(14.dp)
                                                        .clickable { onRemoveForwardedPort.invoke(port) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (onAddForwardedPort != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = newPortText,
                                        onValueChange = { if (it.length <= 5 && it.all(Char::isDigit)) newPortText = it },
                                        label = { Text("Add Port (e.g. 5173)") },
                                        colors = textFieldColors,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        onClick = {
                                            val p = newPortText.toIntOrNull()
                                            if (p != null && p in 1..65535) {
                                                onAddForwardedPort.invoke(p)
                                                newPortText = ""
                                            }
                                        },
                                        enabled = (newPortText.toIntOrNull() ?: 0) in 1..65535,
                                        colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Text("Add", fontFamily = googleSans)
                                    }
                                }
                            }
                            if (onOpenWebPreview != null) {
                                OutlinedButton(
                                    onClick = {
                                        val firstPort = forwardedPorts.firstOrNull() ?: 3000
                                        onOpenWebPreview.invoke("http://127.0.0.1:$firstPort")
                                        onClose?.invoke()
                                    },
                                    border = BorderStroke(1.dp, AgCardBorder),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(16.dp), tint = AgAccentBlue)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Open Split Web Preview", fontFamily = googleSans, color = Color.White)
                                }
                            }
                        }
                    }
                }

                // Git Authentication & Workspace Portability Card
                run {
                    var gitPatInput by remember { mutableStateOf(secretStorage?.getGitPat().orEmpty()) }
                    var showGitPat by remember { mutableStateOf(false) }
                    var sshKeyInput by remember { mutableStateOf(secretStorage?.getSshPrivateKey().orEmpty()) }
                    var gitNameInput by remember { mutableStateOf(secretStorage?.getGitUserName().orEmpty()) }
                    var gitEmailInput by remember { mutableStateOf(secretStorage?.getGitUserEmail().orEmpty()) }
                    var gitAuthMsg by remember { mutableStateOf<String?>(null) }
                    var showGitSignInDialog by remember { mutableStateOf(false) }

                    var cloneUrlInput by remember { mutableStateOf("") }
                    var cloneStatusMsg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
                    var isCloning by remember { mutableStateOf(false) }

                    var showGitSheet by remember { mutableStateOf(false) }
                    var selectedRepoDir by remember { mutableStateOf<File?>(null) }
                    var repoStatus by remember { mutableStateOf<dev.agentic.core.network.hub.GitRepoStatus?>(null) }
                    var commitMessageInput by remember { mutableStateOf("") }
                    var gitOpMsg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

                    val workspaceRoot = remember(context) { File(context.filesDir, "workspace") }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = AgCard,
                        border = BorderStroke(1.dp, AgCardBorder)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Git Auth, Cloning & Workspace Portability",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = googleSans,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = Color.White
                            )
                            Text(
                                text = "Sign in seamlessly or manage manual keys. Encrypted in Android Keystore and synced to PRoot git.",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                color = AgMutedText
                            )

                            var showManualGitFields by remember { mutableStateOf(false) }
                            val hasGitAccount = gitPatInput.isNotBlank() || sshKeyInput.isNotBlank()

                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                color = AgMutedSurface,
                                border = BorderStroke(
                                    1.dp,
                                    if (hasGitAccount) AgSuccess.copy(alpha = 0.45f) else AgCardBorder
                                )
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.AccountCircle,
                                                contentDescription = null,
                                                tint = if (hasGitAccount) AgSuccess else AgMutedText,
                                                modifier = Modifier.size(22.dp)
                                            )
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Column {
                                                Text(
                                                    text = if (hasGitAccount) {
                                                        gitNameInput.ifBlank { "Git Account Linked" }
                                                    } else {
                                                        "No Git account linked"
                                                    },
                                                    style = MaterialTheme.typography.bodyMedium.copy(
                                                        fontFamily = googleSans,
                                                        fontWeight = FontWeight.Medium
                                                    ),
                                                    color = Color.White
                                                )
                                                Text(
                                                    text = if (hasGitAccount) {
                                                        gitEmailInput.ifBlank { "Authenticated via Keystore -> PRoot" }
                                                    } else {
                                                        "Sign in with GitHub or GitLab in one tap"
                                                    },
                                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                                    color = if (hasGitAccount) AgSuccess else AgMutedText
                                                )
                                            }
                                        }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (!hasGitAccount) {
                                            Button(
                                                onClick = { showGitSignInDialog = true },
                                                colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                                shape = RoundedCornerShape(10.dp),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Text("Sign in to Git", fontFamily = googleSans)
                                            }
                                        } else {
                                            OutlinedButton(
                                                onClick = { showGitSignInDialog = true },
                                                border = BorderStroke(1.dp, AgCardBorder),
                                                shape = RoundedCornerShape(10.dp),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Text("Switch Account", fontFamily = googleSans, color = Color.White)
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    secretStorage?.clearGitPat()
                                                    secretStorage?.clearSshPrivateKey()
                                                    secretStorage?.saveGitUserIdentity("", "")
                                                    dev.agentic.core.designsystem.clearGitProviderSessionCookies()
                                                    gitPatInput = ""
                                                    sshKeyInput = ""
                                                    gitNameInput = ""
                                                    gitEmailInput = ""
                                                    onSyncGitCredentialsToRootfs?.invoke()
                                                    gitAuthMsg = "Logged out of Git"
                                                },
                                                border = BorderStroke(1.dp, AgError.copy(alpha = 0.5f)),
                                                shape = RoundedCornerShape(10.dp),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Text("Log out of Git", fontFamily = googleSans, color = AgError)
                                            }
                                        }
                                    }
                                }
                            }

                            if (showGitSignInDialog) {
                                dev.agentic.core.designsystem.GitAccountSignInDialog(
                                    onDismiss = { showGitSignInDialog = false },
                                    onSignedIn = { acct ->
                                        secretStorage?.saveGitPat(acct.pat)
                                        secretStorage?.saveGitUserIdentity(acct.userName, acct.userEmail)
                                        gitPatInput = acct.pat
                                        gitNameInput = acct.userName
                                        gitEmailInput = acct.userEmail
                                        onSyncGitCredentialsToRootfs?.invoke()
                                        showGitSignInDialog = false
                                        gitAuthMsg = "Signed in as ${acct.userName} (${acct.provider})"
                                    }
                                )
                            }

                            Text(
                                text = if (showManualGitFields) "Hide Manual Token / SSH Settings ▲" else "Advanced: Enter Manual Token or SSH Key ▼",
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = googleSans),
                                color = AgMutedText,
                                modifier = Modifier
                                    .clickable { showManualGitFields = !showManualGitFields }
                                    .padding(vertical = 2.dp)
                            )

                            AnimatedVisibility(visible = showManualGitFields) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedTextField(
                                        value = gitPatInput,
                                        onValueChange = { gitPatInput = it; gitAuthMsg = null },
                                        label = { Text("GitHub / GitLab PAT (optional)") },
                                        colors = textFieldColors,
                                        visualTransformation = if (showGitPat) VisualTransformation.None else PasswordVisualTransformation(),
                                        trailingIcon = {
                                            IconButton(onClick = { showGitPat = !showGitPat }) {
                                                Icon(
                                                    imageVector = if (showGitPat) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                    contentDescription = "Toggle PAT visibility",
                                                    tint = AgMutedText
                                                )
                                            }
                                        },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = sshKeyInput,
                                        onValueChange = { sshKeyInput = it; gitAuthMsg = null },
                                        label = { Text("SSH Private Key PEM (optional)") },
                                        colors = textFieldColors,
                                        maxLines = 3,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedTextField(
                                            value = gitNameInput,
                                            onValueChange = { gitNameInput = it; gitAuthMsg = null },
                                            label = { Text("Git Name") },
                                            colors = textFieldColors,
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                        OutlinedTextField(
                                            value = gitEmailInput,
                                            onValueChange = { gitEmailInput = it; gitAuthMsg = null },
                                            label = { Text("Git Email") },
                                            colors = textFieldColors,
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Button(
                                            onClick = {
                                                secretStorage?.let { store ->
                                                    if (gitPatInput.isBlank()) store.clearGitPat() else store.saveGitPat(gitPatInput)
                                                    if (sshKeyInput.isBlank()) store.clearSshPrivateKey() else store.saveSshPrivateKey(sshKeyInput)
                                                    store.saveGitUserIdentity(gitNameInput, gitEmailInput)
                                                }
                                                onSyncGitCredentialsToRootfs?.invoke()
                                                gitAuthMsg = "Git credentials saved to Keystore & synced to PRoot"
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Save Git Auth", fontFamily = googleSans)
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                secretStorage?.clearGitPat()
                                                secretStorage?.clearSshPrivateKey()
                                                secretStorage?.saveGitUserIdentity("", "")
                                                gitPatInput = ""
                                                sshKeyInput = ""
                                                gitNameInput = ""
                                                gitEmailInput = ""
                                                onSyncGitCredentialsToRootfs?.invoke()
                                                gitAuthMsg = "Git credentials cleared"
                                            },
                                            border = BorderStroke(1.dp, AgCardBorder),
                                            shape = RoundedCornerShape(10.dp)
                                        ) {
                                            Text("Clear", fontFamily = googleSans, color = AgForeground)
                                        }
                                    }
                                }
                            }
                            if (gitAuthMsg != null) {
                                Text(
                                    text = gitAuthMsg!!,
                                    color = AgSuccess,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans)
                                )
                            }

                            HorizontalDivider(color = AgCardBorder, thickness = 1.dp)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = cloneUrlInput,
                                    onValueChange = { cloneUrlInput = it; cloneStatusMsg = null },
                                    label = { Text("Clone Repo URL (https://...)") },
                                    colors = textFieldColors,
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                Button(
                                    onClick = {
                                        val url = cloneUrlInput.trim()
                                        isCloning = true
                                        cloneStatusMsg = null
                                        scope.launch(Dispatchers.IO) {
                                            val res = dev.agentic.core.network.hub.GitWorkspaceManager.shallowClone(
                                                repoUrl = url,
                                                targetRoot = workspaceRoot,
                                                pat = secretStorage?.getGitPat()
                                            )
                                            withContext(Dispatchers.Main) {
                                                isCloning = false
                                                cloneStatusMsg = res.fold(
                                                    onSuccess = { dir ->
                                                        cloneUrlInput = ""
                                                        "Cloned into ${dir.parentFile?.name}/${dir.name}" to true
                                                    },
                                                    onFailure = { err ->
                                                        val msg = err.message ?: "Clone failed"
                                                        val needsAuth = msg.contains("auth", ignoreCase = true) ||
                                                            msg.contains("username", ignoreCase = true) ||
                                                            msg.contains("credential", ignoreCase = true) ||
                                                            msg.contains("401") ||
                                                            msg.contains("403") ||
                                                            msg.contains("permission denied", ignoreCase = true)
                                                        if (needsAuth && secretStorage?.getGitPat().isNullOrBlank() && secretStorage?.getSshPrivateKey().isNullOrBlank()) {
                                                            showGitSignInDialog = true
                                                        }
                                                        msg to false
                                                    }
                                                )
                                            }
                                        }
                                    },
                                    enabled = !isCloning && cloneUrlInput.isNotBlank(),
                                    colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text(if (isCloning) "..." else "Clone", fontFamily = googleSans)
                                }
                            }
                            cloneStatusMsg?.let { (msg, ok) ->
                                Text(
                                    text = msg,
                                    color = if (ok) AgSuccess else AgError,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans)
                                )
                            }

                            OutlinedButton(
                                onClick = {
                                    val repos = dev.agentic.core.network.hub.GitWorkspaceManager.listWorkspaces(workspaceRoot)
                                    val initial = repos.firstOrNull()
                                    selectedRepoDir = initial
                                    repoStatus = initial?.let { dev.agentic.core.network.hub.GitWorkspaceManager.getGitStatus(it) }
                                    gitOpMsg = null
                                    showGitSheet = true
                                },
                                border = BorderStroke(1.dp, AgCardBorder),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Open Git Branch & Commit Sheet", fontFamily = googleSans, color = Color.White)
                            }

                            if (onExportAgproj != null || onImportAgproj != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (onExportAgproj != null) {
                                        OutlinedButton(
                                            onClick = { onExportAgproj.invoke() },
                                            border = BorderStroke(1.dp, AgCardBorder),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Export .agproj", fontFamily = googleSans, color = AgForeground)
                                        }
                                    }
                                    if (onImportAgproj != null) {
                                        OutlinedButton(
                                            onClick = { onImportAgproj.invoke() },
                                            border = BorderStroke(1.dp, AgCardBorder),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Import .agproj", fontFamily = googleSans, color = AgForeground)
                                        }
                                    }
                                }
                            }

                            if (onPickSafSyncFolder != null) {
                                HorizontalDivider(color = AgCardBorder, thickness = 1.dp)
                                Text(
                                    text = "Two-Way SAF Folder Sync",
                                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = googleSans, fontWeight = FontWeight.SemiBold),
                                    color = Color.White
                                )
                                Text(
                                    text = safSyncTreeUri?.let { "Linked: $it" } ?: "No external Android folder linked yet.",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                    color = AgMutedText
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = { onPickSafSyncFolder.invoke() },
                                        border = BorderStroke(1.dp, AgCardBorder),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Link Folder", fontFamily = googleSans, color = AgForeground)
                                    }
                                    if (onRunSafSync != null && !safSyncTreeUri.isNullOrBlank()) {
                                        Button(
                                            onClick = { onRunSafSync.invoke() },
                                            colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Sync Now", fontFamily = googleSans)
                                        }
                                    }
                                }
                                if (!safSyncStatusText.isNullOrBlank()) {
                                    Text(
                                        text = safSyncStatusText,
                                        color = AgSuccess,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans)
                                    )
                                }
                            }
                        }
                    }

                    if (showGitSheet) {
                        @OptIn(ExperimentalMaterial3Api::class)
                        ModalBottomSheet(
                            onDismissRequest = { showGitSheet = false },
                            containerColor = AgCard
                        ) {
                            val repos = remember(showGitSheet) {
                                dev.agentic.core.network.hub.GitWorkspaceManager.listWorkspaces(workspaceRoot)
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "Git Branch & Commit",
                                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = googleSans, fontWeight = FontWeight.SemiBold),
                                    color = Color.White
                                )
                                if (repos.isEmpty()) {
                                    Text(
                                        text = "No local workspace repositories found in ${workspaceRoot.name}/.",
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                        color = AgMutedText
                                    )
                                } else {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        repos.forEach { dir ->
                                            val sel = selectedRepoDir?.absolutePath == dir.absolutePath
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = if (sel) AgAccentBlue.copy(alpha = 0.22f) else AgMutedSurface,
                                                border = BorderStroke(1.dp, if (sel) AgAccentBlue else AgCardBorder),
                                                modifier = Modifier.clickable {
                                                    selectedRepoDir = dir
                                                    repoStatus = dev.agentic.core.network.hub.GitWorkspaceManager.getGitStatus(dir)
                                                    gitOpMsg = null
                                                }
                                            ) {
                                                Text(
                                                    text = dir.name,
                                                    color = Color.White,
                                                    fontSize = 12.sp,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                                )
                                            }
                                        }
                                    }
                                    val st = repoStatus
                                    if (st != null) {
                                        Text(
                                            text = if (st.isGitRepo) "Branch: ${st.currentBranch} (${st.changedFiles.size} changed)" else (st.error ?: "Not a Git repo"),
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                            color = if (st.isGitRepo) AgAccentBlue else AgMutedText
                                        )
                                        if (st.branches.isNotEmpty()) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .horizontalScroll(rememberScrollState()),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                st.branches.forEach { br ->
                                                    val activeBr = br == st.currentBranch
                                                    Surface(
                                                        shape = RoundedCornerShape(8.dp),
                                                        color = if (activeBr) AgSuccess.copy(alpha = 0.2f) else AgMutedSurface,
                                                        border = BorderStroke(1.dp, if (activeBr) AgSuccess else AgCardBorder),
                                                        modifier = Modifier.clickable {
                                                            val repo = selectedRepoDir ?: return@clickable
                                                            scope.launch(Dispatchers.IO) {
                                                                val res = dev.agentic.core.network.hub.GitWorkspaceManager.checkoutBranch(repo, br)
                                                                val refreshed = dev.agentic.core.network.hub.GitWorkspaceManager.getGitStatus(repo)
                                                                withContext(Dispatchers.Main) {
                                                                    repoStatus = refreshed
                                                                    gitOpMsg = res.fold(
                                                                        onSuccess = { it to true },
                                                                        onFailure = { (it.message ?: "Checkout failed") to false }
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    ) {
                                                        Text(
                                                            text = br,
                                                            color = Color.White,
                                                            fontFamily = FontFamily.Monospace,
                                                            fontSize = 11.sp,
                                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        if (st.changedFiles.isNotEmpty()) {
                                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                                st.changedFiles.take(8).forEach { cf ->
                                                    Text(
                                                        text = "${cf.status.padEnd(2)} ${cf.path}",
                                                        fontFamily = FontFamily.Monospace,
                                                        fontSize = 11.sp,
                                                        color = AgForeground
                                                    )
                                                }
                                            }
                                        }
                                        if (st.isGitRepo) {
                                            OutlinedTextField(
                                                value = commitMessageInput,
                                                onValueChange = { commitMessageInput = it },
                                                label = { Text("Commit message") },
                                                colors = textFieldColors,
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            Button(
                                                onClick = {
                                                    val repo = selectedRepoDir ?: return@Button
                                                    if (secretStorage?.getGitUserName().isNullOrBlank() &&
                                                        secretStorage?.getGitUserEmail().isNullOrBlank() &&
                                                        secretStorage?.getGitPat().isNullOrBlank() &&
                                                        secretStorage?.getSshPrivateKey().isNullOrBlank()
                                                    ) {
                                                        showGitSignInDialog = true
                                                        return@Button
                                                    }
                                                    scope.launch(Dispatchers.IO) {
                                                        val res = dev.agentic.core.network.hub.GitWorkspaceManager.stageAndCommit(
                                                            repoDir = repo,
                                                            message = commitMessageInput,
                                                            authorName = secretStorage?.getGitUserName(),
                                                            authorEmail = secretStorage?.getGitUserEmail()
                                                        )
                                                        val refreshed = dev.agentic.core.network.hub.GitWorkspaceManager.getGitStatus(repo)
                                                        withContext(Dispatchers.Main) {
                                                            repoStatus = refreshed
                                                            gitOpMsg = res.fold(
                                                                onSuccess = {
                                                                    commitMessageInput = ""
                                                                    it to true
                                                                },
                                                                onFailure = { (it.message ?: "Commit failed") to false }
                                                            )
                                                        }
                                                    }
                                                },
                                                enabled = commitMessageInput.isNotBlank(),
                                                colors = ButtonDefaults.buttonColors(containerColor = AgAccentBlue, contentColor = Color.White),
                                                shape = RoundedCornerShape(10.dp),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Text("Stage All & Commit", fontFamily = googleSans)
                                            }
                                        }
                                    }
                                    gitOpMsg?.let { (msg, ok) ->
                                        Text(
                                            text = msg,
                                            color = if (ok) AgSuccess else AgError,
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(12.dp))
                            }
                        }
                    }
                }

                // Card 5: Diagnostics & Logs
                var showLogs by remember { mutableStateOf(false) }
                var logLines by remember { mutableStateOf("") }
                var logsCopiedMsg by remember { mutableStateOf<String?>(null) }
                val patchReport = dev.agentic.core.network.jetski.JetskiBundleLoader.lastPatchReport
                val missedPatches = patchReport?.missingCorePatches().orEmpty()
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = AgCard,
                    border = BorderStroke(1.dp, AgCardBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showLogs = !showLogs
                                    if (showLogs && logLines.isBlank()) {
                                        scope.launch(Dispatchers.IO) {
                                            val out = runCatching {
                                                ProcessBuilder("logcat", "-d", "-t", "60")
                                                    .redirectErrorStream(true)
                                                    .start()
                                                    .inputStream.bufferedReader().readText()
                                            }.getOrElse { "Unable to read logcat: ${it.message}" }
                                            withContext(Dispatchers.Main) { logLines = out }
                                        }
                                    }
                                },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Diagnostics & Logs",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = googleSans,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = Color.White
                            )
                            Text(
                                text = if (showLogs) "Hide" else "Show",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                color = AgAccentBlue
                            )
                        }
                        if (missedPatches.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color(0xFFFFB74D).copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, Color(0xFFFFB74D).copy(alpha = 0.45f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "Bundle Patch Resilience Warning: missed mobile anchors (${missedPatches.joinToString(", ")}). Upstream UI may have changed.",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                    color = Color(0xFFFFCC80),
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        } else if (patchReport != null) {
                            Text(
                                text = "Bundle Patch Health: All mobile UI hooks verified.",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                color = AgSuccess
                            )
                        }
                        if (showLogs) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        logsCopiedMsg = null
                                        scope.launch(Dispatchers.IO) {
                                            val out = runCatching {
                                                ProcessBuilder("logcat", "-d", "-t", "60")
                                                    .redirectErrorStream(true)
                                                    .start()
                                                    .inputStream.bufferedReader().readText()
                                            }.getOrElse { "Unable to read logcat: ${it.message}" }
                                            withContext(Dispatchers.Main) { logLines = out }
                                        }
                                    },
                                    border = BorderStroke(1.dp, AgCardBorder),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Refresh", fontFamily = googleSans, color = AgForeground)
                                }
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("Antigravity Logs", logLines))
                                        logsCopiedMsg = "Logs copied"
                                    },
                                    border = BorderStroke(1.dp, AgCardBorder),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Copy Logs", fontFamily = googleSans, color = AgForeground)
                                }
                            }
                            if (logsCopiedMsg != null) {
                                Text(
                                    text = logsCopiedMsg!!,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                                    color = AgSuccess
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = AgMutedSurface,
                                border = BorderStroke(1.dp, AgCardBorder),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = logLines.ifBlank { "Loading logs..." },
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp
                                    ),
                                    color = AgForeground,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "Antigravity for Android • v1.3.0",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = googleSans),
                    color = AgSubtleText,
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(vertical = 8.dp)
                )
            }
        }
    }
}
