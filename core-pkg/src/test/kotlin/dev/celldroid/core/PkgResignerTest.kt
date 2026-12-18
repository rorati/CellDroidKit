package dev.celldroid.core

import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.io.Fat32Splitter
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.CheckStatus
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgResigner
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.TaskStage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import kotlin.random.Random

class PkgResignerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun debugToHanVerifiesAndExtractsIdenticalFiles() = convertAndCompare(finalized = true)

    @Test
    fun hanToDebugVerifiesAndExtractsIdenticalFiles() = convertAndCompare(finalized = false)

    private fun convertAndCompare(finalized: Boolean) {
        val (folder, source) = createSource(finalized = !finalized)
        val output = PkgResigner().resign(source, File(tmp.root, "convertido.pkg"), finalized).outputFiles.single()
        assertValid(output, finalized)
        assertPreserved(source, output)
        val extracted = tmp.newFolder("extraido")
        PkgUnpacker().unpack(output, extracted, writeManifest = false)
        assertSameTree(folder, extracted)
    }

    @Test
    fun splitInputAndOutputCanBeInspectedVerifiedAndExtractedFromFirstPart() {
        val (folder, source) = createSource(finalized = false)
        val sourceParts = Fat32Splitter.splitFile(source, File(tmp.root, "entrada-dividida.pkg"), 710_003)
        val result = PkgResigner().resign(
            sourceParts.first(), File(tmp.root, "saida-dividida.pkg"),
            finalized = true, splitFat32 = true, maxPartBytes = 630_007,
        )
        val first = result.outputFiles.first()
        assertEquals("saida-dividida.pkg.66600", first.name)
        assertTrue(result.outputFiles.size >= 3)
        assertEquals(result.outputFiles.size, PkgInspector().inspect(first).partCount)
        assertValid(first, finalized = true)
        assertPreserved(sourceParts.first(), first)
        val extracted = tmp.newFolder("extraido")
        PkgUnpacker().unpack(first, extracted, writeManifest = false)
        assertSameTree(folder, extracted)
    }

    @Test
    fun realDebugFixtureCanBeConvertedReadOnly() {
        val source = File("/home/rorati/Documentos/ps3mio.pkg")
        assumeTrue(source.isFile)
        val reference = tmp.newFolder("referencia")
        PkgUnpacker().unpack(source, reference, writeManifest = false)
        val output = PkgResigner().resign(source, File(tmp.root, "real-finalizado.pkg"), finalized = true).outputFiles.single()
        assertValid(output, finalized = true)
        assertPreserved(source, output)
        val extracted = tmp.newFolder("extraido")
        PkgUnpacker().unpack(output, extracted, writeManifest = false)
        assertSameTree(reference, extracted)
    }

    @Test
    fun cancellationRemovesSingleAndSplitPartialOutputs() {
        val (_, source) = createSource(finalized = false)
        for (split in listOf(false, true)) {
            val output = File(tmp.root, "cancelado-$split.pkg")
            val token = AtomicCancellationToken()
            var started = false
            assertThrows(TaskCancelledException::class.java) {
                PkgResigner().resign(
                    source, output, finalized = true, splitFat32 = split, maxPartBytes = 630_007,
                    listener = {
                        if (it.stage == TaskStage.PACKING && it.bytesProcessed > 1_100_000) {
                            assertTrue(it.bytesProcessed < it.totalBytes)
                            started = true
                            token.cancel()
                        }
                    },
                    cancellation = token,
                )
            }
            assertTrue(started)
            assertFalse(tmp.root.listFiles()!!.any { it.name.startsWith(output.name) })
            assertTrue(source.isFile)
        }
    }

    @Test
    fun directReadRespectsPositionAndLimitWithUnalignedOffsets() {
        for (finalized in listOf(false, true)) {
            val (_, source) = createSource(finalized)
            PkgArchive.open(source).use { archive ->
                val item = archive.items.single { it.rawName.endsWith("dados.bin") }
                val buffer = ByteBuffer.allocateDirect(64)
                val initial = ByteArray(64) { 0x6A }
                for (length in listOf(3, 34)) {
                    buffer.clear()
                    buffer.put(initial).limit(5 + length).position(5)
                    buffer.mark()
                    assertThrows(IllegalArgumentException::class.java) {
                        archive.readItemDataDirect(item, 3, buffer, length + 1)
                    }
                    archive.readItemDataDirect(item, 3, buffer, length)
                    assertEquals(5 + length, buffer.position())
                    assertEquals(5 + length, buffer.limit())
                    buffer.reset()
                    assertEquals(5, buffer.position())
                    val expected = initial.clone()
                    archive.readItemData(item, 3, expected, 5, length)
                    val actual = ByteArray(64)
                    buffer.clear()
                    buffer.get(actual)
                    assertArrayEquals(expected, actual)
                }
            }
        }
    }

    private fun createSource(finalized: Boolean): Pair<File, File> {
        val folder = tmp.newFolder("projeto-$finalized")
        val itemPath = "dev_hdd0/sub/dados.bin"
        File(folder, itemPath).apply {
            parentFile.mkdirs()
            writeBytes(Random(7).nextBytes(2 * 1024 * 1024 + 23))
        }
        File(folder, "dev_hdd0/sub/vazio").createNewFile()
        File(folder, "dev_hdd0/ação.txt").writeText("conteúdo")
        val options = PackOptions(
            contentId = "CUSTOM-INSTALLER_00-0000000000000000",
            finalized = finalized,
            itemFlags = mapOf(itemPath to (PkgItemEntry.DEFAULT_FILE_FLAGS or PkgItemEntry.FLAG_PSP)),
        )
        val source = PkgPacker().pack(folder, File(tmp.root, "origem-$finalized.pkg"), options).outputFiles.single()
        return folder to source
    }

    private fun assertValid(file: File, finalized: Boolean) {
        val report = PkgVerifier().verify(file, verifyHanSignature = finalized)
        assertTrue(report.checks.toString(), report.isValid)
        for (check in listOf(PkgVerifier.ID_HEADER, PkgVerifier.ID_METADATA, PkgVerifier.ID_FOOTER)) {
            assertEquals(check, CheckStatus.PASSED, report.check(check)?.status)
        }
        assertEquals(if (finalized) true else null, report.hanSignatureValid)
        val inspected = PkgInspector().inspect(file)
        assertEquals(finalized, inspected.header.isRetail)
        assertEquals(
            if (finalized) 0x17540100 else 0x10610000,
            inspected.metadata.single { it.type == PkgMetadataEntry.TYPE_MAKE_PACKAGE_VERSION }.intValue,
        )
    }

    private fun assertPreserved(source: File, output: File) {
        PkgArchive.open(source).use { original ->
            PkgArchive.open(output).use { converted ->
                assertEquals(original.items, converted.items)
                assertEquals(original.header.contentId, converted.header.contentId)
                val otherMetadata = { entry: PkgMetadataEntry -> entry.type != PkgMetadataEntry.TYPE_MAKE_PACKAGE_VERSION }
                assertEquals(original.metadata.filter(otherMetadata), converted.metadata.filter(otherMetadata))
            }
        }
    }

    private fun assertSameTree(expected: File, actual: File) {
        fun paths(root: File) = root.walkTopDown().map { it.relativeTo(root).path }.toSet()
        assertEquals(paths(expected), paths(actual))
        for (relative in paths(expected)) {
            val original = File(expected, relative)
            val extracted = File(actual, relative)
            assertEquals(original.isDirectory, extracted.isDirectory)
            if (original.isFile) assertArrayEquals(relative, original.readBytes(), extracted.readBytes())
        }
    }
}
