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

class IsoStage2PatchAndIrdTest {
    @get:Rule val temp = TemporaryFolder()
    private fun file(name: String) = File(temp.root, name)

    @Test fun shrinkAndInject() {
        val iso = file("source.iso")
        val keep = ByteArray(309123) { it.toByte() }
        IsoTreeBuilder.buildToFile(listOf(IsoTreeInput.FromBytes("keep.bin", keep),
            IsoTreeInput.FromBytes("$UPDATE_DIR/a", ByteArray(8192)), IsoTreeInput.FromBytes("change", byteArrayOf(1))), iso)
        val target = file("out.iso")
        FileByteSource(iso).use {
            IsoStreamingPatcher.patchIso(it, newSink(target), mapOf(
                "change" to IsoTreeInput.FromBytes("change", byteArrayOf(9)),
                "dir/new" to IsoTreeInput.FromBytes("dir/new", byteArrayOf(7))), setOf(UPDATE_DIR))
        }
        FileByteSource(target).use { src ->
            val info = IsoInspector().inspect(src)
            assertFalse(info.entries.any { it.path.startsWith(UPDATE_DIR) })
            fun read(path: String): ByteArray {
                val e = info.entries.single { it.path == path }
                return src.readBytesAt(e.startLba * 2048, e.size.toInt())
            }
            assertArrayEquals(keep, read("keep.bin"))
            assertArrayEquals(byteArrayOf(9), read("change"))
            assertArrayEquals(byteArrayOf(7), read("dir/new"))
        }
    }

    @Test fun layoutAndDigest() {
        val dir = temp.newFolder()
        val f = File(dir, "sample.bin").apply { writeBytes(ByteArray(7021) { it.toByte() }) }
        val iso = file("original.iso")
        IsoTreeBuilder.buildToFile(listOf(IsoTreeInput.FromFile(f.name, f)), iso)
        val ird = FileByteSource(iso).use { IrdGenerator.generate(it, file("test.ird")) }
        assertTrue(ird.crcValid)
        assertEquals(9, ird.version)
        assertTrue(IrdVerifier().verify(iso, file("test.ird")).regionsMatch == true)
        IrdRebuilder.rebuild(dir, ird, newSink(file("copy.iso")))
        assertArrayEquals(iso.readBytes(), file("copy.iso").readBytes())
        f.writeBytes(ByteArray(7021))
        assertThrows(IllegalArgumentException::class.java) { IrdRebuilder.rebuild(dir, ird, newSink(file("bad.iso"))) }
        assertFalse(file("bad.iso").exists())
    }

    @Test fun stripTag() {
        val raw = ByteArray(4096)
        "Dncrypted 3K BLD".toByteArray().copyInto(raw, 0xf70)
        val source = ByteArrayByteSource(raw)
        assertEquals(IsoHeaderKind.THREE_K3Y, ThreeK3yWatermarkTools.detectHeaderKind(source))
        ThreeK3yWatermarkTools.stripThreeK3yHeader(source, newSink(file("plain")))
        assertArrayEquals(ByteArray(4096), file("plain").readBytes())
    }
}
