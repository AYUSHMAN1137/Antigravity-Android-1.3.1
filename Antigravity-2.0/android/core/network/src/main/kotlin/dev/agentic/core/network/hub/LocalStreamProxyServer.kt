package dev.agentic.core.network.hub

import dev.agentic.core.network.jetski.GrpcWebFrameCodec
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback HTTP/1.1 chunked streaming proxy for long-lived Connect/gRPC-Web server streams
 * (e.g. `StreamAgentStateUpdates`).
 *
 * Android WebView's `shouldInterceptRequest` (`WebResourceResponse`) can buffer small trailing
 * `InputStream` chunks until more bytes arrive or EOF. Routing `StreamAgentStateUpdates` through
 * a real `127.0.0.1` HTTP/1.1 `Transfer-Encoding: chunked` socket causes Chromium's native network
 * stack to flush every chunk to `fetch()`'s `ReadableStream` immediately.
 */
internal class LocalStreamProxyServer(
    private val connectionManager: RemoteHubConnectionManager,
    private val conversationCache: ConversationCacheStore? = null,
    private val onUncachedOfflineChat: ((String) -> Unit)? = null
) {
    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    private val closed = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "agy-stream-proxy-worker").apply { isDaemon = true }
    }

    init {
        Thread({
            while (!closed.get() && !serverSocket.isClosed) {
                try {
                    val client = serverSocket.accept()
                    executor.execute { handleClient(client) }
                } catch (_: IOException) {
                    if (closed.get()) break
                }
            }
        }, "agy-stream-proxy-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { serverSocket.close() }
            runCatching { executor.shutdownNow() }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 10_000
                val input = BufferedInputStream(sock.getInputStream())
                val out = BufferedOutputStream(sock.getOutputStream())

                val requestLine = readLineAscii(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1]

                val headers = linkedMapOf<String, String>()
                while (true) {
                    val line = readLineAscii(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val name = line.substring(0, idx).trim()
                        val value = line.substring(idx + 1).trim()
                        headers[name] = value
                    }
                }

                if (method == "OPTIONS") {
                    val resp = buildString {
                        append("HTTP/1.1 204 No Content\r\n")
                        append("Access-Control-Allow-Origin: *\r\n")
                        append("Access-Control-Allow-Methods: POST, GET, OPTIONS\r\n")
                        append("Access-Control-Allow-Headers: *\r\n")
                        append("Access-Control-Max-Age: 86400\r\n")
                        append("Content-Length: 0\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(resp.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }

                val contentLength = headers.entries
                    .firstOrNull { it.key.equals("content-length", ignoreCase = true) }
                    ?.value?.toIntOrNull() ?: 0
                val bodyBytes = if (contentLength > 0) readExact(input, contentLength) else ByteArray(0)

                val isWebSocketUpgrade = method == "GET" && headers.entries.any {
                    it.key.equals("upgrade", ignoreCase = true) && it.value.equals("websocket", ignoreCase = true)
                }
                val isAgentStateStream = !isWebSocketUpgrade && path.contains("StreamAgentStateUpdates")
                val isSummaryStream = !isWebSocketUpgrade && path.contains("JetboxSubscribeToSummaries")
                val isProjectsStream = !isWebSocketUpgrade && path.contains("ProjectUpdatesStream")
                val isPluginsStream = !isWebSocketUpgrade && path.contains("SubscribeToPlugins")
                val isMcpStream = !isWebSocketUpgrade && path.contains("SubscribeToMcpServerStates")
                val backendId = if (isSummaryStream || isProjectsStream || isPluginsStream || isMcpStream) {
                    extractBackendId(bodyBytes)
                } else {
                    0
                }
                val snapshotKey = when {
                    backendId != 0 -> null
                    isSummaryStream -> "desktop_summaries_b0"
                    isProjectsStream -> "desktop_projects_b0"
                    isPluginsStream -> "desktop_stream_SubscribeToPlugins_b0"
                    isMcpStream -> "desktop_stream_SubscribeToMcpServerStates_b0"
                    else -> null
                }
                val requestedCid = if (isAgentStateStream) extractConversationId(bodyBytes) else null

                val config = connectionManager.getActiveConfig()
                val client = connectionManager.getActiveHttpClient()
                if (config == null || client == null) {
                    if (isAgentStateStream && tryServeOfflineAgentStateStream(sock, input, out, requestedCid)) {
                        return
                    }
                    if (snapshotKey != null && tryServeOfflineSnapshotStream(sock, input, out, snapshotKey)) {
                        return
                    }
                    val resp = "HTTP/1.1 503 Service Unavailable\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }

                if ((isAgentStateStream || snapshotKey != null) && !connectionManager.isDesktopReachable.value) {
                    if (isAgentStateStream && tryServeOfflineAgentStateStream(sock, input, out, requestedCid)) {
                        return
                    }
                    if (snapshotKey != null && tryServeOfflineSnapshotStream(sock, input, out, snapshotKey)) {
                        return
                    }
                    val resp = "HTTP/1.1 503 Service Unavailable\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }

                // Long-lived stream: disable socket timeout once request is read.
                sock.soTimeout = 0

                if (isWebSocketUpgrade) {
                    handleWebSocketUpgrade(sock, input, out, path, headers, config, client)
                    return
                }

                val contentType = headers.entries
                    .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                    ?.value ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON

                val reqBuilder = Request.Builder()
                    .url("${config.baseUrl}$path")
                    .post(bodyBytes.toRequestBody(contentType.toMediaTypeOrNull()))

                for ((name, value) in headers) {
                    if (!name.equals("host", ignoreCase = true) &&
                        !name.equals("content-length", ignoreCase = true) &&
                        !name.equals("connection", ignoreCase = true) &&
                        !name.equals("accept-encoding", ignoreCase = true) &&
                        !name.equals("origin", ignoreCase = true) &&
                        !name.equals("referer", ignoreCase = true)
                    ) {
                        reqBuilder.header(name, value)
                    }
                }
                reqBuilder.header(RemoteHubConnectionManager.HEADER_CSRF_TOKEN, config.csrfToken)
                reqBuilder.header(RemoteHubConnectionManager.HEADER_CONNECT_PROTOCOL, "1")

                val streamingClient = client.newBuilder()
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .build()
                val call = streamingClient.newCall(reqBuilder.build())
                var headersSentToClient = false
                try {
                    call.execute().use { response ->
                        val respCt = response.header("content-type") ?: GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON
                        if (!response.isSuccessful) {
                            if (isAgentStateStream && tryServeOfflineAgentStateStream(sock, input, out, requestedCid)) {
                                return
                            }
                            if (snapshotKey != null && tryServeOfflineSnapshotStream(sock, input, out, snapshotKey)) {
                                return
                            }
                        }
                        connectionManager.notifyActivitySucceeded()
                        val headerText = buildString {
                            append("HTTP/1.1 ${response.code} OK\r\n")
                            append("Content-Type: $respCt\r\n")
                            append("Access-Control-Allow-Origin: *\r\n")
                            append("Access-Control-Expose-Headers: *\r\n")
                            append("Cache-Control: no-cache\r\n")
                            append("Transfer-Encoding: chunked\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headerText.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        headersSentToClient = true

                        val rawStream = response.body?.byteStream() ?: return
                        val cacheTee = if (isAgentStateStream && response.isSuccessful && requestedCid != null && conversationCache != null) {
                            Frame0DiskTee(conversationCache, requestedCid, respCt)
                        } else {
                            null
                        }
                        val snapshotTee = if (snapshotKey != null && response.isSuccessful && conversationCache != null) {
                            SnapshotDiskTee(conversationCache, snapshotKey, respCt)
                        } else {
                            null
                        }
                        try {
                            val buf = ByteArray(16384)
                            while (true) {
                                val n = rawStream.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                out.write("${n.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                                out.write(buf, 0, n)
                                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                                out.flush()
                                cacheTee?.onBytes(buf, 0, n)
                                snapshotTee?.onBytes(buf, 0, n)
                            }
                        } finally {
                            cacheTee?.close()
                            snapshotTee?.close()
                        }
                        out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        out.flush()
                    }
                } catch (e: IOException) {
                    if (!headersSentToClient) {
                        if (isAgentStateStream || snapshotKey != null) {
                            connectionManager.notifyConnectivityLost(e.message)
                        }
                        if (isAgentStateStream && tryServeOfflineAgentStateStream(sock, input, out, requestedCid)) {
                            return
                        }
                        if (snapshotKey != null && tryServeOfflineSnapshotStream(sock, input, out, snapshotKey)) {
                            return
                        }
                        val resp = "HTTP/1.1 503 Service Unavailable\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n"
                        runCatching {
                            out.write(resp.toByteArray(Charsets.US_ASCII))
                            out.flush()
                        }
                    }
                } finally {
                    runCatching { call.cancel() }
                }
            } catch (_: IOException) {
                // Client disconnected or upstream closed.
            }
        }
    }

    private fun handleWebSocketUpgrade(
        clientSocket: Socket,
        clientIn: InputStream,
        clientOut: BufferedOutputStream,
        path: String,
        headers: Map<String, String>,
        config: DesktopHubConfig,
        httpClient: okhttp3.OkHttpClient
    ) {
        val upstream: Socket = try {
            if (config.useTls) {
                httpClient.sslSocketFactory.createSocket(config.host, config.port)
            } else {
                Socket(config.host, config.port)
            }
        } catch (_: IOException) {
            val resp = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            clientOut.write(resp.toByteArray(Charsets.US_ASCII))
            clientOut.flush()
            return
        }

        upstream.use { upSock ->
            try {
                upSock.soTimeout = 15_000
                val upOut = BufferedOutputStream(upSock.getOutputStream())
                val upIn = BufferedInputStream(upSock.getInputStream())

                val reqText = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(config.host).append(':').append(config.port).append("\r\n")
                    for ((name, value) in headers) {
                        if (!name.equals("host", ignoreCase = true) &&
                            !name.equals("origin", ignoreCase = true) &&
                            !name.equals("x-codeium-csrf-token", ignoreCase = true)
                        ) {
                            append(name).append(": ").append(value).append("\r\n")
                        }
                    }
                    append(RemoteHubConnectionManager.HEADER_CSRF_TOKEN).append(": ").append(config.csrfToken).append("\r\n\r\n")
                }
                upOut.write(reqText.toByteArray(Charsets.US_ASCII))
                upOut.flush()

                val statusLine = readLineAscii(upIn)
                if (statusLine.isNullOrBlank()) {
                    val resp = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    clientOut.write(resp.toByteArray(Charsets.US_ASCII))
                    clientOut.flush()
                    return
                }
                val respHeaderLines = mutableListOf(statusLine)
                while (true) {
                    val line = readLineAscii(upIn) ?: break
                    if (line.isEmpty()) break
                    respHeaderLines.add(line)
                }
                val handshakeBytes = (respHeaderLines.joinToString("\r\n") + "\r\n\r\n").toByteArray(Charsets.US_ASCII)
                clientOut.write(handshakeBytes)
                clientOut.flush()

                if (!statusLine.contains(" 101 ")) {
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = upIn.read(buf)
                        if (n <= 0) break
                        clientOut.write(buf, 0, n)
                        clientOut.flush()
                    }
                    return
                }

                upSock.soTimeout = 0
                clientSocket.soTimeout = 0

                val c2u = Thread({
                    try {
                        val buf = ByteArray(16384)
                        while (true) {
                            val n = clientIn.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                upOut.write(buf, 0, n)
                                upOut.flush()
                            }
                        }
                    } catch (_: IOException) {
                    } finally {
                        runCatching { upSock.shutdownOutput() }
                    }
                }, "agy-ws-c2u").apply {
                    isDaemon = true
                    start()
                }

                try {
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = upIn.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            clientOut.write(buf, 0, n)
                            clientOut.flush()
                        }
                    }
                } catch (_: IOException) {
                } finally {
                    runCatching { clientSocket.shutdownOutput() }
                    runCatching { upSock.close() }
                    runCatching { c2u.join(2_000) }
                }
            } catch (_: IOException) {
            }
        }
    }

    private fun readLineAscii(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.deleteCharAt(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }

    private fun extractConversationId(bodyBytes: ByteArray): String? {
        if (bodyBytes.isEmpty()) return null
        val text = if (bodyBytes[0] == 0.toByte() && bodyBytes.size >= 5) {
            runCatching { GrpcWebFrameCodec.extractFirstRequestJson(bodyBytes) }
                .getOrElse { bodyBytes.toString(Charsets.ISO_8859_1) }
        } else {
            bodyBytes.toString(Charsets.UTF_8)
        }
        val m = Regex("\"conversationId\"\\s*:\\s*\"([^\"]+)\"").find(text)
            ?: Regex("\"cascadeId\"\\s*:\\s*\"([^\"]+)\"").find(text)
            ?: Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE).find(text)
        return m?.groupValues?.lastOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * Serves cached Frame 0 of `StreamAgentStateUpdates` and holds the chunked stream open
     * so Jetski's `tda()` consumer never wipes state on EOF; closes gracefully if WebView
     * aborts or Hub reconnects (`connectionEpoch` advances).
     */
    private fun tryServeOfflineAgentStateStream(
        clientSocket: Socket,
        clientIn: InputStream,
        out: BufferedOutputStream,
        cid: String?
    ): Boolean {
        if (cid.isNullOrBlank()) return false
        val cache = conversationCache ?: return false
        val cached = cache.loadOpenedChatFile(cid, "agent_state")
        if (cached == null) {
            cache.markChatPendingSync(cid)
            runCatching { onUncachedOfflineChat?.invoke(cid) }
            return false
        }
        val (file, contentType) = cached
        cache.touchChatAccessed(cid)
        val headerText = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Expose-Headers: *\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headerText.toByteArray(Charsets.US_ASCII))
        file.inputStream().use { fin ->
            val buf = ByteArray(16384)
            while (true) {
                val n = fin.read(buf)
                if (n <= 0) break
                out.write("${n.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                out.write(buf, 0, n)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
            }
        }
        out.flush()

        holdOfflineStreamUntilReconnect(clientSocket, clientIn, out)
        return true
    }

    private fun tryServeOfflineSnapshotStream(
        clientSocket: Socket,
        clientIn: InputStream,
        out: BufferedOutputStream,
        snapshotKey: String
    ): Boolean {
        val cache = conversationCache ?: return false
        val cached = cache.loadRawStreamSnapshot(snapshotKey) ?: return false
        val (bytes, contentType) = cached
        val headerText = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Expose-Headers: *\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headerText.toByteArray(Charsets.US_ASCII))
        var off = 0
        while (off < bytes.size) {
            val n = minOf(16384, bytes.size - off)
            out.write("${n.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
            out.write(bytes, off, n)
            out.write("\r\n".toByteArray(Charsets.US_ASCII))
            off += n
        }
        out.flush()
        holdOfflineStreamUntilReconnect(clientSocket, clientIn, out)
        return true
    }

    private fun holdOfflineStreamUntilReconnect(
        clientSocket: Socket,
        clientIn: InputStream,
        out: BufferedOutputStream
    ) {
        val startEpoch = connectionManager.connectionEpoch.value
        runCatching { clientSocket.soTimeout = 400 }
        while (!closed.get() && !clientSocket.isClosed) {
            if (connectionManager.connectionEpoch.value != startEpoch &&
                connectionManager.isDesktopReachable.value
            ) {
                break
            }
            try {
                val r = clientIn.read()
                if (r < 0) break
            } catch (_: SocketTimeoutException) {
                // Keep idle offline stream alive until WebView aborts or laptop reconnects
            } catch (_: IOException) {
                break
            }
        }
        runCatching {
            out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
        }
    }

    private fun extractBackendId(bodyBytes: ByteArray): Int {
        if (bodyBytes.isEmpty()) return 0
        val txt = String(bodyBytes, Charsets.UTF_8)
        if (Regex("\"backend\"\\s*:\\s*2\\b").containsMatchIn(txt)) return 2
        if (bodyBytes.size >= 7 && bodyBytes[5] == 0x08.toByte() && bodyBytes[6] == 0x02.toByte()) return 2
        return 0
    }

    /**
     * Collects initial multi-frame summary/project bursts (up to 4 MB) while keeping the
     * live stream open, flushing to `saveRawStreamSnapshot` after burst settling or close.
     */
    private class SnapshotDiskTee(
        private val cache: ConversationCacheStore,
        private val snapshotKey: String,
        private val contentType: String
    ) {
        private val capBytes = 4 * 1024 * 1024
        private val buf = ByteArrayOutputStream()
        private var firstByteMs = 0L
        private var lastFlushSize = 0
        private var overflow = false

        fun onBytes(b: ByteArray, off: Int, len: Int) {
            if (overflow || len <= 0) return
            if (buf.size() + len > capBytes) {
                overflow = true
                return
            }
            if (firstByteMs == 0L) firstByteMs = System.currentTimeMillis()
            buf.write(b, off, len)
            if ((System.currentTimeMillis() - firstByteMs) >= 450L && buf.size() > lastFlushSize) {
                flushToDisk()
            }
        }

        private fun flushToDisk() {
            if (buf.size() <= 5) return
            lastFlushSize = buf.size()
            runCatching { cache.saveRawStreamSnapshot(snapshotKey, buf.toByteArray(), contentType) }
        }

        fun close() {
            if (!overflow && buf.size() > lastFlushSize) {
                flushToDisk()
            }
        }
    }

    /**
     * Memory-safe streaming tee for Frame 0 of live `StreamAgentStateUpdates`.
     * Streams the 5-byte frame header + payload directly into a `.tmp` file as chunks flush,
     * committing to `<cid>_agent_state.bin` as soon as Frame 0 completes cleanly.
     */
    private class Frame0DiskTee(
        private val cache: ConversationCacheStore,
        private val cascadeId: String,
        private val contentType: String
    ) {
        private val hdr = ByteArray(5)
        private var hdrRead = 0
        private var payloadLen = -1
        private var payloadWritten = 0
        private var fos: FileOutputStream? = null
        private var finished = false
        private var failed = false
        private val isConnectStream = contentType.contains("connect+", ignoreCase = true)

        fun onBytes(b: ByteArray, off: Int, len: Int) {
            if (finished || failed || len <= 0) return
            var idx = off
            val end = off + len
            if (hdrRead < 5) {
                val need = minOf(5 - hdrRead, end - idx)
                System.arraycopy(b, idx, hdr, hdrRead, need)
                hdrRead += need
                idx += need
                if (hdrRead == 5) {
                    val flags = hdr[0].toInt() and 0xFF
                    val parsedLen = ((hdr[1].toInt() and 0xFF) shl 24) or
                        ((hdr[2].toInt() and 0xFF) shl 16) or
                        ((hdr[3].toInt() and 0xFF) shl 8) or
                        (hdr[4].toInt() and 0xFF)
                    val isTrailer = if (isConnectStream) (flags and 0x02) != 0 else (flags and 0x80) != 0
                    val isCompressed = (flags and 0x01) != 0
                    if (isTrailer || isCompressed || parsedLen <= 20 || parsedLen > 24 * 1024 * 1024) {
                        failed = true
                        return
                    }
                    payloadLen = parsedLen
                    val opened = runCatching {
                        val (tmpFile, _, _) = cache.getOpenedChatFiles(cascadeId, "agent_state")
                        FileOutputStream(tmpFile, false).also { it.write(hdr) }
                    }.getOrNull()
                    if (opened == null) {
                        failed = true
                        return
                    }
                    fos = opened
                }
            }
            if (idx < end && payloadLen > 0 && fos != null) {
                val remaining = payloadLen - payloadWritten
                val take = minOf(remaining, end - idx)
                if (take > 0) {
                    runCatching { fos?.write(b, idx, take) }.onFailure { failed = true; close(); return }
                    payloadWritten += take
                }
                if (payloadWritten >= payloadLen) {
                    commitAndFinish()
                }
            }
        }

        private fun commitAndFinish() {
            if (finished) return
            finished = true
            runCatching { fos?.flush() }
            runCatching { fos?.close() }
            fos = null
            cache.commitOpenedChatTemp(cascadeId, "agent_state", contentType)
            val summaryMeta = cache.getRecentSummaryCandidates(0).firstOrNull { it.cascadeId == cascadeId }
            val isRunning = summaryMeta?.status?.let {
                it.contains("RUNNING", ignoreCase = true) || it.contains("GENERATING", ignoreCase = true)
            } == true
            cache.markChatAgentStateCached(
                cascadeId = cascadeId,
                lastModifiedTime = if (isRunning) "" else summaryMeta?.lastModifiedTime.orEmpty(),
                stepCount = summaryMeta?.stepCount ?: 0,
                status = summaryMeta?.status.orEmpty(),
                byteSize = 5L + payloadLen
            )
        }

        fun close() {
            if (!finished) {
                runCatching { fos?.close() }
                fos = null
                if (!failed && payloadLen > 0 && payloadWritten >= payloadLen) {
                    commitAndFinish()
                }
            }
        }
    }

    private fun readExact(input: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) throw EOFException("Unexpected EOF reading request body")
            off += n
        }
        return buf
    }
}
