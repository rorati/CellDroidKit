package dev.celldroid.isokit

import dev.celldroid.core.io.*
import dev.celldroid.core.service.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

data class BinCueMergeResult(val outputBinFile: File, val outputCueFile: File, val tracks: List<CueTrack>, val totalBytes: Long)

internal fun cueText(bin: File, tracks: List<CueTrack>) = buildString {
    checkLeaf(bin.name)
    require(bin.name.none { it == '"' || it.isISOControl() } && tracks.isNotEmpty())
    appendLine("FILE \"${bin.name}\" BINARY")
    fun index(number: String, frames: Long) {
        require(frames >= 0)
        appendLine(String.format(Locale.ROOT, "    INDEX %s %02d:%02d:%02d", number,
            frames / 4500, frames / 75 % 60, frames % 75))
    }
    for (track in tracks) {
        require(track.number in 1..99)
        appendLine("  TRACK ${track.number.toString().padStart(2, '0')} ${track.mode.name.replace('_', '/')}")
        track.index00SectorOffset?.let { index("00", it) }
        index("01", track.index01SectorOffset)
    }
}

internal fun writeImagePair(image: File, cue: File?, tracks: List<CueTrack>, write: (ChunkedOutputSink) -> Unit): Long {
    val text = cue?.let {
        checkSafePath(it)
        require(!it.exists() && it.absoluteFile != image.absoluteFile && it.absoluteFile.parentFile == image.absoluteFile.parentFile)
        cueText(image, tracks)
    }
    val out = newSink(image)
    return out.finishOutput {
        write(out)
        out.close()
        if (cue != null) {
            val side = newSink(cue)
            side.finishOutput { side.write(requireNotNull(text).toByteArray()) }
        }
        out.bytesWritten
    }
}

object MultiTrackBinCueMerger {
    fun merge(cueFile: File, outputBinFile: File, outputCueFile: File,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE): BinCueMergeResult {
        val sheet = BinCueConverter.parseCue(cueFile)
        val files = mutableListOf<File>()
        val tracks = mutableListOf<CueTrack>()
        val stride = sheet.files.flatMap { it.tracks }.map { it.mode.rawSectorBytes }.distinct().single()
        var frames = 0L
        for (part in sheet.files) {
            cancellation.throwIfCancelled()
            require(part.fileType == "BINARY" && part.tracks.isNotEmpty())
            val f = File(cueFile.parentFile, discPath(part.binFileName))
            checkSafePath(f)
            require(f.isFile && f.length() % stride == 0L)
            val n = f.length() / stride
            for (t in part.tracks) {
                require(t.index01SectorOffset in 0 until n && (t.index00SectorOffset ?: 0) in 0..t.index01SectorOffset)
                tracks += t.copy(index01SectorOffset = frames + t.index01SectorOffset,
                    index00SectorOffset = t.index00SectorOffset?.plus(frames))
            }
            frames += n
            files += f
        }
        require(tracks.zipWithNext().all { (a,b) -> a.number < b.number && a.index01SectorOffset < b.index01SectorOffset })
        val total = frames * stride
        val size = writeImagePair(outputBinFile, outputCueFile, tracks) { out ->
            for (file in files) FileByteSource(file).use { src ->
                src.chunks(0, src.size, cancellation) {
                    out.write(it)
                    listener.report(out.bytesWritten, total, file.name)
                }
            }
            require(out.bytesWritten == total)
        }
        return BinCueMergeResult(outputBinFile, outputCueFile, tracks, size)
    }
}
