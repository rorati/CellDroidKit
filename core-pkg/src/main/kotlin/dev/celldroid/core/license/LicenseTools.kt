package dev.celldroid.core.license

import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgPaths
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.sfo.SfoParser
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Representação em memória de um arquivo `.rap` (chave de 16 bytes vinculada a um Content ID). */
data class RapFile(
    val contentId: String,
    val keyBytes: ByteArray,
    val fileName: String = "$contentId.rap",
) {
    init {
        require(ContentIdGenerator.isValid(contentId)) { "Content ID inválido para arquivo de licença: $contentId" }
        require(keyBytes.size == RapTools.RAP_SIZE_BYTES) {
            "Chave de ativação deve ter exatamente ${RapTools.RAP_SIZE_BYTES} bytes"
        }
    }

    val titleId: String? get() = ContentIdGenerator.extractTitleId(contentId)

    fun toBytes(): ByteArray = keyBytes.clone()

    fun toHexString(): String = keyBytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    override fun equals(other: Any?): Boolean =
        this === other || (other is RapFile && contentId == other.contentId && keyBytes.contentEquals(other.keyBytes) && fileName == other.fileName)

    override fun hashCode(): Int = (contentId.hashCode() * 31 + keyBytes.contentHashCode()) * 31 + fileName.hashCode()
}

data class RapScanError(
    val file: File,
    val reason: String,
)

data class RapScanReport(
    val raps: List<RapFile>,
    val invalidFiles: List<RapScanError>,
)

/** Utilitários para leitura, validação, conversão hexadecimal e escrita atômica de `.rap`. */
object RapTools {
    const val RAP_SIZE_BYTES = 16
    private val HEX_CLEAN = Regex("[\\s:-]")

    fun parseRap(contentId: String, bytes: ByteArray, fileName: String = "$contentId.rap"): RapFile {
        val normalized = contentId.trim()
        require(ContentIdGenerator.isValid(normalized)) { "Content ID inválido: $normalized" }
        require(bytes.size == RAP_SIZE_BYTES) {
            "Arquivo .rap inválido ($fileName): esperado $RAP_SIZE_BYTES bytes, encontrado ${bytes.size}"
        }
        return RapFile(normalized, bytes.clone(), fileName)
    }

    fun parseRapFile(file: File): RapFile {
        if (!file.isFile) throw IOException("Arquivo .rap não encontrado: ${file.name}")
        require(file.extension.equals("rap", ignoreCase = true)) { "Extensão de licença inválida" }
        val stem = file.nameWithoutExtension
        if (!ContentIdGenerator.isValid(stem)) {
            throw IllegalArgumentException("Nome do arquivo .rap deve ser o Content ID (36 caracteres): ${file.name}")
        }
        val len = file.length()
        if (len != RAP_SIZE_BYTES.toLong()) {
            throw IllegalArgumentException("Tamanho inválido para ${file.name}: esperado $RAP_SIZE_BYTES bytes, encontrado $len")
        }
        return RapFile(stem, file.readBytes(), file.name)
    }

    fun parseHexKey(hex: String): ByteArray {
        val clean = HEX_CLEAN.replace(hex.trim(), "")
        require(clean.length == RAP_SIZE_BYTES * 2) {
            "Chave hexadecimal deve conter exatamente ${RAP_SIZE_BYTES * 2} dígitos hexadecimais"
        }
        val out = ByteArray(RAP_SIZE_BYTES)
        for (i in 0 until RAP_SIZE_BYTES) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Caractere hexadecimal inválido na chave de licença" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun writeRap(rap: RapFile, outputDir: File): File {
        if (!outputDir.isDirectory && !outputDir.mkdirs()) {
            throw IOException("Não foi possível criar a pasta de licenças: ${outputDir.absolutePath}")
        }
        val outFile = File(outputDir, "${rap.contentId}.rap")
        val tmp = File(outputDir, ".${rap.contentId}.rap.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(rap.keyBytes)
                fos.fd.sync()
            }
            if (!tmp.renameTo(outFile)) {
                if (outFile.exists() && !outFile.delete()) {
                    throw IOException("Não foi possível substituir ${outFile.name}")
                }
                if (!tmp.renameTo(outFile)) {
                    throw IOException("Não foi possível gravar ${outFile.name}")
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        return outFile
    }

    fun scanRapDirectory(dir: File): RapScanReport {
        if (!dir.isDirectory) return RapScanReport(emptyList(), emptyList())
        val raps = ArrayList<RapFile>()
        val errors = ArrayList<RapScanError>()
        val candidates = dir.listFiles()
            ?.filter { it.isFile && it.name.lowercase().endsWith(".rap") }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()
        for (file in candidates) {
            try {
                raps += parseRapFile(file)
            } catch (t: Throwable) {
                errors += RapScanError(file, t.message ?: "Arquivo .rap inválido")
            }
        }
        return RapScanReport(raps, errors)
    }
}

/** Metadados inspecionados de um arquivo de licença `.rif`. */
data class RifInfo(
    val fileName: String,
    val version: Int,
    val licenseType: Int,
    val accountId: Long,
    val contentId: String,
    val timestampSeconds: Long,
    val hasEncryptedPayload: Boolean,
    val hasSignature: Boolean,
    val rawSizeBytes: Int,
) {
    val titleId: String? get() = ContentIdGenerator.extractTitleId(contentId)
}

/** Inspetor binário de arquivos `.rif` (cabeçalho big-endian + Content ID de 48 bytes). */
object RifInspector {
    const val MIN_HEADER_SIZE = 0x40
    const val STANDARD_RIF_SIZE = 0x98

    fun inspect(bytes: ByteArray, fileName: String = "license.rif"): RifInfo {
        require(bytes.size >= MIN_HEADER_SIZE) {
            "Arquivo .rif truncado ($fileName): ${bytes.size} bytes (mínimo $MIN_HEADER_SIZE)"
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val version = bb.getInt(0x00)
        val licenseType = bb.getInt(0x04)
        val accountId = bb.getLong(0x08)

        var end = 0x10 + 0x30
        for (i in 0x10 until (0x10 + 0x30)) {
            if (bytes[i] == 0.toByte()) {
                end = i
                break
            }
        }
        val contentId = String(bytes, 0x10, end - 0x10, Charsets.US_ASCII).trim()
        require(contentId.isNotEmpty()) { "Arquivo .rif sem Content ID válido ($fileName)" }

        val hasPayload = bytes.size >= 0x60 && (0x40 until 0x60).any { bytes[it] != 0.toByte() }
        val timestampSeconds = if (bytes.size >= 0x68) bb.getLong(0x60) else 0L
        val hasSignature = bytes.size >= STANDARD_RIF_SIZE && (0x70 until STANDARD_RIF_SIZE).any { bytes[it] != 0.toByte() }

        return RifInfo(
            fileName = fileName,
            version = version,
            licenseType = licenseType,
            accountId = accountId,
            contentId = contentId,
            timestampSeconds = timestampSeconds,
            hasEncryptedPayload = hasPayload,
            hasSignature = hasSignature,
            rawSizeBytes = bytes.size,
        )
    }

    fun inspectFile(file: File): RifInfo {
        if (!file.isFile) throw IOException("Arquivo .rif não encontrado: ${file.name}")
        if (file.length() > 64L * 1024L) throw IllegalArgumentException("Arquivo .rif muito grande: ${file.name}")
        return inspect(file.readBytes(), file.name)
    }
}

enum class LicenseMatchStatus {
    MATCHED_BY_CONTENT_ID,
    MATCHED_BY_TITLE_ID,
    MISSING_LICENSE,
    FREE_OR_SELF_SIGNED,
    ORPHAN_LICENSE,
}

data class LicensePairEntry(
    val contentId: String,
    val titleId: String?,
    val pkgFile: File?,
    val pkgTitle: String?,
    val rapFile: File?,
    val rifFile: File?,
    val protectedItemsCount: Int,
    val requiresActivation: Boolean,
    val status: LicenseMatchStatus,
)

data class LicenseMatchReport(
    val pairs: List<LicensePairEntry>,
    val unmatchedRaps: List<RapFile>,
    val unmatchedRifs: List<File>,
    val invalidRapFiles: List<RapScanError>,
    val invalidRifFiles: List<RapScanError>,
    val invalidPkgFiles: List<RapScanError> = emptyList(),
) {
    val matchedCount: Int
        get() = pairs.count {
            it.status == LicenseMatchStatus.MATCHED_BY_CONTENT_ID || it.status == LicenseMatchStatus.MATCHED_BY_TITLE_ID
        }
    val missingLicenseCount: Int
        get() = pairs.count { it.status == LicenseMatchStatus.MISSING_LICENSE }
}

/** Pareia pacotes `.pkg` com arquivos `.rap`/`.rif` de uma pasta por Content ID ou Title ID. */
object LicenseMatcher {
    fun pairPackagesAndLicenses(pkgFiles: List<File>, licenseDir: File): LicenseMatchReport {
        val rapScan = RapTools.scanRapDirectory(licenseDir)
        val invalidRifs = ArrayList<RapScanError>()
        val parsedRifs = ArrayList<Pair<File, RifInfo>>()
        if (licenseDir.isDirectory) {
            val rifCandidates = licenseDir.listFiles()
                ?.filter { it.isFile && it.name.lowercase().endsWith(".rif") }
                ?.sortedBy { it.name.lowercase() }
                ?: emptyList()
            for (rif in rifCandidates) {
                try {
                    parsedRifs += rif to RifInspector.inspectFile(rif)
                } catch (t: Throwable) {
                    invalidRifs += RapScanError(rif, t.message ?: "Arquivo .rif inválido")
                }
            }
        }

        val rapByContentId = HashMap<String, File>()
        val rapByTitleId = HashMap<String, MutableList<File>>()
        for (rap in rapScan.raps) {
            val key = rap.contentId.uppercase()
            val file = File(licenseDir, rap.fileName)
            rapByContentId.putIfAbsent(key, file)
            rap.titleId?.uppercase()?.let { tid -> rapByTitleId.getOrPut(tid) { ArrayList() }.add(file) }
        }

        val rifByContentId = HashMap<String, File>()
        val rifByTitleId = HashMap<String, MutableList<File>>()
        for ((file, info) in parsedRifs) {
            val key = info.contentId.uppercase()
            rifByContentId.putIfAbsent(key, file)
            info.titleId?.uppercase()?.let { tid -> rifByTitleId.getOrPut(tid) { ArrayList() }.add(file) }
        }

        val usedRapPaths = HashSet<String>()
        val usedRifPaths = HashSet<String>()
        val invalidPackages = ArrayList<RapScanError>()
        val pairs = ArrayList<LicensePairEntry>(pkgFiles.size)

        for (pkgFile in pkgFiles) {
            try {
                val pair = PkgArchive.open(pkgFile).use { archive ->
                    val cid = archive.header.contentId
                    val cidUpper = cid.uppercase()
                    val tid = ContentIdGenerator.extractTitleId(cid)?.uppercase()
                    val drmType = archive.metadataValue(dev.celldroid.core.format.PkgMetadataEntry.TYPE_DRM_TYPE)?.intValue
                    val sfoItem = archive.findItem("PARAM.SFO")
                    val sfo = sfoItem?.let { runCatching { SfoParser.parse(archive.readItemBytes(it, PkgInspector.MAX_SFO)) }.getOrNull() }
                    val pkgTitle = sfo?.get("TITLE")?.stringValue?.trim()?.takeIf { it.isNotEmpty() }
                    val protectedCount = archive.items.count {
                        !it.isDirectory && (it.entry.isNpdrmSelf || it.entry.isNpdrmEdat)
                    }
                    val requiresActivation = drmType == 1 || drmType == 2 || protectedCount > 0

                    val exactRap = rapByContentId[cidUpper]
                    val exactRif = rifByContentId[cidUpper]
                    val titleRap = if (exactRap == null && tid != null) rapByTitleId[tid]?.firstOrNull() else null
                    val titleRif = if (exactRif == null && tid != null) rifByTitleId[tid]?.firstOrNull() else null

                    val chosenRap = exactRap ?: titleRap
                    val chosenRif = exactRif ?: titleRif

                    val status = when {
                        exactRap != null || exactRif != null -> LicenseMatchStatus.MATCHED_BY_CONTENT_ID
                        titleRap != null || titleRif != null -> LicenseMatchStatus.MATCHED_BY_TITLE_ID
                        requiresActivation -> LicenseMatchStatus.MISSING_LICENSE
                        else -> LicenseMatchStatus.FREE_OR_SELF_SIGNED
                    }

                    LicensePairEntry(
                        contentId = cid,
                        titleId = tid,
                        pkgFile = pkgFile,
                        pkgTitle = pkgTitle,
                        rapFile = chosenRap,
                        rifFile = chosenRif,
                        protectedItemsCount = protectedCount,
                        requiresActivation = requiresActivation,
                        status = status,
                    )
                }
                pairs += pair
                pair.rapFile?.let { usedRapPaths += it.absolutePath }
                pair.rifFile?.let { usedRifPaths += it.absolutePath }
            } catch (e: Exception) {
                invalidPackages += RapScanError(pkgFile, e.message ?: "Pacote inválido")
            }
        }

        val unmatchedRaps = rapScan.raps.filter { File(licenseDir, it.fileName).absolutePath !in usedRapPaths }
        val unmatchedRifs = parsedRifs.map { it.first }.filter { it.absolutePath !in usedRifPaths }
        return LicenseMatchReport(
            pairs = pairs,
            unmatchedRaps = unmatchedRaps,
            unmatchedRifs = unmatchedRifs,
            invalidRapFiles = rapScan.invalidFiles,
            invalidRifFiles = invalidRifs,
            invalidPkgFiles = invalidPackages,
        )
    }
}

enum class LicensePkgMode {
    /** Instala em `dev_hdd0/home/<userId>/exdata/` via Caminho Customizado (`contentType = 0x09`). */
    USER_EXDATA_CUSTOM_PATH,

    /** Instala na pasta `exdata/` do usuário ativo do Console (`contentType = 0x0B`). */
    NATIVE_ACTIVE_USER,
}

data class ExdataPkgPlan(
    val entries: List<PkgVirtualEntry>,
    val contentId: String,
    val userId: String,
    val suggestedOptions: PackOptions,
    val includedFilesCount: Int,
    val mode: LicensePkgMode = LicensePkgMode.USER_EXDATA_CUSTOM_PATH,
)

/** Monta entradas virtuais para instalar licenças `.rap`/`.rif`/`.edat`/`act.dat` no Console. */
object ExdataPkgPlanner {
    private val USER_ID_HEX = Regex("^[0-9A-Fa-f]{1,8}$")
    private val ALLOWED_EXTENSIONS = setOf("rap", "rif", "edat", "dat")

    fun normalizeUserId(rawUserId: String): String {
        val trimmed = rawUserId.trim()
        require(USER_ID_HEX.matches(trimmed)) {
            "ID de usuário deve ter de 1 a 8 dígitos hexadecimais (ex.: 00000001)"
        }
        return trimmed.padStart(8, '0').lowercase()
    }

    fun buildExdataEntries(
        rapFiles: List<File> = emptyList(),
        rifFiles: List<File> = emptyList(),
        actDatFile: File? = null,
        extraExdataFiles: List<File> = emptyList(),
        userId: String = "00000001",
        contentId: String? = null,
        mode: LicensePkgMode = LicensePkgMode.USER_EXDATA_CUSTOM_PATH,
    ): ExdataPkgPlan {
        val normalizedUser = normalizeUserId(userId)
        val basePath = "dev_hdd0/home/$normalizedUser/exdata"
        val selected = LinkedHashMap<String, File>()
        var firstDetectedCid: String? = null

        for (file in rapFiles) {
            val rap = RapTools.parseRapFile(file)
            if (firstDetectedCid == null) firstDetectedCid = rap.contentId
            selected["${rap.contentId}.rap"] = file
        }
        for (file in rifFiles) {
            val rif = RifInspector.inspectFile(file)
            if (firstDetectedCid == null && ContentIdGenerator.isValid(rif.contentId)) firstDetectedCid = rif.contentId
            selected[file.name] = file
        }
        if (actDatFile != null) {
            if (!actDatFile.isFile) throw IOException("Arquivo act.dat não encontrado: ${actDatFile.name}")
            selected[actDatFile.name] = actDatFile
        }
        for (file in extraExdataFiles) {
            if (!file.isFile) throw IOException("Arquivo de licença não encontrado: ${file.name}")
            val ext = file.extension.lowercase()
            require(ext in ALLOWED_EXTENSIONS) { "Extensão não suportada para exdata: ${file.name}" }
            if (ext == "edat") {
                val npd = NpdHeaderInspector.inspectFile(file)
                if (firstDetectedCid == null && ContentIdGenerator.isValid(npd.contentId)) {
                    firstDetectedCid = npd.contentId
                }
            }
            selected[file.name] = file
        }

        require(selected.isNotEmpty()) { "Informe ao menos um arquivo .rap, .rif, .edat ou act.dat" }

        val entries = ArrayList<PkgVirtualEntry>(selected.size + 4)
        val resolvedCid = contentId?.takeIf { ContentIdGenerator.isValid(it) }
            ?: firstDetectedCid
            ?: ContentIdGenerator.generate("EXDATA001", label = "USER$normalizedUser")

        val options = when (mode) {
            LicensePkgMode.USER_EXDATA_CUSTOM_PATH -> {
                entries += PkgVirtualEntry.Directory("dev_hdd0")
                entries += PkgVirtualEntry.Directory("dev_hdd0/home")
                entries += PkgVirtualEntry.Directory("dev_hdd0/home/$normalizedUser")
                entries += PkgVirtualEntry.Directory(basePath)
                for (name in selected.keys.sorted()) {
                    val file = selected.getValue(name)
                    val entryPath = "$basePath/${PkgPaths.mapItemPath(name)}"
                    entries += PkgVirtualEntry.FromFile(entryPath, file)
                }
                PackOptions(
                    contentId = resolvedCid,
                    finalized = false,
                    profile = FolderProfile.CUSTOM_PATH,
                    contentType = 0x09,
                    drmType = 0x03,
                    packageType = 0x0E,
                    useManifest = false,
                )
            }
            LicensePkgMode.NATIVE_ACTIVE_USER -> {
                for (name in selected.keys.sorted()) {
                    val file = selected.getValue(name)
                    val entryPath = PkgPaths.mapItemPath(name)
                    val flags = if (file.extension.equals("edat", ignoreCase = true)) {
                        dev.celldroid.core.format.PkgItemEntry.DEFAULT_EDAT_FLAGS
                    } else {
                        dev.celldroid.core.format.PkgItemEntry.DEFAULT_FILE_FLAGS
                    }
                    entries += PkgVirtualEntry.FromFile(entryPath, file, flags)
                }
                PackOptions(
                    contentId = resolvedCid,
                    finalized = false,
                    profile = FolderProfile.STANDARD,
                    contentType = 0x0B,
                    drmType = 0x03,
                    packageType = 0x0E,
                    useManifest = false,
                )
            }
        }
        return ExdataPkgPlan(
            entries = entries,
            contentId = resolvedCid,
            userId = normalizedUser,
            suggestedOptions = options,
            includedFilesCount = selected.size,
            mode = mode,
        )
    }
}

data class SingleEdatPkgPlan(
    val sourceFile: File,
    val contentId: String,
    val entries: List<PkgVirtualEntry>,
    val options: PackOptions,
    val suggestedOutputName: String,
)

/** Monta pacotes atômicos para arquivos `.edat` de Avatar (`0x10`) ou Tema assinado (`0x0D`). */
object EdatContentPkgPlanner {
    const val CONTENT_TYPE_THEME_EDAT: Int = 0x0D
    const val CONTENT_TYPE_AVATAR: Int = 0x10

    fun planAvatarPkg(
        avatarEdatFile: File,
        finalized: Boolean = false,
        contentIdOverride: String? = null,
    ): SingleEdatPkgPlan = planSingleEdat(
        edatFile = avatarEdatFile,
        contentType = CONTENT_TYPE_AVATAR,
        suffix = "-AE",
        fallbackTitleId = "AVAT00001",
        finalized = finalized,
        contentIdOverride = contentIdOverride,
    )

    fun planEncryptedThemePkg(
        themeEdatFile: File,
        finalized: Boolean = true,
        contentIdOverride: String? = null,
    ): SingleEdatPkgPlan = planSingleEdat(
        edatFile = themeEdatFile,
        contentType = CONTENT_TYPE_THEME_EDAT,
        suffix = "-TE",
        fallbackTitleId = "THEM00001",
        finalized = finalized,
        contentIdOverride = contentIdOverride,
    )

    private fun planSingleEdat(
        edatFile: File,
        contentType: Int,
        suffix: String,
        fallbackTitleId: String,
        finalized: Boolean,
        contentIdOverride: String?,
    ): SingleEdatPkgPlan {
        val npd = NpdHeaderInspector.inspectFile(edatFile)
        val resolvedCid = contentIdOverride?.trim()?.uppercase()?.takeIf(ContentIdGenerator::isValid)
            ?: npd.contentId.takeIf(ContentIdGenerator::isValid)
            ?: ContentIdGenerator.generate(fallbackTitleId, label = edatFile.nameWithoutExtension)

        val safeEntryName = PkgPaths.mapItemPath(edatFile.name)
        val entry = PkgVirtualEntry.FromFile(
            path = safeEntryName,
            file = edatFile,
            flags = dev.celldroid.core.format.PkgItemEntry.DEFAULT_EDAT_FLAGS,
        )
        val options = PackOptions(
            contentId = resolvedCid,
            finalized = finalized,
            profile = FolderProfile.STANDARD,
            contentType = contentType,
            drmType = 0x03,
            packageType = 0x0E,
            useManifest = false,
        )
        return SingleEdatPkgPlan(
            sourceFile = edatFile,
            contentId = resolvedCid,
            entries = listOf(entry),
            options = options,
            suggestedOutputName = "$resolvedCid$suffix.pkg",
        )
    }
}
