package dev.celldroid.core.service

import dev.celldroid.core.crypto.PkgCryptoEngine
import java.io.File

/** Política de gerenciamento de hardware aplicada às operações em streaming. */
enum class PkgPerformancePolicy(
    val label: String,
    val shortLabel: String,
    val description: String,
) {
    AUTO(
        label = "Automático (Adaptativo)",
        shortLabel = "Auto",
        description = "Analisa os arquivos, o processador, a RAM e a temperatura para manter a maior velocidade com eficiência.",
    ),
    MAX_SPEED(
        label = "Máxima Velocidade",
        shortLabel = "Máxima",
        description = "Prioriza blocos amplos e paralelismo máximo dentro do limite seguro de memória e temperatura.",
    ),
    BALANCED(
        label = "Equilibrado",
        shortLabel = "Equilibrado",
        description = "Equilibra velocidade, uso de memória e aquecimento do aparelho.",
    ),
    ECO(
        label = "Econômico",
        shortLabel = "Econômico",
        description = "Reduz uso de RAM, núcleos ativos e aquecimento para máxima estabilidade.",
    ),
}

enum class ThermalLevel(val label: String) {
    NOMINAL("Normal"),
    MODERATE("Moderada"),
    SEVERE("Elevada"),
    CRITICAL("Crítica"),
}

enum class PkgOperationKind {
    PACK,
    UNPACK,
    RESIGN,
    PATCH,
    VERIFY,
}

enum class PkgWorkloadClass(val label: String) {
    TINY_FAST("Pacote pequeno"),
    SEQUENTIAL_LARGE("Arquivos grandes"),
    MANY_SMALL_FILES("Muitos arquivos pequenos"),
    MIXED("Conteúdo misto"),
}

/**
 * Topologia de núcleos da CPU detectada via `cpufreq`, distinguindo processadores homogêneos
 * de SoCs heterogêneos (núcleos de desempenho + núcleos de eficiência).
 */
data class CpuTopology(
    val totalCores: Int,
    val performanceCores: Int,
    val efficiencyCores: Int,
    val maxFrequencyKhz: Long = 0L,
) {
    val isHeterogeneous: Boolean get() = efficiencyCores > 0 && performanceCores < totalCores

    companion object {
        private val detectedLazy: CpuTopology by lazy { detectUncached() }

        fun detect(): CpuTopology = detectedLazy

        internal fun detectUncached(): CpuTopology {
            val total = Runtime.getRuntime().availableProcessors().coerceIn(1, 32)
            val freqs = ArrayList<Long>(total)
            for (i in 0 until total) {
                val f = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                val khz = runCatching {
                    if (f.canRead()) f.readText().trim().toLongOrNull() else null
                }.getOrNull()
                if (khz != null && khz > 0L) freqs += khz
            }
            return fromFrequencies(total, freqs)
        }

        internal fun fromFrequencies(totalCores: Int, frequenciesKhz: List<Long>): CpuTopology {
            val total = totalCores.coerceAtLeast(1)
            if (frequenciesKhz.size < 2) {
                return CpuTopology(
                    totalCores = total,
                    performanceCores = total,
                    efficiencyCores = 0,
                    maxFrequencyKhz = frequenciesKhz.firstOrNull() ?: 0L,
                )
            }
            val minFreq = frequenciesKhz.min()
            val maxFreq = frequenciesKhz.max()
            val threshold = (minFreq * 1.08).toLong()
            if (maxFreq <= threshold) {
                return CpuTopology(
                    totalCores = total,
                    performanceCores = total,
                    efficiencyCores = 0,
                    maxFrequencyKhz = maxFreq,
                )
            }
            val effRead = frequenciesKhz.count { it <= threshold }
            val perfRead = frequenciesKhz.size - effRead
            val perf = perfRead.coerceIn(1, (total - effRead).coerceAtLeast(1))
            val eff = (total - perf).coerceAtLeast(0)
            return CpuTopology(
                totalCores = total,
                performanceCores = perf,
                efficiencyCores = eff,
                maxFrequencyKhz = maxFreq,
            )
        }
    }
}

data class HardwareSnapshot(
    val topology: CpuTopology,
    val availableMemoryBytes: Long,
    val totalMemoryBytes: Long,
    val isLowRamDevice: Boolean,
    val thermalLevel: ThermalLevel,
    val isPowerSaveMode: Boolean,
    val isNativeEngine: Boolean,
    val hasHwAes: Boolean,
    val hasHwSha1: Boolean,
    val is64BitProcess: Boolean = true,
) {
    internal val hasLimitedRam: Boolean get() = totalMemoryBytes in 1L..(3L shl 30)
    internal val needsConservativeIo: Boolean
        get() = !is64BitProcess || isLowRamDevice || hasLimitedRam || topology.totalCores < 6

    /** Orçamento seguro de memória nativa (direct buffers) para uma operação de streaming. */
    fun directMemoryBudgetBytes(policy: PkgPerformancePolicy): Long {
        val mib = 1L shl 20
        val fullBudgetThreshold = if (totalMemoryBytes >= (5L shl 30)) 1280 else 1536
        val hwBudget = mib * when {
            isLowRamDevice || thermalLevel == ThermalLevel.CRITICAL || availableMemoryBytes < 256 * mib -> 4
            !is64BitProcess -> {
                // O espaço virtual fragmentado limita os buffers mesmo com RAM livre.
                if (availableMemoryBytes < 512 * mib || policy == PkgPerformancePolicy.ECO ||
                    thermalLevel >= ThermalLevel.SEVERE
                ) 4 else 8
            }
            availableMemoryBytes < 512 * mib || policy == PkgPerformancePolicy.ECO -> 8
            hasLimitedRam -> if (availableMemoryBytes < 768 * mib) 8 else 12
            availableMemoryBytes < fullBudgetThreshold * mib ||
                policy == PkgPerformancePolicy.BALANCED || thermalLevel >= ThermalLevel.SEVERE -> 16
            else -> 32
        }
        val rawMax = Runtime.getRuntime().maxMemory()
        val jvmBudget = if (rawMax == Long.MAX_VALUE) {
            32L * 1024 * 1024
        } else {
            (rawMax / 4L).coerceAtLeast(2L * 1024 * 1024)
        }
        return minOf(hwBudget, jvmBudget).coerceAtLeast(2L * 1024 * 1024)
    }
}

fun interface HardwareStateProvider {
    fun snapshot(engine: PkgCryptoEngine): HardwareSnapshot
}

object JvmHardwareStateProvider : HardwareStateProvider {
    override fun snapshot(engine: PkgCryptoEngine): HardwareSnapshot {
        val rt = Runtime.getRuntime()
        val maxMem = rt.maxMemory().takeIf { it > 0L && it != Long.MAX_VALUE } ?: (2048L * 1024 * 1024)
        val totalMem = rt.totalMemory().coerceAtLeast(1L)
        val freeHeap = rt.freeMemory().coerceAtLeast(0L)
        val avail = (maxMem - (totalMem - freeHeap)).coerceAtLeast(64L * 1024 * 1024)
        return HardwareSnapshot(
            topology = CpuTopology.detect(),
            availableMemoryBytes = avail,
            totalMemoryBytes = maxMem,
            isLowRamDevice = false,
            thermalLevel = ThermalLevel.NOMINAL,
            isPowerSaveMode = false,
            isNativeEngine = engine.isNative,
            hasHwAes = engine.hasHardwareAes,
            hasHwSha1 = engine.hasHardwareSha1,
            is64BitProcess = System.getProperty("sun.arch.data.model") != "32" &&
                System.getProperty("os.arch", "").lowercase() !in setOf(
                    "x86", "i386", "i486", "i586", "i686", "arm", "armv7", "armv7l", "mips", "ppc", "riscv32",
                ),
        )
    }
}

/** Resumo estrutural da carga que alimenta o seletor adaptativo de execução. */
data class PkgWorkloadStats(
    val operation: PkgOperationKind,
    val totalBytes: Long,
    val fileCount: Int,
    val smallFileCount: Int,
    val maxFileBytes: Long,
    val finalized: Boolean,
    val splitFat32: Boolean = false,
    val isSharedStorage: Boolean = false,
) {
    val averageFileBytes: Long
        get() = if (fileCount <= 0) 0L else totalBytes / fileCount

    val smallFileRatio: Double
        get() = if (fileCount <= 0) 0.0 else smallFileCount.toDouble() / fileCount.toDouble()

    fun classify(): PkgWorkloadClass = when {
        totalBytes < 4L * 1024 * 1024 && fileCount <= 48 ->
            PkgWorkloadClass.TINY_FAST
        operation != PkgOperationKind.RESIGN &&
            operation != PkgOperationKind.VERIFY &&
            smallFileCount >= 32 &&
            (smallFileRatio >= 0.60 || averageFileBytes <= SMALL_FILE_THRESHOLD_BYTES) ->
            PkgWorkloadClass.MANY_SMALL_FILES
        operation == PkgOperationKind.RESIGN ||
            operation == PkgOperationKind.VERIFY ||
            (totalBytes >= 16L * 1024 * 1024 && (maxFileBytes >= 8L * 1024 * 1024 || fileCount <= 16)) ->
            PkgWorkloadClass.SEQUENTIAL_LARGE
        else ->
            PkgWorkloadClass.MIXED
    }

    companion object {
        const val SMALL_FILE_THRESHOLD_BYTES: Long = 256L * 1024

        fun isSharedStoragePath(file: File): Boolean {
            val path = File(file.path.replace('\\', '/')).absoluteFile.normalize().path.trimEnd('/') + "/"
            return path.startsWith("/storage/emulated/") || path.startsWith("/sdcard/") ||
                path.startsWith("/mnt/user/") || path.startsWith("/storage/self/")
        }

        internal fun fromBuildItems(
            operation: PkgOperationKind,
            items: List<BuildItem>,
            finalized: Boolean,
            splitFat32: Boolean,
            isSharedStorage: Boolean,
        ): PkgWorkloadStats {
            var total = 0L
            var count = 0
            var small = 0
            var maxFile = 0L
            for (item in items) {
                if (item.isDir) continue
                val size = item.size.coerceAtLeast(0L)
                count++
                total += size
                if (size <= SMALL_FILE_THRESHOLD_BYTES) small++
                if (size > maxFile) maxFile = size
            }
            return PkgWorkloadStats(operation, total, count, small, maxFile, finalized, splitFat32, isSharedStorage)
        }

        internal fun fromArchiveItems(
            chosen: List<Pair<PkgItem, File>>,
            finalized: Boolean,
            isSharedStorage: Boolean,
        ): PkgWorkloadStats {
            var total = 0L
            var count = 0
            var small = 0
            var maxFile = 0L
            for ((item, _) in chosen) {
                if (item.isDirectory) continue
                val size = item.size.coerceAtLeast(0L)
                count++
                total += size
                if (size <= SMALL_FILE_THRESHOLD_BYTES) small++
                if (size > maxFile) maxFile = size
            }
            return PkgWorkloadStats(
                PkgOperationKind.UNPACK, total, count, small, maxFile, finalized, isSharedStorage = isSharedStorage,
            )
        }

        fun forStreaming(
            operation: PkgOperationKind,
            totalBytes: Long,
            fileCount: Int,
            finalized: Boolean,
            splitFat32: Boolean = false,
            isSharedStorage: Boolean = false,
        ): PkgWorkloadStats = PkgWorkloadStats(
            operation = operation,
            totalBytes = totalBytes.coerceAtLeast(0L),
            fileCount = fileCount.coerceAtLeast(1),
            smallFileCount = 0,
            maxFileBytes = totalBytes.coerceAtLeast(0L),
            finalized = finalized,
            splitFat32 = splitFat32,
            isSharedStorage = isSharedStorage,
        )
    }
}

/** Plano de execução escolhido e gerenciado para a operação corrente. */
data class PkgExecutionProfile(
    val policy: PkgPerformancePolicy,
    val operation: PkgOperationKind,
    val workloadClass: PkgWorkloadClass,
    val chunkSize: Int,
    val bufferCount: Int,
    val cryptoThreads: Int,
    val smallIoThreads: Int,
    val parallelSmallIoMin: Int,
    val smallFileMaxBytes: Int,
    val usePreallocation: Boolean,
    val candidateId: Int = 0,
    val thermalLevel: ThermalLevel = ThermalLevel.NOMINAL,
    val reason: String = "",
    val finalized: Boolean = false,
    val isSharedStorage: Boolean = false,
) {
    val directMemoryBytes: Long get() = chunkSize.toLong() * bufferCount

    fun shortSummary(): String {
        val chunkMb = (chunkSize / (1024 * 1024)).coerceAtLeast(1)
        val threadWord = if (cryptoThreads == 1) "thread" else "threads"
        return buildString {
            append(policy.shortLabel)
            append(" · ")
            append(workloadClass.label)
            append(" · ")
            append(chunkMb)
            append(" MB × ")
            append(bufferCount)
            append(" · ")
            append(cryptoThreads)
            append(' ')
            append(threadWord)
            if (smallIoThreads > 1) {
                append(" · E/S ×")
                append(smallIoThreads)
            }
            if (thermalLevel >= ThermalLevel.SEVERE) {
                append(" · Térmica ")
                append(thermalLevel.label.lowercase())
            }
        }
    }
}
