package dev.celldroid.core.net

import dev.celldroid.core.catalog.CatalogPackageEntry
import dev.celldroid.core.catalog.CatalogTabTarget
import dev.celldroid.core.catalog.PkgCatalogExporter
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgRuntimeMemory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class LanServedPackage(
    val entry: CatalogPackageEntry,
    val file: File,
    val coverBytes: ByteArray? = null,
)

data class LanCatalogServerState(
    val isRunning: Boolean = false,
    val boundPort: Int = 0,
    val hostAddress: String = "",
    val catalogUrl: String = "",
    val sourcesUrl: String = "",
    val tab: CatalogTabTarget = CatalogTabTarget.HOMEBREW,
    val servedCount: Int = 0,
    val activeConnections: Int = 0,
    val bytesServed: Long = 0L,
    val lastRequest: String = "",
    val errorMessage: String? = null,
)

/**
 * Servidor HTTP/1.1 somente leitura para servir uma pasta local de pacotes `.pkg` e listas JSON
 * compatíveis com clientes na rede local (suporta `GET`, `HEAD` e `Range` para 4+ conexões).
 */
class LanCatalogServer(private val bindAddress: String? = null) {
    private val _state = MutableStateFlow(LanCatalogServerState())
    val state: StateFlow<LanCatalogServerState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private val activeConnections = AtomicInteger(0)
    private val bytesServed = AtomicLong(0L)
    private val openSockets = Collections.synchronizedSet(HashSet<Socket>())

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    @Volatile
    private var lastRequest: String = ""

    @Volatile
    private var catalogJsonBytes: ByteArray = ByteArray(0)

    @Volatile
    private var sourcesJsonBytes: ByteArray = ByteArray(0)

    @Volatile
    private var indexHtmlBytes: ByteArray = ByteArray(0)

    @Volatile
    private var activeTab: CatalogTabTarget = CatalogTabTarget.HOMEBREW

    @Volatile
    private var packagesById: Map<String, LanServedPackage> = emptyMap()

    @Volatile
    private var activeEngine: PkgCryptoEngine = JvmPkgCryptoEngine()

    @Volatile
    private var ioBufferBytes: Int = SMALL_IO_BUFFER_BYTES

    @Volatile
    private var lastPublishNanos: Long = 0L

    fun start(
        port: Int,
        advertisedHost: String,
        tab: CatalogTabTarget,
        packages: List<LanServedPackage>,
        bindAddress: String,
        engine: PkgCryptoEngine? = null,
    ): LanCatalogServerState = start(port, advertisedHost, tab, packages, InetAddress.getByName(bindAddress), engine)

    @Synchronized
    fun start(
        port: Int,
        advertisedHost: String,
        tab: CatalogTabTarget,
        packages: List<LanServedPackage>,
        bindAddress: InetAddress? = this.bindAddress?.let { InetAddress.getByName(it) },
        engine: PkgCryptoEngine? = null,
    ): LanCatalogServerState {
        require(port == 0 || port in 1..65535) { "Porta HTTP inválida: $port" }
        stop()

        val socket = try {
            if (bindAddress != null) {
                ServerSocket(port, 50, bindAddress)
            } else {
                ServerSocket(port, 50)
            }
        } catch (t: Throwable) {
            val failed = LanCatalogServerState(
                isRunning = false,
                tab = tab,
                errorMessage = t.message ?: "Não foi possível abrir a porta HTTP $port.",
            )
            _state.value = failed
            throw t
        }

        val bound = socket.localPort
        val host = advertisedHost.trim().ifEmpty { "127.0.0.1" }
        val baseUrl = "http://$host:$bound"
        val catalogUrl = "$baseUrl/${tab.jsonFileName}"
        val sourcesUrl = "$baseUrl/pkg-manager-sources.json"

        val constrained = PkgRuntimeMemory.isConstrainedMemoryBudget()
        ioBufferBytes = if (constrained) SMALL_IO_BUFFER_BYTES else LARGE_IO_BUFFER_BYTES
        val coverBudget = if (constrained) CONSTRAINED_COVER_CACHE_BYTES else DEFAULT_COVER_CACHE_BYTES
        val workerCount = if (constrained) 4 else 8
        activeEngine = engine ?: JvmPkgCryptoEngine()

        var cachedCoverBytes = 0L
        val boundedPackages = packages.map { item ->
            val cover = item.coverBytes
            if (cover != null && cover.isNotEmpty() && cachedCoverBytes + cover.size.toLong() <= coverBudget) {
                cachedCoverBytes += cover.size.toLong()
                item
            } else {
                item.copy(coverBytes = null)
            }
        }

        val entries = boundedPackages.map { it.entry }
        catalogJsonBytes = PkgCatalogExporter.buildDataJson(entries, baseUrl).toByteArray(Charsets.UTF_8)
        sourcesJsonBytes = PkgCatalogExporter.buildSourcesJson(tab, catalogUrl).toByteArray(Charsets.UTF_8)
        indexHtmlBytes = buildIndexHtml(baseUrl, tab, boundedPackages).toByteArray(Charsets.UTF_8)
        packagesById = boundedPackages.associateBy { it.entry.id }
        activeTab = tab

        bytesServed.set(0L)
        activeConnections.set(0)
        lastRequest = ""
        serverSocket = socket

        val pool = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "pkgstudio-lan-http").apply { isDaemon = true }
        }
        workerPool = pool
        running.set(true)

        val initial = LanCatalogServerState(
            isRunning = true,
            boundPort = bound,
            hostAddress = host,
            catalogUrl = catalogUrl,
            sourcesUrl = sourcesUrl,
            tab = tab,
            servedCount = boundedPackages.size,
            activeConnections = 0,
            bytesServed = 0L,
            lastRequest = "",
            errorMessage = null,
        )
        _state.value = initial

        val loop = Thread({
            while (running.get() && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    break
                }
                if (!running.get()) {
                    runCatching { client.close() }
                    break
                }
                openSockets.add(client)
                try {
                    pool.execute { handleClient(client) }
                } catch (_: Throwable) {
                    openSockets.remove(client)
                    runCatching { client.close() }
                }
            }
        }, "pkgstudio-lan-accept").apply { isDaemon = true }
        acceptThread = loop
        loop.start()
        return initial
    }

    @Synchronized
    fun stop() {
        running.set(false)
        val ss = serverSocket
        serverSocket = null
        runCatching { ss?.close() }

        val snapshot = synchronized(openSockets) { openSockets.toList() }
        snapshot.forEach { sock -> runCatching { sock.close() } }
        openSockets.clear()

        val pool = workerPool
        workerPool = null
        pool?.shutdownNow()

        acceptThread?.let { t ->
            if (t !== Thread.currentThread()) {
                runCatching { t.join(500) }
            }
        }
        acceptThread = null
        runCatching { pool?.awaitTermination(500, TimeUnit.MILLISECONDS) }
        activeConnections.set(0)

        _state.update { cur ->
            cur.copy(
                isRunning = false,
                boundPort = 0,
                activeConnections = 0,
            )
        }
    }

    private fun handleClient(client: Socket) {
        activeConnections.incrementAndGet()
        publishState()
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream(), ioBufferBytes)

            val requestLine = readHttpLine(input) ?: return
            val parts = requestLine.trim().split(' ').filter { it.isNotEmpty() }
            if (parts.size < 2) {
                writeTextResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Bad Request", headOnly = false)
                return
            }
            val method = parts[0].uppercase()
            val rawTarget = parts[1]

            val headers = HashMap<String, String>()
            var count = 0
            while (true) {
                val line = readHttpLine(input) ?: break
                if (line.isEmpty()) break
                if (++count > 64) throw HeaderLimitExceeded()
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[name] = value
                }
            }

            lastRequest = "$method $rawTarget"
            publishState()

            if (method != "GET" && method != "HEAD") {
                writeTextResponse(
                    output,
                    405,
                    "Method Not Allowed",
                    "text/plain; charset=utf-8",
                    "Method Not Allowed",
                    headOnly = false,
                )
                return
            }
            val headOnly = method == "HEAD"
            val rawPath = rawTarget.substringBefore('?')
            val path = decodeUriPath(rawPath) ?: run {
                writeTextResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found", headOnly)
                return
            }

            when {
                path == "/" || path == "/index.html" -> {
                    writeBytesResponse(output, 200, "OK", "text/html; charset=utf-8", indexHtmlBytes, headOnly)
                }
                path == "/pkg-manager-sources.json" -> {
                    writeBytesResponse(output, 200, "OK", "application/json; charset=utf-8", sourcesJsonBytes, headOnly)
                }
                path == "/catalog.json" || path == "/${activeTab.jsonFileName}" -> {
                    writeBytesResponse(output, 200, "OK", "application/json; charset=utf-8", catalogJsonBytes, headOnly)
                }
                path.startsWith("/covers/") && path.endsWith(".png") -> {
                    val id = path.removePrefix("/covers/").removeSuffix(".png")
                    val pkg = packagesById[id]
                    val cover = pkg?.coverBytes ?: if (pkg?.entry?.hasCover == true && pkg.file.isFile) {
                        runCatching { PkgInspector(activeEngine).inspect(pkg.file).icon0 }.getOrNull()
                    } else {
                        null
                    }
                    if (cover != null && cover.isNotEmpty()) {
                        writeBytesResponse(output, 200, "OK", "image/png", cover, headOnly)
                    } else {
                        writeTextResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found", headOnly)
                    }
                }
                path.startsWith("/files/") -> {
                    val rest = path.removePrefix("/files/")
                    val id = rest.substringBefore('/')
                    val pkg = packagesById[id]
                    if (pkg == null || !pkg.file.isFile) {
                        writeTextResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found", headOnly)
                    } else {
                        servePackageFile(output, pkg, headers["range"], headOnly)
                    }
                }
                else -> {
                    writeTextResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found", headOnly)
                }
            }
        } catch (_: HeaderLimitExceeded) {
            runCatching {
                writeTextResponse(client.getOutputStream(), 431, "Request Header Fields Too Large",
                    "text/plain; charset=utf-8", "", headOnly = true)
            }
        } catch (_: EOFException) {
            // Cliente fechou conexão
        } catch (_: IOException) {
            // Socket fechado durante transferência ou timeout
        } finally {
            openSockets.remove(client)
            runCatching { client.close() }
            activeConnections.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
            publishState()
        }
    }

    private fun servePackageFile(
        output: OutputStream,
        pkg: LanServedPackage,
        rangeHeader: String?,
        headOnly: Boolean,
    ) {
        val file = pkg.file
        val total = file.length()
        val safeFilename = pkg.entry.fileName.filterNot { it.isISOControl() }.replace('\\', '_').replace('"', '_')

        val rangeResult = parseByteRange(rangeHeader, total)
        when (rangeResult) {
            is ParsedRange.Unsatisfiable -> {
                val headers = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Range: bytes */$total\r\n")
                    append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(Charsets.US_ASCII))
                output.flush()
                return
            }
            is ParsedRange.Partial -> {
                val len = (rangeResult.end - rangeResult.start) + 1L
                val headers = buildString {
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Type: application/octet-stream\r\n")
                    append("Content-Disposition: attachment; filename=\"$safeFilename\"\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Range: bytes ${rangeResult.start}-${rangeResult.end}/$total\r\n")
                    append("Content-Length: $len\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(Charsets.US_ASCII))
                if (!headOnly && len > 0L) {
                    streamFileRange(output, file, rangeResult.start, len)
                }
                output.flush()
            }
            ParsedRange.Full -> {
                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/octet-stream\r\n")
                    append("Content-Disposition: attachment; filename=\"$safeFilename\"\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: $total\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(Charsets.US_ASCII))
                if (!headOnly && total > 0L) {
                    streamFileRange(output, file, 0L, total)
                }
                output.flush()
            }
        }
    }

    private fun streamFileRange(output: OutputStream, file: File, start: Long, length: Long) {
        val buf = ByteArray(ioBufferBytes)
        var remaining = length
        var bytesSincePublish = 0L
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            while (remaining > 0L && running.get()) {
                val want = minOf(buf.size.toLong(), remaining).toInt()
                val n = raf.read(buf, 0, want)
                if (n <= 0) break
                output.write(buf, 0, n)
                remaining -= n
                bytesServed.addAndGet(n.toLong())
                bytesSincePublish += n
                if (bytesSincePublish >= 512 * 1024L) {
                    bytesSincePublish = 0L
                    publishState(force = false)
                }
            }
        }
        publishState(force = true)
    }

    private fun writeTextResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: String,
        headOnly: Boolean,
    ) {
        writeBytesResponse(output, code, reason, contentType, body.toByteArray(Charsets.UTF_8), headOnly)
    }

    private fun writeBytesResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        bytes: ByteArray,
        headOnly: Boolean,
    ) {
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (!headOnly && bytes.isNotEmpty()) {
            output.write(bytes)
            bytesServed.addAndGet(bytes.size.toLong())
            publishState()
        }
        output.flush()
    }

    private fun publishState(force: Boolean = true) {
        if (!running.get()) return
        val now = System.nanoTime()
        if (!force && now - lastPublishNanos < PUBLISH_THROTTLE_NANOS) return
        lastPublishNanos = now
        _state.update { cur ->
            if (!cur.isRunning || !running.get()) {
                cur
            } else {
                cur.copy(
                    activeConnections = activeConnections.get().coerceAtLeast(0),
                    bytesServed = bytesServed.get(),
                    lastRequest = lastRequest,
                )
            }
        }
    }

    private class HeaderLimitExceeded : IOException()

    private fun readHttpLine(input: BufferedInputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val ch = input.read()
            if (ch == -1 || ch == '\n'.code) {
                if (sb.endsWith("\r")) sb.setLength(sb.length - 1)
                return if (ch == -1 && sb.isEmpty()) null else sb.toString()
            }
            if (sb.length >= 4096 && (sb.length > 4096 || ch != '\r'.code)) throw HeaderLimitExceeded()
            sb.append(ch.toChar())
        }
    }

    private fun decodeUriPath(rawPath: String): String? {
        return runCatching {
            val plusSafe = rawPath.replace("+", "%2B")
            URLDecoder.decode(plusSafe, Charsets.UTF_8.name())
        }.getOrNull()
    }

    private sealed class ParsedRange {
        data object Full : ParsedRange()
        data class Partial(val start: Long, val end: Long) : ParsedRange()
        data object Unsatisfiable : ParsedRange()
    }

    private fun parseByteRange(rangeHeader: String?, fileSize: Long): ParsedRange {
        if (rangeHeader.isNullOrBlank()) return ParsedRange.Full
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return ParsedRange.Full
        val spec = trimmed.substring(6).trim()
        if (spec.isEmpty() || ',' in spec) return ParsedRange.Full
        if (fileSize <= 0L) return ParsedRange.Unsatisfiable
        val dash = spec.indexOf('-')
        if (dash < 0) return ParsedRange.Unsatisfiable
        val left = spec.substring(0, dash).trim()
        val right = spec.substring(dash + 1).trim()
        return if (left.isEmpty()) {
            val suffix = right.toLongOrNull() ?: return ParsedRange.Unsatisfiable
            if (suffix <= 0L) return ParsedRange.Unsatisfiable
            val start = (fileSize - suffix).coerceAtLeast(0L)
            ParsedRange.Partial(start, fileSize - 1L)
        } else {
            val start = left.toLongOrNull() ?: return ParsedRange.Unsatisfiable
            if (start < 0L || start >= fileSize) return ParsedRange.Unsatisfiable
            val end = if (right.isEmpty()) {
                fileSize - 1L
            } else {
                val parsedEnd = right.toLongOrNull() ?: return ParsedRange.Unsatisfiable
                minOf(parsedEnd, fileSize - 1L)
            }
            if (end < start) return ParsedRange.Unsatisfiable
            ParsedRange.Partial(start, end)
        }
    }

    private fun buildIndexHtml(
        baseUrl: String,
        tab: CatalogTabTarget,
        packages: List<LanServedPackage>,
    ): String = buildString {
        append("<!DOCTYPE html><html lang=\"pt-BR\"><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        append("<title>PKG Studio LAN — ${escapeHtml(tab.label)}</title>")
        append("<style>body{font-family:sans-serif;max-width:860px;margin:24px auto;padding:0 16px;background:#121318;color:#e5e7eb}")
        append("a{color:#7cc4ff}code{background:#1e222b;padding:2px 6px;border-radius:4px}li{margin:8px 0}</style></head><body>")
        append("<h1>PKG Studio — Servidor de Catálogo LAN</h1>")
        append("<p>Lista JSON (${escapeHtml(tab.label)}): <a href=\"/${escapeHtml(tab.jsonFileName)}\"><code>${escapeHtml(baseUrl)}/${escapeHtml(tab.jsonFileName)}</code></a></p>")
        append("<p>Arquivo de fontes USB: <a href=\"/pkg-manager-sources.json\"><code>pkg-manager-sources.json</code></a></p>")
        append("<h2>Pacotes disponíveis (${packages.size})</h2><ul>")
        for (item in packages) {
            val entry = item.entry
            val url = "/files/${PkgCatalogExporter.urlEncodePathSegment(entry.id)}/${PkgCatalogExporter.urlEncodePathSegment(entry.fileName)}"
            append("<li><a href=\"$url\">${escapeHtml(entry.title)}</a> — <code>${escapeHtml(entry.titleId)}</code> (${entry.sizeBytes} bytes)</li>")
        }
        append("</ul></body></html>")
    }

    private fun escapeHtml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '&' -> append("&amp;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    companion object {
        private const val SMALL_IO_BUFFER_BYTES = 64 * 1024
        private const val LARGE_IO_BUFFER_BYTES = 128 * 1024
        private const val CONSTRAINED_COVER_CACHE_BYTES = 4L * 1024 * 1024
        private const val DEFAULT_COVER_CACHE_BYTES = 16L * 1024 * 1024
        private const val PUBLISH_THROTTLE_NANOS = 100_000_000L
    }
}
