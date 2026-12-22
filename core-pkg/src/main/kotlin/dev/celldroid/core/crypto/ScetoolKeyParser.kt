package dev.celldroid.core.crypto

import java.util.Locale

enum class KeyParseErrorKind {
    KEYS_TOO_LARGE,
    CURVES_TOO_LARGE,
    INVALID_RAP_LENGTH,
    INVALID_KLIC_LENGTH,
    INVALID_KEY_LENGTH,
    INVALID_HEX,
    INVALID_CTYPE,
    INVALID_BINARY_BUNDLE,
    BUNDLE_TOO_LARGE,
    PASSWORD_REQUIRED,
    WRONG_PASSWORD,
}

class KeyParseException(
    val kind: KeyParseErrorKind,
    val detail: String? = null,
    message: String,
) : IllegalArgumentException(message)

/**
 * Identidade composta para diferenciar seções repetidas em `data/keys`
 * (ex.: múltiplos `[appldr]` com `self_type`/`revision`/`version` distintos).
 */
data class ScetoolEntryIdentity(
    val name: String,
    val keyType: String,
    val selfType: String?,
    val revision: String?,
    val version: String?,
)

/**
 * Parser limpo de arquivos/textos de chaves fornecidos pelo usuário (formato INI com seções
 * `[nome]`, pares `chave=valor`, formato `data/keys`, curvas elípticas e chaves de conteúdo/licença).
 * Não contém nenhuma chave embutida.
 */
object ScetoolKeyParser {
    const val MAX_INPUT_CHARS = 4 * 1024 * 1024
    const val IDPS_BYTE_LENGTH = 16
    private val HEX_REGEX = Regex("""^[0-9A-Fa-f]+$""")
    private val SECTION_REGEX = Regex("""^\[([^\[\]]+)\]$""")

    fun entryIdentity(entry: ScetoolKeyEntry): ScetoolEntryIdentity = ScetoolEntryIdentity(
        name = entry.name.trim().lowercase(Locale.ROOT),
        keyType = entry.keyType.trim().ifEmpty { "SELF" }.uppercase(Locale.ROOT),
        selfType = entry.selfType?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT),
        revision = entry.revision?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT),
        version = entry.version?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT),
    )

    fun mergeKeySets(
        existing: UserKeySet?,
        incoming: UserKeySet,
        newCurvesText: String? = null,
    ): UserKeySet {
        val mergedEntries = LinkedHashMap<ScetoolEntryIdentity, ScetoolKeyEntry>()
        existing?.scetoolKeys?.forEach {
            val copy = it.deepCopy()
            mergedEntries.put(entryIdentity(copy), copy)?.clear()
        }
        incoming.scetoolKeys.forEach {
            val copy = it.deepCopy()
            mergedEntries.put(entryIdentity(copy), copy)?.clear()
        }

        val mergedCurves = LinkedHashMap<Int, EcCurveParams>()
        existing?.curves?.forEach { (k, v) -> mergedCurves.put(k, v.deepCopy())?.clear() }
        if (!newCurvesText.isNullOrBlank() || incoming.curves.isNotEmpty()) {
            incoming.curves.forEach { (k, v) -> mergedCurves.put(k, v.deepCopy())?.clear() }
        }

        val mergedNpdrm = LinkedHashMap<String, ByteArray>()
        existing?.npdrmKeys?.forEach { (k, v) -> mergedNpdrm.put(k, v.clone())?.fill(0) }
        incoming.npdrmKeys.forEach { (k, v) -> mergedNpdrm.put(k, v.clone())?.fill(0) }

        val mergedKlics = LinkedHashMap<String, ByteArray>()
        existing?.klics?.forEach { (k, v) -> mergedKlics.put(k, v.clone())?.fill(0) }
        incoming.klics.forEach { (k, v) -> mergedKlics.put(k, v.clone())?.fill(0) }

        val mergedRaps = LinkedHashMap<String, ByteArray>()
        existing?.rapFiles?.forEach { (k, v) -> mergedRaps.put(k, v.clone())?.fill(0) }
        incoming.rapFiles.forEach { (k, v) -> mergedRaps.put(k, v.clone())?.fill(0) }

        val sanitizedEntries = mergedEntries.values.map { entry ->
            BinaryKeyBundleParser.sanitizeEntryPrivateKey(entry, mergedCurves)
        }

        val validIncomingIdps = incoming.idps?.let { rawIdps ->
            if (rawIdps.size == IDPS_BYTE_LENGTH) {
                rawIdps.clone()
            } else {
                rawIdps.fill(0)
                null
            }
        }
        val validExistingIdps = existing?.idps?.let { rawIdps ->
            if (rawIdps.size == IDPS_BYTE_LENGTH) {
                rawIdps.clone()
            } else {
                rawIdps.fill(0)
                null
            }
        }
        val mergedIdps = if (validIncomingIdps != null) {
            validExistingIdps?.fill(0)
            validIncomingIdps
        } else {
            validExistingIdps
        }
        return UserKeySet(
            scetoolKeys = sanitizedEntries,
            curves = mergedCurves,
            npdrmKeys = mergedNpdrm,
            klics = mergedKlics,
            idps = mergedIdps,
            rapFiles = mergedRaps,
        )
    }

    fun parse(
        keysText: String,
        curvesText: String? = null,
        allowUnprefixedHexCtype: Boolean = false,
    ): UserKeySet {
        if (keysText.length > MAX_INPUT_CHARS) {
            throw KeyParseException(
                kind = KeyParseErrorKind.KEYS_TOO_LARGE,
                message = "Arquivo de chaves excede o limite de 4 MB.",
            )
        }
        if (curvesText != null && curvesText.length > MAX_INPUT_CHARS) {
            throw KeyParseException(
                kind = KeyParseErrorKind.CURVES_TOO_LARGE,
                message = "Arquivo de curvas excede o limite de 4 MB.",
            )
        }

        val entriesByIdentity = LinkedHashMap<ScetoolEntryIdentity, ScetoolKeyEntry>()
        val curves = linkedMapOf<Int, EcCurveParams>()
        val npdrmKeys = linkedMapOf<String, ByteArray>()
        val klics = linkedMapOf<String, ByteArray>()
        val rapFiles = linkedMapOf<String, ByteArray>()
        var idps: ByteArray? = null

        var currentSection: String? = null
        val currentMap = linkedMapOf<String, String>()

        try {
            fun flushSection() {
                val sec = currentSection ?: return
                if (currentMap.isEmpty()) {
                    currentSection = null
                    return
                }
                val lowerSec = sec.lowercase(Locale.ROOT)
                val mappedNpdrmKey = SECTION_TO_NPDRM_KEY[lowerSec]
                when {
                    mappedNpdrmKey != null -> {
                        val rawKey = currentMap["key"] ?: currentMap["erk"]
                        if (rawKey != null) {
                            val bytes = decodeHexStrict(rawKey)
                            if (bytes.size != 16) {
                                bytes.fill(0)
                                throw KeyParseException(
                                    kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                                    detail = mappedNpdrmKey,
                                    message = "Chave $mappedNpdrmKey deve ter 16 bytes.",
                                )
                            }
                            npdrmKeys.put(mappedNpdrmKey, bytes)?.fill(0)
                        }
                    }
                    lowerSec.startsWith("curve") || lowerSec.startsWith("ctype") || hasAllCurveFields(currentMap) -> {
                        val parsedCurve = buildCurve(sec, currentMap)
                        if (parsedCurve != null) {
                            curves.put(parsedCurve.first, parsedCurve.second)?.clear()
                        }
                    }
                    lowerSec == "npdrm" || lowerSec == "content" || lowerSec == "license" -> {
                        currentMap.forEach { (k, v) ->
                            consumeTopLevelPair(k, v, npdrmKeys, klics, rapFiles) { newIdps ->
                                idps?.fill(0)
                                idps = newIdps
                            }
                        }
                    }
                    else -> {
                        val explicitType = currentMap["type"].orEmpty().trim().uppercase(Locale.ROOT)
                        val allowKeyAlias = explicitType in EXPLICIT_SCETOOL_TYPES
                        val erk = (currentMap["erk"] ?: currentMap["key"]?.takeIf { allowKeyAlias })?.let(::decodeHexStrict)
                        val riv = (currentMap["riv"] ?: currentMap["iv"]?.takeIf { allowKeyAlias })?.let(::decodeHexStrict)
                        val pub = currentMap["pub"]?.let(::decodeHexStrict)
                        val priv = currentMap["priv"]?.let(::decodeHexStrict)
                        val rev = currentMap["revision"]?.trim()?.takeIf { it.isNotEmpty() }
                        val ver = currentMap["version"]?.trim()?.takeIf { it.isNotEmpty() }
                        val selfType = currentMap["self_type"]?.trim()?.takeIf { it.isNotEmpty() }
                        val rawCtype = currentMap["ctype"]?.trim()
                        val ctype = if (!rawCtype.isNullOrEmpty()) {
                            try {
                                parseCtype(
                                    raw = rawCtype,
                                    section = sec,
                                    allowUnprefixedHexCtype = allowUnprefixedHexCtype,
                                )
                            } catch (t: Throwable) {
                                erk?.fill(0)
                                riv?.fill(0)
                                pub?.fill(0)
                                priv?.fill(0)
                                throw t
                            }
                        } else {
                            null
                        }
                        if (erk != null || riv != null || pub != null || priv != null) {
                            val entry = ScetoolKeyEntry(
                                name = sec,
                                keyType = explicitType.ifBlank { "SELF" },
                                revision = rev,
                                version = ver,
                                selfType = selfType,
                                erk = erk,
                                riv = riv,
                                pub = pub,
                                priv = priv,
                                ctype = ctype,
                            )
                            entriesByIdentity.put(entryIdentity(entry), entry)?.clear()
                        }
                    }
                }
                currentMap.clear()
                currentSection = null
            }

            keysText.lineSequence().forEach { rawLine ->
                val line = rawLine.removePrefix("\uFEFF").substringBefore('#').substringBefore(';').trim()
                if (line.isEmpty()) return@forEach
                val sectionMatch = SECTION_REGEX.matchEntire(line)
                if (sectionMatch != null) {
                    flushSection()
                    currentSection = sectionMatch.groupValues[1].trim()
                    return@forEach
                }
                val eq = line.indexOf('=')
                if (eq <= 0) return@forEach
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                if (key.isEmpty() || value.isEmpty()) return@forEach

                if (currentSection == null) {
                    consumeTopLevelPair(key, value, npdrmKeys, klics, rapFiles) { newIdps ->
                        idps?.fill(0)
                        idps = newIdps
                    }
                } else {
                    currentMap[key.lowercase(Locale.ROOT)] = value
                }
            }
            flushSection()

            if (!curvesText.isNullOrBlank()) {
                parseCurves(curvesText).forEach { (k, v) ->
                    curves.put(k, v)?.clear()
                }
            }

            return UserKeySet(
                scetoolKeys = entriesByIdentity.values.toList(),
                curves = curves,
                npdrmKeys = npdrmKeys,
                klics = klics,
                idps = idps,
                rapFiles = rapFiles,
            )
        } catch (t: Throwable) {
            entriesByIdentity.values.forEach { it.clear() }
            curves.values.forEach { it.clear() }
            npdrmKeys.values.forEach { it.fill(0) }
            klics.values.forEach { it.fill(0) }
            rapFiles.values.forEach { it.fill(0) }
            idps?.fill(0)
            throw t
        }
    }

    fun parseCurves(curvesText: String): Map<Int, EcCurveParams> {
        if (curvesText.length > MAX_INPUT_CHARS) {
            throw KeyParseException(
                kind = KeyParseErrorKind.CURVES_TOO_LARGE,
                message = "Arquivo de curvas excede o limite de 4 MB.",
            )
        }
        val result = linkedMapOf<Int, EcCurveParams>()
        var section: String? = null
        val fields = linkedMapOf<String, String>()

        fun flush() {
            val sec = section ?: return
            buildCurve(sec, fields)?.let { (ctype, curve) -> result[ctype] = curve }
            fields.clear()
            section = null
        }

        curvesText.lineSequence().forEach { rawLine ->
            val line = rawLine.removePrefix("\uFEFF").substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) return@forEach
            val sectionMatch = SECTION_REGEX.matchEntire(line)
            if (sectionMatch != null) {
                flush()
                section = sectionMatch.groupValues[1].trim()
                return@forEach
            }
            val eq = line.indexOf('=')
            if (eq <= 0 || section == null) return@forEach
            val key = line.substring(0, eq).trim().lowercase(Locale.ROOT)
            val value = line.substring(eq + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                fields[key] = value
            }
        }
        flush()
        return result
    }

    fun serialize(keySet: UserKeySet): Pair<String, String> {
        val keysOut = buildString {
            keySet.idps?.let { appendLine("idps=${it.toHexLower()}") }
            keySet.npdrmKeys.forEach { (k, v) -> appendLine("$k=${v.toHexLower()}") }
            keySet.klics.forEach { (cid, v) -> appendLine("klic:$cid=${v.toHexLower()}") }
            keySet.rapFiles.forEach { (cid, v) -> appendLine("rap:$cid=${v.toHexLower()}") }
            keySet.scetoolKeys.forEach { entry ->
                appendLine()
                appendLine("[${entry.name}]")
                appendLine("type=${entry.keyType}")
                entry.revision?.let { appendLine("revision=$it") }
                entry.version?.let { appendLine("version=$it") }
                entry.selfType?.let { appendLine("self_type=$it") }
                entry.ctype?.let { appendLine("ctype=0x${it.toString(16).padStart(2, '0')}") }
                entry.erk?.let { appendLine("erk=${it.toHexLower()}") }
                entry.riv?.let { appendLine("riv=${it.toHexLower()}") }
                entry.pub?.let { appendLine("pub=${it.toHexLower()}") }
                entry.priv?.let { appendLine("priv=${it.toHexLower()}") }
            }
        }.trim()

        val curvesOut = buildString {
            keySet.curves.forEach { (ctype, curve) ->
                if (isNotEmpty()) appendLine()
                appendLine("[ctype_$ctype]")
                appendLine("name=${curve.name}")
                appendLine("ctype=$ctype")
                appendLine("p=${curve.p.toHexLower()}")
                appendLine("a=${curve.a.toHexLower()}")
                appendLine("b=${curve.b.toHexLower()}")
                appendLine("n=${curve.n.toHexLower()}")
                appendLine("gx=${curve.gx.toHexLower()}")
                appendLine("gy=${curve.gy.toHexLower()}")
            }
        }.trim()

        return keysOut to curvesOut
    }

    private fun consumeTopLevelPair(
        key: String,
        value: String,
        npdrmKeys: MutableMap<String, ByteArray>,
        klics: MutableMap<String, ByteArray>,
        rapFiles: MutableMap<String, ByteArray>,
        onIdps: (ByteArray) -> Unit,
    ) {
        val lower = key.lowercase(Locale.ROOT)
        when {
            lower == "idps" -> {
                val bytes = decodeHexStrict(value)
                if (bytes.size != IDPS_BYTE_LENGTH) {
                    bytes.fill(0)
                    throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                        detail = "idps",
                        message = "Chave idps deve ter 16 bytes.",
                    )
                }
                onIdps(bytes)
            }
            lower.startsWith("rap:") -> {
                val cid = key.substringAfter(':').trim().uppercase(Locale.ROOT)
                val bytes = decodeHexStrict(value)
                if (bytes.size != 16) {
                    bytes.fill(0)
                    val safeRef = sanitizeDiagnosticCategory(cid, fallback = "RAP")
                    throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_RAP_LENGTH,
                        detail = safeRef,
                        message = "RAP ($safeRef) deve ter 16 bytes.",
                    )
                }
                rapFiles.put(cid, bytes)?.fill(0)
            }
            lower.startsWith("klic:") -> {
                val cid = key.substringAfter(':').trim().uppercase(Locale.ROOT)
                val bytes = decodeHexStrict(value)
                if (bytes.size != 16) {
                    bytes.fill(0)
                    val safeRef = sanitizeDiagnosticCategory(cid, fallback = "KLicensee")
                    throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_KLIC_LENGTH,
                        detail = safeRef,
                        message = "KLicensee ($safeRef) deve ter 16 bytes.",
                    )
                }
                klics.put(cid, bytes)?.fill(0)
            }
            lower in KNOWN_NPDRM_KEYS -> {
                val bytes = decodeHexStrict(value)
                if (bytes.size != 16) {
                    bytes.fill(0)
                    throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                        detail = lower,
                        message = "Chave $lower deve ter 16 bytes.",
                    )
                }
                npdrmKeys.put(lower, bytes)?.fill(0)
            }
        }
    }

    private fun hasAllCurveFields(fields: Map<String, String>): Boolean =
        fields["erk"] == null &&
            fields["riv"] == null &&
            CURVE_FIELD_KEYS.all { it in fields }

    private fun buildCurve(section: String, fields: Map<String, String>): Pair<Int, EcCurveParams>? {
        val p = fields["p"]?.let(::decodeHexStrict) ?: return null
        val a = fields["a"]?.let(::decodeHexStrict) ?: return null
        val b = fields["b"]?.let(::decodeHexStrict) ?: return null
        val n = fields["n"]?.let(::decodeHexStrict) ?: return null
        val gx = fields["gx"]?.let(::decodeHexStrict) ?: return null
        val gy = fields["gy"]?.let(::decodeHexStrict) ?: return null
        val rawCtype = fields["ctype"]?.trim()
        val ctype = try {
            if (!rawCtype.isNullOrEmpty()) {
                parseCtype(rawCtype, section, allowUnprefixedHexCtype = false)
            } else {
                parseSectionSuffixCtype(section)
            }
        } catch (t: Throwable) {
            p.fill(0)
            a.fill(0)
            b.fill(0)
            n.fill(0)
            gx.fill(0)
            gy.fill(0)
            throw t
        }
        val name = fields["name"]?.takeIf { it.isNotBlank() } ?: section
        return ctype to EcCurveParams(name = name, p = p, a = a, b = b, n = n, gx = gx, gy = gy)
    }

    private fun parseSectionSuffixCtype(section: String): Int {
        val tail = section.substringAfterLast('_').substringAfterLast('-').trim()
        if (tail != section && tail.isNotEmpty()) {
            if (tail.startsWith("0x", ignoreCase = true) && tail.length > 2 && tail.substring(2).all(::isHexDigit)) {
                return tail.substring(2).toIntOrNull(16) ?: 0
            }
            if (tail.length in 1..2 && tail.any(::isHexAlpha) && tail.all(::isHexDigit)) {
                return tail.toIntOrNull(16) ?: 0
            }
        }
        return section.filter { it.isDigit() }.toIntOrNull() ?: 0
    }

    /**
     * Detecta apenas cabeçalhos de seção exclusivos do formato externo `data/keys`
     * (nunca emitidos por [serialize], que grava chaves NPDRM no nível raiz).
     */
    fun hasExplicitDataKeysMarkers(keysText: String): Boolean {
        for (rawLine in keysText.lineSequence()) {
            val line = rawLine.removePrefix("\uFEFF").substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) continue
            if (line.startsWith('[') && line.endsWith(']')) {
                val sec = line.substring(1, line.length - 1).trim().lowercase(Locale.ROOT)
                if (sec in DATA_KEYS_SECTION_MARKERS) return true
            }
        }
        return false
    }

    /**
     * Converte rótulos de erro estritamente para categorias diagnósticas estáticas conhecidas,
     * retornando categoria genérica segura para qualquer identificador desconhecido (impedindo
     * vazamento até mesmo de fragmentos hexadecimais curtos de 2–3 caracteres).
     */
    fun sanitizeDiagnosticCategory(raw: String?, fallback: String = "chave"): String {
        val safeFallback = KNOWN_DIAGNOSTIC_CATEGORIES[fallback.trim().lowercase(Locale.ROOT)] ?: "chave"
        val leaf = raw.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
        if (leaf.isEmpty()) return safeFallback
        return KNOWN_DIAGNOSTIC_CATEGORIES[leaf.lowercase(Locale.ROOT)] ?: safeFallback
    }

    private fun parseCtype(raw: String, section: String, allowUnprefixedHexCtype: Boolean): Int {
        val trimmed = raw.trim()
        val parsed = when {
            (trimmed.startsWith("0x") || trimmed.startsWith("0X")) &&
                trimmed.length > 2 &&
                trimmed.substring(2).all(::isHexDigit) ->
                trimmed.substring(2).toIntOrNull(16)
            allowUnprefixedHexCtype && trimmed.length in 1..2 && trimmed.all(::isHexDigit) ->
                trimmed.toIntOrNull(16)
            !allowUnprefixedHexCtype && trimmed.isNotEmpty() && trimmed.all { it in '0'..'9' } ->
                trimmed.toIntOrNull(10)
            else -> null
        }
        if (parsed == null || parsed < 0) {
            val safeSection = sanitizeDiagnosticCategory(section, fallback = "secao")
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_CTYPE,
                detail = safeSection,
                message = "Valor ctype inválido na seção [$safeSection].",
            )
        }
        return parsed
    }

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun isHexAlpha(c: Char): Boolean =
        c in 'a'..'f' || c in 'A'..'F'

    internal fun decodeHexStrict(raw: String): ByteArray {
        val clean = raw.trim().removePrefix("0x").removePrefix("0X")
        if (clean.isEmpty() || clean.length % 2 != 0 || !HEX_REGEX.matches(clean)) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_HEX,
                message = "Valor hexadecimal inválido no arquivo de chaves.",
            )
        }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun ByteArray.toHexLower(): String {
        val chars = CharArray(size * 2)
        val hex = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    private val KNOWN_NPDRM_KEYS = setOf(
        UserKeySet.KEY_NP_KLIC_KEY,
        UserKeySet.KEY_NP_RIF_KEY,
        UserKeySet.KEY_EDAT_DEV_KLIC,
        UserKeySet.KEY_EDAT_C00_SEED,
        UserKeySet.KEY_EDAT_SD_KEY,
    )

    private val SECTION_TO_NPDRM_KEY = mapOf(
        "np_klic_key" to UserKeySet.KEY_NP_KLIC_KEY,
        "np_rif_key" to UserKeySet.KEY_NP_RIF_KEY,
        "np_klic_free" to UserKeySet.KEY_EDAT_DEV_KLIC,
        "edat_dev_klic" to UserKeySet.KEY_EDAT_DEV_KLIC,
        "edat_c00_seed" to UserKeySet.KEY_EDAT_C00_SEED,
        "edat_sd_key" to UserKeySet.KEY_EDAT_SD_KEY,
    )

    private val DATA_KEYS_SECTION_MARKERS = setOf(
        "np_klic_key",
        "np_rif_key",
        "np_klic_free",
        "np_idps_const",
        "np_rap_initial",
    )

    private val KNOWN_DIAGNOSTIC_CATEGORIES: Map<String, String> = mapOf(
        "idps" to "idps",
        "act.dat" to "act.dat",
        "global.conf" to "global.conf",
        "games.conf" to "games.conf",
        "gamekeys.txt" to "gamekeys.txt",
        "curves" to "curves",
        "ldr_curves" to "ldr_curves",
        "keys" to "keys",
        "self" to "SELF",
        "self-key" to "SELF-key",
        "self-iv" to "SELF-iv",
        "self-pub" to "SELF-pub",
        "self-priv" to "SELF-priv",
        "self-ctype" to "SELF-ctype",
        "rap" to "RAP",
        "klicensee" to "KLicensee",
        "npdrm" to "NPDRM",
        "rvk" to "RVK",
        "pkg" to "PKG",
        "spp" to "SPP",
        "secao" to "secao",
        "chave" to "chave",
        "—" to "—",
        UserKeySet.KEY_NP_KLIC_KEY to UserKeySet.KEY_NP_KLIC_KEY,
        UserKeySet.KEY_NP_RIF_KEY to UserKeySet.KEY_NP_RIF_KEY,
        UserKeySet.KEY_EDAT_DEV_KLIC to UserKeySet.KEY_EDAT_DEV_KLIC,
        UserKeySet.KEY_EDAT_C00_SEED to UserKeySet.KEY_EDAT_C00_SEED,
        UserKeySet.KEY_EDAT_SD_KEY to UserKeySet.KEY_EDAT_SD_KEY,
    )

    private val EXPLICIT_SCETOOL_TYPES = setOf("SELF", "RVK", "PKG", "SPP")
    private val CURVE_FIELD_KEYS = setOf("p", "a", "b", "n", "gx", "gy")
}
