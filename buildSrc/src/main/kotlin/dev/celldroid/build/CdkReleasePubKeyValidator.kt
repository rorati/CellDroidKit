package dev.celldroid.build

import java.io.File
import java.util.Base64

data class Ed25519PubKeyInspection(
    val hex: String,
    val error: String?,
)

object CdkReleasePubKeyValidator {
    private val SPKI_ED25519_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65,
        0x70, 0x03, 0x21, 0x00,
    )
    private val HEX_64_REGEX = Regex("^[0-9a-f]{64}$")

    fun inspectEd25519PubKey(pemFile: File): Ed25519PubKeyInspection {
        if (!pemFile.isFile) {
            return Ed25519PubKeyInspection("", "arquivo ausente (${pemFile.absolutePath})")
        }
        val b64 = pemFile.readLines()
            .filterNot { it.trim().startsWith("-----") }
            .joinToString("") { it.trim() }
        if (b64.isEmpty()) {
            return Ed25519PubKeyInspection("", "arquivo vazio (${pemFile.absolutePath})")
        }
        val der = try {
            Base64.getDecoder().decode(b64)
        } catch (e: IllegalArgumentException) {
            return Ed25519PubKeyInspection("", "Base64 inválido em ${pemFile.absolutePath}: ${e.message}")
        }
        if (der.size != 44 || !der.copyOfRange(0, 12).contentEquals(SPKI_ED25519_PREFIX)) {
            return Ed25519PubKeyInspection("", "formato SPKI Ed25519 inválido em ${pemFile.absolutePath}")
        }
        val hex = der.copyOfRange(12, 44).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        if (!HEX_64_REGEX.matches(hex) || hex.all { it == '0' }) {
            return Ed25519PubKeyInspection(
                "",
                "chave pública Ed25519 inválida (esperado 64 hex não zerados) em ${pemFile.absolutePath}",
            )
        }
        return Ed25519PubKeyInspection(hex, null)
    }

    fun verifyReleaseCdkPubKeyOrThrow(
        pemFile: File,
        defaultHintPath: String = pemFile.absolutePath,
    ): String {
        val inspection = inspectEd25519PubKey(pemFile)
        if (!pemFile.isFile || inspection.error != null ||
            !HEX_64_REGEX.matches(inspection.hex) || inspection.hex.all { it == '0' }
        ) {
            val reason = inspection.error ?: "HEX Ed25519 de 64 caracteres ausente ou inválido"
            throw IllegalStateException(
                "Chave pública Ed25519 de módulos (.cdk) obrigatória para build Release inválida ($reason): " +
                    "forneça $defaultHintPath válido " +
                    "ou informe -Pcelldroid.cdk.publicKey / CELLDROID_CDK_PUBLIC_KEY.",
            )
        }
        return inspection.hex
    }
}
