package dev.celldroid.downloads

import dev.celldroid.api.ModuleServicesV2
import dev.celldroid.core.updates.TitleUpdatePackage
import dev.celldroid.core.updates.UpdateVerifyResult
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Abstração de transporte HTTP em streaming compatível com [ModuleServicesV2.streamHttp]. */
interface HttpStreamClient {
    suspend fun <T> stream(
        url: String,
        headers: Map<String, String>,
        allowHttpsPromotion: Boolean,
        consume: suspend (status: Int, headers: Map<String, String>, body: InputStream) -> T,
    ): T
}

class RetryableHttpStatusException(val status: Int) : IOException("HTTP $status")

/**
 * Executor reutilizável de tentativas automáticas para falhas transitórias de rede/HTTP
 * (`IOException` e códigos 408, 429, 500, 502, 503, 504) com backoff exponencial linear.
 * Nunca engole [CancellationException] nem repete falhas de política/segurança.
 */
object HttpRetryExecutor {
    val RETRYABLE_HTTP_STATUSES: Set<Int> = setOf(408, 429, 500, 502, 503, 504)

    suspend fun <T> execute(
        maxAttempts: Int = 3,
        retryDelayMs: Long = 250L,
        block: suspend (attempt: Int) -> T,
    ): T {
        val capped = maxAttempts.coerceIn(1, 5)
        var lastError: Exception? = null
        for (attempt in 1..capped) {
            try {
                return block(attempt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                throw e
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (e: RetryableHttpStatusException) {
                lastError = e
                if (attempt >= capped) throw e
                if (retryDelayMs > 0L) delay(retryDelayMs * attempt)
            } catch (e: IOException) {
                lastError = e
                if (attempt >= capped) throw e
                if (retryDelayMs > 0L) delay(retryDelayMs * attempt)
            }
        }
        throw lastError ?: IOException("Retry exhausted")
    }
}

class ModuleServicesHttpClient(
    private val services: ModuleServicesV2?,
) : HttpStreamClient {
    override suspend fun <T> stream(
        url: String,
        headers: Map<String, String>,
        allowHttpsPromotion: Boolean,
        consume: suspend (status: Int, headers: Map<String, String>, body: InputStream) -> T,
    ): T {
        val services = services ?: throw IOException("ModuleServicesV2 streamHttp unavailable")
        val safeHeaders = headers.filterKeys { key ->
            key.lowercase(Locale.ROOT) in ALLOWED_REQUEST_HEADERS
        }
        return try {
            services.streamHttp(url, safeHeaders) { status, rawHeaders, body ->
                val lowerHeaders = rawHeaders.entries.associate { (k, v) -> k.lowercase(Locale.ROOT) to v }
                consume(status, lowerHeaders, body)
            }
        } catch (e: IllegalArgumentException) {
            if (allowHttpsPromotion && url.startsWith("http://", ignoreCase = true)) {
                val promoted = "https://" + url.substring("http://".length)
                services.streamHttp(promoted, safeHeaders) { status, rawHeaders, body ->
                    val lowerHeaders = rawHeaders.entries.associate { (k, v) -> k.lowercase(Locale.ROOT) to v }
                    consume(status, lowerHeaders, body)
                }
            } else {
                throw e
            }
        }
    }

    companion object {
        private val ALLOWED_REQUEST_HEADERS = setOf(
            "range",
            "if-range",
            "if-modified-since",
            "if-none-match",
            "user-agent",
            "accept",
            "accept-encoding",
        )
    }
}

/** Provedor de espaço livre em disco (injetável para testes determinísticos de falta de espaço). */
fun interface UsableSpaceProvider {
    fun usableBytes(directory: File): Long
}

/** Estratégia de gravação final no destino (injetável para testes de falha e rollback de backup). */
fun interface FileCommitStrategy {
    fun commitFile(stagedSource: File, targetFile: File)
}

object DefaultFileCommitStrategy : FileCommitStrategy {
    override fun commitFile(stagedSource: File, targetFile: File) {
        val parent = targetFile.parentFile ?: throw IOException("Missing target parent directory")
        Files.createDirectories(parent.toPath())
        val tempSibling = File(parent, ".commit-${UUID.randomUUID()}.tmp")
        try {
            copyFileVerified(stagedSource, tempSibling)
            try {
                Files.move(
                    tempSibling.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: IOException) {
                Files.move(
                    tempSibling.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            if (tempSibling.exists()) tempSibling.delete()
        }
    }

    internal fun copyFileVerified(source: File, destination: File) {
        val buf = ByteArray(64 * 1024)
        var copied = 0L
        FileInputStream(source).use { input ->
            FileOutputStream(destination, false).use { output ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    copied += n
                }
                output.flush()
                runCatching { output.fd.sync() }
            }
        }
        if (copied != source.length() || destination.length() != source.length()) {
            throw IOException("Incomplete copy while committing file")
        }
    }
}

/** Gerencia e valida subdiretórios isolados dentro do diretório de saída do módulo. */
class ModuleWorkspacePaths(baseOutputDir: File) {
    val rootDir: File = baseOutputDir.also { Files.createDirectories(it.toPath()) }.canonicalFile
    val downloadsDir: File = ensureSafeDir("downloads")
    val stateDir: File = ensureSafeDir(".downloads-state")
    val stagingDir: File = ensureSafeSubDir(stateDir, "staging")
    val backupsDir: File = ensureSafeSubDir(stateDir, "backups")

    private fun ensureSafeDir(childName: String): File = ensureSafeSubDir(rootDir, childName)

    private fun ensureSafeSubDir(parent: File, childName: String): File {
        val candidate = File(parent, childName)
        if (Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(candidate.toPath())) {
            throw SecurityException("Symbolic link rejected: $childName")
        }
        Files.createDirectories(candidate.toPath())
        val canonical = candidate.canonicalFile
        requireInsideRoot(canonical)
        return canonical
    }

    fun resolveDownloadTarget(fileName: String): File {
        val safeName = SafeFileNames.sanitize(fileName)
        return resolveChildInside(downloadsDir, safeName)
    }

    fun resolveUniqueDownloadTarget(fileName: String): File {
        val safeName = SafeFileNames.sanitize(fileName)
        val initial = resolveChildInside(downloadsDir, safeName)
        if (!initial.exists()) return initial
        val dot = safeName.lastIndexOf('.')
        val stem = if (dot > 0) safeName.substring(0, dot) else safeName
        val ext = if (dot > 0) safeName.substring(dot) else ""
        for (counter in 2..999) {
            val candidateName = SafeFileNames.sanitize("$stem ($counter)$ext")
            val candidate = resolveChildInside(downloadsDir, candidateName)
            if (!candidate.exists()) return candidate
        }
        return resolveChildInside(downloadsDir, "${stem}_${System.currentTimeMillis()}$ext")
    }

    fun resolveStagingFile(name: String): File = resolveChildInside(stagingDir, SafeFileNames.sanitize(name, defaultExt = ".part"))

    fun resolveBackupFile(originalName: String, timestampMillis: Long): File {
        val safe = SafeFileNames.sanitize("$originalName.$timestampMillis.bak", defaultExt = ".bak")
        return resolveChildInside(backupsDir, safe)
    }

    fun resolveStateFile(name: String): File = resolveChildInside(stateDir, SafeFileNames.sanitize(name, defaultExt = ".json"))

    fun requireInsideRoot(file: File) {
        val rootPath = rootDir.path
        val targetPath = file.canonicalFile.path
        if (targetPath != rootPath && !targetPath.startsWith(rootPath + File.separator)) {
            throw SecurityException("Path escapes module workspace")
        }
        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(file.toPath())) {
            throw SecurityException("Symbolic link rejected")
        }
    }

    private fun resolveChildInside(parentCanonical: File, safeChildName: String): File {
        require(safeChildName.isNotBlank() && '/' !in safeChildName && '\\' !in safeChildName && safeChildName != "..")
        val raw = File(parentCanonical, safeChildName)
        if (Files.exists(raw.toPath(), LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(raw.toPath())) {
            throw SecurityException("Symbolic link target rejected")
        }
        val canonical = raw.canonicalFile
        val parentPath = parentCanonical.path
        if (!canonical.path.startsWith(parentPath + File.separator)) {
            throw SecurityException("Resolved file escapes directory")
        }
        requireInsideRoot(canonical)
        return canonical
    }
}

data class FileVerificationOutcome(
    val ok: Boolean,
    val errorCode: TransferErrorCode? = null,
    val verifiedHashSummary: String? = null,
    val sha256Hex: String = "",
    val fullSha1Hex: String = "",
    val updateVerifyResult: UpdateVerifyResult? = null,
)

/**
 * Verificação em streaming (memória constante) de hashes SHA-256, SHA-1 completo,
 * SHA-1 oficial de atualização (`size - 32` bytes -> [UpdateVerifyResult]) e geometria estrutural `.pkg`.
 */
object PackageFileVerifier {
    private const val STREAM_BUFFER_SIZE = 64 * 1024
    private const val UPDATE_TRAILER_BYTES = 32L
    private const val PKG_MAGIC_BE = 0x7F504B47
    private const val PKG_HEADER_SIZE = 0xC0

    fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().toHexLower()
    }

    fun verifyFile(
        file: File,
        targetFileName: String,
        expectedTotalBytes: Long,
        verification: ExpectedVerification?,
        checkCancelled: () -> Unit = {},
    ): FileVerificationOutcome {
        if (!file.isFile) {
            return FileVerificationOutcome(ok = false, errorCode = TransferErrorCode.INCOMPLETE_FILE)
        }
        val actualLen = file.length()
        if (actualLen <= 0L) {
            return FileVerificationOutcome(ok = false, errorCode = TransferErrorCode.INCOMPLETE_FILE)
        }
        if (expectedTotalBytes > 0L && actualLen < expectedTotalBytes) {
            return FileVerificationOutcome(ok = false, errorCode = TransferErrorCode.INCOMPLETE_FILE)
        }
        if (expectedTotalBytes > 0L && actualLen > expectedTotalBytes) {
            return FileVerificationOutcome(ok = false, errorCode = TransferErrorCode.CONTENT_VERIFICATION_FAILED)
        }
        if (verification != null && verification.expectedSizeBytes > 0L && actualLen != verification.expectedSizeBytes) {
            val code = if (actualLen < verification.expectedSizeBytes) {
                TransferErrorCode.INCOMPLETE_FILE
            } else {
                TransferErrorCode.CONTENT_VERIFICATION_FAILED
            }
            return FileVerificationOutcome(ok = false, errorCode = code)
        }

        // Validação estrutural quando o arquivo de destino é um pacote .pkg
        if (targetFileName.endsWith(".pkg", ignoreCase = true)) {
            val pkgCheckError = validatePkgHeaderGeometry(file, actualLen)
            if (pkgCheckError != null) {
                return FileVerificationOutcome(ok = false, errorCode = pkgCheckError)
            }
        }

        val sha256 = MessageDigest.getInstance("SHA-256")
        val fullSha1 = MessageDigest.getInstance("SHA-1")
        val bodySha1 = if (verification?.algorithm == HashAlgorithm.UPDATE_BODY_SHA1 ||
            verification?.secondaryVerification?.algorithm == HashAlgorithm.UPDATE_BODY_SHA1
        ) {
            MessageDigest.getInstance("SHA-1")
        } else {
            null
        }
        val bodyLimit = (actualLen - UPDATE_TRAILER_BYTES).coerceAtLeast(0L)
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        var processed = 0L

        FileInputStream(file).use { input ->
            while (true) {
                checkCancelled()
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                sha256.update(buffer, 0, read)
                fullSha1.update(buffer, 0, read)
                if (bodySha1 != null) {
                    val rem = (bodyLimit - processed).coerceAtLeast(0L)
                    if (rem > 0L) {
                        bodySha1.update(buffer, 0, minOf(read.toLong(), rem).toInt())
                    }
                }
                processed += read
            }
        }

        val sha256Hex = sha256.digest().toHexLower()
        val fullSha1Hex = fullSha1.digest().toHexLower()
        val bodySha1Hex = bodySha1?.digest()?.toHexLower()

        if (verification == null) {
            return FileVerificationOutcome(
                ok = true,
                verifiedHashSummary = "SHA-256: $sha256Hex",
                sha256Hex = sha256Hex,
                fullSha1Hex = fullSha1Hex,
            )
        }

        val primary = evaluateSingleVerification(
            file = file,
            actualLen = actualLen,
            expected = verification,
            sha256Hex = sha256Hex,
            fullSha1Hex = fullSha1Hex,
            bodySha1Hex = bodySha1Hex,
        )
        if (!primary.ok) return primary

        val secondary = verification.secondaryVerification ?: return primary
        if (secondary.expectedSizeBytes > 0L && actualLen != secondary.expectedSizeBytes) {
            val code = if (actualLen < secondary.expectedSizeBytes) {
                TransferErrorCode.INCOMPLETE_FILE
            } else {
                TransferErrorCode.CONTENT_VERIFICATION_FAILED
            }
            return FileVerificationOutcome(
                ok = false,
                errorCode = code,
                sha256Hex = sha256Hex,
                fullSha1Hex = fullSha1Hex,
            )
        }
        val secondaryOutcome = evaluateSingleVerification(
            file = file,
            actualLen = actualLen,
            expected = secondary,
            sha256Hex = sha256Hex,
            fullSha1Hex = fullSha1Hex,
            bodySha1Hex = bodySha1Hex,
        )
        if (!secondaryOutcome.ok) return secondaryOutcome

        val combinedSummary = listOfNotNull(primary.verifiedHashSummary, secondaryOutcome.verifiedHashSummary)
            .joinToString(" + ")
        return FileVerificationOutcome(
            ok = true,
            verifiedHashSummary = combinedSummary,
            sha256Hex = sha256Hex,
            fullSha1Hex = fullSha1Hex,
            updateVerifyResult = primary.updateVerifyResult ?: secondaryOutcome.updateVerifyResult,
        )
    }

    private fun evaluateSingleVerification(
        file: File,
        actualLen: Long,
        expected: ExpectedVerification,
        sha256Hex: String,
        fullSha1Hex: String,
        bodySha1Hex: String?,
    ): FileVerificationOutcome {
        val expectedHex = expected.hexDigest.trim().lowercase(Locale.ROOT)
        return when (expected.algorithm) {
            HashAlgorithm.SHA256 -> {
                if (sha256Hex == expectedHex) {
                    FileVerificationOutcome(
                        ok = true,
                        verifiedHashSummary = "SHA-256: $sha256Hex",
                        sha256Hex = sha256Hex,
                        fullSha1Hex = fullSha1Hex,
                    )
                } else {
                    FileVerificationOutcome(
                        ok = false,
                        errorCode = TransferErrorCode.CONTENT_VERIFICATION_FAILED,
                        sha256Hex = sha256Hex,
                        fullSha1Hex = fullSha1Hex,
                    )
                }
            }
            HashAlgorithm.SHA1 -> {
                if (fullSha1Hex == expectedHex) {
                    FileVerificationOutcome(
                        ok = true,
                        verifiedHashSummary = "SHA-1: $fullSha1Hex",
                        sha256Hex = sha256Hex,
                        fullSha1Hex = fullSha1Hex,
                    )
                } else {
                    FileVerificationOutcome(
                        ok = false,
                        errorCode = TransferErrorCode.CONTENT_VERIFICATION_FAILED,
                        sha256Hex = sha256Hex,
                        fullSha1Hex = fullSha1Hex,
                    )
                }
            }
            HashAlgorithm.UPDATE_BODY_SHA1 -> {
                val bodyHex = bodySha1Hex.orEmpty()
                val expectedSize = expected.expectedSizeBytes
                val updateResult = UpdateVerifyResult(
                    file = file,
                    expectedSizeBytes = if (expectedSize > 0L) expectedSize else actualLen,
                    actualSizeBytes = actualLen,
                    expectedSha1 = expectedHex,
                    actualBodySha1 = bodyHex,
                    actualFullSha1 = fullSha1Hex,
                    sizeMatches = expectedSize <= 0L || actualLen == expectedSize,
                    sha1Matches = expectedHex.isNotEmpty() && bodyHex == expectedHex,
                )
                if (updateResult.valid) {
                    FileVerificationOutcome(
                        ok = true,
                        verifiedHashSummary = "SHA-1 (patch): $bodyHex",
                        sha256Hex = sha256Hex,
                        fullSha1Hex = fullSha1Hex,
                        updateVerifyResult = updateResult,
                    )
                } else {
                    FileVerificationOutcome(
                        ok = false,
                        errorCode = if (!updateResult.sizeMatches && actualLen < expectedSize) {
                            TransferErrorCode.INCOMPLETE_FILE
                        } else {
                            TransferErrorCode.CONTENT_VERIFICATION_FAILED
                        },
                        sha256Hex = sha256Hex,
                        fullSha1Hex = fullSha1Hex,
                        updateVerifyResult = updateResult,
                    )
                }
            }
        }
    }

    /** Constrói um arquivo `.pkg` sintético estruturalmente válido (útil também para verificação e testes). */
    fun validatePkgHeaderGeometry(file: File, actualLen: Long): TransferErrorCode? {
        if (actualLen < PKG_HEADER_SIZE) {
            return TransferErrorCode.INCOMPLETE_FILE
        }
        val header = ByteArray(PKG_HEADER_SIZE)
        FileInputStream(file).use { fis ->
            var off = 0
            while (off < PKG_HEADER_SIZE) {
                val n = fis.read(header, off, PKG_HEADER_SIZE - off)
                if (n < 0) return TransferErrorCode.INCOMPLETE_FILE
                off += n
            }
        }
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        if (bb.getInt(0) != PKG_MAGIC_BE) {
            return TransferErrorCode.CONTENT_VERIFICATION_FAILED
        }
        val metadataOffset = bb.getInt(0x08)
        val metadataCount = bb.getInt(0x0C)
        val itemCount = bb.getInt(0x14)
        val totalSize = bb.getLong(0x18)
        val dataOffset = bb.getLong(0x20)
        val dataSize = bb.getLong(0x28)
        if (metadataOffset < PKG_HEADER_SIZE || metadataCount !in 0..1024 || itemCount < 0 ||
            dataOffset < metadataOffset || dataSize < 0L || totalSize <= 0L || dataOffset + dataSize > totalSize
        ) {
            return TransferErrorCode.CONTENT_VERIFICATION_FAILED
        }
        return when {
            actualLen < totalSize -> TransferErrorCode.INCOMPLETE_FILE
            actualLen > totalSize -> TransferErrorCode.CONTENT_VERIFICATION_FAILED
            else -> null
        }
    }

    private fun ByteArray.toHexLower(): String =
        joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
}

/** Persistência atômica em disco para a fila de transferências e para as fontes públicas salvas. */
class TransferQueuePersistence(
    private val workspace: ModuleWorkspacePaths,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val queueFile: File = workspace.resolveStateFile("queue-v1.json")
    private val sourcesFile: File = workspace.resolveStateFile("sources-v1.json")

    @Synchronized
    fun loadQueue(): List<TransferQueueItem> {
        if (!queueFile.isFile) return emptyList()
        val raw = runCatching { queueFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return emptyList()
        val decoded = runCatching {
            json.decodeFromString(ListSerializer(TransferQueueItem.serializer()), raw)
        }.getOrDefault(emptyList())
        return decoded.map { item ->
            if (item.status == TransferStatus.DOWNLOADING || item.status == TransferStatus.VERIFYING) {
                item.copy(status = TransferStatus.PAUSED, speedBytesPerSec = 0L)
            } else {
                item.copy(speedBytesPerSec = 0L)
            }
        }
    }

    @Synchronized
    fun saveQueue(items: List<TransferQueueItem>) {
        val serialized = json.encodeToString(ListSerializer(TransferQueueItem.serializer()), items)
        writeTextAtomically(queueFile, serialized)
    }

    @Synchronized
    fun loadSavedSources(): List<SavedCatalogSource> {
        if (!sourcesFile.isFile) return emptyList()
        val raw = runCatching { sourcesFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(SavedCatalogSource.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveSources(sources: List<SavedCatalogSource>) {
        val serialized = json.encodeToString(ListSerializer(SavedCatalogSource.serializer()), sources)
        writeTextAtomically(sourcesFile, serialized)
    }

    private fun writeTextAtomically(target: File, content: String) {
        val temp = workspace.resolveStateFile(".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp, false).use { out ->
                out.write(content.toByteArray(StandardCharsets.UTF_8))
                out.flush()
                runCatching { out.fd.sync() }
            }
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: IOException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}

sealed class EnqueueOutcome {
    data class Added(val item: TransferQueueItem) : EnqueueOutcome()
    data class Duplicate(val existing: TransferQueueItem) : EnqueueOutcome()
    data class Unauthorized(val reason: TransferErrorCode = TransferErrorCode.UNAUTHORIZED_CONTENT) : EnqueueOutcome()
}

/**
 * Motor resiliente da fila de transferências:
 * - Fila persistente compartilhada entre Downloads e Atualizações de jogos;
 * - Retomada parcial HTTP (`Range`), fallback limpo quando o servidor não suporta `Range`,
 *   e bloqueio de concatenação quando o arquivo remoto mudou durante a pausa (`ETag`/`Last-Modified`/`Content-Range`);
 * - Tentativas automáticas limitadas com backoff em perda de rede;
 * - Verificação de espaço livre, hash criptográfico e estrutura `.pkg`;
 * - Confirmação antes de sobrescrever arquivo existente, backup verificável por SHA-256 e rollback automático em falha.
 */
class DownloadQueueEngine(
    val workspace: ModuleWorkspacePaths,
    private val persistence: TransferQueuePersistence,
    private val httpClient: HttpStreamClient,
    private val usableSpaceProvider: UsableSpaceProvider = UsableSpaceProvider { dir -> dir.usableSpace },
    private val commitStrategy: FileCommitStrategy = DefaultFileCommitStrategy,
    private val clock: () -> Long = System::currentTimeMillis,
    private val retryDelayMs: Long = 250L,
    private val lock: Any = Any(),
    private val onStateChanged: (List<TransferQueueItem>) -> Unit = {},
) {
    private val items = ArrayList<TransferQueueItem>(persistence.loadQueue())
    private val itemSignals = ConcurrentHashMap<String, ItemSignal>()

    private enum class ItemSignal { PAUSE, CANCEL }

    fun snapshot(): List<TransferQueueItem> = synchronized(lock) { items.toList() }

    suspend fun probeDirectLink(rawUrl: String): DirectLinkProbeResult {
        val url = rawUrl.trim()
        require(AuthorizedContentPolicy.isAuthorizedDownloadUrl(url)) { "Unauthorized URL" }
        return HttpRetryExecutor.execute(maxAttempts = 3, retryDelayMs = retryDelayMs) {
            httpClient.stream(
                url = url,
                headers = mapOf("Range" to "bytes=0-0"),
                allowHttpsPromotion = false,
            ) { status, headers, _ ->
                if (status in HttpRetryExecutor.RETRYABLE_HTTP_STATUSES) {
                    throw RetryableHttpStatusException(status)
                }
                if (status !in 200..299 && status != 206) {
                    throw IOException("HTTP $status")
                }
                val contentRange = headers["content-range"].orEmpty()
                val rangeMatch = DownloadsRegexCatalog.CONTENT_RANGE_REGEX.matchEntire(contentRange.trim())
                val totalFromRange = rangeMatch?.groupValues?.getOrNull(3)?.takeIf { it != "*" }?.toLongOrNull()
                val contentLength = headers["content-length"]?.trim()?.toLongOrNull()
                val resolvedSize = when {
                    status == 206 && totalFromRange != null -> totalFromRange
                    status != 206 && contentLength != null && contentLength >= 0L -> contentLength
                    else -> -1L
                }
                val acceptRanges = headers["accept-ranges"]?.lowercase(Locale.ROOT).orEmpty()
                val resumeCap = when {
                    status == 206 || "bytes" in acceptRanges -> ResumeCapability.SUPPORTED
                    "none" in acceptRanges || status == 200 -> ResumeCapability.UNSUPPORTED
                    else -> ResumeCapability.UNKNOWN
                }
                val fileName = SafeFileNames.extractFromUrlAndHeaders(url, headers)
                DirectLinkProbeResult(
                    url = url,
                    resolvedFileName = fileName,
                    sizeBytes = resolvedSize,
                    resumeCapability = resumeCap,
                    etag = cleanValidator(headers["etag"]),
                    lastModified = headers["last-modified"]?.trim()?.takeIf { it.isNotEmpty() },
                    contentType = headers["content-type"]?.trim()?.takeIf { it.isNotEmpty() },
                )
            }
        }
    }

    suspend fun checkHttpsAvailability(rawUrl: String): SourceHttpsCheckResult {
        val trimmed = rawUrl.trim()
        val upgraded = trimmed.startsWith("http://", ignoreCase = true)
        val candidate = if (upgraded) "https://" + trimmed.substring("http://".length) else trimmed
        val eval = AuthorizedContentPolicy.evaluateDownloadUrl(candidate)
        if (!eval.allowed) {
            return SourceHttpsCheckResult(
                testedUrl = candidate,
                upgradedFromHttp = upgraded,
                available = false,
                errorDetail = eval.reason?.name,
                redirectBlockedReason = eval.reason,
            )
        }
        return try {
            val status = HttpRetryExecutor.execute(maxAttempts = 3, retryDelayMs = retryDelayMs) {
                var current = candidate
                val visited = LinkedHashSet<String>()
                for (hop in 0..AuthorizedContentPolicy.MAX_REDIRECT_HOPS) {
                    visited += current
                    val result = httpClient.stream(
                        url = current,
                        headers = mapOf("Range" to "bytes=0-0"),
                        allowHttpsPromotion = false,
                    ) { code, headers, _ ->
                        code to headers["location"]
                    }
                    val code = result.first
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val redirectCheck = AuthorizedContentPolicy.validateRedirect(
                            currentUrl = current,
                            locationHeader = result.second,
                            allowVerifiedUpdateHttp = false,
                            visitedUrls = visited,
                            hop = hop,
                        )
                        if (!redirectCheck.allowed || redirectCheck.resolvedUrl == null) {
                            throw SecurityException(redirectCheck.reason?.name ?: "INVALID_REDIRECT")
                        }
                        current = redirectCheck.resolvedUrl
                        continue
                    }
                    if (code in HttpRetryExecutor.RETRYABLE_HTTP_STATUSES) {
                        throw RetryableHttpStatusException(code)
                    }
                    return@execute code
                }
                throw SecurityException(UrlRejectReason.REDIRECT_LOOP.name)
            }
            SourceHttpsCheckResult(
                testedUrl = candidate,
                upgradedFromHttp = upgraded,
                available = status in 200..299 || status == 206,
                httpStatus = status,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            val reason = UrlRejectReason.entries.firstOrNull { e.message?.contains(it.name) == true }
                ?: UrlRejectReason.INVALID_REDIRECT
            SourceHttpsCheckResult(
                testedUrl = candidate,
                upgradedFromHttp = upgraded,
                available = false,
                errorDetail = e.message,
                redirectBlockedReason = reason,
            )
        } catch (e: Exception) {
            SourceHttpsCheckResult(
                testedUrl = candidate,
                upgradedFromHttp = upgraded,
                available = false,
                errorDetail = e.message,
            )
        }
    }

    suspend fun probePackageAvailability(item: AuthorizedCatalogItem): PackageAvailabilityResult {
        val eval = AuthorizedContentPolicy.evaluateDownloadUrl(item.url)
        if (!eval.allowed) {
            return PackageAvailabilityResult(
                itemId = item.id,
                available = false,
                errorDetail = eval.reason?.name,
                redirectBlockedReason = eval.reason,
            )
        }
        return try {
            HttpRetryExecutor.execute(maxAttempts = 3, retryDelayMs = retryDelayMs) {
                var current = item.url.trim()
                val visited = LinkedHashSet<String>()
                for (hop in 0..AuthorizedContentPolicy.MAX_REDIRECT_HOPS) {
                    visited += current
                    val step = httpClient.stream(
                        url = current,
                        headers = mapOf("Range" to "bytes=0-0"),
                        allowHttpsPromotion = false,
                    ) { status, headers, _ ->
                        if (status in setOf(301, 302, 303, 307, 308)) {
                            val check = AuthorizedContentPolicy.validateRedirect(
                                currentUrl = current,
                                locationHeader = headers["location"],
                                allowVerifiedUpdateHttp = false,
                                visitedUrls = visited,
                                hop = hop,
                            )
                            if (!check.allowed || check.resolvedUrl == null) {
                                throw SecurityException(check.reason?.name ?: "INVALID_REDIRECT")
                            }
                            return@stream check.resolvedUrl to null
                        }
                        if (status in HttpRetryExecutor.RETRYABLE_HTTP_STATUSES) {
                            throw RetryableHttpStatusException(status)
                        }
                        val contentRange = headers["content-range"].orEmpty()
                        val rangeMatch = DownloadsRegexCatalog.CONTENT_RANGE_REGEX.matchEntire(contentRange.trim())
                        val totalFromRange = rangeMatch?.groupValues?.getOrNull(3)?.takeIf { it != "*" }?.toLongOrNull()
                        val contentLength = headers["content-length"]?.trim()?.toLongOrNull()
                        val resolvedSize = when {
                            status == 206 && totalFromRange != null -> totalFromRange
                            status != 206 && contentLength != null && contentLength >= 0L -> contentLength
                            else -> item.sizeBytes
                        }
                        val acceptRanges = headers["accept-ranges"]?.lowercase(Locale.ROOT).orEmpty()
                        val resumeCap = when {
                            status == 206 || "bytes" in acceptRanges -> ResumeCapability.SUPPORTED
                            "none" in acceptRanges || status == 200 -> ResumeCapability.UNSUPPORTED
                            else -> item.resumeCapability
                        }
                        val res = PackageAvailabilityResult(
                            itemId = item.id,
                            available = status in 200..299 || status == 206,
                            httpStatus = status,
                            sizeBytes = resolvedSize,
                            resumeCapability = resumeCap,
                        )
                        null to res
                    }
                    val finalRes = step.second
                    if (finalRes != null) return@execute finalRes
                    current = step.first ?: break
                }
                throw SecurityException(UrlRejectReason.REDIRECT_LOOP.name)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            val reason = UrlRejectReason.entries.firstOrNull { e.message?.contains(it.name) == true }
                ?: UrlRejectReason.INVALID_REDIRECT
            PackageAvailabilityResult(
                itemId = item.id,
                available = false,
                errorDetail = e.message,
                redirectBlockedReason = reason,
            )
        } catch (e: Exception) {
            PackageAvailabilityResult(
                itemId = item.id,
                available = false,
                errorDetail = e.message,
            )
        }
    }

    fun enqueueCatalogItem(item: AuthorizedCatalogItem): EnqueueOutcome {
        if (!AuthorizedContentPolicy.isAuthorizedDownloadUrl(item.url)) {
            return EnqueueOutcome.Unauthorized()
        }
        return enqueueInternal(
            title = item.title,
            url = item.url.trim(),
            targetFileName = SafeFileNames.sanitize(item.fileName, fallbackBase = item.title),
            originArea = TransferOriginArea.DOWNLOADS,
            titleId = item.titleId,
            version = item.version,
            expectedSize = item.sizeBytes,
            verification = item.verification,
            allowVerifiedUpdateHttp = false,
        )
    }

    fun enqueueDirectLink(
        rawUrl: String,
        optionalTitle: String,
        optionalHash: String,
        probed: DirectLinkProbeResult? = null,
    ): EnqueueOutcome {
        val url = rawUrl.trim()
        if (!AuthorizedContentPolicy.isAuthorizedDownloadUrl(url)) {
            return EnqueueOutcome.Unauthorized()
        }
        val expectedSize = probed?.takeIf { it.url == url }?.sizeBytes ?: -1L
        val verification = AuthorizedContentPolicy.parseExpectedHash(optionalHash, expectedSizeBytes = expectedSize)
        if (optionalHash.trim().isNotEmpty() && verification == null) {
            return EnqueueOutcome.Unauthorized()
        }
        val fileName = probed?.takeIf { it.url == url }?.resolvedFileName
            ?: SafeFileNames.extractFromUrlAndHeaders(url, emptyMap(), fallbackTitle = optionalTitle.ifBlank { "package" })
        val displayTitle = optionalTitle.trim().ifEmpty { fileName.substringBeforeLast('.').ifBlank { fileName } }
        return enqueueInternal(
            title = displayTitle,
            url = url,
            targetFileName = fileName,
            originArea = TransferOriginArea.DOWNLOADS,
            titleId = LocalPackageMetadataReader.extractTitleIdCandidate(fileName).orEmpty(),
            version = "",
            expectedSize = expectedSize,
            verification = verification,
            allowVerifiedUpdateHttp = false,
            initialResume = probed?.takeIf { it.url == url }?.resumeCapability ?: ResumeCapability.UNKNOWN,
        )
    }

    fun enqueueUpdatePackage(
        titleId: String,
        detectedTitle: String?,
        pkg: TitleUpdatePackage,
    ): EnqueueOutcome {
        if (!AuthorizedContentPolicy.isAuthorizedDownloadUrl(pkg.url, allowVerifiedUpdateHttp = true)) {
            return EnqueueOutcome.Unauthorized()
        }
        val fileName = GameUpdateService.updatePackageFileName(titleId, pkg)
        val labelBase = detectedTitle?.takeIf { it.isNotBlank() } ?: titleId
        val normVer = VersionComparator.normalizeDisplay(pkg.version) ?: pkg.version
        val verification = ExpectedVerification(
            algorithm = HashAlgorithm.UPDATE_BODY_SHA1,
            hexDigest = pkg.sha1Expected.trim().lowercase(Locale.ROOT),
            expectedSizeBytes = pkg.sizeBytes,
        )
        return enqueueInternal(
            title = "$labelBase · v$normVer",
            url = pkg.url.trim(),
            targetFileName = fileName,
            originArea = TransferOriginArea.UPDATES,
            titleId = titleId,
            version = normVer,
            expectedSize = pkg.sizeBytes,
            verification = verification,
            allowVerifiedUpdateHttp = true,
        )
    }

    private fun enqueueInternal(
        title: String,
        url: String,
        targetFileName: String,
        originArea: TransferOriginArea,
        titleId: String,
        version: String,
        expectedSize: Long,
        verification: ExpectedVerification?,
        allowVerifiedUpdateHttp: Boolean,
        initialResume: ResumeCapability = ResumeCapability.UNKNOWN,
    ): EnqueueOutcome {
        if (!AuthorizedContentPolicy.isAuthorizedDownloadUrl(url, allowVerifiedUpdateHttp = allowVerifiedUpdateHttp)) {
            return EnqueueOutcome.Unauthorized()
        }
        synchronized(lock) {
            val existing = items.firstOrNull { current ->
                current.status != TransferStatus.CANCELLED &&
                    current.status != TransferStatus.FAILED &&
                    (current.url == url ||
                        (verification != null && current.verification?.hexDigest == verification.hexDigest &&
                            current.targetFileName.equals(targetFileName, ignoreCase = true))) &&
                    (current.status != TransferStatus.COMPLETED || current.savedPath?.let { File(it).isFile } == true)
            }
            if (existing != null) {
                return EnqueueOutcome.Duplicate(existing)
            }

            val created = TransferQueueItem(
                id = UUID.randomUUID().toString(),
                title = title,
                url = url,
                targetFileName = SafeFileNames.sanitize(targetFileName),
                originArea = originArea,
                titleId = titleId,
                version = version,
                status = TransferStatus.QUEUED,
                downloadedBytes = 0L,
                totalBytes = expectedSize,
                resumeCapability = initialResume,
                verification = verification,
                createdAtMillis = clock(),
            )
            items += created
            persistAndNotifyLocked()
            return EnqueueOutcome.Added(created)
        }
    }

    fun requestPause(itemId: String) {
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == itemId }
            if (idx < 0) return
            val current = items[idx]
            when {
                current.status.isActive -> itemSignals[itemId] = ItemSignal.PAUSE
                current.status == TransferStatus.QUEUED -> {
                    items[idx] = current.copy(status = TransferStatus.PAUSED, speedBytesPerSec = 0L)
                    persistAndNotifyLocked()
                }
                else -> Unit
            }
        }
    }

    fun requestPauseAll() {
        synchronized(lock) {
            var changed = false
            for (i in items.indices) {
                val cur = items[i]
                if (cur.status.isActive) {
                    itemSignals[cur.id] = ItemSignal.PAUSE
                } else if (cur.status == TransferStatus.QUEUED) {
                    items[i] = cur.copy(status = TransferStatus.PAUSED, speedBytesPerSec = 0L)
                    changed = true
                }
            }
            if (changed) persistAndNotifyLocked()
        }
    }

    fun prepareResumeOrRetry(itemId: String, resetProgress: Boolean = false): Boolean {
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == itemId }
            if (idx < 0) return false
            val cur = items[idx]
            if (cur.status !in setOf(TransferStatus.PAUSED, TransferStatus.FAILED, TransferStatus.CANCELLED, TransferStatus.QUEUED)) {
                return false
            }
            itemSignals.remove(itemId)
            val partFile = partFileFor(itemId)
            val shouldReset = resetProgress ||
                cur.errorCode == TransferErrorCode.REMOTE_CONTENT_CHANGED ||
                cur.errorCode == TransferErrorCode.CONTENT_VERIFICATION_FAILED ||
                cur.status == TransferStatus.CANCELLED
            if (shouldReset && partFile.exists()) {
                partFile.delete()
            }
            val resumeBytes = if (partFile.isFile) partFile.length() else 0L
            items[idx] = cur.copy(
                status = TransferStatus.QUEUED,
                downloadedBytes = resumeBytes,
                speedBytesPerSec = 0L,
                attempt = 0,
                errorCode = null,
                httpStatus = null,
                remoteEtag = if (shouldReset) null else cur.remoteEtag,
                remoteLastModified = if (shouldReset) null else cur.remoteLastModified,
                restartedWithoutResume = if (shouldReset) false else cur.restartedWithoutResume,
            )
            persistAndNotifyLocked()
            return true
        }
    }

    fun prepareStartAll(): Boolean {
        synchronized(lock) {
            var anyRunnable = false
            for (i in items.indices) {
                val cur = items[i]
                if (cur.status == TransferStatus.QUEUED) {
                    anyRunnable = true
                } else if (cur.status == TransferStatus.PAUSED) {
                    itemSignals.remove(cur.id)
                    val partLen = partFileFor(cur.id).takeIf { it.isFile }?.length() ?: 0L
                    items[i] = cur.copy(status = TransferStatus.QUEUED, downloadedBytes = partLen, errorCode = null)
                    anyRunnable = true
                }
            }
            if (anyRunnable) persistAndNotifyLocked()
            return anyRunnable
        }
    }

    fun requestCancel(itemId: String) {
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == itemId }
            if (idx < 0) return
            val cur = items[idx]
            if (cur.status.isActive) {
                itemSignals[itemId] = ItemSignal.CANCEL
                return
            }
            cleanupStagingFiles(cur)
            items[idx] = cur.copy(
                status = TransferStatus.CANCELLED,
                downloadedBytes = 0L,
                speedBytesPerSec = 0L,
                stagedFileName = null,
            )
            persistAndNotifyLocked()
        }
    }

    fun removeItem(itemId: String) {
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == itemId }
            if (idx < 0) return
            val cur = items[idx]
            if (cur.status.isActive) {
                itemSignals[itemId] = ItemSignal.CANCEL
                return
            }
            cleanupStagingFiles(cur)
            items.removeAt(idx)
            persistAndNotifyLocked()
        }
    }

    fun clearCompletedAndCancelled() {
        synchronized(lock) {
            val iterator = items.iterator()
            var changed = false
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.status == TransferStatus.COMPLETED || item.status == TransferStatus.CANCELLED) {
                    cleanupStagingFiles(item)
                    iterator.remove()
                    changed = true
                }
            }
            if (changed) persistAndNotifyLocked()
        }
    }

    /**
     * Confirma a sobrescrita de um destino existente criando antes um backup verificável por SHA-256
     * e garantindo restauração integral caso a escrita do novo arquivo falhe.
     */
    fun confirmOverwriteWithVerifiedBackup(itemId: String): Boolean {
        val current = synchronized(lock) { items.firstOrNull { it.id == itemId } } ?: return false
        if (current.status != TransferStatus.AWAITING_OVERWRITE) return false
        val stagedName = current.stagedFileName ?: return false
        val stagedFile = workspace.resolveStagingFile(stagedName)
        if (!stagedFile.isFile) {
            updateItem(itemId) {
                it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.INCOMPLETE_FILE, stagedFileName = null)
            }
            return false
        }

        val targetFile = workspace.resolveDownloadTarget(current.targetFileName)
        if (!targetFile.exists()) {
            return try {
                commitStrategy.commitFile(stagedFile, targetFile)
                stagedFile.delete()
                updateItem(itemId) {
                    it.copy(
                        status = TransferStatus.COMPLETED,
                        savedPath = targetFile.absolutePath,
                        stagedFileName = null,
                        errorCode = null,
                    )
                }
                true
            } catch (_: Exception) {
                updateItem(itemId) {
                    it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.BACKUP_OR_WRITE_FAILED)
                }
                false
            }
        }

        val existingBytes = targetFile.length()
        val requiredFree = existingBytes + stagedFile.length() + SPACE_SAFETY_MARGIN_BYTES
        if (usableSpaceProvider.usableBytes(workspace.downloadsDir) < requiredFree) {
            updateItem(itemId) {
                it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.INSUFFICIENT_SPACE)
            }
            return false
        }

        val originalSha256 = try {
            PackageFileVerifier.computeSha256Hex(targetFile)
        } catch (_: Exception) {
            updateItem(itemId) {
                it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.BACKUP_OR_WRITE_FAILED)
            }
            return false
        }

        val backupFile = workspace.resolveBackupFile(targetFile.name, clock())
        try {
            DefaultFileCommitStrategy.copyFileVerified(targetFile, backupFile)
            val backupSha256 = PackageFileVerifier.computeSha256Hex(backupFile)
            if (backupSha256 != originalSha256) {
                backupFile.delete()
                updateItem(itemId) {
                    it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.BACKUP_OR_WRITE_FAILED)
                }
                return false
            }
        } catch (_: Exception) {
            if (backupFile.exists()) backupFile.delete()
            updateItem(itemId) {
                it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.BACKUP_OR_WRITE_FAILED)
            }
            return false
        }

        return try {
            commitStrategy.commitFile(stagedFile, targetFile)
            val expectedSha = PackageFileVerifier.computeSha256Hex(stagedFile)
            val writtenSha = PackageFileVerifier.computeSha256Hex(targetFile)
            if (writtenSha != expectedSha) {
                throw IOException("Post-write digest mismatch")
            }
            stagedFile.delete()
            updateItem(itemId) {
                it.copy(
                    status = TransferStatus.COMPLETED,
                    savedPath = targetFile.absolutePath,
                    stagedFileName = null,
                    backupPath = backupFile.absolutePath,
                    backupSha256 = originalSha256,
                    errorCode = null,
                )
            }
            true
        } catch (_: Exception) {
            // Rollback garantido a partir do backup verificado
            runCatching {
                DefaultFileCommitStrategy.copyFileVerified(backupFile, targetFile)
                val restoredSha = PackageFileVerifier.computeSha256Hex(targetFile)
                check(restoredSha == originalSha256)
            }
            updateItem(itemId) {
                it.copy(
                    status = TransferStatus.FAILED,
                    errorCode = TransferErrorCode.BACKUP_OR_WRITE_FAILED,
                    backupPath = backupFile.absolutePath,
                    backupSha256 = originalSha256,
                )
            }
            false
        }
    }

    /** Salva o arquivo baixado e verificado com nome único sem sobrescrever o arquivo existente. */
    fun keepBothWithoutOverwrite(itemId: String): Boolean {
        val current = synchronized(lock) { items.firstOrNull { it.id == itemId } } ?: return false
        if (current.status != TransferStatus.AWAITING_OVERWRITE) return false
        val stagedName = current.stagedFileName ?: return false
        val stagedFile = workspace.resolveStagingFile(stagedName)
        if (!stagedFile.isFile) {
            updateItem(itemId) {
                it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.INCOMPLETE_FILE, stagedFileName = null)
            }
            return false
        }

        val uniqueTarget = workspace.resolveUniqueDownloadTarget(current.targetFileName)
        return try {
            commitStrategy.commitFile(stagedFile, uniqueTarget)
            stagedFile.delete()
            updateItem(itemId) {
                it.copy(
                    status = TransferStatus.COMPLETED,
                    targetFileName = uniqueTarget.name,
                    savedPath = uniqueTarget.absolutePath,
                    stagedFileName = null,
                    errorCode = null,
                )
            }
            true
        } catch (_: Exception) {
            updateItem(itemId) {
                it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.BACKUP_OR_WRITE_FAILED)
            }
            false
        }
    }

    /** Reverifica um arquivo já concluído em disco contra seus metadados criptográficos/estruturais. */
    fun reverifyCompleted(itemId: String): Boolean {
        val current = synchronized(lock) { items.firstOrNull { it.id == itemId } } ?: return false
        val savedPath = current.savedPath ?: return false
        val file = File(savedPath)
        if (!file.isFile) {
            updateItem(itemId) {
                it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.INCOMPLETE_FILE)
            }
            return false
        }
        runCatching { workspace.requireInsideRoot(file) }.onFailure { return false }
        val outcome = PackageFileVerifier.verifyFile(
            file = file,
            targetFileName = current.targetFileName,
            expectedTotalBytes = current.totalBytes,
            verification = current.verification,
        )
        return if (outcome.ok) {
            updateItem(itemId) {
                it.copy(
                    status = TransferStatus.COMPLETED,
                    verifiedHash = outcome.verifiedHashSummary ?: it.verifiedHash,
                    errorCode = null,
                )
            }
            true
        } else {
            updateItem(itemId) {
                it.copy(
                    status = TransferStatus.FAILED,
                    errorCode = outcome.errorCode ?: TransferErrorCode.CONTENT_VERIFICATION_FAILED,
                )
            }
            false
        }
    }

    fun nextQueuedItemOrNull(): TransferQueueItem? = synchronized(lock) {
        items.firstOrNull { it.status == TransferStatus.QUEUED }
    }

    /** Processa o próximo item `QUEUED` (a ser invocado dentro de `host.tasks.runProgressTask`). */
    suspend fun processSingleItem(
        itemId: String,
        onHostProgress: (Float?, String) -> Unit,
    ) {
        val initial = synchronized(lock) {
            val idx = items.indexOfFirst { it.id == itemId && it.status == TransferStatus.QUEUED }
            if (idx < 0) return
            itemSignals.remove(itemId)
            items[idx]
        }

        val allowUpdateHttp = initial.originArea == TransferOriginArea.UPDATES &&
            initial.verification?.algorithm == HashAlgorithm.UPDATE_BODY_SHA1
        if (!AuthorizedContentPolicy.isAuthorizedDownloadUrl(initial.url, allowVerifiedUpdateHttp = allowUpdateHttp)) {
            updateItem(itemId) {
                it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.UNAUTHORIZED_CONTENT, speedBytesPerSec = 0L)
            }
            return
        }

        val partFile = partFileFor(itemId)
        val maxAttempts = initial.maxAttempts.coerceIn(1, 5)
        var attempt = 0

        while (attempt < maxAttempts) {
            val signalBefore = itemSignals.remove(itemId)
            if (signalBefore == ItemSignal.PAUSE) {
                markPaused(itemId, partFile)
                return
            }
            if (signalBefore == ItemSignal.CANCEL) {
                markCancelled(itemId, partFile)
                return
            }

            attempt++
            val existingPartLen = if (partFile.isFile) partFile.length() else 0L
            val currentSnap = updateItem(itemId) {
                it.copy(
                    status = TransferStatus.DOWNLOADING,
                    attempt = attempt,
                    downloadedBytes = existingPartLen,
                    speedBytesPerSec = 0L,
                    errorCode = null,
                    httpStatus = null,
                )
            } ?: return

            // Checagem preventiva de espaço livre antes de abrir conexão
            if (currentSnap.totalBytes > 0L) {
                val needed = (currentSnap.totalBytes - existingPartLen).coerceAtLeast(0L) + SPACE_SAFETY_MARGIN_BYTES
                if (usableSpaceProvider.usableBytes(workspace.stagingDir) < needed) {
                    updateItem(itemId) {
                        it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.INSUFFICIENT_SPACE, speedBytesPerSec = 0L)
                    }
                    return
                }
            }

            val reqHeaders = LinkedHashMap<String, String>()
            if (existingPartLen > 0L) {
                reqHeaders["Range"] = "bytes=$existingPartLen-"
            }

            try {
                val outcome = executeHttpAttempt(
                    itemId = itemId,
                    snapshotAtStart = currentSnap,
                    partFile = partFile,
                    existingPartLen = existingPartLen,
                    requestHeaders = reqHeaders,
                    allowHttpsPromotion = allowUpdateHttp,
                    onHostProgress = onHostProgress,
                )
                when (outcome) {
                    AttemptOutcome.COMPLETED_DOWNLOAD -> {
                        finalizeVerificationAndCommit(itemId, partFile, onHostProgress)
                        return
                    }
                    AttemptOutcome.PAUSED -> {
                        markPaused(itemId, partFile)
                        return
                    }
                    AttemptOutcome.CANCELLED -> {
                        markCancelled(itemId, partFile)
                        return
                    }
                    is AttemptOutcome.TERMINAL_FAILURE -> {
                        if (outcome.deletePart && partFile.exists()) partFile.delete()
                        updateItem(itemId) {
                            it.copy(
                                status = TransferStatus.FAILED,
                                downloadedBytes = if (partFile.isFile) partFile.length() else 0L,
                                speedBytesPerSec = 0L,
                                errorCode = outcome.code,
                                httpStatus = outcome.httpStatus,
                            )
                        }
                        return
                    }
                    AttemptOutcome.RETRYABLE_NETWORK_ERROR -> {
                        if (attempt >= maxAttempts) {
                            updateItem(itemId) {
                                it.copy(
                                    status = TransferStatus.FAILED,
                                    downloadedBytes = if (partFile.isFile) partFile.length() else 0L,
                                    speedBytesPerSec = 0L,
                                    errorCode = TransferErrorCode.NETWORK_LOST,
                                )
                            }
                            return
                        }
                        if (retryDelayMs > 0L) delay(retryDelayMs * attempt)
                    }
                }
            } catch (e: CancellationException) {
                val sig = itemSignals.remove(itemId)
                if (sig == ItemSignal.CANCEL) {
                    markCancelled(itemId, partFile)
                } else {
                    markPaused(itemId, partFile)
                }
                throw e
            }
        }
    }

    private sealed class AttemptOutcome {
        data object COMPLETED_DOWNLOAD : AttemptOutcome()
        data object PAUSED : AttemptOutcome()
        data object CANCELLED : AttemptOutcome()
        data object RETRYABLE_NETWORK_ERROR : AttemptOutcome()
        data class TERMINAL_FAILURE(
            val code: TransferErrorCode,
            val httpStatus: Int? = null,
            val deletePart: Boolean = false,
        ) : AttemptOutcome()
    }

    private suspend fun executeHttpAttempt(
        itemId: String,
        snapshotAtStart: TransferQueueItem,
        partFile: File,
        existingPartLen: Long,
        requestHeaders: Map<String, String>,
        allowHttpsPromotion: Boolean,
        onHostProgress: (Float?, String) -> Unit,
    ): AttemptOutcome {
        return try {
            httpClient.stream(
                url = snapshotAtStart.url,
                headers = requestHeaders,
                allowHttpsPromotion = allowHttpsPromotion,
            ) { status, respHeaders, body ->
                handleStreamResponse(
                    itemId = itemId,
                    snapshotAtStart = snapshotAtStart,
                    partFile = partFile,
                    existingPartLen = existingPartLen,
                    status = status,
                    respHeaders = respHeaders,
                    body = body,
                    onHostProgress = onHostProgress,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.UNAUTHORIZED_CONTENT, deletePart = true)
        } catch (_: IllegalArgumentException) {
            AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.UNAUTHORIZED_CONTENT, deletePart = true)
        } catch (_: IOException) {
            val sig = itemSignals.remove(itemId)
            when (sig) {
                ItemSignal.PAUSE -> AttemptOutcome.PAUSED
                ItemSignal.CANCEL -> AttemptOutcome.CANCELLED
                null -> AttemptOutcome.RETRYABLE_NETWORK_ERROR
            }
        }
    }

    private fun handleStreamResponse(
        itemId: String,
        snapshotAtStart: TransferQueueItem,
        partFile: File,
        existingPartLen: Long,
        status: Int,
        respHeaders: Map<String, String>,
        body: InputStream,
        onHostProgress: (Float?, String) -> Unit,
    ): AttemptOutcome {
        if (status == 412) {
            return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.REMOTE_CONTENT_CHANGED, status, deletePart = true)
        }
        if (status == 416) {
            if (existingPartLen > 0L && snapshotAtStart.totalBytes > 0L && existingPartLen == snapshotAtStart.totalBytes) {
                return AttemptOutcome.COMPLETED_DOWNLOAD
            }
            return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.REMOTE_CONTENT_CHANGED, status, deletePart = true)
        }
        if (status !in 200..299 && status != 206) {
            if (status in setOf(408, 429, 502, 503, 504)) {
                return AttemptOutcome.RETRYABLE_NETWORK_ERROR
            }
            return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.HTTP_ERROR, status, deletePart = false)
        }

        val respEtag = cleanValidator(respHeaders["etag"])
        val respLastMod = respHeaders["last-modified"]?.trim()?.takeIf { it.isNotEmpty() }
        val respContentLen = respHeaders["content-length"]?.trim()?.toLongOrNull() ?: -1L
        val acceptRanges = respHeaders["accept-ranges"]?.lowercase(Locale.ROOT).orEmpty()

        var appendMode = false
        var startBytes = 0L
        var resolvedTotal = snapshotAtStart.totalBytes
        var resumeCap = snapshotAtStart.resumeCapability
        var restartedNoResume = snapshotAtStart.restartedWithoutResume

        if (existingPartLen > 0L && status == 206) {
            val rangeRaw = respHeaders["content-range"].orEmpty().trim()
            val match = DownloadsRegexCatalog.CONTENT_RANGE_REGEX.matchEntire(rangeRaw)
                ?: return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.REMOTE_CONTENT_CHANGED, status, deletePart = true)
            val rangeStart = match.groupValues[1].toLongOrNull() ?: -1L
            val rangeEnd = match.groupValues[2].toLongOrNull() ?: -1L
            val rangeTotal = match.groupValues[3].takeIf { it != "*" }?.toLongOrNull()
            if (rangeStart != existingPartLen || rangeEnd < rangeStart) {
                return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.REMOTE_CONTENT_CHANGED, status, deletePart = true)
            }
            if (validatorsChanged(snapshotAtStart.remoteEtag, respEtag, snapshotAtStart.remoteLastModified, respLastMod)) {
                return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.REMOTE_CONTENT_CHANGED, status, deletePart = true)
            }
            if (snapshotAtStart.totalBytes > 0L && rangeTotal != null && rangeTotal != snapshotAtStart.totalBytes) {
                return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.REMOTE_CONTENT_CHANGED, status, deletePart = true)
            }
            appendMode = true
            startBytes = existingPartLen
            resolvedTotal = rangeTotal ?: if (respContentLen >= 0L) existingPartLen + respContentLen else snapshotAtStart.totalBytes
            resumeCap = ResumeCapability.SUPPORTED
        } else if (existingPartLen > 0L && status in 200..299) {
            // Servidor respondeu 200 OK a uma requisição com Range: verificar se o conteúdo mudou ou se apenas não suporta Range
            if (validatorsChanged(snapshotAtStart.remoteEtag, respEtag, snapshotAtStart.remoteLastModified, respLastMod) ||
                (snapshotAtStart.totalBytes > 0L && respContentLen > 0L && respContentLen != snapshotAtStart.totalBytes)
            ) {
                return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.REMOTE_CONTENT_CHANGED, status, deletePart = true)
            }
            appendMode = false
            startBytes = 0L
            resolvedTotal = if (respContentLen >= 0L) respContentLen else snapshotAtStart.totalBytes
            resumeCap = ResumeCapability.UNSUPPORTED
            restartedNoResume = true
        } else {
            appendMode = false
            startBytes = 0L
            resolvedTotal = if (respContentLen >= 0L) respContentLen else snapshotAtStart.totalBytes
            resumeCap = when {
                "bytes" in acceptRanges -> ResumeCapability.SUPPORTED
                "none" in acceptRanges -> ResumeCapability.UNSUPPORTED
                else -> resumeCap
            }
        }

        val expectedRemaining = if (resolvedTotal > 0L) (resolvedTotal - startBytes).coerceAtLeast(0L) else maxOf(respContentLen, 0L)
        if (expectedRemaining > 0L &&
            usableSpaceProvider.usableBytes(workspace.stagingDir) < expectedRemaining + SPACE_SAFETY_MARGIN_BYTES
        ) {
            return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.INSUFFICIENT_SPACE, status, deletePart = false)
        }

        val resolvedTargetName = if (respHeaders["content-disposition"] != null && snapshotAtStart.originArea == TransferOriginArea.DOWNLOADS) {
            SafeFileNames.extractFromUrlAndHeaders(snapshotAtStart.url, respHeaders, snapshotAtStart.targetFileName)
        } else {
            snapshotAtStart.targetFileName
        }

        updateItem(itemId) {
            it.copy(
                targetFileName = resolvedTargetName,
                downloadedBytes = startBytes,
                totalBytes = resolvedTotal,
                resumeCapability = resumeCap,
                restartedWithoutResume = restartedNoResume,
                remoteEtag = respEtag ?: it.remoteEtag,
                remoteLastModified = respLastMod ?: it.remoteLastModified,
            )
        }

        val buffer = ByteArray(32 * 1024)
        var writtenTotal = startBytes
        var streamBytesThisAttempt = 0L
        val attemptStartedAt = clock()
        var lastUiUpdateAt = attemptStartedAt

        FileOutputStream(partFile, appendMode).use { out ->
            while (true) {
                when (itemSignals.remove(itemId)) {
                    ItemSignal.PAUSE -> {
                        out.flush()
                        runCatching { out.fd.sync() }
                        return AttemptOutcome.PAUSED
                    }
                    ItemSignal.CANCEL -> {
                        return AttemptOutcome.CANCELLED
                    }
                    null -> Unit
                }

                val n = body.read(buffer)
                if (n < 0) break
                if (n == 0) continue

                if (resolvedTotal > 0L && writtenTotal + n > resolvedTotal) {
                    return AttemptOutcome.TERMINAL_FAILURE(
                        TransferErrorCode.CONTENT_VERIFICATION_FAILED,
                        status,
                        deletePart = true,
                    )
                }

                out.write(buffer, 0, n)
                writtenTotal += n
                streamBytesThisAttempt += n

                val now = clock()
                if (now - lastUiUpdateAt >= PROGRESS_EMIT_INTERVAL_MS) {
                    val elapsedMs = (now - attemptStartedAt).coerceAtLeast(1L)
                    val speed = (streamBytesThisAttempt * 1000L) / elapsedMs
                    lastUiUpdateAt = now
                    updateItem(itemId, persistToDisk = false) {
                        it.copy(downloadedBytes = writtenTotal, speedBytesPerSec = speed)
                    }
                    val frac = if (resolvedTotal > 0L) (writtenTotal.toFloat() / resolvedTotal.toFloat()).coerceIn(0f, 1f) else null
                    onHostProgress(frac, snapshotAtStart.title)
                }
            }
            out.flush()
            runCatching { out.fd.sync() }
        }

        if (writtenTotal <= 0L) {
            return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.INCOMPLETE_FILE, status, deletePart = true)
        }
        if (respContentLen >= 0L && streamBytesThisAttempt != respContentLen) {
            return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.INCOMPLETE_FILE, status, deletePart = false)
        }
        if (resolvedTotal > 0L && writtenTotal != resolvedTotal) {
            return AttemptOutcome.TERMINAL_FAILURE(TransferErrorCode.INCOMPLETE_FILE, status, deletePart = false)
        }

        updateItem(itemId) {
            it.copy(downloadedBytes = writtenTotal, totalBytes = if (resolvedTotal > 0L) resolvedTotal else writtenTotal, speedBytesPerSec = 0L)
        }
        onHostProgress(1f, snapshotAtStart.title)
        return AttemptOutcome.COMPLETED_DOWNLOAD
    }

    private fun finalizeVerificationAndCommit(
        itemId: String,
        partFile: File,
        onHostProgress: (Float?, String) -> Unit,
    ) {
        val snap = updateItem(itemId) {
            it.copy(status = TransferStatus.VERIFYING, speedBytesPerSec = 0L)
        } ?: return
        onHostProgress(null, snap.title)

        val verifyOutcome = try {
            PackageFileVerifier.verifyFile(
                file = partFile,
                targetFileName = snap.targetFileName,
                expectedTotalBytes = snap.totalBytes,
                verification = snap.verification,
                checkCancelled = {
                    val sig = itemSignals.remove(itemId)
                    if (sig == ItemSignal.CANCEL) throw CancellationException("Cancelled during verification")
                    if (sig == ItemSignal.PAUSE) throw CancellationException("Paused during verification")
                },
            )
        } catch (_: CancellationException) {
            markPaused(itemId, partFile)
            return
        }

        if (!verifyOutcome.ok) {
            val err = verifyOutcome.errorCode ?: TransferErrorCode.CONTENT_VERIFICATION_FAILED
            if (err == TransferErrorCode.CONTENT_VERIFICATION_FAILED && partFile.exists()) {
                partFile.delete()
            }
            updateItem(itemId) {
                it.copy(
                    status = TransferStatus.FAILED,
                    downloadedBytes = if (partFile.isFile) partFile.length() else 0L,
                    errorCode = err,
                )
            }
            return
        }

        val stagedVerifiedName = "$itemId.verified"
        val stagedVerifiedFile = workspace.resolveStagingFile(stagedVerifiedName)
        try {
            Files.move(partFile.toPath(), stagedVerifiedFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            updateItem(itemId) {
                it.copy(status = TransferStatus.FAILED, errorCode = TransferErrorCode.BACKUP_OR_WRITE_FAILED)
            }
            return
        }

        val targetFile = workspace.resolveDownloadTarget(snap.targetFileName)
        if (targetFile.exists()) {
            updateItem(itemId) {
                it.copy(
                    status = TransferStatus.AWAITING_OVERWRITE,
                    stagedFileName = stagedVerifiedName,
                    verifiedHash = verifyOutcome.verifiedHashSummary,
                    errorCode = null,
                )
            }
            return
        }

        try {
            commitStrategy.commitFile(stagedVerifiedFile, targetFile)
            stagedVerifiedFile.delete()
            updateItem(itemId) {
                it.copy(
                    status = TransferStatus.COMPLETED,
                    savedPath = targetFile.absolutePath,
                    stagedFileName = null,
                    verifiedHash = verifyOutcome.verifiedHashSummary,
                    errorCode = null,
                )
            }
        } catch (_: Exception) {
            updateItem(itemId) {
                it.copy(
                    status = TransferStatus.FAILED,
                    stagedFileName = stagedVerifiedName,
                    errorCode = TransferErrorCode.BACKUP_OR_WRITE_FAILED,
                )
            }
        }
    }

    private fun markPaused(itemId: String, partFile: File) {
        val len = if (partFile.isFile) partFile.length() else 0L
        updateItem(itemId) {
            it.copy(status = TransferStatus.PAUSED, downloadedBytes = len, speedBytesPerSec = 0L)
        }
    }

    private fun markCancelled(itemId: String, partFile: File) {
        if (partFile.exists()) partFile.delete()
        updateItem(itemId) { cur ->
            cleanupStagingFiles(cur)
            cur.copy(status = TransferStatus.CANCELLED, downloadedBytes = 0L, speedBytesPerSec = 0L, stagedFileName = null)
        }
    }

    private fun cleanupStagingFiles(item: TransferQueueItem) {
        val part = partFileFor(item.id)
        if (part.exists()) part.delete()
        item.stagedFileName?.let { staged ->
            val f = runCatching { workspace.resolveStagingFile(staged) }.getOrNull()
            if (f != null && f.exists()) f.delete()
        }
    }

    private fun partFileFor(itemId: String): File = workspace.resolveStagingFile("$itemId.part")

    private fun validatorsChanged(
        oldEtag: String?,
        newEtag: String?,
        oldLastModified: String?,
        newLastModified: String?,
    ): Boolean {
        if (!oldEtag.isNullOrBlank() && !newEtag.isNullOrBlank() && oldEtag != newEtag) return true
        if (!oldLastModified.isNullOrBlank() && !newLastModified.isNullOrBlank() && oldLastModified != newLastModified) return true
        return false
    }

    private fun cleanValidator(rawEtag: String?): String? {
        val trimmed = rawEtag?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.startsWith("W/", ignoreCase = true)) return null
        return trimmed
    }

    private fun updateItem(
        itemId: String,
        persistToDisk: Boolean = true,
        transform: (TransferQueueItem) -> TransferQueueItem,
    ): TransferQueueItem? = synchronized(lock) {
        val idx = items.indexOfFirst { it.id == itemId }
        if (idx < 0) return null
        val updated = transform(items[idx])
        items[idx] = updated
        if (persistToDisk) {
            persistAndNotifyLocked()
        } else {
            onStateChanged(items.toList())
        }
        updated
    }

    private fun persistAndNotifyLocked() {
        val copy = items.toList()
        persistence.saveQueue(copy)
        onStateChanged(copy)
    }

    companion object {
        const val SPACE_SAFETY_MARGIN_BYTES: Long = 2L * 1024L * 1024L
        private const val PROGRESS_EMIT_INTERVAL_MS: Long = 100L
    }
}
