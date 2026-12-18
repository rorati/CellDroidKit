package dev.celldroid.core.self

import dev.celldroid.core.crypto.EcCurveParams
import dev.celldroid.core.crypto.GenericEcdsa160
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.ScetoolKeyEntry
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
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class SelfSignOptions(
    val contentId: String? = null,
    val preferredSelfType: String? = null,
    val appVersion: Long = 0x0001000000000000L,
    val authId: Long = 0x1010000001000003L,
    val selfType: Int = 4,
    val verifySignatureOnDecrypt: Boolean = true,
)

data class SelfSignResult(
    val outputFile: File,
    val payloadSize: Long,
    val totalSize: Long,
    val keyEntryName: String,
    val curveName: String,
)

/**
 * Motor clean-room autenticado de empacotamento/assinatura, descriptografia e reassinatura de
 * executáveis no perfil local `CDS1` em streaming, operando exclusivamente com chaves do usuário
 * via [UserKeySet]. Não embute nenhuma chave real e não declara interoperabilidade binária com
 * ferramentas externas sem validação por vetores independentes.
 */
class SelfSignerEngine(
    private val governor: PkgPerformanceGovernor? = null,
    private val random: SecureRandom = SecureRandom(),
) {
    private val crypto = JvmPkgCryptoEngine(random)

    fun signElfToSelf(
        inputElf: File,
        outputSelf: File,
        keySet: UserKeySet,
        options: SelfSignOptions = SelfSignOptions(),
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): SelfSignResult {
        require(inputElf.isFile && inputElf.length() >= 0x40L) {
            "Arquivo ELF de entrada inválido ou menor que 64 bytes."
        }
        val (keyEntry, curve) = keySet.findSelfSigningKey(options.preferredSelfType)
            ?: throw IllegalStateException("Nenhuma chave SELF com curva elíptica correspondente foi importada.")
        val erk = keyEntry.erk ?: error("Chave ERK ausente.")
        val riv = keyEntry.riv ?: error("Vetor RIV ausente.")
        val priv = keyEntry.priv ?: error("Chave privada ECDSA ausente.")

        val payloadSize = inputElf.length()
        val chunkSize = resolveChunkBytes(payloadSize, inputElf)
        val header = ByteArray(FIXED_HEADER_SIZE)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)

        val metaKey = ByteArray(16).also(random::nextBytes)
        val metaIv = ByteArray(16).also(random::nextBytes)
        val dataKey = ByteArray(16).also(random::nextBytes)
        val dataIv = ByteArray(16).also(random::nextBytes)

        val metaInfoPlain = ByteArray(META_INFO_SIZE)
        val sectionMetaPlain = ByteArray(SECTION_META_SIZE)
        try {
            val elfMagicBuf = ByteArray(4)
            FileInputStream(inputElf).use { fis ->
                if (readFullChunk(fis, elfMagicBuf, 4) != 4 ||
                    ByteBuffer.wrap(elfMagicBuf).order(ByteOrder.BIG_ENDIAN).getInt(0) != FselfBuilder.ELF_MAGIC
                ) {
                    throw SelfFormatException("Arquivo de entrada não possui cabeçalho ELF válido.")
                }
            }

            System.arraycopy(metaKey, 0, metaInfoPlain, 0, 16)
            System.arraycopy(metaIv, 0, metaInfoPlain, 32, 16)
            val metaInfoEnc = cbcTransform(Cipher.ENCRYPT_MODE, erk, riv, metaInfoPlain)

            System.arraycopy(dataKey, 0, sectionMetaPlain, 0, 16)
            System.arraycopy(dataIv, 0, sectionMetaPlain, 16, 16)

            val coordLen = curve.coordinateByteLength()
            if (coordLen > MAX_COORD_BYTES) {
                throw IllegalArgumentException("Tamanho de coordenada da curva não suportado: $coordLen bytes.")
            }

            // Cabeçalho SCE compatível com SelfInspector (magic SCE\0, flags=0x0001).
            bb.putInt(0x00, SCE_MAGIC)
            bb.putInt(0x04, SCE_VERSION)
            bb.putShort(0x08, 0x0001) // flags != 0x8000 => SELF assinado
            bb.putShort(0x0A, 0x0001) // header_type = SELF
            bb.putInt(0x0C, META_INFO_OFFSET - 0x20)
            bb.putLong(0x10, FIXED_HEADER_SIZE.toLong())
            bb.putLong(0x18, payloadSize)
            bb.putLong(0x28, APP_INFO_OFFSET.toLong())
            bb.putLong(0x30, ELF_HEADER_OFFSET.toLong())
            bb.putLong(0x48, SECTION_INFO_OFFSET.toLong())
            bb.putLong(0x50, 0L)
            bb.putLong(0x58, CONTROL_INFO_OFFSET.toLong())
            bb.putLong(0x60, 0L)

            // AppInfo
            bb.putLong(APP_INFO_OFFSET + 0x00, options.authId)
            bb.putInt(APP_INFO_OFFSET + 0x08, 0x01000002)
            bb.putInt(APP_INFO_OFFSET + 0x0C, options.selfType)
            bb.putLong(APP_INFO_OFFSET + 0x10, options.appVersion)

            // Copia primeiros 64 bytes do cabeçalho ELF.
            FileInputStream(inputElf).use { fis ->
                val ehdr = ByteArray(0x40)
                val n = readFullChunk(fis, ehdr, ehdr.size)
                if (n > 0) System.arraycopy(ehdr, 0, header, ELF_HEADER_OFFSET, n)
            }

            // SectionInfo único para o payload em streaming.
            bb.putLong(SECTION_INFO_OFFSET + 0x00, FIXED_HEADER_SIZE.toLong())
            bb.putLong(SECTION_INFO_OFFSET + 0x08, payloadSize)
            bb.putInt(SECTION_INFO_OFFSET + 0x10, 0x00000001) // não comprimido
            bb.putInt(SECTION_INFO_OFFSET + 0x1C, 0x00000003) // cifrado

            // MetadataInfo cifrado com erk/riv do usuário.
            System.arraycopy(metaInfoEnc, 0, header, META_INFO_OFFSET, META_INFO_SIZE)

            // Identificador de chave e tamanho da assinatura.
            bb.putInt(SIGN_META_OFFSET + 0x00, FORMAT_TAG)
            bb.putInt(SIGN_META_OFFSET + 0x04, coordLen)

            listener?.onProgress(TaskProgress(TaskStage.SIGNING, 0L, payloadSize, inputElf.name))
            withTemporaryOutput(outputSelf) { tempOut ->
                val payloadDigest = MessageDigest.getInstance("SHA-256")
                FileOutputStream(tempOut).use { fos ->
                    fos.write(header)
                    val buf = ByteArray(chunkSize)
                    var processed = 0L
                    try {
                        FileInputStream(inputElf).use { fis ->
                            while (true) {
                                cancellation.throwIfCancelled()
                                val read = readFullChunk(fis, buf, buf.size)
                                if (read <= 0) break
                                payloadDigest.update(buf, 0, read)
                                val startBlock = processed / 16L
                                crypto.xorAes128Ctr(dataKey, dataIv, startBlock, buf, 0, read)
                                fos.write(buf, 0, read)
                                processed += read
                                listener?.onProgress(TaskProgress(TaskStage.SIGNING, processed, payloadSize, inputElf.name))
                            }
                        }
                    } finally {
                        buf.fill(0)
                    }
                }

                // Salva digest SHA-256 do payload plaintext em sectionMetaPlain e cifra com metaKey/metaIv.
                System.arraycopy(payloadDigest.digest(), 0, sectionMetaPlain, 32, 32)
                val sectionMetaEnc = sectionMetaPlain.clone()
                crypto.xorAes128Ctr(metaKey, metaIv, 0L, sectionMetaEnc, 0, sectionMetaEnc.size)
                System.arraycopy(sectionMetaEnc, 0, header, SECTION_META_OFFSET, SECTION_META_SIZE)

                // Assina digest SHA-1 sobre todo o cabeçalho até SIGN_OFFSET (excluindo slot de assinatura).
                val sigDigest = crypto.sha1(header, 0, SIGNATURE_OFFSET)
                val sig = GenericEcdsa160.sign(curve, priv, sigDigest, random)
                System.arraycopy(sig.r, 0, header, SIGNATURE_OFFSET, coordLen)
                System.arraycopy(sig.s, 0, header, SIGNATURE_OFFSET + coordLen, coordLen)

                RandomAccessFile(tempOut, "rw").use { raf ->
                    raf.seek(0L)
                    raf.write(header)
                }
            }

            return SelfSignResult(
                outputFile = outputSelf,
                payloadSize = payloadSize,
                totalSize = FIXED_HEADER_SIZE.toLong() + payloadSize,
                keyEntryName = keyEntry.name,
                curveName = curve.name,
            )
        } finally {
            metaKey.fill(0)
            metaIv.fill(0)
            dataKey.fill(0)
            dataIv.fill(0)
            metaInfoPlain.fill(0)
            sectionMetaPlain.fill(0)
        }
    }

    fun decryptSelfToElf(
        inputSelf: File,
        outputElf: File,
        keySet: UserKeySet,
        options: SelfSignOptions = SelfSignOptions(),
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): SelfSignResult {
        require(inputSelf.isFile && inputSelf.length() >= FIXED_HEADER_SIZE.toLong()) {
            "Arquivo SELF inválido ou truncado."
        }
        val keyEntry = keySet.findSelfDecryptKey(options.preferredSelfType)
            ?: throw IllegalStateException("Nenhuma chave SELF de descriptografia foi importada.")
        val erk = keyEntry.erk ?: error("Chave ERK ausente.")
        val riv = keyEntry.riv ?: error("Vetor RIV ausente.")

        val header = ByteArray(FIXED_HEADER_SIZE)
        FileInputStream(inputSelf).use { fis ->
            var off = 0
            while (off < FIXED_HEADER_SIZE) {
                val n = fis.read(header, off, FIXED_HEADER_SIZE - off)
                if (n <= 0) error("Cabeçalho SELF incompleto.")
                off += n
            }
        }
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        if (bb.getInt(0x00) != SCE_MAGIC) {
            throw SelfFormatException("Assinatura SCE\\0 ausente no arquivo de entrada.")
        }
        if (bb.getInt(SIGN_META_OFFSET + 0x00) != FORMAT_TAG) {
            throw SelfFormatException("Cabeçalho de assinatura não suportado ou incompatível.")
        }
        val payloadSize = bb.getLong(0x18)
        if (payloadSize < 0L || FIXED_HEADER_SIZE.toLong() + payloadSize > inputSelf.length()) {
            throw SelfFormatException("Tamanho do payload ELF fora dos limites do arquivo SELF.")
        }
        val coordLen = bb.getInt(SIGN_META_OFFSET + 0x04)
        if (coordLen !in 20..MAX_COORD_BYTES) {
            throw SelfFormatException("Comprimento de assinatura inválido: $coordLen bytes.")
        }

        val curve = resolveVerifyCurve(keyEntry, keySet)
        if (options.verifySignatureOnDecrypt) {
            if (curve == null) {
                throw SecurityException("Curva elíptica ausente para verificar assinatura do executável.")
            }
            val pubBytes = keyEntry.pub ?: keyEntry.priv?.let { GenericEcdsa160.derivePublicKey(curve, it) }
                ?: throw SecurityException("Chave pública ECDSA ausente para verificar assinatura do executável.")
            val r = header.copyOfRange(SIGNATURE_OFFSET, SIGNATURE_OFFSET + coordLen)
            val s = header.copyOfRange(SIGNATURE_OFFSET + coordLen, SIGNATURE_OFFSET + coordLen * 2)
            val sigDigest = crypto.sha1(header, 0, SIGNATURE_OFFSET)
            if (!GenericEcdsa160.verify(curve, pubBytes, sigDigest, GenericEcdsa160.SignaturePair(r, s))) {
                throw SecurityException("Assinatura ECDSA do executável SELF inválida ou arquivo adulterado.")
            }
        }

        val metaInfoEnc = header.copyOfRange(META_INFO_OFFSET, META_INFO_OFFSET + META_INFO_SIZE)
        val metaInfoPlain = cbcTransform(Cipher.DECRYPT_MODE, erk, riv, metaInfoEnc)
        val metaKey = metaInfoPlain.copyOfRange(0, 16)
        val metaIv = metaInfoPlain.copyOfRange(32, 48)

        val sectionMeta = header.copyOfRange(SECTION_META_OFFSET, SECTION_META_OFFSET + SECTION_META_SIZE)
        crypto.xorAes128Ctr(metaKey, metaIv, 0L, sectionMeta, 0, sectionMeta.size)
        val dataKey = sectionMeta.copyOfRange(0, 16)
        val dataIv = sectionMeta.copyOfRange(16, 32)
        val expectedHash = sectionMeta.copyOfRange(32, 64)

        try {
            val chunkSize = resolveChunkBytes(payloadSize, inputSelf)
            listener?.onProgress(TaskProgress(TaskStage.VERIFYING, 0L, payloadSize, inputSelf.name))
            withTemporaryOutput(outputElf) { tempOut ->
                val digest = MessageDigest.getInstance("SHA-256")
                FileInputStream(inputSelf).use { fis ->
                    var skipped = 0L
                    while (skipped < FIXED_HEADER_SIZE.toLong()) {
                        val s = fis.skip(FIXED_HEADER_SIZE.toLong() - skipped)
                        if (s <= 0) error("Não foi possível avançar o cabeçalho SELF.")
                        skipped += s
                    }
                    FileOutputStream(tempOut).use { fos ->
                        val buf = ByteArray(chunkSize)
                        var remaining = payloadSize
                        var processed = 0L
                        try {
                            while (remaining > 0L) {
                                cancellation.throwIfCancelled()
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val read = readFullChunk(fis, buf, toRead)
                                if (read <= 0) throw SelfFormatException("Payload SELF truncado.")
                                val startBlock = processed / 16L
                                crypto.xorAes128Ctr(dataKey, dataIv, startBlock, buf, 0, read)
                                digest.update(buf, 0, read)
                                fos.write(buf, 0, read)
                                processed += read
                                remaining -= read
                                listener?.onProgress(TaskProgress(TaskStage.VERIFYING, processed, payloadSize, inputSelf.name))
                            }
                        } finally {
                            buf.fill(0)
                        }
                    }
                }
                if (!MessageDigest.isEqual(expectedHash, digest.digest())) {
                    throw SecurityException("Falha de integridade SHA-256 ao descriptografar SELF (chave incorreta ou arquivo adulterado).")
                }
            }

            return SelfSignResult(
                outputFile = outputElf,
                payloadSize = payloadSize,
                totalSize = payloadSize,
                keyEntryName = keyEntry.name,
                curveName = curve?.name ?: "—",
            )
        } finally {
            metaInfoPlain.fill(0)
            metaKey.fill(0)
            metaIv.fill(0)
            sectionMeta.fill(0)
            dataKey.fill(0)
            dataIv.fill(0)
        }
    }

    fun resignSelf(
        inputSelf: File,
        outputSelf: File,
        keySet: UserKeySet,
        options: SelfSignOptions = SelfSignOptions(),
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): SelfSignResult {
        val tempElf = File.createTempFile("celldroid_resign_", ".elf", outputSelf.parentFile)
        return try {
            decryptSelfToElf(inputSelf, tempElf, keySet, options, listener, cancellation)
            signElfToSelf(tempElf, outputSelf, keySet, options, listener, cancellation)
        } finally {
            tempElf.delete()
        }
    }

    private fun resolveVerifyCurve(entry: ScetoolKeyEntry, keySet: UserKeySet): EcCurveParams? =
        if (entry.ctype != null) keySet.curves[entry.ctype] else keySet.curves.values.singleOrNull()

    private fun resolveChunkBytes(totalSize: Long, source: File): Int {
        val profile = governor?.plan(
            PkgWorkloadStats(
                operation = PkgOperationKind.RESIGN,
                totalBytes = totalSize,
                fileCount = 1,
                smallFileCount = if (totalSize < 128L * 1024L) 1 else 0,
                maxFileBytes = totalSize,
                finalized = true,
                isSharedStorage = source.absolutePath.startsWith("/storage/"),
            ),
            crypto,
        )
        val raw = (profile?.chunkSize ?: DEFAULT_CHUNK_BYTES).coerceIn(64 * 1024, 4 * 1024 * 1024)
        return (raw / 16) * 16
    }

    private fun readFullChunk(fis: FileInputStream, buf: ByteArray, maxBytes: Int): Int {
        var total = 0
        while (total < maxBytes) {
            val n = fis.read(buf, total, maxBytes - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun cbcTransform(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    companion object {
        const val SCE_MAGIC = 0x53434500
        private const val SCE_VERSION = 2
        private const val FORMAT_TAG = 0x43445331 // "CDS1"
        private const val APP_INFO_OFFSET = 0x90
        private const val ELF_HEADER_OFFSET = 0xB0
        private const val SECTION_INFO_OFFSET = 0xF0
        private const val CONTROL_INFO_OFFSET = 0x110
        private const val META_INFO_OFFSET = 0x120
        private const val META_INFO_SIZE = 0x40
        private const val SECTION_META_OFFSET = 0x160
        private const val SECTION_META_SIZE = 0x40
        private const val SIGN_META_OFFSET = 0x1A0
        private const val SIGNATURE_OFFSET = 0x1B0
        private const val MAX_COORD_BYTES = 40
        const val FIXED_HEADER_SIZE = 0x200
        private const val DEFAULT_CHUNK_BYTES = 512 * 1024
    }
}
