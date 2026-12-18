package dev.celldroid.pkgkit

import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskStage
import java.io.File

fun defaultKitThreads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)

/** Configuração do kit. */
data class PkgKitConfig(
    /** Threads do motor de criptografia nativo (XOR em paralelo por bloco). */
    val threads: Int = defaultKitThreads(),
    /** Tamanho de cada buffer do pipeline (1–8 MB). */
    val chunkSize: Int = PkgVerifier.DEFAULT_CHUNK,
    /** `true` tenta o motor nativo C11 e cai no motor JVM se a biblioteca não carregar. */
    val preferNativeCrypto: Boolean = true,
    /** Política de gerenciamento de hardware e adaptação automática. */
    val performancePolicy: PkgPerformancePolicy = PkgPerformancePolicy.AUTO,
) {
    init {
        require(threads > 0) { "O número de threads deve ser maior que zero" }
        require(chunkSize in PkgVerifier.MIN_CHUNK..PkgVerifier.MAX_CHUNK) { "Tamanho de bloco deve estar entre 1 e 8 MB" }
    }
}

/** Motor de criptografia em uso. */
data class PkgKitEngineInfo(
    val engineName: String,
    val isNative: Boolean,
    val hardwareAcceleration: String?,
    val threads: Int,
    /** Texto pronto para exibir (ex.: "Nativo (C11 · ARMv8 HW) · 4 threads"). */
    val displayLabel: String,
)

/** Progresso de uma operação (já com a fração calculada). */
data class PkgKitProgress(
    val stage: TaskStage,
    val bytesProcessed: Long,
    val totalBytes: Long,
    val fraction: Float,
    val currentItem: String,
    val itemsProcessed: Int,
    val totalItems: Int,
) {
    companion object {
        fun from(p: TaskProgress): PkgKitProgress = PkgKitProgress(
            stage = p.stage,
            bytesProcessed = p.bytesProcessed,
            totalBytes = p.totalBytes,
            fraction = p.fraction,
            currentItem = p.currentItem,
            itemsProcessed = p.itemsProcessed,
            totalItems = p.totalItems,
        )
    }
}

/** Eventos emitidos pelas variantes `...Flow` do [PkgKit]. */
sealed class PkgKitEvent<out T> {
    data class Progress(val progress: PkgKitProgress) : PkgKitEvent<Nothing>()
    data class Completed<T>(val result: T) : PkgKitEvent<T>()
    data class Failed(val error: Throwable) : PkgKitEvent<Nothing>()
    object Cancelled : PkgKitEvent<Nothing>() {
        override fun toString(): String = "Cancelled"
    }
}

/** Modo de assinatura do pacote. */
enum class PkgKitMode(val label: String, val finalized: Boolean) {
    /** Modo Padrão (CFW/HEN): revisão Debug. */
    DEBUG_STANDARD("Modo Padrão (CFW/HEN)", false),

    /** Modo Finalizado (HAN/HEN): AES-128-CTR + CMAC + ECDSA. */
    FINALIZED_HAN("Modo Finalizado (HAN/HEN)", true),
    ;

    companion object {
        fun fromFinalized(finalized: Boolean): PkgKitMode = if (finalized) FINALIZED_HAN else DEBUG_STANDARD
    }
}

/** Receitas prontas para criar um Pacote PKG em uma chamada ([PkgKit.packPreset]). */
sealed class PkgKitPreset {
    /**
     * Aplicativo instalável no Perfil Padrão. Gera o `PARAM.SFO` automaticamente, a menos que
     * [extraFiles] já contenha uma entrada `PARAM.SFO`. Content ID nulo = gerado a partir de [titleId].
     */
    data class StandardHomebrew(
        val title: String,
        val titleId: String,
        val appVer: String = "01.00",
        val contentId: String? = null,
        val mode: PkgKitMode = PkgKitMode.DEBUG_STANDARD,
        val icon0: File? = null,
        val pic1: File? = null,
        val extraFiles: List<PkgVirtualEntry> = emptyList(),
        val splitFat32: Boolean = false,
    ) : PkgKitPreset()

    /** Caminho Customizado (HD interno): cada entrada começa com `dev_hdd0/...`. */
    data class CustomHddPath(
        val entries: List<PkgVirtualEntry>,
        val contentId: String = DEFAULT_CUSTOM_CONTENT_ID,
        val mode: PkgKitMode = PkgKitMode.DEBUG_STANDARD,
        val splitFat32: Boolean = false,
    ) : PkgKitPreset()

    /** Instalador de temas: copia [themeFiles] para [targetSubdir] (dentro de `dev_hdd0/`). */
    data class ThemeInstaller(
        val themeFiles: List<File>,
        val targetSubdir: String = "dev_hdd0/theme",
        val contentId: String = DEFAULT_THEME_CONTENT_ID,
        val mode: PkgKitMode = PkgKitMode.DEBUG_STANDARD,
    ) : PkgKitPreset()

    /** Reempacota uma pasta (usa o manifesto `.pkgstudio.json`, se existir). */
    data class FolderRepack(
        val sourceDir: File,
        val contentIdOverride: String? = null,
        val modeOverride: PkgKitMode? = null,
        val splitFat32: Boolean = false,
    ) : PkgKitPreset()

    companion object {
        const val DEFAULT_CUSTOM_CONTENT_ID = "CUSTOM-INSTALLER_00-0000000000000000"
        const val DEFAULT_THEME_CONTENT_ID = "CUSTOM-THEMEPACK_00-0000000000000000"
    }
}
