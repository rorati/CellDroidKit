package dev.celldroid.isokit

import dev.celldroid.core.io.*
import dev.celldroid.core.service.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ClassicAndLegacyConvertersTest {
    @get:Rule val temp = TemporaryFolder()
    private fun file(name: String) = File(temp.root, name)

    @Test fun randomAccessAndPartialBlock() {
        val bytes = kotlin.random.Random(9).nextBytes(8301)
        bytes.fill(0, 2048, 4096)
        PspCsoConverter.compressToCso(ByteArrayByteSource(bytes), newSink(file("cso")))
        FileByteSource(file("cso")).use {
            assertArrayEquals(bytes.copyOfRange(2010, 5020), CsoSeekableSource(it).readBytesAt(2010, 3010))
            PspCsoConverter.decompressToIso(it, newSink(file("iso")))
        }
        assertArrayEquals(bytes, file("iso").readBytes())
    }

    @Test fun metadataAndCompressedInspection() {
        val raw = file("disc.iso")
        val cnf = "BOOT2 = cdrom0:\\SLUS_200.62;1\nVER = 1.00\nVMODE = NTSC"
        IsoTreeBuilder.buildToFile(listOf(IsoTreeInput.FromBytes("SYSTEM.CNF", cnf.toByteArray()),
            IsoTreeInput.FromBytes("UMD_DATA.BIN", "TEST".toByteArray())), raw)
        FileByteSource(raw).use {
            val result = ClassicDiscInspector.inspectCon2Iso(it)
            assertEquals("SLUS-20062", result.serial)
            assertEquals("NTSC", result.vmode)
            PspCsoConverter.compressToCso(it, newSink(file("compressed")))
        }
        FileByteSource(file("compressed")).use { assertEquals("TEST", ClassicDiscInspector.inspectPortableImage(it).umdData) }
    }

    @Test fun playlistsAndSubchannel() {
        val list = file("list.m3u")
        assertThrows(IllegalArgumentException::class.java) { M3uPlaylistTools.write(list, listOf("../x")) }
        M3uPlaylistTools.write(list, listOf("a.bin", "b.bin"))
        assertEquals(listOf("a.bin", "b.bin"), M3uPlaylistTools.parse(list))
        val sbi = file("a.sbi")
        sbi.writeBytes("SBI\u0000".toByteArray() + ByteArray(14).also { it[3] = 1 })
        assertEquals(1, ClassicDiscInspector.inspectSbi(sbi).recordCount)
    }

    @Test fun audioPregap() {
        val cue = file("input.cue")
        file("a.bin").writeBytes(ByteArray(2352 * 75).also { it[18] = 32 })
        file("b.bin").writeBytes(ByteArray(2352 * 3))
        cue.writeText("FILE a.bin BINARY\nTRACK 01 MODE2/2352\nINDEX 01 00:00:00\n" +
            "FILE b.bin BINARY\nTRACK 02 AUDIO\nINDEX 00 00:00:00\nINDEX 01 00:00:02")
        assertTrue(ClassicDiscInspector.inspectCueOrBin(cue).xaForm2Warning)
        MultiTrackBinCueMerger.merge(cue, file("all.bin"), file("all.cue"))
        val track = BinCueConverter.parseCue(file("all.cue")).files.single().tracks.last()
        assertEquals(75L, track.index00SectorOffset)
        assertEquals(77L, track.index01SectorOffset)
        assertEquals(CueTrackMode.AUDIO, track.mode)
    }

    @Test fun cloneAndDescriptor() {
        val img = ByteArray(2352).apply { fill(7, 16, 2064) }
        file("a.img").writeBytes(img)
        file("a.ccd").writeText("[Disc]\n[Entry 0]\nPoint=0x01\nPLBA=0\n[TRACK 1]\nMODE=1")
        CloneCdConverter.convertToIso(file("a.ccd"), file("a.iso"))
        assertArrayEquals(ByteArray(2048) { 7 }, file("a.iso").readBytes())
        val h = ByteArray(200).little().put("MEDIA DESCRIPTOR".toByteArray())
        h.put(16, 1).putShort(20, 1).putInt(80, 88).put(98, 1).putInt(108, 112)
        h.put(112, 0xaa.toByte()).put(116, 1).putInt(124, 192).putShort(128, 2352).putInt(196, 1)
        file("b.mds").writeBytes(h.array())
        file("b.mdf").writeBytes(img)
        MdfMdsConverter.convertToIsoOrBinCue(file("b.mds"), file("b.iso"))
        assertArrayEquals(file("a.iso").readBytes(), file("b.iso").readBytes())
    }

    @Test fun literalAndSectorRuns() {
        val payload = java.io.ByteArrayOutputStream()
        payload.write("ECM\u0000".toByteArray())
        val raw = java.io.ByteArrayOutputStream()
        for ((type, size) in listOf(0 to 1, 1 to 2051, 2 to 2052, 3 to 2328)) {
            val data = ByteArray(size) { it.toByte() }
            payload.write(type)
            payload.write(data)
            raw.write(if (type == 0) data else EcmDecoder.reconstruct(type, java.io.DataInputStream(data.inputStream())))
        }
        var crc = 0
        for (byte in raw.toByteArray()) {
            crc = crc xor (byte.toInt() and 255)
            repeat(8) { crc = (crc ushr 1) xor if (crc and 1 == 1) 0xd8018001.toInt() else 0 }
        }
        payload.write(byteArrayOf(-4, -1, -1, -1, 63))
        payload.write(ByteArray(4).little().putInt(crc).array())
        file("a.ecm").writeBytes(payload.toByteArray())
        EcmDecoder.decode(file("a.ecm"), file("a.bin"))
        assertArrayEquals(raw.toByteArray(), file("a.bin").readBytes())
    }

    @Test fun allPatchVersions() {
        for (v in 1..3) {
            val data = ByteArray(45000)
            val patch = ByteArray(1200).little().put("PPF${v}0".toByteArray())
            patch.position(56)
            if (v == 2) patch.putInt(data.size).put(ByteArray(1024))
            if (v == 3) patch.put(byteArrayOf(0, 0, 1, 0)).putLong(10) else patch.putInt(10)
            patch.put(1).put(55)
            if (v == 3) patch.put(0)
            file("patch").writeBytes(patch.array().copyOf(patch.position()))
            PpfPatcher.applyPatch(ByteArrayByteSource(data), file("patch"), newSink(file("out$v")))
            data[10] = 55
            assertArrayEquals(data, file("out$v").readBytes())
        }
    }

    @Test fun uncompressedContainer() {
        val bytes = ByteArray(40 + 0x100000 + 37632).little()
        bytes.putInt(0x50425000).putInt(36, 40).position(40)
        bytes.put("PSISOIMG".toByteArray()).putShort(40 + 0x4004, 37632.toShort())
        file("input").writeBytes(bytes.array())
        PbpExtractor.extractDiscImage(file("input"), file("bin"), file("cue"))
        assertEquals(37632L, file("bin").length())
    }

    @Test fun cancellationAndCollision() {
        val raw = ByteArrayByteSource(ByteArray(1048576))
        val token = AtomicCancellationToken()
        assertThrows(Exception::class.java) {
            PspCsoConverter.compressToCso(raw, newSink(file("partial")),
                listener = TaskProgressListener { token.cancel() }, cancellation = token)
        }
        assertFalse(file("partial").exists())
        val existing = file("existing").apply { writeText("keep") }
        assertThrows(Exception::class.java) { PspCsoConverter.compressToCso(raw, newSink(existing)) }
        assertEquals("keep", existing.readText())
    }

    @Test fun rejectTraversalAndSymbolicLinks() {
        val link = file("link.bin")
        val target = temp.newFile("target.bin")
        java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
        assertThrows(IllegalArgumentException::class.java) { ClassicDiscInspector.inspectCueOrBin(link) }
        val cue = file("bad.cue")
        cue.writeText("FILE ../target.bin BINARY\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        assertThrows(IllegalArgumentException::class.java) { MultiTrackBinCueMerger.merge(cue, file("bin"), file("cue")) }
        assertFalse(file("bin").exists())
    }

    @Test fun compressedContainerAndUnknownPayload() {
        val raw = ByteArray(37632) { it.toByte() }
        val stream = java.io.ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(stream).use { it.write(raw) }
        val h = ByteArray(40 + 0x100000).little()
        h.putInt(0x50425000).putInt(36, 40).position(40)
        h.put("PSISOIMG".toByteArray()).putShort(40 + 0x4004, stream.size().toShort())
        file("game").writeBytes(h.array() + stream.toByteArray())
        PbpExtractor.extractDiscImage(file("game"), file("bin"), file("cue"))
        assertArrayEquals(raw, file("bin").readBytes())
        h.put(40, 0)
        file("unsupported").writeBytes(h.array())
        assertThrows(UnsupportedDiscPayloadException::class.java) {
            PbpExtractor.extractDiscImage(file("unsupported"), file("bad.bin"), file("bad.cue"))
        }
        assertFalse(file("bad.bin").exists())
    }
}
