package dev.celldroid.core

import dev.celldroid.core.PkgTestSupport.CONTENT_ID
import dev.celldroid.core.PkgTestSupport.assertTree
import dev.celldroid.core.PkgTestSupport.rnd
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.ValidationSeverity
import dev.celldroid.core.service.CheckStatus
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgPackPlanner
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PkgPackEntriesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val sfo = SfoWriter.write(SfoTemplateFactory.homebrewApp("Meu App", "TEST00001"))
    private val icon = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + rnd(1001, 1)
    private val eboot = byteArrayOf(0x53, 0x43, 0x45, 0) + rnd(12345, 3)
    private val big = rnd(3 * 1024 * 1024 + 7, 4)

    private fun standardEntries(): List<PkgVirtualEntry> {
        val iconFile = tmp.newFile().apply { writeBytes(icon) }
        val bigFile = tmp.newFile().apply { writeBytes(big) }
        return listOf(
            // Ordem propositalmente embaralhada e sem as pastas pais.
            PkgVirtualEntry.FromFile("USRDIR/sub/dados.bin", bigFile),
            PkgVirtualEntry.FromBytes("PARAM.SFO", sfo),
            PkgVirtualEntry.FromBytes("USRDIR/EBOOT.BIN", eboot),
            PkgVirtualEntry.FromFile("ICON0.PNG", iconFile),
            PkgVirtualEntry.FromBytes("USRDIR/sub/zero.txt", ByteArray(0)),
            PkgVirtualEntry.Directory("USRDIR/sub/vazio"),
        )
    }

    private val standardTree: Map<String, ByteArray?>
        get() = mapOf(
            "PARAM.SFO" to sfo, "ICON0.PNG" to icon, "USRDIR" to null, "USRDIR/EBOOT.BIN" to eboot,
            "USRDIR/sub" to null, "USRDIR/sub/dados.bin" to big, "USRDIR/sub/zero.txt" to ByteArray(0),
            "USRDIR/sub/vazio" to null,
        )

    private fun verifyAndUnpack(pkg: File, finalized: Boolean, name: String): File {
        val report = PkgVerifier().verify(pkg, verifyHanSignature = true)
        assertTrue(report.checks.toString(), report.isValid)
        assertEquals(CheckStatus.PASSED, report.check(PkgVerifier.ID_FOOTER)!!.status)
        if (finalized) assertEquals(true, report.hanSignatureValid)
        val dest = tmp.newFolder(name)
        PkgUnpacker().unpack(pkg, dest, writeManifest = false)
        return dest
    }

    @Test
    fun standardDebugFromVirtualEntriesRoundTrip() {
        val out = File(tmp.root, "virtual.pkg")
        val plan = PkgPackPlanner.planEntries(standardEntries(), PackOptions(contentId = CONTENT_ID))
        assertTrue(plan.issues.toString(), plan.isValid)
        val result = PkgPacker().packEntries(standardEntries(), out, PackOptions(contentId = CONTENT_ID))
        assertEquals(FolderProfile.STANDARD, result.profile)
        assertEquals(out.length(), result.totalSize)
        assertEquals(plan.estimatedTotalSize, out.length())
        assertEquals(plan.itemCount, result.itemCount)

        val ins = PkgInspector().inspect(out)
        assertEquals(PkgConstants.REVISION_DEBUG, ins.header.revision)
        assertEquals("Meu App", ins.sfo!!.title)
        assertArrayEquals(icon, ins.icon0)
        assertEquals(PkgItemEntry.DEFAULT_SELF_FLAGS, ins.items.first { it.rawName == "USRDIR/EBOOT.BIN" }.entry.flags)
        assertTree(standardTree, verifyAndUnpack(out, finalized = false, name = "u1"))
    }

    @Test
    fun virtualEntriesMatchEquivalentFolderLayout() {
        val folder = tmp.newFolder("pasta")
        standardTree.forEach { (path, bytes) ->
            val f = File(folder, path)
            if (bytes == null) f.mkdirs() else f.apply { parentFile.mkdirs() }.writeBytes(bytes)
        }
        val fromFolder = PkgPacker().pack(folder, File(tmp.root, "pasta.pkg"), PackOptions(contentId = CONTENT_ID, finalized = false))
        val fromEntries = PkgPacker().packEntries(standardEntries(), File(tmp.root, "entradas.pkg"), PackOptions(contentId = CONTENT_ID))
        val a = PkgInspector().inspect(fromFolder.outputFiles.single()).items
        val b = PkgInspector().inspect(fromEntries.outputFiles.single()).items
        assertEquals(a.map { Triple(it.rawName, it.entry.flags, it.entry.dataOffset) }, b.map { Triple(it.rawName, it.entry.flags, it.entry.dataOffset) })
        assertEquals(fromFolder.totalSize, fromEntries.totalSize)
        assertEquals(PkgPackPlanner.planFolder(folder, PackOptions(contentId = CONTENT_ID)).estimatedTotalSize, fromFolder.totalSize)
    }

    @Test
    fun customPathFinalizedWithFat32SplitRoundTrip() {
        val theme = rnd(2 * 1024 * 1024 + 333, 9)
        val cfg = "chave=valor\n".toByteArray()
        val entries = listOf(
            PkgVirtualEntry.FromBytes("dev_hdd0/theme/meu.p3t", theme),
            PkgVirtualEntry.FromBytes("../../dev_hdd0/game/APP000001/USRDIR/config.txt", cfg),
        )
        val options = PackOptions(contentId = CONTENT_ID, finalized = true, splitFat32 = true, maxPartBytes = 700_001)
        val plan = PkgPackPlanner.planEntries(entries, options)
        assertEquals(FolderProfile.CUSTOM_PATH, plan.profile)
        assertTrue(plan.recommendedFat32Parts >= 3)
        val result = PkgPacker().packEntries(entries, File(tmp.root, "custom.pkg"), options)
        assertEquals(FolderProfile.CUSTOM_PATH, result.profile)
        assertEquals(plan.recommendedFat32Parts, result.outputFiles.size)
        assertEquals(plan.estimatedTotalSize, result.outputFiles.sumOf { it.length() })
        assertTrue(result.outputFiles.dropLast(1).all { it.length() == 700_001L })

        val first = result.outputFiles.first()
        val ins = PkgInspector().inspect(first)
        assertTrue(ins.header.isRetail)
        assertTrue(ins.isCustomPath)
        assertEquals("../../dev_hdd0", ins.items.first().rawName)
        assertEquals(0x09, ins.contentType)
        val dest = verifyAndUnpack(first, finalized = true, name = "u2")
        assertTree(
            mapOf(
                "dev_hdd0" to null, "dev_hdd0/theme" to null, "dev_hdd0/theme/meu.p3t" to theme,
                "dev_hdd0/game" to null, "dev_hdd0/game/APP000001" to null, "dev_hdd0/game/APP000001/USRDIR" to null,
                "dev_hdd0/game/APP000001/USRDIR/config.txt" to cfg,
            ),
            dest,
        )
    }

    @Test
    fun standardFinalizedFromEntriesVerifiesHan() {
        val out = File(tmp.root, "han.pkg")
        PkgPacker().packEntries(standardEntries(), out, PackOptions(contentId = CONTENT_ID, finalized = true))
        assertTree(standardTree, verifyAndUnpack(out, finalized = true, name = "u3"))
    }

    @Test
    fun invalidEntriesAreRejectedAndReportedByPlanner() {
        val noSfo = listOf(PkgVirtualEntry.FromBytes("USRDIR/a.bin", byteArrayOf(1)))
        val plan = PkgPackPlanner.planEntries(noSfo, PackOptions(contentId = CONTENT_ID))
        assertFalse(plan.isValid)
        assertTrue(plan.errors.any { it.path == "PARAM.SFO" })
        assertThrows(IllegalArgumentException::class.java) {
            PkgPacker().packEntries(noSfo, File(tmp.root, "x.pkg"), PackOptions(contentId = CONTENT_ID))
        }
        assertFalse(File(tmp.root, "x.pkg").exists())

        val dup = standardEntries() + PkgVirtualEntry.FromBytes("PARAM.SFO", sfo)
        assertTrue(PkgPackPlanner.planEntries(dup, PackOptions(contentId = CONTENT_ID)).errors.any { it.message.contains("duplicado") })

        val traversal = standardEntries() + PkgVirtualEntry.FromBytes("USRDIR/../../etc/x", byteArrayOf(1))
        assertFalse(PkgPackPlanner.planEntries(traversal, PackOptions(contentId = CONTENT_ID)).isValid)
        assertThrows(PkgPathTraversalException::class.java) { PkgVirtualEntry.normalizePath("a/../b") }

        val noId = PkgPackPlanner.planEntries(standardEntries())
        assertTrue(noId.errors.any { it.message.contains("Content ID") })
        // Mesmo inválido, o tamanho é estimado.
        assertTrue(noId.estimatedTotalSize > 0)
    }

    @Test
    fun plannerFlagsFat32LimitWithoutTouchingDisk() {
        val sparse = File(tmp.root, "esparso.bin")
        java.io.RandomAccessFile(sparse, "rw").use { it.setLength(5L * 1024 * 1024 * 1024) }
        val entries = listOf(
            PkgVirtualEntry.FromBytes("PARAM.SFO", sfo),
            PkgVirtualEntry.FromFile("USRDIR/enorme.bin", sparse),
        )
        val plan = PkgPackPlanner.planEntries(entries, PackOptions(contentId = CONTENT_ID))
        assertTrue(plan.exceedsFat32Limit)
        assertTrue(plan.shouldSplitFat32)
        assertEquals(2, plan.recommendedFat32Parts)
        assertTrue(plan.issues.any { it.severity == ValidationSeverity.WARNING })
        assertTrue(plan.isValid)
        sparse.delete()
    }
}
