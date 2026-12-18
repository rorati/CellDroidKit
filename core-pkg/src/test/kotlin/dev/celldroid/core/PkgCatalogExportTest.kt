package dev.celldroid.core

import dev.celldroid.core.catalog.CatalogPackageEntry
import dev.celldroid.core.catalog.CatalogTabTarget
import dev.celldroid.core.catalog.HomebrewCategory
import dev.celldroid.core.catalog.PkgCatalogExporter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PkgCatalogExportTest {
    @Test
    fun buildsValidDataJsonAndSourcesJsonWithPercentEncodedUrls() {
        val entries = listOf(
            CatalogPackageEntry(
                id = "app_1",
                fileName = "Meu App v1.pkg",
                title = "Meu App",
                titleId = "HBRW00001",
                contentId = "UP0001-HBRW00001_00-0000000000000001",
                sizeBytes = 123_456L,
                region = PkgCatalogExporter.inferRegion("UP0001-HBRW00001_00-0000000000000001"),
                appVer = "01.00",
                homebrewCategory = HomebrewCategory.UTILITIES,
                sha256 = "A".repeat(64),
                hasCover = true,
            ),
            CatalogPackageEntry(
                id = "app_2",
                fileName = "Outro.pkg",
                title = "Outro",
                titleId = "HBRW00002",
                contentId = "",
                sizeBytes = 2048L,
                region = "ALL",
                appVer = null,
                homebrewCategory = HomebrewCategory.OTHER,
                sha256 = null,
                hasCover = false,
            ),
        )

        val jsonText = PkgCatalogExporter.buildDataJson(entries, "http://192.168.1.10:8088/")
        val root = Json.parseToJsonElement(jsonText).jsonObject
        val data = root["DATA"]!!.jsonObject

        val expectedUrl1 = "http://192.168.1.10:8088/files/app_1/Meu%20App%20v1.pkg"
        val firstObj = data[expectedUrl1]!!.jsonObject
        assertEquals("HBRW00001", firstObj["title_id"]!!.jsonPrimitive.content)
        assertEquals("UP0001-HBRW00001_00-0000000000000001", firstObj["content_id"]!!.jsonPrimitive.content)
        assertEquals("Meu App", firstObj["name"]!!.jsonPrimitive.content)
        assertEquals(123_456L, firstObj["size"]!!.jsonPrimitive.long)
        assertEquals("USA", firstObj["region"]!!.jsonPrimitive.content)
        assertEquals("01.00", firstObj["app_ver"]!!.jsonPrimitive.content)
        assertEquals("Utilities", firstObj["homebrew_category"]!!.jsonPrimitive.content)
        assertEquals("a".repeat(64), firstObj["sha256"]!!.jsonPrimitive.content)
        assertEquals("http://192.168.1.10:8088/covers/app_1.png", firstObj["cover_url"]!!.jsonPrimitive.content)

        val secondObj = data["http://192.168.1.10:8088/files/app_2/Outro.pkg"]!!.jsonObject
        assertFalse("sha256" in secondObj)
        assertFalse("cover_url" in secondObj)
        assertFalse("content_id" in secondObj)

        val sourcesText = PkgCatalogExporter.buildSourcesJson(
            CatalogTabTarget.HOMEBREW,
            "http://192.168.1.10:8088/HOMEBREW.json",
        )
        val sourcesObj = Json.parseToJsonElement(sourcesText).jsonObject
        assertEquals("http://192.168.1.10:8088/HOMEBREW.json", sourcesObj["homebrew"]!!.jsonPrimitive.content)
    }

    @Test
    fun infersRegionsAndCategories() {
        assertEquals("USA", PkgCatalogExporter.inferRegion("UP0001-TEST00001_00-1"))
        assertEquals("EUR", PkgCatalogExporter.inferRegion("EP0001-TEST00001_00-1"))
        assertEquals("JPN", PkgCatalogExporter.inferRegion("JP0001-TEST00001_00-1"))
        assertEquals("ALL", PkgCatalogExporter.inferRegion("CUSTOM"))

        assertEquals(HomebrewCategory.EMULATORS, PkgCatalogExporter.inferHomebrewCategory("Salsa64 N64 Emulator", null))
        assertEquals(HomebrewCategory.MEDIA, PkgCatalogExporter.inferHomebrewCategory("TEE Vanced Media Player", null))
        assertEquals(HomebrewCategory.UTILITIES, PkgCatalogExporter.inferHomebrewCategory("IRISMAN Backup Manager", null))
        assertTrue(PkgCatalogExporter.urlEncodePathSegment("A+B C.pkg") == "A%2BB%20C.pkg")
    }
}
