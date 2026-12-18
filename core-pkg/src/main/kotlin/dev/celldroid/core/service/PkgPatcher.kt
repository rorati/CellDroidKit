package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgFormatException
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.project.FolderProfile
import java.io.File
import java.security.SecureRandom

/**
 * Patch em streaming de um pacote existente, sem extraí-lo: substitui ou injeta arquivos
 * (`PARAM.SFO`, `ICON0.PNG`, `PIC1.PNG`, qualquer caminho) e remove caminhos, copiando os
 * demais itens direto do pacote original (re-criptografados apenas quando o offset ou o modo
 * mudam; no mesmo offset e modo, cópia pura).
 *
 * Preserva Content ID, tipo de pacote, digest de QA, RIV, metadados de tipo e as flags dos itens
 * intactos. Metadados que apontam para offsets internos (informações de itens/SFO) são omitidos,
 * pois deixariam de corresponder ao novo layout. O cabeçalho estendido não é reproduzido.
 */
class PkgPatcher(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val chunkSize: Int = PkgVerifier.DEFAULT_CHUNK,
    private val random: SecureRandom = SecureRandom(),
    private val governor: PkgPerformanceGovernor? = null,
) {
    /** Executada antes de abrir o destino, já com o tamanho exato do novo layout. */
    var checkOutputSize: ((Long) -> Unit)? = null

    init {
        require(chunkSize in PkgVerifier.MIN_CHUNK..PkgVerifier.MAX_CHUNK) { "Tamanho de bloco deve estar entre 1 e 8 MB" }
    }

    /**
     * @param replacements entradas a substituir (mesmo caminho) ou injetar (caminho novo; pastas
     *   pais ausentes são criadas). Caminhos relativos à raiz, como em [PkgVirtualEntry].
     * @param removals caminhos a remover (remover uma pasta remove todo o seu conteúdo).
     * @param finalized `null` mantém o modo do original; `true`/`false` converte.
     */
    fun patch(
        sourceFile: File,
        outputFile: File,
        replacements: List<PkgVirtualEntry> = emptyList(),
        removals: Set<String> = emptySet(),
        finalized: Boolean? = null,
        splitFat32: Boolean = false,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PackResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0))
        cancellation.throwIfCancelled()
        return PkgArchive.open(sourceFile, engine).use { archive ->
            val original = archive.header
            if (!original.isDebug && !original.isRetail) throw PkgFormatException("Revisão de pacote incompatível")
            ensureDistinctOutput(archive, sourceFile, outputFile, splitFat32)

            val items = planItems(archive, replacements, removals)
            val targetFinalized = finalized ?: original.isRetail
            val dropped = setOf(PkgMetadataEntry.TYPE_ITEMS_INFO, PkgMetadataEntry.TYPE_SFO_INFO)
            val spec = BuildSpec(
                items = items,
                contentId = original.contentId,
                finalized = targetFinalized,
                pkgType = original.pkgType,
                metadataTemplate = archive.metadata.filter { it.type !in dropped },
                qaDigest = original.qaDigest,
                riv = original.pkgDataRiv,
            )
            cancellation.throwIfCancelled()
            val writeResult = PkgBuilder.write(
                spec = spec,
                outputFile = outputFile,
                splitFat32 = splitFat32,
                maxPartBytes = maxPartBytes,
                engine = engine,
                chunkSize = chunkSize,
                random = random,
                listener = listener,
                cancellation = cancellation,
                operation = PkgOperationKind.PATCH,
                governor = governor,
                checkOutputSize = checkOutputSize,
                sharedSource = PkgWorkloadStats.isSharedStoragePath(sourceFile),
            )
            val profile = if (items.any { PkgPaths.isCustomPathName(it.name) }) FolderProfile.CUSTOM_PATH else FolderProfile.STANDARD
            PackResult(
                outputFiles = writeResult.files,
                header = writeResult.header,
                totalSize = writeResult.header.totalSize,
                itemCount = items.size,
                profile = profile,
                executionProfile = writeResult.profile,
            )
        }
    }

    private fun planItems(archive: PkgArchive, replacements: List<PkgVirtualEntry>, removals: Set<String>): List<BuildItem> {
        val isCustom = archive.items.any { it.isCustomPath }
        val removed = removals.map { PkgVirtualEntry.normalizePath(it) }.toSet()
        fun isRemoved(path: String): Boolean {
            if (removed.isEmpty()) return false
            if (path in removed) return true
            var slash = path.indexOf('/')
            while (slash >= 0) {
                if (path.substring(0, slash) in removed) return true
                slash = path.indexOf('/', slash + 1)
            }
            return false
        }

        val byPath = LinkedHashMap<String, PkgVirtualEntry>()
        for (r in replacements) {
            val path = PkgVirtualEntry.normalizePath(r.path)
            require(byPath.put(path, r) == null) { "Substituição duplicada: $path" }
            require(!isRemoved(path)) { "Caminho marcado para substituir e remover ao mesmo tempo: $path" }
        }

        val out = ArrayList<BuildItem>(archive.items.size + byPath.size)
        val present = HashMap<String, Boolean>() // caminho -> é diretório
        for (item in archive.items) {
            val path = runCatching { item.path }.getOrNull()
                ?: throw PkgFormatException("Caminho de item inseguro: ${item.rawName}")
            if (isRemoved(path)) continue
            val replacement = byPath.remove(path)
            present[path] = item.isDirectory
            out += if (replacement == null) {
                val source = if (item.isDirectory) BuildSource.Directory else BuildSource.FromArchive(archive, item)
                BuildItem(item.rawName, path, source, item.entry.flags)
            } else {
                toBuildItem(item.rawName, path, replacement, item.entry.flags, keepType = item.isDirectory)
            }
        }

        // Itens novos: pastas pais automáticas antes dos filhos, em ordem determinística.
        val additions = LinkedHashMap<String, PkgVirtualEntry>()
        for ((path, e) in byPath) {
            var idx = path.lastIndexOf('/')
            while (idx > 0) {
                val parent = path.substring(0, idx)
                when (present[parent]) {
                    true -> Unit
                    false -> throw IllegalArgumentException("Arquivo usado como pasta pai de $path: $parent")
                    null -> if (!additions.containsKey(parent) && !byPath.containsKey(parent)) {
                        additions[parent] = PkgVirtualEntry.Directory(parent)
                    }
                }
                idx = parent.lastIndexOf('/')
            }
            additions[path] = e
        }
        for ((path, e) in additions.entries.sortedWith { a, b -> PackResolver.compareSegments(a.key, b.key) }) {
            val name = if (isCustom) PkgPaths.toCustomPackageName(path) else path
            out += toBuildItem(name, path, e, null, keepType = false)
        }
        if (out.none { !it.isDir }) throw IllegalArgumentException("O pacote resultante não contém arquivos")
        return out
    }

    private fun toBuildItem(name: String, path: String, e: PkgVirtualEntry, originalFlags: Int?, keepType: Boolean): BuildItem {
        if (keepType && e !is PkgVirtualEntry.Directory) {
            throw IllegalArgumentException("Não é possível substituir a pasta $path por um arquivo")
        }
        if (!keepType && originalFlags != null && e is PkgVirtualEntry.Directory) {
            throw IllegalArgumentException("Não é possível substituir o arquivo $path por uma pasta")
        }
        return when (e) {
            is PkgVirtualEntry.Directory ->
                BuildItem(name, path, BuildSource.Directory, e.flags ?: originalFlags ?: PkgItemEntry.DEFAULT_DIRECTORY_FLAGS)
            is PkgVirtualEntry.FromFile -> {
                require(e.file.isFile) { "Arquivo não encontrado: ${e.file.name}" }
                BuildItem(name, path, BuildSource.FromFile(e.file), e.flags ?: originalFlags ?: PkgBuilder.detectFileFlags(e.file))
            }
            is PkgVirtualEntry.FromBytes ->
                BuildItem(name, path, BuildSource.FromBytes(e.bytes), e.flags ?: originalFlags ?: PkgBuilder.detectBytesFlags(path, e.bytes))
        }
    }
}

internal fun ensureDistinctOutput(archive: PkgArchive, sourceFile: File, outputFile: File, splitFat32: Boolean) {
    val sourceFiles = when (val source = archive.source) {
        is MultiPartPkgSource -> source.parts
        is FileByteSource -> listOf(source.file)
        else -> listOf(sourceFile)
    }.map { it.canonicalFile }.toSet()
    val targets = if (splitFat32) {
        listOf(outputFile) + (0..99).map { MultiPartPkgSource.partFile(outputFile, it) }
    } else {
        listOf(outputFile)
    }
    for (target in targets) {
        require(target.canonicalFile !in sourceFiles &&
            (!target.exists() || sourceFiles.none { java.nio.file.Files.isSameFile(it.toPath(), target.toPath()) })
        ) { "O destino coincide com o pacote de origem" }
    }
}
