package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import java.io.File

/** Tarefa de empacotamento em lote: informe [sourceDir] **ou** [entries]. */
data class PkgBatchPackTask(
    val outputFile: File,
    val options: PackOptions = PackOptions(),
    val sourceDir: File? = null,
    val entries: List<PkgVirtualEntry>? = null,
    val label: String = outputFile.name,
) {
    init {
        require((sourceDir == null) != (entries == null)) { "Informe a pasta de origem ou as entradas virtuais (apenas um)" }
    }
}

data class PkgBatchResignTask(
    val sourceFile: File,
    val outputFile: File,
    val finalized: Boolean,
    val splitFat32: Boolean = false,
    val maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    val label: String = sourceFile.name,
)

data class PkgBatchVerifyTask(
    val file: File,
    val verifyHanSignature: Boolean = true,
    val label: String = file.name,
)

data class PkgBatchUnpackTask(
    val sourceFile: File,
    val outputDir: File? = null,
    val preset: UnpackPreset = UnpackPreset.ALL,
    val naming: UnpackFolderNaming = UnpackFolderNaming.PACKAGE_NAME,
    val writeManifest: Boolean = true,
    val label: String = sourceFile.name,
)

enum class PkgBatchItemStatus { SUCCEEDED, FAILED, CANCELLED, SKIPPED }

data class PkgBatchItemResult<out T>(
    val index: Int,
    val label: String,
    val status: PkgBatchItemStatus,
    val result: T? = null,
    val error: Throwable? = null,
) {
    val isSuccess: Boolean get() = status == PkgBatchItemStatus.SUCCEEDED
}

data class PkgBatchReport<out T>(val items: List<PkgBatchItemResult<T>>, val cancelled: Boolean) {
    val successCount: Int get() = items.count { it.status == PkgBatchItemStatus.SUCCEEDED }
    val failureCount: Int get() = items.count { it.status == PkgBatchItemStatus.FAILED }
    val allSucceeded: Boolean get() = items.isNotEmpty() && items.all { it.isSuccess }
}

/** Progresso agregado do lote ([task] é o progresso da tarefa atual, se houver). */
data class PkgBatchProgress(
    val taskIndex: Int,
    val totalTasks: Int,
    val currentLabel: String,
    val completedTasks: Int,
    val failedTasks: Int,
    val task: TaskProgress? = null,
) {
    /** Fração geral: tarefas concluídas + fração da tarefa atual, dividido pelo total. */
    val overallFraction: Float
        get() = if (totalTasks <= 0) 0f else ((completedTasks + failedTasks + (task?.fraction ?: 0f)) / totalTasks).coerceIn(0f, 1f)
}

fun interface PkgBatchListener {
    fun onProgress(progress: PkgBatchProgress)
}

/** Verificação concluída, mas o pacote não passou em todos os testes. */
class PkgVerificationFailedException(val report: PkgVerificationReport) :
    RuntimeException("Verificação falhou: " + report.checks.filter { it.status == CheckStatus.FAILED }.joinToString { it.label })

/**
 * Processa listas de tarefas em sequência (uma por vez, para não disputar E/S), com progresso
 * agregado, resultado individual, `stopOnError` e cancelamento cooperativo: ao cancelar, a tarefa
 * atual é interrompida (saídas parciais removidas) e as restantes ficam [PkgBatchItemStatus.CANCELLED].
 */
class PkgBatchProcessor(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val chunkSize: Int = PkgVerifier.DEFAULT_CHUNK,
    private val governor: PkgPerformanceGovernor? = null,
) {
    fun batchPack(
        tasks: List<PkgBatchPackTask>,
        stopOnError: Boolean = false,
        listener: PkgBatchListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PkgBatchReport<PackResult> = run(tasks, { it.label }, stopOnError, listener, cancellation) { task, progress ->
        val packer = PkgPacker(engine, chunkSize, governor = governor)
        if (task.sourceDir != null) {
            packer.pack(task.sourceDir, task.outputFile, task.options, progress, cancellation)
        } else {
            packer.packEntries(task.entries!!, task.outputFile, task.options, progress, cancellation)
        }
    }

    fun batchResign(
        tasks: List<PkgBatchResignTask>,
        stopOnError: Boolean = false,
        listener: PkgBatchListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PkgBatchReport<ResignResult> = run(tasks, { it.label }, stopOnError, listener, cancellation) { task, progress ->
        PkgResigner(engine, chunkSize, governor = governor).resign(
            task.sourceFile, task.outputFile, task.finalized, task.splitFat32, task.maxPartBytes, progress, cancellation,
        )
    }

    /** Pacotes com verificação reprovada contam como [PkgBatchItemStatus.FAILED] (o relatório vem em `result`). */
    fun batchVerify(
        tasks: List<PkgBatchVerifyTask>,
        stopOnError: Boolean = false,
        listener: PkgBatchListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PkgBatchReport<PkgVerificationReport> = run(tasks, { it.label }, stopOnError, listener, cancellation) { task, progress ->
        PkgVerifier(engine, chunkSize, governor = governor).verify(task.file, task.verifyHanSignature, progress, cancellation)
    }

    /**
     * Extrai vários pacotes em sequência:
     * - com [cumulativeOutputDir] == null: cria uma pasta por pacote conforme [PkgBatchUnpackTask.naming];
     * - com [cumulativeOutputDir] != null: extrai todos cumulativamente na mesma pasta (ideal para Base + Update + DLC).
     */
    fun batchUnpack(
        tasks: List<PkgBatchUnpackTask>,
        defaultOutputRoot: File,
        cumulativeOutputDir: File? = null,
        stopOnError: Boolean = false,
        listener: PkgBatchListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PkgBatchReport<UnpackResult> = run(tasks, { it.label }, stopOnError, listener, cancellation) { task, progress ->
        val unpacker = PkgUnpacker(engine, chunkSize, governor = governor)
        PkgArchive.open(task.sourceFile, engine).use { archive ->
            val inspection = PkgInspector(engine).inspect(archive)
            val selectedPaths = if (task.preset == UnpackPreset.ALL) {
                null
            } else {
                val filtered = PkgUnpacker.filterPathsForPreset(archive.items, task.preset)
                if (filtered.isNullOrEmpty()) {
                    throw IllegalStateException("Nenhum arquivo encontrado para o filtro ${task.preset.name} em ${task.sourceFile.name}")
                }
                filtered
            }
            val targetDir = cumulativeOutputDir ?: task.outputDir ?: File(
                defaultOutputRoot,
                PkgUnpacker.suggestFolderName(task.sourceFile.nameWithoutExtension, inspection, task.naming),
            )
            unpacker.unpack(
                archive = archive,
                outDir = targetDir,
                selectedPaths = selectedPaths,
                writeManifest = if (cumulativeOutputDir != null) false else task.writeManifest,
                listener = progress,
                cancellation = cancellation,
            )
        }
    }

    private fun <Task, R> run(
        tasks: List<Task>,
        labelOf: (Task) -> String,
        stopOnError: Boolean,
        listener: PkgBatchListener?,
        cancellation: CancellationToken,
        block: (Task, TaskProgressListener) -> R,
    ): PkgBatchReport<R> {
        val results = ArrayList<PkgBatchItemResult<R>>(tasks.size)
        var completed = 0
        var failed = 0
        var cancelled = false
        var stopped = false
        for ((index, task) in tasks.withIndex()) {
            val label = labelOf(task)
            if (cancelled || cancellation.isCancelled) {
                cancelled = true
                results += PkgBatchItemResult(index, label, PkgBatchItemStatus.CANCELLED)
                continue
            }
            if (stopped) {
                results += PkgBatchItemResult(index, label, PkgBatchItemStatus.SKIPPED)
                continue
            }
            listener?.onProgress(PkgBatchProgress(index, tasks.size, label, completed, failed))
            val progress = TaskProgressListener { p ->
                listener?.onProgress(PkgBatchProgress(index, tasks.size, label, completed, failed, p))
            }
            try {
                val r = block(task, progress)
                if (r is PkgVerificationReport && !r.isValid) {
                    failed++
                    results += PkgBatchItemResult(index, label, PkgBatchItemStatus.FAILED, r, PkgVerificationFailedException(r))
                    if (stopOnError) stopped = true
                } else {
                    completed++
                    results += PkgBatchItemResult(index, label, PkgBatchItemStatus.SUCCEEDED, r)
                }
            } catch (e: TaskCancelledException) {
                cancelled = true
                results += PkgBatchItemResult(index, label, PkgBatchItemStatus.CANCELLED, error = e)
            } catch (e: Exception) {
                if (cancellation.isCancelled) {
                    cancelled = true
                    results += PkgBatchItemResult(index, label, PkgBatchItemStatus.CANCELLED, error = e)
                } else {
                    failed++
                    results += PkgBatchItemResult(index, label, PkgBatchItemStatus.FAILED, error = e)
                    if (stopOnError) stopped = true
                }
            }
        }
        listener?.onProgress(PkgBatchProgress(tasks.size, tasks.size, "", completed, failed))
        return PkgBatchReport(results, cancelled)
    }
}
