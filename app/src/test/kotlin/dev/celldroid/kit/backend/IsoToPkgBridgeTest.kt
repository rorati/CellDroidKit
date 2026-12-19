package dev.celldroid.kit.backend

import android.content.ContextWrapper
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.kit.data.Cfw2OfwIssue
import dev.celldroid.isokit.IsoKit
import dev.celldroid.kit.data.Cfw2OfwBlockedException
import dev.celldroid.core.crypto.EcCurveParams
import dev.celldroid.core.crypto.GenericEcdsa160
import dev.celldroid.core.crypto.ScetoolKeyEntry
import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.service.JvmHardwareStateProvider
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.kit.crypto.InMemoryUserKeyVault
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.data.IsoToPkgBridgeDelegate
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.WorkspaceRuntime
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IsoToPkgBridgeTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: InMemoryPkgPreferencesStore
    private lateinit var runtime: WorkspaceRuntime
    private lateinit var vault: InMemoryUserKeyVault
    private lateinit var delegate: IsoToPkgBridgeDelegate

    @Before
    fun setUp() {
        store = InMemoryPkgPreferencesStore()
        val coordinator = PkgTaskCoordinator(scope, store)
        runtime = WorkspaceRuntime(
            preferencesStore = store,
            storageAccessManager = StorageAccessManager(ContextWrapper(null)),
            cryptoProvider = PkgCryptoProvider(),
            taskCoordinator = coordinator,
            webmanBridge = null,
            ioDispatcher = Dispatchers.IO,
            hardwareStateProvider = JvmHardwareStateProvider,
            appContext = null,
        )
        vault = InMemoryUserKeyVault()
        delegate = IsoToPkgBridgeDelegate(
            runtime = runtime,
            userKeyVault = vault,
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun hexBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun populateSyntheticVault(targetVault: InMemoryUserKeyVault) {
        val curve = EcCurveParams(
            name = "test-secp160r1",
            p = hexBytes("ffffffffffffffffffffffffffffffff7fffffff"),
            a = hexBytes("ffffffffffffffffffffffffffffffff7ffffffc"),
            b = hexBytes("1c97befc54bd7a8b65acf89f81d4d4adc565fa45"),
            n = hexBytes("0100000000000000000001f4c8f927aed3ca752257"),
            gx = hexBytes("4a96b5688ef573284664698968c38bb913cbfc82"),
            gy = hexBytes("23a628553168947d59dcc912042351377ac5fb32"),
        )
        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val pub = GenericEcdsa160.derivePublicKey(curve, priv)
        val keySet = UserKeySet(
            scetoolKeys = listOf(
                ScetoolKeyEntry(
                    name = "synthetic_app_key",
                    erk = ByteArray(32) { (0x10 + it).toByte() },
                    riv = ByteArray(16) { (0x40 + it).toByte() },
                    pub = pub,
                    priv = priv,
                    ctype = 7,
                ),
            ),
            curves = mapOf(7 to curve),
            npdrmKeys = mapOf(UserKeySet.KEY_EDAT_DEV_KLIC to ByteArray(16) { (it + 9).toByte() }),
        )
        val (keysText, curvesText) = ScetoolKeyParser.serialize(keySet)
        targetVault.saveRawPayload(keysText, curvesText)
    }

    @Test
    fun classicBuildUsesExternalKeyAndPreservesExistingOutput() = runBlocking {
        val source = temp.newFile("disc.iso").apply { writeBytes(ByteArray(8192) { it.toByte() }) }
        val config = temp.newFile("disc.CONFIG").apply { writeText("example") }
        val out = File(temp.root, "classic.pkg")
        suspend fun build(key: ByteArray) = delegate.buildClassic2PkgFromIso(
            source, out, key, "Classic", "TEST00001", "UP0001-TEST00001_00-0000000000000000", config,
        )
        assertTrue(runCatching { build(ByteArray(0)) }.isFailure)
        assertFalse(out.exists())
        val key = ByteArray(16) { (it * 5).toByte() }
        build(key)
        PkgArchive.open(out).use { pkg ->
            val enc = temp.newFile("ISO.BIN.ENC")
            enc.writeBytes(pkg.readItemBytes(requireNotNull(pkg.findItem("USRDIR/ISO.BIN.ENC"))))
            val repacked = File(temp.root, "repacked.pkg")
            delegate.buildClassic2PkgFromIso(enc, repacked, null, "Classic", "TEST00001",
                "UP0001-TEST00001_00-0000000000000000")
            PkgArchive.open(repacked).use { other ->
                assertArrayEquals(enc.readBytes(), other.readItemBytes(requireNotNull(other.findItem("USRDIR/ISO.BIN.ENC"))))
            }
            assertNotNull(pkg.findItem("PARAM.SFO"))
            assertArrayEquals(config.readBytes(), pkg.readItemBytes(requireNotNull(pkg.findItem("USRDIR/CONFIG"))))
        }
        val before = out.readBytes()
        assertTrue(runCatching { build(key) }.isFailure)
        assertArrayEquals(before, out.readBytes())
        assertFalse(temp.root.listFiles().orEmpty().any { it.name.startsWith(".cdk-") })
    }

    @Test
    fun digitalBuildBlocksMissingKeysThenPacksTransformedDocumentAndLicense() = runBlocking {
        val folder = temp.newFolder("game")
        val root = File(folder, IsoKit.gameRoot).apply { mkdir() }
        val doc = SfoTemplateFactory.createPreset(SfoPresetKind.GAME_DISC, "Game", "BLUS12345")
        File(root, "PARAM.SFO").writeBytes(SfoWriter.write(doc))
        File(root, "USRDIR").mkdir()
        File(root, "USRDIR/EBOOT.BIN").writeBytes(ByteArray(256) { it.toByte() })
        val out = File(temp.root, "digital.pkg")
        val cid = "UP0001-NPUB12345_00-0000000000000000"
        assertTrue(delegate.auditCfw2Ofw(folder).missingKeys)
        val failure = runCatching { delegate.convertDiscToDigitalPkg(folder, out, cid) }.exceptionOrNull()
        assertTrue(failure is Cfw2OfwBlockedException && failure.missingKeys)
        assertFalse(out.exists())
        val onlyEdat = UserKeySet(npdrmKeys = mapOf(UserKeySet.KEY_EDAT_DEV_KLIC to ByteArray(16) { (it + 9).toByte() }))
        val payload = ScetoolKeyParser.serialize(onlyEdat)
        vault.saveRawPayload(payload.first, null)
        assertTrue(delegate.auditCfw2Ofw(folder, resignEboot = false).canConvert)
        assertEquals(setOf(Cfw2OfwIssue.MISSING_SIGNING_KEY), delegate.auditCfw2Ofw(folder, resignEboot = true).blockers)
        populateSyntheticVault(vault)
        assertTrue(delegate.auditCfw2Ofw(folder).canConvert)
        delegate.convertDiscToDigitalPkg(folder, out, cid)
        PkgArchive.open(out).use { pkg ->
            val bytes = pkg.readItemBytes(requireNotNull(pkg.findItem("PARAM.SFO")))
            assertEquals("NPUB12345", SfoParser.parse(bytes).getString("TITLE_ID"))
            assertNotNull(pkg.findItem("LICDIR/LIC.EDAT"))
            assertNotNull(pkg.findItem("USRDIR/EBOOT.BIN"))
        }
        val iso = File(temp.root, "game.iso")
        IsoKit().buildFromFolder(folder, iso)
        val fromIso = File(temp.root, "from-image.pkg")
        val update = File(temp.root, "update.pkg")
        val patch = ByteArray(300000) { it.toByte() }
        PkgPacker().packEntries(listOf(
            PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(doc)),
            PkgVirtualEntry.FromBytes("USRDIR/patch.bin", patch),
        ), update, PackOptions(contentId = "UP0001-BLUS12345_00-0000000000000000"))
        var checked = false
        val streaming = IsoToPkgBridgeDelegate(runtime, vault) { stage ->
            assertFalse(File(stage, "disc").exists())
            assertFalse(File(stage, "update").exists())
            assertEquals(setOf("LIC.DAT", "LIC.EDAT"), stage.list().orEmpty().toSet())
            checked = true
        }
        streaming.convertDiscToDigitalPkg(iso, fromIso, cid, update)
        assertTrue(checked)
        PkgArchive.open(fromIso).use { pkg ->
            assertNotNull(pkg.findItem("LICDIR/LIC.EDAT"))
            assertArrayEquals(patch, pkg.readItemBytes(requireNotNull(pkg.findItem("USRDIR/patch.bin"))))
            assertArrayEquals(File(root, "USRDIR/EBOOT.BIN").readBytes(),
                pkg.readItemBytes(requireNotNull(pkg.findItem("USRDIR/EBOOT.BIN"))))
        }
        assertArrayEquals(SfoWriter.write(doc), File(root, "PARAM.SFO").readBytes())
        val nestedUpdate = File(temp.root, "update-nested.pkg")
        PkgPacker().packEntries(listOf(
            PkgVirtualEntry.FromBytes("${IsoKit.gameRoot}/PARAM.SFO", SfoWriter.write(doc)),
            PkgVirtualEntry.FromBytes("${IsoKit.gameRoot}/USRDIR/patch.bin", patch),
        ), nestedUpdate, PackOptions(contentId = "UP0001-BLUS12345_00-0000000000000000", contentType = 0x10))
        assertTrue(delegate.auditCfw2Ofw(iso, nestedUpdate).canConvert)
        assertFalse(temp.root.listFiles().orEmpty().any { it.name.startsWith(".cdk-") })
    }
}
