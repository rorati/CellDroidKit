package dev.celldroid.core

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.io.readBounded
import dev.celldroid.core.license.ExdataPkgPlanner
import dev.celldroid.core.license.LicenseMatchStatus
import dev.celldroid.core.license.LicenseMatcher
import dev.celldroid.core.license.RapTools
import dev.celldroid.core.license.RifInspector
import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.core.trophy.TrophyTrpTools
import dev.celldroid.core.updates.TitleUpdateChecker
import dev.celldroid.core.updates.TitleUpdateLookupResult
import dev.celldroid.core.xml.SafeXmlParser
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LicenseAndUpdateTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildSyntheticRif(contentId: String, accountId: Long = 0x0102030405060708L): ByteArray {
        val out = ByteArray(RifInspector.STANDARD_RIF_SIZE)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00, 1)
        bb.putInt(0x04, 2)
        bb.putLong(0x08, accountId)
        val cidBytes = contentId.toByteArray(Charsets.US_ASCII)
        System.arraycopy(cidBytes, 0, out, 0x10, minOf(48, cidBytes.size))
        for (i in 0x40 until 0x60) out[i] = (i and 0xFF).toByte()
        bb.putLong(0x60, 1_700_000_000L)
        for (i in 0x70 until RifInspector.STANDARD_RIF_SIZE) out[i] = 0x5A
        return out
    }

    @Test
    fun rapRoundtripAndHexParsingWork() {
        val cid = "UP0001-NPUB30001_00-DEMO000000000001"
        val key = RapTools.parseHexKey("00112233-4455-6677 8899AABB:CCDDEEFF")
        val rap = RapTools.parseRap(cid, key)
        val dir = tmp.newFolder("exdata")
        val written = RapTools.writeRap(rap, dir)
        assertEquals("$cid.rap", written.name)
        val mixed = File(dir, "$cid.Rap")
        assertTrue(written.renameTo(mixed))
        val parsed = RapTools.parseRapFile(mixed)
        assertArrayEquals(key, parsed.keyBytes)
        assertEquals("NPUB30001", parsed.titleId)

        val badFile = File(dir, "broken.rap").apply { writeBytes(ByteArray(4)) }
        val scan = RapTools.scanRapDirectory(dir)
        assertEquals(1, scan.raps.size)
        assertEquals(1, scan.invalidFiles.size)
        assertEquals(badFile, scan.invalidFiles.single().file)
    }

    @Test
    fun rifInspectAndLicenseMatchingAndExdataPlanWork() {
        val engine = JvmPkgCryptoEngine()
        val packer = PkgPacker(engine)

        val cidPaid = "UP0001-NPUB30111_00-PAIDGAME00000001"
        val cidMissing = "UP0001-NPUB30222_00-MISSINGLIC000001"
        val cidOrphan = "UP0001-NPUB30999_00-ORPHANRAP0000001"

        val pkgPaid = File(tmp.root, "paid.pkg")
        packer.packEntries(
            listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(SfoTemplateFactory.homebrewApp("Jogo Pago", "NPUB30111"))),
                PkgVirtualEntry.FromBytes("USRDIR/EBOOT.BIN", ByteArray(128)),
            ),
            pkgPaid,
            PackOptions(contentId = cidPaid, drmType = 1, finalized = false),
        )

        val pkgMissing = File(tmp.root, "missing.pkg")
        packer.packEntries(
            listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(SfoTemplateFactory.homebrewApp("Jogo Sem Licenca", "NPUB30222"))),
                PkgVirtualEntry.FromBytes("USRDIR/EBOOT.BIN", ByteArray(128)),
            ),
            pkgMissing,
            PackOptions(contentId = cidMissing, drmType = 1, finalized = false),
        )

        val licDir = tmp.newFolder("licenses")
        val rapPaid = RapTools.writeRap(RapTools.parseRap(cidPaid, ByteArray(16) { 0x11 }), licDir)
        RapTools.writeRap(RapTools.parseRap(cidOrphan, ByteArray(16) { 0x22 }), licDir)
        val rifPaid = File(licDir, "$cidPaid.rif").apply { writeBytes(buildSyntheticRif(cidPaid)) }

        val rifInfo = RifInspector.inspectFile(rifPaid)
        assertEquals(cidPaid, rifInfo.contentId)
        assertEquals("NPUB30111", rifInfo.titleId)
        assertTrue(rifInfo.hasEncryptedPayload)
        assertTrue(rifInfo.hasSignature)

        val broken = tmp.newFile("broken.pkg")
        val report = LicenseMatcher.pairPackagesAndLicenses(listOf(pkgPaid, broken, pkgMissing), licDir)
        assertEquals(broken, report.invalidPkgFiles.single().file)
        assertEquals(1, report.matchedCount)
        assertEquals(1, report.missingLicenseCount)
        assertEquals(1, report.unmatchedRaps.size)
        assertEquals(LicenseMatchStatus.MATCHED_BY_CONTENT_ID, report.pairs[0].status)
        assertEquals(rapPaid, report.pairs[0].rapFile)
        assertEquals(rifPaid, report.pairs[0].rifFile)
        assertEquals(LicenseMatchStatus.MISSING_LICENSE, report.pairs[1].status)

        val plan = ExdataPkgPlanner.buildExdataEntries(
            rapFiles = listOf(rapPaid),
            rifFiles = listOf(rifPaid),
            userId = "1",
        )
        assertEquals("00000001", plan.userId)
        assertEquals(FolderProfile.CUSTOM_PATH, plan.suggestedOptions.profile)
        val licPkg = File(tmp.root, "exdata_install.pkg")
        packer.packEntries(plan.entries, licPkg, plan.suggestedOptions)
        val unpacked = tmp.newFolder("exdata_out")
        PkgUnpacker(engine).unpack(licPkg, unpacked, writeManifest = false)
        assertTrue(File(unpacked, "dev_hdd0/home/00000001/exdata/$cidPaid.rap").isFile)
        assertTrue(File(unpacked, "dev_hdd0/home/00000001/exdata/$cidPaid.rif").isFile)
    }

    @Test
    fun sharedXmlLimitsAndLocalizedNetworkErrors() {
        for (xml in listOf("", "  ", "<!dOcTyPe x><x/>", "<!EnTiTy a 'b'><x/>")) {
            assertThrows(IllegalArgumentException::class.java) { SafeXmlParser.parse(xml) }
            assertThrows(IllegalArgumentException::class.java) { SafeXmlParser.parse(xml.toByteArray()) }
            assertThrows(IllegalArgumentException::class.java) { TrophyTrpTools.parseConfigSfm(xml) }
        }
        assertThrows(IllegalArgumentException::class.java) { SafeXmlParser.parse("<é/>", 4) }
        assertEquals("x", SafeXmlParser.parse("<x/>".toByteArray(), 4).documentElement.tagName)
        val limited = ByteArray(1024 * 1024 + 100).inputStream()
        assertThrows(IllegalArgumentException::class.java) { limited.readBounded(1024 * 1024) }
        assertEquals(99, limited.available())
        val id = "BLUS30481"
        assertTrue(TitleUpdateChecker.checkUpdates(id) { 200 to " ".repeat(1024 * 1024 + 1) } is TitleUpdateLookupResult.Failure)
        val host = java.net.URI(TitleUpdateChecker.buildUpdateXmlUrl(id)).host
        for (e in listOf(java.net.UnknownHostException(host), javax.net.ssl.SSLHandshakeException(host),
            java.net.SocketTimeoutException(host), java.io.IOException(host))) {
            val failure = TitleUpdateChecker.checkUpdates(id) { throw e } as TitleUpdateLookupResult.Failure
            assertFalse(failure.message.contains(host))
        }
    }

    @Test
    fun titleUpdateXmlParsingXxeRejectionAndBodySha1VerificationWork() {
        val titleId = TitleUpdateChecker.normalizeTitleId("UP0001-BLUS30481_00-0000000000000000")
        assertEquals("BLUS30481", titleId)
        assertTrue(TitleUpdateChecker.buildUpdateXmlUrl(titleId).endsWith("/BLUS30481/BLUS30481-ver.xml"))

        val payload = ByteArray(1024) { (it * 7).toByte() }
        val trailer = ByteArray(32) { 0x5C }
        val pkgFile = File(tmp.root, "update.pkg").apply { writeBytes(payload + trailer) }
        val engine = JvmPkgCryptoEngine()
        val expectedBodySha1 = engine.newStreamingSha1().apply { update(payload) }.doFinal()
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        val sampleXml = """
            <titlepatch status="alive" titleid="BLUS30481">
              <tag name="BLUS30481_T1" popup="true">
                <package version="01.02" size="${pkgFile.length()}" sha1sum="$expectedBodySha1" url="https://example.invalid/up.pkg" ps3_system_ver="03.5500">
                  <paramsfo><TITLE>Jogo de Teste</TITLE></paramsfo>
                </package>
              </tag>
            </titlepatch>
        """.trimIndent()

        val result = TitleUpdateChecker.checkUpdates(titleId) { 200 to sampleXml }
        assertTrue(result is TitleUpdateLookupResult.Available)
        val manifest = (result as TitleUpdateLookupResult.Available).manifest
        assertEquals("Jogo de Teste", manifest.displayTitle)
        assertEquals("01.02", manifest.latestPackage?.version)

        val verifyOk = TitleUpdateChecker.verifyDownloadedUpdatePkg(pkgFile, manifest.latestPackage!!)
        assertTrue(verifyOk.valid)
        assertEquals(expectedBodySha1, verifyOk.actualBodySha1)

        // Alterar 1 byte nos 32 bytes finais nao deve quebrar o sha1sum do ver.xml, mas alterar o corpo deve falhar
        val mutatedBody = File(tmp.root, "bad_update.pkg").apply {
            val bad = payload.clone().also { it[10] = (it[10].toInt() xor 0xFF).toByte() }
            writeBytes(bad + trailer)
        }
        assertFalse(TitleUpdateChecker.verifyDownloadedUpdatePkg(mutatedBody, manifest.latestPackage!!).valid)

        val xxeXml = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><titlepatch titleid="BLUS30481"><tag><package version="1" size="1" sha1sum="abc" url="x"/></tag></titlepatch>"""
        val xxeRes = TitleUpdateChecker.checkUpdates("BLUS30481") { 200 to xxeXml }
        assertTrue(xxeRes is TitleUpdateLookupResult.Failure)

        val notFound = TitleUpdateChecker.checkUpdates("BLUS30481") { 404 to "" }
        assertTrue(notFound is TitleUpdateLookupResult.UpToDateOrNotFound)
        assertEquals(404, (notFound as TitleUpdateLookupResult.UpToDateOrNotFound).httpCode)
        assertEquals("UP0001-BLUS30481_00-0000000000000000", ContentIdGenerator.generate("BLUS30481"))
    }
}
