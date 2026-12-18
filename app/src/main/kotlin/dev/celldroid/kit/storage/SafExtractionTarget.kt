package dev.celldroid.kit.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import dev.celldroid.core.io.ExtractionFileHandle
import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.project.RepackManifest
import java.nio.ByteBuffer
import java.util.Collections

/** Alvo de extração direto em uma árvore de documentos SAF (USB OTG / FAT32 / SD). */
class SafExtractionTarget(
    context: Context,
    treeUri: Uri,
    val rootFolderName: String,
) : ExtractionTarget {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val index = SafDirectoryIndex(appContext)
    private val createdDocs = Collections.synchronizedList(ArrayList<Uri>())
    private val createdDirs = Collections.synchronizedList(ArrayList<Uri>())
    private val base = resolveSafRoot(appContext, treeUri)
    private val rootDir: Uri = if (rootFolderName.isBlank()) base.uri else {
        resolveOrCreateDir(validateRelativeSafPath(rootFolderName), base.uri)
    }

    override val isSharedStorage: Boolean = true
    val destinationDisplayName: String
        get() = rootFolderName.ifBlank { base.name ?: "Pasta SAF" }

    override fun prepare(items: List<Pair<String, Boolean>>, includeManifest: Boolean) {
        for ((rawPath, _) in items) validateRelativeSafPath(rawPath)
        if (includeManifest) validateRelativeSafPath(RepackManifest.FILE_NAME)
    }

    override fun ensureDirectory(relativePath: String) {
        resolveOrCreateDir(validateRelativeSafPath(relativePath), rootDir)
    }

    override fun openFile(relativePath: String, expectedSize: Long): ExtractionFileHandle {
        val norm = validateRelativeSafPath(relativePath)
        val parent = resolveOrCreateDir(norm.substringBeforeLast('/', ""), rootDir)
        val writer = createWriter(parent, norm.substringAfterLast('/'), "application/octet-stream")
        return object : ExtractionFileHandle {
            override fun write(buffer: ByteBuffer): Int {
                val remaining = buffer.remaining()
                writer.writeDirect(buffer)
                return remaining
            }

            override fun close() = writer.close()
        }
    }

    private fun createWriter(parent: Uri, name: String, mime: String): SafDocumentWriter =
        SafDocumentWriter(appContext, index, parent, name, mime).also { createdDocs.add(it.document) }

    override fun writeManifest(json: String) {
        createWriter(rootDir, RepackManifest.FILE_NAME, "application/json").use {
            it.writeDirect(ByteBuffer.wrap(json.toByteArray(Charsets.UTF_8)))
        }
    }

    override fun cleanupPartial() {
        synchronized(createdDocs) {
            createdDocs.forEach { doc -> runCatching { DocumentsContract.deleteDocument(resolver, doc) } }
        }
        synchronized(createdDirs) {
            createdDirs.asReversed().forEach { dir ->
                runCatching {
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(dir, DocumentsContract.getDocumentId(dir))
                    val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val empty = resolver.query(children, columns, null, null, null)?.use { !it.moveToFirst() }
                    if (empty == true) DocumentsContract.deleteDocument(resolver, dir)
                }
            }
        }
    }

    private fun resolveOrCreateDir(path: String, start: Uri): Uri {
        var current = start
        for (segment in path.split('/')) {
            if (segment.isNotEmpty()) current = index.directory(current, segment) { createdDirs.add(it) }
        }
        return current
    }
}
