@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.agentic.workspace.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.agentic.core.network.jetski.JetskiWebViewRequestInterceptor
import dev.agentic.core.network.hub.BackendMode
import dev.agentic.core.network.jetski.LanguageServerGrpcWebHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.union
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.os.Bundle
import java.io.ByteArrayInputStream

private const val JETBOX_DARK_BG_COLOR = -0x1000000 // 0xFF000000.toInt() OLED Pure Black

/**
 * Hosts the original Antigravity `Jetski Web` React 19 SPA inside an Android [WebView],
 * routing static assets (`index.html`, `main.js`, `jetbox.css`, `compiled_tailwind.css`),
 * Web Workers (`diff_worker.js`, `workers/shiki_worker.js`), and Connect-RPC requests
 * (`/exa.language_server_pb.LanguageServerService/<Method>`) in-process via [JetskiWebViewRequestInterceptor].
 *
 * Also supports connecting to an explicit Remote Host URL when `remoteHostUrl` is provided.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun JetskiWebViewHost(
    requestInterceptor: JetskiWebViewRequestInterceptor,
    remoteHostUrl: String? = null,
    rpcHandler: LanguageServerGrpcWebHandler? = null,
    codeSyntaxTheme: String = "Default",
    layoutEmulation: String = "Auto",
    reloadSignal: Int = 0,
    showWebPreview: Boolean = false,
    webPreviewUrl: String = "http://127.0.0.1:3000",
    forwardedPorts: List<Int> = dev.agentic.feature.browser.DEFAULT_FORWARDED_PORTS,
    onAddForwardedPort: ((Int) -> Unit)? = null,
    onOpenWebPreview: ((String) -> Unit)? = null,
    onCloseWebPreview: (() -> Unit)? = null,
    isGitLinked: Boolean = false,
    onRequestGitLogin: ((String) -> Unit)? = null,
    onOpenHostControls: () -> Unit,
    onRetryDesktopHub: (() -> Unit)? = null,
    onSwitchToFallbackMode: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val diagnostics by requestInterceptor.diagnostics.collectAsState()

    val targetUrl = remember(remoteHostUrl, requestInterceptor.virtualOrigin) {
        if (!remoteHostUrl.isNullOrBlank()) {
            remoteHostUrl.trim()
        } else {
            "${requestInterceptor.virtualOrigin}/?hostTheme=dark"
        }
    }

    var isPageLoading by remember { mutableStateOf(true) }
    var canNavigateBack by remember { mutableStateOf(false) }
    var loadErrorDescription by remember { mutableStateOf<String?>(null) }
    var isDarkTheme by remember { mutableStateOf(true) }
    var decoratorActive by remember { mutableStateOf(false) }
    var contentMounted by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    androidx.compose.runtime.LaunchedEffect(reloadSignal, webViewRef) {
        if (reloadSignal > 0 && webViewRef != null) {
            webViewRef?.clearCache(true)
            webViewRef?.loadUrl(targetUrl)
        }
    }
    var isAppInForeground by remember { mutableStateOf(true) }
    var isSidebarDrawerOpen by remember { mutableStateOf(false) }
    var activeAgentCount by remember { mutableStateOf(0) }
    val lastFinishedNotifByCascade = remember { java.util.concurrent.ConcurrentHashMap<String, Long>() }

    var pendingFilePathCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var pendingPermissionRequest by remember { mutableStateOf<PermissionRequest?>(null) }

    val importRestartScope = androidx.compose.runtime.rememberCoroutineScope()
    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        val (guestPath, _) = if (treeUri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            dev.agentic.workspace.provider.AntigravityDocumentsProvider.importExistingFolderFromTreeUriWithStatus(
                context,
                treeUri
            )
        } else {
            null to false
        }
        val quoted = if (guestPath != null) JSONObject.quote(guestPath) else "null"
        webViewRef?.evaluateJavascript("window.__resolveAndroidFolderPicker?.($quoted);", null)
    }

    var pendingSaveAsSourceFile by remember { mutableStateOf<File?>(null) }
    val saveAsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val destUri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        val src = pendingSaveAsSourceFile
        pendingSaveAsSourceFile = null
        if (destUri != null && src != null && src.exists()) {
            importRestartScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val ok = runCatching {
                    context.contentResolver.openOutputStream(destUri)?.use { out ->
                        src.inputStream().use { input -> input.copyTo(out) }
                    }
                    true
                }.getOrDefault(false)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        context,
                        if (ok) "Saved ${src.name}" else "Failed to save ${src.name}",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    val fileChooserLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFilePathCallback
        pendingFilePathCallback = null
        if (callback != null) {
            val uris = if (result.resultCode == Activity.RESULT_OK) {
                val data = result.data
                val clipData = data?.clipData
                when {
                    clipData != null && clipData.itemCount > 0 -> {
                        Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
                    }
                    data?.data != null -> arrayOf(data.data!!)
                    else -> null
                }
            } else {
                null
            }
            if (uris.isNullOrEmpty()) {
                callback.onReceiveValue(uris)
            } else {
                importRestartScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val uploadsDir = File(context.filesDir, "local/uploads").apply { mkdirs() }
                    val nowMs = System.currentTimeMillis()
                    val existing = uploadsDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }.orEmpty()
                    var keptBytes = 0L
                    for (old in existing) {
                        val tooOld = (nowMs - old.lastModified()) > 2L * 60L * 60L * 1000L
                        if (tooOld || keptBytes > 50L * 1024L * 1024L) {
                            runCatching { old.delete() }
                        } else {
                            keptBytes += old.length()
                        }
                    }
                    val hasAllFiles = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
                        android.os.Environment.isExternalStorageManager()
                    val extRootPath = android.os.Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
                    val jsAssignments = StringBuilder("window.__agyStagedFilePaths = window.__agyStagedFilePaths || {};")
                    for (uri in uris) {
                        val displayName = runCatching {
                            context.contentResolver.query(
                                uri,
                                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                                null,
                                null,
                                null
                            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                        }.getOrNull()?.takeIf { it.isNotBlank() }
                            ?: uri.lastPathSegment?.substringAfterLast('/')
                            ?: "upload_${System.currentTimeMillis()}"
                        val safeName = displayName.replace(Regex("[/\\\\:*?\"<>|]+"), "_")
                            .ifBlank { "upload_${System.currentTimeMillis()}" }

                        var directGuestPath: String? = null
                        if (hasAllFiles) {
                            if (uri.scheme == "file") {
                                val p = uri.path.orEmpty()
                                if (p.startsWith("$extRootPath/") && File(p).isFile) {
                                    directGuestPath = "/tmp/gemini_app/storage/${p.removePrefix("$extRootPath/")}"
                                }
                            } else if (uri.authority == "com.android.externalstorage.documents") {
                                val docId = runCatching { android.provider.DocumentsContract.getDocumentId(uri) }.getOrNull().orEmpty()
                                if (docId.startsWith("primary:")) {
                                    val rel = docId.removePrefix("primary:").trimStart('/')
                                    if (rel.isNotEmpty() && File(extRootPath, rel).isFile) {
                                        directGuestPath = "/tmp/gemini_app/storage/$rel"
                                    }
                                }
                            }
                        }

                        if (directGuestPath != null) {
                            jsAssignments.append(" window.__agyStagedFilePaths[${JSONObject.quote(displayName)}] = ${JSONObject.quote(directGuestPath)};")
                            jsAssignments.append(" window.__agyStagedFilePaths[${JSONObject.quote(safeName)}] = ${JSONObject.quote(directGuestPath)};")
                        } else {
                            val destFile = File(uploadsDir, "${System.currentTimeMillis()}_$safeName")
                            runCatching {
                                context.contentResolver.openInputStream(uri)?.use { input ->
                                    destFile.outputStream().use { out -> input.copyTo(out) }
                                }
                                if (destFile.exists() && destFile.length() > 0L) {
                                    val guestPath = "/tmp/gemini_app/uploads/${destFile.name}"
                                    jsAssignments.append(" window.__agyStagedFilePaths[${JSONObject.quote(displayName)}] = ${JSONObject.quote(guestPath)};")
                                    jsAssignments.append(" window.__agyStagedFilePaths[${JSONObject.quote(safeName)}] = ${JSONObject.quote(guestPath)};")
                                }
                            }
                        }
                    }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        val wv = webViewRef
                        if (wv != null) {
                            wv.evaluateJavascript(jsAssignments.toString()) {
                                callback.onReceiveValue(uris)
                            }
                        } else {
                            callback.onReceiveValue(uris)
                        }
                    }
                }
            }
        }
    }

    var pendingSpeechStart by remember { mutableStateOf(false) }
    var awaitingExternalOAuth by remember { mutableStateOf(false) }

    val speechIntentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val text = matches?.firstOrNull()
            if (!text.isNullOrBlank()) {
                webViewRef?.evaluateJavascript("window.__insertRecognizedSpeech?.(${JSONObject.quote(text)});", null)
            }
        }
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingPermissionRequest
        pendingPermissionRequest = null
        if (req != null) {
            if (granted) {
                req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            } else {
                req.deny()
            }
        }
        if (pendingSpeechStart) {
            pendingSpeechStart = false
            if (granted) {
                webViewRef?.evaluateJavascript("window.__ANTIGRAVITY_ANDROID_BRIDGE__?.startSpeechToText?.();", null)
            }
        }
    }

    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    var speechRecognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }

    val webView = remember(context) {
        if ((context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(JETBOX_DARK_BG_COLOR)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                // Keep false so window.innerWidth matches the phone's true CSS pixel width (< 640px),
                // activating Jetski Web's built-in mobile layout (HE() === true) and 100% / 100dvh sizing.
                useWideViewPort = false
                loadWithOverviewMode = false
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                allowFileAccess = false
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    isAlgorithmicDarkeningAllowed = false
                }
            }
            runCatching {
                android.webkit.CookieManager.getInstance().setAcceptCookie(true)
                android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }

            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun triggerHaptic(type: String) {
                        if (type.equals("click_sound", ignoreCase = true) || type.equals("sound", ignoreCase = true)) {
                            post { playSoundEffect(android.view.SoundEffectConstants.CLICK) }
                            return
                        }
                        val hapticType = when (type.lowercase()) {
                            "light", "tick" -> dev.agentic.core.designsystem.HapticEngine.HapticType.LIGHT_TICK
                            "heavy", "snap" -> dev.agentic.core.designsystem.HapticEngine.HapticType.HEAVY_SNAP
                            "confirm", "success" -> dev.agentic.core.designsystem.HapticEngine.HapticType.CONFIRMATION
                            "reject", "error" -> dev.agentic.core.designsystem.HapticEngine.HapticType.REJECT_ERROR
                            else -> dev.agentic.core.designsystem.HapticEngine.HapticType.STANDARD_CLICK
                        }
                        dev.agentic.core.designsystem.HapticEngine.perform(hapticType, this@apply)
                    }

                    @JavascriptInterface
                    fun openNativeControls() {
                        post { onOpenHostControls() }
                    }

                    @JavascriptInterface
                    fun reportDecoratorReady(active: Boolean) {
                        post {
                            decoratorActive = active
                            if (active) contentMounted = true
                        }
                    }

                    @JavascriptInterface
                    fun reportContentMounted() {
                        post { contentMounted = true }
                    }

                    @JavascriptInterface
                    fun hasAllFilesAccess(): Boolean {
                        return dev.agentic.workspace.provider.AntigravityDocumentsProvider.hasAllFilesAccess()
                    }

                    @JavascriptInterface
                    fun requestAllFilesAccess() {
                        mainHandler.post {
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                                val pkgIntent = Intent(
                                    android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    android.net.Uri.parse("package:${context.packageName}")
                                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                                val ok = runCatching { context.startActivity(pkgIntent); true }.getOrDefault(false)
                                if (!ok) {
                                    runCatching {
                                        context.startActivity(
                                            Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    @JavascriptInterface
                    fun getStatusBarInsetDp(): Float {
                        val rootInsets = androidx.core.view.ViewCompat.getRootWindowInsets(this@apply)
                        val insetPx = rootInsets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars())?.top
                        if (insetPx != null && insetPx >= 0) {
                            return insetPx / context.resources.displayMetrics.density
                        }
                        val res = context.resources
                        val resId = res.getIdentifier("status_bar_height", "dimen", "android")
                        val px = if (resId > 0) res.getDimensionPixelSize(resId) else 0
                        return px / res.displayMetrics.density
                    }

                    @JavascriptInterface
                    fun getNavBarInsetDp(): Float {
                        val rootInsets = androidx.core.view.ViewCompat.getRootWindowInsets(this@apply)
                        val insetPx = rootInsets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())?.bottom
                        if (insetPx != null && insetPx >= 0) {
                            return insetPx / context.resources.displayMetrics.density
                        }
                        val res = context.resources
                        val resId = res.getIdentifier("navigation_bar_height", "dimen", "android")
                        val px = if (resId > 0) res.getDimensionPixelSize(resId) else 0
                        return px / res.displayMetrics.density
                    }

                    @JavascriptInterface
                    fun listWorkspaceFolders(): String {
                        val arr = JSONArray()
                        val linked = dev.agentic.workspace.provider.AntigravityDocumentsProvider.listLinkedWorkspaceFolders(context)
                        for ((folderName, guestPath) in linked) {
                            val obj = org.json.JSONObject()
                            obj.put("name", folderName)
                            obj.put("path", guestPath)
                            arr.put(obj)
                        }
                        return arr.toString()
                    }

                    @JavascriptInterface
                    fun createWorkspaceFolder(name: String): String {
                        val sanitized = name.trim()
                            .replace(Regex("[/\\\\:*?\"<>|]+"), "-")
                            .trim('.', ' ')
                            .ifEmpty { "my-project" }
                        dev.agentic.workspace.provider.AntigravityDocumentsProvider.createAndLinkProjectFolder(
                            context,
                            sanitized
                        )
                        return "/tmp/gemini_app/workspaces/$sanitized"
                    }

                    @JavascriptInterface
                    fun cacheZeroProjectSnapshot(cascadeId: String, summary: String, stepsResponseJson: String) {
                        rpcHandler?.cacheZeroProjectSnapshot(cascadeId, summary, stepsResponseJson)
                    }

                    @JavascriptInterface
                    fun markZeroProjectDeleted(cascadeId: String) {
                        rpcHandler?.markZeroProjectDeleted(cascadeId)
                    }

                    @JavascriptInterface
                    fun pickExistingFolder() {
                        mainHandler.post {
                            try {
                                folderPickerLauncher.launch(null)
                            } catch (e: Exception) {
                                Log.w("JetskiWebViewHost", "pickExistingFolder failed: ${e.message}")
                                webViewRef?.evaluateJavascript("window.__resolveAndroidFolderPicker?.(null);", null)
                            }
                        }
                    }

                    private fun sanitizeAppStorageJson(obj: JSONObject, isInitialRead: Boolean): Boolean {
                        var modified = false
                        val keysToRemove = mutableListOf<String>()
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            if (key.startsWith("antigravity-multi-conversation-layout")) {
                                keysToRemove.add(key)
                            }
                        }
                        for (key in keysToRemove) {
                            obj.remove(key)
                            modified = true
                        }
                        return modified
                    }

                    @JavascriptInterface
                    fun nativeStorageGetItems(): String {
                        val storageFile = File(context.filesDir, "app_storage.json")
                        return if (storageFile.exists()) {
                            try {
                                val raw = storageFile.readText()
                                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return raw
                                if (sanitizeAppStorageJson(obj, isInitialRead = true)) {
                                    val cleaned = obj.toString(2)
                                    runCatching { storageFile.writeText(cleaned) }
                                    cleaned
                                } else {
                                    raw
                                }
                            } catch (_: Exception) {
                                "{}"
                            }
                        } else {
                            "{}"
                        }
                    }

                    @JavascriptInterface
                    fun nativeStorageUpdateItems(changesJson: String) {
                        try {
                            val storageFile = File(context.filesDir, "app_storage.json")
                            val currentObj = if (storageFile.exists()) {
                                try { JSONObject(storageFile.readText()) } catch (_: Exception) { JSONObject() }
                            } else {
                                JSONObject()
                            }
                            val changes = JSONObject(changesJson)
                            val keys = changes.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                if (changes.isNull(key)) {
                                    currentObj.remove(key)
                                } else {
                                    currentObj.put(key, changes.opt(key))
                                }
                            }
                            sanitizeAppStorageJson(currentObj, isInitialRead = false)
                            storageFile.writeText(currentObj.toString(2))
                        } catch (e: Exception) {
                            Log.w("JetskiWebViewHost", "Failed to update nativeStorage: ${e.message}")
                        }
                    }

                    @JavascriptInterface
                    fun sendNotification(title: String, body: String, silent: Boolean, payloadJson: String) {
                        Thread({
                            try {
                                val parsedPayload = runCatching { org.json.JSONObject(payloadJson) }.getOrNull()
                                val cascadeId = parsedPayload?.optString("cascadeId").orEmpty()
                                val notifType = parsedPayload?.optString("type").orEmpty()
                                // Note: Frontend sets payload.type = "request_action" on both permission prompts
                                // and "agent-finished-*" notifications. Identify completion notifications by body/title.
                                val isAgentFinished = notifType != "request_action" ||
                                    body.startsWith("Agent finished") ||
                                    title == "Antigravity" ||
                                    title == "Jetski"
                                if (isAgentFinished && isAppInForeground) {
                                    return@Thread
                                }
                                if (isAgentFinished && cascadeId.isNotBlank()) {
                                    val now = System.currentTimeMillis()
                                    val prev = lastFinishedNotifByCascade[cascadeId] ?: 0L
                                    if (now - prev < 3000L) return@Thread
                                    lastFinishedNotifByCascade[cascadeId] = now
                                }
                                var resolvedTitle = title
                                var resolvedBody = body
                                if (cascadeId.isNotBlank() && isAgentFinished) {
                                    val assistantText = rpcHandler?.hubProxyHandler?.connectionManager
                                        ?.fetchLatestAssistantMessageBlocking(cascadeId)
                                    if (!assistantText.isNullOrBlank()) {
                                        val cleanSummary = body.removePrefix("Agent finished:").trim()
                                        if (cleanSummary.isNotBlank()) resolvedTitle = cleanSummary
                                        resolvedBody = assistantText
                                    }
                                }
                                val notificationManager = ContextCompat.getSystemService(context, NotificationManager::class.java)
                                if (notificationManager != null) {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        val chId = if (silent) "antigravity_notifications" else "antigravity_alerts_v2"
                                        val channel = NotificationChannel(
                                            chId,
                                            "Antigravity Alerts",
                                            if (silent) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_HIGH
                                        )
                                        notificationManager.createNotificationChannel(channel)
                                    }
                                    val intent = Intent(context, dev.agentic.workspace.MainActivity::class.java).apply {
                                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                        putExtra("notification_payload", payloadJson)
                                    }
                                    val pendingIntent = PendingIntent.getActivity(
                                        context,
                                        0,
                                        intent,
                                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                    )
                                    val chId = if (silent) "antigravity_notifications" else "antigravity_alerts_v2"
                                    val notification = NotificationCompat.Builder(context, chId)
                                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                                        .setContentTitle(resolvedTitle)
                                        .setContentText(resolvedBody)
                                        .setStyle(NotificationCompat.BigTextStyle().bigText(resolvedBody))
                                        .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
                                        .setAutoCancel(true)
                                        .setContentIntent(pendingIntent)
                                        .build()
                                    notificationManager.notify((System.currentTimeMillis() % 100000).toInt(), notification)
                                }
                            } catch (e: Exception) {
                                Log.w("JetskiWebViewHost", "Notification send failed: ${e.message}")
                            }
                        }, "agy-notif-sender").start()
                    }

                    @JavascriptInterface
                    fun openNotificationSettings() {
                        try {
                            val intent = Intent().apply {
                                action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
                                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                            }
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            Log.w("JetskiWebViewHost", "Open notification settings failed: ${e.message}")
                        }
                    }

                    @JavascriptInterface
                    fun openExternal(url: String) {
                        try {
                            val uri = Uri.parse(url)
                            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                                val scheme = uri.scheme?.lowercase()
                                if (scheme == "http" || scheme == "https") {
                                    awaitingExternalOAuth = true
                                    // Launch as Chrome Custom Tab in the same task so OAuth returns cleanly to the app
                                    val bundle = android.os.Bundle().apply {
                                        putBinder("android.support.customtabs.extra.SESSION", null)
                                    }
                                    putExtras(bundle)
                                    putExtra("android.support.customtabs.extra.TOOLBAR_COLOR", android.graphics.Color.BLACK)
                                    if (context !is Activity) {
                                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                    }
                                } else {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                            }
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            Log.w("JetskiWebViewHost", "Open external failed for $url: ${e.message}")
                        }
                    }

                    @JavascriptInterface
                    fun bringToFront() {
                        try {
                            val act = context as? Activity
                            val intent = Intent(context, act?.javaClass ?: Class.forName("dev.agentic.workspace.MainActivity")).apply {
                                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                            }
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            Log.w("JetskiWebViewHost", "bringToFront failed: ${e.message}")
                        }
                    }

                    @JavascriptInterface
                    fun revealInFilePicker(path: String) {
                        Log.i("JetskiWebViewHost", "revealInFilePicker: $path")
                        mainHandler.post {
                            fun launchFilesUri(uri: android.net.Uri, mime: String?): Boolean {
                                val filesPkgs = listOf(
                                    null,
                                    "com.google.android.documentsui",
                                    "com.android.documentsui",
                                    "com.google.android.apps.nbu.files"
                                )
                                for (pkg in filesPkgs) {
                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                        if (mime != null) setDataAndType(uri, mime) else data = uri
                                        if (pkg != null) setPackage(pkg)
                                        addFlags(
                                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                                Intent.FLAG_ACTIVITY_NEW_TASK
                                        )
                                    }
                                    if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) {
                                        return true
                                    }
                                }
                                return false
                            }

                            try {
                                val normalizedPath = runCatching {
                                    java.net.URLDecoder.decode(
                                        path.removePrefix("file://").substringBefore('#').substringBefore('?').trim(),
                                        "UTF-8"
                                    )
                                }.getOrDefault(
                                    path.removePrefix("file://").substringBefore('#').substringBefore('?').trim()
                                )
                                val isWorkspaceOrStorage = normalizedPath.startsWith("/tmp/gemini_app/workspaces/") ||
                                    normalizedPath.startsWith("/tmp/gemini_app/storage/")
                                if (!isWorkspaceOrStorage && normalizedPath.startsWith("/")) {
                                    val internalPrFile = File(context.filesDir, "rootfs$normalizedPath")
                                    if (internalPrFile.exists() && internalPrFile.isFile) {
                                        val cleanTitle = internalPrFile.name.replace(Regex("^\\d{10,}_"), "").ifBlank { internalPrFile.name }
                                        val ext = cleanTitle.substringAfterLast('.', "").lowercase()
                                        val resolvedMime = android.webkit.MimeTypeMap.getSingleton()
                                            .getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                                        val uniqueTitle = resolveUniqueDownloadName(context, cleanTitle, resolvedMime)
                                        pendingSaveAsSourceFile = internalPrFile
                                        val createIntent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                            addCategory(Intent.CATEGORY_OPENABLE)
                                            type = resolvedMime
                                            putExtra(Intent.EXTRA_TITLE, uniqueTitle)
                                        }
                                        saveAsLauncher.launch(createIntent)
                                        return@post
                                    }
                                }
                                val resolvedTarget = dev.agentic.workspace.provider.AntigravityDocumentsProvider
                                    .resolveHostPathForWorkspaceUri(context, path)
                                val realDir = if (resolvedTarget.isFile || (!resolvedTarget.exists() && resolvedTarget.name.contains('.'))) {
                                    resolvedTarget.parentFile ?: resolvedTarget
                                } else {
                                    resolvedTarget
                                }
                                if (!realDir.exists()) realDir.mkdirs()

                                val extRootPath = android.os.Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
                                val realPath = realDir.absolutePath
                                if (realPath == extRootPath || realPath.startsWith("$extRootPath/")) {
                                    val rel = realPath.removePrefix(extRootPath).trimStart('/')
                                    val extDocId = if (rel.isEmpty()) "primary:" else "primary:$rel"
                                    val extDocUri = android.provider.DocumentsContract.buildDocumentUri(
                                        "com.android.externalstorage.documents",
                                        extDocId
                                    )
                                    if (launchFilesUri(extDocUri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR)) {
                                        return@post
                                    }
                                }

                                val docId = dev.agentic.workspace.provider.AntigravityDocumentsProvider.documentIdForPath(context, path)
                                val docUri = android.provider.DocumentsContract.buildDocumentUri(
                                    dev.agentic.workspace.provider.AntigravityDocumentsProvider.AUTHORITY,
                                    docId
                                )
                                if (launchFilesUri(docUri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR)) {
                                    return@post
                                }

                                val extRootUri = android.provider.DocumentsContract.buildRootUri(
                                    "com.android.externalstorage.documents",
                                    "primary"
                                )
                                if (launchFilesUri(extRootUri, null)) {
                                    return@post
                                }

                                val agyRootUri = android.provider.DocumentsContract.buildRootUri(
                                    dev.agentic.workspace.provider.AntigravityDocumentsProvider.AUTHORITY,
                                    "antigravity_workspaces_root"
                                )
                                if (launchFilesUri(agyRootUri, null)) {
                                    return@post
                                }

                                android.widget.Toast.makeText(context, "Project folder: ${realDir.absolutePath}", android.widget.Toast.LENGTH_LONG).show()
                            } catch (e: Exception) {
                                Log.w("JetskiWebViewHost", "Failed to open Android Files app for $path: ${e.message}")
                                android.widget.Toast.makeText(context, "Could not open Files app: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    }

                    @JavascriptInterface
                    fun updateActiveAgentCount(count: Int) {
                        activeAgentCount = count.coerceAtLeast(0)
                        Log.d("JetskiWebViewHost", "Active agent count updated: $count")
                    }

                    @JavascriptInterface
                    fun isAppInForeground(): Boolean = isAppInForeground

                    @JavascriptInterface
                    fun getCodeSyntaxTheme(): String = codeSyntaxTheme

                    @JavascriptInterface
                    fun getLayoutEmulation(): String = layoutEmulation

                    @JavascriptInterface
                    fun openWebPreview(url: String) {
                        mainHandler.post {
                            onOpenWebPreview?.invoke(url)
                        }
                    }

                    @JavascriptInterface
                    fun getStreamProxyPort(): Int {
                        return rpcHandler?.hubProxyHandler?.getOrStartStreamProxyPort() ?: 0
                    }

                    @JavascriptInterface
                    fun setDarkTheme(isDark: Boolean) {
                        mainHandler.post {
                            try {
                                isDarkTheme = isDark
                                this@apply.setBackgroundColor(
                                    if (isDark) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                                )
                                val window = (context as? Activity)?.window ?: return@post
                                @Suppress("DEPRECATION")
                                window.navigationBarColor =
                                    if (isDark) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                                val controller = androidx.core.view.WindowCompat.getInsetsController(window, this@apply)
                                controller.isAppearanceLightStatusBars = !isDark
                                controller.isAppearanceLightNavigationBars = !isDark
                            } catch (e: Exception) {
                                Log.w("JetskiWebViewHost", "Failed to update system bar theme: ${e.message}")
                            }
                        }
                    }

                    @JavascriptInterface
                    fun getStoredDeepLink(): String {
                        val pending = dev.agentic.workspace.MainActivity.pendingDeepLink
                        dev.agentic.workspace.MainActivity.pendingDeepLink = null
                        return pending ?: ""
                    }

                    @JavascriptInterface
                    fun getPendingShareText(): String {
                        val pending = dev.agentic.workspace.MainActivity.pendingShareText
                        dev.agentic.workspace.MainActivity.pendingShareText = null
                        return pending ?: ""
                    }

                    @JavascriptInterface
                    fun getLogs(): String {
                        return "Antigravity Android Standalone Runtime"
                    }

                    @JavascriptInterface
                    fun hideKeyboard() {
                        mainHandler.post {
                            val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                                as? android.view.inputmethod.InputMethodManager
                            val token = webViewRef?.windowToken
                                ?: (context as? android.app.Activity)?.window?.decorView?.windowToken
                            if (token != null) {
                                imm?.hideSoftInputFromWindow(token, 0)
                            }
                        }
                    }

                    @JavascriptInterface
                    fun navigateBrowser(tabKey: String, url: String) {
                        Log.i("JetskiWebViewHost", "navigateBrowser tab=$tabKey url=$url")
                        openExternal(url)
                    }

                    @JavascriptInterface
                    fun downloadBase64File(base64OrDataUrl: String, fileName: String, mimeType: String) {
                        Log.i("JetskiWebViewHost", "downloadBase64File fileName=$fileName mimeType=$mimeType")
                        Thread({
                            saveBase64DownloadToDevice(context, mainHandler, base64OrDataUrl, fileName, mimeType)
                        }, "agy-blob-download").start()
                    }

                    @JavascriptInterface
                    fun downloadUrl(url: String, filenameHint: String) {
                        Log.i("JetskiWebViewHost", "downloadUrl url=$url hint=$filenameHint")
                        mainHandler.post {
                            if (url.startsWith("blob:") || url.startsWith("data:") || url.startsWith(requestInterceptor.virtualOrigin)) {
                                val safeUrl = JSONObject.quote(url)
                                val safeName = JSONObject.quote(filenameHint)
                                this@apply.evaluateJavascript(
                                    """
                                    (function(){
                                      var u=$safeUrl, fn=$safeName, b=window.__ANTIGRAVITY_ANDROID_BRIDGE__;
                                      if (!b || !b.downloadBase64File) return;
                                      fetch(u).then(function(r){ return r.blob(); }).then(function(blob){
                                        var fr = new FileReader();
                                        fr.onloadend = function(){ if (typeof fr.result==='string') b.downloadBase64File(fr.result, fn || 'download', blob.type || ''); };
                                        fr.readAsDataURL(blob);
                                      }).catch(function(e){});
                                    })();
                                    """.trimIndent(),
                                    null
                                )
                            } else {
                                val userAgent = this@apply.settings.userAgentString
                                enqueueHttpDownloadToDevice(
                                    context = context,
                                    mainHandler = mainHandler,
                                    url = url,
                                    userAgent = userAgent,
                                    contentDisposition = null,
                                    mimeType = null,
                                    filenameHint = filenameHint
                                ) { fallbackUrl ->
                                    openExternal(fallbackUrl)
                                }
                            }
                        }
                    }

                    private var activeSpeechSettled = true
                    private var activeSpeechPartial = ""
                    private var speechTimeoutRunnable: Runnable? = null

                    @JavascriptInterface
                    fun startSpeechToText() {
                        mainHandler.post {
                            try {
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                    pendingSpeechStart = true
                                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    return@post
                                }
                                val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak now...")
                                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                                }
                                if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                                    Log.w("JetskiWebViewHost", "SpeechRecognizer service unavailable; launching system speech intent")
                                    speechIntentLauncher.launch(recognizerIntent)
                                    return@post
                                }
                                speechTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                                speechTimeoutRunnable = null
                                fun launchRecognizer(retried: Boolean, forceRecreate: Boolean = false) {
                                    if (forceRecreate) {
                                        speechRecognizer?.destroy()
                                        speechRecognizer = null
                                    } else if (!activeSpeechSettled) {
                                        runCatching { speechRecognizer?.cancel() }
                                    }
                                    val recognizer = speechRecognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also {
                                        speechRecognizer = it
                                    }
                                    var insertedFinal = false
                                    var lastPartialText = ""
                                    var readyForSpeech = false
                                    activeSpeechSettled = false
                                    activeSpeechPartial = ""
                                    recognizer.setRecognitionListener(object : RecognitionListener {
                                        override fun onReadyForSpeech(params: Bundle?) {
                                            readyForSpeech = true
                                        }
                                        override fun onBeginningOfSpeech() {}
                                        override fun onRmsChanged(rmsdB: Float) {}
                                        override fun onBufferReceived(buffer: ByteArray?) {}
                                        override fun onEndOfSpeech() {}
                                        override fun onError(error: Int) {
                                            Log.w("JetskiWebViewHost", "SpeechRecognizer error: $error (ready=$readyForSpeech, retried=$retried)")
                                            if (!readyForSpeech && !retried && (error == 11 || error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)) {
                                                mainHandler.postDelayed({ launchRecognizer(retried = true, forceRecreate = true) }, 160)
                                                return
                                            }
                                            activeSpeechSettled = true
                                            speechTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                                            if (!insertedFinal && lastPartialText.isNotBlank()) {
                                                insertedFinal = true
                                                val fallbackText = lastPartialText
                                                activeSpeechPartial = ""
                                                this@apply.evaluateJavascript("window.__insertRecognizedSpeech?.(${JSONObject.quote(fallbackText)});", null)
                                            } else if (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                                                this@apply.evaluateJavascript("window.__agyResetMicVisual?.();", null)
                                                runCatching { speechIntentLauncher.launch(recognizerIntent) }
                                            } else {
                                                this@apply.evaluateJavascript("window.__agyResetMicVisual?.();", null)
                                            }
                                        }
                                        override fun onResults(results: Bundle?) {
                                            activeSpeechSettled = true
                                            speechTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                                            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                            val text = matches?.firstOrNull()?.takeIf { it.isNotBlank() } ?: lastPartialText
                                            if (text.isNotBlank()) {
                                                insertedFinal = true
                                                activeSpeechPartial = ""
                                                this@apply.evaluateJavascript("window.__insertRecognizedSpeech?.(${JSONObject.quote(text)});", null)
                                            } else {
                                                this@apply.evaluateJavascript("window.__agyResetMicVisual?.();", null)
                                            }
                                        }
                                        override fun onPartialResults(partialResults: Bundle?) {
                                            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                            val text = matches?.firstOrNull()
                                            if (!text.isNullOrBlank() && !insertedFinal) {
                                                lastPartialText = text
                                                activeSpeechPartial = text
                                                Log.d("JetskiWebViewHost", "Speech partial result: $text")
                                            }
                                        }
                                        override fun onEvent(eventType: Int, params: Bundle?) {}
                                    })
                                    try {
                                        recognizer.startListening(recognizerIntent)
                                    } catch (e: Exception) {
                                        activeSpeechSettled = true
                                        Log.e("JetskiWebViewHost", "Failed to start speech recognition: ${e.message}", e)
                                        this@apply.evaluateJavascript("window.__agyResetMicVisual?.();", null)
                                    }
                                }
                                launchRecognizer(false)
                            } catch (e: Exception) {
                                activeSpeechSettled = true
                                Log.e("JetskiWebViewHost", "Failed to start speech recognition: ${e.message}", e)
                                this@apply.evaluateJavascript("window.__agyResetMicVisual?.();", null)
                            }
                        }
                    }

                    @JavascriptInterface
                    fun stopSpeechToText() {
                        mainHandler.post {
                            this@apply.evaluateJavascript("window.__agyResetMicVisual?.();", null)
                            try {
                                speechRecognizer?.stopListening()
                            } catch (e: Exception) {
                                Log.w("JetskiWebViewHost", "Error stopping speech recognition: ${e.message}")
                            }
                            speechTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                            val fallback = Runnable {
                                if (!activeSpeechSettled) {
                                    activeSpeechSettled = true
                                    val partial = activeSpeechPartial
                                    activeSpeechPartial = ""
                                    if (partial.isNotBlank()) {
                                        this@apply.evaluateJavascript("window.__insertRecognizedSpeech?.(${JSONObject.quote(partial)});", null)
                                    } else {
                                        this@apply.evaluateJavascript("window.__agyResetMicVisual?.();", null)
                                    }
                                }
                            }
                            speechTimeoutRunnable = fallback
                            mainHandler.postDelayed(fallback, 500L)
                        }
                    }

                    @JavascriptInterface
                    fun requestGitLogin(reason: String) {
                        mainHandler.post {
                            onRequestGitLogin?.invoke(reason.ifBlank { "Git command in PRoot" })
                        }
                    }

                    @JavascriptInterface
                    fun isDesktopHubMode(): Boolean {
                        return rpcHandler?.backendMode == BackendMode.ORIGINAL_DESKTOP_HUB
                    }

                    @JavascriptInterface
                    fun isDesktopOfflineMode(): Boolean {
                        if (rpcHandler?.backendMode != BackendMode.ORIGINAL_DESKTOP_HUB) return false
                        val mgr = rpcHandler.hubProxyHandler?.connectionManager ?: return false
                        return !mgr.isDesktopReachable.value || mgr.getActiveConfig() == null
                    }

                    @JavascriptInterface
                    fun getCachedConversationIdsJson(): String {
                        val ids = rpcHandler?.hubProxyHandler?.conversationCache?.getCachedConversationIds().orEmpty()
                        return JSONArray(ids.toList()).toString()
                    }

                    @JavascriptInterface
                    fun getPendingSyncIdsJson(): String {
                        val ids = rpcHandler?.hubProxyHandler?.conversationCache?.getPendingSyncIds().orEmpty()
                        return JSONArray(ids).toString()
                    }

                    @JavascriptInterface
                    fun markChatRequestedForNextSync(cascadeId: String): Boolean {
                        val cache = rpcHandler?.hubProxyHandler?.conversationCache ?: return false
                        return cache.markChatPendingSync(cascadeId)
                    }

                    @JavascriptInterface
                    fun queueOfflineMessage(cascadeId: String, previewText: String, requestJson: String): String {
                        val cache = rpcHandler?.hubProxyHandler?.conversationCache ?: return "{}"
                        val entry = cache.enqueueOutboxMessage(cascadeId, previewText, requestJson)
                        return org.json.JSONObject().apply {
                            put("id", entry.id)
                            put("cascadeId", entry.cascadeId)
                            put("previewText", entry.previewText)
                            put("createdAtMs", entry.createdAtMs)
                        }.toString()
                    }

                    @JavascriptInterface
                    fun getOfflineOutboxJson(): String {
                        return rpcHandler?.hubProxyHandler?.conversationCache?.getOutboxMessagesJson() ?: "[]"
                    }

                    @JavascriptInterface
                    fun cancelOfflineOutboxMessage(id: String): Boolean {
                        return rpcHandler?.hubProxyHandler?.conversationCache?.removeOutboxMessage(id) ?: false
                    }

                    @JavascriptInterface
                    fun retryDesktopReconnect() {
                        mainHandler.post {
                            onRetryDesktopHub?.invoke()
                        }
                    }

                    @JavascriptInterface
                    fun setSidebarOpen(open: Boolean) {
                        mainHandler.post {
                            isSidebarDrawerOpen = open
                        }
                    }
                },
                "__ANTIGRAVITY_ANDROID_BRIDGE__"
            )
        }
    }

    val hubConnectionState = remember {
        androidx.compose.runtime.mutableStateOf(requestInterceptor.hubConnectionStateFlow?.value)
    }
    androidx.compose.runtime.LaunchedEffect(requestInterceptor) {
        val flow = requestInterceptor.hubConnectionStateFlow ?: return@LaunchedEffect
        flow.collect { hubConnectionState.value = it }
    }
    val hubProxy = rpcHandler?.hubProxyHandler
    val isDesktopReachable by (hubProxy?.connectionManager?.isDesktopReachable
        ?: kotlinx.coroutines.flow.MutableStateFlow(true)
    ).collectAsState()
    val hasOfflineCache = remember(rpcHandler, hubConnectionState.value) {
        hubProxy?.conversationCache?.hasDesktopOfflineCache() == true
    }
    var offlineBrowseUnlocked by remember { mutableStateOf(false) }

    androidx.compose.runtime.LaunchedEffect(hubProxy, webViewRef) {
        hubProxy?.onUncachedOfflineChat = { cid ->
            mainHandler.post {
                webViewRef?.evaluateJavascript(
                    "window.__agyShowUncachedOfflineBanner?.(${JSONObject.quote(cid)});",
                    null
                )
            }
        }
        val mgr = hubProxy?.connectionManager ?: return@LaunchedEffect
        var prevEpoch = mgr.connectionEpoch.value
        mgr.connectionEpoch.collect { epoch ->
            if (epoch > prevEpoch && mgr.isDesktopReachable.value) {
                prevEpoch = epoch
                mainHandler.postDelayed({
                    webViewRef?.evaluateJavascript("window.__agyOnHubReconnected?.();", null)
                }, 450L)
            }
        }
    }

    androidx.compose.runtime.LaunchedEffect(isDesktopReachable, hubConnectionState.value, hasOfflineCache, rpcHandler?.backendMode) {
        if (rpcHandler?.backendMode == BackendMode.ORIGINAL_DESKTOP_HUB &&
            hasOfflineCache &&
            hubConnectionState.value is dev.agentic.core.network.hub.HubConnectionState.Error
        ) {
            offlineBrowseUnlocked = true
        }
        webViewRef?.evaluateJavascript("window.__agyRefreshOfflineUiState?.();", null)
    }
    val isHubReady = remember(hubConnectionState.value, remoteHostUrl, offlineBrowseUnlocked) {
        remoteHostUrl != null ||
            requestInterceptor.isHubConnected() ||
            (rpcHandler?.backendMode == BackendMode.ORIGINAL_DESKTOP_HUB && offlineBrowseUnlocked)
    }
    val waitingHtml = remember {
        """
        <!doctype html>
        <html>
        <head><meta name="viewport" content="width=device-width,initial-scale=1"></head>
        <body style="margin:0;background:#000000;"></body>
        </html>
        """.trimIndent()
    }

    DisposableEffect(webView, requestInterceptor, targetUrl, isHubReady) {
        webViewRef = webView
        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            Log.i("JetskiWebViewHost", "onDownloadStart url=$url mime=$mimetype cd=$contentDisposition")
            if (url.isNullOrBlank()) return@setDownloadListener
            val guessedName = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimetype)
            if (url.startsWith("blob:") || url.startsWith("data:") || url.startsWith(requestInterceptor.virtualOrigin)) {
                val safeUrl = JSONObject.quote(url)
                val safeName = JSONObject.quote(guessedName)
                val safeMime = JSONObject.quote(mimetype ?: "")
                webView.evaluateJavascript(
                    """
                    (function(){
                      var u=$safeUrl, fn=$safeName, mt=$safeMime, b=window.__ANTIGRAVITY_ANDROID_BRIDGE__;
                      if (!b || !b.downloadBase64File) return;
                      fetch(u).then(function(r){ return r.blob(); }).then(function(blob){
                        var fr = new FileReader();
                        fr.onloadend = function(){ if (typeof fr.result==='string') b.downloadBase64File(fr.result, fn, mt || blob.type || ''); };
                        fr.readAsDataURL(blob);
                      }).catch(function(e){
                        if (u.startsWith('data:')) b.downloadBase64File(u, fn, mt);
                      });
                    })();
                    """.trimIndent(),
                    null
                )
            } else {
                enqueueHttpDownloadToDevice(
                    context = context,
                    mainHandler = mainHandler,
                    url = url,
                    userAgent = userAgent,
                    contentDisposition = contentDisposition,
                    mimeType = mimetype,
                    filenameHint = guessedName
                ) { fallbackUrl ->
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val reqUrl = request?.url?.toString() ?: return false
                if (!request.isForMainFrame) return false
                val isAppOrigin = reqUrl.startsWith(requestInterceptor.virtualOrigin) ||
                    (!remoteHostUrl.isNullOrBlank() && reqUrl.startsWith(remoteHostUrl.trim().substringBefore('/', remoteHostUrl.trim()))) ||
                    reqUrl.startsWith("http://127.0.0.1") ||
                    reqUrl.startsWith("http://localhost")
                if (isAppOrigin) return false
                if (reqUrl.startsWith("http://") || reqUrl.startsWith("https://")) {
                    val isLikelyDownload = Regex("[?&](?:download|export|alt=media|response-content-disposition)=", RegexOption.IGNORE_CASE).containsMatchIn(reqUrl) ||
                        Regex("\\.(?:zip|tar|gz|pdf|json|txt|md|csv|log|py|js|ts|kt|java|xml|yaml|yml|png|jpg|jpeg|webp|apk)(?:[?#]|$)", RegexOption.IGNORE_CASE).containsMatchIn(reqUrl)
                    if (isLikelyDownload) {
                        val guessedName = android.webkit.URLUtil.guessFileName(reqUrl, null, null)
                        enqueueHttpDownloadToDevice(
                            context = context,
                            mainHandler = mainHandler,
                            url = reqUrl,
                            userAgent = view?.settings?.userAgentString,
                            contentDisposition = null,
                            mimeType = null,
                            filenameHint = guessedName
                        ) { fallbackUrl ->
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                        return true
                    }
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(reqUrl)).apply {
                            val bundle = Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) }
                            putExtras(bundle)
                            putExtra("android.support.customtabs.extra.TOOLBAR_COLOR", android.graphics.Color.BLACK)
                            if (context !is Activity) flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        context.startActivity(intent)
                    }
                    return true
                }
                return false
            }
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val req = request ?: return null
                // Only intercept virtual origin requests when not in explicit remote host mode
                if (!remoteHostUrl.isNullOrBlank()) {
                    return super.shouldInterceptRequest(view, request)
                }
                val intercepted = requestInterceptor.intercept(
                    url = req.url.toString(),
                    method = req.method ?: "GET",
                    headers = req.requestHeaders ?: emptyMap(),
                    rawBody = null
                ) ?: return super.shouldInterceptRequest(view, request)

                return WebResourceResponse(
                    intercepted.mimeType,
                    intercepted.encoding,
                    intercepted.statusCode,
                    intercepted.reasonPhrase,
                    intercepted.headers,
                    intercepted.openStream()
                )
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                isPageLoading = true
                if (!url.isNullOrBlank() && !url.startsWith("about:")) {
                    contentMounted = false
                }
                loadErrorDescription = null
                canNavigateBack = view?.canGoBack() == true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isPageLoading = false
                canNavigateBack = view?.canGoBack() == true
                if (url.isNullOrBlank() || url.startsWith("about:") || url.startsWith("data:")) {
                    return
                }
                view?.evaluateJavascript(
                    "(function(){ return [Boolean(window.__JETSKI_DECORATOR_ACTIVE__), (document.getElementById('root')?.childElementCount || 0) > 0]; })();"
                ) { result ->
                    decoratorActive = result?.contains("true") == true
                    if (result?.contains("true") == true) {
                        contentMounted = true
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    isPageLoading = false
                    loadErrorDescription = error?.description?.toString()
                        ?: "Failed to load ${request.url}"
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                isPageLoading = false
                loadErrorDescription = "WebView renderer process terminated unexpectedly. Tap Reload to recover."
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.w("JetskiJS", "${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})")
                }
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) return false
                pendingFilePathCallback?.onReceiveValue(null)
                pendingFilePathCallback = filePathCallback
                return try {
                    val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    val acceptTypes = fileChooserParams?.acceptTypes
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        .orEmpty()
                    val baseIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (acceptTypes.size == 1 && acceptTypes[0].contains("/")) acceptTypes[0] else "*/*"
                        if (acceptTypes.size > 1) {
                            putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes.toTypedArray())
                        }
                        if (allowMultiple) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                    val chooser = fileChooserParams?.title?.let { title ->
                        Intent.createChooser(baseIntent, title)
                    } ?: Intent.createChooser(baseIntent, "Select File")
                    fileChooserLauncher.launch(chooser)
                    true
                } catch (_: Exception) {
                    pendingFilePathCallback = null
                    filePathCallback.onReceiveValue(null)
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (!wantsAudio) {
                    request.deny()
                    return
                }
                webView.post {
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (granted) {
                        runCatching {
                            speechRecognizer?.cancel()
                            speechRecognizer?.destroy()
                            speechRecognizer = null
                        }
                        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    } else {
                        pendingPermissionRequest?.deny()
                        pendingPermissionRequest = request
                        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            }
        }

        if (isHubReady) {
            isPageLoading = true
            webView.post { webView.loadUrl(targetUrl) }
        } else {
            webView.loadDataWithBaseURL(null, waitingHtml, "text/html", "utf-8", null)
        }

        onDispose {
            webView.stopLoading()
        }
    }

    DisposableEffect(lifecycleOwner, webView, targetUrl) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isAppInForeground = true
                    awaitingExternalOAuth = false
                    webView.onResume()
                    webView.resumeTimers()
                    // Re-query auth and state upon returning from external browser / auth flow
                    webView.evaluateJavascript(
                        "(function(){ if(window.dispatchEvent){ window.dispatchEvent(new Event('focus')); window.dispatchEvent(new CustomEvent('antigravity:auth-changed')); } })();",
                        null
                    )
                    if (remoteHostUrl != null || requestInterceptor.isHubConnected()) {
                        webView.postDelayed({
                            webView.evaluateJavascript(
                                "(function(){var r=document.getElementById('root'); return r ? r.childElementCount : -1;})()"
                            ) { count ->
                                val trimmed = count?.trim()
                                if (trimmed == "0" || trimmed == "-1") {
                                    webView.loadUrl(targetUrl)
                                }
                            }
                        }, 350L)
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isAppInForeground = false
                    if (!awaitingExternalOAuth && activeAgentCount == 0) webView.onPause()
                }
                Lifecycle.Event.ON_DESTROY -> {
                    webView.stopLoading()
                    webView.destroy()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            try {
                speechRecognizer?.destroy()
                speechRecognizer = null
            } catch (_: Exception) {}
        }
    }

    val activity = context as? android.app.Activity
    BackHandler(enabled = true) {
        if (showWebPreview) {
            onCloseWebPreview?.invoke()
            return@BackHandler
        }
        webView.evaluateJavascript("window.__agyHandleAndroidBack ? window.__agyHandleAndroidBack() : 'none'") { result ->
            val handled = result?.contains("handled") == true
            if (!handled) {
                activity?.moveTaskToBack(true)
            }
        }
    }

    // Automatically refresh/sync data once Hub becomes ready
    androidx.compose.runtime.LaunchedEffect(isHubReady) {
        if (isHubReady) {
            webViewRef?.evaluateJavascript(
                "(function(){ if(window.dispatchEvent){ window.dispatchEvent(new CustomEvent('antigravity:auth-changed')); } })();",
                null
            )
        }
    }

    androidx.compose.runtime.LaunchedEffect(codeSyntaxTheme, webView) {
        webView.evaluateJavascript(
            "window.__agyApplyCodeTheme?.(${JSONObject.quote(codeSyntaxTheme)});",
            null
        )
    }

    val currentOrientation = androidx.compose.ui.platform.LocalConfiguration.current.orientation
    androidx.compose.runtime.LaunchedEffect(layoutEmulation, currentOrientation, webView) {
        webView.evaluateJavascript(
            "window.__agyApplyLayoutEmulation?.(${JSONObject.quote(layoutEmulation)});",
            null
        )
    }

    // Forward incoming antigravity:// deep links (e.g. customization OAuth callbacks) to Jetski Web
    androidx.compose.runtime.LaunchedEffect(webView) {
        dev.agentic.workspace.MainActivity.deepLinkFlow.collect { url ->
            if (url.isNotBlank()) {
                if (!isPageLoading && decoratorActive) {
                    dev.agentic.workspace.MainActivity.pendingDeepLink = null
                }
                webView.evaluateJavascript(
                    "window.__dispatchDeepLink?.(${JSONObject.quote(url)});" +
                        "window.dispatchEvent?.(new CustomEvent('antigravity:auth-changed'));",
                    null
                )
            }
        }
    }

    // Forward incoming ACTION_SEND shared text to Jetski Web chat input
    androidx.compose.runtime.LaunchedEffect(webView) {
        dev.agentic.workspace.MainActivity.shareTextFlow.collect { sharedText ->
            if (sharedText.isNotBlank()) {
                if (!isPageLoading && decoratorActive) {
                    dev.agentic.workspace.MainActivity.pendingShareText = null
                }
                kotlinx.coroutines.delay(180)
                webView.evaluateJavascript(
                    "window.__agyReceiveShare?.(${JSONObject.quote(sharedText)});",
                    null
                )
            }
        }
    }

    var isFoldedPreview by remember(layoutEmulation) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(isFoldedPreview, layoutEmulation, webView) {
        webView.evaluateJavascript(
            "window.__agyApplyLayoutEmulation?.(${JSONObject.quote(layoutEmulation)}, $isFoldedPreview);",
            null
        )
    }

    val hostBackgroundColor = if (isDarkTheme) Color(0xFF000000) else Color(0xFFFFFFFF)
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val navInsets = WindowInsets.navigationBars
    val navBottomPx = navInsets.getBottom(density)
    val imeBottomPx = imeInsets.getBottom(density)
    val imeOnlyBottomDp = with(density) { (imeBottomPx - navBottomPx).coerceAtLeast(0).toDp() }
    val activeWebNavBottomDp = with(density) {
        navBottomPx / density.density
    }

    val activeStatusTopDp = with(density) {
        WindowInsets.statusBars.getTop(density) / density.density
    }

    androidx.compose.runtime.LaunchedEffect(activeWebNavBottomDp, activeStatusTopDp, isGitLinked, webView, isPageLoading) {
        webView.evaluateJavascript(
            "window.__agySetNavInsetDp?.($activeWebNavBottomDp); window.__agySetStatusInsetDp?.($activeStatusTopDp); window.__agyIsGitLinked = $isGitLinked;",
            null
        )
    }

    JetskiWebViewContent(
        modifier = modifier,
        webView = webView,
        webViewRef = webViewRef,
        hostBackgroundColor = hostBackgroundColor,
        imeOnlyBottomDp = imeOnlyBottomDp,
        currentOrientation = currentOrientation,
        layoutEmulation = layoutEmulation,
        isFoldedPreview = isFoldedPreview,
        onToggleFoldedPreview = { isFoldedPreview = !isFoldedPreview },
        showWebPreview = showWebPreview,
        webPreviewUrl = webPreviewUrl,
        forwardedPorts = forwardedPorts,
        onAddForwardedPort = onAddForwardedPort,
        onCloseWebPreview = onCloseWebPreview,
        isHubReady = isHubReady,
        isPageLoading = isPageLoading,
        contentMounted = contentMounted,
        onContentMounted = { contentMounted = true },
        targetUrl = targetUrl,
        diagnostics = diagnostics,
        loadErrorDescription = loadErrorDescription,
        onClearLoadError = { loadErrorDescription = null },
        remoteHostUrl = remoteHostUrl,
        requestInterceptor = requestInterceptor,
        hostScope = importRestartScope,
        isDesktopHubMode = remoteHostUrl == null && rpcHandler?.backendMode == BackendMode.ORIGINAL_DESKTOP_HUB,
        isDesktopReachable = isDesktopReachable,
        isSidebarDrawerOpen = isSidebarDrawerOpen,
        hasOfflineCache = hasOfflineCache,
        onEnterOfflineBrowse = { offlineBrowseUnlocked = true },
        hubConnectionState = hubConnectionState.value,
        onOpenHostControls = onOpenHostControls,
        onRetryDesktopHub = {
            if (isDesktopReachable) {
                onRetryDesktopHub?.invoke()
            } else {
                val mgr = hubProxy?.connectionManager
                if (mgr != null && mgr.getActiveConfig() != null) {
                    importRestartScope.launch {
                        val ok = mgr.probeBridgeReachable()
                        if (!ok) onRetryDesktopHub?.invoke()
                    }
                } else {
                    onRetryDesktopHub?.invoke()
                }
            }
        },
        onSwitchToFallbackMode = onSwitchToFallbackMode
    )
}

@Composable
private fun JetskiWebViewContent(
    modifier: Modifier,
    webView: WebView,
    webViewRef: WebView?,
    hostBackgroundColor: Color,
    imeOnlyBottomDp: androidx.compose.ui.unit.Dp,
    currentOrientation: Int,
    layoutEmulation: String,
    isFoldedPreview: Boolean,
    onToggleFoldedPreview: () -> Unit,
    showWebPreview: Boolean,
    webPreviewUrl: String,
    forwardedPorts: List<Int>,
    onAddForwardedPort: ((Int) -> Unit)?,
    onCloseWebPreview: (() -> Unit)?,
    isHubReady: Boolean,
    isPageLoading: Boolean,
    contentMounted: Boolean,
    onContentMounted: () -> Unit,
    targetUrl: String,
    diagnostics: JetskiWebViewRequestInterceptor.WebViewHostDiagnostics,
    loadErrorDescription: String?,
    onClearLoadError: () -> Unit,
    remoteHostUrl: String?,
    requestInterceptor: JetskiWebViewRequestInterceptor,
    hostScope: kotlinx.coroutines.CoroutineScope,
    isDesktopHubMode: Boolean,
    isDesktopReachable: Boolean,
    isSidebarDrawerOpen: Boolean,
    hasOfflineCache: Boolean,
    onEnterOfflineBrowse: () -> Unit,
    hubConnectionState: dev.agentic.core.network.hub.HubConnectionState?,
    onOpenHostControls: () -> Unit,
    onRetryDesktopHub: (() -> Unit)?,
    onSwitchToFallbackMode: () -> Unit
) {
    if (showWebPreview && currentOrientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .background(hostBackgroundColor)
                .padding(bottom = imeOnlyBottomDp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (layoutEmulation == "Foldable") Color(0xFF0A0A0A) else hostBackgroundColor),
                contentAlignment = Alignment.Center
            ) {
                AndroidView(
                    factory = {
                        webView.apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .fillMaxHeight()
                    .background(Color(0xFF2B2B33))
            )
            dev.agentic.feature.browser.WebPreviewPane(
                initialUrl = webPreviewUrl,
                forwardedPorts = forwardedPorts,
                onAddPort = onAddForwardedPort,
                onClose = onCloseWebPreview,
                showCaptureAction = false,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
        }
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(hostBackgroundColor)
            .padding(bottom = imeOnlyBottomDp)
    ) {
        // Main WebView + Loading / Error Overlay
        Box(
            modifier = Modifier
                .fillMaxSize()
                .weight(1f)
                .background(if (layoutEmulation == "Foldable") Color(0xFF0A0A0A) else hostBackgroundColor),
            contentAlignment = Alignment.Center
        ) {
            val webContainerModifier = if (layoutEmulation == "Foldable" && isFoldedPreview) {
                Modifier
                    .width(380.dp)
                    .fillMaxSize()
            } else {
                Modifier.fillMaxSize()
            }
            Box(modifier = webContainerModifier) {
                AndroidView(
                    factory = {
                        webView.apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        }
                    },
                    update = { view ->
                        if (view.layoutParams?.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                            view.layoutParams?.height != ViewGroup.LayoutParams.MATCH_PARENT
                        ) {
                            view.layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            view.requestLayout()
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                if (layoutEmulation == "Foldable" && !isFoldedPreview) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .width(2.dp)
                            .fillMaxSize()
                            .background(Color.White.copy(alpha = 0.08f))
                    )
                }
            }

            if (layoutEmulation == "Foldable") {
                Surface(
                    onClick = onToggleFoldedPreview,
                    shape = RoundedCornerShape(999.dp),
                    color = Color(0xFF1F1F1F).copy(alpha = 0.92f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF4285F4).copy(alpha = 0.5f)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(top = 6.dp)
                ) {
                    Text(
                        text = if (isFoldedPreview) "Unfold Screen" else "Fold Screen",
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }
            }

            androidx.compose.runtime.LaunchedEffect(isHubReady, contentMounted, targetUrl) {
                if (isHubReady && !contentMounted) {
                    for (step in 1..40) {
                        kotlinx.coroutines.delay(600)
                        if (contentMounted) break
                        webViewRef?.evaluateJavascript(
                            "(function(){ var r=document.getElementById('root'); return location.href + '|' + (r ? r.childElementCount : -1); })();"
                        ) { raw ->
                            val value = raw?.trim('"').orEmpty()
                            val href = value.substringBefore('|')
                            val count = value.substringAfter('|', "-1").toIntOrNull() ?: -1
                            if (count > 0) {
                                onContentMounted()
                            } else if ((href.isBlank() || href.startsWith("about:")) && step >= 2) {
                                webViewRef?.onResume()
                                webViewRef?.resumeTimers()
                                webViewRef?.loadUrl(targetUrl)
                            }
                        }
                    }
                    if (!contentMounted) {
                        onContentMounted()
                    }
                }
            }

            if (!isHubReady || isPageLoading || !contentMounted) {
                val googleSans = rememberGoogleSansFamilies()

                val (displayPercent, statusMessage, subMessage) = if (isHubReady) {
                    if (isPageLoading) {
                        Triple(97, "Loading Antigravity UI...", "Parsing workspace web bundle...")
                    } else {
                        Triple(99, "Preparing interface...", "Mounting Antigravity components...")
                    }
                } else if (isDesktopHubMode) {
                    when (val hs = hubConnectionState) {
                        is dev.agentic.core.network.hub.HubConnectionState.Connecting -> {
                            Triple(65, "Connecting to Laptop Companion...", "Reaching ${hs.config.host}:${hs.config.port}...")
                        }
                        is dev.agentic.core.network.hub.HubConnectionState.Error -> {
                            Triple(20, "Laptop Companion unreachable", hs.message.take(120))
                        }
                        else -> {
                            Triple(45, "Connecting to Laptop Companion...", "Waiting for saved laptop bridge response...")
                        }
                    }
                } else {
                    Triple(85, "Connecting workspace engine...", "Initializing services...")
                }

                // Smooth animated progress value
                val animatedProgress by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = displayPercent / 100f,
                    animationSpec = androidx.compose.animation.core.tween(durationMillis = 400),
                    label = "loadingProgress"
                )

                val estSec = when {
                    displayPercent < 40 -> 15
                    displayPercent < 75 -> 8
                    displayPercent < 90 -> 4
                    else -> 1
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF000000))
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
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
                            style = androidx.compose.material3.MaterialTheme.typography.headlineMedium.copy(
                                fontFamily = googleSans.bold,
                                letterSpacing = androidx.compose.ui.unit.TextUnit(4.5f, androidx.compose.ui.unit.TextUnitType.Sp)
                            ),
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.height(20.dp))
                        Text(
                            text = "Loading...",
                            style = androidx.compose.material3.MaterialTheme.typography.titleMedium.copy(
                                fontFamily = googleSans.medium
                            ),
                            color = Color(0xFFE2E8F0)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        androidx.compose.material3.LinearProgressIndicator(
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
                            text = "$displayPercent% • Estimated wait: ~$estSec sec",
                            style = androidx.compose.material3.MaterialTheme.typography.labelMedium.copy(
                                fontFamily = googleSans.medium
                            ),
                            color = Color(0xFF9AA0A6)
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = statusMessage,
                            style = androidx.compose.material3.MaterialTheme.typography.bodySmall.copy(
                                fontFamily = googleSans.regular
                            ),
                            color = Color(0xFFBDC1C6),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        if (subMessage.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = subMessage,
                                style = androidx.compose.material3.MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = googleSans.regular
                                ),
                                color = Color(0xFF70757A),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                        if (!isHubReady && isDesktopHubMode &&
                            (hasOfflineCache || hubConnectionState is dev.agentic.core.network.hub.HubConnectionState.Error)
                        ) {
                            Spacer(modifier = Modifier.height(16.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (hasOfflineCache) {
                                    Button(onClick = onEnterOfflineBrowse) {
                                        Text("Open Offline Cache")
                                    }
                                } else if (onRetryDesktopHub != null) {
                                    Button(onClick = onRetryDesktopHub) {
                                        Text("Retry Laptop")
                                    }
                                }
                                OutlinedButton(onClick = onOpenHostControls) {
                                    Text("Host Settings")
                                }
                            }
                        }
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

            val errorMsg = loadErrorDescription ?: diagnostics.lastError
            if (errorMsg != null) {
                Surface(
                    color = Color(0xFF181818),
                    contentColor = Color(0xFFCCCCCC),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "Host Error",
                            tint = Color(0xFFF14C4C)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Jetski Web Host Error",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(0xFFCCCCCC)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = errorMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF999999)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(
                                onClick = {
                                    onClearLoadError()
                                    webViewRef?.loadUrl(targetUrl)
                                }
                            ) {
                                Text("Retry")
                            }
                            OutlinedButton(onClick = onSwitchToFallbackMode) {
                                Text("Switch to Native Fallback")
                            }
                        }
                    }
                }
            }
        }
        if (showWebPreview) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Color(0xFF2B2B33))
            )
            dev.agentic.feature.browser.WebPreviewPane(
                initialUrl = webPreviewUrl,
                forwardedPorts = forwardedPorts,
                onAddPort = onAddForwardedPort,
                onClose = onCloseWebPreview,
                showCaptureAction = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.9f)
            )
        }
    }
}

private fun resolveUniqueDownloadName(
    context: android.content.Context,
    baseName: String,
    mimeType: String = "application/octet-stream"
): String {
    val dotIdx = baseName.lastIndexOf('.')
    val (stem, ext) = if (dotIdx > 0) {
        baseName.substring(0, dotIdx) to baseName.substring(dotIdx)
    } else {
        baseName to ""
    }

    fun existsInDownloads(name: String): Boolean {
        @Suppress("DEPRECATION")
        val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOWNLOADS
        )
        if (File(downloadsDir, name).exists()) return true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val queried = runCatching {
                resolver.query(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(android.provider.MediaStore.Downloads._ID),
                    "${android.provider.MediaStore.Downloads.DISPLAY_NAME} = ?",
                    arrayOf(name),
                    null
                )?.use { it.moveToFirst() } ?: false
            }.getOrDefault(false)
            if (queried) return true

            // Scoped storage hides Downloads owned by other apps from query().
            // Probe MediaStore.insert() with IS_PENDING=1: if MediaStore renames DISPLAY_NAME, it collided.
            val collided = runCatching {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val probeUri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (probeUri != null) {
                    val actualName = resolver.query(
                        probeUri,
                        arrayOf(android.provider.MediaStore.Downloads.DISPLAY_NAME),
                        null,
                        null,
                        null
                    )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                    resolver.delete(probeUri, null, null)
                    actualName != null && actualName != name
                } else {
                    false
                }
            }.getOrDefault(false)
            if (collided) return true
        }
        return false
    }

    if (!existsInDownloads(baseName)) return baseName
    var counter = 1
    while (counter <= 999) {
        val candidate = "$stem ($counter)$ext"
        if (!existsInDownloads(candidate)) return candidate
        counter++
    }
    return "${stem}_${System.currentTimeMillis()}$ext"
}

private fun saveBase64DownloadToDevice(
    context: android.content.Context,
    mainHandler: android.os.Handler,
    base64OrDataUrl: String,
    rawFileName: String,
    rawMimeType: String
) {
    try {
        var resolvedMime = rawMimeType.trim()
        val pureBase64 = if (base64OrDataUrl.startsWith("data:")) {
            val header = base64OrDataUrl.substringBefore(",")
            if (resolvedMime.isBlank() && header.contains(":") && header.contains(";")) {
                resolvedMime = header.substringAfter(":").substringBefore(";").trim()
            }
            base64OrDataUrl.substringAfter(",")
        } else {
            base64OrDataUrl
        }
        val bytes = android.util.Base64.decode(pureBase64, android.util.Base64.DEFAULT)
        val rawSafeName = rawFileName.trim()
            .replace(Regex("[/\\\\:*?\"<>|]+"), "_")
            .ifEmpty { "antigravity_download_${System.currentTimeMillis()}" }
        val inferredExt = rawSafeName.substringAfterLast('.', "").lowercase()
        val effectiveMime = resolvedMime.ifBlank {
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(inferredExt)
                ?: "application/octet-stream"
        }
        val safeName = resolveUniqueDownloadName(context, rawSafeName, effectiveMime)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, effectiveMime)
                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore Downloads insert returned null")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
            }
            values.clear()
            values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            )
            downloadsDir.mkdirs()
            val outFile = File(downloadsDir, safeName)
            outFile.writeBytes(bytes)
        }

        mainHandler.post {
            android.widget.Toast.makeText(
                context,
                "Saved to Downloads: $safeName",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    } catch (e: Exception) {
        Log.e("JetskiWebViewHost", "Failed to save downloaded file $rawFileName: ${e.message}", e)
        mainHandler.post {
            android.widget.Toast.makeText(
                context,
                "Download failed: ${e.message}",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }
}

private fun enqueueHttpDownloadToDevice(
    context: android.content.Context,
    mainHandler: android.os.Handler,
    url: String,
    userAgent: String?,
    contentDisposition: String?,
    mimeType: String?,
    filenameHint: String,
    onFallbackExternal: (String) -> Unit
) {
    try {
        val guessed = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType)
        val rawFinalName = (if (filenameHint.isNotBlank() && !filenameHint.equals("download", ignoreCase = true)) {
            filenameHint
        } else {
            guessed
        }).replace(Regex("[/\\\\:*?\"<>|]+"), "_").ifEmpty { "download_${System.currentTimeMillis()}" }
        val inferredExt = rawFinalName.substringAfterLast('.', "").lowercase()
        val effectiveMime = mimeType?.takeIf { it.isNotBlank() }
            ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(inferredExt)
            ?: "application/octet-stream"
        val finalName = resolveUniqueDownloadName(context, rawFinalName, effectiveMime)

        val dm = context.getSystemService(android.content.Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
        val request = android.app.DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(finalName)
            setDescription("Downloading file via Antigravity")
            if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
            val cookies = runCatching { android.webkit.CookieManager.getInstance().getCookie(url) }.getOrNull()
            if (!cookies.isNullOrBlank()) addRequestHeader("Cookie", cookies)
            if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
            setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, finalName)
        }
        dm.enqueue(request)
        mainHandler.post {
            android.widget.Toast.makeText(
                context,
                "Downloading $finalName...",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    } catch (e: Exception) {
        Log.w("JetskiWebViewHost", "DownloadManager failed for $url (${e.message}); falling back to external opener")
        mainHandler.post {
            onFallbackExternal(url)
        }
    }
}
