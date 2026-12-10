package dev.agentic.core.network.hub

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class SyncFileMetadata(
    val relativePath: String,
    val lastModifiedMs: Long,
    val sizeBytes: Long
)

data class BidirectionalSyncPlan(
    val pushToSaf: List<String>,
    val pullToLocal: List<String>,
    val skippedCount: Int
)

data class SafSyncResult(
    val pushedFiles: Int,
    val pulledFiles: Int,
    val skippedFiles: Int
)

/**
 * Two-way background/on-demand SAF synchronization between an external Android
 * document tree (`ACTION_OPEN_DOCUMENT_TREE`) and a local workspace folder.
 */
object WorkspaceSafSyncManager {

    private val IGNORED_DIRS = setOf(".git", "node_modules", ".gradle", "build", ".cxx", "__pycache__")
    private const val TIMESTAMP_TOLERANCE_MS = 2_000L

    fun computeBidirectionalSyncPlan(
        localFiles: Map<String, SyncFileMetadata>,
        remoteFiles: Map<String, SyncFileMetadata>
    ): BidirectionalSyncPlan {
        val pushToSaf = mutableListOf<String>()
        val pullToLocal = mutableListOf<String>()
        var skipped = 0

        val allPaths = (localFiles.keys + remoteFiles.keys).sorted()
        for (path in allPaths) {
            val local = localFiles[path]
            val remote = remoteFiles[path]
            when {
                local != null && remote == null -> pushToSaf.add(path)
                local == null && remote != null -> pullToLocal.add(path)
                local != null && remote != null -> {
                    val diff = local.lastModifiedMs - remote.lastModifiedMs
                    when {
                        diff > TIMESTAMP_TOLERANCE_MS -> pushToSaf.add(path)
                        diff < -TIMESTAMP_TOLERANCE_MS -> pullToLocal.add(path)
                        local.sizeBytes != remote.sizeBytes -> pushToSaf.add(path)
                        else -> skipped++
                    }
                }
            }
        }
        return BidirectionalSyncPlan(
            pushToSaf = pushToSaf,
            pullToLocal = pullToLocal,
            skippedCount = skipped
        )
    }

    private data class RemoteDoc(
        val relativePath: String,
        val uri: Uri,
        val lastModifiedMs: Long,
        val sizeBytes: Long
    )

    private fun scanRemoteTree(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        prefix: String,
        outDocs: MutableMap<String, RemoteDoc>,
        outDirs: MutableMap<String, Uri>
    ) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (cursor.moveToNext()) {
                val docId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) else continue
                if (name in IGNORED_DIRS) continue
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    outDirs[rel] = docUri
                    scanRemoteTree(context, treeUri, docId, rel, outDocs, outDirs)
                } else {
                    val mod = if (modIdx >= 0) cursor.getLong(modIdx) else 0L
                    val sz = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    outDocs[rel] = RemoteDoc(rel, docUri, mod, sz)
                }
            }
        }
    }

    private fun ensureRemoteDir(
        context: Context,
        treeUri: Uri,
        relDir: String,
        dirCache: MutableMap<String, Uri>
    ): Uri? {
        if (relDir.isEmpty()) {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            return DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        }
        dirCache[relDir]?.let { return it }
        val parentRel = relDir.substringBeforeLast('/', "")
        val name = relDir.substringAfterLast('/')
        val parentUri = ensureRemoteDir(context, treeUri, parentRel, dirCache) ?: return null
        val created = DocumentsContract.createDocument(
            context.contentResolver,
            parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            name
        ) ?: return null
        dirCache[relDir] = created
        return created
    }

    fun syncBidirectional(
        context: Context,
        localWorkspaceDir: File,
        treeUri: Uri
    ): SafSyncResult {
        localWorkspaceDir.mkdirs()
        val localFiles = mutableMapOf<String, SyncFileMetadata>()
        localWorkspaceDir.walkTopDown()
            .onEnter { dir -> dir.name !in IGNORED_DIRS }
            .filter { it.isFile }
            .forEach { file ->
                val rel = file.relativeTo(localWorkspaceDir).invariantSeparatorsPath
                localFiles[rel] = SyncFileMetadata(rel, file.lastModified(), file.length())
            }

        val remoteDocs = mutableMapOf<String, RemoteDoc>()
        val remoteDirs = mutableMapOf<String, Uri>()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        scanRemoteTree(context, treeUri, rootDocId, "", remoteDocs, remoteDirs)

        val remoteMeta = remoteDocs.mapValues { (k, v) ->
            SyncFileMetadata(k, v.lastModifiedMs, v.sizeBytes)
        }
        val plan = computeBidirectionalSyncPlan(localFiles, remoteMeta)

        var pushed = 0
        for (rel in plan.pushToSaf) {
            val srcFile = File(localWorkspaceDir, rel)
            val existingUri = remoteDocs[rel]?.uri
            val targetUri = existingUri ?: run {
                val parentRel = rel.substringBeforeLast('/', "")
                val name = rel.substringAfterLast('/')
                val parentUri = ensureRemoteDir(context, treeUri, parentRel, remoteDirs) ?: return@run null
                DocumentsContract.createDocument(
                    context.contentResolver,
                    parentUri,
                    "application/octet-stream",
                    name
                )
            }
            if (targetUri == null) continue
            context.contentResolver.openOutputStream(targetUri, "wt")?.use { out ->
                FileInputStream(srcFile).use { input -> input.copyTo(out) }
            }
            pushed++
        }

        var pulled = 0
        for (rel in plan.pullToLocal) {
            val remote = remoteDocs[rel] ?: continue
            val destFile = File(localWorkspaceDir, rel)
            destFile.parentFile?.mkdirs()
            context.contentResolver.openInputStream(remote.uri)?.use { input ->
                FileOutputStream(destFile).use { out -> input.copyTo(out) }
            }
            if (remote.lastModifiedMs > 0L) {
                destFile.setLastModified(remote.lastModifiedMs)
            }
            pulled++
        }

        return SafSyncResult(
            pushedFiles = pushed,
            pulledFiles = pulled,
            skippedFiles = plan.skippedCount
        )
    }
}
