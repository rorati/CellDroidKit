package dev.celldroid.kit.update

import dev.celldroid.kit.module.CdkHttpResponse
import dev.celldroid.kit.module.CdkHttpTransport
import dev.celldroid.runtime.CdkSecurityException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun stableUniversalUpdateIsAvailableFromBothPreviousReleases() {
        val name = "CellDroidKit-1.2.0-universal.apk"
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
        assertEquals("celldroidkit-arm64-v8a.apk", apkFile.name)
        assertArrayEquals(payload, apkFile.readBytes())
        assertFalse(File(outDir, "celldroidkit-arm64-v8a.apk.part").exists())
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
        }
    }
}
