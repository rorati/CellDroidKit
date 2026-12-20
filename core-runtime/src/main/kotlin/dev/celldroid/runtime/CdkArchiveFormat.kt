package dev.celldroid.runtime

import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.ModuleManifest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

// ---- Constantes do formato `.cdk` ----

/** Magic do blob de assinatura (`"CDKS"`). */
val MAGIC_CDKS: ByteArray = byteArrayOf(0x43, 0x44, 0x4B, 0x53)

/** Blob de assinatura: `MAGIC_CDKS (4) || keyId big-endian (4) || assinatura Ed25519 (64)`. */
const val SIG_BLOB_SIZE: Int = 72
const val MANIFEST_ENTRY: String = "manifest.json"
const val SIG_ENTRY: String = "manifest.sig"
const val CLASSES_DEX_ENTRY: String = "classes.dex"
const val I18N_PT_BR_ENTRY: String = "i18n/pt-BR.json"
const val I18N_EN_US_ENTRY: String = "i18n/en-US.json"
const val I18N_PREFIX: String = "i18n/"
const val MAX_CATALOG_BYTES: Int = 2 * 1024 * 1024
const val MAX_MANIFEST_BYTES: Int = 256 * 1024
const val SUPPORTED_CATALOG_SCHEMA_VERSION: Int = 1

/** `id` de módulo: minúsculas, dígitos e hífen; 2–48 caracteres; não inicia com hífen. */
val ID_REGEX: Regex = Regex("^[a-z0-9][a-z0-9-]{1,47}$")

/** Nome de classe JVM totalmente qualificado. */
val ENTRY_CLASS_REGEX: Regex = Regex("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*$")

/** SHA-256 em hex minúsculo. */
val SHA256_HEX_REGEX: Regex = Regex("^[0-9a-f]{64}$")

// ---- Chaves e blob de assinatura ----

/** Chave pública Ed25519 confiável embutida no host. */
data class CdkTrustedKey(val keyId: Int, val publicKey32: ByteArray) {
    init {
        require(publicKey32.size == 32) { "Chave pública Ed25519 deve ter 32 bytes" }
    }

    override fun equals(other: Any?): Boolean =
        other is CdkTrustedKey && keyId == other.keyId && publicKey32.contentEquals(other.publicKey32)

    override fun hashCode(): Int = 31 * keyId + publicKey32.contentHashCode()

    companion object {
        /** Cria a chave com `keyId` derivado de [computeKeyId]. */
        fun fromPublicKey(publicKey32: ByteArray): CdkTrustedKey =
            CdkTrustedKey(computeKeyId(publicKey32), publicKey32.copyOf())
    }
}

/** `keyId` = 4 primeiros bytes (big-endian) do SHA-256 da chave pública. */
fun computeKeyId(publicKey32: ByteArray): Int {
    require(publicKey32.size == 32) { "Chave pública Ed25519 deve ter 32 bytes" }
    val h = MessageDigest.getInstance("SHA-256").digest(publicKey32)
    return ((h[0].toInt() and 0xFF) shl 24) or
        ((h[1].toInt() and 0xFF) shl 16) or
        ((h[2].toInt() and 0xFF) shl 8) or
        (h[3].toInt() and 0xFF)
}

data class CdkSignatureBlob(val keyId: Int, val signature64: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is CdkSignatureBlob && keyId == other.keyId && signature64.contentEquals(other.signature64)

    override fun hashCode(): Int = 31 * keyId + signature64.contentHashCode()
}

/** Decodifica um blob de [SIG_BLOB_SIZE] bytes; lança [CdkSecurityException] se malformado. */
fun parseSignatureBlob(bytes: ByteArray): CdkSignatureBlob {
    if (bytes.size != SIG_BLOB_SIZE) {
        throw CdkSecurityException("Assinatura com tamanho inválido: ${bytes.size} bytes (esperado $SIG_BLOB_SIZE)")
    }
    for (i in MAGIC_CDKS.indices) {
        if (bytes[i] != MAGIC_CDKS[i]) throw CdkSecurityException("Assinatura com cabeçalho inválido")
    }
    val keyId = ((bytes[4].toInt() and 0xFF) shl 24) or
        ((bytes[5].toInt() and 0xFF) shl 16) or
        ((bytes[6].toInt() and 0xFF) shl 8) or
        (bytes[7].toInt() and 0xFF)
    return CdkSignatureBlob(keyId, bytes.copyOfRange(8, SIG_BLOB_SIZE))
}

/** Operação inversa de [parseSignatureBlob] (ferramentas de empacotamento e testes). */
fun encodeSignatureBlob(keyId: Int, signature64: ByteArray): ByteArray {
    require(signature64.size == 64) { "Assinatura Ed25519 deve ter 64 bytes" }
    val out = ByteArray(SIG_BLOB_SIZE)
    MAGIC_CDKS.copyInto(out, 0)
    out[4] = (keyId ushr 24).toByte()
    out[5] = (keyId ushr 16).toByte()
    out[6] = (keyId ushr 8).toByte()
    out[7] = keyId.toByte()
    signature64.copyInto(out, 8)
    return out
}

// ---- Catálogo ----

@Serializable
data class CdkCatalogEntry(
    val id: String,
    val version: String,
    val versionCode: Int,
    val minApiVersion: Int,
    val maxApiVersion: Int,
    val displayNameKey: String,
    val descriptionKey: String,
    val iconName: String = "extension",
    val supportedExtensions: List<String> = emptyList(),
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val labels: Map<String, Map<String, String>> = emptyMap(),
) {
    fun labelsFor(tag: String): Map<String, String> =
        labels[tag] ?: labels.entries.firstOrNull {
            it.key.substringBefore('-').equals(tag.substringBefore('-'), ignoreCase = true)
        }?.value ?: labels["en-US"].orEmpty()
}

@Serializable
data class CdkCatalogDocument(
    val schemaVersion: Int = 1,
    val generatedAtEpochSec: Long,
    val modules: List<CdkCatalogEntry> = emptyList(),
)

// ---- Resultado da verificação ----

data class VerifiedCdkArchive(
    val manifest: ModuleManifest,
    val signatureBlob: CdkSignatureBlob,
    val manifestBytes: ByteArray,
    val dexBytes: ByteArray,
    /** Arquivos sob `i18n/` (chave = caminho completo, ex.: `i18n/pt-BR.json`). */
    val i18nFiles: Map<String, ByteArray>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VerifiedCdkArchive) return false
        return manifest == other.manifest &&
            signatureBlob == other.signatureBlob &&
            manifestBytes.contentEquals(other.manifestBytes) &&
            dexBytes.contentEquals(other.dexBytes) &&
            i18nFiles.keys == other.i18nFiles.keys &&
            i18nFiles.all { (k, v) -> other.i18nFiles[k]?.contentEquals(v) == true }
    }

    override fun hashCode(): Int {
        var result = manifest.hashCode()
        result = 31 * result + signatureBlob.hashCode()
        result = 31 * result + manifestBytes.contentHashCode()
        result = 31 * result + dexBytes.contentHashCode()
        result = 31 * result + i18nFiles.keys.hashCode()
        return result
    }

    override fun toString(): String =
        "VerifiedCdkArchive(id=${manifest.id}, version=${manifest.version}, dex=${dexBytes.size} B, i18n=${i18nFiles.keys})"
}

class CdkSecurityException(message: String, cause: Throwable? = null) : SecurityException(message, cause)

// ---- Verificador ----

object CdkArchiveVerifier {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    /**
     * Verifica um arquivo `.cdk` (ZIP) lendo apenas os cabeçalhos locais em fluxo
     * ([ZipInputStream]), sem confiar no diretório central. Os bytes devolvidos
     * são exatamente os verificados; o host deve carregar o código a partir deles.
     */
    fun verifyCdkFile(
        cdkFile: File,
        trustedKeys: List<CdkTrustedKey>,
        hostApiVersion: Int = CELLDROID_MODULE_API_VERSION,
        ed25519Verifier: Ed25519Verifier = Ed25519JvmVerifier,
        maxArchiveBytes: Long = 16L * 1024 * 1024,
    ): VerifiedCdkArchive {
        if (!cdkFile.isFile) throw CdkSecurityException("Arquivo de módulo não encontrado: ${cdkFile.name}")
        val length = cdkFile.length()
        if (length <= 0L) throw CdkSecurityException("Arquivo de módulo vazio")
        if (length > maxArchiveBytes) {
            throw CdkSecurityException("Arquivo de módulo excede o limite de $maxArchiveBytes bytes")
        }
        val entries = try {
            BufferedInputStream(cdkFile.inputStream()).use { readEntries(it, maxArchiveBytes) }
        } catch (e: CdkSecurityException) {
            throw e
        } catch (e: Exception) {
            throw CdkSecurityException("Arquivo de módulo corrompido ou ilegível", e)
        }
        return verifyEntries(entries, trustedKeys, hostApiVersion, ed25519Verifier)
    }

    /** Verifica o catálogo remoto (`catalog.json` + blob de [SIG_BLOB_SIZE] bytes). */
    fun verifyCatalog(
        catalogBytes: ByteArray,
        sigBytes: ByteArray,
        trustedKeys: List<CdkTrustedKey>,
        ed25519Verifier: Ed25519Verifier = Ed25519JvmVerifier,
    ): CdkCatalogDocument {
        if (catalogBytes.isEmpty()) throw CdkSecurityException("Catálogo vazio")
        if (catalogBytes.size > MAX_CATALOG_BYTES) {
            throw CdkSecurityException("Catálogo excede o limite de $MAX_CATALOG_BYTES bytes")
        }
        val blob = parseSignatureBlob(sigBytes)
        verifySignature(blob, catalogBytes, trustedKeys, ed25519Verifier, "catálogo")

        val document = try {
            json.decodeFromString(CdkCatalogDocument.serializer(), catalogBytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw CdkSecurityException("Catálogo com JSON inválido", e)
        }
        if (document.schemaVersion != SUPPORTED_CATALOG_SCHEMA_VERSION) {
            throw CdkSecurityException("Versão de esquema do catálogo não suportada: ${document.schemaVersion}")
        }
        val seenIds = HashSet<String>()
        for (entry in document.modules) {
            if (!ID_REGEX.matches(entry.id)) throw CdkSecurityException("Catálogo com id de módulo inválido: ${entry.id}")
            if (!seenIds.add(entry.id)) throw CdkSecurityException("Catálogo com módulo duplicado: ${entry.id}")
            if (!SHA256_HEX_REGEX.matches(entry.sha256)) {
                throw CdkSecurityException("Catálogo com SHA-256 inválido para ${entry.id}")
            }
            if (entry.sizeBytes <= 0L) throw CdkSecurityException("Catálogo com tamanho inválido para ${entry.id}")
            if (entry.minApiVersion > entry.maxApiVersion) {
                throw CdkSecurityException("Catálogo com faixa de API inválida para ${entry.id}")
            }
            if (entry.downloadUrl.isBlank()) throw CdkSecurityException("Catálogo sem URL de download para ${entry.id}")
        }
        return document
    }

    // ---- Internos ----

    private class RawEntries(
        val files: Map<String, ByteArray>,
        val directories: Set<String>,
    )

    private fun readEntries(input: InputStream, maxArchiveBytes: Long): RawEntries {
        val files = LinkedHashMap<String, ByteArray>()
        val directories = LinkedHashSet<String>()
        val seenEntries = HashSet<String>()
        // Limite de bytes descomprimidos (proteção contra bombas de compressão).
        val maxUncompressed = maxArchiveBytes * 4
        var totalUncompressed = 0L

        ZipInputStream(input, Charsets.UTF_8).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                if (!seenEntries.add(name)) throw CdkSecurityException("Entrada duplicada no módulo: $name")
                if (entry.isDirectory) {
                    val dir = name.removeSuffix("/")
                    validateEntryPath(dir, name)
                    if (dir in files || !directories.add(dir)) throw CdkSecurityException("Entrada duplicada no módulo: $name")
                    zip.closeEntry()
                    continue
                }
                validateEntryPath(name, name)
                if (name in directories) throw CdkSecurityException("Entrada duplicada no módulo: $name")

                val perEntryLimit = when (name) {
                    MANIFEST_ENTRY -> MAX_MANIFEST_BYTES.toLong()
                    SIG_ENTRY -> SIG_BLOB_SIZE.toLong()
                    else -> maxUncompressed - totalUncompressed
                }
                val data = readLimited(zip, perEntryLimit, name)
                totalUncompressed += data.size
                if (totalUncompressed > maxUncompressed) {
                    throw CdkSecurityException("Conteúdo descomprimido do módulo excede o limite")
                }
                files[name] = data
                zip.closeEntry()
            }
        }
        return RawEntries(files, directories)
    }

    private fun readLimited(input: InputStream, limit: Long, name: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw CdkSecurityException("Entrada excede o tamanho permitido: $name")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun validateEntryPath(path: String, display: String) {
        if (path.isEmpty() || path.length > 255) throw CdkSecurityException("Caminho de entrada inválido: $display")
        if (path.startsWith("/") || path.contains('\\') || path.contains(':')) {
            throw CdkSecurityException("Caminho de entrada inválido: $display")
        }
        if (path.any { it < ' ' || it == '\u007F' }) throw CdkSecurityException("Caminho de entrada inválido: $display")
        for (segment in path.split('/')) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                throw CdkSecurityException("Caminho de entrada inválido: $display")
            }
        }
    }

    private fun verifySignature(
        blob: CdkSignatureBlob,
        data: ByteArray,
        trustedKeys: List<CdkTrustedKey>,
        verifier: Ed25519Verifier,
        what: String,
    ) {
        val key = trustedKeys.firstOrNull { it.keyId == blob.keyId }
            ?: throw CdkSecurityException("Assinatura do $what feita por chave não confiável")
        if (computeKeyId(key.publicKey32) != key.keyId) {
            throw CdkSecurityException("Chave confiável com identificador inconsistente")
        }
        val ok = try {
            verifier.verify(key.publicKey32, data, blob.signature64)
        } catch (e: Exception) {
            throw CdkSecurityException("Falha ao verificar a assinatura do $what", e)
        }
        if (!ok) throw CdkSecurityException("Assinatura do $what inválida")
    }

    private fun verifyEntries(
        raw: RawEntries,
        trustedKeys: List<CdkTrustedKey>,
        hostApiVersion: Int,
        verifier: Ed25519Verifier,
    ): VerifiedCdkArchive {
        val manifestBytes = raw.files[MANIFEST_ENTRY] ?: throw CdkSecurityException("Módulo sem $MANIFEST_ENTRY")
        val sigBytes = raw.files[SIG_ENTRY] ?: throw CdkSecurityException("Módulo sem $SIG_ENTRY")
        val blob = parseSignatureBlob(sigBytes)

        // A assinatura é validada antes de interpretar qualquer conteúdo do manifesto.
        verifySignature(blob, manifestBytes, trustedKeys, verifier, "manifesto")

        val manifest = try {
            json.decodeFromString(ModuleManifest.serializer(), manifestBytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw CdkSecurityException("Manifesto com JSON inválido", e)
        }
        validateManifest(manifest, hostApiVersion)

        val declared = manifest.files
        for (name in raw.files.keys) {
            if (name != MANIFEST_ENTRY && name != SIG_ENTRY && name !in declared) {
                throw CdkSecurityException("Arquivo não declarado no manifesto: $name")
            }
        }
        for (dir in raw.directories) {
            val prefix = "$dir/"
            if (declared.keys.none { it.startsWith(prefix) }) {
                throw CdkSecurityException("Diretório inesperado no módulo: $dir/")
            }
        }

        val sha256 = MessageDigest.getInstance("SHA-256")
        for ((name, digest) in declared) {
            val data = raw.files[name] ?: throw CdkSecurityException("Arquivo declarado ausente no módulo: $name")
            if (data.size.toLong() != digest.sizeBytes) {
                throw CdkSecurityException("Tamanho divergente em $name")
            }
            val actual = sha256.digest(data)
            if (!MessageDigest.isEqual(actual, hexToBytes(digest.sha256))) {
                throw CdkSecurityException("SHA-256 divergente em $name")
            }
        }

        val i18n = LinkedHashMap<String, ByteArray>()
        for (name in declared.keys.sorted()) {
            if (name.startsWith(I18N_PREFIX)) i18n[name] = raw.files.getValue(name)
        }
        return VerifiedCdkArchive(
            manifest = manifest,
            signatureBlob = blob,
            manifestBytes = manifestBytes,
            dexBytes = raw.files.getValue(CLASSES_DEX_ENTRY),
            i18nFiles = i18n,
        )
    }

    private fun validateManifest(manifest: ModuleManifest, hostApiVersion: Int) {
        if (!ID_REGEX.matches(manifest.id)) throw CdkSecurityException("Id de módulo inválido: ${manifest.id}")
        if (manifest.entryClass.isBlank() || !ENTRY_CLASS_REGEX.matches(manifest.entryClass)) {
            throw CdkSecurityException("Classe de entrada inválida no manifesto")
        }
        if (manifest.version.isBlank()) throw CdkSecurityException("Versão do módulo ausente")
        if (manifest.minApiVersion > manifest.maxApiVersion) {
            throw CdkSecurityException("Faixa de API inválida no manifesto")
        }
        if (manifest.minApiVersion < 1 || manifest.minApiVersion > hostApiVersion || manifest.maxApiVersion < 1) {
            throw CdkSecurityException(
                "Módulo incompatível: requer API ${manifest.minApiVersion}..${manifest.maxApiVersion}, " +
                    "host oferece $hostApiVersion",
            )
        }
        for (required in listOf(CLASSES_DEX_ENTRY, I18N_PT_BR_ENTRY, I18N_EN_US_ENTRY)) {
            if (required !in manifest.files) throw CdkSecurityException("Manifesto não declara $required")
        }
        for ((name, digest) in manifest.files) {
            validateEntryPath(name, name)
            if (name == MANIFEST_ENTRY || name == SIG_ENTRY) {
                throw CdkSecurityException("Manifesto declara arquivo reservado: $name")
            }
            if (!SHA256_HEX_REGEX.matches(digest.sha256)) {
                throw CdkSecurityException("SHA-256 malformado no manifesto para $name")
            }
            if (digest.sizeBytes < 0L) throw CdkSecurityException("Tamanho negativo no manifesto para $name")
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(hex[2 * i], 16) shl 4) or Character.digit(hex[2 * i + 1], 16)).toByte()
        }
        return out
    }
}
