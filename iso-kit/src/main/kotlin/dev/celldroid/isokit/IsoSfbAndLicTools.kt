package dev.celldroid.isokit

import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32

internal val UPDATE_DIR = DISC_ROOT_DIR.substringBefore('_') + "_UPDATE"
internal const val LIC_PATH = "LICDIR/LIC.DAT"
internal const val GAME_LIC_PATH = "$DISC_ROOT_DIR/$LIC_PATH"

data class SfbInfo(val version: Int, val entries: Map<String, String>) {
    val titleId get() = entries["TITLE_ID"]?.replace("-", "")
    val hybridFlag get() = entries["HYBRID_FLAG"]
}

data class IsoPresence(val hasSfb: Boolean, val hasLicDat: Boolean, val hasUpdateDir: Boolean)
enum class IsoPlatformHint { UNKNOWN, NATIVE, CLASSIC_1, CLASSIC_2 }

internal fun normalizedTitleId(raw: String): String {
    val id = raw.trim().removeRangeIfHyphen()
    require(id.length == 9 && id.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' })
    return id.uppercase()
}

private fun String.removeRangeIfHyphen() = if (length == 10 && this[4] == '-') removeRange(4, 5) else this

object IsoSfbAndLicTools {
    fun generateMinimalSfb(titleId: String, hybridFlag: String = "g"): ByteArray {
        val id = normalizedTitleId(titleId)
        val b = ByteBuffer.allocate(0x2000)
        b.putInt(0x2e534642).putInt(0x10000)
        fun field(row: Int, key: String, offset: Int, length: Int, value: String) {
            require(value.length in 1..length && value.all { it.code in 32..126 })
            b.position(row)
            b.put(key.toByteArray())
            b.position(row + 16)
            b.putInt(offset).putInt(length)
            b.position(offset)
            b.put(value.toByteArray())
        }
        field(32, "HYBRID_FLAG", 512, 32, hybridFlag)
        field(64, "TITLE_ID", 544, 16, id.take(4) + "-" + id.drop(4))
        field(96, "VERSION", 560, 16, "01.00")
        return b.array()
    }

    fun parseSfb(bytes: ByteArray): SfbInfo {
        val b = ByteBuffer.wrap(bytes)
        require(bytes.size >= 64 && b.int == 0x2e534642)
        val version = b.int
        require(version > 0)
        val fields = linkedMapOf<String, String>()
        var end = minOf(512, bytes.size)
        var pos = 32
        while (pos + 32 <= end && bytes[pos].toInt() != 0) {
            val key = String(bytes, pos, 16, Charsets.US_ASCII).substringBefore('\u0000')
            val offset = b.getInt(pos + 16)
            val size = b.getInt(pos + 20)
            require(offset >= pos + 32 && size in 1..(bytes.size - offset) && key !in fields)
            fields[key] = String(bytes, offset, size, Charsets.US_ASCII).substringBefore('\u0000')
            end = minOf(end, offset)
            pos += 32
        }
        require(fields.isNotEmpty())
        return SfbInfo(version, fields)
    }

    fun generateLicDat(titleId: String): ByteArray {
        val b = ByteBuffer.allocate(65536)
        b.put("PS3LICDA".toByteArray()).putInt(1).putInt(Int.MIN_VALUE)
        b.putInt(0x900).putInt(0x800).putInt(0x100).putInt(1)
        b.position(0x800)
        b.put(1.toByte()).put(normalizedTitleId(titleId).toByteArray())
        b.putInt(32, CRC32().apply { update(b.array(), 0, 0x900) }.value.toInt())
        return b.array()
    }

    /** Validates the single-entry profile produced above, including checksum and padding. */
    fun validateLicDat(bytes: ByteArray, titleId: String? = null): Boolean {
        if (bytes.size != 65536) return false
        val id = titleId ?: String(bytes, 0x801, 9, Charsets.US_ASCII)
        return runCatching { bytes.contentEquals(generateLicDat(id)) }.getOrDefault(false)
    }

    fun presence(inspection: IsoInspection) = presence(inspection.entries.map { it.path to it.isDirectory })

    fun presence(folder: File) = presence(IsoFolderValidator.validate(folder).entries.map { it.relPath to it.isDirectory })

    internal fun presence(paths: List<Pair<String, Boolean>>) = IsoPresence(
        paths.any { (p, dir) -> !dir && p.equals(DISC_SFB_PATH, true) },
        paths.any { (p, dir) -> !dir && (p.equals(LIC_PATH, true) || p.equals(GAME_LIC_PATH, true)) },
        paths.any { (p, dir) -> dir && p.equals(UPDATE_DIR, true) },
    )
}
