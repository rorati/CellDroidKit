package dev.celldroid.isokit

import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.DirectBufferPool
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.File
import java.io.FileInputStream
import java.io.IOException

enum class CueTrackMode(
    val rawSectorBytes: Int,
    val dataOffsetInSector: Int,
    val isAudio: Boolean,
    val xaSubHeaderOffset: Int = -1,
) {
    MODE1_2048(2048, 0, false, -1),
    MODE1_2352(2352, 16, false, -1),
    MODE2_2048(2048, 0, false, -1),
    MODE2_2336(2336, 8, false, 0),
    MODE2_2352(2352, 24, false, 16),
    AUDIO(2352, 0, true, -1),
    ;

    companion object {
        fun parse(token: String): CueTrackMode = when (token.trim().uppercase()) {
            "MODE1/2048" -> MODE1_2048
            "MODE1/2352" -> MODE1_2352
            "MODE2/2048" -> MODE2_2048
            "MODE2/2336" -> MODE2_2336
            "MODE2/2352" -> MODE2_2352
            "AUDIO" -> AUDIO
            else -> throw IllegalArgumentException("Modo de trilha CUE não suportado: $token")
        }
    }
}

data class CueTrack(
    val number: Int,
    val mode: CueTrackMode,
    val index01SectorOffset: Long,
    val index00SectorOffset: Long? = null,
)

data class CueFileEntry(
    val binFileName: String,
    val fileType: String,
    val tracks: List<CueTrack>,
)

data class CueSheet(
    val cueFile: File,
    val files: List<CueFileEntry>,
) {
    val primaryDataFileAndTrack: Pair<CueFileEntry, CueTrack>?
        get() {
            for (f in files) {
                val dataTrack = f.tracks.firstOrNull { !it.mode.isAudio }
                if (dataTrack != null) return f to dataTrack
            }
            return null
        }
}

data class BinCueConvertResult(
    val outputFiles: List<File>,
    val outputLabels: List<String>,
    val sourceMode: CueTrackMode,
    val sectorsConverted: Long,
    val totalIsoBytes: Long,
    val skippedAudioTracks: Int,
    val xaForm2Sectors: Long = 0L,
    val warnings: List<String> = emptyList(),
)

/**
 * Parser `.cue` e conversor streaming `.bin`/`.cue` -> `.iso` (2048 bytes/setor).
 */
object BinCueConverter {
    private const val IO_CHUNK_SECTORS = 512 // 1 MiB em setores ISO
    private const val XA_SUBMODE_FORM2_MASK = 0x20

    private val FILE_LINE = Regex("^FILE\\s+\"([^\"]+)\"\\s+(\\S+).*$", RegexOption.IGNORE_CASE)
    private val FILE_LINE_UNQUOTED = Regex("^FILE\\s+(\\S+)\\s+(\\S+).*$", RegexOption.IGNORE_CASE)
    private val TRACK_LINE = Regex("^TRACK\\s+(\\d+)\\s+(\\S+)$", RegexOption.IGNORE_CASE)
    private val INDEX_LINE = Regex("^INDEX\\s+(\\d+)\\s+(\\d+):(\\d+):(\\d+)$", RegexOption.IGNORE_CASE)

    fun parseCue(cueFile: File): CueSheet {
        if (!cueFile.isFile) throw IOException("Arquivo .cue não encontrado: ${cueFile.name}")
        return parseCueText(cueFile.readText(Charsets.UTF_8), cueFile)
    }

    fun parseCueText(text: String, cueFile: File = File("disc.cue")): CueSheet {
        val cleanText = text.removePrefix("\uFEFF")
        val fileEntries = ArrayList<CueFileEntry>()
        var currentFileName: String? = null
        var currentFileType = "BINARY"
        val currentTracks = ArrayList<CueTrack>()
        var currentTrackNum: Int? = null
        var currentTrackMode: CueTrackMode? = null
        var currentIndex00: Long? = null
        var currentIndex01: Long? = null

        fun flushTrack() {
            val num = currentTrackNum ?: return
            val mode = currentTrackMode ?: return
            val effectiveIndex01 = currentIndex01 ?: currentIndex00 ?: 0L
            currentTracks += CueTrack(
                number = num,
                mode = mode,
                index01SectorOffset = effectiveIndex01,
                index00SectorOffset = currentIndex00,
            )
            currentTrackNum = null
            currentTrackMode = null
            currentIndex00 = null
            currentIndex01 = null
        }

        fun flushFile() {
            flushTrack()
            val fname = currentFileName ?: return
            fileEntries += CueFileEntry(fname, currentFileType, currentTracks.toList())
            currentFileName = null
            currentTracks.clear()
        }

        for (raw in cleanText.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("REM", ignoreCase = true)) continue

            val fm = FILE_LINE.matchEntire(line) ?: FILE_LINE_UNQUOTED.matchEntire(line)
            if (fm != null) {
                flushFile()
                currentFileName = sanitizeFileReference(fm.groupValues[1])
                currentFileType = fm.groupValues[2].uppercase()
                continue
            }

            val tm = TRACK_LINE.matchEntire(line)
            if (tm != null) {
                flushTrack()
                currentTrackNum = tm.groupValues[1].toInt()
                currentTrackMode = CueTrackMode.parse(tm.groupValues[2])
                currentIndex00 = null
                currentIndex01 = null
                continue
            }

            val im = INDEX_LINE.matchEntire(line)
            if (im != null) {
                val idx = im.groupValues[1].toInt()
                val min = im.groupValues[2].toLong()
                val sec = im.groupValues[3].toLong()
                val frm = im.groupValues[4].toLong()
                require(sec in 0L..59L && frm in 0L..74L) {
                    "Tempo MSF inválido em ${cueFile.name}: $line"
                }
                val lba = (min * 60L + sec) * 75L + frm
                when (idx) {
                    0 -> currentIndex00 = lba
                    1 -> currentIndex01 = lba
                }
            }
        }
        flushFile()

        require(fileEntries.isNotEmpty()) { "Nenhuma entrada FILE encontrada em ${cueFile.name}" }
        return CueSheet(cueFile, fileEntries)
    }

    fun convertToFile(
        cueFile: File,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): BinCueConvertResult = convertToSink(
        cueFile = cueFile,
        sinkFactory = {
            if (splitFat32) {
                IsoSplitOutputSink(outputFile, maxPartBytes)
            } else {
                SingleFileOutputSink(outputFile)
            }
        },
        listener = listener,
        cancellation = cancellation,
    )

    fun convertToSink(
        cueFile: File,
        outputSink: ChunkedOutputSink,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): BinCueConvertResult {
        var delegated = false
        try {
            return convertToSink(
                cueFile = cueFile,
                sinkFactory = {
                    delegated = true
                    outputSink
                },
                listener = listener,
                cancellation = cancellation,
            )
        } catch (t: Throwable) {
            if (!delegated) {
                runCatching { outputSink.deleteAllOutputs() }
            }
            throw t
        }
    }

    fun convertToSink(
        cueFile: File,
        sinkFactory: () -> ChunkedOutputSink,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): BinCueConvertResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, 0L, cueFile.name))
        cancellation.throwIfCancelled()
        val sheet = parseCue(cueFile)
        val (fileEntry, dataTrack) = sheet.primaryDataFileAndTrack
            ?: throw IllegalArgumentException("Nenhuma trilha de dados encontrada em ${cueFile.name}")
        val skippedAudio = sheet.files.sumOf { f -> f.tracks.count { it.mode.isAudio } }

        val baseDir = cueFile.absoluteFile.parentFile?.canonicalFile
            ?: throw IOException("Pasta base inválida para ${cueFile.name}")
        val binFile = File(baseDir, fileEntry.binFileName).canonicalFile
        if (!binFile.path.startsWith(baseDir.path + File.separator) || !binFile.isFile) {
            throw IOException("Arquivo .bin não encontrado ou inválido: ${fileEntry.binFileName}")
        }

        val rawSector = dataTrack.mode.rawSectorBytes
        val dataOffset = dataTrack.mode.dataOffsetInSector
        val xaSubHeaderOffset = dataTrack.mode.xaSubHeaderOffset
        val startByte = dataTrack.index01SectorOffset * rawSector.toLong()
        val binLen = binFile.length()
        require(startByte < binLen) { "INDEX 01 fora dos limites de ${binFile.name}" }

        // Encerra a trilha de dados no INDEX 00 (início do pregap) ou INDEX 01 da próxima trilha no mesmo arquivo.
        val dataTrackIdx = fileEntry.tracks.indexOf(dataTrack)
        val nextTrack = if (dataTrackIdx >= 0) {
            fileEntry.tracks.drop(dataTrackIdx + 1).firstOrNull()
        } else {
            fileEntry.tracks.firstOrNull { it.number > dataTrack.number }
        }
        val nextTrackBoundarySector = nextTrack?.let { it.index00SectorOffset ?: it.index01SectorOffset }
        val trackBytes = if (nextTrackBoundarySector != null) {
            require(nextTrackBoundarySector > dataTrack.index01SectorOffset) {
                "Limites de índice inválidos após a trilha ${dataTrack.number} em ${cueFile.name}"
            }
            val plannedBytes = (nextTrackBoundarySector - dataTrack.index01SectorOffset) * rawSector.toLong()
            require(startByte + plannedBytes <= binLen) {
                "Arquivo .bin truncado para os índices declarados em ${cueFile.name}"
            }
            plannedBytes
        } else {
            (binLen - startByte).coerceAtLeast(0L)
        }

        val sectorCount = trackBytes / rawSector.toLong()
        require(sectorCount > 0L) { "Trilha de dados vazia em ${binFile.name}" }
        val totalIsoBytes = sectorCount * ISO_SECTOR_SIZE

        var outputSink: ChunkedOutputSink? = null
        val outBuf = DirectBufferPool.acquire(IO_CHUNK_SECTORS * ISO_SECTOR_SIZE)
        val inBuf = ByteArray(IO_CHUNK_SECTORS * rawSector)
        var convertedSectors = 0L
        var xaForm2Sectors = 0L
        try {
            FileInputStream(binFile).use { fis ->
                if (startByte > 0L) {
                    var skipped = 0L
                    while (skipped < startByte) {
                        val s = fis.skip(startByte - skipped)
                        if (s <= 0L) throw IOException("Não foi possível posicionar na trilha de dados")
                        skipped += s
                    }
                }

                val sink = sinkFactory().also { outputSink = it }
                sink.preallocate(totalIsoBytes)

                while (convertedSectors < sectorCount) {
                    cancellation.throwIfCancelled()
                    val sectorsThisBatch = minOf(IO_CHUNK_SECTORS.toLong(), sectorCount - convertedSectors).toInt()
                    val wantRaw = sectorsThisBatch * rawSector
                    var readTotal = 0
                    while (readTotal < wantRaw) {
                        val r = fis.read(inBuf, readTotal, wantRaw - readTotal)
                        if (r <= 0) break
                        readTotal += r
                    }
                    val actualSectors = readTotal / rawSector
                    if (actualSectors <= 0) break

                    if (xaSubHeaderOffset >= 0) {
                        for (s in 0 until actualSectors) {
                            val submode = inBuf[s * rawSector + xaSubHeaderOffset + 2].toInt() and 0xFF
                            if ((submode and XA_SUBMODE_FORM2_MASK) != 0) {
                                xaForm2Sectors++
                            }
                        }
                    }

                    if (rawSector == ISO_SECTOR_SIZE && dataOffset == 0) {
                        outBuf.clear()
                        outBuf.put(inBuf, 0, actualSectors * ISO_SECTOR_SIZE)
                        outBuf.flip()
                        sink.writeDirect(outBuf)
                    } else {
                        outBuf.clear()
                        for (s in 0 until actualSectors) {
                            outBuf.put(inBuf, s * rawSector + dataOffset, ISO_SECTOR_SIZE)
                        }
                        outBuf.flip()
                        sink.writeDirect(outBuf)
                    }
                    convertedSectors += actualSectors.toLong()
                    listener?.onProgress(
                        TaskProgress(
                            stage = TaskStage.UNPACKING,
                            bytesProcessed = convertedSectors * ISO_SECTOR_SIZE,
                            totalBytes = totalIsoBytes,
                            currentItem = binFile.name,
                        ),
                    )
                }
                if (convertedSectors != sectorCount) {
                    throw IOException("Leitura incompleta de ${binFile.name} ($convertedSectors/$sectorCount setores)")
                }
                sink.close()
                val warnings = if (xaForm2Sectors > 0L) {
                    listOf(
                        "Detectados $xaForm2Sectors setor(es) CD-ROM XA Form 2: dados multimídia Form 2 (2324 bytes/setor) excedem setores ISO de 2048 bytes.",
                    )
                } else {
                    emptyList()
                }
                listener?.onProgress(TaskProgress(TaskStage.FINALIZING, totalIsoBytes, totalIsoBytes, binFile.name))
                return BinCueConvertResult(
                    outputFiles = sink.writtenFiles,
                    outputLabels = sink.writtenLabels,
                    sourceMode = dataTrack.mode,
                    sectorsConverted = convertedSectors,
                    totalIsoBytes = sink.bytesWritten,
                    skippedAudioTracks = skippedAudio,
                    xaForm2Sectors = xaForm2Sectors,
                    warnings = warnings,
                )
            }
        } catch (t: Throwable) {
            runCatching { outputSink?.deleteAllOutputs() }
            throw t
        } finally {
            DirectBufferPool.release(outBuf)
        }
    }

    private fun sanitizeFileReference(raw: String): String {
        val clean = raw.replace('\\', '/').trim()
        require(clean.isNotEmpty() && '\u0000' !in clean) { "Referência de arquivo inválida no .cue: $raw" }
        val leaf = clean.substringAfterLast('/')
        require(leaf.isNotEmpty() && leaf != "." && leaf != "..") { "Nome de arquivo .bin inválido no .cue: $raw" }
        return clean.trimStart('/').also {
            require(!it.split('/').any { seg -> seg == ".." }) { "Caminho .cue inseguro: $raw" }
        }
    }
}
