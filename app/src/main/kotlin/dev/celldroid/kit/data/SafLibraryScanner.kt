package dev.celldroid.kit.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.kit.storage.FileDescriptorByteSource
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.isIsoPartSuffix
import dev.celldroid.kit.storage.isPkgPartSuffix
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.service.LibraryItemKind
import dev.celldroid.core.service.LibraryScanReport
import dev.celldroid.core.service.LibraryScanner
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.ScannedLibraryItem
import dev.celldroid.isokit.IsoInspector
import kotlinx.coroutines.withContext
import java.io.IOException

internal class SafLibraryScanner(
    private val runtime: WorkspaceRuntime,
) {
    private data class SafDocEntry(val parentKey: String, val doc: DocumentFile)

    private class CollectedSafDocs(
        val pkgSplits: Map<String, List<Pair<Int, DocumentFile>>>,
        val isoSplits: Map<String, List<Pair<Int, DocumentFile>>>,
        val singlePkgs: List<DocumentFile>,
        val singleIsos: List<DocumentFile>,
        val singleZips: List<DocumentFile>,
    )

    private class ThumbnailBudget(private val maxBytes: Long) {
        private var usedBytes = 0L

        fun claim(icon: ByteArray?): ByteArray? {
            if (icon == null || icon.isEmpty() || usedBytes + icon.size.toLong() > maxBytes) {
                return null
            }
            usedBytes += icon.size.toLong()
            return icon
        }
    }

    suspend fun scanTree(treeUri: Uri): LibraryScanReport = withContext(runtime.ioDispatcher) {
        val ctx = runtime.requireContext()
        val root = DocumentFile.fromTreeUri(ctx, treeUri)
            ?: throw IOException("Pasta SAF inválida ou sem permissão persistida.")
        val started = System.nanoTime()

        val docs = collectCandidateDocs(root)
        val engine = runtime.engine()
        val snap = runtime.hardwareStateProvider.snapshot(engine)
        val maxThumbnailBytes = if (!snap.is64BitProcess || snap.isLowRamDevice) 4L * 1024 * 1024 else 16L * 1024 * 1024
        val budget = ThumbnailBudget(maxThumbnailBytes)
        val pkgInspector = PkgInspector(engine)
        val isoInspector = IsoInspector(engine)

        val items = ArrayList<ScannedLibraryItem>()
        collectSinglePkgs(ctx, pkgInspector, budget, docs.singlePkgs, items)
        collectSplitPkgs(ctx, pkgInspector, budget, docs.pkgSplits, items)
        collectSingleIsos(ctx, isoInspector, budget, docs.singleIsos, items)
        collectSplitIsos(ctx, isoInspector, budget, docs.isoSplits, items)
        collectSingleZips(docs.singleZips, items)

        val sortedItems = items.sortedWith(compareBy<ScannedLibraryItem> { it.kind.ordinal }.thenBy { it.title.lowercase() })
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
        LibraryScanReport(
            rootLabel = root.name ?: "Pasta SAF",
            rootPath = null,
            items = sortedItems,
            diagnostics = LibraryScanner.buildDiagnostics(sortedItems),
            totalBytes = sortedItems.sumOf { it.sizeBytes },
            elapsedMs = elapsedMs,
        )
    }

    private fun collectCandidateDocs(root: DocumentFile): CollectedSafDocs {
        val collected = ArrayList<SafDocEntry>()
        fun walk(dir: DocumentFile, depth: Int) {
            val dirKey = dir.uri.toString()
            val children = dir.listFiles().sortedBy { (it.name ?: "").lowercase() }
            for (child in children) {
                val name = child.name ?: continue
                if (name.startsWith('.')) continue
                if (child.isFile) {
                    collected += SafDocEntry(dirKey, child)
                } else if (child.isDirectory && depth < 3) {
                    walk(child, depth + 1)
                }
            }
        }
        walk(root, 0)

        val pkgSplitGroups = LinkedHashMap<String, MutableList<Pair<Int, DocumentFile>>>()
        val isoSplitGroups = LinkedHashMap<String, MutableList<Pair<Int, DocumentFile>>>()
        val singlePkgs = ArrayList<DocumentFile>()
        val singleIsos = ArrayList<DocumentFile>()
        val singleZips = ArrayList<DocumentFile>()

        for ((parentKey, doc) in collected) {
            val name = doc.name ?: continue
            val lower = name.lowercase()
            when {
                isPkgPartSuffix(name) -> {
                    val dot = name.lastIndexOf('.')
                    val base = name.substring(0, dot).lowercase()
                    val idx = name.substring(dot + 4).toIntOrNull()
                    if (idx != null) {
                        pkgSplitGroups.getOrPut("$parentKey::$base") { ArrayList() }.add(idx to doc)
                    }
                }
                isIsoPartSuffix(name) -> {
                    val dot = name.lastIndexOf('.')
                    val base = name.substring(0, dot).lowercase()
                    val idx = name.substring(dot + 1).toIntOrNull()
                    if (idx != null) {
                        isoSplitGroups.getOrPut("$parentKey::$base") { ArrayList() }.add(idx to doc)
                    }
                }
                lower.endsWith(".pkg") -> singlePkgs += doc
                lower.endsWith(".iso") -> singleIsos += doc
                lower.endsWith(".zip") -> singleZips += doc
            }
        }
        return CollectedSafDocs(pkgSplitGroups, isoSplitGroups, singlePkgs, singleIsos, singleZips)
    }

    private fun collectSinglePkgs(
        ctx: Context,
        pkgInspector: PkgInspector,
        budget: ThumbnailBudget,
        docs: List<DocumentFile>,
        out: MutableList<ScannedLibraryItem>,
    ) {
        for (doc in docs) {
            val name = doc.name ?: "pacote.pkg"
            val size = doc.length().coerceAtLeast(0L)
            val resolvedFile = runtime.storageAccessManager.resolveFileFromUriOrNull(doc.uri)?.takeIf { it.isFile }
            val ins = runCatching {
                FileDescriptorByteSource.openFromUri(ctx.contentResolver, doc.uri).use { src ->
                    pkgInspector.inspect(src)
                }
            }.getOrNull()
            val sfo = ins?.sfo
            out += ScannedLibraryItem(
                id = "saf-pkg:${doc.uri}",
                kind = LibraryItemKind.PKG,
                fileName = name,
                path = resolvedFile?.absolutePath ?: doc.uri.toString(),
                file = resolvedFile,
                documentUriString = doc.uri.toString(),
                title = sfo?.title?.trim()?.takeIf { it.isNotEmpty() } ?: name.substringBeforeLast('.'),
                titleId = sfo?.titleId?.trim().orEmpty(),
                contentId = ins?.header?.contentId?.trim().orEmpty(),
                appVersion = sfo?.appVer?.trim().orEmpty(),
                categoryLabel = ins?.header?.revisionKind?.label ?: "PKG (SAF)",
                sizeBytes = size,
                partCount = 1,
                partFiles = listOfNotNull(resolvedFile),
                isEncrypted = true,
                isFinalizedPkg = ins?.header?.isRetail == true,
                exceedsFat32Limit = size > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
                hasMissingParts = false,
                icon0Bytes = budget.claim(ins?.icon0),
            )
        }
    }

    private fun collectSplitPkgs(
        ctx: Context,
        pkgInspector: PkgInspector,
        budget: ThumbnailBudget,
        groups: Map<String, List<Pair<Int, DocumentFile>>>,
        out: MutableList<ScannedLibraryItem>,
    ) {
        for ((_, group) in groups) {
            val sorted = group.sortedBy { it.first }
            val hasMissing = LibraryScanner.hasMissingSequenceParts(sorted.map { it.first })
            val docs = sorted.map { it.second }
            val firstDoc = docs.first()
            val totalLen = docs.sumOf { it.length().coerceAtLeast(0L) }
            val resolvedParts = docs.mapNotNull { runtime.storageAccessManager.resolveFileFromUriOrNull(it.uri)?.takeIf { f -> f.isFile } }
            val ins = if (sorted.first().first == 0 && !hasMissing) {
                runCatching {
                    val (src, _) = SafSourceOpener.openCompositeFromDocuments(ctx, docs)
                    src.use { pkgInspector.inspect(it) }
                }.getOrNull()
            } else {
                null
            }
            val sfo = ins?.sfo
            val name = firstDoc.name ?: "pacote.pkg.66600"
            out += ScannedLibraryItem(
                id = "saf-pkg-split:${firstDoc.uri}",
                kind = LibraryItemKind.PKG,
                fileName = name,
                path = resolvedParts.firstOrNull()?.absolutePath ?: firstDoc.uri.toString(),
                file = resolvedParts.firstOrNull(),
                documentUriString = firstDoc.uri.toString(),
                title = sfo?.title?.trim()?.takeIf { it.isNotEmpty() } ?: name.substringBeforeLast('.'),
                titleId = sfo?.titleId?.trim().orEmpty(),
                contentId = ins?.header?.contentId?.trim().orEmpty(),
                appVersion = sfo?.appVer?.trim().orEmpty(),
                categoryLabel = "PKG · ${docs.size} partes FAT32",
                sizeBytes = totalLen,
                partCount = docs.size,
                partFiles = resolvedParts,
                isEncrypted = true,
                isFinalizedPkg = ins?.header?.isRetail == true,
                exceedsFat32Limit = false,
                hasMissingParts = hasMissing,
                icon0Bytes = budget.claim(ins?.icon0),
            )
        }
    }

    private fun collectSingleIsos(
        ctx: Context,
        isoInspector: IsoInspector,
        budget: ThumbnailBudget,
        docs: List<DocumentFile>,
        out: MutableList<ScannedLibraryItem>,
    ) {
        for (doc in docs) {
            val name = doc.name ?: "imagem.iso"
            val size = doc.length().coerceAtLeast(0L)
            val resolvedFile = runtime.storageAccessManager.resolveFileFromUriOrNull(doc.uri)?.takeIf { it.isFile }
            val meta = runCatching {
                FileDescriptorByteSource.openFromUri(ctx.contentResolver, doc.uri).use { src ->
                    isoInspector.inspect(src)
                }
            }.getOrNull()
            out += ScannedLibraryItem(
                id = "saf-iso:${doc.uri}",
                kind = LibraryItemKind.ISO,
                fileName = name,
                path = resolvedFile?.absolutePath ?: doc.uri.toString(),
                file = resolvedFile,
                documentUriString = doc.uri.toString(),
                title = meta?.sfo?.title?.trim()?.takeIf { it.isNotEmpty() }
                    ?: meta?.volumeId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: name.substringBeforeLast('.'),
                titleId = meta?.sfo?.titleId?.trim()?.takeIf { it.isNotEmpty() } ?: meta?.discId?.trim().orEmpty(),
                contentId = "",
                appVersion = meta?.sfo?.appVer?.trim().orEmpty(),
                categoryLabel = "Imagem ISO (SAF)",
                sizeBytes = size,
                partCount = 1,
                partFiles = listOfNotNull(resolvedFile),
                isEncrypted = meta?.isEncrypted == true,
                isFinalizedPkg = false,
                exceedsFat32Limit = size > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
                hasMissingParts = false,
                icon0Bytes = budget.claim(meta?.icon0),
            )
        }
    }

    private fun collectSplitIsos(
        ctx: Context,
        isoInspector: IsoInspector,
        budget: ThumbnailBudget,
        groups: Map<String, List<Pair<Int, DocumentFile>>>,
        out: MutableList<ScannedLibraryItem>,
    ) {
        for ((_, group) in groups) {
            val sorted = group.sortedBy { it.first }
            val hasMissing = LibraryScanner.hasMissingSequenceParts(sorted.map { it.first })
            val docs = sorted.map { it.second }
            val firstDoc = docs.first()
            val totalLen = docs.sumOf { it.length().coerceAtLeast(0L) }
            val resolvedParts = docs.mapNotNull { runtime.storageAccessManager.resolveFileFromUriOrNull(it.uri)?.takeIf { f -> f.isFile } }
            val meta = if (sorted.first().first == 0 && !hasMissing) {
                runCatching {
                    val (src, count) = SafSourceOpener.openCompositeFromDocuments(ctx, docs)
                    src.use { isoInspector.inspect(it, partCountOverride = count) }
                }.getOrNull()
            } else {
                null
            }
            val name = firstDoc.name ?: "imagem.iso.0"
            out += ScannedLibraryItem(
                id = "saf-iso-split:${firstDoc.uri}",
                kind = LibraryItemKind.ISO,
                fileName = name,
                path = resolvedParts.firstOrNull()?.absolutePath ?: firstDoc.uri.toString(),
                file = resolvedParts.firstOrNull(),
                documentUriString = firstDoc.uri.toString(),
                title = meta?.sfo?.title?.trim()?.takeIf { it.isNotEmpty() }
                    ?: meta?.volumeId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: name.substringBeforeLast('.'),
                titleId = meta?.sfo?.titleId?.trim()?.takeIf { it.isNotEmpty() } ?: meta?.discId?.trim().orEmpty(),
                contentId = "",
                appVersion = meta?.sfo?.appVer?.trim().orEmpty(),
                categoryLabel = "ISO · ${docs.size} partes FAT32",
                sizeBytes = totalLen,
                partCount = docs.size,
                partFiles = resolvedParts,
                isEncrypted = meta?.isEncrypted == true,
                isFinalizedPkg = false,
                exceedsFat32Limit = false,
                hasMissingParts = hasMissing,
                icon0Bytes = budget.claim(meta?.icon0),
            )
        }
    }

    private fun collectSingleZips(docs: List<DocumentFile>, out: MutableList<ScannedLibraryItem>) {
        for (doc in docs) {
            val name = doc.name ?: "arquivo.zip"
            val size = doc.length().coerceAtLeast(0L)
            val resolvedFile = runtime.storageAccessManager.resolveFileFromUriOrNull(doc.uri)?.takeIf { it.isFile }
            out += ScannedLibraryItem(
                id = "saf-zip:${doc.uri}",
                kind = LibraryItemKind.ZIP,
                fileName = name,
                path = resolvedFile?.absolutePath ?: doc.uri.toString(),
                file = resolvedFile,
                documentUriString = doc.uri.toString(),
                title = name.substringBeforeLast('.'),
                titleId = "",
                contentId = "",
                appVersion = "",
                categoryLabel = "Arquivo ZIP (SAF)",
                sizeBytes = size,
                partCount = 1,
                partFiles = listOfNotNull(resolvedFile),
                isEncrypted = false,
                isFinalizedPkg = false,
                exceedsFat32Limit = size > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
                hasMissingParts = false,
                icon0Bytes = null,
            )
        }
    }
}
