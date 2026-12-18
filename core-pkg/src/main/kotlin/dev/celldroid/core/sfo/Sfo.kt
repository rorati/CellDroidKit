package dev.celldroid.core.sfo

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Formatos de valor do arquivo de parâmetros (SFO). */
object SfoFormat {
    /** String UTF-8 sem terminador nulo. */
    const val UTF8_SPECIAL = 0x0004

    /** String UTF-8 terminada em nulo. */
    const val UTF8 = 0x0204

    /** Inteiro 32 bits little-endian. */
    const val INT32 = 0x0404

    fun isKnown(format: Int): Boolean = format == UTF8_SPECIAL || format == UTF8 || format == INT32
}

class SfoFormatException(message: String) : RuntimeException(message)

/**
 * Entrada do SFO. [data] contém exatamente os `len` bytes válidos (para UTF8 inclui o nulo final).
 * [maxLength] é o espaço reservado no arquivo (sempre >= tamanho de [data]).
 */
class SfoEntry(
    val key: String,
    val format: Int,
    data: ByteArray,
    maxLength: Int = data.size,
    slack: ByteArray? = null,
) {
    private val raw: ByteArray = data.clone()

    /** Bytes originais entre `len` e `maxLen` (preservados para regravação fiel; não entram em equals). */
    internal val slack: ByteArray? = slack?.clone()
    val data: ByteArray get() = raw.clone()
    val length: Int get() = raw.size
    val maxLength: Int = maxOf(maxLength, raw.size)

    init {
        require(key.isNotEmpty()) { "Chave SFO vazia" }
        require(key.all { it.code in 0x20..0x7E }) { "Chave SFO inválida: $key" }
    }

    val isString: Boolean get() = format == SfoFormat.UTF8 || format == SfoFormat.UTF8_SPECIAL
    val isInt: Boolean get() = format == SfoFormat.INT32

    val stringValue: String?
        get() {
            if (!isString) return null
            var end = raw.size
            val nul = raw.indexOf(0)
            if (nul >= 0) end = nul
            return String(raw, 0, end, Charsets.UTF_8)
        }

    val intValue: Int?
        get() = if (isInt && raw.size >= 4) ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).int else null

    fun copy(maxLength: Int = this.maxLength): SfoEntry = SfoEntry(key, format, raw, maxLength, slack)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SfoEntry) return false
        return key == other.key && format == other.format && maxLength == other.maxLength && raw.contentEquals(other.raw)
    }

    override fun hashCode(): Int = ((key.hashCode() * 31 + format) * 31 + maxLength) * 31 + raw.contentHashCode()

    override fun toString(): String = "SfoEntry($key, fmt=0x${format.toString(16)}, len=$length, max=$maxLength, " +
        "valor=${stringValue ?: intValue})"

    companion object {
        /** Cria uma string UTF-8 terminada em nulo. [maxLength] padrão: alinhado a 4 bytes. */
        fun string(key: String, value: String, maxLength: Int = 0): SfoEntry {
            val bytes = value.toByteArray(Charsets.UTF_8) + 0
            val max = maxOf(maxLength, align4(bytes.size))
            return SfoEntry(key, SfoFormat.UTF8, bytes, max)
        }

        fun int32(key: String, value: Int): SfoEntry {
            val bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
            return SfoEntry(key, SfoFormat.INT32, bytes, 4)
        }

        internal fun align4(v: Int): Int = (v + 3) and 3.inv()
    }
}

/** Documento SFO imutável. */
class SfoDocument(entries: List<SfoEntry>, val formatVersion: Int = DEFAULT_VERSION) {
    val entries: List<SfoEntry> = entries.toList()

    init {
        val dup = this.entries.groupBy { it.key }.filterValues { it.size > 1 }.keys
        require(dup.isEmpty()) { "Chaves SFO duplicadas: $dup" }
    }

    operator fun get(key: String): SfoEntry? = entries.firstOrNull { it.key == key }
    fun getString(key: String): String? = get(key)?.stringValue
    fun getInt(key: String): Int? = get(key)?.intValue
    val keys: List<String> get() = entries.map { it.key }

    val title: String? get() = getString("TITLE")
    val titleId: String? get() = getString("TITLE_ID")
    val category: String? get() = getString("CATEGORY")
    val appVer: String? get() = getString("APP_VER")
    val version: String? get() = getString("VERSION")
    val systemVer: String? get() = getString("PS3_SYSTEM_VER") ?: getString("PSP_SYSTEM_VER")
    val parentalLevel: Int? get() = getInt("PARENTAL_LEVEL")
    val resolution: Int? get() = getInt("RESOLUTION")
    val soundFormat: Int? get() = getInt("SOUND_FORMAT")
    val attribute: Int? get() = getInt("ATTRIBUTE")

    /** Retorna uma cópia com a entrada inserida ou substituída (mantendo `maxLength` existente se couber). */
    fun with(entry: SfoEntry): SfoDocument {
        val old = get(entry.key)
        val adjusted = if (old != null && old.maxLength >= entry.length) entry.copy(maxOf(entry.maxLength, old.maxLength)) else entry
        val list = entries.filter { it.key != entry.key } + adjusted
        return SfoDocument(list, formatVersion)
    }

    fun withString(key: String, value: String): SfoDocument = with(SfoEntry.string(key, value))
    fun withInt(key: String, value: Int): SfoDocument = with(SfoEntry.int32(key, value))
    fun without(key: String): SfoDocument = SfoDocument(entries.filter { it.key != key }, formatVersion)

    override fun equals(other: Any?): Boolean =
        other is SfoDocument && other.formatVersion == formatVersion && other.entries.sortedBy { it.key } == entries.sortedBy { it.key }

    override fun hashCode(): Int = entries.sortedBy { it.key }.hashCode() * 31 + formatVersion

    companion object {
        const val DEFAULT_VERSION = 0x0101
    }
}

/** Leitor do formato SFO (`\0PSF`, little-endian). */
object SfoParser {
    private const val MAGIC = 0x46535000 // "\0PSF" lido como LE

    fun parse(bytes: ByteArray): SfoDocument {
        if (bytes.size < 20) throw SfoFormatException("Arquivo de parâmetros muito curto (${bytes.size} bytes)")
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(0) != MAGIC) throw SfoFormatException("Assinatura do arquivo de parâmetros inválida")
        val version = bb.getInt(4)
        val keyStart = bb.getInt(8)
        val dataStart = bb.getInt(12)
        val count = bb.getInt(16)
        if (count < 0 || count > 4096) throw SfoFormatException("Quantidade de entradas inválida: $count")
        if (20L + count * 16L > bytes.size || keyStart < 0 || keyStart > bytes.size || dataStart < 0 || dataStart > bytes.size) {
            throw SfoFormatException("Tabelas fora dos limites do arquivo")
        }
        val list = ArrayList<SfoEntry>(count)
        for (i in 0 until count) {
            val base = 20 + i * 16
            val keyOff = bb.getShort(base).toInt() and 0xFFFF
            val fmt = bb.getShort(base + 2).toInt() and 0xFFFF
            val len = bb.getInt(base + 4)
            val maxLen = bb.getInt(base + 8)
            val dataOff = bb.getInt(base + 12)
            val kPos = keyStart + keyOff
            if (kPos >= bytes.size) throw SfoFormatException("Chave da entrada $i fora dos limites")
            var kEnd = kPos
            while (kEnd < bytes.size && bytes[kEnd] != 0.toByte()) kEnd++
            val key = String(bytes, kPos, kEnd - kPos, Charsets.US_ASCII)
            if (len < 0 || maxLen < 0 || len > maxLen) throw SfoFormatException("Tamanhos inválidos em $key")
            val dPos = dataStart.toLong() + dataOff
            if (dPos < 0 || dPos + len > bytes.size) throw SfoFormatException("Valor de $key fora dos limites")
            val slackEnd = minOf(dPos + maxLen, bytes.size.toLong()).toInt()
            val slack = bytes.copyOfRange(dPos.toInt() + len, slackEnd)
            list += SfoEntry(key, fmt, bytes.copyOfRange(dPos.toInt(), dPos.toInt() + len), maxLen, slack.takeIf { sl -> sl.any { it != 0.toByte() } })
        }
        return SfoDocument(list, version)
    }
}

/** Gravador SFO: chaves em ordem lexicográfica, `maxLen >= len` e alinhamento de 4 bytes. */
object SfoWriter {
    fun write(doc: SfoDocument): ByteArray {
        val sorted = doc.entries.sortedWith { a, b -> compareBytes(a.key, b.key) }
        val keyBytes = sorted.map { it.key.toByteArray(Charsets.US_ASCII) }
        val keyTableRaw = keyBytes.sumOf { it.size + 1 }
        val keyTableSize = SfoEntry.align4(keyTableRaw)
        val maxLens = sorted.map { SfoEntry.align4(maxOf(it.maxLength, it.length)) }
        val dataSize = maxLens.sum()
        val keyStart = 20 + sorted.size * 16
        val dataStart = keyStart + keyTableSize
        val out = ByteBuffer.allocate(dataStart + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        out.put(0, 0).put(1, 'P'.code.toByte()).put(2, 'S'.code.toByte()).put(3, 'F'.code.toByte())
        out.putInt(4, doc.formatVersion)
        out.putInt(8, keyStart)
        out.putInt(12, dataStart)
        out.putInt(16, sorted.size)
        var keyOff = 0
        var dataOff = 0
        for ((i, e) in sorted.withIndex()) {
            require(keyOff <= 0xFFFF) { "Tabela de chaves excede 64 KiB" }
            val base = 20 + i * 16
            out.putShort(base, keyOff.toShort())
            out.putShort(base + 2, e.format.toShort())
            out.putInt(base + 4, e.length)
            out.putInt(base + 8, maxLens[i])
            out.putInt(base + 12, dataOff)
            val kb = keyBytes[i]
            for (j in kb.indices) out.put(keyStart + keyOff + j, kb[j])
            keyOff += kb.size + 1
            val d = e.data
            for (j in d.indices) out.put(dataStart + dataOff + j, d[j])
            e.slack?.let { sl ->
                val room = maxLens[i] - d.size
                for (j in 0 until minOf(room, sl.size)) out.put(dataStart + dataOff + d.size + j, sl[j])
            }
            dataOff += maxLens[i]
        }
        return out.array()
    }

    private fun compareBytes(a: String, b: String): Int {
        val x = a.toByteArray(Charsets.US_ASCII)
        val y = b.toByteArray(Charsets.US_ASCII)
        for (i in 0 until minOf(x.size, y.size)) {
            val c = (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
            if (c != 0) return c
        }
        return x.size - y.size
    }
}

/** Descrições amigáveis (pt-BR) de chaves e categorias do arquivo de parâmetros. */
object SfoCatalog {
    private val keyLabels = mapOf(
        "TITLE" to "Título",
        "TITLE_ID" to "ID do título",
        "CATEGORY" to "Categoria",
        "APP_VER" to "Versão do aplicativo",
        "VERSION" to "Versão do conteúdo",
        "PS3_SYSTEM_VER" to "Firmware mínimo do Console",
        "PSP_SYSTEM_VER" to "Firmware mínimo (Portátil)",
        "PARENTAL_LEVEL" to "Controle parental",
        "RESOLUTION" to "Resoluções suportadas",
        "SOUND_FORMAT" to "Formatos de áudio",
        "ATTRIBUTE" to "Atributos",
        "BOOTABLE" to "Inicializável",
        "LICENSE" to "Licença",
        "CONTENT_ID" to "ID do conteúdo",
        "DETAIL" to "Detalhes",
        "SUB_TITLE" to "Subtítulo",
        "SAVEDATA_DIRECTORY" to "Pasta de dados salvos",
        "REGION_DENY" to "Regiões bloqueadas",
        "NP_COMMUNICATION_ID" to "ID de comunicação online",
        "TARGET_APP_VER" to "Versão alvo do aplicativo",
        "PARAMS" to "Parâmetros",
        "PARAMS2" to "Parâmetros adicionais",
    )

    private val categoryLabels = mapOf(
        "HG" to "Jogo/aplicativo instalado no HD (Console)",
        "DG" to "Jogo em disco (Console)",
        "GD" to "Dados de jogo / atualização",
        "AP" to "Aplicativo",
        "AM" to "Aplicativo de música",
        "AV" to "Aplicativo de vídeo",
        "AT" to "Aplicativo de TV",
        "CB" to "Rede / navegador",
        "AS" to "Armazenamento / utilitário",
        "HM" to "Aplicativo do menu inicial",
        "SF" to "Ferramenta de sistema",
        "SD" to "Dados salvos",
        "IP" to "Pacote de instalação",
        "2P" to "Jogo Clássico 2",
        "2G" to "Jogo Clássico 2 (dados)",
        "2D" to "Dados salvos Clássico 2",
        "1P" to "Jogo Clássico 1",
        "MN" to "Mini jogo (Portátil)",
        "PE" to "Jogo Portátil",
        "PP" to "Jogo Portátil",
        "WT" to "Tema / papel de parede",
        "XR" to "Conteúdo de sistema",
    )

    fun keyLabel(key: String): String =
        keyLabels[key] ?: if (key.startsWith("TITLE_")) "Título (idioma ${key.removePrefix("TITLE_")})" else key

    fun categoryLabel(category: String?): String =
        if (category.isNullOrEmpty()) "Desconhecida" else categoryLabels[category] ?: "Categoria $category"

    fun formatLabel(format: Int): String = when (format) {
        SfoFormat.UTF8 -> "Texto"
        SfoFormat.UTF8_SPECIAL -> "Texto (especial)"
        SfoFormat.INT32 -> "Inteiro"
        else -> "Formato 0x${format.toString(16)}"
    }

    data class SfoBitFlag(
        val bit: Int,
        val label: String,
    )

    val RESOLUTION_FLAGS: List<SfoBitFlag> = listOf(
        SfoBitFlag(1 shl 0, "480p"),
        SfoBitFlag(1 shl 1, "576p"),
        SfoBitFlag(1 shl 2, "720p"),
        SfoBitFlag(1 shl 3, "1080p"),
        SfoBitFlag(1 shl 4, "480p 16:9"),
        SfoBitFlag(1 shl 5, "576p 16:9"),
    )

    val SOUND_FORMAT_FLAGS: List<SfoBitFlag> = listOf(
        SfoBitFlag(1 shl 0, "LPCM 2.0"),
        SfoBitFlag(1 shl 1, "Bitstream 5.1 (codec A)"),
        SfoBitFlag(1 shl 2, "LPCM 5.1"),
        SfoBitFlag(1 shl 4, "LPCM 7.1"),
        SfoBitFlag(1 shl 8, "Bitstream 5.1 (codec B)"),
    )

    val ATTRIBUTE_FLAGS: List<SfoBitFlag> = listOf(
        SfoBitFlag(1 shl 0, "Menu inicial com ícone"),
        SfoBitFlag(1 shl 1, "Menu interno / modo estendido"),
        SfoBitFlag(1 shl 2, "Tela inicial personalizada"),
        SfoBitFlag(1 shl 3, "Saída de vídeo padrão"),
        SfoBitFlag(1 shl 4, "Controle remoto habilitado"),
        SfoBitFlag(1 shl 5, "Suspensão automática"),
        SfoBitFlag(1 shl 6, "Reprodução em disco / rede"),
        SfoBitFlag(1 shl 7, "Captura de tela / álbum"),
    )

    fun resolutionLabels(mask: Int?): List<String> {
        if (mask == null) return emptyList()
        return RESOLUTION_FLAGS.filter { mask and it.bit != 0 }.map { it.label }
    }

    fun soundFormatLabels(mask: Int?): List<String> {
        if (mask == null) return emptyList()
        return SOUND_FORMAT_FLAGS.filter { mask and it.bit != 0 }.map { it.label }
    }

    fun attributeLabels(mask: Int?): List<String> {
        if (mask == null) return emptyList()
        return ATTRIBUTE_FLAGS.filter { mask and it.bit != 0 }.map { it.label }
    }
}
