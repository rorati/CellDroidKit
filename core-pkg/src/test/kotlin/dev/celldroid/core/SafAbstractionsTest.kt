package dev.celldroid.core

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.io.ByteArrayByteSource
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.CompositeByteSource
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.Fat32SplitOutputSink
import dev.celldroid.core.io.Fat32Splitter
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgResigner
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.sfo.SfoTemplateFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.io.path.createTempDirectory

class SafAbstractionsTest {
    private val engine = JvmPkgCryptoEngine()

    private class MemorySink(private val label: String) : ChunkedOutputSink {
        private val out = ByteArrayOutputStream()
        private var buf = ByteArray(0)
        var deleted = false
            private set

        override var bytesWritten: Long = 0L
            private set

        override val writtenFiles: List<File> = emptyList()
        override val writtenLabels: List<String> = listOf(label)
        override val outputDescription: String = "mem://$label"

        override fun write(data: ByteArray, offset: Int, length: Int) {
            out.write(data, offset, length)
            bytesWritten += length
        }

        override fun seekAndPatch(offset: Long, data: ByteArray) {
            val all = toByteArray()
            System.arraycopy(data, 0, all, offset.toInt(), data.size)
            out.reset()
            out.write(all)
        }

        override fun deleteAllOutputs() {
            deleted = true
            out.reset()
        }

        override fun close() {
            buf = out.toByteArray()
        }

        fun toByteArray(): ByteArray = if (out.size() > 0) out.toByteArray() else buf
    }

    @Test
    fun compositeByteSourceReadsAcrossArbitraryAndEmptyParts() {
        val partA = ByteArray(25) { (it + 1).toByte() }
        val partEmpty = ByteArray(0)
        val partB = ByteArray(19) { (it + 100).toByte() }
        val expected = partA + partB
        val source = CompositeByteSource(
            listOf(
                ByteArrayByteSource(partA),
                ByteArrayByteSource(partEmpty),
                ByteArrayByteSource(partB),
            ),
        )
        source.use { s ->
            assertEquals(expected.size.toLong(), s.size)
            val cross = ByteArray(18)
            s.readFullyAt(15L, cross, 0, cross.size)
            assertArrayEquals(expected.copyOfRange(15, 33), cross)

            val direct = ByteBuffer.allocateDirect(expected.size)
            s.readFullyDirectAt(0L, direct, expected.size)
            direct.flip()
            val all = ByteArray(expected.size)
            direct.get(all)
            assertArrayEquals(expected, all)
        }
    }

    @Test
    fun pkgPackVerifyResignUnpackAndSplitWorkThroughAbstractSourcesAndSinks() {
        val work = createTempDirectory("saf_abs_test").toFile()
        try {
            val srcDir = File(work, "app_src").apply { mkdirs() }
            File(srcDir, "PARAM.SFO").writeBytes(SfoTemplateFactory.homebrewAppBytes("Teste SAF", "SAFE12345"))
            File(srcDir, "ICON0.PNG").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4))
            val usrDir = File(srcDir, "USRDIR").apply { mkdirs() }
            val payload = ByteArray(128 * 1024 + 37) { (it * 31).toByte() }
            File(usrDir, "DATA.BIN").writeBytes(payload)

            val cid = "UP0001-SAFE12345_00-0000000000000001"
            val packer = PkgPacker(engine)
            val verifier = PkgVerifier(engine)
            val resigner = PkgResigner(engine)
            val unpacker = PkgUnpacker(engine)

            // 1) Empacotamento direto em MemorySink
            val packSink = MemorySink("custom.pkg")
            val packResult = packer.packToSink(
                sourceDir = srcDir,
                outputSink = packSink,
                options = PackOptions(contentId = cid, finalized = false, profile = FolderProfile.STANDARD),
            )
            assertEquals(listOf("custom.pkg"), packResult.outputLabels)
            val debugBytes = packSink.toByteArray()
            assertEquals(packResult.totalSize, debugBytes.size.toLong())

            // 2) Verificação direta via SeekableByteSource (CompositeByteSource dividido ao meio)
            val half = debugBytes.size / 2
            val composite = CompositeByteSource(
                listOf(
                    ByteArrayByteSource(debugBytes.copyOfRange(0, half)),
                    ByteArrayByteSource(debugBytes.copyOfRange(half, debugBytes.size)),
                ),
            )
            composite.use { src ->
                val report = verifier.verify(src, verifyHanSignature = false)
                assertTrue(report.isValid)

                // 3) Reassinatura para Modo Finalizado direto em ChunkedOutputSink
                val resignSink = MemorySink("signed.pkg")
                PkgArchive.open(src, engine, ownsSource = false).use { archive ->
                    assertEquals(2, archive.partCount)
                    val resignRes = resigner.resign(archive, resignSink, finalized = true)
                    assertEquals(listOf("signed.pkg"), resignRes.outputLabels)
                    assertTrue(resignRes.header.isRetail)
                }
                val retailBytes = resignSink.toByteArray()
                ByteArrayByteSource(retailBytes).use { retailSrc ->
                    assertTrue(verifier.verify(retailSrc, verifyHanSignature = true).isValid)

                    // 4) Extração para ExtractionTarget abstrato
                    val outDir = File(work, "extracted").apply { mkdirs() }
                    val target = DirectoryExtractionTarget(outDir, isSharedStorage = true)
                    PkgArchive.open(retailSrc, engine, ownsSource = false).use { retailArch ->
                        val unpackRes = unpacker.unpackToTarget(retailArch, target, writeManifest = true)
                        assertTrue(unpackRes.manifestWritten)
                        assertEquals(3, unpackRes.extractedPaths.size)
                    }
                    assertArrayEquals(payload, File(outDir, "USRDIR/DATA.BIN").readBytes())
                }
            }

            // 5) Fat32Splitter.splitSource + joinSources com limpeza em cancelamento
            val splitOut = File(work, "split.pkg")
            val splitSink = Fat32SplitOutputSink(splitOut, maxPartBytes = 40_000L)
            val writtenSplit = ByteArrayByteSource(debugBytes).use { src ->
                Fat32Splitter.splitSource(src, "split.pkg", splitSink)
            }
            assertEquals(debugBytes.size.toLong(), writtenSplit)
            val parts = MultiPartPkgSource.discoverParts(splitOut)
            assertTrue(parts.size >= 3)

            val joinedFile = File(work, "joined.pkg")
            MultiPartPkgSource(parts).use { multi ->
                val partSources = parts.mapIndexed { idx, f -> f.name to ByteArrayByteSource(f.readBytes()) }
                try {
                    val joinedBytes = Fat32Splitter.joinSources(partSources, SingleFileOutputSink(joinedFile))
                    assertEquals(debugBytes.size.toLong(), joinedBytes)
                    assertArrayEquals(debugBytes, joinedFile.readBytes())
                    assertEquals(debugBytes.size.toLong(), multi.size)
                } finally {
                    partSources.forEach { it.second.close() }
                }
            }

            // Cancelamento limpa saída do sink
            val cancelSink = MemorySink("cancelled.pkg")
            val cancelToken = AtomicCancellationToken().apply { cancel() }
            var thrown = false
            try {
                ByteArrayByteSource(debugBytes).use { src ->
                    Fat32Splitter.splitSource(src, "x.pkg", cancelSink, cancellation = cancelToken)
                }
            } catch (_: TaskCancelledException) {
                thrown = true
            }
            assertTrue(thrown)
            assertTrue(cancelSink.deleted)
            assertFalse(joinedFile.length() == 0L)
        } finally {
            work.deleteRecursively()
        }
    }
}
