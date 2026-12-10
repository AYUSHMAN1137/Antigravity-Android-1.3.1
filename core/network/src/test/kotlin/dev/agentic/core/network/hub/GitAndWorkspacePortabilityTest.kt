package dev.agentic.core.network.hub

import dev.agentic.core.data.InMemoryConversationRepository
import dev.agentic.core.data.InMemoryProjectRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GitAndWorkspacePortabilityTest {

    @Test
    fun `parseGitStatusPorcelain extracts statuses and renamed targets`() {
        val raw = """
             M src/Main.kt
            A  README.md
            ?? scratch/temp.txt
            R  old/Name.kt -> new/Name.kt
        """.trimIndent()
        val parsed = GitWorkspaceManager.parseGitStatusPorcelain(raw)
        assertEquals(4, parsed.size)
        assertEquals("M" to "src/Main.kt", parsed[0].status to parsed[0].path)
        assertEquals("A" to "README.md", parsed[1].status to parsed[1].path)
        assertEquals("??" to "scratch/temp.txt", parsed[2].status to parsed[2].path)
        assertEquals("R" to "new/Name.kt", parsed[3].status to parsed[3].path)
    }

    @Test
    fun `buildAuthenticatedCloneUrl injects PAT only on bare HTTPS URLs`() {
        assertEquals(
            "https://x-access-token:ghp_123@github.com/org/repo.git",
            GitWorkspaceManager.buildAuthenticatedCloneUrl("https://github.com/org/repo.git", "ghp_123")
        )
        assertEquals(
            "git@github.com:org/repo.git",
            GitWorkspaceManager.buildAuthenticatedCloneUrl("git@github.com:org/repo.git", "ghp_123")
        )
        assertEquals("repo", GitWorkspaceManager.inferProjectDirName("https://github.com/org/repo.git"))
    }

    @Test
    fun `exportWorkspaceArchive and importWorkspaceArchive roundtrip and block Zip-Slip`() {
        val tempRoot = Files.createTempDirectory("agproj-test-").toFile()
        try {
            val srcDir = File(tempRoot, "src_ws").apply { mkdirs() }
            File(srcDir, "hello.txt").writeText("world")
            File(srcDir, "sub/nested.kt").apply {
                parentFile?.mkdirs()
                writeText("fun ok() = 1")
            }
            File(srcDir, "node_modules/ignored.js").apply {
                parentFile?.mkdirs()
                writeText("ignored")
            }

            val archive = File(tempRoot, "bundle.agproj")
            val exported = GitWorkspaceManager.exportWorkspaceArchive(srcDir, archive)
            assertEquals(2, exported.fileCount)
            assertTrue(archive.exists() && archive.length() > 0L)

            val destDir = File(tempRoot, "dest_ws")
            val imported = GitWorkspaceManager.importWorkspaceArchive(archive, destDir)
            assertEquals(2, imported.fileCount)
            assertEquals("world", File(destDir, "hello.txt").readText())
            assertEquals("fun ok() = 1", File(destDir, "sub/nested.kt").readText())
            assertFalse(File(destDir, "node_modules/ignored.js").exists())

            val malicious = File(tempRoot, "evil.agproj")
            ZipOutputStream(malicious.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("../../outside.txt"))
                zos.write("pwn".toByteArray())
                zos.closeEntry()
            }
            try {
                GitWorkspaceManager.importWorkspaceArchive(malicious, destDir)
                fail("Expected SecurityException on Zip-Slip entry")
            } catch (_: SecurityException) {
                // Expected
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `computeBidirectionalSyncPlan detects push pull and unchanged files`() {
        val local = mapOf(
            "only_local.txt" to SyncFileMetadata("only_local.txt", 10_000L, 10L),
            "newer_local.txt" to SyncFileMetadata("newer_local.txt", 20_000L, 12L),
            "newer_remote.txt" to SyncFileMetadata("newer_remote.txt", 10_000L, 12L),
            "same.txt" to SyncFileMetadata("same.txt", 15_000L, 50L)
        )
        val remote = mapOf(
            "only_remote.txt" to SyncFileMetadata("only_remote.txt", 10_000L, 10L),
            "newer_local.txt" to SyncFileMetadata("newer_local.txt", 10_000L, 12L),
            "newer_remote.txt" to SyncFileMetadata("newer_remote.txt", 25_000L, 12L),
            "same.txt" to SyncFileMetadata("same.txt", 15_500L, 50L)
        )
        val plan = WorkspaceSafSyncManager.computeBidirectionalSyncPlan(local, remote)
        assertEquals(listOf("newer_local.txt", "only_local.txt"), plan.pushToSaf)
        assertEquals(listOf("newer_remote.txt", "only_remote.txt"), plan.pullToLocal)
        assertEquals(1, plan.skippedCount)
    }

    @Test
    fun `HubDataSyncManager throttles on low battery or severe thermal status`() {
        val mgr = HubDataSyncManager(
            hubConnectionManager = RemoteHubConnectionManager(),
            projectRepository = InMemoryProjectRepository(),
            conversationRepository = InMemoryConversationRepository()
        )
        assertFalse(mgr.isPowerThrottled())
        mgr.updatePowerAndThermalState(batteryPercent = 80, isCharging = false, thermalStatus = 3)
        assertTrue(mgr.isPowerThrottled())
        mgr.updatePowerAndThermalState(batteryPercent = 80, isCharging = false, thermalStatus = 1)
        assertFalse(mgr.isPowerThrottled())
        mgr.updatePowerAndThermalState(batteryPercent = 10, isCharging = false, thermalStatus = 0)
        assertTrue(mgr.isPowerThrottled())
        mgr.updatePowerAndThermalState(batteryPercent = 10, isCharging = true, thermalStatus = 0)
        assertFalse(mgr.isPowerThrottled())
    }
}
