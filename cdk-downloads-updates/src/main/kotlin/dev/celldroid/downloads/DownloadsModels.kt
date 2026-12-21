package dev.celldroid.downloads

import dev.celldroid.core.updates.TitleUpdatePackage
import java.util.Locale
import kotlinx.serialization.Serializable

@Serializable
enum class CatalogRegion {
    ALL,
    USA,
    EUR,
    JPN,
    ASIA,
    GLOBAL,
    OTHER,
}

@Serializable
enum class CatalogContentType {
    ALL,
    HOMEBREW,
    GAME,
    UPDATE,
    DLC,
    DEMO,
    APP,
    THEME,
    AVATAR,
    OTHER,
}

@Serializable
enum class CatalogSizeFilter {
    ALL,
    UNDER_100M,
    BETWEEN_100M_1G,
    BETWEEN_1G_4G,
    OVER_4G,
    UNKNOWN,
}

@Serializable
enum class CatalogSortOrder {
    NAME_ASC,
    NAME_DESC,
    SIZE_DESC,
    SIZE_ASC,
    CATEGORY_ASC,
}

@Serializable
enum class CatalogFormat {
    UNKNOWN,
    NPS_TSV,
    PKGI_CSV,
    PKGI_TSV,
    DELIMITED_TSV,
    DELIMITED_CSV,
    JSON,
    URL_LIST,
}

@Serializable
enum class UrlRejectReason {
    EMPTY,
    TOO_LONG,
    CONTROL_OR_WHITESPACE,
    MALFORMED_URI,
    EMBEDDED_CREDENTIALS,
    UNSUPPORTED_SCHEME,
    PUBLIC_HTTP_REJECTED,
    FORBIDDEN_FILE_OR_EXTENSION,
    FORBIDDEN_QUERY_PARAMETER,
    INVALID_REDIRECT,
    SSRF_REDIRECT_BLOCKED,
    REDIRECT_LOOP,
}

data class UrlEvaluationResult(
    val allowed: Boolean,
    val reason: UrlRejectReason? = null,
    val suggestedHttpsUrl: String? = null,
)

data class RedirectValidationResult(
    val allowed: Boolean,
    val resolvedUrl: String? = null,
    val reason: UrlRejectReason? = null,
)

@Serializable
enum class CatalogImportErrorCode {
    NONE,
    EMPTY_FILE,
    FILE_TOO_LARGE,
    UNRECOGNIZED_HEADER,
    NO_VALID_RECORDS,
    ALL_PUBLIC_HTTP_REJECTED,
    ALL_FORBIDDEN_LICENSE,
    PERMISSION_DENIED,
    REDIRECT_BLOCKED,
    CONNECTION_ERROR,
    CANCELLED,
}

data class CatalogImportConfig(
    val maxFileBytes: Long = DEFAULT_MAX_CATALOG_BYTES,
    val batchSize: Int = DEFAULT_BATCH_SIZE,
    val maxSampleErrors: Int = 5,
) {
    companion object {
        const val LIMIT_16_MIB: Long = 16L * 1024L * 1024L
        const val LIMIT_64_MIB: Long = 64L * 1024L * 1024L
        const val LIMIT_128_MIB: Long = 128L * 1024L * 1024L
        const val DEFAULT_MAX_CATALOG_BYTES: Long = LIMIT_64_MIB
        const val DEFAULT_BATCH_SIZE: Int = 1_000
    }
}

data class CatalogImportProgress(
    val bytesRead: Long,
    val totalBytes: Long,
    val processed: Int,
    val accepted: Int,
    val rejected: Int,
    val duplicates: Int,
    val format: CatalogFormat = CatalogFormat.UNKNOWN,
)

@Serializable
data class CatalogImportReport(
    val originLabel: String,
    val sourceId: String = "",
    val format: CatalogFormat = CatalogFormat.UNKNOWN,
    val totalRead: Int = 0,
    val accepted: Int = 0,
    val rejected: Int = 0,
    val duplicates: Int = 0,
    val missingOrInvalidUrlRejected: Int = 0,
    val publicHttpRejectedCount: Int = 0,
    val forbiddenLicenseRejected: Int = 0,
    val invalidHashRejected: Int = 0,
    val malformedRowRejected: Int = 0,
    val bytesRead: Long = 0L,
    val durationMs: Long = 0L,
    val cancelled: Boolean = false,
    val errorCode: CatalogImportErrorCode = CatalogImportErrorCode.NONE,
    val errorDetail: String? = null,
    val sampleDiagnostics: List<String> = emptyList(),
)

@Serializable
data class CatalogSourceRecord(
    val id: String,
    val label: String,
    val location: String,
    val format: CatalogFormat = CatalogFormat.UNKNOWN,
    val itemCount: Int = 0,
    val updatedAtMillis: Long = 0L,
)

data class CatalogQuery(
    val search: String = "",
    val region: CatalogRegion = CatalogRegion.ALL,
    val type: CatalogContentType = CatalogContentType.ALL,
    val sizeFilter: CatalogSizeFilter = CatalogSizeFilter.ALL,
    val sourceId: String? = null,
    val sort: CatalogSortOrder = CatalogSortOrder.NAME_ASC,
    val page: Int = 0,
    val pageSize: Int = DEFAULT_PAGE_SIZE,
) {
    companion object {
        const val DEFAULT_PAGE_SIZE: Int = 50
        const val MAX_PAGE_SIZE: Int = 200
    }
}

data class CatalogPageResult(
    val items: List<AuthorizedCatalogItem>,
    val totalMatching: Int,
    val totalCatalog: Int,
    val page: Int,
    val pageSize: Int,
) {
    val totalPages: Int
        get() = if (totalMatching <= 0 || pageSize <= 0) 0 else ((totalMatching + pageSize - 1) / pageSize)
}

data class SourceHttpsCheckResult(
    val testedUrl: String,
    val upgradedFromHttp: Boolean,
    val available: Boolean,
    val httpStatus: Int? = null,
    val errorDetail: String? = null,
    val redirectBlockedReason: UrlRejectReason? = null,
)

data class PackageAvailabilityResult(
    val itemId: String,
    val available: Boolean,
    val httpStatus: Int? = null,
    val sizeBytes: Long = -1L,
    val resumeCapability: ResumeCapability = ResumeCapability.UNKNOWN,
    val errorDetail: String? = null,
    val redirectBlockedReason: UrlRejectReason? = null,
)

@Serializable
enum class ResumeCapability {
    UNKNOWN,
    SUPPORTED,
    UNSUPPORTED,
}

@Serializable
enum class HashAlgorithm {
    SHA256,
    SHA1,
    UPDATE_BODY_SHA1,
}

@Serializable
data class ExpectedVerification(
    val algorithm: HashAlgorithm,
    val hexDigest: String,
    val expectedSizeBytes: Long = -1L,
    val secondaryVerification: ExpectedVerification? = null,
)

@Serializable
data class AuthorizedCatalogItem(
    val id: String,
    val title: String,
    val titleId: String = "",
    val contentId: String = "",
    val region: CatalogRegion = CatalogRegion.GLOBAL,
    val type: CatalogContentType = CatalogContentType.OTHER,
    val version: String = "",
    val sizeBytes: Long = -1L,
    val url: String,
    val fileName: String,
    val origin: String = "",
    val distribution: String = "",
    val verification: ExpectedVerification? = null,
    val resumeCapability: ResumeCapability = ResumeCapability.UNKNOWN,
    val sourceId: String = "",
)

@Serializable
data class SavedCatalogSource(
    val id: String,
    val label: String,
    val location: String,
)

data class CatalogParseReport(
    val items: List<AuthorizedCatalogItem>,
    val rejectedCount: Int,
    val originLabel: String,
    val format: CatalogFormat = CatalogFormat.UNKNOWN,
    val duplicateCount: Int = 0,
    val publicHttpRejectedCount: Int = 0,
    val forbiddenLicenseRejected: Int = 0,
    val missingOrInvalidUrlRejected: Int = 0,
    val invalidHashRejected: Int = 0,
    val malformedRowRejected: Int = 0,
    val errorCode: CatalogImportErrorCode = CatalogImportErrorCode.NONE,
    val sampleDiagnostics: List<String> = emptyList(),
)

data class DirectLinkProbeResult(
    val url: String,
    val resolvedFileName: String,
    val sizeBytes: Long,
    val resumeCapability: ResumeCapability,
    val etag: String? = null,
    val lastModified: String? = null,
    val contentType: String? = null,
)

data class LocalPackageMetadata(
    val sourceLabel: String,
    val titleId: String,
    val contentId: String? = null,
    val title: String? = null,
    val localVersion: String? = null,
    val category: String? = null,
    val minSystemVersion: String? = null,
)

enum class UpdateCheckState {
    IDLE,
    INVALID_ID,
    AVAILABLE,
    UP_TO_DATE,
    UNKNOWN_TITLE,
    SOURCE_UNAVAILABLE,
    INVALID_MANIFEST,
}

data class PlannedUpdatePackage(
    val pkg: TitleUpdatePackage,
    val index: Int,
    val pending: Boolean,
) {
    val treeKey: String get() = "${pkg.version}|${pkg.url}"
}

data class UpdateAuditSummary(
    val state: UpdateCheckState,
    val queriedId: String,
    val normalizedTitleId: String = "",
    val localVersion: String? = null,
    val latestVersion: String? = null,
    val detectedTitle: String? = null,
    val packages: List<PlannedUpdatePackage> = emptyList(),
    val totalManifestSizeBytes: Long = 0L,
    val totalPendingSizeBytes: Long = 0L,
    val requiredSystemVersion: String? = null,
    val drmMode: String? = null,
    val detailMessage: String? = null,
) {
    val pendingPackages: List<PlannedUpdatePackage>
        get() = packages.filter { it.pending }
}

@Serializable
enum class TransferStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    AWAITING_OVERWRITE,
    COMPLETED,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED

    val isActive: Boolean
        get() = this == DOWNLOADING || this == VERIFYING
}

@Serializable
enum class TransferErrorCode {
    NETWORK_LOST,
    HTTP_ERROR,
    INSUFFICIENT_SPACE,
    REMOTE_CONTENT_CHANGED,
    INCOMPLETE_FILE,
    CONTENT_VERIFICATION_FAILED,
    UNAUTHORIZED_CONTENT,
    BACKUP_OR_WRITE_FAILED,
}

@Serializable
enum class TransferOriginArea {
    DOWNLOADS,
    UPDATES,
}

@Serializable
data class TransferQueueItem(
    val id: String,
    val title: String,
    val url: String,
    val targetFileName: String,
    val originArea: TransferOriginArea = TransferOriginArea.DOWNLOADS,
    val titleId: String = "",
    val version: String = "",
    val status: TransferStatus = TransferStatus.QUEUED,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val speedBytesPerSec: Long = 0L,
    val attempt: Int = 0,
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    val resumeCapability: ResumeCapability = ResumeCapability.UNKNOWN,
    val restartedWithoutResume: Boolean = false,
    val remoteEtag: String? = null,
    val remoteLastModified: String? = null,
    val verification: ExpectedVerification? = null,
    val verifiedHash: String? = null,
    val savedPath: String? = null,
    val stagedFileName: String? = null,
    val backupPath: String? = null,
    val backupSha256: String? = null,
    val errorCode: TransferErrorCode? = null,
    val httpStatus: Int? = null,
    val createdAtMillis: Long = 0L,
) {
    val progressFraction: Float?
        get() = if (totalBytes > 0L) {
            (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            null
        }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS: Int = 3
    }
}

object VersionComparator : Comparator<String> {
    override fun compare(left: String?, right: String?): Int {
        val a = parseSegments(left)
        val b = parseSegments(right)
        val max = maxOf(a.size, b.size)
        for (i in 0 until max) {
            val av = a.getOrElse(i) { 0L }
            val bv = b.getOrElse(i) { 0L }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    fun normalizeDisplay(raw: String?): String? {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return null
        val parts = DownloadsRegexCatalog.VERSION_TOKEN_REGEX.findAll(clean).map { it.value }.toList()
        if (parts.isEmpty()) return null
        if (parts.size == 1) {
            val digits = parts[0]
            return if (digits.length >= 4) {
                val major = digits.substring(0, 2)
                val minor = digits.substring(2, 4)
                "$major.$minor"
            } else {
                digits.padStart(2, '0') + ".00"
            }
        }
        val major = parts[0].toLongOrNull()?.let { "%02d".format(Locale.ROOT, it) } ?: parts[0]
        val minorRaw = parts[1]
        val minor = if (minorRaw.length > 2 && minorRaw.endsWith("00")) {
            minorRaw.dropLast(2).padStart(2, '0')
        } else {
            minorRaw.padStart(2, '0')
        }
        val extra = if (parts.size > 2) {
            parts.drop(2).filter { (it.toLongOrNull() ?: 0L) != 0L }
        } else {
            emptyList()
        }
        return buildString {
            append(major).append('.').append(minor)
            for (seg in extra) append('.').append(seg)
        }
    }

    private fun parseSegments(raw: String?): List<Long> {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return emptyList()
        val tokens = DownloadsRegexCatalog.VERSION_TOKEN_REGEX.findAll(clean).map { it.value }.toList()
        if (tokens.isEmpty()) return emptyList()
        if (tokens.size == 1 && tokens[0].length >= 4 && '.' !in clean) {
            val d = tokens[0]
            val major = d.substring(0, 2).toLongOrNull() ?: 0L
            val minor = d.substring(2, 4).toLongOrNull() ?: 0L
            val patch = d.substring(4).takeIf { it.isNotEmpty() }?.toLongOrNull() ?: 0L
            return trimTrailingZeros(listOf(major, minor, patch))
        }
        val normalized = tokens.mapIndexed { idx, token ->
            val adjusted = if (idx == 1 && token.length == 4 && token.endsWith("00")) {
                token.substring(0, 2)
            } else {
                token
            }
            adjusted.toLongOrNull() ?: 0L
        }
        return trimTrailingZeros(normalized)
    }

    private fun trimTrailingZeros(values: List<Long>): List<Long> {
        var end = values.size
        while (end > 1 && values[end - 1] == 0L) end--
        return values.subList(0, end)
    }
}

object DownloadsFormatters {
    private const val KIB = 1024.0
    private const val MIB = KIB * 1024.0
    private const val GIB = MIB * 1024.0

    fun formatBytes(bytes: Long, unknownLabel: String = "—"): String {
        if (bytes < 0L) return unknownLabel
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KiB", bytes / KIB)
            bytes < 1024L * 1024L * 1024L -> String.format(Locale.ROOT, "%.2f MiB", bytes / MIB)
            else -> String.format(Locale.ROOT, "%.2f GiB", bytes / GIB)
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 B/s"
        return "${formatBytes(bytesPerSec, "0 B")}/s"
    }

    fun formatSystemVersion(raw: String?): String? = VersionComparator.normalizeDisplay(raw)
}
