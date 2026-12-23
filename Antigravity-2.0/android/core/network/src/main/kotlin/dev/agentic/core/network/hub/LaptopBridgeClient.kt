package dev.agentic.core.network.hub

import android.content.Context
import dev.agentic.core.network.jetski.BundleValidationResult
import dev.agentic.core.network.jetski.FrontendUiMode
import dev.agentic.core.network.jetski.JetskiFrontendModeManager
import dev.agentic.core.network.jetski.LanguageServerGrpcWebHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Connects Antigravity 2.0 Android to the Laptop Companion Bridge (`bridge.py`),
 * optionally pulling the desktop Jetski Web UI bundle (~6.6 MB) in ~1 second so
 * the user can access shared laptop projects & chats without provisioning PRoot first.
 */
object LaptopBridgeClient {

    suspend fun connectAndSyncBundle(
        context: Context,
        hubConnectionManager: RemoteHubConnectionManager,
        modeManager: JetskiFrontendModeManager,
        rpcHandler: LanguageServerGrpcWebHandler?,
        host: String,
        port: Int,
        pairingToken: String,
        useTls: Boolean = false,
        forceBundleRefresh: Boolean = false
    ): Result<HubServerStatus> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        val cleanToken = pairingToken.trim()
        if (cleanHost.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Host IP/hostname cannot be empty"))
        }
        if (cleanToken.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Pairing token cannot be empty"))
        }

        val config = DesktopHubConfig(
            host = cleanHost,
            port = port,
            csrfToken = cleanToken,
            useTls = useTls
        )

        var connectRes = hubConnectionManager.connect(config)
        if (connectRes.isFailure) {
            kotlinx.coroutines.delay(900)
            connectRes = hubConnectionManager.connect(config)
        }
        if (connectRes.isFailure) {
            return@withContext connectRes
        }

        if (forceBundleRefresh || modeManager.currentBundle() == null) {
            val bundleUrl = "${config.baseUrl}/bridge/jetski-bundle.zip"
            val bundleRes = runCatching {
                val conn = (URL(bundleUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 30000
                    setRequestProperty(RemoteHubConnectionManager.HEADER_CSRF_TOKEN, cleanToken)
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Bridge bundle fetch failed (HTTP $code)")
                }
                val tempZip = File(context.cacheDir, "laptop_jetski_bundle.zip")
                conn.inputStream.use { inp ->
                    tempZip.outputStream().use { out -> inp.copyTo(out) }
                }
                val importRes = tempZip.inputStream().use { stream ->
                    modeManager.importBundleFromStream(stream, "laptop-companion-jetski.zip")
                }
                tempZip.delete()
                if (importRes !is BundleValidationResult.Valid) {
                    throw IllegalStateException("Invalid Jetski bundle from laptop bridge: $importRes")
                }
            }
            if (bundleRes.isFailure && modeManager.currentBundle() == null) {
                return@withContext Result.failure(
                    bundleRes.exceptionOrNull() ?: IllegalStateException("Failed to fetch Jetski UI bundle from laptop")
                )
            }
        }

        rpcHandler?.setBackendMode(BackendMode.ORIGINAL_DESKTOP_HUB)
        modeManager.switchToMode(FrontendUiMode.IMPORTED_JETSKI_WEB)
        connectRes
    }
}
