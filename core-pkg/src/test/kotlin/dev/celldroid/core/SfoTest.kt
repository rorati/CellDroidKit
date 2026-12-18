package dev.celldroid.core

import dev.celldroid.core.sfo.SfoCatalog
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoFormat
import dev.celldroid.core.sfo.SfoFormatException
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class SfoTest {
    private val realSfo = File("/home/rorati/Documentos/Projetos/PS3/webMAN-MOD/_Projects_/updater/pkgfiles/PARAM.SFO")

    @Test
    fun roundTripPreservesValuesSortingAndAlignment() {
        val doc = SfoDocument(
            listOf(
                SfoEntry.string("TITLE_ID", "ABCD12345"),
                SfoEntry.string("TITLE", "Meu App", 128),
                SfoEntry.int32("PARENTAL_LEVEL", 3),
                SfoEntry.string("CATEGORY", "HG"),
                SfoEntry.int32("ATTRIBUTE", 0x85),
                SfoEntry("SPECIAL", SfoFormat.UTF8_SPECIAL, "XYZ".toByteArray(), 7),
            ),
        )
        val bytes = SfoWriter.write(doc)
        assertEquals(0, bytes.size % 4)
        val parsed = SfoParser.parse(bytes)
        assertEquals(listOf("ATTRIBUTE", "CATEGORY", "PARENTAL_LEVEL", "SPECIAL", "TITLE", "TITLE_ID"), parsed.keys)
        assertEquals("Meu App", parsed.title)
        assertEquals("ABCD12345", parsed.titleId)
        assertEquals("HG", parsed.category)
        assertEquals(3, parsed.parentalLevel)
        assertEquals(0x85, parsed.attribute)
        assertEquals("XYZ", parsed["SPECIAL"]!!.stringValue)
        parsed.entries.forEach {
            assertTrue("maxLen >= len em ${it.key}", it.maxLength >= it.length)
            assertEquals("maxLen alinhado em ${it.key}", 0, it.maxLength % 4)
        }
        assertEquals(128, parsed["TITLE"]!!.maxLength)
        assertArrayEquals(bytes, SfoWriter.write(parsed))
    }

    @Test
    fun editKeepsReservedSpace() {
        val doc = SfoDocument(listOf(SfoEntry.string("TITLE", "A", 128)))
        val edited = SfoParser.parse(SfoWriter.write(doc.withString("TITLE", "Novo título")))
        assertEquals("Novo título", edited.title)
        assertEquals(128, edited["TITLE"]!!.maxLength)
        val removed = edited.without("TITLE")
        assertTrue(removed.entries.isEmpty())
    }

    @Test(expected = SfoFormatException::class)
    fun rejectsInvalidMagic() {
        SfoParser.parse(ByteArray(32))
    }

    @Test
    fun catalogHasNoTrademarks() {
        val labels = listOf("TITLE", "TITLE_ID", "PS3_SYSTEM_VER", "PSP_SYSTEM_VER", "TITLE_05").map(SfoCatalog::keyLabel) +
            listOf("HG", "DG", "2P", "1P", "MN", "PE", "ZZ").map(SfoCatalog::categoryLabel) +
            SfoCatalog.soundFormatLabels(0xFFFF) + SfoCatalog.resolutionLabels(0xFF) +
            SfoCatalog.attributeLabels(0xFFFF) +
            SfoCatalog.RESOLUTION_FLAGS.map { it.label } +
            SfoCatalog.SOUND_FORMAT_FLAGS.map { it.label } +
            SfoCatalog.ATTRIBUTE_FLAGS.map { it.label } +
            SfoPresetKind.entries.map { it.displayName }
        val forbidden = listOf("PS3", "PS2", "PS1", "PSP", "PlayStation", "Sony", "Dolby", "DTS")
        labels.forEach { l -> forbidden.forEach { f -> assertFalse("'$l' contém '$f'", l.contains(f, ignoreCase = true)) } }
    }

    @Test
    fun allSevenPresetsBuildValidSfoAndBitmasksRoundTrip() {
        for (preset in SfoPresetKind.entries) {
            val doc = SfoTemplateFactory.createPreset(
                kind = preset,
                title = "Projeto ${preset.name}",
                titleId = "TEST12345",
                systemVersion = "04.2100",
                attribute = 0x45,
            )
            val parsed = SfoParser.parse(SfoWriter.write(doc))
            assertEquals(preset.category, parsed.category)
            assertEquals(preset.bootable, parsed["BOOTABLE"]?.intValue)
            assertEquals("04.2100", parsed.systemVer)
            assertEquals(0x45, parsed.attribute)
            assertTrue(SfoCatalog.attributeLabels(parsed.attribute).isNotEmpty())
        }
    }

    @Test
    fun readsRealParamSfo() {
        assumeTrue("Fixture PARAM.SFO ausente", realSfo.isFile)
        val bytes = realSfo.readBytes()
        val doc = SfoParser.parse(bytes)
        assertEquals("UPDWEBMOD", doc.titleId)
        assertEquals("HG", doc.category)
        assertEquals("01.00", doc.appVer)
        assertEquals("01.00", doc.version)
        assertEquals("03.4000", doc.systemVer)
        assertEquals(0, doc.parentalLevel)
        assertEquals(0x3F, doc.resolution)
        assertEquals(0x117, doc.soundFormat)
        assertEquals(0x85, doc.attribute)
        assertTrue(doc.title!!.startsWith("webMAN MOD"))
        // Gravação byte a byte idêntica ao original.
        assertArrayEquals(bytes, SfoWriter.write(doc))
    }

    @Test
    fun invalidSystemVersionErrorContainsNoConsoleTrademarks() {
        val forbidden = listOf("PS3", "PS2", "PS1", "PSP", "PlayStation", "Sony")
        try {
            SfoTemplateFactory.createPreset(
                kind = SfoPresetKind.HOMEBREW_APP,
                title = "App Teste",
                titleId = "TEST12345",
                systemVersion = "invalida",
            )
            org.junit.Assert.fail("Esperava IllegalArgumentException")
        } catch (ex: IllegalArgumentException) {
            val msg = ex.message.orEmpty()
            forbidden.forEach { term ->
                assertFalse("'$msg' contém marca '$term'", msg.contains(term, ignoreCase = true))
            }
        }
    }
}
