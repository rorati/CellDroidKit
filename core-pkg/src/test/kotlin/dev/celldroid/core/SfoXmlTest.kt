package dev.celldroid.core

import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoFormat
import dev.celldroid.core.sfo.SfoFormatException
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.core.sfo.SfoXml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SfoXmlTest {
    @Test
    fun xmlRoundTripPreservesTypesAndLengths() {
        val original = SfoTemplateFactory.homebrewApp(
            title = "App <SDK> & Teste",
            titleId = "TEST12345",
            appVer = "02.10",
            version = "01.05",
            parentalLevel = 3,
        ).with(
            SfoEntry(
                key = "PARAMS",
                format = SfoFormat.UTF8_SPECIAL,
                data = byteArrayOf(0x31, 0x32, 0x00, 0x55),
                maxLength = 16,
            ),
        )

        val xml = SfoXml.toXml(original)
        assertTrue(xml.contains("App &lt;SDK&gt; &amp; Teste"))
        val parsed = SfoXml.parse(xml)

        assertEquals("App <SDK> & Teste", parsed.title)
        assertEquals("TEST12345", parsed.titleId)
        assertEquals("02.10", parsed.appVer)
        assertEquals(3, parsed.parentalLevel)
        assertEquals(128, parsed["TITLE"]?.maxLength)
        assertEquals(16, parsed["TITLE_ID"]?.maxLength)
        assertEquals(512, parsed["LICENSE"]?.maxLength)
        assertEquals(SfoFormat.UTF8_SPECIAL, parsed["PARAMS"]?.format)
        assertTrue(byteArrayOf(0x31, 0x32, 0x00, 0x55).contentEquals(parsed["PARAMS"]?.data))

        val binary = SfoWriter.write(parsed)
        val reparsedBinary = SfoParser.parse(binary)
        assertEquals(parsed.title, reparsedBinary.title)
        assertEquals(parsed.titleId, reparsedBinary.titleId)
        assertEquals(parsed.parentalLevel, reparsedBinary.parentalLevel)
    }

    @Test
    fun parsesSdkXmlSampleAndHexIntegers() {
        val sampleXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <sfo>
              <value name="ATTRIBUTE" type="integer">0x20</value>
              <value name="BOOTABLE" type="integer">1</value>
              <value name="CATEGORY" type="string">HG</value>
              <value name="TITLE" type="string">Meu Homebrew</value>
              <value name="TITLE_ID" type="string">HB0000001</value>
            </sfo>
        """.trimIndent()
        val doc = SfoXml.parse(sampleXml)
        assertEquals(32, doc.attribute)
        assertEquals(1, doc.getInt("BOOTABLE"))
        assertEquals("HG", doc.category)
        assertEquals("Meu Homebrew", doc.title)

        val sdkSample = File("/home/rorati/Documentos/Projetos/PS3/PSL1GHT/tools/sfo_pkg/sfo.xml")
        if (sdkSample.isFile) {
            val fromDisk = SfoXml.parse(sdkSample.readBytes())
            assertNotNull(fromDisk.titleId)
            assertTrue(fromDisk.entries.isNotEmpty())
        }
    }

    @Test
    fun rejectsMalformedXmlAndDoctype() {
        assertThrows(SfoFormatException::class.java) { SfoXml.parse("") }
        assertThrows(SfoFormatException::class.java) {
            SfoXml.parse("<!DOCTYPE sfo><sfo><value name=\"A\" type=\"string\">x</value></sfo>")
        }
        assertThrows(SfoFormatException::class.java) {
            SfoXml.parse("<outro><value name=\"A\" type=\"string\">x</value></outro>")
        }
        assertThrows(SfoFormatException::class.java) {
            SfoXml.parse("<sfo><value name=\"A\" type=\"integer\">abc</value></sfo>")
        }
        assertThrows(SfoFormatException::class.java) {
            SfoXml.parse("<sfo><value name=\"A\" type=\"string\">1</value><value name=\"A\" type=\"string\">2</value></sfo>")
        }
        assertThrows(SfoFormatException::class.java) {
            SfoXml.parse("<sfo></sfo>")
        }
        assertThrows(SfoFormatException::class.java) {
            SfoXml.parse("<sfo><value name=\"A\" type=\"float\">1.5</value></sfo>")
        }
        assertEquals(0, SfoDocument(listOf(SfoEntry.int32("BOOTABLE", 0))).getInt("BOOTABLE"))
    }
}
