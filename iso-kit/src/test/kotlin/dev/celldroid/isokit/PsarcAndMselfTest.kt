package dev.celldroid.isokit

import dev.celldroid.core.io.ByteArrayByteSource
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.service.TaskCancelledException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random

class PsarcAndMselfTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun file(name: String): File = File(temp.root, name)

    @Test
    fun psarcZlibRoundTripPreservesManifestOrderAndSupportsSelectiveExtract() {
        val src = temp.newFolder("psarc_src")
        val alphaData = ("Repeatable text block for zlib compression! ".repeat(1200)).toByteArray(Charsets.UTF_8)
        val betaData = Random(42).nextBytes(22_000) // incompressible raw block path
        val emptyData = ByteArray(0)
        val nestedData = ByteArray(40_000) { (it % 29).toByte() }

        File(src, "a_alpha.txt").writeBytes(alphaData)
        File(src, "z_beta.bin").writeBytes(betaData)
        File(src, "empty.dat").writeBytes(emptyData)
        File(src, "dir/sub/nested.bin").apply { parentFile!!.mkdirs(); writeBytes(nestedData) }

        val psarc = file("sample_zlib.psarc")
        val packResult = PsarcArchiveTools.pack(
            sourceDir = src,
            outputFile = psarc,
            compression = PsarcCompression.ZLIB,
            blockSize = 16_384,
            flags = PsarcArchiveTools.FLAG_RELATIVE,
        )
        assertEquals(4, packResult.entryCount)
        assertEquals(PsarcCompression.ZLIB, packResult.compression)
        assertEquals(16_384, packResult.blockSize)
        assertTrue(psarc.length() < packResult.totalUncompressedBytes)

        val info = PsarcArchiveTools.inspect(psarc)
        assertEquals(1, info.versionMajor)
        assertEquals(4, info.versionMinor)
        assertEquals(PsarcCompression.ZLIB, info.compression)
        assertEquals(16_384, info.blockSize)
        assertEquals(listOf("a_alpha.txt", "dir/sub/nested.bin", "empty.dat", "z_beta.bin"), info.entries.map { it.path })

        val expectedMd5 = MessageDigest.getInstance("MD5").digest("a_alpha.txt".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals(expectedMd5, info.entries.first().md5Hex)

        // Full extract + manifest export
        val outFull = file("psarc_out_full")
        val manifestFile = file("psarc_manifest.json")
        val extResult = PsarcArchiveTools.extract(psarc, outFull, writeManifestFile = manifestFile)
        assertEquals(4, extResult.extractedFiles)
        assertEquals(manifestFile, extResult.manifestFile)
        assertArrayEquals(alphaData, File(outFull, "a_alpha.txt").readBytes())
        assertArrayEquals(betaData, File(outFull, "z_beta.bin").readBytes())
        assertArrayEquals(emptyData, File(outFull, "empty.dat").readBytes())
        assertArrayEquals(nestedData, File(outFull, "dir/sub/nested.bin").readBytes())

        // CREATE_NEW prevents silently overwriting existing files
        assertThrows(IllegalArgumentException::class.java) {
            PsarcArchiveTools.extract(psarc, outFull)
        }

        // Selective extraction
        val outSelective = file("psarc_out_sel")
        val selRes = PsarcArchiveTools.extract(psarc, outSelective, selectedPaths = setOf("dir/sub"))
        assertEquals(1, selRes.extractedFiles)
        assertArrayEquals(nestedData, File(outSelective, "dir/sub/nested.bin").readBytes())
        assertFalse(File(outSelective, "a_alpha.txt").exists())

        // Repack with custom non-alphabetical manifest order
        val customManifestFile = file("custom_order.json")
        PsarcArchiveTools.writeManifest(
            PsarcManifest(
                compression = PsarcCompression.ZLIB,
                blockSize = 16_384,
                archiveFlags = PsarcArchiveTools.FLAG_RELATIVE,
                entries = listOf("z_beta.bin", "dir/sub/nested.bin", "empty.dat", "a_alpha.txt"),
            ),
            customManifestFile,
        )
        val repacked = file("repacked_ordered.psarc")
        PsarcArchiveTools.packFromManifest(outFull, repacked, customManifestFile)
        val repackedInfo = PsarcArchiveTools.inspect(repacked)
        assertEquals(
            listOf("z_beta.bin", "dir/sub/nested.bin", "empty.dat", "a_alpha.txt"),
            repackedInfo.entries.map { it.path },
        )
    }

    @Test
    fun psarcLzmaRoundTripWithAbsoluteFlagsAndMultiBlockPayloads() {
        val src = temp.newFolder("psarc_lzma_src")
        val bigCompressible = ByteArray(100_000) { i -> ((i / 17) and 0xFF).toByte() }
        val randomIncompressible = Random(7).nextBytes(5_000)
        File(src, "assets/mesh.dat").apply { parentFile!!.mkdirs(); writeBytes(bigCompressible) }
        File(src, "assets/noise.bin").writeBytes(randomIncompressible)

        val psarc = file("sample_lzma.psarc")
        val packRes = PsarcArchiveTools.pack(
            sourceDir = src,
            outputFile = psarc,
            compression = PsarcCompression.LZMA,
            blockSize = 32_768,
            flags = PsarcArchiveTools.FLAG_ABSOLUTE,
        )
        assertEquals(PsarcCompression.LZMA, packRes.compression)
        assertEquals(PsarcArchiveTools.FLAG_ABSOLUTE, packRes.archiveFlags)
        assertTrue(packRes.totalCompressedBytes < packRes.totalUncompressedBytes)

        val info = PsarcArchiveTools.inspect(psarc)
        assertEquals(PsarcCompression.LZMA, info.compression)
        assertEquals(listOf("/assets/mesh.dat", "/assets/noise.bin"), info.entries.map { it.manifestPath })
        assertEquals(listOf("assets/mesh.dat", "assets/noise.bin"), info.entries.map { it.path })

        val outDir = file("psarc_lzma_out")
        val manifest = file("lzma_manifest.json")
        PsarcArchiveTools.extract(psarc, outDir, writeManifestFile = manifest)
        assertArrayEquals(bigCompressible, File(outDir, "assets/mesh.dat").readBytes())
        assertArrayEquals(randomIncompressible, File(outDir, "assets/noise.bin").readBytes())

        val readManifest = PsarcArchiveTools.readManifest(manifest)
        assertEquals(PsarcCompression.LZMA, readManifest.compression)
        assertEquals(32_768, readManifest.blockSize)
        assertEquals(PsarcArchiveTools.FLAG_ABSOLUTE, readManifest.archiveFlags)
    }

    @Test
    fun psarcRejectsPathTraversalSymlinksAndSupportsCancellation() {
        // Build minimal synthetic PSARC containing "../escape.txt" in entry 0 manifest
        val manifestBytes = "../escape.txt".toByteArray(Charsets.UTF_8)
        val payloadBytes = "bad".toByteArray(Charsets.UTF_8)
        val tocEntries = 2
        val zWidth = 2
        val tocLength = PsarcArchiveTools.HEADER_SIZE + tocEntries * PsarcArchiveTools.TOC_ENTRY_SIZE + 2 * zWidth
        val archive = ByteArray(tocLength + manifestBytes.size + payloadBytes.size)
        val bb = ByteBuffer.wrap(archive).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0, PsarcArchiveTools.MAGIC)
        bb.putShort(4, 1)
        bb.putShort(6, 4)
        bb.putInt(8, PsarcCompression.ZLIB.tagInt)
        bb.putInt(12, tocLength)
        bb.putInt(16, PsarcArchiveTools.TOC_ENTRY_SIZE)
        bb.putInt(20, tocEntries)
        bb.putInt(24, PsarcArchiveTools.DEFAULT_BLOCK_SIZE)
        bb.putInt(28, PsarcArchiveTools.FLAG_RELATIVE)
        // Entry 0 (manifest): blockIndex=0, size=manifestBytes.size, offset=tocLength
        bb.putInt(32 + 16, 0)
        archive[32 + 24] = manifestBytes.size.toByte()
        archive[32 + 29] = tocLength.toByte()
        // Entry 1 (file): blockIndex=1, size=payloadBytes.size, offset=tocLength+manifestBytes.size
        bb.putInt(62 + 16, 1)
        archive[62 + 24] = payloadBytes.size.toByte()
        archive[62 + 29] = (tocLength + manifestBytes.size).toByte()
        // zLengths (stored uncompressed since zLen == expectedLen)
        val zBase = 32 + 60
        bb.putShort(zBase, manifestBytes.size.toShort())
        bb.putShort(zBase + 2, payloadBytes.size.toShort())
        System.arraycopy(manifestBytes, 0, archive, tocLength, manifestBytes.size)
        System.arraycopy(payloadBytes, 0, archive, tocLength + manifestBytes.size, payloadBytes.size)

        assertThrows(PkgPathTraversalException::class.java) {
            ByteArrayByteSource(archive).use { PsarcArchiveTools.inspect(it) }
        }

        // Symlink inside sourceDir must be rejected by pack()
        val symDir = temp.newFolder("psarc_sym")
        val realFile = File(symDir, "real.bin").apply { writeText("ok") }
        Files.createSymbolicLink(File(symDir, "link.bin").toPath(), realFile.toPath())
        assertThrows(IllegalArgumentException::class.java) {
            PsarcArchiveTools.pack(symDir, file("sym.psarc"))
        }

        // Cancellation aborts before creating outputs
        val goodDir = temp.newFolder("psarc_cancel_src")
        File(goodDir, "file.bin").writeBytes(ByteArray(4096) { 1 })
        val cancelled = AtomicCancellationToken().apply { cancel() }
        val cancelledOut = file("cancelled.psarc")
        assertThrows(TaskCancelledException::class.java) {
            PsarcArchiveTools.pack(goodDir, cancelledOut, cancellation = cancelled)
        }
        assertFalse(cancelledOut.exists())
    }

    @Test
    fun mselfRoundTripManifestPreservationAndSafetyChecks() {
        val src = temp.newFolder("mself_src")
        val modA = ByteArray(1027) { (it * 3).toByte() }
        val modB = ByteArray(4099) { (it * 7 + 1).toByte() }
        val longPath = "modules/spu_group/very_long_subcomponent_name_exceeding_32_bytes.self"
        File(src, "alpha.self").writeBytes(modA)
        File(src, longPath).apply { parentFile!!.mkdirs(); writeBytes(modB) }

        val mself = file("bundle.mself")
        val packRes = MselfContainerTools.pack(
            sourceDir = src,
            outputFile = mself,
            formatVersion = 2,
            alignment = 64,
        )
        assertEquals(2, packRes.entryCount)
        assertEquals(2, packRes.formatVersion)
        assertEquals(64, packRes.defaultAlignment)

        val info = MselfContainerTools.inspect(mself)
        assertEquals(2, info.formatVersion)
        assertEquals(2, info.entryCount)
        assertTrue(info.entrySize > MselfContainerTools.DEFAULT_ENTRY_SIZE)
        assertTrue(info.entries.all { it.offset % 64L == 0L })

        val outDir = file("mself_out")
        val manifestFile = file("mself_manifest.json")
        val extRes = MselfContainerTools.extract(mself, outDir, writeManifestFile = manifestFile)
        assertEquals(2, extRes.extractedFiles)
        assertNotNull(extRes.manifestFile)
        assertArrayEquals(modA, File(outDir, "alpha.self").readBytes())
        assertArrayEquals(modB, File(outDir, longPath).readBytes())

        // Reorder and set custom entry flags via manifest
        val customManifest = file("mself_custom.json")
        MselfContainerTools.writeManifest(
            MselfManifest(
                formatVersion = 3,
                headerSize = 64,
                defaultAlignment = 32,
                entries = listOf(
                    MselfManifestEntry(longPath, flags = 0x1234, alignment = 128),
                    MselfManifestEntry("alpha.self", flags = 0x0007, alignment = 32),
                ),
            ),
            customManifest,
        )
        val repacked = file("repacked.mself")
        MselfContainerTools.pack(outDir, repacked, manifestFile = customManifest)
        val repackedInfo = MselfContainerTools.inspect(repacked)
        assertEquals(3, repackedInfo.formatVersion)
        assertEquals(listOf(longPath, "alpha.self"), repackedInfo.entries.map { it.path })
        assertEquals(0x1234, repackedInfo.entries[0].flags)
        assertEquals(0L, repackedInfo.entries[0].offset % 128L)
        assertEquals(0x0007, repackedInfo.entries[1].flags)

        // Overflow slice rejection
        val badOverflow = repacked.readBytes()
        val metaOffsetOfEntry0 = repackedInfo.headerSize + (repackedInfo.entrySize - 32)
        ByteBuffer.wrap(badOverflow).order(ByteOrder.BIG_ENDIAN).putLong(metaOffsetOfEntry0 + 8, Long.MAX_VALUE)
        assertThrows(MselfFormatException::class.java) {
            ByteArrayByteSource(badOverflow).use { MselfContainerTools.inspect(it) }
        }

        // Traversal path rejection
        val badTraversal = repacked.readBytes()
        val evil = "../evil.self\u0000".toByteArray(Charsets.UTF_8)
        System.arraycopy(evil, 0, badTraversal, repackedInfo.headerSize, evil.size)
        assertThrows(PkgPathTraversalException::class.java) {
            ByteArrayByteSource(badTraversal).use { MselfContainerTools.inspect(it) }
        }

        // CREATE_NEW rejects overwriting existing output container
        assertThrows(Exception::class.java) {
            MselfContainerTools.pack(outDir, repacked)
        }
    }
}
