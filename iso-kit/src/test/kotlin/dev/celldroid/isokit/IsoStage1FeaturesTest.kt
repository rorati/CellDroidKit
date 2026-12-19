package dev.celldroid.isokit

import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoWriter
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class IsoStage1FeaturesTest {
    @get:Rule val temp = TemporaryFolder()
    private fun file(name: String) = File(temp.root, name)
    private fun sfo(title: String) = SfoWriter.write(SfoDocument(listOf(
        SfoEntry.string("TITLE_ID", "ABCD12345"), SfoEntry.string("TITLE", title),
    )))

    private fun source(): File {
        val folder = temp.newFolder("source")
        File(folder, DISC_ROOT_DIR).mkdir()
        File(folder, DISC_SFO_PATH).writeBytes(sfo("Original title"))
        File(folder, DISC_ICON_PATH).writeBytes(byteArrayOf(1, 2))
        File(folder, UPDATE_DIR).mkdir()
        File(folder, "$UPDATE_DIR/update.bin").writeText("update")
        return folder
    }

    @Test fun metadataProfiles() {
        val bytes = IsoSfbAndLicTools.generateMinimalSfb("ABCD12345")
        val info = IsoSfbAndLicTools.parseSfb(bytes)
        assertEquals("ABCD12345", info.titleId)
        assertEquals("g", info.hybridFlag)
        assertEquals(65536, info.version)
        assertThrows(IllegalArgumentException::class.java) { IsoSfbAndLicTools.parseSfb(bytes.copyOf(128)) }
        val lic = IsoSfbAndLicTools.generateLicDat("ABCD12345")
        assertEquals(65536, lic.size)
        assertTrue(IsoSfbAndLicTools.validateLicDat(lic, "ABCD12345"))
        assertFalse(IsoSfbAndLicTools.validateLicDat(lic, "ABCD12346"))
        lic[32] = lic[32].inc()
        assertFalse(IsoSfbAndLicTools.validateLicDat(lic))
    }

    @Test fun logicalPartsBuildAndExtract() {
        val src = source()
        val data = ByteArray(9001) { it.toByte() }
        val original = file("original.bin").apply { writeBytes(data) }
        assertEquals(3, BigFileSplitter.split(original, File(src, "data"), 4096).outputFiles)
        val iso = file("image.iso")
        IsoBuilder.buildFromFolder(src, iso, options = IsoBuildOptions(
            omitUpdateDir = true, generateMinimalSfbIfMissing = true, generateLicDatIfMissing = true, volumeIdOverride = "TEST",
        ))
        val ins = IsoInspector().inspect(iso)
        assertEquals("TEST", ins.volumeId)
        assertTrue(ins.hasSfb && ins.hasLicDat && !ins.hasUpdateDir)
        assertEquals("ABCD12345", ins.sfbInfo?.titleId)
        assertTrue(ins.entries.none { bigPart(it.path) || it.path.startsWith(UPDATE_DIR) })
        assertEquals(data.size.toLong(), ins.entries.single { it.path == "data" }.size)
        val out = file("result")
        IsoExtractor().extract(iso, out, selectedPaths = setOf("data"), options = IsoExtractOptions(true, 3001))
        assertEquals(3, BigFileSplitter.join(File(out, "data.66600")).sourceFiles)
        assertArrayEquals(data, File(out, "data").readBytes())
        assertThrows(Exception::class.java) { IsoExtractor().extract(iso, out, selectedPaths = setOf("data")) }
        assertArrayEquals(data, File(out, "data").readBytes())
        File(src, "data.66601").delete()
        assertThrows(IllegalArgumentException::class.java) { IsoBuilder.buildFromFolder(src, file("gap.iso")) }
    }

    @Test fun patchDiffAuditAndExport() {
        val iso = file("original.iso")
        IsoBuilder.buildFromFolder(source(), iso)
        IsoSfoPatcher.patchSfoDocument(iso, sfo("Short"))
        val before = IsoInspector().inspect(iso)
        assertEquals("Short", before.sfo?.title)
        val larger = sfo("B".repeat(5000))
        assertThrows(IllegalArgumentException::class.java) { IsoSfoPatcher.patchSfoDocument(iso, larger) }
        val second = file("second.iso")
        FileByteSource(iso).use {
            IsoSfoPatcher.patchSfoDocumentToSink(it, SingleFileOutputSink(second, failIfExists = true), larger)
        }
        val after = IsoInspector().inspect(second)
        assertArrayEquals(larger, after.sfoBytes)
        assertArrayEquals(before.icon0, after.icon0)
        val diff = IsoDiffEngine.diff(before, after)
        assertEquals("TITLE", diff.sfoDiffs.single().key)
        assertEquals(DISC_SFO_PATH, diff.changed.single().after.path)
        assertTrue(diff.contentByteDelta > 0)
        val huge = IsoEntry("large", false, 0x100000000L, emptyList())
        val report = IsoAuditEngine.audit(before.copy(isEncrypted = true, entries = before.entries + huge),
            iso, fat32Target = true, multiTrack = true)
        assertTrue(report.hasErrors)
        assertTrue(report.findings.map { it.code }.containsAll(listOf(IsoAuditCode.MISSING_SFB,
            IsoAuditCode.MISSING_LIC_DAT, IsoAuditCode.UPDATE_PRESENT, IsoAuditCode.FAT32_LIMIT,
            IsoAuditCode.MULTI_TRACK, IsoAuditCode.KEY_REQUIRED)))
        exportSidecars(after, second, includeTitleCover = true)
        assertArrayEquals(larger, file("second.SFO").readBytes())
        assertArrayEquals(after.icon0, file("second.PNG").readBytes())
        assertArrayEquals(after.icon0, file("ABCD12345.PNG").readBytes())
        file("second.PNG").writeText("external")
        assertThrows(IllegalArgumentException::class.java) { exportSidecars(after, second) }
        assertEquals("external", file("second.PNG").readText())
        exportSidecars(after, second, overwrite = true)
        assertArrayEquals(after.icon0, file("second.PNG").readBytes())
    }

    @Test fun hashesAndReferences() {
        val a = file("sample.iso.0").apply { writeText("ab") }
        file("sample.iso.1").writeText("c")
        val h = IsoHashEngine.hash(a)
        assertEquals("352441c2", h.crc32)
        assertEquals("900150983cd24fb0d6963f7d28e17f72", h.md5)
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", h.sha1)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", h.sha256)
        val xml = """<datafile><game><rom name="sample.iso" size="3" crc="${h.crc32}" md5="${h.md5}" sha1="${h.sha1}"/></game></datafile>"""
        for ((ext, content) in mapOf("dat" to xml, "sfv" to "sample.iso 352441C2",
            "md5" to "${h.md5} *sample.iso", "sha1" to "${h.sha1}  sample.iso")) {
            val refs = IsoHashEngine.parse(content, ext)
            assertEquals("sample.iso", IsoHashEngine.verify(h, refs).single().name)
        }
        assertThrows(IllegalArgumentException::class.java) { IsoHashEngine.parse("<!DOCTYPE datafile>$xml", "dat") }
        assertThrows(TaskCancelledException::class.java) {
            IsoHashEngine.hash(a, cancellation = AtomicCancellationToken().apply { cancel() })
        }
        file("track.bin").writeText("abc")
        val cue = file("disc.cue").apply { writeText("FILE \"track.bin\" BINARY\n TRACK 01 AUDIO\n INDEX 01 00:00:00") }
        assertEquals(h.sha256, IsoHashEngine.hashCue(cue).single().sha256)
    }

    @Test fun tagsRenameGapsAndCollisions() {
        assertEquals("Caf Test.iso.0", sanitizeWebmanName("Café™®  ?Test.iso.0"))
        assertEquals("Café Test.iso.0", sanitizeWebmanName("Café™®  ?Test.iso.0", true))
        assertEquals("Game [auto].iso.1", IsoWebmanTag.add("Game.iso.1", IsoWebmanTag.AUTO))
        val tagged = IsoWebmanTag.format("Game", "ABCD12345", setOf(IsoWebmanTag.AUTO, IsoWebmanTag.RAW))
        assertEquals("Game [ABCD12345] [auto] [raw].iso", tagged)
        assertEquals(setOf(IsoWebmanTag.AUTO), IsoWebmanTag.parse(IsoWebmanTag.remove(tagged, IsoWebmanTag.RAW)))
        val first = file("old.iso.0").apply { writeText("a") }
        file("old.iso.2").writeText("c")
        assertThrows(IllegalArgumentException::class.java) { IsoSplitFiles.discoverParts(first) }
        file("old.iso.1").writeText("bb")
        assertThrows(IllegalArgumentException::class.java) { IsoSplitFiles.discoverParts(first) }
        file("old.iso.1").writeText("b")
        file("old.PNG").writeText("image")
        file("busy.PNG").writeText("external")
        assertThrows(IllegalArgumentException::class.java) { renameWithSidecars(first, "busy.iso") }
        assertEquals("external", file("busy.PNG").readText())
        assertEquals(4, renameWithSidecars(first, "new.iso").size)
        assertEquals("image", file("new.PNG").readText())
        assertEquals("c", file("new.iso.2").readText())
        assertFalse(first.exists())
        Files.createSymbolicLink(first.toPath(), file("new.iso.0").toPath())
        assertThrows(IllegalArgumentException::class.java) { IsoHashEngine.hash(first) }
    }

    @Test fun classicHints() {
        val iso = file("classic.iso")
        IsoTreeBuilder.buildToFile(listOf(IsoTreeInput.FromBytes("SYSTEM.CNF",
            "BOOT2 = cdrom0:\\ABCD_123.45;1".toByteArray())), iso)
        val inspection = IsoInspector().inspect(iso)
        assertEquals("ABCD12345", inspection.systemCnfSerial)
        assertEquals(IsoAuditCode.MISSING_CONFIG, IsoAuditEngine.audit(inspection, iso).findings.single().code)
    }
}
