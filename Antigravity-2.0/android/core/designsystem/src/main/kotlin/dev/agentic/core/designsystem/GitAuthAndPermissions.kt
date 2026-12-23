package dev.agentic.core.designsystem

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.filled.OpenInBrowser
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class AppPermissionsStatus(
    val hasAllFilesAccess: Boolean,
    val hasNotifications: Boolean,
    val hasMicrophone: Boolean
) {
    val allGranted: Boolean get() = hasAllFilesAccess && hasNotifications && hasMicrophone
}

object AppPermissionsHelper {
    fun getStatus(context: Context): AppPermissionsStatus {
        val allFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return AppPermissionsStatus(
            hasAllFilesAccess = allFiles,
            hasNotifications = notif,
            hasMicrophone = mic
        )
    }

    fun hasAllNeededPermissions(context: Context): Boolean = getStatus(context).allGranted

    fun missingRuntimePermissions(context: Context): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }.toTypedArray()

    fun launchAllFilesAccessSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val pkgIntent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            val launched = runCatching { context.startActivity(pkgIntent); true }.getOrDefault(false)
            if (!launched) {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            }
        }
    }
}

data class GitSignedInAccount(
    val pat: String,
    val userName: String,
    val userEmail: String,
    val provider: String
)

enum class GitAuthProvider(val label: String, val authUrl: String) {
    GITHUB(
        label = "GitHub",
        authUrl = "https://github.com/settings/tokens/new?description=Antigravity%20on%20Mobile&scopes=repo,read:user,user:email,workflow"
    ),
    GITLAB(
        label = "GitLab",
        authUrl = "https://gitlab.com/-/user_settings/personal_access_tokens?name=Antigravity%20on%20Mobile&scopes=api,read_repository,write_repository"
    )
}

fun clearGitProviderSessionCookies() {
    runCatching {
        val cm = CookieManager.getInstance()
        listOf("https://github.com", "https://gitlab.com").forEach { domain ->
            val existing = cm.getCookie(domain).orEmpty()
            existing.split(";").forEach { pair ->
                val cookieName = pair.substringBefore("=").trim()
                if (cookieName.isNotEmpty()) {
                    cm.setCookie(domain, "$cookieName=; Max-Age=0; Path=/")
                }
            }
        }
        cm.flush()
    }
}

private suspend fun fetchGitAccountProfile(token: String, provider: GitAuthProvider): GitSignedInAccount =
    withContext(Dispatchers.IO) {
        try {
            if (provider == GitAuthProvider.GITLAB || token.startsWith("glpat-")) {
                val conn = (URL("https://gitlab.com/api/v4/user").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("PRIVATE-TOKEN", token)
                    setRequestProperty("User-Agent", "Antigravity-Android/1.3.0")
                }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().readText()
                    val json = JSONObject(body)
                    val name = json.optString("name").ifBlank { json.optString("username", "GitLab User") }
                    val email = json.optString("email").ifBlank { "${json.optString("username", "user")}@users.noreply.gitlab.com" }
                    return@withContext GitSignedInAccount(token, name, email, "GitLab")
                }
                conn.disconnect()
            } else {
                val conn = (URL("https://api.github.com/user").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "Antigravity-Android/1.3.0")
                }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().readText()
                    val json = JSONObject(body)
                    val login = json.optString("login", "").trim()
                    val name = json.optString("name", "").trim().ifBlank { login.ifBlank { "GitHub User" } }
                    var email = json.optString("email", "").takeUnless { it == "null" }.orEmpty().trim()
                    conn.disconnect()

                    if (email.isBlank()) {
                        runCatching {
                            val emailConn = (URL("https://api.github.com/user/emails").openConnection() as HttpURLConnection).apply {
                                connectTimeout = 8000
                                readTimeout = 8000
                                setRequestProperty("Authorization", "Bearer $token")
                                setRequestProperty("Accept", "application/vnd.github+json")
                                setRequestProperty("User-Agent", "Antigravity-Android/1.3.0")
                            }
                            if (emailConn.responseCode in 200..299) {
                                val arr = JSONArray(emailConn.inputStream.bufferedReader().readText())
                                for (i in 0 until arr.length()) {
                                    val obj = arr.optJSONObject(i) ?: continue
                                    if (obj.optBoolean("primary", false) && obj.optBoolean("verified", false)) {
                                        email = obj.optString("email", "").trim()
                                        break
                                    }
                                }
                                if (email.isBlank() && arr.length() > 0) {
                                    email = arr.optJSONObject(0)?.optString("email", "").orEmpty().trim()
                                }
                            }
                            emailConn.disconnect()
                        }
                    }
                    if (email.isBlank() && login.isNotBlank()) {
                        email = "$login@users.noreply.github.com"
                    }
                    return@withContext GitSignedInAccount(token, name, email, "GitHub")
                }
                conn.disconnect()
            }
        } catch (_: Exception) {
        }
        GitSignedInAccount(token, provider.label + " Account", "", provider.label)
    }

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun GitAccountSignInDialog(
    onDismiss: () -> Unit,
    onSignedIn: (GitSignedInAccount) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf(GitAuthProvider.GITHUB) }
    var isLoadingPage by remember { mutableStateOf(true) }
    var isLinkingToken by remember { mutableStateOf(false) }
    var currentPageUrl by remember { mutableStateOf(provider.authUrl) }
    var capturedOnce by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val tokenWatcherJs = """
        (function(){
          if (window.__agyGitTokenWatcher) return;
          function scanToken(){
            try {
              var selectors = [
                '#new-oauth-token',
                'code#new-oauth-token',
                '[data-clipboard-text^="ghp_"]',
                '[data-clipboard-text^="github_pat_"]',
                'input[value^="ghp_"]',
                'input[value^="github_pat_"]',
                '#created-personal-access-token',
                'input[value^="glpat-"]'
              ];
              for (var i = 0; i < selectors.length; i++) {
                var el = document.querySelector(selectors[i]);
                if (!el) continue;
                var raw = el.getAttribute('data-clipboard-text') || el.value || el.textContent || '';
                raw = (raw || '').trim();
                if (/^(ghp_|github_pat_|gho_|glpat-)[A-Za-z0-9_=-]{16,}$/.test(raw)) {
                  window.__AGY_GIT_AUTH__?.onTokenCaptured?.(raw);
                  return true;
                }
              }
            } catch (e) {}
            return false;
          }
          window.__agyGitTokenWatcher = setInterval(scanToken, 650);
          scanToken();
        })();
    """.trimIndent()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 22.dp),
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF101010),
            border = BorderStroke(1.dp, Color(0xFF282828))
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF161616))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = Color(0xFF4EC9B0),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Sign in to Git",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White
                            )
                            Text(
                                text = "Sign in and tap Generate token to link automatically",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF9AA0A6),
                                maxLines = 1
                            )
                        }
                    }
                    IconButton(onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(currentPageUrl)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            )
                        }
                    }) {
                        Icon(Icons.Default.OpenInBrowser, contentDescription = "Open in Browser", tint = Color(0xFFCCCCCC))
                    }
                    IconButton(onClick = { webViewRef?.reload() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Reload", tint = Color(0xFFCCCCCC))
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = Color(0xFFCCCCCC))
                    }
                }

                // Provider switcher
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF141414))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GitAuthProvider.entries.forEach { item ->
                        val selected = provider == item
                        FilterChip(
                            selected = selected,
                            onClick = {
                                if (provider != item) {
                                    provider = item
                                    capturedOnce = false
                                    isLinkingToken = false
                                    currentPageUrl = item.authUrl
                                    webViewRef?.loadUrl(item.authUrl)
                                }
                            },
                            label = { Text(item.label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Color(0xFF4285F4).copy(alpha = 0.2f),
                                selectedLabelColor = Color.White,
                                labelColor = Color(0xFF9AA0A6)
                            )
                        )
                    }
                }

                if (isLoadingPage || isLinkingToken) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(2.dp),
                        color = Color(0xFF4285F4),
                        trackColor = Color(0xFF202124)
                    )
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    databaseEnabled = true
                                    useWideViewPort = true
                                    loadWithOverviewMode = true
                                    setSupportZoom(true)
                                    builtInZoomControls = true
                                    displayZoomControls = false
                                    // Strip WebView "; wv" token so Google Sign-In on GitHub is not hidden/blocked
                                    userAgentString = userAgentString.replace("; wv", "")
                                }
                                runCatching {
                                    CookieManager.getInstance().setAcceptCookie(true)
                                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                }
                                addJavascriptInterface(
                                    object {
                                        @JavascriptInterface
                                        fun onTokenCaptured(rawToken: String) {
                                            val clean = rawToken.trim()
                                            if (clean.isBlank() || capturedOnce) return
                                            capturedOnce = true
                                            post {
                                                isLinkingToken = true
                                                scope.launch {
                                                    val acct = fetchGitAccountProfile(clean, provider)
                                                    isLinkingToken = false
                                                    onSignedIn(acct)
                                                }
                                            }
                                        }
                                    },
                                    "__AGY_GIT_AUTH__"
                                )
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                        isLoadingPage = true
                                        if (!url.isNullOrBlank()) currentPageUrl = url
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        isLoadingPage = false
                                        view?.evaluateJavascript(tokenWatcherJs, null)
                                    }

                                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                        return false
                                    }
                                }
                                webChromeClient = WebChromeClient()
                                loadUrl(provider.authUrl)
                                webViewRef = this
                            }
                        }
                    )

                    if (isLinkingToken) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.78f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(color = Color(0xFF4285F4))
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "Linking your ${provider.label} account...",
                                    color = Color.White,
                                    style = MaterialTheme.typography.titleSmall
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.destroy()
            }
            webViewRef = null
        }
    }
}
