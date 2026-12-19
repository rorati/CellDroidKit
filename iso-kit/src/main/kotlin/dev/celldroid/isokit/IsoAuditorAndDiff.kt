package dev.celldroid.isokit

import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.xml.SafeXmlParser
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32

enum class IsoAuditSeverity { INFO, WARNING, ERROR }
enum class IsoAuditCode {
    KEY_REQUIRED, MISSING_SFB, MISSING_LIC_DAT, UPDATE_PRESENT, INVALID_NAME, FAT32_LIMIT,
    INVALID_PARTS, MULTI_TRACK, MISSING_SBI, MISSING_CONFIG,
}
data class IsoAuditFinding(val severity: IsoAuditSeverity, val code: IsoAuditCode, val detail: String = "")
data class IsoAuditReport(val findings: List<IsoAuditFinding>) {
    val hasErrors get() = findings.any { it.severity == IsoAuditSeverity.ERROR }
}

object IsoAuditEngine {
    fun audit(inspection: IsoInspection?, isoFile: File? = null, hasKey: Boolean = false, fat32Target: Boolean = false,
              multiTrack: Boolean = false, platform: IsoPlatformHint = inspection?.isoPlatformHint ?: IsoPlatformHint.UNKNOWN): IsoAuditReport {
        val findings = mutableListOf<IsoAuditFinding>()
        fun add(code: IsoAuditCode, severity: IsoAuditSeverity = IsoAuditSeverity.WARNING, detail: String = "") {
            findings += IsoAuditFinding(severity, code, detail)
        }
        val base = isoFile?.let { IsoSplitFiles.normalizeBaseFile(it.absoluteFile) }
        fun sidecar(ext: String) = base?.parentFile?.listFiles()?.any {
            (it.name.equals(base.nameWithoutExtension + ext, true) || it.name.equals(base.name + ext, true)) &&
                it.isFile && !Files.isSymbolicLink(it.toPath())
        } == true
        if (isoFile != null) {
            checkSafePath(isoFile)
            if (sanitizeWebmanName(isoFile.name) != isoFile.name) add(IsoAuditCode.INVALID_NAME, detail = isoFile.name)
            if ((IsoSplitFiles.isPartName(isoFile.name) || !isoFile.exists()) &&
                runCatching { IsoSplitFiles.discoverParts(isoFile).isNotEmpty() }.getOrDefault(false).not())
                add(IsoAuditCode.INVALID_PARTS, IsoAuditSeverity.ERROR)
        }
        if (inspection?.isEncrypted == true && !hasKey && !sidecar(".dkey") && !sidecar(".key"))
            add(IsoAuditCode.KEY_REQUIRED, IsoAuditSeverity.ERROR)
        when (platform) {
            IsoPlatformHint.CLASSIC_1 -> if (!sidecar(".sbi")) add(IsoAuditCode.MISSING_SBI, IsoAuditSeverity.INFO)
            IsoPlatformHint.CLASSIC_2 -> if (!sidecar(".CONFIG")) add(IsoAuditCode.MISSING_CONFIG, IsoAuditSeverity.INFO)
            else -> if (inspection != null) {
                if (!inspection.hasSfb) add(IsoAuditCode.MISSING_SFB)
                if (!inspection.hasLicDat) add(IsoAuditCode.MISSING_LIC_DAT)
            }
        }
        if (inspection?.hasUpdateDir == true) add(IsoAuditCode.UPDATE_PRESENT, IsoAuditSeverity.INFO)
        if (multiTrack) add(IsoAuditCode.MULTI_TRACK, IsoAuditSeverity.INFO)
        if (fat32Target) inspection?.entries?.forEach {
            if (!it.isDirectory && it.size > 0xffffffffL) add(IsoAuditCode.FAT32_LIMIT, detail = it.path)
        }
        return IsoAuditReport(findings)
    }
}

data class IsoSfoDiff(val key: String, val before: SfoEntry?, val after: SfoEntry?)
data class IsoEntryChange(val before: IsoEntry, val after: IsoEntry) {
    val byteDelta get() = after.size - before.size
}
data class IsoDiffReport(
    val added: List<IsoEntry>, val removed: List<IsoEntry>, val changed: List<IsoEntryChange>,
    val unchanged: List<IsoEntry>, val sfoDiffs: List<IsoSfoDiff>, val byteDelta: Long, val contentByteDelta: Long,
)

object IsoDiffEngine {
    fun diff(isoA: IsoInspection, isoB: IsoInspection): IsoDiffReport {
        val a = isoA.entries.associateBy { it.path }
        val b = isoB.entries.associateBy { it.path }
        require(a.size == isoA.entries.size && b.size == isoB.entries.size)
        val changes = mutableListOf<IsoEntryChange>()
        val unchanged = mutableListOf<IsoEntry>()
        for ((path, old) in a) {
            val new = b[path] ?: continue
            if (old.size != new.size || old.isDirectory != new.isDirectory) changes += IsoEntryChange(old, new)
            else unchanged += new
        }
        val keys = (isoA.sfo?.keys.orEmpty() + isoB.sfo?.keys.orEmpty()).toSortedSet()
        val diffs = keys.map { IsoSfoDiff(it, isoA.sfo?.get(it), isoB.sfo?.get(it)) }.filter { it.before != it.after }
        return IsoDiffReport(b.filterKeys { it !in a }.values.toList(), a.filterKeys { it !in b }.values.toList(),
            changes, unchanged, diffs, isoB.totalSize - isoA.totalSize, isoB.contentBytes - isoA.contentBytes)
    }

    fun diff(isoA: File, isoB: File) = diff(IsoInspector().inspect(isoA), IsoInspector().inspect(isoB))
}

data class IsoHashes(val name: String, val size: Long, val crc32: String, val md5: String, val sha1: String, val sha256: String)
data class IsoHashReference(val name: String, val size: Long? = null, val crc32: String? = null,
                            val md5: String? = null, val sha1: String? = null, val sha256: String? = null) {
    init {
        require(name.isNotBlank() && (size == null || size >= 0))
        val fields = listOf(crc32 to 8, md5 to 32, sha1 to 40, sha256 to 64)
        require(fields.any { it.first != null })
        for ((hash, length) in fields) if (hash != null)
            require(hash.length == length && hash.all { it in "0123456789abcdefABCDEF" })
    }

    fun matches(actual: IsoHashes) = (size == null || size == actual.size) &&
        (crc32 == null || crc32.equals(actual.crc32, true)) && (md5 == null || md5.equals(actual.md5, true)) &&
        (sha1 == null || sha1.equals(actual.sha1, true)) && (sha256 == null || sha256.equals(actual.sha256, true))
}

object IsoHashEngine {
    fun hash(file: File, listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE) =
        IsoSplitFiles.openAuto(file).use { hash(it, IsoSplitFiles.normalizeBaseFile(file).name, listener, cancellation) }

    fun hash(source: SeekableByteSource, name: String, listener: TaskProgressListener? = null,
             cancellation: CancellationToken = CancellationToken.NONE): IsoHashes {
        val crc = CRC32()
        val digests = listOf("MD5", "SHA-1", "SHA-256").map { MessageDigest.getInstance(it) }
        val bytes = ByteArray(1024 * 1024)
        var pos = 0L
        val total = source.size
        while (pos < total) {
            cancellation.throwIfCancelled()
            val count = minOf(total - pos, bytes.size.toLong()).toInt()
            source.readFullyAt(pos, bytes, 0, count)
            crc.update(bytes, 0, count)
            digests.forEach { it.update(bytes, 0, count) }
            pos += count
            listener?.onProgress(TaskProgress(TaskStage.VERIFYING, pos, total, name))
        }
        cancellation.throwIfCancelled()
        val hex = digests.map { digest -> digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') } }
        return IsoHashes(name, total, crc.value.toString(16).padStart(8, '0'), hex[0], hex[1], hex[2])
    }

    fun hashCue(cue: File, listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE): List<IsoHashes> {
        checkSafePath(cue)
        cancellation.throwIfCancelled()
        val tracks = BinCueConverter.parseCue(cue).files.map { item ->
            item.binFileName.split('/').forEach(::checkLeaf)
            val file = File(cue.parentFile, item.binFileName)
            checkSafePath(file)
            require(file.isFile)
            file
        }
        val total = tracks.sumOf { it.length() }
        var completed = 0L
        return tracks.mapIndexed { index, file ->
            cancellation.throwIfCancelled()
            val progress = listener?.let { downstream ->
                TaskProgressListener { p ->
                    downstream.onProgress(p.copy(bytesProcessed = completed + p.bytesProcessed, totalBytes = total,
                        itemsProcessed = index + 1, totalItems = tracks.size))
                }
            }
            hash(file, progress, cancellation).also { completed += it.size }
        }
    }

    fun parse(file: File): List<IsoHashReference> {
        checkSafePath(file)
        require(file.isFile && file.length() in 1..MAX_BYTES.toLong())
        return parse(file.readBytes().decodeToString(throwOnInvalidSequence = true), file.extension)
    }

    private const val MAX_BYTES = 16 * 1024 * 1024

    fun parse(text: String, extension: String): List<IsoHashReference> {
        require(text.length in 1..MAX_BYTES)
        val type = extension.removePrefix(".").lowercase()
        if (type == "dat") {
            val nodes = SafeXmlParser.parse(text, MAX_BYTES).getElementsByTagName("rom")
            return buildList {
                for (i in 0 until nodes.length) {
                    val el = nodes.item(i) as Element
                    fun attr(key: String) = el.getAttribute(key).takeIf { it.isNotEmpty() }
                    if (attr("status") == "nodump") continue
                    add(IsoHashReference(el.getAttribute("name"), attr("size")?.toLong(), attr("crc"), attr("md5"),
                        attr("sha1"), attr("sha256")))
                }
            }
        }
        require(type in setOf("sfv", "md5", "sha1"))
        return text.removePrefix("\uFEFF").lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && it.first() !in ";#" }.map { line ->
                if (type == "sfv") {
                    val i = line.indexOfLast { it.isWhitespace() }
                    require(i > 0)
                    IsoHashReference(line.take(i).trimEnd(), crc32 = line.drop(i + 1))
                } else {
                    val i = line.indexOfFirst { it.isWhitespace() }
                    require(i > 0)
                    val name = line.drop(i).trimStart().removePrefix("*")
                    if (type == "md5") IsoHashReference(name, md5 = line.take(i))
                    else IsoHashReference(name, sha1 = line.take(i))
                }
            }.toList()
    }

    fun verify(actual: IsoHashes, references: List<IsoHashReference>) = references.filter { it.matches(actual) }
}
