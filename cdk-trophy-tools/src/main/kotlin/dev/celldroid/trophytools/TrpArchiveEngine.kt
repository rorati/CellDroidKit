package dev.celldroid.trophytools

import dev.celldroid.api.ModuleDocuments
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

class ProjectMaterializedEntry(
    val name: String,
    private val inMemoryBytes: ByteArray? = null,
    private val preservedRef: PreservedTrpEntry? = null,
    val tail16: ByteArray = ByteArray(16),
    val isPreservedUnknown: Boolean = false,
) {
    val sizeBytes: Long
        get() = preservedRef?.sizeBytes ?: requireNotNull(inMemoryBytes).size.toLong()

    fun openStream(): InputStream =
        preservedRef?.openStream() ?: requireNotNull(inMemoryBytes).inputStream()

    fun sha256Hex(): String =
        preservedRef?.sha256Hex ?: TrophyHashUtils.sha256Hex(requireNotNull(inMemoryBytes))
}

data class TrpInspectionHeader(
    val fileName: String,
    val version: Int,
    val devFlags: Int,
    val headerTail16: ByteArray,
    val actualSizeBytes: Long,
    val declaredSizeBytes: Long,
    val entryCount: Int,
    val entrySize: Int,
    val headerSha1Hex: String?,
    val computedSha1Hex: String?,
    val sha1Valid: Boolean?,
    val entries: List<TrpRawEntryMeta>,
)

data class TrpExtractSummary(
    val extractedCount: Int,
    val totalBytesWritten: Long,
    val extractedNames: List<String>,
    val destinationLabel: String,
)

data class TrpBuildSummary(
    val outputFile: File,
    val backupFile: File?,
    val backupSha256Hex: String?,
    val header: TrpInspectionHeader,
)

/**
 * Motor completo de leitura, validação, extração e reconstrução de arquivos `TROPHY.TRP`
 * (`0xDCA24D00` Big-Endian), com suporte a `TROPCONF.SFM`, `TROP.SFM`, `TROP_XX.SFM`,
 * ícones de grupos/troféus e preservação byte-a-byte de entradas desconhecidas.
 */
object TrpArchiveEngine {
    const val TRP_MAGIC: Int = 0xDCA24D00.toInt()
    const val HEADER_SIZE: Int = 0x40
    const val ENTRY_SIZE: Int = 0x40
    const val ENTRY_NAME_BYTES: Int = 32
    const val MAX_ENTRY_COUNT: Int = 10_000
    private const val STREAM_BUFFER_BYTES: Int = 64 * 1024
    private const val IN_MEMORY_PRESERVE_LIMIT: Long = 2L * 1024L * 1024L

    val LANG_SFM_REGEX: Regex = Regex("^TROP_([0-9]{2})\\.SFM$", RegexOption.IGNORE_CASE)
    val GROUP_ICON_REGEX: Regex = Regex("^GR([0-9]{3})\\.PNG$", RegexOption.IGNORE_CASE)
    val TROPHY_ICON_REGEX: Regex = Regex("^TROP([0-9]{3})\\.PNG$", RegexOption.IGNORE_CASE)
    val LOCALIZED_ICON0_REGEX: Regex = Regex("^ICON0_([0-9]{2})\\.PNG$", RegexOption.IGNORE_CASE)

    fun sanitizeEntryName(rawName: String): String {
        val trimmed = rawName.trim()
        require(trimmed.isNotEmpty() && trimmed != "." && trimmed != "..") {
            "Nome de entrada .trp vazio ou inválido"
        }
        require(trimmed.none { it == '/' || it == '\\' || it == ':' || it.code < 0x20 || it.code == 0x7F }) {
            "Caminho ou caractere inválido em entrada .trp: $trimmed"
        }
        TrophySfmCodec.ensureNotAccountUnlockFile(trimmed)
        return trimmed
    }

    fun inspectHeaderAndEntries(trpFile: File): TrpInspectionHeader {
        TrophySfmCodec.ensureNotAccountUnlockFile(trpFile.name)
        if (!trpFile.isFile) throw IOException("Arquivo TROPHY.TRP não encontrado: ${trpFile.name}")
        require(!Files.isSymbolicLink(trpFile.toPath())) { "Links simbólicos não são permitidos: ${trpFile.name}" }

        val actualSize = trpFile.length()
        require(actualSize >= HEADER_SIZE.toLong()) { "Arquivo .trp truncado (${trpFile.name})" }

        RandomAccessFile(trpFile, "r").use { raf ->
            val hdr = ByteArray(HEADER_SIZE)
            raf.seek(0L)
            raf.readFully(hdr)
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
            val magic = bb.getInt(0x00)
            require(magic == TRP_MAGIC) { "Assinatura TROPHY.TRP inválida em ${trpFile.name}" }

            val version = bb.getInt(0x04)
            require(version in 1..3) { "Versão TROPHY.TRP não suportada: $version" }

            val declaredSize = bb.getLong(0x08)
            val entryCount = bb.getInt(0x10)
            val entrySize = bb.getInt(0x14)
            val devFlags = bb.getInt(0x18)
            val headerTail16 = hdr.copyOfRange(0x30, 0x40)

            require(entryCount in 0..MAX_ENTRY_COUNT) { "Quantidade inválida de entradas no arquivo .trp: $entryCount" }
            require(entrySize in ENTRY_SIZE..512) { "Tamanho de entrada inválido no arquivo .trp: $entrySize" }

            val tableEnd = HEADER_SIZE.toLong() + entryCount.toLong() * entrySize.toLong()
            require(tableEnd <= actualSize) { "Tabela de troféus truncada em ${trpFile.name}" }
            require(declaredSize in tableEnd..actualSize) {
                "Arquivo .trp truncado ou tamanho declarado inconsistente ($declaredSize vs $actualSize)"
            }

            val sha1Bytes = hdr.copyOfRange(0x1C, 0x30)
            val hasStoredSha1 = sha1Bytes.any { it != 0.toByte() }
            val headerSha1Hex = if (version >= 2 && hasStoredSha1) {
                with(TrophyHashUtils) { sha1Bytes.toHexLower() }
            } else {
                null
            }

            val entries = ArrayList<TrpRawEntryMeta>(entryCount)
            val seenUpper = HashSet<String>(entryCount)
            val row = ByteArray(entrySize)
            for (i in 0 until entryCount) {
                raf.seek(HEADER_SIZE.toLong() + i.toLong() * entrySize.toLong())
                raf.readFully(row)
                val eb = ByteBuffer.wrap(row).order(ByteOrder.BIG_ENDIAN)
                var nul = 0
                while (nul < ENTRY_NAME_BYTES && row[nul] != 0.toByte()) nul++
                val rawName = String(row, 0, nul, Charsets.UTF_8)
                val cleanName = sanitizeEntryName(rawName)
                require(seenUpper.add(cleanName.uppercase(Locale.ROOT))) {
                    "Entrada duplicada na tabela TROPHY.TRP: $cleanName"
                }
                val offset = eb.getLong(0x20)
                val size = eb.getLong(0x28)
                require(size >= 0L && offset >= tableEnd && offset <= actualSize - size) {
                    "Entrada .trp truncada ou fora dos limites: $cleanName"
                }
                val tail16 = row.copyOfRange(0x30, 0x40)
                entries += TrpRawEntryMeta(cleanName, offset, size, tail16)
            }

            val computedSha1 = if (version >= 2) computeTrpSha1Hex(raf, actualSize) else null
            val sha1Valid = if (headerSha1Hex != null && computedSha1 != null) {
                headerSha1Hex.equals(computedSha1, ignoreCase = true)
            } else {
                null
            }

            return TrpInspectionHeader(
                fileName = trpFile.name,
                version = version,
                devFlags = devFlags,
                headerTail16 = headerTail16,
                actualSizeBytes = actualSize,
                declaredSizeBytes = declaredSize,
                entryCount = entryCount,
                entrySize = entrySize,
                headerSha1Hex = headerSha1Hex,
                computedSha1Hex = computedSha1,
                sha1Valid = sha1Valid,
                entries = entries,
            )
        }
    }

    fun openProject(
        inputFile: File,
        stagingDir: File? = null,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): TrophyProject {
        TrophySfmCodec.ensureNotAccountUnlockFile(inputFile.name)
        require(inputFile.isFile && !Files.isSymbolicLink(inputFile.toPath())) {
            "Arquivo não encontrado ou inválido: ${inputFile.name}"
        }
        return if (inputFile.extension.equals("sfm", ignoreCase = true)) {
            openStandaloneSfm(inputFile, onProgress)
        } else {
            openTrp(inputFile, stagingDir, onProgress)
        }
    }

    fun openStandaloneSfm(
        sfmFile: File,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): TrophyProject {
        TrophySfmCodec.ensureNotAccountUnlockFile(sfmFile.name)
        onProgress?.invoke(0.2f, sfmFile.name)
        val rawBytes = sfmFile.readBytes()
        if (TrophySfmCodec.isBinarySignedSfm(rawBytes)) {
            val preserved = PreservedTrpEntry.fromBytes(sfmFile.name, rawBytes, opaqueSignedConfig = true)
            return TrophyProject(
                sourceName = sfmFile.name,
                sourcePath = sfmFile.absolutePath,
                readOnlySignedConfig = true,
                sourceActualSize = rawBytes.size.toLong(),
                sourceDeclaredSize = rawBytes.size.toLong(),
                originalEntryOrder = listOf(sfmFile.name),
                preservedEntries = listOf(preserved),
                baselineSnapshots = mapOf(
                    sfmFile.name.uppercase(Locale.ROOT) to EntryDigestSnapshot(
                        sfmFile.name,
                        rawBytes.size.toLong(),
                        preserved.sha256Hex,
                    ),
                ),
            )
        }

        val parsed = TrophySfmCodec.parseSfmBytes(rawBytes)
        val siblingDir = sfmFile.parentFile
        val isRootConfigOrDefault = sfmFile.name.equals("TROPCONF.SFM", ignoreCase = true) ||
            sfmFile.name.equals("TROP.SFM", ignoreCase = true)

        val localizedDocs = LinkedHashMap<String, ParsedSfmDocument>()
        if (isRootConfigOrDefault && siblingDir != null && siblingDir.isDirectory) {
            siblingDir.listFiles().orEmpty()
                .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
                .sortedBy { it.name.uppercase(Locale.ROOT) }
                .forEach { candidate ->
                    val m = LANG_SFM_REGEX.matchEntire(candidate.name) ?: return@forEach
                    if (candidate.length() in 1L..TrophySfmCodec.MAX_SFM_XML_BYTES.toLong()) {
                        val b = runCatching { candidate.readBytes() }.getOrNull() ?: return@forEach
                        if (!TrophySfmCodec.isBinarySignedSfm(b)) {
                            val code = TrophyLanguageCatalog.normalizeCode(m.groupValues[1])
                            runCatching { TrophySfmCodec.parseSfmBytes(b) }.getOrNull()?.let { doc ->
                                localizedDocs[code] = doc
                            }
                        }
                    }
                }
        }

        val languageTitles = LinkedHashMap<String, TrophyLocalizedText>()
        val unknownLocalizedXml = LinkedHashMap<String, List<String>>()
        val baseGroupTranslations = LinkedHashMap<String, TrophyLocalizedText>()
        for ((code, doc) in localizedDocs) {
            languageTitles[code] = TrophyLocalizedText(
                name = doc.titleName?.takeIf { it.isNotEmpty() } ?: parsed.titleName.orEmpty(),
                detail = doc.titleDetail?.takeIf { it.isNotEmpty() } ?: parsed.titleDetail.orEmpty(),
            )
            if (doc.unknownElementsXml.isNotEmpty()) {
                unknownLocalizedXml[code] = doc.unknownElementsXml
            }
            doc.groups.firstOrNull { it.id == 0 }?.let { bg ->
                baseGroupTranslations[code] = TrophyLocalizedText(bg.name, bg.detail)
            }
        }

        val baseGroup = parsed.groups.firstOrNull { it.id == 0 }
        val extraGroups = parsed.groups.filter { it.id > 0 }.map { g ->
            val trans = LinkedHashMap<String, TrophyLocalizedText>()
            for ((code, doc) in localizedDocs) {
                val lg = doc.groups.firstOrNull { it.id == g.id }
                trans[code] = if (lg != null) {
                    TrophyLocalizedText(lg.name, lg.detail)
                } else {
                    TrophyLocalizedText(g.name, g.detail)
                }
            }
            TrophyGroupDef(
                id = g.id,
                defaultText = TrophyLocalizedText(g.name, g.detail),
                translations = trans,
            )
        }
        val trophies = parsed.trophies.map { t ->
            val trans = LinkedHashMap<String, TrophyLocalizedText>()
            for ((code, doc) in localizedDocs) {
                val lt = doc.trophies.firstOrNull { it.id == t.id }
                trans[code] = if (lt != null) {
                    TrophyLocalizedText(lt.name, lt.detail)
                } else {
                    TrophyLocalizedText(t.name, t.detail)
                }
            }
            TrophyEntryDef(
                id = t.id,
                grade = t.grade,
                hidden = t.hidden,
                groupId = t.groupId,
                platinumLinkId = t.platinumLinkId,
                defaultText = TrophyLocalizedText(t.name, t.detail),
                translations = trans,
            )
        }

        val icon0File = siblingDir?.resolve("ICON0.PNG")?.takeIf { it.isFile && !Files.isSymbolicLink(it.toPath()) }
        val icon0 = icon0File?.readBytes() ?: PngTools.generateBannerPng(320, 176, 0x2B5B84)

        val groupIcons = LinkedHashMap<Int, ByteArray>()
        for (g in extraGroups) {
            val gFile = siblingDir?.resolve(TrophyProject.groupIconEntryName(g.id))
                ?.takeIf { it.isFile && !Files.isSymbolicLink(it.toPath()) }
            groupIcons[g.id] = gFile?.readBytes() ?: PngTools.generateBannerPng(320, 176, 0x3D6B58)
        }

        val trophyIcons = LinkedHashMap<Int, ByteArray>()
        for (t in trophies) {
            val tFile = siblingDir?.resolve(TrophyProject.trophyIconEntryName(t.id))
                ?.takeIf { it.isFile && !Files.isSymbolicLink(it.toPath()) }
            if (tFile != null) {
                trophyIcons[t.id] = tFile.readBytes()
            } else {
                trophyIcons[t.id] = PngTools.generateTrophyIconPng(240, 240, t.grade.accentRgb)
            }
        }

        onProgress?.invoke(1.0f, sfmFile.name)
        return TrophyProject(
            sourceName = sfmFile.name,
            sourcePath = sfmFile.absolutePath,
            trpVersion = 2,
            padIdsToThreeDigits = parsed.usesThreeDigitPadding,
            confVersion = parsed.confVersion,
            rootAttributes = parsed.rootAttributes,
            unknownConfigElementsXml = parsed.unknownElementsXml,
            unknownLocalizedElementsXml = unknownLocalizedXml,
            hasSeparateDefaultTropSfm = true,
            npCommId = parsed.npCommId ?: "NPWR00001_00",
            trophySetVersion = parsed.trophySetVersion ?: "01.00",
            parentalLevel = parsed.parentalLevel,
            defaultTitle = TrophyLocalizedText(
                name = parsed.titleName.orEmpty(),
                detail = parsed.titleDetail.orEmpty(),
            ),
            languageTitles = languageTitles,
            baseGroupExplicit = baseGroup != null,
            baseGroupText = baseGroup?.let { TrophyLocalizedText(it.name, it.detail) } ?: TrophyLocalizedText(),
            baseGroupTranslations = baseGroupTranslations,
            groups = extraGroups,
            trophies = trophies,
            icon0Bytes = icon0,
            groupIcons = groupIcons,
            trophyIcons = trophyIcons,
            baselineSnapshots = mapOf(
                sfmFile.name.uppercase(Locale.ROOT) to EntryDigestSnapshot(
                    sfmFile.name,
                    rawBytes.size.toLong(),
                    TrophyHashUtils.sha256Hex(rawBytes),
                ),
            ),
        )
    }

    fun openTrp(
        trpFile: File,
        stagingDir: File? = null,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): TrophyProject {
        val header = inspectHeaderAndEntries(trpFile)
        val entries = header.entries
        val knownEntryTails = LinkedHashMap<String, ByteArray>()
        val baselineSnapshots = LinkedHashMap<String, EntryDigestSnapshot>()
        val originalOrder = entries.map { it.name }

        RandomAccessFile(trpFile, "r").use { raf ->
            fun readSmallEntry(meta: TrpRawEntryMeta, maxBytes: Int): ByteArray {
                require(meta.sizeBytes <= maxBytes.toLong()) {
                    "Entrada excede limite em memória (${meta.sizeBytes} bytes): ${meta.name}"
                }
                val out = ByteArray(meta.sizeBytes.toInt())
                raf.seek(meta.offset)
                raf.readFully(out)
                return out
            }

            fun preserveEntry(meta: TrpRawEntryMeta, opaqueSigned: Boolean = false): PreservedTrpEntry {
                return if (meta.sizeBytes <= IN_MEMORY_PRESERVE_LIMIT || stagingDir == null) {
                    val bytes = readSmallEntry(meta, 64 * 1024 * 1024)
                    PreservedTrpEntry.fromBytes(meta.name, bytes, meta.tail16, opaqueSigned)
                } else {
                    Files.createDirectories(stagingDir.toPath())
                    val staged = File(stagingDir, "preserved-${UUID.randomUUID()}.bin")
                    copySliceToFile(raf, meta.offset, meta.sizeBytes, staged)
                    PreservedTrpEntry.fromFile(meta.name, staged, meta.tail16, opaqueSigned)
                }
            }

            val configMeta = entries.firstOrNull { it.name.equals("TROPCONF.SFM", ignoreCase = true) }
            val defaultTropMeta = entries.firstOrNull { it.name.equals("TROP.SFM", ignoreCase = true) }
            val primarySfmMeta = configMeta ?: defaultTropMeta

            val configRawBytes = configMeta?.let { readSmallEntry(it, TrophySfmCodec.MAX_SFM_XML_BYTES) }
            val defaultTropRawBytes = defaultTropMeta?.let { readSmallEntry(it, TrophySfmCodec.MAX_SFM_XML_BYTES) }

            val signedOpaque = (configRawBytes != null && TrophySfmCodec.isBinarySignedSfm(configRawBytes)) ||
                (configRawBytes == null && defaultTropRawBytes != null && TrophySfmCodec.isBinarySignedSfm(defaultTropRawBytes)) ||
                (primarySfmMeta == null)

            if (signedOpaque) {
                var icon0: ByteArray? = null
                val groupIcons = LinkedHashMap<Int, ByteArray>()
                val trophyIcons = LinkedHashMap<Int, ByteArray>()
                val preserved = ArrayList<PreservedTrpEntry>()

                for ((idx, meta) in entries.withIndex()) {
                    onProgress?.invoke(
                        if (entries.isNotEmpty()) idx.toFloat() / entries.size else null,
                        meta.name,
                    )
                    val upper = meta.name.uppercase(Locale.ROOT)
                    val groupMatch = GROUP_ICON_REGEX.matchEntire(meta.name)
                    val trophyMatch = TROPHY_ICON_REGEX.matchEntire(meta.name)
                    when {
                        upper == "ICON0.PNG" && meta.sizeBytes <= PngTools.MAX_PNG_BYTES -> {
                            val bytes = readSmallEntry(meta, PngTools.MAX_PNG_BYTES)
                            icon0 = bytes
                            knownEntryTails[upper] = meta.tail16.copyOf(16)
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, TrophyHashUtils.sha256Hex(bytes))
                        }
                        groupMatch != null && meta.sizeBytes <= PngTools.MAX_PNG_BYTES -> {
                            val gid = groupMatch.groupValues[1].toInt()
                            val bytes = readSmallEntry(meta, PngTools.MAX_PNG_BYTES)
                            groupIcons[gid] = bytes
                            knownEntryTails[upper] = meta.tail16.copyOf(16)
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, TrophyHashUtils.sha256Hex(bytes))
                        }
                        trophyMatch != null && meta.sizeBytes <= PngTools.MAX_PNG_BYTES -> {
                            val tid = trophyMatch.groupValues[1].toInt()
                            val bytes = readSmallEntry(meta, PngTools.MAX_PNG_BYTES)
                            trophyIcons[tid] = bytes
                            knownEntryTails[upper] = meta.tail16.copyOf(16)
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, TrophyHashUtils.sha256Hex(bytes))
                        }
                        else -> {
                            val isSfm = upper.endsWith(".SFM")
                            val entry = preserveEntry(meta, opaqueSigned = isSfm)
                            preserved += entry
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, entry.sha256Hex)
                        }
                    }
                }

                val inferredTrophies = trophyIcons.keys.sorted().map { tid ->
                    TrophyEntryDef(
                        id = tid,
                        grade = TrophyGrade.BRONZE,
                        hidden = false,
                        groupId = 0,
                        defaultText = TrophyLocalizedText(
                            name = "TROP${TrophyProject.formatThreeDigits(tid)}",
                            detail = "",
                        ),
                    )
                }
                val inferredGroups = groupIcons.keys.filter { it > 0 }.sorted().map { gid ->
                    TrophyGroupDef(
                        id = gid,
                        defaultText = TrophyLocalizedText(
                            name = "GR${TrophyProject.formatThreeDigits(gid)}",
                            detail = "",
                        ),
                    )
                }

                onProgress?.invoke(1.0f, trpFile.name)
                return TrophyProject(
                    sourceName = trpFile.name,
                    sourcePath = trpFile.absolutePath,
                    trpVersion = header.version,
                    trpDevFlags = header.devFlags,
                    trpHeaderTail16 = header.headerTail16,
                    sourceHeaderSha1Hex = header.headerSha1Hex,
                    sourceComputedSha1Hex = header.computedSha1Hex,
                    sourceSha1Valid = header.sha1Valid,
                    sourceDeclaredSize = header.declaredSizeBytes,
                    sourceActualSize = header.actualSizeBytes,
                    readOnlySignedConfig = primarySfmMeta != null,
                    hasSeparateDefaultTropSfm = defaultTropMeta != null,
                    groups = inferredGroups,
                    trophies = inferredTrophies,
                    icon0Bytes = icon0,
                    groupIcons = groupIcons,
                    trophyIcons = trophyIcons,
                    originalEntryOrder = originalOrder,
                    knownEntryTails = knownEntryTails,
                    preservedEntries = preserved,
                    baselineSnapshots = baselineSnapshots,
                )
            }

            // XML aberto de projeto próprio
            val parsedConf = configRawBytes?.let(TrophySfmCodec::parseSfmBytes)
            val parsedDefaultTrop = if (defaultTropRawBytes != null && !TrophySfmCodec.isBinarySignedSfm(defaultTropRawBytes)) {
                TrophySfmCodec.parseSfmBytes(defaultTropRawBytes)
            } else {
                null
            }
            val structureDoc = parsedConf ?: requireNotNull(parsedDefaultTrop)
            val textDefaultDoc = parsedDefaultTrop ?: structureDoc

            if (configMeta != null && configRawBytes != null) {
                knownEntryTails["TROPCONF.SFM"] = configMeta.tail16.copyOf(16)
                baselineSnapshots["TROPCONF.SFM"] = EntryDigestSnapshot(
                    configMeta.name,
                    configMeta.sizeBytes,
                    TrophyHashUtils.sha256Hex(configRawBytes),
                )
            }
            if (defaultTropMeta != null && defaultTropRawBytes != null && parsedDefaultTrop != null) {
                knownEntryTails["TROP.SFM"] = defaultTropMeta.tail16.copyOf(16)
                baselineSnapshots["TROP.SFM"] = EntryDigestSnapshot(
                    defaultTropMeta.name,
                    defaultTropMeta.sizeBytes,
                    TrophyHashUtils.sha256Hex(defaultTropRawBytes),
                )
            }

            val localizedDocs = LinkedHashMap<String, ParsedSfmDocument>()
            val preserved = ArrayList<PreservedTrpEntry>()

            if (defaultTropMeta != null && defaultTropRawBytes != null && parsedDefaultTrop == null) {
                // TROP.SFM binário mas TROPCONF.SFM aberto: preserva o TROP.SFM opaco
                val p = PreservedTrpEntry.fromBytes(defaultTropMeta.name, defaultTropRawBytes, defaultTropMeta.tail16, opaqueSignedConfig = true)
                preserved += p
                baselineSnapshots["TROP.SFM"] = EntryDigestSnapshot(defaultTropMeta.name, defaultTropMeta.sizeBytes, p.sha256Hex)
            }

            // Descobre grupos e troféus estruturais antes de mapear ícones
            val defaultGroupsById = textDefaultDoc.groups.associateBy { it.id }
            val defaultTrophiesById = textDefaultDoc.trophies.associateBy { it.id }

            val allGroupIds = (structureDoc.groups.map { it.id } + textDefaultDoc.groups.map { it.id }).distinct()
            val hasExplicitBaseGroup = 0 in allGroupIds
            val extraGroupIds = allGroupIds.filter { it > 0 }
            val trophyIdsSet = structureDoc.trophies.map { it.id }.toSet()

            var icon0Bytes: ByteArray? = null
            val groupIcons = LinkedHashMap<Int, ByteArray>()
            val trophyIcons = LinkedHashMap<Int, ByteArray>()

            for ((idx, meta) in entries.withIndex()) {
                onProgress?.invoke(
                    if (entries.isNotEmpty()) idx.toFloat() / entries.size else null,
                    meta.name,
                )
                val upper = meta.name.uppercase(Locale.ROOT)
                if (upper == "TROPCONF.SFM" || upper == "TROP.SFM") continue

                val langMatch = LANG_SFM_REGEX.matchEntire(meta.name)
                val groupIconMatch = GROUP_ICON_REGEX.matchEntire(meta.name)
                val trophyIconMatch = TROPHY_ICON_REGEX.matchEntire(meta.name)

                when {
                    langMatch != null && meta.sizeBytes <= TrophySfmCodec.MAX_SFM_XML_BYTES -> {
                        val code = TrophyLanguageCatalog.normalizeCode(langMatch.groupValues[1])
                        val bytes = readSmallEntry(meta, TrophySfmCodec.MAX_SFM_XML_BYTES)
                        if (TrophySfmCodec.isBinarySignedSfm(bytes)) {
                            val p = PreservedTrpEntry.fromBytes(meta.name, bytes, meta.tail16, opaqueSignedConfig = true)
                            preserved += p
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, p.sha256Hex)
                        } else {
                            localizedDocs[code] = TrophySfmCodec.parseSfmBytes(bytes)
                            knownEntryTails[upper] = meta.tail16.copyOf(16)
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, TrophyHashUtils.sha256Hex(bytes))
                        }
                    }

                    upper == "ICON0.PNG" && meta.sizeBytes <= PngTools.MAX_PNG_BYTES -> {
                        val bytes = readSmallEntry(meta, PngTools.MAX_PNG_BYTES)
                        icon0Bytes = bytes
                        knownEntryTails[upper] = meta.tail16.copyOf(16)
                        baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, TrophyHashUtils.sha256Hex(bytes))
                    }

                    groupIconMatch != null && meta.sizeBytes <= PngTools.MAX_PNG_BYTES -> {
                        val gid = groupIconMatch.groupValues[1].toInt()
                        if (gid in extraGroupIds) {
                            val bytes = readSmallEntry(meta, PngTools.MAX_PNG_BYTES)
                            groupIcons[gid] = bytes
                            knownEntryTails[upper] = meta.tail16.copyOf(16)
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, TrophyHashUtils.sha256Hex(bytes))
                        } else {
                            val p = preserveEntry(meta)
                            preserved += p
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, p.sha256Hex)
                        }
                    }

                    trophyIconMatch != null && meta.sizeBytes <= PngTools.MAX_PNG_BYTES -> {
                        val tid = trophyIconMatch.groupValues[1].toInt()
                        if (tid in trophyIdsSet) {
                            val bytes = readSmallEntry(meta, PngTools.MAX_PNG_BYTES)
                            trophyIcons[tid] = bytes
                            knownEntryTails[upper] = meta.tail16.copyOf(16)
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, TrophyHashUtils.sha256Hex(bytes))
                        } else {
                            val p = preserveEntry(meta)
                            preserved += p
                            baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, p.sha256Hex)
                        }
                    }

                    else -> {
                        val p = preserveEntry(meta)
                        preserved += p
                        baselineSnapshots[upper] = EntryDigestSnapshot(meta.name, meta.sizeBytes, p.sha256Hex)
                    }
                }
            }

            val languageTitles = LinkedHashMap<String, TrophyLocalizedText>()
            val unknownLocalizedXml = LinkedHashMap<String, List<String>>()
            val baseGroupTranslations = LinkedHashMap<String, TrophyLocalizedText>()

            for ((code, doc) in localizedDocs) {
                languageTitles[code] = TrophyLocalizedText(
                    name = doc.titleName?.takeIf { it.isNotEmpty() }
                        ?: textDefaultDoc.titleName?.takeIf { it.isNotEmpty() }
                        ?: structureDoc.titleName.orEmpty(),
                    detail = doc.titleDetail?.takeIf { it.isNotEmpty() }
                        ?: textDefaultDoc.titleDetail?.takeIf { it.isNotEmpty() }
                        ?: structureDoc.titleDetail.orEmpty(),
                )
                if (doc.unknownElementsXml.isNotEmpty()) {
                    unknownLocalizedXml[code] = doc.unknownElementsXml
                }
                doc.groups.firstOrNull { it.id == 0 }?.let { bg ->
                    baseGroupTranslations[code] = TrophyLocalizedText(bg.name, bg.detail)
                }
            }

            val baseGroupDefault = (defaultGroupsById[0] ?: structureDoc.groups.firstOrNull { it.id == 0 })
                ?.let { TrophyLocalizedText(it.name, it.detail) }
                ?: TrophyLocalizedText()

            val groups = extraGroupIds.map { gid ->
                val structG = structureDoc.groups.firstOrNull { it.id == gid }
                val defG = defaultGroupsById[gid] ?: structG
                val resolvedGroupName = defG?.name?.takeIf { it.isNotEmpty() } ?: structG?.name.orEmpty()
                val resolvedGroupDetail = defG?.detail?.takeIf { it.isNotEmpty() } ?: structG?.detail.orEmpty()
                val trans = LinkedHashMap<String, TrophyLocalizedText>()
                for ((code, doc) in localizedDocs) {
                    val lg = doc.groups.firstOrNull { it.id == gid }
                    if (lg != null) {
                        trans[code] = TrophyLocalizedText(lg.name, lg.detail)
                    } else {
                        trans[code] = TrophyLocalizedText(resolvedGroupName, resolvedGroupDetail)
                    }
                }
                TrophyGroupDef(
                    id = gid,
                    defaultText = TrophyLocalizedText(
                        name = resolvedGroupName,
                        detail = resolvedGroupDetail,
                    ),
                    translations = trans,
                )
            }

            val trophies = structureDoc.trophies.map { st ->
                val defT = defaultTrophiesById[st.id]
                val defName = defT?.name?.takeIf { it.isNotEmpty() } ?: st.name
                val defDetail = defT?.detail?.takeIf { it.isNotEmpty() } ?: st.detail
                val trans = LinkedHashMap<String, TrophyLocalizedText>()
                for ((code, doc) in localizedDocs) {
                    val lt = doc.trophies.firstOrNull { it.id == st.id }
                    if (lt != null) {
                        trans[code] = TrophyLocalizedText(lt.name, lt.detail)
                    } else {
                        trans[code] = TrophyLocalizedText(defName, defDetail)
                    }
                }
                TrophyEntryDef(
                    id = st.id,
                    grade = st.grade,
                    hidden = st.hidden,
                    groupId = st.groupId,
                    platinumLinkId = st.platinumLinkId,
                    defaultText = TrophyLocalizedText(name = defName, detail = defDetail),
                    translations = trans,
                )
            }

            onProgress?.invoke(1.0f, trpFile.name)
            return TrophyProject(
                sourceName = trpFile.name,
                sourcePath = trpFile.absolutePath,
                trpVersion = header.version,
                trpDevFlags = header.devFlags,
                trpHeaderTail16 = header.headerTail16,
                sourceHeaderSha1Hex = header.headerSha1Hex,
                sourceComputedSha1Hex = header.computedSha1Hex,
                sourceSha1Valid = header.sha1Valid,
                sourceDeclaredSize = header.declaredSizeBytes,
                sourceActualSize = header.actualSizeBytes,
                readOnlySignedConfig = false,
                padIdsToThreeDigits = structureDoc.usesThreeDigitPadding,
                confVersion = structureDoc.confVersion,
                rootAttributes = structureDoc.rootAttributes,
                unknownConfigElementsXml = structureDoc.unknownElementsXml,
                unknownDefaultTropElementsXml = parsedDefaultTrop?.unknownElementsXml.orEmpty(),
                unknownLocalizedElementsXml = unknownLocalizedXml,
                hasSeparateDefaultTropSfm = parsedDefaultTrop != null || configMeta == null,
                npCommId = structureDoc.npCommId ?: textDefaultDoc.npCommId ?: "NPWR00001_00",
                trophySetVersion = structureDoc.trophySetVersion ?: textDefaultDoc.trophySetVersion ?: "01.00",
                parentalLevel = structureDoc.parentalLevel ?: textDefaultDoc.parentalLevel,
                defaultTitle = TrophyLocalizedText(
                    name = textDefaultDoc.titleName?.takeIf { it.isNotEmpty() } ?: structureDoc.titleName.orEmpty(),
                    detail = textDefaultDoc.titleDetail?.takeIf { it.isNotEmpty() } ?: structureDoc.titleDetail.orEmpty(),
                ),
                languageTitles = languageTitles,
                baseGroupExplicit = hasExplicitBaseGroup,
                baseGroupText = baseGroupDefault,
                baseGroupTranslations = baseGroupTranslations,
                groups = groups,
                trophies = trophies,
                icon0Bytes = icon0Bytes,
                groupIcons = groupIcons,
                trophyIcons = trophyIcons,
                originalEntryOrder = originalOrder,
                knownEntryTails = knownEntryTails,
                preservedEntries = preserved,
                baselineSnapshots = baselineSnapshots,
            )
        }
    }

    /**
     * Monta todas as entradas efetivas do projeto (SFMs + PNGs + entradas desconhecidas preservadas),
     * respeitando a ordem original quando disponível.
     */
    fun materializeEntries(project: TrophyProject): List<ProjectMaterializedEntry> {
        val byUpper = LinkedHashMap<String, ProjectMaterializedEntry>()

        fun tailFor(nameUpper: String): ByteArray =
            project.knownEntryTails[nameUpper]?.copyOf(16) ?: ByteArray(16)

        if (!project.readOnlySignedConfig) {
            val confBytes = TrophySfmCodec.encodeConfigSfm(project).toByteArray(Charsets.UTF_8)
            byUpper["TROPCONF.SFM"] = ProjectMaterializedEntry(
                name = "TROPCONF.SFM",
                inMemoryBytes = confBytes,
                tail16 = tailFor("TROPCONF.SFM"),
            )
            if (project.hasSeparateDefaultTropSfm &&
                project.preservedEntries.none { it.name.equals("TROP.SFM", ignoreCase = true) }
            ) {
                val tropBytes = TrophySfmCodec.encodeDefaultTropSfm(project).toByteArray(Charsets.UTF_8)
                byUpper["TROP.SFM"] = ProjectMaterializedEntry(
                    name = "TROP.SFM",
                    inMemoryBytes = tropBytes,
                    tail16 = tailFor("TROP.SFM"),
                )
            }
            for (lang in project.availableLanguages) {
                val sfmName = TrophyLanguageCatalog.sfmEntryNameFor(lang)
                val upper = sfmName.uppercase(Locale.ROOT)
                if (project.preservedEntries.any { it.name.equals(sfmName, ignoreCase = true) }) continue
                val langBytes = TrophySfmCodec.encodeLocalizedTropSfm(project, lang).toByteArray(Charsets.UTF_8)
                byUpper[upper] = ProjectMaterializedEntry(
                    name = sfmName,
                    inMemoryBytes = langBytes,
                    tail16 = tailFor(upper),
                )
            }
        }

        project.icon0Bytes?.let { icon ->
            byUpper["ICON0.PNG"] = ProjectMaterializedEntry(
                name = "ICON0.PNG",
                inMemoryBytes = icon,
                tail16 = tailFor("ICON0.PNG"),
            )
        }

        val activeGroupIds = if (project.readOnlySignedConfig) {
            project.groupIcons.keys.sorted()
        } else {
            project.groups.map { it.id }
        }
        for (gid in activeGroupIds) {
            val bytes = project.groupIcons[gid] ?: continue
            val name = TrophyProject.groupIconEntryName(gid)
            val upper = name.uppercase(Locale.ROOT)
            byUpper[upper] = ProjectMaterializedEntry(
                name = name,
                inMemoryBytes = bytes,
                tail16 = tailFor(upper),
            )
        }

        val activeTrophyIds = if (project.readOnlySignedConfig) {
            project.trophyIcons.keys.sorted()
        } else {
            project.trophies.map { it.id }
        }
        for (tid in activeTrophyIds) {
            val bytes = project.trophyIcons[tid] ?: continue
            val name = TrophyProject.trophyIconEntryName(tid)
            val upper = name.uppercase(Locale.ROOT)
            byUpper[upper] = ProjectMaterializedEntry(
                name = name,
                inMemoryBytes = bytes,
                tail16 = tailFor(upper),
            )
        }

        for (p in project.preservedEntries) {
            val upper = p.name.uppercase(Locale.ROOT)
            if (upper !in byUpper) {
                byUpper[upper] = ProjectMaterializedEntry(
                    name = p.name,
                    preservedRef = p,
                    tail16 = p.tail16.copyOf(16),
                    isPreservedUnknown = true,
                )
            }
        }

        if (project.originalEntryOrder.isEmpty()) {
            return byUpper.values.toList()
        }

        val ordered = ArrayList<ProjectMaterializedEntry>(byUpper.size)
        val emitted = HashSet<String>(byUpper.size)
        for (origName in project.originalEntryOrder) {
            val upper = origName.uppercase(Locale.ROOT)
            val item = byUpper[upper] ?: continue
            if (emitted.add(upper)) {
                ordered += item
            }
        }
        for ((upper, item) in byUpper) {
            if (emitted.add(upper)) {
                ordered += item
            }
        }
        return ordered
    }

    fun extractProjectToDirectory(
        project: TrophyProject,
        outputDir: File,
        selectedNamesUpper: Set<String>? = null,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): TrpExtractSummary {
        require(!Files.isSymbolicLink(outputDir.toPath())) { "Diretório de saída não pode ser link simbólico" }
        val allEntries = materializeEntries(project)
        val targets = if (selectedNamesUpper == null) {
            allEntries
        } else {
            allEntries.filter { it.name.uppercase(Locale.ROOT) in selectedNamesUpper }
        }
        require(targets.isNotEmpty()) { "Nenhuma entrada selecionada para extração" }

        val totalExpected = targets.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        ensureEnoughFreeSpace(outputDir.parentFile ?: outputDir, totalExpected)

        Files.createDirectories(outputDir.toPath())
        val canonicalBase = outputDir.canonicalFile.toPath()
        val writtenFiles = ArrayList<File>(targets.size)
        val extractedNames = ArrayList<String>(targets.size)
        var totalWritten = 0L

        try {
            for ((idx, entry) in targets.withIndex()) {
                val safeName = sanitizeEntryName(entry.name)
                val targetFile = File(outputDir, safeName)
                val canonicalTarget = targetFile.canonicalFile.toPath()
                require(canonicalTarget.parent == canonicalBase) {
                    "Tentativa de escrita fora do diretório de destino: $safeName"
                }
                entry.openStream().use { input ->
                    targetFile.outputStream().use { out ->
                        totalWritten += copyStreamWithProgress(
                            input = input,
                            output = out,
                            expectedBytes = entry.sizeBytes,
                            baseWritten = totalWritten,
                            totalExpected = totalExpected,
                            label = safeName,
                            itemIndex = idx,
                            itemCount = targets.size,
                            onProgress = onProgress,
                        )
                    }
                }
                writtenFiles += targetFile
                extractedNames += safeName
            }
            onProgress?.invoke(1.0f, outputDir.name)
            return TrpExtractSummary(
                extractedCount = extractedNames.size,
                totalBytesWritten = totalWritten,
                extractedNames = extractedNames,
                destinationLabel = outputDir.absolutePath,
            )
        } catch (failure: Throwable) {
            writtenFiles.forEach { runCatching { it.delete() } }
            throw failure
        }
    }

    fun extractProjectToSafDirectory(
        project: TrophyProject,
        documents: ModuleDocuments,
        parentTreeUri: String,
        subFolderName: String,
        selectedNamesUpper: Set<String>? = null,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): TrpExtractSummary {
        val allEntries = materializeEntries(project)
        val targets = if (selectedNamesUpper == null) {
            allEntries
        } else {
            allEntries.filter { it.name.uppercase(Locale.ROOT) in selectedNamesUpper }
        }
        require(targets.isNotEmpty()) { "Nenhuma entrada selecionada para extração" }

        val cleanFolder = uniqueSafChildName(documents, parentTreeUri, sanitizeEntryName(subFolderName))
        val targetFolderUri = documents.create(parentTreeUri, cleanFolder, directory = true)
        val totalExpected = targets.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        val createdUris = ArrayList<String>(targets.size)
        val extractedNames = ArrayList<String>(targets.size)
        var totalWritten = 0L

        try {
            for ((idx, entry) in targets.withIndex()) {
                val safeName = sanitizeEntryName(entry.name)
                val docUri = documents.create(targetFolderUri, safeName, directory = false)
                createdUris += docUri
                entry.openStream().use { input ->
                    documents.writeNew(docUri).use { out ->
                        totalWritten += copyStreamWithProgress(
                            input = input,
                            output = out,
                            expectedBytes = entry.sizeBytes,
                            baseWritten = totalWritten,
                            totalExpected = totalExpected,
                            label = safeName,
                            itemIndex = idx,
                            itemCount = targets.size,
                            onProgress = onProgress,
                        )
                    }
                }
                extractedNames += safeName
            }
            onProgress?.invoke(1.0f, cleanFolder)
            return TrpExtractSummary(
                extractedCount = extractedNames.size,
                totalBytesWritten = totalWritten,
                extractedNames = extractedNames,
                destinationLabel = "$parentTreeUri/$cleanFolder",
            )
        } catch (failure: Throwable) {
            createdUris.asReversed().forEach { runCatching { documents.delete(it) } }
            runCatching { documents.delete(targetFolderUri) }
            throw failure
        }
    }

    /**
     * Reconstrói o projeto em um arquivo `.TRP` válido com alinhamento de 16 bytes e SHA-1 de cabeçalho.
     * Se [outputFile] já existir, exige [allowOverwrite] = `true`, cria um backup verificável (`.bak`
     * com SHA-256 conferido) e restaura automaticamente em caso de falha.
     */
    fun buildProjectToTrp(
        project: TrophyProject,
        outputFile: File,
        allowOverwrite: Boolean = false,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): TrpBuildSummary {
        val entries = materializeEntries(project)
        return buildMaterializedEntriesToTrp(
            entries = entries,
            outputFile = outputFile,
            version = project.trpVersion.coerceIn(1, 3),
            devFlags = project.trpDevFlags,
            headerTail16 = project.trpHeaderTail16,
            allowOverwrite = allowOverwrite,
            onProgress = onProgress,
        )
    }

    fun buildMaterializedEntriesToTrp(
        entries: List<ProjectMaterializedEntry>,
        outputFile: File,
        version: Int = 2,
        devFlags: Int = 0,
        headerTail16: ByteArray = ByteArray(16),
        allowOverwrite: Boolean = false,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): TrpBuildSummary {
        require(entries.size in 1..MAX_ENTRY_COUNT) {
            "Informe de 1 a $MAX_ENTRY_COUNT entradas para montar TROPHY.TRP"
        }
        require(version in 1..3) { "Versão TROPHY.TRP inválida: $version" }

        val normalized = ArrayList<Pair<String, ProjectMaterializedEntry>>(entries.size)
        val seenUpper = HashSet<String>(entries.size)
        for (entry in entries) {
            val clean = sanitizeEntryName(entry.name)
            val nameBytes = clean.toByteArray(Charsets.UTF_8)
            require(nameBytes.size < ENTRY_NAME_BYTES) {
                "Nome da entrada excede ${ENTRY_NAME_BYTES - 1} bytes UTF-8: $clean"
            }
            require(seenUpper.add(clean.uppercase(Locale.ROOT))) {
                "Entrada duplicada ao montar TROPHY.TRP: $clean"
            }
            normalized += clean to entry
        }

        val parentDir = outputFile.canonicalFile.parentFile
            ?: throw IOException("Diretório pai inválido para ${outputFile.path}")
        Files.createDirectories(parentDir.toPath())
        require(!Files.isSymbolicLink(parentDir.toPath())) { "Diretório de saída não pode ser link simbólico" }
        if (outputFile.exists()) {
            require(!Files.isSymbolicLink(outputFile.toPath()) && outputFile.isFile) {
                "Destino inválido para arquivo .trp: ${outputFile.name}"
            }
            require(allowOverwrite) {
                "O arquivo de destino já existe (${outputFile.name}); confirme a sobrescrita ou escolha novo nome"
            }
        }

        val tableSize = normalized.size.toLong() * ENTRY_SIZE.toLong()
        var dataCursor = align16(HEADER_SIZE.toLong() + tableSize)
        val tableBytes = ByteArray(tableSize.toInt())
        val eb = ByteBuffer.wrap(tableBytes).order(ByteOrder.BIG_ENDIAN)

        for ((i, pair) in normalized.withIndex()) {
            val (name, item) = pair
            val size = item.sizeBytes
            require(size >= 0L && dataCursor <= Long.MAX_VALUE - 16L - size) {
                "Tamanho de entrada inválido em TROPHY.TRP: $name"
            }
            val rowOff = i * ENTRY_SIZE
            val nb = name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nb, 0, tableBytes, rowOff, nb.size)
            eb.putLong(rowOff + 0x20, dataCursor)
            eb.putLong(rowOff + 0x28, size)
            val tail = item.tail16
            System.arraycopy(tail, 0, tableBytes, rowOff + 0x30, minOf(16, tail.size))
            dataCursor += align16(size)
        }
        val totalSize = dataCursor
        ensureEnoughFreeSpace(parentDir, totalSize + (if (outputFile.exists()) outputFile.length() else 0L))

        var backupFile: File? = null
        var backupSha256: String? = null
        if (outputFile.exists()) {
            val originalHash = TrophyHashUtils.sha256Hex(outputFile)
            val bak = File(parentDir, "${outputFile.name}.bak")
            copyFileSynced(outputFile, bak)
            val verifiedBakHash = TrophyHashUtils.sha256Hex(bak)
            check(originalHash == verifiedBakHash) {
                "Falha na verificação SHA-256 do backup antes de sobrescrever ${outputFile.name}"
            }
            backupFile = bak
            backupSha256 = verifiedBakHash
        }

        val tmpFile = File(parentDir, ".trp-build-${UUID.randomUUID()}.tmp")
        try {
            val hdr = ByteArray(HEADER_SIZE)
            val hb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
            hb.putInt(0x00, TRP_MAGIC)
            hb.putInt(0x04, version)
            hb.putLong(0x08, totalSize)
            hb.putInt(0x10, normalized.size)
            hb.putInt(0x14, ENTRY_SIZE)
            hb.putInt(0x18, devFlags)
            System.arraycopy(headerTail16, 0, hdr, 0x30, minOf(16, headerTail16.size))

            val sha1Digest = if (version >= 2) MessageDigest.getInstance("SHA-1") else null
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            val padding = ByteArray(16)

            RandomAccessFile(tmpFile, "rw").use { out ->
                fun emit(data: ByteArray, length: Int = data.size) {
                    if (length <= 0) return
                    out.write(data, 0, length)
                    sha1Digest?.update(data, 0, length)
                }

                emit(hdr)
                emit(tableBytes)
                val headerPad = (align16(out.filePointer) - out.filePointer).toInt()
                if (headerPad > 0) emit(padding, headerPad)

                for ((idx, pair) in normalized.withIndex()) {
                    val (name, item) = pair
                    val expected = eb.getLong(idx * ENTRY_SIZE + 0x28)
                    var remaining = expected
                    item.openStream().use { input ->
                        while (remaining > 0L) {
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val n = input.read(buffer, 0, toRead)
                            if (n <= 0) throw IOException("Entrada truncada durante montagem: $name")
                            emit(buffer, n)
                            remaining -= n.toLong()
                            onProgress?.invoke(
                                if (totalSize > 0L) out.filePointer.toFloat() / totalSize.toFloat() else null,
                                name,
                            )
                        }
                        if (input.read() != -1) {
                            throw IOException("Tamanho da entrada mudou durante montagem: $name")
                        }
                    }
                    val padLen = (align16(out.filePointer) - out.filePointer).toInt()
                    if (padLen > 0) emit(padding, padLen)
                }

                check(out.filePointer == totalSize) {
                    "Tamanho final inesperado do arquivo .trp (${out.filePointer} vs $totalSize)"
                }
                if (sha1Digest != null) {
                    out.seek(0x1C)
                    out.write(sha1Digest.digest())
                }
                out.fd.sync()
            }

            // Valida o arquivo temporário antes de promovê-lo ao destino
            val verifiedHeader = inspectHeaderAndEntries(tmpFile)
            check(verifiedHeader.sha1Valid != false) { "Falha na conferência SHA-1 do arquivo .trp gerado" }

            moveAtomicallyWithFallback(tmpFile, outputFile)
            onProgress?.invoke(1.0f, outputFile.name)
            return TrpBuildSummary(
                outputFile = outputFile,
                backupFile = backupFile,
                backupSha256Hex = backupSha256,
                header = verifiedHeader.copy(fileName = outputFile.name),
            )
        } catch (failure: Throwable) {
            runCatching { tmpFile.delete() }
            if (backupFile != null && backupSha256 != null) {
                runCatching {
                    if (!outputFile.isFile || TrophyHashUtils.sha256Hex(outputFile) != backupSha256) {
                        copyFileSynced(backupFile, outputFile)
                    }
                }
            }
            throw failure
        }
    }

    /**
     * Reconstrói o projeto em um arquivo `.TRP` temporário validado e copia por fluxo para
     * uma pasta SAF escolhida via [ModuleDocuments], sem sobrescrever documentos existentes.
     */
    fun exportBuiltTrpToSafDirectory(
        project: TrophyProject,
        documents: ModuleDocuments,
        parentTreeUri: String,
        desiredFileName: String,
        stagingDir: File,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): Pair<String, TrpInspectionHeader> {
        Files.createDirectories(stagingDir.toPath())
        val stagedTrp = File(stagingDir, ".saf-export-${UUID.randomUUID()}.trp")
        var createdDocUri: String? = null
        try {
            val built = buildProjectToTrp(
                project = project,
                outputFile = stagedTrp,
                allowOverwrite = true,
                onProgress = { frac, label ->
                    onProgress?.invoke(frac?.let { it * 0.7f }, label)
                },
            )
            val safeName = uniqueSafChildName(
                documents = documents,
                parentUri = parentTreeUri,
                desiredName = sanitizeEntryName(desiredFileName),
            )
            val docUri = documents.create(parentTreeUri, safeName, directory = false)
            createdDocUri = docUri
            val total = stagedTrp.length().coerceAtLeast(1L)
            stagedTrp.inputStream().use { input ->
                documents.writeNew(docUri).use { out ->
                    val buf = ByteArray(STREAM_BUFFER_BYTES)
                    var copied = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        copied += n.toLong()
                        onProgress?.invoke(0.7f + 0.3f * (copied.toFloat() / total.toFloat()).coerceIn(0f, 1f), safeName)
                    }
                }
            }
            onProgress?.invoke(1.0f, safeName)
            return "$parentTreeUri/$safeName" to built.header.copy(fileName = safeName)
        } catch (failure: Throwable) {
            createdDocUri?.let { runCatching { documents.delete(it) } }
            throw failure
        } finally {
            runCatching { stagedTrp.delete() }
        }
    }

    fun uniqueSafChildName(documents: ModuleDocuments, parentUri: String, desiredName: String): String {
        val existing = documents.list(parentUri).mapTo(HashSet()) { it.name.uppercase(Locale.ROOT) }
        if (desiredName.uppercase(Locale.ROOT) !in existing) return desiredName
        val dot = desiredName.lastIndexOf('.')
        val stem = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        for (i in 1..999) {
            val candidate = "$stem-$i$ext"
            if (candidate.uppercase(Locale.ROOT) !in existing) return candidate
        }
        return "$stem-${UUID.randomUUID().toString().take(8)}$ext"
    }

    private fun computeTrpSha1Hex(raf: RandomAccessFile, totalBytes: Long): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        raf.seek(0L)
        val firstBlockLen = minOf(totalBytes, STREAM_BUFFER_BYTES.toLong()).toInt()
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        raf.readFully(buf, 0, firstBlockLen)
        for (i in 0x1C until minOf(0x30, firstBlockLen)) {
            buf[i] = 0
        }
        sha1.update(buf, 0, firstBlockLen)
        var remaining = totalBytes - firstBlockLen.toLong()
        while (remaining > 0L) {
            val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) throw IOException("Leitura interrompida ao verificar SHA-1 do arquivo .trp")
            sha1.update(buf, 0, n)
            remaining -= n.toLong()
        }
        return with(TrophyHashUtils) { sha1.digest().toHexLower() }
    }

    private fun copySliceToFile(raf: RandomAccessFile, offset: Long, sizeBytes: Long, dest: File) {
        raf.seek(offset)
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var remaining = sizeBytes
        dest.outputStream().use { out ->
            while (remaining > 0L) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n <= 0) throw IOException("Dados .trp truncados durante cópia temporária")
                out.write(buf, 0, n)
                remaining -= n.toLong()
            }
        }
    }

    private fun copyStreamWithProgress(
        input: InputStream,
        output: OutputStream,
        expectedBytes: Long,
        baseWritten: Long,
        totalExpected: Long,
        label: String,
        itemIndex: Int,
        itemCount: Int,
        onProgress: ((Float?, String) -> Unit)?,
    ): Long {
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var writtenForEntry = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            writtenForEntry += n.toLong()
            val overall = baseWritten + writtenForEntry
            val frac = if (totalExpected > 0L) {
                (overall.toFloat() / totalExpected.toFloat()).coerceIn(0f, 1f)
            } else {
                (itemIndex + 1).toFloat() / itemCount.coerceAtLeast(1).toFloat()
            }
            onProgress?.invoke(frac, label)
        }
        if (writtenForEntry != expectedBytes) {
            throw IOException("Tamanho divergente ao extrair $label ($writtenForEntry vs $expectedBytes)")
        }
        return writtenForEntry
    }

    private fun copyFileSynced(src: File, dst: File) {
        RandomAccessFile(src, "r").use { input ->
            RandomAccessFile(dst, "rw").use { output ->
                output.setLength(0L)
                val buf = ByteArray(STREAM_BUFFER_BYTES)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                }
                output.fd.sync()
            }
        }
    }

    private fun moveAtomicallyWithFallback(tmpFile: File, targetFile: File) {
        try {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun ensureEnoughFreeSpace(dir: File, requiredBytes: Long) {
        if (requiredBytes <= 0L) return
        val probe = generateSequence(dir.canonicalFile) { it.parentFile }.firstOrNull { it.exists() } ?: return
        val usable = probe.usableSpace
        // Alguns filesystems virtuais retornam 0 para usableSpace; só bloqueia quando reporta valor positivo insuficiente.
        if (usable > 0L && usable < requiredBytes + 256L * 1024L) {
            throw IOException("Espaço livre insuficiente no armazenamento ($usable bytes disponíveis, $requiredBytes necessários)")
        }
    }

    private fun align16(value: Long): Long = (value + 15L) and 15L.inv()
}
