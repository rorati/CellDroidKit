package dev.celldroid.kit.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.util.concurrent.ConcurrentHashMap
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.core.io.CompositeByteSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.PkgPathTraversalException
import java.io.ByteArrayOutputStream
import java.io.IOException

enum class SafSplitStyle {
    PKG_666XX,
    ISO_DOT_INDEX,
}

internal fun resolveSafRoot(context: Context, treeUri: Uri): DocumentFile =
    DocumentFile.fromTreeUri(context.applicationContext, treeUri)
        ?: throw IOException("Pasta SAF inválida ou sem permissão persistida.")

fun resolveOrCreateSafSubdir(
    context: Context,
    treeUri: Uri,
    relativeSubfolder: String,
): DocumentFile {
    val root = resolveSafRoot(context, treeUri)
    val clean = relativeSubfolder.replace('\\', '/').trim('/')
    if (clean.isEmpty()) return root
    var current = root
    for (segment in clean.split('/')) {
        if (segment.isEmpty()) continue
        if (segment == "." || segment == "..") {
            throw PkgPathTraversalException("Subpasta SAF inválida: $relativeSubfolder")
        }
        val existing = current.findFile(segment)
        current = if (existing != null) {
            if (!existing.isDirectory) {
                throw IOException("O caminho '$segment' conflita com um arquivo existente no SAF.")
            }
            existing
        } else {
            current.createDirectory(segment)
                ?: throw IOException("Não foi possível criar a pasta '$segment' no SAF.")
        }
    }
    return current
}

fun writeSafTextFile(
    context: Context,
    parentDir: DocumentFile,
    fileName: String,
    mimeType: String,
    content: String,
): String {
    writeSafBytesFile(context, parentDir, fileName, mimeType, content.toByteArray(Charsets.UTF_8))
    return "SAF: $fileName"
}

fun writeSafBytesFile(
    context: Context,
    parentDir: DocumentFile,
    fileName: String,
    mimeType: String,
    bytes: ByteArray,
): String {
    SafOutputSink(context, parentDir, fileName, mimeType).use { it.write(bytes) }
    return "SAF: $fileName"
}

/** Abertura e leitura segura de fontes únicas ou divididas via SAF (`content://`). */
object SafSourceOpener {
    fun queryDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = c.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return DocumentFile.fromSingleUri(context, uri)?.name
            ?: uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null }
            ?: "arquivo"
    }

    fun readBytesLimited(context: Context, uri: Uri, maxBytes: Int = 64 * 1024): ByteArray {
        val out = ByteArrayOutputStream()
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw IOException("Arquivo SAF excede o limite de $maxBytes bytes.")
                out.write(buf, 0, n)
            }
        } ?: throw IOException("Não foi possível abrir o arquivo selecionado no SAF.")
        return out.toByteArray()
    }

    fun openSingleOrSplitSource(
        context: Context,
        documentUri: Uri,
        treeUri: Uri? = null,
        preferredName: String? = null,
    ): Pair<SeekableByteSource, Int> {
        val displayName = preferredName ?: queryDisplayName(context, documentUri)
        val sourceTree = if (detectSplitStyle(displayName) == null) null else treeUri ?: sourceTreeUri(context, documentUri)
        if (sourceTree != null) {
            val parts = siblingPartUris(context, documentUri, sourceTree, displayName)
            if (parts.isNotEmpty()) return openCompositeFromUris(context, parts)
        }
        return FileDescriptorByteSource.openFromUri(context.contentResolver, documentUri) to 1
    }

    /** A árvore embutida na URI tem precedência sobre outras pastas autorizadas. */
    fun sourceTreeUri(context: Context, documentUri: Uri): Uri? {
        val authority = documentUri.authority ?: return null
        if (DocumentsContract.isTreeUri(documentUri)) {
            return DocumentsContract.buildTreeDocumentUri(authority, DocumentsContract.getTreeDocumentId(documentUri))
        }
        val id = runCatching { DocumentsContract.getDocumentId(documentUri) }.getOrNull() ?: return null
        return context.contentResolver.persistedUriPermissions.asSequence()
            .filter { it.isReadPermission && it.uri.authority == authority && DocumentsContract.isTreeUri(it.uri) }
            .map { it.uri to DocumentsContract.getTreeDocumentId(it.uri) }
            .filter { (_, root) -> id.startsWith(if (root.endsWith(':')) root else "$root/") }
            .maxByOrNull { it.second.length }?.first
    }

    internal fun parentDocumentId(id: String, treeId: String): String {
        val colon = id.indexOf(':')
        return if (colon >= 0 && id.lastIndexOf('/') > colon) id.substringBeforeLast('/') else treeId
    }

    fun siblingPartUris(context: Context, documentUri: Uri, treeUri: Uri, displayName: String): List<Uri> {
        val style = detectSplitStyle(displayName) ?: return listOf(documentUri)
        val parentDocId = parentDocumentId(
            DocumentsContract.getDocumentId(documentUri), DocumentsContract.getTreeDocumentId(treeUri),
        )
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val index = SafDirectoryIndex(context)
        val byName = index.children(parent).filterValues { !index.isDirectory(it) }
        val ordered = sequentialPartNames(byName.keys, displayName, style)
        return ordered.map { DocumentsContract.buildDocumentUriUsingTree(treeUri, byName.getValue(it)) }
    }

    fun openCompositeFromDocuments(
        context: Context,
        parts: List<DocumentFile>,
    ): Pair<SeekableByteSource, Int> = openCompositeFromUris(context, parts.map { it.uri })

    private fun openCompositeFromUris(context: Context, parts: List<Uri>): Pair<SeekableByteSource, Int> {
        require(parts.isNotEmpty()) { "Nenhuma parte SAF encontrada." }
        val sources = ArrayList<SeekableByteSource>(parts.size)
        try {
            for (uri in parts) sources += FileDescriptorByteSource.openFromUri(context.contentResolver, uri)
            if (sources.size == 1) return sources.first() to 1
            return CompositeByteSource(sources, ownsParts = true) to sources.size
        } catch (t: Throwable) {
            sources.forEach { runCatching { it.close() } }
            throw t
        }
    }

    fun collectSequentialParts(tree: DocumentFile, baseName: String, style: SafSplitStyle): List<DocumentFile> {
        val byName = tree.listFiles().mapNotNull { doc ->
            if (doc.isFile) doc.name?.let { it to doc } else null
        }.toMap()
        return sequentialPartNames(byName.keys, baseName, style).map { byName.getValue(it) }
    }

    internal fun sequentialPartNames(names: Collection<String>, baseName: String, style: SafSplitStyle): List<String> {
        val byName = names.associateBy { it.lowercase() }
        val base = stripSplitSuffix(baseName, style)
        val found = ArrayList<String>()
        for (idx in 0..99) {
            val name = when (style) {
                SafSplitStyle.PKG_666XX -> "$base.666${idx.toString().padStart(2, '0')}"
                SafSplitStyle.ISO_DOT_INDEX -> "$base.$idx"
            }
            val match = byName[name.lowercase()] ?: continue
            if (idx != found.size) throw IOException("Há partes ausentes para '$base'.")
            found += match
        }
        return found
    }

    private fun detectSplitStyle(fileName: String): SafSplitStyle? {
        if (isPkgPartSuffix(fileName)) return SafSplitStyle.PKG_666XX
        if (isIsoPartSuffix(fileName)) return SafSplitStyle.ISO_DOT_INDEX
        return null
    }
}

internal fun isPkgPartSuffix(fileName: String): Boolean {
    val dot = fileName.lastIndexOf('.')
    if (dot < 0 || dot + 6 != fileName.length) return false
    val ext = fileName.substring(dot + 1)
    return ext.startsWith("666") && ext[3].isDigit() && ext[4].isDigit()
}

internal fun isIsoPartSuffix(fileName: String): Boolean {
    val dot = fileName.lastIndexOf('.')
    if (dot <= 0) return false
    val ext = fileName.substring(dot + 1)
    if (ext.isEmpty() || ext.length > 2 || !ext.all { it.isDigit() }) return false
    val base = fileName.substring(0, dot)
    return base.lowercase().endsWith(".iso")
}

internal fun stripSplitSuffix(fileName: String, style: SafSplitStyle): String = when (style) {
    SafSplitStyle.PKG_666XX -> if (isPkgPartSuffix(fileName)) fileName.substring(0, fileName.lastIndexOf('.')) else fileName
    SafSplitStyle.ISO_DOT_INDEX -> if (isIsoPartSuffix(fileName)) fileName.substring(0, fileName.lastIndexOf('.')) else fileName
}

internal fun validateRelativeSafPath(relativePath: String): String {
    val normalized = relativePath.replace('\\', '/').trimEnd('/')
    if (normalized.isEmpty() ||
        normalized.indexOf('\u0000') >= 0 ||
        normalized.startsWith('/') ||
        (normalized.length >= 2 && normalized[1] == ':' && normalized[0].isLetter()) ||
        normalized.split('/').any { it == "." || it == ".." }
    ) {
        throw PkgPathTraversalException("Caminho de extração SAF inválido: $relativePath")
    }
    return normalized
}


/** Índice restrito a uma operação e uma árvore. Cada pasta é consultada uma única vez. */
internal class SafDirectoryIndex(context: Context) {
    private val resolver = context.contentResolver
    private val cache = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    private val directories = ConcurrentHashMap.newKeySet<String>()

    fun isDirectory(id: String): Boolean = id in directories

    fun children(treeUri: Uri): Map<String, String> = entries(treeUri)

    private fun entries(treeUri: Uri): ConcurrentHashMap<String, String> {
        val parentDocId = DocumentsContract.getDocumentId(treeUri)
        return cache.computeIfAbsent(parentDocId) {
            val result = ConcurrentHashMap<String, String>()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
            resolver.query(children, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                val typeCol = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val id = cursor.getString(idCol) ?: continue
                    val name = cursor.getString(nameCol) ?: continue
                    if (cursor.getString(typeCol) == Document.MIME_TYPE_DIR) directories.add(id)
                    result[name] = id
                }
            } ?: throw IOException("Não foi possível consultar a pasta SAF.")
            result
        }
    }

    fun directory(parent: Uri, name: String, onCreated: (Uri) -> Unit): Uri {
        val files = entries(parent)
        synchronized(files) {
            val existing = files[name]
            if (existing != null) {
                if (!isDirectory(existing)) throw IOException("Já existe um arquivo chamado '$name'.")
                return DocumentsContract.buildDocumentUriUsingTree(parent, existing)
            }
            val uri = create(parent, name, Document.MIME_TYPE_DIR, files)
            directories.add(DocumentsContract.getDocumentId(uri))
            onCreated(uri)
            return uri
        }
    }

    fun createFile(parent: Uri, name: String, mimeType: String): Uri {
        require(validateRelativeSafPath(name) == name && '/' !in name) { "Nome de arquivo SAF inválido." }
        val files = entries(parent)
        synchronized(files) {
            deleteFile(parent, name)
            return create(parent, name, mimeType, files)
        }
    }

    fun deleteFile(parent: Uri, name: String) {
        val files = entries(parent)
        synchronized(files) {
            val id = files[name] ?: return
            if (isDirectory(id) || !DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(parent, id))) {
                throw IOException("Não foi possível substituir '$name' no destino SAF.")
            }
            files.remove(name)
        }
    }

    private fun create(parent: Uri, name: String, type: String, files: MutableMap<String, String>): Uri {
        val uri = DocumentsContract.createDocument(resolver, parent, type, name)
            ?: throw IOException("Não foi possível criar '$name' no destino SAF.")
        try {
            files[name] = DocumentsContract.getDocumentId(uri)
            return uri
        } catch (t: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw t
        }
    }
}
