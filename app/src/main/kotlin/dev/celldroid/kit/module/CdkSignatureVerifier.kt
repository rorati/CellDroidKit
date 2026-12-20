package dev.celldroid.kit.module

import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.ModuleManifest
import dev.celldroid.kit.crypto.NativeCryptoEngine
import dev.celldroid.runtime.CdkArchiveVerifier
import dev.celldroid.runtime.CdkCatalogDocument
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.ENTRY_CLASS_REGEX
import dev.celldroid.runtime.Ed25519JvmVerifier
import dev.celldroid.runtime.Ed25519Verifier
import dev.celldroid.runtime.ID_REGEX
import dev.celldroid.runtime.MAX_MANIFEST_BYTES
import dev.celldroid.runtime.VerifiedCdkArchive
import dev.celldroid.runtime.computeKeyId
import dev.celldroid.runtime.parseSignatureBlob
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Verificador Ed25519 do host: usa o motor nativo (C11) quando carregado e o verificador JVM puro
 * de `:core-runtime` como alternativa. Também concentra as verificações de `.cdk` e do catálogo,
 * sempre contra as chaves de [trustStore].
 */
class CdkSignatureVerifier(
    private val trustStore: CdkTrustStore,
    private val preferNative: () -> Boolean = { NativeCryptoEngine.isLoaded() },
) : Ed25519Verifier {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    /**
     * Uma resposta `false` do motor nativo é definitiva (assinatura inválida). Somente falhas do
     * próprio motor (biblioteca ausente, erro de ligação) recorrem ao verificador JVM.
     */
    override fun verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean {
        if (publicKey32.size != 32 || signature64.size != 64) return false
        val useNative = runCatching { preferNative() }.getOrDefault(false)
        if (useNative) {
            val native = runCatching { NativeCryptoEngine.verifyEd25519(publicKey32, message, signature64) }
            if (native.isSuccess) return native.getOrThrow()
        }
        return Ed25519JvmVerifier.verify(publicKey32, message, signature64)
    }

    fun verifyCdkFile(cdkFile: File, maxArchiveBytes: Long = 16L * 1024 * 1024): VerifiedCdkArchive =
        CdkArchiveVerifier.verifyCdkFile(
            cdkFile = cdkFile,
            trustedKeys = requireKeys(),
            hostApiVersion = CELLDROID_MODULE_API_VERSION,
            ed25519Verifier = this,
            maxArchiveBytes = maxArchiveBytes,
        )

    fun verifyCatalog(catalogBytes: ByteArray, sigBytes: ByteArray): CdkCatalogDocument =
        CdkArchiveVerifier.verifyCatalog(
            catalogBytes = catalogBytes,
            sigBytes = sigBytes,
            trustedKeys = requireKeys(),
            ed25519Verifier = this,
        )

    /**
     * Revalida um módulo já instalado: assinatura de `manifest.json` com `manifest.sig`, depois
     * interpreta o manifesto e confere id e faixa de API. O conteúdo dos demais arquivos é
     * conferido pelo chamador contra os digests do manifesto devolvido.
     */
    fun verifyInstalledManifest(manifestBytes: ByteArray, sigBytes: ByteArray, expectedId: String): ModuleManifest {
        if (manifestBytes.isEmpty() || manifestBytes.size > MAX_MANIFEST_BYTES) {
            throw CdkSecurityException("Manifesto instalado com tamanho inválido")
        }
        val blob = parseSignatureBlob(sigBytes)
        val key = requireKeys().firstOrNull { it.keyId == blob.keyId }
            ?: throw CdkSecurityException("Manifesto instalado assinado por chave não confiável")
        if (computeKeyId(key.publicKey32) != key.keyId) {
            throw CdkSecurityException("Chave confiável com identificador inconsistente")
        }
        val ok = try {
            verify(key.publicKey32, manifestBytes, blob.signature64)
        } catch (e: Exception) {
            throw CdkSecurityException("Falha ao verificar a assinatura do manifesto instalado", e)
        }
        if (!ok) throw CdkSecurityException("Assinatura do manifesto instalado inválida")

        val manifest = try {
            json.decodeFromString(ModuleManifest.serializer(), manifestBytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw CdkSecurityException("Manifesto instalado com JSON inválido", e)
        }
        if (manifest.id != expectedId || !ID_REGEX.matches(manifest.id)) {
            throw CdkSecurityException("Manifesto instalado não corresponde ao módulo $expectedId")
        }
        if (manifest.minApiVersion !in 1..CELLDROID_MODULE_API_VERSION || manifest.maxApiVersion < manifest.minApiVersion) {
            throw CdkSecurityException("Módulo instalado incompatível com a API do host")
        }
        if (manifest.entryClass.isBlank() || !ENTRY_CLASS_REGEX.matches(manifest.entryClass)) {
            throw CdkSecurityException("Classe de entrada inválida no manifesto instalado")
        }
        return manifest
    }

    private fun requireKeys() = trustStore.trustedKeys().ifEmpty {
        throw CdkSecurityException("Nenhuma chave de assinatura confiável configurada neste build")
    }
}
