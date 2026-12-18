package dev.celldroid.core.format

import dev.celldroid.core.io.validSlice
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PkgFormatException(message: String) : RuntimeException(message)

/** Constantes estruturais do formato de pacote. */
object PkgConstants {
    const val HEADER_SIZE = 0xC0
    const val MAX_ITEM_COUNT = 250_000
    const val ITEM_ENTRY_SIZE = 32
    const val METADATA_TRAILER_SIZE = 0x40
    const val FOOTER_SIZE = 0x60
    const val MAGIC = 0x7F504B47 // "\x7FPKG"
    const val EXT_MAGIC = 0x7F657874 // "\x7Fext"

    const val REVISION_DEBUG = 0x0000
    const val REVISION_RETAIL = 0x8000

    const val PKG_TYPE_CONSOLE = 0x0001
    const val PKG_TYPE_PORTABLE = 0x0002

    const val CONTENT_ID_SIZE = 0x30
}

/** Modo de geração/assinatura do pacote. */
enum class PkgRevision(val raw: Int, val label: String) {
    DEBUG(PkgConstants.REVISION_DEBUG, "Modo Padrão (CFW/HEN)"),
    RETAIL(PkgConstants.REVISION_RETAIL, "Modo Finalizado (HAN/HEN)"),
    UNKNOWN(-1, "Desconhecido");

    companion object {
        fun from(raw: Int): PkgRevision = entries.firstOrNull { it.raw == raw } ?: UNKNOWN
    }
}

enum class PkgPlatform(val raw: Int, val label: String) {
    CONSOLE(PkgConstants.PKG_TYPE_CONSOLE, "Console"),
    PORTABLE(PkgConstants.PKG_TYPE_PORTABLE, "Portátil"),
    UNKNOWN(-1, "Desconhecido");

    companion object {
        fun from(raw: Int): PkgPlatform = entries.firstOrNull { it.raw == raw } ?: UNKNOWN
    }
}

internal fun ByteArray.beInt(pos: Int): Int = ByteBuffer.wrap(this, pos, 4).order(ByteOrder.BIG_ENDIAN).int
internal fun ByteArray.beLong(pos: Int): Long = ByteBuffer.wrap(this, pos, 8).order(ByteOrder.BIG_ENDIAN).long
internal fun ByteArray.beShort(pos: Int): Int = ((this[pos].toInt() and 0xFF) shl 8) or (this[pos + 1].toInt() and 0xFF)
internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/**
 * Cabeçalho principal (0xC0 bytes, big-endian).
 */
data class PkgHeader(
    val revision: Int,
    val pkgType: Int,
    val metadataOffset: Int,
    val metadataCount: Int,
    val headerSize: Int,
    val itemCount: Int,
    val totalSize: Long,
    val dataOffset: Long,
    val dataSize: Long,
    val contentId: String,
    val qaDigest: ByteArray,
    val pkgDataRiv: ByteArray,
    val headerDigestOrCmac: ByteArray = ByteArray(16),
    val headerEcdsa: ByteArray = ByteArray(40),
    val headerSha1Tail: ByteArray = ByteArray(8),
) {
    init {
        require(qaDigest.size == 16) { "qaDigest deve ter 16 bytes" }
        require(pkgDataRiv.size == 16) { "pkgDataRiv deve ter 16 bytes" }
        require(headerDigestOrCmac.size == 16) { "Digest do cabeçalho deve ter 16 bytes" }
        require(headerEcdsa.size == 40) { "Assinatura do cabeçalho deve ter 40 bytes" }
        require(headerSha1Tail.size == 8) { "Cauda SHA-1 do cabeçalho deve ter 8 bytes" }
    }

    val revisionKind: PkgRevision get() = PkgRevision.from(revision)
    val platform: PkgPlatform get() = PkgPlatform.from(pkgType)
    val isRetail: Boolean get() = revision == PkgConstants.REVISION_RETAIL
    val isDebug: Boolean get() = revision == PkgConstants.REVISION_DEBUG
    val hasExtendedHeader: Boolean get() = metadataOffset > PkgConstants.HEADER_SIZE

    /** Tamanho do rodapé implícito: `totalSize - (dataOffset + dataSize)`. */
    val footerSize: Long get() = totalSize - (dataOffset + dataSize)

    /** Primeiros 0x80 bytes (cobertos pelos digests do cabeçalho). */
    fun toBytes0x80(): ByteArray {
        val bb = ByteBuffer.allocate(0x80).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(PkgConstants.MAGIC)
        bb.putShort(revision.toShort())
        bb.putShort(pkgType.toShort())
        bb.putInt(metadataOffset)
        bb.putInt(metadataCount)
        bb.putInt(headerSize)
        bb.putInt(itemCount)
        bb.putLong(totalSize)
        bb.putLong(dataOffset)
        bb.putLong(dataSize)
        val cid = contentId.toByteArray(Charsets.US_ASCII)
        require(cid.size <= PkgConstants.CONTENT_ID_SIZE) { "Content ID excede 48 bytes" }
        bb.put(cid)
        bb.position(0x60)
        bb.put(qaDigest)
        bb.put(pkgDataRiv)
        return bb.array()
    }

    fun toBytes(): ByteArray = toBytes0x80() + headerDigestOrCmac + headerEcdsa + headerSha1Tail

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PkgHeader) return false
        return toBytes().contentEquals(other.toBytes())
    }

    override fun hashCode(): Int = toBytes().contentHashCode()

    companion object {
        fun parse(bytes: ByteArray): PkgHeader {
            if (bytes.size < PkgConstants.HEADER_SIZE) throw PkgFormatException("Cabeçalho incompleto (${bytes.size} bytes)")
            if (bytes.beInt(0) != PkgConstants.MAGIC) throw PkgFormatException("Assinatura de pacote inválida")
            val cidRaw = bytes.copyOfRange(0x30, 0x60)
            val nul = cidRaw.indexOf(0).let { if (it < 0) cidRaw.size else it }
            val h = PkgHeader(
                revision = bytes.beShort(4),
                pkgType = bytes.beShort(6),
                metadataOffset = bytes.beInt(8),
                metadataCount = bytes.beInt(0x0C),
                headerSize = bytes.beInt(0x10),
                itemCount = bytes.beInt(0x14),
                totalSize = bytes.beLong(0x18),
                dataOffset = bytes.beLong(0x20),
                dataSize = bytes.beLong(0x28),
                contentId = String(cidRaw, 0, nul, Charsets.US_ASCII),
                qaDigest = bytes.copyOfRange(0x60, 0x70),
                pkgDataRiv = bytes.copyOfRange(0x70, 0x80),
                headerDigestOrCmac = bytes.copyOfRange(0x80, 0x90),
                headerEcdsa = bytes.copyOfRange(0x90, 0xB8),
                headerSha1Tail = bytes.copyOfRange(0xB8, 0xC0),
            )
            h.validate()
            return h
        }
    }

    fun validate() {
        if (metadataOffset < PkgConstants.HEADER_SIZE) throw PkgFormatException("Offset de metadados inválido: $metadataOffset")
        if (metadataCount < 0 || metadataCount > 1024) throw PkgFormatException("Quantidade de metadados inválida: $metadataCount")
        if (itemCount !in 0..PkgConstants.MAX_ITEM_COUNT) throw PkgFormatException("Quantidade de itens inválida: $itemCount")
        if (dataOffset < metadataOffset || !validSlice(dataOffset, dataSize, totalSize)) {
            throw PkgFormatException("Tamanhos do pacote inconsistentes")
        }
        if (itemCount.toLong() * PkgConstants.ITEM_ENTRY_SIZE > dataSize) {
            throw PkgFormatException("Tabela de itens excede a área de dados")
        }
    }
}

/**
 * Cabeçalho estendido (`\x7Fext`) presente entre 0xC0 e o início dos metadados
 * em alguns pacotes (ex.: lançadores com conteúdo Portátil).
 */
data class PkgExtHeader(
    val unknown1: Int,
    val extHeaderSize: Int,
    val extDataSize: Int,
    val mainAndExtHeadersHmacOffset: Int,
    val metadataHeaderHmacOffset: Int,
    val tailOffset: Long,
    val pkgKeyId: Int,
    val fullHeaderHmacOffset: Int,
    val raw: ByteArray,
) {
    override fun equals(other: Any?): Boolean = other is PkgExtHeader && raw.contentEquals(other.raw)
    override fun hashCode(): Int = raw.contentHashCode()

    companion object {
        /** Lê com segurança; retorna null se não houver assinatura `\x7Fext` ou dados insuficientes. */
        fun parseOrNull(bytes: ByteArray): PkgExtHeader? {
            if (bytes.size < 0x2C || bytes.beInt(0) != PkgConstants.EXT_MAGIC) return null
            return PkgExtHeader(
                unknown1 = bytes.beInt(0x04),
                extHeaderSize = bytes.beInt(0x08),
                extDataSize = bytes.beInt(0x0C),
                mainAndExtHeadersHmacOffset = bytes.beInt(0x10),
                metadataHeaderHmacOffset = bytes.beInt(0x14),
                tailOffset = bytes.beLong(0x18),
                pkgKeyId = bytes.beInt(0x24),
                fullHeaderHmacOffset = bytes.beInt(0x28),
                raw = bytes.clone(),
            )
        }
    }
}

/** Entrada TLV de metadados (big-endian: tipo u32, tamanho u32, valor). */
class PkgMetadataEntry(val type: Int, value: ByteArray) {
    private val raw = value.clone()
    val value: ByteArray get() = raw.clone()
    val size: Int get() = raw.size
    val encodedSize: Int get() = 8 + raw.size

    val intValue: Int? get() = if (raw.size >= 4) raw.beInt(0) else null
    val longValue: Long? get() = if (raw.size >= 8) raw.beLong(0) else null

    val label: String get() = labelFor(type)

    fun encode(): ByteArray = ByteBuffer.allocate(encodedSize).order(ByteOrder.BIG_ENDIAN)
        .putInt(type).putInt(raw.size).put(raw).array()

    fun describeValue(): String = when (type) {
        TYPE_DRM_TYPE -> drmLabel(intValue ?: -1)
        TYPE_CONTENT_TYPE -> contentTypeLabel(intValue ?: -1)
        TYPE_PACKAGE_SIZE -> "${longValue ?: 0} bytes"
        TYPE_TITLE_ID -> String(raw, Charsets.US_ASCII).trimEnd('\u0000')
        TYPE_INSTALL_DIRECTORY -> String(raw, Charsets.UTF_8).trimEnd('\u0000')
        TYPE_PACKAGE_TYPE, TYPE_MAKE_PACKAGE_VERSION -> "0x" + (intValue ?: 0).toUInt().toString(16)
        else -> raw.toHex()
    }

    override fun equals(other: Any?): Boolean = other is PkgMetadataEntry && other.type == type && other.raw.contentEquals(raw)
    override fun hashCode(): Int = type * 31 + raw.contentHashCode()
    override fun toString(): String = "PkgMetadataEntry(0x${type.toString(16)} $label = ${describeValue()})"

    companion object {
        const val TYPE_DRM_TYPE = 0x01
        const val TYPE_CONTENT_TYPE = 0x02
        const val TYPE_PACKAGE_TYPE = 0x03
        const val TYPE_PACKAGE_SIZE = 0x04
        const val TYPE_MAKE_PACKAGE_VERSION = 0x05
        const val TYPE_TITLE_ID = 0x06
        const val TYPE_QA_DIGEST = 0x07
        const val TYPE_APP_VERSION = 0x08
        const val TYPE_CONTENT_FLAGS = 0x09
        const val TYPE_INSTALL_DIRECTORY = 0x0A
        const val TYPE_UNKNOWN_0B = 0x0B
        const val TYPE_UNKNOWN_0C = 0x0C
        const val TYPE_ITEMS_INFO = 0x0D
        const val TYPE_SFO_INFO = 0x0E
        const val TYPE_UNKNOWN_0F = 0x0F
        const val TYPE_UNKNOWN_10 = 0x10

        fun int32(type: Int, value: Int) = PkgMetadataEntry(type, ByteBuffer.allocate(4).putInt(value).array())
        fun int64(type: Int, value: Long) = PkgMetadataEntry(type, ByteBuffer.allocate(8).putLong(value).array())

        fun labelFor(type: Int): String = when (type) {
            TYPE_DRM_TYPE -> "Tipo de proteção"
            TYPE_CONTENT_TYPE -> "Tipo de conteúdo"
            TYPE_PACKAGE_TYPE -> "Tipo de pacote"
            TYPE_PACKAGE_SIZE -> "Tamanho dos dados"
            TYPE_MAKE_PACKAGE_VERSION -> "Versão do empacotador"
            TYPE_TITLE_ID -> "ID do título"
            TYPE_QA_DIGEST -> "Digest de QA"
            TYPE_APP_VERSION -> "Versão do sistema/app"
            TYPE_CONTENT_FLAGS -> "Flags de conteúdo"
            TYPE_INSTALL_DIRECTORY -> "Pasta de instalação"
            TYPE_ITEMS_INFO -> "Informações dos itens"
            TYPE_SFO_INFO -> "Informações de parâmetros"
            else -> "Campo 0x${type.toString(16)}"
        }

        fun drmLabel(v: Int): String = when (v) {
            1 -> "Rede (licença online)"
            2 -> "Local (licença offline)"
            3 -> "Livre (sem licença)"
            4 -> "Portátil"
            0x0D -> "Livre (Portátil)"
            0x0E -> "Livre (ativação)"
            else -> "Desconhecido (0x${v.toString(16)})"
        }

        fun contentTypeLabel(v: Int): String = when (v) {
            0x04 -> "Dados de jogo"
            0x05 -> "Jogo / aplicativo (Console)"
            0x06 -> "Clássico 1"
            0x07 -> "Portátil"
            0x09 -> "Tema / instalação personalizada"
            0x0A -> "Widget"
            0x0B -> "Licença"
            0x0C -> "Pacote de vídeo"
            0x0D -> "Tema"
            0x0E -> "Portátil (mini)"
            0x0F -> "Portátil (remaster)"
            0x10 -> "Avatar"
            0x14 -> "Clássico 2"
            0x15 -> "Aplicativo"
            0x16 -> "Vídeo"
            0x19 -> "TV na web"
            else -> "Desconhecido (0x${v.toString(16)})"
        }

        /** Lê [count] entradas TLV a partir de [bytes]. */
        fun parseAll(bytes: ByteArray, count: Int): List<PkgMetadataEntry> {
            if (count !in 0..1024) throw PkgFormatException("Quantidade de metadados inválida")
            val list = ArrayList<PkgMetadataEntry>(count)
            var pos = 0
            repeat(count) {
                if (!validSlice(pos.toLong(), 8, bytes.size.toLong())) throw PkgFormatException("Metadados truncados (entrada ${list.size})")
                val type = bytes.beInt(pos)
                val len = bytes.beInt(pos + 4)
                if (!validSlice(pos + 8L, len.toLong(), bytes.size.toLong())) throw PkgFormatException("Tamanho de metadado inválido ($len)")
                list += PkgMetadataEntry(type, bytes.copyOfRange(pos + 8, pos + 8 + len))
                pos += 8 + len
            }
            return list
        }

        fun encodedLength(entries: List<PkgMetadataEntry>): Int = entries.sumOf { it.encodedSize }
    }
}

/** Entrada da tabela de itens (32 bytes, big-endian). */
data class PkgItemEntry(
    val nameOffset: Int,
    val nameSize: Int,
    val dataOffset: Long,
    val dataSize: Long,
    val flags: Int,
    val padding: Int = 0,
) {
    val type: Int get() = flags and 0xFF
    val isDirectory: Boolean get() = type == TYPE_DIRECTORY || type == TYPE_DIRECTORY_ALT
    val isRegularFile: Boolean get() = !isDirectory
    val isNpdrmSelf: Boolean get() = type == TYPE_NPDRM_SELF
    val isNpdrmEdat: Boolean get() = type == TYPE_NPDRM_EDAT
    val isOverwrite: Boolean get() = (flags and FLAG_OVERWRITE) != 0
    val usesPspKey: Boolean get() = (flags and 0xF0000000.toInt()) == 0x90000000.toInt()

    fun encode(): ByteArray = ByteBuffer.allocate(PkgConstants.ITEM_ENTRY_SIZE).order(ByteOrder.BIG_ENDIAN)
        .putInt(nameOffset).putInt(nameSize).putLong(dataOffset).putLong(dataSize).putInt(flags).putInt(padding).array()

    companion object {
        const val TYPE_NPDRM_SELF = 0x01
        const val TYPE_NPDRM_EDAT = 0x02
        const val TYPE_REGULAR = 0x03
        const val TYPE_DIRECTORY = 0x04
        const val TYPE_DIRECTORY_ALT = 0x12
        const val FLAG_OVERWRITE = 0x80000000.toInt()
        const val FLAG_PSP = 0x10000000

        const val DEFAULT_FILE_FLAGS = FLAG_OVERWRITE or TYPE_REGULAR
        const val DEFAULT_DIRECTORY_FLAGS = FLAG_OVERWRITE or TYPE_DIRECTORY
        const val DEFAULT_SELF_FLAGS = FLAG_OVERWRITE or TYPE_NPDRM_SELF
        const val DEFAULT_EDAT_FLAGS = FLAG_OVERWRITE or TYPE_NPDRM_EDAT

        /** Mesmo critério de [PkgItemEntry.usesPspKey], sem instanciar uma entrada. */
        fun usesPspKey(flags: Int): Boolean = (flags and 0xF0000000.toInt()) == 0x90000000.toInt()

        /** Codifica uma entrada direto em [out] (32 bytes big-endian na posição atual). */
        fun encodeInto(out: ByteBuffer, nameOffset: Int, nameSize: Int, dataOffset: Long, dataSize: Long, flags: Int, padding: Int = 0) {
            out.putInt(nameOffset).putInt(nameSize).putLong(dataOffset).putLong(dataSize).putInt(flags).putInt(padding)
        }

        fun parse(bytes: ByteArray, offset: Int = 0): PkgItemEntry = PkgItemEntry(
            nameOffset = bytes.beInt(offset),
            nameSize = bytes.beInt(offset + 4),
            dataOffset = bytes.beLong(offset + 8),
            dataSize = bytes.beLong(offset + 16),
            flags = bytes.beInt(offset + 24),
            padding = bytes.beInt(offset + 28),
        )
    }
}

/**
 * Rodapé: 96 bytes no formato padrão (CMAC 16 + ECDSA 40 + SHA-1[12..20] 8 + SHA-1 20 + 12 de preenchimento),
 * ou tamanho variável `totalSize - (dataOffset + dataSize)` em pacotes estendidos.
 * Os campos estruturados referem-se sempre aos últimos 0x60 bytes.
 */
class PkgFooter(raw: ByteArray) {
    private val bytes = raw.clone()
    val raw: ByteArray get() = bytes.clone()
    val size: Int get() = bytes.size
    val isStandard: Boolean get() = bytes.size == PkgConstants.FOOTER_SIZE
    private val base: Int get() = bytes.size - PkgConstants.FOOTER_SIZE

    val hasStructuredTail: Boolean get() = bytes.size >= PkgConstants.FOOTER_SIZE

    val cmac: ByteArray get() = slice(0x00, 0x10)
    val ecdsa: ByteArray get() = slice(0x10, 0x38)
    val sha1Tail: ByteArray get() = slice(0x38, 0x40)
    val fileSha1: ByteArray get() = slice(0x40, 0x54)
    val padding: ByteArray get() = slice(0x54, 0x60)

    private fun slice(from: Int, to: Int): ByteArray =
        if (hasStructuredTail) bytes.copyOfRange(base + from, base + to) else ByteArray(to - from)

    val isAllZero: Boolean get() = bytes.all { it == 0.toByte() }

    override fun equals(other: Any?): Boolean = other is PkgFooter && other.bytes.contentEquals(bytes)
    override fun hashCode(): Int = bytes.contentHashCode()

    companion object {
        fun build(cmac: ByteArray, ecdsa: ByteArray, sha1Tail: ByteArray, fileSha1: ByteArray): PkgFooter {
            require(cmac.size == 16 && ecdsa.size == 40 && sha1Tail.size == 8 && fileSha1.size == 20)
            return PkgFooter(cmac + ecdsa + sha1Tail + fileSha1 + ByteArray(12))
        }
    }
}
