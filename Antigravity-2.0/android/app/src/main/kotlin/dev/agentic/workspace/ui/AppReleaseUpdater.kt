package dev.agentic.workspace.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class GitHubReleaseUpdate(
    val tagName: String,
    val title: String,
    val body: String,
    val apkUrl: String,
    val apkName: String,
    val sizeBytes: Long
)

object AppReleaseUpdater {
    // Auto-update is disabled: the old endpoint pointed at someone else's repository
    // (the cloned reference project), which could offer a foreign APK as an "update".
    // Set this to your OWN releases URL to turn the checker back on.
    private const val LATEST_RELEASE_API = ""

    suspend fun checkForLatestStableRelease(
        context: Context,
        overrideCurrentVersion: String? = null
    ): GitHubReleaseUpdate? = withContext(Dispatchers.IO) {
        if (LATEST_RELEASE_API.isBlank()) return@withContext null
        runCatching {
            val currentVersion = overrideCurrentVersion?.takeIf { it.isNotBlank() } ?: runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            }.getOrDefault("")
            if (currentVersion.isBlank()) return@runCatching null

            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Antigravity-Android/$currentVersion")
            }
            if (conn.responseCode !in 200..299) return@runCatching null
            val payload = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(payload)

            // Explicitly ignore drafts and pre-releases (nightly builds use pre-releases)
            if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
                return@runCatching null
            }

            val tag = json.optString("tag_name", "").trim()
            if (tag.isBlank() || compareSemver(tag, currentVersion) <= 0) {
                return@runCatching null
            }

            val assets = json.optJSONArray("assets") ?: return@runCatching null
            var apkUrl = ""
            var apkName = ""
            var sizeBytes = 0L
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val dl = asset.optString("browser_download_url", "")
                if (name.endsWith(".apk", ignoreCase = true) && dl.startsWith("https://")) {
                    apkName = name
                    apkUrl = dl
                    sizeBytes = asset.optLong("size", 0L)
                    break
                }
            }
            if (apkUrl.isBlank()) return@runCatching null

            GitHubReleaseUpdate(
                tagName = tag,
                title = json.optString("name", tag).ifBlank { tag },
                body = json.optString("body", "").trim(),
                apkUrl = apkUrl,
                apkName = apkName.ifBlank { "antigravity-$tag.apk" },
                sizeBytes = sizeBytes
            )
        }.getOrNull()
    }

    suspend fun downloadAndLaunchInstaller(
        context: Context,
        update: GitHubReleaseUpdate,
        onProgress: (Int) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply {
                if (!exists()) mkdirs()
                listFiles()?.forEach { old -> runCatching { old.delete() } }
            }
            val safeName = update.apkName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val destFile = File(updatesDir, safeName)

            val conn = (URL(update.apkUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15000
                readTimeout = 30000
                setRequestProperty("User-Agent", "Antigravity-Android")
            }
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("Download failed (HTTP ${conn.responseCode})")
            }

            val total = conn.contentLengthLong.takeIf { it > 0 } ?: update.sizeBytes
            var downloaded = 0L
            conn.inputStream.use { input ->
                destFile.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        downloaded += read
                        if (total > 0) {
                            onProgress(((downloaded * 100L) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            onProgress(100)

            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                destFile
            )
            withContext(Dispatchers.Main) {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(intent)
            }
        }
    }

    private fun compareSemver(a: String, b: String): Int {
        fun parse(v: String): List<Int> = v.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore("-")
            .split(".")
            .map { it.toIntOrNull() ?: 0 }

        val pa = parse(a)
        val pb = parse(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}

@Composable
fun AppUpdateAvailableDialog(
    update: GitHubReleaseUpdate,
    isDownloading: Boolean,
    downloadProgress: Int,
    errorMessage: String?,
    onUpdateLater: () -> Unit,
    onUpdateNow: () -> Unit
) {
    Dialog(onDismissRequest = { if (!isDownloading) onUpdateLater() }) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF191919),
            border = BorderStroke(1.dp, Color(0xFF4285F4).copy(alpha = 0.6f))
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Update Available",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFF4285F4).copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, Color(0xFF4285F4).copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = update.tagName,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = Color(0xFF8AB4F8),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                Text(
                    text = "A new Antigravity Mobile release (${update.title}) is ready on GitHub. Update directly without leaving the app.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFCCCCCC)
                )
                if (isDownloading) {
                    Spacer(modifier = Modifier.height(2.dp))
                    LinearProgressIndicator(
                        progress = { (downloadProgress.coerceIn(0, 100)) / 100f },
                        color = Color(0xFF4285F4),
                        trackColor = Color(0xFF2B2B2B),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "Downloading APK... $downloadProgress%",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF9AA0A6)
                    )
                }
                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFF28B82)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onUpdateLater,
                        enabled = !isDownloading,
                        border = BorderStroke(1.dp, Color(0xFF333333)),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Update Later", color = Color(0xFFCCCCCC))
                    }
                    Button(
                        onClick = onUpdateNow,
                        enabled = !isDownloading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF4285F4),
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (isDownloading) "Downloading..." else "Update")
                    }
                }
            }
        }
    }
}
