package dev.celldroid.core

import dev.celldroid.core.media.PackageExtraMediaTools
import dev.celldroid.core.media.PackageMediaKind
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.core.theme.P3tThemeTools
import dev.celldroid.core.trophy.TrophyGrade
import dev.celldroid.core.trophy.TrophyTrpInputEntry
import dev.celldroid.core.trophy.TrophyTrpTools
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThemeTrophyMediaTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun fakePngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArray(32)
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        System.arraycopy(sig, 0, out, 0, 8)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(8, 13)
        "IHDR".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        bb.putInt(16, width)
        bb.putInt(20, height)
        out[24] = 8
        out[25] = 6
        return out
    }

    private fun fakeAt3Wave(channels: Int = 2, sampleRate: Int = 44100, byteRate: Int = 16537, dataSize: Int = 33074): ByteArray {
        val out = ByteArray(64)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        "RIFF".toByteArray().copyInto(out, 0)
        bb.putInt(4, 36 + dataSize)
        "WAVE".toByteArray().copyInto(out, 8)
        "fmt ".toByteArray().copyInto(out, 12)
        bb.putInt(16, 16)
        bb.putShort(20, 0x0270.toShort()) // ATRAC3
        bb.putShort(22, channels.toShort())
        bb.putInt(24, sampleRate)
        bb.putInt(28, byteRate)
        bb.putShort(32, 384)
        bb.putShort(34, 16)
        "data".toByteArray().copyInto(out, 36)
        bb.putInt(40, dataSize)
        return out
    }

    private fun fakePamHeader(): ByteArray {
        val out = ByteArray(64)
        "PAMF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        "0041".toByteArray(Charsets.US_ASCII).copyInto(out, 4)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(8, 1) // start sector = 2048
        bb.putInt(12, 100) // stream body = 204800
        return out
    }

    private fun themeFixture(icon: ByteArray, background: ByteArray): ByteArray {
        val packed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(icon) } }.toByteArray()
        val words = "theme\u0000info\u0000name\u0000Tema Escuro\u0000icon\u0000src\u0000id\u0000size\u0000bgimage\u0000hd\u0000"
        val ids = ByteBuffer.allocate(14).putInt(72).put("icon_home\u0000".toByteArray()).array()
        val bgOffset = (packed.size + 15) and -16
        val files = packed.copyOf(bgOffset) + background
        val bb = ByteBuffer.allocate(352 + files.size)
        bb.putInt(0x50335446).putInt(0x110)
        bb.putInt(64).putInt(192).putInt(256).putInt(ids.size).putInt(272).putInt(words.length)
        bb.putInt(352).putInt(0).putInt(352).putInt(0).putInt(352).putInt(files.size)
        bb.position(64)
        fun element(key: String, count: Int, parent: Int, prev: Int, next: Int, first: Int = -1, last: Int = -1) {
            bb.putInt(words.indexOf(key)).putInt(count).putInt(parent).putInt(prev).putInt(next).putInt(first).putInt(last)
        }
        fun attr(key: String, type: Int, offset: Int, size: Int) {
            bb.putInt(words.indexOf(key)).putInt(type).putInt(offset).putInt(size)
        }
        element("theme", 0, -1, -1, -1, 28, 148)
        element("info", 1, 0, -1, 72)
        attr("name", 3, words.indexOf("Tema Escuro"), 11)
        element("icon", 3, 0, 28, 148)
        attr("src", 6, 0, packed.size)
        attr("id", 7, 0, 0)
        attr("size", 1, icon.size, 0)
        element("bgimage", 1, 0, 72, -1)
        attr("hd", 6, bgOffset, background.size)
        bb.position(256)
        bb.put(ids)
        bb.position(272)
        bb.put(words.toByteArray())
        bb.position(352)
        bb.put(files)
        return bb.array()
    }

    @Test
    fun readsCxmlFileTableAndBuildsInstallerWithOriginalTheme() {
        val icon = fakePngHeader(64, 64)
        val bg = byteArrayOf(-1, -40, -1, -32, 0, 2, -1, -39)
        val p3tFile = tmp.newFile("dark.p3t").apply { writeBytes(themeFixture(icon, bg)) }
        val insp = P3tThemeTools.inspect(p3tFile)
        assertTrue(insp.compressed)
        assertEquals("Tema Escuro", insp.metadata.name)
        assertEquals(2, insp.assets.size)
        val outDir = tmp.newFolder("p3t_extracted")
        assertEquals(2, P3tThemeTools.extract(p3tFile, outDir).extractedFiles)
        assertArrayEquals(icon, File(outDir, "icon_home.png").readBytes())
        assertArrayEquals(bg, File(outDir, "hd.jpg").readBytes())

        val installer = File(tmp.root, "theme.pkg")
        assertEquals(FolderProfile.CUSTOM_PATH, P3tThemeTools.buildThemeInstallerPkg(p3tFile, installer).profile)
        PkgArchive.open(installer).use { archive ->
            val item = archive.items.single { !it.isDirectory }
            assertEquals("../../dev_hdd0/theme/dark.p3t", item.rawName)
            assertArrayEquals(p3tFile.readBytes(), archive.readItemBytes(item))
        }
        val bad = p3tFile.readBytes()
        ByteBuffer.wrap(bad).putInt(48, Int.MAX_VALUE)
        assertThrows(IllegalArgumentException::class.java) { P3tThemeTools.inspectBytes(bad) }
        RandomAccessFile(p3tFile, "rw").use { it.setLength(128L * 1024 * 1024 + 1) }
        assertThrows(IllegalArgumentException::class.java) { P3tThemeTools.extract(p3tFile, outDir) }
    }

    @Test
    fun fallbackExtractsBoundedAssetsButDoesNotAllowInstallation() {
        val gim = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).put("MIG.".toByteArray()).putInt(20, 16).array()
        val vag = ByteBuffer.allocate(64).put("VAGp".toByteArray()).putInt(12, 16).array()
        val jpg = byteArrayOf(-1, -40, -1, -32, 0, 2, -1, -39)
        val png = fakePngHeader(32, 32) + byteArrayOf(0, 0, 0, 0, 73, 69, 78, 68, -82, 66, 96, -126)
        val payload = gim + vag + jpg + png
        val header = ByteBuffer.allocate(64).putInt(0x50335446).putInt(0x110).putInt(48, 64).putInt(52, payload.size)
        val file = tmp.newFile("fallback.p3t").apply { writeBytes(header.array() + payload) }
        val dir = tmp.newFolder()
        val extracted = P3tThemeTools.extract(file, dir)
        assertEquals(4, extracted.extractedFiles)
        listOf(gim, vag, jpg, png).forEachIndexed { i, expected ->
            assertArrayEquals(expected, File(dir, extracted.extractedPaths[i]).readBytes())
        }
        assertThrows(IllegalArgumentException::class.java) { P3tThemeTools.buildThemeInstallerPkg(file, File(tmp.root, "x.pkg")) }
    }

    @Test
    fun trpFileSourceSha1AndConfigRoundTrip() {
        val source = tmp.newFile("large").apply { writeBytes(ByteArray(300_003) { it.toByte() }) }
        val file = tmp.newFile("source.trp")
        val inspection = TrophyTrpTools.build(listOf(TrophyTrpInputEntry("ICON0.PNG", source)), file)
        val raw = file.readBytes()
        raw.fill(0, 0x1C, 0x30)
        val expected = MessageDigest.getInstance("SHA-1").digest(raw).joinToString("") { "%02x".format(it) }
        assertEquals(expected, inspection.headerSha1Hex)
        assertArrayEquals(source.readBytes(), TrophyTrpTools.readEntryBytes(file, "ICON0.PNG"))
        val config = TrophyTrpTools.parseConfigSfm("""<trophyconf><title-name>A &amp; B</title-name>
            <trophy id="2" ttype="G" hidden="yes" gid="3"><name>&lt;nome&gt;</name><detail>ok</detail></trophy></trophyconf>""")
        assertEquals(config, TrophyTrpTools.parseConfigSfm(TrophyTrpTools.encodeConfigSfm(config)))
        ByteBuffer.wrap(raw).putLong(0x60, Long.MAX_VALUE)
        file.writeBytes(raw)
        assertThrows(IllegalArgumentException::class.java) { TrophyTrpTools.inspect(file) }
        ByteBuffer.wrap(raw).putInt(0x14, Int.MAX_VALUE)
        file.writeBytes(raw)
        assertThrows(IllegalArgumentException::class.java) { TrophyTrpTools.inspect(file) }
    }

    @Test
    fun trophyTrpBuildInspectReadAndExtractWork() {
        val sfm = """
            <trophyconf version="1.1">
              <npcommid>NPWR00123_00</npcommid>
              <trophyset-version>01.00</trophyset-version>
              <title-name>Jogo dos Trofeus</title-name>
              <trophy id="0" ttype="P" hidden="no"><name>Mestre</name><detail>Todos os trofeus</detail></trophy>
              <trophy id="1" ttype="G" hidden="yes"><name>Secreto</name><detail>Missao secreta</detail></trophy>
            </trophyconf>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val icon = fakePngHeader(320, 176)
        val t0 = fakePngHeader(240, 240)

        val trpFile = File(tmp.root, "TROPHY.TRP")
        val insp = TrophyTrpTools.build(
            entries = listOf(
                TrophyTrpInputEntry("TROPCONF.SFM", sfm),
                TrophyTrpInputEntry("ICON0.PNG", icon),
                TrophyTrpInputEntry("TROP000.PNG", t0),
            ),
            outputFile = trpFile,
        )
        assertEquals(3, insp.entryCount)
        assertNotNull(insp.headerSha1Hex)
        assertEquals("NPWR00123_00", insp.configMetadata?.npCommId)
        assertEquals(2, insp.configMetadata?.totalCount)
        assertEquals(1, insp.configMetadata?.platinumCount)
        assertEquals(TrophyGrade.GOLD, insp.configMetadata?.trophies?.get(1)?.grade)
        assertTrue(insp.configMetadata?.trophies?.get(1)?.hidden == true)

        assertArrayEquals(icon, TrophyTrpTools.readEntryBytes(trpFile, "ICON0.PNG"))
        val outDir = tmp.newFolder("trp_out")
        val ext = TrophyTrpTools.extractAll(trpFile, outDir)
        assertEquals(3, ext.extractedFiles)
        assertArrayEquals(t0, File(outDir, "TROP000.PNG").readBytes())
    }

    @Test
    fun extraMediaInspectionCoversPic2At3PamBothStandaloneAndInsidePkg() {
        val pic2 = fakePngHeader(310, 250)
        val at3 = fakeAt3Wave()
        val pam = fakePamHeader()

        val pic2Res = PackageExtraMediaTools.inspectBytes(pic2, pic2.size.toLong(), "PIC2.PNG")
        assertTrue(pic2Res.valid)
        assertEquals(true, pic2Res.pngInfo?.matchesRecommendedSize)

        val at3Res = PackageExtraMediaTools.inspectBytes(at3, at3.size.toLong(), "SND0.AT3")
        assertTrue(at3Res.valid)
        assertEquals("ATRAC3", at3Res.at3Info?.codecLabel)
        assertEquals(44100, at3Res.at3Info?.sampleRateHz)

        val pamRes = PackageExtraMediaTools.inspectBytes(pam, 120_000L, "ICON1.PAM")
        assertTrue(pamRes.valid)
        assertEquals(PackageMediaKind.PAM_VIDEO, pamRes.kind)
        assertEquals("0041", pamRes.pamInfo?.version)

        val pkgFile = File(tmp.root, "media.pkg")
        PkgPacker().packEntries(
            entries = listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(SfoTemplateFactory.homebrewApp("Media Test", "TEST00001"))),
                PkgVirtualEntry.FromBytes("ICON0.PNG", fakePngHeader(320, 176)),
                PkgVirtualEntry.FromBytes("PIC2.PNG", pic2),
                PkgVirtualEntry.FromBytes("SND0.AT3", at3),
                PkgVirtualEntry.FromBytes("ICON1.PAM", pam),
            ),
            outputFile = pkgFile,
            options = PackOptions(contentId = "UP0001-TEST00001_00-MEDIATEST0000001"),
        )

        val bundle = PackageExtraMediaTools.inspectPkgMedia(pkgFile)
        assertEquals(310, bundle.pic2?.pngInfo?.width)
        assertEquals("ATRAC3", bundle.snd0?.at3Info?.codecLabel)
        assertEquals("0041", bundle.icon1?.pamInfo?.version)
    }
}
