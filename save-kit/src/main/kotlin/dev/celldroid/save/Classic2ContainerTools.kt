package dev.celldroid.save

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.zip.CRC32

data class Classic2Timestamp(
    val second: Int = 0,
    val minute: Int = 0,
    val hour: Int = 0,
    val day: Int = 1,
    val month: Int = 1,
    val year: Int = 2000,
) {
    fun encode(): ByteArray {
        val out = ByteArray(8)
        out[0] = 0
        out[1] = second.coerceIn(0, 59).toByte()
        out[2] = minute.coerceIn(0, 59).toByte()
        out[3] = hour.coerceIn(0, 23).toByte()
        out[4] = day.coerceIn(1, 31).toByte()
        out[5] = month.coerceIn(1, 12).toByte()
        ByteBuffer.wrap(out).order(LITTLE_ENDIAN).putShort(6, year.coerceIn(1970, 9999).toShort())
        return out
    }

    companion object {
        fun decode(bytes: ByteArray, offset: Int): Classic2Timestamp {
            val year = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN).getShort(offset + 6).toInt() and 0xFFFF
            return Classic2Timestamp(
                second = bytes[offset + 1].toInt() and 0xFF,
                minute = bytes[offset + 2].toInt() and 0xFF,
                hour = bytes[offset + 3].toInt() and 0xFF,
                day = (bytes[offset + 4].toInt() and 0xFF).coerceAtLeast(1),
                month = (bytes[offset + 5].toInt() and 0xFF).coerceAtLeast(1),
                year = if (year == 0) 2000 else year,
            )
        }
    }
}

class Classic2SaveFile(
    val name: String,
    bytes: ByteArray,
    val mode: Int = Classic2ContainerTools.DEFAULT_FILE_MODE,
    val created: Classic2Timestamp = Classic2Timestamp(),
    val modified: Classic2Timestamp = created,
) {
    private val payload = bytes.copyOf()
    val bytes: ByteArray get() = payload.copyOf()
    val sizeBytes: Int get() = payload.size

    init {
        Classic2ContainerTools.validateEntryName(name)
    }
}

data class Classic2SaveArchive(
    val dirName: String,
    val files: List<Classic2SaveFile>,
    val mode: Int = Classic2ContainerTools.DEFAULT_DIR_MODE,
    val created: Classic2Timestamp = Classic2Timestamp(),
    val modified: Classic2Timestamp = created,
) {
    init {
        Classic2ContainerTools.validateEntryName(dirName)
        val seen = HashSet<String>()
        for (f in files) {
            checkSave(seen.add(f.name), SaveErrorCode.INVALID_FORMAT)
        }
    }
}

enum class Classic2ReadOnlyContainerKind {
    CBS,
    NPO,
}

data class Classic2ReadOnlyContainerInfo(
    val kind: Classic2ReadOnlyContainerKind,
    val dirNameHint: String?,
    val totalBytes: Int,
    val notice: String,
)

object Classic2ContainerTools {
    const val DIR_ENTRY_BYTES = 512
    const val CLUSTER_BYTES = 1_024
    const val MAX_ANTI_BOMB_BYTES = 64 * 1024 * 1024
    const val DEFAULT_DIR_MODE = 0x8427
    const val DEFAULT_FILE_MODE = 0x8497

    internal const val DF_FILE = 0x0010
    internal const val DF_DIR = 0x0020
    internal const val DF_PROTECTED = 0x0008
    internal const val DF_EXISTS = 0x8000

    private const val MAX_MAGIC = "Ps2PowerSave"
    private const val MAX_HEADER_BYTES = 0x58
    private const val SHARKPORT_MAGIC = "SharkPortSave"
    private const val CBS_MAGIC = "CFU\u0000"
    private const val NPO_MAGIC = "nPort"

    internal fun validateEntryName(name: String) {
        checkSave(
            name.length in 1..31 && '/' !in name && '\\' !in name && ':' !in name,
            SaveErrorCode.PATH_TRAVERSAL,
        )
        SavePathSafety.validateRelative(name)
    }

    fun validatePsu(psuBytes: ByteArray) {
        readPsu(psuBytes)
    }

    fun readPsu(psuFile: File): Classic2SaveArchive = io {
        readPsu(readBoundedFile(psuFile, MAX_CONTAINER_BYTES))
    }

    fun readPsu(psuBytes: ByteArray): Classic2SaveArchive {
        checkSave(psuBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        checkSave(
            psuBytes.size >= 3 * DIR_ENTRY_BYTES &&
                psuBytes.size <= MAX_ANTI_BOMB_BYTES &&
                psuBytes.size % DIR_ENTRY_BYTES == 0,
            SaveErrorCode.INVALID_FORMAT,
        )
        val buf = ByteBuffer.wrap(psuBytes).order(LITTLE_ENDIAN)
        val rootMode = buf.getShort(0).toInt() and 0xFFFF
        checkSave((rootMode and (DF_EXISTS or DF_DIR)) == (DF_EXISTS or DF_DIR), SaveErrorCode.CORRUPT_HEADER)
        val entryCount = buf.getInt(4)
        checkSave(entryCount in 2..4096, SaveErrorCode.CORRUPT_HEADER)
        val dirName = readAsciiNullTerminated(psuBytes, 0x40, 32)
        validateEntryName(dirName)
        val rootCreated = Classic2Timestamp.decode(psuBytes, 0x08)
        val rootModified = Classic2Timestamp.decode(psuBytes, 0x18)

        val dotName = readAsciiNullTerminated(psuBytes, DIR_ENTRY_BYTES + 0x40, 32)
        val dotDotName = readAsciiNullTerminated(psuBytes, 2 * DIR_ENTRY_BYTES + 0x40, 32)
        checkSave(dotName == "." && dotDotName == "..", SaveErrorCode.CORRUPT_HEADER)

        var pos = 3 * DIR_ENTRY_BYTES
        val files = ArrayList<Classic2SaveFile>(entryCount - 2)
        var totalPayload = 0L
        for (i in 2 until entryCount) {
            checkSave(pos + DIR_ENTRY_BYTES <= psuBytes.size, SaveErrorCode.CORRUPT_HEADER)
            val fMode = buf.getShort(pos).toInt() and 0xFFFF
            checkSave((fMode and (DF_EXISTS or DF_FILE)) == (DF_EXISTS or DF_FILE), SaveErrorCode.CORRUPT_HEADER)
            val fLen = buf.getInt(pos + 4)
            checkSave(fLen >= 0 && fLen.toLong() <= MAX_ANTI_BOMB_BYTES - totalPayload, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            val fName = readAsciiNullTerminated(psuBytes, pos + 0x40, 32)
            validateEntryName(fName)
            val fCreated = Classic2Timestamp.decode(psuBytes, pos + 0x08)
            val fModified = Classic2Timestamp.decode(psuBytes, pos + 0x18)
            pos += DIR_ENTRY_BYTES

            val padded = ((fLen.toLong() + CLUSTER_BYTES - 1L) / CLUSTER_BYTES) * CLUSTER_BYTES
            checkSave(pos.toLong() + padded <= psuBytes.size.toLong(), SaveErrorCode.CORRUPT_HEADER)
            val fileData = psuBytes.copyOfRange(pos, pos + fLen)
            files.add(Classic2SaveFile(fName, fileData, fMode, fCreated, fModified))
            pos += padded.toInt()
            totalPayload += fLen
        }
        checkSave(pos == psuBytes.size, SaveErrorCode.INVALID_FORMAT)
        return Classic2SaveArchive(
            dirName = dirName,
            files = files,
            mode = rootMode,
            created = rootCreated,
            modified = rootModified,
        )
    }

    fun writePsu(archive: Classic2SaveArchive, destFile: File) = io {
        val encoded = writePsu(archive)
        createNew(destFile) { out -> out.write(encoded) }
    }

    fun writePsu(archive: Classic2SaveArchive): ByteArray {
        var totalSize = 3L * DIR_ENTRY_BYTES
        for (f in archive.files) {
            val padded = ((f.sizeBytes.toLong() + CLUSTER_BYTES - 1L) / CLUSTER_BYTES) * CLUSTER_BYTES
            totalSize += DIR_ENTRY_BYTES + padded
            checkSave(totalSize <= MAX_ANTI_BOMB_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        val out = ByteArray(totalSize.toInt())
        writeDirectoryEntry(
            target = out,
            offset = 0,
            mode = (archive.mode or DF_EXISTS or DF_DIR) and DF_FILE.inv(),
            length = archive.files.size + 2,
            cluster = 0,
            created = archive.created,
            modified = archive.modified,
            name = archive.dirName,
        )
        writeDirectoryEntry(
            target = out,
            offset = DIR_ENTRY_BYTES,
            mode = DEFAULT_DIR_MODE,
            length = 0,
            cluster = 0,
            created = archive.created,
            modified = archive.modified,
            name = ".",
        )
        writeDirectoryEntry(
            target = out,
            offset = 2 * DIR_ENTRY_BYTES,
            mode = DEFAULT_DIR_MODE,
            length = 0,
            cluster = 0,
            created = archive.created,
            modified = archive.modified,
            name = "..",
        )

        var pos = 3 * DIR_ENTRY_BYTES
        for (f in archive.files) {
            val raw = f.bytes
            writeDirectoryEntry(
                target = out,
                offset = pos,
                mode = (f.mode or DF_EXISTS or DF_FILE) and DF_DIR.inv(),
                length = raw.size,
                cluster = 0,
                created = f.created,
                modified = f.modified,
                name = f.name,
            )
            pos += DIR_ENTRY_BYTES
            raw.copyInto(out, pos)
            val padded = (((raw.size + CLUSTER_BYTES - 1) / CLUSTER_BYTES) * CLUSTER_BYTES)
            pos += padded
        }
        return out
    }

    fun readMax(maxFile: File, maxDecompressedBytes: Int = MAX_ANTI_BOMB_BYTES): Classic2SaveArchive = io {
        readMax(readBoundedFile(maxFile, MAX_CONTAINER_BYTES), maxDecompressedBytes)
    }

    fun readMax(maxBytes: ByteArray, maxDecompressedBytes: Int = MAX_ANTI_BOMB_BYTES): Classic2SaveArchive {
        checkSave(maxBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        checkSave(maxDecompressedBytes in 1..MAX_ANTI_BOMB_BYTES, SaveErrorCode.INVALID_INPUT)
        checkSave(maxBytes.size >= MAX_HEADER_BYTES + 4 && startsWithAscii(maxBytes, 0, MAX_MAGIC), SaveErrorCode.INVALID_FORMAT)
        val buf = ByteBuffer.wrap(maxBytes).order(LITTLE_ENDIAN)
        val storedCrc = buf.getInt(0x0C).toLong() and 0xFFFFFFFFL
        val computedCrc = computeMaxCrc32(maxBytes)
        checkSave(storedCrc == computedCrc, SaveErrorCode.INTEGRITY_FAILED)

        val dirName = readAsciiNullTerminated(maxBytes, 0x10, 32)
        validateEntryName(dirName)
        val compressedSize = buf.getInt(0x50)
        val numFiles = buf.getInt(0x54)
        checkSave(numFiles in 0..4096 && compressedSize > 0, SaveErrorCode.CORRUPT_HEADER)

        val lzariStream = when (maxBytes.size) {
            MAX_HEADER_BYTES + compressedSize -> maxBytes.copyOfRange(MAX_HEADER_BYTES, maxBytes.size)
            MAX_HEADER_BYTES + 4 + compressedSize -> maxBytes.copyOfRange(MAX_HEADER_BYTES, maxBytes.size)
            else -> {
                checkSave(MAX_HEADER_BYTES.toLong() + compressedSize <= maxBytes.size, SaveErrorCode.CORRUPT_HEADER)
                maxBytes.copyOfRange(MAX_HEADER_BYTES, MAX_HEADER_BYTES + compressedSize)
            }
        }

        val decompressed = LzariCodec.decompress(lzariStream, maxDecompressedBytes)
        val decBuf = ByteBuffer.wrap(decompressed).order(LITTLE_ENDIAN)
        var pos = 0
        val files = ArrayList<Classic2SaveFile>(numFiles)
        for (i in 0 until numFiles) {
            checkSave(pos + 36 <= decompressed.size, SaveErrorCode.CORRUPT_HEADER)
            val fLen = decBuf.getInt(pos)
            checkSave(fLen >= 0 && pos.toLong() + 36L + fLen <= decompressed.size.toLong(), SaveErrorCode.CORRUPT_HEADER)
            val fName = readAsciiNullTerminated(decompressed, pos + 4, 32)
            validateEntryName(fName)
            val fData = decompressed.copyOfRange(pos + 36, pos + 36 + fLen)
            files.add(Classic2SaveFile(fName, fData))
            pos += 36 + fLen
            if (i < numFiles - 1) {
                pos = (pos + 7) and 7.inv()
            }
        }
        return Classic2SaveArchive(dirName = dirName, files = files)
    }

    fun writeMax(
        archive: Classic2SaveArchive,
        destFile: File,
        iconSysTitle: String = archive.dirName,
    ) = io {
        val encoded = writeMax(archive, iconSysTitle)
        createNew(destFile) { out -> out.write(encoded) }
    }

    fun writeMax(
        archive: Classic2SaveArchive,
        iconSysTitle: String = archive.dirName,
    ): ByteArray {
        val unpacked = ByteArrayOutputStream()
        for (i in archive.files.indices) {
            val f = archive.files[i]
            val raw = f.bytes
            checkSave(unpacked.size().toLong() + 44L + raw.size <= MAX_ANTI_BOMB_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            val entryHeader = ByteArray(36)
            ByteBuffer.wrap(entryHeader).order(LITTLE_ENDIAN).putInt(0, raw.size)
            val nameAscii = f.name.toByteArray(Charsets.US_ASCII)
            nameAscii.copyInto(entryHeader, 4, 0, minOf(31, nameAscii.size))
            unpacked.write(entryHeader)
            unpacked.write(raw)
            val rem = unpacked.size() and 7
            if (rem != 0) {
                unpacked.write(ByteArray(8 - rem))
            }
        }
        val lzariStream = LzariCodec.compress(unpacked.toByteArray())
        val out = ByteArray(MAX_HEADER_BYTES + lzariStream.size)
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        MAX_MAGIC.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        archive.dirName.toByteArray(Charsets.US_ASCII).let {
            it.copyInto(out, 0x10, 0, minOf(31, it.size))
        }
        iconSysTitle.filter { it.code in 0x20..0x7E }.toByteArray(Charsets.US_ASCII).let {
            it.copyInto(out, 0x30, 0, minOf(31, it.size))
        }
        buf.putInt(0x50, lzariStream.size)
        buf.putInt(0x54, archive.files.size)
        lzariStream.copyInto(out, MAX_HEADER_BYTES)

        val crc = computeMaxCrc32(out)
        buf.putInt(0x0C, crc.toInt())
        return out
    }

    fun convertMaxToPsu(maxBytes: ByteArray): ByteArray = writePsu(readMax(maxBytes))
    fun convertPsuToMax(psuBytes: ByteArray): ByteArray = writeMax(readPsu(psuBytes))

    fun readXps(xpsFile: File): Classic2SaveArchive = io {
        readXps(readBoundedFile(xpsFile, MAX_CONTAINER_BYTES))
    }

    fun readXps(xpsBytes: ByteArray): Classic2SaveArchive {
        checkSave(xpsBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        checkSave(xpsBytes.size in 36..MAX_ANTI_BOMB_BYTES, SaveErrorCode.INVALID_FORMAT)
        val buf = ByteBuffer.wrap(xpsBytes).order(LITTLE_ENDIAN)
        val version = buf.getInt(0)
        val magicLen = buf.getInt(4)
        checkSave(
            version in 1..8 && magicLen == SHARKPORT_MAGIC.length && startsWithAscii(xpsBytes, 8, SHARKPORT_MAGIC),
            SaveErrorCode.INVALID_FORMAT,
        )
        var pos = 8 + magicLen + 4 // skip 4-byte adapter type
        fun skipLengthPrefixedString(): String {
            checkSave(pos + 4 <= xpsBytes.size, SaveErrorCode.CORRUPT_HEADER)
            val len = buf.getInt(pos)
            checkSave(len in 0..(4 * 1024) && pos + 4 + len <= xpsBytes.size, SaveErrorCode.CORRUPT_HEADER)
            val str = String(xpsBytes, pos + 4, len, Charsets.US_ASCII).trimEnd('\u0000')
            pos += 4 + len
            return str
        }
        skipLengthPrefixedString() // title
        skipLengthPrefixedString() // date
        skipLengthPrefixedString() // comment

        checkSave(pos + 4 <= xpsBytes.size, SaveErrorCode.CORRUPT_HEADER)
        val dataSectionBytes = buf.getInt(pos)
        pos += 4
        checkSave(
            dataSectionBytes >= 96 && pos.toLong() + dataSectionBytes + 4L <= xpsBytes.size.toLong(),
            SaveErrorCode.CORRUPT_HEADER,
        )
        val sectionEnd = pos + dataSectionBytes

        val dirHeaderLen = buf.getShort(pos).toInt() and 0xFFFF
        checkSave(dirHeaderLen in 92..512 && pos + dirHeaderLen <= sectionEnd, SaveErrorCode.CORRUPT_HEADER)
        val dirName = readAsciiNullTerminated(xpsBytes, pos + 2, 64)
        validateEntryName(dirName)
        val dirMode = buf.getInt(pos + 0x4A) and 0xFFFF
        val dirCreated = Classic2Timestamp.decode(xpsBytes, pos + 0x4E)
        val dirModified = Classic2Timestamp.decode(xpsBytes, pos + 0x56)
        pos += dirHeaderLen

        val files = mutableListOf<Classic2SaveFile>()
        var totalPayload = 0L
        while (pos < sectionEnd) {
            checkSave(pos + 2 <= sectionEnd, SaveErrorCode.CORRUPT_HEADER)
            val fHeaderLen = buf.getShort(pos).toInt() and 0xFFFF
            checkSave(fHeaderLen in 92..512 && pos + fHeaderLen <= sectionEnd, SaveErrorCode.CORRUPT_HEADER)
            val fName = readAsciiNullTerminated(xpsBytes, pos + 2, 64)
            validateEntryName(fName)
            val fSize = buf.getInt(pos + 0x42)
            checkSave(
                fSize >= 0 &&
                    fSize.toLong() <= MAX_ANTI_BOMB_BYTES - totalPayload &&
                    pos.toLong() + fHeaderLen + fSize <= sectionEnd.toLong(),
                SaveErrorCode.CORRUPT_HEADER,
            )
            val fMode = buf.getInt(pos + 0x4A) and 0xFFFF
            val fCreated = Classic2Timestamp.decode(xpsBytes, pos + 0x4E)
            val fModified = Classic2Timestamp.decode(xpsBytes, pos + 0x56)
            pos += fHeaderLen
            val fData = xpsBytes.copyOfRange(pos, pos + fSize)
            pos += fSize
            totalPayload += fSize
            files.add(
                Classic2SaveFile(
                    name = fName,
                    bytes = fData,
                    mode = if (fMode == 0) DEFAULT_FILE_MODE else fMode,
                    created = fCreated,
                    modified = fModified,
                ),
            )
        }
        checkSave(pos == sectionEnd, SaveErrorCode.CORRUPT_HEADER)
        return Classic2SaveArchive(
            dirName = dirName,
            files = files,
            mode = if (dirMode == 0) DEFAULT_DIR_MODE else dirMode,
            created = dirCreated,
            modified = dirModified,
        )
    }

    fun writeXps(archive: Classic2SaveArchive, destFile: File, comment: String = "") = io {
        val encoded = writeXps(archive, comment)
        createNew(destFile) { out -> out.write(encoded) }
    }

    fun writeXps(archive: Classic2SaveArchive, comment: String = ""): ByteArray {
        val dataSection = ByteArrayOutputStream()
        fun writeXpsDescriptor(
            name: String,
            length: Int,
            mode: Int,
            created: Classic2Timestamp,
            modified: Classic2Timestamp,
        ) {
            val desc = ByteArray(96)
            val b = ByteBuffer.wrap(desc).order(LITTLE_ENDIAN)
            b.putShort(0, 96)
            val ascii = name.toByteArray(Charsets.US_ASCII)
            ascii.copyInto(desc, 2, 0, minOf(63, ascii.size))
            b.putInt(0x42, length)
            b.putInt(0x46, 0)
            b.putInt(0x4A, mode)
            created.encode().copyInto(desc, 0x4E)
            modified.encode().copyInto(desc, 0x56)
            dataSection.write(desc)
        }

        writeXpsDescriptor(
            name = archive.dirName,
            length = archive.files.size + 2,
            mode = archive.mode,
            created = archive.created,
            modified = archive.modified,
        )
        for (f in archive.files) {
            val raw = f.bytes
            checkSave(dataSection.size().toLong() + 96L + raw.size <= MAX_ANTI_BOMB_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            writeXpsDescriptor(f.name, raw.size, f.mode, f.created, f.modified)
            dataSection.write(raw)
        }
        val sectionBytes = dataSection.toByteArray()

        val out = ByteArrayOutputStream(sectionBytes.size + 256)
        fun putIntLE(v: Int) {
            val b = ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(v).array()
            out.write(b)
        }
        fun putLengthString(s: String) {
            val ascii = (s.take(512) + "\u0000").toByteArray(Charsets.US_ASCII)
            putIntLE(ascii.size)
            out.write(ascii)
        }

        putIntLE(2) // SharkPort / X-Port v2
        putIntLE(SHARKPORT_MAGIC.length)
        out.write(SHARKPORT_MAGIC.toByteArray(Charsets.US_ASCII))
        putIntLE(0) // terminal type
        putLengthString(archive.dirName)
        putLengthString("2000/01/01 00:00:00")
        putLengthString(comment)
        putIntLE(sectionBytes.size)
        out.write(sectionBytes)

        val bodyWithoutChecksum = out.toByteArray()
        var sum = 0
        for (b in bodyWithoutChecksum) {
            sum += (b.toInt() and 0xFF)
        }
        putIntLE(sum)
        return out.toByteArray()
    }

    fun convertXpsToPsu(xpsBytes: ByteArray): ByteArray = writePsu(readXps(xpsBytes))
    fun convertPsuToXps(psuBytes: ByteArray, comment: String = ""): ByteArray = writeXps(readPsu(psuBytes), comment)

    fun inspectReadOnlyContainer(file: File): Classic2ReadOnlyContainerInfo = io {
        inspectReadOnlyContainer(readBoundedFile(file, MAX_CONTAINER_BYTES))
    }

    fun inspectReadOnlyContainer(bytes: ByteArray): Classic2ReadOnlyContainerInfo {
        return when {
            bytes.size >= 0x28 && startsWithAscii(bytes, 0, CBS_MAGIC) -> {
                val rawHint = readAsciiNullTerminated(bytes, 0x10, 32)
                    .takeIf { candidate -> candidate.isNotEmpty() && candidate.all { it.code in 0x20..0x7E } }
                Classic2ReadOnlyContainerInfo(
                    kind = Classic2ReadOnlyContainerKind.CBS,
                    dirNameHint = rawHint,
                    totalBytes = bytes.size,
                    notice = "Read-only detection: proprietary stream cipher table is excluded by clean-room policy.",
                )
            }
            bytes.size >= 0x20 && startsWithAscii(bytes, 0, NPO_MAGIC) -> {
                val rawHint = readAsciiNullTerminated(bytes, 0x15, 32)
                    .takeIf { candidate -> candidate.isNotEmpty() && candidate.all { it.code in 0x20..0x7E } }
                Classic2ReadOnlyContainerInfo(
                    kind = Classic2ReadOnlyContainerKind.NPO,
                    dirNameHint = rawHint,
                    totalBytes = bytes.size,
                    notice = "Read-only detection: container lacks an open specification for extraction or writing.",
                )
            }
            else -> throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
        }
    }

    fun extractCbs(bytes: ByteArray): Classic2SaveArchive {
        inspectReadOnlyContainer(bytes).also {
            checkSave(it.kind == Classic2ReadOnlyContainerKind.CBS, SaveErrorCode.INVALID_FORMAT)
        }
        throw SaveKitException(
            SaveErrorCode.UNSUPPORTED_FORMAT,
            detail = "CBS extraction is unsupported: proprietary cipher S-box excluded.",
        )
    }

    fun writeCbs(archive: Classic2SaveArchive): ByteArray {
        throw SaveKitException(
            SaveErrorCode.UNSUPPORTED_FORMAT,
            detail = "CBS creation is unsupported: proprietary cipher S-box excluded.",
        )
    }

    fun extractNpo(bytes: ByteArray): Classic2SaveArchive {
        inspectReadOnlyContainer(bytes).also {
            checkSave(it.kind == Classic2ReadOnlyContainerKind.NPO, SaveErrorCode.INVALID_FORMAT)
        }
        throw SaveKitException(
            SaveErrorCode.UNSUPPORTED_FORMAT,
            detail = "NPO extraction is unsupported: no open container specification.",
        )
    }

    fun writeNpo(archive: Classic2SaveArchive): ByteArray {
        throw SaveKitException(
            SaveErrorCode.UNSUPPORTED_FORMAT,
            detail = "NPO creation is unsupported: no open container specification.",
        )
    }

    internal fun writeDirectoryEntry(
        target: ByteArray,
        offset: Int,
        mode: Int,
        length: Int,
        cluster: Int,
        created: Classic2Timestamp,
        modified: Classic2Timestamp,
        name: String,
        dirEntryIndex: Int = 0,
    ) {
        target.fill(0, offset, offset + DIR_ENTRY_BYTES)
        val b = ByteBuffer.wrap(target).order(LITTLE_ENDIAN)
        b.putShort(offset, mode.toShort())
        b.putInt(offset + 0x04, length)
        created.encode().copyInto(target, offset + 0x08)
        b.putInt(offset + 0x10, cluster)
        b.putInt(offset + 0x14, dirEntryIndex)
        modified.encode().copyInto(target, offset + 0x18)
        val nameAscii = name.toByteArray(Charsets.US_ASCII)
        checkSave(nameAscii.size < 32, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        nameAscii.copyInto(target, offset + 0x40)
    }

    private fun computeMaxCrc32(maxBytes: ByteArray): Long {
        val crc = CRC32()
        crc.update(maxBytes, 0, 0x0C)
        crc.update(byteArrayOf(0, 0, 0, 0))
        crc.update(maxBytes, 0x10, maxBytes.size - 0x10)
        return crc.value
    }

    private fun readBoundedFile(file: File, maxBytes: Int): ByteArray {
        val size = SaveFileIdentity.read(file).sizeBytes
        checkSave(size in 1L..maxBytes.toLong(), SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val out = ByteArray(size.toInt())
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            DataInputStream(input).readFully(out)
            checkSave(input.read() == -1, SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        return out
    }

    internal fun readAsciiNullTerminated(buf: ByteArray, offset: Int, maxLen: Int): String {
        var len = 0
        while (len < maxLen && offset + len < buf.size && buf[offset + len] != 0.toByte()) {
            len++
        }
        return String(buf, offset, len, Charsets.US_ASCII)
    }

    private fun startsWithAscii(buf: ByteArray, offset: Int, expected: String): Boolean {
        if (offset + expected.length > buf.size) return false
        for (i in expected.indices) {
            if ((buf[offset + i].toInt() and 0xFF) != expected[i].code) return false
        }
        return true
    }
}

/**
 * Clean-room pure Kotlin implementation of Okumura's 1989 LZARI (LZSS + adaptive order-0 arithmetic coding)
 * with strict 64 MiB anti-bomb output guard.
 */
object LzariCodec {
    private const val N = 4096
    private const val F = 60
    private const val THRESHOLD = 2
    private const val N_CHAR = 256 - THRESHOLD + F

    private const val M = 15
    private const val Q1 = 1L shl M
    private const val Q2 = 2L * Q1
    private const val Q3 = 3L * Q1
    private const val Q4 = 4L * Q1
    private const val MAX_CUM = Q1 - 1L

    fun compress(plain: ByteArray): ByteArray {
        checkSave(plain.size <= Classic2ContainerTools.MAX_ANTI_BOMB_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val out = ByteArrayOutputStream(plain.size / 2 + 64)
        val sizeHeader = ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(plain.size).array()
        out.write(sizeHeader)
        if (plain.isEmpty()) return out.toByteArray()

        val model = AdaptiveModel()
        var bitBuffer = 0
        var bitMask = 128

        fun putBit(bit: Int) {
            if (bit != 0) bitBuffer = bitBuffer or bitMask
            bitMask = bitMask ushr 1
            if (bitMask == 0) {
                out.write(bitBuffer)
                bitBuffer = 0
                bitMask = 128
            }
        }

        fun flushBits() {
            if (bitMask != 128) {
                out.write(bitBuffer)
                bitBuffer = 0
                bitMask = 128
            }
        }

        var low = 0L
        var high = Q4
        var shifts = 0

        fun outputBit(bit: Int) {
            putBit(bit)
            while (shifts > 0) {
                putBit(bit xor 1)
                shifts--
            }
        }

        fun renormalize() {
            while (true) {
                if (high <= Q2) {
                    outputBit(0)
                } else if (low >= Q2) {
                    outputBit(1)
                    low -= Q2
                    high -= Q2
                } else if (low >= Q1 && high <= Q3) {
                    shifts++
                    low -= Q1
                    high -= Q1
                } else {
                    break
                }
                low += low
                high += high
            }
        }

        fun encodeChar(ch: Int) {
            val sym = model.charToSym[ch]
            val range = high - low
            high = low + (range * model.symCum[sym - 1]) / model.symCum[0]
            low += (range * model.symCum[sym]) / model.symCum[0]
            renormalize()
            model.update(sym)
        }

        fun encodePosition(position: Int) {
            val range = high - low
            high = low + (range * model.positionCum[position]) / model.positionCum[0]
            low += (range * model.positionCum[position + 1]) / model.positionCum[0]
            renormalize()
        }

        val ring = ByteArray(N + F)
        ring.fill(' '.code.toByte(), 0, N - F)
        val head = IntArray(65536) { -1 }
        val prev = IntArray(N) { -1 }

        fun hash2(p: Int): Int =
            ((ring[p].toInt() and 0xFF) shl 8) or (ring[(p + 1) and (N - 1)].toInt() and 0xFF)

        fun insertPos(p: Int) {
            val h = hash2(p)
            prev[p] = head[h]
            head[h] = p
        }

        for (i in 0 until N - F) {
            val b0 = ring[i].toInt() and 0xFF
            val b1 = if (i + 1 < N - F) (ring[i + 1].toInt() and 0xFF) else 0x20
            val h = (b0 shl 8) or b1
            prev[i] = head[h]
            head[h] = i
        }

        var inPos = 0
        var r = N - F
        while (inPos < plain.size) {
            val maxLen = minOf(F, plain.size - inPos)
            for (k in 0 until maxLen) {
                val b = plain[inPos + k]
                ring[(r + k) and (N - 1)] = b
            }

            var bestLen = 0
            var bestPos = 0
            if (maxLen > THRESHOLD) {
                var candidate = head[hash2(r)]
                var steps = 0
                while (candidate != -1 && steps < 128) {
                    val dist = (r - candidate) and (N - 1)
                    if (dist in 1 until (N - F)) {
                        var mLen = 0
                        while (mLen < maxLen &&
                            ring[(candidate + mLen) and (N - 1)] == ring[(r + mLen) and (N - 1)]
                        ) {
                            mLen++
                        }
                        if (mLen > bestLen) {
                            bestLen = mLen
                            bestPos = candidate
                            if (bestLen == maxLen) break
                        }
                    }
                    candidate = prev[candidate]
                    steps++
                }
            }

            if (bestLen <= THRESHOLD) {
                bestLen = 1
                encodeChar(plain[inPos].toInt() and 0xFF)
            } else {
                encodeChar(255 - THRESHOLD + bestLen)
                encodePosition((r - bestPos - 1) and (N - 1))
            }

            for (k in 0 until bestLen) {
                val nextLookaheadIdx = inPos + maxLen + k
                if (nextLookaheadIdx < plain.size) {
                    ring[(r + maxLen + k) and (N - 1)] = plain[nextLookaheadIdx]
                }
                insertPos((r + k) and (N - 1))
            }
            r = (r + bestLen) and (N - 1)
            inPos += bestLen
        }

        shifts++
        if (low < Q1) outputBit(0) else outputBit(1)
        flushBits()
        return out.toByteArray()
    }

    fun decompress(
        compressed: ByteArray,
        maxOutputBytes: Int = Classic2ContainerTools.MAX_ANTI_BOMB_BYTES,
    ): ByteArray {
        checkSave(maxOutputBytes in 1..Classic2ContainerTools.MAX_ANTI_BOMB_BYTES, SaveErrorCode.INVALID_INPUT)
        checkSave(compressed.size >= 4, SaveErrorCode.CORRUPT_HEADER)
        val declaredSize = ByteBuffer.wrap(compressed).order(LITTLE_ENDIAN).getInt(0).toLong() and 0xFFFFFFFFL
        checkSave(declaredSize <= maxOutputBytes.toLong(), SaveErrorCode.ZIP_BOMB)
        val targetSize = declaredSize.toInt()
        if (targetSize == 0) return ByteArray(0)

        val model = AdaptiveModel()
        var inByteIdx = 4
        var bitBuffer = 0
        var bitMask = 0
        var trailingZeroBits = 0

        fun getBit(): Long {
            bitMask = bitMask ushr 1
            if (bitMask == 0) {
                if (inByteIdx < compressed.size) {
                    bitBuffer = compressed[inByteIdx++].toInt() and 0xFF
                } else {
                    trailingZeroBits += 8
                    checkSave(trailingZeroBits <= 512, SaveErrorCode.CORRUPT_HEADER)
                    bitBuffer = 0
                }
                bitMask = 128
            }
            return if ((bitBuffer and bitMask) != 0) 1L else 0L
        }

        var low = 0L
        var high = Q4
        var value = 0L
        repeat(M + 2) {
            value = (value shl 1) + getBit()
        }

        fun renormalizeDecode() {
            while (true) {
                if (low >= Q2) {
                    value -= Q2
                    low -= Q2
                    high -= Q2
                } else if (low >= Q1 && high <= Q3) {
                    value -= Q1
                    low -= Q1
                    high -= Q1
                } else if (high > Q2) {
                    break
                }
                low += low
                high += high
                value = (value shl 1) + getBit()
            }
        }

        fun decodeChar(): Int {
            val range = high - low
            checkSave(range > 0L, SaveErrorCode.CORRUPT_HEADER)
            val target = (((value - low + 1L) * model.symCum[0] - 1L) / range)
            var lo = 1
            var hi = N_CHAR
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (model.symCum[mid] > target) lo = mid + 1 else hi = mid
            }
            val sym = lo
            high = low + (range * model.symCum[sym - 1]) / model.symCum[0]
            low += (range * model.symCum[sym]) / model.symCum[0]
            renormalizeDecode()
            val ch = model.symToChar[sym]
            model.update(sym)
            return ch
        }

        fun decodePosition(): Int {
            val range = high - low
            checkSave(range > 0L, SaveErrorCode.CORRUPT_HEADER)
            val target = (((value - low + 1L) * model.positionCum[0] - 1L) / range)
            var lo = 1
            var hi = N
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (model.positionCum[mid] > target) lo = mid + 1 else hi = mid
            }
            val position = lo - 1
            high = low + (range * model.positionCum[position]) / model.positionCum[0]
            low += (range * model.positionCum[position + 1]) / model.positionCum[0]
            renormalizeDecode()
            return position
        }

        val out = ByteArray(targetSize)
        val ring = ByteArray(N)
        ring.fill(' '.code.toByte(), 0, N - F)
        var r = N - F
        var outPos = 0

        while (outPos < targetSize) {
            val c = decodeChar()
            if (c < 256) {
                val b = c.toByte()
                out[outPos++] = b
                ring[r] = b
                r = (r + 1) and (N - 1)
            } else {
                val matchLen = c - 255 + THRESHOLD
                val srcPos = (r - decodePosition() - 1) and (N - 1)
                for (k in 0 until matchLen) {
                    if (outPos >= targetSize) break
                    val b = ring[(srcPos + k) and (N - 1)]
                    out[outPos++] = b
                    ring[r] = b
                    r = (r + 1) and (N - 1)
                }
            }
        }
        return out
    }

    private class AdaptiveModel {
        val charToSym = IntArray(N_CHAR)
        val symToChar = IntArray(N_CHAR + 1)
        val symFreq = IntArray(N_CHAR + 1)
        val symCum = LongArray(N_CHAR + 1)
        val positionCum = LongArray(N + 1)

        init {
            symCum[N_CHAR] = 0L
            for (sym in N_CHAR downTo 1) {
                val ch = sym - 1
                charToSym[ch] = sym
                symToChar[sym] = ch
                symFreq[sym] = 1
                symCum[sym - 1] = symCum[sym] + 1L
            }
            symFreq[0] = 0
            positionCum[N] = 0L
            for (i in N downTo 1) {
                positionCum[i - 1] = positionCum[i] + (10000L / (i + 200L))
            }
        }

        fun update(sym: Int) {
            if (symCum[0] >= MAX_CUM) {
                var c = 0L
                for (i in N_CHAR downTo 1) {
                    symCum[i] = c
                    val f = (symFreq[i] + 1) ushr 1
                    symFreq[i] = f
                    c += f
                }
                symCum[0] = c
            }
            var i = sym
            while (symFreq[i] == symFreq[i - 1]) {
                i--
            }
            if (i < sym) {
                val chI = symToChar[i]
                val chSym = symToChar[sym]
                symToChar[i] = chSym
                symToChar[sym] = chI
                charToSym[chI] = sym
                charToSym[chSym] = i
            }
            symFreq[i]++
            while (i > 0) {
                i--
                symCum[i]++
            }
        }
    }
}
