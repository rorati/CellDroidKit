package dev.celldroid.kit.crypto

import java.nio.ByteBuffer

/**
 * Ponte JNI. Os métodos `external` são vinculados por `RegisterNatives` em `JNI_OnLoad`
 * (`jni_bridge.c`, `JNI_BRIDGE_CLASS`): nome da classe, nomes e assinaturas precisam permanecer
 * estáveis (ver `consumer-rules.pro`).
 */
internal object NativeCryptoBridge {
    val isLoaded: Boolean = try {
        System.loadLibrary("celldroidcrypto")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** Arquitetura com aceleração ativa: 0 = nenhuma/portátil, 1 = ARMv8, 2 = x86_64. */
    external fun hardwareArch(): Int

    external fun xorDualDirect(
        srcKeyOrDigest: ByteArray,
        srcIv: ByteArray?,
        dstKeyOrDigest: ByteArray,
        dstIv: ByteArray?,
        startBlock: Long,
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
        threads: Int,
    )

    external fun xorArray(
        keyOrDigest: ByteArray,
        iv: ByteArray?,
        startBlock: Long,
        data: ByteArray,
        offset: Int,
        length: Int,
        threads: Int,
    )

    external fun xorDirect(
        keyOrDigest: ByteArray,
        iv: ByteArray?,
        startBlock: Long,
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
        threads: Int,
    )

    external fun digest(key: ByteArray?, data: ByteArray, offset: Int, length: Int): ByteArray

    external fun sha256(data: ByteArray, offset: Int, length: Int): ByteArray

    /** Bits de aceleração ativa: 1 = AES, 2 = SHA-1, 4 = SHA-256 (validados por autoteste no carregamento). */
    external fun hardwareFeatures(): Int

    /** Bytes necessários para o ByteBuffer direto que guarda o estado de um fluxo SHA-1/SHA-256/CMAC. */
    external fun streamContextSize(): Int

    /** Inicializa o contexto: [key] nulo = SHA-1; 16 bytes = AES-128-CMAC. */
    external fun streamInit(context: ByteBuffer, key: ByteArray?)

    /** Inicializa o contexto para fluxo incremental SHA-256. */
    external fun streamInitSha256(context: ByteBuffer)

    external fun streamUpdateArray(context: ByteBuffer, data: ByteArray, offset: Int, length: Int)

    /** Lê [length] bytes de `buffer` a partir do índice absoluto [offset], sem cópia. */
    external fun streamUpdateDirect(context: ByteBuffer, buffer: ByteBuffer, offset: Int, length: Int)

    /** [keepState] = true calcula sobre uma cópia do estado (snapshot) e mantém o fluxo. */
    external fun streamFinal(context: ByteBuffer, keepState: Boolean): ByteArray

    external fun aes128CbcSectorsArray(
        key: ByteArray,
        startLba: Long,
        data: ByteArray,
        offset: Int,
        sectorCount: Int,
        encrypt: Boolean,
        threads: Int,
    )

    external fun aes128CbcSectorsDirect(
        key: ByteArray,
        startLba: Long,
        buffer: ByteBuffer,
        offset: Int,
        sectorCount: Int,
        encrypt: Boolean,
        threads: Int,
    )

    external fun hanSign(parameters: ByteArray, sha1Hash20: ByteArray): ByteArray?

    external fun hanVerify(parameters: ByteArray, sha1Hash20: ByteArray, signature: ByteArray): Boolean

    /**
     * Ed25519 puro (RFC 8032 §5.1.7). Lança [IllegalArgumentException] para tamanhos inválidos ou
     * mensagem nula; retorna `false` para assinatura inválida, `S >= L`, codificação não canônica
     * ou ponto de pequena ordem.
     */
    external fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean
}
