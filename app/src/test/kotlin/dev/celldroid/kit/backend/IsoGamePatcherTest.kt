package dev.celldroid.kit.backend

import android.content.ContextWrapper
import dev.celldroid.core.crypto.EcCurveParams
import dev.celldroid.core.crypto.GenericEcdsa160
import dev.celldroid.core.crypto.ScetoolKeyEntry
import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.FselfBuilder
import dev.celldroid.core.self.SelfBuildOptions
import dev.celldroid.core.self.SelfInspector
import dev.celldroid.core.self.SelfSignerEngine
import dev.celldroid.core.service.JvmHardwareStateProvider
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.isokit.IsoInspector
import dev.celldroid.kit.crypto.InMemoryUserKeyVault
import dev.celldroid.kit.data.BatchIsoRequest
import dev.celldroid.kit.data.GamePatcherOptions
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.data.IsoGamePatcherDelegate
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

class IsoGamePatcherTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: InMemoryPkgPreferencesStore
    private lateinit var runtime: WorkspaceRuntime
    private lateinit var vault: InMemoryUserKeyVault
    private lateinit var delegate: IsoGamePatcherDelegate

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
        delegate = IsoGamePatcherDelegate(
            runtime = runtime,
            userKeyVault = vault,
            clock = { 1_735_689_600_000L },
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
        )
        val (keysText, curvesText) = ScetoolKeyParser.serialize(keySet)
        targetVault.saveRawPayload(keysText, curvesText)
    }

    private fun syntheticElf64(): ByteArray {
        val ehdr = 64
        val phdr = 56
        val payload = ByteArray(256) { (it * 3 + 7).toByte() }
        val out = ByteArray(ehdr + phdr + payload.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00, FselfBuilder.ELF_MAGIC)
        out[4] = 2
        out[5] = 2
        out[6] = 1
        bb.putShort(0x10, 2)
        bb.putShort(0x12, FselfBuilder.EM_PPC64.toShort())
        bb.putInt(0x14, 1)
        bb.putLong(0x18, 0x10000L)
        bb.putLong(0x20, ehdr.toLong())
        bb.putShort(0x34, ehdr.toShort())
        bb.putShort(0x36, phdr.toShort())
        bb.putShort(0x38, 1)
        bb.putInt(ehdr, 1)
        bb.putLong(ehdr + 0x08, (ehdr + phdr).toLong())
        bb.putLong(ehdr + 0x20, payload.size.toLong())
        bb.putLong(ehdr + 0x28, payload.size.toLong())
        System.arraycopy(payload, 0, out, ehdr + phdr, payload.size)
        return out
    }

    private fun createDiscFolder(
        name: String,
        title: String,
        titleId: String,
        systemVer: String,
        ebootBytes: ByteArray = syntheticElf64(),
        extraModuleBytes: ByteArray? = null,
    ): File {
        val folder = temp.newFolder(name)
        val gameDir = File(folder, "PS3_GAME").apply { mkdirs() }
        val usrDir = File(gameDir, "USRDIR").apply { mkdirs() }
        val doc = SfoTemplateFactory.createPreset(
            kind = SfoPresetKind.GAME_DISC,
            title = title,
            titleId = titleId,
            systemVersion = systemVer,
        )
        File(gameDir, "PARAM.SFO").writeBytes(SfoWriter.write(doc))
        File(usrDir, "EBOOT.BIN").writeBytes(ebootBytes)
        if (extraModuleBytes != null) {
            File(usrDir, "module.sprx").writeBytes(extraModuleBytes)
        }
        return folder
    }

    @Test
    fun patchGameFolderCreatesZipBackupClampsSfoAndReportsMissingSigningKeys() = runBlocking {
        val rawElf = syntheticElf64()
        val folder = createDiscFolder("game_no_keys", "Jogo Sem Chaves", "TEST00001", "04.7500", ebootBytes = rawElf)
        val sfoFile = File(folder, "PS3_GAME/PARAM.SFO")
        val ebootFile = File(folder, "PS3_GAME/USRDIR/EBOOT.BIN")
        val originalSfoBytes = sfoFile.readBytes()

        val result = delegate.patchGameFolder(
            gameFolder = folder,
            options = GamePatcherOptions(
                targetSystemVersion = "03.5500",
                resignExecutables = true,
            ),
        )

        assertTrue(result.backupZipFile.isFile)
        assertTrue(result.sfoModified)
        assertEquals("04.7500", result.previousSystemVersion)
        assertEquals("03.5500", result.updatedSystemVersion)
        assertEquals("03.5500", SfoParser.parse(sfoFile.readBytes()).systemVer)

        // Missing signing keys: zero silent fallback, executables untouched
        assertTrue(result.missingSigningKeys)
        assertEquals(0, result.resignedFiles)
        assertTrue(result.resignedPaths.isEmpty())
        assertArrayEquals(rawElf, ebootFile.readBytes())

        // Verify backup zip captured exact pre-patch PARAM.SFO bytes
        ZipFile(result.backupZipFile).use { zip ->
            val sfoZipEntry = zip.getEntry("PS3_GAME/PARAM.SFO")
            assertNotNull(sfoZipEntry)
            val backedUp = zip.getInputStream(sfoZipEntry).readBytes()
            assertArrayEquals(originalSfoBytes, backedUp)
        }
    }

    @Test
    fun patchGameFolderWithUserKeysResignsElfAndFselfAfterCreatingBackup() = runBlocking {
        populateSyntheticVault(vault)
        val rawElf = syntheticElf64()
        val fselfModule = FselfBuilder.build(rawElf, SelfBuildOptions(npdrm = false))
        val folder = createDiscFolder(
            name = "game_with_keys",
            title = "Jogo Com Chaves",
            titleId = "TEST00002",
            systemVer = "04.8200",
            ebootBytes = rawElf,
            extraModuleBytes = fselfModule,
        )
        val ebootFile = File(folder, "PS3_GAME/USRDIR/EBOOT.BIN")
        val moduleFile = File(folder, "PS3_GAME/USRDIR/module.sprx")
        val originalSfoBytes = File(folder, "PS3_GAME/PARAM.SFO").readBytes()

        val result = delegate.patchGameFolder(
            gameFolder = folder,
            options = GamePatcherOptions(
                targetSystemVersion = "03.5500",
                resignExecutables = true,
                includeSelfAndSprx = true,
            ),
        )

        assertFalse(result.missingSigningKeys)
        assertEquals(2, result.resignedFiles)
        assertEquals(listOf("PS3_GAME/USRDIR/EBOOT.BIN", "PS3_GAME/USRDIR/module.sprx"), result.resignedPaths)
        assertEquals("03.5500", SfoParser.parse(File(folder, "PS3_GAME/PARAM.SFO").readBytes()).systemVer)

        // Both binaries are now signed SELF containers decryptable back to rawElf with the user's vault keys
        assertEquals(BinaryKind.SELF, SelfInspector.inspectFile(ebootFile).kind)
        assertEquals(BinaryKind.SELF, SelfInspector.inspectFile(moduleFile).kind)
        val loadedKeys = vault.load()!!
        try {
            val signer = SelfSignerEngine()
            val decEboot = File(temp.root, "dec_eboot.elf")
            val decMod = File(temp.root, "dec_mod.elf")
            signer.decryptSelfToElf(ebootFile, decEboot, loadedKeys)
            signer.decryptSelfToElf(moduleFile, decMod, loadedKeys)
            assertArrayEquals(rawElf, decEboot.readBytes())
            assertArrayEquals(rawElf, decMod.readBytes())
        } finally {
            loadedKeys.clear()
        }

        // Backup zip holds all 3 pre-patch originals intact
        ZipFile(result.backupZipFile).use { zip ->
            assertArrayEquals(originalSfoBytes, zip.getInputStream(zip.getEntry("PS3_GAME/PARAM.SFO")).readBytes())
            assertArrayEquals(rawElf, zip.getInputStream(zip.getEntry("PS3_GAME/USRDIR/EBOOT.BIN")).readBytes())
            assertArrayEquals(fselfModule, zip.getInputStream(zip.getEntry("PS3_GAME/USRDIR/module.sprx")).readBytes())
        }
    }

    @Test
    fun buildIsosBatchIsolatesInvalidFolderWithoutAbortingValidFolders() = runBlocking {
        val validA = createDiscFolder("batch_valid_a", "Jogo Lote A", "BATA00001", "03.5500")
        val invalidFolder = temp.newFolder("batch_invalid_empty")
        val validB = createDiscFolder("batch_valid_b", "Jogo Lote B", "BATB00002", "03.5500")

        val outDir = temp.newFolder("batch_out")
        val outA = File(outDir, "a.iso")
        val outInvalid = File(outDir, "invalid.iso")
        val outB = File(outDir, "b.iso")

        val results = delegate.buildIsosBatch(
            listOf(
                BatchIsoRequest(sourceDir = validA, outputFile = outA),
                BatchIsoRequest(sourceDir = invalidFolder, outputFile = outInvalid),
                BatchIsoRequest(sourceDir = validB, outputFile = outB),
            ),
        )

        assertEquals(3, results.size)

        assertTrue(results[0].succeeded)
        assertNull(results[0].errorMessage)
        assertNotNull(results[0].result)
        assertTrue(outA.isFile)
        assertEquals("Jogo Lote A", IsoInspector().inspect(outA).sfo?.title)

        assertFalse(results[1].succeeded)
        assertNull(results[1].result)
        assertNotNull(results[1].errorMessage)
        assertFalse(outInvalid.exists())

        assertTrue(results[2].succeeded)
        assertNull(results[2].errorMessage)
        assertNotNull(results[2].result)
        assertTrue(outB.isFile)
        assertEquals("Jogo Lote B", IsoInspector().inspect(outB).sfo?.title)
    }
}
