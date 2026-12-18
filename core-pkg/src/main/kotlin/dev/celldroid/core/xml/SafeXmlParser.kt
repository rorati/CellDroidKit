package dev.celldroid.core.xml

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource

object SafeXmlParser {
    private const val DEFAULT_LIMIT = 2 * 1024 * 1024

    fun parse(bytes: ByteArray, maxBytes: Int = DEFAULT_LIMIT): Document {
        require(bytes.size in 1..maxBytes) { "Tamanho do XML inválido" }
        // A verificação e o parser recebem os mesmos caracteres, independentemente do prólogo.
        return parse(bytes.decodeToString(throwOnInvalidSequence = true), maxBytes)
    }

    fun parse(xml: String, maxBytes: Int = DEFAULT_LIMIT): Document {
        require(xml.length in 1..maxBytes && xml.toByteArray().size <= maxBytes) { "Tamanho do XML inválido" }
        val text = xml.removePrefix("\uFEFF").trim()
        require(text.isNotEmpty()) { "Arquivo XML vazio" }
        require(!text.contains("<!DOCTYPE", true) && !text.contains("<!ENTITY", true)) {
            "Declarações DOCTYPE/ENTITY não são permitidas no XML"
        }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isExpandEntityReferences = false
            runCatching { isXIncludeAware = false }
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver(EntityResolver { _, _ -> InputSource(StringReader("")) })
        return builder.parse(InputSource(StringReader(text)))
    }
}
