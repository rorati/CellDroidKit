package dev.celldroid.kit.update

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
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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
class AppUpdateClient(
    private val cacheDir: File,
    private val transport: CdkHttpTransport = HttpUrlConnectionTransport(),
    private val latestReleaseUrl: String = DEFAULT_LATEST_RELEASE_URL,
    private val maxApkBytes: Long = MAX_APK_BYTES,
) {
    constructor(context: Context) : this(File(context.applicationContext.cacheDir, CACHE_DIR_NAME))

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
        if (!targetDir.isDirectory) targetDir.mkdirs()
        val safeName = sanitizeApkFileName(release.apkAssetName ?: "celldroidkit-${release.versionName}.apk")
        val targetFile = File(targetDir, safeName)
        val partFile = File(targetDir, "$safeName.part")
        val headers = linkedMapOf(
            "Accept" to "application/octet-stream",
            "User-Agent" to USER_AGENT,
        )
        bearerToken?.trim()?.takeIf { it.isNotEmpty() && isSafeHeaderValue(it) }?.let { token ->
            if (GithubReleaseCatalogClient.isTrustedAuthDestination(url, listOf(latestReleaseUrl))) {
                headers["Authorization"] = "Bearer $token"
            }
        }
        try {
            transport.execute(CdkHttpRequest(url, headers)).use { response ->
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
                FileOutputStream(partFile).use { out ->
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
                        out.write(buffer, 0, n)
                        onProgress(total, contentLength)
                    }
                    if (total == 0L || (release.apkSizeBytes > 0L && total != release.apkSizeBytes)) {
                        throw IOException("Download incompleto do APK ($total bytes).")
                    }
                    out.flush()
                    out.fd.sync()
                }
            }
            moveAtomically(partFile, targetFile)
            return targetFile
        } finally {
            if (partFile.exists()) partFile.delete()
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

    private fun moveAtomically(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val DEFAULT_LATEST_RELEASE_URL = "https://api.github.com/repos/rorati/CellDroidKit/releases/latest"
        const val CACHE_DIR_NAME = "app_updates"
        const val MAX_APK_BYTES: Long = 150L * 1024L * 1024L
        private const val MAX_METADATA_BYTES: Long = 1024L * 1024L
        private const val USER_AGENT = "CellDroidKit"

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
