package dev.celldroid.save

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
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

    private fun synthBytes(seed: Int, size: Int): ByteArray =
        ByteArray(size) { idx -> (((seed * 31) + (idx * 17) + 0x29) and 0xFF).toByte() }

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it) }

    private fun buildSyntheticKirkMap(baseSeed: Int = 10): Map<Int, ByteArray> =
        PortableCryptoKeys.REQUIRED_KIRK7_SEEDS.withIndex().associate { (idx, kirkSeed) ->
            kirkSeed to synthBytes(baseSeed + idx, 16)
        }

    private fun buildSyntheticPortableKeys(
        baseSeed: Int = 10,
        kirk5FuseKey16: ByteArray? = null,
    ): PortableCryptoKeys = PortableCryptoKeys(
        kirk7Keys = buildSyntheticKirkMap(baseSeed),
        sdHashKey2_16 = synthBytes(baseSeed + 30, 16),
        sdHashKey3_16 = synthBytes(baseSeed + 31, 16),
        sdHashKey4_16 = synthBytes(baseSeed + 32, 16),
        sdHashKey5_16 = synthBytes(baseSeed + 33, 16),
        sdHashKey6_16 = synthBytes(baseSeed + 34, 16),
        sdHashKey7_16 = synthBytes(baseSeed + 35, 16),
        kirk5FuseKey16 = kirk5FuseKey16,
    )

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

    private fun buildSyntheticPortableSfo(
        dirName: String = "ULUS10041DATA00",
        titleCap: Int = 64,
    ): ByteArray {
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
            utf8("TITLE", "Portable Title", titleCap),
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

    private fun independentClassic1Hmac(
        containerWithZeroSig: ByteArray,
        headerSalt20: ByteArray,
        key16: ByteArray,
        iv16: ByteArray,
    ): ByteArray {
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        val secretKey = SecretKeySpec(key16, "AES")
        val s0To15 = headerSalt20.copyOfRange(0, 16)
        ecb.init(Cipher.DECRYPT_MODE, secretKey)
        val dec16 = ecb.doFinal(s0To15)
        ecb.init(Cipher.ENCRYPT_MODE, secretKey)
        val enc16 = ecb.doFinal(s0To15)

        val hmacKey64 = ByteArray(64)
        for (i in 0 until 16) {
            hmacKey64[i] = (dec16[i].toInt() xor iv16[i].toInt()).toByte()
        }
        for (i in 0 until 4) {
            hmacKey64[16 + i] = (enc16[i].toInt() xor headerSalt20[16 + i].toInt()).toByte()
        }
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(hmacKey64, "HmacSHA1"))
        return mac.doFinal(containerWithZeroSig)
    }

    private fun independentClassic2PsvHmac(
        containerWithZeroSig: ByteArray,
        headerSalt20: ByteArray,
        ps2Key16: ByteArray,
        iv16: ByteArray,
    ): ByteArray {
        val salt64 = ByteArray(64)
        headerSalt20.copyInto(salt64, 0, 0, 20)
        val cbc = Cipher.getInstance("AES/CBC/NoPadding")
        cbc.init(Cipher.DECRYPT_MODE, SecretKeySpec(ps2Key16, "AES"), IvParameterSpec(iv16))
        val dec64 = cbc.doFinal(salt64)
        dec64.fill(0, 20, 64)
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(dec64, "HmacSHA1"))
        return mac.doFinal(containerWithZeroSig)
    }

    @Test
    fun vmpAndPsvType1AndType2MatchBitExactReferenceHmacFormulasWithoutThirdSecret() {
        val mcs = buildSyntheticMcs("BASLUS-00555SAVE")
        val mcr = Classic1CardEngine.injectSlotMcs(Classic1CardEngine.createEmptyCard(), mcs)

        val ps1Key16 = synthBytes(1, 16)
        val ps2Key16 = synthBytes(2, 16)
        val iv16 = synthBytes(3, 16)
        val detSalt20 = synthBytes(4, 20)

        // 1. VMP (131,200 B) — Classic 1 AES-ECB + HMAC-SHA1 formula, no mandatory 3rd secret
        val vmpDet = PsvVmpVmeAndPortableEngine.createAndSignVmp(mcr, ps1Key16, iv16, detSalt20)
        assertEquals(131_200, vmpDet.size)
        assertArrayEquals(detSalt20, vmpDet.copyOfRange(0x0C, 0x20))

        val vmpZeroed = vmpDet.copyOf().apply { fill(0, 0x20, 0x34) }
        val expectedVmpSig = independentClassic1Hmac(vmpZeroed, detSalt20, ps1Key16, iv16)
        assertArrayEquals(expectedVmpSig, vmpDet.copyOfRange(0x20, 0x34))

        val vmpRandomSalt = PsvVmpVmeAndPortableEngine.createAndSignVmp(mcr, ps1Key16, iv16)
        val vmpFile = temp.newFile("MEMCARD.VMP").apply { writeBytes(vmpRandomSalt) }
        assertEquals(SaveFormatKind.VMP_CARD, SaveDirectoryDetector.detectFile(vmpFile))
        assertTrue(PsvVmpVmeAndPortableEngine.verifyVmp(vmpDet, ps1Key16, iv16))
        assertTrue(PsvVmpVmeAndPortableEngine.verifyVmp(vmpRandomSalt, ps1Key16, iv16))
        assertFalse(PsvVmpVmeAndPortableEngine.verifyVmp(vmpDet, ps2Key16, iv16))
        assertArrayEquals(mcr, PsvVmpVmeAndPortableEngine.extractVmpToMcr(vmpRandomSalt))

        // Invalid deterministic header salt size rejected
        assertEquals(
            SaveErrorCode.INVALID_INPUT,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.createAndSignVmp(mcr, ps1Key16, iv16, ByteArray(19))
            }.code,
        )

        // 2. PSV Type 1 (Classic 1) — same Classic 1 AES-ECB + HMAC-SHA1 formula
        val psv1 = PsvVmpVmeAndPortableEngine.signPs1Psv(mcs, ps1Key16, iv16, detSalt20)
        val psv1Zeroed = psv1.copyOf().apply { fill(0, 0x1C, 0x30) }
        val expectedPsv1Sig = independentClassic1Hmac(psv1Zeroed, detSalt20, ps1Key16, iv16)
        assertArrayEquals(expectedPsv1Sig, psv1.copyOfRange(0x1C, 0x30))

        val psv1File = temp.newFile("SAVE1.PSV").apply { writeBytes(psv1) }
        assertEquals(SaveFormatKind.PSV_TYPE1, SaveDirectoryDetector.detectFile(psv1File))
        val info1 = PsvVmpVmeAndPortableEngine.inspectPsv(psv1)
        assertEquals(1, info1.saveType)
        assertEquals("BASLUS-00555SAVE", info1.mainName)
        assertTrue(PsvVmpVmeAndPortableEngine.verifyPsv(psv1, ps1Key16, iv16))
        assertFalse("PS2 key must fail on Type 1 PSV", PsvVmpVmeAndPortableEngine.verifyPsv(psv1, ps2Key16, iv16))
        assertArrayEquals(mcs, PsvVmpVmeAndPortableEngine.extractPs1PsvToMcs(psv1))

        // 3. PSV Type 2 (Classic 2) — separate ps2Key16 + AES-CBC-DEC(salt64)[0..19]||0^44 + HMAC-SHA1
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
        val psv2 = PsvVmpVmeAndPortableEngine.signPs2Psv(psuBytes, ps2Key16, iv16, detSalt20)
        val psv2Zeroed = psv2.copyOf().apply { fill(0, 0x1C, 0x30) }
        val expectedPsv2Sig = independentClassic2PsvHmac(psv2Zeroed, detSalt20, ps2Key16, iv16)
        assertArrayEquals(expectedPsv2Sig, psv2.copyOfRange(0x1C, 0x30))

        val psv2File = temp.newFile("SAVE2.PSV").apply { writeBytes(psv2) }
        assertEquals(SaveFormatKind.PSV_TYPE2, SaveDirectoryDetector.detectFile(psv2File))
        val info2 = PsvVmpVmeAndPortableEngine.inspectPsv(psv2)
        assertEquals(2, info2.saveType)
        assertEquals("BASLUS-20888SAVE", info2.mainName)
        assertEquals(3, info2.fileCount)
        assertTrue(PsvVmpVmeAndPortableEngine.verifyPsv(psv2, ps2Key16, iv16))
        assertFalse("PS1 key must fail on Type 2 PSV", PsvVmpVmeAndPortableEngine.verifyPsv(psv2, ps1Key16, iv16))

        // Even with identical synthetic bytes, Classic 1 HMAC != Classic 2 HMAC
        assertFalse(
            independentClassic1Hmac(psv2Zeroed, detSalt20, ps2Key16, iv16)
                .contentEquals(expectedPsv2Sig),
        )

        val extractedPsu = PsvVmpVmeAndPortableEngine.extractPs2PsvToPsu(psv2)
        assertArrayEquals(psuBytes, extractedPsu)
    }

    @Test
    fun deriveClassic2ImageKeysMatchesAes128CbcZeroIvAndRedactsSecrets() {
        val klic16 = synthBytes(21, 16)
        val metaKey16 = synthBytes(22, 16)
        val dataKey16 = synthBytes(23, 16)

        val derived = PsvVmpVmeAndPortableEngine.deriveClassic2ImageKeysFromKlicensee(
            klicensee16 = klic16,
            metaKey16 = metaKey16,
            dataKey16 = dataKey16,
        )

        val cbc = Cipher.getInstance("AES/CBC/NoPadding")
        val zeroIv = IvParameterSpec(ByteArray(16))
        cbc.init(Cipher.ENCRYPT_MODE, SecretKeySpec(metaKey16, "AES"), zeroIv)
        val expectedMeta = cbc.doFinal(klic16)
        cbc.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dataKey16, "AES"), zeroIv)
        val expectedData = cbc.doFinal(klic16)

        assertArrayEquals(expectedMeta, derived.derivedMetaKey16)
        assertArrayEquals(expectedData, derived.derivedDataKey16)
        assertEquals("Classic2DerivedImageKeys(secrets=[REDACTED])", derived.toString())
        assertFalse(derived.toString().contains(toHex(expectedMeta).take(8), ignoreCase = true))

        // Defensive copy check
        derived.derivedMetaKey16.fill(0x7F)
        assertArrayEquals(expectedMeta, derived.derivedMetaKey16)

        derived.clear()
        assertTrue(derived.derivedMetaKey16.all { it == 0.toByte() })
        assertTrue(derived.derivedDataKey16.all { it == 0.toByte() })

        assertEquals(
            SaveErrorCode.INVALID_INPUT,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.deriveClassic2ImageKeysFromKlicensee(ByteArray(15), metaKey16, dataKey16)
            }.code,
        )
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
    fun portableKirkBundleParsesAllTextAndBinaryFormatsWithFusePrecedenceAndRejectsInvalid() {
        val kirkMap = buildSyntheticKirkMap(40)
        val sd2 = synthBytes(72, 16)
        val sd3 = synthBytes(73, 16)
        val sd4 = synthBytes(74, 16)
        val sd5 = synthBytes(75, 16)
        val sd6 = synthBytes(76, 16)
        val sd7 = synthBytes(77, 16)
        val bundleFuse16 = synthBytes(78, 16)
        val overrideFuse16 = synthBytes(79, 16)

        fun cByteList(bytes: ByteArray): String =
            "{ " + bytes.joinToString(", ") { "0x%02x".format(it) } + " }"

        val mixedText = buildString {
            appendLine("# Synthetic KIRK7 + sceChnnlsv bundle")
            appendLine("[kirk7]")
            appendLine("03 ${toHex(kirkMap.getValue(0x03))} ; table whitespace")
            appendLine("0x04\t${toHex(kirkMap.getValue(0x04))} # tab separated")
            appendLine("kirk7_05 = ${toHex(kirkMap.getValue(0x05))} // inline slash")
            appendLine("kirk7_0x0C = ${toHex(kirkMap.getValue(0x0C))}")
            appendLine("kirk7[0x0D] = ${toHex(kirkMap.getValue(0x0D))}")
            appendLine("kirk7[e] = ${toHex(kirkMap.getValue(0x0E))}")
            appendLine("0x10 = ${toHex(kirkMap.getValue(0x10))}")
            appendLine("11 = ${toHex(kirkMap.getValue(0x11))}")
            appendLine("kirk7[12] = ${toHex(kirkMap.getValue(0x12))}")
            appendLine("kirk7_53 = ${cByteList(kirkMap.getValue(0x53))}")
            appendLine("57 = [${kirkMap.getValue(0x57).joinToString(",") { "0x%x".format(it.toInt() and 0xFF) }}]")
            appendLine("0x64 ${kirkMap.getValue(0x64).joinToString(" ") { "%02X".format(it) }}")
            // Extra non-required seeds must be ignored cleanly
            appendLine("kirk7_02 = ${toHex(synthBytes(90, 16))}")
            appendLine("99 unused")
            appendLine()
            appendLine("[sd_keys]")
            appendLine("hash198c = ${cByteList(sd2)}")
            appendLine("key199c = ${toHex(sd3)}")
            appendLine("sd_hash_key_4 = ${toHex(sd4)}")
            appendLine("hash19bc = ${toHex(sd5)}")
            appendLine("sdhashkey6 = ${toHex(sd6)}")
            appendLine("key19dc = ${cByteList(sd7)}")
            appendLine("kirk5_fuse_key = ${toHex(bundleFuse16)}")
        }

        // UTF-8, UTF-8 BOM, UTF-16LE BOM, UTF-16BE BOM
        val utf8Bytes = mixedText.toByteArray(StandardCharsets.UTF_8)
        val utf8BomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8Bytes
        val utf16LeBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + mixedText.toByteArray(StandardCharsets.UTF_16LE)
        val utf16BeBytes = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + mixedText.toByteArray(StandardCharsets.UTF_16BE)

        for (encoded in listOf(utf8Bytes, utf8BomBytes, utf16LeBytes, utf16BeBytes)) {
            val parsed = PortableCryptoKeys.fromKirkBundle(encoded)
            for (seed in PortableCryptoKeys.REQUIRED_KIRK7_SEEDS) {
                assertArrayEquals(kirkMap.getValue(seed), parsed.kirk7Key(seed))
            }
            assertArrayEquals(sd2, parsed.sdHashKey2_16)
            assertArrayEquals(sd3, parsed.sdHashKey3_16)
            assertArrayEquals(sd4, parsed.sdHashKey4_16)
            assertArrayEquals(sd5, parsed.sdHashKey5_16)
            assertArrayEquals(sd6, parsed.sdHashKey6_16)
            assertArrayEquals(sd7, parsed.sdHashKey7_16)
            assertTrue(parsed.hasKirk5FuseKey)
            assertArrayEquals(bundleFuse16, parsed.kirk5FuseKey16)

            // Explicit fuseId16 parameter overrides kirk5_fuse_key in bundle
            val overridden = PortableCryptoKeys.fromKirkBundle(encoded, fuseId16 = overrideFuse16)
            assertArrayEquals(overrideFuse16, overridden.kirk5FuseKey16)
            parsed.clear()
            overridden.clear()
        }

        // Compact binary with magic "CDKKIRK1": 296 B (without kirk5) and 312 B (with kirk5)
        val referenceKeys = PortableCryptoKeys(kirkMap, sd2, sd3, sd4, sd5, sd6, sd7, bundleFuse16)
        val compact296 = referenceKeys.toCompactBinaryBundle(includeKirk5 = false)
        val compact312 = referenceKeys.toCompactBinaryBundle(includeKirk5 = true)
        assertEquals(296, compact296.size)
        assertEquals(312, compact312.size)

        val from296 = PortableCryptoKeys.fromKirkBundle(compact296)
        assertFalse(from296.hasKirk5FuseKey)
        assertNull(from296.kirk5FuseKey16)
        assertArrayEquals(kirkMap.getValue(0x64), from296.kirk7Key(0x64))
        assertArrayEquals(sd7, from296.sdHashKey7_16)

        val from312 = PortableCryptoKeys.fromKirkBundle(compact312)
        assertTrue(from312.hasKirk5FuseKey)
        assertArrayEquals(bundleFuse16, from312.kirk5FuseKey16)
        val from312Override = PortableCryptoKeys.fromKirkBundle(compact312, fuseId16 = overrideFuse16)
        assertArrayEquals(overrideFuse16, from312Override.kirk5FuseKey16)

        // Raw binary without magic: 288 B and 304 B in exact same slot order
        val raw288 = compact296.copyOfRange(8, compact296.size)
        val raw304 = compact312.copyOfRange(8, compact312.size)
        assertEquals(288, raw288.size)
        assertEquals(304, raw304.size)

        val from288 = PortableCryptoKeys.fromKirkBundle(raw288)
        assertFalse(from288.hasKirk5FuseKey)
        assertArrayEquals(kirkMap.getValue(0x03), from288.kirk7Key(0x03))
        assertArrayEquals(sd5, from288.sdHashKey5_16)

        val from304 = PortableCryptoKeys.fromKirkBundle(raw304)
        assertTrue(from304.hasKirk5FuseKey)
        assertArrayEquals(bundleFuse16, from304.kirk5FuseKey16)

        // Redacted toString() and clear()
        val rendered = referenceKeys.toString()
        assertEquals("PortableCryptoKeys(kirk7Count=12, hasKirk5FuseKey=true, secrets=[REDACTED])", rendered)
        assertFalse(rendered.contains(toHex(bundleFuse16).take(6), ignoreCase = true))
        referenceKeys.clear()
        assertFalse(referenceKeys.hasKirk5FuseKey)
        assertNull(referenceKeys.kirk5FuseKey16)
        assertTrue(referenceKeys.kirk7Key(0x03).all { it == 0.toByte() })
        assertTrue(referenceKeys.sdHashKey2_16.all { it == 0.toByte() })

        // Reject invalid/incomplete bundles
        val missingSeedText = mixedText.lineSequence().filterNot { "kirk7_05" in it }.joinToString("\n")
        val badRequiredHexText = mixedText.replace(toHex(kirkMap.getValue(0x03)), "1234ABCD")
        for (badBundle in listOf(
            ByteArray(0),
            ByteArray(PortableCryptoKeys.MAX_BUNDLE_BYTES + 1),
            "CDKKIRK1".toByteArray(StandardCharsets.US_ASCII) + ByteArray(292), // 300 B invalid magic size
            ByteArray(80) { (0x15 + it).toByte() }, // arbitrary binary size
            missingSeedText.toByteArray(StandardCharsets.UTF_8),
            badRequiredHexText.toByteArray(StandardCharsets.UTF_8),
        )) {
            assertEquals(
                SaveErrorCode.INVALID_INPUT,
                assertThrows(SaveKitException::class.java) {
                    PortableCryptoKeys.fromKirkBundle(badBundle)
                }.code,
            )
        }
        assertEquals(
            SaveErrorCode.INVALID_INPUT,
            assertThrows(SaveKitException::class.java) {
                PortableCryptoKeys.fromKirkBundle(compact296, fuseId16 = ByteArray(15))
            }.code,
        )
    }

    @Test
    fun portableSavedataSceChnnlsvModes1_3_5MultiChunkNoPaddingSubModes2_4_6AndTamperDetection() {
        val fuseKey16 = synthBytes(101, 16)
        val wrongFuseKey16 = synthBytes(102, 16)
        val keysWithFuse = buildSyntheticPortableKeys(baseSeed = 50, kirk5FuseKey16 = fuseKey16)
        val keysWithWrongFuse = buildSyntheticPortableKeys(baseSeed = 50, kirk5FuseKey16 = wrongFuseKey16)
        val keysWithoutFuse = buildSyntheticPortableKeys(baseSeed = 50, kirk5FuseKey16 = null)
        val wrongKirkKeys = buildSyntheticPortableKeys(baseSeed = 90, kirk5FuseKey16 = fuseKey16)
        val gameKey16 = synthBytes(103, 16)
        val wrongGameKey16 = synthBytes(104, 16)

        // Use titleCap = 68 so total SFO length is not a 16-byte multiple, exercising padZeroTo16 SFO MAC matching!
        val sfoTemplate = buildSyntheticPortableSfo(titleCap = 68)
        assertTrue("Synthetic SFO should not be 16-byte aligned", sfoTemplate.size % 16 != 0)

        val plainDir = File(temp.newFolder(), "ULUS10041DATA00").apply { mkdirs() }
        File(plainDir, "PARAM.SFO").writeBytes(sfoTemplate)
        // Non-multiple of 16 and > 0x800 (2048 B) across multiple chunks!
        val plainDataBin = ByteArray(2_777) { ((it * 23 + 5) and 0xFF).toByte() }
        val plainExtraBin = ByteArray(5_123) { ((it * 41 + 19) and 0xFF).toByte() }
        val icon0 = ByteArray(300) { (it + 1).toByte() }
        File(plainDir, "DATA.BIN").writeBytes(plainDataBin)
        File(plainDir, "EXTRA.BIN").writeBytes(plainExtraBin)
        File(plainDir, "ICON0.PNG").writeBytes(icon0)

        val protectedSet = setOf("DATA.BIN", "EXTRA.BIN")

        assertEquals(SaveFormatKind.PORTABLE_FOLDER, SaveDirectoryDetector.detect(plainDir))
        val mode0Info = PsvVmpVmeAndPortableEngine.inspectPortableSave(plainDir)
        assertEquals(0, mode0Info.dataMode)
        assertEquals(0, mode0Info.sfoMacSubMode)
        assertFalse(mode0Info.hasPgdFiles)

        // 1. Round-trip Modes 1, 3, 5 WITHOUT kirk5 (0x01 filler at +0x20..0x2F, exact 16 + plain.size on disk!)
        for ((mode, expectedModeByte, expectedSubMode) in listOf(
            Triple(1, 0x01.toByte(), 2),
            Triple(3, 0x21.toByte(), 4),
            Triple(5, 0x41.toByte(), 6),
        )) {
            val encDir = File(temp.newFolder(), "ENC-NOFUSE-M$mode")
            val gk = if (mode == 1) null else gameKey16
            PsvVmpVmeAndPortableEngine.encryptPortableData(
                sourceDir = plainDir,
                destDir = encDir,
                mode = mode,
                keys = keysWithoutFuse,
                gameKey16 = gk,
                protectedFileNames = protectedSet,
            )

            // CRITICAL: on-disk ciphertext size == 16 + plain.size (NO PKCS5Padding!)
            assertEquals((16 + plainDataBin.size).toLong(), File(encDir, "DATA.BIN").length())
            assertEquals((16 + plainExtraBin.size).toLong(), File(encDir, "EXTRA.BIN").length())
            assertEquals(icon0.size.toLong(), File(encDir, "ICON0.PNG").length())

            val encParams = SaveSfoDocument.parse(File(encDir, "PARAM.SFO").readBytes()).raw("SAVEDATA_PARAMS")!!
            assertEquals(expectedModeByte, encParams[0])
            assertTrue("Without kirk5, +0x20..0x2F must be 0x01 filler", (0x20 until 0x30).all { encParams[it] == 0x01.toByte() })

            val info = PsvVmpVmeAndPortableEngine.inspectPortableSave(encDir)
            assertEquals(mode, info.dataMode)
            assertEquals(expectedSubMode, info.sfoMacSubMode)
            assertEquals(mode == 3 || mode == 5, info.requiresGameKey)
            assertFalse(info.isConsoleFuseBound)

            val decDir = File(temp.newFolder(), "DEC-NOFUSE-M$mode")
            PsvVmpVmeAndPortableEngine.decryptPortableData(
                sourceDir = encDir,
                destDir = decDir,
                keys = keysWithoutFuse,
                gameKey16 = gk,
            )
            assertArrayEquals(plainDataBin, File(decDir, "DATA.BIN").readBytes())
            assertArrayEquals(plainExtraBin, File(decDir, "EXTRA.BIN").readBytes())
            assertArrayEquals(icon0, File(decDir, "ICON0.PNG").readBytes())
        }

        // 2. Sub-modes 2, 4, 6 WITH kirk5FuseKey16 (strict fuse MAC verification + fallback without kirk5)
        for ((mode, expectedModeByte, expectedSubMode) in listOf(
            Triple(1, 0x01.toByte(), 2),
            Triple(3, 0x21.toByte(), 4),
            Triple(5, 0x41.toByte(), 6),
        )) {
            val encFuseDir = File(temp.newFolder(), "ENC-FUSE-M$mode")
            val gk = if (mode == 1) null else gameKey16
            PsvVmpVmeAndPortableEngine.encryptPortableData(
                sourceDir = plainDir,
                destDir = encFuseDir,
                mode = mode,
                keys = keysWithFuse,
                gameKey16 = gk,
                protectedFileNames = protectedSet,
            )

            val encParams = SaveSfoDocument.parse(File(encFuseDir, "PARAM.SFO").readBytes()).raw("SAVEDATA_PARAMS")!!
            assertEquals("Mode byte must stay 0x01/0x21/0x41 without 0x02 bit", expectedModeByte, encParams[0])
            val info = PsvVmpVmeAndPortableEngine.inspectPortableSave(encFuseDir)
            assertEquals(mode, info.dataMode)
            assertEquals(expectedSubMode, info.sfoMacSubMode)
            assertTrue("Real CMD 5 hash at +0x20..0x2F must mark save fuse-bound", info.isConsoleFuseBound)

            // Correct kirk5FuseKey16 succeeds with requireFuseKeyVerification = true
            val decWithFuse = File(temp.newFolder(), "DEC-WITH-FUSE-M$mode")
            PsvVmpVmeAndPortableEngine.decryptPortableData(
                sourceDir = encFuseDir,
                destDir = decWithFuse,
                keys = keysWithFuse,
                gameKey16 = gk,
                requireFuseKeyVerification = true,
            )
            assertArrayEquals(plainDataBin, File(decWithFuse, "DATA.BIN").readBytes())
            assertArrayEquals(plainExtraBin, File(decWithFuse, "EXTRA.BIN").readBytes())

            // Wrong kirk5FuseKey16 fails with KEY_MISMATCH
            assertEquals(
                SaveErrorCode.KEY_MISMATCH,
                assertThrows(SaveKitException::class.java) {
                    PsvVmpVmeAndPortableEngine.decryptPortableData(
                        sourceDir = encFuseDir,
                        destDir = File(temp.newFolder(), "BAD-FUSE-M$mode"),
                        keys = keysWithWrongFuse,
                        gameKey16 = gk,
                    )
                }.code,
            )

            // Missing kirk5 with requireFuseKeyVerification = true fails with MISSING_KEY
            assertEquals(
                SaveErrorCode.MISSING_KEY,
                assertThrows(SaveKitException::class.java) {
                    PsvVmpVmeAndPortableEngine.decryptPortableData(
                        sourceDir = encFuseDir,
                        destDir = File(temp.newFolder(), "REQ-FUSE-MISSING-M$mode"),
                        keys = keysWithoutFuse,
                        gameKey16 = gk,
                        requireFuseKeyVerification = true,
                    )
                }.code,
            )

            // Standard save (0x01/0x21/0x41) WITHOUT kirk5 and requireFuseKeyVerification = false succeeds
            // by validating +0x10, +0x70, and SAVEDATA_FILE_LIST MACs!
            val decWithoutFuse = File(temp.newFolder(), "DEC-FALLBACK-NOFUSE-M$mode")
            PsvVmpVmeAndPortableEngine.decryptPortableData(
                sourceDir = encFuseDir,
                destDir = decWithoutFuse,
                keys = keysWithoutFuse,
                gameKey16 = gk,
                requireFuseKeyVerification = false,
            )
            assertArrayEquals(plainDataBin, File(decWithoutFuse, "DATA.BIN").readBytes())
            assertArrayEquals(plainExtraBin, File(decWithoutFuse, "EXTRA.BIN").readBytes())
        }

        // Explicit 0x02 bit in SAVEDATA_PARAMS[0] without kirk5 must fail with MISSING_KEY even when requireFuseKeyVerification = false
        val explicitBit02Dir = File(temp.newFolder(), "M1-EXPLICIT-BIT02").apply { mkdirs() }
        val baseM1Fuse = File(temp.newFolder(), "M1-BASE-FUSE")
        PsvVmpVmeAndPortableEngine.encryptPortableData(
            sourceDir = plainDir,
            destDir = baseM1Fuse,
            mode = 1,
            keys = keysWithFuse,
            gameKey16 = null,
            protectedFileNames = protectedSet,
        )
        baseM1Fuse.listFiles()!!.forEach { it.copyTo(File(explicitBit02Dir, it.name)) }
        run {
            val doc02 = SaveSfoDocument.parse(File(explicitBit02Dir, "PARAM.SFO").readBytes())
            val rawP = doc02.raw("SAVEDATA_PARAMS")!!
            rawP[0] = 0x13 // mode 1 (0x10 | 0x01) with bit 0x02 set
            rawP.fill(0, 0x10, 0x20)
            doc02.setRawFixed("SAVEDATA_PARAMS", rawP)
            val sfoBytes = doc02.toBytes()
            val paddedSfo = if (sfoBytes.size % 16 == 0) sfoBytes else ByteArray(((sfoBytes.size + 15) / 16) * 16).also {
                sfoBytes.copyInto(it, 0, 0, sfoBytes.size)
            }
            val mac10 = PsvVmpVmeAndPortableEngine.sdMac(paddedSfo, 1, null, keysWithFuse)
            mac10.copyInto(rawP, 0x10)
            doc02.setRawFixed("SAVEDATA_PARAMS", rawP)
            File(explicitBit02Dir, "PARAM.SFO").writeBytes(doc02.toBytes())

            val bit02Info = PsvVmpVmeAndPortableEngine.inspectPortableSave(explicitBit02Dir)
            assertEquals(1, bit02Info.dataMode)
            assertEquals(2, bit02Info.sfoMacSubMode)
            assertTrue(bit02Info.isConsoleFuseBound)

            assertEquals(
                SaveErrorCode.MISSING_KEY,
                assertThrows(SaveKitException::class.java) {
                    PsvVmpVmeAndPortableEngine.decryptPortableData(
                        sourceDir = explicitBit02Dir,
                        destDir = File(temp.newFolder(), "M1-BIT02-NOFUSE-OUT"),
                        keys = keysWithoutFuse,
                        gameKey16 = null,
                        requireFuseKeyVerification = false,
                    )
                }.code,
            )
            val decBit02WithFuse = File(temp.newFolder(), "M1-BIT02-FUSE-OUT")
            PsvVmpVmeAndPortableEngine.decryptPortableData(
                sourceDir = explicitBit02Dir,
                destDir = decBit02WithFuse,
                keys = keysWithFuse,
                gameKey16 = null,
                requireFuseKeyVerification = false,
            )
            assertArrayEquals(plainDataBin, File(decBit02WithFuse, "DATA.BIN").readBytes())
        }

        // 3. Missing gameKey16 on mode 3/5 -> MISSING_KEY; wrong gameKey16 -> INTEGRITY_FAILED
        assertEquals(
            SaveErrorCode.MISSING_KEY,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.encryptPortableData(
                    sourceDir = plainDir,
                    destDir = File(temp.newFolder(), "M3-NO-GK"),
                    mode = 3,
                    keys = keysWithoutFuse,
                    gameKey16 = null,
                )
            }.code,
        )

        val encMode5 = File(temp.newFolder(), "TAMPER-BASE-M5")
        PsvVmpVmeAndPortableEngine.encryptPortableData(
            sourceDir = plainDir,
            destDir = encMode5,
            mode = 5,
            keys = keysWithFuse,
            gameKey16 = gameKey16,
            protectedFileNames = protectedSet,
        )

        assertEquals(
            SaveErrorCode.INTEGRITY_FAILED,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    sourceDir = encMode5,
                    destDir = File(temp.newFolder(), "M5-WRONG-GK"),
                    keys = keysWithFuse,
                    gameKey16 = wrongGameKey16,
                )
            }.code,
        )

        // Wrong kirk7 bundle -> KEY_MISMATCH on PARAM.SFO
        assertEquals(
            SaveErrorCode.KEY_MISMATCH,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    sourceDir = encMode5,
                    destDir = File(temp.newFolder(), "M5-WRONG-KIRK"),
                    keys = wrongKirkKeys,
                    gameKey16 = gameKey16,
                )
            }.code,
        )

        // Tampered DATA.BIN -> INTEGRITY_FAILED
        val tamperedDataDir = File(temp.newFolder(), "M5-TAMPER-DATA").apply { mkdirs() }
        encMode5.listFiles()!!.forEach { it.copyTo(File(tamperedDataDir, it.name)) }
        val tamperedBin = File(tamperedDataDir, "DATA.BIN").readBytes().also {
            it[it.size - 1] = (it.last().toInt() xor 0xFF).toByte()
        }
        File(tamperedDataDir, "DATA.BIN").writeBytes(tamperedBin)
        assertEquals(
            SaveErrorCode.INTEGRITY_FAILED,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    sourceDir = tamperedDataDir,
                    destDir = File(temp.newFolder(), "M5-TAMPER-DATA-OUT"),
                    keys = keysWithFuse,
                    gameKey16 = gameKey16,
                )
            }.code,
        )

        // Tampered PARAM.SFO -> KEY_MISMATCH
        val tamperedSfoDir = File(temp.newFolder(), "M5-TAMPER-SFO").apply { mkdirs() }
        encMode5.listFiles()!!.forEach { it.copyTo(File(tamperedSfoDir, it.name)) }
        val mutatedDoc = SaveSfoDocument.parse(File(tamperedSfoDir, "PARAM.SFO").readBytes()).apply {
            title = "Tampered Title"
        }
        File(tamperedSfoDir, "PARAM.SFO").writeBytes(mutatedDoc.toBytes())
        assertEquals(
            SaveErrorCode.KEY_MISMATCH,
            assertThrows(SaveKitException::class.java) {
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    sourceDir = tamperedSfoDir,
                    destDir = File(temp.newFolder(), "M5-TAMPER-SFO-OUT"),
                    keys = keysWithFuse,
                    gameKey16 = gameKey16,
                )
            }.code,
        )

        // 4. "\0PGD" container detection & rejection preserved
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
        keysWithWrongFuse.clear()
        keysWithoutFuse.clear()
        wrongKirkKeys.clear()
    }

    private fun oracleAesCbcZeroIv(encrypt: Boolean, key16: ByteArray, data: ByteArray): ByteArray {
        val keyCopy = key16.copyOf()
        val zeroIv = ByteArray(16)
        return try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(
                if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
                SecretKeySpec(keyCopy, "AES"),
                IvParameterSpec(zeroIv),
            )
            cipher.doFinal(data)
        } finally {
            keyCopy.fill(0)
            zeroIv.fill(0)
        }
    }

    private fun oracleGf128Double(block16: ByteArray): ByteArray {
        val out = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) {
            val v = block16[i].toInt() and 0xFF
            out[i] = ((v shl 1) or carry).toByte()
            carry = (v ushr 7) and 1
        }
        if (carry != 0) {
            out[15] = (out[15].toInt() xor 0x87).toByte()
        }
        return out
    }

    private fun oracleCmacAes128(key16: ByteArray, message: ByteArray): ByteArray {
        val zeros16 = ByteArray(16)
        var l: ByteArray? = null
        var k1: ByteArray? = null
        var k2: ByteArray? = null
        var work: ByteArray? = null
        var enc: ByteArray? = null
        return try {
            l = oracleAesCbcZeroIv(encrypt = true, key16 = key16, data = zeros16)
            k1 = oracleGf128Double(l)
            k2 = oracleGf128Double(k1)
            if (message.isNotEmpty() && message.size % 16 == 0) {
                work = message.copyOf()
                val lastOff = work.size - 16
                for (i in 0 until 16) {
                    work[lastOff + i] = (work[lastOff + i].toInt() xor k1[i].toInt()).toByte()
                }
            } else {
                val paddedBlocks = (message.size / 16) + 1
                work = ByteArray(paddedBlocks * 16)
                if (message.isNotEmpty()) {
                    message.copyInto(work, 0, 0, message.size)
                }
                work[message.size] = 0x80.toByte()
                val lastOff = work.size - 16
                for (i in 0 until 16) {
                    work[lastOff + i] = (work[lastOff + i].toInt() xor k2[i].toInt()).toByte()
                }
            }
            enc = oracleAesCbcZeroIv(encrypt = true, key16 = key16, data = work)
            enc.copyOfRange(enc.size - 16, enc.size)
        } finally {
            zeros16.fill(0)
            l?.fill(0)
            k1?.fill(0)
            k2?.fill(0)
            work?.fill(0)
            enc?.fill(0)
        }
    }

    private fun oracleSdMac(
        data: ByteArray,
        mode: Int,
        gameKey16: ByteArray?,
        keys: PortableCryptoKeys,
    ): ByteArray {
        val seed = when (mode) {
            1 -> 0x03
            2 -> 0x05
            3 -> 0x0C
            4 -> 0x0D
            5 -> 0x10
            6 -> 0x11
            else -> throw IllegalArgumentException("Unsupported mode: $mode")
        }
        val seedKey = keys.kirk7Key(seed)
        var mac: ByteArray? = null
        var hk: ByteArray? = null
        var fuseKey: ByteArray? = null
        var cmd5: ByteArray? = null
        var succeeded = false
        return try {
            mac = oracleCmacAes128(seedKey, data)
            if (mode == 3 || mode == 4) {
                hk = keys.sdHashKey2_16
                for (i in 0 until 16) mac[i] = (mac[i].toInt() xor hk[i].toInt()).toByte()
            } else if (mode == 5 || mode == 6) {
                hk = keys.sdHashKey5_16
                for (i in 0 until 16) mac[i] = (mac[i].toInt() xor hk[i].toInt()).toByte()
            }
            if (mode == 2 || mode == 4 || mode == 6) {
                fuseKey = requireNotNull(keys.kirk5FuseKey16)
                cmd5 = oracleAesCbcZeroIv(encrypt = true, key16 = fuseKey, data = mac)
                val next = oracleAesCbcZeroIv(encrypt = true, key16 = seedKey, data = cmd5)
                mac.fill(0)
                mac = next
            }
            if (gameKey16 != null) {
                for (i in 0 until 16) mac[i] = (mac[i].toInt() xor gameKey16[i].toInt()).toByte()
                val next = oracleAesCbcZeroIv(encrypt = true, key16 = seedKey, data = mac)
                mac.fill(0)
                mac = next
            }
            succeeded = true
            mac
        } finally {
            if (!succeeded) mac?.fill(0)
            seedKey.fill(0)
            hk?.fill(0)
            fuseKey?.fill(0)
            cmd5?.fill(0)
        }
    }

    private fun oracleVerifyEncryptedPayloadAndMac(
        plain: ByteArray,
        onDisk: ByteArray,
        storedFileMac16: ByteArray,
        oddMode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
    ) {
        assertEquals(16 + plain.size, onDisk.size)
        val effectiveGameKey = if (oddMode == 3 || oddMode == 5) gameKey16 else null
        val header16 = onDisk.copyOfRange(0, 16)
        val pureHdrWork = header16.copyOf()
        val hdrWork = header16.copyOf()
        var kHdr: ByteArray? = null
        var hkPre: ByteArray? = null
        var hkPost: ByteArray? = null
        var headerTail: ByteArray? = null
        var unwrapped16: ByteArray? = null
        var kStream: ByteArray? = null
        var ctrBlocks: ByteArray? = null
        var keystream: ByteArray? = null
        var alignedCipher: ByteArray? = null
        var macInput: ByteArray? = null
        var expectedMac: ByteArray? = null

        try {
            if (effectiveGameKey != null) {
                for (i in 0 until 16) hdrWork[i] = (hdrWork[i].toInt() xor effectiveGameKey[i].toInt()).toByte()
            }
            val streamSeed = when (oddMode) {
                1 -> {
                    kHdr = keys.kirk7Key(0x04)
                    headerTail = oracleAesCbcZeroIv(encrypt = false, key16 = kHdr, data = pureHdrWork)
                    unwrapped16 = oracleAesCbcZeroIv(encrypt = false, key16 = kHdr, data = hdrWork)
                    0x53
                }
                3 -> {
                    hkPre = keys.sdHashKey4_16
                    for (i in 0 until 16) {
                        pureHdrWork[i] = (pureHdrWork[i].toInt() xor hkPre[i].toInt()).toByte()
                        hdrWork[i] = (hdrWork[i].toInt() xor hkPre[i].toInt()).toByte()
                    }
                    kHdr = keys.kirk7Key(0x0E)
                    headerTail = oracleAesCbcZeroIv(encrypt = false, key16 = kHdr, data = pureHdrWork)
                    unwrapped16 = oracleAesCbcZeroIv(encrypt = false, key16 = kHdr, data = hdrWork)
                    hkPost = keys.sdHashKey3_16
                    for (i in 0 until 16) {
                        headerTail[i] = (headerTail[i].toInt() xor hkPost[i].toInt()).toByte()
                        unwrapped16[i] = (unwrapped16[i].toInt() xor hkPost[i].toInt()).toByte()
                    }
                    0x57
                }
                5 -> {
                    hkPre = keys.sdHashKey7_16
                    for (i in 0 until 16) {
                        pureHdrWork[i] = (pureHdrWork[i].toInt() xor hkPre[i].toInt()).toByte()
                        hdrWork[i] = (hdrWork[i].toInt() xor hkPre[i].toInt()).toByte()
                    }
                    kHdr = keys.kirk7Key(0x12)
                    headerTail = oracleAesCbcZeroIv(encrypt = false, key16 = kHdr, data = pureHdrWork)
                    unwrapped16 = oracleAesCbcZeroIv(encrypt = false, key16 = kHdr, data = hdrWork)
                    hkPost = keys.sdHashKey6_16
                    for (i in 0 until 16) {
                        headerTail[i] = (headerTail[i].toInt() xor hkPost[i].toInt()).toByte()
                        unwrapped16[i] = (unwrapped16[i].toInt() xor hkPost[i].toInt()).toByte()
                    }
                    0x64
                }
                else -> throw IllegalArgumentException("Unsupported odd mode: $oddMode")
            }

            // On-disk header16 originates from random12 || 0x00000000 without effectiveGameKey XOR;
            // effectiveGameKey is applied only to hdrWork to derive the CTR keystream seed (unwrapped16).
            for (i in 12 until 16) {
                assertEquals("Unwrapped header tail byte $i must be 0", 0.toByte(), headerTail[i])
            }

            val alignedLen = ((plain.size + 15) / 16) * 16
            alignedCipher = ByteArray(alignedLen)
            if (alignedLen > 0) {
                val nBlocks = alignedLen / 16
                ctrBlocks = ByteArray(alignedLen)
                val ctrView = ByteBuffer.wrap(ctrBlocks).order(LITTLE_ENDIAN)
                for (blk in 0 until nBlocks) {
                    val pos = blk * 16
                    unwrapped16.copyInto(ctrBlocks, pos, 0, 12)
                    ctrView.putInt(pos + 12, blk + 1)
                }
                kStream = keys.kirk7Key(streamSeed)
                keystream = oracleAesCbcZeroIv(encrypt = false, key16 = kStream, data = ctrBlocks)
                for (i in plain.indices) {
                    alignedCipher[i] = (plain[i].toInt() xor keystream[i].toInt()).toByte()
                }
                assertArrayEquals(
                    alignedCipher.copyOfRange(0, plain.size),
                    onDisk.copyOfRange(16, onDisk.size),
                )
            }

            macInput = header16 + alignedCipher
            expectedMac = oracleSdMac(macInput, oddMode, effectiveGameKey, keys)
            assertArrayEquals(expectedMac, storedFileMac16)
        } finally {
            header16.fill(0)
            pureHdrWork.fill(0)
            hdrWork.fill(0)
            kHdr?.fill(0)
            hkPre?.fill(0)
            hkPost?.fill(0)
            headerTail?.fill(0)
            unwrapped16?.fill(0)
            kStream?.fill(0)
            ctrBlocks?.fill(0)
            keystream?.fill(0)
            alignedCipher?.fill(0)
            macInput?.fill(0)
            expectedMac?.fill(0)
        }
    }

    private fun oracleExpectedSavedataParams(
        encryptedSfoBytes: ByteArray,
        oddMode: Int,
        keys: PortableCryptoKeys,
    ): ByteArray {
        val doc = SaveSfoDocument.parse(encryptedSfoBytes)
        val params = ByteArray(PsvVmpVmeAndPortableEngine.PORTABLE_SAVEDATA_PARAMS_BYTES)

        fun paddedSfoBytes(): ByteArray {
            val raw = doc.toBytes()
            val rem = raw.size % 16
            return if (rem == 0) raw else raw.copyOf(raw.size + (16 - rem))
        }

        doc.setRawFixed("SAVEDATA_PARAMS", params)
        val step1 = paddedSfoBytes()
        try {
            if (keys.hasKirk5FuseKey) {
                val mac20 = oracleSdMac(step1, oddMode + 1, null, keys)
                try {
                    mac20.copyInto(params, 0x20)
                } finally {
                    mac20.fill(0)
                }
            } else {
                params.fill(0x01.toByte(), 0x20, 0x30)
            }
        } finally {
            step1.fill(0)
        }

        params[0] = when (oddMode) {
            1 -> 0x01.toByte()
            3 -> 0x21.toByte()
            5 -> 0x41.toByte()
            else -> throw IllegalArgumentException("Unsupported odd mode: $oddMode")
        }

        if (oddMode == 3 || oddMode == 5) {
            doc.setRawFixed("SAVEDATA_PARAMS", params)
            val step4 = paddedSfoBytes()
            try {
                val mac70 = oracleSdMac(step4, oddMode, null, keys)
                try {
                    mac70.copyInto(params, 0x70)
                } finally {
                    mac70.fill(0)
                }
            } finally {
                step4.fill(0)
            }
        }

        doc.setRawFixed("SAVEDATA_PARAMS", params)
        val step5 = paddedSfoBytes()
        try {
            val mac10 = oracleSdMac(step5, 1, null, keys)
            try {
                mac10.copyInto(params, 0x10)
            } finally {
                mac10.fill(0)
            }
        } finally {
            step5.fill(0)
        }

        return params
    }

    @Test
    fun portableBoundarySizesAndIndependentCryptographicOracleAcrossModes1_3_5() {
        val boundarySizes = listOf(0, 1, 15, 16, 17, 2048, 2049, 2064, 2777, 4096, 5123)
        val fuseKey16 = synthBytes(120, 16)
        val gameKey16 = synthBytes(121, 16)
        val keysWithFuse = buildSyntheticPortableKeys(baseSeed = 60, kirk5FuseKey16 = fuseKey16)
        val keysWithoutFuse = buildSyntheticPortableKeys(baseSeed = 60, kirk5FuseKey16 = null)

        try {
            // Exercise both non-16-byte-aligned SFO (titleCap = 68) and 16-byte-aligned SFO (titleCap = 64)
            for (titleCap in listOf(68, 64)) {
                val sfoTemplate = buildSyntheticPortableSfo(titleCap = titleCap)
                if (titleCap == 68) {
                    assertTrue(sfoTemplate.size % 16 != 0)
                } else {
                    assertEquals(0, sfoTemplate.size % 16)
                }

                val plainDir = File(temp.newFolder(), "ULUS10999BND$titleCap").apply { mkdirs() }
                File(plainDir, "PARAM.SFO").writeBytes(sfoTemplate)

                val plainByFileName = LinkedHashMap<String, ByteArray>(boundarySizes.size)
                for ((idx, sz) in boundarySizes.withIndex()) {
                    val fileName = "B%04d.BIN".format(Locale.US, sz)
                    val payload = ByteArray(sz) { pos -> (((pos * 37) + (idx * 13) + 0x5A) and 0xFF).toByte() }
                    File(plainDir, fileName).writeBytes(payload)
                    plainByFileName[fileName] = payload
                }
                val unprotectedBytes = ByteArray(111) { (it xor 0x33).toByte() }
                File(plainDir, "ICON0.PNG").writeBytes(unprotectedBytes)

                val protectedNames = plainByFileName.keys.toSet()

                for (withFuse in listOf(false, true)) {
                    val activeKeys = if (withFuse) keysWithFuse else keysWithoutFuse
                    for (mode in listOf(1, 3, 5)) {
                        val gk = if (mode == 1) null else gameKey16
                        val encDir = File(temp.newFolder(), "ORACLE-CAP$titleCap-F$withFuse-M$mode")
                        PsvVmpVmeAndPortableEngine.encryptPortableData(
                            sourceDir = plainDir,
                            destDir = encDir,
                            mode = mode,
                            keys = activeKeys,
                            gameKey16 = gk,
                            protectedFileNames = protectedNames,
                        )

                        val encSfoBytes = File(encDir, "PARAM.SFO").readBytes()
                        val encSfoDoc = SaveSfoDocument.parse(encSfoBytes)
                        val rawFileList = requireNotNull(encSfoDoc.raw("SAVEDATA_FILE_LIST"))
                        val rawParams = requireNotNull(encSfoDoc.raw("SAVEDATA_PARAMS"))

                        // Verify SAVEDATA_PARAMS (+0x00, +0x10, +0x20, +0x70) byte-for-byte via independent oracle
                        val expectedParams = oracleExpectedSavedataParams(encSfoBytes, mode, activeKeys)
                        try {
                            assertArrayEquals(
                                "SAVEDATA_PARAMS mismatch for mode=$mode withFuse=$withFuse titleCap=$titleCap",
                                expectedParams,
                                rawParams,
                            )
                        } finally {
                            expectedParams.fill(0)
                            rawParams.fill(0)
                        }

                        // Verify every boundary file on disk (0, 1, 15, 16, 17, 2048, 2049, 2064, 2777, 4096, 5123 B)
                        for ((slotIdx, entry) in plainByFileName.entries.withIndex()) {
                            val (fileName, expectedPlain) = entry
                            val encFile = File(encDir, fileName)
                            assertEquals(
                                "On-disk length must equal 16 + plain.size for $fileName (mode=$mode)",
                                (16 + expectedPlain.size).toLong(),
                                encFile.length(),
                            )
                            val entryOff = slotIdx * PsvVmpVmeAndPortableEngine.PORTABLE_FILE_LIST_ENTRY_BYTES
                            val listedName = Classic2ContainerTools.readAsciiNullTerminated(rawFileList, entryOff, 13)
                            assertEquals(fileName, listedName)
                            val storedMac16 = rawFileList.copyOfRange(entryOff + 13, entryOff + 29)
                            try {
                                oracleVerifyEncryptedPayloadAndMac(
                                    plain = expectedPlain,
                                    onDisk = encFile.readBytes(),
                                    storedFileMac16 = storedMac16,
                                    oddMode = mode,
                                    keys = activeKeys,
                                    gameKey16 = gk,
                                )
                            } finally {
                                storedMac16.fill(0)
                            }
                        }
                        rawFileList.fill(0)
                        assertEquals(unprotectedBytes.size.toLong(), File(encDir, "ICON0.PNG").length())

                        // Verify exact round-trip decryption across all boundary sizes
                        val decDir = File(temp.newFolder(), "DEC-CAP$titleCap-F$withFuse-M$mode")
                        PsvVmpVmeAndPortableEngine.decryptPortableData(
                            sourceDir = encDir,
                            destDir = decDir,
                            keys = activeKeys,
                            gameKey16 = gk,
                            requireFuseKeyVerification = withFuse,
                        )
                        for ((fileName, expectedPlain) in plainByFileName) {
                            assertArrayEquals(
                                "Round-trip mismatch for $fileName (mode=$mode, withFuse=$withFuse)",
                                expectedPlain,
                                File(decDir, fileName).readBytes(),
                            )
                        }
                        assertArrayEquals(unprotectedBytes, File(decDir, "ICON0.PNG").readBytes())
                    }
                }
            }
        } finally {
            fuseKey16.fill(0)
            gameKey16.fill(0)
            keysWithFuse.clear()
            keysWithoutFuse.clear()
        }
    }

    @Test
    fun portableRequireFuseKeyVerificationRejectsUnboundSaveEvenWithKirk5Present() {
        val fuseKey16 = synthBytes(130, 16)
        val gameKey16 = synthBytes(131, 16)
        val keysWithFuse = buildSyntheticPortableKeys(baseSeed = 70, kirk5FuseKey16 = fuseKey16)
        val keysWithoutFuse = buildSyntheticPortableKeys(baseSeed = 70, kirk5FuseKey16 = null)

        try {
            val plainDir = File(temp.newFolder(), "ULUS10888UNBND").apply { mkdirs() }
            File(plainDir, "PARAM.SFO").writeBytes(buildSyntheticPortableSfo("ULUS10888UNBND", titleCap = 68))
            val plainPayload = ByteArray(512) { ((it * 19 + 7) and 0xFF).toByte() }
            File(plainDir, "DATA.BIN").writeBytes(plainPayload)

            for (mode in listOf(1, 3, 5)) {
                val gk = if (mode == 1) null else gameKey16
                val unboundDir = File(temp.newFolder(), "UNBOUND-01FILL-M$mode")
                PsvVmpVmeAndPortableEngine.encryptPortableData(
                    sourceDir = plainDir,
                    destDir = unboundDir,
                    mode = mode,
                    keys = keysWithoutFuse,
                    gameKey16 = gk,
                )

                val inspection = PsvVmpVmeAndPortableEngine.inspectPortableSave(unboundDir)
                assertFalse("Save encrypted without kirk5 must have isConsoleFuseBound=false", inspection.isConsoleFuseBound)

                // requireFuseKeyVerification = true with isFuseBound = false and kirk5 present -> INTEGRITY_FAILED
                assertEquals(
                    SaveErrorCode.INTEGRITY_FAILED,
                    assertThrows(SaveKitException::class.java) {
                        PsvVmpVmeAndPortableEngine.decryptPortableData(
                            sourceDir = unboundDir,
                            destDir = File(temp.newFolder(), "REJECT-UNBOUND-M$mode"),
                            keys = keysWithFuse,
                            gameKey16 = gk,
                            requireFuseKeyVerification = true,
                        )
                    }.code,
                )

                // Also test all-zero +0x20..0x2F (isFuseBound = false) with valid +0x70 and +0x10 hashes -> INTEGRITY_FAILED
                val zero20Dir = File(temp.newFolder(), "UNBOUND-00FILL-M$mode").apply { mkdirs() }
                unboundDir.listFiles()!!.forEach { it.copyTo(File(zero20Dir, it.name)) }
                val zeroDoc = SaveSfoDocument.parse(File(zero20Dir, "PARAM.SFO").readBytes())
                val zeroParams = ByteArray(PsvVmpVmeAndPortableEngine.PORTABLE_SAVEDATA_PARAMS_BYTES)
                zeroParams[0] = when (mode) {
                    1 -> 0x01.toByte()
                    3 -> 0x21.toByte()
                    else -> 0x41.toByte()
                }
                if (mode == 3 || mode == 5) {
                    zeroDoc.setRawFixed("SAVEDATA_PARAMS", zeroParams)
                    val sfo4 = zeroDoc.toBytes().let { raw ->
                        if (raw.size % 16 == 0) raw else raw.copyOf(raw.size + (16 - (raw.size % 16)))
                    }
                    val mac70 = oracleSdMac(sfo4, mode, null, keysWithFuse)
                    mac70.copyInto(zeroParams, 0x70)
                    mac70.fill(0)
                }
                zeroDoc.setRawFixed("SAVEDATA_PARAMS", zeroParams)
                val sfo5 = zeroDoc.toBytes().let { raw ->
                    if (raw.size % 16 == 0) raw else raw.copyOf(raw.size + (16 - (raw.size % 16)))
                }
                val mac10 = oracleSdMac(sfo5, 1, null, keysWithFuse)
                mac10.copyInto(zeroParams, 0x10)
                mac10.fill(0)
                zeroDoc.setRawFixed("SAVEDATA_PARAMS", zeroParams)
                File(zero20Dir, "PARAM.SFO").writeBytes(zeroDoc.toBytes())
                assertFalse(PsvVmpVmeAndPortableEngine.inspectPortableSave(zero20Dir).isConsoleFuseBound)

                assertEquals(
                    SaveErrorCode.INTEGRITY_FAILED,
                    assertThrows(SaveKitException::class.java) {
                        PsvVmpVmeAndPortableEngine.decryptPortableData(
                            sourceDir = zero20Dir,
                            destDir = File(temp.newFolder(), "REJECT-ZERO20-M$mode"),
                            keys = keysWithFuse,
                            gameKey16 = gk,
                            requireFuseKeyVerification = true,
                        )
                    }.code,
                )

                // With requireFuseKeyVerification = false, unbound save still decrypts cleanly
                val allowedOut = File(temp.newFolder(), "ALLOW-UNBOUND-M$mode")
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    sourceDir = unboundDir,
                    destDir = allowedOut,
                    keys = keysWithFuse,
                    gameKey16 = gk,
                    requireFuseKeyVerification = false,
                )
                assertArrayEquals(plainPayload, File(allowedOut, "DATA.BIN").readBytes())
            }
        } finally {
            fuseKey16.fill(0)
            gameKey16.fill(0)
            keysWithFuse.clear()
            keysWithoutFuse.clear()
        }
    }

    @Test
    fun portableFuseProfileMigrationFromFuseAToFuseBViaWithoutKirk5FuseKey() {
        val bundleDefaultFuse = synthBytes(140, 16)
        val fuseA = synthBytes(141, 16)
        val fuseB = ByteArray(16).also { synthBytes(142, 8).copyInto(it, 0, 0, 8) }
        val gameKey16 = synthBytes(143, 16)
        val bundleOwner = buildSyntheticPortableKeys(baseSeed = 80, kirk5FuseKey16 = bundleDefaultFuse)
        val compactBundle = bundleOwner.toCompactBinaryBundle(includeKirk5 = true)
        val keysA = PortableCryptoKeys.fromKirkBundle(compactBundle, fuseId16 = fuseA)
        val parsedFromBundle = PortableCryptoKeys.fromKirkBundle(compactBundle, fuseId16 = null)
        val sourceKeysWithoutFuse = parsedFromBundle.withoutKirk5FuseKey()
        val targetKeysB = PortableCryptoKeys.fromKirkBundle(compactBundle, fuseId16 = fuseB)

        try {
            // Defensive copy check on withoutKirk5FuseKey()
            assertTrue(parsedFromBundle.hasKirk5FuseKey)
            assertFalse(sourceKeysWithoutFuse.hasKirk5FuseKey)
            assertNull(sourceKeysWithoutFuse.kirk5FuseKey16)
            val expected03 = keysA.kirk7Key(0x03)
            val expectedSd2 = keysA.sdHashKey2_16
            parsedFromBundle.clear()
            try {
                assertArrayEquals(expected03, sourceKeysWithoutFuse.kirk7Key(0x03))
                assertArrayEquals(expectedSd2, sourceKeysWithoutFuse.sdHashKey2_16)
            } finally {
                expected03.fill(0)
                expectedSd2.fill(0)
            }

            val plainDir = File(temp.newFolder(), "ULUS10777MIG").apply { mkdirs() }
            File(plainDir, "PARAM.SFO").writeBytes(buildSyntheticPortableSfo("ULUS10777MIG", titleCap = 68))
            val plainPayload = ByteArray(2_064) { ((it * 29 + 11) and 0xFF).toByte() }
            File(plainDir, "DATA.BIN").writeBytes(plainPayload)

            for (mode in listOf(1, 3, 5)) {
                val gk = if (mode == 1) null else gameKey16
                val saveBoundToA = File(temp.newFolder(), "MIG-SRCA-M$mode")
                PsvVmpVmeAndPortableEngine.encryptPortableData(
                    sourceDir = plainDir,
                    destDir = saveBoundToA,
                    mode = mode,
                    keys = keysA,
                    gameKey16 = gk,
                )
                assertTrue(PsvVmpVmeAndPortableEngine.inspectPortableSave(saveBoundToA).isConsoleFuseBound)

                // Reusing targetKeysB directly on fuseA-bound save fails with KEY_MISMATCH
                assertEquals(
                    SaveErrorCode.KEY_MISMATCH,
                    assertThrows(SaveKitException::class.java) {
                        PsvVmpVmeAndPortableEngine.decryptPortableData(
                            sourceDir = saveBoundToA,
                            destDir = File(temp.newFolder(), "MIG-DIRECT-FAIL-M$mode"),
                            keys = targetKeysB,
                            gameKey16 = gk,
                        )
                    }.code,
                )

                // Decrypt with sourceKeysWithoutFuse -> re-encrypt with targetKeysB (rebind workflow)
                val tempDec = File(temp.newFolder(), "MIG-DEC-M$mode")
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    sourceDir = saveBoundToA,
                    destDir = tempDec,
                    keys = sourceKeysWithoutFuse,
                    gameKey16 = gk,
                )
                val reboundToB = File(temp.newFolder(), "MIG-DSTB-M$mode")
                PsvVmpVmeAndPortableEngine.encryptPortableData(
                    sourceDir = tempDec,
                    destDir = reboundToB,
                    mode = mode,
                    keys = targetKeysB,
                    gameKey16 = gk,
                )

                assertTrue(PsvVmpVmeAndPortableEngine.inspectPortableSave(reboundToB).isConsoleFuseBound)

                // fuseB validates destination positively with requireFuseKeyVerification = true
                val verifiedB = File(temp.newFolder(), "MIG-VERIFYB-M$mode")
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    sourceDir = reboundToB,
                    destDir = verifiedB,
                    keys = targetKeysB,
                    gameKey16 = gk,
                    requireFuseKeyVerification = true,
                )
                assertArrayEquals(plainPayload, File(verifiedB, "DATA.BIN").readBytes())

                // fuseA fails on destination (both with requireFuseKeyVerification = false and true)
                for (reqVerify in listOf(false, true)) {
                    assertEquals(
                        SaveErrorCode.KEY_MISMATCH,
                        assertThrows(SaveKitException::class.java) {
                            PsvVmpVmeAndPortableEngine.decryptPortableData(
                                sourceDir = reboundToB,
                                destDir = File(temp.newFolder(), "MIG-FAILA-$reqVerify-M$mode"),
                                keys = keysA,
                                gameKey16 = gk,
                                requireFuseKeyVerification = reqVerify,
                            )
                        }.code,
                    )
                }
            }
        } finally {
            bundleDefaultFuse.fill(0)
            fuseA.fill(0)
            fuseB.fill(0)
            gameKey16.fill(0)
            compactBundle.fill(0)
            bundleOwner.clear()
            keysA.clear()
            parsedFromBundle.clear()
            sourceKeysWithoutFuse.clear()
            targetKeysB.clear()
        }
    }

    @Test
    fun portableKirkBundleAcceptsIdenticalDuplicatesAndRejectsConflictingDuplicates() {
        val kirkMap = buildSyntheticKirkMap(150)
        val sd2 = synthBytes(182, 16)
        val sd3 = synthBytes(183, 16)
        val sd4 = synthBytes(184, 16)
        val sd5 = synthBytes(185, 16)
        val sd6 = synthBytes(186, 16)
        val sd7 = synthBytes(187, 16)
        val fuseKey = synthBytes(188, 16)
        val extra02 = synthBytes(189, 16)
        val conflicting16 = synthBytes(190, 16)
        val overrideFuse16 = synthBytes(191, 16)

        fun cBytes(bytes: ByteArray): String =
            "{ " + bytes.joinToString(", ") { "0x%02x".format(it) } + " }"

        val baseBundleText = buildString {
            for (seed in PortableCryptoKeys.REQUIRED_KIRK7_SEEDS) {
                appendLine("kirk7_%02x = %s".format(Locale.US, seed, toHex(kirkMap.getValue(seed))))
            }
            appendLine("kirk7_02 = ${toHex(extra02)}")
            appendLine("sd_hash_key_2 = ${toHex(sd2)}")
            appendLine("sd_hash_key_3 = ${toHex(sd3)}")
            appendLine("sd_hash_key_4 = ${toHex(sd4)}")
            appendLine("sd_hash_key_5 = ${toHex(sd5)}")
            appendLine("sd_hash_key_6 = ${toHex(sd6)}")
            appendLine("sd_hash_key_7 = ${toHex(sd7)}")
            appendLine("kirk5_fuse_key = ${toHex(fuseKey)}")
        }

        try {
            // 1. Identical duplicates (same alias + cross-alias + different formatting) accepted
            val identicalDuplicatesText = buildString {
                append(baseBundleText)
                appendLine("kirk7_03 = ${cBytes(kirkMap.getValue(0x03))}")
                appendLine("03 = ${toHex(kirkMap.getValue(0x03))}")
                appendLine("kirk7[0x03] = ${cBytes(kirkMap.getValue(0x03))}")
                appendLine("kirk7_02 = ${cBytes(extra02)}")
                appendLine("02 = ${toHex(extra02)}")
                appendLine("sd_hash_key_2 = ${cBytes(sd2)}")
                appendLine("hash198c = ${toHex(sd2)}")
                appendLine("key199c = ${cBytes(sd3)}")
                appendLine("kirk5_fuse_key = ${cBytes(fuseKey)}")
                appendLine("kirk5_key = ${toHex(fuseKey)}")
                appendLine("fuse_key = ${cBytes(fuseKey)}")
            }
            val parsedIdentical = PortableCryptoKeys.fromKirkBundle(
                identicalDuplicatesText.toByteArray(StandardCharsets.UTF_8),
            )
            try {
                assertArrayEquals(kirkMap.getValue(0x03), parsedIdentical.kirk7Key(0x03))
                assertArrayEquals(sd2, parsedIdentical.sdHashKey2_16)
                assertArrayEquals(sd3, parsedIdentical.sdHashKey3_16)
                assertArrayEquals(fuseKey, parsedIdentical.kirk5FuseKey16)
            } finally {
                parsedIdentical.clear()
            }

            // 2. Conflicting duplicates (required kirk7, extra kirk7, sd_hash_key, kirk5_fuse_key) rejected
            val conflictLines = listOf(
                "kirk7_03 = ${toHex(conflicting16)}",
                "03 = ${toHex(conflicting16)}",
                "kirk7[0x03] = ${toHex(conflicting16)}",
                "kirk7_02 = ${toHex(conflicting16)}",
                "02 = ${toHex(conflicting16)}",
                "02 = not_hex_after_valid_seed",
                "kirk7_09 = 1234ABCD",
                "sd_hash_key_2 = ${toHex(conflicting16)}",
                "hash198c = ${toHex(conflicting16)}",
                "kirk5_fuse_key = ${toHex(conflicting16)}",
                "kirk5_key = ${toHex(conflicting16)}",
                "fuse_key = ${toHex(conflicting16)}",
            )
            for (conflictLine in conflictLines) {
                val badBytes = (baseBundleText + conflictLine + "\n").toByteArray(StandardCharsets.UTF_8)
                assertEquals(
                    "Expected INVALID_INPUT for conflict line: $conflictLine",
                    SaveErrorCode.INVALID_INPUT,
                    assertThrows(SaveKitException::class.java) {
                        PortableCryptoKeys.fromKirkBundle(badBytes)
                    }.code,
                )
                assertEquals(
                    "Expected INVALID_INPUT with fuseId16 override for conflict line: $conflictLine",
                    SaveErrorCode.INVALID_INPUT,
                    assertThrows(SaveKitException::class.java) {
                        PortableCryptoKeys.fromKirkBundle(badBytes, fuseId16 = overrideFuse16)
                    }.code,
                )
            }
        } finally {
            kirkMap.values.forEach { it.fill(0) }
            sd2.fill(0)
            sd3.fill(0)
            sd4.fill(0)
            sd5.fill(0)
            sd6.fill(0)
            sd7.fill(0)
            fuseKey.fill(0)
            extra02.fill(0)
            conflicting16.fill(0)
            overrideFuse16.fill(0)
        }
    }

    @Test
    fun portableKirkBundleRejectsIncompleteTextAtExact288And304ByteBinaryThresholds() {
        val k03 = synthBytes(195, 16)
        val sd2 = synthBytes(196, 16)

        fun padAsciiExact(prefix: String, exactBytes: Int): ByteArray {
            val raw = prefix.toByteArray(StandardCharsets.US_ASCII)
            check(raw.size <= exactBytes)
            return raw + ByteArray(exactBytes - raw.size) { ' '.code.toByte() }
        }

        try {
            val multiLinePrefix = "# Incomplete textual bundle\nkirk7_03 = ${toHex(k03)}\nhash198c = ${toHex(sd2)}\n"
            val singleLineKirkPrefix = "kirk7_03 ${toHex(k03)} "
            val singleLineHashPrefix = "HASH198C ${toHex(sd2)} "

            for (exactSize in listOf(288, 304)) {
                val utf8Multi = padAsciiExact(multiLinePrefix, exactSize)
                val utf8SingleKirk = padAsciiExact(singleLineKirkPrefix, exactSize)
                val utf8SingleHash = padAsciiExact(singleLineHashPrefix, exactSize)
                val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                    padAsciiExact(multiLinePrefix, exactSize - 3)

                val utf16CharCount = (exactSize - 2) / 2
                val utf16Text = multiLinePrefix.padEnd(utf16CharCount, ' ')
                val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                    utf16Text.toByteArray(StandardCharsets.UTF_16LE)
                val utf16Be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
                    utf16Text.toByteArray(StandardCharsets.UTF_16BE)

                for ((label, candidate) in listOf(
                    "utf8Multi" to utf8Multi,
                    "utf8SingleKirk" to utf8SingleKirk,
                    "utf8SingleHash" to utf8SingleHash,
                    "utf8Bom" to utf8Bom,
                    "utf16Le" to utf16Le,
                    "utf16Be" to utf16Be,
                )) {
                    assertEquals("Candidate $label must be exact $exactSize B", exactSize, candidate.size)
                    assertEquals(
                        "Incomplete text ($label, $exactSize B) must be rejected as INVALID_INPUT",
                        SaveErrorCode.INVALID_INPUT,
                        assertThrows(SaveKitException::class.java) {
                            PortableCryptoKeys.fromKirkBundle(candidate)
                        }.code,
                    )
                }
            }
        } finally {
            k03.fill(0)
            sd2.fill(0)
        }
    }

    @Test
    fun portableMode0RejectsRequireFuseKeyVerificationBeforeCreatingDestDirAndStillWorksWhenFalse() {
        val fuseKey16 = synthBytes(201, 16)
        val keysWithoutFuse = buildSyntheticPortableKeys(baseSeed = 91, kirk5FuseKey16 = null)
        val keysWithFuse = buildSyntheticPortableKeys(baseSeed = 91, kirk5FuseKey16 = fuseKey16)

        try {
            val plainDir = File(temp.newFolder(), "ULUS10666MODE0").apply { mkdirs() }
            File(plainDir, "PARAM.SFO").writeBytes(buildSyntheticPortableSfo("ULUS10666MODE0", titleCap = 68))
            val plainData = ByteArray(1_024) { ((it * 13 + 7) and 0xFF).toByte() }
            val icon0 = ByteArray(256) { ((it * 5 + 3) and 0xFF).toByte() }
            File(plainDir, "DATA.BIN").writeBytes(plainData)
            File(plainDir, "ICON0.PNG").writeBytes(icon0)

            val inspection = PsvVmpVmeAndPortableEngine.inspectPortableSave(plainDir)
            assertEquals(0, inspection.dataMode)

            // Mode 0 + requireFuseKeyVerification = true without kirk5 -> MISSING_KEY and destDir NOT created
            val destMissingKey = File(temp.newFolder(), "MODE0-REQ-NO-KIRK5")
            assertFalse(destMissingKey.exists())
            assertEquals(
                SaveErrorCode.MISSING_KEY,
                assertThrows(SaveKitException::class.java) {
                    PsvVmpVmeAndPortableEngine.decryptPortableData(
                        sourceDir = plainDir,
                        destDir = destMissingKey,
                        keys = keysWithoutFuse,
                        requireFuseKeyVerification = true,
                    )
                }.code,
            )
            assertFalse("destDir must not be created on MISSING_KEY", destMissingKey.exists())

            // Mode 0 + requireFuseKeyVerification = true with kirk5 -> INTEGRITY_FAILED and destDir NOT created
            val destIntegrityFailed = File(temp.newFolder(), "MODE0-REQ-WITH-KIRK5")
            assertFalse(destIntegrityFailed.exists())
            assertEquals(
                SaveErrorCode.INTEGRITY_FAILED,
                assertThrows(SaveKitException::class.java) {
                    PsvVmpVmeAndPortableEngine.decryptPortableData(
                        sourceDir = plainDir,
                        destDir = destIntegrityFailed,
                        keys = keysWithFuse,
                        requireFuseKeyVerification = true,
                    )
                }.code,
            )
            assertFalse("destDir must not be created on INTEGRITY_FAILED", destIntegrityFailed.exists())

            // Mode 0 + requireFuseKeyVerification = false continues working normally
            for ((label, activeKeys) in listOf("withoutFuse" to keysWithoutFuse, "withFuse" to keysWithFuse)) {
                val destAllowed = File(temp.newFolder(), "MODE0-ALLOWED-$label")
                PsvVmpVmeAndPortableEngine.decryptPortableData(
                    sourceDir = plainDir,
                    destDir = destAllowed,
                    keys = activeKeys,
                    requireFuseKeyVerification = false,
                )
                assertTrue(destAllowed.isDirectory)
                assertArrayEquals(plainData, File(destAllowed, "DATA.BIN").readBytes())
                assertArrayEquals(icon0, File(destAllowed, "ICON0.PNG").readBytes())
                assertEquals(0, PsvVmpVmeAndPortableEngine.inspectPortableSave(destAllowed).dataMode)
            }
        } finally {
            fuseKey16.fill(0)
            keysWithoutFuse.clear()
            keysWithFuse.clear()
        }
    }

    @Test
    fun portableKirkBundleRecognizesAccentedUtf8WithoutBomAtExact288And304Bytes() {
        val k03 = synthBytes(205, 16)
        val sd2 = synthBytes(206, 16)

        fun padUtf8Exact(prefix: String, exactBytes: Int): ByteArray {
            val raw = prefix.toByteArray(StandardCharsets.UTF_8)
            check(raw.size <= exactBytes) { "UTF-8 prefix (${raw.size} B) exceeds $exactBytes B" }
            return raw + ByteArray(exactBytes - raw.size) { ' '.code.toByte() }
        }

        try {
            val accentedMultiLine = "# configuração das chaves — síntese\nkirk7_03 = ${toHex(k03)}\nhash198c = ${toHex(sd2)}\n"
            val accentedSingleLineComment = "# configuração das chaves — síntese "
            val accentedKeywordOnly = "configuração das chaves — síntese kirk7_03 ${toHex(k03)} "

            for (exactSize in listOf(288, 304)) {
                for ((label, prefix) in listOf(
                    "accentedMultiLine" to accentedMultiLine,
                    "accentedSingleLineComment" to accentedSingleLineComment,
                    "accentedKeywordOnly" to accentedKeywordOnly,
                )) {
                    val candidate = padUtf8Exact(prefix, exactSize)
                    try {
                        assertEquals("Candidate $label must be exact $exactSize B", exactSize, candidate.size)
                        assertFalse(
                            "Candidate $label must not start with UTF-8 BOM",
                            candidate[0] == 0xEF.toByte() &&
                                candidate[1] == 0xBB.toByte() &&
                                candidate[2] == 0xBF.toByte(),
                        )
                        assertEquals(
                            "Accented UTF-8 without BOM ($label, $exactSize B) must be rejected as INVALID_INPUT",
                            SaveErrorCode.INVALID_INPUT,
                            assertThrows(SaveKitException::class.java) {
                                PortableCryptoKeys.fromKirkBundle(candidate)
                            }.code,
                        )
                    } finally {
                        candidate.fill(0)
                    }
                }
            }
        } finally {
            k03.fill(0)
            sd2.fill(0)
        }
    }

    @Test
    fun portableKirkBundleRejectsValidLinesFollowedByMalformedUtf8() {
        val kirkMap = buildSyntheticKirkMap(baseSeed = 210)
        val sd2 = synthBytes(230, 16)
        val sd3 = synthBytes(231, 16)
        val sd4 = synthBytes(232, 16)
        val sd5 = synthBytes(233, 16)
        val sd6 = synthBytes(234, 16)
        val sd7 = synthBytes(235, 16)
        var validCompleteBytes: ByteArray? = null

        try {
            val validCompleteText = buildString {
                appendLine("# configuração completa válida antes do comentário UTF-8 malformado")
                for (seed in PortableCryptoKeys.REQUIRED_KIRK7_SEEDS) {
                    appendLine("kirk7_%02x = %s".format(Locale.US, seed, toHex(kirkMap.getValue(seed))))
                }
                appendLine("sd_hash_key_2 = ${toHex(sd2)}")
                appendLine("sd_hash_key_3 = ${toHex(sd3)}")
                appendLine("sd_hash_key_4 = ${toHex(sd4)}")
                appendLine("sd_hash_key_5 = ${toHex(sd5)}")
                appendLine("sd_hash_key_6 = ${toHex(sd6)}")
                append("sd_hash_key_7 = ${toHex(sd7)}")
            }
            val completeBytes = validCompleteText.toByteArray(StandardCharsets.UTF_8)
            validCompleteBytes = completeBytes

            // Confirm the complete synthetic bundle parses cleanly before appending malformed UTF-8
            PortableCryptoKeys.fromKirkBundle(completeBytes).clear()

            val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
            val validCompleteWithBom = utf8Bom + completeBytes
            try {
                PortableCryptoKeys.fromKirkBundle(validCompleteWithBom).clear()
            } finally {
                validCompleteWithBom.fill(0)
            }

            val trailingCommentPrefix = "\n# ".toByteArray(StandardCharsets.UTF_8)
            val malformedCases = listOf(
                "invalidContinuation" to (
                    completeBytes + trailingCommentPrefix +
                        byteArrayOf(0xC3.toByte(), 0x28.toByte(), '\n'.code.toByte())
                    ),
                "truncatedSequenceAtEof" to (
                    completeBytes + trailingCommentPrefix +
                        byteArrayOf(0xE2.toByte(), 0x82.toByte())
                    ),
                "invalidLeadByte" to (
                    completeBytes + trailingCommentPrefix +
                        byteArrayOf(0xF5.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte())
                    ),
                "bomWithMalformedTail" to (
                    utf8Bom + completeBytes + trailingCommentPrefix +
                        byteArrayOf(0xC3.toByte(), 0x28.toByte())
                    ),
            )

            for ((label, payload) in malformedCases) {
                try {
                    assertEquals(
                        "Complete valid bundle followed by malformed UTF-8 comment ($label) must throw INVALID_INPUT",
                        SaveErrorCode.INVALID_INPUT,
                        assertThrows(SaveKitException::class.java) {
                            PortableCryptoKeys.fromKirkBundle(payload)
                        }.code,
                    )
                } finally {
                    payload.fill(0)
                }
            }
        } finally {
            validCompleteBytes?.fill(0)
            kirkMap.values.forEach { it.fill(0) }
            sd2.fill(0)
            sd3.fill(0)
            sd4.fill(0)
            sd5.fill(0)
            sd6.fill(0)
            sd7.fill(0)
        }
    }

    @Test
    fun portableKirkBundleRecognizesAllParserAliasesAndBareSeedsAtExact288And304Bytes() {
        val k03 = synthBytes(240, 16)
        val sd2 = synthBytes(241, 16)
        val fuseKey = synthBytes(242, 16)

        fun padAsciiExact(prefix: String, exactBytes: Int): ByteArray {
            val raw = prefix.toByteArray(StandardCharsets.US_ASCII)
            return try {
                check(raw.size <= exactBytes) { "ASCII prefix (${raw.size} B) exceeds $exactBytes B" }
                val out = ByteArray(exactBytes) { ' '.code.toByte() }
                raw.copyInto(out)
                out
            } finally {
                raw.fill(0)
            }
        }

        try {
            val k03Hex = toHex(k03)
            val sd2Hex = toHex(sd2)
            val fuseHex = toHex(fuseKey)

            for (exactSize in listOf(288, 304)) {
                for ((sepLabel, sep) in listOf("space" to " ", "tab" to "\t")) {
                    val prefixes = listOf(
                        "sdhashkey2" to "sdhashkey2$sep$sd2Hex",
                        "sdhashkey_2" to "sdhashkey_2$sep$sd2Hex",
                        "SDHASHKEY_2" to "SDHASHKEY_2$sep$sd2Hex",
                        "fuse_key" to "fuse_key$sep$fuseHex",
                        "FUSE_KEY" to "FUSE_KEY$sep$fuseHex",
                        "bareSeed" to "03$sep$k03Hex",
                        "bareSeed0x" to "0x03$sep$k03Hex",
                        "bareSeedLeadingWs0X" to "  0X03$sep$k03Hex",
                        "colonDelimiter" to "custom_alias:$sep$k03Hex",
                    )
                    for ((label, prefix) in prefixes) {
                        val candidate = padAsciiExact(prefix, exactSize)
                        try {
                            assertEquals(
                                "Candidate $label ($sepLabel) must be exact $exactSize B",
                                exactSize,
                                candidate.size,
                            )
                            assertFalse(
                                "Candidate $label ($sepLabel) must not contain line breaks",
                                candidate.any { it == '\n'.code.toByte() || it == '\r'.code.toByte() },
                            )
                            assertFalse(
                                "Candidate $label ($sepLabel) must not start with UTF-8 BOM",
                                candidate[0] == 0xEF.toByte() &&
                                    candidate[1] == 0xBB.toByte() &&
                                    candidate[2] == 0xBF.toByte(),
                            )
                            assertEquals(
                                "Single-line parser alias/bare seed ($label, $sepLabel, $exactSize B) must be rejected as INVALID_INPUT",
                                SaveErrorCode.INVALID_INPUT,
                                assertThrows(SaveKitException::class.java) {
                                    PortableCryptoKeys.fromKirkBundle(candidate)
                                }.code,
                            )
                        } finally {
                            candidate.fill(0)
                        }
                    }
                }

                val singleLineEdgeCases = listOf(
                    "bareSeedSeparated0x" to "03 0x $k03Hex",
                    "bareSeedTabSeparated0X" to "0x03\t0X\t$k03Hex",
                    "bareSeedBraceSeparated0x" to "03 { 0x ${k03Hex.take(2)}, 0x ${k03Hex.drop(2).take(2)} }",
                    "bareSeedLeadingDash" to "03 -$k03Hex",
                    "bareSeedSeparated0xDash" to "03 0x - $k03Hex",
                    "slashSlashSingleLineComment" to "// single-line comment without newline ",
                )
                for ((label, prefix) in singleLineEdgeCases) {
                    val candidate = padAsciiExact(prefix, exactSize)
                    try {
                        assertEquals("Candidate $label must be exact $exactSize B", exactSize, candidate.size)
                        assertFalse(
                            "Candidate $label must not contain line breaks",
                            candidate.any { it == '\n'.code.toByte() || it == '\r'.code.toByte() },
                        )
                        assertFalse(
                            "Candidate $label must not start with UTF-8 BOM",
                            candidate[0] == 0xEF.toByte() &&
                                candidate[1] == 0xBB.toByte() &&
                                candidate[2] == 0xBF.toByte(),
                        )
                        assertEquals(
                            "Single-line edge case ($label, $exactSize B) must be rejected as INVALID_INPUT",
                            SaveErrorCode.INVALID_INPUT,
                            assertThrows(SaveKitException::class.java) {
                                PortableCryptoKeys.fromKirkBundle(candidate)
                            }.code,
                        )
                    } finally {
                        candidate.fill(0)
                    }
                }
            }

            // Sanity check: valid raw 288 B and 304 B binary bundles with non-ASCII/control bytes still parse cleanly
            // even when starting with "//" (must not be misclassified as structured text).
            val rawBinaryKirkMap = buildSyntheticKirkMap(baseSeed = 245).toMutableMap()
            val slashPrefixedKey03 = ByteArray(16) { idx ->
                when (idx) {
                    0, 1 -> '/'.code.toByte()
                    2 -> 0x01.toByte()
                    3 -> 0x7F.toByte()
                    4 -> 0x80.toByte()
                    5 -> 0xFF.toByte()
                    else -> ((idx * 19 + 0xA5) and 0xFF).toByte()
                }
            }
            rawBinaryKirkMap[0x03]?.fill(0)
            rawBinaryKirkMap[0x03] = slashPrefixedKey03
            val rawSd2 = synthBytes(260, 16)
            val rawSd3 = synthBytes(261, 16)
            val rawSd4 = synthBytes(262, 16)
            val rawSd5 = synthBytes(263, 16)
            val rawSd6 = synthBytes(264, 16)
            val rawSd7 = synthBytes(265, 16)
            val rawFuse = synthBytes(266, 16)
            val rawRef = PortableCryptoKeys(rawBinaryKirkMap, rawSd2, rawSd3, rawSd4, rawSd5, rawSd6, rawSd7, rawFuse)
            val compact296 = rawRef.toCompactBinaryBundle(includeKirk5 = false)
            val compact312 = rawRef.toCompactBinaryBundle(includeKirk5 = true)
            val raw288 = compact296.copyOfRange(8, compact296.size)
            val raw304 = compact312.copyOfRange(8, compact312.size)
            var parsedRaw288: PortableCryptoKeys? = null
            var parsedRaw304: PortableCryptoKeys? = null
            try {
                assertEquals(288, raw288.size)
                assertEquals(304, raw304.size)

                parsedRaw288 = PortableCryptoKeys.fromKirkBundle(raw288)
                assertFalse(parsedRaw288.hasKirk5FuseKey)
                val parsed288Key03 = parsedRaw288.kirk7Key(0x03)
                val parsed288Sd7 = parsedRaw288.sdHashKey7_16
                try {
                    assertArrayEquals(slashPrefixedKey03, parsed288Key03)
                    assertArrayEquals(rawSd7, parsed288Sd7)
                } finally {
                    parsed288Key03.fill(0)
                    parsed288Sd7.fill(0)
                }

                parsedRaw304 = PortableCryptoKeys.fromKirkBundle(raw304)
                assertTrue(parsedRaw304.hasKirk5FuseKey)
                val parsed304Key03 = parsedRaw304.kirk7Key(0x03)
                val parsed304Fuse = parsedRaw304.kirk5FuseKey16
                try {
                    assertArrayEquals(slashPrefixedKey03, parsed304Key03)
                    assertArrayEquals(rawFuse, parsed304Fuse)
                } finally {
                    parsed304Key03.fill(0)
                    parsed304Fuse?.fill(0)
                }
            } finally {
                parsedRaw288?.clear()
                parsedRaw304?.clear()
                rawRef.clear()
                compact296.fill(0)
                compact312.fill(0)
                raw288.fill(0)
                raw304.fill(0)
                rawBinaryKirkMap.values.forEach { it.fill(0) }
                rawSd2.fill(0)
                rawSd3.fill(0)
                rawSd4.fill(0)
                rawSd5.fill(0)
                rawSd6.fill(0)
                rawSd7.fill(0)
                rawFuse.fill(0)
            }
        } finally {
            k03.fill(0)
            sd2.fill(0)
            fuseKey.fill(0)
        }
    }

    @Test
    fun portableKirkBundleRejectsSingleLineSectionHeadersAndWhitespaceAtExact288And304Bytes() {
        fun padAsciiExact(prefix: String, exactBytes: Int, padPattern: ByteArray): ByteArray {
            val raw = prefix.toByteArray(StandardCharsets.US_ASCII)
            return try {
                check(raw.size <= exactBytes) { "ASCII prefix (${raw.size} B) exceeds $exactBytes B" }
                val out = ByteArray(exactBytes) { idx -> padPattern[idx % padPattern.size] }
                raw.copyInto(out)
                out
            } finally {
                raw.fill(0)
            }
        }

        val spacePad = byteArrayOf(' '.code.toByte())
        val tabAndSpacePad = byteArrayOf(' '.code.toByte(), '\t'.code.toByte())

        for (exactSize in listOf(288, 304)) {
            val cases = listOf(
                "singleLineSectionKeys" to padAsciiExact("[keys]", exactSize, spacePad),
                "tabbedSectionHeader" to padAsciiExact("\t [section] \t", exactSize, tabAndSpacePad),
                "allSpaces" to ByteArray(exactSize) { ' '.code.toByte() },
            )
            for ((label, candidate) in cases) {
                try {
                    assertEquals("Candidate $label must be exact $exactSize B", exactSize, candidate.size)
                    assertFalse(
                        "Candidate $label must not contain line breaks",
                        candidate.any { it == '\n'.code.toByte() || it == '\r'.code.toByte() },
                    )
                    assertFalse(
                        "Candidate $label must not start with UTF-8 BOM",
                        candidate[0] == 0xEF.toByte() &&
                            candidate[1] == 0xBB.toByte() &&
                            candidate[2] == 0xBF.toByte(),
                    )
                    assertEquals(
                        "Single-line section/whitespace ($label, $exactSize B) must be rejected as INVALID_INPUT",
                        SaveErrorCode.INVALID_INPUT,
                        assertThrows(SaveKitException::class.java) {
                            PortableCryptoKeys.fromKirkBundle(candidate)
                        }.code,
                    )
                } finally {
                    candidate.fill(0)
                }
            }
        }

        // Sanity check: valid raw 288 B and 304 B binary bundles starting with '[' plus non-UTF-8/control bytes
        // still parse cleanly as raw binary slots.
        val rawBinaryKirkMap = buildSyntheticKirkMap(baseSeed = 270).toMutableMap()
        val bracketPrefixedKey03 = ByteArray(16) { idx ->
            when (idx) {
                0 -> '['.code.toByte()
                1 -> 0x01.toByte()
                2 -> 0x7F.toByte()
                3 -> 0x80.toByte()
                4 -> 0xFF.toByte()
                else -> ((idx * 23 + 0x91) and 0xFF).toByte()
            }
        }
        rawBinaryKirkMap[0x03]?.fill(0)
        rawBinaryKirkMap[0x03] = bracketPrefixedKey03
        val rawSd2 = synthBytes(285, 16)
        val rawSd3 = synthBytes(286, 16)
        val rawSd4 = synthBytes(287, 16)
        val rawSd5 = synthBytes(288, 16)
        val rawSd6 = synthBytes(289, 16)
        val rawSd7 = synthBytes(290, 16)
        val rawFuse = synthBytes(291, 16)
        val rawRef = PortableCryptoKeys(rawBinaryKirkMap, rawSd2, rawSd3, rawSd4, rawSd5, rawSd6, rawSd7, rawFuse)
        val compact296 = rawRef.toCompactBinaryBundle(includeKirk5 = false)
        val compact312 = rawRef.toCompactBinaryBundle(includeKirk5 = true)
        val raw288 = compact296.copyOfRange(8, compact296.size)
        val raw304 = compact312.copyOfRange(8, compact312.size)
        var parsedRaw288: PortableCryptoKeys? = null
        var parsedRaw304: PortableCryptoKeys? = null
        try {
            assertEquals(288, raw288.size)
            assertEquals(304, raw304.size)
            assertEquals('['.code.toByte(), raw288[0])
            assertEquals('['.code.toByte(), raw304[0])

            parsedRaw288 = PortableCryptoKeys.fromKirkBundle(raw288)
            assertFalse(parsedRaw288.hasKirk5FuseKey)
            val parsed288Key03 = parsedRaw288.kirk7Key(0x03)
            val parsed288Sd7 = parsedRaw288.sdHashKey7_16
            try {
                assertArrayEquals(bracketPrefixedKey03, parsed288Key03)
                assertArrayEquals(rawSd7, parsed288Sd7)
            } finally {
                parsed288Key03.fill(0)
                parsed288Sd7.fill(0)
            }

            parsedRaw304 = PortableCryptoKeys.fromKirkBundle(raw304)
            assertTrue(parsedRaw304.hasKirk5FuseKey)
            val parsed304Key03 = parsedRaw304.kirk7Key(0x03)
            val parsed304Fuse = parsedRaw304.kirk5FuseKey16
            try {
                assertArrayEquals(bracketPrefixedKey03, parsed304Key03)
                assertArrayEquals(rawFuse, parsed304Fuse)
            } finally {
                parsed304Key03.fill(0)
                parsed304Fuse?.fill(0)
            }
        } finally {
            parsedRaw288?.clear()
            parsedRaw304?.clear()
            rawRef.clear()
            compact296.fill(0)
            compact312.fill(0)
            raw288.fill(0)
            raw304.fill(0)
            rawBinaryKirkMap.values.forEach { it.fill(0) }
            rawSd2.fill(0)
            rawSd3.fill(0)
            rawSd4.fill(0)
            rawSd5.fill(0)
            rawSd6.fill(0)
            rawSd7.fill(0)
            rawFuse.fill(0)
        }
    }

    @Test
    fun portableKirkBundleAppliesAsciiOnlyCaseFoldingToKeyNames() {
        val kirkMap = buildSyntheticKirkMap(baseSeed = 300)
        val sd2 = synthBytes(320, 16)
        val sd3 = synthBytes(321, 16)
        val sd4 = synthBytes(322, 16)
        val sd5 = synthBytes(323, 16)
        val sd6 = synthBytes(324, 16)
        val sd7 = synthBytes(325, 16)

        fun buildCompleteBundleBytes(sd3Label: String): ByteArray {
            val text = buildString {
                for (seed in PortableCryptoKeys.REQUIRED_KIRK7_SEEDS) {
                    appendLine("kirk7_%02x = %s".format(Locale.US, seed, toHex(kirkMap.getValue(seed))))
                }
                appendLine("sd_hash_key_2 = ${toHex(sd2)}")
                appendLine("$sd3Label = ${toHex(sd3)}")
                appendLine("sd_hash_key_4 = ${toHex(sd4)}")
                appendLine("sd_hash_key_5 = ${toHex(sd5)}")
                appendLine("sd_hash_key_6 = ${toHex(sd6)}")
                append("sd_hash_key_7 = ${toHex(sd7)}")
            }
            return text.toByteArray(StandardCharsets.UTF_8)
        }

        val asciiBundleBytes = buildCompleteBundleBytes("KEY199C")
        val kelvinLookalikeBundleBytes = buildCompleteBundleBytes("\u212AEY199C")
        var parsedAscii: PortableCryptoKeys? = null
        try {
            parsedAscii = PortableCryptoKeys.fromKirkBundle(asciiBundleBytes)
            val parsedSd3 = parsedAscii.sdHashKey3_16
            try {
                assertArrayEquals(sd3, parsedSd3)
            } finally {
                parsedSd3.fill(0)
            }

            assertEquals(
                "Unicode Kelvin-sign lookalike \\u212AEY199C must not fold to ASCII key199c",
                SaveErrorCode.INVALID_INPUT,
                assertThrows(SaveKitException::class.java) {
                    PortableCryptoKeys.fromKirkBundle(kelvinLookalikeBundleBytes)
                }.code,
            )
        } finally {
            parsedAscii?.clear()
            asciiBundleBytes.fill(0)
            kelvinLookalikeBundleBytes.fill(0)
            kirkMap.values.forEach { it.fill(0) }
            sd2.fill(0)
            sd3.fill(0)
            sd4.fill(0)
            sd5.fill(0)
            sd6.fill(0)
            sd7.fill(0)
        }
    }

    @Test
    fun portableKirkBundleRejectsBarePrefixAndVerticalTabPayloadsAtExact288And304Bytes() {
        fun padUtf8SpacesExact(prefix: String, exactBytes: Int): ByteArray {
            val raw = prefix.toByteArray(StandardCharsets.UTF_8)
            return try {
                check(raw.size <= exactBytes) { "UTF-8 prefix (${raw.size} B) exceeds $exactBytes B" }
                val out = ByteArray(exactBytes) { ' '.code.toByte() }
                raw.copyInto(out)
                out
            } finally {
                raw.fill(0)
            }
        }

        for (exactSize in listOf(288, 304)) {
            val builders: List<Pair<String, () -> ByteArray>> = listOf(
                "bareHexPrefix03_0x" to { padUtf8SpacesExact("03 0x", exactSize) },
                "allVerticalTabs" to { "\u000B".repeat(exactSize).toByteArray(StandardCharsets.UTF_8) },
                "verticalTabWrappedSection" to { padUtf8SpacesExact("\u000B[keys]\u000B", exactSize) },
            )
            for ((label, buildCandidate) in builders) {
                val candidate = buildCandidate()
                try {
                    assertEquals("Candidate $label must be exact $exactSize B", exactSize, candidate.size)
                    assertEquals(
                        "Control-free UTF-8 payload ($label, $exactSize B) must be rejected as INVALID_INPUT",
                        SaveErrorCode.INVALID_INPUT,
                        assertThrows(SaveKitException::class.java) {
                            PortableCryptoKeys.fromKirkBundle(candidate)
                        }.code,
                    )
                } finally {
                    candidate.fill(0)
                }
            }
        }
    }
}
