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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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
        val checkedCatalogUrl = requireHttps(catalogUrl)
        val headers = buildHeaders(checkedCatalogUrl, bearerToken, accept = "application/json")
        if (etag != null) headers["If-None-Match"] = etag
        var resolvedAssets: Map<String, String>? = null
        val (code, newEtag, catalogBytes) = transport.execute(CdkHttpRequest(checkedCatalogUrl, headers)).use { response ->
            when (response.code) {
                HTTP_NOT_MODIFIED -> Triple(HTTP_NOT_MODIFIED, null, null)
                HttpURLConnection.HTTP_OK -> Triple(
                    HttpURLConnection.HTTP_OK,
                    response.header("ETag"),
                    readLimited(response.body, MAX_CATALOG_BYTES.toLong(), "catálogo"),
                )
                HttpURLConnection.HTTP_NOT_FOUND -> {
                    val parsed = parseGithubLatestDownloadUrl(catalogUrl)
                    if (!bearerToken.isNullOrBlank() && parsed != null) {
                        val assets = fetchGithubReleaseAssets(parsed.first, parsed.second, bearerToken)
                        resolvedAssets = assets
                        val assetUrl = requireHttps(
                            assets[parsed.third]
                                ?: throw IOException("Asset ${parsed.third} não encontrado na release mais recente"),
                        )
                        transport.execute(
                            CdkHttpRequest(assetUrl, buildHeaders(assetUrl, bearerToken, accept = "application/octet-stream")),
                        ).use { assetResp ->
                            if (assetResp.code != HttpURLConnection.HTTP_OK) {
                                throw IOException("Falha ao baixar o catálogo via API: HTTP ${assetResp.code}")
                            }
                            Triple(
                                HttpURLConnection.HTTP_OK,
                                assetResp.header("ETag"),
                                readLimited(assetResp.body, MAX_CATALOG_BYTES.toLong(), "catálogo"),
                            )
                        }
                    } else {
                        throw IOException("Falha ao baixar o catálogo: HTTP ${response.code}")
                    }
                }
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

        val sigParsed = parseGithubLatestDownloadUrl(signatureUrl)
        val directSigUrl = requireHttps(
            if (resolvedAssets != null && sigParsed != null) {
                resolvedAssets!![sigParsed.third] ?: signatureUrl
            } else {
                signatureUrl
            },
        )
        val sigBytes = transport.execute(
            CdkHttpRequest(directSigUrl, buildHeaders(directSigUrl, bearerToken, accept = "application/octet-stream")),
        ).use { response ->
            if (response.code == HttpURLConnection.HTTP_NOT_FOUND && !bearerToken.isNullOrBlank() && sigParsed != null) {
                val assets = resolvedAssets ?: fetchGithubReleaseAssets(sigParsed.first, sigParsed.second, bearerToken)
                val assetUrl = requireHttps(
                    assets[sigParsed.third]
                        ?: throw IOException("Asset ${sigParsed.third} não encontrado na release mais recente"),
                )
                transport.execute(
                    CdkHttpRequest(assetUrl, buildHeaders(assetUrl, bearerToken, accept = "application/octet-stream")),
                ).use { assetResp ->
                    if (assetResp.code != HttpURLConnection.HTTP_OK) {
                        throw IOException("Falha ao baixar a assinatura via API: HTTP ${assetResp.code}")
                    }
                    readLimited(assetResp.body, MAX_SIGNATURE_BYTES, "assinatura do catálogo")
                }
            } else {
                if (response.code != HttpURLConnection.HTTP_OK) {
                    throw IOException("Falha ao baixar a assinatura do catálogo: HTTP ${response.code}")
                }
                readLimited(response.body, MAX_SIGNATURE_BYTES, "assinatura do catálogo")
            }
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
            val checkedDownloadUrl = requireHttps(entry.downloadUrl)
            transport.execute(
                CdkHttpRequest(checkedDownloadUrl, buildHeaders(checkedDownloadUrl, bearerToken, accept = "application/octet-stream")),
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
                        CdkHttpRequest(assetUrl, buildHeaders(assetUrl, bearerToken, accept = "application/octet-stream")),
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
            CdkHttpRequest(apiUrl, buildHeaders(apiUrl, bearerToken, accept = "application/vnd.github+json")),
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
            if (isTrustedAuthDestination(targetUrl, listOf(catalogUrl, signatureUrl))) {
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
        const val DEFAULT_CATALOG_URL = "https://github.com/rorati/celldroidkit-modules/releases/latest/download/catalog.json"
        const val DEFAULT_SIGNATURE_URL = "https://github.com/rorati/celldroidkit-modules/releases/latest/download/catalog.sig"
        const val CACHE_DIR_NAME = "cdk_catalog"
        const val MAX_MODULE_BYTES: Long = 16L * 1024 * 1024
        const val HTTP_NOT_MODIFIED = 304
        private const val MAX_SIGNATURE_BYTES: Long = SIG_BLOB_SIZE.toLong() * 16
        private const val USER_AGENT = "CellDroidKit"
        private val GITHUB_LATEST_ASSET_REGEX = Regex(
            """^https://github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/releases/latest/download/([^/?#]+)$""",
            RegexOption.IGNORE_CASE,
        )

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
                (targetHost.equals("github.com", ignoreCase = true) ||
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
        val originalPort = GithubReleaseCatalogClient.effectivePort(url)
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
                if (!url.host.equals(originalHost, ignoreCase = true) ||
                    GithubReleaseCatalogClient.effectivePort(url) != originalPort
                ) {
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
