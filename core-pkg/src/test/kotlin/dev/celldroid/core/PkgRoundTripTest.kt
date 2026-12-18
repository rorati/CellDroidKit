package dev.celldroid.core

import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.FolderValidator
import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.CheckStatus
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.service.PkgPaths
import dev.celldroid.core.service.PkgPerformanceGovernor
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.Random

class PkgRoundTripTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val contentId = "UP0001-TEST00001_00-0000000000000001"

    private fun sfoBytes() = SfoWriter.write(
        SfoDocument(
            listOf(
                SfoEntry.string("TITLE", "Teste", 128),
                SfoEntry.string("TITLE_ID", "TEST00001", 16),
                SfoEntry.string("CATEGORY", "HG"),
                SfoEntry.string("APP_VER", "01.00", 8),
                SfoEntry.int32("PARENTAL_LEVEL", 0),
            ),
        ),
    )

    private fun rnd(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }

    private fun standardFolder(name: String, bigBytes: Int = 3 * 1024 * 1024 + 7): File {
        val root = tmp.newFolder(name)
        File(root, "PARAM.SFO").writeBytes(sfoBytes())
        File(root, "ICON0.PNG").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + rnd(1001, 1))
        File(root, "PIC1.PNG").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + rnd(5000, 2))
        File(root, "USRDIR/sub/vazio").mkdirs()
        File(root, "USRDIR/EBOOT.BIN").writeBytes(byteArrayOf(0x53, 0x43, 0x45, 0) + rnd(12345, 3))
        File(root, "USRDIR/sub/dados.bin").writeBytes(rnd(bigBytes, 4))
        File(root, "USRDIR/sub/zero.txt").writeBytes(ByteArray(0))
        File(root, "USRDIR/sub/ímpar ç.dat").writeBytes(rnd(17, 5))
        return root
    }

    private fun relFiles(root: File): Map<String, File> = root.walkTopDown()
        .filter { it != root && it.name != RepackManifest.FILE_NAME }
        .associateBy { it.relativeTo(root).invariantSeparatorsPath }

    private fun assertSameTree(expected: File, actual: File) {
        val e = relFiles(expected)
        val a = relFiles(actual)
        assertEquals(e.keys.sorted(), a.keys.sorted())
        for ((k, f) in e) {
            if (f.isFile) assertArrayEquals("Conteúdo divergente em $k", f.readBytes(), a.getValue(k).readBytes())
            else assertTrue(a.getValue(k).isDirectory)
        }
    }

    private fun fullCycle(src: File, options: PackOptions, out: File = tmp.root.resolve("out-${src.name}.pkg")): File {
        val res = PkgPacker().pack(src, out, options)
        val first = res.outputFiles.first()
        val ins = PkgInspector().inspect(first)
        assertEquals(res.header, ins.header)
        val rep = PkgVerifier().verify(first, verifyHanSignature = true)
        assertTrue(rep.checks.toString(), rep.isValid)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_HEADER)!!.status)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_METADATA)!!.status)
        assertEquals(CheckStatus.PASSED, rep.check(PkgVerifier.ID_FOOTER)!!.status)
        if (ins.header.isRetail) {
            assertEquals(true, rep.hanSignatureValid)
        }
        val dest = tmp.newFolder("unpack-${src.name}")
        PkgUnpacker().unpack(first, dest)
        assertSameTree(src, dest)
        return dest
    }

    @Test
    fun debugStandardRoundTrip() {
        val src = standardFolder("debug")
        val dest = fullCycle(src, PackOptions(contentId = contentId, finalized = false))
        val pkg = tmp.root.resolve("out-debug.pkg")
        val ins = PkgInspector().inspect(pkg)
        assertEquals(PkgConstants.REVISION_DEBUG, ins.header.revision)
        assertEquals("TEST00001", ins.sfo!!.titleId)
        assertArrayEquals(File(src, "ICON0.PNG").readBytes(), ins.icon0)
        assertArrayEquals(File(src, "PIC1.PNG").readBytes(), ins.pic1)
        assertEquals(PkgItemEntry.DEFAULT_SELF_FLAGS, ins.items.first { it.rawName == "USRDIR/EBOOT.BIN" }.entry.flags)
        val manifest = RepackManifest.readFrom(dest)!!
        assertEquals(contentId, manifest.contentId)
        assertFalse(manifest.isFinalized)

        // Reempacotar a partir da pasta extraída usa o manifesto e preserva as flags.
        val again = PkgPacker().pack(dest, tmp.root.resolve("again.pkg"))
        assertEquals(contentId, again.header.contentId)
        val ins2 = PkgInspector().inspect(again.outputFiles.first())
        assertEquals(ins.items.map { it.rawName to it.entry.flags }, ins2.items.map { it.rawName to it.entry.flags })
    }

    @Test
    fun finalizedHanRoundTrip() {
        val src = standardFolder("han")
        fullCycle(src, PackOptions(contentId = contentId, finalized = true))
        val pkg = tmp.root.resolve("out-han.pkg")
        PkgArchive.open(pkg).use { a ->
            assertTrue(a.header.isRetail)
            assertEquals(PkgConstants.FOOTER_SIZE.toLong(), a.header.footerSize)
            assertEquals(0xC0, a.header.metadataOffset)
            assertEquals(a.metadataBlockEnd + PkgConstants.METADATA_TRAILER_SIZE, a.header.dataOffset)
        }
    }

    @Test
    fun customPathRoundTrip() {
        val src = tmp.newFolder("custom")
        File(src, "dev_hdd0/game/ABCD00001/USRDIR").mkdirs()
        File(src, "dev_hdd0/game/ABCD00001/USRDIR/tema.png").writeBytes(rnd(4096, 11))
        File(src, "dev_hdd0/tmp/lista.txt").apply { parentFile.mkdirs(); writeText("linha 1\nlinha 2\n") }
        assertEquals(FolderProfile.CUSTOM_PATH, FolderValidator.detectProfile(src))
        assertTrue(FolderValidator.validate(src).isValid)

        val dest = fullCycle(src, PackOptions(contentId = "CUSTOM-INSTALLER_00-0000000000000000"))
        val ins = PkgInspector().inspect(tmp.root.resolve("out-custom.pkg"))
        assertTrue(ins.items.all { it.rawName.startsWith("../../dev_hdd0") })
        assertFalse(ins.items.any { it.rawName.startsWith("../../../../") })
        assertEquals(0x09, ins.contentType)
        assertEquals(0x0E, ins.packageType)
        assertEquals(0x03, ins.drmType)
        assertTrue(RepackManifest.readFrom(dest)!!.isCustomPath)
        assertEquals("../../dev_hdd0/x", PkgPaths.toCustomPackageName("../../dev_hdd0/x"))
        assertEquals("../../dev_hdd0/x", PkgPaths.toCustomPackageName("dev_hdd0/x"))
    }

    @Test
    fun splitFat32RoundTripInspectingFirstPart() {
        val src = standardFolder("split", bigBytes = 2 * 1024 * 1024)
        val out = tmp.root.resolve("split.pkg")
        val res = PkgPacker().pack(
            src, out,
            PackOptions(contentId = contentId, finalized = true, splitFat32 = true, maxPartBytes = 700_000),
        )
        assertTrue(res.outputFiles.size >= 3)
        assertEquals("split.pkg.66600", res.outputFiles.first().name)
        assertFalse(out.exists())
        assertEquals(res.totalSize, res.outputFiles.sumOf { it.length() })
        val p0 = res.outputFiles.first()
        val ins = PkgInspector().inspect(p0)
        assertEquals(res.outputFiles.size, ins.partCount)
        assertTrue(ins.isSplit)
        assertEquals("TEST00001", ins.sfo!!.titleId)
        assertTrue(PkgVerifier().verify(p0, verifyHanSignature = true).isValid)
        val dest = tmp.newFolder("split-out")
        PkgUnpacker().unpack(p0, dest)
        assertSameTree(src, dest)
    }

    @Test
    fun cancelledPackRemovesAllOutputs() {
        val src = standardFolder("cancel", bigBytes = 12 * 1024 * 1024)
        for (split in listOf(false, true)) {
            val out = tmp.root.resolve("cancel-$split.pkg")
            val token = AtomicCancellationToken()
            try {
                PkgPacker().pack(
                    src, out, PackOptions(contentId = contentId, splitFat32 = split, maxPartBytes = 1_000_000),
                    listener = { if (it.bytesProcessed > 3_000_000) token.cancel() }, cancellation = token,
                )
                fail("Deveria cancelar")
            } catch (_: TaskCancelledException) {
            }
            assertFalse(out.exists())
            assertTrue(tmp.root.listFiles()!!.none { it.name.startsWith("cancel-$split.pkg") })
        }
    }

    @Test
    fun cancelledUnpackRemovesPartialFiles() {
        val src = standardFolder("cancelu", bigBytes = 12 * 1024 * 1024)
        val pkg = PkgPacker().pack(src, tmp.root.resolve("cu.pkg"), PackOptions(contentId = contentId)).outputFiles.first()
        val dest = tmp.newFolder("cu-out")
        val token = AtomicCancellationToken()
        try {
            PkgUnpacker().unpack(pkg, dest, listener = { if (it.bytesProcessed > 4_000_000) token.cancel() }, cancellation = token)
            fail("Deveria cancelar")
        } catch (_: TaskCancelledException) {
        }
        assertTrue(dest.isDirectory)
        assertTrue("Restaram: ${dest.list()!!.toList()}", dest.list()!!.isEmpty())
    }

    @Test
    fun pathTraversalIsRejected() {
        val out = tmp.newFolder("safe")
        assertEquals("dev_hdd0/game/X", PkgPaths.mapItemPath("../../dev_hdd0/game/X"))
        for (bad in listOf("USRDIR/../../../etc/passwd", "/etc/passwd", "a/../../b", "..")) {
            try {
                PkgPaths.resolveSafely(out, PkgPaths.mapItemPath(bad))
                fail("Deveria rejeitar $bad")
            } catch (_: PkgPathTraversalException) {
            }
        }
        assertTrue(PkgPaths.resolveSafely(out, "USRDIR/a/../b").path.startsWith(out.canonicalPath))
    }

    @Test
    fun fastResolverRejectsTraversalAndAbsoluteOrEmptyPaths() {
        val base = tmp.newFolder("base").canonicalFile
        val paths = PkgPaths.ExtractionPaths(base)
        for (bad in listOf("", ".", "..", "a/../b", "a\\..\\b", "/a", "C:\\a", "a\u0000b", base.path + "/a")) {
            assertThrows(bad, PkgPathTraversalException::class.java) { paths.resolve(bad) }
        }
        assertEquals(File(base, "a/b"), paths.resolve("a\\b"))
        assertEquals(File(base, "a/c"), paths.resolve("a/./c"))
    }

    @Test
    fun unpackRejectsExistingAndDanglingLinksBeforeAnyWrite() {
        val source = standardFolder("source", 256)
        val pkg = File(tmp.root, "links.pkg")
        PkgPacker().pack(source, pkg, PackOptions(contentId = contentId))
        val outside = tmp.newFolder("outside")
        val protected = File(outside, "original").apply { writeText("preservar") }
        val missing = File(outside, "ausente")
        val links = listOf(
            "USRDIR" to outside,
            "USRDIR/sub" to outside,
            "USRDIR/sub/dados.bin" to protected,
            "USRDIR/sub/zero.txt" to missing,
            RepackManifest.FILE_NAME to missing,
        )
        for ((index, pair) in links.withIndex()) {
            val dest = tmp.newFolder("dest-$index")
            val link = File(dest, pair.first)
            link.parentFile.mkdirs()
            Files.createSymbolicLink(link.toPath(), pair.second.toPath())
            try {
                assertThrows(PkgPathTraversalException::class.java) { PkgUnpacker().unpack(pkg, dest) }
                assertFalse(File(dest, "ICON0.PNG").exists())
                assertEquals("preservar", protected.readText())
                assertFalse(missing.exists())
                assertEquals(listOf(protected), outside.listFiles()!!.toList())
            } finally {
                Files.delete(link.toPath())
            }
        }
    }

    @Test
    fun unpackRechecksExistingDirectoriesAfterPlanning() {
        val src = standardFolder("source", 256)
        val pkg = File(tmp.root, "late.pkg")
        PkgPacker().pack(src, pkg, PackOptions(contentId = contentId))
        val dest = tmp.newFolder("out")
        val outside = tmp.newFolder("outside")
        val link = File(dest, "USRDIR").toPath()
        val governor = PkgPerformanceGovernor(onProfileSelected = {
            Files.createSymbolicLink(link, outside.toPath())
        })
        try {
            assertThrows(PkgPathTraversalException::class.java) {
                PkgUnpacker(governor = governor).unpack(pkg, dest)
            }
            assertTrue(outside.list()!!.isEmpty())
            assertFalse(File(dest, "ICON0.PNG").exists())
        } finally {
            Files.deleteIfExists(link)
        }
    }

    @Test
    fun smallWriteBoundaryAndChannelFallbackPreserveOffsets() {
        val src = standardFolder("source", 65536)
        for (index in 0 until 24) {
            File(src, "USRDIR/sub/item-$index").writeBytes(rnd(listOf(0, 1, 65535, 65536, 65537)[index % 5], index.toLong()))
        }
        val pkg = File(tmp.root, "scratch.pkg")
        PkgPacker().pack(src, pkg, PackOptions(contentId = contentId))
        for (threads in listOf(1, 6)) {
            val dest = tmp.newFolder("dest-$threads")
            File(dest, "USRDIR/sub").mkdirs()
            val governor = PkgPerformanceGovernor(ioThreadOverride = threads)
            val result = PkgUnpacker(governor = governor).unpack(pkg, dest)
            assertFalse(File(dest, "USRDIR/sub") in result.createdDirectories)
            assertSameTree(src, dest)
        }
    }

    @Test
    fun standardProfileRequiresParamSfo() {
        val src = tmp.newFolder("nosfo")
        File(src, "USRDIR").mkdirs()
        File(src, "USRDIR/a.bin").writeBytes(rnd(10, 1))
        val res = FolderValidator.validate(src, FolderProfile.STANDARD)
        assertFalse(res.isValid)
        try {
            PkgPacker().pack(src, tmp.root.resolve("x.pkg"), PackOptions(contentId = contentId))
            fail("Deveria rejeitar")
        } catch (_: IllegalArgumentException) {
        }
        assertFalse(tmp.root.resolve("x.pkg").exists())
    }
}
