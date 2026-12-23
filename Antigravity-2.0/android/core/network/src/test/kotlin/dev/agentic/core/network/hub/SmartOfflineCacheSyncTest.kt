package dev.agentic.core.network.hub

import dev.agentic.core.network.jetski.GrpcWebFrameCodec
import dev.agentic.core.network.jetski.GrpcWebHttpRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SmartOfflineCacheSyncTest {

    @Test
    fun `planDirtyTargets prioritizes pending offline chats and skips unchanged top-30 chats`() {
        val dir = Files.createTempDirectory("smart-cache-test").toFile()
        try {
            val cache = ConversationCacheStore(File(dir, "zero_project_cache.json"))
            val connMgr = RemoteHubConnectionManager()
            val sync = SmartOfflineCacheSync(connMgr, cache)

            val cidUnchanged = "11111111-1111-1111-1111-111111111111"
            val cidUpdated = "22222222-2222-2222-2222-222222222222"
            val cidPendingOld = "99999999-9999-9999-9999-999999999999"

            // Write cached agent_state + manifest for cidUnchanged & cidUpdated
            cache.saveOpenedChatBytes(cidUnchanged, "agent_state", "cached-1".toByteArray(), "application/grpc-web+json")
            cache.markChatAgentStateCached(
                cascadeId = cidUnchanged,
                lastModifiedTime = "2026-12-13T20:00:00Z",
                stepCount = 12,
                status = "CASCADE_RUN_STATUS_IDLE",
                byteSize = 8L
            )
            cache.saveOpenedChatBytes(cidUpdated, "agent_state", "cached-old".toByteArray(), "application/grpc-web+json")
            cache.markChatAgentStateCached(
                cascadeId = cidUpdated,
                lastModifiedTime = "2026-12-13T18:00:00Z",
                stepCount = 5,
                status = "CASCADE_RUN_STATUS_IDLE",
                byteSize = 10L
            )

            // Offline tap queued an older uncached chat (#35)
            assertTrue(cache.markChatPendingSync(cidPendingOld))

            val candidates = (1..35).map { idx ->
                val cid = when (idx) {
                    1 -> cidUnchanged
                    2 -> cidUpdated
                    35 -> cidPendingOld
                    else -> "%08x-0000-0000-0000-000000000000".format(idx)
                }
                val modTime = when (idx) {
                    1 -> "2026-12-13T20:00:00Z" // unchanged
                    2 -> "2026-12-13T21:10:00Z" // newer on PC
                    else -> "2026-12-12T%02d:00:00Z".format(23 - (idx % 23))
                }
                val steps = when (idx) {
                    1 -> 12
                    2 -> 9
                    else -> idx
                }
                ConversationCacheStore.DesktopChatSummaryMeta(
                    cascadeId = cid,
                    summary = "Chat $idx",
                    projectId = "proj-1",
                    lastModifiedTime = modTime,
                    stepCount = steps,
                    status = "CASCADE_RUN_STATUS_IDLE"
                )
            }

            val (targets, skipped) = sync.planDirtyTargets(candidates, cache.getPendingSyncIds(), maxRecent = 30)
            assertEquals(1, skipped)
            // Pending old chat (#35) MUST be scheduled FIRST before Top-30 chats
            assertEquals(cidPendingOld, targets.first().cascadeId)
            // cidUnchanged skipped, cidUpdated included
            assertFalse(targets.any { it.cascadeId == cidUnchanged })
            assertTrue(targets.any { it.cascadeId == cidUpdated })
            // Chats 31..34 not in pending and beyond top-30 should not be eagerly queued
            assertFalse(targets.any { it.cascadeId == "%08x-0000-0000-0000-000000000000".format(34) })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `ConversationCacheStore outbox, prune LRU, and delete cleanup work across reloads`() {
        val dir = Files.createTempDirectory("outbox-prune-test").toFile()
        try {
            val cacheFile = File(dir, "zero_project_cache.json")
            val cache1 = ConversationCacheStore(cacheFile)

            val queued = cache1.enqueueOutboxMessage("cid-1", "Run gradle tests", """{"b64":"e30=","ct":"application/json"}""")
            assertEquals(1, cache1.getOutboxMessages().size)
            assertEquals("Run gradle tests", cache1.getOutboxMessages().first().previewText)

            // Reload fresh instance from disk
            val cache2 = ConversationCacheStore(cacheFile)
            assertEquals(1, cache2.getOutboxMessages().size)
            assertTrue(cache2.removeOutboxMessage(queued.id))
            assertTrue(cache2.getOutboxMessages().isEmpty())

            // LRU eviction keeps protected top IDs and deletes unprotected oldest when above cap
            cache2.saveOpenedChatBytes("old-unpinned", "agent_state", ByteArray(4096) { 1 }, "application/grpc-web+json")
            cache2.markChatAgentStateCached("old-unpinned", "2026-12-01T00:00:00Z", 2, "CASCADE_RUN_STATUS_IDLE", 4096)
            cache2.saveOpenedChatBytes("protected-top", "agent_state", ByteArray(4096) { 2 }, "application/grpc-web+json")
            cache2.markChatAgentStateCached("protected-top", "2026-12-13T00:00:00Z", 2, "CASCADE_RUN_STATUS_IDLE", 4096)

            cache2.pruneUnpinnedCacheIfNeeded(protectedIds = setOf("protected-top"), maxBytes = 5000L)
            assertFalse(cache2.hasOpenedChatAgentState("old-unpinned"))
            assertTrue(cache2.hasOpenedChatAgentState("protected-top"))

            // Deleting chat cleans opened_chat_cache files & outbox entries
            cache2.enqueueOutboxMessage("protected-top", "Followup", "{}")
            cache2.markDeleted("protected-top")
            assertFalse(cache2.hasOpenedChatAgentState("protected-top"))
            assertTrue(cache2.getOutboxMessages().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `RemoteHubProxyHandler serves offline boot and summaries cache when activeConfig is null`() = runBlocking {
        val dir = Files.createTempDirectory("offline-relay-test").toFile()
        try {
            val cache = ConversationCacheStore(File(dir, "zero_project_cache.json"))
            val summaryPayload = """{"updates":{"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa":{"summary":"Offline Test","stepCount":3,"lastModifiedTime":"2026-12-13T21:00:00Z","status":"CASCADE_RUN_STATUS_IDLE"}}}"""
            val framedSummaries = GrpcWebFrameCodec.encodeServerStreamResponse(listOf(summaryPayload))
            cache.saveRawStreamSnapshot("desktop_summaries_b0", framedSummaries, GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON)

            val userStatusPayload = GrpcWebFrameCodec.encodeUnaryResponse("""{"userStatus":{"name":"Ayush"}}""")
            cache.saveRawStreamSnapshot("desktop_unary_GetUserStatus_b0", userStatusPayload, GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON)

            val proxy = RemoteHubProxyHandler(RemoteHubConnectionManager(), cache).apply {
                preferUnfilteredDesktopSync = true
            }

            // Hub not connected (activeConfig == null) -> must serve cached summaries & userStatus instead of UNAVAILABLE
            val sumResp = proxy.relayRequest(
                GrpcWebHttpRequest(
                    path = "/exa.language_server_pb.LanguageServerService/JetboxSubscribeToSummaries",
                    method = "POST",
                    body = """{}""".toByteArray()
                )
            )
            assertEquals(200, sumResp.statusCode)
            assertTrue(sumResp.body.toString(Charsets.UTF_8).contains("Offline Test"))

            val userResp = proxy.relayRequest(
                GrpcWebHttpRequest(
                    path = "/exa.language_server_pb.LanguageServerService/GetUserStatus",
                    method = "POST",
                    body = """{}""".toByteArray()
                )
            )
            assertEquals(200, userResp.statusCode)
            assertTrue(userResp.body.toString(Charsets.UTF_8).contains("Ayush"))

            // Global JetboxSubscribeToState ({}), GetLocalUserInfo, & RecordAnalyticsEvent work offline cleanly
            val jetboxStatePayload = GrpcWebFrameCodec.encodeServerStreamResponse(listOf("""{"appState":{"theme":"DARK"}}"""))
            cache.saveRawStreamSnapshot("desktop_jetbox_state_b0", jetboxStatePayload, GrpcWebFrameCodec.CONTENT_TYPE_GRPC_WEB_JSON)
            val stateResp = proxy.relayRequest(
                GrpcWebHttpRequest(
                    path = "/exa.language_server_pb.LanguageServerService/JetboxSubscribeToState",
                    method = "POST",
                    body = """{}""".toByteArray()
                )
            )
            assertEquals(200, stateResp.statusCode)
            assertTrue(stateResp.body.toString(Charsets.UTF_8).contains("DARK"))

            val telemetryResp = proxy.relayRequest(
                GrpcWebHttpRequest(
                    path = "/exa.language_server_pb.LanguageServerService/RecordAnalyticsEvent",
                    method = "POST",
                    body = """{}""".toByteArray()
                )
            )
            assertEquals(200, telemetryResp.statusCode)

            // Opening uncached chat offline via GetCascadeTrajectory must record pending sync ID & invoke callback
            val requestedCids = mutableListOf<String>()
            proxy.onUncachedOfflineChat = { requestedCids.add(it) }
            val missingCid = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
            proxy.relayRequest(
                GrpcWebHttpRequest(
                    path = "/exa.language_server_pb.LanguageServerService/GetCascadeTrajectory",
                    method = "POST",
                    body = """{"cascadeId":"$missingCid"}""".toByteArray()
                )
            )
            assertTrue(cache.getPendingSyncIds().contains(missingCid))
            assertNotNull(requestedCids.firstOrNull { it == missingCid })
        } finally {
            dir.deleteRecursively()
        }
    }
}
