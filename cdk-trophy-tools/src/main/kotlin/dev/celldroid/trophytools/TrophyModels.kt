package dev.celldroid.trophytools

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

enum class TrophyGrade(val code: String, val labelKey: String, val accentRgb: Int) {
    PLATINUM("P", "grade.platinum", 0x7EB8DA),
    GOLD("G", "grade.gold", 0xE0B44C),
    SILVER("S", "grade.silver", 0xB8C2CC),
    BRONZE("B", "grade.bronze", 0xC67D4E),
    ;

    companion object {
        fun fromCode(code: String?): TrophyGrade? = when (code?.trim()?.uppercase(Locale.ROOT)) {
            "P" -> PLATINUM
            "G" -> GOLD
            "S" -> SILVER
            "B" -> BRONZE
            else -> null
        }

        fun fromCodeOrBronze(code: String?): TrophyGrade = fromCode(code) ?: BRONZE
    }
}

/**
 * Catálogo de códigos de idioma de dois dígitos usados nos arquivos `TROP_XX.SFM`.
 */
object TrophyLanguageCatalog {
    const val DEFAULT_LANG_ID = "default"

    data class LanguageSpec(
        val code: String,
        val bcpTag: String,
        val labelKey: String,
    )

    val KNOWN_LANGUAGES: List<LanguageSpec> = listOf(
        LanguageSpec("00", "ja-JP", "lang.00"),
        LanguageSpec("01", "en-US", "lang.01"),
        LanguageSpec("02", "fr-FR", "lang.02"),
        LanguageSpec("03", "es-ES", "lang.03"),
        LanguageSpec("04", "de-DE", "lang.04"),
        LanguageSpec("05", "it-IT", "lang.05"),
        LanguageSpec("06", "nl-NL", "lang.06"),
        LanguageSpec("07", "pt-PT", "lang.07"),
        LanguageSpec("08", "ru-RU", "lang.08"),
        LanguageSpec("09", "ko-KR", "lang.09"),
        LanguageSpec("10", "zh-Hant", "lang.10"),
        LanguageSpec("11", "zh-Hans", "lang.11"),
        LanguageSpec("12", "fi-FI", "lang.12"),
        LanguageSpec("13", "sv-SE", "lang.13"),
        LanguageSpec("14", "da-DK", "lang.14"),
        LanguageSpec("15", "nb-NO", "lang.15"),
        LanguageSpec("16", "pl-PL", "lang.16"),
        LanguageSpec("17", "pt-BR", "lang.17"),
        LanguageSpec("18", "en-GB", "lang.18"),
        LanguageSpec("19", "tr-TR", "lang.19"),
        LanguageSpec("20", "es-419", "lang.20"),
    )

    val COMMON_ADDABLE_CODES: List<String> = listOf("17", "01", "03", "20", "02", "04", "05", "07", "00")

    private val byCode: Map<String, LanguageSpec> = KNOWN_LANGUAGES.associateBy { it.code }

    fun findByCode(code: String): LanguageSpec? = byCode[normalizeCode(code)]

    fun normalizeCode(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.equals(DEFAULT_LANG_ID, ignoreCase = true)) return DEFAULT_LANG_ID
        val num = trimmed.toIntOrNull()
        return if (num != null && num in 0..99) String.format(Locale.ROOT, "%02d", num) else trimmed
    }

    fun sfmEntryNameFor(code: String): String =
        if (code == DEFAULT_LANG_ID) "TROP.SFM" else "TROP_${normalizeCode(code)}.SFM"
}

data class TrophyLocalizedText(
    val name: String = "",
    val detail: String = "",
)

data class TrophyGroupDef(
    val id: Int,
    val defaultText: TrophyLocalizedText,
    val translations: Map<String, TrophyLocalizedText> = emptyMap(),
) {
    fun textFor(langId: String): TrophyLocalizedText =
        if (langId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
            defaultText
        } else {
            translations[langId] ?: defaultText
        }

    fun withText(langId: String, name: String, detail: String): TrophyGroupDef {
        val updated = TrophyLocalizedText(name = name, detail = detail)
        return if (langId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
            copy(defaultText = updated)
        } else {
            copy(translations = translations + (langId to updated))
        }
    }
}

/**
 * Definição de autoria de um troféu do projeto.
 * Não armazena nem manipula registros de desbloqueio, timestamps ou dados de conta.
 */
data class TrophyEntryDef(
    val id: Int,
    val grade: TrophyGrade,
    val hidden: Boolean,
    val groupId: Int = 0,
    val platinumLinkId: Int? = null,
    val defaultText: TrophyLocalizedText,
    val translations: Map<String, TrophyLocalizedText> = emptyMap(),
) {
    fun textFor(langId: String): TrophyLocalizedText =
        if (langId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
            defaultText
        } else {
            translations[langId] ?: defaultText
        }

    fun withText(langId: String, name: String, detail: String): TrophyEntryDef {
        val updated = TrophyLocalizedText(name = name, detail = detail)
        return if (langId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
            copy(defaultText = updated)
        } else {
            copy(translations = translations + (langId to updated))
        }
    }
}

data class TrpRawEntryMeta(
    val name: String,
    val offset: Long,
    val sizeBytes: Long,
    val tail16: ByteArray = ByteArray(16),
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is TrpRawEntryMeta &&
            name == other.name &&
            offset == other.offset &&
            sizeBytes == other.sizeBytes &&
            tail16.contentEquals(other.tail16))

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + offset.hashCode()
        result = 31 * result + sizeBytes.hashCode()
        result = 31 * result + tail16.contentHashCode()
        return result
    }
}

/**
 * Entrada binária preservada intacta (entradas desconhecidas, mídia extra ou configurações assinadas).
 * Suporta conteúdo em memória para entradas pequenas ou em arquivo de trabalho temporário para entradas grandes.
 */
class PreservedTrpEntry(
    val name: String,
    private val inMemoryBytes: ByteArray? = null,
    private val backingFile: File? = null,
    val sizeBytes: Long = backingFile?.length() ?: (inMemoryBytes?.size?.toLong() ?: 0L),
    val sha256Hex: String,
    val tail16: ByteArray = ByteArray(16),
    val opaqueSignedConfig: Boolean = false,
) {
    init {
        require((inMemoryBytes != null) xor (backingFile != null)) {
            "Entrada preservada requer bytes em memória ou arquivo de apoio"
        }
    }

    fun openStream(): InputStream =
        backingFile?.inputStream() ?: requireNotNull(inMemoryBytes).inputStream()

    fun readBytesBounded(maxBytes: Int = 16 * 1024 * 1024): ByteArray {
        require(sizeBytes <= maxBytes.toLong()) { "Entrada excede o limite em memória: $name" }
        return inMemoryBytes?.copyOf() ?: requireNotNull(backingFile).readBytes()
    }

    companion object {
        fun fromBytes(
            name: String,
            bytes: ByteArray,
            tail16: ByteArray = ByteArray(16),
            opaqueSignedConfig: Boolean = false,
        ): PreservedTrpEntry = PreservedTrpEntry(
            name = name,
            inMemoryBytes = bytes.copyOf(),
            sizeBytes = bytes.size.toLong(),
            sha256Hex = TrophyHashUtils.sha256Hex(bytes),
            tail16 = tail16.copyOf(16),
            opaqueSignedConfig = opaqueSignedConfig,
        )

        fun fromFile(
            name: String,
            file: File,
            tail16: ByteArray = ByteArray(16),
            opaqueSignedConfig: Boolean = false,
        ): PreservedTrpEntry = PreservedTrpEntry(
            name = name,
            backingFile = file,
            sizeBytes = file.length(),
            sha256Hex = TrophyHashUtils.sha256Hex(file),
            tail16 = tail16.copyOf(16),
            opaqueSignedConfig = opaqueSignedConfig,
        )
    }
}

data class EntryDigestSnapshot(
    val name: String,
    val sizeBytes: Long,
    val sha256Hex: String,
)

data class TrophyProject(
    val sourceName: String,
    val sourcePath: String? = null,
    val trpVersion: Int = 2,
    val trpDevFlags: Int = 0,
    val trpHeaderTail16: ByteArray = ByteArray(16),
    val sourceHeaderSha1Hex: String? = null,
    val sourceComputedSha1Hex: String? = null,
    val sourceSha1Valid: Boolean? = null,
    val sourceDeclaredSize: Long = 0L,
    val sourceActualSize: Long = 0L,
    val readOnlySignedConfig: Boolean = false,
    val padIdsToThreeDigits: Boolean = true,
    val confVersion: String = "1.1",
    val rootAttributes: Map<String, String> = emptyMap(),
    val unknownConfigElementsXml: List<String> = emptyList(),
    val unknownDefaultTropElementsXml: List<String> = emptyList(),
    val unknownLocalizedElementsXml: Map<String, List<String>> = emptyMap(),
    val hasSeparateDefaultTropSfm: Boolean = true,
    val npCommId: String = "NPWR00001_00",
    val trophySetVersion: String = "01.00",
    val parentalLevel: String? = null,
    val defaultTitle: TrophyLocalizedText = TrophyLocalizedText(),
    val languageTitles: Map<String, TrophyLocalizedText> = emptyMap(),
    val baseGroupExplicit: Boolean = false,
    val baseGroupText: TrophyLocalizedText = TrophyLocalizedText(),
    val baseGroupTranslations: Map<String, TrophyLocalizedText> = emptyMap(),
    val groups: List<TrophyGroupDef> = emptyList(),
    val trophies: List<TrophyEntryDef> = emptyList(),
    val icon0Bytes: ByteArray? = null,
    val groupIcons: Map<Int, ByteArray> = emptyMap(),
    val trophyIcons: Map<Int, ByteArray> = emptyMap(),
    val originalEntryOrder: List<String> = emptyList(),
    val knownEntryTails: Map<String, ByteArray> = emptyMap(),
    val preservedEntries: List<PreservedTrpEntry> = emptyList(),
    val baselineSnapshots: Map<String, EntryDigestSnapshot> = emptyMap(),
) {
    val availableLanguages: List<String>
        get() = buildSet {
            addAll(languageTitles.keys)
            groups.forEach { addAll(it.translations.keys) }
            trophies.forEach { addAll(it.translations.keys) }
            addAll(unknownLocalizedElementsXml.keys)
        }.sorted()

    val platinumCount: Int get() = trophies.count { it.grade == TrophyGrade.PLATINUM }
    val goldCount: Int get() = trophies.count { it.grade == TrophyGrade.GOLD }
    val silverCount: Int get() = trophies.count { it.grade == TrophyGrade.SILVER }
    val bronzeCount: Int get() = trophies.count { it.grade == TrophyGrade.BRONZE }
    val hiddenCount: Int get() = trophies.count { it.hidden }

    fun titleFor(langId: String): TrophyLocalizedText =
        if (langId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
            defaultTitle
        } else {
            languageTitles[langId] ?: defaultTitle
        }

    fun withTitle(langId: String, name: String, detail: String): TrophyProject {
        val updated = TrophyLocalizedText(name = name, detail = detail)
        return if (langId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
            copy(defaultTitle = updated)
        } else {
            copy(languageTitles = languageTitles + (langId to updated))
        }
    }

    fun ensureEditable(): TrophyProject {
        check(!readOnlySignedConfig) {
            "Configuração SFM assinada somente leitura: crie um projeto próprio ou abra um SFM em XML aberto"
        }
        return this
    }

    fun withMetadata(
        npCommId: String = this.npCommId,
        trophySetVersion: String = this.trophySetVersion,
        parentalLevel: String? = this.parentalLevel,
        padIdsToThreeDigits: Boolean = this.padIdsToThreeDigits,
    ): TrophyProject {
        ensureEditable()
        return copy(
            npCommId = npCommId.trim().uppercase(Locale.ROOT),
            trophySetVersion = trophySetVersion.trim(),
            parentalLevel = parentalLevel?.trim()?.takeIf { it.isNotEmpty() },
            padIdsToThreeDigits = padIdsToThreeDigits,
        )
    }

    fun withBaseGroup(
        explicit: Boolean,
        langId: String = TrophyLanguageCatalog.DEFAULT_LANG_ID,
        name: String = baseGroupText.name,
        detail: String = baseGroupText.detail,
    ): TrophyProject {
        ensureEditable()
        val updatedText = TrophyLocalizedText(name = name, detail = detail)
        return if (langId == TrophyLanguageCatalog.DEFAULT_LANG_ID) {
            copy(baseGroupExplicit = explicit, baseGroupText = updatedText)
        } else {
            copy(
                baseGroupExplicit = explicit,
                baseGroupTranslations = baseGroupTranslations + (TrophyLanguageCatalog.normalizeCode(langId) to updatedText),
            )
        }
    }

    fun addLanguage(langCode: String): TrophyProject {
        ensureEditable()
        val norm = TrophyLanguageCatalog.normalizeCode(langCode)
        require(norm != TrophyLanguageCatalog.DEFAULT_LANG_ID && norm.length == 2 && norm.all { it.isDigit() }) {
            "Código de idioma inválido: $langCode"
        }
        if (norm in availableLanguages) return this
        val nextLangTitles = languageTitles + (norm to defaultTitle)
        val nextBaseGroupTrans = if (baseGroupExplicit) {
            baseGroupTranslations + (norm to baseGroupText)
        } else {
            baseGroupTranslations
        }
        val nextGroups = groups.map { g ->
            g.copy(translations = g.translations + (norm to g.defaultText))
        }
        val nextTrophies = trophies.map { t ->
            t.copy(translations = t.translations + (norm to t.defaultText))
        }
        return copy(
            languageTitles = nextLangTitles,
            baseGroupTranslations = nextBaseGroupTrans,
            groups = nextGroups,
            trophies = nextTrophies,
        )
    }

    fun removeLanguage(langCode: String): TrophyProject {
        ensureEditable()
        val norm = TrophyLanguageCatalog.normalizeCode(langCode)
        require(norm != TrophyLanguageCatalog.DEFAULT_LANG_ID) {
            "O idioma padrão do projeto não pode ser removido"
        }
        return copy(
            languageTitles = languageTitles - norm,
            baseGroupTranslations = baseGroupTranslations - norm,
            groups = groups.map { it.copy(translations = it.translations - norm) },
            trophies = trophies.map { it.copy(translations = it.translations - norm) },
            unknownLocalizedElementsXml = unknownLocalizedElementsXml - norm,
        )
    }

    fun nextAvailableGroupId(): Int {
        val used = groups.mapTo(HashSet()) { it.id }
        for (candidate in 1..TrophyValidationAndDiff.MAX_GROUP_ID) {
            if (candidate !in used) return candidate
        }
        throw IllegalStateException("Limite máximo de grupos atingido (${TrophyValidationAndDiff.MAX_GROUP_ID})")
    }

    fun addGroup(
        name: String,
        detail: String = "",
        requestedId: Int? = null,
    ): TrophyProject {
        ensureEditable()
        val gid = requestedId ?: nextAvailableGroupId()
        require(gid in 1..TrophyValidationAndDiff.MAX_GROUP_ID) {
            "Identificador de grupo fora da faixa 1..${TrophyValidationAndDiff.MAX_GROUP_ID}: $gid"
        }
        require(groups.none { it.id == gid }) { "Já existe um grupo com ID $gid" }
        val baseText = TrophyLocalizedText(name = name.trim(), detail = detail.trim())
        require(baseText.name.isNotBlank()) { "Informe o nome do grupo" }
        val activeLangs = availableLanguages
        val trans = activeLangs.associateWith { baseText }
        val newGroup = TrophyGroupDef(id = gid, defaultText = baseText, translations = trans)
        val banner = groupIcons[gid] ?: PngTools.generateBannerPng(320, 176, 0x3D6B58)
        return copy(
            groups = groups + newGroup,
            groupIcons = groupIcons + (gid to banner),
        )
    }

    fun updateGroup(
        groupId: Int,
        langId: String,
        name: String,
        detail: String,
    ): TrophyProject {
        ensureEditable()
        if (groupId == 0) {
            return withBaseGroup(explicit = true, langId = langId, name = name, detail = detail)
        }
        require(groups.any { it.id == groupId }) { "Grupo não encontrado: $groupId" }
        val normLang = TrophyLanguageCatalog.normalizeCode(langId)
        return copy(
            groups = groups.map { g ->
                if (g.id == groupId) g.withText(normLang, name, detail) else g
            },
        )
    }

    fun moveGroup(groupId: Int, delta: Int): TrophyProject {
        ensureEditable()
        val idx = groups.indexOfFirst { it.id == groupId }
        if (idx < 0) return this
        val target = (idx + delta).coerceIn(0, groups.lastIndex)
        if (target == idx) return this
        val mutable = groups.toMutableList()
        val item = mutable.removeAt(idx)
        mutable.add(target, item)
        return copy(groups = mutable)
    }

    fun removeGroup(groupId: Int, reassignTrophiesToBase: Boolean = false): TrophyProject {
        ensureEditable()
        require(groupId > 0 && groups.any { it.id == groupId }) { "Grupo não encontrado: $groupId" }
        val referencing = trophies.count { it.groupId == groupId }
        if (referencing > 0 && !reassignTrophiesToBase) {
            throw IllegalStateException("O grupo $groupId é referenciado por $referencing troféu(s)")
        }
        val updatedTrophies = if (referencing > 0) {
            trophies.map { t -> if (t.groupId == groupId) t.copy(groupId = 0) else t }
        } else {
            trophies
        }
        return copy(
            groups = groups.filterNot { it.id == groupId },
            groupIcons = groupIcons - groupId,
            trophies = updatedTrophies,
        )
    }

    fun nextAvailableTrophyId(): Int {
        val used = trophies.mapTo(HashSet()) { it.id }
        for (candidate in 0..TrophyValidationAndDiff.MAX_TROPHY_ID) {
            if (candidate !in used) return candidate
        }
        throw IllegalStateException("Limite máximo de troféus atingido (${TrophyValidationAndDiff.MAX_TROPHY_ID + 1})")
    }

    fun addTrophy(
        name: String,
        detail: String = "",
        grade: TrophyGrade = TrophyGrade.BRONZE,
        hidden: Boolean = false,
        groupId: Int = 0,
        requestedId: Int? = null,
        linkToPlatinum: Boolean = false,
    ): TrophyProject {
        ensureEditable()
        require(trophies.size <= TrophyValidationAndDiff.MAX_TROPHY_ID) {
            "Limite de ${TrophyValidationAndDiff.MAX_TROPHY_ID + 1} troféus atingido"
        }
        val tid = requestedId ?: nextAvailableTrophyId()
        require(tid in 0..TrophyValidationAndDiff.MAX_TROPHY_ID) {
            "ID de troféu fora da faixa 0..${TrophyValidationAndDiff.MAX_TROPHY_ID}: $tid"
        }
        require(trophies.none { it.id == tid }) { "Já existe um troféu com ID $tid" }
        require(groupId == 0 || groups.any { it.id == groupId }) {
            "Grupo de destino inexistente: $groupId"
        }
        if (grade == TrophyGrade.PLATINUM) {
            require(platinumCount == 0) { "O projeto já possui um troféu de Platina" }
        }
        val baseText = TrophyLocalizedText(name = name.trim(), detail = detail.trim())
        require(baseText.name.isNotBlank()) { "Informe o título do troféu" }
        val platId = if (linkToPlatinum && grade != TrophyGrade.PLATINUM) {
            trophies.firstOrNull { it.grade == TrophyGrade.PLATINUM }?.id
        } else {
            null
        }
        val trans = availableLanguages.associateWith { baseText }
        val entry = TrophyEntryDef(
            id = tid,
            grade = grade,
            hidden = hidden,
            groupId = groupId,
            platinumLinkId = platId,
            defaultText = baseText,
            translations = trans,
        )
        val icon = trophyIcons[tid] ?: PngTools.generateTrophyIconPng(240, 240, grade.accentRgb)
        return copy(
            trophies = trophies + entry,
            trophyIcons = trophyIcons + (tid to icon),
        )
    }

    fun updateTrophyAt(
        index: Int,
        id: Int? = null,
        grade: TrophyGrade? = null,
        hidden: Boolean? = null,
        groupId: Int? = null,
        platinumLinkId: Int? = trophies.getOrNull(index)?.platinumLinkId,
        langId: String = TrophyLanguageCatalog.DEFAULT_LANG_ID,
        name: String? = null,
        detail: String? = null,
    ): TrophyProject {
        ensureEditable()
        require(index in trophies.indices) { "Índice de troféu inválido: $index" }
        val current = trophies[index]
        val nextId = id ?: current.id
        require(nextId in 0..TrophyValidationAndDiff.MAX_TROPHY_ID) {
            "ID de troféu fora da faixa 0..${TrophyValidationAndDiff.MAX_TROPHY_ID}: $nextId"
        }
        val nextGroupId = groupId ?: current.groupId
        require(nextGroupId == 0 || groups.any { it.id == nextGroupId }) {
            "Referência a grupo inexistente: $nextGroupId"
        }
        val nextGrade = grade ?: current.grade
        val normLang = TrophyLanguageCatalog.normalizeCode(langId)
        val currentText = current.textFor(normLang)
        val updatedWithText = if (name != null || detail != null) {
            current.withText(normLang, name ?: currentText.name, detail ?: currentText.detail)
        } else {
            current
        }
        val updatedEntry = updatedWithText.copy(
            id = nextId,
            grade = nextGrade,
            hidden = hidden ?: current.hidden,
            groupId = nextGroupId,
            platinumLinkId = if (nextGrade == TrophyGrade.PLATINUM) null else platinumLinkId,
        )
        val nextList = trophies.toMutableList().also { it[index] = updatedEntry }
        val nextIcons = LinkedHashMap(trophyIcons)
        if (nextId != current.id) {
            val currentIcon = trophyIcons[current.id]
            val oldIdStillUsed = nextList.any { it.id == current.id }
            if (!oldIdStillUsed) {
                nextIcons.remove(current.id)
            }
            if (currentIcon != null && nextId !in nextIcons) {
                nextIcons[nextId] = currentIcon
            }
        }
        if (nextId !in nextIcons) {
            nextIcons[nextId] = PngTools.generateTrophyIconPng(240, 240, nextGrade.accentRgb)
        }
        return copy(
            trophies = nextList,
            trophyIcons = nextIcons,
        )
    }

    fun moveTrophy(index: Int, delta: Int, renumberIds: Boolean = true): TrophyProject {
        ensureEditable()
        if (index !in trophies.indices) return this
        val target = (index + delta).coerceIn(0, trophies.lastIndex)
        if (target == index) return this
        val perIndexIcons = trophies.map { t ->
            trophyIcons[t.id] ?: PngTools.generateTrophyIconPng(240, 240, t.grade.accentRgb)
        }.toMutableList()
        val mutable = trophies.toMutableList()
        val movedEntry = mutable.removeAt(index)
        val movedIcon = perIndexIcons.removeAt(index)
        mutable.add(target, movedEntry)
        perIndexIcons.add(target, movedIcon)
        return if (renumberIds) {
            applyContiguousIds(mutable, perIndexIcons)
        } else {
            copy(trophies = mutable)
        }
    }

    fun removeTrophyAt(index: Int, renumberIds: Boolean = true): TrophyProject {
        ensureEditable()
        require(index in trophies.indices) { "Índice de troféu inválido: $index" }
        require(trophies.size > 1) { "O projeto deve manter pelo menos um troféu" }
        val removed = trophies[index]
        val remainingEntries = trophies.filterIndexed { idx, _ -> idx != index }
        if (renumberIds) {
            val remainingIcons = trophies.mapIndexedNotNull { idx, t ->
                if (idx == index) null
                else (trophyIcons[t.id] ?: PngTools.generateTrophyIconPng(240, 240, t.grade.accentRgb))
            }
            return applyContiguousIds(remainingEntries, remainingIcons)
        }
        val stillUsesId = remainingEntries.any { it.id == removed.id }
        val nextIcons = if (stillUsesId) trophyIcons else (trophyIcons - removed.id)
        val cleanedEntries = remainingEntries.map { t ->
            if (t.platinumLinkId == removed.id && remainingEntries.none { it.id == removed.id && it.grade == TrophyGrade.PLATINUM }) {
                t.copy(platinumLinkId = null)
            } else {
                t
            }
        }
        return copy(
            trophies = cleanedEntries,
            trophyIcons = nextIcons,
        )
    }

    fun renumberTrophiesContiguous(): TrophyProject {
        ensureEditable()
        if (trophies.isEmpty()) return this
        val iconsByOrder = trophies.map { t ->
            trophyIcons[t.id] ?: PngTools.generateTrophyIconPng(240, 240, t.grade.accentRgb)
        }
        return applyContiguousIds(trophies, iconsByOrder)
    }

    private fun applyContiguousIds(
        orderedEntries: List<TrophyEntryDef>,
        orderedIcons: List<ByteArray>,
    ): TrophyProject {
        val singlePlatinumNewId = orderedEntries
            .mapIndexedNotNull { idx, t -> if (t.grade == TrophyGrade.PLATINUM) idx else null }
            .singleOrNull()
        val oldToFirstNew = LinkedHashMap<Int, Int>()
        orderedEntries.forEachIndexed { idx, t -> oldToFirstNew.putIfAbsent(t.id, idx) }

        val nextEntries = orderedEntries.mapIndexed { newId, t ->
            val nextPid = when {
                t.grade == TrophyGrade.PLATINUM -> null
                t.platinumLinkId == null -> null
                t.platinumLinkId < 0 -> t.platinumLinkId
                singlePlatinumNewId != null -> singlePlatinumNewId
                else -> oldToFirstNew[t.platinumLinkId]
            }
            t.copy(id = newId, platinumLinkId = nextPid)
        }
        val nextIcons = LinkedHashMap<Int, ByteArray>(orderedEntries.size)
        orderedIcons.forEachIndexed { newId, bytes ->
            nextIcons[newId] = bytes
        }
        return copy(
            trophies = nextEntries,
            trophyIcons = nextIcons,
        )
    }

    fun withIcon0(pngBytes: ByteArray): TrophyProject {
        val check = PngTools.validate(pngBytes)
        require(check.valid) { "PNG inválido para ICON0.PNG: ${check.errorCode}" }
        return copy(icon0Bytes = pngBytes.copyOf())
    }

    fun withGroupIcon(groupId: Int, pngBytes: ByteArray): TrophyProject {
        if (groupId <= 0) return withIcon0(pngBytes)
        require(groups.any { it.id == groupId } || (readOnlySignedConfig && groupId in groupIcons)) {
            "Grupo não encontrado para ícone: $groupId"
        }
        val check = PngTools.validate(pngBytes)
        require(check.valid) { "PNG inválido para ${groupIconEntryName(groupId)}: ${check.errorCode}" }
        return copy(groupIcons = groupIcons + (groupId to pngBytes.copyOf()))
    }

    fun withTrophyIcon(trophyId: Int, pngBytes: ByteArray): TrophyProject {
        require(trophies.any { it.id == trophyId } || (readOnlySignedConfig && trophyId in trophyIcons)) {
            "Troféu não encontrado para ícone: $trophyId"
        }
        val check = PngTools.validate(pngBytes)
        require(check.valid) { "PNG inválido para ${trophyIconEntryName(trophyId)}: ${check.errorCode}" }
        return copy(trophyIcons = trophyIcons + (trophyId to pngBytes.copyOf()))
    }

    companion object {
        fun formatThreeDigits(id: Int): String =
            if (id in 0..999) String.format(Locale.ROOT, "%03d", id) else id.toString()

        fun trophyIconEntryName(id: Int): String = "TROP${formatThreeDigits(id)}.PNG"

        fun groupIconEntryName(groupId: Int): String =
            if (groupId <= 0) "ICON0.PNG" else "GR${formatThreeDigits(groupId)}.PNG"

        fun createBlankOwnProject(
            titleName: String,
            titleDetail: String,
            firstTrophyName: String,
            firstTrophyDetail: String,
        ): TrophyProject {
            val icon0 = PngTools.generateBannerPng(320, 176, 0x2B5B84)
            val trop000 = PngTools.generateTrophyIconPng(240, 240, TrophyGrade.BRONZE.accentRgb)
            val title = TrophyLocalizedText(name = titleName, detail = titleDetail)
            val first = TrophyEntryDef(
                id = 0,
                grade = TrophyGrade.BRONZE,
                hidden = false,
                groupId = 0,
                defaultText = TrophyLocalizedText(name = firstTrophyName, detail = firstTrophyDetail),
            )
            return TrophyProject(
                sourceName = "TROPHY.TRP",
                trpVersion = 2,
                hasSeparateDefaultTropSfm = true,
                padIdsToThreeDigits = true,
                npCommId = "NPWR00001_00",
                trophySetVersion = "01.00",
                defaultTitle = title,
                trophies = listOf(first),
                icon0Bytes = icon0,
                trophyIcons = mapOf(0 to trop000),
            )
        }
    }
}

class TrophyAccountFileForbiddenException(message: String) : SecurityException(message)

object TrophyHashUtils {
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().toHexLower()
    }

    fun sha1Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).toHexLower()

    fun ByteArray.toHexLower(): String = buildString(size * 2) {
        for (b in this@toHexLower) {
            val v = b.toInt() and 0xFF
            append(HEX_DIGITS[v ushr 4])
            append(HEX_DIGITS[v and 0x0F])
        }
    }

    private const val HEX_DIGITS = "0123456789abcdef"
}
