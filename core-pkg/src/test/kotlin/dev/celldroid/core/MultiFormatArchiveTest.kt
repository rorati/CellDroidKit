package dev.celldroid.core

import dev.celldroid.core.archive.ArchiveFormat
import dev.celldroid.core.archive.MultiFormatArchiveTools
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.zip.ZipArchiveTools
import dev.celldroid.core.zip.ZipInnerKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MultiFormatArchiveTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildRar4(entries: List<Triple<String, ByteArray, Int>>): ByteArray {
        val baos = ByteArrayOutputStream()
        fun u16(v: Int) {
            baos.write(v and 0xFF)
            baos.write((v ushr 8) and 0xFF)
        }
        fun u32(v: Int) {
            u16(v and 0xFFFF)
            u16((v ushr 16) and 0xFFFF)
        }
        // Signature + MAIN_HEAD (13 bytes) + ENDARC (7 bytes)
        baos.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00))
        u16(0) // CRC
        baos.write(0x73) // MAIN_HEAD
        u16(0)
        u16(13)
        u16(0)
        u32(0)

        for ((name, data, method) in entries) {
            val nb = name.toByteArray(Charsets.UTF_8)
            val headSize = 32 + nb.size
            val crc = CRC32().apply { update(data) }.value.toInt()
            u16(0)
            baos.write(0x74)
            u16(0x8000)
            u16(headSize)
            u32(data.size)
            u32(data.size)
            baos.write(3) // Unix
            u32(crc)
            u32(0)
            baos.write(29)
            baos.write(method)
            u16(nb.size)
            u32(0)
            baos.write(nb)
            baos.write(data)
        }

        u16(0)
        baos.write(0x7B) // ENDARC
        u16(0x4000)
        u16(7)
        return baos.toByteArray()
    }

    private fun buildRar5Store(name: String, data: ByteArray, extra: ByteArray = ByteArray(0)): ByteArray {
        val baos = ByteArrayOutputStream()
        fun writeVint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while (true) {
                val b = (v and 0x7FL).toInt()
                v = v ushr 7
                if (v == 0L) {
                    out.write(b)
                    break
                } else {
                    out.write(b or 0x80)
                }
            }
        }
        fun writeHeader(type: Long, flags: Long, extraBody: ByteArray, dataSize: Long? = null) {
            val inner = ByteArrayOutputStream()
            writeVint(inner, type)
            writeVint(inner, flags)
            if (flags and 1L != 0L) writeVint(inner, extra.size.toLong())
            if (dataSize != null) writeVint(inner, dataSize)
            inner.write(extraBody)
            val body = inner.toByteArray()
            val szBytes = ByteArrayOutputStream().also { writeVint(it, body.size.toLong()) }.toByteArray()
            val crcBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array()
            baos.write(crcBuf)
            baos.write(szBytes)
            baos.write(body)
        }

        baos.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00))
        // MAIN
        writeHeader(1, 0, ByteArray(1))
        // FILE (type=2, flags=0x02 HAS_DATA)
        val fileBody = ByteArrayOutputStream()
        writeVint(fileBody, 0x04) // FILE_FLAGS: DATA_CRC present
        writeVint(fileBody, data.size.toLong())
        writeVint(fileBody, 0) // attributes
        val crc = CRC32().apply { update(data) }.value.toInt()
        fileBody.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc).array())
        writeVint(fileBody, 0) // COMP_INFO = STORE (method=0)
        writeVint(fileBody, 0) // host OS
        val nb = name.toByteArray(Charsets.UTF_8)
        writeVint(fileBody, nb.size.toLong())
        fileBody.write(nb)
        writeHeader(2, if (extra.isEmpty()) 2L else 3L, fileBody.toByteArray() + extra, dataSize = data.size.toLong())
        baos.write(data)
        // END
        writeHeader(5, 0, ByteArray(1))
        return baos.toByteArray()
    }

    @Test(timeout = 3000)
    fun rar5ExtraAreaAndOversizedVintsAreBounded() {
        val file = tmp.newFile("extra.rar")
        val payload = "arquivo".toByteArray()
        val unknown = byteArrayOf(3, 88, 1, 2)
        file.writeBytes(buildRar5Store("x", payload, unknown))
        val dir = tmp.newFolder()
        MultiFormatArchiveTools.extract(file, DirectoryExtractionTarget(dir))
        assertArrayEquals(payload, File(dir, "x").readBytes())
        file.writeBytes(buildRar5Store("x", payload, unknown + byteArrayOf(2, 1, 0)))
        val info = MultiFormatArchiveTools.inspect(file)
        assertTrue(info.hasEncryptedEntries && info.entries.single().isEncrypted)
        assertFalse(info.canExtractAll)
        assertThrows(UnsupportedOperationException::class.java) {
            MultiFormatArchiveTools.extract(file, DirectoryExtractionTarget(dir))
        }
        val badVint = ByteArray(9) { -128 } + byteArrayOf(1)
        file.writeBytes(buildRar5Store("x", payload, badVint))
        assertThrows(IOException::class.java) { MultiFormatArchiveTools.inspect(file) }
        file.writeBytes(file.readBytes().copyOf(12) + badVint)
        assertThrows(IOException::class.java) { MultiFormatArchiveTools.inspect(file) }
        val rar4 = buildRar4(listOf(Triple("long_file_name", payload, 0x30)))
        ByteBuffer.wrap(rar4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(23, 0x8100.toShort())
            putInt(52, Int.MIN_VALUE)
            putShort(46, 1)
        }
        file.writeBytes(rar4)
        assertThrows(IOException::class.java) { MultiFormatArchiveTools.inspect(file) }
    }

    @Test
    fun zipAndSevenZInspectAndExtractWork() {
        val srcDir = tmp.newFolder("src")
        val pkgPayload = byteArrayOf(0x7F, 'P'.code.toByte(), 'K'.code.toByte(), 'G'.code.toByte(), 1, 2, 3, 4)
        val f1 = File(srcDir, "sub/game.pkg").apply { parentFile!!.mkdirs(); writeBytes(pkgPayload) }
        val f2 = File(srcDir, "rom.bin").apply { writeBytes("ROMDATA_12345".toByteArray()) }

        val zipFile = File(tmp.root, "bundle.zip")
        FileOutputStream(zipFile).use { fos -> ZipArchiveTools.compress(srcDir, fos) }
        assertEquals(ArchiveFormat.ZIP, MultiFormatArchiveTools.detectFormat(zipFile))
        val zipInsp = MultiFormatArchiveTools.inspect(zipFile)
        assertEquals(ArchiveFormat.ZIP, zipInsp.format)
        assertEquals(1, zipInsp.pkgCount)
        assertTrue(zipInsp.canExtractAll)

        val zipOut = tmp.newFolder("zip_out")
        val zipExt = MultiFormatArchiveTools.extract(zipFile, DirectoryExtractionTarget(zipOut))
        assertEquals(2, zipExt.extractedFiles)
        assertArrayEquals(pkgPayload, File(zipOut, "sub/game.pkg").readBytes())

        val sevenZFile = File(tmp.root, "bundle.7z")
        SevenZOutputFile(sevenZFile).use { sz ->
            sz.setContentCompression(SevenZMethod.LZMA2)
            for ((rel, file) in listOf("sub/game.pkg" to f1, "rom.bin" to f2)) {
                val e = sz.createArchiveEntry(file, rel)
                sz.putArchiveEntry(e)
                sz.write(file.readBytes())
                sz.closeArchiveEntry()
            }
        }
        assertEquals(ArchiveFormat.SEVEN_Z, MultiFormatArchiveTools.detectFormat(sevenZFile))
        val szInsp = MultiFormatArchiveTools.inspect(sevenZFile)
        assertEquals(2, szInsp.entries.size)
        assertEquals(ZipInnerKind.PKG, szInsp.entries.first { it.path.endsWith(".pkg") }.kind)

        val szOut = tmp.newFolder("7z_out")
        val szExt = MultiFormatArchiveTools.extract(sevenZFile, DirectoryExtractionTarget(szOut), flattenToRoot = true)
        assertEquals(2, szExt.extractedFiles)
        assertArrayEquals(pkgPayload, File(szOut, "game.pkg").readBytes())
    }

    @Test
    fun rar4AndRar5StoreExtractAndCompressedRejectionAndTraversalGuardWork() {
        val data = "Conteudo STORE do RAR".toByteArray()
        val rar4Store = File(tmp.root, "store4.rar").apply {
            writeBytes(buildRar4(listOf(Triple("disc/game.iso", data, 0x30))))
        }
        assertEquals(ArchiveFormat.RAR4, MultiFormatArchiveTools.detectFormat(rar4Store))
        val insp4 = MultiFormatArchiveTools.inspect(rar4Store)
        assertTrue(insp4.canExtractAll)
        assertEquals(1, insp4.isoCount)
        val out4 = tmp.newFolder("rar4_out")
        MultiFormatArchiveTools.extract(rar4Store, DirectoryExtractionTarget(out4))
        assertArrayEquals(data, File(out4, "disc/game.iso").readBytes())

        val rar4Comp = File(tmp.root, "comp4.rar").apply {
            writeBytes(buildRar4(listOf(Triple("app.pkg", byteArrayOf(1, 2, 3), 0x33))))
        }
        val inspComp = MultiFormatArchiveTools.inspect(rar4Comp)
        assertFalse(inspComp.canExtractAll)
        try {
            MultiFormatArchiveTools.extract(rar4Comp, DirectoryExtractionTarget(tmp.newFolder("comp4_out")))
            fail("RAR comprimido sem skipUnsupportedCompression deveria falhar explicitamente")
        } catch (_: UnsupportedOperationException) {
            // esperado
        }

        val rar5 = File(tmp.root, "store5.rar").apply {
            writeBytes(buildRar5Store("folder/PARAM.SFO", data))
        }
        assertEquals(ArchiveFormat.RAR5, MultiFormatArchiveTools.detectFormat(rar5))
        val out5 = tmp.newFolder("rar5_out")
        val ext5 = MultiFormatArchiveTools.extract(rar5, DirectoryExtractionTarget(out5))
        assertEquals(1, ext5.extractedFiles)
        assertArrayEquals(data, File(out5, "folder/PARAM.SFO").readBytes())

        val evilRar = File(tmp.root, "evil.rar").apply {
            writeBytes(buildRar4(listOf(Triple("../../evil.txt", data, 0x30))))
        }
        try {
            MultiFormatArchiveTools.inspect(evilRar)
            fail("Path traversal em RAR deveria falhar")
        } catch (_: PkgPathTraversalException) {
            // esperado
        }
    }
}
