package dev.celldroid.save

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.charset.Charset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Classic2McfsAndContainersTest {
    @get:Rule val temp = TemporaryFolder()

    private fun buildSyntheticIconSys(
        line1: String = "アクションゲーム",
        line2: String = "ステージ 05",
        normalIcon: String = "view.ico",
    ): ByteArray {
        val out = ByteArray(964)
        out[0] = 0x50
        out[1] = 0x53
        out[2] = 0x32
        out[3] = 0x44
        val sjis = Charset.forName("Shift_JIS")
        val b1 = line1.toByteArray(sjis)
        val b2 = line2.toByteArray(sjis)
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        buf.putShort(0x06, b1.size.toShort())
        buf.putInt(0x0C, 0x60)
        b1.copyInto(out, 0xC0)
        b2.copyInto(out, 0xC0 + b1.size, 0, minOf(67 - b1.size, b2.size))
        normalIcon.toByteArray(Charsets.US_ASCII).copyInto(out, 0x104)
        normalIcon.toByteArray(Charsets.US_ASCII).copyInto(out, 0x144)
        normalIcon.toByteArray(Charsets.US_ASCII).copyInto(out, 0x184)
        return out
    }

    private fun buildSyntheticArchive(dirName: String = "BASLUS-20555SAVE"): Classic2SaveArchive {
        val iconSys = buildSyntheticIconSys()
        val iconData = ByteArray(2_345) { ((it * 17 + 3) and 0xFF).toByte() }
        val mainSave = ByteArray(9_100) { ((it * 29 + 11) and 0xFF).toByte() }
        return Classic2SaveArchive(
            dirName = dirName,
            files = listOf(
                Classic2SaveFile("icon.sys", iconSys),
                Classic2SaveFile("view.ico", iconData),
                Classic2SaveFile("GAMEDATA.BIN", mainSave),
            ),
            created = Classic2Timestamp(12, 34, 15, 20, 8, 2005),
            modified = Classic2Timestamp(45, 50, 18, 21, 8, 2005),
        )
    }

    @Test
    fun hammingEccSingleBitRepairAndStreamingEccConversion() {
        val page = ByteArray(512) { ((it * 43 + 9) and 0xFF).toByte() }
        val spare = Classic2McfsEngine.calculatePageSpare(page)
        assertEquals(Classic2EccStatus.CLEAN, Classic2McfsEngine.verifyAndCorrectPageEcc(page, spare))

        // Flip 1 bit in chunk 2 data -> auto-repaired
        val corruptedPage = page.copyOf()
        corruptedPage[290] = (corruptedPage[290].toInt() xor 0x20).toByte()
        assertEquals(
            Classic2EccStatus.CORRECTED_DATA,
            Classic2McfsEngine.verifyAndCorrectPageEcc(corruptedPage, spare.copyOf(), autoCorrect = true),
        )
        assertArrayEquals(page, corruptedPage)

        // Flip 1 bit in spare ECC -> auto-repaired
        val corruptedSpare = spare.copyOf()
        corruptedSpare[4] = (corruptedSpare[4].toInt() xor 0x04).toByte()
        assertEquals(
            Classic2EccStatus.CORRECTED_SPARE,
            Classic2McfsEngine.verifyAndCorrectPageEcc(page.copyOf(), corruptedSpare, autoCorrect = true),
        )

        // Flip 2 bits in same chunk -> uncorrectable
        val doubleBitPage = page.copyOf()
        doubleBitPage[10] = (doubleBitPage[10].toInt() xor 0x03).toByte()
        assertEquals(
            Classic2EccStatus.UNCORRECTABLE,
            Classic2McfsEngine.verifyAndCorrectPageEcc(doubleBitPage, spare.copyOf(), autoCorrect = true),
        )

        // Create 8 MiB card with ECC (8,650,752 B), convert to non-ECC (8,388,608 B), and back
        val cardEcc = File(temp.newFolder(), "card_ecc.vm2")
        Classic2McfsEngine.createCard(cardEcc, sizeMib = 8, withEcc = true)
        assertEquals(8_650_752L, cardEcc.length())
        assertEquals(SaveFormatKind.CLASSIC2_CARD, SaveDirectoryDetector.detectFile(cardEcc))

        val cardNoEcc = File(temp.newFolder(), "card_raw.mc2")
        Classic2McfsEngine.convertEcc(cardEcc, cardNoEcc, addEcc = false)
        assertEquals(8_388_608L, cardNoEcc.length())
        assertEquals(SaveFormatKind.CLASSIC2_CARD, SaveDirectoryDetector.detectFile(cardNoEcc))
        assertTrue(Classic2McfsEngine.fsck(cardNoEcc).isClean)

        val cardEccRestored = File(temp.newFolder(), "card_restored.vm2")
        Classic2McfsEngine.convertEcc(cardNoEcc, cardEccRestored, addEcc = true)
        assertEquals(8_650_752L, cardEccRestored.length())
        assertTrue(Classic2McfsEngine.fsck(cardEccRestored).isClean)
    }

    @Test
    fun mcfsInjectListExtractDeleteAndFsckCorruptionDetection() {
        val card = File(temp.newFolder(), "work.vm2")
        Classic2McfsEngine.createCard(card, sizeMib = 16, withEcc = true)
        assertEquals(17_301_504L, card.length())

        val archive = buildSyntheticArchive("BASLUS-20999SLOT1")
        val psuFile = File(temp.newFolder(), "save.psu")
        Classic2ContainerTools.writePsu(archive, psuFile)
        assertEquals(SaveFormatKind.CLASSIC2_SINGLE, SaveDirectoryDetector.detectFile(psuFile))

        // Inject onto explicit working copy destination, leaving original card empty
        val cardWithSave = File(temp.newFolder(), "with_save.vm2")
        Classic2McfsEngine.injectPsuIntoCard(card, psuFile, cardWithSave)
        assertTrue(Classic2McfsEngine.listDirectories(card).isEmpty())

        // Duplicate directory injection rejected without corrupting cardWithSave
        assertEquals(
            SaveErrorCode.FILE_EXISTS,
            assertThrows(SaveKitException::class.java) {
                Classic2McfsEngine.injectPsuIntoCard(cardWithSave, psuFile)
            }.code,
        )
        assertTrue(Classic2McfsEngine.fsck(cardWithSave).isClean)

        val dirs = Classic2McfsEngine.listDirectories(cardWithSave)
        assertEquals(1, dirs.size)
        val dirInfo = dirs.single()
        assertEquals("BASLUS-20999SLOT1", dirInfo.dirName)
        assertEquals(3, dirInfo.fileCount)
        assertNotNull(dirInfo.iconSys)
        assertEquals("アクションゲーム", dirInfo.iconSys!!.titleLine1)
        assertEquals("ステージ 05", dirInfo.iconSys!!.titleLine2)
        assertEquals("view.ico", dirInfo.iconSys!!.normalIconFile)

        // Extract back to .psu and compare file contents byte-for-byte
        val extractedPsu = File(temp.newFolder(), "extracted.psu")
        Classic2McfsEngine.extractSaveToPsu(cardWithSave, "BASLUS-20999SLOT1", extractedPsu)
        val extractedArchive = Classic2ContainerTools.readPsu(extractedPsu)
        assertEquals(archive.dirName, extractedArchive.dirName)
        assertEquals(archive.files.size, extractedArchive.files.size)
        archive.files.zip(extractedArchive.files).forEach { (expected, actual) ->
            assertEquals(expected.name, actual.name)
            assertArrayEquals(expected.bytes, actual.bytes)
        }

        // Delete save and confirm clean fsck with only the 2 root-directory clusters allocated
        Classic2McfsEngine.deleteSave(cardWithSave, "BASLUS-20999SLOT1")
        assertTrue(Classic2McfsEngine.listDirectories(cardWithSave).isEmpty())
        val afterDeleteFsck = Classic2McfsEngine.fsck(cardWithSave)
        assertTrue(afterDeleteFsck.isClean)
        assertEquals(2, afterDeleteFsck.usedClusters)

        // Synthesize FAT cycle + orphan cluster on a non-ECC 8 MiB card and verify fsck catches both
        val rawCard = File(temp.newFolder(), "corrupt_fat.mc2")
        Classic2McfsEngine.createCard(rawCard, sizeMib = 8, withEcc = false)
        Classic2McfsEngine.injectPsuIntoCard(rawCard, psuFile)
        RandomAccessFile(rawCard, "rw").use { raf ->
            val sb = ByteArray(512)
            raf.seek(0)
            raf.readFully(sb)
            val ifcCluster = ByteBuffer.wrap(sb).order(LITTLE_ENDIAN).getInt(0x50)
            val ifc = ByteArray(1024)
            raf.seek(ifcCluster.toLong() * 1024L)
            raf.readFully(ifc)
            val fatCluster0 = ByteBuffer.wrap(ifc).order(LITTLE_ENDIAN).getInt(0)

            val fatBytes = ByteArray(1024)
            raf.seek(fatCluster0.toLong() * 1024L)
            raf.readFully(fatBytes)
            val fb = ByteBuffer.wrap(fatBytes).order(LITTLE_ENDIAN)
            // Cluster 1 is save subdir -> introduce cycle cluster 2 -> cluster 2 (if file cluster) and orphan at 200
            fb.putInt(2 * 4, (0x80000000u or 2u).toInt())
            fb.putInt(200 * 4, 0xFFFFFFFF.toInt())
            raf.seek(fatCluster0.toLong() * 1024L)
            raf.write(fatBytes)
        }
        val corruptReport = Classic2McfsEngine.fsck(rawCard)
        assertFalse(corruptReport.isClean)
        assertFalse(corruptReport.fatCycles.isEmpty())
        assertTrue(200 in corruptReport.orphanClusters)
    }

    @Test
    fun psuMaxLzariAntiBombXpsAndReadOnlyCbsNpoContainers() {
        val archive = buildSyntheticArchive("BESLES-51234MAIN")

        // 1. LZARI standalone edge cases: empty, repetitive, pseudo-random, and anti-bomb > 64 MiB
        assertArrayEquals(ByteArray(0), LzariCodec.decompress(LzariCodec.compress(ByteArray(0))))
        val repetitive = "SAVE_BLOCK_PATTERN_1234567890_".repeat(600).toByteArray(Charsets.US_ASCII)
        val compressedRep = LzariCodec.compress(repetitive)
        assertTrue(compressedRep.size < repetitive.size / 3)
        assertArrayEquals(repetitive, LzariCodec.decompress(compressedRep))

        val bombHeader = ByteBuffer.allocate(8).order(LITTLE_ENDIAN).putInt(0, 65 * 1024 * 1024).array()
        assertEquals(
            SaveErrorCode.ZIP_BOMB,
            assertThrows(SaveKitException::class.java) {
                LzariCodec.decompress(bombHeader)
            }.code,
        )

        // 2. .max container round-trip + CRC32 tamper detection
        val maxFile = File(temp.newFolder(), "save.max")
        Classic2ContainerTools.writeMax(archive, maxFile, iconSysTitle = "Action Save")
        assertEquals(SaveFormatKind.CLASSIC2_SINGLE, SaveDirectoryDetector.detectFile(maxFile))

        val fromMax = Classic2ContainerTools.readMax(maxFile)
        assertEquals(archive.dirName, fromMax.dirName)
        assertEquals(archive.files.size, fromMax.files.size)
        archive.files.zip(fromMax.files).forEach { (e, a) ->
            assertEquals(e.name, a.name)
            assertArrayEquals(e.bytes, a.bytes)
        }

        val tamperedMax = maxFile.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 0x01).toByte() }
        assertEquals(
            SaveErrorCode.INTEGRITY_FAILED,
            assertThrows(SaveKitException::class.java) {
                Classic2ContainerTools.readMax(tamperedMax)
            }.code,
        )

        // 3. .xps / .sps round-trip and conversion to .psu
        val xpsFile = File(temp.newFolder(), "save.xps")
        Classic2ContainerTools.writeXps(archive, xpsFile, comment = "Exported cleanly")
        assertEquals(SaveFormatKind.CLASSIC2_SINGLE, SaveDirectoryDetector.detectFile(xpsFile))

        val psuFromXps = Classic2ContainerTools.convertXpsToPsu(xpsFile.readBytes())
        Classic2ContainerTools.validatePsu(psuFromXps)
        val parsedFromXpsPsu = Classic2ContainerTools.readPsu(psuFromXps)
        assertEquals(archive.dirName, parsedFromXpsPsu.dirName)
        archive.files.zip(parsedFromXpsPsu.files).forEach { (e, a) ->
            assertEquals(e.name, a.name)
            assertArrayEquals(e.bytes, a.bytes)
        }

        // 4. .cbs and .npo read-only detection + UNSUPPORTED_FORMAT on extract/write (zero S-box!)
        val cbsFake = ByteArray(0x130)
        "CFU\u0000".toByteArray(Charsets.US_ASCII).copyInto(cbsFake, 0)
        "BASLUS-20001".toByteArray(Charsets.US_ASCII).copyInto(cbsFake, 0x10)
        val cbsFile = temp.newFile("sample.cbs").apply { writeBytes(cbsFake) }
        assertEquals(SaveFormatKind.CLASSIC2_SINGLE, SaveDirectoryDetector.detectFile(cbsFile))
        val cbsInfo = Classic2ContainerTools.inspectReadOnlyContainer(cbsFile)
        assertEquals(Classic2ReadOnlyContainerKind.CBS, cbsInfo.kind)
        assertEquals("BASLUS-20001", cbsInfo.dirNameHint)
        assertEquals(
            SaveErrorCode.UNSUPPORTED_FORMAT,
            assertThrows(SaveKitException::class.java) { Classic2ContainerTools.extractCbs(cbsFake) }.code,
        )
        assertEquals(
            SaveErrorCode.UNSUPPORTED_FORMAT,
            assertThrows(SaveKitException::class.java) { Classic2ContainerTools.writeCbs(archive) }.code,
        )

        val npoFake = ByteArray(0x60)
        "nPort".toByteArray(Charsets.US_ASCII).copyInto(npoFake, 0)
        "BESLES-50001".toByteArray(Charsets.US_ASCII).copyInto(npoFake, 0x15)
        val npoFile = temp.newFile("sample.npo").apply { writeBytes(npoFake) }
        assertEquals(SaveFormatKind.CLASSIC2_SINGLE, SaveDirectoryDetector.detectFile(npoFile))
        val npoInfo = Classic2ContainerTools.inspectReadOnlyContainer(npoFile)
        assertEquals(Classic2ReadOnlyContainerKind.NPO, npoInfo.kind)
        assertEquals(
            SaveErrorCode.UNSUPPORTED_FORMAT,
            assertThrows(SaveKitException::class.java) { Classic2ContainerTools.extractNpo(npoFake) }.code,
        )
        assertEquals(
            SaveErrorCode.UNSUPPORTED_FORMAT,
            assertThrows(SaveKitException::class.java) { Classic2ContainerTools.writeNpo(archive) }.code,
        )
    }
}
