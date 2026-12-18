package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.crypto.isSameKeystream
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgExtHeader
import dev.celldroid.core.format.PkgFormatException
import dev.celldroid.core.format.PkgHeader
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.io.CompositeByteSource
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.io.validSlice
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Exceção para caminhos de itens que escapariam da pasta de destino. */
class PkgPathTraversalException(message: String) : SecurityException(message)

/** Item da tabela com nome já descriptografado. */
data class PkgItem(
    val index: Int,
    val entry: PkgItemEntry,
    /** Nome bruto como gravado no pacote (pode começar com `../../`). */
    val rawName: String,
) {
    /** Caminho relativo seguro para extração (ex.: `../../dev_hdd0/x` → `dev_hdd0/x`). */
    val path: String get() = PkgPaths.mapItemPath(rawName)
    val isDirectory: Boolean get() = entry.isDirectory
    val size: Long get() = entry.dataSize
    val isCustomPath: Boolean get() = PkgPaths.isCustomPathName(rawName)
}

/** Regras de mapeamento de caminhos entre pacote e sistema de arquivos. */
object PkgPaths {
    const val CUSTOM_PREFIX = "../../"

    private fun hasDrivePrefix(s: String): Boolean =
        s.length >= 2 && s[1] == ':' && (s[0] in 'A'..'Z' || s[0] in 'a'..'z')

    fun isCustomPathName(name: String): Boolean = name.replace('\\', '/').startsWith("../")

    /** Remove prefixos `../` iniciais e normaliza separadores; rejeita caminhos absolutos e vazios. */
    fun mapItemPath(name: String): String {
        var n = name.replace('\\', '/')
        if (n.indexOf('\u0000') >= 0) throw PkgPathTraversalException("Nome de item contém caractere nulo")
        var prefix = 0
        while (n.startsWith("../", prefix)) prefix += 3
        n = n.substring(prefix)
        if (n.startsWith("/") || hasDrivePrefix(n)) {
            throw PkgPathTraversalException("Caminho absoluto não permitido: $name")
        }
        if (n.split('/').any { it.isEmpty() || it == "." || it == ".." }) throw PkgPathTraversalException("Caminho de item inválido: $name")
        return n
    }

    /** Converte um caminho relativo da pasta para o nome no pacote de Caminho Customizado, sem duplicar `../../`. */
    fun toCustomPackageName(relativePath: String): String {
        val r = relativePath.replace('\\', '/').trimStart('/')
        return if (r.startsWith(CUSTOM_PREFIX)) r else CUSTOM_PREFIX + r
    }

    /** Cache exclusivo do planejamento, antes de criar a primeira pasta. */
    internal class ExtractionPaths(canonicalBase: File) {
        private val base = canonicalBase.toPath()
        private val directories = hashMapOf(base to true)

        fun resolve(relativePath: String, isDirectory: Boolean = false): File {
            val name = relativePath.replace('\\', '/')
            if ('\u0000' in name || name.startsWith('/') || hasDrivePrefix(name) ||
                (".." in name && name.split('/').any { it == ".." })
            ) {
                throw PkgPathTraversalException("Caminho de item inválido: $relativePath")
            }
            val path = base.resolve(name).normalize()
            if (path == base || !path.startsWith(base)) {
                throw PkgPathTraversalException("Item fora da pasta de destino: $relativePath")
            }
            // Uma pasta ausente garante que nenhum dos filhos já existe no disco.
            if (isDirectory) {
                directoryExists(path)
            } else if (directoryExists(path.parent) && !Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                checkExisting(path)
            }
            return path.toFile()
        }

        private fun directoryExists(path: Path): Boolean {
            directories[path]?.let { return it }
            val pending = ArrayList<Path>()
            var current = path
            while (current !in directories) {
                pending.add(current)
                current = current.parent
            }
            var exists = directories.getValue(current)
            for (dir in pending.asReversed()) {
                exists = exists && !Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)
                if (exists) checkExisting(dir)
                directories[dir] = exists
            }
            return exists
        }

        // Rejeita também links quebrados: a abertura para escrita poderia criar o alvo fora da base.
        fun checkExisting(path: Path) {
            if (Files.isSymbolicLink(path) || path.toFile().canonicalFile.toPath() != path ||
                !path.startsWith(base) || path == base
            ) {
                throw PkgPathTraversalException("Destino de extração inseguro: ${path.fileName}")
            }
        }
    }

    /**
     * Resolve [relativePath] dentro de [outDir] garantindo que o caminho canônico resultante
     * permaneça dentro de `outDir.canonicalPath`.
     */
    fun resolveSafely(outDir: File, relativePath: String): File =
        resolveSafelyCanonical(outDir.canonicalFile, relativePath)

    /**
     * Igual a [resolveSafely], mas recebe a pasta base **já canônica** (resolvida uma única vez
     * pelo chamador), evitando `canonicalFile` repetido por item em extrações grandes.
     */
    fun resolveSafelyCanonical(canonicalBase: File, relativePath: String): File {
        val base = canonicalBase
        val target = File(base, relativePath).canonicalFile
        val basePath = base.path
        val ok = target.path == basePath || target.path.startsWith(basePath + File.separator)
        if (!ok || target.path == basePath) {
            throw PkgPathTraversalException("Item tenta escrever fora da pasta de destino: $relativePath")
        }
        return target
    }
}

/**
 * Cifra da área de dados, endereçada por offset relativo ao início dos dados.
 * Debug: keystream SHA-1 com o digest de QA. Finalizado: AES-128-CTR com o RIV do cabeçalho.
 */
class PkgDataCipher(private val header: PkgHeader, private val engine: PkgCryptoEngine) {
    private val qa = header.qaDigest
    private val riv = header.pkgDataRiv
    private val mainKey = if (header.pkgType == PkgConstants.PKG_TYPE_PORTABLE) {
        PkgCryptoConstants.GPKG_KEY_PSP
    } else {
        PkgCryptoConstants.GPKG_KEY_PS3
    }
    private val pspKey = PkgCryptoConstants.GPKG_KEY_PSP

    /** Aplica XOR in-place em [length] bytes que estão no offset relativo [relOffset]. */
    fun xor(relOffset: Long, data: ByteArray, offset: Int = 0, length: Int = data.size - offset, usePspKey: Boolean = false) {
        if (length <= 0) return
        val head = (relOffset and 15L).toInt()
        val block = relOffset ushr 4
        if (head == 0) {
            apply(block, data, offset, length, usePspKey)
            return
        }
        // Primeiro bloco desalinhado
        val n = minOf(16 - head, length)
        val tmp = ByteArray(16)
        System.arraycopy(data, offset, tmp, head, n)
        apply(block, tmp, 0, 16, usePspKey)
        System.arraycopy(tmp, head, data, offset, n)
        if (length > n) apply(block + 1, data, offset + n, length - n, usePspKey)
    }

    /** Aplica XOR a partir da posição atual, preservando posição, limite e marca. */
    fun xorDirect(relOffset: Long, buffer: ByteBuffer, length: Int, usePspKey: Boolean = false) {
        require(relOffset >= 0) { "Offset de dados negativo" }
        require(buffer.isDirect && !buffer.isReadOnly) { "O buffer precisa ser direto e gravável" }
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return

        val view = buffer.duplicate()
        val start = view.position()
        view.limit(start + length)
        val head = (relOffset and 15).toInt()
        var block = relOffset ushr 4
        if (head != 0) {
            val n = minOf(16 - head, length)
            val tmp = ByteArray(16)
            view.get(tmp, head, n)
            apply(block, tmp, 0, tmp.size, usePspKey)
            view.position(start)
            view.put(tmp, head, n)
            block++
        }
        if (!view.hasRemaining()) return
        if (header.isRetail) {
            engine.xorAes128CtrDirect(if (usePspKey) pspKey else mainKey, riv, block, view, view.remaining())
        } else {
            engine.xorDebugKeystreamDirect(qa, block, view, view.remaining())
        }
    }

    /** Chave (Finalizado) ou digest de QA (Padrão) usada para [usePspKey]. */
    internal fun keyOrDigest(usePspKey: Boolean): ByteArray =
        if (header.isRetail) (if (usePspKey) pspKey else mainKey) else qa

    /** IV do AES-128-CTR no Modo Finalizado; `null` no Modo Padrão (keystream SHA-1). */
    internal val ivOrNull: ByteArray? get() = if (header.isRetail) riv else null

    /** `true` se esta cifra e [target] geram o mesmo keystream para as chaves indicadas. */
    fun isIdentityTo(target: PkgDataCipher, srcUsePspKey: Boolean = false, dstUsePspKey: Boolean = false): Boolean =
        isSameKeystream(keyOrDigest(srcUsePspKey), ivOrNull, target.keyOrDigest(dstUsePspKey), target.ivOrNull)

    /**
     * Converte in-place [length] bytes (a partir da posição atual, preservando posição/limite) da
     * cifra deste pacote para a cifra de [target], no mesmo offset relativo [relOffset]. Quando as
     * duas cifras coincidem, retorna sem tocar nos bytes (cópia pura).
     */
    fun xorDualDirect(
        target: PkgDataCipher,
        relOffset: Long,
        buffer: ByteBuffer,
        length: Int,
        srcUsePspKey: Boolean = false,
        dstUsePspKey: Boolean = false,
    ) {
        require(relOffset >= 0) { "Offset de dados negativo" }
        require(buffer.isDirect && !buffer.isReadOnly) { "O buffer precisa ser direto e gravável" }
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0 || isIdentityTo(target, srcUsePspKey, dstUsePspKey)) return

        val view = buffer.duplicate()
        val start = view.position()
        view.limit(start + length)
        val head = (relOffset and 15).toInt()
        var block = relOffset ushr 4
        if (head != 0) {
            val n = minOf(16 - head, length)
            val tmp = ByteArray(16)
            view.get(tmp, head, n)
            apply(block, tmp, 0, tmp.size, srcUsePspKey)
            target.apply(block, tmp, 0, tmp.size, dstUsePspKey)
            view.position(start)
            view.put(tmp, head, n)
            block++
        }
        if (!view.hasRemaining()) return
        engine.xorDualDirect(
            keyOrDigest(srcUsePspKey), ivOrNull,
            target.keyOrDigest(dstUsePspKey), target.ivOrNull,
            block, view, view.remaining(),
        )
    }

    private fun apply(block: Long, data: ByteArray, offset: Int, length: Int, usePspKey: Boolean) {
        if (header.isRetail) {
            engine.xorAes128Ctr(if (usePspKey) pspKey else mainKey, riv, block, data, offset, length)
        } else {
            engine.xorDebugKeystream(qa, block, data, offset, length)
        }
    }
}

/**
 * Leitor estrutural de pacote sobre [SeekableByteSource] (arquivo único ou partes `.666NN`).
 * Lê apenas cabeçalho, metadados e tabela de itens; os dados são lidos sob demanda.
 */
class PkgArchive private constructor(
    val source: SeekableByteSource,
    val header: PkgHeader,
    val headerBytes: ByteArray,
    val extHeader: PkgExtHeader?,
    val metadata: List<PkgMetadataEntry>,
    val items: List<PkgItem>,
    val engine: PkgCryptoEngine,
    private val ownsSource: Boolean,
) : Closeable {
    val cipher = PkgDataCipher(header, engine)

    /** Fim dos metadados TLV. */
    val metadataEnd: Long get() = header.metadataOffset.toLong() + PkgMetadataEntry.encodedLength(metadata)

    /** Bloco de metadados alinhado a 16 bytes (coberto pelos digests do trailer). */
    val metadataBlockEnd: Long get() = (metadataEnd + 15) and 15L.inv()

    val partCount: Int
        get() = (source as? MultiPartPkgSource)?.parts?.size
            ?: (source as? CompositeByteSource)?.parts?.size
            ?: 1

    fun metadataValue(type: Int): PkgMetadataEntry? = metadata.firstOrNull { it.type == type }

    fun findItem(name: String): PkgItem? =
        items.firstOrNull { it.rawName == name } ?: items.firstOrNull { runCatching { it.path }.getOrNull() == name }

    /** Lê e descriptografa [length] bytes do item a partir de [position] (relativo ao item). */
    fun readItemData(item: PkgItem, position: Long, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset) {
        require(validSlice(offset.toLong(), length.toLong(), buffer.size.toLong()))
        require(validSlice(item.entry.dataOffset, item.size, header.dataSize) && validSlice(position, length.toLong(), item.size)) { "Leitura fora do item ${item.rawName}" }
        val rel = item.entry.dataOffset + position
        source.readFullyAt(header.dataOffset + rel, buffer, offset, length)
        cipher.xor(rel, buffer, offset, length, header.isRetail && item.entry.usesPspKey)
    }

    /** Lê na posição atual do buffer direto e avança a posição após o sucesso. */
    fun readItemDataDirect(item: PkgItem, position: Long, buffer: ByteBuffer, length: Int) {
        require(validSlice(item.entry.dataOffset, item.size, header.dataSize) && validSlice(position, length.toLong(), item.size)) {
            "Leitura fora do item ${item.rawName}"
        }
        val rel = item.entry.dataOffset + position
        val view = buffer.duplicate()
        readDirect(header.dataOffset + rel, view, length)
        cipher.xorDirect(rel, buffer, length, item.entry.usesPspKey)
        buffer.position(view.position())
    }

    /** Lê [length] bytes brutos (cifrados) em [position] direto no buffer, avançando `position`. */
    internal fun readDirect(position: Long, buffer: ByteBuffer, length: Int) {
        require(buffer.isDirect && !buffer.isReadOnly) { "O buffer precisa ser direto e gravável" }
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return
        source.readFullyDirectAt(position, buffer, length)
    }

    fun readItemBytes(item: PkgItem, maxBytes: Long = MAX_INLINE_ITEM): ByteArray {
        if (item.size !in 0L..minOf(maxBytes, Int.MAX_VALUE.toLong())) throw IOException("Item ${item.rawName} excede o limite de leitura em memória")
        val out = ByteArray(item.size.toInt())
        readItemData(item, 0, out)
        return out
    }

    fun readItemPrefix(item: PkgItem, maxBytes: Int): ByteArray {
        require(maxBytes >= 0) { "maxBytes negativo: $maxBytes" }
        val toRead = minOf(item.size, maxBytes.toLong()).toInt()
        if (toRead == 0) return ByteArray(0)
        val out = ByteArray(toRead)
        readItemData(item, 0, out)
        return out
    }

    override fun close() {
        if (ownsSource) source.close()
    }

    companion object {
        const val MAX_INLINE_ITEM: Long = 32L * 1024 * 1024
        private const val MAX_NAME = 4096

        /** Teto da leitura agrupada de nomes; layouts esparsos maiores caem na leitura por item. */
        private const val MAX_NAME_REGION = 16L * 1024 * 1024

        private fun decodeName(bytes: ByteArray, offset: Int, size: Int): String {
            var nul = offset
            val end = offset + size
            while (nul < end && bytes[nul] != 0.toByte()) nul++
            return String(bytes, offset, nul - offset, Charsets.UTF_8)
        }

        /**
         * Lê e descriptografa de uma só vez o intervalo `[menor nameOffset, maior nameOffset+nameSize)`
         * quando há mais de um item e o intervalo cabe em [MAX_NAME_REGION]. Os limites de cada item
         * já foram validados contra `dataSize`. Retorna `null` para usar a leitura por item.
         */
        private fun readNameRegion(
            source: SeekableByteSource,
            header: PkgHeader,
            cipher: PkgDataCipher,
            entries: List<PkgItemEntry>,
        ): Pair<Int, ByteArray>? {
            if (entries.size <= 1) return null
            var start = Long.MAX_VALUE
            var end = 0L
            for (e in entries) {
                if (e.nameSize == 0) continue
                start = minOf(start, e.nameOffset.toLong())
                end = maxOf(end, e.nameOffset.toLong() + e.nameSize)
            }
            if (start == Long.MAX_VALUE || end - start > MAX_NAME_REGION || start > Int.MAX_VALUE) return null
            val region = source.readBytesAt(header.dataOffset + start, (end - start).toInt())
            cipher.xor(start, region)
            return start.toInt() to region
        }

        fun open(file: File, engine: PkgCryptoEngine = JvmPkgCryptoEngine()): PkgArchive {
            val src = MultiPartPkgSource.openAuto(file)
            try {
                return open(src, engine, ownsSource = true)
            } catch (t: Throwable) {
                src.close()
                throw t
            }
        }

        fun open(source: SeekableByteSource, engine: PkgCryptoEngine = JvmPkgCryptoEngine(), ownsSource: Boolean = false): PkgArchive {
            if (source.size < PkgConstants.HEADER_SIZE) throw PkgFormatException("Arquivo muito pequeno para ser um pacote")
            val hb = source.readBytesAt(0, PkgConstants.HEADER_SIZE)
            val header = PkgHeader.parse(hb)
            if (!validSlice(header.dataOffset, header.dataSize, source.size)) {
                throw PkgFormatException("Pacote truncado: esperado ${header.totalSize} bytes, encontrado ${source.size}")
            }
            val ext = if (header.hasExtendedHeader) {
                val len = (header.metadataOffset - PkgConstants.HEADER_SIZE).coerceAtMost(0x400)
                PkgExtHeader.parseOrNull(source.readBytesAt(PkgConstants.HEADER_SIZE.toLong(), len))
            } else {
                null
            }
            val metaLimit = (header.dataOffset - header.metadataOffset).coerceIn(0, 64L * 1024).toInt()
            val meta = PkgMetadataEntry.parseAll(source.readBytesAt(header.metadataOffset.toLong(), metaLimit), header.metadataCount)

            val cipher = PkgDataCipher(header, engine)
            val tableLen = header.itemCount * PkgConstants.ITEM_ENTRY_SIZE
            val table = source.readBytesAt(header.dataOffset, tableLen)
            cipher.xor(0, table)
            val entries = ArrayList<PkgItemEntry>(header.itemCount)
            for (i in 0 until header.itemCount) {
                val e = PkgItemEntry.parse(table, i * PkgConstants.ITEM_ENTRY_SIZE)
                if (e.nameSize > MAX_NAME || !validSlice(e.nameOffset.toLong(), e.nameSize.toLong(), header.dataSize)
                ) {
                    throw PkgFormatException("Nome do item $i fora dos limites")
                }
                if (!validSlice(e.dataOffset, e.dataSize, header.dataSize)) {
                    throw PkgFormatException("Dados do item $i fora dos limites")
                }
                entries += e
            }

            // Nomes normalmente são contíguos logo após a tabela: 1 leitura + 1 descriptografia.
            val nameRegion = readNameRegion(source, header, cipher, entries)
            val items = ArrayList<PkgItem>(header.itemCount)
            for ((i, e) in entries.withIndex()) {
                val name = if (e.nameSize == 0) {
                    ""
                } else if (nameRegion != null) {
                    val (regionStart, region) = nameRegion
                    decodeName(region, (e.nameOffset - regionStart).toInt(), e.nameSize)
                } else {
                    val nameBytes = source.readBytesAt(header.dataOffset + e.nameOffset, e.nameSize)
                    cipher.xor(e.nameOffset.toLong(), nameBytes)
                    decodeName(nameBytes, 0, nameBytes.size)
                }
                items += PkgItem(i, e, name)
            }
            return PkgArchive(source, header, hb, ext, meta, items, engine, ownsSource)
        }
    }
}
