package dev.celldroid.kit.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.celldroid.core.bench.BenchmarkSuiteMode
import dev.celldroid.core.catalog.CatalogTabTarget
import dev.celldroid.core.format.PkgClassification
import dev.celldroid.core.format.PkgContentPlatform
import dev.celldroid.core.format.PkgInstallDestination
import dev.celldroid.core.format.PkgLicenseRequirement
import dev.celldroid.core.format.PkgRegion
import dev.celldroid.core.format.PkgSemanticType
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.service.PkgAuditCheck
import dev.celldroid.core.service.PkgCompatibilityAuditor
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.isokit.IrdHeaderMode
import dev.celldroid.isokit.IsoAuditCode
import dev.celldroid.isokit.IsoHeaderKind
import dev.celldroid.isokit.IsoInspection
import dev.celldroid.isokit.IsoPlatformHint
import dev.celldroid.isokit.PsarcCompression
import dev.celldroid.kit.R
import dev.celldroid.kit.data.Cfw2OfwIssue
import dev.celldroid.kit.data.ClassicImageKind
import dev.celldroid.kit.media.MediaScaleMode
import dev.celldroid.kit.media.PackageMediaPreset
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.SfoValueType
import dev.celldroid.kit.model.ThemeMode
import dev.celldroid.kit.net.ConsoleIsoFtpFolder

internal val ThemeMode.labelRes: Int
    get() = when (this) {
        ThemeMode.SYSTEM -> R.string.theme_system
        ThemeMode.LIGHT -> R.string.theme_light
        ThemeMode.DARK -> R.string.theme_dark
    }

internal val PkgOutputMode.labelRes: Int
    get() = when (this) {
        PkgOutputMode.DEBUG_STANDARD -> R.string.mode_standard
        PkgOutputMode.FINALIZED_HAN -> R.string.mode_finalized
    }

internal val PkgOutputMode.descriptionRes: Int
    get() = when (this) {
        PkgOutputMode.DEBUG_STANDARD -> R.string.mode_standard_hint
        PkgOutputMode.FINALIZED_HAN -> R.string.mode_finalized_hint
    }

internal val PkgPackProfile.descriptionRes: Int
    get() = when (this) {
        PkgPackProfile.STANDARD_APP -> R.string.profile_standard
        PkgPackProfile.CUSTOM_HDD_PATH -> R.string.profile_custom
    }

internal val PkgIntegrityState.labelRes: Int
    get() = when (this) {
        PkgIntegrityState.UNCHECKED -> R.string.integrity_unchecked
        PkgIntegrityState.CHECKING -> R.string.integrity_checking
        PkgIntegrityState.VALID -> R.string.integrity_valid
        PkgIntegrityState.INVALID -> R.string.integrity_invalid
    }

internal val PkgTaskState.labelRes: Int
    get() = when (this) {
        PkgTaskState.RUNNING -> R.string.state_running
        PkgTaskState.COMPLETED -> R.string.state_completed
        PkgTaskState.CANCELLED -> R.string.state_cancelled
        PkgTaskState.FAILED -> R.string.state_failed
    }

internal val SfoValueType.labelRes: Int
    get() = when (this) {
        SfoValueType.UTF8 -> R.string.type_text
        SfoValueType.UTF8_SPECIAL -> R.string.type_special
        SfoValueType.INT32 -> R.string.type_integer
    }

internal val SfoPresetKind.labelRes: Int
    get() = when (this) {
        SfoPresetKind.HOMEBREW_APP -> R.string.preset_homebrew
        SfoPresetKind.GAME_DISC -> R.string.preset_disc
        SfoPresetKind.GAME_DATA_UPDATE -> R.string.preset_update
        SfoPresetKind.CLASSIC_CON2 -> R.string.category_classic_two
        SfoPresetKind.CLASSIC_CON1 -> R.string.category_classic_one
        SfoPresetKind.PORTABLE_MINIS -> R.string.preset_minis
        SfoPresetKind.PORTABLE_REMASTER -> R.string.preset_portable_remaster
        SfoPresetKind.MENU_WEB_LINK -> R.string.preset_web_link
        SfoPresetKind.VIDEO_MEDIA -> R.string.preset_video
    }

internal val PkgPerformancePolicy.labelRes: Int
    get() = when (this) {
        PkgPerformancePolicy.AUTO -> R.string.policy_auto
        PkgPerformancePolicy.MAX_SPEED -> R.string.policy_max
        PkgPerformancePolicy.BALANCED -> R.string.policy_balanced
        PkgPerformancePolicy.ECO -> R.string.policy_eco
    }

internal val PkgPerformancePolicy.descriptionRes: Int
    get() = when (this) {
        PkgPerformancePolicy.AUTO -> R.string.policy_auto_hint
        PkgPerformancePolicy.MAX_SPEED -> R.string.policy_max_hint
        PkgPerformancePolicy.BALANCED -> R.string.policy_balanced_hint
        PkgPerformancePolicy.ECO -> R.string.policy_eco_hint
    }

internal val BenchmarkSuiteMode.labelRes: Int
    get() = when (this) {
        BenchmarkSuiteMode.QUICK -> R.string.suite_quick
        BenchmarkSuiteMode.FULL -> R.string.suite_full
        BenchmarkSuiteMode.SWEEP -> R.string.suite_sweep
    }

internal val PackageMediaPreset.labelRes: Int
    get() = when (this) {
        PackageMediaPreset.ICON0 -> R.string.media_icon
        PackageMediaPreset.PIC1 -> R.string.media_background
        PackageMediaPreset.PIC0 -> R.string.media_overlay
    }

internal val MediaScaleMode.labelRes: Int
    get() = when (this) {
        MediaScaleMode.CROP_CENTER -> R.string.media_crop
        MediaScaleMode.FIT_CONTAIN -> R.string.media_fit
        MediaScaleMode.STRETCH -> R.string.media_stretch
    }

internal val BinaryKind.labelRes: Int
    get() = when (this) {
        BinaryKind.FSELF -> R.string.binary_dev
        BinaryKind.SELF -> R.string.binary_signed
        BinaryKind.ELF64 -> R.string.binary_elf
        BinaryKind.UNKNOWN -> R.string.binary_unknown
    }

internal val CatalogTabTarget.labelRes: Int
    get() = when (this) {
        CatalogTabTarget.HOMEBREW -> R.string.catalog_homebrew
        CatalogTabTarget.APPS -> R.string.catalog_apps
        CatalogTabTarget.GAMES -> R.string.catalog_games
        CatalogTabTarget.UPDATES -> R.string.catalog_updates
        CatalogTabTarget.DLC -> R.string.catalog_dlc
        CatalogTabTarget.DEMOS -> R.string.catalog_demos
        CatalogTabTarget.EMULATORS -> R.string.catalog_emulators
        CatalogTabTarget.THEMES -> R.string.catalog_themes
        CatalogTabTarget.AVATARS -> R.string.catalog_avatars
    }

@Composable
internal fun contentIdError(value: String): String {
    val size = value.trim().length
    return if (size == 36) stringResource(R.string.content_id_error)
    else stringResource(R.string.content_id_length, size)
}

// O editor conserva a chave original para gravação e usa um nome neutro na interface.
@Composable
internal fun safeSfoKey(key: String): String = when {
    !key.endsWith("_SYSTEM_VER") -> key
    key.substringBefore('_').endsWith('P') -> stringResource(R.string.sfo_portable_firmware)
    else -> stringResource(R.string.sfo_firmware)
}

/** Rótulos de tipo e plataforma para exibição no PKG Studio (PS3, PS2, PS1, PSP). */
internal fun pkgTypeLabelRes(classification: PkgClassification): Int = when (classification.type) {
    PkgSemanticType.GAME -> when (classification.platform) {
        PkgContentPlatform.CLASSIC_2 -> R.string.pkg_type_platform_c2
        PkgContentPlatform.CLASSIC_1 -> R.string.pkg_type_platform_c1
        PkgContentPlatform.PORTABLE_MINIS -> R.string.pkg_type_platform_p_minis
        PkgContentPlatform.PORTABLE_REMASTER -> R.string.pkg_type_platform_p_remaster
        PkgContentPlatform.PORTABLE -> R.string.pkg_type_platform_p_game
        else -> R.string.pkg_type_platform_c3_game
    }
    PkgSemanticType.HOMEBREW_APP -> when (classification.platform) {
        PkgContentPlatform.PORTABLE_MINIS -> R.string.pkg_type_platform_p_minis
        PkgContentPlatform.PORTABLE_REMASTER -> R.string.pkg_type_platform_p_remaster
        else -> R.string.pkg_type_homebrew_app
    }
    PkgSemanticType.UPDATE -> R.string.pkg_type_platform_c3_update
    PkgSemanticType.DLC_EXTRA -> when (classification.platform) {
        PkgContentPlatform.CLASSIC_2 -> R.string.pkg_type_platform_c2_dlc
        else -> R.string.pkg_type_platform_c3_dlc
    }
    PkgSemanticType.THEME -> R.string.pkg_type_theme
    PkgSemanticType.AVATAR -> R.string.pkg_type_avatar
    PkgSemanticType.SAVE_DATA -> R.string.pkg_type_save_data
    PkgSemanticType.LICENSE -> R.string.pkg_type_license
    PkgSemanticType.UNKNOWN -> R.string.pkg_type_unknown
}

internal fun pkgPlatformChipLabelRes(platform: PkgContentPlatform): Int? = when (platform) {
    PkgContentPlatform.CONSOLE_3 -> R.string.pkg_platform_chip_c3
    PkgContentPlatform.CLASSIC_2 -> R.string.pkg_platform_chip_c2
    PkgContentPlatform.CLASSIC_1 -> R.string.pkg_platform_chip_c1
    PkgContentPlatform.PORTABLE,
    PkgContentPlatform.PORTABLE_MINIS,
    PkgContentPlatform.PORTABLE_REMASTER -> R.string.pkg_platform_chip_p
    PkgContentPlatform.UNKNOWN -> R.string.pkg_platform_chip_unknown
}

internal fun pkgRegionLabelRes(region: PkgRegion): Int = when (region) {
    PkgRegion.US -> R.string.pkg_region_us
    PkgRegion.EU -> R.string.pkg_region_eu
    PkgRegion.JP -> R.string.pkg_region_jp
    PkgRegion.ASIA -> R.string.pkg_region_asia
    PkgRegion.KOREA -> R.string.pkg_region_korea
    PkgRegion.FREE_HOMEBREW -> R.string.pkg_region_free
    PkgRegion.UNKNOWN -> R.string.pkg_region_unknown
}

internal fun pkgRegionFlag(region: PkgRegion): String = when (region) {
    PkgRegion.US -> "🇺🇸"
    PkgRegion.EU -> "🇪🇺"
    PkgRegion.JP -> "🇯🇵"
    PkgRegion.ASIA -> "🌏"
    PkgRegion.KOREA -> "🇰🇷"
    PkgRegion.FREE_HOMEBREW -> "🌐"
    PkgRegion.UNKNOWN -> "❓"
}

internal fun pkgInstallDestinationDescRes(dest: PkgInstallDestination): Int = when (dest) {
    PkgInstallDestination.GAME_HDD -> R.string.pkg_dest_game_hdd
    PkgInstallDestination.UPDATE_PATCH_HDD -> R.string.pkg_dest_update_hdd
    PkgInstallDestination.DLC_GAMEDATA_HDD -> R.string.pkg_dest_gamedata_hdd
    PkgInstallDestination.THEME_HDD -> R.string.pkg_dest_theme_hdd
    PkgInstallDestination.AVATAR_HDD -> R.string.pkg_dest_avatar_hdd
    PkgInstallDestination.SAVE_HDD -> R.string.pkg_dest_save_hdd
    PkgInstallDestination.EXDATA_LICENSE -> R.string.pkg_dest_exdata_hdd
    PkgInstallDestination.CUSTOM_HDD_PATH -> R.string.pkg_dest_custom_hdd
    PkgInstallDestination.UNKNOWN -> R.string.pkg_dest_unknown
}

internal fun pkgLicenseReqDescRes(req: PkgLicenseRequirement): Int = when (req) {
    PkgLicenseRequirement.FREE -> R.string.pkg_license_free
    PkgLicenseRequirement.REQUIRES_RAP_RIF -> R.string.pkg_license_required
    PkgLicenseRequirement.IS_LICENSE_PKG -> R.string.pkg_license_is_pkg
    PkgLicenseRequirement.UNKNOWN -> R.string.pkg_license_unknown
}

@Composable
internal fun localizedAuditTitle(check: PkgAuditCheck): String = when (check.code) {
    PkgCompatibilityAuditor.CODE_MODE_FINALIZED -> stringResource(R.string.audit_mode_finalized_title)
    PkgCompatibilityAuditor.CODE_MODE_STANDARD -> stringResource(R.string.audit_mode_standard_title)
    PkgCompatibilityAuditor.CODE_MODE_UNKNOWN -> stringResource(R.string.audit_mode_unknown_title)
    PkgCompatibilityAuditor.CODE_SFO_OK -> stringResource(R.string.audit_sfo_ok_title)
    PkgCompatibilityAuditor.CODE_CUSTOM_PATH -> stringResource(R.string.audit_custom_path_title)
    PkgCompatibilityAuditor.CODE_ATOMIC_NO_SFO -> stringResource(R.string.audit_atomic_no_sfo_title)
    PkgCompatibilityAuditor.CODE_SFO_MISSING -> stringResource(R.string.audit_sfo_missing_title)
    PkgCompatibilityAuditor.CODE_MIN_SYS_VER -> stringResource(R.string.audit_min_fw_title)
    PkgCompatibilityAuditor.CODE_GD_HAS_EBOOT -> stringResource(R.string.audit_gd_eboot_title)
    PkgCompatibilityAuditor.CODE_EBOOT_BAD_DIGEST -> stringResource(R.string.audit_eboot_bad_digest_title)
    PkgCompatibilityAuditor.CODE_EBOOT_FSELF_NPDRM,
    PkgCompatibilityAuditor.CODE_EBOOT_FSELF -> stringResource(R.string.audit_eboot_fself_title)
    PkgCompatibilityAuditor.CODE_EBOOT_DISC_SELF -> stringResource(R.string.audit_eboot_disc_self_title)
    PkgCompatibilityAuditor.CODE_EBOOT_SELF -> stringResource(R.string.audit_eboot_self_title)
    PkgCompatibilityAuditor.CODE_EBOOT_ELF64 -> stringResource(R.string.audit_eboot_elf64_title)
    PkgCompatibilityAuditor.CODE_EBOOT_UNKNOWN -> stringResource(R.string.audit_eboot_unknown_title)
    PkgCompatibilityAuditor.CODE_EBOOT_PRESENT -> stringResource(R.string.audit_eboot_present_title)
    PkgCompatibilityAuditor.CODE_EBOOT_MISSING -> stringResource(R.string.audit_eboot_missing_title)
    PkgCompatibilityAuditor.CODE_NO_EXEC_EXPECTED -> stringResource(R.string.audit_no_exec_expected_title)
    PkgCompatibilityAuditor.CODE_ICON_AND_PIC1,
    PkgCompatibilityAuditor.CODE_ICON_ONLY -> stringResource(R.string.audit_icon_ok_title)
    PkgCompatibilityAuditor.CODE_ICON_MISSING -> stringResource(R.string.audit_icon_missing_title)
    PkgCompatibilityAuditor.CODE_C00_PRESENT -> stringResource(R.string.audit_c00_title)
    PkgCompatibilityAuditor.CODE_TROPDIR_PRESENT -> stringResource(R.string.audit_tropdir_title)
    PkgCompatibilityAuditor.CODE_FAT32_SPLIT -> stringResource(R.string.audit_fat32_split_title)
    PkgCompatibilityAuditor.CODE_FAT32_EXCEEDS -> stringResource(R.string.audit_fat32_exceeds_title)
    PkgCompatibilityAuditor.CODE_FAT32_OK -> stringResource(R.string.audit_fat32_ok_title)
    else -> check.title
}

internal val PkgSemanticType.isKnown: Boolean get() = this != PkgSemanticType.UNKNOWN

/** Rótulos de plataforma para exibição no ISO Tools (PS3, PS2, PS1, PSP). */
internal fun isoPlatformChipLabelRes(hint: IsoPlatformHint): Int? = when (hint) {
    IsoPlatformHint.NATIVE -> R.string.iso_platform_chip_c3
    IsoPlatformHint.CLASSIC_2 -> R.string.iso_platform_chip_c2
    IsoPlatformHint.CLASSIC_1 -> R.string.iso_platform_chip_c1
    IsoPlatformHint.UNKNOWN -> null
}

internal fun inferIsoPlatformChipLabelRes(inspection: IsoInspection): Int? =
    isoPlatformChipLabelRes(inspection.isoPlatformHint)
        ?: if (inspection.entries.any { it.path.equals("UMD_DATA.BIN", ignoreCase = true) }) {
            R.string.iso_platform_chip_p
        } else {
            R.string.iso_platform_chip_unknown
        }

internal fun classicImageKindLabelRes(kind: ClassicImageKind): Int = when (kind) {
    ClassicImageKind.CLASSIC1 -> R.string.iso_platform_chip_c1
    ClassicImageKind.CLASSIC2 -> R.string.iso_platform_chip_c2
    ClassicImageKind.PORTABLE -> R.string.iso_platform_chip_p
    ClassicImageKind.SBI -> R.string.iso_classic_kind_sbi
}

internal fun isoFtpFolderLabelRes(folder: ConsoleIsoFtpFolder): Int = when (folder) {
    ConsoleIsoFtpFolder.PS3ISO -> R.string.iso_ftp_folder_c3
    ConsoleIsoFtpFolder.PS2ISO -> R.string.iso_ftp_folder_c2
    ConsoleIsoFtpFolder.PSXISO -> R.string.iso_ftp_folder_c1
    ConsoleIsoFtpFolder.PSPISO -> R.string.iso_ftp_folder_p
    ConsoleIsoFtpFolder.BDISO -> R.string.iso_ftp_folder_bd
    ConsoleIsoFtpFolder.DVDISO -> R.string.iso_ftp_folder_dvd
}

internal fun isoAuditCodeLabelRes(code: IsoAuditCode): Int = when (code) {
    IsoAuditCode.KEY_REQUIRED -> R.string.iso_audit_key_required
    IsoAuditCode.MISSING_SFB -> R.string.iso_audit_missing_sfb
    IsoAuditCode.MISSING_LIC_DAT -> R.string.iso_audit_missing_lic
    IsoAuditCode.UPDATE_PRESENT -> R.string.iso_audit_update_present
    IsoAuditCode.INVALID_NAME -> R.string.iso_audit_invalid_name
    IsoAuditCode.FAT32_LIMIT -> R.string.iso_audit_fat32_limit
    IsoAuditCode.INVALID_PARTS -> R.string.iso_audit_invalid_parts
    IsoAuditCode.MULTI_TRACK -> R.string.iso_audit_multi_track
    IsoAuditCode.MISSING_SBI -> R.string.iso_audit_missing_sbi
    IsoAuditCode.MISSING_CONFIG -> R.string.iso_audit_missing_config
}

internal fun irdHeaderModeLabelRes(mode: IrdHeaderMode): Int = when (mode) {
    IrdHeaderMode.PLAIN -> R.string.iso_ird_header_plain
    IrdHeaderMode.COBRA -> R.string.iso_ird_header_cobra
    IrdHeaderMode.THREE_K3Y -> R.string.iso_ird_header_3k3y
}

internal fun isoHeaderKindLabelRes(kind: IsoHeaderKind): Int = when (kind) {
    IsoHeaderKind.PLAIN -> R.string.iso_header_kind_plain
    IsoHeaderKind.THREE_K3Y -> R.string.iso_header_kind_3k3y
    IsoHeaderKind.COBRA -> R.string.iso_header_kind_cobra
    IsoHeaderKind.UNKNOWN -> R.string.iso_header_kind_unknown
}

internal fun psarcCompressionLabelRes(compression: PsarcCompression): Int = when (compression) {
    PsarcCompression.ZLIB -> R.string.iso_psarc_zlib
    PsarcCompression.LZMA -> R.string.iso_psarc_lzma
}

internal fun cfw2OfwIssueLabelRes(issue: Cfw2OfwIssue): Int = when (issue) {
    Cfw2OfwIssue.MISSING_SFO -> R.string.iso_cfw2ofw_missing_sfo
    Cfw2OfwIssue.INVALID_TITLE_ID -> R.string.iso_cfw2ofw_invalid_tid
    Cfw2OfwIssue.MISSING_EBOOT -> R.string.iso_cfw2ofw_missing_eboot
    Cfw2OfwIssue.MISSING_LICENSE -> R.string.iso_cfw2ofw_missing_lic
    Cfw2OfwIssue.MISSING_SIGNING_KEY -> R.string.iso_cfw2ofw_missing_sign_key
    Cfw2OfwIssue.MISSING_EDAT_KEY -> R.string.iso_cfw2ofw_missing_edat_key
    Cfw2OfwIssue.INVALID_UPDATE -> R.string.iso_cfw2ofw_invalid_update
    Cfw2OfwIssue.ENCRYPTED_IMAGE -> R.string.iso_cfw2ofw_encrypted
    Cfw2OfwIssue.NO_UPDATE -> R.string.iso_cfw2ofw_no_update
}

internal fun inferIsoRegion(rawIdOrSerial: String?): PkgRegion {
    val clean = rawIdOrSerial?.uppercase()?.filter { it in 'A'..'Z' || it in '0'..'9' }.orEmpty()
    if (clean.length < 4) return PkgRegion.UNKNOWN
    return when (clean.take(4)) {
        "BLUS", "BCUS", "NPUB", "NPUA", "SLUS", "SCUS", "ULUS", "UCUS" -> PkgRegion.US
        "BLES", "BCES", "NPEB", "NPEA", "SLES", "SCES", "ULES", "UCES" -> PkgRegion.EU
        "BLJM", "BLJS", "BCJS", "NPJB", "NPJA", "SLPS", "SCPS", "SLPM", "ULJM", "ULJS", "UCJS" -> PkgRegion.JP
        "BLAS", "BCAS", "NPHB", "NPHA", "ULAS", "UCAS", "SLAJ", "SCAJ" -> PkgRegion.ASIA
        "BLKS", "BCKS", "SLKA", "SCKA", "ULKS", "UCKS" -> PkgRegion.KOREA
        "HOME", "BREW", "WMAN", "CELL" -> PkgRegion.FREE_HOMEBREW
        else -> PkgRegion.UNKNOWN
    }
}
