package dev.celldroid.save

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PsvVmpVmeAndPortableTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rejectsOversizedContainersBeforeParsing() {
        for (ext in listOf("psv", "mcs", "psu", "vmp", "max", "xps")) {
            val file = temp.newFile("large.$ext")
            RandomAccessFile(file, "rw").use { it.setLength(MAX_CONTAINER_BYTES + 1L) }
            val error = assertThrows(SaveKitException::class.java) { SaveDirectoryDetector.detectFile(file) }
            assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, error.code)
        }
    }

    private fun buildSyntheticMcs(name: String = "BASLUS-00321SLOT1"): ByteArray {
        val mcs = ByteArray(128 + 8_192)
        mcs[0] = 0x51
        ByteBuffer.wrap(mcs).order(LITTLE_ENDIAN).putInt(4, 8_192)
        mcs[8] = 0xFF.toByte()
        mcs[9] = 0xFF.toByte()
        name.toByteArray(Charsets.US_ASCII).copyInto(mcs, 0x0A)
        Classic1CardEngine.updateFrameXor(mcs, 0)
        mcs[128] = 'S'.code.toByte()
        mcs[129] = 'C'.code.toByte()
        mcs[130] = 0x11
        mcs[131] = 0x01
        "Synthetic Save".toByteArray(Charsets.US_ASCII).copyInto(mcs, 132)
        for (i in 256 until 8_192) mcs[128 + i] = ((i * 7 + 3) and 0xFF).toByte()
        return mcs
    }

    private fun buildSyntheticPortableSfo(dirName: String = "ULUS10041DATA00"): ByteArray {
        data class Entry(val key: String, val format: Int, val len: Int, val cap: Int, val data: ByteArray)
        fun utf8(k: String, v: String, cap: Int): Entry {
            val b = ByteArray(cap)
            val enc = v.toByteArray(Charsets.UTF_8)
            enc.copyInto(b, 0)
            return Entry(k, 0x0204, enc.size + 1, cap, b)
        }
        val entries = listOf(
            utf8("CATEGORY", "MS", 4),
            utf8("DETAIL", "Portable stage progress", 64),
            utf8("SAVEDATA_DIRECTORY", dirName, 64),
            Entry("SAVEDATA_FILE_LIST", 0x0004, 3_168, 3_168, ByteArray(3_168)),
            Entry("SAVEDATA_PARAMS", 0x0004, 128, 128, ByteArray(128)),
            utf8("SAVEDATA_TITLE", "Stage 1", 64),
            utf8("SUB_TITLE", "Episode 1", 64),
            utf8("TITLE", "Portable Title", 64),
        )
        val keysOut = ByteArrayOutputStream()
        val keyOffs = IntArray(entries.size)
        entries.forEachIndexed { idx, e ->
            keyOffs[idx] = keysOut.size()
            keysOut.write((e.key + "\u0000").toByteArray(Charsets.US_ASCII))
        }
        while (keysOut.size() % 4 != 0) keysOut.write(0)
        val keyBytes = keysOut.toByteArray()
        val keysStart = 20 + entries.size * 16
        val dataStart = keysStart + keyBytes.size
        val total = dataStart + entries.sumOf { it.cap }
        val out = ByteArray(total)
        val b = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        b.putInt(0, 0x46535000)
        b.putInt(4, 0x00000101)
        b.putInt(8, keysStart)
        b.putInt(12, dataStart)
        b.putInt(16, entries.size)
        keyBytes.copyInto(out, keysStart)
        var rel = 0
        entries.forEachIndexed { idx, e ->
            val pos = 20 + idx * 16
            b.putShort(pos, keyOffs[idx].toShort())
            b.putShort(pos + 2, e.format.toShort())
            b.putInt(pos + 4, e.len)
            b.putInt(pos + 8, e.cap)
            b.putInt(pos + 12, rel)
            e.data.copyInto(out, dataStart + rel)
            rel += e.cap
        }
        return out
    }

    @Test
    fun vmpAndPsvType1AndType2ExtractWithoutKeysAndSignVerifyWithUserKeys() {
        val mcs = buildSyntheticMcs("BASLUS-00555SAVE")
        val mcr = Classic1CardEngine.injectSlotMcs(Classic1CardEngine.createEmptyCard(), mcs)

        val key16 = ByteArray(16) { (0x12 + it * 3).toByte() }
        val iv16 = ByteArray(16) { (0x34 + it * 5).toByte() }
        val salt20 = ByteArray(20) { (0x56 + it * 7).toByte() }

        // 1. VMP (131,200 B)
        val vmp = PsvVmpVmeAndPortableEngine.createAndSignVmp(mcr, key16, iv16, salt20)
        assertEquals(131_200, vmp.size)
        val vmpFile = temp.newFile("MEMCARD.VMP").apply { writeBytes(vmp) }
        assertEquals(SaveFormatKind.VMP_CARD, SaveDirectoryDetector.detectFile(vmpFile))
        assertTrue(PsvVmpVmeAndPortableEngine.verifyVmp(vmp, key16, iv16, salt20))

        val wrongKey = ByteArray(16) { (0x99 - it).toByte() }
        assertFalse(PsvVmpVmeAndPortableEngine.verifyVmp(vmp, wrongKey, iv16, salt20))

        // Extract VMP -> MCR without keys!
        val extractedMcr = PsvVmpVmeAndPortableEngine.extractVmpToMcr(vmp)
        assertArrayEquals(mcr, extractedMcr)

        // 2. PSV Type 1 (Classic 1)
        val psv1 = PsvVmpVmeAndPortableEngine.signPs1Psv(mcs, key16, iv16, salt20)
        val psv1File = temp.newFile("SAVE1.PSV").apply { writeBytes(psv1) }
        assertEquals(SaveFormatKind.PSV_TYPE1, SaveDirectoryDetector.detectFile(psv1File))
        val info1 = PsvVmpVmeAndPortableEngine.inspectPsv(psv1)
        assertEquals(1, info1.saveType)
        assertEquals("BASLUS-00555SAVE", info1.mainName)
        assertTrue(PsvVmpVmeAndPortableEngine.verifyPsv(psv1, key16, iv16, salt20))
        assertArrayEquals(mcs, PsvVmpVmeAndPortableEngine.extractPs1PsvToMcs(psv1))

        // 3. PSV Type 2 (Classic 2)
        val iconSys = ByteArray(964).apply {
            this[0] = 0x50; this[1] = 0x53; this[2] = 0x32; this[3] = 0x44
            ByteBuffer.wrap(this).order(LITTLE_ENDIAN).putShort(0x06, 5)
            "TitleLine2".toByteArray(Charsets.US_ASCII).copyInto(this, 0xC0)
            "icon.ico".toByteArray(Charsets.US_ASCII).copyInto(this, 0x104)
        }
        val archive = Classic2SaveArchive(
            dirName = "BASLUS-20888SAVE",
            files = listOf(
                Classic2SaveFile("icon.sys", iconSys),
                Classic2SaveFile("icon.ico", ByteArray(512) { it.toByte() }),
                Classic2SaveFile("STATE.BIN", ByteArray(3_000) { (it * 11).toByte() }),
            ),
        )
        val psuBytes = Classic2ContainerTools.writePsu(archive)
        val psv2 = PsvVmpVmeAndPortableEngine.signPs2Psv(psuBytes, key16, iv16, salt20)
        val psv2File = temp.newFile("SAVE2.PSV").apply { writeBytes(psv2) }
        assertEquals(SaveFormatKind.PSV_TYPE2, SaveDirectoryDetector.detectFile(psv2File))

        val info2 = PsvVmpVmeAndPortableEngine.inspectPsv(psv2)
        assertEquals(2, info2.saveType)
        assertEquals("BASLUS-20888SAVE", info2.mainName)
        assertEquals(3, info2.fileCount)
        assertTrue(PsvVmpVmeAndPortableEngine.verifyPsv(psv2, key16, iv16, salt20))

        val extractedPsu = PsvVmpVmeAndPortableEngine.extractPs2PsvToPsu(psv2)
        assertArrayEquals(psuBytes, extractedPsu)
    }

    @Test
    fun vmeStreamingEncryptDecryptFooterIntegrityAndWrongKeyDetection() {
        val vm2Source = File(temp.newFolder(), "SCEVMC0.VM2")
        Classic2McfsEngine.createCard(vm2Source, sizeMib = 8, withEcc = true)
        assertEquals(8_650_752L, vm2Source.length())

        val archive = Classic2SaveArchive(
            dirName = "BASLUS-20111VME",
            files = listOf(Classic2SaveFile("SLOT.DAT", ByteArray(4_096) { (it xor 0x3C).toByte() })),
        )
        val psuFile = File(temp.newFolder(), "slot.psu")
        Classic2ContainerTools.writePsu(archive, psuFile)
        Classic2McfsEngine.injectPsuIntoCard(vm2Source, psuFile)

        val vmcKey16 = ByteArray(16) { (0x41 + it * 7).toByte() }
        val vmeFile = File(temp.newFolder(), "SCEVMC0.VME")
        PsvVmpVmeAndPortableEngine.encryptVm2ToVme(vm2Source, vmeFile, vmcKey16)
        assertEquals(8_667_136L, vmeFile.length())

        val detection = SaveDirectoryDetector.inspectFile(vmeFile)
        assertEquals(SaveFormatKind.VME_CARD, detection.kind)
        assertTrue(detection.isEncrypted)
        assertNotNull(detection.notice)

        // Wrong key rejected with KEY_MISMATCH
        val wrongVmcKey = ByteArray(16) { (0xEE - it).toByte() }
        val failedOut = File(temp.newFolder(), "bad.vm2")
        assertEquals(
            SaveErrorCode.KEY_MISMATCH,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.decryptVmeToVm2(vmeFile, failedOut, wrongVmcKey)
            }.code,
        )
        assertFalse(failedOut.exists())

        // Correct key decrypts and truncates back to exact 8,650,752 B
        val vm2Restored = File(temp.newFolder(), "RESTORED.VM2")
        PsvVmpVmeAndPortableEngine.decryptVmeToVm2(vmeFile, vm2Restored, vmcKey16)
        assertEquals(8_650_752L, vm2Restored.length())
        assertEquals(-1L, Files.mismatch(vm2Source.toPath(), vm2Restored.toPath()))
        assertEquals("BASLUS-20111VME", Classic2McfsEngine.listDirectories(vm2Restored).single().dirName)

        // Corrupt 1 segment in VME body -> SHA-1 footer check rejects with INTEGRITY_FAILED
        RandomAccessFile(vmeFile, "rw").use { raf ->
            raf.seek(16_384L * 10 + 128)
            val b = raf.read()
            raf.seek(16_384L * 10 + 128)
            raf.write(b xor 0xFF)
        }
        val tamperedOut = File(temp.newFolder(), "tampered.vm2")
        assertEquals(
            SaveErrorCode.INTEGRITY_FAILED,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.decryptVmeToVm2(vmeFile, tamperedOut, vmcKey16)
            }.code,
        )
        assertFalse(tamperedOut.exists())
    }

    @Test
    fun portableSavedataModes1_3_5SubModes2_4_6FuseIdAndPgdDetection() {
        val fuseId = ByteArray(16) { (0xA0 + it).toByte() }
        val bundle = ByteArray(80) { (0x15 + it * 3).toByte() }
        val keysWithFuse = PortableCryptoKeys.fromKirkBundle(bundle, fuseId16 = fuseId)
        val keysWithoutFuse = PortableCryptoKeys.fromKirkBundle(bundle, fuseId16 = null)
        assertFalse(keysWithFuse.toString().contains("a0a1", ignoreCase = true))
        assertTrue(keysWithFuse.toString().contains("[REDACTED]"))

        val plainDir = File(temp.newFolder(), "ULUS10041DATA00").apply { mkdirs() }
        File(plainDir, "PARAM.SFO").writeBytes(buildSyntheticPortableSfo())
        val plainDataBin = ByteArray(2_777) { ((it * 23 + 5) and 0xFF).toByte() }
        val icon0 = ByteArray(300) { (it + 1).toByte() }
        File(plainDir, "DATA.BIN").writeBytes(plainDataBin)
        File(plainDir, "ICON0.PNG").writeBytes(icon0)

        assertEquals(SaveFormatKind.PORTABLE_FOLDER, SaveDirectoryDetector.detect(plainDir))
        val mode0Info = PsvVmpVmeAndPortableEngine.inspectPortableSave(plainDir)
        assertEquals(0, mode0Info.dataMode)
        assertEquals(0, mode0Info.sfoMacSubMode)
        assertFalse(mode0Info.hasPgdFiles)

        // 1. Mode 1 (no gamekey) + Sub-mode 2 SFO MAC
        val encMode1 = File(temp.newFolder(), "ULUS10041-M1")
        PsvVmpVmeAndPortableEngine.encryptPortableData(
            sourceDir = plainDir,
            destDir = encMode1,
            mode = 1,
            keys = keysWithoutFuse,
            gameKey16 = null,
        )
        val info1 = PsvVmpVmeAndPortableEngine.inspectPortableSave(encMode1)
        assertEquals(1, info1.dataMode)
        assertEquals(2, info1.sfoMacSubMode)
        assertFalse(info1.requiresGameKey)
        assertTrue(info1.listedFiles.single { it.fileName == "DATA.BIN" }.hasNonZeroMac)

        val decMode1 = File(temp.newFolder(), "ULUS10041-M1-DEC")
        PsvVmpVmeAndPortableEngine.decryptPortableData(encMode1, decMode1, keysWithoutFuse, gameKey16 = null)
        assertArrayEquals(plainDataBin, File(decMode1, "DATA.BIN").readBytes())
        assertArrayEquals(icon0, File(decMode1, "ICON0.PNG").readBytes())

        // 2. Mode 3 (with gamekey 16 B) + Sub-mode 4 SFO MAC
        val gameKey16 = ByteArray(16) { (0x61 + it * 9).toByte() }
        assertEquals(
            SaveErrorCode.MISSING_KEY,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.encryptPortableData(
                    sourceDir = plainDir,
                    destDir = File(temp.newFolder(), "M3-MISSING"),
                    mode = 3,
                    keys = keysWithoutFuse,
                    gameKey16 = null,
                )
            }.code,
        )
        val encMode3 = File(temp.newFolder(), "ULUS10041-M3")
        PsvVmpVmeAndPortableEngine.encryptPortableData(
            sourceDir = plainDir,
            destDir = encMode3,
            mode = 3,
            keys = keysWithoutFuse,
            gameKey16 = gameKey16,
        )
        val info3 = PsvVmpVmeAndPortableEngine.inspectPortableSave(encMode3)
        assertEquals(3, info3.dataMode)
        assertEquals(4, info3.sfoMacSubMode)
        assertTrue(info3.requiresGameKey)

        // Wrong gamekey fails SFO sub-mode 4 MAC check with KEY_MISMATCH
        val wrongGameKey = ByteArray(16) { (0xFE - it).toByte() }
        assertEquals(
            SaveErrorCode.KEY_MISMATCH,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    encMode3,
                    File(temp.newFolder(), "M3-BAD"),
                    keysWithoutFuse,
                    gameKey16 = wrongGameKey,
                )
            }.code,
        )
        val decMode3 = File(temp.newFolder(), "ULUS10041-M3-DEC")
        PsvVmpVmeAndPortableEngine.decryptPortableData(encMode3, decMode3, keysWithoutFuse, gameKey16 = gameKey16)
        assertArrayEquals(plainDataBin, File(decMode3, "DATA.BIN").readBytes())

        // 3. Mode 5 (with gamekey 16 B + fuseId16) + Sub-mode 6 SFO MAC
        val encMode5 = File(temp.newFolder(), "ULUS10041-M5-FUSE")
        PsvVmpVmeAndPortableEngine.encryptPortableData(
            sourceDir = plainDir,
            destDir = encMode5,
            mode = 5,
            keys = keysWithFuse,
            gameKey16 = gameKey16,
        )
        val info5 = PsvVmpVmeAndPortableEngine.inspectPortableSave(encMode5)
        assertEquals(5, info5.dataMode)
        assertEquals(6, info5.sfoMacSubMode)
        assertTrue(info5.isConsoleFuseBound)

        // Missing fuseId16 rejected with MISSING_KEY
        assertEquals(
            SaveErrorCode.MISSING_KEY,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    encMode5,
                    File(temp.newFolder(), "M5-NOFUSE"),
                    keysWithoutFuse,
                    gameKey16 = gameKey16,
                )
            }.code,
        )
        val decMode5 = File(temp.newFolder(), "ULUS10041-M5-DEC")
        PsvVmpVmeAndPortableEngine.decryptPortableData(encMode5, decMode5, keysWithFuse, gameKey16 = gameKey16)
        assertArrayEquals(plainDataBin, File(decMode5, "DATA.BIN").readBytes())

        // 4. "\0PGD" container detection & rejection
        val pgdDir = File(temp.newFolder(), "ULUS10041PGD").apply { mkdirs() }
        File(pgdDir, "PARAM.SFO").writeBytes(buildSyntheticPortableSfo("ULUS10041PGD"))
        val pgdPayload = ByteArray(64).apply {
            this[0] = 0; this[1] = 'P'.code.toByte(); this[2] = 'G'.code.toByte(); this[3] = 'D'.code.toByte()
        }
        File(pgdDir, "SECURE.BIN").writeBytes(pgdPayload)
        val pgdInfo = PsvVmpVmeAndPortableEngine.inspectPortableSave(pgdDir)
        assertTrue(pgdInfo.hasPgdFiles)
        assertTrue("SECURE.BIN" in pgdInfo.pgdFileNames)
        assertEquals(
            SaveErrorCode.UNSUPPORTED_FORMAT,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.decryptPortableData(pgdDir, File(temp.newFolder(), "PGD-DEC"), keysWithoutFuse)
            }.code,
        )

        keysWithFuse.clear()
        keysWithoutFuse.clear()
        assertNull(keysWithFuse.fuseId16)
        assertTrue(keysWithFuse.sdKeyMode5_16.all { it == 0.toByte() })
    }
}
