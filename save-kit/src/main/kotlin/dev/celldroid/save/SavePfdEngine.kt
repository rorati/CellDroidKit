package dev.celldroid.save

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.BIG_ENDIAN
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class PfdKeyMaterial(
    sysconManagerKey16: ByteArray,
    keygenKey20: ByteArray,
    sfoHashKey20: ByteArray,
    discHashKey20: ByteArray? = null,
    consoleId16: ByteArray? = null,
    authId8: ByteArray? = null,
    entryPaddingConstants4: ByteArray? = null,
    secureFileIdsByPrefix: Map<String, ByteArray> = emptyMap(),
) {
    private val sysconBytes: ByteArray
    private val keygenBytes: ByteArray
    private val sfoHashBytes: ByteArray
    private var discHashBytes: ByteArray?
    private var consoleIdBytes: ByteArray?
    private var authIdBytes: ByteArray?
    private var entryPadBytes: ByteArray?
    private val secureIdsMap = LinkedHashMap<String, ByteArray>()

    init {
        checkSave(sysconManagerKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        checkSave(keygenKey20.size == 20, SaveErrorCode.INVALID_INPUT)
        checkSave(sfoHashKey20.size == 20, SaveErrorCode.INVALID_INPUT)
        if (discHashKey20 != null) checkSave(discHashKey20.size == 16 || discHashKey20.size == 20, SaveErrorCode.INVALID_INPUT)
        if (consoleId16 != null) checkSave(consoleId16.size == 16, SaveErrorCode.INVALID_INPUT)
        if (authId8 != null) checkSave(authId8.size == 8, SaveErrorCode.INVALID_INPUT)
        if (entryPaddingConstants4 != null) checkSave(entryPaddingConstants4.size == 4, SaveErrorCode.INVALID_INPUT)
        for ((k, v) in secureFileIdsByPrefix) {
            checkSave(k.isNotBlank() && v.size == 16, SaveErrorCode.INVALID_INPUT)
            secureIdsMap[k.trim().uppercase()] = v.copyOf()
        }
        sysconBytes = sysconManagerKey16.copyOf()
        keygenBytes = keygenKey20.copyOf()
        sfoHashBytes = sfoHashKey20.copyOf()
        discHashBytes = discHashKey20?.copyOf()
        consoleIdBytes = consoleId16?.copyOf()
        authIdBytes = authId8?.copyOf()
        entryPadBytes = entryPaddingConstants4?.copyOf()
    }

    val sysconManagerKey16: ByteArray get() = sysconBytes.copyOf()
    val keygenKey20: ByteArray get() = keygenBytes.copyOf()
    val sfoHashKey20: ByteArray get() = sfoHashBytes.copyOf()
    val discHashKey20: ByteArray? get() = discHashBytes?.copyOf()
    val consoleId16: ByteArray? get() = consoleIdBytes?.copyOf()
    val authId8: ByteArray? get() = authIdBytes?.copyOf()
    val entryPaddingConstants4: ByteArray? get() = entryPadBytes?.copyOf()
    val secureFileIdsByPrefix: Map<String, ByteArray>
        get() = secureIdsMap.mapValues { (_, v) -> v.copyOf() }

    fun resolveSecureFileId(
        dirName: String,
        fileName: String? = null,
        savedataDirectory: String? = null,
        titleId: String? = null,
    ): ByteArray? = SavePfdEngine.resolveSecureFileId(
        folderName = dirName,
        savedataDirectory = savedataDirectory,
        titleId = titleId,
        fileName = fileName,
        map = secureIdsMap,
    )

    fun clear() {
        sysconBytes.fill(0)
        keygenBytes.fill(0)
        sfoHashBytes.fill(0)
        discHashBytes?.fill(0)
        discHashBytes = null
        consoleIdBytes?.fill(0)
        consoleIdBytes = null
        authIdBytes?.fill(0)
        authIdBytes = null
        entryPadBytes?.fill(0)
        entryPadBytes = null
        secureIdsMap.values.forEach { it.fill(0) }
        secureIdsMap.clear()
    }

    override fun toString(): String = buildString {
        append("PfdKeyMaterial(discHash=").append(discHashBytes != null)
        append(", consoleId=").append(consoleIdBytes != null)
        append(", authId=").append(authIdBytes != null)
        append(", entryPad=").append(entryPadBytes != null)
        append(", secureFileIds=").append(secureIdsMap.size)
        append(", secrets=[REDACTED])")
    }
}

data class PfdEntryInfo(
    val slotIndex: Int,
    val additionalIndex: Int,
    val isUsed: Boolean,
    val fileName: String,
    val fileSize: Long,
    val isSfo: Boolean,
    val isProtected: Boolean,
)

data class PfdInspection(
    val version: Int,
    val capacity: Int,
    val numReserved: Int,
    val numUsed: Int,
    val buckets: List<Int>,
    val entries: List<PfdEntryInfo>,
) {
    val activeEntries: List<PfdEntryInfo> get() = entries.filter { it.isUsed }
}

data class PfdHeaderSummary(
    val version: Int,
    val capacity: Int,
    val numReserved: Int,
    val numUsed: Int,
    val activeFileNames: List<String>,
    val protectedFileNames: List<String>,
)

data class PfdEntryVerification(
    val fileName: String,
    val fileExists: Boolean,
    val sizeMatches: Boolean,
    val hashResults: List<Boolean?>,
    val isProtected: Boolean = false,
) {
    val isSfo: Boolean
        get() = fileName.equals(SavePfdEngine.SFO_FILE_NAME, ignoreCase = true)

    val primaryHashResult: Boolean?
        get() = hashResults.firstOrNull()

    val primaryHashValid: Boolean
        get() = hashResults.firstOrNull() == true

    val hasSkippedProtectedHash: Boolean
        get() = isProtected && primaryHashResult == null

    val allCheckedHashesValid: Boolean
        get() = hashResults.all { it != false }

    val isValid: Boolean
        get() = fileExists && sizeMatches && if (isSfo) {
            hashResults.firstOrNull() == true
        } else {
            hashResults.all { it != false }
        }
}

data class PfdVerificationReport(
    val isValid: Boolean,
    val version: Int,
    val topHashValid: Boolean,
    val bottomHashValid: Boolean,
    val invalidBuckets: List<Int>,
    val entryReports: List<PfdEntryVerification>,
    val suspectedUnlockSavedataMutation: Boolean,
    val skippedProtectedEntries: List<String> = emptyList(),
) {
    val hasSkippedProtectedHashes: Boolean
        get() = skippedProtectedEntries.isNotEmpty() || entryReports.any { it.hasSkippedProtectedHash }

    val isFullyVerified: Boolean
        get() = isValid &&
            !suspectedUnlockSavedataMutation &&
            !hasSkippedProtectedHashes &&
            entryReports.all { !it.isProtected || it.primaryHashValid }
}

object SavePfdEngine {
    const val PFD_FILE_NAME = "PARAM.PFD"
    const val SFO_FILE_NAME = "PARAM.SFO"
    const val PFD_FILE_BYTES = 32_768
    const val PFD_MAGIC_BE = 0x0000000050464442L
    const val DEFAULT_CAPACITY = 57
    const val DEFAULT_NUM_RESERVED = 114
    const val ENTRY_BYTES = 272
    const val STREAM_BUFFER_BYTES = 65_536
    const val DEFAULT_MAX_CONF_BYTES = 2 * 1024 * 1024
    const val MAX_AUX_TREE_DEPTH = 32
    const val MAX_AUX_ENTRIES = 4096

    private const val HEADER_KEY_OFFSET = 0x10
    private const val HEADER_KEY_BYTES = 16
    private const val SIGNATURE_OFFSET = 0x20
    private const val SIGNATURE_BYTES = 64
    private const val HASH_TABLE_OFFSET = 0x60
    private const val HASH_BYTES = 20

    private const val ENTRY_FILE_NAME_OFFSET = 0x08
    private const val ENTRY_FILE_NAME_BYTES = 65
    private const val ENTRY_KEY_OFFSET = 0x50
    private const val ENTRY_KEY_BYTES = 64
    private const val ENTRY_HASHES_OFFSET = 0x90
    private const val ENTRY_PADDING1_OFFSET = 0xE0
    private const val ENTRY_PADDING1_BYTES = 40
    private const val ENTRY_FILE_SIZE_OFFSET = 0x108

    private val UNPROTECTED_SYSTEM_FILES = setOf(
        SFO_FILE_NAME,
        PFD_FILE_NAME,
        "ICON0.PNG",
        "ICON1.PAM",
        "PIC1.PNG",
        "SND0.AT3",
    )

    private val IGNORED_CONF_KEYS = setOf(
        "ACCOUNT_ID",
        "CONSOLE_ID",
        "DISC_HASH_KEY",
        "KEYGEN_KEY",
        "PARAM_SFO_HASH_KEY",
        "AUTHENTICATION_ID",
        "SYSCON_MANAGER_KEY",
        "USER_ID",
        "PSID",
        "IDPS",
    )

    fun inspect(pfdBytes: ByteArray): PfdInspection {
        checkSave(pfdBytes.size == PFD_FILE_BYTES, SaveErrorCode.INVALID_FORMAT)
        val buf = ByteBuffer.wrap(pfdBytes).order(BIG_ENDIAN)
        val magic = buf.getLong(0x00)
        val versionLong = buf.getLong(0x08)
        checkSave(magic == PFD_MAGIC_BE && versionLong in 3L..4L, SaveErrorCode.CORRUPT_HEADER)

        val capLong = buf.getLong(HASH_TABLE_OFFSET)
        val resLong = buf.getLong(HASH_TABLE_OFFSET + 8)
        val usedLong = buf.getLong(HASH_TABLE_OFFSET + 16)
        checkSave(
            capLong in 1L..256L && resLong in 1L..114L && usedLong in 0L..resLong,
            SaveErrorCode.CORRUPT_HEADER,
        )
        val capacity = capLong.toInt()
        val numReserved = resLong.toInt()
        val numUsed = usedLong.toInt()
        val entryTableOffset = HASH_TABLE_OFFSET + 24 + capacity * 8
        val sigTableOffset = entryTableOffset + numReserved * ENTRY_BYTES
        checkSave(sigTableOffset.toLong() + capacity * HASH_BYTES <= PFD_FILE_BYTES, SaveErrorCode.CORRUPT_HEADER)

        val buckets = ArrayList<Int>(capacity)
        val reachable = HashSet<Int>()
        for (b in 0 until capacity) {
            val headLong = buf.getLong(HASH_TABLE_OFFSET + 24 + b * 8)
            checkSave(headLong in 0L..resLong, SaveErrorCode.CORRUPT_HEADER)
            buckets.add(headLong.toInt())
            var cur = headLong.toInt()
            while (cur < numReserved) {
                checkSave(reachable.add(cur), SaveErrorCode.CORRUPT_HEADER)
                val entryPos = entryTableOffset + cur * ENTRY_BYTES
                val nextLong = buf.getLong(entryPos)
                checkSave(nextLong in 0L..resLong, SaveErrorCode.CORRUPT_HEADER)
                cur = nextLong.toInt()
            }
        }
        checkSave(reachable.size == numUsed, SaveErrorCode.CORRUPT_HEADER)

        val entries = ArrayList<PfdEntryInfo>(numReserved)
        for (slot in 0 until numReserved) {
            val pos = entryTableOffset + slot * ENTRY_BYTES
            val next = buf.getLong(pos).toInt()
            val rawNameEnd = (0 until ENTRY_FILE_NAME_BYTES)
                .firstOrNull { pfdBytes[pos + ENTRY_FILE_NAME_OFFSET + it] == 0.toByte() }
                ?: throw SaveKitException(SaveErrorCode.CORRUPT_HEADER)
            val name = String(pfdBytes, pos + ENTRY_FILE_NAME_OFFSET, rawNameEnd, Charsets.US_ASCII)
            val used = slot in reachable
            if (used) {
                checkSave(name.isNotEmpty() && '/' !in name, SaveErrorCode.CORRUPT_HEADER)
                SavePathSafety.validateRelative(name)
            }
            val size = buf.getLong(pos + ENTRY_FILE_SIZE_OFFSET)
            checkSave(size >= 0L, SaveErrorCode.CORRUPT_HEADER)
            val isSfo = name == SFO_FILE_NAME
            var hasNonZeroKey = false
            for (k in 0 until ENTRY_KEY_BYTES) {
                if (pfdBytes[pos + ENTRY_KEY_OFFSET + k] != 0.toByte()) {
                    hasNonZeroKey = true
                    break
                }
            }
            entries.add(
                PfdEntryInfo(
                    slotIndex = slot,
                    additionalIndex = next,
                    isUsed = used,
                    fileName = name,
                    fileSize = size,
                    isSfo = isSfo,
                    isProtected = used && !isSfo && hasNonZeroKey,
                ),
            )
        }
        return PfdInspection(
            version = versionLong.toInt(),
            capacity = capacity,
            numReserved = numReserved,
            numUsed = numUsed,
            buckets = buckets,
            entries = entries,
        )
    }

    fun inspectHeaderSummary(pfdFile: File): PfdHeaderSummary = io {
        val identity = SaveFileIdentity.read(pfdFile)
        checkSave(identity.sizeBytes == PFD_FILE_BYTES.toLong(), SaveErrorCode.INVALID_FORMAT)
        Files.newInputStream(pfdFile.toPath(), NOFOLLOW_LINKS).use { input ->
            inspectHeaderSummary(input, knownFileSize = identity.sizeBytes)
        }
    }

    fun inspectHeaderSummary(
        input: InputStream,
        knownFileSize: Long? = null,
    ): PfdHeaderSummary = io {
        if (knownFileSize != null) {
            checkSave(knownFileSize == PFD_FILE_BYTES.toLong(), SaveErrorCode.INVALID_FORMAT)
        }
        val fixedPrefixLen = HASH_TABLE_OFFSET + 24
        val fixedPrefix = ByteArray(fixedPrefixLen)
        readExactOrInvalidFormat(input, fixedPrefix, 0, fixedPrefixLen)
        var streamPos = fixedPrefixLen

        val prefixBuf = ByteBuffer.wrap(fixedPrefix).order(BIG_ENDIAN)
        val magic = prefixBuf.getLong(0x00)
        val versionLong = prefixBuf.getLong(0x08)
        checkSave(magic == PFD_MAGIC_BE && versionLong in 3L..4L, SaveErrorCode.CORRUPT_HEADER)

        val capLong = prefixBuf.getLong(HASH_TABLE_OFFSET)
        val resLong = prefixBuf.getLong(HASH_TABLE_OFFSET + 8)
        val usedLong = prefixBuf.getLong(HASH_TABLE_OFFSET + 16)
        checkSave(
            capLong in 1L..256L && resLong in 1L..114L && usedLong in 0L..resLong,
            SaveErrorCode.CORRUPT_HEADER,
        )
        val capacity = capLong.toInt()
        val numReserved = resLong.toInt()
        val numUsed = usedLong.toInt()
        val entryTableOffset = fixedPrefixLen + capacity * 8
        val sigTableOffset = entryTableOffset + numReserved * ENTRY_BYTES
        checkSave(sigTableOffset.toLong() + capacity * HASH_BYTES <= PFD_FILE_BYTES, SaveErrorCode.CORRUPT_HEADER)

        val bucketBytes = ByteArray(capacity * 8)
        readExactOrInvalidFormat(input, bucketBytes, 0, bucketBytes.size)
        streamPos += bucketBytes.size
        val bucketBuf = ByteBuffer.wrap(bucketBytes).order(BIG_ENDIAN)
        val buckets = IntArray(capacity)
        for (b in 0 until capacity) {
            val headLong = bucketBuf.getLong(b * 8)
            checkSave(headLong in 0L..resLong, SaveErrorCode.CORRUPT_HEADER)
            buckets[b] = headLong.toInt()
        }

        val activeNames = ArrayList<String>(numUsed)
        val protectedNames = ArrayList<String>(numUsed)
        if (numUsed == 0) {
            checkSave(buckets.all { it == numReserved }, SaveErrorCode.CORRUPT_HEADER)
        } else {
            var loadedSlots = 0
            var entryTableBytes = ByteArray(0)
            fun ensureSlotLoaded(slot: Int) {
                if (slot < loadedSlots) return
                val targetSlots = slot + 1
                val neededBytes = targetSlots * ENTRY_BYTES
                if (entryTableBytes.size < neededBytes) {
                    entryTableBytes = entryTableBytes.copyOf(neededBytes)
                }
                val prevBytes = loadedSlots * ENTRY_BYTES
                readExactOrInvalidFormat(input, entryTableBytes, prevBytes, neededBytes - prevBytes)
                streamPos += neededBytes - prevBytes
                loadedSlots = targetSlots
            }

            val reachable = HashSet<Int>(numUsed * 2)
            for (b in 0 until capacity) {
                var cur = buckets[b]
                while (cur < numReserved) {
                    checkSave(reachable.add(cur), SaveErrorCode.CORRUPT_HEADER)
                    ensureSlotLoaded(cur)
                    val entryPos = cur * ENTRY_BYTES
                    val nextLong = ByteBuffer.wrap(entryTableBytes, entryPos, 8).order(BIG_ENDIAN).long
                    checkSave(nextLong in 0L..resLong, SaveErrorCode.CORRUPT_HEADER)
                    cur = nextLong.toInt()
                }
            }
            checkSave(reachable.size == numUsed, SaveErrorCode.CORRUPT_HEADER)

            for (slot in reachable.sorted()) {
                val pos = slot * ENTRY_BYTES
                val rawNameEnd = (0 until ENTRY_FILE_NAME_BYTES)
                    .firstOrNull { entryTableBytes[pos + ENTRY_FILE_NAME_OFFSET + it] == 0.toByte() }
                    ?: throw SaveKitException(SaveErrorCode.CORRUPT_HEADER)
                val name = String(entryTableBytes, pos + ENTRY_FILE_NAME_OFFSET, rawNameEnd, Charsets.US_ASCII)
                checkSave(name.isNotEmpty() && '/' !in name, SaveErrorCode.CORRUPT_HEADER)
                SavePathSafety.validateRelative(name)
                val size = ByteBuffer.wrap(entryTableBytes, pos + ENTRY_FILE_SIZE_OFFSET, 8).order(BIG_ENDIAN).long
                checkSave(size >= 0L, SaveErrorCode.CORRUPT_HEADER)
                activeNames += name
                val isSfo = name.equals(SFO_FILE_NAME, ignoreCase = true)
                if (!isSfo) {
                    var hasNonZeroKey = false
                    for (k in 0 until ENTRY_KEY_BYTES) {
                        if (entryTableBytes[pos + ENTRY_KEY_OFFSET + k] != 0.toByte()) {
                            hasNonZeroKey = true
                            break
                        }
                    }
                    if (hasNonZeroKey) {
                        protectedNames += name
                    }
                }
            }
        }

        if (knownFileSize == null) {
            verifyRemainingStreamExactBytes(input, PFD_FILE_BYTES - streamPos)
        }

        PfdHeaderSummary(
            version = versionLong.toInt(),
            capacity = capacity,
            numReserved = numReserved,
            numUsed = numUsed,
            activeFileNames = activeNames,
            protectedFileNames = protectedNames,
        )
    }

    fun verifyDirectory(
        saveDir: File,
        keys: PfdKeyMaterial,
        secureFileId16: ByteArray? = null,
        requireProtectedFileKeys: Boolean = true,
        savedataDirectory: String? = null,
        titleId: String? = null,
    ): PfdVerificationReport = io {
        if (secureFileId16 != null) checkSave(secureFileId16.size == 16, SaveErrorCode.INVALID_INPUT)
        val root = SavePathSafety.checked(saveDir)
        checkSave(Files.isDirectory(root, NOFOLLOW_LINKS), SaveErrorCode.INVALID_INPUT)

        val pfdFile = findDirectRegularFileCaseAware(saveDir, PFD_FILE_NAME)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val pfdBytes = readBoundedBytes(pfdFile, PFD_FILE_BYTES)
        checkSave(pfdBytes.size == PFD_FILE_BYTES, SaveErrorCode.INVALID_FORMAT)
        val inspection = inspect(pfdBytes)
        val effectiveSavedataDir = savedataDirectory?.takeIf { it.isNotBlank() }
            ?: readSavedataDirectoryHintOrNull(saveDir)

        val syscon = keys.sysconManagerKey16
        val keygen = keys.keygenKey20
        val sfoHashKey = keys.sfoHashKey20
        val discHashKey = keys.discHashKey20
        val consoleId = keys.consoleId16
        val authId = keys.authId8
        val entryPad = keys.entryPaddingConstants4
        val headerKey = pfdBytes.copyOfRange(HEADER_KEY_OFFSET, HEADER_KEY_OFFSET + HEADER_KEY_BYTES)
        var decryptedSig: ByteArray? = null
        var realHashKey: ByteArray? = null

        try {
            decryptedSig = aesCbc(Cipher.DECRYPT_MODE, syscon, headerKey, pfdBytes, SIGNATURE_OFFSET, SIGNATURE_BYTES)
            val expectedBottom = decryptedSig.copyOfRange(0, 20)
            val expectedTop = decryptedSig.copyOfRange(20, 40)
            val rawHashKey = decryptedSig.copyOfRange(40, 60)
            try {
                realHashKey = if (inspection.version == 4) {
                    hmacSha1(keygen, rawHashKey)
                } else {
                    rawHashKey.copyOf()
                }
            } finally {
                rawHashKey.fill(0)
            }

            val hashTableLen = 24 + inspection.capacity * 8
            val entryTableOffset = HASH_TABLE_OFFSET + hashTableLen
            val sigTableOffset = entryTableOffset + inspection.numReserved * ENTRY_BYTES
            val sigTableLen = inspection.capacity * HASH_BYTES

            val computedTop = hmacSha1(realHashKey!!, pfdBytes, HASH_TABLE_OFFSET, hashTableLen)
            val computedBottom = hmacSha1(realHashKey!!, pfdBytes, sigTableOffset, sigTableLen)
            val topHashValid = MessageDigest.isEqual(computedTop, expectedTop)
            val bottomHashValid = MessageDigest.isEqual(computedBottom, expectedBottom)

            val defaultBucketHash = hmacSha1(realHashKey!!, ByteArray(0))
            val invalidBuckets = mutableListOf<Int>()
            for (b in 0 until inspection.capacity) {
                val head = inspection.buckets[b]
                val expected = if (head < inspection.numReserved) {
                    computeBucketHmac(pfdBytes, entryTableOffset, inspection.numReserved, head, realHashKey!!)
                } else {
                    defaultBucketHash
                }
                val stored = pfdBytes.copyOfRange(sigTableOffset + b * HASH_BYTES, sigTableOffset + (b + 1) * HASH_BYTES)
                if (!MessageDigest.isEqual(expected, stored)) {
                    invalidBuckets.add(b)
                }
            }

            var suspectedUnlockMutation = false
            val entryReports = mutableListOf<PfdEntryVerification>()
            val skippedProtected = mutableListOf<String>()
            for (entry in inspection.activeEntries) {
                val exactCandidate = SavePathSafety.resolve(saveDir, entry.fileName)
                val targetFile = if (Files.isRegularFile(exactCandidate.toPath(), NOFOLLOW_LINKS)) {
                    exactCandidate
                } else {
                    findDirectRegularFileCaseAware(saveDir, entry.fileName)
                }
                if (targetFile == null || !Files.isRegularFile(targetFile.toPath(), NOFOLLOW_LINKS)) {
                    entryReports.add(
                        PfdEntryVerification(
                            fileName = entry.fileName,
                            fileExists = false,
                            sizeMatches = false,
                            hashResults = listOf(false),
                            isProtected = entry.isProtected,
                        ),
                    )
                    continue
                }
                val diskSize = SaveFileIdentity.read(targetFile).sizeBytes
                val entryOffset = entryTableOffset + entry.slotIndex * ENTRY_BYTES
                val storedHashes = Array(4) { h ->
                    val off = entryOffset + ENTRY_HASHES_OFFSET + h * HASH_BYTES
                    pfdBytes.copyOfRange(off, off + HASH_BYTES)
                }

                if (entry.isSfo) {
                    val sizeOk = diskSize == entry.fileSize && diskSize in 20L..1_048_576L
                    val sfoBytes = readBoundedBytes(targetFile, 1_048_576)
                    val h0 = MessageDigest.isEqual(hmacSha1(sfoHashKey, sfoBytes), storedHashes[0])
                    val h1 = consoleId?.let { MessageDigest.isEqual(hmacSha1(it, sfoBytes), storedHashes[1]) }
                    val h2 = discHashKey?.let { MessageDigest.isEqual(hmacSha1(it, sfoBytes), storedHashes[2]) }
                    val h3 = authId?.let { MessageDigest.isEqual(hmacSha1(it, sfoBytes), storedHashes[3]) }
                    if (!h0 && detectUnlockSavedataMutation(sfoBytes)) {
                        suspectedUnlockMutation = true
                    }
                    entryReports.add(PfdEntryVerification(entry.fileName, true, sizeOk, listOf(h0, h1, h2, h3)))
                } else if (entry.isProtected) {
                    val expectedDiskSize = align16(entry.fileSize)
                    val sizeOk = diskSize == expectedDiskSize
                    val sfid = secureFileId16?.copyOf()
                        ?: keys.resolveSecureFileId(
                            dirName = saveDir.name,
                            fileName = entry.fileName,
                            savedataDirectory = effectiveSavedataDir,
                            titleId = titleId,
                        )
                    val h0 = if (sfid != null && entryPad != null) {
                        val dhash = deriveProtectedDhashKey(sfid, entryPad)
                        try {
                            val actual = hmacSha1File(dhash, targetFile)
                            MessageDigest.isEqual(actual, storedHashes[0])
                        } finally {
                            dhash.fill(0)
                            sfid.fill(0)
                        }
                    } else {
                        sfid?.fill(0)
                        if (requireProtectedFileKeys) {
                            throw SaveKitException(SaveErrorCode.MISSING_KEY)
                        }
                        skippedProtected += entry.fileName
                        null
                    }
                    entryReports.add(
                        PfdEntryVerification(
                            fileName = entry.fileName,
                            fileExists = true,
                            sizeMatches = sizeOk,
                            hashResults = listOf(h0),
                            isProtected = true,
                        ),
                    )
                } else {
                    val sizeOk = diskSize == entry.fileSize
                    val h0 = discHashKey?.let {
                        MessageDigest.isEqual(hmacSha1File(it, targetFile), storedHashes[0])
                    }
                    entryReports.add(PfdEntryVerification(entry.fileName, true, sizeOk, listOf(h0)))
                }
            }

            val allEntriesOk = entryReports.all { it.isValid }
            val overallValid = topHashValid && bottomHashValid && invalidBuckets.isEmpty() && allEntriesOk
            return@io PfdVerificationReport(
                isValid = overallValid,
                version = inspection.version,
                topHashValid = topHashValid,
                bottomHashValid = bottomHashValid,
                invalidBuckets = invalidBuckets,
                entryReports = entryReports,
                suspectedUnlockSavedataMutation = suspectedUnlockMutation,
                skippedProtectedEntries = skippedProtected,
            )
        } finally {
            syscon.fill(0)
            keygen.fill(0)
            sfoHashKey.fill(0)
            discHashKey?.fill(0)
            consoleId?.fill(0)
            authId?.fill(0)
            entryPad?.fill(0)
            headerKey.fill(0)
            decryptedSig?.fill(0)
            realHashKey?.fill(0)
        }
    }

    fun decryptProtectedFiles(
        sourceDir: File,
        destDir: File,
        keys: PfdKeyMaterial,
        secureFileId16: ByteArray? = null,
        progress: SaveProgressListener? = null,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
        savedataDirectory: String? = null,
        titleId: String? = null,
    ) = io {
        if (secureFileId16 != null) checkSave(secureFileId16.size == 16, SaveErrorCode.INVALID_INPUT)
        val srcRoot = SavePathSafety.checked(sourceDir)
        val sourcePlan = scanSourceDirectoryPlan(sourceDir, cancel)
        val pfdFile = findDirectRegularFileCaseAware(sourceDir, PFD_FILE_NAME)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val pfdBytes = readBoundedBytes(pfdFile, PFD_FILE_BYTES)
        val inspection = inspect(pfdBytes)
        val effectiveSavedataDir = savedataDirectory?.takeIf { it.isNotBlank() }
            ?: readSavedataDirectoryHintOrNull(sourceDir)
        val entryTableOffset = HASH_TABLE_OFFSET + 24 + inspection.capacity * 8
        val entryByName = inspection.activeEntries.associateBy { it.fileName }
        val dstRoot = prepareFreshOutputDirectory(srcRoot, destDir)

        val sourceFiles = sourcePlan.directRegularFiles
        val totalBytes = sourceFiles.sumOf { SaveFileIdentity.read(it).sizeBytes } +
            sourcePlan.auxRegularFiles.sumOf { it.identity.sizeBytes }
        var bytesDone = 0L
        val syscon = keys.sysconManagerKey16
        val entryPad = keys.entryPaddingConstants4

        try {
            for (srcFile in sourceFiles) {
                cancel.check()
                val name = srcFile.name
                val entry = entryByName[name]
                    ?: inspection.activeEntries.firstOrNull { it.fileName.equals(name, ignoreCase = true) }
                val destFile = SavePathSafety.resolve(dstRoot.toFile(), name)
                if (entry != null && entry.isProtected) {
                    val pad4 = entryPad ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                    val sfid = secureFileId16?.copyOf()
                        ?: keys.resolveSecureFileId(
                            dirName = sourceDir.name,
                            fileName = entry.fileName,
                            savedataDirectory = effectiveSavedataDir,
                            titleId = titleId,
                        )
                        ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                    val entryKeyOffset = entryTableOffset + entry.slotIndex * ENTRY_BYTES + ENTRY_KEY_OFFSET
                    var entryHashKey: ByteArray? = null
                    var entryIv16: ByteArray? = null
                    var decEntryKey: ByteArray? = null
                    var fileKey16: ByteArray? = null
                    try {
                        entryHashKey = deriveProtectedDhashKey(sfid, pad4)
                        entryIv16 = entryHashKey.copyOfRange(0, 16)
                        decEntryKey = aesCbc(Cipher.DECRYPT_MODE, syscon, entryIv16, pfdBytes, entryKeyOffset, ENTRY_KEY_BYTES)
                        fileKey16 = decEntryKey.copyOfRange(0, 16)
                        val expectedAligned = align16(entry.fileSize)
                        val actualSize = SaveFileIdentity.read(srcFile).sizeBytes
                        checkSave(actualSize == expectedAligned, SaveErrorCode.INTEGRITY_FAILED)
                        createNew(destFile) { out ->
                            Files.newInputStream(srcFile.toPath(), NOFOLLOW_LINKS).use { input ->
                                decryptCounterMaskedStream(input, out, fileKey16, entry.fileSize, cancel) { delta ->
                                    bytesDone += delta
                                    progress?.onProgress(bytesDone, totalBytes)
                                }
                            }
                        }
                    } finally {
                        sfid.fill(0)
                        entryHashKey?.fill(0)
                        entryIv16?.fill(0)
                        decEntryKey?.fill(0)
                        fileKey16?.fill(0)
                    }
                } else {
                    val size = SaveFileIdentity.read(srcFile).sizeBytes
                    createNew(destFile) { out ->
                        Files.newInputStream(srcFile.toPath(), NOFOLLOW_LINKS).use { input ->
                            copyStream(input, out, size, cancel) { delta ->
                                bytesDone += delta
                                progress?.onProgress(bytesDone, totalBytes)
                            }
                        }
                    }
                }
            }
            copyAuxiliarySubtreeToDest(
                dstRoot = dstRoot,
                plan = sourcePlan,
                cancel = cancel,
            ) { delta ->
                bytesDone += delta
                progress?.onProgress(bytesDone, totalBytes)
            }
        } finally {
            syscon.fill(0)
            entryPad?.fill(0)
        }
    }

    fun encryptAndUpdatePfd(
        sourceDir: File,
        destDir: File,
        keys: PfdKeyMaterial,
        secureFileId16: ByteArray? = null,
        protectedFileNames: Set<String>? = null,
        version: Int? = null,
        progress: SaveProgressListener? = null,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        if (secureFileId16 != null) checkSave(secureFileId16.size == 16, SaveErrorCode.INVALID_INPUT)
        val existingPfdFile = findDirectRegularFileCaseAware(sourceDir, PFD_FILE_NAME)
        val existingPfdBytes = existingPfdFile?.let { readBoundedBytes(it, PFD_FILE_BYTES) }
        val existingInspection = existingPfdBytes?.let(::inspect)
        val targetVersion = version ?: existingInspection?.version ?: 4
        checkSave(targetVersion in 3..4, SaveErrorCode.INVALID_INPUT)
        val resolvedProtected = protectedFileNames
            ?: existingInspection?.activeEntries?.filter { it.isProtected }?.mapTo(LinkedHashSet()) { it.fileName }
            ?: emptySet()
        val sfoDirHint = readSavedataDirectoryHintOrNull(sourceDir)
        writeSignedDirectory(
            sourceDir = sourceDir,
            destDir = destDir,
            keys = keys,
            sourceSecureFileId16 = secureFileId16,
            targetSecureFileId16 = secureFileId16,
            protectedFileNames = resolvedProtected,
            sourceIsEncrypted = false,
            existingPfdBytes = existingPfdBytes,
            pfdOutputFileName = existingPfdFile?.name ?: PFD_FILE_NAME,
            sfoOverrideBytes = null,
            idpsOverride16 = null,
            targetDirNameForLookup = destDir.name,
            sourceSavedataDirectory = sfoDirHint,
            targetSavedataDirectory = sfoDirHint,
            version = targetVersion,
            progress = progress,
            cancel = cancel,
        )
    }

    fun unlockCopyProtection(
        sourceDir: File,
        destDir: File,
        keys: PfdKeyMaterial,
        secureFileId16: ByteArray? = null,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        val sfoFile = findDirectRegularFileCaseAware(sourceDir, SFO_FILE_NAME)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val doc = SaveSfoDocument.parse(readBoundedBytes(sfoFile, 1_048_576))
        val sfoDirHint = doc.savedataDirectory?.takeIf { it.isNotBlank() }
        if (doc.attribute != null) {
            doc.setCopyProtected(false)
        }
        val existingPfdFile = findDirectRegularFileCaseAware(sourceDir, PFD_FILE_NAME)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val existingPfd = readBoundedBytes(existingPfdFile, PFD_FILE_BYTES)
        val inspection = inspect(existingPfd)
        writeSignedDirectory(
            sourceDir = sourceDir,
            destDir = destDir,
            keys = keys,
            sourceSecureFileId16 = secureFileId16,
            targetSecureFileId16 = secureFileId16,
            protectedFileNames = inspection.activeEntries.filter { it.isProtected }.mapTo(LinkedHashSet()) { it.fileName },
            sourceIsEncrypted = true,
            existingPfdBytes = existingPfd,
            pfdOutputFileName = existingPfdFile.name,
            sfoOverrideBytes = doc.toBytes(),
            idpsOverride16 = null,
            targetDirNameForLookup = sourceDir.name,
            sourceSavedataDirectory = sfoDirHint,
            targetSavedataDirectory = sfoDirHint,
            version = inspection.version,
            progress = null,
            cancel = cancel,
        )
    }

    fun resignSave(
        sourceDir: File,
        destDir: File,
        profile: SaveOwnerProfile,
        keys: PfdKeyMaterial,
        secureFileId16: ByteArray? = null,
        unlockCopyProtection: Boolean = false,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        val sfoFile = findDirectRegularFileCaseAware(sourceDir, SFO_FILE_NAME)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val doc = SaveSfoDocument.parse(readBoundedBytes(sfoFile, 1_048_576))
        val sfoDirHint = doc.savedataDirectory?.takeIf { it.isNotBlank() }
        doc.applyOwnerProfile(profile)
        if (unlockCopyProtection && doc.attribute != null) {
            doc.setCopyProtected(false)
        }
        val existingPfdFile = findDirectRegularFileCaseAware(sourceDir, PFD_FILE_NAME)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val existingPfd = readBoundedBytes(existingPfdFile, PFD_FILE_BYTES)
        val inspection = inspect(existingPfd)
        val profileIdps = profile.idps
        try {
            writeSignedDirectory(
                sourceDir = sourceDir,
                destDir = destDir,
                keys = keys,
                sourceSecureFileId16 = secureFileId16,
                targetSecureFileId16 = secureFileId16,
                protectedFileNames = inspection.activeEntries.filter { it.isProtected }.mapTo(LinkedHashSet()) { it.fileName },
                sourceIsEncrypted = true,
                existingPfdBytes = existingPfd,
                pfdOutputFileName = existingPfdFile.name,
                sfoOverrideBytes = doc.toBytes(),
                idpsOverride16 = profileIdps,
                targetDirNameForLookup = sourceDir.name,
                sourceSavedataDirectory = sfoDirHint,
                targetSavedataDirectory = sfoDirHint,
                version = inspection.version,
                progress = null,
                cancel = cancel,
            )
        } finally {
            profileIdps?.fill(0)
        }
    }

    fun reRegionSave(
        sourceDir: File,
        destDir: File,
        newSavedataDirectory: String,
        keys: PfdKeyMaterial,
        newTitle: String? = null,
        profile: SaveOwnerProfile? = null,
        sourceSecureFileId16: ByteArray? = null,
        targetSecureFileId16: ByteArray? = null,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        val sfoFile = findDirectRegularFileCaseAware(sourceDir, SFO_FILE_NAME)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val doc = SaveSfoDocument.parse(readBoundedBytes(sfoFile, 1_048_576))
        val oldSavedataDir = doc.savedataDirectory?.takeIf { it.isNotBlank() }
        doc.setSavedataDirectory(newSavedataDirectory)
        if (newTitle != null) doc.title = newTitle
        if (profile != null) doc.applyOwnerProfile(profile)

        val existingPfdFile = findDirectRegularFileCaseAware(sourceDir, PFD_FILE_NAME)
            ?: throw SaveKitException(SaveErrorCode.IO_ERROR)
        val existingPfd = readBoundedBytes(existingPfdFile, PFD_FILE_BYTES)
        val inspection = inspect(existingPfd)
        val profileIdps = profile?.idps
        try {
            writeSignedDirectory(
                sourceDir = sourceDir,
                destDir = destDir,
                keys = keys,
                sourceSecureFileId16 = sourceSecureFileId16,
                targetSecureFileId16 = targetSecureFileId16,
                protectedFileNames = inspection.activeEntries.filter { it.isProtected }.mapTo(LinkedHashSet()) { it.fileName },
                sourceIsEncrypted = true,
                existingPfdBytes = existingPfd,
                pfdOutputFileName = existingPfdFile.name,
                sfoOverrideBytes = doc.toBytes(),
                idpsOverride16 = profileIdps,
                targetDirNameForLookup = newSavedataDirectory,
                sourceSavedataDirectory = oldSavedataDir,
                targetSavedataDirectory = newSavedataDirectory,
                version = inspection.version,
                progress = null,
                cancel = cancel,
            )
        } finally {
            profileIdps?.fill(0)
        }
    }

    fun rebuildPfd(
        sourceDir: File,
        destDir: File,
        keys: PfdKeyMaterial,
        secureFileId16: ByteArray? = null,
        protectedFileNames: Set<String> = emptySet(),
        version: Int = 4,
        sourceAlreadyEncrypted: Boolean = false,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        checkSave(version in 3..4, SaveErrorCode.INVALID_INPUT)
        val existingPfdFile = findDirectRegularFileCaseAware(sourceDir, PFD_FILE_NAME)
        val existingBytes = existingPfdFile?.let { readBoundedBytes(it, PFD_FILE_BYTES) }
        val sfoDirHint = readSavedataDirectoryHintOrNull(sourceDir)
        writeSignedDirectory(
            sourceDir = sourceDir,
            destDir = destDir,
            keys = keys,
            sourceSecureFileId16 = secureFileId16,
            targetSecureFileId16 = secureFileId16,
            protectedFileNames = protectedFileNames,
            sourceIsEncrypted = sourceAlreadyEncrypted,
            existingPfdBytes = existingBytes,
            pfdOutputFileName = existingPfdFile?.name ?: PFD_FILE_NAME,
            sfoOverrideBytes = null,
            idpsOverride16 = null,
            targetDirNameForLookup = destDir.name,
            sourceSavedataDirectory = sfoDirHint,
            targetSavedataDirectory = sfoDirHint,
            version = version,
            progress = null,
            cancel = cancel,
        )
    }

    fun findSecureFileIdInElf(
        elfFile: File,
        pfdBytes: ByteArray,
        encryptedFile: File,
        keys: PfdKeyMaterial,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ): ByteArray? = io {
        val elfIdentity = SaveFileIdentity.read(elfFile)
        checkSave(elfIdentity.sizeBytes in 16L..(256L shl 20), SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val encIdentity = SaveFileIdentity.read(encryptedFile)
        checkSave(encIdentity.sizeBytes >= 16L && encIdentity.sizeBytes % 16L == 0L, SaveErrorCode.INVALID_FORMAT)

        val inspection = inspect(pfdBytes)
        val targetEntry = inspection.activeEntries.firstOrNull { it.fileName == encryptedFile.name && it.isProtected }
            ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        checkSave(encIdentity.sizeBytes == align16(targetEntry.fileSize), SaveErrorCode.INVALID_FORMAT)

        val entryPad = keys.entryPaddingConstants4 ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
        val syscon = keys.sysconManagerKey16
        val entryTableOffset = HASH_TABLE_OFFSET + 24 + inspection.capacity * 8
        val entryOffset = entryTableOffset + targetEntry.slotIndex * ENTRY_BYTES
        val encryptedEntryKey = pfdBytes.copyOfRange(entryOffset + ENTRY_KEY_OFFSET, entryOffset + ENTRY_KEY_OFFSET + ENTRY_KEY_BYTES)
        val expectedHash0 = pfdBytes.copyOfRange(entryOffset + ENTRY_HASHES_OFFSET, entryOffset + ENTRY_HASHES_OFFSET + HASH_BYTES)

        val candidate = ByteArray(16)
        val dhash = ByteArray(20)
        try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            val secretKey = SecretKeySpec(syscon, "AES")

            // Pass 1: streaming scan over all byte offsets with O(1) entry.key padding pre-filter.
            Files.newInputStream(elfFile.toPath(), NOFOLLOW_LINKS).use { stream ->
                val window = ByteArray(STREAM_BUFFER_BYTES + 15)
                var carry = 0
                var stepCount = 0
                while (true) {
                    cancel.check()
                    val read = stream.read(window, carry, STREAM_BUFFER_BYTES)
                    if (read <= 0) break
                    val limit = carry + read - 16
                    var i = 0
                    while (i <= limit) {
                        if ((++stepCount and 0x3FF) == 0) cancel.check()
                        if (!isTrivialBlock16(window, i)) {
                            window.copyInto(candidate, 0, i, i + 16)
                            deriveProtectedDhashKeyInto(candidate, entryPad, dhash)
                            cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(dhash, 0, 16))
                            val dec = cipher.doFinal(encryptedEntryKey)
                            val paddingClean = (48 until 64).all { dec[it] == 0.toByte() }
                            dec.fill(0)
                            if (paddingClean) {
                                val matches = MessageDigest.isEqual(hmacSha1File(dhash, encryptedFile), expectedHash0)
                                if (matches) return@io candidate.copyOf()
                            }
                        }
                        i++
                    }
                    val tail = minOf(15, carry + read)
                    window.copyInto(window, 0, carry + read - tail, carry + read)
                    carry = tail
                }
            }

            // Pass 2: 4-byte aligned fallback for non-zero-padded synthetic/custom entry keys on bounded ELFs.
            if (elfIdentity.sizeBytes <= (64L shl 20)) {
                Files.newInputStream(elfFile.toPath(), NOFOLLOW_LINKS).use { stream ->
                    val window = ByteArray(STREAM_BUFFER_BYTES + 16)
                    var carry = 0
                    var globalPos = 0L
                    var checks = 0
                    while (true) {
                        cancel.check()
                        val read = stream.read(window, carry, STREAM_BUFFER_BYTES)
                        if (read <= 0) break
                        val total = carry + read
                        var i = ((4 - (globalPos % 4).toInt()) % 4)
                        while (i <= total - 16) {
                            if ((++checks and 0xFF) == 0) cancel.check()
                            if (!isTrivialBlock16(window, i)) {
                                window.copyInto(candidate, 0, i, i + 16)
                                deriveProtectedDhashKeyInto(candidate, entryPad, dhash)
                                val matches = MessageDigest.isEqual(hmacSha1File(dhash, encryptedFile), expectedHash0)
                                if (matches) return@io candidate.copyOf()
                            }
                            i += 4
                        }
                        val tail = minOf(16, total)
                        window.copyInto(window, 0, total - tail, total)
                        globalPos += (total - tail)
                        carry = tail
                    }
                }
            }
            null
        } finally {
            candidate.fill(0)
            dhash.fill(0)
            syscon.fill(0)
            entryPad.fill(0)
        }
    }

    fun parseGamesConf(text: String, maxBytes: Int = DEFAULT_MAX_CONF_BYTES): Map<String, ByteArray> {
        checkSave(maxBytes > 0, SaveErrorCode.INVALID_INPUT)
        checkSave(
            text.length <= maxBytes && text.toByteArray(Charsets.UTF_8).size <= maxBytes,
            SaveErrorCode.SIZE_LIMIT_EXCEEDED,
        )
        val result = LinkedHashMap<String, ByteArray>()
        var sectionPrefixes: List<String> = emptyList()

        try {
            for (rawLine in text.lineSequence()) {
                val cleanLine = stripBom(rawLine).trim()
                if (cleanLine.isEmpty() || cleanLine.startsWith(';') || cleanLine.startsWith('#') || cleanLine.startsWith("//")) {
                    continue
                }
                if (cleanLine.startsWith('[') && cleanLine.endsWith(']')) {
                    val inside = cleanLine.substring(1, cleanLine.length - 1).trim()
                    sectionPrefixes = if (inside.isEmpty() || inside.startsWith(';') || inside.startsWith('#')) {
                        emptyList()
                    } else {
                        inside.split('/', ',')
                            .map { it.trim().uppercase() }
                            .filter(::isValidGamePrefix)
                    }
                    continue
                }
                val eq = cleanLine.indexOf('=')
                if (eq <= 0) continue
                val left = stripInlineComment(cleanLine.substring(0, eq)).trim()
                val right = stripInlineComment(cleanLine.substring(eq + 1)).trim()
                if (left.isEmpty() || right.isEmpty()) continue

                val leftUpper = left.uppercase()
                if (leftUpper == "SECURE_FILE_ID" || leftUpper.startsWith("SECURE_FILE_ID:")) {
                    val decoded = decodeHex16OrNull(right) ?: continue
                    val targetSpec = if (':' in leftUpper) leftUpper.substringAfter(':').trim() else "*"
                    try {
                        if (sectionPrefixes.isNotEmpty()) {
                            val isWildcard = targetSpec.isEmpty() || targetSpec == "*"
                            for (prefix in sectionPrefixes) {
                                if (isWildcard) {
                                    // Preserve first wildcard in file order.
                                    if (prefix !in result) {
                                        result[prefix] = decoded.copyOf()
                                    }
                                } else if (isValidFilePattern(targetSpec)) {
                                    val composite = "$prefix:$targetSpec"
                                    if (composite !in result) {
                                        result[composite] = decoded.copyOf()
                                    }
                                }
                            }
                        } else if (isValidGamePrefix(targetSpec)) {
                            if (targetSpec !in result) {
                                result[targetSpec] = decoded.copyOf()
                            }
                        }
                    } finally {
                        decoded.fill(0)
                    }
                } else if (leftUpper !in IGNORED_CONF_KEYS && isValidGamePrefix(leftUpper)) {
                    val decoded = decodeHex16OrNull(right) ?: continue
                    if (leftUpper !in result) {
                        result[leftUpper] = decoded
                    } else {
                        decoded.fill(0)
                    }
                }
            }
            checkSave(result.isNotEmpty(), SaveErrorCode.INVALID_FORMAT)
            return result
        } catch (t: Throwable) {
            result.values.forEach { it.fill(0) }
            result.clear()
            throw t
        }
    }

    fun extractCanonicalTitleId(dirOrTitle: String): String {
        val clean = dirOrTitle.trim().uppercase()
        if (clean.length >= 9 &&
            (0 until 4).all { clean[it] in 'A'..'Z' } &&
            (4 until 9).all { clean[it] in '0'..'9' }
        ) {
            return clean.substring(0, 9)
        }
        if (clean.length >= 10 &&
            (0 until 4).all { clean[it] in 'A'..'Z' } &&
            clean[4] == '-' &&
            (5 until 10).all { clean[it] in '0'..'9' }
        ) {
            return clean.substring(0, 4) + clean.substring(5, 10)
        }
        val beforeSep = clean.substringBefore('-').substringBefore('_')
        return if (beforeSep.length >= 4) beforeSep else clean
    }

    fun buildSecureFileIdLookupCandidates(
        folderName: String,
        savedataDirectory: String? = null,
        titleId: String? = null,
    ): List<String> {
        val out = LinkedHashSet<String>(6)
        fun addCandidate(raw: String?) {
            val trimmed = raw?.trim()?.uppercase().orEmpty()
            if (trimmed.isEmpty()) return
            out += trimmed
            val canonical = extractCanonicalTitleId(trimmed)
            if (canonical.isNotEmpty()) out += canonical
        }
        addCandidate(folderName)
        addCandidate(savedataDirectory)
        addCandidate(titleId)
        return out.toList()
    }

    fun resolveSecureFileId(
        folderName: String,
        savedataDirectory: String?,
        titleId: String?,
        fileName: String?,
        map: Map<String, ByteArray>,
    ): ByteArray? {
        if (map.isEmpty()) return null
        val candidates = buildSecureFileIdLookupCandidates(
            folderName = folderName,
            savedataDirectory = savedataDirectory,
            titleId = titleId,
        )
        for (candidate in candidates) {
            val resolved = resolveSingleCandidateSecureFileId(candidate, fileName, map)
            if (resolved != null) return resolved
        }
        return null
    }

    internal fun resolveSecureFileId(
        dirName: String,
        fileName: String?,
        map: Map<String, ByteArray>,
    ): ByteArray? = resolveSecureFileId(
        folderName = dirName,
        savedataDirectory = null,
        titleId = null,
        fileName = fileName,
        map = map,
    )

    private fun resolveSingleCandidateSecureFileId(
        dirName: String,
        fileName: String?,
        map: Map<String, ByteArray>,
    ): ByteArray? {
        val upperDir = dirName.trim().uppercase()
        if (upperDir.isEmpty() || map.isEmpty()) return null
        val upperFile = fileName?.trim()?.uppercase()

        if (!upperFile.isNullOrEmpty()) {
            var bestExactPrefixLen = -1
            var bestExactKey: ByteArray? = null
            var bestWildPrefixLen = -1
            var bestWildKey: ByteArray? = null
            for ((k, v) in map) {
                val colon = k.indexOf(':')
                if (colon <= 0) continue
                val prefix = k.substring(0, colon).uppercase()
                val specFile = k.substring(colon + 1).uppercase()
                if (!upperDir.startsWith(prefix)) continue
                val hasWildcard = '*' in specFile || '?' in specFile
                if (!hasWildcard) {
                    if (specFile == upperFile && prefix.length > bestExactPrefixLen) {
                        bestExactPrefixLen = prefix.length
                        bestExactKey = v
                    }
                } else if (wildcardMatchIgnoreCase(upperFile, specFile) && prefix.length > bestWildPrefixLen) {
                    bestWildPrefixLen = prefix.length
                    bestWildKey = v
                }
            }
            if (bestExactKey != null) return bestExactKey.copyOf()
            if (bestWildKey != null) return bestWildKey.copyOf()
        }

        var bestLen = -1
        var bestVal: ByteArray? = null
        for ((k, v) in map) {
            if (':' in k) continue
            val upperKey = k.uppercase()
            if (upperDir.startsWith(upperKey) && upperKey.length > bestLen) {
                bestLen = upperKey.length
                bestVal = v
            }
        }
        return bestVal?.copyOf()
    }

    private fun writeSignedDirectory(
        sourceDir: File,
        destDir: File,
        keys: PfdKeyMaterial,
        sourceSecureFileId16: ByteArray?,
        targetSecureFileId16: ByteArray?,
        protectedFileNames: Set<String>,
        sourceIsEncrypted: Boolean,
        existingPfdBytes: ByteArray? = null,
        pfdOutputFileName: String = PFD_FILE_NAME,
        sfoOverrideBytes: ByteArray?,
        idpsOverride16: ByteArray?,
        targetDirNameForLookup: String,
        sourceSavedataDirectory: String? = null,
        targetSavedataDirectory: String? = null,
        version: Int,
        progress: SaveProgressListener?,
        cancel: SaveCancellationToken,
    ) {
        val srcRoot = SavePathSafety.checked(sourceDir)
        checkSave(Files.isDirectory(srcRoot, NOFOLLOW_LINKS), SaveErrorCode.INVALID_INPUT)
        val sourcePlan = scanSourceDirectoryPlan(sourceDir, cancel)
        val dstRoot = prepareFreshOutputDirectory(srcRoot, destDir)

        val allRegularSourceFiles = sourcePlan.directRegularFiles
        val sourceFiles = allRegularSourceFiles
            .filter { !it.name.equals(PFD_FILE_NAME, ignoreCase = true) }
            .sortedWith(compareBy<File> { !it.name.equals(SFO_FILE_NAME, ignoreCase = true) }.thenBy { it.name })
        checkSave(
            sourceFiles.any { it.name.equals(SFO_FILE_NAME, ignoreCase = true) } || sfoOverrideBytes != null,
            SaveErrorCode.INVALID_INPUT,
        )
        checkSave(sourceFiles.size <= DEFAULT_NUM_RESERVED, SaveErrorCode.SIZE_LIMIT_EXCEEDED)

        val existingInspection = existingPfdBytes?.let(::inspect)
        val existingEntryMap = existingInspection?.activeEntries?.associateBy { it.fileName }.orEmpty()
        val existingEntryTableOffset = existingInspection?.let { HASH_TABLE_OFFSET + 24 + it.capacity * 8 } ?: 0

        val syscon = keys.sysconManagerKey16
        val keygen = keys.keygenKey20
        val sfoHashKey = keys.sfoHashKey20
        val discHashKey = keys.discHashKey20
        val consoleId = idpsOverride16?.copyOf() ?: keys.consoleId16
        val authId = keys.authId8
        val entryPad = keys.entryPaddingConstants4
        val rng = SecureRandom()

        data class BuiltFileRecord(
            val fileName: String,
            val logicalSize: Long,
            val isSfo: Boolean,
            val isProtected: Boolean,
            val encryptedEntryKey64: ByteArray,
            val hashes: Array<ByteArray>,
        )

        val builtRecords = ArrayList<BuiltFileRecord>(sourceFiles.size)
        val totalBytes = sourceFiles.sumOf { SaveFileIdentity.read(it).sizeBytes } +
            sourcePlan.auxRegularFiles.sumOf { it.identity.sizeBytes }
        var bytesDone = 0L

        try {
            for (srcFile in sourceFiles) {
                cancel.check()
                val rawName = srcFile.name
                val isSfo = rawName.equals(SFO_FILE_NAME, ignoreCase = true)
                val existingMatchedEntry = existingEntryMap[rawName]
                    ?: existingInspection?.activeEntries?.firstOrNull { it.fileName.equals(rawName, ignoreCase = true) }
                val name = when {
                    isSfo -> SFO_FILE_NAME
                    existingMatchedEntry != null -> existingMatchedEntry.fileName
                    else -> rawName
                }
                val destFile = SavePathSafety.resolve(dstRoot.toFile(), rawName)
                val isUnprotectedSystem = UNPROTECTED_SYSTEM_FILES.any { it.equals(name, ignoreCase = true) }
                val isProtected = !isSfo && !isUnprotectedSystem &&
                    protectedFileNames.any { it.equals(name, ignoreCase = true) || it.equals(rawName, ignoreCase = true) }

                if (isSfo) {
                    val sfoBytes = sfoOverrideBytes ?: readBoundedBytes(srcFile, 1_048_576)
                    createNew(destFile) { out -> out.write(sfoBytes) }
                    val existingSfoEntry = existingMatchedEntry
                    val sfoEntryKey64 = if (existingPfdBytes != null && existingSfoEntry != null) {
                        val off = existingEntryTableOffset + existingSfoEntry.slotIndex * ENTRY_BYTES + ENTRY_KEY_OFFSET
                        existingPfdBytes.copyOfRange(off, off + ENTRY_KEY_BYTES)
                    } else {
                        ByteArray(ENTRY_KEY_BYTES).also(rng::nextBytes)
                    }
                    val h0 = hmacSha1(sfoHashKey, sfoBytes)
                    val storedSfoH0 = existingSfoHashOrZero(existingPfdBytes, existingSfoEntry, existingEntryTableOffset, 0)
                    val sfoUnchanged = existingPfdBytes != null && existingSfoEntry != null && MessageDigest.isEqual(h0, storedSfoH0)
                    val h1 = consoleId?.let { hmacSha1(it, sfoBytes) }
                        ?: if (sfoUnchanged) {
                            existingSfoHashOrZero(existingPfdBytes, existingSfoEntry, existingEntryTableOffset, 1)
                        } else {
                            hmacSha1(ByteArray(16), sfoBytes)
                        }
                    val h2 = discHashKey?.let { hmacSha1(it, sfoBytes) }
                        ?: if (sfoUnchanged) {
                            existingSfoHashOrZero(existingPfdBytes, existingSfoEntry, existingEntryTableOffset, 2)
                        } else {
                            ByteArray(HASH_BYTES)
                        }
                    val h3 = authId?.let { hmacSha1(it, sfoBytes) }
                        ?: if (sfoUnchanged) {
                            existingSfoHashOrZero(existingPfdBytes, existingSfoEntry, existingEntryTableOffset, 3)
                        } else {
                            ByteArray(HASH_BYTES)
                        }
                    bytesDone += SaveFileIdentity.read(srcFile).sizeBytes
                    progress?.onProgress(bytesDone, totalBytes)
                    builtRecords.add(
                        BuiltFileRecord(
                            fileName = name,
                            logicalSize = sfoBytes.size.toLong(),
                            isSfo = true,
                            isProtected = false,
                            encryptedEntryKey64 = sfoEntryKey64,
                            hashes = arrayOf(h0, h1, h2, h3),
                        ),
                    )
                } else if (isProtected) {
                    val srcSfid = sourceSecureFileId16?.copyOf()
                        ?: keys.resolveSecureFileId(
                            dirName = sourceDir.name,
                            fileName = name,
                            savedataDirectory = sourceSavedataDirectory,
                        )
                    val dstSfid = targetSecureFileId16?.copyOf()
                        ?: keys.resolveSecureFileId(
                            dirName = targetDirNameForLookup,
                            fileName = name,
                            savedataDirectory = targetSavedataDirectory,
                        )
                        ?: srcSfid?.copyOf()

                    var plainEntryKey64 = ByteArray(ENTRY_KEY_BYTES)
                    var fileKey16 = ByteArray(16)
                    var dhash20: ByteArray? = null
                    var oldDhash20: ByteArray? = null
                    var oldIv16: ByteArray? = null
                    var newIv16: ByteArray? = null
                    try {
                        val existingEntry = existingMatchedEntry
                        val canPreserveWithoutTranscode = sourceIsEncrypted && existingPfdBytes != null && existingEntry != null && (
                            (srcSfid == null && dstSfid == null) ||
                                (srcSfid != null && dstSfid != null && MessageDigest.isEqual(srcSfid, dstSfid))
                            )
                        val logicalSize: Long

                        if (canPreserveWithoutTranscode) {
                            logicalSize = existingEntry!!.fileSize
                            val diskSize = SaveFileIdentity.read(srcFile).sizeBytes
                            checkSave(diskSize == align16(logicalSize), SaveErrorCode.INTEGRITY_FAILED)
                            createNew(destFile) { out ->
                                Files.newInputStream(srcFile.toPath(), NOFOLLOW_LINKS).use { input ->
                                    copyStream(input, out, diskSize, cancel) { delta ->
                                        bytesDone += delta
                                        progress?.onProgress(bytesDone, totalBytes)
                                    }
                                }
                            }
                            val off = existingEntryTableOffset + existingEntry.slotIndex * ENTRY_BYTES + ENTRY_KEY_OFFSET
                            val preservedEncEntryKey = existingPfdBytes!!.copyOfRange(off, off + ENTRY_KEY_BYTES)
                            val entryHashes = if (dstSfid != null && entryPad != null) {
                                dhash20 = deriveProtectedDhashKey(dstSfid, entryPad)
                                val h0 = hmacSha1File(dhash20, destFile)
                                arrayOf(h0, ByteArray(HASH_BYTES), ByteArray(HASH_BYTES), ByteArray(HASH_BYTES))
                            } else {
                                Array(4) { h ->
                                    existingSfoHashOrZero(existingPfdBytes, existingEntry, existingEntryTableOffset, h)
                                }
                            }
                            builtRecords.add(
                                BuiltFileRecord(
                                    fileName = name,
                                    logicalSize = logicalSize,
                                    isSfo = false,
                                    isProtected = true,
                                    encryptedEntryKey64 = preservedEncEntryKey,
                                    hashes = entryHashes,
                                ),
                            )
                        } else if (sourceIsEncrypted && existingPfdBytes != null && existingEntry != null) {
                            val pad4 = entryPad ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                            val oldSfid = srcSfid ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                            val newSfid = dstSfid ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                            logicalSize = existingEntry.fileSize
                            val off = existingEntryTableOffset + existingEntry.slotIndex * ENTRY_BYTES + ENTRY_KEY_OFFSET
                            oldDhash20 = deriveProtectedDhashKey(oldSfid, pad4)
                            oldIv16 = oldDhash20.copyOfRange(0, 16)
                            val oldDecKey = aesCbc(Cipher.DECRYPT_MODE, syscon, oldIv16, existingPfdBytes, off, ENTRY_KEY_BYTES)
                            val oldFileKey16 = oldDecKey.copyOfRange(0, 16)
                            rng.nextBytes(fileKey16)
                            fileKey16.copyInto(plainEntryKey64, 0)
                            dhash20 = deriveProtectedDhashKey(newSfid, pad4)
                            newIv16 = dhash20.copyOfRange(0, 16)
                            val newEncEntryKey = aesCbc(Cipher.ENCRYPT_MODE, syscon, newIv16, plainEntryKey64, 0, ENTRY_KEY_BYTES)
                            try {
                                createNew(destFile) { out ->
                                    Files.newInputStream(srcFile.toPath(), NOFOLLOW_LINKS).use { input ->
                                        reEncryptCounterMaskedStream(input, out, oldFileKey16, fileKey16, logicalSize, cancel) { delta ->
                                            bytesDone += delta
                                            progress?.onProgress(bytesDone, totalBytes)
                                        }
                                    }
                                }
                            } finally {
                                oldDecKey.fill(0)
                                oldFileKey16.fill(0)
                            }
                            val h0 = hmacSha1File(dhash20, destFile)
                            builtRecords.add(
                                BuiltFileRecord(
                                    fileName = name,
                                    logicalSize = logicalSize,
                                    isSfo = false,
                                    isProtected = true,
                                    encryptedEntryKey64 = newEncEntryKey,
                                    hashes = arrayOf(h0, ByteArray(HASH_BYTES), ByteArray(HASH_BYTES), ByteArray(HASH_BYTES)),
                                ),
                            )
                        } else {
                            val pad4 = entryPad ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                            val newSfid = dstSfid ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                            logicalSize = SaveFileIdentity.read(srcFile).sizeBytes
                            rng.nextBytes(fileKey16)
                            fileKey16.copyInto(plainEntryKey64, 0)
                            dhash20 = deriveProtectedDhashKey(newSfid, pad4)
                            newIv16 = dhash20.copyOfRange(0, 16)
                            val newEncEntryKey = aesCbc(Cipher.ENCRYPT_MODE, syscon, newIv16, plainEntryKey64, 0, ENTRY_KEY_BYTES)
                            createNew(destFile) { out ->
                                Files.newInputStream(srcFile.toPath(), NOFOLLOW_LINKS).use { input ->
                                    encryptCounterMaskedStream(input, out, fileKey16, logicalSize, cancel) { delta ->
                                        bytesDone += delta
                                        progress?.onProgress(bytesDone, totalBytes)
                                    }
                                }
                            }
                            val h0 = hmacSha1File(dhash20, destFile)
                            builtRecords.add(
                                BuiltFileRecord(
                                    fileName = name,
                                    logicalSize = logicalSize,
                                    isSfo = false,
                                    isProtected = true,
                                    encryptedEntryKey64 = newEncEntryKey,
                                    hashes = arrayOf(h0, ByteArray(HASH_BYTES), ByteArray(HASH_BYTES), ByteArray(HASH_BYTES)),
                                ),
                            )
                        }
                    } finally {
                        srcSfid?.fill(0)
                        dstSfid?.fill(0)
                        plainEntryKey64.fill(0)
                        fileKey16.fill(0)
                        oldDhash20?.fill(0)
                        oldIv16?.fill(0)
                        dhash20?.fill(0)
                        newIv16?.fill(0)
                    }
                } else {
                    val size = SaveFileIdentity.read(srcFile).sizeBytes
                    createNew(destFile) { out ->
                        Files.newInputStream(srcFile.toPath(), NOFOLLOW_LINKS).use { input ->
                            copyStream(input, out, size, cancel) { delta ->
                                bytesDone += delta
                                progress?.onProgress(bytesDone, totalBytes)
                            }
                        }
                    }
                    val existingEntry = existingMatchedEntry
                    if (existingEntry != null) {
                        val h0 = discHashKey?.let { hmacSha1File(it, destFile) }
                            ?: existingSfoHashOrZero(existingPfdBytes, existingEntry, existingEntryTableOffset, 0)
                        builtRecords.add(
                            BuiltFileRecord(
                                fileName = name,
                                logicalSize = size,
                                isSfo = false,
                                isProtected = false,
                                encryptedEntryKey64 = ByteArray(ENTRY_KEY_BYTES),
                                hashes = arrayOf(h0, ByteArray(HASH_BYTES), ByteArray(HASH_BYTES), ByteArray(HASH_BYTES)),
                            ),
                        )
                    }
                }
            }

            val capacity = existingInspection?.capacity ?: DEFAULT_CAPACITY
            val numReserved = existingInspection?.numReserved ?: DEFAULT_NUM_RESERVED
            checkSave(builtRecords.size <= numReserved, SaveErrorCode.SIZE_LIMIT_EXCEEDED)

            val pfdOut = ByteArray(PFD_FILE_BYTES)
            val buf = ByteBuffer.wrap(pfdOut).order(BIG_ENDIAN)
            buf.putLong(0x00, PFD_MAGIC_BE)
            buf.putLong(0x08, version.toLong())

            val headerKey16 = ByteArray(HEADER_KEY_BYTES).also(rng::nextBytes)
            val rawHashKey20 = ByteArray(HASH_BYTES).also(rng::nextBytes)
            val realHashKey20 = if (version == 4) hmacSha1(keygen, rawHashKey20) else rawHashKey20.copyOf()

            try {
                headerKey16.copyInto(pfdOut, HEADER_KEY_OFFSET)
                buf.putLong(HASH_TABLE_OFFSET, capacity.toLong())
                buf.putLong(HASH_TABLE_OFFSET + 8, numReserved.toLong())
                buf.putLong(HASH_TABLE_OFFSET + 16, builtRecords.size.toLong())

                val bucketChains = Array(capacity) { mutableListOf<Int>() }
                builtRecords.forEachIndexed { slotIdx, rec ->
                    val b = computeBucketIndex(rec.fileName, capacity)
                    bucketChains[b].add(slotIdx)
                }

                val entryTableOffset = HASH_TABLE_OFFSET + 24 + capacity * 8
                val sigTableOffset = entryTableOffset + numReserved * ENTRY_BYTES
                for (b in 0 until capacity) {
                    val chain = bucketChains[b]
                    val head = if (chain.isEmpty()) numReserved else chain.first()
                    buf.putLong(HASH_TABLE_OFFSET + 24 + b * 8, head.toLong())
                    for (idxInChain in chain.indices) {
                        val slot = chain[idxInChain]
                        val next = if (idxInChain + 1 < chain.size) chain[idxInChain + 1] else numReserved
                        buf.putLong(entryTableOffset + slot * ENTRY_BYTES, next.toLong())
                    }
                }
                builtRecords.forEachIndexed { slotIdx, rec ->
                    val pos = entryTableOffset + slotIdx * ENTRY_BYTES
                    val nameBytes = rec.fileName.toByteArray(Charsets.US_ASCII)
                    checkSave(nameBytes.size < ENTRY_FILE_NAME_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    nameBytes.copyInto(pfdOut, pos + ENTRY_FILE_NAME_OFFSET)
                    rec.encryptedEntryKey64.copyInto(pfdOut, pos + ENTRY_KEY_OFFSET)
                    for (h in 0..3) {
                        rec.hashes[h].copyInto(pfdOut, pos + ENTRY_HASHES_OFFSET + h * HASH_BYTES)
                    }
                    buf.putLong(pos + ENTRY_FILE_SIZE_OFFSET, rec.logicalSize)
                }

                val defaultBucketHash = hmacSha1(realHashKey20, ByteArray(0))
                for (b in 0 until capacity) {
                    val head = if (bucketChains[b].isEmpty()) numReserved else bucketChains[b].first()
                    val bHash = if (head < numReserved) {
                        computeBucketHmac(pfdOut, entryTableOffset, numReserved, head, realHashKey20)
                    } else {
                        defaultBucketHash
                    }
                    bHash.copyInto(pfdOut, sigTableOffset + b * HASH_BYTES)
                }

                val hashTableLen = 24 + capacity * 8
                val sigTableLen = capacity * HASH_BYTES
                val topHash = hmacSha1(realHashKey20, pfdOut, HASH_TABLE_OFFSET, hashTableLen)
                val bottomHash = hmacSha1(realHashKey20, pfdOut, sigTableOffset, sigTableLen)

                val plainSig64 = ByteArray(SIGNATURE_BYTES)
                try {
                    bottomHash.copyInto(plainSig64, 0)
                    topHash.copyInto(plainSig64, 20)
                    rawHashKey20.copyInto(plainSig64, 40)
                    val encSig64 = aesCbc(Cipher.ENCRYPT_MODE, syscon, headerKey16, plainSig64, 0, SIGNATURE_BYTES)
                    encSig64.copyInto(pfdOut, SIGNATURE_OFFSET)
                } finally {
                    plainSig64.fill(0)
                }

                val safePfdOutName = pfdOutputFileName
                    .takeIf { it.equals(PFD_FILE_NAME, ignoreCase = true) }
                    ?: PFD_FILE_NAME
                val destPfdFile = SavePathSafety.resolve(dstRoot.toFile(), safePfdOutName)
                createNew(destPfdFile) { out -> out.write(pfdOut) }

                copyAuxiliarySubtreeToDest(
                    dstRoot = dstRoot,
                    plan = sourcePlan,
                    cancel = cancel,
                ) { delta ->
                    bytesDone += delta
                    progress?.onProgress(bytesDone, totalBytes)
                }
            } finally {
                headerKey16.fill(0)
                rawHashKey20.fill(0)
                realHashKey20.fill(0)
            }
        } finally {
            syscon.fill(0)
            keygen.fill(0)
            sfoHashKey.fill(0)
            discHashKey?.fill(0)
            consoleId?.fill(0)
            authId?.fill(0)
            entryPad?.fill(0)
        }
    }

    private fun prepareFreshOutputDirectory(srcRoot: java.nio.file.Path, destDir: File): java.nio.file.Path {
        val dstPath = SavePathSafety.checked(destDir)
        checkSave(
            dstPath != srcRoot && !dstPath.startsWith(srcRoot) && !srcRoot.startsWith(dstPath),
            SaveErrorCode.INVALID_INPUT,
        )
        if (Files.exists(dstPath, NOFOLLOW_LINKS)) {
            checkSave(Files.isDirectory(dstPath, NOFOLLOW_LINKS), SaveErrorCode.FILE_EXISTS)
            Files.newDirectoryStream(dstPath).use { stream ->
                checkSave(!stream.iterator().hasNext(), SaveErrorCode.FILE_EXISTS)
            }
        } else {
            Files.createDirectories(dstPath)
        }
        return dstPath
    }

    fun findDirectRegularFileCaseAware(dir: File, expectedName: String): File? = io {
        SavePathSafety.validateRelative(expectedName)
        val root = SavePathSafety.checked(dir)
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return@io null
        val matches = ArrayList<File>(2)
        var seenEntries = 0
        Files.newDirectoryStream(root).use { stream ->
            for (p in stream) {
                checkSave(++seenEntries <= MAX_AUX_ENTRIES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                checkSave(!Files.isSymbolicLink(p), SaveErrorCode.SYMLINK_REJECTED)
                val fname = p.fileName?.toString() ?: continue
                if (fname.equals(expectedName, ignoreCase = true)) {
                    checkSave(Files.isRegularFile(p, NOFOLLOW_LINKS), SaveErrorCode.INVALID_FORMAT)
                    matches.add(p.toFile())
                }
            }
        }
        checkSave(matches.size <= 1, SaveErrorCode.INVALID_FORMAT)
        matches.firstOrNull { it.name == expectedName } ?: matches.singleOrNull()
    }

    private fun readSavedataDirectoryHintOrNull(dir: File): String? = runCatching {
        val sfoFile = findDirectRegularFileCaseAware(dir, SFO_FILE_NAME) ?: return@runCatching null
        val sfoBytes = readBoundedBytes(sfoFile, 1_048_576)
        SaveSfoDocument.parse(sfoBytes).savedataDirectory?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun readExactOrInvalidFormat(input: InputStream, dest: ByteArray, offset: Int, length: Int) {
        var got = 0
        while (got < length) {
            val n = input.read(dest, offset + got, length - got)
            checkSave(n > 0, SaveErrorCode.INVALID_FORMAT)
            got += n
        }
    }

    private fun verifyRemainingStreamExactBytes(input: InputStream, expectedRemaining: Int) {
        checkSave(expectedRemaining >= 0, SaveErrorCode.INVALID_FORMAT)
        val scratch = ByteArray(4096)
        var remaining = expectedRemaining
        while (remaining > 0) {
            val toRead = minOf(remaining, scratch.size)
            val n = input.read(scratch, 0, toRead)
            checkSave(n > 0, SaveErrorCode.INVALID_FORMAT)
            remaining -= n
        }
        checkSave(input.read() == -1, SaveErrorCode.INVALID_FORMAT)
    }

    private data class AuxRegularFileSpec(
        val relPath: String,
        val srcFile: File,
        val identity: SaveFileIdentity,
    )

    private data class SourceDirectoryPlan(
        val directRegularFiles: List<File>,
        val auxDirRelPaths: List<String>,
        val auxRegularFiles: List<AuxRegularFileSpec>,
    )

    private fun scanSourceDirectoryPlan(
        sourceDir: File,
        cancel: SaveCancellationToken,
    ): SourceDirectoryPlan {
        val root = SavePathSafety.checked(sourceDir)
        checkSave(Files.isDirectory(root, NOFOLLOW_LINKS), SaveErrorCode.INVALID_INPUT)
        val directFiles = ArrayList<File>()
        val directAuxDirs = ArrayList<Path>()
        val seenRootUpper = HashSet<String>()
        var totalEntries = 0

        Files.newDirectoryStream(root).use { stream ->
            for (p in stream) {
                cancel.check()
                checkSave(++totalEntries <= MAX_AUX_ENTRIES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                checkSave(!Files.isSymbolicLink(p), SaveErrorCode.SYMLINK_REJECTED)
                val childName = p.fileName?.toString() ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                SavePathSafety.validateRelative(childName)
                checkSave(seenRootUpper.add(childName.uppercase()), SaveErrorCode.INVALID_FORMAT)
                when {
                    Files.isRegularFile(p, NOFOLLOW_LINKS) -> directFiles.add(p.toFile())
                    Files.isDirectory(p, NOFOLLOW_LINKS) -> {
                        checkSave(
                            !childName.equals(PFD_FILE_NAME, ignoreCase = true) &&
                                !childName.equals(SFO_FILE_NAME, ignoreCase = true),
                            SaveErrorCode.INVALID_FORMAT,
                        )
                        directAuxDirs.add(p)
                    }
                    else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                }
            }
        }
        directFiles.sortBy { it.name }
        directAuxDirs.sortBy { it.fileName?.toString().orEmpty() }

        val auxDirRelPaths = ArrayList<String>()
        val auxRegularFiles = ArrayList<AuxRegularFileSpec>()

        fun walkAuxDir(dirPath: Path, relPrefix: String, segmentDepth: Int) {
            cancel.check()
            checkSave(segmentDepth <= MAX_AUX_TREE_DEPTH, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            SavePathSafety.validateRelative(relPrefix)
            auxDirRelPaths.add(relPrefix)

            val children = ArrayList<Path>()
            Files.newDirectoryStream(dirPath).use { subStream ->
                for (child in subStream) {
                    cancel.check()
                    val childDepth = segmentDepth + 1
                    checkSave(childDepth <= MAX_AUX_TREE_DEPTH, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    checkSave(++totalEntries <= MAX_AUX_ENTRIES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    checkSave(!Files.isSymbolicLink(child), SaveErrorCode.SYMLINK_REJECTED)
                    children.add(child)
                }
            }
            children.sortBy { it.fileName?.toString().orEmpty() }

            val seenSiblingUpper = HashSet<String>(children.size)
            for (child in children) {
                cancel.check()
                val cname = child.fileName?.toString() ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                val childRel = "$relPrefix/$cname"
                val childDepth = segmentDepth + 1
                SavePathSafety.validateRelative(childRel)
                checkSave(seenSiblingUpper.add(cname.uppercase()), SaveErrorCode.INVALID_FORMAT)
                when {
                    Files.isDirectory(child, NOFOLLOW_LINKS) -> walkAuxDir(child, childRel, childDepth)
                    Files.isRegularFile(child, NOFOLLOW_LINKS) -> {
                        val cf = child.toFile()
                        auxRegularFiles.add(AuxRegularFileSpec(childRel, cf, SaveFileIdentity.read(cf)))
                    }
                    else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                }
            }
        }

        for (auxDir in directAuxDirs) {
            val dirName = auxDir.fileName?.toString() ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            walkAuxDir(auxDir, dirName, segmentDepth = 1)
        }

        return SourceDirectoryPlan(
            directRegularFiles = directFiles,
            auxDirRelPaths = auxDirRelPaths,
            auxRegularFiles = auxRegularFiles,
        )
    }

    private fun copyAuxiliarySubtreeToDest(
        dstRoot: Path,
        plan: SourceDirectoryPlan,
        cancel: SaveCancellationToken,
        onChunk: (Long) -> Unit,
    ) {
        val dstRootFile = dstRoot.toFile()
        for (dirRel in plan.auxDirRelPaths) {
            cancel.check()
            val destAuxDir = SavePathSafety.resolve(dstRootFile, dirRel).toPath()
            checkSave(!Files.isSymbolicLink(destAuxDir), SaveErrorCode.SYMLINK_REJECTED)
            Files.createDirectories(destAuxDir)
        }
        for (aux in plan.auxRegularFiles) {
            cancel.check()
            val destAuxFile = SavePathSafety.resolve(dstRootFile, aux.relPath)
            val parentPath = destAuxFile.toPath().parent
            if (parentPath != null) {
                checkSave(!Files.isSymbolicLink(parentPath), SaveErrorCode.SYMLINK_REJECTED)
                Files.createDirectories(parentPath)
            }
            createNew(destAuxFile) { out ->
                Files.newInputStream(aux.srcFile.toPath(), NOFOLLOW_LINKS).use { input ->
                    copyStream(input, out, aux.identity.sizeBytes, cancel, onChunk)
                }
            }
            checkSave(SaveFileIdentity.read(aux.srcFile) == aux.identity, SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
    }

    private fun existingSfoHashOrZero(
        existingPfd: ByteArray?,
        existingEntry: PfdEntryInfo?,
        entryTableOffset: Int,
        hashIdx: Int,
    ): ByteArray {
        if (existingPfd == null || existingEntry == null) return ByteArray(HASH_BYTES)
        val pos = entryTableOffset + existingEntry.slotIndex * ENTRY_BYTES + ENTRY_HASHES_OFFSET + hashIdx * HASH_BYTES
        return existingPfd.copyOfRange(pos, pos + HASH_BYTES)
    }

    internal fun computeBucketIndex(fileName: String, capacity: Int): Int {
        var hash = 0UL
        for (b in fileName.toByteArray(Charsets.US_ASCII)) {
            hash = (hash shl 5) - hash + (b.toInt() and 0xFF).toULong()
        }
        return (hash % capacity.toULong()).toInt()
    }

    private fun computeBucketHmac(
        pfdBytes: ByteArray,
        entryTableOffset: Int,
        numReserved: Int,
        headSlot: Int,
        realHashKey20: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(realHashKey20, "HmacSHA1"))
        var cur = headSlot
        val visited = HashSet<Int>()
        val buf = ByteBuffer.wrap(pfdBytes).order(BIG_ENDIAN)
        while (cur < numReserved) {
            checkSave(visited.add(cur), SaveErrorCode.CORRUPT_HEADER)
            val pos = entryTableOffset + cur * ENTRY_BYTES
            // Bytes +0x08..0x48 (65 B file_name), skipping additional_index (+0x00..0x07) and __padding_0 (+0x49..0x4F)
            mac.update(pfdBytes, pos + ENTRY_FILE_NAME_OFFSET, ENTRY_FILE_NAME_BYTES)
            // Bytes +0x50..0x10F (64 B key + 80 B file_hashes + 40 B __padding_1 + 8 B file_size = 192 B)
            mac.update(
                pfdBytes,
                pos + ENTRY_KEY_OFFSET,
                ENTRY_BYTES - ENTRY_KEY_OFFSET,
            )
            cur = buf.getLong(pos).toInt()
        }
        return mac.doFinal()
    }

    internal fun deriveProtectedDhashKey(secureFileId16: ByteArray, pad4: ByteArray): ByteArray {
        val out = ByteArray(20)
        deriveProtectedDhashKeyInto(secureFileId16, pad4, out)
        return out
    }

    private fun deriveProtectedDhashKeyInto(secureFileId16: ByteArray, pad4: ByteArray, out: ByteArray) {
        var j = 0
        for (i in 0 until 20) {
            out[i] = when (i) {
                1 -> pad4[0]
                2 -> pad4[1]
                5 -> pad4[2]
                8 -> pad4[3]
                else -> secureFileId16[j++]
            }
        }
    }

    private fun wildcardMatchIgnoreCase(text: String, pattern: String): Boolean {
        var ti = 0
        var pi = 0
        var starIdx = -1
        var matchIdx = 0
        while (ti < text.length) {
            if (pi < pattern.length && (pattern[pi] == '?' || pattern[pi].equals(text[ti], ignoreCase = true))) {
                ti++
                pi++
            } else if (pi < pattern.length && pattern[pi] == '*') {
                starIdx = pi++
                matchIdx = ti
            } else if (starIdx != -1) {
                pi = starIdx + 1
                ti = ++matchIdx
            } else {
                return false
            }
        }
        while (pi < pattern.length && pattern[pi] == '*') pi++
        return pi == pattern.length
    }

    private fun detectUnlockSavedataMutation(sfoBytes: ByteArray): Boolean {
        val doc = runCatching { SaveSfoDocument.parse(sfoBytes) }.getOrNull() ?: return false
        val accountZeroed = doc.accountIdAsciiHex == null || doc.accountIdAsciiHex!!.all { it == '0' }
        val attributeZeroed = (doc.attribute ?: 0u) == 0u
        val psid = doc.paramsPsid
        val psidZeroed = try {
            psid == null || psid.all { it == 0.toByte() }
        } finally {
            psid?.fill(0)
        }
        val paramsZeroed = !doc.hasParamsBlock || (
            (doc.paramsUserId1 ?: 0u) == 0u &&
                (doc.paramsUserId2 ?: 0u) == 0u &&
                doc.paramsAccountIdAsciiHex == null &&
                psidZeroed
            )
        return accountZeroed && attributeZeroed && paramsZeroed
    }

    private fun encryptCounterMaskedStream(
        input: InputStream,
        output: OutputStream,
        fileKey16: ByteArray,
        logicalSize: Long,
        cancel: SaveCancellationToken,
        onChunk: (Long) -> Unit,
    ) {
        val ecbEnc = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(fileKey16, "AES"))
        }
        val readBuf = ByteArray(STREAM_BUFFER_BYTES)
        val outBuf = ByteArray(STREAM_BUFFER_BYTES)
        val ctrBlock = ByteArray(16)
        val maskBlock = ByteArray(16)
        val workBlock = ByteArray(16)
        var ctrBuf = ByteBuffer.wrap(ctrBlock).order(BIG_ENDIAN)
        var blockIndex = 0L
        var remaining = logicalSize

        try {
            while (remaining > 0L) {
                cancel.check()
                val toRead = minOf(remaining, STREAM_BUFFER_BYTES.toLong()).toInt()
                var got = 0
                while (got < toRead) {
                    val n = input.read(readBuf, got, toRead - got)
                    checkSave(n > 0, SaveErrorCode.IO_ERROR)
                    got += n
                }
                val alignedChunk = align16(got.toLong()).toInt()
                if (alignedChunk > got) {
                    readBuf.fill(0, got, alignedChunk)
                }
                var off = 0
                while (off < alignedChunk) {
                    ctrBuf.putLong(0, blockIndex++)
                    ecbEnc.doFinal(ctrBlock, 0, 16, maskBlock, 0)
                    for (b in 0 until 16) {
                        workBlock[b] = (readBuf[off + b].toInt() xor maskBlock[b].toInt()).toByte()
                    }
                    ecbEnc.doFinal(workBlock, 0, 16, outBuf, off)
                    off += 16
                }
                output.write(outBuf, 0, alignedChunk)
                remaining -= got
                onChunk(got.toLong())
            }
            checkSave(input.read() == -1, SaveErrorCode.FILE_IDENTITY_MISMATCH)
        } finally {
            readBuf.fill(0)
            outBuf.fill(0)
            ctrBlock.fill(0)
            maskBlock.fill(0)
            workBlock.fill(0)
        }
    }

    private fun decryptCounterMaskedStream(
        input: InputStream,
        output: OutputStream,
        fileKey16: ByteArray,
        logicalSize: Long,
        cancel: SaveCancellationToken,
        onChunk: (Long) -> Unit,
    ) {
        val secretKey = SecretKeySpec(fileKey16, "AES")
        val ecbEnc = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secretKey) }
        val ecbDec = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, secretKey) }
        val readBuf = ByteArray(STREAM_BUFFER_BYTES)
        val outBuf = ByteArray(STREAM_BUFFER_BYTES)
        val ctrBlock = ByteArray(16)
        val maskBlock = ByteArray(16)
        val decBlock = ByteArray(16)
        val ctrBuf = ByteBuffer.wrap(ctrBlock).order(BIG_ENDIAN)
        var blockIndex = 0L
        var diskRemaining = align16(logicalSize)
        var logicalRemaining = logicalSize

        try {
            while (diskRemaining > 0L) {
                cancel.check()
                val toRead = minOf(diskRemaining, STREAM_BUFFER_BYTES.toLong()).toInt()
                var got = 0
                while (got < toRead) {
                    val n = input.read(readBuf, got, toRead - got)
                    checkSave(n > 0, SaveErrorCode.IO_ERROR)
                    got += n
                }
                var off = 0
                while (off < got) {
                    ctrBuf.putLong(0, blockIndex++)
                    ecbEnc.doFinal(ctrBlock, 0, 16, maskBlock, 0)
                    ecbDec.doFinal(readBuf, off, 16, decBlock, 0)
                    for (b in 0 until 16) {
                        outBuf[off + b] = (decBlock[b].toInt() xor maskBlock[b].toInt()).toByte()
                    }
                    off += 16
                }
                val toWrite = minOf(logicalRemaining, got.toLong()).toInt()
                if (toWrite > 0) {
                    output.write(outBuf, 0, toWrite)
                    logicalRemaining -= toWrite
                }
                diskRemaining -= got
                onChunk(got.toLong())
            }
            checkSave(input.read() == -1, SaveErrorCode.FILE_IDENTITY_MISMATCH)
        } finally {
            readBuf.fill(0)
            outBuf.fill(0)
            ctrBlock.fill(0)
            maskBlock.fill(0)
            decBlock.fill(0)
        }
    }

    private fun reEncryptCounterMaskedStream(
        input: InputStream,
        output: OutputStream,
        oldFileKey16: ByteArray,
        newFileKey16: ByteArray,
        logicalSize: Long,
        cancel: SaveCancellationToken,
        onChunk: (Long) -> Unit,
    ) {
        val oldKey = SecretKeySpec(oldFileKey16, "AES")
        val newKey = SecretKeySpec(newFileKey16, "AES")
        val oldEcbEnc = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, oldKey) }
        val oldEcbDec = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, oldKey) }
        val newEcbEnc = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, newKey) }
        val readBuf = ByteArray(STREAM_BUFFER_BYTES)
        val outBuf = ByteArray(STREAM_BUFFER_BYTES)
        val ctrBlock = ByteArray(16)
        val maskBlock = ByteArray(16)
        val plainBlock = ByteArray(16)
        val ctrBuf = ByteBuffer.wrap(ctrBlock).order(BIG_ENDIAN)
        var blockIndex = 0L
        var diskRemaining = align16(logicalSize)
        var logicalRemaining = logicalSize

        try {
            while (diskRemaining > 0L) {
                cancel.check()
                val toRead = minOf(diskRemaining, STREAM_BUFFER_BYTES.toLong()).toInt()
                var got = 0
                while (got < toRead) {
                    val n = input.read(readBuf, got, toRead - got)
                    checkSave(n > 0, SaveErrorCode.IO_ERROR)
                    got += n
                }
                var off = 0
                while (off < got) {
                    ctrBuf.putLong(0, blockIndex++)
                    oldEcbEnc.doFinal(ctrBlock, 0, 16, maskBlock, 0)
                    oldEcbDec.doFinal(readBuf, off, 16, plainBlock, 0)
                    for (b in 0 until 16) {
                        plainBlock[b] = (plainBlock[b].toInt() xor maskBlock[b].toInt()).toByte()
                    }
                    val validBytes = minOf(16L, logicalRemaining).toInt()
                    if (validBytes < 16) plainBlock.fill(0, validBytes, 16)
                    logicalRemaining = maxOf(0L, logicalRemaining - validBytes)

                    newEcbEnc.doFinal(ctrBlock, 0, 16, maskBlock, 0)
                    for (b in 0 until 16) {
                        plainBlock[b] = (plainBlock[b].toInt() xor maskBlock[b].toInt()).toByte()
                    }
                    newEcbEnc.doFinal(plainBlock, 0, 16, outBuf, off)
                    off += 16
                }
                output.write(outBuf, 0, got)
                diskRemaining -= got
                onChunk(got.toLong())
            }
        } finally {
            readBuf.fill(0)
            outBuf.fill(0)
            ctrBlock.fill(0)
            maskBlock.fill(0)
            plainBlock.fill(0)
        }
    }

    private fun copyStream(
        input: InputStream,
        output: OutputStream,
        expectedSize: Long,
        cancel: SaveCancellationToken,
        onChunk: (Long) -> Unit,
    ) {
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var copied = 0L
        while (true) {
            cancel.check()
            val n = input.read(buf)
            if (n < 0) break
            copied += n
            checkSave(copied <= expectedSize, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            output.write(buf, 0, n)
            onChunk(n.toLong())
        }
        checkSave(copied == expectedSize, SaveErrorCode.INTEGRITY_FAILED)
    }

    private fun align16(size: Long): Long = ((size + 15L) / 16L) * 16L

    private fun readBoundedBytes(file: File, maxBytes: Int): ByteArray {
        val size = SaveFileIdentity.read(file).sizeBytes
        checkSave(size in 0L..maxBytes.toLong(), SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val out = ByteArray(size.toInt())
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            DataInputStream(input).readFully(out)
            checkSave(input.read() == -1, SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        return out
    }

    private fun aesCbc(
        mode: Int,
        key16: ByteArray,
        iv16: ByteArray,
        input: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(mode, SecretKeySpec(key16, "AES"), IvParameterSpec(iv16))
        return cipher.doFinal(input, offset, length)
    }

    private fun hmacSha1(key: ByteArray, data: ByteArray, offset: Int = 0, length: Int = data.size): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        mac.update(data, offset, length)
        return mac.doFinal()
    }

    private fun hmacSha1File(key: ByteArray, file: File): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        try {
            Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    mac.update(buf, 0, n)
                }
            }
            return mac.doFinal()
        } finally {
            buf.fill(0)
        }
    }

    private fun isTrivialBlock16(buf: ByteArray, offset: Int): Boolean {
        val first = buf[offset]
        if (first != 0.toByte() && first != 0xFF.toByte()) return false
        for (k in 1 until 16) {
            if (buf[offset + k] != first) return false
        }
        return true
    }

    private fun isValidGamePrefix(candidate: String): Boolean =
        candidate.length in 4..32 && candidate.all {
            it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-'
        }

    private fun isValidFilePattern(spec: String): Boolean =
        spec.length in 1..64 &&
            '/' !in spec &&
            '\\' !in spec &&
            ".." !in spec &&
            spec.all { it >= ' ' && it != '\u007F' }

    private fun stripBom(s: String): String =
        if (s.isNotEmpty() && s[0] == '\uFEFF') s.substring(1) else s

    private fun stripInlineComment(s: String): String {
        val cuts = listOf(s.indexOf(';'), s.indexOf('#'), s.indexOf("//")).filter { it >= 0 }
        return if (cuts.isEmpty()) s else s.substring(0, cuts.min())
    }

    private fun decodeHex16OrNull(raw: String): ByteArray? {
        val hex = buildString(32) {
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c == '0' && i + 1 < raw.length && (raw[i + 1] == 'x' || raw[i + 1] == 'X')) {
                    i += 2
                    continue
                }
                if (c == ' ' || c == '\t' || c == ',' || c == '-') {
                    i++
                    continue
                }
                if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return null
                append(c)
                if (length > 32) return null
                i++
            }
        }
        if (hex.length != 32) return null
        return ByteArray(16) { idx ->
            val hi = Character.digit(hex[idx * 2], 16)
            val lo = Character.digit(hex[idx * 2 + 1], 16)
            ((hi shl 4) or lo).toByte()
        }
    }
}
