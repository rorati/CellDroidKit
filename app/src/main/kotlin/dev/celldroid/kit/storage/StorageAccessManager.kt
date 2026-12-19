package dev.celldroid.kit.storage

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.Settings
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

/** Resultado da checagem de espaço livre antes de gravar uma saída grande. */
data class FreeSpaceCheck(
    val directory: File,
    val requiredBytes: Long,
    val availableBytes: Long,
) {
    val hasEnoughSpace: Boolean get() = availableBytes >= requiredBytes
    val missingBytes: Long get() = (requiredBytes - availableBytes).coerceAtLeast(0L)
}

/** Entrada do navegador de arquivos interno. */
data class StorageEntry(
    val file: File,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val isPkg: Boolean,
    val isPkgSplitPart: Boolean,
) {
    val path: String get() = file.path
}

/**
 * Acesso a armazenamento: permissão de todos os arquivos (Android 11+), fallback via SAF,
 * checagem de espaço livre e listagem de pastas.
 */
class StorageAccessManager(context: Context) {
    private val appContext: Context = context.applicationContext ?: context

    /** `true` quando o app pode ler/gravar qualquer arquivo do armazenamento compartilhado. */
    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else requiredLegacyStoragePermissions().isEmpty()

    @Suppress("DEPRECATION")
    fun requiredLegacyStoragePermissions(): Array<String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return emptyArray()
        return listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            .filter { ContextCompat.checkSelfPermission(appContext, it) != PackageManager.PERMISSION_GRANTED }
            .toTypedArray()
    }

    fun tryPersistDocumentReadPermission(uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return isUriPersistedForRead(uri)
    }

    fun isUriPersistedForRead(uri: Uri): Boolean = runCatching {
        appContext.contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri == uri }
    }.getOrDefault(false)

    /** Abre a tela de sistema que concede acesso a todos os arquivos para o PKG Studio. */
    fun buildManageAllFilesIntent(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                .setData(Uri.parse("package:${appContext.packageName}"))
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:${appContext.packageName}"))
        }

    /** Seletor de documento para abrir um Pacote PKG (ou parte `.66600`). */
    fun buildOpenPkgDocumentIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/octet-stream", "application/x-newton-compatible-pkg", "*/*"))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

    /** Seletor de pasta (fallback SAF quando o acesso a todos os arquivos não foi concedido). */
    fun buildOpenFolderTreeIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )

    /** Persiste a permissão de leitura/gravação de uma árvore escolhida via SAF. */
    fun persistTreePermission(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { appContext.contentResolver.takePersistableUriPermission(uri, flags) }
            .recoverCatching { appContext.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /**
     * Verifica se há [requiredBytes] livres no volume de [directory] (ou do primeiro ancestral existente,
     * já que a pasta de saída pode ainda não ter sido criada).
     */
    fun checkFreeSpace(directory: File, requiredBytes: Long): FreeSpaceCheck {
        val existing = firstExistingAncestor(directory)
        val available = if (existing == null) {
            0L
        } else {
            val statFs = runCatching { StatFs(existing.path).availableBytes }.getOrDefault(0L)
            if (statFs > 0L) statFs else existing.usableSpace
        }
        return FreeSpaceCheck(directory, requiredBytes.coerceAtLeast(0L), available)
    }

    /** Lista [dir]: pastas primeiro, depois arquivos, ambos em ordem alfabética (sem diferenciar maiúsculas). */
    fun listDirectory(dir: File): List<StorageEntry> {
        val children = dir.listFiles() ?: return emptyList()
        return children
            .map { f ->
                val attrs = runCatching { Files.readAttributes(f.toPath(), BasicFileAttributes::class.java) }.getOrNull()
                val isDir = attrs?.isDirectory ?: f.isDirectory
                val sizeBytes = if (isDir) 0L else (attrs?.size() ?: f.length())
                val modified = attrs?.lastModifiedTime()?.toMillis() ?: f.lastModified()
                StorageEntry(
                    file = f,
                    name = f.name,
                    isDirectory = isDir,
                    sizeBytes = sizeBytes,
                    lastModifiedMillis = modified,
                    isPkg = !isDir && isPkgName(f.name),
                    isPkgSplitPart = !isDir && isSplitPartName(f.name),
                )
            }
            .sortedWith(compareBy<StorageEntry> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    /**
     * Converte uma Uri em [File] quando possível: `file://` ou documentos do armazenamento primário
     * (`content://com.android.externalstorage.documents/...`). Retorna `null` nos demais casos.
     */
    fun resolveFileFromUriOrNull(uri: Uri): File? {
        return when (uri.scheme) {
            ContentResolver.SCHEME_FILE -> uri.path?.let { rawPath ->
                val normalized = when {
                    rawPath == "/sdcard" -> PRIMARY_STORAGE
                    rawPath.startsWith("/sdcard/") -> "$PRIMARY_STORAGE/${rawPath.removePrefix("/sdcard/")}"
                    rawPath == "/storage/self/primary" -> PRIMARY_STORAGE
                    rawPath.startsWith("/storage/self/primary/") -> "$PRIMARY_STORAGE/${rawPath.removePrefix("/storage/self/primary/")}"
                    else -> rawPath
                }
                File(normalized)
            }
            ContentResolver.SCHEME_CONTENT -> {
                if (uri.authority != EXTERNAL_STORAGE_AUTHORITY && uri.authority != DOWNLOADS_AUTHORITY) return null
                val docId = runCatching {
                    if (DocumentsContract.isTreeUri(uri) && !DocumentsContract.isDocumentUri(appContext, uri)) {
                        DocumentsContract.getTreeDocumentId(uri)
                    } else {
                        DocumentsContract.getDocumentId(uri)
                    }
                }.getOrNull() ?: return null
                if (uri.authority == DOWNLOADS_AUTHORITY) {
                    readableDownload(docId)
                } else documentIdToFile(docId)
            }
            else -> null
        }
    }

    companion object {
        const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        private const val DOWNLOADS_AUTHORITY = "com.android.providers.downloads.documents"
        private const val PRIMARY_STORAGE = "/storage/emulated/0"

        internal fun readableDownload(docId: String): File? {
            if (!docId.startsWith("raw:")) return null
            return File(docId.removePrefix("raw:")).takeIf { it.isAbsolute && it.exists() && it.canRead() }
        }

        fun isPkgName(name: String): Boolean = name.lowercase().endsWith(".pkg")

        /** `nome.pkg.66600` … `nome.pkg.66699`. */
        fun isSplitPartName(name: String): Boolean {
            val lower = name.lowercase()
            val dot = lower.lastIndexOf('.')
            if (dot <= 0) return false
            val suffix = lower.substring(dot + 1)
            return suffix.length == 5 && suffix.startsWith("666") && suffix.all { it.isDigit() } &&
                lower.substring(0, dot).endsWith(".pkg")
        }

        /** `primary:Download/x.pkg` → `/storage/emulated/0/Download/x.pkg`; `ABCD-1234:x` → `/storage/ABCD-1234/x`. */
        fun documentIdToFile(docId: String): File? {
            val colon = docId.indexOf(':')
            if (colon <= 0) return null
            val volume = docId.substring(0, colon)
            val relative = docId.substring(colon + 1).trimStart('/')
            if ('\u0000' in relative || relative.split('/').any { it == ".." || it == "." }) return null
            val root = when {
                volume.equals("primary", ignoreCase = true) -> File(PRIMARY_STORAGE)
                volume.equals("home", ignoreCase = true) -> {
                    @Suppress("DEPRECATION")
                    runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS) }
                        .getOrNull() ?: File(PRIMARY_STORAGE, "Documents")
                }
                volume.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' } ->
                    File("/storage", volume)
                else -> return null
            }
            return if (relative.isEmpty()) root else File(root, relative)
        }

        fun firstExistingAncestor(file: File): File? {
            var cur: File? = file.absoluteFile
            while (cur != null && !cur.exists()) cur = cur.parentFile
            return cur
        }
    }
}
