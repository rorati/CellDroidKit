package dev.celldroid.core.crypto

import dev.celldroid.core.io.readBounded
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.zip.ZipArchiveTools
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32

enum class HashManifestKind(val extension: String, val label: String) {
    SFV("sfv", "CRC-32 (.sfv)"),
    MD5("md5", "MD5 (.md5)"),
    SHA1("sha1", "SHA-1 (.sha1)"),
    SHA256("sha256", "SHA-256 (.sha256)"),
    ;

    companion object {
        fun fromFileNameOrNull(name: String): HashManifestKind? = when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
            "sfv" -> SFV
            "md5" -> MD5
            "sha1" -> SHA1
            "sha256", "sha2" -> SHA256
            else -> null
        }
    }
}

data class HashManifestEntry(
    val relativePath: String,
    val expectedHex: String,
)

enum class BatchHashStatus {
    MATCH,
    MISMATCH,
    MISSING,
}

data class BatchHashEntryResult(
    val relativePath: String,
    val expectedHex: String,
    val actualHex: String?,
    val status: BatchHashStatus,
    val fileSizeBytes: Long,
)

data class BatchHashVerifyReport(
    val kind: HashManifestKind,
    val manifestFile: File,
    val results: List<BatchHashEntryResult>,
    val matchedCount: Int,
    val mismatchCount: Int,
    val missingCount: Int,
) {
    val allMatched: Boolean get() = results.isNotEmpty() && mismatchCount == 0 && missingCount == 0
}

data class MultiChecksumResult(
    val fileName: String,
    val sizeBytes: Long,
    val crc32Hex: String,
    val md5Hex: String,
    val sha1Hex: String,
    val sha256Hex: String,
)

/**
 * Verificador e gerador em lote de manifestos `.sfv` (CRC-32), `.md5`, `.sha1` e `.sha256` em streaming,
 * com proteção contra caminhos inseguros (`..`).
 */
object BatchHashVerifier {
    private const val MAX_TEXT_BYTES = 4 * 1024 * 1024
    private const val BUFFER_BYTES = 256 * 1024
    private val BSD_LINE_REGEX = Regex("^(MD5|SHA-?1|SHA-?256)\\s*\\((.+)\\)\\s*=\\s*([0-9A-Fa-f]{8,64})$")
    private val GNU_LINE_REGEX = Regex("^([0-9A-Fa-f]{8,64})\\s+\\*?(.+)$")
    private val SFV_LINE_REGEX = Regex("^(.+?)\\s+([0-9A-Fa-f]{8})$")

    fun parseManifestFile(manifestFile: File, forcedKind: HashManifestKind? = null): Pair<HashManifestKind, List<HashManifestEntry>> {
        if (!manifestFile.isFile) throw IOException("Arquivo de checksums não encontrado: ${manifestFile.name}")
        val kind = forcedKind ?: HashManifestKind.fromFileNameOrNull(manifestFile.name)
            ?: throw IllegalArgumentException("Extensão de manifesto não suportada: ${manifestFile.name}")
        val entries = parseManifestText(manifestFile.inputStream().use { it.readBounded(MAX_TEXT_BYTES).decodeToString() }, kind)
        return kind to entries
    }

    fun parseManifestText(text: String, kind: HashManifestKind): List<HashManifestEntry> {
        require(text.length <= MAX_TEXT_BYTES && text.toByteArray().size <= MAX_TEXT_BYTES) { "Texto excede o limite de 4 MiB" }
        val out = ArrayList<HashManifestEntry>()
        val expectedHexLen = expectedHexLength(kind)
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            when (kind) {
                HashManifestKind.SFV -> {
                    val m = SFV_LINE_REGEX.matchEntire(line)
                        ?: throw IllegalArgumentException("Linha SFV inválida: $line")
                    val path = ZipArchiveTools.sanitizeEntryPath(m.groupValues[1].trim())
                    out += HashManifestEntry(path, m.groupValues[2].lowercase(Locale.US))
                }
                HashManifestKind.MD5, HashManifestKind.SHA1, HashManifestKind.SHA256 -> {
                    val bsd = BSD_LINE_REGEX.matchEntire(line)
                    val gnu = if (bsd == null) GNU_LINE_REGEX.matchEntire(line) else null
                    val rawPath: String
                    val hex: String
                    if (bsd != null) {
                        require(bsd.groupValues[1].replace("-", "") == kind.name) { "Algoritmo divergente no manifesto" }
                        rawPath = bsd.groupValues[2].trim()
                        hex = bsd.groupValues[3].lowercase(Locale.US)
                    } else if (gnu != null) {
                        hex = gnu.groupValues[1].lowercase(Locale.US)
                        rawPath = gnu.groupValues[2].trim().removePrefix("*")
                    } else {
                        throw IllegalArgumentException("Linha de checksum inválida (${kind.label}): $line")
                    }
                    require(hex.length == expectedHexLen) {
                        "Comprimento inválido de digest para ${kind.label}: encontrado ${hex.length}, esperado $expectedHexLen"
                    }
                    out += HashManifestEntry(ZipArchiveTools.sanitizeEntryPath(rawPath), hex)
                }
            }
        }
        return out
    }

    fun verifyDirectory(
        manifestFile: File,
        baseDir: File = manifestFile.absoluteFile.parentFile ?: File("."),
        forcedKind: HashManifestKind? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): BatchHashVerifyReport {
        val (kind, entries) = parseManifestFile(manifestFile, forcedKind)
        val canonicalBase = baseDir.canonicalFile
        val results = ArrayList<BatchHashEntryResult>(entries.size)
        var matched = 0
        var mismatched = 0
        var missing = 0
        val totalBytes = entries.sumOf { entry ->
            val f = File(canonicalBase, entry.relativePath).canonicalFile
            if (isInside(canonicalBase, f) && f.isFile) f.length() else 0L
        }
        var processed = 0L

        for ((idx, entry) in entries.withIndex()) {
            cancellation.throwIfCancelled()
            val resolved = File(canonicalBase, entry.relativePath).canonicalFile
            if (!isInside(canonicalBase, resolved) || !resolved.isFile) {
                missing++
                results += BatchHashEntryResult(entry.relativePath, entry.expectedHex, null, BatchHashStatus.MISSING, 0L)
                continue
            }
            val actualHex = computeSingleDigest(resolved, kind, cancellation) { delta ->
                processed += delta
                listener?.onProgress(
                    TaskProgress(TaskStage.VERIFYING, processed, totalBytes, entry.relativePath, idx, entries.size),
                )
            }
            val ok = actualHex.equals(entry.expectedHex, ignoreCase = true)
            if (ok) matched++ else mismatched++
            results += BatchHashEntryResult(
                relativePath = entry.relativePath,
                expectedHex = entry.expectedHex,
                actualHex = actualHex,
                status = if (ok) BatchHashStatus.MATCH else BatchHashStatus.MISMATCH,
                fileSizeBytes = resolved.length(),
            )
        }
        return BatchHashVerifyReport(kind, manifestFile, results, matched, mismatched, missing)
    }

    fun generateManifest(
        files: List<File>,
        baseDir: File,
        outputFile: File,
        kind: HashManifestKind,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): List<HashManifestEntry> {
        require(files.isNotEmpty()) { "Informe ao menos um arquivo para gerar o manifesto ${kind.label}" }
        val basePath = baseDir.canonicalFile.toPath().normalize()
        val entries = ArrayList<HashManifestEntry>(files.size)
        val totalBytes = files.filter { it.isFile }.sumOf { it.length() }
        var processed = 0L

        val lines = ArrayList<String>(files.size)
        for ((idx, f) in files.withIndex()) {
            cancellation.throwIfCancelled()
            if (!f.isFile) throw IOException("Arquivo não encontrado para checksum: ${f.name}")
            val canon = f.canonicalFile.toPath().normalize()
            val rel = if (canon.startsWith(basePath)) {
                basePath.relativize(canon).toString().replace('\\', '/')
            } else {
                f.name
            }
            val cleanRel = ZipArchiveTools.sanitizeEntryPath(rel)
            val hex = computeSingleDigest(f, kind, cancellation) { delta ->
                processed += delta
                listener?.onProgress(
                    TaskProgress(TaskStage.VERIFYING, processed, totalBytes, cleanRel, idx, files.size),
                )
            }
            entries += HashManifestEntry(cleanRel, hex)
            lines += when (kind) {
                HashManifestKind.SFV -> "$cleanRel ${hex.uppercase(Locale.US)}"
                HashManifestKind.MD5, HashManifestKind.SHA1, HashManifestKind.SHA256 -> "$hex  $cleanRel"
            }
        }

        val dir = outputFile.absoluteFile.parentFile ?: throw IOException("Pasta de destino inválida")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Não foi possível criar pasta de destino")
        val tmp = File(dir, ".${outputFile.name}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write((lines.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            if (!tmp.renameTo(outputFile)) {
                if (outputFile.exists() && !outputFile.delete()) throw IOException("Não foi possível substituir ${outputFile.name}")
                if (!tmp.renameTo(outputFile)) throw IOException("Não foi possível gravar ${outputFile.name}")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        return entries
    }

    fun computeFileChecksums(
        file: File,
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): MultiChecksumResult {
        if (!file.isFile) throw IOException("Arquivo não encontrado: ${file.name}")
        val total = file.length()
        val crc = CRC32()
        val md5 = MessageDigest.getInstance("MD5")
        val sha1 = MessageDigest.getInstance("SHA-1")
        val sha256 = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        var done = 0L

        FileInputStream(file).use { fis ->
            while (true) {
                cancellation.throwIfCancelled()
                val n = fis.read(buffer)
                if (n <= 0) break
                crc.update(buffer, 0, n)
                md5.update(buffer, 0, n)
                sha1.update(buffer, 0, n)
                sha256.update(buffer, 0, n)
                done += n.toLong()
                listener?.onProgress(TaskProgress(TaskStage.VERIFYING, done, total, file.name))
            }
        }

        return MultiChecksumResult(
            fileName = file.name,
            sizeBytes = total,
            crc32Hex = "%08x".format(crc.value and 0xFFFFFFFFL),
            md5Hex = md5.digest().toLowerHex(),
            sha1Hex = sha1.digest().toLowerHex(),
            sha256Hex = sha256.digest().toLowerHex(),
        )
    }

    private fun computeSingleDigest(
        file: File,
        kind: HashManifestKind,
        cancellation: CancellationToken,
        onChunk: (Long) -> Unit,
    ): String {
        val buf = ByteArray(BUFFER_BYTES)
        if (kind == HashManifestKind.SFV) {
            val crc = CRC32()
            FileInputStream(file).use { fis ->
                while (true) {
                    cancellation.throwIfCancelled()
                    val n = fis.read(buf)
                    if (n <= 0) break
                    crc.update(buf, 0, n)
                    onChunk(n.toLong())
                }
            }
            return "%08x".format(crc.value and 0xFFFFFFFFL)
        }
        val alg = when (kind) {
            HashManifestKind.MD5 -> "MD5"
            HashManifestKind.SHA1 -> "SHA-1"
            HashManifestKind.SHA256 -> "SHA-256"
            HashManifestKind.SFV -> error("unreachable")
        }
        val md = MessageDigest.getInstance(alg)
        FileInputStream(file).use { fis ->
            while (true) {
                cancellation.throwIfCancelled()
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
                onChunk(n.toLong())
            }
        }
        return md.digest().toLowerHex()
    }

    private fun expectedHexLength(kind: HashManifestKind): Int = when (kind) {
        HashManifestKind.SFV -> 8
        HashManifestKind.MD5 -> 32
        HashManifestKind.SHA1 -> 40
        HashManifestKind.SHA256 -> 64
    }

    private fun isInside(canonicalBase: File, target: File): Boolean {
        val basePath = canonicalBase.path
        return target.path.startsWith(basePath + File.separator)
    }

    private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
