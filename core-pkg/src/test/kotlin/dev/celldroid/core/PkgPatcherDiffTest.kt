package dev.celldroid.core

import dev.celldroid.core.PkgTestSupport.CONTENT_ID
import dev.celldroid.core.PkgTestSupport.assertTree
import dev.celldroid.core.PkgTestSupport.rnd
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgDiff
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgPatcher
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PkgPatcherDiffTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val sfo = SfoWriter.write(SfoTemplateFactory.homebrewApp("Original", "TEST00001"))
    private val icon = rnd(1000, 1) // alinhado: 1008 bytes ocupados
    private val pic1 = rnd(5000, 2)
    private val eboot = byteArrayOf(0x53, 0x43, 0x45, 0) + rnd(12345, 3)
    private val big = rnd(1024 * 1024 + 4099, 4) // >= 256 KiB: buffers dedicados no patch
    private val small = rnd(77, 5)

    private val baseTree: Map<String, ByteArray?>
        get() = mapOf(
            "PARAM.SFO" to sfo, "ICON0.PNG" to icon, "PIC1.PNG" to pic1, "USRDIR" to null,
            "USRDIR/EBOOT.BIN" to eboot, "USRDIR/sub" to null, "USRDIR/sub/dados.bin" to big,
            "USRDIR/sub/pequeno.dat" to small, "USRDIR/sub/zero.txt" to ByteArray(0),
        )

    private fun source(finalized: Boolean, name: String = "origem.pkg"): File {
        val entries = baseTree.map { (p, b) -> if (b == null) PkgVirtualEntry.Directory(p) else PkgVirtualEntry.FromBytes(p, b) }
        return PkgPacker().packEntries(entries, File(tmp.root, name), PackOptions(contentId = CONTENT_ID, finalized = finalized))
            .outputFiles.single()
    }

    private fun assertValidAndExtract(pkg: File, finalized: Boolean, expected: Map<String, ByteArray?>) {
        val report = PkgVerifier().verify(pkg, verifyHanSignature = true)
        assertTrue(report.checks.toString(), report.isValid)
        if (finalized) assertEquals(true, report.hanSignatureValid)
        val dest = tmp.newFolder()
        PkgUnpacker().unpack(pkg, dest, writeManifest = false)
        assertTree(expected, dest)
    }

    @Test
    fun mixedArchiveKeepsCustomPrefixForNewItems() {
        val src = source(false)
        PkgArchive.open(src).use { archive ->
            val item = archive.findItem("ICON0.PNG")!!
            val replacement = "../../abc".toByteArray()
            val offset = item.entry.nameOffset.toLong()
            archive.cipher.xor(offset, replacement)
            RandomAccessFile(src, "rw").use { out ->
                out.seek(archive.header.dataOffset + offset)
                out.write(replacement)
            }
        }
        val dest = File(tmp.root, "patched.pkg")
        PkgPatcher().patch(src, dest, listOf(PkgVirtualEntry.FromBytes("dev_hdd0/new", small)))
        PkgArchive.open(dest).use { archive ->
            assertEquals("../../dev_hdd0/new", archive.findItem("dev_hdd0/new")!!.rawName)
        }
    }

    @Test
    fun replaceSfoAndIconInjectAndRemoveInStreaming() = patchScenario(sourceFinalized = false, targetFinalized = null)

    @Test
    fun patchConvertsDebugToFinalized() = patchScenario(sourceFinalized = false, targetFinalized = true)

    @Test
    fun patchConvertsFinalizedToDebug() = patchScenario(sourceFinalized = true, targetFinalized = false)

    @Test
    fun patchKeepsFinalized() = patchScenario(sourceFinalized = true, targetFinalized = null)

    private fun patchScenario(sourceFinalized: Boolean, targetFinalized: Boolean?) {
        val src = source(sourceFinalized)
        val newSfo = SfoWriter.write(SfoTemplateFactory.homebrewApp("Título novo e bem mais comprido", "TEST00001", appVer = "01.10"))
        val newIcon = rnd(4321, 11) // tamanho diferente: desloca todos os itens seguintes
        val injected = "modo=rapido\n".toByteArray()
        val result = PkgPatcher().patch(
            src, File(tmp.root, "patch.pkg"),
            replacements = listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", newSfo),
                PkgVirtualEntry.FromFile("ICON0.PNG", tmp.newFile().apply { writeBytes(newIcon) }),
                PkgVirtualEntry.FromBytes("USRDIR/novo/config.ini", injected),
            ),
            removals = setOf("USRDIR/sub/zero.txt"),
            finalized = targetFinalized,
        )
        val out = result.outputFiles.single()
        val finalized = targetFinalized ?: sourceFinalized
        val expected = baseTree.toMutableMap().apply {
            put("PARAM.SFO", newSfo)
            put("ICON0.PNG", newIcon)
            remove("USRDIR/sub/zero.txt")
            put("USRDIR/novo", null)
            put("USRDIR/novo/config.ini", injected)
        }
        assertValidAndExtract(out, finalized, expected)

        val ins = PkgInspector().inspect(out)
        assertEquals(CONTENT_ID, ins.header.contentId)
        assertEquals(finalized, ins.header.isRetail)
        assertEquals("Título novo e bem mais comprido", ins.sfo!!.title)
        assertEquals(PkgItemEntry.DEFAULT_SELF_FLAGS, ins.items.first { it.rawName == "USRDIR/EBOOT.BIN" }.entry.flags)
        assertEquals(out.length(), result.totalSize)
        // Itens novos entram ao final, com a pasta pai antes do arquivo.
        assertEquals(listOf("USRDIR/novo", "USRDIR/novo/config.ini"), ins.items.takeLast(2).map { it.rawName })
    }

    @Test
    fun sameOffsetCopyUsesDualPathAndStaysValid() {
        for ((from, to) in listOf(false to false, false to true, true to true)) {
            val src = source(from, "dual-$from-$to.pkg")
            // Mesmo tamanho alinhado: os itens seguintes (inclusive o grande) mantêm o offset.
            val sameSizeIcon = rnd(icon.size - 3, 21)
            val out = PkgPatcher().patch(
                src, File(tmp.root, "dual-out-$from-$to.pkg"),
                replacements = listOf(PkgVirtualEntry.FromBytes("ICON0.PNG", sameSizeIcon)),
                finalized = to,
            ).outputFiles.single()
            val a = PkgInspector().inspect(src).items.associate { it.rawName to it.entry.dataOffset }
            val b = PkgInspector().inspect(out).items.associate { it.rawName to it.entry.dataOffset }
            assertEquals(a, b)
            assertValidAndExtract(out, to, baseTree + ("ICON0.PNG" to sameSizeIcon))
        }
    }

    @Test
    fun patchToFat32SplitAndRejectsInvalidRequests() {
        val src = source(false)
        val res = PkgPatcher().patch(
            src, File(tmp.root, "split.pkg"),
            replacements = listOf(PkgVirtualEntry.FromBytes("PIC1.PNG", rnd(10, 3))),
            splitFat32 = true, maxPartBytes = 400_009,
        )
        assertTrue(res.outputFiles.size >= 3)
        assertEquals(res.totalSize, res.outputFiles.sumOf { it.length() })
        assertTrue(PkgVerifier().verify(res.outputFiles.first()).isValid)

        assertThrows(IllegalArgumentException::class.java) {
            PkgPatcher().patch(src, src, replacements = listOf(PkgVirtualEntry.FromBytes("PIC1.PNG", byteArrayOf(1))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PkgPatcher().patch(src, File(tmp.root, "dir.pkg"), replacements = listOf(PkgVirtualEntry.FromBytes("USRDIR", byteArrayOf(1))))
        }
        assertFalse(File(tmp.root, "dir.pkg").exists())
    }

    @Test
    fun diffReportsStructuralChangesOnly() {
        val src = source(false)
        val same = PkgDiff.compare(src, src)
        assertFalse(same.hasDifferences)
        assertEquals(PkgInspector().inspect(src).items.size, same.itemChanges.unchangedCount)

        val newSfo = SfoTemplateFactory.homebrewApp("Outro", "TEST00001").withString("NOVA_CHAVE", "x").without("LICENSE")
        val patched = PkgPatcher().patch(
            src, File(tmp.root, "alterado.pkg"),
            replacements = listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(newSfo)),
                PkgVirtualEntry.FromBytes("USRDIR/sub/pequeno.dat", rnd(500, 8)),
                PkgVirtualEntry.FromBytes("USRDIR/EBOOT.BIN", eboot, flags = PkgItemEntry.DEFAULT_FILE_FLAGS),
                PkgVirtualEntry.FromBytes("extra.txt", byteArrayOf(1, 2)),
            ),
            removals = setOf("PIC1.PNG"),
            finalized = true,
        ).outputFiles.single()
        val diff = PkgDiff.compare(src, patched)
        assertTrue(diff.hasDifferences)
        val fields = diff.headerChanges.map { it.field }
        assertTrue(PkgDiff.FIELD_MODE in fields)
        assertTrue(PkgDiff.FIELD_TOTAL_SIZE in fields)
        assertFalse(PkgDiff.FIELD_CONTENT_ID in fields)
        assertEquals(mapOf("NOVA_CHAVE" to "x"), diff.sfoChanges.added)
        assertEquals(setOf("LICENSE"), diff.sfoChanges.removed.keys)
        assertEquals(listOf("TITLE"), diff.sfoChanges.modified.map { it.field })
        assertEquals(listOf("extra.txt"), diff.itemChanges.added)
        assertEquals(listOf("PIC1.PNG"), diff.itemChanges.removed)
        assertTrue(diff.itemChanges.sizeChanged.any { it.path == "USRDIR/sub/pequeno.dat" && it.after == 500L })
        assertEquals(listOf("USRDIR/EBOOT.BIN"), diff.itemChanges.flagsChanged.map { it.path })
        val sfoParsed = SfoParser.parse(PkgInspector().inspect(patched).sfoBytes!!)
        assertArrayEquals(SfoWriter.write(newSfo), SfoWriter.write(sfoParsed))
    }
}
