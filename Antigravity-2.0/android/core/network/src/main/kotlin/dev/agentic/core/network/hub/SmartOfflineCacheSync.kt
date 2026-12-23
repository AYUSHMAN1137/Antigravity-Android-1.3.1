package dev.agentic.core.network.hub

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Smart incremental cache coordinator for `ORIGINAL_DESKTOP_HUB`:
 * 1. Fetches user-requested offline taps (`pendingSyncIds`) FIRST.
 * 2. Diffs only the Top-N most recent chats (default 30) against `cache_index.json`
 *    (`lastModifiedTime` + `stepCount`) — skipping unchanged chats with ZERO extra RPCs.
 * 3. Streams Frame 0 of `StreamAgentStateUpdates` directly to disk (`opened_chat_cache/<cid>_agent_state.bin`)
 *    and cancels the idle server stream immediately, avoiding heap OOM.
 */
class SmartOfflineCacheSync(
    private val connectionManager: RemoteHubConnectionManager,
    private val conversationCache: ConversationCacheStore,
    private val onChatCached: ((String) -> Unit)? = null
) {
    data class SyncReport(
        val topCandidates: Int,
        val pendingCount: Int,
        val skippedUnchanged: Int,
        val fetched: Int,
        val failed: Int
    )

    companion object {
        private const val TAG = "SmartOfflineCacheSync"
        const val DEFAULT_TOP_RECENT_COUNT = 30
        private const val MAX_FULL_HISTORY_STEPS = 1500
        private const val BOUNDED_RECENT_STEPS = -50
        private const val STREAM_PATH_SUMMARIES = "/exa.language_server_pb.LanguageServerService/JetboxSubscribeToSummaries"
        private const val STREAM_PATH_AGENT_STATE = "/exa.language_server_pb.LanguageServerService/StreamAgentStateUpdates"
        private const val RUNNING_CHAT_SYNC_COOLDOWN_MS = 45_000L
    }

    private val syncMutex = Mutex()
    private val jsonMediaType = "application/grpc-web+json".toMediaType()
    private val lastRunningSyncMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Pure diff planner: selects pending chats first, then Top [maxRecent] chats whose
     * on-disk cache is missing or older than live `(lastModifiedTime, stepCount)`.
     * Extracted for direct unit-testing without network dependencies.
     */
    fun planDirtyTargets(
        orderedCandidates: List<ConversationCacheStore.DesktopChatSummaryMeta>,
        pendingIds: List<String>,
        maxRecent: Int = DEFAULT_TOP_RECENT_COUNT
    ): Pair<List<ConversationCacheStore.DesktopChatSummaryMeta>, Int> {
        val byId = orderedCandidates.associateBy { it.cascadeId }
        val result = linkedMapOf<String, ConversationCacheStore.DesktopChatSummaryMeta>()
        var skipped = 0

        for (pid in pendingIds) {
            if (pid.isBlank()) continue
            val meta = byId[pid] ?: ConversationCacheStore.DesktopChatSummaryMeta(
                cascadeId = pid,
                summary = "Conversation",
                projectId = ConversationCacheStore.OUTSIDE_OF_PROJECT_ID,
                lastModifiedTime = "",
                stepCount = 0,
                status = ""
            )
            val isFresh = if (meta.lastModifiedTime.isNotBlank()) {
                conversationCache.isChatCacheUpToDate(
                    cascadeId = pid,
                    liveLastModifiedTime = meta.lastModifiedTime,
                    liveStepCount = meta.stepCount,
                    liveStatus = meta.status,
                    requireFullHistory = (meta.stepCount in 301..MAX_FULL_HISTORY_STEPS)
                )
            } else {
                conversationCache.hasOpenedChatAgentState(pid)
            }
            if (isFresh) {
                conversationCache.clearPendingSyncId(pid)
                skipped++
            } else {
                result[pid] = meta
            }
        }

        val topRecent = orderedCandidates.take(maxRecent.coerceAtLeast(1))
        for (meta in topRecent) {
            if (meta.cascadeId.isBlank() || result.containsKey(meta.cascadeId)) continue
            if (conversationCache.isChatCacheUpToDate(
                    cascadeId = meta.cascadeId,
                    liveLastModifiedTime = meta.lastModifiedTime,
                    liveStepCount = meta.stepCount,
                    liveStatus = meta.status,
                    requireFullHistory = (meta.stepCount in 301..MAX_FULL_HISTORY_STEPS)
                )
            ) {
                skipped++
            } else {
                result[meta.cascadeId] = meta
            }
        }

        return result.values.toList() to skipped
    }

    suspend fun syncPendingAndTopRecent(
        maxRecent: Int = DEFAULT_TOP_RECENT_COUNT,
        refreshSummariesFromHub: Boolean = true
    ): SyncReport = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val config = connectionManager.getActiveConfig()
            val client = connectionManager.getActiveHttpClient()
            if (config == null || client == null || !connectionManager.isDesktopReachable.value) {
                return@withLock SyncReport(0, 0, 0, 0, 0)
            }

            if (refreshSummariesFromHub) {
                refreshDesktopSummariesSnapshot(config, client)
            }

            val candidates = conversationCache.getRecentSummaryCandidates(backendId = 0)
            val pendingIds = conversationCache.getPendingSyncIds()
            if (candidates.isEmpty() && pendingIds.isEmpty()) {
                return@withLock SyncReport(0, 0, 0, 0, 0)
            }

            val (targets, skipped) = planDirtyTargets(candidates, pendingIds, maxRecent)
            var fetched = 0
            var failed = 0

            for (meta in targets) {
                currentCoroutineContext().ensureActive()
                if (!connectionManager.isDesktopReachable.value || connectionManager.getActiveConfig() == null) {
                    break
                }
                val isRunningMeta = meta.status.contains("RUNNING", ignoreCase = true) ||
                    meta.status.contains("GENERATING", ignoreCase = true)
                val nowMs = System.currentTimeMillis()
                if (isRunningMeta &&
                    conversationCache.hasOpenedChatAgentState(meta.cascadeId) &&
                    (nowMs - (lastRunningSyncMs[meta.cascadeId] ?: 0L)) < RUNNING_CHAT_SYNC_COOLDOWN_MS
                ) {
                    continue
                }
                val ok = fetchAndCacheAgentStateFrame0(config, client, meta)
                if (ok) {
                    fetched++
                    lastRunningSyncMs[meta.cascadeId] = System.currentTimeMillis()
                    runCatching { onChatCached?.invoke(meta.cascadeId) }
                } else {
                    failed++
                }
                delay(120)
            }

            val protectedIds = pendingIds.toSet() + candidates.take(maxRecent).map { it.cascadeId }.toSet()
            conversationCache.pruneUnpinnedCacheIfNeeded(protectedIds)

            val report = SyncReport(
                topCandidates = candidates.take(maxRecent).size,
                pendingCount = pendingIds.size,
                skippedUnchanged = skipped,
                fetched = fetched,
                failed = failed
            )
            runCatching {
                Log.i(
                    TAG,
                    "SmartOfflineSync complete: top=${report.topCandidates} pending=${report.pendingCount} skipped=${report.skippedUnchanged} fetched=${report.fetched} failed=${report.failed}"
                )
            }
            report
        }
    }

    private fun refreshDesktopSummariesSnapshot(
        config: DesktopHubConfig,
        baseClient: okhttp3.OkHttpClient
    ) {
        val framePayload = """{}""".toByteArray(Charsets.UTF_8)
        val framedReq = encodeSingleGrpcWebFrame(framePayload)
        val req = Request.Builder()
            .url("${config.baseUrl}$STREAM_PATH_SUMMARIES")
            .post(framedReq.toRequestBody(jsonMediaType))
            .header(RemoteHubConnectionManager.HEADER_CSRF_TOKEN, config.csrfToken)
            .header(RemoteHubConnectionManager.HEADER_CONNECT_PROTOCOL, "1")
            .header("X-Grpc-Web", "1")
            .build()
        val syncClient = baseClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
        val call = syncClient.newCall(req)
        val buf = ByteArrayOutputStream()
        var savedCt = "application/grpc-web+json"
        val hasFrame = java.util.concurrent.atomic.AtomicBoolean(false)
        val lastFrameMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = Thread({
            while (!done.get()) {
                try { Thread.sleep(40) } catch (_: InterruptedException) { break }
                val now = System.currentTimeMillis()
                if (hasFrame.get() && (now - lastFrameMs.get()) >= 320L) {
                    runCatching { call.cancel() }
                    break
                }
            }
        }, "agy-summary-refresh-idle").apply { isDaemon = true; start() }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return
                savedCt = resp.header("content-type") ?: "application/grpc-web+json"
                val isConnect = savedCt.contains("connect+", ignoreCase = true)
                val input = resp.body?.byteStream() ?: return
                val hdr = ByteArray(5)
                val deadlineMs = System.currentTimeMillis() + 6_000L
                while (System.currentTimeMillis() < deadlineMs) {
                    if (!readExactBytes(input, hdr, 5)) break
                    val flags = hdr[0].toInt() and 0xFF
                    val len = decodeUint32Be(hdr, 1)
                    if (len < 0 || len > 16 * 1024 * 1024) break
                    val payload = ByteArray(len)
                    if (!readExactBytes(input, payload, len)) break
                    buf.write(hdr)
                    buf.write(payload)
                    hasFrame.set(true)
                    lastFrameMs.set(System.currentTimeMillis())
                    val isTrailer = if (isConnect) (flags and 0x02) != 0 else (flags and 0x80) != 0
                    if (isTrailer) break
                }
            }
        } catch (_: Exception) {
        } finally {
            done.set(true)
            watchdog.interrupt()
            runCatching { call.cancel() }
            val bytes = buf.toByteArray()
            if (bytes.size > 32) {
                conversationCache.saveRawStreamSnapshot("desktop_summaries_b0", bytes, savedCt)
            }
        }
    }

    private fun fetchAndCacheAgentStateFrame0(
        config: DesktopHubConfig,
        baseClient: okhttp3.OkHttpClient,
        meta: ConversationCacheStore.DesktopChatSummaryMeta
    ): Boolean {
        val startIdx = if (meta.stepCount in 1..MAX_FULL_HISTORY_STEPS) 0 else BOUNDED_RECENT_STEPS
        val jsonBody = """{"conversationId":"${meta.cascadeId}","subscriberId":"sync-${UUID.randomUUID()}","initialStepsPageBounds":{"startIndex":$startIdx},"initialGeneratorMetadatasPageBounds":{"startIndex":0,"endIndexExclusive":0},"initialExecutorMetadatasPageBounds":{"startIndex":0,"endIndexExclusive":0},"trajectoryVerbosity":1}"""
        val framedReq = encodeSingleGrpcWebFrame(jsonBody.toByteArray(Charsets.UTF_8))
        val req = Request.Builder()
            .url("${config.baseUrl}$STREAM_PATH_AGENT_STATE")
            .post(framedReq.toRequestBody(jsonMediaType))
            .header(RemoteHubConnectionManager.HEADER_CSRF_TOKEN, config.csrfToken)
            .header(RemoteHubConnectionManager.HEADER_CONNECT_PROTOCOL, "1")
            .header("X-Grpc-Web", "1")
            .build()
        val streamClient = baseClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
        val call = streamClient.newCall(req)
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return false
                val respCt = resp.header("content-type") ?: "application/grpc-web+json"
                val isConnect = respCt.contains("connect+", ignoreCase = true)
                val input = resp.body?.byteStream() ?: return false
                val hdr = ByteArray(5)
                if (!readExactBytes(input, hdr, 5)) return false
                val flags = hdr[0].toInt() and 0xFF
                val len = decodeUint32Be(hdr, 1)
                val isTrailer = if (isConnect) (flags and 0x02) != 0 else (flags and 0x80) != 0
                val isCompressed = (flags and 0x01) != 0
                if (isTrailer || isCompressed || len <= 20 || len > 24 * 1024 * 1024) {
                    return false
                }
                val (tmpFile, _, _) = conversationCache.getOpenedChatFiles(meta.cascadeId, "agent_state")
                var completed = false
                FileOutputStream(tmpFile, false).use { fos ->
                    fos.write(hdr)
                    var remaining = len
                    val buf = ByteArray(16384)
                    while (remaining > 0) {
                        val n = input.read(buf, 0, minOf(buf.size, remaining))
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        remaining -= n
                    }
                    fos.flush()
                    completed = (remaining == 0)
                }
                if (!completed) {
                    runCatching { tmpFile.delete() }
                    return false
                }
                conversationCache.commitOpenedChatTemp(meta.cascadeId, "agent_state", respCt)
                val isRunning = meta.status.contains("RUNNING", ignoreCase = true) ||
                    meta.status.contains("GENERATING", ignoreCase = true)
                conversationCache.markChatAgentStateCached(
                    cascadeId = meta.cascadeId,
                    lastModifiedTime = if (isRunning) "" else meta.lastModifiedTime,
                    stepCount = meta.stepCount,
                    status = meta.status,
                    byteSize = 5L + len,
                    hasFullHistory = (startIdx == 0)
                )
                true
            }
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Prefetch failed for ${meta.cascadeId}: ${e.message}") }
            false
        } finally {
            runCatching { call.cancel() }
        }
    }

    private fun encodeSingleGrpcWebFrame(payload: ByteArray): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = 0x00
        out[1] = ((payload.size ushr 24) and 0xFF).toByte()
        out[2] = ((payload.size ushr 16) and 0xFF).toByte()
        out[3] = ((payload.size ushr 8) and 0xFF).toByte()
        out[4] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 5, payload.size)
        return out
    }

    private fun decodeUint32Be(hdr: ByteArray, offset: Int): Int {
        return ((hdr[offset].toInt() and 0xFF) shl 24) or
            ((hdr[offset + 1].toInt() and 0xFF) shl 16) or
            ((hdr[offset + 2].toInt() and 0xFF) shl 8) or
            (hdr[offset + 3].toInt() and 0xFF)
    }

    private fun readExactBytes(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = try {
                input.read(buf, off, len - off)
            } catch (_: Exception) {
                return false
            }
            if (n <= 0) return false
            off += n
        }
        return true
    }
}
