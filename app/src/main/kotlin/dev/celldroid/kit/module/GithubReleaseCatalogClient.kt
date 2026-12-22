package dev.celldroid.kit.module

import android.content.Context
import dev.celldroid.runtime.CdkCatalogDocument
import dev.celldroid.runtime.CdkCatalogEntry
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.ID_REGEX
import dev.celldroid.runtime.MAX_CATALOG_BYTES
import dev.celldroid.runtime.SHA256_HEX_REGEX
import dev.celldroid.runtime.SIG_BLOB_SIZE
import dev.celldroid.runtime.SUPPORTED_CATALOG_SCHEMA_VERSION
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Requisição GET feita pelo cliente de catálogo. */
data class CdkHttpRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val followRedirects: Boolean = false,
)

/**
 * Resposta HTTP com corpo em fluxo. [headers] usa chaves em minúsculas. [close] libera a conexão.
 */
class CdkHttpResponse(
    val code: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: InputStream? = null,
    val contentLength: Long = -1L,
    private val onClose: () -> Unit = {},
) : Closeable {
    fun header(name: String): String? = headers[name.lowercase()]

    override fun close() {
        runCatching { body?.close() }
        runCatching { onClose() }
    }
}

/** Transporte HTTP plugável (o padrão usa `HttpURLConnection`; testes injetam um falso). */
fun interface CdkHttpTransport {
    fun execute(request: CdkHttpRequest): CdkHttpResponse
}

/** Catálogo verificado e sua origem. */
data class CdkCatalogFetchResult(
    val document: CdkCatalogDocument,
    /** `true` quando veio do cache local (HTTP 304 ou rede indisponível). */
    val fromCache: Boolean,
    /** `true` quando o cache foi usado por falha de rede (pode estar desatualizado). */
    val stale: Boolean = false,
    /** Instante (epoch ms) da última consulta online bem-sucedida associada ao cache. */
    val lastSuccessEpochMs: Long = 0L,
)

/** Estado verificado persistido no cache local do catálogo. */
data class CdkCachedCatalogState(
    val document: CdkCatalogDocument,
    val lastSuccessEpochMs: Long,
    val endpointUrl: String,
)

/** Categoria de falha ao obter ou validar o índice do catálogo. */
enum class CdkCatalogErrorKind {
    NETWORK,
    DECODE,
    SIGNATURE,
    SCHEMA,
    DISK_WRITE,
}

/** Exceção tipada lançada quando a consulta ou validação do catálogo falha. */
class CdkCatalogException(
    val hasValidCache: Boolean,
    val kind: CdkCatalogErrorKind,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {
    internal var allowStaleFallback: Boolean = false
}

@Serializable
private data class CachedCatalogMeta(
    val endpointUrl: String,
    val etag: String? = null,
    val lastSuccessEpochMs: Long,
    val indexVersion: Int,
    val catalogBase64: String,
    val signatureBase64: String,
)

private class VerifiedCacheRecord(
    val document: CdkCatalogDocument,
    val lastSuccessEpochMs: Long,
    val endpointUrl: String,
    val etag: String?,
    val catalogBase64: String,
    val signatureBase64: String,
    val isLegacy: Boolean,
)

private class VerifiedIndexPayload(
    val document: CdkCatalogDocument,
    val catalogBase64: String,
    val signatureBase64: String,
)

private data class FlightKey(
    val catalogUrl: String,
    val tokenHash: String,
)

/**
 * Cliente do índice assinado de módulos (`catalog.cdkindex`, formato `CDKIndex` v1).
 *
 * - Uma única requisição HTTP GET por atualização online (sem redirecionamentos, sem HEAD, sem
 *   `.sig` separado e sem consulta à API de Releases durante [fetchCatalog]);
 * - persistência atômica durável em `noBackupFilesDir/cdk_catalog/catalog_meta.json` com `ETag`
 *   vinculado ao endpoint + geração de cache, e revalidação Ed25519 + invariantes em toda leitura;
 * - migração transparente do cache legado 1.3.1 (`cacheDir/cdk_catalog/catalog.json` + `catalog.sig`)
 *   sem reutilizar `ETag` antigo e sem apagar arquivos legados antes do commit atômico do novo cache;
 * - deduplicação single-flight de consultas concorrentes para o mesmo `(catalogUrl, tokenHash)`;
 * - download de pacotes `.cdk` sob demanda com teto de 16 MiB, conferência de SHA-256/tamanho e
 *   verificação criptográfica de identidade e `versionCode` antes de gravar no destino.
 *
 * Métodos bloqueantes: chamar fora da thread principal.
 */
class GithubReleaseCatalogClient internal constructor(
    private val verifier: CdkSignatureVerifier,
    cacheDir: File,
    private val catalogUrl: String,
    private val transport: CdkHttpTransport,
    private val maxModuleBytes: Long,
    private val clock: () -> Long,
    legacyCacheDir: File?,
    private val atomicFileMover: (File, File) -> Unit,
) {
    constructor(
        verifier: CdkSignatureVerifier,
        cacheDir: File,
        catalogUrl: String = DEFAULT_CATALOG_URL,
        transport: CdkHttpTransport = HttpUrlConnectionTransport(),
        maxModuleBytes: Long = MAX_MODULE_BYTES,
        clock: () -> Long = System::currentTimeMillis,
        legacyCacheDir: File? = null,
    ) : this(
        verifier = verifier,
        cacheDir = cacheDir,
        catalogUrl = catalogUrl,
        transport = transport,
        maxModuleBytes = maxModuleBytes,
        clock = clock,
        legacyCacheDir = legacyCacheDir,
        atomicFileMover = DEFAULT_ATOMIC_FILE_MOVER,
    )

    constructor(context: Context, verifier: CdkSignatureVerifier) : this(
        verifier = verifier,
        cacheDir = File(context.noBackupFilesDir, CACHE_DIR_NAME),
        legacyCacheDir = File(context.cacheDir, CACHE_DIR_NAME),
    )

    private val catalogCacheDir = resolveCatalogDir(cacheDir)
    private val legacyCatalogDir = legacyCacheDir?.let(::resolveCatalogDir) ?: catalogCacheDir
    private val cachedMeta = File(catalogCacheDir, META_FILE_NAME)
    private val cachedCatalog = File(legacyCatalogDir, LEGACY_CATALOG_FILE)
    private val cachedSignature = File(legacyCatalogDir, LEGACY_SIGNATURE_FILE)
    private val cachedEtag = File(legacyCatalogDir, LEGACY_ETAG_FILE)

    private val cacheLock = Any()
    private var cacheGeneration: Long = 0L
    private val flightLock = Any()
    private val inFlight = HashMap<FlightKey, CompletableFuture<CdkCatalogFetchResult>>()

    // ---- Catálogo ----

    fun fetchCatalog(
        bearerToken: String? = null,
        @Suppress("UNUSED_PARAMETER") forceRefresh: Boolean = false,
        allowStaleCacheOnError: Boolean = true,
    ): CdkCatalogFetchResult {
        val cleanToken = bearerToken?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanToken != null && !isSafeHeaderValue(cleanToken)) {
            throw IllegalArgumentException("Token de acesso inválido")
        }
        val key = FlightKey(
            catalogUrl = catalogUrl,
            tokenHash = if (cleanToken == null) "" else sha256Hex(cleanToken.toByteArray(Charsets.UTF_8)),
        )

        val future: CompletableFuture<CdkCatalogFetchResult>
        val isLeader: Boolean
        synchronized(flightLock) {
            val existing = inFlight[key]
            if (existing != null) {
                future = existing
                isLeader = false
            } else {
                future = CompletableFuture()
                inFlight[key] = future
                isLeader = true
            }
        }

        if (isLeader) {
            try {
                future.complete(executeOnlineRefresh(cleanToken))
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            } finally {
                synchronized(flightLock) {
                    inFlight.remove(key, future)
                }
            }
        }

        return try {
            future.get()
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            when (cause) {
                is CdkCatalogException -> applyCallerErrorPolicy(cause, allowStaleCacheOnError)
                is RuntimeException -> throw cause
                is Error -> throw cause
                else -> throw catalogException(
                    kind = CdkCatalogErrorKind.NETWORK,
                    message = cause.message ?: "Falha ao consultar o catálogo",
                    cause = cause,
                    allowStaleFallback = false,
                )
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw catalogException(
                kind = CdkCatalogErrorKind.NETWORK,
                message = "Consulta ao catálogo interrompida",
                cause = e,
                allowStaleFallback = false,
            )
        }
    }

    /** Estado completo do catálogo em cache local, reverificado; `null` se ausente ou inválido. */
    fun cachedCatalogStateOrNull(): CdkCachedCatalogState? = synchronized(cacheLock) {
        readVerifiedCacheInternalOrNull()?.let { cached ->
            CdkCachedCatalogState(
                document = cached.document,
                lastSuccessEpochMs = cached.lastSuccessEpochMs,
                endpointUrl = cached.endpointUrl,
            )
        }
    }

    /** Catálogo do cache local, reverificado; `null` se ausente ou inválido. */
    fun cachedCatalogOrNull(): CdkCatalogDocument? = cachedCatalogStateOrNull()?.document

    fun clearCache() {
        synchronized(cacheLock) {
            cacheGeneration++
            cachedMeta.delete()
            cachedCatalog.delete()
            cachedSignature.delete()
            cachedEtag.delete()
        }
    }

    private fun applyCallerErrorPolicy(
        error: CdkCatalogException,
        allowStaleCacheOnError: Boolean,
    ): CdkCatalogFetchResult {
        if (allowStaleCacheOnError && error.allowStaleFallback) {
            val cached = synchronized(cacheLock) { readVerifiedCacheInternalOrNull() }
            if (cached != null) {
                return CdkCatalogFetchResult(
                    document = cached.document,
                    fromCache = true,
                    stale = true,
                    lastSuccessEpochMs = cached.lastSuccessEpochMs,
                )
            }
        }
        throw error
    }

    private fun executeOnlineRefresh(cleanToken: String?): CdkCatalogFetchResult {
        val checkedCatalogUrl = try {
            requireHttps(catalogUrl)
        } catch (e: CdkSecurityException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.NETWORK,
                message = e.message ?: "URL de catálogo insegura",
                cause = e,
                allowStaleFallback = false,
            )
        }

        val (preRequestGen, sentEtag) = synchronized(cacheLock) {
            val preCache = readVerifiedCacheInternalOrNull()
            val etag = if (preCache != null && !preCache.isLegacy && preCache.endpointUrl == checkedCatalogUrl) {
                preCache.etag
            } else {
                null
            }
            cacheGeneration to etag
        }

        val headers = buildHeaders(checkedCatalogUrl, cleanToken, accept = "application/json")
        if (sentEtag != null) {
            headers["If-None-Match"] = sentEtag
        }

        val responseCode: Int
        val responseEtag: String?
        val rawIndexBytes: ByteArray?

        try {
            transport.execute(
                CdkHttpRequest(
                    url = checkedCatalogUrl,
                    headers = headers,
                    followRedirects = false,
                ),
            ).use { response ->
                responseCode = response.code
                responseEtag = response.header("ETag")
                rawIndexBytes = when (responseCode) {
                    HTTP_NOT_MODIFIED -> null
                    HttpURLConnection.HTTP_OK -> readIndexBodyLimited(response.body, response.contentLength)
                    else -> throw catalogException(
                        kind = CdkCatalogErrorKind.NETWORK,
                        message = "Falha ao baixar o catálogo: HTTP $responseCode",
                        allowStaleFallback = true,
                    )
                }
            }
        } catch (e: CdkCatalogException) {
            throw e
        } catch (e: IOException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.NETWORK,
                message = "Falha de rede ao consultar o catálogo",
                cause = e,
                allowStaleFallback = true,
            )
        } catch (e: CdkSecurityException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = e.message ?: "Resposta do catálogo rejeitada",
                cause = e,
                allowStaleFallback = false,
            )
        }

        if (responseCode == HTTP_NOT_MODIFIED) {
            return synchronized(cacheLock) {
                if (cacheGeneration != preRequestGen) {
                    // Estado mais recente foi confirmado durante o voo: não muta o cache nem apaga ETag novo.
                    val newer = readVerifiedMetaForEndpointOrNull(checkedCatalogUrl)
                    if (newer != null) {
                        return@synchronized CdkCatalogFetchResult(
                            document = newer.document,
                            fromCache = true,
                            stale = false,
                            lastSuccessEpochMs = newer.lastSuccessEpochMs,
                        )
                    }
                    val anyValid = readVerifiedCacheInternalOrNull() != null
                    throw CdkCatalogException(
                        hasValidCache = anyValid,
                        kind = CdkCatalogErrorKind.NETWORK,
                        message = "Resposta HTTP 304 sem cache local válido para o catálogo",
                    )
                }
                if (sentEtag == null) {
                    clearBadEtagLocked(checkedCatalogUrl)
                    val anyValid = readVerifiedCacheInternalOrNull() != null
                    throw CdkCatalogException(
                        hasValidCache = anyValid,
                        kind = CdkCatalogErrorKind.NETWORK,
                        message = "Resposta HTTP 304 sem cache local válido para o catálogo",
                    )
                }
                val verified = readVerifiedMetaForEndpointOrNull(checkedCatalogUrl)
                if (verified == null) {
                    clearBadEtagLocked(checkedCatalogUrl)
                    val anyValid = readVerifiedCacheInternalOrNull() != null
                    throw CdkCatalogException(
                        hasValidCache = anyValid,
                        kind = CdkCatalogErrorKind.NETWORK,
                        message = "Resposta HTTP 304 sem cache local válido para o catálogo",
                    )
                }
                if (verified.etag != sentEtag) {
                    // ETag persistido mudou durante o voo: descarta o 304 atrasado sem mutar o cache.
                    return@synchronized CdkCatalogFetchResult(
                        document = verified.document,
                        fromCache = true,
                        stale = false,
                        lastSuccessEpochMs = verified.lastSuccessEpochMs,
                    )
                }
                val now = clock()
                val updatedMeta = CachedCatalogMeta(
                    endpointUrl = checkedCatalogUrl,
                    etag = sanitizeEtag(responseEtag) ?: verified.etag,
                    lastSuccessEpochMs = now,
                    indexVersion = SUPPORTED_INDEX_VERSION,
                    catalogBase64 = verified.catalogBase64,
                    signatureBase64 = verified.signatureBase64,
                )
                persistMetaOrThrowLocked(updatedMeta)
                CdkCatalogFetchResult(
                    document = verified.document,
                    fromCache = true,
                    stale = false,
                    lastSuccessEpochMs = now,
                )
            }
        }

        val verifiedPayload = parseAndVerifyIndex(rawIndexBytes!!)
        return synchronized(cacheLock) {
            if (cacheGeneration != preRequestGen) {
                // Outra mutação de cache ocorreu enquanto este GET estava em voo: nunca sobrescrever
                // um estado potencialmente mais recente em disco.
                val newer = readVerifiedMetaForEndpointOrNull(checkedCatalogUrl)
                if (newer != null) {
                    return@synchronized CdkCatalogFetchResult(
                        document = newer.document,
                        fromCache = true,
                        stale = false,
                        lastSuccessEpochMs = newer.lastSuccessEpochMs,
                    )
                }
                return@synchronized CdkCatalogFetchResult(
                    document = verifiedPayload.document,
                    fromCache = false,
                    stale = false,
                    lastSuccessEpochMs = clock(),
                )
            }
            val now = clock()
            val meta = CachedCatalogMeta(
                endpointUrl = checkedCatalogUrl,
                etag = sanitizeEtag(responseEtag),
                lastSuccessEpochMs = now,
                indexVersion = SUPPORTED_INDEX_VERSION,
                catalogBase64 = verifiedPayload.catalogBase64,
                signatureBase64 = verifiedPayload.signatureBase64,
            )
            persistMetaOrThrowLocked(meta)
            deleteLegacyCacheFilesLocked()
            CdkCatalogFetchResult(
                document = verifiedPayload.document,
                fromCache = false,
                stale = false,
                lastSuccessEpochMs = now,
            )
        }
    }

    private fun readIndexBodyLimited(input: InputStream?, contentLength: Long): ByteArray {
        if (contentLength > MAX_INDEX_BYTES) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Índice do catálogo excede o limite de $MAX_INDEX_BYTES bytes",
                cause = CdkSecurityException("Índice do catálogo excede o limite de $MAX_INDEX_BYTES bytes"),
                allowStaleFallback = false,
            )
        }
        if (input == null) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Resposta sem conteúdo para o índice do catálogo",
                allowStaleFallback = false,
            )
        }
        val bytes = try {
            readLimited(input, MAX_INDEX_BYTES, "índice do catálogo")
        } catch (e: CdkSecurityException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = e.message ?: "Índice do catálogo excede o limite permitido",
                cause = e,
                allowStaleFallback = false,
            )
        }
        if (bytes.isEmpty()) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Índice do catálogo vazio",
                allowStaleFallback = false,
            )
        }
        return bytes
    }

    private fun parseAndVerifyIndex(rawIndexBytes: ByteArray): VerifiedIndexPayload {
        if (rawIndexBytes.isEmpty() || rawIndexBytes.size.toLong() > MAX_INDEX_BYTES) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Tamanho inválido para o índice do catálogo",
                allowStaleFallback = false,
            )
        }
        val rawText = try {
            decodeUtf8Strict(rawIndexBytes)
        } catch (e: CharacterCodingException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Codificação UTF-8 inválida no índice do catálogo",
                cause = e,
                allowStaleFallback = false,
            )
        }
        try {
            ensureUniqueJsonKeys(rawText)
        } catch (e: DuplicateJsonKeyException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.SCHEMA,
                message = "Chave JSON duplicada no envelope CDKIndex: ${e.key}",
                cause = e,
                allowStaleFallback = false,
            )
        } catch (e: SerializationException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "JSON inválido no índice do catálogo",
                cause = e,
                allowStaleFallback = false,
            )
        }

        val element = try {
            STRICT_JSON.parseToJsonElement(rawText)
        } catch (e: SerializationException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "JSON inválido no índice do catálogo",
                cause = e,
                allowStaleFallback = false,
            )
        } catch (e: IllegalArgumentException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "JSON inválido no índice do catálogo",
                cause = e,
                allowStaleFallback = false,
            )
        }

        val obj = element as? JsonObject ?: throw catalogException(
            kind = CdkCatalogErrorKind.SCHEMA,
            message = "Envelope do índice do catálogo deve ser um objeto JSON",
            allowStaleFallback = false,
        )
        if ((obj.keys - EXPECTED_INDEX_KEYS).isNotEmpty()) {
            throw catalogException(
                kind = CdkCatalogErrorKind.SCHEMA,
                message = "Campos desconhecidos no envelope CDKIndex",
                allowStaleFallback = false,
            )
        }
        for (requiredKey in EXPECTED_INDEX_KEYS) {
            if (requiredKey !in obj) {
                throw catalogException(
                    kind = CdkCatalogErrorKind.SCHEMA,
                    message = "Campo obrigatório ausente no envelope CDKIndex: $requiredKey",
                    allowStaleFallback = false,
                )
            }
        }

        val formatPrimitive = obj["format"] as? JsonPrimitive
        if (formatPrimitive == null || !formatPrimitive.isString || formatPrimitive.content != INDEX_FORMAT) {
            throw catalogException(
                kind = CdkCatalogErrorKind.SCHEMA,
                message = "Formato de índice não suportado",
                allowStaleFallback = false,
            )
        }

        val versionPrimitive = obj["version"] as? JsonPrimitive
        val indexVersion = if (versionPrimitive != null && !versionPrimitive.isString) {
            parseStrictInt(versionPrimitive.content)
        } else {
            null
        }
        if (indexVersion != SUPPORTED_INDEX_VERSION) {
            throw catalogException(
                kind = CdkCatalogErrorKind.SCHEMA,
                message = "Versão do formato CDKIndex não suportada",
                allowStaleFallback = false,
            )
        }

        val catalogB64Primitive = obj["catalogBase64"] as? JsonPrimitive
        if (catalogB64Primitive == null || !catalogB64Primitive.isString || catalogB64Primitive.content.isEmpty()) {
            throw catalogException(
                kind = CdkCatalogErrorKind.SCHEMA,
                message = "Campo catalogBase64 inválido ou ausente",
                allowStaleFallback = false,
            )
        }
        val sigB64Primitive = obj["signatureBase64"] as? JsonPrimitive
        if (sigB64Primitive == null || !sigB64Primitive.isString || sigB64Primitive.content.isEmpty()) {
            throw catalogException(
                kind = CdkCatalogErrorKind.SCHEMA,
                message = "Campo signatureBase64 inválido ou ausente",
                allowStaleFallback = false,
            )
        }

        val catalogBase64 = catalogB64Primitive.content
        val signatureBase64 = sigB64Primitive.content
        val catalogBytes = decodeBase64Strict(catalogBase64, "catalogBase64")
        val sigBytes = decodeBase64Strict(signatureBase64, "signatureBase64")

        if (catalogBytes.isEmpty() || catalogBytes.size > MAX_CATALOG_BYTES) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Catálogo decodificado fora do limite permitido (${catalogBytes.size} bytes)",
                cause = CdkSecurityException("Catálogo decodificado fora do limite permitido"),
                allowStaleFallback = false,
            )
        }
        if (sigBytes.size != SIG_BLOB_SIZE) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Assinatura decodificada com tamanho inválido (${sigBytes.size} bytes)",
                cause = CdkSecurityException("Assinatura decodificada com tamanho inválido"),
                allowStaleFallback = false,
            )
        }

        val document = try {
            verifyAndValidateCatalogBytes(catalogBytes, sigBytes)
        } catch (e: CatalogUtf8DecodeException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Codificação UTF-8 inválida no conteúdo do catálogo",
                cause = e.cause ?: e,
                allowStaleFallback = false,
            )
        } catch (e: CdkSecurityException) {
            val kind = classifyCatalogSecurityFailure(e)
            throw catalogException(
                kind = kind,
                message = e.message ?: "Falha na verificação do catálogo",
                cause = e,
                allowStaleFallback = false,
            )
        }

        return VerifiedIndexPayload(
            document = document,
            catalogBase64 = catalogBase64,
            signatureBase64 = signatureBase64,
        )
    }

    private fun verifyAndValidateCatalogBytes(catalogBytes: ByteArray, sigBytes: ByteArray): CdkCatalogDocument {
        if (catalogBytes.isEmpty() || catalogBytes.size > MAX_CATALOG_BYTES) {
            throw CdkSecurityException("Catálogo fora do limite permitido (${catalogBytes.size} bytes)")
        }
        if (sigBytes.size != SIG_BLOB_SIZE) {
            throw CdkSecurityException("Assinatura do catálogo com tamanho inválido (${sigBytes.size} bytes)")
        }
        // 1. Verificação Ed25519 primeiro.
        val document = verifier.verifyCatalog(catalogBytes, sigBytes)
        // 2. Decodificação estrita UTF-8 (CodingErrorAction.REPORT) e rejeição de chaves duplicadas.
        val catalogText = try {
            decodeUtf8Strict(catalogBytes)
        } catch (e: CharacterCodingException) {
            throw CatalogUtf8DecodeException(e)
        }
        try {
            ensureUniqueJsonKeys(catalogText)
        } catch (e: DuplicateJsonKeyException) {
            throw CdkSecurityException("Chave duplicada no JSON do catálogo: ${e.key}", e)
        } catch (e: SerializationException) {
            throw CdkSecurityException("Catálogo com JSON inválido", e)
        }
        // 3. Validação de todas as invariantes do documento e entradas (mesma lógica no online e cache).
        validateCatalogDocumentInvariants(document, maxModuleBytes)
        return document
    }

    private fun decodeBase64Strict(encoded: String, fieldName: String): ByteArray {
        if (encoded.isEmpty() || encoded.length % 4 != 0) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Base64 truncado ou inválido em $fieldName",
                allowStaleFallback = false,
            )
        }
        val decoded = try {
            Base64.getDecoder().decode(encoded)
        } catch (e: IllegalArgumentException) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Base64 malformado em $fieldName",
                cause = e,
                allowStaleFallback = false,
            )
        }
        if (Base64.getEncoder().encodeToString(decoded) != encoded) {
            throw catalogException(
                kind = CdkCatalogErrorKind.DECODE,
                message = "Base64 não canônico ou truncado em $fieldName",
                allowStaleFallback = false,
            )
        }
        return decoded
    }

    private fun readVerifiedCacheInternalOrNull(): VerifiedCacheRecord? {
        readVerifiedMetaInternalOrNull()?.let { return it }
        return readVerifiedLegacyCacheOrNull()
    }

    private fun readVerifiedMetaForEndpointOrNull(expectedEndpointUrl: String): VerifiedCacheRecord? =
        readVerifiedMetaInternalOrNull()?.takeIf { !it.isLegacy && it.endpointUrl == expectedEndpointUrl }

    private fun readVerifiedMetaInternalOrNull(): VerifiedCacheRecord? = runCatching {
        if (!cachedMeta.isFile) return null
        val len = cachedMeta.length()
        if (len <= 0L || len > MAX_META_FILE_BYTES) return null
        val metaText = decodeUtf8Strict(cachedMeta.readBytes())
        ensureUniqueJsonKeys(metaText)
        val meta = STRICT_JSON.decodeFromString(CachedCatalogMeta.serializer(), metaText)
        if (!meta.endpointUrl.startsWith("https://", ignoreCase = true)) return null
        if (meta.indexVersion != SUPPORTED_INDEX_VERSION || meta.lastSuccessEpochMs < 0L) return null
        val catalogBytes = decodeBase64BytesOrNull(meta.catalogBase64) ?: return null
        val sigBytes = decodeBase64BytesOrNull(meta.signatureBase64) ?: return null
        val document = verifyAndValidateCatalogBytes(catalogBytes, sigBytes)
        VerifiedCacheRecord(
            document = document,
            lastSuccessEpochMs = meta.lastSuccessEpochMs,
            endpointUrl = meta.endpointUrl,
            etag = sanitizeEtag(meta.etag),
            catalogBase64 = meta.catalogBase64,
            signatureBase64 = meta.signatureBase64,
            isLegacy = false,
        )
    }.getOrNull()

    private fun readVerifiedLegacyCacheOrNull(): VerifiedCacheRecord? = runCatching {
        if (!cachedCatalog.isFile || !cachedSignature.isFile) return null
        val catLen = cachedCatalog.length()
        val sigLen = cachedSignature.length()
        if (catLen <= 0L || catLen > MAX_CATALOG_BYTES || sigLen != SIG_BLOB_SIZE.toLong()) return null
        val catalogBytes = cachedCatalog.readBytes()
        val sigBytes = cachedSignature.readBytes()
        val document = verifyAndValidateCatalogBytes(catalogBytes, sigBytes)
        VerifiedCacheRecord(
            document = document,
            lastSuccessEpochMs = 0L,
            endpointUrl = LEGACY_CATALOG_URL,
            etag = null,
            catalogBase64 = Base64.getEncoder().encodeToString(catalogBytes),
            signatureBase64 = Base64.getEncoder().encodeToString(sigBytes),
            isLegacy = true,
        )
    }.getOrNull()

    private fun persistMetaOrThrowLocked(meta: CachedCatalogMeta) {
        try {
            if (!catalogCacheDir.isDirectory && !catalogCacheDir.mkdirs()) {
                throw IOException("Não foi possível criar o diretório de cache do catálogo")
            }
            val bytes = STRICT_JSON.encodeToString(CachedCatalogMeta.serializer(), meta).toByteArray(Charsets.UTF_8)
            writeAtomically(cachedMeta, bytes)
            cacheGeneration++
        } catch (e: Exception) {
            val hasValid = readVerifiedCacheInternalOrNull() != null
            throw CdkCatalogException(
                hasValidCache = hasValid,
                kind = CdkCatalogErrorKind.DISK_WRITE,
                message = "Falha ao gravar o cache local do catálogo",
                cause = e,
            )
        }
    }

    private fun clearBadEtagLocked(endpointUrl: String) {
        if (!cachedMeta.isFile) return
        val verified = readVerifiedMetaInternalOrNull()
        if (verified == null) {
            runCatching {
                if (cachedMeta.delete()) cacheGeneration++
            }
        } else if (verified.endpointUrl == endpointUrl && verified.etag != null) {
            runCatching {
                val cleared = CachedCatalogMeta(
                    endpointUrl = verified.endpointUrl,
                    etag = null,
                    lastSuccessEpochMs = verified.lastSuccessEpochMs,
                    indexVersion = SUPPORTED_INDEX_VERSION,
                    catalogBase64 = verified.catalogBase64,
                    signatureBase64 = verified.signatureBase64,
                )
                val bytes = STRICT_JSON.encodeToString(CachedCatalogMeta.serializer(), cleared).toByteArray(Charsets.UTF_8)
                writeAtomically(cachedMeta, bytes)
                cacheGeneration++
            }
        }
    }

    private fun deleteLegacyCacheFilesLocked() {
        runCatching { cachedCatalog.delete() }
        runCatching { cachedSignature.delete() }
        runCatching { cachedEtag.delete() }
        if (legacyCatalogDir.absolutePath != catalogCacheDir.absolutePath) {
            runCatching {
                if (legacyCatalogDir.isDirectory && legacyCatalogDir.listFiles()?.isEmpty() == true) {
                    legacyCatalogDir.delete()
                }
            }
        }
    }

    private fun catalogException(
        kind: CdkCatalogErrorKind,
        message: String,
        cause: Throwable? = null,
        allowStaleFallback: Boolean,
    ): CdkCatalogException {
        val hasValid = synchronized(cacheLock) { readVerifiedCacheInternalOrNull() != null }
        return CdkCatalogException(
            hasValidCache = hasValid,
            kind = kind,
            message = message,
            cause = cause,
        ).also { it.allowStaleFallback = allowStaleFallback }
    }

    // ---- Download de módulos ----

    /**
     * Baixa o `.cdk` de [entry] para [targetFile] (via arquivo `.part` e rename atômico),
     * conferindo tamanho e SHA-256 declarados no catálogo verificado.
     */
    fun downloadModule(
        entry: CdkCatalogEntry,
        bearerToken: String? = null,
        targetFile: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File {
        val expectedSha = entry.sha256.lowercase()
        if (expectedSha.length != 64 || expectedSha.any { Character.digit(it, 16) < 0 }) {
            throw CdkSecurityException("SHA-256 do catálogo malformado para ${entry.id}")
        }
        validateCatalogEntryInvariants(entry.copy(sha256 = expectedSha), maxModuleBytes)
        val checkedDownloadUrl = requireHttps(entry.downloadUrl)
        val parentDir = targetFile.parentFile ?: throw IOException("Diretório de destino inválido para ${targetFile.name}")
        if (!parentDir.isDirectory && !parentDir.mkdirs()) {
            throw IOException("Não foi possível criar o diretório de destino para ${entry.id}")
        }
        val partFile = File(parentDir, "${targetFile.name}.part")
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            fun streamFromResponse(response: CdkHttpResponse) {
                if (response.contentLength > entry.sizeBytes) {
                    throw CdkSecurityException("Módulo ${entry.id} maior que o declarado no catálogo")
                }
                val body = response.body ?: throw IOException("Resposta sem conteúdo para ${entry.id}")
                FileOutputStream(partFile).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    onProgress(0L, entry.sizeBytes)
                    while (true) {
                        val n = body.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > entry.sizeBytes) {
                            throw CdkSecurityException("Módulo ${entry.id} maior que o declarado no catálogo")
                        }
                        sha.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        onProgress(total, entry.sizeBytes)
                    }
                    if (total != entry.sizeBytes) {
                        throw CdkSecurityException("Download incompleto de ${entry.id}: $total de ${entry.sizeBytes} bytes")
                    }
                    out.flush()
                    out.fd.sync()
                }
            }
            transport.execute(
                CdkHttpRequest(
                    url = checkedDownloadUrl,
                    headers = buildHeaders(checkedDownloadUrl, bearerToken, accept = "application/octet-stream"),
                    followRedirects = true,
                ),
            ).use { response ->
                if (response.code == HttpURLConnection.HTTP_OK) {
                    streamFromResponse(response)
                } else if (response.code == HttpURLConnection.HTTP_NOT_FOUND && !bearerToken.isNullOrBlank()) {
                    val parsed = parseGithubLatestDownloadUrl(entry.downloadUrl)
                        ?: throw IOException("Falha ao baixar o módulo ${entry.id}: HTTP ${response.code}")
                    val assets = fetchGithubReleaseAssets(parsed.first, parsed.second, bearerToken)
                    val assetUrl = requireHttps(
                        assets[parsed.third]
                            ?: throw IOException("Asset ${parsed.third} não encontrado na release mais recente"),
                    )
                    transport.execute(
                        CdkHttpRequest(
                            url = assetUrl,
                            headers = buildHeaders(assetUrl, bearerToken, accept = "application/octet-stream"),
                            followRedirects = true,
                        ),
                    ).use { assetResp ->
                        if (assetResp.code != HttpURLConnection.HTTP_OK) {
                            throw IOException("Falha ao baixar o módulo ${entry.id} via API: HTTP ${assetResp.code}")
                        }
                        streamFromResponse(assetResp)
                    }
                } else {
                    throw IOException("Falha ao baixar o módulo ${entry.id}: HTTP ${response.code}")
                }
            }
            if (!MessageDigest.isEqual(sha.digest(), hexToBytes(expectedSha))) {
                throw CdkSecurityException("SHA-256 divergente no módulo baixado ${entry.id}")
            }
            val verifiedArchive = verifier.verifyCdkFile(partFile, maxModuleBytes)
            if (verifiedArchive.manifest.id != entry.id) {
                throw CdkSecurityException(
                    "Módulo baixado declara id '${verifiedArchive.manifest.id}', esperado '${entry.id}'",
                )
            }
            if (verifiedArchive.manifest.versionCode != entry.versionCode) {
                throw CdkSecurityException(
                    "Módulo baixado declara versionCode ${verifiedArchive.manifest.versionCode}, esperado ${entry.versionCode}",
                )
            }
            moveAtomically(partFile, targetFile)
            return targetFile
        } finally {
            if (partFile.exists()) partFile.delete()
        }
    }

    // ---- Utilitários ----

    private fun fetchGithubReleaseAssets(owner: String, repo: String, bearerToken: String): Map<String, String> {
        val apiUrl = requireHttps("https://api.github.com/repos/$owner/$repo/releases/latest")
        val body = transport.execute(
            CdkHttpRequest(
                url = apiUrl,
                headers = buildHeaders(apiUrl, bearerToken, accept = "application/vnd.github+json"),
                followRedirects = false,
            ),
        ).use { response ->
            if (response.code != HttpURLConnection.HTTP_OK) {
                throw IOException("Falha ao consultar release privada: HTTP ${response.code}")
            }
            readLimited(response.body, MAX_CATALOG_BYTES.toLong(), "metadados da release")
        }
        val root = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
        val assets = root["assets"]?.jsonArray ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (elem in assets) {
            val obj = elem.jsonObject
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://api.github.com/", ignoreCase = true) } ?: continue
            result[name] = url
        }
        return result
    }

    private fun buildHeaders(targetUrl: String, bearerToken: String?, accept: String): MutableMap<String, String> {
        val headers = linkedMapOf("Accept" to accept, "User-Agent" to USER_AGENT)
        val token = bearerToken?.trim()
        if (!token.isNullOrEmpty()) {
            if (!isSafeHeaderValue(token)) throw IllegalArgumentException("Token de acesso inválido")
            if (isTrustedAuthDestination(targetUrl, listOf(catalogUrl))) {
                headers["Authorization"] = "Bearer $token"
            }
        }
        return headers
    }

    private fun readLimited(input: InputStream?, limit: Long, what: String): ByteArray {
        if (input == null) throw IOException("Resposta sem conteúdo ($what)")
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw CdkSecurityException("Resposta excede o limite de $limit bytes ($what)")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        val parent = file.parentFile ?: throw IOException("Diretório de destino inválido para ${file.name}")
        val tmp = File(parent, "${file.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            moveAtomically(tmp, file)
        } finally {
            if (tmp.isFile) tmp.delete()
        }
    }

    private fun moveAtomically(from: File, to: File) {
        val fromParent = from.parentFile?.canonicalFile
            ?: throw IOException("Diretório de origem inválido para movimentação atômica: ${from.name}")
        val toParent = to.parentFile?.canonicalFile
            ?: throw IOException("Diretório de destino inválido para movimentação atômica: ${to.name}")
        if (fromParent != toParent) {
            throw IOException("Movimentação atômica exige o mesmo diretório para ${from.name} -> ${to.name}")
        }
        atomicFileMover(from, to)
    }

    private class DuplicateJsonKeyException(val key: String) : RuntimeException("Chave duplicada: $key")
    private class CatalogUtf8DecodeException(cause: CharacterCodingException) : RuntimeException(cause)

    companion object {
        const val DEFAULT_CATALOG_URL =
            "https://raw.githubusercontent.com/rorati/celldroidkit-modules/catalog/catalog.cdkindex"
        const val CACHE_DIR_NAME = "cdk_catalog"
        const val META_FILE_NAME = "catalog_meta.json"
        const val MAX_INDEX_BYTES: Long = 3L * 1024 * 1024
        const val MAX_MODULE_BYTES: Long = 16L * 1024 * 1024
        const val HTTP_NOT_MODIFIED = 304
        const val INDEX_FORMAT = "CDKIndex"
        const val SUPPORTED_INDEX_VERSION = 1
        const val MAX_JSON_DEPTH = 16

        private const val LEGACY_CATALOG_URL =
            "https://github.com/rorati/celldroidkit-modules/releases/latest/download/catalog.json"
        private const val LEGACY_CATALOG_FILE = "catalog.json"
        private const val LEGACY_SIGNATURE_FILE = "catalog.sig"
        private const val LEGACY_ETAG_FILE = "catalog.etag"
        private const val MAX_META_FILE_BYTES: Long = MAX_INDEX_BYTES + 4096L
        private const val USER_AGENT = "CellDroidKit"

        internal val DEFAULT_ATOMIC_FILE_MOVER: (File, File) -> Unit = { from, to ->
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }

        private val EXPECTED_INDEX_KEYS = setOf("format", "version", "catalogBase64", "signatureBase64")
        private val STRICT_JSON = Json {
            isLenient = false
            ignoreUnknownKeys = false
            allowSpecialFloatingPointValues = false
        }

        private val GITHUB_LATEST_ASSET_REGEX = Regex(
            """^https://github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/releases/latest/download/([^/?#]+)$""",
            RegexOption.IGNORE_CASE,
        )

        private fun resolveCatalogDir(base: File): File =
            if (base.name == CACHE_DIR_NAME) base else File(base, CACHE_DIR_NAME)

        private fun validateCatalogDocumentInvariants(document: CdkCatalogDocument, maxBytes: Long) {
            if (document.schemaVersion != SUPPORTED_CATALOG_SCHEMA_VERSION) {
                throw CdkSecurityException("Versão de esquema do catálogo não suportada: ${document.schemaVersion}")
            }
            if (document.generatedAtEpochSec < 0L) {
                throw CdkSecurityException("Timestamp inválido no catálogo: ${document.generatedAtEpochSec}")
            }
            val seenIds = HashSet<String>(document.modules.size)
            for (entry in document.modules) {
                if (!seenIds.add(entry.id)) {
                    throw CdkSecurityException("Catálogo com módulo duplicado: ${entry.id}")
                }
                validateCatalogEntryInvariants(entry, maxBytes)
            }
        }

        private fun validateCatalogEntryInvariants(entry: CdkCatalogEntry, maxBytes: Long) {
            if (!ID_REGEX.matches(entry.id)) {
                throw CdkSecurityException("Catálogo com id de módulo inválido: ${entry.id}")
            }
            val version = entry.version
            if (version.isBlank() || version != version.trim() || version.length > 64 ||
                version.any { it < ' ' || it == '\u007F' }
            ) {
                throw CdkSecurityException("Catálogo com versão inválida para ${entry.id}")
            }
            if (entry.versionCode < 1) {
                throw CdkSecurityException("Catálogo com versionCode inválido para ${entry.id}: ${entry.versionCode}")
            }
            if (entry.minApiVersion < 1 || entry.maxApiVersion < entry.minApiVersion) {
                throw CdkSecurityException(
                    "Catálogo com faixa de API inválida para ${entry.id}: ${entry.minApiVersion}..${entry.maxApiVersion}",
                )
            }
            if (!SHA256_HEX_REGEX.matches(entry.sha256)) {
                throw CdkSecurityException("Catálogo com SHA-256 inválido para ${entry.id}")
            }
            if (entry.sizeBytes <= 0L || entry.sizeBytes > maxBytes) {
                throw CdkSecurityException(
                    "Catálogo com tamanho fora do limite permitido para ${entry.id}: ${entry.sizeBytes} bytes",
                )
            }
            val rawUrl = entry.downloadUrl
            if (rawUrl.isBlank() || rawUrl != rawUrl.trim() || !isSafeHeaderValue(rawUrl) || rawUrl.any(Char::isWhitespace)) {
                throw CdkSecurityException("Catálogo com URL de download inválida para ${entry.id}")
            }
            requireHttps(rawUrl)
            val parsedUrl = runCatching { URL(rawUrl) }.getOrNull()
                ?: throw CdkSecurityException("Catálogo com URL de download malformada para ${entry.id}")
            val parsedUri = runCatching { URI(rawUrl) }.getOrNull()
                ?: throw CdkSecurityException("Catálogo com URI de download malformada para ${entry.id}")
            if (!parsedUrl.protocol.equals("https", ignoreCase = true) ||
                parsedUrl.host.isNullOrBlank() ||
                parsedUri.host.isNullOrBlank()
            ) {
                throw CdkSecurityException("Catálogo exige URL HTTPS com host válido para ${entry.id}")
            }
        }

        private fun ensureUniqueJsonKeys(text: String) {
            val start = skipJsonWs(text, 0)
            val end = scanJsonValue(text, start)
            if (skipJsonWs(text, end) != text.length) {
                throw SerializationException("Conteúdo extra após o valor JSON")
            }
        }

        private fun skipJsonWs(text: String, from: Int): Int {
            var i = from
            while (i < text.length) {
                val c = text[i]
                if (c != ' ' && c != '\t' && c != '\r' && c != '\n') break
                i++
            }
            return i
        }

        private class JsonContainerFrame(
            val isObject: Boolean,
            val seenKeys: HashSet<String>? = if (isObject) HashSet() else null,
        )

        private fun scanJsonValue(text: String, pos: Int): Int {
            val stack = ArrayDeque<JsonContainerFrame>()
            var i = pos
            while (true) {
                if (i >= text.length) throw SerializationException("JSON truncado")
                when (text[i]) {
                    '{' -> {
                        if (stack.size + 1 > MAX_JSON_DEPTH) {
                            throw SerializationException("Profundidade máxima de JSON excedida ($MAX_JSON_DEPTH)")
                        }
                        i = skipJsonWs(text, i + 1)
                        if (i >= text.length) throw SerializationException("Objeto JSON não terminado")
                        if (text[i] == '}') {
                            i += 1
                        } else {
                            if (text[i] != '"') {
                                throw SerializationException("Chave JSON inválida na posição $i")
                            }
                            val frame = JsonContainerFrame(isObject = true)
                            val (key, afterKey) = readJsonString(text, i)
                            frame.seenKeys!!.add(key)
                            i = skipJsonWs(text, afterKey)
                            if (i >= text.length || text[i] != ':') {
                                throw SerializationException("Esperado ':' após chave JSON na posição $i")
                            }
                            i = skipJsonWs(text, i + 1)
                            stack.addLast(frame)
                            continue
                        }
                    }
                    '[' -> {
                        if (stack.size + 1 > MAX_JSON_DEPTH) {
                            throw SerializationException("Profundidade máxima de JSON excedida ($MAX_JSON_DEPTH)")
                        }
                        i = skipJsonWs(text, i + 1)
                        if (i >= text.length) throw SerializationException("Array JSON não terminado")
                        if (text[i] == ']') {
                            i += 1
                        } else {
                            stack.addLast(JsonContainerFrame(isObject = false))
                            continue
                        }
                    }
                    '"' -> {
                        i = readJsonString(text, i).second
                    }
                    else -> {
                        val tokenStart = i
                        while (i < text.length) {
                            val c = text[i]
                            if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == ',' || c == '}' || c == ']') {
                                break
                            }
                            i++
                        }
                        if (i == tokenStart) throw SerializationException("Token JSON inválido na posição $tokenStart")
                    }
                }

                var needNextValue = false
                while (stack.isNotEmpty()) {
                    val top = stack.last()
                    i = skipJsonWs(text, i)
                    if (top.isObject) {
                        if (i >= text.length) throw SerializationException("Objeto JSON não terminado")
                        when (text[i]) {
                            ',' -> {
                                i = skipJsonWs(text, i + 1)
                                if (i < text.length && text[i] == '}') {
                                    throw SerializationException("Vírgula final inválida em objeto JSON")
                                }
                                if (i >= text.length || text[i] != '"') {
                                    throw SerializationException("Chave JSON inválida na posição $i")
                                }
                                val (key, afterKey) = readJsonString(text, i)
                                if (!top.seenKeys!!.add(key)) {
                                    throw DuplicateJsonKeyException(key)
                                }
                                i = skipJsonWs(text, afterKey)
                                if (i >= text.length || text[i] != ':') {
                                    throw SerializationException("Esperado ':' após chave JSON na posição $i")
                                }
                                i = skipJsonWs(text, i + 1)
                                needNextValue = true
                                break
                            }
                            '}' -> {
                                i += 1
                                stack.removeLast()
                            }
                            else -> throw SerializationException("Separador inválido em objeto JSON na posição $i")
                        }
                    } else {
                        if (i >= text.length) throw SerializationException("Array JSON não terminado")
                        when (text[i]) {
                            ',' -> {
                                i = skipJsonWs(text, i + 1)
                                if (i < text.length && text[i] == ']') {
                                    throw SerializationException("Vírgula final inválida em array JSON")
                                }
                                needNextValue = true
                                break
                            }
                            ']' -> {
                                i += 1
                                stack.removeLast()
                            }
                            else -> throw SerializationException("Separador inválido em array JSON na posição $i")
                        }
                    }
                }
                if (!needNextValue) {
                    return i
                }
            }
        }

        private fun readJsonString(text: String, startQuote: Int): Pair<String, Int> {
            val sb = StringBuilder()
            var i = startQuote + 1
            while (i < text.length) {
                val ch = text[i++]
                if (ch == '"') return sb.toString() to i
                if (ch < ' ') throw SerializationException("Caractere de controle não escapado em string JSON")
                if (ch == '\\') {
                    if (i >= text.length) throw SerializationException("Escape truncado em string JSON")
                    when (val esc = text[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > text.length) throw SerializationException("Escape Unicode truncado")
                            val d0 = Character.digit(text[i], 16)
                            val d1 = Character.digit(text[i + 1], 16)
                            val d2 = Character.digit(text[i + 2], 16)
                            val d3 = Character.digit(text[i + 3], 16)
                            if (d0 < 0 || d1 < 0 || d2 < 0 || d3 < 0) {
                                throw SerializationException("Escape Unicode inválido")
                            }
                            sb.append(((d0 shl 12) or (d1 shl 8) or (d2 shl 4) or d3).toChar())
                            i += 4
                        }
                        else -> throw SerializationException("Escape JSON inválido: \\$esc")
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw SerializationException("String JSON não terminada")
        }

        internal fun parseGithubLatestDownloadUrl(url: String): Triple<String, String, String>? {
            val m = GITHUB_LATEST_ASSET_REGEX.matchEntire(url) ?: return null
            return Triple(m.groupValues[1], m.groupValues[2], m.groupValues[3])
        }

        internal fun requireHttps(url: String): String {
            if (!url.startsWith("https://", ignoreCase = true)) {
                throw CdkSecurityException("Somente URLs HTTPS são aceitas para o catálogo de módulos")
            }
            return url
        }

        internal fun isSafeHeaderValue(value: String): Boolean = value.none { it < ' ' || it == '\u007F' }

        internal fun effectivePort(url: URL): Int = if (url.port != -1) url.port else url.defaultPort

        internal fun isTrustedAuthDestination(
            targetUrl: String,
            allowedOrigins: List<String>,
        ): Boolean {
            val target = runCatching { URL(targetUrl) }.getOrNull() ?: return false
            if (!target.protocol.equals("https", ignoreCase = true)) return false
            val targetHost = target.host ?: return false
            val targetPort = effectivePort(target)
            if (targetPort == 443 &&
                (targetHost.equals("raw.githubusercontent.com", ignoreCase = true) ||
                    targetHost.equals("github.com", ignoreCase = true) ||
                    targetHost.equals("api.github.com", ignoreCase = true))
            ) {
                return true
            }
            return allowedOrigins.any { origin ->
                val u = runCatching { URL(origin) }.getOrNull() ?: return@any false
                u.protocol.equals("https", ignoreCase = true) &&
                    u.host.equals(targetHost, ignoreCase = true) &&
                    effectivePort(u) == targetPort
            }
        }

        private fun sanitizeEtag(etag: String?): String? =
            etag?.trim()?.takeIf { it.isNotEmpty() && it.length <= 512 && isSafeHeaderValue(it) }

        private fun decodeUtf8Strict(bytes: ByteArray): String =
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()

        private fun decodeBase64BytesOrNull(encoded: String): ByteArray? {
            if (encoded.isEmpty() || encoded.length % 4 != 0) return null
            val decoded = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: return null
            if (Base64.getEncoder().encodeToString(decoded) != encoded) return null
            return decoded
        }

        private fun parseStrictInt(raw: String): Int? {
            if (raw.isEmpty()) return null
            val start = if (raw[0] == '-') 1 else 0
            if (start == raw.length) return null
            if (raw.length - start > 1 && raw[start] == '0') return null
            for (i in start until raw.length) {
                if (raw[i] !in '0'..'9') return null
            }
            return raw.toIntOrNull()
        }

        private fun classifyCatalogSecurityFailure(error: CdkSecurityException): CdkCatalogErrorKind {
            val msg = error.message.orEmpty()
            return if (
                msg.startsWith("Assinatura", ignoreCase = true) ||
                msg.contains("chave", ignoreCase = true)
            ) {
                CdkCatalogErrorKind.SIGNATURE
            } else {
                CdkCatalogErrorKind.SCHEMA
            }
        }

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = ((Character.digit(hex[2 * i], 16) shl 4) or Character.digit(hex[2 * i + 1], 16)).toByte()
            }
            return out
        }
    }
}

/**
 * Transporte padrão via `HttpURLConnection`, com redirecionamentos tratados manualmente:
 * somente HTTPS, no máximo [maxRedirects], e o cabeçalho `Authorization` é descartado quando o
 * redirecionamento troca de host (ex.: CDN de assets de release).
 */
class HttpUrlConnectionTransport internal constructor(
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int,
    private val maxRedirects: Int,
    private val hopExecutor: ((URL, Map<String, String>) -> CdkHttpResponse)?,
) : CdkHttpTransport {

    constructor(
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 30_000,
        maxRedirects: Int = 5,
    ) : this(
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        maxRedirects = maxRedirects,
        hopExecutor = null,
    )

    override fun execute(request: CdkHttpRequest): CdkHttpResponse {
        var url = URL(request.url)
        val originalHost = url.host
        val originalPort = GithubReleaseCatalogClient.effectivePort(url)
        var headers = request.headers
        val allowedHops = if (request.followRedirects) maxRedirects + 1 else 1
        repeat(allowedHops) {
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Redirecionamento para protocolo não seguro recusado")
            }
            val response = hopExecutor?.invoke(url, headers) ?: openSingleConnectionHop(url, headers)
            val code = response.code
            if (code in 300..399 && code != GithubReleaseCatalogClient.HTTP_NOT_MODIFIED) {
                if (!request.followRedirects) {
                    return response
                }
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) throw IOException("Redirecionamento sem destino")
                url = URL(url, location)
                if (!url.host.equals(originalHost, ignoreCase = true) ||
                    GithubReleaseCatalogClient.effectivePort(url) != originalPort
                ) {
                    headers = headers.filterKeys { !it.equals("Authorization", ignoreCase = true) }
                }
                return@repeat
            }
            return response
        }
        throw IOException("Redirecionamentos em excesso")
    }

    private fun openSingleConnectionHop(url: URL, headers: Map<String, String>): CdkHttpResponse {
        val connection = url.openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.requestMethod = "GET"
        connection.useCaches = false
        headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
        val code = try {
            connection.responseCode
        } catch (e: IOException) {
            connection.disconnect()
            throw e
        }
        val responseHeaders = connection.headerFields
            .filterKeys { it != null }
            .mapKeys { it.key.lowercase() }
            .mapValues { it.value.firstOrNull().orEmpty() }
        val body = if (code >= 400) connection.errorStream else runCatching { connection.inputStream }.getOrNull()
        return CdkHttpResponse(
            code = code,
            headers = responseHeaders,
            body = body,
            contentLength = connection.contentLengthLong,
            onClose = { connection.disconnect() },
        )
    }
}
