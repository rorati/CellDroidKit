package dev.celldroid.kit.module

import android.content.ContextWrapper
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.crypto.NativeCryptoEngine
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.MAGIC_CDKS
import dev.celldroid.runtime.SIG_BLOB_SIZE
import dev.celldroid.runtime.computeKeyId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class CdkNativeAndSmokeIntegrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun smokeArchiveOrAssume(): File {
        val rawPath = System.getProperty("cdk.smoke.archive")
            ?.takeIf { it.isNotBlank() }
            ?: "../cdk-smoke-module/build/cdk/dist/smoke-diagnostic-1.0.0.cdk"
        val file = File(rawPath)
        assumeTrue("Arquivo .cdk smoke ausente: ${file.absolutePath}", file.isFile)
        return file
    }

    private fun releaseDirOrAssume(): File {
        val rawPath = System.getProperty("cdk.release.dir")
            ?.takeIf { it.isNotBlank() }
            ?: "../build/cdk-release"
        val dir = File(rawPath)
        assumeTrue("Pasta cdk-release ausente: ${dir.absolutePath}", dir.isDirectory)
        return dir
    }

    private fun sha256Hex(file: File): String =
        MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun flipEntryByte(sourceZip: File, targetEntry: String, destZip: File) {
        ZipFile(sourceZip).use { zin ->
            ZipOutputStream(destZip.outputStream()).use { zout ->
                val entries = zin.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val data = zin.getInputStream(entry).use { it.readBytes() }
                    if (entry.name == targetEntry && data.isNotEmpty()) {
                        data[0] = (data[0].toInt() xor 0x01).toByte()
                    }
                    zout.putNextEntry(ZipEntry(entry.name))
                    zout.write(data)
                    zout.closeEntry()
                }
            }
        }
    }

    @Test
    fun buildConfigTrustedKeyMatchesEmbeddedHex() {
        val hex = BuildConfig.CDK_TRUSTED_PUBKEY_HEX
        assertEquals("Chave pública Ed25519 embarcada deve ter 64 chars hex", 64, hex.length)
        val decoded = CdkTrustStore.decodeHex32(hex)
        assertNotNull("Chave embarcada deve decodificar em 32 bytes", decoded)

        val keys = CdkTrustStore().defaultTrustedKeys()
        assertEquals(1, keys.size)
        assertArrayEquals(decoded, keys.single().publicKey32)
        assertEquals(computeKeyId(decoded!!), keys.single().keyId)
    }

    @Test
    fun nativeC11AndJvmVerifiersValidateRealSmokeCdkAndRejectTampering() {
        val smokeFile = smokeArchiveOrAssume()
        assumeTrue("Biblioteca nativa libcelldroidcrypto indisponível neste host", NativeCryptoEngine.isLoaded())

        val trustStore = CdkTrustStore()
        val nativeVerifier = CdkSignatureVerifier(trustStore, preferNative = { true })
        val jvmVerifier = CdkSignatureVerifier(trustStore, preferNative = { false })

        val verifiedNative = nativeVerifier.verifyCdkFile(smokeFile)
        val verifiedJvm = jvmVerifier.verifyCdkFile(smokeFile)

        assertEquals("smoke-diagnostic", verifiedNative.manifest.id)
        assertEquals("dev.celldroid.smoke.SmokeTestModule", verifiedNative.manifest.entryClass)
        assertEquals(listOf("cdktest"), verifiedNative.manifest.supportedExtensions)
        assertEquals(verifiedNative, verifiedJvm)

        // Adulteração de 1 bit no manifest.sig deve falhar tanto no C11 quanto na JVM.
        val badSigZip = File(tmp.root, "bad-sig.cdk")
        flipEntryByte(smokeFile, "manifest.sig", badSigZip)
        for (verifier in listOf(nativeVerifier, jvmVerifier)) {
            try {
                verifier.verifyCdkFile(badSigZip)
                fail("Adulteração em manifest.sig deveria ser rejeitada")
            } catch (_: CdkSecurityException) {
            }
        }

        // Adulteração de 1 bit no manifest.json deve falhar na verificação Ed25519 C11 e JVM.
        val badManifestZip = File(tmp.root, "bad-manifest.cdk")
        flipEntryByte(smokeFile, "manifest.json", badManifestZip)
        for (verifier in listOf(nativeVerifier, jvmVerifier)) {
            try {
                verifier.verifyCdkFile(badManifestZip)
                fail("Adulteração em manifest.json deveria ser rejeitada")
            } catch (_: CdkSecurityException) {
            }
        }
    }

    @Test
    fun nativeAndJvmVerifiersValidateGeneratedCatalogAndSig() {
        val releaseDir = releaseDirOrAssume()
        val catalogFile = File(releaseDir, "catalog.json")
        val catalogSig = File(releaseDir, "catalog.sig")
        assumeTrue("catalog.json ausente", catalogFile.isFile)
        assumeTrue("catalog.sig ausente", catalogSig.isFile)
        assumeTrue("Biblioteca nativa libcelldroidcrypto indisponível neste host", NativeCryptoEngine.isLoaded())

        val sigBytes = catalogSig.readBytes()
        assertEquals(SIG_BLOB_SIZE, sigBytes.size)
        assertArrayEquals(MAGIC_CDKS, sigBytes.copyOf(4))

        val trustStore = CdkTrustStore()
        val nativeVerifier = CdkSignatureVerifier(trustStore, preferNative = { true })
        val jvmVerifier = CdkSignatureVerifier(trustStore, preferNative = { false })

        val docNative = nativeVerifier.verifyCatalog(catalogFile.readBytes(), sigBytes)
        val docJvm = jvmVerifier.verifyCatalog(catalogFile.readBytes(), sigBytes)
        assertEquals(docNative, docJvm)

        val required = setOf("trophy-tools", "downloads-updates", "files-pkg-server", "backup-center", "theme-editor")
        assertTrue(docNative.modules.map { it.id }.containsAll(required))
        for (entry in docNative.modules) {
            assertFalse(entry.id in setOf("smoke-diagnostic", "save-tools"))
            val file = File(releaseDir, entry.downloadUrl.substringAfterLast('/'))
            assertEquals(sha256Hex(file), entry.sha256)
            assertEquals(file.length(), entry.sizeBytes)
            assertEquals(entry.id, nativeVerifier.verifyCdkFile(file).manifest.id)
        }

        val tamperedCatalog = catalogFile.readBytes().also {
            val mid = it.size / 2
            it[mid] = (it[mid].toInt() xor 0x01).toByte()
        }
        try {
            nativeVerifier.verifyCatalog(tamperedCatalog, sigBytes)
            fail("Catálogo adulterado deveria ser rejeitado pelo verificador nativo C11")
        } catch (_: CdkSecurityException) {
        }
    }

    @Test
    fun installerInstallsSmokeCdkReadOnlyAndReadsI18nWithoutLoadingDex() {
        val smokeFile = smokeArchiveOrAssume()
        assumeTrue("Biblioteca nativa libcelldroidcrypto indisponível neste host", NativeCryptoEngine.isLoaded())

        val trustStore = CdkTrustStore()
        val nativeVerifier = CdkSignatureVerifier(trustStore, preferNative = { true })
        val modulesRoot = File(tmp.root, "no_backup/modules")
        val stagingRoot = File(tmp.root, "cache/cdk_staging")
        val fakeCtx = ContextWrapper(null)

        val installer = CdkModuleInstaller(
            context = fakeCtx,
            verifier = nativeVerifier,
            modulesRootDir = modulesRoot,
            stagingRootDir = stagingRoot,
        )
        val registry = CdkModuleRegistry(
            context = fakeCtx,
            installer = installer,
            verifier = nativeVerifier,
        )

        val installed = registry.installFromFile(smokeFile)
        val dexJar = File(installed.dexJarPath)
        assertTrue(dexJar.isFile)
        assertFalse("DexClassLoader não pode ser criado durante a instalação", registry.isLoaded("smoke-diagnostic"))

        val expectedPerms = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.OTHERS_READ,
        )
        assertEquals(expectedPerms, Files.getPosixFilePermissions(dexJar.toPath()))
        assertFalse("code.dex.jar deve permanecer somente leitura (0444)", dexJar.canWrite())

        val ptStrings = registry.readModuleStrings("smoke-diagnostic", "pt-BR")
        val enStrings = registry.readModuleStrings("smoke-diagnostic", "en-US")
        assertTrue(ptStrings.containsKey("module.name"))
        assertTrue(enStrings.containsKey("module.name"))
        assertFalse("Leitura de i18n não pode carregar classes.dex", registry.isLoaded("smoke-diagnostic"))
    }
}
