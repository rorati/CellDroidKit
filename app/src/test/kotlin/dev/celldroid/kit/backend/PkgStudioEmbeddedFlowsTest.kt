package dev.celldroid.kit.backend

import android.content.ContextWrapper
import dev.celldroid.core.crypto.EcCurveParams
import dev.celldroid.core.crypto.GenericEcdsa160
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.ScetoolKeyEntry
import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.SelfInspector
import dev.celldroid.core.service.MergeConflictPolicy
import dev.celldroid.core.service.MergeOptions
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgBatchListener
import dev.celldroid.core.service.PkgMultiPartPacker
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.UnpackFolderNaming
import dev.celldroid.core.service.UnpackPreset
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.kit.crypto.InMemoryUserKeyVault
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.PkgPackRequest
import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.model.SfoValueType
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.storage.PkgStudioSubdir
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.screens.pkgstudio.PkgModifyTool
import dev.celldroid.kit.ui.screens.pkgstudio.PkgStudioController
import dev.celldroid.kit.ui.screens.pkgstudio.PkgStudioEvent
import dev.celldroid.kit.ui.screens.pkgstudio.PkgStudioTab
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random

class PkgStudioEmbeddedFlowsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: InMemoryPkgPreferencesStore
    private lateinit var repo: RealPkgWorkspaceRepository
    private lateinit var controller: PkgStudioController
    private lateinit var rootDir: File

    private val contentIdBase = "UP0001-CELS00001_00-0000000000000001"
    private val contentIdCustom = ContentIdValidator.CUSTOM_PATH_DEFAULT_CONTENT_ID
    private val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + Random(11).nextBytes(256)
    private val picBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + Random(12).nextBytes(512)
    private val ebootBytes = Random(13).nextBytes(48_000)
    private val dataBytes = Random(14).nextBytes(24_000)

    @Before
    fun setUp() {
        rootDir = File(tmp.root, "CellDroidKit").apply { mkdirs() }
        CellDroidWorkspaceDirs.ensureWorkspaceStructure(rootDir)
        store = InMemoryPkgPreferencesStore()
        runBlocking {
            store.updatePreferences { it.copy(defaultOutputDir = rootDir.absolutePath, backupSfoOnSave = true) }
        }
        val storage = StorageAccessManager(ContextWrapper(null))
        val coordinator = PkgTaskCoordinator(scope, store)
        repo = RealPkgWorkspaceRepository(
            preferencesStore = store,
            storageAccessManager = storage,
            cryptoProvider = PkgCryptoProvider(),
            taskCoordinator = coordinator,
        )
        controller = PkgStudioController(
            context = null,
            scope = scope,
            repository = repo,
            preferencesStore = store,
            storageAccessManager = storage,
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private suspend fun waitUntil(timeoutMs: Long = 20_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(25)
            }
        }
    }

    private fun standardFolder(name: String = "src_std", title: String = "CellDroid Sample"): File {
        val dir = tmp.newFolder(name)
        val doc = SfoDocument(
            listOf(
                SfoEntry.string("TITLE", title, 128),
                SfoEntry.string("TITLE_ID", "CELS00001", 16),
                SfoEntry.string("CATEGORY", "HG", 4),
                SfoEntry.string("APP_VER", "01.00", 8),
                SfoEntry.string("CONTENT_ID", contentIdBase, 48),
                SfoEntry.int32("PARENTAL_LEVEL", 1),
            ),
        )
        File(dir, "PARAM.SFO").writeBytes(SfoWriter.write(doc))
        File(dir, "ICON0.PNG").writeBytes(pngHeader)
        File(dir, "PIC1.PNG").writeBytes(picBytes)
        File(dir, "USRDIR").mkdirs()
        File(dir, "USRDIR/EBOOT.BIN").writeBytes(ebootBytes)
        File(dir, "USRDIR/asset.bin").writeBytes(dataBytes)
        return dir
    }

    private fun customHddFolder(): File {
        val dir = tmp.newFolder("src_custom")
        val target = File(dir, "dev_hdd0/game/TESTCUSTOM/USRDIR")
        target.mkdirs()
        File(target, "readme.txt").writeText("Custom HDD install payload")
        File(target, "payload.bin").writeBytes(Random(22).nextBytes(8192))
        return dir
    }

    @Test
    fun packInspectVerifyHashesAuditExtractAndResignEndToEnd() = runBlocking {
        val stdDir = standardFolder()
        controller.loadPackerSourceFolder(stdDir)
        waitUntil { repo.folderDraft.value?.sourceDir == stdDir }

        val packagesDir = controller.ensureSubdir(PkgStudioSubdir.PACKAGES)
        val outStd = File(packagesDir, "sample_std.pkg")
        controller.startPackLocal(
            sourceDir = stdDir,
            requestedOutputFile = outStd,
            request = PkgPackRequest(
                contentId = contentIdBase,
                outputMode = PkgOutputMode.DEBUG_STANDARD,
                packProfile = PkgPackProfile.STANDARD_APP,
                splitFat32 = false,
            ),
        )
        waitUntil { controller.session.value.lastPackResult != null && repo.activeTask.value == null }
        assertTrue(outStd.isFile)

        val customDir = customHddFolder()
        controller.loadPackerSourceFolder(customDir)
        waitUntil { repo.folderDraft.value?.sourceDir == customDir }
        val outCustom = File(packagesDir, "custom_hdd.pkg")
        controller.startPackLocal(
            sourceDir = customDir,
            requestedOutputFile = outCustom,
            request = PkgPackRequest(
                contentId = contentIdCustom,
                outputMode = PkgOutputMode.FINALIZED_HAN,
                packProfile = PkgPackProfile.CUSTOM_HDD_PATH,
                splitFat32 = false,
            ),
        )
        waitUntil { outCustom.isFile && repo.activeTask.value == null }
        assertTrue(repo.verifyPackage(outCustom, verifyHanSignature = true).isValid)

        controller.openLocalPackage(outStd)
        waitUntil { !controller.session.value.isInspectingPkg && repo.inspection.value?.sourcePath == outStd.absolutePath }
        val inspected = repo.inspection.value!!
        assertEquals("CellDroid Sample", inspected.summary.title)
        assertNotNull(inspected.icon0Bytes)
        assertNotNull(inspected.pic1Bytes)
        assertNotNull(repo.packageAudit.value)

        controller.verifyCurrentPackage(verifyHanSignature = true)
        waitUntil {
            repo.integrityStates.value[outStd.absolutePath] == PkgIntegrityState.VALID &&
                repo.activeTask.value == null
        }

        controller.computeCurrentHashes()
        waitUntil {
            !controller.session.value.isComputingHashes &&
                repo.hashesByPath.value[outStd.absolutePath] != null
        }
        val hashes = repo.hashesByPath.value[outStd.absolutePath]!!
        assertEquals(64, hashes.sha256Hex.length)
        assertEquals(40, hashes.sha1Hex.length)

        val extractedRoot = controller.ensureSubdir(PkgStudioSubdir.EXTRACTED)
        controller.selectAllTreeFiles(setOf("PARAM.SFO"))
        controller.extractCurrentLocal(selectedOnly = true)
        waitUntil { repo.activeTask.value == null && extractedRoot.listFiles().orEmpty().any { it.name.contains("_sel") } }
        val selDir = extractedRoot.listFiles()!!.first { it.name.contains("_sel") }
        assertTrue(File(selDir, "PARAM.SFO").isFile)
        assertFalse(File(selDir, "USRDIR/EBOOT.BIN").exists())

        controller.extractCurrentLocal(selectedOnly = false)
        waitUntil { repo.activeTask.value == null && extractedRoot.listFiles().orEmpty().count { it.isDirectory } >= 2 }

        controller.resignCurrentLocal(PkgOutputMode.FINALIZED_HAN)
        val convertedHan = File(packagesDir, "sample_std_han.pkg")
        waitUntil { convertedHan.isFile && repo.activeTask.value == null }
        assertTrue(repo.verifyPackage(convertedHan, verifyHanSignature = true).isValid)

        controller.closeInspectedPackage()
        assertNull(repo.inspection.value)
    }

    @Test
    fun patchDiffMergeAndBatchExecuteThroughController() = runBlocking {
        val packagesDir = controller.ensureSubdir(PkgStudioSubdir.PACKAGES)
        val basePkg = File(packagesDir, "base.pkg")
        val dlcDir = tmp.newFolder("dlc_src").apply {
            val sfo = SfoDocument(
                listOf(
                    SfoEntry.string("TITLE", "CellDroid DLC", 128),
                    SfoEntry.string("TITLE_ID", "CELS00001", 16),
                    SfoEntry.string("CATEGORY", "GD", 4),
                    SfoEntry.string("APP_VER", "01.01", 8),
                    SfoEntry.string("CONTENT_ID", contentIdBase, 48),
                ),
            )
            File(this, "PARAM.SFO").writeBytes(SfoWriter.write(sfo))
            File(this, "USRDIR").mkdirs()
            File(this, "USRDIR/dlc.dat").writeBytes(Random(55).nextBytes(4096))
        }
        val dlcPkg = File(packagesDir, "dlc.pkg")
        repo.packFolder(standardFolder(), basePkg, PkgPackRequest(contentId = contentIdBase))
        repo.packFolder(dlcDir, dlcPkg, PkgPackRequest(contentId = contentIdBase))

        val injectFile = tmp.newFile("extra.dat").apply { writeText("injected-content") }
        controller.openPatchWithFile(basePkg, injectFile)
        val draft = controller.session.value.patchDraft!!
        val patchedOut = File(packagesDir, controller.suggestUniquePatchName(basePkg))
        controller.applyPatch(patchedOut, listOfNotNull(draft.replacement))
        waitUntil { patchedOut.isFile && repo.activeTask.value == null }

        controller.openPatchRemovals(patchedOut, setOf("USRDIR/asset.bin"))
        val removedOut = File(packagesDir, "base_removed.pkg")
        controller.applyPatch(removedOut, emptyList())
        waitUntil { removedOut.isFile && repo.activeTask.value == null }
        val removedInspection = repo.inspectPackage(removedOut)
        assertFalse(removedInspection.inspection.items.any { it.path == "USRDIR/asset.bin" })
        assertTrue(removedInspection.inspection.items.any { it.path == "USRDIR/extra.dat" })

        controller.startDiffComparison(basePkg, removedOut)
        waitUntil { controller.session.value.diffReport != null }
        val diff = controller.session.value.diffReport!!
        assertTrue(diff.itemChanges.removed.contains("USRDIR/asset.bin"))
        assertTrue(diff.itemChanges.added.contains("USRDIR/extra.dat"))
        controller.cancelOrClearDiff()
        assertNull(controller.session.value.diffReport)
        assertNull(controller.session.value.diffFirstRef)

        controller.preloadForMerge(basePkg)
        assertEquals(PkgStudioTab.MODIFY, controller.session.value.activeTab)
        assertEquals(PkgModifyTool.MERGE, controller.session.value.activeModifyTool)
        assertTrue(controller.addMergePackage(dlcPkg))
        assertFalse(controller.addMergePackage(dlcPkg))
        controller.moveMergePackageUp(1)
        assertEquals(dlcPkg, controller.session.value.mergeSourcePackages[0])
        controller.moveMergePackageDown(0)
        assertEquals(basePkg, controller.session.value.mergeSourcePackages[0])

        val mergeOpts = MergeOptions(
            finalized = true,
            conflictPolicy = MergeConflictPolicy.KEEP_LAST,
            mergeParamSfo = true,
            splitFat32 = false,
        )
        val mergePlan = controller.planMerge(listOf(basePkg, dlcPkg), mergeOpts)
        assertEquals(2, mergePlan.sourceCount)
        val mergedOut = File(packagesDir, "merged_output.pkg")
        val mergeResult = controller.executeMerge(listOf(basePkg, dlcPkg), mergedOut, mergeOpts)
        assertTrue(mergedOut.isFile)
        assertEquals("CellDroid DLC", repo.inspectPackage(mergeResult.outputFiles.first()).sfo?.title)

        val batchOutDir = File(tmp.root, "batch_converted").apply { mkdirs() }
        val batchSrcDir = File(tmp.root, "batch_input").apply { mkdirs() }
        basePkg.copyTo(File(batchSrcDir, "one.pkg"), overwrite = true)
        dlcPkg.copyTo(File(batchSrcDir, "two.pkg"), overwrite = true)
        controller.setConvertBatchSourceDir(batchSrcDir)
        controller.setConvertBatchOutputDir(batchOutDir)
        controller.executeBatchConvertOrVerify(verifyOnly = false, targetMode = PkgOutputMode.FINALIZED_HAN)
        waitUntil { File(batchOutDir, "two.pkg").isFile && repo.activeTask.value == null }
        assertTrue(File(batchOutDir, "one.pkg").isFile)
    }

    @Test
    fun sfoFat32AndExternalUriRoutingWorkEndToEnd() = runBlocking {
        controller.createSfoFromPreset(
            kind = SfoPresetKind.HOMEBREW_APP,
            title = "Initial Preset",
            titleId = "PRES00001",
            appVer = "01.00",
            version = "01.00",
            systemVersion = "04.9000",
        )
        waitUntil { repo.sfoEditor.value != null }
        val sfoState = repo.sfoEditor.value!!
        assertEquals(controller.ensureSubdir(PkgStudioSubdir.SFO), sfoState.file.parentFile)

        val fields = RealPkgWorkspaceRepository.toSfoFields(sfoState.document).map { f ->
            if (f.key == "TITLE") f.copy(value = "Updated Preset") else f
        } + SfoFieldUi("CUSTOM_NOTE", "Note", "ok", SfoValueType.UTF8, maxLength = 32, isGuided = false)
        controller.saveSfoChanges(sfoState.file, fields)
        waitUntil { !controller.session.value.isSavingSfo && controller.session.value.sfoSavedNotice != null }
        assertTrue(sfoState.file.isFile)
        val secondPassFields = fields.map { f ->
            if (f.key == "TITLE") f.copy(value = "Updated Preset V2") else f
        }
        controller.saveSfoChanges(sfoState.file, secondPassFields)
        waitUntil { !controller.session.value.isSavingSfo && controller.session.value.sfoSavedNotice != null }
        val bakFile = File(sfoState.file.parentFile, "${sfoState.file.name}.bak")
        assertTrue(bakFile.isFile)
        assertEquals("Updated Preset", SfoParser.parse(bakFile.readBytes()).title)
        assertEquals("Updated Preset V2", SfoParser.parse(sfoState.file.readBytes()).title)

        controller.exportSfoXml(sfoState.file, fields)
        waitUntil {
            controller.ensureSubdir(PkgStudioSubdir.SFO).listFiles().orEmpty()
                .any { it.extension.equals("xml", ignoreCase = true) }
        }
        val exportedXml = controller.ensureSubdir(PkgStudioSubdir.SFO).listFiles()!!
            .first { it.extension.equals("xml", ignoreCase = true) }
        controller.importSfoXml(exportedXml)
        waitUntil { repo.sfoEditor.value?.document?.title == "Updated Preset" }
        assertEquals(sfoState.file, repo.sfoEditor.value?.file)

        val pkgFile = File(controller.ensureSubdir(PkgStudioSubdir.PACKAGES), "sfo_pkg.pkg")
        repo.packFolder(standardFolder(), pkgFile, PkgPackRequest(contentId = contentIdBase))
        controller.openLocalPackage(pkgFile)
        waitUntil { !controller.session.value.isInspectingPkg && repo.inspection.value != null }
        controller.editInspectedPackageSfo()
        assertEquals(PkgStudioTab.MODIFY, controller.session.value.activeTab)
        assertEquals(PkgModifyTool.SFO_EDITOR, controller.session.value.activeModifyTool)
        val pkgSfo = repo.sfoEditor.value!!
        val pkgFields = RealPkgWorkspaceRepository.toSfoFields(pkgSfo.document).map { f ->
            if (f.key == "TITLE") f.copy(value = "Patched In Studio") else f
        }
        controller.saveSfoChanges(pkgSfo.file, pkgFields)
        waitUntil { !controller.session.value.isSavingSfo && repo.activeTask.value == null }
        val sfoPatchedPkg = File(controller.ensureSubdir(PkgStudioSubdir.PACKAGES), "sfo_pkg_sfo.pkg")
        assertTrue(sfoPatchedPkg.isFile)
        assertEquals("Patched In Studio", repo.inspectPackage(sfoPatchedPkg).sfo?.title)

        val fatInput = File(tmp.root, "fat_sample.pkg").apply { writeBytes(Random(99).nextBytes(200_000)) }
        val fatDir = controller.ensureSubdir(PkgStudioSubdir.FAT32)
        val fatOutBase = File(fatDir, "fat_sample.pkg")
        controller.executeFat32Local(
            isSplit = true,
            sourceFile = fatInput,
            outputTarget = fatOutBase,
            partSizeBytes = 64 * 1024L,
            deleteSourceAfter = false,
        )
        waitUntil { controller.session.value.lastFat32SplitParts.isNotEmpty() && repo.activeTask.value == null }
        val parts = controller.session.value.lastFat32SplitParts
        assertTrue(parts.size >= 3)
        assertTrue(parts.all { it.parentFile == fatDir && it.name.contains(".666") })

        val joinedDest = File(fatDir, "fat_rejoined.pkg")
        controller.executeFat32Local(
            isSplit = false,
            sourceFile = parts.first(),
            outputTarget = joinedDest,
        )
        waitUntil { controller.session.value.lastFat32JoinFile != null && repo.activeTask.value == null }
        val joinedFile = controller.session.value.lastFat32JoinFile!!
        assertArrayEquals(fatInput.readBytes(), joinedFile.readBytes())

        // Verify deleteSourceAfter removes source only after split succeeds and .66600 deduplication preserves existing parts
        val disposableInput = File(tmp.root, "disposable.pkg").apply { writeBytes(Random(100).nextBytes(150_000)) }
        controller.executeFat32Local(
            isSplit = true,
            sourceFile = disposableInput,
            outputTarget = fatOutBase,
            partSizeBytes = 64 * 1024L,
            deleteSourceAfter = true,
        )
        waitUntil { !disposableInput.exists() && repo.activeTask.value == null }
        assertTrue(parts.first().isFile)
        assertTrue(controller.session.value.lastFat32SplitParts.first().name != parts.first().name)

        // Verify uniqueFile detects collision against existing .66600 split parts
        val splitCollisionBase = File(fatDir, "split_only.pkg.66600").apply { writeText("part0") }
        assertTrue(splitCollisionBase.isFile)
        val nonColliding = PkgStudioController.uniqueFile(fatDir, "split_only", "", ".pkg")
        assertEquals("split_only_2.pkg", nonColliding.name)

        assertTrue(controller.canHandleExternalExtension("pkg", "test.pkg"))
        assertTrue(controller.canHandleExternalExtension("66600", "game.pkg.66600"))
        assertTrue(controller.canHandleExternalExtension("sfo", "PARAM.SFO"))
        assertTrue(controller.canHandleExternalExtension("xml", "sfo.xml"))
        assertFalse(controller.canHandleExternalExtension("iso", "disc.iso"))
        assertFalse(controller.canHandleExternalExtension("cdk", "plugin.cdk"))

        val firstFile = PkgStudioController.uniqueFile(fatDir, "dup", "", ".pkg").apply { writeText("a") }
        val secondFile = PkgStudioController.uniqueFile(fatDir, "dup", "", ".pkg")
        assertEquals("dup.pkg", firstFile.name)
        assertEquals("dup_2.pkg", secondFile.name)
        val firstDir = PkgStudioController.uniqueDir(fatDir, "folder").apply { mkdirs() }
        val secondDir = PkgStudioController.uniqueDir(fatDir, "folder")
        assertEquals("folder", firstDir.name)
        assertEquals("folder_2", secondDir.name)

        assertTrue(PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE > 0L)
    }

    @Test
    fun goalTabsResignSplitBatchUnpackAndRecentRoutingWork() = runBlocking {
        assertEquals(PkgStudioTab.OPEN, controller.session.value.activeTab)

        controller.selectTab(PkgStudioTab.USB_FAT32)
        assertEquals(PkgStudioTab.USB_FAT32, controller.session.value.activeTab)

        controller.openModifyTool(PkgModifyTool.PATCH)
        assertEquals(PkgStudioTab.MODIFY, controller.session.value.activeTab)
        assertEquals(PkgModifyTool.PATCH, controller.session.value.activeModifyTool)

        val packagesDir = controller.ensureSubdir(PkgStudioSubdir.PACKAGES)
        val pkg = File(packagesDir, "goal_sample.pkg")
        repo.packFolder(standardFolder(), pkg, PkgPackRequest(contentId = contentIdBase))

        controller.openRecentEntry(pkg.absolutePath)
        waitUntil { !controller.session.value.isInspectingPkg && repo.inspection.value?.sourcePath == pkg.absolutePath }
        assertEquals(PkgStudioTab.OPEN, controller.session.value.activeTab)

        // Empty selection extraction must be a safe no-op
        controller.clearTreeSelection()
        controller.extractCurrentLocal(selectedOnly = true)
        delay(80)
        assertNull(controller.session.value.lastExtractResult)

        // Split output on resignLocalFile creates .66600+ parts cleanly
        controller.resignLocalFile(
            sourceFile = pkg,
            targetMode = PkgOutputMode.FINALIZED_HAN,
            splitFat32 = true,
            maxPartBytes = 24 * 1024L,
        )
        waitUntil { controller.session.value.lastConvertResult != null && repo.activeTask.value == null }
        val convertFiles = controller.session.value.lastConvertResult!!.outputFiles
        assertTrue(convertFiles.size >= 2)
        assertTrue(convertFiles.all { it.isFile && ".666" in it.name })

        // Batch unpack with ROOT_INFO_MEDIA preset & TITLE_ID naming
        val batchSrc = File(tmp.root, "unpack_src").apply { mkdirs() }
        val batchOut = File(tmp.root, "unpack_out").apply { mkdirs() }
        pkg.copyTo(File(batchSrc, "sample.pkg"), overwrite = true)
        controller.setBatchUnpackSourceDir(batchSrc)
        controller.setBatchUnpackOutputDir(batchOut)
        controller.executeBatchUnpack(
            preset = UnpackPreset.ROOT_INFO_MEDIA,
            naming = UnpackFolderNaming.TITLE_ID,
            cumulativeIntoSingleFolder = false,
        )
        waitUntil { controller.session.value.lastBatchUnpackSummary != null && repo.activeTask.value == null }
        assertEquals(1, controller.session.value.lastBatchUnpackSummary!!.successCount)
        val extractedTitleDir = File(batchOut, "CELS00001")
        assertTrue(File(extractedTitleDir, "PARAM.SFO").isFile)
        assertFalse(File(extractedTitleDir, "USRDIR/EBOOT.BIN").exists())
    }

    @Test
    fun diffFirstPickGuardZeroCopyAutoSignAndMultiPartRollbackWork() = runBlocking {
        // #10-C1: selecting only 1st (or 2nd) package must NOT launch comparePackageRefs("", "")
        val emittedEvents = CopyOnWriteArrayList<PkgStudioEvent>()
        val collectJob = scope.launch {
            controller.events.collect { emittedEvents += it }
        }
        delay(20)

        controller.setDiffFirstSelection("/tmp/first.pkg", "first.pkg")
        assertEquals("/tmp/first.pkg", controller.session.value.diffFirstRef)
        assertEquals("first.pkg", controller.session.value.diffFirstLabel)
        assertFalse(controller.session.value.isComparingDiff)
        assertNull(controller.session.value.diffReport)

        controller.startDiffRefs("", "", "first.pkg", "")
        delay(40)
        assertFalse(controller.session.value.isComparingDiff)
        assertTrue(emittedEvents.isEmpty())

        controller.cancelOrClearDiff()
        controller.setDiffSecondSelection("/tmp/second.pkg", "second.pkg")
        assertNull(controller.session.value.diffFirstRef)
        assertEquals("/tmp/second.pkg", controller.session.value.diffSecondRef)
        assertFalse(controller.session.value.isComparingDiff)
        collectJob.cancel()

        // #10-C3: zero-copy fileOverrides auto-signing packs signed SELF without mutating sourceDir ELF
        val hex = { s: String -> ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() } }
        val curve = EcCurveParams(
            name = "test-secp160r1",
            p = hex("ffffffffffffffffffffffffffffffff7fffffff"),
            a = hex("ffffffffffffffffffffffffffffffff7ffffffc"),
            b = hex("1c97befc54bd7a8b65acf89f81d4d4adc565fa45"),
            n = hex("0100000000000000000001f4c8f927aed3ca752257"),
            gx = hex("4a96b5688ef573284664698968c38bb913cbfc82"),
            gy = hex("23a628553168947d59dcc912042351377ac5fb32"),
        )
        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val pub = GenericEcdsa160.derivePublicKey(curve, priv)
        val keySet = UserKeySet(
            scetoolKeys = listOf(
                ScetoolKeyEntry(
                    name = "synth_self",
                    erk = ByteArray(32) { (0x11 + it).toByte() },
                    riv = ByteArray(16) { (0x51 + it).toByte() },
                    pub = pub,
                    priv = priv,
                    ctype = 7,
                ),
            ),
            curves = mapOf(7 to curve),
        )
        val (kTxt, cTxt) = ScetoolKeyParser.serialize(keySet)
        val vault = InMemoryUserKeyVault().apply { saveRawPayload(kTxt, cTxt) }
        val autoSignController = PkgStudioController(
            context = null,
            scope = scope,
            repository = repo,
            preferencesStore = store,
            storageAccessManager = StorageAccessManager(ContextWrapper(null)),
            userKeyVault = vault,
        )

        val autoSrc = standardFolder("src_autosign")
        val rawElf = ByteArray(512) { (it and 0xFF).toByte() }.also {
            it[0] = 0x7F
            it[1] = 'E'.code.toByte()
            it[2] = 'L'.code.toByte()
            it[3] = 'F'.code.toByte()
        }
        val srcEboot = File(autoSrc, "USRDIR/EBOOT.BIN").apply { writeBytes(rawElf) }
        val outAutoPkg = File(autoSignController.ensureSubdir(PkgStudioSubdir.PACKAGES), "autosigned.pkg")
        autoSignController.startPackLocal(
            sourceDir = autoSrc,
            requestedOutputFile = outAutoPkg,
            request = PkgPackRequest(
                contentId = contentIdBase,
                outputMode = PkgOutputMode.DEBUG_STANDARD,
                packProfile = PkgPackProfile.STANDARD_APP,
                autoSignExecutables = true,
            ),
        )
        waitUntil { autoSignController.session.value.lastPackResult != null && repo.activeTask.value == null }
        assertTrue(outAutoPkg.isFile)
        assertArrayEquals("Source ELF must remain untouched on disk", rawElf, srcEboot.readBytes())

        val unpackAutoDir = tmp.newFolder("unpacked_autosign")
        PkgUnpacker().unpack(outAutoPkg, unpackAutoDir)
        assertEquals(BinaryKind.SELF, SelfInspector.inspectFile(File(unpackAutoDir, "USRDIR/EBOOT.BIN")).kind)
        assertArrayEquals(dataBytes, File(unpackAutoDir, "USRDIR/asset.bin").readBytes())

        // #10-M6 + Wave 2 #1: uniqueFile detects ANY _part*.pkg or .666* collision,
        // pre-existing _part02.pkg is rejected before batchPack without overwriting/deleting it,
        // and mid-batch failure deletes only newly created _part01.pkg.
        val collisionDir = tmp.newFolder("multipart_collision")
        val preExistingPart2 = File(collisionDir, "chunked_part02.pkg").apply { writeText("keep-part2-intact") }
        File(collisionDir, "split_late.pkg.66603").writeText("keep-66603")
        assertEquals("chunked_2.pkg", PkgStudioController.uniqueFile(collisionDir, "chunked", "", ".pkg").name)
        assertEquals("split_late_2.pkg", PkgStudioController.uniqueFile(collisionDir, "split_late", "", ".pkg").name)

        val multiSrc = standardFolder("src_multipart_fail").apply {
            File(this, "USRDIR/chunk_a.bin").writeBytes(Random(71).nextBytes(300 * 1024))
            File(this, "USRDIR/chunk_b.bin").writeBytes(Random(72).nextBytes(300 * 1024))
        }
        try {
            PkgMultiPartPacker().packMultiPart(
                sourceDir = multiSrc,
                outputBaseFile = File(collisionDir, "chunked.pkg"),
                options = PackOptions(contentId = contentIdBase),
                maxPkgBytes = 512 * 1024L,
            )
            fail("Esperava falha imediata quando chunked_part02.pkg já existe")
        } catch (_: IOException) {
            assertFalse(File(collisionDir, "chunked_part01.pkg").exists())
            assertTrue(preExistingPart2.isFile)
            assertEquals("keep-part2-intact", preExistingPart2.readText())
        }

        val multiOutDir = tmp.newFolder("multipart_rollback")
        try {
            PkgMultiPartPacker().packMultiPart(
                sourceDir = multiSrc,
                outputBaseFile = File(multiOutDir, "roll.pkg"),
                options = PackOptions(contentId = contentIdBase),
                maxPkgBytes = 512 * 1024L,
                listener = PkgBatchListener { progress ->
                    if (progress.completedTasks == 1) {
                        assertTrue(File(multiOutDir, "roll_part01.pkg").isFile)
                        File(multiSrc, "USRDIR/chunk_b.bin").delete()
                    }
                },
            )
            fail("Esperava falha na parte 2 após remoção do arquivo de origem")
        } catch (_: IOException) {
            assertFalse("Parte 1 criada nesta operação deve ser apagada no rollback", File(multiOutDir, "roll_part01.pkg").exists())
        }

        // Wave 3 #1: concurrently created _part02.pkg (after pre-flight, during part 1) is rejected via CREATE_NEW
        // without overwriting or deleting _part02.pkg, while rolling back ONLY the owned _part01.pkg.
        val concurrentSrc = standardFolder("src_multipart_concurrent").apply {
            File(this, "USRDIR/chunk_a.bin").writeBytes(Random(73).nextBytes(300 * 1024))
            File(this, "USRDIR/chunk_b.bin").writeBytes(Random(74).nextBytes(300 * 1024))
        }
        val concurrentOutDir = tmp.newFolder("multipart_concurrent_out")
        val concurrentPart2 = File(concurrentOutDir, "race_part02.pkg")
        val concurrentPart2Bytes = "concurrent-external-part2-untouched".toByteArray()
        try {
            PkgMultiPartPacker().packMultiPart(
                sourceDir = concurrentSrc,
                outputBaseFile = File(concurrentOutDir, "race.pkg"),
                options = PackOptions(contentId = contentIdBase),
                maxPkgBytes = 512 * 1024L,
                listener = PkgBatchListener { progress ->
                    if (progress.completedTasks == 1 && !concurrentPart2.exists()) {
                        assertTrue(File(concurrentOutDir, "race_part01.pkg").isFile)
                        concurrentPart2.writeBytes(concurrentPart2Bytes)
                    }
                },
            )
            fail("Esperava falha CREATE_NEW quando race_part02.pkg surge concorrentemente")
        } catch (_: IOException) {
            assertFalse("Parte 1 criada por esta operação deve ser removida no rollback", File(concurrentOutDir, "race_part01.pkg").exists())
            assertTrue("Parte 2 externa concorrente jamais pode ser removida", concurrentPart2.isFile)
            assertArrayEquals(concurrentPart2Bytes, concurrentPart2.readBytes())
        }

        // Ownership-verified rollback: if _part01.pkg was externally replaced with a new inode of the
        // EXACT SAME BYTE SIZE after part 1 completed, rollback must verify fileKey (captured at CREATE_NEW)
        // and refuse to delete the foreign file.
        val foreignReplacedDir = tmp.newFolder("multipart_foreign_replaced")
        val foreignPart1 = File(foreignReplacedDir, "foreign_part01.pkg")
        val foreignPart2 = File(foreignReplacedDir, "foreign_part02.pkg")
        val foreignPart2Bytes = "foreign-blocker-at-part2".toByteArray()
        var expectedSameSizeForeignBytes: ByteArray? = null
        var originalPart1Key: Any? = null
        var replacementPart1Key: Any? = null
        try {
            PkgMultiPartPacker().packMultiPart(
                sourceDir = concurrentSrc,
                outputBaseFile = File(foreignReplacedDir, "foreign.pkg"),
                options = PackOptions(contentId = contentIdBase),
                maxPkgBytes = 512 * 1024L,
                listener = PkgBatchListener { progress ->
                    if (progress.completedTasks == 1 && !foreignPart2.exists()) {
                        val originalSize = foreignPart1.length()
                        assertTrue(originalSize > 0L)
                        originalPart1Key = Files.readAttributes(
                            foreignPart1.toPath(),
                            BasicFileAttributes::class.java,
                            LinkOption.NOFOLLOW_LINKS,
                        ).fileKey()
                        val sameSizeReplacement = ByteArray(originalSize.toInt()) { 0x5A }
                        expectedSameSizeForeignBytes = sameSizeReplacement
                        val staging = File(foreignReplacedDir, "foreign_replacement.tmp").apply {
                            writeBytes(sameSizeReplacement)
                        }
                        Files.move(
                            staging.toPath(),
                            foreignPart1.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                        replacementPart1Key = Files.readAttributes(
                            foreignPart1.toPath(),
                            BasicFileAttributes::class.java,
                            LinkOption.NOFOLLOW_LINKS,
                        ).fileKey()
                        foreignPart2.writeBytes(foreignPart2Bytes)
                    }
                },
            )
            fail("Esperava falha CREATE_NEW na parte 2")
        } catch (_: IOException) {
            val expectedBytes = expectedSameSizeForeignBytes!!
            assertNotNull(originalPart1Key)
            assertNotNull(replacementPart1Key)
            assertNotEquals(originalPart1Key, replacementPart1Key)
            assertTrue("Arquivo externo de mesmo tamanho que substituiu _part01.pkg não pode ser apagado", foreignPart1.isFile)
            assertEquals(expectedBytes.size.toLong(), foreignPart1.length())
            assertArrayEquals(expectedBytes, foreignPart1.readBytes())
            assertArrayEquals(foreignPart2Bytes, foreignPart2.readBytes())
        }

        // Wave 2 #7: diffGeneration ensures a cancelled/stale diff never clobbers a newer comparison's state/report
        val diffPkgA = File(controller.ensureSubdir(PkgStudioSubdir.PACKAGES), "diff_gen_a.pkg")
        val diffPkgB = File(controller.ensureSubdir(PkgStudioSubdir.PACKAGES), "diff_gen_b.pkg")
        val altFolder = standardFolder("src_diff_gen_b", title = "CellDroid Sample B").apply {
            File(this, "USRDIR/extra_gen.bin").writeBytes(Random(88).nextBytes(2048))
        }
        repo.packFolder(standardFolder("src_diff_gen_a"), diffPkgA, PkgPackRequest(contentId = contentIdBase))
        repo.packFolder(altFolder, diffPkgB, PkgPackRequest(contentId = contentIdBase))

        val dispatchOrder = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val firstFinished = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val gatedDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                Dispatchers.IO.dispatch(context, Runnable {
                    val slot = dispatchOrder.incrementAndGet()
                    when (slot) {
                        1 -> {
                            firstEntered.complete(Unit)
                            runBlocking { withTimeout(5_000L) { releaseFirst.await() } }
                        }
                        2 -> {
                            secondEntered.complete(Unit)
                            runBlocking { withTimeout(5_000L) { releaseSecond.await() } }
                        }
                    }
                    try {
                        block.run()
                    } finally {
                        if (slot == 1) firstFinished.complete(Unit)
                    }
                })
            }
        }
        val controllerDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val controllerScope = CoroutineScope(SupervisorJob() + controllerDispatcher)
        try {
            val gatedStorage = StorageAccessManager(ContextWrapper(null))
            val gatedRepo = RealPkgWorkspaceRepository(
                preferencesStore = store,
                storageAccessManager = gatedStorage,
                cryptoProvider = PkgCryptoProvider(),
                taskCoordinator = PkgTaskCoordinator(controllerScope, store),
                ioDispatcher = gatedDispatcher,
            )
            val gatedController = PkgStudioController(
                context = null,
                scope = controllerScope,
                repository = gatedRepo,
                preferencesStore = store,
                storageAccessManager = gatedStorage,
                ioDispatcher = gatedDispatcher,
            )
            val diffEvents = CopyOnWriteArrayList<PkgStudioEvent>()
            val diffEventsJob = controllerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                gatedController.events.collect { diffEvents += it }
            }

            // Start 1st comparison against a missing file (would fail and reset isComparingDiff if not guarded)
            gatedController.startDiffComparison(File(tmp.root, "nonexistent_stale_diff.pkg"), diffPkgA)
            withTimeout(5_000L) { firstEntered.await() }

            // Start 2nd valid comparison before 1st finishes -> cancels 1st and bumps diffGeneration
            gatedController.startDiffComparison(diffPkgA, diffPkgB)
            withTimeout(5_000L) { secondEntered.await() }
            assertTrue(gatedController.session.value.isComparingDiff)

            // Deterministically await stale 1st comparison completion + FIFO continuation drain on controllerDispatcher
            releaseFirst.complete(Unit)
            withTimeout(5_000L) { firstFinished.await() }
            withContext(controllerDispatcher) {}
            assertTrue("Comparação antiga cancelada não pode limpar isComparingDiff da nova", gatedController.session.value.isComparingDiff)
            assertTrue("Comparação antiga não pode emitir erro", diffEvents.isEmpty())

            // Let 2nd comparison finish and publish its report
            releaseSecond.complete(Unit)
            waitUntil { !gatedController.session.value.isComparingDiff && gatedController.session.value.diffReport != null }
            val finalReport = gatedController.session.value.diffReport!!
            assertTrue(finalReport.itemChanges.added.contains("USRDIR/extra_gen.bin"))
            assertTrue(diffEvents.isEmpty())
            diffEventsJob.cancel()
        } finally {
            controllerScope.cancel()
            controllerDispatcher.close()
        }
    }
}
