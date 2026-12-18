package dev.celldroid.runtime

import org.w3c.dom.Document
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import java.io.StringReader
import java.nio.charset.Charset
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** XML recusado por conter construções perigosas (DTD/entidades). */
class UnsafeXmlException(message: String, cause: Throwable? = null) : SecurityException(message, cause)

/** XML malformado, grande demais ou com codificação não suportada. */
class RuntimeXmlParseException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Parser DOM endurecido contra XXE / expansão de entidades, compatível com o
 * parser do Android (que ignora ou rejeita várias features JAXP):
 * - recusa qualquer `<!DOCTYPE` ou `<!ENTITY` antes de chamar o parser;
 * - tenta ativar as features de segurança conhecidas, ignorando as não suportadas;
 * - instala um `EntityResolver` que devolve conteúdo vazio;
 * - entrega o texto já decodificado ao parser (via `Reader`), de modo que a
 *   checagem textual e o parser enxergam exatamente os mesmos caracteres.
 */
object RuntimeSafeXmlParser {

    private const val DEFAULT_MAX_BYTES = 2 * 1024 * 1024
    private val ENCODING_DECL = Regex("^<\\?xml[^>]*encoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']")
    private val ALLOWED_ENCODINGS = setOf("UTF-8", "UTF8", "US-ASCII", "ASCII", "ISO-8859-1", "LATIN1", "UTF-16", "UTF-16LE", "UTF-16BE")

    fun parse(xml: String, maxBytes: Int = DEFAULT_MAX_BYTES, namespaceAware: Boolean = false): Document {
        if (xml.length > maxBytes || xml.toByteArray(Charsets.UTF_8).size > maxBytes) {
            throw RuntimeXmlParseException("XML excede o limite de $maxBytes bytes")
        }
        val text = xml.removePrefix("\uFEFF")
        if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true)) {
            throw UnsafeXmlException("XML com DTD ou entidades não é permitido")
        }
        val factory = newFactory(namespaceAware)
        val builder = try {
            factory.newDocumentBuilder()
        } catch (e: Exception) {
            throw RuntimeXmlParseException("Parser XML indisponível", e)
        }
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        builder.setErrorHandler(ThrowingErrorHandler)
        return try {
            builder.parse(InputSource(StringReader(text)))
        } catch (e: UnsafeXmlException) {
            throw e
        } catch (e: Exception) {
            if (e.message?.contains("DOCTYPE", ignoreCase = true) == true) {
                throw UnsafeXmlException("XML com DTD ou entidades não é permitido", e)
            }
            throw RuntimeXmlParseException("XML malformado", e)
        }
    }

    fun parse(bytes: ByteArray, maxBytes: Int = DEFAULT_MAX_BYTES, namespaceAware: Boolean = false): Document {
        if (bytes.size > maxBytes) throw RuntimeXmlParseException("XML excede o limite de $maxBytes bytes")
        return parse(decode(bytes), maxBytes = Int.MAX_VALUE, namespaceAware = namespaceAware)
    }

    private fun decode(bytes: ByteArray): String {
        fun b(i: Int) = if (i < bytes.size) bytes[i].toInt() and 0xFF else -1
        // UTF-32 (com ou sem BOM) não é suportado.
        if ((b(0) == 0 && b(1) == 0) || (b(0) == 0xFF && b(1) == 0xFE && b(2) == 0 && b(3) == 0)) {
            throw RuntimeXmlParseException("Codificação de XML não suportada")
        }
        val charset: Charset = when {
            b(0) == 0xEF && b(1) == 0xBB && b(2) == 0xBF -> Charsets.UTF_8
            b(0) == 0xFE && b(1) == 0xFF -> Charsets.UTF_16BE
            b(0) == 0xFF && b(1) == 0xFE -> Charsets.UTF_16LE
            b(0) == 0x00 && b(1) == 0x3C -> Charsets.UTF_16BE
            b(0) == 0x3C && b(1) == 0x00 -> Charsets.UTF_16LE
            else -> {
                val head = String(bytes, 0, minOf(bytes.size, 256), Charsets.ISO_8859_1)
                val declared = ENCODING_DECL.find(head)?.groupValues?.get(1)?.uppercase()
                when {
                    declared == null -> Charsets.UTF_8
                    declared !in ALLOWED_ENCODINGS -> throw RuntimeXmlParseException("Codificação de XML não suportada: $declared")
                    declared == "ISO-8859-1" || declared == "LATIN1" -> Charsets.ISO_8859_1
                    declared.startsWith("UTF-16") -> throw RuntimeXmlParseException("Codificação de XML inconsistente")
                    else -> Charsets.UTF_8
                }
            }
        }
        val skip = when {
            charset == Charsets.UTF_8 && b(0) == 0xEF -> 3
            (charset == Charsets.UTF_16BE && b(0) == 0xFE) || (charset == Charsets.UTF_16LE && b(0) == 0xFF) -> 2
            else -> 0
        }
        return String(bytes, skip, bytes.size - skip, charset)
    }

    private fun newFactory(namespaceAware: Boolean): DocumentBuilderFactory {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = namespaceAware
        factory.isValidating = false
        factory.isExpandEntityReferences = false
        factory.isIgnoringComments = true
        runCatching { factory.isXIncludeAware = false }
        runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        runCatching { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
        runCatching { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "") }
        return factory
    }

    private object ThrowingErrorHandler : ErrorHandler {
        override fun warning(exception: SAXParseException) = Unit
        override fun error(exception: SAXParseException) = throw exception
        override fun fatalError(exception: SAXParseException) = throw exception
    }
}
