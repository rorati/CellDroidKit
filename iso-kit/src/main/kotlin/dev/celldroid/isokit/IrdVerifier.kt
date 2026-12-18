package dev.celldroid.isokit

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.File
import java.security.MessageDigest
import java.util.IdentityHashMap
import kotlin.math.min

enum class IrdFileStatus {
    MATCH,
    MISMATCH,
    MISSING_IN_ISO,
}

data class IrdFileCheckResult(
    val startSector: Long,
    val isoPath: String?,
    val expectedMd5Hex: String,
    val actualMd5Hex: String?,
    val status: IrdFileStatus,
)

data class IrdVerificationReport(
    val irdVersion: Int,
    val irdGameId: String,
    val irdGameName: String,
    val isoTitleId: String?,
    val titleIdMatches: Boolean,
    val irdCrcValid: Boolean,
    val headerMatches: Boolean?,
    val footerMatches: Boolean? = null,
    val regionsMatch: Boolean? = null,
    val matchedRegions: Int = 0,
    val mismatchedRegions: Int = 0,
    val totalExpectedFiles: Int,
    val matchedFiles: Int,
    val mismatchedFiles: Int,
    val missingInIsoFiles: Int,
    val results: List<IrdFileCheckResult>,
) {
    val isValid: Boolean
        get() = irdCrcValid &&
            titleIdMatches &&
            (headerMatches != false) &&
            (footerMatches != false) &&
            (regionsMatch != false) &&
            mismatchedFiles == 0 &&
            missingInIsoFiles == 0 &&
            totalExpectedFiles > 0
}

/**
 * Verificador de integridade de imagens ISO usando manifestos `.ird` (`3IRD`) por setor e MD5 em streaming.
 */
class IrdVerifier(private val engine: PkgCryptoEngine = JvmPkgCryptoEngine()) {
    private val inspector = IsoInspector(engine)

    fun verify(
        isoFile: File,
        irdFile: File,
        key16: ByteArray? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): IrdVerificationReport {
        val ird = IrdFormat.parseFile(irdFile)
        IsoSplitFiles.openAuto(isoFile).use { source ->
            return verify(source, ird, key16, listener, cancellation)
        }
    }

    fun verify(
        source: SeekableByteSource,
        ird: IrdDescriptor,
        key16: ByteArray? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): IrdVerificationReport {
        cancellation.throwIfCancelled()
        val inspection = inspector.inspect(source, key16, listener = null)
        val totalSectors = source.size / ISO_SECTOR_SIZE
        val sector0 = source.readBytesAt(0L, ISO_SECTOR_SIZE)
        val regionTable = IsoRegionTable.parse(sector0, totalSectors)

        val candidatesBySector = HashMap<Long, MutableList<IsoEntry>>()
        for (e in inspection.entries) {
            if (!e.isDirectory) {
                val startLba = e.extents.firstOrNull()?.startLba ?: 0L
                candidatesBySector.getOrPut(startLba) { ArrayList() } += e
            }
        }

        val headerMatches = verifyHeaderBytes(source, ird.headerBytes, totalSectors, regionTable, key16, cancellation)
        val footerMatches = verifyFooterBytes(source, ird.footerBytes, totalSectors, regionTable, key16, cancellation)
        val (regionsMatch, matchedRegions, mismatchedRegions) = verifyRegions(
            source = source,
            ird = ird,
            totalSectors = totalSectors,
            regionTable = regionTable,
            key16 = key16,
            cancellation = cancellation,
        )

        val totalBytes = inspection.entries.filter { !it.isDirectory }.sumOf { it.size }
        var processed = 0L
        val results = ArrayList<IrdFileCheckResult>(ird.fileHashes.size)
        val md5Cache = IdentityHashMap<IsoEntry, String>()
        var matched = 0
        var mismatched = 0
        var missing = 0

        fun md5For(entry: IsoEntry): String = md5Cache.getOrPut(entry) {
            if (entry.size == 0L || entry.extents.all { it.byteLength <= 0L }) {
                EMPTY_MD5_HEX
            } else {
                computeEntryMd5(source, entry, regionTable, key16, cancellation) { delta ->
                    processed += delta
                    listener?.onProgress(
                        TaskProgress(
                            TaskStage.VERIFYING,
                            minOf(processed, totalBytes),
                            totalBytes,
                            entry.path,
                            results.size,
                            ird.fileHashes.size,
                        ),
                    )
                }
            }
        }

        for (fileHash in ird.fileHashes) {
            cancellation.throwIfCancelled()
            val sector = fileHash.sector
            val expectedHex = fileHash.md5Hex
            val bucket = candidatesBySector[sector]
            if (bucket.isNullOrEmpty()) {
                missing++
                results += IrdFileCheckResult(sector, null, expectedHex, null, IrdFileStatus.MISSING_IN_ISO)
                continue
            }

            val matchIdx = bucket.indexOfFirst { md5For(it).equals(expectedHex, ignoreCase = true) }
            if (matchIdx >= 0) {
                val entry = bucket.removeAt(matchIdx)
                val actualHex = md5For(entry)
                matched++
                results += IrdFileCheckResult(
                    startSector = sector,
                    isoPath = entry.path,
                    expectedMd5Hex = expectedHex,
                    actualMd5Hex = actualHex,
                    status = IrdFileStatus.MATCH,
                )
            } else {
                val entry = bucket.removeAt(0)
                val actualHex = md5For(entry)
                mismatched++
                results += IrdFileCheckResult(
                    startSector = sector,
                    isoPath = entry.path,
                    expectedMd5Hex = expectedHex,
                    actualMd5Hex = actualHex,
                    status = IrdFileStatus.MISMATCH,
                )
            }
        }

        val isoTitleId = inspection.sfo?.titleId?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
        val irdTitle = ird.titleId.trim()
        val titleMatches = isoTitleId != null && irdTitle.isNotEmpty() && isoTitleId.equals(irdTitle, ignoreCase = true)

        return IrdVerificationReport(
            irdVersion = ird.version,
            irdGameId = ird.gameId,
            irdGameName = ird.gameName,
            isoTitleId = isoTitleId,
            titleIdMatches = titleMatches,
            irdCrcValid = ird.crcValid,
            headerMatches = headerMatches,
            footerMatches = footerMatches,
            regionsMatch = regionsMatch,
            matchedRegions = matchedRegions,
            mismatchedRegions = mismatchedRegions,
            totalExpectedFiles = ird.fileHashes.size,
            matchedFiles = matched,
            mismatchedFiles = mismatched,
            missingInIsoFiles = missing,
            results = results,
        )
    }

    private fun verifyHeaderBytes(
        source: SeekableByteSource,
        expectedHeader: ByteArray,
        totalSectors: Long,
        regionTable: IsoRegionTable,
        key16: ByteArray?,
        cancellation: CancellationToken,
    ): Boolean? {
        if (expectedHeader.isEmpty()) return null
        if (expectedHeader.size % ISO_SECTOR_SIZE != 0) return false
        val headerSectors = expectedHeader.size / ISO_SECTOR_SIZE
        if (headerSectors <= 0 || headerSectors.toLong() > totalSectors) return false

        // Verifica integralmente o cabeçalho a partir do setor 16 (ou desde 0 caso o cabeçalho tenha <= 16 setores).
        val startSector = if (headerSectors > 16) 16 else 0
        return compareIsoSectorsWithBytes(
            source = source,
            isoStartLba = startSector.toLong(),
            sectorCount = headerSectors - startSector,
            expected = expectedHeader,
            expectedByteOffset = startSector * ISO_SECTOR_SIZE,
            regionTable = regionTable,
            key16 = key16,
            cancellation = cancellation,
        )
    }

    private fun verifyFooterBytes(
        source: SeekableByteSource,
        expectedFooter: ByteArray,
        totalSectors: Long,
        regionTable: IsoRegionTable,
        key16: ByteArray?,
        cancellation: CancellationToken,
    ): Boolean? {
        if (expectedFooter.isEmpty()) return null
        if (expectedFooter.size % ISO_SECTOR_SIZE != 0) return false
        val footerSectors = expectedFooter.size / ISO_SECTOR_SIZE
        if (footerSectors <= 0 || footerSectors.toLong() > totalSectors) return false

        val startLba = totalSectors - footerSectors.toLong()
        return compareIsoSectorsWithBytes(
            source = source,
            isoStartLba = startLba,
            sectorCount = footerSectors,
            expected = expectedFooter,
            expectedByteOffset = 0,
            regionTable = regionTable,
            key16 = key16,
            cancellation = cancellation,
        )
    }

    private fun compareIsoSectorsWithBytes(
        source: SeekableByteSource,
        isoStartLba: Long,
        sectorCount: Int,
        expected: ByteArray,
        expectedByteOffset: Int,
        regionTable: IsoRegionTable,
        key16: ByteArray?,
        cancellation: CancellationToken,
    ): Boolean {
        var doneSectors = 0
        while (doneSectors < sectorCount) {
            cancellation.throwIfCancelled()
            val batch = minOf(SECTOR_BATCH_SIZE, sectorCount - doneSectors)
            val actual = inspector.readSectors(source, isoStartLba + doneSectors.toLong(), batch, regionTable, key16)
            val expStart = expectedByteOffset + doneSectors * ISO_SECTOR_SIZE
            val expEnd = expStart + batch * ISO_SECTOR_SIZE
            if (!actual.contentEquals(expected.copyOfRange(expStart, expEnd))) {
                return false
            }
            doneSectors += batch
        }
        return true
    }

    private fun verifyRegions(
        source: SeekableByteSource,
        ird: IrdDescriptor,
        totalSectors: Long,
        regionTable: IsoRegionTable,
        key16: ByteArray?,
        cancellation: CancellationToken,
    ): Triple<Boolean?, Int, Int> {
        if (ird.regionMd5s.isEmpty()) return Triple(null, 0, 0)
        if (ird.regionMd5s.any { it.size != 16 }) {
            return Triple(false, 0, ird.regionMd5s.size)
        }

        var substituteOrigSector0 = false
        val targetRanges: List<IsoSectorRange>? = when {
            regionTable.ranges.size == ird.regionMd5s.size -> regionTable.ranges
            !regionTable.isEncryptedImage && regionTable.hasValidHeader &&
                ird.regionMd5s.size > 1 && ird.headerBytes.size >= ISO_SECTOR_SIZE -> {
                val hdrTable = IsoRegionTable.parse(ird.headerBytes.copyOfRange(0, ISO_SECTOR_SIZE), totalSectors)
                if (hdrTable.hasValidHeader && hdrTable.ranges.size == ird.regionMd5s.size) {
                    substituteOrigSector0 = true
                    hdrTable.ranges
                } else {
                    null
                }
            }
            else -> null
        }

        if (targetRanges == null) {
            return Triple(false, 0, ird.regionMd5s.size)
        }

        var matched = 0
        var mismatched = 0
        for ((idx, range) in targetRanges.withIndex()) {
            cancellation.throwIfCancelled()
            if (range.startSector < 0L || range.endSector < range.startSector || range.endSector >= totalSectors) {
                mismatched++
                continue
            }
            val expectedMd5 = ird.regionMd5s[idx]
            val actualMd5 = computeRegionMd5(
                source = source,
                range = range,
                regionTable = regionTable,
                key16 = key16,
                sector0Override = null,
                cancellation = cancellation,
            )
            val ok = actualMd5.contentEquals(expectedMd5) || (
                substituteOrigSector0 && idx == 0 && range.startSector == 0L &&
                    computeRegionMd5(
                        source = source,
                        range = range,
                        regionTable = regionTable,
                        key16 = key16,
                        sector0Override = ird.headerBytes.copyOfRange(0, ISO_SECTOR_SIZE),
                        cancellation = cancellation,
                    ).contentEquals(expectedMd5)
                )
            if (ok) matched++ else mismatched++
        }
        return Triple(mismatched == 0 && matched == ird.regionMd5s.size, matched, mismatched)
    }

    private fun computeRegionMd5(
        source: SeekableByteSource,
        range: IsoSectorRange,
        regionTable: IsoRegionTable,
        key16: ByteArray?,
        sector0Override: ByteArray?,
        cancellation: CancellationToken,
    ): ByteArray {
        val md = MessageDigest.getInstance("MD5")
        var curLba = range.startSector
        while (curLba <= range.endSector) {
            cancellation.throwIfCancelled()
            val batch = minOf(SECTOR_BATCH_SIZE.toLong(), range.endSector - curLba + 1L).toInt()
            val secData = inspector.readSectors(source, curLba, batch, regionTable, key16)
            if (curLba == 0L && sector0Override != null && secData.size >= ISO_SECTOR_SIZE) {
                md.update(sector0Override, 0, ISO_SECTOR_SIZE)
                if (secData.size > ISO_SECTOR_SIZE) {
                    md.update(secData, ISO_SECTOR_SIZE, secData.size - ISO_SECTOR_SIZE)
                }
            } else {
                md.update(secData)
            }
            curLba += batch.toLong()
        }
        return md.digest()
    }

    private fun computeEntryMd5(
        source: SeekableByteSource,
        entry: IsoEntry,
        regionTable: IsoRegionTable,
        key16: ByteArray?,
        cancellation: CancellationToken,
        onChunk: (Long) -> Unit,
    ): String {
        val md = MessageDigest.getInstance("MD5")
        for (ext in entry.extents) {
            var remainingBytes = ext.byteLength
            var curLba = ext.startLba
            while (remainingBytes > 0L) {
                cancellation.throwIfCancelled()
                val batchSectors = minOf(
                    SECTOR_BATCH_SIZE.toLong(),
                    (remainingBytes + ISO_SECTOR_SIZE - 1L) / ISO_SECTOR_SIZE,
                ).toInt()
                val secData = inspector.readSectors(source, curLba, batchSectors, regionTable, key16)
                val take = min(remainingBytes, secData.size.toLong()).toInt()
                md.update(secData, 0, take)
                remainingBytes -= take.toLong()
                curLba += batchSectors.toLong()
                onChunk(take.toLong())
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private companion object {
        const val SECTOR_BATCH_SIZE = 256
        const val EMPTY_MD5_HEX = "d41d8cd98f00b204e9800998ecf8427e"
    }
}
