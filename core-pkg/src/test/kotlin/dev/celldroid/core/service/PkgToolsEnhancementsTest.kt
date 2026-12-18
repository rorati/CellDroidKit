package dev.celldroid.core.service

import dev.celldroid.core.crypto.FileHashCalculator
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.license.EdatContentPkgPlanner
import dev.celldroid.core.license.ExdataPkgPlanner
import dev.celldroid.core.license.LicensePkgMode
import dev.celldroid.core.license.NpdHeaderInspector
import dev.celldroid.core.project.ContentIdSource
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.PkgFolderContentProfile
import dev.celldroid.core.project.PkgFolderMetadataInferrer
import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoFormatter
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPatchTransforms
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PkgToolsEnhancementsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildMinimalNpd(contentId: String, isSdat: Boolean = false, payloadSize: Long = 512L): ByteArray {
        val bytes = ByteArray(160)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00, 0x4E504400) // NPD\0
        bb.putInt(0x04, 2)
        bb.putInt(0x08, 3)
        bb.putInt(0x0C, if (isSdat) 1 else 0)
        val cidBytes = contentId.toByteArray(Charsets.US_ASCII)
        System.arraycopy(cidBytes, 0, bytes, 0x10, minOf(cidBytes.size, 0x30))
        bb.putLong(0x60, payloadSize)
        return bytes
    }

    @Test
    fun npdHeaderInspectorAndFlagDetectionCoverSprxAndSdat() {
        val cid = "UP0001-TEST00001_00-EDATHEADER000001"
        val edatFile = File(tmp.root, "sample.edat").apply { writeBytes(buildMinimalNpd(cid, isSdat = false)) }
        val sdatFile = File(tmp.root, "sample.sdat").apply { writeBytes(buildMinimalNpd(cid, isSdat = true)) }
        val sprxFile = File(tmp.root, "plugin.sprx").apply {
            writeBytes(byteArrayOf(0x53, 0x43, 0x45, 0x00, 0, 0, 0, 2))
        }

        val npdEdat = NpdHeaderInspector.inspectFile(edatFile)
        assertEquals(cid, npdEdat.contentId)
        assertFalse(npdEdat.isSdat)
        assertEquals(512L, npdEdat.payloadSize)

        val npdSdat = NpdHeaderInspector.inspectFile(sdatFile)
        assertTrue(npdSdat.isSdat)

        assertEquals(PkgItemEntry.DEFAULT_EDAT_FLAGS, PkgBuilder.detectFileFlags(edatFile))
        assertEquals(PkgItemEntry.DEFAULT_EDAT_FLAGS, PkgBuilder.detectFileFlags(sdatFile))
        assertEquals(PkgItemEntry.DEFAULT_SELF_FLAGS, PkgBuilder.detectFileFlags(sprxFile))
    }

    @Test
    fun folderMetadataInferrerAndInstallDirectoryTlvWorkEndToEnd() {
        val cid = "EP0002-BLES01234_00-DLCFOLDER0000001"
        val projectDir = tmp.newFolder("BLES01234_DLC01")
        val sfoDoc = SfoTemplateFactory.homebrewApp("DLC Test", "BLES01234", category = "GD").without("APP_VER")
        File(projectDir, "PARAM.SFO").writeBytes(SfoWriter.write(sfoDoc))
        File(projectDir, "USRDIR").mkdirs()
        File(projectDir, "USRDIR/dlc.edat").writeBytes(buildMinimalNpd(cid))
        // Arquivo legado deve ser ignorado na coleta
        File(projectDir, RepackManifest.LEGACY_FILE_NAME).writeText("{}")

        val inferred = PkgFolderMetadataInferrer.infer(projectDir)
        assertEquals(PkgFolderContentProfile.GAME_DATA_DLC, inferred.contentProfile)
        assertEquals(cid, inferred.contentId)
        assertEquals(ContentIdSource.EDAT_HEADER, inferred.contentIdSource)
        assertEquals("BLES01234_DLC01", inferred.installDirectory)

        val outPkg = File(tmp.root, "dlc_out.pkg")
        PkgPacker().pack(
            sourceDir = projectDir,
            outputFile = outPkg,
            options = PackOptions(
                contentId = inferred.contentId,
                contentType = inferred.contentType,
                packageType = inferred.packageType,
                installDirectory = inferred.installDirectory,
                clampMinSystemVersion = "03.4000",
                useManifest = false,
            ),
        )

        val inspection = PkgInspector().inspect(outPkg)
        assertEquals("BLES01234_DLC01", inspection.installDirectory)
        assertEquals("03.4000", inspection.sfo?.systemVer)
        assertTrue(inspection.items.none { it.rawName == RepackManifest.LEGACY_FILE_NAME })
        assertTrue(PkgVerifier().verify(outPkg).isValid)
    }

    @Test
    fun customHddTargetPathWorksWithoutPhysicalDevHdd0Directory() {
        val srcDir = tmp.newFolder("theme_raw")
        File(srcDir, "logo.png").writeBytes(byteArrayOf(1, 2, 3, 4))
        File(srcDir, "sub").mkdirs()
        File(srcDir, "sub/style.css").writeText("body {}")

        val outPkg = File(tmp.root, "custom_target.pkg")
        val res = PkgPacker().pack(
            sourceDir = srcDir,
            outputFile = outPkg,
            options = PackOptions(
                contentId = "CUSTOM-INSTALLER_00-0000000000000001",
                profile = FolderProfile.CUSTOM_PATH,
                customHddTargetPath = "dev_hdd0/tmp/wm_custom",
                useManifest = false,
            ),
        )
        assertEquals(FolderProfile.CUSTOM_PATH, res.profile)
        val inspection = PkgInspector().inspect(outPkg)
        assertTrue(inspection.isCustomPath)
        assertTrue(inspection.items.any { it.rawName == "../../dev_hdd0/tmp/wm_custom/logo.png" })
        assertTrue(inspection.items.any { it.rawName == "../../dev_hdd0/tmp/wm_custom/sub/style.css" })
        assertTrue(PkgVerifier().verify(outPkg).isValid)
    }

    @Test
    fun sfoTemplatesPatchTransformsAndFormatterWork() {
        val ps2 = SfoTemplateFactory.createPreset(SfoPresetKind.CLASSIC_CON2, "Classic Game", "SLUS20001")
        assertEquals("2P", ps2.category)
        assertEquals(0x27, ps2.attribute)
        assertEquals(3, ps2.parentalLevel)
        assertEquals("03.4000", ps2.systemVer)
        assertNull(ps2["LICENSE"])

        val remaster = SfoTemplateFactory.createPreset(SfoPresetKind.PORTABLE_REMASTER, "Portable HD", "NPJH50001")
        assertEquals("PE", remaster.category)
        assertEquals("03.4000", remaster.systemVer)

        val webLink = SfoTemplateFactory.createPreset(SfoPresetKind.MENU_WEB_LINK, "Link", "WEBL00001")
        assertEquals("WT", webLink.category)

        val highFw = SfoTemplateFactory.homebrewApp("HighFW", "TEST00099", systemVersion = "04.8000")
        val clamped = SfoPatchTransforms.clampMinSystemVersion(highFw, "03.4000")
        assertEquals("03.4000", clamped.systemVer)
        val lowFw = SfoTemplateFactory.homebrewApp("LowFW", "TEST00098", systemVersion = "03.1500")
        assertEquals("03.1500", SfoPatchTransforms.clampMinSystemVersion(lowFw, "03.4000").systemVer)

        val report = SfoFormatter.toReadableReport(clamped)
        assertTrue(report.contains("TITLE_ID"))
        assertTrue(report.contains("03.4000"))
    }

    @Test
    fun licenseNativeModeAndEdatContentPlannersPackSuccessfully() {
        val cid = "UP0001-TEST12345_00-CONTENT000000001"
        val rap = File(tmp.root, "$cid.rap").apply { writeBytes(ByteArray(16) { it.toByte() }) }
        val nativePlan = ExdataPkgPlanner.buildExdataEntries(
            rapFiles = listOf(rap),
            mode = LicensePkgMode.NATIVE_ACTIVE_USER,
        )
        assertEquals(0x0B, nativePlan.suggestedOptions.contentType)
        assertEquals(FolderProfile.STANDARD, nativePlan.suggestedOptions.profile)

        val licensePkg = File(tmp.root, "license_native.pkg")
        PkgPacker().packEntries(nativePlan.entries, licensePkg, nativePlan.suggestedOptions)
        assertEquals(0x0B, PkgInspector().inspect(licensePkg).contentType)
        assertTrue(PkgVerifier().verify(licensePkg).isValid)

        val edat = File(tmp.root, "avatar.edat").apply { writeBytes(buildMinimalNpd(cid)) }
        val avatarPlan = EdatContentPkgPlanner.planAvatarPkg(edat)
        val avatarPkg = File(tmp.root, "avatar.pkg")
        PkgPacker().packEntries(avatarPlan.entries, avatarPkg, avatarPlan.options)
        assertEquals(0x10, PkgInspector().inspect(avatarPkg).contentType)
        assertTrue(PkgVerifier().verify(avatarPkg).isValid)
    }

    @Test
    fun multiPartPackerAndBatchUnpackWithPresetsWork() {
        val projectDir = tmp.newFolder("BIGGAME01")
        File(projectDir, "PARAM.SFO").writeBytes(SfoTemplateFactory.homebrewAppBytes("Multi Part", "BIGG00001"))
        File(projectDir, "USRDIR").mkdirs()
        File(projectDir, "USRDIR/chunk_a.bin").writeBytes(ByteArray(320 * 1024) { 1 })
        File(projectDir, "USRDIR/chunk_b.bin").writeBytes(ByteArray(320 * 1024) { 2 })
        File(projectDir, "TROPDIR").mkdirs()
        File(projectDir, "TROPDIR/TROPHY.TRP").writeBytes(ByteArray(16 * 1024) { 3 })

        val outBase = File(tmp.root, "big_game.pkg")
        val multi = PkgMultiPartPacker().packMultiPart(
            sourceDir = projectDir,
            outputBaseFile = outBase,
            maxPkgBytes = 512L * 1024L,
        )
        assertEquals(2, multi.totalParts)
        assertTrue(multi.outputFiles.all { it.isFile && PkgVerifier().verify(it).isValid })

        val extractRoot = tmp.newFolder("batch_out")
        val mergedExtractDir = tmp.newFolder("batch_merged")
        val tasks = multi.outputFiles.map { PkgBatchUnpackTask(it, preset = UnpackPreset.ALL, naming = UnpackFolderNaming.PACKAGE_NAME) }
        val report = PkgBatchProcessor().batchUnpack(tasks, extractRoot, cumulativeOutputDir = mergedExtractDir)
        assertTrue(report.allSucceeded)
        assertTrue(File(mergedExtractDir, "USRDIR/chunk_a.bin").isFile)
        assertTrue(File(mergedExtractDir, "USRDIR/chunk_b.bin").isFile)
        assertTrue(File(mergedExtractDir, "TROPDIR/TROPHY.TRP").isFile)

        val archItems = PkgInspector().inspect(multi.outputFiles.first()).items
        val tropPaths = PkgUnpacker.filterPathsForPreset(archItems, UnpackPreset.TROPHIES_ONLY).orEmpty()
        if (tropPaths.isNotEmpty()) {
            assertTrue(tropPaths.all { it.uppercase().contains("TROPDIR") || it.uppercase().endsWith(".TRP") })
        }

        val digestSingleThread = FileHashCalculator.compute(multi.outputFiles.first(), maxThreads = 1)
        assertEquals(64, digestSingleThread.sha256Hex.length)
    }
}
