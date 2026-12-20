package dev.celldroid.save

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

enum class Classic2EccStatus {
    CLEAN,
    CORRECTED_DATA,
    CORRECTED_SPARE,
    UNCORRECTABLE,
}

data class Classic2IconSysInfo(
    val titleLine1: String,
    val titleLine2: String,
    val lineSplitByteOffset: Int,
    val backgroundTransparency: Int,
    val normalIconFile: String,
    val copyIconFile: String,
    val deleteIconFile: String,
) {
    val fullTitle: String
        get() = listOf(titleLine1, titleLine2).filter { it.isNotEmpty() }.joinToString("\n")
}

data class Classic2ChildEntryInfo(
    val name: String,
    val sizeBytes: Long,
    val mode: Int,
    val startCluster: Int,
    val created: Classic2Timestamp,
    val modified: Classic2Timestamp,
)

data class Classic2SaveDirectoryInfo(
    val dirName: String,
    val mode: Int,
    val isCopyProtected: Boolean,
    val fileCount: Int,
    val totalBytes: Long,
    val created: Classic2Timestamp,
    val modified: Classic2Timestamp,
    val files: List<Classic2ChildEntryInfo>,
    val iconSys: Classic2IconSysInfo?,
)

data class Classic2FsckReport(
    val isClean: Boolean,
    val sizeMib: Int,
    val hasEcc: Boolean,
    val totalAllocatableClusters: Int,
    val usedClusters: Int,
    val freeClusters: Int,
    val fatCycles: List<Int>,
    val orphanClusters: List<Int>,
    val crossLinkedClusters: List<Int>,
    val invalidPointers: List<Int>,
    val correctedEccPages: List<Int>,
    val uncorrectableEccPages: List<Int>,
)

object Classic2McfsEngine {
    const val PAGE_BYTES = 512
    const val SPARE_BYTES = 16
    const val RAW_ECC_PAGE_BYTES = PAGE_BYTES + SPARE_BYTES
    const val PAGES_PER_CLUSTER = 2
    const val CLUSTER_BYTES = PAGE_BYTES * PAGES_PER_CLUSTER
    const val PAGES_PER_ERASE_BLOCK = 16
    const val CLUSTERS_PER_ERASE_BLOCK = PAGES_PER_ERASE_BLOCK / PAGES_PER_CLUSTER
    const val FAT_ENTRIES_PER_CLUSTER = CLUSTER_BYTES / 4
    const val DIR_ENTRY_BYTES = 512
    const val ICON_SYS_MIN_BYTES = 964

    private const val FAT_ALLOC_BIT = 0x80000000u
    private const val FAT_FREE_ENTRY = 0x7FFFFFFFu
    private const val FAT_EOC_ENTRY = 0xFFFFFFFFu

    private val SUPPORTED_MIB = setOf(8, 16, 32, 64)
    private val SUPERBLOCK_PREFIX_8 = byteArrayOf(0x53, 0x6F, 0x6E, 0x79, 0x20, 0x50, 0x53, 0x32)
    private const val SUPERBLOCK_SUFFIX_20 = " Memory Card Format "
    private const val SUPERBLOCK_VERSION = "1.2.0.0"
    private val ICON_SYS_MAGIC_4 = byteArrayOf(0x50, 0x53, 0x32, 0x44)
    private val SHIFT_JIS: Charset = Charset.forName("Shift_JIS")

    private val COLUMN_PARITY_TABLE = IntArray(256) { v ->
        var cp = 0
        if ((Integer.bitCount(v and 0x55) and 1) != 0) cp = cp or 0x01
        if ((Integer.bitCount(v and 0xAA) and 1) != 0) cp = cp or 0x02
        if ((Integer.bitCount(v and 0x33) and 1) != 0) cp = cp or 0x04
        if ((Integer.bitCount(v and 0xCC) and 1) != 0) cp = cp or 0x08
        if ((Integer.bitCount(v and 0x0F) and 1) != 0) cp = cp or 0x10
        if ((Integer.bitCount(v and 0xF0) and 1) != 0) cp = cp or 0x20
        cp
    }

    fun calculateChunkEcc(data: ByteArray, offset: Int = 0): ByteArray {
        checkSave(offset >= 0 && offset + 128 <= data.size, SaveErrorCode.OUT_OF_BOUNDS)
        var lp0 = 0
        var lp1 = 0
        var cp = 0
        for (i in 0 until 128) {
            val v = data[offset + i].toInt() and 0xFF
            cp = cp xor COLUMN_PARITY_TABLE[v]
            if ((Integer.bitCount(v) and 1) != 0) {
                lp0 = lp0 xor i
                lp1 = lp1 xor (i xor 0x7F)
            }
        }
        return byteArrayOf(
            ((lp0.inv()) and 0x7F).toByte(),
            ((lp1.inv()) and 0x7F).toByte(),
            ((cp.inv()) and 0x7F).toByte(),
        )
    }

    fun calculatePageSpare(page512: ByteArray, offset: Int = 0): ByteArray {
        checkSave(offset >= 0 && offset + PAGE_BYTES <= page512.size, SaveErrorCode.OUT_OF_BOUNDS)
        val spare = ByteArray(SPARE_BYTES)
        for (chunk in 0 until 4) {
            val ecc = calculateChunkEcc(page512, offset + chunk * 128)
            ecc.copyInto(spare, chunk * 3)
        }
        return spare
    }

    fun verifyAndCorrectPageEcc(
        page512: ByteArray,
        spare16: ByteArray,
        autoCorrect: Boolean = true,
    ): Classic2EccStatus {
        checkSave(page512.size >= PAGE_BYTES && spare16.size >= 12, SaveErrorCode.INVALID_INPUT)
        var worst = Classic2EccStatus.CLEAN
        for (chunk in 0 until 4) {
            val chunkOff = chunk * 128
            val eccOff = chunk * 3
            val expected = calculateChunkEcc(page512, chunkOff)
            val d0 = (spare16[eccOff].toInt() xor expected[0].toInt()) and 0x7F
            val d1 = (spare16[eccOff + 1].toInt() xor expected[1].toInt()) and 0x7F
            val d2 = (spare16[eccOff + 2].toInt() xor expected[2].toInt()) and 0x3F
            if (d0 == 0 && d1 == 0 && d2 == 0) continue

            if ((d0 xor d1) == 0x7F && ((d2 xor (d2 ushr 1)) and 0x15) == 0x15) {
                if (autoCorrect) {
                    val bitIdx = ((d2 ushr 1) and 1) or (((d2 ushr 3) and 1) shl 1) or (((d2 ushr 5) and 1) shl 2)
                    page512[chunkOff + d0] = (page512[chunkOff + d0].toInt() xor (1 shl bitIdx)).toByte()
                }
                if (worst == Classic2EccStatus.CLEAN || worst == Classic2EccStatus.CORRECTED_SPARE) {
                    worst = Classic2EccStatus.CORRECTED_DATA
                }
            } else if (Integer.bitCount(d0 or (d1 shl 7) or (d2 shl 14)) == 1) {
                if (autoCorrect) {
                    expected.copyInto(spare16, eccOff)
                }
                if (worst == Classic2EccStatus.CLEAN) {
                    worst = Classic2EccStatus.CORRECTED_SPARE
                }
            } else {
                return Classic2EccStatus.UNCORRECTABLE
            }
        }
        return worst
    }

    fun parseIconSys(bytes: ByteArray): Classic2IconSysInfo {
        checkSave(bytes.size >= ICON_SYS_MIN_BYTES, SaveErrorCode.INVALID_FORMAT)
        for (i in 0 until 4) {
            checkSave(bytes[i] == ICON_SYS_MAGIC_4[i], SaveErrorCode.CORRUPT_HEADER)
        }
        val buf = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        val splitRaw = buf.getShort(0x06).toInt() and 0xFFFF
        val bgAlpha = buf.getInt(0x0C)

        val titleFieldOffset = 0xC0
        val titleFieldBytes = 68
        val totalLen = findShiftJisLength(bytes, titleFieldOffset, titleFieldBytes)
        val split = splitRaw.coerceIn(0, totalLen)
        val line1 = if (split > 0) decodeShiftJisClean(bytes, titleFieldOffset, split) else ""
        val line2 = if (totalLen > split) decodeShiftJisClean(bytes, titleFieldOffset + split, totalLen - split) else ""

        val normalIcon = Classic2ContainerTools.readAsciiNullTerminated(bytes, 0x104, 64)
        val copyIcon = Classic2ContainerTools.readAsciiNullTerminated(bytes, 0x144, 64)
        val deleteIcon = Classic2ContainerTools.readAsciiNullTerminated(bytes, 0x184, 64)

        return Classic2IconSysInfo(
            titleLine1 = line1,
            titleLine2 = line2,
            lineSplitByteOffset = splitRaw,
            backgroundTransparency = bgAlpha,
            normalIconFile = normalIcon,
            copyIconFile = copyIcon,
            deleteIconFile = deleteIcon,
        )
    }

    fun createCard(destFile: File, sizeMib: Int = 8, withEcc: Boolean = true) = io {
        checkSave(sizeMib in SUPPORTED_MIB, SaveErrorCode.INVALID_INPUT)
        val destPath = SavePathSafety.checked(destFile)
        val totalClusters = (sizeMib * 1024 * 1024) / CLUSTER_BYTES
        val totalPages = totalClusters * PAGES_PER_CLUSTER
        val rawPageSize = if (withEcc) RAW_ECC_PAGE_BYTES else PAGE_BYTES

        val totalEraseBlocks = totalClusters / CLUSTERS_PER_ERASE_BLOCK
        val backupBlock1 = totalEraseBlocks - 1
        val backupBlock2 = totalEraseBlocks - 2
        val maxUsableClustersBeforeBackup = backupBlock2 * CLUSTERS_PER_ERASE_BLOCK

        val fatClustersNeeded = (totalClusters + FAT_ENTRIES_PER_CLUSTER - 1) / FAT_ENTRIES_PER_CLUSTER
        val ifcClustersNeeded = (fatClustersNeeded + FAT_ENTRIES_PER_CLUSTER - 1) / FAT_ENTRIES_PER_CLUSTER
        val ifcStartCluster = CLUSTERS_PER_ERASE_BLOCK // cluster 8 (erase block 1)
        val fatStartCluster = ifcStartCluster + ifcClustersNeeded
        val rawAfterFat = fatStartCluster + fatClustersNeeded
        val allocOffset = ((rawAfterFat + CLUSTERS_PER_ERASE_BLOCK - 1) / CLUSTERS_PER_ERASE_BLOCK) * CLUSTERS_PER_ERASE_BLOCK
        val allocEnd = maxUsableClustersBeforeBackup - allocOffset
        checkSave(allocEnd > 16, SaveErrorCode.INVALID_INPUT)

        var createdKey: Any? = null
        try {
            FileChannel.open(destPath, CREATE_NEW, READ, WRITE, NOFOLLOW_LINKS).use { channel ->
                createdKey = SaveFileIdentity.read(destFile).fileKey

                // Stream formatted blank pages with valid ECC without allocating full card in heap.
                val blankPage = ByteArray(rawPageSize)
                blankPage.fill(0xFF.toByte(), 0, PAGE_BYTES)
                if (withEcc) {
                    val blankSpare = calculatePageSpare(blankPage, 0)
                    blankSpare.copyInto(blankPage, PAGE_BYTES)
                }
                val batchPages = 128
                val batchBytes = ByteArray(rawPageSize * batchPages)
                for (p in 0 until batchPages) {
                    blankPage.copyInto(batchBytes, p * rawPageSize)
                }
                var pagesWritten = 0
                while (pagesWritten < totalPages) {
                    val count = minOf(batchPages, totalPages - pagesWritten)
                    val bb = ByteBuffer.wrap(batchBytes, 0, count * rawPageSize)
                    while (bb.hasRemaining()) channel.write(bb)
                    pagesWritten += count
                }

                val pager = PagedCardSession(channel, totalPages, withEcc)

                // Superblock at page 0 (cluster 0)
                val superPage = ByteArray(PAGE_BYTES)
                val sb = ByteBuffer.wrap(superPage).order(LITTLE_ENDIAN)
                SUPERBLOCK_PREFIX_8.copyInto(superPage, 0)
                SUPERBLOCK_SUFFIX_20.toByteArray(Charsets.US_ASCII).copyInto(superPage, 8)
                SUPERBLOCK_VERSION.toByteArray(Charsets.US_ASCII).copyInto(superPage, 0x1C)
                sb.putShort(0x28, PAGE_BYTES.toShort())
                sb.putShort(0x2A, PAGES_PER_CLUSTER.toShort())
                sb.putShort(0x2C, PAGES_PER_ERASE_BLOCK.toShort())
                sb.putShort(0x2E, 0xFF00.toShort())
                sb.putInt(0x30, totalClusters)
                sb.putInt(0x34, allocOffset)
                sb.putInt(0x38, allocEnd)
                sb.putInt(0x3C, 0) // rootdir_cluster = 0 (relative to alloc_offset)
                sb.putInt(0x40, backupBlock1)
                sb.putInt(0x44, backupBlock2)
                for (i in 0 until 32) {
                    val ifcCluster = if (i < ifcClustersNeeded) ifcStartCluster + i else -1
                    sb.putInt(0x50 + i * 4, ifcCluster)
                }
                for (i in 0 until 32) {
                    sb.putInt(0xD0 + i * 4, -1)
                }
                superPage[0x150] = 2
                superPage[0x151] = 0x2B
                pager.writePage(0, superPage)
                pager.writePage(1, ByteArray(PAGE_BYTES))

                // IFC clusters
                for (ifcIdx in 0 until ifcClustersNeeded) {
                    val clusterBuf = ByteArray(CLUSTER_BYTES)
                    val ib = ByteBuffer.wrap(clusterBuf).order(LITTLE_ENDIAN)
                    for (slot in 0 until FAT_ENTRIES_PER_CLUSTER) {
                        val fatIdx = ifcIdx * FAT_ENTRIES_PER_CLUSTER + slot
                        val ptr = if (fatIdx < fatClustersNeeded) fatStartCluster + fatIdx else -1
                        ib.putInt(slot * 4, ptr)
                    }
                    pager.writeCluster(ifcStartCluster + ifcIdx, clusterBuf)
                }

                // FAT clusters: cluster 0 = EOC (root directory), 1 until allocEnd = FREE
                for (fatIdx in 0 until fatClustersNeeded) {
                    val clusterBuf = ByteArray(CLUSTER_BYTES)
                    val fb = ByteBuffer.wrap(clusterBuf).order(LITTLE_ENDIAN)
                    for (slot in 0 until FAT_ENTRIES_PER_CLUSTER) {
                        val allocCluster = fatIdx * FAT_ENTRIES_PER_CLUSTER + slot
                        val value = when {
                            allocCluster == 0 -> FAT_EOC_ENTRY.toInt()
                            allocCluster < allocEnd -> FAT_FREE_ENTRY.toInt()
                            else -> 0x7FFFFFFF
                        }
                        fb.putInt(slot * 4, value)
                    }
                    pager.writeCluster(fatStartCluster + fatIdx, clusterBuf)
                }

                // Root directory at allocOffset + 0 ('.' and '..')
                val rootCluster = ByteArray(CLUSTER_BYTES)
                val ts = Classic2Timestamp()
                Classic2ContainerTools.writeDirectoryEntry(
                    target = rootCluster,
                    offset = 0,
                    mode = Classic2ContainerTools.DEFAULT_DIR_MODE,
                    length = 2,
                    cluster = 0,
                    created = ts,
                    modified = ts,
                    name = ".",
                )
                Classic2ContainerTools.writeDirectoryEntry(
                    target = rootCluster,
                    offset = DIR_ENTRY_BYTES,
                    mode = Classic2ContainerTools.DEFAULT_DIR_MODE,
                    length = 0,
                    cluster = 0,
                    created = ts,
                    modified = ts,
                    name = "..",
                )
                pager.writeCluster(allocOffset, rootCluster)
                channel.force(true)
                checkSave(createdKey == SaveFileIdentity.read(destFile).fileKey, SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        } catch (e: Exception) {
            runCatching {
                if (createdKey != null && SaveFileIdentity.read(destFile).fileKey == createdKey) {
                    Files.deleteIfExists(destPath)
                }
            }
            throw e
        }
    }

    fun convertEcc(
        source: File,
        dest: File,
        addEcc: Boolean,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        val srcPath = SavePathSafety.checked(source)
        val dstPath = SavePathSafety.checked(dest)
        checkSave(srcPath != dstPath, SaveErrorCode.INVALID_INPUT)

        val srcIdentity = SaveFileIdentity.read(source)
        val geometry = resolveCardGeometry(srcIdentity.sizeBytes)
        checkSave(geometry.hasEcc != addEcc, SaveErrorCode.INVALID_INPUT)

        var createdKey: Any? = null
        try {
            FileChannel.open(srcPath, READ, NOFOLLOW_LINKS).use { inCh ->
                // Validate superblock on page 0 first
                val superSession = PagedCardSession(inCh, geometry.totalPages, geometry.hasEcc)
                superSession.readSuperblock()

                FileChannel.open(dstPath, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { outCh ->
                    createdKey = SaveFileIdentity.read(dest).fileKey
                    val inPageSize = if (geometry.hasEcc) RAW_ECC_PAGE_BYTES else PAGE_BYTES
                    val outPageSize = if (addEcc) RAW_ECC_PAGE_BYTES else PAGE_BYTES
                    val batchPages = 128
                    val inBuf = ByteArray(inPageSize * batchPages)
                    val outBuf = ByteArray(outPageSize * batchPages)
                    val pageTmp = ByteArray(PAGE_BYTES)
                    val spareTmp = ByteArray(SPARE_BYTES)

                    var pageIdx = 0
                    while (pageIdx < geometry.totalPages) {
                        cancel.check()
                        val count = minOf(batchPages, geometry.totalPages - pageIdx)
                        readFullyAt(inCh, pageIdx.toLong() * inPageSize, inBuf, count * inPageSize)
                        for (i in 0 until count) {
                            if (addEcc) {
                                val srcOff = i * PAGE_BYTES
                                val dstOff = i * RAW_ECC_PAGE_BYTES
                                inBuf.copyInto(outBuf, dstOff, srcOff, srcOff + PAGE_BYTES)
                                val spare = calculatePageSpare(inBuf, srcOff)
                                spare.copyInto(outBuf, dstOff + PAGE_BYTES)
                            } else {
                                val srcOff = i * RAW_ECC_PAGE_BYTES
                                val dstOff = i * PAGE_BYTES
                                inBuf.copyInto(pageTmp, 0, srcOff, srcOff + PAGE_BYTES)
                                inBuf.copyInto(spareTmp, 0, srcOff + PAGE_BYTES, srcOff + RAW_ECC_PAGE_BYTES)
                                val isBlankSpare = spareTmp.all { it == 0.toByte() || it == 0xFF.toByte() } &&
                                    pageTmp.all { it == 0.toByte() || it == 0xFF.toByte() }
                                if (!isBlankSpare) {
                                    val eccStatus = verifyAndCorrectPageEcc(pageTmp, spareTmp, autoCorrect = true)
                                    checkSave(eccStatus != Classic2EccStatus.UNCORRECTABLE, SaveErrorCode.INTEGRITY_FAILED)
                                }
                                pageTmp.copyInto(outBuf, dstOff)
                            }
                        }
                        val outBb = ByteBuffer.wrap(outBuf, 0, count * outPageSize)
                        while (outBb.hasRemaining()) outCh.write(outBb)
                        pageIdx += count
                    }
                    outCh.force(true)
                    checkSave(srcIdentity == SaveFileIdentity.read(source), SaveErrorCode.FILE_IDENTITY_MISMATCH)
                    checkSave(createdKey == SaveFileIdentity.read(dest).fileKey, SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
            }
        } catch (e: Exception) {
            runCatching {
                if (createdKey != null && SaveFileIdentity.read(dest).fileKey == createdKey) {
                    Files.deleteIfExists(dstPath)
                }
            }
            throw e
        }
    }

    fun fsck(file: File): Classic2FsckReport = io {
        val path = SavePathSafety.checked(file)
        val size = SaveFileIdentity.read(file).sizeBytes
        val geom = resolveCardGeometry(size)

        FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            val session = PagedCardSession(channel, geom.totalPages, geom.hasEcc)
            val sb = session.readSuperblock()
            val fat = session.loadFatTable(sb)

            var allocatedInFat = 0
            for (c in 0 until sb.allocEnd) {
                if ((fat[c].toUInt() and FAT_ALLOC_BIT) != 0u) {
                    allocatedInFat++
                }
            }

            val fatCycles = LinkedHashSet<Int>()
            val crossLinked = LinkedHashSet<Int>()
            val invalidPointers = LinkedHashSet<Int>()
            val referencedClusters = HashSet<Int>()

            fun walkChain(startCluster: Int): List<Int> {
                if (startCluster == -1) return emptyList()
                if (startCluster !in 0 until sb.allocEnd) {
                    invalidPointers.add(startCluster)
                    return emptyList()
                }
                val chain = ArrayList<Int>()
                val inCurrentChain = HashSet<Int>()
                var cur = startCluster
                while (true) {
                    if (!inCurrentChain.add(cur)) {
                        fatCycles.add(startCluster)
                        break
                    }
                    if (!referencedClusters.add(cur)) {
                        crossLinked.add(cur)
                        break
                    }
                    val entry = fat[cur].toUInt()
                    if ((entry and FAT_ALLOC_BIT) == 0u) {
                        invalidPointers.add(cur)
                        break
                    }
                    chain.add(cur)
                    if (entry == FAT_EOC_ENTRY) break
                    val next = (entry and 0x7FFFFFFFu).toInt()
                    if (next !in 0 until sb.allocEnd) {
                        invalidPointers.add(cur)
                        break
                    }
                    cur = next
                }
                return chain
            }

            val rootClusters = walkChain(sb.rootDirCluster)
            if (rootClusters.isNotEmpty()) {
                val rootEntries = session.readDirectoryEntriesFromClusters(sb, rootClusters)
                val rootCount = rootEntries.firstOrNull()?.length ?: 0
                val limit = minOf(rootCount, rootEntries.size)
                for (i in 2 until limit) {
                    val dirEntry = rootEntries[i]
                    if (!dirEntry.exists) continue
                    if (dirEntry.isDirectory) {
                        val subClusters = walkChain(dirEntry.cluster)
                        if (subClusters.isNotEmpty()) {
                            val subEntries = session.readDirectoryEntriesFromClusters(sb, subClusters)
                            val subLimit = minOf(dirEntry.length, subEntries.size)
                            for (j in 2 until subLimit) {
                                val child = subEntries[j]
                                if (!child.exists) continue
                                if (child.length > 0 && child.cluster != -1) {
                                    walkChain(child.cluster)
                                }
                            }
                        }
                    } else if (dirEntry.isFile && dirEntry.length > 0 && dirEntry.cluster != -1) {
                        walkChain(dirEntry.cluster)
                    }
                }
            }

            val orphans = ArrayList<Int>()
            for (c in 0 until sb.allocEnd) {
                if ((fat[c].toUInt() and FAT_ALLOC_BIT) != 0u && c !in referencedClusters) {
                    orphans.add(c)
                }
            }

            // Check ECC on allocated data clusters as well
            if (geom.hasEcc) {
                val dummyPage = ByteArray(PAGE_BYTES)
                for (c in referencedClusters) {
                    val absCluster = sb.allocOffset + c
                    session.readPage(absCluster * PAGES_PER_CLUSTER, dummyPage)
                    session.readPage(absCluster * PAGES_PER_CLUSTER + 1, dummyPage)
                }
            }

            val correctedPages = session.correctedPages.sorted()
            val uncorrectablePages = session.uncorrectablePages.sorted()
            val clean = fatCycles.isEmpty() &&
                orphans.isEmpty() &&
                crossLinked.isEmpty() &&
                invalidPointers.isEmpty() &&
                uncorrectablePages.isEmpty()

            Classic2FsckReport(
                isClean = clean,
                sizeMib = geom.sizeMib,
                hasEcc = geom.hasEcc,
                totalAllocatableClusters = sb.allocEnd,
                usedClusters = allocatedInFat,
                freeClusters = sb.allocEnd - allocatedInFat,
                fatCycles = fatCycles.toList(),
                orphanClusters = orphans,
                crossLinkedClusters = crossLinked.toList(),
                invalidPointers = invalidPointers.toList(),
                correctedEccPages = correctedPages,
                uncorrectableEccPages = uncorrectablePages,
            )
        }
    }

    fun listDirectories(file: File): List<Classic2SaveDirectoryInfo> = io {
        val path = SavePathSafety.checked(file)
        val geom = resolveCardGeometry(SaveFileIdentity.read(file).sizeBytes)

        FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            val session = PagedCardSession(channel, geom.totalPages, geom.hasEcc)
            val sb = session.readSuperblock()
            val fat = session.loadFatTable(sb)

            val rootClusters = session.followFatChainStrict(sb, fat, sb.rootDirCluster)
            val rootEntries = session.readDirectoryEntriesFromClusters(sb, rootClusters)
            checkSave(rootEntries.isNotEmpty(), SaveErrorCode.CORRUPT_HEADER)
            val rootValidCount = minOf(rootEntries[0].length, rootEntries.size)

            val result = mutableListOf<Classic2SaveDirectoryInfo>()
            for (i in 2 until rootValidCount) {
                val entry = rootEntries[i]
                if (!entry.exists || !entry.isDirectory || entry.name == "." || entry.name == "..") continue
                Classic2ContainerTools.validateEntryName(entry.name)

                val subClusters = session.followFatChainStrict(sb, fat, entry.cluster)
                val subEntries = session.readDirectoryEntriesFromClusters(sb, subClusters)
                val subCount = minOf(entry.length, subEntries.size)

                val childFiles = mutableListOf<Classic2ChildEntryInfo>()
                var totalBytes = 0L
                var iconSysInfo: Classic2IconSysInfo? = null

                for (j in 2 until subCount) {
                    val child = subEntries[j]
                    if (!child.exists || !child.isFile) continue
                    Classic2ContainerTools.validateEntryName(child.name)
                    val childSize = child.length.toLong() and 0xFFFFFFFFL
                    totalBytes += childSize
                    childFiles.add(
                        Classic2ChildEntryInfo(
                            name = child.name,
                            sizeBytes = childSize,
                            mode = child.mode,
                            startCluster = child.cluster,
                            created = child.created,
                            modified = child.modified,
                        ),
                    )
                    if (child.name.equals("icon.sys", ignoreCase = true) && childSize in ICON_SYS_MIN_BYTES.toLong()..65536L) {
                        val iconBytes = session.readFileBytes(sb, fat, child.cluster, childSize.toInt())
                        iconSysInfo = runCatching { parseIconSys(iconBytes) }.getOrNull()
                    }
                }

                result.add(
                    Classic2SaveDirectoryInfo(
                        dirName = entry.name,
                        mode = entry.mode,
                        isCopyProtected = (entry.mode and Classic2ContainerTools.DF_PROTECTED) != 0,
                        fileCount = childFiles.size,
                        totalBytes = totalBytes,
                        created = entry.created,
                        modified = entry.modified,
                        files = childFiles,
                        iconSys = iconSysInfo,
                    ),
                )
            }
            result
        }
    }

    fun extractSaveToPsu(cardFile: File, dirName: String, destPsu: File) = io {
        Classic2ContainerTools.validateEntryName(dirName)
        val path = SavePathSafety.checked(cardFile)
        val geom = resolveCardGeometry(SaveFileIdentity.read(cardFile).sizeBytes)

        val archive = FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            val session = PagedCardSession(channel, geom.totalPages, geom.hasEcc)
            val sb = session.readSuperblock()
            val fat = session.loadFatTable(sb)

            val rootClusters = session.followFatChainStrict(sb, fat, sb.rootDirCluster)
            val rootEntries = session.readDirectoryEntriesFromClusters(sb, rootClusters)
            checkSave(rootEntries.isNotEmpty(), SaveErrorCode.CORRUPT_HEADER)
            val rootValidCount = minOf(rootEntries[0].length, rootEntries.size)

            val targetDir = (2 until rootValidCount)
                .map { rootEntries[it] }
                .firstOrNull { it.exists && it.isDirectory && it.name == dirName }
                ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)

            val subClusters = session.followFatChainStrict(sb, fat, targetDir.cluster)
            val subEntries = session.readDirectoryEntriesFromClusters(sb, subClusters)
            val subCount = minOf(targetDir.length, subEntries.size)

            val files = mutableListOf<Classic2SaveFile>()
            var totalBytes = 0L
            for (j in 2 until subCount) {
                val child = subEntries[j]
                if (!child.exists || !child.isFile) continue
                Classic2ContainerTools.validateEntryName(child.name)
                checkSave(
                    child.length >= 0 && child.length.toLong() <= Classic2ContainerTools.MAX_ANTI_BOMB_BYTES - totalBytes,
                    SaveErrorCode.SIZE_LIMIT_EXCEEDED,
                )
                val payload = session.readFileBytes(sb, fat, child.cluster, child.length)
                totalBytes += child.length
                files.add(
                    Classic2SaveFile(
                        name = child.name,
                        bytes = payload,
                        mode = child.mode,
                        created = child.created,
                        modified = child.modified,
                    ),
                )
            }

            Classic2SaveArchive(
                dirName = targetDir.name,
                files = files,
                mode = targetDir.mode,
                created = targetDir.created,
                modified = targetDir.modified,
            )
        }
        Classic2ContainerTools.writePsu(archive, destPsu)
    }

    fun injectPsuIntoCard(cardFile: File, psuFile: File, destCardFile: File? = null): File = io {
        val archive = Classic2ContainerTools.readPsu(psuFile)
        mutateCardOnWorkingCopy(cardFile, destCardFile) { session, sb, fat ->
            val rootClusters = session.followFatChainStrict(sb, fat, sb.rootDirCluster).toMutableList()
            val rootEntries = session.readDirectoryEntriesFromClusters(sb, rootClusters).toMutableList()
            checkSave(rootEntries.isNotEmpty(), SaveErrorCode.CORRUPT_HEADER)
            val rootLogicalLen = rootEntries[0].length
            checkSave(rootLogicalLen >= 2 && rootLogicalLen <= rootEntries.size, SaveErrorCode.CORRUPT_HEADER)

            for (i in 2 until rootLogicalLen) {
                if (rootEntries[i].exists && rootEntries[i].name == archive.dirName) {
                    throw SaveKitException(SaveErrorCode.FILE_EXISTS)
                }
            }

            // Compute total clusters needed before allocating anything
            var reusableSlot = -1
            for (i in 2 until rootLogicalLen) {
                if (!rootEntries[i].exists) {
                    reusableSlot = i
                    break
                }
            }
            val needNewRootCluster = reusableSlot == -1 && (rootLogicalLen % 2 == 0) && (rootLogicalLen == rootEntries.size)
            val subDirEntriesTotal = 2 + archive.files.size
            val subDirClustersNeeded = (subDirEntriesTotal + 1) / 2
            val fileClustersNeeded = archive.files.sumOf { (it.sizeBytes + CLUSTER_BYTES - 1) / CLUSTER_BYTES }
            val totalClustersNeeded = (if (needNewRootCluster) 1 else 0) + subDirClustersNeeded + fileClustersNeeded

            val freePool = ArrayList<Int>(totalClustersNeeded)
            for (c in 0 until sb.allocEnd) {
                if ((fat[c].toUInt() and FAT_ALLOC_BIT) == 0u) {
                    freePool.add(c)
                    if (freePool.size == totalClustersNeeded) break
                }
            }
            checkSave(freePool.size == totalClustersNeeded, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            var poolCursor = 0
            fun allocChain(count: Int): List<Int> {
                if (count == 0) return emptyList()
                val slice = freePool.subList(poolCursor, poolCursor + count)
                poolCursor += count
                for (i in slice.indices) {
                    fat[slice[i]] = if (i + 1 < slice.size) {
                        (FAT_ALLOC_BIT or slice[i + 1].toUInt()).toInt()
                    } else {
                        FAT_EOC_ENTRY.toInt()
                    }
                }
                return slice
            }

            val rootTargetIndex = if (reusableSlot != -1) {
                reusableSlot
            } else {
                if (needNewRootCluster) {
                    val extraRoot = allocChain(1).single()
                    val prevLast = rootClusters.last()
                    fat[prevLast] = (FAT_ALLOC_BIT or extraRoot.toUInt()).toInt()
                    rootClusters.add(extraRoot)
                    session.writeCluster(sb.allocOffset + extraRoot, ByteArray(CLUSTER_BYTES))
                }
                val idx = rootLogicalLen
                rootEntries[0] = rootEntries[0].copy(length = rootLogicalLen + 1)
                session.writeSingleDirEntryInChain(sb, rootClusters, 0, rootEntries[0])
                idx
            }

            val subDirChain = allocChain(subDirClustersNeeded)
            val subDirRaw = ByteArray(subDirClustersNeeded * CLUSTER_BYTES)
            Classic2ContainerTools.writeDirectoryEntry(
                target = subDirRaw,
                offset = 0,
                mode = Classic2ContainerTools.DEFAULT_DIR_MODE,
                length = 0,
                cluster = sb.rootDirCluster,
                created = archive.created,
                modified = archive.modified,
                name = ".",
                dirEntryIndex = rootTargetIndex,
            )
            Classic2ContainerTools.writeDirectoryEntry(
                target = subDirRaw,
                offset = DIR_ENTRY_BYTES,
                mode = Classic2ContainerTools.DEFAULT_DIR_MODE,
                length = 0,
                cluster = sb.rootDirCluster,
                created = archive.created,
                modified = archive.modified,
                name = "..",
            )

            archive.files.forEachIndexed { idx, file ->
                val raw = file.bytes
                val needed = (raw.size + CLUSTER_BYTES - 1) / CLUSTER_BYTES
                val fileChain = allocChain(needed)
                val startCluster = if (fileChain.isEmpty()) -1 else fileChain.first()

                fileChain.forEachIndexed { cIdx, allocCluster ->
                    val clusterData = ByteArray(CLUSTER_BYTES)
                    val srcOff = cIdx * CLUSTER_BYTES
                    val copyLen = minOf(CLUSTER_BYTES, raw.size - srcOff)
                    if (copyLen > 0) {
                        raw.copyInto(clusterData, 0, srcOff, srcOff + copyLen)
                    }
                    session.writeCluster(sb.allocOffset + allocCluster, clusterData)
                }

                Classic2ContainerTools.writeDirectoryEntry(
                    target = subDirRaw,
                    offset = (idx + 2) * DIR_ENTRY_BYTES,
                    mode = (file.mode or Classic2ContainerTools.DF_EXISTS or Classic2ContainerTools.DF_FILE) and
                        Classic2ContainerTools.DF_DIR.inv(),
                    length = raw.size,
                    cluster = startCluster,
                    created = file.created,
                    modified = file.modified,
                    name = file.name,
                )
            }

            subDirChain.forEachIndexed { cIdx, allocCluster ->
                val slice = subDirRaw.copyOfRange(cIdx * CLUSTER_BYTES, (cIdx + 1) * CLUSTER_BYTES)
                session.writeCluster(sb.allocOffset + allocCluster, slice)
            }

            val newDirRecord = RawMcfsDirEntry(
                mode = (archive.mode or Classic2ContainerTools.DF_EXISTS or Classic2ContainerTools.DF_DIR) and
                    Classic2ContainerTools.DF_FILE.inv(),
                length = subDirEntriesTotal,
                created = archive.created,
                cluster = subDirChain.first(),
                dirEntry = 0,
                modified = archive.modified,
                name = archive.dirName,
            )
            session.writeSingleDirEntryInChain(sb, rootClusters, rootTargetIndex, newDirRecord)
            session.flushFatTable(sb, fat)
        }
    }

    fun deleteSave(cardFile: File, dirName: String, destCardFile: File? = null): File = io {
        Classic2ContainerTools.validateEntryName(dirName)
        mutateCardOnWorkingCopy(cardFile, destCardFile) { session, sb, fat ->
            val rootClusters = session.followFatChainStrict(sb, fat, sb.rootDirCluster)
            val rootEntries = session.readDirectoryEntriesFromClusters(sb, rootClusters)
            checkSave(rootEntries.isNotEmpty(), SaveErrorCode.CORRUPT_HEADER)
            val rootValidCount = minOf(rootEntries[0].length, rootEntries.size)

            val targetIdx = (2 until rootValidCount)
                .firstOrNull { rootEntries[it].exists && rootEntries[it].isDirectory && rootEntries[it].name == dirName }
                ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)

            val targetDir = rootEntries[targetIdx]
            val subClusters = session.followFatChainStrict(sb, fat, targetDir.cluster)
            val subEntries = session.readDirectoryEntriesFromClusters(sb, subClusters)
            val subValidCount = minOf(targetDir.length, subEntries.size)

            fun freeChain(chain: List<Int>) {
                for (c in chain) {
                    fat[c] = FAT_FREE_ENTRY.toInt()
                }
            }

            for (j in 2 until subValidCount) {
                val child = subEntries[j]
                if (!child.exists) continue
                if (child.length > 0 && child.cluster in 0 until sb.allocEnd) {
                    val childChain = session.followFatChainStrict(sb, fat, child.cluster)
                    freeChain(childChain)
                }
                val clearedChild = child.copy(mode = child.mode and Classic2ContainerTools.DF_EXISTS.inv())
                session.writeSingleDirEntryInChain(sb, subClusters, j, clearedChild)
            }

            freeChain(subClusters)
            val clearedDir = targetDir.copy(mode = targetDir.mode and Classic2ContainerTools.DF_EXISTS.inv())
            session.writeSingleDirEntryInChain(sb, rootClusters, targetIdx, clearedDir)
            session.flushFatTable(sb, fat)
        }
    }

    private fun mutateCardOnWorkingCopy(
        cardFile: File,
        destCardFile: File?,
        block: (PagedCardSession, McfsSuperblock, IntArray) -> Unit,
    ): File {
        val srcPath = SavePathSafety.checked(cardFile)
        val srcIdentity = SaveFileIdentity.read(cardFile)
        val geom = resolveCardGeometry(srcIdentity.sizeBytes)

        val replaceInPlace = destCardFile == null
        val workingPath: Path = if (destCardFile != null) {
            val dst = SavePathSafety.checked(destCardFile)
            checkSave(dst != srcPath, SaveErrorCode.INVALID_INPUT)
            dst
        } else {
            val parent = srcPath.parent ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            SavePathSafety.checked(parent.resolve(".${cardFile.name}.${UUID.randomUUID()}.working").toFile())
        }

        val workingFile = workingPath.toFile()
        var workingKey: Any? = null
        try {
            // Stream-copy cardFile -> workingPath via CREATE_NEW
            FileChannel.open(srcPath, READ, NOFOLLOW_LINKS).use { inCh ->
                FileChannel.open(workingPath, CREATE_NEW, READ, WRITE, NOFOLLOW_LINKS).use { workCh ->
                    workingKey = SaveFileIdentity.read(workingFile).fileKey
                    val buf = ByteBuffer.allocate(65_536)
                    var copied = 0L
                    while (copied < srcIdentity.sizeBytes) {
                        buf.clear()
                        val r = inCh.read(buf, copied)
                        checkSave(r > 0, SaveErrorCode.IO_ERROR)
                        buf.flip()
                        while (buf.hasRemaining()) workCh.write(buf)
                        copied += r
                    }
                    checkSave(srcIdentity == SaveFileIdentity.read(cardFile), SaveErrorCode.FILE_IDENTITY_MISMATCH)

                    val session = PagedCardSession(workCh, geom.totalPages, geom.hasEcc)
                    val sb = session.readSuperblock()
                    val fat = session.loadFatTable(sb)
                    block(session, sb, fat)
                    workCh.force(true)
                    checkSave(workingKey == SaveFileIdentity.read(workingFile).fileKey, SaveErrorCode.FILE_IDENTITY_MISMATCH)
                }
            }

            if (replaceInPlace) {
                try {
                    Files.move(workingPath, srcPath, ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(workingPath, srcPath, REPLACE_EXISTING)
                }
                return cardFile
            }
            return workingFile
        } catch (e: Exception) {
            runCatching {
                if (Files.exists(workingPath, NOFOLLOW_LINKS) &&
                    (workingKey == null || SaveFileIdentity.read(workingFile).fileKey == workingKey)
                ) {
                    Files.deleteIfExists(workingPath)
                }
            }
            throw e
        }
    }

    private data class CardGeometry(val sizeMib: Int, val hasEcc: Boolean, val totalPages: Int)

    private fun resolveCardGeometry(fileBytes: Long): CardGeometry {
        for (mib in SUPPORTED_MIB) {
            val clusters = (mib * 1024 * 1024) / CLUSTER_BYTES
            val pages = clusters * PAGES_PER_CLUSTER
            if (fileBytes == pages.toLong() * PAGE_BYTES) {
                return CardGeometry(mib, hasEcc = false, totalPages = pages)
            }
            if (fileBytes == pages.toLong() * RAW_ECC_PAGE_BYTES) {
                return CardGeometry(mib, hasEcc = true, totalPages = pages)
            }
        }
        throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
    }

    private data class McfsSuperblock(
        val totalClusters: Int,
        val allocOffset: Int,
        val allocEnd: Int,
        val rootDirCluster: Int,
        val ifcList: IntArray,
    )

    private data class RawMcfsDirEntry(
        val mode: Int,
        val length: Int,
        val created: Classic2Timestamp,
        val cluster: Int,
        val dirEntry: Int,
        val modified: Classic2Timestamp,
        val name: String,
    ) {
        val exists: Boolean get() = (mode and Classic2ContainerTools.DF_EXISTS) != 0
        val isDirectory: Boolean get() = (mode and Classic2ContainerTools.DF_DIR) != 0
        val isFile: Boolean get() = (mode and Classic2ContainerTools.DF_FILE) != 0
    }

    private class PagedCardSession(
        private val channel: FileChannel,
        private val totalPages: Int,
        private val hasEcc: Boolean,
    ) {
        private val rawPageBytes = if (hasEcc) RAW_ECC_PAGE_BYTES else PAGE_BYTES
        private val rawBuf = ByteArray(rawPageBytes)
        private val spareBuf = ByteArray(SPARE_BYTES)
        val correctedPages = LinkedHashSet<Int>()
        val uncorrectablePages = LinkedHashSet<Int>()

        fun readPage(pageIndex: Int, dest512: ByteArray, destOffset: Int = 0) {
            checkSave(pageIndex in 0 until totalPages, SaveErrorCode.OUT_OF_BOUNDS)
            readFullyAt(channel, pageIndex.toLong() * rawPageBytes, rawBuf, rawPageBytes)
            if (hasEcc) {
                val pageSlice = rawBuf.copyOfRange(0, PAGE_BYTES)
                rawBuf.copyInto(spareBuf, 0, PAGE_BYTES, RAW_ECC_PAGE_BYTES)
                val allBlank = pageSlice.all { it == 0.toByte() || it == 0xFF.toByte() } &&
                    spareBuf.all { it == 0.toByte() || it == 0xFF.toByte() }
                if (!allBlank) {
                    when (verifyAndCorrectPageEcc(pageSlice, spareBuf, autoCorrect = true)) {
                        Classic2EccStatus.CLEAN -> {}
                        Classic2EccStatus.CORRECTED_DATA, Classic2EccStatus.CORRECTED_SPARE -> {
                            correctedPages.add(pageIndex)
                        }
                        Classic2EccStatus.UNCORRECTABLE -> {
                            uncorrectablePages.add(pageIndex)
                        }
                    }
                }
                pageSlice.copyInto(dest512, destOffset)
            } else {
                rawBuf.copyInto(dest512, destOffset, 0, PAGE_BYTES)
            }
        }

        fun writePage(pageIndex: Int, src512: ByteArray, srcOffset: Int = 0) {
            checkSave(pageIndex in 0 until totalPages, SaveErrorCode.OUT_OF_BOUNDS)
            src512.copyInto(rawBuf, 0, srcOffset, srcOffset + PAGE_BYTES)
            if (hasEcc) {
                val spare = calculatePageSpare(src512, srcOffset)
                spare.copyInto(rawBuf, PAGE_BYTES)
            }
            writeFullyAt(channel, pageIndex.toLong() * rawPageBytes, rawBuf, rawPageBytes)
        }

        fun readCluster(absClusterIndex: Int): ByteArray {
            val out = ByteArray(CLUSTER_BYTES)
            readPage(absClusterIndex * PAGES_PER_CLUSTER, out, 0)
            readPage(absClusterIndex * PAGES_PER_CLUSTER + 1, out, PAGE_BYTES)
            return out
        }

        fun writeCluster(absClusterIndex: Int, data1024: ByteArray) {
            checkSave(data1024.size == CLUSTER_BYTES, SaveErrorCode.INVALID_INPUT)
            writePage(absClusterIndex * PAGES_PER_CLUSTER, data1024, 0)
            writePage(absClusterIndex * PAGES_PER_CLUSTER + 1, data1024, PAGE_BYTES)
        }

        fun readSuperblock(): McfsSuperblock {
            val page0 = ByteArray(PAGE_BYTES)
            readPage(0, page0)
            checkSave(uncorrectablePages.isEmpty(), SaveErrorCode.CORRUPT_HEADER)
            for (i in 0 until 8) {
                checkSave(page0[i] == SUPERBLOCK_PREFIX_8[i], SaveErrorCode.CORRUPT_HEADER)
            }
            val suffix = String(page0, 8, SUPERBLOCK_SUFFIX_20.length, Charsets.US_ASCII)
            checkSave(suffix == SUPERBLOCK_SUFFIX_20, SaveErrorCode.CORRUPT_HEADER)

            val b = ByteBuffer.wrap(page0).order(LITTLE_ENDIAN)
            val pageLen = b.getShort(0x28).toInt() and 0xFFFF
            val pagesPerCluster = b.getShort(0x2A).toInt() and 0xFFFF
            val totalClusters = b.getInt(0x30)
            val allocOffset = b.getInt(0x34)
            val allocEnd = b.getInt(0x38)
            val rootCluster = b.getInt(0x3C)
            checkSave(
                pageLen == PAGE_BYTES &&
                    pagesPerCluster == PAGES_PER_CLUSTER &&
                    totalClusters * PAGES_PER_CLUSTER == totalPages &&
                    allocOffset in 1 until totalClusters &&
                    allocEnd in 1..(totalClusters - allocOffset) &&
                    rootCluster in 0 until allocEnd,
                SaveErrorCode.CORRUPT_HEADER,
            )
            val ifc = IntArray(32) { idx -> b.getInt(0x50 + idx * 4) }
            return McfsSuperblock(
                totalClusters = totalClusters,
                allocOffset = allocOffset,
                allocEnd = allocEnd,
                rootDirCluster = rootCluster,
                ifcList = ifc,
            )
        }

        private fun collectFatClusters(sb: McfsSuperblock): List<Int> {
            val fatClustersNeeded = (sb.allocEnd + FAT_ENTRIES_PER_CLUSTER - 1) / FAT_ENTRIES_PER_CLUSTER
            val fatClusters = ArrayList<Int>(fatClustersNeeded)
            for (ifcCluster in sb.ifcList) {
                if (ifcCluster <= 0 || ifcCluster >= sb.totalClusters) continue
                val ifcData = readCluster(ifcCluster)
                val ib = ByteBuffer.wrap(ifcData).order(LITTLE_ENDIAN)
                for (slot in 0 until FAT_ENTRIES_PER_CLUSTER) {
                    if (fatClusters.size >= fatClustersNeeded) break
                    val ptr = ib.getInt(slot * 4)
                    if (ptr <= 0 || ptr == -1) break
                    checkSave(ptr in 1 until sb.totalClusters, SaveErrorCode.CORRUPT_HEADER)
                    fatClusters.add(ptr)
                }
                if (fatClusters.size >= fatClustersNeeded) break
            }
            checkSave(fatClusters.size == fatClustersNeeded, SaveErrorCode.CORRUPT_HEADER)
            return fatClusters
        }

        fun loadFatTable(sb: McfsSuperblock): IntArray {
            val fatClusters = collectFatClusters(sb)
            val fat = IntArray(sb.allocEnd)
            var filled = 0
            for (fc in fatClusters) {
                val raw = readCluster(fc)
                val fb = ByteBuffer.wrap(raw).order(LITTLE_ENDIAN)
                for (slot in 0 until FAT_ENTRIES_PER_CLUSTER) {
                    if (filled >= sb.allocEnd) break
                    fat[filled++] = fb.getInt(slot * 4)
                }
            }
            return fat
        }

        fun flushFatTable(sb: McfsSuperblock, fat: IntArray) {
            val fatClusters = collectFatClusters(sb)
            for (fIdx in fatClusters.indices) {
                val raw = ByteArray(CLUSTER_BYTES)
                val fb = ByteBuffer.wrap(raw).order(LITTLE_ENDIAN)
                for (slot in 0 until FAT_ENTRIES_PER_CLUSTER) {
                    val c = fIdx * FAT_ENTRIES_PER_CLUSTER + slot
                    val v = if (c < fat.size) fat[c] else FAT_FREE_ENTRY.toInt()
                    fb.putInt(slot * 4, v)
                }
                writeCluster(fatClusters[fIdx], raw)
            }
        }

        fun followFatChainStrict(sb: McfsSuperblock, fat: IntArray, startCluster: Int): List<Int> {
            checkSave(startCluster in 0 until sb.allocEnd, SaveErrorCode.CORRUPT_HEADER)
            val chain = ArrayList<Int>()
            val visited = HashSet<Int>()
            var cur = startCluster
            while (true) {
                checkSave(visited.add(cur), SaveErrorCode.CORRUPT_HEADER)
                val entry = fat[cur].toUInt()
                checkSave((entry and FAT_ALLOC_BIT) != 0u, SaveErrorCode.CORRUPT_HEADER)
                chain.add(cur)
                if (entry == FAT_EOC_ENTRY) break
                val next = (entry and 0x7FFFFFFFu).toInt()
                checkSave(next in 0 until sb.allocEnd, SaveErrorCode.CORRUPT_HEADER)
                cur = next
            }
            return chain
        }

        fun readDirectoryEntriesFromClusters(sb: McfsSuperblock, chain: List<Int>): List<RawMcfsDirEntry> {
            val entries = ArrayList<RawMcfsDirEntry>(chain.size * 2)
            for (allocCluster in chain) {
                val raw = readCluster(sb.allocOffset + allocCluster)
                entries.add(decodeDirEntry(raw, 0))
                entries.add(decodeDirEntry(raw, DIR_ENTRY_BYTES))
            }
            return entries
        }

        fun writeSingleDirEntryInChain(
            sb: McfsSuperblock,
            chain: List<Int>,
            entryIndex: Int,
            entry: RawMcfsDirEntry,
        ) {
            val clusterInChain = entryIndex / 2
            val pageInCluster = entryIndex % 2
            checkSave(clusterInChain in chain.indices, SaveErrorCode.OUT_OF_BOUNDS)
            val absPage = (sb.allocOffset + chain[clusterInChain]) * PAGES_PER_CLUSTER + pageInCluster
            val pageBytes = ByteArray(PAGE_BYTES)
            Classic2ContainerTools.writeDirectoryEntry(
                target = pageBytes,
                offset = 0,
                mode = entry.mode,
                length = entry.length,
                cluster = entry.cluster,
                created = entry.created,
                modified = entry.modified,
                name = entry.name,
                dirEntryIndex = entry.dirEntry,
            )
            writePage(absPage, pageBytes)
        }

        fun readFileBytes(sb: McfsSuperblock, fat: IntArray, startCluster: Int, byteLength: Int): ByteArray {
            if (byteLength == 0) return ByteArray(0)
            checkSave(byteLength in 0..Classic2ContainerTools.MAX_ANTI_BOMB_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            val chain = followFatChainStrict(sb, fat, startCluster)
            val expectedClusters = (byteLength + CLUSTER_BYTES - 1) / CLUSTER_BYTES
            checkSave(chain.size >= expectedClusters, SaveErrorCode.CORRUPT_HEADER)
            val out = ByteArrayOutputStream(byteLength)
            var remaining = byteLength
            for (i in 0 until expectedClusters) {
                val raw = readCluster(sb.allocOffset + chain[i])
                val n = minOf(CLUSTER_BYTES, remaining)
                out.write(raw, 0, n)
                remaining -= n
            }
            checkSave(uncorrectablePages.isEmpty(), SaveErrorCode.INTEGRITY_FAILED)
            return out.toByteArray()
        }

        private fun decodeDirEntry(buf: ByteArray, offset: Int): RawMcfsDirEntry {
            val b = ByteBuffer.wrap(buf).order(LITTLE_ENDIAN)
            return RawMcfsDirEntry(
                mode = b.getShort(offset).toInt() and 0xFFFF,
                length = b.getInt(offset + 0x04),
                created = Classic2Timestamp.decode(buf, offset + 0x08),
                cluster = b.getInt(offset + 0x10),
                dirEntry = b.getInt(offset + 0x14),
                modified = Classic2Timestamp.decode(buf, offset + 0x18),
                name = Classic2ContainerTools.readAsciiNullTerminated(buf, offset + 0x40, 32),
            )
        }
    }

    private fun readFullyAt(channel: FileChannel, position: Long, target: ByteArray, length: Int) {
        val bb = ByteBuffer.wrap(target, 0, length)
        var pos = position
        while (bb.hasRemaining()) {
            val r = channel.read(bb, pos)
            checkSave(r > 0, SaveErrorCode.IO_ERROR)
            pos += r
        }
    }

    private fun writeFullyAt(channel: FileChannel, position: Long, src: ByteArray, length: Int) {
        val bb = ByteBuffer.wrap(src, 0, length)
        var pos = position
        while (bb.hasRemaining()) {
            val w = channel.write(bb, pos)
            checkSave(w > 0, SaveErrorCode.IO_ERROR)
            pos += w
        }
    }

    private fun findShiftJisLength(buf: ByteArray, offset: Int, maxLen: Int): Int {
        var len = 0
        while (len < maxLen) {
            val b0 = buf[offset + len].toInt() and 0xFF
            if (b0 == 0) break
            val isLead = (b0 in 0x81..0x9F) || (b0 in 0xE0..0xFC)
            if (isLead) {
                if (len + 1 >= maxLen || buf[offset + len + 1] == 0.toByte()) break
                len += 2
            } else {
                len += 1
            }
        }
        return len
    }

    private fun decodeShiftJisClean(buf: ByteArray, offset: Int, len: Int): String {
        if (len <= 0) return ""
        val decoded = String(buf, offset, len, SHIFT_JIS)
        return buildString(decoded.length) {
            for (ch in decoded) {
                when (ch) {
                    '\u0000' -> break
                    '\u3000' -> append(' ')
                    in '\uFF01'..'\uFF5E' -> append((ch.code - 0xFEE0).toChar())
                    else -> append(ch)
                }
            }
        }.trim()
    }
}
