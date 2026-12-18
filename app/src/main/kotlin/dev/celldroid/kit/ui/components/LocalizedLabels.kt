package dev.celldroid.kit.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.celldroid.core.bench.BenchmarkSuiteMode
import dev.celldroid.core.catalog.CatalogTabTarget
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.kit.R
import dev.celldroid.kit.media.MediaScaleMode
import dev.celldroid.kit.media.PackageMediaPreset
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.SfoValueType
import dev.celldroid.kit.model.ThemeMode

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
