package dev.celldroid.isokit

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class IrdAndBinCueTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val isoKit = IsoKit(IsoKitConfig(JvmPkgCryptoEngine(), cryptoThreads = 2), Dispatchers.IO)

    private fun md5(bytes: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(bytes)

    @Test
    fun isoTreeBuilderAndIrdVerifyHeaderFooterRegionsAndFiles() = runBlocking {
        val sfoBytes = SfoWriter.write(SfoTemplateFactory.homebrewApp("Disco Arvore", "BLUS30999"))
        val ebootFile = File(tmp.root, "EBOOT.BIN").apply { writeBytes(ByteArray(4096) { (it * 3).toByte() }) }
        val extraBytes = "EXTRA_ASSETS_PAYLOAD".toByteArray()

        val isoFile = File(tmp.root, "tree_game.iso")
        val buildRes = isoKit.buildFileTree(
            inputs = listOf(
                IsoTreeInput.FromBytes("PS3_GAME/PARAM.SFO", sfoBytes),
                IsoTreeInput.FromFile("PS3_GAME/USRDIR/EBOOT.BIN", ebootFile),
                IsoTreeInput.FromBytes("PS3_GAME/USRDIR/extra.dat", extraBytes),
            ),
            outputFile = isoFile,
            volumeId = "TREE_TEST",
        )
        assertTrue(isoFile.isFile)
        assertEquals(3, buildRes.fileCount)

        val insp = isoKit.inspect(isoFile)
        assertEquals("BLUS30999", insp.sfo?.titleId)

        val ebootEntry = insp.entries.first { !it.isDirectory && it.path.endsWith("EBOOT.BIN") }
        val extraEntry = insp.entries.first { !it.isDirectory && it.path.endsWith("extra.dat") }

        val fullIsoBytes = isoFile.readBytes()
        val firstFileLba = insp.entries.filter { !it.isDirectory }.minOf { it.startLba }.toInt()
        val headerSectors = fullIsoBytes.copyOfRange(0, firstFileLba * ISO_SECTOR_SIZE)
        val footerSectors = fullIsoBytes.copyOfRange(fullIsoBytes.size - 2 * ISO_SECTOR_SIZE, fullIsoBytes.size)
        val regionHash = md5(fullIsoBytes)

        val baseDescriptor = IrdDescriptor(
            version = 9,
            gameId = "BLUS30999",
            gameName = "Disco Arvore",
            updateVersion = "03.5",
            gameVersion = "01.00",
            appVersion = "01.00",
            uniqueId = 0x10203040,
            headerBytes = headerSectors,
            footerBytes = footerSectors,
            regionMd5s = listOf(regionHash),
            fileHashes = listOf(
                IrdFileHashEntry(ebootEntry.extents.first().startLba, md5(ebootFile.readBytes())),
                IrdFileHashEntry(extraEntry.extents.first().startLba, md5(extraBytes)),
            ),
            crcValid = true,
        )

        val irdFile = File(tmp.root, "BLUS30999.ird").apply {
            writeBytes(IrdFormat.encode(baseDescriptor))
        }

        val okReport = isoKit.verifyWithIrd(isoFile, irdFile)
        assertTrue(okReport.irdCrcValid)
        assertTrue(okReport.titleIdMatches)
        assertEquals(true, okReport.headerMatches)
        assertEquals(true, okReport.footerMatches)
        assertEquals(true, okReport.regionsMatch)
        assertEquals(1, okReport.matchedRegions)
        assertEquals(2, okReport.matchedFiles)
        assertTrue(okReport.isValid)

        // Corromper header a partir do setor 16 (ex.: setor 20 nas tabelas/diretórios) deve reprovar headerMatches
        val badHeaderBytes = headerSectors.copyOf().also {
            val targetIdx = 20 * ISO_SECTOR_SIZE
            it[targetIdx] = (it[targetIdx].toInt() xor 0xFF).toByte()
        }
        val badHeaderReport = FileByteSource(isoFile).use { src ->
            IrdVerifier().verify(src, baseDescriptor.copy(headerBytes = badHeaderBytes))
        }
        assertEquals(false, badHeaderReport.headerMatches)
        assertFalse(badHeaderReport.isValid)

        // Corromper footerBytes deve reprovar footerMatches
        val badFooterBytes = footerSectors.copyOf().also { it[it.lastIndex] = 0x7F }
        val badFooterReport = FileByteSource(isoFile).use { src ->
            IrdVerifier().verify(src, baseDescriptor.copy(footerBytes = badFooterBytes))
        }
        assertEquals(false, badFooterReport.footerMatches)
        assertFalse(badFooterReport.isValid)

        // Corromper regionMd5s deve reprovar regionsMatch
        val badRegionReport = FileByteSource(isoFile).use { src ->
            IrdVerifier().verify(src, baseDescriptor.copy(regionMd5s = listOf(ByteArray(16) { 0x5C })))
        }
        assertEquals(false, badRegionReport.regionsMatch)
        assertEquals(1, badRegionReport.mismatchedRegions)
        assertFalse(badRegionReport.isValid)

        // Corromper 1 byte de extra.dat na ISO deve reprovar tanto o arquivo quanto regionMd5s
        val corruptIso = File(tmp.root, "corrupt_game.iso").apply { writeBytes(fullIsoBytes) }
        val corruptOffset = (extraEntry.extents.first().startLba * ISO_SECTOR_SIZE).toInt()
        val bytes = corruptIso.readBytes()
        bytes[corruptOffset] = (bytes[corruptOffset].toInt() xor 0xFF).toByte()
        corruptIso.writeBytes(bytes)

        val badFileReport = isoKit.verifyWithIrd(corruptIso, irdFile)
        assertFalse(badFileReport.isValid)
        assertEquals(1, badFileReport.matchedFiles)
        assertEquals(1, badFileReport.mismatchedFiles)
        assertEquals(false, badFileReport.regionsMatch)
    }

    @Test
    fun irdMultipleZeroByteFilesDoNotCollideInFormatOrVerifier() = runBlocking {
        val sfoBytes = SfoWriter.write(SfoTemplateFactory.homebrewApp("Zero Byte Test", "BLUS30111"))
        val payload = "CONTEUDO_REAL".toByteArray(Charsets.UTF_8)
        val isoFile = File(tmp.root, "zero_files.iso")

        isoKit.buildFileTree(
            inputs = listOf(
                IsoTreeInput.FromBytes("PS3_GAME/PARAM.SFO", sfoBytes),
                IsoTreeInput.FromBytes("PS3_GAME/USRDIR/00_empty_a.txt", ByteArray(0)),
                IsoTreeInput.FromBytes("PS3_GAME/USRDIR/01_empty_b.txt", ByteArray(0)),
                IsoTreeInput.FromBytes("PS3_GAME/USRDIR/02_empty_c.txt", ByteArray(0)),
                IsoTreeInput.FromBytes("PS3_GAME/USRDIR/03_payload.bin", payload),
            ),
            outputFile = isoFile,
        )

        val emptyMd5 = md5(ByteArray(0))
        // Garante que múltiplos arquivos 0-byte no setor 0 nunca colidem na serialização/parse
        val sector0Entries = listOf(
            IrdFileHashEntry(0L, emptyMd5),
            IrdFileHashEntry(0L, emptyMd5),
            IrdFileHashEntry(0L, emptyMd5),
        )
        val roundTripped = IrdFormat.parse(
            IrdFormat.encode(
                IrdDescriptor(
                    version = 9,
                    gameId = "BLUS30111",
                    gameName = "Zero Byte Test",
                    updateVersion = "01.0",
                    gameVersion = "01.00",
                    appVersion = "01.00",
                    uniqueId = 42,
                    headerBytes = ByteArray(0),
                    footerBytes = ByteArray(0),
                    regionMd5s = emptyList(),
                    fileHashes = sector0Entries,
                ),
            ),
        )
        assertEquals(3, roundTripped.fileHashes.size)
        assertEquals(sector0Entries, roundTripped.fileHashes)

        // Verifica também na ISO real onde os 3 arquivos 0-byte compartilham o mesmo startLba do próximo arquivo
        val insp = isoKit.inspect(isoFile)
        val usrEntries = insp.entries.filter { !it.isDirectory && it.path.startsWith("PS3_GAME/USRDIR/") }
        assertEquals(4, usrEntries.size)
        val sharedSector = usrEntries.first().startLba
        assertTrue(usrEntries.all { it.startLba == sharedSector })

        val irdForIso = IrdDescriptor(
            version = 9,
            gameId = "BLUS30111",
            gameName = "Zero Byte Test",
            updateVersion = "01.0",
            gameVersion = "01.00",
            appVersion = "01.00",
            uniqueId = 77,
            headerBytes = ByteArray(0),
            footerBytes = ByteArray(0),
            regionMd5s = listOf(md5(isoFile.readBytes())),
            fileHashes = listOf(
                IrdFileHashEntry(sharedSector, emptyMd5),
                IrdFileHashEntry(sharedSector, emptyMd5),
                IrdFileHashEntry(sharedSector, emptyMd5),
                IrdFileHashEntry(sharedSector, md5(payload)),
            ),
        )
        val report = FileByteSource(isoFile).use { src -> IrdVerifier().verify(src, irdForIso) }
        assertTrue(report.isValid)
        assertEquals(4, report.matchedFiles)
        assertEquals(4, report.results.mapNotNull { it.isoPath }.distinct().size)
    }

    @Test
    fun irdEncodeAndParseRoundTripVersions6To9AndBoundsChecks() {
        val data1 = ByteArray(16) { (0xA0 + it).toByte() }
        val data2 = ByteArray(16) { (0xB0 + it).toByte() }
        val pic = ByteArray(115) { (it * 7 + 3).toByte() }
        val hdr = ByteArray(ISO_SECTOR_SIZE) { (it and 0x7F).toByte() }
        val ftr = ByteArray(ISO_SECTOR_SIZE) { ((it * 5) and 0xFF).toByte() }
        val reg = listOf(ByteArray(16) { (0x10 + it).toByte() }, ByteArray(16) { (0x20 + it).toByte() })
        val files = listOf(
            IrdFileHashEntry(0L, md5(ByteArray(0))),
            IrdFileHashEntry(0L, md5(ByteArray(0))),
            IrdFileHashEntry(32L, md5("FILE_32".toByteArray())),
        )

        val rawSizes = HashMap<Int, Int>()
        for (ver in 6..9) {
            val expectedUid = if (ver == 6) null else 0x55667788
            val original = IrdDescriptor(
                version = ver,
                gameId = "BLES01234",
                gameName = "Teste Versao $ver",
                updateVersion = "04.8",
                gameVersion = "01.02",
                appVersion = "01.00",
                uniqueId = expectedUid,
                headerBytes = hdr,
                footerBytes = ftr,
                regionMd5s = reg,
                fileHashes = files,
                data1 = data1,
                data2 = data2,
                pic = pic,
                extraConfig = 0x1234,
                attachments = 0x0002,
                crcValid = true,
            )
            val rawEncoded = IrdFormat.encode(original, gzipOutput = false)
            val gzEncoded = IrdFormat.encode(original, gzipOutput = true)
            rawSizes[ver] = rawEncoded.size

            val parsedRaw = IrdFormat.parse(rawEncoded)
            val parsedGz = IrdFormat.parse(gzEncoded)
            assertTrue("CRC inválido na v$ver", parsedRaw.crcValid)
            assertEquals(original, parsedRaw)
            assertEquals(original, parsedGz)
            assertArrayEquals(data1, parsedRaw.data1)
            assertArrayEquals(data2, parsedRaw.data2)
            assertArrayEquals(pic, parsedRaw.pic)
            assertEquals(expectedUid, parsedRaw.uniqueId)
        }

        // v7, v8 e v9 adicionam exatamente 4 bytes de UID em relação à v6 (sem duplicar UID na v7)
        val baseNameDiff = 0 // "Teste Versao X" tem o mesmo tamanho em UTF-8 para 6..9
        assertEquals(rawSizes.getValue(6) + 4 + baseNameDiff, rawSizes.getValue(7))
        assertEquals(rawSizes.getValue(7), rawSizes.getValue(8))
        assertEquals(rawSizes.getValue(8), rawSizes.getValue(9))

        // Bounds estritos: truncamentos e contagens gigantes maliciosas nunca causam underflow nem OOM
        val sampleV9 = IrdFormat.encode(
            IrdDescriptor(
                version = 9,
                gameId = "BLES00001",
                gameName = "Bounds",
                updateVersion = "01.0",
                gameVersion = "01.00",
                appVersion = "01.00",
                uniqueId = 1,
                headerBytes = ByteArray(0),
                footerBytes = ByteArray(0),
                regionMd5s = listOf(ByteArray(16)),
                fileHashes = listOf(IrdFileHashEntry(20L, ByteArray(16))),
            ),
            gzipOutput = false,
        )
        for (cut in listOf(3, 10, 40, 45, sampleV9.size - 10, sampleV9.size - 5)) {
            assertThrows(IllegalArgumentException::class.java) {
                IrdFormat.parse(sampleV9.copyOf(cut))
            }
        }

        // Simula fileCount enorme (400_000) em um buffer pequeno para validar proteção anti-OOM
        val forgedOom = sampleV9.copyOf()
        // headerLen=0 (4B), footerLen=0 (4B), regionCount=1 + 16B => fileCount fica logo após regionMd5s
        val bb = ByteBuffer.wrap(forgedOom).order(ByteOrder.LITTLE_ENDIAN)
        val nameLen = forgedOom[14].toInt() and 0xFF
        val fileCountOffset = 15 + nameLen + 14 + 4 + 4 + 1 + 16
        bb.putInt(fileCountOffset, 400_000)
        assertThrows(IllegalArgumentException::class.java) {
            IrdFormat.parse(forgedOom)
        }
    }

    @Test
    fun irdVerifierReturnsFalseWhenIsoTitleIdIsNull() = runBlocking {
        val payload = "RAW_DATA_ONLY".toByteArray(Charsets.UTF_8)
        val noSfoIso = File(tmp.root, "no_sfo.iso")
        isoKit.buildFileTree(
            inputs = listOf(IsoTreeInput.FromBytes("DATA/FILE.BIN", payload)),
            outputFile = noSfoIso,
            volumeId = "NO_SFO_VOL",
        )

        val inspNoSfo = isoKit.inspect(noSfoIso)
        assertNull(inspNoSfo.sfo)
        val dataEntry = inspNoSfo.entries.first { !it.isDirectory }
        val ird = IrdDescriptor(
            version = 9,
            gameId = "BLUS99999",
            gameName = "Sem SFO",
            updateVersion = "01.0",
            gameVersion = "01.00",
            appVersion = "01.00",
            uniqueId = 1,
            headerBytes = ByteArray(0),
            footerBytes = ByteArray(0),
            regionMd5s = listOf(md5(noSfoIso.readBytes())),
            fileHashes = listOf(IrdFileHashEntry(dataEntry.startLba, md5(payload))),
        )

        val reportNoSfo = FileByteSource(noSfoIso).use { src -> IrdVerifier().verify(src, ird) }
        assertNull(reportNoSfo.isoTitleId)
        assertFalse(reportNoSfo.titleIdMatches)
        assertFalse(reportNoSfo.isValid)

        // Mesmo com PARAM.SFO presente, se TITLE_ID estiver ausente (isoTitleId == null), titleIdMatches deve ser false
        val sfoWithoutTitleId = SfoWriter.write(
            SfoDocument(listOf(SfoEntry.string("TITLE", "Sem ID"), SfoEntry.string("CATEGORY", "DG"))),
        )
        val noTitleIdIso = File(tmp.root, "no_title_id.iso")
        isoKit.buildFileTree(
            inputs = listOf(
                IsoTreeInput.FromBytes("PS3_GAME/PARAM.SFO", sfoWithoutTitleId),
                IsoTreeInput.FromBytes("DATA/FILE.BIN", payload),
            ),
            outputFile = noTitleIdIso,
        )
        val inspNoId = isoKit.inspect(noTitleIdIso)
        val fileLba = inspNoId.entries.first { it.path == "DATA/FILE.BIN" }.startLba
        val reportNoId = FileByteSource(noTitleIdIso).use { src ->
            IrdVerifier().verify(
                src,
                ird.copy(
                    regionMd5s = listOf(md5(noTitleIdIso.readBytes())),
                    fileHashes = listOf(IrdFileHashEntry(fileLba, md5(payload))),
                ),
            )
        }
        assertNull(reportNoId.isoTitleId)
        assertFalse(reportNoId.titleIdMatches)
        assertFalse(reportNoId.isValid)
    }

    @Test
    fun binCueMode1AndMode2ConversionStripRawHeadersProperly() = runBlocking {
        val sector0 = ByteArray(ISO_SECTOR_SIZE) { 0x11 }
        val sector1 = ByteArray(ISO_SECTOR_SIZE) { 0x22 }
        val sector2 = ByteArray(ISO_SECTOR_SIZE) { 0x33 }
        val expectedIso = sector0 + sector1 + sector2

        // MODE2/2352: 24 bytes de sync/sub-header antes dos 2048 bytes de dados + 280 bytes EDC/ECC
        val binFile = File(tmp.root, "track.bin")
        val raw = ByteArray(3 * 2352)
        listOf(sector0, sector1, sector2).forEachIndexed { idx, userData ->
            val base = idx * 2352
            raw[base] = 0x00
            for (k in 1..10) raw[base + k] = 0xFF.toByte()
            raw[base + 11] = 0x00
            System.arraycopy(userData, 0, raw, base + 24, ISO_SECTOR_SIZE)
        }
        binFile.writeBytes(raw)

        val cueFile = File(tmp.root, "game.cue").apply {
            writeText(
                """
                FILE "track.bin" BINARY
                  TRACK 01 MODE2/2352
                    INDEX 01 00:00:00
                """.trimIndent(),
            )
        }

        val sheet = isoKit.parseCue(cueFile)
        assertEquals(CueTrackMode.MODE2_2352, sheet.primaryDataFileAndTrack?.second?.mode)

        val outIso = File(tmp.root, "converted.iso")
        val conv = isoKit.convertBinCueToIso(cueFile, outIso)
        assertEquals(3L, conv.sectorsConverted)
        assertEquals(expectedIso.size.toLong(), conv.totalIsoBytes)
        assertTrue(conv.warnings.isEmpty())
        assertArrayEquals(expectedIso, outIso.readBytes())
    }

    @Test
    fun binCueSupportsUtf8BomIndex00Mode2_2336Mode2_2048XaForm2WarningAndDelayedSink() = runBlocking {
        val secA = ByteArray(ISO_SECTOR_SIZE) { 0x41 }
        val secB = ByteArray(ISO_SECTOR_SIZE) { 0x42 }
        val secC = ByteArray(ISO_SECTOR_SIZE) { 0x43 }
        val expectedIso = secA + secB + secC

        // MODE2/2336: 8 bytes de subheader XA + 2048 bytes user data + 280 bytes EDC/ECC
        // Inclui 3 setores de dados (sendo o 2º marcado como XA Form 2: submode bit 0x20) +
        // 2 setores de pregap (INDEX 00 = 00:00:03) + 2 setores de áudio (INDEX 01 = 00:00:05)
        val totalRawSectors = 7
        val raw2336 = ByteArray(totalRawSectors * 2336) { 0x7E }
        listOf(secA, secB, secC).forEachIndexed { idx, data ->
            val base = idx * 2336
            val submode = if (idx == 1) 0x20.toByte() else 0x08.toByte()
            raw2336[base + 2] = submode
            raw2336[base + 6] = submode
            System.arraycopy(data, 0, raw2336, base + 8, ISO_SECTOR_SIZE)
        }
        val bin2336 = File(tmp.root, "mixed_2336.bin").apply { writeBytes(raw2336) }
        assertTrue(bin2336.isFile)

        val cueWithBom = File(tmp.root, "bom_index00.cue").apply {
            writeText(
                "\uFEFF" + """
                FILE "mixed_2336.bin" BINARY
                  TRACK 01 MODE2/2336
                    INDEX 01 00:00:00
                  TRACK 02 AUDIO
                    INDEX 00 00:00:03
                    INDEX 01 00:00:05
                """.trimIndent(),
                Charsets.UTF_8,
            )
        }

        val parsedCue = isoKit.parseCue(cueWithBom)
        assertEquals(1, parsedCue.files.size)
        val tracks = parsedCue.files.first().tracks
        assertEquals(2, tracks.size)
        assertEquals(CueTrackMode.MODE2_2336, tracks[0].mode)
        assertEquals(3L, tracks[1].index00SectorOffset)
        assertEquals(5L, tracks[1].index01SectorOffset)

        val out2336 = File(tmp.root, "out_2336.iso")
        val res2336 = isoKit.convertBinCueToIso(cueWithBom, out2336)
        assertEquals(3L, res2336.sectorsConverted)
        assertEquals(1, res2336.skippedAudioTracks)
        assertEquals(1L, res2336.xaForm2Sectors)
        assertTrue(res2336.warnings.any { "XA Form 2" in it })
        assertArrayEquals(expectedIso, out2336.readBytes())

        // MODE2/2048 direto
        val bin2048 = File(tmp.root, "mode2_2048.bin").apply { writeBytes(expectedIso) }
        assertTrue(bin2048.isFile)
        val cue2048 = File(tmp.root, "mode2_2048.cue").apply {
            writeText("FILE \"mode2_2048.bin\" BINARY\n  TRACK 01 MODE2/2048\n    INDEX 01 00:00:00\n")
        }
        val out2048 = File(tmp.root, "out_2048.iso")
        val res2048 = isoKit.convertBinCueToIso(cue2048, out2048)
        assertEquals(CueTrackMode.MODE2_2048, res2048.sourceMode)
        assertEquals(3L, res2048.sectorsConverted)
        assertArrayEquals(expectedIso, out2048.readBytes())

        // Criação atrasada via sinkFactory: validação falha ANTES de abrir/truncar o destino
        val brokenCue = File(tmp.root, "broken.cue").apply {
            writeText("FILE \"missing_data.bin\" BINARY\n  TRACK 01 MODE1/2352\n    INDEX 01 00:00:00\n")
        }
        val untouchedOut = File(tmp.root, "should_not_exist.iso")
        var factoryCalled = false
        assertThrows(IOException::class.java) {
            BinCueConverter.convertToSink(
                cueFile = brokenCue,
                sinkFactory = {
                    factoryCalled = true
                    SingleFileOutputSink(untouchedOut)
                },
            )
        }
        assertFalse(factoryCalled)
        assertFalse(untouchedOut.exists())
    }
}
