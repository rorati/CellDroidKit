package dev.celldroid.core

import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.service.CheckStatus
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.sfo.SfoParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Testes somente leitura contra pacotes reais presentes na máquina de desenvolvimento. */
class PkgRealFixturesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val addons = "/home/rorati/Documentos/Projetos/PS3/webMAN-MOD/_Projects_/updater/pkgfiles/USRDIR/addons"
    private val debugShort = File("/home/rorati/Documentos/ps3mio.pkg")
    private val debugExt = File("$addons/PSP_Minis_Launcher.pkg")
    private val customTheme = File("$addons/wm_theme_standard.pkg")
    private val customTxt = File("$addons/install_ps3-updatelist.txt.pkg")
    private val retail = File(
        "/home/rorati/Documentos/GiUrIooWcueOdoRXJVdKUGHvGSGStHinlGUqDYZdoAukvrWOwfhukwTehThOlLnKHMyAOLPtdOkvIOIheQdfFQcgglVJnmSsTBeWy.pkg",
    )

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)

    private fun status(f: File, id: String, han: Boolean = false) = PkgVerifier().verify(f, han).check(id)?.status

    @Test
    fun debugShortPackage() {
        assumeTrue(debugShort.isFile)
        val ins = PkgInspector().inspect(debugShort)
        assertEquals(PkgConstants.REVISION_DEBUG, ins.header.revision)
        assertEquals(PkgConstants.PKG_TYPE_CONSOLE, ins.header.pkgType)
        assertEquals("UP0001-PS3M00001_00-0000000000000000", ins.header.contentId)
        assertEquals(4, ins.items.size)
        assertEquals(listOf("ICON0.PNG", "PARAM.SFO", "USRDIR", "USRDIR/EBOOT.BIN"), ins.items.map { it.rawName })
        assertTrue(ins.items[3].entry.isNpdrmSelf)
        assertTrue(ins.items[2].isDirectory)
        assertNotNull(ins.sfo)
        assertArrayEquals(png, ins.icon0!!.copyOf(4))
        assertNull(ins.pic1)
        assertEquals(5, ins.contentType)
        assertFalse(ins.header.hasExtendedHeader)

        val rep = PkgVerifier().verify(debugShort)
        assertTrue(rep.checks.toString(), rep.isValid)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_HEADER)!!.status)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_METADATA)!!.status)
        assertEquals(CheckStatus.SKIPPED, rep.check(PkgVerifier.ID_FOOTER)!!.status)
    }

    @Test
    fun debugExtendedPackageWithPortableItem() {
        assumeTrue(debugExt.isFile)
        val ins = PkgInspector().inspect(debugExt)
        assertTrue(ins.header.hasExtendedHeader)
        assertEquals(0x280, ins.header.metadataOffset)
        assertNotNull(ins.extHeader)
        assertEquals(1, ins.extHeader!!.pkgKeyId)
        assertEquals(480L, ins.header.footerSize)
        assertEquals(11, ins.items.size)
        val pbp = ins.items.first { it.rawName == "USRDIR/CONTENT/EBOOT.PBP" }
        assertEquals(0x90000203.toInt(), pbp.entry.flags)
        assertTrue(pbp.entry.usesPspKey)
        assertFalse(ins.items.first { it.rawName == "PARAM.SFO" }.entry.usesPspKey)
        assertNotNull(ins.sfo)
        assertArrayEquals(png, ins.icon0!!.copyOf(4))
        assertArrayEquals(png, ins.pic1!!.copyOf(4))
        assertEquals("PSPM66820", String(ins.metadata.first { it.type == PkgMetadataEntry.TYPE_TITLE_ID }.value).trimEnd('\u0000'))

        val rep = PkgVerifier().verify(debugExt)
        assertTrue(rep.checks.toString(), rep.isValid)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_HEADER)!!.status)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_METADATA)!!.status)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_FOOTER)!!.status)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_EXT_HEADER)!!.status)

        // Conteúdo Portátil decriptado corretamente (assinatura do contêiner)
        val out = tmp.newFolder("psp")
        PkgUnpacker().unpack(debugExt, out, setOf("USRDIR/CONTENT/EBOOT.PBP"), writeManifest = false)
        val eboot = File(out, "USRDIR/CONTENT/EBOOT.PBP")
        assertEquals(141803L, eboot.length())
        assertArrayEquals(byteArrayOf(0, 'P'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte()), eboot.readBytes().copyOf(4))
    }

    @Test
    fun customPathPackages() {
        assumeTrue(customTheme.isFile && customTxt.isFile)
        val theme = PkgInspector().inspect(customTheme)
        assertTrue(theme.isCustomPath)
        assertEquals(65, theme.items.size)
        assertEquals("../../dev_hdd0", theme.items[0].rawName)
        assertEquals("dev_hdd0", theme.items[0].path)
        assertEquals(0x09, theme.contentType)
        assertNull(theme.sfo)
        val repTheme = PkgVerifier().verify(customTheme)
        assertTrue(repTheme.checks.toString(), repTheme.isValid)
        assertEquals(CheckStatus.PASSED, repTheme.check(PkgVerifier.ID_FOOTER)!!.status)

        val out = tmp.newFolder("txt")
        val res = PkgUnpacker().unpack(customTxt, out)
        val txt = File(out, "dev_hdd0/ps3-updatelist.txt")
        assertTrue(txt.isFile)
        assertEquals(1799L, txt.length())
        assertEquals(listOf(txt.canonicalFile), res.extractedFiles.map { it.canonicalFile })
        val manifest = RepackManifest.readFrom(out)!!
        assertTrue(manifest.isCustomPath)
        assertEquals(0x09, manifest.contentType)
        assertEquals("CUSTOM-INSTALLER_00-0000000000000000", manifest.contentId)
        assertEquals(0x80000003.toInt(), manifest.itemFlags["dev_hdd0/ps3-updatelist.txt"])
        assertTrue(PkgVerifier().verify(customTxt).isValid)
    }

    @Test
    fun retailPackageHashesAndSelectiveExtraction() {
        assumeTrue(retail.isFile)
        val ins = PkgInspector().inspect(retail)
        assertEquals(PkgConstants.REVISION_RETAIL, ins.header.revision)
        assertEquals(39, ins.items.size)
        assertEquals("UP2054-NPUB30373_00-LIMBOGAMEPACK001", ins.header.contentId)
        assertNotNull(ins.sfo)
        assertEquals("NPUB30373", ins.sfo!!.titleId)
        assertArrayEquals(png, ins.icon0!!.copyOf(4))
        assertArrayEquals(png, ins.pic1!!.copyOf(4))
        assertEquals(98_499_264L, ins.header.totalSize)

        val rep = PkgVerifier().verify(retail, verifyHanSignature = true)
        assertTrue(rep.checks.toString(), rep.isValid)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_HEADER)!!.status)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_METADATA)!!.status)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_FOOTER)!!.status)
        // Assinatura oficial não é HAN: apenas aviso, não falha.
        assertEquals(false, rep.hanSignatureValid)
        assertEquals(CheckStatus.WARNING, rep.check(PkgVerifier.ID_HAN)!!.status)

        val out = tmp.newFolder("retail")
        val res = PkgUnpacker().unpack(retail, out, setOf("PARAM.SFO", "ICON0.PNG"), writeManifest = false)
        assertEquals(2, res.extractedFiles.size)
        val sfo = File(out, "PARAM.SFO")
        assertEquals(1112L, sfo.length())
        assertArrayEquals(ins.sfoBytes, sfo.readBytes())
        assertEquals("NPUB30373", SfoParser.parse(sfo.readBytes()).titleId)
        val icon = File(out, "ICON0.PNG")
        assertEquals(10889L, icon.length())
        assertArrayEquals(ins.icon0, icon.readBytes())
        assertFalse(File(out, "USRDIR").exists())
        assertFalse(File(out, "C00").exists())
    }
}
