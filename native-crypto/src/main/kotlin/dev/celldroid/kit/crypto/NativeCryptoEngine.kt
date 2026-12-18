package dev.celldroid.kit.crypto

import dev.celldroid.core.crypto.Aes128Cmac
import dev.celldroid.core.crypto.EcdsaSignature
import dev.celldroid.core.crypto.JvmStreamingSha1
import dev.celldroid.core.crypto.JvmStreamingSha256
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.crypto.StreamingAes128Cmac
import dev.celldroid.core.crypto.StreamingSha1
import dev.celldroid.core.crypto.StreamingSha256
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

class NativeCryptoEngine private constructor(private val threads: Int) : PkgCryptoEngine {
    private val arch = hardwareArch()

    /** Ex.: "ARMv8 AES+SHA1" ou "x86_64 AES" quando há aceleração ativa; `null` no caminho portátil. */
    override val hardwareAcceleration: String? = hardwareSummary()

    override val engineName: String = when {
        hardwareAcceleration == null -> "Nativo (C11)"
        arch == HW_ARCH_ARM64 -> "Nativo (C11 · ARMv8 HW)"
        arch == HW_ARCH_X86_64 -> "Nativo (C11 · x86_64 HW)"
        else -> "Nativo (C11 · HW)"
    }

    private val features = hardwareFeatures()

    override val isNative: Boolean = true
    override val hasHardwareAes: Boolean = (features and HW_AES) != 0
    override val hasHardwareSha1: Boolean = (features and HW_SHA1) != 0
    override val hasHardwareSha2: Boolean = (features and HW_SHA2) != 0
    override val configuredThreads: Int = threads

    override fun withThreads(threads: Int): PkgCryptoEngine {
        val clamped = threads.coerceIn(1, MAX_THREADS)
        return if (clamped == this.threads) this else createOrNull(clamped) ?: this
    }

    /**
     * Com instruções SHA-1 de hardware ativas, usa o fluxo C11 zero-copy. Sem elas, o provedor da
     * plataforma (intrínsecos do runtime / BoringSSL, já acelerados) supera o C portátil e é usado.
     */
    override fun newStreamingSha1(): StreamingSha1 =
        if (features and HW_SHA1 != 0) NativeStreamingSha1() else JvmStreamingSha1()

    /** Com instruções SHA-256 de hardware ativas, usa o fluxo C11 zero-copy. */
    override fun newStreamingSha256(): StreamingSha256 =
        if (features and HW_SHA2 != 0) NativeStreamingSha256() else JvmStreamingSha256()

    /** Mesmo critério de [newStreamingSha1], com as instruções AES de hardware. */
    override fun newStreamingAes128Cmac(key16: ByteArray): StreamingAes128Cmac {
        requireBlockSized(key16, "A chave AES")
        return if (features and HW_AES != 0) NativeStreamingAes128Cmac(key16) else Aes128Cmac(key16)
    }

    override fun xorDebugKeystream(
        qaDigest16: ByteArray,
        startBlock: Long,
        data: ByteArray,
        offset: Int,
        length: Int,
    ) {
        requireBlockSized(qaDigest16, "O digest QA")
        requireStartBlock(startBlock)
        requireArrayRange(data, offset, length)
        NativeCryptoBridge.xorArray(qaDigest16, null, startBlock, data, offset, length, threads)
    }

    override fun xorDebugKeystreamDirect(
        qaDigest16: ByteArray,
        startBlock: Long,
        buffer: ByteBuffer,
        length: Int,
    ) {
        requireBlockSized(qaDigest16, "O digest QA")
        requireStartBlock(startBlock)
        val offset = directOffset(buffer, length)
        NativeCryptoBridge.xorDirect(qaDigest16, null, startBlock, buffer, offset, length, threads)
    }

    override fun xorAes128Ctr(
        key16: ByteArray,
        iv16: ByteArray,
        startBlock: Long,
        data: ByteArray,
        offset: Int,
        length: Int,
    ) {
        requireBlockSized(key16, "A chave AES")
        requireBlockSized(iv16, "O IV")
        requireStartBlock(startBlock)
        requireArrayRange(data, offset, length)
        NativeCryptoBridge.xorArray(key16, iv16, startBlock, data, offset, length, threads)
    }

    override fun xorAes128CtrDirect(
        key16: ByteArray,
        iv16: ByteArray,
        startBlock: Long,
        buffer: ByteBuffer,
        length: Int,
    ) {
        requireBlockSized(key16, "A chave AES")
        requireBlockSized(iv16, "O IV")
        requireStartBlock(startBlock)
        val offset = directOffset(buffer, length)
        NativeCryptoBridge.xorDirect(key16, iv16, startBlock, buffer, offset, length, threads)
    }

    override fun xorDualDirect(
        srcKeyOrDigest: ByteArray,
        srcIv: ByteArray?,
        dstKeyOrDigest: ByteArray,
        dstIv: ByteArray?,
        startBlock: Long,
        buffer: ByteBuffer,
        length: Int,
    ) {
        requireBlockSized(srcKeyOrDigest, "A chave ou digest de origem")
        if (srcIv != null) requireBlockSized(srcIv, "O IV de origem")
        requireBlockSized(dstKeyOrDigest, "A chave ou digest de destino")
        if (dstIv != null) requireBlockSized(dstIv, "O IV de destino")
        requireStartBlock(startBlock)
        val offset = directOffset(buffer, length)
        if (length == 0) return
        NativeCryptoBridge.xorDualDirect(
            srcKeyOrDigest, srcIv, dstKeyOrDigest, dstIv, startBlock, buffer, offset, length, threads,
        )
    }

    override fun aes128CbcSectors(
        key16: ByteArray,
        startLba: Long,
        data: ByteArray,
        offset: Int,
        sectorCount: Int,
        encrypt: Boolean,
        threads: Int,
    ) {
        require(key16.size == 16) { "AES-128 requer chave de 16 bytes." }
        requireStartLba(startLba)
        require(offset >= 0 && sectorCount >= 0) { "Offset ou quantidade de setores inválidos." }
        require(threads >= 1) { "Número de threads inválido: $threads." }
        val totalBytes = offset.toLong() + sectorCount.toLong() * 2048L
        require(totalBytes <= data.size.toLong()) { "Intervalo de setores fora dos limites do vetor." }
        if (sectorCount == 0) return
        NativeCryptoBridge.aes128CbcSectorsArray(
            key16, startLba, data, offset, sectorCount, encrypt, threads,
        )
    }

    override fun aes128CbcSectorsDirect(
        key16: ByteArray,
        startLba: Long,
        buffer: ByteBuffer,
        sectorCount: Int,
        encrypt: Boolean,
        threads: Int,
    ) {
        require(key16.size == 16) { "AES-128 requer chave de 16 bytes." }
        requireStartLba(startLba)
        require(buffer.isDirect && !buffer.isReadOnly) { "O buffer precisa ser direto e gravável." }
        require(sectorCount >= 0 && threads >= 1) { "Quantidade de setores ou threads inválida." }
        val totalBytes = sectorCount.toLong() * 2048L
        require(totalBytes <= buffer.remaining().toLong()) { "Intervalo de setores fora dos limites do buffer." }
        if (sectorCount == 0) return
        NativeCryptoBridge.aes128CbcSectorsDirect(
            key16, startLba, buffer, buffer.position(), sectorCount, encrypt, threads,
        )
    }

    override fun aes128Cmac(key16: ByteArray, data: ByteArray, offset: Int, length: Int): ByteArray {
        requireBlockSized(key16, "A chave AES")
        requireArrayRange(data, offset, length)
        return NativeCryptoBridge.digest(key16, data, offset, length)
    }

    override fun sha1(data: ByteArray, offset: Int, length: Int): ByteArray {
        requireArrayRange(data, offset, length)
        return NativeCryptoBridge.digest(null, data, offset, length)
    }

    override fun sha256(data: ByteArray, offset: Int, length: Int): ByteArray {
        requireArrayRange(data, offset, length)
        return NativeCryptoBridge.sha256(data, offset, length)
    }

    override fun hanEcdsaSign(sha1Hash20: ByteArray): EcdsaSignature {
        requireSha1(sha1Hash20)
        val signature = checkNotNull(NativeCryptoBridge.hanSign(hanParameters, sha1Hash20)) {
            "Não foi possível gerar a assinatura HAN."
        }
        return EcdsaSignature(signature.copyOfRange(0, 20), signature.copyOfRange(20, 40))
    }

    override fun hanEcdsaVerify(sha1Hash20: ByteArray, signature: EcdsaSignature): Boolean {
        requireSha1(sha1Hash20)
        return NativeCryptoBridge.hanVerify(hanParameters, sha1Hash20, signature.toBytes40())
    }

    /**
     * Verifica uma assinatura Ed25519 pura (RFC 8032) no motor C11. Rejeita `S >= L`, codificações
     * não canônicas de A/R e pontos de pequena ordem. A mensagem é copiada (sem região crítica).
     */
    fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean =
        verifyEd25519(publicKey32, message, signature64)

    companion object {
        private val hanParameters = with(PkgCryptoConstants) {
            EC_P + EC_A + EC_B + EC_N + EC_GX + EC_GY + HAN_EC_PRIV + HAN_EC_PUB_X + HAN_EC_PUB_Y
        }

        const val HW_AES = 1
        const val HW_SHA1 = 2
        const val HW_SHA2 = 4

        const val HW_ARCH_NONE = 0
        const val HW_ARCH_ARM64 = 1
        const val HW_ARCH_X86_64 = 2

        fun isLoaded(): Boolean = NativeCryptoBridge.isLoaded

        /** Bits de aceleração por hardware ativos ([HW_AES], [HW_SHA1], [HW_SHA2]); 0 sem biblioteca ou sem hardware. */
        fun hardwareFeatures(): Int = if (isLoaded()) NativeCryptoBridge.hardwareFeatures() else 0

        /** Arquitetura com aceleração ativa ([HW_ARCH_NONE], [HW_ARCH_ARM64], [HW_ARCH_X86_64]). */
        fun hardwareArch(): Int = if (isLoaded()) NativeCryptoBridge.hardwareArch() else HW_ARCH_NONE

        /** Resumo legível da aceleração ativa (ex.: "ARMv8 AES+SHA1+SHA2", "x86_64 AES") ou `null`. */
        fun hardwareSummary(): String? = describeHardware(hardwareFeatures(), hardwareArch())

        internal fun describeHardware(features: Int, arch: Int = HW_ARCH_ARM64): String? {
            val parts = buildList {
                if (features and HW_AES != 0) add("AES")
                if (features and HW_SHA1 != 0) add("SHA1")
                if (features and HW_SHA2 != 0) add("SHA2")
            }
            if (parts.isEmpty()) return null
            val prefix = when (arch) {
                HW_ARCH_ARM64 -> "ARMv8"
                HW_ARCH_X86_64 -> "x86_64"
                else -> return null
            }
            return "$prefix ${parts.joinToString("+")}"
        }

        const val MAX_THREADS = 16
        private val instanceCache = ConcurrentHashMap<Int, NativeCryptoEngine>()

        fun createOrNull(
            threads: Int = Runtime.getRuntime().availableProcessors(),
        ): NativeCryptoEngine? {
            require(threads > 0) { "O número de threads deve ser maior que zero." }
            if (!isLoaded()) return null
            val clamped = threads.coerceAtMost(MAX_THREADS)
            return instanceCache.computeIfAbsent(clamped) { NativeCryptoEngine(it) }
        }

        internal fun requireBlockSized(value: ByteArray, parameter: String) {
            require(value.size == 16) { "$parameter deve ter 16 bytes." }
        }

        internal fun requireStartBlock(startBlock: Long) {
            require(startBlock >= 0) { "O bloco inicial deve ser maior ou igual a zero." }
        }

        internal fun requireArrayRange(data: ByteArray, offset: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset <= data.size && length <= data.size - offset) {
                "Intervalo fora dos limites do array."
            }
        }

        internal fun directOffset(buffer: ByteBuffer, length: Int): Int {
            require(buffer.isDirect && !buffer.isReadOnly) { "O buffer precisa ser direto e gravável." }
            require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer." }
            return buffer.position()
        }

        internal fun requireStartLba(startLba: Long) {
            require(startLba >= 0) { "O LBA inicial deve ser maior ou igual a zero." }
        }

        internal fun requireEd25519Sizes(publicKey32: ByteArray, signature64: ByteArray) {
            require(publicKey32.size == ED25519_PUBLIC_KEY_SIZE) { "A chave pública Ed25519 deve ter 32 bytes." }
            require(signature64.size == ED25519_SIGNATURE_SIZE) { "A assinatura Ed25519 deve ter 64 bytes." }
        }

        const val ED25519_PUBLIC_KEY_SIZE = 32
        const val ED25519_SIGNATURE_SIZE = 64

        /**
         * Verificação Ed25519 sem escolher número de threads (não usa paralelismo).
         * Exige a biblioteca nativa carregada ([isLoaded]).
         */
        fun verifyEd25519(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean {
            requireEd25519Sizes(publicKey32, signature64)
            check(isLoaded()) { "Biblioteca nativa indisponível." }
            return NativeCryptoBridge.ed25519Verify(publicKey32, message, signature64)
        }

        internal fun requireSha1(value: ByteArray) {
            require(value.size == 20) { "O hash SHA-1 deve ter 20 bytes." }
        }
    }
}

/**
 * Fluxo SHA-1/CMAC no motor C11. O estado vive em um pequeno `ByteBuffer.allocateDirect` deste
 * objeto: não há memória nativa a liberar (nem `close()`), e o coletor recupera tudo junto.
 */
internal open class NativeStream protected constructor(initContext: (ByteBuffer) -> Unit) {
    private val context: ByteBuffer = ByteBuffer.allocateDirect(contextSize)

    private companion object {
        val contextSize: Int by lazy { NativeCryptoBridge.streamContextSize() }
    }

    init {
        initContext(context)
    }

    fun update(data: ByteArray, offset: Int, length: Int) {
        NativeCryptoEngine.requireArrayRange(data, offset, length)
        if (length > 0) NativeCryptoBridge.streamUpdateArray(context, data, offset, length)
    }

    fun updateDirect(buffer: ByteBuffer, length: Int) {
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer." }
        if (length == 0) return
        when {
            // Zero cópia: o C lê do endereço do buffer direto; position/limit não mudam.
            buffer.isDirect -> NativeCryptoBridge.streamUpdateDirect(context, buffer, buffer.position(), length)
            buffer.hasArray() -> update(buffer.array(), buffer.arrayOffset() + buffer.position(), length)
            else -> {
                val tmp = ByteArray(length)
                buffer.duplicate().get(tmp)
                update(tmp, 0, length)
            }
        }
    }

    protected fun finish(keepState: Boolean): ByteArray = NativeCryptoBridge.streamFinal(context, keepState)
}

internal class NativeStreamingSha1 :
    NativeStream({ NativeCryptoBridge.streamInit(it, null) }), StreamingSha1 {
    override fun snapshotDigest(): ByteArray = finish(keepState = true)

    override fun doFinal(): ByteArray = finish(keepState = false)
}

internal class NativeStreamingSha256 :
    NativeStream({ NativeCryptoBridge.streamInitSha256(it) }), StreamingSha256 {
    override fun snapshotDigest(): ByteArray = finish(keepState = true)

    override fun doFinal(): ByteArray = finish(keepState = false)
}

internal class NativeStreamingAes128Cmac(key16: ByteArray) :
    NativeStream({ ctx ->
        NativeCryptoEngine.requireBlockSized(key16, "A chave AES")
        NativeCryptoBridge.streamInit(ctx, key16)
    }), StreamingAes128Cmac {
    override fun doFinal(): ByteArray = finish(keepState = false)
}
