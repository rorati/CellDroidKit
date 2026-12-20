package dev.celldroid.filespkg

import dev.celldroid.api.ModuleDocument
import dev.celldroid.api.ModuleDocuments
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class PaneId { A, B }

enum class PaneBackend { LOCAL, SAF, FTP }

enum class FileSortField { NAME, SIZE, TYPE }

enum class VfsErrorKind {
    NO_SELECTION,
    SINGLE_SELECTION_REQUIRED,
    INVALID_NAME,
    OUTSIDE_ROOT,
    PROTECTED_PATH,
    NON_LOCAL_HOST,
    SAF_NOT_CONFIGURED,
    FTP_NOT_CONNECTED,
    FTP_CONNECT_FAILED,
    FTP_AUTH_FAILED,
    NOT_FOUND,
    NAME_CONFLICT,
    SAME_DESTINATION,
    INSUFFICIENT_SPACE,
    COPY_VERIFY_FAILED,
    TRANSFER_FAILED,
}

class VfsException(
    val kind: VfsErrorKind,
    val detail: String? = null,
    val conflicts: List<String> = emptyList(),
    cause: Throwable? = null,
) : IOException(detail ?: kind.name, cause)

data class SafCrumb(
    val uri: String,
    val name: String,
)

data class VfsEntry(
    val id: String,
    val name: String,
    val displayPath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedEpochSec: Long? = null,
)

data class FavoriteLocation(
    val id: String,
    val label: String,
    val backend: PaneBackend,
    /**
     * Para [PaneBackend.LOCAL]: caminho relativo à raiz local (`""` = raiz).
     * Para [PaneBackend.SAF]: URI do documento de pasta concedido na sessão.
     * Para [PaneBackend.FTP]: caminho remoto normalizado (sem credenciais).
     */
    val target: String,
)

data class ZipAuditSummary(
    val isValid: Boolean,
    val entryCount: Int,
    val uncompressedBytes: Long,
)

data class SelectionProperties(
    val count: Int,
    val singleName: String?,
    val locationLabel: String,
    val isDirectory: Boolean,
    val isPkgFile: Boolean,
    val isArchiveFile: Boolean,
    val totalBytes: Long,
    val modifiedUtc: String?,
    val sha256Hex: String?,
    val zipAudit: ZipAuditSummary?,
)

data class TransferSummary(
    val itemsProcessed: Int,
    val filesCopied: Int,
    val bytesVerified: Long,
    val moved: Boolean,
)

class PaneState(
    var backend: PaneBackend = PaneBackend.LOCAL,
    var localDir: File,
    val safStack: MutableList<SafCrumb> = mutableListOf(),
    var ftpConfig: FtpEndpointConfig = FtpEndpointConfig(host = ""),
    var ftpDir: String = "/dev_hdd0",
    var ftpConnected: Boolean = false,
    var entries: List<VfsEntry> = emptyList(),
    var selectedIds: Set<String> = emptySet(),
    var searchQuery: String = "",
    var sortField: FileSortField = FileSortField.NAME,
)

/**
 * Gerenciador de arquivos de dois painéis sobre três origens independentes:
 * - [PaneBackend.LOCAL]: `java.io.File` confinado à raiz autorizada do módulo (`NOFOLLOW_LINKS`).
 * - [PaneBackend.SAF]: `ModuleDocuments` (nunca converte `content://` em `File`).
 * - [PaneBackend.FTP]: `FtpFileClient` em `java.net.Socket`.
 *
 * Em qualquer transferência entre destinos:
 * 1. Detecta conflitos antes de sobrescrever.
 * 2. Se sobrescrita for confirmada, cria backup verificável e restaura em caso de falha.
 * 3. Valida tamanho e integridade (SHA-256) da cópia gravada ANTES de remover a origem em `move`.
 */
class DualPaneFileManager(
    localRootDir: File,
    private val documents: ModuleDocuments?,
    private val ftpClient: FtpFileClient = FtpFileClient(),
    private val freeSpaceProvider: (File) -> Long = { it.usableSpace },
    /** Gancho opcional para testes injetarem corrupção pós-escrita e validarem preservação da origem. */
    internal var postWriteFaultInjector: ((targetName: String, writtenFile: File?) -> Unit)? = null,
    private val ftpReadbackVerifyMaxBytes: Long = DEFAULT_FTP_READBACK_VERIFY_MAX_BYTES,
) {
    val localRoot: File = localRootDir.also { it.mkdirs() }.canonicalFile

    val paneA = PaneState(backend = PaneBackend.LOCAL, localDir = localRoot)
    val paneB = PaneState(backend = PaneBackend.LOCAL, localDir = localRoot)

    fun pane(id: PaneId): PaneState = if (id == PaneId.A) paneA else paneB

    fun currentLocationLabel(id: PaneId): String {
        val p = pane(id)
        return when (p.backend) {
            PaneBackend.LOCAL -> {
                val rel = relativeToLocalRoot(p.localDir)
                if (rel.isEmpty()) "/" else "/$rel"
            }
            PaneBackend.SAF -> {
                if (p.safStack.isEmpty()) "SAF:/"
                else "SAF:/" + p.safStack.joinToString("/") { it.name }
            }
            PaneBackend.FTP -> {
                val hostPart = p.ftpConfig.host.trim().ifEmpty { "ftp" }
                "ftp://$hostPart${p.ftpDir}"
            }
        }
    }

    fun resolveSafeLocal(pathOrId: String): File {
        if (pathOrId.any { it == '\u0000' || it < ' ' || it == '\u007F' }) {
            throw VfsException(VfsErrorKind.INVALID_NAME)
        }
        val candidate = if (pathOrId.isBlank() || pathOrId == "/") {
            localRoot
        } else {
            val raw = File(pathOrId)
            if (raw.isAbsolute) raw else File(localRoot, pathOrId)
        }
        // Verifica symlinks em todos os segmentos existentes entre localRoot e candidate.
        rejectSymlinkAlongLocalPath(candidate)
        val canonical = candidate.canonicalFile
        val rootPath = localRoot.path
        val inside = canonical.path == rootPath || canonical.path.startsWith(rootPath + File.separator)
        if (!inside) {
            throw VfsException(VfsErrorKind.OUTSIDE_ROOT, detail = pathOrId)
        }
        return canonical
    }

    private fun rejectSymlinkAlongLocalPath(target: File) {
        val normalized = target.toPath().normalize()
        val rootNormalized = localRoot.toPath().normalize()
        if (!normalized.startsWith(rootNormalized)) {
            throw VfsException(VfsErrorKind.OUTSIDE_ROOT, detail = target.path)
        }
        var cursor = rootNormalized
        val relCount = normalized.nameCount - rootNormalized.nameCount
        for (i in 0 until relCount) {
            val seg = normalized.getName(rootNormalized.nameCount + i)
            cursor = cursor.resolve(seg)
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cursor)) {
                throw VfsException(VfsErrorKind.OUTSIDE_ROOT, detail = seg.toString())
            }
        }
    }

    fun relativeToLocalRoot(file: File): String {
        val clean = resolveSafeLocal(file.path)
        if (clean.path == localRoot.path) return ""
        return clean.path.removePrefix(localRoot.path + File.separator).replace(File.separatorChar, '/')
    }

    suspend fun refreshPane(id: PaneId): List<VfsEntry> {
        val p = pane(id)
        val rawEntries = when (p.backend) {
            PaneBackend.LOCAL -> listLocalDirectory(p.localDir)
            PaneBackend.SAF -> {
                val top = p.safStack.lastOrNull() ?: run {
                    p.entries = emptyList()
                    p.selectedIds = emptySet()
                    return emptyList()
                }
                val docs = requireDocuments()
                val prefix = "SAF:/" + p.safStack.joinToString("/") { it.name }
                docs.list(top.uri).map { doc ->
                    VfsEntry(
                        id = doc.uri,
                        name = doc.name,
                        displayPath = "$prefix/${doc.name}",
                        isDirectory = doc.directory,
                        sizeBytes = if (doc.directory) 0L else doc.size.coerceAtLeast(0L),
                    )
                }
            }
            PaneBackend.FTP -> {
                if (!p.ftpConnected || p.ftpConfig.host.isBlank()) {
                    p.entries = emptyList()
                    p.selectedIds = emptySet()
                    return emptyList()
                }
                try {
                    ftpClient.listDirectory(p.ftpConfig, p.ftpDir).map { item ->
                        VfsEntry(
                            id = item.path,
                            name = item.name,
                            displayPath = item.path,
                            isDirectory = item.isDirectory,
                            sizeBytes = item.sizeBytes,
                            modifiedEpochSec = item.modifiedEpochSec,
                        )
                    }
                } catch (e: FtpClientException) {
                    throw mapFtpException(e)
                }
            }
        }
        val sorted = sortEntries(rawEntries, p.sortField)
        val validIds = sorted.mapTo(HashSet()) { it.id }
        p.entries = sorted
        p.selectedIds = p.selectedIds.intersect(validIds)
        return sorted
    }

    private fun listLocalDirectory(dir: File): List<VfsEntry> {
        val cleanDir = resolveSafeLocal(dir.path)
        if (!cleanDir.exists()) cleanDir.mkdirs()
        if (!cleanDir.isDirectory) throw VfsException(VfsErrorKind.NOT_FOUND, detail = cleanDir.name)
        val children = cleanDir.listFiles().orEmpty()
        return children.mapNotNull { child ->
            if (Files.isSymbolicLink(child.toPath())) return@mapNotNull null
            if (child.name.startsWith(".cdk_part_") || child.name.startsWith(".cdk_bak_")) return@mapNotNull null
            val isDir = child.isDirectory
            val rel = relativeToLocalRoot(child)
            VfsEntry(
                id = child.canonicalPath,
                name = child.name,
                displayPath = "/$rel",
                isDirectory = isDir,
                sizeBytes = if (isDir) 0L else child.length().coerceAtLeast(0L),
                modifiedEpochSec = child.lastModified().takeIf { it > 0L }?.div(1000L),
            )
        }
    }

    private fun sortEntries(items: List<VfsEntry>, sortField: FileSortField): List<VfsEntry> {
        val comparator = when (sortField) {
            FileSortField.NAME -> compareBy<VfsEntry> { !it.isDirectory }
                .thenBy { it.name.lowercase(Locale.ROOT) }
            FileSortField.SIZE -> compareBy<VfsEntry> { !it.isDirectory }
                .thenByDescending { it.sizeBytes }
                .thenBy { it.name.lowercase(Locale.ROOT) }
            FileSortField.TYPE -> compareBy<VfsEntry> { !it.isDirectory }
                .thenBy { it.name.substringAfterLast('.', "").lowercase(Locale.ROOT) }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        }
        return items.sortedWith(comparator)
    }

    suspend fun enterDirectory(id: PaneId, entryId: String): Boolean {
        val p = pane(id)
        val entry = p.entries.firstOrNull { it.id == entryId }
        return when (p.backend) {
            PaneBackend.LOCAL -> {
                val target = resolveSafeLocal(entryId)
                if (!target.isDirectory) return false
                p.localDir = target
                p.selectedIds = emptySet()
                refreshPane(id)
                true
            }
            PaneBackend.SAF -> {
                if (entry == null || !entry.isDirectory) return false
                p.safStack.add(SafCrumb(uri = entry.id, name = entry.name.ifBlank { "SAF" }))
                p.selectedIds = emptySet()
                refreshPane(id)
                true
            }
            PaneBackend.FTP -> {
                val clean = try {
                    FtpFileClient.normalizeRemotePath(entryId)
                } catch (e: FtpClientException) {
                    throw mapFtpException(e)
                }
                if (entry != null && !entry.isDirectory) return false
                val prev = p.ftpDir
                p.ftpDir = clean
                p.selectedIds = emptySet()
                try {
                    refreshPane(id)
                    true
                } catch (t: Throwable) {
                    p.ftpDir = prev
                    throw t
                }
            }
        }
    }

    suspend fun enterSelectedDirectory(id: PaneId): Boolean {
        val p = pane(id)
        if (p.selectedIds.isEmpty()) throw VfsException(VfsErrorKind.NO_SELECTION)
        if (p.selectedIds.size != 1) throw VfsException(VfsErrorKind.SINGLE_SELECTION_REQUIRED)
        return enterDirectory(id, p.selectedIds.single())
    }

    fun canNavigateUp(id: PaneId): Boolean {
        val p = pane(id)
        return when (p.backend) {
            PaneBackend.LOCAL -> runCatching { resolveSafeLocal(p.localDir.path).path != localRoot.path }.getOrDefault(false)
            PaneBackend.SAF -> p.safStack.size > 1
            PaneBackend.FTP -> p.ftpConnected && p.ftpDir != "/"
        }
    }

    fun setSearchQuery(id: PaneId, query: String) {
        pane(id).searchQuery = query
    }

    fun setSortField(id: PaneId, sortField: FileSortField): List<VfsEntry> {
        val p = pane(id)
        p.sortField = sortField
        p.entries = sortEntries(p.entries, sortField)
        return p.entries
    }

    fun updateSelection(id: PaneId, selectedIds: Set<String>) {
        val p = pane(id)
        val validIds = p.entries.mapTo(HashSet()) { it.id }
        p.selectedIds = selectedIds.intersect(validIds)
    }

    fun visibleEntries(id: PaneId): List<VfsEntry> {
        val p = pane(id)
        val term = p.searchQuery.trim()
        if (term.isEmpty()) return p.entries
        return p.entries.filter { entry ->
            entry.name.contains(term, ignoreCase = true) ||
                entry.displayPath.contains(term, ignoreCase = true)
        }
    }

    suspend fun navigateUp(id: PaneId): Boolean {
        val p = pane(id)
        return when (p.backend) {
            PaneBackend.LOCAL -> {
                val current = resolveSafeLocal(p.localDir.path)
                if (current.path == localRoot.path) return false
                val parent = current.parentFile?.let { resolveSafeLocal(it.path) } ?: localRoot
                p.localDir = parent
                p.selectedIds = emptySet()
                refreshPane(id)
                true
            }
            PaneBackend.SAF -> {
                if (p.safStack.size <= 1) return false
                p.safStack.removeAt(p.safStack.lastIndex)
                p.selectedIds = emptySet()
                refreshPane(id)
                true
            }
            PaneBackend.FTP -> {
                if (p.ftpDir == "/") return false
                val parent = p.ftpDir.substringBeforeLast('/').ifEmpty { "/" }
                p.ftpDir = parent
                p.selectedIds = emptySet()
                refreshPane(id)
                true
            }
        }
    }

    suspend fun navigateRoot(id: PaneId) {
        val p = pane(id)
        when (p.backend) {
            PaneBackend.LOCAL -> p.localDir = localRoot
            PaneBackend.SAF -> if (p.safStack.size > 1) {
                val first = p.safStack.first()
                p.safStack.clear()
                p.safStack.add(first)
            }
            PaneBackend.FTP -> p.ftpDir = "/dev_hdd0"
        }
        p.selectedIds = emptySet()
        refreshPane(id)
    }

    suspend fun setSafRoot(id: PaneId, rootUri: String, displayName: String = "USB") {
        val p = pane(id)
        p.backend = PaneBackend.SAF
        p.safStack.clear()
        p.safStack.add(SafCrumb(rootUri, displayName.ifBlank { "USB" }))
        p.selectedIds = emptySet()
        refreshPane(id)
    }

    suspend fun connectFtp(id: PaneId, config: FtpEndpointConfig, initialDir: String = "/dev_hdd0") {
        val p = pane(id)
        val cleanDir = try {
            FtpFileClient.normalizeRemotePath(initialDir).also {
                FtpFileClient.enforceConsolePathSafety(it, writeAccess = false)
            }
        } catch (e: FtpClientException) {
            throw mapFtpException(e)
        }
        p.backend = PaneBackend.FTP
        p.ftpConfig = config
        p.ftpDir = cleanDir
        p.ftpConnected = true
        p.selectedIds = emptySet()
        try {
            refreshPane(id)
        } catch (t: Throwable) {
            p.ftpConnected = false
            throw t
        }
    }

    fun disconnectFtp(id: PaneId) {
        val p = pane(id)
        p.ftpConnected = false
        p.entries = emptyList()
        p.selectedIds = emptySet()
    }

    fun swapPanes() {
        val snapshotA = PaneSnapshot.capture(paneA)
        val snapshotB = PaneSnapshot.capture(paneB)
        snapshotB.restoreInto(paneA)
        snapshotA.restoreInto(paneB)
    }

    fun buildFavoriteForCurrent(id: PaneId): FavoriteLocation? {
        val p = pane(id)
        return when (p.backend) {
            PaneBackend.LOCAL -> {
                val rel = relativeToLocalRoot(p.localDir)
                val label = if (rel.isEmpty()) "Local:/" else "Local:/$rel"
                FavoriteLocation(
                    id = "LOCAL:$rel",
                    label = label,
                    backend = PaneBackend.LOCAL,
                    target = rel,
                )
            }
            PaneBackend.SAF -> {
                val top = p.safStack.lastOrNull() ?: return null
                FavoriteLocation(
                    id = "SAF:${top.uri}",
                    label = "USB:/${top.name}",
                    backend = PaneBackend.SAF,
                    target = top.uri,
                )
            }
            PaneBackend.FTP -> {
                if (!p.ftpConnected) return null
                FavoriteLocation(
                    id = "FTP:${p.ftpDir}",
                    label = "FTP:${p.ftpDir}",
                    backend = PaneBackend.FTP,
                    target = p.ftpDir,
                )
            }
        }
    }

    suspend fun openFavorite(id: PaneId, fav: FavoriteLocation) {
        val p = pane(id)
        when (fav.backend) {
            PaneBackend.LOCAL -> {
                val target = resolveSafeLocal(fav.target)
                if (!target.isDirectory) throw VfsException(VfsErrorKind.NOT_FOUND, detail = fav.label)
                p.backend = PaneBackend.LOCAL
                p.localDir = target
                p.selectedIds = emptySet()
                refreshPane(id)
            }
            PaneBackend.SAF -> {
                requireDocuments()
                val labelName = fav.label.substringAfterLast('/').ifBlank { "USB" }
                setSafRoot(id, fav.target, labelName)
            }
            PaneBackend.FTP -> {
                if (p.ftpConfig.host.isBlank()) {
                    throw VfsException(VfsErrorKind.FTP_NOT_CONNECTED)
                }
                p.backend = PaneBackend.FTP
                p.ftpDir = fav.target
                p.ftpConnected = true
                p.selectedIds = emptySet()
                refreshPane(id)
            }
        }
    }

    suspend fun createFolder(id: PaneId, rawName: String): String {
        val cleanName = validateEntryName(rawName)
        val p = pane(id)
        val created = when (p.backend) {
            PaneBackend.LOCAL -> {
                val dir = resolveSafeLocal(p.localDir.path)
                val target = resolveSafeLocal(File(dir, cleanName).path)
                if (target.exists()) throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = cleanName)
                if (!target.mkdir()) throw VfsException(VfsErrorKind.TRANSFER_FAILED, detail = cleanName)
                target.path
            }
            PaneBackend.SAF -> {
                val top = currentSafFolder(p)
                val docs = requireDocuments()
                if (docs.list(top.uri).any { it.name == cleanName }) {
                    throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = cleanName)
                }
                docs.create(top.uri, cleanName, directory = true)
            }
            PaneBackend.FTP -> {
                requireFtpConnected(p)
                try {
                    ftpClient.createDirectory(p.ftpConfig, p.ftpDir, cleanName)
                } catch (e: FtpClientException) {
                    throw mapFtpException(e)
                }
            }
        }
        refreshPane(id)
        return created
    }

    suspend fun renameSelected(id: PaneId, rawNewName: String, overwriteConfirmed: Boolean = false): String {
        val cleanNewName = validateEntryName(rawNewName)
        val p = pane(id)
        if (p.selectedIds.isEmpty()) throw VfsException(VfsErrorKind.NO_SELECTION)
        if (p.selectedIds.size != 1) throw VfsException(VfsErrorKind.SINGLE_SELECTION_REQUIRED)
        val selectedId = p.selectedIds.single()
        val entry = p.entries.firstOrNull { it.id == selectedId }
            ?: throw VfsException(VfsErrorKind.NOT_FOUND)
        if (entry.name == cleanNewName) return cleanNewName

        when (p.backend) {
            PaneBackend.LOCAL -> {
                val src = resolveSafeLocal(entry.id)
                val dst = resolveSafeLocal(File(src.parentFile ?: localRoot, cleanNewName).path)
                if (dst.exists()) {
                    if (!overwriteConfirmed || dst.isDirectory) {
                        throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = cleanNewName, conflicts = listOf(cleanNewName))
                    }
                    val backup = resolveSafeLocal(File(dst.parentFile ?: localRoot, ".cdk_bak_${shortToken()}").path)
                    moveFileAtomically(dst, backup)
                    try {
                        moveFileAtomically(src, dst)
                    } catch (err: Throwable) {
                        runCatching { moveFileAtomically(backup, dst) }
                        throw VfsException(VfsErrorKind.TRANSFER_FAILED, detail = cleanNewName, cause = err)
                    }
                    backup.delete()
                } else {
                    moveFileAtomically(src, dst)
                }
            }
            PaneBackend.SAF -> {
                val top = currentSafFolder(p)
                val docs = requireDocuments()
                val existing = docs.list(top.uri).firstOrNull { it.name == cleanNewName }
                if (existing != null) {
                    if (!overwriteConfirmed || existing.directory) {
                        throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = cleanNewName, conflicts = listOf(cleanNewName))
                    }
                    val backupName = ".cdk_bak_${shortToken()}"
                    val backupUri = docs.rename(existing.uri, backupName)
                    try {
                        docs.rename(entry.id, cleanNewName)
                    } catch (err: Throwable) {
                        runCatching { docs.rename(backupUri, cleanNewName) }
                        throw VfsException(VfsErrorKind.TRANSFER_FAILED, detail = cleanNewName, cause = err)
                    }
                    runCatching { docs.delete(backupUri) }
                } else {
                    docs.rename(entry.id, cleanNewName)
                }
            }
            PaneBackend.FTP -> {
                requireFtpConnected(p)
                try {
                    ftpClient.renameEntry(p.ftpConfig, p.ftpDir, entry.name, cleanNewName, overwriteConfirmed)
                } catch (e: FtpClientException) {
                    throw mapFtpException(e)
                }
            }
        }
        p.selectedIds = emptySet()
        refreshPane(id)
        return cleanNewName
    }

    suspend fun deleteSelected(id: PaneId, onProgress: ((Float?, String) -> Unit)? = null): Int {
        val p = pane(id)
        if (p.selectedIds.isEmpty()) throw VfsException(VfsErrorKind.NO_SELECTION)
        val targets = p.entries.filter { it.id in p.selectedIds }
        if (targets.isEmpty()) throw VfsException(VfsErrorKind.NO_SELECTION)

        when (p.backend) {
            PaneBackend.LOCAL -> {
                for ((idx, item) in targets.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    onProgress?.invoke(idx.toFloat() / targets.size, item.name)
                    val target = resolveSafeLocal(item.id)
                    if (target.path == localRoot.path) {
                        throw VfsException(VfsErrorKind.OUTSIDE_ROOT)
                    }
                    deleteLocalRecursiveSafe(target)
                }
            }
            PaneBackend.SAF -> {
                val docs = requireDocuments()
                for ((idx, item) in targets.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    onProgress?.invoke(idx.toFloat() / targets.size, item.name)
                    if (!docs.delete(item.id)) {
                        throw VfsException(VfsErrorKind.TRANSFER_FAILED, detail = item.name)
                    }
                }
            }
            PaneBackend.FTP -> {
                requireFtpConnected(p)
                try {
                    ftpClient.deletePaths(p.ftpConfig, targets.map { it.id }) { done, total, name ->
                        val frac = if (total > 0) done.toFloat() / total else null
                        onProgress?.invoke(frac, name)
                    }
                } catch (e: FtpClientException) {
                    throw mapFtpException(e)
                }
            }
        }
        p.selectedIds = emptySet()
        refreshPane(id)
        if (pane(otherPane(id)).backend == p.backend) {
            runCatching { refreshPane(otherPane(id)) }
        }
        return targets.size
    }

    suspend fun inspectSelection(id: PaneId): SelectionProperties {
        val p = pane(id)
        if (p.selectedIds.isEmpty()) throw VfsException(VfsErrorKind.NO_SELECTION)
        val selected = p.entries.filter { it.id in p.selectedIds }
        if (selected.isEmpty()) throw VfsException(VfsErrorKind.NO_SELECTION)

        val single = selected.singleOrNull()
        var totalBytes = 0L
        for (entry in selected) {
            totalBytes += if (entry.isDirectory && p.backend == PaneBackend.LOCAL) {
                computeLocalTreeBytes(resolveSafeLocal(entry.id), maxFiles = 2000)
            } else {
                entry.sizeBytes
            }
        }

        val ext = single?.name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        val isPkg = single != null && !single.isDirectory && ext == "pkg"
        val isArchive = single != null && !single.isDirectory && ext in setOf("zip", "7z", "rar", "tar", "gz")

        var sha256: String? = null
        var zipAudit: ZipAuditSummary? = null

        if (single != null && !single.isDirectory && single.sizeBytes <= MAX_HASH_INSPECT_BYTES) {
            when (p.backend) {
                PaneBackend.LOCAL -> {
                    val file = resolveSafeLocal(single.id)
                    if (file.isFile) {
                        sha256 = computeStreamSha256(file.inputStream()).second
                        if (ext == "zip") {
                            zipAudit = file.inputStream().use(::auditZipStream)
                        }
                    }
                }
                PaneBackend.SAF -> {
                    val docs = requireDocuments()
                    sha256 = docs.open(single.id).use { computeStreamSha256(it).second }
                    if (ext == "zip") {
                        zipAudit = docs.open(single.id).use(::auditZipStream)
                    }
                }
                PaneBackend.FTP -> {
                    if (p.ftpConnected && single.sizeBytes <= MAX_FTP_HASH_INSPECT_BYTES) {
                        val tempInspect = File.createTempFile(".cdk_inspect_", ".tmp", localRoot)
                        try {
                            val outcome = ftpClient.downloadFileToStream(
                                config = p.ftpConfig,
                                remotePath = single.id,
                                maxBytes = MAX_FTP_HASH_INSPECT_BYTES,
                                openOutput = { FileOutputStream(tempInspect) },
                            )
                            sha256 = outcome.sha256Hex
                            if (ext == "zip") {
                                zipAudit = tempInspect.inputStream().use(::auditZipStream)
                            }
                        } finally {
                            tempInspect.delete()
                        }
                    }
                }
            }
        }

        val modifiedUtc = single?.modifiedEpochSec?.let { sec ->
            UTC_DISPLAY_FORMATTER.format(Instant.ofEpochSecond(sec).atZone(ZoneOffset.UTC))
        }

        return SelectionProperties(
            count = selected.size,
            singleName = single?.name,
            locationLabel = currentLocationLabel(id),
            isDirectory = single?.isDirectory ?: selected.all { it.isDirectory },
            isPkgFile = isPkg,
            isArchiveFile = isArchive,
            totalBytes = totalBytes,
            modifiedUtc = modifiedUtc,
            sha256Hex = sha256,
            zipAudit = zipAudit,
        )
    }

    /**
     * Copia ou move os itens selecionados de [fromId] para [toId].
     * Em `move = true`, cada item de origem só é removido DEPOIS que toda a sua árvore foi
     * gravada e criptograficamente/estruturalmente revalidada no destino.
     */
    suspend fun transferSelected(
        fromId: PaneId,
        toId: PaneId,
        move: Boolean,
        overwriteConfirmed: Boolean,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): TransferSummary {
        val srcPane = pane(fromId)
        val dstPane = pane(toId)
        if (srcPane.selectedIds.isEmpty()) throw VfsException(VfsErrorKind.NO_SELECTION)
        val selected = srcPane.entries.filter { it.id in srcPane.selectedIds }
        if (selected.isEmpty()) throw VfsException(VfsErrorKind.NO_SELECTION)

        ensureDestinationReady(dstPane)
        preventSameOrSubtreeTransfer(srcPane, dstPane, selected)

        val existingDestNames = listDestinationNames(dstPane)
        val conflicts = selected.map { it.name }.filter { it in existingDestNames }
        if (conflicts.isNotEmpty() && !overwriteConfirmed) {
            throw VfsException(
                kind = VfsErrorKind.NAME_CONFLICT,
                detail = conflicts.joinToString(", "),
                conflicts = conflicts,
            )
        }

        if (dstPane.backend == PaneBackend.LOCAL) {
            val estimatedBytes = selected.sumOf { item ->
                if (item.isDirectory && srcPane.backend == PaneBackend.LOCAL) {
                    computeLocalTreeBytes(resolveSafeLocal(item.id), maxFiles = 5000)
                } else {
                    item.sizeBytes.coerceAtLeast(0L)
                }
            }
            val free = freeSpaceProvider(dstPane.localDir)
            if (free < estimatedBytes + LOCAL_SPACE_SAFETY_MARGIN_BYTES) {
                throw VfsException(VfsErrorKind.INSUFFICIENT_SPACE)
            }
        }

        var filesCopied = 0
        var bytesVerified = 0L

        for ((index, entry) in selected.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress?.invoke(index.toFloat() / selected.size, entry.name)

            val itemOutcome = copySingleTreeVerified(
                srcPane = srcPane,
                entry = entry,
                dstTarget = currentDestinationHandle(dstPane),
                overwriteConfirmed = overwriteConfirmed,
                onProgress = { itemMsg ->
                    onProgress?.invoke(index.toFloat() / selected.size, itemMsg)
                },
            )
            filesCopied += itemOutcome.first
            bytesVerified += itemOutcome.second

            if (move) {
                removeVerifiedSourceEntry(srcPane, entry)
            }
        }

        srcPane.selectedIds = emptySet()
        refreshPane(fromId)
        refreshPane(toId)
        onProgress?.invoke(1f, "")

        return TransferSummary(
            itemsProcessed = selected.size,
            filesCopied = filesCopied,
            bytesVerified = bytesVerified,
            moved = move,
        )
    }

    private sealed interface DestHandle {
        data class Local(val dir: File) : DestHandle
        data class Saf(val uri: String) : DestHandle
        data class Ftp(val config: FtpEndpointConfig, val dir: String) : DestHandle
    }

    private fun currentDestinationHandle(dstPane: PaneState): DestHandle = when (dstPane.backend) {
        PaneBackend.LOCAL -> DestHandle.Local(resolveSafeLocal(dstPane.localDir.path))
        PaneBackend.SAF -> DestHandle.Saf(currentSafFolder(dstPane).uri)
        PaneBackend.FTP -> {
            requireFtpConnected(dstPane)
            DestHandle.Ftp(dstPane.ftpConfig, dstPane.ftpDir)
        }
    }

    private fun ensureDestinationReady(dstPane: PaneState) {
        when (dstPane.backend) {
            PaneBackend.LOCAL -> resolveSafeLocal(dstPane.localDir.path)
            PaneBackend.SAF -> currentSafFolder(dstPane)
            PaneBackend.FTP -> {
                requireFtpConnected(dstPane)
                try {
                    FtpFileClient.enforceConsolePathSafety(dstPane.ftpDir, writeAccess = true)
                } catch (e: FtpClientException) {
                    throw mapFtpException(e)
                }
            }
        }
    }

    private fun preventSameOrSubtreeTransfer(
        srcPane: PaneState,
        dstPane: PaneState,
        selected: List<VfsEntry>,
    ) {
        if (srcPane.backend != dstPane.backend) return
        when (srcPane.backend) {
            PaneBackend.LOCAL -> {
                val srcDir = resolveSafeLocal(srcPane.localDir.path)
                val dstDir = resolveSafeLocal(dstPane.localDir.path)
                if (srcDir.path == dstDir.path) {
                    throw VfsException(VfsErrorKind.SAME_DESTINATION)
                }
                for (item in selected) {
                    if (item.isDirectory) {
                        val itemFile = resolveSafeLocal(item.id)
                        if (dstDir.path == itemFile.path || dstDir.path.startsWith(itemFile.path + File.separator)) {
                            throw VfsException(VfsErrorKind.SAME_DESTINATION, detail = item.name)
                        }
                    }
                }
            }
            PaneBackend.SAF -> {
                val srcUri = currentSafFolder(srcPane).uri
                val dstUri = currentSafFolder(dstPane).uri
                if (srcUri == dstUri || selected.any { it.isDirectory && dstPane.safStack.any { c -> c.uri == it.id } }) {
                    throw VfsException(VfsErrorKind.SAME_DESTINATION)
                }
            }
            PaneBackend.FTP -> {
                val sameHost = srcPane.ftpConfig.host.trim().equals(dstPane.ftpConfig.host.trim(), ignoreCase = true) &&
                    srcPane.ftpConfig.port == dstPane.ftpConfig.port
                if (sameHost) {
                    if (srcPane.ftpDir == dstPane.ftpDir) {
                        throw VfsException(VfsErrorKind.SAME_DESTINATION)
                    }
                    for (item in selected) {
                        if (item.isDirectory && (dstPane.ftpDir == item.id || dstPane.ftpDir.startsWith("${item.id}/"))) {
                            throw VfsException(VfsErrorKind.SAME_DESTINATION, detail = item.name)
                        }
                    }
                }
            }
        }
    }

    private suspend fun listDestinationNames(dstPane: PaneState): Set<String> = when (dstPane.backend) {
        PaneBackend.LOCAL -> resolveSafeLocal(dstPane.localDir.path).listFiles().orEmpty()
            .mapTo(HashSet()) { it.name }
        PaneBackend.SAF -> requireDocuments().list(currentSafFolder(dstPane).uri)
            .mapTo(HashSet()) { it.name }
        PaneBackend.FTP -> try {
            ftpClient.listDirectory(dstPane.ftpConfig, dstPane.ftpDir).mapTo(HashSet()) { it.name }
        } catch (e: FtpClientException) {
            throw mapFtpException(e)
        }
    }

    private suspend fun copySingleTreeVerified(
        srcPane: PaneState,
        entry: VfsEntry,
        dstTarget: DestHandle,
        overwriteConfirmed: Boolean,
        depth: Int = 0,
        onProgress: (String) -> Unit,
    ): Pair<Int, Long> {
        if (depth > MAX_TREE_DEPTH) throw VfsException(VfsErrorKind.TRANSFER_FAILED, detail = entry.name)
        currentCoroutineContext().ensureActive()
        val cleanName = validateEntryName(entry.name)

        if (!entry.isDirectory) {
            onProgress(cleanName)
            val verifiedBytes = copySingleFileVerified(
                srcBackend = srcPane.backend,
                srcFtpConfig = srcPane.ftpConfig,
                srcEntryId = entry.id,
                expectedSourceSize = entry.sizeBytes,
                targetName = cleanName,
                dstTarget = dstTarget,
                overwriteConfirmed = overwriteConfirmed,
            )
            return 1 to verifiedBytes
        }

        val childDest = ensureChildDirectory(dstTarget, cleanName)
        val children = listChildrenOfSourceDirectory(srcPane, entry.id)
        var totalFiles = 0
        var totalBytes = 0L
        for (child in children) {
            val (f, b) = copySingleTreeVerified(
                srcPane = srcPane,
                entry = child,
                dstTarget = childDest,
                overwriteConfirmed = overwriteConfirmed,
                depth = depth + 1,
                onProgress = onProgress,
            )
            totalFiles += f
            totalBytes += b
        }
        return totalFiles to totalBytes
    }

    private suspend fun ensureChildDirectory(dstTarget: DestHandle, folderName: String): DestHandle = when (dstTarget) {
        is DestHandle.Local -> {
            val sub = resolveSafeLocal(File(dstTarget.dir, folderName).path)
            if (sub.isFile) {
                throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = folderName)
            }
            if (!sub.exists() && !sub.mkdirs()) {
                throw VfsException(VfsErrorKind.TRANSFER_FAILED, detail = folderName)
            }
            DestHandle.Local(sub)
        }
        is DestHandle.Saf -> {
            val docs = requireDocuments()
            val existing = docs.list(dstTarget.uri).firstOrNull { it.name == folderName }
            val subUri = when {
                existing == null -> docs.create(dstTarget.uri, folderName, directory = true)
                existing.directory -> existing.uri
                else -> throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = folderName)
            }
            DestHandle.Saf(subUri)
        }
        is DestHandle.Ftp -> {
            val targetPath = FtpFileClient.joinRemotePath(dstTarget.dir, folderName)
            try {
                val existing = ftpClient.listDirectory(dstTarget.config, dstTarget.dir)
                    .firstOrNull { it.name == folderName }
                if (existing != null && !existing.isDirectory) {
                    throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = folderName)
                }
                if (existing == null) {
                    ftpClient.createDirectory(dstTarget.config, dstTarget.dir, folderName)
                }
            } catch (e: FtpClientException) {
                throw mapFtpException(e)
            }
            DestHandle.Ftp(dstTarget.config, targetPath)
        }
    }

    private suspend fun listChildrenOfSourceDirectory(srcPane: PaneState, dirId: String): List<VfsEntry> =
        when (srcPane.backend) {
            PaneBackend.LOCAL -> listLocalDirectory(resolveSafeLocal(dirId))
            PaneBackend.SAF -> requireDocuments().list(dirId).map { doc ->
                VfsEntry(
                    id = doc.uri,
                    name = doc.name,
                    displayPath = doc.name,
                    isDirectory = doc.directory,
                    sizeBytes = if (doc.directory) 0L else doc.size.coerceAtLeast(0L),
                )
            }
            PaneBackend.FTP -> try {
                ftpClient.listDirectory(srcPane.ftpConfig, dirId).map { item ->
                    VfsEntry(
                        id = item.path,
                        name = item.name,
                        displayPath = item.path,
                        isDirectory = item.isDirectory,
                        sizeBytes = item.sizeBytes,
                        modifiedEpochSec = item.modifiedEpochSec,
                    )
                }
            } catch (e: FtpClientException) {
                throw mapFtpException(e)
            }
        }

    /**
     * Copia um único arquivo entre quaisquer dois backends, criando backup verificável em caso
     * de sobrescrita e revalidando SHA-256 + tamanho no destino antes de retornar.
     */
    private suspend fun copySingleFileVerified(
        srcBackend: PaneBackend,
        srcFtpConfig: FtpEndpointConfig,
        srcEntryId: String,
        expectedSourceSize: Long,
        targetName: String,
        dstTarget: DestHandle,
        overwriteConfirmed: Boolean,
    ): Long {
        // Caso a origem seja FTP e o destino não seja Local, fazemos ponte segura por arquivo temporário local
        // (evita carregar arquivos grandes em RAM e já captura o SHA-256 exato da origem).
        if (srcBackend == PaneBackend.FTP && dstTarget !is DestHandle.Local) {
            val bridge = File.createTempFile(".cdk_part_bridge_", ".tmp", localRoot)
            try {
                val dl = try {
                    ftpClient.downloadFileToStream(
                        config = srcFtpConfig,
                        remotePath = srcEntryId,
                        openOutput = { FileOutputStream(bridge) },
                    )
                } catch (e: FtpClientException) {
                    throw mapFtpException(e)
                }
                val (diskBytes, diskSha) = bridge.inputStream().use(::computeStreamSha256)
                if (diskBytes != dl.bytesTransferred || diskSha != dl.sha256Hex) {
                    throw VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = targetName)
                }
                return writeAndVerifyFromLocalSource(
                    openSource = { bridge.inputStream() },
                    knownSize = diskBytes,
                    targetName = targetName,
                    dstTarget = dstTarget,
                    overwriteConfirmed = overwriteConfirmed,
                )
            } finally {
                bridge.delete()
            }
        }

        if (srcBackend == PaneBackend.FTP && dstTarget is DestHandle.Local) {
            return downloadFtpToLocalVerified(
                srcFtpConfig = srcFtpConfig,
                remotePath = srcEntryId,
                destDir = dstTarget.dir,
                targetName = targetName,
                overwriteConfirmed = overwriteConfirmed,
            )
        }

        val openSource: () -> InputStream = when (srcBackend) {
            PaneBackend.LOCAL -> {
                val srcFile = resolveSafeLocal(srcEntryId)
                if (!srcFile.isFile) throw VfsException(VfsErrorKind.NOT_FOUND, detail = targetName)
                ({ srcFile.inputStream() })
            }
            PaneBackend.SAF -> {
                val docs = requireDocuments()
                ({ docs.open(srcEntryId) })
            }
            PaneBackend.FTP -> error("unreachable")
        }

        return writeAndVerifyFromLocalSource(
            openSource = openSource,
            knownSize = expectedSourceSize,
            targetName = targetName,
            dstTarget = dstTarget,
            overwriteConfirmed = overwriteConfirmed,
        )
    }

    private suspend fun downloadFtpToLocalVerified(
        srcFtpConfig: FtpEndpointConfig,
        remotePath: String,
        destDir: File,
        targetName: String,
        overwriteConfirmed: Boolean,
    ): Long {
        val cleanDestDir = resolveSafeLocal(destDir.path)
        val finalFile = resolveSafeLocal(File(cleanDestDir, targetName).path)
        if (finalFile.exists() && (!overwriteConfirmed || finalFile.isDirectory)) {
            throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = targetName, conflicts = listOf(targetName))
        }

        val token = shortToken()
        val tempFile = resolveSafeLocal(File(cleanDestDir, ".cdk_part_$token").path)
        try {
            val outcome = try {
                ftpClient.downloadFileToStream(
                    config = srcFtpConfig,
                    remotePath = remotePath,
                    openOutput = { FileOutputStream(tempFile) },
                )
            } catch (e: FtpClientException) {
                throw mapFtpException(e)
            }
            postWriteFaultInjector?.invoke(targetName, tempFile)

            val (verifiedBytes, verifiedSha) = tempFile.inputStream().use(::computeStreamSha256)
            if (verifiedBytes != outcome.bytesTransferred || verifiedSha != outcome.sha256Hex) {
                throw VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = targetName)
            }

            promoteLocalWithVerifiedBackup(
                tempFile = tempFile,
                finalFile = finalFile,
                expectedBytes = verifiedBytes,
                expectedSha256 = verifiedSha,
                overwriteConfirmed = overwriteConfirmed,
                token = token,
            )
            return verifiedBytes
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    private suspend fun writeAndVerifyFromLocalSource(
        openSource: () -> InputStream,
        knownSize: Long,
        targetName: String,
        dstTarget: DestHandle,
        overwriteConfirmed: Boolean,
    ): Long = when (dstTarget) {
        is DestHandle.Local -> {
            val cleanDestDir = resolveSafeLocal(dstTarget.dir.path)
            val finalFile = resolveSafeLocal(File(cleanDestDir, targetName).path)
            if (finalFile.exists() && (!overwriteConfirmed || finalFile.isDirectory)) {
                throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = targetName, conflicts = listOf(targetName))
            }

            val token = shortToken()
            val tempFile = resolveSafeLocal(File(cleanDestDir, ".cdk_part_$token").path)
            try {
                val (sourceBytes, sourceSha) = openSource().use { src ->
                    FileOutputStream(tempFile).use { fos ->
                        val pair = copyStreamComputingSha256(src, fos)
                        fos.flush()
                        runCatching { fos.fd.sync() }
                        pair
                    }
                }
                postWriteFaultInjector?.invoke(targetName, tempFile)

                val (diskBytes, diskSha) = tempFile.inputStream().use(::computeStreamSha256)
                if (diskBytes != sourceBytes || diskSha != sourceSha) {
                    throw VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = targetName)
                }

                promoteLocalWithVerifiedBackup(
                    tempFile = tempFile,
                    finalFile = finalFile,
                    expectedBytes = sourceBytes,
                    expectedSha256 = sourceSha,
                    overwriteConfirmed = overwriteConfirmed,
                    token = token,
                )
                sourceBytes
            } finally {
                if (tempFile.exists()) tempFile.delete()
            }
        }

        is DestHandle.Saf -> {
            val docs = requireDocuments()
            val existing = docs.list(dstTarget.uri).firstOrNull { it.name == targetName }
            if (existing != null && (!overwriteConfirmed || existing.directory)) {
                throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = targetName, conflicts = listOf(targetName))
            }

            val token = shortToken()
            val tempName = ".cdk_part_$token"
            val tempUri = docs.create(dstTarget.uri, tempName, directory = false)
            var promoted = false
            try {
                val (sourceBytes, sourceSha) = openSource().use { src ->
                    docs.writeNew(tempUri).use { out ->
                        copyStreamComputingSha256(src, out).also { out.flush() }
                    }
                }
                postWriteFaultInjector?.invoke(targetName, null)

                val (safBytes, safSha) = docs.open(tempUri).use(::computeStreamSha256)
                if (safBytes != sourceBytes || safSha != sourceSha) {
                    throw VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = targetName)
                }

                if (existing == null) {
                    docs.rename(tempUri, targetName)
                    promoted = true
                } else {
                    val backupName = ".cdk_bak_$token"
                    val backupUri = docs.rename(existing.uri, backupName)
                    try {
                        // Confirma que o backup permanece legível antes de promover.
                        docs.open(backupUri).use { it.read() }
                        val finalUri = docs.rename(tempUri, targetName)
                        val (postBytes, postSha) = docs.open(finalUri).use(::computeStreamSha256)
                        if (postBytes != sourceBytes || postSha != sourceSha) {
                            runCatching { docs.delete(finalUri) }
                            throw VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = targetName)
                        }
                        promoted = true
                    } catch (err: Throwable) {
                        runCatching { docs.rename(backupUri, targetName) }
                        throw if (err is VfsException) err
                        else VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = targetName, cause = err)
                    }
                    if (promoted) {
                        runCatching { docs.delete(backupUri) }
                    }
                }
                sourceBytes
            } finally {
                if (!promoted) {
                    runCatching { docs.delete(tempUri) }
                }
            }
        }

        is DestHandle.Ftp -> {
            val upload = try {
                ftpClient.uploadStreamVerified(
                    config = dstTarget.config,
                    targetDir = dstTarget.dir,
                    fileName = targetName,
                    expectedSize = knownSize,
                    overwriteConfirmed = overwriteConfirmed,
                    openInput = openSource,
                )
            } catch (e: FtpClientException) {
                throw mapFtpException(e)
            }
            postWriteFaultInjector?.invoke(targetName, null)

            if (upload.bytesSent <= ftpReadbackVerifyMaxBytes) {
                val readback = try {
                    ftpClient.downloadFileToStream(
                        config = dstTarget.config,
                        remotePath = upload.remotePath,
                        openOutput = { NullOutputStream },
                    )
                } catch (e: FtpClientException) {
                    throw VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = targetName, cause = e)
                }
                if (readback.bytesTransferred != upload.bytesSent || readback.sha256Hex != upload.sha256Hex) {
                    throw VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = targetName)
                }
            }
            upload.bytesSent
        }
    }

    private fun promoteLocalWithVerifiedBackup(
        tempFile: File,
        finalFile: File,
        expectedBytes: Long,
        expectedSha256: String,
        overwriteConfirmed: Boolean,
        token: String,
    ) {
        if (!finalFile.exists()) {
            moveFileAtomically(tempFile, finalFile)
        } else {
            if (!overwriteConfirmed || finalFile.isDirectory) {
                throw VfsException(VfsErrorKind.NAME_CONFLICT, detail = finalFile.name)
            }
            val originalBytes = finalFile.length()
            val backupFile = resolveSafeLocal(File(finalFile.parentFile ?: localRoot, ".cdk_bak_$token").path)
            moveFileAtomically(finalFile, backupFile)
            if (!backupFile.isFile || backupFile.length() != originalBytes) {
                runCatching { moveFileAtomically(backupFile, finalFile) }
                throw VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = finalFile.name)
            }
            try {
                moveFileAtomically(tempFile, finalFile)
                val (postBytes, postSha) = finalFile.inputStream().use(::computeStreamSha256)
                if (postBytes != expectedBytes || postSha != expectedSha256) {
                    throw VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = finalFile.name)
                }
            } catch (err: Throwable) {
                runCatching {
                    if (finalFile.exists()) finalFile.delete()
                    moveFileAtomically(backupFile, finalFile)
                }
                throw if (err is VfsException) err
                else VfsException(VfsErrorKind.COPY_VERIFY_FAILED, detail = finalFile.name, cause = err)
            }
            backupFile.delete()
        }
    }

    private suspend fun removeVerifiedSourceEntry(srcPane: PaneState, entry: VfsEntry) {
        when (srcPane.backend) {
            PaneBackend.LOCAL -> deleteLocalRecursiveSafe(resolveSafeLocal(entry.id))
            PaneBackend.SAF -> {
                if (!requireDocuments().delete(entry.id)) {
                    throw VfsException(VfsErrorKind.TRANSFER_FAILED, detail = entry.name)
                }
            }
            PaneBackend.FTP -> try {
                ftpClient.deletePaths(srcPane.ftpConfig, listOf(entry.id))
            } catch (e: FtpClientException) {
                throw mapFtpException(e)
            }
        }
    }

    private fun deleteLocalRecursiveSafe(target: File, depth: Int = 0) {
        if (depth > MAX_TREE_DEPTH) throw VfsException(VfsErrorKind.TRANSFER_FAILED, detail = target.name)
        if (Files.isSymbolicLink(target.toPath())) {
            Files.deleteIfExists(target.toPath())
            return
        }
        val clean = resolveSafeLocal(target.path)
        if (clean.path == localRoot.path) throw VfsException(VfsErrorKind.OUTSIDE_ROOT)
        if (clean.isDirectory) {
            for (child in clean.listFiles().orEmpty()) {
                deleteLocalRecursiveSafe(child, depth + 1)
            }
        }
        if (clean.exists() && !clean.delete()) {
            throw VfsException(VfsErrorKind.TRANSFER_FAILED, detail = clean.name)
        }
    }

    private fun computeLocalTreeBytes(target: File, maxFiles: Int): Long {
        var total = 0L
        var visited = 0
        fun walk(current: File) {
            if (visited >= maxFiles || Files.isSymbolicLink(current.toPath())) return
            if (current.isFile) {
                visited++
                total += current.length().coerceAtLeast(0L)
            } else if (current.isDirectory) {
                for (child in current.listFiles().orEmpty()) {
                    walk(child)
                    if (visited >= maxFiles) break
                }
            }
        }
        walk(target)
        return total
    }

    private suspend fun copyStreamComputingSha256(source: InputStream, sink: OutputStream): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = source.read(buf)
            if (n < 0) break
            if (n == 0) continue
            digest.update(buf, 0, n)
            sink.write(buf, 0, n)
            total += n
        }
        return total to digest.digest().toHexLower()
    }

    private fun computeStreamSha256(input: InputStream): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        input.use { src ->
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                if (n == 0) continue
                digest.update(buf, 0, n)
                total += n
            }
        }
        return total to digest.digest().toHexLower()
    }

    private fun moveFileAtomically(from: File, to: File) {
        try {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun requireDocuments(): ModuleDocuments =
        documents ?: throw VfsException(VfsErrorKind.SAF_NOT_CONFIGURED)

    private fun currentSafFolder(pane: PaneState): SafCrumb =
        pane.safStack.lastOrNull() ?: throw VfsException(VfsErrorKind.SAF_NOT_CONFIGURED)

    private fun requireFtpConnected(pane: PaneState) {
        if (!pane.ftpConnected || pane.ftpConfig.host.isBlank()) {
            throw VfsException(VfsErrorKind.FTP_NOT_CONNECTED)
        }
    }

    private fun mapFtpException(e: FtpClientException): VfsException = when (e.kind) {
        FtpFailureKind.NON_LOCAL_HOST -> VfsException(VfsErrorKind.NON_LOCAL_HOST, e.detail, cause = e)
        FtpFailureKind.PROTECTED_PATH -> VfsException(VfsErrorKind.PROTECTED_PATH, e.detail, cause = e)
        FtpFailureKind.INVALID_NAME -> VfsException(VfsErrorKind.INVALID_NAME, e.detail, cause = e)
        FtpFailureKind.INVALID_PATH -> VfsException(VfsErrorKind.OUTSIDE_ROOT, e.detail, cause = e)
        FtpFailureKind.AUTH_FAILED -> VfsException(VfsErrorKind.FTP_AUTH_FAILED, e.detail, cause = e)
        FtpFailureKind.INVALID_TARGET,
        FtpFailureKind.CONNECTION_FAILED,
        FtpFailureKind.PASV_HOST_MISMATCH,
        FtpFailureKind.TIMEOUT,
        -> VfsException(VfsErrorKind.FTP_CONNECT_FAILED, e.detail, cause = e)
        FtpFailureKind.NAME_CONFLICT -> VfsException(
            VfsErrorKind.NAME_CONFLICT,
            e.detail,
            conflicts = listOfNotNull(e.detail),
            cause = e,
        )
        FtpFailureKind.NOT_FOUND -> VfsException(VfsErrorKind.NOT_FOUND, e.detail, cause = e)
        FtpFailureKind.SIZE_MISMATCH, FtpFailureKind.ROLLBACK_FAILED ->
            VfsException(VfsErrorKind.COPY_VERIFY_FAILED, e.detail, cause = e)
        else -> VfsException(VfsErrorKind.TRANSFER_FAILED, e.detail, cause = e)
    }

    private data class PaneSnapshot(
        val backend: PaneBackend,
        val localDir: File,
        val safStack: List<SafCrumb>,
        val ftpConfig: FtpEndpointConfig,
        val ftpDir: String,
        val ftpConnected: Boolean,
        val entries: List<VfsEntry>,
        val selectedIds: Set<String>,
        val searchQuery: String,
        val sortField: FileSortField,
    ) {
        fun restoreInto(target: PaneState) {
            target.backend = backend
            target.localDir = localDir
            target.safStack.clear()
            target.safStack.addAll(safStack)
            target.ftpConfig = ftpConfig
            target.ftpDir = ftpDir
            target.ftpConnected = ftpConnected
            target.entries = entries
            target.selectedIds = selectedIds
            target.searchQuery = searchQuery
            target.sortField = sortField
        }

        companion object {
            fun capture(pane: PaneState): PaneSnapshot = PaneSnapshot(
                backend = pane.backend,
                localDir = pane.localDir,
                safStack = pane.safStack.toList(),
                ftpConfig = pane.ftpConfig,
                ftpDir = pane.ftpDir,
                ftpConnected = pane.ftpConnected,
                entries = pane.entries,
                selectedIds = pane.selectedIds,
                searchQuery = pane.searchQuery,
                sortField = pane.sortField,
            )
        }
    }

    private object NullOutputStream : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val MAX_TREE_DEPTH = 24
        private const val LOCAL_SPACE_SAFETY_MARGIN_BYTES = 512L * 1024L
        private const val MAX_HASH_INSPECT_BYTES = 128L * 1024L * 1024L
        private const val MAX_FTP_HASH_INSPECT_BYTES = 16L * 1024L * 1024L
        private const val DEFAULT_FTP_READBACK_VERIFY_MAX_BYTES = 32L * 1024L * 1024L
        private const val MAX_ZIP_ENTRIES_INSPECT = 20_000
        private const val MAX_ZIP_UNCOMPRESSED_INSPECT = 2L * 1024L * 1024L * 1024L

        private val UTC_DISPLAY_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

        fun validateEntryName(rawName: String): String {
            if (rawName.any { it < ' ' || it == '\u007F' }) {
                throw VfsException(VfsErrorKind.INVALID_NAME)
            }
            val clean = rawName.trim()
            if (
                clean.isEmpty() ||
                clean.length > 255 ||
                '/' in clean ||
                '\\' in clean ||
                clean == "." ||
                clean == ".." ||
                ".." in clean ||
                clean.startsWith(".cdk_part_") ||
                clean.startsWith(".cdk_bak_")
            ) {
                throw VfsException(VfsErrorKind.INVALID_NAME, detail = clean)
            }
            return clean
        }

        fun auditZipStream(rawInput: InputStream): ZipAuditSummary {
            return try {
                var count = 0
                var totalUncompressed = 0L
                val buf = ByteArray(16 * 1024)
                ZipInputStream(BufferedInputStream(rawInput), Charsets.UTF_8).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val name = entry.name
                        if (!isSafeArchiveEntryPath(name)) {
                            return ZipAuditSummary(isValid = false, entryCount = count, uncompressedBytes = totalUncompressed)
                        }
                        count++
                        if (count > MAX_ZIP_ENTRIES_INSPECT) {
                            return ZipAuditSummary(isValid = false, entryCount = count, uncompressedBytes = totalUncompressed)
                        }
                        while (true) {
                            val n = zip.read(buf)
                            if (n < 0) break
                            totalUncompressed += n
                            if (totalUncompressed > MAX_ZIP_UNCOMPRESSED_INSPECT) {
                                return ZipAuditSummary(isValid = false, entryCount = count, uncompressedBytes = totalUncompressed)
                            }
                        }
                        zip.closeEntry()
                    }
                }
                ZipAuditSummary(isValid = count > 0, entryCount = count, uncompressedBytes = totalUncompressed)
            } catch (_: Exception) {
                ZipAuditSummary(isValid = false, entryCount = 0, uncompressedBytes = 0L)
            }
        }

        internal fun isSafeArchiveEntryPath(entryPath: String): Boolean {
            val clean = entryPath.removeSuffix("/")
            if (clean.isEmpty() || clean.length > 512) return false
            if (clean.startsWith("/") || '\\' in clean || ':' in clean) return false
            if (clean.any { it < ' ' || it == '\u007F' }) return false
            return clean.split('/').none { it.isEmpty() || it == "." || it == ".." }
        }

        fun otherPane(id: PaneId): PaneId = if (id == PaneId.A) PaneId.B else PaneId.A

        private fun shortToken(): String = UUID.randomUUID().toString().replace("-", "").take(12)
    }
}
