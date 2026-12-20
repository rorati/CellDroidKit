package dev.celldroid.save

import java.nio.ByteBuffer
import java.nio.charset.Charset
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MultiSnapshotValueScannerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scanner = MultiSnapshotValueScanner
    private fun file(bytes: ByteArray) = tmp.newFile().apply { writeBytes(bytes) }
    @Test fun snapshots() {
        val dir = tmp.newFolder()
        fun sample(v: Int) = file(ByteArray(524300).also {
            ByteBuffer.wrap(it).putShort(65535,v.toShort()).putShort(524287,v.toShort().reverseBytesForTest())
        })
        val q = ValueScanQuery(ValueScanType.INT16,"300",ValueScanEndian.BOTH)
        scanner.firstScan(sample(300),q,dir).use { s ->
            assertEquals(2L,s.count)
            assertEquals(ValueScanEndian.LE,scanner.readMatches(s,1,1).single().endian)
            scanner.nextScan(s,sample(305),ValueScanComparison.INCREASED_BY,"5")
            scanner.nextScan(s,sample(301),ValueScanComparison.DECREASED_BY,"4")
            scanner.nextScan(s,sample(310),ValueScanComparison.GREATER)
            assertEquals(listOf(65535L,524287L),scanner.readMatches(s).map { it.offset })
            assertEquals("301",scanner.readMatches(s).first().previousValue)
            assertThrows(SaveKitException::class.java) {
                scanner.nextScan(s,sample(310),ValueScanComparison.EQUAL,cancel = SaveCancellationToken { true })
            }
            assertEquals(2L,s.count)
            assertEquals(1,dir.list()!!.size)
        }
        assertTrue(dir.list()!!.isEmpty())
        assertThrows(SaveKitException::class.java) { scanner.firstScan(sample(300),q,dir) { true } }
        assertTrue(dir.list()!!.isEmpty())
    }
    private fun Short.reverseBytesForTest() = java.lang.Short.reverseBytes(this)
    @Test fun patterns() {
        fun test(bytes: ByteArray,q: ValueScanQuery) {
            scanner.firstScan(file(bytes),q,tmp.root).use { assertEquals(1L,it.count) }
        }
        test(ByteBuffer.allocate(4).putFloat(1.001f).array(),ValueScanQuery(ValueScanType.FLOAT32,"1",tolerance=.002))
        test("猫".toByteArray(Charset.forName("Shift_JIS")),ValueScanQuery(ValueScanType.STRING_SHIFT_JIS,"猫"))
        test(byteArrayOf(1,2,3),ValueScanQuery(ValueScanType.AOB,"01 ?? 03"))
        test(ByteArray(8) { -1 },ValueScanQuery(ValueScanType.INT64,ULong.MAX_VALUE.toString(),unsigned=true))
    }
}
