package dev.celldroid.themeeditor

import dev.celldroid.api.UiSeverity
import kotlinx.serialization.Serializable

@Serializable
data class ThemeMetadata(
    val name: String,
    val author: String = "",
    val version: String = "1.0",
    val genre: String = "",
    val comment: String = "",
    val url: String = "",
) {
    fun validate(): Map<String, String> {
        val errors = LinkedHashMap<String, String>()
        val trimmedName = name.trim()
        when {
            trimmedName.isEmpty() -> errors["name"] = "meta.errNameEmpty"
            name.length > 128 || name.any { it.isISOControl() } -> errors["name"] = "meta.errNameTooLong"
        }
        if (author.length > 128 || author.any { it.isISOControl() }) {
            errors["author"] = "meta.errFieldTooLong"
        }
        val trimmedVer = version.trim()
        if (trimmedVer.isEmpty() || trimmedVer.length > 32 || !isValidVersionToken(trimmedVer)) {
            errors["version"] = "meta.errVersionInvalid"
        }
        if (genre.length > 64 || genre.any { it.isISOControl() }) {
            errors["genre"] = "meta.errFieldTooLong"
        }
        if (comment.length > 256 || comment.any { it.isISOControl() && it != '\n' && it != '\r' }) {
            errors["comment"] = "meta.errFieldTooLong"
        }
        val trimmedUrl = url.trim()
        if (trimmedUrl.isNotEmpty()) {
            val validScheme = trimmedUrl.startsWith("http://") || trimmedUrl.startsWith("https://")
            val hostPart = trimmedUrl.substringAfter("://", "")
            if (trimmedUrl.length > 256 || trimmedUrl.any { it.isISOControl() || it.isWhitespace() } ||
                !validScheme || hostPart.isBlank()
            ) {
                errors["url"] = "meta.errUrlInvalid"
            }
        }
        return errors
    }

    companion object {
        fun isValidVersionToken(raw: String): Boolean {
            if (raw.isEmpty() || !raw.first().isDigit()) return false
            return raw.all { ch ->
                (ch in '0'..'9') || (ch in 'a'..'z') || (ch in 'A'..'Z') || ch == '.' || ch == '-' || ch == '_'
            }
        }
    }
}

@Serializable
enum class ThemeAssetCategory {
    PREVIEW,
    ICON,
    BACKGROUND,
    SOUND,
    POINTER,
    OTHER,
    ;

    companion object {
        fun classify(
            elementTag: String,
            attrKey: String,
            logicalId: String?,
            formatKind: String,
        ): ThemeAssetCategory {
            val tag = elementTag.lowercase()
            val key = attrKey.lowercase()
            val id = logicalId?.lowercase().orEmpty()
            val fmt = formatKind.uppercase()
            return when {
                tag == "info" -> PREVIEW
                tag == "icon" -> ICON
                tag == "bgimage" -> BACKGROUND
                tag == "sound" || tag == "se" || fmt == "VAG" -> SOUND
                tag == "pointer" -> POINTER
                id.startsWith("icon_") -> ICON
                id.startsWith("bg") || key == "hd" || key == "sd" -> BACKGROUND
                id.startsWith("se_") -> SOUND
                id.startsWith("pointer") -> POINTER
                else -> OTHER
            }
        }
    }
}

@Serializable
enum class ThemeAssetState {
    ORIGINAL,
    MODIFIED,
    ADDED,
    MISSING,
}

@Serializable
enum class ThemeProjectOrigin {
    BLANK,
    STRUCTURED_P3T,
    FALLBACK_P3T,
    DRAFT,
}

@Serializable
data class ThemeAssetSlot(
    val slotId: String,
    val displayName: String,
    val logicalId: String,
    val elementTag: String,
    val attrName: String,
    val category: ThemeAssetCategory,
    val formatKind: String,
    val blobFileName: String,
    val originalBlobFileName: String? = null,
    val originalStoredFileName: String? = null,
    val originalSha256: String? = null,
    val currentSha256: String = "",
    val sizeBytes: Int = 0,
    val compressInP3t: Boolean = true,
    val state: ThemeAssetState = ThemeAssetState.ORIGINAL,
)

@Serializable
data class CxmlAttrSnapshot(
    val name: String,
    val type: Int,
    val intValue: Int = 0,
    val rawSize: Int = 0,
    val stringValue: String = "",
    val slotId: String? = null,
) {
    companion object {
        const val TYPE_INT = 1
        const val TYPE_FLOAT = 2
        const val TYPE_STRING = 3
        const val TYPE_INT_ARRAY = 4
        const val TYPE_FLOAT_ARRAY = 5
        const val TYPE_FILE = 6
        const val TYPE_ID = 7
        const val TYPE_ID_REF = 8
    }
}

@Serializable
data class CxmlElementSnapshot(
    val nodeId: String,
    val tag: String,
    val attributes: List<CxmlAttrSnapshot> = emptyList(),
    val children: List<CxmlElementSnapshot> = emptyList(),
) {
    fun countNodes(): Int = 1 + children.sumOf { it.countNodes() }
}

@Serializable
data class CxmlTreeModel(
    val version: Int = DEFAULT_CXML_VERSION,
    val root: CxmlElementSnapshot,
    val intArrayTableHex: String = "",
    val floatArrayTableHex: String = "",
) {
    companion object {
        const val DEFAULT_CXML_VERSION = 0x00000110
    }
}

@Serializable
data class ThemeProjectState(
    val projectId: String,
    val origin: ThemeProjectOrigin,
    val sourceFileName: String = "theme.p3t",
    val metadata: ThemeMetadata,
    val originalMetadata: ThemeMetadata = metadata,
    val tree: CxmlTreeModel,
    val assets: List<ThemeAssetSlot>,
    val removedOriginalNames: List<String> = emptyList(),
    val selectedSlotId: String? = assets.firstOrNull()?.slotId,
)

enum class DimensionPreset(val width: Int?, val height: Int?) {
    KEEP(null, null),
    P64(64, 64),
    P128(128, 128),
    SD(640, 480),
    HD720(1280, 720),
    HD1080(1920, 1080),
    CUSTOM(null, null),
}

enum class FitMode {
    CROP,
    FIT,
}

enum class CropAnchor {
    CENTER,
    TOP,
    BOTTOM,
    LEFT,
    RIGHT,
}

data class ImageAdjustSpec(
    val preset: DimensionPreset = DimensionPreset.KEEP,
    val customWidth: Int = 128,
    val customHeight: Int = 128,
    val fitMode: FitMode = FitMode.CROP,
    val anchor: CropAnchor = CropAnchor.CENTER,
    val trimPercent: Int = 0,
    val brightness: Int = 0,
    val contrast: Int = 0,
    val flattenAlpha: Boolean = false,
    val matteColorRgb: Int = 0x141824,
)

data class AssetIssue(
    val id: String,
    val messageKey: String,
    val detail: String = "",
    val severity: UiSeverity,
)

data class AssetValidationReport(
    val formatKind: String,
    val validFormat: Boolean,
    val widthPx: Int? = null,
    val heightPx: Int? = null,
    val hasAlphaChannel: Boolean = false,
    val hasTransparentPixels: Boolean = false,
    val isFullyTransparent: Boolean = false,
    val sampleRateHz: Int? = null,
    val durationMs: Long? = null,
    val issues: List<AssetIssue> = emptyList(),
) {
    val hasBlockingError: Boolean
        get() = !validFormat || issues.any { it.severity == UiSeverity.ERROR }
}

data class P3tAssetEntryInfo(
    val name: String,
    val role: String,
    val kind: String,
    val category: ThemeAssetCategory,
    val sizeBytes: Int,
    val offsetInPayload: Int,
    val compressed: Boolean,
    val sha256: String,
)

data class P3tInspectionReport(
    val fileName: String,
    val version: Int,
    val structured: Boolean,
    val compressed: Boolean,
    val totalFileSizeBytes: Long,
    val preservedNodeCount: Int,
    val metadata: ThemeMetadata,
    val assets: List<P3tAssetEntryInfo>,
)

@Serializable
data class ThemeDraftManifest(
    val schemaVersion: Int = 1,
    val draftId: String,
    val savedAtEpochMs: Long,
    val state: ThemeProjectState,
    val blobDigests: Map<String, String> = emptyMap(),
)

enum class DraftHealthStatus {
    CLEAN,
    INTERRUPTED,
    MISSING_ASSETS,
}

data class ThemeDraftSummary(
    val draftId: String,
    val themeName: String,
    val version: String,
    val assetCount: Int,
    val savedAtEpochMs: Long,
    val health: DraftHealthStatus,
    val directoryPath: String,
)

data class P3tExtractReport(
    val extractedCount: Int,
    val totalBytesWritten: Long,
    val outputDirectoryPath: String,
    val extractedFileNames: List<String>,
)

data class P3tBuildVerificationResult(
    val passed: Boolean,
    val structured: Boolean,
    val metadataMatches: Boolean,
    val expectedAssetCount: Int,
    val verifiedAssetCount: Int,
    val untouchedPreservedCount: Int,
    val preservedNodeCount: Int,
    val details: List<String> = emptyList(),
)

data class ThemePkgBuildResult(
    val outputPkgPath: String,
    val sourceP3tPath: String,
    val contentId: String,
    val finalized: Boolean,
    val totalPkgBytes: Long,
    val p3tBytes: Int,
    val rebuiltFromProject: Boolean,
    val verification: P3tBuildVerificationResult? = null,
)
