package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.OutputFileIdentity
import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.FolderValidator
import dev.celldroid.core.project.PkgFolderMetadataInferrer
import dev.celldroid.core.project.RepackManifest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom

/** Plano de um pacote lógico em uma divisão multi-PKG para pendrive FAT32. */
data class PkgChunkPartPlan(
    val partNumber: Int,
    val totalParts: Int,
    val outputFile: File,
    val contentId: String,
    val estimatedPayloadBytes: Long,
    val fileCount: Int,
    internal val entries: List<PkgVirtualEntry>,
)

data class PkgMultiPartPackResult(
    val parts: List<PackResult>,
    val outputFiles: List<File>,
    val totalParts: Int,
    val totalPayloadBytes: Long,
)

/**
 * Planeja a divisão de uma pasta grande (> 4 GiB / > 2 GiB) em vários pacotes `.pkg`
 * independentes e instaláveis (`nome_part01.pkg`, `nome_part02.pkg`, ...) sem duplicar arquivos no disco:
 * cada parte recebe cópias dos arquivos essenciais da raiz (`PARAM.SFO`, `ICON0.PNG`, `PIC1.PNG`,
 * `USRDIR/EBOOT.BIN`) e compartilha o mesmo `TITLE_ID` / `installDirectory`.
 */
object PkgFolderChunkPlanner {
    const val DEFAULT_MAX_PKG_BYTES = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE // ~3.9 GiB
    const val TWO_GB_MAX_PKG_BYTES = 2L * 1024L * 1024L * 1024L - 32L * 1024L * 1024L
    private const val HEADER_OVERHEAD_BYTES = 8L * 1024L * 1024L

    fun plan(
        sourceDir: File,
        outputBaseFile: File,
        options: PackOptions = PackOptions(),
        maxPkgBytes: Long = DEFAULT_MAX_PKG_BYTES,
    ): List<PkgChunkPartPlan> {
        require(sourceDir.isDirectory) { "Pasta de origem inválida: ${sourceDir.absolutePath}" }
        require(maxPkgBytes >= 512L * 1024L) {
            "Tamanho máximo por pacote inválido: $maxPkgBytes"
        }

        val scan = FolderValidator.scan(sourceDir, options.profile ?: FolderValidator.detectProfile(sourceDir), collectEntries = true)
        if (!scan.validation.isValid) {
            throw IllegalArgumentException(scan.validation.errors.joinToString("; ") { it.message })
        }

        val isCustom = scan.validation.profile == FolderProfile.CUSTOM_PATH
        val meta = PkgFolderMetadataInferrer.infer(sourceDir, scan.validation.sfo)
        val baseCid = options.contentId?.takeIf(ContentIdGenerator::isValid) ?: meta.contentId
        val titleId = ContentIdGenerator.extractTitleId(baseCid) ?: meta.titleId ?: ContentIdGenerator.DEFAULT_TITLE_ID
        val servicePrefix = baseCid.substringBefore('-', ContentIdGenerator.DEFAULT_SERVICE_PREFIX)

        val sharedNames = setOf("PARAM.SFO", "ICON0.PNG", "PIC1.PNG", "PIC0.PNG", "SND0.AT3", "USRDIR/EBOOT.BIN")
        val fileEntries = scan.entries.asSequence()
            .filter { !it.isDirectory }
            .map { entry ->
                val override = options.fileOverrides[entry.relPath]
                if (override != null) {
                    FileAndRel(entry.relPath, override, override.length())
                } else {
                    FileAndRel(entry.relPath, entry.file, entry.size)
                }
            }
            .toList()
        val sharedEntries = if (isCustom) emptyList() else fileEntries.filter { it.relPath.uppercase() in sharedNames }
        val overhead = minOf(HEADER_OVERHEAD_BYTES, maxPkgBytes / 8)
        val sharedBytes = sharedEntries.sumOf { it.size } + overhead
        val payloadLimit = (maxPkgBytes - sharedBytes).coerceAtLeast(128L * 1024L)

        val regularEntries = if (isCustom) {
            fileEntries
        } else {
            fileEntries.filter { it.relPath.uppercase() !in sharedNames }
        }

        val buckets = ArrayList<MutableList<FileAndRel>>()
        if (regularEntries.isEmpty()) {
            buckets.add(mutableListOf())
        } else {
            var current = ArrayList<FileAndRel>()
            var currentBytes = 0L
            for (entry in regularEntries) {
                if (entry.size > maxPkgBytes - overhead) {
                    throw IllegalArgumentException(
                        "O arquivo ${entry.relPath} (${entry.size} bytes) excede o limite de $maxPkgBytes bytes e exige divisão binária (.66600+).",
                    )
                }
                if (current.isNotEmpty() && currentBytes + entry.size > payloadLimit) {
                    buckets += current
                    current = ArrayList()
                    currentBytes = 0L
                }
                current += entry
                currentBytes += entry.size
            }
            if (current.isNotEmpty()) buckets += current
        }

        val parentDir = outputBaseFile.parentFile ?: sourceDir.parentFile ?: File(".")
        val stem = outputBaseFile.nameWithoutExtension
        val total = buckets.size
        return buckets.mapIndexed { idx, bucket ->
            val partNum = idx + 1
            val outFile = if (total == 1) {
                outputBaseFile
            } else {
                File(parentDir, "${stem}_part%02d.pkg".format(partNum))
            }
            val partCid = if (total == 1) {
                baseCid
            } else {
                val baseLabel = baseCid.substringAfterLast('-', "PART").take(13)
                ContentIdGenerator.generate(
                    titleId = titleId,
                    label = "${baseLabel}P%02d".format(partNum),
                    servicePrefix = servicePrefix,
                    versionCode = "%02d".format(partNum.coerceAtMost(99)),
                )
            }
            val virtualEntries = ArrayList<PkgVirtualEntry>(sharedEntries.size + bucket.size)
            for (s in sharedEntries) {
                val flags = PkgBuilder.detectFileFlags(s.file)
                virtualEntries += PkgVirtualEntry.FromFile(s.relPath, s.file, flags)
            }
            for (item in bucket) {
                val flags = PkgBuilder.detectFileFlags(item.file)
                virtualEntries += PkgVirtualEntry.FromFile(item.relPath, item.file, flags)
            }
            PkgChunkPartPlan(
                partNumber = partNum,
                totalParts = total,
                outputFile = outFile,
                contentId = partCid,
                estimatedPayloadBytes = sharedEntries.sumOf { it.size } + bucket.sumOf { it.size },
                fileCount = virtualEntries.size,
                entries = virtualEntries,
            )
        }
    }

    private data class FileAndRel(val relPath: String, val file: File, val size: Long)
}

/** Gera múltiplos `.pkg` instaláveis a partir do plano de [PkgFolderChunkPlanner]. */
class PkgMultiPartPacker(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val chunkSize: Int = PkgVerifier.DEFAULT_CHUNK,
    private val random: SecureRandom = SecureRandom(),
    private val governor: PkgPerformanceGovernor? = null,
) {
    fun packMultiPart(
        sourceDir: File,
        outputBaseFile: File,
        options: PackOptions = PackOptions(),
        maxPkgBytes: Long = PkgFolderChunkPlanner.DEFAULT_MAX_PKG_BYTES,
        listener: PkgBatchListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PkgMultiPartPackResult {
        val plans = PkgFolderChunkPlanner.plan(sourceDir, outputBaseFile, options, maxPkgBytes)
        val plannedTargets = LinkedHashSet<String>(plans.size)
        for (plan in plans) {
            val normalizedTarget = normalizeTargetPath(plan.outputFile)
            if (!plannedTargets.add(normalizedTarget)) {
                throw IOException("Destino duplicado no plano multi-PKG: ${plan.outputFile.name}")
            }
            if (Files.exists(plan.outputFile.toPath(), LinkOption.NOFOLLOW_LINKS) || plan.outputFile.exists()) {
                throw IOException("O arquivo de destino já existe: ${plan.outputFile.name}")
            }
        }
        val infer = PkgFolderMetadataInferrer.infer(sourceDir)
        val packer = PkgPacker(engine, chunkSize, random, governor)
        val results = ArrayList<PackResult>(plans.size)
        val createdOwnedFiles = ArrayList<Pair<File, OutputFileIdentity>>(plans.size)
        val total = plans.size
        var completed = 0

        for ((index, plan) in plans.withIndex()) {
            val label = plan.outputFile.name
            if (cancellation.isCancelled) {
                rollbackOwnedFiles(createdOwnedFiles)
                throw TaskCancelledException()
            }
            listener?.onProgress(PkgBatchProgress(index, total, label, completed, 0))
            val itemListener = TaskProgressListener { p ->
                listener?.onProgress(PkgBatchProgress(index, total, label, completed, 0, p))
            }
            val partOptions = options.copy(
                contentId = plan.contentId,
                splitFat32 = false,
                useManifest = false,
                installDirectory = options.installDirectory ?: infer.installDirectory,
                contentType = options.contentType ?: infer.contentType,
                packageType = options.packageType ?: infer.packageType,
                failIfOutputExists = true,
            )
            try {
                val partResult = packer.packEntries(
                    entries = plan.entries,
                    outputFile = plan.outputFile,
                    options = partOptions,
                    listener = itemListener,
                    cancellation = cancellation,
                )
                partResult.outputFileIdentities.forEach { (out, identity) ->
                    createdOwnedFiles += out to identity
                }
                completed++
                results += partResult
            } catch (ce: TaskCancelledException) {
                rollbackOwnedFiles(createdOwnedFiles)
                throw ce
            } catch (t: Throwable) {
                rollbackOwnedFiles(createdOwnedFiles)
                if (cancellation.isCancelled) throw TaskCancelledException()
                throw IOException("Falha ao criar parte $label: ${t.message ?: "erro"}", t)
            }
        }
        listener?.onProgress(PkgBatchProgress(total, total, "", completed, 0))
        return PkgMultiPartPackResult(
            parts = results,
            outputFiles = results.flatMap { it.outputFiles },
            totalParts = results.size,
            totalPayloadBytes = plans.sumOf { it.estimatedPayloadBytes },
        )
    }

    private fun rollbackOwnedFiles(owned: List<Pair<File, OutputFileIdentity>>) {
        for ((file, recorded) in owned) {
            runCatching {
                val path = file.toPath()
                val current = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                val currentKey = current.fileKey()
                val sameIdentity = !current.isSymbolicLink &&
                    current.isRegularFile &&
                    current.size() == recorded.size &&
                    currentKey != null &&
                    currentKey == recorded.fileKey
                if (sameIdentity) {
                    Files.deleteIfExists(path)
                }
            }
        }
    }

    private fun normalizeTargetPath(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absoluteFile.normalize().path }
}
