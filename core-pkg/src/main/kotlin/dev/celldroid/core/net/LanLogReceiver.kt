package dev.celldroid.core.net

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class LanLogEntry(
    val id: Long,
    val timestampMs: Long,
    val sourceAddress: String,
    val message: String,
)

/**
 * Receptor UDP para mensagens de log enviadas pela rede local (porta padrão `18194`, `tty` / `net_printf`).
 */
class LanLogReceiver(
    val requestedPort: Int = DEFAULT_PORT,
) : Closeable {
    private val stateLock = Any()
    private val running = AtomicBoolean(false)

    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    var boundPort: Int = requestedPort
        private set

    val isRunning: Boolean
        get() = running.get()

    fun start(
        onEntry: (LanLogEntry) -> Unit,
        onError: (Throwable) -> Unit = {},
    ) {
        startInternal(onBatch = { batch -> batch.forEach(onEntry) }, onError = onError, flushIntervalMs = 0L, maxBatchSize = 1)
    }

    fun startBatched(
        onBatch: (List<LanLogEntry>) -> Unit,
        onError: (Throwable) -> Unit = {},
        flushIntervalMs: Long = 50L,
        maxBatchSize: Int = 64,
    ) {
        startInternal(
            onBatch = onBatch,
            onError = onError,
            flushIntervalMs = flushIntervalMs.coerceAtLeast(1L),
            maxBatchSize = maxBatchSize.coerceAtLeast(1),
        )
    }

    private fun startInternal(
        onBatch: (List<LanLogEntry>) -> Unit,
        onError: (Throwable) -> Unit,
        flushIntervalMs: Long,
        maxBatchSize: Int,
    ) = synchronized(stateLock) {
        if (running.get()) return@synchronized
        val batched = maxBatchSize > 1
        val ds = DatagramSocket(null)
        try {
            ds.reuseAddress = true
            ds.soTimeout = SOCKET_TIMEOUT_MS
            ds.bind(InetSocketAddress(requestedPort))
        } catch (t: Throwable) {
            ds.close()
            throw t
        }
        running.set(true)
        boundPort = ds.localPort
        socket = ds
        val thread = Thread(
            {
                val buf = ByteArray(PACKET_BUFFER_BYTES)
                val packet = DatagramPacket(buf, buf.size)
                val pending = ArrayList<LanLogEntry>(maxBatchSize)
                var lastFlushMs = System.currentTimeMillis()
                val batchTimeoutMs = flushIntervalMs.toInt().coerceIn(20, SOCKET_TIMEOUT_MS)
                fun flushPending(now: Long) {
                    if (pending.isNotEmpty()) {
                        onBatch(ArrayList(pending))
                        pending.clear()
                        lastFlushMs = now
                    }
                }
                try {
                    while (running.get() && !ds.isClosed) {
                        if (batched) {
                            val desiredTimeout = if (pending.isEmpty()) SOCKET_TIMEOUT_MS else batchTimeoutMs
                            if (ds.soTimeout != desiredTimeout) {
                                runCatching { ds.soTimeout = desiredTimeout }
                            }
                        }
                        try {
                            packet.length = buf.size
                            ds.receive(packet)
                            val raw = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                            val source = packet.address?.hostAddress ?: "0.0.0.0"
                            val now = System.currentTimeMillis()
                            for (line in splitDatagramLines(raw)) {
                                pending += LanLogEntry(
                                    id = globalEntryId.getAndIncrement(),
                                    timestampMs = now,
                                    sourceAddress = source,
                                    message = line,
                                )
                            }
                            if (!batched || pending.size >= maxBatchSize || (now - lastFlushMs) >= flushIntervalMs) {
                                flushPending(now)
                            }
                        } catch (_: SocketTimeoutException) {
                            if (batched && pending.isNotEmpty()) {
                                flushPending(System.currentTimeMillis())
                            }
                        }
                    }
                } catch (e: SocketException) {
                    if (socket === ds && running.get()) onError(e)
                } catch (t: Throwable) {
                    if (socket === ds && running.get()) onError(t)
                } finally {
                    runCatching { flushPending(System.currentTimeMillis()) }
                    synchronized(stateLock) {
                        ds.close()
                        if (socket === ds) {
                            socket = null
                            workerThread = null
                            running.set(false)
                        }
                    }
                }
            },
            "pkgstudio-udp-log-$boundPort",
        ).apply {
            isDaemon = true
        }
        workerThread = thread
        try {
            thread.start()
        } catch (e: Throwable) {
            ds.close()
            socket = null
            workerThread = null
            running.set(false)
            throw e
        }
    }

    fun stop() {
        val worker = synchronized(stateLock) {
            running.set(false)
            socket?.close()
            socket = null
            workerThread.also { workerThread = null }
        }
        // O finally do receptor também adquire stateLock.
        if (worker != null && Thread.currentThread() !== worker) {
            runCatching { worker.join(700L) }
        }
    }

    override fun close() {
        stop()
    }

    companion object {
        private val globalEntryId = AtomicLong(1L)
        const val DEFAULT_PORT = 18194
        const val PACKET_BUFFER_BYTES = 4096
        private const val SOCKET_TIMEOUT_MS = 250

        internal fun splitDatagramLines(raw: String): List<String> {
            val cleaned = raw.trimEnd('\u0000', '\r', '\n')
            if (cleaned.isEmpty()) return emptyList()
            return cleaned
                .split('\n')
                .map { it.trimEnd('\r', '\u0000') }
                .filter { it.isNotEmpty() }
        }
    }
}
