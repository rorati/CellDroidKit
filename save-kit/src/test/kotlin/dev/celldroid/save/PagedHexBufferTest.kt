package dev.celldroid.save

import java.nio.charset.Charset
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PagedHexBufferTest {
    @get:Rule val tmp = TemporaryFolder()
    @Test fun pages() {
        val f = tmp.newFile()
        val original = ByteArray(65550)
        "猫".toByteArray(Charset.forName("Shift_JIS")).copyInto(original,0)
        f.writeBytes(original)
        PagedHexBuffer(f).use { b ->
            assertTrue(b.decodeInspector(0).shiftJis.startsWith("猫"))
            b.writeBytes(65535,byteArrayOf(1,2,3,4))
            b.writeBytes(65536,byteArrayOf(9))
            assertEquals(65535L,b.findBytes(byteArrayOf(1,0,3),byteArrayOf(-1,0,-1)))
            assertTrue(b.undo())
            assertEquals(65535L,b.findBytes(byteArrayOf(1,2,3)))
            assertEquals(0x01020304,b.decodeInspector(65535).be.int32)
            assertEquals(0x04030201,b.decodeInspector(65535).le.int32)
            assertTrue(b.undo())
            assertTrue(b.changedRanges().isEmpty())
            assertTrue(b.redo())
            assertTrue(b.redo())
            assertEquals(listOf(HexChangedRange(65535,4)),b.changedRanges())
            val out = tmp.root.resolve("out")
            b.saveToNewFile(out)
            assertArrayEquals(original,f.readBytes())
            assertEquals(9,out.readBytes()[65536].toInt())
            assertThrows(SaveKitException::class.java) { b.saveToNewFile(out) }
            val patch = SavePatchEngine.parse(b.exportSelectionAsSavePatch("ID",f.name,"edit",65535,4).encodeToByteArray())
            assertEquals(4L,SavePatchEngine.previewPatch(tmp.root,SavePatchPlan(patch,setOf("edit"))).changedBytes)
            assertThrows(SaveKitException::class.java) { b.readRange(Long.MAX_VALUE,2) }
        }
    }
    @Test fun sparse() {
        val f = tmp.newFile()
        java.io.RandomAccessFile(f,"rw").use { it.setLength(1L shl 32) }
        PagedHexBuffer(f).use {
            it.writeBytes(3000000000L,byteArrayOf(7))
            assertEquals(7,it.readRange(3000000000L,1).single().toInt())
        }
    }
}
