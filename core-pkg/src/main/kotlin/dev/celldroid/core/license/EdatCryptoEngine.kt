package dev.celldroid.core.license

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.io.withTemporaryOutput
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.PkgOperationKind
import dev.celldroid.core.service.PkgPerformanceGovernor
import dev.celldroid.core.service.PkgWorkloadStats
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class EdatEncryptOptions(
    val contentId: String,
    val version: Int = 3,
    val licenseType: Int = 3, // 3 = Free / Local
    val isSdat: Boolean = false,
    val blockSize: Int = 0x4000, // 16 KB
    val preferC00Seed: Boolean = false,
)

data class EdatCryptoResult(
    val outputFile: File,
    val contentId: String,
    val version: Int,
    val isSdat: Boolean,
    val payloadSize: Long,
    val blockCount: Int,
)

/**
 * Motor clean-room autenticado em streaming para contêineres EDAT/SDAT (`NPD\0` v2/v3/v4) e
 * geração de C00.EDAT usando chaves do usuário via [UserKeySet]. Usa intervalos exclusivos de
 * contador AES-128-CTR por bloco (NIST SP 800-38A) e HMAC-SHA1 por bloco. Não declara
 * interoperabilidade binária externa sem validação por vetores independentes.
 */
class EdatCryptoEngine(
    private val governor: PkgPerformanceGovernor? = null,
    private val random: SecureRandom = SecureRandom(),
) {
    private val crypto = JvmPkgCryptoEngine(random)

    fun encrypt(
        inputFile: File,
        outputFile: File,
        keySet: UserKeySet,
        options: EdatEncryptOptions,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): EdatCryptoResult {
        require(inputFile.isFile) { "Arquivo de entrada não encontrado: ${inputFile.name}" }
        require(options.version in 2..4) { "Versão EDAT/SDAT deve estar entre 2 e 4." }
        val cleanCid = options.contentId.trim()
        require(cleanCid.isNotEmpty() && cleanCid.length <= 48) { "Content ID inválido (1..48 caracteres)." }
        require(options.blockSize in MIN_BLOCK_SIZE..MAX_BLOCK_SIZE &&
            (options.blockSize and (options.blockSize - 1)) == 0 &&
            options.blockSize % 16 == 0) {
            "Tamanho de bloco inválido (potência de 2 entre $MIN_BLOCK_SIZE e $MAX_BLOCK_SIZE bytes)."
        }

        val contentKey = keySet.resolveContentKey(cleanCid, preferC00 = options.preferC00Seed)
            ?: throw IllegalStateException("Nenhuma chave EDAT/KLicensee/RAP disponível para $cleanCid.")
        val derived = deriveKeys(contentKey, cleanCid, options.version)
        try {
            val payloadSize = inputFile.length()
            val blockCountLong = if (payloadSize == 0L) 0L else (payloadSize + options.blockSize - 1L) / options.blockSize
            require(blockCountLong <= MAX_META_TABLE_BYTES / BLOCK_TAG_SIZE) {
                "Arquivo EDAT/SDAT excede o limite de tabela de hashes (${MAX_META_TABLE_BYTES / (1024 * 1024)} MB)."
            }
            val blockCount = blockCountLong.toInt()
            val edatType = if (options.isSdat) 0x01 else 0x00

            val header = ByteArray(NpdHeaderInspector.HEADER_SIZE)
            val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            bb.putInt(0x00, NPD_MAGIC)
            bb.putInt(0x04, options.version)
            bb.putInt(0x08, options.licenseType)
            bb.putInt(0x0C, edatType)
            val cidBytes = cleanCid.toByteArray(Charsets.US_ASCII)
            System.arraycopy(cidBytes, 0, header, 0x10, minOf(cidBytes.size, 0x30))

            // Salt aleatório em 0x40..0x4F para derivar IV por arquivo (garante unicidade).
            val fileSalt = ByteArray(16).also(random::nextBytes)
            System.arraycopy(fileSalt, 0, header, 0x40, 16)
            // Hash SHA-1 truncado do Content ID em 0x50..0x5F.
            val cidHash = crypto.sha1(cidBytes)
            System.arraycopy(cidHash, 0, header, 0x50, 16)
            // Compatível com NpdHeaderInspector (offset 0x60 = payloadSize).
            bb.putLong(0x60, payloadSize)
            bb.putInt(0x68, options.blockSize)
            bb.putInt(0x6C, blockCount)
            val headerMac = computeHmac16(derived.macKey, header, 0, 0x70)
            System.arraycopy(headerMac, 0, header, 0x70, 16)

            val metaTableOffset = NpdHeaderInspector.HEADER_SIZE.toLong()
            val metaTableSize = blockCount.toLong() * BLOCK_TAG_SIZE

            governor?.plan(
                PkgWorkloadStats(
                    operation = PkgOperationKind.RESIGN,
                    totalBytes = payloadSize,
                    fileCount = 1,
                    smallFileCount = if (payloadSize < 128L * 1024L) 1 else 0,
                    maxFileBytes = payloadSize,
                    finalized = true,
                    isSharedStorage = inputFile.absolutePath.startsWith("/storage/"),
                ),
                crypto,
            )
            listener?.onProgress(TaskProgress(TaskStage.SIGNING, 0L, payloadSize, inputFile.name))

            withTemporaryOutput(outputFile) { tempOut ->
                val tags = ByteArray(metaTableSize.toInt())
                FileOutputStream(tempOut).use { fos ->
                    fos.write(header)
                    if (tags.isNotEmpty()) fos.write(tags) // placeholder para MACs por bloco
                    val buf = ByteArray(options.blockSize)
                    val blocksPerChunk = (options.blockSize / 16).toLong()
                    var processed = 0L
                    var blockIdx = 0
                    try {
                        FileInputStream(inputFile).use { fis ->
                            while (true) {
                                cancellation.throwIfCancelled()
                                val read = readFullBlock(fis, buf)
                                if (read <= 0) break
                                val startCounter = blockIdx.toLong() * blocksPerChunk
                                val nonceBase = buildCtrNonceBase(fileSalt)
                                crypto.xorAes128Ctr(derived.encKey, nonceBase, startCounter, buf, 0, read)
                                val tag = computeBlockMac(derived.macKey, blockIdx, buf, read)
                                System.arraycopy(tag, 0, tags, blockIdx * BLOCK_TAG_SIZE, BLOCK_TAG_SIZE)
                                fos.write(buf, 0, read)
                                processed += read
                                blockIdx++
                                listener?.onProgress(TaskProgress(TaskStage.SIGNING, processed, payloadSize, inputFile.name))
                            }
                        }
                    } finally {
                        buf.fill(0)
                    }
                }
                if (tags.isNotEmpty()) {
                    RandomAccessFile(tempOut, "rw").use { raf ->
                        raf.seek(metaTableOffset)
                        raf.write(tags)
                    }
                }
            }

            return EdatCryptoResult(
                outputFile = outputFile,
                contentId = cleanCid,
                version = options.version,
                isSdat = options.isSdat,
                payloadSize = payloadSize,
                blockCount = blockCount,
            )
        } finally {
            contentKey.fill(0)
            derived.clear()
        }
    }

    fun decrypt(
        inputFile: File,
        outputFile: File,
        keySet: UserKeySet,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): EdatCryptoResult {
        val info = NpdHeaderInspector.inspectFile(inputFile)
        require(info.version in 2..4) { "Versão EDAT/SDAT não suportada: ${info.version}" }
        val header = ByteArray(NpdHeaderInspector.HEADER_SIZE)
        FileInputStream(inputFile).use { fis ->
            val read = readExact(fis, header)
            if (read != header.size) throw IllegalArgumentException("Cabeçalho NPD truncado.")
        }
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val blockSize = bb.getInt(0x68)
        val blockCount = bb.getInt(0x6C)
        if (blockSize !in MIN_BLOCK_SIZE..MAX_BLOCK_SIZE ||
            (blockSize and (blockSize - 1)) != 0 ||
            blockSize % 16 != 0 ||
            blockCount < 0
        ) {
            throw IllegalArgumentException("Metadados de bloco EDAT/SDAT inválidos.")
        }
        val expectedBlockCount = if (info.payloadSize <= 0L) 0L else (info.payloadSize - 1L) / blockSize.toLong() + 1L
        if (info.payloadSize < 0L || blockCount.toLong() != expectedBlockCount) {
            throw IllegalArgumentException("Contagem de blocos EDAT/SDAT inconsistente com o payload.")
        }
        val metaTableBytes = blockCount.toLong() * BLOCK_TAG_SIZE
        if (metaTableBytes > MAX_META_TABLE_BYTES) {
            throw IllegalArgumentException("Tabela de hashes EDAT/SDAT excede o limite de segurança.")
        }
        val headerAndMeta = NpdHeaderInspector.HEADER_SIZE.toLong() + metaTableBytes
        if (info.payloadSize > inputFile.length() - headerAndMeta) {
            throw IllegalArgumentException("Arquivo EDAT/SDAT truncado ou metadados corrompidos.")
        }

        val preferC00First = info.licenseType == 2
        val contentKey = keySet.resolveContentKey(info.contentId, preferC00 = preferC00First)
            ?: keySet.resolveContentKey(info.contentId, preferC00 = !preferC00First)
            ?: throw IllegalStateException("Chave ausente para descriptografar ${info.contentId}.")
        val derived = deriveKeys(contentKey, info.contentId, info.version)
        try {
            val expectedHeaderMac = header.copyOfRange(0x70, 0x80)
            val actualHeaderMac = computeHmac16(derived.macKey, header, 0, 0x70)
            if (!MessageDigest.isEqual(expectedHeaderMac, actualHeaderMac)) {
                throw SecurityException("MAC do cabeçalho NPD inválido (chave incorreta ou arquivo adulterado).")
            }

            val fileSalt = header.copyOfRange(0x40, 0x50)
            listener?.onProgress(TaskProgress(TaskStage.VERIFYING, 0L, info.payloadSize, inputFile.name))

            withTemporaryOutput(outputFile) { tempOut ->
                FileInputStream(inputFile).use { fis ->
                    var skipped = 0L
                    while (skipped < NpdHeaderInspector.HEADER_SIZE.toLong()) {
                        val s = fis.skip(NpdHeaderInspector.HEADER_SIZE.toLong() - skipped)
                        if (s <= 0) error("Falha ao ler tabela de hashes EDAT.")
                        skipped += s
                    }
                    val tags = ByteArray(metaTableBytes.toInt())
                    if (tags.isNotEmpty() && readExact(fis, tags) != tags.size) {
                        throw IllegalArgumentException("Tabela de hashes EDAT truncada.")
                    }

                    FileOutputStream(tempOut).use { fos ->
                        val buf = ByteArray(blockSize)
                        val blocksPerChunk = (blockSize / 16).toLong()
                        var remaining = info.payloadSize
                        var processed = 0L
                        var blockIdx = 0
                        try {
                            while (remaining > 0L) {
                                cancellation.throwIfCancelled()
                                val toRead = minOf(blockSize.toLong(), remaining).toInt()
                                val read = readExactLen(fis, buf, toRead)
                                if (read != toRead) throw IllegalArgumentException("Bloco EDAT truncado ($blockIdx).")
                                val expectedTag = tags.copyOfRange(blockIdx * BLOCK_TAG_SIZE, (blockIdx + 1) * BLOCK_TAG_SIZE)
                                val actualTag = computeBlockMac(derived.macKey, blockIdx, buf, read)
                                if (!MessageDigest.isEqual(expectedTag, actualTag)) {
                                    throw SecurityException("Bloco $blockIdx adulterado ou chave EDAT inválida.")
                                }
                                val startCounter = blockIdx.toLong() * blocksPerChunk
                                val nonceBase = buildCtrNonceBase(fileSalt)
                                crypto.xorAes128Ctr(derived.encKey, nonceBase, startCounter, buf, 0, read)
                                fos.write(buf, 0, read)
                                processed += read
                                remaining -= read
                                blockIdx++
                                listener?.onProgress(TaskProgress(TaskStage.VERIFYING, processed, info.payloadSize, inputFile.name))
                            }
                        } finally {
                            buf.fill(0)
                        }
                    }
                }
            }

            return EdatCryptoResult(
                outputFile = outputFile,
                contentId = info.contentId,
                version = info.version,
                isSdat = info.isSdat,
                payloadSize = info.payloadSize,
                blockCount = blockCount,
            )
        } finally {
            contentKey.fill(0)
            derived.clear()
        }
    }

    /** Cria um arquivo C00.EDAT mínimo assinado/cifrado com a chave de conteúdo do usuário. */
    fun createC00Edat(
        contentId: String,
        outputFile: File,
        keySet: UserKeySet,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): EdatCryptoResult {
        val tempPlain = File.createTempFile("celldroid_c00_", ".bin", outputFile.parentFile)
        return try {
            val payload = ByteArray(16)
            ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).putInt(0, 0x43303000) // "C00\0"
            tempPlain.writeBytes(payload)
            encrypt(
                inputFile = tempPlain,
                outputFile = outputFile,
                keySet = keySet,
                options = EdatEncryptOptions(
                    contentId = contentId,
                    version = 3,
                    licenseType = 2,
                    isSdat = false,
                    blockSize = 0x4000,
                    preferC00Seed = true,
                ),
                listener = listener,
                cancellation = cancellation,
            )
        } finally {
            tempPlain.delete()
        }
    }

    private class DerivedKeys(val encKey: ByteArray, val macKey: ByteArray) {
        fun clear() {
            encKey.fill(0)
            macKey.fill(0)
        }
    }

    private fun deriveKeys(contentKey: ByteArray, contentId: String, version: Int): DerivedKeys {
        val info = "CDEDAT-v$version:$contentId".toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(contentKey, "HmacSHA256"))
        val okm = mac.doFinal(info)
        return try {
            DerivedKeys(okm.copyOfRange(0, 16), okm.copyOfRange(16, 32))
        } finally {
            okm.fill(0)
        }
    }

    /** Base CTR de 128 bits: 8 bytes de nonce aleatório + contador linear de 64 bits em 0 (NIST SP 800-38A). */
    private fun buildCtrNonceBase(fileSalt: ByteArray): ByteArray {
        val nonce = ByteArray(16)
        System.arraycopy(fileSalt, 0, nonce, 0, 8)
        return nonce
    }

    private fun computeBlockMac(macKey: ByteArray, blockIdx: Int, data: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(macKey, "HmacSHA1"))
        val idxBytes = byteArrayOf(
            (blockIdx ushr 24).toByte(),
            (blockIdx ushr 16).toByte(),
            (blockIdx ushr 8).toByte(),
            blockIdx.toByte(),
        )
        mac.update(idxBytes)
        mac.update(data, 0, length)
        return mac.doFinal().copyOf(BLOCK_TAG_SIZE)
    }

    private fun computeHmac16(macKey: ByteArray, data: ByteArray, offset: Int, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(macKey, "HmacSHA1"))
        mac.update(data, offset, length)
        return mac.doFinal().copyOf(BLOCK_TAG_SIZE)
    }

    private fun readFullBlock(fis: FileInputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = fis.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun readExact(fis: FileInputStream, buf: ByteArray): Int = readExactLen(fis, buf, buf.size)

    private fun readExactLen(fis: FileInputStream, buf: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = fis.read(buf, total, length - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    companion object {
        private const val NPD_MAGIC = 0x4E504400
        private const val BLOCK_TAG_SIZE = 16
        private const val MIN_BLOCK_SIZE = 1024
        private const val MAX_BLOCK_SIZE = 4 * 1024 * 1024
        private const val MAX_META_TABLE_BYTES = 64L * 1024L * 1024L
    }
}
