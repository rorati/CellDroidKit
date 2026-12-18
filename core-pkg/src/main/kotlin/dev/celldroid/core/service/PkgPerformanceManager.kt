package dev.celldroid.core.service

import dev.celldroid.core.crypto.PkgCryptoEngine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Governador adaptativo de hardware, E/S e memória: seleciona o perfil ótimo por carga e
 * aparelho, ajusta threads durante execução longa se o estado térmico mudar e aprende o
 * melhor candidato via telemetria EMA de vazão.
 */
class PkgPerformanceGovernor(
    @Volatile var policy: PkgPerformancePolicy = PkgPerformancePolicy.AUTO,
    @Volatile var threadCeiling: Int? = null,
    private val hardwareProvider: HardwareStateProvider = JvmHardwareStateProvider,
    private val explicitChunkSize: Int? = null,
    private val ioThreadOverride: Int? = null,
    @Volatile var onProfileSelected: ((PkgExecutionProfile) -> Unit)? = null,
) {
    init {
        require(ioThreadOverride == null || ioThreadOverride in 1..8)
    }

    @Serializable
    private data class WorkloadKey(
        val operation: PkgOperationKind,
        val workloadClass: PkgWorkloadClass,
        val finalized: Boolean,
        val isSharedStorage: Boolean,
    )

    @Serializable
    private data class TelemetrySlot(
        var samples: Int = 0,
        var emaMbPerSec: Double = 0.0,
        var peakMbPerSec: Double = 0.0,
        var needsReeval: Boolean = false,
    )

    @Serializable
    private data class Observation(val key: WorkloadKey, val candidate: Int, val slot: TelemetrySlot)

    @Serializable
    private data class Snapshot(val version: Int, val observations: List<Observation>)

    private val telemetry = mutableMapOf<WorkloadKey, MutableMap<Int, TelemetrySlot>>()

    val telemetrySamples: Long
        @Synchronized get() = telemetry.values.sumOf { slots -> slots.values.sumOf { it.samples.toLong() } }

    @Synchronized
    fun exportTelemetryJson(): String {
        val observations = telemetry.flatMap { (key, slots) ->
            slots.map { (id, slot) -> Observation(key, id, slot) }
        }
        return Json.encodeToString(Snapshot.serializer(), Snapshot(1, observations))
    }

    /** A importação é atômica. Dados inválidos ou de outra versão preservam a sessão atual. */
    @Synchronized
    fun importTelemetryJson(json: String) {
        if (json.length !in 1..65536) return
        val snapshot = runCatching { Json.decodeFromString(Snapshot.serializer(), json) }.getOrNull() ?: return
        if (snapshot.version != 1) return
        val restored = mutableMapOf<WorkloadKey, MutableMap<Int, TelemetrySlot>>()
        for ((key, id, slot) in snapshot.observations) {
            if (id !in 0..1 || slot.samples <= 0 || key.workloadClass == PkgWorkloadClass.TINY_FAST ||
                !slot.emaMbPerSec.isFinite() || slot.emaMbPerSec <= 0.0 ||
                !slot.peakMbPerSec.isFinite() || slot.peakMbPerSec <= 0.0
            ) return
            if (restored.getOrPut(key) { mutableMapOf() }.put(id, slot) != null) return
        }
        telemetry.clear()
        telemetry.putAll(restored)
    }

    @Synchronized
    fun resetTelemetry() = telemetry.clear()

    @Volatile
    var lastProfile: PkgExecutionProfile? = null
        private set

    fun plan(stats: PkgWorkloadStats, engine: PkgCryptoEngine): PkgExecutionProfile =
        choose(stats, engine, preview = false)

    /** Não consome uma reavaliação pendente, altera buffers ou anuncia uma execução. */
    fun preview(stats: PkgWorkloadStats, engine: PkgCryptoEngine): PkgExecutionProfile =
        choose(stats, engine, preview = true)

    /** Aplica o orçamento seguro de memória direta à política corrente, inclusive para `Fat32Splitter`. */
    fun applyDirectMemoryBudget(engine: PkgCryptoEngine): Long {
        val hw = hardwareProvider.snapshot(engine)
        val effectivePolicy = effectivePolicyFor(hw)
        return applyDirectMemoryBudgetForSnapshot(hw, effectivePolicy)
    }

    private fun effectivePolicyFor(hw: HardwareSnapshot): PkgPerformancePolicy =
        if (policy == PkgPerformancePolicy.AUTO && hw.isPowerSaveMode) {
            PkgPerformancePolicy.BALANCED
        } else {
            policy
        }

    private fun applyDirectMemoryBudgetForSnapshot(
        hw: HardwareSnapshot,
        effectivePolicy: PkgPerformancePolicy,
    ): Long {
        val budget = hw.directMemoryBudgetBytes(effectivePolicy)
        val targetPoolBudget = budget.coerceIn(MIN_POOL_BUDGET_BYTES, DirectBufferPool.DEFAULT_MAX_POOLED_BYTES)
        DirectBufferPool.maxPooledBytes = targetPoolBudget
        DirectBufferPool.trimToBudget(targetPoolBudget)
        return budget
    }

    private fun choose(stats: PkgWorkloadStats, engine: PkgCryptoEngine, preview: Boolean): PkgExecutionProfile {
        val hw = hardwareProvider.snapshot(engine)
        val workload = stats.classify()
        val effectivePolicy = effectivePolicyFor(hw)
        val budget = if (!preview) {
            applyDirectMemoryBudgetForSnapshot(hw, effectivePolicy)
        } else {
            hw.directMemoryBudgetBytes(effectivePolicy)
        }

        val primary = buildCandidate(stats, workload, effectivePolicy, hw, budget, candidateId = 0)
        val selected = selectWithTelemetry(stats, workload, effectivePolicy, hw, budget, primary, preview)
        if (preview) return selected
        lastProfile = selected
        onProfileSelected?.invoke(selected)
        return selected
    }

    /** Reavalia apenas o paralelismo em execução longa sem realocar o pipeline já em uso. */
    fun adaptForRuntime(current: PkgExecutionProfile, engine: PkgCryptoEngine): PkgExecutionProfile {
        val hw = hardwareProvider.snapshot(engine)
        val effectivePolicy = effectivePolicyFor(hw)
        val (newCrypto, newSmallIo) = parallelism(
            current.operation, current.workloadClass, current.finalized, current.isSharedStorage,
            current.candidateId, effectivePolicy, hw,
        )
        if (newCrypto == current.cryptoThreads && newSmallIo == current.smallIoThreads &&
            effectivePolicy == current.policy &&
            hw.thermalLevel == current.thermalLevel
        ) {
            return current
        }
        val updated = current.copy(
            policy = effectivePolicy,
            cryptoThreads = newCrypto,
            smallIoThreads = newSmallIo,
            thermalLevel = hw.thermalLevel,
            reason = if (hw.thermalLevel != current.thermalLevel) {
                "Ajuste térmico em tempo real (${hw.thermalLevel.label})"
            } else {
                "Rebalanceamento em tempo real de núcleos"
            },
        )
        lastProfile = updated
        onProfileSelected?.invoke(updated)
        return updated
    }

    @Synchronized
    fun recordObservation(profile: PkgExecutionProfile, bytesProcessed: Long, durationNanos: Long) {
        if (bytesProcessed < MIN_TELEMETRY_BYTES || durationNanos < MIN_TELEMETRY_NANOS) return
        if (profile.policy != PkgPerformancePolicy.AUTO || profile.workloadClass == PkgWorkloadClass.TINY_FAST) return
        val mbPerSec = (bytesProcessed.toDouble() / (1024.0 * 1024.0)) / (durationNanos.toDouble() / 1_000_000_000.0)
        if (!mbPerSec.isFinite() || mbPerSec <= 0.0) return

        val key = WorkloadKey(profile.operation, profile.workloadClass, profile.finalized, profile.isSharedStorage)
        val byCandidate = telemetry.getOrPut(key) { mutableMapOf() }
        val slot = byCandidate.getOrPut(profile.candidateId) { TelemetrySlot() }
        if (slot.samples == 0) {
            slot.emaMbPerSec = mbPerSec
            slot.peakMbPerSec = mbPerSec
        } else {
            slot.emaMbPerSec = TELEMETRY_ALPHA * mbPerSec + (1.0 - TELEMETRY_ALPHA) * slot.emaMbPerSec
            if (mbPerSec > slot.peakMbPerSec) slot.peakMbPerSec = mbPerSec
        }
        if (slot.samples < Int.MAX_VALUE) slot.samples++
        if (slot.peakMbPerSec > 0.0 && mbPerSec < slot.peakMbPerSec * REEVAL_DROP_FACTOR) {
            slot.needsReeval = true
        } else if (mbPerSec >= slot.emaMbPerSec * 0.9) {
            slot.needsReeval = false
        }
    }

    @Synchronized
    internal fun recordedThroughputMbPerSec(
        operation: PkgOperationKind,
        workloadClass: PkgWorkloadClass,
        finalized: Boolean,
        candidateId: Int,
        isSharedStorage: Boolean = false,
    ): Double? {
        val map = telemetry[WorkloadKey(operation, workloadClass, finalized, isSharedStorage)] ?: return null
        return map[candidateId]?.emaMbPerSec
    }

    @Synchronized
    private fun selectWithTelemetry(
        stats: PkgWorkloadStats,
        workload: PkgWorkloadClass,
        effectivePolicy: PkgPerformancePolicy,
        hw: HardwareSnapshot,
        budget: Long,
        primary: PkgExecutionProfile,
        preview: Boolean,
    ): PkgExecutionProfile {
        if (effectivePolicy != PkgPerformancePolicy.AUTO ||
            hw.thermalLevel >= ThermalLevel.SEVERE ||
            workload == PkgWorkloadClass.TINY_FAST ||
            explicitChunkSize != null
        ) {
            return primary
        }
        val secondary = buildCandidate(stats, workload, effectivePolicy, hw, budget, candidateId = 1)
        if (secondary.chunkSize == primary.chunkSize &&
            secondary.bufferCount == primary.bufferCount &&
            secondary.cryptoThreads == primary.cryptoThreads &&
            secondary.smallIoThreads == primary.smallIoThreads
        ) {
            return primary
        }
        val key = WorkloadKey(stats.operation, workload, stats.finalized, stats.isSharedStorage)
        val byCandidate = telemetry[key] ?: return primary
        val s0 = byCandidate[0] ?: return primary
        val s1 = byCandidate[1]
        if (s1 == null) {
            // Explora candidato alternativo uma única vez após ter referência do candidato 0.
            return secondary
        }
        if (s0.needsReeval || s1.needsReeval) {
            val probe = if (s0.emaMbPerSec <= s1.emaMbPerSec) primary else secondary
            if (!preview) {
                s0.needsReeval = false
                s1.needsReeval = false
            }
            return probe
        }
        return if (s1.emaMbPerSec > s0.emaMbPerSec * 1.03) secondary else primary
    }

    private fun computeEffectiveCores(effectivePolicy: PkgPerformancePolicy, hw: HardwareSnapshot): Int {
        val raw = hw.topology.totalCores.coerceIn(1, MAX_THREADS)
        val capped = threadCeiling?.let { minOf(raw, it.coerceIn(1, MAX_THREADS)) } ?: raw
        val afterThermal = when (hw.thermalLevel) {
            ThermalLevel.NOMINAL -> capped
            ThermalLevel.MODERATE -> minOf(capped, maxOf(2, (capped * 3) / 4))
            ThermalLevel.SEVERE -> minOf(capped, maxOf(2, minOf(capped / 2, maxOf(2, hw.topology.performanceCores))))
            ThermalLevel.CRITICAL -> minOf(capped, if (capped >= 4) 2 else 1)
        }
        return when (effectivePolicy) {
            PkgPerformancePolicy.ECO -> minOf(
                afterThermal,
                maxOf(1, hw.topology.efficiencyCores.takeIf { it > 0 }?.coerceAtMost(2) ?: 2),
            )
            PkgPerformancePolicy.BALANCED -> minOf(afterThermal, maxOf(2, (capped + 1) / 2))
            PkgPerformancePolicy.AUTO,
            PkgPerformancePolicy.MAX_SPEED -> afterThermal
        }.coerceIn(1, MAX_THREADS)
    }

    private fun parallelism(
        operation: PkgOperationKind,
        workload: PkgWorkloadClass,
        finalized: Boolean,
        isSharedStorage: Boolean,
        candidateId: Int,
        effectivePolicy: PkgPerformancePolicy,
        hw: HardwareSnapshot,
    ): Pair<Int, Int> {
        val cores = computeEffectiveCores(effectivePolicy, hw)
        val totalCores = hw.topology.totalCores.coerceIn(1, MAX_THREADS)
        val portableSmallFiles = workload == PkgWorkloadClass.MANY_SMALL_FILES &&
            !hw.hasHwAes && hw.needsConservativeIo
        val plannedIo = smallIoThreadsFor(
            operation, isSharedStorage, workload, candidateId, effectivePolicy, cores, totalCores, hw,
        )
        val io = ioThreadOverride ?: if (portableSmallFiles) {
            minOf(plannedIo, maxOf(1, cores / 2))
        } else plannedIo
        val crypto = if (!hw.isNativeEngine) 1 else when (workload) {
            PkgWorkloadClass.TINY_FAST -> minOf(cores, 2)
            PkgWorkloadClass.SEQUENTIAL_LARGE ->
                sequentialThreads(operation, finalized, candidateId, effectivePolicy, cores, hw)
            PkgWorkloadClass.MANY_SMALL_FILES -> smallFilesCryptoThreads(cores, io, hw)
            PkgWorkloadClass.MIXED -> mixedCryptoThreads(cores, io, hw)
        }
        return crypto to io
    }

    private fun sequentialThreads(
        operation: PkgOperationKind,
        finalized: Boolean,
        candidateId: Int,
        effectivePolicy: PkgPerformancePolicy,
        effectiveCores: Int,
        hw: HardwareSnapshot,
    ): Int {
        val isHwCtr = finalized && hw.hasHwAes && operation != PkgOperationKind.RESIGN
        val totalCores = hw.topology.totalCores.coerceIn(1, MAX_THREADS)
        return when (effectivePolicy) {
            PkgPerformancePolicy.ECO -> minOf(effectiveCores, 2)
            PkgPerformancePolicy.BALANCED -> minOf(effectiveCores, maxOf(2, totalCores / 2))
            PkgPerformancePolicy.MAX_SPEED -> effectiveCores
            PkgPerformancePolicy.AUTO -> when {
                isHwCtr && candidateId == 1 -> minOf(effectiveCores, maxOf(6, totalCores - 1))
                isHwCtr -> minOf(effectiveCores, 4)
                !finalized && candidateId == 1 -> minOf(effectiveCores, 4)
                !finalized -> minOf(effectiveCores, maxOf(4, totalCores - 2))
                else -> minOf(effectiveCores, maxOf(4, totalCores - 2))
            }
        }
    }

    private fun smallIoThreadsFor(
        operation: PkgOperationKind,
        isSharedStorage: Boolean,
        workload: PkgWorkloadClass,
        candidateId: Int,
        effectivePolicy: PkgPerformancePolicy,
        effectiveCores: Int,
        totalCores: Int,
        hw: HardwareSnapshot,
    ): Int {
        val thermalLevel = hw.thermalLevel
        if (thermalLevel == ThermalLevel.CRITICAL || effectivePolicy == PkgPerformancePolicy.ECO) {
            if (operation == PkgOperationKind.UNPACK && isSharedStorage) return 1
            return if (workload == PkgWorkloadClass.MANY_SMALL_FILES && thermalLevel != ThermalLevel.CRITICAL) 2 else 0
        }
        // Em Android recente com FUSE, paralelismo moderado na extração de muitos arquivos pequenos
        // pode superar E/S × 1 sem causar contenção extrema.
        if (operation == PkgOperationKind.UNPACK && isSharedStorage) {
            return when {
                thermalLevel >= ThermalLevel.SEVERE -> 1
                workload == PkgWorkloadClass.MANY_SMALL_FILES -> when {
                    hw.needsConservativeIo -> when {
                        effectivePolicy == PkgPerformancePolicy.MAX_SPEED -> minOf(2, effectiveCores)
                        candidateId == 1 && !hw.isLowRamDevice && totalCores >= 4 -> minOf(2, effectiveCores)
                        else -> 1
                    }
                    effectivePolicy == PkgPerformancePolicy.MAX_SPEED -> minOf(4, effectiveCores)
                    effectivePolicy == PkgPerformancePolicy.BALANCED -> minOf(2, effectiveCores)
                    candidateId == 1 -> minOf(4, effectiveCores)
                    else -> minOf(2, effectiveCores)
                }
                workload == PkgWorkloadClass.MIXED -> minOf(2, effectiveCores)
                else -> 1
            }
        }
        return when (workload) {
            PkgWorkloadClass.MANY_SMALL_FILES -> when {
                thermalLevel >= ThermalLevel.SEVERE -> 2
                effectivePolicy == PkgPerformancePolicy.MAX_SPEED -> minOf(8, maxOf(4, totalCores))
                effectivePolicy == PkgPerformancePolicy.BALANCED -> minOf(4, maxOf(2, totalCores / 2))
                totalCores >= 6 -> minOf(6, totalCores - 2)
                totalCores >= 4 -> 4
                else -> minOf(2, effectiveCores)
            }
            PkgWorkloadClass.MIXED -> when {
                thermalLevel >= ThermalLevel.SEVERE -> 2
                effectivePolicy == PkgPerformancePolicy.BALANCED -> minOf(3, maxOf(2, totalCores / 2))
                else -> minOf(4, maxOf(2, totalCores / 2))
            }
            PkgWorkloadClass.TINY_FAST, PkgWorkloadClass.SEQUENTIAL_LARGE -> 0
        }
    }

    private fun smallFilesCryptoThreads(effectiveCores: Int, smallIoThreads: Int, hw: HardwareSnapshot): Int {
        if (!hw.isNativeEngine) return 1
        if (!hw.hasHwAes && hw.needsConservativeIo) {
            return (effectiveCores - smallIoThreads).coerceAtLeast(1)
        }
        return if (hw.hasHwAes) {
            minOf(effectiveCores, maxOf(2, effectiveCores / 2))
        } else {
            minOf(effectiveCores, maxOf(2, effectiveCores - minOf(2, smallIoThreads / 2)))
        }
    }

    private fun mixedCryptoThreads(effectiveCores: Int, smallIoThreads: Int, hw: HardwareSnapshot): Int {
        if (!hw.isNativeEngine) return 1
        val reserve = if (smallIoThreads >= 4) 1 else 0
        return (effectiveCores - reserve).coerceIn(1, effectiveCores)
    }

    private fun fitChunkAndBuffers(
        desiredChunk: Int,
        desiredBuffers: Int,
        budgetBytes: Long,
        operation: PkgOperationKind,
        is64BitProcess: Boolean,
    ): Pair<Int, Int> {
        val maxBuf = if (operation == PkgOperationKind.VERIFY) 3 else 4
        // A varredura de benchmark fixa o bloco em 64 bits. Em 32 bits o teto é obrigatório.
        val requestedChunk = explicitChunkSize ?: desiredChunk
        var chunk = if (is64BitProcess) requestedChunk else minOf(requestedChunk, CHUNK_2M)
        var buffers = desiredBuffers.coerceIn(2, maxBuf)
        while (chunk.toLong() * buffers > budgetBytes) {
            if (buffers > 2) {
                buffers--
            } else if ((explicitChunkSize == null || !is64BitProcess) && chunk > PkgVerifier.MIN_CHUNK) {
                chunk = (chunk / 2).coerceAtLeast(PkgVerifier.MIN_CHUNK)
            } else {
                break
            }
        }
        return chunk to buffers
    }

    private fun buildCandidate(
        stats: PkgWorkloadStats,
        workload: PkgWorkloadClass,
        effectivePolicy: PkgPerformancePolicy,
        hw: HardwareSnapshot,
        budgetBytes: Long,
        candidateId: Int,
    ): PkgExecutionProfile {
        val (desiredChunk, desiredBuffers) = when (workload) {
            PkgWorkloadClass.TINY_FAST -> CHUNK_1M to 2
            PkgWorkloadClass.SEQUENTIAL_LARGE -> when {
                stats.operation == PkgOperationKind.VERIFY -> when {
                    stats.totalBytes >= 48L * CHUNK_1M && budgetBytes >= 24L * CHUNK_1M ->
                        if (candidateId == 0) CHUNK_8M to 3 else CHUNK_4M to 3
                    stats.totalBytes >= 16L * CHUNK_1M && budgetBytes >= 16L * CHUNK_1M ->
                        if (candidateId == 0) CHUNK_4M to 3 else CHUNK_2M to 3
                    else ->
                        if (candidateId == 0) CHUNK_2M to 3 else CHUNK_1M to 2
                }
                stats.operation == PkgOperationKind.UNPACK && stats.totalBytes >= 16L * CHUNK_1M &&
                    budgetBytes >= 16L * CHUNK_1M ->
                    if (candidateId == 0) CHUNK_4M to 4 else CHUNK_8M to 4
                candidateId == 1 -> CHUNK_4M to 4
                stats.totalBytes >= 48L * CHUNK_1M && budgetBytes >= 32L * CHUNK_1M &&
                    hw.thermalLevel <= ThermalLevel.MODERATE -> CHUNK_8M to 4
                stats.totalBytes >= 16L * CHUNK_1M && budgetBytes >= 16L * CHUNK_1M -> CHUNK_4M to 4
                else -> CHUNK_2M to 3
            }
            PkgWorkloadClass.MANY_SMALL_FILES -> when {
                candidateId == 1 -> CHUNK_2M to 3
                stats.totalBytes >= 32L * 1024 * 1024 && budgetBytes >= 16L * 1024 * 1024 -> CHUNK_4M to 4
                else -> CHUNK_2M to 3
            }
            PkgWorkloadClass.MIXED -> when {
                stats.totalBytes <= 16L * CHUNK_1M && stats.fileCount <= 48 -> CHUNK_2M to 3
                candidateId == 1 -> CHUNK_2M to 4
                stats.totalBytes >= 24L * 1024 * 1024 && budgetBytes >= 16L * 1024 * 1024 -> CHUNK_4M to 4
                else -> CHUNK_4M to 3
            }
        }
        val (chunkSize, bufferCount) = fitChunkAndBuffers(
            desiredChunk, desiredBuffers, budgetBytes, stats.operation, hw.is64BitProcess,
        )

        val (cryptoThreads, smallIoThreads) = parallelism(
            stats.operation, workload, stats.finalized, stats.isSharedStorage, candidateId, effectivePolicy, hw,
        )

        val parallelSmallIoMin = when (workload) {
            PkgWorkloadClass.MANY_SMALL_FILES -> 4
            PkgWorkloadClass.MIXED -> 6
            PkgWorkloadClass.TINY_FAST, PkgWorkloadClass.SEQUENTIAL_LARGE -> 8
        }
        val smallFileMaxBytes = when (workload) {
            PkgWorkloadClass.MANY_SMALL_FILES -> 512 * 1024
            else -> 256 * 1024
        }
        val usePreallocation = stats.totalBytes >= 1024L * 1024 && effectivePolicy != PkgPerformancePolicy.ECO

        val modeTag = if (stats.finalized) "Finalizado" else "Padrão"
        val topoTag = if (hw.topology.isHeterogeneous) {
            "${hw.topology.performanceCores}P+${hw.topology.efficiencyCores}E"
        } else {
            "${hw.topology.totalCores} núcleos"
        }
        val reason = "$modeTag · $topoTag · candidato #$candidateId"

        return PkgExecutionProfile(
            policy = effectivePolicy,
            operation = stats.operation,
            workloadClass = workload,
            chunkSize = chunkSize,
            bufferCount = bufferCount,
            cryptoThreads = cryptoThreads,
            smallIoThreads = smallIoThreads,
            parallelSmallIoMin = parallelSmallIoMin,
            smallFileMaxBytes = smallFileMaxBytes,
            usePreallocation = usePreallocation,
            candidateId = candidateId,
            thermalLevel = hw.thermalLevel,
            reason = reason,
            finalized = stats.finalized,
            isSharedStorage = stats.isSharedStorage,
        )
    }

    companion object {
        private const val CHUNK_1M = 1 * 1024 * 1024
        private const val CHUNK_2M = 2 * 1024 * 1024
        private const val CHUNK_4M = 4 * 1024 * 1024
        private const val CHUNK_8M = 8 * 1024 * 1024
        private const val MAX_THREADS = 16
        private const val MIN_POOL_BUDGET_BYTES = 2L * 1024 * 1024
        private const val MIN_TELEMETRY_BYTES = 2L * 1024 * 1024
        private const val MIN_TELEMETRY_NANOS = 15_000_000L
        private const val TELEMETRY_ALPHA = 0.35
        private const val REEVAL_DROP_FACTOR = 0.75

        fun staticProfile(
            operation: PkgOperationKind,
            chunkSize: Int,
            engine: PkgCryptoEngine,
        ): PkgExecutionProfile {
            val safeChunk = chunkSize.coerceIn(PkgVerifier.MIN_CHUNK, PkgVerifier.MAX_CHUNK)
            val buffers = if (operation == PkgOperationKind.VERIFY) 2 else DirectBufferPipeline.DEFAULT_BUFFERS
            return PkgExecutionProfile(
                policy = PkgPerformancePolicy.BALANCED,
                operation = operation,
                workloadClass = PkgWorkloadClass.MIXED,
                chunkSize = safeChunk,
                bufferCount = buffers,
                cryptoThreads = engine.configuredThreads.coerceIn(1, MAX_THREADS),
                smallIoThreads = 4,
                parallelSmallIoMin = 8,
                smallFileMaxBytes = 256 * 1024,
                usePreallocation = true,
                candidateId = 0,
                thermalLevel = ThermalLevel.NOMINAL,
                reason = "Configuração fixa",
            )
        }
    }
}
