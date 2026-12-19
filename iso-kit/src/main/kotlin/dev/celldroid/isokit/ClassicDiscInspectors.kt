package dev.celldroid.isokit

import dev.celldroid.core.io.*
import dev.celldroid.core.service.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoParser

enum class ClassicDiscKind { CLASSIC_1, CLASSIC_2, PORTABLE_UMD, VIDEO_BD, VIDEO_DVD, UNKNOWN }
enum class ClassicMedium { CD, DVD, DVD9 }
data class Classic1Inspection(val tracks: List<CueTrack>, val xaForm2Warning: Boolean,
    val multiTrackUnmerged: Boolean, val sbiFile: File?)
data class Classic2Inspection(val serial: String?, val regionHint: String?, val version: String?,
    val vmode: String?, val medium: ClassicMedium, val configFile: File?)
data class PortableUmdInspection(val umdData: String?, val sfo: SfoDocument?, val icon0: ByteArray?, val compressed: Boolean)
data class SbiInspection(val recordCount: Int)

internal fun sibling(file: File, name: String): File? {
    checkSafePath(file)
    checkLeaf(name)
    val parent = requireNotNull(file.absoluteFile.parentFile)
    val exact = File(parent, name)
    checkSafePath(exact)
    val found = if (exact.exists()) exact else parent.listFiles()?.singleOrNull { it.name.equals(name, true) }
    return found?.also { checkSafePath(it); require(it.isFile) }
}

object ClassicDiscInspector {
    fun inspectCueOrBin(file: File, listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE): Classic1Inspection {
        checkSafePath(file)
        cancellation.throwIfCancelled()
        val sheet = when (file.extension.lowercase()) {
            "cue" -> BinCueConverter.parseCue(file)
            "ccd" -> CloneCdConverter.sheet(file)
            else -> sibling(file, file.nameWithoutExtension + ".cue")?.let { BinCueConverter.parseCue(it) }
                ?: run {
                    val mode = FileByteSource(file).use {
                        when {
                            it.size % 2352 != 0L -> { require(it.size % 2048 == 0L); CueTrackMode.MODE1_2048 }
                            it.readBytesAt(15, 1)[0].toInt() == 2 -> CueTrackMode.MODE2_2352
                            else -> CueTrackMode.MODE1_2352
                        }
                    }
                    CueSheet(file, listOf(CueFileEntry(file.name, "BINARY", listOf(CueTrack(1, mode, 0)))))
                }
        }
        val xa = sheet.files.any { part ->
            val bin = File(file.parentFile, discPath(part.binFileName))
            checkSafePath(bin)
            require(bin.isFile)
            FileByteSource(bin).use { src ->
                part.tracks.withIndex().any track@{ (i, t) ->
                    val mode = t.mode
                    if (mode.xaSubHeaderOffset < 0) return@track false
                    val stride = mode.rawSectorBytes
                    var pos = t.index01SectorOffset * stride
                    val end = part.tracks.getOrNull(i+1)?.let { (it.index00SectorOffset ?: it.index01SectorOffset) * stride } ?: src.size
                    require(pos in 0..end && end <= src.size && end % stride == 0L)
                    while (pos < end) {
                        cancellation.throwIfCancelled()
                        val bytes = src.readBytesAt(pos, minOf(end - pos, stride * 128L).toInt())
                        for (p in mode.xaSubHeaderOffset + 2 until bytes.size step stride)
                            if (bytes[p].toInt() and 32 != 0) return@track true
                        pos += bytes.size
                        listener.report(pos, src.size, bin.name)
                    }
                    false
                }
            }
        }
        return Classic1Inspection(sheet.files.flatMap { it.tracks }, xa, sheet.files.size > 1,
            sibling(file, file.nameWithoutExtension + ".sbi"))
    }

    private fun metadata(source: SeekableByteSource, info: IsoInspection, path: String, limit: Int): ByteArray? {
        val reader = IsoInspector()
        val e = reader.findEntry(info.entries, path) ?: return null
        require(e.size in 0..limit.toLong())
        return reader.readEntryBytes(source, e, IsoRegionTable.parse(source.readBytesAt(0, 2048), info.sectorCount), null, limit)
    }

    fun inspectCon2Iso(source: SeekableByteSource, isoFile: File? = null): Classic2Inspection {
        val info = IsoInspector().inspect(source)
        val fields = metadata(source, info, "SYSTEM.CNF", 65536)?.decodeToString()?.lineSequence()
            ?.filter { '=' in it }?.associate { it.substringBefore('=').trim().uppercase() to it.substringAfter('=').trim() }.orEmpty()
        val serial = fields["BOOT2"]?.substringBefore(';')?.substringAfterLast(':')?.substringAfterLast('\\')
            ?.substringAfterLast('/')?.uppercase()?.filter(Char::isLetterOrDigit)?.takeIf { it.length == 9 }
            ?.let { it.take(4) + "-" + it.drop(4) }
        val region = when (serial?.take(4)) {
            "SLUS", "SCUS" -> "US"
            "SLES", "SCES" -> "EU"
            "SLPS", "SCPS", "SLPM" -> "JP"
            "SLKA", "SCKA" -> "KR"
            else -> null
        }
        val medium = when {
            source.size > 4700000000L -> ClassicMedium.DVD9
            source.size > 800000000 -> ClassicMedium.DVD
            else -> ClassicMedium.CD
        }
        return Classic2Inspection(serial, region, fields["VER"], fields["VMODE"], medium,
            isoFile?.let { Ps2ClassicsEncEngine.findMatchingConfig(it, serial) })
    }

    fun inspectPortableImage(source: SeekableByteSource): PortableUmdInspection {
        val compressed = source.readBytesAt(0, 4).decodeToString() == "CISO"
        val iso = if (compressed) CsoSeekableSource(source) else source
        val info = IsoInspector().inspect(iso)
        val root = DISC_ROOT_DIR.replace('3', 'P')
        val data = metadata(iso, info, "UMD_DATA.BIN", 65536)?.decodeToString()?.trimEnd('\u0000')
        val sfo = metadata(iso, info, "$root/PARAM.SFO", 1048576)?.let { SfoParser.parse(it) }
        return PortableUmdInspection(data, sfo, metadata(iso, info, "$root/ICON0.PNG", 16777216), compressed)
    }

    fun inspectSbi(sbiFile: File): SbiInspection {
        checkSafePath(sbiFile)
        require(sbiFile.length() in 4..4194304)
        val data = sbiFile.readBytes()
        require(data.copyOf(4).decodeToString() == "SBI\u0000")
        var at = 4
        var count = 0
        while (at < data.size) {
            require(at + 4 <= data.size)
            at += when (data[at+3].toInt()) { 1 -> 14; 2,3 -> 7; else -> error("Invalid subchannel type") }
            require(at <= data.size)
            count++
        }
        return SbiInspection(count)
    }
}
