package dev.celldroid.downloads

import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoWriter
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuthorizedCatalogAndUpdatesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------------
    // Política de Conteúdo Autorizado e Parsers de Catálogos Públicos
    // ------------------------------------------------------------------

    @Test
    fun authorizedPolicyAcceptsHttpsAndLocalLanAndBlocksCredentialsOrLicenses() {
        assertTrue(AuthorizedContentPolicy.isAuthorizedDownloadUrl("https://archive.example.org/homebrew/tool_v1.pkg"))
        assertTrue(AuthorizedContentPolicy.isAuthorizedDownloadUrl("http://192.168.1.50:8080/packages/demo.pkg"))
        assertTrue(AuthorizedContentPolicy.isAuthorizedDownloadUrl("http://127.0.0.1:18080/local.pkg"))
        assertTrue(AuthorizedContentPolicy.isAuthorizedDownloadUrl("http://10.0.0.12/app.pkg"))
        assertTrue(AuthorizedContentPolicy.isAuthorizedDownloadUrl("http://172.16.5.4/app.pkg"))

        // HTTP público bloqueado para links diretos e listas públicas
        assertFalse(AuthorizedContentPolicy.isAuthorizedDownloadUrl("http://public.example.org/app.pkg"))
        // HTTP permitido somente quando marcado como pacote oficial verificável por sha1sum do manifesto
        assertTrue(
            AuthorizedContentPolicy.isAuthorizedDownloadUrl(
                "http://public.example.org/patch_0101.pkg",
                allowVerifiedUpdateHttp = true,
            ),
        )

        // Credenciais embutidas, tokens de sessão e chaves de licença bloqueados
        assertFalse(AuthorizedContentPolicy.isAuthorizedDownloadUrl("https://user:secret@example.org/app.pkg"))
        assertFalse(AuthorizedContentPolicy.isAuthorizedDownloadUrl("https://example.org/app.pkg?token=abc123"))
        assertFalse(AuthorizedContentPolicy.isAuthorizedDownloadUrl("https://example.org/app.pkg?rap=00112233"))
        assertFalse(AuthorizedContentPolicy.isAuthorizedDownloadUrl("https://example.org/app.pkg?zrif=AAAA"))
        assertFalse(AuthorizedContentPolicy.isAuthorizedDownloadUrl("https://example.org/licenses/item.rap"))
        assertFalse(AuthorizedContentPolicy.isAuthorizedDownloadUrl("https://example.org/licenses/item.rif"))
        assertFalse(AuthorizedContentPolicy.isAuthorizedDownloadUrl("https://example.org/dump/act.dat"))
        assertFalse(AuthorizedContentPolicy.isAuthorizedDownloadUrl("ftp://example.org/app.pkg"))
    }

    @Test
    fun jsonCatalogParsesAuthorizedItemsAndSkipsEntriesWithLicenseKeys() {
        val sha256Valid = "a1".repeat(32)
        val json = """
            {
              "name": "Comunidade Aberta",
              "items": [
                {
                  "title": "Gerenciador Homebrew",
                  "title_id": "HBMA00001",
                  "content_id": "UP0001-HBMA00001_00-HOMEBREWMANAGER1",
                  "region": "GLOBAL",
                  "type": "HOMEBREW",
                  "version": "1.4",
                  "size": 4194304,
                  "sha256": "$sha256Valid",
                  "url": "https://downloads.example.org/hb_manager.pkg",
                  "license": "GPL-3.0"
                },
                {
                  "title": "Conteúdo Com Chave Proibida",
                  "title_id": "BLUS30001",
                  "url": "https://downloads.example.org/locked.pkg",
                  "zrif": "KO5ifR1dQ+dLm04D"
                },
                {
                  "title": "Demo Pública Oficial",
                  "title_id": "NPEB90123",
                  "type": "DEMO",
                  "size": "12.5 MiB",
                  "url": "https://downloads.example.org/public_demo.pkg",
                  "rap": "NOT REQUIRED"
                }
              ]
            }
        """.trimIndent()

        val report = AuthorizedCatalogParser.parse(json, "fallback")
        assertEquals("Comunidade Aberta", report.originLabel)
        assertEquals(2, report.items.size)
        assertEquals(1, report.rejectedCount)

        val first = report.items[0]
        assertEquals("Gerenciador Homebrew", first.title)
        assertEquals("HBMA00001", first.titleId)
        assertEquals("UP0001-HBMA00001_00-HOMEBREWMANAGER1", first.contentId)
        assertEquals(CatalogRegion.GLOBAL, first.region)
        assertEquals(CatalogContentType.HOMEBREW, first.type)
        assertEquals("01.04", first.version)
        assertEquals(4_194_304L, first.sizeBytes)
        assertEquals(HashAlgorithm.SHA256, first.verification?.algorithm)
        assertEquals(sha256Valid, first.verification?.hexDigest)

        val second = report.items[1]
        assertEquals("Demo Pública Oficial", second.title)
        assertEquals(CatalogRegion.EUR, second.region)
        assertEquals(CatalogContentType.DEMO, second.type)
        assertTrue(second.sizeBytes > 12_000_000L)
    }

    @Test
    fun tsvCsvAndUrlListsFilterUnauthorizedRowsAndInferMetadata() {
        val sha1Valid = "b2".repeat(20)
        val tsv = listOf(
            "Title ID\tRegion\tName\tPKG direct link\tRAP\tContent ID\tSHA1\tFile Size",
            "NPUB90010\tUS\tDemo Arcade\thttps://cdn.example.org/arcade_demo.pkg\tNONE\tUP0001-NPUB90010_00-ARCADEDEMO000001\t$sha1Valid\t204800",
            "NPUB30099\tUS\tItem Com Licenca\thttps://cdn.example.org/paid.pkg\tF0E1D2C3B4A5968778695A4B3C2D1E0F\tUP0001-NPUB30099_00-LOCKEDITEM000001\t\t102400",
            "NPJB90055\tJP\tTema Livre\thttps://cdn.example.org/free_theme.pkg\tFREE\tJP0001-NPJB90055_00-FREETHEME0000001\t\t81920",
        ).joinToString("\n")

        val tsvReport = AuthorizedCatalogParser.parse(tsv, "lista.tsv")
        assertEquals(2, tsvReport.items.size)
        assertEquals(1, tsvReport.rejectedCount)
        assertEquals(CatalogRegion.USA, tsvReport.items[0].region)
        assertEquals(HashAlgorithm.SHA1, tsvReport.items[0].verification?.algorithm)
        assertEquals(CatalogRegion.JPN, tsvReport.items[1].region)
        assertEquals(CatalogContentType.THEME, tsvReport.items[1].type)

        val csv = """
            title,id,region,type,url,size
            "Utilitário, Diagnóstico",HBTL00009,ALL,APP,https://cdn.example.org/diag_tool.pkg,65536
            "Link HTTP Inseguro",HBTL00010,ALL,APP,http://cdn.example.org/insecure.pkg,65536
        """.trimIndent()
        val csvReport = AuthorizedCatalogParser.parse(csv, "lista.csv")
        assertEquals(1, csvReport.items.size)
        assertEquals(1, csvReport.rejectedCount)
        assertEquals("Utilitário, Diagnóstico", csvReport.items.single().title)
        assertEquals(CatalogContentType.APP, csvReport.items.single().type)

        val urlList = """
            # Lista pública de pacotes
            https://cdn.example.org/UP0001-HBUA10001_00-OPENHOMEBREW0001.pkg | Ferramenta Livre | HBUA10001
            http://192.168.0.15:9000/local_build.pkg | Pacote Rede Local
            https://cdn.example.org/secret.rap
        """.trimIndent()
        val urlsReport = AuthorizedCatalogParser.parse(urlList, "fontes.urls")
        assertEquals(2, urlsReport.items.size)
        assertEquals(1, urlsReport.rejectedCount)
        assertEquals("HBUA10001", urlsReport.items[0].titleId)
    }

    // ------------------------------------------------------------------
    // Leitura em Streaming de PARAM.SFO e Pacotes .PKG (Debug e Finalizado)
    // ------------------------------------------------------------------

    @Test
    fun readsTitleIdVersionAndMetadataFromSfoAndStreamingDebugAndRetailPkgs() {
        val sfoDoc = SfoDocument(
            listOf(
                SfoEntry.string("TITLE", "Aventura Galáctica"),
                SfoEntry.string("TITLE_ID", "BLUS30481"),
                SfoEntry.string("APP_VER", "01.01"),
                SfoEntry.string("VERSION", "01.01"),
                SfoEntry.string("CATEGORY", "DG"),
            ),
        )
        val sfoBytes = SfoWriter.write(sfoDoc)
        val sfoFile = tmp.newFile("sample.sfo").apply { writeBytes(sfoBytes) }

        val fromSfo = LocalPackageMetadataReader.readFromFile(sfoFile)
        assertEquals("BLUS30481", fromSfo.titleId)
        assertEquals("Aventura Galáctica", fromSfo.title)
        assertEquals("01.01", fromSfo.localVersion)
        assertEquals("DG", fromSfo.category)

        // Pacote .pkg modo Debug (revision = 0x0000) com PARAM.SFO cifrado pelo keystream SHA-1
        val debugPkgBytes = buildSyntheticDebugPkgWithSfo(
            contentId = "UP0001-BLES01234_00-GALACTICADVENTUR",
            sfoBytes = SfoWriter.write(
                SfoDocument(
                    listOf(
                        SfoEntry.string("TITLE", "Edição Europeia"),
                        SfoEntry.string("TITLE_ID", "BLES01234"),
                        SfoEntry.string("APP_VER", "01.00"),
                        SfoEntry.string("CATEGORY", "HG"),
                    ),
                ),
            ),
        )
        val fromDebugPkg = LocalPackageMetadataReader.readFromStream(
            ByteArrayInputStream(debugPkgBytes),
            "galactic_eu.pkg",
        )
        assertEquals("BLES01234", fromDebugPkg.titleId)
        assertEquals("UP0001-BLES01234_00-GALACTICADVENTUR", fromDebugPkg.contentId)
        assertEquals("Edição Europeia", fromDebugPkg.title)
        assertEquals("01.00", fromDebugPkg.localVersion)
        assertEquals("HG", fromDebugPkg.category)

        // Pacote .pkg modo Finalizado (revision = 0x8000): extrai Content ID e TLV em O(1) sem chave privada
        val retailPkgBytes = buildSyntheticRetailPkgHeaderOnly(
            contentId = "JP0001-BLJM60555_00-RETAILHEADERONLY",
            tlvVersion = "01.03",
        )
        val fromRetailPkg = LocalPackageMetadataReader.readFromStream(
            ByteArrayInputStream(retailPkgBytes),
            "retail_jp.pkg",
        )
        assertEquals("BLJM60555", fromRetailPkg.titleId)
        assertEquals("JP0001-BLJM60555_00-RETAILHEADERONLY", fromRetailPkg.contentId)
        assertEquals("01.03", fromRetailPkg.localVersion)
    }

    // ------------------------------------------------------------------
    // Consulta de Atualizações via TitleUpdateChecker + GameUpdateService
    // ------------------------------------------------------------------

    @Test
    fun updateServiceDistinguishesAvailableUpToDateUnknownUnavailableInvalidIdAndBadXml() = kotlinx.coroutines.runBlocking {
        val sampleXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <titlepatch status="alive" titleid="BLUS30481">
              <tag name="BLUS30481_T0" popup="true" signoff="true">
                <package version="01.03" size="31457280" sha1sum="${"c3".repeat(20)}" url="http://cdn.example.org/BLUS30481_0103.pkg" drm_type="free">
                  <paramsfo><TITLE>Aventura Galáctica</TITLE></paramsfo>
                </package>
                <package version="01.01" size="10485760" sha1sum="${"a1".repeat(20)}" url="https://cdn.example.org/BLUS30481_0101.pkg" drm_type="free"/>
                <package version="01.02" size="20971520" sha1sum="${"b2".repeat(20)}" url="https://cdn.example.org/BLUS30481_0102.pkg" drm_type="free"/>
              </tag>
            </titlepatch>
        """.trimIndent()

        // 1. Atualização disponível com ordenação crescente e cálculo de pendentes (local = 01.01 -> pendentes 01.02 e 01.03)
        val availableSvc = GameUpdateService { RawUpdateManifestFetch(200, sampleXml) }
        val available = availableSvc.checkTitleUpdates("blus-30481", "01.01")
        assertEquals(UpdateCheckState.AVAILABLE, available.state)
        assertEquals("BLUS30481", available.normalizedTitleId)
        assertEquals("01.03", available.latestVersion)
        assertEquals("Aventura Galáctica", available.detectedTitle)
        assertEquals(listOf("01.01", "01.02", "01.03"), available.packages.map { it.pkg.version })
        assertEquals(listOf("01.02", "01.03"), available.pendingPackages.map { it.pkg.version })
        assertEquals(62_914_560L, available.totalManifestSizeBytes)
        assertEquals(52_428_800L, available.totalPendingSizeBytes)

        // 2. Versão atual (local = 01.03 -> 0 pendentes)
        val upToDate = availableSvc.checkTitleUpdates("UP0001-BLUS30481_00-0000000000000000", "01.03")
        assertEquals(UpdateCheckState.UP_TO_DATE, upToDate.state)
        assertTrue(upToDate.pendingPackages.isEmpty())
        assertEquals(0L, upToDate.totalPendingSizeBytes)

        // 3. Título desconhecido (HTTP 404 e HTTP 200 vazio)
        val unknown404 = GameUpdateService { RawUpdateManifestFetch(404, "") }
            .checkTitleUpdates("BLUS99999", "01.00")
        assertEquals(UpdateCheckState.UNKNOWN_TITLE, unknown404.state)

        val unknownEmpty = GameUpdateService { RawUpdateManifestFetch(200, "   ") }
            .checkTitleUpdates("BLUS99999", "01.00")
        assertEquals(UpdateCheckState.UNKNOWN_TITLE, unknownEmpty.state)

        // 4. Fonte indisponível (erro de rede e HTTP 503)
        val netDown = GameUpdateService { throw IOException("Sem rota") }
            .checkTitleUpdates("BLUS30481", "01.00")
        assertEquals(UpdateCheckState.SOURCE_UNAVAILABLE, netDown.state)

        val http503 = GameUpdateService { RawUpdateManifestFetch(503, "") }
            .checkTitleUpdates("BLUS30481", "01.00")
        assertEquals(UpdateCheckState.SOURCE_UNAVAILABLE, http503.state)

        // 5. XML inválido, HTML inesperado, XXE bloqueado e resposta truncada
        for (badBody in listOf(
            "<titlepatch><tag><package url=\"https://x\"",
            "<html><body>Captive Portal</body></html>",
            "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><titlepatch>&xxe;</titlepatch>",
        )) {
            val invalid = GameUpdateService { RawUpdateManifestFetch(200, badBody) }
                .checkTitleUpdates("BLUS30481", "01.00")
            assertEquals(UpdateCheckState.INVALID_MANIFEST, invalid.state)
        }
        val truncated = GameUpdateService { RawUpdateManifestFetch(200, "", truncated = true) }
            .checkTitleUpdates("BLUS30481", "01.00")
        assertEquals(UpdateCheckState.INVALID_MANIFEST, truncated.state)

        // 6. Identificador inválido
        val invalidId = availableSvc.checkTitleUpdates("INVALID_12", "01.00")
        assertEquals(UpdateCheckState.INVALID_ID, invalidId.state)
        assertNull(LocalPackageMetadataReader.extractTitleIdCandidate("12345"))
        assertNotNull(LocalPackageMetadataReader.extractTitleIdCandidate("BLUS30481"))
    }

    // ------------------------------------------------------------------
    // Construtores auxiliares de pacotes .pkg sintéticos para testes
    // ------------------------------------------------------------------

    companion object {
        fun buildSyntheticDebugPkgWithSfo(contentId: String, sfoBytes: ByteArray): ByteArray {
            val qaDigest = ByteArray(16) { (it + 1).toByte() }
            val nameBytes = "PARAM.SFO\u0000".toByteArray(StandardCharsets.UTF_8)
            val nameAligned = (nameBytes.size + 15) and 15.inv()
            val tableSize = 32
            val nameOffset = tableSize
            val sfoDataOffset = nameOffset + nameAligned
            val dataArea = ByteArray(sfoDataOffset + sfoBytes.size)

            ByteBuffer.wrap(dataArea).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0, nameOffset)
                putInt(4, 9) // "PARAM.SFO"
                putLong(8, sfoDataOffset.toLong())
                putLong(16, sfoBytes.size.toLong())
                putInt(24, 0x80000003.toInt())
                putInt(28, 0)
            }
            System.arraycopy(nameBytes, 0, dataArea, nameOffset, nameBytes.size)
            System.arraycopy(sfoBytes, 0, dataArea, sfoDataOffset, sfoBytes.size)
            LocalPackageMetadataReader.xorDebugKeystreamAtOffset(qaDigest, 0L, dataArea)

            val headerSize = 0xC0
            val footerSize = 0x60
            val totalSize = headerSize + dataArea.size + footerSize
            val pkg = ByteArray(totalSize)
            ByteBuffer.wrap(pkg).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0x00, 0x7F504B47)
                putShort(0x04, 0x0000.toShort()) // Debug
                putShort(0x06, 0x0001.toShort())
                putInt(0x08, headerSize)
                putInt(0x0C, 0)
                putInt(0x10, headerSize)
                putInt(0x14, 1)
                putLong(0x18, totalSize.toLong())
                putLong(0x20, headerSize.toLong())
                putLong(0x28, dataArea.size.toLong())
            }
            val cidRaw = contentId.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(cidRaw, 0, pkg, 0x30, minOf(cidRaw.size, 0x30))
            System.arraycopy(qaDigest, 0, pkg, 0x60, 16)
            System.arraycopy(dataArea, 0, pkg, headerSize, dataArea.size)
            return pkg
        }

        fun buildSyntheticRetailPkgHeaderOnly(contentId: String, tlvVersion: String, payloadBytes: Int = 128): ByteArray {
            val titleId = contentId.substring(7, 16)
            val tidAscii = titleId.toByteArray(StandardCharsets.US_ASCII)
            val verAscii = tlvVersion.toByteArray(StandardCharsets.US_ASCII)
            val metaBuf = ByteBuffer.allocate(8 + tidAscii.size + 8 + verAscii.size).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0x06)
                putInt(tidAscii.size)
                put(tidAscii)
                putInt(0x08)
                putInt(verAscii.size)
                put(verAscii)
            }.array()
            val metaAligned = (metaBuf.size + 15) and 15.inv()
            val headerSize = 0xC0
            val dataOffset = headerSize + metaAligned
            val footerSize = 0x60
            val totalSize = dataOffset + payloadBytes + footerSize
            val pkg = ByteArray(totalSize)
            ByteBuffer.wrap(pkg).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0x00, 0x7F504B47)
                putShort(0x04, 0x8000.toShort()) // Retail
                putShort(0x06, 0x0001.toShort())
                putInt(0x08, headerSize)
                putInt(0x0C, 2)
                putInt(0x10, dataOffset)
                putInt(0x14, 0)
                putLong(0x18, totalSize.toLong())
                putLong(0x20, dataOffset.toLong())
                putLong(0x28, payloadBytes.toLong())
            }
            val cidRaw = contentId.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(cidRaw, 0, pkg, 0x30, minOf(cidRaw.size, 0x30))
            System.arraycopy(metaBuf, 0, pkg, headerSize, metaBuf.size)
            for (i in 0 until payloadBytes) {
                pkg[dataOffset + i] = ((i * 37 + 11) and 0xFF).toByte()
            }
            return pkg
        }
    }
}
