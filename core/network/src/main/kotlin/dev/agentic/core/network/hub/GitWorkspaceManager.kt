package dev.agentic.core.network.hub

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class GitChangedFile(
    val status: String,
    val path: String
)

data class GitRepoStatus(
    val isGitRepo: Boolean,
    val currentBranch: String,
    val branches: List<String>,
    val changedFiles: List<GitChangedFile>,
    val error: String? = null
)

data class ArchiveResult(
    val fileCount: Int,
    val totalBytes: Long
)

/**
 * Manages Git authentication materialization for PRoot, repository status/branch/commit
 * operations, shallow cloning, and portable `.agproj` workspace archive export/import.
 */
object GitWorkspaceManager {

    private val EXCLUDED_ARCHIVE_DIRS = setOf("node_modules", ".gradle", "build", ".cxx", "__pycache__")

    fun parseGitStatusPorcelain(output: String): List<GitChangedFile> {
        return output.lineSequence()
            .filter { it.length >= 4 }
            .mapNotNull { line ->
                val status = line.substring(0, 2).trim().ifEmpty { "M" }
                val rawPath = line.substring(3).trim()
                val resolvedPath = if (rawPath.contains(" -> ")) rawPath.substringAfter(" -> ").trim() else rawPath
                if (resolvedPath.isEmpty()) null else GitChangedFile(status = status, path = resolvedPath)
            }
            .toList()
    }

    fun buildAuthenticatedCloneUrl(repoUrl: String, pat: String?): String {
        val trimmedUrl = repoUrl.trim()
        val token = pat?.trim().orEmpty()
        if (token.isEmpty()) return trimmedUrl
        if (!trimmedUrl.startsWith("https://", ignoreCase = true)) return trimmedUrl
        val withoutScheme = trimmedUrl.substringAfter("://")
        if (withoutScheme.contains("@")) return trimmedUrl
        return "https://x-access-token:$token@$withoutScheme"
    }

    fun inferProjectDirName(repoUrl: String): String {
        val raw = repoUrl.trim()
            .removeSuffix("/")
            .removeSuffix(".git")
            .substringAfterLast('/')
            .substringAfterLast(':')
        return raw.replace(Regex("[^A-Za-z0-9._-]+"), "_").ifBlank { "cloned_project" }
    }

    /**
     * Materializes KeyStore-backed Git PAT, SSH private key, and user identity into
     * PRoot `/root/` so `git` commands inside PRoot authenticate seamlessly.
     */
    fun materializeGitCredentials(
        rootfsDir: File,
        pat: String?,
        sshPrivateKey: String?,
        gitUserName: String?,
        gitUserEmail: String?
    ) {
        val rootHome = File(rootfsDir, "root").apply { mkdirs() }
        val sshDir = File(rootHome, ".ssh").apply { mkdirs() }
        val keyFile = File(sshDir, "id_antigravity")
        val sshConfig = File(sshDir, "config")
        if (!sshPrivateKey.isNullOrBlank()) {
            keyFile.writeText(sshPrivateKey.trim() + "\n", Charsets.UTF_8)
            runCatching { keyFile.setReadable(false, false); keyFile.setReadable(true, true) }
            runCatching { keyFile.setWritable(false, false); keyFile.setWritable(true, true) }
            sshConfig.writeText(
                "Host *\n  IdentityFile /root/.ssh/id_antigravity\n  StrictHostKeyChecking accept-new\n  IdentitiesOnly yes\n",
                Charsets.UTF_8
            )
        } else {
            runCatching { if (keyFile.exists()) keyFile.delete() }
            runCatching { if (sshConfig.exists()) sshConfig.delete() }
        }

        val askPassFile = File(rootHome, ".antigravity-git-askpass.sh")
        if (!pat.isNullOrBlank()) {
            val escapedPat = pat.trim().replace("'", "'\"'\"'")
            askPassFile.writeText(
                "#!/bin/sh\ncase \"\$1\" in\n  *Username*) echo \"x-access-token\" ;;\n  *) echo '$escapedPat' ;;\nesac\n",
                Charsets.UTF_8
            )
            runCatching { askPassFile.setExecutable(true, true) }
        } else {
            runCatching { if (askPassFile.exists()) askPassFile.delete() }
        }

        val gitConfig = File(rootHome, ".gitconfig")
        val existing = if (gitConfig.exists()) gitConfig.readText(Charsets.UTF_8) else ""
        val withoutManagedBlocks = existing
            .replace(Regex("(?ms)^\\[user]\\R(?:[ \\t]+.*\\R?)*"), "")
            .replace(Regex("(?ms)^\\[core]\\R(?:[ \\t]+askPass\\s*=.*\\R?)*"), "")
            .trim()
        val sb = StringBuilder(withoutManagedBlocks)
        if (!pat.isNullOrBlank()) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("[core]\n  askPass = /root/.antigravity-git-askpass.sh\n")
        }
        if (!gitUserName.isNullOrBlank() || !gitUserEmail.isNullOrBlank()) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("[user]\n")
            if (!gitUserName.isNullOrBlank()) sb.append("  name = ${gitUserName.trim()}\n")
            if (!gitUserEmail.isNullOrBlank()) sb.append("  email = ${gitUserEmail.trim()}\n")
        }
        if (sb.isNotEmpty()) {
            gitConfig.writeText(sb.toString().trimEnd() + "\n", Charsets.UTF_8)
        } else if (gitConfig.exists()) {
            gitConfig.writeText("", Charsets.UTF_8)
        }
    }

    fun listWorkspaces(workspaceRoot: File): List<File> {
        if (!workspaceRoot.exists() || !workspaceRoot.isDirectory) return emptyList()
        return workspaceRoot.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()
    }

    private fun runGit(repoDir: File, vararg args: String, extraEnv: Map<String, String> = emptyMap()): Pair<Int, String> {
        return try {
            val pb = ProcessBuilder(listOf("git") + args.toList())
                .directory(repoDir)
                .redirectErrorStream(true)
            pb.environment()["GIT_TERMINAL_PROMPT"] = "0"
            pb.environment().putAll(extraEnv)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            code to out
        } catch (e: Exception) {
            -1 to (e.message ?: "git unavailable")
        }
    }

    fun getGitStatus(repoDir: File): GitRepoStatus {
        val gitDir = File(repoDir, ".git")
        if (!gitDir.exists()) {
            return GitRepoStatus(
                isGitRepo = false,
                currentBranch = "",
                branches = emptyList(),
                changedFiles = emptyList(),
                error = "Not a Git repository"
            )
        }
        val (brCode, brOut) = runGit(repoDir, "rev-parse", "--abbrev-ref", "HEAD")
        val currentBranch = if (brCode == 0) {
            brOut.trim().ifEmpty { "main" }
        } else {
            val headFile = File(gitDir, "HEAD")
            if (headFile.exists()) headFile.readText().trim().substringAfterLast('/') else "main"
        }

        val (listCode, listOut) = runGit(repoDir, "branch", "--format=%(refname:short)")
        val branches = if (listCode == 0) {
            listOut.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        } else {
            val headsDir = File(gitDir, "refs/heads")
            headsDir.walkTopDown()
                .filter { it.isFile }
                .map { it.relativeTo(headsDir).invariantSeparatorsPath }
                .toList()
                .ifEmpty { listOf(currentBranch) }
        }

        val (stCode, stOut) = runGit(repoDir, "status", "--porcelain")
        val changed = if (stCode == 0) parseGitStatusPorcelain(stOut) else emptyList()
        return GitRepoStatus(
            isGitRepo = true,
            currentBranch = currentBranch,
            branches = branches.ifEmpty { listOf(currentBranch) },
            changedFiles = changed,
            error = if (stCode != 0 && brCode != 0) "git CLI not available in host PATH; showing local .git refs" else null
        )
    }

    fun checkoutBranch(repoDir: File, branch: String): Result<String> {
        val target = branch.trim()
        if (target.isEmpty()) return Result.failure(IllegalArgumentException("Branch name is required"))
        val (code, out) = runGit(repoDir, "checkout", target)
        return if (code == 0) {
            Result.success(out.ifBlank { "Switched to $target" })
        } else {
            Result.failure(IllegalStateException(out.ifBlank { "Failed to checkout $target" }))
        }
    }

    fun stageAndCommit(
        repoDir: File,
        message: String,
        authorName: String? = null,
        authorEmail: String? = null
    ): Result<String> {
        val msg = message.trim()
        if (msg.isEmpty()) return Result.failure(IllegalArgumentException("Commit message cannot be empty"))
        val (addCode, addOut) = runGit(repoDir, "add", "-A")
        if (addCode != 0) {
            return Result.failure(IllegalStateException(addOut.ifBlank { "git add failed" }))
        }
        val args = mutableListOf<String>()
        if (!authorName.isNullOrBlank()) {
            args.add("-c")
            args.add("user.name=${authorName.trim()}")
        }
        if (!authorEmail.isNullOrBlank()) {
            args.add("-c")
            args.add("user.email=${authorEmail.trim()}")
        }
        args.addAll(listOf("commit", "-m", msg))
        val (commitCode, commitOut) = runGit(repoDir, *args.toTypedArray())
        return if (commitCode == 0) {
            Result.success(commitOut.trim().ifBlank { "Committed changes" })
        } else {
            Result.failure(IllegalStateException(commitOut.trim().ifBlank { "git commit failed" }))
        }
    }

    fun shallowClone(
        repoUrl: String,
        targetRoot: File,
        pat: String? = null
    ): Result<File> {
        val trimmed = repoUrl.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("Repository URL is required"))
        targetRoot.mkdirs()
        val projectName = inferProjectDirName(trimmed)
        val destDir = File(File(targetRoot, projectName), "main")
        if (destDir.exists() && destDir.listFiles()?.isNotEmpty() == true) {
            return Result.failure(IllegalStateException("Workspace '$projectName/main' already exists"))
        }
        destDir.parentFile?.mkdirs()
        val authUrl = buildAuthenticatedCloneUrl(trimmed, pat)
        val (code, out) = runGit(targetRoot, "clone", "--depth", "1", authUrl, destDir.absolutePath)
        return if (code == 0) {
            Result.success(destDir)
        } else {
            val sanitizedOut = if (!pat.isNullOrBlank()) out.replace(pat, "***") else out
            Result.failure(IllegalStateException(sanitizedOut.trim().ifBlank { "git clone failed" }))
        }
    }

    fun exportWorkspaceArchive(workspaceDir: File, outputFile: File): ArchiveResult {
        require(workspaceDir.exists() && workspaceDir.isDirectory) {
            "Workspace directory does not exist: ${workspaceDir.absolutePath}"
        }
        outputFile.parentFile?.mkdirs()
        var count = 0
        var totalBytes = 0L
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile))).use { zos ->
            workspaceDir.walkTopDown()
                .onEnter { dir -> dir.name !in EXCLUDED_ARCHIVE_DIRS }
                .filter { it.isFile }
                .forEach { file ->
                    val rel = file.relativeTo(workspaceDir).invariantSeparatorsPath
                    val entry = ZipEntry(rel)
                    zos.putNextEntry(entry)
                    BufferedInputStream(FileInputStream(file)).use { input ->
                        totalBytes += input.copyTo(zos)
                    }
                    zos.closeEntry()
                    count++
                }
        }
        return ArchiveResult(fileCount = count, totalBytes = totalBytes)
    }

    fun importWorkspaceArchive(archiveFile: File, targetDir: File): ArchiveResult {
        require(archiveFile.exists() && archiveFile.isFile) {
            "Archive file does not exist: ${archiveFile.absolutePath}"
        }
        targetDir.mkdirs()
        val canonicalRoot = targetDir.canonicalPath + File.separator
        var count = 0
        var totalBytes = 0L
        ZipInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(targetDir, entry.name)
                val canonicalOut = outFile.canonicalPath
                if (!canonicalOut.startsWith(canonicalRoot) && canonicalOut != targetDir.canonicalPath) {
                    throw SecurityException("Blocked Zip-Slip entry: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile)).use { output ->
                        totalBytes += zis.copyTo(output)
                    }
                    count++
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return ArchiveResult(fileCount = count, totalBytes = totalBytes)
    }
}
