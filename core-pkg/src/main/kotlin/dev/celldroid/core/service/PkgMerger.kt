package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgHeader
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoWriter
import java.io.File
import java.security.SecureRandom

enum class MergeConflictPolicy {
    /** Pacotes posteriores substituem itens anteriores com o mesmo caminho (ideal para Base + Update + DLC). */
    KEEP_LAST,

    /** O primeiro pacote tem prioridade e itens repetidos dos seguintes são ignorados. */
    KEEP_FIRST,

    /** Falha em duplicatas, salvo PARAM.SFO quando a mesclagem de metadados está ativa. */
    ERROR_ON_CONFLICT,
}

data class MergeOptions(
    val contentIdOverride: String? = null,
    val finalized: Boolean = false,
    val conflictPolicy: MergeConflictPolicy = MergeConflictPolicy.KEEP_LAST,
    val mergeParamSfo: Boolean = true,
    val splitFat32: Boolean = false,
    val maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
)

data class PkgMergePlan(
    val sourceCount: Int,
    val resolvedContentId: String,
    val profile: FolderProfile,
    val finalized: Boolean,
    val itemCount: Int,
    val fileCount: Int,
    val overriddenPaths: List<String>,
    val estimatedTotalSize: Long,
    val exceedsFat32Limit: Boolean,
)

data class PkgMergeResult(
    val outputFiles: List<File>,
    val header: PkgHeader,
    val totalSize: Long,
    val itemCount: Int,
    val sourceCount: Int,
    val overriddenPaths: List<String>,
    val profile: FolderProfile,
    val executionProfile: PkgExecutionProfile? = null,
    val outputLabels: List<String> = outputFiles.map { it.name },
)

/**
 * Mesclador de pacotes em streaming (`Base + Patch + DLC`): lê os itens cifrados diretamente das
 * origens via [BuildSource.FromArchive] e grava um único `.pkg` sem extrair arquivos temporários em disco.
 */
class PkgMerger(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val chunkSize: Int = PkgVerifier.DEFAULT_CHUNK,
    private val random: SecureRandom = SecureRandom(),
    private val governor: PkgPerformanceGovernor? = null,
) {
    init {
        require(chunkSize in PkgVerifier.MIN_CHUNK..PkgVerifier.MAX_CHUNK) {
            "Tamanho de bloco deve estar entre 1 e 8 MB"
        }
    }

    fun planMerge(sourcePackages: List<File>, options: MergeOptions = MergeOptions()): PkgMergePlan {
        require(sourcePackages.size >= 2) { "Informe ao menos dois pacotes para mesclar" }
        val archives = ArrayList<PkgArchive>(sourcePackages.size)
        try {
            for (file in sourcePackages) archives += PkgArchive.open(file, engine)
            val prepared = prepareSpec(archives, options)
            val layout = PkgBuilder.layout(prepared.spec)
            val files = prepared.spec.items.count { !it.isDir }
            return PkgMergePlan(
                sourceCount = archives.size,
                resolvedContentId = prepared.spec.contentId,
                profile = prepared.profile,
                finalized = options.finalized,
                itemCount = prepared.spec.items.size,
                fileCount = files,
                overriddenPaths = prepared.overriddenPaths,
                estimatedTotalSize = layout.totalSize,
                exceedsFat32Limit = layout.totalSize > PkgPackPlanner.FAT32_MAX_FILE_SIZE,
            )
        } finally {
            archives.forEach { runCatching { it.close() } }
        }
    }

    fun merge(
        sourcePackages: List<File>,
        outputFile: File,
        options: MergeOptions = MergeOptions(),
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        sinkFactory: (() -> ChunkedOutputSink)? = null,
    ): PkgMergeResult {
        require(sourcePackages.size >= 2) { "Informe ao menos dois pacotes para mesclar" }
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, 0L, outputFile.name))
        val archives = ArrayList<PkgArchive>(sourcePackages.size)
        try {
            for (pkgFile in sourcePackages) {
                cancellation.throwIfCancelled()
                archives += PkgArchive.open(pkgFile, engine)
                ensureDistinctOutput(archives.last(), pkgFile, outputFile, options.splitFat32)
            }
            val prepared = prepareSpec(archives, options)
            val res = PkgBuilder.write(
                spec = prepared.spec,
                outputFile = outputFile,
                splitFat32 = options.splitFat32,
                maxPartBytes = options.maxPartBytes,
                engine = engine,
                chunkSize = chunkSize,
                random = random,
                listener = listener,
                cancellation = cancellation,
                operation = PkgOperationKind.PACK,
                governor = governor,
                sharedSource = sourcePackages.any { PkgWorkloadStats.isSharedStoragePath(it) },
                sinkFactory = sinkFactory,
            )
            return PkgMergeResult(
                outputFiles = res.files,
                header = res.header,
                totalSize = res.header.totalSize,
                itemCount = prepared.spec.items.size,
                sourceCount = archives.size,
                overriddenPaths = prepared.overriddenPaths,
                profile = prepared.profile,
                executionProfile = res.profile,
                outputLabels = res.labels,
            )
        } finally {
            archives.forEach { runCatching { it.close() } }
        }
    }

    private data class PreparedMerge(
        val spec: BuildSpec,
        val profile: FolderProfile,
        val overriddenPaths: List<String>,
    )

    private fun prepareSpec(archives: List<PkgArchive>, options: MergeOptions): PreparedMerge {
        val base = archives.first()
        val chosenCid = options.contentIdOverride?.trim()?.takeIf { ContentIdGenerator.isValid(it) }
            ?: base.header.contentId
        require(ContentIdGenerator.isValid(chosenCid)) { "Content ID inválido para mesclagem: $chosenCid" }

        val anyCustom = archives.any { a -> a.items.any { it.isCustomPath } }
        require(!anyCustom || archives.none { a -> a.items.any { !it.isCustomPath } }) {
            "Pacotes padrão e de caminho personalizado exigem mapeamento explícito antes da mesclagem"
        }
        val profile = if (anyCustom) FolderProfile.CUSTOM_PATH else FolderProfile.STANDARD
        val isCustom = profile == FolderProfile.CUSTOM_PATH

        val overridden = LinkedHashSet<String>()
        val selectedByMappedPath = LinkedHashMap<String, Pair<PkgArchive, PkgItem>>()
        val sfoDocs = ArrayList<SfoDocument>()

        for (archive in archives) {
            for (item in archive.items) {
                val path = item.path
                val mergeSfo = options.mergeParamSfo && !item.isDirectory && path.equals("PARAM.SFO", ignoreCase = true)
                val mapped = if (mergeSfo) "PARAM.SFO" else path
                if (mergeSfo) {
                    sfoDocs += SfoParser.parse(archive.readItemBytes(item, PkgInspector.MAX_SFO))
                }

                val existing = selectedByMappedPath[mapped]
                if (existing != null) {
                    if (existing.second.isDirectory && item.isDirectory) continue
                    if (mergeSfo && !existing.second.isDirectory) {
                        overridden += mapped
                        continue
                    }
                    when (options.conflictPolicy) {
                        MergeConflictPolicy.KEEP_LAST -> {
                            overridden += mapped
                            selectedByMappedPath[mapped] = archive to item
                        }
                        MergeConflictPolicy.KEEP_FIRST -> {
                            overridden += mapped
                        }
                        MergeConflictPolicy.ERROR_ON_CONFLICT -> {
                            throw IllegalArgumentException("Conflito na mesclagem de pacotes: $mapped")
                        }
                    }
                } else {
                    selectedByMappedPath[mapped] = archive to item
                }
            }
        }

        // Garante pastas pais para itens herdados
        val dirsNeeded = LinkedHashSet<String>()
        for (mapped in selectedByMappedPath.keys) {
            var idx = mapped.lastIndexOf('/')
            while (idx > 0) {
                val parent = mapped.substring(0, idx)
                if (!selectedByMappedPath.containsKey(parent)) dirsNeeded += parent
                idx = parent.lastIndexOf('/')
            }
        }

        val mergedSfoBytes: ByteArray? = if (options.mergeParamSfo && sfoDocs.size >= 2) {
            val orderedDocs = if (options.conflictPolicy == MergeConflictPolicy.KEEP_FIRST) sfoDocs.asReversed() else sfoDocs
            val map = LinkedHashMap<String, SfoEntry>()
            for (doc in orderedDocs) {
                for (entry in doc.entries) {
                    map[entry.key] = entry
                }
            }
            SfoWriter.write(SfoDocument(map.values.toList(), orderedDocs.last().formatVersion))
        } else {
            null
        }

        val buildItems = ArrayList<BuildItem>(selectedByMappedPath.size + dirsNeeded.size)
        val sortedPaths = (selectedByMappedPath.keys + dirsNeeded).distinct()
            .sortedWith { a, b -> PackResolver.compareSegments(a, b) }

        for (mapped in sortedPaths) {
            val rawName = if (isCustom) PkgPaths.toCustomPackageName(mapped) else mapped
            val pair = selectedByMappedPath[mapped]
            if (pair == null) {
                buildItems += BuildItem(rawName, mapped, BuildSource.Directory, PkgItemEntry.DEFAULT_DIRECTORY_FLAGS)
                continue
            }
            val (archive, item) = pair
            if (item.isDirectory) {
                buildItems += BuildItem(rawName, mapped, BuildSource.Directory, item.entry.flags)
            } else if (mergedSfoBytes != null && mapped.equals("PARAM.SFO", ignoreCase = true)) {
                buildItems += BuildItem(rawName, mapped, BuildSource.FromBytes(mergedSfoBytes), item.entry.flags)
            } else {
                buildItems += BuildItem(rawName, mapped, BuildSource.FromArchive(archive, item), item.entry.flags)
            }
        }

        val contentType = base.metadataValue(PkgMetadataEntry.TYPE_CONTENT_TYPE)?.intValue
            ?: if (isCustom) 0x09 else 0x05
        val drmType = base.metadataValue(PkgMetadataEntry.TYPE_DRM_TYPE)?.intValue ?: 0x03
        val packageType = base.metadataValue(PkgMetadataEntry.TYPE_PACKAGE_TYPE)?.intValue ?: 0x0E
        val spec = BuildSpec(
            items = buildItems,
            contentId = chosenCid,
            finalized = options.finalized,
            pkgType = base.header.pkgType.takeIf {
                it == PkgConstants.PKG_TYPE_CONSOLE || it == PkgConstants.PKG_TYPE_PORTABLE
            } ?: PkgConstants.PKG_TYPE_CONSOLE,
            metadataTemplate = PkgBuilder.standardMetadata(drmType, contentType, packageType),
        )
        return PreparedMerge(spec, profile, overridden.toList())
    }
}
