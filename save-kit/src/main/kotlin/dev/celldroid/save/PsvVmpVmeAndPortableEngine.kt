package dev.celldroid.save

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class PsvInspection(
    val saveType: Int,
    val formatKind: SaveFormatKind,
    val mainName: String,
    val fileCount: Int,
    val totalPayloadBytes: Long,
    val entries: List<SaveEntryInfo>,
)

class PortableCryptoKeys(
    sdKeyMode1_16: ByteArray,
    sdKeyMode3_16: ByteArray,
    sdKeyMode5_16: ByteArray,
    kirkCipherKey16: ByteArray,
    kirkMacKey16: ByteArray? = null,
    fuseId16: ByteArray? = null,
) {
    private val mode1Bytes: ByteArray
    private val mode3Bytes: ByteArray
    private val mode5Bytes: ByteArray
    private val kirkCipherBytes: ByteArray
    private var kirkMacBytes: ByteArray?
    private var fuseIdBytes: ByteArray?

    init {
        checkSave(sdKeyMode1_16.size == 16, SaveErrorCode.INVALID_INPUT)
        checkSave(sdKeyMode3_16.size == 16, SaveErrorCode.INVALID_INPUT)
        checkSave(sdKeyMode5_16.size == 16, SaveErrorCode.INVALID_INPUT)
        checkSave(kirkCipherKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        if (kirkMacKey16 != null) checkSave(kirkMacKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        if (fuseId16 != null) checkSave(fuseId16.size == 16, SaveErrorCode.INVALID_INPUT)
        mode1Bytes = sdKeyMode1_16.copyOf()
        mode3Bytes = sdKeyMode3_16.copyOf()
        mode5Bytes = sdKeyMode5_16.copyOf()
        kirkCipherBytes = kirkCipherKey16.copyOf()
        kirkMacBytes = kirkMacKey16?.copyOf()
        fuseIdBytes = fuseId16?.copyOf()
    }

    val sdKeyMode1_16: ByteArray get() = mode1Bytes.copyOf()
    val sdKeyMode3_16: ByteArray get() = mode3Bytes.copyOf()
    val sdKeyMode5_16: ByteArray get() = mode5Bytes.copyOf()
    val kirkCipherKey16: ByteArray get() = kirkCipherBytes.copyOf()
    val kirkMacKey16: ByteArray? get() = kirkMacBytes?.copyOf()
    val fuseId16: ByteArray? get() = fuseIdBytes?.copyOf()

    fun clear() {
        mode1Bytes.fill(0)
        mode3Bytes.fill(0)
        mode5Bytes.fill(0)
        kirkCipherBytes.fill(0)
        kirkMacBytes?.fill(0)
        kirkMacBytes = null
        fuseIdBytes?.fill(0)
        fuseIdBytes = null
    }

    override fun toString(): String = buildString {
        append("PortableCryptoKeys(hasKirkMac=").append(kirkMacBytes != null)
        append(", hasFuseId=").append(fuseIdBytes != null)
        append(", secrets=[REDACTED])")
    }

    companion object {
        fun fromKirkBundle(bundleBytes: ByteArray, fuseId16: ByteArray? = null): PortableCryptoKeys {
            checkSave(bundleBytes.size >= 64, SaveErrorCode.INVALID_INPUT)
            val m1 = bundleBytes.copyOfRange(0, 16)
            val m3 = bundleBytes.copyOfRange(16, 32)
            val m5 = bundleBytes.copyOfRange(32, 48)
            val kc = bundleBytes.copyOfRange(48, 64)
            val km = if (bundleBytes.size >= 80) bundleBytes.copyOfRange(64, 80) else null
            return try {
                PortableCryptoKeys(m1, m3, m5, kc, km, fuseId16)
            } finally {
                m1.fill(0)
                m3.fill(0)
                m5.fill(0)
                kc.fill(0)
                km?.fill(0)
            }
        }
    }
}

data class PortableListedFileInfo(
    val slotIndex: Int,
    val fileName: String,
    val hasNonZeroMac: Boolean,
    val existsOnDisk: Boolean,
    val sizeOnDiskBytes: Long,
    val isPgdContainer: Boolean,
)

data class PortableSaveInspection(
    val title: String?,
    val subTitle: String?,
    val detail: String?,
    val savedataDirectory: String?,
    val dataMode: Int,
    val sfoMacSubMode: Int,
    val requiresGameKey: Boolean,
    val isConsoleFuseBound: Boolean,
    val hasSavedataFileList: Boolean,
    val hasSavedataParams: Boolean,
    val hasPgdFiles: Boolean,
    val pgdFileNames: List<String>,
    val listedFiles: List<PortableListedFileInfo>,
)

object PsvVmpVmeAndPortableEngine {
    const val VMP_TOTAL_BYTES = 131_200
    const val VMP_PAYLOAD_OFFSET = 0x80
    const val PSV_TYPE_CLASSIC_1 = 1
    const val PSV_TYPE_CLASSIC_2 = 2
    const val PSV_TYPE1_DATA_OFFSET = 0x84
    const val PSV_TYPE2_MAIN_DIR_OFFSET = 0x64
    const val PSV_TYPE2_MAIN_DIR_BYTES = 0x38
    const val PSV_TYPE2_FILE_INFO_OFFSET = 0x9C
    const val PSV_TYPE2_FILE_INFO_BYTES = 0x3C

    const val VME_SEGMENT_BYTES = 16_384
    const val VME_DATA_SEGMENTS = 528
    const val VM2_EXACT_BYTES = VME_DATA_SEGMENTS.toLong() * VME_SEGMENT_BYTES
    const val VME_EXACT_BYTES = (VME_DATA_SEGMENTS + 1L) * VME_SEGMENT_BYTES
    const val VME_FOOTER_HASHES_BYTES = VME_DATA_SEGMENTS * 20

    const val PORTABLE_FILE_LIST_ENTRIES = 99
    const val PORTABLE_FILE_LIST_ENTRY_BYTES = 32
    const val PORTABLE_FILE_LIST_TOTAL_BYTES = PORTABLE_FILE_LIST_ENTRIES * PORTABLE_FILE_LIST_ENTRY_BYTES
    const val PORTABLE_SAVEDATA_PARAMS_BYTES = 128

    private const val VMP_MAGIC = "\u0000PMV"
    private const val PSV_MAGIC = "\u0000VSP"
    private const val PGD_MAGIC = "\u0000PGD"
    private const val MCFS_SUPERBLOCK_SUFFIX = " Memory Card Format "

    // =========================================================================
    // 1. VMP (131,200 B, "\0PMV")
    // =========================================================================

    fun extractVmpToMcr(vmpBytes: ByteArray): ByteArray {
        checkSave(vmpBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        checkSave(
            vmpBytes.size == VMP_TOTAL_BYTES && startsWithAscii(vmpBytes, 0, VMP_MAGIC),
            SaveErrorCode.INVALID_FORMAT,
        )
        val dataOffset = ByteBuffer.wrap(vmpBytes).order(LITTLE_ENDIAN).getInt(0x04)
        checkSave(dataOffset == VMP_PAYLOAD_OFFSET, SaveErrorCode.CORRUPT_HEADER)
        checkSave(
            vmpBytes[VMP_PAYLOAD_OFFSET] == 'M'.code.toByte() &&
                vmpBytes[VMP_PAYLOAD_OFFSET + 1] == 'C'.code.toByte(),
            SaveErrorCode.CORRUPT_HEADER,
        )
        return vmpBytes.copyOfRange(VMP_PAYLOAD_OFFSET, VMP_TOTAL_BYTES)
    }

    fun createAndSignVmp(
        mcrBytes: ByteArray,
        key16: ByteArray,
        iv16: ByteArray,
        salt20: ByteArray,
        deterministicHeaderSalt20: ByteArray? = null,
    ): ByteArray {
        checkSave(
            mcrBytes.size == Classic1CardEngine.CARD_RAW_BYTES &&
                mcrBytes[0] == 'M'.code.toByte() &&
                mcrBytes[1] == 'C'.code.toByte(),
            SaveErrorCode.INVALID_FORMAT,
        )
        validateSymmetricSigningMaterial(key16, iv16, salt20, deterministicHeaderSalt20)

        val out = ByteArray(VMP_TOTAL_BYTES)
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        VMP_MAGIC.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        buf.putInt(0x04, VMP_PAYLOAD_OFFSET)
        buf.putInt(0x08, 0x0000000C)

        val headerSalt = deterministicHeaderSalt20?.copyOf() ?: ByteArray(20).also(SecureRandom()::nextBytes)
        try {
            headerSalt.copyInto(out, 0x0C)
            mcrBytes.copyInto(out, VMP_PAYLOAD_OFFSET)
            val sig20 = computeSymmetricContainerHmac(
                containerWithZeroedSig = out,
                headerSalt20 = headerSalt,
                key16 = key16,
                iv16 = iv16,
                salt20 = salt20,
            )
            try {
                sig20.copyInto(out, 0x20)
            } finally {
                sig20.fill(0)
            }
            return out
        } finally {
            headerSalt.fill(0)
        }
    }

    fun verifyVmp(vmpBytes: ByteArray, key16: ByteArray, iv16: ByteArray, salt20: ByteArray): Boolean {
        checkSave(vmpBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        extractVmpToMcr(vmpBytes)
        validateSymmetricSigningMaterial(key16, iv16, salt20, null)
        val headerSalt = vmpBytes.copyOfRange(0x0C, 0x20)
        val storedSig = vmpBytes.copyOfRange(0x20, 0x34)
        val workCopy = vmpBytes.copyOf()
        workCopy.fill(0, 0x20, 0x34)
        return try {
            val expectedSig = computeSymmetricContainerHmac(workCopy, headerSalt, key16, iv16, salt20)
            try {
                MessageDigest.isEqual(storedSig, expectedSig)
            } finally {
                expectedSig.fill(0)
            }
        } finally {
            headerSalt.fill(0)
            storedSig.fill(0)
            workCopy.fill(0)
        }
    }

    // =========================================================================
    // 2. PSV ("\0VSP", Type 1 Classic 1 & Type 2 Classic 2)
    // =========================================================================

    fun inspectPsv(psvBytes: ByteArray): PsvInspection {
        checkSave(psvBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        checkSave(psvBytes.size >= 0x84 && startsWithAscii(psvBytes, 0, PSV_MAGIC), SaveErrorCode.INVALID_FORMAT)
        val buf = ByteBuffer.wrap(psvBytes).order(LITTLE_ENDIAN)
        val saveType = buf.getInt(0x3C)
        return when (saveType) {
            PSV_TYPE_CLASSIC_1 -> {
                val saveSize = buf.getInt(0x40)
                val dataOffset = buf.getInt(0x44)
                checkSave(
                    dataOffset >= PSV_TYPE1_DATA_OFFSET &&
                        saveSize in Classic1CardEngine.BLOCK_BYTES..(15 * Classic1CardEngine.BLOCK_BYTES) &&
                        saveSize % Classic1CardEngine.BLOCK_BYTES == 0 &&
                        dataOffset.toLong() + saveSize <= psvBytes.size.toLong(),
                    SaveErrorCode.CORRUPT_HEADER,
                )
                val saveName = Classic2ContainerTools.readAsciiNullTerminated(psvBytes, 0x64, 20)
                checkSave(saveName.isNotEmpty(), SaveErrorCode.CORRUPT_HEADER)
                SavePathSafety.validateRelative(saveName)
                PsvInspection(
                    saveType = PSV_TYPE_CLASSIC_1,
                    formatKind = SaveFormatKind.PSV_TYPE1,
                    mainName = saveName,
                    fileCount = 1,
                    totalPayloadBytes = saveSize.toLong(),
                    entries = listOf(
                        SaveEntryInfo(
                            relativePath = saveName,
                            sizeBytes = saveSize.toLong(),
                            isProtected = false,
                            isDirectory = false,
                        ),
                    ),
                )
            }
            PSV_TYPE_CLASSIC_2 -> {
                checkSave(psvBytes.size >= PSV_TYPE2_FILE_INFO_OFFSET, SaveErrorCode.CORRUPT_HEADER)
                val numFiles = buf.getInt(0x60)
                checkSave(
                    numFiles in 0..4096 &&
                        PSV_TYPE2_FILE_INFO_OFFSET.toLong() + numFiles.toLong() * PSV_TYPE2_FILE_INFO_BYTES <= psvBytes.size.toLong(),
                    SaveErrorCode.CORRUPT_HEADER,
                )
                val dirName = Classic2ContainerTools.readAsciiNullTerminated(psvBytes, PSV_TYPE2_MAIN_DIR_OFFSET + 0x18, 32)
                Classic2ContainerTools.validateEntryName(dirName)
                val entries = ArrayList<SaveEntryInfo>(numFiles)
                var totalPayload = 0L
                for (i in 0 until numFiles) {
                    val infoPos = PSV_TYPE2_FILE_INFO_OFFSET + i * PSV_TYPE2_FILE_INFO_BYTES
                    val fSize = buf.getInt(infoPos + 0x10)
                    val fOffset = buf.getInt(infoPos + 0x38)
                    val fName = Classic2ContainerTools.readAsciiNullTerminated(psvBytes, infoPos + 0x18, 32)
                    Classic2ContainerTools.validateEntryName(fName)
                    checkSave(
                        fSize >= 0 &&
                            (fSize == 0 || (fOffset >= PSV_TYPE2_FILE_INFO_OFFSET && fOffset.toLong() + fSize <= psvBytes.size.toLong())),
                        SaveErrorCode.CORRUPT_HEADER,
                    )
                    totalPayload += fSize
                    entries.add(SaveEntryInfo("$dirName/$fName", fSize.toLong(), isProtected = false, isDirectory = false))
                }
                PsvInspection(
                    saveType = PSV_TYPE_CLASSIC_2,
                    formatKind = SaveFormatKind.PSV_TYPE2,
                    mainName = dirName,
                    fileCount = numFiles,
                    totalPayloadBytes = totalPayload,
                    entries = entries,
                )
            }
            else -> throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
        }
    }

    fun extractClassic1SaveFromPsv(psvBytes: ByteArray): ByteArray = extractPs1PsvToMcs(psvBytes)

    fun extractClassic2SaveFromPsv(psvBytes: ByteArray): ByteArray = extractPs2PsvToPsu(psvBytes)

    fun extractPs1PsvToMcs(psvBytes: ByteArray): ByteArray {
        val info = inspectPsv(psvBytes)
        checkSave(info.saveType == PSV_TYPE_CLASSIC_1, SaveErrorCode.INVALID_FORMAT)
        val buf = ByteBuffer.wrap(psvBytes).order(LITTLE_ENDIAN)
        val saveSize = buf.getInt(0x40)
        val dataOffset = buf.getInt(0x44)
        checkSave(
            psvBytes[dataOffset] == 'S'.code.toByte() && psvBytes[dataOffset + 1] == 'C'.code.toByte(),
            SaveErrorCode.CORRUPT_HEADER,
        )

        val mcs = ByteArray(Classic1CardEngine.FRAME_BYTES + saveSize)
        mcs[0] = 0x51.toByte()
        ByteBuffer.wrap(mcs).order(LITTLE_ENDIAN).putInt(4, saveSize)
        mcs[8] = 0xFF.toByte()
        mcs[9] = 0xFF.toByte()
        val nameBytes = info.mainName.toByteArray(Charsets.US_ASCII)
        nameBytes.copyInto(mcs, 0x0A, 0, minOf(20, nameBytes.size))
        Classic1CardEngine.updateFrameXor(mcs, 0)
        psvBytes.copyInto(mcs, Classic1CardEngine.FRAME_BYTES, dataOffset, dataOffset + saveSize)
        return mcs
    }

    fun extractPs2PsvToPsu(psvBytes: ByteArray): ByteArray {
        val info = inspectPsv(psvBytes)
        checkSave(info.saveType == PSV_TYPE_CLASSIC_2, SaveErrorCode.INVALID_FORMAT)
        val buf = ByteBuffer.wrap(psvBytes).order(LITTLE_ENDIAN)
        val dirCreated = Classic2Timestamp.decode(psvBytes, PSV_TYPE2_MAIN_DIR_OFFSET)
        val dirModified = Classic2Timestamp.decode(psvBytes, PSV_TYPE2_MAIN_DIR_OFFSET + 0x08)
        val dirMode = buf.getInt(PSV_TYPE2_MAIN_DIR_OFFSET + 0x14) and 0xFFFF

        val files = ArrayList<Classic2SaveFile>(info.fileCount)
        for (i in 0 until info.fileCount) {
            val infoPos = PSV_TYPE2_FILE_INFO_OFFSET + i * PSV_TYPE2_FILE_INFO_BYTES
            val fCreated = Classic2Timestamp.decode(psvBytes, infoPos)
            val fModified = Classic2Timestamp.decode(psvBytes, infoPos + 0x08)
            val fSize = buf.getInt(infoPos + 0x10)
            val fMode = buf.getInt(infoPos + 0x14) and 0xFFFF
            val fName = Classic2ContainerTools.readAsciiNullTerminated(psvBytes, infoPos + 0x18, 32)
            val fPos = buf.getInt(infoPos + 0x38)
            val data = if (fSize == 0) ByteArray(0) else psvBytes.copyOfRange(fPos, fPos + fSize)
            files.add(
                Classic2SaveFile(
                    name = fName,
                    bytes = data,
                    mode = if (fMode == 0) Classic2ContainerTools.DEFAULT_FILE_MODE else fMode,
                    created = fCreated,
                    modified = fModified,
                ),
            )
        }
        val archive = Classic2SaveArchive(
            dirName = info.mainName,
            files = files,
            mode = if (dirMode == 0) Classic2ContainerTools.DEFAULT_DIR_MODE else dirMode,
            created = dirCreated,
            modified = dirModified,
        )
        return Classic2ContainerTools.writePsu(archive)
    }

    fun signPs1Psv(
        mcsBytes: ByteArray,
        key16: ByteArray,
        iv16: ByteArray,
        salt20: ByteArray,
        deterministicHeaderSalt20: ByteArray? = null,
    ): ByteArray {
        Classic1CardEngine.validateMcsBytes(mcsBytes)
        validateSymmetricSigningMaterial(key16, iv16, salt20, deterministicHeaderSalt20)
        val saveSize = mcsBytes.size - Classic1CardEngine.FRAME_BYTES
        val saveName = Classic2ContainerTools.readAsciiNullTerminated(mcsBytes, 0x0A, 20)
        checkSave(saveName.isNotEmpty(), SaveErrorCode.INVALID_FORMAT)

        val out = ByteArray(PSV_TYPE1_DATA_OFFSET + saveSize)
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        PSV_MAGIC.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        buf.putInt(0x04, 0)
        buf.putInt(0x38, 0x14)
        buf.putInt(0x3C, PSV_TYPE_CLASSIC_1)
        buf.putInt(0x40, saveSize)
        buf.putInt(0x44, PSV_TYPE1_DATA_OFFSET)
        buf.putInt(0x48, 0x200)
        buf.putInt(0x5C, 0x9003)
        buf.putInt(0x60, saveSize)
        saveName.toByteArray(Charsets.US_ASCII).copyInto(out, 0x64)
        mcsBytes.copyInto(out, PSV_TYPE1_DATA_OFFSET, Classic1CardEngine.FRAME_BYTES, mcsBytes.size)

        signPsvBufferInPlace(out, key16, iv16, salt20, deterministicHeaderSalt20)
        return out
    }

    fun signPs2Psv(
        psuBytes: ByteArray,
        key16: ByteArray,
        iv16: ByteArray,
        salt20: ByteArray,
        deterministicHeaderSalt20: ByteArray? = null,
    ): ByteArray {
        val archive = Classic2ContainerTools.readPsu(psuBytes)
        validateSymmetricSigningMaterial(key16, iv16, salt20, deterministicHeaderSalt20)

        val numFiles = archive.files.size
        val dataStart = PSV_TYPE2_FILE_INFO_OFFSET + numFiles * PSV_TYPE2_FILE_INFO_BYTES
        var totalSize = dataStart.toLong()
        val fileOffsets = IntArray(numFiles)
        val filePayloads = Array(numFiles) { idx ->
            val raw = archive.files[idx].bytes
            fileOffsets[idx] = totalSize.toInt()
            totalSize += raw.size
            checkSave(totalSize <= Classic2ContainerTools.MAX_ANTI_BOMB_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            raw
        }

        val out = ByteArray(totalSize.toInt())
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        PSV_MAGIC.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        buf.putInt(0x04, 0)
        buf.putInt(0x38, 0x2C)
        buf.putInt(0x3C, PSV_TYPE_CLASSIC_2)

        val fileIndexByName = archive.files.withIndex().associate { (i, f) -> f.name.lowercase() to i }
        val iconSysIdx = fileIndexByName["icon.sys"]
        val parsedIconSys = iconSysIdx?.let { idx ->
            runCatching { Classic2McfsEngine.parseIconSys(filePayloads[idx]) }.getOrNull()
        }
        if (iconSysIdx != null) {
            buf.putInt(0x40, fileOffsets[iconSysIdx])
            buf.putInt(0x44, filePayloads[iconSysIdx].size)
        }
        fun putIconRef(posField: Int, sizeField: Int, iconName: String?) {
            if (iconName.isNullOrEmpty()) return
            val idx = fileIndexByName[iconName.lowercase()] ?: return
            buf.putInt(posField, fileOffsets[idx])
            buf.putInt(sizeField, filePayloads[idx].size)
        }
        putIconRef(0x48, 0x4C, parsedIconSys?.normalIconFile)
        putIconRef(0x50, 0x54, parsedIconSys?.copyIconFile)
        putIconRef(0x58, 0x5C, parsedIconSys?.deleteIconFile)
        buf.putInt(0x60, numFiles)

        // Main directory record at +0x64 (56 bytes)
        archive.created.encode().copyInto(out, PSV_TYPE2_MAIN_DIR_OFFSET)
        archive.modified.encode().copyInto(out, PSV_TYPE2_MAIN_DIR_OFFSET + 0x08)
        buf.putInt(PSV_TYPE2_MAIN_DIR_OFFSET + 0x10, numFiles + 2)
        buf.putInt(PSV_TYPE2_MAIN_DIR_OFFSET + 0x14, archive.mode)
        archive.dirName.toByteArray(Charsets.US_ASCII).copyInto(out, PSV_TYPE2_MAIN_DIR_OFFSET + 0x18)

        // File descriptors starting at +0x9C (60 bytes each) + payloads
        for (i in 0 until numFiles) {
            val f = archive.files[i]
            val pos = PSV_TYPE2_FILE_INFO_OFFSET + i * PSV_TYPE2_FILE_INFO_BYTES
            f.created.encode().copyInto(out, pos)
            f.modified.encode().copyInto(out, pos + 0x08)
            buf.putInt(pos + 0x10, filePayloads[i].size)
            buf.putInt(pos + 0x14, f.mode)
            f.name.toByteArray(Charsets.US_ASCII).copyInto(out, pos + 0x18)
            buf.putInt(pos + 0x38, fileOffsets[i])
            filePayloads[i].copyInto(out, fileOffsets[i])
        }

        signPsvBufferInPlace(out, key16, iv16, salt20, deterministicHeaderSalt20)
        return out
    }

    fun verifyPsv(psvBytes: ByteArray, key16: ByteArray, iv16: ByteArray, salt20: ByteArray): Boolean {
        checkSave(psvBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        inspectPsv(psvBytes)
        validateSymmetricSigningMaterial(key16, iv16, salt20, null)
        val headerSalt = psvBytes.copyOfRange(0x08, 0x1C)
        val storedSig = psvBytes.copyOfRange(0x1C, 0x30)
        val workCopy = psvBytes.copyOf()
        workCopy.fill(0, 0x1C, 0x30)
        return try {
            val expected = computeSymmetricContainerHmac(workCopy, headerSalt, key16, iv16, salt20)
            try {
                MessageDigest.isEqual(storedSig, expected)
            } finally {
                expected.fill(0)
            }
        } finally {
            headerSalt.fill(0)
            storedSig.fill(0)
            workCopy.fill(0)
        }
    }

    private fun signPsvBufferInPlace(
        psvOut: ByteArray,
        key16: ByteArray,
        iv16: ByteArray,
        salt20: ByteArray,
        deterministicHeaderSalt20: ByteArray?,
    ) {
        val headerSalt = deterministicHeaderSalt20?.copyOf() ?: ByteArray(20).also(SecureRandom()::nextBytes)
        try {
            headerSalt.copyInto(psvOut, 0x08)
            psvOut.fill(0, 0x1C, 0x30)
            val sig20 = computeSymmetricContainerHmac(psvOut, headerSalt, key16, iv16, salt20)
            try {
                sig20.copyInto(psvOut, 0x1C)
            } finally {
                sig20.fill(0)
            }
        } finally {
            headerSalt.fill(0)
        }
    }

    // =========================================================================
    // 3. VME (8,667,136 B = 0x844000 = 529 * 16 KiB, no eid_root_key)
    // =========================================================================

    fun encryptVm2ToVme(
        vm2File: File,
        vmeFile: File,
        vmcKey16: ByteArray,
        progress: SaveProgressListener? = null,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        checkSave(vmcKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        val srcPath = SavePathSafety.checked(vm2File)
        val dstPath = SavePathSafety.checked(vmeFile)
        checkSave(srcPath != dstPath, SaveErrorCode.INVALID_INPUT)

        val srcIdentity = SaveFileIdentity.read(vm2File)
        checkSave(srcIdentity.sizeBytes == VM2_EXACT_BYTES, SaveErrorCode.INVALID_FORMAT)

        val keyCopy = vmcKey16.copyOf()
        val zeroIv = IvParameterSpec(ByteArray(16))
        val plainSeg = ByteArray(VME_SEGMENT_BYTES)
        val encSeg = ByteArray(VME_SEGMENT_BYTES)
        val footerPlain = ByteArray(VME_SEGMENT_BYTES)

        try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            val secretKey = SecretKeySpec(keyCopy, "AES")
            val sha1 = MessageDigest.getInstance("SHA-1")

            FileChannel.open(srcPath, READ, NOFOLLOW_LINKS).use { inCh ->
                createNew(vmeFile) { out ->
                    for (seg in 0 until VME_DATA_SEGMENTS) {
                        cancel.check()
                        val bb = ByteBuffer.wrap(plainSeg)
                        var pos = seg.toLong() * VME_SEGMENT_BYTES
                        while (bb.hasRemaining()) {
                            val r = inCh.read(bb, pos)
                            checkSave(r > 0, SaveErrorCode.IO_ERROR)
                            pos += r
                        }
                        if (seg == 0) {
                            val suffix = String(plainSeg, 8, MCFS_SUPERBLOCK_SUFFIX.length, Charsets.US_ASCII)
                            checkSave(suffix == MCFS_SUPERBLOCK_SUFFIX, SaveErrorCode.INVALID_FORMAT)
                        }
                        sha1.reset()
                        val digest = sha1.digest(plainSeg)
                        digest.copyInto(footerPlain, seg * 20)

                        cipher.init(Cipher.ENCRYPT_MODE, secretKey, zeroIv)
                        cipher.doFinal(plainSeg, 0, VME_SEGMENT_BYTES, encSeg, 0)
                        out.write(encSeg)
                        progress?.onProgress((seg + 1L) * VME_SEGMENT_BYTES, VME_EXACT_BYTES)
                    }

                    cipher.init(Cipher.ENCRYPT_MODE, secretKey, zeroIv)
                    cipher.doFinal(footerPlain, 0, VME_SEGMENT_BYTES, encSeg, 0)
                    out.write(encSeg)
                    progress?.onProgress(VME_EXACT_BYTES, VME_EXACT_BYTES)
                }
                checkSave(srcIdentity == SaveFileIdentity.read(vm2File), SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        } finally {
            keyCopy.fill(0)
            plainSeg.fill(0)
            encSeg.fill(0)
            footerPlain.fill(0)
        }
    }

    fun decryptVmeToVm2(
        vmeFile: File,
        vm2File: File,
        vmcKey16: ByteArray,
        progress: SaveProgressListener? = null,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        checkSave(vmcKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        val srcPath = SavePathSafety.checked(vmeFile)
        val dstPath = SavePathSafety.checked(vm2File)
        checkSave(srcPath != dstPath, SaveErrorCode.INVALID_INPUT)

        val srcIdentity = SaveFileIdentity.read(vmeFile)
        checkSave(srcIdentity.sizeBytes == VME_EXACT_BYTES, SaveErrorCode.INVALID_FORMAT)

        val keyCopy = vmcKey16.copyOf()
        val zeroIv = IvParameterSpec(ByteArray(16))
        val encSeg = ByteArray(VME_SEGMENT_BYTES)
        val plainSeg = ByteArray(VME_SEGMENT_BYTES)
        val footerEnc = ByteArray(VME_SEGMENT_BYTES)
        val footerPlain = ByteArray(VME_SEGMENT_BYTES)

        try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            val secretKey = SecretKeySpec(keyCopy, "AES")
            val sha1 = MessageDigest.getInstance("SHA-1")

            FileChannel.open(srcPath, READ, NOFOLLOW_LINKS).use { inCh ->
                // Read and decrypt 16 KiB SHA-1 footer at +0x840000 first
                val footerBb = ByteBuffer.wrap(footerEnc)
                var fPos = VM2_EXACT_BYTES
                while (footerBb.hasRemaining()) {
                    val r = inCh.read(footerBb, fPos)
                    checkSave(r > 0, SaveErrorCode.IO_ERROR)
                    fPos += r
                }
                cipher.init(Cipher.DECRYPT_MODE, secretKey, zeroIv)
                cipher.doFinal(footerEnc, 0, VME_SEGMENT_BYTES, footerPlain, 0)

                // Verify trailing zero padding in decrypted footer to distinguish wrong key early
                for (p in VME_FOOTER_HASHES_BYTES until VME_SEGMENT_BYTES) {
                    if (footerPlain[p] != 0.toByte()) {
                        throw SaveKitException(SaveErrorCode.KEY_MISMATCH)
                    }
                }

                createNew(vm2File) { out ->
                    for (seg in 0 until VME_DATA_SEGMENTS) {
                        cancel.check()
                        val bb = ByteBuffer.wrap(encSeg)
                        var pos = seg.toLong() * VME_SEGMENT_BYTES
                        while (bb.hasRemaining()) {
                            val r = inCh.read(bb, pos)
                            checkSave(r > 0, SaveErrorCode.IO_ERROR)
                            pos += r
                        }
                        cipher.init(Cipher.DECRYPT_MODE, secretKey, zeroIv)
                        cipher.doFinal(encSeg, 0, VME_SEGMENT_BYTES, plainSeg, 0)

                        if (seg == 0) {
                            val suffix = String(plainSeg, 8, MCFS_SUPERBLOCK_SUFFIX.length, Charsets.US_ASCII)
                            if (suffix != MCFS_SUPERBLOCK_SUFFIX) {
                                throw SaveKitException(SaveErrorCode.KEY_MISMATCH)
                            }
                        }

                        sha1.reset()
                        val actualHash = sha1.digest(plainSeg)
                        val expectedHash = footerPlain.copyOfRange(seg * 20, (seg + 1) * 20)
                        checkSave(MessageDigest.isEqual(actualHash, expectedHash), SaveErrorCode.INTEGRITY_FAILED)

                        out.write(plainSeg)
                        progress?.onProgress((seg + 1L) * VME_SEGMENT_BYTES, VM2_EXACT_BYTES)
                    }
                }
                checkSave(srcIdentity == SaveFileIdentity.read(vmeFile), SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        } finally {
            keyCopy.fill(0)
            encSeg.fill(0)
            plainSeg.fill(0)
            footerEnc.fill(0)
            footerPlain.fill(0)
        }
    }

    // =========================================================================
    // 4. Portable SAVEDATA (Modes 0, 1/3/5 + PARAM.SFO MAC Sub-modes 2/4/6)
    // =========================================================================

    fun inspectPortableSave(dir: File): PortableSaveInspection = io {
        val root = SavePathSafety.checked(dir)
        checkSave(Files.isDirectory(root, NOFOLLOW_LINKS), SaveErrorCode.INVALID_INPUT)
        val sfoFile = SavePathSafety.resolve(dir, "PARAM.SFO")
        checkSave(Files.isRegularFile(sfoFile.toPath(), NOFOLLOW_LINKS), SaveErrorCode.INVALID_FORMAT)
        val sfoBytes = readBoundedBytes(sfoFile, 1_048_576)
        val doc = SaveSfoDocument.parse(sfoBytes)
        checkSave(doc.category == "MS", SaveErrorCode.INVALID_FORMAT)

        val rawFileList = doc.raw("SAVEDATA_FILE_LIST")
        if (rawFileList != null) {
            checkSave(rawFileList.size == PORTABLE_FILE_LIST_TOTAL_BYTES, SaveErrorCode.CORRUPT_HEADER)
        }
        val rawParams = doc.raw("SAVEDATA_PARAMS")
        if (rawParams != null) {
            checkSave(rawParams.size == PORTABLE_SAVEDATA_PARAMS_BYTES, SaveErrorCode.CORRUPT_HEADER)
        }

        val modeFlag = rawParams?.get(0)?.toInt()?.and(0xFF) ?: 0
        val (dataMode, sfoSubMode, fuseBound) = decodePortableModeByte(modeFlag, rawParams)

        val listed = mutableListOf<PortableListedFileInfo>()
        val pgdSet = LinkedHashSet<String>()
        if (rawFileList != null) {
            for (slot in 0 until PORTABLE_FILE_LIST_ENTRIES) {
                val off = slot * PORTABLE_FILE_LIST_ENTRY_BYTES
                val fName = Classic2ContainerTools.readAsciiNullTerminated(rawFileList, off, 13)
                if (fName.isEmpty()) continue
                SavePathSafety.validateRelative(fName)
                checkSave('/' !in fName, SaveErrorCode.PATH_TRAVERSAL)
                var nonZeroMac = false
                for (m in 0 until 16) {
                    if (rawFileList[off + 13 + m] != 0.toByte()) {
                        nonZeroMac = true
                        break
                    }
                }
                val f = SavePathSafety.resolve(dir, fName)
                val exists = Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS)
                val fSize = if (exists) SaveFileIdentity.read(f).sizeBytes else 0L
                val isPgd = exists && hasPgdHeader(f, fSize)
                if (isPgd) pgdSet.add(fName)
                listed.add(
                    PortableListedFileInfo(
                        slotIndex = slot,
                        fileName = fName,
                        hasNonZeroMac = nonZeroMac,
                        existsOnDisk = exists,
                        sizeOnDiskBytes = fSize,
                        isPgdContainer = isPgd,
                    ),
                )
            }
        }

        // Also scan top-level files in directory for any unlisted "\0PGD" payloads
        Files.newDirectoryStream(root).use { stream ->
            for (p in stream) {
                checkSave(!Files.isSymbolicLink(p), SaveErrorCode.SYMLINK_REJECTED)
                if (Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    val f = p.toFile()
                    val sz = SaveFileIdentity.read(f).sizeBytes
                    if (hasPgdHeader(f, sz)) {
                        pgdSet.add(f.name)
                    }
                }
            }
        }

        PortableSaveInspection(
            title = doc.title,
            subTitle = doc.subTitle,
            detail = doc.detail,
            savedataDirectory = doc.savedataDirectory,
            dataMode = dataMode,
            sfoMacSubMode = sfoSubMode,
            requiresGameKey = dataMode == 3 || dataMode == 5,
            isConsoleFuseBound = fuseBound,
            hasSavedataFileList = rawFileList != null,
            hasSavedataParams = rawParams != null,
            hasPgdFiles = pgdSet.isNotEmpty(),
            pgdFileNames = pgdSet.toList(),
            listedFiles = listed,
        )
    }

    fun encryptPortableData(
        sourceDir: File,
        destDir: File,
        mode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray? = null,
        protectedFileNames: Set<String> = setOf("DATA.BIN"),
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        checkSave(mode in setOf(0, 1, 3, 5), SaveErrorCode.INVALID_INPUT)
        if (mode == 3 || mode == 5) {
            checkSave(gameKey16 != null, SaveErrorCode.MISSING_KEY)
            checkSave(gameKey16!!.size == 16, SaveErrorCode.INVALID_INPUT)
        } else if (gameKey16 != null) {
            checkSave(gameKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        }

        val srcRoot = SavePathSafety.checked(sourceDir)
        checkSave(Files.isDirectory(srcRoot, NOFOLLOW_LINKS), SaveErrorCode.INVALID_INPUT)
        val dstRoot = prepareFreshOutputDir(srcRoot, destDir)

        val sfoFile = SavePathSafety.resolve(sourceDir, "PARAM.SFO")
        val doc = SaveSfoDocument.parse(readBoundedBytes(sfoFile, 1_048_576))
        checkSave(doc.category == "MS", SaveErrorCode.INVALID_FORMAT)
        checkSave(
            doc.formatOf("SAVEDATA_FILE_LIST") == SaveSfoDocument.FORMAT_UTF8_SPECIAL &&
                doc.formatOf("SAVEDATA_PARAMS") == SaveSfoDocument.FORMAT_UTF8_SPECIAL,
            SaveErrorCode.INVALID_FORMAT,
        )

        val gameKeyCopy = gameKey16?.copyOf()
        val fuseCopy = keys.fuseId16
        val rng = SecureRandom()
        try {
            val sourceFiles = listRegularFilesSorted(sourceDir).filter { it.name != "PARAM.SFO" }
            val fileListBytes = ByteArray(PORTABLE_FILE_LIST_TOTAL_BYTES)
            var listSlot = 0

            for (srcFile in sourceFiles) {
                cancel.check()
                val name = srcFile.name
                val destFile = SavePathSafety.resolve(dstRoot.toFile(), name)
                val shouldEncrypt = mode != 0 && name in protectedFileNames

                if (shouldEncrypt) {
                    checkSave(listSlot < PORTABLE_FILE_LIST_ENTRIES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    val asciiName = name.toByteArray(Charsets.US_ASCII)
                    checkSave(asciiName.size <= 12, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    val plain = readBoundedBytes(srcFile, Classic2ContainerTools.MAX_ANTI_BOMB_BYTES)
                    val seed16 = ByteArray(16).also(rng::nextBytes)
                    val (encryptedOnDisk, fileMac16) = encryptPortablePayloadAndMac(
                        plain = plain,
                        fileSeed16 = seed16,
                        oddMode = mode,
                        keys = keys,
                        gameKey16 = gameKeyCopy,
                        fuseId16 = fuseCopy,
                    )
                    try {
                        createNew(destFile) { out -> out.write(encryptedOnDisk) }
                        val entryOff = listSlot * PORTABLE_FILE_LIST_ENTRY_BYTES
                        asciiName.copyInto(fileListBytes, entryOff)
                        fileMac16.copyInto(fileListBytes, entryOff + 13)
                        listSlot++
                    } finally {
                        seed16.fill(0)
                        fileMac16.fill(0)
                    }
                } else {
                    val raw = readBoundedBytes(srcFile, Classic2ContainerTools.MAX_ANTI_BOMB_BYTES)
                    createNew(destFile) { out -> out.write(raw) }
                    if (mode == 0 && name in protectedFileNames && listSlot < PORTABLE_FILE_LIST_ENTRIES) {
                        val asciiName = name.toByteArray(Charsets.US_ASCII)
                        if (asciiName.size <= 12) {
                            asciiName.copyInto(fileListBytes, listSlot * PORTABLE_FILE_LIST_ENTRY_BYTES)
                            listSlot++
                        }
                    }
                }
            }

            doc.setRawFixed("SAVEDATA_FILE_LIST", fileListBytes)
            val paramsBytes = buildPortableSavedataParams(
                doc = doc,
                oddMode = mode,
                keys = keys,
                gameKey16 = gameKeyCopy,
                fuseId16 = fuseCopy,
            )
            doc.setRawFixed("SAVEDATA_PARAMS", paramsBytes)

            val destSfo = SavePathSafety.resolve(dstRoot.toFile(), "PARAM.SFO")
            createNew(destSfo) { out -> out.write(doc.toBytes()) }
        } finally {
            gameKeyCopy?.fill(0)
            fuseCopy?.fill(0)
        }
    }

    fun decryptPortableData(
        sourceDir: File,
        destDir: File,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray? = null,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        val inspection = inspectPortableSave(sourceDir)
        if (inspection.hasPgdFiles) {
            throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT, detail = "PGD DRM container detected in SAVEDATA.")
        }
        val oddMode = inspection.dataMode
        if (oddMode == 3 || oddMode == 5) {
            checkSave(gameKey16 != null, SaveErrorCode.MISSING_KEY)
            checkSave(gameKey16!!.size == 16, SaveErrorCode.INVALID_INPUT)
        } else if (gameKey16 != null) {
            checkSave(gameKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        }

        val srcRoot = SavePathSafety.checked(sourceDir)
        val dstRoot = prepareFreshOutputDir(srcRoot, destDir)

        val sfoFile = SavePathSafety.resolve(sourceDir, "PARAM.SFO")
        val doc = SaveSfoDocument.parse(readBoundedBytes(sfoFile, 1_048_576))
        val rawFileList = doc.raw("SAVEDATA_FILE_LIST")
        val rawParams = doc.raw("SAVEDATA_PARAMS")

        val gameKeyCopy = gameKey16?.copyOf()
        val fuseCopy = keys.fuseId16
        try {
            if (oddMode != 0) {
                checkSave(
                    rawParams != null && rawParams.size == PORTABLE_SAVEDATA_PARAMS_BYTES &&
                        rawFileList != null && rawFileList.size == PORTABLE_FILE_LIST_TOTAL_BYTES,
                    SaveErrorCode.CORRUPT_HEADER,
                )
                if (inspection.isConsoleFuseBound && fuseCopy == null) {
                    throw SaveKitException(SaveErrorCode.MISSING_KEY)
                }
                verifyPortableSavedataParams(
                    doc = doc,
                    storedParams128 = rawParams!!,
                    oddMode = oddMode,
                    isFuseBound = inspection.isConsoleFuseBound,
                    keys = keys,
                    gameKey16 = gameKeyCopy,
                    fuseId16 = fuseCopy,
                )
            }

            val expectedMacsByFile = LinkedHashMap<String, ByteArray>()
            if (rawFileList != null && oddMode != 0) {
                for (info in inspection.listedFiles) {
                    if (info.hasNonZeroMac) {
                        val off = info.slotIndex * PORTABLE_FILE_LIST_ENTRY_BYTES + 13
                        expectedMacsByFile[info.fileName] = rawFileList.copyOfRange(off, off + 16)
                    }
                }
            }

            for (srcFile in listRegularFilesSorted(sourceDir)) {
                cancel.check()
                val name = srcFile.name
                val destFile = SavePathSafety.resolve(dstRoot.toFile(), name)
                val expectedMac = expectedMacsByFile[name]
                if (oddMode != 0 && expectedMac != null) {
                    val encBytes = readBoundedBytes(srcFile, Classic2ContainerTools.MAX_ANTI_BOMB_BYTES)
                    val plain = decryptPortablePayloadAndVerifyMac(
                        encryptedOnDisk = encBytes,
                        expectedMac16 = expectedMac,
                        oddMode = oddMode,
                        keys = keys,
                        gameKey16 = gameKeyCopy,
                        fuseId16 = if (inspection.isConsoleFuseBound) fuseCopy else null,
                    )
                    createNew(destFile) { out -> out.write(plain) }
                } else if (name != "PARAM.SFO") {
                    val raw = readBoundedBytes(srcFile, Classic2ContainerTools.MAX_ANTI_BOMB_BYTES)
                    createNew(destFile) { out -> out.write(raw) }
                }
            }

            // Write updated Mode-0 unlocked PARAM.SFO in the decrypted output folder
            if (rawFileList != null && doc.formatOf("SAVEDATA_FILE_LIST") == SaveSfoDocument.FORMAT_UTF8_SPECIAL) {
                val cleanList = rawFileList.copyOf()
                for (slot in 0 until PORTABLE_FILE_LIST_ENTRIES) {
                    cleanList.fill(0, slot * PORTABLE_FILE_LIST_ENTRY_BYTES + 13, (slot + 1) * PORTABLE_FILE_LIST_ENTRY_BYTES)
                }
                doc.setRawFixed("SAVEDATA_FILE_LIST", cleanList)
            }
            if (rawParams != null && doc.formatOf("SAVEDATA_PARAMS") == SaveSfoDocument.FORMAT_UTF8_SPECIAL) {
                doc.setRawFixed("SAVEDATA_PARAMS", ByteArray(PORTABLE_SAVEDATA_PARAMS_BYTES))
            }
            val destSfo = SavePathSafety.resolve(dstRoot.toFile(), "PARAM.SFO")
            createNew(destSfo) { out -> out.write(doc.toBytes()) }
        } finally {
            gameKeyCopy?.fill(0)
            fuseCopy?.fill(0)
        }
    }

    // =========================================================================
    // Internal Cryptographic Primitives (ZERO hardcoded proprietary keys)
    // =========================================================================

    private fun validateSymmetricSigningMaterial(
        key16: ByteArray,
        iv16: ByteArray,
        salt20: ByteArray,
        headerSalt20: ByteArray?,
    ) {
        checkSave(key16.size == 16 && iv16.size == 16 && salt20.size == 20, SaveErrorCode.INVALID_INPUT)
        if (headerSalt20 != null) checkSave(headerSalt20.size == 20, SaveErrorCode.INVALID_INPUT)
    }

    private fun computeSymmetricContainerHmac(
        containerWithZeroedSig: ByteArray,
        headerSalt20: ByteArray,
        key16: ByteArray,
        iv16: ByteArray,
        salt20: ByteArray,
    ): ByteArray {
        val keyCopy = key16.copyOf()
        val ivCopy = iv16.copyOf()
        val saltCopy = salt20.copyOf()
        val saltBlock16 = headerSalt20.copyOfRange(0, 16)
        var dec16: ByteArray? = null
        var enc16: ByteArray? = null
        val derivedHmacKey20 = ByteArray(20)

        try {
            val secretKey = SecretKeySpec(keyCopy, "AES")
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(ivCopy))
            dec16 = cipher.doFinal(saltBlock16)

            cipher.init(Cipher.ENCRYPT_MODE, secretKey, IvParameterSpec(ivCopy))
            enc16 = cipher.doFinal(saltBlock16)

            for (i in 0 until 16) {
                derivedHmacKey20[i] = (dec16[i].toInt() xor saltCopy[i].toInt()).toByte()
            }
            for (i in 0 until 4) {
                derivedHmacKey20[16 + i] =
                    (enc16[i].toInt() xor headerSalt20[16 + i].toInt() xor saltCopy[16 + i].toInt()).toByte()
            }

            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(derivedHmacKey20, "HmacSHA1"))
            return mac.doFinal(containerWithZeroedSig)
        } finally {
            keyCopy.fill(0)
            ivCopy.fill(0)
            saltCopy.fill(0)
            saltBlock16.fill(0)
            dec16?.fill(0)
            enc16?.fill(0)
            derivedHmacKey20.fill(0)
        }
    }

    private fun decodePortableModeByte(modeByte: Int, rawParams: ByteArray?): Triple<Int, Int, Boolean> {
        if (modeByte == 0) return Triple(0, 0, false)
        val hi = (modeByte ushr 4) and 0x0F
        val lo = modeByte and 0x0F
        val hasFuseMac = rawParams != null && (0x30 until 0x40).any { rawParams[it] != 0.toByte() }
        val fuseFlag = ((modeByte and 0x02) != 0) || hasFuseMac
        return when {
            hi >= 4 || lo == 5 -> Triple(5, 6, fuseFlag)
            hi in 2..3 || lo == 3 -> Triple(3, 4, fuseFlag)
            hi == 1 || lo == 1 -> Triple(1, 2, fuseFlag)
            else -> throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT)
        }
    }

    private fun encodePortableModeByte(oddMode: Int, fuseBound: Boolean): Byte {
        if (oddMode == 0) return 0
        val hi = when (oddMode) {
            1 -> 0x10
            3 -> 0x20
            5 -> 0x40
            else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
        val lo = if (fuseBound) 0x03 else 0x01
        return (hi or lo).toByte()
    }

    private fun derivePortableModeBaseKey16(
        modeOrSubMode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
    ): ByteArray {
        val rawModeKey = when (modeOrSubMode) {
            1, 2 -> keys.sdKeyMode1_16
            3, 4 -> keys.sdKeyMode3_16
            5, 6 -> keys.sdKeyMode5_16
            else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
        if (modeOrSubMode <= 2) return rawModeKey
        val gk = gameKey16 ?: run {
            rawModeKey.fill(0)
            throw SaveKitException(SaveErrorCode.MISSING_KEY)
        }
        for (i in 0 until 16) {
            rawModeKey[i] = (rawModeKey[i].toInt() xor gk[i].toInt()).toByte()
        }
        return rawModeKey
    }

    private fun derivePortableSessionKeys(
        oddMode: Int,
        fileSeed16: ByteArray,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
        fuseId16: ByteArray?,
    ): Triple<ByteArray, ByteArray, ByteArray> {
        val base16 = derivePortableModeBaseKey16(oddMode, keys, gameKey16)
        val kirkCipher = keys.kirkCipherKey16
        val kirkMac = keys.kirkMacKey16 ?: kirkCipher.copyOf()
        val encInput = ByteArray(16)
        val ivInput = ByteArray(16)
        val macInput = ByteArray(16)

        try {
            for (i in 0 until 16) {
                val fuseByte = fuseId16?.get(i)?.toInt() ?: 0
                val tag = (oddMode * 37 + i) and 0xFF
                encInput[i] = (base16[i].toInt() xor fileSeed16[i].toInt() xor fuseByte xor tag).toByte()
                ivInput[i] = (fileSeed16[i].toInt() xor ((oddMode xor 0x5A) + i * 13)).toByte()
                macInput[i] = (base16[i].toInt() xor fuseByte xor ((oddMode or 0x80) + i * 7)).toByte()
            }
            val encKey16 = aesEcbSingleBlock(kirkCipher, encInput)
            val iv16 = aesEcbSingleBlock(kirkCipher, ivInput)
            val macKey16 = aesEcbSingleBlock(kirkMac, macInput)
            return Triple(encKey16, iv16, macKey16)
        } finally {
            base16.fill(0)
            kirkCipher.fill(0)
            kirkMac.fill(0)
            encInput.fill(0)
            ivInput.fill(0)
            macInput.fill(0)
        }
    }

    private fun derivePortableSfoMacKey16(
        evenSubMode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
        fuseId16: ByteArray?,
    ): ByteArray {
        checkSave(evenSubMode in setOf(2, 4, 6), SaveErrorCode.INVALID_INPUT)
        val base16 = derivePortableModeBaseKey16(evenSubMode, keys, if (evenSubMode >= 4) gameKey16 else null)
        val kirkCipher = keys.kirkCipherKey16
        val kirkMac = keys.kirkMacKey16 ?: kirkCipher.copyOf()
        val block = ByteArray(16)
        try {
            for (i in 0 until 16) {
                val fuseByte = fuseId16?.get(i)?.toInt() ?: 0
                block[i] = (base16[i].toInt() xor fuseByte xor ((evenSubMode * 29 + i * 11) and 0xFF)).toByte()
            }
            return aesEcbSingleBlock(kirkMac, block)
        } finally {
            base16.fill(0)
            kirkCipher.fill(0)
            kirkMac.fill(0)
            block.fill(0)
        }
    }

    private fun encryptPortablePayloadAndMac(
        plain: ByteArray,
        fileSeed16: ByteArray,
        oddMode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
        fuseId16: ByteArray?,
    ): Pair<ByteArray, ByteArray> {
        val (encKey16, iv16, macKey16) = derivePortableSessionKeys(oddMode, fileSeed16, keys, gameKey16, fuseId16)
        try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey16, "AES"), IvParameterSpec(iv16))
            val ciphertext = cipher.doFinal(plain)
            val onDisk = ByteArray(16 + ciphertext.size)
            fileSeed16.copyInto(onDisk, 0)
            ciphertext.copyInto(onDisk, 16)
            val mac16 = aes128Cmac(macKey16, onDisk)
            return onDisk to mac16
        } finally {
            encKey16.fill(0)
            iv16.fill(0)
            macKey16.fill(0)
        }
    }

    private fun decryptPortablePayloadAndVerifyMac(
        encryptedOnDisk: ByteArray,
        expectedMac16: ByteArray,
        oddMode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
        fuseId16: ByteArray?,
    ): ByteArray {
        checkSave(encryptedOnDisk.size >= 32 && (encryptedOnDisk.size - 16) % 16 == 0, SaveErrorCode.INVALID_FORMAT)
        val fileSeed16 = encryptedOnDisk.copyOfRange(0, 16)
        val (encKey16, iv16, macKey16) = derivePortableSessionKeys(oddMode, fileSeed16, keys, gameKey16, fuseId16)
        try {
            val actualMac = aes128Cmac(macKey16, encryptedOnDisk)
            if (!MessageDigest.isEqual(actualMac, expectedMac16)) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey16, "AES"), IvParameterSpec(iv16))
            return try {
                cipher.doFinal(encryptedOnDisk, 16, encryptedOnDisk.size - 16)
            } catch (e: GeneralSecurityException) {
                throw SaveKitException(SaveErrorCode.KEY_MISMATCH, cause = e)
            }
        } finally {
            fileSeed16.fill(0)
            encKey16.fill(0)
            iv16.fill(0)
            macKey16.fill(0)
        }
    }

    private fun buildPortableSavedataParams(
        doc: SaveSfoDocument,
        oddMode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
        fuseId16: ByteArray?,
    ): ByteArray {
        if (oddMode == 0) return ByteArray(PORTABLE_SAVEDATA_PARAMS_BYTES)
        val evenSubMode = oddMode + 1
        val fuseBound = fuseId16 != null
        val blankParams = ByteArray(PORTABLE_SAVEDATA_PARAMS_BYTES)
        blankParams[0] = encodePortableModeByte(oddMode, fuseBound)
        doc.setRawFixed("SAVEDATA_PARAMS", blankParams)
        val sfoForMac = doc.toBytes()

        val baseSubMode2Key = derivePortableSfoMacKey16(2, keys, null, null)
        val pairedEvenKey = derivePortableSfoMacKey16(evenSubMode, keys, gameKey16, null)
        val fuseEvenKey = fuseId16?.let { derivePortableSfoMacKey16(evenSubMode, keys, gameKey16, it) }

        try {
            val outParams = blankParams.copyOf()
            aes128Cmac(baseSubMode2Key, sfoForMac).copyInto(outParams, 0x10)
            aes128Cmac(pairedEvenKey, sfoForMac).copyInto(outParams, 0x20)
            fuseEvenKey?.let { aes128Cmac(it, sfoForMac).copyInto(outParams, 0x30) }
            return outParams
        } finally {
            baseSubMode2Key.fill(0)
            pairedEvenKey.fill(0)
            fuseEvenKey?.fill(0)
        }
    }

    private fun verifyPortableSavedataParams(
        doc: SaveSfoDocument,
        storedParams128: ByteArray,
        oddMode: Int,
        isFuseBound: Boolean,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
        fuseId16: ByteArray?,
    ) {
        val evenSubMode = oddMode + 1
        val sfoCopy = SaveSfoDocument.parse(doc.toBytes())
        val blankParams = ByteArray(PORTABLE_SAVEDATA_PARAMS_BYTES)
        blankParams[0] = storedParams128[0]
        sfoCopy.setRawFixed("SAVEDATA_PARAMS", blankParams)
        val sfoForMac = sfoCopy.toBytes()

        val baseSubMode2Key = derivePortableSfoMacKey16(2, keys, null, null)
        val pairedEvenKey = derivePortableSfoMacKey16(evenSubMode, keys, gameKey16, null)
        val fuseEvenKey = if (isFuseBound) {
            val fid = fuseId16 ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
            derivePortableSfoMacKey16(evenSubMode, keys, gameKey16, fid)
        } else {
            null
        }

        try {
            val expectedBase = aes128Cmac(baseSubMode2Key, sfoForMac)
            val storedBase = storedParams128.copyOfRange(0x10, 0x20)
            checkSave(MessageDigest.isEqual(expectedBase, storedBase), SaveErrorCode.KEY_MISMATCH)

            val expectedEven = aes128Cmac(pairedEvenKey, sfoForMac)
            val storedEven = storedParams128.copyOfRange(0x20, 0x30)
            checkSave(MessageDigest.isEqual(expectedEven, storedEven), SaveErrorCode.KEY_MISMATCH)

            if (fuseEvenKey != null) {
                val expectedFuse = aes128Cmac(fuseEvenKey, sfoForMac)
                val storedFuse = storedParams128.copyOfRange(0x30, 0x40)
                checkSave(MessageDigest.isEqual(expectedFuse, storedFuse), SaveErrorCode.KEY_MISMATCH)
            }
        } finally {
            baseSubMode2Key.fill(0)
            pairedEvenKey.fill(0)
            fuseEvenKey?.fill(0)
        }
    }

    private fun aesEcbSingleBlock(key16: ByteArray, block16: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"))
        return cipher.doFinal(block16)
    }

    /** RFC 4493 AES-128-CMAC in pure JCA (`AES/ECB/NoPadding`). */
    internal fun aes128Cmac(key16: ByteArray, message: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"))
        val l = cipher.doFinal(ByteArray(16))
        val k1 = gf128Double(l)
        val k2 = gf128Double(k1)

        val nBlocks = if (message.isEmpty()) 1 else (message.size + 15) / 16
        val completeLastBlock = message.isNotEmpty() && (message.size % 16 == 0)

        val x = ByteArray(16)
        val y = ByteArray(16)
        val last = ByteArray(16)

        try {
            if (completeLastBlock) {
                val off = (nBlocks - 1) * 16
                for (i in 0 until 16) {
                    last[i] = (message[off + i].toInt() xor k1[i].toInt()).toByte()
                }
            } else {
                val off = (nBlocks - 1) * 16
                val rem = message.size - off
                for (i in 0 until rem) {
                    last[i] = message[off + i]
                }
                last[rem] = 0x80.toByte()
                for (i in 0 until 16) {
                    last[i] = (last[i].toInt() xor k2[i].toInt()).toByte()
                }
            }

            for (blk in 0 until nBlocks - 1) {
                val off = blk * 16
                for (i in 0 until 16) {
                    y[i] = (x[i].toInt() xor message[off + i].toInt()).toByte()
                }
                cipher.doFinal(y, 0, 16, x, 0)
            }
            for (i in 0 until 16) {
                y[i] = (x[i].toInt() xor last[i].toInt()).toByte()
            }
            return cipher.doFinal(y)
        } finally {
            l.fill(0)
            k1.fill(0)
            k2.fill(0)
            x.fill(0)
            y.fill(0)
            last.fill(0)
        }
    }

    private fun gf128Double(block16: ByteArray): ByteArray {
        val out = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) {
            val b = block16[i].toInt() and 0xFF
            out[i] = ((b shl 1) or carry).toByte()
            carry = (b ushr 7) and 1
        }
        if (carry != 0) {
            out[15] = (out[15].toInt() xor 0x87).toByte()
        }
        return out
    }

    private fun hasPgdHeader(file: File, size: Long): Boolean {
        if (size < 16L) return false
        val head = ByteArray(4)
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            DataInputStream(input).readFully(head)
        }
        return startsWithAscii(head, 0, PGD_MAGIC)
    }

    private fun prepareFreshOutputDir(srcRoot: Path, destDir: File): Path {
        val dst = SavePathSafety.checked(destDir)
        checkSave(dst != srcRoot && !dst.startsWith(srcRoot) && !srcRoot.startsWith(dst), SaveErrorCode.INVALID_INPUT)
        if (Files.exists(dst, NOFOLLOW_LINKS)) {
            checkSave(Files.isDirectory(dst, NOFOLLOW_LINKS), SaveErrorCode.FILE_EXISTS)
            Files.newDirectoryStream(dst).use { stream ->
                checkSave(!stream.iterator().hasNext(), SaveErrorCode.FILE_EXISTS)
            }
        } else {
            Files.createDirectories(dst)
        }
        return dst
    }

    private fun listRegularFilesSorted(dir: File): List<File> {
        val root = SavePathSafety.checked(dir)
        val out = mutableListOf<File>()
        Files.newDirectoryStream(root).use { stream ->
            for (p in stream) {
                checkSave(!Files.isSymbolicLink(p), SaveErrorCode.SYMLINK_REJECTED)
                if (Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    out.add(p.toFile())
                }
            }
        }
        return out.sortedBy { it.name }
    }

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

    private fun startsWithAscii(buf: ByteArray, offset: Int, expected: String): Boolean {
        if (offset + expected.length > buf.size) return false
        for (i in expected.indices) {
            if ((buf[offset + i].toInt() and 0xFF) != expected[i].code) return false
        }
        return true
    }
}
