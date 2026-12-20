package dev.celldroid.core.crypto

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
}

class KeyParseException(
    val kind: KeyParseErrorKind,
    val detail: String? = null,
    message: String,
) : IllegalArgumentException(message)

/**
 * Parser limpo de arquivos/textos de chaves fornecidos pelo usuário (formato INI com seções
 * `[nome]`, pares `chave=valor`, curvas elípticas e chaves de conteúdo/licença).
 * Não contém nenhuma chave embutida.
 */
object ScetoolKeyParser {
    const val MAX_INPUT_CHARS = 4 * 1024 * 1024
    private val HEX_REGEX = Regex("""^[0-9A-Fa-f]+$""")
    private val SECTION_REGEX = Regex("""^\[([^\[\]]+)\]$""")

    fun parse(keysText: String, curvesText: String? = null): UserKeySet {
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

        val entries = mutableListOf<ScetoolKeyEntry>()
        val curves = linkedMapOf<Int, EcCurveParams>()
        val npdrmKeys = linkedMapOf<String, ByteArray>()
        val klics = linkedMapOf<String, ByteArray>()
        val rapFiles = linkedMapOf<String, ByteArray>()
        var idps: ByteArray? = null

        var currentSection: String? = null
        val currentMap = linkedMapOf<String, String>()

        fun flushSection() {
            val sec = currentSection ?: return
            if (currentMap.isEmpty()) {
                currentSection = null
                return
            }
            val lowerSec = sec.lowercase()
            when {
                lowerSec.startsWith("curve") || lowerSec.startsWith("ctype") -> {
                    val parsedCurve = buildCurve(sec, currentMap)
                    if (parsedCurve != null) {
                        curves[parsedCurve.first] = parsedCurve.second
                    }
                }
                lowerSec == "npdrm" || lowerSec == "content" || lowerSec == "license" -> {
                    currentMap.forEach { (k, v) ->
                        consumeTopLevelPair(k, v, npdrmKeys, klics, rapFiles) { idps = it }
                    }
                }
                else -> {
                    val erk = currentMap["erk"]?.let(::decodeHexStrict)
                    val riv = currentMap["riv"]?.let(::decodeHexStrict)
                    val pub = currentMap["pub"]?.let(::decodeHexStrict)
                    val priv = currentMap["priv"]?.let(::decodeHexStrict)
                    val rawCtype = currentMap["ctype"]?.trim()
                    val ctype = if (!rawCtype.isNullOrEmpty()) {
                        parseStrictNonNegativeCtype(rawCtype, sec)
                    } else {
                        null
                    }
                    if (erk != null || riv != null || pub != null || priv != null) {
                        entries += ScetoolKeyEntry(
                            name = sec,
                            keyType = currentMap["type"].orEmpty().ifBlank { "SELF" }.uppercase(),
                            revision = currentMap["revision"]?.takeIf { it.isNotBlank() },
                            version = currentMap["version"]?.takeIf { it.isNotBlank() },
                            selfType = currentMap["self_type"]?.takeIf { it.isNotBlank() },
                            erk = erk,
                            riv = riv,
                            pub = pub,
                            priv = priv,
                            ctype = ctype,
                        )
                    }
                }
            }
            currentMap.clear()
            currentSection = null
        }

        keysText.lineSequence().forEach { rawLine ->
            val line = rawLine.substringBefore('#').substringBefore(';').trim()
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
                consumeTopLevelPair(key, value, npdrmKeys, klics, rapFiles) { idps = it }
            } else {
                currentMap[key.lowercase()] = value
            }
        }
        flushSection()

        if (!curvesText.isNullOrBlank()) {
            curves.putAll(parseCurves(curvesText))
        }

        return UserKeySet(
            scetoolKeys = entries,
            curves = curves,
            npdrmKeys = npdrmKeys,
            klics = klics,
            idps = idps,
            rapFiles = rapFiles,
        )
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
            val line = rawLine.substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) return@forEach
            val sectionMatch = SECTION_REGEX.matchEntire(line)
            if (sectionMatch != null) {
                flush()
                section = sectionMatch.groupValues[1].trim()
                return@forEach
            }
            val eq = line.indexOf('=')
            if (eq <= 0 || section == null) return@forEach
            val key = line.substring(0, eq).trim().lowercase()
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
                entry.ctype?.let { appendLine("ctype=$it") }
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
        val lower = key.lowercase()
        when {
            lower == "idps" -> onIdps(decodeHexStrict(value))
            lower.startsWith("rap:") -> {
                val cid = key.substringAfter(':').trim().uppercase()
                val bytes = decodeHexStrict(value)
                if (bytes.size != 16) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_RAP_LENGTH,
                        detail = cid,
                        message = "RAP de $cid deve ter 16 bytes.",
                    )
                }
                rapFiles[cid] = bytes
            }
            lower.startsWith("klic:") -> {
                val cid = key.substringAfter(':').trim().uppercase()
                val bytes = decodeHexStrict(value)
                if (bytes.size != 16) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_KLIC_LENGTH,
                        detail = cid,
                        message = "KLicensee de $cid deve ter 16 bytes.",
                    )
                }
                klics[cid] = bytes
            }
            lower in KNOWN_NPDRM_KEYS -> {
                val bytes = decodeHexStrict(value)
                if (bytes.size != 16) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.INVALID_KEY_LENGTH,
                        detail = lower,
                        message = "Chave $lower deve ter 16 bytes.",
                    )
                }
                npdrmKeys[lower] = bytes
            }
        }
    }

    private fun buildCurve(section: String, fields: Map<String, String>): Pair<Int, EcCurveParams>? {
        val p = fields["p"]?.let(::decodeHexStrict) ?: return null
        val a = fields["a"]?.let(::decodeHexStrict) ?: return null
        val b = fields["b"]?.let(::decodeHexStrict) ?: return null
        val n = fields["n"]?.let(::decodeHexStrict) ?: return null
        val gx = fields["gx"]?.let(::decodeHexStrict) ?: return null
        val gy = fields["gy"]?.let(::decodeHexStrict) ?: return null
        val rawCtype = fields["ctype"]?.trim()
        val ctype = if (!rawCtype.isNullOrEmpty()) {
            parseStrictNonNegativeCtype(rawCtype, section)
        } else {
            section.filter { it.isDigit() }.toIntOrNull() ?: 0
        }
        val name = fields["name"]?.takeIf { it.isNotBlank() } ?: section
        return ctype to EcCurveParams(name = name, p = p, a = a, b = b, n = n, gx = gx, gy = gy)
    }

    private fun parseStrictNonNegativeCtype(raw: String, section: String): Int {
        val trimmed = raw.trim()
        val parsed = when {
            trimmed.isNotEmpty() && trimmed.all { it in '0'..'9' } ->
                trimmed.toIntOrNull(10)
            (trimmed.startsWith("0x") || trimmed.startsWith("0X")) &&
                trimmed.length > 2 &&
                trimmed.substring(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } ->
                trimmed.substring(2).toIntOrNull(16)
            else -> null
        }
        if (parsed == null || parsed < 0) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_CTYPE,
                detail = section,
                message = "Valor ctype inválido na seção [$section].",
            )
        }
        return parsed
    }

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
}
