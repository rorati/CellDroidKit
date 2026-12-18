package dev.celldroid.isokit

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

data class IrdFileHashEntry(
    val sector: Long,
    val md5: ByteArray,
) {
    val startSector: Long get() = sector
    val md5Bytes: ByteArray get() = md5
    val md5Hex: String get() = md5.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    override fun equals(other: Any?): Boolean =
        this === other || (other is IrdFileHashEntry && sector == other.sector && md5.contentEquals(other.md5))

    override fun hashCode(): Int = sector.hashCode() * 31 + md5.contentHashCode()
}

data class IrdDescriptor(
    val version: Int,
    val gameId: String,
    val gameName: String,
    val updateVersion: String,
    val gameVersion: String,
    val appVersion: String,
    val uniqueId: Int? = null,
    val headerBytes: ByteArray,
    val footerBytes: ByteArray,
    val regionMd5s: List<ByteArray>,
    val fileHashes: List<IrdFileHashEntry>,
    val data1: ByteArray = ByteArray(IrdFormat.DATA_FIELD_BYTES),
    val data2: ByteArray = ByteArray(IrdFormat.DATA_FIELD_BYTES),
    val pic: ByteArray = ByteArray(IrdFormat.PIC_FIELD_BYTES),
    val extraConfig: Int = 0,
    val attachments: Int = 0,
    val crcValid: Boolean = true,
) {
    val titleId: String get() = gameId

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IrdDescriptor) return false
        return version == other.version &&
            gameId == other.gameId &&
            gameName == other.gameName &&
            updateVersion == other.updateVersion &&
            gameVersion == other.gameVersion &&
            appVersion == other.appVersion &&
            uniqueId == other.uniqueId &&
            headerBytes.contentEquals(other.headerBytes) &&
            footerBytes.contentEquals(other.footerBytes) &&
            regionMd5s.size == other.regionMd5s.size &&
            regionMd5s.indices.all { regionMd5s[it].contentEquals(other.regionMd5s[it]) } &&
            fileHashes == other.fileHashes &&
            data1.contentEquals(other.data1) &&
            data2.contentEquals(other.data2) &&
            pic.contentEquals(other.pic) &&
            extraConfig == other.extraConfig &&
            attachments == other.attachments &&
            crcValid == other.crcValid
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + gameId.hashCode()
        result = 31 * result + gameName.hashCode()
        result = 31 * result + updateVersion.hashCode()
        result = 31 * result + gameVersion.hashCode()
        result = 31 * result + appVersion.hashCode()
        result = 31 * result + (uniqueId ?: 0)
        result = 31 * result + headerBytes.contentHashCode()
        result = 31 * result + footerBytes.contentHashCode()
        result = 31 * result + regionMd5s.fold(1) { acc, arr -> 31 * acc + arr.contentHashCode() }
        result = 31 * result + fileHashes.hashCode()
        result = 31 * result + data1.contentHashCode()
        result = 31 * result + data2.contentHashCode()
        result = 31 * result + pic.contentHashCode()
        result = 31 * result + extraConfig
        result = 31 * result + attachments
        result = 31 * result + crcValid.hashCode()
        return result
    }
}

/**
 * Parser e construtor de arquivos `.ird` (`3IRD`, versões 6–9, brutos ou comprimidos com GZip).
 */
object IrdFormat {
    const val MAGIC_BYTES = "3IRD"
    const val DATA_FIELD_BYTES = 16
    const val PIC_FIELD_BYTES = 115
    private const val MAX_UNCOMPRESSED_IRD = 64 * 1024 * 1024
    private const val MAX_HEADER_FOOTER_BYTES = 32 * 1024 * 1024
    private const val MAX_FILE_HASH_ENTRIES = 500_000

    fun parseFile(file: File): IrdDescriptor {
        if (!file.isFile) throw IOException("Arquivo .ird não encontrado: ${file.name}")
        if (file.length() > MAX_UNCOMPRESSED_IRD.toLong()) {
            throw IllegalArgumentException("Arquivo .ird excede o limite de segurança: ${file.name}")
        }
        return parse(file.readBytes(), file.name)
    }

    fun parse(rawBytes: ByteArray, sourceName: String = "disc.ird"): IrdDescriptor {
        require(rawBytes.size <= MAX_UNCOMPRESSED_IRD) {
            "Arquivo .ird excede o limite de segurança ($sourceName)"
        }
        val raw = if (rawBytes.size >= 2 && rawBytes[0] == 0x1F.toByte() && rawBytes[1] == 0x8B.toByte()) {
            gunzip(rawBytes, MAX_UNCOMPRESSED_IRD)
        } else {
            rawBytes
        }
        require(raw.size >= 40) { "Arquivo .ird muito pequeno ou truncado ($sourceName)" }
        val magic = String(raw, 0, 4, Charsets.US_ASCII)
        require(magic == MAGIC_BYTES) { "Assinatura $MAGIC_BYTES ausente em $sourceName" }

        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val version = raw[4].toInt() and 0xFF
        require(version in 6..9) { "Versão .ird não suportada: $version (suportadas: 6–9)" }

        // Os 4 bytes finais armazenam o CRC-32 LE de todo o conteúdo anterior.
        val payloadLimit = raw.size - 4
        val crc = CRC32().apply { update(raw, 0, payloadLimit) }
        val expectedCrc = bb.getInt(payloadLimit)
        val crcValid = crc.value.toInt() == expectedCrc

        var pos = 5
        ensureBounds(pos, payloadLimit, 10L, "gameId/nameLen", sourceName)
        val gameId = String(raw, pos, 9, Charsets.US_ASCII).trim('\u0000', ' ')
        pos += 9
        val nameLen = raw[pos].toInt() and 0xFF
        pos += 1
        ensureBounds(pos, payloadLimit, nameLen.toLong() + 14L, "metadados", sourceName)
        val gameName = String(raw, pos, nameLen, Charsets.UTF_8)
        pos += nameLen
        val updateVer = String(raw, pos, 4, Charsets.US_ASCII).trim('\u0000', ' ')
        pos += 4
        val gameVer = String(raw, pos, 5, Charsets.US_ASCII).trim('\u0000', ' ')
        pos += 5
        val appVer = String(raw, pos, 5, Charsets.US_ASCII).trim('\u0000', ' ')
        pos += 5

        var uniqueId: Int? = if (version == 7) {
            ensureBounds(pos, payloadLimit, 4L, "uid(v7)", sourceName)
            val u = bb.getInt(pos)
            pos += 4
            u
        } else {
            null
        }

        ensureBounds(pos, payloadLimit, 4L, "headerLength", sourceName)
        val headerLen = bb.getInt(pos)
        pos += 4
        require(headerLen in 0..MAX_HEADER_FOOTER_BYTES) { "Tamanho de cabeçalho .ird inválido: $headerLen" }
        ensureBounds(pos, payloadLimit, headerLen.toLong(), "headerBytes", sourceName)
        val headerBytes = if (headerLen == 0) {
            ByteArray(0)
        } else {
            val compressedHeader = raw.copyOfRange(pos, pos + headerLen)
            pos += headerLen
            maybeGunzip(compressedHeader)
        }

        ensureBounds(pos, payloadLimit, 4L, "footerLength", sourceName)
        val footerLen = bb.getInt(pos)
        pos += 4
        require(footerLen in 0..MAX_HEADER_FOOTER_BYTES) { "Tamanho de rodapé .ird inválido: $footerLen" }
        ensureBounds(pos, payloadLimit, footerLen.toLong(), "footerBytes", sourceName)
        val footerBytes = if (footerLen == 0) {
            ByteArray(0)
        } else {
            val compressedFooter = raw.copyOfRange(pos, pos + footerLen)
            pos += footerLen
            maybeGunzip(compressedFooter)
        }

        ensureBounds(pos, payloadLimit, 1L, "regionCount", sourceName)
        val regionCount = raw[pos].toInt() and 0xFF
        pos += 1
        ensureBounds(pos, payloadLimit, regionCount.toLong() * 16L, "regionMd5s", sourceName)
        val regionMd5s = ArrayList<ByteArray>(regionCount)
        repeat(regionCount) {
            regionMd5s += raw.copyOfRange(pos, pos + 16)
            pos += 16
        }

        ensureBounds(pos, payloadLimit, 4L, "fileCount", sourceName)
        val fileCount = bb.getInt(pos)
        pos += 4
        require(fileCount in 0..MAX_FILE_HASH_ENTRIES) {
            "Tabela de arquivos .ird inválida ($fileCount)"
        }
        ensureBounds(pos, payloadLimit, fileCount.toLong() * 24L, "fileHashes", sourceName)
        val fileHashes = ArrayList<IrdFileHashEntry>(fileCount)
        repeat(fileCount) {
            val sector = bb.getLong(pos)
            require(sector >= 0L) { "Setor negativo inválido em $sourceName: $sector" }
            val md5 = raw.copyOfRange(pos + 8, pos + 24)
            fileHashes += IrdFileHashEntry(sector, md5)
            pos += 24
        }

        ensureBounds(pos, payloadLimit, 4L, "extraConfig/attachments", sourceName)
        val extraConfig = bb.getShort(pos).toInt() and 0xFFFF
        val attachments = bb.getShort(pos + 2).toInt() and 0xFFFF
        pos += 4

        val pic: ByteArray
        val data1: ByteArray
        val data2: ByteArray
        if (version == 9) {
            ensureBounds(pos, payloadLimit, PIC_FIELD_BYTES.toLong(), "pic", sourceName)
            pic = raw.copyOfRange(pos, pos + PIC_FIELD_BYTES)
            pos += PIC_FIELD_BYTES

            ensureBounds(pos, payloadLimit, DATA_FIELD_BYTES.toLong(), "data1", sourceName)
            data1 = raw.copyOfRange(pos, pos + DATA_FIELD_BYTES)
            pos += DATA_FIELD_BYTES

            ensureBounds(pos, payloadLimit, DATA_FIELD_BYTES.toLong(), "data2", sourceName)
            data2 = raw.copyOfRange(pos, pos + DATA_FIELD_BYTES)
            pos += DATA_FIELD_BYTES
        } else {
            ensureBounds(pos, payloadLimit, DATA_FIELD_BYTES.toLong(), "data1", sourceName)
            data1 = raw.copyOfRange(pos, pos + DATA_FIELD_BYTES)
            pos += DATA_FIELD_BYTES

            ensureBounds(pos, payloadLimit, DATA_FIELD_BYTES.toLong(), "data2", sourceName)
            data2 = raw.copyOfRange(pos, pos + DATA_FIELD_BYTES)
            pos += DATA_FIELD_BYTES

            ensureBounds(pos, payloadLimit, PIC_FIELD_BYTES.toLong(), "pic", sourceName)
            pic = raw.copyOfRange(pos, pos + PIC_FIELD_BYTES)
            pos += PIC_FIELD_BYTES
        }

        if (version >= 8) {
            ensureBounds(pos, payloadLimit, 4L, "uid", sourceName)
            uniqueId = bb.getInt(pos)
            pos += 4
        }

        return IrdDescriptor(
            version = version,
            gameId = gameId,
            gameName = gameName,
            updateVersion = updateVer,
            gameVersion = gameVer,
            appVersion = appVer,
            uniqueId = uniqueId,
            headerBytes = headerBytes,
            footerBytes = footerBytes,
            regionMd5s = regionMd5s,
            fileHashes = fileHashes,
            data1 = data1,
            data2 = data2,
            pic = pic,
            extraConfig = extraConfig,
            attachments = attachments,
            crcValid = crcValid,
        )
    }

    /** Serializa um descritor `.ird` (versões 6–9) com layout fiel à versão, CRC-32 e GZip opcional. */
    fun encode(descriptor: IrdDescriptor, gzipOutput: Boolean = true): ByteArray {
        val version = descriptor.version
        require(version in 6..9) { "Versão .ird não suportada para codificação: $version (suportadas: 6–9)" }
        require(descriptor.data1.size == DATA_FIELD_BYTES) { "Campo data1 deve ter $DATA_FIELD_BYTES bytes" }
        require(descriptor.data2.size == DATA_FIELD_BYTES) { "Campo data2 deve ter $DATA_FIELD_BYTES bytes" }
        require(descriptor.pic.size == PIC_FIELD_BYTES) { "Campo pic deve ter $PIC_FIELD_BYTES bytes" }
        require(descriptor.regionMd5s.size <= 255) { "Quantidade de regiões .ird excede 255 (${descriptor.regionMd5s.size})" }

        val baos = ByteArrayOutputStream()
        fun writeLe16(v: Int) {
            baos.write(v and 0xFF)
            baos.write((v ushr 8) and 0xFF)
        }

        fun writeLe32(v: Int) {
            baos.write(v and 0xFF)
            baos.write((v ushr 8) and 0xFF)
            baos.write((v ushr 16) and 0xFF)
            baos.write((v ushr 24) and 0xFF)
        }

        fun writeLe64(v: Long) {
            for (shift in 0 until 64 step 8) baos.write(((v ushr shift) and 0xFFL).toInt())
        }

        baos.write(MAGIC_BYTES.toByteArray(Charsets.US_ASCII))
        baos.write(version)
        val gid = descriptor.gameId.padEnd(9, ' ').take(9).toByteArray(Charsets.US_ASCII)
        baos.write(gid)
        val nameBytes = truncateUtf8(descriptor.gameName, 255)
        baos.write(nameBytes.size)
        baos.write(nameBytes)
        baos.write(descriptor.updateVersion.padEnd(4, ' ').take(4).toByteArray(Charsets.US_ASCII))
        baos.write(descriptor.gameVersion.padEnd(5, ' ').take(5).toByteArray(Charsets.US_ASCII))
        baos.write(descriptor.appVersion.padEnd(5, ' ').take(5).toByteArray(Charsets.US_ASCII))
        if (version == 7) {
            writeLe32(descriptor.uniqueId ?: 0)
        }

        val gzHeader = if (descriptor.headerBytes.isEmpty()) ByteArray(0) else gzip(descriptor.headerBytes)
        writeLe32(gzHeader.size)
        baos.write(gzHeader)

        val gzFooter = if (descriptor.footerBytes.isEmpty()) ByteArray(0) else gzip(descriptor.footerBytes)
        writeLe32(gzFooter.size)
        baos.write(gzFooter)

        baos.write(descriptor.regionMd5s.size and 0xFF)
        descriptor.regionMd5s.forEach { md5 ->
            require(md5.size == 16) { "MD5 de região deve ter 16 bytes" }
            baos.write(md5)
        }

        writeLe32(descriptor.fileHashes.size)
        for (entry in descriptor.fileHashes) {
            require(entry.sector >= 0L) { "Setor de arquivo .ird não pode ser negativo: ${entry.sector}" }
            require(entry.md5.size == 16) { "MD5 de arquivo deve ter 16 bytes" }
            writeLe64(entry.sector)
            baos.write(entry.md5)
        }

        writeLe16(descriptor.extraConfig)
        writeLe16(descriptor.attachments)

        if (version == 9) {
            baos.write(descriptor.pic)
            baos.write(descriptor.data1)
            baos.write(descriptor.data2)
        } else {
            baos.write(descriptor.data1)
            baos.write(descriptor.data2)
            baos.write(descriptor.pic)
        }

        if (version >= 8) {
            writeLe32(descriptor.uniqueId ?: 0)
        }

        val withoutCrc = baos.toByteArray()
        val crc = CRC32().apply { update(withoutCrc) }.value.toInt()
        val full = ByteArray(withoutCrc.size + 4)
        System.arraycopy(withoutCrc, 0, full, 0, withoutCrc.size)
        full[withoutCrc.size] = (crc and 0xFF).toByte()
        full[withoutCrc.size + 1] = ((crc ushr 8) and 0xFF).toByte()
        full[withoutCrc.size + 2] = ((crc ushr 16) and 0xFF).toByte()
        full[withoutCrc.size + 3] = ((crc ushr 24) and 0xFF).toByte()

        return if (gzipOutput) gzip(full) else full
    }

    private fun ensureBounds(pos: Int, limit: Int, needed: Long, field: String, sourceName: String) {
        if (needed < 0L || pos < 0 || pos.toLong() + needed > limit.toLong()) {
            throw IllegalArgumentException("Campo $field truncado ou fora dos limites em $sourceName")
        }
    }

    private fun truncateUtf8(value: String, maxBytes: Int): ByteArray {
        val full = value.toByteArray(Charsets.UTF_8)
        if (full.size <= maxBytes) return full
        var len = maxBytes
        while (len > 0 && (full[len].toInt() and 0xC0) == 0x80) {
            len--
        }
        return full.copyOf(len)
    }

    private fun maybeGunzip(data: ByteArray): ByteArray =
        if (data.size >= 2 && data[0] == 0x1F.toByte() && data[1] == 0x8B.toByte()) {
            gunzip(data, MAX_HEADER_FOOTER_BYTES)
        } else {
            data
        }

    private fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    private fun gunzip(data: ByteArray, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(32 * 1024)
        GZIPInputStream(ByteArrayInputStream(data)).use { gzis ->
            while (true) {
                val n = gzis.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                if (out.size() > maxBytes) {
                    throw IllegalArgumentException("Stream comprimido do .ird excede limite máximo")
                }
            }
        }
        return out.toByteArray()
    }
}
