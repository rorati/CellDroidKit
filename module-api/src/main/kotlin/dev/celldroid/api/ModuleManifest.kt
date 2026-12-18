package dev.celldroid.api

import kotlinx.serialization.Serializable

/** Digest esperado de um arquivo empacotado no módulo (SHA-256 em hex minúsculo). */
@Serializable
data class CdkFileDigest(
    val sha256: String,
    val sizeBytes: Long,
)

/** Conteúdo de `manifest.json` dentro de um arquivo `.cdk` assinado. */
@Serializable
data class ModuleManifest(
    val id: String,
    val version: String,
    val versionCode: Int,
    val minApiVersion: Int,
    val maxApiVersion: Int,
    val entryClass: String,
    val displayNameKey: String,
    val descriptionKey: String,
    val iconName: String = "extension",
    val supportedExtensions: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
    val files: Map<String, CdkFileDigest> = emptyMap(),
)
