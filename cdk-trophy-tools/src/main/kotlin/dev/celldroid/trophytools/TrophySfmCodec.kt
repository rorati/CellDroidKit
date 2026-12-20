package dev.celldroid.trophytools

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import java.io.StringReader
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

data class ParsedSfmGroup(
    val id: Int,
    val rawIdAttr: String,
    val name: String,
    val detail: String,
)

data class ParsedSfmTrophy(
    val id: Int,
    val rawIdAttr: String,
    val grade: TrophyGrade,
    val rawGradeAttr: String,
    val hidden: Boolean,
    val groupId: Int,
    val platinumLinkId: Int?,
    val name: String,
    val detail: String,
)

data class ParsedSfmDocument(
    val confVersion: String,
    val rootAttributes: Map<String, String>,
    val npCommId: String?,
    val trophySetVersion: String?,
    val parentalLevel: String?,
    val titleName: String?,
    val titleDetail: String?,
    val groups: List<ParsedSfmGroup>,
    val trophies: List<ParsedSfmTrophy>,
    val unknownElementsXml: List<String>,
    val usesThreeDigitPadding: Boolean,
)

/**
 * Parser e codificador XML seguro (anti-XXE / compatível com Android JAXP) para `TROPCONF.SFM`,
 * `TROP.SFM` e `TROP_XX.SFM`, com suporte integral a UTF-8 acentuado, grupos, traduções e
 * preservação de elementos XML desconhecidos.
 */
object TrophySfmCodec {
    const val MAX_SFM_XML_BYTES = 2 * 1024 * 1024

    private val FORBIDDEN_ACCOUNT_FILES = setOf(
        "TROPUSR.DAT",
        "TROPTRNS.DAT",
        "TROPCONF.SYSM",
        "TROPSTATE.DAT",
    )

    private val KNOWN_TOP_TAGS = setOf(
        "npcommid",
        "trophyset-version",
        "trophy-set-version",
        "parental-level",
        "title-name",
        "title-detail",
        "group",
        "trophy",
    )

    private val ENCODING_DECL_REGEX = Regex("^<\\?xml[^>]*encoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']")
    private val ALLOWED_UTF8_ENCODINGS = setOf("UTF-8", "UTF8", "US-ASCII", "ASCII")

    fun isForbiddenAccountFile(fileName: String): Boolean {
        val clean = fileName.trim().substringAfterLast('/').substringAfterLast('\\').uppercase(Locale.ROOT)
        return clean in FORBIDDEN_ACCOUNT_FILES
    }

    fun ensureNotAccountUnlockFile(fileName: String) {
        if (isForbiddenAccountFile(fileName)) {
            throw TrophyAccountFileForbiddenException(
                "Arquivos de conta ou registro de desbloqueio não são permitidos: $fileName",
            )
        }
    }

    /**
     * Detecta se os bytes pertencem a um `.SFM` binário assinado (ex.: cabeçalho `ESFM` ou `SCE`)
     * em vez de um documento XML aberto de projeto próprio.
     */
    fun isBinarySignedSfm(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        if (bytes.size >= 4) {
            val headAscii = String(bytes, 0, 4, Charsets.ISO_8859_1)
            if (headAscii == "ESFM" || headAscii.startsWith("SCE")) return true
        }
        val offset = if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            3
        } else {
            0
        }
        var idx = offset
        while (idx < bytes.size && idx < offset + 128) {
            val b = bytes[idx].toInt() and 0xFF
            if (b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D) {
                idx++
                continue
            }
            return b != '<'.code
        }
        return false
    }

    fun parseSfmBytes(bytes: ByteArray): ParsedSfmDocument {
        require(bytes.size in 1..MAX_SFM_XML_BYTES) { "Tamanho de arquivo SFM inválido" }
        require(!isBinarySignedSfm(bytes)) { "Arquivo SFM assinado em formato binário não editável" }
        val skipBom = bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        val rawHead = String(bytes, if (skipBom) 3 else 0, minOf(bytes.size - (if (skipBom) 3 else 0), 200), Charsets.ISO_8859_1)
        val declaredEncoding = ENCODING_DECL_REGEX.find(rawHead)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
        if (declaredEncoding != null && declaredEncoding !in ALLOWED_UTF8_ENCODINGS) {
            require(declaredEncoding == "ISO-8859-1" || declaredEncoding == "LATIN1") {
                "Codificação XML SFM não suportada: $declaredEncoding"
            }
            val latin = String(bytes, if (skipBom) 3 else 0, bytes.size - (if (skipBom) 3 else 0), Charsets.ISO_8859_1)
            return parseSfmXml(latin)
        }
        val text = bytes.copyOfRange(if (skipBom) 3 else 0, bytes.size).decodeToString(throwOnInvalidSequence = true)
        return parseSfmXml(text)
    }

    fun parseSfmXml(xml: String): ParsedSfmDocument {
        val doc = parseSafeXml(xml)
        val root = doc.documentElement ?: throw IllegalArgumentException("Raiz XML ausente no SFM")
        require(root.tagName.equals("trophyconf", ignoreCase = true)) {
            "Elemento raiz inválido no SFM: ${root.tagName}"
        }

        val rootAttrs = LinkedHashMap<String, String>()
        val namedAttrs = root.attributes
        if (namedAttrs != null) {
            for (i in 0 until namedAttrs.length) {
                val attr = namedAttrs.item(i) ?: continue
                if (!attr.nodeName.equals("version", ignoreCase = true)) {
                    rootAttrs[attr.nodeName] = attr.nodeValue.orEmpty()
                }
            }
        }
        val confVersion = root.getAttribute("version").trim().ifEmpty { "1.1" }

        var npCommId: String? = null
        var trophySetVersion: String? = null
        var parentalLevel: String? = null
        var titleName: String? = null
        var titleDetail: String? = null
        val groups = ArrayList<ParsedSfmGroup>()
        val trophies = ArrayList<ParsedSfmTrophy>()
        val unknownElements = ArrayList<String>()

        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) ?: continue
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val el = node as Element
            val tagLower = el.tagName.lowercase(Locale.ROOT)
            when (tagLower) {
                "npcommid" -> if (npCommId == null) npCommId = el.textContent?.trim()?.takeIf { it.isNotEmpty() }
                "trophyset-version", "trophy-set-version" -> {
                    if (trophySetVersion == null) trophySetVersion = el.textContent?.trim()?.takeIf { it.isNotEmpty() }
                }
                "parental-level" -> {
                    if (parentalLevel == null) parentalLevel = el.textContent?.trim()?.takeIf { it.isNotEmpty() }
                }
                "title-name" -> if (titleName == null) titleName = el.textContent?.trim()
                "title-detail" -> if (titleDetail == null) titleDetail = el.textContent?.trim()
                "group" -> {
                    val rawId = el.getAttribute("id").trim()
                    val gid = rawId.toIntOrNull()
                        ?: throw IllegalArgumentException("Identificador de grupo inválido no SFM: '$rawId'")
                    val gName = directChildText(el, "name").orEmpty()
                    val gDetail = directChildText(el, "detail").orEmpty()
                    groups += ParsedSfmGroup(
                        id = gid,
                        rawIdAttr = rawId,
                        name = gName,
                        detail = gDetail,
                    )
                }
                "trophy" -> {
                    val rawId = el.getAttribute("id").trim()
                    val tid = rawId.toIntOrNull()
                        ?: throw IllegalArgumentException("Identificador de troféu inválido no SFM: '$rawId'")
                    val rawType = el.getAttribute("ttype").trim()
                    val grade = TrophyGrade.fromCode(rawType)
                        ?: throw IllegalArgumentException("Grau de troféu inválido para ID $tid: '$rawType'")
                    val rawHidden = el.getAttribute("hidden").trim()
                    val hidden = rawHidden.equals("yes", ignoreCase = true) ||
                        rawHidden.equals("true", ignoreCase = true)
                    val rawGid = el.getAttribute("gid").trim()
                    val gid = if (rawGid.isEmpty()) 0 else {
                        rawGid.toIntOrNull()
                            ?: throw IllegalArgumentException("Referência de grupo inválida no troféu $tid: '$rawGid'")
                    }
                    val rawPid = el.getAttribute("pid").trim()
                    val pid = if (rawPid.isEmpty()) null else rawPid.toIntOrNull()
                    val tName = directChildText(el, "name").orEmpty()
                    val tDetail = directChildText(el, "detail").orEmpty()
                    trophies += ParsedSfmTrophy(
                        id = tid,
                        rawIdAttr = rawId,
                        grade = grade,
                        rawGradeAttr = rawType,
                        hidden = hidden,
                        groupId = gid,
                        platinumLinkId = pid,
                        name = tName,
                        detail = tDetail,
                    )
                }
                else -> {
                    if (tagLower !in KNOWN_TOP_TAGS) {
                        unknownElements += serializeElementNode(el)
                    }
                }
            }
        }

        val padded = trophies.any { it.rawIdAttr.length >= 3 && it.rawIdAttr.startsWith("0") } ||
            groups.any { it.rawIdAttr.length >= 3 && it.rawIdAttr.startsWith("0") }

        return ParsedSfmDocument(
            confVersion = confVersion,
            rootAttributes = rootAttrs,
            npCommId = npCommId,
            trophySetVersion = trophySetVersion,
            parentalLevel = parentalLevel,
            titleName = titleName,
            titleDetail = titleDetail,
            groups = groups,
            trophies = trophies,
            unknownElementsXml = unknownElements,
            usesThreeDigitPadding = if (trophies.isEmpty() && groups.isEmpty()) true else padded,
        )
    }

    fun encodeConfigSfm(project: TrophyProject): String =
        encodeSfmForLanguage(
            project = project,
            langId = TrophyLanguageCatalog.DEFAULT_LANG_ID,
            unknownElementsXml = project.unknownConfigElementsXml,
        )

    fun encodeDefaultTropSfm(project: TrophyProject): String =
        encodeSfmForLanguage(
            project = project,
            langId = TrophyLanguageCatalog.DEFAULT_LANG_ID,
            unknownElementsXml = project.unknownDefaultTropElementsXml.ifEmpty { project.unknownConfigElementsXml },
        )

    fun encodeLocalizedTropSfm(project: TrophyProject, langCode: String): String {
        val norm = TrophyLanguageCatalog.normalizeCode(langCode)
        return encodeSfmForLanguage(
            project = project,
            langId = norm,
            unknownElementsXml = project.unknownLocalizedElementsXml[norm].orEmpty(),
        )
    }

    private fun encodeSfmForLanguage(
        project: TrophyProject,
        langId: String,
        unknownElementsXml: List<String>,
    ): String = buildString {
        fun formatId(id: Int): String =
            if (project.padIdsToThreeDigits && id in 0..999) {
                String.format(Locale.ROOT, "%03d", id)
            } else {
                id.toString()
            }

        fun appendTag(indent: String, tagName: String, value: String?) {
            if (value == null) return
            append(indent)
            append('<').append(tagName).append('>')
            append(escapeXmlText(value))
            append("</").append(tagName).appendLine('>')
        }

        appendLine("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
        append("<trophyconf version=\"").append(escapeXmlAttr(project.confVersion)).append('"')
        for ((attrKey, attrVal) in project.rootAttributes) {
            append(' ').append(attrKey).append("=\"").append(escapeXmlAttr(attrVal)).append('"')
        }
        appendLine(">")

        appendTag(" ", "npcommid", project.npCommId.takeIf { it.isNotBlank() })
        appendTag(" ", "trophyset-version", project.trophySetVersion.takeIf { it.isNotBlank() })
        appendTag(" ", "parental-level", project.parentalLevel?.takeIf { it.isNotBlank() })

        val title = project.titleFor(langId)
        appendTag(" ", "title-name", title.name)
        appendTag(" ", "title-detail", title.detail)

        if (project.baseGroupExplicit) {
            val baseTxt = if (langId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
                project.baseGroupText
            } else {
                project.baseGroupTranslations[langId] ?: project.baseGroupText
            }
            append(" <group id=\"").append(formatId(0)).appendLine("\">")
            appendTag("  ", "name", baseTxt.name)
            appendTag("  ", "detail", baseTxt.detail)
            appendLine(" </group>")
        }

        for (group in project.groups) {
            val gText = group.textFor(langId)
            append(" <group id=\"").append(formatId(group.id)).appendLine("\">")
            appendTag("  ", "name", gText.name)
            appendTag("  ", "detail", gText.detail)
            appendLine(" </group>")
        }

        for (rawXml in unknownElementsXml) {
            val trimmed = rawXml.trim()
            if (trimmed.isNotEmpty()) {
                append(' ').appendLine(trimmed)
            }
        }

        val includeGroupIdOnBase = project.groups.isNotEmpty() || project.baseGroupExplicit ||
            project.trophies.any { it.groupId != 0 }

        for (trophy in project.trophies) {
            val tText = trophy.textFor(langId)
            val hiddenStr = if (trophy.hidden) "yes" else "no"
            append(" <trophy id=\"").append(formatId(trophy.id)).append('"')
            if (includeGroupIdOnBase || trophy.groupId != 0) {
                append(" gid=\"").append(formatId(trophy.groupId)).append('"')
            }
            append(" hidden=\"").append(hiddenStr).append('"')
            append(" ttype=\"").append(trophy.grade.code).append('"')
            if (trophy.platinumLinkId != null) {
                val pidStr = if (trophy.platinumLinkId >= 0) formatId(trophy.platinumLinkId) else trophy.platinumLinkId.toString()
                append(" pid=\"").append(pidStr).append('"')
            }
            appendLine(">")
            appendTag("  ", "name", tText.name)
            appendTag("  ", "detail", tText.detail)
            appendLine(" </trophy>")
        }

        appendLine("</trophyconf>")
    }

    private fun directChildText(parent: Element, childTagName: String): String? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) ?: continue
            if (node.nodeType == Node.ELEMENT_NODE && node.nodeName.equals(childTagName, ignoreCase = true)) {
                return node.textContent?.trim()
            }
        }
        return null
    }

    private fun serializeElementNode(element: Element): String = buildString {
        append('<').append(element.tagName)
        val attrs = element.attributes
        if (attrs != null) {
            for (i in 0 until attrs.length) {
                val a = attrs.item(i) ?: continue
                append(' ').append(a.nodeName).append("=\"").append(escapeXmlAttr(a.nodeValue.orEmpty())).append('"')
            }
        }
        val children = element.childNodes
        if (children.length == 0) {
            append("/>")
            return@buildString
        }
        append('>')
        for (i in 0 until children.length) {
            val c = children.item(i) ?: continue
            when (c.nodeType) {
                Node.ELEMENT_NODE -> append(serializeElementNode(c as Element))
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> append(escapeXmlText(c.nodeValue.orEmpty()))
            }
        }
        append("</").append(element.tagName).append('>')
    }

    fun escapeXmlText(value: String): String = buildString(value.length + 16) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                else -> append(ch)
            }
        }
    }

    fun escapeXmlAttr(value: String): String = buildString(value.length + 16) {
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

    private fun parseSafeXml(xml: String): Document {
        val cleaned = xml.removePrefix("\uFEFF").trim()
        require(cleaned.isNotEmpty()) { "Documento XML SFM vazio" }
        require(cleaned.length <= MAX_SFM_XML_BYTES && cleaned.toByteArray(Charsets.UTF_8).size <= MAX_SFM_XML_BYTES) {
            "Documento XML SFM excede o limite de $MAX_SFM_XML_BYTES bytes"
        }
        require(!cleaned.contains("<!DOCTYPE", ignoreCase = true) && !cleaned.contains("<!ENTITY", ignoreCase = true)) {
            "Declarações DOCTYPE ou ENTITY não são permitidas em arquivos SFM"
        }

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            isExpandEntityReferences = false
            isIgnoringComments = true
            runCatching { isXIncludeAware = false }
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
            runCatching { setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "") }
        }
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        builder.setErrorHandler(StrictXmlErrorHandler)
        return builder.parse(InputSource(StringReader(cleaned)))
    }

    private object StrictXmlErrorHandler : ErrorHandler {
        override fun warning(exception: SAXParseException) = Unit
        override fun error(exception: SAXParseException) = throw exception
        override fun fatalError(exception: SAXParseException) = throw exception
    }
}
