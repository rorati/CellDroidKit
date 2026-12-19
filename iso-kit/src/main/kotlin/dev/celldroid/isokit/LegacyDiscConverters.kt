package dev.celldroid.isokit

import dev.celldroid.core.io.*
import dev.celldroid.core.service.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.DataInputStream
import java.io.IOException

data class LegacyConvertResult(val outputFiles: List<File>, val totalBytes: Long)
data class PpfPatchResult(val version: Int, val recordCount: Int, val totalBytes: Long)

object EcmDecoder {
    private val crc = IntArray(256) { seed ->
        var v = seed
        repeat(8) { v = (v ushr 1) xor if (v and 1 != 0) 0xd8018001.toInt() else 0 }
        v
    }
    private val forward = IntArray(256) { (it shl 1) xor if (it >= 128) 0x11d else 0 }
    private val reverse = IntArray(256).apply { for (i in indices) this[i xor forward[i]] = i }

    private fun edc(data: ByteArray, start: Int, end: Int, seed: Int = 0): Int {
        var v = seed
        for (i in start until end) v = (v ushr 8) xor crc[(v xor data[i].toInt()) and 255]
        return v
    }

    private fun parity(s: ByteArray, columns: Int, rows: Int, step: Int, delta: Int, dest: Int) {
        for (column in 0 until columns) {
            var index = (column / 2) * step + column % 2
            var a = 0
            var b = 0
            repeat(rows) {
                val symbol = s[12 + index].toInt() and 255
                index = (index + delta) % (rows * columns)
                a = forward[a xor symbol]
                b = b xor symbol
            }
            a = reverse[forward[a] xor b]
            s[dest + column] = a.toByte()
            s[dest + columns + column] = (a xor b).toByte()
        }
    }

    internal fun reconstruct(type: Int, input: DataInputStream): ByteArray {
        val sector = ByteArray(2352)
        if (type == 1) {
            sector.fill(-1, 1, 11)
            input.readFully(sector, 12, 3)
            sector[15] = 1
            input.readFully(sector, 16, 2048)
            sector.little().putInt(2064, edc(sector, 0, 2064))
        } else {
            // Mode 2 records omit sync and MSF. Those bytes come from literal runs.
            val end = if (type == 2) 2072 else 2348
            input.readFully(sector, 20, end - 20)
            sector.copyInto(sector, 16, 20, 24)
            sector.little().putInt(end, edc(sector, 16, end))
        }
        if (type != 3) {
            parity(sector, 86, 24, 2, 86, 2076)
            parity(sector, 52, 43, 86, 88, 2248)
        }
        return if (type == 1) sector else sector.copyOfRange(16, 2352)
    }

    fun decode(ecmFile: File, outputBinFile: File, listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE): LegacyConvertResult {
        checkSafePath(ecmFile)
        val out = newSink(outputBinFile)
        return out.finishOutput {
            DataInputStream(ecmFile.inputStream().buffered()).use { input ->
                require(input.readInt() == 0x45434d00)
                var checksum = 0
                while (true) {
                    var b = input.readUnsignedByte()
                    val type = b and 3
                    var count = ((b ushr 2) and 31).toLong()
                    var shift = 5
                    while (b >= 128) {
                        require(shift < 32)
                        b = input.readUnsignedByte()
                        count = count or ((b and 127).toLong() shl shift)
                        shift += 7
                    }
                    if (count == 0xffffffffL) break
                    require(count < 0xffffffffL)
                    count++
                    while (count > 0) {
                        cancellation.throwIfCancelled()
                        val chunk = if (type == 0) ByteArray(minOf(count, 65536L).toInt()).also { input.readFully(it) }
                            else reconstruct(type, input)
                        count -= if (type == 0) chunk.size else 1
                        checksum = edc(chunk, 0, chunk.size, checksum)
                        out.write(chunk)
                        if (count % 128 == 0L) listener.report(out.bytesWritten, 0, "ECM")
                    }
                }
                require(Integer.reverseBytes(input.readInt()) == checksum && input.read() == -1) { "ECM checksum mismatch" }
            }
            LegacyConvertResult(listOf(outputBinFile), out.bytesWritten)
        }
    }
}

object M3uPlaylistTools {
    private fun validate(s: String): String {
        checkLeaf(s)
        require(s == s.trim() && !s.startsWith('#') && s.none(Char::isISOControl))
        return s
    }
    fun parse(m3uFile: File): List<String> {
        checkSafePath(m3uFile)
        require(m3uFile.length() <= 4194304)
        return m3uFile.readText().removePrefix("\ufeff").lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith('#') }.map(::validate).toList()
    }
    fun write(m3uFile: File, entries: List<String>, overwrite: Boolean = false) {
        require(!overwrite || !m3uFile.exists()) { "Existing playlists are immutable" }
        val bytes = entries.joinToString("\n", postfix = "\n", transform = ::validate).toByteArray()
        require(bytes.size <= 4194304)
        val out = newSink(m3uFile)
        out.finishOutput { out.write(bytes) }
    }
}

object PpfPatcher {
    fun applyPatch(source: SeekableByteSource, ppfFile: File, sink: ChunkedOutputSink,
        ignoreValidationBlock: Boolean = false, listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE) = sink.finishOutput {
        checkSafePath(ppfFile)
        FileByteSource(ppfFile).use { patch ->
            val header = patch.readBytesAt(0, 56)
            val version = when (String(header, 0, 5, Charsets.US_ASCII)) {
                "PPF10" -> 1
                "PPF20" -> 2
                "PPF30" -> 3
                else -> error("Unknown patch version")
            }
            var pos = 56L
            fun take(n: Int) = patch.readBytesAt(pos, n).also { pos += n }
            var undo = false
            var validation = version == 2
            var address = 0x9320L
            if (version == 2) require(take(4).little().uint(0) == source.size)
            if (version == 3) {
                val flags = take(4)
                require(flags.take(3).all { it.toInt() in 0..1 })
                if (flags[0].toInt() == 1) address = 0x80a0
                validation = flags[1].toInt() == 1
                undo = flags[2].toInt() == 1
            }
            if (validation) {
                val expected = take(1024)
                require(ignoreValidationBlock || expected.contentEquals(source.readBytesAt(address, 1024)))
            }
            source.chunks(0, source.size, cancellation) {
                sink.write(it)
                listener.report(sink.bytesWritten, source.size, "PPF")
            }
            var records = 0
            while (pos < patch.size) {
                cancellation.throwIfCancelled()
                if (patch.size - pos >= 18 && patch.readBytesAt(pos, 18).decodeToString() == "@BEGIN_FILE_ID.DIZ") break
                val start = if (version == 3) take(8).little().getLong(0) else take(4).little().uint(0)
                val length = take(1)[0].toInt() and 255
                require(length > 0 && start in 0..source.size - length)
                sink.seekAndPatch(start, take(length))
                if (undo) take(length)
                records++
            }
            PpfPatchResult(version, records, sink.bytesWritten)
        }
    }
}

private data class TrackSpan(val track: CueTrack, val start: Long, val sectors: Long, val stride: Int)

private fun convertSpans(file: File, spans: List<TrackSpan>, image: File, cue: File?,
    listener: TaskProgressListener?, cancellation: CancellationToken): LegacyConvertResult {
    checkSafePath(file)
    val selected = if (cue == null) listOf(spans.first { !it.track.mode.isAudio }) else spans
    val total = selected.sumOf { it.sectors * if (cue == null) 2048 else it.track.mode.rawSectorBytes }
    val bytes = writeImagePair(image, cue, selected.map { it.track }) { out ->
        FileByteSource(file).use { src ->
            for ((track, start, sectors, stride) in selected) {
                val mode = track.mode
                require(sectors > 0 && stride >= mode.rawSectorBytes && start in 0..src.size - sectors * stride)
                val skip = if (cue == null) mode.dataOffsetInSector else 0
                val length = if (cue == null) 2048 else mode.rawSectorBytes
                var index = if (cue == null) track.index01SectorOffset - (track.index00SectorOffset ?: track.index01SectorOffset) else 0
                require(index in 0 until sectors)
                while (index < sectors) {
                    cancellation.throwIfCancelled()
                    val n = minOf(128L, sectors - index).toInt()
                    val chunk = src.readBytesAt(start + index * stride, n * stride)
                    if (stride == length) out.write(chunk) else repeat(n) { i ->
                        if (cue == null && mode.xaSubHeaderOffset >= 0)
                            require(chunk[i * stride + mode.xaSubHeaderOffset + 2].toInt() and 32 == 0) { "XA Form 2 requires raw output" }
                        out.write(chunk, i * stride + skip, length)
                    }
                    index += n
                    listener.report(out.bytesWritten, total, file.name)
                }
            }
        }
    }
    return LegacyConvertResult(listOfNotNull(image, cue), bytes)
}

object CloneCdConverter {
    internal fun sheet(file: File): CueSheet {
        checkSafePath(file)
        require(file.length() in 1..4194304)
        val sections = linkedMapOf<String, MutableMap<String, String>>()
        var current = mutableMapOf<String, String>()
        file.forEachLine { raw ->
            val line = raw.trim().uppercase()
            if (line.startsWith('[') && line.endsWith(']')) {
                current = sections.getOrPut(line.drop(1).dropLast(1)) { mutableMapOf() }
            } else if ('=' in line) current[line.substringBefore('=').trim()] = line.substringAfter('=').trim()
        }
        require(sections["DISC"]?.get("DATATRACKSSCRAMBLED") != "1")
        fun String.number() = if (startsWith("0X")) drop(2).toInt(16) else toInt()
        val entries = sections.filterKeys { it.startsWith("ENTRY ") }.values.associateBy { it["POINT"]?.number() }
        val tracks = sections.filterKeys { it.startsWith("TRACK ") }.map { (k, v) ->
            val num = k.substringAfter(' ').toInt()
            val mode = when (v["MODE"]) {
                "0" -> CueTrackMode.AUDIO
                "1" -> CueTrackMode.MODE1_2352
                "2" -> CueTrackMode.MODE2_2352
                else -> error("Unknown track mode")
            }
            val at = requireNotNull(v["INDEX 1"] ?: entries[num]?.get("PLBA")).toLong()
            CueTrack(num, mode, at, v["INDEX 0"]?.toLong()?.takeIf { it >= 0 })
        }.sortedBy { it.number }
        require(tracks.isNotEmpty())
        val img = requireNotNull(sibling(file, file.nameWithoutExtension + ".img"))
        require(img.length() % 2352 == 0L)
        return CueSheet(file, listOf(CueFileEntry(img.name, "BINARY", tracks)))
    }

    private fun convert(file: File, image: File, cue: File?, listener: TaskProgressListener?, token: CancellationToken): LegacyConvertResult {
        val entry = sheet(file).files.single()
        val img = File(file.parentFile, entry.binFileName)
        val spans = entry.tracks.mapIndexed { i, track ->
            val start = track.index00SectorOffset ?: track.index01SectorOffset
            val next = entry.tracks.getOrNull(i + 1)
            val end = next?.index00SectorOffset ?: next?.index01SectorOffset ?: (img.length() / 2352)
            require((i != 0 || start == 0L) && track.index01SectorOffset in start until end && end <= img.length() / 2352)
            TrackSpan(track, start * 2352, end - start, 2352)
        }
        return convertSpans(img, spans, image, cue, listener, token)
    }
    fun convertToBinCue(ccdFile: File, outputBinFile: File, outputCueFile: File,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE) =
        convert(ccdFile, outputBinFile, outputCueFile, listener, cancellation)
    fun convertToIso(ccdFile: File, outputIsoFile: File, listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE) = convert(ccdFile, outputIsoFile, null, listener, cancellation)
}

object MdfMdsConverter {
    fun convertToIsoOrBinCue(mdsFile: File, outputImageFile: File, outputCueFile: File? = null,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE): LegacyConvertResult {
        checkSafePath(mdsFile)
        val mdf = requireNotNull(sibling(mdsFile, mdsFile.nameWithoutExtension + ".mdf"))
        val spans = mutableListOf<TrackSpan>()
        var frames = 0L
        FileByteSource(mdsFile).use { src ->
            val h = src.readBytesAt(0, 88).little()
            require(String(h.array(), 0, 16, Charsets.US_ASCII) == "MEDIA DESCRIPTOR" && h[16].toInt() in 1..2)
            val dvd = h.getShort(18).toInt() and 0x10 != 0
            val sessions = h.getShort(20).toInt() and 65535
            require(sessions in 1..99)
            repeat(sessions) { i ->
                val session = src.readBytesAt(h.uint(80) + i * 24, 24).little()
                for (j in 0 until (session[10].toInt() and 255)) {
                    cancellation.throwIfCancelled()
                    val t = src.readBytesAt(session.uint(20) + j * 80, 80).little()
                    val num = t[4].toInt() and 255
                    if (num !in 1..99) continue
                    val stride = t.getShort(16).toInt() and 65535
                    val raw = stride - if (t[1].toInt() == 8) 96 else 0
                    val code = t[0].toInt() and 255
                    val mode = when {
                        raw == 2048 -> CueTrackMode.MODE1_2048
                        raw == 2336 -> CueTrackMode.MODE2_2336
                        raw != 2352 -> error("Unsupported sector size")
                        code == 0xa9 -> CueTrackMode.AUDIO
                        code == 0xaa -> CueTrackMode.MODE1_2352
                        code in 0xab..0xad -> CueTrackMode.MODE2_2352
                        else -> error("Unsupported track format")
                    }
                    val extra = t.uint(12)
                    val count = if (dvd) extra else src.readBytesAt(extra, 8).little().uint(4)
                    require(count > 0 && t.uint(48) <= 1)
                    spans += TrackSpan(CueTrack(num, mode, frames), t.getLong(40), count, stride)
                    frames += count
                }
            }
        }
        require(spans.isNotEmpty())
        return convertSpans(mdf, spans, outputImageFile, outputCueFile, listener, cancellation)
    }
}

class UnsupportedDiscPayloadException : IOException("Encrypted or unsupported disc payload requires external decoding")

object PbpExtractor {
    fun extractDiscImage(pbpFile: File, outputBinFile: File, outputCueFile: File,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE): LegacyConvertResult {
        checkSafePath(pbpFile)
        FileByteSource(pbpFile).use { src ->
            val h = src.readBytesAt(0, 40).little()
            require(h.getInt(0) == 0x50425000)
            var base = h.uint(36)
            require(base >= 40)
            if (src.readBytesAt(base, 10).decodeToString() == "PSTITLEIMG") {
                val offset = src.readBytesAt(base + 0x200, 4).little().uint(0)
                if (offset == 0L || offset > src.size - base - 8) throw UnsupportedDiscPayloadException()
                base += offset
            }
            if (src.readBytesAt(base, 8).decodeToString() != "PSISOIMG") throw UnsupportedDiscPayloadException()
            val blockSize = 2352 * 16
            val data = base + 0x100000
            val bytes = writeImagePair(outputBinFile, outputCueFile, listOf(CueTrack(1, CueTrackMode.MODE2_2352, 0))) { out ->
                var pos = base + 0x4000
                while (pos + 32 <= data) {
                    cancellation.throwIfCancelled()
                    val record = src.readBytesAt(pos, 32).little()
                    val n = record.getShort(4).toInt() and 65535
                    if (n == 0) break
                    val start = data + record.uint(0)
                    if (n > blockSize || start > src.size - n) throw UnsupportedDiscPayloadException()
                    val packed = src.readBytesAt(start, n)
                    val plain = if (n == blockSize) packed else runCatching { inflateBlock(packed, blockSize, false) }
                        .recoverCatching { inflateBlock(packed, blockSize, true) }.getOrElse { throw UnsupportedDiscPayloadException() }
                    out.write(plain)
                    pos += 32
                    listener.report(start + n, src.size, "PBP")
                }
                if (out.bytesWritten == 0L) throw UnsupportedDiscPayloadException()
            }
            return LegacyConvertResult(listOf(outputBinFile, outputCueFile), bytes)
        }
    }
}
