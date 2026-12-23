package dev.celldroid.kit.update

import dev.celldroid.kit.module.CdkHttpResponse
import dev.celldroid.kit.module.CdkHttpTransport
import dev.celldroid.kit.module.HttpUrlConnectionTransport
import dev.celldroid.runtime.CdkSecurityException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission

class AppUpdateClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun compareSemanticVersionsHandlesPrereleasesAndStableTags() {
        assertTrue(AppUpdateClient.compareSemanticVersions("1.0.0-alpha.1", "1.0.0-alpha.2") < 0)
        assertTrue(AppUpdateClient.compareSemanticVersions("1.0.0-alpha.2", "1.0.0-beta.1") < 0)
        assertTrue(AppUpdateClient.compareSemanticVersions("1.0.0-rc.1", "1.0.0") < 0)
        assertTrue(AppUpdateClient.compareSemanticVersions("1.0.0", "1.0.0-alpha.1") > 0)
        assertEquals(0, AppUpdateClient.compareSemanticVersions("v1.2.3", "1.2.3"))
        assertTrue(AppUpdateClient.compareSemanticVersions("1.2.3", "1.3.0") < 0)
    }

    @Test
    fun checkForUpdateSelectsBestAbiAndRejectsInsecureUrls() {
        val releaseJson = """
            {
              "tag_name": "v1.0.0-beta.1",
              "name": "CellDroidKit 1.0.0-beta.1",
              "body": "Melhorias no hub.",
              "html_url": "https://github.com/rorati/CellDroidKit/releases/tag/v1.0.0-beta.1",
              "draft": false,
              "assets": [
                {
                  "name": "celldroidkit-universal-release.apk",
                  "size": 2048,
                  "browser_download_url": "https://github.com/rorati/CellDroidKit/releases/download/v1.0.0-beta.1/celldroidkit-universal-release.apk"
                },
                {
                  "name": "celldroidkit-arm64-v8a-release.apk",
                  "size": 1024,
                  "browser_download_url": "https://github.com/rorati/CellDroidKit/releases/download/v1.0.0-beta.1/celldroidkit-arm64-v8a-release.apk"
                }
              ]
            }
        """.trimIndent()
        val transport = CdkHttpTransport { req ->
            assertEquals("application/vnd.github+json", req.headers["Accept"])
            assertEquals("Bearer secret-token", req.headers["Authorization"])
            CdkHttpResponse(
                code = HttpURLConnection.HTTP_OK,
                body = ByteArrayInputStream(releaseJson.toByteArray(Charsets.UTF_8)),
            )
        }
        val client = AppUpdateClient(cacheDir = tmp.root, transport = transport)

        val arm64Result = client.checkForUpdate("1.0.0-alpha.1", "arm64-v8a", bearerToken = "secret-token")
        assertTrue(arm64Result.hasUpdate)
        assertEquals("celldroidkit-arm64-v8a-release.apk", arm64Result.latestRelease?.apkAssetName)

        val x86Fallback = client.checkForUpdate("1.0.0-alpha.1", "x86", bearerToken = "secret-token")
        assertEquals("celldroidkit-universal-release.apk", x86Fallback.latestRelease?.apkAssetName)

        val sameVersion = client.checkForUpdate("1.0.0-beta.1", "arm64-v8a", bearerToken = "secret-token")
        assertFalse(sameVersion.hasUpdate)

        val anonymousClient = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport { req ->
                assertFalse(req.headers.containsKey("Authorization"))
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    body = ByteArrayInputStream(releaseJson.toByteArray(Charsets.UTF_8)),
                )
            },
        )
        assertTrue(anonymousClient.checkForUpdate("1.0.0-alpha.1", "arm64-v8a").hasUpdate)

        val insecureClient = AppUpdateClient(
            cacheDir = tmp.root,
            transport = transport,
            latestReleaseUrl = "http://github.com/releases/latest",
        )
        try {
            insecureClient.checkForUpdate("1.0.0", "arm64-v8a")
            fail("Deveria rejeitar URL HTTP não segura")
        } catch (_: CdkSecurityException) {
            // esperado
        }
    }

    @Test
    fun checkForUpdateSelectsSingleUniversalApkAssetWhenNoAbiSuffixExists() {
        val releaseJson = """
            {
              "tag_name": "v1.1.0",
              "name": "CellDroidKit 1.1.0",
              "body": "APK unico universal.",
              "html_url": "https://github.com/rorati/CellDroidKit/releases/tag/v1.1.0",
              "draft": false,
              "assets": [
                {
                  "name": "celldroidkit-v1.1.0.apk",
                  "size": 4096,
                  "browser_download_url": "https://github.com/rorati/CellDroidKit/releases/download/v1.1.0/celldroidkit-v1.1.0.apk"
                }
              ]
            }
        """.trimIndent()
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    body = ByteArrayInputStream(releaseJson.toByteArray(Charsets.UTF_8)),
                )
            },
        )
        val result = client.checkForUpdate("1.0.0", "arm64-v8a")
        assertTrue(result.hasUpdate)
        assertEquals("celldroidkit-v1.1.0.apk", result.latestRelease?.apkAssetName)
        assertEquals(4096L, result.latestRelease?.apkSizeBytes)
    }

    @Test
    fun stableUpdateWithoutAbiSuffixIsAvailableFromBothPreviousReleases() {
        val name = "CellDroidKit-1.2.0.apk"
        val body = """{"tag_name":"v1.2.0","assets":[{"name":"$name","size":1024,
            "browser_download_url":"https://github.com/rorati/CellDroidKit/releases/download/v1.2.0/$name"}]}"""
        val client = AppUpdateClient(tmp.root, CdkHttpTransport {
            CdkHttpResponse(200, body = body.byteInputStream())
        })
        for (version in listOf("1.0.0", "1.1.0")) {
            for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64")) {
                val update = client.checkForUpdate(version, abi)
                assertTrue(update.hasUpdate)
                assertEquals(name, update.latestRelease?.apkAssetName)
            }
        }
        assertFalse(client.checkForUpdate("1.2.0", "arm64-v8a").hasUpdate)
    }

    @Test
    fun checkForUpdateHandlesNotFoundAndDraftGracefully() {
        val notFoundClient = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport { CdkHttpResponse(code = HttpURLConnection.HTTP_NOT_FOUND) },
        )
        val notFound = notFoundClient.checkForUpdate("1.0.0-alpha.1", "arm64-v8a")
        assertFalse(notFound.hasUpdate)
        assertNull(notFound.latestRelease)

        val draftClient = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    body = ByteArrayInputStream("""{"tag_name":"v2.0.0","draft":true}""".toByteArray()),
                )
            },
        )
        val draft = draftClient.checkForUpdate("1.0.0-alpha.1", "arm64-v8a")
        assertFalse(draft.hasUpdate)
        assertNull(draft.latestRelease)
    }

    @Test
    fun downloadApkStreamsFileAtomicallyAndEnforcesSizeLimit() {
        val payload = ByteArray(128 * 1024) { (it and 0xFF).toByte() }
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = payload.size.toLong(),
                    body = ByteArrayInputStream(payload),
                )
            },
            maxApkBytes = 512L * 1024L,
        )
        val release = AppReleaseInfo(
            tagName = "v1.1.0",
            versionName = "1.1.0",
            title = "CellDroidKit v1.1.0",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "../celldroidkit-arm64-v8a.apk",
            apkDownloadUrl = "https://github.com/rorati/CellDroidKit/releases/download/v1.1.0/app.apk",
            apkSizeBytes = payload.size.toLong(),
        )
        val progressUpdates = mutableListOf<Pair<Long, Long>>()
        val outDir = File(tmp.root, "updates")
        val apkFile = client.downloadApk(release, targetDir = outDir) { done, total ->
            progressUpdates += done to total
        }
        assertTrue(apkFile.isFile)
        assertTrue(
            "Nome inesperado: ${apkFile.name}",
            Regex("""^celldroidkit-arm64-v8a-[0-9a-f]{12}\.apk$""").matches(apkFile.name),
        )
        assertArrayEquals(payload, apkFile.readBytes())
        assertTrue(outDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
        assertNotNull(progressUpdates.lastOrNull())
        assertEquals(payload.size.toLong(), progressUpdates.last().first)

        val oversizedRelease = release.copy(apkSizeBytes = 1024L * 1024L)
        try {
            client.downloadApk(oversizedRelease, targetDir = outDir)
            fail("Deveria rejeitar APK acima do limite")
        } catch (_: CdkSecurityException) {
            // esperado
        }

        val brokenStreamClient = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = 5000L,
                    body = ByteArrayInputStream(ByteArray(100)),
                )
            },
        )
        try {
            brokenStreamClient.downloadApk(release.copy(apkSizeBytes = 5000L), targetDir = outDir)
            fail("Deveria falhar quando download termina incompleto")
        } catch (_: IOException) {
            assertFalse(File(outDir, "celldroidkit-arm64-v8a.apk.part").exists())
            assertTrue(outDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
        }
    }

    @Test
    fun downloadApkFollowsHttpsRedirectAndStripsAuthorizationAcrossHosts() {
        val payload = ByteArray(16 * 1024) { ((it * 31) and 0xFF).toByte() }
        val hop1Url = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/CellDroidKit-1.4.1.apk"
        val hop2Url = "https://release-assets.githubusercontent.com/asset.apk"
        val hops = mutableListOf<Pair<String, Map<String, String>>>()

        val transport = HttpUrlConnectionTransport(
            connectTimeoutMs = 1000,
            readTimeoutMs = 1000,
            maxRedirects = 5,
            hopExecutor = { url, headers ->
                val urlStr = url.toString()
                hops += urlStr to headers.toMap()
                when (urlStr) {
                    hop1Url -> CdkHttpResponse(
                        code = HttpURLConnection.HTTP_MOVED_TEMP,
                        headers = mapOf("location" to hop2Url),
                    )
                    hop2Url -> CdkHttpResponse(
                        code = HttpURLConnection.HTTP_OK,
                        contentLength = payload.size.toLong(),
                        body = ByteArrayInputStream(payload),
                    )
                    else -> CdkHttpResponse(code = HttpURLConnection.HTTP_NOT_FOUND)
                }
            },
        )
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = transport,
            latestReleaseUrl = "https://github.com/rorati/CellDroidKit/releases/latest",
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "CellDroidKit-1.4.1.apk",
            apkDownloadUrl = hop1Url,
            apkSizeBytes = payload.size.toLong(),
        )
        val targetDir = File(tmp.root, "updates_redirect_ok")
        val apkFile = client.downloadApk(
            release = release,
            targetDir = targetDir,
            bearerToken = "ghp_test_token_123",
        )

        assertEquals(2, hops.size)
        assertEquals(hop1Url, hops[0].first)
        assertEquals("Bearer ghp_test_token_123", hops[0].second["Authorization"])
        assertEquals(hop2Url, hops[1].first)
        assertFalse(hops[1].second.keys.any { it.equals("Authorization", ignoreCase = true) })
        assertTrue(apkFile.isFile)
        assertArrayEquals(payload, apkFile.readBytes())
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertFalse(PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(apkFile.toPath()))
        } else {
            assertFalse(apkFile.canWrite())
        }
        assertTrue(targetDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun downloadApkRejectsNonHttpsRedirect() {
        val hop1Url = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/CellDroidKit-1.4.1.apk"
        val hops = mutableListOf<String>()

        val transport = HttpUrlConnectionTransport(
            connectTimeoutMs = 1000,
            readTimeoutMs = 1000,
            maxRedirects = 5,
            hopExecutor = { url, _ ->
                hops += url.toString()
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_MOVED_TEMP,
                    headers = mapOf("location" to "http://insecure.example/CellDroidKit-1.4.1.apk"),
                )
            },
        )
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = transport,
            latestReleaseUrl = "https://github.com/rorati/CellDroidKit/releases/latest",
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "CellDroidKit-1.4.1.apk",
            apkDownloadUrl = hop1Url,
            apkSizeBytes = 1024L,
        )
        val targetDir = File(tmp.root, "updates_redirect_http_rejected")
        try {
            client.downloadApk(release = release, targetDir = targetDir)
            fail("Deveria rejeitar redirecionamento para URL HTTP não segura")
        } catch (_: IOException) {
            // esperado
        }
        assertEquals(1, hops.size)
        assertTrue(
            targetDir.listFiles().orEmpty().none { it.name.endsWith(".part") || it.name.endsWith(".apk") },
        )
    }

    @Test
    fun verifySnapshotCoversSignersVersionsDebuggableAndSingleSignerRotation() {
        val signerOld = UpdatePackageVerifier.sha256Hex("cert-release-v1".toByteArray(Charsets.UTF_8))
        val signerNew = UpdatePackageVerifier.sha256Hex("cert-release-v2".toByteArray(Charsets.UTF_8))
        val signerOther = UpdatePackageVerifier.sha256Hex("cert-unrelated".toByteArray(Charsets.UTF_8))

        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            UpdatePackageVerifier.sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )

        fun check(
            installedPackageName: String = "dev.celldroid.kit",
            installedVersionCode: Long = 31L,
            currentActiveDigests: Set<String> = setOf(signerOld),
            currentHasMultipleSigners: Boolean = false,
            archivePackageName: String? = "dev.celldroid.kit",
            archiveVersionName: String? = "1.4.1",
            archiveVersionCode: Long = 32L,
            archiveIsDebuggable: Boolean = false,
            expectedVersion: String = "1.4.1",
            archiveActiveDigests: Set<String> = setOf(signerOld),
            archiveHistoryDigests: Set<String> = emptySet(),
            archiveHasMultipleSigners: Boolean = false,
        ): UpdateVerificationResult = UpdatePackageVerifier.verifySnapshot(
            installedPackageName = installedPackageName,
            installedVersionCode = installedVersionCode,
            currentActiveDigests = currentActiveDigests,
            currentHasMultipleSigners = currentHasMultipleSigners,
            archivePackageName = archivePackageName,
            archiveVersionName = archiveVersionName,
            archiveVersionCode = archiveVersionCode,
            archiveIsDebuggable = archiveIsDebuggable,
            expectedVersion = expectedVersion,
            archiveActiveDigests = archiveActiveDigests,
            archiveHistoryDigests = archiveHistoryDigests,
            archiveHasMultipleSigners = archiveHasMultipleSigners,
        )

        // Mesmo signer e normalização de prefixo v/V
        assertEquals(UpdateVerificationResult.Accepted, check())
        assertEquals(
            UpdateVerificationResult.Accepted,
            check(archiveVersionName = "1.4.1", expectedVersion = "v1.4.1"),
        )
        assertEquals(
            UpdateVerificationResult.Accepted,
            check(archiveVersionName = "V1.4.1", expectedVersion = "1.4.1"),
        )

        // Múltiplos signers idênticos
        assertEquals(
            UpdateVerificationResult.Accepted,
            check(
                currentActiveDigests = setOf(signerOld, signerNew),
                currentHasMultipleSigners = true,
                archiveActiveDigests = setOf(signerOld, signerNew),
                archiveHasMultipleSigners = true,
            ),
        )

        // PACKAGE_MISMATCH
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.PACKAGE_MISMATCH),
            check(archivePackageName = "dev.celldroid.other"),
        )
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.PACKAGE_MISMATCH),
            check(archivePackageName = null),
        )

        // VERSION_MISMATCH
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.VERSION_MISMATCH),
            check(archiveVersionName = "1.4.0", expectedVersion = "1.4.1"),
        )
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.VERSION_MISMATCH),
            check(archiveVersionName = null, expectedVersion = "1.4.1"),
        )

        // VERSION_NOT_NEWER (igual e menor)
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.VERSION_NOT_NEWER),
            check(installedVersionCode = 32L, archiveVersionCode = 32L),
        )
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.VERSION_NOT_NEWER),
            check(installedVersionCode = 32L, archiveVersionCode = 31L),
        )

        // DEBUGGABLE_ARCHIVE
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.DEBUGGABLE_ARCHIVE),
            check(archiveIsDebuggable = true),
        )

        // SIGNATURE_MISSING (atual ou arquivo sem assinatura)
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_MISSING),
            check(currentActiveDigests = emptySet()),
        )
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_MISSING),
            check(archiveActiveDigests = emptySet()),
        )

        // SIGNATURE_MISMATCH
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_MISMATCH),
            check(archiveActiveDigests = setOf(signerOther)),
        )

        // Rotação v3 legítima: único signer em ambos e histórico contém signer atual
        assertEquals(
            UpdateVerificationResult.Accepted,
            check(
                currentActiveDigests = setOf(signerOld),
                currentHasMultipleSigners = false,
                archiveActiveDigests = setOf(signerNew),
                archiveHistoryDigests = setOf(signerOld, signerNew),
                archiveHasMultipleSigners = false,
            ),
        )

        // Rotação rejeitada se archiveHasMultipleSigners == true
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_MISMATCH),
            check(
                currentActiveDigests = setOf(signerOld),
                currentHasMultipleSigners = false,
                archiveActiveDigests = setOf(signerNew, signerOther),
                archiveHistoryDigests = setOf(signerOld, signerNew),
                archiveHasMultipleSigners = true,
            ),
        )

        // Rotação rejeitada se currentHasMultipleSigners == true
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_MISMATCH),
            check(
                currentActiveDigests = setOf(signerOld),
                currentHasMultipleSigners = true,
                archiveActiveDigests = setOf(signerNew),
                archiveHistoryDigests = setOf(signerOld, signerNew),
                archiveHasMultipleSigners = false,
            ),
        )

        // Rotação rejeitada se histórico não contém o signer atual
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_MISMATCH),
            check(
                currentActiveDigests = setOf(signerOld),
                currentHasMultipleSigners = false,
                archiveActiveDigests = setOf(signerNew),
                archiveHistoryDigests = setOf(signerNew, signerOther),
                archiveHasMultipleSigners = false,
            ),
        )
    }

    @Test
    fun isSafeUpdateArchivePathEnforcesContainmentTypeSizeAndRejectsSymlinks() {
        val updatesDir = File(tmp.root, AppUpdateClient.CACHE_DIR_NAME).apply { mkdirs() }
        val validApk = File(updatesDir, "celldroidkit-1.4.1.apk").apply {
            writeBytes(ByteArray(256) { 0x5A })
        }
        assertTrue(UpdatePackageVerifier.isSafeUpdateArchivePath(validApk, updatesDir, maxBytes = 1024L))
        assertTrue(UpdatePackageVerifier.isSafeUpdateArchivePath(validApk, updatesDir, maxBytes = 256L))

        // Arquivo fora de app_updates e traversal ..
        val outsideApk = File(tmp.root, "outside.apk").apply {
            writeBytes(ByteArray(128) { 0x11 })
        }
        assertFalse(UpdatePackageVerifier.isSafeUpdateArchivePath(outsideApk, updatesDir, maxBytes = 1024L))
        assertFalse(
            UpdatePackageVerifier.isSafeUpdateArchivePath(
                File(updatesDir, "../outside.apk"),
                updatesDir,
                maxBytes = 1024L,
            ),
        )
        val realNestedDir = File(updatesDir, "nested").apply { mkdirs() }
        val innerApk = File(realNestedDir, "inner.apk").apply { writeBytes(ByteArray(128) { 0x44 }) }
        assertTrue(UpdatePackageVerifier.isSafeUpdateArchivePath(innerApk, updatesDir, maxBytes = 1024L))
        assertFalse(
            UpdatePackageVerifier.isSafeUpdateArchivePath(
                File(updatesDir, "nested/../${validApk.name}"),
                updatesDir,
                maxBytes = 1024L,
            ),
        )
        assertFalse(
            UpdatePackageVerifier.isSafeUpdateArchivePath(
                File(updatesDir, "nested/../${validApk.name}"),
                updatesDir,
                maxBytes = 1024L,
                cacheDir = null,
            ),
        )

        // Diretório (próprio updatesDir ou subdiretório) e inexistentes
        val nestedDir = File(updatesDir, "subdir.apk").apply { mkdirs() }
        assertFalse(UpdatePackageVerifier.isSafeUpdateArchivePath(updatesDir, updatesDir, maxBytes = 1024L))
        assertFalse(UpdatePackageVerifier.isSafeUpdateArchivePath(nestedDir, updatesDir, maxBytes = 1024L))
        assertFalse(UpdatePackageVerifier.isSafeUpdateArchivePath(File(updatesDir, "missing.apk"), updatesDir, maxBytes = 1024L))
        assertFalse(UpdatePackageVerifier.isSafeUpdateArchivePath(validApk, File(tmp.root, "missing_dir"), maxBytes = 1024L))

        // Arquivo vazio e arquivo maior que maxBytes
        val emptyApk = File(updatesDir, "empty.apk").apply { writeBytes(ByteArray(0)) }
        val oversizedApk = File(updatesDir, "oversized.apk").apply { writeBytes(ByteArray(1025) { 0x22 }) }
        assertFalse(UpdatePackageVerifier.isSafeUpdateArchivePath(emptyApk, updatesDir, maxBytes = 1024L))
        assertFalse(UpdatePackageVerifier.isSafeUpdateArchivePath(oversizedApk, updatesDir, maxBytes = 1024L))

        // Symlinks (em arquivo, updatesDir, cacheDir e subdiretório intermediário)
        val linkToOutside = File(updatesDir, "link-outside.apk")
        if (tryCreateSymlink(linkToOutside.toPath(), outsideApk.toPath())) {
            assertFalse(UpdatePackageVerifier.isSafeUpdateArchivePath(linkToOutside, updatesDir, maxBytes = 1024L))
        }
        val linkToInside = File(updatesDir, "link-inside.apk")
        if (tryCreateSymlink(linkToInside.toPath(), validApk.toPath())) {
            assertFalse(UpdatePackageVerifier.isSafeUpdateArchivePath(linkToInside, updatesDir, maxBytes = 1024L))
        }
        val symlinkUpdatesDir = File(tmp.root, "symlink_app_updates")
        if (tryCreateSymlink(symlinkUpdatesDir.toPath(), updatesDir.toPath())) {
            assertFalse(
                UpdatePackageVerifier.isSafeUpdateArchivePath(
                    File(symlinkUpdatesDir, validApk.name),
                    symlinkUpdatesDir,
                    maxBytes = 1024L,
                ),
            )
            assertFalse(
                UpdatePackageVerifier.isSafeUpdateArchivePath(
                    File(symlinkUpdatesDir, validApk.name),
                    symlinkUpdatesDir,
                    maxBytes = 1024L,
                    cacheDir = null,
                ),
            )
        }
        val symlinkCacheHolder = tmp.newFolder("symlink_cache_holder")
        val symlinkCacheDir = File(symlinkCacheHolder, "cache_link")
        if (tryCreateSymlink(symlinkCacheDir.toPath(), tmp.root.toPath())) {
            val updatesUnderSymlinkCache = File(symlinkCacheDir, AppUpdateClient.CACHE_DIR_NAME)
            assertFalse(
                UpdatePackageVerifier.isSafeUpdateArchivePath(
                    File(updatesUnderSymlinkCache, validApk.name),
                    updatesUnderSymlinkCache,
                    maxBytes = 1024L,
                    cacheDir = symlinkCacheDir,
                ),
            )
        }
        val symlinkIntermediate = File(updatesDir, "nested_link")
        if (tryCreateSymlink(symlinkIntermediate.toPath(), realNestedDir.toPath())) {
            assertFalse(
                UpdatePackageVerifier.isSafeUpdateArchivePath(
                    File(symlinkIntermediate, "inner.apk"),
                    updatesDir,
                    maxBytes = 1024L,
                ),
            )
            assertFalse(
                UpdatePackageVerifier.isSafeUpdateArchivePath(
                    File(symlinkIntermediate, "inner.apk"),
                    updatesDir,
                    maxBytes = 1024L,
                    cacheDir = null,
                ),
            )
        }
    }

    @Test
    fun deleteSafeUpdateArchiveOnlyRemovesRegularFileInsideRealUpdatesDir() {
        val realCacheDir = tmp.newFolder("real_cache")
        val realUpdatesDir = File(realCacheDir, AppUpdateClient.CACHE_DIR_NAME).apply { mkdirs() }
        val legitApk = File(realUpdatesDir, "celldroidkit-1.4.1-abcdef012345.apk").apply {
            writeBytes(ByteArray(128) { 0x6A })
            setReadOnly()
        }
        assertTrue(UpdatePackageVerifier.deleteSafeUpdateArchive(legitApk, realCacheDir))
        assertFalse(legitApk.exists())

        // Não apaga fora do cache nem em cacheDir raiz fora de app_updates
        val outsideFile = File(tmp.root, "keep-outside.apk").apply {
            writeBytes(ByteArray(64) { 0x12 })
        }
        val rootCacheFile = File(realCacheDir, "keep-in-cache-root.apk").apply {
            writeBytes(ByteArray(64) { 0x34 })
        }
        assertFalse(UpdatePackageVerifier.deleteSafeUpdateArchive(outsideFile, realCacheDir))
        assertFalse(
            UpdatePackageVerifier.deleteSafeUpdateArchive(
                File(realUpdatesDir, "../../keep-outside.apk"),
                realCacheDir,
            ),
        )
        assertFalse(UpdatePackageVerifier.deleteSafeUpdateArchive(rootCacheFile, realCacheDir))
        assertTrue(outsideFile.exists())
        assertTrue(rootCacheFile.exists())

        // Não apaga quando app_updates é symlink
        val compromisedCacheDir = tmp.newFolder("compromised_cache")
        val victimDir = tmp.newFolder("victim_dir")
        val victimFile = File(victimDir, "victim.apk").apply {
            writeText("must-survive", Charsets.UTF_8)
        }
        val symlinkAppUpdates = File(compromisedCacheDir, AppUpdateClient.CACHE_DIR_NAME)
        if (tryCreateSymlink(symlinkAppUpdates.toPath(), victimDir.toPath())) {
            assertFalse(
                UpdatePackageVerifier.deleteSafeUpdateArchive(
                    File(symlinkAppUpdates, "victim.apk"),
                    compromisedCacheDir,
                ),
            )
            assertTrue(victimFile.exists())
            assertEquals("must-survive", victimFile.readText(Charsets.UTF_8))
        }

        // Não apaga quando cacheDir é symlink ou arquivo dentro de app_updates é symlink
        val keepInsideReal = File(realUpdatesDir, "keep-inside.apk").apply {
            writeText("intact", Charsets.UTF_8)
        }
        val symlinkCache = File(tmp.root, "symlink_cache_for_delete")
        if (tryCreateSymlink(symlinkCache.toPath(), realCacheDir.toPath())) {
            assertFalse(
                UpdatePackageVerifier.deleteSafeUpdateArchive(
                    File(File(symlinkCache, AppUpdateClient.CACHE_DIR_NAME), keepInsideReal.name),
                    symlinkCache,
                ),
            )
            assertTrue(keepInsideReal.exists())
        }
        val symlinkInsideUpdates = File(realUpdatesDir, "link-to-victim.apk")
        if (tryCreateSymlink(symlinkInsideUpdates.toPath(), victimFile.toPath())) {
            assertFalse(UpdatePackageVerifier.deleteSafeUpdateArchive(symlinkInsideUpdates, realCacheDir))
            assertTrue(victimFile.exists())
        }
    }

    @Test
    fun verifySnapshotHandlesLegacyFallbackAfterV3RotationFailClosed() {
        val signerA = UpdatePackageVerifier.sha256Hex("cert-legacy-A".toByteArray(Charsets.UTF_8))
        val signerB = UpdatePackageVerifier.sha256Hex("cert-rotated-B".toByteArray(Charsets.UTF_8))
        val signerC = UpdatePackageVerifier.sha256Hex("cert-unrelated-C".toByteArray(Charsets.UTF_8))

        fun checkRotation(
            currentActive: Set<String>,
            archiveActive: Set<String>,
            archiveHistory: Set<String> = emptySet(),
            currentHasPastSigningCertificates: Boolean = false,
            currentUsedLegacyFallback: Boolean = false,
            archiveUsedLegacyFallback: Boolean = false,
        ): UpdateVerificationResult = UpdatePackageVerifier.verifySnapshot(
            installedPackageName = "dev.celldroid.kit",
            installedVersionCode = 31L,
            currentActiveDigests = currentActive,
            currentHasMultipleSigners = false,
            archivePackageName = "dev.celldroid.kit",
            archiveVersionName = "1.4.1",
            archiveVersionCode = 32L,
            archiveIsDebuggable = false,
            expectedVersion = "1.4.1",
            archiveActiveDigests = archiveActive,
            archiveHistoryDigests = archiveHistory,
            archiveHasMultipleSigners = false,
            currentHasPastSigningCertificates = currentHasPastSigningCertificates,
            currentUsedLegacyFallback = currentUsedLegacyFallback,
            archiveUsedLegacyFallback = archiveUsedLegacyFallback,
        )

        // Fallback legado assimétrico após rotação (instalado ativo = B com histórico passado, arquivo legado = A)
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_LEGACY_ROTATION_AMBIGUOUS),
            checkRotation(
                currentActive = setOf(signerB),
                archiveActive = setOf(signerA),
                currentHasPastSigningCertificates = true,
                archiveUsedLegacyFallback = true,
            ),
        )

        // Fallback legado retornando B igual ao ativo B aceita
        assertEquals(
            UpdateVerificationResult.Accepted,
            checkRotation(
                currentActive = setOf(signerB),
                archiveActive = setOf(signerB),
                currentHasPastSigningCertificates = true,
                archiveUsedLegacyFallback = true,
            ),
        )

        // Fallback legado sem rotação prévia e divergente retorna SIGNATURE_MISMATCH
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_MISMATCH),
            checkRotation(
                currentActive = setOf(signerB),
                archiveActive = setOf(signerA),
                currentHasPastSigningCertificates = false,
                archiveUsedLegacyFallback = true,
            ),
        )

        // Instalado em fallback legado (A) com ativo do arquivo diferente (B) rejeita fail-closed mesmo com histórico v3
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_LEGACY_ROTATION_AMBIGUOUS),
            checkRotation(
                currentActive = setOf(signerA),
                archiveActive = setOf(signerB),
                archiveHistory = setOf(signerA, signerB),
                currentUsedLegacyFallback = true,
                archiveUsedLegacyFallback = false,
            ),
        )
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateVerificationFailure.SIGNATURE_LEGACY_ROTATION_AMBIGUOUS),
            checkRotation(
                currentActive = setOf(signerA),
                archiveActive = setOf(signerB),
                archiveHistory = setOf(signerB, signerC),
                currentUsedLegacyFallback = true,
                archiveUsedLegacyFallback = false,
            ),
        )
        // Instalado em fallback legado (A) aceita quando o ativo do arquivo coincide exatamente com A
        assertEquals(
            UpdateVerificationResult.Accepted,
            checkRotation(
                currentActive = setOf(signerA),
                archiveActive = setOf(signerA),
                archiveHistory = setOf(signerA),
                currentUsedLegacyFallback = true,
                archiveUsedLegacyFallback = false,
            ),
        )
    }

    @Test
    fun downloadApkRejectsSymlinkTargetDirAndSymlinkTargetFile() {
        val payload = ByteArray(1024) { 0x33 }
        val fixedSuffix = "deadbeefcafe"
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = payload.size.toLong(),
                    body = ByteArrayInputStream(payload),
                )
            },
            uniqueSuffixProvider = { fixedSuffix },
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "celldroidkit-1.4.1.apk",
            apkDownloadUrl = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/celldroidkit-1.4.1.apk",
            apkSizeBytes = payload.size.toLong(),
        )

        val realDir = File(tmp.root, "real_updates").apply { mkdirs() }
        val symlinkDir = File(tmp.root, "symlink_updates")
        if (tryCreateSymlink(symlinkDir.toPath(), realDir.toPath())) {
            try {
                client.downloadApk(release, targetDir = symlinkDir)
                fail("Deveria rejeitar targetDir symlink")
            } catch (_: CdkSecurityException) {
                // esperado
            }
        }

        val safeDir = File(tmp.root, "safe_updates").apply { mkdirs() }
        val victimFile = File(tmp.root, "victim.dat").apply { writeText("intact", Charsets.UTF_8) }
        val targetLink = File(safeDir, "celldroidkit-1.4.1-$fixedSuffix.apk")
        if (tryCreateSymlink(targetLink.toPath(), victimFile.toPath())) {
            try {
                client.downloadApk(release, targetDir = safeDir)
                fail("Deveria rejeitar targetFile symlink")
            } catch (_: CdkSecurityException) {
                assertEquals("intact", victimFile.readText(Charsets.UTF_8))
                assertTrue(safeDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
            }
            Files.deleteIfExists(targetLink.toPath())
        }

        val danglingLink = File(safeDir, "celldroidkit-1.4.1-$fixedSuffix.apk")
        if (tryCreateSymlink(danglingLink.toPath(), File(tmp.root, "nonexistent-target.apk").toPath())) {
            try {
                client.downloadApk(release, targetDir = safeDir)
                fail("Deveria rejeitar targetFile dangling symlink")
            } catch (_: CdkSecurityException) {
                assertTrue(safeDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
            }
        }
    }

    @Test
    fun downloadApkProducesDistinctReadOnlyFilesWithoutOverwritingAndRejectsSymlinkParent() {
        val payloadFirst = ByteArray(1024) { 0x21 }
        val payloadSecond = ByteArray(1024) { 0x42 }
        var callCount = 0
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                val bytes = if (callCount++ == 0) payloadFirst else payloadSecond
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = bytes.size.toLong(),
                    body = ByteArrayInputStream(bytes),
                )
            },
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "celldroidkit-1.4.1.apk",
            apkDownloadUrl = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/celldroidkit-1.4.1.apk",
            apkSizeBytes = 1024L,
        )

        val outDir = File(tmp.root, AppUpdateClient.CACHE_DIR_NAME)
        val firstFile = client.downloadApk(release, targetDir = outDir)
        val secondFile = client.downloadApk(release, targetDir = outDir)

        assertNotEquals(firstFile.name, secondFile.name)
        val expectedNamePattern = Regex("""^celldroidkit-1\.4\.1-[0-9a-f]{12}\.apk$""")
        assertTrue(expectedNamePattern.matches(firstFile.name))
        assertTrue(expectedNamePattern.matches(secondFile.name))
        assertTrue(firstFile.isFile && secondFile.isFile)
        assertArrayEquals(payloadFirst, firstFile.readBytes())
        assertArrayEquals(payloadSecond, secondFile.readBytes())

        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertFalse(PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(firstFile.toPath()))
            assertFalse(PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(secondFile.toPath()))
        } else {
            assertFalse(firstFile.canWrite())
            assertFalse(secondFile.canWrite())
        }

        // Sem REPLACE_EXISTING: colisão de nome não sobrescreve arquivo existente
        val collidingSuffix = firstFile.name.removePrefix("celldroidkit-1.4.1-").removeSuffix(".apk")
        val collidingClient = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = payloadSecond.size.toLong(),
                    body = ByteArrayInputStream(payloadSecond),
                )
            },
            uniqueSuffixProvider = { collidingSuffix },
        )
        try {
            collidingClient.downloadApk(release, targetDir = outDir)
            fail("Deveria falhar em colisão sem sobrescrever o arquivo existente")
        } catch (_: IOException) {
            assertArrayEquals(payloadFirst, firstFile.readBytes())
            assertTrue(outDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
        }

        // Rejeita targetDir.parent symlink quando suportado pelo FS
        val realParent = tmp.newFolder("real_parent_cache")
        val symlinkParent = File(tmp.root, "symlink_parent_cache")
        if (tryCreateSymlink(symlinkParent.toPath(), realParent.toPath())) {
            try {
                client.downloadApk(release, targetDir = File(symlinkParent, AppUpdateClient.CACHE_DIR_NAME))
                fail("Deveria rejeitar targetDir com parent symlink")
            } catch (_: CdkSecurityException) {
                assertFalse(File(realParent, AppUpdateClient.CACHE_DIR_NAME).exists())
            }
        }
    }

    @Test
    fun downloadApkFailsClosedAndRemovesPartWhenReadOnlyEnforcementFails() {
        val payload = ByteArray(2048) { 0x55 }
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = payload.size.toLong(),
                    body = ByteArrayInputStream(payload),
                )
            },
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "celldroidkit-1.4.1.apk",
            apkDownloadUrl = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/celldroidkit-1.4.1.apk",
            apkSizeBytes = payload.size.toLong(),
        )
        val outDir = File(tmp.root, "readonly_fail_updates")

        client.readOnlyEnforcerForTest = { _, _, _ -> false }
        try {
            client.downloadApk(release, targetDir = outDir)
            fail("Deveria lançar CdkSecurityException quando readOnlyEnforcer retorna false")
        } catch (_: CdkSecurityException) {
            assertTrue(outDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
            assertTrue(outDir.listFiles().orEmpty().none { it.name.endsWith(".apk") })
        }

        client.readOnlyEnforcerForTest = { _, _, _ -> throw IOException("chmod falhou") }
        try {
            client.downloadApk(release, targetDir = outDir)
            fail("Deveria lançar CdkSecurityException quando readOnlyEnforcer lança exceção")
        } catch (_: CdkSecurityException) {
            assertTrue(outDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
            assertTrue(outDir.listFiles().orEmpty().none { it.name.endsWith(".apk") })
        }
    }

    @Test
    fun downloadApkExclusivePublicationNeverOverwritesPreExistingTarget() {
        val existingPayload = "original-apk-bytes".toByteArray(Charsets.UTF_8)
        val newPayload = "replacement-apk-bytes".toByteArray(Charsets.UTF_8)
        val fixedSuffix = "112233445566"
        val outDir = File(tmp.root, "exclusive_target_updates").apply { mkdirs() }
        val existingTarget = File(outDir, "celldroidkit-1.4.1-$fixedSuffix.apk").apply {
            writeBytes(existingPayload)
            setReadOnly()
        }
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = newPayload.size.toLong(),
                    body = ByteArrayInputStream(newPayload),
                )
            },
            uniqueSuffixProvider = { fixedSuffix },
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "celldroidkit-1.4.1.apk",
            apkDownloadUrl = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/celldroidkit-1.4.1.apk",
            apkSizeBytes = newPayload.size.toLong(),
        )
        try {
            client.downloadApk(release, targetDir = outDir)
            fail("Deveria recusar sobrescrever arquivo de destino já existente")
        } catch (_: FileAlreadyExistsException) {
            assertArrayEquals(existingPayload, existingTarget.readBytes())
            assertTrue(outDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
        }
    }

    @Test
    fun downloadApkRollsBackCreatedTargetWhenPostLinkStepFails() {
        val payload = ByteArray(2048) { 0x6B }
        val fixedSuffix = "aabbccddeeff"
        val outDir = File(tmp.root, "rollback_post_link_updates").apply { mkdirs() }
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = payload.size.toLong(),
                    body = ByteArrayInputStream(payload),
                )
            },
            uniqueSuffixProvider = { fixedSuffix },
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "celldroidkit-1.4.1.apk",
            apkDownloadUrl = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/celldroidkit-1.4.1.apk",
            apkSizeBytes = payload.size.toLong(),
        )

        var observedTarget: File? = null
        client.onAfterTargetLinkedForTest = { linkedTarget ->
            observedTarget = linkedTarget
            assertTrue("Destino deve existir no momento do hook pós-link", linkedTarget.isFile)
            throw IOException("falha simulada pós-link")
        }

        try {
            client.downloadApk(release, targetDir = outDir)
            fail("Deveria propagar exceção lançada no passo pós-link")
        } catch (e: IOException) {
            assertEquals("falha simulada pós-link", e.message)
        }

        assertNotNull("Hook pós-link deveria ter sido invocado", observedTarget)
        assertFalse("APK órfão deve ser removido no rollback pós-link", observedTarget!!.exists())
        assertTrue(
            "Nenhum arquivo .part pode permanecer em targetDir",
            outDir.listFiles().orEmpty().none { it.name.endsWith(".part") },
        )
        assertTrue(
            "Nenhum arquivo .apk órfão pode permanecer em targetDir",
            outDir.listFiles().orEmpty().none { it.name.endsWith(".apk") },
        )
    }

    @Test
    fun deleteSafeUpdateArchiveSupportsBothSecureDirectoryStreamAndFileKeyFallback() {
        for (forceFallback in listOf(false, true)) {
            val modeLabel = if (forceFallback) "fallback" else "secure"
            val cacheDir = tmp.newFolder("delete_mode_$modeLabel")
            val updatesDir = File(cacheDir, AppUpdateClient.CACHE_DIR_NAME).apply { mkdirs() }

            val topLevelApk = File(updatesDir, "celldroidkit-top-$modeLabel.apk").apply {
                writeBytes(ByteArray(128) { 0x7A })
                setReadOnly()
            }
            assertTrue(
                UpdatePackageVerifier.deleteSafeUpdateArchive(
                    topLevelApk,
                    cacheDir,
                    forceFallback = forceFallback,
                ),
            )
            assertFalse(topLevelApk.exists())
            assertFalse(
                UpdatePackageVerifier.deleteSafeUpdateArchive(
                    topLevelApk,
                    cacheDir,
                    forceFallback = forceFallback,
                ),
            )

            val nestedDir = File(updatesDir, "nested/deeper").apply { mkdirs() }
            val nestedApk = File(nestedDir, "celldroidkit-nested-$modeLabel.apk").apply {
                writeBytes(ByteArray(64) { 0x3C })
                setReadOnly()
            }
            assertTrue(
                UpdatePackageVerifier.deleteSafeUpdateArchive(
                    nestedApk,
                    cacheDir,
                    forceFallback = forceFallback,
                ),
            )
            assertFalse(nestedApk.exists())

            // Recusa diretório e traversal com ..
            val keepApk = File(updatesDir, "keep-$modeLabel.apk").apply {
                writeText("keep", Charsets.UTF_8)
            }
            assertFalse(
                UpdatePackageVerifier.deleteSafeUpdateArchive(
                    nestedDir,
                    cacheDir,
                    forceFallback = forceFallback,
                ),
            )
            assertTrue(nestedDir.isDirectory)
            assertFalse(
                UpdatePackageVerifier.deleteSafeUpdateArchive(
                    File(updatesDir, "nested/../${keepApk.name}"),
                    cacheDir,
                    forceFallback = forceFallback,
                ),
            )
            assertTrue(keepApk.exists())

            // Recusa symlink na folha e em subdiretório intermediário
            val victim = File(tmp.root, "victim-$modeLabel.apk").apply {
                writeText("intact", Charsets.UTF_8)
            }
            val leafLink = File(updatesDir, "leaf-link-$modeLabel.apk")
            if (tryCreateSymlink(leafLink.toPath(), victim.toPath())) {
                assertFalse(
                    UpdatePackageVerifier.deleteSafeUpdateArchive(
                        leafLink,
                        cacheDir,
                        forceFallback = forceFallback,
                    ),
                )
                assertTrue(victim.exists())
                assertEquals("intact", victim.readText(Charsets.UTF_8))
            }
            val victimDir = tmp.newFolder("victim_nested_$modeLabel")
            val victimInDir = File(victimDir, "inner.apk").apply {
                writeText("intact-nested", Charsets.UTF_8)
            }
            val dirLink = File(updatesDir, "dir-link-$modeLabel")
            if (tryCreateSymlink(dirLink.toPath(), victimDir.toPath())) {
                assertFalse(
                    UpdatePackageVerifier.deleteSafeUpdateArchive(
                        File(dirLink, victimInDir.name),
                        cacheDir,
                        forceFallback = forceFallback,
                    ),
                )
                assertTrue(victimInDir.exists())
                assertEquals("intact-nested", victimInDir.readText(Charsets.UTF_8))
            }
        }
    }

    @Test
    fun downloadApkRejectsPartReplacementImmediatelyAfterCreateWithoutTouchingVictim() {
        val payload = ByteArray(1024) { 0x4A }
        val decoys = listOf(
            "empty" to ByteArray(0),
            "non_empty" to "decoy-victim-must-stay-intact".toByteArray(Charsets.UTF_8),
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "celldroidkit-1.4.1.apk",
            apkDownloadUrl = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/celldroidkit-1.4.1.apk",
            apkSizeBytes = payload.size.toLong(),
        )

        for ((label, decoyBytes) in decoys) {
            val outDir = File(tmp.root, "part_swap_after_create_$label").apply { mkdirs() }
            val client = AppUpdateClient(
                cacheDir = tmp.root,
                transport = CdkHttpTransport {
                    CdkHttpResponse(
                        code = HttpURLConnection.HTTP_OK,
                        contentLength = payload.size.toLong(),
                        body = ByteArrayInputStream(payload),
                    )
                },
            )
            var swappedPartFile: File? = null
            client.onAfterPartCreatedForTest = { partFile ->
                swappedPartFile = partFile
                assertTrue(
                    "Arquivo .part deve existir imediatamente após CREATE_NEW ($label)",
                    Files.deleteIfExists(partFile.toPath()),
                )
                partFile.writeBytes(decoyBytes)
            }

            try {
                client.downloadApk(release, targetDir = outDir)
                fail("Deveria rejeitar troca de .part imediatamente após criação ($label)")
            } catch (_: CdkSecurityException) {
                // esperado
            }

            val victim = swappedPartFile
            assertNotNull("Hook onAfterPartCreatedForTest deveria ter sido invocado ($label)", victim)
            assertTrue("Arquivo isca deve permanecer intacto ($label)", victim!!.isFile)
            assertArrayEquals(decoyBytes, victim.readBytes())
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                assertTrue(
                    "Permissão de escrita do arquivo isca não pode ser removida ($label)",
                    PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(victim.toPath()),
                )
            } else {
                assertTrue("Arquivo isca deve permanecer gravável ($label)", victim.canWrite())
            }
            assertTrue(
                "Nenhum .apk pode ser criado após rejeição ($label)",
                outDir.listFiles().orEmpty().none { it.name.endsWith(".apk") },
            )
        }
    }

    @Test
    fun downloadApkRejectsPartReplacementAfterWriteBeforeReadOnlyWithoutTouchingVictim() {
        val payload = ByteArray(2048) { 0x5B }
        val decoyBytes = ByteArray(payload.size) { 0x1E }
        val outDir = File(tmp.root, "part_swap_after_write").apply { mkdirs() }
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = payload.size.toLong(),
                    body = ByteArrayInputStream(payload),
                )
            },
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "celldroidkit-1.4.1.apk",
            apkDownloadUrl = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/celldroidkit-1.4.1.apk",
            apkSizeBytes = payload.size.toLong(),
        )

        var swappedPartFile: File? = null
        client.onAfterPartWrittenForTest = { partFile ->
            swappedPartFile = partFile
            assertTrue(
                "Arquivo .part deve existir após gravação",
                Files.deleteIfExists(partFile.toPath()),
            )
            partFile.writeBytes(decoyBytes)
        }

        try {
            client.downloadApk(release, targetDir = outDir)
            fail("Deveria rejeitar troca de .part após gravação antes do chmod somente leitura")
        } catch (_: CdkSecurityException) {
            // esperado
        }

        val victim = swappedPartFile
        assertNotNull("Hook onAfterPartWrittenForTest deveria ter sido invocado", victim)
        assertTrue("Arquivo isca deve permanecer intacto", victim!!.isFile)
        assertArrayEquals(decoyBytes, victim.readBytes())
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertTrue(
                "Permissão de escrita do arquivo isca não pode ser alterada",
                PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(victim.toPath()),
            )
        } else {
            assertTrue("Arquivo isca deve permanecer gravável", victim.canWrite())
        }
        assertTrue(
            "Nenhum .apk pode ser criado após rejeição",
            outDir.listFiles().orEmpty().none { it.name.endsWith(".apk") },
        )
    }

    @Test
    fun downloadApkRejectsPreLockedEmptyDecoyReplacementWithoutTouchingVictim() {
        val payload = ByteArray(1024) { 0x6C }
        val outDir = File(tmp.root, "part_swap_prelocked_decoy").apply { mkdirs() }
        val decoySource = File(outDir, "prelocked-empty-decoy.tmp")
        val client = AppUpdateClient(
            cacheDir = tmp.root,
            transport = CdkHttpTransport {
                CdkHttpResponse(
                    code = HttpURLConnection.HTTP_OK,
                    contentLength = payload.size.toLong(),
                    body = ByteArrayInputStream(payload),
                )
            },
        )
        val release = AppReleaseInfo(
            tagName = "v1.4.1",
            versionName = "1.4.1",
            title = "CellDroidKit v1.4.1",
            changelog = "",
            publishedAt = null,
            releasePageUrl = null,
            apkAssetName = "celldroidkit-1.4.1.apk",
            apkDownloadUrl = "https://github.com/rorati/CellDroidKit/releases/download/v1.4.1/celldroidkit-1.4.1.apk",
            apkSizeBytes = payload.size.toLong(),
        )

        var swappedPartFile: File? = null
        FileChannel.open(
            decoySource.toPath(),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
        ).use { decoyChannel ->
            val decoyLock = decoyChannel.lock()
            try {
                client.onAfterPartCreatedForTest = { partFile ->
                    swappedPartFile = partFile
                    assertTrue(
                        "Arquivo .part deve existir imediatamente após CREATE_NEW",
                        Files.deleteIfExists(partFile.toPath()),
                    )
                    Files.move(decoySource.toPath(), partFile.toPath())
                }

                try {
                    client.downloadApk(release, targetDir = outDir)
                    fail("Deveria rejeitar troca de .part por arquivo isca vazio pré-bloqueado")
                } catch (_: CdkSecurityException) {
                    // esperado
                }
            } finally {
                runCatching { decoyLock.release() }
            }
        }

        val victim = swappedPartFile
        assertNotNull("Hook onAfterPartCreatedForTest deveria ter sido invocado", victim)
        assertTrue("Arquivo isca pré-bloqueado deve permanecer intacto", victim!!.isFile)
        assertEquals("Arquivo isca pré-bloqueado deve continuar vazio (0 bytes)", 0L, victim.length())
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertTrue(
                "Permissão de escrita do arquivo isca pré-bloqueado não pode ser removida",
                PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(victim.toPath()),
            )
        } else {
            assertTrue("Arquivo isca pré-bloqueado deve permanecer gravável", victim.canWrite())
        }
        assertTrue(
            "Nenhum .apk pode ser criado após rejeição",
            outDir.listFiles().orEmpty().none { it.name.endsWith(".apk") },
        )
    }

    @Test
    fun deleteSafeUpdateArchiveHandlesMultiLevelNestedSubdirsAndRejectsSymlinkedIntermediateDirs() {
        for (forceFallback in listOf(false, true)) {
            val modeLabel = if (forceFallback) "fallback" else "secure"
            val cacheDir = tmp.newFolder("nested_delete_$modeLabel")
            val updatesDir = File(cacheDir, AppUpdateClient.CACHE_DIR_NAME).apply { mkdirs() }

            val deepDir = File(updatesDir, "level1/level2/level3").apply { mkdirs() }
            val deepApk = File(deepDir, "celldroidkit-deep-$modeLabel.apk").apply {
                writeBytes(ByteArray(96) { 0x4D })
                setReadOnly()
            }
            assertTrue(
                UpdatePackageVerifier.deleteSafeUpdateArchive(
                    deepApk,
                    cacheDir,
                    forceFallback = forceFallback,
                ),
            )
            assertFalse(deepApk.exists())
            assertTrue(deepDir.isDirectory)

            val externalTargetDir = tmp.newFolder("nested_victim_target_$modeLabel")
            val externalSubdir = File(externalTargetDir, "sub").apply { mkdirs() }
            val victimInTopLink = File(externalSubdir, "victim-top.apk").apply {
                writeText("survive-top", Charsets.UTF_8)
            }
            val topSymlinkDir = File(updatesDir, "sym_level1")
            if (tryCreateSymlink(topSymlinkDir.toPath(), externalTargetDir.toPath())) {
                assertFalse(
                    UpdatePackageVerifier.deleteSafeUpdateArchive(
                        File(topSymlinkDir, "sub/victim-top.apk"),
                        cacheDir,
                        forceFallback = forceFallback,
                    ),
                )
                assertTrue(victimInTopLink.exists())
                assertEquals("survive-top", victimInTopLink.readText(Charsets.UTF_8))
            }

            val victimInDeepLink = File(externalTargetDir, "victim-deep.apk").apply {
                writeText("survive-deep", Charsets.UTF_8)
            }
            val realLevel1 = File(updatesDir, "real_level1").apply { mkdirs() }
            val midSymlinkDir = File(realLevel1, "sym_level2")
            if (tryCreateSymlink(midSymlinkDir.toPath(), externalTargetDir.toPath())) {
                assertFalse(
                    UpdatePackageVerifier.deleteSafeUpdateArchive(
                        File(midSymlinkDir, "victim-deep.apk"),
                        cacheDir,
                        forceFallback = forceFallback,
                    ),
                )
                assertTrue(victimInDeepLink.exists())
                assertEquals("survive-deep", victimInDeepLink.readText(Charsets.UTF_8))
            }
        }
    }

    @Test
    fun settingsScreenKeepsAppUpdateBadgeHelperOutsideInlineConditionalLambda() {
        val relativeInModule = "src/main/kotlin/dev/celldroid/kit/ui/screens/settings/SettingsScreen.kt"
        val relativeInRepo = "app/$relativeInModule"
        val settingsFile = sequenceOf(
            File(relativeInModule),
            File(relativeInRepo),
        ).firstOrNull { it.isFile }
            ?: generateSequence(File(".").canonicalFile) { it.parentFile }
                .mapNotNull { dir ->
                    dir.resolve(relativeInRepo).takeIf { it.isFile }
                        ?: dir.resolve("pkg-studio-android/$relativeInRepo").takeIf { it.isFile }
                }
                .firstOrNull()
        assertNotNull("SettingsScreen.kt deve existir no repositório", settingsFile)
        val source = settingsFile!!.readText(Charsets.UTF_8)

        assertTrue(
            "SettingsScreen.kt deve manter appUpdateBadge e AppUpdateBadge dedicados",
            source.contains("private fun appUpdateBadge(") && source.contains("AppUpdateBadge("),
        )

        val inlineConditionalComposableTrailing = Regex(
            """\btrailing\s*=\s*(?:if\s*\(|when\b|[A-Za-z0-9_.\s]*?\?\.\s*let\s*\{\s*(?:[A-Za-z0-9_,\s]+->\s*)?\{)""",
        )

        // Confirma que a regex detecta todos os padrões de regressão do commit 6b4120c
        assertTrue(
            inlineConditionalComposableTrailing.containsMatchIn(
                "trailing = if (updateBadgeVersion != null) { { AppUpdateBadge(updateBadgeVersion) } } else null",
            ),
        )
        assertTrue(
            inlineConditionalComposableTrailing.containsMatchIn(
                "trailing = when {\n    updateBadgeVersion != null -> { { AppUpdateBadge(updateBadgeVersion) } }\n    else -> null\n}",
            ),
        )
        assertTrue(
            inlineConditionalComposableTrailing.containsMatchIn(
                "trailing = updateBadgeVersion?.let { available -> { AppUpdateBadge(available) } }",
            ),
        )
        assertTrue(
            inlineConditionalComposableTrailing.containsMatchIn(
                "trailing = updateBadgeVersion\n?.let {\n available ->\n { AppUpdateBadge(available) }\n}",
            ),
        )

        // Confirma que outros itens não relacionados podem ter trailing = if (...) sem falso positivo,
        // e que parênteses em strings/comentários não quebram o extrator balanceado.
        val syntheticScreenWithSiblingInlineIf = """
            fun SampleSettings() {
                SettingsActionItem(
                    title = stringResource(R.string.settings_other_item),
                    trailing = if (enabled) { { OtherBadge() } } else null,
                )
                SettingsActionItem(
                    title = stringResource(R.string.settings_item_updates), // comentario com ) extra
                    subtitle = "texto (com ) parenteses",
                    onClick = onOpenAppUpdates,
                    trailing = appUpdateBadge(updateBadgeVersion),
                )
            }
        """.trimIndent()
        val syntheticUpdateBlock = extractUpdatesSettingsItemBlock(syntheticScreenWithSiblingInlineIf)
        assertNotNull(syntheticUpdateBlock)
        assertTrue(syntheticUpdateBlock!!.contains("trailing = appUpdateBadge("))
        assertFalse(inlineConditionalComposableTrailing.containsMatchIn(syntheticUpdateBlock))

        // Extrai e valida SOMENTE o bloco do item de atualizações no SettingsScreen.kt real
        val realUpdateBlock = extractUpdatesSettingsItemBlock(source)
        assertNotNull(
            "Deve localizar a chamada do item de atualizações em SettingsScreen.kt",
            realUpdateBlock,
        )
        assertTrue(
            "Item de atualizações deve usar trailing = appUpdateBadge(...)",
            realUpdateBlock!!.contains("trailing = appUpdateBadge("),
        )
        assertFalse(
            "Item de atualizações não pode criar lambda @Composable condicional inline em trailing",
            inlineConditionalComposableTrailing.containsMatchIn(realUpdateBlock),
        )
    }

    private fun extractUpdatesSettingsItemBlock(source: String): String? {
        val updateItemMarker = Regex(
            """\b(?:R\.string\.(?:settings_item_updates|settings_app_update_title)|onOpenAppUpdates?)\b""",
        )
        val candidates = extractBalancedCallBlocks(
            source = source,
            calleeNames = setOf("SettingsActionItem", "CellDroidSettingsRowItem"),
        ).filter { block -> updateItemMarker.containsMatchIn(block) }
        return candidates.singleOrNull()
    }

    private fun extractBalancedCallBlocks(
        source: String,
        calleeNames: Set<String>,
    ): List<String> {
        val blocks = mutableListOf<String>()
        val n = source.length
        var i = 0
        val declarationPrefix = Regex("""\b(?:fun|class)\s+$""")

        fun skipComments(start: Int): Int {
            var pos = start
            while (pos < n) {
                when {
                    source.startsWith("//", pos) -> {
                        pos += 2
                        while (pos < n && source[pos] != '\n') pos++
                    }
                    source.startsWith("/*", pos) -> {
                        pos += 2
                        var commentDepth = 1
                        while (pos < n && commentDepth > 0) {
                            when {
                                source.startsWith("/*", pos) -> {
                                    commentDepth++
                                    pos += 2
                                }
                                source.startsWith("*/", pos) -> {
                                    commentDepth--
                                    pos += 2
                                }
                                else -> pos++
                            }
                        }
                    }
                    else -> break
                }
            }
            return pos
        }

        fun skipLiteral(start: Int): Int {
            if (source.startsWith("\"\"\"", start)) {
                var pos = start + 3
                while (pos < n && !source.startsWith("\"\"\"", pos)) pos++
                return if (pos < n) pos + 3 else n
            }
            if (source[start] == '"') {
                var pos = start + 1
                while (pos < n && source[pos] != '"') {
                    pos += if (source[pos] == '\\' && pos + 1 < n) 2 else 1
                }
                return if (pos < n) pos + 1 else n
            }
            if (source[start] == '\'') {
                var pos = start + 1
                while (pos < n && source[pos] != '\'') {
                    pos += if (source[pos] == '\\' && pos + 1 < n) 2 else 1
                }
                return if (pos < n) pos + 1 else n
            }
            return start + 1
        }

        while (i < n) {
            val afterComment = skipComments(i)
            if (afterComment != i) {
                i = afterComment
                continue
            }
            val ch = source[i]
            if (ch == '"' || ch == '\'') {
                i = skipLiteral(i)
                continue
            }
            if (ch.isJavaIdentifierStart()) {
                val idStart = i
                var idEnd = i + 1
                while (idEnd < n && source[idEnd].isJavaIdentifierPart()) idEnd++
                val ident = source.substring(idStart, idEnd)
                val isStandaloneCall = idStart == 0 || source[idStart - 1] != '.'
                if (isStandaloneCall && ident in calleeNames) {
                    var p = idEnd
                    while (p < n) {
                        val nextPos = skipComments(p)
                        if (nextPos != p) {
                            p = nextPos
                        } else if (source[p].isWhitespace()) {
                            p++
                        } else {
                            break
                        }
                    }
                    val before = source.substring(maxOf(0, idStart - 16), idStart)
                    if (!declarationPrefix.containsMatchIn(before) && p < n && source[p] == '(') {
                        var depth = 1
                        var cursor = p + 1
                        while (cursor < n && depth > 0) {
                            val skipped = skipComments(cursor)
                            if (skipped != cursor) {
                                cursor = skipped
                                continue
                            }
                            when (source[cursor]) {
                                '"', '\'' -> cursor = skipLiteral(cursor)
                                '(' -> {
                                    depth++
                                    cursor++
                                }
                                ')' -> {
                                    depth--
                                    cursor++
                                }
                                else -> cursor++
                            }
                        }
                        if (depth == 0) {
                            blocks += source.substring(idStart, cursor)
                            i = cursor
                            continue
                        }
                    }
                }
                i = idEnd
                continue
            }
            i++
        }
        return blocks
    }

    private fun tryCreateSymlink(link: Path, target: Path): Boolean =
        try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: Exception) {
            false
        }
}
