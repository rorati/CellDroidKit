package dev.celldroid.kit.module

import android.content.ContextWrapper
import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.CdkFileDigest
import dev.celldroid.api.CellModule
import dev.celldroid.api.HostServices
import dev.celldroid.api.ModuleManifest
import dev.celldroid.api.ModuleScreenController
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.kit.ProjectSources
import dev.celldroid.runtime.CdkCatalogDocument
import dev.celldroid.runtime.CdkCatalogEntry
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.CdkTrustedKey
import dev.celldroid.runtime.computeKeyId
import dev.celldroid.runtime.encodeSignatureBlob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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

class RepairableFixtureModule : CellModule {
    override val id: String = "mod-repairable"
    override val apiVersion: Int = CELLDROID_MODULE_API_VERSION

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        IsolatedFixtureController("repairable")
}

class UnverifiableFixtureModule : CellModule {
    override val id: String = "mod-unverifiable"
    override val apiVersion: Int = CELLDROID_MODULE_API_VERSION

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        IsolatedFixtureController("unverifiable")
}

class ModAFixtureModule : CellModule {
    override val id: String = "mod-a"
    override val apiVersion: Int = CELLDROID_MODULE_API_VERSION

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        IsolatedFixtureController("mod-a")
}

class ModBFixtureModule : CellModule {
    override val id: String = "mod-b"
    override val apiVersion: Int = CELLDROID_MODULE_API_VERSION

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        IsolatedFixtureController("mod-b")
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

class LatchUnloadModule : CellModule {
    override val id: String = "latch-module"
    override val apiVersion: Int = CELLDROID_MODULE_API_VERSION

    override fun createScreen(host: HostServices, launchUri: String?): ModuleScreenController =
        IsolatedFixtureController("latch")

    override fun onUnload() {
        enteredUnload?.countDown()
        releaseUnload?.await(5, TimeUnit.SECONDS)
    }

    companion object {
        @Volatile
        var enteredUnload: CountDownLatch? = null

        @Volatile
        var releaseUnload: CountDownLatch? = null
    }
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
        RepairableFixtureModule::class.java.name,
        UnverifiableFixtureModule::class.java.name,
        ModAFixtureModule::class.java.name,
        ModBFixtureModule::class.java.name,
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
        assertEquals(File(modulesRoot, "fixture-module").canonicalPath, dir.parentFile.canonicalPath)
        assertTrue(
            "Diretório instalado deve usar identificador único imutável v1-<hex>: ${dir.name}",
            Regex("""^v1-[0-9a-f]{8}$""").matches(dir.name),
        )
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
    fun activePendingGcVersionIsNeverCollectedAndDowngradeIsBlocked() {
        val installer = newInstaller()
        val v1Bytes = buildCdk(version = "1.0.0", versionCode = 1)
        val v1 = installer.installFromFile(writeCdk(v1Bytes))
        installer.scheduleGc(v1.installDirPath)
        assertEquals(0, installer.cleanupPendingGc())
        assertTrue(File(v1.installDirPath).isDirectory)

        val v2 = installer.installFromFile(writeCdk(buildCdk(version = "2.0.0", versionCode = 2)))
        try {
            installer.installFromFile(writeCdk(v1Bytes))
            fail("Downgrade para versão anterior deveria ser recusado")
        } catch (_: CdkSecurityException) {
        }

        installer.cleanupPendingGc()
        assertFalse(File(v1.installDirPath).exists())
        assertTrue(File(v2.installDirPath).isDirectory)
        assertEquals("2.0.0", installer.readInstalledRecords().single().manifest.version)
    }

    @Test
    fun reinstallRepairsCorruptedDexJarWithPositiveLength() {
        val installer = newInstaller()
        val cdkFile = writeCdk(buildCdk(version = "1.0.0", versionCode = 1))
        val initial = installer.installFromFile(cdkFile)
        val dexJar = File(initial.dexJarPath)

        // Case 1: non-ZIP garbage with positive length -> classified as Corrupt until explicit repair
        dexJar.setWritable(true)
        dexJar.writeBytes("corrupted-non-empty-bytes".toByteArray())
        assertTrue(dexJar.length() > 0L)
        assertEquals(
            listOf(CorruptModuleInstall("fixture-module", highestVerifiedVersionCode = 1, rawDirName = "fixture-module")),
            installer.listCorruptInstalls(),
        )
        try {
            installer.installFromFile(cdkFile)
            fail("code.dex.jar corrompido deve exigir allowRepairCorruptInstall = true")
        } catch (_: CdkSecurityException) {
        }

        val repairedFromGarbage = installer.installFromFile(cdkFile, allowRepairCorruptInstall = true)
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
        try {
            installer.installFromFile(cdkFile)
            fail("SHA-256 divergente em code.dex.jar deve exigir allowRepairCorruptInstall = true")
        } catch (_: CdkSecurityException) {
        }

        val repairedFromTamperedDex = installer.installFromFile(cdkFile, allowRepairCorruptInstall = true)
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

    private fun newRegistry(
        installer: CdkModuleInstaller,
        probe: FactoryProbe,
        initialDisabledStateReady: Boolean = true,
    ) = CdkModuleRegistry(
        context = context,
        installer = installer,
        verifier = verifier,
        hostClassLoader = javaClass.classLoader!!,
        dexLoaderFactory = probe.factory,
        initialDisabledStateReady = initialDisabledStateReady,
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

        // Na mesma sessão em que o DEX foi mapeado, cleanupPendingGc protege o diretório contra SIGBUS.
        registry.cleanupPendingGc()
        assertTrue("Diretório mapeado não pode sumir na mesma sessão em cleanupPendingGc", dir.isDirectory)

        // Na próxima inicialização (nova instância sem DEX mapeado), coleta versão pendente, .uninstalling e pasta vazia.
        val nextBoot = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        nextBoot.cleanupPendingGc()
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

    private val catalogUrl = "https://example.invalid/catalog.cdkindex"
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

    private fun indexBytesFor(catalogBytes: ByteArray, sigBytes: ByteArray): ByteArray {
        val catB64 = Base64.getEncoder().encodeToString(catalogBytes)
        val sigB64 = Base64.getEncoder().encodeToString(sigBytes)
        return """{"format":"CDKIndex","version":1,"catalogBase64":"$catB64","signatureBase64":"$sigB64"}"""
            .toByteArray(Charsets.UTF_8)
    }

    private fun newClient(transport: FakeTransport) = GithubReleaseCatalogClient(
        verifier = verifier,
        cacheDir = File(tmp.root, "cache"),
        catalogUrl = catalogUrl,
        transport = transport,
    )

    @Test
    fun catalogUsesEtagCacheAndBearerToken() {
        val moduleBytes = buildCdk()
        val (catalog, sig) = catalogFor(moduleBytes)
        val indexBytes = indexBytesFor(catalog, sig)
        val transport = FakeTransport()
        transport.handler = { req ->
            when {
                req.url == catalogUrl && req.headers["If-None-Match"] == "\"v1\"" -> CdkHttpResponse(304)
                req.url == catalogUrl -> ok(indexBytes, mapOf("ETag" to "\"v1\""))
                else -> CdkHttpResponse(404)
            }
        }
        val client = newClient(transport)

        val first = client.fetchCatalog(bearerToken = "token-teste")
        assertFalse(first.fromCache)
        assertEquals("fixture-module", first.document.modules.single().id)
        assertEquals(1, transport.requests.size)
        assertEquals("Bearer token-teste", transport.requests.single().headers["Authorization"])
        assertNull(transport.requests.single().headers["If-None-Match"])
        val cacheDir = File(tmp.root, "cache/${GithubReleaseCatalogClient.CACHE_DIR_NAME}")
        val metaFile = File(cacheDir, GithubReleaseCatalogClient.META_FILE_NAME)
        assertTrue(metaFile.isFile)
        assertTrue(
            Json.parseToJsonElement(metaFile.readText()).jsonObject["etag"]?.jsonPrimitive?.content == "\"v1\"",
        )

        transport.requests.clear()
        val second = client.fetchCatalog()
        assertTrue(second.fromCache)
        assertFalse(second.stale)
        assertEquals(first.document, second.document)
        assertEquals(1, transport.requests.size)
        assertEquals("\"v1\"", transport.requests.single().headers["If-None-Match"])
        assertNull(transport.requests.single().headers["Authorization"])

        // Cache corrompido durante 304: limpa ETag inválido sem fazer 2º GET no mesmo ciclo; próximo ciclo recupera sem If-None-Match.
        var corruptOnNext304 = true
        transport.handler = { req ->
            when {
                req.url == catalogUrl && req.headers["If-None-Match"] == "\"v1\"" -> {
                    if (corruptOnNext304) {
                        corruptOnNext304 = false
                        metaFile.writeText("{corrompido")
                    }
                    CdkHttpResponse(304)
                }
                req.url == catalogUrl -> ok(indexBytes, mapOf("ETag" to "\"v1\""))
                else -> CdkHttpResponse(404)
            }
        }
        transport.requests.clear()
        try {
            client.fetchCatalog()
            fail("304 sem cache válido deveria lançar exceção sem segundo GET")
        } catch (e: CdkCatalogException) {
            assertFalse(e.hasValidCache)
            assertEquals(CdkCatalogErrorKind.NETWORK, e.kind)
        }
        assertEquals(1, transport.requests.size)

        transport.requests.clear()
        val third = client.fetchCatalog()
        assertFalse(third.fromCache)
        assertEquals(1, transport.requests.size)
        assertNull(transport.requests.single().headers["If-None-Match"])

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
        transport.handler = { req -> if (req.url == catalogUrl) ok(indexBytesFor(catalog, sig)) else CdkHttpResponse(404) }
        val client = newClient(transport)
        client.fetchCatalog()

        val tampered = catalog.toString(Charsets.UTF_8).replace("fixture-module", "fixture-modulf").toByteArray()
        transport.handler = { req -> if (req.url == catalogUrl) ok(indexBytesFor(tampered, sig)) else CdkHttpResponse(404) }
        try {
            client.fetchCatalog(forceRefresh = true)
            fail("Catálogo adulterado aceito")
        } catch (e: CdkCatalogException) {
            assertTrue(e.hasValidCache)
            assertEquals(CdkCatalogErrorKind.SIGNATURE, e.kind)
        }
        assertEquals("fixture-module", client.cachedCatalogOrNull()?.modules?.single()?.id)

        val oversized = ByteArray(GithubReleaseCatalogClient.MAX_INDEX_BYTES.toInt() + 1)
        transport.handler = { req -> if (req.url == catalogUrl) ok(oversized) else CdkHttpResponse(404) }
        try {
            client.fetchCatalog(forceRefresh = true)
            fail("Índice acima de MAX_INDEX_BYTES aceito")
        } catch (e: CdkCatalogException) {
            assertTrue(e.hasValidCache)
            assertEquals(CdkCatalogErrorKind.DECODE, e.kind)
        }

        val insecure = GithubReleaseCatalogClient(verifier, File(tmp.root, "c2"), catalogUrl = "http://example.invalid/c.cdkindex", transport = transport)
        try {
            insecure.fetchCatalog(allowStaleCacheOnError = false)
            fail("URL sem HTTPS aceita")
        } catch (e: CdkCatalogException) {
            assertTrue(e.cause is CdkSecurityException)
        }
    }

    @Test
    fun downloadChecksSizeAndSha256AndInstalls() {
        val moduleBytes = buildCdk()
        val (catalog, sig) = catalogFor(moduleBytes)
        val indexBytes = indexBytesFor(catalog, sig)
        val transport = FakeTransport()
        var served = moduleBytes
        transport.handler = { req ->
            when (req.url) {
                catalogUrl -> ok(indexBytes)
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
        val indexBytes = indexBytesFor(catalogBytes, sigBytes)
        val releaseMeta = """
            {
              "assets": [
                {"name": "fixture-module-1.0.0.cdk", "url": "https://api.github.com/repos/rorati/celldroidkit-modules/releases/assets/3"}
              ]
            }
        """.trimIndent().toByteArray()

        val transport = FakeTransport()
        transport.handler = { req ->
            when (req.url) {
                GithubReleaseCatalogClient.DEFAULT_CATALOG_URL -> ok(indexBytes)
                "https://api.github.com/repos/rorati/celldroidkit-modules/releases/latest" -> ok(releaseMeta)
                "https://api.github.com/repos/rorati/celldroidkit-modules/releases/assets/3" -> ok(moduleBytes)
                else -> CdkHttpResponse(404)
            }
        }
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = File(tmp.root, "private_cache"),
            transport = transport,
        )
        val fetched = client.fetchCatalog(bearerToken = "priv-token")
        assertFalse(fetched.fromCache)
        assertEquals(1, transport.requests.size)
        assertEquals("Bearer priv-token", transport.requests.single().headers["Authorization"])
        val entry = fetched.document.modules.single()
        val out = File(tmp.root, "private_dl/fixture.cdk")
        client.downloadModule(entry, bearerToken = "priv-token", targetFile = out)
        assertArrayEquals(moduleBytes, out.readBytes())
        assertEquals(
            "https://raw.githubusercontent.com/rorati/celldroidkit-modules/catalog/catalog.cdkindex",
            GithubReleaseCatalogClient.DEFAULT_CATALOG_URL,
        )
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

        // Corrupted/missing manifest.sig without any cryptographically verifiable version on disk must be
        // refused even when allowRepairCorruptInstall = true until explicit uninstall/cleanup.
        val installer = newInstaller()
        val cdkFile = writeCdk(moduleBytes)
        val firstInstall = installer.installFromFile(cdkFile)
        val sigFile = File(firstInstall.installDirPath, CdkModuleInstaller.SIGNATURE_FILE)
        assertTrue(sigFile.isFile)
        sigFile.writeBytes(ByteArray(10) { 0x7F })
        for (repairFlag in listOf(false, true)) {
            try {
                installer.installFromFile(cdkFile, allowRepairCorruptInstall = repairFlag)
                fail("manifest.sig corrompido sem versão verificável deve ser recusado (allowRepair=$repairFlag)")
            } catch (_: CdkSecurityException) {
            }
        }
        installer.uninstallModuleFiles("fixture-module", emptySet())
        val reinstalledClean = installer.installFromFile(cdkFile)
        val repairedSig = File(reinstalledClean.installDirPath, CdkModuleInstaller.SIGNATURE_FILE)
        assertTrue(repairedSig.isFile && repairedSig.length() == 72L)
    }

    @Test
    fun corruptInstalledStateDistinguishedFromNotInstalledAndBlocksDowngradeUntilExplicitRepair() {
        val installer = newInstaller()
        val v1File = writeCdk(buildCdk(version = "1.0.0", versionCode = 1), "v1.cdk")
        val v2File = writeCdk(buildCdk(version = "2.0.0", versionCode = 2), "v2.cdk")
        val v2Record = installer.installFromFile(v2File)
        val moduleDir = File(modulesRoot, "fixture-module")
        val currentFile = File(moduleDir, CdkModuleInstaller.CURRENT_FILE)

        // 1. current.json corrompido (com manifest.json + manifest.sig da v2 intactos no disco):
        // recusa v1 e v2 por padrão; com allowRepairCorruptInstall = true recusa downgrade v1, mas repara v2!
        currentFile.writeText("{corrompido")
        assertNull(installer.readCurrentRecord("fixture-module"))
        for (candidate in listOf(v1File, v2File)) {
            try {
                installer.installFromFile(candidate)
                fail("current.json corrompido deveria recusar substituição sem reparo explícito")
            } catch (_: CdkSecurityException) {
            }
        }
        try {
            installer.installFromFile(v1File, allowRepairCorruptInstall = true)
            fail("Mesmo em modo de reparo não pode fazer downgrade abaixo de versão verificada no disco")
        } catch (_: CdkSecurityException) {
        }
        installer.installFromFile(v2File, allowRepairCorruptInstall = true)
        assertEquals(2, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)

        // 2. current.json apagado deixando diretório de versão verificável não coletado no disco.
        installer.cleanupPendingGc()
        currentFile.delete()
        try {
            installer.installFromFile(v1File)
            fail("Ausência de current.json com versão instalada presente deveria bloquear downgrade")
        } catch (_: CdkSecurityException) {
        }
        try {
            installer.installFromFile(v1File, allowRepairCorruptInstall = true)
            fail("Ausência de current.json com v2 verificável presente deve bloquear v1 mesmo com reparo")
        } catch (_: CdkSecurityException) {
        }
        val repairedAfterMissingPointer = installer.installFromFile(v2File, allowRepairCorruptInstall = true)
        assertEquals(2, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)
        installer.cleanupPendingGc()

        // 3. Adulteração de versionCode em manifest.json instalado (assinatura inválida -> zero versão verificável):
        // bloqueia tanto v1 quanto v2 mesmo com allowRepairCorruptInstall = true até desinstalação explícita.
        val installedManifestFile = File(repairedAfterMissingPointer.installDirPath, CdkModuleInstaller.MANIFEST_FILE)
        installedManifestFile.writeText(
            installedManifestFile.readText().replace("\"versionCode\":2", "\"versionCode\":1"),
        )
        assertNull("readCurrentRecord deve rejeitar manifesto adulterado", installer.readCurrentRecord("fixture-module"))
        for (repairFlag in listOf(false, true)) {
            for (candidate in listOf(v1File, v2File)) {
                try {
                    installer.installFromFile(candidate, allowRepairCorruptInstall = repairFlag)
                    fail("Manifesto sem assinatura válida deve bloquear substituição (allowRepair=$repairFlag)")
                } catch (_: CdkSecurityException) {
                }
            }
        }
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        try {
            registry.loadModule("fixture-module")
            fail("loadModule deveria lançar CdkSecurityException para instalação adulterada")
        } catch (_: CdkSecurityException) {
        }
        try {
            registry.installFromFile(v1File, allowRepairCorruptInstall = true)
            fail("Downgrade v1 sobre manifesto adulterado deve ser recusado mesmo com allowRepairCorruptInstall = true")
        } catch (_: CdkSecurityException) {
        }
        registry.uninstallModule("fixture-module")
        registry.installFromFile(v2File)
        assertEquals(2, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)
    }

    @Test
    fun corruptManifestSignatureOnV2RejectsV1EvenWithAllowRepairCorruptInstall() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val v1Bytes = buildCdk(version = "1.0.0", versionCode = 1)
        val v1File = writeCdk(v1Bytes, "a01-v1.cdk")
        val v2File = writeCdk(buildCdk(version = "2.0.0", versionCode = 2), "a01-v2.cdk")

        val v2Record = registry.installFromFile(v2File)
        val v2SigFile = File(v2Record.installDirPath, CdkModuleInstaller.SIGNATURE_FILE)
        v2SigFile.writeBytes(v2SigFile.readBytes().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() })

        for (attempt in listOf<() -> Unit>(
            { installer.install(v1File, allowRepairCorruptInstall = true) },
            { installer.installFromFile(v1File, allowRepairCorruptInstall = true) },
            { installer.installFromStream(ByteArrayInputStream(v1Bytes), "v1.cdk", allowRepairCorruptInstall = true) },
            { registry.install(v1File, allowRepairCorruptInstall = true) },
            { registry.installFromFile(v1File, allowRepairCorruptInstall = true) },
            { registry.installFromStream(ByteArrayInputStream(v1Bytes), "v1.cdk", allowRepairCorruptInstall = true) },
        )) {
            try {
                attempt()
                fail("v1 deve ser rejeitada quando manifest.sig da v2 está corrompida, mesmo com allowRepairCorruptInstall = true")
            } catch (_: CdkSecurityException) {
            }
        }
        assertNull(installer.readCurrentRecord("fixture-module"))

        // Mesmo se sobrar uma pasta v1 válida não coletada ao lado da v2 com assinatura corrompida, v1 continua bloqueada!
        val sneakyV1Dir = File(File(modulesRoot, "fixture-module"), "1-1.0.0").apply { mkdirs() }
        val tmpInstaller = CdkModuleInstaller(
            context = context,
            verifier = verifier,
            modulesRootDir = File(tmp.root, "sneaky_seed"),
            stagingRootDir = stagingRoot,
        )
        val seedV1 = tmpInstaller.installFromFile(v1File)
        File(seedV1.installDirPath).copyRecursively(sneakyV1Dir, overwrite = true)
        try {
            registry.installFromFile(v1File, allowRepairCorruptInstall = true)
            fail("Presença de pasta corrompida não coletada deve impedir prova de teto e bloquear v1")
        } catch (_: CdkSecurityException) {
        }

        // Desinstalação explícita remove o estado corrompido e libera reinstalação limpa.
        registry.uninstallModule("fixture-module")
        val freshV2 = registry.installFromFile(v2File)
        assertEquals(2, freshV2.manifest.versionCode)
    }

    @Test
    fun sameVersionRepairAndReinstallAlwaysAllocateFreshUniqueDirAndUnloadPreviousInstance() {
        val installer = newInstaller()
        val probe = FactoryProbe(javaClass.classLoader!!, fixtureClassNames)
        val registry = newRegistry(installer, probe)
        val v1File = writeCdk(buildCdk(version = "1.0.0", versionCode = 1), "a03-v1.cdk")

        val firstRecord = registry.installFromFile(v1File)
        val firstLoaded = registry.loadModule("fixture-module")
        assertTrue(registry.isLoaded("fixture-module"))
        assertEquals(1, probe.calls)

        System.clearProperty("cdk.fixture.unloaded")
        val secondRecord = registry.installFromFile(v1File, allowRepairCorruptInstall = true)
        assertFalse(
            "Reinstalação/reparo da mesma versão deve sempre criar pasta distinta",
            firstRecord.installDirPath == secondRecord.installDirPath,
        )
        assertTrue(Regex("""^v1-[0-9a-f]{8}$""").matches(File(secondRecord.installDirPath).name))
        assertEquals("true", System.getProperty("cdk.fixture.unloaded"))
        assertFalse("afterInstall deve descarregar a instância anterior", registry.isLoaded("fixture-module"))
        assertTrue("Diretório anterior deve ir para pending_gc pós-commit", installer.pendingGcPaths().contains(firstRecord.installDirPath))

        val secondLoaded = registry.loadModule("fixture-module")
        assertNotSame("Nova carga deve vir do novo diretório único", firstLoaded, secondLoaded)

        // Reimportação local idêntica também usa diretório único distinto e agenda o anterior para GC.
        val thirdRecord = registry.installFromFile(v1File)
        assertFalse(secondRecord.installDirPath == thirdRecord.installDirPath)
        assertTrue(installer.pendingGcPaths().contains(secondRecord.installDirPath))
    }

    @Test
    fun uninstallChecksCurrentPointerDeletionAndRecoversFromPostUninstallGcFailure() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val v1File = writeCdk(buildCdk(version = "1.0.0", versionCode = 1), "m05-v1.cdk")
        val v2File = writeCdk(buildCdk(version = "2.0.0", versionCode = 2), "m05-v2.cdk")

        val installedV2 = registry.installFromFile(v2File)
        registry.disableModule("fixture-module")
        assertTrue(registry.isDisabled("fixture-module"))

        // 1. Falha ao apagar current.json (ex.: current.json substituído por diretório não vazio que impede delete()):
        // desinstalação DEVE falhar com exceção sem limpar estado desativado nem deixar marcador .uninstalling indevido.
        val moduleDir = File(modulesRoot, "fixture-module")
        val currentFile = File(moduleDir, CdkModuleInstaller.CURRENT_FILE)
        val savedPointerBytes = currentFile.readBytes()
        assertTrue(currentFile.delete())
        assertTrue(currentFile.mkdirs())
        File(currentFile, "pin").writeText("keep")

        try {
            registry.uninstallModule("fixture-module")
            fail("Falha ao remover current.json deveria propagar exceção na desinstalação")
        } catch (_: IOException) {
        }
        assertTrue("Ponteiro bloqueado ainda está presente no disco", currentFile.exists())
        assertFalse("Marcador .uninstalling deve ser revertido quando current.json permanece", File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).exists())
        assertTrue("Módulo desativado deve permanecer desativado quando uninstall falha", registry.isDisabled("fixture-module"))

        // Restaura current.json válido.
        assertTrue(currentFile.deleteRecursively())
        currentFile.writeBytes(savedPointerBytes)
        assertEquals(2, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)

        // 2. Falha de GC pós-desinstalação (módulo mapeado + escrita de pending_gc.json bloqueada):
        // marcador .uninstalling distingue resíduo de desinstalação de instalação corrompida,
        // permitindo reinstalação local imediata (inclusive v1!) e coleta em cleanupPendingGc().
        registry.enableModule("fixture-module")
        registry.loadModule("fixture-module")
        val gcBlocker = File(modulesRoot, CdkModuleInstaller.PENDING_GC_FILE).apply {
            mkdirs()
            File(this, "lock").writeText("1")
        }
        try {
            registry.uninstallModule("fixture-module")
            assertFalse(currentFile.exists())
            assertTrue("Diretório antigo ainda existe pois estava mapeado", File(installedV2.installDirPath).isDirectory)
            assertTrue("Marcador .uninstalling deve existir para recuperação", File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).isFile)
            assertEquals(
                "dir=${File(installedV2.installDirPath).name}\n",
                File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).readText(Charsets.UTF_8),
            )
            assertNull("Não deve reportar módulo instalado", installer.readCurrentRecord("fixture-module"))
            assertNull("Não deve confundir resíduo pós-uninstall com instalação corrompida", installer.readVerifiedOrThrowIfCorrupt("fixture-module"))

            // Testa coleta em cleanupPendingGc() assim que o bloqueio de GC desaparece.
        } finally {
            gcBlocker.deleteRecursively()
        }
        val cleaned = installer.cleanupPendingGc()
        assertTrue("cleanupPendingGc deve coletar diretório remanescente marcado por .uninstalling", cleaned >= 1)
        assertFalse(File(installedV2.installDirPath).exists())
        assertFalse(File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).exists())
        assertFalse(moduleDir.exists())

        // E se reinstalar localmente ANTES de cleanupPendingGc rodar (com .uninstalling presente): nunca bloqueia!
        val reinstalledV2 = registry.installFromFile(v2File)
        registry.loadModule("fixture-module")
        val gcBlocker2 = File(modulesRoot, CdkModuleInstaller.PENDING_GC_FILE).apply {
            mkdirs()
            File(this, "lock").writeText("1")
        }
        try {
            registry.uninstallModule("fixture-module")
            assertTrue(File(reinstalledV2.installDirPath).isDirectory)
            val localReinstallV1 = registry.installFromFile(v1File, allowRepairCorruptInstall = false)
            assertEquals(1, localReinstallV1.manifest.versionCode)
        } finally {
            gcBlocker2.deleteRecursively()
        }
        installer.cleanupPendingGc()
        assertFalse(File(reinstalledV2.installDirPath).exists())
        assertEquals(1, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)
    }

    @Test
    fun readModuleStringsUsesPreloadedMemoryCacheWithoutEd25519OrDiskReadsWhileInstallAndLoadVerify() {
        val verifyCalls = AtomicInteger(0)
        val countingVerifier = CdkSignatureVerifier(
            trustStore = trustStore,
            preferNative = {
                verifyCalls.incrementAndGet()
                false
            },
        )
        val installer = CdkModuleInstaller(
            context = context,
            verifier = countingVerifier,
            modulesRootDir = File(tmp.root, "m06/modules"),
            stagingRootDir = File(tmp.root, "m06/staging"),
        )
        val probe = FactoryProbe(javaClass.classLoader!!, fixtureClassNames)
        val registry = CdkModuleRegistry(
            context = context,
            installer = installer,
            verifier = countingVerifier,
            hostClassLoader = javaClass.classLoader!!,
            dexLoaderFactory = probe.factory,
            initialDisabledStateReady = true,
        )

        val cdkFile = writeCdk(buildCdk(version = "1.0.0", versionCode = 1), "m06.cdk")
        val record = registry.installFromFile(cdkFile)
        assertTrue("Instalação deve verificar Ed25519", verifyCalls.get() >= 1)

        // Simula múltiplas recomposições de UI lendo rótulos durante downloads com i18n movido temporariamente:
        // zero leituras de disco e zero chamadas Ed25519!
        val i18nDir = File(record.installDirPath, "i18n")
        val movedI18n = File(record.installDirPath, "i18n_hidden")
        assertTrue(i18nDir.renameTo(movedI18n))
        verifyCalls.set(0)
        try {
            repeat(40) {
                assertEquals("Módulo de teste", registry.readModuleStrings("fixture-module", "pt-BR")["module.name"])
                assertEquals("Fixture", registry.readModuleStrings("fixture-module", "en-US")["module.name"])
                assertEquals("Fixture", registry.readModuleStrings("fixture-module", "en-GB")["module.name"])
                assertEquals("Fixture", registry.readModuleStrings("fixture-module", "fr-FR")["module.name"])
            }
            assertEquals("Nenhuma reverificação Ed25519 pode ocorrer em readModuleStrings", 0, verifyCalls.get())
        } finally {
            assertTrue(movedI18n.renameTo(i18nDir))
        }

        // Boot frio com refreshInstalled() popula o cache fora da main thread e mantém zero verificações nas leituras seguintes.
        val coldRegistry = CdkModuleRegistry(
            context = context,
            installer = installer,
            verifier = countingVerifier,
            hostClassLoader = javaClass.classLoader!!,
            dexLoaderFactory = probe.factory,
            initialDisabledStateReady = true,
        )
        verifyCalls.set(0)
        coldRegistry.refreshInstalled()
        assertEquals("refreshInstalled deve validar Ed25519 uma única vez por módulo", 1, verifyCalls.get())
        verifyCalls.set(0)
        repeat(20) {
            assertEquals("Módulo de teste", coldRegistry.readModuleStrings("fixture-module", "pt-BR")["module.name"])
            assertEquals("fallback", coldRegistry.readModuleStrings("fixture-module", "pt-BR")["only.en"])
        }
        assertEquals(0, verifyCalls.get())

        // enableModule e loadModule continuam exigindo verificação criptográfica Ed25519 completa!
        coldRegistry.disableModule("fixture-module")
        verifyCalls.set(0)
        coldRegistry.enableModule("fixture-module")
        assertTrue("enableModule deve revalidar Ed25519", verifyCalls.get() >= 1)

        verifyCalls.set(0)
        assertEquals("fixture-module", coldRegistry.loadModule("fixture-module").id)
        assertTrue("loadModule deve revalidar Ed25519", verifyCalls.get() >= 1)
    }

    @Test
    fun expectedIdentityAndVersionCodeVerifiedBeforeDiskWriteInInstallerAndCatalogDownload() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val v1Bytes = buildCdk(id = "fixture-module", version = "1.0.0", versionCode = 1)
        val v1File = writeCdk(v1Bytes, "expected-check.cdk")

        for (attempt in listOf<() -> Unit>(
            { installer.install(v1File, expectedModuleId = "other-module", expectedVersionCode = 1) },
            { installer.install(v1File, expectedModuleId = "fixture-module", expectedVersionCode = 2) },
            { registry.installFromFile(v1File, expectedModuleId = "other-module", expectedVersionCode = 1) },
            { registry.installFromStream(ByteArrayInputStream(v1Bytes), "m.cdk", expectedModuleId = "fixture-module", expectedVersionCode = 5) },
        )) {
            try {
                attempt()
                fail("Divergência de expectedModuleId/expectedVersionCode deveria falhar antes de gravar no disco")
            } catch (_: CdkSecurityException) {
            }
        }
        assertFalse("Nenhum diretório de módulo deveria ter sido criado", File(modulesRoot, "fixture-module").exists())

        val okRecord = registry.installFromFile(v1File, expectedModuleId = "fixture-module", expectedVersionCode = 1)
        assertEquals(1, okRecord.manifest.versionCode)

        // Download de catálogo onde SHA-256 e tamanho batem com um .cdk válido de OUTRO id ou versionCode: recusado antes de criar targetFile.
        val transport = FakeTransport()
        transport.handler = { req -> if (req.url == moduleUrl) ok(v1Bytes) else CdkHttpResponse(404) }
        val client = newClient(transport)
        val mismatchedIdEntry = CdkCatalogEntry(
            id = "different-module",
            version = "1.0.0",
            versionCode = 1,
            minApiVersion = 1,
            maxApiVersion = 1,
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            downloadUrl = moduleUrl,
            sha256 = sha256Hex(v1Bytes),
            sizeBytes = v1Bytes.size.toLong(),
        )
        val targetA = File(tmp.root, "m6_dl/mismatch-id.cdk")
        try {
            client.downloadModule(mismatchedIdEntry, targetFile = targetA)
            fail("downloadModule deveria recusar .cdk com id divergente da entrada do catálogo")
        } catch (_: CdkSecurityException) {
        }
        assertFalse(targetA.exists())
        assertFalse(File(targetA.parentFile, "${targetA.name}.part").exists())

        val mismatchedVersionEntry = mismatchedIdEntry.copy(id = "fixture-module", versionCode = 9)
        val targetB = File(tmp.root, "m6_dl/mismatch-version.cdk")
        try {
            client.downloadModule(mismatchedVersionEntry, targetFile = targetB)
            fail("downloadModule deveria recusar .cdk com versionCode divergente da entrada do catálogo")
        } catch (_: CdkSecurityException) {
        }
        assertFalse(targetB.exists())
    }

    @Test
    fun postCommitPendingGcWriteFailureNeverThrowsOrDesyncsRegistryAndRecoversOnCleanup() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val v1 = registry.installFromFile(writeCdk(buildCdk(version = "1.0.0", versionCode = 1), "gc-v1.cdk"))
        registry.loadModule("fixture-module")
        assertTrue(registry.isLoaded("fixture-module"))

        // Bloqueia gravação de pending_gc.json após a troca atômica de current.json.
        val gcTmpBlocker = File(modulesRoot, CdkModuleInstaller.PENDING_GC_FILE).apply { mkdirs() }
        File(gcTmpBlocker, "blocker").writeText("1")

        val v2 = registry.installFromFile(writeCdk(buildCdk(version = "2.0.0", versionCode = 2), "gc-v2.cdk"))
        assertEquals(2, v2.manifest.versionCode)
        assertEquals(2, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)
        assertEquals(2, registry.installedModules.value.single().manifest.versionCode)
        assertFalse("Versão antiga carregada deve ter sido descarregada no afterInstall", registry.isLoaded("fixture-module"))
        assertEquals("fixture-module", registry.loadModule("fixture-module").id)

        // Na próxima inicialização, quando o bloqueio some, cleanupPendingGc recupera e remove o diretório antigo órfão.
        gcTmpBlocker.deleteRecursively()
        val removed = installer.cleanupPendingGc()
        assertTrue(removed >= 1)
        assertFalse("Diretório da v1 substituída deve ser coletado no próximo boot", File(v1.installDirPath).exists())
        assertTrue(File(v2.installDirPath).isDirectory)
    }

    @Test
    fun concurrentUninstallSerializesEntireTransitionAgainstLoadInstallDisableAndEnable() {
        val installer = newInstaller()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        LatchUnloadModule.enteredUnload = entered
        LatchUnloadModule.releaseUnload = release

        val registry = CdkModuleRegistry(
            context = context,
            installer = installer,
            verifier = verifier,
            hostClassLoader = javaClass.classLoader!!,
            dexLoaderFactory = { _, _ -> javaClass.classLoader!! },
            initialDisabledStateReady = true,
        )

        val v1File = writeCdk(
            buildCdk(id = "latch-module", version = "1.0.0", versionCode = 1, entryClass = LatchUnloadModule::class.java.name),
            "latch-v1.cdk",
        )
        registry.installFromFile(v1File)
        registry.loadModule("latch-module")
        assertTrue(registry.isLoaded("latch-module"))

        val pool = Executors.newFixedThreadPool(4)
        try {
            val uninstallFuture = pool.submit(Callable { registry.uninstallModule("latch-module") })
            assertTrue("uninstallModule deve entrar em onUnload sob lock", entered.await(5, TimeUnit.SECONDS))

            val contendersStarted = CountDownLatch(3)
            val loadFuture = pool.submit(Callable {
                contendersStarted.countDown()
                runCatching { registry.loadModule("latch-module") }
            })
            val disableFuture = pool.submit(Callable {
                contendersStarted.countDown()
                runCatching { registry.disableModule("latch-module") }
            })
            val enableFuture = pool.submit(Callable {
                contendersStarted.countDown()
                runCatching { registry.enableModule("latch-module") }
            })
            assertTrue(contendersStarted.await(5, TimeUnit.SECONDS))
            Thread.sleep(40)
            assertFalse("loadModule não pode concluir enquanto uninstall segura o lock", loadFuture.isDone)

            release.countDown()
            uninstallFuture.get(5, TimeUnit.SECONDS)
            val loadOutcome = loadFuture.get(5, TimeUnit.SECONDS)
            disableFuture.get(5, TimeUnit.SECONDS)
            val enableOutcome = enableFuture.get(5, TimeUnit.SECONDS)

            assertTrue(loadOutcome.isFailure)
            assertTrue(enableOutcome.isFailure)
            assertFalse("Módulo nunca pode reaparecer carregado após uninstall", registry.isLoaded("latch-module"))
            assertNull(installer.readCurrentRecord("latch-module"))
            assertTrue(registry.installedModules.value.isEmpty())
        } finally {
            LatchUnloadModule.enteredUnload = null
            LatchUnloadModule.releaseUnload = null
            pool.shutdownNow()
        }
    }

    @Test
    fun corruptModulesFlowExposesRepairableAndUnverifiableCorruptInstallsAndUninstallCleansUp() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))

        val repairableV1 = writeCdk(
            buildCdk(
                id = "mod-repairable",
                version = "1.0.0",
                versionCode = 1,
                entryClass = RepairableFixtureModule::class.java.name,
            ),
            "rep-v1.cdk",
        )
        val repairableV2 = writeCdk(
            buildCdk(
                id = "mod-repairable",
                version = "2.0.0",
                versionCode = 2,
                entryClass = RepairableFixtureModule::class.java.name,
            ),
            "rep-v2.cdk",
        )
        val unverifiableV1 = writeCdk(
            buildCdk(
                id = "mod-unverifiable",
                version = "1.0.0",
                versionCode = 1,
                entryClass = UnverifiableFixtureModule::class.java.name,
            ),
            "unv-v1.cdk",
        )
        val unverifiableV2 = writeCdk(
            buildCdk(
                id = "mod-unverifiable",
                version = "2.0.0",
                versionCode = 2,
                entryClass = UnverifiableFixtureModule::class.java.name,
            ),
            "unv-v2.cdk",
        )

        registry.installFromFile(repairableV2)
        val unvRec = registry.installFromFile(unverifiableV2)
        assertTrue(registry.corruptModules.value.isEmpty())
        assertEquals(listOf("mod-repairable", "mod-unverifiable"), registry.installedModules.value.map { it.manifest.id })

        // 1. Corrompe current.json de mod-repairable mantendo manifest.json + manifest.sig da v2 íntegros.
        val repairableDir = File(modulesRoot, "mod-repairable")
        File(repairableDir, CdkModuleInstaller.CURRENT_FILE).writeText("{corrupt")
        // 2. Adultera manifest.sig de mod-unverifiable (sem teto criptograficamente verificável).
        val unvSigFile = File(unvRec.installDirPath, CdkModuleInstaller.SIGNATURE_FILE)
        unvSigFile.writeBytes(unvSigFile.readBytes().also { it[0] = (it[0].toInt() xor 0xFF).toByte() })

        assertEquals(2, installer.highestVerifiedVersionCodeInDir(repairableDir, "mod-repairable"))
        assertNull(installer.highestVerifiedVersionCodeInDir(File(modulesRoot, "mod-unverifiable"), "mod-unverifiable"))

        registry.refreshInstalled()
        assertTrue(registry.installedModules.value.isEmpty())
        assertEquals(
            listOf(
                CorruptModuleInstall("mod-repairable", highestVerifiedVersionCode = 2),
                CorruptModuleInstall("mod-unverifiable", highestVerifiedVersionCode = null),
            ),
            registry.corruptModules.value,
        )

        // Downgrade de mod-repairable para v1 permanece bloqueado mesmo com allowRepairCorruptInstall = true.
        for (repairFlag in listOf(false, true)) {
            try {
                registry.installFromFile(repairableV1, allowRepairCorruptInstall = repairFlag)
                fail("Downgrade para v1 deveria ser bloqueado (allowRepair=$repairFlag)")
            } catch (_: CdkSecurityException) {
            }
        }
        // Reparo da mesma versão v2 funciona e remove mod-repairable de corruptModules.
        registry.installFromFile(repairableV2, allowRepairCorruptInstall = true)
        assertEquals(listOf("mod-repairable"), registry.installedModules.value.map { it.manifest.id })
        assertEquals(
            listOf(CorruptModuleInstall("mod-unverifiable", highestVerifiedVersionCode = null)),
            registry.corruptModules.value,
        )

        // Sem teto verificável em mod-unverifiable, mesmo allowRepairCorruptInstall = true bloqueia v1 e v2.
        for (candidate in listOf(unverifiableV1, unverifiableV2)) {
            try {
                registry.installFromFile(candidate, allowRepairCorruptInstall = true)
                fail("Reparo sem teto verificável deveria ser bloqueado")
            } catch (_: CdkSecurityException) {
            }
        }

        // uninstall() limpa a instalação corrompida, apaga .uninstalling e atualiza ambos os StateFlows.
        assertTrue(registry.uninstall("mod-unverifiable"))
        assertFalse(File(modulesRoot, "mod-unverifiable").exists())
        assertFalse(File(modulesRoot, "mod-unverifiable/${CdkModuleInstaller.UNINSTALL_MARKER_FILE}").exists())
        assertTrue(registry.corruptModules.value.isEmpty())
        assertEquals(listOf("mod-repairable"), registry.installedModules.value.map { it.manifest.id })
        assertFalse("Desinstalação repetida em módulo ausente deve retornar false", registry.uninstall("mod-unverifiable"))
    }

    @Test
    fun crashBetweenCommitAndUninstallMarkerDeletionClassifiesLostPointerAsCorruptNeverDeletingUnlistedDir() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val v1File = writeCdk(buildCdk(version = "1.0.0", versionCode = 1), "r3m2-v1.cdk")
        val v2File = writeCdk(buildCdk(version = "2.0.0", versionCode = 2), "r3m2-v2.cdk")

        val v1Rec = registry.installFromFile(v1File)
        val v1DirName = File(v1Rec.installDirPath).name
        registry.loadModule("fixture-module")

        val moduleDir = File(modulesRoot, "fixture-module")
        val markerFile = File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE)
        val currentFile = File(moduleDir, CdkModuleInstaller.CURRENT_FILE)

        // Desinstala v1 enquanto mapeada em memória -> grava dir=<v1DirName> em .uninstalling via move atômico.
        assertTrue(registry.uninstall("fixture-module"))
        assertTrue(markerFile.isFile)
        val staleMarkerBytes = markerFile.readBytes()
        assertEquals("dir=$v1DirName\n", staleMarkerBytes.toString(Charsets.UTF_8))
        assertTrue(registry.installedModules.value.isEmpty())
        assertTrue("Estado Uninstalling legítimo não deve aparecer em corruptModules", registry.corruptModules.value.isEmpty())

        // Instala v2 -> install() limpa .uninstalling após commit.
        val v2Rec = registry.installFromFile(v2File)
        val v2Dir = File(v2Rec.installDirPath)
        assertFalse(markerFile.exists())

        // Cenário A: simula crash entre o commit de current.json da v2 e a remoção de .uninstalling,
        // mantendo current.json válido -> cleanupPendingGc() remove .uninstalling obsoleto pois v2 não está listado.
        markerFile.writeBytes(staleMarkerBytes)
        assertTrue(markerFile.isFile)
        installer.cleanupPendingGc()
        assertFalse("cleanupPendingGc deve remover .uninstalling obsoleto quando current.json aponta para dir não listado", markerFile.exists())
        assertTrue(v2Dir.isDirectory)
        assertEquals(2, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)

        // Cenário B: simula crash entre commit da v2 e remoção de .uninstalling, SEGUIDO de perda posterior de current.json!
        markerFile.writeBytes(staleMarkerBytes)
        assertTrue(currentFile.delete())
        assertFalse(currentFile.exists())

        // Como v2Dir NÃO está listado em .uninstalling, DEVE classificar como Corrupt e NUNCA apagar silenciosamente!
        registry.refreshInstalled()
        assertTrue(registry.installedModules.value.isEmpty())
        assertEquals(
            listOf(CorruptModuleInstall("fixture-module", highestVerifiedVersionCode = 2)),
            registry.corruptModules.value,
        )

        installer.cleanupPendingGc()
        assertTrue("Diretório v2 não listado em .uninstalling NUNCA pode ser apagado em cleanupPendingGc", v2Dir.isDirectory)
        assertEquals(
            listOf(CorruptModuleInstall("fixture-module", highestVerifiedVersionCode = 2)),
            installer.listCorruptInstalls(),
        )

        // Bloqueio anti-downgrade permanece 100% intacto.
        for (repairFlag in listOf(false, true)) {
            try {
                registry.installFromFile(v1File, allowRepairCorruptInstall = repairFlag)
                fail("Downgrade para v1 após perda de current.json com .uninstalling antigo deve falhar (allowRepair=$repairFlag)")
            } catch (_: CdkSecurityException) {
            }
        }

        // Reparo explícito com v2 ou uninstall restaura estado íntegro.
        registry.installFromFile(v2File, allowRepairCorruptInstall = true)
        assertFalse(markerFile.exists())
        assertTrue(registry.corruptModules.value.isEmpty())
        assertEquals(2, registry.installedModules.value.single().manifest.versionCode)
    }

    @Test
    fun asyncBootstrapRunsOffMainThreadGuardsDexLoadAndNeverDeadlocksOnIoError() = runBlocking {
        val appSource = ProjectSources.root
            .resolve("app/src/main/kotlin/dev/celldroid/kit/CellDroidKitApp.kt")
            .readText()
        assertFalse(
            "CellDroidKitApp.onCreate não pode chamar cleanupPendingGc() síncrono na main thread",
            appSource.contains("cleanupPendingGc()"),
        )
        assertTrue(
            "CellDroidKitApp.onCreate deve disparar startBootstrapAsync(container.appScope)",
            appSource.contains("container.cdkModuleRegistry.startBootstrapAsync(container.appScope)"),
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val installer = newInstaller()
            val v1 = installer.installFromFile(writeCdk(buildCdk(version = "1.0.0", versionCode = 1), "boot-v1.cdk"))
            val v2 = installer.installFromFile(writeCdk(buildCdk(version = "2.0.0", versionCode = 2), "boot-v2.cdk"))
            val brokenDir = File(modulesRoot, "corrupt-boot").apply { mkdirs() }
            File(brokenDir, CdkModuleInstaller.CURRENT_FILE).writeText("{broken")
            assertTrue(File(v1.installDirPath).isDirectory)

            val probe = FactoryProbe(javaClass.classLoader!!, fixtureClassNames)
            val registry = newRegistry(installer, probe)
            val job = registry.startBootstrapAsync(scope)
            withTimeout(3_000L) {
                registry.awaitBootstrapReady()
            }
            assertTrue(job.isCompleted)
            assertFalse("Bootstrap assíncrono deve coletar v1 pendente", File(v1.installDirPath).exists())
            assertTrue(File(v2.installDirPath).isDirectory)
            assertEquals(listOf("fixture-module"), registry.installedModules.value.map { it.manifest.id })
            assertEquals(
                listOf(CorruptModuleInstall("corrupt-boot", highestVerifiedVersionCode = null)),
                registry.corruptModules.value,
            )
            assertEquals("Nenhum DEX deve ser aberto no bootstrap", 0, probe.calls)
            assertEquals("fixture-module", registry.loadModule("fixture-module").id)
            assertEquals(1, probe.calls)

            // awaitBootstrapReady() sem startBootstrapAsync prévio dispara bootstrap em IO automaticamente.
            val autoRegistry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
            assertTrue(autoRegistry.installedModules.value.isEmpty())
            withTimeout(3_000L) {
                autoRegistry.awaitBootstrapReady()
            }
            assertEquals(listOf("fixture-module"), autoRegistry.installedModules.value.map { it.manifest.id })
            assertEquals(1, autoRegistry.corruptModules.value.size)

            // Erro não-fatal de I/O (modulesRoot como arquivo regular) nunca causa deadlock em awaitBootstrapReady().
            val badRootFile = File(tmp.root, "not_a_dir_modules").apply { writeText("occupied") }
            val failingInstaller = CdkModuleInstaller(
                context = context,
                verifier = verifier,
                modulesRootDir = badRootFile,
                stagingRootDir = stagingRoot,
            )
            val resilientRegistry = newRegistry(failingInstaller, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
            resilientRegistry.startBootstrapAsync(scope)
            withTimeout(3_000L) {
                resilientRegistry.awaitBootstrapReady()
            }
            assertTrue(resilientRegistry.installedModules.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pendingLocalDisableSurvivesHigherSequenceSyncUntilConfirmedPersisted() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        registry.installFromFile(writeCdk(buildCdk(id = "fixture-module"), "r4a1.cdk"))
        registry.syncDisabledModules(emptySet(), sequence = 1L)
        assertEquals("fixture-module", registry.loadModule("fixture-module").id)
        assertTrue(registry.isLoaded("fixture-module"))

        // R4-A1: markPendingLocalDisable descarrega o módulo e o mantém desativado mesmo se a escrita
        // no DataStore falhar e escritas posteriores não relacionadas (tema/histórico) avançarem sequence.
        System.clearProperty("cdk.fixture.unloaded")
        registry.markPendingLocalDisable("fixture-module")
        assertEquals("true", System.getProperty("cdk.fixture.unloaded"))
        assertFalse(registry.isLoaded("fixture-module"))
        assertTrue(registry.isDisabled("fixture-module"))
        assertEquals(setOf("fixture-module"), registry.disabledModuleIds.value)

        registry.syncDisabledModules(emptySet(), sequence = 10L)
        assertTrue("Escrita posterior com sequence maior nunca pode reativar módulo pendente de desativação", registry.isDisabled("fixture-module"))
        assertEquals(setOf("fixture-module"), registry.disabledModuleIds.value)
        assertNull(registry.findInstalledForExtension(".fixt"))
        try {
            registry.loadModule("fixture-module")
            fail("Módulo com pendingLocalDisable não pode ser carregado após sync vazio")
        } catch (_: IllegalStateException) {
        }

        registry.syncDisabledModules(setOf("mod-other"), sequence = 15L)
        assertEquals(setOf("mod-other", "fixture-module"), registry.disabledModuleIds.value)

        // Também valida markPendingLocalDisable("m") direto conforme contrato exato.
        registry.markPendingLocalDisable("m")
        registry.syncDisabledModules(emptySet(), sequence = 20L)
        assertTrue(registry.isDisabled("m"))
        assertTrue(registry.isDisabled("fixture-module"))

        // Após confirmar persistência sem sequência explícita, mantém bloqueio auxiliar até o coletor observar os IDs.
        registry.confirmPendingLocalDisablePersisted("m")
        registry.confirmPendingLocalDisablePersisted("fixture-module")
        assertTrue(registry.isDisabled("m"))
        assertTrue(registry.isDisabled("fixture-module"))

        registry.syncDisabledModules(emptySet(), sequence = 22L)
        assertTrue(registry.isDisabled("m"))
        assertTrue(registry.isDisabled("fixture-module"))

        registry.syncDisabledModules(setOf("m", "fixture-module"), sequence = 25L)
        assertTrue(registry.isDisabled("m"))
        assertTrue(registry.isDisabled("fixture-module"))

        registry.syncDisabledModules(emptySet(), sequence = 30L)
        assertFalse(registry.isDisabled("m"))
        assertFalse(registry.isDisabled("fixture-module"))
        assertTrue(registry.disabledModuleIds.value.isEmpty())
        assertEquals("fixture-module", registry.loadModule("fixture-module").id)
    }

    @Test
    fun prepareEnableModuleStaticKeepsDisableLockActiveUntilCommitEnableModuleAfterPersist() {
        val installer = newInstaller()
        val probe = FactoryProbe(javaClass.classLoader!!, fixtureClassNames)
        val registry = newRegistry(installer, probe)
        registry.installFromFile(writeCdk(buildCdk(id = "fixture-module"), "r4a2.cdk"))
        registry.syncDisabledModules(setOf("fixture-module"), sequence = 1L)
        registry.markPendingLocalDisable("fixture-module")
        assertTrue(registry.isDisabled("fixture-module"))

        // R4-A2: prepareEnableModuleStatic valida estaticamente e pré-carrega i18n SEM remover o bloqueio!
        probe.calls = 0
        val verifiedRecord = registry.prepareEnableModuleStatic("fixture-module")
        assertEquals("fixture-module", verifiedRecord.manifest.id)
        assertEquals("Módulo de teste", registry.readModuleStrings("fixture-module", "pt-BR")["module.name"])
        assertEquals("Nenhum DEX pode ser aberto em prepareEnableModuleStatic", 0, probe.calls)
        assertTrue("Bloqueio de desativação deve permanecer ativo antes do commit", registry.isDisabled("fixture-module"))
        assertTrue("fixture-module" in registry.disabledModuleIds.value)
        assertNull(registry.findInstalledForExtension(".fixt"))
        try {
            registry.loadModule("fixture-module")
            fail("Módulo não pode ser carregado antes de commitEnableModuleAfterPersist")
        } catch (_: IllegalStateException) {
        }

        // Somente após persistir com sucesso no DataStore o commit libera o módulo.
        registry.commitEnableModuleAfterPersist("fixture-module", verifiedRecord)
        assertFalse(registry.isDisabled("fixture-module"))
        assertFalse("fixture-module" in registry.disabledModuleIds.value)
        assertEquals("fixture-module", registry.findInstalledForExtension(".fixt")?.manifest?.id)
        assertEquals("fixture-module", registry.loadModule("fixture-module").id)
    }

    @Test
    fun removeCorruptEntryExactDeletesOnlyUntrimmedSiblingAndPreservesValidModA() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val modAFile = writeCdk(
            buildCdk(
                id = "mod-a",
                version = "1.0.0",
                versionCode = 1,
                entryClass = ModAFixtureModule::class.java.name,
            ),
            "r4m1-mod-a.cdk",
        )
        val installedModA = registry.installFromFile(modAFile)
        assertEquals("mod-a", registry.loadModule("mod-a").id)

        // Cria entrada corrompida irmã "mod-a " (com espaço à direita).
        val corruptTrailingSpaceDir = File(modulesRoot, "mod-a ").apply { mkdirs() }
        File(corruptTrailingSpaceDir, CdkModuleInstaller.CURRENT_FILE).writeText("{corrupt")
        assertTrue(corruptTrailingSpaceDir.isDirectory)

        registry.refreshInstalled()
        assertEquals(listOf("mod-a"), registry.installedModules.value.map { it.manifest.id })
        assertEquals(
            listOf(CorruptModuleInstall(moduleId = "mod-a ", highestVerifiedVersionCode = null, rawDirName = "mod-a ")),
            registry.corruptModules.value,
        )

        // uninstall() tanto no installer quanto no registry DEVE rejeitar IDs com espaços ou fora de ID_REGEX!
        for (badId in listOf("mod-a ", " mod-a", "", "   ", "MOD-A", "../mod-a")) {
            try {
                installer.uninstall(badId)
                fail("installer.uninstall deveria rejeitar '$badId'")
            } catch (_: CdkSecurityException) {
            }
            try {
                registry.uninstall(badId)
                fail("registry.uninstall deveria rejeitar '$badId'")
            } catch (_: CdkSecurityException) {
            }
        }
        assertTrue("mod-a válido deve permanecer intocado", File(installedModA.installDirPath).isDirectory)
        assertTrue("mod-a  corrompido ainda deve existir antes de removeCorruptEntryExact", corruptTrailingSpaceDir.isDirectory)

        // removeCorruptEntryExact rejeita segmentos inválidos ou travessia de caminho.
        for (unsafeRaw in listOf("", ".", "..", "a/b", "a\\b", "mod\u0000a", CdkModuleInstaller.PENDING_GC_FILE)) {
            try {
                registry.removeCorruptEntryExact(unsafeRaw)
                fail("removeCorruptEntryExact deveria rejeitar '$unsafeRaw'")
            } catch (_: CdkSecurityException) {
            }
        }

        // removeCorruptEntryExact("mod-a ") apaga APENAS "mod-a " e mantém "mod-a" instalado e verificado!
        assertTrue(registry.removeCorruptEntryExact("mod-a "))
        assertFalse(corruptTrailingSpaceDir.exists())
        assertFalse("Segunda chamada na entrada já removida retorna false", registry.removeCorruptEntryExact("mod-a "))
        assertTrue(registry.corruptModules.value.isEmpty())
        assertEquals(listOf("mod-a"), registry.installedModules.value.map { it.manifest.id })
        assertEquals(installedModA.installDirPath, installer.readCurrentRecord("mod-a")?.installDirPath)
        assertEquals("mod-a", registry.loadModule("mod-a").id)
    }

    @Test
    fun positiveLengthCorruptedDexJarClassifiedInCorruptModulesAndRepairedViaRegistry() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val v1File = writeCdk(buildCdk(version = "1.0.0", versionCode = 1), "r4m2-v1.cdk")
        val v2File = writeCdk(buildCdk(version = "2.0.0", versionCode = 2), "r4m2-v2.cdk")

        // 1. Falha de integridade em code.dex.jar (> 0 bytes) detectada em scanInstalled() / refreshInstalled():
        // descarrega se ativo, remove de installedModules e move para corruptModules com highestVerifiedVersionCode = 2.
        val initialV2 = registry.installFromFile(v2File)
        registry.loadModule("fixture-module")
        assertTrue(registry.isLoaded("fixture-module"))
        System.clearProperty("cdk.fixture.unloaded")

        File(initialV2.dexJarPath).apply {
            setWritable(true)
            writeBytes("corrupt-positive-length-dex-jar".toByteArray())
        }
        assertTrue(File(initialV2.dexJarPath).length() > 0L)

        registry.refreshInstalled()
        assertEquals("true", System.getProperty("cdk.fixture.unloaded"))
        assertFalse(registry.isLoaded("fixture-module"))
        assertTrue(registry.installedModules.value.isEmpty())
        assertEquals(
            listOf(CorruptModuleInstall("fixture-module", highestVerifiedVersionCode = 2, rawDirName = "fixture-module")),
            registry.corruptModules.value,
        )

        // Sem allowRepairCorruptInstall = true é bloqueado; downgrade para v1 também é bloqueado!
        try {
            registry.installFromFile(v2File, allowRepairCorruptInstall = false)
            fail("Substituição sem allowRepairCorruptInstall deveria falhar")
        } catch (_: CdkSecurityException) {
        }
        try {
            registry.installFromFile(v1File, allowRepairCorruptInstall = true)
            fail("Downgrade v1 sobre v2 com DEX corrompido deveria ser bloqueado")
        } catch (_: CdkSecurityException) {
        }

        // Reparo explícito da mesma versão v2 via CdkModuleRegistry passa por checkReplacement sem bloquear no DEX antigo!
        val repairedAfterScan = registry.installFromFile(v2File, allowRepairCorruptInstall = true)
        assertEquals(2, repairedAfterScan.manifest.versionCode)
        assertTrue(registry.corruptModules.value.isEmpty())
        assertEquals(listOf("fixture-module"), registry.installedModules.value.map { it.manifest.id })
        assertEquals("fixture-module", registry.loadModule("fixture-module").id)
        assertTrue(registry.isLoaded("fixture-module"))

        // 2. Falha de SHA-256 em code.dex.jar (> 0 bytes, ZIP válido com 1 byte alterado) durante loadModule():
        val tamperedDex = "dex-v2".toByteArray().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        File(repairedAfterScan.dexJarPath).apply {
            setWritable(true)
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("classes.dex"))
                zip.write(tamperedDex)
                zip.closeEntry()
            }
        }
        System.clearProperty("cdk.fixture.unloaded")
        try {
            registry.loadModule("fixture-module")
            fail("loadModule deveria falhar para code.dex.jar com SHA-256 divergente")
        } catch (_: CdkSecurityException) {
        }
        assertEquals("true", System.getProperty("cdk.fixture.unloaded"))
        assertFalse(registry.isLoaded("fixture-module"))
        assertTrue(registry.installedModules.value.isEmpty())
        assertEquals(
            listOf(CorruptModuleInstall("fixture-module", highestVerifiedVersionCode = 2, rawDirName = "fixture-module")),
            registry.corruptModules.value,
        )

        val repairedAfterLoad = registry.installFromFile(v2File, allowRepairCorruptInstall = true)
        assertTrue(registry.corruptModules.value.isEmpty())
        assertEquals(listOf("fixture-module"), registry.installedModules.value.map { it.manifest.id })

        // 3. Falha de SHA-256 em code.dex.jar durante validateInstalledStatic() / prepareEnableModuleStatic():
        registry.markPendingLocalDisable("fixture-module")
        File(repairedAfterLoad.dexJarPath).apply {
            setWritable(true)
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("classes.dex"))
                zip.write(tamperedDex)
                zip.closeEntry()
            }
        }
        try {
            registry.validateInstalledStatic(repairedAfterLoad)
            fail("validateInstalledStatic deveria falhar para code.dex.jar adulterado")
        } catch (_: CdkSecurityException) {
        }
        assertTrue(registry.installedModules.value.isEmpty())
        assertEquals(
            listOf(CorruptModuleInstall("fixture-module", highestVerifiedVersionCode = 2, rawDirName = "fixture-module")),
            registry.corruptModules.value,
        )
        assertTrue(registry.isDisabled("fixture-module"))

        // Reparo da mesma versão v2 enquanto desativado restaura o módulo sem ativá-lo indevidamente.
        val repairedWhileDisabled = registry.installFromFile(v2File, allowRepairCorruptInstall = true)
        assertEquals(2, repairedWhileDisabled.manifest.versionCode)
        assertTrue(registry.corruptModules.value.isEmpty())
        assertEquals(listOf("fixture-module"), registry.installedModules.value.map { it.manifest.id })
        assertTrue(registry.isDisabled("fixture-module"))
    }

    @Test
    fun uninstallAbortsPreservingCurrentPointerAndZeroPendingGcWhenUninstallingMarkerWriteFails() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val installed = registry.installFromFile(writeCdk(buildCdk(version = "1.0.0", versionCode = 1), "r4m3.cdk"))
        registry.loadModule("fixture-module")
        assertTrue(registry.isLoaded("fixture-module"))

        val moduleDir = File(modulesRoot, "fixture-module")
        val currentFile = File(moduleDir, CdkModuleInstaller.CURRENT_FILE)
        val originalPointerBytes = currentFile.readBytes()

        // Simula falha de gravação de .uninstalling via diretório não vazio em .uninstalling (registry e installer).
        val markerRegistryBlocker = File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).apply {
            mkdirs()
            File(this, "lock").writeText("1")
        }
        try {
            try {
                registry.uninstall("fixture-module")
                fail("Desinstalação deveria abortar quando a gravação de .uninstalling falha")
            } catch (_: IOException) {
            }
            assertTrue("current.json deve permanecer intacto", currentFile.isFile)
            assertArrayEquals(originalPointerBytes, currentFile.readBytes())
            assertTrue("Zero entradas incoletáveis em pending_gc.json", installer.pendingGcPaths().isEmpty())
            assertFalse(File(modulesRoot, CdkModuleInstaller.PENDING_GC_FILE).exists())
        } finally {
            markerRegistryBlocker.deleteRecursively()
        }

        val markerDirBlocker = File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).apply {
            mkdirs()
            File(this, "lock").writeText("1")
        }
        try {
            try {
                installer.uninstall("fixture-module")
                fail("installer.uninstall deveria abortar quando move atômico de .uninstalling falha")
            } catch (_: IOException) {
            }
            assertTrue(currentFile.isFile)
            assertArrayEquals(originalPointerBytes, currentFile.readBytes())
            assertTrue(installer.pendingGcPaths().isEmpty())
            assertFalse(File(moduleDir, "${CdkModuleInstaller.UNINSTALL_MARKER_FILE}.tmp").exists())
        } finally {
            markerDirBlocker.deleteRecursively()
        }

        // Módulo permanece 100% descobrível, íntegro e sem ser classificado como corrompido no próximo boot!
        assertEquals(installed.installDirPath, installer.readCurrentRecord("fixture-module")?.installDirPath)
        val nextBootInstaller = newInstaller()
        nextBootInstaller.cleanupPendingGc()
        val nextBootRegistry = newRegistry(nextBootInstaller, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        nextBootRegistry.refreshInstalled()
        assertTrue(nextBootRegistry.corruptModules.value.isEmpty())
        assertEquals(listOf("fixture-module"), nextBootRegistry.installedModules.value.map { it.manifest.id })
        assertEquals("fixture-module", nextBootRegistry.loadModule("fixture-module").id)
    }

    @Test
    fun bootDisabledModuleRemainsBlockedAcrossIntermediateSyncAndCancellationUntilCommitEnable() {
        val installer = newInstaller()
        installer.installFromFile(writeCdk(buildCdk(id = "fixture-module"), "r5a1.cdk"))

        // Fluxo 1: módulo desativado desde o boot (apenas em persistedDisabledIds, sem markPendingLocalDisable manual).
        val probe1 = FactoryProbe(javaClass.classLoader!!, fixtureClassNames)
        val registry1 = newRegistry(installer, probe1, initialDisabledStateReady = false)
        registry1.refreshInstalled()
        registry1.syncDisabledModules(setOf("fixture-module"), sequence = 1L)
        assertTrue(registry1.isDisabled("fixture-module"))
        assertNull(registry1.findInstalledForExtension(".fixt"))

        val verifiedRecord = registry1.prepareEnableModuleStatic("fixture-module")
        assertEquals(0, probe1.calls)
        assertTrue(registry1.isDisabled("fixture-module"))
        assertTrue("fixture-module" in registry1.disabledModuleIds.value)
        assertNull(registry1.findInstalledForExtension(".fixt"))

        // Snapshot do DataStore sem o ID chega entre prepareEnableModuleStatic e commitEnableModuleAfterPersist.
        registry1.syncDisabledModules(emptySet(), sequence = 2L)
        assertTrue("Módulo desativado desde o boot deve continuar bloqueado antes do commit", registry1.isDisabled("fixture-module"))
        assertTrue("Filtro do Hub deve continuar vendo o módulo desativado antes do commit", "fixture-module" in registry1.disabledModuleIds.value)
        assertNull(registry1.findInstalledForExtension(".fixt"))
        try {
            registry1.loadModule("fixture-module")
            fail("loadModule deve permanecer bloqueado antes de commitEnableModuleAfterPersist")
        } catch (_: IllegalStateException) {
        }

        // Desbloqueia somente em commitEnableModuleAfterPersist (avançando sequência confirmada).
        registry1.commitEnableModuleAfterPersist("fixture-module", verifiedRecord, confirmedSequence = 2L)
        assertFalse(registry1.isDisabled("fixture-module"))
        assertTrue(registry1.disabledModuleIds.value.isEmpty())
        assertEquals("fixture-module", registry1.findInstalledForExtension(".fixt")?.manifest?.id)
        assertEquals("fixture-module", registry1.loadModule("fixture-module").id)

        // Snapshot obsoleto anterior à sequência confirmada de ativação é descartado.
        registry1.syncDisabledModules(setOf("fixture-module"), sequence = 1L)
        assertFalse(registry1.isDisabled("fixture-module"))

        // Fluxo 2: cancelamento entre prepareEnableModuleStatic (+ sync vazio do coletor) e commitEnableModuleAfterPersist,
        // sem chamar markPendingLocalDisable manualmente.
        val probe2 = FactoryProbe(javaClass.classLoader!!, fixtureClassNames)
        val registry2 = newRegistry(installer, probe2, initialDisabledStateReady = false)
        registry2.refreshInstalled()
        registry2.syncDisabledModules(setOf("fixture-module"), sequence = 10L)

        registry2.prepareEnableModuleStatic("fixture-module")
        registry2.syncDisabledModules(emptySet(), sequence = 11L)
        // Simula cancelamento antes de commitEnableModuleAfterPersist: nunca libera o módulo!
        assertTrue(registry2.isDisabled("fixture-module"))
        assertTrue("fixture-module" in registry2.disabledModuleIds.value)
        assertNull(registry2.findInstalledForExtension(".fixt"))
        try {
            registry2.loadModule("fixture-module")
            fail("Cancelamento antes do commit nunca pode liberar loadModule")
        } catch (_: IllegalStateException) {
        }
    }

    @Test
    fun corruptDirWithInternalSymlinkToValidSiblingPreservesSiblingAcrossRemoveAndCleanupGc() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val modAFile = writeCdk(
            buildCdk(
                id = "mod-a",
                version = "1.0.0",
                versionCode = 1,
                entryClass = ModAFixtureModule::class.java.name,
            ),
            "r5a2-mod-a.cdk",
        )
        val installedModA = registry.installFromFile(modAFile)
        val modADir = File(modulesRoot, "mod-a")

        fun snapshotRealFiles(root: File): Map<String, ByteArray> {
            val out = sortedMapOf<String, ByteArray>()
            fun walkReal(current: File, prefix: String) {
                val entries = current.listFiles()?.sortedBy { it.name }.orEmpty()
                for (entry in entries) {
                    val rel = if (prefix.isEmpty()) entry.name else "$prefix/${entry.name}"
                    assertFalse("Nenhum symlink residual esperado em mod-a: $rel", Files.isSymbolicLink(entry.toPath()))
                    if (entry.isDirectory) {
                        walkReal(entry, rel)
                    } else {
                        out[rel] = entry.readBytes()
                    }
                }
            }
            walkReal(root, "")
            return out
        }

        val expectedModAFiles = snapshotRealFiles(modADir)
        assertTrue(expectedModAFiles.keys.contains(CdkModuleInstaller.CURRENT_FILE))
        assertEquals(6, expectedModAFiles.size)

        fun assertModAIntact() {
            assertTrue(modADir.isDirectory)
            val actual = snapshotRealFiles(modADir)
            assertEquals(expectedModAFiles.keys, actual.keys)
            for ((rel, bytes) in expectedModAFiles) {
                assertArrayEquals("Arquivo de mod-a alterado ou corrompido: $rel", bytes, actual[rel])
            }
            assertFalse("code.dex.jar de mod-a deve continuar somente leitura", File(installedModA.dexJarPath).canWrite())
            assertEquals("mod-a", registry.loadModule("mod-a").id)
        }

        // 1a. removeCorruptEntryExact em diretório corrompido não-normalizado ("mod-a ") com symlinks internos para mod-a.
        val corruptUntrimmed = File(modulesRoot, "mod-a ").apply { mkdirs() }
        File(corruptUntrimmed, CdkModuleInstaller.CURRENT_FILE).writeText("{corrupt")
        val nestedUntrimmed = File(corruptUntrimmed, "nested").apply { mkdirs() }
        File(nestedUntrimmed, "readonly.bin").apply {
            writeText("x")
            setReadOnly()
        }
        Files.createSymbolicLink(File(nestedUntrimmed, "link-mod-a-dir").toPath(), modADir.toPath())
        Files.createSymbolicLink(File(nestedUntrimmed, "link-mod-a-ver").toPath(), File(installedModA.installDirPath).toPath())
        Files.createSymbolicLink(File(nestedUntrimmed, "link-mod-a-dex").toPath(), File(installedModA.dexJarPath).toPath())

        assertTrue(registry.removeCorruptEntryExact("mod-a "))
        assertFalse(Files.exists(corruptUntrimmed.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertModAIntact()

        // 1b. removeCorruptEntryExact em diretório corrompido com id normalizado ("mod-corrupt") contendo symlinks internos.
        val corruptNormalized = File(modulesRoot, "mod-corrupt").apply { mkdirs() }
        File(corruptNormalized, CdkModuleInstaller.CURRENT_FILE).writeText("{corrupt")
        val corruptVer = File(corruptNormalized, "v1-bad").apply { mkdirs() }
        Files.createSymbolicLink(File(corruptNormalized, "direct-link").toPath(), modADir.toPath())
        Files.createSymbolicLink(File(corruptVer, "ver-link").toPath(), File(installedModA.installDirPath).toPath())

        assertTrue(registry.removeCorruptEntryExact("mod-corrupt"))
        assertFalse(Files.exists(corruptNormalized.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertModAIntact()

        // 2. cleanupPendingGc em diretório pendente / .uninstalling / .tmp-* contendo symlinks internos para mod-a.
        val gcModuleDir = File(modulesRoot, "mod-gc-corrupt").apply { mkdirs() }
        val gcVerDir = File(gcModuleDir, "v1-dead").apply { mkdirs() }
        File(gcVerDir, "payload.bin").apply {
            writeText("stale")
            setReadOnly()
        }
        Files.createSymbolicLink(File(gcVerDir, "sym-sibling-root").toPath(), modADir.toPath())
        Files.createSymbolicLink(File(gcVerDir, "sym-sibling-ver").toPath(), File(installedModA.installDirPath).toPath())
        File(gcModuleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).writeText("dir=v1-dead\n")
        installer.scheduleGc(gcVerDir.absolutePath)

        val interruptedTmp = File(modADir, ".tmp-interrupted").apply { mkdirs() }
        Files.createSymbolicLink(File(interruptedTmp, "sym-active-ver").toPath(), File(installedModA.installDirPath).toPath())

        val cleaned = installer.cleanupPendingGc()
        assertTrue(cleaned >= 2)
        assertFalse(Files.exists(gcVerDir.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(gcModuleDir.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(interruptedTmp.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertModAIntact()
    }

    @Test
    fun confirmedDisableNeverMomentarilyReEnablesOnStaleSnapshotInSequenceAndNullOverloads() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        registry.installFromFile(writeCdk(buildCdk(id = "fixture-module"), "r5a3.cdk"))
        registry.syncDisabledModules(emptySet(), sequence = 1L)
        assertEquals("fixture-module", registry.loadModule("fixture-module").id)

        // 1. Overload com confirmedSequence explícita: rejeita qualquer snapshot obsoleto seq1 < seq2.
        registry.markPendingLocalDisable("fixture-module")
        registry.confirmPendingLocalDisablePersisted("fixture-module", confirmedSequence = 5L)
        assertTrue(registry.isDisabled("fixture-module"))

        for (staleSeq in listOf(1L, 4L)) {
            registry.syncDisabledModules(emptySet(), sequence = staleSeq)
            assertTrue("Snapshot obsoleto seq=$staleSeq nunca pode reativar módulo desativado em seq=5", registry.isDisabled("fixture-module"))
            assertTrue("fixture-module" in registry.disabledModuleIds.value)
            assertNull(registry.findInstalledForExtension(".fixt"))
            try {
                registry.loadModule("fixture-module")
                fail("loadModule deveria falhar após snapshot obsoleto seq=$staleSeq")
            } catch (_: IllegalStateException) {
            }
        }

        registry.syncDisabledModules(setOf("fixture-module"), sequence = 5L)
        assertTrue(registry.isDisabled("fixture-module"))

        registry.syncDisabledModules(emptySet(), sequence = 6L)
        assertFalse(registry.isDisabled("fixture-module"))
        assertEquals("fixture-module", registry.loadModule("fixture-module").id)

        // Quando snapshot estritamente mais novo (seq=10) já aplicou estado antes de confirm atrasado (seq=8),
        // apenas remove o bloqueio pendente sem regredir lastDisabledSequence.
        registry.markPendingLocalDisable("fixture-module")
        registry.syncDisabledModules(emptySet(), sequence = 10L)
        assertTrue(registry.isDisabled("fixture-module"))
        registry.confirmPendingLocalDisablePersisted("fixture-module", confirmedSequence = 8L)
        assertFalse(registry.isDisabled("fixture-module"))

        // 2. Overload com confirmedSequence = null: mantém bloqueado em awaitingCollectorConfirmDisableIds
        // ao receber snapshots sem o ID antes do snapshot confirmador com o ID.
        registry.markPendingLocalDisable("fixture-module")
        registry.confirmPendingLocalDisablePersisted("fixture-module")
        assertTrue(registry.isDisabled("fixture-module"))

        registry.syncDisabledModules(emptySet(), sequence = 11L)
        assertTrue("Snapshot sem o ID antes da confirmação do coletor nunca pode reativar o módulo", registry.isDisabled("fixture-module"))
        assertNull(registry.findInstalledForExtension(".fixt"))
        try {
            registry.loadModule("fixture-module")
            fail("loadModule deveria permanecer bloqueado enquanto aguarda snapshot confirmador")
        } catch (_: IllegalStateException) {
        }

        registry.syncDisabledModules(setOf("other-mod"), sequence = 12L)
        assertEquals(setOf("other-mod", "fixture-module"), registry.disabledModuleIds.value)

        // Snapshot confirmador contendo "fixture-module" transfere a guarda para persistedDisabledIds.
        registry.syncDisabledModules(setOf("fixture-module"), sequence = 13L)
        assertTrue(registry.isDisabled("fixture-module"))
        assertEquals(setOf("fixture-module"), registry.disabledModuleIds.value)

        // Snapshot posterior de reativação libera normalmente.
        registry.syncDisabledModules(emptySet(), sequence = 14L)
        assertFalse(registry.isDisabled("fixture-module"))
        assertEquals("fixture-module", registry.findInstalledForExtension(".fixt")?.manifest?.id)
        assertEquals("fixture-module", registry.loadModule("fixture-module").id)
    }

    @Test
    fun uninstallAbortsBeforePointerRemovalOnInitialListFailureAndPreservesMarkerOnFinalListFailure() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val cdkFile = writeCdk(buildCdk(id = "fixture-module", version = "1.0.0", versionCode = 1), "r5m1.cdk")
        registry.installFromFile(cdkFile)

        val moduleDir = File(modulesRoot, "fixture-module")
        val currentFile = File(moduleDir, CdkModuleInstaller.CURRENT_FILE)
        val markerFile = File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE)
        val originalPointerBytes = currentFile.readBytes()

        // 1. Falha determinística em listFiles() antes de gravar .uninstalling / remover current.json:
        // aborta com IOException e preserva current.json intacto.
        try {
            installer.onListModuleDirForTest = { dir, phase ->
                if (phase == "initial") null else dir.listFiles()
            }
            try {
                registry.uninstall("fixture-module")
                fail("uninstall deveria abortar com IOException quando a listagem inicial falha")
            } catch (_: IOException) {
            }
            try {
                installer.uninstallModuleFiles("fixture-module", emptySet())
                fail("uninstallModuleFiles deveria abortar com IOException quando a listagem inicial falha")
            } catch (_: IOException) {
            }
        } finally {
            installer.onListModuleDirForTest = null
        }

        assertTrue("current.json deve permanecer intacto", currentFile.isFile)
        assertArrayEquals(originalPointerBytes, currentFile.readBytes())
        assertFalse("Marcador .uninstalling não deve existir após aborto inicial", markerFile.exists())
        assertTrue(installer.pendingGcPaths().isEmpty())
        assertEquals(1, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)

        // 2a. Falha determinística na listagem pós-remoção ("post"): preserva .uninstalling intacto.
        try {
            installer.onListModuleDirForTest = { dir, phase ->
                if (phase == "post") null else dir.listFiles()
            }
            assertTrue(installer.uninstallModuleFiles("fixture-module", emptySet()))
        } finally {
            installer.onListModuleDirForTest = null
        }
        assertFalse(currentFile.exists())
        assertTrue("Marcador .uninstalling deve ser preservado quando postListing == null", markerFile.isFile)
        assertTrue(moduleDir.isDirectory)
        installer.cleanupPendingGc()
        assertFalse(markerFile.exists())
        assertFalse(moduleDir.exists())

        // 2b. Falha determinística na verificação final ("final"): preserva .uninstalling e moduleDir intactos.
        installer.installFromFile(cdkFile)
        assertTrue(currentFile.isFile)
        try {
            installer.onListModuleDirForTest = { dir, phase ->
                if (phase == "final") null else dir.listFiles()
            }
            assertTrue(installer.uninstallModuleFiles("fixture-module", emptySet()))
        } finally {
            installer.onListModuleDirForTest = null
        }
        assertFalse(currentFile.exists())
        assertTrue("Marcador .uninstalling deve ser preservado quando finalChildren == null", markerFile.isFile)
        assertTrue("moduleDir não pode ser apagado quando finalChildren == null", moduleDir.isDirectory)
        installer.cleanupPendingGc()
        assertFalse(markerFile.exists())
        assertFalse(moduleDir.exists())
    }

    @Test
    fun symlinkUninstallingAndTmpMarkersNeverClobberValidSiblingCurrentPointerAcrossUninstallAndRemoveCorrupt() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val modAFile = writeCdk(
            buildCdk(
                id = "mod-a",
                version = "1.0.0",
                versionCode = 1,
                entryClass = ModAFixtureModule::class.java.name,
            ),
            "r6a2-1-mod-a.cdk",
        )
        val installedModA = registry.installFromFile(modAFile)
        val modADir = File(modulesRoot, "mod-a")
        val modACurrentFile = File(modADir, CdkModuleInstaller.CURRENT_FILE)
        val expectedModACurrentBytes = modACurrentFile.readBytes()
        assertTrue(expectedModACurrentBytes.isNotEmpty())

        fun snapshotRealFiles(root: File): Map<String, ByteArray> {
            val out = sortedMapOf<String, ByteArray>()
            fun walkReal(current: File, prefix: String) {
                val entries = current.listFiles()?.sortedBy { it.name }.orEmpty()
                for (entry in entries) {
                    val rel = if (prefix.isEmpty()) entry.name else "$prefix/${entry.name}"
                    assertFalse("Nenhum symlink residual esperado em mod-a: $rel", Files.isSymbolicLink(entry.toPath()))
                    if (entry.isDirectory) {
                        walkReal(entry, rel)
                    } else {
                        out[rel] = entry.readBytes()
                    }
                }
            }
            walkReal(root, "")
            return out
        }

        val expectedModAFiles = snapshotRealFiles(modADir)

        fun assertSiblingModAIntact() {
            assertTrue("current.json de mod-a deve existir como arquivo regular", modACurrentFile.isFile)
            assertFalse("current.json de mod-a não pode virar symlink", Files.isSymbolicLink(modACurrentFile.toPath()))
            assertArrayEquals("current.json de mod-a deve permanecer byte-a-byte intacto", expectedModACurrentBytes, modACurrentFile.readBytes())
            val actual = snapshotRealFiles(modADir)
            assertEquals(expectedModAFiles.keys, actual.keys)
            for ((rel, bytes) in expectedModAFiles) {
                assertArrayEquals("Arquivo de mod-a corrompido: $rel", bytes, actual[rel])
            }
            assertEquals(installedModA.installDirPath, installer.readCurrentRecord("mod-a")?.installDirPath)
            assertEquals("mod-a", registry.loadModule("mod-a").id)
        }

        // 1a. Diretório corrompido com symlink .uninstalling.tmp apontando para mod-a/current.json -> uninstall(...)
        for ((idx, runner) in listOf<(String) -> Boolean>(registry::uninstall, installer::uninstall).withIndex()) {
            val dirId = "mod-corrupt-tmp-u$idx"
            val corruptTmp1 = File(modulesRoot, dirId).apply { mkdirs() }
            File(corruptTmp1, CdkModuleInstaller.CURRENT_FILE).writeText("{corrupt")
            File(corruptTmp1, "v1-bad").mkdirs()
            Files.createSymbolicLink(
                File(corruptTmp1, "${CdkModuleInstaller.UNINSTALL_MARKER_FILE}.tmp").toPath(),
                modACurrentFile.toPath(),
            )
            assertTrue(runner(dirId))
            assertFalse(Files.exists(corruptTmp1.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertSiblingModAIntact()
        }

        // 1b. Diretório corrompido com symlink .uninstalling.tmp apontando para mod-a/current.json -> removeCorruptEntryExact(...)
        for ((rawName, runner) in listOf<Pair<String, (String) -> Boolean>>(
            "mod-corrupt-tmp-r" to registry::removeCorruptEntryExact,
            "mod-a " to registry::removeCorruptEntryExact,
            "mod-corrupt-tmp-i" to installer::removeCorruptEntryExact,
            "mod-a  " to installer::removeCorruptEntryExact,
        )) {
            val corruptTmp2 = File(modulesRoot, rawName).apply { mkdirs() }
            File(corruptTmp2, CdkModuleInstaller.CURRENT_FILE).writeText("{corrupt")
            File(corruptTmp2, "v1-bad").mkdirs()
            Files.createSymbolicLink(
                File(corruptTmp2, "${CdkModuleInstaller.UNINSTALL_MARKER_FILE}.tmp").toPath(),
                modACurrentFile.toPath(),
            )
            assertTrue(runner(rawName))
            assertFalse(Files.exists(corruptTmp2.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertSiblingModAIntact()
        }

        // 2a. Diretório corrompido/em desinstalação com symlink .uninstalling apontando para mod-a/current.json -> uninstall(...)
        for (withPayloadDir in listOf(true, false)) {
            for ((idx, runner) in listOf<(String) -> Boolean>(registry::uninstall, installer::uninstall).withIndex()) {
                val suffix = if (withPayloadDir) "p$idx" else "e$idx"
                val dirId = "mod-corrupt-marker-$suffix"
                val corruptMarker = File(modulesRoot, dirId).apply { mkdirs() }
                if (withPayloadDir) {
                    File(corruptMarker, CdkModuleInstaller.CURRENT_FILE).writeText("{corrupt")
                    File(corruptMarker, "v1-bad").mkdirs()
                }
                Files.createSymbolicLink(
                    File(corruptMarker, CdkModuleInstaller.UNINSTALL_MARKER_FILE).toPath(),
                    modACurrentFile.toPath(),
                )
                assertTrue(runner(dirId))
                assertFalse(Files.exists(corruptMarker.toPath(), LinkOption.NOFOLLOW_LINKS))
                assertSiblingModAIntact()
            }
        }

        // 2b. Diretório corrompido/em desinstalação com symlink .uninstalling apontando para mod-a/current.json -> removeCorruptEntryExact(...)
        for ((rawName, runner) in listOf<Pair<String, (String) -> Boolean>>(
            "mod-corrupt-marker-r" to registry::removeCorruptEntryExact,
            "mod-corrupt-marker " to registry::removeCorruptEntryExact,
            "mod-corrupt-marker-i" to installer::removeCorruptEntryExact,
            "mod-corrupt-marker  " to installer::removeCorruptEntryExact,
        )) {
            val corruptMarker2 = File(modulesRoot, rawName).apply { mkdirs() }
            File(corruptMarker2, "v1-bad").mkdirs()
            Files.createSymbolicLink(
                File(corruptMarker2, CdkModuleInstaller.UNINSTALL_MARKER_FILE).toPath(),
                modACurrentFile.toPath(),
            )
            assertTrue(runner(rawName))
            assertFalse(Files.exists(corruptMarker2.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertSiblingModAIntact()
        }

        // 3. Symlink em pending_gc.json apontando para mod-a/current.json nunca sobrescreve mod-a/current.json.
        val orphanGcModule = File(modulesRoot, "mod-orphan-gc").apply { mkdirs() }
        val orphanGcTarget = File(orphanGcModule, "v1-stale").apply { mkdirs() }
        File(orphanGcModule, CdkModuleInstaller.UNINSTALL_MARKER_FILE).writeText("dir=v1-stale\n")
        Files.createSymbolicLink(
            File(modulesRoot, CdkModuleInstaller.PENDING_GC_FILE).toPath(),
            modACurrentFile.toPath(),
        )
        installer.scheduleGc(orphanGcTarget.absolutePath)
        assertSiblingModAIntact()
        installer.cleanupPendingGc()
        assertFalse(Files.exists(orphanGcModule.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertSiblingModAIntact()

        // 4. modulesRootDir sob ancestral symlink de sistema (ex.: /var -> /private/var) continua funcional.
        val realBacking = File(tmp.root, "real_backing_var").apply { mkdirs() }
        val symlinkVar = File(tmp.root, "sym_var")
        Files.createSymbolicLink(symlinkVar.toPath(), realBacking.toPath())
        val symlinkedRootInstaller = CdkModuleInstaller(
            context = context,
            verifier = verifier,
            modulesRootDir = File(symlinkVar, "no_backup/modules"),
            stagingRootDir = stagingRoot,
        )
        val symInstalled = symlinkedRootInstaller.installFromFile(modAFile)
        assertEquals("mod-a", symInstalled.manifest.id)
        assertTrue(symlinkedRootInstaller.uninstall("mod-a"))
        assertTrue(symlinkedRootInstaller.readInstalledRecords().isEmpty())
    }

    @Test
    fun symlinkAncestorInPendingGcAndDeleteVersionDirNowNeverDeletesValidSiblingModule() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val modAFile = writeCdk(
            buildCdk(
                id = "mod-a",
                version = "1.0.0",
                versionCode = 1,
                entryClass = ModAFixtureModule::class.java.name,
            ),
            "r6a2-2-mod-a.cdk",
        )
        val installedModA = registry.installFromFile(modAFile)
        val modADir = File(modulesRoot, "mod-a")
        val modAVerName = File(installedModA.installDirPath).name

        fun snapshotRealFiles(root: File): Map<String, ByteArray> {
            val out = sortedMapOf<String, ByteArray>()
            fun walkReal(current: File, prefix: String) {
                val entries = current.listFiles()?.sortedBy { it.name }.orEmpty()
                for (entry in entries) {
                    val rel = if (prefix.isEmpty()) entry.name else "$prefix/${entry.name}"
                    assertFalse("Nenhum symlink residual esperado em mod-a: $rel", Files.isSymbolicLink(entry.toPath()))
                    if (entry.isDirectory) {
                        walkReal(entry, rel)
                    } else {
                        out[rel] = entry.readBytes()
                    }
                }
            }
            walkReal(root, "")
            return out
        }

        val expectedModAFiles = snapshotRealFiles(modADir)
        assertEquals(6, expectedModAFiles.size)

        fun assertModA100PercentIntact() {
            assertTrue("Diretório de mod-a deve continuar íntegro", modADir.isDirectory)
            val actual = snapshotRealFiles(modADir)
            assertEquals(expectedModAFiles.keys, actual.keys)
            for ((rel, bytes) in expectedModAFiles) {
                assertArrayEquals("Arquivo de mod-a alterado ou apagado: $rel", bytes, actual[rel])
            }
            assertEquals(installedModA.installDirPath, installer.readCurrentRecord("mod-a")?.installDirPath)
            assertEquals(listOf("mod-a"), registry.refreshInstalled().map { it.manifest.id })
            assertEquals("mod-a", registry.loadModule("mod-a").id)
        }

        // Caso 1: agenda <root>/rogue-parent/mod-a e <root>/rogue-parent/mod-a/<ver>, depois troca rogue-parent por symlink -> <root>.
        val rogueParent1 = File(modulesRoot, "rogue-parent").apply { mkdirs() }
        val rogueSiblingPath = File(rogueParent1, "mod-a").apply { mkdirs() }
        val rogueSiblingVerPath = File(rogueSiblingPath, modAVerName).apply { mkdirs() }
        installer.scheduleGc(rogueSiblingPath.absolutePath)
        installer.scheduleGc(rogueSiblingVerPath.absolutePath)
        assertEquals(2, installer.pendingGcPaths().size)

        assertTrue(rogueParent1.deleteRecursively())
        Files.createSymbolicLink(rogueParent1.toPath(), modulesRoot.toPath())

        for (badTarget in listOf(rogueSiblingPath.absolutePath, rogueSiblingVerPath.absolutePath)) {
            try {
                installer.deleteVersionDirNow(badTarget)
                fail("deleteVersionDirNow deveria lançar CdkSecurityException para ancestral symlink: $badTarget")
            } catch (_: CdkSecurityException) {
            }
        }
        assertModA100PercentIntact()

        installer.cleanupPendingGc()
        assertTrue("Entradas com ancestral symlink devem ser descartadas de pending_gc.json", installer.pendingGcPaths().isEmpty())
        assertModA100PercentIntact()
        assertTrue(Files.deleteIfExists(rogueParent1.toPath()))

        // Caso 2: agenda <root>/rogue-parent/<modAVerName> e <root>/rogue-parent/v1, depois troca rogue-parent por symlink -> <root>/mod-a.
        val rogueParent2 = File(modulesRoot, "rogue-parent").apply { mkdirs() }
        val rogueActiveVer = File(rogueParent2, modAVerName).apply { mkdirs() }
        val roguePlainV1 = File(rogueParent2, "v1").apply { mkdirs() }
        val rogueCurrentJson = File(rogueParent2, CdkModuleInstaller.CURRENT_FILE).apply { writeText("{}") }
        installer.scheduleGc(rogueActiveVer.absolutePath)
        installer.scheduleGc(roguePlainV1.absolutePath)
        installer.scheduleGc(rogueCurrentJson.absolutePath)
        assertEquals(3, installer.pendingGcPaths().size)

        assertTrue(rogueParent2.deleteRecursively())
        Files.createSymbolicLink(rogueParent2.toPath(), modADir.toPath())

        for (badTarget in listOf(rogueActiveVer.absolutePath, roguePlainV1.absolutePath, rogueCurrentJson.absolutePath)) {
            try {
                installer.deleteVersionDirNow(badTarget)
                fail("deleteVersionDirNow deveria lançar CdkSecurityException quando rogue-parent aponta para mod-a: $badTarget")
            } catch (_: CdkSecurityException) {
            }
            try {
                installer.scheduleGc(badTarget)
                fail("scheduleGc deveria rejeitar caminho com ancestral symlink: $badTarget")
            } catch (_: CdkSecurityException) {
            }
        }
        assertModA100PercentIntact()

        installer.cleanupPendingGc()
        assertTrue(installer.pendingGcPaths().isEmpty())
        assertModA100PercentIntact()
        assertTrue(Files.deleteIfExists(rogueParent2.toPath()))
        assertModA100PercentIntact()
    }

    @Test
    fun shortAndAtomicTempFilenamesInModuleDirNeverThrowOutOfBoundsAcrossInspectUninstallAndCleanupGc() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val cdkFile = writeCdk(buildCdk(id = "fixture-module", version = "1.0.0", versionCode = 1), "r7a2-1.cdk")
        val installed = registry.installFromFile(cdkFile)
        val moduleDir = File(modulesRoot, "fixture-module")
        val tempNames = listOf(
            "current.json.tmp",
            ".uninstalling.tmp",
            "current.json..tmp",
            "current.json.0123456789ab.tmp",
        )

        fun populateTempFilesAsRegular() {
            for (name in tempNames) {
                File(moduleDir, name).apply {
                    deleteRecursively()
                    writeText("tmp-$name")
                }
            }
        }

        // 1. inspectInstalledState (via readCurrentRecord, readInstalledRecords, scanInstalled, listCorruptInstalls, readVerifiedOrThrowIfCorrupt):
        // zero StringIndexOutOfBoundsException e estado ativo preservado.
        populateTempFilesAsRegular()
        assertEquals(installed.installDirPath, installer.readCurrentRecord("fixture-module")?.installDirPath)
        assertEquals(installed.installDirPath, installer.readVerifiedOrThrowIfCorrupt("fixture-module")?.installDirPath)
        assertEquals(listOf("fixture-module"), installer.readInstalledRecords().map { it.manifest.id })
        val scanResult = installer.scanInstalled()
        assertEquals(listOf("fixture-module"), scanResult.installed.map { it.manifest.id })
        assertTrue(scanResult.corrupt.isEmpty())
        assertTrue(installer.listCorruptInstalls().isEmpty())
        assertEquals(listOf("fixture-module"), registry.refreshInstalled().map { it.manifest.id })
        assertTrue(registry.corruptModules.value.isEmpty())

        // 2. cleanupPendingGc (incluindo limpeza de marcadores .uninstalling obsoletos sobre .uninstalling.tmp):
        // zero StringIndexOutOfBoundsException e versão ativa preservada.
        File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).writeText("dir=v0-00000000\n")
        installer.cleanupPendingGc()
        assertFalse(File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).exists())
        assertFalse(File(moduleDir, ".uninstalling.tmp").exists())
        assertTrue(File(installed.installDirPath).isDirectory)
        assertEquals(installed.installDirPath, installer.readCurrentRecord("fixture-module")?.installDirPath)

        // 3a. uninstallModuleFiles com sessão mapeada e current.json.tmp como diretório:
        // isSafeMarkerEntryName rejeita current.json.tmp e current.json.0123456789ab.tmp no marcador .uninstalling.
        populateTempFilesAsRegular()
        File(moduleDir, "current.json.tmp").apply {
            assertTrue(delete())
            assertTrue(mkdirs())
        }
        assertTrue(installer.uninstallModuleFiles("fixture-module", setOf(installed.installDirPath)))
        assertEquals(
            "dir=${File(installed.installDirPath).name}\n",
            File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).readText(Charsets.UTF_8),
        )
        installer.cleanupPendingGc()
        assertFalse(moduleDir.exists())

        // 3b. uninstallModuleFiles imediato (sem sessão mapeada) com todos os 4 nomes temporários presentes.
        registry.installFromFile(cdkFile)
        populateTempFilesAsRegular()
        assertTrue(installer.uninstallModuleFiles("fixture-module", emptySet()))
        assertFalse(moduleDir.exists())

        // 3c. Marcador .uninstalling adulterado listando current.json.tmp ou current.json.0123456789ab.tmp é recusado por isSafeMarkerEntryName.
        for (forgedEntry in listOf("current.json.tmp", "current.json.0123456789ab.tmp")) {
            moduleDir.mkdirs()
            File(moduleDir, "v1-deadbeef").mkdirs()
            File(moduleDir, CdkModuleInstaller.UNINSTALL_MARKER_FILE).writeText("dir=$forgedEntry\n")
            assertEquals(listOf("fixture-module"), installer.listCorruptInstalls().map { it.moduleId })
            assertTrue(installer.uninstallModuleFiles("fixture-module", emptySet()))
            assertFalse(moduleDir.exists())
        }
    }

    @Test
    fun rawDotAndDotDotSegmentsCrossingSymlinksOrSiblingsRejectedInDeleteVersionDirNowAndCleanupPendingGc() {
        val installer = newInstaller()
        val registry = newRegistry(installer, FactoryProbe(javaClass.classLoader!!, fixtureClassNames))
        val modAFile = writeCdk(
            buildCdk(
                id = "mod-a",
                version = "1.0.0",
                versionCode = 1,
                entryClass = ModAFixtureModule::class.java.name,
            ),
            "r7a2-2-mod-a.cdk",
        )
        val modBFile = writeCdk(
            buildCdk(
                id = "mod-b",
                version = "1.0.0",
                versionCode = 1,
                entryClass = ModBFixtureModule::class.java.name,
            ),
            "r7a2-2-mod-b.cdk",
        )
        val installedModA = registry.installFromFile(modAFile)
        val installedModB = registry.installFromFile(modBFile)
        val modADir = File(modulesRoot, "mod-a")
        val modBDir = File(modulesRoot, "mod-b")
        val modAVerName = File(installedModA.installDirPath).name
        val modBVerName = File(installedModB.installDirPath).name

        fun snapshotRealFiles(root: File): Map<String, ByteArray> {
            val out = sortedMapOf<String, ByteArray>()
            fun walkReal(current: File, prefix: String) {
                val entries = current.listFiles()?.sortedBy { it.name }.orEmpty()
                for (entry in entries) {
                    val rel = if (prefix.isEmpty()) entry.name else "$prefix/${entry.name}"
                    assertFalse("Nenhum symlink esperado em ${root.name}: $rel", Files.isSymbolicLink(entry.toPath()))
                    if (entry.isDirectory) {
                        walkReal(entry, rel)
                    } else {
                        out[rel] = entry.readBytes()
                    }
                }
            }
            walkReal(root, "")
            return out
        }

        val expectedModAFiles = snapshotRealFiles(modADir)
        val expectedModBFiles = snapshotRealFiles(modBDir)
        assertEquals(6, expectedModAFiles.size)
        assertEquals(6, expectedModBFiles.size)

        // Estrutura externa à raiz: <outsideZone>/run_backing (onde .. resolve para <outsideZone>),
        // com alvos irmãos externos <outsideZone>/outside e <outsideZone>/tmp (reproduzindo /var/run/../tmp).
        val outsideZone = File(tmp.root, "outside_zone").apply { mkdirs() }
        val outsideRunBacking = File(outsideZone, "run_backing").apply { mkdirs() }
        val outsideTarget = File(outsideZone, "outside").apply { mkdirs() }
        val outsidePrecious = File(outsideTarget, "precious.txt").apply { writeText("outside-intact") }
        val outsideTmp = File(outsideZone, "tmp").apply { mkdirs() }
        val outsideTmpPrecious = File(outsideTmp, "tmp-secret.txt").apply { writeText("tmp-intact") }

        // Também cria pastas homônimas reais dentro de <root> (<root>/outside e <root>/tmp) para provar que
        // nenhum relativize()/normalize() engana a checagem antes de rejeitar ".." nos segmentos brutos!
        val decoyInsideOutside = File(modulesRoot, "outside").apply { mkdirs() }
        File(decoyInsideOutside, "decoy.txt").writeText("decoy-outside")
        val decoyInsideTmp = File(modulesRoot, "tmp").apply { mkdirs() }
        File(decoyInsideTmp, "decoy.txt").writeText("decoy-tmp")

        val symOutside = File(modulesRoot, "sym")
        val runLink = File(modulesRoot, "run")
        Files.createSymbolicLink(symOutside.toPath(), outsideRunBacking.toPath())
        Files.createSymbolicLink(runLink.toPath(), outsideRunBacking.toPath())

        fun assertAllTargetsAndSiblingsIntact() {
            assertTrue("Alvo externo outside deve permanecer intacto", outsidePrecious.isFile)
            assertEquals("outside-intact", outsidePrecious.readText())
            assertTrue("Alvo externo tmp deve permanecer intacto", outsideTmpPrecious.isFile)
            assertEquals("tmp-intact", outsideTmpPrecious.readText())

            assertTrue(modADir.isDirectory)
            val actualA = snapshotRealFiles(modADir)
            assertEquals(expectedModAFiles.keys, actualA.keys)
            for ((rel, bytes) in expectedModAFiles) {
                assertArrayEquals("Arquivo de mod-a alterado: $rel", bytes, actualA[rel])
            }

            assertTrue(modBDir.isDirectory)
            val actualB = snapshotRealFiles(modBDir)
            assertEquals(expectedModBFiles.keys, actualB.keys)
            for ((rel, bytes) in expectedModBFiles) {
                assertArrayEquals("Arquivo de mod-b alterado: $rel", bytes, actualB[rel])
            }

            assertEquals(installedModA.installDirPath, installer.readCurrentRecord("mod-a")?.installDirPath)
            assertEquals(installedModB.installDirPath, installer.readCurrentRecord("mod-b")?.installDirPath)
            assertEquals("mod-a", registry.loadModule("mod-a").id)
            assertEquals("mod-b", registry.loadModule("mod-b").id)
        }

        val rootPath = modulesRoot.absolutePath
        val traversalPathsPhase1 = listOf(
            "$rootPath/sym/../outside",
            "$rootPath/run/../outside",
            "$rootPath/run/../tmp",
            "$rootPath/mod-a/../mod-b",
            "$rootPath/mod-a/../mod-b/$modBVerName",
            "$rootPath/./mod-a",
            "$rootPath/./mod-a/$modAVerName",
            "$rootPath/mod-a/.",
            "$rootPath/.",
            "$rootPath/..",
        )

        // Fase 1 (run -> fora de <root>): deleteVersionDirNow e scheduleGc lançam CdkSecurityException;
        // cleanupPendingGc descarta entradas gravadas em pending_gc.json mantendo tudo 100% intacto.
        for (badPath in traversalPathsPhase1) {
            try {
                installer.deleteVersionDirNow(badPath)
                fail("deleteVersionDirNow deveria rejeitar segmento bruto '.' ou '..': $badPath")
            } catch (_: CdkSecurityException) {
            }
            try {
                installer.scheduleGc(badPath)
                fail("scheduleGc deveria rejeitar segmento bruto '.' ou '..': $badPath")
            } catch (_: CdkSecurityException) {
            }
        }
        assertAllTargetsAndSiblingsIntact()

        val pendingGcFile = File(modulesRoot, CdkModuleInstaller.PENDING_GC_FILE)
        val forgedJsonPhase1 = traversalPathsPhase1.joinToString(
            separator = ",",
            prefix = "[",
            postfix = "]",
        ) { p -> """{"path":"${p.replace("\\", "\\\\").replace("\"", "\\\"")}"}""" }
        pendingGcFile.writeText(forgedJsonPhase1, Charsets.UTF_8)
        assertEquals(traversalPathsPhase1.size, installer.pendingGcPaths().size)

        assertEquals(0, installer.cleanupPendingGc())
        assertTrue("cleanupPendingGc deve descartar todas as entradas com '.' ou '..'", installer.pendingGcPaths().isEmpty())
        assertFalse(pendingGcFile.exists())
        assertAllTargetsAndSiblingsIntact()

        // Fase 2 (run -> dentro de <root>, apontando para mod-a, com <root>/run/../mod-b):
        assertTrue(Files.deleteIfExists(runLink.toPath()))
        Files.createSymbolicLink(runLink.toPath(), modADir.toPath())
        val traversalPathsPhase2 = listOf(
            "$rootPath/run/../mod-b",
            "$rootPath/run/../mod-b/$modBVerName",
            "$rootPath/sym/../outside",
            "$rootPath/./mod-a",
        )
        for (badPath in traversalPathsPhase2) {
            try {
                installer.deleteVersionDirNow(badPath)
                fail("deleteVersionDirNow deveria rejeitar <root>/run/../sibling: $badPath")
            } catch (_: CdkSecurityException) {
            }
        }
        val forgedJsonPhase2 = traversalPathsPhase2.joinToString(
            separator = ",",
            prefix = "[",
            postfix = "]",
        ) { p -> """{"path":"${p.replace("\\", "\\\\").replace("\"", "\\\"")}"}""" }
        pendingGcFile.writeText(forgedJsonPhase2, Charsets.UTF_8)
        assertEquals(traversalPathsPhase2.size, installer.pendingGcPaths().size)

        assertEquals(0, installer.cleanupPendingGc())
        assertTrue(installer.pendingGcPaths().isEmpty())
        assertFalse(pendingGcFile.exists())
        assertAllTargetsAndSiblingsIntact()

        // Também valida rejeição de segmentos '.' e '..' em isDirectModulesRootDir.
        pendingGcFile.writeText("""[{"path":"$rootPath/mod-a/$modAVerName"}]""", Charsets.UTF_8)
        for (badRoot in listOf(File("$rootPath/."), File("$rootPath/../modules"), File("$rootPath/run/.."))) {
            val badRootInstaller = CdkModuleInstaller(
                context = context,
                verifier = verifier,
                modulesRootDir = badRoot,
                stagingRootDir = stagingRoot,
            )
            assertTrue(
                "isDirectModulesRootDir deve rejeitar segmentos brutos '.' ou '..': ${badRoot.path}",
                badRootInstaller.pendingGcPaths().isEmpty(),
            )
        }
        assertTrue(pendingGcFile.delete())

        // Limpa symlinks/decoys auxiliares de teste e confirma estado final limpo do registry.
        assertTrue(Files.deleteIfExists(symOutside.toPath()))
        assertTrue(Files.deleteIfExists(runLink.toPath()))
        assertTrue(decoyInsideOutside.deleteRecursively())
        assertTrue(decoyInsideTmp.deleteRecursively())
        assertEquals(listOf("mod-a", "mod-b"), registry.refreshInstalled().map { it.manifest.id })
        assertTrue(registry.corruptModules.value.isEmpty())
        assertAllTargetsAndSiblingsIntact()
    }
}
