package dev.celldroid.core.service

import java.util.concurrent.atomic.AtomicBoolean

enum class TaskStage {
    PREPARING,
    INSPECTING,
    VERIFYING,
    UNPACKING,
    PACKING,
    SIGNING,
    SPLITTING,
    JOINING,
    FINALIZING,
}

data class TaskProgress(
    val stage: TaskStage,
    val bytesProcessed: Long,
    val totalBytes: Long,
    val currentItem: String = "",
    val itemsProcessed: Int = 0,
    val totalItems: Int = 0,
) {
    val fraction: Float
        get() = if (totalBytes <= 0L) 0f else (bytesProcessed.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
}

fun interface TaskProgressListener {
    fun onProgress(progress: TaskProgress)
}

interface CancellationToken {
    val isCancelled: Boolean
    fun throwIfCancelled()

    companion object {
        val NONE: CancellationToken = object : CancellationToken {
            override val isCancelled: Boolean = false
            override fun throwIfCancelled() = Unit
        }
    }
}

class AtomicCancellationToken : CancellationToken {
    private val cancelled = AtomicBoolean(false)

    override val isCancelled: Boolean
        get() = cancelled.get()

    fun cancel() {
        cancelled.set(true)
    }

    override fun throwIfCancelled() {
        if (cancelled.get()) {
            throw TaskCancelledException()
        }
    }
}

class TaskCancelledException(
    message: String = "Operação cancelada pelo usuário",
) : RuntimeException(message)
