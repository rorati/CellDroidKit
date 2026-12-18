package dev.celldroid.kit.backend

import dev.celldroid.kit.data.DeferredOutputSink
import dev.celldroid.kit.data.openAllSourcesSafely
import dev.celldroid.kit.media.PackageMediaGenerator
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.io.SingleFileOutputSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class OutputSafetyTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun failedOpeningClosesAllPreviousPartsEvenWhenCloseFails() {
        val closed = mutableListOf<Int>()
        val error = assertThrows(IOException::class.java) {
            openAllSourcesSafely(listOf(0, 1, 2)) { index ->
                if (index == 2) throw IOException("abertura")
                index.toString() to object : SeekableByteSource {
                    override val size = 0L
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int) = -1
                    override fun close() {
                        closed.add(index)
                        if (index == 0) throw IOException("fechamento")
                    }
                }
            }
        }
        assertEquals("abertura", error.message)
        assertEquals(listOf(0, 1), closed)
    }

    @Test
    fun closingUnusedSinkAndFailedAtomicReplacementPreserveDestination() {
        val target = tmp.newFile("saida").apply { writeText("original") }
        DeferredOutputSink { SingleFileOutputSink(target) }.use {
            assertEquals(0L, it.bytesWritten)
            it.deleteAllOutputs()
        }
        assertEquals("original", target.readText())
        val temporary = File(tmp.root, "temporario")
        assertThrows(IOException::class.java) { PackageMediaGenerator.replaceAtomically(temporary, target) }
        assertEquals("original", target.readText())
        temporary.writeText("novo")
        PackageMediaGenerator.replaceAtomically(temporary, target)
        assertEquals("novo", target.readText())
    }
}
