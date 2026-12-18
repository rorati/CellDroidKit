package dev.celldroid.core.self

import dev.celldroid.core.io.ByteArrayByteSource
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.io.validSlice
import dev.celldroid.core.io.withTemporaryOutput
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Extrai binários ELF64 a partir de arquivos `FSELF` ou `SELF` não criptografados,
 * com suporte a seções comprimidas em `zlib` e caminho rápido para ELF contínuo.
 */
object FselfExtractor {
    private const val MAX_HEADER_PREFETCH = 4 * 1024 * 1024L
    private const val MAX_RECONSTRUCTED_ELF_BYTES = 512L * 1024L * 1024L
    private const val MAX_MEMORY_INPUT_BYTES = 64L * 1024L * 1024L
    private const val COPY_CHUNK_BYTES = 64 * 1024

    fun extract(selfBytes: ByteArray): Pair<ByteArray, FselfExtractResult> {
        require(selfBytes.size.toLong() <= MAX_MEMORY_INPUT_BYTES) {
            "Use extractFile ou extractFromSource para binários acima de 64 MB"
        }
        val tmp = File.createTempFile("fself_extract_", ".elf")
        return try {
            val result = ByteArrayByteSource(selfBytes).use { src ->
                extractFromSource(src, tmp)
            }
            tmp.readBytes() to result
        } finally {
            tmp.delete()
        }
    }

    fun extractFile(inputFile: File, outputFile: File): FselfExtractResult {
        require(inputFile.isFile) { "Arquivo não encontrado: ${inputFile.name}" }
        return FileByteSource(inputFile).use { src ->
            extractFromSource(src, outputFile)
        }
    }

    fun extractFromSource(source: SeekableByteSource, outputFile: File): FselfExtractResult {
        val totalSize = source.size
        if (totalSize < 0x68L) {
            throw SelfFormatException("Arquivo muito curto para conter cabeçalho SELF/FSELF ($totalSize bytes)")
        }
        val initialSize = minOf(totalSize, SelfInspector.DEFAULT_PREFIX_BYTES.toLong()).toInt()
        val initialBytes = source.readBytesAt(0L, initialSize)
        val initialBb = ByteBuffer.wrap(initialBytes).order(ByteOrder.BIG_ENDIAN)
        if (initialBb.getInt(0) != FselfBuilder.SCE_MAGIC) {
            throw SelfFormatException("Assinatura SCE\\0 ausente; não é um arquivo FSELF/SELF válido")
        }

        val flags = initialBb.getShort(0x08).toInt() and 0xFFFF
        val headerLen = initialBb.getLong(0x10)
        val elfFilesize = initialBb.getLong(0x18)
        val elfHeaderOffset = initialBb.getLong(0x30)
        val phdrOffset = initialBb.getLong(0x38)
        val shdrOffset = initialBb.getLong(0x40)
        val sectionInfoOffset = initialBb.getLong(0x48)

        if (headerLen !in 0x68L..totalSize || elfFilesize < 0) {
            throw SelfFormatException("Tamanho inválido no cabeçalho do binário")
        }
        val neededHeader = maxOf(
            initialSize.toLong(),
            minOf(totalSize, headerLen.coerceIn(0L, MAX_HEADER_PREFETCH)),
        ).toInt()
        val headerBytes = if (neededHeader <= initialBytes.size) {
            initialBytes
        } else {
            source.readBytesAt(0L, neededHeader)
        }
        val bb = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)

        if (elfHeaderOffset < 0x20L || !validSlice(elfHeaderOffset, FselfBuilder.ELF64_EHDR_SIZE.toLong(), totalSize)) {
            throw SelfFormatException("Deslocamento do cabeçalho ELF64 inválido: 0x${elfHeaderOffset.toString(16)}")
        }
        val ehdr = source.readBytesAt(elfHeaderOffset, FselfBuilder.ELF64_EHDR_SIZE)
        val ehdrBb = ByteBuffer.wrap(ehdr).order(ByteOrder.BIG_ENDIAN)
        if (ehdrBb.getInt(0) != FselfBuilder.ELF_MAGIC ||
            (ehdr[4].toInt() and 0xFF) != 2 ||
            (ehdr[5].toInt() and 0xFF) != 2
        ) {
            throw SelfFormatException("Cabeçalho ELF64 Big-Endian interno inválido")
        }

        val ePhoff = ehdrBb.getLong(0x20)
        val eShoff = ehdrBb.getLong(0x28)
        val ePhentsize = ehdrBb.getShort(0x36).toInt() and 0xFFFF
        val phnum = ehdrBb.getShort(0x38).toInt() and 0xFFFF
        val eShentsize = ehdrBb.getShort(0x3A).toInt() and 0xFFFF
        val shnum = ehdrBb.getShort(0x3C).toInt() and 0xFFFF

        val sections = readSections(source, bb, headerBytes.size, sectionInfoOffset, phnum)
        val isFselfFlag = (flags and FselfBuilder.FSELF_FLAG) != 0
        if (sections.any { it.encrypted } || (!isFselfFlag && sections.isEmpty())) {
            throw SelfFormatException("Binário SELF criptografado; apenas FSELF ou SELF descriptografado é suportado.")
        }

        return withTemporaryOutput(outputFile) { tmp ->
            extractToFile(
                source = source,
                totalSize = totalSize,
                isFselfFlag = isFselfFlag,
                headerLen = headerLen,
                elfFilesize = elfFilesize,
                ehdr = ehdr,
                ePhoff = ePhoff,
                eShoff = eShoff,
                ePhentsize = ePhentsize,
                phnum = phnum,
                eShentsize = eShentsize,
                shnum = shnum,
                phdrOffset = phdrOffset,
                shdrOffset = shdrOffset,
                sections = sections,
                outFile = tmp,
            )
        }
    }

    fun extractSection(compressedBytes: ByteArray, expectedDecompressedSize: Int? = null): ByteArray {
        val inflater = Inflater(false)
        return try {
            inflater.setInput(compressedBytes)
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val n = try {
                    inflater.inflate(chunk)
                } catch (e: DataFormatException) {
                    throw SelfFormatException("Falha ao descomprimir seção zlib: ${e.message}")
                }
                if (n > 0) {
                    val limit = expectedDecompressedSize?.toLong() ?: MAX_RECONSTRUCTED_ELF_BYTES
                    if (!validSlice(out.size().toLong(), n.toLong(), limit)) {
                        throw SelfFormatException("Seção descomprimida excedeu o tamanho esperado")
                    }
                    out.write(chunk, 0, n)
                } else if (!inflater.finished()) {
                    if (inflater.needsInput()) {
                        throw SelfFormatException("Fluxo zlib truncado na seção do binário")
                    }
                    if (inflater.needsDictionary()) {
                        throw SelfFormatException("Fluxo zlib exige dicionário não suportado")
                    }
                    throw SelfFormatException("Descompressão zlib sem progresso")
                }
            }
            val result = out.toByteArray()
            if (expectedDecompressedSize != null && result.size != expectedDecompressedSize) {
                throw SelfFormatException("Tamanho descomprimido divergente: esperado $expectedDecompressedSize, obtido ${result.size}")
            }
            result
        } finally {
            inflater.end()
        }
    }

    private fun readSections(
        source: SeekableByteSource,
        headerBb: ByteBuffer,
        headerBytesLen: Int,
        sectionInfoOffset: Long,
        phnum: Int,
    ): List<SelfSectionInfo> {
        if (phnum == 0) return emptyList()
        val byteLen = phnum.toLong() * FselfBuilder.SECTION_INFO_SIZE
        if (phnum > 256 || sectionInfoOffset <= 0L || !validSlice(sectionInfoOffset, byteLen, source.size)) {
            throw SelfFormatException("Tabela de seções inválida")
        }
        val end = sectionInfoOffset + byteLen
        val secBb = if (end <= headerBytesLen.toLong()) {
            headerBb.duplicate().apply { position(sectionInfoOffset.toInt()) }
        } else {
            val raw = source.readBytesAt(sectionInfoOffset, byteLen.toInt())
            ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        }
        val baseOffset = if (end <= headerBytesLen.toLong()) sectionInfoOffset.toInt() else 0
        val out = ArrayList<SelfSectionInfo>(phnum)
        for (i in 0 until phnum) {
            val base = baseOffset + i * FselfBuilder.SECTION_INFO_SIZE
            if (!validSlice(secBb.getLong(base), secBb.getLong(base + 8), source.size)) {
                throw SelfFormatException("Seção fora dos limites do arquivo")
            }
            out += SelfSectionInfo(
                index = i,
                offset = secBb.getLong(base),
                size = secBb.getLong(base + 0x08),
                compressed = secBb.getInt(base + 0x10) == 2,
                encrypted = secBb.getInt(base + 0x1C) == 1,
            )
        }
        return out
    }

    private fun extractToFile(
        source: SeekableByteSource,
        totalSize: Long,
        isFselfFlag: Boolean,
        headerLen: Long,
        elfFilesize: Long,
        ehdr: ByteArray,
        ePhoff: Long,
        eShoff: Long,
        ePhentsize: Int,
        phnum: Int,
        eShentsize: Int,
        shnum: Int,
        phdrOffset: Long,
        shdrOffset: Long,
        sections: List<SelfSectionInfo>,
        outFile: File,
    ): FselfExtractResult {
        // Caminho rápido: corpo ELF contínuo íntegro logo após headerLen (preserva SHT e símbolos originais).
        if (sections.none { it.compressed || it.encrypted } &&
            headerLen >= 0x68L &&
            elfFilesize >= FselfBuilder.ELF64_EHDR_SIZE.toLong() &&
            validSlice(headerLen, elfFilesize, totalSize)
        ) {
            val headMagic = ByteBuffer.wrap(source.readBytesAt(headerLen, 4)).order(ByteOrder.BIG_ENDIAN).getInt(0)
            if (headMagic == FselfBuilder.ELF_MAGIC) {
                copySourceSliceToFile(source, headerLen, elfFilesize, outFile)
                return FselfExtractResult(
                    elfSize = elfFilesize,
                    decompressedSections = 0,
                    usedZlib = false,
                    reconstructedFromSections = false,
                )
            }
        }

        if (!isFselfFlag) {
            throw SelfFormatException("Binário SELF criptografado ou sem corpo ELF acessível.")
        }
        if (phnum <= 0 || phnum > 256 || ePhentsize < FselfBuilder.ELF64_PHDR_SIZE || phdrOffset < 0x20L) {
            throw SelfFormatException("Tabela de segmentos ELF64 inválida no FSELF")
        }
        val phdrTableBytesLong = phnum.toLong() * ePhentsize
        if (!validSlice(phdrOffset, phdrTableBytesLong, totalSize)) {
            throw SelfFormatException("Tabela de Program Headers truncada no FSELF")
        }
        val phdrBytes = source.readBytesAt(phdrOffset, phdrTableBytesLong.toInt())
        val phdrBb = ByteBuffer.wrap(phdrBytes).order(ByteOrder.BIG_ENDIAN)

        if (!validSlice(ePhoff, phdrTableBytesLong, MAX_RECONSTRUCTED_ELF_BYTES) ||
            elfFilesize > MAX_RECONSTRUCTED_ELF_BYTES) {
            throw SelfFormatException("Cabeçalho do ELF reconstruído fora dos limites")
        }
        var maxEnd = maxOf(
            FselfBuilder.ELF64_EHDR_SIZE.toLong(),
            ePhoff + phdrTableBytesLong,
        )
        for (i in 0 until phnum) {
            val pOffset = phdrBb.getLong(i * ePhentsize + 0x08)
            val pFilesz = phdrBb.getLong(i * ePhentsize + 0x20)
            if (!validSlice(pOffset, pFilesz, MAX_RECONSTRUCTED_ELF_BYTES)) {
                throw SelfFormatException("Segmento ELF fora dos limites")
            }
            if (pFilesz > 0L) {
                maxEnd = maxOf(maxEnd, pOffset + pFilesz)
            }
        }

        val shdrTableBytesLong = if (shdrOffset > 0L && eShoff > 0L && shnum > 0 && eShentsize >= FselfBuilder.ELF64_SHDR_SIZE) {
            shnum.toLong() * eShentsize
        } else {
            0L
        }
        val hasValidShdr = shdrTableBytesLong > 0L &&
            validSlice(shdrOffset, shdrTableBytesLong, headerLen) &&
            validSlice(eShoff, shdrTableBytesLong, maxOf(maxEnd, elfFilesize))
        if (hasValidShdr) {
            maxEnd = maxOf(maxEnd, eShoff + shdrTableBytesLong)
        }
        val outputElfSize = maxOf(maxEnd, if (elfFilesize in 64L..MAX_RECONSTRUCTED_ELF_BYTES) elfFilesize else 0L)
        if (outputElfSize <= 0L || outputElfSize > MAX_RECONSTRUCTED_ELF_BYTES) {
            throw SelfFormatException("Tamanho do ELF reconstruído inválido: $outputElfSize bytes")
        }

        val ehdrOut = ehdr.copyOf()
        if (!hasValidShdr) {
            val ehdrOutBb = ByteBuffer.wrap(ehdrOut).order(ByteOrder.BIG_ENDIAN)
            ehdrOutBb.putLong(0x28, 0L)
            ehdrOutBb.putShort(0x3C, 0)
            ehdrOutBb.putShort(0x3E, 0)
        }

        var decompressedCount = 0
        var usedZlib = false
        RandomAccessFile(outFile, "rw").use { outRaf ->
            outRaf.setLength(outputElfSize)
            val limit = minOf(phnum, sections.size)
            for (i in 0 until limit) {
                val sec = sections[i]
                val pOffset = phdrBb.getLong(i * ePhentsize + 0x08)
                val pFilesz = phdrBb.getLong(i * ePhentsize + 0x20)
                if (pFilesz == 0L) continue
                if (sec.size == 0L || (!sec.compressed && sec.size < pFilesz)) {
                    throw SelfFormatException("Seção truncada no binário")
                }
                if (sec.compressed) {
                    usedZlib = true
                    decompressedCount++
                    inflateSourceRangeToRaf(source, sec.offset, sec.size, outRaf, pOffset, pFilesz)
                } else {
                    copySourceRangeToRaf(source, sec.offset, pFilesz, outRaf, pOffset)
                }
            }
            outRaf.seek(0L)
            outRaf.write(ehdrOut)
            if (validSlice(ePhoff, phdrBytes.size.toLong(), outputElfSize)) {
                outRaf.seek(ePhoff)
                outRaf.write(phdrBytes)
            }
            if (hasValidShdr) {
                val shdrBytes = source.readBytesAt(shdrOffset, shdrTableBytesLong.toInt())
                outRaf.seek(eShoff)
                outRaf.write(shdrBytes)
            }
        }

        return FselfExtractResult(
            elfSize = outputElfSize,
            decompressedSections = decompressedCount,
            usedZlib = usedZlib,
            reconstructedFromSections = true,
        )
    }

    private fun copySourceSliceToFile(
        source: SeekableByteSource,
        offset: Long,
        length: Long,
        outFile: File,
    ) {
        val buf = ByteArray(COPY_CHUNK_BYTES)
        FileOutputStream(outFile).use { fos ->
            var pos = 0L
            while (pos < length) {
                val toRead = minOf(buf.size.toLong(), length - pos).toInt()
                val n = source.readAt(offset + pos, buf, 0, toRead)
                if (n <= 0) {
                    throw SelfFormatException("Leitura interrompida ao extrair ELF contínuo")
                }
                fos.write(buf, 0, n)
                pos += n
            }
        }
    }

    private fun copySourceRangeToRaf(
        source: SeekableByteSource,
        srcOffset: Long,
        length: Long,
        outRaf: RandomAccessFile,
        dstOffset: Long,
    ) {
        val buf = ByteArray(COPY_CHUNK_BYTES)
        var pos = 0L
        outRaf.seek(dstOffset)
        while (pos < length) {
            val toRead = minOf(buf.size.toLong(), length - pos).toInt()
            val n = source.readAt(srcOffset + pos, buf, 0, toRead)
            if (n <= 0) {
                throw SelfFormatException("Leitura interrompida na seção não comprimida")
            }
            outRaf.write(buf, 0, n)
            pos += n
        }
    }

    private fun inflateSourceRangeToRaf(
        source: SeekableByteSource,
        srcOffset: Long,
        srcLength: Long,
        outRaf: RandomAccessFile,
        dstOffset: Long,
        expectedOutSize: Long,
    ) {
        val inflater = Inflater(false)
        val inBuf = ByteArray(COPY_CHUNK_BYTES)
        val outBuf = ByteArray(COPY_CHUNK_BYTES)
        var inPos = 0L
        var written = 0L
        try {
            outRaf.seek(dstOffset)
            while (!inflater.finished()) {
                if (inflater.needsInput()) {
                    if (inPos >= srcLength) {
                        throw SelfFormatException("Fluxo zlib truncado durante extração de seção")
                    }
                    val toRead = minOf(inBuf.size.toLong(), srcLength - inPos).toInt()
                    val n = source.readAt(srcOffset + inPos, inBuf, 0, toRead)
                    if (n <= 0) {
                        throw SelfFormatException("Leitura interrompida na seção zlib")
                    }
                    inflater.setInput(inBuf, 0, n)
                    inPos += n
                }
                val produced = try {
                    inflater.inflate(outBuf)
                } catch (e: DataFormatException) {
                    throw SelfFormatException("Seção zlib corrompida no FSELF: ${e.message}")
                }
                if (produced > 0) {
                    if (written + produced > expectedOutSize) {
                        throw SelfFormatException("Seção zlib descomprimida excede p_filesz ($expectedOutSize bytes)")
                    }
                    outRaf.write(outBuf, 0, produced)
                    written += produced
                } else if (inflater.needsDictionary()) {
                    throw SelfFormatException("Seção zlib exige dicionário externo não suportado")
                } else if (!inflater.needsInput() && !inflater.finished()) {
                    throw SelfFormatException("Descompressão zlib sem progresso")
                }
            }
            if (written != expectedOutSize) {
                throw SelfFormatException("Tamanho descomprimido divergente na seção do binário")
            }
        } finally {
            inflater.end()
        }
    }
}
