package dev.celldroid.kit.module

import android.content.ContextWrapper
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.CdkFileDigest
import dev.celldroid.api.ModuleManifest
import dev.celldroid.kit.data.DataStorePkgPreferencesStore
import dev.celldroid.kit.data.DisabledModulesSnapshot
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.data.PkgHistoryCodec
import dev.celldroid.kit.data.PkgPreferencesRules
import dev.celldroid.kit.data.PreferencesCorruptionException
import dev.celldroid.kit.data.createPkgPreferencesDataStore
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.runtime.CdkCatalogDocument
import dev.celldroid.runtime.CdkCatalogEntry
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.CdkTrustedKey
import dev.celldroid.runtime.MAX_CATALOG_BYTES
import dev.celldroid.runtime.SIG_BLOB_SIZE
import dev.celldroid.runtime.computeKeyId
import dev.celldroid.runtime.encodeSignatureBlob
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private class ScopedFixtureLoader(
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

class CdkIndexCatalogClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var privateKey: PrivateKey
    private lateinit var publicKey: ByteArray
    private lateinit var verifier: CdkSignatureVerifier
    private val json = Json { encodeDefaults = true }
    private val context = ContextWrapper(null)
    private val fixtureClassNames = setOf(
        IsolatedFixtureModule::class.java.name,
        IsolatedFixtureController::class.java.name,
    )

    @Before
    fun setUp() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        privateKey = pair.private
        val spki = pair.public.encoded
        publicKey = spki.copyOfRange(spki.size - 32, spki.size)
        val trustStore = CdkTrustStore(
            embeddedPublicKeyHex = "",
            additionalKeys = listOf(CdkTrustedKey.fromPublicKey(publicKey)),
        )
        verifier = CdkSignatureVerifier(trustStore, preferNative = { false })
        System.clearProperty("cdk.fixture.unloaded")
    }

    private class RecordingTransport : CdkHttpTransport {
        val requests: MutableList<CdkHttpRequest> = Collections.synchronizedList(mutableListOf())
        @Volatile
        var handler: (CdkHttpRequest) -> CdkHttpResponse = { throw IOException("offline") }

        override fun execute(request: CdkHttpRequest): CdkHttpResponse {
            requests += request
            return handler(request)
        }
    }

    private fun sign(message: ByteArray, key: PrivateKey = privateKey): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(key)
            update(message)
            sign()
        }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun ok(body: ByteArray, headers: Map<String, String> = emptyMap()): CdkHttpResponse =
        CdkHttpResponse(
            code = 200,
            headers = headers.mapKeys { it.key.lowercase() },
            body = ByteArrayInputStream(body),
            contentLength = body.size.toLong(),
        )

    private fun buildCdkArchive(
        id: String = "fixture-module",
        version: String = "1.0.0",
        versionCode: Int = 1,
        minApiVersion: Int = CELLDROID_MODULE_API_VERSION,
        maxApiVersion: Int = CELLDROID_MODULE_API_VERSION,
        extensions: List<String> = listOf("fixt"),
        tamperDexAfterSigning: Boolean = false,
    ): ByteArray {
        val dex = "dex-v$versionCode".toByteArray(Charsets.UTF_8)
        val ptBr = """{"module.name":"Módulo $version","module.description":"Descrição"}""".toByteArray(Charsets.UTF_8)
        val enUs = """{"module.name":"Module $version","module.description":"Description"}""".toByteArray(Charsets.UTF_8)
        val files = linkedMapOf(
            "classes.dex" to dex,
            "i18n/pt-BR.json" to ptBr,
            "i18n/en-US.json" to enUs,
        )
        val manifest = ModuleManifest(
            id = id,
            version = version,
            versionCode = versionCode,
            minApiVersion = minApiVersion,
            maxApiVersion = maxApiVersion,
            entryClass = IsolatedFixtureModule::class.java.name,
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            supportedExtensions = extensions,
            files = files.mapValues { (_, bytes) -> CdkFileDigest(sha256Hex(bytes), bytes.size.toLong()) },
        )
        val manifestBytes = json.encodeToString(ModuleManifest.serializer(), manifest).toByteArray(Charsets.UTF_8)
        val sigBytes = encodeSignatureBlob(computeKeyId(publicKey), sign(manifestBytes))
        if (tamperDexAfterSigning) {
            files["classes.dex"] = dex.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
            put("manifest.json", manifestBytes)
            put("manifest.sig", sigBytes)
            files.forEach { (name, data) -> put(name, data) }
        }
        return out.toByteArray()
    }

    private fun buildCatalogPair(
        version: String = "1.0.0",
        versionCode: Int = 1,
        generatedAtEpochSec: Long = 1_710_000_000L,
        schemaVersion: Int = 1,
    ): Pair<ByteArray, ByteArray> {
        val moduleBytes = buildCdkArchive(version = version, versionCode = versionCode)
        val doc = CdkCatalogDocument(
            schemaVersion = schemaVersion,
            generatedAtEpochSec = generatedAtEpochSec,
            modules = listOf(
                CdkCatalogEntry(
                    id = "fixture-module",
                    version = version,
                    versionCode = versionCode,
                    minApiVersion = 1,
                    maxApiVersion = CELLDROID_MODULE_API_VERSION,
                    displayNameKey = "module.name",
                    descriptionKey = "module.description",
                    downloadUrl = "https://github.com/rorati/celldroidkit-modules/releases/download/v$version/fixture-$version.cdk",
                    sha256 = sha256Hex(moduleBytes),
                    sizeBytes = moduleBytes.size.toLong(),
                ),
            ),
        )
        val catalogBytes = json.encodeToString(CdkCatalogDocument.serializer(), doc).toByteArray(Charsets.UTF_8)
        val sigBytes = encodeSignatureBlob(computeKeyId(publicKey), sign(catalogBytes))
        return catalogBytes to sigBytes
    }

    private fun wrapIndex(catalogBytes: ByteArray, sigBytes: ByteArray): ByteArray {
        val catB64 = Base64.getEncoder().encodeToString(catalogBytes)
        val sigB64 = Base64.getEncoder().encodeToString(sigBytes)
        return """{"format":"CDKIndex","version":1,"catalogBase64":"$catB64","signatureBase64":"$sigB64"}"""
            .toByteArray(Charsets.UTF_8)
    }

    @Test
    fun singleGetOnRawEndpointNeverTouchesGithubReleasesAndVerifiesRawCatalogBytesWithoutReformatting() {
        val moduleBytes = buildCdkArchive()
        val prettyCatalogJson = """
            {
              "modules" : [
                {
                  "id" : "fixture-module",
                  "version" : "1.0.0",
                  "versionCode" : 1,
                  "minApiVersion" : 1,
                  "maxApiVersion" : $CELLDROID_MODULE_API_VERSION,
                  "displayNameKey" : "module.name",
                  "descriptionKey" : "module.description",
                  "downloadUrl" : "https://github.com/rorati/celldroidkit-modules/releases/download/v1.0.0/fixture-1.0.0.cdk",
                  "sha256" : "${sha256Hex(moduleBytes)}",
                  "sizeBytes" : ${moduleBytes.size}
                }
              ],
              "generatedAtEpochSec" : 1710000123,
              "schemaVersion" : 1
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val sigBytes = encodeSignatureBlob(computeKeyId(publicKey), sign(prettyCatalogJson))
        val indexBytes = wrapIndex(prettyCatalogJson, sigBytes)

        val transport = RecordingTransport()
        transport.handler = { req ->
            if (req.url == GithubReleaseCatalogClient.DEFAULT_CATALOG_URL) {
                ok(indexBytes, mapOf("ETag" to "\"raw-v1\""))
            } else {
                fail("Requisição inesperada durante fetchCatalog: ${req.url}")
                CdkHttpResponse(404)
            }
        }

        val clock = AtomicLong(1_720_000_000_000L)
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = File(tmp.root, "single_get_cache"),
            transport = transport,
            clock = clock::get,
        )

        val result = client.fetchCatalog(bearerToken = "dev-token")
        assertEquals(1, transport.requests.size)
        val singleReq = transport.requests.single()
        assertEquals(GithubReleaseCatalogClient.DEFAULT_CATALOG_URL, singleReq.url)
        assertFalse(singleReq.url.contains("/releases/"))
        assertFalse(singleReq.url.contains("api.github.com"))
        assertEquals("Bearer dev-token", singleReq.headers["Authorization"])
        assertFalse(result.fromCache)
        assertFalse(result.stale)
        assertEquals(1_720_000_000_000L, result.lastSuccessEpochMs)
        assertEquals("fixture-module", result.document.modules.single().id)

        assertTrue(
            GithubReleaseCatalogClient.isTrustedAuthDestination(
                GithubReleaseCatalogClient.DEFAULT_CATALOG_URL,
                emptyList(),
            ),
        )
        assertFalse(
            GithubReleaseCatalogClient.isTrustedAuthDestination(
                "https://raw.githubusercontent.com:8443/rorati/celldroidkit-modules/catalog/catalog.cdkindex",
                listOf(GithubReleaseCatalogClient.DEFAULT_CATALOG_URL),
            ),
        )
        assertFalse(
            GithubReleaseCatalogClient.isTrustedAuthDestination(
                "https://evil.example.invalid/catalog.cdkindex",
                listOf(GithubReleaseCatalogClient.DEFAULT_CATALOG_URL),
            ),
        )
    }

    @Test
    fun http200And304UpdateLastSuccessEpochMsAndSendEtagEvenOnForceRefresh() {
        val (catV1, sigV1) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val (catV2, sigV2) = buildCatalogPair(version = "1.1.0", versionCode = 2)
        var currentIndex = wrapIndex(catV1, sigV1)
        var currentEtag = "\"etag-v1\""

        val transport = RecordingTransport()
        transport.handler = { req ->
            if (req.headers["If-None-Match"] == currentEtag) {
                CdkHttpResponse(304, headers = mapOf("etag" to currentEtag))
            } else {
                ok(currentIndex, mapOf("ETag" to currentEtag))
            }
        }

        val clock = AtomicLong(10_000L)
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = File(tmp.root, "etag_cache"),
            transport = transport,
            clock = clock::get,
        )

        val r1 = client.fetchCatalog()
        assertFalse(r1.fromCache)
        assertFalse(r1.stale)
        assertEquals(10_000L, r1.lastSuccessEpochMs)
        assertEquals(1, r1.document.modules.single().versionCode)
        assertNull(transport.requests.single().headers["If-None-Match"])
        assertEquals(10_000L, client.cachedCatalogStateOrNull()?.lastSuccessEpochMs)

        // Consulta normal envia If-None-Match e atualiza lastSuccessEpochMs em HTTP 304.
        transport.requests.clear()
        clock.set(25_000L)
        val r2 = client.fetchCatalog(forceRefresh = false)
        assertEquals(1, transport.requests.size)
        assertEquals("\"etag-v1\"", transport.requests.single().headers["If-None-Match"])
        assertTrue(r2.fromCache)
        assertFalse(r2.stale)
        assertEquals(25_000L, r2.lastSuccessEpochMs)
        assertEquals(25_000L, client.cachedCatalogStateOrNull()?.lastSuccessEpochMs)

        // forceRefresh = true também envia If-None-Match quando há ETag vinculado ao endpoint atual.
        transport.requests.clear()
        clock.set(40_000L)
        val r3 = client.fetchCatalog(forceRefresh = true)
        assertEquals(1, transport.requests.size)
        assertEquals("\"etag-v1\"", transport.requests.single().headers["If-None-Match"])
        assertTrue(r3.fromCache)
        assertFalse(r3.stale)
        assertEquals(40_000L, r3.lastSuccessEpochMs)

        // ETag alterado no servidor retorna 200 com nova versão e substitui o ETag persistido.
        currentIndex = wrapIndex(catV2, sigV2)
        currentEtag = "\"etag-v2\""
        transport.requests.clear()
        clock.set(55_000L)
        val r4 = client.fetchCatalog(forceRefresh = true)
        assertEquals(1, transport.requests.size)
        assertEquals("\"etag-v1\"", transport.requests.single().headers["If-None-Match"])
        assertFalse(r4.fromCache)
        assertFalse(r4.stale)
        assertEquals(55_000L, r4.lastSuccessEpochMs)
        assertEquals(2, r4.document.modules.single().versionCode)

        transport.requests.clear()
        clock.set(70_000L)
        val r5 = client.fetchCatalog()
        assertEquals("\"etag-v2\"", transport.requests.single().headers["If-None-Match"])
        assertTrue(r5.fromCache)
        assertEquals(70_000L, r5.lastSuccessEpochMs)
    }

    @Test
    fun http304WithoutValidCacheThrowsWithoutSecondGetAndClearsBadEtagForNextCycle() {
        val (catV1, sigV1) = buildCatalogPair()
        val validIndex = wrapIndex(catV1, sigV1)
        val cacheRoot = File(tmp.root, "bad_304_cache")
        val metaFile = File(cacheRoot, "${GithubReleaseCatalogClient.CACHE_DIR_NAME}/${GithubReleaseCatalogClient.META_FILE_NAME}")

        val transport = RecordingTransport()
        transport.handler = { CdkHttpResponse(304) }
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = cacheRoot,
            transport = transport,
        )

        // Sem cache inicial: 304 falha imediatamente com exatamente 1 GET.
        try {
            client.fetchCatalog()
            fail("304 sem cache deveria falhar")
        } catch (e: CdkCatalogException) {
            assertFalse(e.hasValidCache)
            assertEquals(CdkCatalogErrorKind.NETWORK, e.kind)
        }
        assertEquals(1, transport.requests.size)

        // Semeia cache válido e depois corrompe no meio da resposta 304.
        transport.handler = { ok(validIndex, mapOf("ETag" to "\"v1\"")) }
        client.fetchCatalog()
        assertTrue(metaFile.isFile)

        transport.requests.clear()
        transport.handler = { req ->
            if (req.headers["If-None-Match"] == "\"v1\"") {
                metaFile.writeText("{\"corrompido\":true}")
                CdkHttpResponse(304)
            } else {
                ok(validIndex, mapOf("ETag" to "\"v2\""))
            }
        }

        try {
            client.fetchCatalog()
            fail("304 com falha de revalidação do cache deveria lançar exceção sem segundo GET")
        } catch (e: CdkCatalogException) {
            assertFalse(e.hasValidCache)
            assertEquals(CdkCatalogErrorKind.NETWORK, e.kind)
        }
        assertEquals("Não pode disparar segundo GET no mesmo ciclo", 1, transport.requests.size)

        // Na próxima consulta, o ETag inválido foi limpo e If-None-Match é omitido.
        transport.requests.clear()
        val recovered = client.fetchCatalog()
        assertEquals(1, transport.requests.size)
        assertNull(transport.requests.single().headers["If-None-Match"])
        assertFalse(recovered.fromCache)
        assertEquals(1, recovered.document.modules.single().versionCode)

        // Outro cliente apontando para endpoint diferente não reutiliza ETag do endpoint anterior.
        val otherUrl = "https://mirror.example.invalid/catalog.cdkindex"
        transport.requests.clear()
        transport.handler = { ok(validIndex, mapOf("ETag" to "\"mirror-v1\"")) }
        val mirrorClient = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = cacheRoot,
            catalogUrl = otherUrl,
            transport = transport,
        )
        mirrorClient.fetchCatalog()
        assertEquals(1, transport.requests.size)
        assertNull(transport.requests.single().headers["If-None-Match"])
    }

    @Test
    fun legacy131CacheMigratesSafelyWithoutReusingOldEtagOrDeletingBeforeAtomicCommit() {
        val (legacyCat, legacySig) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val (newCat, newSig) = buildCatalogPair(version = "1.2.0", versionCode = 2)
        val cacheRoot = File(tmp.root, "migration_cache")
        val cdkCacheDir = File(cacheRoot, GithubReleaseCatalogClient.CACHE_DIR_NAME).apply { mkdirs() }
        val legacyCatFile = File(cdkCacheDir, "catalog.json").apply { writeBytes(legacyCat) }
        val legacySigFile = File(cdkCacheDir, "catalog.sig").apply { writeBytes(legacySig) }
        val legacyEtagFile = File(cdkCacheDir, "catalog.etag").apply { writeText("\"legacy-etag-131\"") }
        val metaFile = File(cdkCacheDir, GithubReleaseCatalogClient.META_FILE_NAME)

        val transport = RecordingTransport()
        val clock = AtomicLong(50_000L)
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = cacheRoot,
            transport = transport,
            clock = clock::get,
        )

        // Cache legado verificado disponível imediatamente antes de consultar a rede.
        val initialCached = client.cachedCatalogStateOrNull()
        assertNotNull(initialCached)
        assertEquals(1, initialCached!!.document.modules.single().versionCode)
        assertEquals(0L, initialCached.lastSuccessEpochMs)

        // Falha offline retorna o cache legado como stale (ou hasValidCache = true se allowStaleCacheOnError = false)
        // sem enviar ETag antigo e sem apagar catalog.json/catalog.sig.
        transport.handler = { throw IOException("offline") }
        val stale = client.fetchCatalog(allowStaleCacheOnError = true)
        assertEquals(1, transport.requests.size)
        assertNull("ETag do endpoint 1.3.1 nunca pode ser reutilizado", transport.requests.single().headers["If-None-Match"])
        assertTrue(stale.fromCache)
        assertTrue(stale.stale)
        assertEquals(1, stale.document.modules.single().versionCode)
        assertTrue(legacyCatFile.isFile)
        assertTrue(legacySigFile.isFile)

        try {
            client.fetchCatalog(allowStaleCacheOnError = false)
            fail("Offline sem permitir stale deveria lançar CdkCatalogException")
        } catch (e: CdkCatalogException) {
            assertTrue(e.hasValidCache)
            assertEquals(CdkCatalogErrorKind.NETWORK, e.kind)
        }

        // Falha de gravação no disco ao receber novo índice válido: preserva arquivos legados intactos!
        val tmpBlocker = File(cdkCacheDir, "${GithubReleaseCatalogClient.META_FILE_NAME}.tmp").apply { mkdirs() }
        File(tmpBlocker, "lock").writeText("x")
        transport.handler = { ok(wrapIndex(newCat, newSig), mapOf("ETag" to "\"new-etag\"")) }
        try {
            client.fetchCatalog()
            fail("Falha de gravação deveria lançar CdkCatalogException")
        } catch (e: CdkCatalogException) {
            assertTrue(e.hasValidCache)
            assertEquals(CdkCatalogErrorKind.DISK_WRITE, e.kind)
        }
        assertFalse(metaFile.exists())
        assertTrue(legacyCatFile.isFile)
        assertTrue(legacySigFile.isFile)
        assertEquals(1, client.cachedCatalogOrNull()?.modules?.single()?.versionCode)

        // Após liberar a gravação, o commit atômico grava catalog_meta.json e remove os arquivos legados.
        tmpBlocker.deleteRecursively()
        val migrated = client.fetchCatalog()
        assertFalse(migrated.fromCache)
        assertEquals(2, migrated.document.modules.single().versionCode)
        assertEquals(50_000L, migrated.lastSuccessEpochMs)
        assertTrue(metaFile.isFile)
        assertFalse(legacyCatFile.exists())
        assertFalse(legacySigFile.exists())
        assertFalse(legacyEtagFile.exists())

        // Cache legado adulterado sem catalog_meta.json deve ser rejeitado.
        val badLegacyRoot = File(tmp.root, "bad_legacy_cache")
        val badLegacyDir = File(badLegacyRoot, GithubReleaseCatalogClient.CACHE_DIR_NAME).apply { mkdirs() }
        File(badLegacyDir, "catalog.json").writeBytes(legacyCat.copyOf().also { it[0] = 'X'.code.toByte() })
        File(badLegacyDir, "catalog.sig").writeBytes(legacySig)
        val badLegacyClient = GithubReleaseCatalogClient(verifier = verifier, cacheDir = badLegacyRoot, transport = { throw IOException("offline") })
        assertNull(badLegacyClient.cachedCatalogStateOrNull())
    }

    @Test
    fun invalidIndexResponsesAndDiskWriteFailuresNeverOverwritePreviousValidCache() {
        val (validCat, validSig) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val (v2Cat, v2Sig) = buildCatalogPair(version = "2.0.0", versionCode = 2)
        val validCatB64 = Base64.getEncoder().encodeToString(validCat)
        val validSigB64 = Base64.getEncoder().encodeToString(validSig)

        val cacheRoot = File(tmp.root, "preserve_valid_cache")
        val cdkCacheDir = File(cacheRoot, GithubReleaseCatalogClient.CACHE_DIR_NAME)
        val clock = AtomicLong(12_345L)
        val transport = RecordingTransport()
        transport.handler = { ok(wrapIndex(validCat, validSig), mapOf("ETag" to "\"v1\"")) }

        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = cacheRoot,
            transport = transport,
            clock = clock::get,
        )
        client.fetchCatalog()
        assertEquals(12_345L, client.cachedCatalogStateOrNull()?.lastSuccessEpochMs)

        clock.set(99_999L)

        fun assertRejectedPreservingCache(
            expectedKind: CdkCatalogErrorKind,
            responseFactory: () -> CdkHttpResponse,
        ) {
            transport.handler = { responseFactory() }
            try {
                client.fetchCatalog(forceRefresh = true, allowStaleCacheOnError = true)
                fail("Resposta inválida deveria ser rejeitada ($expectedKind)")
            } catch (e: CdkCatalogException) {
                assertTrue("Cache anterior válido deveria estar sinalizado ($expectedKind)", e.hasValidCache)
                assertEquals(expectedKind, e.kind)
            }
            val state = client.cachedCatalogStateOrNull()
            assertNotNull(state)
            assertEquals(1, state!!.document.modules.single().versionCode)
            assertEquals(12_345L, state.lastSuccessEpochMs)
        }

        // 1. Catálogo adulterado após assinatura.
        val tamperedCat = validCat.toString(Charsets.UTF_8).replace("1.0.0", "9.9.9").toByteArray(Charsets.UTF_8)
        assertRejectedPreservingCache(CdkCatalogErrorKind.SIGNATURE) {
            ok(wrapIndex(tamperedCat, validSig))
        }

        // 2. Envelope JSON truncado.
        val fullIndex = wrapIndex(v2Cat, v2Sig)
        assertRejectedPreservingCache(CdkCatalogErrorKind.DECODE) {
            ok(fullIndex.copyOf(fullIndex.size / 2))
        }

        // 3. Base64 truncado (comprimento não múltiplo de 4) e Base64 inválido.
        assertRejectedPreservingCache(CdkCatalogErrorKind.DECODE) {
            ok("""{"format":"CDKIndex","version":1,"catalogBase64":"${validCatB64.dropLast(1)}","signatureBase64":"$validSigB64"}""".toByteArray())
        }
        assertRejectedPreservingCache(CdkCatalogErrorKind.DECODE) {
            ok("""{"format":"CDKIndex","version":1,"catalogBase64":"!!!!","signatureBase64":"$validSigB64"}""".toByteArray())
        }
        assertRejectedPreservingCache(CdkCatalogErrorKind.DECODE) {
            val shortSigB64 = Base64.getEncoder().encodeToString(ByteArray(SIG_BLOB_SIZE - 1))
            ok("""{"format":"CDKIndex","version":1,"catalogBase64":"$validCatB64","signatureBase64":"$shortSigB64"}""".toByteArray())
        }

        // 4. Assinatura Ed25519 incorreta (64 bytes zerados).
        val zeroSig = encodeSignatureBlob(computeKeyId(publicKey), ByteArray(64))
        assertRejectedPreservingCache(CdkCatalogErrorKind.SIGNATURE) {
            ok(wrapIndex(v2Cat, zeroSig))
        }

        // 5. keyId desconhecido (outra chave Ed25519).
        val untrustedPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val untrustedPub = untrustedPair.public.encoded.let { it.copyOfRange(it.size - 32, it.size) }
        val untrustedSig = encodeSignatureBlob(computeKeyId(untrustedPub), sign(v2Cat, untrustedPair.private))
        assertRejectedPreservingCache(CdkCatalogErrorKind.SIGNATURE) {
            ok(wrapIndex(v2Cat, untrustedSig))
        }

        // 6. format incorreto ou não-string.
        assertRejectedPreservingCache(CdkCatalogErrorKind.SCHEMA) {
            ok("""{"format":"OtherIndex","version":1,"catalogBase64":"$validCatB64","signatureBase64":"$validSigB64"}""".toByteArray())
        }
        assertRejectedPreservingCache(CdkCatalogErrorKind.SCHEMA) {
            ok("""{"format":1,"version":1,"catalogBase64":"$validCatB64","signatureBase64":"$validSigB64"}""".toByteArray())
        }

        // 7. version incompatível ou tipo primitivo errado (string, float, boolean).
        for (badVersion in listOf("2", "0", "\"1\"", "1.0", "true")) {
            assertRejectedPreservingCache(CdkCatalogErrorKind.SCHEMA) {
                ok("""{"format":"CDKIndex","version":$badVersion,"catalogBase64":"$validCatB64","signatureBase64":"$validSigB64"}""".toByteArray())
            }
        }

        // 8. Campos obrigatórios ausentes ou campo desconhecido extra.
        assertRejectedPreservingCache(CdkCatalogErrorKind.SCHEMA) {
            ok("""{"version":1,"catalogBase64":"$validCatB64","signatureBase64":"$validSigB64"}""".toByteArray())
        }
        assertRejectedPreservingCache(CdkCatalogErrorKind.SCHEMA) {
            ok("""{"format":"CDKIndex","catalogBase64":"$validCatB64","signatureBase64":"$validSigB64"}""".toByteArray())
        }
        assertRejectedPreservingCache(CdkCatalogErrorKind.SCHEMA) {
            ok("""{"format":"CDKIndex","version":1,"signatureBase64":"$validSigB64"}""".toByteArray())
        }
        assertRejectedPreservingCache(CdkCatalogErrorKind.SCHEMA) {
            ok("""{"format":"CDKIndex","version":1,"catalogBase64":"$validCatB64"}""".toByteArray())
        }
        assertRejectedPreservingCache(CdkCatalogErrorKind.SCHEMA) {
            ok("""{"format":"CDKIndex","version":1,"catalogBase64":"$validCatB64","signatureBase64":"$validSigB64","extra":1}""".toByteArray())
        }

        // 9. schemaVersion do catálogo incompatível (mesmo assinado por chave confiável).
        val (unsupportedSchemaCat, unsupportedSchemaSig) = buildCatalogPair(schemaVersion = 2)
        assertRejectedPreservingCache(CdkCatalogErrorKind.SCHEMA) {
            ok(wrapIndex(unsupportedSchemaCat, unsupportedSchemaSig))
        }

        // 10. Acima de MAX_INDEX_BYTES (Content-Length e fluxo) e catalogBytes > MAX_CATALOG_BYTES.
        assertRejectedPreservingCache(CdkCatalogErrorKind.DECODE) {
            CdkHttpResponse(
                code = 200,
                body = ByteArrayInputStream(ByteArray(16)),
                contentLength = GithubReleaseCatalogClient.MAX_INDEX_BYTES + 1L,
            )
        }
        assertRejectedPreservingCache(CdkCatalogErrorKind.DECODE) {
            val endless = object : InputStream() {
                private var remaining = GithubReleaseCatalogClient.MAX_INDEX_BYTES + 1024L
                override fun read(): Int = if (remaining-- > 0) 'a'.code else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining <= 0L) return -1
                    val count = minOf(len.toLong(), remaining).toInt()
                    b.fill('a'.code.toByte(), off, off + count)
                    remaining -= count
                    return count
                }
            }
            CdkHttpResponse(code = 200, body = endless, contentLength = -1L)
        }
        val hugeCatalogB64 = Base64.getEncoder().encodeToString(ByteArray(MAX_CATALOG_BYTES + 1) { ' '.code.toByte() })
        assertRejectedPreservingCache(CdkCatalogErrorKind.DECODE) {
            ok("""{"format":"CDKIndex","version":1,"catalogBase64":"$hugeCatalogB64","signatureBase64":"$validSigB64"}""".toByteArray())
        }

        // 11. Falha de escrita no disco durante atualização válida.
        val blocker = File(cdkCacheDir, "${GithubReleaseCatalogClient.META_FILE_NAME}.tmp").apply { mkdirs() }
        File(blocker, "keep").writeText("1")
        try {
            assertRejectedPreservingCache(CdkCatalogErrorKind.DISK_WRITE) {
                ok(wrapIndex(v2Cat, v2Sig), mapOf("ETag" to "\"v2\""))
            }
        } finally {
            blocker.deleteRecursively()
        }
    }

    @Test
    fun singleFlightDeduplicatesConcurrentCallersAndAppliesPerCallerStalePolicy() {
        val (catV1, sigV1) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val indexBytes = wrapIndex(catV1, sigV1)
        val enteredNetwork = CountDownLatch(1)
        val releaseNetwork = CountDownLatch(1)
        val httpCalls = AtomicInteger(0)

        val transport = CdkHttpTransport {
            httpCalls.incrementAndGet()
            enteredNetwork.countDown()
            assertTrue(releaseNetwork.await(5, TimeUnit.SECONDS))
            ok(indexBytes, mapOf("ETag" to "\"sf-v1\""))
        }

        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = File(tmp.root, "single_flight_cache"),
            transport = transport,
            clock = { 77_000L },
        )

        val pool = Executors.newFixedThreadPool(6)
        try {
            val f1 = pool.submit(Callable { client.fetchCatalog(allowStaleCacheOnError = false) })
            assertTrue("Primeira chamada deve entrar no transporte sem reter lock global", enteredNetwork.await(5, TimeUnit.SECONDS))
            val followers = (1..5).map { idx ->
                pool.submit(Callable { client.fetchCatalog(allowStaleCacheOnError = idx % 2 == 0) })
            }
            Thread.sleep(50)
            releaseNetwork.countDown()

            val allResults = (listOf(f1) + followers).map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, httpCalls.get())
            assertTrue(allResults.all { !it.fromCache && it.document.modules.single().versionCode == 1 })

            // Segunda rodada: falha de rede concorrente onde metade aceita stale e metade exige erro.
            val enteredFail = CountDownLatch(1)
            val releaseFail = CountDownLatch(1)
            val failCalls = AtomicInteger(0)
            val offlineClient = GithubReleaseCatalogClient(
                verifier = verifier,
                cacheDir = File(tmp.root, "single_flight_cache"),
                transport = {
                    failCalls.incrementAndGet()
                    enteredFail.countDown()
                    assertTrue(releaseFail.await(5, TimeUnit.SECONDS))
                    throw IOException("rede indisponível")
                },
                clock = { 88_000L },
            )

            val strictFirst = pool.submit(Callable {
                runCatching { offlineClient.fetchCatalog(allowStaleCacheOnError = false) }
            })
            assertTrue(enteredFail.await(5, TimeUnit.SECONDS))
            val staleCallers = (1..3).map {
                pool.submit(Callable { offlineClient.fetchCatalog(allowStaleCacheOnError = true) })
            }
            val strictFollowers = (1..2).map {
                pool.submit(Callable {
                    runCatching { offlineClient.fetchCatalog(allowStaleCacheOnError = false) }
                })
            }
            Thread.sleep(50)
            releaseFail.countDown()

            val staleResults = staleCallers.map { it.get(5, TimeUnit.SECONDS) }
            val strictResults = (listOf(strictFirst) + strictFollowers).map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, failCalls.get())
            assertTrue(staleResults.all { it.fromCache && it.stale && it.lastSuccessEpochMs == 77_000L })
            assertTrue(
                strictResults.all { outcome ->
                    val err = outcome.exceptionOrNull() as? CdkCatalogException
                    err != null && err.hasValidCache && err.kind == CdkCatalogErrorKind.NETWORK
                },
            )
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun offlineAfterRestartServesVerifiedPersistedCacheAndRecoversWhenOnline() {
        val (catV1, sigV1) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val sharedCacheDir = File(tmp.root, "restart_cache")

        val clientBeforeRestart = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = sharedCacheDir,
            transport = { ok(wrapIndex(catV1, sigV1), mapOf("ETag" to "\"restart-v1\"")) },
            clock = { 7_777L },
        )
        val online = clientBeforeRestart.fetchCatalog()
        assertFalse(online.fromCache)
        assertEquals(7_777L, online.lastSuccessEpochMs)

        // Simula reinício frio do app sem conexão.
        val offlineTransport = RecordingTransport().apply {
            handler = { throw IOException("sem internet") }
        }
        val clientAfterRestart = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = sharedCacheDir,
            transport = offlineTransport,
            clock = { 8_888L },
        )
        val cachedState = clientAfterRestart.cachedCatalogStateOrNull()
        assertNotNull(cachedState)
        assertEquals(7_777L, cachedState!!.lastSuccessEpochMs)
        assertEquals(GithubReleaseCatalogClient.DEFAULT_CATALOG_URL, cachedState.endpointUrl)
        assertEquals(1, cachedState.document.modules.single().versionCode)

        val offlineFetch = clientAfterRestart.fetchCatalog(allowStaleCacheOnError = true)
        assertTrue(offlineFetch.fromCache)
        assertTrue(offlineFetch.stale)
        assertEquals(7_777L, offlineFetch.lastSuccessEpochMs)

        // Quando a conexão volta, envia o ETag persistido e atualiza lastSuccessEpochMs em 304.
        offlineTransport.requests.clear()
        offlineTransport.handler = { req ->
            assertEquals("\"restart-v1\"", req.headers["If-None-Match"])
            CdkHttpResponse(304)
        }
        val recovered = clientAfterRestart.fetchCatalog()
        assertTrue(recovered.fromCache)
        assertFalse(recovered.stale)
        assertEquals(8_888L, recovered.lastSuccessEpochMs)
    }

    @Test
    fun antiDowngradeBlocksOlderVersionAcrossAllInstallEntryPoints() {
        val modulesRoot = File(tmp.root, "anti_downgrade/modules")
        val stagingRoot = File(tmp.root, "anti_downgrade/staging")
        val installer = CdkModuleInstaller(
            context = context,
            verifier = verifier,
            modulesRootDir = modulesRoot,
            stagingRootDir = stagingRoot,
        )
        val registry = CdkModuleRegistry(
            context = context,
            installer = installer,
            verifier = verifier,
            hostClassLoader = javaClass.classLoader!!,
            dexLoaderFactory = { _, parent -> ScopedFixtureLoader(parent, javaClass.classLoader!!, fixtureClassNames) },
            initialDisabledStateReady = true,
        )

        val v1Bytes = buildCdkArchive(version = "1.0.0", versionCode = 1)
        val v2Bytes = buildCdkArchive(version = "2.0.0", versionCode = 2)
        val v1File = File(tmp.root, "fixture-v1.cdk").apply { writeBytes(v1Bytes) }
        val v2File = File(tmp.root, "fixture-v2.cdk").apply { writeBytes(v2Bytes) }

        registry.installFromFile(v2File)
        assertEquals(2, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)

        for (attempt in listOf<() -> Unit>(
            { installer.install(v1File) },
            { installer.installFromFile(v1File) },
            { installer.installFromStream(ByteArrayInputStream(v1Bytes), "fixture-v1.cdk") },
            { registry.install(v1File) },
            { registry.installFromFile(v1File) },
            { registry.installFromStream(ByteArrayInputStream(v1Bytes), "fixture-v1.cdk") },
        )) {
            try {
                attempt()
                fail("Downgrade de módulo deveria lançar CdkSecurityException")
            } catch (e: CdkSecurityException) {
                assertEquals("A atualização precisa de uma versão mais recente", e.message)
            }
        }
        assertEquals(2, installer.readCurrentRecord("fixture-module")?.manifest?.versionCode)
    }

    @Test
    fun disableAndEnableOfflinePreserveInstallPreventAutoEnableOnUpdateAndPersistPreferences() = runBlocking {
        val modulesRoot = File(tmp.root, "disable_flow/modules")
        val stagingRoot = File(tmp.root, "disable_flow/staging")
        val installer = CdkModuleInstaller(
            context = context,
            verifier = verifier,
            modulesRootDir = modulesRoot,
            stagingRootDir = stagingRoot,
        )
        val dexLoaderCalls = AtomicInteger(0)
        fun createRegistry() = CdkModuleRegistry(
            context = context,
            installer = installer,
            verifier = verifier,
            hostClassLoader = javaClass.classLoader!!,
            dexLoaderFactory = { _, parent ->
                dexLoaderCalls.incrementAndGet()
                ScopedFixtureLoader(parent, javaClass.classLoader!!, fixtureClassNames)
            },
        )

        val v1File = File(tmp.root, "disable-v1.cdk").apply {
            writeBytes(buildCdkArchive(version = "1.0.0", versionCode = 1))
        }
        val v2File = File(tmp.root, "disable-v2.cdk").apply {
            writeBytes(buildCdkArchive(version = "2.0.0", versionCode = 2))
        }
        val tamperedV3File = File(tmp.root, "disable-v3-tampered.cdk").apply {
            writeBytes(buildCdkArchive(version = "3.0.0", versionCode = 3, tamperDexAfterSigning = true))
        }

        val registry = createRegistry()
        assertFalse("Cold-start deve iniciar com barreira ativa", registry.isDisabledStateReady.value)
        val v1Record = registry.installFromFile(v1File)
        assertNull(
            "Resolução de extensão deve ficar bloqueada antes de syncDisabledModules",
            registry.findInstalledForExtension(".fixt"),
        )
        try {
            registry.loadModule("fixture-module")
            fail("Carga de módulo deve ficar bloqueada antes de syncDisabledModules")
        } catch (_: IllegalStateException) {
        }

        registry.syncDisabledModules(emptySet())
        assertTrue(registry.isDisabledStateReady.value)
        assertEquals("fixture-module", registry.findInstalledForExtension(".fixt")?.manifest?.id)
        registry.loadModule("fixture-module")
        assertTrue(registry.isLoaded("fixture-module"))
        assertEquals(1, dexLoaderCalls.get())

        registry.disableModule("fixture-module")
        assertEquals("true", System.getProperty("cdk.fixture.unloaded"))
        assertFalse(registry.isLoaded("fixture-module"))
        assertTrue(registry.isDisabled("fixture-module"))
        assertEquals(setOf("fixture-module"), registry.disabledModuleIds.value)
        assertTrue("Arquivos instalados devem permanecer no disco", File(v1Record.installDirPath).isDirectory)
        assertNotNull(installer.readCurrentRecord("fixture-module"))
        assertEquals(listOf("fixture-module"), registry.installedModules.value.map { it.manifest.id })
        assertNull(registry.findInstalledForExtension(".fixt"))

        try {
            registry.loadModule("fixture-module")
            fail("Módulo desativado não pode ser carregado")
        } catch (e: IllegalStateException) {
            assertEquals("Módulo desativado: fixture-module", e.message)
        }

        // Persistência e migração de preferências 1.3.1 -> 1.4.0.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dsFile = File(tmp.root, "disable_prefs.preferences_pb")
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
            val store = DataStorePkgPreferencesStore(dataStore, scope)

            // Defaults seguros ao migrar da 1.3.1 (chaves ausentes).
            val migratedDefaults = store.awaitLoadedPreferences()
            assertTrue(store.isLoaded.value)
            assertEquals(AppPreferences().disabledModuleIds, migratedDefaults.disabledModuleIds)
            assertNull(migratedDefaults.lastNotifiedAppVersion)
            assertTrue(migratedDefaults.notifiedModuleUpdates.isEmpty())
            assertNull(migratedDefaults.lastSaveLibraryUriOrPath)

            for (candidateStore in listOf(InMemoryPkgPreferencesStore(), store)) {
                assertTrue(candidateStore.isLoaded.value)
                candidateStore.awaitInitialLoad()
                candidateStore.updatePreferences { prefs ->
                    prefs.copy(
                        disabledModuleIds = setOf("fixture-module"),
                        lastNotifiedAppVersion = "  1.4.0  ",
                        notifiedModuleUpdates = setOf("  fixture-module:2  ", "   "),
                        lastSaveLibraryUriOrPath = "  content://saf/tree/saves  ",
                    )
                }
            }

            val reloadedStore = DataStorePkgPreferencesStore(dataStore, scope)
            reloadedStore.awaitInitialLoad()
            assertTrue(reloadedStore.isLoaded.value)
            val savedPrefs = withTimeout(2_000L) {
                reloadedStore.preferences.first { it.disabledModuleIds.isNotEmpty() }
            }
            assertEquals(setOf("fixture-module"), savedPrefs.disabledModuleIds)
            assertEquals("1.4.0", savedPrefs.lastNotifiedAppVersion)
            assertEquals(setOf("fixture-module:2"), savedPrefs.notifiedModuleUpdates)
            assertEquals("content://saf/tree/saves", savedPrefs.lastSaveLibraryUriOrPath)

            // A3: No reinício frio, carga e resolução por extensão ficam bloqueadas ANTES de syncDisabledModules,
            // funcionam após sincronizar estado habilitado, e descarregam se sincronizar como desativado.
            val coldEnabledRegistry = createRegistry()
            coldEnabledRegistry.refreshInstalled()
            assertFalse(coldEnabledRegistry.isDisabledStateReady.value)
            assertNull(coldEnabledRegistry.findInstalledForExtension(".fixt"))
            try {
                coldEnabledRegistry.loadModule("fixture-module")
                fail("loadModule deveria falhar antes de syncDisabledModules")
            } catch (_: IllegalStateException) {
            }
            val waiter = async { coldEnabledRegistry.awaitDisabledStateReady() }
            coldEnabledRegistry.syncDisabledModules(emptySet())
            withTimeout(2_000L) { waiter.await() }
            assertTrue(coldEnabledRegistry.isDisabledStateReady.value)
            assertEquals("fixture-module", coldEnabledRegistry.findInstalledForExtension(".fixt")?.manifest?.id)
            assertEquals("fixture-module", coldEnabledRegistry.loadModule("fixture-module").id)
            assertTrue(coldEnabledRegistry.isLoaded("fixture-module"))
            System.clearProperty("cdk.fixture.unloaded")
            coldEnabledRegistry.syncDisabledModules(savedPrefs.disabledModuleIds)
            assertEquals("true", System.getProperty("cdk.fixture.unloaded"))
            assertFalse(coldEnabledRegistry.isLoaded("fixture-module"))
            assertTrue(coldEnabledRegistry.isDisabled("fixture-module"))

            // Reinício frio aplicando diretamente as preferências salvas (módulo desativado).
            val restartedRegistry = createRegistry()
            restartedRegistry.refreshInstalled()
            assertNull(restartedRegistry.findInstalledForExtension(".fixt"))
            try {
                restartedRegistry.loadModule("fixture-module")
                fail("loadModule deveria estar bloqueado antes de syncDisabledModules")
            } catch (_: IllegalStateException) {
            }
            restartedRegistry.syncDisabledModules(savedPrefs.disabledModuleIds)
            assertTrue(restartedRegistry.isDisabledStateReady.value)
            assertFalse(restartedRegistry.isLoaded("fixture-module"))
            assertTrue(restartedRegistry.isDisabled("fixture-module"))

            // A1: Atualizar módulo desativado valida assinatura/identidade/API/DEX estaticamente SEM
            // criar classloader, instanciar o módulo ou chamar onUnload(), mantendo-o desativado.
            dexLoaderCalls.set(0)
            System.clearProperty("cdk.fixture.unloaded")
            try {
                restartedRegistry.installFromFile(tamperedV3File)
                fail("Pacote adulterado deveria ser recusado estaticamente mesmo desativado")
            } catch (_: CdkSecurityException) {
            }
            assertEquals(0, dexLoaderCalls.get())

            val v2Record = restartedRegistry.installFromFile(v2File)
            assertEquals("Zero chamadas à fábrica de classloader durante update desativado", 0, dexLoaderCalls.get())
            assertNull("onUnload() não pode ser chamado em update desativado", System.getProperty("cdk.fixture.unloaded"))
            assertEquals(2, v2Record.manifest.versionCode)
            assertEquals(2, restartedRegistry.installedModules.value.single().manifest.versionCode)
            assertTrue(restartedRegistry.isDisabled("fixture-module"))
            assertFalse(restartedRegistry.isLoaded("fixture-module"))
            assertNull(restartedRegistry.findInstalledForExtension(".fixt"))
            try {
                restartedRegistry.loadModule("fixture-module")
                fail("Módulo atualizado deveria continuar desativado")
            } catch (_: IllegalStateException) {
            }

            // Reativação offline exige pacote íntegro; adulteração mantém desativado.
            val sigFile = File(v2Record.installDirPath, CdkModuleInstaller.SIGNATURE_FILE)
            val validSigBytes = sigFile.readBytes()
            sigFile.writeBytes(ByteArray(validSigBytes.size) { 0 })
            try {
                restartedRegistry.enableModule("fixture-module")
                fail("Reativação deveria recusar assinatura adulterada")
            } catch (_: CdkSecurityException) {
            }
            assertTrue(restartedRegistry.isDisabled("fixture-module"))

            // Restaurada a integridade, reativa offline sem rede e volta a responder extensões e carga.
            sigFile.writeBytes(validSigBytes)
            val reenabled = restartedRegistry.enableModule("fixture-module")
            assertEquals(2, reenabled.manifest.versionCode)
            assertFalse(restartedRegistry.isDisabled("fixture-module"))
            assertTrue(restartedRegistry.disabledModuleIds.value.isEmpty())
            assertEquals(2, restartedRegistry.findInstalledForExtension(".fixt")?.manifest?.versionCode)
            assertEquals("fixture-module", restartedRegistry.loadModule("fixture-module").id)
            assertEquals(1, dexLoaderCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun preferencesStoreStartupBarrierWaitsForFirstValidReadAndPreservesDisabledModulesOnReadError() = runBlocking {
        val inMemory = InMemoryPkgPreferencesStore()
        assertTrue(inMemory.isLoaded.value)
        inMemory.awaitInitialLoad()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val firstReadGate = CompletableDeferred<Preferences>()
            val failSubsequentReads = AtomicInteger(0)
            val disabledKey = stringPreferencesKey("disabled_module_ids")
            val initialRaw = preferencesOf(disabledKey to """["fixture-module"]""")

            val gatedDataStore = object : DataStore<Preferences> {
                override val data = flow {
                    val firstSnapshot = firstReadGate.await()
                    emit(firstSnapshot)
                    if (failSubsequentReads.incrementAndGet() >= 1) {
                        throw IOException("erro transitório de leitura após carga inicial")
                    }
                }

                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                    transform(initialRaw)
            }

            val store = DataStorePkgPreferencesStore(gatedDataStore, scope)
            assertFalse("DataStorePkgPreferencesStore deve iniciar com isLoaded = false", store.isLoaded.value)

            val loadAwaiter = async { store.awaitInitialLoad() }
            assertFalse(loadAwaiter.isCompleted)

            firstReadGate.complete(initialRaw)
            withTimeout(2_000L) { loadAwaiter.await() }
            assertTrue(store.isLoaded.value)
            assertEquals(setOf("fixture-module"), store.preferences.value.disabledModuleIds)
            assertEquals(setOf("fixture-module"), store.awaitLoadedPreferences().disabledModuleIds)

            // Cold-start com falha permanente de leitura mantém isLoaded = false.
            val alwaysFailingStore = DataStorePkgPreferencesStore(
                dataStore = object : DataStore<Preferences> {
                    override val data = flow<Preferences> { throw IOException("falha no boot frio") }
                    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                        error("somente leitura")
                },
                scope = scope,
                initialRetryDelayMs = 15L,
                maxRetryDelayMs = 60L,
            )
            withTimeout(2_000L) { alwaysFailingStore.loadError.first { it is IOException } }
            assertFalse(alwaysFailingStore.isLoaded.value)

            // M-02: Falhas transitórias consecutivas no boot frio se recuperam com backoff progressivo e destravam awaitInitialLoad().
            val transientAttempts = AtomicInteger(0)
            val recoveringStore = DataStorePkgPreferencesStore(
                dataStore = object : DataStore<Preferences> {
                    override val data = flow {
                        val attempt = transientAttempts.incrementAndGet()
                        if (attempt <= 3) {
                            throw IOException("falha transitória #$attempt")
                        }
                        emit(initialRaw)
                    }

                    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                        transform(initialRaw)
                },
                scope = scope,
                initialRetryDelayMs = 10L,
                maxRetryDelayMs = 80L,
            )
            val recoveredPrefs = withTimeout(3_000L) { recoveringStore.awaitLoadedPreferences() }
            assertTrue("Deve ter retentado após 3 falhas consecutivas", transientAttempts.get() >= 4)
            assertTrue(recoveringStore.isLoaded.value)
            assertNull(recoveringStore.loadError.value)
            assertEquals(setOf("fixture-module"), recoveredPrefs.disabledModuleIds)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun corruptDataStoreFileAndMalformedDisabledModuleIdsKeepBarrierLockedOrPreserveLastValidSet() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val disabledKey = stringPreferencesKey("disabled_module_ids")

            // 1. Arquivo .preferences_pb corrompido no disco NUNCA pode ser trocado por emptyPreferences() nem destravar isLoaded!
            val corruptFile = File(tmp.root, "corrupt_prefs.preferences_pb").apply {
                writeBytes(byteArrayOf(0xFF.toByte(), 0x00, 0x7F, 0x42, 0x19))
            }
            val corruptDs = createPkgPreferencesDataStore(scope) { corruptFile }
            val corruptStore = DataStorePkgPreferencesStore(
                dataStore = corruptDs,
                scope = scope,
                initialRetryDelayMs = 15L,
                maxRetryDelayMs = 60L,
            )
            val fileErr = withTimeout(2_000L) { corruptStore.loadError.first { it != null } }
            assertTrue("Deve sinalizar erro de corrupção", fileErr is IOException)
            assertFalse("isLoaded deve permanecer false quando o arquivo DataStore está corrompido", corruptStore.isLoaded.value)
            assertEquals("Arquivo corrompido não pode ser sobrescrito por emptyPreferences()", 5L, corruptFile.length())
            assertNull(withTimeoutOrNull(80L) { corruptStore.awaitInitialLoad() })

            // 2. JSON malformado em disabled_module_ids no boot frio mantém isLoaded = false e erro explícito.
            for (badJson in listOf("{malformed", "", "   ", "[123]", "null", "[\"\"]")) {
                val malformedStore = DataStorePkgPreferencesStore(
                    dataStore = object : DataStore<Preferences> {
                        override val data = flow { emit(preferencesOf(disabledKey to badJson)) }
                        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                            transform(preferencesOf(disabledKey to badJson))
                    },
                    scope = scope,
                )
                val decodeErr = withTimeout(2_000L) { malformedStore.loadError.first { it != null } }
                assertTrue("Esperado PreferencesCorruptionException para '$badJson'", decodeErr is PreferencesCorruptionException)
                assertFalse("JSON inválido nunca pode destravar isLoaded ('$badJson')", malformedStore.isLoaded.value)
            }

            // 3. Se já carregou snapshot válido antes, JSON malformado ou CorruptionException subsequente preserva o último disabledModuleIds válido!
            val upstream = MutableStateFlow(preferencesOf(disabledKey to """["mod-alpha","mod-beta"]"""))
            val throwCorruptionAfter = AtomicInteger(0)
            val statefulDs = object : DataStore<Preferences> {
                override val data = flow {
                    upstream.collect { snap ->
                        if (throwCorruptionAfter.get() > 0) {
                            throw CorruptionException("protobuf corrompido em runtime")
                        }
                        emit(snap)
                    }
                }

                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    val next = transform(upstream.value)
                    upstream.value = next
                    return next
                }
            }
            val liveStore = DataStorePkgPreferencesStore(
                dataStore = statefulDs,
                scope = scope,
                initialRetryDelayMs = 15L,
                maxRetryDelayMs = 60L,
            )
            assertEquals(setOf("mod-alpha", "mod-beta"), withTimeout(2_000L) { liveStore.awaitLoadedPreferences().disabledModuleIds })
            assertNull(liveStore.loadError.value)

            upstream.value = preferencesOf(disabledKey to "{json-quebrado")
            withTimeout(2_000L) { liveStore.loadError.first { it is PreferencesCorruptionException } }
            assertEquals(
                "JSON malformado subsequente nunca pode zerar disabledModuleIds já carregado",
                setOf("mod-alpha", "mod-beta"),
                liveStore.preferences.value.disabledModuleIds,
            )

            throwCorruptionAfter.set(1)
            upstream.value = preferencesOf(disabledKey to """["outro"]""")
            withTimeout(2_000L) { liveStore.loadError.first { it is CorruptionException } }
            assertEquals(
                "CorruptionException subsequente deve preservar último disabledModuleIds válido",
                setOf("mod-alpha", "mod-beta"),
                liveStore.preferences.value.disabledModuleIds,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun monotonicWriteSequencePreventsStaleReadFromOverwritingNewerDisabledModuleWrite() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val disabledKey = stringPreferencesKey("disabled_module_ids")
            val telemetryKey = stringPreferencesKey("performance_telemetry")
            val staleReadEntered = CompletableDeferred<Unit>()
            val releaseStaleRead = CompletableDeferred<Unit>()
            val interceptNextRead = AtomicInteger(0)

            var committedPrefs: Preferences = preferencesOf(telemetryKey to """{"v":1}""")
            val stateLock = Any()

            val racingDs = object : DataStore<Preferences> {
                override val data = flow {
                    val snap = synchronized(stateLock) { committedPrefs }
                    if (interceptNextRead.compareAndSet(1, 2)) {
                        staleReadEntered.complete(Unit)
                        releaseStaleRead.await()
                    }
                    emit(snap)
                }

                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    val updated = transform(synchronized(stateLock) { committedPrefs })
                    synchronized(stateLock) { committedPrefs = updated }
                    return updated
                }
            }

            val store = DataStorePkgPreferencesStore(racingDs, scope)
            withTimeout(2_000L) { store.awaitInitialLoad() }
            assertTrue(store.preferences.value.disabledModuleIds.isEmpty())

            // Inicia leitura lenta (captura snapshot antigo sem módulos desativados) e pausa antes de aplicar em memória.
            interceptNextRead.set(1)
            val staleTelemetryDeferred = async { store.readTelemetryJson() }
            withTimeout(2_000L) { staleReadEntered.await() }

            // Escrita mais nova desativa "fixture-module" enquanto a leitura antiga está suspensa.
            store.updatePreferences { it.copy(disabledModuleIds = setOf("fixture-module")) }
            assertEquals(setOf("fixture-module"), store.preferences.value.disabledModuleIds)

            // Libera a leitura antiga: ela NUNCA pode sobrescrever o disabledModuleIds mais recente em memória!
            releaseStaleRead.complete(Unit)
            assertEquals("""{"v":1}""", withTimeout(2_000L) { staleTelemetryDeferred.await() })
            assertEquals(
                "Leitura obsoleta retomando após escrita de desativação não pode reativar o módulo em memória",
                setOf("fixture-module"),
                store.preferences.value.disabledModuleIds,
            )

            // Também verifica coletor de dataStore.data entregando snapshot mais antigo (seq 1) após escrita seq 2.
            val collectorStaleEntered = CompletableDeferred<Unit>()
            val collectorStaleRelease = CompletableDeferred<Unit>()
            val collectorTrigger = MutableStateFlow(0)
            var ds2Prefs: Preferences = preferencesOf(disabledKey to """["mod-1"]""")
            val collectorRacingDs = object : DataStore<Preferences> {
                override val data = flow {
                    collectorTrigger.collect { step ->
                        val snap = synchronized(stateLock) { ds2Prefs }
                        if (step == 1) {
                            collectorStaleEntered.complete(Unit)
                            collectorStaleRelease.await()
                        }
                        emit(snap)
                    }
                }

                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    val updated = transform(synchronized(stateLock) { ds2Prefs })
                    synchronized(stateLock) { ds2Prefs = updated }
                    return updated
                }
            }
            val store2 = DataStorePkgPreferencesStore(collectorRacingDs, scope)
            assertEquals(setOf("mod-1"), withTimeout(2_000L) { store2.awaitLoadedPreferences().disabledModuleIds })

            // Captura emissão antiga (mod-1, seq=0) no coletor e pausa antes de emit().
            collectorTrigger.value = 1
            withTimeout(2_000L) { collectorStaleEntered.await() }

            // Grava desativação mais nova (mod-1 + mod-2, seq=1).
            store2.updatePreferences { it.copy(disabledModuleIds = setOf("mod-1", "mod-2")) }
            assertEquals(setOf("mod-1", "mod-2"), store2.preferences.value.disabledModuleIds)

            // Libera a emissão antiga do coletor: o contador monotônico descarta o snapshot obsoleto!
            collectorStaleRelease.complete(Unit)
            Thread.sleep(40)
            assertEquals(
                "Coletor retomando com snapshot antigo não pode sobrescrever escrita mais recente",
                setOf("mod-1", "mod-2"),
                store2.preferences.value.disabledModuleIds,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun http302OnIndexReturnsErrorWithSingleGetWhileModuleDownloadStillFollowsHttpsRedirects() {
        val moduleBytes = buildCdkArchive()
        val hopUrls = Collections.synchronizedList(mutableListOf<String>())
        val hopAuthHeaders = Collections.synchronizedList(mutableListOf<String?>())

        val transport = HttpUrlConnectionTransport(
            connectTimeoutMs = 5_000,
            readTimeoutMs = 5_000,
            maxRedirects = 3,
            hopExecutor = { url, headers ->
                val urlStr = url.toString()
                hopUrls += urlStr
                hopAuthHeaders += headers["Authorization"]
                when (urlStr) {
                    GithubReleaseCatalogClient.DEFAULT_CATALOG_URL -> CdkHttpResponse(
                        code = 302,
                        headers = mapOf("location" to "https://cdn.example.invalid/catalog.cdkindex"),
                    )
                    "https://github.com/rorati/celldroidkit-modules/releases/download/v1.0.0/fixture-1.0.0.cdk" ->
                        CdkHttpResponse(
                            code = 302,
                            headers = mapOf("location" to "https://objects.githubusercontent.com/asset/fixture-1.0.0.cdk"),
                        )
                    "https://objects.githubusercontent.com/asset/fixture-1.0.0.cdk" -> ok(moduleBytes)
                    else -> CdkHttpResponse(404)
                }
            },
        )

        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = File(tmp.root, "redirect_index_cache"),
            transport = transport,
        )

        try {
            client.fetchCatalog(bearerToken = "tok-123", allowStaleCacheOnError = false)
            fail("HTTP 302 no índice deveria falhar sem seguir redirecionamento")
        } catch (e: CdkCatalogException) {
            assertEquals(CdkCatalogErrorKind.NETWORK, e.kind)
        }
        assertEquals("Consulta do índice nunca pode realizar mais de 1 GET", 1, hopUrls.size)
        assertFalse("CdkHttpRequest deve ter followRedirects = false por padrão", CdkHttpRequest("https://example.com").followRedirects)

        // Consulta da API de metadados de release privada também não segue redirecionamentos (followRedirects = false).
        val privateAssetsRedirectClient = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = File(tmp.root, "redirect_api_assets_cache"),
            transport = HttpUrlConnectionTransport(
                connectTimeoutMs = 5_000,
                readTimeoutMs = 5_000,
                maxRedirects = 3,
                hopExecutor = { url, _ ->
                    val u = url.toString()
                    hopUrls += u
                    when (u) {
                        "https://github.com/rorati/celldroidkit-modules/releases/latest/download/fixture-1.0.0.cdk" ->
                            CdkHttpResponse(404)
                        "https://api.github.com/repos/rorati/celldroidkit-modules/releases/latest" ->
                            CdkHttpResponse(302, headers = mapOf("location" to "https://evil.example.invalid/releases"))
                        else -> CdkHttpResponse(404)
                    }
                },
            ),
        )
        hopUrls.clear()
        val privateLatestEntry = CdkCatalogEntry(
            id = "fixture-module",
            version = "1.0.0",
            versionCode = 1,
            minApiVersion = 1,
            maxApiVersion = CELLDROID_MODULE_API_VERSION,
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            downloadUrl = "https://github.com/rorati/celldroidkit-modules/releases/latest/download/fixture-1.0.0.cdk",
            sha256 = sha256Hex(moduleBytes),
            sizeBytes = moduleBytes.size.toLong(),
        )
        try {
            privateAssetsRedirectClient.downloadModule(
                entry = privateLatestEntry,
                bearerToken = "tok-123",
                targetFile = File(tmp.root, "redirect_api/out.cdk"),
            )
            fail("Redirecionamento em fetchGithubReleaseAssets deveria ser recusado")
        } catch (_: IOException) {
        }
        assertFalse("Nunca pode seguir redirect da API de metadados", hopUrls.any { it.contains("evil.example.invalid") })

        // Download explícito de módulo .cdk continua seguindo redirecionamento HTTPS e removendo Authorization entre hosts.
        hopUrls.clear()
        hopAuthHeaders.clear()
        val entry = CdkCatalogEntry(
            id = "fixture-module",
            version = "1.0.0",
            versionCode = 1,
            minApiVersion = 1,
            maxApiVersion = CELLDROID_MODULE_API_VERSION,
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            downloadUrl = "https://github.com/rorati/celldroidkit-modules/releases/download/v1.0.0/fixture-1.0.0.cdk",
            sha256 = sha256Hex(moduleBytes),
            sizeBytes = moduleBytes.size.toLong(),
        )
        val outFile = File(tmp.root, "redirect_dl/fixture.cdk")
        client.downloadModule(entry, bearerToken = "tok-123", targetFile = outFile)
        assertEquals(2, hopUrls.size)
        assertEquals("Bearer tok-123", hopAuthHeaders[0])
        assertNull("Authorization deve ser descartado ao mudar de host no redirect", hopAuthHeaders[1])
        assertTrue(outFile.isFile)
    }

    @Test
    fun concurrentHttp304DiscardsStaleResponseWithoutOverwritingNewerCatalogState() {
        val (catV1, sigV1) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val (catV2, sigV2) = buildCatalogPair(version = "2.0.0", versionCode = 2)
        val enteredStale304 = CountDownLatch(1)
        val releaseStale304 = CountDownLatch(1)
        val clock = AtomicLong(10_000L)

        var seedDone = false
        val transport = CdkHttpTransport { req ->
            if (!seedDone) {
                ok(wrapIndex(catV1, sigV1), mapOf("ETag" to "\"etag-v1\""))
            } else if (req.headers["Authorization"] == null) {
                enteredStale304.countDown()
                assertTrue(releaseStale304.await(5, TimeUnit.SECONDS))
                CdkHttpResponse(304, headers = mapOf("etag" to "\"etag-v1\""))
            } else {
                ok(wrapIndex(catV2, sigV2), mapOf("ETag" to "\"etag-v2\""))
            }
        }

        val cacheRoot = File(tmp.root, "race_304_cache")
        val metaFile = File(cacheRoot, "${GithubReleaseCatalogClient.CACHE_DIR_NAME}/${GithubReleaseCatalogClient.META_FILE_NAME}")
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = cacheRoot,
            transport = transport,
            clock = clock::get,
        )

        client.fetchCatalog()
        seedDone = true

        val pool = Executors.newFixedThreadPool(2)
        try {
            val slow304Future = pool.submit(Callable { client.fetchCatalog(bearerToken = null) })
            assertTrue(enteredStale304.await(5, TimeUnit.SECONDS))

            clock.set(50_000L)
            val fresh200 = client.fetchCatalog(bearerToken = "tok-fresh")
            assertEquals(2, fresh200.document.modules.single().versionCode)
            assertEquals(50_000L, fresh200.lastSuccessEpochMs)

            clock.set(99_000L)
            releaseStale304.countDown()
            val afterStale304 = slow304Future.get(5, TimeUnit.SECONDS)
            assertEquals("304 atrasado não pode reverter catálogo v2", 2, afterStale304.document.modules.single().versionCode)
            assertEquals(50_000L, afterStale304.lastSuccessEpochMs)

            val persistedJson = Json.parseToJsonElement(metaFile.readText()).jsonObject
            assertEquals("\"etag-v2\"", persistedJson["etag"]?.jsonPrimitive?.content)
            assertEquals("50000", persistedJson["lastSuccessEpochMs"]?.jsonPrimitive?.content)
            assertEquals(2, client.cachedCatalogStateOrNull()?.document?.modules?.single()?.versionCode)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun atomicMoveUnsupportedPreservesPreviousCatalogMetaUntouchedWithoutFallback() {
        val (catV1, sigV1) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val (catV2, sigV2) = buildCatalogPair(version = "2.0.0", versionCode = 2)
        val storageDir = File(tmp.root, "atomic_only/cdk_catalog")
        val metaFile = File(storageDir, GithubReleaseCatalogClient.META_FILE_NAME)

        var failAtomicMove = false
        var serveV2 = false
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = storageDir,
            catalogUrl = GithubReleaseCatalogClient.DEFAULT_CATALOG_URL,
            transport = {
                if (!serveV2) {
                    ok(wrapIndex(catV1, sigV1), mapOf("ETag" to "\"v1\""))
                } else {
                    ok(wrapIndex(catV2, sigV2), mapOf("ETag" to "\"v2\""))
                }
            },
            maxModuleBytes = GithubReleaseCatalogClient.MAX_MODULE_BYTES,
            clock = { 12_000L },
            legacyCacheDir = null,
            atomicFileMover = { from, to ->
                if (failAtomicMove) {
                    throw AtomicMoveNotSupportedException(from.absolutePath, to.absolutePath, "unsupported")
                }
                GithubReleaseCatalogClient.DEFAULT_ATOMIC_FILE_MOVER(from, to)
            },
        )

        client.fetchCatalog()
        val originalBytes = metaFile.readBytes()
        assertTrue(originalBytes.isNotEmpty())

        failAtomicMove = true
        serveV2 = true
        try {
            client.fetchCatalog(forceRefresh = true)
            fail("Falha de ATOMIC_MOVE deveria propagar erro sem fallback não-atômico")
        } catch (e: CdkCatalogException) {
            assertEquals(CdkCatalogErrorKind.DISK_WRITE, e.kind)
            assertTrue(e.hasValidCache)
        }
        assertTrue("Arquivo anterior deve permanecer byte a byte intacto", originalBytes.contentEquals(metaFile.readBytes()))
        assertFalse(File(storageDir, "${GithubReleaseCatalogClient.META_FILE_NAME}.tmp").exists())
        assertEquals(1, client.cachedCatalogOrNull()?.modules?.single()?.versionCode)
    }

    @Test
    fun durableStorageMigratesLegacyCacheAndPreservesLegacyEtagAcrossMigrationErrors() {
        val (legacyCat, legacySig) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val (newCat, newSig) = buildCatalogPair(version = "2.0.0", versionCode = 2)
        val durableDir = File(tmp.root, "no_backup/cdk_catalog")
        val legacyDir = File(tmp.root, "legacy_cache/cdk_catalog").apply { mkdirs() }
        val legacyCatFile = File(legacyDir, "catalog.json").apply { writeBytes(legacyCat) }
        val legacySigFile = File(legacyDir, "catalog.sig").apply { writeBytes(legacySig) }
        val legacyEtagFile = File(legacyDir, "catalog.etag").apply { writeText("\"etag-131\"") }
        val durableMetaFile = File(durableDir, GithubReleaseCatalogClient.META_FILE_NAME)

        val transport = RecordingTransport()
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = durableDir,
            legacyCacheDir = legacyDir,
            transport = transport,
            clock = { 88_000L },
        )

        assertEquals(1, client.cachedCatalogOrNull()?.modules?.single()?.versionCode)

        // B2: HTTP 304 inesperado antes de existir catalog_meta.json NÃO pode apagar catalog.etag legado!
        transport.handler = { CdkHttpResponse(304) }
        try {
            client.fetchCatalog(allowStaleCacheOnError = false)
            fail("304 sem catalog_meta.json deveria falhar")
        } catch (e: CdkCatalogException) {
            assertTrue(e.hasValidCache)
            assertEquals(CdkCatalogErrorKind.NETWORK, e.kind)
        }
        assertTrue("catalog.etag legado deve permanecer intacto em erro de migração", legacyEtagFile.isFile)
        assertTrue(legacyCatFile.isFile)
        assertTrue(legacySigFile.isFile)
        assertFalse(durableMetaFile.exists())

        // Assinatura inválida durante migração também preserva todos os arquivos legados.
        transport.handler = {
            val badSig = encodeSignatureBlob(computeKeyId(publicKey), ByteArray(64))
            ok(wrapIndex(newCat, badSig))
        }
        try {
            client.fetchCatalog(allowStaleCacheOnError = true)
            fail("Assinatura inválida deveria falhar")
        } catch (e: CdkCatalogException) {
            assertTrue(e.hasValidCache)
            assertEquals(CdkCatalogErrorKind.SIGNATURE, e.kind)
        }
        assertTrue(legacyEtagFile.isFile)
        assertTrue(legacyCatFile.isFile)
        assertTrue(legacySigFile.isFile)

        // M4 + B2: Commit atômico no diretório durável (noBackupFilesDir) e remoção segura do cache legado.
        transport.handler = { ok(wrapIndex(newCat, newSig), mapOf("ETag" to "\"v2-durable\"")) }
        val migrated = client.fetchCatalog()
        assertEquals(2, migrated.document.modules.single().versionCode)
        assertTrue("Novo catálogo deve ser persistido no diretório durável", durableMetaFile.isFile)
        assertFalse(legacyCatFile.exists())
        assertFalse(legacySigFile.exists())
        assertFalse(legacyEtagFile.exists())
    }

    @Test
    fun strictUtf8AndAllCatalogEntryInvariantsAreEnforcedOnlineAndOnCacheRead() {
        val moduleBytes = buildCdkArchive()
        val validSha = sha256Hex(moduleBytes)
        val validSize = moduleBytes.size.toLong()
        val cacheRoot = File(tmp.root, "invariants_cache")
        val metaFile = File(cacheRoot, "${GithubReleaseCatalogClient.CACHE_DIR_NAME}/${GithubReleaseCatalogClient.META_FILE_NAME}")
        val transport = RecordingTransport()

        val (seedCat, seedSig) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        transport.handler = { ok(wrapIndex(seedCat, seedSig), mapOf("ETag" to "\"seed\"")) }
        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = cacheRoot,
            transport = transport,
        )
        client.fetchCatalog()
        val seedMetaBytes = metaFile.readBytes()

        // 1. UTF-8 inválido dentro de catalogBytes assinado (rejeitado após verificação Ed25519).
        val prefix = """{"schemaVersion":1,"generatedAtEpochSec":1710000000,"modules":[{"id":"fixture-module","version":"1.0.0","versionCode":1,"minApiVersion":1,"maxApiVersion":1,"displayNameKey":"a","descriptionKey":"b","downloadUrl":"https://github.com/rorati/m.cdk","sha256":"$validSha","sizeBytes":$validSize,"iconName":""""
            .toByteArray(Charsets.UTF_8)
        val suffix = """"}]}""".toByteArray(Charsets.UTF_8)
        val badUtf8Catalog = prefix + byteArrayOf(0xFF.toByte()) + suffix
        val badUtf8Sig = encodeSignatureBlob(computeKeyId(publicKey), sign(badUtf8Catalog))
        transport.handler = { ok(wrapIndex(badUtf8Catalog, badUtf8Sig)) }
        try {
            client.fetchCatalog(forceRefresh = true)
            fail("UTF-8 malformado em catalogBytes deveria ser rejeitado")
        } catch (e: CdkCatalogException) {
            assertEquals(CdkCatalogErrorKind.DECODE, e.kind)
            assertTrue(e.hasValidCache)
        }

        // 2. Invariantes de entradas assinadas: HTTPS, limite de tamanho, API >= 1, SHA-256 64-hex, id/version/versionCode.
        val baseEntry = CdkCatalogEntry(
            id = "fixture-module",
            version = "1.0.0",
            versionCode = 1,
            minApiVersion = 1,
            maxApiVersion = CELLDROID_MODULE_API_VERSION,
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            downloadUrl = "https://github.com/rorati/celldroidkit-modules/releases/download/v1.0.0/f.cdk",
            sha256 = validSha,
            sizeBytes = validSize,
        )
        val invalidEntries = listOf(
            baseEntry.copy(downloadUrl = "http://github.com/rorati/celldroidkit-modules/f.cdk"),
            baseEntry.copy(downloadUrl = "https:///sem-host.cdk"),
            baseEntry.copy(sizeBytes = GithubReleaseCatalogClient.MAX_MODULE_BYTES + 1L),
            baseEntry.copy(minApiVersion = 0, maxApiVersion = 1),
            baseEntry.copy(sha256 = validSha.uppercase()),
            baseEntry.copy(id = "-bad-id"),
            baseEntry.copy(version = "   "),
            baseEntry.copy(versionCode = 0),
        )

        for (badEntry in invalidEntries) {
            val badDoc = CdkCatalogDocument(schemaVersion = 1, generatedAtEpochSec = 1_710_000_000L, modules = listOf(badEntry))
            val badCatBytes = json.encodeToString(CdkCatalogDocument.serializer(), badDoc).toByteArray(Charsets.UTF_8)
            val badSigBytes = encodeSignatureBlob(computeKeyId(publicKey), sign(badCatBytes))
            transport.handler = { ok(wrapIndex(badCatBytes, badSigBytes)) }
            try {
                client.fetchCatalog(forceRefresh = true)
                fail("Entrada inválida do catálogo deveria ser rejeitada: $badEntry")
            } catch (e: CdkCatalogException) {
                assertEquals(CdkCatalogErrorKind.SCHEMA, e.kind)
                assertTrue(e.hasValidCache)
            }

            // Mesma validação estrita ao ler do cache em disco!
            val poisonedMeta = """
                {"endpointUrl":"${GithubReleaseCatalogClient.DEFAULT_CATALOG_URL}","etag":"\"p\"","lastSuccessEpochMs":1,"indexVersion":1,"catalogBase64":"${Base64.getEncoder().encodeToString(badCatBytes)}","signatureBase64":"${Base64.getEncoder().encodeToString(badSigBytes)}"}
            """.trimIndent()
            metaFile.writeText(poisonedMeta)
            assertNull("Cache local com invariante violada deve ser rejeitado: $badEntry", client.cachedCatalogStateOrNull())
            metaFile.writeBytes(seedMetaBytes)
        }
        assertEquals(1, client.cachedCatalogStateOrNull()?.document?.modules?.single()?.versionCode)
    }

    @Test
    fun duplicateEnvelopeKeysRejectedForAllFourRequiredFieldsBeforeJsonObjectReduction() {
        val (validCat, validSig) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val catB64 = Base64.getEncoder().encodeToString(validCat)
        val sigB64 = Base64.getEncoder().encodeToString(validSig)
        val transport = RecordingTransport()
        transport.handler = { ok(wrapIndex(validCat, validSig)) }

        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = File(tmp.root, "dup_keys_cache"),
            transport = transport,
        )
        client.fetchCatalog()

        val duplicatePayloads = listOf(
            """{"format":"Wrong","format":"CDKIndex","version":1,"catalogBase64":"$catB64","signatureBase64":"$sigB64"}""",
            """{"\u0066ormat":"CDKIndex","format":"CDKIndex","version":1,"catalogBase64":"$catB64","signatureBase64":"$sigB64"}""",
            """{"format":"CDKIndex","version":99,"version":1,"catalogBase64":"$catB64","signatureBase64":"$sigB64"}""",
            """{"format":"CDKIndex","version":1,"catalogBase64":"AAAA","catalogBase64":"$catB64","signatureBase64":"$sigB64"}""",
            """{"format":"CDKIndex","version":1,"catalogBase64":"$catB64","signatureBase64":"AAAA","signatureBase64":"$sigB64"}""",
        )

        for (payload in duplicatePayloads) {
            transport.handler = { ok(payload.toByteArray(Charsets.UTF_8)) }
            try {
                client.fetchCatalog(forceRefresh = true)
                fail("Envelope com chave duplicada deveria ser rejeitado: $payload")
            } catch (e: CdkCatalogException) {
                assertEquals(CdkCatalogErrorKind.SCHEMA, e.kind)
                assertTrue(e.hasValidCache)
            }
        }
        assertEquals(1, client.cachedCatalogOrNull()?.modules?.single()?.versionCode)
    }

    @Test
    fun deeplyNestedJsonExceedingMaxDepthThrowsDecodeWithoutStackOverflowOrTouchingValidCache() {
        val (validCat, validSig) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val cacheRoot = File(tmp.root, "deep_json_cache")
        val metaFile = File(cacheRoot, "${GithubReleaseCatalogClient.CACHE_DIR_NAME}/${GithubReleaseCatalogClient.META_FILE_NAME}")
        val transport = RecordingTransport()
        transport.handler = { ok(wrapIndex(validCat, validSig), mapOf("ETag" to "\"v1\"")) }

        val client = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = cacheRoot,
            transport = transport,
            clock = { 33_000L },
        )
        client.fetchCatalog()
        val originalMetaBytes = metaFile.readBytes()

        val deepArrays = ("[".repeat(25_000) + "]".repeat(25_000)).toByteArray(Charsets.UTF_8)
        val deepObjects = ("{\"a\":".repeat(8_000) + "1" + "}".repeat(8_000)).toByteArray(Charsets.UTF_8)
        val depthPlusOne = GithubReleaseCatalogClient.MAX_JSON_DEPTH + 1
        val boundaryExceeded = ("[".repeat(depthPlusOne) + "]".repeat(depthPlusOne)).toByteArray(Charsets.UTF_8)

        for (malicious in listOf(deepArrays, deepObjects, boundaryExceeded)) {
            transport.handler = { ok(malicious) }
            try {
                client.fetchCatalog(forceRefresh = true, allowStaleCacheOnError = true)
                fail("JSON profundamente aninhado deveria lançar CdkCatalogException(DECODE)")
            } catch (e: CdkCatalogException) {
                assertEquals(CdkCatalogErrorKind.DECODE, e.kind)
                assertTrue(e.hasValidCache)
            }
            assertTrue("Cache válido não pode ser tocado", originalMetaBytes.contentEquals(metaFile.readBytes()))
        }

        // Mesmo assinado com chave confiável, catalogBytes acima de MAX_JSON_DEPTH também falha de forma limpa!
        val deepSignedCatalog = ("{\"schemaVersion\":1,\"generatedAtEpochSec\":1,\"modules\":[],\"x\":" +
            "[".repeat(GithubReleaseCatalogClient.MAX_JSON_DEPTH) + "]".repeat(GithubReleaseCatalogClient.MAX_JSON_DEPTH) + "}")
            .toByteArray(Charsets.UTF_8)
        val deepSignedSig = encodeSignatureBlob(computeKeyId(publicKey), sign(deepSignedCatalog))
        transport.handler = { ok(wrapIndex(deepSignedCatalog, deepSignedSig)) }
        try {
            client.fetchCatalog(forceRefresh = true, allowStaleCacheOnError = true)
            fail("Catálogo assinado acima de MAX_JSON_DEPTH deveria ser rejeitado")
        } catch (e: CdkCatalogException) {
            assertTrue(e.hasValidCache)
        }
        assertTrue(originalMetaBytes.contentEquals(metaFile.readBytes()))
        assertEquals(1, client.cachedCatalogOrNull()?.modules?.single()?.versionCode)
    }

    @Test
    fun concurrentNoEtag304AndSlowOlder200NeverMutateOrOverwriteNewerCommittedCatalog() {
        val (catV1, sigV1) = buildCatalogPair(version = "1.0.0", versionCode = 1)
        val (catV2, sigV2) = buildCatalogPair(version = "2.0.0", versionCode = 2)

        // Ordenação 1: GET inicial sem ETag recebe HTTP 304 atrasado DEPOIS que outro GET já comitou HTTP 200 (v2 + "etag-v2").
        val enteredNoEtag304 = CountDownLatch(1)
        val releaseNoEtag304 = CountDownLatch(1)
        val clock1 = AtomicLong(10_000L)
        val cacheRoot1 = File(tmp.root, "m04_no_etag_304")
        val metaFile1 = File(cacheRoot1, "${GithubReleaseCatalogClient.CACHE_DIR_NAME}/${GithubReleaseCatalogClient.META_FILE_NAME}")

        val client1 = GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = cacheRoot1,
            transport = { req ->
                if (req.headers["Authorization"] == null) {
                    assertNull(req.headers["If-None-Match"])
                    enteredNoEtag304.countDown()
                    assertTrue(releaseNoEtag304.await(5, TimeUnit.SECONDS))
                    CdkHttpResponse(304)
                } else {
                    ok(wrapIndex(catV2, sigV2), mapOf("ETag" to "\"etag-v2\""))
                }
            },
            clock = clock1::get,
        )

        val pool = Executors.newFixedThreadPool(2)
        try {
            val staleNoEtag304Future = pool.submit(Callable { client1.fetchCatalog(bearerToken = null) })
            assertTrue(enteredNoEtag304.await(5, TimeUnit.SECONDS))

            clock1.set(55_000L)
            val committedV2 = client1.fetchCatalog(bearerToken = "tok-v2")
            assertEquals(2, committedV2.document.modules.single().versionCode)
            val v2MetaBytes = metaFile1.readBytes()

            clock1.set(80_000L)
            releaseNoEtag304.countDown()
            val afterNoEtag304 = staleNoEtag304Future.get(5, TimeUnit.SECONDS)
            assertEquals(2, afterNoEtag304.document.modules.single().versionCode)
            assertTrue(
                "304 atrasado sem ETag não pode chamar clearBadEtagLocked nem tocar o ETag do v2 mais novo!",
                v2MetaBytes.contentEquals(metaFile1.readBytes()),
            )
            val metaJson1 = Json.parseToJsonElement(metaFile1.readText()).jsonObject
            assertEquals("\"etag-v2\"", metaJson1["etag"]?.jsonPrimitive?.content)
            assertEquals("55000", metaJson1["lastSuccessEpochMs"]?.jsonPrimitive?.content)

            // Ordenação 2: GET lento retornando HTTP 200 antigo (v1) termina DEPOIS de um HTTP 200 mais novo (v2).
            val enteredSlow200 = CountDownLatch(1)
            val releaseSlow200 = CountDownLatch(1)
            val clock2 = AtomicLong(20_000L)
            val cacheRoot2 = File(tmp.root, "m04_slow_200")
            val metaFile2 = File(cacheRoot2, "${GithubReleaseCatalogClient.CACHE_DIR_NAME}/${GithubReleaseCatalogClient.META_FILE_NAME}")

            val client2 = GithubReleaseCatalogClient(
                verifier = verifier,
                cacheDir = cacheRoot2,
                transport = { req ->
                    if (req.headers["Authorization"] == null) {
                        enteredSlow200.countDown()
                        assertTrue(releaseSlow200.await(5, TimeUnit.SECONDS))
                        ok(wrapIndex(catV1, sigV1), mapOf("ETag" to "\"etag-v1\""))
                    } else {
                        ok(wrapIndex(catV2, sigV2), mapOf("ETag" to "\"etag-v2\""))
                    }
                },
                clock = clock2::get,
            )

            val slow200Future = pool.submit(Callable { client2.fetchCatalog(bearerToken = null) })
            assertTrue(enteredSlow200.await(5, TimeUnit.SECONDS))

            clock2.set(60_000L)
            val newer200 = client2.fetchCatalog(bearerToken = "tok-v2")
            assertEquals(2, newer200.document.modules.single().versionCode)
            val v2Bytes2 = metaFile2.readBytes()

            clock2.set(95_000L)
            releaseSlow200.countDown()
            val slowResult = slow200Future.get(5, TimeUnit.SECONDS)
            assertEquals("HTTP 200 mais antigo não pode regredir o documento retornado", 2, slowResult.document.modules.single().versionCode)
            assertTrue(
                "HTTP 200 mais antigo não pode sobrescrever o cache mais novo em disco!",
                v2Bytes2.contentEquals(metaFile2.readBytes()),
            )
            assertEquals(2, client2.cachedCatalogStateOrNull()?.document?.modules?.single()?.versionCode)
            assertEquals(60_000L, client2.cachedCatalogStateOrNull()?.lastSuccessEpochMs)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun disabledModulesSnapshotSequenceRejectsStaleForegroundSyncUnderConcurrency() = runBlocking {
        val installer = CdkModuleInstaller(
            context = context,
            verifier = verifier,
            modulesRootDir = File(tmp.root, "r3a1/modules"),
            stagingRootDir = File(tmp.root, "r3a1/staging"),
        )
        val registry = CdkModuleRegistry(
            context = context,
            installer = installer,
            verifier = verifier,
            hostClassLoader = javaClass.classLoader!!,
            dexLoaderFactory = { _, parent -> ScopedFixtureLoader(parent, javaClass.classLoader!!, fixtureClassNames) },
        )
        val v1File = File(tmp.root, "r3a1-fixture.cdk").apply { writeBytes(buildCdkArchive()) }
        registry.installFromFile(v1File)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dsFile = File(tmp.root, "r3a1_prefs.preferences_pb")
            val ds = createPkgPreferencesDataStore(scope) { dsFile }
            val store = DataStorePkgPreferencesStore(ds, scope)
            withTimeout(2_000L) { store.awaitInitialLoad() }

            // Snapshot inicial válido em DataStore e InMemory possui sequência > 0 e avança monotonicamente.
            val snap1 = store.disabledModulesSnapshot.value
            assertTrue(snap1.ids.isEmpty())
            assertTrue(snap1.sequence >= 1L)
            registry.syncDisabledModules(snap1.ids, snap1.sequence)
            registry.loadModule("fixture-module")
            assertTrue(registry.isLoaded("fixture-module"))

            // Simula corrida: onAppForegrounded capturou snap1 antigo (vazio), mas antes de chamar syncDisabledModules,
            // o usuário desativou "fixture-module" gerando snap2 com sequência maior.
            store.updatePreferences { it.copy(disabledModuleIds = setOf("fixture-module")) }
            val snap2 = store.disabledModulesSnapshot.value
            assertEquals(setOf("fixture-module"), snap2.ids)
            assertTrue("Sequência deve crescer monotonicamente", snap2.sequence > snap1.sequence)

            System.clearProperty("cdk.fixture.unloaded")
            registry.syncDisabledModules(snap2.ids, snap2.sequence)
            assertEquals("true", System.getProperty("cdk.fixture.unloaded"))
            assertTrue(registry.isDisabled("fixture-module"))
            assertFalse(registry.isLoaded("fixture-module"))

            // Agora onAppForegrounded atrasado tenta sincronizar snap1 (sequência menor): DEVE ser ignorado!
            registry.syncDisabledModules(snap1.ids, snap1.sequence)
            assertTrue(
                "Sequência antiga do foreground não pode reativar módulo desativado",
                registry.isDisabled("fixture-module"),
            )
            assertEquals(setOf("fixture-module"), registry.disabledModuleIds.value)

            // Chamada default (Long.MAX_VALUE) não envenena sequências explícitas futuras.
            registry.syncDisabledModules(emptySet())
            assertFalse(registry.isDisabled("fixture-module"))
            store.updatePreferences { it.copy(disabledModuleIds = setOf("fixture-module")) }
            val snap3 = store.disabledModulesSnapshot.value
            assertTrue(snap3.sequence > snap2.sequence)
            registry.syncDisabledModules(snap3.ids, snap3.sequence)
            assertTrue(registry.isDisabled("fixture-module"))
            registry.syncDisabledModules(emptySet(), sequence = snap2.sequence)
            assertTrue("Sequência menor que snap3 deve continuar rejeitada", registry.isDisabled("fixture-module"))

            // Disputa concorrente multithread com sequências fora de ordem: a maior sequência (80L) vence sempre.
            val inMemory = InMemoryPkgPreferencesStore()
            val snapshots = mutableListOf<DisabledModulesSnapshot>()
            for (i in 1..80) {
                val targetId = "mod-%03d".format(i)
                inMemory.updatePreferences { it.copy(disabledModuleIds = setOf(targetId)) }
                snapshots += inMemory.disabledModulesSnapshot.value
            }
            val highest = snapshots.last()
            val pool = Executors.newFixedThreadPool(6)
            try {
                val startLatch = CountDownLatch(1)
                val tasks = snapshots.shuffled().map { snap ->
                    pool.submit(Callable {
                        startLatch.await(5, TimeUnit.SECONDS)
                        registry.syncDisabledModules(snap.ids, snap.sequence)
                    })
                }
                startLatch.countDown()
                tasks.forEach { it.get(5, TimeUnit.SECONDS) }
                assertEquals(highest.ids, registry.disabledModuleIds.value)
            } finally {
                pool.shutdownNow()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun disabledModuleIdsEnforcesIdRegexAndStrictMax256WithoutTruncationPreservingLastValidState() = runBlocking {
        val ids256 = (1..256).map { "mod-%03d".format(it) }.toSet()
        val ids257 = (1..257).map { "mod-%03d".format(it) }.toSet()

        // 1. Validação direta de PkgHistoryCodec.decodeDisabledModuleIdsOrThrow (ID_REGEX + limite 256).
        val json256 = PkgHistoryCodec.encodeStrings(ids256.toList())
        val json257 = PkgHistoryCodec.encodeStrings(ids257.toList())
        assertEquals(ids256, PkgHistoryCodec.decodeDisabledModuleIdsOrThrow(json256))

        try {
            PkgHistoryCodec.decodeDisabledModuleIdsOrThrow(json257)
            fail("257 IDs em JSON deveriam lançar PreferencesCorruptionException")
        } catch (_: PreferencesCorruptionException) {
        }

        for (invalidId in listOf("-bad", "Upper", "a", "bad_underscore", "bad/slash", "  fixture-module  ", "a".repeat(49))) {
            val badRaw = """["$invalidId"]"""
            try {
                PkgHistoryCodec.decodeDisabledModuleIdsOrThrow(badRaw)
                fail("ID inválido '$invalidId' deveria lançar PreferencesCorruptionException")
            } catch (_: PreferencesCorruptionException) {
            }
        }

        // 2. InMemoryPkgPreferencesStore: 256 válidos funcionam sem truncar; 257 e IDs inválidos lançam e preservam os 256!
        val memStore = InMemoryPkgPreferencesStore()
        memStore.updatePreferences { it.copy(disabledModuleIds = ids256) }
        assertEquals(256, memStore.preferences.value.disabledModuleIds.size)
        assertEquals(ids256, memStore.disabledModulesSnapshot.value.ids)
        val memSeq256 = memStore.disabledModulesSnapshot.value.sequence

        for (invalidSet in listOf(ids257, setOf("Invalid_Module_ID"), setOf("-starts-with-dash"))) {
            try {
                memStore.updatePreferences { it.copy(disabledModuleIds = invalidSet) }
                fail("Mutação inválida em InMemoryPkgPreferencesStore deveria falhar")
            } catch (_: PreferencesCorruptionException) {
            }
            assertEquals(ids256, memStore.preferences.value.disabledModuleIds)
            assertEquals(DisabledModulesSnapshot(ids256, memSeq256), memStore.disabledModulesSnapshot.value)
        }

        // 3. DataStorePkgPreferencesStore: 256 válidos persistem integralmente; 257 via mutação ou JSON bruto falham preservando o último estado válido!
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val disabledKey = stringPreferencesKey("disabled_module_ids")
            val upstream = MutableStateFlow(preferencesOf())
            val liveDs = object : DataStore<Preferences> {
                override val data = flow { upstream.collect { emit(it) } }
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    val next = transform(upstream.value)
                    upstream.value = next
                    return next
                }
            }
            val dsStore = DataStorePkgPreferencesStore(liveDs, scope)
            withTimeout(2_000L) { dsStore.awaitInitialLoad() }

            dsStore.updatePreferences { it.copy(disabledModuleIds = ids256) }
            assertEquals(ids256, dsStore.preferences.value.disabledModuleIds)
            val dsSnap256 = dsStore.disabledModulesSnapshot.value
            assertEquals(ids256, dsSnap256.ids)

            // Mutação com 257 IDs lança exceção sem truncar para 256 e sem alterar o estado salvo.
            try {
                dsStore.updatePreferences { it.copy(disabledModuleIds = ids257) }
                fail("updatePreferences com 257 IDs deveria lançar PreferencesCorruptionException")
            } catch (_: PreferencesCorruptionException) {
            }
            assertEquals(ids256, dsStore.preferences.value.disabledModuleIds)
            assertEquals(dsSnap256, dsStore.disabledModulesSnapshot.value)

            // Emissão bruta com 257 IDs sinaliza loadError e preserva o último conjunto válido de 256 IDs!
            upstream.value = preferencesOf(disabledKey to json257)
            withTimeout(2_000L) { dsStore.loadError.first { it is PreferencesCorruptionException } }
            assertEquals(ids256, dsStore.preferences.value.disabledModuleIds)
            assertEquals(dsSnap256, dsStore.disabledModulesSnapshot.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sanitizeDisabledModuleIdsRejectsEmptyBlankUntrimmedAnd256PlusEmptyInBothStores() = runBlocking {
        val ids256 = (1..256).map { "mod-%03d".format(it) }.toSet()
        val ids256PlusEmpty = LinkedHashSet<String>(257).apply {
            addAll(ids256)
            add("")
        }
        assertEquals(257, ids256PlusEmpty.size)

        val invalidSets = listOf(
            setOf(""),
            setOf("   "),
            setOf("  fixture-module  "),
            ids256PlusEmpty,
        )

        // 1. Paridade direta entre sanitizeDisabledModuleIds e decodeDisabledModuleIdsOrThrow.
        for (badSet in invalidSets) {
            try {
                PkgPreferencesRules.sanitizeDisabledModuleIds(badSet)
                fail("sanitizeDisabledModuleIds deveria lançar PreferencesCorruptionException para $badSet")
            } catch (_: PreferencesCorruptionException) {
            }
            val rawJson = PkgHistoryCodec.encodeStrings(badSet.toList())
            try {
                PkgHistoryCodec.decodeDisabledModuleIdsOrThrow(rawJson)
                fail("decodeDisabledModuleIdsOrThrow deveria lançar PreferencesCorruptionException para $badSet")
            } catch (_: PreferencesCorruptionException) {
            }
        }

        // 2. InMemoryPkgPreferencesStore: rejeita na construção inicial e em updatePreferences, preservando estado anterior.
        for (badSet in invalidSets) {
            try {
                InMemoryPkgPreferencesStore(AppPreferences(disabledModuleIds = badSet))
                fail("InMemoryPkgPreferencesStore inicial deveria rejeitar $badSet")
            } catch (_: PreferencesCorruptionException) {
            }
        }
        val memStore = InMemoryPkgPreferencesStore(AppPreferences(disabledModuleIds = setOf("fixture-module")))
        val memInitialSnap = memStore.disabledModulesSnapshot.value
        for (badSet in invalidSets) {
            try {
                memStore.updatePreferences { it.copy(disabledModuleIds = badSet) }
                fail("InMemoryPkgPreferencesStore.updatePreferences deveria rejeitar $badSet")
            } catch (_: PreferencesCorruptionException) {
            }
            assertEquals(setOf("fixture-module"), memStore.preferences.value.disabledModuleIds)
            assertEquals(memInitialSnap, memStore.disabledModulesSnapshot.value)
        }

        // 3. DataStorePkgPreferencesStore: rejeita tanto em boot frio, em updatePreferences, quanto em JSON bruto emitido em runtime!
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val disabledKey = stringPreferencesKey("disabled_module_ids")
            for (badSet in invalidSets) {
                val rawBadJson = PkgHistoryCodec.encodeStrings(badSet.toList())

                // 3a. Boot frio com payload inválido mantém isLoaded = false e sinaliza PreferencesCorruptionException.
                val coldStore = DataStorePkgPreferencesStore(
                    dataStore = object : DataStore<Preferences> {
                        override val data = flow { emit(preferencesOf(disabledKey to rawBadJson)) }
                        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                            transform(preferencesOf(disabledKey to rawBadJson))
                    },
                    scope = scope,
                )
                withTimeout(2_000L) { coldStore.loadError.first { it is PreferencesCorruptionException } }
                assertFalse(coldStore.isLoaded.value)

                // 3b. Store já carregado rejeita updatePreferences(badSet) e emissão bruta preservando o último conjunto válido.
                val upstream = MutableStateFlow(preferencesOf(disabledKey to """["fixture-module"]"""))
                val liveDs = object : DataStore<Preferences> {
                    override val data = flow { upstream.collect { emit(it) } }
                    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                        val next = transform(upstream.value)
                        upstream.value = next
                        return next
                    }
                }
                val dsStore = DataStorePkgPreferencesStore(liveDs, scope)
                withTimeout(2_000L) { dsStore.awaitInitialLoad() }
                assertEquals(setOf("fixture-module"), dsStore.preferences.value.disabledModuleIds)
                val validSnap = dsStore.disabledModulesSnapshot.value

                try {
                    dsStore.updatePreferences { it.copy(disabledModuleIds = badSet) }
                    fail("DataStorePkgPreferencesStore.updatePreferences deveria rejeitar $badSet")
                } catch (_: PreferencesCorruptionException) {
                }
                assertEquals(setOf("fixture-module"), dsStore.preferences.value.disabledModuleIds)
                assertEquals(validSnap, dsStore.disabledModulesSnapshot.value)

                upstream.value = preferencesOf(disabledKey to rawBadJson)
                withTimeout(2_000L) { dsStore.loadError.first { it is PreferencesCorruptionException } }
                assertEquals(setOf("fixture-module"), dsStore.preferences.value.disabledModuleIds)
                assertEquals(validSnap, dsStore.disabledModulesSnapshot.value)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun transientIoExceptionRecoveryClearsLoadErrorWithoutIncrementingSequenceAndStillRejectsStaleReads() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val disabledKey = stringPreferencesKey("disabled_module_ids")
            val initialRaw = preferencesOf(disabledKey to """["fixture-module"]""")

            class ReadEvent(
                val outcome: Result<Preferences>,
                val processed: CompletableDeferred<Unit> = CompletableDeferred(),
            )

            val events = Channel<ReadEvent>(Channel.UNLIMITED)
            val lock = Any()
            var committedPrefs: Preferences = initialRaw

            val scriptedDs = object : DataStore<Preferences> {
                override val data = flow {
                    while (true) {
                        val ev = events.receive()
                        try {
                            val prefs = ev.outcome.getOrThrow()
                            emit(prefs)
                        } finally {
                            ev.processed.complete(Unit)
                        }
                    }
                }

                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    val updated = transform(synchronized(lock) { committedPrefs })
                    synchronized(lock) { committedPrefs = updated }
                    return updated
                }
            }

            val store = DataStorePkgPreferencesStore(
                dataStore = scriptedDs,
                scope = scope,
                initialRetryDelayMs = 10L,
                maxRetryDelayMs = 40L,
            )

            // 1. Leitura inicial válida (rawSeq == 0L) -> IOException transitória -> releitura idêntica válida.
            val step1 = ReadEvent(Result.success(initialRaw))
            events.send(step1)
            withTimeout(2_000L) {
                step1.processed.await()
                store.awaitInitialLoad()
            }
            assertNull(store.loadError.value)
            val seqAfterInitial = store.disabledModulesSnapshot.value.sequence
            assertEquals(1L, seqAfterInitial)
            assertEquals(setOf("fixture-module"), store.disabledModulesSnapshot.value.ids)

            val transientErr1 = ReadEvent(Result.failure(IOException("erro transitório antes de escrita")))
            events.send(transientErr1)
            withTimeout(2_000L) {
                transientErr1.processed.await()
                store.loadError.first { it is IOException }
            }
            assertNotNull(store.loadError.value)

            val sameInitialAgain = ReadEvent(Result.success(preferencesOf(disabledKey to """["fixture-module"]""")))
            events.send(sameInitialAgain)
            withTimeout(2_000L) {
                sameInitialAgain.processed.await()
                store.loadError.first { it == null }
            }
            assertNull("Releitura válida de rawSeq == 0L deve limpar loadError", store.loadError.value)
            assertEquals(
                "Releitura idêntica de rawSeq == 0L não pode incrementar sequence",
                seqAfterInitial,
                store.disabledModulesSnapshot.value.sequence,
            )
            assertEquals(setOf("fixture-module"), store.disabledModulesSnapshot.value.ids)

            // 2. Após escrita (rawSeq > 0L) -> IOException transitória -> rejeição de stale (rawSeq < highestAppliedSeq) -> recuperação.
            store.updatePreferences { it.copy(disabledModuleIds = setOf("fixture-module", "mod-two")) }
            val writtenRaw = synchronized(lock) { committedPrefs }
            val seqAfterWrite = store.disabledModulesSnapshot.value.sequence
            assertEquals(seqAfterInitial + 1L, seqAfterWrite)
            assertEquals(setOf("fixture-module", "mod-two"), store.disabledModulesSnapshot.value.ids)
            assertNull(store.loadError.value)

            val transientErr2 = ReadEvent(Result.failure(IOException("erro transitório pós-escrita")))
            events.send(transientErr2)
            withTimeout(2_000L) {
                transientErr2.processed.await()
                store.loadError.first { it is IOException }
            }
            assertNotNull(store.loadError.value)

            // Leitura obsoleta (rawSeq == 0L < highestAppliedSeq) continua rejeitada sem sobrescrever estado nem limpar loadError.
            val staleRead = ReadEvent(Result.success(initialRaw))
            events.send(staleRead)
            withTimeout(2_000L) { staleRead.processed.await() }
            assertEquals(setOf("fixture-module", "mod-two"), store.preferences.value.disabledModuleIds)
            assertEquals(
                DisabledModulesSnapshot(setOf("fixture-module", "mod-two"), seqAfterWrite),
                store.disabledModulesSnapshot.value,
            )
            assertTrue("Leitura obsoleta não deve limpar loadError", store.loadError.value is IOException)

            // Releitura retornando o mesmo Preferences válido de rawSeq > 0L limpa loadError sem incrementar sequence.
            val sameWrittenAgain = ReadEvent(Result.success(writtenRaw))
            events.send(sameWrittenAgain)
            withTimeout(2_000L) {
                sameWrittenAgain.processed.await()
                store.loadError.first { it == null }
            }
            assertNull("Releitura válida de rawSeq == highestAppliedSeq deve limpar loadError", store.loadError.value)
            assertEquals(
                "Releitura idêntica de rawSeq > 0L não pode incrementar sequence",
                seqAfterWrite,
                store.disabledModulesSnapshot.value.sequence,
            )
            assertEquals(setOf("fixture-module", "mod-two"), store.disabledModulesSnapshot.value.ids)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun upsertAndActivateConsoleExecutesInSingleAtomicTransactionInMemoryAndDataStore() = runBlocking {
        val c1 = ConsoleProfile(
            id = "c1",
            name = "Sala",
            host = "http://192.168.1.10:80/",
            port = 80,
            isActive = true,
        )
        val c2InactiveInput = ConsoleProfile(
            id = "c2",
            name = "Quarto",
            host = "http://192.168.1.25:8080/",
            port = 8080,
            adminPassword = "  segredo  ",
            isActive = false,
        )

        // 1. InMemoryPkgPreferencesStore: mutação atômica única (sequence avança +1, nunca emite estado intermediário).
        val memStore = InMemoryPkgPreferencesStore()
        val seq0 = memStore.disabledModulesSnapshot.value.sequence
        memStore.upsertAndActivateConsole(c1)
        assertEquals(seq0 + 1L, memStore.disabledModulesSnapshot.value.sequence)
        assertEquals("c1", memStore.preferences.value.activeConsoleId)
        assertEquals("192.168.1.10", memStore.preferences.value.consoleHost)

        val seq1 = memStore.disabledModulesSnapshot.value.sequence
        memStore.upsertAndActivateConsole(c2InactiveInput)
        assertEquals("Deve executar em uma única transação em memória", seq1 + 1L, memStore.disabledModulesSnapshot.value.sequence)
        val memAfterC2 = memStore.preferences.value
        assertEquals("c2", memAfterC2.activeConsoleId)
        assertEquals("192.168.1.25", memAfterC2.consoleHost)
        assertEquals(8080, memAfterC2.consolePort)
        assertEquals(2, memAfterC2.consoles.size)
        assertFalse(memAfterC2.consoles.first { it.id == "c1" }.isActive)
        assertTrue(memAfterC2.consoles.first { it.id == "c2" }.isActive)
        assertEquals("segredo", memAfterC2.consoles.first { it.id == "c2" }.adminPassword)

        val seq2 = memStore.disabledModulesSnapshot.value.sequence
        memStore.upsertAndActivateConsole(c1.copy(host = "192.168.1.11", port = 8088, isActive = false))
        assertEquals(seq2 + 1L, memStore.disabledModulesSnapshot.value.sequence)
        assertEquals("c1", memStore.preferences.value.activeConsoleId)
        assertEquals("192.168.1.11", memStore.preferences.value.consoleHost)
        assertEquals(8088, memStore.preferences.value.consolePort)

        // 2. DataStorePkgPreferencesStore: única chamada a updateData por operação e persistência completa.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dsFile = File(tmp.root, "upsert_activate_console.preferences_pb")
            val backingDs = createPkgPreferencesDataStore(scope) { dsFile }
            val updateCalls = AtomicInteger(0)
            val countingDs = object : DataStore<Preferences> {
                override val data = backingDs.data
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    updateCalls.incrementAndGet()
                    return backingDs.updateData(transform)
                }
            }

            val dsStore = DataStorePkgPreferencesStore(countingDs, scope)
            withTimeout(2_000L) { dsStore.awaitInitialLoad() }

            val dsSeq0 = dsStore.disabledModulesSnapshot.value.sequence
            updateCalls.set(0)
            dsStore.upsertAndActivateConsole(c1)
            assertEquals(1, updateCalls.get())
            assertEquals(dsSeq0 + 1L, dsStore.disabledModulesSnapshot.value.sequence)
            assertEquals("c1", dsStore.preferences.value.activeConsoleId)

            val dsSeq1 = dsStore.disabledModulesSnapshot.value.sequence
            updateCalls.set(0)
            dsStore.upsertAndActivateConsole(c2InactiveInput)
            assertEquals("DataStore deve gravar upsert + ativação em um único edit atômico", 1, updateCalls.get())
            assertEquals(dsSeq1 + 1L, dsStore.disabledModulesSnapshot.value.sequence)

            val dsAfterC2 = dsStore.preferences.value
            assertEquals("c2", dsAfterC2.activeConsoleId)
            assertEquals("192.168.1.25", dsAfterC2.consoleHost)
            assertEquals(8080, dsAfterC2.consolePort)
            assertFalse(dsAfterC2.consoles.first { it.id == "c1" }.isActive)
            assertTrue(dsAfterC2.consoles.first { it.id == "c2" }.isActive)

            updateCalls.set(0)
            dsStore.upsertAndActivateConsole(c1.copy(host = "192.168.1.11", port = 8088, isActive = false))
            assertEquals(1, updateCalls.get())
            assertEquals("c1", dsStore.preferences.value.activeConsoleId)
            assertEquals("192.168.1.11", dsStore.preferences.value.consoleHost)
            assertEquals(8088, dsStore.preferences.value.consolePort)

            val reloaded = DataStorePkgPreferencesStore(backingDs, scope)
            val persisted = withTimeout(2_000L) { reloaded.awaitLoadedPreferences() }
            assertEquals("c1", persisted.activeConsoleId)
            assertEquals("192.168.1.11", persisted.consoleHost)
            assertEquals(8088, persisted.consolePort)
            assertEquals(2, persisted.consoles.size)
            assertTrue(persisted.consoles.first { it.id == "c1" }.isActive)
            assertFalse(persisted.consoles.first { it.id == "c2" }.isActive)
        } finally {
            scope.cancel()
        }
    }
}
