package dev.celldroid.core

import dev.celldroid.core.PkgTestSupport.rnd
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgHeader
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.io.Fat32SplitOutputSink
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.service.PkgDataCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

class CryptoDualAndPreallocTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val engine = JvmPkgCryptoEngine()
    private val qa = rnd(16, 1)
    private val key = PkgCryptoConstants.GPKG_KEY_PS3
    private val iv = rnd(16, 2)

    private fun direct(bytes: ByteArray): ByteBuffer = ByteBuffer.allocateDirect(bytes.size + 8).apply {
        position(3)
        put(bytes)
        position(3)
        limit(3 + bytes.size)
    }

    private fun read(buf: ByteBuffer, n: Int): ByteArray = ByteArray(n).also { buf.duplicate().get(it) }

    @Test
    fun dualIdentityLeavesBufferUntouched() {
        val data = rnd(1000, 3)
        val buf = direct(data)
        engine.xorDualDirect(qa, null, qa.clone(), null, 5, buf, data.size)
        engine.xorDualDirect(key, iv, key.clone(), iv.clone(), 5, buf, data.size)
        assertArrayEquals(data, read(buf, data.size))
        assertEquals(3, buf.position())
    }

    @Test
    fun dualMatchesTwoSeparatePasses() {
        val data = rnd(4096 + 5, 4)
        val expected = data.clone()
        engine.xorDebugKeystream(qa, 7, expected)
        engine.xorAes128Ctr(key, iv, 7, expected)
        val buf = direct(data)
        engine.xorDualDirect(qa, null, key, iv, 7, buf, data.size)
        assertArrayEquals(expected, read(buf, data.size))
        assertEquals(3, buf.position())
        assertEquals(3 + data.size, buf.limit())
    }

    private fun header(revision: Int, q: ByteArray, r: ByteArray) = PkgHeader(
        revision = revision, pkgType = PkgConstants.PKG_TYPE_CONSOLE, metadataOffset = 0xC0, metadataCount = 0,
        headerSize = 0xC0, itemCount = 0, totalSize = 0, dataOffset = 0, dataSize = 0,
        contentId = "", qaDigest = q, pkgDataRiv = r,
    )

    @Test
    fun cipherDualHandlesUnalignedOffsetsAndPortableKey() {
        val src = PkgDataCipher(header(PkgConstants.REVISION_DEBUG, qa, iv), engine)
        val dst = PkgDataCipher(header(PkgConstants.REVISION_RETAIL, qa, iv), engine)
        for (rel in listOf(0L, 5L, 16L, 1_000_003L)) {
            val data = rnd(3000, rel)
            val expected = data.clone()
            src.xor(rel, expected)
            dst.xor(rel, expected, usePspKey = true)
            val buf = direct(data)
            src.xorDualDirect(dst, rel, buf, data.size, srcUsePspKey = false, dstUsePspKey = true)
            assertArrayEquals("rel=$rel", expected, read(buf, data.size))
        }
        assertTrue(src.isIdentityTo(PkgDataCipher(header(PkgConstants.REVISION_DEBUG, qa.clone(), rnd(16, 9)), engine)))
        assertFalse(dst.isIdentityTo(dst, srcUsePspKey = false, dstUsePspKey = true))
        assertTrue(PkgItemEntry.usesPspKey(0x90000003.toInt()))
        assertFalse(PkgItemEntry.usesPspKey(PkgItemEntry.DEFAULT_FILE_FLAGS))
        assertEquals(PkgItemEntry(0, 0, 0, 0, 0x90000003.toInt()).usesPspKey, PkgItemEntry.usesPspKey(0x90000003.toInt()))
    }

    @Test
    fun singleFileSinkPreallocatesAndTrims() {
        val f = File(tmp.root, "saida.bin")
        val data = rnd(100, 5)
        SingleFileOutputSink(f).use { sink ->
            sink.preallocate(10_000)
            assertEquals(10_000L, f.length())
            sink.write(data)
            sink.seekAndPatch(10, byteArrayOf(9, 9))
        }
        assertEquals(100L, f.length())
        data[10] = 9
        data[11] = 9
        assertArrayEquals(data, f.readBytes())
    }

    @Test
    fun fat32SinkPreallocatesEachPartAndTrimsLast() {
        val base = File(tmp.root, "parte.pkg")
        val data = rnd(150, 6)
        val sink = Fat32SplitOutputSink(base, maxPartBytes = 64)
        sink.preallocate(400) // estimativa maior que o real: a sobra precisa sumir
        sink.write(data, 0, 50)
        sink.write(data, 50, 100)
        sink.seekAndPatch(60, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)) // cruza a fronteira 64
        sink.close()
        assertEquals(listOf(64L, 64L, 22L), sink.writtenFiles.map { it.length() })
        for (i in 60 until 68) data[i] = (i - 59).toByte()
        assertArrayEquals(data, sink.writtenFiles.fold(ByteArray(0)) { acc, file -> acc + file.readBytes() })
    }
}
