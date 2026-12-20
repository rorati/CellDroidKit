package dev.celldroid.kit.module

import android.content.ContextWrapper
import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.CdkFileDigest
import dev.celldroid.api.CellModule
import dev.celldroid.api.HostServices
import dev.celldroid.api.ModuleManifest
import dev.celldroid.api.ModuleScreenController
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.runtime.CdkCatalogDocument
import dev.celldroid.runtime.CdkCatalogEntry
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.CdkTrustedKey
import dev.celldroid.runtime.computeKeyId
import dev.celldroid.runtime.encodeSignatureBlob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// ---- Classes de módulo usadas nos testes de isolamento ----
// São redefinidas a partir dos bytes `.class` por um carregador cujo pai é FilteringApiClassLoader,
// simulando o DEX de um módulo: só enxergam o que a lista permitida libera.

class IsolatedFixtureModule : CellModule {
    override val id: String = "fixture-module"
    override val apiVersion: Int = CELLDROID_MODULE_API_VERSION

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        IsolatedFixtureController("fixture")

    override fun onUnload() {
        System.setProperty("cdk.fixture.unloaded", "true")
    }
}

class IsolatedFixtureController(title: String) : ModuleScreenController {
    override val state: StateFlow<ModuleScreenSpec> = MutableStateFlow(ModuleScreenSpec(title = title))

    override fun onAction(actionId: String, payload: Map<String, String>) = Unit
}

/** Tenta usar uma classe interna do app: deve falhar quando carregada isolada. */
class IsolatedEscapeModule : CellModule {
    private val leaked: Any = CdkTrustStore.decodeHex32("00") ?: "sem-chave"
    override val id: String = "escape-module"
    override val apiVersion: Int = CELLDROID_MODULE_API_VERSION

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        throw UnsupportedOperationException(leaked.toString())
}

/** Carregador de teste: pai primeiro (filtro) e, para as classes de fixture, define a partir dos bytes. */
private class IsolatedFixtureLoader(
    parent: ClassLoader,
    private val source: ClassLoader,
    private val names: Set<String>,
) : ClassLoader(parent) {
    override fun findClass(name: String): Class<*> {
        if (name !in names) throw ClassNotFoundException(name)
        val bytes = source.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
            ?: throw ClassNotFoundException(name)
        return defineClass(name, bytes, 0, bytes.size)
    }
}

class CdkModuleRuntimeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var privateKey: PrivateKey
    private lateinit var publicKey: ByteArray
    private lateinit var trustStore: CdkTrustStore
    private lateinit var verifier: CdkSignatureVerifier
    private lateinit var modulesRoot: File
    private lateinit var stagingRoot: File
    private val json = Json { encodeDefaults = true }
    private val context = ContextWrapper(null)

    private val fixtureClassNames = setOf(
        IsolatedFixtureModule::class.java.name,
        IsolatedFixtureController::class.java.name,
        IsolatedEscapeModule::class.java.name,
    )

    @Before
    fun setUp() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        privateKey = pair.private
        val spki = pair.public.encoded
        publicKey = spki.copyOfRange(spki.size - 32, spki.size)
        trustStore = CdkTrustStore(embeddedPublicKeyHex = "", additionalKeys = listOf(CdkTrustedKey.fromPublicKey(publicKey)))
        verifier = CdkSignatureVerifier(trustStore, preferNative = { false })
        modulesRoot = File(tmp.root, "no_backup/modules")
        stagingRoot = File(tmp.root, "cache/cdk_staging")
        System.clearProperty("cdk.fixture.unloaded")
    }

    // ---- Utilitários ----

    private fun sign(message: ByteArray): ByteArray = Signature.getInstance("Ed25519").run {
        initSign(privateKey)
        update(message)
        sign()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun buildCdk(
        id: String = "fixture-module",
        version: String = "1.0.0",
        versionCode: Int = 1,
        entryClass: String = IsolatedFixtureModule::class.java.name,
        dex: ByteArray = "dex-v$versionCode".toByteArray(),
        extensions: List<String> = listOf("fixt"),
        tamperDexAfterSigning: Boolean = false,
    ): ByteArray {
        val ptBr = """{"module.name":"Módulo de teste","module.description":"Descrição"}""".toByteArray()
        val enUs = """{"module.name":"Fixture","module.description":"Description","only.en":"fallback"}""".toByteArray()
        val files = linkedMapOf(
            "classes.dex" to dex,
            "i18n/pt-BR.json" to ptBr,
            "i18n/en-US.json" to enUs,
        )
        val manifest = ModuleManifest(
            id = id,
            version = version,
            versionCode = versionCode,
            minApiVersion = CELLDROID_MODULE_API_VERSION,
            maxApiVersion = CELLDROID_MODULE_API_VERSION,
            entryClass = entryClass,
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            supportedExtensions = extensions,
            files = files.mapValues { (_, bytes) -> CdkFileDigest(sha256Hex(bytes), bytes.size.toLong()) },
        )
        val manifestBytes = json.encodeToString(ModuleManifest.serializer(), manifest).toByteArray()
        val sig = encodeSignatureBlob(computeKeyId(publicKey), sign(manifestBytes))
        if (tamperDexAfterSigning) files["classes.dex"] = dex.copyOf().also { it[0] = (it[0] + 1).toByte() }

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
            put("manifest.json", manifestBytes)
            put("manifest.sig", sig)
            files.forEach { (name, data) -> put(name, data) }
        }
        return out.toByteArray()
    }

    private fun writeCdk(bytes: ByteArray, name: String = "module-${System.nanoTime()}.cdk"): File =
        File(tmp.root, name).apply { writeBytes(bytes) }

    private fun newInstaller(maxArchiveBytes: Long = 16L * 1024 * 1024) = CdkModuleInstaller(
        context = context,
        verifier = verifier,
        maxArchiveBytes = maxArchiveBytes,
        modulesRootDir = modulesRoot,
        stagingRootDir = stagingRoot,
    )

    private fun pendingGcText(): String = File(modulesRoot, CdkModuleInstaller.PENDING_GC_FILE)
        .takeIf { it.isFile }?.readText().orEmpty()

    private fun causeChain(t: Throwable): List<Throwable> = generateSequence(t) { it.cause }.take(10).toList()

    // ---- Chaves e verificador ----

    @Test
    fun trustStoreDecodesHexAndMergesInjectedKeys() {
        val hex = publicKey.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val store = CdkTrustStore(embeddedPublicKeyHex = hex, additionalKeys = listOf(CdkTrustedKey.fromPublicKey(publicKey)))
        assertEquals(1, store.defaultTrustedKeys().size)
        assertArrayEquals(publicKey, store.defaultTrustedKeys().single().publicKey32)
        assertEquals(1, store.trustedKeys().size)
        assertNull(CdkTrustStore.decodeHex32("zz".repeat(32)))
        assertNull(CdkTrustStore.decodeHex32("ab"))
        assertTrue(CdkTrustStore(embeddedPublicKeyHex = "").defaultTrustedKeys().isEmpty())
    }

    @Test
    fun verifierFallsBackToJvmWhenNativeIsUnavailable() {
        val message = "mensagem".toByteArray()
        val sig = sign(message)
        val nativePreferred = CdkSignatureVerifier(trustStore, preferNative = { true })
        assertTrue(nativePreferred.verify(publicKey, message, sig))
        assertFalse(nativePreferred.verify(publicKey, message + byteArrayOf(1), sig))
        assertFalse(verifier.verify(publicKey.copyOf(31), message, sig))
    }

    @Test
    fun verifierWithoutTrustedKeysRejectsModules() {
        val empty = CdkSignatureVerifier(CdkTrustStore(embeddedPublicKeyHex = ""), preferNative = { false })
        try {
            empty.verifyCdkFile(writeCdk(buildCdk()))
            fail("Módulo aceito sem chave confiável")
        } catch (_: CdkSecurityException) {
        }
    }

    // ---- FilteringApiClassLoader ----

    @Test
    fun filteringLoaderExposesOnlyTheAllowedApi() {
        val host = javaClass.classLoader!!
        val filter = FilteringApiClassLoader(host)
        val downloads = FilteringApiClassLoader(host, "downloads-updates")
        val reader = "dev.celldroid.core.updates.TitleUpdateChecker"
        assertSame(host.loadClass(reader), downloads.loadClass(reader))
        assertTrue(runCatching { filter.loadClass(reader) }.exceptionOrNull() is ClassNotFoundException)
        assertTrue(runCatching { downloads.loadClass("dev.celldroid.kit.di.AppContainer") }
            .exceptionOrNull() is ClassNotFoundException)

        assertSame(String::class.java, filter.loadClass("java.lang.String"))
        assertSame(host.loadClass("kotlin.collections.CollectionsKt"), filter.loadClass("kotlin.collections.CollectionsKt"))
        assertSame(StateFlow::class.java, filter.loadClass("kotlinx.coroutines.flow.StateFlow"))
        assertSame(CellModule::class.java, filter.loadClass("dev.celldroid.api.CellModule"))
        assertSame(host.loadClass("android.os.Build\$VERSION"), filter.loadClass("android.os.Build\$VERSION"))
        assertTrue(FilteringApiClassLoader.isAllowed("kotlin.collections.List"))

        val blocked = listOf(
            "dev.celldroid.kit.di.AppContainer",
            "dev.celldroid.kit.module.CdkModuleInstaller",
            "dev.celldroid.core.crypto.PkgCryptoEngine",
            "android.app.Activity",
            "android.content.Context",
            "android.os.Build",
            "android.os.Build\$VERSION_CODES",
            "dalvik.system.DexClassLoader",
        )
        // Classes que existem no host, mas não podem chegar ao módulo.
        assertNotNull(host.loadClass("dev.celldroid.kit.di.AppContainer"))
        assertNotNull(host.loadClass("android.content.Context"))
        for (name in blocked) {
            assertFalse(name, FilteringApiClassLoader.isAllowed(name))
            try {
                filter.loadClass(name)
                fail("Classe deveria ser bloqueada: $name")
            } catch (_: ClassNotFoundException) {
            }
        }
        assertNull(filter.getResource("META-INF/MANIFEST.MF"))
        assertFalse(filter.getResources("META-INF/MANIFEST.MF").hasMoreElements())
    }

    // ---- CdkModuleInstaller ----

    @Test
    fun installWritesReadOnlyDexJarAndLayout() {
        val installer = newInstaller()
        val record = installer.installFromFile(writeCdk(buildCdk()))

        val dir = File(record.installDirPath)
        assertEquals(File(modulesRoot, "fixture-module/1-1.0.0").canonicalPath, dir.canonicalPath)
        val dexJar = File(record.dexJarPath)
        assertTrue(dexJar.isFile)
        assertFalse("code.dex.jar precisa ser 0444", dexJar.canWrite())
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ),
            Files.getPosixFilePermissions(dexJar.toPath()),
        )
        ZipFile(dexJar).use { zip ->
            assertEquals(listOf("classes.dex"), zip.entries().toList().map { it.name })
            assertArrayEquals("dex-v1".toByteArray(), zip.getInputStream(zip.getEntry("classes.dex")).readBytes())
        }
        assertTrue(File(dir, "manifest.json").isFile)
        assertEquals(72L, File(dir, "manifest.sig").length())
        assertTrue(File(dir, "i18n/pt-BR.json").isFile)
        assertTrue(File(dir, "i18n/en-US.json").isFile)
        assertFalse(File(dir, "code.dex.jar.tmp").exists())
        assertTrue(File(modulesRoot, "fixture-module/current.json").isFile)

        val records = installer.readInstalledRecords()
        assertEquals(listOf("fixture-module"), records.map { it.manifest.id })
        assertEquals(record.dexJarPath, records.single().dexJarPath)
    }

    @Test
    fun updateDefersOldVersionToPendingGcAndCleanupRemovesIt() {
        val installer = newInstaller()
        val v1 = installer.installFromFile(writeCdk(buildCdk(version = "1.0.0", versionCode = 1)))
        val v2 = installer.installFromStream(
            ByteArrayInputStream(buildCdk(version = "2.0.0", versionCode = 2)),
            "fixture.cdk",
        )

        val v1Dir = File(v1.installDirPath)
        val v2Dir = File(v2.installDirPath)
        assertTrue("v1 não pode ser apagada na sessão ativa", v1Dir.isDirectory)
        assertTrue(pendingGcText().contains(v1Dir.absolutePath))
        assertEquals(listOf(v1Dir.absolutePath), installer.pendingGcPaths())
        assertEquals("2.0.0", installer.readInstalledRecords().single().manifest.version)
        assertTrue(stagingRoot.listFiles().orEmpty().isEmpty())

        assertEquals(1, installer.cleanupPendingGc())
        assertFalse(v1Dir.exists())
        assertTrue(v2Dir.isDirectory)
        assertFalse(File(v2.dexJarPath).canWrite())
        assertFalse(File(modulesRoot, CdkModuleInstaller.PENDING_GC_FILE).exists())
    }

    @Test
    fun rollbackToPendingVersionIsNeverCollected() {
        val installer = newInstaller()
        val v1Bytes = buildCdk(version = "1.0.0", versionCode = 1)
        val v1 = installer.installFromFile(writeCdk(v1Bytes))
        val v2 = installer.installFromFile(writeCdk(buildCdk(version = "2.0.0", versionCode = 2)))
        val again = installer.installFromFile(writeCdk(v1Bytes))
        assertEquals(v1.installDirPath, again.installDirPath)

        installer.cleanupPendingGc()
        assertTrue(File(v1.installDirPath).isDirectory)
        assertFalse(File(v2.installDirPath).exists())
        assertEquals("1.0.0", installer.readInstalledRecords().single().manifest.version)
    }

    @Test
    fun reinstallRepairsCorruptedDexJarWithPositiveLength() {
        val installer = newInstaller()
        val cdkFile = writeCdk(buildCdk(version = "1.0.0", versionCode = 1))
        val initial = installer.installFromFile(cdkFile)
        val dexJar = File(initial.dexJarPath)

        // Case 1: non-ZIP garbage with positive length
        dexJar.setWritable(true)
        dexJar.writeBytes("corrupted-non-empty-bytes".toByteArray())
        assertTrue(dexJar.length() > 0L)

        val repairedFromGarbage = installer.installFromFile(cdkFile)
        val repairedJar1 = File(repairedFromGarbage.dexJarPath)
        assertFalse(repairedJar1.canWrite())
        ZipFile(repairedJar1).use { zip ->
            assertArrayEquals("dex-v1".toByteArray(), zip.getInputStream(zip.getEntry("classes.dex")).readBytes())
        }

        // Case 2: valid ZIP with exact same uncompressed classes.dex byte length, 1-byte flip (SHA-256 mismatch only)
        val expectedDex = "dex-v1".toByteArray()
        val sameLengthTamperedDex = expectedDex.copyOf().also { buf ->
            buf[buf.lastIndex] = (buf[buf.lastIndex].toInt() xor 0x01).toByte()
        }
        assertEquals(expectedDex.size, sameLengthTamperedDex.size)
        repairedJar1.setWritable(true)
        ZipOutputStream(repairedJar1.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(sameLengthTamperedDex)
            zip.closeEntry()
        }
        assertTrue(repairedJar1.length() > 0L)

        val repairedFromTamperedDex = installer.installFromFile(cdkFile)
        val repairedJar2 = File(repairedFromTamperedDex.dexJarPath)
        assertFalse(repairedJar2.canWrite())
        ZipFile(repairedJar2).use { zip ->
            assertArrayEquals(expectedDex, zip.getInputStream(zip.getEntry("classes.dex")).readBytes())
        }
        assertEquals(
            "fixture-module",
            newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames)).loadModule("fixture-module").id,
        )
    }

    @Test
    fun tamperedOrOversizedArchivesAreRejectedWithoutLeftovers() {
        val installer = newInstaller()
        try {
            installer.installFromFile(writeCdk(buildCdk(tamperDexAfterSigning = true)))
            fail("Módulo adulterado aceito")
        } catch (_: CdkSecurityException) {
        }
        assertTrue(installer.readInstalledRecords().isEmpty())

        val small = newInstaller(maxArchiveBytes = 64)
        try {
            small.installFromStream(ByteArrayInputStream(buildCdk()))
            fail("Arquivo acima do limite aceito")
        } catch (_: CdkSecurityException) {
        }
        assertTrue(stagingRoot.listFiles().orEmpty().isEmpty())
        assertFalse(File(modulesRoot, "fixture-module").exists())
    }

    // ---- CdkModuleRegistry ----

    private class FactoryProbe(private val source: ClassLoader, private val names: Set<String>) {
        var calls = 0
        val parents = mutableListOf<ClassLoader>()
        val factory: (File, ClassLoader) -> ClassLoader = { _, parent ->
            calls++
            parents += parent
            IsolatedFixtureLoader(parent, source, names)
        }
    }

    private fun newRegistry(installer: CdkModuleInstaller, probe: FactoryProbe) = CdkModuleRegistry(
        context = context,
        installer = installer,
        verifier = verifier,
        hostClassLoader = javaClass.classLoader!!,
        dexLoaderFactory = probe.factory,
    )

    @Test
    fun brokenReplacementLeavesWorkingModuleActive() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val first = registry.installFromFile(writeCdk(buildCdk()))
        val loaded = registry.loadModule(first.manifest.id)
        val broken = buildCdk(version = "2.0.0", versionCode = 2, entryClass = "dev.invalid.Missing")
        try {
            registry.installFromFile(writeCdk(broken))
            fail("Entrada inexistente aceita")
        } catch (_: CdkSecurityException) {
            assertEquals(first.installDirPath, installer.readCurrentRecord(first.manifest.id)?.installDirPath)
            assertSame(loaded, registry.loadModule(first.manifest.id))
        }
    }

    @Test
    fun registryBootIsLazyAndLoadsModulesInIsolation() {
        val installer = newInstaller()
        installer.installFromFile(writeCdk(buildCdk()))
        val probe = FactoryProbe(javaClass.classLoader!!, fixtureClassNames)
        val registry = newRegistry(installer, probe)

        assertTrue(registry.installedModules.value.isEmpty())
        assertEquals(1, registry.refreshInstalled().size)
        assertEquals("fixture-module", registry.findInstalledForExtension(".FIXT")?.manifest?.id)
        assertNull(registry.findInstalledForExtension("pkg"))
        assertEquals("Nenhum DEX pode ser aberto no boot", 0, probe.calls)

        val module = registry.loadModule("fixture-module")
        assertEquals(1, probe.calls)
        assertTrue(probe.parents.single() is FilteringApiClassLoader)
        assertEquals("fixture-module", module.id)
        assertEquals(CELLDROID_MODULE_API_VERSION, module.apiVersion)
        // Definida por outro carregador: mesma API, classe distinta da do host.
        assertNotSame(IsolatedFixtureModule::class.java, module.javaClass)
        assertTrue(module.javaClass.classLoader is IsolatedFixtureLoader)
        assertSame(module, registry.loadModule("fixture-module"))
        assertEquals(1, probe.calls)

        val pt = registry.readModuleStrings("fixture-module", "pt-BR")
        assertEquals("Módulo de teste", pt["module.name"])
        assertEquals("fallback", pt["only.en"])
        assertEquals("Fixture", registry.readModuleStrings("fixture-module", "en-GB")["module.name"])
        assertEquals("Fixture", registry.readModuleStrings("fixture-module", "fr-FR")["module.name"])
        assertEquals("Fixture", registry.readModuleStrings("fixture-module", "../../etc")["module.name"])
    }

    @Test
    fun moduleReferencingHostInternalsFailsToLoad() {
        val installer = newInstaller()
        installer.installFromFile(
            writeCdk(buildCdk(id = "escape-module", entryClass = IsolatedEscapeModule::class.java.name)),
        )
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        try {
            registry.loadModule("escape-module")
            fail("Módulo acessou classe interna do app")
        } catch (e: CdkSecurityException) {
            assertTrue(
                causeChain(e).toString(),
                causeChain(e).any { it is NoClassDefFoundError || it is ClassNotFoundException },
            )
        }
        assertFalse(registry.isLoaded("escape-module"))
    }

    @Test
    fun loadRevalidatesInstalledCode() {
        val installer = newInstaller()
        val record = installer.installFromFile(writeCdk(buildCdk()))
        val dexJar = File(record.dexJarPath)
        dexJar.setWritable(true)
        ZipOutputStream(dexJar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write("dex-adulterado".toByteArray())
            zip.closeEntry()
        }
        val probe = FactoryProbe(javaClass.classLoader!!, fixtureClassNames)
        try {
            newRegistry(installer, probe).loadModule("fixture-module")
            fail("Código adulterado foi carregado")
        } catch (_: CdkSecurityException) {
        }
        assertEquals(0, probe.calls)
    }

    @Test
    fun uninstallDefersGcWhenLoadedAndDeletesImmediatelyOtherwise() {
        val installer = newInstaller()
        val record = installer.installFromFile(writeCdk(buildCdk()))
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        registry.refreshInstalled()
        registry.loadModule("fixture-module")

        registry.uninstallModule("fixture-module")
        val dir = File(record.installDirPath)
        assertEquals("true", System.getProperty("cdk.fixture.unloaded"))
        assertFalse(registry.isLoaded("fixture-module"))
        assertTrue("Diretório mapeado não pode sumir na sessão", dir.isDirectory)
        assertTrue(pendingGcText().contains(dir.absolutePath))
        assertFalse(File(modulesRoot, "fixture-module/current.json").exists())
        assertTrue(registry.installedModules.value.isEmpty())
        assertNull(installer.readCurrentRecord("fixture-module"))

        registry.cleanupPendingGc()
        assertFalse(dir.exists())
        assertFalse(File(modulesRoot, "fixture-module").exists())

        // Sem carga nesta sessão: remoção imediata.
        val again = installer.installFromFile(writeCdk(buildCdk(version = "3.0.0", versionCode = 3)))
        val fresh = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        fresh.uninstallModule("fixture-module")
        assertFalse(File(again.installDirPath).exists())
        assertFalse(pendingGcText().contains(again.installDirPath))
    }

    // ---- GithubReleaseCatalogClient ----

    private class FakeTransport : CdkHttpTransport {
        val requests = mutableListOf<CdkHttpRequest>()
        var handler: (CdkHttpRequest) -> CdkHttpResponse = { throw IOException("sem rede") }

        override fun execute(request: CdkHttpRequest): CdkHttpResponse {
            requests += request
            return handler(request)
        }
    }

    private fun ok(body: ByteArray, headers: Map<String, String> = emptyMap()) =
        CdkHttpResponse(200, headers.mapKeys { it.key.lowercase() }, ByteArrayInputStream(body), body.size.toLong())

    private val catalogUrl = "https://example.invalid/catalog.json"
    private val sigUrl = "https://example.invalid/catalog.sig"
    private val moduleUrl = "https://example.invalid/fixture.cdk"

    private fun catalogFor(moduleBytes: ByteArray): Pair<ByteArray, ByteArray> {
        val doc = CdkCatalogDocument(
            generatedAtEpochSec = 1_700_000_000L,
            modules = listOf(
                CdkCatalogEntry(
                    id = "fixture-module",
                    version = "1.0.0",
                    versionCode = 1,
                    minApiVersion = 1,
                    maxApiVersion = 1,
                    displayNameKey = "module.name",
                    descriptionKey = "module.description",
                    downloadUrl = moduleUrl,
                    sha256 = sha256Hex(moduleBytes),
                    sizeBytes = moduleBytes.size.toLong(),
                ),
            ),
        )
        val bytes = json.encodeToString(CdkCatalogDocument.serializer(), doc).toByteArray()
        return bytes to encodeSignatureBlob(computeKeyId(publicKey), sign(bytes))
    }

    private fun newClient(transport: FakeTransport) = GithubReleaseCatalogClient(
        verifier = verifier,
        cacheDir = File(tmp.root, "cache"),
        catalogUrl = catalogUrl,
        signatureUrl = sigUrl,
        transport = transport,
    )

    @Test
    fun catalogUsesEtagCacheAndBearerToken() {
        val moduleBytes = buildCdk()
        val (catalog, sig) = catalogFor(moduleBytes)
        val transport = FakeTransport()
        transport.handler = { req ->
            when {
                req.url == catalogUrl && req.headers["If-None-Match"] == "\"v1\"" -> CdkHttpResponse(304)
                req.url == catalogUrl -> ok(catalog, mapOf("ETag" to "\"v1\""))
                req.url == sigUrl -> ok(sig)
                else -> CdkHttpResponse(404)
            }
        }
        val client = newClient(transport)

        val first = client.fetchCatalog(bearerToken = "token-teste")
        assertFalse(first.fromCache)
        assertEquals("fixture-module", first.document.modules.single().id)
        assertEquals(2, transport.requests.size)
        assertTrue(transport.requests.all { it.headers["Authorization"] == "Bearer token-teste" })
        assertNull(transport.requests.first().headers["If-None-Match"])
        val cacheDir = File(tmp.root, "cache/${GithubReleaseCatalogClient.CACHE_DIR_NAME}")
        assertTrue(File(cacheDir, "catalog.json").isFile)
        assertTrue(File(cacheDir, "catalog.sig").isFile)
        assertEquals("\"v1\"", File(cacheDir, "catalog.etag").readText())

        transport.requests.clear()
        val second = client.fetchCatalog()
        assertTrue(second.fromCache)
        assertFalse(second.stale)
        assertEquals(first.document, second.document)
        assertEquals(1, transport.requests.size)
        assertEquals("\"v1\"", transport.requests.single().headers["If-None-Match"])
        assertNull(transport.requests.single().headers["Authorization"])

        // Cache adulterado + 304: descartado e baixado de novo sem If-None-Match.
        File(cacheDir, "catalog.json").writeBytes(catalog.copyOf().also { it[it.size - 2] = 'X'.code.toByte() })
        transport.requests.clear()
        val third = client.fetchCatalog()
        assertFalse(third.fromCache)
        assertEquals(3, transport.requests.size)
        assertNull(transport.requests[1].headers["If-None-Match"])

        // Sem rede: usa o cache verificado como desatualizado.
        transport.handler = { throw IOException("offline") }
        val offline = client.fetchCatalog()
        assertTrue(offline.fromCache)
        assertTrue(offline.stale)

        try {
            client.fetchCatalog(bearerToken = "quebra\nlinha")
            fail("Token com quebra de linha aceito")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun tamperedCatalogIsRejectedAndCacheKept() {
        val (catalog, sig) = catalogFor(buildCdk())
        val transport = FakeTransport()
        transport.handler = { req -> if (req.url == catalogUrl) ok(catalog) else ok(sig) }
        val client = newClient(transport)
        client.fetchCatalog()

        val tampered = catalog.toString(Charsets.UTF_8).replace("fixture-module", "fixture-modulf").toByteArray()
        transport.handler = { req -> if (req.url == catalogUrl) ok(tampered) else ok(sig) }
        try {
            client.fetchCatalog(forceRefresh = true)
            fail("Catálogo adulterado aceito")
        } catch (_: CdkSecurityException) {
        }
        assertEquals("fixture-module", client.cachedCatalogOrNull()?.modules?.single()?.id)

        val oversized = ByteArray(2 * 1024 * 1024 + 1)
        transport.handler = { req -> if (req.url == catalogUrl) ok(oversized) else ok(sig) }
        try {
            client.fetchCatalog(forceRefresh = true)
            fail("Catálogo acima de 2 MiB aceito")
        } catch (_: CdkSecurityException) {
        }

        val insecure = GithubReleaseCatalogClient(verifier, File(tmp.root, "c2"), catalogUrl = "http://example.invalid/c.json", transport = transport)
        try {
            insecure.fetchCatalog(allowStaleCacheOnError = false)
            fail("URL sem HTTPS aceita")
        } catch (_: CdkSecurityException) {
        }
    }

    @Test
    fun downloadChecksSizeAndSha256AndInstalls() {
        val moduleBytes = buildCdk()
        val (catalog, sig) = catalogFor(moduleBytes)
        val transport = FakeTransport()
        var served = moduleBytes
        transport.handler = { req ->
            when (req.url) {
                catalogUrl -> ok(catalog)
                sigUrl -> ok(sig)
                moduleUrl -> ok(served)
                else -> CdkHttpResponse(404)
            }
        }
        val client = newClient(transport)
        val entry = client.fetchCatalog().document.modules.single()

        val target = File(tmp.root, "downloads/fixture.cdk")
        var lastProgress = 0L to 0L
        client.downloadModule(entry, bearerToken = "tok", targetFile = target) { done, total -> lastProgress = done to total }
        assertArrayEquals(moduleBytes, target.readBytes())
        assertEquals(moduleBytes.size.toLong() to moduleBytes.size.toLong(), lastProgress)
        assertEquals("Bearer tok", transport.requests.last().headers["Authorization"])
        assertEquals("fixture-module", newInstaller().installFromFile(target).manifest.id)

        served = moduleBytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        val bad = File(tmp.root, "downloads/bad.cdk")
        try {
            client.downloadModule(entry, targetFile = bad)
            fail("Módulo com SHA-256 divergente aceito")
        } catch (_: CdkSecurityException) {
        }
        assertFalse(bad.exists())
        assertFalse(File(bad.parentFile, "bad.cdk.part").exists())

        served = moduleBytes + byteArrayOf(1, 2, 3)
        try {
            client.downloadModule(entry, targetFile = bad)
            fail("Módulo maior que o declarado aceito")
        } catch (_: CdkSecurityException) {
        }
        try {
            client.downloadModule(entry.copy(sizeBytes = 17L * 1024 * 1024), targetFile = bad)
            fail("Módulo acima de 16 MiB aceito")
        } catch (_: CdkSecurityException) {
        }
    }

    @Test
    fun privateGithubLatestDownloadFallsBackToAuthenticatedApiAssets() {
        val moduleBytes = buildCdk()
        val base = "https://github.com/rorati/celldroidkit-modules/releases/latest/download"
        val doc = CdkCatalogDocument(
            generatedAtEpochSec = 1_700_000_000L,
            modules = listOf(
                CdkCatalogEntry(
                    id = "fixture-module",
                    version = "1.0.0",
                    versionCode = 1,
                    minApiVersion = 1,
                    maxApiVersion = 1,
                    displayNameKey = "module.name",
                    descriptionKey = "module.description",
                    downloadUrl = "$base/fixture-module-1.0.0.cdk",
                    sha256 = sha256Hex(moduleBytes),
                    sizeBytes = moduleBytes.size.toLong(),
                ),
            ),
        )
        val catalogBytes = json.encodeToString(CdkCatalogDocument.serializer(), doc).toByteArray()
        val sigBytes = encodeSignatureBlob(computeKeyId(publicKey), sign(catalogBytes))
        val releaseMeta = """
            {
              "assets": [
                {"name": "catalog.json", "url": "https://api.github.com/repos/rorati/celldroidkit-modules/releases/assets/1"},
                {"name": "catalog.sig", "url": "https://api.github.com/repos/rorati/celldroidkit-modules/releases/assets/2"},
                {"name": "fixture-module-1.0.0.cdk", "url": "https://api.github.com/repos/rorati/celldroidkit-modules/releases/assets/3"}
              ]
            }
        """.trimIndent().toByteArray()

        val transport = FakeTransport()
        transport.handler = { req ->
            when (req.url) {
                "https://api.github.com/repos/rorati/celldroidkit-modules/releases/latest" -> ok(releaseMeta)
                "https://api.github.com/repos/rorati/celldroidkit-modules/releases/assets/1" -> ok(catalogBytes)
                "https://api.github.com/repos/rorati/celldroidkit-modules/releases/assets/2" -> ok(sigBytes)
                "https://api.github.com/repos/rorati/celldroidkit-modules/releases/assets/3" -> ok(moduleBytes)
                else -> CdkHttpResponse(404)
            }
        }
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = File(tmp.root, "private_cache"),
            catalogUrl = "$base/catalog.json",
            signatureUrl = "$base/catalog.sig",
            transport = transport,
        )
        val fetched = client.fetchCatalog(bearerToken = "priv-token")
        assertFalse(fetched.fromCache)
        val entry = fetched.document.modules.single()
        val out = File(tmp.root, "private_dl/fixture.cdk")
        client.downloadModule(entry, bearerToken = "priv-token", targetFile = out)
        assertArrayEquals(moduleBytes, out.readBytes())
        assertTrue(GithubReleaseCatalogClient.DEFAULT_CATALOG_URL.contains("rorati/celldroidkit-modules"))
        assertTrue(GithubReleaseCatalogClient.DEFAULT_SIGNATURE_URL.contains("rorati/celldroidkit-modules"))
    }

    @Test
    fun bearerTokenIsScopedToTrustedOriginsAndInstalledManifestValidatesEntryClassAndSignatureRepair() {
        val moduleBytes = buildCdk()
        val thirdPartyUrl = "https://cdn.thirdparty.invalid/fixture.cdk"
        val portMismatchUrl = "https://example.invalid:8443/fixture.cdk"
        val transport = FakeTransport()
        transport.handler = { req ->
            when (req.url) {
                thirdPartyUrl, portMismatchUrl -> ok(moduleBytes)
                else -> CdkHttpResponse(404)
            }
        }
        val client = newClient(transport)
        val baseEntry = CdkCatalogEntry(
            id = "fixture-module",
            version = "1.0.0",
            versionCode = 1,
            minApiVersion = 1,
            maxApiVersion = 1,
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            downloadUrl = thirdPartyUrl,
            sha256 = sha256Hex(moduleBytes),
            sizeBytes = moduleBytes.size.toLong(),
        )

        client.downloadModule(
            entry = baseEntry,
            bearerToken = "secret-tok",
            targetFile = File(tmp.root, "dl_thirdparty/fixture.cdk"),
        )
        assertNull(transport.requests.last().headers["Authorization"])

        client.downloadModule(
            entry = baseEntry.copy(downloadUrl = portMismatchUrl),
            bearerToken = "secret-tok",
            targetFile = File(tmp.root, "dl_portmismatch/fixture.cdk"),
        )
        assertNull(transport.requests.last().headers["Authorization"])

        assertTrue(
            GithubReleaseCatalogClient.isTrustedAuthDestination(
                "https://github.com/rorati/CellDroidKit/releases/download/v1.0.0/app.apk",
                listOf(catalogUrl),
            ),
        )
        assertFalse(
            GithubReleaseCatalogClient.isTrustedAuthDestination(
                "https://github.com:8443/rorati/CellDroidKit/releases/download/v1.0.0/app.apk",
                listOf(catalogUrl),
            ),
        )

        // verifyInstalledManifest must reject malformed entryClass even if signed
        val badManifest = ModuleManifest(
            id = "fixture-module",
            version = "1.0.0",
            versionCode = 1,
            minApiVersion = CELLDROID_MODULE_API_VERSION,
            maxApiVersion = CELLDROID_MODULE_API_VERSION,
            entryClass = "../BadEntryClass",
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            files = emptyMap(),
        )
        val badManifestBytes = json.encodeToString(ModuleManifest.serializer(), badManifest).toByteArray()
        val badSigBytes = encodeSignatureBlob(computeKeyId(publicKey), sign(badManifestBytes))
        try {
            verifier.verifyInstalledManifest(badManifestBytes, badSigBytes, "fixture-module")
            fail("Deveria rejeitar entryClass inválido em verifyInstalledManifest")
        } catch (_: CdkSecurityException) {
            // esperado
        }

        // Corrupted/missing manifest.sig must be repaired on reinstall (not skipped by isIdenticalInstall)
        val installer = newInstaller()
        val cdkFile = writeCdk(moduleBytes)
        val firstInstall = installer.installFromFile(cdkFile)
        val sigFile = File(firstInstall.installDirPath, CdkModuleInstaller.SIGNATURE_FILE)
        assertTrue(sigFile.isFile)
        sigFile.writeBytes(ByteArray(10) { 0x7F })
        val repairedInstall = installer.installFromFile(cdkFile)
        val repairedSig = File(repairedInstall.installDirPath, CdkModuleInstaller.SIGNATURE_FILE)
        assertTrue(repairedSig.isFile && repairedSig.length() > 10L)
    }
}
