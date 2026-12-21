package dev.celldroid.downloads

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.coroutines.CancellationException

object DownloadsRegexCatalog {
    val CONTENT_ID_REGEX = Regex("^[A-Z0-9]{2}[0-9]{4}-[A-Z]{4}[0-9]{5}_[0-9]{2}-[A-Z0-9_]{16}$")
    val CONTENT_ID_FINDER_REGEX = Regex("([A-Z0-9]{2}[0-9]{4}-[A-Z]{4}[0-9]{5}_[0-9]{2}-[A-Z0-9_]{16})")
    val TITLE_ID_REGEX = Regex("^[A-Z]{4}[0-9]{5}$")
    val TITLE_ID_FINDER_REGEX = Regex("(?<![A-Z0-9])([A-Z]{4}[0-9]{5})(?![A-Z0-9])")
    val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")
    val SHA1_HEX_REGEX = Regex("^[0-9a-fA-F]{40}$")
    val CONTENT_RANGE_REGEX = Regex("^bytes\\s+([0-9]+)-([0-9]+)/([0-9]+|\\*)$")
    val FILENAME_DISPOSITION_REGEX = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";\\r\\n]+)")
    val IPV4_LITERAL_REGEX = Regex("^([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})$")
    val VERSION_TOKEN_REGEX = Regex("[0-9]+")
    val HEADER_COLLAPSE_REGEX = Regex("[\\s._-]+")
    val DIGITS_ONLY_REGEX = Regex("^[0-9]+$")
    val RAP_HEX_32_REGEX = Regex("^[0-9a-fA-F]{32}$")

    val allPatterns: List<Regex> = listOf(
        CONTENT_ID_REGEX,
        CONTENT_ID_FINDER_REGEX,
        TITLE_ID_REGEX,
        TITLE_ID_FINDER_REGEX,
        SHA256_HEX_REGEX,
        SHA1_HEX_REGEX,
        CONTENT_RANGE_REGEX,
        FILENAME_DISPOSITION_REGEX,
        IPV4_LITERAL_REGEX,
        VERSION_TOKEN_REGEX,
        HEADER_COLLAPSE_REGEX,
        DIGITS_ONLY_REGEX,
        RAP_HEX_32_REGEX,
    )
}

object SafeFileNames {
    private const val MAX_FILENAME_LENGTH = 128

    fun sanitize(rawName: String, fallbackBase: String = "package", defaultExt: String = ".pkg"): String {
        val candidate = rawName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBefore('?')
            .substringBefore('#')
            .trim()
        val decoded = runCatching {
            URLDecoder.decode(candidate, StandardCharsets.UTF_8.name())
        }.getOrDefault(candidate).trim()

        val cleaned = buildString(decoded.length) {
            for (ch in decoded) {
                when {
                    ch.isISOControl() -> Unit
                    ch in "/\\:*?\"<>|" -> append('_')
                    else -> append(ch)
                }
            }
        }.trim().trimStart('.').replace("..", "_")

        val nonEmpty = cleaned.ifBlank { fallbackBase }
        val withExt = if ('.' in nonEmpty && nonEmpty.substringAfterLast('.').length in 1..12) {
            nonEmpty
        } else {
            nonEmpty + defaultExt
        }
        if (withExt.length <= MAX_FILENAME_LENGTH) return withExt
        val ext = withExt.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        val baseLimit = (MAX_FILENAME_LENGTH - ext.length).coerceAtLeast(8)
        return withExt.substringBeforeLast('.').take(baseLimit) + ext
    }

    fun extractFromUrlAndHeaders(url: String, headers: Map<String, String>, fallbackTitle: String = "package"): String {
        val disposition = headers["content-disposition"].orEmpty()
        val headerMatch = DownloadsRegexCatalog.FILENAME_DISPOSITION_REGEX.find(disposition)
            ?.groupValues?.getOrNull(1)?.trim()
        if (!headerMatch.isNullOrBlank()) {
            return sanitize(headerMatch, fallbackBase = fallbackTitle)
        }
        val uriPath = runCatching { URI(url).path.orEmpty() }.getOrDefault("")
        val tail = uriPath.substringAfterLast('/').trim()
        return if (tail.isNotBlank()) {
            sanitize(tail, fallbackBase = fallbackTitle)
        } else {
            sanitize(fallbackTitle, fallbackBase = "package")
        }
    }
}

object AuthorizedContentPolicy {
    const val MAX_REDIRECT_HOPS: Int = 5

    private val FORBIDDEN_EXTENSIONS = setOf(
        "rap", "rif", "keys", "savekeys", "p12", "pk8", "jks", "keystore", "pfd",
    )
    private val FORBIDDEN_EXACT_NAMES = setOf(
        "act.dat", "idps.hex", "global.conf", "games.conf", "gamekeys.txt",
    )
    private val FORBIDDEN_QUERY_KEYS = setOf(
        "token", "access_token", "auth", "authorization", "password", "passwd", "pwd",
        "secret", "session", "sessionid", "cookie", "rap", "zrif", "rif", "klic",
        "klicensee", "idps", "act_dat", "account_id", "np_ticket",
    )
    private val FORBIDDEN_LICENSE_FIELDS = setOf(
        "rap", "rap_hex", "raphex", "rap_url", "rapurl", "rap_data", "rap_file",
        "download_rap_file", "download_rap", "rif_file", "download_rif_file",
        "zrif", "rif", "klic", "klicensee", "license_key", "licensekey",
        "drm_key", "drmkey", "act_dat", "idps", "password", "token", "bearer",
    )
    private val NEUTRAL_EMPTY_MARKERS = setOf(
        "", "none", "free", "not required", "not_required", "missing",
        "n/a", "na", "null", "false", "0", "-", "public", "open",
        "00000000000000000000000000000000",
    )
    private val FORBIDDEN_DISTRIBUTION_MARKERS = setOf(
        "unauthorized", "pirated", "cracked", "bypass", "account-locked", "drm-locked", "proprietary-locked",
    )

    fun evaluateDownloadUrl(
        rawUrl: String,
        allowVerifiedUpdateHttp: Boolean = false,
    ): UrlEvaluationResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.EMPTY)
        }
        if (trimmed.length > 4096) {
            return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.TOO_LONG)
        }
        if (trimmed.any { it.isISOControl() || it == ' ' }) {
            return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.CONTROL_OR_WHITESPACE)
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.MALFORMED_URI)
        if (!uri.isAbsolute) {
            return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.MALFORMED_URI)
        }
        if (uri.rawUserInfo != null || uri.userInfo != null) {
            return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.EMBEDDED_CREDENTIALS)
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
            ?: return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.MALFORMED_URI)
        val host = uri.host?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
            ?: return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.MALFORMED_URI)

        when (scheme) {
            "https" -> Unit
            "http" -> {
                if (!allowVerifiedUpdateHttp && !isLocalLanHost(host)) {
                    val suggested = "https://" + trimmed.substring("http://".length)
                    return UrlEvaluationResult(
                        allowed = false,
                        reason = UrlRejectReason.PUBLIC_HTTP_REJECTED,
                        suggestedHttpsUrl = suggested,
                    )
                }
            }
            else -> return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.UNSUPPORTED_SCHEME)
        }

        val pathName = uri.path.orEmpty().substringAfterLast('/').lowercase(Locale.ROOT)
        if (pathName in FORBIDDEN_EXACT_NAMES) {
            return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.FORBIDDEN_FILE_OR_EXTENSION)
        }
        val ext = pathName.substringAfterLast('.', "")
        if (ext in FORBIDDEN_EXTENSIONS) {
            return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.FORBIDDEN_FILE_OR_EXTENSION)
        }

        val rawQuery = uri.rawQuery.orEmpty()
        if (rawQuery.isNotEmpty()) {
            for (pair in rawQuery.split('&')) {
                val key = pair.substringBefore('=').trim().lowercase(Locale.ROOT)
                if (key in FORBIDDEN_QUERY_KEYS) {
                    return UrlEvaluationResult(allowed = false, reason = UrlRejectReason.FORBIDDEN_QUERY_PARAMETER)
                }
            }
        }
        return UrlEvaluationResult(allowed = true)
    }

    fun isAuthorizedDownloadUrl(rawUrl: String, allowVerifiedUpdateHttp: Boolean = false): Boolean =
        evaluateDownloadUrl(rawUrl, allowVerifiedUpdateHttp).allowed

    fun validateRedirect(
        currentUrl: String,
        locationHeader: String?,
        allowVerifiedUpdateHttp: Boolean = false,
        visitedUrls: Set<String> = emptySet(),
        hop: Int = 0,
    ): RedirectValidationResult {
        if (hop >= MAX_REDIRECT_HOPS) {
            return RedirectValidationResult(allowed = false, reason = UrlRejectReason.REDIRECT_LOOP)
        }
        val loc = locationHeader?.trim().orEmpty()
        if (loc.isEmpty() || loc.any { it.isISOControl() }) {
            return RedirectValidationResult(allowed = false, reason = UrlRejectReason.INVALID_REDIRECT)
        }
        val currentUri = runCatching { URI(currentUrl.trim()) }.getOrNull()
            ?: return RedirectValidationResult(allowed = false, reason = UrlRejectReason.INVALID_REDIRECT)
        val nextUri = runCatching { currentUri.resolve(loc) }.getOrNull()
            ?: return RedirectValidationResult(allowed = false, reason = UrlRejectReason.INVALID_REDIRECT)
        val nextUrl = nextUri.toString()

        if (nextUrl in visitedUrls || nextUrl == currentUrl.trim()) {
            return RedirectValidationResult(allowed = false, reason = UrlRejectReason.REDIRECT_LOOP)
        }

        val currentScheme = currentUri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val nextScheme = nextUri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (currentScheme == "https" && nextScheme == "http") {
            return RedirectValidationResult(allowed = false, reason = UrlRejectReason.INVALID_REDIRECT)
        }

        val currentHost = currentUri.host.orEmpty()
        val nextHost = nextUri.host.orEmpty()
        if (nextHost.isBlank()) {
            return RedirectValidationResult(allowed = false, reason = UrlRejectReason.INVALID_REDIRECT)
        }
        if (!isLocalLanHost(currentHost) && isLocalLanHost(nextHost)) {
            return RedirectValidationResult(allowed = false, reason = UrlRejectReason.SSRF_REDIRECT_BLOCKED)
        }

        val eval = evaluateDownloadUrl(nextUrl, allowVerifiedUpdateHttp = allowVerifiedUpdateHttp)
        if (!eval.allowed) {
            return RedirectValidationResult(allowed = false, reason = eval.reason ?: UrlRejectReason.INVALID_REDIRECT)
        }
        return RedirectValidationResult(allowed = true, resolvedUrl = nextUrl)
    }

    fun isLocalLanHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
        if (host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa")) return true
        if (':' in host) {
            return host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")
        }
        val match = DownloadsRegexCatalog.IPV4_LITERAL_REGEX.matchEntire(host) ?: return false
        val o1 = match.groupValues[1].toIntOrNull() ?: return false
        val o2 = match.groupValues[2].toIntOrNull() ?: return false
        val o3 = match.groupValues[3].toIntOrNull() ?: return false
        val o4 = match.groupValues[4].toIntOrNull() ?: return false
        if (o1 !in 0..255 || o2 !in 0..255 || o3 !in 0..255 || o4 !in 0..255) return false
        return when {
            o1 == 127 -> true
            o1 == 10 -> true
            o1 == 192 && o2 == 168 -> true
            o1 == 172 && o2 in 16..31 -> true
            o1 == 169 && o2 == 254 -> true
            else -> false
        }
    }

    fun hasForbiddenLicenseFields(fields: Map<String, String>): Boolean {
        for ((rawKey, rawValue) in fields) {
            val normKey = normalizePolicyKey(rawKey)
            val value = rawValue.trim()
            val lowerVal = value.lowercase(Locale.ROOT)
            if (normKey in FORBIDDEN_LICENSE_FIELDS) {
                if (lowerVal !in NEUTRAL_EMPTY_MARKERS) return true
            }
            if (normKey == "license" || normKey == "distribution" || normKey == "policy") {
                if (FORBIDDEN_DISTRIBUTION_MARKERS.any { it in lowerVal }) return true
            }
            if (lowerVal.endsWith(".rap") || lowerVal.endsWith(".rif")) return true
            if (lowerVal.contains("/download/rap") || lowerVal.contains("act.dat")) return true
        }
        return false
    }

    private fun normalizePolicyKey(raw: String): String =
        raw.trim().lowercase(Locale.ROOT)
            .let { DownloadsRegexCatalog.HEADER_COLLAPSE_REGEX.replace(it, "_") }
            .trim('_')

    fun parseExpectedHash(
        rawHash: String?,
        expectedSizeBytes: Long = -1L,
        algorithmHint: HashAlgorithm? = null,
    ): ExpectedVerification? {
        val cleaned = rawHash?.trim().orEmpty()
            .removePrefix("sha256:")
            .removePrefix("SHA256:")
            .removePrefix("sha-256:")
            .removePrefix("sha1:")
            .removePrefix("SHA1:")
            .removePrefix("sha-1:")
            .trim()
        if (cleaned.isEmpty()) return null
        return when {
            DownloadsRegexCatalog.SHA256_HEX_REGEX.matches(cleaned) -> ExpectedVerification(
                algorithm = HashAlgorithm.SHA256,
                hexDigest = cleaned.lowercase(Locale.ROOT),
                expectedSizeBytes = expectedSizeBytes,
            )
            DownloadsRegexCatalog.SHA1_HEX_REGEX.matches(cleaned) -> ExpectedVerification(
                algorithm = algorithmHint ?: HashAlgorithm.SHA1,
                hexDigest = cleaned.lowercase(Locale.ROOT),
                expectedSizeBytes = expectedSizeBytes,
            )
            else -> null
        }
    }

    fun isValidOptionalHashInput(rawHash: String): Boolean {
        val trimmed = rawHash.trim()
        return trimmed.isEmpty() || parseExpectedHash(trimmed) != null
    }

    fun sanitizeUrlForLog(rawUrl: String): String {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return "url"
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = uri.host.orEmpty()
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.path.orEmpty()
        return if (scheme.isNotEmpty() && host.isNotEmpty()) "$scheme://$host$port$path" else path.ifBlank { "url" }
    }
}

/** InputStream wrapper que conta bytes lidos e aplica o limite máximo configurado em streaming. */
internal class CountingBoundedInputStream(
    source: InputStream,
    private val maxBytes: Long,
) : FilterInputStream(source) {
    var bytesRead: Long = 0L
        private set

    override fun read(): Int {
        val b = super.read()
        if (b >= 0) {
            bytesRead++
            checkLimit()
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) {
            bytesRead += n
            checkLimit()
        }
        return n
    }

    private fun checkLimit() {
        if (maxBytes > 0L && bytesRead > maxBytes) {
            throw CatalogSizeLimitExceededException(maxBytes)
        }
    }
}

class CatalogSizeLimitExceededException(val maxBytes: Long) :
    IOException("Catalog exceeds configured limit of $maxBytes bytes")

/**
 * Parser em streaming O(1) para catálogos públicos (NPS TSV, PKGi CSV/TSV, CSV/TSV genérico,
 * JSON incremental objeto-a-objeto e listas de URLs), sem truncamento artificial e sem manter
 * o arquivo inteiro ou o conjunto completo de URLs na memória RAM.
 */
object StreamingCatalogParser {
    private const val PEEK_BUFFER_BYTES = 16 * 1024
    private const val PROGRESS_ROW_INTERVAL = 500

    private val HEADER_ALIASES: Map<String, String> = mapOf(
        // title_id
        "title_id" to "title_id", "titleid" to "title_id", "id" to "title_id",
        "code" to "title_id", "serial" to "title_id", "product_id" to "title_id",
        // content_id
        "content_id" to "content_id", "contentid" to "content_id", "cid" to "content_id",
        // title
        "name" to "title", "title" to "title", "display_name" to "title",
        "label" to "title", "original_name" to "title", "package_name" to "title",
        // region
        "region" to "region", "country" to "region", "territory" to "region", "reg" to "region",
        // url
        "pkg_direct_link" to "url", "pkg_url" to "url", "pkgurl" to "url",
        "download_url" to "url", "downloadurl" to "url", "url" to "url",
        "link" to "url", "href" to "url", "file_url" to "url", "direct_link" to "url",
        // filename
        "filename" to "filename", "file_name" to "filename", "file" to "filename",
        // size
        "file_size" to "size", "filesize" to "size", "size_bytes" to "size",
        "sizebytes" to "size", "size" to "size", "bytes" to "size", "pkg_size" to "size",
        // sha256 / sha1 / hash
        "sha256" to "sha256", "sha_256" to "sha256", "sha256_hash" to "sha256", "checksum_sha256" to "sha256",
        "sha1" to "sha1", "sha_1" to "sha1", "sha1_hash" to "sha1", "checksum_sha1" to "sha1",
        "hash" to "hash", "checksum" to "hash", "digest" to "hash",
        // type
        "type" to "type", "category" to "type", "kind" to "type",
        "content_type" to "type", "pkg_type" to "type", "categoria" to "type",
        // version
        "version" to "version", "ver" to "version", "app_ver" to "version",
        "app_version" to "version", "pkg_ver" to "version",
        // origin / license
        "origin" to "origin", "source" to "origin", "publisher" to "origin", "author" to "origin",
        "license" to "license", "distribution" to "license", "policy" to "license",
        // rap / restricted license columns
        "rap" to "rap", "rap_hex" to "rap", "raphex" to "rap", "rap_url" to "rap",
        "rap_file" to "rap_file", "download_rap_file" to "rap_file", "download_rap" to "rap_file",
        "zrif" to "zrif", "rif" to "rif", "rif_file" to "rif_file",
        "klic" to "klic", "klicensee" to "klic", "act_dat" to "act_dat",
        // date / flags / description (known neutral catalog columns)
        "last_modification_date" to "last_modified", "date" to "last_modified",
        "flags" to "flags", "description" to "description",
    )

    private val KNOWN_CATALOG_COLUMNS = HEADER_ALIASES.values.toSet()

    private val JSON_ARRAY_KEYS = setOf("items", "packages", "entries", "downloads", "catalog", "data")
    private val JSON_ORIGIN_KEYS = setOf("name", "title", "origin", "source")

    fun parseStream(
        input: InputStream,
        originLabel: String,
        sourceId: String = "",
        totalBytesHint: Long = -1L,
        config: CatalogImportConfig = CatalogImportConfig(),
        isCancelled: () -> Boolean = { false },
        onProgress: (CatalogImportProgress) -> Unit = {},
        onBatch: (List<AuthorizedCatalogItem>) -> Int, // returns duplicate count detected in batch
    ): CatalogImportReport {
        val startMs = System.currentTimeMillis()
        val batchSize = config.batchSize.coerceIn(50, 10_000)
        val counting = CountingBoundedInputStream(BufferedInputStream(input, 32 * 1024), config.maxFileBytes)
        val buffered = BufferedInputStream(counting, PEEK_BUFFER_BYTES * 2)

        val stats = ImportAccumulator(
            originLabel = originLabel,
            sourceId = sourceId,
            totalBytesHint = totalBytesHint,
            maxSampleErrors = config.maxSampleErrors,
            startMs = startMs,
            counting = counting,
            onProgress = onProgress,
        )

        return try {
            // Detecta e consome UTF-8 BOM (0xEF 0xBB 0xBF) se presente
            buffered.mark(4)
            val bom = ByteArray(3)
            val bomRead = buffered.read(bom)
            val hasBom = bomRead == 3 &&
                bom[0] == 0xEF.toByte() && bom[1] == 0xBB.toByte() && bom[2] == 0xBF.toByte()
            if (!hasBom) {
                buffered.reset()
            }

            // Espia prefixo para detectar formato sem carregar o arquivo inteiro
            buffered.mark(PEEK_BUFFER_BYTES)
            val peekBuf = ByteArray(PEEK_BUFFER_BYTES)
            val peekLen = readUpTo(buffered, peekBuf)
            buffered.reset()

            if (peekLen <= 0) {
                return stats.finish(CatalogImportErrorCode.EMPTY_FILE)
            }

            val peekText = String(peekBuf, 0, peekLen, StandardCharsets.UTF_8).trimStart('\uFEFF')
            if (peekText.isBlank()) {
                return stats.finish(CatalogImportErrorCode.EMPTY_FILE)
            }

            val reader = BufferedReader(InputStreamReader(buffered, StandardCharsets.UTF_8), 32 * 1024)
            val batch = ArrayList<AuthorizedCatalogItem>(batchSize)
            val inferredCategory = inferCategoryFromOrigin(originLabel)

            val firstNonSpaceChar = peekText.firstOrNull { !it.isWhitespace() }
            when {
                firstNonSpaceChar == '[' || firstNonSpaceChar == '{' -> {
                    stats.format = CatalogFormat.JSON
                    parseJsonStream(reader, stats, batch, batchSize, inferredCategory, isCancelled, onBatch)
                }
                looksLikeDelimited(peekText) -> {
                    parseDelimitedStream(reader, stats, batch, batchSize, inferredCategory, isCancelled, onBatch)
                }
                else -> {
                    stats.format = CatalogFormat.URL_LIST
                    parseUrlListStream(reader, stats, batch, batchSize, inferredCategory, isCancelled, onBatch)
                }
            }

            if (isCancelled() || stats.cancelled) {
                stats.cancelled = true
                return stats.finish(CatalogImportErrorCode.CANCELLED)
            }

            if (batch.isNotEmpty()) {
                if (isCancelled() || stats.cancelled) {
                    stats.cancelled = true
                    return stats.finish(CatalogImportErrorCode.CANCELLED)
                }
                val dups = onBatch(batch)
                stats.recordBatchFlush(batch.size, dups)
                batch.clear()
                if (isCancelled() || stats.cancelled) {
                    stats.cancelled = true
                    return stats.finish(CatalogImportErrorCode.CANCELLED)
                }
            }

            val finalCode = when {
                stats.errorCode != CatalogImportErrorCode.NONE -> stats.errorCode
                stats.accepted > 0 -> CatalogImportErrorCode.NONE
                stats.totalRead == 0 -> CatalogImportErrorCode.EMPTY_FILE
                stats.publicHttpRejected > 0 && stats.publicHttpRejected == stats.rejected ->
                    CatalogImportErrorCode.ALL_PUBLIC_HTTP_REJECTED
                stats.forbiddenLicenseRejected > 0 && stats.forbiddenLicenseRejected == stats.rejected ->
                    CatalogImportErrorCode.ALL_FORBIDDEN_LICENSE
                else -> CatalogImportErrorCode.NO_VALID_RECORDS
            }
            stats.finish(finalCode)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CatalogSizeLimitExceededException) {
            stats.addDiagnostic("size_limit:${e.maxBytes}")
            stats.finish(CatalogImportErrorCode.FILE_TOO_LARGE, detail = e.maxBytes.toString())
        } catch (e: IOException) {
            stats.addDiagnostic("io:${e.message ?: "error"}")
            stats.finish(CatalogImportErrorCode.CONNECTION_ERROR, detail = e.message)
        } catch (e: SecurityException) {
            stats.addDiagnostic("perm:${e.message ?: "denied"}")
            stats.finish(CatalogImportErrorCode.PERMISSION_DENIED, detail = e.message)
        }
    }

    // ------------------------------------------------------------------
    // Streaming JSON Reader (O(1) RAM — objeto por objeto)
    // ------------------------------------------------------------------

    private fun parseJsonStream(
        reader: BufferedReader,
        stats: ImportAccumulator,
        batch: MutableList<AuthorizedCatalogItem>,
        batchSize: Int,
        inferredCategory: CatalogContentType?,
        isCancelled: () -> Boolean,
        onBatch: (List<AuthorizedCatalogItem>) -> Int,
    ) {
        val jr = StreamingJsonCharReader(reader)
        val first = jr.nextNonWhitespace()
        if (first < 0) return

        when (first.toChar()) {
            '[' -> readJsonItemArray(jr, stats, batch, batchSize, inferredCategory, isCancelled, onBatch)
            '{' -> {
                var foundArray = false
                var ch = jr.nextNonWhitespace()
                while (ch >= 0 && ch.toChar() != '}') {
                    if (isCancelled()) {
                        stats.cancelled = true
                        return
                    }
                    if (ch.toChar() == ',') {
                        ch = jr.nextNonWhitespace()
                        continue
                    }
                    if (ch.toChar() != '"') {
                        stats.errorCode = CatalogImportErrorCode.NO_VALID_RECORDS
                        stats.addDiagnostic("json:expected_key")
                        return
                    }
                    val key = jr.readQuotedString() ?: run {
                        stats.errorCode = CatalogImportErrorCode.NO_VALID_RECORDS
                        return
                    }
                    val colon = jr.nextNonWhitespace()
                    if (colon < 0 || colon.toChar() != ':') {
                        stats.errorCode = CatalogImportErrorCode.NO_VALID_RECORDS
                        return
                    }
                    val normKey = normalizeHeaderName(key)
                    val valStart = jr.nextNonWhitespace()
                    if (valStart < 0) return
                    val vc = valStart.toChar()
                    if (normKey in JSON_ORIGIN_KEYS && vc == '"') {
                        val origin = jr.readQuotedString()?.trim()
                        if (!origin.isNullOrEmpty()) stats.originLabel = origin
                    } else if (!foundArray && normKey in JSON_ARRAY_KEYS && vc == '[') {
                        foundArray = true
                        readJsonItemArray(jr, stats, batch, batchSize, inferredCategory, isCancelled, onBatch)
                    } else {
                        jr.skipValueStartingWith(valStart)
                    }
                    ch = jr.nextNonWhitespace()
                }
                if (!foundArray && stats.totalRead == 0) {
                    stats.errorCode = CatalogImportErrorCode.NO_VALID_RECORDS
                    stats.addDiagnostic("json:missing_items_array")
                }
            }
            else -> {
                stats.errorCode = CatalogImportErrorCode.NO_VALID_RECORDS
                stats.addDiagnostic("json:unsupported_root")
            }
        }
    }

    private fun readJsonItemArray(
        jr: StreamingJsonCharReader,
        stats: ImportAccumulator,
        batch: MutableList<AuthorizedCatalogItem>,
        batchSize: Int,
        inferredCategory: CatalogContentType?,
        isCancelled: () -> Boolean,
        onBatch: (List<AuthorizedCatalogItem>) -> Int,
    ) {
        var idx = 0
        var ch = jr.nextNonWhitespace()
        while (ch >= 0 && ch.toChar() != ']') {
            if (isCancelled()) {
                stats.cancelled = true
                return
            }
            val c = ch.toChar()
            if (c == ',') {
                ch = jr.nextNonWhitespace()
                continue
            }
            if (c == '{') {
                val flat = jr.readFlatObject()
                if (flat == null) {
                    stats.totalRead++
                    stats.malformedRowRejected++
                    stats.addDiagnostic("row#${idx + 1}:malformed_json_object")
                    return
                }
                processRowMap(flat, idx, inferredCategory, stats, batch, batchSize, onBatch)
            } else {
                stats.totalRead++
                stats.malformedRowRejected++
                stats.addDiagnostic("row#${idx + 1}:expected_json_object")
                jr.skipValueStartingWith(ch)
            }
            idx++
            if (idx % PROGRESS_ROW_INTERVAL == 0) stats.emitProgress()
            ch = jr.nextNonWhitespace()
        }
    }

    private class StreamingJsonCharReader(private val reader: BufferedReader) {
        private var pushback: Int = -2 // -2 = empty

        fun readChar(): Int {
            if (pushback != -2) {
                val c = pushback
                pushback = -2
                return c
            }
            return reader.read()
        }

        fun unread(ch: Int) {
            pushback = ch
        }

        fun nextNonWhitespace(): Int {
            while (true) {
                val c = readChar()
                if (c < 0) return -1
                if (!c.toChar().isWhitespace()) return c
            }
        }

        /** Called immediately after consuming the opening quote `"` */
        fun readQuotedString(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = readChar()
                if (c < 0) return null
                when (val ch = c.toChar()) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        val esc = readChar()
                        if (esc < 0) return null
                        when (val ec = esc.toChar()) {
                            '"', '\\', '/' -> sb.append(ec)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = CharArray(4)
                                for (i in 0 until 4) {
                                    val hc = readChar()
                                    if (hc < 0) return null
                                    hex[i] = hc.toChar()
                                }
                                val code = String(hex).toIntOrNull(16)
                                if (code != null) sb.append(code.toChar())
                            }
                            else -> sb.append(ec)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
        }

        /** Called immediately after consuming the opening `{` */
        fun readFlatObject(): LinkedHashMap<String, String>? {
            val map = LinkedHashMap<String, String>()
            var ch = nextNonWhitespace()
            while (ch >= 0 && ch.toChar() != '}') {
                if (ch.toChar() == ',') {
                    ch = nextNonWhitespace()
                    continue
                }
                if (ch.toChar() != '"') return null
                val rawKey = readQuotedString() ?: return null
                val colon = nextNonWhitespace()
                if (colon < 0 || colon.toChar() != ':') return null
                val valStart = nextNonWhitespace()
                if (valStart < 0) return null
                when (val vc = valStart.toChar()) {
                    '"' -> {
                        val strVal = readQuotedString() ?: return null
                        map[rawKey] = strVal
                    }
                    '{', '[' -> {
                        skipValueStartingWith(valStart)
                    }
                    else -> {
                        val prim = readPrimitiveToken(valStart)
                        if (prim != "null") map[rawKey] = prim
                    }
                }
                ch = nextNonWhitespace()
            }
            return if (ch >= 0) map else null
        }

        private fun readPrimitiveToken(firstChar: Int): String {
            val sb = StringBuilder()
            sb.append(firstChar.toChar())
            while (true) {
                val c = readChar()
                if (c < 0) break
                val ch = c.toChar()
                if (ch == ',' || ch == '}' || ch == ']' || ch.isWhitespace()) {
                    unread(c)
                    break
                }
                sb.append(ch)
            }
            return sb.toString().trim()
        }

        fun skipValueStartingWith(firstChar: Int) {
            when (firstChar.toChar()) {
                '"' -> readQuotedString()
                '{' -> {
                    var depth = 1
                    while (depth > 0) {
                        val c = readChar()
                        if (c < 0) return
                        when (c.toChar()) {
                            '"' -> readQuotedString()
                            '{' -> depth++
                            '}' -> depth--
                        }
                    }
                }
                '[' -> {
                    var depth = 1
                    while (depth > 0) {
                        val c = readChar()
                        if (c < 0) return
                        when (c.toChar()) {
                            '"' -> readQuotedString()
                            '[' -> depth++
                            ']' -> depth--
                        }
                    }
                }
                else -> readPrimitiveToken(firstChar)
            }
        }
    }

    // ------------------------------------------------------------------
    // Streaming Delimited Parser (NPS TSV / PKGi CSV & TSV / Generic)
    // ------------------------------------------------------------------

    private fun parseDelimitedStream(
        reader: BufferedReader,
        stats: ImportAccumulator,
        batch: MutableList<AuthorizedCatalogItem>,
        batchSize: Int,
        inferredCategory: CatalogContentType?,
        isCancelled: () -> Boolean,
        onBatch: (List<AuthorizedCatalogItem>) -> Int,
    ) {
        val firstLine = nextNonBlankNonCommentLine(reader) ?: return
        val delimiter = when {
            '\t' in firstLine -> '\t'
            firstLine.count { it == ';' } > firstLine.count { it == ',' } -> ';'
            else -> ','
        }

        val firstParsed = splitDelimitedLine(firstLine, delimiter)
        val firstCols = firstParsed.columns
        val firstLooksLikeData = rowLooksLikeData(firstCols)

        val headers: List<String>
        var pendingRows: MutableList<String> = ArrayList()
        val isHeadered: Boolean

        if (firstLooksLikeData) {
            isHeadered = false
            headers = positionalHeadersFor(firstCols, delimiter)
            stats.format = detectDelimitedFormat(delimiter, headers, firstCols, headered = false)
            pendingRows += firstLine
        } else {
            isHeadered = true
            val normalizedHeaders = firstCols.map(::normalizeHeaderName)
            val mappedHeaders = normalizedHeaders.map { HEADER_ALIASES[it] ?: it }
            val recognizedCount = mappedHeaders.count { it in KNOWN_CATALOG_COLUMNS }
            val hasUrlColumn = "url" in mappedHeaders

            if (!hasUrlColumn && recognizedCount == 0) {
                // Verifica as próximas linhas antes de falhar como cabeçalho não reconhecido
                var foundUrlInSample = false
                repeat(8) {
                    val sample = nextNonBlankNonCommentLine(reader) ?: return@repeat
                    pendingRows += sample
                    val sampleCols = splitDelimitedLine(sample, delimiter).columns
                    if (rowLooksLikeData(sampleCols)) {
                        foundUrlInSample = true
                    }
                }
                if (!foundUrlInSample) {
                    stats.format = if (delimiter == '\t') CatalogFormat.DELIMITED_TSV else CatalogFormat.DELIMITED_CSV
                    stats.errorCode = CatalogImportErrorCode.UNRECOGNIZED_HEADER
                    stats.addDiagnostic("header:${firstCols.take(6).joinToString(",")}")
                    return
                }
            }
            headers = mappedHeaders
            stats.format = detectDelimitedFormat(delimiter, mappedHeaders, firstCols, headered = true)
        }

        var rowIndex = 0
        fun consumeLine(line: String) {
            val parsed = splitDelimitedLine(line, delimiter)
            if (parsed.unclosedQuote) {
                stats.totalRead++
                stats.malformedRowRejected++
                stats.addDiagnostic("row#${rowIndex + 1}:unclosed_quote")
                rowIndex++
                return
            }
            val cols = parsed.columns
            if (cols.all { it.isBlank() }) return
            val map = LinkedHashMap<String, String>(cols.size)
            for (i in cols.indices) {
                val rawKey = headers.getOrElse(i) { "col_$i" }
                val value = cols[i].trim()
                if (value.isNotEmpty() || !map.containsKey(rawKey)) {
                    map[rawKey] = value
                }
            }
            processRowMap(map, rowIndex, inferredCategory, stats, batch, batchSize, onBatch)
            rowIndex++
            if (rowIndex % PROGRESS_ROW_INTERVAL == 0) stats.emitProgress()
        }

        for (queued in pendingRows) {
            if (isCancelled()) {
                stats.cancelled = true
                return
            }
            consumeLine(queued)
        }
        pendingRows.clear()

        while (true) {
            if (isCancelled()) {
                stats.cancelled = true
                return
            }
            val line = nextNonBlankNonCommentLine(reader) ?: break
            consumeLine(line)
        }

        if (isHeadered && stats.totalRead == 0 && stats.errorCode == CatalogImportErrorCode.NONE) {
            stats.errorCode = CatalogImportErrorCode.EMPTY_FILE
        }
    }

    private fun parseUrlListStream(
        reader: BufferedReader,
        stats: ImportAccumulator,
        batch: MutableList<AuthorizedCatalogItem>,
        batchSize: Int,
        inferredCategory: CatalogContentType?,
        isCancelled: () -> Boolean,
        onBatch: (List<AuthorizedCatalogItem>) -> Int,
    ) {
        var idx = 0
        while (true) {
            if (isCancelled()) {
                stats.cancelled = true
                return
            }
            val line = nextNonBlankNonCommentLine(reader) ?: break
            if (line.startsWith("//")) continue
            val parts = line.split('|').map { it.trim() }
            val map = LinkedHashMap<String, String>(6)
            map["url"] = parts[0]
            if (parts.size >= 2 && parts[1].isNotEmpty()) map["title"] = parts[1]
            if (parts.size >= 3 && parts[2].isNotEmpty()) {
                val p2 = parts[2]
                if (AuthorizedContentPolicy.parseExpectedHash(p2) != null) {
                    map["hash"] = p2
                } else {
                    map["title_id"] = p2
                }
            }
            if (parts.size >= 4 && parts[3].isNotEmpty()) map["hash"] = parts[3]
            if (parts.size >= 5 && parts[4].isNotEmpty()) map["size"] = parts[4]
            processRowMap(map, idx, inferredCategory, stats, batch, batchSize, onBatch)
            idx++
            if (idx % PROGRESS_ROW_INTERVAL == 0) stats.emitProgress()
        }
    }

    private fun processRowMap(
        rawFields: Map<String, String>,
        index: Int,
        inferredCategory: CatalogContentType?,
        stats: ImportAccumulator,
        batch: MutableList<AuthorizedCatalogItem>,
        batchSize: Int,
        onBatch: (List<AuthorizedCatalogItem>) -> Int,
    ) {
        stats.totalRead++
        val outcome = buildCatalogItem(rawFields, index, stats.originLabel, stats.sourceId, inferredCategory)
        when (outcome) {
            is ItemBuildOutcome.Accepted -> {
                batch += outcome.item
                if (batch.size >= batchSize) {
                    val dups = onBatch(batch)
                    stats.recordBatchFlush(batch.size, dups)
                    batch.clear()
                }
            }
            is ItemBuildOutcome.Rejected -> {
                stats.recordRejection(outcome.kind, outcome.diagnostic)
            }
        }
    }

    private enum class RejectKind {
        FORBIDDEN_LICENSE,
        PUBLIC_HTTP,
        MISSING_OR_INVALID_URL,
        INVALID_HASH,
        MALFORMED_ROW,
    }

    private sealed class ItemBuildOutcome {
        data class Accepted(val item: AuthorizedCatalogItem) : ItemBuildOutcome()
        data class Rejected(val kind: RejectKind, val diagnostic: String) : ItemBuildOutcome()
    }

    private fun buildCatalogItem(
        fields: Map<String, String>,
        index: Int,
        defaultOrigin: String,
        sourceId: String,
        inferredCategory: CatalogContentType?,
    ): ItemBuildOutcome {
        if (AuthorizedContentPolicy.hasForbiddenLicenseFields(fields)) {
            return ItemBuildOutcome.Rejected(RejectKind.FORBIDDEN_LICENSE, "row#${index + 1}:license_blocked")
        }

        val urlRaw = firstNonBlankAliased(
            fields,
            "url", "pkg_direct_link", "pkg_url", "pkgurl", "download_url", "downloadurl",
            "link", "href", "file_url", "direct_link",
        ) ?: fields.values.firstOrNull {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }?.trim()

        if (urlRaw.isNullOrBlank() || urlRaw.equals("MISSING", ignoreCase = true) || urlRaw.equals("N/A", ignoreCase = true)) {
            return ItemBuildOutcome.Rejected(RejectKind.MISSING_OR_INVALID_URL, "row#${index + 1}:missing_url")
        }

        val urlEval = AuthorizedContentPolicy.evaluateDownloadUrl(urlRaw)
        if (!urlEval.allowed) {
            return when (urlEval.reason) {
                UrlRejectReason.PUBLIC_HTTP_REJECTED -> ItemBuildOutcome.Rejected(
                    RejectKind.PUBLIC_HTTP,
                    "row#${index + 1}:public_http:${AuthorizedContentPolicy.sanitizeUrlForLog(urlRaw)}",
                )
                UrlRejectReason.FORBIDDEN_FILE_OR_EXTENSION,
                UrlRejectReason.FORBIDDEN_QUERY_PARAMETER,
                UrlRejectReason.EMBEDDED_CREDENTIALS,
                -> ItemBuildOutcome.Rejected(
                    RejectKind.FORBIDDEN_LICENSE,
                    "row#${index + 1}:url_${urlEval.reason?.name?.lowercase(Locale.ROOT)}",
                )
                else -> ItemBuildOutcome.Rejected(
                    RejectKind.MISSING_OR_INVALID_URL,
                    "row#${index + 1}:invalid_url:${urlEval.reason?.name?.lowercase(Locale.ROOT)}",
                )
            }
        }

        val fileName = firstNonBlankAliased(fields, "filename", "file_name", "file")
            ?.let { SafeFileNames.sanitize(it) }
            ?: SafeFileNames.extractFromUrlAndHeaders(urlRaw, emptyMap())

        val rawContentId = firstNonBlankAliased(fields, "content_id", "contentid", "cid")
            ?.uppercase(Locale.ROOT)
            ?.takeIf { DownloadsRegexCatalog.CONTENT_ID_REGEX.matches(it) }
            ?: DownloadsRegexCatalog.CONTENT_ID_FINDER_REGEX.find(fileName.uppercase(Locale.ROOT))?.groupValues?.get(1)
            ?: DownloadsRegexCatalog.CONTENT_ID_FINDER_REGEX.find(urlRaw.uppercase(Locale.ROOT))?.groupValues?.get(1)
            ?: ""

        val rawTitleId = firstNonBlankAliased(fields, "title_id", "titleid", "id", "code", "serial", "product_id")
            ?.uppercase(Locale.ROOT)
            ?.replace("-", "")
            ?.replace("_", "")
            ?.takeIf { DownloadsRegexCatalog.TITLE_ID_REGEX.matches(it) }
            ?: rawContentId.takeIf { it.length == 36 }?.substring(7, 16)
            ?: DownloadsRegexCatalog.TITLE_ID_FINDER_REGEX.find(fileName.uppercase(Locale.ROOT))?.groupValues?.get(1)
            ?: ""

        val title = firstNonBlankAliased(fields, "title", "name", "display_name", "label", "original_name", "package_name")
            ?: humanizeFileName(fileName, rawTitleId)

        val sizeBytes = firstNonBlankAliased(
            fields,
            "size_bytes", "sizebytes", "file_size", "filesize", "size", "bytes", "pkg_size",
        )?.let(::parseByteSize) ?: -1L

        val sha256Raw = firstNonBlankAliased(fields, "sha256", "sha_256", "sha256_hash", "checksum_sha256")
        val sha1Raw = firstNonBlankAliased(fields, "sha1", "sha_1", "sha1_hash", "checksum_sha1")
        val genericHashRaw = firstNonBlankAliased(fields, "hash", "checksum", "digest")

        val sha256Ver = if (!sha256Raw.isNullOrBlank()) {
            AuthorizedContentPolicy.parseExpectedHash(sha256Raw, expectedSizeBytes = sizeBytes)
                ?: return ItemBuildOutcome.Rejected(RejectKind.INVALID_HASH, "row#${index + 1}:invalid_sha256")
        } else {
            null
        }
        val sha1Ver = if (!sha1Raw.isNullOrBlank()) {
            AuthorizedContentPolicy.parseExpectedHash(sha1Raw, expectedSizeBytes = sizeBytes, algorithmHint = HashAlgorithm.SHA1)
                ?: return ItemBuildOutcome.Rejected(RejectKind.INVALID_HASH, "row#${index + 1}:invalid_sha1")
        } else {
            null
        }
        val genericVer = if (sha256Ver == null && sha1Ver == null && !genericHashRaw.isNullOrBlank()) {
            AuthorizedContentPolicy.parseExpectedHash(genericHashRaw, expectedSizeBytes = sizeBytes)
        } else {
            null
        }

        val verification = when {
            sha256Ver != null && sha1Ver != null -> sha256Ver.copy(secondaryVerification = sha1Ver)
            sha256Ver != null -> sha256Ver
            sha1Ver != null -> sha1Ver
            else -> genericVer
        }

        val region = inferRegion(
            explicit = firstNonBlankAliased(fields, "region", "country", "territory", "reg"),
            titleId = rawTitleId,
            contentId = rawContentId,
        )
        val type = inferContentType(
            explicit = firstNonBlankAliased(fields, "type", "category", "kind", "content_type", "pkg_type", "categoria"),
            title = title,
            titleId = rawTitleId,
            fileName = fileName,
            fallbackCategory = inferredCategory,
        )
        val version = firstNonBlankAliased(fields, "version", "ver", "app_ver", "app_version", "pkg_ver")
            ?.let { VersionComparator.normalizeDisplay(it) ?: it }
            .orEmpty()
        val origin = firstNonBlankAliased(fields, "origin", "source", "publisher", "author") ?: defaultOrigin
        val distribution = firstNonBlankAliased(fields, "license", "distribution", "policy").orEmpty()

        val stableId = buildStableId(rawTitleId, urlRaw, sourceId)

        return ItemBuildOutcome.Accepted(
            AuthorizedCatalogItem(
                id = stableId,
                title = title,
                titleId = rawTitleId,
                contentId = rawContentId,
                region = region,
                type = type,
                version = version,
                sizeBytes = sizeBytes,
                url = urlRaw,
                fileName = fileName,
                origin = origin,
                distribution = distribution,
                verification = verification,
                sourceId = sourceId,
            ),
        )
    }

    internal fun buildStableId(titleId: String, url: String, sourceId: String): String {
        val h = fnv1a64(url)
        val prefix = titleId.ifEmpty { "ITEM" }
        val srcTag = if (sourceId.isNotEmpty()) "${(fnv1a64(sourceId) and 0xFFFFL).toString(16)}_" else ""
        return "${prefix}_$srcTag${java.lang.Long.toUnsignedString(h, 16)}"
    }

    internal fun fnv1a64(text: String): Long {
        var hash = -0x340d631b7bdddcdbL
        for (i in 0 until text.length) {
            hash = hash xor text[i].code.toLong()
            hash *= 0x100000001b3L
        }
        return hash
    }

    fun normalizeDedupKey(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (scheme.isEmpty() || host.isEmpty()) return trimmed
        val port = if (uri.port > 0 &&
            !((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80))
        ) {
            ":${uri.port}"
        } else {
            ""
        }
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "$scheme://$host$port$path$query"
    }

    fun inferRegion(explicit: String?, titleId: String, contentId: String): CatalogRegion {
        val norm = explicit?.trim()?.uppercase(Locale.ROOT).orEmpty()
        when (norm) {
            "US", "USA", "NA", "NTSC-U", "AMERICAS" -> return CatalogRegion.USA
            "EU", "EUR", "PAL", "EUROPE", "UK" -> return CatalogRegion.EUR
            "JP", "JPN", "NTSC-J", "JAPAN" -> return CatalogRegion.JPN
            "AS", "ASIA", "HK", "KR", "TW", "CN" -> return CatalogRegion.ASIA
            "ALL", "WORLD", "GLOBAL", "WW", "FREE", "REGION-FREE" -> return CatalogRegion.GLOBAL
        }
        if (contentId.length >= 2) {
            when (contentId[0]) {
                'U' -> return CatalogRegion.USA
                'E' -> return CatalogRegion.EUR
                'J' -> return CatalogRegion.JPN
                'H', 'K', 'A' -> return CatalogRegion.ASIA
            }
        }
        if (titleId.length >= 4) {
            if (titleId.startsWith("HB") || titleId.startsWith("PKGS") || titleId.startsWith("HOME")) {
                return CatalogRegion.GLOBAL
            }
            when (titleId[2]) {
                'U' -> return CatalogRegion.USA
                'E' -> return CatalogRegion.EUR
                'J' -> return CatalogRegion.JPN
                'A', 'H', 'K' -> return CatalogRegion.ASIA
            }
        }
        return if (norm.isEmpty()) CatalogRegion.GLOBAL else CatalogRegion.OTHER
    }

    fun inferCategoryFromOrigin(originLabel: String): CatalogContentType? {
        val lower = originLabel.lowercase(Locale.ROOT).substringAfterLast('/').substringAfterLast('\\')
        return when {
            "avatar" in lower -> CatalogContentType.AVATAR
            "theme" in lower || "tema" in lower -> CatalogContentType.THEME
            "dlc" in lower || "addon" in lower || "complemento" in lower -> CatalogContentType.DLC
            "demo" in lower || "trial" in lower -> CatalogContentType.DEMO
            "update" in lower || "patch" in lower -> CatalogContentType.UPDATE
            "homebrew" in lower -> CatalogContentType.HOMEBREW
            "game" in lower || "jogo" in lower || "juego" in lower -> CatalogContentType.GAME
            "app" in lower -> CatalogContentType.APP
            else -> null
        }
    }

    fun inferContentType(
        explicit: String?,
        title: String,
        titleId: String,
        fileName: String,
        fallbackCategory: CatalogContentType? = null,
    ): CatalogContentType {
        val norm = stripDiacritics(explicit?.trim()?.lowercase(Locale.ROOT).orEmpty())
            .let { DownloadsRegexCatalog.HEADER_COLLAPSE_REGEX.replace(it, "_") }
            .trim('_')
        when (norm) {
            "homebrew", "homebrews", "hb", "open_source", "community", "tool", "tools", "utility", "utilities" ->
                return CatalogContentType.HOMEBREW
            "update", "updates", "patch", "patches", "upd", "gd", "atualizacao", "atualizacoes", "actualizacion", "actualizaciones" ->
                return CatalogContentType.UPDATE
            "dlc", "dlcs", "addon", "addons", "add_on", "add_ons", "extra", "extras", "complemento", "complementos", "ac" ->
                return CatalogContentType.DLC
            "demo", "demos", "trial", "trials", "demonstration", "demonstrations" ->
                return CatalogContentType.DEMO
            "theme", "themes", "tema", "temas", "p3t", "wallpaper", "wallpapers", "wt" ->
                return CatalogContentType.THEME
            "avatar", "avatars", "avatares", "profile_avatar", "profile_avatars" ->
                return CatalogContentType.AVATAR
            "app", "apps", "application", "applications", "aplicativo", "aplicativos", "aplicacion", "aplicaciones", "media", "ap", "am", "av" ->
                return CatalogContentType.APP
            "game", "games", "jogo", "jogos", "juego", "juegos", "hg", "dg", "full_game", "full_games" ->
                return CatalogContentType.GAME
        }
        val combined = "$title $fileName".lowercase(Locale.ROOT)
        return when {
            titleId.startsWith("HB") || "homebrew" in combined -> CatalogContentType.HOMEBREW
            "avatar" in combined -> CatalogContentType.AVATAR
            "demo" in combined || "trial" in combined -> CatalogContentType.DEMO
            "theme" in combined || fileName.endsWith(".p3t", ignoreCase = true) -> CatalogContentType.THEME
            "update" in combined || "patch" in combined -> CatalogContentType.UPDATE
            "dlc" in combined || "addon" in combined -> CatalogContentType.DLC
            fallbackCategory != null -> fallbackCategory
            norm.isNotEmpty() -> CatalogContentType.OTHER
            else -> CatalogContentType.HOMEBREW
        }
    }

    private fun stripDiacritics(input: String): String {
        if (input.all { it.code < 128 }) return input
        val nfd = java.text.Normalizer.normalize(input, java.text.Normalizer.Form.NFD)
        val sb = StringBuilder(nfd.length)
        for (i in 0 until nfd.length) {
            val ch = nfd[i]
            if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun looksLikeDelimited(peekText: String): Boolean {
        val firstNonComment = peekText.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            ?: return false
        if (firstNonComment.startsWith("http://", ignoreCase = true) ||
            firstNonComment.startsWith("https://", ignoreCase = true)
        ) {
            return '\t' in firstNonComment
        }
        return '\t' in firstNonComment || ',' in firstNonComment || ';' in firstNonComment
    }

    private fun nextNonBlankNonCommentLine(reader: BufferedReader): String? {
        while (true) {
            val raw = reader.readLine() ?: return null
            val trimmed = raw.trimEnd('\r').trimStart('\uFEFF')
            val stripped = trimmed.trim()
            if (stripped.isEmpty() || stripped.startsWith("#")) continue
            return trimmed
        }
    }

    private fun rowLooksLikeData(cols: List<String>): Boolean {
        if (cols.any { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }) {
            return true
        }
        if (cols.size >= 6 && DownloadsRegexCatalog.CONTENT_ID_REGEX.matches(cols[0].trim().uppercase(Locale.ROOT))) {
            return true
        }
        if (cols.size >= 4 && DownloadsRegexCatalog.TITLE_ID_REGEX.matches(cols[0].trim().uppercase(Locale.ROOT)) &&
            cols[3].trim().equals("MISSING", ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    private fun detectDelimitedFormat(
        delimiter: Char,
        headers: List<String>,
        firstCols: List<String>,
        headered: Boolean,
    ): CatalogFormat {
        val isPkgi = (!headered && firstCols.size >= 8 &&
            DownloadsRegexCatalog.CONTENT_ID_REGEX.matches(firstCols[0].trim().uppercase(Locale.ROOT))) ||
            (headered && "content_id" in headers && "flags" in headers && "url" in headers)
        if (isPkgi) {
            return if (delimiter == '\t') CatalogFormat.PKGI_TSV else CatalogFormat.PKGI_CSV
        }
        val isNps = delimiter == '\t' && (
            (headered && "title_id" in headers && "url" in headers) ||
                (!headered && firstCols.size >= 4 && DownloadsRegexCatalog.TITLE_ID_REGEX.matches(firstCols[0].trim().uppercase(Locale.ROOT)))
            )
        if (isNps) return CatalogFormat.NPS_TSV
        return if (delimiter == '\t') CatalogFormat.DELIMITED_TSV else CatalogFormat.DELIMITED_CSV
    }

    private fun positionalHeadersFor(cols: List<String>, delimiter: Char): List<String> {
        // PKGi 8-column headerless: contentid,flags,name,description,rap,url,size,checksum
        if (cols.size >= 8 && DownloadsRegexCatalog.CONTENT_ID_REGEX.matches(cols[0].trim().uppercase(Locale.ROOT))) {
            val col5 = cols[5].trim()
            if (col5.startsWith("http://", true) || col5.startsWith("https://", true) || col5.equals("MISSING", true)) {
                return listOf("content_id", "flags", "title", "description", "rap", "url", "size", "hash")
            }
        }
        // NPS TSV headerless: inspect each column pattern for 4..11 columns
        if (delimiter == '\t' && cols.size in 4..12) {
            val assigned = Array(cols.size) { "col_$it" }
            val urlIdx = cols.indexOfFirst {
                val t = it.trim()
                t.startsWith("https://", true) || t.startsWith("http://", true) || t.equals("MISSING", true)
            }
            if (urlIdx >= 0) assigned[urlIdx] = "url"
            for (i in cols.indices) {
                if (assigned[i] != "col_$i") continue
                val t = cols[i].trim()
                val upper = t.uppercase(Locale.ROOT)
                when {
                    i == 0 && DownloadsRegexCatalog.TITLE_ID_REGEX.matches(upper) -> assigned[i] = "title_id"
                    i == 1 && upper in setOf("US", "USA", "EU", "EUR", "JP", "JPN", "AS", "ASIA", "HK", "KR", "TW", "CN", "ALL", "WW", "GLOBAL") ->
                        assigned[i] = "region"
                    DownloadsRegexCatalog.CONTENT_ID_REGEX.matches(upper) -> assigned[i] = "content_id"
                    DownloadsRegexCatalog.SHA256_HEX_REGEX.matches(t) -> assigned[i] = "sha256"
                    DownloadsRegexCatalog.SHA1_HEX_REGEX.matches(t) -> assigned[i] = "sha1"
                    t.endsWith(".rap", true) || t.endsWith(".rif", true) -> assigned[i] = "rap_file"
                    DownloadsRegexCatalog.DIGITS_ONLY_REGEX.matches(t) && t.length >= 3 && "size" !in assigned -> assigned[i] = "size"
                    urlIdx == 3 && i == 2 -> assigned[i] = "title"
                    urlIdx == 3 && i == 4 -> assigned[i] = "rap"
                    urlIdx == 3 && i == 7 -> assigned[i] = "rap_file"
                }
            }
            if ("title" !in assigned && urlIdx == 3 && cols.size >= 3) assigned[2] = "title"
            if ("title" !in assigned && cols.isNotEmpty() && assigned[0] == "col_0") assigned[0] = "title"
            return assigned.toList()
        }

        val urlIdx = cols.indexOfFirst {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }
        return cols.indices.map { idx ->
            when (idx) {
                urlIdx -> "url"
                0 -> "title"
                else -> "col_$idx"
            }
        }
    }

    private data class SplitLineResult(val columns: List<String>, val unclosedQuote: Boolean)

    private fun splitDelimitedLine(line: String, delimiter: Char): SplitLineResult {
        if (delimiter == '\t') return SplitLineResult(line.split('\t'), unclosedQuote = false)
        val out = ArrayList<String>(10)
        val sb = StringBuilder(64)
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == delimiter && !inQuotes -> {
                    out += sb.toString()
                    sb.setLength(0)
                }
                else -> sb.append(ch)
            }
            i++
        }
        out += sb.toString()
        return SplitLineResult(out, unclosedQuote = inQuotes)
    }

    private fun normalizeHeaderName(raw: String): String =
        raw.trim().lowercase(Locale.ROOT)
            .let { DownloadsRegexCatalog.HEADER_COLLAPSE_REGEX.replace(it, "_") }
            .trim('_')

    private fun firstNonBlankAliased(map: Map<String, String>, vararg keys: String): String? {
        for (key in keys) {
            val direct = map[key]?.trim()
            if (!direct.isNullOrEmpty()) return direct
        }
        for ((rawK, rawV) in map) {
            val normK = normalizeHeaderName(rawK)
            val alias = HEADER_ALIASES[normK] ?: normK
            if (alias in keys || normK in keys) {
                val trimmed = rawV.trim()
                if (trimmed.isNotEmpty()) return trimmed
            }
        }
        return null
    }

    private fun parseByteSize(raw: String): Long {
        val clean = raw.trim().uppercase(Locale.ROOT).replace(",", ".")
        clean.toLongOrNull()?.let { return if (it >= 0L) it else -1L }
        val unitFactor = when {
            clean.endsWith("GIB") || clean.endsWith("GB") -> 1024.0 * 1024.0 * 1024.0
            clean.endsWith("MIB") || clean.endsWith("MB") -> 1024.0 * 1024.0
            clean.endsWith("KIB") || clean.endsWith("KB") -> 1024.0
            clean.endsWith("B") -> 1.0
            else -> return -1L
        }
        val numeric = clean.takeWhile { it.isDigit() || it == '.' }.toDoubleOrNull() ?: return -1L
        return (numeric * unitFactor).toLong().takeIf { it >= 0L } ?: -1L
    }

    private fun humanizeFileName(fileName: String, titleId: String): String {
        val base = fileName.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
        return when {
            base.isNotBlank() -> base
            titleId.isNotBlank() -> titleId
            else -> fileName
        }
    }

    private fun readUpTo(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private class ImportAccumulator(
        var originLabel: String,
        val sourceId: String,
        val totalBytesHint: Long,
        val maxSampleErrors: Int,
        val startMs: Long,
        val counting: CountingBoundedInputStream,
        val onProgress: (CatalogImportProgress) -> Unit,
    ) {
        var format: CatalogFormat = CatalogFormat.UNKNOWN
        var totalRead: Int = 0
        var accepted: Int = 0
        var rejected: Int = 0
        var duplicates: Int = 0
        var missingOrInvalidUrlRejected: Int = 0
        var publicHttpRejected: Int = 0
        var forbiddenLicenseRejected: Int = 0
        var invalidHashRejected: Int = 0
        var malformedRowRejected: Int = 0
        var cancelled: Boolean = false
        var errorCode: CatalogImportErrorCode = CatalogImportErrorCode.NONE
        private val diagnostics = ArrayList<String>(maxSampleErrors)

        fun recordRejection(kind: RejectKind, diagnostic: String) {
            rejected++
            when (kind) {
                RejectKind.FORBIDDEN_LICENSE -> forbiddenLicenseRejected++
                RejectKind.PUBLIC_HTTP -> publicHttpRejected++
                RejectKind.MISSING_OR_INVALID_URL -> missingOrInvalidUrlRejected++
                RejectKind.INVALID_HASH -> invalidHashRejected++
                RejectKind.MALFORMED_ROW -> malformedRowRejected++
            }
            addDiagnostic(diagnostic)
        }

        fun recordBatchFlush(batchSize: Int, batchDuplicates: Int) {
            duplicates += batchDuplicates
            accepted += (batchSize - batchDuplicates).coerceAtLeast(0)
            emitProgress()
        }

        fun addDiagnostic(entry: String) {
            if (diagnostics.size < maxSampleErrors) {
                diagnostics += entry.take(180)
            }
        }

        fun emitProgress() {
            onProgress(
                CatalogImportProgress(
                    bytesRead = counting.bytesRead,
                    totalBytes = totalBytesHint,
                    processed = totalRead,
                    accepted = accepted,
                    rejected = rejected,
                    duplicates = duplicates,
                    format = format,
                ),
            )
        }

        fun finish(code: CatalogImportErrorCode, detail: String? = null): CatalogImportReport {
            emitProgress()
            val duration = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            return CatalogImportReport(
                originLabel = originLabel,
                sourceId = sourceId,
                format = format,
                totalRead = totalRead,
                accepted = accepted,
                rejected = rejected,
                duplicates = duplicates,
                missingOrInvalidUrlRejected = missingOrInvalidUrlRejected,
                publicHttpRejectedCount = publicHttpRejected,
                forbiddenLicenseRejected = forbiddenLicenseRejected,
                invalidHashRejected = invalidHashRejected,
                malformedRowRejected = malformedRowRejected,
                bytesRead = counting.bytesRead,
                durationMs = duration,
                cancelled = cancelled,
                errorCode = code,
                errorDetail = detail,
                sampleDiagnostics = diagnostics.toList(),
            )
        }
    }
}

object AuthorizedCatalogParser {
    const val DEFAULT_MAX_CATALOG_BYTES: Long = CatalogImportConfig.DEFAULT_MAX_CATALOG_BYTES
    const val MAX_CATALOG_BYTES: Long = CatalogImportConfig.DEFAULT_MAX_CATALOG_BYTES

    fun parse(
        rawContent: String,
        originLabel: String,
        config: CatalogImportConfig = CatalogImportConfig(),
    ): CatalogParseReport {
        val bytes = rawContent.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size.toLong() > config.maxFileBytes) {
            throw IllegalArgumentException("Catalog exceeds maximum allowed size")
        }
        val items = ArrayList<AuthorizedCatalogItem>()
        val seenKeys = HashSet<String>()
        val report = StreamingCatalogParser.parseStream(
            input = ByteArrayInputStream(bytes),
            originLabel = originLabel,
            totalBytesHint = bytes.size.toLong(),
            config = config,
        ) { batch ->
            var dups = 0
            for (item in batch) {
                val key = StreamingCatalogParser.normalizeDedupKey(item.url)
                if (seenKeys.add(key)) {
                    items += item
                } else {
                    dups++
                }
            }
            dups
        }
        if (report.errorCode == CatalogImportErrorCode.FILE_TOO_LARGE) {
            throw IllegalArgumentException("Catalog exceeds maximum allowed size")
        }
        return CatalogParseReport(
            items = items,
            rejectedCount = report.rejected,
            originLabel = report.originLabel,
            format = report.format,
            duplicateCount = report.duplicates,
            publicHttpRejectedCount = report.publicHttpRejectedCount,
            forbiddenLicenseRejected = report.forbiddenLicenseRejected,
            missingOrInvalidUrlRejected = report.missingOrInvalidUrlRejected,
            invalidHashRejected = report.invalidHashRejected,
            malformedRowRejected = report.malformedRowRejected,
            errorCode = report.errorCode,
            sampleDiagnostics = report.sampleDiagnostics,
        )
    }

    fun inferRegion(explicit: String?, titleId: String, contentId: String): CatalogRegion =
        StreamingCatalogParser.inferRegion(explicit, titleId, contentId)

    fun inferContentType(explicit: String?, title: String, titleId: String, fileName: String): CatalogContentType =
        StreamingCatalogParser.inferContentType(explicit, title, titleId, fileName)
}
