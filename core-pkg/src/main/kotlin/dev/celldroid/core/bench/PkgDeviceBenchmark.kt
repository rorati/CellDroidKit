package dev.celldroid.core.bench

import dev.celldroid.core.bench.BenchmarkStorageKind.EXTERNAL_FUSE
import dev.celldroid.core.bench.BenchmarkStorageKind.INTERNAL_APP
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.service.*
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CancellationException

enum class BenchmarkSuiteMode(val id: String, val label: String) {
    QUICK("quick", "Rápido"),
    FULL("full", "Completo"),
    SWEEP("sweep", "Varredura HW"),
}

enum class BenchmarkStorageKind(val id: String, val label: String) {
    INTERNAL_APP("internal", "Interno do app"),
    EXTERNAL_FUSE("external", "Armazenamento compartilhado"),
}

data class BenchmarkSample(
    val cpuTimeMs: Long,
    val rssKb: Long,
    val nativeHeapKb: Long,
    val batteryTempC: Float?,
    val thermalLevel: ThermalLevel,
    val availableMemMb: Long,
    val pooledDirectBytes: Long,
)

fun interface BenchmarkSystemSampler {
    fun capture(): BenchmarkSample
}

object JvmBenchmarkSystemSampler : BenchmarkSystemSampler {
    // As classes de gerenciamento da JVM não estão no Android.
    private val cpuClock by lazy {
        runCatching {
            val bean = Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getOperatingSystemMXBean").invoke(null)
            val method = Class.forName("com.sun.management.OperatingSystemMXBean").getMethod("getProcessCpuTime")
            val read = { (method.invoke(bean) as Long) / 1_000_000 }
            read
        }.getOrNull()
    }

    override fun capture(): BenchmarkSample {
        val runtime = Runtime.getRuntime()
        val used = runtime.totalMemory() - runtime.freeMemory()
        val rss = runCatching {
            File("/proc/self/status").useLines { lines ->
                lines.first { it.startsWith("VmRSS:") }.substringAfter(':').trim().substringBefore(' ').toLong()
            }
        }.getOrDefault(used / 1024)
        return BenchmarkSample(
            cpuTimeMs = runCatching { cpuClock?.invoke() }.getOrNull() ?: 0L,
            rssKb = rss, nativeHeapKb = 0, batteryTempC = null, thermalLevel = ThermalLevel.NOMINAL,
            availableMemMb = (runtime.maxMemory() - used) / MB, pooledDirectBytes = PkgRuntimeMemory.pooledDirectBytes(),
        )
    }
}

@Serializable
data class BenchmarkCaseResult(
    val id: String,
    val name: String,
    val category: String,
    val storageKind: String,
    val operation: String,
    val policy: String,
    val bytesProcessed: Long,
    val durationMs: Long,
    val throughputMbPerSec: Double,
    val cpuTimeMs: Long,
    val cpuEfficiencyMbPerCpuSec: Double,
    val avgActiveCores: Double,
    val rssBeforeKb: Long,
    val rssAfterKb: Long,
    val nativeHeapAfterKb: Long,
    val batteryTempBeforeC: Float?,
    val batteryTempAfterC: Float?,
    val thermalBefore: String,
    val thermalAfter: String,
    val profileSummary: String,
    val chunkSizeBytes: Int,
    val bufferCount: Int,
    val cryptoThreads: Int,
    val smallIoThreads: Int,
    val verifiedValid: Boolean?,
    val error: String? = null,
    val availableMemBeforeMb: Long = 0,
    val availableMemAfterMb: Long = 0,
    val pooledDirectBytesBefore: Long = 0,
    val pooledDirectBytesAfter: Long = 0,
)

@Serializable
data class BenchmarkReport(
    val timestampIso: String,
    val deviceModel: String,
    val androidApi: Int,
    val abi: String,
    val buildType: String,
    val engineName: String,
    val hardwareAcceleration: String?,
    val cpuCores: Int,
    val performanceCores: Int,
    val efficiencyCores: Int,
    val maxFreqKhz: Long,
    val totalRamMb: Long,
    val suite: String,
    val totalDurationMs: Long,
    val results: List<BenchmarkCaseResult>,
    val recommendations: List<String>,
)

internal const val MB = 1024 * 1024

private enum class Step(val label: String) {
    VERIFY("Verificar"),
    UNPACK("Extrair"),
    REPACK("Reempacotar · Finalizado"),
    REPACK_STANDARD("Reempacotar · Padrão"),
    RESIGN("Converter"),
    PACK("Empacotar");

    val operation get() = if (this == REPACK_STANDARD) REPACK.name else name
}

private fun modeName(finalized: Boolean) = if (finalized) "Finalizado" else "Padrão"

private data class Workload(
    val key: String,
    val category: String,
    val label: String,
    val steps: List<Step>,
    val storage: BenchmarkStorageKind = INTERNAL_APP,
    val source: File? = null,
    val sequentialMb: Int = 0,
    val smallFiles: Int = 0,
    val finalized: Boolean = true,
    val policy: PkgPerformancePolicy = PkgPerformancePolicy.AUTO,
    val threads: Int? = null,
    val reference: Boolean = false,
    val chunk: Int? = null,
    val io: Int? = null,
)

class PkgDeviceBenchmark(
    private val engineProvider: (Int) -> PkgCryptoEngine = { JvmPkgCryptoEngine() },
    private val hardwareStateProvider: HardwareStateProvider = JvmHardwareStateProvider,
    private val sampler: BenchmarkSystemSampler = JvmBenchmarkSystemSampler,
    private val internalWorkDir: File,
    private val externalWorkDir: File? = null,
    private val realPkgFiles: List<File> = emptyList(),
    private val deviceModel: String = System.getProperty("os.name", "JVM"),
    private val androidApi: Int = 0,
    private val abi: String = System.getProperty("os.arch", ""),
    private val buildType: String = "JVM",
    private val syntheticScaleFactor: Int = 1,
) {
    init {
        require(syntheticScaleFactor > 0)
    }

    private fun plan(suite: BenchmarkSuiteMode, cores: Int): List<Workload> = buildList {
        val storageKinds = if (externalWorkDir != null) BenchmarkStorageKind.entries else listOf(INTERNAL_APP)
        val pack = listOf(Step.PACK)
        val roundTrip = pack + Step.UNPACK
        val maxSpeed = PkgPerformancePolicy.MAX_SPEED
        val counts = listOf(1, 2, 4, 6, 8)
        if (suite == BenchmarkSuiteMode.SWEEP) {
            for (finalized in listOf(true, false)) {
                val mode = modeName(finalized)
                val cipher = if (finalized) "AES-CTR" else "SHA-1"
                for (t in counts.filter { it <= cores } + 0) {
                    val variant = if (t == 0) "referência JVM" else "$t × CPU"
                    add(Workload("cpu-$cipher-$t", if (t == 0) "jvm" else "threads", "$mode · $cipher · $variant",
                        pack, sequentialMb = 32, finalized = finalized, policy = maxSpeed,
                        threads = t.takeIf { it > 0 }, reference = t == 0))
                }
            }
            for (size in listOf(1, 2, 4, 8)) {
                add(Workload("chunk-$size", "chunk", "Blocos de $size MB", roundTrip + Step.VERIFY,
                    sequentialMb = 64, policy = maxSpeed, chunk = size * MB))
            }
            for (t in counts) for (storage in storageKinds) {
                add(Workload("io-$t", "io", "Arquivos pequenos · E/S × $t", roundTrip, storage,
                    smallFiles = 1500, policy = maxSpeed, io = t))
            }
            return@buildList
        }

        val full = suite == BenchmarkSuiteMode.FULL
        realPkgFiles.filter { it.isFile }.sortedBy { it.length() }.forEachIndexed { i, file ->
            val real = Workload("real-$i", "real", "Pacote ${i + 1}", listOf(Step.VERIFY, Step.UNPACK, Step.REPACK),
                source = file)
            add(if (full) real.copy(steps = real.steps + Step.REPACK_STANDARD + Step.RESIGN) else real)
            if (full && externalWorkDir != null) add(real.copy(storage = EXTERNAL_FUSE, steps = listOf(Step.UNPACK)))
        }
        if (!full) {
            add(Workload("seq", "sequential", "32 MB · Finalizado", pack, sequentialMb = 32))
            add(Workload("small", "small", "500 arquivos pequenos", roundTrip, smallFiles = 500))
            return@buildList
        }
        for (storage in storageKinds) {
            for (finalized in listOf(true, false)) {
                add(Workload("seq-$finalized", "sequential", "64 MB · ${modeName(finalized)}", roundTrip,
                    storage, sequentialMb = 64, finalized = finalized))
            }
            add(Workload("small", "small", "2000 arquivos pequenos", roundTrip, storage, smallFiles = 2000))
        }
        for (policy in PkgPerformancePolicy.entries) {
            add(Workload("seq-$policy", "policy-sequential", "32 MB · ${policy.shortLabel}", pack,
                sequentialMb = 32, policy = policy))
            add(Workload("small-$policy", "policy-small", "1000 arquivos · ${policy.shortLabel}", pack,
                smallFiles = 1000, policy = policy))
        }
    }

    fun run(
        suite: BenchmarkSuiteMode,
        cancellation: CancellationToken = CancellationToken.NONE,
        onProgress: (completed: Int, total: Int, currentName: String, lastResult: BenchmarkCaseResult?) -> Unit =
            { _, _, _, _ -> },
    ): BenchmarkReport {
        cancellation.throwIfCancelled()
        val timestamp = Instant.now().toString()
        val start = System.nanoTime()
        val engine = engineProvider(1)
        val hardware = hardwareStateProvider.snapshot(engine)
        val topology = hardware.topology
        val workloads = plan(suite, topology.totalCores)
        val total = workloads.sumOf { it.steps.size }
        val results = ArrayList<BenchmarkCaseResult>(total)
        for (work in workloads) {
            cancellation.throwIfCancelled()
            if (work.category.startsWith("policy-") || work.chunk != null) {
                PkgRuntimeMemory.releaseIdleBuffers()
            }
            val root = if (work.storage == INTERNAL_APP) internalWorkDir else requireNotNull(externalWorkDir)
            // Só o diretório exclusivo desta carga pode ser removido. As etapas dependentes
            // reutilizam a pasta extraída ou o pacote produzido, sem repetir a operação.
            var dir: File? = null
            var packed = false
            var extracted = false
            try {
                for ((index, step) in work.steps.withIndex()) {
                    cancellation.throwIfCancelled()
                    val name = "${step.label} · ${work.label} · ${work.storage.label}"
                    onProgress(results.size, total, name, null)
                    cancellation.throwIfCancelled()
                    val remaining = work.steps.drop(index + 1)
                    var clean = true
                    val measured = try {
                        measure(work, step, name, cancellation) { crypto ->
                            val temp = dir ?: Files.createTempDirectory(Files.createDirectories(root.toPath()), "caso-")
                                .toFile().also { dir = it }
                            val folder = File(temp, if (step == Step.PACK) "origem" else "dados")
                            val pkg = File(temp, "saida.pkg")
                            val input = work.source ?: pkg
                            when (step) {
                                Step.PACK -> generate(folder, work, cancellation)
                                Step.REPACK, Step.REPACK_STANDARD -> check(extracted)
                                Step.UNPACK, Step.VERIFY -> check(work.source != null || packed)
                                Step.RESIGN -> Unit
                            }
                            val target = step == Step.RESIGN && PkgArchive.open(input, crypto).use { it.header.isDebug }
                            Prepared(folder, pkg, input, target)
                        }
                    } finally {
                        dir?.let { temp ->
                            // Conservar somente as entradas indispensáveis ao próximo passo.
                            clean = if (remaining.isEmpty()) {
                                temp.deleteRecursively()
                            } else {
                                val keep = when {
                                    work.source == null -> "saida.pkg"
                                    Step.REPACK in remaining || Step.REPACK_STANDARD in remaining -> "dados"
                                    else -> null
                                }
                                temp.listFiles()?.filter { it.name != keep }?.map { it.deleteRecursively() }
                                    ?.all { it } == true
                            }
                        }
                    }
                    val result = if (clean) measured else measured.copy(error = "Falha ao limpar os dados temporários.")
                    if (step == Step.PACK) packed = measured.error == null
                    if (step == Step.UNPACK) extracted = measured.error == null
                    results += result
                    onProgress(results.size, total, name, result)
                }
            } finally {
                // Inclui cancelamento entre passos e falhas do observador de progresso.
                dir?.deleteRecursively()
            }
        }
        cancellation.throwIfCancelled()
        return BenchmarkReport(
            timestamp, deviceModel, androidApi, abi, buildType, engine.engineName, engine.hardwareAcceleration,
            topology.totalCores, topology.performanceCores, topology.efficiencyCores, topology.maxFrequencyKhz,
            hardware.totalMemoryBytes / MB, suite.id, (System.nanoTime() - start) / 1_000_000, results,
            recommendations(results),
        )
    }

    private data class Prepared(val folder: File, val pkg: File, val input: File, val convertToFinalized: Boolean)

    private fun measure(
        work: Workload,
        step: Step,
        name: String,
        token: CancellationToken,
        prepare: (PkgCryptoEngine) -> Prepared,
    ): BenchmarkCaseResult {
        val governor = PkgPerformanceGovernor(
            policy = work.policy, hardwareProvider = hardwareStateProvider, threadCeiling = work.threads,
            explicitChunkSize = work.chunk, ioThreadOverride = work.io,
        )
        var before: BenchmarkSample? = null
        var after: BenchmarkSample? = null
        var nanos = 0L
        var bytes = 0L
        var valid: Boolean? = null
        var error: String? = null
        try {
            val engine = if (work.reference) JvmPkgCryptoEngine() else engineProvider(work.threads ?: 1)
            val (folder, pkg, input, targetMode) = prepare(engine)
            token.throwIfCancelled()
            before = sampler.capture()
            val start = System.nanoTime()
            try {
                bytes = when (step) {
                    Step.PACK, Step.REPACK, Step.REPACK_STANDARD -> {
                        val options = PackOptions(
                            contentId = if (step == Step.PACK) "CUSTOM-BENCHMARK_00-0000000000000000" else null,
                            finalized = work.finalized && step != Step.REPACK_STANDARD,
                        )
                        PkgPacker(engine, governor = governor).pack(folder, pkg, options, cancellation = token).totalSize
                    }
                    Step.UNPACK -> PkgUnpacker(engine, governor = governor)
                        .unpack(input, folder, writeManifest = work.source != null, cancellation = token).bytesWritten
                    Step.VERIFY -> {
                        valid = PkgVerifier(engine, governor = governor).verify(input, cancellation = token).isValid
                        input.length()
                    }
                    Step.RESIGN -> PkgResigner(engine, governor = governor)
                        .resign(input, pkg, targetMode, cancellation = token).header.totalSize
                }
            } finally {
                nanos = (System.nanoTime() - start).coerceAtLeast(1)
                after = sampler.capture()
            }
            token.throwIfCancelled()
            if (step != Step.VERIFY && step != Step.UNPACK) {
                valid = PkgVerifier(engine).verify(pkg, cancellation = token).isValid
            }
            if (valid == false) error = "A verificação de integridade falhou."
        } catch (e: Exception) {
            if (e is TaskCancelledException || e is CancellationException) throw e
            token.throwIfCancelled()
            // Mensagens do sistema e do formato podem conter nomes de arquivos privados.
            error = when (e) {
                is IOException -> "Falha ao ler ou gravar os dados."
                is SecurityException -> "Acesso ao arquivo recusado."
                is IllegalArgumentException -> "Dados do pacote incompatíveis."
                else -> "Não foi possível concluir a operação."
            }
        }
        val profile = governor.lastProfile
        val cpu = ((after?.cpuTimeMs ?: 0) - (before?.cpuTimeMs ?: 0)).coerceAtLeast(0)
        val mb = bytes.toDouble() / MB
        val duration = nanos / 1_000_000.0
        return BenchmarkCaseResult(
            id = "${work.key}-$step-${work.storage.id}", name = name, category = work.category,
            storageKind = work.storage.id, operation = step.operation, policy = work.policy.name,
            bytesProcessed = bytes, durationMs = (nanos + 500_000) / 1_000_000,
            throughputMbPerSec = if (duration > 0) mb * 1000 / duration else 0.0,
            cpuTimeMs = cpu, cpuEfficiencyMbPerCpuSec = if (cpu > 0) mb * 1000 / cpu else 0.0,
            avgActiveCores = if (duration > 0) cpu / duration else 0.0,
            rssBeforeKb = before?.rssKb ?: 0, rssAfterKb = after?.rssKb ?: 0,
            nativeHeapAfterKb = after?.nativeHeapKb ?: 0,
            batteryTempBeforeC = before?.batteryTempC, batteryTempAfterC = after?.batteryTempC,
            thermalBefore = before?.thermalLevel?.name.orEmpty(), thermalAfter = after?.thermalLevel?.name.orEmpty(),
            profileSummary = profile?.shortSummary().orEmpty(), chunkSizeBytes = profile?.chunkSize ?: 0,
            bufferCount = profile?.bufferCount ?: 0, cryptoThreads = profile?.cryptoThreads ?: 0,
            smallIoThreads = profile?.smallIoThreads ?: 0, verifiedValid = valid, error = error,
            availableMemBeforeMb = before?.availableMemMb ?: 0, availableMemAfterMb = after?.availableMemMb ?: 0,
            pooledDirectBytesBefore = before?.pooledDirectBytes ?: 0, pooledDirectBytesAfter = after?.pooledDirectBytes ?: 0,
        )
    }

    private fun generate(folder: File, work: Workload, token: CancellationToken) {
        val data = File(folder, "dev_hdd0/dados")
        check(data.mkdirs())
        val buffer = kotlin.random.Random(42).nextBytes(64 * 1024)
        if (work.smallFiles > 0) {
            repeat((work.smallFiles / syntheticScaleFactor).coerceAtLeast(1)) { i ->
                token.throwIfCancelled()
                File(data, "$i.bin").outputStream().use { it.write(buffer, 0, (i % 4 + 1) * 1024) }
            }
        } else {
            File(data, "sequencial.bin").outputStream().use { out ->
                var remaining = (work.sequentialMb * MB / syntheticScaleFactor).coerceAtLeast(1)
                while (remaining > 0) {
                    token.throwIfCancelled()
                    val count = minOf(buffer.size, remaining)
                    out.write(buffer, 0, count)
                    remaining -= count
                }
            }
        }
    }
}
