package dev.celldroid.isokit

import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

class ChdFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

class ChdUnsupportedCodecException(
    val codecTag: String,
    message: String = "Unsupported CHD v5 codec: $codecTag",
) : IOException(message)

class ChdIntegrityException(message: String) : IOException(message)

data class ChdMetadataEntry(
    val tag: String,
    val tagInt: Int,
    val flags: Int,
    val length: Int,
    val offset: Long,
    val data: ByteArray,
) {
    val isChecksummed: Boolean get() = (flags and ChdCodecTools.META_FLAG_CHECKSUM) != 0

    val textValue: String
        get() {
            var end = data.size
            while (end > 0 && data[end - 1] == 0.toByte()) end--
            return String(data, 0, end, Charsets.UTF_8)
        }

    override fun equals(other: Any?): Boolean =
        other is ChdMetadataEntry &&
            tag == other.tag &&
            tagInt == other.tagInt &&
            flags == other.flags &&
            length == other.length &&
            offset == other.offset &&
            data.contentEquals(other.data)

    override fun hashCode(): Int {
        var result = tag.hashCode()
        result = 31 * result + tagInt
        result = 31 * result + flags
        result = 31 * result + length
        result = 31 * result + offset.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

data class ChdTrackInfo(
    val trackNumber: Int,
    val trackType: String,
    val subType: String,
    val frames: Long,
    val pregap: Long,
    val pregapType: String,
    val pregapSubType: String,
    val postgap: Long,
)

data class ChdInfo(
    val version: Int,
    val headerLength: Int,
    val compressors: List<String>,
    val logicalBytes: Long,
    val mapOffset: Long,
    val metaOffset: Long,
    val hunkBytes: Int,
    val unitBytes: Int,
    val totalHunks: Int,
    val rawSha1Hex: String,
    val sha1Hex: String,
    val parentSha1Hex: String,
    val hasParent: Boolean,
    val metadata: List<ChdMetadataEntry>,
    val tracks: List<ChdTrackInfo>,
)

data class ChdConvertResult(
    val outputImageFile: File,
    val outputCueFile: File?,
    val logicalBytes: Long,
    val outputBytes: Long,
    val hunkBytes: Int,
    val unitBytes: Int,
    val totalHunks: Int,
    val codecTag: String,
    val rawSha1Hex: String,
    val sha1Hex: String,
    val verifiedSha1: Boolean,
)

/**
 * Clean-room CHD v5 (`MComprHD`) inspector, bidirectional streaming converter
 * (ISO <-> CHD v5 `zlib`, BIN/CUE <-> CHD v5 `cdzl`, plus uncompressed `NONE` decompression)
 * with v5 compressed hunk map codec, `CHT2` metadata, and SHA-1 verification.
 */
object ChdCodecTools {
    private val MAGIC_BYTES = "MComprHD".toByteArray(Charsets.US_ASCII)
    const val HEADER_LENGTH_V5 = 124
    const val VERSION_5 = 5

    const val CODEC_NONE = 0x00000000
    const val CODEC_ZLIB = 0x7A6C6962 // "zlib"
    const val CODEC_CDZL = 0x63647A6C // "cdzl"

    const val META_TAG_CHT2 = 0x43485432 // "CHT2"
    const val META_TAG_CHTR = 0x43485452 // "CHTR"
    const val META_TAG_CDT2 = 0x43445432 // "CDT2"
    const val META_TAG_CHCD = 0x43484344 // "CHCD"
    const val META_TAG_GDDD = 0x47444444 // "GDDD"
    const val META_FLAG_CHECKSUM = 0x01

    const val CD_FRAME_DATA_BYTES = 2352
    const val CD_FRAME_SUBCODE_BYTES = 96
    const val CD_FRAME_TOTAL_BYTES = CD_FRAME_DATA_BYTES + CD_FRAME_SUBCODE_BYTES // 2448
    const val DEFAULT_CD_HUNK_BYTES = CD_FRAME_TOTAL_BYTES * 8 // 19584
    const val DEFAULT_ISO_HUNK_BYTES = ISO_SECTOR_SIZE * 8 // 16384

    private const val COMP_TYPE_0 = 0
    private const val COMP_TYPE_1 = 1
    private const val COMP_TYPE_2 = 2
    private const val COMP_TYPE_3 = 3
    private const val COMP_NONE = 4
    private const val COMP_SELF = 5
    private const val COMP_PARENT = 6
    private const val COMP_RLE_SMALL = 7
    private const val COMP_RLE_LARGE = 8
    private const val COMP_SELF_0 = 9
    private const val COMP_SELF_1 = 10
    private const val COMP_PARENT_SELF = 11
    private const val COMP_PARENT_0 = 12
    private const val COMP_PARENT_1 = 13

    private const val MAX_HUNK_BYTES = 4 * 1024 * 1024
    private const val MAX_TOTAL_HUNKS = 4_000_000
    private const val MAX_META_ENTRIES = 256
    private const val MAX_META_LENGTH = 1 * 1024 * 1024
    private const val MAX_MAP_BYTES = 64 * 1024 * 1024

    private val CD_SYNC_HEADER = byteArrayOf(
        0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00,
    )

    private data class ParsedHeader(
        val headerLength: Int,
        val version: Int,
        val compressorInts: IntArray,
        val logicalBytes: Long,
        val mapOffset: Long,
        val metaOffset: Long,
        val hunkBytes: Int,
        val unitBytes: Int,
        val totalHunks: Int,
        val rawSha1: ByteArray,
        val sha1: ByteArray,
        val parentSha1: ByteArray,
    ) {
        val isCompressed: Boolean get() = compressorInts.any { it != CODEC_NONE }
        val hasParent: Boolean get() = parentSha1.any { it != 0.toByte() }
    }

    private data class HunkMapEntry(
        val compType: Int,
        val compLength: Int,
        val offset: Long,
        val crc16: Int,
    )

    fun inspect(chdFile: File): ChdInfo {
        checkSafePath(chdFile)
        if (!chdFile.isFile) throw IOException("CHD file not found: ${chdFile.name}")
        return FileByteSource(chdFile).use { inspect(it) }
    }

    fun inspect(source: SeekableByteSource): ChdInfo {
        val header = parseHeader(source)
        val metadata = readMetadata(source, header.metaOffset)
        val tracks = parseTracks(metadata)
        val compressors = header.compressorInts.filter { it != CODEC_NONE }.map(::tagIntToString)
        return ChdInfo(
            version = header.version,
            headerLength = header.headerLength,
            compressors = compressors,
            logicalBytes = header.logicalBytes,
            mapOffset = header.mapOffset,
            metaOffset = header.metaOffset,
            hunkBytes = header.hunkBytes,
            unitBytes = header.unitBytes,
            totalHunks = header.totalHunks,
            rawSha1Hex = header.rawSha1.toHexLower(),
            sha1Hex = header.sha1.toHexLower(),
            parentSha1Hex = header.parentSha1.toHexLower(),
            hasParent = header.hasParent,
            metadata = metadata,
            tracks = tracks,
        )
    }

    fun decompressToIsoOrBinCue(
        chdFile: File,
        outputImageFile: File,
        outputCueFile: File? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): ChdConvertResult {
        checkSafePath(chdFile)
        if (!chdFile.isFile) throw IOException("CHD file not found: ${chdFile.name}")
        return FileByteSource(chdFile).use { source ->
            decompressToIsoOrBinCue(source, outputImageFile, outputCueFile, listener, cancellation)
        }
    }

    fun decompressToIsoOrBinCue(
        chdSource: SeekableByteSource,
        outputImageFile: File,
        outputCueFile: File? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): ChdConvertResult {
        checkSafePath(outputImageFile)
        outputCueFile?.let { checkSafePath(it) }
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, 0L, outputImageFile.name))
        cancellation.throwIfCancelled()

        val header = parseHeader(chdSource)
        if (header.hasParent) {
            throw ChdFormatException("Delta CHD images with parent SHA-1 are not supported")
        }
        for (tag in header.compressorInts) {
            if (tag != CODEC_NONE && tag != CODEC_ZLIB && tag != CODEC_CDZL) {
                throw ChdUnsupportedCodecException(tagIntToString(tag))
            }
        }

        val metadata = readMetadata(chdSource, header.metaOffset)
        val tracks = parseTracks(metadata)
        val map = readHunkMap(chdSource, header)

        val isCdImage = header.unitBytes == CD_FRAME_TOTAL_BYTES ||
            header.compressorInts.any { it == CODEC_CDZL }
        val extractIsoFromCd = isCdImage && outputCueFile == null &&
            outputImageFile.extension.equals("iso", ignoreCase = true)

        val imageSink = newSink(outputImageFile)
        var cueSink: dev.celldroid.core.io.SingleFileOutputSink? = null
        val hunkBuf = ByteArray(header.hunkBytes)
        val sha1Digest = MessageDigest.getInstance("SHA-1")
        var logicalProcessed = 0L

        try {
            for (hunkIndex in 0 until header.totalHunks) {
                cancellation.throwIfCancelled()
                decodeHunk(chdSource, header, map, hunkIndex, hunkBuf, depth = 0)

                val validBytes = minOf(header.hunkBytes.toLong(), header.logicalBytes - logicalProcessed).toInt()
                if (validBytes > 0) {
                    sha1Digest.update(hunkBuf, 0, validBytes)
                    if (!isCdImage) {
                        imageSink.write(hunkBuf, 0, validBytes)
                    } else {
                        val framesInHunk = validBytes / CD_FRAME_TOTAL_BYTES
                        if (extractIsoFromCd) {
                            val primaryType = tracks.firstOrNull()?.trackType ?: "MODE1_RAW"
                            val dataOff = when (primaryType.uppercase(Locale.ROOT)) {
                                "MODE1", "MODE2_2048" -> 0
                                "MODE2_RAW", "MODE2_FORM_MIX" -> 24
                                "MODE2_FORM1", "MODE2_FORM2", "MODE2" -> 8
                                else -> 16
                            }
                            for (f in 0 until framesInHunk) {
                                imageSink.write(hunkBuf, f * CD_FRAME_TOTAL_BYTES + dataOff, ISO_SECTOR_SIZE)
                            }
                        } else {
                            for (f in 0 until framesInHunk) {
                                imageSink.write(hunkBuf, f * CD_FRAME_TOTAL_BYTES, CD_FRAME_DATA_BYTES)
                            }
                        }
                    }
                    logicalProcessed += validBytes.toLong()
                }

                listener?.onProgress(
                    TaskProgress(
                        stage = TaskStage.UNPACKING,
                        bytesProcessed = logicalProcessed,
                        totalBytes = header.logicalBytes,
                        currentItem = outputImageFile.name,
                        itemsProcessed = hunkIndex + 1,
                        totalItems = header.totalHunks,
                    ),
                )
            }

            val actualRawSha1 = sha1Digest.digest()
            val hasRawSha1 = header.rawSha1.any { it != 0.toByte() }
            if (hasRawSha1 && !MessageDigest.isEqual(actualRawSha1, header.rawSha1)) {
                throw ChdIntegrityException(
                    "CHD raw SHA-1 mismatch: expected ${header.rawSha1.toHexLower()}, got ${actualRawSha1.toHexLower()}",
                )
            }
            val actualOverallSha1 = computeOverallSha1(actualRawSha1, metadata)
            val hasOverallSha1 = header.sha1.any { it != 0.toByte() }
            if (hasOverallSha1 && !MessageDigest.isEqual(actualOverallSha1, header.sha1)) {
                throw ChdIntegrityException(
                    "CHD overall SHA-1 mismatch: expected ${header.sha1.toHexLower()}, got ${actualOverallSha1.toHexLower()}",
                )
            }

            val outputBytes = imageSink.bytesWritten
            imageSink.close()

            if (outputCueFile != null) {
                val cueText = generateCueSheet(outputImageFile.name, tracks, isCdImage, header.logicalBytes, header.unitBytes)
                cueSink = newSink(outputCueFile)
                cueSink.write(cueText.toByteArray(Charsets.UTF_8))
                cueSink.close()
            }

            val primaryCodec = header.compressorInts.firstOrNull { it != CODEC_NONE }?.let(::tagIntToString) ?: "NONE"
            listener?.onProgress(
                TaskProgress(
                    stage = TaskStage.FINALIZING,
                    bytesProcessed = header.logicalBytes,
                    totalBytes = header.logicalBytes,
                    currentItem = outputImageFile.name,
                    itemsProcessed = header.totalHunks,
                    totalItems = header.totalHunks,
                ),
            )
            return ChdConvertResult(
                outputImageFile = outputImageFile,
                outputCueFile = outputCueFile,
                logicalBytes = header.logicalBytes,
                outputBytes = outputBytes,
                hunkBytes = header.hunkBytes,
                unitBytes = header.unitBytes,
                totalHunks = header.totalHunks,
                codecTag = primaryCodec,
                rawSha1Hex = actualRawSha1.toHexLower(),
                sha1Hex = actualOverallSha1.toHexLower(),
                verifiedSha1 = hasRawSha1 || hasOverallSha1,
            )
        } catch (t: Throwable) {
            imageSink.deleteAllOutputs()
            cueSink?.deleteAllOutputs()
            throw t
        }
    }

    fun compressFromIsoOrBinCue(
        inputFile: File,
        outputChdFile: File,
        cueFile: File? = null,
        hunkBytes: Int? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): ChdConvertResult {
        checkSafePath(inputFile)
        checkSafePath(outputChdFile)
        cueFile?.let { checkSafePath(it) }
        if (!inputFile.isFile) throw IOException("Input image file not found: ${inputFile.name}")

        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, 0L, inputFile.name))
        cancellation.throwIfCancelled()

        val effectiveCueFile = when {
            cueFile != null -> cueFile
            inputFile.extension.equals("cue", ignoreCase = true) -> inputFile
            else -> null
        }

        val isCdBinCue: Boolean
        val dataFile: File
        val tracksMeta: List<ChdTrackInfo>
        val sourceSectorBytes: Int
        val unitBytes: Int
        val effectiveHunkBytes: Int
        val codecInt: Int
        val totalUnits: Long

        if (effectiveCueFile != null) {
            val sheet = BinCueConverter.parseCue(effectiveCueFile)
            val fileEntry = sheet.files.firstOrNull()
                ?: throw ChdFormatException("No FILE entries found in CUE sheet: ${effectiveCueFile.name}")
            val resolvedBin = if (cueFile != null && !inputFile.extension.equals("cue", ignoreCase = true)) {
                inputFile
            } else {
                val baseDir = effectiveCueFile.absoluteFile.parentFile?.canonicalFile
                    ?: throw IOException("Invalid CUE parent directory: ${effectiveCueFile.name}")
                val candidate = File(baseDir, fileEntry.binFileName)
                checkSafePath(candidate)
                val canonical = candidate.canonicalFile
                if (!canonical.path.startsWith(baseDir.path + File.separator) || !canonical.isFile) {
                    throw IOException("Referenced BIN file not found or outside CUE directory: ${fileEntry.binFileName}")
                }
                canonical
            }
            val firstTrack = fileEntry.tracks.firstOrNull()
                ?: throw ChdFormatException("No TRACK entries found in CUE sheet: ${effectiveCueFile.name}")
            sourceSectorBytes = firstTrack.mode.rawSectorBytes
            require(resolvedBin.length() > 0L && resolvedBin.length() % sourceSectorBytes.toLong() == 0L) {
                "BIN image size (${resolvedBin.length()}) is not a positive multiple of sector size ($sourceSectorBytes)"
            }
            totalUnits = resolvedBin.length() / sourceSectorBytes.toLong()
            isCdBinCue = sourceSectorBytes == CD_FRAME_DATA_BYTES
            dataFile = resolvedBin
            unitBytes = if (isCdBinCue) CD_FRAME_TOTAL_BYTES else ISO_SECTOR_SIZE
            effectiveHunkBytes = hunkBytes ?: if (isCdBinCue) DEFAULT_CD_HUNK_BYTES else DEFAULT_ISO_HUNK_BYTES
            codecInt = if (isCdBinCue) CODEC_CDZL else CODEC_ZLIB
            tracksMeta = buildTrackMetadataFromCue(fileEntry.tracks, totalUnits)
        } else {
            require(inputFile.length() > 0L) { "Input image file is empty: ${inputFile.name}" }
            isCdBinCue = false
            dataFile = inputFile
            sourceSectorBytes = ISO_SECTOR_SIZE
            unitBytes = ISO_SECTOR_SIZE
            effectiveHunkBytes = hunkBytes ?: DEFAULT_ISO_HUNK_BYTES
            codecInt = CODEC_ZLIB
            totalUnits = (inputFile.length() + ISO_SECTOR_SIZE - 1L) / ISO_SECTOR_SIZE
            tracksMeta = listOf(
                ChdTrackInfo(
                    trackNumber = 1,
                    trackType = "MODE1",
                    subType = "NONE",
                    frames = totalUnits,
                    pregap = 0L,
                    pregapType = "MODE1",
                    pregapSubType = "NONE",
                    postgap = 0L,
                ),
            )
        }

        require(effectiveHunkBytes in unitBytes..MAX_HUNK_BYTES && effectiveHunkBytes % unitBytes == 0) {
            "hunkBytes ($effectiveHunkBytes) must be a positive multiple of unitBytes ($unitBytes)"
        }

        val logicalBytes = if (isCdBinCue) totalUnits * CD_FRAME_TOTAL_BYTES.toLong() else dataFile.length()
        val totalHunksLong = (logicalBytes + effectiveHunkBytes.toLong() - 1L) / effectiveHunkBytes.toLong()
        require(totalHunksLong in 1L..MAX_TOTAL_HUNKS.toLong()) {
            "Total hunk count out of bounds: $totalHunksLong"
        }
        val totalHunks = totalHunksLong.toInt()
        val unitsPerHunk = effectiveHunkBytes / unitBytes

        val sink = newSink(outputChdFile)
        val rawSha1 = MessageDigest.getInstance("SHA-1")
        val mapEntries = ArrayList<HunkMapEntry>(totalHunks)
        val hunkBuf = ByteArray(effectiveHunkBytes)
        val sectorBuf = ByteArray(sourceSectorBytes)

        try {
            // Reserve 124-byte CHD v5 header.
            sink.write(ByteArray(HEADER_LENGTH_V5))
            val firstDataOffset = sink.bytesWritten

            var logicalProcessed = 0L
            FileInputStream(dataFile).use { fis ->
                for (hunkIndex in 0 until totalHunks) {
                    cancellation.throwIfCancelled()
                    hunkBuf.fill(0)
                    val validBytes = minOf(effectiveHunkBytes.toLong(), logicalBytes - logicalProcessed).toInt()
                    if (isCdBinCue) {
                        val framesThisHunk = validBytes / CD_FRAME_TOTAL_BYTES
                        for (f in 0 until framesThisHunk) {
                            readExact(fis, sectorBuf, CD_FRAME_DATA_BYTES)
                            System.arraycopy(sectorBuf, 0, hunkBuf, f * CD_FRAME_TOTAL_BYTES, CD_FRAME_DATA_BYTES)
                            // 96-byte subcode remains zeroed.
                        }
                    } else {
                        readExact(fis, hunkBuf, validBytes)
                    }

                    rawSha1.update(hunkBuf, 0, validBytes)
                    val hunkCrc16 = crc16Ccitt(hunkBuf, 0, effectiveHunkBytes)
                    val compressed = when (codecInt) {
                        CODEC_ZLIB -> rawDeflate(hunkBuf, 0, effectiveHunkBytes)
                        CODEC_CDZL -> compressCdzlHunk(hunkBuf, unitsPerHunk)
                        else -> throw ChdUnsupportedCodecException(tagIntToString(codecInt))
                    }

                    val hunkOffset = sink.bytesWritten
                    if (compressed.size < effectiveHunkBytes) {
                        sink.write(compressed)
                        mapEntries += HunkMapEntry(COMP_TYPE_0, compressed.size, hunkOffset, hunkCrc16)
                    } else {
                        sink.write(hunkBuf)
                        mapEntries += HunkMapEntry(COMP_NONE, effectiveHunkBytes, hunkOffset, hunkCrc16)
                    }

                    logicalProcessed += validBytes.toLong()
                    listener?.onProgress(
                        TaskProgress(
                            stage = TaskStage.PACKING,
                            bytesProcessed = logicalProcessed,
                            totalBytes = logicalBytes,
                            currentItem = outputChdFile.name,
                            itemsProcessed = hunkIndex + 1,
                            totalItems = totalHunks,
                        ),
                    )
                }
            }

            val rawSha1Bytes = rawSha1.digest()

            // Write metadata linked list (CHT2 per track).
            val metaOffset = sink.bytesWritten
            val metaEntries = ArrayList<ChdMetadataEntry>(tracksMeta.size)
            for ((idx, track) in tracksMeta.withIndex()) {
                val payload = formatCht2Metadata(track).toByteArray(Charsets.UTF_8)
                val entryStart = sink.bytesWritten
                val nextOff = if (idx < tracksMeta.lastIndex) entryStart + 16L + payload.size.toLong() else 0L
                val metaHeader = ByteArray(16)
                val mbb = ByteBuffer.wrap(metaHeader).order(ByteOrder.BIG_ENDIAN)
                mbb.putInt(0, META_TAG_CHT2)
                metaHeader[4] = META_FLAG_CHECKSUM.toByte()
                metaHeader[5] = (payload.size ushr 16).toByte()
                metaHeader[6] = (payload.size ushr 8).toByte()
                metaHeader[7] = payload.size.toByte()
                mbb.putLong(8, nextOff)
                sink.write(metaHeader)
                sink.write(payload)
                metaEntries += ChdMetadataEntry(
                    tag = "CHT2",
                    tagInt = META_TAG_CHT2,
                    flags = META_FLAG_CHECKSUM,
                    length = payload.size,
                    offset = entryStart,
                    data = payload,
                )
            }

            // Write CHD v5 compressed hunk map.
            val mapOffset = sink.bytesWritten
            val encodedMap = encodeCompressedMapV5(mapEntries, firstDataOffset, effectiveHunkBytes)
            sink.write(encodedMap)

            val overallSha1Bytes = computeOverallSha1(rawSha1Bytes, metaEntries)

            // Finalize and patch 124-byte CHD v5 header.
            val finalHeader = ByteArray(HEADER_LENGTH_V5)
            val hbb = ByteBuffer.wrap(finalHeader).order(ByteOrder.BIG_ENDIAN)
            System.arraycopy(MAGIC_BYTES, 0, finalHeader, 0, MAGIC_BYTES.size)
            hbb.putInt(0x08, HEADER_LENGTH_V5)
            hbb.putInt(0x0C, VERSION_5)
            hbb.putInt(0x10, codecInt)
            hbb.putInt(0x14, CODEC_NONE)
            hbb.putInt(0x18, CODEC_NONE)
            hbb.putInt(0x1C, CODEC_NONE)
            hbb.putLong(0x20, logicalBytes)
            hbb.putLong(0x28, mapOffset)
            hbb.putLong(0x30, metaOffset)
            hbb.putInt(0x38, effectiveHunkBytes)
            hbb.putInt(0x3C, unitBytes)
            System.arraycopy(rawSha1Bytes, 0, finalHeader, 0x40, 20)
            System.arraycopy(overallSha1Bytes, 0, finalHeader, 0x54, 20)
            // parentSha1 at 0x68..0x7B remains zeros.

            sink.seekAndPatch(0L, finalHeader)
            val totalOutputBytes = sink.bytesWritten
            sink.close()

            listener?.onProgress(
                TaskProgress(
                    stage = TaskStage.FINALIZING,
                    bytesProcessed = logicalBytes,
                    totalBytes = logicalBytes,
                    currentItem = outputChdFile.name,
                    itemsProcessed = totalHunks,
                    totalItems = totalHunks,
                ),
            )
            return ChdConvertResult(
                outputImageFile = outputChdFile,
                outputCueFile = effectiveCueFile,
                logicalBytes = logicalBytes,
                outputBytes = totalOutputBytes,
                hunkBytes = effectiveHunkBytes,
                unitBytes = unitBytes,
                totalHunks = totalHunks,
                codecTag = tagIntToString(codecInt),
                rawSha1Hex = rawSha1Bytes.toHexLower(),
                sha1Hex = overallSha1Bytes.toHexLower(),
                verifiedSha1 = true,
            )
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        }
    }

    private fun parseHeader(source: SeekableByteSource): ParsedHeader {
        if (source.size < HEADER_LENGTH_V5.toLong()) {
            throw ChdFormatException("CHD file too short for v5 header: ${source.size} bytes")
        }
        val raw = source.readBytesAt(0L, HEADER_LENGTH_V5)
        for (i in MAGIC_BYTES.indices) {
            if (raw[i] != MAGIC_BYTES[i]) throw ChdFormatException("Invalid CHD magic")
        }
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        val headerLength = bb.getInt(0x08)
        val version = bb.getInt(0x0C)
        if (version != VERSION_5 || headerLength != HEADER_LENGTH_V5) {
            throw ChdFormatException("Unsupported CHD version=$version or headerLength=$headerLength (expected v5 / 124 bytes)")
        }
        val compressors = IntArray(4) { i -> bb.getInt(0x10 + i * 4) }
        val logicalBytes = bb.getLong(0x20)
        val mapOffset = bb.getLong(0x28)
        val metaOffset = bb.getLong(0x30)
        val hunkBytes = bb.getInt(0x38)
        val unitBytes = bb.getInt(0x3C)

        if (logicalBytes < 0L) throw ChdFormatException("Negative CHD logicalBytes: $logicalBytes")
        if (hunkBytes <= 0 || hunkBytes > MAX_HUNK_BYTES) {
            throw ChdFormatException("Invalid CHD hunkBytes: $hunkBytes")
        }
        if (unitBytes <= 0 || unitBytes > hunkBytes || hunkBytes % unitBytes != 0) {
            throw ChdFormatException("Invalid CHD unitBytes=$unitBytes for hunkBytes=$hunkBytes")
        }
        val totalHunksLong = if (logicalBytes == 0L) 0L else (logicalBytes + hunkBytes.toLong() - 1L) / hunkBytes.toLong()
        if (totalHunksLong > MAX_TOTAL_HUNKS.toLong()) {
            throw ChdFormatException("CHD hunk count exceeds safety limit: $totalHunksLong")
        }
        if (mapOffset < HEADER_LENGTH_V5.toLong() || mapOffset > source.size) {
            throw ChdFormatException("CHD mapOffset out of bounds: $mapOffset")
        }
        if (metaOffset != 0L && (metaOffset < HEADER_LENGTH_V5.toLong() || metaOffset >= source.size)) {
            throw ChdFormatException("CHD metaOffset out of bounds: $metaOffset")
        }

        return ParsedHeader(
            headerLength = headerLength,
            version = version,
            compressorInts = compressors,
            logicalBytes = logicalBytes,
            mapOffset = mapOffset,
            metaOffset = metaOffset,
            hunkBytes = hunkBytes,
            unitBytes = unitBytes,
            totalHunks = totalHunksLong.toInt(),
            rawSha1 = raw.copyOfRange(0x40, 0x54),
            sha1 = raw.copyOfRange(0x54, 0x68),
            parentSha1 = raw.copyOfRange(0x68, 0x7C),
        )
    }

    private fun readMetadata(source: SeekableByteSource, firstOffset: Long): List<ChdMetadataEntry> {
        if (firstOffset == 0L) return emptyList()
        val entries = ArrayList<ChdMetadataEntry>()
        val visited = HashSet<Long>()
        var offset = firstOffset
        while (offset != 0L) {
            if (entries.size >= MAX_META_ENTRIES) {
                throw ChdFormatException("CHD metadata chain exceeds safety limit ($MAX_META_ENTRIES)")
            }
            if (!visited.add(offset)) {
                throw ChdFormatException("Cyclic CHD metadata chain detected at $offset")
            }
            if (!validArchiveSlice(offset, 16L, source.size)) {
                throw ChdFormatException("CHD metadata header out of bounds at $offset")
            }
            val hdr = source.readBytesAt(offset, 16)
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
            val tagInt = bb.getInt(0)
            val flags = hdr[4].toInt() and 0xFF
            val len = ((hdr[5].toInt() and 0xFF) shl 16) or
                ((hdr[6].toInt() and 0xFF) shl 8) or
                (hdr[7].toInt() and 0xFF)
            val next = bb.getLong(8)
            if (len > MAX_META_LENGTH || !validArchiveSlice(offset + 16L, len.toLong(), source.size)) {
                throw ChdFormatException("CHD metadata payload out of bounds at $offset (len=$len)")
            }
            val data = if (len == 0) ByteArray(0) else source.readBytesAt(offset + 16L, len)
            entries += ChdMetadataEntry(
                tag = tagIntToString(tagInt),
                tagInt = tagInt,
                flags = flags,
                length = len,
                offset = offset,
                data = data,
            )
            offset = next
        }
        return entries
    }

    private fun readHunkMap(source: SeekableByteSource, header: ParsedHeader): List<HunkMapEntry> {
        if (header.totalHunks == 0) return emptyList()
        if (!header.isCompressed) {
            // Uncompressed CHD v5 map: 4-byte BE block index per hunk.
            val mapBytes = header.totalHunks.toLong() * 4L
            if (!validArchiveSlice(header.mapOffset, mapBytes, source.size)) {
                throw ChdFormatException("Uncompressed CHD v5 map exceeds file bounds")
            }
            val raw = source.readBytesAt(header.mapOffset, mapBytes.toInt())
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
            return List(header.totalHunks) { i ->
                val blockIdx = bb.getInt(i * 4).toLong() and 0xFFFFFFFFL
                HunkMapEntry(
                    compType = COMP_NONE,
                    compLength = if (blockIdx == 0L) 0 else header.hunkBytes,
                    offset = blockIdx * header.hunkBytes.toLong(),
                    crc16 = 0,
                )
            }
        }

        // Compressed CHD v5 map: 16-byte header + Huffman-encoded stream.
        if (!validArchiveSlice(header.mapOffset, 16L, source.size)) {
            throw ChdFormatException("CHD v5 compressed map header truncated")
        }
        val mapHdr = source.readBytesAt(header.mapOffset, 16)
        val bb = ByteBuffer.wrap(mapHdr).order(ByteOrder.BIG_ENDIAN)
        val mapBytes = bb.getInt(0)
        val firstOffset = readUInt48Be(mapHdr, 4)
        val expectedMapCrc16 = bb.getShort(10).toInt() and 0xFFFF
        val lengthBits = mapHdr[12].toInt() and 0xFF
        val hunkBits = mapHdr[13].toInt() and 0xFF
        val parentUnitBits = mapHdr[14].toInt() and 0xFF

        if (mapBytes <= 0 || mapBytes > MAX_MAP_BYTES) {
            throw ChdFormatException("Invalid CHD v5 compressed map length: $mapBytes")
        }
        if (lengthBits > 24 || hunkBits > 31 || parentUnitBits > 31) {
            throw ChdFormatException("Invalid CHD v5 map bit widths ($lengthBits/$hunkBits/$parentUnitBits)")
        }
        if (!validArchiveSlice(header.mapOffset + 16L, mapBytes.toLong(), source.size)) {
            throw ChdFormatException("CHD v5 compressed map body exceeds file bounds")
        }

        val mapStream = source.readBytesAt(header.mapOffset + 16L, mapBytes)
        val reader = BitReader(mapStream)
        val huffman = HuffmanDecoder.importTreeRle(reader, numCodes = 16, maxBits = 8)

        val compTypes = IntArray(header.totalHunks)
        var lastComp = 0
        var h = 0
        while (h < header.totalHunks) {
            val sym = huffman.decodeOne(reader)
            when (sym) {
                COMP_RLE_SMALL -> {
                    val count = reader.readBits(4) + 3
                    if (h + count > header.totalHunks) throw ChdFormatException("CHD map RLE_SMALL overflow")
                    repeat(count) { compTypes[h++] = lastComp }
                }
                COMP_RLE_LARGE -> {
                    val count = reader.readBits(8) + 19
                    if (h + count > header.totalHunks) throw ChdFormatException("CHD map RLE_LARGE overflow")
                    repeat(count) { compTypes[h++] = lastComp }
                }
                else -> {
                    compTypes[h++] = sym
                    lastComp = sym
                }
            }
        }

        val entries = ArrayList<HunkMapEntry>(header.totalHunks)
        val rawMapForCrc = ByteArray(header.totalHunks * 12)
        var runningOffset = firstOffset
        var lastSelf0 = 0
        var lastSelf1 = 0
        val unitsPerHunk = (header.hunkBytes / header.unitBytes).toLong()

        for (i in 0 until header.totalHunks) {
            val rawBase = i * 12
            val rawType = compTypes[i]
            val entry = when (rawType) {
                COMP_TYPE_0, COMP_TYPE_1, COMP_TYPE_2, COMP_TYPE_3 -> {
                    val len = reader.readBits(lengthBits)
                    val crc = reader.readBits(16)
                    val off = runningOffset
                    runningOffset += len.toLong()
                    HunkMapEntry(rawType, len, off, crc)
                }
                COMP_NONE -> {
                    val crc = reader.readBits(16)
                    val off = runningOffset
                    runningOffset += header.hunkBytes.toLong()
                    HunkMapEntry(COMP_NONE, header.hunkBytes, off, crc)
                }
                COMP_SELF -> {
                    val target = reader.readBits(hunkBits)
                    lastSelf1 = lastSelf0
                    lastSelf0 = target
                    HunkMapEntry(COMP_SELF, 0, target.toLong(), 0)
                }
                COMP_SELF_0 -> {
                    HunkMapEntry(COMP_SELF, 0, lastSelf0.toLong(), 0)
                }
                COMP_SELF_1 -> {
                    val target = lastSelf1
                    lastSelf1 = lastSelf0
                    lastSelf0 = target
                    HunkMapEntry(COMP_SELF, 0, target.toLong(), 0)
                }
                COMP_PARENT, COMP_PARENT_SELF, COMP_PARENT_0, COMP_PARENT_1 -> {
                    throw ChdFormatException("Delta/parent CHD map entries are not supported (type=$rawType, unitsPerHunk=$unitsPerHunk)")
                }
                else -> throw ChdFormatException("Unknown CHD v5 map compression type: $rawType")
            }
            entries += entry
            writeRawMapEntry(rawMapForCrc, rawBase, entry)
        }

        val actualMapCrc16 = crc16Ccitt(rawMapForCrc, 0, rawMapForCrc.size)
        if (actualMapCrc16 != expectedMapCrc16) {
            throw ChdIntegrityException(
                "CHD v5 hunk map CRC-16 mismatch: expected 0x${expectedMapCrc16.toString(16)}, got 0x${actualMapCrc16.toString(16)}",
            )
        }
        return entries
    }

    private fun encodeCompressedMapV5(
        entries: List<HunkMapEntry>,
        firstOffset: Long,
        hunkBytes: Int,
    ): ByteArray {
        val rawMap = ByteArray(entries.size * 12)
        var maxCompLen = 1
        val usedTypes = BooleanArray(16)
        for ((i, entry) in entries.withIndex()) {
            writeRawMapEntry(rawMap, i * 12, entry)
            usedTypes[entry.compType] = true
            if (entry.compType in COMP_TYPE_0..COMP_TYPE_3 && entry.compLength > maxCompLen) {
                maxCompLen = entry.compLength
            }
        }
        val mapCrc16 = crc16Ccitt(rawMap, 0, rawMap.size)
        val lengthBits = (32 - Integer.numberOfLeadingZeros(maxCompLen)).coerceIn(1, 24)
        val hunkBits = (32 - Integer.numberOfLeadingZeros(entries.size.coerceAtLeast(1))).coerceIn(1, 24)
        val parentUnitBits = 0

        val activeSymbols = (0 until 16).filter { usedTypes[it] }
        val codeLengths = IntArray(16)
        val codeBits = when {
            activeSymbols.size <= 2 -> 1
            activeSymbols.size <= 4 -> 2
            activeSymbols.size <= 8 -> 3
            else -> 4
        }
        val codes = IntArray(16)
        activeSymbols.forEachIndexed { idx, sym ->
            codeLengths[sym] = codeBits
            codes[sym] = idx
        }

        val writer = BitWriter()
        // Export Huffman tree in MAME RLE format (4-bit lengths; literal 1 encoded as 1, 1).
        for (sym in 0 until 16) {
            val len = codeLengths[sym]
            if (len == 1) {
                writer.writeBits(1, 4)
                writer.writeBits(1, 4)
            } else {
                writer.writeBits(len, 4)
            }
        }
        for (entry in entries) {
            writer.writeBits(codes[entry.compType], codeLengths[entry.compType])
        }
        for (entry in entries) {
            when (entry.compType) {
                COMP_TYPE_0, COMP_TYPE_1, COMP_TYPE_2, COMP_TYPE_3 -> {
                    writer.writeBits(entry.compLength, lengthBits)
                    writer.writeBits(entry.crc16, 16)
                }
                COMP_NONE -> {
                    writer.writeBits(entry.crc16, 16)
                }
                COMP_SELF -> {
                    writer.writeBits(entry.offset.toInt(), hunkBits)
                }
                else -> error("Unsupported map entry type during encoding: ${entry.compType}")
            }
        }
        val streamBytes = writer.toByteArray()

        val out = ByteArray(16 + streamBytes.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0, streamBytes.size)
        putUInt48Be(out, 4, firstOffset)
        bb.putShort(10, mapCrc16.toShort())
        out[12] = lengthBits.toByte()
        out[13] = hunkBits.toByte()
        out[14] = parentUnitBits.toByte()
        out[15] = 0
        System.arraycopy(streamBytes, 0, out, 16, streamBytes.size)
        return out
    }

    private fun decodeHunk(
        source: SeekableByteSource,
        header: ParsedHeader,
        map: List<HunkMapEntry>,
        hunkIndex: Int,
        outBuf: ByteArray,
        depth: Int,
    ) {
        if (depth > 8) throw ChdFormatException("Excessive SELF hunk indirection at hunk $hunkIndex")
        val entry = map[hunkIndex]
        when (entry.compType) {
            COMP_NONE -> {
                if (!header.isCompressed && entry.offset == 0L && entry.compLength == 0) {
                    outBuf.fill(0)
                    return
                }
                if (!validArchiveSlice(entry.offset, header.hunkBytes.toLong(), source.size)) {
                    throw ChdFormatException("Uncompressed hunk $hunkIndex out of bounds")
                }
                source.readFullyAt(entry.offset, outBuf, 0, header.hunkBytes)
                if (header.isCompressed) {
                    val actualCrc = crc16Ccitt(outBuf, 0, header.hunkBytes)
                    if (actualCrc != entry.crc16) {
                        throw ChdIntegrityException("Hunk $hunkIndex CRC-16 mismatch")
                    }
                }
            }
            COMP_SELF -> {
                val targetIndex = entry.offset.toInt()
                if (targetIndex < 0 || targetIndex >= hunkIndex) {
                    throw ChdFormatException("Invalid SELF hunk reference: $targetIndex from $hunkIndex")
                }
                decodeHunk(source, header, map, targetIndex, outBuf, depth + 1)
            }
            COMP_TYPE_0, COMP_TYPE_1, COMP_TYPE_2, COMP_TYPE_3 -> {
                val codec = header.compressorInts[entry.compType]
                if (!validArchiveSlice(entry.offset, entry.compLength.toLong(), source.size)) {
                    throw ChdFormatException("Compressed hunk $hunkIndex out of bounds")
                }
                val compBuf = source.readBytesAt(entry.offset, entry.compLength)
                when (codec) {
                    CODEC_ZLIB -> rawInflate(compBuf, 0, compBuf.size, outBuf, 0, header.hunkBytes)
                    CODEC_CDZL -> decompressCdzlHunk(compBuf, outBuf, header.hunkBytes)
                    else -> throw ChdUnsupportedCodecException(tagIntToString(codec))
                }
                val actualCrc = crc16Ccitt(outBuf, 0, header.hunkBytes)
                if (actualCrc != entry.crc16) {
                    throw ChdIntegrityException("Hunk $hunkIndex CRC-16 mismatch")
                }
            }
            else -> throw ChdFormatException("Unsupported hunk map type ${entry.compType} at hunk $hunkIndex")
        }
    }

    private fun compressCdzlHunk(hunkBuf: ByteArray, frames: Int): ByteArray {
        val baseBytes = frames * CD_FRAME_DATA_BYTES
        val subBytes = frames * CD_FRAME_SUBCODE_BYTES
        val baseBuf = ByteArray(baseBytes)
        val subBuf = ByteArray(subBytes)
        for (f in 0 until frames) {
            val frameOff = f * CD_FRAME_TOTAL_BYTES
            System.arraycopy(hunkBuf, frameOff, baseBuf, f * CD_FRAME_DATA_BYTES, CD_FRAME_DATA_BYTES)
            System.arraycopy(hunkBuf, frameOff + CD_FRAME_DATA_BYTES, subBuf, f * CD_FRAME_SUBCODE_BYTES, CD_FRAME_SUBCODE_BYTES)
        }
        val baseComp = rawDeflate(baseBuf, 0, baseBytes)
        val subComp = rawDeflate(subBuf, 0, subBytes)
        val eccBytes = (frames + 7) / 8
        val compLenBytes = if (hunkBuf.size < 65536) 2 else 3
        if (compLenBytes == 2 && baseComp.size > 0xFFFF) {
            return ByteArray(hunkBuf.size)
        }

        val out = ByteArray(eccBytes + compLenBytes + baseComp.size + subComp.size)
        // eccBytes remain zero (no sync/ECC bytes stripped).
        if (compLenBytes == 2) {
            out[eccBytes] = (baseComp.size ushr 8).toByte()
            out[eccBytes + 1] = baseComp.size.toByte()
        } else {
            out[eccBytes] = (baseComp.size ushr 16).toByte()
            out[eccBytes + 1] = (baseComp.size ushr 8).toByte()
            out[eccBytes + 2] = baseComp.size.toByte()
        }
        val baseStart = eccBytes + compLenBytes
        System.arraycopy(baseComp, 0, out, baseStart, baseComp.size)
        System.arraycopy(subComp, 0, out, baseStart + baseComp.size, subComp.size)
        return out
    }

    private fun decompressCdzlHunk(compressed: ByteArray, outBuf: ByteArray, hunkBytes: Int) {
        if (hunkBytes % CD_FRAME_TOTAL_BYTES != 0) {
            throw ChdFormatException("cdzl hunkBytes ($hunkBytes) is not a multiple of $CD_FRAME_TOTAL_BYTES")
        }
        val frames = hunkBytes / CD_FRAME_TOTAL_BYTES
        val eccBytes = (frames + 7) / 8
        val compLenBytes = if (hunkBytes < 65536) 2 else 3
        val headerBytes = eccBytes + compLenBytes
        if (compressed.size < headerBytes) {
            throw ChdFormatException("Truncated cdzl hunk header")
        }
        val baseCompLen = if (compLenBytes == 2) {
            ((compressed[eccBytes].toInt() and 0xFF) shl 8) or (compressed[eccBytes + 1].toInt() and 0xFF)
        } else {
            ((compressed[eccBytes].toInt() and 0xFF) shl 16) or
                ((compressed[eccBytes + 1].toInt() and 0xFF) shl 8) or
                (compressed[eccBytes + 2].toInt() and 0xFF)
        }
        if (headerBytes + baseCompLen > compressed.size) {
            throw ChdFormatException("Truncated cdzl base stream (need $baseCompLen, avail ${compressed.size - headerBytes})")
        }
        val baseBuf = ByteArray(frames * CD_FRAME_DATA_BYTES)
        val subBuf = ByteArray(frames * CD_FRAME_SUBCODE_BYTES)
        rawInflate(compressed, headerBytes, baseCompLen, baseBuf, 0, baseBuf.size)

        val subOffset = headerBytes + baseCompLen
        val subCompLen = compressed.size - subOffset
        if (subCompLen > 0) {
            rawInflate(compressed, subOffset, subCompLen, subBuf, 0, subBuf.size)
        }

        for (f in 0 until frames) {
            val dstOff = f * CD_FRAME_TOTAL_BYTES
            System.arraycopy(baseBuf, f * CD_FRAME_DATA_BYTES, outBuf, dstOff, CD_FRAME_DATA_BYTES)
            if (((compressed[f ushr 3].toInt() and 0xFF) and (1 shl (f and 7))) != 0) {
                System.arraycopy(CD_SYNC_HEADER, 0, outBuf, dstOff, CD_SYNC_HEADER.size)
            }
            System.arraycopy(subBuf, f * CD_FRAME_SUBCODE_BYTES, outBuf, dstOff + CD_FRAME_DATA_BYTES, CD_FRAME_SUBCODE_BYTES)
        }
    }

    private fun rawDeflate(input: ByteArray, offset: Int, length: Int): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        return try {
            deflater.setInput(input, offset, length)
            deflater.finish()
            val out = ByteArrayOutputStream(length)
            val tmp = ByteArray(minOf(length.coerceAtLeast(256), 16 * 1024))
            while (!deflater.finished()) {
                val n = deflater.deflate(tmp)
                if (n > 0) out.write(tmp, 0, n) else if (deflater.needsInput()) break
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun rawInflate(
        input: ByteArray,
        offset: Int,
        length: Int,
        out: ByteArray,
        outOffset: Int,
        expectedLen: Int,
    ) {
        val inflater = Inflater(true)
        try {
            inflater.setInput(input, offset, length)
            var produced = 0
            while (!inflater.finished() && produced < expectedLen) {
                val n = try {
                    inflater.inflate(out, outOffset + produced, expectedLen - produced)
                } catch (e: DataFormatException) {
                    throw ChdFormatException("Corrupted CHD deflate stream", e)
                }
                if (n > 0) {
                    produced += n
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    throw ChdFormatException("Truncated CHD deflate stream")
                } else {
                    break
                }
            }
            if (produced != expectedLen) {
                throw ChdFormatException("CHD deflate output size mismatch: expected $expectedLen, got $produced")
            }
        } finally {
            inflater.end()
        }
    }

    private fun computeOverallSha1(rawSha1: ByteArray, metadata: List<ChdMetadataEntry>): ByteArray {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(rawSha1)
        val sorted = metadata.filter { it.isChecksummed }.sortedWith(
            compareBy<ChdMetadataEntry> { it.tagInt.toUInt() }.thenComparator { a, b ->
                compareUnsignedBytes(a.data, b.data)
            },
        )
        val tagBuf = ByteArray(4)
        for (entry in sorted) {
            ByteBuffer.wrap(tagBuf).order(ByteOrder.BIG_ENDIAN).putInt(0, entry.tagInt)
            md.update(tagBuf)
            md.update(entry.data)
        }
        return md.digest()
    }

    private fun parseTracks(metadata: List<ChdMetadataEntry>): List<ChdTrackInfo> {
        val result = ArrayList<ChdTrackInfo>()
        for (entry in metadata) {
            if (entry.tagInt != META_TAG_CHT2 && entry.tagInt != META_TAG_CHTR && entry.tagInt != META_TAG_CDT2) continue
            val kv = linkedMapOf<String, String>()
            for (token in entry.textValue.trim().split(' ', '\t')) {
                val colon = token.indexOf(':')
                if (colon > 0) {
                    kv[token.substring(0, colon).uppercase(Locale.ROOT)] = token.substring(colon + 1)
                }
            }
            val num = kv["TRACK"]?.toIntOrNull() ?: continue
            val type = kv["TYPE"] ?: "MODE1_RAW"
            val subType = kv["SUBTYPE"] ?: "NONE"
            val frames = kv["FRAMES"]?.toLongOrNull() ?: 0L
            val pregap = kv["PREGAP"]?.toLongOrNull() ?: 0L
            val pgType = kv["PGTYPE"] ?: "MODE1"
            val pgSub = kv["PGSUB"] ?: "NONE"
            val postgap = kv["POSTGAP"]?.toLongOrNull() ?: 0L
            result += ChdTrackInfo(num, type, subType, frames, pregap, pgType, pgSub, postgap)
        }
        return result.sortedBy { it.trackNumber }
    }

    private fun buildTrackMetadataFromCue(tracks: List<CueTrack>, totalFrames: Long): List<ChdTrackInfo> {
        val out = ArrayList<ChdTrackInfo>(tracks.size)
        for ((idx, track) in tracks.withIndex()) {
            val start = track.index00SectorOffset ?: track.index01SectorOffset
            val end = if (idx < tracks.lastIndex) {
                val next = tracks[idx + 1]
                next.index00SectorOffset ?: next.index01SectorOffset
            } else {
                totalFrames
            }
            val frames = (end - start).coerceAtLeast(0L)
            val pregap = if (track.index00SectorOffset != null && track.index01SectorOffset > track.index00SectorOffset) {
                track.index01SectorOffset - track.index00SectorOffset
            } else {
                0L
            }
            val typeStr = when (track.mode) {
                CueTrackMode.MODE1_2048 -> "MODE1"
                CueTrackMode.MODE1_2352 -> "MODE1_RAW"
                CueTrackMode.MODE2_2048 -> "MODE2"
                CueTrackMode.MODE2_2336 -> "MODE2_FORM1"
                CueTrackMode.MODE2_2352 -> "MODE2_RAW"
                CueTrackMode.AUDIO -> "AUDIO"
            }
            out += ChdTrackInfo(
                trackNumber = track.number,
                trackType = typeStr,
                subType = "NONE",
                frames = frames,
                pregap = pregap,
                pregapType = if (track.mode.isAudio) "VAUDIO" else "MODE1",
                pregapSubType = "NONE",
                postgap = 0L,
            )
        }
        return out
    }

    private fun formatCht2Metadata(track: ChdTrackInfo): String =
        "TRACK:${track.trackNumber} TYPE:${track.trackType} SUBTYPE:${track.subType} " +
            "FRAMES:${track.frames} PREGAP:${track.pregap} PGTYPE:${track.pregapType} " +
            "PGSUB:${track.pregapSubType} POSTGAP:${track.postgap}\u0000"

    private fun generateCueSheet(
        imageFileName: String,
        tracks: List<ChdTrackInfo>,
        isCdImage: Boolean,
        logicalBytes: Long,
        unitBytes: Int,
    ): String = buildString {
        append("FILE \"").append(imageFileName).append("\" BINARY\n")
        val effectiveTracks = tracks.ifEmpty {
            listOf(
                ChdTrackInfo(
                    trackNumber = 1,
                    trackType = if (isCdImage) "MODE1_RAW" else "MODE1",
                    subType = "NONE",
                    frames = if (unitBytes > 0) logicalBytes / unitBytes.toLong() else 0L,
                    pregap = 0L,
                    pregapType = "MODE1",
                    pregapSubType = "NONE",
                    postgap = 0L,
                ),
            )
        }
        var lba = 0L
        for (track in effectiveTracks) {
            val mode = when (track.trackType.uppercase(Locale.ROOT)) {
                "MODE1" -> "MODE1/2048"
                "MODE1_RAW" -> "MODE1/2352"
                "MODE2_RAW", "MODE2_FORM_MIX" -> "MODE2/2352"
                "MODE2_FORM1", "MODE2_FORM2", "MODE2" -> "MODE2/2336"
                "AUDIO" -> "AUDIO"
                else -> if (isCdImage) "MODE1/2352" else "MODE1/2048"
            }
            append("  TRACK ").append(track.trackNumber.toString().padStart(2, '0')).append(' ').append(mode).append('\n')
            if (track.pregap > 0L) {
                append("    INDEX 00 ").append(formatMsf(lba)).append('\n')
                append("    INDEX 01 ").append(formatMsf(lba + track.pregap)).append('\n')
            } else {
                append("    INDEX 01 ").append(formatMsf(lba)).append('\n')
            }
            lba += track.frames
        }
    }

    private fun formatMsf(lba: Long): String {
        val frames = lba % 75L
        val totalSeconds = lba / 75L
        val seconds = totalSeconds % 60L
        val minutes = totalSeconds / 60L
        return String.format(Locale.ROOT, "%02d:%02d:%02d", minutes, seconds, frames)
    }

    private fun writeRawMapEntry(buf: ByteArray, base: Int, entry: HunkMapEntry) {
        buf[base] = entry.compType.toByte()
        buf[base + 1] = (entry.compLength ushr 16).toByte()
        buf[base + 2] = (entry.compLength ushr 8).toByte()
        buf[base + 3] = entry.compLength.toByte()
        putUInt48Be(buf, base + 4, entry.offset)
        buf[base + 10] = (entry.crc16 ushr 8).toByte()
        buf[base + 11] = entry.crc16.toByte()
    }

    internal fun crc16Ccitt(data: ByteArray, offset: Int, length: Int): Int {
        var crc = 0xFFFF
        val end = offset + length
        for (i in offset until end) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc and 0xFFFF
    }

    private fun tagIntToString(tag: Int): String {
        if (tag == 0) return "NONE"
        val chars = CharArray(4) { i -> ((tag ushr ((3 - i) * 8)) and 0xFF).toChar() }
        return if (chars.all { it.code in 0x20..0x7E }) {
            String(chars)
        } else {
            "0x${tag.toUInt().toString(16).padStart(8, '0')}"
        }
    }

    private fun readUInt48Be(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFFL) shl 40) or
            ((buf[off + 1].toLong() and 0xFFL) shl 32) or
            ((buf[off + 2].toLong() and 0xFFL) shl 24) or
            ((buf[off + 3].toLong() and 0xFFL) shl 16) or
            ((buf[off + 4].toLong() and 0xFFL) shl 8) or
            (buf[off + 5].toLong() and 0xFFL)

    private fun putUInt48Be(buf: ByteArray, off: Int, value: Long) {
        buf[off] = (value ushr 40).toByte()
        buf[off + 1] = (value ushr 32).toByte()
        buf[off + 2] = (value ushr 24).toByte()
        buf[off + 3] = (value ushr 16).toByte()
        buf[off + 4] = (value ushr 8).toByte()
        buf[off + 5] = value.toByte()
    }

    private fun readExact(fis: FileInputStream, buf: ByteArray, length: Int) {
        var pos = 0
        while (pos < length) {
            val n = fis.read(buf, pos, length - pos)
            if (n <= 0) throw EOFException("Unexpected EOF while reading input image")
            pos += n
        }
    }

    private fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            val ua = a[i].toInt() and 0xFF
            val ub = b[i].toInt() and 0xFF
            if (ua != ub) return ua - ub
        }
        return a.size - b.size
    }

    private fun ByteArray.toHexLower(): String {
        val chars = "0123456789abcdef"
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = chars[v ushr 4]
            out[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(out)
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPos = 0
        private val totalBits = data.size * 8

        fun readBits(count: Int): Int {
            if (count == 0) return 0
            if (count < 0 || count > 31 || bitPos + count > totalBits) {
                throw ChdFormatException("Unexpected end of CHD map bitstream")
            }
            var acc = 0
            for (i in 0 until count) {
                val byteIdx = bitPos ushr 3
                val shift = 7 - (bitPos and 7)
                acc = (acc shl 1) or ((data[byteIdx].toInt() ushr shift) and 1)
                bitPos++
            }
            return acc
        }

        fun peekBits(count: Int): Int {
            var acc = 0
            for (i in 0 until count) {
                val pos = bitPos + i
                val bit = if (pos < totalBits) {
                    val byteIdx = pos ushr 3
                    val shift = 7 - (pos and 7)
                    (data[byteIdx].toInt() ushr shift) and 1
                } else {
                    0
                }
                acc = (acc shl 1) or bit
            }
            return acc
        }

        fun advance(count: Int) {
            if (bitPos + count > totalBits) {
                throw ChdFormatException("Unexpected end of CHD map bitstream")
            }
            bitPos += count
        }
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var currentByte = 0
        private var bitsInByte = 0

        fun writeBits(value: Int, count: Int) {
            for (shift in (count - 1) downTo 0) {
                currentByte = (currentByte shl 1) or ((value ushr shift) and 1)
                bitsInByte++
                if (bitsInByte == 8) {
                    out.write(currentByte)
                    currentByte = 0
                    bitsInByte = 0
                }
            }
        }

        fun toByteArray(): ByteArray {
            if (bitsInByte > 0) {
                out.write(currentByte shl (8 - bitsInByte))
                currentByte = 0
                bitsInByte = 0
            }
            return out.toByteArray()
        }
    }

    private class HuffmanDecoder(
        private val maxBits: Int,
        private val lookup: IntArray,
    ) {
        fun decodeOne(reader: BitReader): Int {
            val peek = reader.peekBits(maxBits)
            val entry = lookup[peek]
            val len = entry and 0xFF
            if (len == 0) throw ChdFormatException("Invalid Huffman symbol in CHD v5 map")
            reader.advance(len)
            return entry ushr 8
        }

        companion object {
            fun importTreeRle(reader: BitReader, numCodes: Int, maxBits: Int): HuffmanDecoder {
                val numBits = if (maxBits >= 16) 5 else 4
                val lengths = IntArray(numCodes)
                var cur = 0
                while (cur < numCodes) {
                    val nodeBits = reader.readBits(numBits)
                    if (nodeBits != 1) {
                        lengths[cur++] = nodeBits
                    } else {
                        val nextBits = reader.readBits(numBits)
                        if (nextBits == 1) {
                            lengths[cur++] = 1
                        } else {
                            val rep = reader.readBits(numBits) + 3
                            if (cur + rep > numCodes) {
                                throw ChdFormatException("CHD Huffman RLE tree overflow")
                            }
                            repeat(rep) { lengths[cur++] = nextBits }
                        }
                    }
                }
                val tableSize = 1 shl maxBits
                val lookup = IntArray(tableSize)
                var code = 0
                for (len in 1..maxBits) {
                    for (sym in 0 until numCodes) {
                        if (lengths[sym] == len) {
                            val shift = maxBits - len
                            val start = code shl shift
                            val end = (code + 1) shl shift
                            if (end > tableSize) throw ChdFormatException("Invalid canonical Huffman tree in CHD v5 map")
                            val entry = (sym shl 8) or len
                            for (i in start until end) lookup[i] = entry
                            code++
                        }
                    }
                    code = code shl 1
                }
                return HuffmanDecoder(maxBits, lookup)
            }
        }
    }
}
