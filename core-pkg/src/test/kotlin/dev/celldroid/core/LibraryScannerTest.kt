package dev.celldroid.core

import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.LibraryDiagnosticSeverity
import dev.celldroid.core.service.LibraryItemKind
import dev.celldroid.core.service.LibraryScanner
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.sfo.SfoTemplateFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LibraryScannerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun scansGroupsSplitSetsDetectsProblemsRenamesAndExportsInventory() {
        val lib = tmp.newFolder("colecao")

        // Fonte padrão para empacotar dois PKGs idênticos + um conjunto dividido
        val src = tmp.newFolder("src_pkg")
        File(src, "PARAM.SFO").writeBytes(SfoTemplateFactory.homebrewAppBytes("Meu Homebrew", "LIBR00001"))
        File(src, "USRDIR").mkdirs()
        File(src, "USRDIR/data.bin").writeBytes(ByteArray(36 * 1024) { it.toByte() })

        val single1 = File(lib, "primeiro.pkg")
        val single2 = File(lib, "copia.pkg")
        PkgPacker().pack(
            src,
            single1,
            PackOptions(contentId = "UP0001-LIBR00001_00-0000000000000001", finalized = false, profile = FolderProfile.STANDARD),
        )
        single1.copyTo(single2)

        // Conjunto dividido completo em subpasta
        val splitDir = File(lib, "divididos").apply { mkdirs() }
        val splitRes = PkgPacker().pack(
            src,
            File(splitDir, "div.pkg"),
            PackOptions(
                contentId = "UP0001-LIBR00002_00-0000000000000002",
                finalized = false,
                profile = FolderProfile.STANDARD,
                splitFat32 = true,
                maxPartBytes = 24 * 1024L,
            ),
        )
        assertTrue(splitRes.outputFiles.size >= 2)

        // Conjunto incompleto com lacuna (.66600 e .66602, faltando .66601)
        val brokenDir = File(lib, "quebrado").apply { mkdirs() }
        File(brokenDir, "falho.pkg.66600").writeBytes(single1.readBytes())
        File(brokenDir, "falho.pkg.66602").writeBytes(ByteArray(512))

        // ZIP válido
        val zipFile = File(lib, "rom.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("jogo.z64"))
            zos.write(byteArrayOf(1, 2, 3, 4))
            zos.closeEntry()
        }

        val report = LibraryScanner().scanDirectory(lib)
        assertTrue(report.items.any { it.kind == LibraryItemKind.ZIP && it.fileName == "rom.zip" })
        val brokenItem = report.items.first { it.fileName.startsWith("falho.pkg") }
        assertTrue(brokenItem.hasMissingParts)
        assertTrue(report.diagnostics.any { it.severity == LibraryDiagnosticSeverity.ERROR && it.title.contains("Partes FAT32") })
        assertTrue(report.diagnostics.any { it.severity == LibraryDiagnosticSeverity.WARNING && it.title.contains("PKG duplicado") })

        val cleanSplitItem = report.items.first { it.contentId == "UP0001-LIBR00002_00-0000000000000002" }
        assertFalse(cleanSplitItem.hasMissingParts)
        assertEquals(splitRes.outputFiles.size, cleanSplitItem.partCount)

        // Renomeação em lote preserva partes .66600+ de forma atômica
        val previews = LibraryScanner.previewRenames(listOf(cleanSplitItem), "{TITLE}_{TITLE_ID}")
        assertEquals(1, previews.size)
        assertTrue(previews.first().willChange)
        val renamedCount = LibraryScanner.applyRenames(previews)
        assertEquals(1, renamedCount)
        val renamedBase = File(splitDir, "Meu Homebrew_LIBR00001.pkg.66600")
        assertTrue(renamedBase.isFile)
        assertTrue(File(splitDir, "Meu Homebrew_LIBR00001.pkg.66601").isFile)

        // Exportação CSV e JSON
        val csv = LibraryScanner.exportInventoryCsv(report)
        assertTrue(csv.contains("UP0001-LIBR00001_00-0000000000000001"))
        val json = LibraryScanner.exportInventoryJson(report)
        assertTrue(json.contains("\"itemCount\""))
    }

    @Test
    fun parallelScanIsDeterministicAndRespectsThumbnailBudget() {
        val lib = tmp.newFolder("colecao_paralela")
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(200) { it.toByte() }
        for (i in 1..6) {
            val src = tmp.newFolder("src_$i").apply {
                File(this, "PARAM.SFO").writeBytes(SfoTemplateFactory.homebrewAppBytes("Jogo $i", "PARL0000$i"))
                File(this, "ICON0.PNG").writeBytes(png)
                File(this, "USRDIR").mkdirs()
                File(this, "USRDIR/EBOOT.BIN").writeBytes(ByteArray(1024) { i.toByte() })
            }
            PkgPacker().pack(
                src,
                File(lib, "jogo_$i.pkg"),
                PackOptions(contentId = "UP0001-PARL0000${i}_00-000000000000000$i", finalized = false, profile = FolderProfile.STANDARD),
            )
        }
        val full = LibraryScanner().scanDirectory(lib, parallelism = 4, maxTotalThumbnailBytes = 1024 * 1024L)
        val single = LibraryScanner().scanDirectory(lib, parallelism = 1, maxTotalThumbnailBytes = 1024 * 1024L)
        assertEquals(6, full.items.size)
        assertEquals(single.items.map { it.titleId }, full.items.map { it.titleId })
        assertTrue(full.items.all { it.icon0Bytes != null })

        val capped = LibraryScanner().scanDirectory(
            lib,
            parallelism = 4,
            maxTotalThumbnailBytes = png.size.toLong() * 2,
        )
        assertEquals(6, capped.items.size)
        assertEquals(2, capped.items.count { it.icon0Bytes != null })
    }
}
