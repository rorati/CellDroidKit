package dev.celldroid.kit.module

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.api.ModuleDocument
import dev.celldroid.api.ModuleDocuments
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/** Only grants obtained in this module's picker (or enumerated children) are accepted. */
internal class ModuleDocumentsImpl(
    private val context: Context,
    private val output: File,
    private val moduleId: String,
    private val picker: suspend (Boolean) -> String?,
) : ModuleDocuments {
    private val granted = ConcurrentHashMap.newKeySet<String>()
    private val fresh = ConcurrentHashMap.newKeySet<String>()
    private val resolver get() = context.contentResolver
    private val grants by lazy {
        context.getSharedPreferences("cdk_picker_$moduleId", Context.MODE_PRIVATE)
    }

    override suspend fun pick(directory: Boolean): String? {
        val uri = picker(directory)?.let(Uri::parse) ?: return null
        val authority = requireNotNull(uri.authority)
        require(uri.scheme == "content" && authority != context.packageName &&
            !authority.startsWith(context.packageName + "."))
        if (directory) {
            val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
            val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            for (flags in listOf(read or write, read)) {
                try {
                    resolver.takePersistableUriPermission(uri, flags)
                    grants.edit().putBoolean(uri.toString(), true).apply()
                    break
                } catch (_: SecurityException) {
                    // Some providers only offer a transient or read-only grant.
                }
            }
        }
        val document = if (directory) DocumentsContract.buildDocumentUriUsingTree(
            uri, DocumentsContract.getTreeDocumentId(uri)
        ) else uri
        return document.toString().also { granted.add(it) }
    }

    private fun checked(value: String): Uri {
        val uri = Uri.parse(value)
        if (value !in granted) {
            require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri))
            val root = DocumentsContract.buildTreeDocumentUri(
                requireNotNull(uri.authority), DocumentsContract.getTreeDocumentId(uri)
            )
            require(grants.getBoolean(root.toString(), false))
            require(resolver.persistedUriPermissions.any { it.uri == root && it.isReadPermission })
            // The DocumentsProvider validates child membership for tree-scoped URIs.
            require(DocumentsContract.buildDocumentUriUsingTree(root, DocumentsContract.getDocumentId(uri)) == uri)
            granted.add(value)
        }
        return uri
    }

    private fun checkName(name: String) {
        require(name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it.isISOControl() })
    }

    override fun list(uri: String): List<ModuleDocument> {
        val parent = checked(uri)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            parent, DocumentsContract.getDocumentId(parent)
        )
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        return requireNotNull(resolver.query(children, columns, null, null, null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val child = DocumentsContract.buildDocumentUriUsingTree(parent, cursor.getString(0)).toString()
                    granted.add(child)
                    add(ModuleDocument(child, cursor.getString(1).orEmpty(),
                        cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR, cursor.getLong(3)))
                }
            }
        }
    }

    override fun open(uri: String): InputStream = requireNotNull(resolver.openInputStream(checked(uri)))

    override fun create(parent: String, name: String, directory: Boolean): String {
        checkName(name)
        require(list(parent).none { it.name == name })
        val type = if (directory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
        val result = requireNotNull(DocumentsContract.createDocument(resolver, checked(parent), type, name))
        return result.toString().also {
            granted.add(it)
            if (!directory) fresh.add(it)
        }
    }

    override fun writeNew(uri: String): OutputStream {
        require(fresh.remove(uri))
        return requireNotNull(resolver.openOutputStream(checked(uri), "w"))
    }

    override fun rename(uri: String, name: String): String {
        checkName(name)
        val result = requireNotNull(DocumentsContract.renameDocument(resolver, checked(uri), name)).toString()
        granted.remove(uri)
        granted.add(result)
        if (fresh.remove(uri)) fresh.add(result)
        return result
    }

    override fun delete(uri: String): Boolean = DocumentsContract.deleteDocument(resolver, checked(uri)).also {
        if (it) {
            fresh.remove(uri)
            granted.remove(uri)
        }
    }

    override fun importFile(uri: String): File {
        val extension = DocumentFile.fromSingleUri(context, checked(uri))?.name
            ?.substringAfterLast('.', "")?.takeIf { it.length in 1..12 && it.all(Char::isLetterOrDigit) }
        check(output.isDirectory || output.mkdirs())
        val file = File.createTempFile("import-", extension?.let { ".$it" } ?: ".bin", output)
        try {
            open(uri).use { source -> file.outputStream().use { source.copyTo(it, 65536) } }
            return file
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }
}
