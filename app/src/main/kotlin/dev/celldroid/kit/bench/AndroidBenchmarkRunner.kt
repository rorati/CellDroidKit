package dev.celldroid.kit.bench

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.data.AndroidHardwareStateProvider
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.core.bench.BenchmarkCaseResult
import dev.celldroid.core.bench.BenchmarkReport
import dev.celldroid.core.bench.BenchmarkSample
import dev.celldroid.core.bench.BenchmarkSuiteMode
import dev.celldroid.core.bench.BenchmarkSystemSampler
import dev.celldroid.core.bench.PkgDeviceBenchmark
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.HardwareStateProvider
import dev.celldroid.core.service.PkgRuntimeMemory
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

class AndroidBenchmarkSystemSampler(
    private val context: Context,
    private val hardwareStateProvider: HardwareStateProvider,
) : BenchmarkSystemSampler {
    private val probe = JvmPkgCryptoEngine()
    private val pageKb = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) / 1024L }
        .getOrNull()?.takeIf { it > 0 } ?: 4L
    private val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)

    override fun capture(): BenchmarkSample {
        val hw = hardwareStateProvider.snapshot(probe)
        val rss = runCatching {
            File("/proc/self/statm").readText().trim().substringAfter(' ').trimStart().substringBefore(' ').toLong() * pageKb
        }.getOrDefault(0L)
        val temperature = runCatching {
            context.registerReceiver(null, batteryFilter)?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?.takeUnless { it == Int.MIN_VALUE }?.div(10f)
        }.getOrNull()
        return BenchmarkSample(
            cpuTimeMs = Process.getElapsedCpuTime(), rssKb = rss,
            nativeHeapKb = Debug.getNativeHeapAllocatedSize() / 1024L, batteryTempC = temperature,
            thermalLevel = hw.thermalLevel, availableMemMb = hw.availableMemoryBytes / 1048576,
            pooledDirectBytes = PkgRuntimeMemory.pooledDirectBytes(),
        )
    }
}

internal const val BENCHMARK_TITLE = "Laboratório de desempenho"

data class BenchmarkUiState(
    val isRunning: Boolean = false,
    val suite: BenchmarkSuiteMode? = null,
    val completedCases: Int = 0,
    val totalCases: Int = 0,
    val currentCaseName: String = "",
    val latestResults: List<BenchmarkCaseResult> = emptyList(),
    val lastReport: BenchmarkReport? = null,
    val reportFilePath: String? = null,
    val errorMessage: String? = null,
)

@Serializable
private data class BenchmarkStatus(
    val state: String,
    val suite: String,
    val completedCases: Int,
    val totalCases: Int,
    val currentCaseName: String,
    val latestResults: List<BenchmarkCaseResult>,
    val reportFilePath: String?,
    val errorMessage: String?,
)

internal fun discoverPackages(directories: List<File>): List<File> = directories
    .mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
    .distinct()
    .flatMap { dir ->
        runCatching { dir.listFiles().orEmpty().toList() }.getOrDefault(emptyList()).mapNotNull { candidate ->
            if (!candidate.extension.equals("pkg", ignoreCase = true)) return@mapNotNull null
            runCatching {
                candidate.canonicalFile.takeIf { it.parentFile == dir && it.isFile && it.canRead() }
            }.getOrNull()
        }
    }.distinct()

class AndroidBenchmarkCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val taskCoordinator: PkgTaskCoordinator,
    private val cryptoProvider: PkgCryptoProvider,
    private val hardwareStateProvider: HardwareStateProvider,
) {
    private val mutableState = MutableStateFlow(BenchmarkUiState())
    val state: StateFlow<BenchmarkUiState> = mutableState.asStateFlow()
    private var active: AtomicCancellationToken? = null

    @Synchronized
    fun start(suite: BenchmarkSuiteMode, pkgDirPath: String? = null) {
        if (active != null) return
        val local = AtomicCancellationToken()
        active = local
        val prev = state.value
        mutableState.value = BenchmarkUiState(
            isRunning = true,
            suite = suite,
            currentCaseName = "Aguardando na fila…",
            lastReport = prev.lastReport,
            reportFilePath = prev.reportFilePath,
        )
        scope.launch(Dispatchers.IO) {
            var output: BenchmarkFiles? = null
            var finalState = "failed"
            var finalUi = state.value
            try {
                val reportsDir = context.getExternalFilesDir("benchmarks") ?: File(context.filesDir, "benchmarks")
                val reports = BenchmarkFiles(reportsDir)
                output = reports
                reports.writeStatus("running", state.value)
                val result = taskCoordinator.run(BENCHMARK_TITLE, suite.label) { listener, task ->
                    // O botão do laboratório nunca deve cancelar outra tarefa que esteja na frente na fila.
                    val token = object : CancellationToken {
                        override val isCancelled get() = local.isCancelled || task.isCancelled
                        override fun throwIfCancelled() {
                            local.throwIfCancelled()
                            task.throwIfCancelled()
                        }
                    }
                    token.throwIfCancelled()
                    val files = discoverPackages(listOfNotNull(
                        File("/sdcard/pkgS"), pkgDirPath?.let(::File)?.takeIf { it.isAbsolute },
                        context.getExternalFilesDir("bench_pkgs"),
                    ))
                    Log.i(TAG, "BENCHMARK_STARTED suite=${suite.id} pacotes=${files.size}")
                    val benchmark = PkgDeviceBenchmark(
                        engineProvider = cryptoProvider::engineFor, hardwareStateProvider = hardwareStateProvider,
                        sampler = AndroidBenchmarkSystemSampler(context, hardwareStateProvider),
                        internalWorkDir = File(context.cacheDir, "bench"),
                        externalWorkDir = context.externalCacheDir?.let { File(it, "bench") },
                        realPkgFiles = files, deviceModel = Build.MODEL, androidApi = Build.VERSION.SDK_INT,
                        abi = (hardwareStateProvider as? AndroidHardwareStateProvider)?.activeProcessAbi()
                            ?: AndroidHardwareStateProvider.selectProcessAbi(
                                Process.is64Bit(),
                                Build.SUPPORTED_64_BIT_ABIS,
                                Build.SUPPORTED_32_BIT_ABIS,
                            ),
                        buildType = BuildConfig.BUILD_TYPE,
                    )
                    val report = benchmark.run(suite, token) { done, total, name, last ->
                        val recent = state.value.latestResults
                        val current = state.value.copy(
                            completedCases = done, totalCases = total, currentCaseName = name,
                            latestResults = if (last == null) recent else (recent + last).takeLast(3),
                        )
                        mutableState.value = current
                        listener.onProgress(TaskProgress(TaskStage.PREPARING, 0, 0, name, done, total))
                        reports.writeStatus("running", current)
                        if (last != null) {
                            Log.i(TAG, String.format(Locale.ROOT,
                                "[%d/%d] %s: %.2f MB/s | %.2f MB/CPU-s | %.2f núcleos | %s%s",
                                done, total, name, last.throughputMbPerSec, last.cpuEfficiencyMbPerCpuSec,
                                last.avgActiveCores, last.batteryTempAfterC?.let { "$it°C" } ?: "sem temperatura",
                                last.error?.let { " | $it" }.orEmpty()))
                        }
                    }
                    token.throwIfCancelled()
                    val target = reports.publish(report)
                    state.value.copy(lastReport = report, reportFilePath = target.absolutePath)
                }
                finalState = "completed"
                finalUi = result
            } catch (e: Exception) {
                val cancelled = e is TaskCancelledException || e is CancellationException || local.isCancelled
                finalState = if (cancelled) "cancelled" else "failed"
                finalUi = state.value.copy(errorMessage = if (cancelled) "Medição cancelada." else
                    "Não foi possível concluir a medição. Verifique o espaço e o acesso ao armazenamento.")
                Log.i(TAG, "BENCHMARK_${finalState.uppercase()} ${e.javaClass.simpleName}")
            } finally {
                finalUi = finalUi.copy(isRunning = false, currentCaseName = "")
                output?.let {
                    runCatching { it.writeStatus(finalState, finalUi) }
                        .onFailure { Log.e(TAG, "Falha ao atualizar o estado da medição.") }
                }
                if (finalState == "completed") Log.i(TAG, "BENCHMARK_COMPLETED report=${finalUi.reportFilePath}")
                synchronized(this@AndroidBenchmarkCoordinator) {
                    active = null
                    mutableState.value = finalUi
                }
            }
        }
    }

    @Synchronized
    fun cancel() {
        active?.cancel()
    }

    private companion object {
        const val TAG = "PkgBench"
    }
}

internal class BenchmarkFiles(private val dir: File) {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    fun publish(report: BenchmarkReport): File {
        val data = json.encodeToString(report)
        val target = File(dir, "report_${System.currentTimeMillis()}.json")
        writeJson(target, data)
        writeJson(File(dir, "latest.json"), data)
        return target
    }

    fun writeStatus(status: String, ui: BenchmarkUiState) {
        val data = BenchmarkStatus(status, requireNotNull(ui.suite).id, ui.completedCases, ui.totalCases,
            ui.currentCaseName, ui.latestResults, ui.reportFilePath, ui.errorMessage)
        writeJson(File(dir, "status.json"), json.encodeToString(data))
    }

    private fun writeJson(file: File, data: String) {
        val parent = file.absoluteFile.parentFile ?: dir
        if (!parent.isDirectory) parent.mkdirs()
        val temp = File.createTempFile("bench-", ".tmp", parent)
        try {
            temp.writeText(data)
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temp.delete()
        }
    }
}
