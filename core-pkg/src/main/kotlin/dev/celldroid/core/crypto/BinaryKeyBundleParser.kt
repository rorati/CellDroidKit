package dev.celldroid.core.crypto

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipInputStream
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.inputstream.ZipInputStream as Zip4jInputStream
import net.lingala.zip4j.model.LocalFileHeader
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.AesVersion
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZipFile
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel

/**
 * Acumulador de bytes que zera buffers antigos ao redimensionar e ao encerrar,
 * evitando resíduos em memória de material sensível.
 */
class ZeroingByteAccumulator(initialCapacity: Int = 4096) : AutoCloseable {
    private var buf = ByteArray(initialCapacity.coerceAtLeast(16))
    private var count = 0

    val size: Int get() = count

    fun write(src: ByteArray, offset: Int = 0, length: Int = src.size - offset) {
        if (length <= 0) return
        ensureCapacity(count + length)
        src.copyInto(buf, destinationOffset = count, startIndex = offset, endIndex = offset + length)
        count += length
    }

    fun toByteArray(): ByteArray = buf.copyOf(count)

    fun clear() {
        buf.fill(0)
        count = 0
    }

    override fun close() = clear()

    private fun ensureCapacity(needed: Int) {
        if (needed <= buf.size) return
        var nextSize = buf.size
        while (nextSize < needed) {
            nextSize = if (nextSize > Int.MAX_VALUE / 2) needed else nextSize * 2
        }
        val old = buf
        buf = old.copyOf(nextSize)
        old.fill(0)
    }
}

/**
 * Resultado unificado da importação de um pacote `.zip`, `.7z` ou pasta contendo chaves
 * gerais (`SELF`/`NPDRM`/`EDAT`/curvas) e/ou configurações opcionais do Save Tools.
 */
class UnifiedKeyBundle(
    val mainKeys: UserKeySet? = null,
    val saveGlobalConfPayloads: List<ByteArray> = emptyList(),
    val saveGamesConfPayloads: List<ByteArray> = emptyList(),
    val saveGameKeysPayloads: List<ByteArray> = emptyList(),
    val saveBatchFormatPayloads: List<ByteArray> = emptyList(),
    val saveActDatBytes: ByteArray? = null,
) : AutoCloseable {
    fun hasSavePayloads(): Boolean =
        saveGlobalConfPayloads.isNotEmpty() ||
            saveGamesConfPayloads.isNotEmpty() ||
            saveGameKeysPayloads.isNotEmpty() ||
            saveBatchFormatPayloads.isNotEmpty() ||
            saveActDatBytes != null

    fun savePayloadCount(): Int =
        saveGlobalConfPayloads.size +
            saveGamesConfPayloads.size +
            saveGameKeysPayloads.size +
            saveBatchFormatPayloads.size +
            (if (saveActDatBytes != null) 1 else 0)

    fun isEmpty(): Boolean {
        val hasMain = mainKeys != null && (mainKeys.status().hasKeys || mainKeys.curves.isNotEmpty())
        return !hasMain && !hasSavePayloads()
    }

    /**
     * Decodifica transitoriamente um payload UTF-8 sem retê-lo no bundle.
     * Deve ser chamado dentro de `.use { ... }`.
     */
    inline fun <R> withDecodedUtf8(payload: ByteArray, block: (String) -> R): R =
        block(String(payload, StandardCharsets.UTF_8))

    fun clear() {
        mainKeys?.clear()
        saveGlobalConfPayloads.forEach { it.fill(0) }
        saveGamesConfPayloads.forEach { it.fill(0) }
        saveGameKeysPayloads.forEach { it.fill(0) }
        saveBatchFormatPayloads.forEach { it.fill(0) }
        saveActDatBytes?.fill(0)
    }

    override fun close() = clear()
}

/**
 * Parser clean-room para pacotes binários/unificados de chaves e tabelas de curvas elípticas fornecidos
 * localmente pelo usuário (diretório solto, `.zip` ou `.7z`). Não embute nenhuma chave real e
 * zera buffers intermediários em `finally`.
 */
object BinaryKeyBundleParser {
    const val DEFAULT_ARCHIVE_PASSWORD = "celldroidk"
    const val MAX_DIRECTORY_DEPTH = 5
    const val MAX_ENTRY_COUNT = 512
    const val MAX_SINGLE_FILE_BYTES = 4 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 16 * 1024 * 1024
    const val MAX_ACT_DAT_BYTES = 64 * 1024
    const val CURVE_RECORD_BYTES = 121
    const val MAX_CURVE_RECORDS = 64
    const val STANDARD_CURVES_TABLE_BYTES = MAX_CURVE_RECORDS * CURVE_RECORD_BYTES
    private const val MAX_SEVENZ_MEMORY_KB = 64 * 1024
    private const val WINZIP_AES_COMPRESSION_METHOD = 99
    private const val WINZIP_AES_EXTRA_HEADER_ID = 0x9901
    private const val WINZIP_AES_EXTRA_DATA_BYTES = 7
    private const val WINZIP_AES_VENDOR_ID = "AE"
    private const val ZIPCRYPTO_HEADER_BYTES = 12L
    private const val WINZIP_AES_VERIFIER_AND_MAC_BYTES = 12L

    private val ENTRY_FILE_REGEX = Regex(
        """^([A-Za-z0-9_]+)-(key|iv|pub|priv|ctype)-([0-9A-Fa-f]{1,8})$""",
        RegexOption.IGNORE_CASE,
    )
    private val VALID_PUB_SIZES = setOf(40, 42, 48, 64)

    fun isZipMagic(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()

    fun isSevenZipMagic(bytes: ByteArray): Boolean =
        bytes.size >= 6 &&
            bytes[0] == 0x37.toByte() &&
            bytes[1] == 0x7A.toByte() &&
            bytes[2] == 0xBC.toByte() &&
            bytes[3] == 0xAF.toByte() &&
            bytes[4] == 0x27.toByte() &&
            bytes[5] == 0x1C.toByte()

    fun isBinaryCurveTableCandidate(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        if (looksLikeTextCurveTable(bytes)) return false
        if (bytes.size % CURVE_RECORD_BYTES != 0) return false
        val records = bytes.size / CURVE_RECORD_BYTES
        if (records !in 1..MAX_CURVE_RECORDS) return false
        return bytes.any { b ->
            val u = b.toInt() and 0xFF
            u < 9 || u in 14..31 || u >= 0x7F
        }
    }

    fun isRecognizedEntryFileName(leafName: String): Boolean {
        if (leafName.isBlank()) return false
        return leafName.equals("curves", ignoreCase = true) ||
            leafName.equals("ldr_curves", ignoreCase = true) ||
            ENTRY_FILE_REGEX.matches(leafName)
    }

    fun isRecognizedUnifiedEntryFileName(leafName: String): Boolean {
        val clean = leafName.trim()
        if (clean.isEmpty() || clean.startsWith("._")) return false
        if (isRecognizedEntryFileName(clean)) return true
        val lower = clean.lowercase(Locale.ROOT)
        return lower == "global.conf" ||
            lower == "games.conf" ||
            lower == "gamekeys.txt" ||
            lower == "act.dat" ||
            lower == "keys" ||
            lower.endsWith(".keys") ||
            lower.endsWith(".txt") ||
            lower.endsWith(".ini") ||
            lower.endsWith(".cfg")
    }

    fun parseCurvesBinary(rawBytes: ByteArray): Map<Int, EcCurveParams> {
        if (rawBytes.isEmpty() || rawBytes.size % CURVE_RECORD_BYTES != 0) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Tabela binária de curvas com tamanho inválido.",
            )
        }
        val count = rawBytes.size / CURVE_RECORD_BYTES
        if (count !in 1..MAX_CURVE_RECORDS) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Quantidade de registros de curvas fora do limite.",
            )
        }

        val plainAttempt = tryDecodeCurvesTable(rawBytes, count, xorMask = 0x00)
        if (plainAttempt.isNotEmpty()) return plainAttempt

        val xorAttempt = tryDecodeCurvesTable(rawBytes, count, xorMask = 0xFF)
        if (xorAttempt.isNotEmpty()) return xorAttempt

        throw KeyParseException(
            kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
            message = "Nenhuma curva elíptica válida encontrada na tabela binária.",
        )
    }

    fun parseBinaryEntries(entries: Map<String, ByteArray>): UserKeySet {
        if (entries.size > MAX_ENTRY_COUNT) {
            throw KeyParseException(
                kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                message = "Pacote excede o limite de $MAX_ENTRY_COUNT arquivos.",
            )
        }

        var totalBytes = 0L
        val curves = LinkedHashMap<Int, EcCurveParams>()
        val groups = LinkedHashMap<String, BinaryKeyAccumulator>()

        try {
            for ((rawPath, rawBytes) in entries) {
                if (rawBytes.size > MAX_SINGLE_FILE_BYTES) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Arquivo no pacote excede o limite de 4 MB.",
                    )
                }
                totalBytes += rawBytes.size.toLong()
                if (totalBytes > MAX_TOTAL_BYTES) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Pacote excede o limite total de 16 MB.",
                    )
                }

                val leafName = rawPath.substringAfterLast('/').substringAfterLast('\\').trim()
                if (leafName.isEmpty()) continue

                if (leafName.equals("curves", ignoreCase = true) || leafName.equals("ldr_curves", ignoreCase = true)) {
                    val parsedCurves = parseCurvesBinary(rawBytes)
                    parsedCurves.forEach { (idx, curve) ->
                        curves.put(idx, curve)?.clear()
                    }
                    continue
                }

                val match = ENTRY_FILE_REGEX.matchEntire(leafName) ?: continue
                val family = match.groupValues[1].lowercase()
                val kind = match.groupValues[2].lowercase()
                val rev = match.groupValues[3].uppercase()
                val groupKey = "$family-$rev"
                val acc = groups.getOrPut(groupKey) { BinaryKeyAccumulator(family = family, rev = rev) }

                when (kind) {
                    "key" -> {
                        if (rawBytes.size != 16 && rawBytes.size != 32) {
                            val safeCategory = ScetoolKeyParser.sanitizeDiagnosticCategory("$family-key", "SELF-key")
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                                detail = safeCategory,
                                message = "Chave binária ($safeCategory) deve ter 16 ou 32 bytes.",
                            )
                        }
                        acc.erk?.fill(0)
                        acc.erk = rawBytes.copyOf()
                    }
                    "iv" -> {
                        if (rawBytes.size != 16) {
                            val safeCategory = ScetoolKeyParser.sanitizeDiagnosticCategory("$family-iv", "SELF-iv")
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                                detail = safeCategory,
                                message = "Vetor de inicialização ($safeCategory) deve ter 16 bytes.",
                            )
                        }
                        acc.riv?.fill(0)
                        acc.riv = rawBytes.copyOf()
                    }
                    "pub" -> {
                        if (rawBytes.size !in VALID_PUB_SIZES) {
                            val safeCategory = ScetoolKeyParser.sanitizeDiagnosticCategory("$family-pub", "SELF-pub")
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                                detail = safeCategory,
                                message = "Chave pública ($safeCategory) com tamanho não suportado.",
                            )
                        }
                        acc.pub?.fill(0)
                        acc.pub = rawBytes.copyOf()
                    }
                    "priv" -> {
                        if (rawBytes.size !in 20..24) {
                            val safeCategory = ScetoolKeyParser.sanitizeDiagnosticCategory("$family-priv", "SELF-priv")
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                                detail = safeCategory,
                                message = "Chave privada ($safeCategory) com tamanho inválido.",
                            )
                        }
                        acc.priv?.fill(0)
                        acc.priv = rawBytes.copyOf()
                    }
                    "ctype" -> {
                        val ctype = when (rawBytes.size) {
                            4 -> ByteBuffer.wrap(rawBytes).order(ByteOrder.BIG_ENDIAN).int
                            1 -> rawBytes[0].toInt() and 0xFF
                            else -> -1
                        }
                        if (ctype !in 0..255) {
                            val safeCategory = ScetoolKeyParser.sanitizeDiagnosticCategory("$family-ctype", "SELF-ctype")
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_CTYPE,
                                detail = safeCategory,
                                message = "Tipo de curva inválido em $safeCategory.",
                            )
                        }
                        acc.ctype = ctype
                    }
                }
            }

            val scetoolKeys = groups.values
                .sortedWith(compareBy({ it.family }, { it.rev }))
                .mapNotNull { acc ->
                    if (acc.erk == null && acc.riv == null && acc.pub == null && acc.priv == null) {
                        return@mapNotNull null
                    }
                    val entry = ScetoolKeyEntry(
                        name = "${acc.family}-${acc.rev}",
                        keyType = "SELF",
                        revision = "0x${acc.rev}",
                        selfType = acc.family.uppercase(),
                        erk = acc.erk?.copyOf(),
                        riv = acc.riv?.copyOf(),
                        pub = acc.pub?.copyOf(),
                        priv = acc.priv?.copyOf(),
                        ctype = acc.ctype,
                    )
                    sanitizeEntryPrivateKey(entry, curves)
                }

            if (scetoolKeys.isEmpty() && curves.isEmpty()) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Nenhuma chave ou curva binária válida encontrada no pacote.",
                )
            }

            return UserKeySet(
                scetoolKeys = scetoolKeys,
                curves = curves,
            )
        } catch (t: Throwable) {
            curves.values.forEach { it.clear() }
            curves.clear()
            throw t
        } finally {
            groups.values.forEach { it.clear() }
            groups.clear()
        }
    }

    /**
     * Descarta somente o escalar privado de entradas incompatíveis com a curva resolvida
     * (ou com a chave pública informada), preservando demais campos para descriptografia.
     */
    fun sanitizeEntryPrivateKey(entry: ScetoolKeyEntry, curves: Map<Int, EcCurveParams>): ScetoolKeyEntry {
        val priv = entry.priv ?: return entry
        val curve = if (entry.ctype != null) curves[entry.ctype] else curves.values.singleOrNull()
        if (curve == null) return entry
        val derived = runCatching {
            GenericEcdsa160.derivePublicKey(curve, priv)
        }.getOrNull()
        val pubMismatch = derived != null && entry.pub != null && !MessageDigest.isEqual(derived, entry.pub)
        if (derived == null || pubMismatch) {
            priv.fill(0)
            return ScetoolKeyEntry(
                name = entry.name,
                keyType = entry.keyType,
                revision = entry.revision,
                version = entry.version,
                selfType = entry.selfType,
                erk = entry.erk,
                riv = entry.riv,
                pub = entry.pub,
                priv = null,
                ctype = entry.ctype,
            )
        }
        return entry
    }

    fun parseZip(input: InputStream): UserKeySet {
        val collected = LinkedHashMap<String, ByteArray>()
        var entryCount = 0
        var totalBytes = 0L
        val buffer = ByteArray(8192)
        try {
            ZipInputStream(input).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ENTRY_COUNT) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                            message = "Pacote ZIP excede o limite de $MAX_ENTRY_COUNT arquivos.",
                        )
                    }
                    val normalizedName = validateSafeArchiveEntryName(entry.name)
                    if (entry.isDirectory) {
                        val extra = zis.read(buffer)
                        if (extra > 0) {
                            buffer.fill(0)
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                                message = "Entrada de diretório inválida no pacote ZIP.",
                            )
                        }
                        zis.closeEntry()
                        continue
                    }
                    val leafName = normalizedName.substringAfterLast('/')
                    val keepEntry = isRecognizedEntryFileName(leafName)
                    val out = if (keepEntry) ZeroingByteAccumulator() else null
                    var entryBytes = 0L
                    try {
                        while (true) {
                            val read = zis.read(buffer)
                            if (read < 0) break
                            entryBytes += read.toLong()
                            totalBytes += read.toLong()
                            if (entryBytes > MAX_SINGLE_FILE_BYTES || totalBytes > MAX_TOTAL_BYTES) {
                                throw KeyParseException(
                                    kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                                    message = "Conteúdo descompactado do pacote ZIP excede o limite permitido.",
                                )
                            }
                            out?.write(buffer, 0, read)
                        }
                        if (keepEntry && out != null) {
                            collected.put(normalizedName, out.toByteArray())?.fill(0)
                        }
                    } finally {
                        out?.clear()
                    }
                    zis.closeEntry()
                }
            }
            return parseBinaryEntries(collected)
        } finally {
            buffer.fill(0)
            collected.values.forEach { it.fill(0) }
            collected.clear()
        }
    }

    fun parseDirectory(dir: File): UserKeySet {
        val collected = collectDirectoryEntries(dir) { relPath, leafName ->
            !isIgnoredOsMetadataPath(relPath) && isRecognizedEntryFileName(leafName)
        }
        return try {
            parseBinaryEntries(collected)
        } finally {
            collected.values.forEach { it.fill(0) }
            collected.clear()
        }
    }

    fun parseArchiveUnified(archiveBytes: ByteArray, password: CharArray? = null): UnifiedKeyBundle {
        if (archiveBytes.isEmpty()) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Pacote de chaves vazio.",
            )
        }
        val collected = when {
            isSevenZipMagic(archiveBytes) -> extractSevenZUnified(archiveBytes, password)
            isZipMagic(archiveBytes) -> extractZipUnified(archiveBytes, password)
            else -> throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Formato de pacote inválido (esperado .zip ou .7z).",
            )
        }
        return try {
            parseEntriesUnified(collected)
        } finally {
            collected.values.forEach { it.fill(0) }
            collected.clear()
        }
    }

    fun parseDirectoryUnified(dir: File): UnifiedKeyBundle {
        val collected = collectDirectoryEntries(dir) { relPath, leafName ->
            !isIgnoredOsMetadataPath(relPath) && isRecognizedUnifiedEntryFileName(leafName)
        }
        return try {
            parseEntriesUnified(collected)
        } finally {
            collected.values.forEach { it.fill(0) }
            collected.clear()
        }
    }

    private fun collectDirectoryEntries(
        dir: File,
        maxDepth: Int = MAX_DIRECTORY_DEPTH,
        acceptEntry: (relPath: String, leafName: String) -> Boolean,
    ): LinkedHashMap<String, ByteArray> {
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Diretório de chaves inválido.",
            )
        }
        val collected = LinkedHashMap<String, ByteArray>()
        var entryCount = 0
        var totalBytes = 0L

        fun visit(current: File, depth: Int) {
            val children = current.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                        message = "Links simbólicos não são permitidos na pasta de chaves.",
                    )
                }
                if (child.isDirectory) {
                    if (child.name == "__MACOSX" || child.name.startsWith("._")) continue
                    if (depth >= maxDepth) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                            message = "Pasta excede a profundidade máxima de $maxDepth subpastas.",
                        )
                    }
                    visit(child, depth + 1)
                    continue
                }
                if (!child.isFile) continue
                entryCount++
                if (entryCount > MAX_ENTRY_COUNT) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Pasta excede o limite de $MAX_ENTRY_COUNT arquivos.",
                    )
                }
                val rel = child.relativeTo(dir).invariantSeparatorsPath
                if (!acceptEntry(rel, child.name)) continue
                val fileLen = child.length()
                if (fileLen < 0L || fileLen > MAX_SINGLE_FILE_BYTES) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Arquivo na pasta excede o limite de 4 MB.",
                    )
                }
                val bytes = readBoundedFile(child)
                totalBytes += bytes.size.toLong()
                if (totalBytes > MAX_TOTAL_BYTES) {
                    bytes.fill(0)
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Pasta excede o limite total de 16 MB.",
                    )
                }
                collected.put(rel, bytes)?.fill(0)
            }
        }

        return try {
            visit(dir, 0)
            collected
        } catch (t: Throwable) {
            collected.values.forEach { it.fill(0) }
            collected.clear()
            throw t
        }
    }

    fun parseEntriesUnified(entries: Map<String, ByteArray>): UnifiedKeyBundle {
        if (entries.size > MAX_ENTRY_COUNT) {
            throw KeyParseException(
                kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                message = "Pacote excede o limite de $MAX_ENTRY_COUNT arquivos.",
            )
        }

        var totalBytes = 0L
        val binaryEntries = LinkedHashMap<String, ByteArray>()
        val textKeyPayloads = mutableListOf<Pair<ByteArray, Boolean>>()
        val textCurves = LinkedHashMap<Int, EcCurveParams>()
        val globalConfPayloads = mutableListOf<ByteArray>()
        val gamesConfPayloads = mutableListOf<ByteArray>()
        val gameKeysPayloads = mutableListOf<ByteArray>()
        val batchFormatPayloads = mutableListOf<ByteArray>()
        var actDatBytes: ByteArray? = null
        var accumulatedMainKeys: UserKeySet? = null

        try {
            for ((rawPath, rawBytes) in entries) {
                val safePath = validateSafeArchiveEntryName(rawPath)
                if (rawBytes.size > MAX_SINGLE_FILE_BYTES) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Arquivo no pacote excede o limite de 4 MB.",
                    )
                }
                totalBytes += rawBytes.size.toLong()
                if (totalBytes > MAX_TOTAL_BYTES) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Pacote excede o limite total de 16 MB.",
                    )
                }
                if (isIgnoredOsMetadataPath(safePath)) continue
                val leafName = safePath.substringAfterLast('/').trim()
                if (leafName.isEmpty()) continue
                val lowerLeaf = leafName.lowercase(Locale.ROOT)

                when {
                    lowerLeaf == "curves" || lowerLeaf == "ldr_curves" -> {
                        if (looksLikeTextCurveTable(rawBytes)) {
                            val decoded = decodeTextBytesStrict(rawBytes, lowerLeaf)
                            ScetoolKeyParser.parseCurves(decoded).forEach { (idx, curve) ->
                                textCurves.put(idx, curve)?.clear()
                            }
                        } else {
                            binaryEntries.put(safePath, rawBytes.copyOf())?.fill(0)
                        }
                    }
                    ENTRY_FILE_REGEX.matches(leafName) -> {
                        binaryEntries.put(safePath, rawBytes.copyOf())?.fill(0)
                    }
                    lowerLeaf == "global.conf" -> {
                        val text = decodeTextBytesStrict(rawBytes, "global.conf")
                        if (text.isNotBlank()) globalConfPayloads += text.toByteArray(StandardCharsets.UTF_8)
                    }
                    lowerLeaf == "games.conf" -> {
                        val text = decodeTextBytesStrict(rawBytes, "games.conf")
                        if (text.isNotBlank()) gamesConfPayloads += text.toByteArray(StandardCharsets.UTF_8)
                    }
                    lowerLeaf == "gamekeys.txt" -> {
                        val text = decodeTextBytesStrict(rawBytes, "gamekeys.txt")
                        if (text.isNotBlank()) gameKeysPayloads += text.toByteArray(StandardCharsets.UTF_8)
                    }
                    lowerLeaf == "act.dat" -> {
                        if (rawBytes.isEmpty()) {
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                                detail = "act.dat",
                                message = "Arquivo act.dat vazio no pacote.",
                            )
                        }
                        if (rawBytes.size > MAX_ACT_DAT_BYTES) {
                            throw KeyParseException(
                                kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                                detail = "act.dat",
                                message = "Arquivo act.dat excede o limite de 64 KB.",
                            )
                        }
                        actDatBytes?.fill(0)
                        actDatBytes = rawBytes.copyOf()
                    }
                    lowerLeaf == "keys" ||
                        lowerLeaf.endsWith(".keys") ||
                        lowerLeaf.endsWith(".txt") ||
                        lowerLeaf.endsWith(".ini") ||
                        lowerLeaf.endsWith(".cfg") -> {
                        if (rawBytes.isEmpty()) continue
                        val isDataKeysFile = lowerLeaf == "keys" || lowerLeaf.endsWith(".keys")
                        val text = decodeTextBytesOrNull(
                            rawBytes = rawBytes,
                            requireValidText = isDataKeysFile,
                            categoryLabel = if (isDataKeysFile) "keys" else "chave",
                        ) ?: continue
                        val (slotBatchText, keyText) = splitSaveSlotsAndMainKeyText(text)
                        if (slotBatchText != null) {
                            batchFormatPayloads += slotBatchText.toByteArray(StandardCharsets.UTF_8)
                        }
                        if (keyText != null) {
                            val allowHexCtype = isDataKeysFile || ScetoolKeyParser.hasExplicitDataKeysMarkers(keyText)
                            textKeyPayloads += keyText.toByteArray(StandardCharsets.UTF_8) to allowHexCtype
                        }
                    }
                }
            }

            if (binaryEntries.isNotEmpty()) {
                val binSet = parseBinaryEntries(binaryEntries)
                try {
                    val merged = ScetoolKeyParser.mergeKeySets(accumulatedMainKeys, binSet)
                    accumulatedMainKeys?.clear()
                    accumulatedMainKeys = merged
                } finally {
                    binSet.clear()
                }
            }

            if (textCurves.isNotEmpty()) {
                val curveOnlySet = UserKeySet(curves = textCurves.mapValues { (_, v) -> v.deepCopy() })
                try {
                    val merged = ScetoolKeyParser.mergeKeySets(accumulatedMainKeys, curveOnlySet)
                    accumulatedMainKeys?.clear()
                    accumulatedMainKeys = merged
                } finally {
                    curveOnlySet.clear()
                }
            }

            for ((payloadBytes, allowHexCtype) in textKeyPayloads) {
                val parsedTextSet = ScetoolKeyParser.parse(
                    keysText = String(payloadBytes, StandardCharsets.UTF_8),
                    allowUnprefixedHexCtype = allowHexCtype,
                )
                try {
                    if (parsedTextSet.status().hasKeys || parsedTextSet.curves.isNotEmpty()) {
                        val merged = ScetoolKeyParser.mergeKeySets(accumulatedMainKeys, parsedTextSet)
                        accumulatedMainKeys?.clear()
                        accumulatedMainKeys = merged
                    }
                } finally {
                    parsedTextSet.clear()
                }
            }

            var outGlobal = globalConfPayloads.toList()
            var outGames = gamesConfPayloads.toList()
            var outGameKeys = gameKeysPayloads.toList()
            var outBatch = batchFormatPayloads.toList()
            globalConfPayloads.clear()
            gamesConfPayloads.clear()
            gameKeysPayloads.clear()
            batchFormatPayloads.clear()

            val bundle = UnifiedKeyBundle(
                mainKeys = accumulatedMainKeys,
                saveGlobalConfPayloads = outGlobal,
                saveGamesConfPayloads = outGames,
                saveGameKeysPayloads = outGameKeys,
                saveBatchFormatPayloads = outBatch,
                saveActDatBytes = actDatBytes,
            )
            // Transfere posse dos buffers para o UnifiedKeyBundle.
            accumulatedMainKeys = null
            actDatBytes = null
            outGlobal = emptyList()
            outGames = emptyList()
            outGameKeys = emptyList()
            outBatch = emptyList()

            if (bundle.isEmpty()) {
                bundle.clear()
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Nenhuma chave ou configuração válida encontrada no pacote.",
                )
            }
            return bundle
        } catch (t: Throwable) {
            accumulatedMainKeys?.clear()
            actDatBytes?.fill(0)
            globalConfPayloads.forEach { it.fill(0) }
            gamesConfPayloads.forEach { it.fill(0) }
            gameKeysPayloads.forEach { it.fill(0) }
            batchFormatPayloads.forEach { it.fill(0) }
            throw t
        } finally {
            textKeyPayloads.forEach { (bytes, _) -> bytes.fill(0) }
            textKeyPayloads.clear()
            binaryEntries.values.forEach { it.fill(0) }
            binaryEntries.clear()
            textCurves.values.forEach { it.clear() }
            textCurves.clear()
        }
    }

    private data class ZipAesMetadata(
        val vendorVersion: Int,
        val vendorId: String,
        val strengthRawCode: Int,
        val actualCompressionMethod: Int,
    )

    private data class ZipCentralDirEntry(
        val normalizedName: String,
        val isDirectory: Boolean,
        val isEncrypted: Boolean,
        val rawMethod: Int,
        val aesMetadata: ZipAesMetadata?,
        val crc: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
    )

    private data class ZipCentralDirInspection(
        val entries: List<ZipCentralDirEntry>,
    )

    private fun extractZipUnified(
        archiveBytes: ByteArray,
        password: CharArray?,
    ): LinkedHashMap<String, ByteArray> {
        val centralDir = inspectZipCentralDirectory(archiveBytes)
        if (password == null) {
            try {
                return tryReadZipWithPassword(archiveBytes, null, centralDir)
            } catch (_: ArchivePasswordRequiredSignal) {
                val defaultPw = DEFAULT_ARCHIVE_PASSWORD.toCharArray()
                return try {
                    tryReadZipWithPassword(archiveBytes, defaultPw, centralDir)
                } catch (_: ArchivePasswordRequiredSignal) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.PASSWORD_REQUIRED,
                        message = "Este pacote ZIP é protegido por senha.",
                    )
                } catch (_: ArchiveDecryptionFailedSignal) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.PASSWORD_REQUIRED,
                        message = "Este pacote ZIP é protegido por senha.",
                    )
                } finally {
                    defaultPw.fill('\u0000')
                }
            }
        } else {
            val pwCopy = password.clone()
            return try {
                tryReadZipWithPassword(archiveBytes, pwCopy, centralDir)
            } catch (_: ArchivePasswordRequiredSignal) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.WRONG_PASSWORD,
                    message = "Senha incorreta para o pacote ZIP.",
                )
            } catch (_: ArchiveDecryptionFailedSignal) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.WRONG_PASSWORD,
                    message = "Senha incorreta para o pacote ZIP.",
                )
            } finally {
                pwCopy.fill('\u0000')
            }
        }
    }

    private fun tryReadZipWithPassword(
        archiveBytes: ByteArray,
        passwordChars: CharArray?,
        centralDir: ZipCentralDirInspection,
    ): LinkedHashMap<String, ByteArray> {
        val collected = LinkedHashMap<String, ByteArray>()
        val buffer = ByteArray(8192)
        var entryCount = 0
        var totalBytes = 0L
        var currentEntryHeaderEncrypted = false
        var currentEntryPayloadEncrypted = false

        try {
            val effectivePassword = passwordChars?.takeIf { it.isNotEmpty() }
            val stream = if (effectivePassword != null) {
                Zip4jInputStream(ByteArrayInputStream(archiveBytes), effectivePassword)
            } else {
                Zip4jInputStream(ByteArrayInputStream(archiveBytes))
            }
            stream.use { zis ->
                while (true) {
                    currentEntryHeaderEncrypted = entryCount < centralDir.entries.size &&
                        centralDir.entries[entryCount].isEncrypted
                    currentEntryPayloadEncrypted = false

                    val header = zis.nextEntry ?: break
                    currentEntryHeaderEncrypted = header.isEncrypted &&
                        entryCount < centralDir.entries.size &&
                        centralDir.entries[entryCount].isEncrypted

                    val rawName = header.fileName ?: throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                        message = "Entrada sem nome no pacote ZIP.",
                    )
                    val normalizedName = validateSafeArchiveEntryName(rawName)
                    if (entryCount >= centralDir.entries.size) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                            message = "Divergência entre cabeçalhos locais e diretório central do pacote ZIP.",
                        )
                    }
                    val cdEntry = centralDir.entries[entryCount]
                    validateZipLocalAndCentralHeaders(
                        header = header,
                        normalizedLocalName = normalizedName,
                        cdEntry = cdEntry,
                    )
                    currentEntryHeaderEncrypted = header.isEncrypted
                    entryCount++
                    if (entryCount > MAX_ENTRY_COUNT) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                            message = "Pacote ZIP excede o limite de $MAX_ENTRY_COUNT arquivos.",
                        )
                    }
                    if (header.isEncrypted) {
                        if (effectivePassword == null) {
                            throw ArchivePasswordRequiredSignal()
                        }
                        currentEntryPayloadEncrypted = true
                    }
                    if (header.isDirectory) {
                        val extra = zis.read(buffer)
                        if (extra > 0) {
                            buffer.fill(0)
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                                message = "Entrada de diretório inválida no pacote ZIP.",
                            )
                        }
                        verifyZipEntryIntegrity(
                            header = header,
                            cdEntry = cdEntry,
                            actualUncompressedBytes = 0L,
                            actualCrc = 0L,
                            isDirectory = true,
                        )
                        currentEntryHeaderEncrypted = false
                        currentEntryPayloadEncrypted = false
                        continue
                    }
                    val leafName = normalizedName.substringAfterLast('/')
                    val keepEntry = !isIgnoredOsMetadataPath(normalizedName) &&
                        isRecognizedUnifiedEntryFileName(leafName)
                    val out = if (keepEntry) ZeroingByteAccumulator() else null
                    val entryCrc = CRC32()
                    var entryBytes = 0L
                    try {
                        while (true) {
                            val read = zis.read(buffer)
                            if (read < 0) break
                            entryBytes += read.toLong()
                            totalBytes += read.toLong()
                            if (entryBytes > MAX_SINGLE_FILE_BYTES || totalBytes > MAX_TOTAL_BYTES) {
                                throw KeyParseException(
                                    kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                                    message = "Conteúdo descompactado do pacote ZIP excede o limite permitido.",
                                )
                            }
                            entryCrc.update(buffer, 0, read)
                            out?.write(buffer, 0, read)
                        }
                        verifyZipEntryIntegrity(
                            header = header,
                            cdEntry = cdEntry,
                            actualUncompressedBytes = entryBytes,
                            actualCrc = entryCrc.value,
                            isDirectory = false,
                        )
                        if (keepEntry && out != null) {
                            collected.put(normalizedName, out.toByteArray())?.fill(0)
                        }
                    } finally {
                        out?.clear()
                    }
                    currentEntryHeaderEncrypted = false
                    currentEntryPayloadEncrypted = false
                }
            }
            if (entryCount != centralDir.entries.size) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Contagem de entradas locais diverge do diretório central do pacote ZIP.",
                )
            }
            return collected
        } catch (e: KeyParseException) {
            collected.values.forEach { it.fill(0) }
            collected.clear()
            throw e
        } catch (e: ArchivePasswordRequiredSignal) {
            collected.values.forEach { it.fill(0) }
            collected.clear()
            throw e
        } catch (e: ZipException) {
            collected.values.forEach { it.fill(0) }
            collected.clear()
            val isPasswordRelated = currentEntryHeaderEncrypted && (
                e.type == ZipException.Type.WRONG_PASSWORD ||
                    (e.message?.contains("password", ignoreCase = true) == true)
                )
            if (isPasswordRelated) {
                if (passwordChars == null) {
                    throw ArchivePasswordRequiredSignal(e)
                } else {
                    throw ArchiveDecryptionFailedSignal(e)
                }
            }
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Arquivo ZIP inválido ou corrompido.",
            )
        } catch (e: IOException) {
            collected.values.forEach { it.fill(0) }
            collected.clear()
            if (currentEntryPayloadEncrypted) {
                if (passwordChars == null) {
                    throw ArchivePasswordRequiredSignal(e)
                } else {
                    throw ArchiveDecryptionFailedSignal(e)
                }
            }
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Arquivo ZIP inválido ou corrompido.",
            )
        } finally {
            buffer.fill(0)
        }
    }

    private fun zipEncryptionOverheadBytes(header: LocalFileHeader): Long {
        if (!header.isEncrypted) return 0L
        return when (header.encryptionMethod) {
            EncryptionMethod.ZIP_STANDARD -> ZIPCRYPTO_HEADER_BYTES
            EncryptionMethod.AES -> {
                val aes = header.aesExtraDataRecord
                    ?: throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                        message = "Metadados AES ausentes no pacote ZIP.",
                    )
                val saltLen = aes.aesKeyStrength?.saltLength
                    ?: throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                        message = "Força de chave AES inválida no pacote ZIP.",
                    )
                saltLen.toLong() + WINZIP_AES_VERIFIER_AND_MAC_BYTES
            }
            else -> throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Método de criptografia ZIP não suportado.",
            )
        }
    }

    private fun validateZipLocalAndCentralHeaders(
        header: LocalFileHeader,
        normalizedLocalName: String,
        cdEntry: ZipCentralDirEntry,
    ) {
        if (normalizedLocalName != cdEntry.normalizedName ||
            header.isDirectory != cdEntry.isDirectory ||
            header.isEncrypted != cdEntry.isEncrypted
        ) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Divergência de atributos entre cabeçalho local e diretório central do pacote ZIP.",
            )
        }
        val localRawMethod = header.compressionMethod?.code ?: -1
        if (localRawMethod != cdEntry.rawMethod) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Divergência no método de compressão entre cabeçalho local e diretório central do pacote ZIP.",
            )
        }
        val localAesRecords = header.extraDataRecords
            ?.filter { (it.header.toInt() and 0xFFFF) == WINZIP_AES_EXTRA_HEADER_ID }
            .orEmpty()
        val anyAesIndicator = localRawMethod == WINZIP_AES_COMPRESSION_METHOD ||
            cdEntry.rawMethod == WINZIP_AES_COMPRESSION_METHOD ||
            header.encryptionMethod == EncryptionMethod.AES ||
            header.aesExtraDataRecord != null ||
            localAesRecords.isNotEmpty() ||
            cdEntry.aesMetadata != null

        if (anyAesIndicator) {
            val localAes = header.aesExtraDataRecord
            val cdAes = cdEntry.aesMetadata
            val localVersion = localAes?.aesVersion?.versionNumber ?: -1
            val localStrength = localAes?.aesKeyStrength?.rawCode ?: -1
            val localActualComp = localAes?.compressionMethod
            val validAes = header.isEncrypted &&
                cdEntry.isEncrypted &&
                localRawMethod == WINZIP_AES_COMPRESSION_METHOD &&
                cdEntry.rawMethod == WINZIP_AES_COMPRESSION_METHOD &&
                header.encryptionMethod == EncryptionMethod.AES &&
                localAesRecords.size == 1 &&
                localAes != null &&
                cdAes != null &&
                localAes.dataSize == WINZIP_AES_EXTRA_DATA_BYTES &&
                localAes.vendorID == WINZIP_AES_VENDOR_ID &&
                cdAes.vendorId == WINZIP_AES_VENDOR_ID &&
                (localVersion == AesVersion.ONE.versionNumber || localVersion == AesVersion.TWO.versionNumber) &&
                localVersion == cdAes.vendorVersion &&
                localAes.aesKeyStrength != null &&
                localStrength == cdAes.strengthRawCode &&
                localActualComp != null &&
                localActualComp != CompressionMethod.AES_INTERNAL_ONLY &&
                (localActualComp == CompressionMethod.STORE || localActualComp == CompressionMethod.DEFLATE) &&
                localActualComp.code == cdAes.actualCompressionMethod
            if (!validAes) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Divergência ou invalidade nos metadados AES entre cabeçalho local e diretório central do pacote ZIP.",
                )
            }
        } else if (header.compressionMethod != CompressionMethod.STORE &&
            header.compressionMethod != CompressionMethod.DEFLATE
        ) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Método de compressão ZIP não suportado.",
            )
        }
    }

    private fun verifyZipEntryIntegrity(
        header: LocalFileHeader,
        cdEntry: ZipCentralDirEntry,
        actualUncompressedBytes: Long,
        actualCrc: Long,
        isDirectory: Boolean,
    ) {
        validateZipLocalAndCentralHeaders(
            header = header,
            normalizedLocalName = cdEntry.normalizedName,
            cdEntry = cdEntry,
        )
        if (isDirectory) {
            if (!cdEntry.isDirectory ||
                !header.isDirectory ||
                header.isEncrypted != cdEntry.isEncrypted ||
                cdEntry.uncompressedSize != 0L ||
                header.uncompressedSize != 0L ||
                cdEntry.crc != 0L ||
                header.crc != 0L
            ) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Metadados de diretório inválidos no pacote ZIP.",
                )
            }
        }
        val overhead = zipEncryptionOverheadBytes(header)
        if (cdEntry.compressedSize < overhead || header.compressedSize < overhead) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Tamanho compactado inválido no pacote ZIP.",
            )
        }
        val cdPayloadCompressed = cdEntry.compressedSize - overhead
        val localPayloadCompressed = header.compressedSize - overhead
        val effectiveCompression = if (header.isEncrypted && header.encryptionMethod == EncryptionMethod.AES) {
            header.aesExtraDataRecord?.compressionMethod
                ?: throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Método de compressão AES ausente no pacote ZIP.",
                )
        } else {
            header.compressionMethod
        }
        val uncompressedMismatch = cdEntry.uncompressedSize < 0L ||
            header.uncompressedSize < 0L ||
            actualUncompressedBytes != cdEntry.uncompressedSize ||
            header.uncompressedSize != actualUncompressedBytes
        val compressedMismatch = localPayloadCompressed != cdPayloadCompressed ||
            (effectiveCompression == CompressionMethod.STORE && cdPayloadCompressed != actualUncompressedBytes)
        val isWinZipAe2 = header.isEncrypted &&
            cdEntry.isEncrypted &&
            header.encryptionMethod == EncryptionMethod.AES &&
            header.compressionMethod == CompressionMethod.AES_INTERNAL_ONLY &&
            cdEntry.rawMethod == WINZIP_AES_COMPRESSION_METHOD &&
            header.aesExtraDataRecord?.aesVersion == AesVersion.TWO &&
            cdEntry.aesMetadata?.vendorVersion == AesVersion.TWO.versionNumber
        val crcMismatch = if (isWinZipAe2) {
            cdEntry.crc != 0L || header.crc != 0L
        } else {
            cdEntry.crc < 0L ||
                header.crc < 0L ||
                actualCrc != cdEntry.crc ||
                header.crc != cdEntry.crc
        }
        if (uncompressedMismatch || compressedMismatch || crcMismatch) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Divergência de integridade ou CRC no pacote ZIP.",
            )
        }
    }

    private fun parseCentralDirMethodAndAesMetadata(
        entry: ZipArchiveEntry,
        rawMethod: Int,
        encrypted: Boolean,
    ): ZipAesMetadata? {
        val aesFields = entry.getExtraFields(true)
            .filter { (it.headerId.value and 0xFFFF) == WINZIP_AES_EXTRA_HEADER_ID }
        if (rawMethod == WINZIP_AES_COMPRESSION_METHOD) {
            if (!encrypted || entry.unparseableExtraFieldData != null || aesFields.size != 1) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Metadados AES inválidos no diretório central do pacote ZIP.",
                )
            }
            val cdData = aesFields[0].centralDirectoryData
            if (cdData == null || cdData.size != WINZIP_AES_EXTRA_DATA_BYTES) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Tamanho inválido dos metadados AES no diretório central do pacote ZIP.",
                )
            }
            val vendorVersion = (cdData[0].toInt() and 0xFF) or ((cdData[1].toInt() and 0xFF) shl 8)
            val parsedVersion = runCatching { AesVersion.getFromVersionNumber(vendorVersion) }.getOrNull()
            val vendorId = String(cdData, 2, 2, StandardCharsets.US_ASCII)
            val strengthRawCode = cdData[4].toInt() and 0xFF
            val parsedStrength = AesKeyStrength.getAesKeyStrengthFromRawCode(strengthRawCode)
            val actualCompressionMethod = (cdData[5].toInt() and 0xFF) or ((cdData[6].toInt() and 0xFF) shl 8)
            val parsedComp = runCatching {
                CompressionMethod.getCompressionMethodFromCode(actualCompressionMethod)
            }.getOrNull()
            if (parsedVersion == null ||
                vendorId != WINZIP_AES_VENDOR_ID ||
                parsedStrength == null ||
                parsedComp == null ||
                parsedComp == CompressionMethod.AES_INTERNAL_ONLY ||
                (parsedComp != CompressionMethod.STORE && parsedComp != CompressionMethod.DEFLATE)
            ) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Parâmetros AES inválidos no diretório central do pacote ZIP.",
                )
            }
            return ZipAesMetadata(
                vendorVersion = vendorVersion,
                vendorId = vendorId,
                strengthRawCode = strengthRawCode,
                actualCompressionMethod = actualCompressionMethod,
            )
        }
        if (aesFields.isNotEmpty()) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Campo extra AES inesperado sem método 99 no diretório central do pacote ZIP.",
            )
        }
        val parsedMethod = runCatching { CompressionMethod.getCompressionMethodFromCode(rawMethod) }.getOrNull()
        if (parsedMethod != CompressionMethod.STORE && parsedMethod != CompressionMethod.DEFLATE) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Método de compressão inválido no diretório central do pacote ZIP.",
            )
        }
        return null
    }

    private fun inspectZipCentralDirectory(archiveBytes: ByteArray): ZipCentralDirInspection {
        try {
            return CommonsZipFile.builder()
                .setSeekableByteChannel(SeekableInMemoryByteChannel(archiveBytes))
                .setIgnoreLocalFileHeader(true)
                .get()
                .use { zf ->
                    val cdEntries = ArrayList<ZipCentralDirEntry>()
                    val entries = zf.entries
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (cdEntries.size + 1 > MAX_ENTRY_COUNT) {
                            throw KeyParseException(
                                kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                                message = "Pacote ZIP excede o limite de $MAX_ENTRY_COUNT arquivos.",
                            )
                        }
                        val normalizedName = validateSafeArchiveEntryName(entry.name)
                        if (entry.isUnixSymlink || isSymlinkAttributes(entry.externalAttributes.toInt())) {
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                                message = "Links simbólicos não são permitidos no pacote ZIP.",
                            )
                        }
                        val encrypted = entry.generalPurposeBit.usesEncryption()
                        val rawMethod = entry.method
                        val aesMetadata = parseCentralDirMethodAndAesMetadata(
                            entry = entry,
                            rawMethod = rawMethod,
                            encrypted = encrypted,
                        )
                        cdEntries += ZipCentralDirEntry(
                            normalizedName = normalizedName,
                            isDirectory = entry.isDirectory,
                            isEncrypted = encrypted,
                            rawMethod = rawMethod,
                            aesMetadata = aesMetadata,
                            crc = entry.crc,
                            compressedSize = entry.compressedSize,
                            uncompressedSize = entry.size,
                        )
                    }
                    ZipCentralDirInspection(entries = cdEntries)
                }
        } catch (e: KeyParseException) {
            throw e
        } catch (_: Exception) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Diretório central do pacote ZIP inválido ou corrompido.",
            )
        }
    }

    private fun extractSevenZUnified(
        archiveBytes: ByteArray,
        password: CharArray?,
    ): LinkedHashMap<String, ByteArray> {
        if (password == null) {
            try {
                return tryReadSevenZWithPassword(archiveBytes, null)
            } catch (_: ArchivePasswordRequiredSignal) {
                val defaultPw = DEFAULT_ARCHIVE_PASSWORD.toCharArray()
                return try {
                    tryReadSevenZWithPassword(archiveBytes, defaultPw)
                } catch (_: ArchivePasswordRequiredSignal) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.PASSWORD_REQUIRED,
                        message = "Este pacote 7z é protegido por senha.",
                    )
                } catch (_: ArchiveDecryptionFailedSignal) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.PASSWORD_REQUIRED,
                        message = "Este pacote 7z é protegido por senha.",
                    )
                } finally {
                    defaultPw.fill('\u0000')
                }
            }
        } else {
            val pwCopy = password.clone()
            return try {
                if (pwCopy.isEmpty() && isSevenZPasswordProtected(archiveBytes)) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.WRONG_PASSWORD,
                        message = "Senha incorreta para o pacote 7z.",
                    )
                }
                tryReadSevenZWithPassword(archiveBytes, pwCopy)
            } catch (_: ArchivePasswordRequiredSignal) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.WRONG_PASSWORD,
                    message = "Senha incorreta para o pacote 7z.",
                )
            } catch (_: ArchiveDecryptionFailedSignal) {
                if (isSevenZPasswordProtected(archiveBytes)) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.WRONG_PASSWORD,
                        message = "Senha incorreta para o pacote 7z.",
                    )
                }
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "Arquivo 7z inválido ou corrompido.",
                )
            } finally {
                pwCopy.fill('\u0000')
            }
        }
    }

    private fun isSevenZPasswordProtected(archiveBytes: ByteArray): Boolean =
        try {
            val entries = tryReadSevenZWithPassword(archiveBytes, null)
            entries.values.forEach { it.fill(0) }
            entries.clear()
            false
        } catch (_: ArchivePasswordRequiredSignal) {
            true
        } catch (_: Exception) {
            false
        }

    private fun tryReadSevenZWithPassword(
        archiveBytes: ByteArray,
        passwordChars: CharArray?,
    ): LinkedHashMap<String, ByteArray> {
        val collected = LinkedHashMap<String, ByteArray>()
        val buffer = ByteArray(8192)
        var entryCount = 0
        var totalBytes = 0L

        try {
            val builder = SevenZFile.builder()
                .setSeekableByteChannel(SeekableInMemoryByteChannel(archiveBytes))
                .setMaxMemoryLimitKb(MAX_SEVENZ_MEMORY_KB)
            if (passwordChars != null) {
                builder.setPassword(passwordChars)
            }
            builder.get().use { sevenZ ->
                while (true) {
                    val entry = sevenZ.nextEntry ?: break
                    if (entry.isAntiItem) continue
                    entryCount++
                    if (entryCount > MAX_ENTRY_COUNT) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                            message = "Pacote 7z excede o limite de $MAX_ENTRY_COUNT arquivos.",
                        )
                    }
                    val rawName = entry.name ?: throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                        message = "Entrada sem nome no pacote 7z.",
                    )
                    val normalizedName = validateSafeArchiveEntryName(rawName)
                    if (entry.hasWindowsAttributes && isSymlinkAttributes(entry.windowsAttributes)) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                            message = "Links simbólicos não são permitidos no pacote 7z.",
                        )
                    }
                    if (entry.isDirectory) continue
                    if (entry.size > MAX_SINGLE_FILE_BYTES) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                            message = "Conteúdo descompactado do pacote 7z excede o limite permitido.",
                        )
                    }
                    val leafName = normalizedName.substringAfterLast('/')
                    val keepEntry = !isIgnoredOsMetadataPath(normalizedName) &&
                        isRecognizedUnifiedEntryFileName(leafName)
                    if (!entry.hasStream()) {
                        if (keepEntry) {
                            collected.put(normalizedName, ByteArray(0))?.fill(0)
                        }
                        continue
                    }
                    val out = if (keepEntry) ZeroingByteAccumulator() else null
                    var entryBytes = 0L
                    try {
                        while (true) {
                            val read = sevenZ.read(buffer)
                            if (read < 0) break
                            entryBytes += read.toLong()
                            totalBytes += read.toLong()
                            if (entryBytes > MAX_SINGLE_FILE_BYTES || totalBytes > MAX_TOTAL_BYTES) {
                                throw KeyParseException(
                                    kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                                    message = "Conteúdo descompactado do pacote 7z excede o limite permitido.",
                                )
                            }
                            out?.write(buffer, 0, read)
                        }
                        if (keepEntry && out != null) {
                            collected.put(normalizedName, out.toByteArray())?.fill(0)
                        }
                    } finally {
                        out?.clear()
                    }
                }
            }
            return collected
        } catch (e: KeyParseException) {
            collected.values.forEach { it.fill(0) }
            collected.clear()
            throw e
        } catch (e: PasswordRequiredException) {
            collected.values.forEach { it.fill(0) }
            collected.clear()
            throw ArchivePasswordRequiredSignal(e)
        } catch (e: Exception) {
            collected.values.forEach { it.fill(0) }
            collected.clear()
            if (passwordChars != null) {
                throw ArchiveDecryptionFailedSignal(e)
            }
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Arquivo 7z inválido ou corrompido.",
            )
        } finally {
            buffer.fill(0)
        }
    }

    private fun isSymlinkAttributes(windowsAttributes: Int): Boolean {
        val posixFileType = (windowsAttributes ushr 16) and 0xF000
        val isUnixSymlink = posixFileType == 0xA000
        val isWinReparsePoint = (windowsAttributes and 0x0400) != 0
        return isUnixSymlink || isWinReparsePoint
    }

    private fun isIgnoredOsMetadataPath(normalizedPath: String): Boolean {
        val segments = normalizedPath.split('/')
        if (segments.any { it == "__MACOSX" }) return true
        val leaf = segments.lastOrNull().orEmpty()
        if (leaf.startsWith("._")) return true
        val lower = leaf.lowercase(Locale.ROOT)
        return lower == ".ds_store" || lower == "thumbs.db"
    }

    private fun looksLikeTextCurveTable(rawBytes: ByteArray): Boolean {
        if (rawBytes.isEmpty()) return false
        val text = decodeTextBytesOrNull(rawBytes, requireValidText = false, categoryLabel = "curves")
            ?.removePrefix("\uFEFF")
            ?: return false
        if (text.isEmpty() || text.length > ScetoolKeyParser.MAX_INPUT_CHARS) return false
        return try {
            val parsed = ScetoolKeyParser.parseCurves(text)
            try {
                parsed.isNotEmpty()
            } finally {
                parsed.values.forEach { it.clear() }
            }
        } catch (_: KeyParseException) {
            hasTextCurveSectionFields(text)
        }
    }

    private fun hasTextCurveSectionFields(text: String): Boolean {
        var inSection = false
        val seenFields = HashSet<String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.removePrefix("\uFEFF").substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) continue
            if (line.startsWith('[') && line.endsWith(']') && line.length > 2) {
                val secName = line.substring(1, line.length - 1).trim()
                if (secName.isNotEmpty() && '[' !in secName && ']' !in secName) {
                    inSection = true
                    seenFields.clear()
                }
                continue
            }
            if (!inSection) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim().lowercase(Locale.ROOT)
            val value = line.substring(eq + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                seenFields += key
                if (TEXT_CURVE_REQUIRED_KEYS.all { it in seenFields }) {
                    return true
                }
            }
        }
        return false
    }

    private fun decodeTextBytesStrict(rawBytes: ByteArray, categoryLabel: String): String {
        val safeCategory = ScetoolKeyParser.sanitizeDiagnosticCategory(categoryLabel, "chave")
        return decodeTextBytesOrNull(rawBytes, requireValidText = true, categoryLabel = safeCategory)
            ?: throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                detail = safeCategory,
                message = "Arquivo de texto inválido no pacote.",
            )
    }

    private fun decodeTextBytesOrNull(
        rawBytes: ByteArray,
        requireValidText: Boolean,
        categoryLabel: String,
    ): String? {
        if (rawBytes.size >= 2 && rawBytes[0] == 0xFF.toByte() && rawBytes[1] == 0xFE.toByte()) {
            return String(rawBytes, 2, rawBytes.size - 2, StandardCharsets.UTF_16LE)
        }
        if (rawBytes.size >= 2 && rawBytes[0] == 0xFE.toByte() && rawBytes[1] == 0xFF.toByte()) {
            return String(rawBytes, 2, rawBytes.size - 2, StandardCharsets.UTF_16BE)
        }
        val offset = if (rawBytes.size >= 3 &&
            rawBytes[0] == 0xEF.toByte() &&
            rawBytes[1] == 0xBB.toByte() &&
            rawBytes[2] == 0xBF.toByte()
        ) {
            3
        } else {
            0
        }
        for (i in offset until rawBytes.size) {
            if (rawBytes[i] == 0.toByte()) {
                if (requireValidText) {
                    val safeCategory = ScetoolKeyParser.sanitizeDiagnosticCategory(categoryLabel, "chave")
                    throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                        detail = safeCategory,
                        message = "Arquivo de chaves contém bytes binários inválidos.",
                    )
                }
                return null
            }
        }
        return String(rawBytes, offset, rawBytes.size - offset, StandardCharsets.UTF_8)
    }

    private fun splitSaveSlotsAndMainKeyText(rawText: String): Pair<String?, String?> {
        val slotLines = mutableListOf<String>()
        val mainLines = mutableListOf<String>()
        for (rawLine in rawText.lineSequence()) {
            val clean = rawLine.removePrefix("\uFEFF")
            val trimmed = clean.trim()
            if (!trimmed.startsWith('[') && !trimmed.startsWith('#') && !trimmed.startsWith(';') && !trimmed.startsWith("//")) {
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    val keyName = trimmed.substring(0, eq).trim().lowercase(Locale.ROOT)
                    if (keyName in SAVE_FORMAT_SLOT_KEYS) {
                        slotLines += clean
                        continue
                    }
                }
            }
            mainLines += clean
        }
        val batchOut = slotLines.takeIf { it.isNotEmpty() }?.joinToString("\n")
        val mainOut = mainLines.joinToString("\n").takeIf { it.isNotBlank() }
        return batchOut to mainOut
    }

    private class ArchivePasswordRequiredSignal(cause: Throwable? = null) : Exception(cause)
    private class ArchiveDecryptionFailedSignal(cause: Throwable? = null) : Exception(cause)

    private val TEXT_CURVE_REQUIRED_KEYS = setOf("p", "a", "b", "n", "gx", "gy")

    private val SAVE_FORMAT_SLOT_KEYS = setOf(
        "pfd_syscon_manager_16",
        "pfd_keygen_20",
        "pfd_sfo_hash_20",
        "pfd_disc_hash_20",
        "pfd_entry_pad_4",
        "pfd_auth_id_8",
        "vmp_key_16",
        "vmp_iv_16",
        "vmp_salt_20",
        "psv_key_16",
        "psv_ps2_key_16",
        "psv_iv_16",
        "psv_salt_20",
        "vme_key_16",
        "portable_kirk_bundle",
        "syscon_manager_key",
        "keygen_key",
        "param_sfo_hash_key",
        "savegame_param_sfo_key",
        "sfo_hash_key",
        "disc_hash_key",
        "fallback_disc_hash_key",
        "pfd_entry_pad",
        "entry_pad",
        "authentication_id",
        "auth_id",
        "vmp_key",
        "vmp_iv",
        "vmp_salt",
        "vmp_seed",
        "vmp_work_key",
        "psv_key",
        "psv_ps2_key",
        "psv_type2_key",
        "ps2_psv_key",
        "psv_iv",
        "psv_salt",
        "psv_seed",
        "psv_work_key",
        "vme_key",
        "vmc_key",
        "kirk_bundle",
        "portable_bundle",
    )

    private fun tryDecodeCurvesTable(rawBytes: ByteArray, count: Int, xorMask: Int): Map<Int, EcCurveParams> {
        val result = LinkedHashMap<Int, EcCurveParams>()
        val record = ByteArray(CURVE_RECORD_BYTES)
        try {
            for (idx in 0 until count) {
                val start = idx * CURVE_RECORD_BYTES
                var nonZero = false
                for (i in 0 until CURVE_RECORD_BYTES) {
                    val v = (rawBytes[start + i].toInt() and 0xFF) xor xorMask
                    record[i] = v.toByte()
                    if (v != 0) nonZero = true
                }
                if (!nonZero) continue

                val pBytes = record.copyOfRange(0, 20)
                val aBytes = record.copyOfRange(20, 40)
                val bBytes = record.copyOfRange(40, 60)
                val nRaw = record.copyOfRange(60, 81)
                val gxBytes = record.copyOfRange(81, 101)
                val gyBytes = record.copyOfRange(101, 121)

                val nBytes = if (nRaw[0] == 0.toByte()) {
                    nRaw.copyOfRange(1, 21).also { nRaw.fill(0) }
                } else {
                    nRaw
                }

                val candidate = EcCurveParams(
                    name = "ctype_$idx",
                    p = pBytes,
                    a = aBytes,
                    b = bBytes,
                    n = nBytes,
                    gx = gxBytes,
                    gy = gyBytes,
                )

                if (!GenericEcdsa160.isValidCurve(candidate)) {
                    candidate.clear()
                    continue
                }

                result[idx] = candidate
            }
            return result
        } catch (t: Throwable) {
            result.values.forEach { it.clear() }
            result.clear()
            throw t
        } finally {
            record.fill(0)
        }
    }

    private fun validateSafeArchiveEntryName(rawName: String): String {
        if (rawName.isEmpty() || '\u0000' in rawName) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Nome de entrada inválido no pacote ZIP.",
            )
        }
        val normalized = rawName.replace('\\', '/')
        if (normalized.startsWith('/') || ':' in normalized) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Caminho inseguro detectado no pacote ZIP.",
            )
        }
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "Travessia de diretório detectada no pacote ZIP.",
            )
        }
        return normalized
    }

    private fun readBoundedFile(file: File): ByteArray {
        val out = ZeroingByteAccumulator()
        val buf = ByteArray(8192)
        var total = 0L
        try {
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read.toLong()
                    if (total > MAX_SINGLE_FILE_BYTES) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                            message = "Arquivo na pasta excede o limite de 4 MB.",
                        )
                    }
                    out.write(buf, 0, read)
                }
            }
            return out.toByteArray()
        } finally {
            buf.fill(0)
            out.clear()
        }
    }

    private class BinaryKeyAccumulator(
        val family: String,
        val rev: String,
        var erk: ByteArray? = null,
        var riv: ByteArray? = null,
        var pub: ByteArray? = null,
        var priv: ByteArray? = null,
        var ctype: Int? = null,
    ) {
        fun clear() {
            erk?.fill(0)
            riv?.fill(0)
            pub?.fill(0)
            priv?.fill(0)
            erk = null
            riv = null
            pub = null
            priv = null
        }
    }
}
