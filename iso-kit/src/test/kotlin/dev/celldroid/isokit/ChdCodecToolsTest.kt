package dev.celldroid.isokit

import dev.celldroid.core.io.ByteArrayByteSource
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
import java.security.MessageDigest
import kotlin.random.Random

class ChdCodecToolsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun file(name: String): File = File(temp.root, name)

    @Test
    fun isoToChdZlibRoundTripVerifiesSha1AndRejectsCorruption() {
        // 25 sectors (51,200 bytes) -> 4 hunks at 16,384 bytes/hunk (mixed compressible + incompressible + partial tail).
        val isoBytes = ByteArray(25 * ISO_SECTOR_SIZE)
        // Hunk 0: highly compressible
        for (i in 0 until 16_384) isoBytes[i] = (i % 13).toByte()
        // Hunk 1: incompressible random bytes (exercises COMP_NONE inside compressed map)
        val noise = Random(123).nextBytes(16_384)
        System.arraycopy(noise, 0, isoBytes, 16_384, 16_384)
        // Hunk 2 + partial Hunk 3: structured pattern
        for (i in 32_768 until isoBytes.size) isoBytes[i] = ((i / 31) and 0xFF).toByte()

        val isoFile = file("disc.iso").apply { writeBytes(isoBytes) }
        val chdFile = file("disc.chd")

        val compRes = ChdCodecTools.compressFromIsoOrBinCue(isoFile, chdFile)
        assertEquals("zlib", compRes.codecTag)
        assertEquals(isoBytes.size.toLong(), compRes.logicalBytes)
        assertEquals(ISO_SECTOR_SIZE, compRes.unitBytes)
        assertEquals(ChdCodecTools.DEFAULT_ISO_HUNK_BYTES, compRes.hunkBytes)
        assertEquals(4, compRes.totalHunks)
        assertTrue(chdFile.length() < isoFile.length())

        val info = ChdCodecTools.inspect(chdFile)
        assertEquals(5, info.version)
        assertEquals(124, info.headerLength)
        assertEquals(listOf("zlib"), info.compressors)
        assertEquals(isoBytes.size.toLong(), info.logicalBytes)
        assertEquals(1, info.metadata.size)
        assertEquals("CHT2", info.metadata.single().tag)
        assertEquals(1, info.tracks.size)
        assertEquals(25L, info.tracks.single().frames)
        assertFalse(info.hasParent)

        val expectedRawSha1 = MessageDigest.getInstance("SHA-1").digest(isoBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals(expectedRawSha1, info.rawSha1Hex)

        val restoredIso = file("restored.iso")
        val decRes = ChdCodecTools.decompressToIsoOrBinCue(chdFile, restoredIso)
        assertTrue(decRes.verifiedSha1)
        assertEquals(expectedRawSha1, decRes.rawSha1Hex)
        assertEquals(info.sha1Hex, decRes.sha1Hex)
        assertArrayEquals(isoBytes, restoredIso.readBytes())

        // Corrupt 1 byte inside hunk payload -> must fail with integrity or format error and clean up output
        val corrupted = chdFile.readBytes()
        corrupted[130] = (corrupted[130].toInt() xor 0xFF).toByte()
        val badOut = file("corrupted_out.iso")
        assertThrows(Exception::class.java) {
            ByteArrayByteSource(corrupted).use { ChdCodecTools.decompressToIsoOrBinCue(it, badOut) }
        }
        assertFalse(badOut.exists())
    }

    @Test
    fun binCueToChdCdzlRoundTripPreservesRawSectorsAndRegeneratesCue() {
        // 18 raw 2352-byte sectors: Track 01 MODE2/2352 (12 sectors) + Track 02 AUDIO (6 sectors)
        val totalSectors = 18
        val binBytes = ByteArray(totalSectors * ChdCodecTools.CD_FRAME_DATA_BYTES)
        for (s in 0 until totalSectors) {
            val base = s * ChdCodecTools.CD_FRAME_DATA_BYTES
            if (s < 12) {
                // Standard sync bytes + deterministic pattern
                binBytes[base] = 0x00
                for (k in 1..10) binBytes[base + k] = 0xFF.toByte()
                binBytes[base + 11] = 0x00
                for (k in 12 until ChdCodecTools.CD_FRAME_DATA_BYTES) {
                    binBytes[base + k] = ((s * 7 + k / 8) and 0xFF).toByte()
                }
            } else {
                // Audio track bytes
                for (k in 0 until ChdCodecTools.CD_FRAME_DATA_BYTES) {
                    binBytes[base + k] = ((s * 19 + k) and 0xFF).toByte()
                }
            }
        }

        val binFile = file("game.bin").apply { writeBytes(binBytes) }
        val cueFile = file("game.cue").apply {
            writeText(
                """
                FILE "game.bin" BINARY
                  TRACK 01 MODE2/2352
                    INDEX 01 00:00:00
                  TRACK 02 AUDIO
                    INDEX 01 00:00:12
                """.trimIndent(),
            )
        }

        val chdFile = file("game_cd.chd")
        val compRes = ChdCodecTools.compressFromIsoOrBinCue(binFile, chdFile, cueFile = cueFile)
        assertEquals("cdzl", compRes.codecTag)
        assertEquals(ChdCodecTools.CD_FRAME_TOTAL_BYTES, compRes.unitBytes)
        assertEquals(ChdCodecTools.DEFAULT_CD_HUNK_BYTES, compRes.hunkBytes)
        assertEquals(totalSectors.toLong() * ChdCodecTools.CD_FRAME_TOTAL_BYTES.toLong(), compRes.logicalBytes)
        assertEquals(3, compRes.totalHunks)

        val info = ChdCodecTools.inspect(chdFile)
        assertEquals(listOf("cdzl"), info.compressors)
        assertEquals(2, info.tracks.size)
        assertEquals("MODE2_RAW", info.tracks[0].trackType)
        assertEquals(12L, info.tracks[0].frames)
        assertEquals("AUDIO", info.tracks[1].trackType)
        assertEquals(6L, info.tracks[1].frames)

        val restoredBin = file("restored.bin")
        val restoredCue = file("restored.cue")
        val decRes = ChdCodecTools.decompressToIsoOrBinCue(chdFile, restoredBin, outputCueFile = restoredCue)
        assertTrue(decRes.verifiedSha1)
        assertNotNull(decRes.outputCueFile)
        assertArrayEquals(binBytes, restoredBin.readBytes())

        val parsedCue = BinCueConverter.parseCue(restoredCue)
        assertEquals("restored.bin", parsedCue.files.single().binFileName)
        assertEquals(2, parsedCue.files.single().tracks.size)
        assertEquals(CueTrackMode.MODE2_2352, parsedCue.files.single().tracks[0].mode)
        assertEquals(0L, parsedCue.files.single().tracks[0].index01SectorOffset)
        assertEquals(CueTrackMode.AUDIO, parsedCue.files.single().tracks[1].mode)
        assertEquals(12L, parsedCue.files.single().tracks[1].index01SectorOffset)
    }

    @Test
    fun uncompressedChdNoneDecompressesWithSparseZeroHunk() {
        val hunkBytes = ISO_SECTOR_SIZE * 2 // 4096 bytes/hunk
        val hunk0 = ByteArray(hunkBytes) // sparse zero hunk (map blockIdx = 0)
        val hunk1 = ByteArray(hunkBytes) { (it * 5 + 9).toByte() }
        val expectedRaw = hunk0 + hunk1
        val rawSha1 = MessageDigest.getInstance("SHA-1").digest(expectedRaw)
        val overallSha1 = MessageDigest.getInstance("SHA-1").digest(rawSha1)

        // Layout: 0..4095 header + map, 4096..8191 hunk1 (blockIdx = 1)
        val mapOffset = 128L
        val chdBytes = ByteArray(hunkBytes * 2)
        val bb = ByteBuffer.wrap(chdBytes).order(ByteOrder.BIG_ENDIAN)
        System.arraycopy("MComprHD".toByteArray(Charsets.US_ASCII), 0, chdBytes, 0, 8)
        bb.putInt(0x08, ChdCodecTools.HEADER_LENGTH_V5)
        bb.putInt(0x0C, ChdCodecTools.VERSION_5)
        // compressors = all 0 (NONE)
        bb.putLong(0x20, expectedRaw.size.toLong())
        bb.putLong(0x28, mapOffset)
        bb.putLong(0x30, 0L)
        bb.putInt(0x38, hunkBytes)
        bb.putInt(0x3C, ISO_SECTOR_SIZE)
        System.arraycopy(rawSha1, 0, chdBytes, 0x40, 20)
        System.arraycopy(overallSha1, 0, chdBytes, 0x54, 20)
        // Map: hunk 0 -> 0 (sparse), hunk 1 -> 1 (offset = 4096)
        bb.putInt(mapOffset.toInt(), 0)
        bb.putInt(mapOffset.toInt() + 4, 1)
        System.arraycopy(hunk1, 0, chdBytes, hunkBytes, hunkBytes)

        val outIso = file("uncompressed_out.iso")
        val res = ByteArrayByteSource(chdBytes).use { source ->
            val info = ChdCodecTools.inspect(source)
            assertTrue(info.compressors.isEmpty())
            assertEquals(2, info.totalHunks)
            ChdCodecTools.decompressToIsoOrBinCue(source, outIso)
        }
        assertEquals("NONE", res.codecTag)
        assertTrue(res.verifiedSha1)
        assertArrayEquals(expectedRaw, outIso.readBytes())
    }

    @Test
    fun unsupportedCodecsThrowChdUnsupportedCodecException() {
        for (tag in listOf("lzma", "flac", "avhu")) {
            val header = ByteArray(ChdCodecTools.HEADER_LENGTH_V5)
            val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            System.arraycopy("MComprHD".toByteArray(Charsets.US_ASCII), 0, header, 0, 8)
            bb.putInt(0x08, ChdCodecTools.HEADER_LENGTH_V5)
            bb.putInt(0x0C, ChdCodecTools.VERSION_5)
            val tagBytes = tag.toByteArray(Charsets.US_ASCII)
            System.arraycopy(tagBytes, 0, header, 0x10, 4)
            bb.putLong(0x20, 4096L)
            bb.putLong(0x28, 124L)
            bb.putLong(0x30, 0L)
            bb.putInt(0x38, 4096)
            bb.putInt(0x3C, 2048)

            val info = ByteArrayByteSource(header).use { ChdCodecTools.inspect(it) }
            assertEquals(listOf(tag), info.compressors)

            val out = file("unsupported_${tag}.iso")
            val ex = assertThrows(ChdUnsupportedCodecException::class.java) {
                ByteArrayByteSource(header).use { ChdCodecTools.decompressToIsoOrBinCue(it, out) }
            }
            assertEquals(tag, ex.codecTag)
            assertFalse(out.exists())
        }
    }
}
