package dev.celldroid.core.net

import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.ProgressThrottle
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater

data class LanSendRequest(
    val host: String,
    val port: Int = LanLoaderClient.DEFAULT_PORT,
    val fileName: String,
    val payloadBytes: ByteArray,
    val arguments: List<String> = emptyList(),
    val compressWithZlib: Boolean = true,
    val connectTimeoutMs: Int = 5_000,
    val writeTimeoutMs: Int = 15_000,
)

data class LanSendResult(
    val host: String,
    val port: Int,
    val fileName: String,
    val originalBytes: Long,
    val sentBytes: Long,
    val compressed: Boolean,
    val argsBytes: Int,
    val elapsedMs: Long,
)

/**
 * Cliente para envio de executáveis na rede local usando o protocolo TCP `HAXX` v0.5 (porta padrão `4299`),
 * compatível com o receptor aberto de carregamento por rede.
 */
object LanLoaderClient {
    const val DEFAULT_PORT = 4299
    const val PROTOCOL_MAJOR = 0
    const val PROTOCOL_MINOR = 5
    const val HEADER_SIZE = 16
    const val MAX_ARGS_BYTES = 1024
    const val CHUNK_SIZE = 4096
    private const val TRANSFER_CHUNK_BYTES = 64 * 1024
    private const val MAX_ZLIB_BYTES = 16 * 1024 * 1024
    private const val ZLIB_LEVEL = 3
    private const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
    private const val DEFAULT_WRITE_TIMEOUT_MS = 15_000

    internal data class PreparedTransfer(
        val header: ByteArray,
        val payloadToSend: ByteArray,
        val argsBytes: ByteArray,
        val compressed: Boolean,
    )

    private fun streamSocketTransfer(
        host: String,
        port: Int,
        fileName: String,
        originalBytes: Long,
        sentBytes: Long,
        compressed: Boolean,
        header: ByteArray,
        argsBytes: ByteArray,
        connectTimeoutMs: Int,
        writeTimeoutMs: Int,
        startedMs: Long,
        cancellation: CancellationToken,
        writePayload: (OutputStream) -> Unit,
    ): LanSendResult {
        cancellation.throwIfCancelled()
        Socket().use { socket ->
            socket.tcpNoDelay = true
            runCatching { socket.sendBufferSize = TRANSFER_CHUNK_BYTES }
            require(writeTimeoutMs > 0) { "Tempo de escrita inválido" }
            val writingSince = AtomicLong(0)
            val timedOut = AtomicBoolean()
            val watchdog = Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "pkgstudio-lan-watchdog").apply { isDaemon = true }
            }
            try {
                watchdog.scheduleWithFixedDelay({
                    val start = writingSince.get()
                    if (start != 0L && System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(writeTimeoutMs.toLong()) &&
                        writingSince.compareAndSet(start, 0L)) {
                        timedOut.set(true)
                    }
                    if (timedOut.get() || cancellation.isCancelled) runCatching { socket.close() }
                }, 25, 25, TimeUnit.MILLISECONDS)
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                val stream = socket.getOutputStream()
                val out = object : OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()))
                    override fun write(bytes: ByteArray, off: Int, len: Int) {
                        cancellation.throwIfCancelled()
                        writingSince.set(System.nanoTime())
                        try {
                            stream.write(bytes, off, len)
                        } finally {
                            writingSince.set(0L)
                        }
                    }
                }
                out.write(header)
                writePayload(out)
                if (argsBytes.isNotEmpty()) out.write(argsBytes)
                stream.flush()
                cancellation.throwIfCancelled()
                if (timedOut.get()) throw SocketTimeoutException()
            } catch (e: IOException) {
                cancellation.throwIfCancelled()
                if (timedOut.get()) throw SocketTimeoutException("Tempo esgotado no envio pela rede local")
                throw e
            } finally {
                watchdog.shutdownNow()
            }
        }
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        return LanSendResult(
            host = host,
            port = port,
            fileName = File(fileName).name,
            originalBytes = originalBytes,
            sentBytes = sentBytes,
            compressed = compressed,
            argsBytes = argsBytes.size,
            elapsedMs = elapsed,
        )
    }

    fun send(
        request: LanSendRequest,
        progressListener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): LanSendResult {
        val host = request.host.trim()
        require(host.isNotEmpty()) { "Informe o endereço IP do console" }
        require(request.port in 1..65535) { "Porta inválida: ${request.port}" }
        require(request.fileName.isNotBlank()) { "Nome do arquivo inválido" }
        require(request.payloadBytes.isNotEmpty()) { "O arquivo selecionado está vazio" }

        val started = System.currentTimeMillis()
        cancellation.throwIfCancelled()
        progressListener?.onProgress(
            TaskProgress(
                stage = TaskStage.PREPARING,
                bytesProcessed = 0L,
                totalBytes = request.payloadBytes.size.toLong(),
                currentItem = request.fileName,
            ),
        )

        val prepared = prepareTransfer(
            fileName = request.fileName,
            payloadBytes = request.payloadBytes,
            arguments = request.arguments,
            compressWithZlib = request.compressWithZlib,
        )

        val payloadLen = prepared.payloadToSend.size.toLong()
        val throttle = ProgressThrottle(progressListener, intervalMillis = 50L, minBytes = 256L * 1024)
        return streamSocketTransfer(
            host = host,
            port = request.port,
            fileName = request.fileName,
            originalBytes = request.payloadBytes.size.toLong(),
            sentBytes = payloadLen,
            compressed = prepared.compressed,
            header = prepared.header,
            argsBytes = prepared.argsBytes,
            connectTimeoutMs = request.connectTimeoutMs,
            writeTimeoutMs = request.writeTimeoutMs,
            startedMs = started,
            cancellation = cancellation,
        ) { out ->
            var sent = 0
            while (sent < prepared.payloadToSend.size) {
                cancellation.throwIfCancelled()
                val chunk = minOf(TRANSFER_CHUNK_BYTES, prepared.payloadToSend.size - sent)
                out.write(prepared.payloadToSend, sent, chunk)
                sent += chunk
                throttle.report(sent.toLong(), force = sent == prepared.payloadToSend.size) {
                    TaskProgress(
                        stage = TaskStage.FINALIZING,
                        bytesProcessed = sent.toLong(),
                        totalBytes = payloadLen,
                        currentItem = request.fileName,
                    )
                }
            }
        }
    }

    fun sendFile(
        host: String,
        file: File,
        port: Int = DEFAULT_PORT,
        arguments: List<String> = emptyList(),
        compressWithZlib: Boolean = true,
        progressListener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): LanSendResult {
        val cleanHost = host.trim()
        require(cleanHost.isNotEmpty()) { "Informe o endereço IP do console" }
        require(port in 1..65535) { "Porta inválida: $port" }
        if (!file.isFile) throw IOException("Arquivo não encontrado: ${file.name}")
        val fileSize = file.length()
        require(fileSize > 0L) { "O arquivo selecionado está vazio" }
        if (fileSize > Int.MAX_VALUE.toLong()) {
            throw IOException("Arquivo excede o limite do protocolo HAXX (2 GiB)")
        }

        val started = System.currentTimeMillis()
        cancellation.throwIfCancelled()
        val argsBytes = encodeArgs(file.name, arguments)
        progressListener?.onProgress(
            TaskProgress(
                stage = TaskStage.PREPARING,
                bytesProcessed = 0L,
                totalBytes = fileSize,
                currentItem = file.name,
            ),
        )

        val head4 = ByteArray(4)
        val headRead = FileInputStream(file).use { fis ->
            var total = 0
            while (total < 4) {
                val n = fis.read(head4, total, 4 - total)
                if (n < 0) break
                total += n
            }
            total
        }
        val isZip = headRead >= 4 && isZipArchive(head4)
        val compressedPayload = if (compressWithZlib && fileSize <= MAX_ZLIB_BYTES && !isZip) {
            compressFileOrNull(file, fileSize, cancellation)
        } else {
            null
        }

        val throttle = ProgressThrottle(progressListener, intervalMillis = 50L, minBytes = 256L * 1024)
        if (compressedPayload != null) {
            val sentLen = compressedPayload.size
            val header = encodeHeader(argsBytes.size, sentLen, fileSize.toInt())
            return streamSocketTransfer(
                host = cleanHost,
                port = port,
                fileName = file.name,
                originalBytes = fileSize,
                sentBytes = sentLen.toLong(),
                compressed = true,
                header = header,
                argsBytes = argsBytes,
                connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
                writeTimeoutMs = DEFAULT_WRITE_TIMEOUT_MS,
                startedMs = started,
                cancellation = cancellation,
            ) { out ->
                var sent = 0
                while (sent < sentLen) {
                    cancellation.throwIfCancelled()
                    val chunk = minOf(TRANSFER_CHUNK_BYTES, sentLen - sent)
                    out.write(compressedPayload, sent, chunk)
                    sent += chunk
                    throttle.report(sent.toLong(), force = sent == sentLen) {
                        TaskProgress(
                            stage = TaskStage.FINALIZING,
                            bytesProcessed = sent.toLong(),
                            totalBytes = sentLen.toLong(),
                            currentItem = file.name,
                        )
                    }
                }
            }
        }

        val header = encodeHeader(argsBytes.size, fileSize.toInt(), 0)
        return streamSocketTransfer(
            host = cleanHost,
            port = port,
            fileName = file.name,
            originalBytes = fileSize,
            sentBytes = fileSize,
            compressed = false,
            header = header,
            argsBytes = argsBytes,
            connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
            writeTimeoutMs = DEFAULT_WRITE_TIMEOUT_MS,
            startedMs = started,
            cancellation = cancellation,
        ) { out ->
            val buf = ByteArray(TRANSFER_CHUNK_BYTES)
            var sent = 0L
            FileInputStream(file).use { fis ->
                while (sent < fileSize) {
                    cancellation.throwIfCancelled()
                    val want = minOf(buf.size.toLong(), fileSize - sent).toInt()
                    val n = fis.read(buf, 0, want)
                    if (n < 0) throw IOException("Arquivo alterado durante o envio: ${file.name}")
                    if (n == 0) continue
                    out.write(buf, 0, n)
                    sent += n
                    throttle.report(sent, force = sent == fileSize) {
                        TaskProgress(
                            stage = TaskStage.FINALIZING,
                            bytesProcessed = sent,
                            totalBytes = fileSize,
                            currentItem = file.name,
                        )
                    }
                }
            }
        }
    }

    private fun compressFileOrNull(
        file: File,
        fileSize: Long,
        cancellation: CancellationToken,
    ): ByteArray? {
        val deflater = Deflater(ZLIB_LEVEL)
        try {
            val initCap = minOf(maxOf((fileSize / 2).toInt(), 16 * 1024), 4 * 1024 * 1024)
            val baos = ByteArrayOutputStream(initCap)
            val inBuf = ByteArray(TRANSFER_CHUNK_BYTES)
            val outBuf = ByteArray(32 * 1024)
            var aborted = false
            FileInputStream(file).use { fis ->
                while (true) {
                    cancellation.throwIfCancelled()
                    val read = fis.read(inBuf)
                    if (read < 0) break
                    if (read == 0) continue
                    deflater.setInput(inBuf, 0, read)
                    while (!deflater.needsInput()) {
                        val n = deflater.deflate(outBuf)
                        if (n > 0) {
                            if (baos.size() + n >= fileSize) {
                                aborted = true
                                break
                            }
                            baos.write(outBuf, 0, n)
                        } else {
                            break
                        }
                    }
                    if (aborted) break
                }
            }
            if (!aborted) {
                deflater.finish()
                while (!deflater.finished()) {
                    val n = deflater.deflate(outBuf)
                    if (n > 0) {
                        if (baos.size() + n >= fileSize) {
                            aborted = true
                            break
                        }
                        baos.write(outBuf, 0, n)
                    } else {
                        break
                    }
                }
            }
            return if (!aborted && deflater.finished() && baos.size() < fileSize) baos.toByteArray() else null
        } finally {
            deflater.end()
        }
    }

    internal fun prepareTransfer(
        fileName: String,
        payloadBytes: ByteArray,
        arguments: List<String>,
        compressWithZlib: Boolean,
    ): PreparedTransfer {
        val argsBytes = encodeArgs(fileName, arguments)
        val shouldCompress = compressWithZlib && payloadBytes.size <= MAX_ZLIB_BYTES && !isZipArchive(payloadBytes)
        val compressedCandidate = if (shouldCompress) zlibCompress(payloadBytes) else null
        val useCompressed = compressedCandidate != null && compressedCandidate.size < payloadBytes.size
        val payloadToSend = if (useCompressed) compressedCandidate!! else payloadBytes
        val uncompressedLen = if (useCompressed) payloadBytes.size else 0
        val header = encodeHeader(argsBytes.size, payloadToSend.size, uncompressedLen)
        return PreparedTransfer(
            header = header,
            payloadToSend = payloadToSend,
            argsBytes = argsBytes,
            compressed = useCompressed,
        )
    }

    internal fun encodeHeader(argsLen: Int, sentLen: Int, uncompressedLen: Int): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put('H'.code.toByte())
        buf.put('A'.code.toByte())
        buf.put('X'.code.toByte())
        buf.put('X'.code.toByte())
        buf.put(PROTOCOL_MAJOR.toByte())
        buf.put(PROTOCOL_MINOR.toByte())
        buf.putShort(argsLen.toShort())
        buf.putInt(sentLen)
        buf.putInt(uncompressedLen)
        return buf.array()
    }

    internal fun encodeArgs(fileName: String, arguments: List<String>): ByteArray {
        val cleanName = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { fileName }
        val tokens = listOf(cleanName) + arguments.map { it.trim() }.filter { it.isNotEmpty() }
        val baos = ByteArrayOutputStream()
        for (tok in tokens) {
            baos.write(tok.toByteArray(Charsets.UTF_8))
            baos.write(0)
        }
        val bytes = baos.toByteArray()
        require(bytes.size <= MAX_ARGS_BYTES) {
            "Argumentos excedem o limite de $MAX_ARGS_BYTES bytes (${bytes.size} bytes)"
        }
        return bytes
    }

    internal fun isZipArchive(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 'P'.code.toByte() &&
            bytes[1] == 'K'.code.toByte() &&
            bytes[2] == 3.toByte() &&
            bytes[3] == 4.toByte()

    private fun zlibCompress(input: ByteArray): ByteArray {
        val deflater = Deflater(ZLIB_LEVEL)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(minOf(maxOf(input.size / 2, 16 * 1024), 4 * 1024 * 1024))
            val tmp = ByteArray(32 * 1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(tmp)
                if (count <= 0 || out.size() + count >= input.size) return input
                out.write(tmp, 0, count)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }
}
