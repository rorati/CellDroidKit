package dev.celldroid.kit.data

import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.FselfExtractor
import dev.celldroid.core.self.SelfFormatException
import dev.celldroid.core.self.SelfInspector
import dev.celldroid.core.self.SelfSignOptions
import dev.celldroid.core.self.SelfSignerEngine
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPatchTransforms
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.isokit.FAT32_ISO_SPLIT_SIZE
import dev.celldroid.isokit.IsoBuildOptions
import dev.celldroid.isokit.IsoBuildResult
import dev.celldroid.isokit.IsoBuilder
import dev.celldroid.isokit.IsoFolderEntry
import dev.celldroid.isokit.IsoFolderValidator
import kotlinx.coroutines.CancellationException
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class GamePatcherOptions(
    val targetSystemVersion: String = SfoTemplateFactory.DEFAULT_SYSTEM_VERSION,
    val resignExecutables: Boolean = false,
    val includeSelfAndSprx: Boolean = true,
    val preferredSelfType: String? = null,
    val backupDir: File? = null,
)

data class GamePatcherResult(
    val gameFolder: File,
    val backupZipFile: File,
    val sfoFile: File,
    val previousSystemVersion: String?,
    val updatedSystemVersion: String,
    val sfoModified: Boolean,
    val resignedFiles: Int,
    val resignedPaths: List<String>,
    val skippedExecutables: List<String>,
    val missingSigningKeys: Boolean,
    val warnings: List<String>,
)

data class BatchIsoRequest(
    val sourceDir: File,
    val outputFile: File,
    val splitFat32: Boolean = false,
    val maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    val volumeIdOverride: String? = null,
    val options: IsoBuildOptions = IsoBuildOptions(),
)

data class BatchIsoItemResult(
    val request: BatchIsoRequest,
    val result: IsoBuildResult?,
    val errorMessage: String?,
) {
    val succeeded: Boolean get() = result != null && errorMessage == null
}

/**
 * Delegado de patch de pastas de jogo (com backup ZIP prévio e reassinatura opcional via cofre
 * do usuário) e fila sequencial de criação de ISOs em lote com isolamento de falhas por item.
 */
internal class IsoGamePatcherDelegate(
    private val runtime: WorkspaceRuntime,
    private val userKeyVault: UserKeyVault? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun patchGameFolder(
        gameFolder: File,
        options: GamePatcherOptions = GamePatcherOptions(),
        keyVaultOverride: UserKeyVault? = null,
    ): GamePatcherResult = runtime.runGovernedTask(
        title = "Aplicar patch na pasta de jogo",
        detail = gameFolder.name,
        stage = TaskStage.PREPARING,
        outputPath = gameFolder.absolutePath,
        source = "ISO Tools",
    ) { listener, token ->
        checkSafePathLocal(gameFolder)
        require(gameFolder.isDirectory) { "Pasta de jogo não encontrada: ${gameFolder.name}" }
        val targetVersion = options.targetSystemVersion.trim()
        require(SfoPatchTransforms.isValidSystemVersion(targetVersion)) {
            "Versão mínima de sistema inválida: ${options.targetSystemVersion}"
        }
        token.throwIfCancelled()

        val validation = IsoFolderValidator.validate(gameFolder)
        if (!validation.isValid || validation.sfo == null) {
            throw IllegalArgumentException(
                "Pasta de jogo inválida: ${validation.errors.joinToString("; ").ifBlank { "PARAM.SFO ausente" }}",
            )
        }

        val sfoEntry = findSfoEntry(validation.entries)
            ?: throw IllegalArgumentException("Arquivo PARAM.SFO não encontrado na pasta de jogo.")
        val ebootEntry = findEbootEntry(validation.entries)
            ?: throw IllegalArgumentException("Executável EBOOT.BIN obrigatório ausente na pasta de jogo.")

        val optionalModules = if (options.includeSelfAndSprx) {
            validation.entries.filter { entry ->
                !entry.isDirectory &&
                    entry !== ebootEntry &&
                    (entry.relPath.endsWith(".self", ignoreCase = true) ||
                        entry.relPath.endsWith(".sprx", ignoreCase = true))
            }
        } else {
            emptyList()
        }
        val executableCandidates = listOf(ebootEntry) + optionalModules

        val warnings = mutableListOf<String>()
        val activeVault = keyVaultOverride ?: userKeyVault
        val loadedKeySet = if (options.resignExecutables) activeVault?.load() else null
        try {
            val hasSigningKeys = loadedKeySet?.findSelfSigningKey(options.preferredSelfType) != null
            val missingSigningKeys = options.resignExecutables && !hasSigningKeys
            if (missingSigningKeys) {
                warnings += "Cofre do usuário sem chaves de assinatura SELF válidas; executáveis preservados sem alteração."
            }

            // Prepara o novo PARAM.SFO em memória antes de modificar qualquer arquivo em disco.
            checkSafePathLocal(sfoEntry.file)
            val originalSfoBytes = sfoEntry.file.readBytes()
            val originalDoc = SfoParser.parse(originalSfoBytes)
            val previousVersion = originalDoc.systemVer
            val patchedDoc = SfoPatchTransforms.clampMinSystemVersion(originalDoc, targetVersion)
            val patchedSfoBytes = SfoWriter.write(patchedDoc)
            val updatedVersion = patchedDoc.systemVer ?: targetVersion
            val sfoModified = !originalSfoBytes.contentEquals(patchedSfoBytes)

            val entriesToBackup = if (options.resignExecutables && hasSigningKeys) {
                listOf(sfoEntry) + executableCandidates
            } else {
                listOf(sfoEntry)
            }
            val backupTargetDir = options.backupDir ?: gameFolder.absoluteFile.parentFile ?: gameFolder.absoluteFile
            checkSafePathLocal(backupTargetDir)
            if (!backupTargetDir.exists() && !backupTargetDir.mkdirs()) {
                throw IOException("Não foi possível criar a pasta de backup: ${backupTargetDir.name}")
            }
            val backupTotalBytes = entriesToBackup.sumOf { it.file.length() }
            runtime.ensureFreeSpace(backupTargetDir, backupTotalBytes + BACKUP_OVERHEAD_BYTES)

            // 1) Cria backup ZIP com timestamp via CREATE_NEW antes de substituir qualquer arquivo.
            val backupZipFile = allocateBackupZipFile(backupTargetDir, gameFolder.name)
            createBackupZip(
                entries = entriesToBackup,
                backupZipFile = backupZipFile,
                totalBytes = backupTotalBytes,
                listener = listener,
                cancellation = token,
            )

            // 2) Substitui PARAM.SFO de forma atômica após o backup estar consolidado.
            token.throwIfCancelled()
            if (sfoModified) {
                writeBytesAtomically(sfoEntry.file, patchedSfoBytes)
            }

            // 3) Reassina executáveis SOMENTE se o cofre do usuário forneceu chaves válidas.
            val resignedPaths = mutableListOf<String>()
            val skippedExecutables = mutableListOf<String>()
            if (options.resignExecutables && hasSigningKeys) {
                val signer = SelfSignerEngine(governor = runtime.configuredGovernor())
                val signOptions = SelfSignOptions(
                    contentId = patchedDoc.getString("CONTENT_ID"),
                    preferredSelfType = options.preferredSelfType,
                )
                for ((idx, execEntry) in executableCandidates.withIndex()) {
                    token.throwIfCancelled()
                    checkSafePathLocal(execEntry.file)
                    val inspection = runCatching {
                        SelfInspector.inspectFile(execEntry.file, engine = runtime.engine())
                    }.getOrNull()
                    val outcome = runCatching {
                        when (inspection?.kind) {
                            BinaryKind.ELF64 -> {
                                signer.signElfToSelf(
                                    inputElf = execEntry.file,
                                    outputSelf = execEntry.file,
                                    keySet = loadedKeySet,
                                    options = signOptions,
                                    listener = listener,
                                    cancellation = token,
                                )
                                true
                            }
                            BinaryKind.SELF -> {
                                signer.resignSelf(
                                    inputSelf = execEntry.file,
                                    outputSelf = execEntry.file,
                                    keySet = loadedKeySet,
                                    options = signOptions,
                                    listener = listener,
                                    cancellation = token,
                                )
                                true
                            }
                            BinaryKind.FSELF -> {
                                val siblingDir = execEntry.file.absoluteFile.parentFile
                                    ?: throw IOException("Pasta pai inválida para ${execEntry.relPath}")
                                val tmpElf = File.createTempFile(".cdk_fself_", ".elf", siblingDir)
                                try {
                                    FselfExtractor.extractFile(execEntry.file, tmpElf)
                                    signer.signElfToSelf(
                                        inputElf = tmpElf,
                                        outputSelf = execEntry.file,
                                        keySet = loadedKeySet,
                                        options = signOptions,
                                        listener = listener,
                                        cancellation = token,
                                    )
                                } finally {
                                    tmpElf.delete()
                                }
                                true
                            }
                            else -> false
                        }
                    }
                    if (outcome.isSuccess && outcome.getOrNull() == true) {
                        resignedPaths += execEntry.relPath
                    } else {
                        val err = outcome.exceptionOrNull()
                        if (err is TaskCancelledException || err is CancellationException) throw err
                        skippedExecutables += execEntry.relPath
                        val reason = when (err) {
                            is SelfFormatException, is SecurityException, is IllegalStateException -> err.message
                            null -> "formato binário não reconhecido"
                            else -> err.message
                        } ?: "incompatível com as chaves atuais"
                        warnings += "Ignorado ${execEntry.relPath}: $reason"
                    }
                    listener.onProgress(
                        TaskProgress(
                            stage = TaskStage.SIGNING,
                            bytesProcessed = (idx + 1).toLong(),
                            totalBytes = executableCandidates.size.toLong(),
                            currentItem = execEntry.relPath,
                            itemsProcessed = idx + 1,
                            totalItems = executableCandidates.size,
                        ),
                    )
                }
            }

            listener.onProgress(
                TaskProgress(
                    stage = TaskStage.FINALIZING,
                    bytesProcessed = backupTotalBytes,
                    totalBytes = backupTotalBytes,
                    currentItem = gameFolder.name,
                    itemsProcessed = entriesToBackup.size,
                    totalItems = entriesToBackup.size,
                ),
            )
            GamePatcherResult(
                gameFolder = gameFolder,
                backupZipFile = backupZipFile,
                sfoFile = sfoEntry.file,
                previousSystemVersion = previousVersion,
                updatedSystemVersion = updatedVersion,
                sfoModified = sfoModified,
                resignedFiles = resignedPaths.size,
                resignedPaths = resignedPaths,
                skippedExecutables = skippedExecutables,
                missingSigningKeys = missingSigningKeys,
                warnings = warnings,
            )
        } finally {
            loadedKeySet?.clear()
        }
    }

    suspend fun buildIsosBatch(
        requests: List<BatchIsoRequest>,
    ): List<BatchIsoItemResult> {
        if (requests.isEmpty()) return emptyList()
        return runtime.runGovernedTask(
            title = "Criar imagens ISO em lote",
            detail = "${requests.size} pasta(s)",
            stage = TaskStage.PACKING,
            outputPath = requests.first().outputFile.absoluteFile.parentFile?.absolutePath.orEmpty(),
            source = "ISO Tools",
        ) { listener, token ->
            val results = ArrayList<BatchIsoItemResult>(requests.size)
            for ((idx, req) in requests.withIndex()) {
                token.throwIfCancelled()
                val itemLabel = req.sourceDir.name
                listener.onProgress(
                    TaskProgress(
                        stage = TaskStage.PREPARING,
                        bytesProcessed = idx.toLong(),
                        totalBytes = requests.size.toLong(),
                        currentItem = itemLabel,
                        itemsProcessed = idx,
                        totalItems = requests.size,
                    ),
                )
                val outcome = try {
                    checkSafePathLocal(req.sourceDir)
                    checkSafePathLocal(req.outputFile)
                    val validation = IsoFolderValidator.validate(req.sourceDir)
                    if (!validation.isValid) {
                        throw IllegalArgumentException(
                            "Pasta inválida para ISO: ${validation.errors.joinToString("; ")}",
                        )
                    }
                    runtime.ensureFreeSpace(
                        req.outputFile.absoluteFile.parentFile ?: req.outputFile.absoluteFile,
                        validation.totalDataBytes + PACK_OVERHEAD_BYTES,
                    )
                    val itemListener = TaskProgressListener { p ->
                        listener.onProgress(
                            TaskProgress(
                                stage = p.stage,
                                bytesProcessed = p.bytesProcessed,
                                totalBytes = p.totalBytes,
                                currentItem = "$itemLabel · ${p.currentItem}",
                                itemsProcessed = idx,
                                totalItems = requests.size,
                            ),
                        )
                    }
                    val built = IsoBuilder.buildFromFolder(
                        sourceDir = req.sourceDir,
                        outputFile = req.outputFile,
                        splitFat32 = req.splitFat32,
                        maxPartBytes = req.maxPartBytes,
                        volumeIdOverride = req.volumeIdOverride,
                        listener = itemListener,
                        cancellation = token,
                        options = req.options,
                    )
                    BatchIsoItemResult(request = req, result = built, errorMessage = null)
                } catch (e: TaskCancelledException) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    BatchIsoItemResult(
                        request = req,
                        result = null,
                        errorMessage = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName,
                    )
                }
                results += outcome
            }
            listener.onProgress(
                TaskProgress(
                    stage = TaskStage.FINALIZING,
                    bytesProcessed = requests.size.toLong(),
                    totalBytes = requests.size.toLong(),
                    currentItem = "${results.count { it.succeeded }}/${requests.size}",
                    itemsProcessed = requests.size,
                    totalItems = requests.size,
                ),
            )
            results
        }
    }

    private fun findSfoEntry(entries: List<IsoFolderEntry>): IsoFolderEntry? {
        val nested = entries.firstOrNull { entry ->
            !entry.isDirectory &&
                entry.relPath.contains('/') &&
                entry.relPath.substringAfterLast('/').equals("PARAM.SFO", ignoreCase = true)
        }
        return nested ?: entries.firstOrNull { entry ->
            !entry.isDirectory && entry.relPath.equals("PARAM.SFO", ignoreCase = true)
        }
    }

    private fun findEbootEntry(entries: List<IsoFolderEntry>): IsoFolderEntry? =
        entries.firstOrNull { entry ->
            !entry.isDirectory &&
                entry.relPath.substringAfterLast('/').equals("EBOOT.BIN", ignoreCase = true)
        }

    private fun allocateBackupZipFile(backupDir: File, folderName: String): File {
        val safeStem = folderName.map { c ->
            if (c.isLetterOrDigit() || c == '_' || c == '-') c else '_'
        }.joinToString("").trim('_').ifEmpty { "game" }.take(48)
        val formatter = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val stamp = formatter.format(Date(clock()))
        var candidate = File(backupDir, "${safeStem}_patch_backup_${stamp}.zip")
        var suffix = 1
        while (Files.exists(candidate.toPath(), NOFOLLOW_LINKS)) {
            candidate = File(backupDir, "${safeStem}_patch_backup_${stamp}_${suffix}.zip")
            suffix++
        }
        checkSafePathLocal(candidate)
        return candidate
    }

    private fun createBackupZip(
        entries: List<IsoFolderEntry>,
        backupZipFile: File,
        totalBytes: Long,
        listener: TaskProgressListener,
        cancellation: CancellationToken,
    ) {
        val sink = SingleFileOutputSink(backupZipFile, failIfExists = true)
        val buf = ByteArray(ZIP_IO_CHUNK_BYTES)
        var writtenBytes = 0L
        try {
            ZipOutputStream(BufferedOutputStream(SinkOutputStreamAdapter(sink))).use { zos ->
                for ((idx, entry) in entries.withIndex()) {
                    cancellation.throwIfCancelled()
                    checkSafePathLocal(entry.file)
                    zos.putNextEntry(ZipEntry(entry.relPath))
                    FileInputStream(entry.file).use { fis ->
                        while (true) {
                            cancellation.throwIfCancelled()
                            val n = fis.read(buf)
                            if (n <= 0) break
                            zos.write(buf, 0, n)
                            writtenBytes += n.toLong()
                            listener.onProgress(
                                TaskProgress(
                                    stage = TaskStage.PACKING,
                                    bytesProcessed = writtenBytes,
                                    totalBytes = totalBytes,
                                    currentItem = "backup/${entry.relPath}",
                                    itemsProcessed = idx + 1,
                                    totalItems = entries.size,
                                ),
                            )
                        }
                    }
                    zos.closeEntry()
                }
            }
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        }
    }

    private fun writeBytesAtomically(target: File, data: ByteArray) {
        checkSafePathLocal(target)
        val dir = target.absoluteFile.parentFile ?: throw IOException("Pasta pai inválida para ${target.name}")
        val tmp = File.createTempFile(".cdk_patch_", ".tmp", dir)
        try {
            tmp.writeBytes(data)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            tmp.delete()
        }
    }

    private fun checkSafePathLocal(file: File) {
        require(file.path.isNotBlank()) { "Caminho vazio não permitido." }
        var cur: File? = file.absoluteFile
        while (cur != null) {
            require(cur.name != "." && cur.name != ".." && !Files.isSymbolicLink(cur.toPath())) {
                "Caminho inseguro ou link simbólico não permitido: ${cur.name}"
            }
            cur = cur.parentFile
        }
    }

    private class SinkOutputStreamAdapter(
        private val sink: SingleFileOutputSink,
    ) : OutputStream() {
        override fun write(b: Int) {
            sink.write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            sink.write(b, off, len)
        }

        override fun close() {
            sink.close()
        }
    }

    companion object {
        private const val BACKUP_OVERHEAD_BYTES = 128L * 1024L
        private const val ZIP_IO_CHUNK_BYTES = 64 * 1024
    }
}
