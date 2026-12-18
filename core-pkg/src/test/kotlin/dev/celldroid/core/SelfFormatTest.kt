package dev.celldroid.core

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.FselfBuilder
import dev.celldroid.core.self.FselfExtractor
import dev.celldroid.core.self.SelfBuildOptions
import dev.celldroid.core.self.SelfFormatException
import dev.celldroid.core.self.SelfInspector
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.Deflater
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfFormatTest {
    @Test
    fun buildStandardAndNpdrmFselfRoundTrip() {
        val elf = buildSyntheticElf64(includeSceVersion = true)
        val elfIns = SelfInspector.inspect(elf)
        assertEquals(BinaryKind.ELF64, elfIns.kind)
        assertEquals(FselfBuilder.EM_PPC64, elfIns.elfMachine)
        assertEquals(2, elfIns.elfType)
        assertEquals(1, elfIns.programHeaderCount)

        val fself = FselfBuilder.build(elf)
        val ins = SelfInspector.inspect(fself)
        assertEquals(BinaryKind.FSELF, ins.kind)
        assertTrue(ins.isFself)
        assertFalse(ins.isNpdrm)
        assertEquals(elf.size.toLong(), ins.elfFileSize)
        assertEquals(FselfBuilder.EM_PPC64, ins.elfMachine)
        assertEquals(0x10000L, ins.entryPoint)
        assertEquals(1, ins.sections.size)
        assertEquals(true, ins.elfDigestVerified)

        val cid = "UP0001-TEST00001_00-HOMEBREW00000001"
        val npdrmSelf = FselfBuilder.build(elf, SelfBuildOptions(npdrm = true, contentId = cid))
        val npdrmIns = SelfInspector.inspect(npdrmSelf)
        assertEquals(BinaryKind.FSELF, npdrmIns.kind)
        assertTrue(npdrmIns.isNpdrm)
        assertEquals(8, npdrmIns.selfType)
        assertEquals(cid, npdrmIns.npdrmContentId)
        assertEquals(true, npdrmIns.elfDigestVerified)

        val tampered = npdrmSelf.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertEquals(false, SelfInspector.inspect(tampered).elfDigestVerified)
    }

    @Test
    fun truncatedPrefixInspectionLeavesDigestIndeterminateAndReadsHeader() {
        val elf = buildSyntheticElf64(includeSceVersion = false, payloadPad = 4096)
        val fself = FselfBuilder.build(elf)
        val prefix = fself.copyOf(1024)
        val ins = SelfInspector.inspect(prefix, totalSize = fself.size.toLong())
        assertEquals(BinaryKind.FSELF, ins.kind)
        assertTrue(ins.isTruncatedPrefix)
        assertEquals(fself.size.toLong(), ins.totalSize)
        assertNull(ins.elfDigestVerified)
        assertNotNull(ins.elfDigestHex)
        assertEquals(FselfBuilder.EM_PPC64, ins.elfMachine)
    }

    @Test
    fun buildRejectsInvalidElfHeaders() {
        val short = ByteArray(16)
        assertThrows(SelfFormatException::class.java) { FselfBuilder.build(short) }

        val badArch = buildSyntheticElf64(machine = 62) // x86_64 em vez de PPC64
        assertThrows(SelfFormatException::class.java) { FselfBuilder.build(badArch) }

        val littleEndian = buildSyntheticElf64().apply { this[5] = 1 }
        assertThrows(SelfFormatException::class.java) { FselfBuilder.build(littleEndian) }
    }

    @Test
    fun fileBuildAndPkgPrefixInspectionWorkEndToEnd() {
        val workDir = Files.createTempDirectory("selftest").toFile()
        try {
            val elfFile = File(workDir, "app.elf").apply { writeBytes(buildSyntheticElf64(includeSceVersion = true)) }
            val projDir = File(workDir, "pkgsrc").apply { mkdirs() }
            File(projDir, "PARAM.SFO").writeBytes(SfoWriter.write(SfoTemplateFactory.homebrewApp("Teste FSELF", "TEST00001")))
            val usrDir = File(projDir, "USRDIR").apply { mkdirs() }
            val eboot = File(usrDir, "EBOOT.BIN")
            val built = FselfBuilder.buildFile(elfFile, eboot, SelfBuildOptions(npdrm = true, contentId = "UP0001-TEST00001_00-0000000000000001"))
            assertEquals(BinaryKind.FSELF, built.kind)

            val fileIns = SelfInspector.inspectFile(eboot, maxPrefixBytes = 1024)
            assertEquals(true, fileIns.elfDigestVerified)

            val pkgFile = File(workDir, "test.pkg")
            PkgPacker(JvmPkgCryptoEngine()).pack(
                sourceDir = projDir,
                outputFile = pkgFile,
                options = PackOptions(contentId = "UP0001-TEST00001_00-0000000000000001"),
            )

            PkgArchive.open(pkgFile, JvmPkgCryptoEngine()).use { archive ->
                val item = archive.items.first { it.rawName == "USRDIR/EBOOT.BIN" }
                val prefix = archive.readItemPrefix(item, 1024)
                val pkgBinIns = SelfInspector.inspect(prefix, item.size)
                assertEquals(BinaryKind.FSELF, pkgBinIns.kind)
                assertEquals(item.size, pkgBinIns.totalSize)
                assertEquals("UP0001-TEST00001_00-0000000000000001", pkgBinIns.npdrmContentId)
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun unknownBytesProduceUnknownKind() {
        val raw = "not an executable".toByteArray()
        val ins = SelfInspector.inspect(raw)
        assertEquals(BinaryKind.UNKNOWN, ins.kind)
        assertFalse(ins.isValidBinary)
    }

    @Test
    fun streamingBuildFileMatchesInMemoryBuildByteForByte() {
        val workDir = Files.createTempDirectory("selftest_stream").toFile()
        try {
            val cid = "UP0001-TEST00001_00-STREAMING0000001"
            val configs = listOf(
                false to SelfBuildOptions(npdrm = false),
                true to SelfBuildOptions(npdrm = true, contentId = cid),
            )
            for ((idx, pair) in configs.withIndex()) {
                val (withSceVer, opts) = pair
                val elf = buildSyntheticElf64(includeSceVersion = withSceVer, payloadPad = 512 * 1024)
                val elfFile = File(workDir, "app_$idx.elf").apply { writeBytes(elf) }
                val outFile = File(workDir, "out_$idx.self")

                val expectedBytes = FselfBuilder.build(elf, opts)
                val builtInspection = FselfBuilder.buildFile(elfFile, outFile, opts)

                assertArrayEquals(expectedBytes, outFile.readBytes())
                assertEquals(BinaryKind.FSELF, builtInspection.kind)
                assertFalse(builtInspection.isTruncatedPrefix)
                assertEquals(true, builtInspection.elfDigestVerified)

                val diskInspection = SelfInspector.inspectFile(outFile, maxPrefixBytes = 1024)
                assertEquals(BinaryKind.FSELF, diskInspection.kind)
                assertEquals(true, diskInspection.elfDigestVerified)
                if (opts.npdrm) {
                    assertEquals(cid, diskInspection.npdrmContentId)
                }
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun fselfExtractorRecoversRawElfZlibCompressedElfAndRejectsEncrypted() {
        val elf = buildSyntheticElf64(includeSceVersion = true, payloadPad = 1024)
        val rawFself = FselfBuilder.build(elf, SelfBuildOptions(npdrm = false))

        // 1) Caminho rápido verbatim ELF
        val (extractedRaw, resRaw) = FselfExtractor.extract(rawFself)
        assertArrayEquals(elf, extractedRaw)
        assertFalse(resRaw.usedZlib)
        assertEquals(0, resRaw.decompressedSections)
        assertFalse(resRaw.reconstructedFromSections)

        val tmpWork = kotlin.io.path.createTempDirectory("fself_extract_test").toFile()
        try {
            val fselfFile = File(tmpWork, "EBOOT.BIN").apply { writeBytes(rawFself) }
            val elfOut = File(tmpWork, "EBOOT.ELF")
            val fileRes = FselfExtractor.extractFile(fselfFile, elfOut)
            assertEquals(elf.size.toLong(), fileRes.elfSize)
            assertArrayEquals(elf, elfOut.readBytes())
        } finally {
            tmpWork.deleteRecursively()
        }

        // 2) Seção avulsa com zlib + reconstrução de FSELF comprimido
        val segElf = buildSyntheticElf64(includeSceVersion = false, payloadPad = 2048)
        val segStart = 64 + 56
        val segSize = 2048
        val segPayload = segElf.copyOfRange(segStart, segStart + segSize)
        val compressedSeg = deflateZlib(segPayload)
        assertArrayEquals(segPayload, FselfExtractor.extractSection(compressedSeg, segSize))

        val baseFself = FselfBuilder.build(segElf)
        val headerLen = ByteBuffer.wrap(baseFself).order(ByteOrder.BIG_ENDIAN).getLong(0x10).toInt()
        val secInfoOff = ByteBuffer.wrap(baseFself).order(ByteOrder.BIG_ENDIAN).getLong(0x48).toInt()
        val compressedFself = baseFself.copyOfRange(0, headerLen) + compressedSeg
        ByteBuffer.wrap(compressedFself).order(ByteOrder.BIG_ENDIAN).apply {
            putLong(0x40, 0L) // sem shdr
            putLong(secInfoOff + 0x00, headerLen.toLong())
            putLong(secInfoOff + 0x08, compressedSeg.size.toLong())
            putInt(secInfoOff + 0x10, 2) // 2 = zlib comprimido
        }
        val (reconstructedElf, resZlib) = FselfExtractor.extract(compressedFself)
        assertTrue(resZlib.usedZlib)
        assertEquals(1, resZlib.decompressedSections)
        assertTrue(resZlib.reconstructedFromSections)
        assertArrayEquals(segElf, reconstructedElf)

        val wrongSize = compressedFself.clone()
        ByteBuffer.wrap(wrongSize).apply { putLong(getLong(0x38).toInt() + 0x20, segSize + 1L) }
        assertThrows(SelfFormatException::class.java) { FselfExtractor.extract(wrongSize) }

        // 3) Rejeita SELF criptografado e zlib corrompido
        val encryptedSelf = baseFself.copyOf()
        ByteBuffer.wrap(encryptedSelf).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(0x08, 0) // sem FSELF_FLAG
            putInt(secInfoOff + 0x1C, 1) // 1 = encrypted
        }
        assertThrows(SelfFormatException::class.java) {
            FselfExtractor.extract(encryptedSelf)
        }
        assertThrows(SelfFormatException::class.java) {
            FselfExtractor.extractSection(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        }
    }

    @Test
    fun invalidOffsetsPreserveExistingDestinations() {
        val dir = Files.createTempDirectory("unsafe-offset").toFile()
        try {
            val source = File(dir, "source")
            val destination = File(dir, "unchanged").apply { writeText("original") }
            val elf = buildSyntheticElf64()
            val self = FselfBuilder.build(elf)
            ByteBuffer.wrap(elf).putLong(0x20, Long.MAX_VALUE)
            source.writeBytes(elf)
            assertThrows(SelfFormatException::class.java) { FselfBuilder.buildFile(source, destination) }
            assertEquals("original", destination.readText())
            for (at in listOf(0x28, 0x30, 0x48, 0x58)) ByteBuffer.wrap(self).putLong(at, Long.MAX_VALUE)
            assertNull(SelfInspector.inspect(self).authId)
            source.writeBytes(self)
            assertThrows(SelfFormatException::class.java) { FselfExtractor.extractFile(source, destination) }
            assertEquals("original", destination.readText())
            assertEquals(2, dir.listFiles()!!.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun deflateZlib(data: ByteArray): ByteArray {
        val deflater = Deflater()
        return try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream(data.size)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun buildSyntheticElf64(
        machine: Int = FselfBuilder.EM_PPC64,
        includeSceVersion: Boolean = false,
        payloadPad: Int = 64,
    ): ByteArray {
        val ehdrSize = 64
        val phdrSize = 56
        val shdrSize = 64
        val segOffset = ehdrSize + phdrSize
        val segSize = payloadPad
        val shstrData = if (includeSceVersion) "\u0000.shstrtab\u0000.sceversion\u0000".toByteArray(Charsets.US_ASCII) else ByteArray(0)
        val sceVerData = if (includeSceVersion) "1.0.0\u0000".toByteArray(Charsets.US_ASCII) else ByteArray(0)
        val shstrOff = segOffset + segSize
        val sceVerOff = shstrOff + shstrData.size
        val shoff = if (includeSceVersion) sceVerOff + sceVerData.size else 0
        val shnum = if (includeSceVersion) 3 else 0
        val total = if (includeSceVersion) shoff + shnum * shdrSize else shstrOff

        val out = ByteArray(total)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00, FselfBuilder.ELF_MAGIC)
        out[4] = 2 // 64-bit
        out[5] = 2 // Big endian
        out[6] = 1 // version
        bb.putShort(0x10, 2) // ET_EXEC
        bb.putShort(0x12, machine.toShort())
        bb.putInt(0x14, 1)
        bb.putLong(0x18, 0x10000L) // e_entry
        bb.putLong(0x20, ehdrSize.toLong()) // e_phoff
        bb.putLong(0x28, shoff.toLong()) // e_shoff
        bb.putShort(0x34, ehdrSize.toShort())
        bb.putShort(0x36, phdrSize.toShort())
        bb.putShort(0x38, 1) // e_phnum
        bb.putShort(0x3A, shdrSize.toShort())
        bb.putShort(0x3C, shnum.toShort())
        bb.putShort(0x3E, if (includeSceVersion) 1 else 0)

        // PHDR 0: PT_LOAD
        bb.putInt(ehdrSize + 0x00, 1)
        bb.putInt(ehdrSize + 0x04, 5)
        bb.putLong(ehdrSize + 0x08, segOffset.toLong())
        bb.putLong(ehdrSize + 0x10, 0x10000L)
        bb.putLong(ehdrSize + 0x18, 0x10000L)
        bb.putLong(ehdrSize + 0x20, segSize.toLong())
        bb.putLong(ehdrSize + 0x28, segSize.toLong())
        bb.putLong(ehdrSize + 0x30, 0x10000L)

        for (i in 0 until segSize) out[segOffset + i] = ((i * 13 + 7) and 0xFF).toByte()
        if (includeSceVersion) {
            System.arraycopy(shstrData, 0, out, shstrOff, shstrData.size)
            System.arraycopy(sceVerData, 0, out, sceVerOff, sceVerData.size)
            // SHDR 1: .shstrtab (name offset 1)
            val s1 = shoff + shdrSize
            bb.putInt(s1 + 0x00, 1)
            bb.putInt(s1 + 0x04, 3)
            bb.putLong(s1 + 0x18, shstrOff.toLong())
            bb.putLong(s1 + 0x20, shstrData.size.toLong())
            // SHDR 2: .sceversion (name offset 11)
            val s2 = shoff + 2 * shdrSize
            bb.putInt(s2 + 0x00, 11)
            bb.putInt(s2 + 0x04, 1)
            bb.putLong(s2 + 0x18, sceVerOff.toLong())
            bb.putLong(s2 + 0x20, sceVerData.size.toLong())
        }
        return out
    }
}
