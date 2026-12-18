package dev.celldroid.kit.module

import dev.celldroid.kit.BuildConfig
import dev.celldroid.runtime.CdkTrustedKey

/**
 * Conjunto de chaves Ed25519 confiáveis para módulos `.cdk` e para o catálogo remoto.
 *
 * A chave oficial vem de `BuildConfig.CDK_TRUSTED_PUBKEY_HEX` (gerada no build a partir da chave
 * pública de assinatura). Builds sem chave configurada recebem uma string vazia: nesse caso nenhum
 * módulo é aceito. [additionalKeys] existe somente para injeção explícita (testes/DI), nunca para
 * conteúdo vindo de módulos ou da rede.
 */
class CdkTrustStore(
    private val embeddedPublicKeyHex: String = BuildConfig.CDK_TRUSTED_PUBKEY_HEX,
    private val additionalKeys: List<CdkTrustedKey> = emptyList(),
) {
    private val embeddedKeys: List<CdkTrustedKey> by lazy {
        val bytes = decodeHex32(embeddedPublicKeyHex.trim()) ?: return@lazy emptyList()
        listOf(CdkTrustedKey.fromPublicKey(bytes))
    }

    /** Chaves embutidas no build (zero ou uma). */
    fun defaultTrustedKeys(): List<CdkTrustedKey> = embeddedKeys

    /** Chaves embutidas mais as injetadas, sem `keyId` duplicado (a embutida tem precedência). */
    fun trustedKeys(): List<CdkTrustedKey> = (embeddedKeys + additionalKeys).distinctBy { it.keyId }

    /** `true` quando existe ao menos uma chave para validar módulos. */
    fun hasTrustedKeys(): Boolean = trustedKeys().isNotEmpty()

    companion object {
        /** Decodifica exatamente 64 dígitos hexadecimais em 32 bytes; devolve `null` se malformado. */
        fun decodeHex32(hex: String): ByteArray? {
            if (hex.length != 64) return null
            val out = ByteArray(32)
            for (i in out.indices) {
                val hi = Character.digit(hex[2 * i], 16)
                val lo = Character.digit(hex[2 * i + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}
