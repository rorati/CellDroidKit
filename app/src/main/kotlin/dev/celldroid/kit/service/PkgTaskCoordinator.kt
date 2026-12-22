package dev.celldroid.kit.service

import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.PkgBatchReport
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/** Métricas detalhadas da tarefa ativa (para a notificação e a tela de tarefas). */
data class ActiveTaskMetrics(
    val taskId: String,
    val currentItem: String = "",
    val itemsProcessed: Int = 0,
    val totalItems: Int = 0,
    val speedBytesPerSec: Double = 0.0,
    /** Tempo restante estimado em segundos (`null` enquanto não há amostras suficientes). */
    val etaSeconds: Long? = null,
)

/** Bloco executado por uma tarefa da fila. Roda em thread de I/O e pode bloquear. */
typealias PkgTaskBlock<T> = suspend (listener: TaskProgressListener, cancellation: CancellationToken) -> T

/**
 * Fila sequencial (FIFO) de tarefas pesadas (empacotar, extrair, verificar, dividir...).
 *
 * Apenas uma tarefa roda por vez para não saturar CPU/armazenamento. Cada tarefa recebe um
 * [AtomicCancellationToken] dedicado; [cancelActiveTask] aciona o token (cancelamento cooperativo
 * dentro do `:core-pkg`) e cancela a corrotina atual. Tarefas finalizadas vão para o histórico.
 */
class PkgTaskCoordinator(
    private val scope: CoroutineScope,
    private val preferencesStore: PkgPreferencesStore?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val speedWindowMillis: Long = DEFAULT_SPEED_WINDOW_MS,
    private val callbackThrottleMillis: Long = DEFAULT_CALLBACK_THROTTLE_MS,
    private val uiProgressThrottleMillis: Long = DEFAULT_UI_PROGRESS_THROTTLE_MS,
) {
    private class QueuedTask<T>(
        val id: String,
        val title: String,
        val detail: String,
        val stage: TaskStage,
        val totalBytes: Long,
        val outputPath: String,
        val source: String,
        val requiresConsoleSession: Boolean,
        val block: PkgTaskBlock<T>,
        val result: CompletableDeferred<T>,
    )

    private val _queuedCount = MutableStateFlow(0)
    private val queue = Channel<QueuedTask<*>>(Channel.UNLIMITED, onUndeliveredElement = { task ->
        _queuedCount.update { it - 1 }
        task.result.cancel()
    })
    private var stopped = false

    private val _activeTask = MutableStateFlow<PkgTaskUi?>(null)
    val activeTask: StateFlow<PkgTaskUi?> = _activeTask.asStateFlow()

    private val _activeMetrics = MutableStateFlow<ActiveTaskMetrics?>(null)
    val activeMetrics: StateFlow<ActiveTaskMetrics?> = _activeMetrics.asStateFlow()

    /** Tarefas aguardando na fila (não inclui a ativa). */
    val queuedCount: StateFlow<Int> = _queuedCount.asStateFlow()

    /** Última tarefa finalizada (concluída, cancelada ou com falha). */
    private val _lastFinishedTask = MutableStateFlow<PkgTaskUi?>(null)
    val lastFinishedTask: StateFlow<PkgTaskUi?> = _lastFinishedTask.asStateFlow()

    /** Notificado em mudanças da tarefa ativa (início, progresso com limite de taxa e fim → `null`). */
    @Volatile
    var onActiveTaskChanged: ((PkgTaskUi?) -> Unit)? = null

    private val lock = Any()
    private var currentToken: AtomicCancellationToken? = null
    private var currentJob: Job? = null
    private var currentId: String? = null

    @Volatile
    private var lastCallbackAt = 0L

    @Volatile
    private var lastUiEmitAt = Long.MIN_VALUE

    @Volatile
    private var lastUiStage: TaskStage? = null

    init {
        scope.launch { workerLoop() }.invokeOnCompletion { shutdown() }
    }

    /**
     * Enfileira uma tarefa e retorna imediatamente. O [Deferred] completa com o resultado, ou com
     * [TaskCancelledException] em cancelamento, ou com a exceção original em falha.
     */
    fun <T> enqueue(
        title: String,
        detail: String = "",
        stage: TaskStage = TaskStage.PREPARING,
        totalBytes: Long = 0L,
        outputPath: String = "",
        source: String = "",
        requiresConsoleSession: Boolean = false,
        block: PkgTaskBlock<T>,
    ): Deferred<T> {
        val deferred = CompletableDeferred<T>()
        val task = QueuedTask(
            id = UUID.randomUUID().toString(),
            title = title,
            detail = detail,
            stage = stage,
            totalBytes = totalBytes,
            outputPath = outputPath,
            source = source,
            requiresConsoleSession = requiresConsoleSession,
            block = block,
            result = deferred,
        )
        taskObserver.get()?.invoke(task.id)
        _queuedCount.update { it + 1 }
        val sent = queue.trySend(task)
        if (sent.isFailure) {
            _queuedCount.update { it - 1 }
            deferred.completeExceptionally(IllegalStateException("A fila de tarefas foi encerrada"))
        }
        return deferred
    }

    /** Enfileira e aguarda o resultado. */
    suspend fun <T> run(
        title: String,
        detail: String = "",
        stage: TaskStage = TaskStage.PREPARING,
        totalBytes: Long = 0L,
        outputPath: String = "",
        source: String = "",
        requiresConsoleSession: Boolean = false,
        block: PkgTaskBlock<T>,
    ): T = enqueue(
        title = title,
        detail = detail,
        stage = stage,
        totalBytes = totalBytes,
        outputPath = outputPath,
        source = source,
        requiresConsoleSession = requiresConsoleSession,
        block = block,
    ).await()

    /** Cancela a tarefa ativa. Retorna `false` quando não há tarefa em andamento. */
    fun cancelActiveTask(): Boolean {
        val (token, job) = synchronized(lock) { currentToken to currentJob }
        if (token == null) return false
        token.cancel()
        job?.cancel(CancellationException("Operação cancelada pelo usuário"))
        return true
    }

    /** Encerra a fila: tarefas pendentes falham e a ativa é cancelada. */
    fun shutdown() {
        synchronized(lock) {
            stopped = true
            queue.close()
        }
        cancelActiveTask()
        while (true) {
            val pending = queue.tryReceive().getOrNull() ?: break
            _queuedCount.update { it - 1 }
            pending.result.cancel()
        }
    }

    private suspend fun workerLoop() {
        for (task in queue) {
            _queuedCount.update { it - 1 }
            try {
                execute(task)
            } finally {
                if (!task.result.isCompleted) task.result.cancel()
            }
        }
    }

    private suspend fun <T> execute(task: QueuedTask<T>) {
        if (task.result.isCancelled) return
        val token = AtomicCancellationToken()
        val startedAt = clock()
        val initial = PkgTaskUi(
            id = task.id,
            title = task.title,
            detail = task.detail,
            stage = task.stage,
            state = PkgTaskState.RUNNING,
            bytesProcessed = 0L,
            totalBytes = task.totalBytes,
            outputPath = task.outputPath,
            startedAtMillis = startedAt,
            source = task.source,
            requiresConsoleSession = task.requiresConsoleSession,
        )
        val meter = SpeedMeter(speedWindowMillis)
        meter.add(startedAt, 0L)
        val listener = TaskProgressListener { progress -> onProgress(task.id, progress, meter) }

        val outcome: Result<T> = supervisorScope {
            val job = async(ioDispatcher, start = CoroutineStart.LAZY) { task.block(listener, token) }
            synchronized(lock) {
                if (stopped || task.result.isCancelled) {
                    job.cancel()
                    task.result.cancel()
                    return@supervisorScope Result.failure(TaskCancelledException())
                }
                currentToken = token
                currentJob = job
                currentId = task.id
                lastUiEmitAt = Long.MIN_VALUE
                lastUiStage = task.stage
                _activeMetrics.value = ActiveTaskMetrics(task.id)
                _activeTask.value = initial
            }
            try {
                notifyChanged(initial, force = true)
                Result.success(job.await())
            } catch (e: TaskCancelledException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                if (token.isCancelled || job.isCancelled) Result.failure(TaskCancelledException()) else throw e
            } catch (t: Throwable) {
                if (token.isCancelled) Result.failure(TaskCancelledException()) else Result.failure(t)
            } finally {
                synchronized(lock) {
                    currentToken = null
                    currentJob = null
                    currentId = null
                }
            }
        }

        val last = _activeTask.value ?: return
        val error = outcome.exceptionOrNull()
        val finalState = when {
            error == null -> PkgTaskState.COMPLETED
            error is TaskCancelledException -> PkgTaskState.CANCELLED
            else -> PkgTaskState.FAILED
        }
        val elapsed = (clock() - startedAt).coerceAtLeast(1L)
        val avgSpeed = (last.bytesProcessed.toDouble() / MB) / (elapsed / 1000.0)
        val finished = last.copy(
            state = finalState,
            stage = if (finalState == PkgTaskState.COMPLETED) TaskStage.FINALIZING else last.stage,
            bytesProcessed = if (finalState == PkgTaskState.COMPLETED && last.totalBytes > 0) last.totalBytes else last.bytesProcessed,
            speedMbPerSec = if (finalState == PkgTaskState.COMPLETED) avgSpeed.toFloat() else last.speedMbPerSec,
            durationMillis = elapsed,
            detail = when (finalState) {
                PkgTaskState.FAILED -> error?.message?.takeIf { it.isNotBlank() } ?: localizedFallbackError()
                PkgTaskState.CANCELLED -> localizedCancelledDetail()
                else -> (outcome.getOrNull() as? PkgBatchReport<*>)?.let {
                    localizedBatchSummary(it.successCount, it.failureCount)
                } ?: task.detail
            },
        )
        withContext(NonCancellable) {
            runCatching { preferencesStore?.recordTaskHistory(finished) }
        }
        _lastFinishedTask.value = finished
        _activeTask.value = null
        _activeMetrics.value = null
        notifyChanged(null, force = true)

        if (error == null) {
            @Suppress("UNCHECKED_CAST")
            task.result.complete(outcome.getOrNull() as T)
        } else {
            task.result.completeExceptionally(error)
        }
    }

    private fun onProgress(taskId: String, progress: TaskProgress, meter: SpeedMeter) {
        val now = clock()
        val speed = meter.add(now, progress.bytesProcessed)
        val stageChanged = lastUiStage != progress.stage
        val isFinal = progress.totalBytes > 0L && progress.bytesProcessed >= progress.totalBytes
        val due = uiProgressThrottleMillis <= 0L ||
            lastUiEmitAt == Long.MIN_VALUE ||
            now - lastUiEmitAt >= uiProgressThrottleMillis
        if (!stageChanged && !isFinal && !due) return
        lastUiEmitAt = now
        lastUiStage = progress.stage

        val remaining = (progress.totalBytes - progress.bytesProcessed).coerceAtLeast(0L)
        val eta = if (speed > 0.0 && progress.totalBytes > 0) (remaining / speed).toLong() else null
        val speedMb = (speed / MB).toFloat()
        val current = _activeTask.value
        if (current == null || current.id != taskId) return
        val totalBytes = if (progress.totalBytes > 0) progress.totalBytes else current.totalBytes
        // Só cria uma nova cópia (e emite) quando algo visível mudou.
        val updated = if (
            current.stage == progress.stage && current.bytesProcessed == progress.bytesProcessed &&
            current.totalBytes == totalBytes && current.speedMbPerSec == speedMb
        ) {
            current
        } else {
            var result: PkgTaskUi? = null
            _activeTask.update { latest ->
                if (latest == null || latest.id != taskId) {
                    latest
                } else {
                    latest.copy(
                        stage = progress.stage,
                        bytesProcessed = progress.bytesProcessed,
                        totalBytes = totalBytes,
                        speedMbPerSec = speedMb,
                    ).also { result = it }
                }
            }
            result ?: return
        }
        val metrics = _activeMetrics.value
        if (metrics == null || metrics.taskId != taskId || metrics.currentItem != progress.currentItem ||
            metrics.itemsProcessed != progress.itemsProcessed || metrics.totalItems != progress.totalItems ||
            metrics.speedBytesPerSec != speed || metrics.etaSeconds != eta
        ) {
            _activeMetrics.value = ActiveTaskMetrics(
                taskId = taskId,
                currentItem = progress.currentItem,
                itemsProcessed = progress.itemsProcessed,
                totalItems = progress.totalItems,
                speedBytesPerSec = speed,
                etaSeconds = eta,
            )
        }
        notifyChanged(updated, force = false)
    }

    private fun notifyChanged(task: PkgTaskUi?, force: Boolean) {
        val cb = onActiveTaskChanged ?: return
        val now = clock()
        if (!force && now - lastCallbackAt < callbackThrottleMillis) return
        lastCallbackAt = now
        runCatching { cb(task) }
    }

    /**
     * Velocidade média em janela móvel de [windowMillis], sem alocação por amostra: anel de
     * `LongArray` primitivos. Amostras mais próximas que `windowMillis / 64` substituem a última
     * (a primeira da janela é preservada), então taxas altas de atualização não encolhem a janela
     * nem perdem precisão.
     */
    internal class SpeedMeter(private val windowMillis: Long) {
        private val times = LongArray(CAPACITY)
        private val bytes = LongArray(CAPACITY)
        private var head = 0
        private var count = 0
        private val minSpacing = (windowMillis / 64).coerceAtLeast(1L)

        private fun index(i: Int) = (head + i) % CAPACITY

        @Synchronized
        fun add(timeMillis: Long, totalBytes: Long): Double {
            if (count > 0 && totalBytes < bytes[index(count - 1)]) count = 0 // estágio reiniciou a contagem
            if (count >= 2 && timeMillis - times[index(count - 2)] < minSpacing) {
                val last = index(count - 1)
                times[last] = timeMillis
                bytes[last] = totalBytes
            } else {
                if (count == CAPACITY) {
                    head = (head + 1) % CAPACITY
                    count--
                }
                val slot = index(count)
                times[slot] = timeMillis
                bytes[slot] = totalBytes
                count++
            }
            while (count > 2 && timeMillis - times[head] > windowMillis) {
                head = (head + 1) % CAPACITY
                count--
            }
            val dt = timeMillis - times[head]
            if (dt <= 0L) return 0.0
            return (totalBytes - bytes[head]).coerceAtLeast(0L) * 1000.0 / dt
        }

        private companion object {
            const val CAPACITY = 128
        }
    }

    companion object {
        internal val taskObserver = ThreadLocal<(String) -> Unit>()
        const val DEFAULT_SPEED_WINDOW_MS = 3_000L
        const val DEFAULT_CALLBACK_THROTTLE_MS = 500L
        const val DEFAULT_UI_PROGRESS_THROTTLE_MS = 66L
        private const val MB = 1024.0 * 1024.0

        private fun localizedFallbackError(): String = when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
            "pt" -> "Falha inesperada"
            "es" -> "Error inesperado"
            else -> "Unexpected error"
        }

        private fun localizedCancelledDetail(): String = when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
            "pt" -> "Operação cancelada pelo usuário"
            "es" -> "Operación cancelada por el usuario"
            else -> "Operation cancelled by user"
        }

        private fun localizedBatchSummary(successCount: Int, failureCount: Int): String =
            when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
                "pt" -> "$successCount com sucesso · $failureCount com falha"
                "es" -> "$successCount correctos · $failureCount con error"
                else -> "$successCount succeeded · $failureCount failed"
            }
    }
}
