package dev.celldroid.core.self

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.transferRange
import dev.celldroid.core.io.validSlice
import dev.celldroid.core.io.withTemporaryOutput
import dev.celldroid.core.service.DirectBufferPool
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Construtor de binários FSELF (`SCE\0`, `flags = 0x8000`) compatível com
 * a especificação do SDK aberto (`fself` / `fself.py`), incluindo cabeçalho NPDRM opcional.
 */
object FselfBuilder {
    const val SCE_MAGIC = 0x53434500
    const val ELF_MAGIC = 0x7F454C46
    const val NPD_MAGIC = 0x4E504400
    const val SELF_HEADER_SIZE = 0x90
    const val APP_INFO_SIZE = 0x20
    const val ELF64_EHDR_SIZE = 0x40
    const val ELF64_PHDR_SIZE = 0x38
    const val ELF64_SHDR_SIZE = 0x40
    const val SECTION_INFO_SIZE = 0x20
    const val SCEVERSION_INFO_SIZE = 0x30
    const val FSELF_FLAG = 0x8000
    const val EM_PPC64 = 21
    const val EM_SPU = 23

    private val CONTROL_DIGEST1 = byteArrayOf(
        0x62, 0x7c, 0xb1.toByte(), 0x80.toByte(), 0x8a.toByte(),
        0xb9.toByte(), 0x38, 0xe3.toByte(), 0x2c, 0x8c.toByte(),
        0x09, 0x17, 0x08, 0x72, 0x6a,
        0x57, 0x9e.toByte(), 0x25, 0x86.toByte(), 0xe4.toByte(),
    )

    internal data class ParsedElf64(
        val eType: Int,
        val eMachine: Int,
        val entry: Long,
        val phoff: Long,
        val shoff: Long,
        val phnum: Int,
        val shentsize: Int,
        val shnum: Int,
        val shstrndx: Int,
        val programHeaders: List<ProgramHeader>,
        val sceVersionSection: SectionLocation?,
    )

    internal data class ProgramHeader(
        val pType: Int,
        val pOffset: Long,
        val pFilesz: Long,
    )

    internal data class SectionLocation(
        val index: Int,
        val offset: Long,
        val strSize: Long,
    )

    internal data class BuiltSelfHeader(
        val headerBytes: ByteArray,
        val elfBodyOffset: Long,
        val totalSize: Long,
    )

    private fun buildSelfHeader(
        ehdrBytes: ByteArray,
        phdrTableBytes: ByteArray,
        elf: ParsedElf64,
        elfSize: Long,
        elfDigest20: ByteArray,
        options: SelfBuildOptions,
        cidBytes: ByteArray?,
    ): BuiltSelfHeader {
        require(elfDigest20.size == 20) { "SHA-1 inválido: esperado 20 bytes" }
        val appInfoOffset = alignUp(SELF_HEADER_SIZE.toLong(), 0x10L) // 0x90
        val elfHeaderOffset = alignUp(appInfoOffset + APP_INFO_SIZE, 0x10L) // 0xB0
        val phdrOffset = elfHeaderOffset + ELF64_EHDR_SIZE // 0xF0
        val phdrTotalBytes = elf.phnum.toLong() * ELF64_PHDR_SIZE
        val sectionInfoOffset = alignUp(phdrOffset + phdrTotalBytes, 0x10L)
        val sectionInfoTotalBytes = elf.phnum.toLong() * SECTION_INFO_SIZE
        val sceVersionOffset = alignUp(sectionInfoOffset + sectionInfoTotalBytes, 0x10L)
        val controlInfoOffset = alignUp(sceVersionOffset + SCEVERSION_INFO_SIZE, 0x10L)
        val controlInfoSize = if (options.npdrm) 256L else 112L
        val headerEnd = controlInfoOffset + controlInfoSize
        val reservedTail = if (options.npdrm) 0x5C0L else 0x550L
        val elfBodyOffset = alignUp(headerEnd + reservedTail, 0x80L)
        if (elf.shnum > 0 && (elf.shentsize < ELF64_SHDR_SIZE ||
                !validSlice(elf.shoff, elf.shnum.toLong() * elf.shentsize, elfSize))) {
            throw SelfFormatException("Tabela de seções ELF fora dos limites")
        }
        val shdrOffset = if (elf.shoff > 0L && elf.shnum > 0) elfBodyOffset + elf.shoff else 0L

        val totalLong = elfBodyOffset + elfSize
        val headerOut = ByteArray(elfBodyOffset.toInt())
        val bb = ByteBuffer.wrap(headerOut).order(ByteOrder.BIG_ENDIAN)

        writeSelfHeader(
            bb = bb,
            metadataOffset = (headerEnd - 0x20L).toInt(),
            headerLen = elfBodyOffset,
            elfFilesize = elfSize,
            appInfoOffset = appInfoOffset,
            elfHeaderOffset = elfHeaderOffset,
            phdrOffset = phdrOffset,
            shdrOffset = shdrOffset,
            sectionInfoOffset = sectionInfoOffset,
            sceVersionOffset = sceVersionOffset,
            controlInfoOffset = controlInfoOffset,
            controlInfoSize = controlInfoSize,
        )
        writeAppInfo(bb, appInfoOffset.toInt(), options.npdrm)

        System.arraycopy(ehdrBytes, 0, headerOut, elfHeaderOffset.toInt(), ELF64_EHDR_SIZE)
        if (elf.phnum > 0 && phdrTotalBytes > 0) {
            System.arraycopy(phdrTableBytes, 0, headerOut, phdrOffset.toInt(), phdrTotalBytes.toInt())
        }

        writeSectionInfos(bb, sectionInfoOffset.toInt(), elf.programHeaders, elfBodyOffset)
        elf.sceVersionSection?.let { sec ->
            writeSceVersionInfo(bb, sceVersionOffset.toInt(), sec, elfBodyOffset)
        }
        writeControlInfo(bb, controlInfoOffset.toInt(), elfDigest20, options, cidBytes)
        return BuiltSelfHeader(headerOut, elfBodyOffset, totalLong)
    }

    fun build(
        elfBytes: ByteArray,
        options: SelfBuildOptions = SelfBuildOptions(),
        sha1Provider: (ByteArray) -> ByteArray = { JvmPkgCryptoEngine().sha1(it) },
    ): ByteArray {
        val elf = parseElf64(elfBytes, requirePpc64 = true)
        val cidBytes = validateContentId(options)
        val elfDigest = sha1Provider(elfBytes)
        val phdrTotalBytes = (elf.phnum.toLong() * ELF64_PHDR_SIZE).toInt()
        val ehdrBytes = elfBytes.copyOfRange(0, ELF64_EHDR_SIZE)
        val phdrTableBytes = if (phdrTotalBytes > 0) {
            elfBytes.copyOfRange(elf.phoff.toInt(), elf.phoff.toInt() + phdrTotalBytes)
        } else {
            ByteArray(0)
        }
        val builtHeader = buildSelfHeader(
            ehdrBytes = ehdrBytes,
            phdrTableBytes = phdrTableBytes,
            elf = elf,
            elfSize = elfBytes.size.toLong(),
            elfDigest20 = elfDigest,
            options = options,
            cidBytes = cidBytes,
        )
        if (builtHeader.totalSize > Int.MAX_VALUE) {
            throw SelfFormatException("Binário resultante excede o limite de buffer em memória")
        }
        val out = ByteArray(builtHeader.totalSize.toInt())
        System.arraycopy(builtHeader.headerBytes, 0, out, 0, builtHeader.headerBytes.size)
        System.arraycopy(elfBytes, 0, out, builtHeader.elfBodyOffset.toInt(), elfBytes.size)
        return out
    }

    fun buildFile(
        elfFile: File,
        outputFile: File,
        options: SelfBuildOptions = SelfBuildOptions(),
        engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    ): BinaryInspection {
        if (!elfFile.isFile) throw SelfFormatException("Arquivo ELF não encontrado: ${elfFile.name}")
        val elfSize = elfFile.length()
        if (elfSize > MAX_STREAM_ELF_BYTES) {
            throw SelfFormatException("Arquivo ELF excede o limite de streaming (> 2 GiB)")
        }
        val cidBytes = validateContentId(options)
        lateinit var builtHeader: BuiltSelfHeader
        withTemporaryOutput(outputFile) { tmp ->
            RandomAccessFile(elfFile, "r").use { srcRaf ->
                val (elf, ehdrBytes, phdrTableBytes) = parseElf64FromFile(srcRaf, elfSize, requirePpc64 = true)
                val srcChannel = srcRaf.channel
                val sha = engine.newStreamingSha1()
                if (elfSize < STREAM_DIRECT_THRESHOLD) {
                    val buf = ByteArray(64 * 1024)
                    val bb = ByteBuffer.wrap(buf)
                    var pos = 0L
                    while (pos < elfSize) {
                        bb.clear()
                        bb.limit(minOf(buf.size.toLong(), elfSize - pos).toInt())
                        val n = srcChannel.read(bb, pos)
                        if (n <= 0) throw SelfFormatException("Leitura interrompida em ${elfFile.name}")
                        sha.update(buf, 0, n)
                        pos += n
                    }
                } else {
                    val direct = DirectBufferPool.acquire(STREAM_BUFFER_BYTES)
                    try {
                        var pos = 0L
                        while (pos < elfSize) {
                            direct.clear()
                            direct.limit(minOf(direct.capacity().toLong(), elfSize - pos).toInt())
                            val n = srcChannel.read(direct, pos)
                            if (n <= 0) throw SelfFormatException("Leitura interrompida em ${elfFile.name}")
                            direct.flip()
                            sha.updateDirect(direct, n)
                            pos += n
                        }
                    } finally {
                        DirectBufferPool.release(direct)
                    }
                }
                val elfDigest = sha.doFinal()
                builtHeader = buildSelfHeader(
                    ehdrBytes = ehdrBytes,
                    phdrTableBytes = phdrTableBytes,
                    elf = elf,
                    elfSize = elfSize,
                    elfDigest20 = elfDigest,
                    options = options,
                    cidBytes = cidBytes,
                )
                RandomAccessFile(tmp, "rw").use { outRaf ->
                    runCatching { outRaf.setLength(builtHeader.totalSize) }
                    outRaf.seek(0L)
                    outRaf.write(builtHeader.headerBytes)
                    if (elfSize > 0L) {
                        transferRange(srcChannel, 0L, elfSize, outRaf.channel, builtHeader.elfBodyOffset)
                    }
                }
            }
        }
        return SelfInspector.inspect(builtHeader.headerBytes, builtHeader.totalSize)
            .copy(isTruncatedPrefix = false, elfDigestVerified = true)
    }

    private fun validateContentId(options: SelfBuildOptions): ByteArray? {
        if (!options.npdrm || options.contentId.isNullOrBlank()) return null
        val trimmed = options.contentId.trim().uppercase()
        val raw = trimmed.toByteArray(Charsets.US_ASCII)
        if (raw.size > 47) {
            throw SelfFormatException("Content ID excede o limite de 47 caracteres no cabeçalho NPDRM")
        }
        return raw
    }

    private fun writeSelfHeader(
        bb: ByteBuffer,
        metadataOffset: Int,
        headerLen: Long,
        elfFilesize: Long,
        appInfoOffset: Long,
        elfHeaderOffset: Long,
        phdrOffset: Long,
        shdrOffset: Long,
        sectionInfoOffset: Long,
        sceVersionOffset: Long,
        controlInfoOffset: Long,
        controlInfoSize: Long,
    ) {
        bb.putInt(0x00, SCE_MAGIC)
        bb.putInt(0x04, 2)
        bb.putShort(0x08, FSELF_FLAG.toShort())
        bb.putShort(0x0A, 1)
        bb.putInt(0x0C, metadataOffset)
        bb.putLong(0x10, headerLen)
        bb.putLong(0x18, elfFilesize)
        bb.putLong(0x20, 3L)
        bb.putLong(0x28, appInfoOffset)
        bb.putLong(0x30, elfHeaderOffset)
        bb.putLong(0x38, phdrOffset)
        bb.putLong(0x40, shdrOffset)
        bb.putLong(0x48, sectionInfoOffset)
        bb.putLong(0x50, sceVersionOffset)
        bb.putLong(0x58, controlInfoOffset)
        bb.putLong(0x60, controlInfoSize)
    }

    private fun writeAppInfo(bb: ByteBuffer, offset: Int, npdrm: Boolean) {
        bb.putLong(offset + 0x00, 0x1010000001000003L)
        bb.putInt(offset + 0x08, 0x01000002)
        bb.putInt(offset + 0x0C, if (npdrm) 0x08 else 0x04)
        bb.putInt(offset + 0x10, 0x00010000)
    }

    private fun writeSectionInfos(
        bb: ByteBuffer,
        offset: Int,
        phdrs: List<ProgramHeader>,
        elfBodyOffset: Long,
    ) {
        for ((i, phdr) in phdrs.withIndex()) {
            val base = offset + i * SECTION_INFO_SIZE
            bb.putLong(base + 0x00, phdr.pOffset + elfBodyOffset)
            bb.putLong(base + 0x08, phdr.pFilesz)
            bb.putInt(base + 0x10, 1) // 1 = sem compressão
            if (phdr.pType == 1) {
                bb.putInt(base + 0x1C, 2)
            }
        }
    }

    private fun writeSceVersionInfo(
        bb: ByteBuffer,
        offset: Int,
        sec: SectionLocation,
        elfBodyOffset: Long,
    ) {
        bb.putInt(offset + 0x00, 1)
        bb.putInt(offset + 0x04, 1)
        bb.putInt(offset + 0x08, SCEVERSION_INFO_SIZE)
        bb.putShort(offset + 0x10, sec.index.toShort())
        bb.putShort(offset + 0x12, 1)
        bb.putInt(offset + 0x18, 1)
        bb.putLong(offset + 0x20, sec.offset + elfBodyOffset)
        bb.putLong(offset + 0x28, sec.strSize)
    }

    private fun writeControlInfo(
        bb: ByteBuffer,
        offset: Int,
        elfDigest20: ByteArray,
        options: SelfBuildOptions,
        cidBytes: ByteArray?,
    ) {
        // Bloco 1: Control flags (48 bytes)
        bb.putInt(offset + 0x00, 1)
        bb.putInt(offset + 0x04, 48)
        bb.putLong(offset + 0x08, 1L)

        // Bloco 2: File digest (64 bytes)
        val b2 = offset + 48
        bb.putInt(b2 + 0x00, 2)
        bb.putInt(b2 + 0x04, 64)
        bb.putLong(b2 + 0x08, if (options.npdrm) 1L else 0L)
        for (i in 0 until 20) {
            bb.put(b2 + 0x10 + i, CONTROL_DIGEST1[i])
            bb.put(b2 + 0x24 + i, elfDigest20[i])
        }

        // Bloco 3: NPDRM header (144 bytes)
        if (options.npdrm) {
            val b3 = b2 + 64
            bb.putInt(b3 + 0x00, 3)
            bb.putInt(b3 + 0x04, 144)
            bb.putLong(b3 + 0x08, 0L)
            bb.putInt(b3 + 0x10, NPD_MAGIC)
            bb.putInt(b3 + 0x14, 1) // versão NPDRM
            bb.putInt(b3 + 0x18, options.drmType)
            bb.putInt(b3 + 0x1C, options.appType)
            cidBytes?.let { cid ->
                for (i in cid.indices) {
                    bb.put(b3 + 0x20 + i, cid[i])
                }
            }
        }
    }

    internal fun parseElf64(elfBytes: ByteArray, requirePpc64: Boolean): ParsedElf64 {
        if (elfBytes.size < ELF64_EHDR_SIZE) {
            throw SelfFormatException("Arquivo muito curto para ser ELF64 (${elfBytes.size} bytes)")
        }
        val bb = ByteBuffer.wrap(elfBytes).order(ByteOrder.BIG_ENDIAN)
        if (bb.getInt(0) != ELF_MAGIC) {
            throw SelfFormatException("Assinatura ELF inválida (esperado \\x7FELF)")
        }
        if ((elfBytes[4].toInt() and 0xFF) != 2) {
            throw SelfFormatException("Somente ELF de 64 bits é suportado")
        }
        if ((elfBytes[5].toInt() and 0xFF) != 2) {
            throw SelfFormatException("Somente ELF Big-Endian (PPC64/SPU) é suportado")
        }
        val eType = bb.getShort(0x10).toInt() and 0xFFFF
        val eMachine = bb.getShort(0x12).toInt() and 0xFFFF
        if (requirePpc64 && eMachine != EM_PPC64) {
            throw SelfFormatException("Arquitetura inválida ($eMachine): esperado ELF64 PPC64 ($EM_PPC64)")
        }
        val entry = bb.getLong(0x18)
        val phoff = bb.getLong(0x20)
        val shoff = bb.getLong(0x28)
        val phentsize = bb.getShort(0x36).toInt() and 0xFFFF
        val phnum = bb.getShort(0x38).toInt() and 0xFFFF
        val shentsize = bb.getShort(0x3A).toInt() and 0xFFFF
        val shnum = bb.getShort(0x3C).toInt() and 0xFFFF
        val shstrndx = bb.getShort(0x3E).toInt() and 0xFFFF

        val phdrs = ArrayList<ProgramHeader>(phnum)
        if (phnum > 0) {
            if (phentsize != ELF64_PHDR_SIZE) {
                throw SelfFormatException("Tamanho de cabeçalho de programa inválido: $phentsize")
            }
            if (!validSlice(phoff, phnum.toLong() * ELF64_PHDR_SIZE, elfBytes.size.toLong())) {
                throw SelfFormatException("Tabela de segmentos ELF fora dos limites")
            }
            for (i in 0 until phnum) {
                val base = phoff.toInt() + i * ELF64_PHDR_SIZE
                val pType = bb.getInt(base)
                val pOffset = bb.getLong(base + 0x08)
                val pFilesz = bb.getLong(base + 0x20)
                if (!validSlice(pOffset, pFilesz, elfBytes.size.toLong())) {
                    throw SelfFormatException("Segmento ELF $i aponta além do fim do arquivo")
                }
                phdrs += ProgramHeader(pType, pOffset, pFilesz)
            }
        }

        val sceVersion = findSceVersionSection(elfBytes, bb, shoff, shentsize, shnum, shstrndx)
        return ParsedElf64(
            eType = eType,
            eMachine = eMachine,
            entry = entry,
            phoff = phoff,
            shoff = shoff,
            phnum = phnum,
            shentsize = shentsize,
            shnum = shnum,
            shstrndx = shstrndx,
            programHeaders = phdrs,
            sceVersionSection = sceVersion,
        )
    }

    internal fun parseElf64FromFile(
        raf: RandomAccessFile,
        elfSize: Long,
        requirePpc64: Boolean,
    ): Triple<ParsedElf64, ByteArray, ByteArray> {
        if (elfSize < ELF64_EHDR_SIZE) {
            throw SelfFormatException("Arquivo muito curto para ser ELF64 ($elfSize bytes)")
        }
        val ehdrBytes = ByteArray(ELF64_EHDR_SIZE)
        raf.seek(0L)
        raf.readFully(ehdrBytes)
        val bb = ByteBuffer.wrap(ehdrBytes).order(ByteOrder.BIG_ENDIAN)
        if (bb.getInt(0) != ELF_MAGIC) {
            throw SelfFormatException("Assinatura ELF inválida (esperado \\x7FELF)")
        }
        if ((ehdrBytes[4].toInt() and 0xFF) != 2) {
            throw SelfFormatException("Somente ELF de 64 bits é suportado")
        }
        if ((ehdrBytes[5].toInt() and 0xFF) != 2) {
            throw SelfFormatException("Somente ELF Big-Endian (PPC64/SPU) é suportado")
        }
        val eType = bb.getShort(0x10).toInt() and 0xFFFF
        val eMachine = bb.getShort(0x12).toInt() and 0xFFFF
        if (requirePpc64 && eMachine != EM_PPC64) {
            throw SelfFormatException("Arquitetura inválida ($eMachine): esperado ELF64 PPC64 ($EM_PPC64)")
        }
        val entry = bb.getLong(0x18)
        val phoff = bb.getLong(0x20)
        val shoff = bb.getLong(0x28)
        val phentsize = bb.getShort(0x36).toInt() and 0xFFFF
        val phnum = bb.getShort(0x38).toInt() and 0xFFFF
        val shentsize = bb.getShort(0x3A).toInt() and 0xFFFF
        val shnum = bb.getShort(0x3C).toInt() and 0xFFFF
        val shstrndx = bb.getShort(0x3E).toInt() and 0xFFFF

        val phdrs = ArrayList<ProgramHeader>(phnum)
        var phdrTableBytes = ByteArray(0)
        if (phnum > 0) {
            if (phentsize != ELF64_PHDR_SIZE) {
                throw SelfFormatException("Tamanho de cabeçalho de programa inválido: $phentsize")
            }
            val phTotalLong = phnum.toLong() * ELF64_PHDR_SIZE
            if (!validSlice(phoff, phTotalLong, elfSize) || phTotalLong > Int.MAX_VALUE) {
                throw SelfFormatException("Tabela de segmentos ELF fora dos limites")
            }
            phdrTableBytes = ByteArray(phTotalLong.toInt())
            raf.seek(phoff)
            raf.readFully(phdrTableBytes)
            val phBb = ByteBuffer.wrap(phdrTableBytes).order(ByteOrder.BIG_ENDIAN)
            for (i in 0 until phnum) {
                val base = i * ELF64_PHDR_SIZE
                val pType = phBb.getInt(base)
                val pOffset = phBb.getLong(base + 0x08)
                val pFilesz = phBb.getLong(base + 0x20)
                if (!validSlice(pOffset, pFilesz, elfSize)) {
                    throw SelfFormatException("Segmento ELF $i aponta além do fim do arquivo")
                }
                phdrs += ProgramHeader(pType, pOffset, pFilesz)
            }
        }

        val sceVersion = findSceVersionSectionFromFile(raf, elfSize, shoff, shentsize, shnum, shstrndx)
        return Triple(
            ParsedElf64(
                eType = eType,
                eMachine = eMachine,
                entry = entry,
                phoff = phoff,
                shoff = shoff,
                phnum = phnum,
                shentsize = shentsize,
                shnum = shnum,
                shstrndx = shstrndx,
                programHeaders = phdrs,
                sceVersionSection = sceVersion,
            ),
            ehdrBytes,
            phdrTableBytes,
        )
    }

    private fun findSceVersionSectionFromFile(
        raf: RandomAccessFile,
        elfSize: Long,
        shoff: Long,
        shentsize: Int,
        shnum: Int,
        shstrndx: Int,
    ): SectionLocation? {
        if (shoff <= 0L || shnum <= 0 || shnum > 65535 || shentsize < ELF64_SHDR_SIZE || shstrndx >= shnum) return null
        val shTotal = shnum.toLong() * shentsize
        if (shTotal > MAX_SHDR_READ_BYTES || !validSlice(shoff, shTotal, elfSize)) return null
        val shBytes = ByteArray(shTotal.toInt())
        raf.seek(shoff)
        raf.readFully(shBytes)
        val shBb = ByteBuffer.wrap(shBytes).order(ByteOrder.BIG_ENDIAN)

        val strShBase = shstrndx * shentsize
        val strOff = shBb.getLong(strShBase + 0x18)
        val strSize = shBb.getLong(strShBase + 0x20)
        if (strOff < 0 || strSize <= 0 || strSize > MAX_SHDR_READ_BYTES || !validSlice(strOff, strSize, elfSize)) return null
        val strTab = ByteArray(strSize.toInt())
        raf.seek(strOff)
        raf.readFully(strTab)

        val target = ".sceversion"
        for (i in 0 until shnum) {
            val base = i * shentsize
            val nameIdx = shBb.getInt(base).toLong() and 0xFFFFFFFFL
            if (nameIdx >= strSize) continue
            val name = readAsciiZ(strTab, nameIdx.toInt(), strTab.size)
            if (name == target) {
                val secOff = shBb.getLong(base + 0x18)
                if (secOff < 0 || secOff >= elfSize) return null
                val maxProbe = minOf(256L, elfSize - secOff).toInt()
                val probe = ByteArray(maxProbe)
                raf.seek(secOff)
                raf.readFully(probe)
                var len = 0L
                while (len < maxProbe && probe[len.toInt()] != 0.toByte()) {
                    len++
                }
                return SectionLocation(index = i, offset = secOff, strSize = len)
            }
        }
        return null
    }

    private fun findSceVersionSection(
        elfBytes: ByteArray,
        bb: ByteBuffer,
        shoff: Long,
        shentsize: Int,
        shnum: Int,
        shstrndx: Int,
    ): SectionLocation? {
        if (shoff <= 0L || shnum <= 0 || shentsize < ELF64_SHDR_SIZE || shstrndx >= shnum) return null
        if (!validSlice(shoff, shnum.toLong() * shentsize, elfBytes.size.toLong())) return null

        val strShBase = shoff.toInt() + shstrndx * shentsize
        val strOff = bb.getLong(strShBase + 0x18)
        val strSize = bb.getLong(strShBase + 0x20)
        if (strOff < 0 || strSize <= 0 || !validSlice(strOff, strSize, elfBytes.size.toLong())) return null

        val target = ".sceversion"
        for (i in 0 until shnum) {
            val base = shoff.toInt() + i * shentsize
            val nameIdx = bb.getInt(base).toLong() and 0xFFFFFFFFL
            if (nameIdx >= strSize) continue
            val name = readAsciiZ(elfBytes, (strOff + nameIdx).toInt(), (strOff + strSize).toInt())
            if (name == target) {
                val secOff = bb.getLong(base + 0x18)
                if (secOff < 0 || secOff >= elfBytes.size) return null
                var len = 0L
                val p = secOff.toInt()
                while (p + len < elfBytes.size && elfBytes[p + len.toInt()] != 0.toByte()) {
                    len++
                }
                return SectionLocation(index = i, offset = secOff, strSize = len)
            }
        }
        return null
    }

    internal fun readAsciiZ(bytes: ByteArray, start: Int, limit: Int): String {
        if (start < 0 || start >= limit || start >= bytes.size) return ""
        var end = start
        val capped = minOf(limit, bytes.size)
        while (end < capped && bytes[end] != 0.toByte()) end++
        return String(bytes, start, end - start, Charsets.US_ASCII)
    }

    internal fun alignUp(value: Long, alignment: Long): Long {
        val mask = alignment - 1L
        return (value + mask) and mask.inv()
    }

    private const val MAX_STREAM_ELF_BYTES = 2L * 1024L * 1024L * 1024L
    private const val MAX_SHDR_READ_BYTES = 4L * 1024L * 1024L
    private const val STREAM_DIRECT_THRESHOLD = 256L * 1024L
    private const val STREAM_BUFFER_BYTES = 1 shl 20
}
