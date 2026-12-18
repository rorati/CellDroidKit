package dev.celldroid.core.format

import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgInspection
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PkgContentClassifierRealPkgTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun workspaceRootOrNull(): File? =
        generateSequence(File(".").canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "PSL1GHT").isDirectory && File(it, "webMAN-MOD").isDirectory }

    private fun packSynthetic(
        contentId: String,
        titleId: String,
        category: String?,
        contentType: Int,
        drmType: Int = 3,
        packageType: Int = 0x0E,
        appVer: String = "01.00",
        customPath: String? = null,
        extraEntries: List<PkgVirtualEntry> = emptyList(),
    ): PkgInspection {
        val entries = ArrayList<PkgVirtualEntry>()
        if (customPath != null) {
            entries += PkgVirtualEntry.FromBytes(customPath, byteArrayOf(1, 2, 3, 4))
        } else {
            if (category != null) {
                val sfoDoc = SfoTemplateFactory.homebrewApp("Teste", titleId, appVer = appVer, category = category)
                entries += PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(sfoDoc))
            }
            entries += PkgVirtualEntry.FromBytes("USRDIR/data.bin", byteArrayOf(5, 6, 7, 8))
        }
        entries += extraEntries
        val out = File(tmp.newFolder(), "${titleId}_${category ?: "nosfo"}.pkg")
        PkgPacker().packEntries(
            entries = entries,
            outputFile = out,
            options = PackOptions(
                contentId = contentId,
                finalized = false,
                contentType = contentType,
                drmType = drmType,
                packageType = packageType,
                useManifest = false,
            ),
        )
        return PkgInspector().inspect(out)
    }

    @Test
    fun classifiesRealWorkspacePkgs() {
        val ws = workspaceRootOrNull()
        assumeTrue("Workspace PS3 não encontrado", ws != null)
        val psl1ghtDir = File(ws!!, "PSL1GHT/samples/input/padtest")
        val addonsDir = File(ws, "webMAN-MOD/_Projects_/updater/pkgfiles/USRDIR/addons")
        assumeTrue(psl1ghtDir.isDirectory && addonsDir.isDirectory)

        val inspector = PkgInspector()

        val padDebug = inspector.inspect(File(psl1ghtDir, "padtest.pkg")).classification
        assertEquals(PkgSemanticType.HOMEBREW_APP, padDebug.type)
        assertEquals(PkgContentPlatform.CONSOLE_3, padDebug.platform)
        assertEquals(PkgRegion.FREE_HOMEBREW, padDebug.region)
        assertEquals(PkgLicenseRequirement.FREE, padDebug.licenseRequirement)
        assertEquals(PkgInstallDestination.GAME_HDD, padDebug.installDestination)

        val padRetail = inspector.inspect(File(psl1ghtDir, "padtest.gnpdrm.pkg")).classification
        assertEquals(PkgSemanticType.HOMEBREW_APP, padRetail.type)
        assertEquals(PkgRegion.FREE_HOMEBREW, padRetail.region)
        assertEquals(PkgLicenseRequirement.FREE, padRetail.licenseRequirement)

        val minis = inspector.inspect(File(addonsDir, "PSP_Minis_Launcher.pkg")).classification
        assertEquals(PkgSemanticType.HOMEBREW_APP, minis.type)
        assertEquals(PkgContentPlatform.PORTABLE_MINIS, minis.platform)
        assertEquals(PkgRegion.FREE_HOMEBREW, minis.region)
        assertEquals(PkgLicenseRequirement.FREE, minis.licenseRequirement)

        val remaster = inspector.inspect(File(addonsDir, "PSP_Remasters_Launcher.pkg")).classification
        assertEquals(PkgSemanticType.HOMEBREW_APP, remaster.type)
        assertEquals(PkgContentPlatform.PORTABLE_REMASTER, remaster.platform)
        assertEquals(PkgRegion.FREE_HOMEBREW, remaster.region)

        val loadWmm = inspector.inspect(File(addonsDir, "load_wmm.pkg")).classification
        assertEquals(PkgSemanticType.HOMEBREW_APP, loadWmm.type)
        assertEquals(PkgContentPlatform.CONSOLE_3, loadWmm.platform)
        assertEquals(PkgRegion.FREE_HOMEBREW, loadWmm.region)

        val prepIso = inspector.inspect(File(addonsDir, "prepISO.pkg")).classification
        assertEquals(PkgSemanticType.HOMEBREW_APP, prepIso.type)
        assertEquals(PkgRegion.FREE_HOMEBREW, prepIso.region)

        val theme = inspector.inspect(File(addonsDir, "wm_theme_standard.pkg")).classification
        assertEquals(PkgSemanticType.THEME, theme.type)
        assertTrue(theme.isCustomInstaller)
        assertEquals(PkgInstallDestination.CUSTOM_HDD_PATH, theme.installDestination)
        assertEquals(PkgRegion.FREE_HOMEBREW, theme.region)

        val bootPlugins = inspector.inspect(File(addonsDir, "install_wmm_full_boot_plugins.txt.pkg")).classification
        assertEquals(PkgSemanticType.HOMEBREW_APP, bootPlugins.type)
        assertTrue(bootPlugins.isCustomInstaller)
        assertEquals(PkgInstallDestination.CUSTOM_HDD_PATH, bootPlugins.installDestination)
    }

    @Test
    fun deducesAllSemanticTypesPlatformsAndRegionsWithoutGuessing() {
        val usGame = packSynthetic(
            contentId = "UP9000-BCUS98174_00-GAMERETAIL000001",
            titleId = "BCUS98174",
            category = "HG",
            contentType = 0x05,
            drmType = 1,
        ).classification
        assertEquals(PkgSemanticType.GAME, usGame.type)
        assertEquals(PkgContentPlatform.CONSOLE_3, usGame.platform)
        assertEquals(PkgRegion.US, usGame.region)
        assertEquals(PkgLicenseRequirement.REQUIRES_RAP_RIF, usGame.licenseRequirement)
        assertEquals(PkgInstallDestination.GAME_HDD, usGame.installDestination)

        val euUpdate = packSynthetic(
            contentId = "EP0002-BLES01234_00-PATCHUPDATE00001",
            titleId = "BLES01234",
            category = "GD",
            contentType = 0x04,
            packageType = 0x10,
            appVer = "01.02",
        ).classification
        assertEquals(PkgSemanticType.UPDATE, euUpdate.type)
        assertEquals(PkgRegion.EU, euUpdate.region)
        assertEquals(PkgInstallDestination.UPDATE_PATCH_HDD, euUpdate.installDestination)

        val jpDlc = packSynthetic(
            contentId = "JP0082-BLJM60123_00-DLCPACK000000001",
            titleId = "BLJM60123",
            category = "GD",
            contentType = 0x04,
            packageType = 0x0E,
            appVer = "01.00",
            extraEntries = emptyList(),
        )
        // Sem APP_VER em GD -> DLC_EXTRA
        val sfoNoAppVer = SfoTemplateFactory.homebrewApp("DLC", "BLJM60123", category = "GD").without("APP_VER")
        val dlcPkg = File(tmp.newFolder(), "dlc.pkg")
        PkgPacker().packEntries(
            entries = listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(sfoNoAppVer)),
                PkgVirtualEntry.FromBytes("USRDIR/dlc.edat", byteArrayOf(1, 2, 3, 4)),
            ),
            outputFile = dlcPkg,
            options = PackOptions(
                contentId = "JP0082-BLJM60123_00-DLCPACK000000001",
                contentType = 0x04,
                drmType = 2,
                useManifest = false,
            ),
        )
        val dlcClass = PkgInspector().inspect(dlcPkg).classification
        assertEquals(PkgSemanticType.DLC_EXTRA, dlcClass.type)
        assertEquals(PkgRegion.JP, dlcClass.region)
        assertEquals(PkgLicenseRequirement.REQUIRES_RAP_RIF, dlcClass.licenseRequirement)
        assertEquals(PkgInstallDestination.DLC_GAMEDATA_HDD, dlcClass.installDestination)

        val asiaPs2 = packSynthetic(
            contentId = "HP0177-NPJA00099_00-CLASSICCON200001",
            titleId = "BLAS50123",
            category = SfoPresetKind.CLASSIC_CON2.category,
            contentType = 0x14,
        ).classification
        assertEquals(PkgSemanticType.GAME, asiaPs2.type)
        assertEquals(PkgContentPlatform.CLASSIC_2, asiaPs2.platform)
        assertEquals(PkgRegion.ASIA, asiaPs2.region)

        val krPs1 = packSynthetic(
            contentId = "KP0001-NPKB00012_00-CLASSICCON100001",
            titleId = "BCKS10012",
            category = SfoPresetKind.CLASSIC_CON1.category,
            contentType = 0x06,
        ).classification
        assertEquals(PkgSemanticType.GAME, krPs1.type)
        assertEquals(PkgContentPlatform.CLASSIC_1, krPs1.platform)
        assertEquals(PkgRegion.KOREA, krPs1.region)

        val pspRemaster = packSynthetic(
            contentId = "UP0102-NPUG80123_00-REMASTER00000001",
            titleId = "NPUG80123",
            category = "PE",
            contentType = 0x0F,
        ).classification
        assertEquals(PkgSemanticType.GAME, pspRemaster.type)
        assertEquals(PkgContentPlatform.PORTABLE_REMASTER, pspRemaster.platform)
        assertEquals(PkgRegion.US, pspRemaster.region)

        val avatar = packSynthetic(
            contentId = "EP9000-NPEA00001_00-AVATARITEM000001",
            titleId = "NPEA00001",
            category = null,
            contentType = 0x10,
            extraEntries = listOf(PkgVirtualEntry.FromBytes("AV0001.edat", byteArrayOf(1, 2, 3, 4))),
        ).classification
        assertEquals(PkgSemanticType.AVATAR, avatar.type)
        assertEquals(PkgRegion.EU, avatar.region)
        assertEquals(PkgInstallDestination.AVATAR_HDD, avatar.installDestination)

        val themeEdat = packSynthetic(
            contentId = "JP0006-NPJB00001_00-THEMEITEM0000001",
            titleId = "NPJB00001",
            category = null,
            contentType = 0x0D,
            extraEntries = listOf(PkgVirtualEntry.FromBytes("THEME.p3t.edat", byteArrayOf(1, 2, 3, 4))),
        ).classification
        assertEquals(PkgSemanticType.THEME, themeEdat.type)
        assertEquals(PkgInstallDestination.THEME_HDD, themeEdat.installDestination)

        val saveData = packSynthetic(
            contentId = "UP0001-NPUB30001_00-SAVEDATA00000001",
            titleId = "NPUB30001",
            category = "SD",
            contentType = 0x05,
        ).classification
        assertEquals(PkgSemanticType.SAVE_DATA, saveData.type)
        assertEquals(PkgInstallDestination.SAVE_HDD, saveData.installDestination)

        val license = packSynthetic(
            contentId = "EP0001-NPEB00001_00-LICENSE000000001",
            titleId = "NPEB00001",
            category = null,
            contentType = 0x0B,
            extraEntries = listOf(PkgVirtualEntry.FromBytes("LICENSE.edat", byteArrayOf(1, 2, 3, 4))),
        ).classification
        assertEquals(PkgSemanticType.LICENSE, license.type)
        assertEquals(PkgLicenseRequirement.IS_LICENSE_PKG, license.licenseRequirement)
        assertEquals(PkgInstallDestination.EXDATA_LICENSE, license.installDestination)

        val unknown = packSynthetic(
            contentId = "ZZ9999-XXXX99999_00-UNKNOWNITEM00001",
            titleId = "XXXX99999",
            category = null,
            contentType = 0x7F,
            drmType = 0,
            customPath = "dev_hdd0/tmp/misc_data.bin",
        ).classification
        assertEquals(PkgSemanticType.UNKNOWN, unknown.type)
        assertEquals(PkgRegion.UNKNOWN, unknown.region)
        assertFalse(unknown.licenseRequirement == PkgLicenseRequirement.REQUIRES_RAP_RIF)
    }
}
