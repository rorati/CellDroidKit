package dev.celldroid.save

import java.io.*
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.serialization.Serializable

@Serializable enum class SavePlatform { CONSOLE, CLASSIC_1, CLASSIC_2, PORTABLE }
enum class SaveFormatKind {
    CONSOLE_FOLDER, PORTABLE_FOLDER, CLASSIC1_CARD, CLASSIC1_SINGLE, CLASSIC2_CARD,
    CLASSIC2_SINGLE, PSV_TYPE1, PSV_TYPE2, VMP_CARD, VME_CARD, SAVE_ZIP_BACKUP, PATCH_FILE, UNKNOWN
}

@Serializable enum class SaveErrorCode {
    INVALID_INPUT, INVALID_FORMAT, CORRUPT_HEADER, SIZE_LIMIT_EXCEEDED, PATH_TRAVERSAL,
    SYMLINK_REJECTED, ZIP_SLIP, ZIP_BOMB, MISSING_KEY, KEY_MISMATCH, INTEGRITY_FAILED,
    UNLOCK_MUTATION_SUSPECTED, OUT_OF_BOUNDS, FILE_EXISTS, FILE_IDENTITY_MISMATCH,
    CANCELLED, IO_ERROR, UNSUPPORTED_FORMAT
}

class SaveKitException(val code: SaveErrorCode, val detail: String? = null, cause: Throwable? = null) :
    Exception(code.name, cause)

internal fun checkSave(ok: Boolean, code: SaveErrorCode = SaveErrorCode.INVALID_FORMAT) {
    if (!ok) throw SaveKitException(code)
}

internal inline fun <T> io(block: () -> T): T = try {
    block()
} catch (e: FileAlreadyExistsException) {
    throw SaveKitException(SaveErrorCode.FILE_EXISTS, cause = e)
} catch (e: java.util.zip.ZipException) {
    throw SaveKitException(SaveErrorCode.INVALID_FORMAT, cause = e)
} catch (e: IOException) {
    throw SaveKitException(SaveErrorCode.IO_ERROR, cause = e)
} catch (e: IllegalArgumentException) {
    throw SaveKitException(SaveErrorCode.INVALID_FORMAT, cause = e)
}

fun interface SaveProgressListener { fun onProgress(bytesDone: Long, totalBytes: Long) }
fun interface SaveCancellationToken {
    fun isCancelled(): Boolean
    fun check() = checkSave(!isCancelled(), SaveErrorCode.CANCELLED)
}

data class SaveEntryInfo(val relativePath: String, val sizeBytes: Long, val isProtected: Boolean, val isDirectory: Boolean)
data class SaveFileIdentity(val fileKey: Any?, val sizeBytes: Long, val mtimeEpochMs: Long) {
    companion object {
        fun read(file: File) = io {
            val a = Files.readAttributes(SavePathSafety.checked(file), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            checkSave(a.isRegularFile, SaveErrorCode.INVALID_INPUT)
            SaveFileIdentity(a.fileKey(), a.size(), a.lastModifiedTime().toMillis())
        }
    }
}

object SavePathSafety {
    private val userMount = Regex("^/data/user/\\d+$")

    internal fun isTrustedAndroidMountPrefix(path: Path): Boolean = when (val name = path.toString()) {
        "/data/data", "/sdcard", "/storage/self", "/storage/self/primary" -> true
        else -> userMount.matches(name)
    }

    fun requireSafePath(file: File): Path = io { checked(file) }

    internal fun checked(file: File): Path {
        val p = file.toPath().toAbsolutePath()
        val target = p.normalize()
        var current = requireNotNull(p.root)
        for (part in p) {
            checkSave(part.toString() != "..", SaveErrorCode.PATH_TRAVERSAL)
            if (part.toString() == ".") continue
            current = current.resolve(part)
            checkSave(
                !Files.isSymbolicLink(current) || (current != target && isTrustedAndroidMountPrefix(current)),
                SaveErrorCode.SYMLINK_REJECTED,
            )
        }
        return target
    }

    fun validateRelative(name: String) {
        checkSave(name.none { it.isISOControl() || it == '\\' || it == ':' } &&
            name.split('/').none { it.isBlank() || it == "." || it == ".." }, SaveErrorCode.PATH_TRAVERSAL)
    }

    fun resolve(root: File, name: String): File = io {
        validateRelative(name)
        val base = checked(root)
        val path = checked(base.resolve(name).toFile())
        checkSave(path.startsWith(base), SaveErrorCode.PATH_TRAVERSAL)
        path.toFile()
    }
}

data class SaveFileDetectionResult(val kind: SaveFormatKind, val isEncrypted: Boolean = false, val notice: String? = null)

const val MAX_CONTAINER_BYTES = 16 * 1024 * 1024
const val MAX_CARD_BYTES = 72 * 1024 * 1024

object SaveDirectoryDetector {
    private const val VME_EXACT_BYTES = 8_667_136L
    private const val GME_HEADER_BYTES = 3_904L
    private const val CLASSIC1_RAW_BYTES = 131_072L
    private const val CLASSIC1_BLOCK_BYTES = 8_192L

    fun formatNotice(kind: SaveFormatKind): String? = when (kind) {
        SaveFormatKind.VME_CARD -> "Encrypted virtual card container (0x844000 bytes); user 16-byte VMC key required."
        else -> null
    }

    fun inspectFile(file: File): SaveFileDetectionResult {
        val kind = detectFile(file)
        val notice = formatNotice(kind)
        return SaveFileDetectionResult(kind, isEncrypted = kind == SaveFormatKind.VME_CARD, notice = notice)
    }

    fun detect(dir: File): SaveFormatKind = io {
        val sfo = SavePathSafety.resolve(dir, "PARAM.SFO")
        if (!sfo.isFile || sfo.length() !in 20L..1048576L) return@io SaveFormatKind.UNKNOWN
        val doc = Files.newInputStream(sfo.toPath(), NOFOLLOW_LINKS).use {
            val data = ByteArray(sfo.length().coerceAtMost(1048576).toInt())
            DataInputStream(it).readFully(data)
            checkSave(it.read() == -1, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            SaveSfoDocument.parse(data)
        }
        when (doc.category) {
            "SD" -> SaveFormatKind.CONSOLE_FOLDER
            "MS" -> SaveFormatKind.PORTABLE_FOLDER
            else -> SaveFormatKind.UNKNOWN
        }
    }

    fun detectFile(file: File): SaveFormatKind = io {
        val size = SaveFileIdentity.read(file).sizeBytes
        when (file.extension.lowercase()) {
            "psv", "mcs", "psu", "vmp", "max", "xps" ->
                checkSave(size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            "vm2", "mc2", "mcr", "mcd", "vm1", "gme", "vme" ->
                checkSave(size <= MAX_CARD_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        }
        val prefixLen = minOf(size, 4096L).toInt()
        val header = ByteArray(prefixLen)
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use {
            DataInputStream(it).readFully(header, 0, prefixLen)
        }
        fun startsWithAscii(expected: String, offset: Int = 0): Boolean {
            if (offset < 0 || offset + expected.length > prefixLen) return false
            for (i in expected.indices) {
                if ((header[offset + i].toInt() and 0xFF) != expected[i].code) return false
            }
            return true
        }
        fun u16le(offset: Int): Int =
            (header[offset].toInt() and 0xFF) or ((header[offset + 1].toInt() and 0xFF) shl 8)
        fun u32le(offset: Int): Int =
            u16le(offset) or (u16le(offset + 2) shl 16)

        when {
            size == CLASSIC1_RAW_BYTES && startsWithAscii("MC") -> SaveFormatKind.CLASSIC1_CARD
            size == GME_HEADER_BYTES + CLASSIC1_RAW_BYTES && startsWithAscii("123-456-STD\u0000") &&
                startsWithAscii("MC", GME_HEADER_BYTES.toInt()) -> SaveFormatKind.CLASSIC1_CARD
            size == 131_200L && startsWithAscii("\u0000PMV") -> SaveFormatKind.VMP_CARD
            size >= 0x64L && startsWithAscii("\u0000VSP") -> when (u32le(0x3C)) {
                1 -> SaveFormatKind.PSV_TYPE1
                2 -> SaveFormatKind.PSV_TYPE2
                else -> SaveFormatKind.UNKNOWN
            }
            size in setOf(8388608L, 8650752L, 16777216L, 17301504L, 33554432L, 34603008L, 67108864L, 69206016L) &&
                startsWithAscii(" Memory Card Format ", 8) -> SaveFormatKind.CLASSIC2_CARD
            size == VME_EXACT_BYTES -> SaveFormatKind.VME_CARD
            size >= 0x5CL && startsWithAscii("Ps2PowerSave") -> SaveFormatKind.CLASSIC2_SINGLE
            size >= 0x20L && u32le(4) == 13 && startsWithAscii("SharkPortSave", 8) -> SaveFormatKind.CLASSIC2_SINGLE
            size >= 0x28L && startsWithAscii("CFU\u0000") -> SaveFormatKind.CLASSIC2_SINGLE
            size >= 0x20L && startsWithAscii("nPort") -> SaveFormatKind.CLASSIC2_SINGLE
            isPsuContainer(header, prefixLen, size, ::u16le, ::u32le) -> SaveFormatKind.CLASSIC2_SINGLE
            isMcsSingle(header, prefixLen, size, ::u32le) -> SaveFormatKind.CLASSIC1_SINGLE
            size in (54L + CLASSIC1_BLOCK_BYTES)..(54L + 15L * CLASSIC1_BLOCK_BYTES) &&
                (size - 54L) % CLASSIC1_BLOCK_BYTES == 0L && startsWithAscii("SC", 54) -> SaveFormatKind.CLASSIC1_SINGLE
            startsWithAscii("PK\u0003\u0004") -> {
                SaveZipBackupEngine.inspectBackupZip(file)
                SaveFormatKind.SAVE_ZIP_BACKUP
            }
            isSavePatchText(file.name, header, prefixLen, size) -> SaveFormatKind.PATCH_FILE
            else -> SaveFormatKind.UNKNOWN
        }
    }

    private inline fun isMcsSingle(
        header: ByteArray,
        prefixLen: Int,
        size: Long,
        u32le: (Int) -> Int,
    ): Boolean {
        if (prefixLen < 0x82) return false
        val payload = size - 128L
        if (payload !in CLASSIC1_BLOCK_BYTES..(15L * CLASSIC1_BLOCK_BYTES) || payload % CLASSIC1_BLOCK_BYTES != 0L) {
            return false
        }
        val state = header[0].toInt() and 0xFF
        if (state != 0x51 && state != 0xA1) return false
        if (header[1] != 0.toByte() || header[2] != 0.toByte() || header[3] != 0.toByte()) return false
        if (u32le(4).toLong() != payload) return false
        return header[0x80] == 'S'.code.toByte() && header[0x81] == 'C'.code.toByte()
    }

    private inline fun isPsuContainer(
        header: ByteArray,
        prefixLen: Int,
        size: Long,
        u16le: (Int) -> Int,
        u32le: (Int) -> Int,
    ): Boolean {
        if (size < 1536L || size % 512L != 0L || prefixLen < 1536) return false
        val rootMode = u16le(0)
        if ((rootMode and 0x8020) != 0x8020 || (rootMode and 0x0010) != 0) return false
        val entryCount = u32le(4)
        if (entryCount !in 2..4096) return false
        val rootNameFirst = header[0x40].toInt() and 0xFF
        if (rootNameFirst !in 0x21..0x7E || rootNameFirst == '/'.code || rootNameFirst == '\\'.code) return false
        val dotMode = u16le(0x200)
        val dotDotMode = u16le(0x400)
        if ((dotMode and 0x8020) != 0x8020 || (dotDotMode and 0x8020) != 0x8020) return false
        val isDot = header[0x240] == '.'.code.toByte() && header[0x241] == 0.toByte()
        val isDotDot = header[0x440] == '.'.code.toByte() && header[0x441] == '.'.code.toByte() && header[0x442] == 0.toByte()
        if (!isDot || !isDotDot) return false
        if (entryCount == 2) return size == 1536L
        if (prefixLen >= 2048) {
            val firstChildSize = u32le(0x604).toLong() and 0xFFFFFFFFL
            val paddedClusters = ((firstChildSize + 1023L) / 1024L) * 1024L
            if (1536L + 512L + paddedClusters > size) return false
        }
        return true
    }

    private fun isSavePatchText(fileName: String, header: ByteArray, prefixLen: Int, size: Long): Boolean {
        if (size !in 1L..(4L shl 20) || prefixLen == 0) return false
        for (i in 0 until prefixLen) {
            val b = header[i].toInt() and 0xFF
            if (b == 0 || (b < 0x20 && b != '\t'.code && b != '\n'.code && b != '\r'.code)) return false
        }
        var safeUtf8Len = prefixLen
        if (size > prefixLen) {
            while (safeUtf8Len > maxOf(0, prefixLen - 4) && (header[safeUtf8Len - 1].toInt() and 0xC0) == 0x80) {
                safeUtf8Len--
            }
            if (safeUtf8Len > 0 && (header[safeUtf8Len - 1].toInt() and 0xC0) == 0xC0) {
                safeUtf8Len--
            }
        }
        val text = runCatching {
            header.copyOf(safeUtf8Len).decodeToString(throwOnInvalidSequence = true)
        }.getOrNull() ?: return false
        val lines = text.removePrefix("\uFEFF")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(12)
            .toList()
        if (lines.isEmpty()) return false
        val first = lines.first()
        val hasPatchExtension = fileName.lowercase().endsWith(".savepatch")
        val hasCommentBanner = first.startsWith("; ") || (hasPatchExtension && first.startsWith(";"))
        val hasTargetColon = first.startsWith(":") && first.length in 2..128 &&
            first.drop(1).all { it.code in 0x20..0x7E && it != '/' && it != '\\' }
        val hasBracketSection = first.startsWith("[") && first.endsWith("]") && first.length in 3..128
        if (!hasCommentBanner && !hasTargetColon && !hasBracketSection) return false
        if (hasPatchExtension) return true
        return lines.any { it.startsWith(":") && it.length > 1 } ||
            (lines.any { it.startsWith("; ") } && lines.any { it.startsWith("[") && it.endsWith("]") })
    }
}
