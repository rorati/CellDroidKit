package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgHeader
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.OutputFileIdentity
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.FolderValidationResult
import dev.celldroid.core.project.FolderValidator
import dev.celldroid.core.project.PkgFolderMetadataInferrer
import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.project.ValidationIssue
import dev.celldroid.core.project.ValidationSeverity
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPatchTransforms
import dev.celldroid.core.sfo.SfoWriter
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom

/** Each call opens an independent stream positioned at byte zero. */
data class PkgStreamEntry(
    val path: String,
    val size: Long,
    val flags: Int? = null,
    val openStream: () -> java.io.InputStream,
)

/** Opções de empacotamento. Campos nulos usam o manifesto `.pkgstudio.json` (se houver) e depois os padrões do perfil. */
data class PackOptions(
    val contentId: String? = null,
    /** `false` = Modo Padrão (Debug 0x0000); `true` = Modo Finalizado (HAN 0x8000). */
    val finalized: Boolean? = null,
    val profile: FolderProfile? = null,
    val contentType: Int? = null,
    val drmType: Int? = null,
    val packageType: Int? = null,
    val pkgType: Int? = null,
    val itemFlags: Map<String, Int> = emptyMap(),
    val splitFat32: Boolean = false,
    val maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    val useManifest: Boolean = true,
    /**
     * Validação já obtida para esta pasta (ex.: pelo rascunho da interface), evitando uma varredura
     * extra do diretório. Ignorada se o perfil não coincidir com o perfil resolvido.
     */
    val validation: FolderValidationResult? = null,
    val installDirectory: String? = null,
    val clampMinSystemVersion: String? = null,
    /** Caminho destino em `dev_hdd0/...` quando perfil CUSTOM_PATH é usado sem subpasta `dev_hdd0/` física. */
    val customHddTargetPath: String? = null,
    val autoSignExecutables: Boolean = false,
    /** Substituições sem cópia (`relPath` normalizado relativo a `sourceDir` -> arquivo temporário assinado). */
    val fileOverrides: Map<String, File> = emptyMap(),
    /** Quando `true`, exige criação exclusiva (`CREATE_NEW`) do arquivo de saída sem sobrescrever destinos existentes. */
    val failIfOutputExists: Boolean = false,
)

data class PackResult(
    val outputFiles: List<File>,
    val header: PkgHeader,
    val totalSize: Long,
    val itemCount: Int,
    val profile: FolderProfile,
    val executionProfile: PkgExecutionProfile? = null,
    val outputLabels: List<String> = outputFiles.map { it.name },
    val outputFileIdentities: Map<File, OutputFileIdentity> = emptyMap(),
)

/**
 * Empacotador em streaming: Perfil Padrão / Caminho Customizado, Modo Padrão (Debug) /
 * Modo Finalizado (AES-128-CTR + CMAC + ECDSA HAN) e saída opcional dividida para FAT32.
 *
 * Duas origens compartilham o mesmo pipeline de 3 estágios ([PkgBuilder]): uma pasta ([pack])
 * ou uma lista de entradas virtuais ([packEntries]), esta sem nenhuma pasta temporária em disco.
 */
class PkgPacker(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val chunkSize: Int = PkgVerifier.DEFAULT_CHUNK,
    private val random: SecureRandom = SecureRandom(),
    private val governor: PkgPerformanceGovernor? = null,
) {
    init {
        require(chunkSize in PkgVerifier.MIN_CHUNK..PkgVerifier.MAX_CHUNK) { "Tamanho de bloco deve estar entre 1 e 8 MB" }
    }

    fun pack(
        sourceDir: File,
        outputFile: File,
        options: PackOptions = PackOptions(),
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PackResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0))
        val resolved = PackResolver.resolveFolder(sourceDir, options, detectFlags = true)
        return write(
            resolved, outputFile, options, listener, cancellation, "Pasta inválida: ",
            sharedSource = PkgWorkloadStats.isSharedStoragePath(sourceDir),
        )
    }

    /**
     * Empacota [entries] direto em streaming, sem criar pasta temporária: pastas pais ausentes
     * são criadas, a ordem é determinística (a mesma de uma pasta equivalente) e o perfil é
     * detectado (`dev_hdd0/...` = Caminho Customizado com prefixo `../../`) se não informado.
     * O Content ID deve vir em [PackOptions.contentId] (não há manifesto).
     */
    fun packEntries(
        entries: List<PkgVirtualEntry>,
        outputFile: File,
        options: PackOptions = PackOptions(),
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PackResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0))
        val resolved = PackResolver.resolveEntries(entries, options, detectFlags = true)
        return write(resolved, outputFile, options, listener, cancellation, "Entradas inválidas: ")
    }

    /** Empacota [sourceDir] diretamente para um [ChunkedOutputSink] arbitrário (ex.: SAF USB OTG). */
    fun packToSink(
        sourceDir: File,
        outputSink: ChunkedOutputSink,
        options: PackOptions = PackOptions(),
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PackResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0))
        val resolved = PackResolver.resolveFolder(sourceDir, options, detectFlags = true)
        return write(
            resolved = resolved,
            outputFile = File("package.pkg"),
            options = options,
            listener = listener,
            cancellation = cancellation,
            errorPrefix = "Pasta inválida: ",
            sharedSource = true,
            sinkFactory = { outputSink },
        )
    }

    /** Empacota [entries] virtuais diretamente para um [ChunkedOutputSink] arbitrário. */
    fun packEntriesToSink(
        entries: List<PkgVirtualEntry>,
        outputSink: ChunkedOutputSink,
        options: PackOptions = PackOptions(),
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PackResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0))
        val resolved = PackResolver.resolveEntries(entries, options, detectFlags = true)
        return write(
            resolved = resolved,
            outputFile = File("package.pkg"),
            options = options,
            listener = listener,
            cancellation = cancellation,
            errorPrefix = "Entradas inválidas: ",
            sharedSource = true,
            sinkFactory = { outputSink },
        )
    }

    fun packStreamEntriesToSink(
        entries: List<PkgStreamEntry>,
        outputSink: ChunkedOutputSink,
        options: PackOptions = PackOptions(),
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PackResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0))
        // Reuse path validation, implicit directories, SFO validation and flag detection.
        val streams = entries.associateBy { PkgVirtualEntry.normalizePath(it.path) }
        require(streams.size == entries.size)
        val headers = streams.map { (path, entry) ->
            cancellation.throwIfCancelled()
            require(entry.size >= 0)
            val length = if (path == "PARAM.SFO") {
                require(entry.size <= PkgInspector.MAX_SFO)
                entry.size.toInt()
            } else minOf(4L, entry.size).toInt()
            val bytes = ByteArray(length)
            entry.openStream().use { java.io.DataInputStream(it).readFully(bytes) }
            PkgVirtualEntry.FromBytes(path, bytes, entry.flags)
        }
        val resolved = PackResolver.resolveEntries(headers, options, detectFlags = true, streams = streams)
        return write(
            resolved = resolved,
            outputFile = File("package.pkg"),
            options = options,
            listener = listener,
            cancellation = cancellation,
            errorPrefix = "Entradas inválidas: ",
            sharedSource = true,
            sinkFactory = { outputSink },
        )
    }

    private fun write(
        resolved: ResolvedPack,
        outputFile: File,
        options: PackOptions,
        listener: TaskProgressListener?,
        cancellation: CancellationToken,
        errorPrefix: String,
        sharedSource: Boolean = false,
        sinkFactory: (() -> ChunkedOutputSink)? = null,
    ): PackResult {
        val errors = resolved.issues.filter { it.severity == ValidationSeverity.ERROR }
        if (errors.isNotEmpty()) throw IllegalArgumentException(errorPrefix + errors.joinToString("; ") { it.message })
        cancellation.throwIfCancelled()
        val spec = resolved.toSpec()
        val writeResult = PkgBuilder.write(
            spec = spec,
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
            sharedSource = sharedSource,
            sinkFactory = sinkFactory,
            failIfOutputExists = options.failIfOutputExists,
        )
        return PackResult(
            outputFiles = writeResult.files,
            header = writeResult.header,
            totalSize = writeResult.header.totalSize,
            itemCount = spec.items.size,
            profile = resolved.profile,
            executionProfile = writeResult.profile,
            outputLabels = writeResult.labels,
            outputFileIdentities = writeResult.fileIdentities,
        )
    }

    companion object {
        const val MAKE_VERSION_DEBUG = 0x10610000
        const val MAKE_VERSION_FINALIZED = 0x17540100

        internal fun align16(v: Long): Long = PkgBuilder.align16(v)
    }
}

/** Resultado da resolução de opções + itens (compartilhado entre empacotador e planejador). */
internal class ResolvedPack(
    val items: List<BuildItem>,
    val profile: FolderProfile,
    val contentId: String?,
    val finalized: Boolean,
    val contentType: Int,
    val drmType: Int,
    val packageType: Int,
    val pkgType: Int,
    val issues: List<ValidationIssue>,
    val installDirectory: String? = null,
) {
    fun toSpec(): BuildSpec {
        val baseMeta = PkgBuilder.standardMetadata(drmType, contentType, packageType).toMutableList()
        installDirectory?.trim()?.takeIf { it.isNotEmpty() }?.let { dirName ->
            baseMeta += PkgFolderMetadataInferrer.encodeInstallDirectoryMetadata(dirName)
        }
        return BuildSpec(
            items = items,
            contentId = contentId ?: "",
            finalized = finalized,
            pkgType = pkgType,
            metadataTemplate = baseMeta,
        )
    }
}

internal object PackResolver {
    private const val SFO = "PARAM.SFO"
    private const val ICON = "ICON0.PNG"

    private val ATOMIC_NO_SFO_CONTENT_TYPES = setOf(0x0B, 0x0D, 0x10)

    fun resolveFolder(sourceDir: File, options: PackOptions, detectFlags: Boolean): ResolvedPack {
        val manifest = if (options.useManifest) RepackManifest.readFrom(sourceDir) else null
        val customTarget = normalizeCustomHddTarget(options.customHddTargetPath)
        val hasPhysicalCustomRoot = File(sourceDir, FolderValidator.CUSTOM_ROOT).isDirectory
        val profile = options.profile
            ?: if (manifest?.isCustomPath == true) FolderProfile.CUSTOM_PATH else FolderValidator.detectProfile(sourceDir)

        if (profile == FolderProfile.CUSTOM_PATH && !hasPhysicalCustomRoot && customTarget != null) {
            val contentId = options.contentId ?: manifest?.contentId
            val mappedEntries = mapFolderToVirtualCustomEntries(sourceDir, customTarget, options.fileOverrides)
            return resolveEntries(
                entries = mappedEntries,
                options = options.copy(
                    profile = FolderProfile.CUSTOM_PATH,
                    contentId = contentId,
                    finalized = options.finalized ?: manifest?.isFinalized,
                    contentType = options.contentType ?: manifest?.contentType ?: 0x09,
                    drmType = options.drmType ?: manifest?.drmType,
                    packageType = options.packageType ?: manifest?.packageType,
                    pkgType = options.pkgType ?: manifest?.pkgType,
                    itemFlags = (manifest?.itemFlags ?: emptyMap()) + options.itemFlags,
                    fileOverrides = emptyMap(),
                ),
                detectFlags = detectFlags,
            )
        }

        val cachedValidation = options.validation?.takeIf { it.profile == profile }
        val scan = if (cachedValidation == null) FolderValidator.scan(sourceDir, profile, collectEntries = true) else null
        val validation = cachedValidation ?: scan!!.validation
        val issues = validation.issues.toMutableList()
        val isCustom = profile == FolderProfile.CUSTOM_PATH
        val contentId = options.contentId ?: manifest?.contentId
        checkContentId(contentId, issues)
        val flagOverrides = (manifest?.itemFlags ?: emptyMap()) + options.itemFlags
        val rawItems = when {
            !validation.isValid -> emptyList()
            scan != null -> scan.entries.map { entry ->
                val name = if (isCustom) PkgPaths.toCustomPackageName(entry.relPath) else entry.relPath
                if (entry.isDirectory) {
                    val flags = flagOverrides[entry.relPath] ?: flagOverrides[name] ?: PkgItemEntry.DEFAULT_DIRECTORY_FLAGS
                    BuildItem(name, entry.relPath, BuildSource.Directory, flags)
                } else {
                    val effectiveFile = options.fileOverrides[entry.relPath] ?: entry.file
                    val effectiveSize = if (effectiveFile !== entry.file) effectiveFile.length() else entry.size
                    val flags = flagOverrides[entry.relPath] ?: flagOverrides[name] ?: if (detectFlags) {
                        PkgBuilder.detectFileFlags(effectiveFile)
                    } else {
                        PkgItemEntry.DEFAULT_FILE_FLAGS
                    }
                    BuildItem(name, entry.relPath, BuildSource.FromFile(effectiveFile, effectiveSize), flags)
                }
            }
            else -> collectFolder(sourceDir, isCustom, flagOverrides, detectFlags, options.fileOverrides)
        }
        val clampVer = options.clampMinSystemVersion?.trim()?.takeIf { it.isNotEmpty() }
        val items = if (clampVer != null && !isCustom) {
            rawItems.map { item ->
                if (!item.isDir && item.label.equals(SFO, ignoreCase = true) && validation.sfo != null) {
                    val clamped = SfoPatchTransforms.clampMinSystemVersion(validation.sfo, clampVer)
                    BuildItem(item.name, item.label, BuildSource.FromBytes(SfoWriter.write(clamped)), item.flags)
                } else {
                    item
                }
            }
        } else {
            rawItems
        }
        if (validation.isValid && items.isEmpty()) issues += ValidationIssue(ValidationSeverity.ERROR, "Nenhum item para empacotar")
        return ResolvedPack(
            items = items,
            profile = profile,
            contentId = contentId,
            finalized = options.finalized ?: manifest?.isFinalized ?: false,
            contentType = options.contentType ?: manifest?.contentType ?: if (isCustom) 0x09 else 0x05,
            drmType = options.drmType ?: manifest?.drmType ?: 0x03,
            packageType = options.packageType ?: manifest?.packageType ?: 0x0E,
            pkgType = options.pkgType ?: manifest?.pkgType ?: PkgConstants.PKG_TYPE_CONSOLE,
            issues = issues,
            installDirectory = options.installDirectory ?: manifest?.installDirectory,
        )
    }

    fun resolveEntries(
        entries: List<PkgVirtualEntry>,
        options: PackOptions,
        detectFlags: Boolean,
        streams: Map<String, PkgStreamEntry> = emptyMap(),
    ): ResolvedPack {
        val issues = ArrayList<ValidationIssue>()
        // ---- Normalização e duplicatas
        val byPath = LinkedHashMap<String, PkgVirtualEntry>()
        for (e in entries) {
            val path = try {
                PkgVirtualEntry.normalizePath(e.path)
            } catch (ex: PkgPathTraversalException) {
                issues += ValidationIssue(ValidationSeverity.ERROR, ex.message ?: "Caminho inválido", e.path)
                continue
            }
            val previous = byPath[path]
            if (previous != null) {
                if (previous is PkgVirtualEntry.Directory && e is PkgVirtualEntry.Directory) continue
                issues += ValidationIssue(ValidationSeverity.ERROR, "Caminho duplicado", path)
                continue
            }
            byPath[path] = e
        }

        val root = FolderValidator.CUSTOM_ROOT
        fun underCustomRoot(p: String) = p == root || p.startsWith("$root/")
        val profile = options.profile ?: run {
            val relevant = byPath.keys.filter { it != SFO }
            if (relevant.isNotEmpty() && relevant.all(::underCustomRoot)) FolderProfile.CUSTOM_PATH else FolderProfile.STANDARD
        }
        val isCustom = profile == FolderProfile.CUSTOM_PATH
        if (isCustom) {
            val outside = byPath.keys.filter { !underCustomRoot(it) }
            outside.forEach { p ->
                if (p != SFO) issues += ValidationIssue(ValidationSeverity.WARNING, "Item fora de dev_hdd0/ será ignorado", p)
                byPath.remove(p)
            }
        }

        // ---- Pastas pais automáticas + conflitos arquivo/pasta
        val all = LinkedHashMap<String, PkgVirtualEntry>(byPath)
        for (path in byPath.keys) {
            var idx = path.lastIndexOf('/')
            while (idx > 0) {
                val parent = path.substring(0, idx)
                val existing = all[parent]
                if (existing == null) {
                    all[parent] = PkgVirtualEntry.Directory(parent)
                } else if (existing !is PkgVirtualEntry.Directory) {
                    issues += ValidationIssue(ValidationSeverity.ERROR, "Arquivo usado como pasta pai de $path", parent)
                    break
                }
                idx = parent.lastIndexOf('/')
            }
        }

        // ---- Validação de conteúdo
        var files = 0
        for ((path, e) in all) {
            if (path.toByteArray(Charsets.UTF_8).size > 255) {
                issues += ValidationIssue(ValidationSeverity.WARNING, "Caminho muito longo", path)
            }
            when (e) {
                is PkgVirtualEntry.FromFile -> {
                    files++
                    if (!e.file.isFile) issues += ValidationIssue(ValidationSeverity.ERROR, "Arquivo não encontrado: ${e.file.name}", path)
                }
                is PkgVirtualEntry.FromBytes -> files++
                is PkgVirtualEntry.Directory -> Unit
            }
        }
        if (files == 0) issues += ValidationIssue(ValidationSeverity.ERROR, "Nenhum arquivo para empacotar")
        val atomicNoSfo = options.contentType in ATOMIC_NO_SFO_CONTENT_TYPES
        if (!isCustom && !atomicNoSfo) {
            val sfo = all[SFO]
            if (sfo == null || sfo is PkgVirtualEntry.Directory) {
                issues += ValidationIssue(ValidationSeverity.ERROR, "PARAM.SFO obrigatório na raiz do pacote", SFO)
            } else {
                val bytes = when (sfo) {
                    is PkgVirtualEntry.FromBytes -> sfo.bytes
                    is PkgVirtualEntry.FromFile -> if (sfo.file.isFile && sfo.file.length() <= PkgInspector.MAX_SFO) sfo.file.readBytes() else null
                    else -> null
                }
                if (bytes != null) {
                    runCatching { SfoParser.parse(bytes) }.onFailure {
                        issues += ValidationIssue(ValidationSeverity.ERROR, "PARAM.SFO inválido: ${it.message}", SFO)
                    }
                }
            }
            if (all[ICON] == null) {
                issues += ValidationIssue(ValidationSeverity.INFO, "ICON0.PNG ausente (ícone não será exibido)", ICON)
            }
        } else if (isCustom && all.keys.none { underCustomRoot(it) && all[it] !is PkgVirtualEntry.Directory }) {
            issues += ValidationIssue(ValidationSeverity.ERROR, "dev_hdd0/ não contém arquivos", root)
        }
        checkContentId(options.contentId, issues)

        // ---- Itens em ordem determinística (pré-ordem com filhos ordenados por nome)
        val ordered = all.entries.sortedWith { a, b -> compareSegments(a.key, b.key) }
        val items = ordered.mapNotNull { (path, e) ->
            val name = if (isCustom) PkgPaths.toCustomPackageName(path) else path
            val source = when (e) {
                is PkgVirtualEntry.Directory -> BuildSource.Directory
                is PkgVirtualEntry.FromFile -> if (e.file.isFile) BuildSource.FromFile(e.file) else return@mapNotNull null
                is PkgVirtualEntry.FromBytes -> streams[path]?.let { BuildSource.FromStream(it.size, it.openStream) }
                    ?: BuildSource.FromBytes(e.bytes)
            }
            val flags = e.flags ?: options.itemFlags[path] ?: options.itemFlags[name] ?: when (e) {
                is PkgVirtualEntry.Directory -> PkgItemEntry.DEFAULT_DIRECTORY_FLAGS
                is PkgVirtualEntry.FromFile -> if (detectFlags) PkgBuilder.detectFileFlags(e.file) else PkgItemEntry.DEFAULT_FILE_FLAGS
                is PkgVirtualEntry.FromBytes -> PkgBuilder.detectBytesFlags(path, e.bytes)
            }
            BuildItem(name, path, source, flags)
        }
        return ResolvedPack(
            items = items,
            profile = profile,
            contentId = options.contentId,
            finalized = options.finalized ?: false,
            contentType = options.contentType ?: if (isCustom) 0x09 else 0x05,
            drmType = options.drmType ?: 0x03,
            packageType = options.packageType ?: 0x0E,
            pkgType = options.pkgType ?: PkgConstants.PKG_TYPE_CONSOLE,
            issues = issues,
            installDirectory = options.installDirectory,
        )
    }

    private fun normalizeCustomHddTarget(raw: String?): String? {
        val cleaned = raw?.trim()?.replace('\\', '/')?.trim('/')?.takeIf { it.isNotEmpty() } ?: return null
        val root = FolderValidator.CUSTOM_ROOT
        val full = if (cleaned == root || cleaned.startsWith("$root/")) cleaned else "$root/$cleaned"
        require(full.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
            "Caminho do HD interno inválido: $raw"
        }
        return full
    }

    private fun mapFolderToVirtualCustomEntries(
        sourceDir: File,
        targetPrefix: String,
        fileOverrides: Map<String, File> = emptyMap(),
    ): List<PkgVirtualEntry> {
        if (!sourceDir.isDirectory) throw IOException("Pasta de origem não encontrada")
        val out = ArrayList<PkgVirtualEntry>()
        out += PkgVirtualEntry.Directory(targetPrefix)
        fun walk(dir: File, relPrefix: String, sourceRelPrefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: throw IOException("Não foi possível listar ${dir.name}")
            for (child in children) {
                if (dir == sourceDir && (child.name == RepackManifest.FILE_NAME || child.name == RepackManifest.LEGACY_FILE_NAME)) {
                    continue
                }
                val rel = "$relPrefix/${child.name}"
                val sourceRel = if (sourceRelPrefix.isEmpty()) child.name else "$sourceRelPrefix/${child.name}"
                if (child.isDirectory) {
                    out += PkgVirtualEntry.Directory(rel)
                    walk(child, rel, sourceRel)
                } else if (child.isFile) {
                    val effectiveFile = fileOverrides[sourceRel] ?: fileOverrides[rel] ?: child
                    out += PkgVirtualEntry.FromFile(rel, effectiveFile)
                }
            }
        }
        walk(sourceDir, targetPrefix, "")
        return out
    }

    private fun checkContentId(contentId: String?, issues: MutableList<ValidationIssue>) {
        when {
            contentId.isNullOrEmpty() -> issues += ValidationIssue(ValidationSeverity.ERROR, "Content ID não informado")
            contentId.toByteArray(Charsets.US_ASCII).size > 36 ->
                issues += ValidationIssue(ValidationSeverity.ERROR, "Content ID excede 36 caracteres")
        }
    }

    /** Ordem de pré-ordem de uma árvore com filhos ordenados por nome (igual à varredura de pasta). */
    fun compareSegments(a: String, b: String): Int {
        val x = a.split('/')
        val y = b.split('/')
        for (i in 0 until minOf(x.size, y.size)) {
            val c = x[i].compareTo(y[i])
            if (c != 0) return c
        }
        return x.size - y.size
    }

    private fun collectFolder(
        sourceDir: File,
        isCustom: Boolean,
        overrides: Map<String, Int>,
        detectFlags: Boolean,
        fileOverrides: Map<String, File> = emptyMap(),
    ): List<BuildItem> {
        val out = ArrayList<BuildItem>()
        fun flagsFor(rel: String, name: String, file: File?): Int = overrides[rel] ?: overrides[name] ?: when {
            file == null -> PkgItemEntry.DEFAULT_DIRECTORY_FLAGS
            detectFlags -> PkgBuilder.detectFileFlags(file)
            else -> PkgItemEntry.DEFAULT_FILE_FLAGS
        }

        fun walk(dir: File, relPrefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: throw IOException("Não foi possível listar ${dir.name}")
            for (c in children) {
                val rel = if (relPrefix.isEmpty()) c.name else "$relPrefix/${c.name}"
                if (relPrefix.isEmpty() && (c.name == RepackManifest.FILE_NAME || c.name == RepackManifest.LEGACY_FILE_NAME)) continue
                val name = if (isCustom) PkgPaths.toCustomPackageName(rel) else rel
                val attrs = runCatching { Files.readAttributes(c.toPath(), BasicFileAttributes::class.java) }.getOrNull()
                if (attrs != null) {
                    if (attrs.isDirectory) {
                        out += BuildItem(name, rel, BuildSource.Directory, flagsFor(rel, name, null))
                        walk(c, rel)
                    } else if (attrs.isRegularFile) {
                        val effectiveFile = fileOverrides[rel] ?: c
                        val effectiveSize = if (effectiveFile !== c) effectiveFile.length() else attrs.size()
                        out += BuildItem(name, rel, BuildSource.FromFile(effectiveFile, effectiveSize), flagsFor(rel, name, effectiveFile))
                    }
                } else if (c.isDirectory) {
                    out += BuildItem(name, rel, BuildSource.Directory, flagsFor(rel, name, null))
                    walk(c, rel)
                } else if (c.isFile) {
                    val effectiveFile = fileOverrides[rel] ?: c
                    out += BuildItem(name, rel, BuildSource.FromFile(effectiveFile), flagsFor(rel, name, effectiveFile))
                }
            }
        }
        if (isCustom) {
            val rel = FolderValidator.CUSTOM_ROOT
            val name = PkgPaths.toCustomPackageName(rel)
            out += BuildItem(name, rel, BuildSource.Directory, flagsFor(rel, name, null))
            walk(File(sourceDir, rel), rel)
        } else {
            walk(sourceDir, "")
        }
        return out
    }
}
