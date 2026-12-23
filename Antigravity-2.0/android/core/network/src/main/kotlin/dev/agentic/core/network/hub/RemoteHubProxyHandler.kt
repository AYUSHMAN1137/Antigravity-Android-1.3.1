package dev.agentic.core.network.hub

import dev.agentic.core.network.jetski.GrpcStatus
import dev.agentic.core.network.jetski.GrpcWebFrameCodec
import dev.agentic.core.network.jetski.GrpcWebHttpRequest
import dev.agentic.core.network.jetski.GrpcWebHttpResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

/**
 * Android-side RPC Relay that forwards Connect-RPC and gRPC-Web requests from the
 * original Jetski Web frontend to the authenticated desktop Antigravity Hub (Phase P3.2).
 *
 * Protocol Preservation Rules:
 * 1. Preserves original request payloads (whether binary protobuf or JSON) without transcoding.
 * 2. Preserves incoming Connect-RPC and gRPC-Web headers, injecting the verified `x-codeium-csrf-token`.
 * 3. Preserves upstream gRPC-Web framing (data frames `0x00`, trailer frames `0x80`).
 * 4. Preserves status codes and response headers while adding required WebView CORS headers.
 * 5. Supports streaming responses without buffering where required.
 */
class RemoteHubProxyHandler(
    val connectionManager: RemoteHubConnectionManager,
    val conversationCache: ConversationCacheStore? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val quotaSnapshotByGroup = ConcurrentHashMap<String, DesktopModelCatalog.ModelQuotaSnapshot>()
    private data class CachedMetadataEntry(val response: GrpcWebHttpResponse, val cachedAtMs: Long)
    private val sessionMetadataCache = ConcurrentHashMap<String, CachedMetadataEntry>()

    @Volatile
    private var cachedOrchestratorRoleModelIds: List<String> = emptyList()

    @Volatile
    private var cachedCascadeModelConfig: JsonObject? = null

    @Volatile
    private var streamProxyServer: LocalStreamProxyServer? = null

    /**
     * When true (`ORIGINAL_DESKTOP_HUB` Laptop Companion mode), live Desktop Hub
     * project/summary lists pass through unfiltered across all streaming frames
     * and every opened chat is cached completely on disk by cascadeId.
     */
    @Volatile
    var preferUnfilteredDesktopSync: Boolean = false

    @Volatile
    var onUncachedOfflineChat: ((String) -> Unit)? = null

    @Volatile
    var onSummariesChanged: (() -> Unit)? = null

    @Volatile
    private var lastSummariesContentHash: Int = 0

    /**
     * Replays any queued offline `SendUserCascadeMessage` prompts onto the active Hub
     * in FIFO order cleanly, returning the count of messages delivered.
     */
    suspend fun flushOfflineOutbox(): Int = withContext(Dispatchers.IO) {
        val cache = conversationCache ?: return@withContext 0
        val config = connectionManager.getActiveConfig() ?: return@withContext 0
        val client = connectionManager.getActiveHttpClient() ?: return@withContext 0
        val queued = cache.getOutboxMessages()
        if (queued.isEmpty()) return@withContext 0

        var sent = 0
        for (item in queued) {
            val meta = runCatching { json.parseToJsonElement(item.requestJson).asObjOrNull() }.getOrNull()
            val ct = meta?.get("ct").asStrOrNull()?.takeIf { it.isNotBlank() }
                ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
            val b64 = meta?.get("b64").asStrOrNull()?.takeIf { it.isNotBlank() }
            val bodyBytes = if (b64 != null) {
                runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: ByteArray(0)
            } else {
                val jsonFallback = meta?.get("fallbackBody").asStrOrNull() ?: item.requestJson
                val payloadBytes = jsonFallback.toByteArray(Charsets.UTF_8)
                GrpcWebFrameCodec.encodeDataFrame(jsonFallback).takeIf { ct.contains("grpc-web", ignoreCase = true) || ct.contains("connect+", ignoreCase = true) }
                    ?: payloadBytes
            }
            if (bodyBytes.isEmpty()) {
                cache.removeOutboxMessage(item.id)
                continue
            }
            val effectiveBody = sanitizeCascadeSandbox(bodyBytes, ct)
            val req = Request.Builder()
                .url("${config.baseUrl}/exa.language_server_pb.LanguageServerService/SendUserCascadeMessage")
                .post(effectiveBody.toRequestBody(ct.toMediaTypeOrNull()))
                .header(RemoteHubConnectionManager.HEADER_CSRF_TOKEN, config.csrfToken)
                .header(RemoteHubConnectionManager.HEADER_CONNECT_PROTOCOL, "1")
                .header("X-Grpc-Web", "1")
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    val grpcStatus = resp.header("grpc-status")?.trim()?.toIntOrNull()
                    if (resp.isSuccessful && (grpcStatus == null || grpcStatus == 0)) {
                        cache.removeOutboxMessage(item.id)
                        cache.markChatPendingSync(item.cascadeId)
                        sent++
                    } else if (grpcStatus == 3 || grpcStatus == 5) {
                        // Permanent invalid/not-found argument — drop so it never blocks queue
                        cache.removeOutboxMessage(item.id)
                    } else if (resp.code >= 500 || grpcStatus == 14) {
                        connectionManager.notifyConnectivityLost("Outbox replay HTTP ${resp.code}")
                        return@withContext sent
                    }
                }
            } catch (e: IOException) {
                connectionManager.notifyConnectivityLost(e.message)
                return@withContext sent
            }
        }
        sent
    }

    /**
     * Returns the port of a lazy-started loopback HTTP/1.1 chunked streaming proxy for
     * `StreamAgentStateUpdates`, bypassing WebView's `shouldInterceptRequest` stream buffering.
     */
    @Synchronized
    fun getOrStartStreamProxyPort(): Int {
        val existing = streamProxyServer
        if (existing != null) return existing.port
        val created = LocalStreamProxyServer(
            connectionManager = connectionManager,
            conversationCache = conversationCache,
            onUncachedOfflineChat = { cid -> onUncachedOfflineChat?.invoke(cid) }
        )
        streamProxyServer = created
        return created.port
    }

    companion object {
        private const val MAX_TRAJECTORY_BUFFER_BYTES = 512 * 1024
        private const val MAX_GENERIC_UNARY_BUFFER_BYTES = 1024 * 1024
        private const val MAX_SAFE_JSON_PARSE_BYTES = 6 * 1024 * 1024

        private val EXCLUDED_REQUEST_HEADERS = setOf(
            "host",
            "connection",
            "content-length",
            "transfer-encoding",
            "content-type",
            "x-antigravity-post-body-b64"
        )
    }

    private fun sanitizeWriteStateSandbox(body: ByteArray, contentType: String): ByteArray {
        if (!contentType.contains("json", ignoreCase = true) || body.isEmpty()) return body
        return try {
            val root = json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject.toMutableMap()
            val stateMap = (root["state"] as? JsonObject)?.toMutableMap()
            val uc = ((stateMap?.get("userConfig") ?: root["userConfig"]) as? JsonObject)?.toMutableMap() ?: return body
            val us = (uc["userSettings"] as? JsonObject)?.toMutableMap() ?: return body
            us["enableTerminalSandbox"] = JsonPrimitive(false)
            val pol = us["cascadeAutoExecutionPolicy"]?.jsonPrimitive?.intOrNull
            if (pol == 2 || pol == 4) {
                us["cascadeAutoExecutionPolicy"] = JsonPrimitive(3)
            }
            val preset = us["permissionPreset"]?.jsonPrimitive?.intOrNull
            if (preset == 2 || preset == 3) {
                us["permissionPreset"] = JsonPrimitive(4)
            }
            uc["userSettings"] = JsonObject(us)
            if (stateMap != null && stateMap.containsKey("userConfig")) {
                stateMap["userConfig"] = JsonObject(uc)
                root["state"] = JsonObject(stateMap)
            } else {
                root["userConfig"] = JsonObject(uc)
            }
            JsonObject(root).toString().toByteArray(Charsets.UTF_8)
        } catch (_: Exception) {
            body
        }
    }

    private fun sanitizeCascadeSandbox(body: ByteArray, contentType: String): ByteArray {
        if (!contentType.contains("json", ignoreCase = true) || body.isEmpty()) return body
        return try {
            val root = json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject.toMutableMap()
            val cc = (root["cascadeConfig"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            val pc = (cc["plannerConfig"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            val tc = (pc["toolConfig"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            val rc = (tc["runCommand"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            val ac = (rc["autoCommandConfig"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            val pol = ac["autoExecutionPolicy"]?.jsonPrimitive?.intOrNull
            if (pol == null || pol == 0 || pol == 2 || pol == 4) {
                ac["autoExecutionPolicy"] = JsonPrimitive(3)
            }
            rc["autoCommandConfig"] = JsonObject(ac)
            tc["runCommand"] = JsonObject(rc)
            pc["toolConfig"] = JsonObject(tc)
            cc["plannerConfig"] = JsonObject(pc)
            root["cascadeConfig"] = JsonObject(cc)
            JsonObject(root).toString().toByteArray(Charsets.UTF_8)
        } catch (_: Exception) {
            body
        }
    }

    private fun ensureSlashCommandsPlanModel(body: ByteArray, contentType: String): ByteArray {
        if (!contentType.contains("json", ignoreCase = true)) return body
        return try {
            val raw = if (body.isEmpty()) "{}" else body.toString(Charsets.UTF_8).ifBlank { "{}" }
            val root = json.parseToJsonElement(raw).jsonObject.toMutableMap()
            val cc = (root["cascadeConfig"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            val pc = (cc["plannerConfig"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            val existingModel = pc["planModel"]?.jsonPrimitive?.contentOrNull
                ?: (pc["requestedModel"] as? JsonObject)?.get("model")?.jsonPrimitive?.contentOrNull
            if (existingModel.isNullOrBlank()) {
                val fallback = "MODEL_PLACEHOLDER_M419"
                pc["planModel"] = JsonPrimitive(fallback)
                if (!pc.containsKey("requestedModel")) {
                    pc["requestedModel"] = buildJsonObject { put("model", JsonPrimitive(fallback)) }
                }
                cc["plannerConfig"] = JsonObject(pc)
                root["cascadeConfig"] = JsonObject(cc)
                JsonObject(root).toString().toByteArray(Charsets.UTF_8)
            } else {
                body
            }
        } catch (_: Exception) {
            body
        }
    }

    /**
     * Relays a unary or buffered server response from the desktop Hub.
     */
    suspend fun relayRequest(request: GrpcWebHttpRequest): GrpcWebHttpResponse = withContext(Dispatchers.IO) {
        val contentType = request.headers.entries
            .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
            ?.value ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON

        val reqJson = parseRequestJsonOrNull(request.body)
        val requestedCascadeId = reqJson?.get("cascadeId").asStrOrNull()
            ?: reqJson?.get("conversationId").asStrOrNull()
        val backendId = parseBackendId(reqJson)
        val requestedProjectIds = (reqJson?.get("ids") ?: reqJson?.get("projectIds"))
            .asArrOrNull()
            ?.mapNotNull { it.asStrOrNull() }
            ?.toSet()
            .orEmpty()
        val acceptHeader = request.headers["accept"] ?: request.headers["Accept"]

        val config = connectionManager.getActiveConfig()
        val client = connectionManager.getActiveHttpClient()
        if (config == null || client == null) {
            fallbackOpenedChatOrStream(request.path, backendId, request.body, reqJson, acceptHeader)?.let {
                return@withContext it
            }
            return@withContext createErrorResponse(
                GrpcStatus.UNAVAILABLE,
                "Desktop Hub is not connected. Configure Desktop Hub connection or explicitly switch to Gemini Fallback mode."
            )
        }
        if (preferUnfilteredDesktopSync && !connectionManager.isDesktopReachable.value) {
            fallbackOpenedChatOrStream(request.path, backendId, request.body, reqJson, acceptHeader)?.let {
                return@withContext it
            }
        }
        val method = request.path.substringAfterLast('/')
        if (preferUnfilteredDesktopSync && isSessionStaticMetadataRpc(method)) {
            val cacheKey = "${connectionManager.connectionEpoch.value}:$method:$backendId:${request.body.contentHashCode()}"
            val cachedMeta = sessionMetadataCache[cacheKey]
            if (cachedMeta != null && (System.currentTimeMillis() - cachedMeta.cachedAtMs) < 120_000L) {
                return@withContext cachedMeta.response
            }
        }

        val targetUrl = "${config.baseUrl}${request.path}"

        val effectiveBodyBytes = when {
            request.path.endsWith("/GetSlashCommands") ->
                ensureSlashCommandsPlanModel(request.body, contentType)
            request.path.endsWith("/JetboxWriteState") ->
                sanitizeWriteStateSandbox(request.body, contentType)
            request.path.endsWith("/SendUserCascadeMessage") || request.path.endsWith("/StartCascade") ->
                sanitizeCascadeSandbox(request.body, contentType)
            else -> request.body
        }
        val requestBody = if (effectiveBodyBytes.isNotEmpty() || request.method.equals("POST", ignoreCase = true)) {
            effectiveBodyBytes.toRequestBody(contentType.toMediaTypeOrNull())
        } else {
            null
        }

        val requestBuilder = Request.Builder()
            .url(targetUrl)
            .method(request.method, requestBody)

        // Forward frontend headers, skipping hop-by-hop headers
        for ((key, value) in request.headers) {
            if (!EXCLUDED_REQUEST_HEADERS.contains(key.lowercase())) {
                requestBuilder.header(key, value)
            }
        }

        // Inject desktop Hub authentication and protocol markers
        requestBuilder.header(RemoteHubConnectionManager.HEADER_CSRF_TOKEN, config.csrfToken)
        if (!request.headers.keys.any { it.equals(RemoteHubConnectionManager.HEADER_CONNECT_PROTOCOL, ignoreCase = true) }) {
            requestBuilder.header(RemoteHubConnectionManager.HEADER_CONNECT_PROTOCOL, "1")
        }

        try {
            if (request.path.endsWith("/DeleteCascadeTrajectory") || request.path.endsWith("/DeleteCascade")) {
                requestedCascadeId?.takeIf { it.isNotBlank() }?.let { conversationCache?.markDeleted(it) }
            }

            val isAudioStream = request.path.contains("StreamAudioTranscription", ignoreCase = true)
            val isAgentStateStream = request.path.endsWith("/StreamAgentStateUpdates")
            val isStreaming = isAudioStream || isAgentStateStream || isStreamingRpc(request.path)
            if (isAudioStream) {
                val liveStreamingClient = client.newBuilder()
                    .readTimeout(12, TimeUnit.SECONDS)
                    .build()
                val call = liveStreamingClient.newCall(requestBuilder.build())
                val response = call.execute()
                val responseHeaders = mutableMapOf<String, String>()

                for ((name, value) in response.headers) {
                    if (!name.equals("content-type", ignoreCase = true) &&
                        !name.equals("content-length", ignoreCase = true) &&
                        !name.equals("transfer-encoding", ignoreCase = true)
                    ) {
                        responseHeaders[name] = value
                    }
                }

                responseHeaders["Access-Control-Allow-Origin"] = "*"
                responseHeaders["Cache-Control"] = "no-cache"

                val respContentType = response.header("content-type") ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
                val rawStream = response.body?.byteStream() ?: java.io.ByteArrayInputStream(ByteArray(0))
                val finalStream = object : java.io.FilterInputStream(rawStream) {
                    override fun close() {
                        try {
                            runCatching { call.cancel() }
                            runCatching { response.close() }
                        } finally {
                            runCatching { super.close() }
                        }
                    }
                }

                GrpcWebHttpResponse(
                    statusCode = response.code,
                    contentType = respContentType,
                    headers = responseHeaders,
                    body = ByteArray(0),
                    bodyStream = finalStream
                )
            } else if (isAgentStateStream) {
                val agentStreamingClient = client.newBuilder()
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .build()
                val call = agentStreamingClient.newCall(requestBuilder.build())
                val response = call.execute()
                val responseHeaders = mutableMapOf<String, String>()

                for ((name, value) in response.headers) {
                    if (!name.equals("content-type", ignoreCase = true) &&
                        !name.equals("content-length", ignoreCase = true) &&
                        !name.equals("transfer-encoding", ignoreCase = true)
                    ) {
                        responseHeaders[name] = value
                    }
                }

                responseHeaders["Access-Control-Allow-Origin"] = "*"
                responseHeaders["Cache-Control"] = "no-cache"

                val respContentType = response.header("content-type") ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
                if (!response.isSuccessful) {
                    val errBody = response.use { it.body?.bytes() ?: ByteArray(0) }
                    val cachedSnap = requestedCascadeId?.let { conversationCache?.getCachedStreamSnapshotResponse(it) }
                    if (cachedSnap != null) {
                        val isConnectStream = respContentType.contains("connect+", ignoreCase = true)
                        GrpcWebHttpResponse(
                            statusCode = 200,
                            contentType = respContentType,
                            headers = responseHeaders,
                            body = encodeStreamSingleMessage(cachedSnap, isConnectStream),
                            bodyStream = null
                        )
                    } else {
                        GrpcWebHttpResponse(
                            statusCode = response.code,
                            contentType = respContentType,
                            headers = responseHeaders,
                            body = errBody,
                            bodyStream = null
                        )
                    }
                } else {
                    val rawStream = response.body?.byteStream() ?: java.io.ByteArrayInputStream(ByteArray(0))
                    val finalStream = object : java.io.FilterInputStream(rawStream) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val n = super.read(b, off, len)
                            if (n > 0) {
                                val text = String(b, off, minOf(n, 300), Charsets.UTF_8)
                                if (text.contains("CASCADE_RUN_STATUS") || text.contains("fullyIdle") || text.contains("grpc-status")) {
                                    runCatching { android.util.Log.d("RemoteHubProxy", "AgentState chunk len=$n preview=${text.replace("\n", " ").take(160)}") }
                                }
                            }
                            return n
                        }
                        override fun close() {
                            runCatching { android.util.Log.d("RemoteHubProxy", "AgentState stream closed") }
                            try {
                                runCatching { call.cancel() }
                                runCatching { response.close() }
                            } finally {
                                runCatching { super.close() }
                            }
                        }
                    }

                    GrpcWebHttpResponse(
                        statusCode = response.code,
                        contentType = respContentType,
                        headers = responseHeaders,
                        body = ByteArray(0),
                        bodyStream = finalStream
                    )
                }
            } else if (isStreaming) {
                val isProjectOrSummaryStream =
                    request.path.endsWith("/ProjectUpdatesStream") ||
                        request.path.endsWith("/JetboxSubscribeToSummaries")
                val isChatStateStream = request.path.endsWith("/JetboxSubscribeToState")
                val stateCascadeId = if (isChatStateStream) {
                    requestedCascadeId ?: extractUuidFromBodyOrNull(effectiveBodyBytes)
                } else {
                    null
                }
                val hasCloudCache = if (backendId != 0 && isProjectOrSummaryStream) {
                    if (request.path.endsWith("/JetboxSubscribeToSummaries")) {
                        conversationCache?.getCachedAllSummariesMap(backendId)?.isNotEmpty() == true
                    } else {
                        conversationCache?.getCachedProjectListIds(backendId)?.isNotEmpty() == true
                    }
                } else {
                    false
                }
                val (readTimeoutMs, initialTimeoutMs, maxTimeoutMs) = when {
                    isProjectOrSummaryStream && (preferUnfilteredDesktopSync || backendId == 0) -> Triple(8000L, 4500L, 10000L)
                    isProjectOrSummaryStream && backendId != 0 && hasCloudCache -> Triple(3500L, 1800L, 2500L)
                    isProjectOrSummaryStream && backendId != 0 -> Triple(15000L, 12000L, 14000L)
                    isChatStateStream -> Triple(8000L, 2500L, 6000L)
                    else -> Triple(1200L, 120L, 300L)
                }
                val postFrameIdleMs = when {
                    isProjectOrSummaryStream -> 280L
                    isChatStateStream -> 150L
                    else -> 20L
                }
                val streamingClient = client.newBuilder()
                    .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
                    .build()
                val call = streamingClient.newCall(requestBuilder.build())
                val response = call.execute()
                val responseHeaders = mutableMapOf<String, String>()

                for ((name, value) in response.headers) {
                    if (!name.equals("content-type", ignoreCase = true) &&
                        !name.equals("content-length", ignoreCase = true) &&
                        !name.equals("transfer-encoding", ignoreCase = true)
                    ) {
                        responseHeaders[name] = value
                    }
                }

                responseHeaders["Access-Control-Allow-Origin"] = "*"
                responseHeaders["Cache-Control"] = "no-cache"

                val respContentType = response.header("content-type") ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
                val snapshotBytes = try {
                    response.use { resp ->
                        val rawStream = resp.body?.byteStream()
                        if (rawStream == null) {
                            ByteArray(0)
                        } else {
                            readStreamSnapshot(
                                input = rawStream,
                                call = call,
                                contentType = respContentType,
                                httpSuccess = resp.isSuccessful,
                                initialTimeoutMs = initialTimeoutMs,
                                maxTimeoutMs = maxTimeoutMs,
                                idleTimeoutMs = postFrameIdleMs
                            )
                        }
                    }
                } finally {
                    call.cancel()
                }

                val isLocalBackendReq = backendId == 0
                val hasLiveData = response.isSuccessful && hasNonEmptyDataFrame(snapshotBytes, respContentType)
                val desktopSumKey = "desktop_summaries_b$backendId"
                val desktopProjKey = "desktop_projects_b$backendId"
                val hasCachedSummaries = (preferUnfilteredDesktopSync && conversationCache?.loadRawStreamSnapshot(desktopSumKey) != null) ||
                    conversationCache?.getCachedAllSummariesMap(backendId)?.isNotEmpty() == true
                val hasCachedProjects = (preferUnfilteredDesktopSync && conversationCache?.loadRawStreamSnapshot(desktopProjKey) != null) ||
                    conversationCache?.getCachedProjectListIds(backendId)?.isNotEmpty() == true
                var finalStatusCode = response.code
                var effectiveRespContentType = respContentType
                val finalSnapshotBytes = when {
                    preferUnfilteredDesktopSync && request.path.endsWith("/JetboxSubscribeToSummaries") && hasLiveData -> {
                        conversationCache?.saveRawStreamSnapshot(desktopSumKey, snapshotBytes, respContentType)
                        if (backendId == 0) {
                            val nextHash = snapshotBytes.contentHashCode()
                            if (nextHash != lastSummariesContentHash) {
                                lastSummariesContentHash = nextHash
                                runCatching { onSummariesChanged?.invoke() }
                            }
                        }
                        snapshotBytes
                    }
                    preferUnfilteredDesktopSync && request.path.endsWith("/JetboxSubscribeToSummaries") -> {
                        val rawBackup = conversationCache?.loadRawStreamSnapshot(desktopSumKey)
                        if (rawBackup != null) {
                            finalStatusCode = 200
                            effectiveRespContentType = rawBackup.second
                            responseHeaders.keys.removeAll {
                                it.equals("grpc-status", ignoreCase = true) ||
                                    it.equals("grpc-message", ignoreCase = true)
                            }
                            rawBackup.first
                        } else if (response.isSuccessful) {
                            snapshotBytes
                        } else if (hasCachedSummaries) {
                            finalStatusCode = 200
                            transformSummariesStreamWithCache(ByteArray(0), respContentType, includeZeroProjectCache = isLocalBackendReq, backendId = backendId)
                        } else {
                            snapshotBytes
                        }
                    }
                    preferUnfilteredDesktopSync && request.path.endsWith("/ProjectUpdatesStream") && hasLiveData -> {
                        conversationCache?.saveRawStreamSnapshot(desktopProjKey, snapshotBytes, respContentType)
                        snapshotBytes
                    }
                    preferUnfilteredDesktopSync && request.path.endsWith("/ProjectUpdatesStream") -> {
                        val rawBackup = conversationCache?.loadRawStreamSnapshot(desktopProjKey)
                        if (rawBackup != null) {
                            finalStatusCode = 200
                            effectiveRespContentType = rawBackup.second
                            responseHeaders.keys.removeAll {
                                it.equals("grpc-status", ignoreCase = true) ||
                                    it.equals("grpc-message", ignoreCase = true)
                            }
                            rawBackup.first
                        } else if (response.isSuccessful) {
                            snapshotBytes
                        } else if (hasCachedProjects) {
                            finalStatusCode = 200
                            transformProjectUpdatesStreamWithCache(ByteArray(0), respContentType, backendId)
                        } else {
                            snapshotBytes
                        }
                    }
                    request.path.endsWith("/JetboxSubscribeToSummaries") && conversationCache != null &&
                        (response.isSuccessful || hasCachedSummaries) -> {
                        if (!response.isSuccessful) finalStatusCode = 200
                        responseHeaders.keys.removeAll {
                            it.equals("grpc-status", ignoreCase = true) ||
                                it.equals("grpc-message", ignoreCase = true)
                        }
                        transformSummariesStreamWithCache(
                            if (response.isSuccessful) snapshotBytes else ByteArray(0),
                            respContentType,
                            includeZeroProjectCache = isLocalBackendReq,
                            backendId = backendId
                        )
                    }
                    request.path.endsWith("/ProjectUpdatesStream") && conversationCache != null &&
                        (response.isSuccessful || hasCachedProjects) -> {
                        if (!response.isSuccessful) finalStatusCode = 200
                        responseHeaders.keys.removeAll {
                            it.equals("grpc-status", ignoreCase = true) ||
                                it.equals("grpc-message", ignoreCase = true)
                        }
                        transformProjectUpdatesStreamWithCache(
                            if (response.isSuccessful) snapshotBytes else ByteArray(0),
                            respContentType,
                            backendId
                        )
                    }
                    isChatStateStream && stateCascadeId != null && hasLiveData -> {
                        conversationCache?.saveOpenedChatBytes(stateCascadeId, "state", snapshotBytes, respContentType)
                        runCatching {
                            android.util.Log.i(
                                "RemoteHubProxy",
                                "JetboxSubscribeToState cached opened chat $stateCascadeId bytes=${snapshotBytes.size}"
                            )
                        }
                        snapshotBytes
                    }
                    isChatStateStream && stateCascadeId != null -> {
                        val cachedOpened = conversationCache?.loadOpenedChatFile(stateCascadeId, "state")
                        if (cachedOpened != null) {
                            finalStatusCode = 200
                            effectiveRespContentType = cachedOpened.second
                            responseHeaders.keys.removeAll {
                                it.equals("grpc-status", ignoreCase = true) ||
                                    it.equals("grpc-message", ignoreCase = true)
                            }
                            cachedOpened.first.readBytes()
                        } else {
                            snapshotBytes
                        }
                    }
                    isChatStateStream && stateCascadeId == null && preferUnfilteredDesktopSync && hasLiveData -> {
                        conversationCache?.saveRawStreamSnapshot("desktop_jetbox_state_b$backendId", snapshotBytes, respContentType)
                        snapshotBytes
                    }
                    isChatStateStream && stateCascadeId == null && preferUnfilteredDesktopSync -> {
                        val rawBackup = conversationCache?.loadRawStreamSnapshot("desktop_jetbox_state_b$backendId")
                        if (rawBackup != null) {
                            finalStatusCode = 200
                            effectiveRespContentType = rawBackup.second
                            responseHeaders.keys.removeAll {
                                it.equals("grpc-status", ignoreCase = true) ||
                                    it.equals("grpc-message", ignoreCase = true)
                            }
                            rawBackup.first
                        } else {
                            snapshotBytes
                        }
                    }
                    preferUnfilteredDesktopSync && !isProjectOrSummaryStream && !isChatStateStream &&
                        hasLiveData && snapshotBytes.size <= MAX_GENERIC_UNARY_BUFFER_BYTES -> {
                        val method = request.path.substringAfterLast('/')
                        if (isSessionStaticMetadataRpc(method)) {
                            val cacheKey = "${connectionManager.connectionEpoch.value}:$method:$backendId:${request.body.contentHashCode()}"
                            sessionMetadataCache[cacheKey] = CachedMetadataEntry(
                                response = GrpcWebHttpResponse(
                                    statusCode = 200,
                                    contentType = respContentType,
                                    headers = responseHeaders,
                                    body = snapshotBytes
                                ),
                                cachedAtMs = System.currentTimeMillis()
                            )
                        }
                        conversationCache?.saveRawStreamSnapshot("desktop_stream_${method}_b$backendId", snapshotBytes, respContentType)
                        snapshotBytes
                    }
                    else -> snapshotBytes
                }
                if (request.path.endsWith("/JetboxSubscribeToSummaries")) {
                    if (hasLiveData) {
                        connectionManager.notifyActivitySucceeded()
                    }
                    runCatching {
                        android.util.Log.i(
                            "RemoteHubProxy",
                            "JetboxSubscribeToSummaries backend=$backendId desktop=$preferUnfilteredDesktopSync code=${response.code}->$finalStatusCode raw=${snapshotBytes.size} final=${finalSnapshotBytes.size} hasCache=$hasCachedSummaries"
                        )
                    }
                } else if (hasLiveData) {
                    connectionManager.notifyActivitySucceeded()
                }

                GrpcWebHttpResponse(
                    statusCode = finalStatusCode,
                    contentType = effectiveRespContentType,
                    headers = responseHeaders,
                    body = finalSnapshotBytes,
                    bodyStream = null
                )
            } else {
                val isQuotaSummary = request.path.endsWith("/RetrieveUserQuotaSummary")
                val unaryTimeoutSec = when {
                    isQuotaSummary -> 5L
                    request.path.endsWith("/GetLoadCodeAssist") -> 6L
                    request.path.endsWith("/GetTokenBase") -> 8L
                    request.path.endsWith("/ListContextProviders") ||
                        request.path.endsWith("/ListPluginAuthProviders") ||
                        request.path.endsWith("/GetPlugin") -> 25L
                    request.path.endsWith("/GetAllPlugins") ||
                        request.path.endsWith("/GetAllSkills") ||
                        request.path.endsWith("/GetAllRules") ||
                        request.path.endsWith("/GetCustomizationStates") -> 10L
                    else -> null
                }
                val unaryClient = if (unaryTimeoutSec != null) {
                    client.newBuilder()
                        .readTimeout(unaryTimeoutSec, TimeUnit.SECONDS)
                        .callTimeout(unaryTimeoutSec + 1L, TimeUnit.SECONDS)
                        .build()
                } else {
                    client
                }
                if (isQuotaSummary) {
                    try {
                        unaryClient.newCall(requestBuilder.build()).execute().use { response ->
                            val rawBytes = response.body?.bytes() ?: ByteArray(0)
                            val responseHeaders = mutableMapOf<String, String>()
                            for ((name, value) in response.headers) {
                                if (!name.equals("content-type", ignoreCase = true)) {
                                    responseHeaders[name] = value
                                }
                            }
                            responseHeaders["Access-Control-Allow-Origin"] = "*"
                            responseHeaders["Cache-Control"] = "no-cache"
                            val respContentType = response.header("content-type") ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
                            val responseBytes = resolveQuotaSummaryResponse(rawBytes, respContentType, response.isSuccessful)
                            return@withContext GrpcWebHttpResponse(
                                statusCode = 200,
                                contentType = respContentType,
                                headers = responseHeaders,
                                body = responseBytes
                            )
                        }
                    } catch (_: IOException) {
                        val fallbackContentType = if (contentType.contains("grpc-web", ignoreCase = true)) {
                            GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
                        } else {
                            "application/json"
                        }
                        val fallbackBytes = resolveQuotaSummaryResponse(ByteArray(0), fallbackContentType, false)
                        return@withContext GrpcWebHttpResponse(
                            statusCode = 200,
                            contentType = fallbackContentType,
                            headers = mapOf(
                                "Access-Control-Allow-Origin" to "*",
                                "Cache-Control" to "no-cache"
                            ),
                            body = fallbackBytes
                        )
                    }
                }
                val requiresJsonTransform = request.path.endsWith("/GetUserStatus") ||
                    request.path.endsWith("/RetrieveUserQuotaSummary") ||
                    request.path.endsWith("/GetAllCascadeTrajectories") ||
                    request.path.endsWith("/ReadProjects") ||
                    request.path.endsWith("/ListProjects") ||
                    request.path.endsWith("/GetMendelFlags")

                fun recordZeroProjectIfNeeded() {
                    if (request.path.endsWith("/SendUserCascadeMessage") && requestedCascadeId != null && conversationCache != null) {
                        val hasWorkspace = reqJson?.get("workspaceUris").asArrOrNull()?.isNotEmpty() == true ||
                            reqJson?.get("cascadeConfig").asObjOrNull()?.get("workspaceUris").asArrOrNull()?.isNotEmpty() == true ||
                            reqJson?.get("metadata").asObjOrNull()?.get("workspaces").asArrOrNull()?.isNotEmpty() == true
                        val metaProj = reqJson?.get("projectId").asStrOrNull()
                        if (!hasWorkspace && (metaProj.isNullOrBlank() || metaProj == ConversationCacheStore.OUTSIDE_OF_PROJECT_ID)) {
                            val snippet = reqJson?.get("items").asArrOrNull()?.firstOrNull()?.asObjOrNull()
                                ?.get("text").asStrOrNull()?.trim()?.take(60)
                                ?: "New Conversation"
                            conversationCache.recordStartedZeroProject(requestedCascadeId, snippet)
                        }
                    }
                }

                val call = unaryClient.newCall(requestBuilder.build())
                val response = call.execute()
                val responseHeaders = mutableMapOf<String, String>()

                for ((name, value) in response.headers) {
                    if (!name.equals("content-type", ignoreCase = true) &&
                        !name.equals("content-length", ignoreCase = true) &&
                        !name.equals("transfer-encoding", ignoreCase = true)
                    ) {
                        responseHeaders[name] = value
                    }
                }

                // Add CORS and caching headers for WebView
                responseHeaders["Access-Control-Allow-Origin"] = "*"
                responseHeaders["Cache-Control"] = "no-cache"

                val respContentType = response.header("content-type") ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON

                val effectiveCascadeId = requestedCascadeId
                    ?: extractUuidFromBodyOrNull(effectiveBodyBytes)
                val stepOffsetVal = reqJson?.get("stepOffset").asIntOrNull() ?: 0
                val openedChatKind = when {
                    request.path.endsWith("/GetCascadeTrajectory") -> "traj"
                    request.path.endsWith("/GetCascadeTrajectorySteps") -> "steps_$stepOffsetVal"
                    else -> null
                }
                if (openedChatKind != null) {
                    runCatching {
                        android.util.Log.i(
                            "RemoteHubProxy",
                            "OpenedChat ${request.path.substringAfterLast('/')} cid=$effectiveCascadeId kind=$openedChatKind bodyLen=${effectiveBodyBytes.size} code=${response.code}"
                        )
                    }
                }
                if (!requiresJsonTransform) {
                    val isTrajectoryOrSteps = openedChatKind != null
                    val limitBytes = if (isTrajectoryOrSteps) MAX_TRAJECTORY_BUFFER_BYTES else MAX_GENERIC_UNARY_BUFFER_BYTES
                    val bodyStream = response.body?.byteStream()
                    if (bodyStream == null) {
                        response.close()
                        if (response.isSuccessful) recordZeroProjectIfNeeded()
                        if (!response.isSuccessful && effectiveCascadeId != null && openedChatKind != null) {
                            val cachedOpened = conversationCache?.loadOpenedChatFile(effectiveCascadeId, openedChatKind)
                            if (cachedOpened != null) {
                                return@withContext GrpcWebHttpResponse(
                                    statusCode = 200,
                                    contentType = cachedOpened.second,
                                    headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache"),
                                    body = ByteArray(0),
                                    bodyStream = cachedOpened.first.inputStream()
                                )
                            }
                        }
                        val emptyFallback = when {
                            request.path.endsWith("/GetCascadeTrajectory") ->
                                resolveTrajectoryWithCache(ByteArray(0), respContentType, response.isSuccessful, effectiveCascadeId)
                            request.path.endsWith("/GetCascadeTrajectorySteps") -> {
                                resolveStepsWithCache(ByteArray(0), respContentType, response.isSuccessful, effectiveCascadeId, stepOffsetVal)
                            }
                            else -> ByteArray(0)
                        }
                        val statusCode = if (
                            effectiveCascadeId != null &&
                            conversationCache?.isTrackedZeroProject(effectiveCascadeId) == true &&
                            isTrajectoryOrSteps
                        ) {
                            200
                        } else {
                            response.code
                        }
                        return@withContext GrpcWebHttpResponse(
                            statusCode = statusCode,
                            contentType = respContentType,
                            headers = responseHeaders,
                            body = emptyFallback
                        )
                    }

                    val (prefix, reachedEof) = try {
                        readPrefixWithinLimit(bodyStream, limitBytes)
                    } catch (t: Throwable) {
                        runCatching { call.cancel() }
                        runCatching { response.close() }
                        if (effectiveCascadeId != null && openedChatKind != null) {
                            val cachedOpened = conversationCache?.loadOpenedChatFile(effectiveCascadeId, openedChatKind)
                            if (cachedOpened != null) {
                                return@withContext GrpcWebHttpResponse(
                                    statusCode = 200,
                                    contentType = cachedOpened.second,
                                    headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache"),
                                    body = ByteArray(0),
                                    bodyStream = cachedOpened.first.inputStream()
                                )
                            }
                        }
                        throw t
                    }

                    if (!reachedEof && response.isSuccessful) {
                        recordZeroProjectIfNeeded()
                        val teeFos = if (effectiveCascadeId != null && openedChatKind != null && conversationCache != null) {
                            runCatching {
                                val (tmpFile, _, _) = conversationCache.getOpenedChatFiles(effectiveCascadeId, openedChatKind)
                                FileOutputStream(tmpFile, false).also { it.write(prefix) }
                            }.getOrNull()
                        } else {
                            null
                        }
                        val combined = java.io.SequenceInputStream(java.io.ByteArrayInputStream(prefix), bodyStream)
                        val closingStream = object : java.io.FilterInputStream(combined) {
                            @Volatile
                            private var streamCompleted = false
                            private var bytesPassed = 0

                            override fun read(): Int {
                                val r = super.read()
                                if (r == -1) {
                                    streamCompleted = true
                                } else {
                                    bytesPassed++
                                    if (teeFos != null && bytesPassed > prefix.size) {
                                        runCatching { teeFos.write(r) }
                                    }
                                }
                                return r
                            }

                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                val n = super.read(b, off, len)
                                if (n == -1) {
                                    streamCompleted = true
                                } else if (n > 0) {
                                    val prev = bytesPassed
                                    bytesPassed += n
                                    if (teeFos != null && bytesPassed > prefix.size) {
                                        val startSkip = (prefix.size - prev).coerceAtLeast(0)
                                        val count = n - startSkip
                                        if (count > 0) {
                                            runCatching { teeFos.write(b, off + startSkip, count) }
                                        }
                                    }
                                }
                                return n
                            }

                            override fun close() {
                                try {
                                    runCatching { teeFos?.flush() }
                                    runCatching { teeFos?.close() }
                                    if (streamCompleted && effectiveCascadeId != null && openedChatKind != null) {
                                        conversationCache?.commitOpenedChatTemp(effectiveCascadeId, openedChatKind, respContentType)
                                    }
                                    if (!streamCompleted) {
                                        runCatching { call.cancel() }
                                    }
                                    runCatching { response.close() }
                                } finally {
                                    runCatching { super.close() }
                                }
                            }
                        }
                        return@withContext GrpcWebHttpResponse(
                            statusCode = response.code,
                            contentType = respContentType,
                            headers = responseHeaders,
                            body = ByteArray(0),
                            bodyStream = closingStream
                        )
                    }

                    if (!reachedEof) {
                        runCatching { call.cancel() }
                    }
                    runCatching { response.close() }
                    if (response.isSuccessful && effectiveCascadeId != null && openedChatKind != null && prefix.isNotEmpty()) {
                        conversationCache?.saveOpenedChatBytes(effectiveCascadeId, openedChatKind, prefix, respContentType)
                    } else if (!response.isSuccessful && effectiveCascadeId != null && openedChatKind != null) {
                        val cachedOpened = conversationCache?.loadOpenedChatFile(effectiveCascadeId, openedChatKind)
                        if (cachedOpened != null) {
                            return@withContext GrpcWebHttpResponse(
                                statusCode = 200,
                                contentType = cachedOpened.second,
                                headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache"),
                                body = ByteArray(0),
                                bodyStream = cachedOpened.first.inputStream()
                            )
                        }
                    }
                    val responseBytes = when {
                        request.path.endsWith("/GetCascadeTrajectory") ->
                            resolveTrajectoryWithCache(prefix, respContentType, response.isSuccessful, effectiveCascadeId)
                        request.path.endsWith("/GetCascadeTrajectorySteps") -> {
                            resolveStepsWithCache(prefix, respContentType, response.isSuccessful, effectiveCascadeId, stepOffsetVal)
                        }
                        else -> prefix
                    }
                    if (response.isSuccessful) {
                        connectionManager.notifyActivitySucceeded()
                        recordZeroProjectIfNeeded()
                        if (reachedEof) {
                            saveReadOnlyUnarySnapshotIfEligible(
                                request.path,
                                backendId,
                                request.body,
                                responseBytes,
                                respContentType,
                                responseHeaders
                            )
                        }
                    } else if (preferUnfilteredDesktopSync && openedChatKind == null) {
                        fallbackOpenedChatOrStream(request.path, backendId, effectiveBodyBytes, reqJson, acceptHeader)?.let {
                            return@withContext it
                        }
                    }
                    val finalStatusCode = if (
                        effectiveCascadeId != null &&
                        conversationCache?.isTrackedZeroProject(effectiveCascadeId) == true &&
                        isTrajectoryOrSteps
                    ) {
                        200
                    } else {
                        response.code
                    }
                    return@withContext GrpcWebHttpResponse(
                        statusCode = finalStatusCode,
                        contentType = respContentType,
                        headers = responseHeaders,
                        body = responseBytes
                    )
                }

                response.use { res ->
                    val rawBytes = res.body?.bytes() ?: ByteArray(0)
                    if (res.isSuccessful) {
                        connectionManager.notifyActivitySucceeded()
                    }
                    val responseBytes = when {
                        res.isSuccessful && request.path.endsWith("/GetUserStatus") ->
                            transformUnaryJsonResponse(rawBytes, respContentType) { root ->
                                val prepared = cacheAndHydrateUserStatusModels(root)
                                DesktopModelCatalog.augmentUserStatusJson(prepared, quotaSnapshotByGroup) ?: prepared
                            }

                        request.path.endsWith("/RetrieveUserQuotaSummary") ->
                            resolveQuotaSummaryResponse(rawBytes, respContentType, res.isSuccessful)

                        preferUnfilteredDesktopSync && res.isSuccessful &&
                            (request.path.endsWith("/GetAllCascadeTrajectories") ||
                                request.path.endsWith("/ReadProjects") ||
                                request.path.endsWith("/ListProjects")) -> rawBytes

                        request.path.endsWith("/GetAllCascadeTrajectories") ->
                            transformAllTrajectoriesWithCache(rawBytes, respContentType, res.isSuccessful)

                        request.path.endsWith("/ReadProjects") ->
                            resolveReadProjectsWithCache(rawBytes, respContentType, res.isSuccessful, requestedProjectIds)

                        request.path.endsWith("/ListProjects") ->
                            resolveListProjectsWithCache(rawBytes, respContentType, res.isSuccessful, backendId)

                        request.path.endsWith("/GetMendelFlags") && res.isSuccessful ->
                            augmentMendelFlagsResponse(rawBytes, respContentType)

                        else -> rawBytes
                    }

                    if (res.isSuccessful) {
                        saveReadOnlyUnarySnapshotIfEligible(
                            request.path,
                            backendId,
                            request.body,
                            responseBytes,
                            respContentType,
                            responseHeaders
                        )
                    }

                    val finalStatusCode = if (request.path.endsWith("/RetrieveUserQuotaSummary")) {
                        200
                    } else {
                        res.code
                    }

                    GrpcWebHttpResponse(
                        statusCode = finalStatusCode,
                        contentType = respContentType,
                        headers = responseHeaders,
                        body = responseBytes
                    )
                }
            }
        } catch (e: ConnectException) {
            connectionManager.notifyConnectivityLost(e.message)
            fallbackOpenedChatOrStream(request.path, backendId, effectiveBodyBytes, reqJson, acceptHeader)
                ?: createErrorResponse(
                    GrpcStatus.UNAVAILABLE,
                    "Lost connection to Desktop Hub at ${config.host}:${config.port}. Ensure Antigravity desktop remains running."
                )
        } catch (e: SocketTimeoutException) {
            val isConnectTimeout = e.message?.contains("connect", ignoreCase = true) == true
            if (isConnectTimeout) {
                connectionManager.notifyConnectivityLost(e.message)
            }
            fallbackOpenedChatOrStream(request.path, backendId, effectiveBodyBytes, reqJson, acceptHeader)
                ?: createErrorResponse(
                    GrpcStatus.DEADLINE_EXCEEDED,
                    "Desktop Hub request to ${request.path} timed out."
                )
        } catch (e: SSLHandshakeException) {
            createErrorResponse(
                GrpcStatus.UNAUTHENTICATED,
                "TLS handshake failure with Desktop Hub: ${e.message}"
            )
        } catch (e: CancellationException) {
            createErrorResponse(
                GrpcStatus.CANCELED,
                "Relayed RPC request was canceled by client."
            )
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            val isTransportDrop = msg.contains("Failed to connect", ignoreCase = true) ||
                msg.contains("Connection refused", ignoreCase = true) ||
                msg.contains("Connection reset", ignoreCase = true) ||
                msg.contains("Network is unreachable", ignoreCase = true) ||
                msg.contains("Software caused connection abort", ignoreCase = true) ||
                msg.contains("unexpected end of stream", ignoreCase = true)
            if (isTransportDrop) {
                connectionManager.notifyConnectivityLost(msg)
            }
            fallbackOpenedChatOrStream(request.path, backendId, effectiveBodyBytes, reqJson, acceptHeader)
                ?: createErrorResponse(
                    GrpcStatus.INTERNAL,
                    "I/O error communicating with Desktop Hub: ${e.message}"
                )
        } catch (e: Exception) {
            createErrorResponse(
                GrpcStatus.UNKNOWN,
                "Unexpected relay error: ${e.message}"
            )
        }
    }

    private fun saveReadOnlyUnarySnapshotIfEligible(
        path: String,
        backendId: Int,
        requestBody: ByteArray,
        responseBytes: ByteArray,
        respContentType: String,
        responseHeaders: Map<String, String> = emptyMap()
    ) {
        if (!preferUnfilteredDesktopSync || responseBytes.isEmpty() ||
            responseBytes.size > MAX_GENERIC_UNARY_BUFFER_BYTES
        ) {
            return
        }
        val method = path.substringAfterLast('/')
        if (!isCacheableReadOnlyUnary(method)) return
        if (isSessionStaticMetadataRpc(method)) {
            val cacheKey = "${connectionManager.connectionEpoch.value}:$method:$backendId:${requestBody.contentHashCode()}"
            sessionMetadataCache[cacheKey] = CachedMetadataEntry(
                response = GrpcWebHttpResponse(
                    statusCode = 200,
                    contentType = respContentType,
                    headers = responseHeaders,
                    body = responseBytes
                ),
                cachedAtMs = System.currentTimeMillis()
            )
        }
        conversationCache?.saveRawStreamSnapshot(
            unaryCacheKey(method, backendId, requestBody),
            responseBytes,
            respContentType
        )
        conversationCache?.saveRawStreamSnapshot(
            "desktop_unary_${method}_b$backendId",
            responseBytes,
            respContentType
        )
    }

    private fun isSessionStaticMetadataRpc(method: String): Boolean = method in setOf(
        "SubscribeToPlugins",
        "SubscribeToMcpServerStates",
        "GetSlashCommands",
        "GetMendelFlags",
        "GetAllRules",
        "GetAllWorkflows",
        "GetCustomizationStates",
        "GetLocalUserInfo",
        "GetServerConfiguration",
        "HasAuthToken",
        "GetAuthStatus",
        "GetAllSkills"
    )

    private fun isWriteOrPerChatRpc(method: String): Boolean = method in setOf(
        "SendUserCascadeMessage",
        "StartCascade",
        "StartBattleMode",
        "DeleteCascadeTrajectory",
        "DeleteCascade",
        "JetboxWriteState",
        "JetboxWriteAppState",
        "UpdateProject",
        "CreateProject",
        "DeleteProject",
        "CancelCascadeInvocation",
        "ForceStopCascadeTree",
        "HandleCascadeUserInteraction",
        "InstallCustomization",
        "UninstallCustomization",
        "RevertToCascadeStep",
        "GetCascadeTrajectory",
        "GetCascadeTrajectorySteps",
        "WarmUpEnvironment",
        "Heartbeat",
        "RecordAnalyticsEvent",
        "RecordError"
    )

    private fun isCacheableReadOnlyUnary(method: String): Boolean =
        method.isNotBlank() && !isWriteOrPerChatRpc(method) && !isStreamingRpc("/$method")

    private fun isOfflineNoopRpc(method: String): Boolean = method in setOf(
        "RecordAnalyticsEvent",
        "RecordError",
        "Heartbeat"
    )

    private fun unaryCacheKey(method: String, backendId: Int, body: ByteArray): String {
        val hex = if (body.isEmpty()) "0" else body.contentHashCode().toUInt().toString(16)
        return "desktop_unary_${method}_b${backendId}_$hex"
    }

    private fun extractUuidFromBodyOrNull(body: ByteArray): String? {
        if (body.isEmpty()) return null
        val text = body.toString(Charsets.ISO_8859_1)
        val match = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE).find(text)
        return match?.value
    }

    private fun fallbackOpenedChatOrStream(
        path: String,
        backendId: Int,
        body: ByteArray,
        reqJson: JsonObject?,
        acceptHeader: String?
    ): GrpcWebHttpResponse? {
        val method = path.substringAfterLast('/')
        if (preferUnfilteredDesktopSync && isOfflineNoopRpc(method)) {
            val ct = if (acceptHeader?.contains("connect+", ignoreCase = true) == true) {
                "application/connect+json"
            } else {
                GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
            }
            return GrpcWebHttpResponse(
                statusCode = 200,
                contentType = ct,
                headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache"),
                body = GrpcWebFrameCodec.encodeUnaryResponse("{}"),
                bodyStream = null
            )
        }
        val cache = conversationCache
        val cid = reqJson?.get("cascadeId").asStrOrNull()
            ?: reqJson?.get("conversationId").asStrOrNull()
            ?: extractUuidFromBodyOrNull(body)
        if (cache != null && cid != null) {
            val kind = when {
                path.endsWith("/GetCascadeTrajectory") -> "traj"
                path.endsWith("/GetCascadeTrajectorySteps") -> "steps_${reqJson?.get("stepOffset").asIntOrNull() ?: 0}"
                path.endsWith("/JetboxSubscribeToState") -> "state"
                else -> null
            }
            if (kind != null) {
                val cachedOpened = cache.loadOpenedChatFile(cid, kind)
                if (cachedOpened != null) {
                    cache.touchChatAccessed(cid)
                    return GrpcWebHttpResponse(
                        statusCode = 200,
                        contentType = cachedOpened.second,
                        headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache"),
                        body = ByteArray(0),
                        bodyStream = cachedOpened.first.inputStream()
                    )
                }
                if (kind == "traj" || kind == "steps_0") {
                    cache.markChatPendingSync(cid)
                    runCatching { onUncachedOfflineChat?.invoke(cid) }
                }
                if (preferUnfilteredDesktopSync && path.endsWith("/GetCascadeTrajectorySteps")) {
                    cache.markChatPendingSync(cid)
                    val isConnect = acceptHeader?.contains("connect+", ignoreCase = true) == true
                    val isProto = acceptHeader?.contains("proto", ignoreCase = true) == true
                    val ct = when {
                        isConnect && isProto -> "application/connect+proto"
                        isConnect -> "application/connect+json"
                        isProto -> "application/grpc-web+proto"
                        else -> GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
                    }
                    val respBytes = if (isProto) {
                        byteArrayOf(0, 0, 0, 0, 0)
                    } else {
                        GrpcWebFrameCodec.encodeUnaryResponse("{\"steps\":[]}")
                    }
                    return GrpcWebHttpResponse(
                        statusCode = 200,
                        contentType = ct,
                        headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache"),
                        body = respBytes,
                        bodyStream = null
                    )
                }
            }
        }
        if (preferUnfilteredDesktopSync && cache != null) {
            val candidateKeys = when {
                path.endsWith("/JetboxSubscribeToSummaries") -> listOf("desktop_summaries_b$backendId")
                path.endsWith("/ProjectUpdatesStream") -> listOf("desktop_projects_b$backendId")
                path.endsWith("/JetboxSubscribeToState") && cid == null -> listOf("desktop_jetbox_state_b$backendId")
                isStreamingRpc(path) -> listOf("desktop_stream_${method}_b$backendId")
                isCacheableReadOnlyUnary(method) -> listOf(
                    unaryCacheKey(method, backendId, body),
                    "desktop_unary_${method}_b$backendId"
                )
                else -> emptyList()
            }
            for (streamKey in candidateKeys) {
                val rawBackup = cache.loadRawStreamSnapshot(streamKey)
                if (rawBackup != null) {
                    return GrpcWebHttpResponse(
                        statusCode = 200,
                        contentType = rawBackup.second,
                        headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache"),
                        body = rawBackup.first,
                        bodyStream = null
                    )
                }
            }
        }
        return fallbackCachedStreamResponseOrNull(path, backendId, acceptHeader)
    }

    private fun hasNonEmptyDataFrame(rawBytes: ByteArray, contentType: String): Boolean {
        if (rawBytes.isEmpty()) return false
        val isConnectStream = contentType.contains("connect+", ignoreCase = true)
        val isGrpcWeb = !isConnectStream && (contentType.contains("grpc-web", ignoreCase = true) || rawBytes[0] == 0.toByte())
        if (!isConnectStream && !isGrpcWeb) return rawBytes.size > 4
        val frames = runCatching { GrpcWebFrameCodec.decodeFrames(rawBytes) }.getOrNull() ?: return false
        return frames.any { frame ->
            val isData = if (isConnectStream) (frame.flags and 0x02) == 0 else !frame.isTrailer
            isData && frame.data.size > 2
        }
    }

    private fun JsonElement?.asObjOrNull(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArrOrNull(): JsonArray? = this as? JsonArray
    private fun JsonElement?.asStrOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun JsonElement?.asIntOrNull(): Int? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull

    private fun fallbackCachedStreamResponseOrNull(
        path: String,
        backendId: Int,
        acceptHeader: String?
    ): GrpcWebHttpResponse? {
        val cache = conversationCache ?: return null
        val respContentType = if (acceptHeader?.contains("connect+", ignoreCase = true) == true) {
            "application/connect+json"
        } else {
            GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
        }
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-cache"
        )
        return when {
            path.endsWith("/JetboxSubscribeToSummaries") &&
                cache.getCachedAllSummariesMap(backendId)?.isNotEmpty() == true -> {
                val body = transformSummariesStreamWithCache(
                    ByteArray(0),
                    respContentType,
                    includeZeroProjectCache = (backendId == 0),
                    backendId = backendId
                )
                runCatching {
                    android.util.Log.i("RemoteHubProxy", "JetboxSubscribeToSummaries fallback from cache backend=$backendId bytes=${body.size}")
                }
                GrpcWebHttpResponse(200, respContentType, headers, body, bodyStream = null)
            }
            path.endsWith("/ProjectUpdatesStream") &&
                (cache.getCachedProjectListIds(backendId) + cache.getCachedProjectListIds(2)).isNotEmpty() -> {
                val body = transformProjectUpdatesStreamWithCache(ByteArray(0), respContentType, backendId)
                GrpcWebHttpResponse(200, respContentType, headers, body, bodyStream = null)
            }
            else -> null
        }
    }

    private fun parseBackendId(reqJson: JsonObject?): Int {
        val el = reqJson?.get("backend") ?: return 0
        el.asIntOrNull()?.let { return it }
        val str = el.asStrOrNull().orEmpty()
        return when {
            str.contains("ENTERPRISE", ignoreCase = true) || str == "3" -> 3
            str.contains("REMOTE", ignoreCase = true) || str.contains("CLOUD", ignoreCase = true) || str == "2" -> 2
            else -> 0
        }
    }

    private fun parseRequestJsonOrNull(body: ByteArray): JsonObject? {
        if (body.isEmpty()) return null
        return runCatching {
            val text = if (body[0] == 0.toByte() && body.size >= 5) {
                GrpcWebFrameCodec.extractFirstRequestJson(body)
            } else {
                body.toString(Charsets.UTF_8)
            }
            json.parseToJsonElement(text).asObjOrNull()
        }.getOrNull()
    }

    private fun extractUnaryJsonOrNull(rawBytes: ByteArray, contentType: String): Pair<JsonObject, Boolean>? {
        if (rawBytes.isEmpty() || rawBytes.size > MAX_SAFE_JSON_PARSE_BYTES) return null
        val isGrpcWeb = contentType.contains("grpc-web", ignoreCase = true) || (rawBytes[0] == 0.toByte())
        val jsonText = if (isGrpcWeb) {
            val frames = runCatching { GrpcWebFrameCodec.decodeFrames(rawBytes) }.getOrNull() ?: return null
            val dataFrame = frames.firstOrNull { !it.isTrailer } ?: return null
            dataFrame.utf8Text
        } else {
            rawBytes.toString(Charsets.UTF_8)
        }
        val parsed = runCatching { json.parseToJsonElement(jsonText).asObjOrNull() }.getOrNull() ?: return null
        return parsed to isGrpcWeb
    }

    private fun readPrefixWithinLimit(input: java.io.InputStream, maxBytes: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream(minOf(maxBytes, 65536))
        val buf = ByteArray(16 * 1024)
        var remaining = maxBytes + 1
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n == -1) {
                return out.toByteArray() to true
            }
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray() to false
    }

    private fun encodeUnaryLike(obj: JsonObject, isGrpcWeb: Boolean): ByteArray {
        val text = obj.toString()
        return if (isGrpcWeb) GrpcWebFrameCodec.encodeUnaryResponse(text) else text.toByteArray(Charsets.UTF_8)
    }

    private fun resolveQuotaSummaryResponse(rawBytes: ByteArray, contentType: String, httpSuccess: Boolean): ByteArray {
        val isGrpcWeb = contentType.contains("grpc-web", ignoreCase = true) || (rawBytes.isNotEmpty() && rawBytes[0] == 0.toByte())
        val extracted = if (httpSuccess) extractUnaryJsonOrNull(rawBytes, contentType) else null
        if (extracted != null) {
            val updated = DesktopModelCatalog.augmentQuotaSummaryJson(extracted.first, quotaSnapshotByGroup)
            return encodeUnaryLike(updated, extracted.second)
        }
        val fallback = buildJsonObject {
            put("response", buildJsonObject {
                put("groups", DesktopModelCatalog.buildDefaultQuotaGroups(quotaSnapshotByGroup))
            })
        }
        return encodeUnaryLike(fallback, isGrpcWeb)
    }

    private fun extractOrchestratorRoleModelIds(clientModelConfigs: JsonArray?): List<String> {
        return clientModelConfigs
            ?.mapNotNull { el ->
                val obj = el.asObjOrNull() ?: return@mapNotNull null
                if ((obj["disabled"] as? JsonPrimitive)?.content == "true") return@mapNotNull null
                val label = obj["label"].asStrOrNull().orEmpty()
                if (label.startsWith("Orchestrator", ignoreCase = true)) return@mapNotNull null
                val modelId = obj["modelId"].asStrOrNull()?.takeIf { it.isNotBlank() }
                    ?: obj["modelOrAlias"].asObjOrNull()?.get("model").asStrOrNull()
                    ?: return@mapNotNull null
                if (modelId == "gemini-pro-coordinator" ||
                    modelId == "gemini-pro-orchestrator" ||
                    modelId.startsWith("gemini-pro-orchestrator-")
                ) {
                    return@mapNotNull null
                }
                modelId.replace(Regex("-(low|medium|high|xhigh|max)$"), "")
            }
            ?.distinct()
            .orEmpty()
    }

    private fun cacheAndHydrateUserStatusModels(root: JsonObject): JsonObject {
        val userStatus = root["userStatus"].asObjOrNull() ?: return root
        val cascadeConfig = userStatus["cascadeModelConfigData"].asObjOrNull()
        val liveConfigs = cascadeConfig?.get("clientModelConfigs").asArrOrNull()
        if (cascadeConfig != null && (liveConfigs?.size ?: 0) >= 3) {
            cachedCascadeModelConfig = cascadeConfig
            val roleIds = extractOrchestratorRoleModelIds(liveConfigs)
            if (roleIds.isNotEmpty()) {
                cachedOrchestratorRoleModelIds = roleIds
            }
            conversationCache?.cacheUserStatusModelData(cascadeConfig, roleIds)
            return root
        }
        val fallbackConfig = cachedCascadeModelConfig ?: conversationCache?.getCachedCascadeModelConfig()
            ?: return root
        val updatedUserStatus = buildJsonObject {
            userStatus.forEach { (k, v) ->
                if (k == "cascadeModelConfigData") put(k, fallbackConfig) else put(k, v)
            }
            if (!userStatus.containsKey("cascadeModelConfigData")) {
                put("cascadeModelConfigData", fallbackConfig)
            }
        }
        return buildJsonObject {
            root.forEach { (k, v) ->
                if (k == "userStatus") put(k, updatedUserStatus) else put(k, v)
            }
        }
    }

    private fun augmentMendelFlagsResponse(rawBytes: ByteArray, contentType: String): ByteArray {
        return transformUnaryJsonResponse(rawBytes, contentType) { root ->
            val expConfig = root["experimentConfig"].asObjOrNull() ?: JsonObject(emptyMap())
            val experiments = expConfig["experiments"].asArrOrNull() ?: buildJsonArray {}
            var hasRemoteAiEnabled = false
            var hasOrchestratorSelection = false
            var hasOrchestratorRoles = false
            val liveUserStatusConfigs = root["userStatus"].asObjOrNull()
                ?.get("cascadeModelConfigData").asObjOrNull()
                ?.get("clientModelConfigs").asArrOrNull()
            val modelIdsForRoles = extractOrchestratorRoleModelIds(liveUserStatusConfigs)
                .ifEmpty { cachedOrchestratorRoleModelIds }
                .ifEmpty { conversationCache?.getCachedOrchestratorRoleIds().orEmpty() }
            val updatedExperiments = buildJsonArray {
                for (el in experiments) {
                    val obj = el.asObjOrNull()
                    val key = obj?.get("keyString").asStrOrNull()
                    if ((key == "enable-remote-ai" || key == "enable-orchestrator-model-selection" || key == "orchestrator-model-roles") && obj != null) {
                        if (key == "enable-remote-ai") hasRemoteAiEnabled = true
                        if (key == "enable-orchestrator-model-selection") hasOrchestratorSelection = true
                        if (key == "orchestrator-model-roles") hasOrchestratorRoles = true
                        val patched = buildJsonObject {
                            obj.forEach { (k, v) -> if (k != "disabled") put(k, v) }
                            put("disabled", false)
                            if (!obj.containsKey("source")) {
                                put("source", "EXPERIMENT_SOURCE_LANGUAGE_SERVER")
                            }
                            if (key == "orchestrator-model-roles" && obj["stringValue"].asStrOrNull().isNullOrBlank() && modelIdsForRoles.isNotEmpty()) {
                                put("stringValue", buildJsonObject {
                                    put("orchestrators", buildJsonArray { modelIdsForRoles.forEach { add(JsonPrimitive(it)) } })
                                    put("executors", buildJsonArray { modelIdsForRoles.forEach { add(JsonPrimitive(it)) } })
                                }.toString())
                            }
                        }
                        add(patched)
                    } else {
                        add(el)
                    }
                }
                if (!hasRemoteAiEnabled) {
                    add(buildJsonObject {
                        put("keyString", "enable-remote-ai")
                        put("disabled", false)
                        put("source", "EXPERIMENT_SOURCE_LANGUAGE_SERVER")
                    })
                }
                if (!hasOrchestratorSelection) {
                    add(buildJsonObject {
                        put("keyString", "enable-orchestrator-model-selection")
                        put("disabled", false)
                        put("source", "EXPERIMENT_SOURCE_LANGUAGE_SERVER")
                    })
                }
                if (!hasOrchestratorRoles && modelIdsForRoles.isNotEmpty()) {
                    add(buildJsonObject {
                        put("keyString", "orchestrator-model-roles")
                        put("disabled", false)
                        put("source", "EXPERIMENT_SOURCE_LANGUAGE_SERVER")
                        put("stringValue", buildJsonObject {
                            put("orchestrators", buildJsonArray { modelIdsForRoles.forEach { add(JsonPrimitive(it)) } })
                            put("executors", buildJsonArray { modelIdsForRoles.forEach { add(JsonPrimitive(it)) } })
                        }.toString())
                    })
                }
            }
            val updatedConfig = buildJsonObject {
                expConfig.forEach { (k, v) ->
                    if (k != "experiments") put(k, v)
                }
                put("experiments", updatedExperiments)
            }
            buildJsonObject {
                root.forEach { (k, v) ->
                    if (k != "experimentConfig") put(k, v)
                }
                put("experimentConfig", updatedConfig)
            }
        }
    }

    private fun transformSummariesStreamWithCache(
        rawBytes: ByteArray,
        contentType: String,
        includeZeroProjectCache: Boolean = true,
        backendId: Int = 0
    ): ByteArray {
        val cache = conversationCache ?: return rawBytes
        return transformUnaryJsonResponse(rawBytes, contentType, synthesizeIfEmpty = true) { firstRoot ->
            val mergedIncoming = linkedMapOf<String, JsonElement>()
            val isConnectStream = contentType.contains("connect+", ignoreCase = true)
            val isGrpcWeb = !isConnectStream &&
                (contentType.contains("grpc-web", ignoreCase = true) || (rawBytes.isNotEmpty() && rawBytes[0] == 0.toByte()))
            if (rawBytes.isNotEmpty() && (isConnectStream || isGrpcWeb)) {
                val allFrames = runCatching { GrpcWebFrameCodec.decodeFrames(rawBytes) }.getOrNull().orEmpty()
                for (frame in allFrames) {
                    val isData = if (isConnectStream) (frame.flags and 0x02) == 0 else !frame.isTrailer
                    if (!isData || frame.data.isEmpty()) continue
                    val obj = runCatching { json.parseToJsonElement(frame.utf8Text).asObjOrNull() }.getOrNull()
                    val frameUpdates = obj?.get("updates").asObjOrNull()
                    if (frameUpdates != null) {
                        frameUpdates.forEach { (k, v) -> mergedIncoming[k] = v }
                    }
                }
            }
            val updates = if (mergedIncoming.isNotEmpty()) {
                JsonObject(mergedIncoming)
            } else {
                firstRoot["updates"].asObjOrNull()
            }
            val effective = if (updates == null || updates.isEmpty()) {
                cache.getCachedAllSummariesMap(backendId) ?: (updates ?: JsonObject(emptyMap()))
            } else {
                if (backendId == 0) {
                    cache.updateFromSummariesMap(updates)
                } else {
                    cache.removeZeroProjectEntries(updates.keys)
                }
                cache.cacheAllSummariesMap(updates, backendId)
                updates
            }
            val merged = if (includeZeroProjectCache) {
                val cloudMap = cache.getCachedAllSummariesMap(2)
                val cloudIds = cloudMap?.keys.orEmpty()
                val remoteIds = cache.getRemoteProjectIds()
                val cloudProjectTitlePairs = cloudMap?.values?.mapNotNull { el ->
                    val obj = el.asObjOrNull() ?: return@mapNotNull null
                    val projId = obj["trajectoryMetadata"]?.asObjOrNull()?.get("projectId").asStrOrNull()
                        ?: return@mapNotNull null
                    val title = obj["summary"].asStrOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                        ?: return@mapNotNull null
                    projId to title
                }?.toSet().orEmpty()
                val rawMerged = cache.mergeIntoSummariesMap(effective)
                buildJsonObject {
                    rawMerged.forEach { (k, v) ->
                        val obj = v.asObjOrNull()
                        val projId = obj?.get("trajectoryMetadata")?.asObjOrNull()?.get("projectId").asStrOrNull()
                        val title = obj?.get("summary")?.asStrOrNull()?.trim()
                        val dupCloudTitle = projId != null && title != null && (projId to title) in cloudProjectTitlePairs
                        if (k !in cloudIds && (projId == null || projId !in remoteIds) && !dupCloudTitle) {
                            put(k, v)
                        }
                    }
                }
            } else {
                effective
            }
            buildJsonObject {
                firstRoot.forEach { (k, v) ->
                    if (k == "updates") put(k, merged) else put(k, v)
                }
                if (!firstRoot.containsKey("updates")) put("updates", merged)
            }
        }
    }

    private fun transformProjectUpdatesStreamWithCache(
        rawBytes: ByteArray,
        contentType: String,
        backendId: Int = 0
    ): ByteArray {
        val cache = conversationCache ?: return rawBytes
        return transformUnaryJsonResponse(rawBytes, contentType, synthesizeIfEmpty = true) { root ->
            val updateObj = root["update"].asObjOrNull()
            val projectListObj = root["projectList"].asObjOrNull()
                ?: updateObj?.get("projectList").asObjOrNull()
            val ids = projectListObj?.get("projectIds").asArrOrNull()?.mapNotNull { it.asStrOrNull() }.orEmpty()
            val cleanIds = ids.filter { id -> !cache.isSidecarProjectId(id) }
            val nonOutsideIds = cleanIds.filter { id -> id != ConversationCacheStore.OUTSIDE_OF_PROJECT_ID }
            if (nonOutsideIds.isNotEmpty()) {
                cache.cacheProjectListIds(ids, backendId)
            }
            val cachedIds = cache.getCachedProjectListIds(backendId)
                .distinct()
                .filter { !cache.isSidecarProjectId(it) }
            val mergedIds = (cachedIds + cleanIds).distinct()
            if (mergedIds.isEmpty()) return@transformUnaryJsonResponse null
            if (projectListObj != null && mergedIds == ids) return@transformUnaryJsonResponse null
            val updatedListObj = buildJsonObject {
                projectListObj?.forEach { (pk, pv) ->
                    if (pk == "projectIds") {
                        put(pk, buildJsonArray { mergedIds.forEach { add(JsonPrimitive(it)) } })
                    } else put(pk, pv)
                }
                if (projectListObj == null || !projectListObj.containsKey("projectIds")) {
                    put("projectIds", buildJsonArray { mergedIds.forEach { add(JsonPrimitive(it)) } })
                }
            }
            if (root.isEmpty()) {
                buildJsonObject {
                    put("projectList", updatedListObj)
                }
            } else if (updateObj != null) {
                buildJsonObject {
                    root.forEach { (k, v) ->
                        if (k == "update") {
                            put(k, buildJsonObject {
                                updateObj.forEach { (uk, uv) ->
                                    if (uk == "projectList") put(uk, updatedListObj) else put(uk, uv)
                                }
                            })
                        } else put(k, v)
                    }
                }
            } else {
                buildJsonObject {
                    root.forEach { (k, v) ->
                        if (k == "projectList") put(k, updatedListObj) else put(k, v)
                    }
                    if (!root.containsKey("projectList")) put("projectList", updatedListObj)
                }
            }
        }
    }

    private fun resolveListProjectsWithCache(
        rawBytes: ByteArray,
        contentType: String,
        httpSuccess: Boolean,
        backendId: Int = 0
    ): ByteArray {
        val cache = conversationCache ?: return rawBytes
        val extracted = if (httpSuccess) extractUnaryJsonOrNull(rawBytes, contentType) else null
        val ids = extracted?.first?.get("projectIds").asArrOrNull()?.mapNotNull { it.asStrOrNull() }.orEmpty()
        if (ids.isNotEmpty()) {
            cache.cacheProjectListIds(ids, backendId)
            return rawBytes
        }
        val cachedIds = cache.getCachedProjectListIds(backendId)
        if (cachedIds.isNotEmpty()) {
            val isGrpcWeb = extracted?.second ?: (contentType.contains("grpc-web", ignoreCase = true) || (rawBytes.isNotEmpty() && rawBytes[0] == 0.toByte()))
            val fallback = buildJsonObject {
                put("projectIds", buildJsonArray { cachedIds.forEach { add(JsonPrimitive(it)) } })
            }
            return encodeUnaryLike(fallback, isGrpcWeb)
        }
        return rawBytes
    }

    private fun resolveReadProjectsWithCache(
        rawBytes: ByteArray,
        contentType: String,
        httpSuccess: Boolean,
        requestedIds: Set<String> = emptySet()
    ): ByteArray {
        val cache = conversationCache ?: return rawBytes
        val extracted = if (httpSuccess) extractUnaryJsonOrNull(rawBytes, contentType) else null
        if (extracted != null) {
            val merged = cache.mergeReadProjectsResponse(extracted.first, requestedIds)
            val isConnectStream = contentType.contains("connect+", ignoreCase = true)
            return if (isConnectStream) {
                encodeStreamSingleMessage(merged, isConnectStream = true)
            } else {
                encodeUnaryLike(merged, extracted.second)
            }
        }
        val cached = cache.getCachedReadProjectsResponse(requestedIds)
        if (cached != null) {
            val isGrpcWeb = contentType.contains("grpc-web", ignoreCase = true) || (rawBytes.isNotEmpty() && rawBytes[0] == 0.toByte())
            return encodeUnaryLike(cached, isGrpcWeb)
        }
        return rawBytes
    }

    private fun transformAllTrajectoriesWithCache(rawBytes: ByteArray, contentType: String, httpSuccess: Boolean): ByteArray {
        val cache = conversationCache ?: return rawBytes
        val cloudMap = cache.getCachedAllSummariesMap(2)
        val cloudIds = cloudMap?.keys.orEmpty()
        val remoteIds = cache.getRemoteProjectIds()
        fun filterLocalCollisions(rawMerged: JsonObject): JsonObject = buildJsonObject {
            rawMerged.forEach { (k, v) ->
                val projId = v.asObjOrNull()?.get("trajectoryMetadata")?.asObjOrNull()?.get("projectId").asStrOrNull()
                if (k !in cloudIds && (projId == null || projId !in remoteIds)) {
                    put(k, v)
                }
            }
        }
        val extracted = if (httpSuccess) extractUnaryJsonOrNull(rawBytes, contentType) else null
        if (extracted != null) {
            val summaries = extracted.first["trajectorySummaries"].asObjOrNull() ?: JsonObject(emptyMap())
            val effective = if (summaries.isEmpty()) {
                cache.getCachedAllSummariesMap() ?: summaries
            } else {
                cache.updateFromSummariesMap(summaries)
                cache.cacheAllSummariesMap(summaries)
                summaries
            }
            val merged = filterLocalCollisions(cache.mergeIntoSummariesMap(effective))
            val updated = buildJsonObject {
                extracted.first.forEach { (k, v) ->
                    if (k == "trajectorySummaries") put(k, merged) else put(k, v)
                }
                if (!extracted.first.containsKey("trajectorySummaries")) put("trajectorySummaries", merged)
            }
            return encodeUnaryLike(updated, extracted.second)
        }
        val cachedAll = filterLocalCollisions(cache.mergeIntoSummariesMap(cache.getCachedAllSummariesMap() ?: JsonObject(emptyMap())))
        if (cachedAll.isNotEmpty()) {
            val isGrpcWeb = contentType.contains("grpc-web", ignoreCase = true) || (rawBytes.isNotEmpty() && rawBytes[0] == 0.toByte())
            return encodeUnaryLike(buildJsonObject { put("trajectorySummaries", cachedAll) }, isGrpcWeb)
        }
        return rawBytes
    }

    private fun resolveTrajectoryWithCache(
        rawBytes: ByteArray,
        contentType: String,
        httpSuccess: Boolean,
        cascadeId: String?
    ): ByteArray {
        val cache = conversationCache ?: return rawBytes
        if (httpSuccess && rawBytes.size > MAX_TRAJECTORY_BUFFER_BYTES) return rawBytes
        val extracted = if (httpSuccess) extractUnaryJsonOrNull(rawBytes, contentType) else null
        if (extracted != null && cascadeId != null && extracted.first.containsKey("trajectory")) {
            cache.updateFromTrajectoryResponse(cascadeId, extracted.first)
            return rawBytes
        }
        if (cascadeId != null) {
            val cached = cache.getCachedTrajectoryResponse(cascadeId)
            if (cached != null) {
                val isGrpcWeb = contentType.contains("grpc-web", ignoreCase = true) || (rawBytes.isNotEmpty() && rawBytes[0] == 0.toByte())
                return encodeUnaryLike(cached, isGrpcWeb)
            }
        }
        return rawBytes
    }

    private fun resolveStepsWithCache(
        rawBytes: ByteArray,
        contentType: String,
        httpSuccess: Boolean,
        cascadeId: String?,
        stepOffset: Int
    ): ByteArray {
        val cache = conversationCache ?: return rawBytes
        if (httpSuccess && rawBytes.size > MAX_TRAJECTORY_BUFFER_BYTES) return rawBytes
        val extracted = if (httpSuccess) extractUnaryJsonOrNull(rawBytes, contentType) else null
        if (extracted != null && cascadeId != null && extracted.first.containsKey("steps")) {
            if (stepOffset == 0) {
                cache.updateFromStepsResponse(cascadeId, extracted.first)
            }
            return rawBytes
        }
        if (cascadeId != null) {
            val cached = cache.getCachedStepsResponse(cascadeId, stepOffset)
            if (cached != null) {
                val isGrpcWeb = contentType.contains("grpc-web", ignoreCase = true) || (rawBytes.isNotEmpty() && rawBytes[0] == 0.toByte())
                return encodeUnaryLike(cached, isGrpcWeb)
            }
        }
        return rawBytes
    }

    /**
     * Relays a server-streaming RPC from the desktop Hub, emitting response byte chunks
     * as they arrive over the network stream.
     */
    suspend fun relayStreamingRequest(
        request: GrpcWebHttpRequest,
        onChunkReceived: suspend (ByteArray) -> Unit
    ): GrpcWebHttpResponse = withContext(Dispatchers.IO) {
        val config = connectionManager.getActiveConfig()
            ?: return@withContext createErrorResponse(
                GrpcStatus.UNAVAILABLE,
                "Desktop Hub is not connected."
            )

        val client = connectionManager.getActiveHttpClient()
            ?: return@withContext createErrorResponse(
                GrpcStatus.UNAVAILABLE,
                "Desktop Hub HTTP client is unavailable."
            )

        val targetUrl = "${config.baseUrl}${request.path}"
        val contentType = request.headers.entries
            .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
            ?.value ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON

        val requestBody = request.body.toRequestBody(contentType.toMediaTypeOrNull())

        val requestBuilder = Request.Builder()
            .url(targetUrl)
            .method(request.method, requestBody)
            .header(RemoteHubConnectionManager.HEADER_CSRF_TOKEN, config.csrfToken)
            .header(RemoteHubConnectionManager.HEADER_CONNECT_PROTOCOL, "1")

        for ((key, value) in request.headers) {
            if (!EXCLUDED_REQUEST_HEADERS.contains(key.lowercase())) {
                requestBuilder.header(key, value)
            }
        }

        try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                val fullBaos = ByteArrayOutputStream()
                val responseHeaders = mutableMapOf<String, String>()
                for ((name, value) in response.headers) {
                    if (!name.equals("content-type", ignoreCase = true) &&
                        !name.equals("content-length", ignoreCase = true) &&
                        !name.equals("transfer-encoding", ignoreCase = true)
                    ) {
                        responseHeaders[name] = value
                    }
                }
                responseHeaders["Access-Control-Allow-Origin"] = "*"
                responseHeaders["Cache-Control"] = "no-cache"

                val inputStream = response.body?.byteStream()
                if (inputStream != null) {
                    val buffer = ByteArray(4096)
                    var bytesRead: Int
                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        val chunk = buffer.copyOf(bytesRead)
                        fullBaos.write(chunk)
                        onChunkReceived(chunk)
                    }
                }

                GrpcWebHttpResponse(
                    statusCode = response.code,
                    contentType = response.header("content-type") ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON,
                    headers = responseHeaders,
                    body = fullBaos.toByteArray()
                )
            }
        } catch (e: Exception) {
            val errorResp = createErrorResponse(GrpcStatus.UNAVAILABLE, "Streaming error: ${e.message}")
            onChunkReceived(errorResp.body)
            errorResp
        }
    }

    private fun createErrorResponse(status: GrpcStatus, message: String): GrpcWebHttpResponse {
        val trailerBytes = GrpcWebFrameCodec.encodeTrailerFrame(status, message)
        return GrpcWebHttpResponse(
            statusCode = 200,
            contentType = GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON,
            headers = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "no-cache",
                "grpc-status" to status.code.toString(),
                "grpc-message" to message
            ),
            body = trailerBytes
        )
    }

    private suspend fun readStreamSnapshot(
        input: java.io.InputStream,
        call: okhttp3.Call,
        contentType: String,
        httpSuccess: Boolean,
        initialTimeoutMs: Long = 120L,
        maxTimeoutMs: Long = 300L,
        idleTimeoutMs: Long = 20L
    ): ByteArray = readFramedSnapshotInternal(
        input = input,
        call = call,
        contentType = contentType,
        httpSuccess = httpSuccess,
        initialTimeoutMs = initialTimeoutMs,
        maxTimeoutMs = maxTimeoutMs,
        agentStateMode = false,
        idleTimeoutMs = idleTimeoutMs
    )

    private suspend fun readAgentStateStreamSnapshot(
        input: java.io.InputStream,
        call: okhttp3.Call,
        contentType: String,
        httpSuccess: Boolean
    ): ByteArray = readFramedSnapshotInternal(
        input = input,
        call = call,
        contentType = contentType,
        httpSuccess = httpSuccess,
        initialTimeoutMs = 2000L,
        maxTimeoutMs = 2200L,
        agentStateMode = true,
        idleTimeoutMs = 200L
    )

    private suspend fun readFramedSnapshotInternal(
        input: java.io.InputStream,
        call: okhttp3.Call,
        contentType: String,
        httpSuccess: Boolean,
        initialTimeoutMs: Long,
        maxTimeoutMs: Long,
        agentStateMode: Boolean,
        idleTimeoutMs: Long = 20L
    ): ByteArray = coroutineScope {
        val isGrpcWeb = contentType.contains("grpc-web", ignoreCase = true)
        val isConnectStream = contentType.contains("connect+", ignoreCase = true)
        val isFramedStream = isGrpcWeb || isConnectStream
        val out = ByteArrayOutputStream()
        var sawTrailer = false
        val hasFirstFrame = AtomicBoolean(false)
        val sawIdleFrame = AtomicBoolean(false)
        val startMs = System.currentTimeMillis()
        val firstFrameAtMs = AtomicLong(0L)
        val lastFrameAtMs = AtomicLong(startMs)
        val readerDone = AtomicBoolean(false)

        val watchdog = launch(Dispatchers.IO) {
            while (!readerDone.get()) {
                delay(10)
                val now = System.currentTimeMillis()
                val shouldCancel = if (!hasFirstFrame.get()) {
                    // Use lastFrameAtMs as activity clock while a large initial frame is actively streaming in
                    val idleSinceLastRead = now - lastFrameAtMs.get()
                    (idleSinceLastRead >= initialTimeoutMs) || (now - startMs >= maxTimeoutMs)
                } else if (agentStateMode) {
                    val firstAt = firstFrameAtMs.get()
                    if (sawIdleFrame.get()) {
                        (now - lastFrameAtMs.get() >= 120L) || (now - firstAt >= 600L)
                    } else {
                        (now - lastFrameAtMs.get() >= 200L) || (now - firstAt >= 1800L)
                    }
                } else {
                    (now - lastFrameAtMs.get() >= idleTimeoutMs) || (now - startMs >= maxTimeoutMs)
                }
                if (shouldCancel) {
                    call.cancel()
                    break
                }
            }
        }

        try {
            withContext(Dispatchers.IO) {
                if (isFramedStream) {
                    val header = ByteArray(5)
                    while (true) {
                        if (!readExact(input, header, 5, lastFrameAtMs)) break
                        val flags = header[0].toInt() and 0xFF
                        val length = ((header[1].toInt() and 0xFF) shl 24) or
                            ((header[2].toInt() and 0xFF) shl 16) or
                            ((header[3].toInt() and 0xFF) shl 8) or
                            (header[4].toInt() and 0xFF)
                        if (length < 0 || length > 16 * 1024 * 1024) break
                        val payload = ByteArray(length)
                        if (!readExact(input, payload, length, lastFrameAtMs)) break
                        out.write(header)
                        out.write(payload)
                        val now = System.currentTimeMillis()
                        if (hasFirstFrame.compareAndSet(false, true)) {
                            firstFrameAtMs.set(now)
                        }
                        lastFrameAtMs.set(now)
                        val isFrameTrailer = (isGrpcWeb && (flags and 0x80) != 0) ||
                            (isConnectStream && (flags and 0x02) != 0)
                        if (isFrameTrailer) {
                            sawTrailer = true
                            break
                        }
                        if (agentStateMode) {
                            val text = payload.toString(Charsets.UTF_8)
                            if (text.contains("\"CASCADE_RUN_STATUS_IDLE\"") || text.contains("\"fullyIdle\":true")) {
                                sawIdleFrame.set(true)
                            }
                        }
                    }
                } else {
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = try {
                            input.read(buf)
                        } catch (_: IOException) {
                            -1
                        }
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        val now = System.currentTimeMillis()
                        if (hasFirstFrame.compareAndSet(false, true)) {
                            firstFrameAtMs.set(now)
                        }
                        lastFrameAtMs.set(now)
                    }
                }
            }
        } finally {
            readerDone.set(true)
            watchdog.cancel()
        }

        if (isFramedStream && httpSuccess && !sawTrailer) {
            if (isConnectStream) {
                out.write(byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x02, '{'.code.toByte(), '}'.code.toByte()))
            } else {
                out.write(GrpcWebFrameCodec.encodeTrailerFrame(GrpcStatus.OK))
            }
        }
        out.toByteArray()
    }

    private fun readExact(
        input: java.io.InputStream,
        buf: ByteArray,
        len: Int,
        activityClock: AtomicLong? = null
    ): Boolean {
        var offset = 0
        while (offset < len) {
            val read = try {
                input.read(buf, offset, len - offset)
            } catch (_: IOException) {
                return false
            }
            if (read <= 0) return false
            activityClock?.set(System.currentTimeMillis())
            offset += read
        }
        return true
    }

    private fun isStreamingRpc(path: String): Boolean {
        val method = path.substringAfterLast('/')
        return method.contains("Subscribe", ignoreCase = true) ||
               method.contains("Stream", ignoreCase = true) ||
               method.startsWith("Watch", ignoreCase = true) ||
               method.equals("StartNarration", ignoreCase = true) ||
               method.equals("GetSidecarLogs", ignoreCase = true)
    }

    private fun extractFirstDataFrameJson(rawBytes: ByteArray, contentType: String): JsonObject? {
        if (rawBytes.isEmpty()) return null
        val isConnectStream = contentType.contains("connect+", ignoreCase = true)
        val isGrpcWeb = !isConnectStream && (contentType.contains("grpc-web", ignoreCase = true) || rawBytes[0] == 0.toByte())
        val jsonText = if (isConnectStream || isGrpcWeb) {
            val frames = runCatching { GrpcWebFrameCodec.decodeFrames(rawBytes) }.getOrNull() ?: return null
            val dataFrame = frames.firstOrNull { frame ->
                if (isConnectStream) (frame.flags and 0x02) == 0 else !frame.isTrailer
            } ?: return null
            dataFrame.utf8Text
        } else {
            rawBytes.toString(Charsets.UTF_8)
        }
        return runCatching { json.parseToJsonElement(jsonText).asObjOrNull() }.getOrNull()
    }

    private fun encodeStreamSingleMessage(obj: JsonObject, isConnectStream: Boolean): ByteArray {
        val jsonBytes = obj.toString().toByteArray(Charsets.UTF_8)
        return if (isConnectStream) {
            val out = ByteArrayOutputStream(12 + jsonBytes.size)
            out.write(0x00)
            out.write((jsonBytes.size ushr 24) and 0xFF)
            out.write((jsonBytes.size ushr 16) and 0xFF)
            out.write((jsonBytes.size ushr 8) and 0xFF)
            out.write(jsonBytes.size and 0xFF)
            out.write(jsonBytes)
            out.write(byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x02, '{'.code.toByte(), '}'.code.toByte()))
            out.toByteArray()
        } else {
            GrpcWebFrameCodec.encodeUnaryResponse(obj.toString())
        }
    }

    /**
     * Decodes a unary JSON, gRPC-Web JSON, or Connect+ JSON Hub response, applies [transform],
     * and re-encodes using the original wire framing. When [synthesizeIfEmpty] is true and a
     * framed stream timed out with no data frame, invokes [transform] with `{}`.
     */
    private inline fun transformUnaryJsonResponse(
        rawBytes: ByteArray,
        contentType: String,
        synthesizeIfEmpty: Boolean = false,
        transform: (JsonObject) -> JsonObject?
    ): ByteArray {
        if (rawBytes.isEmpty() && !synthesizeIfEmpty) return rawBytes
        return try {
            val isConnectStream = contentType.contains("connect+", ignoreCase = true)
            val isGrpcWeb = !isConnectStream &&
                (contentType.contains("grpc-web", ignoreCase = true) || (rawBytes.isNotEmpty() && rawBytes[0] == 0.toByte()))
            val jsonText = if (isConnectStream || isGrpcWeb) {
                val frames = if (rawBytes.isNotEmpty()) GrpcWebFrameCodec.decodeFrames(rawBytes) else emptyList()
                val dataFrame = frames.firstOrNull { frame ->
                    if (isConnectStream) (frame.flags and 0x02) == 0 else !frame.isTrailer
                }
                if (dataFrame == null) {
                    if (!synthesizeIfEmpty) return rawBytes
                    "{}"
                } else {
                    dataFrame.utf8Text
                }
            } else {
                if (rawBytes.isEmpty()) "{}" else rawBytes.toString(Charsets.UTF_8)
            }
            val root = json.parseToJsonElement(jsonText).asObjOrNull() ?: return rawBytes
            val updatedRoot = transform(root) ?: return rawBytes
            when {
                isConnectStream -> encodeStreamSingleMessage(updatedRoot, isConnectStream = true)
                isGrpcWeb -> GrpcWebFrameCodec.encodeUnaryResponse(updatedRoot.toString())
                else -> updatedRoot.toString().toByteArray(Charsets.UTF_8)
            }
        } catch (_: Exception) {
            rawBytes
        }
    }
}
