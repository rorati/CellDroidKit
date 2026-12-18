package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.CompositeByteSource
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.zip.ZipArchiveTools
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Scanner O(1) de coleções `.pkg`, `.iso` e `.zip`, com agrupamento de partes divididas FAT32,
 * detecção de duplicatas/partes faltando, renomeação em lote e exportação CSV/JSON.
 */
class LibraryScanner(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val isoInspector: ((File) -> LibraryIsoMeta?)? = null,
) {
    fun scanDirectory(
        rootDir: File,
        maxDepth: Int = 4,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
        parallelism: Int = defaultParallelism(),
        maxTotalThumbnailBytes: Long = defaultMaxThumbnailBytes(),
    ): LibraryScanReport {
        require(rootDir.isDirectory) { "Pasta não encontrada: ${rootDir.absolutePath}" }
        val started = System.nanoTime()
        val files = collectCandidateFiles(rootDir, maxDepth, cancellation)

        val pkgSplitGroups = LinkedHashMap<String, MutableList<Pair<Int, File>>>()
        val isoSplitGroups = LinkedHashMap<String, MutableList<Pair<Int, File>>>()
        val singlePkgs = ArrayList<File>()
        val singleIsos = ArrayList<File>()
        val singleZips = ArrayList<File>()

        for (file in files) {
            cancellation.throwIfCancelled()
            val pkgPart = parsePkgSplitPart(file.name)
            if (pkgPart != null) {
                val baseKey = File(file.parentFile, pkgPart.first).absolutePath
                pkgSplitGroups.getOrPut(baseKey) { ArrayList() }.add(pkgPart.second to file)
                continue
            }
            val isoPart = parseIsoSplitPart(file.name)
            if (isoPart != null) {
                val baseKey = File(file.parentFile, isoPart.first).absolutePath
                isoSplitGroups.getOrPut(baseKey) { ArrayList() }.add(isoPart.second to file)
                continue
            }
            val lower = file.name.lowercase()
            when {
                lower.endsWith(".pkg") -> singlePkgs += file
                lower.endsWith(".iso") -> singleIsos += file
                lower.endsWith(".zip") -> singleZips += file
            }
        }

        val usedThumbnailBytes = AtomicLong(0L)
        val jobs = ArrayList<Pair<String, () -> ScannedLibraryItem>>(
            pkgSplitGroups.size + isoSplitGroups.size + singlePkgs.size + singleIsos.size + singleZips.size,
        )
        for (file in singlePkgs) {
            jobs += file.name to { inspectSinglePkg(PkgInspector(engine), file, usedThumbnailBytes, maxTotalThumbnailBytes) }
        }
        for ((baseKey, group) in pkgSplitGroups) {
            val baseFile = File(baseKey)
            jobs += baseFile.name to { inspectSplitPkg(PkgInspector(engine), baseFile, group, usedThumbnailBytes, maxTotalThumbnailBytes) }
        }
        for (file in singleIsos) {
            jobs += file.name to { inspectIsoItem(file, listOf(file), false, usedThumbnailBytes, maxTotalThumbnailBytes) }
        }
        for ((baseKey, group) in isoSplitGroups) {
            jobs += File(baseKey).name to {
                val sorted = group.sortedBy { it.first }
                val hasMissing = hasMissingSequenceParts(sorted.map { it.first })
                val partFiles = sorted.map { it.second }
                inspectIsoItem(partFiles.first(), partFiles, hasMissing, usedThumbnailBytes, maxTotalThumbnailBytes)
            }
        }
        for (file in singleZips) {
            jobs += file.name to { inspectZipItem(file) }
        }

        val totalWork = jobs.size
        val doneCounter = AtomicInteger(0)
        val items = ArrayList<ScannedLibraryItem>(totalWork)

        fun reportProgress(name: String, done: Int) {
            listener?.onProgress(
                TaskProgress(
                    stage = TaskStage.INSPECTING,
                    bytesProcessed = done.toLong(),
                    totalBytes = totalWork.toLong().coerceAtLeast(1L),
                    currentItem = name,
                    itemsProcessed = done,
                    totalItems = totalWork,
                ),
            )
        }

        val effectiveWorkers = parallelism.coerceIn(1, 4)
        if (effectiveWorkers > 1 && totalWork >= 4) {
            val executor = StageExecutor("library-scan", effectiveWorkers)
            try {
                val futures = jobs.map { (name, job) ->
                    name to executor.submit {
                        cancellation.throwIfCancelled()
                        val item = job()
                        val done = doneCounter.incrementAndGet()
                        reportProgress(name, done)
                        item
                    }
                }
                for ((_, future) in futures) {
                    cancellation.throwIfCancelled()
                    items += try {
                        future.get()
                    } catch (e: ExecutionException) {
                        throw (e.cause ?: e)
                    }
                }
            } finally {
                executor.close()
            }
        } else {
            for ((name, job) in jobs) {
                cancellation.throwIfCancelled()
                items += job()
                val done = doneCounter.incrementAndGet()
                reportProgress(name, done)
            }
        }

        val sortedItems = items.sortedWith(
            compareBy<ScannedLibraryItem> { it.kind.ordinal }
                .thenBy { it.title.lowercase() }
                .thenBy { it.path.lowercase() },
        )
        val diagnostics = buildDiagnostics(sortedItems)
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
        return LibraryScanReport(
            rootLabel = rootDir.name.ifBlank { rootDir.absolutePath },
            rootPath = rootDir.absolutePath,
            items = sortedItems,
            diagnostics = diagnostics,
            totalBytes = sortedItems.sumOf { it.sizeBytes },
            elapsedMs = elapsedMs,
        )
    }

    private fun inspectSinglePkg(
        inspector: PkgInspector,
        file: File,
        usedThumbnailBytes: AtomicLong,
        maxThumbnailBytes: Long,
    ): ScannedLibraryItem {
        val len = file.length()
        val ins = runCatching { inspector.inspect(file) }.getOrNull()
        val sfo = ins?.sfo
        val title = sfo?.title?.trim()?.takeIf { it.isNotEmpty() } ?: file.nameWithoutExtension
        val titleId = sfo?.titleId?.trim().orEmpty()
        val contentId = ins?.header?.contentId?.trim().orEmpty()
        val appVer = sfo?.appVer?.trim().orEmpty()
        val cat = ins?.header?.revisionKind?.label ?: "PKG"
        return ScannedLibraryItem(
            id = "pkg:${file.absolutePath}",
            kind = LibraryItemKind.PKG,
            fileName = file.name,
            path = file.absolutePath,
            file = file,
            documentUriString = null,
            title = title,
            titleId = titleId,
            contentId = contentId,
            appVersion = appVer,
            categoryLabel = cat,
            sizeBytes = len,
            partCount = 1,
            partFiles = listOf(file),
            isEncrypted = true,
            isFinalizedPkg = ins?.header?.isRetail == true,
            exceedsFat32Limit = len > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
            hasMissingParts = false,
            icon0Bytes = claimIconBudget(ins?.icon0, usedThumbnailBytes, maxThumbnailBytes),
        )
    }

    private fun inspectSplitPkg(
        inspector: PkgInspector,
        baseFile: File,
        rawParts: List<Pair<Int, File>>,
        usedThumbnailBytes: AtomicLong,
        maxThumbnailBytes: Long,
    ): ScannedLibraryItem {
        val sorted = rawParts.sortedBy { it.first }
        val indices = sorted.map { it.first }
        val hasMissing = hasMissingSequenceParts(indices)
        val partFiles = sorted.map { it.second }
        val totalLen = partFiles.sumOf { it.length() }

        val ins = if (indices.first() == 0) {
            runCatching {
                val src: SeekableByteSource = if (!hasMissing) {
                    if (partFiles.size == 1) FileByteSource(partFiles[0]) else MultiPartPkgSource(partFiles)
                } else {
                    CompositeByteSource(partFiles.map { FileByteSource(it) }, ownsParts = true)
                }
                src.use { inspector.inspect(it) }
            }.getOrNull()
        } else {
            null
        }

        val sfo = ins?.sfo
        val fallbackStem = stripPkgExtension(baseFile.name)
        val title = sfo?.title?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackStem
        return ScannedLibraryItem(
            id = "pkg-split:${baseFile.absolutePath}",
            kind = LibraryItemKind.PKG,
            fileName = partFiles.first().name,
            path = partFiles.first().absolutePath,
            file = partFiles.first(),
            documentUriString = null,
            title = title,
            titleId = sfo?.titleId?.trim().orEmpty(),
            contentId = ins?.header?.contentId?.trim().orEmpty(),
            appVersion = sfo?.appVer?.trim().orEmpty(),
            categoryLabel = "PKG · ${partFiles.size} partes FAT32",
            sizeBytes = totalLen,
            partCount = partFiles.size,
            partFiles = partFiles,
            isEncrypted = true,
            isFinalizedPkg = ins?.header?.isRetail == true,
            exceedsFat32Limit = false,
            hasMissingParts = hasMissing,
            icon0Bytes = claimIconBudget(ins?.icon0, usedThumbnailBytes, maxThumbnailBytes),
        )
    }

    private fun inspectIsoItem(
        primaryFile: File,
        partFiles: List<File>,
        hasMissing: Boolean,
        usedThumbnailBytes: AtomicLong,
        maxThumbnailBytes: Long,
    ): ScannedLibraryItem {
        val totalLen = partFiles.sumOf { it.length() }
        val canReadHeader = partFiles.size == 1 || primaryFile.name.lowercase().endsWith(".0")
        val meta = if (canReadHeader && !hasMissing) {
            runCatching { isoInspector?.invoke(primaryFile) }.getOrNull()
        } else {
            null
        }
        val baseStem = parseIsoSplitPart(primaryFile.name)?.first?.let { stripIsoExtension(it) }
            ?: stripIsoExtension(primaryFile.name)
        val isSplit = partFiles.size > 1 || parseIsoSplitPart(primaryFile.name) != null
        return ScannedLibraryItem(
            id = "iso:${primaryFile.absolutePath}",
            kind = LibraryItemKind.ISO,
            fileName = primaryFile.name,
            path = primaryFile.absolutePath,
            file = primaryFile,
            documentUriString = null,
            title = meta?.title?.trim()?.takeIf { it.isNotEmpty() } ?: baseStem,
            titleId = meta?.titleId?.trim().orEmpty(),
            contentId = "",
            appVersion = meta?.appVersion?.trim().orEmpty(),
            categoryLabel = if (isSplit) "ISO · ${partFiles.size} partes FAT32" else "Imagem ISO",
            sizeBytes = totalLen,
            partCount = partFiles.size,
            partFiles = partFiles,
            isEncrypted = meta?.isEncrypted == true,
            isFinalizedPkg = false,
            exceedsFat32Limit = !isSplit && totalLen > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
            hasMissingParts = hasMissing,
            icon0Bytes = claimIconBudget(meta?.icon0Bytes, usedThumbnailBytes, maxThumbnailBytes),
        )
    }

    private fun claimIconBudget(icon: ByteArray?, usedBytes: AtomicLong, limitBytes: Long): ByteArray? {
        if (icon == null || icon.isEmpty() || limitBytes <= 0L) return null
        while (true) {
            val current = usedBytes.get()
            val next = current + icon.size.toLong()
            if (next > limitBytes) return null
            if (usedBytes.compareAndSet(current, next)) return icon
        }
    }

    private fun inspectZipItem(file: File): ScannedLibraryItem {
        val len = file.length()
        val zipRes = runCatching {
            ZipArchiveTools.inspect({ FileInputStream(file) }, file.name, len)
        }.getOrNull()
        val detail = if (zipRes != null) {
            "ZIP · ${zipRes.entries.size} item(ns)"
        } else {
            "ZIP"
        }
        return ScannedLibraryItem(
            id = "zip:${file.absolutePath}",
            kind = LibraryItemKind.ZIP,
            fileName = file.name,
            path = file.absolutePath,
            file = file,
            documentUriString = null,
            title = file.nameWithoutExtension,
            titleId = "",
            contentId = "",
            appVersion = "",
            categoryLabel = detail,
            sizeBytes = len,
            partCount = 1,
            partFiles = listOf(file),
            isEncrypted = false,
            isFinalizedPkg = false,
            exceedsFat32Limit = len > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
            hasMissingParts = false,
            icon0Bytes = null,
        )
    }

    private fun collectCandidateFiles(
        rootDir: File,
        maxDepth: Int,
        cancellation: CancellationToken,
    ): List<File> {
        val out = ArrayList<File>()
        fun walk(dir: File, depth: Int) {
            cancellation.throwIfCancelled()
            val children = dir.listFiles() ?: return
            children.sortBy { it.name.lowercase() }
            for (child in children) {
                cancellation.throwIfCancelled()
                if (child.name.startsWith('.')) continue
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isFile) {
                    out += child
                } else if (child.isDirectory && depth < maxDepth) {
                    walk(child, depth + 1)
                }
            }
        }
        walk(rootDir, 0)
        return out
    }

    companion object {
        const val DEFAULT_RENAME_TEMPLATE = "{TITLE} [{TITLE_ID}] v{VERSION}"
        private val PKG_SPLIT_SUFFIX = Regex("^(.*)\\.(666\\d\\d)$", RegexOption.IGNORE_CASE)
        private val ISO_SPLIT_SUFFIX = Regex("^(.*\\.iso)\\.(\\d{1,2})$", RegexOption.IGNORE_CASE)
        private val jsonPrinter = Json { prettyPrint = true }

        fun defaultParallelism(): Int =
            if (PkgRuntimeMemory.isConstrainedMemoryBudget()) {
                2
            } else {
                Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            }

        fun defaultMaxThumbnailBytes(): Long =
            if (PkgRuntimeMemory.isConstrainedMemoryBudget()) 4L * 1024 * 1024 else 16L * 1024 * 1024

        fun parsePkgSplitPart(fileName: String): Pair<String, Int>? {
            val m = PKG_SPLIT_SUFFIX.matchEntire(fileName) ?: return null
            val idx = m.groupValues[2].substring(3).toIntOrNull() ?: return null
            return m.groupValues[1] to idx
        }

        fun parseIsoSplitPart(fileName: String): Pair<String, Int>? {
            val m = ISO_SPLIT_SUFFIX.matchEntire(fileName) ?: return null
            val idx = m.groupValues[2].toIntOrNull() ?: return null
            return m.groupValues[1] to idx
        }

        fun hasMissingSequenceParts(sortedIndices: List<Int>): Boolean {
            if (sortedIndices.isEmpty()) return false
            if (sortedIndices.first() != 0) return true
            for (i in sortedIndices.indices) {
                if (sortedIndices[i] != i) return true
            }
            return false
        }

        fun buildDiagnostics(items: List<ScannedLibraryItem>): List<LibraryDiagnostic> {
            val diagnostics = ArrayList<LibraryDiagnostic>()

            val missing = items.filter { it.hasMissingParts }
            if (missing.isNotEmpty()) {
                diagnostics += LibraryDiagnostic(
                    severity = LibraryDiagnosticSeverity.ERROR,
                    title = "Partes FAT32 incompletas (${missing.size})",
                    detail = missing.joinToString(", ") { it.fileName },
                    relatedItemIds = missing.map { it.id },
                )
            }

            val duplicatePkgGroups = items
                .filter { it.kind == LibraryItemKind.PKG && it.contentId.isNotBlank() }
                .groupBy { it.contentId.uppercase() }
                .filterValues { it.size > 1 }
            for ((cid, group) in duplicatePkgGroups) {
                diagnostics += LibraryDiagnostic(
                    severity = LibraryDiagnosticSeverity.WARNING,
                    title = "PKG duplicado: $cid",
                    detail = "${group.size} cópias encontradas (${group.joinToString { it.fileName }})",
                    relatedItemIds = group.map { it.id },
                )
            }

            val duplicateIsoGroups = items
                .filter { it.kind == LibraryItemKind.ISO && it.titleId.isNotBlank() }
                .groupBy { it.titleId.uppercase() }
                .filterValues { it.size > 1 }
            for ((tid, group) in duplicateIsoGroups) {
                diagnostics += LibraryDiagnostic(
                    severity = LibraryDiagnosticSeverity.WARNING,
                    title = "ISO duplicada: $tid",
                    detail = "${group.size} cópias encontradas (${group.joinToString { it.fileName }})",
                    relatedItemIds = group.map { it.id },
                )
            }

            val oversized = items.filter { it.exceedsFat32Limit && !it.hasMissingParts }
            if (oversized.isNotEmpty()) {
                diagnostics += LibraryDiagnostic(
                    severity = LibraryDiagnosticSeverity.WARNING,
                    title = "Acima de 4 GiB para FAT32 (${oversized.size})",
                    detail = oversized.joinToString(", ") { it.fileName },
                    relatedItemIds = oversized.map { it.id },
                )
            }

            if (diagnostics.isEmpty() && items.isNotEmpty()) {
                diagnostics += LibraryDiagnostic(
                    severity = LibraryDiagnosticSeverity.INFO,
                    title = "Biblioteca íntegra",
                    detail = "${items.size} item(ns) sem duplicatas ou partes faltando.",
                )
            }
            return diagnostics
        }

        fun previewRenames(
            items: List<ScannedLibraryItem>,
            template: String = DEFAULT_RENAME_TEMPLATE,
        ): List<RenamePreviewItem> {
            val sourcePaths = items.flatMap { item -> item.partFiles.map { it.absolutePath } }.toHashSet()
            val plannedTargets = HashSet<String>()
            val previews = ArrayList<RenamePreviewItem>(items.size)

            for (item in items) {
                val parts = item.partFiles.ifEmpty { listOfNotNull(item.file) }
                if (parts.isEmpty() || item.hasMissingParts) {
                    previews += RenamePreviewItem(
                        itemId = item.id,
                        oldName = item.fileName,
                        newName = item.fileName,
                        partRenames = emptyList(),
                        willChange = false,
                        conflictReason = if (item.hasMissingParts) "Conjunto incompleto" else "Arquivo sem caminho local",
                    )
                    continue
                }
                val newStem = formatStem(template, item)
                val renames = ArrayList<Pair<File, File>>(parts.size)
                var conflict: String? = null

                for (part in parts) {
                    val parent = part.parentFile
                    val targetName = when (item.kind) {
                        LibraryItemKind.PKG -> {
                            val split = parsePkgSplitPart(part.name)
                            if (split != null) {
                                val suffix = part.name.substring(part.name.lastIndexOf('.'))
                                val baseExt = if (split.first.lowercase().endsWith(".pkg")) {
                                    split.first.substring(split.first.lastIndexOf('.'))
                                } else {
                                    ".pkg"
                                }
                                "$newStem$baseExt$suffix"
                            } else {
                                val ext = if (part.name.lowercase().endsWith(".pkg")) part.name.substring(part.name.lastIndexOf('.')) else ".pkg"
                                "$newStem$ext"
                            }
                        }
                        LibraryItemKind.ISO -> {
                            val split = parseIsoSplitPart(part.name)
                            if (split != null) {
                                val partIdx = part.name.substring(part.name.lastIndexOf('.'))
                                val isoExt = split.first.substring(split.first.lastIndexOf('.'))
                                "$newStem$isoExt$partIdx"
                            } else {
                                val ext = if (part.name.lowercase().endsWith(".iso")) part.name.substring(part.name.lastIndexOf('.')) else ".iso"
                                "$newStem$ext"
                            }
                        }
                        LibraryItemKind.ZIP -> {
                            val ext = if (part.name.lowercase().endsWith(".zip")) part.name.substring(part.name.lastIndexOf('.')) else ".zip"
                            "$newStem$ext"
                        }
                    }
                    val dst = File(parent, targetName)
                    renames += part to dst
                    if (dst.absolutePath != part.absolutePath) {
                        if (dst.exists() && dst.absolutePath !in sourcePaths) {
                            conflict = "Destino já existe: ${dst.name}"
                        } else if (!plannedTargets.add(dst.absolutePath)) {
                            conflict = "Nome duplicado no lote: ${dst.name}"
                        }
                    } else {
                        plannedTargets.add(dst.absolutePath)
                    }
                }

                val anyChanges = renames.any { (src, dst) -> src.absolutePath != dst.absolutePath }
                previews += RenamePreviewItem(
                    itemId = item.id,
                    oldName = item.fileName,
                    newName = renames.first().second.name,
                    partRenames = renames,
                    willChange = anyChanges && conflict == null,
                    conflictReason = conflict,
                )
            }
            return previews
        }

        fun applyRenames(previews: List<RenamePreviewItem>): Int {
            var renamedCount = 0
            for (preview in previews) {
                if (!preview.willChange || preview.conflictReason != null) continue
                val done = ArrayList<Pair<File, File>>(preview.partRenames.size)
                var failedMsg: String? = null
                for ((src, dst) in preview.partRenames) {
                    if (src.absolutePath == dst.absolutePath) continue
                    if (!src.renameTo(dst)) {
                        failedMsg = "Não foi possível renomear '${src.name}' para '${dst.name}'"
                        break
                    }
                    done += src to dst
                }
                if (failedMsg != null) {
                    done.asReversed().forEach { (orig, target) -> runCatching { target.renameTo(orig) } }
                    throw IOException(failedMsg)
                }
                if (done.isNotEmpty()) renamedCount++
            }
            return renamedCount
        }

        fun exportInventoryCsv(report: LibraryScanReport): String {
            val sb = StringBuilder()
            sb.append("tipo,titulo,title_id,content_id,versao,arquivo,caminho,tamanho_bytes,partes,criptografado,finalizado,acima_4gb,partes_faltando\n")
            for (item in report.items) {
                sb.append(csvCell(item.kind.label)).append(',')
                sb.append(csvCell(item.title)).append(',')
                sb.append(csvCell(item.titleId)).append(',')
                sb.append(csvCell(item.contentId)).append(',')
                sb.append(csvCell(item.appVersion)).append(',')
                sb.append(csvCell(item.fileName)).append(',')
                sb.append(csvCell(item.path)).append(',')
                sb.append(item.sizeBytes).append(',')
                sb.append(item.partCount).append(',')
                sb.append(item.isEncrypted).append(',')
                sb.append(item.isFinalizedPkg).append(',')
                sb.append(item.exceedsFat32Limit).append(',')
                sb.append(item.hasMissingParts).append('\n')
            }
            return sb.toString()
        }

        fun exportInventoryJson(report: LibraryScanReport): String {
            val root = buildJsonObject {
                put("root", report.rootLabel)
                put("totalBytes", report.totalBytes)
                put("itemCount", report.items.size)
                put("items", buildJsonArray {
                    for (item in report.items) {
                        add(buildJsonObject {
                            put("kind", item.kind.label)
                            put("title", item.title)
                            put("titleId", item.titleId)
                            put("contentId", item.contentId)
                            put("appVersion", item.appVersion)
                            put("fileName", item.fileName)
                            put("path", item.path)
                            put("sizeBytes", item.sizeBytes)
                            put("partCount", item.partCount)
                            put("isEncrypted", item.isEncrypted)
                            put("isFinalizedPkg", item.isFinalizedPkg)
                            put("exceedsFat32Limit", item.exceedsFat32Limit)
                            put("hasMissingParts", item.hasMissingParts)
                        })
                    }
                })
                put("diagnostics", buildJsonArray {
                    for (diag in report.diagnostics) {
                        add(buildJsonObject {
                            put("severity", diag.severity.name)
                            put("title", diag.title)
                            put("detail", diag.detail)
                        })
                    }
                })
            }
            return jsonPrinter.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), root) + "\n"
        }

        private fun formatStem(template: String, item: ScannedLibraryItem): String {
            val title = item.title.trim().ifEmpty { item.fileName.substringBeforeLast('.') }
            val titleId = item.titleId.trim()
            val contentId = item.contentId.trim()
            val version = item.appVersion.trim()

            var text = template.ifBlank { DEFAULT_RENAME_TEMPLATE }
                .replace("{TITLE}", title)
                .replace("{TITLE_ID}", titleId)
                .replace("{CONTENT_ID}", contentId)
                .replace("{VERSION}", version)

            text = text
                .replace("[]", "")
                .replace("()", "")
                .replace("[ ]", "")
                .replace("( )", "")

            if (version.isEmpty()) {
                val trimRight = text.trimEnd()
                if (trimRight.endsWith(" v", ignoreCase = true) || trimRight.endsWith("-v", ignoreCase = true)) {
                    text = trimRight.dropLast(1).trimEnd(' ', '-', '_')
                }
            }

            val sanitized = StringBuilder(text.length)
            var lastSpace = false
            for (ch in text.trim()) {
                val safe = when {
                    ch.code < 0x20 -> ' '
                    ch in "/\\:*?\"<>|" -> '_'
                    else -> ch
                }
                if (safe.isWhitespace()) {
                    if (!lastSpace) {
                        sanitized.append(' ')
                        lastSpace = true
                    }
                } else {
                    sanitized.append(safe)
                    lastSpace = false
                }
            }
            val cleaned = sanitized.toString().trim(' ', '.', '-', '_')
            return cleaned.ifEmpty { "item" }.take(120).trimEnd(' ', '.', '-', '_')
        }

        private fun stripPkgExtension(name: String): String =
            if (name.lowercase().endsWith(".pkg")) name.dropLast(4) else name

        private fun stripIsoExtension(name: String): String =
            if (name.lowercase().endsWith(".iso")) name.dropLast(4) else name

        private fun csvCell(value: String): String {
            if (value.none { it == ',' || it == '"' || it == '\n' || it == '\r' }) return value
            return "\"" + value.replace("\"", "\"\"") + "\""
        }
    }
}
