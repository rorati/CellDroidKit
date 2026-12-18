package dev.celldroid.core.format

import dev.celldroid.core.service.PkgInspection

/** Categoria funcional simplificada do pacote para exibição ao usuário. */
enum class PkgSemanticType {
    GAME,
    HOMEBREW_APP,
    UPDATE,
    DLC_EXTRA,
    THEME,
    AVATAR,
    SAVE_DATA,
    LICENSE,
    UNKNOWN,
}

/** Plataforma de destino deduzida a partir da categoria e do tipo de conteúdo. */
enum class PkgContentPlatform {
    CONSOLE_3,
    CLASSIC_2,
    CLASSIC_1,
    PORTABLE,
    PORTABLE_MINIS,
    PORTABLE_REMASTER,
    UNKNOWN,
}

/** Região deduzida do Content ID / Title ID. */
enum class PkgRegion {
    US,
    EU,
    JP,
    ASIA,
    KOREA,
    FREE_HOMEBREW,
    UNKNOWN,
}

/** Necessidade de ativação por licença externa. */
enum class PkgLicenseRequirement {
    FREE,
    REQUIRES_RAP_RIF,
    IS_LICENSE_PKG,
    UNKNOWN,
}

/** Local de instalação no armazenamento do console em termos simples. */
enum class PkgInstallDestination {
    GAME_HDD,
    UPDATE_PATCH_HDD,
    DLC_GAMEDATA_HDD,
    THEME_HDD,
    AVATAR_HDD,
    SAVE_HDD,
    EXDATA_LICENSE,
    CUSTOM_HDD_PATH,
    UNKNOWN,
}

data class PkgClassification(
    val type: PkgSemanticType,
    val platform: PkgContentPlatform,
    val region: PkgRegion,
    val licenseRequirement: PkgLicenseRequirement,
    val installDestination: PkgInstallDestination,
    val isCustomInstaller: Boolean,
)

/**
 * Classifica um [PkgInspection] em O(1) usando apenas cabeçalho, metadados TLV, `PARAM.SFO` e
 * a tabela de caminhos já carregada na memória (sem ler os dados do pacote).
 */
object PkgContentClassifier {
    private val RETAIL_TITLE_ID_REGEX = Regex("""^(B[LC]|NP|S[LC]|U[LC])([UEJAHK])[A-Z][0-9]{5}$""")
    private val HOMEBREW_TITLE_PREFIXES = listOf("TEST", "LOAD", "HOME", "BREW", "PKGS", "WMM0", "MANAG", "IRIS", "MULT")
    private val KNOWN_HOMEBREW_TITLE_IDS = setOf("BLES80616", "BLES80608", "PSPM66820", "PSPC66820", "LOADWMMOD", "TEST0PAD1")
    private val LAUNCHER_TITLE_IDS = setOf("PSPM66820", "PSPC66820")
    private val APP_CATEGORIES = setOf("AV", "AM", "AP", "AT", "CB", "AS", "HM", "SF")

    fun classify(inspection: PkgInspection): PkgClassification {
        val header = inspection.header
        val sfo = inspection.sfo
        val cid = header.contentId.trim().uppercase()
        val category = sfo?.category?.trim()?.uppercase()
        val titleId = sfo?.titleId?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
            ?: extractTitleIdLoose(cid)
        val appVer = sfo?.appVer?.trim()?.takeIf { it.isNotEmpty() }
        val contentType = inspection.contentType
        val pkgType = inspection.packageType
        val drmType = inspection.drmType
        val isCustom = contentType == 0x09 || inspection.isCustomPath
        val homebrewId = isHomebrewIdentifier(cid, titleId)

        val (type, platform, destination) = deduceTypeAndPlatform(
            isCustom = isCustom,
            contentType = contentType,
            packageType = pkgType,
            category = category,
            appVer = appVer,
            titleId = titleId,
            homebrewId = homebrewId,
            inspection = inspection,
        )

        val licenseReq = when {
            contentType == 0x0B -> PkgLicenseRequirement.IS_LICENSE_PKG
            drmType == 1 || drmType == 2 -> PkgLicenseRequirement.REQUIRES_RAP_RIF
            drmType == 3 || drmType == 0x0D || drmType == 0x0E || isCustom -> PkgLicenseRequirement.FREE
            else -> PkgLicenseRequirement.UNKNOWN
        }

        val region = deduceRegion(
            cid = cid,
            titleId = titleId,
            isCustom = isCustom,
            type = type,
            drmType = drmType,
            homebrewId = homebrewId,
        )

        return PkgClassification(
            type = type,
            platform = platform,
            region = region,
            licenseRequirement = licenseReq,
            installDestination = destination,
            isCustomInstaller = isCustom,
        )
    }

    private fun deduceTypeAndPlatform(
        isCustom: Boolean,
        contentType: Int?,
        packageType: Int?,
        category: String?,
        appVer: String?,
        titleId: String?,
        homebrewId: Boolean,
        inspection: PkgInspection,
    ): Triple<PkgSemanticType, PkgContentPlatform, PkgInstallDestination> {
        if (contentType == 0x0B) {
            return Triple(PkgSemanticType.LICENSE, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.EXDATA_LICENSE)
        }
        if (isCustom) {
            val filePaths = inspection.items.asSequence().filter { !it.isDirectory }.map { it.path.lowercase() }.toList()
            val themeVisualExts = setOf("png", "jpg", "jpeg", "dds", "rco", "css", "bmp")
            val hasP3tOrThemeDir = filePaths.any {
                it.endsWith(".p3t") ||
                    it.startsWith("dev_hdd0/theme/") ||
                    it.contains("/wm_res/") ||
                    it.contains("/wm_icons/")
            } || (filePaths.isNotEmpty() && filePaths.all { it.substringAfterLast('.', "") in themeVisualExts })
            val hasLicenseFiles = filePaths.any { it.contains("/exdata/") && (it.endsWith(".rap") || it.endsWith(".rif") || it.endsWith(".edat")) }
            val hasPluginOrInstallerFiles = filePaths.any {
                it.endsWith(".sprx") || it.endsWith(".self") || it.contains("boot_plugins") || it.contains("updatelist") || it.startsWith("dev_hdd0/game/")
            }
            val inferredType = when {
                hasP3tOrThemeDir -> PkgSemanticType.THEME
                hasLicenseFiles -> PkgSemanticType.LICENSE
                hasPluginOrInstallerFiles -> PkgSemanticType.HOMEBREW_APP
                else -> PkgSemanticType.UNKNOWN
            }
            return Triple(inferredType, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.CUSTOM_HDD_PATH)
        }
        if (contentType == 0x0D) {
            return Triple(PkgSemanticType.THEME, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.THEME_HDD)
        }
        if (contentType == 0x10) {
            return Triple(PkgSemanticType.AVATAR, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.AVATAR_HDD)
        }
        if (category == "WT") {
            return Triple(PkgSemanticType.THEME, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.THEME_HDD)
        }
        if (category == "SD") {
            return Triple(PkgSemanticType.SAVE_DATA, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.SAVE_HDD)
        }
        if (category == "1P" || contentType == 0x06) {
            return Triple(PkgSemanticType.GAME, PkgContentPlatform.CLASSIC_1, PkgInstallDestination.GAME_HDD)
        }
        if (category == "2P" || category == "2G" || contentType == 0x14) {
            return Triple(PkgSemanticType.GAME, PkgContentPlatform.CLASSIC_2, PkgInstallDestination.GAME_HDD)
        }
        if (category == "2D") {
            return Triple(PkgSemanticType.DLC_EXTRA, PkgContentPlatform.CLASSIC_2, PkgInstallDestination.DLC_GAMEDATA_HDD)
        }
        if (category == "MN") {
            val semType = if (titleId in LAUNCHER_TITLE_IDS) PkgSemanticType.HOMEBREW_APP else PkgSemanticType.GAME
            return Triple(semType, PkgContentPlatform.PORTABLE_MINIS, PkgInstallDestination.GAME_HDD)
        }
        if (category == "PE") {
            val semType = if (titleId in LAUNCHER_TITLE_IDS) PkgSemanticType.HOMEBREW_APP else PkgSemanticType.GAME
            return Triple(semType, PkgContentPlatform.PORTABLE_REMASTER, PkgInstallDestination.GAME_HDD)
        }
        if (category == "PP" || contentType == 0x07 || contentType == 0x0E || contentType == 0x0F) {
            val semType = if (titleId in LAUNCHER_TITLE_IDS || homebrewId) PkgSemanticType.HOMEBREW_APP else PkgSemanticType.GAME
            return Triple(semType, PkgContentPlatform.PORTABLE, PkgInstallDestination.GAME_HDD)
        }
        if (category == "GD") {
            val isUpdate = !appVer.isNullOrBlank() || packageType == 0x10
            return if (isUpdate) {
                Triple(PkgSemanticType.UPDATE, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.UPDATE_PATCH_HDD)
            } else {
                Triple(PkgSemanticType.DLC_EXTRA, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.DLC_GAMEDATA_HDD)
            }
        }
        if (category in APP_CATEGORIES) {
            return Triple(PkgSemanticType.HOMEBREW_APP, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.GAME_HDD)
        }
        if (category == "HG" || category == "HD" || category == "DG") {
            if (packageType == 0x10) {
                return Triple(PkgSemanticType.UPDATE, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.UPDATE_PATCH_HDD)
            }
            val semType = if (homebrewId) PkgSemanticType.HOMEBREW_APP else PkgSemanticType.GAME
            return Triple(semType, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.GAME_HDD)
        }
        if (contentType == 0x04) {
            return Triple(PkgSemanticType.DLC_EXTRA, PkgContentPlatform.CONSOLE_3, PkgInstallDestination.DLC_GAMEDATA_HDD)
        }
        if (contentType == 0x05) {
            val semType = if (homebrewId) PkgSemanticType.HOMEBREW_APP else PkgSemanticType.UNKNOWN
            val dest = if (homebrewId) PkgInstallDestination.GAME_HDD else PkgInstallDestination.UNKNOWN
            return Triple(semType, PkgContentPlatform.CONSOLE_3, dest)
        }
        return Triple(PkgSemanticType.UNKNOWN, PkgContentPlatform.UNKNOWN, PkgInstallDestination.UNKNOWN)
    }

    private fun deduceRegion(
        cid: String,
        titleId: String?,
        isCustom: Boolean,
        type: PkgSemanticType,
        drmType: Int?,
        homebrewId: Boolean,
    ): PkgRegion {
        if (isCustom || homebrewId || type == PkgSemanticType.HOMEBREW_APP) {
            if (cid.startsWith("CUSTOM") || cid.startsWith("000000") || homebrewId) {
                return PkgRegion.FREE_HOMEBREW
            }
        }
        if (!titleId.isNullOrBlank()) {
            val retailMatch = RETAIL_TITLE_ID_REGEX.matchEntire(titleId)
            if (retailMatch != null && !homebrewId) {
                val regionChar = retailMatch.groupValues[2].firstOrNull()
                return when (regionChar) {
                    'U' -> PkgRegion.US
                    'E' -> PkgRegion.EU
                    'J' -> PkgRegion.JP
                    'H', 'A' -> PkgRegion.ASIA
                    'K' -> PkgRegion.KOREA
                    else -> PkgRegion.UNKNOWN
                }
            }
        }
        if (cid.length >= 2 && cid.contains('-')) {
            val publisher = cid.substringBefore('-')
            val suffix = cid.substringAfterLast('-', "")
            val genericDevCid = (publisher.endsWith("0001") || publisher.endsWith("0000")) &&
                suffix == "0000000000000000"
            if (genericDevCid || homebrewId) {
                return PkgRegion.FREE_HOMEBREW
            }
            return when {
                cid.startsWith("UP") || cid.startsWith("UT") -> PkgRegion.US
                cid.startsWith("EP") || cid.startsWith("ET") -> PkgRegion.EU
                cid.startsWith("JP") || cid.startsWith("JT") -> PkgRegion.JP
                cid.startsWith("HP") -> PkgRegion.ASIA
                cid.startsWith("KP") -> PkgRegion.KOREA
                type == PkgSemanticType.HOMEBREW_APP || drmType == 3 -> PkgRegion.FREE_HOMEBREW
                else -> PkgRegion.UNKNOWN
            }
        }
        return if (type == PkgSemanticType.HOMEBREW_APP) PkgRegion.FREE_HOMEBREW else PkgRegion.UNKNOWN
    }

    private fun isHomebrewIdentifier(cid: String, titleId: String?): Boolean {
        if (cid.startsWith("CUSTOM") || cid.startsWith("HOME") || cid.startsWith("BREW") ||
            cid.startsWith("PKGS") || cid.startsWith("000000")
        ) {
            return true
        }
        val tid = titleId.orEmpty()
        if (tid in KNOWN_HOMEBREW_TITLE_IDS) return true
        if (HOMEBREW_TITLE_PREFIXES.any { tid.startsWith(it) }) return true
        val publisher = cid.substringBefore('-', "")
        val suffix = cid.substringAfterLast('-', "")
        if ((publisher.endsWith("0001") || publisher.endsWith("0000")) &&
            suffix == "0000000000000000"
        ) {
            return true
        }
        return false
    }

    private fun extractTitleIdLoose(cid: String): String? {
        val dash = cid.indexOf('-')
        if (dash < 0 || cid.length < dash + 10) return null
        return cid.substring(dash + 1, dash + 10).takeIf { it.all(Char::isLetterOrDigit) }
    }
}
