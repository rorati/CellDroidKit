package dev.celldroid.save

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.BIG_ENDIAN
import java.security.MessageDigest
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RealConsoleSavesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun requireRealSaves(): List<File> {
        val rawPath = System.getenv("CDK_REAL_SAVES_DIR")?.trim().orEmpty()
        assumeTrue("CDK_REAL_SAVES_DIR unset; skipping real console saves tests", rawPath.isNotEmpty())
        val root = File(rawPath).canonicalFile
        assumeTrue("CDK_REAL_SAVES_DIR missing or not a directory", root.isDirectory)
        val saveDirs = root.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedBy { it.name }
            .orEmpty()
        assumeTrue("CDK_REAL_SAVES_DIR contains no save folders", saveDirs.isNotEmpty())
        return saveDirs
    }

    private fun requireUserKeysFile(): File {
        val rawPath = System.getenv("CDK_SAVE_KEYS_FILE")?.trim().orEmpty()
        assumeTrue("CDK_SAVE_KEYS_FILE unset; skipping keyed PFD crypto tests", rawPath.isNotEmpty())
        val file = File(rawPath)
        assumeTrue("CDK_SAVE_KEYS_FILE missing or not a regular file", file.isFile)
        return file
    }

    private fun slotLabel(index: Int): String = "save#${(index + 1).toString().padStart(2, '0')}"

    @Test
    fun parseParamSfoAndAccountBindingAcrossAllRealSaves() {
        val saveDirs = requireRealSaves()
        var boundCount = 0
        var unboundCount = 0
        var residualCount = 0

        saveDirs.forEachIndexed { idx, dir ->
            val slot = slotLabel(idx)
            assertTrue("Directory detection failed ($slot)", SaveDirectoryDetector.detect(dir) == SaveFormatKind.CONSOLE_FOLDER)
            val sfoBytes = File(dir, SavePfdEngine.SFO_FILE_NAME).readBytes()
            val doc = SaveSfoDocument.parse(sfoBytes)

            assertTrue("CATEGORY mismatch ($slot)", doc.category == "SD")
            assertTrue("SAVEDATA_DIRECTORY mismatch ($slot)", doc.savedataDirectory == dir.name)
            assertTrue("TITLE empty ($slot)", !doc.title.isNullOrBlank())
            assertTrue("PARAMS block missing ($slot)", doc.hasParamsBlock)
            assertTrue("PARAMS userId1 missing ($slot)", doc.paramsUserId1 != null)
            assertTrue("PARAMS userId mismatch ($slot)", doc.paramsUserId1 == doc.paramsUserId2)
            assertTrue("PARAMS userId zero ($slot)", doc.paramsUserId1!! != 0u)

            val psid = doc.paramsPsid
            try {
                assertTrue("PARAMS psid missing ($slot)", psid != null)
                assertTrue("PARAMS psid all-zero ($slot)", psid!!.any { it != 0.toByte() })
            } finally {
                psid?.fill(0)
            }

            if (doc.isAccountBound) {
                boundCount++
                assertTrue("Bound save missing effective accountId ($slot)", doc.accountIdAsciiHex != null)
            } else {
                unboundCount++
                if (doc.hasResidualParamsAccountId) residualCount++
                val owner = doc.extractOwnerProfile("check", "check")
                try {
                    assertTrue("Unbound save exposed non-null accountId ($slot)", owner?.accountIdAsciiHex == null)
                } finally {
                    owner?.clear()
                }
            }

            assertTrue("SFO byte-identical round-trip failed ($slot)", sfoBytes.contentEquals(doc.toBytes()))

            // In-memory edit & anonymous export must preserve PARAMS+0x00..+0x17 and zero owner fields
            val origParams = doc.raw("PARAMS")!!
            val copyDoc = SaveSfoDocument.parse(sfoBytes)
            copyDoc.title = "Edited Title"
            copyDoc.setCopyProtected(true)
            assertTrue("PARAMS mutated by title/attribute edit ($slot)", copyDoc.raw("PARAMS")!!.contentEquals(origParams))
            copyDoc.redactForAnonymousExport()
            val anonParams = copyDoc.raw("PARAMS")!!
            assertTrue(
                "PARAMS header +0x00..+0x17 altered by redaction ($slot)",
                origParams.copyOfRange(0, 0x18).contentEquals(anonParams.copyOfRange(0, 0x18)),
            )
            assertTrue("Redacted userId1 not zero ($slot)", copyDoc.paramsUserId1 == 0u)
            assertTrue("Redacted userId2 not zero ($slot)", copyDoc.paramsUserId2 == 0u)
            val anonPsid = copyDoc.paramsPsid
            try {
                assertTrue("Redacted PSID not zero ($slot)", anonPsid != null && anonPsid.all { it == 0.toByte() })
            } finally {
                anonPsid?.fill(0)
            }
            assertTrue("Redacted accountId not null ($slot)", copyDoc.topAccountIdAsciiHex == null && copyDoc.paramsAccountIdAsciiHex == null)
        }

        assertTrue("Expected at least one account-bound save in corpus", boundCount > 0)
        assertTrue("Expected at least one unbound save in corpus", unboundCount > 0)
        println("SFO PASS: ${saveDirs.size} saves (bound=$boundCount, unbound=$unboundCount, residualParams=$residualCount)")
    }

    @Test
    fun inspectParamPfdV3AndV4AndVerifyProtectedFilesMatchDisk() {
        val saveDirs = requireRealSaves()
        val seenVersions = mutableSetOf<Int>()
        var totalProtected = 0

        saveDirs.forEachIndexed { idx, dir ->
            val slot = slotLabel(idx)
            val pfdBytes = File(dir, SavePfdEngine.PFD_FILE_NAME).readBytes()
            val inspection = SavePfdEngine.inspect(pfdBytes)
            seenVersions += inspection.version

            assertTrue("Unexpected PFD version ($slot)", inspection.version in 3..4)
            assertTrue("Unexpected capacity ($slot)", inspection.capacity == 57)
            assertTrue("Unexpected numReserved ($slot)", inspection.numReserved == 114)
            assertTrue("Expected >= 2 entries ($slot)", inspection.numUsed >= 2)
            assertTrue("PARAM.SFO must occupy slot 0 ($slot)", inspection.entries[0].isSfo)
            assertTrue(
                "ICON0.PNG should not be marked protected ($slot)",
                inspection.activeEntries.none { it.fileName == "ICON0.PNG" && it.isProtected },
            )

            val entryTableOffset = 0x60 + 24 + inspection.capacity * 8
            val sigTableOffset = entryTableOffset + inspection.numReserved * SavePfdEngine.ENTRY_BYTES

            for ((entryIdx, entry) in inspection.activeEntries.withIndex()) {
                val diskFile = File(dir, entry.fileName)
                assertTrue("Protected entry missing on disk ($slot, entry#$entryIdx)", diskFile.isFile)
                val diskSize = diskFile.length()
                if (entry.isSfo) {
                    assertTrue("SFO size mismatch ($slot)", entry.fileSize == diskSize)
                } else {
                    val aligned = ((entry.fileSize + 15L) / 16L) * 16L
                    assertTrue("Aligned disk size mismatch ($slot, entry#$entryIdx)", aligned == diskSize)
                    if (entry.isProtected) totalProtected++
                }

                val expectedBucket = SavePfdEngine.computeBucketIndex(entry.fileName, inspection.capacity)
                var cur = inspection.buckets[expectedBucket]
                var foundInChain = false
                var hops = 0
                val buf = ByteBuffer.wrap(pfdBytes).order(BIG_ENDIAN)
                while (cur < inspection.numReserved && hops < inspection.numReserved) {
                    if (cur == entry.slotIndex) {
                        foundInChain = true
                        break
                    }
                    cur = buf.getLong(entryTableOffset + cur * SavePfdEngine.ENTRY_BYTES).toInt()
                    hops++
                }
                assertTrue("Entry not reachable in expected bucket ($slot, entry#$entryIdx)", foundInChain)
            }

            val emptyHashes = (0 until inspection.capacity)
                .filter { inspection.buckets[it] >= inspection.numReserved }
                .map { b -> pfdBytes.copyOfRange(sigTableOffset + b * 20, sigTableOffset + (b + 1) * 20) }
            if (emptyHashes.isNotEmpty()) {
                val ref = emptyHashes.first()
                assertTrue("Empty bucket default_hash all-zero ($slot)", ref.any { it != 0.toByte() })
                for (h in emptyHashes) {
                    assertTrue("Inconsistent empty bucket hash ($slot)", ref.contentEquals(h))
                }
            }
        }

        assertTrue("Expected both PFD v3 and v4 in real saves corpus", seenVersions.containsAll(setOf(3, 4)))
        println("PFD PASS: ${saveDirs.size} saves (versions=${seenVersions.sorted()}, protectedFiles=$totalProtected)")
    }

    @Test
    fun readIconsAcrossAllRealSaves() {
        val saveDirs = requireRealSaves()
        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        saveDirs.forEachIndexed { idx, dir ->
            val slot = slotLabel(idx)
            val iconFile = File(dir, "ICON0.PNG")
            assertTrue("ICON0.PNG missing ($slot)", iconFile.isFile)
            val header = iconFile.inputStream().use { stream ->
                val buf = ByteArray(29)
                val read = stream.read(buf)
                assertTrue("ICON0.PNG truncated ($slot)", read == 29)
                buf
            }
            assertTrue("ICON0.PNG magic invalid ($slot)", pngMagic.contentEquals(header.copyOfRange(0, 8)))
            assertTrue("ICON0.PNG IHDR invalid ($slot)", String(header, 12, 4, Charsets.US_ASCII) == "IHDR")
            val bb = ByteBuffer.wrap(header).order(BIG_ENDIAN)
            val width = bb.getInt(16)
            val height = bb.getInt(20)
            val interlace = header[28].toInt() and 0xFF
            assertTrue("ICON0.PNG dimensions or interlace unexpected ($slot)", width == 320 && height == 176 && interlace == 0)
        }
        println("ICON PASS: ${saveDirs.size} saves (320x176 PNG)")
    }

    @Test
    fun zipBackupVerifyAndByteIdenticalRestoreAcrossAllRealSaves() {
        val saveDirs = requireRealSaves()
        var totalFiles = 0

        saveDirs.forEachIndexed { idx, dir ->
            val slot = slotLabel(idx)
            val work = temp.newFolder()
            val zipFile = File(work, "backup_$idx.zip")
            val restoredDir = File(work, "restored_$idx")
            val origFiles = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
            assertTrue("No files in folder ($slot)", origFiles.isNotEmpty())

            val metadata = SaveBackupMetadata(
                platform = SavePlatform.CONSOLE,
                titleId = "TEST00000",
                slotName = slot,
            )
            SaveZipBackupEngine.createBackupZip(dir, zipFile, metadata)
            val verified = SaveZipBackupEngine.verifyBackupZip(zipFile)
            assertTrue("Manifest file count mismatch ($slot)", origFiles.size == verified.fileCount)

            SaveZipBackupEngine.extractBackupZip(zipFile, restoredDir)
            val restoredFiles = restoredDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
            assertTrue("Restored file count mismatch ($slot)", origFiles.size == restoredFiles.size)

            for (fileIdx in origFiles.indices) {
                val orig = origFiles[fileIdx]
                val rest = restoredFiles[fileIdx]
                assertTrue("Restored filename mismatch ($slot, file#$fileIdx)", orig.name == rest.name)
                assertTrue("Restored size mismatch ($slot, file#$fileIdx)", orig.length() == rest.length())
                assertTrue(
                    "Byte-for-byte SHA-256 mismatch ($slot, file#$fileIdx)",
                    sha256(orig).contentEquals(sha256(rest)),
                )
            }
            totalFiles += origFiles.size
        }
        println("ZIP PASS: ${saveDirs.size} saves (totalFiles=$totalFiles, byte-identical)")
    }

    @Test
    fun verifyRealPfdSignaturesAndHashesWithUserKeys() {
        val saveDirs = requireRealSaves()
        val keysFile = requireUserKeysFile()
        val keys = loadKeyMaterialFromLocalFile(keysFile)
        try {
            var h0Ok = 0
            var h2Match = 0
            var h3Match = 0
            var protectedH0Verified = 0
            saveDirs.forEachIndexed { idx, dir ->
                val slot = slotLabel(idx)
                val report = SavePfdEngine.verifyDirectory(dir, keys, requireProtectedFileKeys = false)
                assertTrue("topHash invalid ($slot)", report.topHashValid)
                assertTrue("bottomHash invalid ($slot)", report.bottomHashValid)
                assertTrue("invalidBuckets non-empty ($slot)", report.invalidBuckets.isEmpty())
                val sfoReport = report.entryReports.first { it.fileName == SavePfdEngine.SFO_FILE_NAME }
                assertTrue("SFO h0 invalid ($slot)", sfoReport.hashResults.firstOrNull() == true)
                assertTrue("SFO hash check failed ($slot)", sfoReport.isValid)
                h0Ok++
                if (sfoReport.hashResults.getOrNull(2) == true) h2Match++
                if (sfoReport.hashResults.getOrNull(3) == true) h3Match++
                for ((entryIdx, er) in report.entryReports.withIndex()) {
                    if (!er.fileName.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true)) {
                        assertTrue("Protected entry invalid ($slot, entry#$entryIdx)", er.isValid)
                        if (keys.entryPaddingConstants4 != null) {
                            val sfid = keys.resolveSecureFileId(dir.name, er.fileName)
                            if (sfid != null) {
                                sfid.fill(0)
                                assertTrue("Protected entry h0 invalid ($slot, entry#$entryIdx)", er.hashResults.firstOrNull() == true)
                                protectedH0Verified++
                            }
                        }
                    }
                }
                assertTrue("Overall PFD report invalid ($slot)", report.isValid)
            }
            if (keys.entryPaddingConstants4 != null && keys.secureFileIdsByPrefix.isNotEmpty()) {
                assertTrue("Expected at least one protected file h0 verified", protectedH0Verified > 0)
            }
            println("CRYPTO VERIFY PASS: ${saveDirs.size} saves (h0Ok=$h0Ok, h2Match=$h2Match, h3Match=$h3Match, protectedH0Verified=$protectedH0Verified)")
        } finally {
            keys.clear()
        }
    }

    @Test
    fun decryptAndReEncryptRealProtectedFilesWithUserKeys() {
        val saveDirs = requireRealSaves()
        val keysFile = requireUserKeysFile()
        val keys = loadKeyMaterialFromLocalFile(keysFile)
        try {
            assumeTrue("entryPaddingConstants4 missing in CDK_SAVE_KEYS_FILE", keys.entryPaddingConstants4 != null)
            var testedCount = 0
            saveDirs.forEachIndexed { idx, dir ->
                val slot = slotLabel(idx)
                val pfd = SavePfdEngine.inspect(File(dir, SavePfdEngine.PFD_FILE_NAME).readBytes())
                val protectedEntries = pfd.activeEntries.filter { it.isProtected }
                if (protectedEntries.isEmpty()) return@forEachIndexed
                val allHaveSfid = protectedEntries.all { entry ->
                    val sfid = keys.resolveSecureFileId(dir.name, entry.fileName)
                    val ok = sfid != null
                    sfid?.fill(0)
                    ok
                }
                if (!allHaveSfid) return@forEachIndexed

                val decDir = File(temp.newFolder(), dir.name)
                val reEncDir = File(temp.newFolder(), dir.name)
                val decAgainDir = File(temp.newFolder(), dir.name)
                SavePfdEngine.decryptProtectedFiles(dir, decDir, keys)
                for ((entryIdx, entry) in protectedEntries.withIndex()) {
                    assertTrue("Decrypted size mismatch ($slot, entry#$entryIdx)", entry.fileSize == File(decDir, entry.fileName).length())
                }
                SavePfdEngine.encryptAndUpdatePfd(
                    sourceDir = decDir,
                    destDir = reEncDir,
                    keys = keys,
                    protectedFileNames = protectedEntries.mapTo(LinkedHashSet()) { it.fileName },
                    version = pfd.version,
                )
                assertTrue("Re-encrypted PFD invalid ($slot)", SavePfdEngine.verifyDirectory(reEncDir, keys).isValid)
                SavePfdEngine.decryptProtectedFiles(reEncDir, decAgainDir, keys)
                for ((entryIdx, entry) in protectedEntries.withIndex()) {
                    assertTrue(
                        "Decrypt/re-encrypt mismatch ($slot, entry#$entryIdx)",
                        sha256(File(decDir, entry.fileName)).contentEquals(sha256(File(decAgainDir, entry.fileName))),
                    )
                }
                testedCount++
            }
            assumeTrue("No save in corpus had matching secure_file_id entries in CDK_SAVE_KEYS_FILE", testedCount > 0)
            println("CRYPTO ROUNDTRIP PASS: $testedCount saves")
        } finally {
            keys.clear()
        }
    }

    @Test
    fun resignCopyOfRealSavesAndRevalidateWithUserKeys() {
        val saveDirs = requireRealSaves()
        val keysFile = requireUserKeysFile()
        val keys = loadKeyMaterialFromLocalFile(keysFile)
        val syntheticProfile = SaveOwnerProfile(
            id = "qa-synthetic",
            label = "Synthetic Profile",
            userId = 99u,
            accountIdAsciiHex = "1122334455667788",
            psid = ByteArray(16) { (0xA0 + it).toByte() },
            idps = ByteArray(16) { (0xB0 + it).toByte() },
        )
        val verifyKeys = PfdKeyMaterial(
            sysconManagerKey16 = keys.sysconManagerKey16,
            keygenKey20 = keys.keygenKey20,
            sfoHashKey20 = keys.sfoHashKey20,
            discHashKey20 = keys.discHashKey20,
            consoleId16 = syntheticProfile.idps,
            authId8 = keys.authId8,
            entryPaddingConstants4 = keys.entryPaddingConstants4,
            secureFileIdsByPrefix = keys.secureFileIdsByPrefix,
        )
        try {
            saveDirs.forEachIndexed { idx, dir ->
                val slot = slotLabel(idx)
                val outDir = File(temp.newFolder(), "resign_$idx")
                SavePfdEngine.resignSave(dir, outDir, syntheticProfile, keys, unlockCopyProtection = true)
                val report = SavePfdEngine.verifyDirectory(outDir, verifyKeys, requireProtectedFileKeys = false)
                assertTrue(
                    "Resigned PFD invalid ($slot)",
                    report.isValid && report.topHashValid && report.bottomHashValid && report.invalidBuckets.isEmpty(),
                )
                val updatedSfo = SaveSfoDocument.parse(File(outDir, SavePfdEngine.SFO_FILE_NAME).readBytes())
                assertTrue("Resigned userId1 mismatch ($slot)", updatedSfo.paramsUserId1 == 99u)
                assertTrue("Resigned userId2 mismatch ($slot)", updatedSfo.paramsUserId2 == 99u)
                assertTrue("Resigned accountId mismatch ($slot)", updatedSfo.accountIdAsciiHex == "1122334455667788")
                assertTrue("Resigned copy-protected flag still set ($slot)", !updatedSfo.isCopyProtected)
            }
            println("CRYPTO RESIGN PASS: ${saveDirs.size} saves")
        } finally {
            syntheticProfile.clear()
            verifyKeys.clear()
            keys.clear()
        }
    }

    @Test
    fun discoverSecureFileIdInSyntheticLargeElfAgainstRealPfd() {
        val saveDirs = requireRealSaves()
        val keysFile = requireUserKeysFile()
        val keys = loadKeyMaterialFromLocalFile(keysFile)
        var expectedSfid: ByteArray? = null
        var recoveredSfid: ByteArray? = null
        try {
            assumeTrue("entryPaddingConstants4 missing in CDK_SAVE_KEYS_FILE", keys.entryPaddingConstants4 != null)
            var targetDir: File? = null
            var targetEntry: PfdEntryInfo? = null
            var targetPfdBytes: ByteArray? = null
            for (dir in saveDirs) {
                val pfdBytes = File(dir, SavePfdEngine.PFD_FILE_NAME).readBytes()
                val pfd = SavePfdEngine.inspect(pfdBytes)
                val smallest = pfd.activeEntries
                    .filter { it.isProtected }
                    .minByOrNull { it.fileSize }
                    ?: continue
                val sfid = keys.resolveSecureFileId(dir.name, smallest.fileName)
                if (sfid != null) {
                    expectedSfid = sfid
                    targetDir = dir
                    targetEntry = smallest
                    targetPfdBytes = pfdBytes
                    break
                }
            }
            assumeTrue("No save in corpus had matching secure_file_id for ELF discovery", targetDir != null && targetEntry != null && targetPfdBytes != null && expectedSfid != null)

            val elfSize = 5 * 1024 * 1024
            // 4-byte aligned (matches ELF .rodata alignment) and unaligned to 16-byte blocks
            val injectOffset = 4_321_988
            val elfFile = temp.newFile("EBOOT.ELF")
            val elfBytes = ByteArray(elfSize) { ((it * 31 + 17) and 0xFF).toByte() }
            ByteBuffer.wrap(elfBytes).order(BIG_ENDIAN).putInt(0, 0x7F454C46)
            expectedSfid!!.copyInto(elfBytes, injectOffset)
            elfFile.writeBytes(elfBytes)
            elfBytes.fill(0)

            recoveredSfid = SavePfdEngine.findSecureFileIdInElf(
                elfFile = elfFile,
                pfdBytes = targetPfdBytes!!,
                encryptedFile = File(targetDir!!, targetEntry!!.fileName),
                keys = keys,
            )
            assertTrue("Recovered secure_file_id did not match expected key", recoveredSfid != null && recoveredSfid.contentEquals(expectedSfid))
            println("CRYPTO ELF DISCOVERY PASS: size=5MiB")
        } finally {
            expectedSfid?.fill(0)
            recoveredSfid?.fill(0)
            keys.clear()
        }
    }

    private fun loadKeyMaterialFromLocalFile(file: File): PfdKeyMaterial {
        val text = file.readText(Charsets.UTF_8)
        val globals = mutableMapOf<String, ByteArray>()
        var inSection = false
        try {
            for (rawLine in text.lineSequence()) {
                val clean = rawLine.removePrefix("\uFEFF").trim()
                if (clean.isEmpty() || clean.startsWith(';') || clean.startsWith('#') || clean.startsWith("//")) continue
                if (clean.startsWith('[') && clean.endsWith(']')) {
                    val secName = clean.substring(1, clean.length - 1).trim()
                    inSection = !secName.equals("global", ignoreCase = true) && !secName.equals("default", ignoreCase = true)
                    continue
                }
                if (inSection) continue
                val eq = clean.indexOf('=')
                if (eq <= 0) continue
                val name = clean.substring(0, eq).trim().uppercase()
                val rawVal = clean.substring(eq + 1)
                val commentCut = listOf(rawVal.indexOf(';'), rawVal.indexOf('#'), rawVal.indexOf("//"))
                    .filter { it >= 0 }
                    .minOrNull()
                val valText = (if (commentCut != null) rawVal.substring(0, commentCut) else rawVal).trim()
                val decoded = decodeHexOrNull(valText) ?: continue
                globals.put(name, decoded)?.fill(0)
            }
            val syscon = globals["SYSCON_MANAGER_KEY"] ?: globals["PFD_SYSCON_MANAGER_16"]
                ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            val keygen = globals["KEYGEN_KEY"] ?: globals["PFD_KEYGEN_20"]
                ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            val sfoHash = globals["PARAM_SFO_HASH_KEY"] ?: globals["SAVEGAME_PARAM_SFO_KEY"] ?: globals["PFD_SFO_HASH_20"]
                ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            val discHash = globals["DISC_HASH_KEY"] ?: globals["FALLBACK_DISC_HASH_KEY"] ?: globals["PFD_DISC_HASH_20"]
            val consoleId = globals["CONSOLE_ID"] ?: globals["IDPS"]
            val authId = globals["AUTHENTICATION_ID"] ?: globals["AUTH_ID"] ?: globals["PFD_AUTH_ID_8"]
            val entryPad = globals["PFD_ENTRY_PAD"] ?: globals["ENTRY_PAD"] ?: globals["PFD_ENTRY_PAD_4"]
            val sfids = runCatching { SavePfdEngine.parseGamesConf(text) }.getOrDefault(emptyMap())
            return try {
                PfdKeyMaterial(
                    sysconManagerKey16 = syscon,
                    keygenKey20 = keygen,
                    sfoHashKey20 = sfoHash,
                    discHashKey20 = discHash,
                    consoleId16 = consoleId,
                    authId8 = authId,
                    entryPaddingConstants4 = entryPad,
                    secureFileIdsByPrefix = sfids,
                )
            } finally {
                sfids.values.forEach { it.fill(0) }
            }
        } finally {
            globals.values.forEach { it.fill(0) }
            globals.clear()
        }
    }

    private fun decodeHexOrNull(raw: String): ByteArray? {
        val compact = buildString(raw.length) {
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c == '0' && i + 1 < raw.length && (raw[i + 1] == 'x' || raw[i + 1] == 'X')) {
                    i += 2
                    continue
                }
                if (c == ' ' || c == '\t' || c == ',' || c == '-' || c == ':') {
                    i++
                    continue
                }
                if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return null
                append(c)
                i++
            }
        }
        if (compact.isEmpty() || compact.length % 2 != 0) return null
        return ByteArray(compact.length / 2) { idx ->
            val hi = Character.digit(compact[idx * 2], 16)
            val lo = Character.digit(compact[idx * 2 + 1], 16)
            ((hi shl 4) or lo).toByte()
        }
    }

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65_536)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest()
    }
}
