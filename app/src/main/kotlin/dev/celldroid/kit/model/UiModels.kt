package dev.celldroid.kit.model

import androidx.compose.runtime.Immutable
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.core.service.TaskStage

enum class ThemeMode(val label: String) {
    SYSTEM("Sistema"),
    LIGHT("Claro"),
    DARK("Escuro"),
}

enum class ColorPalettePreset {
    CONSOLE,
    TEAL,
    VIOLET,
    AMBER,
}

enum class AppLanguage {
    SYSTEM,
    PT_BR,
    EN_US,
    ES,
}

enum class PkgOutputMode(
    val title: String,
    val badge: String,
    val description: String,
) {
    DEBUG_STANDARD(
        title = "Modo Padrão (CFW / HEN)",
        badge = "Padrão",
        description = "Criptografia padrão de desenvolvimento com hashes SHA-1 completos. Instala diretamente em sistemas com CFW ou HEN.",
    ),
    FINALIZED_HAN(
        title = "Modo Finalizado (HAN / HEN)",
        badge = "Finalizado",
        description = "Criptografia AES-128-CTR, CMAC e assinatura ECDSA-160 HAN. Compatível com HAN, HEN e CFW (não assina para sistema oficial bloqueado sem exploit).",
    ),
}

enum class PkgPackProfile(
    val title: String,
    val subtitle: String,
) {
    STANDARD_APP(
        title = "Pacote Padrão",
        subtitle = "Jogo, aplicativo, atualização, tema ou clássico com PARAM.SFO e USRDIR.",
    ),
    CUSTOM_HDD_PATH(
        title = "Caminho Customizado (HD interno)",
        subtitle = "Copia arquivos direto para dev_hdd0/... no console sem exigir PARAM.SFO.",
    ),
}

enum class PkgIntegrityState(val label: String) {
    UNCHECKED("Não verificado"),
    CHECKING("Verificando…"),
    VALID("Integridade confirmada (SHA-1 / CMAC)"),
    INVALID("Falha de integridade detectada"),
}

enum class PkgTaskState(val label: String) {
    RUNNING("Em andamento"),
    COMPLETED("Concluída"),
    CANCELLED("Cancelada"),
    FAILED("Falhou"),
}

enum class SfoValueType(val label: String) {
    UTF8("Texto UTF-8"),
    UTF8_SPECIAL("Texto especial"),
    INT32("Inteiro 32-bit"),
}

data class StoragePermissionState(
    val hasAllFilesAccess: Boolean = false,
    val safFallbackTreeUri: String? = null,
) {
    val isReady: Boolean get() = hasAllFilesAccess || safFallbackTreeUri != null
}

@Immutable
data class AppPreferences(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val dynamicColor: Boolean = true,
    val defaultOutputDir: String = "/storage/emulated/0/CellDroidKit",
    val nativeThreads: Int = defaultNativeThreads(),
    val performancePolicy: PkgPerformancePolicy = PkgPerformancePolicy.AUTO,
    val backupSfoOnSave: Boolean = true,
    val saveRepackManifest: Boolean = true,
    val consoles: List<ConsoleProfile> = emptyList(),
    val activeConsoleId: String? = null,
    val consoleHost: String = "",
    val consolePort: Int = 80,
    val lanLoaderPort: Int = 4299,
    val lanLogPort: Int = 18194,
    val colorPalette: ColorPalettePreset = ColorPalettePreset.CONSOLE,
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    val onboardingCompleted: Boolean = false,
    val showWmanShortcut: Boolean = false,
    val autoCheckAppUpdates: Boolean = true,
    val completionNotificationsEnabled: Boolean = true,
    val silentCompletionNotifications: Boolean = false,
    val pureBlack: Boolean = false,
    val moduleOrder: List<String> = emptyList(),
    val disabledModuleIds: Set<String> = emptySet(),
    val lastNotifiedAppVersion: String? = null,
    val notifiedModuleUpdates: Set<String> = emptySet(),
    val lastSaveLibraryUriOrPath: String? = null,
) {
    val activeConsole: ConsoleProfile?
        get() = consoles.firstOrNull { it.id == activeConsoleId } ?: consoles.firstOrNull()
}

fun defaultNativeThreads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)

fun maxNativeThreads(): Int = maxOf(8, Runtime.getRuntime().availableProcessors().coerceAtMost(16))

data class PkgTreeNodeUi(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val flagsHex: String,
)

data class PkgSummaryUi(
    val id: String,
    val fileName: String,
    val filePath: String,
    val title: String,
    val titleId: String,
    val contentId: String,
    val categoryLabel: String,
    val appVersion: String,
    val outputMode: PkgOutputMode,
    val packProfile: PkgPackProfile,
    val totalSizeBytes: Long,
    val itemCount: Int,
    val isMultiPartFat32: Boolean = false,
    val fat32PartsCount: Int = 1,
    val hasRepackManifest: Boolean = false,
    val accentColorHex: Long = 0xFF0070D1L,
    val entries: List<PkgTreeNodeUi> = emptyList(),
)

data class SfoFieldUi(
    val key: String,
    val friendlyLabel: String,
    val value: String,
    val type: SfoValueType,
    val maxLength: Int = 128,
    val isGuided: Boolean = true,
)

data class PkgTaskUi(
    val id: String,
    val title: String,
    val detail: String,
    val stage: TaskStage,
    val state: PkgTaskState,
    val bytesProcessed: Long,
    val totalBytes: Long,
    val speedMbPerSec: Float = 0f,
    val outputPath: String = "",
    val startedAtMillis: Long = System.currentTimeMillis(),
    val durationMillis: Long = 0L,
    val source: String = "",
    val requiresConsoleSession: Boolean = false,
) {
    val progressFraction: Float
        get() = if (totalBytes <= 0L) 0f else (bytesProcessed.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
}

fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.ROOT, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(java.util.Locale.ROOT, "%.2f MB", mb)
    val gb = mb / 1024.0
    return String.format(java.util.Locale.ROOT, "%.2f GB", gb)
}
