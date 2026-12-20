package dev.celldroid.downloads

import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoFormatException
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.updates.TitleUpdateChecker
import dev.celldroid.core.updates.TitleUpdateLookupResult
import dev.celldroid.core.updates.TitleUpdateManifest
import dev.celldroid.core.updates.TitleUpdatePackage
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Extrai identificadores e metadados de arquivos `PARAM.SFO` ou pacotes `.PKG` em streaming O(1),
 * sem carregar pacotes grandes na memória e usando exclusivamente as classes autorizadas de `:core-pkg`.
 */
object LocalPackageMetadataReader {
    private const val SFO_MAGIC_LE = 0x46535000 // "\u0000PSF" em little-endian
    private const val PKG_MAGIC_BE = 0x7F504B47 // "\u007FPKG" em big-endian
    private const val PKG_HEADER_BYTES = 0xC0
    private const val PKG_REVISION_DEBUG = 0x0000
    private const val PKG_ITEM_ENTRY_BYTES = 32
    private const val MAX_SFO_BYTES = 1024 * 1024
    private const val MAX_PKG_METADATA_BYTES = 64 * 1024
    private const val MAX_SCANNED_PKG_ITEMS = 512
    private const val MAX_PKG_NAME_REGION_BYTES = 256 * 1024

    private const val TLV_TITLE_ID = 0x06
    private const val TLV_APP_VERSION = 0x08

    fun readFromFile(file: File): LocalPackageMetadata {
        if (!file.isFile) throw IOException("File not found: ${file.name}")
        return FileInputStream(file).buffered().use { readFromStream(it, file.name) }
    }

    fun readFromStream(input: InputStream, sourceLabel: String): LocalPackageMetadata {
        val prefix = readAtMost(input, 4)
        if (prefix.size < 4) throw IOException("File too short")
        val magicLe = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN).int
        val magicBe = ByteBuffer.wrap(prefix).order(ByteOrder.BIG_ENDIAN).int
        return when {
            magicLe == SFO_MAGIC_LE -> parseSfoStream(prefix, input, sourceLabel)
            magicBe == PKG_MAGIC_BE -> parsePkgStream(prefix, input, sourceLabel)
            else -> throw IOException("Unsupported file signature")
        }
    }

    private fun parseSfoStream(prefix4: ByteArray, rest: InputStream, sourceLabel: String): LocalPackageMetadata {
        val remaining = readAtMost(rest, MAX_SFO_BYTES - prefix4.size + 1)
        if (prefix4.size + remaining.size > MAX_SFO_BYTES) {
            throw IOException("Parameter file exceeds size limit")
        }
        val full = ByteArray(prefix4.size + remaining.size)
        System.arraycopy(prefix4, 0, full, 0, prefix4.size)
        System.arraycopy(remaining, 0, full, prefix4.size, remaining.size)
        val doc = try {
            SfoParser.parse(full)
        } catch (e: SfoFormatException) {
            throw IOException(e.message ?: "Invalid parameter file", e)
        }
        return metadataFromSfo(doc, sourceLabel, fallbackContentId = null, fallbackTitleId = null)
    }

    private fun parsePkgStream(prefix4: ByteArray, rest: InputStream, sourceLabel: String): LocalPackageMetadata {
        val tailHeader = readExact(rest, PKG_HEADER_BYTES - 4)
        val header = ByteArray(PKG_HEADER_BYTES)
        System.arraycopy(prefix4, 0, header, 0, 4)
        System.arraycopy(tailHeader, 0, header, 4, tailHeader.size)
        var cursor = PKG_HEADER_BYTES.toLong()

        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val revision = bb.getShort(0x04).toInt() and 0xFFFF
        val metadataOffset = bb.getInt(0x08)
        val metadataCount = bb.getInt(0x0C)
        val itemCount = bb.getInt(0x14)
        val totalSize = bb.getLong(0x18)
        val dataOffset = bb.getLong(0x20)
        val dataSize = bb.getLong(0x28)

        if (metadataOffset < PKG_HEADER_BYTES || metadataCount !in 0..1024 ||
            dataOffset < metadataOffset || dataSize < 0L || totalSize < dataOffset + dataSize
        ) {
            throw IOException("Invalid package header geometry")
        }

        val cidBytes = header.copyOfRange(0x30, 0x60)
        val nulIdx = cidBytes.indexOf(0).let { if (it < 0) cidBytes.size else it }
        val contentId = String(cidBytes, 0, nulIdx, StandardCharsets.US_ASCII).trim()
            .takeIf { it.isNotEmpty() }
        val qaDigest = header.copyOfRange(0x60, 0x70)

        // Lê os metadados TLV em texto claro antes da área de dados
        var tlvTitleId: String? = null
        var tlvVersion: String? = null
        if (metadataCount > 0 && metadataOffset.toLong() >= cursor) {
            skipExact(rest, metadataOffset.toLong() - cursor)
            cursor = metadataOffset.toLong()
            val metaWindow = minOf(dataOffset - cursor, MAX_PKG_METADATA_BYTES.toLong()).toInt()
            if (metaWindow >= 8) {
                val metaBytes = readAtMost(rest, metaWindow)
                cursor += metaBytes.size
                val parsedTlv = parsePlaintextTlvs(metaBytes, metadataCount)
                tlvTitleId = parsedTlv.first
                tlvVersion = parsedTlv.second
            }
        }

        // Em pacotes Debug (revision == 0x0000), descriptografa PARAM.SFO em streaming com keystream SHA-1
        var embeddedSfo: SfoDocument? = null
        if (revision == PKG_REVISION_DEBUG && itemCount > 0 && dataOffset >= cursor) {
            embeddedSfo = runCatching {
                skipExact(rest, dataOffset - cursor)
                cursor = dataOffset
                extractDebugPkgSfo(rest, qaDigest, itemCount, dataSize)
            }.getOrNull()
        }

        if (embeddedSfo != null) {
            return metadataFromSfo(
                doc = embeddedSfo,
                sourceLabel = sourceLabel,
                fallbackContentId = contentId,
                fallbackTitleId = tlvTitleId,
                fallbackVersion = tlvVersion,
            )
        }

        val extractedId = extractTitleIdCandidate(tlvTitleId)
            ?: extractTitleIdCandidate(contentId)
            ?: extractTitleIdCandidate(sourceLabel)
            ?: throw IOException("Package does not contain a valid title identifier")

        return LocalPackageMetadata(
            sourceLabel = sourceLabel,
            titleId = extractedId,
            contentId = contentId,
            title = null,
            localVersion = VersionComparator.normalizeDisplay(tlvVersion),
            category = null,
            minSystemVersion = null,
        )
    }

    private fun parsePlaintextTlvs(bytes: ByteArray, count: Int): Pair<String?, String?> {
        var pos = 0
        var titleId: String? = null
        var version: String? = null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        repeat(count) {
            if (pos + 8 > bytes.size) return titleId to version
            val type = bb.getInt(pos)
            val len = bb.getInt(pos + 4)
            if (len < 0 || pos + 8L + len > bytes.size) return titleId to version
            val valStart = pos + 8
            when (type) {
                TLV_TITLE_ID -> {
                    val raw = String(bytes, valStart, len, StandardCharsets.US_ASCII).trimEnd('\u0000').trim()
                    if (raw.isNotEmpty()) titleId = raw
                }
                TLV_APP_VERSION -> {
                    if (len >= 4) {
                        val ascii = String(bytes, valStart, len, StandardCharsets.US_ASCII).trimEnd('\u0000').trim()
                        if (ascii.any { it.isDigit() } && ascii.all { it.isDigit() || it == '.' }) {
                            version = ascii
                        }
                    }
                }
            }
            pos += 8 + len
        }
        return titleId to version
    }

    private data class RawPkgEntry(
        val nameOffset: Int,
        val nameSize: Int,
        val dataOffset: Long,
        val dataSize: Long,
        val isDirectory: Boolean,
    )

    private fun extractDebugPkgSfo(
        dataStream: InputStream,
        qaDigest16: ByteArray,
        itemCount: Int,
        dataSize: Long,
    ): SfoDocument? {
        val scanned = minOf(itemCount, MAX_SCANNED_PKG_ITEMS)
        val tableBytesLen = scanned * PKG_ITEM_ENTRY_BYTES
        if (tableBytesLen.toLong() > dataSize) return null

        val tableBuf = readExact(dataStream, tableBytesLen)
        var relCursor = tableBytesLen.toLong()
        xorDebugKeystreamAtOffset(qaDigest16, 0L, tableBuf)

        val bb = ByteBuffer.wrap(tableBuf).order(ByteOrder.BIG_ENDIAN)
        val entries = ArrayList<RawPkgEntry>(scanned)
        var minNameOff = Int.MAX_VALUE
        var maxNameEnd = 0
        for (i in 0 until scanned) {
            val base = i * PKG_ITEM_ENTRY_BYTES
            val nameOff = bb.getInt(base)
            val nameSize = bb.getInt(base + 4)
            val itemDataOff = bb.getLong(base + 8)
            val itemDataSize = bb.getLong(base + 16)
            val flags = bb.getInt(base + 24)
            val type = flags and 0xFF
            val isDir = type == 0x04 || type == 0x12
            if (nameOff < 0 || nameSize !in 0..4096 || nameOff.toLong() + nameSize > dataSize) continue
            if (itemDataOff < 0L || itemDataSize < 0L || itemDataOff + itemDataSize > dataSize) continue
            entries += RawPkgEntry(nameOff, nameSize, itemDataOff, itemDataSize, isDir)
            if (!isDir && nameSize > 0) {
                minNameOff = minOf(minNameOff, nameOff)
                maxNameEnd = maxOf(maxNameEnd, nameOff + nameSize)
            }
        }
        if (entries.isEmpty() || minNameOff == Int.MAX_VALUE) return null
        val nameRegionLen = maxNameEnd - minNameOff
        if (minNameOff.toLong() < relCursor || nameRegionLen !in 1..MAX_PKG_NAME_REGION_BYTES) return null

        skipExact(dataStream, minNameOff.toLong() - relCursor)
        relCursor = minNameOff.toLong()
        val nameRegion = readExact(dataStream, nameRegionLen)
        relCursor += nameRegionLen
        xorDebugKeystreamAtOffset(qaDigest16, minNameOff.toLong(), nameRegion)

        val sfoEntry = entries.firstOrNull { entry ->
            if (entry.isDirectory || entry.nameSize <= 0 || entry.dataSize !in 20L..MAX_SFO_BYTES.toLong()) {
                false
            } else {
                val localOff = entry.nameOffset - minNameOff
                var end = localOff
                val limit = localOff + entry.nameSize
                while (end < limit && nameRegion[end] != 0.toByte()) end++
                val rawName = String(nameRegion, localOff, end - localOff, StandardCharsets.UTF_8)
                rawName.equals("PARAM.SFO", ignoreCase = true) ||
                    rawName.substringAfterLast('/').equals("PARAM.SFO", ignoreCase = true)
            }
        } ?: return null

        if (sfoEntry.dataOffset < relCursor) return null
        skipExact(dataStream, sfoEntry.dataOffset - relCursor)
        val sfoBytes = readExact(dataStream, sfoEntry.dataSize.toInt())
        xorDebugKeystreamAtOffset(qaDigest16, sfoEntry.dataOffset, sfoBytes)
        return runCatching { SfoParser.parse(sfoBytes) }.getOrNull()
    }

    internal fun xorDebugKeystreamAtOffset(qaDigest16: ByteArray, relOffset: Long, data: ByteArray) {
        if (data.isEmpty()) return
        val sha = MessageDigest.getInstance("SHA-1")
        val seed = ByteArray(64)
        System.arraycopy(qaDigest16, 0, seed, 0x00, 8)
        System.arraycopy(qaDigest16, 0, seed, 0x08, 8)
        System.arraycopy(qaDigest16, 8, seed, 0x10, 8)
        System.arraycopy(qaDigest16, 8, seed, 0x18, 8)

        var pos = 0
        var currentOffset = relOffset
        while (pos < data.size) {
            val block = currentOffset ushr 4
            val head = (currentOffset and 15L).toInt()
            for (i in 0 until 8) {
                seed[0x38 + i] = (block ushr (56 - 8 * i)).toByte()
            }
            sha.reset()
            val ks = sha.digest(seed)
            val n = minOf(16 - head, data.size - pos)
            for (i in 0 until n) {
                data[pos + i] = (data[pos + i].toInt() xor ks[head + i].toInt()).toByte()
            }
            pos += n
            currentOffset += n
        }
    }

    private fun metadataFromSfo(
        doc: SfoDocument,
        sourceLabel: String,
        fallbackContentId: String?,
        fallbackTitleId: String?,
        fallbackVersion: String? = null,
    ): LocalPackageMetadata {
        val sfoContentId = doc.getString("CONTENT_ID")?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackContentId
        val resolvedTitleId = extractTitleIdCandidate(doc.titleId)
            ?: extractTitleIdCandidate(sfoContentId)
            ?: extractTitleIdCandidate(fallbackTitleId)
            ?: throw IOException("Parameter file does not contain a valid title identifier")
        val versionRaw = doc.appVer?.takeIf { it.isNotBlank() }
            ?: doc.version?.takeIf { it.isNotBlank() }
            ?: fallbackVersion
        return LocalPackageMetadata(
            sourceLabel = sourceLabel,
            titleId = resolvedTitleId,
            contentId = sfoContentId,
            title = doc.title?.trim()?.takeIf { it.isNotEmpty() },
            localVersion = VersionComparator.normalizeDisplay(versionRaw),
            category = doc.category?.trim()?.takeIf { it.isNotEmpty() },
            minSystemVersion = DownloadsFormatters.formatSystemVersion(doc.systemVer),
        )
    }

    fun extractTitleIdCandidate(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val upper = text.uppercase(Locale.US)
        if (DownloadsRegexCatalog.CONTENT_ID_REGEX.matches(upper)) {
            return upper.substring(7, 16)
        }
        DownloadsRegexCatalog.CONTENT_ID_FINDER_REGEX.find(upper)?.let { m ->
            return m.groupValues[1].substring(7, 16)
        }
        return runCatching { TitleUpdateChecker.normalizeTitleId(upper) }.getOrNull()
    }

    private fun readAtMost(input: InputStream, maxBytes: Int): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buf = ByteArray(8192)
        var remaining = maxBytes
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var pos = 0
        while (pos < count) {
            val n = input.read(out, pos, count - pos)
            if (n < 0) throw EOFException("Unexpected end of stream")
            pos += n
        }
        return out
    }

    private fun skipExact(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val n = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (n < 0) throw EOFException("Unexpected end of stream while skipping")
                remaining -= n.toLong()
            }
        }
    }
}

/** Resposta de manifesto obtida pelo cliente HTTP do módulo para consulta de atualizações. */
data class RawUpdateManifestFetch(
    val httpStatus: Int,
    val body: String,
    val truncated: Boolean = false,
)

/**
 * Serviço de consulta e auditoria de atualizações de títulos baseado em [TitleUpdateChecker].
 * Separa claramente identificador inválido, versão atual, atualização disponível, título desconhecido,
 * manifesto XML inválido e fonte indisponível.
 */
class GameUpdateService(
    private val fetcher: suspend (url: String) -> RawUpdateManifestFetch,
) {
    suspend fun checkTitleUpdates(
        rawTitleIdOrContentId: String,
        rawLocalVersion: String?,
        fallbackDetectedTitle: String? = null,
    ): UpdateAuditSummary {
        val queried = rawTitleIdOrContentId.trim()
        val normalizedId = LocalPackageMetadataReader.extractTitleIdCandidate(queried)
            ?: return UpdateAuditSummary(
                state = UpdateCheckState.INVALID_ID,
                queriedId = queried,
            )

        val normalizedLocalVer = VersionComparator.normalizeDisplay(rawLocalVersion)
        val manifestUrl = TitleUpdateChecker.buildUpdateXmlUrl(normalizedId)

        val response = try {
            fetcher(manifestUrl)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return UpdateAuditSummary(
                state = UpdateCheckState.SOURCE_UNAVAILABLE,
                queriedId = queried,
                normalizedTitleId = normalizedId,
                localVersion = normalizedLocalVer,
                detectedTitle = fallbackDetectedTitle,
                detailMessage = e.message,
            )
        }

        if (response.httpStatus == 404) {
            return UpdateAuditSummary(
                state = UpdateCheckState.UNKNOWN_TITLE,
                queriedId = queried,
                normalizedTitleId = normalizedId,
                localVersion = normalizedLocalVer,
                detectedTitle = fallbackDetectedTitle,
            )
        }

        if (response.httpStatus !in 200..299) {
            return UpdateAuditSummary(
                state = UpdateCheckState.SOURCE_UNAVAILABLE,
                queriedId = queried,
                normalizedTitleId = normalizedId,
                localVersion = normalizedLocalVer,
                detectedTitle = fallbackDetectedTitle,
                detailMessage = "HTTP ${response.httpStatus}",
            )
        }

        if (response.truncated) {
            return UpdateAuditSummary(
                state = UpdateCheckState.INVALID_MANIFEST,
                queriedId = queried,
                normalizedTitleId = normalizedId,
                localVersion = normalizedLocalVer,
                detectedTitle = fallbackDetectedTitle,
            )
        }

        if (response.body.isBlank()) {
            return UpdateAuditSummary(
                state = UpdateCheckState.UNKNOWN_TITLE,
                queriedId = queried,
                normalizedTitleId = normalizedId,
                localVersion = normalizedLocalVer,
                detectedTitle = fallbackDetectedTitle,
            )
        }

        // Primeiro valida a estrutura XML diretamente via TitleUpdateChecker.parseXml para
        // diferenciar XML malformado/inseguro de ausência de pacotes.
        val parsedManifest: TitleUpdateManifest = try {
            val m = TitleUpdateChecker.parseXml(response.body, normalizedId)
            val trimmedXml = response.body.trimStart()
            if (!trimmedXml.contains("<titlepatch", ignoreCase = true) && m.packages.isEmpty()) {
                return UpdateAuditSummary(
                    state = UpdateCheckState.INVALID_MANIFEST,
                    queriedId = queried,
                    normalizedTitleId = normalizedId,
                    localVersion = normalizedLocalVer,
                    detectedTitle = fallbackDetectedTitle,
                )
            }
            m
        } catch (_: Exception) {
            return UpdateAuditSummary(
                state = UpdateCheckState.INVALID_MANIFEST,
                queriedId = queried,
                normalizedTitleId = normalizedId,
                localVersion = normalizedLocalVer,
                detectedTitle = fallbackDetectedTitle,
            )
        }

        // Exercita também o contrato TitleUpdateChecker.checkUpdates com transporte injetado
        val checkerResult = TitleUpdateChecker.checkUpdates(
            titleId = normalizedId,
            timeoutMs = 10_000,
            transport = { response.httpStatus to response.body },
        )

        return when (checkerResult) {
            is TitleUpdateLookupResult.Failure -> UpdateAuditSummary(
                state = UpdateCheckState.INVALID_MANIFEST,
                queriedId = queried,
                normalizedTitleId = normalizedId,
                localVersion = normalizedLocalVer,
                detectedTitle = fallbackDetectedTitle,
                detailMessage = checkerResult.message,
            )
            is TitleUpdateLookupResult.UpToDateOrNotFound -> UpdateAuditSummary(
                state = if (parsedManifest.packages.isEmpty() && response.body.contains("<titlepatch", ignoreCase = true)) {
                    UpdateCheckState.UP_TO_DATE
                } else {
                    UpdateCheckState.UNKNOWN_TITLE
                },
                queriedId = queried,
                normalizedTitleId = normalizedId,
                localVersion = normalizedLocalVer,
                detectedTitle = parsedManifest.displayTitle ?: fallbackDetectedTitle,
            )
            is TitleUpdateLookupResult.Available -> buildSummaryFromManifest(
                queried = queried,
                normalizedId = normalizedId,
                localVersion = normalizedLocalVer,
                fallbackDetectedTitle = fallbackDetectedTitle,
                manifest = checkerResult.manifest,
            )
        }
    }

    private fun buildSummaryFromManifest(
        queried: String,
        normalizedId: String,
        localVersion: String?,
        fallbackDetectedTitle: String?,
        manifest: TitleUpdateManifest,
    ): UpdateAuditSummary {
        val sortedPackages = manifest.packages
            .filter { AuthorizedContentPolicy.isAuthorizedDownloadUrl(it.url, allowVerifiedUpdateHttp = true) }
            .sortedWith { a, b -> VersionComparator.compare(a.version, b.version) }

        if (sortedPackages.isEmpty()) {
            return UpdateAuditSummary(
                state = UpdateCheckState.INVALID_MANIFEST,
                queriedId = queried,
                normalizedTitleId = normalizedId,
                localVersion = localVersion,
                detectedTitle = manifest.displayTitle ?: fallbackDetectedTitle,
            )
        }

        val planned = sortedPackages.mapIndexed { idx, pkg ->
            val isPending = localVersion == null || VersionComparator.compare(pkg.version, localVersion) > 0
            PlannedUpdatePackage(
                pkg = pkg.copy(version = VersionComparator.normalizeDisplay(pkg.version) ?: pkg.version),
                index = idx + 1,
                pending = isPending,
            )
        }

        val latestVer = planned.lastOrNull()?.pkg?.version
        val pendingList = planned.filter { it.pending }
        val relevantForPrereq = pendingList.ifEmpty { planned }
        val maxSysVer = relevantForPrereq
            .mapNotNull { DownloadsFormatters.formatSystemVersion(it.pkg.minSystemVersion) }
            .maxWithOrNull(VersionComparator)
        val drmModes = relevantForPrereq
            .mapNotNull { it.pkg.drmType?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .joinToString(", ")
            .ifEmpty { null }

        val totalManifestBytes = planned.sumOf { it.pkg.sizeBytes.coerceAtLeast(0L) }
        val totalPendingBytes = pendingList.sumOf { it.pkg.sizeBytes.coerceAtLeast(0L) }
        val state = if (pendingList.isEmpty()) UpdateCheckState.UP_TO_DATE else UpdateCheckState.AVAILABLE

        return UpdateAuditSummary(
            state = state,
            queriedId = queried,
            normalizedTitleId = normalizedId,
            localVersion = localVersion,
            latestVersion = latestVer,
            detectedTitle = manifest.displayTitle ?: fallbackDetectedTitle,
            packages = planned,
            totalManifestSizeBytes = totalManifestBytes,
            totalPendingSizeBytes = totalPendingBytes,
            requiredSystemVersion = maxSysVer,
            drmMode = drmModes,
        )
    }

    companion object {
        const val MAX_MANIFEST_READ_BYTES: Int = 1024 * 1024

        fun updatePackageFileName(titleId: String, pkg: TitleUpdatePackage): String {
            val fromUrl = SafeFileNames.extractFromUrlAndHeaders(pkg.url, emptyMap(), fallbackTitle = "$titleId-${pkg.version}")
            return if (fromUrl.equals("package.pkg", ignoreCase = true)) {
                SafeFileNames.sanitize("${titleId}_v${pkg.version}.pkg")
            } else {
                fromUrl
            }
        }
    }
}
