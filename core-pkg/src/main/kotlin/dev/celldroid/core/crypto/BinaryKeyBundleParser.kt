package dev.celldroid.core.crypto

import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipInputStream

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
 * Parser clean-room para pacotes binários de chaves e tabelas de curvas elípticas fornecidos
 * localmente pelo usuário (diretório solto ou arquivo `.zip`). Não embute nenhuma chave real e
 * zera buffers intermediários em `finally`.
 */
object BinaryKeyBundleParser {
    const val MAX_ENTRY_COUNT = 512
    const val MAX_SINGLE_FILE_BYTES = 4 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 16 * 1024 * 1024
    const val CURVE_RECORD_BYTES = 121
    const val MAX_CURVE_RECORDS = 64
    const val STANDARD_CURVES_TABLE_BYTES = MAX_CURVE_RECORDS * CURVE_RECORD_BYTES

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

    fun isBinaryCurveTableCandidate(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size % CURVE_RECORD_BYTES != 0) return false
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
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                                detail = leafName,
                                message = "Chave binária $leafName deve ter 16 ou 32 bytes.",
                            )
                        }
                        acc.erk?.fill(0)
                        acc.erk = rawBytes.copyOf()
                    }
                    "iv" -> {
                        if (rawBytes.size != 16) {
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                                detail = leafName,
                                message = "Vetor de inicialização $leafName deve ter 16 bytes.",
                            )
                        }
                        acc.riv?.fill(0)
                        acc.riv = rawBytes.copyOf()
                    }
                    "pub" -> {
                        if (rawBytes.size !in VALID_PUB_SIZES) {
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                                detail = leafName,
                                message = "Chave pública $leafName com tamanho não suportado.",
                            )
                        }
                        acc.pub?.fill(0)
                        acc.pub = rawBytes.copyOf()
                    }
                    "priv" -> {
                        if (rawBytes.size !in 20..24) {
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                                detail = leafName,
                                message = "Chave privada $leafName com tamanho inválido.",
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
                            throw KeyParseException(
                                kind = KeyParseErrorKind.INVALID_CTYPE,
                                detail = leafName,
                                message = "Tipo de curva inválido em $leafName.",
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
            val children = current.listFiles() ?: return
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    if (depth < 2) visit(child, depth + 1)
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
                if (!isRecognizedEntryFileName(child.name)) continue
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
                val rel = child.relativeTo(dir).invariantSeparatorsPath
                collected.put(rel, bytes)?.fill(0)
            }
        }

        try {
            visit(dir, 0)
            return parseBinaryEntries(collected)
        } finally {
            collected.values.forEach { it.fill(0) }
            collected.clear()
        }
    }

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
