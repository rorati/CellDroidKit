package dev.celldroid.core

import dev.celldroid.core.cheats.ArtemisCheatEntry
import dev.celldroid.core.cheats.ArtemisCodeLine
import dev.celldroid.core.cheats.ArtemisNclTools
import dev.celldroid.core.crypto.BatchHashStatus
import dev.celldroid.core.crypto.BatchHashVerifier
import dev.celldroid.core.crypto.HashManifestKind
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgFormatException
import dev.celldroid.core.format.PkgHeader
import dev.celldroid.core.io.Fat32SplitOutputSink
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.io.validSlice
import dev.celldroid.core.service.MergeConflictPolicy
import dev.celldroid.core.service.MergeOptions
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgMerger
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.service.PkgPaths
import dev.celldroid.core.service.PkgResigner
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PkgMergerBatchHashArtemisTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun pkgMergerCombinesPackagesInStreamingAndMergesParamSfo() {
        val engine = JvmPkgCryptoEngine()
        val packer = PkgPacker(engine)
        val cid = "UP0001-BLUS90001_00-BASEGAME00000001"

        val basePkg = File(tmp.root, "base.pkg")
        val ebootV1 = "EBOOT_V1".toByteArray()
        val dataBase = ByteArray(1024) { 0x33 }
        packer.packEntries(
            listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(SfoTemplateFactory.homebrewApp("Jogo Base", "BLUS90001", appVer = "01.00"))),
                PkgVirtualEntry.FromBytes("USRDIR/EBOOT.BIN", ebootV1),
                PkgVirtualEntry.FromBytes("USRDIR/base.dat", dataBase),
            ),
            basePkg,
            PackOptions(contentId = cid, finalized = false),
        )

        val patchPkg = File(tmp.root, "patch.pkg")
        val ebootV2 = "EBOOT_V2_PATCHED".toByteArray()
        val dlcData = ByteArray(512) { 0x77 }
        packer.packEntries(
            listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(SfoTemplateFactory.homebrewApp("Jogo Base", "BLUS90001", appVer = "01.05"))),
                PkgVirtualEntry.FromBytes("USRDIR/EBOOT.BIN", ebootV2),
                PkgVirtualEntry.FromBytes("USRDIR/dlc.edat", dlcData),
            ),
            patchPkg,
            PackOptions(contentId = cid, finalized = true),
        )

        val mergedPkg = File(tmp.root, "merged_han.pkg")
        val merger = PkgMerger(engine)
        val plan = merger.planMerge(listOf(basePkg, patchPkg), MergeOptions(finalized = true, conflictPolicy = MergeConflictPolicy.KEEP_LAST))
        assertTrue(plan.overriddenPaths.contains("USRDIR/EBOOT.BIN"))

        val result = merger.merge(listOf(basePkg, patchPkg), mergedPkg, MergeOptions(finalized = true))
        assertEquals(plan.estimatedTotalSize, result.totalSize)
        assertTrue(PkgVerifier(engine).verify(mergedPkg).isValid)

        val insp = PkgInspector(engine).inspect(mergedPkg)
        assertEquals("01.05", insp.sfo?.appVer)
        assertEquals(cid, insp.header.contentId)

        val outDir = tmp.newFolder("merged_out")
        PkgUnpacker(engine).unpack(mergedPkg, outDir, writeManifest = false)
        assertArrayEquals(ebootV2, File(outDir, "USRDIR/EBOOT.BIN").readBytes())
        assertArrayEquals(dataBase, File(outDir, "USRDIR/base.dat").readBytes())
        assertArrayEquals(dlcData, File(outDir, "USRDIR/dlc.edat").readBytes())
    }

    private fun standard(name: String, portable: Boolean = false): File {
        val file = File(tmp.root, "$name.pkg")
        val sfo = SfoWriter.write(SfoTemplateFactory.homebrewApp(name, "BLUS90001"))
        PkgPacker().packEntries(
            listOf(PkgVirtualEntry.FromBytes("PARAM.SFO", sfo)), file,
            PackOptions(contentId = "UP0001-BLUS90001_00-BASEGAME00000001", finalized = portable,
                pkgType = if (portable) PkgConstants.PKG_TYPE_PORTABLE else PkgConstants.PKG_TYPE_CONSOLE),
        )
        return file
    }

    @Test
    fun mergeRejectsAliasingMixedProfilesAndHonorsExplicitSfoMerge() {
        val a = standard("first")
        val b = standard("second")
        val merger = PkgMerger()
        val options = MergeOptions(conflictPolicy = MergeConflictPolicy.ERROR_ON_CONFLICT)
        val files = listOf(a, b)
        assertEquals(1, merger.planMerge(files, options).itemCount)
        val out = File(tmp.root, "combined.pkg")
        merger.merge(files, out, options)
        assertEquals("second", PkgInspector().inspect(out).sfo?.title)
        assertThrows(IllegalArgumentException::class.java) { merger.planMerge(files, options.copy(mergeParamSfo = false)) }
        val before = b.readBytes()
        assertThrows(IllegalArgumentException::class.java) { merger.merge(files, b) }
        assertArrayEquals(before, b.readBytes())
        val broken = tmp.newFile("bad.pkg")
        val descriptors = File("/proc/self/fd")
        fun openSources() = descriptors.listFiles()?.count { runCatching { it.canonicalFile == a.canonicalFile }.getOrDefault(false) }
        val beforeFailure = openSources()
        assertThrows(PkgFormatException::class.java) { merger.planMerge(listOf(a, broken)) }
        assertEquals(beforeFailure, openSources())
        val custom = File(tmp.root, "custom.pkg")
        PkgPacker().packEntries(listOf(PkgVirtualEntry.FromBytes("dev_hdd0/theme/x", byteArrayOf(1))), custom,
            PackOptions(contentId = "UP0001-BLUS90001_00-BASEGAME00000001"))
        assertThrows(IllegalArgumentException::class.java) { merger.planMerge(listOf(custom, a)) }
    }

    @Test
    fun portableCmacCoversHeaderMetadataAndFooter() {
        val engine = JvmPkgCryptoEngine()
        val packed = standard("portable", portable = true)
        val resigned = File(tmp.root, "resigned.pkg")
        PkgResigner(engine).resign(packed, resigned, finalized = true)
        for (file in listOf(packed, resigned)) {
            val raw = file.readBytes()
            PkgArchive.open(file).use { archive ->
                fun checkCmac(from: Int, end: Int) {
                    val expected = engine.aes128Cmac(PkgCryptoConstants.GPKG_KEY_PSP, raw.copyOfRange(from, end))
                    assertArrayEquals(expected, raw.copyOfRange(end, end + 16))
                }
                checkCmac(0, 0x80)
                checkCmac(archive.header.metadataOffset, archive.metadataBlockEnd.toInt())
                checkCmac(0, raw.size - PkgConstants.FOOTER_SIZE)
            }
            assertTrue(PkgVerifier(engine).verify(file).isValid)
        }
    }

    @Test
    fun overflowAndUnsafePathsAreRejectedBeforeReadingOrWriting() {
        assertTrue(validSlice(Long.MAX_VALUE, 0, Long.MAX_VALUE))
        assertFalse(validSlice(Long.MAX_VALUE, 1, Long.MAX_VALUE))
        assertFalse(validSlice(0, -1, 2))
        val pkg = standard("bounds")
        val raw = pkg.readBytes()
        ByteBuffer.wrap(raw).putLong(0x20, Long.MAX_VALUE)
        assertThrows(PkgFormatException::class.java) { PkgHeader.parse(raw) }
        PkgArchive.open(pkg).use { archive ->
            val huge = archive.header.copy(itemCount = 250_001, totalSize = Long.MAX_VALUE, dataSize = 10_000_000)
            assertThrows(PkgFormatException::class.java) { huge.validate() }
            assertThrows(IllegalArgumentException::class.java) {
                archive.readItemData(archive.items.first(), Long.MAX_VALUE, ByteArray(2))
            }
        }
        for (path in listOf("a/../b", "a/./b", "a//b", "a\\..\\b", "../../dev_hdd0//x", ".")) {
            assertThrows(PkgPathTraversalException::class.java) { PkgPaths.mapItemPath(path) }
        }
        val dir = tmp.newFolder()
        assertThrows(IOException::class.java) { SingleFileOutputSink(dir) }
        assertTrue(dir.isDirectory)
        val existing = tmp.newFile("existing").apply { writeText("original") }
        SingleFileOutputSink(existing).apply {
            write(byteArrayOf(42))
            deleteAllOutputs()
        }
        assertEquals("original", existing.readText())
        val split = File(tmp.root, "parts")
        val blocked = File(tmp.root, "parts.66601").apply { mkdir() }
        val sink = Fat32SplitOutputSink(split, 3)
        assertThrows(IOException::class.java) { sink.write(ByteArray(4)) }
        assertFalse(File(tmp.root, "parts.66600").exists())
        assertTrue(blocked.isDirectory)
    }

    @Test
    fun bsdDigestsAndTextReadLimits() {
        for ((kind, length) in listOf(HashManifestKind.SHA1 to 40, HashManifestKind.SHA256 to 64)) {
            val digest = "a".repeat(length)
            val algo = kind.name.replace("SHA", "SHA-")
            val parsed = BatchHashVerifier.parseManifestText("$algo (test.bin) = $digest", kind)
            assertEquals(digest, parsed.single().expectedHex)
            assertThrows(IllegalArgumentException::class.java) { BatchHashVerifier.parseManifestText("$algo (x) = ${digest}ab", kind) }
        }
        val file = tmp.newFile("large.sha1")
        RandomAccessFile(file, "rw").use { it.setLength(4L * 1024 * 1024 + 1) }
        assertThrows(IllegalArgumentException::class.java) { BatchHashVerifier.parseManifestFile(file) }
        assertThrows(IllegalArgumentException::class.java) { ArtemisNclTools.parseFile(file) }
    }

    @Test
    fun batchHashVerifierGeneratesAndVerifiesSfvAndSha256Manifests() {
        val dir = tmp.newFolder("files")
        val a = File(dir, "disc.iso").apply { writeBytes("ISO_BYTES".toByteArray()) }
        val b = File(dir, "sub/patch.pkg").apply { parentFile!!.mkdirs(); writeBytes("PKG_BYTES".toByteArray()) }

        val sfvFile = File(dir, "check.sfv")
        BatchHashVerifier.generateManifest(listOf(a, b), dir, sfvFile, HashManifestKind.SFV)
        val sfvOk = BatchHashVerifier.verifyDirectory(sfvFile, dir)
        assertTrue(sfvOk.allMatched)
        assertEquals(2, sfvOk.matchedCount)

        val shaFile = File(dir, "SHA256SUMS.sha256")
        BatchHashVerifier.generateManifest(listOf(a, b), dir, shaFile, HashManifestKind.SHA256)
        assertTrue(BatchHashVerifier.verifyDirectory(shaFile, dir).allMatched)

        a.writeBytes("CORRUPTED".toByteArray())
        val shaFail = BatchHashVerifier.verifyDirectory(shaFile, dir)
        assertFalse(shaFail.allMatched)
        assertEquals(1, shaFail.mismatchCount)
        assertEquals(BatchHashStatus.MISMATCH, shaFail.results.first().status)

        val multi = BatchHashVerifier.computeFileChecksums(b)
        assertEquals(8, multi.crc32Hex.length)
        assertEquals(32, multi.md5Hex.length)
        assertEquals(40, multi.sha1Hex.length)
        assertEquals(64, multi.sha256Hex.length)
    }

    @Test
    fun artemisNclParseEditValidateAndFormatWork() {
        val sample = """
            # Game: Demon's Demo
            # TitleID: BLUS30443
            # Version: 01.00

            [Vida Infinita]
            1
            # Note: Ativo em combate
            00012340 FFFFFFFF ; HP maximo
            0 00012344 000003E8

            [Dinheiro]
            0
            00998877 0098967F
        """.trimIndent()

        val (doc, report) = ArtemisNclTools.parse(sample)
        assertTrue(report.issues.toString(), report.valid)
        assertEquals("BLUS30443", doc.titleId)
        assertEquals(2, doc.cheats.size)
        assertTrue(doc.cheats[0].enabled)
        assertFalse(doc.cheats[1].enabled)

        var edited = ArtemisNclTools.setCheatEnabled(doc, "Dinheiro", true)
        edited = ArtemisNclTools.addOrReplaceCheat(
            edited,
            ArtemisCheatEntry("Pulo Alto", true, listOf(ArtemisCodeLine("0", "00AA1122", "41200000"))),
        )
        edited = ArtemisNclTools.removeCheat(edited, "Vida Infinita")

        val outFile = File(tmp.root, "BLUS30443.ncl")
        ArtemisNclTools.writeAtomic(outFile, edited)
        val (reparsed, reReport) = ArtemisNclTools.parseFile(outFile)
        assertTrue(reReport.valid)
        assertEquals(2, reparsed.cheats.size)
        assertTrue(reparsed.cheats.all { it.enabled })

        val bad = ArtemisNclTools.parse("Title\n[Broken]\nZZZZZZZZ 1234")
        assertFalse(bad.second.valid)
    }
}
