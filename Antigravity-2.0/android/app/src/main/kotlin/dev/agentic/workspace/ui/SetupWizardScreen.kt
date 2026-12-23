package dev.agentic.workspace.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentic.core.network.hub.BackendMode
import dev.agentic.core.network.jetski.JetskiFrontendModeManager
import dev.agentic.core.network.jetski.LanguageServerGrpcWebHandler
import kotlinx.coroutines.launch

// Clean-room Antigravity Jetbox UI tokens matching compiled_tailwind.css
private val AgBackground = Color(0xFF101010)
private val AgCard = Color(0xFF191919)
private val AgCardBorder = Color(0xFF222222)
private val AgMutedSurface = Color(0xFF151515)
private val AgForeground = Color(0xFFCCCCCC)
private val AgMutedText = Color(0xFF888888)
private val AgAccentBlue = Color(0xFF4285F4)
private val AgError = Color(0xFFDE5555)

/**
 * First-run pairing screen. Antigravity 2.0 is bridge-only: the agent runs on the laptop and this
 * phone connects to `laptop-companion/bridge.py`. Shown until a host + pairing token are saved.
 */
@Composable
fun SetupWizardScreen(
    modeManager: JetskiFrontendModeManager,
    rpcHandler: LanguageServerGrpcWebHandler?,
    secretStorage: dev.agentic.core.data.KeystoreSecretStorage?,
    hubConnectionManager: dev.agentic.core.network.hub.RemoteHubConnectionManager?,
    syncManager: dev.agentic.core.network.hub.HubDataSyncManager?,
    onSetupComplete: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    val googleSans = rememberGoogleSansFamilies().regular

    val setupPrefs = remember(context) {
        context.getSharedPreferences("agy_host_prefs", android.content.Context.MODE_PRIVATE)
    }
    var laptopHost by remember {
        mutableStateOf(setupPrefs.getString("desktop_hub_host", "127.0.0.1") ?: "127.0.0.1")
    }
    var laptopPort by remember {
        mutableStateOf(setupPrefs.getInt("desktop_hub_port", 58999).toString())
    }
    var laptopToken by remember {
        mutableStateOf(secretStorage?.getDesktopHubToken().orEmpty())
    }
    var isConnecting by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = AgAccentBlue,
        unfocusedBorderColor = AgCardBorder,
        focusedTextColor = Color.White,
        unfocusedTextColor = AgForeground,
        focusedContainerColor = AgMutedSurface,
        unfocusedContainerColor = AgMutedSurface
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AgBackground)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(12.dp))
            AntigravityArchEmblem(modifier = Modifier.size(60.dp))
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "ANTIGRAVITY",
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontFamily = googleSans,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 4.sp
                ),
                color = Color.White
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Connect to your laptop",
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = googleSans,
                    fontWeight = FontWeight.Medium
                ),
                color = AgForeground
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Start bridge.py on your laptop, then enter its IP and pairing token. Your projects, chats and Voice Mode stay on the laptop.",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                color = AgMutedText,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp)
            )
            Spacer(modifier = Modifier.height(20.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = AgCard,
                border = BorderStroke(1.dp, AgAccentBlue.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Computer,
                            contentDescription = null,
                            tint = AgAccentBlue,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Laptop Companion",
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontFamily = googleSans,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = Color.White
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = laptopHost,
                            onValueChange = { laptopHost = it },
                            label = { Text("Laptop / Tailscale IP", fontSize = 11.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(2f),
                            colors = fieldColors
                        )
                        OutlinedTextField(
                            value = laptopPort,
                            onValueChange = { laptopPort = it.filter { ch -> ch.isDigit() } },
                            label = { Text("Port", fontSize = 11.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = fieldColors
                        )
                    }
                    OutlinedTextField(
                        value = laptopToken,
                        onValueChange = { laptopToken = it },
                        label = { Text("Pairing Token (from bridge.py)", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = fieldColors
                    )

                    val err = errorMessage
                    if (!err.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(AgError.copy(alpha = 0.14f))
                                .border(1.dp, AgError.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                                .padding(10.dp)
                        ) {
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = googleSans),
                                color = AgError
                            )
                        }
                    }

                    Button(
                        onClick = {
                            val mgr = hubConnectionManager ?: return@Button
                            if (isConnecting) return@Button
                            val p = laptopPort.toIntOrNull() ?: 58999
                            isConnecting = true
                            errorMessage = null
                            scope.launch {
                                val res = dev.agentic.core.network.hub.LaptopBridgeClient.connectAndSyncBundle(
                                    context = context,
                                    hubConnectionManager = mgr,
                                    modeManager = modeManager,
                                    rpcHandler = rpcHandler,
                                    host = laptopHost,
                                    port = p,
                                    pairingToken = laptopToken,
                                    useTls = false,
                                    forceBundleRefresh = true
                                )
                                if (res.isSuccess) {
                                    setupPrefs.edit()
                                        .putString("preferred_backend_mode", BackendMode.ORIGINAL_DESKTOP_HUB.name)
                                        .putString("desktop_hub_host", laptopHost.trim())
                                        .putInt("desktop_hub_port", p)
                                        .putBoolean("desktop_hub_tls", false)
                                        .apply()
                                    secretStorage?.saveDesktopHubToken(laptopToken)
                                    syncManager?.syncAll(force = true)
                                    isConnecting = false
                                    onSetupComplete()
                                } else {
                                    errorMessage = "Laptop connect failed: ${res.exceptionOrNull()?.message}"
                                    isConnecting = false
                                }
                            }
                        },
                        enabled = !isConnecting && laptopHost.isNotBlank() && laptopToken.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AgAccentBlue,
                            contentColor = Color.White
                        )
                    ) {
                        Text(
                            text = if (isConnecting) "Connecting & Syncing UI..." else "Connect to Laptop",
                            fontFamily = googleSans,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AntigravityArchEmblem(modifier: Modifier = Modifier) {
    androidx.compose.foundation.Image(
        painter = androidx.compose.ui.res.painterResource(id = dev.agentic.workspace.R.mipmap.ic_launcher_foreground),
        contentDescription = "Antigravity Logo",
        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
        modifier = modifier.scale(1.62f)
    )
}
