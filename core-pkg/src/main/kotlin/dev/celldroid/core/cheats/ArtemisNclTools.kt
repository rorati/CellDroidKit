package dev.celldroid.core.cheats

import dev.celldroid.core.io.readBounded
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

data class ArtemisCodeLine(
    val opcodeOrType: String?,
    val addressHex: String,
    val valueHex: String,
    val rawComment: String? = null,
) {
    fun format(): String = buildString {
        if (!opcodeOrType.isNullOrEmpty()) {
            append(opcodeOrType)
            append(' ')
        }
        append(addressHex.uppercase())
        append(' ')
        append(valueHex.uppercase())
        if (!rawComment.isNullOrBlank()) {
            append(" ; ")
            append(rawComment.trim())
        }
    }
}

data class ArtemisCheatEntry(
    val name: String,
    val enabled: Boolean = false,
    val lines: List<ArtemisCodeLine>,
    val description: String? = null,
)

data class ArtemisNclDocument(
    val gameTitle: String,
    val titleId: String,
    val version: String,
    val cheats: List<ArtemisCheatEntry>,
)

data class NclValidationIssue(
    val lineNumber: Int,
    val message: String,
)

data class NclValidationReport(
    val valid: Boolean,
    val issues: List<NclValidationIssue>,
)

/**
 * Parser, validador, editor e formatador canônico de arquivos de trapaças Artemis `.ncl`.
 */
object ArtemisNclTools {
    private const val MAX_TEXT_BYTES = 4 * 1024 * 1024
    private val TITLE_ID_REGEX = Regex("^[A-Z]{4}[0-9]{5}$")
    private val HEX_TOKEN_REGEX = Regex("^[0-9A-Fa-f]{1,16}$")
    private val SECTION_REGEX = Regex("^\\[(.+?)\\]$")

    fun parse(text: String): Pair<ArtemisNclDocument, NclValidationReport> {
        require(text.length <= MAX_TEXT_BYTES && text.toByteArray().size <= MAX_TEXT_BYTES) { "Texto excede o limite de 4 MiB" }
        val issues = ArrayList<NclValidationIssue>()
        var gameTitle = ""
        var titleId = ""
        var version = "01.00"
        val cheats = ArrayList<ArtemisCheatEntry>()

        var currentName: String? = null
        var currentEnabled = false
        var currentDescription: String? = null
        val currentLines = ArrayList<ArtemisCodeLine>()

        fun flushCheat() {
            val name = currentName ?: return
            if (currentLines.isEmpty()) {
                issues += NclValidationIssue(0, "Código '$name' não possui linhas hexadecimais")
            }
            cheats += ArtemisCheatEntry(name, currentEnabled, currentLines.toList(), currentDescription)
            currentName = null
            currentEnabled = false
            currentDescription = null
            currentLines.clear()
        }

        text.lineSequence().forEachIndexed { idx, raw ->
            val lineNum = idx + 1
            val line = raw.trim()
            if (line.isEmpty()) return@forEachIndexed

            if (line.startsWith("#")) {
                val content = line.substring(1).trim()
                when {
                    content.startsWith("Game:", ignoreCase = true) ->
                        gameTitle = content.substringAfter(":").trim()
                    content.startsWith("TitleID:", ignoreCase = true) ->
                        titleId = content.substringAfter(":").trim().uppercase()
                    content.startsWith("Version:", ignoreCase = true) ->
                        version = content.substringAfter(":").trim()
                    content.startsWith("Enabled:", ignoreCase = true) && currentName != null ->
                        currentEnabled = content.substringAfter(":").trim().equals("true", ignoreCase = true) ||
                            content.substringAfter(":").trim() == "1"
                    content.startsWith("Note:", ignoreCase = true) && currentName != null ->
                        currentDescription = content.substringAfter(":").trim()
                }
                return@forEachIndexed
            }

            if (line.startsWith(";")) return@forEachIndexed

            val secMatch = SECTION_REGEX.matchEntire(line)
            if (secMatch != null) {
                flushCheat()
                currentName = secMatch.groupValues[1].trim()
                return@forEachIndexed
            }

            if (currentName == null) {
                when {
                    TITLE_ID_REGEX.matches(line.uppercase()) -> titleId = line.uppercase()
                    gameTitle.isEmpty() -> gameTitle = line
                    version == "01.00" && line.length <= 16 -> version = line
                }
                return@forEachIndexed
            }

            // Linha de código dentro de uma seção: `<addr> <value>` ou `<type> <addr> <value>` opcionalmente com `; comentário`
            val commentSplit = line.split(';', limit = 2)
            val codePart = commentSplit[0].trim()
            val comment = commentSplit.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
            if (codePart.equals("0", ignoreCase = true) || codePart.equals("1", ignoreCase = true)) {
                currentEnabled = codePart == "1"
                return@forEachIndexed
            }

            val tokens = codePart.split(Regex("\\s+")).filter { it.isNotEmpty() }
            when (tokens.size) {
                2 -> {
                    val addr = tokens[0]
                    val value = tokens[1]
                    if (!HEX_TOKEN_REGEX.matches(addr) || !HEX_TOKEN_REGEX.matches(value)) {
                        issues += NclValidationIssue(lineNum, "Tokens hexadecimais inválidos: $codePart")
                    } else {
                        currentLines += ArtemisCodeLine(null, addr.uppercase(), value.uppercase(), comment)
                    }
                }
                3 -> {
                    val op = tokens[0]
                    val addr = tokens[1]
                    val value = tokens[2]
                    if (!HEX_TOKEN_REGEX.matches(op) || !HEX_TOKEN_REGEX.matches(addr) || !HEX_TOKEN_REGEX.matches(value)) {
                        issues += NclValidationIssue(lineNum, "Tokens hexadecimais inválidos: $codePart")
                    } else {
                        currentLines += ArtemisCodeLine(op.uppercase(), addr.uppercase(), value.uppercase(), comment)
                    }
                }
                else -> {
                    issues += NclValidationIssue(lineNum, "Formato de linha Artemis inesperado: $codePart")
                }
            }
        }
        flushCheat()

        if (titleId.isNotEmpty() && !TITLE_ID_REGEX.matches(titleId)) {
            issues += NclValidationIssue(0, "Title ID fora do padrão esperado (AAAA00000): $titleId")
        }
        val doc = ArtemisNclDocument(gameTitle.ifEmpty { "Sem título" }, titleId, version, cheats)
        return doc to NclValidationReport(issues.isEmpty(), issues)
    }

    fun parseFile(file: File): Pair<ArtemisNclDocument, NclValidationReport> {
        if (!file.isFile) throw IOException("Arquivo .ncl não encontrado: ${file.name}")
        return parse(file.inputStream().use { it.readBounded(MAX_TEXT_BYTES).decodeToString() })
    }

    fun validate(doc: ArtemisNclDocument): NclValidationReport {
        val issues = ArrayList<NclValidationIssue>()
        if (doc.gameTitle.isBlank()) issues += NclValidationIssue(0, "Título do jogo ausente")
        if (doc.titleId.isNotBlank() && !TITLE_ID_REGEX.matches(doc.titleId.uppercase())) {
            issues += NclValidationIssue(0, "Title ID inválido: ${doc.titleId}")
        }
        val names = HashSet<String>()
        for ((idx, cheat) in doc.cheats.withIndex()) {
            if (cheat.name.isBlank()) issues += NclValidationIssue(idx + 1, "Código sem nome")
            if (!names.add(cheat.name.lowercase())) {
                issues += NclValidationIssue(idx + 1, "Nome de código duplicado: ${cheat.name}")
            }
            if (cheat.lines.isEmpty()) issues += NclValidationIssue(idx + 1, "Código '${cheat.name}' sem instruções")
            for (line in cheat.lines) {
                if (!HEX_TOKEN_REGEX.matches(line.addressHex) || !HEX_TOKEN_REGEX.matches(line.valueHex)) {
                    issues += NclValidationIssue(idx + 1, "Linha hexadecimal inválida em '${cheat.name}'")
                }
                if (line.opcodeOrType != null && !HEX_TOKEN_REGEX.matches(line.opcodeOrType)) {
                    issues += NclValidationIssue(idx + 1, "Código de tipo inválido em '${cheat.name}'")
                }
            }
        }
        return NclValidationReport(issues.isEmpty(), issues)
    }

    fun setCheatEnabled(doc: ArtemisNclDocument, cheatName: String, enabled: Boolean): ArtemisNclDocument =
        doc.copy(
            cheats = doc.cheats.map { c ->
                if (c.name.equals(cheatName, ignoreCase = true)) c.copy(enabled = enabled) else c
            },
        )

    fun addOrReplaceCheat(doc: ArtemisNclDocument, entry: ArtemisCheatEntry): ArtemisNclDocument {
        val idx = doc.cheats.indexOfFirst { it.name.equals(entry.name, ignoreCase = true) }
        val updated = doc.cheats.toMutableList()
        if (idx >= 0) updated[idx] = entry else updated += entry
        return doc.copy(cheats = updated)
    }

    fun removeCheat(doc: ArtemisNclDocument, cheatName: String): ArtemisNclDocument =
        doc.copy(cheats = doc.cheats.filterNot { it.name.equals(cheatName, ignoreCase = true) })

    fun format(doc: ArtemisNclDocument): String = buildString {
        appendLine("# Game: ${doc.gameTitle}")
        if (doc.titleId.isNotBlank()) appendLine("# TitleID: ${doc.titleId.uppercase()}")
        if (doc.version.isNotBlank()) appendLine("# Version: ${doc.version}")
        for (cheat in doc.cheats) {
            appendLine()
            appendLine("[${cheat.name}]")
            appendLine(if (cheat.enabled) "1" else "0")
            if (!cheat.description.isNullOrBlank()) {
                appendLine("# Note: ${cheat.description.trim()}")
            }
            for (line in cheat.lines) {
                appendLine(line.format())
            }
        }
    }

    fun writeAtomic(file: File, doc: ArtemisNclDocument) {
        val validation = validate(doc)
        require(validation.valid) {
            "Documento .ncl inválido: ${validation.issues.joinToString("; ") { it.message }}"
        }
        val dir = file.absoluteFile.parentFile ?: throw IOException("Pasta de saída inválida")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Não foi possível criar pasta de saída")
        val tmp = File(dir, ".${file.name}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(format(doc).toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                if (file.exists() && !file.delete()) throw IOException("Não foi possível substituir ${file.name}")
                if (!tmp.renameTo(file)) throw IOException("Não foi possível gravar ${file.name}")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
