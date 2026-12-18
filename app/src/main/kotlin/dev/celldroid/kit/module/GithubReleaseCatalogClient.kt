package dev.celldroid.kit.module

import android.content.Context
import dev.celldroid.runtime.CdkCatalogDocument
import dev.celldroid.runtime.CdkCatalogEntry
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.MAX_CATALOG_BYTES
import dev.celldroid.runtime.SIG_BLOB_SIZE
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Requisição GET feita pelo cliente de catálogo. */
data class CdkHttpRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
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
)

/**
 * Cliente do catálogo de módulos publicado como asset de release (`catalog.json` + `catalog.sig`).
 *
 * - Cache em `cacheDir/cdk_catalog/` com `ETag` (`If-None-Match` → `304 Not Modified`);
 * - resposta limitada a 2 MiB; assinatura Ed25519 obrigatória, inclusive ao reutilizar o cache;
 * - `Authorization: Bearer` opcional (repositórios privados em testes), nunca repassado a outro host;
 * - download de módulos com teto de 16 MiB e conferência de SHA-256 e tamanho do catálogo.
 *
 * Métodos bloqueantes: chamar fora da thread principal.
 */
class GithubReleaseCatalogClient(
    private val verifier: CdkSignatureVerifier,
    cacheDir: File,
    private val catalogUrl: String = DEFAULT_CATALOG_URL,
    private val signatureUrl: String = DEFAULT_SIGNATURE_URL,
    private val transport: CdkHttpTransport = HttpUrlConnectionTransport(),
    private val maxModuleBytes: Long = MAX_MODULE_BYTES,
) {
    constructor(context: Context, verifier: CdkSignatureVerifier) : this(verifier, context.cacheDir)

    private val catalogCacheDir = File(cacheDir, CACHE_DIR_NAME)
    private val cachedCatalog = File(catalogCacheDir, "catalog.json")
    private val cachedSignature = File(catalogCacheDir, "catalog.sig")
    private val cachedEtag = File(catalogCacheDir, "catalog.etag")
    private val lock = Any()

    // ---- Catálogo ----

    fun fetchCatalog(
        bearerToken: String? = null,
        forceRefresh: Boolean = false,
        allowStaleCacheOnError: Boolean = true,
    ): CdkCatalogFetchResult = synchronized(lock) {
        val etag = if (forceRefresh) null else readCachedEtag()
        try {
            fetchCatalogOnce(bearerToken, etag)
        } catch (e: CacheInvalidException) {
            clearCache()
            fetchCatalogOnce(bearerToken, null)
        } catch (e: IOException) {
            if (!allowStaleCacheOnError) throw e
            val cached = runCatching { readVerifiedCache() }.getOrNull() ?: throw e
            CdkCatalogFetchResult(cached, fromCache = true, stale = true)
        }
    }

    /** Catálogo do cache local, reverificado; `null` se ausente ou inválido. */
    fun cachedCatalogOrNull(): CdkCatalogDocument? = synchronized(lock) { runCatching { readVerifiedCache() }.getOrNull() }

    fun clearCache() {
        synchronized(lock) {
            cachedCatalog.delete()
            cachedSignature.delete()
            cachedEtag.delete()
        }
    }

    private fun fetchCatalogOnce(bearerToken: String?, etag: String?): CdkCatalogFetchResult {
        val headers = buildHeaders(bearerToken, accept = "application/json")
        if (etag != null) headers["If-None-Match"] = etag
        val (code, newEtag, catalogBytes) = transport.execute(CdkHttpRequest(requireHttps(catalogUrl), headers)).use { response ->
            when (response.code) {
                HTTP_NOT_MODIFIED -> Triple(HTTP_NOT_MODIFIED, null, null)
                HttpURLConnection.HTTP_OK -> Triple(
                    HttpURLConnection.HTTP_OK,
                    response.header("ETag"),
                    readLimited(response.body, MAX_CATALOG_BYTES.toLong(), "catálogo"),
                )
                else -> throw IOException("Falha ao baixar o catálogo: HTTP ${response.code}")
            }
        }
        if (code == HTTP_NOT_MODIFIED) {
            if (etag == null) throw IOException("Resposta 304 inesperada para o catálogo")
            val cached = try {
                readVerifiedCache()
            } catch (e: Exception) {
                throw CacheInvalidException(e)
            }
            return CdkCatalogFetchResult(cached, fromCache = true)
        }

        val sigBytes = transport.execute(
            CdkHttpRequest(requireHttps(signatureUrl), buildHeaders(bearerToken, accept = "application/octet-stream")),
        ).use { response ->
            if (response.code != HttpURLConnection.HTTP_OK) {
                throw IOException("Falha ao baixar a assinatura do catálogo: HTTP ${response.code}")
            }
            readLimited(response.body, MAX_SIGNATURE_BYTES, "assinatura do catálogo")
        }
        val document = verifier.verifyCatalog(catalogBytes!!, sigBytes)
        persistCache(catalogBytes, sigBytes, newEtag)
        return CdkCatalogFetchResult(document, fromCache = false)
    }

    private fun readVerifiedCache(): CdkCatalogDocument {
        if (!cachedCatalog.isFile || !cachedSignature.isFile) throw IOException("Catálogo sem cache local")
        if (cachedCatalog.length() > MAX_CATALOG_BYTES || cachedSignature.length() > MAX_SIGNATURE_BYTES) {
            throw CdkSecurityException("Cache do catálogo com tamanho inválido")
        }
        return verifier.verifyCatalog(cachedCatalog.readBytes(), cachedSignature.readBytes())
    }

    private fun readCachedEtag(): String? {
        if (!cachedEtag.isFile || !cachedCatalog.isFile || !cachedSignature.isFile) return null
        if (cachedEtag.length() > 1024) return null
        return cachedEtag.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() && isSafeHeaderValue(it) }
    }

    private fun persistCache(catalogBytes: ByteArray, sigBytes: ByteArray, etag: String?) {
        if (!catalogCacheDir.isDirectory && !catalogCacheDir.mkdirs()) return
        runCatching {
            // Invalida o ETag antes de trocar o par catálogo/assinatura.
            cachedEtag.delete()
            writeAtomically(cachedCatalog, catalogBytes)
            writeAtomically(cachedSignature, sigBytes)
            val safeEtag = etag?.trim()?.takeIf { it.isNotEmpty() && it.length <= 512 && isSafeHeaderValue(it) }
            if (safeEtag != null) writeAtomically(cachedEtag, safeEtag.toByteArray(Charsets.UTF_8))
        }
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
        if (entry.sizeBytes <= 0L || entry.sizeBytes > maxModuleBytes) {
            throw CdkSecurityException("Tamanho de módulo fora do limite permitido: ${entry.sizeBytes} bytes")
        }
        val expectedSha = entry.sha256.lowercase()
        if (expectedSha.length != 64 || expectedSha.any { Character.digit(it, 16) < 0 }) {
            throw CdkSecurityException("SHA-256 do catálogo malformado para ${entry.id}")
        }
        targetFile.parentFile?.mkdirs()
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            transport.execute(
                CdkHttpRequest(requireHttps(entry.downloadUrl), buildHeaders(bearerToken, accept = "application/octet-stream")),
            ).use { response ->
                if (response.code != HttpURLConnection.HTTP_OK) {
                    throw IOException("Falha ao baixar o módulo ${entry.id}: HTTP ${response.code}")
                }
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
            if (!MessageDigest.isEqual(sha.digest(), hexToBytes(expectedSha))) {
                throw CdkSecurityException("SHA-256 divergente no módulo baixado ${entry.id}")
            }
            moveAtomically(partFile, targetFile)
            return targetFile
        } finally {
            if (partFile.exists()) partFile.delete()
        }
    }

    // ---- Utilitários ----

    private fun buildHeaders(bearerToken: String?, accept: String): MutableMap<String, String> {
        val headers = linkedMapOf("Accept" to accept, "User-Agent" to USER_AGENT)
        val token = bearerToken?.trim()
        if (!token.isNullOrEmpty()) {
            if (!isSafeHeaderValue(token)) throw IllegalArgumentException("Token de acesso inválido")
            headers["Authorization"] = "Bearer $token"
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
        val tmp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        moveAtomically(tmp, file)
    }

    private fun moveAtomically(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private class CacheInvalidException(cause: Throwable) : Exception("Cache do catálogo inválido", cause)

    companion object {
        const val DEFAULT_CATALOG_URL = "https://github.com/rorati/CellDroidKit/releases/latest/download/catalog.json"
        const val DEFAULT_SIGNATURE_URL = "https://github.com/rorati/CellDroidKit/releases/latest/download/catalog.sig"
        const val CACHE_DIR_NAME = "cdk_catalog"
        const val MAX_MODULE_BYTES: Long = 16L * 1024 * 1024
        const val HTTP_NOT_MODIFIED = 304
        private const val MAX_SIGNATURE_BYTES: Long = SIG_BLOB_SIZE.toLong() * 16
        private const val USER_AGENT = "CellDroidKit"

        internal fun requireHttps(url: String): String {
            if (!url.startsWith("https://", ignoreCase = true)) {
                throw CdkSecurityException("Somente URLs HTTPS são aceitas para o catálogo de módulos")
            }
            return url
        }

        internal fun isSafeHeaderValue(value: String): Boolean = value.none { it < ' ' || it == '\u007F' }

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
class HttpUrlConnectionTransport(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxRedirects: Int = 5,
) : CdkHttpTransport {

    override fun execute(request: CdkHttpRequest): CdkHttpResponse {
        var url = URL(request.url)
        val originalHost = url.host
        var headers = request.headers
        repeat(maxRedirects + 1) {
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Redirecionamento para protocolo não seguro recusado")
            }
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
            if (code in 300..399 && code != GithubReleaseCatalogClient.HTTP_NOT_MODIFIED) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirecionamento sem destino")
                url = URL(url, location)
                if (!url.host.equals(originalHost, ignoreCase = true)) {
                    headers = headers.filterKeys { !it.equals("Authorization", ignoreCase = true) }
                }
                return@repeat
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
        throw IOException("Redirecionamentos em excesso")
    }
}
