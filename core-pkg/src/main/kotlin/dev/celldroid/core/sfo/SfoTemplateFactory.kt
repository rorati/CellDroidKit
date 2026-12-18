package dev.celldroid.core.sfo

import dev.celldroid.core.project.ContentIdGenerator

enum class SfoPresetKind(
    val displayName: String,
    val category: String,
    val bootable: Int,
    val defaultResolution: Int,
    val defaultSoundFormat: Int,
    val defaultAttribute: Int,
    val defaultParentalLevel: Int,
    val defaultSystemVersion: String = SfoTemplateFactory.DEFAULT_SYSTEM_VERSION,
) {
    HOMEBREW_APP("Aplicativo / Homebrew", "HG", bootable = 1, defaultResolution = 63, defaultSoundFormat = 279, defaultAttribute = 0, defaultParentalLevel = 1),
    GAME_DISC("Jogo em Disco", "DG", bootable = 1, defaultResolution = 63, defaultSoundFormat = 279, defaultAttribute = 0x25, defaultParentalLevel = 1),
    GAME_DATA_UPDATE("Dados / Atualização", "GD", bootable = 0, defaultResolution = 63, defaultSoundFormat = 279, defaultAttribute = 0, defaultParentalLevel = 0),
    CLASSIC_CON2("Clássico Console 2", "2P", bootable = 1, defaultResolution = 63, defaultSoundFormat = 1, defaultAttribute = 0x27, defaultParentalLevel = 3, defaultSystemVersion = "03.4000"),
    CLASSIC_CON1("Clássico Console 1", "1P", bootable = 1, defaultResolution = 63, defaultSoundFormat = 1, defaultAttribute = 0, defaultParentalLevel = 1),
    PORTABLE_MINIS("Portátil / Mini Jogo", "MN", bootable = 1, defaultResolution = 63, defaultSoundFormat = 1, defaultAttribute = 0, defaultParentalLevel = 1),
    PORTABLE_REMASTER("Portátil Remaster", "PE", bootable = 1, defaultResolution = 63, defaultSoundFormat = 1, defaultAttribute = 0x27, defaultParentalLevel = 3, defaultSystemVersion = "03.4000"),
    MENU_WEB_LINK("Atalho Web / Menu", "WT", bootable = 0, defaultResolution = 63, defaultSoundFormat = 279, defaultAttribute = 0, defaultParentalLevel = 0),
    VIDEO_MEDIA("Aplicativo de Vídeo", "AV", bootable = 1, defaultResolution = 63, defaultSoundFormat = 279, defaultAttribute = 0, defaultParentalLevel = 0),
}

/**
 * Cria documentos `PARAM.SFO` válidos do zero (chaves e tamanhos reservados usuais), prontos
 * para [SfoWriter.write] ou para empacotar como entrada virtual.
 */
object SfoTemplateFactory {
    const val DEFAULT_SYSTEM_VERSION = "03.5500"
    const val MAX_TITLE_BYTES = 127

    fun createPreset(
        kind: SfoPresetKind,
        title: String,
        titleId: String,
        appVer: String = "01.00",
        version: String = "01.00",
        systemVersion: String = kind.defaultSystemVersion,
        resolution: Int = kind.defaultResolution,
        soundFormat: Int = kind.defaultSoundFormat,
        attribute: Int = kind.defaultAttribute,
        parentalLevel: Int = kind.defaultParentalLevel,
    ): SfoDocument {
        val checkedSystemVer = checkSystemVersion(systemVersion)
        val entries = buildList {
            add(SfoEntry.string("APP_VER", checkVersion(appVer, "APP_VER"), 8))
            add(SfoEntry.int32("ATTRIBUTE", attribute))
            add(SfoEntry.int32("BOOTABLE", kind.bootable))
            add(SfoEntry.string("CATEGORY", checkCategory(kind.category), 4))
            if (kind != SfoPresetKind.CLASSIC_CON2 && kind != SfoPresetKind.PORTABLE_REMASTER) {
                add(SfoEntry.string("LICENSE", "", 512))
            }
            add(SfoEntry.int32("PARENTAL_LEVEL", parentalLevel))
            add(SfoEntry.string("PS3_SYSTEM_VER", checkedSystemVer, 8))
            add(SfoEntry.int32("RESOLUTION", resolution))
            add(SfoEntry.int32("SOUND_FORMAT", soundFormat))
            add(SfoEntry.string("TITLE", checkTitle(title), 128))
            add(SfoEntry.string("TITLE_ID", ContentIdGenerator.sanitizeTitleId(titleId), 16))
            add(SfoEntry.string("VERSION", checkVersion(version, "VERSION"), 8))
        }
        return SfoDocument(entries)
    }

    /** Aplicativo instalável (categoria padrão `HG`). [titleId] é saneado para 9 caracteres `[A-Z0-9]`. */
    fun homebrewApp(
        title: String,
        titleId: String,
        appVer: String = "01.00",
        version: String = "01.00",
        category: String = "HG",
        parentalLevel: Int = 1,
        bootable: Int = 1,
        resolution: Int = 63,
        soundFormat: Int = 279,
        attribute: Int = 0,
        systemVersion: String = DEFAULT_SYSTEM_VERSION,
    ): SfoDocument = SfoDocument(
        listOf(
            SfoEntry.string("APP_VER", checkVersion(appVer, "APP_VER"), 8),
            SfoEntry.int32("ATTRIBUTE", attribute),
            SfoEntry.int32("BOOTABLE", bootable),
            SfoEntry.string("CATEGORY", checkCategory(category), 4),
            SfoEntry.string("LICENSE", "", 512),
            SfoEntry.int32("PARENTAL_LEVEL", parentalLevel),
            SfoEntry.string("PS3_SYSTEM_VER", checkSystemVersion(systemVersion), 8),
            SfoEntry.int32("RESOLUTION", resolution),
            SfoEntry.int32("SOUND_FORMAT", soundFormat),
            SfoEntry.string("TITLE", checkTitle(title), 128),
            SfoEntry.string("TITLE_ID", ContentIdGenerator.sanitizeTitleId(titleId), 16),
            SfoEntry.string("VERSION", checkVersion(version, "VERSION"), 8),
        ),
    )

    /** Dados de jogo / atualização (categoria `GD`, não inicializável). */
    fun gameData(
        title: String,
        titleId: String,
        appVer: String = "01.00",
        version: String = "01.00",
    ): SfoDocument = SfoDocument(
        listOf(
            SfoEntry.string("APP_VER", checkVersion(appVer, "APP_VER"), 8),
            SfoEntry.int32("ATTRIBUTE", 0),
            SfoEntry.int32("BOOTABLE", 0),
            SfoEntry.string("CATEGORY", "GD", 4),
            SfoEntry.int32("PARENTAL_LEVEL", 0),
            SfoEntry.string("PS3_SYSTEM_VER", DEFAULT_SYSTEM_VERSION, 8),
            SfoEntry.int32("RESOLUTION", 63),
            SfoEntry.int32("SOUND_FORMAT", 279),
            SfoEntry.string("TITLE", checkTitle(title), 128),
            SfoEntry.string("TITLE_ID", ContentIdGenerator.sanitizeTitleId(titleId), 16),
            SfoEntry.string("VERSION", checkVersion(version, "VERSION"), 8),
        ),
    )

    /** Documento livre a partir de [entries] (chaves duplicadas são rejeitadas). */
    fun custom(entries: List<SfoEntry>): SfoDocument {
        require(entries.isNotEmpty()) { "O PARAM.SFO precisa de ao menos uma entrada" }
        return SfoDocument(entries)
    }

    /** Atalho: documento + bytes serializados. */
    fun homebrewAppBytes(title: String, titleId: String, appVer: String = "01.00"): ByteArray =
        SfoWriter.write(homebrewApp(title, titleId, appVer))

    private val VERSION = Regex("^[0-9]{2}\\.[0-9]{2}$")
    private val SYS_VERSION = Regex("^[0-9]{2}\\.[0-9]{4}$")
    private val CATEGORY = Regex("^[A-Z0-9]{2}$")

    private fun checkVersion(v: String, key: String): String {
        require(VERSION.matches(v)) { "$key deve seguir o formato 00.00 (recebido \"$v\")" }
        return v
    }

    private fun checkSystemVersion(v: String): String {
        require(SYS_VERSION.matches(v)) { "A versão do sistema deve seguir o formato 00.0000 (recebido \"$v\")" }
        return v
    }

    private fun checkCategory(c: String): String {
        require(CATEGORY.matches(c)) { "Categoria deve ter 2 caracteres [A-Z0-9] (recebido \"$c\")" }
        return c
    }

    private fun checkTitle(title: String): String {
        val t = title.trim()
        require(t.isNotEmpty()) { "O título não pode ser vazio" }
        require(t.toByteArray(Charsets.UTF_8).size <= MAX_TITLE_BYTES) { "O título excede $MAX_TITLE_BYTES bytes" }
        return t
    }
}

/** Transformações não-destrutivas em [SfoDocument] (equivalentes limpas aos utilitários de patch de SFO). */
object SfoPatchTransforms {
    private val SYS_VER = Regex("^[0-9]{2}\\.[0-9]{4}$")
    private val CAT_RE = Regex("^[A-Z0-9]{2}$")

    fun isValidSystemVersion(version: String): Boolean = SYS_VER.matches(version.trim())

    /**
     * Limita a versão mínima exigida do sistema (padrão `03.4000`) sem nunca aumentá-la acima do valor já
     * gravado, evitando edição manual para firmware amplo.
     */
    fun clampMinSystemVersion(doc: SfoDocument, maxSystemVersion: String = "03.4000"): SfoDocument {
        val cleanTarget = maxSystemVersion.trim()
        require(SYS_VER.matches(cleanTarget)) { "Versão de sistema inválida: $maxSystemVersion" }
        val current = doc.systemVer?.trim()
        if (current != null && SYS_VER.matches(current) && current <= cleanTarget) {
            return doc
        }
        return doc.with(SfoEntry.string("PS3_SYSTEM_VER", cleanTarget, 8))
    }

    /** Altera `CATEGORY` (2 chars `[A-Z0-9]`), preservando `maxLength` mínimo 4. */
    fun overrideCategory(doc: SfoDocument, category: String): SfoDocument {
        val clean = category.trim().uppercase()
        require(CAT_RE.matches(clean)) { "Categoria inválida: $category" }
        return doc.with(SfoEntry.string("CATEGORY", clean, 4))
    }
}

/** Formatação textual legível de um [SfoDocument] (equivalente limpo ao `sfoprint`). */
object SfoFormatter {
    fun toReadableReport(doc: SfoDocument): String = buildString {
        appendLine("PARAM.SFO (${doc.entries.size} entradas, formato 0x${doc.formatVersion.toString(16)})")
        doc.entries.sortedBy { it.key }.forEach { entry ->
            val label = SfoCatalog.keyLabel(entry.key)
            val valText = when {
                entry.key == "CATEGORY" -> {
                    val v = entry.stringValue.orEmpty()
                    "$v (${SfoCatalog.categoryLabel(v)})"
                }
                entry.isString -> entry.stringValue.orEmpty()
                entry.isInt -> {
                    val v = entry.intValue ?: 0
                    "$v (0x${v.toUInt().toString(16)})"
                }
                else -> "${entry.length} bytes"
            }
            appendLine("${entry.key} [$label] = $valText")
        }
    }.trimEnd()
}
