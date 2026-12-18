package dev.celldroid.core.service

import java.io.File

enum class LibraryItemKind(val label: String) {
    PKG("PKG"),
    ISO("ISO"),
    ZIP("ZIP"),
}

enum class LibraryDiagnosticSeverity {
    INFO,
    WARNING,
    ERROR,
}

data class LibraryDiagnostic(
    val severity: LibraryDiagnosticSeverity,
    val title: String,
    val detail: String,
    val relatedItemIds: List<String> = emptyList(),
)

data class LibraryIsoMeta(
    val title: String,
    val titleId: String,
    val appVersion: String,
    val isEncrypted: Boolean,
    val icon0Bytes: ByteArray? = null,
)

data class ScannedLibraryItem(
    val id: String,
    val kind: LibraryItemKind,
    val fileName: String,
    val path: String,
    val file: File?,
    val documentUriString: String?,
    val title: String,
    val titleId: String,
    val contentId: String,
    val appVersion: String,
    val categoryLabel: String,
    val sizeBytes: Long,
    val partCount: Int,
    val partFiles: List<File>,
    val isEncrypted: Boolean,
    val isFinalizedPkg: Boolean,
    val exceedsFat32Limit: Boolean,
    val hasMissingParts: Boolean,
    val icon0Bytes: ByteArray? = null,
)

data class RenamePreviewItem(
    val itemId: String,
    val oldName: String,
    val newName: String,
    val partRenames: List<Pair<File, File>>,
    val willChange: Boolean,
    val conflictReason: String?,
)

data class LibraryScanReport(
    val rootLabel: String,
    val rootPath: String?,
    val items: List<ScannedLibraryItem>,
    val diagnostics: List<LibraryDiagnostic>,
    val totalBytes: Long,
    val elapsedMs: Long,
)
