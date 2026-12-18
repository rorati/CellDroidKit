package dev.celldroid.core

import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.zip.ZipArchiveTools
import dev.celldroid.core.zip.ZipInnerKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipArchiveToolsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun compressInspectAndExtractFullOrFilteredPackages() {
        val srcDir = tmp.newFolder("conteudo")
        val subPkg = File(srcDir, "sub").apply { mkdirs() }
        val pkgBytes = ByteArray(2048) { (it * 3).toByte() }
        File(subPkg, "jogo.pkg").writeBytes(pkgBytes)

        val subRom = File(srcDir, "roms").apply { mkdirs() }
        val romBytes = ByteArray(1024) { (it xor 0x55).toByte() }
        File(subRom, "demo.z64").writeBytes(romBytes)

        val zipFile = File(tmp.root, "pacote.zip")
        val packRes = FileOutputStream(zipFile).use { fos ->
            ZipArchiveTools.compress(srcDir, fos)
        }
        assertEquals(2, packRes.archivedFiles)
        assertTrue(zipFile.isFile)

        val inspection = ZipArchiveTools.inspect({ FileInputStream(zipFile) }, zipFile.name, zipFile.length())
        assertEquals(1, inspection.pkgCount)
        assertEquals(1, inspection.romCount)
        assertEquals(0, inspection.isoCount)
        assertEquals(pkgBytes.size + romBytes.size.toLong(), inspection.totalUncompressedBytes)

        val fullDir = tmp.newFolder("extraido_tudo")
        val fullRes = ZipArchiveTools.extract({ FileInputStream(zipFile) }, DirectoryExtractionTarget(fullDir))
        assertEquals(2, fullRes.extractedFiles)
        assertArrayEquals(pkgBytes, File(fullDir, "sub/jogo.pkg").readBytes())
        assertArrayEquals(romBytes, File(fullDir, "roms/demo.z64").readBytes())

        val onlyPkgDir = tmp.newFolder("extraido_pkg")
        val filteredRes = ZipArchiveTools.extract(
            streamProvider = { FileInputStream(zipFile) },
            target = DirectoryExtractionTarget(onlyPkgDir),
            predicate = { !it.isDirectory && (it.kind == ZipInnerKind.PKG || it.kind == ZipInnerKind.ISO) },
            flattenToRoot = true,
        )
        assertEquals(1, filteredRes.extractedFiles)
        assertArrayEquals(pkgBytes, File(onlyPkgDir, "jogo.pkg").readBytes())
        assertFalse(File(onlyPkgDir, "demo.z64").exists())
    }

    @Test(expected = PkgPathTraversalException::class)
    fun rejectsZipSlipPathTraversalEntries() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("../escape.txt"))
            zos.write("malicioso".toByteArray())
            zos.closeEntry()
        }
        val evilBytes = baos.toByteArray()
        val outDir = tmp.newFolder("destino_seguro")
        ZipArchiveTools.extract(
            streamProvider = { ByteArrayInputStream(evilBytes) },
            target = DirectoryExtractionTarget(outDir),
        )
    }
}
