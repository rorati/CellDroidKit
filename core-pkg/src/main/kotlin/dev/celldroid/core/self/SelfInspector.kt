package dev.celldroid.core.self

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.validSlice
import dev.celldroid.core.service.DirectBufferPool
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

object SelfInspector {
    const val DEFAULT_PREFIX_BYTES = 128 * 1024
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun inspectFile(
        file: File,
        maxPrefixBytes: Int = DEFAULT_PREFIX_BYTES,
        engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    ): BinaryInspection {
        require(file.isFile) { "Arquivo não encontrado: ${file.name}" }
        val total = file.length()
        val toRead = minOf(total, maxPrefixBytes.toLong()).toInt()
        val prefix = ByteArray(toRead)
        if (toRead > 0) {
            FileInputStream(file).use { fis ->
                var readTotal = 0
                while (readTotal < toRead) {
                    val r = fis.read(prefix, readTotal, toRead - readTotal)
                    if (r < 0) break
                    readTotal += r
                }
                if (readTotal < toRead) {
                    return inspect(prefix.copyOf(readTotal), total)
                }
            }
        }
        val base = inspect(prefix, total)
        if (base.kind == BinaryKind.FSELF && base.elfDigestVerified == null &&
            base.headerLength != null && base.elfFileSize != null &&
            base.elfFileSize > 0 && validSlice(base.headerLength, base.elfFileSize, total)
        ) {
            val expectedHex = base.elfDigestHex
            if (expectedHex != null) {
                val actualHex = computeFileSliceSha1Hex(file, base.headerLength, base.elfFileSize, engine)
                return base.copy(elfDigestVerified = actualHex == expectedHex)
            }
        }
        return base
    }

    fun inspect(bytes: ByteArray, totalSize: Long = bytes.size.toLong()): BinaryInspection {
        val truncated = totalSize > bytes.size.toLong()
        if (bytes.size >= 4) {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            when (bb.getInt(0)) {
                FselfBuilder.SCE_MAGIC -> return inspectSelf(bytes, bb, totalSize, truncated)
                FselfBuilder.ELF_MAGIC -> return inspectStandaloneElf(bytes, bb, totalSize, truncated)
            }
        }
        return BinaryInspection(
            kind = BinaryKind.UNKNOWN,
            totalSize = totalSize,
            isTruncatedPrefix = truncated,
        )
    }

    private fun inspectSelf(
        bytes: ByteArray,
        bb: ByteBuffer,
        totalSize: Long,
        truncated: Boolean,
    ): BinaryInspection {
        if (bytes.size < 0x68) {
            return BinaryInspection(BinaryKind.UNKNOWN, totalSize, truncated)
        }
        val flags = bb.getShort(0x08).toInt() and 0xFFFF
        val selfKind = if ((flags and FselfBuilder.FSELF_FLAG) != 0) BinaryKind.FSELF else BinaryKind.SELF
        val metadataOffset = bb.getInt(0x0C).toLong() and 0xFFFFFFFFL
        val headerLen = bb.getLong(0x10)
        val elfFilesize = bb.getLong(0x18)
        val appInfoOffset = bb.getLong(0x28)
        val elfHeaderOffset = bb.getLong(0x30)
        val sectionInfoOffset = bb.getLong(0x48)
        val controlInfoOffset = bb.getLong(0x58)
        val controlInfoSize = bb.getLong(0x60)

        var authId: Long? = null
        var vendorId: Int? = null
        var selfType: Int? = null
        var appVersion: Long? = null
        if (appInfoOffset >= 0x20 && validSlice(appInfoOffset, FselfBuilder.APP_INFO_SIZE.toLong(), bytes.size.toLong())) {
            val a = appInfoOffset.toInt()
            authId = bb.getLong(a)
            vendorId = bb.getInt(a + 0x08)
            selfType = bb.getInt(a + 0x0C)
            appVersion = bb.getInt(a + 0x10).toLong() and 0xFFFFFFFFL
        }

        var elfMachine: Int? = null
        var elfType: Int? = null
        var entryPoint: Long? = null
        var phnum = 0
        var shnum = 0
        if (elfHeaderOffset >= 0x20 && validSlice(elfHeaderOffset, FselfBuilder.ELF64_EHDR_SIZE.toLong(), bytes.size.toLong())) {
            val e = elfHeaderOffset.toInt()
            if (bb.getInt(e) == FselfBuilder.ELF_MAGIC && (bytes[e + 4].toInt() and 0xFF) == 2) {
                elfType = bb.getShort(e + 0x10).toInt() and 0xFFFF
                elfMachine = bb.getShort(e + 0x12).toInt() and 0xFFFF
                entryPoint = bb.getLong(e + 0x18)
                phnum = bb.getShort(e + 0x38).toInt() and 0xFFFF
                shnum = bb.getShort(e + 0x3C).toInt() and 0xFFFF
            }
        }

        val sections = parseSections(bytes, bb, sectionInfoOffset, phnum)
        val controls = parseControlInfos(bytes, bb, controlInfoOffset, controlInfoSize)
        val npdrmCid = controls.firstNotNullOfOrNull { it.npdrmContentId }
        val digest2Hex = controls.firstNotNullOfOrNull { it.digest2Hex }

        var digestVerified: Boolean? = null
        if (selfKind == BinaryKind.FSELF && digest2Hex != null &&
            elfFilesize > 0 && validSlice(headerLen, elfFilesize, bytes.size.toLong())
        ) {
            val elfSliceDigest = MessageDigest.getInstance("SHA-1").apply {
                update(bytes, headerLen.toInt(), elfFilesize.toInt())
            }.digest().toHexLower()
            digestVerified = elfSliceDigest == digest2Hex
        }

        return BinaryInspection(
            kind = selfKind,
            totalSize = totalSize,
            isTruncatedPrefix = truncated,
            headerLength = headerLen,
            elfFileSize = elfFilesize,
            flags = flags,
            metadataOffset = metadataOffset,
            authId = authId,
            vendorId = vendorId,
            selfType = selfType,
            appVersion = appVersion,
            elfMachine = elfMachine,
            elfType = elfType,
            entryPoint = entryPoint,
            programHeaderCount = phnum,
            sectionHeaderCount = shnum,
            sections = sections,
            controlInfos = controls,
            npdrmContentId = npdrmCid,
            elfDigestHex = digest2Hex,
            elfDigestVerified = digestVerified,
            elfMachineLabel = formatElfMachine(elfMachine),
            elfTypeLabel = formatElfType(elfType),
            selfTypeLabel = formatSelfType(selfType),
        )
    }

    private fun inspectStandaloneElf(
        bytes: ByteArray,
        bb: ByteBuffer,
        totalSize: Long,
        truncated: Boolean,
    ): BinaryInspection {
        if (bytes.size < FselfBuilder.ELF64_EHDR_SIZE) {
            return BinaryInspection(BinaryKind.UNKNOWN, totalSize, truncated)
        }
        val eiClass = bytes[4].toInt() and 0xFF
        val eiData = bytes[5].toInt() and 0xFF
        if (eiClass != 2 || eiData != 2) {
            return BinaryInspection(BinaryKind.UNKNOWN, totalSize, truncated)
        }
        val elfType = bb.getShort(0x10).toInt() and 0xFFFF
        val elfMachine = bb.getShort(0x12).toInt() and 0xFFFF
        val entry = bb.getLong(0x18)
        val phnum = bb.getShort(0x38).toInt() and 0xFFFF
        val shnum = bb.getShort(0x3C).toInt() and 0xFFFF

        return BinaryInspection(
            kind = BinaryKind.ELF64,
            totalSize = totalSize,
            isTruncatedPrefix = truncated,
            elfFileSize = totalSize,
            elfMachine = elfMachine,
            elfType = elfType,
            entryPoint = entry,
            programHeaderCount = phnum,
            sectionHeaderCount = shnum,
            elfMachineLabel = formatElfMachine(elfMachine),
            elfTypeLabel = formatElfType(elfType),
        )
    }

    private fun parseSections(
        bytes: ByteArray,
        bb: ByteBuffer,
        sectionInfoOffset: Long,
        phnum: Int,
    ): List<SelfSectionInfo> {
        if (sectionInfoOffset <= 0L || phnum <= 0 || phnum > 256) return emptyList()
        if (!validSlice(sectionInfoOffset, phnum.toLong() * FselfBuilder.SECTION_INFO_SIZE, bytes.size.toLong())) return emptyList()
        val out = ArrayList<SelfSectionInfo>(phnum)
        for (i in 0 until phnum) {
            val base = sectionInfoOffset.toInt() + i * FselfBuilder.SECTION_INFO_SIZE
            val off = bb.getLong(base)
            val size = bb.getLong(base + 0x08)
            val compressed = bb.getInt(base + 0x10) == 2
            val encrypted = bb.getInt(base + 0x1C) == 1
            out += SelfSectionInfo(i, off, size, compressed, encrypted)
        }
        return out
    }

    private fun parseControlInfos(
        bytes: ByteArray,
        bb: ByteBuffer,
        controlInfoOffset: Long,
        controlInfoSize: Long,
    ): List<SelfControlInfo> {
        if (controlInfoOffset <= 0L || controlInfoSize <= 0L) return emptyList()
        if (!validSlice(controlInfoOffset, controlInfoSize, bytes.size.toLong())) return emptyList()
        val limit = (controlInfoOffset + controlInfoSize).toInt()
        val out = ArrayList<SelfControlInfo>()
        var cursor = controlInfoOffset.toInt()
        while (cursor <= limit - 16 && out.size < 32) {
            val type = bb.getInt(cursor)
            val size = bb.getInt(cursor + 4)
            val cont = bb.getLong(cursor + 8)
            if (size < 16 || size > limit - cursor) break
            var d1Hex: String? = null
            var d2Hex: String? = null
            var npdrmCid: String? = null
            var npdrmDrmType: Int? = null
            var npdrmAppType: Int? = null
            when (type) {
                2 -> if (size >= 56) {
                    d1Hex = bytes.copyOfRange(cursor + 0x10, cursor + 0x24).toHexLower()
                    d2Hex = bytes.copyOfRange(cursor + 0x24, cursor + 0x38).toHexLower()
                }
                3 -> if (size >= 0x50 && bb.getInt(cursor + 0x10) == FselfBuilder.NPD_MAGIC) {
                    npdrmDrmType = bb.getInt(cursor + 0x18)
                    npdrmAppType = bb.getInt(cursor + 0x1C)
                    val cid = FselfBuilder.readAsciiZ(bytes, cursor + 0x20, minOf(cursor + 0x50, cursor + size))
                    if (cid.isNotBlank()) npdrmCid = cid
                }
            }
            out += SelfControlInfo(
                blockType = type,
                size = size,
                hasNext = cont != 0L,
                digest1Hex = d1Hex,
                digest2Hex = d2Hex,
                npdrmContentId = npdrmCid,
                npdrmDrmType = npdrmDrmType,
                npdrmAppType = npdrmAppType,
            )
            cursor += size
            if (cont == 0L) break
        }
        return out
    }

    private fun computeFileSliceSha1Hex(
        file: File,
        offset: Long,
        length: Long,
        engine: PkgCryptoEngine,
    ): String {
        val sha = engine.newStreamingSha1()
        RandomAccessFile(file, "r").use { raf ->
            val channel = raf.channel
            var pos = offset
            var remaining = length
            if (length >= 256L * 1024L) {
                val direct = DirectBufferPool.acquire(1 shl 20)
                try {
                    while (remaining > 0) {
                        direct.clear()
                        direct.limit(minOf(direct.capacity().toLong(), remaining).toInt())
                        val n = channel.read(direct, pos)
                        if (n <= 0) break
                        direct.flip()
                        sha.updateDirect(direct, n)
                        pos += n
                        remaining -= n
                    }
                } finally {
                    DirectBufferPool.release(direct)
                }
            } else {
                val buf = ByteArray(64 * 1024)
                val bb = ByteBuffer.wrap(buf)
                while (remaining > 0) {
                    bb.clear()
                    bb.limit(minOf(buf.size.toLong(), remaining).toInt())
                    val n = channel.read(bb, pos)
                    if (n <= 0) break
                    sha.update(buf, 0, n)
                    pos += n
                    remaining -= n
                }
            }
        }
        return sha.doFinal().toHexLower()
    }

    private fun ByteArray.toHexLower(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    fun formatElfMachine(machine: Int?): String = when (machine) {
        FselfBuilder.EM_PPC64 -> "Cell PPU (PPC64)"
        FselfBuilder.EM_SPU -> "Cell SPU"
        null -> "Desconhecida"
        else -> "Máquina 0x${machine.toString(16)}"
    }

    fun formatElfType(type: Int?): String = when (type) {
        1 -> "Relocável (ET_REL)"
        2 -> "Executável (ET_EXEC)"
        3 -> "Objeto compartilhado (ET_DYN / SPRX)"
        null -> "Desconhecido"
        else -> "Tipo $type"
    }

    fun formatSelfType(type: Int?): String? = when (type) {
        null -> null
        1 -> "LV0"
        2 -> "LV1"
        3 -> "LV2"
        4 -> "Aplicativo"
        5 -> "SPU Isolado"
        6 -> "Loader Seguro"
        8 -> "Aplicativo NPDRM"
        else -> "Tipo SELF 0x${type.toString(16)}"
    }
}
