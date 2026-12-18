package dev.celldroid.core.crypto

import java.nio.ByteBuffer

data class EcdsaSignature(val r: ByteArray, val s: ByteArray) {
    init {
        require(r.size == 20 && s.size == 20) {
            "Assinatura ECDSA-160 exige r=20B e s=20B (recebido r=${r.size}, s=${s.size})"
        }
    }

    fun toBytes40(): ByteArray = r + s

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EcdsaSignature) return false
        return r.contentEquals(other.r) && s.contentEquals(other.s)
    }

    override fun hashCode(): Int = 31 * r.contentHashCode() + s.contentHashCode()
}

/**
 * SHA-1 incremental. Instâncias não são thread-safe: use uma por fluxo (ou sincronize externamente).
 */
interface StreamingSha1 {
    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset)

    /**
     * Consome [length] bytes a partir de `buffer.position()` **sem** alterar `position` nem `limit`
     * (o buffer é apenas lido). Em buffers diretos o motor nativo lê sem cópia.
     */
    fun updateDirect(buffer: ByteBuffer, length: Int = buffer.remaining())

    /** Digest do que foi consumido até agora; o fluxo continua aceitando dados. */
    fun snapshotDigest(): ByteArray

    /** Digest final; o fluxo é reiniciado para reutilização. */
    fun doFinal(): ByteArray
}

/**
 * SHA-256 incremental. Instâncias não são thread-safe: use uma por fluxo (ou sincronize externamente).
 */
interface StreamingSha256 {
    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset)

    /**
     * Consome [length] bytes a partir de `buffer.position()` **sem** alterar `position` nem `limit`
     * (o buffer é apenas lido). Em buffers diretos o motor nativo lê sem cópia.
     */
    fun updateDirect(buffer: ByteBuffer, length: Int = buffer.remaining())

    /** Digest do que foi consumido até agora; o fluxo continua aceitando dados. */
    fun snapshotDigest(): ByteArray

    /** Digest final; o fluxo é reiniciado para reutilização. */
    fun doFinal(): ByteArray
}

/** AES-128-CMAC (RFC 4493) incremental. Instâncias não são thread-safe. */
interface StreamingAes128Cmac {
    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset)

    /** Consome [length] bytes a partir de `buffer.position()` preservando `position` e `limit`. */
    fun updateDirect(buffer: ByteBuffer, length: Int = buffer.remaining())

    /** MAC final; o fluxo é reiniciado (mesma chave) para reutilização. */
    fun doFinal(): ByteArray
}

interface PkgCryptoEngine {
    val engineName: String

    /** Resumo da aceleração por hardware ativa (ex.: "ARMv8 AES+SHA1"), ou `null` sem aceleração. */
    val hardwareAcceleration: String? get() = null

    val isNative: Boolean get() = false
    val hasHardwareAes: Boolean get() = hardwareAcceleration?.contains("AES") == true
    val hasHardwareSha1: Boolean get() = hardwareAcceleration?.contains("SHA1") == true
    val hasHardwareSha2: Boolean get() = hardwareAcceleration?.contains("SHA2") == true
    val configuredThreads: Int get() = 1

    /** Retorna variante deste motor configurada para [threads] (quando suportado). */
    fun withThreads(threads: Int): PkgCryptoEngine = this

    /** Novo fluxo SHA-1. O motor nativo sobrescreve com a versão C11 sem cópia. */
    fun newStreamingSha1(): StreamingSha1 = JvmStreamingSha1()

    /** Novo fluxo SHA-256. O motor nativo sobrescreve com a versão C11 sem cópia quando há HW. */
    fun newStreamingSha256(): StreamingSha256 = JvmStreamingSha256()

    /** Novo fluxo AES-128-CMAC com [key16]. O motor nativo sobrescreve com a versão C11 sem cópia. */
    fun newStreamingAes128Cmac(key16: ByteArray): StreamingAes128Cmac = Aes128Cmac(key16)

    fun xorDebugKeystream(
        qaDigest16: ByteArray,
        startBlock: Long,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    )

    fun xorDebugKeystreamDirect(
        qaDigest16: ByteArray,
        startBlock: Long,
        buffer: ByteBuffer,
        length: Int,
    ) {
        val tmp = ByteArray(length)
        val pos = buffer.position()
        buffer.get(tmp)
        xorDebugKeystream(qaDigest16, startBlock, tmp, 0, length)
        buffer.position(pos)
        buffer.put(tmp)
        buffer.position(pos)
    }

    fun xorAes128Ctr(
        key16: ByteArray,
        iv16: ByteArray,
        startBlock: Long,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    )

    fun xorAes128CtrDirect(
        key16: ByteArray,
        iv16: ByteArray,
        startBlock: Long,
        buffer: ByteBuffer,
        length: Int,
    ) {
        val tmp = ByteArray(length)
        val pos = buffer.position()
        buffer.get(tmp)
        xorAes128Ctr(key16, iv16, startBlock, tmp, 0, length)
        buffer.position(pos)
        buffer.put(tmp)
        buffer.position(pos)
    }

    /**
     * Troca de cifra em uma passada lógica: remove a cifra de origem e aplica a de destino nos
     * [length] bytes a partir de `buffer.position()` (posição e limite preservados), ambas
     * endereçadas pelo mesmo bloco [startBlock].
     *
     * Cada lado é descrito por chave/digest + IV: `iv == null` = keystream SHA-1 do Modo Padrão
     * (Debug, `keyOrDigest` = digest de QA); `iv != null` = AES-128-CTR (`keyOrDigest` = chave).
     *
     * Se origem e destino forem idênticos (mesmo modo, mesma chave/digest e mesmo IV) os dois XOR
     * se anulam e o método retorna imediatamente, sem tocar no buffer. A implementação padrão
     * aplica a origem e depois o destino; o motor nativo sobrescreve com a versão fundida em C11.
     */
    fun xorDualDirect(
        srcKeyOrDigest: ByteArray,
        srcIv: ByteArray?,
        dstKeyOrDigest: ByteArray,
        dstIv: ByteArray?,
        startBlock: Long,
        buffer: ByteBuffer,
        length: Int,
    ) {
        if (isSameKeystream(srcKeyOrDigest, srcIv, dstKeyOrDigest, dstIv) || length <= 0) return
        applyKeystreamDirect(srcKeyOrDigest, srcIv, startBlock, buffer.duplicate(), length)
        applyKeystreamDirect(dstKeyOrDigest, dstIv, startBlock, buffer.duplicate(), length)
    }

    /**
     * Cifra ou decifra [sectorCount] setores de 2048 bytes em AES-128-CBC
     * com IV = LBA big-endian nos 8 bytes inferiores.
     */
    fun aes128CbcSectors(
        key16: ByteArray,
        startLba: Long,
        data: ByteArray,
        offset: Int = 0,
        sectorCount: Int,
        encrypt: Boolean,
        threads: Int = 1,
    )

    fun aes128CbcSectorsDirect(
        key16: ByteArray,
        startLba: Long,
        buffer: ByteBuffer,
        sectorCount: Int,
        encrypt: Boolean,
        threads: Int = 1,
    ) {
        require(key16.size == 16) { "AES-128 requer chave de 16 bytes." }
        require(!buffer.isReadOnly) { "O buffer precisa ser gravável." }
        require(sectorCount >= 0) { "Quantidade de setores negativa: $sectorCount." }
        require(threads >= 1) { "Número de threads inválido: $threads." }
        val totalBytes = sectorCount.toLong() * 2048L
        require(totalBytes <= buffer.remaining().toLong()) {
            "Intervalo de setores fora dos limites do ByteBuffer."
        }
        if (sectorCount == 0) return
        val scratch = ByteArray(2048)
        val basePos = buffer.position()
        val copy = buffer.duplicate()
        for (s in 0 until sectorCount) {
            val pos = basePos + s * 2048
            copy.limit(pos + 2048)
            copy.position(pos)
            copy.get(scratch)
            aes128CbcSectors(key16, startLba + s.toLong(), scratch, 0, 1, encrypt, 1)
            copy.position(pos)
            copy.put(scratch)
        }
    }

    fun aes128Cmac(
        key16: ByteArray,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ): ByteArray

    fun sha1(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ): ByteArray

    fun sha256(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ): ByteArray = newStreamingSha256().apply { update(data, offset, length) }.doFinal()

    fun hanEcdsaSign(sha1Hash20: ByteArray): EcdsaSignature

    fun hanEcdsaVerify(sha1Hash20: ByteArray, signature: EcdsaSignature): Boolean
}

/** `true` quando os dois lados geram exatamente o mesmo keystream (o XOR duplo é a identidade). */
fun isSameKeystream(
    srcKeyOrDigest: ByteArray,
    srcIv: ByteArray?,
    dstKeyOrDigest: ByteArray,
    dstIv: ByteArray?,
): Boolean {
    if ((srcIv == null) != (dstIv == null)) return false
    if (!srcKeyOrDigest.contentEquals(dstKeyOrDigest)) return false
    return srcIv == null || srcIv.contentEquals(dstIv)
}

/** Aplica um único keystream (Debug quando [iv] é nulo; AES-128-CTR caso contrário). */
internal fun PkgCryptoEngine.applyKeystreamDirect(
    keyOrDigest: ByteArray,
    iv: ByteArray?,
    startBlock: Long,
    buffer: ByteBuffer,
    length: Int,
) {
    if (iv == null) {
        xorDebugKeystreamDirect(keyOrDigest, startBlock, buffer, length)
    } else {
        xorAes128CtrDirect(keyOrDigest, iv, startBlock, buffer, length)
    }
}
