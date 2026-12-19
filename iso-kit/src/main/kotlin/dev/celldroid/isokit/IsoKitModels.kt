package dev.celldroid.isokit

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.service.PkgPerformanceGovernor
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskStage

/** Fator de configuração compartilhada do [IsoKit]. */
data class IsoKitConfig(
    val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    val governor: PkgPerformanceGovernor? = null,
    val cryptoThreads: Int = 2,
)

/** Progresso de uma operação no [IsoKit] (compatível com os estágios do núcleo). */
data class IsoKitProgress(
    val stage: TaskStage,
    val bytesProcessed: Long,
    val totalBytes: Long,
    val currentItem: String = "",
    val itemsProcessed: Int = 0,
    val totalItems: Int = 0,
) {
    val fraction: Float
        get() = if (totalBytes <= 0L) 0f else (bytesProcessed.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)

    internal companion object {
        fun from(p: TaskProgress) = IsoKitProgress(
            stage = p.stage,
            bytesProcessed = p.bytesProcessed,
            totalBytes = p.totalBytes,
            currentItem = p.currentItem,
            itemsProcessed = p.itemsProcessed,
            totalItems = p.totalItems,
        )
    }
}

sealed class IsoKitEvent<out T> {
    data class ProgressUpdate(val progress: IsoKitProgress) : IsoKitEvent<Nothing>()
    data class Completed<T>(val result: T) : IsoKitEvent<T>()
    data class Failed(val error: Throwable) : IsoKitEvent<Nothing>()
}

data class IsoBuildOptions(
    val omitUpdateDir: Boolean = false,
    val joinSplit666Files: Boolean = true,
    val generateMinimalSfbIfMissing: Boolean = false,
    val generateLicDatIfMissing: Boolean = false,
    val volumeIdOverride: String? = null,
)

data class IsoExtractOptions(
    val splitFat32BigFiles: Boolean = false,
    val maxBigFilePartBytes: Long = FAT32_ISO_SPLIT_SIZE,
) {
    init { require(maxBigFilePartBytes in 1..0xffffffffL) }
}

data class IsoOperationSummary(
    val sourceFiles: Int,
    val sourceBytes: Long,
    val outputFiles: Int,
    val outputBytes: Long,
    val elapsedMs: Long,
)
