package dev.celldroid.isokit

import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.Fat32Splitter
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.service.CancellationToken
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal fun checkSafePath(file: File) {
    require(file.path.isNotBlank())
    var path: File? = file.absoluteFile
    while (path != null) {
        require(path.name != "." && path.name != ".." && !Files.isSymbolicLink(path.toPath()))
        path = path.parentFile
    }
}

internal fun checkLeaf(name: String) {
    require(name.isNotBlank() && name != "." && name != ".." && name.none { it in "/\\:\u0000" })
}

internal fun newSink(file: File): SingleFileOutputSink {
    checkSafePath(file)
    return SingleFileOutputSink(file, failIfExists = true)
}

fun sanitizeWebmanName(name: String, allowExtendedAscii: Boolean = false): String {
    val cleaned = buildString {
        var space = false
        for (c in name) {
            if (c.code < 32 || c in "™®/\\:*?\"<>|" || (!allowExtendedAscii && c.code in 126..255)) continue
            if (c.isWhitespace()) space = isNotEmpty() else {
                if (space) append(' ')
                append(c)
                space = false
            }
        }
    }.trimEnd('.', ' ')
    val suffix = if (IsoSplitFiles.isPartName(cleaned)) cleaned.substringBeforeLast('.').takeLast(4) + "." + cleaned.substringAfterLast('.')
        else cleaned.lastIndexOf('.').takeIf { it >= 0 }?.let { cleaned.substring(it) }.orEmpty()
    return cleaned.removeSuffix(suffix).trim(' ', '.').ifEmpty { "Untitled" } + suffix
}

enum class IsoWebmanTag(val token: String) {
    AUTO("[auto]"), ONLINE("[online]"), OFFLINE("[offline]"), GD("[gd]"), RAW("[raw]");

    companion object {
        fun parse(name: String) = entries.filterTo(linkedSetOf()) { name.contains(it.token, true) }

        fun format(title: String, titleId: String? = null, tags: Set<IsoWebmanTag> = parse(title)): String {
            var base = if (IsoSplitFiles.isPartName(title)) title.substringBeforeLast('.') else title
            if (base.endsWith(".iso", true)) base = base.dropLast(4)
            for (tag in entries) base = base.replace(tag.token, "", true)
            val id = titleId?.let { "[" + normalizedTitleId(it) + "]" }.orEmpty()
            if (id.isNotEmpty()) base = base.replace(id, "", true)
            return sanitizeWebmanName(listOf(base.trim(), id, entries.filter { it in tags }.joinToString(" ") { it.token })
                .filter { it.isNotBlank() }.joinToString(" ") + ".iso", true)
        }

        private fun retag(name: String, tags: Set<IsoWebmanTag>): String {
            val suffix = if (IsoSplitFiles.isPartName(name)) "." + name.substringAfterLast('.') else ""
            return format(name, tags = tags) + suffix
        }

        fun add(name: String, tag: IsoWebmanTag) = retag(name, parse(name) + tag)
        fun remove(name: String, tag: IsoWebmanTag) = retag(name, parse(name) - tag)
    }
}

internal fun bigPart(name: String) = name.length >= 6 && name.takeLast(6).startsWith(".666") &&
    name.takeLast(2).all { it in '0'..'9' }

internal fun part666(base: String, index: Int): String {
    require(index in 0..99)
    return base + ".666" + index.toString().padStart(2, '0')
}

fun validatePartSequence(parts: List<File>): List<File> {
    require(parts.size in 1..100)
    val first = parts.first()
    val big = bigPart(first.name)
    require(big || IsoSplitFiles.isPartName(first.name))
    if (big) checkLeaf(first.name.dropLast(6))
    parts.forEachIndexed { i, f ->
        checkSafePath(f)
        val expected = if (big) File(first.parentFile, part666(first.name.dropLast(6), i)) else IsoSplitFiles.partFile(first, i)
        require(f == expected && f.isFile && f.length() > 0 && f.length() <= first.length() &&
            (i == parts.lastIndex || f.length() == first.length())) { "Invalid part sequence" }
    }
    return parts
}

internal fun discover666(file: File): List<File> {
    checkSafePath(file)
    require(bigPart(file.name) && file.isFile)
    return validatePartSequence((0..99).map { File(file.parentFile, part666(file.name.dropLast(6), it)) }
        .filter { Files.exists(it.toPath(), NOFOLLOW_LINKS) })
}

internal class NewPartsSink(private val base: File, private val limit: Long, private val big: Boolean = false) : ChunkedOutputSink {
    private val sinks = mutableListOf<SingleFileOutputSink>()
    private var closed = false
    override val writtenFiles get() = sinks.map { it.file }
    override val writtenFileIdentities get() = sinks.flatMap { it.writtenFileIdentities.entries }.associate { it.toPair() }
    override var bytesWritten = 0L
        private set

    private fun part(i: Int) = if (big) File(base.parentFile, part666(base.name, i)) else IsoSplitFiles.partFile(base, i)

    init {
        require(limit > 0)
        checkSafePath(base)
        require((0..99).all { Files.notExists(part(it).toPath(), NOFOLLOW_LINKS) }) { "Part already exists" }
    }

    override fun preallocate(expectedBytes: Long) {
        require(expectedBytes <= 0 || (expectedBytes - 1) / limit < 100)
    }

    override fun write(data: ByteArray, offset: Int, length: Int) = writeDirect(ByteBuffer.wrap(data, offset, length))

    override fun writeDirect(buffer: ByteBuffer) {
        check(!closed)
        if (!buffer.hasRemaining() && sinks.isNotEmpty()) return
        do {
            val i = (bytesWritten / limit).toInt()
            if (i == sinks.size) sinks += newSink(part(i))
            val count = minOf(limit - bytesWritten % limit, buffer.remaining().toLong()).toInt()
            val slice = buffer.slice()
            slice.limit(count)
            sinks[i].writeDirect(slice)
            buffer.position(buffer.position() + count)
            bytesWritten += count
        } while (buffer.hasRemaining())
    }

    override fun seekAndPatch(offset: Long, data: ByteArray) {
        require(!closed && offset >= 0 && offset <= bytesWritten - data.size)
        var n = 0
        while (n < data.size) {
            val local = (offset + n) % limit
            val count = minOf(limit - local, (data.size - n).toLong()).toInt()
            sinks[((offset + n) / limit).toInt()].seekAndPatch(local, data.copyOfRange(n, n + count))
            n += count
        }
    }

    override fun close() {
        closed = true
        try { sinks.forEach { it.close() } } catch (t: Throwable) { deleteAllOutputs(); throw t }
    }

    override fun deleteAllOutputs() {
        closed = true
        sinks.forEach { it.deleteAllOutputs() }
    }
}

object BigFileSplitter {
    fun split(source: File, outputBase: File = source, maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
              cancellation: CancellationToken = CancellationToken.NONE): IsoOperationSummary {
        checkSafePath(source)
        require(source.isFile && maxPartBytes in 1..0xffffffffL && source.length() > maxPartBytes)
        val start = System.nanoTime()
        val sink = NewPartsSink(outputBase, maxPartBytes, true)
        val bytes = FileByteSource(source).use { Fat32Splitter.splitSource(it, source.name, sink, cancellation = cancellation) }
        return IsoOperationSummary(1, source.length(), sink.writtenFiles.size, bytes, (System.nanoTime() - start) / 1000000)
    }

    fun join(first: File, destination: File = File(first.parentFile, first.name.dropLast(6)),
             cancellation: CancellationToken = CancellationToken.NONE): IsoOperationSummary {
        val start = System.nanoTime()
        val parts = discover666(first)
        val bytes = MultiPartIsoSource(parts).use { Fat32Splitter.splitSource(it, first.name, newSink(destination), cancellation = cancellation) }
        return IsoOperationSummary(parts.size, parts.sumOf { it.length() }, 1, bytes, (System.nanoTime() - start) / 1000000)
    }
}

private val sidecarSuffixes = listOf(".dkey", ".key", ".SFO", ".PNG", ".PIC1.PNG", ".CONFIG", ".sbi", ".iso.CONFIG")

internal fun identity(file: File): Any {
    checkSafePath(file)
    val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    require(attrs.isRegularFile)
    return requireNotNull(attrs.fileKey())
}

fun renameWithSidecars(isoFile: File, newName: String): List<File> {
    checkSafePath(isoFile)
    checkLeaf(newName)
    require(newName == sanitizeWebmanName(newName, true))
    val base = IsoSplitFiles.normalizeBaseFile(isoFile.absoluteFile)
    val dir = requireNotNull(base.parentFile)
    val stem = base.nameWithoutExtension
    checkLeaf(stem)
    require(base.extension.equals("iso", true))
    val target = IsoSplitFiles.normalizeBaseFile(File(newName)).name.let { if (it.endsWith(".iso", true)) it.dropLast(4) else it }
    checkLeaf(target)
    val parts = if (IsoSplitFiles.isPartName(isoFile.name)) IsoSplitFiles.discoverParts(isoFile.absoluteFile) else listOf(base)
    require(parts.isNotEmpty() && isoFile.absoluteFile in parts)
    val siblings = requireNotNull(dir.listFiles())
    require(siblings.none { f -> sidecarSuffixes.any { f.name.equals(target + it, true) } })
    val sources = parts + siblings.filter { f -> sidecarSuffixes.any { f.name.equals(stem + it, true) } }
    require(sources.distinctBy { it.name.lowercase() }.size == sources.size)
    val moves = sources.map { Triple(it, File(dir, target + it.name.drop(stem.length)), identity(it)) }
    require(siblings.none { f -> f.name.equals("$target.iso", true) ||
        IsoSplitFiles.normalizeBaseFile(f).name.equals("$target.iso", true) ||
        moves.any { it.second.name.equals(f.name, true) } })
    fun moveWithoutOverwrite(src: File, dst: File, expectedKey: Any) {
        require(identity(src) == expectedKey)
        require(Files.notExists(dst.toPath(), NOFOLLOW_LINKS)) { "Target already exists" }
        try {
            Files.createLink(dst.toPath(), src.toPath())
            try {
                require(identity(dst) == expectedKey && identity(src) == expectedKey)
                Files.delete(src.toPath())
            } catch (t: Throwable) {
                runCatching { if (identity(dst) == expectedKey && identity(src) == expectedKey) Files.delete(dst.toPath()) }
                throw t
            }
        } catch (_: UnsupportedOperationException) {
            require(Files.notExists(dst.toPath(), NOFOLLOW_LINKS)) { "Target already exists" }
            Files.move(src.toPath(), dst.toPath())
        } catch (e: FileSystemException) {
            if (Files.exists(dst.toPath(), NOFOLLOW_LINKS)) throw e
            Files.move(src.toPath(), dst.toPath())
        }
    }
    val moved = mutableListOf<Triple<File, File, Any>>()
    try {
        for (move in moves) {
            val (from, to, key) = move
            moveWithoutOverwrite(from, to, key)
            moved += move
        }
    } catch (t: Throwable) {
        moved.asReversed().forEach { (from, to, key) ->
            runCatching {
                moveWithoutOverwrite(to, from, key)
            }.onFailure { t.addSuppressed(it) }
        }
        throw t
    }
    return moves.map { it.second }
}

fun exportSidecars(inspection: IsoInspection, isoFile: File, includePic1: Boolean = false,
                   includeTitleCover: Boolean = false, jpeg: ByteArray? = null, overwrite: Boolean = false): List<File> {
    checkSafePath(isoFile)
    val base = IsoSplitFiles.normalizeBaseFile(isoFile)
    checkLeaf(base.name)
    val stem = base.nameWithoutExtension
    checkLeaf(stem)
    val outputs = linkedMapOf<File, ByteArray>()
    fun add(name: String, data: ByteArray?) {
        if (data != null) outputs[File(base.parentFile, name)] = data
    }
    add("$stem.SFO", inspection.sfoBytes)
    add("$stem.PNG", inspection.icon0)
    if (includePic1) add("$stem.PIC1.PNG", inspection.pic1)
    if (includeTitleCover) {
        val id = normalizedTitleId(inspection.sfo?.titleId ?: inspection.discId)
        add("$id.PNG", inspection.icon0)
        add("$id.JPG", jpeg)
    }
    val existing = outputs.keys.filter { Files.exists(it.toPath(), NOFOLLOW_LINKS) }.associateWith(::identity)
    require(overwrite || existing.isEmpty()) { "Sidecar already exists" }
    val created = mutableListOf<SingleFileOutputSink>()
    val staged = linkedMapOf<File, SingleFileOutputSink>()
    try {
        outputs.forEach { (file, bytes) ->
            val sink = if (file in existing) {
                newSink(File(file.parentFile, ".sidecar-${UUID.randomUUID()}")).also { staged[file] = it }
            } else newSink(file)
            created += sink
            sink.use { it.write(bytes) }
        }
        for ((target, sink) in staged) {
            val tmp = sink.file
            require(identity(tmp) == sink.writtenFileIdentities.getValue(tmp).fileKey)
            require(identity(target) == existing.getValue(target))
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    } catch (t: Throwable) {
        created.forEach { it.deleteAllOutputs() }
        throw t
    }
    return outputs.keys.toList()
}
