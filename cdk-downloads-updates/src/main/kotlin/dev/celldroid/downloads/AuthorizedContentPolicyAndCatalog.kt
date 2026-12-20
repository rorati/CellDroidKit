package dev.celldroid.downloads

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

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
        "rap", "rap_hex", "raphex", "rap_url", "rapurl", "rap_data",
        "zrif", "rif", "klic", "klicensee", "license_key", "licensekey",
        "drm_key", "drmkey", "act_dat", "idps", "password", "token", "bearer",
    )
    private val NEUTRAL_EMPTY_MARKERS = setOf(
        "", "none", "free", "not required", "not_required", "missing",
        "n/a", "na", "null", "false", "0", "-", "public", "open",
    )
    private val FORBIDDEN_DISTRIBUTION_MARKERS = setOf(
        "unauthorized", "pirated", "cracked", "bypass", "account-locked", "drm-locked", "proprietary-locked",
    )

    fun isAuthorizedDownloadUrl(rawUrl: String, allowVerifiedUpdateHttp: Boolean = false): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096) return false
        if (trimmed.any { it.isISOControl() || it == ' ' }) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.isAbsolute || uri.rawUserInfo != null || uri.userInfo != null) return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        val host = uri.host?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return false

        val schemeAllowed = when (scheme) {
            "https" -> true
            "http" -> allowVerifiedUpdateHttp || isLocalLanHost(host)
            else -> false
        }
        if (!schemeAllowed) return false

        val pathName = uri.path.orEmpty().substringAfterLast('/').lowercase(Locale.ROOT)
        if (pathName in FORBIDDEN_EXACT_NAMES) return false
        val ext = pathName.substringAfterLast('.', "")
        if (ext in FORBIDDEN_EXTENSIONS) return false

        val rawQuery = uri.rawQuery.orEmpty()
        if (rawQuery.isNotEmpty()) {
            for (pair in rawQuery.split('&')) {
                val key = pair.substringBefore('=').trim().lowercase(Locale.ROOT)
                if (key in FORBIDDEN_QUERY_KEYS) return false
            }
        }
        return true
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
            val normKey = rawKey.trim().lowercase(Locale.ROOT).replace(' ', '_').replace('-', '_')
            val value = rawValue.trim()
            val lowerVal = value.lowercase(Locale.ROOT)
            if (normKey in FORBIDDEN_LICENSE_FIELDS) {
                if (lowerVal !in NEUTRAL_EMPTY_MARKERS) return true
            }
            if (normKey == "license" || normKey == "distribution" || normKey == "policy") {
                if (FORBIDDEN_DISTRIBUTION_MARKERS.any { it in lowerVal }) return true
            }
            if (lowerVal.endsWith(".rap") || lowerVal.endsWith(".rif")) return true
        }
        return false
    }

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

object AuthorizedCatalogParser {
    const val MAX_CATALOG_BYTES: Int = 4 * 1024 * 1024
    const val MAX_CATALOG_ITEMS: Int = 5_000

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parse(rawContent: String, originLabel: String): CatalogParseReport {
        val trimmed = rawContent.trimStart('\uFEFF').trim()
        if (trimmed.isEmpty()) return CatalogParseReport(emptyList(), 0, originLabel)
        require(trimmed.toByteArray(StandardCharsets.UTF_8).size <= MAX_CATALOG_BYTES) {
            "Catalog exceeds maximum allowed size"
        }

        return when {
            trimmed.startsWith("[") || trimmed.startsWith("{") -> parseJson(trimmed, originLabel)
            looksLikeDelimitedTable(trimmed) -> parseDelimited(trimmed, originLabel)
            else -> parseUrlList(trimmed, originLabel)
        }
    }

    private fun parseJson(content: String, originLabel: String): CatalogParseReport {
        val element = lenientJson.parseToJsonElement(content)
        var resolvedOrigin = originLabel
        val entries: JsonArray = when (element) {
            is JsonArray -> element
            is JsonObject -> {
                resolvedOrigin = element.stringField("name", "title", "origin", "source")
                    ?.takeIf { it.isNotBlank() } ?: originLabel
                val listEl = listOf("items", "packages", "entries", "downloads", "catalog")
                    .firstNotNullOfOrNull { key -> element[key] as? JsonArray }
                listEl ?: throw IllegalArgumentException("JSON object has no items array")
            }
            else -> throw IllegalArgumentException("Unsupported JSON root")
        }

        val items = ArrayList<AuthorizedCatalogItem>()
        val seenUrls = HashSet<String>()
        var rejected = 0

        for ((idx, itemEl) in entries.withIndex()) {
            if (items.size >= MAX_CATALOG_ITEMS) break
            val obj = itemEl as? JsonObject
            if (obj == null) {
                rejected++
                continue
            }
            val flatMap = LinkedHashMap<String, String>(obj.size)
            for ((k, v) in obj) {
                val prim = v as? JsonPrimitive ?: continue
                flatMap[k] = prim.content
            }
            val built = buildCatalogItem(flatMap, idx, resolvedOrigin, seenUrls)
            if (built == null) rejected++ else items += built
        }
        return CatalogParseReport(items = items, rejectedCount = rejected, originLabel = resolvedOrigin)
    }

    private fun looksLikeDelimitedTable(text: String): Boolean {
        val firstNonComment = text.lineSequence()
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

    private fun parseDelimited(content: String, originLabel: String): CatalogParseReport {
        val lines = content.lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            .toList()
        if (lines.isEmpty()) return CatalogParseReport(emptyList(), 0, originLabel)

        val delimiter = when {
            '\t' in lines.first() -> '\t'
            lines.first().count { it == ';' } > lines.first().count { it == ',' } -> ';'
            else -> ','
        }

        val firstCols = splitDelimitedLine(lines.first(), delimiter)
        val firstHasUrl = firstCols.any {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }
        val headers: List<String>
        val startIndex: Int
        if (!firstHasUrl) {
            headers = firstCols.map { normalizeHeaderName(it) }
            startIndex = 1
        } else {
            // Formato posicional comum em TSVs sem linha de cabeçalho (Title ID, Region, Name, URL, RAP, Content ID, SHA256, Size)
            headers = positionalHeadersFor(firstCols)
            startIndex = 0
        }

        val items = ArrayList<AuthorizedCatalogItem>()
        val seenUrls = HashSet<String>()
        var rejected = 0

        for (lineIdx in startIndex until lines.size) {
            if (items.size >= MAX_CATALOG_ITEMS) break
            val cols = splitDelimitedLine(lines[lineIdx], delimiter)
            if (cols.all { it.isBlank() }) continue
            val map = LinkedHashMap<String, String>()
            for (i in cols.indices) {
                val key = headers.getOrElse(i) { "col_$i" }
                map[key] = cols[i].trim()
            }
            val built = buildCatalogItem(map, lineIdx, originLabel, seenUrls)
            if (built == null) rejected++ else items += built
        }
        return CatalogParseReport(items = items, rejectedCount = rejected, originLabel = originLabel)
    }

    private fun parseUrlList(content: String, originLabel: String): CatalogParseReport {
        val items = ArrayList<AuthorizedCatalogItem>()
        val seenUrls = HashSet<String>()
        var rejected = 0

        content.lineSequence().forEachIndexed { idx, rawLine ->
            if (items.size >= MAX_CATALOG_ITEMS) return@forEachIndexed
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) return@forEachIndexed
            val parts = line.split('|').map { it.trim() }
            val map = LinkedHashMap<String, String>()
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
            val built = buildCatalogItem(map, idx, originLabel, seenUrls)
            if (built == null) rejected++ else items += built
        }
        return CatalogParseReport(items = items, rejectedCount = rejected, originLabel = originLabel)
    }

    private fun buildCatalogItem(
        fields: Map<String, String>,
        index: Int,
        defaultOrigin: String,
        seenUrls: MutableSet<String>,
    ): AuthorizedCatalogItem? {
        if (AuthorizedContentPolicy.hasForbiddenLicenseFields(fields)) return null

        val url = firstNonBlank(
            fields,
            "url", "download_url", "downloadurl", "pkg_direct_link", "pkg_url", "pkgurl", "link", "href", "file_url",
        ) ?: fields.values.firstOrNull {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }?.trim() ?: return null

        if (!AuthorizedContentPolicy.isAuthorizedDownloadUrl(url)) return null
        if (!seenUrls.add(url)) return null

        val fileName = firstNonBlank(fields, "filename", "file_name", "file")
            ?.let { SafeFileNames.sanitize(it) }
            ?: SafeFileNames.extractFromUrlAndHeaders(url, emptyMap())

        val rawContentId = firstNonBlank(fields, "content_id", "contentid")
            ?.uppercase(Locale.ROOT)
            ?.takeIf { DownloadsRegexCatalog.CONTENT_ID_REGEX.matches(it) }
            ?: DownloadsRegexCatalog.CONTENT_ID_FINDER_REGEX.find(fileName.uppercase(Locale.ROOT))?.groupValues?.get(1)
            ?: DownloadsRegexCatalog.CONTENT_ID_FINDER_REGEX.find(url.uppercase(Locale.ROOT))?.groupValues?.get(1)
            ?: ""

        val rawTitleId = firstNonBlank(fields, "title_id", "titleid", "id", "code", "serial")
            ?.uppercase(Locale.ROOT)
            ?.replace("-", "")
            ?.replace("_", "")
            ?.takeIf { DownloadsRegexCatalog.TITLE_ID_REGEX.matches(it) }
            ?: rawContentId.takeIf { it.length == 36 }?.substring(7, 16)
            ?: DownloadsRegexCatalog.TITLE_ID_FINDER_REGEX.find(fileName.uppercase(Locale.ROOT))?.groupValues?.get(1)
            ?: ""

        val title = firstNonBlank(fields, "title", "name", "display_name", "label")
            ?: humanizeFileName(fileName, rawTitleId)

        val sizeBytes = firstNonBlank(fields, "size_bytes", "sizebytes", "file_size", "filesize", "size")
            ?.let(::parseByteSize) ?: -1L

        val hashRaw = firstNonBlank(fields, "sha256", "sha_256", "sha1", "sha_1", "hash", "checksum")
        val verification = AuthorizedContentPolicy.parseExpectedHash(hashRaw, expectedSizeBytes = sizeBytes)
        if (!hashRaw.isNullOrBlank() && verification == null) {
            // Se um campo explícito sha256/sha1 foi fornecido mas é malformado, ignora hash inválido somente se vazio; caso contrário rejeita entrada inconsistente.
            val explicitKey = listOf("sha256", "sha_256", "sha1", "sha_1").any { !fields[it].isNullOrBlank() }
            if (explicitKey) return null
        }

        val region = inferRegion(
            explicit = firstNonBlank(fields, "region", "country", "territory"),
            titleId = rawTitleId,
            contentId = rawContentId,
        )
        val type = inferContentType(
            explicit = firstNonBlank(fields, "type", "category", "kind", "content_type"),
            title = title,
            titleId = rawTitleId,
            fileName = fileName,
        )
        val version = firstNonBlank(fields, "version", "ver", "app_ver")
            ?.let { VersionComparator.normalizeDisplay(it) ?: it }
            .orEmpty()
        val origin = firstNonBlank(fields, "origin", "source", "publisher", "author") ?: defaultOrigin
        val distribution = firstNonBlank(fields, "license", "distribution").orEmpty()

        val stableId = buildString {
            append(rawTitleId.ifEmpty { "ITEM" })
            append('_')
            append(index)
            append('_')
            append((url.hashCode().toLong() and 0xFFFFFFFFL).toString(16))
        }

        return AuthorizedCatalogItem(
            id = stableId,
            title = title,
            titleId = rawTitleId,
            contentId = rawContentId,
            region = region,
            type = type,
            version = version,
            sizeBytes = sizeBytes,
            url = url,
            fileName = fileName,
            origin = origin,
            distribution = distribution,
            verification = verification,
        )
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

    fun inferContentType(explicit: String?, title: String, titleId: String, fileName: String): CatalogContentType {
        val norm = explicit?.trim()?.uppercase(Locale.ROOT).orEmpty()
        when {
            norm in setOf("HOMEBREW", "HB", "OPEN-SOURCE", "COMMUNITY", "TOOL", "UTILITY") -> return CatalogContentType.HOMEBREW
            norm in setOf("UPDATE", "PATCH", "UPD", "GD") -> return CatalogContentType.UPDATE
            norm in setOf("DLC", "ADDON", "ADD-ON", "AC") -> return CatalogContentType.DLC
            norm in setOf("DEMO", "TRIAL") -> return CatalogContentType.DEMO
            norm in setOf("THEME", "P3T", "WALLPAPER", "WT") -> return CatalogContentType.THEME
            norm in setOf("APP", "APPLICATION", "MEDIA", "AP", "AM", "AV") -> return CatalogContentType.APP
            norm in setOf("GAME", "HG", "DG") -> return CatalogContentType.GAME
        }
        val combined = "$title $fileName".lowercase(Locale.ROOT)
        return when {
            titleId.startsWith("HB") || "homebrew" in combined -> CatalogContentType.HOMEBREW
            "demo" in combined || "trial" in combined -> CatalogContentType.DEMO
            "theme" in combined || fileName.endsWith(".p3t", ignoreCase = true) -> CatalogContentType.THEME
            "update" in combined || "patch" in combined -> CatalogContentType.UPDATE
            "dlc" in combined || "addon" in combined -> CatalogContentType.DLC
            norm.isNotEmpty() -> CatalogContentType.OTHER
            else -> CatalogContentType.HOMEBREW
        }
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

    private fun normalizeHeaderName(raw: String): String =
        raw.trim().lowercase(Locale.ROOT).replace(' ', '_').replace('-', '_')

    private fun positionalHeadersFor(cols: List<String>): List<String> {
        val urlIdx = cols.indexOfFirst {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }
        if (urlIdx == 3 && cols.size >= 4) {
            return listOf("title_id", "region", "title", "url", "rap", "content_id", "sha256", "size")
        }
        return cols.indices.map { idx ->
            when (idx) {
                urlIdx -> "url"
                0 -> "title"
                else -> "col_$idx"
            }
        }
    }

    private fun splitDelimitedLine(line: String, delimiter: Char): List<String> {
        if (delimiter == '\t') return line.split('\t')
        val out = ArrayList<String>()
        val sb = StringBuilder()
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
        return out
    }

    private fun firstNonBlank(map: Map<String, String>, vararg keys: String): String? {
        for (key in keys) {
            val direct = map[key]?.trim()
            if (!direct.isNullOrEmpty()) return direct
            val matched = map.entries.firstOrNull {
                it.key.trim().lowercase(Locale.ROOT).replace(' ', '_').replace('-', '_') == key
            }?.value?.trim()
            if (!matched.isNullOrEmpty()) return matched
        }
        return null
    }

    private fun JsonObject.stringField(vararg keys: String): String? {
        for (k in keys) {
            val prim = this[k] as? JsonPrimitive ?: continue
            val value = prim.content.trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }
}
