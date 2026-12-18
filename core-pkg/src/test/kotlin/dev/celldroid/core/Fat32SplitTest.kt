package dev.celldroid.core

import dev.celldroid.core.io.Fat32SplitOutputSink
import dev.celldroid.core.io.Fat32Splitter
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.TaskCancelledException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

class Fat32SplitTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun randomBytes(n: Int, seed: Long = 42): ByteArray = ByteArray(n).also { Random(seed).nextBytes(it) }

    @Test
    fun splitAndJoinRoundTrip() {
        val data = randomBytes(1_000_003)
        val src = tmp.newFile("big.pkg").apply { writeBytes(data) }
        val parts = Fat32Splitter.splitFile(src, maxPartBytes = 300_000)
        assertEquals(4, parts.size)
        assertEquals(listOf("big.pkg.66600", "big.pkg.66601", "big.pkg.66602", "big.pkg.66603"), parts.map { it.name })
        parts.dropLast(1).forEach { assertEquals(300_000L, it.length()) }
        assertEquals(100_003L, parts.last().length())

        val joined = Fat32Splitter.joinParts(parts, tmp.root.resolve("joined.pkg"))
        assertArrayEquals(data, joined.readBytes())
    }

    @Test
    fun multiPartRandomReadsAcrossBoundaries() {
        val data = randomBytes(777_777, 7)
        val src = tmp.newFile("x.pkg").apply { writeBytes(data) }
        val parts = Fat32Splitter.splitFile(src, outputBase = tmp.root.resolve("out/x.pkg"), maxPartBytes = 100_000)
        MultiPartPkgSource.openAuto(parts.first()).use { s ->
            assertTrue(s is MultiPartPkgSource)
            assertEquals(data.size.toLong(), s.size)
            val rnd = Random(1)
            repeat(500) {
                val pos = rnd.nextInt(data.size)
                val len = minOf(rnd.nextInt(250_000) + 1, data.size - pos)
                val buf = s.readBytesAt(pos.toLong(), len)
                assertArrayEquals(data.copyOfRange(pos, pos + len), buf)
            }
            // Leitura exatamente na fronteira
            assertArrayEquals(data.copyOfRange(99_990, 100_010), s.readBytesAt(99_990, 20))
            assertEquals(-1, s.readAt(data.size.toLong(), ByteArray(4)))
        }
        // Abertura pelo nome base (sem sufixo) e por uma parte intermediária
        MultiPartPkgSource.openAuto(tmp.root.resolve("out/x.pkg")).use { assertEquals(data.size.toLong(), it.size) }
        MultiPartPkgSource.openAuto(parts[3]).use { assertEquals(data.size.toLong(), it.size) }
        // Arquivo único continua como FileByteSource
        MultiPartPkgSource.openAuto(src).use { assertTrue(it is FileByteSource) }
    }

    @Test
    fun sinkPatchAcrossPartBoundary() {
        val base = tmp.root.resolve("p.pkg")
        val sink = Fat32SplitOutputSink(base, maxPartBytes = 1000)
        val data = randomBytes(3500, 3)
        sink.write(data, 0, 1234)
        sink.write(data, 1234, data.size - 1234)
        val patch = ByteArray(100) { 0x5A }
        sink.seekAndPatch(950, patch)
        sink.close()
        assertEquals(4, sink.writtenFiles.size)
        patch.copyInto(data, 950)
        MultiPartPkgSource.openAuto(base).use { assertArrayEquals(data, it.readBytesAt(0, data.size)) }
        sink.deleteAllOutputs()
        sink.writtenFiles.forEach { assertFalse(it.exists()) }
    }

    @Test
    fun cancelledSplitRemovesAllParts() {
        val src = tmp.newFile("c.pkg").apply { writeBytes(randomBytes(9 * 1024 * 1024)) }
        val token = AtomicCancellationToken()
        try {
            Fat32Splitter.splitFile(src, maxPartBytes = 1024 * 1024, listener = { p ->
                if (p.bytesProcessed >= 4L * 1024 * 1024) token.cancel()
            }, cancellation = token)
            fail("Deveria cancelar")
        } catch (_: TaskCancelledException) {
        }
        assertTrue(MultiPartPkgSource.discoverParts(src).isEmpty())
    }

    @Test
    fun cancelledJoinRemovesDestination() {
        val src = tmp.newFile("j.pkg").apply { writeBytes(randomBytes(9 * 1024 * 1024)) }
        val parts = Fat32Splitter.splitFile(src, maxPartBytes = 2 * 1024 * 1024)
        val dest = tmp.root.resolve("joined/j.pkg")
        val token = AtomicCancellationToken()
        try {
            Fat32Splitter.joinParts(parts, dest, listener = { token.cancel() }, cancellation = token)
            fail("Deveria cancelar")
        } catch (_: TaskCancelledException) {
        }
        assertFalse(dest.exists())
    }
}
