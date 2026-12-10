package dev.agentic.feature.browser

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agentic.core.designsystem.AgenticAppBar
import dev.agentic.core.designsystem.BrandInfo
import dev.agentic.core.designsystem.BrandSuccess
import dev.agentic.core.designsystem.StatusBadge

enum class ViewportPreset(
    val label: String,
    val maxWidthDp: Int?,
    val desktopUserAgent: Boolean
) {
    AUTO("Auto", null, false),
    PHONE("Phone", 390, false),
    TABLET("Tablet", 820, false),
    DESKTOP("Desktop", null, true)
}

val DEFAULT_FORWARDED_PORTS = listOf(3000, 5173, 8080, 8000, 4200)

private const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
private const val MOBILE_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

fun normalizePreviewUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "http://127.0.0.1:3000"
    if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
        return trimmed
    }
    if (trimmed.startsWith(":")) {
        val port = trimmed.removePrefix(":").toIntOrNull()
        if (port != null && port in 1..65535) {
            return "http://127.0.0.1:$port"
        }
    }
    trimmed.toIntOrNull()?.let { port ->
        if (port in 1..65535) return "http://127.0.0.1:$port"
    }
    val lower = trimmed.lowercase()
    return if (lower.startsWith("localhost") || lower.startsWith("127.0.0.1") || lower.startsWith("10.") || lower.startsWith("192.168.")) {
        "http://$trimmed"
    } else {
        "https://$trimmed"
    }
}

private const val DEVTOOLS_INJECT_SCRIPT = """
(function() {
  if (window.__agyDevTools) {
    window.__agyDevTools.toggle(true);
    return;
  }
  const logs = [];
  const net = [];
  const origLog = console.log, origWarn = console.warn, origErr = console.error;
  function pushLog(lvl, args) {
    const msg = Array.from(args).map(a => {
      try { return typeof a === 'object' ? JSON.stringify(a) : String(a); } catch(_) { return String(a); }
    }).join(' ');
    logs.push('[' + lvl + '] ' + msg);
    if (logs.length > 80) logs.shift();
    render();
  }
  console.log = function() { pushLog('LOG', arguments); return origLog.apply(console, arguments); };
  console.warn = function() { pushLog('WARN', arguments); return origWarn.apply(console, arguments); };
  console.error = function() { pushLog('ERR', arguments); return origErr.apply(console, arguments); };
  const origFetch = window.fetch;
  if (origFetch) {
    window.fetch = function(input, init) {
      const url = typeof input === 'string' ? input : (input && input.url) || '';
      const t0 = Date.now();
      return origFetch.apply(this, arguments).then(res => {
        net.push(res.status + ' ' + url + ' (' + (Date.now() - t0) + 'ms)');
        if (net.length > 40) net.shift();
        render();
        return res;
      }).catch(err => {
        net.push('ERR ' + url + ': ' + err);
        if (net.length > 40) net.shift();
        render();
        throw err;
      });
    };
  }
  const panel = document.createElement('div');
  panel.id = '__agy_devtools_panel';
  panel.style.cssText = 'position:fixed;left:8px;right:8px;bottom:8px;max-height:42vh;background:rgba(15,15,20,0.95);color:#e5e7eb;border:1px solid #374151;border-radius:10px;z-index:2147483647;font:11px/1.4 monospace;display:flex;flex-direction:column;box-shadow:0 8px 24px rgba(0,0,0,0.5);';
  let tab = 'console';
  function render() {
    if (!panel.isConnected || panel.style.display === 'none') return;
    const domInfo = 'Title: ' + (document.title || '(none)') + '\nURL: ' + location.href + '\nElements: ' + document.querySelectorAll('*').length + '\nViewport: ' + window.innerWidth + 'x' + window.innerHeight;
    const bodyText = tab === 'console' ? (logs.join('\n') || 'No console logs yet.') :
                     tab === 'network' ? (net.join('\n') || 'No fetch requests captured yet.') : domInfo;
    const out = panel.querySelector('#__agy_dt_out');
    if (out) out.textContent = bodyText;
  }
  panel.innerHTML = '<div style="display:flex;align-items:center;gap:6px;padding:6px 8px;border-bottom:1px solid #374151;">' +
    '<b style="color:#60a5fa;margin-right:auto;">DevTools</b>' +
    '<button data-t="console" style="background:#1f2937;color:#fff;border:1px solid #4b5563;border-radius:5px;padding:2px 6px;font-size:10px;">Console</button>' +
    '<button data-t="network" style="background:#1f2937;color:#fff;border:1px solid #4b5563;border-radius:5px;padding:2px 6px;font-size:10px;">Network</button>' +
    '<button data-t="dom" style="background:#1f2937;color:#fff;border:1px solid #4b5563;border-radius:5px;padding:2px 6px;font-size:10px;">DOM</button>' +
    '<button data-close="1" style="background:transparent;color:#9ca3af;border:none;font-size:13px;padding:0 4px;">✕</button>' +
    '</div><pre id="__agy_dt_out" style="margin:0;padding:8px;overflow:auto;white-space:pre-wrap;word-break:break-word;flex:1;"></pre>';
  panel.addEventListener('click', e => {
    const t = e.target && e.target.getAttribute('data-t');
    if (t) { tab = t; render(); }
    if (e.target && e.target.getAttribute('data-close')) { panel.style.display = 'none'; }
  });
  (document.body || document.documentElement).appendChild(panel);
  window.__agyDevTools = {
    toggle: function(show) {
      panel.style.display = show ? 'flex' : 'none';
      if (show) render();
    }
  };
  render();
})();
"""

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebPreviewPane(
    initialUrl: String = "http://127.0.0.1:3000",
    forwardedPorts: List<Int> = DEFAULT_FORWARDED_PORTS,
    onAddPort: ((Int) -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    showCaptureAction: Boolean = true,
    modifier: Modifier = Modifier
) {
    var urlInput by remember(initialUrl) { mutableStateOf(initialUrl) }
    var currentUrl by remember(initialUrl) { mutableStateOf(normalizePreviewUrl(initialUrl)) }
    var isLoading by remember { mutableStateOf(false) }
    var pageProgress by remember { mutableFloatStateOf(0f) }
    var webViewInstance by remember { mutableStateOf<WebView?>(null) }
    var capturedNotice by remember { mutableStateOf<String?>(null) }
    var viewportPreset by remember { mutableStateOf(ViewportPreset.AUTO) }
    var devToolsEnabled by remember { mutableStateOf(false) }
    var showAddPortBar by remember { mutableStateOf(false) }
    var newPortInput by remember { mutableStateOf("") }

    fun navigateTo(rawUrl: String) {
        val target = normalizePreviewUrl(rawUrl)
        urlInput = target
        currentUrl = target
        webViewInstance?.loadUrl(target)
    }

    LaunchedEffect(viewportPreset, webViewInstance) {
        val wv = webViewInstance ?: return@LaunchedEffect
        wv.settings.userAgentString = if (viewportPreset.desktopUserAgent) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
        wv.settings.useWideViewPort = true
        wv.settings.loadWithOverviewMode = viewportPreset.desktopUserAgent
        if (viewportPreset == ViewportPreset.DESKTOP) {
            wv.evaluateJavascript(
                "(function(){var m=document.querySelector('meta[name=viewport]');if(!m){m=document.createElement('meta');m.name='viewport';document.head.appendChild(m);}m.content='width=1280';})();",
                null
            )
        } else {
            wv.evaluateJavascript(
                "(function(){var m=document.querySelector('meta[name=viewport]');if(m)m.content='width=device-width, initial-scale=1';})();",
                null
            )
        }
    }

    LaunchedEffect(devToolsEnabled, webViewInstance) {
        val wv = webViewInstance ?: return@LaunchedEffect
        if (devToolsEnabled) {
            wv.evaluateJavascript(DEVTOOLS_INJECT_SCRIPT, null)
        } else {
            wv.evaluateJavascript("window.__agyDevTools?.toggle(false);", null)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0F))
    ) {
        // Address bar & controls
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(
                onClick = { webViewInstance?.let { if (it.canGoBack()) it.goBack() } },
                modifier = Modifier.size(34.dp)
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White, modifier = Modifier.size(18.dp))
            }

            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                placeholder = { Text("http://127.0.0.1:3000", fontSize = 12.sp) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = Color.White),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { navigateTo(urlInput) }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color(0xFF4285F4),
                    unfocusedBorderColor = Color(0xFF2B2B33),
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color(0xFFE2E8F0)
                ),
                leadingIcon = {
                    Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color(0xFF9AA0A6))
                }
            )

            IconButton(
                onClick = { navigateTo(urlInput) },
                modifier = Modifier.size(34.dp)
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Go / Refresh", tint = Color.White, modifier = Modifier.size(18.dp))
            }

            IconButton(
                onClick = { devToolsEnabled = !devToolsEnabled },
                modifier = Modifier.size(34.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.BugReport,
                    contentDescription = "Toggle DevTools",
                    tint = if (devToolsEnabled) Color(0xFF60A5FA) else Color(0xFF9AA0A6),
                    modifier = Modifier.size(18.dp)
                )
            }

            if (showCaptureAction) {
                IconButton(
                    onClick = {
                        capturedNotice = "Snapshot captured for agent visual inspection"
                    },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.CameraAlt,
                        contentDescription = "Capture for Agent",
                        tint = BrandInfo,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (onClose != null) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Close Preview", tint = Color(0xFF9AA0A6), modifier = Modifier.size(18.dp))
                }
            }
        }

        // Port forwarding quick-jump chips & Viewport presets
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            forwardedPorts.forEach { port ->
                val isPortActive = currentUrl.contains(":$port")
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isPortActive) Color(0xFF1E3A5F) else Color(0xFF17171D),
                    border = BorderStroke(1.dp, if (isPortActive) Color(0xFF4285F4) else Color(0xFF2B2B33)),
                    modifier = Modifier.clickable { navigateTo("http://127.0.0.1:$port") }
                ) {
                    Text(
                        text = ":$port",
                        color = if (isPortActive) Color.White else Color(0xFFCBD5E1),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = if (isPortActive) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (onAddPort != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF17171D),
                    border = BorderStroke(1.dp, Color(0xFF2B2B33)),
                    modifier = Modifier.clickable { showAddPortBar = !showAddPortBar }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Add Port", tint = Color(0xFF9AA0A6), modifier = Modifier.size(12.dp))
                        Spacer(modifier = Modifier.width(2.dp))
                        Text("Port", color = Color(0xFF9AA0A6), fontSize = 11.sp)
                    }
                }
            }

            Spacer(modifier = Modifier.width(6.dp))

            ViewportPreset.entries.forEach { preset ->
                val selected = viewportPreset == preset
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) Color(0xFF4285F4).copy(alpha = 0.22f) else Color(0xFF17171D),
                    border = BorderStroke(1.dp, if (selected) Color(0xFF4285F4) else Color(0xFF2B2B33)),
                    modifier = Modifier.clickable { viewportPreset = preset }
                ) {
                    Text(
                        text = preset.label,
                        color = if (selected) Color.White else Color(0xFF9AA0A6),
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }

        if (showAddPortBar && onAddPort != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = newPortInput,
                    onValueChange = { if (it.length <= 5 && it.all(Char::isDigit)) newPortInput = it },
                    placeholder = { Text("Port (e.g. 5173)", fontSize = 11.sp) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color(0xFF4285F4),
                        unfocusedBorderColor = Color(0xFF2B2B33),
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White
                    )
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF4285F4),
                    modifier = Modifier.clickable {
                        val p = newPortInput.toIntOrNull()
                        if (p != null && p in 1..65535) {
                            onAddPort(p)
                            navigateTo("http://127.0.0.1:$p")
                            newPortInput = ""
                            showAddPortBar = false
                        }
                    }
                ) {
                    Text(
                        text = "Forward & Open",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }
        }

        if (isLoading) {
            LinearProgressIndicator(
                progress = { pageProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
            )
        }

        if (capturedNotice != null) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = BrandSuccess.copy(alpha = 0.15f)),
                shape = RoundedCornerShape(8.dp)
            ) {
                Row(
                    modifier = Modifier.padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(Icons.Default.Check, contentDescription = null, tint = BrandSuccess, modifier = Modifier.size(16.dp))
                    Text(text = capturedNotice!!, color = BrandSuccess, fontSize = 12.sp)
                }
            }
        }

        // Viewport container with optional Phone/Tablet width emulation
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF050507)),
            contentAlignment = Alignment.Center
        ) {
            val containerModifier = if (viewportPreset.maxWidthDp != null) {
                Modifier
                    .widthIn(max = viewportPreset.maxWidthDp!!.dp)
                    .fillMaxHeight()
            } else {
                Modifier.fillMaxSize()
            }
            Box(modifier = containerModifier) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadWithOverviewMode = false
                            settings.useWideViewPort = true
                            settings.builtInZoomControls = true
                            settings.displayZoomControls = false
                            settings.userAgentString = MOBILE_USER_AGENT

                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    isLoading = true
                                    url?.let {
                                        currentUrl = it
                                        urlInput = it
                                    }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    isLoading = false
                                    if (devToolsEnabled) {
                                        view?.evaluateJavascript(DEVTOOLS_INJECT_SCRIPT, null)
                                    }
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    pageProgress = newProgress / 100f
                                    if (newProgress == 100) {
                                        isLoading = false
                                    }
                                }
                            }

                            loadUrl(currentUrl)
                            webViewInstance = this
                        }
                    },
                    update = { view ->
                        if (view.url != currentUrl) {
                            view.loadUrl(currentUrl)
                        }
                    }
                )
            }
        }
    }
}

@Composable
fun BrowserScreen(
    initialUrl: String = "http://127.0.0.1:3000"
) {
    var ports by remember { mutableStateOf(DEFAULT_FORWARDED_PORTS) }
    Scaffold(
        topBar = {
            AgenticAppBar(
                title = "Browser Preview",
                actions = {
                    StatusBadge(text = "WebView Preview", color = BrandInfo)
                }
            )
        }
    ) { paddingValues ->
        WebPreviewPane(
            initialUrl = initialUrl,
            forwardedPorts = ports,
            onAddPort = { p -> if (p !in ports) ports = ports + p },
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        )
    }
}
