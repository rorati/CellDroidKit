package dev.celldroid.themeeditor

import dev.celldroid.api.AuditCheckItem
import dev.celldroid.api.DiffSlotEntry
import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.UiSeverity
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.Json

/**
 * Pilha imutável de Desfazer / Refazer com retenção de limite fixo e coalescência opcional
 * por chave de campo (ex.: digitação rápida nos metadados do tema).
 */
class ThemeHistoryStack(private val maxSteps: Int = 40) {
    private val undoStack = ArrayDeque<HistoryEntry>()
    private val redoStack = ArrayDeque<HistoryEntry>()

    private data class HistoryEntry(
        val state: ThemeProjectState,
        val coalesceKey: String? = null,
    )

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoCount: Int get() = undoStack.size
    val redoCount: Int get() = redoStack.size

    fun clear() {
        undoStack.clear()
        redoStack.clear()
    }

    fun recordBeforeChange(previous: ThemeProjectState, coalesceKey: String? = null) {
        redoStack.clear()
        if (coalesceKey != null && undoStack.lastOrNull()?.coalesceKey == coalesceKey) {
            // Mantém o estado anterior ao primeiro caractere digitado naquele mesmo campo.
            return
        }
        if (undoStack.lastOrNull()?.state == previous) return
        if (undoStack.size >= maxSteps) {
            undoStack.removeFirst()
        }
        undoStack.addLast(HistoryEntry(previous, coalesceKey))
    }

    fun undo(current: ThemeProjectState): ThemeProjectState? {
        val prev = undoStack.removeLastOrNull() ?: return null
        if (redoStack.size >= maxSteps) redoStack.removeFirst()
        redoStack.addLast(HistoryEntry(current, coalesceKey = null))
        return prev.state
    }

    fun redo(current: ThemeProjectState): ThemeProjectState? {
        val next = redoStack.removeLastOrNull() ?: return null
        if (undoStack.size >= maxSteps) undoStack.removeFirst()
        undoStack.addLast(HistoryEntry(current, coalesceKey = null))
        return next.state
    }
}

/**
 * Persistência atômica de rascunhos locais (`.p3tproj` / diretórios em `<workDir>/drafts/<id>`),
 * detecção de projetos interrompidos (`.saving.lock` ou `manifest.json.tmp` pendente)
 * e recuperação verificada com diagnóstico de recursos ausentes.
 */
class ThemeDraftStore(private val workspaceRoot: File) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    val draftsRoot: File get() = File(workspaceRoot, "drafts")

    fun saveDraft(
        project: ThemeProjectState,
        blobResolver: (ThemeAssetSlot) -> ByteArray?,
        draftIdOverride: String? = null,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): ThemeDraftSummary {
        val draftId = P3tCxmlEngine.sanitizeToken(draftIdOverride ?: project.projectId)
            .ifBlank { "draft_${nowEpochMs}" }
        val draftDir = resolveDraftDir(draftId)
        val blobsDir = File(draftDir, BLOBS_DIR)
        Files.createDirectories(blobsDir.toPath())

        val lockFile = File(draftDir, SAVING_LOCK_FILE)
        val tempManifestFile = File(draftDir, MANIFEST_TMP_FILE)
        val finalManifestFile = File(draftDir, MANIFEST_FILE)
        val exportedProjFile = File(draftDir, "$draftId.p3tproj")

        Files.write(
            lockFile.toPath(),
            nowEpochMs.toString().toByteArray(Charsets.UTF_8),
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )

        val digests = LinkedHashMap<String, String>()
        for (slot in project.assets) {
            val bytes = blobResolver(slot)
            if (bytes != null && bytes.isNotEmpty()) {
                P3tCxmlEngine.writeBlobSafely(blobsDir, slot.blobFileName, bytes)
                digests[slot.blobFileName] = ThemeAssetValidator.sha256Hex(bytes)
            }
            val origName = slot.originalBlobFileName
            if (origName != null && origName != slot.blobFileName && origName !in digests) {
                val origFile = findProjectBlobFile(project.projectId, origName)
                if (origFile != null && origFile.isFile) {
                    val origBytes = origFile.readBytes()
                    P3tCxmlEngine.writeBlobSafely(blobsDir, origName, origBytes)
                    digests[origName] = ThemeAssetValidator.sha256Hex(origBytes)
                }
            }
        }

        val manifest = ThemeDraftManifest(
            schemaVersion = 1,
            draftId = draftId,
            savedAtEpochMs = nowEpochMs,
            state = project,
            blobDigests = digests,
        )
        val serialized = json.encodeToString(ThemeDraftManifest.serializer(), manifest).toByteArray(Charsets.UTF_8)
        Files.write(
            tempManifestFile.toPath(),
            serialized,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        try {
            Files.move(
                tempManifestFile.toPath(),
                finalManifestFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Exception) {
            Files.move(tempManifestFile.toPath(), finalManifestFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        Files.write(
            exportedProjFile.toPath(),
            serialized,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        lockFile.delete()

        return inspectDraftDirectory(draftDir)
            ?: throw IOException("Não foi possível confirmar o rascunho salvo: $draftId")
    }

    fun listDrafts(): List<ThemeDraftSummary> {
        val root = draftsRoot
        if (!root.isDirectory) return emptyList()
        return root.listFiles().orEmpty()
            .filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
            .mapNotNull(::inspectDraftDirectory)
            .sortedByDescending { it.savedAtEpochMs }
    }

    fun findInterruptedDrafts(): List<ThemeDraftSummary> =
        listDrafts().filter { it.health == DraftHealthStatus.INTERRUPTED }

    fun loadOrRecoverDraft(draftIdOrPath: String): ThemeProjectState {
        val draftDir = resolveDraftFromIdOrPath(draftIdOrPath)
        val manifest = readManifestForRecovery(draftDir)
        val draftBlobsDir = File(draftDir, BLOBS_DIR)
        val activeProjectBlobsDir = P3tCxmlEngine.prepareProjectBlobsDir(workspaceRoot, manifest.state.projectId)

        val recoveredAssets = manifest.state.assets.map { slot ->
            val currentFile = File(draftBlobsDir, slot.blobFileName)
            val expectedSha = manifest.blobDigests[slot.blobFileName] ?: slot.currentSha256
            val currentBytes = readVerifiedBlobOrNull(currentFile, expectedSha)

            if (currentBytes != null) {
                P3tCxmlEngine.writeBlobSafely(activeProjectBlobsDir, slot.blobFileName, currentBytes)
                val origName = slot.originalBlobFileName
                if (origName != null && origName != slot.blobFileName) {
                    val origFile = File(draftBlobsDir, origName)
                    val origBytes = readVerifiedBlobOrNull(origFile, manifest.blobDigests[origName] ?: slot.originalSha256)
                    if (origBytes != null) {
                        P3tCxmlEngine.writeBlobSafely(activeProjectBlobsDir, origName, origBytes)
                    }
                }
                val restoredState = if (slot.state == ThemeAssetState.MISSING) {
                    if (slot.originalSha256 != null && slot.originalSha256 == expectedSha) {
                        ThemeAssetState.ORIGINAL
                    } else {
                        ThemeAssetState.MODIFIED
                    }
                } else {
                    slot.state
                }
                slot.copy(
                    sizeBytes = currentBytes.size,
                    currentSha256 = ThemeAssetValidator.sha256Hex(currentBytes),
                    state = restoredState,
                )
            } else {
                // Fallback: se o blob editado foi corrompido na interrupção mas o original está íntegro, recupera o original!
                val origName = slot.originalBlobFileName
                val origFile = if (origName != null) File(draftBlobsDir, origName) else null
                val origBytes = if (origFile != null) {
                    readVerifiedBlobOrNull(origFile, manifest.blobDigests[origName] ?: slot.originalSha256)
                } else {
                    null
                }
                if (origName != null && origBytes != null) {
                    P3tCxmlEngine.writeBlobSafely(activeProjectBlobsDir, origName, origBytes)
                    val sha = ThemeAssetValidator.sha256Hex(origBytes)
                    slot.copy(
                        blobFileName = origName,
                        sizeBytes = origBytes.size,
                        currentSha256 = sha,
                        state = ThemeAssetState.ORIGINAL,
                    )
                } else {
                    slot.copy(
                        sizeBytes = 0,
                        currentSha256 = "",
                        state = ThemeAssetState.MISSING,
                    )
                }
            }
        }

        val recoveredProject = manifest.state.copy(
            origin = ThemeProjectOrigin.DRAFT,
            assets = recoveredAssets,
            selectedSlotId = manifest.state.selectedSlotId?.takeIf { id -> recoveredAssets.any { it.slotId == id } }
                ?: recoveredAssets.firstOrNull()?.slotId,
        )

        // Se estava marcado como interrompido, limpa o marcador temporário após recuperar o manifesto válido.
        val lockFile = File(draftDir, SAVING_LOCK_FILE)
        val tmpFile = File(draftDir, MANIFEST_TMP_FILE)
        val finalFile = File(draftDir, MANIFEST_FILE)
        if (!finalFile.isFile && tmpFile.isFile) {
            runCatching { Files.move(tmpFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } else if (finalFile.isFile && tmpFile.isFile) {
            tmpFile.delete()
        }
        lockFile.delete()

        return recoveredProject
    }

    fun deleteDraft(draftId: String): Boolean {
        val dir = resolveDraftDir(draftId)
        if (!dir.exists() || Files.isSymbolicLink(dir.toPath())) return false
        return dir.deleteRecursively()
    }

    fun resolveProjectBlobFile(projectId: String, blobFileName: String): File {
        val blobsDir = P3tCxmlEngine.prepareProjectBlobsDir(workspaceRoot, projectId)
        val safeName = P3tCxmlEngine.sanitizeOutputFileName(blobFileName, fallback = "missing.bin")
        val target = File(blobsDir.canonicalFile, safeName).canonicalFile
        require(target.parentFile == blobsDir.canonicalFile) { "Caminho de blob fora do projeto" }
        return target
    }

    fun readProjectBlobOrNull(projectId: String, slot: ThemeAssetSlot): ByteArray? {
        if (slot.state == ThemeAssetState.MISSING || slot.blobFileName.isBlank()) return null
        val file = resolveProjectBlobFile(projectId, slot.blobFileName)
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    // ------------------------------------------------------------------------- Internals

    private fun findProjectBlobFile(projectId: String, blobName: String): File? =
        runCatching { resolveProjectBlobFile(projectId, blobName) }.getOrNull()?.takeIf { it.isFile }

    private fun resolveDraftDir(draftId: String): File {
        val safe = P3tCxmlEngine.sanitizeToken(draftId)
        require(safe.isNotEmpty()) { "Identificador de rascunho inválido" }
        Files.createDirectories(draftsRoot.toPath())
        val base = draftsRoot.canonicalFile
        val target = File(base, safe).canonicalFile
        require(target.parentFile == base) { "Diretório de rascunho inválido" }
        return target
    }

    private fun resolveDraftFromIdOrPath(draftIdOrPath: String): File {
        val candidate = File(draftIdOrPath)
        if (candidate.isAbsolute) {
            return when {
                candidate.isDirectory -> candidate.canonicalFile
                candidate.isFile && (candidate.extension.equals("p3tproj", ignoreCase = true) || candidate.name.startsWith("manifest.json")) ->
                    requireNotNull(candidate.canonicalFile.parentFile) { "Diretório pai do rascunho ausente" }
                else -> throw IOException("Rascunho não encontrado em: $draftIdOrPath")
            }
        }
        val dir = resolveDraftDir(draftIdOrPath)
        if (!dir.isDirectory) throw IOException("Rascunho não encontrado: $draftIdOrPath")
        return dir
    }

    private fun inspectDraftDirectory(dir: File): ThemeDraftSummary? {
        val lockExists = File(dir, SAVING_LOCK_FILE).exists()
        val tmpExists = File(dir, MANIFEST_TMP_FILE).isFile
        val manifest = runCatching { readManifestForRecovery(dir) }.getOrNull() ?: return null
        val blobsDir = File(dir, BLOBS_DIR)
        val hasMissingOrCorruptBlob = manifest.state.assets.any { slot ->
            slot.state == ThemeAssetState.MISSING ||
                readVerifiedBlobOrNull(
                    File(blobsDir, slot.blobFileName),
                    manifest.blobDigests[slot.blobFileName] ?: slot.currentSha256,
                ) == null
        }
        val health = when {
            lockExists || tmpExists -> DraftHealthStatus.INTERRUPTED
            hasMissingOrCorruptBlob -> DraftHealthStatus.MISSING_ASSETS
            else -> DraftHealthStatus.CLEAN
        }
        return ThemeDraftSummary(
            draftId = manifest.draftId.ifBlank { dir.name },
            themeName = manifest.state.metadata.name.ifBlank { dir.name },
            version = manifest.state.metadata.version,
            assetCount = manifest.state.assets.size,
            savedAtEpochMs = manifest.savedAtEpochMs,
            health = health,
            directoryPath = dir.canonicalPath,
        )
    }

    private fun readManifestForRecovery(dir: File): ThemeDraftManifest {
        val candidates = listOfNotNull(
            File(dir, MANIFEST_FILE).takeIf { it.isFile },
            File(dir, MANIFEST_TMP_FILE).takeIf { it.isFile },
            dir.listFiles().orEmpty().firstOrNull { it.isFile && it.extension.equals("p3tproj", ignoreCase = true) },
        )
        for (file in candidates) {
            val parsed = runCatching {
                json.decodeFromString(ThemeDraftManifest.serializer(), file.readText(Charsets.UTF_8))
            }.getOrNull()
            if (parsed != null) return parsed
        }
        throw IOException("Manifesto do rascunho ausente ou corrompido em ${dir.name}")
    }

    private fun readVerifiedBlobOrNull(file: File, expectedSha256: String?): ByteArray? {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        if (!expectedSha256.isNullOrBlank()) {
            val actual = ThemeAssetValidator.sha256Hex(bytes)
            if (!actual.equals(expectedSha256, ignoreCase = true)) return null
        }
        return bytes
    }

    companion object {
        const val MANIFEST_FILE = "manifest.json"
        const val MANIFEST_TMP_FILE = "manifest.json.tmp"
        const val SAVING_LOCK_FILE = ".saving.lock"
        const val BLOBS_DIR = "blobs"
    }
}

data class ProjectAuditReport(
    val checks: List<AuditCheckItem>,
    val diffs: List<DiffSlotEntry>,
    val hasBlockingErrors: Boolean,
)

object ThemeProjectAuditor {
    fun audit(
        project: ThemeProjectState,
        blobResolver: (ThemeAssetSlot) -> ByteArray?,
        strings: HostStringProvider,
    ): ProjectAuditReport {
        val checks = ArrayList<AuditCheckItem>()
        val diffs = ArrayList<DiffSlotEntry>()
        var blocking = false

        // 1. Metadados
        val metaErrors = project.metadata.validate()
        if (metaErrors.isEmpty()) {
            checks += AuditCheckItem(
                id = "meta_ok",
                label = strings.get("val.metaOk"),
                detail = "${project.metadata.name} · v${project.metadata.version}",
                severity = UiSeverity.SUCCESS,
            )
        } else {
            blocking = true
            for ((field, errKey) in metaErrors) {
                checks += AuditCheckItem(
                    id = "meta_$field",
                    label = strings.get("meta.$field"),
                    detail = strings.get(errKey),
                    severity = UiSeverity.ERROR,
                )
            }
        }

        // 2. Cobertura de categorias principais
        if (project.assets.none { it.category == ThemeAssetCategory.ICON }) {
            checks += AuditCheckItem(
                id = "warn_no_icons",
                label = strings.get("val.noIconsWarn"),
                severity = UiSeverity.WARNING,
            )
        }
        if (project.assets.none { it.category == ThemeAssetCategory.BACKGROUND }) {
            checks += AuditCheckItem(
                id = "warn_no_bg",
                label = strings.get("val.noBgWarn"),
                severity = UiSeverity.WARNING,
            )
        }

        // 3. Validação individual de cada recurso
        for (slot in project.assets) {
            val bytes = blobResolver(slot)
            if (bytes == null || bytes.isEmpty() || slot.state == ThemeAssetState.MISSING) {
                blocking = true
                checks += AuditCheckItem(
                    id = "missing_${slot.slotId}",
                    label = slot.displayName,
                    detail = strings.get("val.missingAssetError"),
                    severity = UiSeverity.ERROR,
                )
                continue
            }
            val valReport = ThemeAssetValidator.validate(
                bytes = bytes,
                category = slot.category,
                attrName = slot.attrName,
                isOriginalUntouched = slot.state == ThemeAssetState.ORIGINAL,
            )
            if (valReport.hasBlockingError) blocking = true
            for (issue in valReport.issues) {
                // Na auditoria geral, consolida avisos/erros e mantém 1 resumo positivo de formato/alfa se limpo.
                if (issue.severity != UiSeverity.SUCCESS || issue.id == "format") {
                    checks += AuditCheckItem(
                        id = "asset_${slot.slotId}_${issue.id}",
                        label = "${slot.displayName} · ${strings.get(issue.messageKey)}",
                        detail = issue.detail,
                        severity = issue.severity,
                    )
                }
            }
        }

        // 4. Diferenças entre original e estado atual do projeto
        val origMeta = project.originalMetadata
        val currMeta = project.metadata
        fun checkMetaDiff(fieldKey: String, before: String, after: String) {
            if (before != after) {
                diffs += DiffSlotEntry(
                    path = "info/@$fieldKey",
                    status = "MODIFIED",
                    leftSummary = before.ifBlank { "—" },
                    rightSummary = after.ifBlank { "—" },
                )
            }
        }
        checkMetaDiff("name", origMeta.name, currMeta.name)
        checkMetaDiff("author", origMeta.author, currMeta.author)
        checkMetaDiff("version", origMeta.version, currMeta.version)
        checkMetaDiff("genre", origMeta.genre, currMeta.genre)
        checkMetaDiff("comment", origMeta.comment, currMeta.comment)
        checkMetaDiff("url", origMeta.url, currMeta.url)

        for (slot in project.assets) {
            when (slot.state) {
                ThemeAssetState.ADDED -> {
                    diffs += DiffSlotEntry(
                        path = "${slot.elementTag}/${slot.displayName}",
                        status = "ADDED",
                        leftSummary = "—",
                        rightSummary = "${slot.formatKind} · ${slot.sizeBytes} B · ${slot.currentSha256.take(10)}",
                    )
                }
                ThemeAssetState.MODIFIED -> {
                    diffs += DiffSlotEntry(
                        path = "${slot.elementTag}/${slot.displayName}",
                        status = "MODIFIED",
                        leftSummary = (slot.originalStoredFileName ?: slot.displayName) +
                            (slot.originalSha256?.let { " · ${it.take(10)}" }.orEmpty()),
                        rightSummary = "${slot.formatKind} · ${slot.sizeBytes} B · ${slot.currentSha256.take(10)}",
                    )
                }
                ThemeAssetState.MISSING -> {
                    diffs += DiffSlotEntry(
                        path = "${slot.elementTag}/${slot.displayName}",
                        status = "REMOVED",
                        leftSummary = slot.originalSha256?.take(10).orEmpty(),
                        rightSummary = strings.get("assets.stateMissing"),
                    )
                }
                ThemeAssetState.ORIGINAL -> Unit
            }
        }

        for (removedName in project.removedOriginalNames) {
            diffs += DiffSlotEntry(
                path = removedName,
                status = "REMOVED",
                leftSummary = strings.get("assets.stateOriginal"),
                rightSummary = "—",
            )
        }

        return ProjectAuditReport(
            checks = checks,
            diffs = diffs,
            hasBlockingErrors = blocking,
        )
    }
}
