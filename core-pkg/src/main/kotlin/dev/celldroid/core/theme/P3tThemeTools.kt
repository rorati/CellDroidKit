package dev.celldroid.core.theme

import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.ExtractionTarget
import dev.celldroid.core.io.validSlice
import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PackResult
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.zip.ZipArchiveTools
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.DataFormatException
import java.util.zip.Inflater

data class P3tThemeMetadata(
    val name: String,
    val author: String = "",
    val version: String = "1.0",
    val genre: String = "",
    val comment: String = "",
    val url: String = "",
)

data class P3tAssetInfo(
    val name: String,
    val role: String,
    val kind: String,
    val sizeBytes: Int,
    val offsetInPayload: Int,
)

data class P3tInspectionResult(
    val fileName: String,
    val version: Int,
    val compressed: Boolean,
    val totalFileSizeBytes: Long,
    val metadata: P3tThemeMetadata,
    val assets: List<P3tAssetInfo>,
)

data class P3tExtractResult(
    val extractedFiles: Int,
    val totalBytesWritten: Long,
    val metadata: P3tThemeMetadata,
    val extractedPaths: List<String>,
)

/** Lê temas compilados no contêiner CXML P3TF, com compressão por recurso. */
object P3tThemeTools {
    private const val MAGIC = 0x50335446
    private const val HEADER_SIZE = 64
    private const val MAX_PAYLOAD_BYTES = 128 * 1024 * 1024
    private const val MAX_ASSETS = 4096
    private val png = byteArrayOf(0x89.toByte(), 80, 78, 71, 13, 10, 26, 10)
    private val pngEnd = byteArrayOf(0, 0, 0, 0, 73, 69, 78, 68, -82, 66, 96, -126)
    private val jpg = byteArrayOf(-1, -40, -1)
    private val jpgEnd = byteArrayOf(-1, -39)
    private val vag = "VAGp".toByteArray()
    private val gim = "MIG.".toByteArray()
    private val gimBe = ".GIM".toByteArray()

    private fun readTheme(file: File): ByteArray {
        if (!file.isFile) throw IOException("Arquivo de tema não encontrado")
        val size = file.length()
        require(size in HEADER_SIZE.toLong()..MAX_PAYLOAD_BYTES.toLong()) { "Tamanho do tema inválido" }
        val raw = ByteArray(size.toInt())
        java.io.DataInputStream(file.inputStream()).use { input ->
            input.readFully(raw)
            require(input.read() == -1) { "Tamanho do tema mudou durante a leitura" }
        }
        return raw
    }

    fun inspect(file: File): P3tInspectionResult = inspectBytes(readTheme(file), file.name)

    fun inspectBytes(raw: ByteArray, fileName: String = "theme.p3t"): P3tInspectionResult =
        parse(raw, fileName, CancellationToken.NONE).inspection

    fun buildThemeInstallerPkg(
        p3tFile: File,
        outputPkgFile: File,
        contentId: String = ContentIdGenerator.generate("THEM00001", p3tFile.nameWithoutExtension),
        finalized: Boolean = false,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): PackResult {
        cancellation.throwIfCancelled()
        require(p3tFile.extension.equals("p3t", true) && p3tFile.nameWithoutExtension.isNotBlank() &&
            p3tFile.name.none { it.isISOControl() || it == '\\' || it == ':' }) { "Nome de tema inválido" }
        require(p3tFile.canonicalFile != outputPkgFile.canonicalFile &&
            (!outputPkgFile.exists() || !java.nio.file.Files.isSameFile(p3tFile.toPath(), outputPkgFile.toPath()))) {
            "Escolha outro arquivo para o instalador"
        }
        val raw = readTheme(p3tFile)
        require(parse(raw, p3tFile.name, cancellation).structured) { "Estrutura de tema inválida para instalação" }
        val path = "dev_hdd0/theme/${p3tFile.nameWithoutExtension}.p3t"
        return PkgPacker().packEntries(
            listOf(PkgVirtualEntry.FromBytes(path, raw)), outputPkgFile,
            PackOptions(contentId = contentId, profile = FolderProfile.CUSTOM_PATH, contentType = 0x09, finalized = finalized),
            listener, cancellation,
        )
    }

    fun extract(
        p3tFile: File,
        outputDir: File,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): P3tExtractResult = extractToTarget(p3tFile, DirectoryExtractionTarget(outputDir), cancellation, listener)

    fun extractToTarget(
        p3tFile: File,
        target: ExtractionTarget,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): P3tExtractResult {
        cancellation.throwIfCancelled()
        val parsed = parse(readTheme(p3tFile), p3tFile.name, cancellation)
        val meta = parsed.inspection.metadata
        val extracted = parsed.assets
        val paths = ArrayList<String>(extracted.size)
        var totalWritten = 0L
        val totalExpected = extracted.sumOf { it.info.sizeBytes.toLong() }

        try {
            target.prepare(extracted.map { it.info.name to false }, includeManifest = false)
            for ((idx, item) in extracted.withIndex()) {
                cancellation.throwIfCancelled()
                val safeName = ZipArchiveTools.sanitizeEntryPath(item.info.name)
                target.openFile(safeName, item.info.sizeBytes.toLong()).use { handle ->
                    handle.writeFully(ByteBuffer.wrap(item.bytes, item.start, item.info.sizeBytes))
                }
                totalWritten += item.info.sizeBytes.toLong()
                paths += safeName
                listener?.onProgress(
                    TaskProgress(TaskStage.UNPACKING, totalWritten, totalExpected, safeName, idx + 1, extracted.size),
                )
            }
            return P3tExtractResult(extracted.size, totalWritten, meta, paths)
        } catch (t: Throwable) {
            target.cleanupPartial()
            throw t
        }
    }

    private data class PayloadAsset(val info: P3tAssetInfo, val bytes: ByteArray, val start: Int)
    private data class Theme(val inspection: P3tInspectionResult, val assets: List<PayloadAsset>, val structured: Boolean)

    private data class Table(val start: Int, val length: Int) {
        val end get() = start + length

        fun position(relative: Int, size: Int): Int {
            require(validSlice(relative.toLong(), size.toLong(), length.toLong())) { "Referência de tema inválida" }
            return start + relative
        }

        fun text(raw: ByteArray, relative: Int): String {
            val at = position(relative, 1)
            var stop = at
            while (stop < end && stop - at < 4096 && raw[stop].toInt() != 0) stop++
            require(stop < end && raw[stop].toInt() == 0) { "Texto de tema truncado" }
            return String(raw, at, stop - at, Charsets.UTF_8)
        }
    }

    private fun parse(raw: ByteArray, fileName: String, cancellation: CancellationToken): Theme {
        require(raw.size in HEADER_SIZE..MAX_PAYLOAD_BYTES) { "Tamanho do tema inválido" }
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        require(bb.getInt(0) == MAGIC) { "Assinatura P3TF ausente" }
        val version = bb.getInt(4)
        var lastEnd = HEADER_SIZE
        fun table(at: Int): Table {
            val start = bb.getInt(at)
            val size = bb.getInt(at + 4)
            require(validSlice(start.toLong(), size.toLong(), raw.size.toLong()) &&
                (size == 0 || start >= lastEnd)) { "Tabela do tema fora dos limites" }
            if (size > 0) lastEnd = start + size
            return Table(start, size)
        }
        val tree = table(8)
        val ids = table(16)
        val strings = table(24)
        table(32) // vetores inteiros
        table(40) // vetores de ponto flutuante
        val files = table(48)
        val info = mutableMapOf<String, String>()
        val assets = mutableListOf<PayloadAsset>()
        val names = hashSetOf<String>()
        var compressed = false
        var budget = MAX_PAYLOAD_BYTES
        fun add(data: ByteArray, start: Int, size: Int, offset: Int, role: String, id: String?, ext: String) {
            require(assets.size < MAX_ASSETS && size <= budget) { "Recursos do tema excedem o limite" }
            val stem = id?.take(96)?.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
                .orEmpty().ifBlank { "asset_${assets.size + 1}" }
            var name = "$stem.$ext"
            var index = assets.size
            while (!names.add(name.lowercase())) name = "${stem}_${++index}.$ext"
            val kind = if (ext == "jpg") "JPEG" else ext.uppercase()
            assets += PayloadAsset(P3tAssetInfo(name, role, kind, size, offset), data, start)
        }

        var cursor = tree.start
        var elements = 0
        var themeRoot = false
        var attributeBudget = 65_536
        while (cursor < tree.end) {
            cancellation.throwIfCancelled()
            require(++elements <= 16384 && tree.end - cursor >= 28) { "Árvore de tema inválida" }
            val element = strings.text(raw, bb.getInt(cursor))
            if (cursor == tree.start) themeRoot = element == "theme" || element == "p3t"
            val count = bb.getInt(cursor + 4)
            cursor += 28
            require(count in 0..minOf(256, (tree.end - cursor) / 16)) { "Atributos de tema inválidos" }
            attributeBudget -= count
            require(attributeBudget >= 0) { "Excesso de atributos no tema" }
            var id: String? = null
            val references = mutableListOf<Triple<String, Int, Int>>()
            repeat(count) {
                val key = strings.text(raw, bb.getInt(cursor))
                val type = bb.getInt(cursor + 4)
                val value = bb.getInt(cursor + 8)
                val size = bb.getInt(cursor + 12)
                when (type) {
                    3 -> if (element == "info" && key in metadataKeys) info[key] = strings.text(raw, value)
                    6 -> if (size != 0) references += Triple(key, files.position(value, size), size)
                    7 -> {
                        ids.position(value, 5) // referência da árvore seguida do ID terminado em zero
                        id = ids.text(raw, value + 4)
                    }
                }
                cursor += 16
            }
            for ((key, start, length) in references) {
                cancellation.throwIfCancelled()
                val zipped = looksLikeZlib(raw, start, length)
                val data = if (zipped) inflate(raw, start, length, budget, cancellation) else raw
                compressed = compressed || zipped
                val at = if (zipped) 0 else start
                val size = if (zipped) data.size else length
                require(size <= budget) { "Recursos do tema excedem o limite" }
                val ext = extension(data, at, at + size)
                if (ext != null) {
                    add(data, at, size, start - HEADER_SIZE, element, id ?: key, ext)
                }
                budget -= size
            }
        }
        val structured = themeRoot && version > 0 && assets.isNotEmpty()
        if (assets.isEmpty()) {
            val start = if (files.length > 0) files.start else HEADER_SIZE
            val length = if (files.length > 0) files.length else raw.size - start
            val zipped = looksLikeZlib(raw, start, length)
            val data = if (zipped) inflate(raw, start, length, budget, cancellation) else raw
            compressed = compressed || zipped
            val at = if (zipped) 0 else start
            scan(data, at, if (zipped) data.size else start + length, cancellation) { pos, size, ext ->
                add(data, pos, size, start - HEADER_SIZE + pos - at, "recurso", null, ext)
                budget -= size
            }
        }
        require(assets.isNotEmpty()) { "Nenhum recurso reconhecido no tema" }
        val metadata = P3tThemeMetadata(
            info["name"] ?: fileName.substringBeforeLast('.'), info["author"].orEmpty(),
            info["version"] ?: "1.0", info["genre"].orEmpty(), info["comment"].orEmpty(), info["url"].orEmpty(),
        )
        return Theme(P3tInspectionResult(fileName, version, compressed, raw.size.toLong(), metadata, assets.map { it.info }),
            assets, structured)
    }

    private val metadataKeys = setOf("name", "author", "version", "genre", "comment", "url")

    private fun matches(data: ByteArray, pos: Int, end: Int, magic: ByteArray): Boolean =
        magic.size <= end - pos && magic.indices.all { data[pos + it] == magic[it] }

    private fun extension(data: ByteArray, pos: Int, end: Int): String? = when {
        matches(data, pos, end, png) -> "png"
        matches(data, pos, end, jpg) -> "jpg"
        matches(data, pos, end, gim) || matches(data, pos, end, gimBe) -> "gim"
        matches(data, pos, end, vag) -> "vag"
        else -> null
    }

    /** Varredura linear. Uma assinatura sem terminador não reinicia buscas até o fim do arquivo. */
    private fun scan(
        data: ByteArray, start: Int, end: Int, cancellation: CancellationToken,
        found: (Int, Int, String) -> Unit,
    ) {
        val bb = ByteBuffer.wrap(data)
        var pos = start
        val unterminated = hashSetOf<String>()
        while (pos < end) {
            if (pos and 0xffff == 0) cancellation.throwIfCancelled()
            val ext = extension(data, pos, end)
            if (ext == null || ext in unterminated) {
                pos++
                continue
            }
            val size = when (ext) {
                "png", "jpg" -> {
                    val marker = if (ext == "png") pngEnd else jpgEnd
                    var stop = pos + if (ext == "png") png.size else jpg.size
                    while (stop <= end - marker.size && !matches(data, stop, end, marker)) stop++
                    if (stop > end - marker.size) {
                        unterminated += ext
                        0L
                    } else (stop + marker.size - pos).toLong()
                }
                "vag" -> if (end - pos >= 48) {
                    48L + (bb.order(ByteOrder.BIG_ENDIAN).getInt(pos + 12).toLong() and 0xffffffffL)
                } else 0L
                else -> if (end - pos >= 32) {
                    val order = if (data[pos] == 'M'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
                    16L + (bb.order(order).getInt(pos + 20).toLong() and 0xffffffffL)
                } else 0L
            }
            if (size > 0 && (ext != "gim" || size >= 32) && validSlice(pos.toLong(), size, end.toLong())) {
                found(pos, size.toInt(), ext)
                pos += size.toInt()
            } else pos++
        }
    }

    private fun looksLikeZlib(data: ByteArray, start: Int, length: Int): Boolean {
        if (length < 2) return false
        val cmf = data[start].toInt() and 0xff
        val flags = data[start + 1].toInt() and 0xff
        return cmf and 15 == 8 && cmf <= 0x78 && (cmf * 256 + flags) % 31 == 0
    }

    private fun inflate(data: ByteArray, start: Int, size: Int, budget: Int, cancellation: CancellationToken): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(data, start, size)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(32 * 1024)
            while (!inflater.finished()) {
                cancellation.throwIfCancelled()
                val n = inflater.inflate(buf)
                require(n > 0 || inflater.finished()) { "Fluxo de tema truncado" }
                require(n <= budget - out.size()) { "Tema descomprimido excede o limite" }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } catch (e: DataFormatException) {
            throw IllegalArgumentException("Recurso de tema corrompido", e)
        } finally {
            inflater.end()
        }
    }
}
