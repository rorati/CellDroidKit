package dev.celldroid.core.sfo

import dev.celldroid.core.xml.SafeXmlParser
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * Conversão bidirecional entre [SfoDocument] e o formato `sfo.xml` do SDK aberto (`sfo_pkg`):
 * `<sfo><value name="CHAVE" type="string|integer">VALOR</value></sfo>`.
 */
object SfoXml {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun toXml(document: SfoDocument, sortKeys: Boolean = true): String {
        val list = if (sortKeys) document.entries.sortedBy { it.key } else document.entries
        val sb = StringBuilder(list.size * 64 + 64)
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        sb.append("<sfo>\n")
        for (entry in list) {
            val nameAttr = escapeXmlAttr(entry.key)
            when (entry.format) {
                SfoFormat.INT32 -> {
                    val value = entry.intValue ?: 0
                    sb.append("  <value name=\"").append(nameAttr).append("\" type=\"integer\">")
                    sb.append(value)
                    sb.append("</value>\n")
                }
                SfoFormat.UTF8 -> {
                    val text = escapeXmlText(entry.stringValue ?: "")
                    sb.append("  <value name=\"").append(nameAttr).append("\" type=\"string\">")
                    sb.append(text)
                    sb.append("</value>\n")
                }
                SfoFormat.UTF8_SPECIAL -> {
                    val hex = encodeHex(entry.data)
                    sb.append("  <value name=\"").append(nameAttr).append("\" type=\"string\" format=\"special\" hex=\"").append(hex).append("\">")
                    sb.append(escapeXmlText(entry.stringValue ?: ""))
                    sb.append("</value>\n")
                }
                else -> {
                    val text = escapeXmlText(entry.stringValue ?: "")
                    sb.append("  <value name=\"").append(nameAttr).append("\" type=\"string\">")
                    sb.append(text)
                    sb.append("</value>\n")
                }
            }
        }
        sb.append("</sfo>\n")
        return sb.toString()
    }

    fun parse(xml: String): SfoDocument = parseDocument { SafeXmlParser.parse(xml) }

    fun parse(bytes: ByteArray): SfoDocument = parseDocument { SafeXmlParser.parse(bytes) }

    private inline fun parseDocument(read: () -> Document): SfoDocument {
        val doc = try {
            read()
        } catch (e: Exception) {
            throw SfoFormatException("XML inválido: ${e.message ?: "erro de leitura"}")
        }
        val root = doc.documentElement
        if (root == null || root.tagName != "sfo") {
            throw SfoFormatException("Elemento raiz deve ser <sfo>")
        }

        val nodes = root.childNodes
        val entries = ArrayList<SfoEntry>()
        val seenKeys = HashSet<String>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i) as? Element ?: continue
            if (node.tagName != "value") continue
            val key = node.getAttribute("name").trim()
            if (key.isEmpty()) throw SfoFormatException("Elemento <value> sem atributo name")
            if (!seenKeys.add(key)) throw SfoFormatException("Chave duplicada no XML: $key")

            val type = node.getAttribute("type").trim().lowercase()
            val textValue = node.textContent ?: ""
            entries += when (type) {
                "integer", "int", "int32" -> {
                    val intVal = parseIntValue(key, textValue)
                    SfoEntry.int32(key, intVal)
                }
                "string", "utf8", "" -> {
                    val formatAttr = node.getAttribute("format").trim().lowercase()
                    val hexAttr = node.getAttribute("hex").trim()
                    if (formatAttr == "special" && hexAttr.isNotEmpty()) {
                        val raw = decodeHex(key, hexAttr)
                        val maxLen = defaultStringMaxLength(key, raw.size)
                        SfoEntry(key, SfoFormat.UTF8_SPECIAL, raw, maxLen)
                    } else {
                        val utf8 = textValue.toByteArray(Charsets.UTF_8)
                        val data = ByteArray(utf8.size + 1)
                        System.arraycopy(utf8, 0, data, 0, utf8.size)
                        val maxLen = defaultStringMaxLength(key, data.size)
                        val format = if (formatAttr == "special") SfoFormat.UTF8_SPECIAL else SfoFormat.UTF8
                        SfoEntry(key, format, data, maxLen)
                    }
                }
                else -> throw SfoFormatException("Tipo desconhecido em $key: \"$type\"")
            }
        }
        if (entries.isEmpty()) {
            throw SfoFormatException("O XML <sfo> não contém nenhuma entrada <value>")
        }
        return SfoDocument(entries)
    }

    private fun parseIntValue(key: String, raw: String): Int {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) throw SfoFormatException("Valor inteiro vazio para $key")
        val parsed = runCatching { java.lang.Long.decode(cleaned) }.getOrElse {
            throw SfoFormatException("Valor inteiro inválido em $key: \"$cleaned\"")
        }
        if (parsed < Int.MIN_VALUE.toLong() || parsed > 0xFFFFFFFFL) {
            throw SfoFormatException("Valor inteiro fora de 32 bits em $key: \"$cleaned\"")
        }
        return parsed.toInt()
    }

    private fun encodeHex(data: ByteArray): String {
        val chars = CharArray(data.size * 2)
        for (i in data.indices) {
            val v = data[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    private fun hexNibble(key: String, ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> throw SfoFormatException("Hexadecimal inválido em $key")
    }

    private fun decodeHex(key: String, hex: String): ByteArray {
        if (hex.length % 2 != 0) throw SfoFormatException("Hexadecimal inválido em $key")
        return ByteArray(hex.length / 2) { idx ->
            val hi = hexNibble(key, hex[idx * 2])
            val lo = hexNibble(key, hex[idx * 2 + 1])
            ((hi shl 4) or lo).toByte()
        }
    }

    internal fun defaultStringMaxLength(key: String, byteLengthWithNul: Int): Int {
        val aligned = SfoEntry.align4(maxOf(byteLengthWithNul, 4))
        val preset = when {
            key == "TITLE" || key.startsWith("TITLE_") && key != "TITLE_ID" -> 0x80
            key == "DETAIL" || key == "SUB_TITLE" -> 0x80
            key == "LICENSE" -> 0x200
            key == "TITLE_ID" -> 0x10
            key == "CATEGORY" -> 4
            key == "APP_VER" || key == "VERSION" || key == "PS3_SYSTEM_VER" ||
                key == "PSP_SYSTEM_VER" || key == "TARGET_APP_VER" -> 8
            key == "CONTENT_ID" -> 48
            else -> 4
        }
        return maxOf(preset, aligned)
    }

    private fun escapeXmlAttr(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun escapeXmlText(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                else -> append(ch)
            }
        }
    }
}
