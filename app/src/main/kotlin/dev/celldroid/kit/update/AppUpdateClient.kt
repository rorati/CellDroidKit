package dev.celldroid.kit.update

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.celldroid.kit.integration.WebmanBridgeContract
import dev.celldroid.kit.module.CdkHttpRequest
import dev.celldroid.kit.module.CdkHttpTransport
import dev.celldroid.kit.module.GithubReleaseCatalogClient
import dev.celldroid.kit.module.HttpUrlConnectionTransport
import dev.celldroid.runtime.CdkSecurityException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

@Serializable
data class GithubAssetDto(
    val name: String = "",
    val size: Long = 0L,
    @SerialName("browser_download_url") val browserDownloadUrl: String? = null,
)

@Serializable
internal data class GithubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String? = null,
    val body: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    val assets: List<GithubAssetDto> = emptyList(),
)

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val changelog: String,
    val publishedAt: String?,
    val releasePageUrl: String?,
    val apkAssetName: String?,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long,
)

data class AppUpdateCheckResult(
    val currentVersion: String,
    val latestRelease: AppReleaseInfo?,
    val hasUpdate: Boolean,
)

/**
 * Cliente de atualização do CellDroidKit via GitHub Releases (HTTPS obrigatório).
 */
class AppUpdateClient internal constructor(
    private val cacheDir: File,
    private val transport: CdkHttpTransport = HttpUrlConnectionTransport(),
    private val latestReleaseUrl: String = DEFAULT_LATEST_RELEASE_URL,
    private val maxApkBytes: Long = MAX_APK_BYTES,
    private val uniqueSuffixProvider: () -> String,
) {
    constructor(
        cacheDir: File,
        transport: CdkHttpTransport = HttpUrlConnectionTransport(),
        latestReleaseUrl: String = DEFAULT_LATEST_RELEASE_URL,
        maxApkBytes: Long = MAX_APK_BYTES,
    ) : this(
        cacheDir = cacheDir,
        transport = transport,
        latestReleaseUrl = latestReleaseUrl,
        maxApkBytes = maxApkBytes,
        uniqueSuffixProvider = { UUID.randomUUID().toString().replace("-", "").take(12) },
    )

    constructor(context: Context) : this(File(context.applicationContext.cacheDir, CACHE_DIR_NAME))

    internal var readOnlyEnforcerForTest: ((File, SecureDirectoryStream<Path>?, Path) -> Boolean)? = null
    internal var onAfterTargetLinkedForTest: ((File) -> Unit)? = null
    internal var onAfterPartCreatedForTest: ((File) -> Unit)? = null
    internal var onAfterPartWrittenForTest: ((File) -> Unit)? = null

    private data class AnchoredTargetDir(
        val updatesStream: SecureDirectoryStream<Path>?,
        val dirKey: Any?,
        val parentPath: Path?,
        val parentKey: Any?,
    ) : AutoCloseable {
        override fun close() {
            runCatching { updatesStream?.close() }
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun checkForUpdate(
        currentVersion: String,
        preferredAbi: String,
        bearerToken: String? = null,
    ): AppUpdateCheckResult {
        val url = requireHttps(latestReleaseUrl)
        val headers = linkedMapOf(
            "Accept" to "application/vnd.github+json",
            "User-Agent" to USER_AGENT,
        )
        bearerToken?.trim()?.takeIf { it.isNotEmpty() && isSafeHeaderValue(it) }?.let { token ->
            if (GithubReleaseCatalogClient.isTrustedAuthDestination(url, listOf(latestReleaseUrl))) {
                headers["Authorization"] = "Bearer $token"
            }
        }
        val payload = transport.execute(CdkHttpRequest(url, headers)).use { response ->
            when (response.code) {
                HttpURLConnection.HTTP_NOT_FOUND -> return AppUpdateCheckResult(
                    currentVersion = currentVersion,
                    latestRelease = null,
                    hasUpdate = false,
                )
                HttpURLConnection.HTTP_OK -> readLimited(response.body, MAX_METADATA_BYTES)
                else -> throw IOException("HTTP ${response.code}")
            }
        }
        val dto = json.decodeFromString(GithubReleaseDto.serializer(), payload.toString(Charsets.UTF_8))
        if (dto.draft) {
            return AppUpdateCheckResult(currentVersion = currentVersion, latestRelease = null, hasUpdate = false)
        }
        val normalizedTag = normalizeVersion(dto.tagName)
        if (normalizedTag.isEmpty()) {
            return AppUpdateCheckResult(currentVersion = currentVersion, latestRelease = null, hasUpdate = false)
        }
        val asset = selectBestApkAsset(dto.assets, preferredAbi)
        val releaseInfo = AppReleaseInfo(
            tagName = dto.tagName,
            versionName = normalizedTag,
            title = dto.name?.takeIf { it.isNotBlank() } ?: "CellDroidKit v$normalizedTag",
            changelog = dto.body?.trim().orEmpty(),
            publishedAt = dto.publishedAt,
            releasePageUrl = dto.htmlUrl?.takeIf { it.startsWith("https://", ignoreCase = true) },
            apkAssetName = asset?.name,
            apkDownloadUrl = asset?.browserDownloadUrl?.takeIf { it.startsWith("https://", ignoreCase = true) },
            apkSizeBytes = asset?.size ?: 0L,
        )
        val isNewer = compareSemanticVersions(currentVersion, normalizedTag) < 0
        return AppUpdateCheckResult(
            currentVersion = currentVersion,
            latestRelease = releaseInfo,
            hasUpdate = isNewer,
        )
    }

    fun downloadApk(
        release: AppReleaseInfo,
        targetDir: File = cacheDir,
        bearerToken: String? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File {
        val rawUrl = release.apkDownloadUrl ?: throw IOException("Nenhum APK disponível na release.")
        val url = requireHttps(rawUrl)
        if (release.apkSizeBytes > maxApkBytes) {
            throw CdkSecurityException("Tamanho de APK excede o limite permitido: ${release.apkSizeBytes} bytes")
        }
        validateTargetDirectory(targetDir, createIfMissing = true)
        val targetDirPath = targetDir.toPath().toAbsolutePath()
        val safeName = sanitizeApkFileName(release.apkAssetName ?: "celldroidkit-${release.versionName}.apk")
        val stem = safeName.removeSuffix(".apk").removeSuffix(".APK").ifBlank { "celldroidkit-update" }
        val uniqueName = "$stem-${uniqueSuffixProvider()}.apk"
        val targetEntryName = Paths.get(uniqueName)
        val targetFile = File(targetDir, uniqueName)
        val targetFilePath = targetFile.toPath().toAbsolutePath()
        if (Files.isSymbolicLink(targetFilePath)) {
            throw CdkSecurityException("Arquivo de destino inválido para atualização.")
        }
        val canonicalDir = targetDir.canonicalFile.toPath().normalize()
        val canonicalTarget = targetFile.canonicalFile.toPath().normalize()
        if (!canonicalTarget.startsWith(canonicalDir) || canonicalTarget == canonicalDir) {
            throw CdkSecurityException("Caminho de destino fora do diretório de atualização.")
        }
        val headers = linkedMapOf(
            "Accept" to "application/octet-stream",
            "User-Agent" to USER_AGENT,
        )
        bearerToken?.trim()?.takeIf { it.isNotEmpty() && isSafeHeaderValue(it) }?.let { token ->
            if (GithubReleaseCatalogClient.isTrustedAuthDestination(url, listOf(latestReleaseUrl))) {
                headers["Authorization"] = "Bearer $token"
            }
        }
        val partSuffix = UUID.randomUUID().toString().replace("-", "").take(12)
        val partName = Paths.get("$safeName-$partSuffix.part")
        val partPath = targetDirPath.resolve(partName)
        val partFile = partPath.toFile()
        val openOptions: Set<OpenOption> = setOf(
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        openAnchoredTargetDir(targetDir).use { anchoredDir ->
            val updatesStream = anchoredDir.updatesStream
            var partCreated = false
            var partKeyCreated: Any? = null
            var partRemoved = false
            var targetCreated = false
            var published = false
            var totalWritten = 0L
            var expectedDigest: ByteArray? = null
            try {
                transport.execute(CdkHttpRequest(url, headers, followRedirects = true)).use { response ->
                    if (response.code != HttpURLConnection.HTTP_OK) {
                        throw IOException("HTTP ${response.code}")
                    }
                    val contentLength = when {
                        response.contentLength > 0L -> response.contentLength
                        release.apkSizeBytes > 0L -> release.apkSizeBytes
                        else -> -1L
                    }
                    if (contentLength > maxApkBytes) {
                        throw CdkSecurityException("APK maior que o limite permitido.")
                    }
                    val body = response.body ?: throw IOException("Resposta vazia ao baixar APK.")
                    val channel: SeekableByteChannel = if (updatesStream != null) {
                        updatesStream.newByteChannel(partName, openOptions)
                    } else {
                        Files.newByteChannel(partPath, openOptions)
                    }
                    partCreated = true
                    channel.use { out ->
                        onAfterPartCreatedForTest?.invoke(partFile)
                        val outFileChannel = out as? FileChannel
                            ?: throw CdkSecurityException("Canal de gravação inválido para atualização.")
                        if (outFileChannel.size() != 0L) {
                            throw CdkSecurityException("Arquivo temporário de atualização inválido após criação.")
                        }
                        val createdKey = confirmOpenChannelMatchesEntry(
                            outChannel = outFileChannel,
                            updatesStream = updatesStream,
                            anchoredDir = anchoredDir,
                            targetDirPath = targetDirPath,
                            entryName = partName,
                            entryPath = partPath,
                            expectedSize = 0L,
                            expectedFileKey = null,
                            onConfirmedFileKey = { partKeyCreated = it },
                        )
                        partKeyCreated = createdKey
                        val sha256 = MessageDigest.getInstance("SHA-256")
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        onProgress(0L, contentLength)
                        while (true) {
                            val n = body.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > maxApkBytes) {
                                throw CdkSecurityException("APK excede o tamanho máximo permitido.")
                            }
                            val byteBuffer = ByteBuffer.wrap(buffer, 0, n)
                            while (byteBuffer.hasRemaining()) {
                                val written = outFileChannel.write(byteBuffer)
                                if (written <= 0) {
                                    throw IOException("Falha ao gravar arquivo temporário de atualização.")
                                }
                            }
                            sha256.update(buffer, 0, n)
                            onProgress(total, contentLength)
                        }
                        if (total == 0L || (release.apkSizeBytes > 0L && total != release.apkSizeBytes)) {
                            throw IOException("Download incompleto do APK ($total bytes).")
                        }
                        outFileChannel.force(true)
                        if (outFileChannel.size() != total) {
                            throw CdkSecurityException(
                                "Tamanho do arquivo temporário de atualização divergente após gravação.",
                            )
                        }
                        onAfterPartWrittenForTest?.invoke(partFile)
                        confirmOpenChannelMatchesEntry(
                            outChannel = outFileChannel,
                            updatesStream = updatesStream,
                            anchoredDir = anchoredDir,
                            targetDirPath = targetDirPath,
                            entryName = partName,
                            entryPath = partPath,
                            expectedSize = total,
                            expectedFileKey = createdKey,
                        )
                        expectedDigest = sha256.digest()
                        totalWritten = total
                    }
                }
                val expectedPartKey = partKeyCreated
                    ?: throw CdkSecurityException("Identidade do arquivo temporário de atualização ausente.")
                val expectedSha256 = expectedDigest
                    ?: throw CdkSecurityException("Resumo criptográfico do APK de atualização ausente.")
                validateTargetDirectory(targetDir, createIfMissing = false)
                if (!verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
                    throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
                }
                if (Files.isSymbolicLink(targetFilePath)) {
                    throw CdkSecurityException("Arquivo de destino inválido para atualização.")
                }
                val partAttrsBeforeReadOnly = readEntryAttributes(updatesStream, partName, partPath)
                if (partAttrsBeforeReadOnly == null ||
                    !partAttrsBeforeReadOnly.isRegularFile ||
                    partAttrsBeforeReadOnly.isSymbolicLink ||
                    partAttrsBeforeReadOnly.size() != totalWritten ||
                    partAttrsBeforeReadOnly.fileKey() != expectedPartKey
                ) {
                    throw CdkSecurityException("Arquivo temporário de atualização inválido antes de aplicar somente leitura.")
                }
                enforceReadOnlyOrThrow(partFile, updatesStream, partName)
                if (!verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
                    throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
                }
                val partAttrs = readEntryAttributes(updatesStream, partName, partPath)
                if (partAttrs == null ||
                    !partAttrs.isRegularFile ||
                    partAttrs.isSymbolicLink ||
                    partAttrs.size() != totalWritten ||
                    partAttrs.fileKey() != expectedPartKey
                ) {
                    throw CdkSecurityException("Arquivo temporário de atualização inválido.")
                }
                if (updatesStream != null) {
                    val existingTarget = readEntryAttributes(updatesStream, targetEntryName, targetFilePath)
                    if (existingTarget != null) {
                        if (existingTarget.isSymbolicLink) {
                            throw CdkSecurityException("Arquivo de destino inválido para atualização.")
                        }
                        throw FileAlreadyExistsException(targetFilePath.toString())
                    }
                }
                var linked = false
                try {
                    Files.createLink(targetFilePath, partPath)
                    targetCreated = true
                    linked = true
                } catch (e: FileAlreadyExistsException) {
                    throw e
                } catch (e: CdkSecurityException) {
                    throw e
                } catch (_: UnsupportedOperationException) {
                    // Fallback abaixo quando o sistema de arquivos não suporta hardlink
                } catch (_: IOException) {
                    if (Files.exists(targetFilePath, LinkOption.NOFOLLOW_LINKS)) {
                        throw FileAlreadyExistsException(targetFilePath.toString())
                    }
                }
                if (linked) {
                    if (!verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
                        throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
                    }
                    val targetAttrs = readEntryAttributes(updatesStream, targetEntryName, targetFilePath)
                    if (targetAttrs == null ||
                        !targetAttrs.isRegularFile ||
                        targetAttrs.isSymbolicLink ||
                        targetAttrs.fileKey() != expectedPartKey
                    ) {
                        throw CdkSecurityException("Falha ao validar publicação exclusiva do APK de atualização.")
                    }
                    onAfterTargetLinkedForTest?.invoke(targetFile)
                    if (updatesStream != null) {
                        val partAttrsNow = readEntryAttributes(updatesStream, partName, partPath)
                        if (partAttrsNow == null ||
                            !partAttrsNow.isRegularFile ||
                            partAttrsNow.isSymbolicLink ||
                            partAttrsNow.fileKey() != expectedPartKey
                        ) {
                            throw CdkSecurityException("Arquivo temporário de atualização alterado antes da remoção.")
                        }
                        updatesStream.deleteFile(partName)
                        partRemoved = true
                    } else {
                        if (!canSafelyDeleteByPath(anchoredDir, targetDirPath)) {
                            throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
                        }
                        val partAttrsNow = readEntryAttributes(null, partName, partPath)
                        if (partAttrsNow == null ||
                            !partAttrsNow.isRegularFile ||
                            partAttrsNow.isSymbolicLink ||
                            partAttrsNow.fileKey() != expectedPartKey
                        ) {
                            throw CdkSecurityException("Arquivo temporário de atualização alterado antes da remoção.")
                        }
                        Files.deleteIfExists(partPath)
                        partRemoved = true
                    }
                } else {
                    if (!verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
                        throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
                    }
                    if (Files.exists(targetFilePath, LinkOption.NOFOLLOW_LINKS)) {
                        throw FileAlreadyExistsException(targetFilePath.toString())
                    }
                    Files.move(partPath, targetFilePath)
                    targetCreated = true
                    partRemoved = true
                    if (!verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
                        throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
                    }
                    val targetAttrs = readEntryAttributes(updatesStream, targetEntryName, targetFilePath)
                    if (targetAttrs == null ||
                        !targetAttrs.isRegularFile ||
                        targetAttrs.isSymbolicLink ||
                        targetAttrs.fileKey() != expectedPartKey
                    ) {
                        throw CdkSecurityException("Falha ao validar publicação exclusiva do APK de atualização.")
                    }
                    onAfterTargetLinkedForTest?.invoke(targetFile)
                }
                verifyPublishedTargetContent(
                    updatesStream = updatesStream,
                    anchoredDir = anchoredDir,
                    targetDirPath = targetDirPath,
                    entryName = targetEntryName,
                    entryPath = targetFilePath,
                    expectedFileKey = expectedPartKey,
                    expectedSize = totalWritten,
                    expectedSha256 = expectedSha256,
                )
                published = true
                return targetFile
            } finally {
                val expectedPartKey = partKeyCreated
                if (targetCreated && !published && expectedPartKey != null) {
                    deleteVerifiedEntryQuietly(
                        updatesStream = updatesStream,
                        anchoredDir = anchoredDir,
                        targetDirPath = targetDirPath,
                        entryName = targetEntryName,
                        entryPath = targetFilePath,
                        expectedFileKey = expectedPartKey,
                    )
                }
                if (partCreated && !published && !partRemoved && expectedPartKey != null) {
                    deleteVerifiedEntryQuietly(
                        updatesStream = updatesStream,
                        anchoredDir = anchoredDir,
                        targetDirPath = targetDirPath,
                        entryName = partName,
                        entryPath = partPath,
                        expectedFileKey = expectedPartKey,
                    )
                }
            }
        }
    }

    private fun validateTargetDirectory(targetDir: File, createIfMissing: Boolean) {
        targetDir.parentFile?.toPath()?.let { parentPath ->
            if (Files.isSymbolicLink(parentPath) ||
                (Files.exists(parentPath, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isDirectory(parentPath, LinkOption.NOFOLLOW_LINKS))
            ) {
                throw CdkSecurityException("Diretório pai inválido para atualização.")
            }
        }
        val targetDirPath = targetDir.toPath()
        if (Files.isSymbolicLink(targetDirPath)) {
            throw CdkSecurityException("Diretório de destino inválido para atualização.")
        }
        if (Files.exists(targetDirPath, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(targetDirPath, LinkOption.NOFOLLOW_LINKS)) {
                throw CdkSecurityException("Diretório de destino inválido para atualização.")
            }
        } else if (createIfMissing) {
            Files.createDirectories(targetDirPath)
        } else {
            throw CdkSecurityException("Diretório de destino inválido para atualização.")
        }
        if (Files.isSymbolicLink(targetDirPath) || !Files.isDirectory(targetDirPath, LinkOption.NOFOLLOW_LINKS)) {
            throw CdkSecurityException("Diretório de destino inválido para atualização.")
        }
    }

    private fun readLimited(input: InputStream?, limit: Long): ByteArray {
        val stream = input ?: throw IOException("Resposta sem conteúdo")
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw CdkSecurityException("Resposta excede o limite de $limit bytes")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun readEntryAttributes(
        updatesStream: SecureDirectoryStream<Path>?,
        entryName: Path,
        entryPath: Path,
    ): BasicFileAttributes? = try {
        if (updatesStream != null) {
            updatesStream
                .getFileAttributeView(entryName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                ?.readAttributes()
        } else {
            Files.readAttributes(entryPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }
    } catch (_: NoSuchFileException) {
        null
    }

    private fun openReadChannelNoFollow(
        updatesStream: SecureDirectoryStream<Path>?,
        entryName: Path,
        entryPath: Path,
    ): SeekableByteChannel {
        val readOptions: Set<OpenOption> = setOf(
            StandardOpenOption.READ,
            LinkOption.NOFOLLOW_LINKS,
        )
        return if (updatesStream != null) {
            updatesStream.newByteChannel(entryName, readOptions)
        } else {
            Files.newByteChannel(entryPath, readOptions)
        }
    }

    private fun confirmOpenChannelMatchesEntry(
        outChannel: FileChannel,
        updatesStream: SecureDirectoryStream<Path>?,
        anchoredDir: AnchoredTargetDir,
        targetDirPath: Path,
        entryName: Path,
        entryPath: Path,
        expectedSize: Long,
        expectedFileKey: Any?,
        onConfirmedFileKey: ((Any) -> Unit)? = null,
    ): Any {
        if (updatesStream == null && !verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
            throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
        }
        val outSizeBefore = try {
            outChannel.size()
        } catch (e: IOException) {
            throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.", e)
        }
        if (outSizeBefore != expectedSize) {
            throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
        }
        val attrsBefore = readEntryAttributes(updatesStream, entryName, entryPath)
        val fileKeyBefore = attrsBefore?.fileKey()
        if (attrsBefore == null ||
            !attrsBefore.isRegularFile ||
            attrsBefore.isSymbolicLink ||
            attrsBefore.size() != expectedSize ||
            fileKeyBefore == null ||
            (expectedFileKey != null && fileKeyBefore != expectedFileKey)
        ) {
            throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
        }
        val probe = try {
            openReadChannelNoFollow(updatesStream, entryName, entryPath)
        } catch (e: IOException) {
            throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.", e)
        }
        val nonceLen = 32 + secureRandom.nextInt(33)
        val nonce = ByteArray(nonceLen).also { secureRandom.nextBytes(it) }
        val echoed = ByteArray(nonceLen)
        try {
            probe.use { channel ->
                val probeChannel = channel as? FileChannel
                    ?: throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
                val probeSizeBefore = try {
                    probeChannel.size()
                } catch (e: IOException) {
                    throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.", e)
                }
                if (probeSizeBefore != expectedSize) {
                    throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
                }
                try {
                    outChannel.position(expectedSize)
                    val nonceBuf = ByteBuffer.wrap(nonce)
                    while (nonceBuf.hasRemaining()) {
                        val written = outChannel.write(nonceBuf)
                        if (written <= 0) {
                            throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
                        }
                    }
                    if (outChannel.size() != expectedSize + nonceLen) {
                        throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
                    }
                    if (probeChannel.size() != expectedSize + nonceLen) {
                        throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
                    }
                    probeChannel.position(expectedSize)
                    val echoedBuf = ByteBuffer.wrap(echoed)
                    while (echoedBuf.hasRemaining()) {
                        val read = probeChannel.read(echoedBuf)
                        if (read < 0) {
                            throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
                        }
                    }
                    if (!MessageDigest.isEqual(nonce, echoed)) {
                        throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
                    }
                    if (updatesStream == null && !verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
                        throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
                    }
                    val attrsMid = readEntryAttributes(updatesStream, entryName, entryPath)
                    if (attrsMid == null ||
                        !attrsMid.isRegularFile ||
                        attrsMid.isSymbolicLink ||
                        attrsMid.size() != expectedSize + nonceLen ||
                        attrsMid.fileKey() != fileKeyBefore
                    ) {
                        throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
                    }
                    onConfirmedFileKey?.invoke(fileKeyBefore)
                    outChannel.truncate(expectedSize)
                    outChannel.position(expectedSize)
                    if (expectedSize > 0L) {
                        outChannel.force(true)
                    }
                    if (outChannel.size() != expectedSize || probeChannel.size() != expectedSize) {
                        throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
                    }
                } catch (e: CdkSecurityException) {
                    throw e
                } catch (e: IOException) {
                    throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.", e)
                } finally {
                    runCatching {
                        outChannel.truncate(expectedSize)
                        outChannel.position(expectedSize)
                    }
                }
            }
        } finally {
            nonce.fill(0)
            echoed.fill(0)
        }
        if (updatesStream == null && !verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
            throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
        }
        val attrsAfter = readEntryAttributes(updatesStream, entryName, entryPath)
        if (attrsAfter == null ||
            !attrsAfter.isRegularFile ||
            attrsAfter.isSymbolicLink ||
            attrsAfter.size() != expectedSize ||
            attrsAfter.fileKey() != fileKeyBefore
        ) {
            throw CdkSecurityException("Arquivo temporário de atualização alterado durante a gravação.")
        }
        return fileKeyBefore
    }

    private fun verifyPublishedTargetContent(
        updatesStream: SecureDirectoryStream<Path>?,
        anchoredDir: AnchoredTargetDir,
        targetDirPath: Path,
        entryName: Path,
        entryPath: Path,
        expectedFileKey: Any,
        expectedSize: Long,
        expectedSha256: ByteArray,
    ) {
        if (!verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
            throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
        }
        val attrsBefore = readEntryAttributes(updatesStream, entryName, entryPath)
        if (attrsBefore == null ||
            !attrsBefore.isRegularFile ||
            attrsBefore.isSymbolicLink ||
            attrsBefore.size() != expectedSize ||
            attrsBefore.fileKey() != expectedFileKey
        ) {
            throw CdkSecurityException("Integridade do APK publicado inválida antes da verificação.")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val readChannel = try {
            openReadChannelNoFollow(updatesStream, entryName, entryPath)
        } catch (e: IOException) {
            throw CdkSecurityException("Falha ao ler APK publicado para verificação de integridade.", e)
        }
        var totalRead = 0L
        readChannel.use { channel ->
            val raw = ByteArray(64 * 1024)
            val buffer = ByteBuffer.wrap(raw)
            try {
                while (true) {
                    buffer.clear()
                    val n = channel.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    totalRead += n
                    if (totalRead > expectedSize) {
                        throw CdkSecurityException("Tamanho do APK publicado excede o esperado.")
                    }
                    digest.update(raw, 0, n)
                }
            } catch (e: CdkSecurityException) {
                throw e
            } catch (e: IOException) {
                throw CdkSecurityException("Falha ao ler APK publicado para verificação de integridade.", e)
            }
        }
        val actualSha256 = digest.digest()
        if (totalRead != expectedSize || !MessageDigest.isEqual(expectedSha256, actualSha256)) {
            throw CdkSecurityException("Resumo criptográfico do APK publicado diverge do conteúdo gravado.")
        }
        if (!verifyAnchoredDirIdentity(anchoredDir, targetDirPath)) {
            throw CdkSecurityException("Diretório de destino alterado durante a atualização.")
        }
        val attrsAfter = readEntryAttributes(updatesStream, entryName, entryPath)
        if (attrsAfter == null ||
            !attrsAfter.isRegularFile ||
            attrsAfter.isSymbolicLink ||
            attrsAfter.size() != expectedSize ||
            attrsAfter.fileKey() != expectedFileKey
        ) {
            throw CdkSecurityException("Integridade do APK publicado alterada durante a verificação.")
        }
    }

    private fun deleteVerifiedEntryQuietly(
        updatesStream: SecureDirectoryStream<Path>?,
        anchoredDir: AnchoredTargetDir,
        targetDirPath: Path,
        entryName: Path,
        entryPath: Path,
        expectedFileKey: Any,
    ) {
        runCatching {
            if (updatesStream != null) {
                val attrs = readEntryAttributes(updatesStream, entryName, entryPath) ?: return@runCatching
                if (attrs.isRegularFile && !attrs.isSymbolicLink && attrs.fileKey() == expectedFileKey) {
                    updatesStream.deleteFile(entryName)
                }
            } else if (canSafelyDeleteByPath(anchoredDir, targetDirPath)) {
                val attrs = readEntryAttributes(null, entryName, entryPath) ?: return@runCatching
                if (attrs.isRegularFile &&
                    !attrs.isSymbolicLink &&
                    attrs.fileKey() == expectedFileKey &&
                    canSafelyDeleteByPath(anchoredDir, targetDirPath)
                ) {
                    Files.deleteIfExists(entryPath)
                }
            }
        }
    }

    private fun verifyOpenedStreamIdentity(
        stream: SecureDirectoryStream<Path>,
        expectedKey: Any,
    ) {
        val openedAttrs = try {
            stream.getFileAttributeView(BasicFileAttributeView::class.java)?.readAttributes()
        } catch (e: Exception) {
            throw CdkSecurityException("Identidade do diretório de atualização alterada.", e)
        }
        val openedKey = openedAttrs?.fileKey()
        if (openedAttrs == null ||
            !openedAttrs.isDirectory ||
            openedAttrs.isSymbolicLink ||
            openedKey == null ||
            openedKey != expectedKey
        ) {
            throw CdkSecurityException("Identidade do diretório de atualização alterada.")
        }
    }

    private fun openAnchoredTargetDir(targetDir: File): AnchoredTargetDir {
        val targetDirPath = targetDir.toPath().toAbsolutePath()
        val parentPath = targetDirPath.parent
        val dirName = targetDirPath.fileName
        if (parentPath != null && dirName != null) {
            val expectedParentAttrs = Files.readAttributes(
                parentPath,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            val expectedParentKey = expectedParentAttrs.fileKey()
            if (!expectedParentAttrs.isDirectory || expectedParentAttrs.isSymbolicLink || expectedParentKey == null) {
                throw CdkSecurityException("Diretório pai inválido para atualização.")
            }
            val parentStream = Files.newDirectoryStream(parentPath)
            if (parentStream is SecureDirectoryStream<Path>) {
                try {
                    verifyOpenedStreamIdentity(parentStream, expectedParentKey)
                    val childAttrs = parentStream
                        .getFileAttributeView(dirName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                        ?.readAttributes()
                        ?: throw CdkSecurityException("Diretório de destino inválido para atualização.")
                    val expectedChildKey = childAttrs.fileKey()
                    if (!childAttrs.isDirectory || childAttrs.isSymbolicLink || expectedChildKey == null) {
                        throw CdkSecurityException("Diretório de destino inválido para atualização.")
                    }
                    val updatesStream = parentStream.newDirectoryStream(dirName, LinkOption.NOFOLLOW_LINKS)
                    try {
                        verifyOpenedStreamIdentity(updatesStream, expectedChildKey)
                    } catch (e: Exception) {
                        runCatching { updatesStream.close() }
                        throw e
                    }
                    return AnchoredTargetDir(
                        updatesStream = updatesStream,
                        dirKey = expectedChildKey,
                        parentPath = parentPath,
                        parentKey = expectedParentKey,
                    )
                } catch (e: CdkSecurityException) {
                    throw e
                } catch (e: IOException) {
                    throw CdkSecurityException("Diretório de destino inválido para atualização.", e)
                } finally {
                    runCatching { parentStream.close() }
                }
            } else {
                runCatching { parentStream.close() }
                val dirAttrs = Files.readAttributes(
                    targetDirPath,
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
                val expectedDirKey = dirAttrs.fileKey()
                if (!dirAttrs.isDirectory || dirAttrs.isSymbolicLink || expectedDirKey == null) {
                    throw CdkSecurityException("Diretório de destino inválido para atualização.")
                }
                return AnchoredTargetDir(
                    updatesStream = null,
                    dirKey = expectedDirKey,
                    parentPath = parentPath,
                    parentKey = expectedParentKey,
                )
            }
        }
        val expectedDirAttrs = Files.readAttributes(
            targetDirPath,
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        val expectedDirKey = expectedDirAttrs.fileKey()
        if (!expectedDirAttrs.isDirectory || expectedDirAttrs.isSymbolicLink || expectedDirKey == null) {
            throw CdkSecurityException("Diretório de destino inválido para atualização.")
        }
        val stream = Files.newDirectoryStream(targetDirPath)
        val secureStream = if (stream is SecureDirectoryStream<Path>) {
            try {
                verifyOpenedStreamIdentity(stream, expectedDirKey)
            } catch (e: Exception) {
                runCatching { stream.close() }
                throw e
            }
            stream
        } else {
            runCatching { stream.close() }
            null
        }
        return AnchoredTargetDir(
            updatesStream = secureStream,
            dirKey = expectedDirKey,
            parentPath = null,
            parentKey = null,
        )
    }

    private fun verifyAnchoredDirIdentity(anchoredDir: AnchoredTargetDir, targetDirPath: Path): Boolean {
        if (anchoredDir.dirKey == null) {
            return anchoredDir.updatesStream != null
        }
        return canSafelyDeleteByPath(anchoredDir, targetDirPath)
    }

    private fun canSafelyDeleteByPath(anchoredDir: AnchoredTargetDir, targetDirPath: Path): Boolean {
        val expectedDirKey = anchoredDir.dirKey ?: return false
        return try {
            if (Files.isSymbolicLink(targetDirPath)) return false
            val dirAttrsNow = Files.readAttributes(
                targetDirPath,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            if (!dirAttrsNow.isDirectory || dirAttrsNow.isSymbolicLink || dirAttrsNow.fileKey() != expectedDirKey) {
                return false
            }
            val parentPath = anchoredDir.parentPath
            if (parentPath != null) {
                val expectedParentKey = anchoredDir.parentKey ?: return false
                if (Files.isSymbolicLink(parentPath)) return false
                val parentAttrsNow = Files.readAttributes(
                    parentPath,
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
                if (!parentAttrsNow.isDirectory ||
                    parentAttrsNow.isSymbolicLink ||
                    parentAttrsNow.fileKey() != expectedParentKey
                ) {
                    return false
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun enforceReadOnlyOrThrow(
        targetFile: File,
        updatesStream: SecureDirectoryStream<Path>?,
        entryName: Path,
    ) {
        val enforcer = readOnlyEnforcerForTest ?: ::defaultEnforceReadOnly
        val applied = try {
            enforcer(targetFile, updatesStream, entryName)
        } catch (e: CdkSecurityException) {
            throw e
        } catch (e: Exception) {
            throw CdkSecurityException("Não foi possível tornar o APK de atualização somente leitura.", e)
        }
        if (!applied) {
            throw CdkSecurityException("Não foi possível tornar o APK de atualização somente leitura.")
        }
    }

    private fun defaultEnforceReadOnly(
        targetFile: File,
        updatesStream: SecureDirectoryStream<Path>?,
        entryName: Path,
    ): Boolean {
        val posixView = if (updatesStream != null) {
            runCatching {
                updatesStream.getFileAttributeView(
                    entryName,
                    PosixFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            }.getOrNull()
        } else {
            runCatching {
                Files.getFileAttributeView(
                    targetFile.toPath(),
                    PosixFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            }.getOrNull()
        }
        if (posixView != null) {
            return try {
                posixView.setPermissions(setOf(PosixFilePermission.OWNER_READ))
                val perms = posixView.readAttributes().permissions()
                PosixFilePermission.OWNER_WRITE !in perms &&
                    PosixFilePermission.GROUP_WRITE !in perms &&
                    PosixFilePermission.OTHERS_WRITE !in perms
            } catch (_: UnsupportedOperationException) {
                targetFile.setReadOnly() && !targetFile.canWrite()
            }
        }
        return targetFile.setReadOnly() && !targetFile.canWrite()
    }

    companion object {
        const val DEFAULT_LATEST_RELEASE_URL = "https://api.github.com/repos/rorati/CellDroidKit/releases/latest"
        const val CACHE_DIR_NAME = "app_updates"
        const val MAX_APK_BYTES: Long = 150L * 1024L * 1024L
        private const val MAX_METADATA_BYTES: Long = 1024L * 1024L
        private const val USER_AGENT = "CellDroidKit"
        private val secureRandom = SecureRandom()

        internal fun requireHttps(url: String): String {
            if (!url.startsWith("https://", ignoreCase = true)) {
                throw CdkSecurityException("Somente URLs HTTPS são aceitas para atualizações do aplicativo")
            }
            return url
        }

        internal fun isSafeHeaderValue(value: String): Boolean = value.none { it < ' ' || it == '\u007F' }

        internal fun normalizeVersion(raw: String): String =
            raw.trim().removePrefix("v").removePrefix("V")

        /**
         * Verifica se [raw] representa uma versão publicada válida para comparação SemVer
         * (ao menos `major.minor` numéricos e sufixos válidos).
         */
        fun isValidPublishedVersion(raw: String?): Boolean {
            if (raw.isNullOrBlank()) return false
            val clean = normalizeVersion(raw).substringBefore('+')
            if (clean.isEmpty()) return false
            val corePart = clean.substringBefore('-')
            val segments = corePart.split('.')
            if (segments.size < 2) return false
            if (segments.any { it.isEmpty() || it.any { ch -> !ch.isDigit() } }) return false
            val prePart = clean.substringAfter('-', missingDelimiterValue = "")
            if ('-' in clean && prePart.isEmpty()) return false
            if (prePart.isNotEmpty() && prePart.any { ch -> !ch.isLetterOrDigit() && ch != '.' && ch != '-' }) {
                return false
            }
            return true
        }

        /**
         * Verifica se o aparelho tem acesso validado à internet (estar apenas em Wi-Fi sem saída
         * externa retorna `false`).
         */
        fun hasValidatedInternetAccess(context: Context): Boolean = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)

        internal fun sanitizeApkFileName(name: String): String {
            val leaf = name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "celldroidkit-update.apk" }
            val safe = buildString {
                leaf.forEach { ch ->
                    append(if (ch.isLetterOrDigit() || ch == '.' || ch == '-' || ch == '_') ch else '_')
                }
            }
            return if (safe.endsWith(".apk", ignoreCase = true)) safe else "$safe.apk"
        }

        /**
         * Compara versões SemVer (`< 0` se [current] < [candidate], `0` se iguais, `> 0` se maior).
         */
        fun compareSemanticVersions(current: String, candidate: String): Int {
            val a = parseVersion(current)
            val b = parseVersion(candidate)
            for (i in 0 until maxOf(a.core.size, b.core.size)) {
                val ai = a.core.getOrElse(i) { 0 }
                val bi = b.core.getOrElse(i) { 0 }
                if (ai != bi) return ai.compareTo(bi)
            }
            if (a.preRelease.isEmpty() && b.preRelease.isEmpty()) return 0
            if (a.preRelease.isEmpty()) return 1
            if (b.preRelease.isEmpty()) return -1
            for (i in 0 until maxOf(a.preRelease.size, b.preRelease.size)) {
                val ap = a.preRelease.getOrNull(i) ?: return -1
                val bp = b.preRelease.getOrNull(i) ?: return 1
                val an = ap.toIntOrNull()
                val bn = bp.toIntOrNull()
                val cmp = when {
                    an != null && bn != null -> an.compareTo(bn)
                    an != null -> -1
                    bn != null -> 1
                    else -> ap.compareTo(bp)
                }
                if (cmp != 0) return cmp
            }
            return 0
        }

        internal fun selectBestApkAsset(assets: List<GithubAssetDto>, preferredAbi: String): GithubAssetDto? {
            val apks = assets.filter {
                it.name.endsWith(".apk", ignoreCase = true) && !it.browserDownloadUrl.isNullOrBlank()
            }
            if (apks.isEmpty()) return null
            if (preferredAbi.isNotBlank()) {
                apks.firstOrNull { it.name.contains(preferredAbi, ignoreCase = true) }?.let { return it }
            }
            apks.firstOrNull { it.name.contains("universal", ignoreCase = true) }?.let { return it }
            return apks.first()
        }

        fun needsUnknownSourcesPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()

        fun buildUnknownSourcesSettingsIntent(context: Context): Intent =
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun buildInstallApkIntent(context: Context, apkFile: File): Intent {
            val uri = FileProvider.getUriForFile(
                context,
                WebmanBridgeContract.fileProviderAuthority(context.packageName),
                apkFile,
            )
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newUri(context.contentResolver, "CellDroidKit Update", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        private data class ParsedVersion(val core: List<Int>, val preRelease: List<String>)

        private fun parseVersion(raw: String): ParsedVersion {
            val clean = normalizeVersion(raw).substringBefore('+')
            val parts = clean.split('-', limit = 2)
            val core = parts[0].split('.').map { seg -> seg.toIntOrNull() ?: 0 }
            val pre = if (parts.size > 1 && parts[1].isNotBlank()) parts[1].split('.') else emptyList()
            return ParsedVersion(core, pre)
        }
    }
}
