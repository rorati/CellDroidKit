package dev.celldroid.isokit

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.io.DirectoryExtractionTarget
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoFormat
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.Random
import kotlin.io.path.createTempDirectory

class IsoKitTest {
    private val kit = IsoKit(IsoKitConfig(engine = JvmPkgCryptoEngine(), cryptoThreads = 2))

    private fun buildSampleDiscFolder(root: File, systemVer: String = "04.8000", bigPayloadBytes: Int = 180_000): Map<String, ByteArray> {
        val gameDir = File(root, "PS3_GAME").apply { mkdirs() }
        val usrDir = File(gameDir, "USRDIR").apply { mkdirs() }
        val mediaDir = File(usrDir, "Dados Especiais (Café)").apply { mkdirs() }

        val sfoBytes = SfoWriter.write(
            SfoTemplateFactory.homebrewApp(
                title = "Jogo Teste ISO",
                titleId = "BLUS12345",
                systemVersion = systemVer,
            ),
        )
        val iconBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(64) { it.toByte() }
        val pic1Bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4) + ByteArray(128) { (it * 3).toByte() }
        val sfbBytes = "DISC_META_HEADER_TEST".toByteArray(Charsets.US_ASCII)
        val ebootBytes = ByteArray(bigPayloadBytes).also { Random(42).nextBytes(it) }
        val longUnicodeFileBytes = "Conteúdo Joliet UTF-16BE com acentuação!".toByteArray(Charsets.UTF_8)

        File(root, "PS3_DISC.SFB").writeBytes(sfbBytes)
        File(gameDir, "PARAM.SFO").writeBytes(sfoBytes)
        File(gameDir, "ICON0.PNG").writeBytes(iconBytes)
        File(gameDir, "PIC1.PNG").writeBytes(pic1Bytes)
        File(usrDir, "EBOOT.BIN").writeBytes(ebootBytes)
        File(mediaDir, "Arquivo Longo Acentuação [01].bin").writeBytes(longUnicodeFileBytes)

        return mapOf(
            "PS3_DISC.SFB" to sfbBytes,
            "PS3_GAME/PARAM.SFO" to sfoBytes,
            "PS3_GAME/ICON0.PNG" to iconBytes,
            "PS3_GAME/PIC1.PNG" to pic1Bytes,
            "PS3_GAME/USRDIR/EBOOT.BIN" to ebootBytes,
            "PS3_GAME/USRDIR/Dados Especiais (Café)/Arquivo Longo Acentuação [01].bin" to longUnicodeFileBytes,
        )
    }

    @Test
    fun folderValidationDetectsMissingSfoAndWarnsOptionalFiles() {
        val work = createTempDirectory("iso_val").toFile()
        try {
            val emptyFolder = File(work, "empty").apply { mkdirs() }
            val emptyVal = IsoFolderValidator.validate(emptyFolder)
            assertFalse(emptyVal.isValid)
            assertTrue(emptyVal.errors.any { "PARAM.SFO" in it })

            val minimal = File(work, "minimal").apply {
                File(this, "PS3_GAME").mkdirs()
                File(this, "PS3_GAME/PARAM.SFO").writeBytes(SfoTemplateFactory.homebrewAppBytes("Mini", "MINI00001"))
            }
            val minVal = IsoFolderValidator.validate(minimal)
            assertTrue(minVal.isValid)
            assertTrue(minVal.warnings.size >= 2)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun buildInspectExtractRoundTripPreservesJolietNamesAndSfo() = runTest {
        val work = createTempDirectory("iso_roundtrip").toFile()
        try {
            val src = File(work, "disc_src").apply { mkdirs() }
            val expected = buildSampleDiscFolder(src)
            val isoFile = File(work, "game.iso")

            val buildRes = kit.buildFromFolder(src, isoFile, splitFat32 = false)
            assertEquals(listOf("game.iso"), buildRes.outputLabels)
            assertEquals("BLUS-12345", buildRes.discId)
            assertEquals(0L, buildRes.totalSize % ISO_SECTOR_SIZE)

            val ins = kit.inspect(isoFile)
            assertTrue(ins.hasJoliet)
            assertFalse(ins.isEncrypted)
            assertEquals("BLUS-12345", ins.discId)
            assertEquals("Jogo Teste ISO", ins.sfo?.title)
            assertEquals("04.8000", ins.sfo?.systemVer)
            assertArrayEquals(expected["PS3_GAME/ICON0.PNG"], ins.icon0)
            assertArrayEquals(expected["PS3_GAME/PIC1.PNG"], ins.pic1)
            assertEquals(expected.size, ins.fileCount)
            assertTrue(ins.entries.any { it.path == "PS3_GAME/USRDIR/Dados Especiais (Café)/Arquivo Longo Acentuação [01].bin" })

            // Extração local
            val outLocal = File(work, "out_local")
            val exRes = kit.extract(isoFile, outLocal)
            assertEquals(expected.size, exRes.extractedFiles)
            assertFalse(exRes.decrypted)
            for ((rel, bytes) in expected) {
                assertArrayEquals("Mismatch on $rel", bytes, File(outLocal, rel).readBytes())
            }

            // Extração via ExtractionTarget (SAF-ready)
            val outTargetDir = File(work, "out_target").apply { mkdirs() }
            val target = DirectoryExtractionTarget(outTargetDir, isSharedStorage = true)
            FileByteSource(isoFile).use { s ->
                val targetRes = kit.extractToTarget(s, target)
                assertEquals(expected.size, targetRes.extractedFiles)
            }
            for ((rel, bytes) in expected) {
                assertArrayEquals("Target mismatch on $rel", bytes, File(outTargetDir, rel).readBytes())
            }
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun fat32SplitAutoInspectExtractAndJoinMatchOriginalByteForByte() = runTest {
        val work = createTempDirectory("iso_split").toFile()
        try {
            val src = File(work, "disc_src").apply { mkdirs() }
            val expected = buildSampleDiscFolder(src, bigPayloadBytes = 250_000)
            val singleIso = File(work, "full.iso")
            kit.buildFromFolder(src, singleIso)
            val origBytes = singleIso.readBytes()

            // Split direto a partir de buildFromFolder + splitFat32 = true com parte pequena múltipla de 2048 B
            val splitBase = File(work, "split_game.iso")
            val buildSplit = kit.buildFromFolder(src, splitBase, splitFat32 = true, maxPartBytes = 81_920L)
            assertTrue(buildSplit.outputFiles.size >= 4)
            assertTrue(buildSplit.outputFiles.first().name == "split_game.iso.0")
            assertTrue(buildSplit.outputFiles[1].name == "split_game.iso.1")

            // Abertura automática a partir da parte .0 ou .1
            val insFromPart = kit.inspect(buildSplit.outputFiles[1])
            assertEquals(buildSplit.outputFiles.size, insFromPart.partCount)
            assertEquals("Jogo Teste ISO", insFromPart.sfo?.title)

            val outDir = File(work, "out_from_split")
            kit.extract(buildSplit.outputFiles.first(), outDir)
            for ((rel, bytes) in expected) {
                assertArrayEquals(bytes, File(outDir, rel).readBytes())
            }

            // Junção de volta em arquivo único idêntico byte a byte
            val rejoined = File(work, "rejoined.iso")
            kit.join(buildSplit.outputFiles, rejoined)
            assertArrayEquals(origBytes, rejoined.readBytes())

            // IsoSplitter.splitFile a partir de arquivo único
            val resplitDir = File(work, "resplit").apply { mkdirs() }
            val resplitParts = kit.split(singleIso, File(resplitDir, "movie.iso"), maxPartBytes = 90_112L)
            assertTrue(resplitParts.size >= 3)
            assertEquals("movie.iso.0", resplitParts.first().name)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun sfoPatcherUpdatesSystemVersionInPlaceAndToSink() = runTest {
        val work = createTempDirectory("iso_patch").toFile()
        try {
            val src = File(work, "disc_src").apply { mkdirs() }
            buildSampleDiscFolder(src, systemVer = "04.8800", bigPayloadBytes = 40_000)
            val iso = File(work, "patchable.iso")
            kit.buildFromFolder(src, iso)

            val sinkOut = File(work, "patched_copy.iso")
            FileByteSource(iso).use { s ->
                val sinkRes = kit.patchMinVersionToSink(s, SingleFileOutputSink(sinkOut), "03.5500")
                assertEquals("04.8800", sinkRes.previousVersion)
                assertEquals("03.5500", sinkRes.updatedVersion)
                assertFalse(sinkRes.inPlace)
            }
            assertEquals("03.5500", kit.inspect(sinkOut).sfo?.systemVer)

            val inPlaceRes = kit.patchMinVersion(iso, "04.2100")
            assertEquals("04.8800", inPlaceRes.previousVersion)
            assertEquals("04.2100", inPlaceRes.updatedVersion)
            assertTrue(inPlaceRes.inPlace)

            val reInspected = kit.inspect(iso)
            assertEquals("04.2100", reInspected.sfo?.systemVer)
            val parsedOut = SfoParser.parse(reInspected.sfoBytes!!)
            assertEquals("04.2100", parsedOut.systemVer)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun keyParserAndAes128CbcEncryptDecryptRoundTripRespectsRegionTable() = runTest {
        val hexKey = "2b7e1516 28aed2a6-abf71588:09cf4f3c"
        val key = IsoKeyParser.parseHex(hexKey)
        assertEquals(16, key.size)
        assertArrayEquals(key, IsoKeyParser.parseKeyBytes(key))
        assertThrows(IllegalArgumentException::class.java) { IsoKeyParser.parseHex("1234") }
        assertThrows(IllegalArgumentException::class.java) { IsoKeyParser.parseHex("ZZZZ151628aed2a6abf7158809cf4f3c") }

        val work = createTempDirectory("iso_crypto").toFile()
        try {
            val src = File(work, "disc_src").apply { mkdirs() }
            val expected = buildSampleDiscFolder(src, bigPayloadBytes = 160_000)
            val plainIso = File(work, "plain.iso")
            val encIso = File(work, "encrypted.iso")
            val decIso = File(work, "decrypted.iso")
            val dkeyFile = File(work, "external.dkey").apply { writeText("2b7e151628aed2a6abf7158809cf4f3c\n") }
            val loadedKey = IsoKeyParser.parseKeyFile(dkeyFile)

            kit.buildFromFolder(src, plainIso)
            val origBytes = plainIso.readBytes()

            FileByteSource(plainIso).use { srcPlain ->
                val encRes = kit.encrypt(srcPlain, SingleFileOutputSink(encIso), loadedKey)
                assertTrue(encRes.encrypted)
                assertTrue(encRes.processedEncryptedSectors > 0L)
            }

            // Inspeção sem chave vê imagem criptografada e sem PARAM.SFO decifrável
            val insNoKey = kit.inspect(encIso)
            assertTrue(insNoKey.isEncrypted)
            assertEquals(1, insNoKey.encryptedRegionCount)
            assertNull(insNoKey.sfo)

            // Inspeção com chave externa decifra SFO e mídias em O(1)
            val insWithKey = kit.inspect(encIso, loadedKey)
            assertTrue(insWithKey.isEncrypted)
            assertEquals("Jogo Teste ISO", insWithKey.sfo?.title)
            assertArrayEquals(expected["PS3_GAME/ICON0.PNG"], insWithKey.icon0)

            // Extração direta sem chave deve falhar; com chave externa extrai idêntico
            assertThrows(IllegalStateException::class.java) {
                IsoExtractor(JvmPkgCryptoEngine()).extract(encIso, File(work, "fail_extract"))
            }
            val exEncOut = File(work, "ok_enc_extract")
            val exEncRes = kit.extract(encIso, exEncOut, loadedKey)
            assertTrue(exEncRes.decrypted)
            for ((rel, bytes) in expected) {
                assertArrayEquals("Encrypted extract mismatch on $rel", bytes, File(exEncOut, rel).readBytes())
            }

            // Descriptografia completa volta ao ISO plano idêntico ao original
            FileByteSource(encIso).use { srcEnc ->
                val decRes = kit.decrypt(srcEnc, SingleFileOutputSink(decIso), loadedKey)
                assertFalse(decRes.encrypted)
                assertTrue(decRes.processedEncryptedSectors > 0L)
            }
            assertFalse(kit.inspect(decIso).isEncrypted)
            assertArrayEquals(origBytes, decIso.readBytes())
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun flowCancellationCleansUpPartialIsoOutputs() = runTest {
        val work = createTempDirectory("iso_cancel").toFile()
        try {
            val src = File(work, "disc_src").apply { mkdirs() }
            buildSampleDiscFolder(src, bigPayloadBytes = 32 * 1024 * 1024)
            val outIso = File(work, "cancelled.iso")

            val events = mutableListOf<IsoKitEvent<IsoBuildResult>>()
            val job = launch(Dispatchers.Default) {
                kit.buildFromFolderFlow(src, outIso).collect { ev ->
                    events += ev
                    if (ev is IsoKitEvent.ProgressUpdate && ev.progress.stage == TaskStage.PACKING && ev.progress.bytesProcessed > 0) {
                        throw CancellationException("Cancelar no meio")
                    }
                }
            }
            job.join()
            assertFalse("Arquivo ISO parcial deveria ser removido ao cancelar", outIso.exists())
            assertTrue(events.any { it is IsoKitEvent.ProgressUpdate })
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun surgicalSfoPatchPreservesRetailPaddingOnSingleAndSplitIso() = runTest {
        val work = createTempDirectory("iso_surgical_sfo").toFile()
        try {
            // Constrói um PARAM.SFO estilo retail com maxLen=16 em PS3_SYSTEM_VER, slack customizado (0x3C)
            // e 128 bytes extras de padding (0x5A) ao final da tabela.
            val templateDoc = SfoTemplateFactory.homebrewApp(
                title = "Retail Layout Test",
                titleId = "BLUS45678",
                systemVersion = "04.8800",
            ).with(
                SfoEntry(
                    key = "PS3_SYSTEM_VER",
                    format = SfoFormat.UTF8,
                    data = "04.8800\u0000".toByteArray(Charsets.US_ASCII),
                    maxLength = 16,
                    slack = ByteArray(8) { 0x3C },
                ),
            )
            val baseSfo = SfoWriter.write(templateDoc)
            val retailSfo = ByteArray(baseSfo.size + 128)
            System.arraycopy(baseSfo, 0, retailSfo, 0, baseSfo.size)
            for (i in baseSfo.size until retailSfo.size) {
                retailSfo[i] = 0x5A.toByte()
            }

            val fillerBeforeSfo = ByteArray(48 * 1024) { (it * 13).toByte() }
            val singleIso = File(work, "retail_single.iso")
            val inputs = listOf(
                IsoTreeInput.FromBytes("00_PAD/FILLER.BIN", fillerBeforeSfo),
                IsoTreeInput.FromBytes("PS3_GAME/PARAM.SFO", retailSfo),
            )
            kit.buildFileTree(inputs, singleIso)
            val beforeBytes = singleIso.readBytes()

            val singlePatch = kit.patchMinVersion(singleIso, "03.5500")
            assertEquals("04.8800", singlePatch.previousVersion)
            assertEquals("03.5500", singlePatch.updatedVersion)
            assertTrue(singlePatch.inPlace)

            val afterBytes = singleIso.readBytes()
            assertEquals(beforeBytes.size, afterBytes.size)
            val changedIndices = beforeBytes.indices.filter { beforeBytes[it] != afterBytes[it] }
            assertTrue("Esperado patch cirúrgico <= 8 bytes, alterados=${changedIndices.size}", changedIndices.isNotEmpty() && changedIndices.size <= 8)
            assertTrue((changedIndices.last() - changedIndices.first()) < 8)

            val inspectedSingle = kit.inspect(singleIso)
            assertEquals("03.5500", inspectedSingle.sfo?.systemVer)
            assertEquals(retailSfo.size, inspectedSingle.sfoBytes?.size)
            // Confirma preservação do slack interno (0x3C) e do padding final retail (0x5A)
            val patchedParsed = SfoParser.parse(inspectedSingle.sfoBytes!!)
            assertEquals(16, patchedParsed["PS3_SYSTEM_VER"]?.maxLength)
            for (i in baseSfo.size until retailSfo.size) {
                assertEquals(0x5A.toByte(), inspectedSingle.sfoBytes!![i])
            }

            // ISO dividida onde PARAM.SFO cai em uma parte posterior (.iso.k com k >= 1)
            val splitBase = File(work, "retail_split.iso")
            val splitBuild = kit.buildFileTree(
                inputs = inputs,
                outputFile = splitBase,
                splitFat32 = true,
                maxPartBytes = 16L * ISO_SECTOR_SIZE, // 32 KiB por parte => PARAM.SFO fica após os 48 KiB do filler
            )
            assertTrue(splitBuild.outputFiles.size >= 3)

            val splitPatch = kit.patchMinVersion(splitBuild.outputFiles.first(), "03.5500")
            assertEquals("04.8800", splitPatch.previousVersion)
            assertEquals("03.5500", splitPatch.updatedVersion)
            assertTrue(splitPatch.inPlace)
            assertTrue(
                "Patch deveria atingir uma parte .iso.k posterior (k >= 1), mas foi ${splitPatch.outputLabels}",
                splitPatch.outputLabels.none { it.endsWith(".iso.0") },
            )
            assertEquals("03.5500", kit.inspect(splitBuild.outputFiles.first()).sfo?.systemVer)

            val rejoined = File(work, "rejoined_after_patch.iso")
            kit.join(splitBuild.outputFiles, rejoined)
            assertArrayEquals(afterBytes, rejoined.readBytes())
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun splitOutputSinkCleansOrphanPartsAndTruncatesLastPartUnconditionally() {
        val work = createTempDirectory("iso_orphan_parts").toFile()
        try {
            val base = File(work, "disc.iso")
            val stale0 = File(work, "disc.iso.0").apply { writeBytes(ByteArray(8192) { 0x11 }) }
            val stale1 = File(work, "disc.iso.1").apply { writeBytes(ByteArray(8192) { 0x22 }) }
            val stale2 = File(work, "disc.iso.2").apply { writeBytes(ByteArray(8192) { 0x33 }) }
            val orphanGap = File(work, "disc.iso.7").apply { writeBytes(ByteArray(4096) { 0x77 }) }
            assertTrue(stale0.isFile && stale1.isFile && stale2.isFile && orphanGap.isFile)

            val sink = IsoSplitOutputSink(base, maxPartBytes = 4096L)
            // No init todas as partes antigas/órfãs (.0, .1, .2 e .7) devem ter sido removidas
            assertFalse(stale0.exists())
            assertFalse(stale1.exists())
            assertFalse(stale2.exists())
            assertFalse(orphanGap.exists())

            val payload = ByteArray(6000) { (it and 0xFF).toByte() }
            // Escreve sem chamar preallocate (expectedTotalBytes == 0) e infla a última parte antes do close()
            sink.write(payload)
            val lastPart = sink.writtenFiles.last()
            RandomAccessFile(lastPart, "rw").use { it.setLength(4096L) }
            assertEquals(4096L, lastPart.length())

            sink.close()
            assertEquals(listOf("disc.iso.0", "disc.iso.1"), sink.writtenLabels)
            assertEquals(4096L, sink.writtenFiles[0].length())
            assertEquals(1904L, sink.writtenFiles[1].length())
            assertEquals(2, IsoSplitFiles.discoverParts(base).size)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun jolietLongNamesDeduplicatePreservingExtensionAndEmptyFileTreeSucceeds() = runTest {
        val work = createTempDirectory("iso_joliet_empty").toFile()
        try {
            val sharedPrefix = "a".repeat(66)
            val data1 = "MODULO_ALPHA".toByteArray(Charsets.UTF_8)
            val data2 = "MODULO_BETA".toByteArray(Charsets.UTF_8)
            val data3 = "MODULO_GAMMA".toByteArray(Charsets.UTF_8)
            val longIso = File(work, "long_joliet.iso")

            kit.buildFileTree(
                inputs = listOf(
                    IsoTreeInput.FromBytes("USRDIR/${sharedPrefix}_alpha.sprx", data1),
                    IsoTreeInput.FromBytes("USRDIR/${sharedPrefix}_beta.sprx", data2),
                    IsoTreeInput.FromBytes("USRDIR/${sharedPrefix}_gamma.sprx", data3),
                ),
                outputFile = longIso,
            )

            val ins = kit.inspect(longIso)
            val fileEntries = ins.entries.filter { !it.isDirectory }
            assertEquals(3, fileEntries.size)
            val leafNames = fileEntries.map { it.path.substringAfterLast('/') }
            assertEquals(3, leafNames.distinct().size)
            for (leaf in leafNames) {
                assertTrue("Nome Joliet excedeu 64 chars (${leaf.length}): $leaf", leaf.length <= 64)
                assertTrue("Extensão .sprx não preservada em: $leaf", leaf.endsWith(".sprx"))
            }

            val extractedDir = File(work, "extracted_long")
            val exRes = kit.extract(longIso, extractedDir)
            assertEquals(3, exRes.extractedFiles)
            val extractedPayloads = leafNames.map { File(extractedDir, "USRDIR/$it").readText(Charsets.UTF_8) }.toSet()
            assertEquals(setOf("MODULO_ALPHA", "MODULO_BETA", "MODULO_GAMMA"), extractedPayloads)

            // Árvore sem arquivos (allFiles.isEmpty()) deve construir e inspecionar sem exceção
            val dirOnlyIso = File(work, "dirs_only.iso")
            val dirOnlyBuild = kit.buildFileTree(
                inputs = listOf(IsoTreeInput.Directory("ESTRUTURA/VAZIA")),
                outputFile = dirOnlyIso,
                volumeId = "EMPTY_TREE",
            )
            assertEquals(0, dirOnlyBuild.fileCount)
            val dirOnlyIns = kit.inspect(dirOnlyIso)
            assertEquals(0, dirOnlyIns.fileCount)
            assertTrue(dirOnlyIns.entries.any { it.isDirectory && it.path == "ESTRUTURA/VAZIA" })
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun sanitizeIsoNameRejectsIsolatedDotSegmentAndPathTraversal() = runTest {
        val inspector = IsoInspector()
        assertNull(inspector.sanitizeIsoName("."))
        assertNull(inspector.sanitizeIsoName(".."))
        assertThrows(SecurityException::class.java) { inspector.sanitizeIsoName("/.") }
        assertThrows(SecurityException::class.java) { inspector.sanitizeIsoName("./") }
        assertThrows(SecurityException::class.java) { inspector.sanitizeIsoName("\\.") }
        assertThrows(SecurityException::class.java) { inspector.sanitizeIsoName("/..") }
        assertThrows(SecurityException::class.java) { inspector.sanitizeIsoName("SUB/ARQ.BIN") }
        assertThrows(IllegalArgumentException::class.java) { IsoTreeBuilder.normalizeIsoPath("/.") }

        // Verifica também contra uma imagem ISO adulterada cujo registro Joliet contém "/."
        val work = createTempDirectory("iso_forged_dot").toFile()
        try {
            val forgedIso = File(work, "forged.iso")
            kit.buildFileTree(
                inputs = listOf(IsoTreeInput.FromBytes("AA.BIN", byteArrayOf(1, 2, 3, 4))),
                outputFile = forgedIso,
            )
            val isoBytes = forgedIso.readBytes()
            val needle = "AA.BIN".toByteArray(Charsets.UTF_16BE)
            val replacement = "/.    ".toByteArray(Charsets.UTF_16BE) // "/." se fosse 4B; aqui ajustamos idLen para 4 ("/.")
            var idx = -1
            outer@ for (i in 0..(isoBytes.size - needle.size)) {
                for (j in needle.indices) {
                    if (isoBytes[i + j] != needle[j]) continue@outer
                }
                idx = i
                break
            }
            assertTrue(idx > 33)
            val slashDotUtf16 = "/.".toByteArray(Charsets.UTF_16BE) // 4 bytes
            isoBytes[idx - 1] = slashDotUtf16.size.toByte()
            System.arraycopy(replacement, 0, isoBytes, idx, replacement.size)
            System.arraycopy(slashDotUtf16, 0, isoBytes, idx, slashDotUtf16.size)
            forgedIso.writeBytes(isoBytes)

            assertThrows(SecurityException::class.java) {
                inspector.inspect(forgedIso)
            }
        } finally {
            work.deleteRecursively()
        }
    }
}
