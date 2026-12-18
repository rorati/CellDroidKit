package dev.celldroid.core.service

import java.lang.ref.SoftReference
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.BlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Pool de `DirectByteBuffer`s com [SoftReference] e teto global de memória off-heap: evita
 * realocações entre tarefas e impede que a troca adaptativa de tamanhos de bloco acumule
 * buffers ociosos além do orçamento do dispositivo.
 */
object DirectBufferPool {
    private const val MAX_POOLED_PER_SIZE = 4
    const val DEFAULT_MAX_POOLED_BYTES = 32L * 1024 * 1024

    private class Slot(val capacity: Int, val ref: SoftReference<ByteBuffer>)

    private val lock = Any()
    private val slots = ArrayDeque<Slot>()
    private var trackedBytes = 0L

    @Volatile
    var maxPooledBytes: Long = DEFAULT_MAX_POOLED_BYTES

    private fun purgeClearedLocked() {
        val it = slots.iterator()
        var sum = 0L
        while (it.hasNext()) {
            val s = it.next()
            if (s.ref.get() == null) {
                it.remove()
            } else {
                sum += s.capacity
            }
        }
        trackedBytes = sum
    }

    fun acquire(capacity: Int): ByteBuffer {
        require(capacity > 0) { "Capacidade de buffer inválida: $capacity" }
        synchronized(lock) {
            purgeClearedLocked()
            val it = slots.iterator()
            while (it.hasNext()) {
                val slot = it.next()
                if (slot.capacity == capacity) {
                    val buf = slot.ref.get()
                    it.remove()
                    trackedBytes = (trackedBytes - slot.capacity).coerceAtLeast(0L)
                    if (buf != null) {
                        buf.clear()
                        return buf
                    }
                }
            }
        }
        return ByteBuffer.allocateDirect(capacity)
    }

    fun release(buffer: ByteBuffer) {
        if (!buffer.isDirect || buffer.isReadOnly) return
        val capacity = buffer.capacity()
        if (capacity <= 0) return
        synchronized(lock) {
            purgeClearedLocked()
            val budget = maxPooledBytes.coerceAtLeast(0L)
            if (capacity.toLong() > budget) return

            // Limita quantos buffers da mesma capacidade ficam retidos simultaneamente.
            var sameSizeCount = 0
            for (slot in slots) {
                if (slot.capacity == capacity) sameSizeCount++
            }
            if (sameSizeCount >= MAX_POOLED_PER_SIZE) {
                val it = slots.iterator()
                while (it.hasNext()) {
                    val slot = it.next()
                    if (slot.capacity == capacity) {
                        it.remove()
                        trackedBytes = (trackedBytes - slot.capacity).coerceAtLeast(0L)
                        break
                    }
                }
            }

            // Mantém o total em pool dentro do orçamento global (despejando primeiro outras capacidades).
            while (trackedBytes + capacity > budget && slots.isNotEmpty()) {
                var evicted = false
                val it = slots.iterator()
                while (it.hasNext()) {
                    val slot = it.next()
                    if (slot.capacity != capacity) {
                        it.remove()
                        trackedBytes = (trackedBytes - slot.capacity).coerceAtLeast(0L)
                        evicted = true
                        break
                    }
                }
                if (!evicted) {
                    val removed = slots.removeFirst()
                    trackedBytes = (trackedBytes - removed.capacity).coerceAtLeast(0L)
                }
            }

            if (trackedBytes + capacity <= budget) {
                buffer.clear()
                slots.addLast(Slot(capacity, SoftReference(buffer)))
                trackedBytes += capacity
            }
        }
    }

    fun pooledBytes(): Long = synchronized(lock) {
        purgeClearedLocked()
        trackedBytes
    }

    fun trimToBudget(maxBytes: Long) {
        val limit = maxBytes.coerceAtLeast(0L)
        synchronized(lock) {
            purgeClearedLocked()
            while (trackedBytes > limit && slots.isNotEmpty()) {
                val removed = slots.removeFirst()
                trackedBytes = (trackedBytes - removed.capacity).coerceAtLeast(0L)
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            slots.clear()
            trackedBytes = 0L
        }
    }
}

/** Controle público sobre os buffers nativos ociosos em memória para resposta a pressão de RAM. */
object PkgRuntimeMemory {
    fun configurePoolBudget(maxTotalBytes: Long) {
        val clamped = maxTotalBytes.coerceIn(1L * 1024 * 1024, DirectBufferPool.DEFAULT_MAX_POOLED_BYTES)
        DirectBufferPool.maxPooledBytes = clamped
        DirectBufferPool.trimToBudget(clamped)
    }

    fun isConstrainedMemoryBudget(): Boolean = DirectBufferPool.maxPooledBytes <= 8L * 1024 * 1024

    fun pooledDirectBytes(): Long = DirectBufferPool.pooledBytes()

    fun trimBuffersTo(maxTotalBytes: Long) = DirectBufferPool.trimToBudget(maxTotalBytes.coerceAtLeast(0L))

    fun releaseIdleBuffers() = DirectBufferPool.clear()
}

/**
 * Escopo com limite local e fila própria. Cada trabalhador drena sua fila sem esperar por
 * vagas. Se todas as vagas globais estiverem ocupadas, o chamador processa o trabalho.
 * Não interromper uma thread em FileChannel: isso fecharia o canal para os demais usuários.
 */
internal class StageExecutor(private val name: String, private val threads: Int) : AutoCloseable {
    init { require(threads > 0) }

    private val pending = ArrayDeque<Runnable>()
    private var running = 0
    private var closed = false

    fun <T> submit(block: () -> T): Future<T> {
        val task = FutureTask(Callable { block() })
        val recursive = current.get() === this
        synchronized(pending) {
            if (closed) throw RejectedExecutionException("Etapa encerrada: $name")
            if (!recursive) {
                pending.addLast(task)
                if (running >= threads) return task
                running++
            }
        }
        when {
            recursive -> task.run()
            slots.tryAcquire() -> pool.execute {
                try { drain() } finally { slots.release() }
            }
            else -> drain()
        }
        return task
    }

    private fun drain() {
        val previous = current.get()
        current.set(this)
        try {
            while (true) {
                val next = synchronized(pending) {
                    pending.pollFirst() ?: run { running--; return }
                }
                next.run()
            }
        } finally {
            current.set(previous)
        }
    }

    override fun close() {
        synchronized(pending) { closed = true }
    }

    companion object {
        internal const val MAX_WORKERS = 16
        private val sequence = AtomicInteger()
        private val current = ThreadLocal<StageExecutor>()
        private val slots = Semaphore(MAX_WORKERS)
        private val pool = ThreadPoolExecutor(
            MAX_WORKERS, MAX_WORKERS, 20L, TimeUnit.SECONDS,
            LinkedBlockingQueue(), namedDaemonFactory("stage"),
        ).apply { allowCoreThreadTimeOut(true) }

        // Produtor e transformador dependem um do outro. Nunca iniciar apenas um deles.
        fun launchPipeline(producer: () -> Unit, transformer: () -> Unit): Pair<Future<*>, Future<*>>? {
            if (!slots.tryAcquire(2)) return null
            fun launch(stage: () -> Unit) = pool.submit {
                try { stage() } finally { slots.release() }
            }
            return launch(producer) to launch(transformer)
        }

        fun namedDaemonFactory(name: String) = ThreadFactory { runnable ->
            Thread(runnable, "pkg-$name-${sequence.incrementAndGet()}").apply { isDaemon = true }
        }
    }
}

/** Aguarda o resultado, propagando a exceção original da tarefa (sem o invólucro). */
internal fun <T> Future<T>.await(): T = try {
    get()
} catch (e: ExecutionException) {
    throw e.cause ?: e
}

/** Sinaliza que outra etapa do pipeline falhou (a exceção original é relançada pelo chamador). */
internal class PipelineAbortedException : RuntimeException("Pipeline interrompido") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * Pipeline de 3 etapas sobre [bufferCount] `DirectByteBuffer`s de [chunkSize] bytes que circulam
 * entre filas FIFO (ordem estrita garantida: um único produtor, uma única thread por etapa):
 *
 * 1. **produção** (thread própria): leitura do disco direto nos buffers;
 * 2. **transformação** (thread própria): criptografia in-place (`xorDirect`);
 * 3. **consumo** (thread chamadora): gravação + hashes, devolvendo o buffer ao pool livre.
 *
 * Qualquer exceção (inclusive cancelamento) em qualquer etapa interrompe as demais em até
 * [POLL_MILLIS] e é relançada intacta por [run]; todas as threads terminam antes do retorno.
 */
internal class DirectBufferPipeline(
    chunkSize: Int,
    bufferCount: Int = DEFAULT_BUFFERS,
    private val cancellation: CancellationToken = CancellationToken.NONE,
) {
    /** Unidade de trabalho. `buffer` vai de 0 até [length]; [inline] transporta bytes já prontos. */
    class Batch internal constructor(val buffer: ByteBuffer, internal val isEnd: Boolean = false) {
        var length = 0
        var rel = 0L
        var psp = false
        var transform = false
        var inline: ByteArray? = null
        var label = ""
        var index = 0
        var attachment: Any? = null

        internal fun reset() {
            buffer.clear()
            length = 0
            rel = 0L
            psp = false
            transform = false
            inline = null
            label = ""
            index = 0
            attachment = null
        }

        /** Visão `[0, length)` independente da posição/limite do buffer. */
        fun view(): ByteBuffer = buffer.duplicate().also {
            it.clear()
            it.limit(length)
        }
    }

    private val free = LinkedBlockingQueue<Batch>()
    private val filled = LinkedBlockingQueue<Batch>()
    private val ready = LinkedBlockingQueue<Batch>()
    private val failure = AtomicReference<Throwable?>()
    private val endMarker = Batch(ByteBuffer.allocate(0), isEnd = true)
    private val pooled = ArrayList<ByteBuffer>(bufferCount)

    init {
        require(bufferCount >= 2) { "O pipeline precisa de ao menos 2 buffers" }
        repeat(bufferCount) {
            val buf = DirectBufferPool.acquire(chunkSize)
            pooled += buf
            free.add(Batch(buf))
        }
    }

    /** (Produtor) Obtém um buffer livre e limpo, aguardando a etapa de consumo liberar um. */
    fun acquire(): Batch = take(free).also { it.reset() }

    /** (Produtor) Envia o lote para as próximas etapas, em ordem. */
    fun emit(batch: Batch) {
        val inline = inlineConsumer
        if (inline == null) filled.put(batch) else {
            inline(batch)
            free.add(batch)
        }
    }

    private var inlineConsumer: ((Batch) -> Unit)? = null

    private fun <T : Any> take(queue: BlockingQueue<T>): T {
        while (true) {
            if (failure.get() != null) throw PipelineAbortedException()
            val item = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
            if (failure.get() != null) throw PipelineAbortedException()
            if (item != null) return item
            if (cancellation.isCancelled) cancellation.throwIfCancelled()
        }
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (_: PipelineAbortedException) {
            // Outra etapa já registrou a falha original.
        } catch (t: Throwable) {
            if (failure.compareAndSet(null, t)) {
                free.offer(endMarker)
                filled.offer(endMarker)
                ready.offer(endMarker)
            }
        }
    }

    fun run(
        produce: (DirectBufferPipeline) -> Unit,
        transform: (Batch) -> Unit,
        consume: (Batch) -> Unit,
    ) {
        fun applyTransform(batch: Batch) {
            if (!batch.isEnd && batch.transform && batch.inline == null && batch.length > 0) transform(batch)
        }
        try {
            val stages = StageExecutor.launchPipeline(producer = {
                guarded {
                    produce(this)
                    filled.put(endMarker)
                }
            }, transformer = {
                guarded {
                    while (true) {
                        val batch = take(filled)
                        applyTransform(batch)
                        ready.put(batch)
                        if (batch.isEnd) break
                    }
                }
            })
            if (stages == null) {
                // Sob saturação, o próprio produtor transforma e consome na ordem de emissão.
                inlineConsumer = { batch ->
                    cancellation.throwIfCancelled()
                    applyTransform(batch)
                    consume(batch)
                }
                produce(this)
                return
            }
            val (producer, transformer) = stages
            try {
                guarded {
                    while (true) {
                        val batch = take(ready)
                        if (batch.isEnd) break
                        consume(batch)
                        free.put(batch)
                    }
                }
            } finally {
                if (failure.get() != null) {
                    // Garante que as etapas auxiliares deixem de tocar os buffers antes de devolvê-los ao pool.
                    runCatching { producer.get() }
                    runCatching { transformer.get() }
                } else {
                    producer.await()
                    transformer.await()
                }
            }
        } finally {
            inlineConsumer = null
            pooled.forEach { DirectBufferPool.release(it) }
            pooled.clear()
        }
        failure.get()?.let { throw it }
    }

    companion object {
        const val DEFAULT_BUFFERS = 4
        private const val POLL_MILLIS = 20L
    }
}

/**
 * Limita notificações de progresso: notifica quando passaram >= [intervalMillis] ou quando o
 * progresso avançou >= [minBytes] desde a última notificação (na prática, uma vez por flush de
 * buffer). Evita uma notificação por arquivo minúsculo em pastas com milhares de arquivos.
 */
internal class ProgressThrottle(
    private val listener: TaskProgressListener?,
    private val intervalMillis: Long = 50L,
    private val minBytes: Long = 1024L * 1024,
) {
    private var lastTime = Long.MIN_VALUE
    private var lastBytes = Long.MIN_VALUE

    fun report(bytes: Long, force: Boolean = false, progress: () -> TaskProgress) {
        val l = listener ?: return
        val now = System.nanoTime() / 1_000_000L
        val due = force || lastTime == Long.MIN_VALUE || now - lastTime >= intervalMillis ||
            bytes - lastBytes >= minBytes || bytes < lastBytes
        if (!due) return
        lastTime = now
        lastBytes = bytes
        l.onProgress(progress())
    }
}
