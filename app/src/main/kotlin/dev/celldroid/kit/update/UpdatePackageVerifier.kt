package dev.celldroid.kit.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal enum class UpdateVerificationFailure {
    INVALID_PATH,
    UNREADABLE_ARCHIVE,
    PACKAGE_MISMATCH,
    VERSION_MISMATCH,
    VERSION_NOT_NEWER,
    DEBUGGABLE_ARCHIVE,
    SIGNATURE_MISSING,
    SIGNATURE_MISMATCH,
    SIGNATURE_LEGACY_ROTATION_AMBIGUOUS,
}

internal sealed interface UpdateVerificationResult {
    data object Accepted : UpdateVerificationResult
    data class Rejected(val reason: UpdateVerificationFailure) : UpdateVerificationResult
}

/** Compare the actual archive to the installed app before handing it to the system installer. */
internal object UpdatePackageVerifier {
    private data class ExtractedSigners(
        val activeDigests: Set<String>,
        val historyDigests: Set<String>,
        val hasMultipleSigners: Boolean,
        val usedLegacyFallback: Boolean,
        val hasPastSigningCertificates: Boolean,
    )

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    private fun hasParentTraversalSegment(path: Path): Boolean {
        for (i in 0 until path.nameCount) {
            if (path.getName(i).toString() == "..") return true
        }
        return false
    }

    private fun extractRelativeSegmentsUnder(updatesDir: File, targetFile: File): List<String>? {
        val rawDirPath = updatesDir.toPath()
        val rawTargetPath = targetFile.toPath()
        if (hasParentTraversalSegment(rawDirPath) || hasParentTraversalSegment(rawTargetPath)) {
            return null
        }
        val absDirPath = rawDirPath.toAbsolutePath()
        val absTargetPath = rawTargetPath.toAbsolutePath()
        val updatesCanonical = updatesDir.canonicalFile.toPath().normalize()
        val relativeSegments: List<String> = when {
            absTargetPath.startsWith(absDirPath) && absTargetPath.nameCount > absDirPath.nameCount ->
                (absDirPath.nameCount until absTargetPath.nameCount).map { absTargetPath.getName(it).toString() }
            absTargetPath.startsWith(updatesCanonical) && absTargetPath.nameCount > updatesCanonical.nameCount ->
                (updatesCanonical.nameCount until absTargetPath.nameCount).map {
                    absTargetPath.getName(it).toString()
                }
            else -> return null
        }
        if (relativeSegments.isEmpty()) return null
        if (relativeSegments.any { it.isEmpty() || it == "." || it == ".." }) return null
        return relativeSegments
    }

    private fun hasNoSymlinkStepsFromDir(updatesDir: File, targetFile: File): Boolean {
        return try {
            val rawDirPath = updatesDir.toPath()
            val rawTargetPath = targetFile.toPath()
            if (hasParentTraversalSegment(rawDirPath) || hasParentTraversalSegment(rawTargetPath)) {
                return false
            }
            val absDirPath = rawDirPath.toAbsolutePath()
            val absTargetPath = rawTargetPath.toAbsolutePath()
            if (!Files.exists(absDirPath, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(absDirPath) ||
                !Files.isDirectory(absDirPath, LinkOption.NOFOLLOW_LINKS)
            ) {
                return false
            }
            if (!Files.exists(absTargetPath, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(absTargetPath)
            ) {
                return false
            }
            val updatesCanonical = updatesDir.canonicalFile.toPath().normalize()
            val relativeSegments = extractRelativeSegmentsUnder(updatesDir, targetFile) ?: return false
            var step: Path = updatesCanonical
            for (i in relativeSegments.indices) {
                val segment = relativeSegments[i]
                step = step.resolve(segment)
                if (!Files.exists(step, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(step)) {
                    return false
                }
                if (i < relativeSegments.lastIndex && !Files.isDirectory(step, LinkOption.NOFOLLOW_LINKS)) {
                    return false
                }
            }
            val candidateCanonical = targetFile.canonicalFile.toPath().normalize()
            candidateCanonical.startsWith(updatesCanonical) && candidateCanonical != updatesCanonical
        } catch (_: Exception) {
            false
        }
    }

    internal fun hasNoSymlinkChainUnder(
        trustedCacheDir: File,
        updatesDir: File,
        targetFile: File,
    ): Boolean {
        return try {
            val rawCachePath = trustedCacheDir.toPath()
            if (hasParentTraversalSegment(rawCachePath)) return false
            val cachePath = rawCachePath.toAbsolutePath()
            if (!Files.exists(cachePath, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(cachePath) ||
                !Files.isDirectory(cachePath, LinkOption.NOFOLLOW_LINKS)
            ) {
                return false
            }
            val dirPath = updatesDir.toPath().toAbsolutePath()
            if (!Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(dirPath) ||
                !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)
            ) {
                return false
            }
            val directChildInCache = cachePath.resolve(AppUpdateClient.CACHE_DIR_NAME)
            if (!Files.exists(directChildInCache, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(directChildInCache) ||
                !Files.isDirectory(directChildInCache, LinkOption.NOFOLLOW_LINKS)
            ) {
                return false
            }
            val cacheCanonical = trustedCacheDir.canonicalFile.toPath().normalize()
            val updatesCanonical = updatesDir.canonicalFile.toPath().normalize()
            if (updatesCanonical.parent != cacheCanonical ||
                updatesCanonical.fileName?.toString() != AppUpdateClient.CACHE_DIR_NAME
            ) {
                return false
            }
            hasNoSymlinkStepsFromDir(updatesDir, targetFile)
        } catch (_: Exception) {
            false
        }
    }

    internal fun deleteSafeUpdateArchive(
        file: File,
        cacheDir: File,
        forceFallback: Boolean = false,
    ): Boolean {
        return try {
            val rawCachePath = cacheDir.toPath()
            val rawFilePath = file.toPath()
            if (hasParentTraversalSegment(rawCachePath) || hasParentTraversalSegment(rawFilePath)) {
                return false
            }
            val updatesDir = File(cacheDir, AppUpdateClient.CACHE_DIR_NAME)
            if (!hasNoSymlinkChainUnder(cacheDir, updatesDir, file)) {
                return false
            }
            val relativeSegments = extractRelativeSegmentsUnder(updatesDir, file) ?: return false
            val cachePath = rawCachePath.toAbsolutePath()
            val expectedCacheAttrs = Files.readAttributes(
                cachePath,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            val expectedCacheKey = expectedCacheAttrs.fileKey()
            if (!expectedCacheAttrs.isDirectory || expectedCacheAttrs.isSymbolicLink || expectedCacheKey == null) {
                return false
            }
            if (!forceFallback) {
                val rootStream = Files.newDirectoryStream(cachePath)
                if (rootStream is SecureDirectoryStream<Path>) {
                    val openedAttrs = try {
                        rootStream
                            .getFileAttributeView(BasicFileAttributeView::class.java)
                            ?.readAttributes()
                    } catch (_: Exception) {
                        runCatching { rootStream.close() }
                        return false
                    }
                    val openedKey = openedAttrs?.fileKey()
                    if (openedAttrs == null ||
                        !openedAttrs.isDirectory ||
                        openedAttrs.isSymbolicLink ||
                        openedKey == null ||
                        openedKey != expectedCacheKey
                    ) {
                        runCatching { rootStream.close() }
                        return false
                    }
                    return deleteWithSecureDirectoryStream(rootStream, relativeSegments)
                }
                runCatching { rootStream.close() }
            }
            deleteWithFileKeyFallback(cachePath, relativeSegments)
        } catch (_: Exception) {
            false
        }
    }

    private fun deleteWithSecureDirectoryStream(
        cacheStream: SecureDirectoryStream<Path>,
        relativeSegments: List<String>,
    ): Boolean {
        var currentStream: SecureDirectoryStream<Path> = cacheStream
        return try {
            val directorySteps = buildList {
                add(AppUpdateClient.CACHE_DIR_NAME)
                addAll(relativeSegments.dropLast(1))
            }
            for (segment in directorySteps) {
                val segPath = Paths.get(segment)
                val segAttrs = currentStream
                    .getFileAttributeView(segPath, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                    ?.readAttributes()
                    ?: return false
                val expectedSegKey = segAttrs.fileKey()
                if (!segAttrs.isDirectory || segAttrs.isSymbolicLink || expectedSegKey == null) {
                    return false
                }
                val nextStream = currentStream.newDirectoryStream(segPath, LinkOption.NOFOLLOW_LINKS)
                val openedSegAttrs = try {
                    nextStream
                        .getFileAttributeView(BasicFileAttributeView::class.java)
                        ?.readAttributes()
                } catch (_: Exception) {
                    runCatching { nextStream.close() }
                    return false
                }
                val openedSegKey = openedSegAttrs?.fileKey()
                if (openedSegAttrs == null ||
                    !openedSegAttrs.isDirectory ||
                    openedSegAttrs.isSymbolicLink ||
                    openedSegKey == null ||
                    openedSegKey != expectedSegKey
                ) {
                    runCatching { nextStream.close() }
                    return false
                }
                val previous = currentStream
                currentStream = nextStream
                runCatching { previous.close() }
            }
            val leafName = Paths.get(relativeSegments.last())
            val leafAttrs = currentStream
                .getFileAttributeView(leafName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                ?.readAttributes()
                ?: return false
            if (!leafAttrs.isRegularFile || leafAttrs.isSymbolicLink || leafAttrs.fileKey() == null) {
                return false
            }
            currentStream.deleteFile(leafName)
            true
        } catch (_: NoSuchFileException) {
            false
        } catch (_: Exception) {
            false
        } finally {
            runCatching { currentStream.close() }
        }
    }

    private fun deleteWithFileKeyFallback(
        cachePath: Path,
        relativeSegments: List<String>,
    ): Boolean {
        val dirChain = mutableListOf<Path>()
        dirChain.add(cachePath)
        var step = cachePath.resolve(AppUpdateClient.CACHE_DIR_NAME)
        dirChain.add(step)
        for (segment in relativeSegments.dropLast(1)) {
            step = step.resolve(segment)
            dirChain.add(step)
        }
        val leafPath = step.resolve(relativeSegments.last())
        val capturedKeys = ArrayList<Any>(dirChain.size)
        for (dir in dirChain) {
            if (Files.isSymbolicLink(dir)) return false
            val attrs = Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isDirectory || attrs.isSymbolicLink) return false
            val key = attrs.fileKey() ?: return false
            capturedKeys += key
        }
        // Revalida toda a cadeia e a folha imediatamente antes de excluir por caminho
        for (i in dirChain.indices) {
            val dir = dirChain[i]
            if (Files.isSymbolicLink(dir)) return false
            val attrsNow = Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val keyNow = attrsNow.fileKey()
            if (!attrsNow.isDirectory || attrsNow.isSymbolicLink || keyNow == null || keyNow != capturedKeys[i]) {
                return false
            }
        }
        if (Files.isSymbolicLink(leafPath)) return false
        val leafAttrs = Files.readAttributes(leafPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!leafAttrs.isRegularFile || leafAttrs.isSymbolicLink || leafAttrs.fileKey() == null) {
            return false
        }
        return Files.deleteIfExists(leafPath)
    }

    internal fun isSafeUpdateArchivePath(
        file: File,
        updatesDir: File,
        maxBytes: Long = AppUpdateClient.MAX_APK_BYTES,
        cacheDir: File? = updatesDir.parentFile,
    ): Boolean {
        if (maxBytes < 1L) return false
        return try {
            val chainSafe = if (cacheDir != null) {
                hasNoSymlinkChainUnder(cacheDir, updatesDir, file)
            } else {
                hasNoSymlinkStepsFromDir(updatesDir, file)
            }
            if (!chainSafe) return false
            val path = file.toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(path) ||
                !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
            ) {
                return false
            }
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || attrs.isSymbolicLink) {
                return false
            }
            attrs.size() in 1L..maxBytes
        } catch (_: Exception) {
            false
        }
    }

    internal fun verifySnapshot(
        installedPackageName: String,
        installedVersionCode: Long,
        currentActiveDigests: Set<String>,
        currentHasMultipleSigners: Boolean,
        archivePackageName: String?,
        archiveVersionName: String?,
        archiveVersionCode: Long,
        archiveIsDebuggable: Boolean,
        expectedVersion: String,
        archiveActiveDigests: Set<String>,
        archiveHistoryDigests: Set<String>,
        archiveHasMultipleSigners: Boolean,
        currentHasPastSigningCertificates: Boolean = false,
        currentUsedLegacyFallback: Boolean = false,
        archiveUsedLegacyFallback: Boolean = false,
    ): UpdateVerificationResult {
        if (archivePackageName != installedPackageName) {
            return UpdateVerificationResult.Rejected(UpdateVerificationFailure.PACKAGE_MISMATCH)
        }
        val normalizedArchiveVersion = AppUpdateClient.normalizeVersion(archiveVersionName.orEmpty())
        val normalizedExpectedVersion = AppUpdateClient.normalizeVersion(expectedVersion)
        if (normalizedExpectedVersion.isEmpty() || normalizedArchiveVersion != normalizedExpectedVersion) {
            return UpdateVerificationResult.Rejected(UpdateVerificationFailure.VERSION_MISMATCH)
        }
        if (archiveVersionCode <= installedVersionCode) {
            return UpdateVerificationResult.Rejected(UpdateVerificationFailure.VERSION_NOT_NEWER)
        }
        if (archiveIsDebuggable) {
            return UpdateVerificationResult.Rejected(UpdateVerificationFailure.DEBUGGABLE_ARCHIVE)
        }
        if (currentActiveDigests.isEmpty() || archiveActiveDigests.isEmpty()) {
            return UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_MISSING)
        }
        val sameActive = archiveActiveDigests == currentActiveDigests
        if (archiveUsedLegacyFallback && currentHasPastSigningCertificates && !sameActive) {
            return UpdateVerificationResult.Rejected(
                UpdateVerificationFailure.SIGNATURE_LEGACY_ROTATION_AMBIGUOUS,
            )
        }
        if (currentUsedLegacyFallback && !sameActive) {
            return UpdateVerificationResult.Rejected(
                UpdateVerificationFailure.SIGNATURE_LEGACY_ROTATION_AMBIGUOUS,
            )
        }
        val validSingleSignerRotation = !archiveHasMultipleSigners &&
            !currentHasMultipleSigners &&
            archiveHistoryDigests.isNotEmpty() &&
            currentActiveDigests.all { it in archiveHistoryDigests }
        return if (sameActive || validSingleSignerRotation) {
            UpdateVerificationResult.Accepted
        } else {
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_MISMATCH)
        }
    }

    fun verify(context: Context, file: File, expectedVersion: String): UpdateVerificationResult {
        val cacheDir = context.cacheDir
        val updatesDir = File(cacheDir, AppUpdateClient.CACHE_DIR_NAME)
        if (!isSafeUpdateArchivePath(file, updatesDir, cacheDir = cacheDir)) {
            return UpdateVerificationResult.Rejected(UpdateVerificationFailure.INVALID_PATH)
        }
        return try {
            val path = file.toPath()
            val attrsBefore = try {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                return UpdateVerificationResult.Rejected(UpdateVerificationFailure.INVALID_PATH)
            }
            if (!attrsBefore.isRegularFile || attrsBefore.isSymbolicLink) {
                return UpdateVerificationResult.Rejected(UpdateVerificationFailure.INVALID_PATH)
            }
            fun isUnchangedSafeFile(): Boolean {
                if (!hasNoSymlinkChainUnder(cacheDir, updatesDir, file)) return false
                val attrsAfter = try {
                    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: Exception) {
                    return false
                }
                return attrsAfter.isRegularFile &&
                    !attrsAfter.isSymbolicLink &&
                    attrsAfter.size() == attrsBefore.size() &&
                    attrsAfter.lastModifiedTime() == attrsBefore.lastModifiedTime() &&
                    attrsAfter.fileKey() == attrsBefore.fileKey()
            }

            val canonicalPath = file.canonicalPath
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val primaryFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val archive = queryArchivePackageInfo(pm, canonicalPath, primaryFlags)
            val appInfo = archive?.applicationInfo ?: return if (!isUnchangedSafeFile()) {
                UpdateVerificationResult.Rejected(UpdateVerificationFailure.INVALID_PATH)
            } else {
                UpdateVerificationResult.Rejected(UpdateVerificationFailure.UNREADABLE_ARCHIVE)
            }
            val current = queryInstalledPackageInfo(pm, context.packageName, primaryFlags)

            @Suppress("DEPRECATION")
            val currentSigners = extractSigners(current) {
                queryInstalledPackageInfo(pm, context.packageName, PackageManager.GET_SIGNATURES)
            }
            @Suppress("DEPRECATION")
            val archiveSigners = extractSigners(archive) {
                queryArchivePackageInfo(pm, canonicalPath, PackageManager.GET_SIGNATURES)
            }
            if (!isUnchangedSafeFile()) {
                return UpdateVerificationResult.Rejected(UpdateVerificationFailure.INVALID_PATH)
            }
            val archiveIsDebuggable = (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

            verifySnapshot(
                installedPackageName = current.packageName,
                installedVersionCode = current.versionCodeLong(),
                currentActiveDigests = currentSigners.activeDigests,
                currentHasMultipleSigners = currentSigners.hasMultipleSigners,
                archivePackageName = archive.packageName,
                archiveVersionName = archive.versionName,
                archiveVersionCode = archive.versionCodeLong(),
                archiveIsDebuggable = archiveIsDebuggable,
                expectedVersion = expectedVersion,
                archiveActiveDigests = archiveSigners.activeDigests,
                archiveHistoryDigests = archiveSigners.historyDigests,
                archiveHasMultipleSigners = archiveSigners.hasMultipleSigners,
                currentHasPastSigningCertificates = currentSigners.hasPastSigningCertificates,
                currentUsedLegacyFallback = currentSigners.usedLegacyFallback,
                archiveUsedLegacyFallback = archiveSigners.usedLegacyFallback,
            )
        } catch (_: Exception) {
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.UNREADABLE_ARCHIVE)
        }
    }

    fun accepts(context: Context, file: File, version: String): Boolean =
        verify(context, file, version) is UpdateVerificationResult.Accepted

    @Suppress("DEPRECATION")
    private fun PackageInfo.versionCodeLong(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun queryInstalledPackageInfo(pm: PackageManager, packageName: String, flags: Int): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageInfo(packageName, flags)
        }

    @Suppress("DEPRECATION")
    private fun queryArchivePackageInfo(pm: PackageManager, archivePath: String, flags: Int): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(archivePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(archivePath, flags)
        }

    @Suppress("DEPRECATION")
    private fun extractSigners(
        info: PackageInfo,
        legacyFallback: () -> PackageInfo?,
    ): ExtractedSigners {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            val activeSigners = signingInfo?.apkContentsSigners
            if (signingInfo != null && !activeSigners.isNullOrEmpty()) {
                val multiple = signingInfo.hasMultipleSigners()
                val activeDigests = activeSigners.map { sha256Hex(it.toByteArray()) }.toSet()
                val historyCerts = signingInfo.signingCertificateHistory
                val historyDigests = if (!multiple) {
                    historyCerts
                        ?.map { sha256Hex(it.toByteArray()) }
                        ?.toSet()
                        .orEmpty()
                } else {
                    emptySet()
                }
                val hasPastSigningCertificates = !multiple &&
                    !historyCerts.isNullOrEmpty() &&
                    (historyDigests.size > 1 || historyDigests != activeDigests)
                return ExtractedSigners(
                    activeDigests = activeDigests,
                    historyDigests = historyDigests,
                    hasMultipleSigners = multiple,
                    usedLegacyFallback = false,
                    hasPastSigningCertificates = hasPastSigningCertificates,
                )
            }
            val directLegacy = info.signatures?.takeIf { it.isNotEmpty() }
            val legacySignatures = directLegacy ?: legacyFallback()?.signatures
            if (legacySignatures.isNullOrEmpty()) {
                return ExtractedSigners(
                    activeDigests = emptySet(),
                    historyDigests = emptySet(),
                    hasMultipleSigners = false,
                    usedLegacyFallback = true,
                    hasPastSigningCertificates = false,
                )
            }
            return ExtractedSigners(
                activeDigests = legacySignatures.map { sha256Hex(it.toByteArray()) }.toSet(),
                historyDigests = emptySet(),
                hasMultipleSigners = legacySignatures.size > 1,
                usedLegacyFallback = true,
                hasPastSigningCertificates = false,
            )
        }
        val signatures = info.signatures.orEmpty()
        return ExtractedSigners(
            activeDigests = signatures.map { sha256Hex(it.toByteArray()) }.toSet(),
            historyDigests = emptySet(),
            hasMultipleSigners = signatures.size > 1,
            usedLegacyFallback = false,
            hasPastSigningCertificates = false,
        )
    }
}
