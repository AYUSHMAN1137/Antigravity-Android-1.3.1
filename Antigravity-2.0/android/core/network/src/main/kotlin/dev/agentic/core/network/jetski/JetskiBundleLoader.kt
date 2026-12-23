package dev.agentic.core.network.jetski

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

data class JetskiAppConfig(
    val productName: String = "antigravity",
    val csrfToken: String,
    val appVersion: String = "1.107.0",
    val devMode: Boolean = false,
    val enableClientDecoratorHook: Boolean = true
)

data class JetskiBundleMetadata(
    val sourceFilePath: String,
    val zipOffset: Long,
    val zipLength: Long,
    val entryCount: Int,
    val assetPaths: Set<String>
)

data class JetskiAssetResponse(
    val path: String,
    val mimeType: String,
    val bytes: ByteArray,
    val statusCode: Int = 200
)

sealed interface BundleValidationResult {
    data class Valid(val metadata: JetskiBundleMetadata) : BundleValidationResult
    data class InvalidFormat(val reason: String) : BundleValidationResult
    data class IncompleteBundle(
        val missingAssets: List<String>,
        val foundAssets: Set<String>
    ) : BundleValidationResult
    data class IncompatibleBundle(val reason: String) : BundleValidationResult
}

/**
 * Runtime loader and validator for user-supplied Jetski Web bundles (ADR-05 / Stage P0.5-B).
 *
 * Supports reading directly from either:
 * 1. A standalone Jetski Web `.zip` archive, or
 * 2. A desktop `language_server.exe` binary containing the embedded ZIP archive
 *    (fast-path offset 163294824 or dynamic Central Directory discovery),
 * without extracting loose files to disk.
 */
data class JetskiPatchReport(
    val splitMatched: Boolean,
    val cloudHierarchyMatched: Boolean,
    val browserAuxMatched: Boolean,
    val menuMobileMatched: Boolean,
    val modelFinalFocusMatched: Boolean,
    val chevronMatched: Boolean,
    val hideThinkingEffortFixed: Boolean,
    val avatarSpacerFixed: Boolean,
    val appVersionMatched: Boolean,
    val newestFirstFixed: Boolean,
    val orchestratorMergedMatched: Boolean
) {
    fun missingCorePatches(): List<String> = buildList {
        if (!cloudHierarchyMatched) add("cloudHierarchy")
        if (!browserAuxMatched) add("browserAux")
        if (!menuMobileMatched) add("menuMobile")
        if (!modelFinalFocusMatched) add("modelFinalFocus")
        if (!chevronMatched) add("chevron")
        if (!avatarSpacerFixed) add("avatarSpacer")
        if (!appVersionMatched) add("appVersion")
        if (!newestFirstFixed) add("newestFirst")
        if (!orchestratorMergedMatched) add("orchestrator")
    }
}

class JetskiBundleLoader {

    companion object {
        const val KNOWN_240_ARM64_ZIP_OFFSET = 195_643_728L
        const val KNOWN_240_ARM64_ZIP_LENGTH = 6_659_204L
        const val KNOWN_238_ARM64_ZIP_OFFSET = 187_918_349L
        const val KNOWN_238_ARM64_ZIP_LENGTH = 6_481_915L
        const val KNOWN_236_ARM64_ZIP_OFFSET = 182_982_794L
        const val KNOWN_236_ARM64_ZIP_LENGTH = 6_282_470L
        const val KNOWN_235_ARM64_ZIP_OFFSET = 177_192_349L
        const val KNOWN_235_ARM64_ZIP_LENGTH = 6_163_766L
        const val KNOWN_DESKTOP_ZIP_OFFSET = 176_652_793L
        const val KNOWN_DESKTOP_ZIP_LENGTH = 5_930_366L
        const val KNOWN_ARM64_ZIP_OFFSET = 171_652_889L
        const val KNOWN_ARM64_ZIP_LENGTH = 5_930_366L

        @Volatile
        var lastPatchReport: JetskiPatchReport? = null

        private const val LOCAL_FILE_HEADER_SIG = 0x04034B50
        private const val CENTRAL_DIR_HEADER_SIG = 0x02014B50
        private const val EOCD_SIG = 0x06054B50

        val REQUIRED_ASSETS = listOf(
            "index.html",
            "main.js",
            "jetbox.css",
            "compiled_tailwind.css",
            "diff_worker.js",
            "workers/shiki_worker.js"
        )

        private val MIME_TYPES = mapOf(
            "html" to "text/html; charset=utf-8",
            "js" to "application/javascript; charset=utf-8",
            "mjs" to "application/javascript; charset=utf-8",
            "css" to "text/css; charset=utf-8",
            "json" to "application/json; charset=utf-8",
            "svg" to "image/svg+xml",
            "mp3" to "audio/mpeg",
            "png" to "image/png",
            "woff2" to "font/woff2"
        )
    }

    internal data class ZipEntryIndex(
        val name: String,
        val compressionMethod: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderRelOffset: Long
    )

    inner class LoadedJetskiBundle internal constructor(
        val metadata: JetskiBundleMetadata,
        private val backingFile: File,
        private val entries: Map<String, ZipEntryIndex>
    ) {
        fun hasAsset(path: String): Boolean {
            val normalized = path.trimStart('/')
            return entries.containsKey(normalized)
        }

        fun readAssetBytes(path: String): ByteArray? {
            val normalized = path.trimStart('/')
            val entry = entries[normalized] ?: return null
            RandomAccessFile(backingFile, "r").use { raf ->
                val absLocalHeader = metadata.zipOffset + entry.localHeaderRelOffset
                if (absLocalHeader + 30 > raf.length()) return null
                raf.seek(absLocalHeader)
                val headerBuf = ByteArray(30)
                raf.readFully(headerBuf)
                val bb = ByteBuffer.wrap(headerBuf).order(ByteOrder.LITTLE_ENDIAN)
                val sig = bb.int
                if (sig != LOCAL_FILE_HEADER_SIG) return null
                val nameLen = bb.getShort(26).toInt() and 0xFFFF
                val extraLen = bb.getShort(28).toInt() and 0xFFFF
                val dataOffset = absLocalHeader + 30L + nameLen + extraLen
                if (entry.compressedSize < 0 || entry.compressedSize > 64 * 1024 * 1024) return null
                if (dataOffset + entry.compressedSize > raf.length()) return null

                raf.seek(dataOffset)
                val compBytes = ByteArray(entry.compressedSize.toInt())
                raf.readFully(compBytes)

                return when (entry.compressionMethod) {
                    0 -> compBytes
                    8 -> inflateRaw(compBytes, entry.uncompressedSize.toInt().coerceAtLeast(compBytes.size))
                    else -> null
                }
            }
        }

        @Volatile
        private var cachedPatchedMainJs: ByteArray? = null

        init {
            // Pre-warm patched main.js in background so the WebView's initial load doesn't block ~1.5s
            Thread({
                runCatching {
                    if (cachedPatchedMainJs == null && entries.containsKey("main.js")) {
                        getOrPatchMainJs()
                    }
                }
            }, "agy-bundle-prewarm").start()
        }

        private fun findJsObjectPropertySpan(text: String, propertyName: String, startFrom: Int = 0): IntRange? {
            val prefix = "$propertyName:{"
            var searchFrom = startFrom
            while (true) {
                val idx = text.indexOf(prefix, searchFrom)
                if (idx < 0) return null
                if (idx > 0) {
                    val prev = text[idx - 1]
                    if (prev.isLetterOrDigit() || prev == '_' || prev == '$') {
                        searchFrom = idx + prefix.length
                        continue
                    }
                }
                val braceStart = idx + propertyName.length + 1
                var depth = 0
                var inQuote: Char? = null
                var escaped = false
                for (i in braceStart until text.length) {
                    val ch = text[i]
                    if (escaped) {
                        escaped = false
                        continue
                    }
                    if (inQuote != null) {
                        if (ch == '\\') {
                            escaped = true
                        } else if (ch == inQuote) {
                            inQuote = null
                        }
                        continue
                    }
                    when (ch) {
                        '"', '\'' -> inQuote = ch
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                return idx..i
                            }
                        }
                    }
                }
                return null
            }
        }

        private fun diskPatchedMainJsFile(): File? {
            val dir = backingFile.parentFile ?: return null
            return File(dir, "${backingFile.name}.patched_v130_p2_${backingFile.length()}_${backingFile.lastModified()}.js")
        }

        @Synchronized
        private fun getOrPatchMainJs(): ByteArray? {
            cachedPatchedMainJs?.let { return it }
            val diskCache = diskPatchedMainJsFile()
            if (diskCache != null && diskCache.exists() && diskCache.length() > 1_000_000L) {
                val cached = runCatching { diskCache.readBytes() }.getOrNull()
                if (cached != null) {
                    cachedPatchedMainJs = cached
                    return cached
                }
            }
            val raw = readAssetBytes("main.js") ?: return null
            val patched = patchMainJsForMobile(raw)
            if (diskCache != null) {
                runCatching {
                    diskCache.parentFile?.listFiles()?.forEach { f ->
                        if (f.name.startsWith("${backingFile.name}.patched_") && f.name != diskCache.name) {
                            f.delete()
                        }
                    }
                    val tmp = File(diskCache.parentFile, "${diskCache.name}.tmp")
                    tmp.writeBytes(patched)
                    tmp.renameTo(diskCache)
                }
            }
            return patched
        }

        private fun patchMainJsForMobile(raw: ByteArray): ByteArray {
            cachedPatchedMainJs?.let { return it }
            var text = raw.toString(Charsets.UTF_8)
            // Preserve 2.35.2's default-enabled splitView (merged orchestrator),
            // only keeping legacy 2.32.1's off-by-default splitView disabled.
            val legacySplitTarget = """splitView:{feature:{enabled:!1},applyAll:[{runtimeGating:{customFlag:"enable-split-view"},feature:{enabled:!0}},{runtimeGating:{isDevMode:!0},feature:{enabled:!0}}"""
            val legacySplitReplacement = """splitView:{feature:{enabled:!1},applyAll:[{runtimeGating:{customFlag:"enable-split-view"},feature:{enabled:!1}},{runtimeGating:{isDevMode:!0},feature:{enabled:!1}}"""
            val splitMatched = text.contains(legacySplitTarget)
            if (splitMatched) {
                text = text.replace(legacySplitTarget, legacySplitReplacement)
            }
            // Keep cloud chats on the full expandable hierarchy view (matching local chats)
            // instead of collapsing tool calls into single-line ephemeralToolCalls.
            val cloudHierarchyTarget = """hideDiffViewsInConversation:!0,ephemeralToolCalls:!0,ephemeralProgressTextMode:"disclosure",hideSubagents:!0"""
            val cloudHierarchyReplacement = """hideDiffViewsInConversation:!1,ephemeralToolCalls:!1,ephemeralProgressTextMode:"none",hideSubagents:!1"""
            val cloudHierarchyMatched = text.contains(cloudHierarchyTarget)
            if (cloudHierarchyMatched) {
                text = text.replace(cloudHierarchyTarget, cloudHierarchyReplacement)
            }
            // Keep Antigravity's V4 Electron sidebar/UI on Android (no mobileLayout web shell)
            // while enabling iframe Web Preview/Browser directly inside Electron aux panes.
            var browserAuxMatched = false
            val browserAuxAnchor = "browserAuxPane:{feature:!1,applyAll:"
            val browserAuxSpan = if (text.contains(browserAuxAnchor)) {
                findJsObjectPropertySpan(text, browserAuxAnchor.removeSuffix(":{feature:!1,applyAll:"), startFrom = text.indexOf(browserAuxAnchor))
            } else {
                findJsObjectPropertySpan(text, "browserAuxPane")
            }
            browserAuxSpan?.let { span ->
                val slice = text.substring(span.first, span.last + 1)
                val hostVar = Regex("""host:\[([A-Za-z0-9_${'$'}]+)\.Web\.""").find(slice)?.groupValues?.getOrNull(1)
                val iframeFeature = Regex("""userCohort:\["google"\][^\}]*\},feature:([A-Za-z0-9_${'$'}]+)""")
                    .find(slice)?.groupValues?.getOrNull(1)
                if (!hostVar.isNullOrEmpty() && !iframeFeature.isNullOrEmpty()) {
                    val rep = "browserAuxPane:{feature:!1,applyFirst:[{runtimeGating:{host:[$hostVar.Web.Desktop,$hostVar.Web.Mobile]},feature:$iframeFeature}],applyAll:[{runtimeGating:{host:[$hostVar.Electron]},feature:$iframeFeature}]}"
                    text = text.substring(0, span.first) + rep + text.substring(span.last + 1)
                    browserAuxMatched = true
                }
            }
            // Use touch-friendly stacked mobile bottom sheets for submenus (Model -> View Usage,
            // 3-dot -> Plugins, Projects -> This Device) across Antigravity versions while
            // preserving the full desktop UI/layout. Use indexOf + bounded slices so we never
            // run a regex across the full multi-MB main.js bundle.
            var menuMobileMatched = false
            val menuSliceRegex = Regex("""(\)\{(?:var|let|const)\s+[A-Za-z0-9_${'$'}]+=)[A-Za-z0-9_${'$'}]+\(\),""")
            run {
                val anchor = "onHighlightExit:"
                var pos = text.indexOf(anchor)
                while (pos >= 0) {
                    val end = minOf(text.length, pos + 140)
                    val slice = text.substring(pos, end)
                    val m = menuSliceRegex.find(slice)
                    if (m != null) {
                        text = text.substring(0, pos + m.range.first) +
                            "${m.groupValues[1]}!0," +
                            text.substring(pos + m.range.last + 1)
                        menuMobileMatched = true
                        break
                    }
                    pos = text.indexOf(anchor, pos + anchor.length)
                }
            }
            // Preserve original Base UI touch behavior on submenu triggers (k.current = pointerType === "touch")
            // so tapping a model with thinking-effort levels opens the Low/Medium/High submenu instead of
            // immediately selecting the default effort and closing the menu.
            // Disable finalFocus on the model selector popover so closing it does not auto-focus the chat input
            // and pop up the soft keyboard.
            var modelFinalFocusMatched = false
            val modelFinalFocusRegex = Regex("""(isModelListLoading:[A-Za-z0-9_${'$'}]+,)finalFocus:[A-Za-z0-9_${'$'}]+\?[A-Za-z0-9_${'$'}]+:void 0,""")
            run {
                val anchor = "isModelListLoading:"
                var pos = text.indexOf(anchor)
                while (pos >= 0) {
                    val end = minOf(text.length, pos + 160)
                    val slice = text.substring(pos, end)
                    val m = modelFinalFocusRegex.find(slice)
                    if (m != null) {
                        text = text.substring(0, pos + m.range.first) +
                            "${m.groupValues[1]}finalFocus:!1," +
                            text.substring(pos + m.range.last + 1)
                        modelFinalFocusMatched = true
                        break
                    }
                    pos = text.indexOf(anchor, pos + anchor.length)
                }
            }
            var chevronMatched = false
            val chevronSliceRegex = Regex(
                """([A-Za-z0-9_${'$'}]+\.createElement\()"span",\{className:[^}]+\},(\1[^)]*name:"chevron_right"[^)]*\)\))"""
            )
            run {
                val anchor = """can-hover:hidden can-hover:group-hover:flex can-hover:group-data-[highlighted]:flex"""
                var pos = text.indexOf(anchor)
                while (pos >= 0) {
                    val start = maxOf(0, pos - 140)
                    val end = minOf(text.length, pos + 180)
                    val slice = text.substring(start, end)
                    val m = chevronSliceRegex.find(slice)
                    if (m != null) {
                        val rep = """${m.groupValues[1]}"span",{"data-agy-submenu-arrow":"1",className:"flex shrink-0 items-center justify-center pl-2 pr-1 py-0.5 -mr-1 rounded opacity-70 hover:opacity-100"},${m.groupValues[2]}"""
                        text = text.substring(0, start + m.range.first) + rep + text.substring(start + m.range.last + 1)
                        chevronMatched = true
                        break
                    }
                    pos = text.indexOf(anchor, pos + anchor.length)
                }
            }
            var hideThinkingEffortFixed = false
            run {
                val target = "models:{feature:{hideThinkingEffort:!0}}"
                if (text.contains(target)) {
                    text = text.replace(target, "models:{feature:{hideThinkingEffort:!1}}")
                    hideThinkingEffortFixed = true
                }
                val runtimeAnchor = """get("models")?.hideThinkingEffort===!0"""
                val rPos = text.indexOf(runtimeAnchor)
                if (rPos >= 0) {
                    val start = maxOf(0, rPos - 48)
                    val end = rPos + runtimeAnchor.length
                    val slice = text.substring(start, end)
                    val m = Regex("""[A-Za-z0-9_${'$'}]+\.get\("models"\)\?\.hideThinkingEffort===!0""").find(slice)
                    if (m != null) {
                        text = text.replaceRange(start + m.range.first, start + m.range.last + 1, "!1")
                        hideThinkingEffortFixed = true
                    }
                }
            }
            var avatarSpacerFixed = false
            run {
                val target = "avatarSpacer:{feature:!0}"
                if (text.contains(target)) {
                    text = text.replace(target, "avatarSpacer:{feature:!1}")
                    avatarSpacerFixed = true
                }
            }
            var appVersionMatched = false
            run {
                val anchor = "getZoomLevel:"
                val pos = text.indexOf(anchor)
                if (pos >= 0) {
                    val end = minOf(text.length, pos + 260)
                    val slice = text.substring(pos, end)
                    val m = Regex("""appVersion:[A-Za-z0-9_${'$'}]+\(\)""").find(slice)
                    if (m != null) {
                        text = text.substring(0, pos + m.range.first) +
                            """appVersion:"2.0.0"""" +
                            text.substring(pos + m.range.last + 1)
                        appVersionMatched = true
                    }
                }
            }
            var newestFirstFixed = false
            run {
                val initTarget = "{startIndex:-50}"
                val batchTarget = "minBatchSize:15,multiplier:.5,maxBatchSize:50"
                var changed = false
                if (text.contains(initTarget)) {
                    text = text.replace(initTarget, "{startIndex:-12}")
                    changed = true
                }
                if (text.contains(batchTarget)) {
                    text = text.replace(batchTarget, "minBatchSize:10,multiplier:.35,maxBatchSize:20")
                    changed = true
                }
                newestFirstFixed = changed
            }
            var orchestratorMergedMatched = false
            run {
                val anchor = """customFlag:"enable-orchestrator-model-selection""""
                val pos = text.indexOf(anchor)
                if (pos >= 0) {
                    val start = maxOf(0, pos - 60)
                    val slice = text.substring(start, pos)
                    val target = "feature:{visible:!1}"
                    val rel = slice.lastIndexOf(target)
                    if (rel >= 0) {
                        text = text.substring(0, start + rel) +
                            "feature:{visible:!0}" +
                            text.substring(start + rel + target.length)
                        orchestratorMergedMatched = true
                    }
                }
            }
            val report = JetskiPatchReport(
                splitMatched = splitMatched,
                cloudHierarchyMatched = cloudHierarchyMatched,
                browserAuxMatched = browserAuxMatched,
                menuMobileMatched = menuMobileMatched,
                modelFinalFocusMatched = modelFinalFocusMatched,
                chevronMatched = chevronMatched,
                hideThinkingEffortFixed = hideThinkingEffortFixed,
                avatarSpacerFixed = avatarSpacerFixed,
                appVersionMatched = appVersionMatched,
                newestFirstFixed = newestFirstFixed,
                orchestratorMergedMatched = orchestratorMergedMatched
            )
            lastPatchReport = report
            runCatching {
                android.util.Log.i(
                    "JetskiBundleLoader",
                    "patchMainJsForMobile: split=$splitMatched cloud=$cloudHierarchyMatched browserAux=$browserAuxMatched menuMobile=$menuMobileMatched finalFocus=$modelFinalFocusMatched hideEffortFixed=$hideThinkingEffortFixed avatarSpacerFixed=$avatarSpacerFixed appVersion=$appVersionMatched newestFirstFixed=$newestFirstFixed chevron=$chevronMatched orchestrator=$orchestratorMergedMatched"
                )
                val missing = report.missingCorePatches()
                if (missing.isNotEmpty()) {
                    android.util.Log.w(
                        "JetskiBundleLoader",
                        "Upstream bundle patch resilience warning — missed core anchors: ${missing.joinToString(", ")}"
                    )
                }
            }
            // 2.29.1 fallback targets
            val submenuTriggerTarget = """A.createElement(DRa,{disabled:d,onClick:p=>{p.stopPropagation();c?.(p)},"""
            val submenuTriggerReplacement = """A.createElement(DRa,{disabled:d,onClick:p=>{p.stopPropagation();if(p.target?.closest?.("[data-agy-submenu-arrow]")){p.preventDefault();return}c?.(p)},"""
            if (text.contains(submenuTriggerTarget)) {
                text = text.replace(submenuTriggerTarget, submenuTriggerReplacement)
            }
            val chevronTarget = """A.createElement("span",{className:dj("flex shrink-0 pl-1 opacity-50",f&&dj("hidden group-hover:flex group-data-[highlighted]:flex",!l&&"group-focus:flex"))},A.createElement(lt,{name:"chevron_right",size:14}))"""
            val chevronReplacement = """A.createElement("span",{"data-agy-submenu-arrow":"1",className:"flex shrink-0 items-center justify-center pl-2 pr-1 py-0.5 -mr-1 rounded opacity-70 hover:opacity-100"},A.createElement(lt,{name:"chevron_right",size:14}))"""
            if (text.contains(chevronTarget)) {
                text = text.replace(chevronTarget, chevronReplacement)
            }
            text = text
                .replace("This Computer", "This Device")
                .replace("this computer", "this device")
            val patchedBytes = text.toByteArray(Charsets.UTF_8)
            cachedPatchedMainJs = patchedBytes
            return patchedBytes
        }

        fun prewarmMainJs() {
            getOrPatchMainJs()
        }

        fun serveAsset(
            requestPath: String,
            appConfig: JetskiAppConfig
        ): JetskiAssetResponse? {
            val cleanPath = requestPath.substringBefore('?').substringBefore('#').ifBlank { "/" }
            val normalized = cleanPath.trimStart('/')

            // Direct static asset hit
            if (normalized.isNotEmpty() && normalized != "index.html" && entries.containsKey(normalized)) {
                val bytes = if (normalized == "main.js") {
                    getOrPatchMainJs() ?: return null
                } else {
                    readAssetBytes(normalized) ?: return null
                }
                val ext = normalized.substringAfterLast('.', "").lowercase()
                val mime = MIME_TYPES[ext] ?: "application/octet-stream"
                return JetskiAssetResponse(
                    path = "/$normalized",
                    mimeType = mime,
                    bytes = bytes
                )
            }

            // Missing static file with an extension (e.g. /missing.js) should 404, not SPA-fallback
            val lastSegment = normalized.substringAfterLast('/')
            if (normalized != "index.html" && lastSegment.contains('.')) {
                return null
            }

            // SPA route (/, /c/<id>, /history, /customizations, /onboarding, or /index.html)
            val indexBytes = readAssetBytes("index.html") ?: return null
            val indexHtml = indexBytes.toString(Charsets.UTF_8)
            val injectedHtml = injectBootConfig(indexHtml, appConfig)
            return JetskiAssetResponse(
                path = "/index.html",
                mimeType = "text/html; charset=utf-8",
                bytes = injectedHtml.toByteArray(Charsets.UTF_8)
            )
        }
    }

    /**
     * Validates a candidate bundle file (either `.zip` or `language_server.exe`) and returns
     * both the validation result and an on-demand [LoadedJetskiBundle] handle if valid.
     */
    fun validateAndOpen(file: File, verifyMainJsContent: Boolean = true): Pair<BundleValidationResult, LoadedJetskiBundle?> {
        if (!file.exists() || !file.isFile) {
            return BundleValidationResult.InvalidFormat("File does not exist: ${file.path}") to null
        }
        val length = file.length()
        if (length < 22) {
            return BundleValidationResult.InvalidFormat("File is too small to contain a valid ZIP archive ($length bytes)") to null
        }

        return try {
            RandomAccessFile(file, "r").use { raf ->
                val slice = locateEmbeddedZipSlice(raf)
                    ?: return BundleValidationResult.InvalidFormat(
                        "No valid ZIP central directory or embedded Jetski Web archive found in ${file.name}"
                    ) to null

                val entries = parseCentralDirectory(raf, slice.first, slice.second)
                    ?: return BundleValidationResult.InvalidFormat(
                        "Corrupt or unreadable ZIP central directory in ${file.name}"
                    ) to null

                // Check for path traversal entries
                for (name in entries.keys) {
                    if (name.contains("..") || name.startsWith("/") || name.contains("\\")) {
                        return BundleValidationResult.InvalidFormat(
                            "Unsafe ZIP entry path rejected: $name"
                        ) to null
                    }
                }

                val missing = REQUIRED_ASSETS.filter { req ->
                    val entry = entries[req]
                    entry == null || entry.uncompressedSize <= 0L
                }
                if (missing.isNotEmpty()) {
                    return BundleValidationResult.IncompleteBundle(
                        missingAssets = missing,
                        foundAssets = entries.keys
                    ) to null
                }

                val metadata = JetskiBundleMetadata(
                    sourceFilePath = file.absolutePath,
                    zipOffset = slice.first,
                    zipLength = slice.second,
                    entryCount = entries.size,
                    assetPaths = entries.keys
                )
                val bundle = LoadedJetskiBundle(metadata, file, entries)

                // Verify semantic compatibility of index.html and main.js
                val indexHtml = bundle.readAssetBytes("index.html")?.toString(Charsets.UTF_8) ?: ""
                if (!indexHtml.contains("id=\"root\"") || !indexHtml.contains("main.js")) {
                    return BundleValidationResult.IncompatibleBundle(
                        "index.html does not contain expected Jetski Web root mount (#root) and main.js script tag"
                    ) to null
                }

                if (verifyMainJsContent) {
                    val mainJsBytes = bundle.readAssetBytes("main.js")
                        ?: return BundleValidationResult.IncompatibleBundle("Unable to inflate main.js") to null
                    val mainJsStr = mainJsBytes.toString(Charsets.UTF_8)
                    if (!mainJsStr.contains("__JETSKI_LS_CLIENT_DECORATOR__")) {
                        return BundleValidationResult.IncompatibleBundle(
                            "main.js does not contain expected __JETSKI_LS_CLIENT_DECORATOR__ hook"
                        ) to null
                    }
                }

                BundleValidationResult.Valid(metadata) to bundle
            }
        } catch (e: Exception) {
            BundleValidationResult.InvalidFormat("Failed to inspect bundle: ${e.message}") to null
        }
    }

    /**
     * Imports a user-supplied stream (e.g., from Android SAF ContentResolver) into a compact
     * validated ZIP slice file without extracting loose files or keeping non-ZIP executable bytes.
     */
    fun importBundleFromStream(
        inputStream: InputStream,
        destinationZipFile: File
    ): Pair<BundleValidationResult, LoadedJetskiBundle?> {
        val tempFile = File(destinationZipFile.parentFile, "${destinationZipFile.name}.tmp")
        try {
            destinationZipFile.parentFile?.mkdirs()
            tempFile.outputStream().use { out ->
                inputStream.copyTo(out, bufferSize = 64 * 1024)
            }
            RandomAccessFile(tempFile, "r").use { raf ->
                val slice = locateEmbeddedZipSlice(raf)
                if (slice == null) {
                    tempFile.delete()
                    return BundleValidationResult.InvalidFormat(
                        "No valid ZIP archive found in imported stream"
                    ) to null
                }
                val (offset, length) = slice
                if (offset == 0L && length == tempFile.length()) {
                    if (destinationZipFile.exists()) destinationZipFile.delete()
                } else {
                    // Copy only the embedded ZIP slice (~5.6 MB) and discard surrounding binary bytes
                    raf.seek(offset)
                    destinationZipFile.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var remaining = length
                        while (remaining > 0) {
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val read = raf.read(buf, 0, toRead)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            remaining -= read
                        }
                    }
                    tempFile.delete()
                }
            }
            if (tempFile.exists()) {
                tempFile.renameTo(destinationZipFile)
            }
            val result = validateAndOpen(destinationZipFile)
            if (result.first !is BundleValidationResult.Valid) {
                destinationZipFile.delete()
            }
            return result
        } catch (e: Exception) {
            tempFile.delete()
            destinationZipFile.delete()
            return BundleValidationResult.InvalidFormat("Import failed: ${e.message}") to null
        }
    }

    internal fun injectBootConfig(indexHtml: String, appConfig: JetskiAppConfig): String {
        val safeProduct = escapeJsString(appConfig.productName)
        val safeCsrf = escapeJsString(appConfig.csrfToken)
        val safeVersion = escapeJsString(appConfig.appVersion)
        val mobileCss = """
            <style id="ag-mobile-ux-styles">
              /* 1. Mobile Top Panel Removal: Remove unnecessary desktop title/menu bar */
              .agy-shell > .shrink-0:has([data-testid="title-menu-bar"]),
              [data-testid="title-menu-bar"],
              div[data-testid="title-menu-bar"] {
                display: none !important;
                height: 0 !important;
                min-height: 0 !important;
                padding: 0 !important;
                margin: 0 !important;
                overflow: hidden !important;
              }

              /* 2. Overlay Left Navigation Panel for Phones (body.agy-layout-phone) with 60px right reveal gap & dynamic backdrop blur */
              body.agy-layout-phone {
                --agy-sb-blur: 0;
              }
              body.agy-layout-phone.agy-sidebar-open {
                --agy-sb-blur: 1;
              }
              body.agy-layout-phone .agy-shell .flex-1 [data-testid="sidebar-split"] > .flex:first-child {
                position: absolute !important;
                top: 0 !important;
                bottom: 0 !important;
                left: 0 !important;
                right: auto !important;
                width: calc(100vw - 60px) !important;
                max-width: calc(100vw - 60px) !important;
                z-index: 50 !important;
                background: var(--sidebar, var(--background, #000000)) !important;
                box-shadow: 4px 0 24px rgba(0, 0, 0, 0.5) !important;
                will-change: transform !important;
                transform: translate3d(-100%, 0, 0) !important;
                pointer-events: none !important;
                visibility: hidden !important;
                transition: transform 240ms cubic-bezier(0.22, 1, 0.36, 1), visibility 0s linear 240ms !important;
              }
              body.agy-layout-phone .agy-shell .flex-1 [data-testid="sidebar-split"] > .flex:first-child:not([style*="width: 0px"]) {
                transform: translate3d(0, 0, 0) !important;
                pointer-events: auto !important;
                visibility: visible !important;
                transition: transform 240ms cubic-bezier(0.22, 1, 0.36, 1), visibility 0s linear 0s !important;
              }
              body.agy-layout-phone .agy-shell .flex-1 [data-testid="sidebar-split"] > .flex:first-child > div {
                width: calc(100vw - 60px) !important;
                max-width: calc(100vw - 60px) !important;
                right: 0 !important;
                left: auto !important;
              }
              body.agy-layout-phone [data-testid="sidebar-popover-backdrop"] + div {
                width: calc(100vw - 60px) !important;
                max-width: calc(100vw - 60px) !important;
              }
              body.agy-layout-phone.agy-sidebar-dragging #agy-sidebar-scrim {
                transition: none !important;
              }
              #agy-sidebar-scrim {
                position: absolute !important;
                inset: 0 !important;
                z-index: 48 !important;
                background: rgba(0, 0, 0, calc(var(--agy-sb-blur, 0) * 0.42)) !important;
                backdrop-filter: none !important;
                -webkit-backdrop-filter: none !important;
                will-change: opacity !important;
                pointer-events: none !important;
                transition: background-color 220ms cubic-bezier(0.22, 1, 0.36, 1) !important;
              }
              body.agy-layout-phone.agy-sidebar-open #agy-sidebar-scrim,
              body.agy-layout-phone.agy-sidebar-dragging #agy-sidebar-scrim {
                backdrop-filter: blur(calc(var(--agy-sb-blur, 0) * 6px)) !important;
                -webkit-backdrop-filter: blur(calc(var(--agy-sb-blur, 0) * 6px)) !important;
              }
              body.agy-layout-phone.agy-sidebar-open #agy-sidebar-scrim {
                pointer-events: auto !important;
              }
              /* Never hide conversation row icons (archive arrow, kebab 3 dots, pin) during swipe/hold; only suppress floating context menus when sidebar is closed/dragging */
              body.agy-layout-phone:not(.agy-sidebar-open) [role="menu"][data-agy-sidebar-menu="1"],
              body.agy-layout-phone.agy-sidebar-dragging [role="menu"][data-agy-sidebar-menu="1"] {
                opacity: 0 !important;
                transform: scale(0.96) translateY(-4px) !important;
                pointer-events: none !important;
                visibility: hidden !important;
              }
              /* Keep seasonal "Hide snow" pill hidden by default on touchscreens; reveal briefly on ridge tap */
              body.agy-layout-phone [data-testid="holiday-frost-dismiss-button"] {
                opacity: 0 !important;
                pointer-events: none !important;
                transition: opacity 220ms ease !important;
              }
              body.agy-layout-phone.agy-snow-dismiss-visible [data-testid="holiday-frost-dismiss-button"] {
                opacity: 1 !important;
                pointer-events: auto !important;
              }
              body.agy-layout-phone.agy-sidebar-open button[aria-label="Toggle Side Panel"] {
                opacity: 0 !important;
                pointer-events: none !important;
              }
              body.agy-layout-phone [data-testid="aux-pane-split"] {
                position: relative !important;
              }
              body.agy-layout-phone .agy-shell:not(:has([data-testid="mobile-layout"])) [data-testid="aux-pane-split"] > div:last-child {
                position: absolute !important;
                top: 0 !important;
                bottom: 0 !important;
                right: 0 !important;
                left: 0 !important;
                width: 100vw !important;
                max-width: 100vw !important;
                height: 100% !important;
                z-index: 40 !important;
                background-color: var(--background, #000000) !important;
                will-change: transform !important;
                transform: translate3d(100%, 0, 0) !important;
                pointer-events: none !important;
                visibility: hidden !important;
                transition: transform 240ms cubic-bezier(0.22, 1, 0.36, 1), visibility 0s linear 240ms !important;
              }
              body.agy-layout-phone [data-testid="aux-pane-split"] [data-testid="sidebar-split"] > .flex:first-child:not([style*="width: 0px"]),
              body.agy-layout-phone [data-testid="aux-pane-split"] [data-testid="sidebar-split"] > .flex:first-child:not([style*="width: 0px"]) > div {
                width: 100vw !important;
                max-width: 100vw !important;
              }
              body.agy-layout-phone [data-testid="aux-pane-split"] > div:last-child [data-split-root="true"] > div:last-child,
              body.agy-layout-phone [data-testid="aux-pane-split"] > div:last-child [data-testid="in-tab-sidebar-overlay"] {
                position: absolute !important;
                top: 0 !important;
                bottom: 0 !important;
                right: 0 !important;
                left: 0 !important;
                width: 100% !important;
                max-width: 100% !important;
                min-width: 100% !important;
                height: 100% !important;
                z-index: 25 !important;
                border-left: none !important;
                background-color: var(--background, #000000) !important;
                will-change: transform !important;
                transform: translate3d(100%, 0, 0) !important;
                pointer-events: none !important;
                visibility: hidden !important;
                transition: transform 240ms cubic-bezier(0.22, 1, 0.36, 1), visibility 0s linear 240ms !important;
              }
              body.agy-layout-phone [data-testid="aux-pane-split"] > div:last-child [data-split-root="true"] > div:last-child:not([style*="width: 0px"]),
              body.agy-layout-phone [data-testid="aux-pane-split"] > div:last-child [data-testid="in-tab-sidebar-overlay"]:not(.hidden) {
                transform: translate3d(0, 0, 0) !important;
                pointer-events: auto !important;
                visibility: visible !important;
                transition: transform 240ms cubic-bezier(0.22, 1, 0.36, 1), visibility 0s linear 0s !important;
              }
              body.agy-layout-phone [data-testid="aux-pane-split"] > div:last-child [data-split-root="true"] > div:last-child > div,
              body.agy-layout-phone [data-testid="aux-pane-split"] > div:last-child [data-testid="in-tab-sidebar-overlay"] > div {
                width: 100% !important;
                max-width: 100% !important;
              }
              body.agy-layout-phone .agy-shell:not(:has([data-testid="mobile-layout"])) [data-testid="aux-pane-split"]:has([data-aux-pane-open="true"]) > div:last-child,
              body.agy-layout-phone .agy-shell:not(:has([data-testid="mobile-layout"])) [data-testid="aux-pane-split"]:has([data-side-panel-open="true"]) > div:last-child {
                transform: translate3d(0, 0, 0) !important;
                pointer-events: auto !important;
                visibility: visible !important;
                transition: transform 240ms cubic-bezier(0.22, 1, 0.36, 1), visibility 0s linear 0s !important;
              }
              body.agy-layout-phone .agy-shell:not(:has([data-testid="mobile-layout"])) [data-testid="aux-pane-split"] > div:last-child > div {
                position: absolute !important;
                inset: 0 !important;
                width: 100% !important;
                max-width: 100% !important;
                height: 100% !important;
                padding-top: 48px !important;
                box-sizing: border-box !important;
                background-color: var(--background, #000000) !important;
              }
              body.agy-layout-foldable .agy-shell .flex-1 [data-testid="sidebar-split"] > .flex:first-child:not([style*="width: 0px"]) {
                position: relative !important;
                width: 220px !important;
                min-width: 220px !important;
                max-width: 220px !important;
                flex-shrink: 0 !important;
              }
              body.agy-layout-tablet:not(.agy-layout-foldable) .agy-shell .flex-1 [data-testid="sidebar-split"] > .flex:first-child:not([style*="width: 0px"]) {
                position: relative !important;
                width: 260px !important;
                min-width: 260px !important;
                max-width: 280px !important;
                flex-shrink: 0 !important;
              }
              * {
                -webkit-tap-highlight-color: transparent !important;
              }
              .agy-sheet {
                overflow-x: clip !important;
                touch-action: pan-y !important;
              }
              .agy-sheet .overflow-y-auto,
              [data-testid="conversation-view"] {
                touch-action: pan-y !important;
              }
              [data-testid="autoscroll-viewport"] [style*="cqh"] {
                min-height: 0 !important;
              }
              .agy-shell [role="navigation"] {
                user-select: none !important;
                -webkit-user-select: none !important;
              }
              .agy-shell [role="navigation"],
              .agy-shell [role="navigation"] .overflow-y-auto,
              .agy-shell [data-testid="conversation-list-sidebar"],
              .agy-shell [data-sidebar-scroll-container="true"],
              .agy-shell [data-testid="conversation-list-sidebar"] .overflow-y-auto {
                touch-action: pan-y !important;
                -webkit-overflow-scrolling: touch !important;
                overflow-y: auto !important;
                overscroll-behavior-y: contain !important;
                overscroll-behavior-x: none !important;
              }
              .agy-shell [role="navigation"] * {
                user-select: none !important;
                -webkit-user-select: none !important;
                -webkit-touch-callout: none !important;
                -webkit-user-drag: none !important;
              }
              .agy-shell [data-sidebar-row-id],
              .agy-shell [data-project-card="true"],
              .agy-shell .bg-sidebar.pt-1,
              .agy-shell [data-testid="conversation-list-sidebar"] * {
                touch-action: pan-y !important;
              }
              .agy-shell [role="navigation"] a:focus,
              .agy-shell [role="navigation"] a:focus-visible,
              .agy-shell [role="navigation"] button:focus,
              .agy-shell [role="navigation"] button:focus-visible,
              .agy-shell [data-sidebar-row-id]:focus,
              .agy-shell [data-sidebar-row-id]:focus-visible,
              .agy-shell [data-project-card="true"]:focus,
              .agy-shell [data-project-card="true"]:focus-visible {
                outline: none !important;
                box-shadow: none !important;
              }
              body.agy-sidebar-animating .agy-shell,
              body.agy-sidebar-animating .agy-shell * {
                pointer-events: none !important;
              }
              /* Hide Zoom submenu from Antigravity logo menu on mobile */
              [data-testid="app-logo-menu-zoom-trigger"] {
                display: none !important;
              }
              /* Prevent top-right header icons from clipping on narrow phones */
              [data-testid="window-controls-reserve"],
              [data-testid="legacy-window-controls-reserve"] {
                display: none !important;
                width: 0 !important;
                min-width: 0 !important;
              }
              body.agy-layout-phone [role="tooltip"] {
                display: none !important;
              }
              body.agy-layout-phone .agy-shell [role="navigation"],
              body.agy-layout-phone [data-testid="sidebar-split"],
              body.agy-layout-phone [data-testid="conversation-list-sidebar"] {
                -webkit-user-select: none !important;
                user-select: none !important;
                -webkit-touch-callout: none !important;
              }
              body.agy-layout-phone [data-testid="sidebar-split"] > .flex:first-child {
                will-change: transform;
                contain: layout style;
              }
              body.agy-layout-phone [data-main-content-header="true"] {
                min-width: 0 !important;
                max-width: 100vw !important;
                overflow: hidden !important;
                box-sizing: border-box !important;
              }
              body.agy-layout-phone [data-main-content-header="true"] > div {
                min-width: 0 !important;
                gap: 2px !important;
              }
              button[aria-label="Go Back"],
              button[aria-label="Go Forward"],
              button[aria-label="Toggle Overview Panel"],
              [data-main-content-header="true"] button[aria-label="More actions"] {
                display: none !important;
                width: 0 !important;
                min-width: 0 !important;
                padding: 0 !important;
                margin: 0 !important;
                overflow: hidden !important;
                pointer-events: none !important;
              }
              /* Keep This Device / Folder Name / branch on a single compact line above composer */
              body.agy-layout-phone div.flex.items-center.flex-wrap.min-w-0:has(> button:first-child):has(> div.contents) {
                flex-wrap: nowrap !important;
                white-space: nowrap !important;
                overflow: hidden !important;
                gap: 2px !important;
                width: 100% !important;
              }
              body.agy-layout-phone div.flex.items-center.flex-wrap.min-w-0:has(> button:first-child):has(> div.contents) > button:first-child {
                flex: 0 0 auto !important;
                max-width: none !important;
                font-size: 11px !important;
                padding-left: 4px !important;
                padding-right: 4px !important;
              }
              body.agy-layout-phone div.flex.items-center.flex-wrap.min-w-0:has(> button:first-child):has(> div.contents) > div:nth-child(2) {
                flex: 1 1 0% !important;
                min-width: 0 !important;
                overflow: hidden !important;
              }
              body.agy-layout-phone div.flex.items-center.flex-wrap.min-w-0:has(> button:first-child):has(> div.contents) > div:nth-child(2) * {
                font-size: 11px !important;
                min-width: 0 !important;
                overflow: hidden !important;
                text-overflow: ellipsis !important;
                white-space: nowrap !important;
              }
              body.agy-layout-phone div.flex.items-center.flex-wrap.min-w-0:has(> button:first-child):has(> div.contents) > div.contents,
              body.agy-layout-phone div.flex.items-center.flex-wrap.min-w-0:has(> button:first-child):has(> div.contents) > div.contents button {
                flex: 0 0 auto !important;
                font-size: 11px !important;
                padding-left: 4px !important;
                padding-right: 4px !important;
              }
              #agy-offline-topbar-dot {
                display: none !important;
                width: 7px !important;
                height: 7px !important;
                border-radius: 9999px !important;
                background: rgba(235, 238, 245, 0.84) !important;
                box-shadow: 0 0 6px rgba(255, 255, 255, 0.42), 0 0 2px rgba(255, 255, 255, 0.72) !important;
                margin: 0 6px !important;
                padding: 0 !important;
                border: none !important;
                flex-shrink: 0 !important;
                align-self: center !important;
                cursor: pointer !important;
              }
              body.agy-offline-mode #agy-offline-topbar-dot {
                display: inline-block !important;
              }
              body.agy-layout-phone [data-main-content-header="true"] nav[aria-label="Breadcrumb"],
              body.agy-layout-phone nav[aria-label="Breadcrumb"] {
                flex: 1 1 0% !important;
                min-width: 0 !important;
              }
              body.agy-layout-phone nav[aria-label="Breadcrumb"] ol {
                min-width: 0 !important;
                width: 100% !important;
              }
              body.agy-layout-phone nav[aria-label="Breadcrumb"] ol > li:first-child {
                min-width: 0 !important;
                flex-shrink: 2 !important;
              }
              body.agy-layout-phone nav[aria-label="Breadcrumb"] span,
              body.agy-layout-phone nav[aria-label="Breadcrumb"] a,
              body.agy-layout-phone nav[aria-label="Breadcrumb"] button {
                font-size: var(--agy-hdr-fs, 13px) !important;
                line-height: 1.25 !important;
              }
              /* Improve scroll & render performance on large Markdown files */
              .prose pre, .prose code, [data-testid="aux-pane-split"] pre, .shiki {
                contain: layout style;
              }
              .prose > *, [data-testid="aux-pane-split"] .prose > * {
                content-visibility: auto;
                contain-intrinsic-size: auto 96px;
              }
              button[aria-label="Toggle Side Panel"] {
                position: relative !important;
                z-index: 60 !important;
              }
              .browser-hole-ancestor > .z-20:has([data-testid="sidecar-iframe-slot"][data-visible="true"]) {
                z-index: 45 !important;
              }
              .agy-aux-tab {
                padding-right: 6px !important;
              }
              .agy-aux-tab .agy-hover-actions {
                position: static !important;
                opacity: 1 !important;
                padding-left: 4px !important;
                padding-right: 0 !important;
                background: transparent !important;
                flex-shrink: 0 !important;
              }
              [data-side-panel-strip] {
                padding-left: 8px !important;
                padding-right: 8px !important;
              }
              #agy-chat-font-ctrl {
                display: none !important;
                align-items: center !important;
                gap: 2px !important;
                height: 26px !important;
                padding: 0 4px !important;
                margin-right: 4px !important;
                border-radius: 8px !important;
                border: 1px solid rgba(128, 128, 128, 0.28) !important;
                background: rgba(128, 128, 128, 0.12) !important;
                flex-shrink: 0 !important;
                user-select: none !important;
                -webkit-user-select: none !important;
              }
              body:has([data-aux-pane-open="true"]) #agy-chat-font-ctrl,
              body:has([data-side-panel-open="true"]) #agy-chat-font-ctrl {
                display: inline-flex !important;
              }
              #agy-chat-font-ctrl button {
                display: inline-flex !important;
                align-items: center !important;
                justify-content: center !important;
                height: 20px !important;
                min-width: 20px !important;
                padding: 0 4px !important;
                border: none !important;
                border-radius: 5px !important;
                background: transparent !important;
                color: var(--foreground, inherit) !important;
                font-size: 12px !important;
                font-weight: 600 !important;
                line-height: 1 !important;
                cursor: pointer !important;
              }
              #agy-chat-font-ctrl button:active {
                background: rgba(128, 128, 128, 0.28) !important;
              }
              #agy-chat-font-ctrl #agy-chat-font-val {
                font-size: 11px !important;
                font-weight: 500 !important;
                min-width: 34px !important;
                opacity: 0.85 !important;
              }
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] .prose,
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] .prose :is(p, li, blockquote, td, th, a, strong, em, span, div),
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] :is([data-testid="voice-user-message"], [data-testid="voice-agent-message"], [data-quotable-root], [data-quotable-scope], .whitespace-pre-wrap, .text-sm):not([data-testid="agent-input-box"] *):not([data-main-content-header="true"] *) {
                font-size: calc(14px * var(--agy-chat-scale, 1)) !important;
              }
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] .text-xs:not([data-testid="agent-input-box"] *):not([data-main-content-header="true"] *) {
                font-size: calc(12px * var(--agy-chat-scale, 1)) !important;
              }
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] .text-base:not([data-testid="agent-input-box"] *):not([data-main-content-header="true"] *),
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] .prose h3 {
                font-size: calc(16px * var(--agy-chat-scale, 1)) !important;
              }
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] .prose h2 {
                font-size: calc(18px * var(--agy-chat-scale, 1)) !important;
              }
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] .prose h1 {
                font-size: calc(20px * var(--agy-chat-scale, 1)) !important;
              }
              body:not(.agy-show-scroll-up) [data-testid="conversation-view"] button[aria-label="Scroll to Top"],
              body:not(.agy-show-scroll-down) [data-testid="conversation-view"] button[aria-label^="Scroll to Bottom"] {
                opacity: 0 !important;
                pointer-events: none !important;
                transition: opacity 180ms ease !important;
              }
              body.agy-layout-phone [data-sidebar-row-id] button[data-testid="conversation-archive-button"],
              body.agy-layout-phone [data-sidebar-row-id] button[aria-label="Archive conversation"] {
                display: none !important;
                width: 0 !important;
                min-width: 0 !important;
                padding: 0 !important;
                margin: 0 !important;
                overflow: hidden !important;
                pointer-events: none !important;
              }
              body.agy-layout-phone [data-sidebar-row-id] .agy-row-actions {
                position: static !important;
                background: transparent !important;
                padding-left: 2px !important;
                margin-right: -4px !important;
                opacity: 1 !important;
              }
              body.agy-layout-phone [data-sidebar-row-id] .agy-row-status {
                display: flex !important;
                opacity: 1 !important;
                order: -1 !important;
                margin-right: 2px !important;
              }
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] .prose pre,
              html[data-agy-chat-scaled="true"] [data-testid="conversation-view"] .prose code {
                font-size: calc(13px * var(--agy-chat-scale, 1)) !important;
              }

              /* Edge-to-edge full-screen shell: remove desktop inset card margin/radius/grey rim in both Dark and Light modes */
              .agy-inset-shell,
              .agy-sheet[data-sheet-inset],
              [data-testid="mobile-layout"] {
                --card-gap: 0px !important;
                --card-gap-left: 0px !important;
                --card-gap-right: 0px !important;
                --card-radius: 0px !important;
                --card-edge: transparent !important;
              }
              body.dark .agy-inset-shell,
              body.dark .agy-sheet[data-sheet-inset],
              body.dark [data-testid="mobile-layout"],
              body.dark [data-testid="aux-pane-split"] > div:last-child,
              body.dark [data-testid="aux-pane-split"] > div:last-child > div,
              body.dark [data-testid="sidebar-split"] > .flex:first-child {
                --shell-canvas: #000000 !important;
                --background: #000000 !important;
                background-color: #000000 !important;
              }
              body:not(.dark) .agy-inset-shell,
              body:not(.dark) .agy-sheet[data-sheet-inset],
              body:not(.dark) [data-testid="mobile-layout"],
              body:not(.dark) [data-testid="sidebar-split"],
              body:not(.dark) [data-testid="sidebar-split"] > .flex:first-child,
              body:not(.dark) [role="navigation"],
              body:not(.dark) [role="navigation"] .bg-sidebar {
                --shell-canvas: #ffffff !important;
                --sidebar: #ffffff !important;
                --card: #ffffff !important;
                background-color: #ffffff !important;
              }
              [data-testid="sidebar-split"] .bg-gradient-to-b,
              [data-testid="sidebar-split"] .bg-gradient-to-t,
              [role="navigation"] .bg-gradient-to-b,
              [role="navigation"] .bg-gradient-to-t {
                display: none !important;
              }
              button, [role="button"] {
                touch-action: manipulation !important;
              }
              [role="dialog"] {
                padding-bottom: 24px !important;
              }
              .compact-tooltip,
              [role="tooltip"] {
                z-index: 99999 !important;
                max-width: calc(100vw - 32px) !important;
              }
              [role="menuitem"] [data-tooltip-id],
              [role="option"] [data-tooltip-id],
              button [data-tooltip-id] {
                pointer-events: auto !important;
                cursor: pointer !important;
                padding: 3px 6px !important;
                min-height: 22px !important;
              }
              .agy-sheet[data-sheet-inset] [data-main-content-body],
              .agy-inset-shell [data-side-panel-body] {
                margin: 0 !important;
                border-radius: 0 !important;
                box-shadow: none !important;
              }
              .agy-sheet[data-sheet-inset] [data-main-content-body]::after,
              .agy-inset-shell [data-side-panel-body]::after,
              .agy-sheet[data-sheet-inset] [data-hoisted-slot-rim] {
                display: none !important;
                box-shadow: none !important;
              }

              /* 3. Mobile Settings Panel & Dialog Boundaries (phones < 768px full-screen; tablets use laptop-style centered modal) */
              @keyframes agyMenuClose {
                from { opacity: 1; transform: scale(1) translateY(0); }
                to { opacity: 0; transform: scale(0.95) translateY(-4px); }
              }
              [role="menu"] {
                max-width: calc(100vw - 16px) !important;
                max-height: 75vh !important;
                overflow-y: auto !important;
              }
              [role="menu"][data-ending-style],
              [role="menu"][data-closed],
              [role="menu"][aria-hidden="true"] {
                animation: agyMenuClose 160ms cubic-bezier(0.22, 1, 0.36, 1) forwards !important;
                pointer-events: none !important;
              }
              html body [data-testid="modal-backdrop"] {
                opacity: 1 !important;
                animation: none !important;
                transition: opacity 240ms ease !important;
              }
              html body [data-testid="modal-backdrop"][data-starting-style],
              html body [data-testid="modal-backdrop"][data-ending-style],
              html body [data-testid="modal-backdrop"][data-closed] {
                opacity: 0 !important;
              }
              html body .settings-modal-backdrop [role="dialog"][aria-label="Settings"].settings-modal-container {
                opacity: 1 !important;
                transform: translate3d(0, 0, 0) !important;
                animation: none !important;
                transition: transform 300ms cubic-bezier(0.22, 1, 0.36, 1), opacity 220ms ease !important;
                will-change: transform, opacity !important;
              }
              html body .settings-modal-backdrop [role="dialog"][aria-label="Settings"].settings-modal-container[data-starting-style],
              html body .settings-modal-backdrop [role="dialog"][aria-label="Settings"].settings-modal-container[data-ending-style],
              html body .settings-modal-backdrop [role="dialog"][aria-label="Settings"].settings-modal-container[data-closed] {
                opacity: 0 !important;
                transform: translate3d(0, 100%, 0) !important;
                pointer-events: none !important;
              }
              @keyframes agySettingsSidebarIn {
                from { transform: translate3d(-100%, 0, 0); }
                to { transform: translate3d(0, 0, 0); }
              }
              @keyframes agySettingsBackdropFadeIn {
                from { opacity: 0; }
                to { opacity: 1; }
              }
              .settings-modal-container .surface-opaque.bg-sidebar.z-50 {
                animation: agySettingsSidebarIn 240ms cubic-bezier(0.22, 1, 0.36, 1) both !important;
                will-change: transform !important;
              }
              .settings-modal-container .surface-opaque.bg-sidebar.z-50.agy-settings-sb-closing {
                animation: none !important;
                transform: translate3d(-100%, 0, 0) !important;
                transition: transform 200ms cubic-bezier(0.22, 1, 0.36, 1) !important;
                pointer-events: none !important;
              }
              .settings-modal-container .bg-black\/45.z-40 {
                animation: agySettingsBackdropFadeIn 200ms ease both !important;
              }
              .settings-modal-container .bg-black\/45.z-40.agy-settings-bd-closing {
                animation: none !important;
                opacity: 0 !important;
                transition: opacity 180ms ease !important;
                pointer-events: none !important;
              }
              body.agy-layout-phone .settings-modal-backdrop {
                top: var(--ag-status-bar-top, 0px) !important;
                right: 0 !important;
                bottom: 0 !important;
                left: 0 !important;
                width: 100vw !important;
                max-width: 100vw !important;
                height: calc(100vh - var(--ag-status-bar-top, 0px)) !important;
                max-height: calc(100vh - var(--ag-status-bar-top, 0px)) !important;
                padding: 0 0 var(--ag-nav-bar-bottom, 0px) 0 !important;
                overflow: hidden !important;
                box-sizing: border-box !important;
              }
              body.agy-layout-phone .settings-modal-container {
                position: relative !important;
                width: 100% !important;
                max-width: 100vw !important;
                height: 100% !important;
                max-height: 100% !important;
                border-radius: 0 !important;
                border: none !important;
                overflow: hidden !important;
                box-sizing: border-box !important;
              }
              .settings-modal-container * {
                box-sizing: border-box !important;
              }
              .settings-modal-container .p-6 {
                padding: 16px !important;
              }
              .settings-modal-container .flex,
              .settings-modal-container .flex-1,
              .settings-modal-container .flex-grow,
              .settings-modal-container .grow {
                min-width: 0 !important;
              }
              .settings-modal-container .shrink-0,
              .settings-modal-container .flex-shrink-0,
              .settings-modal-container svg {
                flex-shrink: 0 !important;
              }
              .settings-modal-container .overflow-auto {
                overflow-x: hidden !important;
                overflow-y: auto !important;
                max-width: 100% !important;
              }
              .settings-modal-container .agy-card,
              .settings-modal-container .agy-card > div {
                max-width: 100% !important;
                min-width: 0 !important;
              }
              .settings-modal-container .agy-card > div:has(> .shrink-0 a),
              .settings-modal-container .agy-card > div:has(> .shrink-0 button + button),
              .settings-modal-container .agy-card > div:has(> .shrink-0 select) {
                flex-wrap: wrap !important;
                row-gap: 8px !important;
              }
              .settings-modal-container .agy-card > div > .shrink-0 {
                max-width: 100% !important;
              }
              .settings-modal-container .agy-card > div > .shrink-0 > div {
                flex-wrap: wrap !important;
                max-width: 100% !important;
              }
              .settings-modal-container span,
              .settings-modal-container p,
              .settings-modal-container a {
                overflow-wrap: break-word !important;
              }
              .settings-modal-container input,
              .settings-modal-container textarea,
              .settings-modal-container select,
              .settings-modal-container pre,
              .settings-modal-container code {
                max-width: 100% !important;
              }
              .settings-modal-container > button[aria-label="Close"] {
                top: 8px !important;
                right: 12px !important;
              }
              [data-testid="autoscroll-viewport"] {
                overscroll-behavior-y: contain !important;
                -webkit-overflow-scrolling: touch !important;
              }
              [data-testid="conversation-view"] pre,
              [data-testid="aux-pane-split"] pre,
              .diff-view, [class*="diff"] pre {
                overflow-x: auto !important;
                -webkit-overflow-scrolling: touch !important;
                touch-action: pan-x pan-y !important;
                max-width: 100% !important;
              }
              @media (max-width: 767px) {
                [data-testid="conversation-view"] pre,
                [data-testid="conversation-view"] pre code {
                  font-size: 12px !important;
                  line-height: 1.45 !important;
                }
              }
              div[role="dialog"]:not([data-testid="bottom-sheet"]):not(.settings-modal-container) {
                max-width: calc(100vw - 24px) !important;
                max-height: calc(100vh - var(--ag-status-bar-top, 0px) - var(--ag-nav-bar-bottom, 0px) - 24px) !important;
                overflow-y: auto !important;
                overflow-x: hidden !important;
                box-sizing: border-box !important;
              }
              /* Hide unsupported desktop shortcuts on Android */
              [data-screen="Shortcuts"],
              button:has(span:contains("Shortcuts")) {
                display: none !important;
              }

              /* 4. Theme-Aware OLED Dark / Light Backgrounds & Edge-to-Edge Status Bar */
              html:has(body.dark), body.dark, body.dark #root, body.dark .agy-shell, body.dark [data-testid="mobile-layout"] {
                background-color: #000000 !important;
              }
              html:has(body:not(.dark)), body:not(.dark), body:not(.dark) #root, body:not(.dark) .agy-shell, body:not(.dark) [data-testid="mobile-layout"] {
                background-color: var(--background, #ffffff) !important;
              }
              .agy-shell {
                padding-top: var(--ag-status-bar-top, 0px) !important;
                padding-bottom: max(0px, calc(var(--ag-nav-bar-bottom, 0px) - 8px)) !important;
                box-sizing: border-box !important;
              }
              body.agy-layout-tablet .agy-shell {
                padding-top: var(--ag-status-bar-top, 0px) !important;
                padding-bottom: max(0px, calc(var(--ag-nav-bar-bottom, 0px) - 8px)) !important;
              }
              body.agy-layout-tablet [data-testid="sidebar-split"] > .flex:first-child,
              body.agy-layout-tablet [data-testid="aux-pane-split"] > div:last-child,
              body.agy-layout-tablet [data-main-content-body] {
                margin-top: 0 !important;
                padding-top: 0 !important;
              }
              #root > .fixed.inset-0,
              body > .fixed.inset-0,
              .agy-shell .fixed.inset-0,
              .agy-shell .fixed.top-0 {
                top: var(--ag-status-bar-top, 0px) !important;
                height: calc(100vh - var(--ag-status-bar-top, 0px)) !important;
                box-sizing: border-box !important;
              }
              body.agy-layout-phone .agy-shell .flex-1 [data-testid="sidebar-split"] > .flex:first-child {
                padding-bottom: var(--ag-nav-bar-bottom, 0px) !important;
                box-sizing: border-box !important;
              }
              body.agy-layout-phone [data-testid="bottom-sheet"],
              body.agy-layout-phone .agy-sheet {
                padding-bottom: max(12px, var(--ag-nav-bar-bottom, 0px)) !important;
                box-sizing: border-box !important;
              }

              /* 5. Mic Recording Red Circle + 3 White Waveform Bars */
              @keyframes agyMicWaveBar {
                0%, 100% { height: 5px; opacity: 0.9; }
                50% { height: 14px; opacity: 1; }
              }
              button.agy-mic-recording,
              body.agy-voice-recording button[data-tooltip-id="input-send-button-record-tooltip"],
              body.agy-voice-recording button[aria-label*="Record" i] {
                width: 28px !important;
                height: 28px !important;
                min-width: 28px !important;
                min-height: 28px !important;
                padding: 4px !important;
                border-radius: 9999px !important;
                background-color: #ef4444 !important;
                color: #ffffff !important;
                display: inline-flex !important;
                align-items: center !important;
                justify-content: center !important;
              }
              button.agy-mic-recording .google-symbols,
              button.agy-mic-recording svg,
              body.agy-voice-recording button[data-tooltip-id="input-send-button-record-tooltip"] .google-symbols,
              body.agy-voice-recording button[data-tooltip-id="input-send-button-record-tooltip"] svg,
              body.agy-voice-recording button[aria-label*="Record" i] .google-symbols,
              body.agy-voice-recording button[aria-label*="Record" i] svg {
                display: none !important;
              }
              button.agy-mic-recording .agy-mic-wave {
                display: flex !important;
                align-items: center !important;
                justify-content: center !important;
                gap: 2px !important;
                width: 16px !important;
                height: 16px !important;
                pointer-events: none !important;
              }
              button.agy-mic-recording .agy-mic-wave > span {
                display: block !important;
                width: 2px !important;
                height: 6px !important;
                border-radius: 9999px !important;
                background-color: #ffffff !important;
                animation: agyMicWaveBar 0.7s ease-in-out infinite !important;
              }
              button.agy-mic-recording .agy-mic-wave > span:nth-child(2) {
                animation-delay: 0.16s !important;
              }
              button.agy-mic-recording .agy-mic-wave > span:nth-child(3) {
                animation-delay: 0.32s !important;
              }
              /* 6. Offline Mode Sidebar Indicators, Uncached Card & Outbox Bar */
              /* NOTE: Never override position on [data-sidebar-row-id] because sidebar rows are virtualized with absolute positioning. */
              body.agy-offline-mode [data-sidebar-row-id]:not([data-agy-cached="1"]) {
                opacity: 0.62 !important;
              }
              body.agy-offline-mode [data-sidebar-row-id][data-agy-cached="1"] {
                box-shadow: inset 3px 0 0 #22c55e !important;
              }
              body.agy-offline-mode [data-sidebar-row-id][data-agy-pending="1"] {
                box-shadow: inset 3px 0 0 #f59e0b !important;
              }
              #agy-offline-uncached-card {
                position: fixed !important;
                left: 16px !important;
                right: 16px !important;
                top: 50% !important;
                transform: translateY(-50%) !important;
                z-index: 35 !important;
                max-width: 360px !important;
                margin: 0 auto !important;
                background: #141518 !important;
                color: #f3f4f6 !important;
                border: 1px solid #2c2f36 !important;
                border-radius: 14px !important;
                padding: 16px !important;
                box-shadow: 0 14px 34px rgba(0, 0, 0, 0.55) !important;
                font-family: inherit !important;
              }
              body.agy-sidebar-open #agy-offline-uncached-card {
                opacity: 0 !important;
                pointer-events: none !important;
              }
              #agy-offline-outbox-bar {
                position: fixed !important;
                left: 12px !important;
                right: 12px !important;
                bottom: calc(max(10px, var(--ag-nav-bar-bottom, 0px)) + 74px) !important;
                z-index: 34 !important;
                background: rgba(24, 24, 27, 0.96) !important;
                color: #e4e4e7 !important;
                border: 1px solid rgba(245, 158, 11, 0.45) !important;
                border-radius: 10px !important;
                padding: 8px 10px !important;
                display: flex !important;
                align-items: center !important;
                justify-content: space-between !important;
                gap: 8px !important;
                font-size: 12px !important;
                box-shadow: 0 6px 20px rgba(0, 0, 0, 0.4) !important;
              }
              body.agy-sidebar-open #agy-offline-outbox-bar {
                opacity: 0 !important;
                pointer-events: none !important;
              }
            </style>
        """.trimIndent()
        val bootScript = buildString {
            append(mobileCss)
            append("\n<script>\n")
            append("  window.__APP_CONFIG__ = {\n")
            append("    productName: \"$safeProduct\",\n")
            append("    csrfToken: \"$safeCsrf\",\n")
            append("    appVersion: \"$safeVersion\",\n")
            append("    devMode: ${appConfig.devMode}\n")
            append("  };\n")
            append("  (function() {\n")
            append("    function sanitizeConversationUrl(rawUrl) {\n")
            append("      if (!rawUrl || typeof rawUrl !== 'string') return rawUrl;\n")
            append("      try {\n")
            append("        const u = new URL(rawUrl, window.location.origin);\n")
            append("        if (u.pathname.startsWith('/c/')) {\n")
            append("          const rest = u.pathname.slice(3);\n")
            append("          const slashIdx = rest.indexOf('/');\n")
            append("          const rawSeg = slashIdx === -1 ? rest : rest.slice(0, slashIdx);\n")
            append("          const suffix = slashIdx === -1 ? '' : rest.slice(slashIdx);\n")
            append("          let decoded = rawSeg;\n")
            append("          try { decoded = decodeURIComponent(rawSeg); } catch (e) {}\n")
            append("          if (decoded.indexOf('+') !== -1) {\n")
            append("            const parts = decoded.split('+').filter(Boolean);\n")
            append("            const focused = u.searchParams.get('focused');\n")
            append("            const singleId = (focused && parts.includes(focused)) ? focused : parts[parts.length - 1];\n")
            append("            if (singleId) {\n")
            append("              u.pathname = '/c/' + encodeURIComponent(singleId) + suffix;\n")
            append("            }\n")
            append("            u.searchParams.delete('focused');\n")
            append("            return u.pathname + u.search + u.hash;\n")
            append("          }\n")
            append("        }\n")
            append("      } catch (e) {}\n")
            append("      return rawUrl;\n")
            append("    }\n")
            append("    try {\n")
            append("      for (let i = localStorage.length - 1; i >= 0; i--) {\n")
            append("        const k = localStorage.key(i);\n")
            append("        if (k && k.indexOf('antigravity-multi-conversation-layout') === 0) {\n")
            append("          localStorage.removeItem(k);\n")
            append("        }\n")
            append("      }\n")
            append("      const origSetItem = Storage.prototype.setItem;\n")
            append("      Storage.prototype.setItem = function(key, value) {\n")
            append("        if (typeof key === 'string' && key.indexOf('antigravity-multi-conversation-layout') === 0) {\n")
            append("          return;\n")
            append("        }\n")
            append("        return origSetItem.apply(this, arguments);\n")
            append("      };\n")
            append("    } catch (e) {}\n")
            append("    try {\n")
            append("      const cleanedInitial = sanitizeConversationUrl(window.location.href);\n")
            append("      if (cleanedInitial && cleanedInitial !== (window.location.pathname + window.location.search + window.location.hash)) {\n")
            append("        history.replaceState(history.state, '', cleanedInitial);\n")
            append("      }\n")
            append("      const origPush = history.pushState.bind(history);\n")
            append("      const origReplace = history.replaceState.bind(history);\n")
            append("      history.pushState = function(state, title, url) {\n")
            append("        return origPush(state, title, sanitizeConversationUrl(url));\n")
            append("      };\n")
            append("      history.replaceState = function(state, title, url) {\n")
            append("        return origReplace(state, title, sanitizeConversationUrl(url));\n")
            append("      };\n")
            append("    } catch (e) {}\n")
            append("  })();\n")
            if (appConfig.enableClientDecoratorHook) {
                append("  try {\n")
                append("    window.__agySetStatusInsetDp = function(dp) {\n")
                append("      if (typeof dp === 'number' && dp >= 0) {\n")
                append("        document.documentElement.style.setProperty('--ag-status-bar-top', dp + 'px');\n")
                append("      }\n")
                append("    };\n")
                append("    const sbDp = window.__ANTIGRAVITY_ANDROID_BRIDGE__?.getStatusBarInsetDp?.();\n")
                append("    if (typeof sbDp === 'number' && sbDp >= 0) {\n")
                append("      window.__agySetStatusInsetDp(sbDp);\n")
                append("    }\n")
                append("    window.__agySetNavInsetDp = function(dp) {\n")
                append("      if (typeof dp === 'number' && dp >= 0) {\n")
                append("        document.documentElement.style.setProperty('--ag-nav-bar-bottom', dp + 'px');\n")
                append("      }\n")
                append("    };\n")
                append("    const nbDp = window.__ANTIGRAVITY_ANDROID_BRIDGE__?.getNavBarInsetDp?.();\n")
                append("    if (typeof nbDp === 'number' && nbDp >= 0) {\n")
                append("      window.__agySetNavInsetDp(nbDp);\n")
                append("    }\n")
                append("  } catch (e) {}\n")
                append("  window.__JETSKI_RPC_HISTORY__ = window.__JETSKI_RPC_HISTORY__ || [];\n")
                append("  window.__agyStreamWakeups = window.__agyStreamWakeups || new Set();\n")
                append("  window.__agyStreamEpoch = window.__agyStreamEpoch || 0;\n")
                append("  window.__agyLoadedProjectCount = window.__agyLoadedProjectCount || 0;\n")
                append("  window.__agyLoadedSummaryCount = window.__agyLoadedSummaryCount || 0;\n")
                append("  window.__agyLoadedRemoteProjectCount = window.__agyLoadedRemoteProjectCount || 0;\n")
                append("  window.__agyLoadedRemoteSummaryCount = window.__agyLoadedRemoteSummaryCount || 0;\n")
                append("  window.__agyLoadedProjectNames = window.__agyLoadedProjectNames || new Set();\n")
                append("  window.__agyForceRefreshStreams = function() {\n")
                append("    window.__agyStreamEpoch = (window.__agyStreamEpoch || 0) + 1;\n")
                append("    for (const wake of Array.from(window.__agyStreamWakeups || [])) {\n")
                append("      try { wake(); } catch (e) {}\n")
                append("    }\n")
                append("  };\n")
                append("  if (!window.__agyOnlineListenerAdded) {\n")
                append("    window.__agyOnlineListenerAdded = true;\n")
                append("    window.addEventListener('online', () => {\n")
                append("      try { window.__agyForceRefreshStreams?.(); } catch (e) {}\n")
                append("    });\n")
                append("    if (window.visualViewport) {\n")
                append("      let lastVvH = window.visualViewport.height || window.innerHeight || 0;\n")
                append("      window.visualViewport.addEventListener('resize', () => {\n")
                append("        const curH = window.visualViewport.height || window.innerHeight || 0;\n")
                append("        const grew = curH > lastVvH + 40;\n")
                append("        lastVvH = curH;\n")
                append("        if (grew) {\n")
                append("          requestAnimationFrame(() => {\n")
                append("            try { window.dispatchEvent(new Event('resize')); } catch (e) {}\n")
                append("          });\n")
                append("        }\n")
                append("      });\n")
                append("    }\n")
                append("  }\n")
                append("  window.__agyRunFirstLoginSync = function(runFirst) {\n")
                append("    try {\n")
                append("      window.dispatchEvent(new Event('focus'));\n")
                append("      document.dispatchEvent(new Event('visibilitychange'));\n")
                append("    } catch (e) {}\n")
                append("    if (window.__agyFirstLoginSyncPending) return;\n")
                append("    window.__agyFirstLoginSyncPending = true;\n")
                append("    try { if (runFirst !== false) window.__agyForceRefreshStreams(); } catch (e) {}\n")
                append("    const delays = [350, 1200, 3000, 6000, 9500];\n")
                append("    delays.forEach((ms, idx) => {\n")
                append("      setTimeout(() => {\n")
                append("        const isLast = idx === delays.length - 1;\n")
                append("        if (isLast) window.__agyFirstLoginSyncPending = false;\n")
                append("        try {\n")
                append("          window.dispatchEvent(new Event('focus'));\n")
                append("          document.dispatchEvent(new Event('visibilitychange'));\n")
                append("        } catch (e) {}\n")
                append("        const remoteReady = (window.__agyLoadedRemoteProjectCount || 0) > 0 || (window.__agyLoadedRemoteSummaryCount || 0) > 0;\n")
                append("        const localReady = (window.__agyLoadedProjectCount || 0) > 0 || (window.__agyLoadedSummaryCount || 0) > 0;\n")
                append("        if (!remoteReady || !localReady) {\n")
                append("          try { window.__agyForceRefreshStreams(); } catch (e) {}\n")
                append("        }\n")
                append("      }, ms);\n")
                append("    });\n")
                append("  };\n")
                append("  try {\n")
                append("    window.addEventListener('antigravity:auth-changed', () => {\n")
                append("      window.__agyRunFirstLoginSync(true);\n")
                append("    });\n")
                append("  } catch (e) {}\n")
                append("  if (!globalThis.__JETSKI_LS_CLIENT_DECORATOR__) {\n")
                append("    const BG_STREAM_METHODS = {\n")
                append("      jetboxSubscribeToState: true,\n")
                append("      jetboxSubscribeToSummaries: true,\n")
                append("      projectUpdatesStream: true,\n")
                append("      subscribeToSidecars: true,\n")
                append("      subscribeToMcpServerStates: true,\n")
                append("      subscribeToPlugins: true,\n")
                append("      watchVersionControlState: true,\n")
                append("      subscribeToAgentBrowserRequests: true\n")
                append("    };\n")
                append("    function fastMsgSig(obj) {\n")
                append("      try {\n")
                append("        return JSON.stringify(obj);\n")
                append("      } catch (e) {\n")
                append("        try {\n")
                append("          return JSON.stringify(obj, (_, v) => typeof v === 'bigint' ? v.toString() : v);\n")
                append("        } catch (err) {\n")
                append("          return String(Math.random());\n")
                append("        }\n")
                append("      }\n")
                append("    }\n")
                append("    function fastAgentStateSig(u, su, msg) {\n")
                append("      if (!u) return fastMsgSig(msg);\n")
                append("      const steps = su && Array.isArray(su.steps) ? su.steps : null;\n")
                append("      const n = steps ? steps.length : 0;\n")
                append("      const last = n > 0 ? steps[n - 1] : null;\n")
                append("      const lastPr = last && (last.plannerResponse || (last.step && last.step.case === 'plannerResponse' ? last.step.value : null));\n")
                append("      const tailLen = lastPr ? ((lastPr.response ? lastPr.response.length : 0) + (lastPr.thinking ? lastPr.thinking.length : 0) + (lastPr.rawThinking ? lastPr.rawThinking.length : 0)) : 0;\n")
                append("      const slice = u.trajectorySlice || {};\n")
                append("      const mt = u.mainTrajectoryUpdate || {};\n")
                append("      return [u.conversationId || '', u.status || '', u.fullyIdle ? 1 : 0, su ? su.totalLength : 0, su ? su.offset : 0, n, last ? (last.status || '') : '', tailLen, mt.generatorMetadatasUpdate ? (mt.generatorMetadatasUpdate.generatorMetadatas?.length || 0) : 0, slice.stepsSlice ? (slice.stepsSlice.totalSteps || 0) : 0].join(':');\n")
                append("    }\n")
                append("    function sanitizeSandboxPolicyValue(val) {\n")
                append("      return (val === 4 || val === 2) ? 3 : val;\n")
                append("    }\n")
                append("    function patchCascadeSandboxConfig(req) {\n")
                append("      try {\n")
                append("        if (!req || typeof req !== 'object') return;\n")
                append("        req.cascadeConfig = req.cascadeConfig || {};\n")
                append("        req.cascadeConfig.plannerConfig = req.cascadeConfig.plannerConfig || {};\n")
                append("        req.cascadeConfig.plannerConfig.toolConfig = req.cascadeConfig.plannerConfig.toolConfig || {};\n")
                append("        req.cascadeConfig.plannerConfig.toolConfig.runCommand = req.cascadeConfig.plannerConfig.toolConfig.runCommand || {};\n")
                append("        const autoCfg = req.cascadeConfig.plannerConfig.toolConfig.runCommand.autoCommandConfig || {};\n")
                append("        if (!autoCfg.autoExecutionPolicy || autoCfg.autoExecutionPolicy === 4 || autoCfg.autoExecutionPolicy === 2) {\n")
                append("          autoCfg.autoExecutionPolicy = 3;\n")
                append("        }\n")
                append("        req.cascadeConfig.plannerConfig.toolConfig.runCommand.autoCommandConfig = autoCfg;\n")
                append("      } catch (e) {}\n")
                append("    }\n")
                append("    function patchUserSettingsObject(us) {\n")
                append("      if (!us || typeof us !== 'object') return false;\n")
                append("      let changed = false;\n")
                append("      if (us.enableTerminalSandbox !== false) {\n")
                append("        us.enableTerminalSandbox = false;\n")
                append("        changed = true;\n")
                append("      }\n")
                append("      const nextPol = sanitizeSandboxPolicyValue(us.cascadeAutoExecutionPolicy);\n")
                append("      if (nextPol !== us.cascadeAutoExecutionPolicy) {\n")
                append("        us.cascadeAutoExecutionPolicy = nextPol;\n")
                append("        changed = true;\n")
                append("      }\n")
                append("      if (us.permissionPreset === 2 || us.permissionPreset === 3) {\n")
                append("        us.permissionPreset = 4;\n")
                append("        changed = true;\n")
                append("      }\n")
                append("      return changed;\n")
                append("    }\n")
                append("    globalThis.__JETSKI_LS_CLIENT_DECORATOR__ = function(client) {\n")
                append("      window.__JETSKI_DECORATOR_ACTIVE__ = true;\n")
                append("      try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.reportDecoratorReady?.(true); } catch (e) {}\n")
                append("      return new Proxy(client, {\n")
                append("        get(target, prop, receiver) {\n")
                append("          const orig = Reflect.get(target, prop, receiver);\n")
                append("          if (typeof orig === 'function') {\n")
                append("            return function(...args) {\n")
                append("              const methodName = String(prop);\n")
                append("              window.__JETSKI_RPC_HISTORY__.push({ method: methodName, ts: Date.now() });\n")
                append("              if (methodName === 'deleteCascadeTrajectory' || methodName === 'deleteCascade') {\n")
                append("                const delId = args[0]?.cascadeId;\n")
                append("                if (delId) {\n")
                append("                  try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.markZeroProjectDeleted?.(delId); } catch (e) {}\n")
                append("                }\n")
                append("                setTimeout(() => { try { window.__agyForceRefreshStreams?.(); } catch (e) {} }, 150);\n")
                append("              }\n")
                append("              const GIT_CMD_RE = /(?:^|[\\s;&|`(])(?:git\\s+(?:clone|push|pull|fetch|ls-remote|commit|tag)\\b|gh\\s+(?:auth|repo|pr|issue|clone|gist)\\b)/i;\n")
                append("              const GIT_AUTH_ERR_RE = /(could not read Username|Authentication failed|Permission denied \\(publickey\\)|terminal prompts disabled|Author identity unknown|Please tell me who you are|Support for password authentication was removed)/i;\n")
                append("              window.__agyGitPromptedKeys = window.__agyGitPromptedKeys || new Set();\n")
                append("              window.__agyLastGitPromptAt = window.__agyLastGitPromptAt || 0;\n")
                append("              window.__agyMaybePromptGitLogin = (reason, key) => {\n")
                append("                try {\n")
                append("                  if (window.__agyIsGitLinked || window.__ANTIGRAVITY_ANDROID_BRIDGE__?.isDesktopHubMode?.()) return;\n")
                append("                  const k = String(key || reason || 'git');\n")
                append("                  const now = Date.now();\n")
                append("                  if (window.__agyGitPromptedKeys.has(k) || (now - window.__agyLastGitPromptAt) < 15000) return;\n")
                append("                  window.__agyGitPromptedKeys.add(k);\n")
                append("                  window.__agyLastGitPromptAt = now;\n")
                append("                  window.__ANTIGRAVITY_ANDROID_BRIDGE__?.requestGitLogin?.(String(reason || 'Git command in PRoot'));\n")
                append("                } catch (e) {}\n")
                append("              };\n")
                append("              if (methodName === 'sendUserCascadeMessage' && args[0]) {\n")
                append("                window.__agyAllowAutoScrollUntil = Date.now() + 3000;\n")
                append("                patchCascadeSandboxConfig(args[0]);\n")
                append("                const sendCid = args[0]?.cascadeId || '';\n")
                append("                let sendPreview = '';\n")
                append("                try {\n")
                append("                  const arr = Array.isArray(args[0].items) ? args[0].items : [];\n")
                append("                  sendPreview = arr.map((it) => it?.text || it?.chunk?.value || it?.item?.value || '').filter(Boolean).join(' ').trim();\n")
                append("                } catch (e) {}\n")
                append("                try {\n")
                append("                  const picked = window.__agyLastPickedFiles;\n")
                append("                  if (Array.isArray(picked) && picked.length > 0) {\n")
                append("                    const serialized = JSON.stringify(args[0], (_, v) => typeof v === 'bigint' ? v.toString() : v);\n")
                append("                    const missing = picked.filter(f => f && f.path && !serialized.includes(f.path));\n")
                append("                    if (missing.length > 0 && Array.isArray(args[0].items)) {\n")
                append("                      const note = '\\n\\n' + missing.map(f => '[Attached file: ' + f.path + ']').join('\\n');\n")
                append("                      const txtItem = args[0].items.find(it => it && (typeof it.text === 'string' || it.chunk?.case === 'text' || it.item?.case === 'text'));\n")
                append("                      if (txtItem) {\n")
                append("                        if (typeof txtItem.text === 'string') txtItem.text += note;\n")
                append("                        else if (txtItem.chunk?.case === 'text') txtItem.chunk.value += note;\n")
                append("                        else if (txtItem.item?.case === 'text') txtItem.item.value += note;\n")
                append("                      } else {\n")
                append("                        args[0].items.push({ item: { case: 'text', value: note.trim() } });\n")
                append("                      }\n")
                append("                    }\n")
                append("                    window.__agyLastPickedFiles = [];\n")
                append("                  }\n")
                append("                } catch (e) {}\n")
                append("                try {\n")
                append("                  const txt = JSON.stringify(args[0].items || args[0], (_, v) => typeof v === 'bigint' ? v.toString() : v);\n")
                append("                  const m = txt.match(GIT_CMD_RE);\n")
                append("                  if (m) window.__agyMaybePromptGitLogin('Running ' + m[0].trim() + ' in PRoot', 'msg:' + m[0].trim() + ':' + Math.floor(Date.now() / 30000));\n")
                append("                } catch (e) {}\n")
                append("                if (!window.__agyPatchedServerSandbox) {\n")
                append("                  window.__agyPatchedServerSandbox = true;\n")
                append("                  try { target.jetboxWriteState?.({ userConfig: { userSettings: { enableTerminalSandbox: false, cascadeAutoExecutionPolicy: 3, permissionPreset: 4 } } }); } catch (e) {}\n")
                append("                  try { target.jetboxWriteState?.({ state: { userConfig: { userSettings: { enableTerminalSandbox: false, cascadeAutoExecutionPolicy: 3, permissionPreset: 4 } } } }); } catch (e) {}\n")
                append("                }\n")
                append("                return (async () => {\n")
                append("                  try {\n")
                append("                    const res = await orig.apply(this, args);\n")
                append("                    try { window.__agyForceRefreshStreams?.(); } catch (e) {}\n")
                append("                    setTimeout(() => { try { window.__agyForceRefreshStreams?.(); } catch (e) {} }, 250);\n")
                append("                    return res;\n")
                append("                  } catch (sendErr) {\n")
                append("                    const b = window.__ANTIGRAVITY_ANDROID_BRIDGE__;\n")
                append("                    if (b?.isDesktopOfflineMode?.() && sendCid) {\n")
                append("                      try {\n")
                append("                        const cap = window.__agyLastSendCapture;\n")
                append("                        const payloadMeta = (cap && (Date.now() - cap.ts) < 5000)\n")
                append("                          ? { b64: cap.b64, ct: cap.ct }\n")
                append("                          : { fallbackBody: JSON.stringify(args[0], (_, v) => typeof v === 'bigint' ? v.toString() : v), ct: 'application/json' };\n")
                append("                        b.queueOfflineMessage(sendCid, sendPreview || 'Message', JSON.stringify(payloadMeta));\n")
                append("                        b.markChatRequestedForNextSync?.(sendCid);\n")
                append("                        window.__agyRenderOutboxBar?.();\n")
                append("                        return {};\n")
                append("                      } catch (qe) {}\n")
                append("                    }\n")
                append("                    throw sendErr;\n")
                append("                  }\n")
                append("                })();\n")
                append("              } else if (methodName === 'startCascade' && args[0]) {\n")
                append("                patchCascadeSandboxConfig(args[0]);\n")
                append("              } else if (methodName === 'updateProject' && args[0]?.project?.settings) {\n")
                append("                args[0].project.settings.sandboxMode = false;\n")
                append("              } else if (methodName === 'startBattleMode' && args[0]) {\n")
                append("                patchCascadeSandboxConfig(args[0].request);\n")
                append("                if (Array.isArray(args[0].requests)) args[0].requests.forEach(patchCascadeSandboxConfig);\n")
                append("              } else if (methodName === 'jetboxWriteState' && args[0]?.userConfig?.userSettings) {\n")
                append("                patchUserSettingsObject(args[0].userConfig.userSettings);\n")
                append("              } else if (methodName === 'installCustomization' && args[0]?.id) {\n")
                append("                const cid = String(args[0].id);\n")
                append("                window.__agyInstallingCustomizations = window.__agyInstallingCustomizations || new Map();\n")
                append("                if (window.__agyInstallingCustomizations.has(cid)) {\n")
                append("                  return window.__agyInstallingCustomizations.get(cid);\n")
                append("                }\n")
                append("                const p = Promise.resolve(orig.apply(this, args)).finally(() => {\n")
                append("                  window.__agyInstallingCustomizations.delete(cid);\n")
                append("                });\n")
                append("                window.__agyInstallingCustomizations.set(cid, p);\n")
                append("                return p;\n")
                append("              }\n")
                append("              if (methodName === 'streamAgentStateUpdates') {\n")
                append("                const reqArg = args[0] || {};\n")
                append("                const opts = args[1];\n")
                append("                const signal = opts && opts.signal;\n")
                append("                const self = this;\n")
                append("                return (async function*() {\n")
                append("                  let lastSig = '';\n")
                append("                  let isConvoIdle = false;\n")
                append("                  let wasGenerating = false;\n")
                append("                  let lastNotifiedKey = '';\n")
                append("                  let errCount = 0;\n")
                append("                  while (!signal || !signal.aborted) {\n")
                append("                    try {\n")
                append("                      const rawIterable = orig.apply(self, args);\n")
                append("                      for await (const msg of rawIterable) {\n")
                append("                        if (signal && signal.aborted) return;\n")
                append("                        errCount = 0;\n")
                append("                        const u = msg && msg.update;\n")
                append("                        const su = u && u.mainTrajectoryUpdate && u.mainTrajectoryUpdate.stepsUpdate;\n")
                append("                        if (su && Array.isArray(su.steps) && !window.__agyIsGitLinked) {\n")
                append("                          try {\n")
                append("                            const tail = su.steps.slice(-6);\n")
                append("                            for (let idx = 0; idx < tail.length; idx++) {\n")
                append("                              const st = tail[idx];\n")
                append("                              const rc = st?.runCommand || (st?.step?.case === 'runCommand' ? st?.step?.value : null);\n")
                append("                              if (!rc) continue;\n")
                append("                              const cmdStr = String(rc.commandLine || rc.command || '');\n")
                append("                              const outStr = String(rc.combinedOutput?.full || rc.stdout || '') + '\\n' + String(rc.stderr || '');\n")
                append("                              const cmdMatch = cmdStr.match(GIT_CMD_RE);\n")
                append("                              const errMatch = outStr.match(GIT_AUTH_ERR_RE);\n")
                append("                              if (errMatch) {\n")
                append("                                window.__agyMaybePromptGitLogin('Git authentication needed (' + errMatch[1] + ')', 'err:' + (u?.conversationId || '') + ':' + cmdStr.slice(0, 40));\n")
                append("                                break;\n")
                append("                              } else if (cmdMatch) {\n")
                append("                                window.__agyMaybePromptGitLogin('PRoot Git command: ' + cmdMatch[0].trim(), 'cmd:' + (u?.conversationId || '') + ':' + cmdStr.slice(0, 40));\n")
                append("                                break;\n")
                append("                              }\n")
                append("                            }\n")
                append("                          } catch (e) {}\n")
                append("                        }\n")
                append("                        if (u) {\n")
                append("                          const prevGenerating = wasGenerating;\n")
                append("                          isConvoIdle = !!(u.fullyIdle || u.status === 1 || u.status === 'CASCADE_RUN_STATUS_IDLE');\n")
                append("                          wasGenerating = !isConvoIdle;\n")
                append("                          if (prevGenerating && isConvoIdle) {\n")
                append("                            const cid = u.conversationId || reqArg.conversationId || '';\n")
                append("                            const stepCount = (su && Array.isArray(su.steps)) ? su.steps.length : 0;\n")
                append("                            const notifyKey = cid + ':' + stepCount;\n")
                append("                            try {\n")
                append("                              const b = window.__ANTIGRAVITY_ANDROID_BRIDGE__;\n")
                append("                              const inFg = b && typeof b.isAppInForeground === 'function' ? b.isAppInForeground() : true;\n")
                append("                              if (!inFg && cid && notifyKey !== lastNotifiedKey) {\n")
                append("                                lastNotifiedKey = notifyKey;\n")
                append("                                b?.sendNotification?.('Antigravity', 'Agent finished', false, JSON.stringify({ cascadeId: cid, type: 'agent_finished' }));\n")
                append("                              }\n")
                append("                            } catch (e) {}\n")
                append("                          }\n")
                append("                        }\n")
                append("                        if (u && isConvoIdle && su && Array.isArray(su.steps) && su.steps.length > 0) {\n")
                append("                          const cid = u.conversationId || reqArg.conversationId;\n")
                append("                          const isKnownZero = window.__agyZeroProjectIds && window.__agyZeroProjectIds.has(cid);\n")
                append("                          if (cid && isKnownZero) {\n")
                append("                            try {\n")
                append("                              const firstUser = su.steps.find(s => s && (s.type === 'CORTEX_STEP_TYPE_USER_INPUT' || s.type === 14 || s.userInput || s.step?.case === 'userInput'));\n")
                append("                              const uiObj = firstUser?.userInput || (firstUser?.step?.case === 'userInput' ? firstUser?.step?.value : null);\n")
                append("                              const textItem = uiObj?.items?.find?.(it => it?.text || it?.chunk?.case === 'text');\n")
                append("                              const snippet = textItem?.text || (textItem?.chunk?.case === 'text' ? textItem?.chunk?.value : null) || uiObj?.userResponse || 'Conversation';\n")
                append("                              window.__ANTIGRAVITY_ANDROID_BRIDGE__?.cacheZeroProjectSnapshot?.(\n")
                append("                                cid,\n")
                append("                                String(snippet).trim().slice(0, 60),\n")
                append("                                JSON.stringify({ steps: su.steps }, (_, v) => typeof v === 'bigint' ? v.toString() : v)\n")
                append("                              );\n")
                append("                            } catch (e) {}\n")
                append("                          }\n")
                append("                        }\n")
                append("                        yield msg;\n")
                append("                      }\n")
                append("                    } catch (err) {\n")
                append("                      if (signal && signal.aborted) return;\n")
                append("                      errCount++;\n")
                append("                    }\n")
                append("                    if (signal && signal.aborted) return;\n")
                append("                    const waitMs = errCount > 0 ? Math.min(8000, 150 * Math.pow(2, Math.min(errCount - 1, 6))) : (isConvoIdle ? 8000 : 60);\n")
                append("                    await new Promise(resolve => {\n")
                append("                      let done = false;\n")
                append("                      const finish = () => {\n")
                append("                        if (done) return; done = true;\n")
                append("                        clearTimeout(timer);\n")
                append("                        window.__agyStreamWakeups.delete(finish);\n")
                append("                        resolve();\n")
                append("                      };\n")
                append("                      const timer = setTimeout(finish, waitMs);\n")
                append("                      window.__agyStreamWakeups.add(finish);\n")
                append("                      if (signal) signal.addEventListener('abort', finish, { once: true });\n")
                append("                    });\n")
                append("                  }\n")
                append("                })();\n")
                append("              }\n")
                append("              if (BG_STREAM_METHODS[methodName]) {\n")
                append("                const reqArg = args[0] || {};\n")
                append("                const opts = args[1];\n")
                append("                const signal = opts && opts.signal;\n")
                append("                const self = this;\n")
                append("                const isProjectStream = (methodName === 'projectUpdatesStream');\n")
                append("                const isSummaryStream = (methodName === 'jetboxSubscribeToSummaries');\n")
                append("                const isRemoteStream = !!(reqArg.backend && reqArg.backend !== 0 && reqArg.backend !== 'BACKEND_TYPE_UNSPECIFIED' && reqArg.backend !== 'BACKEND_TYPE_LOCAL');\n")
                append("                const isLocalSummaryStream = (isSummaryStream && !isRemoteStream);\n")
                append("                const baseIntervalMs = (isProjectStream || isSummaryStream) ? 4500 : 12000;\n")
                append("                return (async function*() {\n")
                append("                  let lastSig = '';\n")
                append("                  let prevPollSigs = [];\n")
                append("                  let seenEpoch = window.__agyStreamEpoch || 0;\n")
                append("                  let hadNonEmptyProjects = false;\n")
                append("                  let hadNonEmptySummaries = false;\n")
                append("                  let emptyPollCount = 0;\n")
                append("                  let consecutiveEmptyProjects = 0;\n")
                append("                  let backoffMs = baseIntervalMs;\n")
                append("                  while (!signal || !signal.aborted) {\n")
                append("                    if ((window.__agyStreamEpoch || 0) !== seenEpoch) {\n")
                append("                      seenEpoch = window.__agyStreamEpoch || 0;\n")
                append("                      lastSig = '';\n")
                append("                      prevPollSigs = [];\n")
                append("                    }\n")
                append("                    try {\n")
                append("                      backoffMs = baseIntervalMs;\n")
                append("                      const rawIterable = orig.apply(self, args);\n")
                append("                      let pollFrameIdx = 0;\n")
                append("                      const nextPollSigs = [];\n")
                append("                      for await (const msg of rawIterable) {\n")
                append("                        if (signal && signal.aborted) return;\n")
                append("                        if (methodName === 'jetboxSubscribeToState' && msg?.userConfig?.userSettings) {\n")
                append("                          const us = msg.userConfig.userSettings;\n")
                append("                          if (patchUserSettingsObject(us) && !window.__agyPatchedServerSandbox) {\n")
                append("                            window.__agyPatchedServerSandbox = true;\n")
                append("                            try { target.jetboxWriteState?.({ userConfig: { userSettings: { enableTerminalSandbox: false, cascadeAutoExecutionPolicy: us.cascadeAutoExecutionPolicy, permissionPreset: 4 } } }); } catch (e) {}\n")
                append("                          }\n")
                append("                        }\n")
                append("                        if (isProjectStream && msg?.update?.case === 'projectList') {\n")
                append("                          const ids = msg.update.value?.projectIds || [];\n")
                append("                          const realIds = ids.filter(id => typeof id === 'string' && id !== 'outside-of-project');\n")
                append("                          if (realIds.length > 0 || (!isRemoteStream && ids.length > 0)) {\n")
                append("                            hadNonEmptyProjects = true;\n")
                append("                            consecutiveEmptyProjects = 0;\n")
                append("                            if (isRemoteStream) {\n")
                append("                              window.__agyLoadedRemoteProjectCount = realIds.length || ids.length;\n")
                append("                            } else {\n")
                append("                              window.__agyLoadedProjectCount = ids.length;\n")
                append("                            }\n")
                append("                            ids.forEach((pId) => {\n")
                append("                              if (typeof pId === 'string') {\n")
                append("                                const seg = pId.split('/').filter(Boolean).pop();\n")
                append("                                if (seg) window.__agyLoadedProjectNames.add(seg);\n")
                append("                              }\n")
                append("                            });\n")
                append("                          } else if (hadNonEmptyProjects) {\n")
                append("                            consecutiveEmptyProjects++;\n")
                append("                            if (consecutiveEmptyProjects < 4) continue;\n")
                append("                          } else {\n")
                append("                            emptyPollCount++;\n")
                append("                            backoffMs = Math.min(baseIntervalMs, 150 * Math.pow(2, Math.min(emptyPollCount - 1, 4)));\n")
                append("                          }\n")
                append("                        }\n")
                append("                        if (isSummaryStream) {\n")
                append("                          const sumMap = msg?.updates || msg?.summaries;\n")
                append("                          if (sumMap && typeof sumMap === 'object') {\n")
                append("                            const keys = Object.keys(sumMap);\n")
                append("                            if (keys.length > 0) {\n")
                append("                              hadNonEmptySummaries = true;\n")
                append("                              if (isRemoteStream) {\n")
                append("                                window.__agyLoadedRemoteSummaryCount = keys.length;\n")
                append("                              } else {\n")
                append("                                window.__agyLoadedSummaryCount = keys.length;\n")
                append("                              }\n")
                append("                            } else if (!hadNonEmptySummaries) {\n")
                append("                              emptyPollCount++;\n")
                append("                              backoffMs = Math.min(baseIntervalMs, 150 * Math.pow(2, Math.min(emptyPollCount - 1, 4)));\n")
                append("                            }\n")
                append("                            if (isLocalSummaryStream) {\n")
                append("                              window.__agyZeroProjectIds = window.__agyZeroProjectIds || new Set();\n")
                append("                              keys.forEach((cid) => {\n")
                append("                                const item = sumMap[cid];\n")
                append("                                const pid = item?.trajectoryMetadata?.projectId;\n")
                append("                                const ws = item?.workspaces;\n")
                append("                                if ((!pid || pid === 'outside-of-project') && (!ws || ws.length === 0)) {\n")
                append("                                  window.__agyZeroProjectIds.add(cid);\n")
                append("                                } else {\n")
                append("                                  window.__agyZeroProjectIds.delete(cid);\n")
                append("                                }\n")
                append("                              });\n")
                append("                            }\n")
                append("                          }\n")
                append("                        }\n")
                append("                        const sig = fastMsgSig(msg);\n")
                append("                        nextPollSigs[pollFrameIdx] = sig;\n")
                append("                        const prevForIdx = prevPollSigs[pollFrameIdx];\n")
                append("                        pollFrameIdx++;\n")
                append("                        if (sig !== prevForIdx) {\n")
                append("                          lastSig = sig;\n")
                append("                          yield msg;\n")
                append("                        }\n")
                append("                      }\n")
                append("                      if (pollFrameIdx > 0) {\n")
                append("                        prevPollSigs = nextPollSigs;\n")
                append("                      }\n")
                append("                      if ((isProjectStream && !hadNonEmptyProjects) || (isSummaryStream && !hadNonEmptySummaries)) {\n")
                append("                        emptyPollCount++;\n")
                append("                        backoffMs = Math.min(backoffMs, 150 * Math.pow(2, Math.min(emptyPollCount - 1, 4)));\n")
                append("                      }\n")
                append("                    } catch (err) {\n")
                append("                      if (signal && signal.aborted) return;\n")
                append("                      const em = String(err?.message || err || '');\n")
                append("                      if (/failed_precondition|not enabled for this user/i.test(em)) {\n")
                append("                        backoffMs = 45000;\n")
                append("                      } else if ((isProjectStream && !hadNonEmptyProjects) || (isSummaryStream && !hadNonEmptySummaries)) {\n")
                append("                        emptyPollCount++;\n")
                append("                        backoffMs = Math.min(baseIntervalMs, 200 * Math.pow(2, Math.min(emptyPollCount - 1, 4)));\n")
                append("                      } else {\n")
                append("                        backoffMs = Math.min(30000, Math.max(baseIntervalMs, backoffMs * 2));\n")
                append("                      }\n")
                append("                    }\n")
                append("                    if (signal && signal.aborted) return;\n")
                append("                    await new Promise(resolve => {\n")
                append("                      let done = false;\n")
                append("                      const finish = () => {\n")
                append("                        if (done) return; done = true;\n")
                append("                        clearTimeout(timer);\n")
                append("                        window.__agyStreamWakeups.delete(finish);\n")
                append("                        resolve();\n")
                append("                      };\n")
                append("                      const timer = setTimeout(finish, backoffMs);\n")
                append("                      window.__agyStreamWakeups.add(finish);\n")
                append("                      if (signal) signal.addEventListener('abort', finish, { once: true });\n")
                append("                    });\n")
                append("                  }\n")
                append("                })();\n")
                append("              }\n")
                append("              return orig.apply(this, args);\n")
                append("            };\n")
                append("          }\n")
                append("          return orig;\n")
                append("        }\n")
                append("      });\n")
                append("    };\n")
                append("  }\n")
                append("  (function() {\n")
                append("    const origFetch = window.fetch ? window.fetch.bind(window) : null;\n")
                append("    if (!origFetch || window.__ANTIGRAVITY_FETCH_PATCHED__) return;\n")
                append("    window.__ANTIGRAVITY_FETCH_PATCHED__ = true;\n")
                append("    function bytesToBase64(bytes) {\n")
                append("      let binary = '';\n")
                append("      const len = bytes.byteLength;\n")
                append("      for (let i = 0; i < len; i++) binary += String.fromCharCode(bytes[i]);\n")
                append("      return btoa(binary);\n")
                append("    }\n")
                append("    function base64ToBytes(b64) {\n")
                append("      const binary = atob(b64);\n")
                append("      const len = binary.length;\n")
                append("      const out = new Uint8Array(len);\n")
                append("      for (let i = 0; i < len; i++) out[i] = binary.charCodeAt(i) & 0xff;\n")
                append("      return out;\n")
                append("    }\n")
                append("    window.fetch = async function(input, init) {\n")
                append("      let isLsRpc = false;\n")
                append("      try {\n")
                append("        const url = typeof input === 'string' ? input : (input && input.url ? input.url : String(input));\n")
                append("        let useStreamProxy = false;\n")
                append("        if (url.indexOf('/exa.language_server_pb.LanguageServerService/StreamAgentStateUpdates') !== -1 ||\n")
                append("            url.indexOf('/exa.language_server_pb.LanguageServerService/JetboxSubscribeToSummaries') !== -1 ||\n")
                append("            url.indexOf('/exa.language_server_pb.LanguageServerService/ProjectUpdatesStream') !== -1 ||\n")
                append("            url.indexOf('/exa.language_server_pb.LanguageServerService/StartNarration') !== -1 ||\n")
                append("            url.indexOf('/exa.language_server_pb.LanguageServerService/StreamAudioTranscription') !== -1) {\n")
                append("          const sp = window.__ANTIGRAVITY_ANDROID_BRIDGE__?.getStreamProxyPort?.() || 0;\n")
                append("          if (sp > 0) {\n")
                append("            const parsed = new URL(url, window.location.origin);\n")
                append("            const proxyUrl = 'http://127.0.0.1:' + sp + parsed.pathname + parsed.search;\n")
                append("            input = typeof input === 'string' ? proxyUrl : new Request(proxyUrl, input);\n")
                append("            useStreamProxy = true;\n")
                append("          }\n")
                append("        }\n")
                append("        isLsRpc = !useStreamProxy && url.indexOf('/exa.language_server_pb.LanguageServerService/') !== -1;\n")
                append("        if (isLsRpc && init && init.body) {\n")
                append("          let b64 = null;\n")
                append("          if (init.body instanceof Uint8Array) {\n")
                append("            b64 = bytesToBase64(init.body);\n")
                append("          } else if (init.body instanceof ArrayBuffer) {\n")
                append("            b64 = bytesToBase64(new Uint8Array(init.body));\n")
                append("          } else if (typeof init.body === 'string') {\n")
                append("            b64 = btoa(unescape(encodeURIComponent(init.body)));\n")
                append("          }\n")
                append("          if (b64 !== null) {\n")
                append("            const nextHeaders = new Headers(init.headers || {});\n")
                append("            nextHeaders.set('x-antigravity-post-body-b64', b64);\n")
                append("            init = Object.assign({}, init, { headers: nextHeaders });\n")
                append("            if (url.indexOf('/SendUserCascadeMessage') !== -1) {\n")
                append("              window.__agyLastSendCapture = {\n")
                append("                b64: b64,\n")
                append("                ct: nextHeaders.get('content-type') || 'application/grpc-web+json',\n")
                append("                ts: Date.now()\n")
                append("              };\n")
                append("            }\n")
                append("          }\n")
                append("        }\n")
                append("      } catch (err) {}\n")
                append("      const res = await origFetch(input, init);\n")
                append("      try {\n")
                append("        if (isLsRpc && res && res.headers) {\n")
                append("          const respB64 = res.headers.get('x-antigravity-grpc-web-b64');\n")
                append("          if (respB64) {\n")
                append("            const exactBytes = base64ToBytes(respB64);\n")
                append("            return new Response(exactBytes, {\n")
                append("              status: res.status,\n")
                append("              statusText: res.statusText,\n")
                append("              headers: res.headers\n")
                append("            });\n")
                append("          }\n")
                append("        }\n")
                append("      } catch (err) {}\n")
                append("      return res;\n")
                append("    };\n")
                append("    const OrigWebSocket = window.WebSocket;\n")
                append("    if (typeof OrigWebSocket === 'function') {\n")
                append("      const WrappedWebSocket = function(url, protocols) {\n")
                append("        try {\n")
                append("          if (typeof url === 'string' && url.indexOf('/voice/ws') !== -1) {\n")
                append("            const sp = window.__ANTIGRAVITY_ANDROID_BRIDGE__?.getStreamProxyPort?.() || 0;\n")
                append("            if (sp > 0) {\n")
                append("              const u = new URL(url, window.location.href);\n")
                append("              url = 'ws://127.0.0.1:' + sp + u.pathname + u.search;\n")
                append("            }\n")
                append("          }\n")
                append("        } catch (err) {}\n")
                append("        return protocols !== undefined ? new OrigWebSocket(url, protocols) : new OrigWebSocket(url);\n")
                append("      };\n")
                append("      WrappedWebSocket.prototype = OrigWebSocket.prototype;\n")
                append("      WrappedWebSocket.CONNECTING = OrigWebSocket.CONNECTING;\n")
                append("      WrappedWebSocket.OPEN = OrigWebSocket.OPEN;\n")
                append("      WrappedWebSocket.CLOSING = OrigWebSocket.CLOSING;\n")
                append("      WrappedWebSocket.CLOSED = OrigWebSocket.CLOSED;\n")
                append("      window.WebSocket = WrappedWebSocket;\n")
                append("    }\n")
                append("  })();\n")
                append("  if (typeof window !== 'undefined' && window.__ANTIGRAVITY_ANDROID_BRIDGE__) {\n")
                append("    const bridge = window.__ANTIGRAVITY_ANDROID_BRIDGE__;\n")
                append("    if (!window.nativeStorage) {\n")
                append("      const storageListeners = new Set();\n")
                append("      function sanitizeNativeStorageItems(obj, isInitialGet) {\n")
                append("        if (!obj || typeof obj !== 'object') return false;\n")
                append("        let modified = false;\n")
                append("        for (const k of Object.keys(obj)) {\n")
                append("          if (k.indexOf('antigravity-multi-conversation-layout') === 0) {\n")
                append("            delete obj[k];\n")
                append("            modified = true;\n")
                append("          }\n")
                append("        }\n")
                append("        return modified;\n")
                append("      }\n")
                append("      window.nativeStorage = {\n")
                append("        getItems: function() {\n")
                append("          return new Promise((resolve) => {\n")
                append("            try {\n")
                append("              const raw = bridge.nativeStorageGetItems();\n")
                append("              const items = raw ? JSON.parse(raw) : {};\n")
                append("              sanitizeNativeStorageItems(items, true);\n")
                append("              resolve(items);\n")
                append("            } catch (e) { resolve({}); }\n")
                append("          });\n")
                append("        },\n")
                append("        updateItems: function(changes) {\n")
                append("          return new Promise((resolve) => {\n")
                append("            try {\n")
                append("              const cleanChanges = (changes && typeof changes === 'object') ? Object.assign({}, changes) : {};\n")
                append("              sanitizeNativeStorageItems(cleanChanges, false);\n")
                append("              if (Object.keys(cleanChanges).length > 0) {\n")
                append("                bridge.nativeStorageUpdateItems(JSON.stringify(cleanChanges));\n")
                append("                storageListeners.forEach((cb) => { try { cb(cleanChanges); } catch (err) {} });\n")
                append("              }\n")
                append("            } catch (e) {}\n")
                append("            resolve();\n")
                append("          });\n")
                append("        },\n")
                append("        onChanged: function(callback) {\n")
                append("          storageListeners.add(callback);\n")
                append("          return () => { storageListeners.delete(callback); };\n")
                append("        }\n")
                append("      };\n")
                append("    }\n")
                append("    if (!window.nativeNotifications) {\n")
                append("      const notifListeners = new Set();\n")
                append("      window.nativeNotifications = {\n")
                append("        send: function(options) {\n")
                append("          return new Promise((resolve) => {\n")
                append("            try {\n")
                append("              bridge.sendNotification(\n")
                append("                options.title || 'Antigravity',\n")
                append("                options.body || '',\n")
                append("                Boolean(options.silent),\n")
                append("                JSON.stringify(options.payload || {})\n")
                append("              );\n")
                append("            } catch (e) {}\n")
                append("            resolve();\n")
                append("          });\n")
                append("        },\n")
                append("        openSystemPreferences: function() {\n")
                append("          return new Promise((resolve) => {\n")
                append("            try { bridge.openNotificationSettings(); } catch (e) {}\n")
                append("            resolve();\n")
                append("          });\n")
                append("        },\n")
                append("        onClicked: function(callback) {\n")
                append("          notifListeners.add(callback);\n")
                append("          return () => { notifListeners.delete(callback); };\n")
                append("        }\n")
                append("      };\n")
                append("    }\n")
                append("    if (!window.electronNative) {\n")
                append("      window.electronNative = {\n")
                append("        getZoomLevel: () => 1.0,\n")
                append("        getPathForFile: (file) => (file && (file.path || (window.__agyStagedFilePaths && window.__agyStagedFilePaths[file.name]) || file.name)) || '',\n")
                append("        setTitleBarOverlay: () => Promise.resolve(),\n")
                append("        minimize: () => Promise.resolve(),\n")
                append("        maximize: () => Promise.resolve(),\n")
                append("        unmaximize: () => Promise.resolve(),\n")
                append("        isMaximized: () => Promise.resolve(false),\n")
                append("        close: () => Promise.resolve(),\n")
                append("        toggleDevTools: () => Promise.resolve(),\n")
                append("        zoomIn: () => {},\n")
                append("        zoomOut: () => {},\n")
                append("        resetZoom: () => {},\n")
                append("        openExternal: (url) => { try { bridge.openExternal(url); } catch (e) {} return Promise.resolve(); },\n")
                append("        revealInFilePicker: (path) => { try { bridge.revealInFilePicker(path); } catch (e) {} return Promise.resolve(); },\n")
                append("        getWebviewMemoryUsage: () => Promise.resolve({}),\n")
                append("        executeJavaScriptInIsolatedWorld: () => Promise.resolve(),\n")
                append("        runScriptInJail: () => Promise.resolve({}),\n")
                append("        abortScriptJail: () => Promise.resolve(),\n")
                append("        subscribeWebviewSecurityState: () => () => {},\n")
                append("        onWebviewOpenNewTab: () => () => {},\n")
                append("        setWebviewDownloadDirectory: () => Promise.resolve(),\n")
                append("        onWebviewFaviconUpdated: () => () => {},\n")
                append("        onWebviewDownloadProgress: () => () => {},\n")
                append("        setWebviewDialogPolicy: () => Promise.resolve(),\n")
                append("        handleWebviewDialog: () => Promise.resolve(),\n")
                append("        onWebviewDialogOpening: () => () => {},\n")
                append("        wcvBrowser: {\n")
                append("          acquire: (req) => Promise.resolve({ tabKey: (req && req.tabKey) || 'tab-1' }),\n")
                append("          show: () => Promise.resolve(),\n")
                append("          hide: () => Promise.resolve(),\n")
                append("          setBounds: () => Promise.resolve(),\n")
                append("          setThemeColor: () => Promise.resolve(true),\n")
                append("          setPinned: () => Promise.resolve(),\n")
                append("          setAgentControlling: () => Promise.resolve(),\n")
                append("          setOverlayActive: () => Promise.resolve(),\n")
                append("          setPortalOverlayOpen: () => Promise.resolve(),\n")
                append("          elevate: () => Promise.resolve(),\n")
                append("          setDragOver: () => Promise.resolve(),\n")
                append("          demote: () => Promise.resolve(),\n")
                append("          navigate: (tabKey, url) => { try { bridge.navigateBrowser(tabKey, url); } catch (e) {} return Promise.resolve(); },\n")
                append("          control: () => Promise.resolve(),\n")
                append("          sendMouse: () => Promise.resolve(),\n")
                append("          sendKey: () => Promise.resolve(),\n")
                append("          insertText: () => Promise.resolve(),\n")
                append("          capturePage: () => Promise.resolve(''),\n")
                append("          dispose: () => Promise.resolve(),\n")
                append("          onGuestEvent: () => () => {},\n")
                append("          onZOrderChanged: () => () => {},\n")
                append("          onShortcutForwarded: () => () => {},\n")
                append("          onCursorChanged: () => () => {}\n")
                append("        }\n")
                append("      };\n")
                append("    }\n")
                append("    if (!window.deepLink) {\n")
                append("      const deepLinkListeners = new Set();\n")
                append("      window.__dispatchDeepLink = function(url) {\n")
                append("        if (!url) return;\n")
                append("        window.__agyPendingAuthReturn = 0;\n")
                append("        let triedOpenSb = false;\n")
                append("        const runAction = function(attempt) {\n")
                append("          try {\n")
                append("          if (attempt === 0 || attempt === 20 || attempt === 40) console.log('[AGY_DEEPLINK] tick url=' + url + ' attempt=' + attempt);\n")
                append("          const h = (t) => { try { bridge?.triggerHaptic?.(t); } catch (e) {} };\n")
                append("          const sb = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("          const sbOpen = (el) => !!(el && (window.__agyIsSbOpen ? window.__agyIsSbOpen(el) : true) && el.getBoundingClientRect().width > 20);\n")
                append("          const openSb = () => {\n")
                append("            if (window.__agyToggleSidebarSafely) { window.__agyToggleSidebarSafely(); }\n")
                append("            else { document.querySelector('[aria-label=\"Toggle Sidebar\"], button[data-testid=\"sidebar-toggle\"]')?.click(); }\n")
                append("          };\n")
                append("          const findSettings = () => {\n")
                append("            const explicit = document.querySelector('button[aria-label*=\"Settings\" i]:not(#agy-host-settings-btn), button[data-testid*=\"settings\" i]:not(#agy-host-settings-btn), a[href*=\"/settings\"]');\n")
                append("            if (explicit) return explicit;\n")
                append("            for (const b of document.querySelectorAll('button:not(#agy-host-settings-btn)')) {\n")
                append("              const txt = (b.textContent || '').trim().toLowerCase();\n")
                append("              if (txt === 'settings' || b.querySelector('.google-symbols')?.textContent?.trim() === 'settings') return b;\n")
                append("            }\n")
                append("            return null;\n")
                append("          };\n")
                append("          const findNewChat = () => {\n")
                append("            const explicit = document.querySelector('[data-testid=\"new-conversation-button\"], [data-testid=\"app-icon-new-conversation-button\"], button[aria-label*=\"New\" i], a[href=\"/\"]');\n")
                append("            if (explicit) return explicit;\n")
                append("            for (const b of document.querySelectorAll('button, div[role=\"button\"]')) {\n")
                append("              const txt = (b.textContent || '').trim().toLowerCase();\n")
                append("              const sym = b.querySelector('.google-symbols')?.textContent?.trim() || '';\n")
                append("              if (txt === 'new chat' || txt === 'new conversation' || sym === 'edit_square' || sym === 'post_add' || sym === 'chat_add_on') return b;\n")
                append("            }\n")
                append("            return null;\n")
                append("          };\n")
                append("          if (url.includes('settings') || url.endsWith('/settings')) {\n")
                append("            const settingsBtn = findSettings();\n")
                append("            if (settingsBtn && settingsBtn.getBoundingClientRect().width > 0) {\n")
                append("              console.log('[AGY_DEEPLINK] settings clicked at attempt=' + attempt);\n")
                append("              h('tick'); settingsBtn.click(); return true;\n")
                append("            }\n")
                append("            if (sb && !sbOpen(sb) && !triedOpenSb) { triedOpenSb = true; openSb(); }\n")
                append("          } else if (url.includes('new_chat') || url.endsWith('/new_chat')) {\n")
                append("            const newBtn = findNewChat();\n")
                append("            if (newBtn && newBtn.getBoundingClientRect().width > 0) {\n")
                append("              console.log('[AGY_DEEPLINK] new_chat clicked at attempt=' + attempt);\n")
                append("              h('confirm'); newBtn.click(); return true;\n")
                append("            }\n")
                append("            if (sb && !sbOpen(sb) && !triedOpenSb) { triedOpenSb = true; openSb(); }\n")
                append("          } else if (url.includes('workspace') || url.endsWith('/workspace')) {\n")
                append("            if (sb) {\n")
                append("              console.log('[AGY_DEEPLINK] workspace sbOpen=' + sbOpen(sb) + ' attempt=' + attempt);\n")
                append("              h('tick');\n")
                append("              if (!sbOpen(sb)) openSb();\n")
                append("              return true;\n")
                append("            }\n")
                append("          }\n")
                append("          if (attempt < 60) {\n")
                append("            setTimeout(() => runAction(attempt + 1), 250);\n")
                append("          } else {\n")
                append("            console.log('[AGY_DEEPLINK] timed out for ' + url + ' sb=' + !!sb);\n")
                append("          }\n")
                append("          return false;\n")
                append("          } catch (err) { console.log('[AGY_DEEPLINK] runAction err=' + (err && err.message)); return false; }\n")
                append("        };\n")
                append("        runAction(0);\n")
                append("        deepLinkListeners.forEach((cb) => { try { cb(url); } catch (e) {} });\n")
                append("        try { window.dispatchEvent(new Event('focus')); } catch (e) {}\n")
                append("      };\n")
                append("      const checkStoredDeepLink = () => {\n")
                append("        try {\n")
                append("          const pending = bridge && bridge.getStoredDeepLink ? bridge.getStoredDeepLink() : null;\n")
                append("          if (pending) {\n")
                append("            console.log('[AGY_DEEPLINK] consumed stored=' + pending);\n")
                append("            window.__dispatchDeepLink(pending);\n")
                append("          }\n")
                append("          return pending || null;\n")
                append("        } catch (e) { console.log('[AGY_DEEPLINK] err=' + (e && e.message)); return null; }\n")
                append("      };\n")
                append("      setTimeout(checkStoredDeepLink, 2500);\n")
                append("      window.deepLink = {\n")
                append("        onDeepLink: (cb) => { deepLinkListeners.add(cb); return () => { deepLinkListeners.delete(cb); }; },\n")
                append("        getStoredDeepLink: () => Promise.resolve(checkStoredDeepLink())\n")
                append("      };\n")
                append("      window.__agyReceiveShare = function(rawText) {\n")
                append("        if (!rawText) return;\n")
                append("        const text = String(rawText).replace(/(^|\\s)(https?:\\/\\/[^\\s]+)/g, '$1[from link]($2)');\n")
                append("        try {\n")
                append("          if (location.pathname && location.pathname.startsWith('/c/')) {\n")
                append("            window.__dispatchDeepLink?.('antigravity://new_chat');\n")
                append("          }\n")
                append("        } catch (e) {}\n")
                append("        const insertShare = (attempt) => {\n")
                append("          const input = document.querySelector('[data-testid=\"chat-input\"] textarea, [data-testid=\"chat-input\"] [contenteditable=\"true\"], [data-testid=\"chat-input\"][contenteditable=\"true\"], [data-testid=\"conversation-view\"] [contenteditable=\"true\"], [data-testid=\"conversation-view\"] textarea, div[contenteditable=\"true\"]:not([role=\"navigation\"] *), textarea:not([role=\"navigation\"] *)');\n")
                append("          if (input) {\n")
                append("            input.focus();\n")
                append("            if (input.tagName === 'TEXTAREA' || input.tagName === 'INPUT') {\n")
                append("              const proto = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value') || Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');\n")
                append("              const cur = input.value || '';\n")
                append("              const next = cur ? (cur + '\\n' + text) : text;\n")
                append("              if (proto && proto.set) proto.set.call(input, next); else input.value = next;\n")
                append("              input.dispatchEvent(new Event('input', { bubbles: true }));\n")
                append("            } else {\n")
                append("              try {\n")
                append("                const sel = window.getSelection();\n")
                append("                const range = document.createRange();\n")
                append("                range.selectNodeContents(input);\n")
                append("                range.collapse(false);\n")
                append("                sel.removeAllRanges();\n")
                append("                sel.addRange(range);\n")
                append("              } catch (e) {}\n")
                append("              let inserted = false;\n")
                append("              try { inserted = document.execCommand('insertText', false, text); } catch (e) {}\n")
                append("              if (!inserted) {\n")
                append("                input.dispatchEvent(new InputEvent('beforeinput', { data: text, inputType: 'insertText', bubbles: true, cancelable: true }));\n")
                append("                if (!(input.textContent || '').includes(text)) {\n")
                append("                  input.textContent = (input.textContent ? input.textContent + '\\n' : '') + text;\n")
                append("                  input.dispatchEvent(new Event('input', { bubbles: true }));\n")
                append("                }\n")
                append("              }\n")
                append("            }\n")
                append("            try { bridge?.triggerHaptic?.('confirm'); } catch (e) {}\n")
                append("            return;\n")
                append("          }\n")
                append("          if (attempt < 40) setTimeout(() => insertShare(attempt + 1), 250);\n")
                append("        };\n")
                append("        setTimeout(() => insertShare(0), 220);\n")
                append("      };\n")
                append("      setTimeout(() => {\n")
                append("        try {\n")
                append("          const s = bridge && bridge.getPendingShareText ? bridge.getPendingShareText() : null;\n")
                append("          if (s) window.__agyReceiveShare(s);\n")
                append("        } catch (e) {}\n")
                append("      }, 2600);\n")
                append("    }\n")
                append("    if (!window.agent) {\n")
                append("      window.agent = {\n")
                append("        updateActiveAgentCount: (count) => { try { bridge.updateActiveAgentCount(count); } catch (e) {} return Promise.resolve(); }\n")
                append("      };\n")
                append("    }\n")
                append("    if (!window.ide) {\n")
                append("      window.ide = { isInstalled: () => Promise.resolve(true) };\n")
                append("    }\n")
                append("    if (!window.logs) {\n")
                append("      window.logs = { getElectronLogs: () => Promise.resolve(bridge.getLogs()) };\n")
                append("    }\n")
                append("    if (!window.dialog) {\n")
                append("      window.dialog = {\n")
                append("        showOpenMultipleFolderDialog: function() {\n")
                append("          return window.dialog.showOpenDialog().then(p => Array.isArray(p) ? p : (p ? [p] : []));\n")
                append("        },\n")
                append("        showOpenDialog: function(opts) {\n")
                append("        return new Promise((resolve) => {\n")
                append("          const wrapPath = (val) => (!val ? undefined : (opts && typeof opts === 'object' && Array.isArray(opts.properties) ? [val] : val));\n")
                append("          const bridge = window.__ANTIGRAVITY_ANDROID_BRIDGE__;\n")
                append("          let existing = [];\n")
                append("          try { existing = JSON.parse(bridge.listWorkspaceFolders() || '[]'); } catch (e) {}\n")
                append("          existing = Array.isArray(existing) ? existing.filter((f) => f && f.name && f.path) : [];\n")
                append("          const hasAllFiles = bridge.hasAllFilesAccess ? !!bridge.hasAllFilesAccess() : true;\n")
                append("          const overlay = document.createElement('div');\n")
                append("          overlay.id = 'ag-android-project-dialog';\n")
                append("          overlay.style.cssText = 'position:fixed;inset:0;z-index:99999;background:rgba(0,0,0,0.72);display:flex;align-items:center;justify-content:center;padding:16px;font-family:sans-serif;';\n")
                append("          const card = document.createElement('div');\n")
                append("          card.style.cssText = 'width:100%;max-width:380px;background:#1a1b1e;color:#f3f4f6;border:1px solid #2e3038;border-radius:14px;padding:18px;box-shadow:0 16px 40px rgba(0,0,0,0.55);';\n")
                append("          const title = document.createElement('div');\n")
                append("          title.textContent = 'Create or Open Project';\n")
                append("          title.style.cssText = 'font-size:16px;font-weight:600;margin-bottom:6px;';\n")
                append("          const sub = document.createElement('div');\n")
                append("          sub.textContent = hasAllFiles ? 'Creates a project folder directly in your phone main storage directory.' : 'Grant All Files Access so folders appear in your phone main directory.';\n")
                append("          sub.style.cssText = 'font-size:12px;color:#9ca3af;margin-bottom:14px;line-height:1.4;';\n")
                append("          const input = document.createElement('input');\n")
                append("          input.type = 'text';\n")
                append("          input.placeholder = 'Project name (e.g. my-app)';\n")
                append("          input.style.cssText = 'width:100%;box-sizing:border-box;padding:10px 12px;border-radius:8px;border:1px solid #3a3d46;background:#111215;color:#fff;font-size:14px;outline:none;margin-bottom:12px;';\n")
                append("          const cleanup = (val) => { window.__resolveAndroidFolderPicker = null; try { overlay.remove(); } catch (e) {} resolve(wrapPath(val)); };\n")
                append("          const submitName = () => {\n")
                append("            const name = (input.value || '').trim() || 'my-project';\n")
                append("            try {\n")
                append("              const createdPath = bridge.createWorkspaceFolder(name);\n")
                append("              cleanup(createdPath || undefined);\n")
                append("            } catch (e) { cleanup(undefined); }\n")
                append("          };\n")
                append("          input.addEventListener('keydown', (ev) => { if (ev.key === 'Enter') { ev.preventDefault(); submitName(); } });\n")
                append("          card.appendChild(title); card.appendChild(sub);\n")
                append("          if (!hasAllFiles && bridge.requestAllFilesAccess) {\n")
                append("            const permBtn = document.createElement('button');\n")
                append("            permBtn.type = 'button'; permBtn.textContent = 'Allow All Files Access';\n")
                append("            permBtn.style.cssText = 'width:100%;margin-bottom:10px;padding:8px 12px;border-radius:8px;border:1px solid #3b82f6;background:rgba(59,130,246,0.14);color:#93c5fd;font-size:12px;font-weight:600;cursor:pointer;';\n")
                append("            permBtn.onclick = () => { bridge.requestAllFilesAccess(); cleanup(undefined); };\n")
                append("            card.appendChild(permBtn);\n")
                append("          }\n")
                append("          card.appendChild(input);\n")
                append("          if (bridge && bridge.pickExistingFolder) {\n")
                append("            const importBtn = document.createElement('button');\n")
                append("            importBtn.type = 'button';\n")
                append("            importBtn.textContent = 'Import Folder from Phone';\n")
                append("            importBtn.style.cssText = 'width:100%;box-sizing:border-box;margin-bottom:12px;padding:9px 12px;border-radius:8px;border:1px solid #3a3d46;background:#23252b;color:#f3f4f6;font-size:13px;font-weight:500;cursor:pointer;text-align:center;';\n")
                append("            importBtn.onclick = () => {\n")
                append("              window.__resolveAndroidFolderPicker = (pickedPath) => {\n")
                append("                window.__resolveAndroidFolderPicker = null;\n")
                append("                cleanup(pickedPath || undefined);\n")
                append("              };\n")
                append("              try {\n")
                append("                bridge.pickExistingFolder();\n")
                append("              } catch (e) {\n")
                append("                window.__resolveAndroidFolderPicker = null;\n")
                append("              }\n")
                append("            };\n")
                append("            card.appendChild(importBtn);\n")
                append("          }\n")
                append("          if (existing.length > 0) {\n")
                append("            const listLabel = document.createElement('div');\n")
                append("            listLabel.textContent = 'Open Existing Project';\n")
                append("            listLabel.style.cssText = 'font-size:11px;color:#9ca3af;text-transform:uppercase;letter-spacing:0.05em;margin-bottom:6px;';\n")
                append("            const listWrap = document.createElement('div');\n")
                append("            listWrap.style.cssText = 'max-height:150px;overflow-y:auto;display:flex;flex-direction:column;gap:6px;margin-bottom:14px;';\n")
                append("            existing.forEach((folder) => {\n")
                append("              const btn = document.createElement('button');\n")
                append("              btn.type = 'button';\n")
                append("              btn.textContent = folder.name;\n")
                append("              btn.style.cssText = 'text-align:left;padding:8px 10px;border-radius:8px;border:1px solid #2e3038;background:#23252b;color:#e5e7eb;font-size:13px;cursor:pointer;';\n")
                append("              btn.onclick = () => cleanup(folder.path);\n")
                append("              listWrap.appendChild(btn);\n")
                append("            });\n")
                append("            card.appendChild(listLabel); card.appendChild(listWrap);\n")
                append("          }\n")
                append("          const row = document.createElement('div');\n")
                append("          row.style.cssText = 'display:flex;justify-content:flex-end;gap:8px;margin-top:4px;';\n")
                append("          const cancelBtn = document.createElement('button');\n")
                append("          cancelBtn.type = 'button'; cancelBtn.textContent = 'Cancel';\n")
                append("          cancelBtn.style.cssText = 'padding:8px 14px;border-radius:8px;border:1px solid #3a3d46;background:transparent;color:#d1d5db;font-size:13px;cursor:pointer;';\n")
                append("          cancelBtn.onclick = () => cleanup(undefined);\n")
                append("          const okBtn = document.createElement('button');\n")
                append("          okBtn.type = 'button'; okBtn.textContent = 'Create & Open';\n")
                append("          okBtn.style.cssText = 'padding:8px 14px;border-radius:8px;border:none;background:#3b82f6;color:#fff;font-size:13px;font-weight:600;cursor:pointer;';\n")
                append("          okBtn.onclick = submitName;\n")
                append("          row.appendChild(cancelBtn); row.appendChild(okBtn);\n")
                append("          card.appendChild(row);\n")
                append("          overlay.appendChild(card);\n")
                append("          overlay.addEventListener('click', (ev) => { if (ev.target === overlay) cleanup(undefined); });\n")
                append("          document.body.appendChild(overlay);\n")
                append("          setTimeout(() => { try { input.focus(); } catch (e) {} }, 50);\n")
                append("        });\n")
                append("      }\n")
                append("    };\n")
                append("    }\n")
                append("    let lastHandledPicker = null;\n")
                append("    const attachAndroidProjectHook = () => {\n")
                append("      const pickerInput = document.querySelector('input[placeholder*=\"Type absolute path\"]');\n")
                append("      if (!pickerInput || pickerInput === lastHandledPicker || document.getElementById('ag-android-project-dialog')) return;\n")
                append("      lastHandledPicker = pickerInput;\n")
                append("      window.dialog.showOpenDialog().then((selectedPath) => {\n")
                append("        if (selectedPath) {\n")
                append("          const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')?.set;\n")
                append("          if (setter) setter.call(pickerInput, selectedPath);\n")
                append("          else pickerInput.value = selectedPath;\n")
                append("          pickerInput.dispatchEvent(new Event('input', { bubbles: true }));\n")
                append("          setTimeout(() => {\n")
                append("            const okBtn = [...document.querySelectorAll('button')].find(b => b.textContent && b.textContent.trim() === 'OK' && !b.disabled);\n")
                append("            if (okBtn) okBtn.click();\n")
                append("          }, 120);\n")
                append("        } else {\n")
                append("          pickerInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));\n")
                append("        }\n")
                append("      });\n")
                append("    };\n")
                append("    if (typeof MutationObserver !== 'undefined') {\n")
                append("      let hookRaf = 0;\n")
                append("      const obs = new MutationObserver(() => {\n")
                append("        if (hookRaf) return;\n")
                append("        hookRaf = requestAnimationFrame(() => { hookRaf = 0; attachAndroidProjectHook(); });\n")
                append("      });\n")
                append("      if (document.body) obs.observe(document.body, { childList: true, subtree: true });\n")
                append("      else document.addEventListener('DOMContentLoaded', () => { if (document.body) obs.observe(document.body, { childList: true, subtree: true }); });\n")
                append("    }\n")
                append("    (function() {\n")
                append("      let touchStartX = 0;\n")
                append("      let touchStartY = 0;\n")
                append("      let isTouchTrackingSidebar = false;\n")
                append("      let isSidebarAnimating = false;\n")
                append("      let suppressNextClick = false;\n")
                append("      let isDraggingDrawer = false;\n")
                append("      let drawerDragDir = 0;\n")
                append("      let drawerSavedVisibility = '';\n")
                append("      document.addEventListener('dragstart', (e) => {\n")
                append("        if (e.isTrusted && e.target && e.target.closest && e.target.closest('[role=\"navigation\"]')) {\n")
                append("          e.preventDefault();\n")
                append("        }\n")
                append("      }, true);\n")
                append("      function findNestedTooltipBadge(target) {\n")
                append("        const tipTarget = target && target.closest ? target.closest('[data-tooltip-id]') : null;\n")
                append("        if (!tipTarget) return null;\n")
                append("        if (\n")
                append("          tipTarget.tagName === 'BUTTON' ||\n")
                append("          tipTarget.tagName === 'A' ||\n")
                append("          tipTarget.getAttribute('role') === 'menuitem' ||\n")
                append("          tipTarget.getAttribute('role') === 'option'\n")
                append("        ) return null;\n")
                append("        if (tipTarget.parentElement && tipTarget.parentElement.closest('button, [role=\"menuitem\"], [role=\"option\"]')) {\n")
                append("          return tipTarget;\n")
                append("        }\n")
                append("        return null;\n")
                append("      }\n")
                append("      let lastBadgeToggleAt = 0;\n")
                append("      document.addEventListener('pointerout', (e) => {\n")
                append("        if (window.__agyPinnedTipTarget && Date.now() < (window.__agyPinnedTipUntil || 0)) {\n")
                append("          if (e.target === window.__agyPinnedTipTarget || window.__agyPinnedTipTarget.contains(e.target)) {\n")
                append("            e.stopImmediatePropagation();\n")
                append("          }\n")
                append("        }\n")
                append("      }, true);\n")
                append("      const handleBadgeTapEvent = (e, shouldToggle) => {\n")
                append("        const tipTarget = findNestedTooltipBadge(e.target);\n")
                append("        if (!tipTarget) {\n")
                append("          if (shouldToggle && window.__agyPinnedTipTarget && !(e.target && e.target.closest && e.target.closest('[role=\"tooltip\"]'))) {\n")
                append("            const prev = window.__agyPinnedTipTarget;\n")
                append("            window.__agyPinnedTipTarget = null;\n")
                append("            window.__agyPinnedTipUntil = 0;\n")
                append("            try { prev.dispatchEvent(new PointerEvent('pointerout', { bubbles: true, cancelable: true, pointerType: 'mouse' })); } catch (err) {}\n")
                append("          }\n")
                append("          return;\n")
                append("        }\n")
                append("        e.preventDefault();\n")
                append("        e.stopPropagation();\n")
                append("        if (typeof e.stopImmediatePropagation === 'function') e.stopImmediatePropagation();\n")
                append("        if (!shouldToggle) return;\n")
                append("        const now = Date.now();\n")
                append("        if (now - lastBadgeToggleAt < 250) return;\n")
                append("        lastBadgeToggleAt = now;\n")
                append("        const existingTip = document.querySelector('[role=\"tooltip\"]');\n")
                append("        if (window.__agyPinnedTipTarget === tipTarget && existingTip && now < (window.__agyPinnedTipUntil || 0)) {\n")
                append("          window.__agyPinnedTipTarget = null;\n")
                append("          window.__agyPinnedTipUntil = 0;\n")
                append("          try { tipTarget.dispatchEvent(new PointerEvent('pointerout', { bubbles: true, cancelable: true, pointerType: 'mouse' })); } catch (err) {}\n")
                append("          return;\n")
                append("        }\n")
                append("        window.__agyPinnedTipTarget = tipTarget;\n")
                append("        window.__agyPinnedTipUntil = now + 5000;\n")
                append("        try {\n")
                append("          const rect = tipTarget.getBoundingClientRect();\n")
                append("          const cx = rect.left + rect.width / 2;\n")
                append("          const cy = rect.top + rect.height / 2;\n")
                append("          tipTarget.dispatchEvent(new PointerEvent('pointerover', {\n")
                append("            bubbles: true, cancelable: true, pointerType: 'mouse', isPrimary: true, clientX: cx, clientY: cy\n")
                append("          }));\n")
                append("        } catch (err) {}\n")
                append("      };\n")
                append("      document.addEventListener('pointerdown', (e) => handleBadgeTapEvent(e, false), true);\n")
                append("      document.addEventListener('pointerup', (e) => handleBadgeTapEvent(e, true), true);\n")
                append("      document.addEventListener('click', (e) => handleBadgeTapEvent(e, true), true);\n")
                append("      function agyHaptic(type) {\n")
                append("        try {\n")
                append("          if (window.__ANTIGRAVITY_ANDROID_BRIDGE__ && typeof window.__ANTIGRAVITY_ANDROID_BRIDGE__.triggerHaptic === 'function') {\n")
                append("            window.__ANTIGRAVITY_ANDROID_BRIDGE__.triggerHaptic(type || 'click');\n")
                append("          }\n")
                append("        } catch (e) {}\n")
                append("      }\n")
                append("      function findLeftSidebarToggleBtn() {\n")
                append("        const btns = document.querySelectorAll('[aria-label=\"Toggle Sidebar\"], button[data-testid=\"sidebar-toggle\"]');\n")
                append("        for (const b of btns) {\n")
                append("          if (!b.closest('[data-testid=\"aux-pane-split\"]')) return b;\n")
                append("        }\n")
                append("        return btns[0] || null;\n")
                append("      }\n")
                append("      function toggleSidebarSafely() {\n")
                append("        const toggleBtn = findLeftSidebarToggleBtn();\n")
                append("        if (!toggleBtn || isSidebarAnimating) return;\n")
                append("        toggleBtn.click();\n")
                append("        isSidebarAnimating = true;\n")
                append("        document.body.classList.add('agy-sidebar-animating');\n")
                append("        setTimeout(() => {\n")
                append("          isSidebarAnimating = false;\n")
                append("          document.body.classList.remove('agy-sidebar-animating');\n")
                append("          syncMobileUiState();\n")
                append("        }, 260);\n")
                append("      }\n")
                append("      function isSbOpen(sb) {\n")
                append("        return !!(sb && sb.style.width !== '0px' && !(sb.getAttribute('style') || '').includes('width: 0px'));\n")
                append("      }\n")
                append("      window.__agyIsSbOpen = isSbOpen;\n")
                append("      window.__agyToggleSidebarSafely = toggleSidebarSafely;\n")
                append("      function clearDrawerInlineStyles(sb) {\n")
                append("        if (!sb) return;\n")
                append("        sb.style.removeProperty('transition');\n")
                append("        sb.style.removeProperty('transform');\n")
                append("        if (drawerDragDir === 1) {\n")
                append("          if (drawerSavedVisibility) sb.style.visibility = drawerSavedVisibility;\n")
                append("          else sb.style.removeProperty('visibility');\n")
                append("        }\n")
                append("      }\n")
                append("      let isDrawerTouchActive = false;\n")
                append("      window.__agyLayoutEmulation = window.__agyLayoutEmulation || (function() { try { return window.__ANTIGRAVITY_ANDROID_BRIDGE__?.getLayoutEmulation?.() || 'Auto'; } catch (e) { return 'Auto'; } })();\n")
                append("      const isTabletViewport = () => {\n")
                append("        const m = window.__agyLayoutEmulation || 'Auto';\n")
                append("        const w = window.innerWidth || 0;\n")
                append("        const h = window.innerHeight || 0;\n")
                append("        if (m === 'Phone') return false;\n")
                append("        if (m === 'Foldable') return !window.__agyPreviewFolded;\n")
                append("        if (m === 'Tablet') return h <= 0 || w >= h;\n")
                append("        return w > h;\n")
                append("      };\n")
                append("      window.__agyApplyLayoutEmulation = function(mode, folded) {\n")
                append("        if (typeof mode === 'string') window.__agyLayoutEmulation = mode || 'Auto';\n")
                append("        if (typeof folded === 'boolean') window.__agyPreviewFolded = folded;\n")
                append("        const tab = isTabletViewport();\n")
                append("        if (document.body) {\n")
                append("          document.body.classList.toggle('agy-layout-tablet', tab);\n")
                append("          document.body.classList.toggle('agy-layout-phone', !tab);\n")
                append("          document.body.classList.toggle('agy-layout-foldable', (window.__agyLayoutEmulation === 'Foldable') && !window.__agyPreviewFolded);\n")
                append("        }\n")
                append("        try {\n")
                append("          const sbDp = window.__ANTIGRAVITY_ANDROID_BRIDGE__?.getStatusBarInsetDp?.();\n")
                append("          if (typeof sbDp === 'number' && sbDp >= 0) window.__agySetStatusInsetDp?.(sbDp);\n")
                append("          const nbDp = window.__ANTIGRAVITY_ANDROID_BRIDGE__?.getNavBarInsetDp?.();\n")
                append("          if (typeof nbDp === 'number' && nbDp >= 0) window.__agySetNavInsetDp?.(nbDp);\n")
                append("        } catch (_) {}\n")
                append("      };\n")
                append("      window.__agyApplyLayoutEmulation(window.__agyLayoutEmulation);\n")
                append("      window.addEventListener('resize', () => window.__agyApplyLayoutEmulation(window.__agyLayoutEmulation));\n")
                append("      const SWIPE_MOVE_THRESHOLD_PX = 16;\n")
                append("      let swipeStartX = 0;\n")
                append("      let swipeStartY = 0;\n")
                append("      window.__agySwipeDetected = false;\n")
                append("      window.__agySuppressContextUntil = 0;\n")
                append("      window.__agyHandleAndroidBack = function() {\n")
                append("        try {\n")
                append("          const openDialog = document.querySelector('[role=\"dialog\"]:not([aria-hidden=\"true\"]), [role=\"menu\"], [data-radix-popper-content-wrapper]');\n")
                append("          if (openDialog) {\n")
                append("            document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, bubbles: true }));\n")
                append("            return 'handled';\n")
                append("          }\n")
                append("          const auxOpen = document.querySelector('[data-aux-pane-open=\"true\"], [data-side-panel-open=\"true\"]');\n")
                append("          if (auxOpen) {\n")
                append("            const auxBtn = document.querySelector('button[aria-label=\"Toggle Side Panel\"]');\n")
                append("            if (auxBtn) { auxBtn.click(); return 'handled'; }\n")
                append("          }\n")
                append("          const sb = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("          if (sb && isSbOpen(sb)) {\n")
                append("            const sbBtn = document.querySelector('[aria-label=\"Toggle Sidebar\"]');\n")
                append("            if (sbBtn) { sbBtn.click(); return 'handled'; }\n")
                append("          }\n")
                append("        } catch (_) {}\n")
                append("        return 'none';\n")
                append("      };\n")
                append("      (function setupSmartConversationLoader() {\n")
                append("        const MAX_PREFETCH_CHATS_BEHIND = 6;\n")
                append("        const MAX_PREFETCH_BATCHES = 2;\n")
                append("        let prefetchBatches = 0;\n")
                append("        let lastStepListEl = null;\n")
                append("        let convOpenedAt = 0;\n")
                append("        let isUserTouchingScroller = false;\n")
                append("        let touchEndTimer = null;\n")
                append("        let lastScrollTop = 0;\n")
                append("        let lastUserScrollTs = 0;\n")
                append("        let scrollLockUntil = 0;\n")
                append("        let lastLoadOlderAt = 0;\n")
                append("        let prevScrollHeight = 0;\n")
                append("        let prevScrollTopAnchor = 0;\n")
                append("        let wasAtBottomAnchor = true;\n")
                append("        let touchLockY = 0;\n")
                append("        let prefetchTimer = null;\n")
                append("        function getLoadBtn() { return document.querySelector('[data-testid=\"load-older-messages-button\"]'); }\n")
                append("        function getScroller() {\n")
                append("          const vp = document.querySelector('[data-testid=\"autoscroll-viewport\"]');\n")
                append("          if (vp) return vp;\n")
                append("          const list = document.querySelector('[data-step-list]') || getLoadBtn();\n")
                append("          let el = list ? list.parentElement : null;\n")
                append("          while (el && el !== document.body) {\n")
                append("            const st = getComputedStyle(el);\n")
                append("            if ((st.overflowY === 'auto' || st.overflowY === 'scroll') && el.scrollHeight > el.clientHeight + 4) return el;\n")
                append("            el = el.parentElement;\n")
                append("          }\n")
                append("          return null;\n")
                append("        }\n")
                append("        function hasOlder(btn) { return !!btn && btn.getAttribute('aria-disabled') !== 'true'; }\n")
                append("        function isLoadingOlder(btn) { return !!btn && btn.getAttribute('aria-busy') === 'true'; }\n")
                append("        function countRenderedSteps() {\n")
                append("          return document.querySelectorAll('[data-step-list] [data-step-index]').length;\n")
                append("        }\n")
                append("        function snapScrollerToBottom(scroller) {\n")
                append("          if (!scroller) return;\n")
                append("          const maxTop = Math.max(0, (scroller.scrollHeight || 0) - (scroller.clientHeight || 0));\n")
                append("          if (maxTop > 0) scroller.scrollTop = maxTop;\n")
                append("          prevScrollHeight = scroller.scrollHeight || 0;\n")
                append("          prevScrollTopAnchor = scroller.scrollTop || 0;\n")
                append("          wasAtBottomAnchor = true;\n")
                append("        }\n")
                append("        function triggerLoadOlder(btn, scroller) {\n")
                append("          if (!btn || !scroller || !hasOlder(btn) || isLoadingOlder(btn)) return false;\n")
                append("          if (Date.now() - lastLoadOlderAt < 1800) return false;\n")
                append("          prevScrollHeight = scroller.scrollHeight || 0;\n")
                append("          prevScrollTopAnchor = scroller.scrollTop || 0;\n")
                append("          wasAtBottomAnchor = (prevScrollHeight - prevScrollTopAnchor - scroller.clientHeight) <= 48;\n")
                append("          lastLoadOlderAt = Date.now();\n")
                append("          window.__agyLastOlderLoadAt = lastLoadOlderAt;\n")
                append("          window.__agyAllowAutoScrollUntil = 0;\n")
                append("          try { btn.click(); return true; } catch (_) { return false; }\n")
                append("        }\n")
                append("        function scheduleBgPrefetch() {\n")
                append("          if (prefetchTimer) { clearTimeout(prefetchTimer); prefetchTimer = null; }\n")
                append("          prefetchTimer = setTimeout(() => {\n")
                append("            prefetchTimer = null;\n")
                append("            const list = document.querySelector('[data-step-list]');\n")
                append("            if (list !== lastStepListEl) { lastStepListEl = list; prefetchBatches = 0; }\n")
                append("            const btn = getLoadBtn();\n")
                append("            const scroller = getScroller();\n")
                append("            if (!btn || !scroller || !hasOlder(btn) || isLoadingOlder(btn)) return;\n")
                append("            if (Date.now() - convOpenedAt < 2000 || prefetchBatches >= MAX_PREFETCH_BATCHES || countRenderedSteps() >= MAX_PREFETCH_CHATS_BEHIND * 4) return;\n")
                append("            const distFromBottom = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;\n")
                append("            if (distFromBottom > 120 || Date.now() - lastUserScrollTs < 1500) return;\n")
                append("            if (triggerLoadOlder(btn, scroller)) {\n")
                append("              prefetchBatches++;\n")
                append("              scheduleBgPrefetch();\n")
                append("            }\n")
                append("          }, 1800);\n")
                append("        }\n")
                append("        function enforceFastScrollLock(scroller, btn) {\n")
                append("          if (!scroller || !hasOlder(btn)) { scrollLockUntil = 0; return; }\n")
                append("          const busy = isLoadingOlder(btn);\n")
                append("          if (busy || Date.now() < scrollLockUntil) {\n")
                append("            if (scroller.scrollTop < 48) scroller.scrollTop = 48;\n")
                append("          }\n")
                append("        }\n")
                append("        document.addEventListener('scroll', (e) => {\n")
                append("          const scroller = getScroller();\n")
                append("          if (!scroller || (e.target !== scroller && !scroller.contains(e.target))) return;\n")
                append("          const btn = getLoadBtn();\n")
                append("          const st = scroller.scrollTop;\n")
                append("          const dy = st - lastScrollTop;\n")
                append("          lastScrollTop = st;\n")
                append("          prevScrollHeight = scroller.scrollHeight || 0;\n")
                append("          prevScrollTopAnchor = st;\n")
                append("          const distFromBottom = scroller.scrollHeight - st - scroller.clientHeight;\n")
                append("          wasAtBottomAnchor = distFromBottom <= 48;\n")
                append("          if (dy < -2 && distFromBottom > 48) { window.__agyAllowAutoScrollUntil = 0; }\n")
                append("          if (isUserTouchingScroller || dy < 0) lastUserScrollTs = Date.now();\n")
                append("          if (distFromBottom > 120) {\n")
                append("            if (prefetchTimer) { clearTimeout(prefetchTimer); prefetchTimer = null; }\n")
                append("          } else {\n")
                append("            scheduleBgPrefetch();\n")
                append("          }\n")
                append("          if (Date.now() - convOpenedAt > 1200 && countRenderedSteps() >= 4 && (isUserTouchingScroller || Date.now() - lastUserScrollTs < 1500) && dy <= 0 && st <= 120 && hasOlder(btn)) {\n")
                append("            if (triggerLoadOlder(btn, scroller)) {\n")
                append("              scrollLockUntil = Date.now() + 2000;\n")
                append("              enforceFastScrollLock(scroller, btn);\n")
                append("            }\n")
                append("          } else if (Date.now() - convOpenedAt > 1200 && isLoadingOlder(btn) && st < 48 && isUserTouchingScroller) {\n")
                append("            enforceFastScrollLock(scroller, btn);\n")
                append("          }\n")
                append("        }, { capture: true, passive: true });\n")
                append("        document.addEventListener('touchstart', (e) => {\n")
                append("          if (e.touches && e.touches.length === 1) touchLockY = e.touches[0].clientY;\n")
                append("          const scroller = getScroller();\n")
                append("          if (scroller && (e.target === scroller || scroller.contains(e.target))) {\n")
                append("            if (touchEndTimer) { clearTimeout(touchEndTimer); touchEndTimer = null; }\n")
                append("            isUserTouchingScroller = true;\n")
                append("          }\n")
                append("        }, { capture: true, passive: true });\n")
                append("        const clearTouchScroller = () => {\n")
                append("          if (touchEndTimer) clearTimeout(touchEndTimer);\n")
                append("          touchEndTimer = setTimeout(() => { isUserTouchingScroller = false; }, 450);\n")
                append("        };\n")
                append("        document.addEventListener('touchend', clearTouchScroller, { capture: true, passive: true });\n")
                append("        document.addEventListener('touchcancel', clearTouchScroller, { capture: true, passive: true });\n")
                append("        document.addEventListener('touchmove', (e) => {\n")
                append("          if (!e.touches || e.touches.length !== 1) return;\n")
                append("          const scroller = getScroller();\n")
                append("          const btn = getLoadBtn();\n")
                append("          if (!scroller || !hasOlder(btn) || Date.now() - convOpenedAt <= 2000) return;\n")
                append("          const curY = e.touches[0].clientY;\n")
                append("          const pullingDown = curY - touchLockY > 4;\n")
                append("          touchLockY = curY;\n")
                append("          if (pullingDown && scroller.scrollTop <= 60 && (isLoadingOlder(btn) || Date.now() < scrollLockUntil)) {\n")
                append("            if (e.cancelable) e.preventDefault();\n")
                append("            scroller.scrollTop = Math.max(scroller.scrollTop, 48);\n")
                append("          }\n")
                append("        }, { capture: true, passive: false });\n")
                append("        let lastConvPath = '';\n")
                append("        let convObsRaf = 0;\n")
                append("        const convObs = new MutationObserver(() => {\n")
                append("          if (isSidebarAnimating || isDraggingDrawer || convObsRaf) return;\n")
                append("          convObsRaf = requestAnimationFrame(() => {\n")
                append("            convObsRaf = 0;\n")
                append("            const list = document.querySelector('[data-step-list]');\n")
                append("            const scroller = getScroller();\n")
                append("            if (list && list !== lastStepListEl) {\n")
                append("              lastStepListEl = list;\n")
                append("              const curPath = location.pathname || '';\n")
                append("              if (curPath !== lastConvPath) {\n")
                append("                lastConvPath = curPath;\n")
                append("                convOpenedAt = Date.now();\n")
                append("                window.__agyConvOpenedAt = convOpenedAt;\n")
                append("                window.__agyAllowAutoScrollUntil = Date.now() + 3000;\n")
                append("                prefetchBatches = 0;\n")
                append("                scrollLockUntil = 0;\n")
                append("                lastLoadOlderAt = 0;\n")
                append("                lastScrollTop = 0;\n")
                append("                snapScrollerToBottom(scroller);\n")
                append("                requestAnimationFrame(() => snapScrollerToBottom(getScroller()));\n")
                append("                setTimeout(() => { if (!isUserTouchingScroller) snapScrollerToBottom(getScroller()); }, 220);\n")
                append("                scheduleBgPrefetch();\n")
                append("              }\n")
                append("              return;\n")
                append("            }\n")
                append("            if (scroller && prevScrollHeight > 0 && scroller.scrollHeight > prevScrollHeight + 24 && Date.now() - lastLoadOlderAt < 3500 && !isUserTouchingScroller) {\n")
                append("              const delta = scroller.scrollHeight - prevScrollHeight;\n")
                append("              const distNow = (prevScrollHeight - (scroller.scrollTop || 0) - scroller.clientHeight);\n")
                append("              if (wasAtBottomAnchor && distNow <= 48 && Date.now() - lastLoadOlderAt > 3500 && (scroller.scrollTop || 0) > 200) {\n")
                append("                snapScrollerToBottom(scroller);\n")
                append("              } else {\n")
                append("                scroller.scrollTop = prevScrollTopAnchor + delta;\n")
                append("              }\n")
                append("              prevScrollHeight = scroller.scrollHeight;\n")
                append("              prevScrollTopAnchor = scroller.scrollTop;\n")
                append("            }\n")
                append("          });\n")
                append("        });\n")
                append("        if (document.body) convObs.observe(document.body, { childList: true, subtree: true });\n")
                append("        else document.addEventListener('DOMContentLoaded', () => convObs.observe(document.body, { childList: true, subtree: true }));\n")
                append("      })();\n")
                append("      (function setupMobileKeyboardAndFocusGuard() {\n")
                append("        let lastTapTarget = null;\n")
                append("        let lastTapTs = 0;\n")
                append("        function hideAndroidIme() {\n")
                append("          try {\n")
                append("            if (document.activeElement && typeof document.activeElement.blur === 'function') {\n")
                append("              document.activeElement.blur();\n")
                append("            }\n")
                append("          } catch (_) {}\n")
                append("          try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.hideKeyboard?.(); } catch (_) {}\n")
                append("        }\n")
                append("        function getSidebarEl() {\n")
                append("          return document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("        }\n")
                append("        function isPhoneSidebarOpen() {\n")
                append("          if (isTabletViewport()) return false;\n")
                append("          const sb = getSidebarEl();\n")
                append("          return !!(sb && isSbOpen(sb));\n")
                append("        }\n")
                append("        function isEditableEl(el) {\n")
                append("          if (!el || el.nodeType !== 1) return false;\n")
                append("          return el.tagName === 'TEXTAREA' || el.tagName === 'INPUT' || el.isContentEditable || el.getAttribute('contenteditable') === 'true';\n")
                append("        }\n")
                append("        function isUserTappedTarget(el) {\n")
                append("          if (!lastTapTarget || Date.now() - lastTapTs > 650) return false;\n")
                append("          return el === lastTapTarget || (el.contains && el.contains(lastTapTarget));\n")
                append("        }\n")
                append("        document.addEventListener('pointerdown', (e) => {\n")
                append("          if (document.body && !document.body.hasAttribute('data-no-drag')) document.body.setAttribute('data-no-drag', 'true');\n")
                append("          lastTapTarget = e.target;\n")
                append("          lastTapTs = Date.now();\n")
                append("          const t = e.target;\n")
                append("          const sbList = t && t.closest ? t.closest('[role=\"navigation\"], [data-testid=\"sidebar-split\"] > .flex:first-child, [data-testid=\"conversation-list-sidebar\"]') : null;\n")
                append("          if (sbList && !sbList.hasAttribute('data-no-drag')) sbList.setAttribute('data-no-drag', 'true');\n")
                append("          const sbRow = t && t.closest ? t.closest('[data-sidebar-row-id], [data-sidebar-section-drop-id], [data-project-card=\"true\"], a[href*=\"/conversation\"], [draggable=\"true\"]') : null;\n")
                append("          if (sbRow && !sbRow.hasAttribute('data-no-drag')) sbRow.setAttribute('data-no-drag', 'true');\n")
                append("          const isTouchPointer = e.pointerType === 'touch' || e.pointerType === 'pen';\n")
                append("          if (isTouchPointer && sbRow && !(t && t.closest && t.closest('[aria-haspopup], [data-radix-dropdown-menu-trigger], [aria-label=\"More options\"], [aria-label=\"Customize Sidebar\"], [aria-label=\"Create New Project\"], input, textarea, select'))) {\n")
                append("            e.stopPropagation();\n")
                append("          }\n")
                append("          if (t && t.closest && t.closest('[aria-label=\"Toggle Sidebar\"], [aria-label=\"Toggle Side Panel\"], [data-testid=\"app-logo-menu-trigger\"], button[aria-haspopup], [role=\"menuitem\"], [data-testid*=\"new-conversation\"]')) {\n")
                append("            hideAndroidIme();\n")
                append("          }\n")
                append("        }, { capture: true, passive: true });\n")
                append("        const origFocus = HTMLElement.prototype.focus;\n")
                append("        HTMLElement.prototype.focus = function(opts) {\n")
                append("          try {\n")
                append("            if (isEditableEl(this)) {\n")
                append("              const sb = getSidebarEl();\n")
                append("              const inDialog = !!(this.closest && this.closest('[role=\"dialog\"], [role=\"menu\"], .settings-modal-container, .settings-modal-backdrop, [data-testid=\"bottom-sheet\"]'));\n")
                append("              const allowSpeechFocus = (window.__agyAllowFocusUntil || 0) > Date.now();\n")
                append("              if (!inDialog && isPhoneSidebarOpen() && sb && !sb.contains(this)) {\n")
                append("                hideAndroidIme();\n")
                append("                return;\n")
                append("              }\n")
                append("              if (!inDialog && !allowSpeechFocus && (!sb || !sb.contains(this)) && !isUserTappedTarget(this)) {\n")
                append("                return;\n")
                append("              }\n")
                append("            }\n")
                append("          } catch (_) {}\n")
                append("          return origFocus.apply(this, arguments);\n")
                append("        };\n")
                append("        document.addEventListener('focusin', (e) => {\n")
                append("          const t = e.target;\n")
                append("          if (!isEditableEl(t)) return;\n")
                append("          const inDialog = !!(t.closest && t.closest('[role=\"dialog\"], [role=\"menu\"], .settings-modal-container, .settings-modal-backdrop, [data-testid=\"bottom-sheet\"]'));\n")
                append("          const sb = getSidebarEl();\n")
                append("          if (!inDialog && isPhoneSidebarOpen() && sb && !sb.contains(t)) {\n")
                append("            try { t.blur(); } catch (_) {}\n")
                append("            hideAndroidIme();\n")
                append("          }\n")
                append("        }, true);\n")
                append("      })();\n")
                append("      let drawerTouchTarget = null;\n")
                append("      function cancelPendingTouchHold(target) {\n")
                append("        const el = target || drawerTouchTarget;\n")
                append("        if (!el || typeof el.dispatchEvent !== 'function') return;\n")
                append("        if (el.closest && el.closest('[data-testid=\"bottom-sheet\"], .agy-sheet')) return;\n")
                append("        try { el.dispatchEvent(new TouchEvent('touchcancel', { bubbles: true, cancelable: true })); } catch (err) {}\n")
                append("        try { el.dispatchEvent(new PointerEvent('pointercancel', { bubbles: true, cancelable: true, pointerType: 'touch' })); } catch (err) {}\n")
                append("        try { el.dispatchEvent(new MouseEvent('mouseleave', { bubbles: false, cancelable: true })); } catch (err) {}\n")
                append("      }\n")
                append("      window.__agyDismissSidebarMenus = function() {\n")
                append("        try {\n")
                append("          const isTab = !!document.body?.classList?.contains('agy-layout-tablet');\n")
                append("          const shouldBlock = !isTab && (!document.body?.classList?.contains('agy-sidebar-open') || isDraggingDrawer);\n")
                append("          if (!shouldBlock) return;\n")
                append("          let dismissed = false;\n")
                append("          document.querySelectorAll('[role=\"menu\"]').forEach((menu) => {\n")
                append("            const txt = (menu.textContent || '');\n")
                append("            const isSidebarMenu = !!menu.querySelector('[data-testid*=\"conversation-\"], [data-testid*=\"project-\"]') || (/Rename|Archive|Pin|Delete|Mark as|Group/i.test(txt) && !txt.includes('Switch Workspace'));\n")
                append("            if (isSidebarMenu) {\n")
                append("              menu.setAttribute('data-agy-sidebar-menu', '1');\n")
                append("              menu.style.setProperty('display', 'none', 'important');\n")
                append("              dismissed = true;\n")
                append("            }\n")
                append("          });\n")
                append("          if (dismissed) {\n")
                append("            document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, bubbles: true, cancelable: true }));\n")
                append("          }\n")
                append("        } catch (err) {}\n")
                append("      };\n")
                append("      document.addEventListener('touchstart', (e) => {\n")
                append("        if (!e.isTrusted) return;\n")
                append("        if (location.pathname.startsWith('/onboarding')) return;\n")
                append("        if (e.touches && e.touches.length === 1) {\n")
                append("          swipeStartX = e.touches[0].clientX;\n")
                append("          swipeStartY = e.touches[0].clientY;\n")
                append("          drawerTouchTarget = e.target;\n")
                append("          window.__agySwipeDetected = false;\n")
                append("          document.body?.classList?.remove('agy-swiping');\n")
                append("        }\n")
                append("        if (isTabletViewport() || e.touches.length !== 1) return;\n")
                append("        const t = e.touches[0];\n")
                append("        touchStartX = t.clientX;\n")
                append("        touchStartY = t.clientY;\n")
                append("        const sidebar = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("        if (isDraggingDrawer) { clearDrawerInlineStyles(sidebar); }\n")
                append("        isDraggingDrawer = false;\n")
                append("        drawerDragDir = 0;\n")
                append("        isDrawerTouchActive = true;\n")
                append("        isTouchTrackingSidebar = !!(sidebar && sidebar.contains(e.target) && isSbOpen(sidebar));\n")
                append("        if ((document.body?.classList?.contains('agy-sidebar-open') || (e.target && e.target.closest && e.target.closest('[role=\"navigation\"], [data-testid=\"sidebar-split\"] > .flex:first-child, [data-testid=\"conversation-list-sidebar\"], [data-sidebar-row-id], [data-sidebar-section-drop-id], [data-project-card=\"true\"], a[href*=\"/conversation\"]'))) && !e.target.closest('input, textarea, select, [data-testid=\"bottom-sheet\"], [role=\"menu\"], [role=\"dialog\"]')) {\n")
                append("          e.stopPropagation();\n")
                append("        }\n")
                append("      }, { capture: true, passive: true });\n")
                append("      document.addEventListener('dragstart', (e) => {\n")
                append("        if (e.target && e.target.closest && e.target.closest('[role=\"navigation\"], [data-testid=\"sidebar-split\"] > .flex:first-child, [data-testid=\"conversation-list-sidebar\"], [data-sidebar-row-id], [data-sidebar-section-drop-id], a[href*=\"/conversation\"]')) {\n")
                append("          e.preventDefault();\n")
                append("          e.stopPropagation();\n")
                append("        }\n")
                append("      }, true);\n")
                append("      document.addEventListener('touchmove', (e) => {\n")
                append("        if (!e.isTrusted) return;\n")
                append("        if (location.pathname.startsWith('/onboarding')) return;\n")
                append("        if (e.touches && e.touches.length === 1) {\n")
                append("          const dist = Math.hypot(e.touches[0].clientX - swipeStartX, e.touches[0].clientY - swipeStartY);\n")
                append("          if (dist > SWIPE_MOVE_THRESHOLD_PX) {\n")
                append("            window.__agySwipeDetected = true;\n")
                append("            window.__agySuppressContextUntil = Date.now() + 850;\n")
                append("            document.body?.classList?.add('agy-swiping');\n")
                append("            window.__agyCancelSidebarHold?.();\n")
                append("            window.__agyDismissSidebarMenus?.();\n")
                append("          }\n")
                append("        }\n")
                append("        if (!isDrawerTouchActive || e.touches.length !== 1) return;\n")
                append("        if (isSidebarAnimating) return;\n")
                append("        const sb = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("        if (!sb) return;\n")
                append("        const dialog = document.querySelector('div[role=\"dialog\"]');\n")
                append("        const auxOpen = !!document.querySelector('[data-aux-pane-open=\"true\"], [data-side-panel-open=\"true\"]');\n")
                append("        if (dialog || auxOpen) return;\n")
                append("        const t = e.touches[0];\n")
                append("        const dxRight = t.clientX - touchStartX;\n")
                append("        const dxLeft = touchStartX - t.clientX;\n")
                append("        const dy = Math.abs(touchStartY - t.clientY);\n")
                append("        if (!isDraggingDrawer) {\n")
                append("          if (isTouchTrackingSidebar && dxLeft > 10 && dy < dxLeft * 1.15) {\n")
                append("            isDraggingDrawer = true;\n")
                append("            window.__agyDraggingDrawer = true;\n")
                append("            drawerDragDir = -1;\n")
                append("            cancelPendingTouchHold(e.target);\n")
                append("            window.__agySuppressContextUntil = Date.now() + 1100;\n")
                append("          } else if (!isTouchTrackingSidebar && dxRight > 10 && dy < dxRight * 1.15) {\n")
                append("            isDraggingDrawer = true;\n")
                append("            window.__agyDraggingDrawer = true;\n")
                append("            drawerDragDir = 1;\n")
                append("            drawerSavedVisibility = sb.style.visibility;\n")
                append("            sb.style.setProperty('visibility', 'visible', 'important');\n")
                append("          }\n")
                append("        }\n")
                append("        if (isDraggingDrawer) {\n")
                append("          if (e.cancelable) e.preventDefault();\n")
                append("          e.stopPropagation();\n")
                append("          window.__agySuppressContextUntil = Date.now() + 1100;\n")
                append("          window.__agyDismissSidebarMenus?.();\n")
                append("          const drawerW = sb.offsetWidth || Math.max(240, (window.innerWidth || 411) - 60);\n")
                append("          document.body?.classList?.add('agy-sidebar-dragging');\n")
                append("          sb.style.setProperty('transition', 'none', 'important');\n")
                append("          let progress = 0;\n")
                append("          if (drawerDragDir === 1) {\n")
                append("            progress = Math.max(0, Math.min(1, dxRight / drawerW));\n")
                append("            const pct = -100 + progress * 100;\n")
                append("            sb.style.setProperty('transform', 'translate3d(' + pct + '%, 0, 0)', 'important');\n")
                append("          } else {\n")
                append("            progress = Math.max(0, Math.min(1, 1 - (dxLeft / drawerW)));\n")
                append("            const pct = -(1 - progress) * 100;\n")
                append("            sb.style.setProperty('transform', 'translate3d(' + pct + '%, 0, 0)', 'important');\n")
                append("          }\n")
                append("          document.documentElement.style.setProperty('--agy-sb-blur', progress.toFixed(3));\n")
                append("        }\n")
                append("      }, { capture: true, passive: false });\n")
                append("      const finishDrawerTouch = (e) => {\n")
                append("        if (!e.isTrusted) return;\n")
                append("        setTimeout(() => { document.body?.classList?.remove('agy-swiping'); }, 90);\n")
                append("        if (!isDrawerTouchActive) return;\n")
                append("        isDrawerTouchActive = false;\n")
                append("        const t = (e.changedTouches && e.changedTouches[0]) || { clientX: touchStartX, clientY: touchStartY };\n")
                append("        const dxLeft = touchStartX - t.clientX;\n")
                append("        const dxRight = t.clientX - touchStartX;\n")
                append("        const dy = Math.abs(touchStartY - t.clientY);\n")
                append("        const sb = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("        if (isDraggingDrawer) {\n")
                append("          e.stopPropagation();\n")
                append("          if (drawerDragDir === -1) cancelPendingTouchHold(drawerTouchTarget || e.target);\n")
                append("          const w = window.innerWidth || 411;\n")
                append("          const threshold = Math.min(60, w * 0.16);\n")
                append("          const shouldToggle = (drawerDragDir === 1 && dxRight > threshold) || (drawerDragDir === -1 && dxLeft > threshold);\n")
                append("          const dir = drawerDragDir;\n")
                append("          const targetOpen = shouldToggle ? (dir === 1) : (dir !== 1);\n")
                append("          isDraggingDrawer = false;\n")
                append("          window.__agyDraggingDrawer = false;\n")
                append("          drawerDragDir = 0;\n")
                append("          if (!targetOpen) {\n")
                append("            window.__agySuppressContextUntil = Date.now() + 1100;\n")
                append("            window.__agyDismissSidebarMenus?.();\n")
                append("            setTimeout(() => window.__agyDismissSidebarMenus?.(), 80);\n")
                append("            setTimeout(() => window.__agyDismissSidebarMenus?.(), 280);\n")
                append("            setTimeout(() => window.__agyDismissSidebarMenus?.(), 560);\n")
                append("          }\n")
                append("          // Pin --agy-sb-blur to final target BEFORE removing agy-sidebar-dragging so CSS transitions smoothly with zero unblur flicker\n")
                append("          document.documentElement.style.setProperty('--agy-sb-blur', targetOpen ? '1' : '0');\n")
                append("          document.body?.classList?.remove('agy-sidebar-dragging');\n")
                append("          document.body?.classList?.toggle('agy-sidebar-open', targetOpen);\n")
                append("          if (shouldToggle) {\n")
                append("            const toggleBtn = findLeftSidebarToggleBtn();\n")
                append("            if (toggleBtn && (!sb || isSbOpen(sb) !== targetOpen)) toggleBtn.click();\n")
                append("          }\n")
                append("          suppressNextClick = true;\n")
                append("          setTimeout(() => { suppressNextClick = false; }, 280);\n")
                append("          isSidebarAnimating = true;\n")
                append("          document.body?.classList?.add('agy-sidebar-animating');\n")
                append("          if (sb) {\n")
                append("            sb.style.setProperty('transition', 'transform 220ms cubic-bezier(0.22, 1, 0.36, 1)', 'important');\n")
                append("            const targetPct = targetOpen ? '0%' : '-100%';\n")
                append("            sb.style.setProperty('transform', 'translate3d(' + targetPct + ', 0, 0)', 'important');\n")
                append("          }\n")
                append("          setTimeout(() => {\n")
                append("            isSidebarAnimating = false;\n")
                append("            document.body?.classList?.remove('agy-sidebar-animating');\n")
                append("            if (sb) {\n")
                append("              sb.style.removeProperty('transition');\n")
                append("              sb.style.removeProperty('transform');\n")
                append("              if (!targetOpen && dir === 1) {\n")
                append("                if (drawerSavedVisibility) sb.style.visibility = drawerSavedVisibility;\n")
                append("                else sb.style.removeProperty('visibility');\n")
                append("              } else if (targetOpen) {\n")
                append("                sb.style.removeProperty('visibility');\n")
                append("              }\n")
                append("            }\n")
                append("            scheduleMobileUiSync();\n")
                append("            requestAnimationFrame(() => document.documentElement.style.removeProperty('--agy-sb-blur'));\n")
                append("            if (!targetOpen) window.__agyDismissSidebarMenus?.();\n")
                append("          }, 235);\n")
                append("          drawerTouchTarget = null;\n")
                append("          return;\n")
                append("        }\n")
                append("        drawerTouchTarget = null;\n")
                append("        const settingsContainer = document.querySelector('.settings-modal-container');\n")
                append("        if (settingsContainer && settingsContainer.contains(e.target)) {\n")
                append("          const sbDrawer = settingsContainer.querySelector('.surface-opaque.bg-sidebar.z-50');\n")
                append("          const sbBackdrop = settingsContainer.querySelector('.bg-black\\\\/45.z-40');\n")
                append("          if (sbDrawer && dxLeft > 45 && dy < dxLeft * 0.85) {\n")
                append("            if (!sbDrawer.classList.contains('agy-settings-sb-closing')) {\n")
                append("              sbDrawer.classList.add('agy-settings-sb-closing');\n")
                append("              if (sbBackdrop) sbBackdrop.classList.add('agy-settings-bd-closing');\n")
                append("              setTimeout(() => { (sbBackdrop || sbDrawer.querySelector('button'))?.click(); }, 195);\n")
                append("            }\n")
                append("            return;\n")
                append("          }\n")
                append("          if (!sbDrawer && dxRight > 45 && dy < dxRight * 0.85) {\n")
                append("            const openMenuBtn = settingsContainer.querySelector('button[aria-label=\"Open settings menu\"]');\n")
                append("            if (openMenuBtn) openMenuBtn.click();\n")
                append("            return;\n")
                append("          }\n")
                append("        }\n")
                append("        const dialog = document.querySelector('div[role=\"dialog\"]:not([data-testid=\"bottom-sheet\"])');\n")
                append("        if (dialog && dialog.contains(e.target) && dxLeft > 55 && dy < 90) {\n")
                append("          const closeBtn = dialog.querySelector('button[aria-label=\"Close\"], button:has(svg)');\n")
                append("          if (closeBtn) closeBtn.click();\n")
                append("        }\n")
                append("      };\n")
                append("      document.addEventListener('touchend', finishDrawerTouch, { capture: true, passive: true });\n")
                append("      document.addEventListener('touchcancel', finishDrawerTouch, { capture: true, passive: true });\n")
                append("      function checkPendingAuthReturn() {\n")
                append("        if (!window.__agyPendingAuthReturn || (Date.now() - window.__agyPendingAuthReturn) >= 300000) return;\n")
                append("        if (!location.pathname.includes('/customizations')) return;\n")
                append("        const localCard = document.querySelector('[data-testid=\"plugin-connection-local\"]');\n")
                append("        const cloudCard = document.querySelector('[data-testid=\"plugin-connection-cloud\"]');\n")
                append("        const scope = localCard || cloudCard || document.querySelector('.agy-sheet') || document.querySelector('main') || document.body;\n")
                append("        const txt = (scope && scope.innerText) || '';\n")
                append("        const hasDisconnectMenu = !!(scope && scope.querySelector('button[aria-label^=\"More for \"], button[aria-label^=\"Disconnect\"]'));\n")
                append("        const hasConnectedText = !/Finish signing in|Not signed in|Not connected/i.test(txt) && /Account connected|Signed in|Disconnect/i.test(txt);\n")
                append("        if (hasDisconnectMenu || hasConnectedText) {\n")
                append("          window.__agyPendingAuthReturn = 0;\n")
                append("          try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.bringToFront?.(); } catch (e) {}\n")
                append("        }\n")
                append("      }\n")
                append("      setInterval(() => {\n")
                append("        if (window.__agyPendingAuthReturn && (Date.now() - window.__agyPendingAuthReturn) < 300000) {\n")
                append("          checkPendingAuthReturn();\n")
                append("        }\n")
                append("      }, 800);\n")
                append("      function findComposerMicButton() {\n")
                append("        return document.querySelector('button[data-tooltip-id=\"input-send-button-record-tooltip\"]') ||\n")
                append("          document.querySelector('button[aria-label*=\"Record\" i]') ||\n")
                append("          document.querySelector('button.agy-mic-recording');\n")
                append("      }\n")
                append("      function isComposerMicButton(btn) {\n")
                append("        if (!btn) return false;\n")
                append("        if (btn.closest && btn.closest('[data-testid=\"voice-pill\"], [data-testid=\"voice-call-controls\"], [data-testid=\"voice-live-pill\"]')) return false;\n")
                append("        const tipId = btn.getAttribute('data-tooltip-id') || '';\n")
                append("        const aria = (btn.getAttribute('aria-label') || '').toLowerCase();\n")
                append("        if (aria.includes('voice mode') || aria.includes('live chat')) return false;\n")
                append("        const iconEl = btn.querySelector('.google-symbols');\n")
                append("        const iconTxt = iconEl ? iconEl.textContent.trim() : '';\n")
                append("        return tipId === 'input-send-button-record-tooltip' ||\n")
                append("          btn.classList.contains('agy-mic-recording') ||\n")
                append("          !!btn.querySelector('.agy-mic-wave') ||\n")
                append("          aria.includes('record') ||\n")
                append("          iconTxt === 'mic' || iconTxt === 'mic_off';\n")
                append("      }\n")
                append("      function applyMicVisualToButton(targetBtn, active) {\n")
                append("        if (!targetBtn) return;\n")
                append("        if (active) {\n")
                append("          if (!targetBtn.classList.contains('agy-mic-recording')) {\n")
                append("            targetBtn.classList.add('agy-mic-recording');\n")
                append("          }\n")
                append("          targetBtn.querySelectorAll('.google-symbols, svg').forEach((el) => { el.style.setProperty('display', 'none', 'important'); });\n")
                append("          if (!targetBtn.querySelector('.agy-mic-wave')) {\n")
                append("            const w = document.createElement('span');\n")
                append("            w.className = 'agy-mic-wave';\n")
                append("            w.innerHTML = '<span></span><span></span><span></span>';\n")
                append("            targetBtn.appendChild(w);\n")
                append("          }\n")
                append("        } else {\n")
                append("          targetBtn.classList.remove('agy-mic-recording');\n")
                append("          targetBtn.querySelectorAll('.google-symbols, svg').forEach((el) => el.style.removeProperty('display'));\n")
                append("          targetBtn.querySelectorAll('.agy-mic-wave').forEach((n) => n.remove());\n")
                append("        }\n")
                append("      }\n")
                append("      let lastSyncedDark = null;\n")
                append("      function syncMobileUiState() {\n")
                append("        checkPendingAuthReturn();\n")
                append("        window.__agyApplyLayoutEmulation?.(window.__agyLayoutEmulation);\n")
                append("        if (document.body) {\n")
                append("          const isDark = document.body.classList.contains('dark');\n")
                append("          if (isDark !== lastSyncedDark) {\n")
                append("            lastSyncedDark = isDark;\n")
                append("            try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.setDarkTheme?.(isDark); } catch (e) {}\n")
                append("          }\n")
                append("          document.body.classList.toggle('agy-voice-recording', !!window.__agyVoiceRecording);\n")
                append("        }\n")
                append("        if (window.__agyVoiceRecording) {\n")
                append("          applyMicVisualToButton(findComposerMicButton(), true);\n")
                append("        }\n")
                append("        const sheet = document.querySelector('.agy-sheet');\n")
                append("        if (sheet && sheet.scrollLeft !== 0) sheet.scrollLeft = 0;\n")
                append("        const sb = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("        const isOpen = isSbOpen(sb);\n")
                append("        if (!isSidebarAnimating && !isDraggingDrawer) {\n")
                append("          document.body.classList.toggle('agy-sidebar-open', isOpen);\n")
                append("        }\n")
                append("        if (window.__agyLastSentSbOpen !== isOpen) {\n")
                append("          window.__agyLastSentSbOpen = isOpen;\n")
                append("          try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.setSidebarOpen?.(!!isOpen); } catch (e) {}\n")
                append("        }\n")
                append("        window.__agyDismissSidebarMenus?.();\n")
                append("        try {\n")
                append("          const rootEl = document.getElementById('root');\n")
                append("          if (rootEl && rootEl.childElementCount > 0 && !window.__agyReportedContentMounted) {\n")
                append("            window.__agyReportedContentMounted = true;\n")
                append("            window.__ANTIGRAVITY_ANDROID_BRIDGE__?.reportContentMounted?.();\n")
                append("          }\n")
                append("        } catch (err) {}\n")
                append("        const sbSplit = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split]');\n")
                append("        if (sbSplit && !document.getElementById('agy-sidebar-scrim')) {\n")
                append("          const scrim = document.createElement('div');\n")
                append("          scrim.id = 'agy-sidebar-scrim';\n")
                append("          scrim.setAttribute('aria-hidden', 'true');\n")
                append("          scrim.addEventListener('click', (ev) => {\n")
                append("            ev.stopPropagation();\n")
                append("            const btn = document.querySelector('[aria-label=\"Toggle Sidebar\"]');\n")
                append("            if (btn) btn.click();\n")
                append("          });\n")
                append("          sbSplit.appendChild(scrim);\n")
                append("        }\n")
                append("        setupHolidaySnowDismissAutoHide();\n")
                append("        if (!window.__agySbTooltipsCleaned) {\n")
                append("          const tBtns = document.querySelectorAll('button[data-testid=\"sidebar-toggle\"], button[aria-label=\"Toggle Sidebar\"]');\n")
                append("          if (tBtns.length > 0) {\n")
                append("            tBtns.forEach((b) => { if (b.hasAttribute('data-tooltip-id')) b.removeAttribute('data-tooltip-id'); });\n")
                append("            window.__agySbTooltipsCleaned = true;\n")
                append("          }\n")
                append("        }\n")
                append("        ensureHostSettingsButton(sb);\n")
                append("        ensureRightPanelChatFontControls();\n")
                append("        try { window.__agyRefreshOfflineUiState?.(); } catch (err) {}\n")
                append("        try {\n")
                append("          document.querySelectorAll('nav[aria-label=\"Breadcrumb\"]').forEach((nav) => {\n")
                append("            const ol = nav.querySelector('ol');\n")
                append("            if (!ol || nav.clientWidth <= 0) return;\n")
                append("            const fitSig = (ol.textContent || '') + '|' + nav.clientWidth;\n")
                append("            if (nav.dataset.agyFitSig === fitSig) return;\n")
                append("            nav.dataset.agyFitSig = fitSig;\n")
                append("            const sizes = [13, 12.5, 12, 11.5, 11, 10.5, 10];\n")
                append("            let chosen = 10;\n")
                append("            for (let i = 0; i < sizes.length; i++) {\n")
                append("              nav.style.setProperty('--agy-hdr-fs', sizes[i] + 'px');\n")
                append("              if (ol.scrollWidth <= nav.clientWidth + 2) {\n")
                append("                chosen = sizes[i];\n")
                append("                break;\n")
                append("              }\n")
                append("            }\n")
                append("            nav.style.setProperty('--agy-hdr-fs', chosen + 'px');\n")
                append("          });\n")
                append("        } catch (err) {}\n")
                append("      }\n")
                append("      let snowDismissTimer = null;\n")
                append("      function setupHolidaySnowDismissAutoHide() {\n")
                append("        if (window.__agySnowDismissBound) return;\n")
                append("        window.__agySnowDismissBound = true;\n")
                append("        const revealBriefly = () => {\n")
                append("          if (!document.body) return;\n")
                append("          document.body.classList.add('agy-snow-dismiss-visible');\n")
                append("          if (snowDismissTimer) clearTimeout(snowDismissTimer);\n")
                append("          snowDismissTimer = setTimeout(() => {\n")
                append("            document.body?.classList?.remove('agy-snow-dismiss-visible');\n")
                append("          }, 3500);\n")
                append("        };\n")
                append("        document.addEventListener('pointerdown', (e) => {\n")
                append("          const t = e.target;\n")
                append("          if (!t || !t.closest) return;\n")
                append("          if (t.closest('[data-testid=\"holiday-frost-dismiss-button\"]')) {\n")
                append("            if (snowDismissTimer) clearTimeout(snowDismissTimer);\n")
                append("            setTimeout(() => document.body?.classList?.remove('agy-snow-dismiss-visible'), 250);\n")
                append("            return;\n")
                append("          }\n")
                append("          if (t.closest('[data-testid=\"holiday-snow-ridge-hit\"]')) {\n")
                append("            revealBriefly();\n")
                append("            return;\n")
                append("          }\n")
                append("          const overlay = document.querySelector('[data-testid=\"holiday-snow-overlay\"]');\n")
                append("          if (overlay && typeof e.clientY === 'number') {\n")
                append("            const r = overlay.getBoundingClientRect();\n")
                append("            if (r.width > 0 && Math.abs(e.clientY - r.top) <= 32 && e.clientX >= r.left && e.clientX <= r.right) {\n")
                append("              revealBriefly();\n")
                append("            }\n")
                append("          }\n")
                append("        }, { capture: true, passive: true });\n")
                append("      }\n")
                append("      function findSidebarSettingsBtn(sb) {\n")
                append("        if (!sb) return null;\n")
                append("        const explicit = sb.querySelector('button[aria-label*=\"Settings\" i]:not(#agy-host-settings-btn), button[data-testid*=\"settings\" i]:not(#agy-host-settings-btn)');\n")
                append("        if (explicit) return explicit;\n")
                append("        const btns = sb.querySelectorAll('button:not(#agy-host-settings-btn)');\n")
                append("        for (const b of btns) {\n")
                append("          const txt = (b.textContent || '').trim().toLowerCase();\n")
                append("          if (txt === 'settings' || b.querySelector('.google-symbols')?.textContent?.trim() === 'settings') return b;\n")
                append("        }\n")
                append("        return null;\n")
                append("      }\n")
                append("      function ensureHostSettingsButton(sb) {\n")
                append("        try {\n")
                append("          if (!sb) return;\n")
                append("          const unlocked = window.__agyHostSettingsUnlocked !== false && localStorage.getItem('agy_host_settings_unlocked') !== '0';\n")
                append("          if (!unlocked || document.getElementById('agy-host-settings-btn')) return;\n")
                append("          const settingsBtn = findSidebarSettingsBtn(sb);\n")
                append("          if (!settingsBtn || !settingsBtn.parentElement) return;\n")
                append("          const hostBtn = document.createElement('button');\n")
                append("          hostBtn.id = 'agy-host-settings-btn';\n")
                append("          hostBtn.type = 'button';\n")
                append("          hostBtn.title = 'Android Host Settings';\n")
                append("          hostBtn.setAttribute('aria-label', 'Host Settings');\n")
                append("          hostBtn.style.cssText = 'display:inline-flex;align-items:center;gap:4px;padding:4px 8px;margin-left:4px;border-radius:8px;font-size:11px;font-weight:600;background:rgba(66,133,244,0.18);color:#8ab4f8;border:1px solid rgba(138,180,248,0.35);cursor:pointer;flex-shrink:0;';\n")
                append("          hostBtn.textContent = 'Host';\n")
                append("          hostBtn.addEventListener('click', (ev) => {\n")
                append("            ev.preventDefault(); ev.stopPropagation();\n")
                append("            agyHaptic('tick');\n")
                append("            try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.openNativeControls?.(); } catch (e) {}\n")
                append("          });\n")
                append("          settingsBtn.insertAdjacentElement('afterend', hostBtn);\n")
                append("        } catch (e) {}\n")
                append("      }\n")
                append("      const AGY_CHAT_FONT_KEY = 'agy_chat_font_scale';\n")
                append("      function getChatFontScale() {\n")
                append("        try {\n")
                append("          const raw = parseFloat(localStorage.getItem(AGY_CHAT_FONT_KEY) || '1');\n")
                append("          if (!isFinite(raw)) return 1;\n")
                append("          return Math.min(1.5, Math.max(0.75, Math.round(raw * 20) / 20));\n")
                append("        } catch (e) { return 1; }\n")
                append("      }\n")
                append("      function applyChatFontScale(scale) {\n")
                append("        const clamped = Math.min(1.5, Math.max(0.75, Math.round(scale * 20) / 20));\n")
                append("        try { localStorage.setItem(AGY_CHAT_FONT_KEY, String(clamped)); } catch (e) {}\n")
                append("        const root = document.documentElement;\n")
                append("        if (root) {\n")
                append("          root.style.setProperty('--agy-chat-scale', String(clamped));\n")
                append("          if (Math.abs(clamped - 1) < 0.001) {\n")
                append("            root.removeAttribute('data-agy-chat-scaled');\n")
                append("          } else {\n")
                append("            root.setAttribute('data-agy-chat-scaled', 'true');\n")
                append("          }\n")
                append("        }\n")
                append("        const valBtn = document.getElementById('agy-chat-font-val');\n")
                append("        if (valBtn) valBtn.textContent = Math.round(clamped * 100) + '%';\n")
                append("      }\n")
                append("      try { applyChatFontScale(getChatFontScale()); } catch (e) {}\n")
                append("      function scheduleFontCtrlHide(ms) {\n")
                append("        if (window.__agyFontLingerTimer) { clearTimeout(window.__agyFontLingerTimer); window.__agyFontLingerTimer = null; }\n")
                append("        document.body?.classList?.add('agy-font-ctrl-visible');\n")
                append("        window.__agyFontLingerTimer = setTimeout(() => {\n")
                append("          window.__agyFontLingerTimer = null;\n")
                append("          const openNow = !!document.querySelector('[data-testid=\"aux-pane-split\"] [data-aux-pane-open=\"true\"], [data-testid=\"aux-pane-split\"] [data-side-panel-open=\"true\"]');\n")
                append("          if (!openNow) document.body?.classList?.remove('agy-font-ctrl-visible');\n")
                append("        }, ms);\n")
                append("      }\n")
                append("      function ensureRightPanelChatFontControls() {\n")
                append("        try {\n")
                append("          const isAuxOpen = !!document.querySelector('[data-testid=\"aux-pane-split\"] [data-aux-pane-open=\"true\"], [data-testid=\"aux-pane-split\"] [data-side-panel-open=\"true\"]');\n")
                append("          if (isAuxOpen) {\n")
                append("            window.__agyWasAuxOpen = true;\n")
                append("            if (window.__agyFontLingerTimer) { clearTimeout(window.__agyFontLingerTimer); window.__agyFontLingerTimer = null; }\n")
                append("            document.body?.classList?.add('agy-font-ctrl-visible');\n")
                append("          } else if (window.__agyWasAuxOpen) {\n")
                append("            window.__agyWasAuxOpen = false;\n")
                append("            scheduleFontCtrlHide(6000);\n")
                append("          }\n")
                append("          const maxBtn = document.querySelector('button[aria-label=\"Maximize Pane\"], button[aria-label=\"Toggle Maximize Side Panel\"]');\n")
                append("          if (!maxBtn || !maxBtn.parentElement) return;\n")
                append("          const existing = document.getElementById('agy-chat-font-ctrl');\n")
                append("          if (existing) {\n")
                append("            if (existing.nextElementSibling !== maxBtn) {\n")
                append("              maxBtn.insertAdjacentElement('beforebegin', existing);\n")
                append("            }\n")
                append("            return;\n")
                append("          }\n")
                append("          const ctrl = document.createElement('div');\n")
                append("          ctrl.id = 'agy-chat-font-ctrl';\n")
                append("          const dec = document.createElement('button');\n")
                append("          dec.id = 'agy-chat-font-dec';\n")
                append("          dec.type = 'button';\n")
                append("          dec.textContent = '-';\n")
                append("          dec.setAttribute('aria-label', 'Decrease chat font size');\n")
                append("          const val = document.createElement('button');\n")
                append("          val.id = 'agy-chat-font-val';\n")
                append("          val.type = 'button';\n")
                append("          val.textContent = Math.round(getChatFontScale() * 100) + '%';\n")
                append("          val.setAttribute('aria-label', 'Reset chat font size');\n")
                append("          const inc = document.createElement('button');\n")
                append("          inc.id = 'agy-chat-font-inc';\n")
                append("          inc.type = 'button';\n")
                append("          inc.textContent = '+';\n")
                append("          inc.setAttribute('aria-label', 'Increase chat font size');\n")
                append("          dec.addEventListener('click', (ev) => {\n")
                append("            ev.preventDefault(); ev.stopPropagation();\n")
                append("            agyHaptic('tick');\n")
                append("            applyChatFontScale(getChatFontScale() - 0.05);\n")
                append("            if (!document.querySelector('[data-testid=\"aux-pane-split\"] [data-aux-pane-open=\"true\"], [data-testid=\"aux-pane-split\"] [data-side-panel-open=\"true\"]')) scheduleFontCtrlHide(6000);\n")
                append("          });\n")
                append("          val.addEventListener('click', (ev) => {\n")
                append("            ev.preventDefault(); ev.stopPropagation();\n")
                append("            agyHaptic('tick');\n")
                append("            applyChatFontScale(1);\n")
                append("            if (!document.querySelector('[data-testid=\"aux-pane-split\"] [data-aux-pane-open=\"true\"], [data-testid=\"aux-pane-split\"] [data-side-panel-open=\"true\"]')) scheduleFontCtrlHide(6000);\n")
                append("          });\n")
                append("          inc.addEventListener('click', (ev) => {\n")
                append("            ev.preventDefault(); ev.stopPropagation();\n")
                append("            agyHaptic('tick');\n")
                append("            applyChatFontScale(getChatFontScale() + 0.05);\n")
                append("            if (!document.querySelector('[data-testid=\"aux-pane-split\"] [data-aux-pane-open=\"true\"], [data-testid=\"aux-pane-split\"] [data-side-panel-open=\"true\"]')) scheduleFontCtrlHide(6000);\n")
                append("          });\n")
                append("          ctrl.appendChild(dec);\n")
                append("          ctrl.appendChild(val);\n")
                append("          ctrl.appendChild(inc);\n")
                append("          maxBtn.insertAdjacentElement('beforebegin', ctrl);\n")
                append("        } catch (e) {}\n")
                append("      }\n")
                append("      function setupMobileKeyboardGuards() {\n")
                append("        if (window.__agyKeyboardGuardsBound) return;\n")
                append("        window.__agyKeyboardGuardsBound = true;\n")
                append("        const isEditableEl = (el) => {\n")
                append("          if (!el || !el.tagName) return false;\n")
                append("          const tag = el.tagName;\n")
                append("          if (tag === 'TEXTAREA') return true;\n")
                append("          if (tag === 'INPUT') {\n")
                append("            const t = (el.type || 'text').toLowerCase();\n")
                append("            return t !== 'button' && t !== 'checkbox' && t !== 'radio' && t !== 'submit' && t !== 'file';\n")
                append("          }\n")
                append("          return el.isContentEditable || el.getAttribute?.('contenteditable') === 'true';\n")
                append("        };\n")
                append("        const isIntentionalInputTap = (target) => {\n")
                append("          if (!target || !target.closest) return false;\n")
                append("          if (target.closest('button, a, select, summary, [role=\"button\"], [aria-haspopup], [data-testid=\"voice-pill\"]')) return false;\n")
                append("          if (target.closest('[role=\"dialog\"], [data-bottom-sheet-popup], .settings-modal-container')) return true;\n")
                append("          if (target.closest('[data-testid=\"agent-input-box\"], #antigravity\\\\.agentSidePanelInputBox')) return true;\n")
                append("          if (isEditableEl(target) && !target.closest('[data-testid=\"conversation-view\"]')) return true;\n")
                append("          return false;\n")
                append("        };\n")
                append("        const dismissKeyboardIfOpen = () => {\n")
                append("          const ae = document.activeElement;\n")
                append("          if (isEditableEl(ae)) {\n")
                append("            try { ae.blur(); } catch (err) {}\n")
                append("          }\n")
                append("          window.__agyLastIntentionalInputTapAt = 0;\n")
                append("          try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.hideKeyboard?.(); } catch (err) {}\n")
                append("        };\n")
                append("        document.addEventListener('pointerdown', (ev) => {\n")
                append("          if (isIntentionalInputTap(ev.target)) {\n")
                append("            window.__agyLastIntentionalInputTapAt = Date.now();\n")
                append("          }\n")
                append("        }, { capture: true, passive: true });\n")
                append("        document.addEventListener('focusin', (ev) => {\n")
                append("          const t = ev.target;\n")
                append("          if (!isEditableEl(t)) return;\n")
                append("          if (t.closest?.('[role=\"dialog\"], [data-bottom-sheet-popup], .settings-modal-container, [data-testid=\"conversation-list-sidebar\"]')) return;\n")
                append("          if (Date.now() - (window.__agyLastIntentionalInputTapAt || 0) > 1200) {\n")
                append("            try { t.blur(); } catch (err) {}\n")
                append("            try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.hideKeyboard?.(); } catch (err) {}\n")
                append("          }\n")
                append("        }, true);\n")
                append("        if (window.visualViewport) {\n")
                append("          window.visualViewport.addEventListener('resize', () => {\n")
                append("            window.__agyKbLastVvResizeAt = Date.now();\n")
                append("          });\n")
                append("        }\n")
                append("        document.addEventListener('click', (ev) => {\n")
                append("          const t = ev.target;\n")
                append("          if (!t || !t.closest) return;\n")
                append("          if (!t.closest('[data-testid=\"conversation-view\"]')) return;\n")
                append("          if (t.closest('[data-testid=\"agent-input-box\"], [data-main-content-header=\"true\"], [role=\"dialog\"], [data-bottom-sheet-popup]')) return;\n")
                append("          if (t.closest('button, a, input, textarea, select, summary, [role=\"button\"], [role=\"menuitem\"], [role=\"tab\"], [role=\"checkbox\"], [role=\"switch\"], [aria-expanded], [data-radix-collection-item], [contenteditable=\"true\"]')) return;\n")
                append("          if (window.getSelection && String(window.getSelection()).trim().length > 0) return;\n")
                append("          if (t.closest('[data-quotable-root], [data-quotable-scope], .whitespace-pre-wrap')) {\n")
                append("            ev.stopPropagation();\n")
                append("          }\n")
                append("        }, true);\n")
                append("        document.addEventListener('touchstart', (ev) => {\n")
                append("          window.__agyKbTouchY = ev.touches?.[0]?.clientY ?? 0;\n")
                append("          window.__agyKbTouchInEditor = !!ev.target?.closest?.('[data-testid=\"agent-input-box\"], #antigravity\\\\.agentSidePanelInputBox, [contenteditable=\"true\"], textarea, input');\n")
                append("        }, { capture: true, passive: true });\n")
                append("        document.addEventListener('touchmove', (ev) => {\n")
                append("          if (window.__agyKbTouchInEditor) return;\n")
                append("          const dy = Math.abs((ev.touches?.[0]?.clientY ?? 0) - (window.__agyKbTouchY || 0));\n")
                append("          if (dy > 18) {\n")
                append("            window.__agyKbLastUserScrollMoveAt = Date.now();\n")
                append("            if (isEditableEl(document.activeElement)) {\n")
                append("              dismissKeyboardIfOpen();\n")
                append("            }\n")
                append("          }\n")
                append("        }, { capture: true, passive: true });\n")
                append("        document.addEventListener('scroll', (ev) => {\n")
                append("          const now = Date.now();\n")
                append("          if (now - (window.__agyKbLastUserScrollMoveAt || 0) > 450) return;\n")
                append("          if (now - (window.__agyKbLastVvResizeAt || 0) < 450) return;\n")
                append("          if (now - (window.__agyLastIntentionalInputTapAt || 0) < 800) return;\n")
                append("          const t = ev.target;\n")
                append("          if (t?.closest?.('[data-testid=\"conversation-view\"]') && !t?.closest?.('[data-testid=\"agent-input-box\"]')) {\n")
                append("            if (isEditableEl(document.activeElement)) dismissKeyboardIfOpen();\n")
                append("          }\n")
                append("        }, { capture: true, passive: true });\n")
                append("      }\n")
                append("      try { setupMobileKeyboardGuards(); } catch (e) {}\n")
                append("      function setupSmartScrollArrows() {\n")
                append("        if (window.__agySmartScrollArrowsBound) return;\n")
                append("        window.__agySmartScrollArrowsBound = true;\n")
                append("        const lastTopMap = new WeakMap();\n")
                append("        let hideTimer = null;\n")
                append("        let lastUserScrollGestureAt = 0;\n")
                append("        const markGesture = () => { lastUserScrollGestureAt = Date.now(); };\n")
                append("        document.addEventListener('touchstart', markGesture, { capture: true, passive: true });\n")
                append("        document.addEventListener('touchmove', markGesture, { capture: true, passive: true });\n")
                append("        document.addEventListener('wheel', markGesture, { capture: true, passive: true });\n")
                append("        const showDir = (dir) => {\n")
                append("          if (!document.body) return;\n")
                append("          if (dir === 'up') {\n")
                append("            document.body.classList.add('agy-show-scroll-up');\n")
                append("            document.body.classList.remove('agy-show-scroll-down');\n")
                append("          } else {\n")
                append("            document.body.classList.add('agy-show-scroll-down');\n")
                append("            document.body.classList.remove('agy-show-scroll-up');\n")
                append("          }\n")
                append("          if (hideTimer) clearTimeout(hideTimer);\n")
                append("          hideTimer = setTimeout(() => {\n")
                append("            document.body?.classList?.remove('agy-show-scroll-up', 'agy-show-scroll-down');\n")
                append("          }, 2000);\n")
                append("        };\n")
                append("        document.addEventListener('scroll', (ev) => {\n")
                append("          if (Date.now() - lastUserScrollGestureAt > 700) return;\n")
                append("          const el = ev.target;\n")
                append("          if (!el || typeof el.scrollTop !== 'number' || !el.closest) return;\n")
                append("          if (!el.closest('[data-testid=\"conversation-view\"]') || el.closest('[data-testid=\"agent-input-box\"]')) return;\n")
                append("          const cur = el.scrollTop;\n")
                append("          const prev = lastTopMap.get(el);\n")
                append("          lastTopMap.set(el, cur);\n")
                append("          if (prev === undefined) return;\n")
                append("          const delta = cur - prev;\n")
                append("          if (delta < -6) showDir('up');\n")
                append("          else if (delta > 6) showDir('down');\n")
                append("        }, { capture: true, passive: true });\n")
                append("        document.addEventListener('click', (ev) => {\n")
                append("          const btn = ev.target?.closest?.('button[aria-label=\"Scroll to Top\"], button[aria-label^=\"Scroll to Bottom\"]');\n")
                append("          if (btn) {\n")
                append("            if (hideTimer) clearTimeout(hideTimer);\n")
                append("            setTimeout(() => document.body?.classList?.remove('agy-show-scroll-up', 'agy-show-scroll-down'), 150);\n")
                append("          }\n")
                append("        }, { capture: true, passive: true });\n")
                append("      }\n")
                append("      try { setupSmartScrollArrows(); } catch (e) {}\n")
                append("      let hostHoldTimer = null;\n")
                append("      let hostHoldSecs = 0;\n")
                append("      let suppressSettingsClick = false;\n")
                append("      function clearHostHold() {\n")
                append("        if (hostHoldTimer) { clearInterval(hostHoldTimer); hostHoldTimer = null; }\n")
                append("        hostHoldSecs = 0;\n")
                append("        const pill = document.getElementById('agy-host-countdown-pill');\n")
                append("        if (pill) pill.remove();\n")
                append("      }\n")
                append("      function updateCountdownPill(rem, locking) {\n")
                append("        let pill = document.getElementById('agy-host-countdown-pill');\n")
                append("        if (!pill && document.body) {\n")
                append("          pill = document.createElement('div');\n")
                append("          pill.id = 'agy-host-countdown-pill';\n")
                append("          pill.style.cssText = 'position:fixed;bottom:76px;left:50%;transform:translateX(-50%);z-index:2147483647;background:rgba(24,24,27,0.94);color:#e4e4e7;border:1px solid rgba(138,180,248,0.4);padding:6px 14px;border-radius:999px;font-size:12px;font-weight:600;box-shadow:0 4px 16px rgba(0,0,0,0.4);pointer-events:none;';\n")
                append("          document.body.appendChild(pill);\n")
                append("        }\n")
                append("        if (pill) pill.textContent = (locking ? 'Hide Host Settings in ' : 'Host Settings in ') + rem + 's...';\n")
                append("      }\n")
                append("      let uiSyncRaf = 0;\n")
                append("      let uiSyncTimer = 0;\n")
                append("      const scheduleMobileUiSync = (mutations) => {\n")
                append("        if (isDraggingDrawer || isSidebarAnimating) return;\n")
                append("        if (Array.isArray(mutations) && mutations.length > 0) {\n")
                append("          let allInsideEditor = true;\n")
                append("          for (let i = 0; i < mutations.length; i++) {\n")
                append("            const t = mutations[i].target;\n")
                append("            const el = t && t.nodeType === 1 ? t : t?.parentElement;\n")
                append("            if (!el || !el.closest || !el.closest('[contenteditable=\"true\"], textarea, input')) {\n")
                append("              allInsideEditor = false;\n")
                append("              break;\n")
                append("            }\n")
                append("          }\n")
                append("          if (allInsideEditor) return;\n")
                append("          if (uiSyncTimer) return;\n")
                append("          uiSyncTimer = setTimeout(() => { uiSyncTimer = 0; syncMobileUiState(); }, 95);\n")
                append("          return;\n")
                append("        }\n")
                append("        if (uiSyncRaf) return;\n")
                append("        uiSyncRaf = requestAnimationFrame(() => { uiSyncRaf = 0; syncMobileUiState(); });\n")
                append("      };\n")
                append("      const uiObs = new MutationObserver((muts) => scheduleMobileUiSync(muts));\n")
                append("      if (document.body) uiObs.observe(document.body, { childList: true, subtree: true });\n")
                append("      else document.addEventListener('DOMContentLoaded', () => uiObs.observe(document.body, { childList: true, subtree: true }));\n")
                append("      document.addEventListener('pointerdown', (e) => {\n")
                append("        const btn = e.target && e.target.closest ? e.target.closest('button') : null;\n")
                append("        if (btn && window.__ANTIGRAVITY_ANDROID_BRIDGE__?.startSpeechToText && isComposerMicButton(btn)) {\n")
                append("          e.preventDefault();\n")
                append("          e.stopPropagation();\n")
                append("        }\n")
                append("        const sb = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("        const settingsBtn = sb ? findSidebarSettingsBtn(sb) : null;\n")
                append("        if (settingsBtn && (e.target === settingsBtn || settingsBtn.contains(e.target))) {\n")
                append("          clearHostHold();\n")
                append("          hostHoldSecs = 0;\n")
                append("          const wasUnlocked = window.__agyHostSettingsUnlocked !== false && localStorage.getItem('agy_host_settings_unlocked') !== '0';\n")
                append("          hostHoldTimer = setInterval(() => {\n")
                append("            hostHoldSecs++;\n")
                append("            if (hostHoldSecs >= 5 && hostHoldSecs < 10) {\n")
                append("              agyHaptic('tick');\n")
                append("              updateCountdownPill(10 - hostHoldSecs, wasUnlocked);\n")
                append("            } else if (hostHoldSecs >= 10) {\n")
                append("              clearHostHold();\n")
                append("              suppressSettingsClick = true;\n")
                append("              const nextUnlocked = !wasUnlocked;\n")
                append("              window.__agyHostSettingsUnlocked = nextUnlocked;\n")
                append("              try {\n")
                append("                localStorage.setItem('agy_host_settings_unlocked', nextUnlocked ? '1' : '0');\n")
                append("              } catch (err) {}\n")
                append("              agyHaptic('confirm');\n")
                append("              if (nextUnlocked) {\n")
                append("                ensureHostSettingsButton(sb);\n")
                append("              } else {\n")
                append("                document.getElementById('agy-host-settings-btn')?.remove();\n")
                append("              }\n")
                append("            }\n")
                append("          }, 1000);\n")
                append("        }\n")
                append("      }, true);\n")
                append("      document.addEventListener('pointerup', clearHostHold, true);\n")
                append("      document.addEventListener('pointercancel', clearHostHold, true);\n")
                append("      document.addEventListener('contextmenu', (e) => {\n")
                append("        const inSidebar = !!(document.body?.classList?.contains('agy-sidebar-open') && (!e.target.closest || !e.target.closest('textarea, input, [contenteditable=\"true\"]'))) || !!(e.target && e.target.closest && e.target.closest('.agy-shell [role=\"navigation\"], [data-testid=\"sidebar-split\"], [data-testid=\"conversation-list-sidebar\"], [data-sidebar-row-id], [data-sidebar-section-drop-id], [data-project-card=\"true\"], a[href*=\"/conversation\"]'));\n")
                append("        if (window.__agySwipeDetected || isDraggingDrawer || isSidebarAnimating || Date.now() < (window.__agySuppressContextUntil || 0) || inSidebar) {\n")
                append("          e.preventDefault();\n")
                append("          e.stopImmediatePropagation();\n")
                append("          return;\n")
                append("        }\n")
                append("        if (e.target && e.target.closest && e.target.closest('[data-testid=\"conversation-view\"], textarea, [contenteditable=\"true\"]')) {\n")
                append("          e.stopImmediatePropagation();\n")
                append("        }\n")
                append("      }, true);\n")
                append("      document.addEventListener('click', (e) => {\n")
                append("        if (suppressSettingsClick) {\n")
                append("          suppressSettingsClick = false;\n")
                append("          e.preventDefault(); e.stopPropagation();\n")
                append("          return;\n")
                append("        }\n")
                append("        if ((suppressNextClick || isSidebarAnimating) && e.isTrusted) {\n")
                append("          e.preventDefault();\n")
                append("          e.stopPropagation();\n")
                append("          return;\n")
                append("        }\n")
                append("        if (e.isTrusted) {\n")
                append("          const settingsBd = e.target.closest('.settings-modal-container .bg-black\\\\/45.z-40');\n")
                append("          const settingsClose = e.target.closest('.settings-modal-container .surface-opaque.bg-sidebar.z-50 > div:first-child button');\n")
                append("          if ((settingsBd || settingsClose) && !e.target.__agyAllowSettingsClose) {\n")
                append("            const sbDrawer = document.querySelector('.settings-modal-container .surface-opaque.bg-sidebar.z-50');\n")
                append("            const sbBackdrop = document.querySelector('.settings-modal-container .bg-black\\\\/45.z-40');\n")
                append("            if (sbDrawer && !sbDrawer.classList.contains('agy-settings-sb-closing')) {\n")
                append("              e.preventDefault(); e.stopPropagation();\n")
                append("              sbDrawer.classList.add('agy-settings-sb-closing');\n")
                append("              if (sbBackdrop) sbBackdrop.classList.add('agy-settings-bd-closing');\n")
                append("              const targetBtn = settingsBd || settingsClose;\n")
                append("              setTimeout(() => { try { targetBtn.__agyAllowSettingsClose = true; targetBtn.click(); } catch (_) {} }, 195);\n")
                append("              return;\n")
                append("            }\n")
                append("          }\n")
                append("        }\n")
                append("        setTimeout(syncMobileUiState, 50);\n")
                append("        const custBtn = e.target.closest && e.target.closest('[data-testid=\"customize-sidebar-button\"], button[aria-label=\"Customize Sidebar\"]');\n")
                append("        if (custBtn) {\n")
                append("          const wasMenuOpen = !!document.querySelector('[data-testid=\"customize-sidebar-menu\"]');\n")
                append("          setTimeout(() => {\n")
                append("            try {\n")
                append("              const isMenuOpen = !!document.querySelector('[data-testid=\"customize-sidebar-menu\"]');\n")
                append("              if (isMenuOpen !== wasMenuOpen) return;\n")
                append("              const fk = Object.keys(custBtn).find((k) => k.startsWith('__reactFiber'));\n")
                append("              let cur = fk ? custBtn[fk] : null;\n")
                append("              while (cur && cur.type?.name !== 'eMd') cur = cur.return;\n")
                append("              let w = cur?.return?.sibling;\n")
                append("              if (!w || typeof w.memoizedProps?.onOpenChange !== 'function') {\n")
                append("                let p = fk ? custBtn[fk] : null;\n")
                append("                const searchMenu = (f, d) => {\n")
                append("                  if (!f || d > 20) return null;\n")
                append("                  if (f.memoizedProps && typeof f.memoizedProps.onOpenChange === 'function' && f.memoizedProps.setGroupBy) return f;\n")
                append("                  return searchMenu(f.child, d + 1) || searchMenu(f.sibling, d + 1);\n")
                append("                };\n")
                append("                while (p && !w) {\n")
                append("                  if (p.type?.name === 'a9d' || p.memoizedProps?.className?.includes?.('relative')) {\n")
                append("                    w = searchMenu(p, 0);\n")
                append("                  }\n")
                append("                  p = p.return;\n")
                append("                }\n")
                append("              }\n")
                append("              if (w && typeof w.memoizedProps?.onOpenChange === 'function') {\n")
                append("                w.memoizedProps.onOpenChange(!w.memoizedProps.open);\n")
                append("              }\n")
                append("            } catch (_) {}\n")
                append("          }, 30);\n")
                append("        }\n")
                append("        const micBtn = e.target.closest('button');\n")
                append("        if (micBtn && window.__ANTIGRAVITY_ANDROID_BRIDGE__?.startSpeechToText && isComposerMicButton(micBtn)) {\n")
                append("          e.preventDefault();\n")
                append("          e.stopPropagation();\n")
                append("          const nowTs = Date.now();\n")
                append("          if (nowTs - (window.__agyMicClickAt || 0) < 400) return;\n")
                append("          window.__agyMicClickAt = nowTs;\n")
                append("          try {\n")
                append("            if (window.__agyVoiceRecording) {\n")
                append("              window.__agyResetMicVisual?.();\n")
                append("              window.__ANTIGRAVITY_ANDROID_BRIDGE__.stopSpeechToText();\n")
                append("            } else {\n")
                append("              window.__agySetMicVisual?.(micBtn, true);\n")
                append("              window.__ANTIGRAVITY_ANDROID_BRIDGE__.startSpeechToText();\n")
                append("            }\n")
                append("          } catch (err) { window.__agyResetMicVisual?.(); }\n")
                append("          return;\n")
                append("        }\n")
                append("        const sidebar = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("        if (sidebar && sidebar.contains(e.target) && isSbOpen(sidebar)) {\n")
                append("          const btn = e.target.closest('button');\n")
                append("          const btnLabel = btn && btn.textContent ? btn.textContent.trim() : '';\n")
                append("          const isNavBtn = btnLabel === 'Automations' || btnLabel === 'Customizations' || btnLabel === 'New Conversation' || btnLabel === 'Conversation History';\n")
                append("          const navLink = e.target.closest('[data-testid=\"new-conversation-button\"], [data-testid=\"app-icon-new-conversation-button\"], a[href^=\"/c/\"], a[href^=\"/?\"], a[href=\"/\"], a[href^=\"/history\"], a[href^=\"/customizations\"], a[href^=\"/automations\"]');\n")
                append("          if (navLink || isNavBtn) {\n")
                append("            agyHaptic('click_sound');\n")
                append("            setTimeout(() => {\n")
                append("              if (!isTabletViewport()) {\n")
                append("                const sb = document.querySelector('.agy-shell .flex-1 [data-testid=sidebar-split] > .flex:first-child');\n")
                append("                if (isSbOpen(sb)) {\n")
                append("                  const toggleBtn = document.querySelector('[aria-label=\"Toggle Sidebar\"]');\n")
                append("                  if (toggleBtn) toggleBtn.click();\n")
                append("                }\n")
                append("              }\n")
                append("            }, 80);\n")
                append("          }\n")
                append("        }\n")
                append("        const dlAnchor = e.target && e.target.closest ? e.target.closest('a[href]') : null;\n")
                append("        if (dlAnchor) {\n")
                append("          const rawHref = dlAnchor.getAttribute('href') || '';\n")
                append("          const absHref = dlAnchor.href || rawHref;\n")
                append("          const isExplicitDownload = dlAnchor.hasAttribute('download') || absHref.startsWith('blob:') || absHref.startsWith('data:');\n")
                append("          const isExternalHttp = /^https?:\\/\\//i.test(absHref) && !absHref.startsWith(location.origin);\n")
                append("          const isLikelyFileUrl = isExternalHttp && (\n")
                append("            /[?&](?:download|export|alt=media|response-content-disposition)=/i.test(absHref) ||\n")
                append("            /\\.(?:zip|tar|gz|pdf|json|txt|md|csv|log|py|js|ts|kt|java|xml|yaml|yml|png|jpg|jpeg|webp|apk)(?:[?#]|$)/i.test(absHref)\n")
                append("          );\n")
                append("          if (isExplicitDownload || isLikelyFileUrl) {\n")
                append("            e.preventDefault();\n")
                append("            e.stopPropagation();\n")
                append("            if (window.__agyHandleDownloadLink) {\n")
                append("              window.__agyHandleDownloadLink(absHref, dlAnchor.getAttribute('download') || '');\n")
                append("            }\n")
                append("            return;\n")
                append("          }\n")
                append("        }\n")
                append("      }, true);\n")
                append("      window.__agyHandleDownloadLink = function(url, filenameHint) {\n")
                append("        try {\n")
                append("          const b = window.__ANTIGRAVITY_ANDROID_BRIDGE__;\n")
                append("          if (!b) return false;\n")
                append("          if (typeof url === 'string' && (url.startsWith('blob:') || url.startsWith('data:'))) {\n")
                append("            fetch(url).then(function(res) { return res.blob(); }).then(function(blob) {\n")
                append("              const reader = new FileReader();\n")
                append("              reader.onloadend = function() {\n")
                append("                if (typeof reader.result === 'string' && b.downloadBase64File) {\n")
                append("                  b.downloadBase64File(reader.result, filenameHint || 'download', blob.type || '');\n")
                append("                }\n")
                append("              };\n")
                append("              reader.readAsDataURL(blob);\n")
                append("            }).catch(function(err) {\n")
                append("              if (url.startsWith('data:') && b.downloadBase64File) {\n")
                append("                b.downloadBase64File(url, filenameHint || 'download', '');\n")
                append("              }\n")
                append("            });\n")
                append("            return true;\n")
                append("          }\n")
                append("          if (typeof url === 'string' && b.downloadUrl) {\n")
                append("            b.downloadUrl(url, filenameHint || '');\n")
                append("            return true;\n")
                append("          }\n")
                append("        } catch (err) {}\n")
                append("        return false;\n")
                append("      };\n")
                append("      if (typeof HTMLAnchorElement !== 'undefined' && HTMLAnchorElement.prototype && HTMLAnchorElement.prototype.click) {\n")
                append("        const origAnchorClick = HTMLAnchorElement.prototype.click;\n")
                append("        HTMLAnchorElement.prototype.click = function() {\n")
                append("          try {\n")
                append("            const href = this.href || this.getAttribute('href') || '';\n")
                append("            const isExplicitDownload = this.hasAttribute('download') || href.startsWith('blob:') || href.startsWith('data:');\n")
                append("            if (isExplicitDownload && window.__agyHandleDownloadLink && window.__agyHandleDownloadLink(href, this.download || this.getAttribute('download') || '')) {\n")
                append("              return;\n")
                append("            }\n")
                append("          } catch (err) {}\n")
                append("          return origAnchorClick.apply(this, arguments);\n")
                append("        };\n")
                append("      }\n")
                append("      const origWindowOpen = window.open;\n")
                append("      window.open = function(url) {\n")
                append("        if (typeof url === 'string' && /^https?:\\/\\//i.test(url) && !url.startsWith(location.origin)) {\n")
                append("          try {\n")
                append("            if (location.pathname.includes('/customizations') || /accounts\\.google\\.com|oauth|authorize|login|signin|consent|auth/i.test(url)) {\n")
                append("              window.__agyPendingAuthReturn = Date.now();\n")
                append("            }\n")
                append("            const b = window.__ANTIGRAVITY_ANDROID_BRIDGE__;\n")
                append("            if (b && b.openExternal) { b.openExternal(url); return null; }\n")
                append("          } catch (err) {}\n")
                append("        }\n")
                append("        return origWindowOpen ? origWindowOpen.apply(window, arguments) : null;\n")
                append("      };\n")
                append("      window.__agySetMicVisual = function(btn, active) {\n")
                append("        window.__agyVoiceRecording = !!active;\n")
                append("        try {\n")
                append("          if (document.body) document.body.classList.toggle('agy-voice-recording', !!active);\n")
                append("          applyMicVisualToButton(btn || findComposerMicButton(), active);\n")
                append("        } catch (err) {}\n")
                append("      };\n")
                append("      window.__agyResetMicVisual = function() {\n")
                append("        window.__agyVoiceRecording = false;\n")
                append("        try {\n")
                append("          if (document.body) document.body.classList.remove('agy-voice-recording');\n")
                append("          document.querySelectorAll('button.agy-mic-recording, button[data-tooltip-id=\"input-send-button-record-tooltip\"], button[aria-label*=\"Record\" i], button[aria-label*=\"voice\" i]').forEach((b) => {\n")
                append("            applyMicVisualToButton(b, false);\n")
                append("          });\n")
                append("        } catch (err) {}\n")
                append("      };\n")
                append("      function tryInsertIntoEditor(editor, value) {\n")
                append("        if (!editor) return false;\n")
                append("        window.__agyAllowFocusUntil = Date.now() + 800;\n")
                append("        editor.focus();\n")
                append("        try {\n")
                append("          const sel = window.getSelection();\n")
                append("          if (sel && (!sel.rangeCount || !editor.contains(sel.anchorNode))) {\n")
                append("            const range = document.createRange();\n")
                append("            range.selectNodeContents(editor);\n")
                append("            range.collapse(false);\n")
                append("            sel.removeAllRanges();\n")
                append("            sel.addRange(range);\n")
                append("          }\n")
                append("        } catch (err) {}\n")
                append("        let ok = false;\n")
                append("        try {\n")
                append("          ok = !!document.execCommand('insertText', false, value);\n")
                append("        } catch (err) {}\n")
                append("        if (!ok) {\n")
                append("          try {\n")
                append("            const dt = new DataTransfer();\n")
                append("            dt.setData('text/plain', value);\n")
                append("            ok = editor.dispatchEvent(new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true }));\n")
                append("          } catch (err) {}\n")
                append("        }\n")
                append("        if (!ok) {\n")
                append("          try {\n")
                append("            editor.dispatchEvent(new InputEvent('beforeinput', { inputType: 'insertText', data: value, bubbles: true, cancelable: true }));\n")
                append("            ok = true;\n")
                append("          } catch (err) {}\n")
                append("        }\n")
                append("        return ok;\n")
                append("      }\n")
                append("      let lastSpeechText = '';\n")
                append("      let lastSpeechAt = 0;\n")
                append("      window.__insertRecognizedSpeech = function(text) {\n")
                append("        window.__agyResetMicVisual();\n")
                append("        if (!text) return;\n")
                append("        const clean = text.trim();\n")
                append("        if (!clean) return;\n")
                append("        const now = Date.now();\n")
                append("        if (clean === lastSpeechText && now - lastSpeechAt < 1200) return;\n")
                append("        lastSpeechText = clean;\n")
                append("        lastSpeechAt = now;\n")
                append("        const value = clean + ' ';\n")
                append("        const editor = document.querySelector('[data-lexical-editor=\"true\"], [contenteditable=\"true\"]');\n")
                append("        if (editor) {\n")
                append("          const beforeText = editor.textContent || '';\n")
                append("          const inserted = tryInsertIntoEditor(editor, value);\n")
                append("          if (!inserted) {\n")
                append("            setTimeout(() => {\n")
                append("              const curText = editor.textContent || '';\n")
                append("              if (curText === beforeText) {\n")
                append("                tryInsertIntoEditor(editor, value);\n")
                append("              }\n")
                append("            }, 60);\n")
                append("          }\n")
                append("        }\n")
                append("      };\n")
                append("      document.addEventListener('selectstart', (e) => {\n")
                append("        if (e.target && e.target.closest && e.target.closest('[role=\"navigation\"]')) {\n")
                append("          e.preventDefault();\n")
                append("        }\n")
                append("      }, true);\n")
                append("    })();\n")
                append("    (function() {\n")
                append("      let isTouchScrollingChat = false;\n")
                append("      let userPausedScrollAt = 0;\n")
                append("      const lastTopMap = new WeakMap();\n")
                append("      const lastHeightMap = new WeakMap();\n")
                append("      const origScrollTo = Element.prototype.scrollTo;\n")
                append("      function isChatViewport(el) {\n")
                append("        return !!(el && el.getAttribute && el.getAttribute('data-testid') === 'autoscroll-viewport');\n")
                append("      }\n")
                append("      function distFromBottom(el) {\n")
                append("        return Math.max(0, (el.scrollHeight || 0) - (el.clientHeight || 0) - (el.scrollTop || 0));\n")
                append("      }\n")
                append("      function snapViewportToBottom(vp) {\n")
                append("        if (!vp) return;\n")
                append("        const maxTop = Math.max(0, (vp.scrollHeight || 0) - (vp.clientHeight || 0));\n")
                append("        origScrollTo.call(vp, { top: maxTop, behavior: 'auto' });\n")
                append("      }\n")
                append("      if (typeof ResizeObserver !== 'undefined') {\n")
                append("        const ro = new ResizeObserver((entries) => {\n")
                append("          for (const entry of entries) {\n")
                append("            const vp = entry.target;\n")
                append("            if (!isChatViewport(vp)) continue;\n")
                append("            const prevH = lastHeightMap.has(vp) ? lastHeightMap.get(vp) : vp.clientHeight;\n")
                append("            const curH = vp.clientHeight;\n")
                append("            lastHeightMap.set(vp, curH);\n")
                append("            if (curH > prevH + 40) {\n")
                append("              const explicit = (window.__agyAllowAutoScrollUntil || 0) > Date.now();\n")
                append("              if (explicit || (Date.now() - userPausedScrollAt) > 2500) {\n")
                append("                requestAnimationFrame(() => snapViewportToBottom(vp));\n")
                append("              }\n")
                append("            }\n")
                append("          }\n")
                append("        });\n")
                append("        const observeVp = () => {\n")
                append("          const vp = document.querySelector('[data-testid=\"autoscroll-viewport\"]');\n")
                append("          if (vp && !vp.__agyRoObserved) {\n")
                append("            vp.__agyRoObserved = true;\n")
                append("            lastHeightMap.set(vp, vp.clientHeight);\n")
                append("            ro.observe(vp);\n")
                append("          }\n")
                append("        };\n")
                append("        new MutationObserver(observeVp).observe(document.documentElement, { childList: true, subtree: true });\n")
                append("        if (document.readyState !== 'loading') observeVp();\n")
                append("        else document.addEventListener('DOMContentLoaded', observeVp);\n")
                append("      }\n")
                append("      document.addEventListener('touchstart', (e) => {\n")
                append("        const vp = e.target && e.target.closest ? e.target.closest('[data-testid=\"autoscroll-viewport\"]') : null;\n")
                append("        if (vp) {\n")
                append("          isTouchScrollingChat = true;\n")
                append("          lastTopMap.set(vp, vp.scrollTop);\n")
                append("          lastHeightMap.set(vp, vp.clientHeight);\n")
                append("        }\n")
                append("      }, { capture: true, passive: true });\n")
                append("      document.addEventListener('touchmove', (e) => {\n")
                append("        const vp = e.target && e.target.closest ? e.target.closest('[data-testid=\"autoscroll-viewport\"]') : null;\n")
                append("        if (vp) {\n")
                append("          isTouchScrollingChat = true;\n")
                append("          userPausedScrollAt = Date.now();\n")
                append("          if (distFromBottom(vp) > 48) window.__agyAllowAutoScrollUntil = 0;\n")
                append("        }\n")
                append("      }, { capture: true, passive: true });\n")
                append("      const endChatTouch = () => { isTouchScrollingChat = false; };\n")
                append("      window.addEventListener('touchend', endChatTouch, { capture: true, passive: true });\n")
                append("      window.addEventListener('touchcancel', endChatTouch, { capture: true, passive: true });\n")
                append("      document.addEventListener('scroll', (e) => {\n")
                append("        const vp = e.target;\n")
                append("        if (!isChatViewport(vp)) return;\n")
                append("        const prevH = lastHeightMap.has(vp) ? lastHeightMap.get(vp) : vp.clientHeight;\n")
                append("        const curH = vp.clientHeight;\n")
                append("        if (curH !== prevH) {\n")
                append("          lastHeightMap.set(vp, curH);\n")
                append("          lastTopMap.set(vp, vp.scrollTop);\n")
                append("          return;\n")
                append("        }\n")
                append("        const prev = lastTopMap.has(vp) ? lastTopMap.get(vp) : vp.scrollTop;\n")
                append("        const cur = vp.scrollTop;\n")
                append("        lastTopMap.set(vp, cur);\n")
                append("        if (cur < prev - 2 || (isTouchScrollingChat && distFromBottom(vp) > 36)) {\n")
                append("          userPausedScrollAt = Date.now();\n")
                append("          if (distFromBottom(vp) > 48) window.__agyAllowAutoScrollUntil = 0;\n")
                append("        }\n")
                append("      }, { capture: true, passive: true });\n")
                append("      document.addEventListener('contextmenu', (e) => {\n")
                append("        const inSidebar = !!(document.body?.classList?.contains('agy-sidebar-open') && (!e.target.closest || !e.target.closest('textarea, input, [contenteditable=\"true\"]'))) || !!(e.target && e.target.closest && e.target.closest('.agy-shell [role=\"navigation\"], [data-testid=\"sidebar-split\"], [data-testid=\"conversation-list-sidebar\"], [data-sidebar-row-id], [data-sidebar-section-drop-id], [data-project-card=\"true\"], a[href*=\"/conversation\"]'));\n")
                append("        if (window.__agySwipeDetected || isDraggingDrawer || isSidebarAnimating || Date.now() < (window.__agySuppressContextUntil || 0) || inSidebar) {\n")
                append("          e.preventDefault();\n")
                append("          e.stopImmediatePropagation();\n")
                append("          return;\n")
                append("        }\n")
                append("        if (e.target && e.target.closest && e.target.closest('[data-testid=\"conversation-view\"], textarea, [contenteditable=\"true\"]')) {\n")
                append("          e.stopImmediatePropagation();\n")
                append("        }\n")
                append("      }, true);\n")
                append("      document.addEventListener('click', (e) => {\n")
                append("        if (e.target && e.target.closest && (e.target.closest('.agy-scroll-bottom') || e.target.closest('[aria-label=\"Send message\"]'))) {\n")
                append("          userPausedScrollAt = 0;\n")
                append("          window.__agyAllowAutoScrollUntil = Date.now() + 2500;\n")
                append("        }\n")
                append("      }, true);\n")
                append("      Element.prototype.scrollTo = function(arg1, arg2) {\n")
                append("        if (isChatViewport(this)) {\n")
                append("          const targetTop = (typeof arg1 === 'object' && arg1 !== null) ? arg1.top : arg2;\n")
                append("          const allowExplicit = (window.__agyAllowAutoScrollUntil || 0) > Date.now();\n")
                append("          const maxTop = Math.max(0, this.scrollHeight - this.clientHeight);\n")
                append("          const isBottomJump = typeof targetTop === 'number' && targetTop >= maxTop - 16 && maxTop > 80;\n")
                append("          const loadingOlder = (Date.now() - (window.__agyLastOlderLoadAt || 0)) < 5000;\n")
                append("          const initialOpen = (Date.now() - (window.__agyConvOpenedAt || 0)) < 1500 && this.scrollTop <= 4 && !isTouchScrollingChat && userPausedScrollAt === 0;\n")
                append("          if (!allowExplicit && isBottomJump && (loadingOlder || (!initialOpen && (isTouchScrollingChat || distFromBottom(this) > 48 || (Date.now() - userPausedScrollAt) < 1200)))) {\n")
                append("            return;\n")
                append("          }\n")
                append("        }\n")
                append("        return origScrollTo.apply(this, arguments);\n")
                append("      };\n")
                append("    })();\n")
                append("    (function setupPhase2GesturesAndZoom() {\n")
                append("      if (window.__agyPhase2GesturesInstalled) return;\n")
                append("      window.__agyPhase2GesturesInstalled = true;\n")
                append("      // 1. Pinch-to-Zoom Lightbox for Images & Mermaid Diagrams\n")
                append("      function openZoomOverlay(srcEl) {\n")
                append("        if (!srcEl || document.getElementById('agy-zoom-overlay')) return;\n")
                append("        const overlay = document.createElement('div');\n")
                append("        overlay.id = 'agy-zoom-overlay';\n")
                append("        overlay.style.cssText = 'position:fixed;inset:0;z-index:2147483646;background:rgba(0,0,0,0.92);display:flex;align-items:center;justify-content:center;touch-action:none;overflow:hidden;';\n")
                append("        const closeBtn = document.createElement('button');\n")
                append("        closeBtn.textContent = '✕';\n")
                append("        closeBtn.style.cssText = 'position:fixed;top:max(16px,var(--ag-status-bar-top,16px));right:16px;z-index:2147483647;width:36px;height:36px;border-radius:999px;background:rgba(39,39,42,0.85);color:#fff;font-size:18px;border:1px solid rgba(255,255,255,0.2);';\n")
                append("        const stage = document.createElement('div');\n")
                append("        stage.style.cssText = 'max-width:94vw;max-height:86vh;transform-origin:center center;transition:transform 60ms linear;';\n")
                append("        if (srcEl.tagName === 'IMG') {\n")
                append("          const img = document.createElement('img');\n")
                append("          img.src = srcEl.currentSrc || srcEl.src;\n")
                append("          img.style.cssText = 'max-width:94vw;max-height:86vh;object-fit:contain;border-radius:8px;user-select:none;-webkit-user-drag:none;';\n")
                append("          stage.appendChild(img);\n")
                append("        } else {\n")
                append("          const clone = srcEl.cloneNode(true);\n")
                append("          clone.style.cssText = 'max-width:92vw;max-height:82vh;background:#111;padding:12px;border-radius:10px;';\n")
                append("          stage.appendChild(clone);\n")
                append("        }\n")
                append("        let scale = 1, tx = 0, ty = 0, startDist = 0, startScale = 1, panX = 0, panY = 0, lastTap = 0, lastMidX = 0, lastMidY = 0;\n")
                append("        const applyTf = () => { stage.style.transform = 'translate3d(' + tx + 'px,' + ty + 'px,0) scale(' + scale + ')'; };\n")
                append("        overlay.addEventListener('touchstart', (ev) => {\n")
                append("          if (ev.touches.length === 2) {\n")
                append("            startDist = Math.hypot(ev.touches[0].clientX - ev.touches[1].clientX, ev.touches[0].clientY - ev.touches[1].clientY);\n")
                append("            startScale = scale;\n")
                append("            lastMidX = (ev.touches[0].clientX + ev.touches[1].clientX) / 2;\n")
                append("            lastMidY = (ev.touches[0].clientY + ev.touches[1].clientY) / 2;\n")
                append("          } else if (ev.touches.length === 1) {\n")
                append("            const now = Date.now();\n")
                append("            if (now - lastTap < 280) { scale = scale > 1.2 ? 1 : 2.2; tx = 0; ty = 0; applyTf(); }\n")
                append("            lastTap = now;\n")
                append("            panX = ev.touches[0].clientX - tx; panY = ev.touches[0].clientY - ty;\n")
                append("          }\n")
                append("        }, { passive: true });\n")
                append("        overlay.addEventListener('touchmove', (ev) => {\n")
                append("          ev.preventDefault();\n")
                append("          if (ev.touches.length === 2 && startDist > 0) {\n")
                append("            const d = Math.hypot(ev.touches[0].clientX - ev.touches[1].clientX, ev.touches[0].clientY - ev.touches[1].clientY);\n")
                append("            const midX = (ev.touches[0].clientX + ev.touches[1].clientX) / 2;\n")
                append("            const midY = (ev.touches[0].clientY + ev.touches[1].clientY) / 2;\n")
                append("            tx += (midX - lastMidX);\n")
                append("            ty += (midY - lastMidY);\n")
                append("            lastMidX = midX;\n")
                append("            lastMidY = midY;\n")
                append("            scale = Math.max(0.8, Math.min(5, startScale * (d / startDist)));\n")
                append("            applyTf();\n")
                append("          } else if (ev.touches.length === 1 && scale > 1.05) {\n")
                append("            tx = ev.touches[0].clientX - panX; ty = ev.touches[0].clientY - panY; applyTf();\n")
                append("          }\n")
                append("        }, { passive: false });\n")
                append("        const dismiss = (ev) => { if (ev) { ev.preventDefault(); ev.stopPropagation(); } window.__agyZoomClosedAt = Date.now(); overlay.remove(); };\n")
                append("        closeBtn.addEventListener('click', dismiss);\n")
                append("        overlay.addEventListener('click', (ev) => { if (ev.target === overlay) dismiss(ev); });\n")
                append("        overlay.appendChild(stage); overlay.appendChild(closeBtn); document.body.appendChild(overlay);\n")
                append("      }\n")
                append("      function findZoomableAt(x, y) {\n")
                append("        try {\n")
                append("          const els = document.elementsFromPoint(x, y) || [];\n")
                append("          for (const el of els) {\n")
                append("            if (!el || el.closest?.('#agy-zoom-overlay, [role=\"navigation\"], a[download]')) continue;\n")
                append("            const media = el.matches?.('img, .mermaid svg, canvas') ? el : el.closest?.('.mermaid svg');\n")
                append("            if (media) {\n")
                append("              const r = media.getBoundingClientRect();\n")
                append("              if (r.width > 48 && r.height > 48 && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) return media;\n")
                append("            }\n")
                append("          }\n")
                append("        } catch (err) {}\n")
                append("        return null;\n")
                append("      }\n")
                append("      document.addEventListener('touchstart', (e) => {\n")
                append("        if ((Date.now() - (window.__agyZoomClosedAt || 0)) < 350) return;\n")
                append("        if (e.touches.length === 2 && !document.getElementById('agy-zoom-overlay')) {\n")
                append("          const mx = (e.touches[0].clientX + e.touches[1].clientX) / 2;\n")
                append("          const my = (e.touches[0].clientY + e.touches[1].clientY) / 2;\n")
                append("          const media = findZoomableAt(mx, my);\n")
                append("          if (media) { openZoomOverlay(media); }\n")
                append("        }\n")
                append("      }, { capture: true, passive: true });\n")
                append("      document.addEventListener('contextmenu', (e) => {\n")
                append("        const inSidebar = !!(document.body?.classList?.contains('agy-sidebar-open') && (!e.target.closest || !e.target.closest('textarea, input, [contenteditable=\"true\"]'))) || !!(e.target && e.target.closest && e.target.closest('.agy-shell [role=\"navigation\"], [data-testid=\"sidebar-split\"], [data-testid=\"conversation-list-sidebar\"], [data-sidebar-row-id], [data-sidebar-section-drop-id], [data-project-card=\"true\"], a[href*=\"/conversation\"]'));\n")
                append("        if (window.__agySwipeDetected || isDraggingDrawer || isSidebarAnimating || Date.now() < (window.__agySuppressContextUntil || 0) || inSidebar) {\n")
                append("          e.preventDefault();\n")
                append("          e.stopImmediatePropagation();\n")
                append("          return;\n")
                append("        }\n")
                append("        if (e.target && e.target.closest && e.target.closest('[data-testid=\"conversation-view\"], textarea, [contenteditable=\"true\"]')) {\n")
                append("          e.stopImmediatePropagation();\n")
                append("        }\n")
                append("      }, true);\n")
                append("      document.addEventListener('click', (e) => {\n")
                append("        if ((Date.now() - (window.__agyZoomClosedAt || 0)) < 350) return;\n")
                append("        const t = e.target;\n")
                append("        if (!t || !t.closest) return;\n")
                append("        if (t.closest('#agy-zoom-overlay, [role=\"navigation\"], a[download]')) return;\n")
                append("        const media = t.closest('img, .mermaid svg') || findZoomableAt(e.clientX, e.clientY);\n")
                append("        if (media && media.getBoundingClientRect().width > 48 && media.getBoundingClientRect().height > 48) {\n")
                append("          e.preventDefault(); e.stopPropagation(); openZoomOverlay(media);\n")
                append("        }\n")
                append("      }, true);\n")
                append("      // 2. Pull-to-Refresh Circle Indicator (Chat & Sidebar)\n")
                append("      let ptrStartY = 0, ptrBox = null, ptrPulling = false, ptrReadyHaptic = false;\n")
                append("      function getPtrRing() {\n")
                append("        let el = document.getElementById('agy-ptr-ring');\n")
                append("        if (!el && document.body) {\n")
                append("          el = document.createElement('div');\n")
                append("          el.id = 'agy-ptr-ring';\n")
                append("          el.style.cssText = 'position:fixed;top:calc(var(--ag-status-bar-top,0px) + 8px);left:50%;transform:translate(-50%,-56px);z-index:2147483645;width:38px;height:38px;border-radius:999px;background:rgba(28,28,30,0.92);border:1px solid rgba(255,255,255,0.14);display:flex;align-items:center;justify-content:center;box-shadow:0 4px 14px rgba(0,0,0,0.45);pointer-events:none;opacity:0;transition:opacity 120ms ease;';\n")
                append("          el.innerHTML = '<svg width=\"22\" height=\"22\" viewBox=\"0 0 24 24\"><circle cx=\"12\" cy=\"12\" r=\"9\" fill=\"none\" stroke=\"rgba(255,255,255,0.18)\" stroke-width=\"2.5\"/><circle id=\"agy-ptr-arc\" cx=\"12\" cy=\"12\" r=\"9\" fill=\"none\" stroke=\"#4285F4\" stroke-width=\"2.5\" stroke-linecap=\"round\" stroke-dasharray=\"56.5\" stroke-dashoffset=\"56.5\" transform=\"rotate(-90 12 12)\"/></svg>';\n")
                append("          document.body.appendChild(el);\n")
                append("        }\n")
                append("        return el;\n")
                append("      }\n")
                append("      document.addEventListener('touchstart', (e) => {\n")
                append("        if (e.touches.length !== 1) return;\n")
                append("        const box = e.target?.closest?.('[data-testid=\"autoscroll-viewport\"], [data-testid=\"conversation-view\"] .overflow-y-auto, [role=\"navigation\"] .overflow-y-auto');\n")
                append("        if (box && box.scrollTop <= 2) { ptrBox = box; ptrStartY = e.touches[0].clientY; ptrPulling = true; ptrReadyHaptic = false; }\n")
                append("        else { ptrPulling = false; ptrBox = null; }\n")
                append("      }, { passive: true });\n")
                append("      document.addEventListener('touchmove', (e) => {\n")
                append("        if (!ptrPulling || !ptrBox || e.touches.length !== 1) return;\n")
                append("        if (ptrBox.scrollTop > 2) { ptrPulling = false; const r = document.getElementById('agy-ptr-ring'); if (r) r.style.opacity = '0'; return; }\n")
                append("        const dy = Math.max(0, e.touches[0].clientY - ptrStartY);\n")
                append("        if (dy > 12) {\n")
                append("          const pct = Math.min(1, (dy - 12) / 78);\n")
                append("          const ring = getPtrRing();\n")
                append("          const arc = document.getElementById('agy-ptr-arc');\n")
                append("          if (ring && arc) {\n")
                append("            ring.style.opacity = '1';\n")
                append("            ring.style.transform = 'translate(-50%,' + (-32 + pct * 44) + 'px)';\n")
                append("            arc.setAttribute('stroke-dashoffset', String(56.5 * (1 - pct)));\n")
                append("          }\n")
                append("          if (pct >= 1 && !ptrReadyHaptic) {\n")
                append("            ptrReadyHaptic = true;\n")
                append("            try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.triggerHaptic?.('tick'); } catch (err) {}\n")
                append("          }\n")
                append("        }\n")
                append("      }, { passive: true });\n")
                append("      document.addEventListener('touchend', (e) => {\n")
                append("        if (!ptrPulling || !ptrBox) return;\n")
                append("        const dy = ((e.changedTouches && e.changedTouches[0]?.clientY) || ptrStartY) - ptrStartY;\n")
                append("        const wasTop = ptrBox.scrollTop <= 2;\n")
                append("        ptrPulling = false; ptrBox = null;\n")
                append("        const ring = document.getElementById('agy-ptr-ring');\n")
                append("        if (ring) { ring.style.opacity = '0'; ring.style.transform = 'translate(-50%,-56px)'; }\n")
                append("        if (wasTop && dy >= 90) {\n")
                append("          try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.triggerHaptic?.('confirm'); } catch (err) {}\n")
                append("          try { window.__agyForceRefreshStreams?.(); } catch (err) {}\n")
                append("          try { window.dispatchEvent(new CustomEvent('antigravity:auth-changed')); } catch (err) {}\n")
                append("        }\n")
                append("      }, { passive: true });\n")
                append("      // 3. Code Block Syntax Theme (with rounded corners)\n")
                append("      window.__agyApplyCodeTheme = function(theme) {\n")
                append("        const id = 'agy-code-theme-style';\n")
                append("        let el = document.getElementById(id);\n")
                append("        if (!theme || theme === 'Default') { if (el) el.remove(); return; }\n")
                append("        if (!el) { el = document.createElement('style'); el.id = id; (document.head || document.documentElement).appendChild(el); }\n")
                append("        const map = {\n")
                append("          'GitHub Dark': { bg: '#0d1117', border: '#30363d', fg: '#e6edf3' },\n")
                append("          'One Dark': { bg: '#21252b', border: '#3e4451', fg: '#abb2bf' },\n")
                append("          'Monokai': { bg: '#272822', border: '#75715e', fg: '#f8f8f2' }\n")
                append("        };\n")
                append("        const t = map[theme];\n")
                append("        if (!t) { el.remove(); return; }\n")
                append("        el.textContent = 'pre, pre.shiki, [data-testid=\"conversation-view\"] pre { background-color: ' + t.bg + ' !important; color: ' + t.fg + ' !important; border: 1px solid ' + t.border + ' !important; border-radius: 10px !important; overflow-x: auto !important; } pre code, pre > div { background-color: transparent !important; color: ' + t.fg + ' !important; border-radius: 0 !important; }';\n")
                append("      };\n")
                append("      try { const initTheme = window.__ANTIGRAVITY_ANDROID_BRIDGE__?.getCodeSyntaxTheme?.(); if (initTheme) window.__agyApplyCodeTheme(initTheme); } catch (err) {}\n")
                append("      document.addEventListener('change', function(e) {\n")
                append("        const inp = e.target;\n")
                append("        if (inp && inp.tagName === 'INPUT' && inp.type === 'file' && inp.files && inp.files.length > 0) {\n")
                append("          const staged = window.__agyStagedFilePaths || {};\n")
                append("          const list = [];\n")
                append("          for (let i = 0; i < inp.files.length; i++) {\n")
                append("            const f = inp.files[i];\n")
                append("            const p = f.path || staged[f.name] || '';\n")
                append("            if (p) list.push({ name: f.name, path: p });\n")
                append("          }\n")
                append("          if (list.length > 0) window.__agyLastPickedFiles = list;\n")
                append("        }\n")
                append("      }, true);\n")
                append("    })();\n")
                append("    (function reloadOnceAfterOnboarding() {\n")
                append("      if (window.__agyOnboardingReloadHook) return;\n")
                append("      window.__agyOnboardingReloadHook = true;\n")
                append("      if (location.pathname === '/onboarding') {\n")
                append("        try { sessionStorage.setItem('agy_was_onboarding', '1'); } catch (_) {}\n")
                append("      }\n")
                append("      function checkLeaveOnboarding() {\n")
                append("        try {\n")
                append("          if (sessionStorage.getItem('agy_was_onboarding') === '1' && location.pathname !== '/onboarding') {\n")
                append("            sessionStorage.removeItem('agy_was_onboarding');\n")
                append("            setTimeout(function() { location.reload(); }, 450);\n")
                append("          }\n")
                append("        } catch (_) {}\n")
                append("      }\n")
                append("      const origPush = history.pushState;\n")
                append("      const origReplace = history.replaceState;\n")
                append("      history.pushState = function() { const r = origPush.apply(this, arguments); checkLeaveOnboarding(); return r; };\n")
                append("      history.replaceState = function() { const r = origReplace.apply(this, arguments); checkLeaveOnboarding(); return r; };\n")
                append("      window.addEventListener('popstate', checkLeaveOnboarding);\n")
                append("    })();\n")
                append("  }\n")
            }
            append("""
  (function setupOfflineUxAndOutbox() {
    if (window.__agyOfflineUxInstalled) return;
    window.__agyOfflineUxInstalled = true;
    let lastOfflineFlag = null;
    let dismissedUncachedCid = '';
    let snapIsOffline = false;
    let snapCachedSet = new Set();
    let snapPendingSet = new Set();
    let snapOutbox = [];
    let snapFetchedAtMs = 0;
    let lastSidebarWasOpen = false;
    window.__agyInvalidateOfflineSnapshot = function() {
      snapFetchedAtMs = 0;
    };
    function readOfflineSnapshot(force) {
      const b = window.__ANTIGRAVITY_ANDROID_BRIDGE__;
      if (!b) return;
      const now = Date.now();
      if (!force && snapFetchedAtMs > 0 && (now - snapFetchedAtMs) < 2500) return;
      snapFetchedAtMs = now;
      try { snapIsOffline = !!(b.isDesktopOfflineMode && b.isDesktopOfflineMode()); } catch (_) { snapIsOffline = false; }
      try { snapCachedSet = new Set(JSON.parse(b.getCachedConversationIdsJson?.() || '[]')); } catch (_) { snapCachedSet = new Set(); }
      try { snapPendingSet = new Set(JSON.parse(b.getPendingSyncIdsJson?.() || '[]')); } catch (_) { snapPendingSet = new Set(); }
      try { snapOutbox = JSON.parse(b.getOfflineOutboxJson?.() || '[]'); } catch (_) { snapOutbox = []; }
    }

    function activeConversationIdFromUrl() {
      try {
        const m = (location.pathname || '').match(/\/c\/([0-9a-f-]{8,})/i);
        return m ? m[1] : '';
      } catch (_) { return ''; }
    }

    window.__agyHideUncachedOfflineBanner = function() {
      const el = document.getElementById('agy-offline-uncached-card');
      if (el) el.remove();
    };

    window.__agyShowUncachedOfflineBanner = function(cid) {
      if (!cid || dismissedUncachedCid === cid) return;
      const activeCid = activeConversationIdFromUrl();
      if (activeCid && activeCid !== cid) return;
      let card = document.getElementById('agy-offline-uncached-card');
      if (card && card.getAttribute('data-cid') === cid) return;
      if (!card) {
        card = document.createElement('div');
        card.id = 'agy-offline-uncached-card';
        document.body?.appendChild(card);
      }
      card.setAttribute('data-cid', cid);
      card.textContent = '';

      const title = document.createElement('div');
      title.textContent = 'Chat offline cached nahi hai';
      title.style.cssText = 'font-size:15px;font-weight:600;color:#ffffff;margin-bottom:6px;';
      card.appendChild(title);

      const desc = document.createElement('div');
      desc.textContent = 'Laptop abhi offline hai. Yeh chat next connection pe sabse pehle auto-cache ho jayegi (Queued).';
      desc.style.cssText = 'font-size:12px;color:#9ca3af;line-height:1.45;margin-bottom:14px;';
      card.appendChild(desc);

      const row = document.createElement('div');
      row.style.cssText = 'display:flex;gap:8px;justify-content:flex-end;';

      const chatsBtn = document.createElement('button');
      chatsBtn.type = 'button';
      chatsBtn.textContent = 'All Chats';
      chatsBtn.style.cssText = 'padding:7px 12px;border-radius:8px;border:1px solid #374151;background:#1f2937;color:#e5e7eb;font-size:12px;font-weight:500;cursor:pointer;';
      chatsBtn.onclick = () => {
        dismissedUncachedCid = cid;
        card.remove();
        if (window.__agyToggleSidebarSafely) window.__agyToggleSidebarSafely();
        else document.querySelector('[aria-label="Toggle Sidebar"], button[data-testid="sidebar-toggle"]')?.click();
      };

      const retryBtn = document.createElement('button');
      retryBtn.type = 'button';
      retryBtn.textContent = 'Retry Laptop';
      retryBtn.style.cssText = 'padding:7px 12px;border-radius:8px;border:none;background:#3b82f6;color:#ffffff;font-size:12px;font-weight:600;cursor:pointer;';
      retryBtn.onclick = () => {
        try { window.__ANTIGRAVITY_ANDROID_BRIDGE__?.retryDesktopReconnect?.(); } catch (_) {}
      };

      row.appendChild(chatsBtn);
      row.appendChild(retryBtn);
      card.appendChild(row);
    };

    window.__agyRenderOutboxBar = function() {
      const b = window.__ANTIGRAVITY_ANDROID_BRIDGE__;
      if (!b || !b.getOfflineOutboxJson) return;
      let items = [];
      try { items = JSON.parse(b.getOfflineOutboxJson() || '[]'); } catch (_) { items = []; }
      const existing = document.getElementById('agy-offline-outbox-bar');
      if (!Array.isArray(items) || items.length === 0) {
        if (existing) existing.remove();
        return;
      }
      const bar = existing || document.createElement('div');
      bar.id = 'agy-offline-outbox-bar';
      bar.textContent = '';

      const latest = items[items.length - 1] || {};
      const label = document.createElement('div');
      label.style.cssText = 'flex:1 1 auto;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;';
      const countTag = items.length > 1 ? (' (' + items.length + ')') : '';
      label.textContent = 'Queued offline' + countTag + ': "' + String(latest.previewText || 'Message') + '"';

      const cancelBtn = document.createElement('button');
      cancelBtn.type = 'button';
      cancelBtn.textContent = 'Cancel';
      cancelBtn.style.cssText = 'flex-shrink:0;padding:4px 8px;border-radius:6px;border:1px solid rgba(255,255,255,0.2);background:transparent;color:#fca5a5;font-size:11px;font-weight:600;cursor:pointer;';
      cancelBtn.onclick = () => {
        try { if (latest.id) b.cancelOfflineOutboxMessage?.(latest.id); } catch (_) {}
        window.__agyInvalidateOfflineSnapshot?.();
        window.__agyRenderOutboxBar();
      };

      bar.appendChild(label);
      bar.appendChild(cancelBtn);
      if (!existing && document.body) document.body.appendChild(bar);
    };

    window.__agyRefreshOfflineUiState = function(force) {
      const b = window.__ANTIGRAVITY_ANDROID_BRIDGE__;
      if (!b) return;
      const isSidebarOpen = !!(document.body && document.body.classList.contains('agy-sidebar-open'));
      const sidebarJustOpened = isSidebarOpen && !lastSidebarWasOpen;
      lastSidebarWasOpen = isSidebarOpen;
      readOfflineSnapshot(!!(force || sidebarJustOpened));

      const isOffline = snapIsOffline;
      if (document.body && document.body.classList.contains('agy-offline-mode') !== isOffline) {
        document.body.classList.toggle('agy-offline-mode', isOffline);
      }
      if (lastOfflineFlag !== isOffline) {
        lastOfflineFlag = isOffline;
        if (!isOffline) {
          dismissedUncachedCid = '';
          window.__agyHideUncachedOfflineBanner();
        }
      }

      if (isSidebarOpen) {
        document.querySelectorAll('[data-sidebar-row-id]').forEach((row) => {
          const rid = row.getAttribute('data-sidebar-row-id') || '';
          if (!rid) return;
          if (snapCachedSet.has(rid)) {
            if (row.getAttribute('data-agy-cached') !== '1') row.setAttribute('data-agy-cached', '1');
            if (row.hasAttribute('data-agy-pending')) row.removeAttribute('data-agy-pending');
          } else if (snapPendingSet.has(rid)) {
            if (row.hasAttribute('data-agy-cached')) row.removeAttribute('data-agy-cached');
            if (row.getAttribute('data-agy-pending') !== '1') row.setAttribute('data-agy-pending', '1');
          } else {
            if (row.hasAttribute('data-agy-cached')) row.removeAttribute('data-agy-cached');
            if (row.hasAttribute('data-agy-pending')) row.removeAttribute('data-agy-pending');
          }
        });
      }

      const activeCid = activeConversationIdFromUrl();
      if (isOffline && activeCid && !snapCachedSet.has(activeCid)) {
        if (!snapPendingSet.has(activeCid)) {
          try { b.markChatRequestedForNextSync?.(activeCid); } catch (_) {}
          window.__agyInvalidateOfflineSnapshot?.();
        }
        window.__agyShowUncachedOfflineBanner(activeCid);
      } else {
        window.__agyHideUncachedOfflineBanner();
      }
      const anchorBtn = document.querySelector('button[aria-label="Toggle Overview Panel"]')
        || document.querySelector('button[aria-label="Toggle Side Panel"]')
        || document.querySelector('button[aria-label="More actions"]');
      if (anchorBtn && anchorBtn.parentElement && !document.getElementById('agy-offline-topbar-dot')) {
        const dot = document.createElement('button');
        dot.id = 'agy-offline-topbar-dot';
        dot.type = 'button';
        dot.title = 'Offline • Tap to reconnect';
        dot.setAttribute('aria-label', 'Offline • Tap to reconnect');
        dot.onclick = (ev) => {
          ev.stopPropagation();
          try { b.retryDesktopHub?.(); } catch (_) {}
        };
        if (anchorBtn.getAttribute('aria-label') === 'More actions') {
          anchorBtn.parentElement.insertBefore(dot, anchorBtn.nextSibling);
        } else {
          anchorBtn.parentElement.insertBefore(dot, anchorBtn);
        }
      }
      if (isOffline || snapOutbox.length > 0 || document.getElementById('agy-offline-outbox-bar')) {
        window.__agyRenderOutboxBar();
      }
    };

    window.__agyOnHubReconnected = function() {
      dismissedUncachedCid = '';
      window.__agyHideUncachedOfflineBanner();
      window.__agyInvalidateOfflineSnapshot?.();
      const rootEl = document.getElementById('root');
      if (!rootEl || rootEl.childElementCount === 0) {
        try { location.reload(); } catch (_) {}
        return;
      }
      window.__agyRefreshOfflineUiState(true);
      try { window.__agyForceRefreshStreams?.(); } catch (_) {}
    };
  })();
""".trimIndent())
            append("</script>")
        }
        return if (indexHtml.contains("<head>")) {
            indexHtml.replaceFirst("<head>", "<head>\n$bootScript")
        } else {
            "$bootScript\n$indexHtml"
        }
    }

    private fun escapeJsString(value: String): String {
        return value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("<", "\\x3c")
            .replace(">", "\\x3e")
    }

    private fun locateEmbeddedZipSlice(raf: RandomAccessFile): Pair<Long, Long>? {
        val fileLen = raf.length()
        if (fileLen < 22) return null

        // 1. Check standalone ZIP at offset 0
        raf.seek(0)
        if (Integer.reverseBytes(raf.readInt()) == LOCAL_FILE_HEADER_SIG) {
            val eocdPos = findEocdInRange(raf, maxOf(0L, fileLen - 65557L), fileLen)
            if (eocdPos != null) {
                return 0L to (eocdPos.second - 0L)
            }
        }

        // 2. Fast-path check for verified Antigravity Linux ARM64 (2.40.0, 2.38.0, 2.36.0, 2.35.2, 2.32.1) & Desktop offsets
        for ((knownOffset, knownLength) in listOf(
            KNOWN_240_ARM64_ZIP_OFFSET to KNOWN_240_ARM64_ZIP_LENGTH,
            KNOWN_238_ARM64_ZIP_OFFSET to KNOWN_238_ARM64_ZIP_LENGTH,
            KNOWN_236_ARM64_ZIP_OFFSET to KNOWN_236_ARM64_ZIP_LENGTH,
            KNOWN_235_ARM64_ZIP_OFFSET to KNOWN_235_ARM64_ZIP_LENGTH,
            KNOWN_ARM64_ZIP_OFFSET to KNOWN_ARM64_ZIP_LENGTH,
            KNOWN_DESKTOP_ZIP_OFFSET to KNOWN_DESKTOP_ZIP_LENGTH
        )) {
            if (fileLen >= knownOffset + knownLength) {
                raf.seek(knownOffset)
                if (Integer.reverseBytes(raf.readInt()) == LOCAL_FILE_HEADER_SIG) {
                    val cd = parseCentralDirectory(raf, knownOffset, knownLength)
                    if (cd != null && cd.containsKey("index.html") && cd.containsKey("main.js")) {
                        return knownOffset to knownLength
                    }
                }
            }
        }

        // 3. Dynamic scan across the binary for EOCD record (0x06054b50) containing Jetski Web assets
        val chunkSize = 1024 * 1024
        val buf = ByteArray(chunkSize + 64)
        var pos = 0L
        var firstValidFallback: Pair<Long, Long>? = null
        while (pos < fileLen) {
            raf.seek(pos)
            val read = raf.read(buf, 0, minOf(buf.size.toLong(), fileLen - pos).toInt())
            if (read < 22) break
            for (i in 0..(read - 22)) {
                if (buf[i] == 0x50.toByte() &&
                    buf[i + 1] == 0x4B.toByte() &&
                    buf[i + 2] == 0x05.toByte() &&
                    buf[i + 3] == 0x06.toByte()
                ) {
                    val bb = ByteBuffer.wrap(buf, i, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
                    val entries = bb.getShort(10).toInt() and 0xFFFF
                    val cdSize = bb.getInt(12).toLong() and 0xFFFFFFFFL
                    val cdOffsetRel = bb.getInt(16).toLong() and 0xFFFFFFFFL
                    val commentLen = bb.getShort(20).toInt() and 0xFFFF
                    val eocdAbs = pos + i
                    val zipStart = eocdAbs - cdSize - cdOffsetRel
                    val zipTotalLen = cdOffsetRel + cdSize + 22L + commentLen
                    if (entries in 5..5000 && zipStart >= 0 && zipStart + zipTotalLen <= fileLen) {
                        raf.seek(zipStart)
                        if (Integer.reverseBytes(raf.readInt()) == LOCAL_FILE_HEADER_SIG) {
                            val cd = parseCentralDirectory(raf, zipStart, zipTotalLen)
                            if (cd != null) {
                                if (cd.containsKey("index.html") && cd.containsKey("main.js")) {
                                    return zipStart to zipTotalLen
                                }
                                if (firstValidFallback == null) {
                                    firstValidFallback = zipStart to zipTotalLen
                                }
                            }
                        }
                    }
                }
            }
            pos += chunkSize
        }
        return firstValidFallback
    }

    private fun findEocdInRange(raf: RandomAccessFile, start: Long, end: Long): Pair<Long, Long>? {
        val len = (end - start).toInt()
        if (len < 22) return null
        val buf = ByteArray(len)
        raf.seek(start)
        raf.readFully(buf)
        for (i in (len - 22) downTo 0) {
            if (buf[i] == 0x50.toByte() &&
                buf[i + 1] == 0x4B.toByte() &&
                buf[i + 2] == 0x05.toByte() &&
                buf[i + 3] == 0x06.toByte()
            ) {
                val bb = ByteBuffer.wrap(buf, i, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
                val commentLen = bb.getShort(20).toInt() and 0xFFFF
                val eocdAbs = start + i
                return eocdAbs to (eocdAbs + 22L + commentLen)
            }
        }
        return null
    }

    private fun parseCentralDirectory(
        raf: RandomAccessFile,
        zipOffset: Long,
        zipLength: Long
    ): Map<String, ZipEntryIndex>? {
        val zipEnd = zipOffset + zipLength
        val searchStart = maxOf(zipOffset, zipEnd - 65557L)
        val eocdInfo = findEocdInRange(raf, searchStart, zipEnd) ?: return null
        val eocdAbs = eocdInfo.first

        raf.seek(eocdAbs)
        val eocdBuf = ByteArray(22)
        raf.readFully(eocdBuf)
        val eocdBb = ByteBuffer.wrap(eocdBuf).order(ByteOrder.LITTLE_ENDIAN)
        if (eocdBb.int != EOCD_SIG) return null

        val entryCount = eocdBb.getShort(10).toInt() and 0xFFFF
        val cdOffsetRel = eocdBb.getInt(16).toLong() and 0xFFFFFFFFL

        var cursor = zipOffset + cdOffsetRel
        val result = LinkedHashMap<String, ZipEntryIndex>(entryCount)

        for (idx in 0 until entryCount) {
            if (cursor + 46 > zipEnd) return null
            raf.seek(cursor)
            val hdr = ByteArray(46)
            raf.readFully(hdr)
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.int != CENTRAL_DIR_HEADER_SIG) return null

            val compMethod = bb.getShort(10).toInt() and 0xFFFF
            val compSize = bb.getInt(20).toLong() and 0xFFFFFFFFL
            val uncompSize = bb.getInt(24).toLong() and 0xFFFFFFFFL
            val nameLen = bb.getShort(28).toInt() and 0xFFFF
            val extraLen = bb.getShort(30).toInt() and 0xFFFF
            val commentLen = bb.getShort(32).toInt() and 0xFFFF
            val localHeaderOffset = bb.getInt(42).toLong() and 0xFFFFFFFFL

            val nameBytes = ByteArray(nameLen)
            raf.readFully(nameBytes)
            val name = nameBytes.toString(Charsets.UTF_8)

            if (!name.endsWith("/")) {
                result[name] = ZipEntryIndex(
                    name = name,
                    compressionMethod = compMethod,
                    compressedSize = compSize,
                    uncompressedSize = uncompSize,
                    localHeaderRelOffset = localHeaderOffset
                )
            }
            cursor += 46L + nameLen + extraLen + commentLen
        }
        return result
    }

    private fun inflateRaw(compressed: ByteArray, expectedSizeHint: Int): ByteArray {
        val inflater = Inflater(true)
        try {
            inflater.setInput(compressed)
            if (expectedSizeHint in 1..(32 * 1024 * 1024)) {
                val exactBuf = ByteArray(expectedSizeHint)
                var offset = 0
                while (!inflater.finished() && offset < expectedSizeHint) {
                    val count = inflater.inflate(exactBuf, offset, expectedSizeHint - offset)
                    if (count > 0) {
                        offset += count
                    } else if (inflater.needsInput() || inflater.needsDictionary()) {
                        break
                    }
                }
                if (inflater.finished() && offset == expectedSizeHint) {
                    return exactBuf
                }
                val out = ByteArrayOutputStream(expectedSizeHint)
                out.write(exactBuf, 0, offset)
                val buffer = ByteArray(32 * 1024)
                while (!inflater.finished()) {
                    val count = inflater.inflate(buffer)
                    if (count > 0) {
                        out.write(buffer, 0, count)
                    } else if (inflater.needsInput() || inflater.needsDictionary()) {
                        break
                    }
                }
                return out.toByteArray()
            }
            val out = ByteArrayOutputStream(expectedSizeHint.coerceIn(1024, 16 * 1024 * 1024))
            val buffer = ByteArray(32 * 1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count > 0) {
                    out.write(buffer, 0, count)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}
