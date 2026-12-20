package dev.celldroid.save

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.BIG_ENDIAN
import java.nio.ByteOrder.LITTLE_ENDIAN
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

class SavePfdEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private data class SyntheticSfoEntry(
        val key: String,
        val format: Int,
        val length: Int,
        val capacity: Int,
        val value: ByteArray,
    )

    private fun buildSyntheticConsoleSfo(
        dirName: String = "BLES00123-SAVE01",
        title: String = "Adventure Save",
        copyProtected: Boolean = true,
        parentalLevel: Int = 5,
        userId: Int = 1,
        accountIdAscii: String? = "0123456789abcdef",
        psid16: ByteArray? = ByteArray(16) { (0x21 + it).toByte() },
    ): ByteArray {
        val params = ByteArray(1024) { idx -> if (idx < 16) (idx + 1).toByte() else 0 }
        val pb = ByteBuffer.wrap(params).order(LITTLE_ENDIAN)
        pb.putInt(0x18, userId)
        psid16?.copyInto(params, 0x1C)
        pb.putInt(0x2C, userId)
        accountIdAscii?.toByteArray(Charsets.US_ASCII)?.copyInto(params, 0x30)

        val accountTop = ByteArray(16)
        accountIdAscii?.toByteArray(Charsets.US_ASCII)?.copyInto(accountTop, 0)

        fun utf8Entry(key: String, text: String, cap: Int): SyntheticSfoEntry {
            val raw = ByteArray(cap)
            val enc = text.toByteArray(Charsets.UTF_8)
            enc.copyInto(raw, 0)
            return SyntheticSfoEntry(key, 0x0204, enc.size + 1, cap, raw)
        }

        fun intEntry(key: String, v: Int): SyntheticSfoEntry {
            val raw = ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(v).array()
            return SyntheticSfoEntry(key, 0x0404, 4, 4, raw)
        }

        val entries = listOf(
            SyntheticSfoEntry("ACCOUNT_ID", 0x0004, 16, 16, accountTop),
            intEntry("ATTRIBUTE", if (copyProtected) 1 else 0),
            utf8Entry("CATEGORY", "SD", 4),
            utf8Entry("DETAIL", "Slot 1 progress", 64),
            SyntheticSfoEntry("PARAMS", 0x0004, 1024, 1024, params),
            intEntry("PARENTAL_LEVEL", parentalLevel),
            utf8Entry("SAVEDATA_DIRECTORY", dirName, 64),
            utf8Entry("SUB_TITLE", "Chapter 4", 64),
            utf8Entry("TITLE", title, 64),
        )

        val keyTableOut = ByteArrayOutputStream()
        val keyOffsets = IntArray(entries.size)
        entries.forEachIndexed { idx, e ->
            keyOffsets[idx] = keyTableOut.size()
            keyTableOut.write((e.key + "\u0000").toByteArray(Charsets.US_ASCII))
        }
        // Pad key table with non-zero sentinel bytes after NULs to verify byte-identical round-trip
        while (keyTableOut.size() % 4 != 0) keyTableOut.write(0x7E)
        val keyTableBytes = keyTableOut.toByteArray()

        val headerAndIndexLen = 20 + entries.size * 16
        val keysOffset = headerAndIndexLen
        val dataOffset = keysOffset + keyTableBytes.size
        val totalDataBytes = entries.sumOf { it.capacity }
        val out = ByteArray(dataOffset + totalDataBytes + 8)
        // Trailing opaque tail bytes to verify strict round-trip preservation
        for (t in (dataOffset + totalDataBytes) until out.size) out[t] = 0x55
        val b = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        b.putInt(0, 0x46535000)
        b.putInt(4, 0x00000101)
        b.putInt(8, keysOffset)
        b.putInt(12, dataOffset)
        b.putInt(16, entries.size)

        keyTableBytes.copyInto(out, keysOffset)
        var curDataRel = 0
        entries.forEachIndexed { idx, e ->
            val idxPos = 20 + idx * 16
            b.putShort(idxPos, keyOffsets[idx].toShort())
            b.putShort(idxPos + 2, e.format.toShort())
            b.putInt(idxPos + 4, e.length)
            b.putInt(idxPos + 8, e.capacity)
            b.putInt(idxPos + 12, curDataRel)
            e.value.copyInto(out, dataOffset + curDataRel)
            curDataRel += e.capacity
        }
        return out
    }

    private fun syntheticKeys(
        secureIds: Map<String, ByteArray> = emptyMap(),
    ): PfdKeyMaterial = PfdKeyMaterial(
        sysconManagerKey16 = ByteArray(16) { (0x11 + it * 3).toByte() },
        keygenKey20 = ByteArray(20) { (0x22 + it * 5).toByte() },
        sfoHashKey20 = ByteArray(20) { (0x33 + it * 7).toByte() },
        discHashKey20 = ByteArray(20) { (0x44 + it * 9).toByte() },
        consoleId16 = ByteArray(16) { (0x55 + it * 11).toByte() },
        authId8 = ByteArray(8) { (0x66 + it * 13).toByte() },
        entryPaddingConstants4 = ByteArray(4) { (0x0B + it * 2).toByte() },
        secureFileIdsByPrefix = secureIds,
    )

    @Test
    fun sfoRoundTripOwnerProfileRedactionAndDetector() {
        val original = buildSyntheticConsoleSfo()
        val doc = SaveSfoDocument.parse(original)
        // Byte-for-byte identical when untouched
        assertArrayEquals(original, doc.toBytes())
        assertTrue(doc.listKeys().containsAll(listOf("ACCOUNT_ID", "PARAMS", "SAVEDATA_DIRECTORY", "PARENTAL_LEVEL")))
        assertEquals(0x0004, doc.formatOf("PARAMS"))
        assertEquals(0x0204, doc.formatOf("TITLE"))

        val extracted = doc.extractOwnerProfile("p-orig", "Original")
        assertNotNull(extracted)
        assertEquals(1u, extracted!!.userId)
        assertEquals("0123456789abcdef", extracted.accountIdAsciiHex)
        assertFalse(extracted.toString().contains("0123456789abcdef", ignoreCase = true))
        assertFalse(extracted.toString().contains("p-orig"))
        assertFalse(extracted.toString().contains("Original"))
        assertFalse(extracted.toString().contains("userId=1"))
        assertTrue(extracted.toString().contains("[REDACTED]"))
        extracted.clear()
        assertNull(extracted.psid)

        val newPsid = ByteArray(16) { (0x90 + it).toByte() }
        val newIdps = ByteArray(16) { (0xA0 + it).toByte() }
        val targetProfile = SaveOwnerProfile(
            id = "p-new",
            label = "Player 2",
            userId = 7u,
            accountIdAsciiHex = "fedcba9876543210",
            psid = newPsid,
            idps = newIdps,
        )
        assertFalse(targetProfile.toString().contains("fedcba98", ignoreCase = true))
        assertFalse(targetProfile.toString().contains("p-new"))
        assertFalse(targetProfile.toString().contains("Player 2"))
        assertFalse(targetProfile.toString().contains("userId=7"))

        doc.applyOwnerProfile(targetProfile)
        doc.setParentalLevel(3u)
        doc.setCopyProtected(false)
        doc.setSavedataDirectory("BLUS30123-SAVE01")

        val reparsed = SaveSfoDocument.parse(doc.toBytes())
        assertEquals(7u, reparsed.paramsUserId1)
        assertEquals(7u, reparsed.paramsUserId2)
        assertArrayEquals(newPsid, reparsed.paramsPsid)
        assertEquals("fedcba9876543210", reparsed.paramsAccountIdAsciiHex)
        assertEquals("fedcba9876543210", reparsed.accountIdAsciiHex)
        assertEquals(3u, reparsed.parentalLevel)
        assertFalse(reparsed.isCopyProtected)
        assertEquals("BLUS30123-SAVE01", reparsed.savedataDirectory)

        reparsed.redactForAnonymousExport()
        val anon = SaveSfoDocument.parse(reparsed.toBytes())
        assertNull(anon.accountIdAsciiHex)
        assertEquals(0u, anon.paramsUserId1)
        assertEquals(0u, anon.paramsUserId2)
        assertTrue(anon.paramsPsid!!.all { it == 0.toByte() })
        assertNull(anon.extractOwnerProfile("anon", "Anon"))

        targetProfile.clear()
        assertNull(targetProfile.psid)
        assertNull(targetProfile.idps)

        // Verify .savepatch detection in SaveDirectoryDetector
        val patchFile = temp.newFile("sample.savepatch")
        patchFile.writeText("; Save patch header\n:SAVEDATA.DAT\n[Max Coins]\n10000000 0000270F\n")
        assertEquals(SaveFormatKind.PATCH_FILE, SaveDirectoryDetector.detectFile(patchFile))
    }

    @Test
    fun pfdV3AndV4EncryptInspectVerifyBucketPaddingSkipAndStreamingDecrypt() {
        val sfid = ByteArray(16) { (0x70 + it).toByte() }
        val keys = syntheticKeys(mapOf("BLES00123" to sfid))
        assertFalse(keys.toString().contains("707172", ignoreCase = true))

        for (version in listOf(3, 4)) {
            val plainDir = File(temp.newFolder(), "BLES00123-SAVE0$version").apply { mkdirs() }
            File(plainDir, "PARAM.SFO").writeBytes(buildSyntheticConsoleSfo(dirName = plainDir.name))
            val iconBytes = ByteArray(512) { (it * 7).toByte() }
            File(plainDir, "ICON0.PNG").writeBytes(iconBytes)
            // Unaligned >64 KiB payload to exercise multi-chunk streaming + 16-byte disk padding
            val largePayload = ByteArray(140_013) { ((it * 31 + version) and 0xFF).toByte() }
            File(plainDir, "SAVEDATA.DAT").writeBytes(largePayload)

            val signedDir = File(temp.newFolder(), plainDir.name)
            SavePfdEngine.encryptAndUpdatePfd(
                sourceDir = plainDir,
                destDir = signedDir,
                keys = keys,
                protectedFileNames = setOf("SAVEDATA.DAT"),
                version = version,
            )

            assertEquals(SaveFormatKind.CONSOLE_FOLDER, SaveDirectoryDetector.detect(signedDir))
            val pfdFile = File(signedDir, "PARAM.PFD")
            val pfdBytes = pfdFile.readBytes()
            assertEquals(32_768, pfdBytes.size)

            val inspection = SavePfdEngine.inspect(pfdBytes)
            assertEquals(version, inspection.version)
            assertEquals(57, inspection.capacity)
            assertEquals(114, inspection.numReserved)
            assertEquals(114, inspection.entries.size)
            assertEquals(2, inspection.numUsed)
            assertTrue(File(signedDir, "ICON0.PNG").isFile)
            assertTrue(inspection.activeEntries.none { it.fileName == "ICON0.PNG" })
            val protectedEntry = inspection.activeEntries.single { it.fileName == "SAVEDATA.DAT" }
            assertTrue(protectedEntry.isProtected)
            assertEquals(140_013L, protectedEntry.fileSize)
            assertEquals(140_016L, File(signedDir, "SAVEDATA.DAT").length())

            val report = SavePfdEngine.verifyDirectory(signedDir, keys)
            assertTrue(report.isValid)
            assertTrue(report.topHashValid)
            assertTrue(report.bottomHashValid)
            assertTrue(report.invalidBuckets.isEmpty())
            assertFalse(report.suspectedUnlockSavedataMutation)

            // Mutating __padding_0 (7 B at +0x49..0x4F of entry) must NOT break bucket HMAC!
            val paddedPfd = pfdBytes.copyOf()
            val entryTableOff = 0x60 + 24 + inspection.capacity * 8
            val slotPos = entryTableOff + protectedEntry.slotIndex * 272
            for (p in 0 until 7) paddedPfd[slotPos + 0x49 + p] = (0xA5 + p).toByte()
            pfdFile.writeBytes(paddedPfd)
            assertTrue(SavePfdEngine.verifyDirectory(signedDir, keys).isValid)
            pfdFile.writeBytes(pfdBytes)

            // Decrypt into a fresh folder and verify exact unpadded 140,013-byte payload
            val decryptedDir = File(temp.newFolder(), "${plainDir.name}-DEC")
            SavePfdEngine.decryptProtectedFiles(signedDir, decryptedDir, keys)
            assertArrayEquals(largePayload, File(decryptedDir, "SAVEDATA.DAT").readBytes())
            assertArrayEquals(iconBytes, File(decryptedDir, "ICON0.PNG").readBytes())
        }

        keys.clear()
        assertTrue(keys.sysconManagerKey16.all { it == 0.toByte() })
    }

    @Test
    fun detectsUnlockMutationResignsReRegionsAndFindsSecureFileIdInElf() {
        val sfidEu = ByteArray(16) { (0x31 + it * 3).toByte() }
        val sfidUs = ByteArray(16) { (0x81 + it * 5).toByte() }
        val keys = syntheticKeys(
            mapOf(
                "BLES00500" to sfidEu,
                "BLUS30500" to sfidUs,
            ),
        )

        val srcPlain = File(temp.newFolder(), "BLES00500-SLOT1").apply { mkdirs() }
        File(srcPlain, "PARAM.SFO").writeBytes(buildSyntheticConsoleSfo(dirName = "BLES00500-SLOT1", copyProtected = true))
        val gameData = ByteArray(1099) { (it xor 0x5C).toByte() }
        File(srcPlain, "USR-DATA").writeBytes(gameData)

        val signedEu = File(temp.newFolder(), "BLES00500-SLOT1")
        SavePfdEngine.rebuildPfd(
            sourceDir = srcPlain,
            destDir = signedEu,
            keys = keys,
            protectedFileNames = setOf("USR-DATA"),
            version = 4,
        )
        assertTrue(SavePfdEngine.verifyDirectory(signedEu, keys).isValid)

        // Unlock copy protection into new directory without mutating signedEu
        val unlockedDir = File(temp.newFolder(), "BLES00500-UNLOCKED")
        SavePfdEngine.unlockCopyProtection(signedEu, unlockedDir, keys)
        assertTrue(SaveSfoDocument.parse(File(signedEu, "PARAM.SFO").readBytes()).isCopyProtected)
        assertFalse(SaveSfoDocument.parse(File(unlockedDir, "PARAM.SFO").readBytes()).isCopyProtected)
        assertTrue(SavePfdEngine.verifyDirectory(unlockedDir, keys).isValid)

        // Resign to another owner profile + custom IDPS
        val newOwnerIdps = ByteArray(16) { (0xC0 + it).toByte() }
        val profile = SaveOwnerProfile(
            id = "u2",
            label = "Target Owner",
            userId = 42u,
            accountIdAsciiHex = "1122334455667788",
            psid = ByteArray(16) { (0xD0 + it).toByte() },
            idps = newOwnerIdps,
        )
        val resignedDir = File(temp.newFolder(), "BLES00500-RESIGNED")
        SavePfdEngine.resignSave(signedEu, resignedDir, profile, keys, unlockCopyProtection = true)
        val verifyKeysWithNewIdps = PfdKeyMaterial(
            sysconManagerKey16 = keys.sysconManagerKey16,
            keygenKey20 = keys.keygenKey20,
            sfoHashKey20 = keys.sfoHashKey20,
            discHashKey20 = keys.discHashKey20,
            consoleId16 = newOwnerIdps,
            authId8 = keys.authId8,
            entryPaddingConstants4 = keys.entryPaddingConstants4,
            secureFileIdsByPrefix = keys.secureFileIdsByPrefix,
        )
        assertTrue(SavePfdEngine.verifyDirectory(resignedDir, verifyKeysWithNewIdps).isValid)

        // Re-region BLES00500 -> BLUS30500 with key transcoding (sfidEu -> sfidUs)
        val reRegionDir = File(temp.newFolder(), "BLUS30500-SLOT1")
        SavePfdEngine.reRegionSave(
            sourceDir = signedEu,
            destDir = reRegionDir,
            newSavedataDirectory = "BLUS30500-SLOT1",
            keys = keys,
            newTitle = "US Edition Save",
        )
        assertTrue(SavePfdEngine.verifyDirectory(reRegionDir, keys).isValid)
        val decUsDir = File(temp.newFolder(), "BLUS30500-DEC")
        SavePfdEngine.decryptProtectedFiles(reRegionDir, decUsDir, keys)
        assertArrayEquals(gameData, File(decUsDir, "USR-DATA").readBytes())
        assertEquals("BLUS30500-SLOT1", SaveSfoDocument.parse(File(decUsDir, "PARAM.SFO").readBytes()).savedataDirectory)

        // ELF brute-force discovery of secure_file_id at unaligned offset
        val fakeElf = temp.newFile("EBOOT.ELF")
        val elfData = ByteArray(12_345) { ((it * 19 + 7) and 0xFF).toByte() }
        ByteBuffer.wrap(elfData).order(BIG_ENDIAN).putInt(0, 0x7F454C46)
        sfidEu.copyInto(elfData, 7773) // intentionally unaligned offset
        fakeElf.writeBytes(elfData)
        val recoveredSfid = SavePfdEngine.findSecureFileIdInElf(
            elfFile = fakeElf,
            pfdBytes = File(signedEu, "PARAM.PFD").readBytes(),
            encryptedFile = File(signedEu, "USR-DATA"),
            keys = keys,
        )
        assertArrayEquals(sfidEu, recoveredSfid)

        // Simulate external unlock-savedata mutation (zeroed ACCOUNT_ID, ATTRIBUTE, PARAMS without PFD update)
        val mutatedSfo = SaveSfoDocument.parse(File(signedEu, "PARAM.SFO").readBytes())
        mutatedSfo.setCopyProtected(false)
        mutatedSfo.redactForAnonymousExport()
        File(signedEu, "PARAM.SFO").writeBytes(mutatedSfo.toBytes())
        val mutatedReport = SavePfdEngine.verifyDirectory(signedEu, keys)
        assertFalse(mutatedReport.isValid)
        assertTrue(mutatedReport.suspectedUnlockSavedataMutation)

        profile.clear()
        keys.clear()
        verifyKeysWithNewIdps.clear()
    }

    @Test
    fun parseGamesConfLongestPrefixFirstWildcardAndZeroValueLeakOnErrors() {
        val kFirstWildcard = ByteArray(16) { (0x10 + it).toByte() }
        val kSecondWildcard = ByteArray(16) { (0x20 + it).toByte() }
        val kExtendedPrefix = ByteArray(16) { (0x30 + it).toByte() }
        val kSpecificFile = ByteArray(16) { (0x40 + it).toByte() }
        fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }

        val conf = buildString {
            appendLine("; Synthetic local config")
            appendLine("[BLES00900/BLUS30900]")
            append("secure_file_id").append(":* = ").appendLine(hex(kFirstWildcard))
            append("secure_file_id").append(":* = ").appendLine(hex(kSecondWildcard))
            append("secure_file_id").append(":SPECIAL.BIN = ").appendLine(hex(kSpecificFile))
            appendLine("[BLES00900-EXT/TESTSAVE0001/A_-1/${"A".repeat(32)}]")
            append("secure_file_id").append(" = ").appendLine(hex(kExtendedPrefix))
        }

        val parsed = SavePfdEngine.parseGamesConf(conf)
        val km = syntheticKeys(parsed)
        try {
            // First wildcard in file order wins for BLES00900
            assertArrayEquals(kFirstWildcard, km.resolveSecureFileId("BLES00900-SLOT1", "SAVEDATA.DAT"))
            assertArrayEquals(kFirstWildcard, km.resolveSecureFileId("BLUS30900-SLOT1", "SAVEDATA.DAT"))
            // Specific file entry overrides wildcard
            assertArrayEquals(kSpecificFile, km.resolveSecureFileId("BLES00900-SLOT1", "SPECIAL.BIN"))
            for (prefix in listOf("TESTSAVE0001", "A_-1", "A".repeat(32))) {
                assertArrayEquals(kExtendedPrefix, km.resolveSecureFileId("$prefix-SLOT", "data"))
            }
            // Longest prefix ("BLES00900-EXT" > "BLES00900") wins
            assertArrayEquals(kExtendedPrefix, km.resolveSecureFileId("BLES00900-EXT-01", "SAVEDATA.DAT"))
        } finally {
            km.clear()
            parsed.values.forEach { it.fill(0) }
        }

        val secretMarker = "SECRET_MARKER_DO_NOT_ECHO"
        val oversized = "; $secretMarker\n" + "A".repeat(128)
        val ex = assertThrows(SaveKitException::class.java) {
            SavePfdEngine.parseGamesConf(oversized, maxBytes = 64)
        }
        assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, ex.code)
        assertFalse(ex.message.orEmpty().contains(secretMarker))
        assertFalse(ex.detail.orEmpty().contains(secretMarker))
    }

    @Test
    fun dhashIndicesEmptyBucketHashBucketCollisionAndKeylessResign() {
        val sfid = ByteArray(16) { (0x20 + it).toByte() }
        val pad4 = byteArrayOf(0x0B, 0x0F, 0x0E, 0x0A)
        val dhash = SavePfdEngine.deriveProtectedDhashKey(sfid, pad4)
        assertEquals(20, dhash.size)
        assertEquals(0x20.toByte(), dhash[0])
        assertEquals(pad4[0], dhash[1])
        assertEquals(pad4[1], dhash[2])
        assertEquals(0x21.toByte(), dhash[3])
        assertEquals(0x22.toByte(), dhash[4])
        assertEquals(pad4[2], dhash[5])
        assertEquals(0x23.toByte(), dhash[6])
        assertEquals(0x24.toByte(), dhash[7])
        assertEquals(pad4[3], dhash[8])
        assertEquals(0x25.toByte(), dhash[9])
        assertEquals(sfid[15], dhash[19])

        // 16-byte disc_hash_key accepted and valid
        val dhk16 = ByteArray(16) { (0x41 + it).toByte() }
        val keys16 = PfdKeyMaterial(
            sysconManagerKey16 = ByteArray(16) { (0x11 + it * 3).toByte() },
            keygenKey20 = ByteArray(20) { (0x22 + it * 5).toByte() },
            sfoHashKey20 = ByteArray(20) { (0x33 + it * 7).toByte() },
            discHashKey20 = dhk16,
            consoleId16 = ByteArray(16) { (0x55 + it * 11).toByte() },
            authId8 = ByteArray(8) { (0x66 + it * 13).toByte() },
            entryPaddingConstants4 = pad4,
            secureFileIdsByPrefix = mapOf("BLES00777" to sfid),
        )

        // Generate two file names colliding in the same bucket (capacity = 57)
        val firstFile = "COL_A.BIN"
        val targetBucket = SavePfdEngine.computeBucketIndex(firstFile, 57)
        val collidingFile = (0..500)
            .map { "COL_B$it.BIN" }
            .first { SavePfdEngine.computeBucketIndex(it, 57) == targetBucket }

        val srcDir = File(temp.newFolder(), "BLES00777-COL").apply { mkdirs() }
        File(srcDir, "PARAM.SFO").writeBytes(buildSyntheticConsoleSfo(dirName = srcDir.name, copyProtected = true))
        File(srcDir, firstFile).writeBytes(ByteArray(37) { (it + 1).toByte() })
        File(srcDir, collidingFile).writeBytes(ByteArray(53) { (it + 9).toByte() })
        File(srcDir, "ICON0.PNG").writeBytes(byteArrayOf(1, 2, 3, 4))

        val signedDir = File(temp.newFolder(), srcDir.name)
        SavePfdEngine.encryptAndUpdatePfd(
            sourceDir = srcDir,
            destDir = signedDir,
            keys = keys16,
            protectedFileNames = setOf(firstFile, collidingFile),
            version = 4,
        )
        val pfdFile = File(signedDir, "PARAM.PFD")
        val origPfd = pfdFile.readBytes()
        val info = SavePfdEngine.inspect(origPfd)
        assertEquals(57, info.capacity)
        assertEquals(3, info.numUsed)
        assertTrue(SavePfdEngine.verifyDirectory(signedDir, keys16).isValid)

        // Mutating an empty bucket hash in entry_signature_table must fail verification
        val emptyBucket = (0 until info.capacity).first { info.buckets[it] >= info.numReserved }
        val sigTableOff = 0x60 + 24 + info.capacity * 8 + info.numReserved * 272
        val mutatedEmpty = origPfd.copyOf()
        mutatedEmpty[sigTableOff + emptyBucket * 20] = (mutatedEmpty[sigTableOff + emptyBucket * 20].toInt() xor 0x01).toByte()
        pfdFile.writeBytes(mutatedEmpty)
        val emptyReport = SavePfdEngine.verifyDirectory(signedDir, keys16)
        assertFalse(emptyReport.isValid)
        assertFalse(emptyReport.bottomHashValid)
        assertTrue(emptyBucket in emptyReport.invalidBuckets)
        pfdFile.writeBytes(origPfd)

        // verifyDirectory with requireProtectedFileKeys = false succeeds without game SFID/pad4
        val globalOnlyKeys = PfdKeyMaterial(
            sysconManagerKey16 = keys16.sysconManagerKey16,
            keygenKey20 = keys16.keygenKey20,
            sfoHashKey20 = keys16.sfoHashKey20,
            discHashKey20 = dhk16,
            consoleId16 = keys16.consoleId16,
            authId8 = keys16.authId8,
        )
        val partialReport = SavePfdEngine.verifyDirectory(signedDir, globalOnlyKeys, requireProtectedFileKeys = false)
        assertTrue(partialReport.isValid)
        assertTrue(partialReport.topHashValid)
        assertTrue(partialReport.bottomHashValid)
        assertTrue(partialReport.invalidBuckets.isEmpty())
        val protReport = partialReport.entryReports.first { it.fileName == firstFile }
        assertEquals(listOf<Boolean?>(null), protReport.hashResults)
        assertThrows(SaveKitException::class.java) {
            SavePfdEngine.verifyDirectory(signedDir, globalOnlyKeys, requireProtectedFileKeys = true)
        }

        // unlockCopyProtection and resignSave succeed using global keys only (no SFID / no entryPad)
        val unlockedDir = File(temp.newFolder(), "BLES00777-UNLOCK-NO-SFID")
        SavePfdEngine.unlockCopyProtection(signedDir, unlockedDir, globalOnlyKeys)
        assertFalse(SaveSfoDocument.parse(File(unlockedDir, "PARAM.SFO").readBytes()).isCopyProtected)
        assertTrue(SavePfdEngine.verifyDirectory(unlockedDir, keys16).isValid)

        val newIdps = ByteArray(16) { (0xE0 + it).toByte() }
        val targetOwner = SaveOwnerProfile(
            id = "p-global",
            label = "Global Key User",
            userId = 12u,
            accountIdAsciiHex = "0011223344556677",
            psid = ByteArray(16) { (0x12 + it).toByte() },
            idps = newIdps,
        )
        val resignedDir = File(temp.newFolder(), "BLES00777-RESIGN-NO-SFID")
        SavePfdEngine.resignSave(signedDir, resignedDir, targetOwner, globalOnlyKeys, unlockCopyProtection = true)
        val fullKeysNewIdps = PfdKeyMaterial(
            sysconManagerKey16 = keys16.sysconManagerKey16,
            keygenKey20 = keys16.keygenKey20,
            sfoHashKey20 = keys16.sfoHashKey20,
            discHashKey20 = dhk16,
            consoleId16 = newIdps,
            authId8 = keys16.authId8,
            entryPaddingConstants4 = pad4,
            secureFileIdsByPrefix = mapOf("BLES00777" to sfid),
        )
        assertTrue(SavePfdEngine.verifyDirectory(resignedDir, fullKeysNewIdps).isValid)
        val decDir = File(temp.newFolder(), "BLES00777-DEC-CHECK")
        SavePfdEngine.decryptProtectedFiles(resignedDir, decDir, fullKeysNewIdps)
        assertArrayEquals(File(srcDir, firstFile).readBytes(), File(decDir, firstFile).readBytes())
        assertArrayEquals(File(srcDir, collidingFile).readBytes(), File(decDir, collidingFile).readBytes())

        // Wildcard matching in parseGamesConf / resolveSecureFileId
        val kGlobal = ByteArray(16) { (0x01 + it).toByte() }
        val kWild = ByteArray(16) { (0x11 + it).toByte() }
        val kExact = ByteArray(16) { (0x21 + it).toByte() }
        fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }
        val wildConf = buildString {
            appendLine("[BLES00888]")
            append("secure_file_id").append(":* = ").appendLine(hex(kGlobal))
            append("secure_file_id").append(":DATA*.BIN = ").appendLine(hex(kWild))
            append("secure_file_id").append(":SLOT?.SAV = ").appendLine(hex(kWild))
            append("secure_file_id").append(":DATA00.BIN = ").appendLine(hex(kExact))
        }
        val wildKeys = syntheticKeys(SavePfdEngine.parseGamesConf(wildConf))
        try {
            assertArrayEquals(kExact, wildKeys.resolveSecureFileId("BLES00888-S1", "DATA00.BIN"))
            assertArrayEquals(kWild, wildKeys.resolveSecureFileId("BLES00888-S1", "data09.bin"))
            assertArrayEquals(kWild, wildKeys.resolveSecureFileId("BLES00888-S1", "SLOT3.SAV"))
            assertArrayEquals(kGlobal, wildKeys.resolveSecureFileId("BLES00888-S1", "OTHER.DAT"))

            // D5/D6/D10: PARAM.SFO is always slot 0; rebuildPfd(sourceAlreadyEncrypted=false) preserves capacity=57,
            // PARAM.SFO entry.key and h1..h3 when PARAM.SFO is unchanged; unlock without consoleId uses OFW zero-IDPS h1.
            val d10Src = File(temp.newFolder(), "BLES00777-D10").apply { mkdirs() }
            File(d10Src, "PARAM.SFO").writeBytes(buildSyntheticConsoleSfo(dirName = d10Src.name, copyProtected = true))
            File(d10Src, "AAA_DATA.BIN").writeBytes(ByteArray(40) { (it + 3).toByte() })
            val d10Signed = File(temp.newFolder(), d10Src.name)
            SavePfdEngine.encryptAndUpdatePfd(
                sourceDir = d10Src,
                destDir = d10Signed,
                keys = keys16,
                protectedFileNames = setOf("AAA_DATA.BIN"),
                version = 4,
            )
            val d10Pfd1 = File(d10Signed, "PARAM.PFD").readBytes()
            val d10Info1 = SavePfdEngine.inspect(d10Pfd1)
            assertEquals("PARAM.SFO", d10Info1.entries[0].fileName)
            assertTrue(d10Info1.entries[0].isSfo)
            assertEquals(57, d10Info1.capacity)

            val entryTableOff1 = 0x60 + 24 + d10Info1.capacity * 8
            val origSfoKey = d10Pfd1.copyOfRange(entryTableOff1 + 0x50, entryTableOff1 + 0x90)
            val origSfoH1 = d10Pfd1.copyOfRange(entryTableOff1 + 0xA4, entryTableOff1 + 0xB8)
            val origSfoH2 = d10Pfd1.copyOfRange(entryTableOff1 + 0xB8, entryTableOff1 + 0xCC)
            val origSfoH3 = d10Pfd1.copyOfRange(entryTableOff1 + 0xCC, entryTableOff1 + 0xE0)

            val d10Dec = File(temp.newFolder(), "BLES00777-D10-DEC")
            SavePfdEngine.decryptProtectedFiles(d10Signed, d10Dec, keys16)
            val d10Rebuilt = File(temp.newFolder(), "BLES00777-D10-REBUILT")
            val corePlusSfidOnly = PfdKeyMaterial(
                sysconManagerKey16 = keys16.sysconManagerKey16,
                keygenKey20 = keys16.keygenKey20,
                sfoHashKey20 = keys16.sfoHashKey20,
                entryPaddingConstants4 = pad4,
                secureFileIdsByPrefix = mapOf("BLES00777" to sfid),
            )
            try {
                SavePfdEngine.rebuildPfd(
                    sourceDir = d10Dec,
                    destDir = d10Rebuilt,
                    keys = corePlusSfidOnly,
                    protectedFileNames = setOf("AAA_DATA.BIN"),
                    version = 4,
                    sourceAlreadyEncrypted = false,
                )
                val d10Pfd2 = File(d10Rebuilt, "PARAM.PFD").readBytes()
                val d10Info2 = SavePfdEngine.inspect(d10Pfd2)
                assertEquals(57, d10Info2.capacity)
                assertEquals("PARAM.SFO", d10Info2.entries[0].fileName)
                val entryTableOff2 = 0x60 + 24 + d10Info2.capacity * 8
                assertArrayEquals(origSfoKey, d10Pfd2.copyOfRange(entryTableOff2 + 0x50, entryTableOff2 + 0x90))
                assertArrayEquals(origSfoH1, d10Pfd2.copyOfRange(entryTableOff2 + 0xA4, entryTableOff2 + 0xB8))
                assertArrayEquals(origSfoH2, d10Pfd2.copyOfRange(entryTableOff2 + 0xB8, entryTableOff2 + 0xCC))
                assertArrayEquals(origSfoH3, d10Pfd2.copyOfRange(entryTableOff2 + 0xCC, entryTableOff2 + 0xE0))
                assertTrue(SavePfdEngine.verifyDirectory(d10Rebuilt, keys16).isValid)

                // Unlock without consoleId recalculates h1 using OFW 16x0x00 (never stale old SFO h1)
                val d10Unlocked = File(temp.newFolder(), "BLES00777-D10-OFW-UNLOCK")
                SavePfdEngine.unlockCopyProtection(d10Signed, d10Unlocked, corePlusSfidOnly)
                val ofwKeys = PfdKeyMaterial(
                    sysconManagerKey16 = keys16.sysconManagerKey16,
                    keygenKey20 = keys16.keygenKey20,
                    sfoHashKey20 = keys16.sfoHashKey20,
                    consoleId16 = ByteArray(16),
                    entryPaddingConstants4 = pad4,
                    secureFileIdsByPrefix = mapOf("BLES00777" to sfid),
                )
                try {
                    val ofwReport = SavePfdEngine.verifyDirectory(d10Unlocked, ofwKeys)
                    assertTrue(ofwReport.isValid)
                    val sfoCheck = ofwReport.entryReports.first { it.fileName == "PARAM.SFO" }
                    assertEquals(true, sfoCheck.hashResults[1])
                } finally {
                    ofwKeys.clear()
                }
            } finally {
                corePlusSfidOnly.clear()
            }
        } finally {
            wildKeys.clear()
            keys16.clear()
            globalOnlyKeys.clear()
            fullKeysNewIdps.clear()
            targetOwner.clear()
        }
    }

    @Test
    fun sfoSecondaryBindingHashesDoNotTriggerFalseCorruptionWhenPrimaryH0Valid() {
        val sfid = ByteArray(16) { (0x41 + it).toByte() }
        val keys = syntheticKeys(mapOf("BLES00321" to sfid))
        val differentBindingKeys = PfdKeyMaterial(
            sysconManagerKey16 = keys.sysconManagerKey16,
            keygenKey20 = keys.keygenKey20,
            sfoHashKey20 = keys.sfoHashKey20,
            discHashKey20 = ByteArray(20) { (0x90 + it).toByte() },
            consoleId16 = ByteArray(16) { (0xA0 + it).toByte() },
            authId8 = ByteArray(8) { (0xB0 + it).toByte() },
            entryPaddingConstants4 = keys.entryPaddingConstants4,
            secureFileIdsByPrefix = mapOf("BLES00321" to sfid),
        )
        try {
            val plainDir = File(temp.newFolder(), "BLES00321-BIND").apply { mkdirs() }
            File(plainDir, "PARAM.SFO").writeBytes(buildSyntheticConsoleSfo(dirName = plainDir.name))
            File(plainDir, "DATA.BIN").writeBytes(ByteArray(128) { (it * 5).toByte() })

            val signedDir = File(temp.newFolder(), plainDir.name)
            SavePfdEngine.encryptAndUpdatePfd(
                sourceDir = plainDir,
                destDir = signedDir,
                keys = keys,
                protectedFileNames = setOf("DATA.BIN"),
                version = 4,
            )

            val crossReport = SavePfdEngine.verifyDirectory(signedDir, differentBindingKeys)
            assertTrue(crossReport.isValid)
            val sfoReport = crossReport.entryReports.first { it.isSfo }
            assertTrue(sfoReport.isValid)
            assertEquals(true, sfoReport.hashResults[0])
            assertEquals(false, sfoReport.hashResults[1])
            assertEquals(false, sfoReport.hashResults[2])
            assertEquals(false, sfoReport.hashResults[3])
            assertFalse(sfoReport.allCheckedHashesValid)

            val tamperedSfo = SaveSfoDocument.parse(File(signedDir, "PARAM.SFO").readBytes())
            tamperedSfo.title = "Tampered Save"
            File(signedDir, "PARAM.SFO").writeBytes(tamperedSfo.toBytes())
            val tamperedReport = SavePfdEngine.verifyDirectory(signedDir, differentBindingKeys)
            assertFalse(tamperedReport.isValid)
            val tamperedSfoReport = tamperedReport.entryReports.first { it.isSfo }
            assertFalse(tamperedSfoReport.isValid)
            assertEquals(false, tamperedSfoReport.hashResults[0])
        } finally {
            keys.clear()
            differentBindingKeys.clear()
        }
    }
}
