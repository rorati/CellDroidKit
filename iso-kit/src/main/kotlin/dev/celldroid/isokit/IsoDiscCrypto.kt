package dev.celldroid.isokit

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.DirectBufferPool
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Leitor estrito de chaves externas (16 bytes brutos ou arquivo `.dkey` de 32 dígitos hex).
 * Nenhuma chave proprietária ou banco de chaves é embutido neste módulo.
 */
object IsoKeyParser {
    fun parseHex(rawText: String): ByteArray {
        val cleaned = buildString(32) {
            for (c in rawText.trim().removePrefix("\uFEFF")) {
                when {
                    c.isWhitespace() || c == '-' || c == ':' -> Unit
                    c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' -> append(c)
                    else -> throw IllegalArgumentException("Caractere inválido na chave hexadecimal: '$c'")
                }
            }
        }
        require(cleaned.length == 32) {
            "A chave AES-128 deve conter exatamente 32 dígitos hexadecimais (16 bytes); encontrados ${cleaned.length}"
        }
        val out = ByteArray(16)
        for (i in 0 until 16) {
            out[i] = cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun parseKeyBytes(raw: ByteArray): ByteArray {
        if (raw.size == 16) return raw.copyOf()
        val text = raw.toString(Charsets.UTF_8).trim()
        require(text.isNotEmpty()) { "Arquivo de chave vazio" }
        return parseHex(text)
    }

    fun parseKeyFile(file: File): ByteArray {
        require(file.isFile) { "Arquivo de chave não encontrado: ${file.name}" }
        require(file.length() in 1L..4096L) { "Tamanho de arquivo .dkey inválido: ${file.length()} bytes" }
        return parseKeyBytes(file.readBytes())
    }
}

data class IsoSectorRange(
    val startSector: Long,
    val endSector: Long,
    val encrypted: Boolean,
) {
    val sectorCount: Long get() = (endSector - startSector + 1L).coerceAtLeast(0L)
}

/**
 * Tabela de regiões gravada no Setor 0 das imagens ISO:
 * `0x00`: u32 BE quantidade de regiões em texto claro `N` (`1..31`);
 * `0x08..`: `N` pares `(startSector, endSector)` inclusive em texto claro.
 * Os intervalos intermediários `(end_r + 1 .. start_{r+1} - 1)` são os blocos cifrados em AES-128-CBC.
 */
data class IsoRegionTable(
    val plainRegionCount: Int,
    val ranges: List<IsoSectorRange>,
    val hasValidHeader: Boolean,
) {
    val encryptedRanges: List<IsoSectorRange>
        get() = ranges.filter { it.encrypted && it.endSector >= it.startSector }

    val isEncryptedImage: Boolean
        get() = plainRegionCount >= 2 && encryptedRanges.isNotEmpty()

    fun isSectorEncrypted(lba: Long): Boolean =
        ranges.any { it.encrypted && lba in it.startSector..it.endSector }

    companion object {
        private const val MAX_PLAIN_REGIONS = 31

        fun parse(sector0: ByteArray, totalSectors: Long): IsoRegionTable {
            if (totalSectors <= 0L) {
                return IsoRegionTable(1, emptyList(), hasValidHeader = false)
            }
            if (sector0.size < ISO_SECTOR_SIZE) {
                return plainFallback(totalSectors)
            }
            val bb = ByteBuffer.wrap(sector0).order(ByteOrder.BIG_ENDIAN)
            val plainCount = bb.getInt(0x00)
            val reserved = bb.getInt(0x04)
            if (plainCount !in 1..MAX_PLAIN_REGIONS || reserved != 0) {
                return plainFallback(totalSectors)
            }
            val plainStarts = LongArray(plainCount)
            val plainEnds = LongArray(plainCount)
            var prevEnd = -1L
            for (i in 0 until plainCount) {
                val base = 0x08 + i * 8
                val s = bb.getInt(base).toLong() and 0xFFFFFFFFL
                val e = bb.getInt(base + 4).toLong() and 0xFFFFFFFFL
                if (i == 0 && s != 0L) return plainFallback(totalSectors)
                if (e < s || s <= prevEnd || s >= totalSectors) return plainFallback(totalSectors)
                plainStarts[i] = s
                plainEnds[i] = minOf(e, totalSectors - 1L)
                prevEnd = plainEnds[i]
            }

            val merged = ArrayList<IsoSectorRange>(plainCount * 2)
            for (i in 0 until plainCount) {
                if (i > 0) {
                    val encStart = plainEnds[i - 1] + 1L
                    val encEnd = plainStarts[i] - 1L
                    if (encEnd >= encStart) {
                        merged += IsoSectorRange(encStart, encEnd, encrypted = true)
                    }
                }
                merged += IsoSectorRange(plainStarts[i], plainEnds[i], encrypted = false)
            }
            val lastCovered = plainEnds[plainCount - 1]
            if (lastCovered + 1L < totalSectors) {
                merged += IsoSectorRange(lastCovered + 1L, totalSectors - 1L, encrypted = false)
            }
            return IsoRegionTable(plainCount, merged, hasValidHeader = true)
        }

        fun buildSector0(plainRanges: List<LongRange>): ByteArray {
            require(plainRanges.size in 1..MAX_PLAIN_REGIONS) {
                "Quantidade de regiões em texto claro inválida: ${plainRanges.size}"
            }
            val sector0 = ByteArray(ISO_SECTOR_SIZE)
            val bb = ByteBuffer.wrap(sector0).order(ByteOrder.BIG_ENDIAN)
            bb.putInt(0x00, plainRanges.size)
            bb.putInt(0x04, 0)
            var prevEnd = -1L
            for ((idx, range) in plainRanges.withIndex()) {
                require(range.first >= 0L && range.last >= range.first && range.first > prevEnd) {
                    "Regiões de setor inválidas ou sobrepostas na posição $idx: $range"
                }
                val base = 0x08 + idx * 8
                bb.putInt(base, range.first.toInt())
                bb.putInt(base + 4, range.last.toInt())
                prevEnd = range.last
            }
            return sector0
        }

        private fun plainFallback(totalSectors: Long): IsoRegionTable =
            IsoRegionTable(
                plainRegionCount = 1,
                ranges = if (totalSectors > 0L) listOf(IsoSectorRange(0L, totalSectors - 1L, encrypted = false)) else emptyList(),
                hasValidHeader = false,
            )
    }
}

data class IsoCryptoResult(
    val outputFiles: List<File>,
    val outputLabels: List<String>,
    val totalBytes: Long,
    val processedEncryptedSectors: Long,
    val encrypted: Boolean,
)

/**
 * Criptografa ou descriptografa imagens ISO em streaming usando AES-128-CBC por setor (2048 B,
 * IV = LBA big-endian) com aceleração nativa ARMv8 AES / x86 AES-NI ou fallback C11 portátil.
 */
class IsoDiscCryptor(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val cryptoThreads: Int = 2,
    private val chunkSectors: Int = 1024,
) {
    init {
        require(cryptoThreads >= 1) { "Número de threads inválido: $cryptoThreads" }
        require(chunkSectors >= 1) { "Bloco de setores inválido: $chunkSectors" }
    }

    fun transform(
        source: SeekableByteSource,
        outputSink: ChunkedOutputSink,
        key16: ByteArray,
        encrypt: Boolean,
        plainHeaderEndSector: Long? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): IsoCryptoResult {
        require(key16.size == 16) { "AES-128 requer chave externa de 16 bytes." }
        val totalSize = source.size
        require(totalSize >= ISO_SECTOR_SIZE * 20L && totalSize % ISO_SECTOR_SIZE == 0L) {
            "Tamanho de imagem ISO inválido para cifra por setor: $totalSize bytes"
        }
        val totalSectors = totalSize / ISO_SECTOR_SIZE
        val origSector0 = source.readBytesAt(0L, ISO_SECTOR_SIZE)
        val origTable = IsoRegionTable.parse(origSector0, totalSectors)

        val effectiveTable: IsoRegionTable
        val newSector0: ByteArray
        if (encrypt) {
            if (origTable.isEncryptedImage) {
                throw IllegalStateException("A imagem ISO já está criptografada.")
            }
            val headerEnd = (plainHeaderEndSector ?: defaultPlainHeaderEnd(source, origTable, totalSectors))
                .coerceAtLeast(18L)
            require(headerEnd + 2L <= totalSectors - 1L) {
                "Imagem muito pequena para separar região protegida de dados ($totalSectors setores)."
            }
            val tailStart = totalSectors - 1L
            val plainRanges = listOf(0L..headerEnd, tailStart..tailStart)
            newSector0 = IsoRegionTable.buildSector0(plainRanges)
            effectiveTable = IsoRegionTable.parse(newSector0, totalSectors)
        } else {
            if (!origTable.isEncryptedImage) {
                throw IllegalStateException("A imagem ISO já está descriptografada.")
            }
            newSector0 = IsoRegionTable.buildSector0(listOf(0L until totalSectors))
            effectiveTable = origTable
        }

        val effectiveChunkSectors = if (DirectBufferPool.maxPooledBytes <= 8L * 1024 * 1024) {
            minOf(chunkSectors, 512)
        } else {
            chunkSectors
        }
        val bufferBytes = effectiveChunkSectors * ISO_SECTOR_SIZE
        val direct = DirectBufferPool.acquire(bufferBytes)
        val threadedEngine = engine.withThreads(cryptoThreads)
        var encryptedSectorsProcessed = 0L
        val stage = if (encrypt) TaskStage.SIGNING else TaskStage.UNPACKING
        try {
            outputSink.preallocate(totalSize)
            listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, totalSize, "tabela de setores"))

            for (range in effectiveTable.ranges) {
                var lba = range.startSector
                while (lba <= range.endSector) {
                    cancellation.throwIfCancelled()
                    if (lba == 0L) {
                        outputSink.write(newSector0)
                        lba = 1L
                        continue
                    }
                    val count = minOf(effectiveChunkSectors.toLong(), range.endSector - lba + 1L).toInt()
                    val byteLen = count * ISO_SECTOR_SIZE
                    direct.clear()
                    direct.limit(byteLen)
                    source.readFullyDirectAt(lba * ISO_SECTOR_SIZE, direct, byteLen)
                    direct.flip()
                    if (range.encrypted) {
                        threadedEngine.aes128CbcSectorsDirect(
                            key16 = key16,
                            startLba = lba,
                            buffer = direct,
                            sectorCount = count,
                            encrypt = encrypt,
                            threads = cryptoThreads,
                        )
                        encryptedSectorsProcessed += count.toLong()
                    }
                    outputSink.writeDirect(direct)
                    lba += count.toLong()
                    listener?.onProgress(
                        TaskProgress(
                            stage = stage,
                            bytesProcessed = outputSink.bytesWritten,
                            totalBytes = totalSize,
                            currentItem = if (range.encrypted) "LBA $lba (AES)" else "LBA $lba",
                        ),
                    )
                }
            }

            cancellation.throwIfCancelled()
            check(outputSink.bytesWritten == totalSize) {
                "Tamanho final inconsistente (${outputSink.bytesWritten} != $totalSize)"
            }
            outputSink.close()
            listener?.onProgress(TaskProgress(TaskStage.FINALIZING, totalSize, totalSize))
            return IsoCryptoResult(
                outputFiles = outputSink.writtenFiles,
                outputLabels = outputSink.writtenLabels,
                totalBytes = totalSize,
                processedEncryptedSectors = encryptedSectorsProcessed,
                encrypted = encrypt,
            )
        } catch (t: Throwable) {
            outputSink.deleteAllOutputs()
            throw t
        } finally {
            DirectBufferPool.release(direct)
        }
    }

    private fun defaultPlainHeaderEnd(
        source: SeekableByteSource,
        table: IsoRegionTable,
        totalSectors: Long,
    ): Long {
        val inspection = runCatching { IsoInspector().inspect(source, regionTableOverride = table) }.getOrNull()
        val firstFileLba = inspection?.entries
            ?.asSequence()
            ?.filter { !it.isDirectory && it.size > 0L }
            ?.flatMap { it.extents.asSequence() }
            ?.map { it.startLba }
            ?.minOrNull()
        return if (firstFileLba != null && firstFileLba > 19L && firstFileLba < totalSectors - 2L) {
            firstFileLba - 1L
        } else {
            minOf(31L, totalSectors - 3L)
        }
    }
}
