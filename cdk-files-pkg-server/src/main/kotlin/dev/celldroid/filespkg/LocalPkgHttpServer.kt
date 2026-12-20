package dev.celldroid.filespkg

import dev.celldroid.api.ModuleDocuments
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.BindException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class PkgServerErrorKind {
    INVALID_PORT,
    PORT_IN_USE,
    NON_LOCAL_HOST,
    NO_PACKAGES_TO_SERVE,
    ONLY_PKG_ALLOWED,
    OUTSIDE_ROOT,
    SERVER_RUNNING_MODIFY,
    BIND_FAILED,
}

class PkgServerException(
    val kind: PkgServerErrorKind,
    val detail: String? = null,
    cause: Throwable? = null,
) : IOException(detail ?: kind.name, cause)

data class PkgAliasConflict(
    val originalName: String,
    val assignedAlias: String,
)

data class PkgAddOutcome(
    val addedItems: List<SharedPkgInfo>,
    val conflictsResolved: List<PkgAliasConflict>,
)

data class SharedPkgInfo(
    val id: String,
    val alias: String,
    val originalName: String,
    val sourceLabel: String,
    val sizeBytes: Long,
    val etag: String,
    val downloadUrl: String?,
    val bytesServed: Long,
)

enum class PkgClientTransferStatus {
    IN_PROGRESS,
    /**
     * Indica exclusivamente que todos os bytes solicitados foram entregues via HTTP na rede.
     * Não confirma recebimento final nem instalação concluída no Console.
     */
    HTTP_DELIVERED,
    PARTIAL_RANGE_SERVED,
    INTERRUPTED,
    HEAD_PROBE,
    BLOCKED,
}

data class PkgClientTransferRecord(
    val id: String,
    val remoteAddress: String,
    val method: String,
    val targetLabel: String,
    val status: PkgClientTransferStatus,
    val httpStatus: Int,
    val bytesSent: Long,
    val expectedBytes: Long,
    val resolvedRange: String? = null,
    val resumableViaRange: Boolean = false,
    /** Sempre `true` em entregas HTTP: servir bytes na rede é distinto de instalar no Console. */
    val httpDeliveredOnly: Boolean = true,
    /** Sempre `false`: o protocolo HTTP passivo não confirma instalação concluída no Console. */
    val consoleInstallConfirmed: Boolean = false,
    val timestampMillis: Long = System.currentTimeMillis(),
) {
    val progressFraction: Float?
        get() = if (expectedBytes > 0L) (bytesSent.toDouble() / expectedBytes.toDouble()).toFloat().coerceIn(0f, 1f) else null
}

data class PkgServerSnapshot(
    val isRunning: Boolean = false,
    val sessionId: String? = null,
    val advertisedHost: String = "127.0.0.1",
    val boundPort: Int = 0,
    val baseUrl: String? = null,
    val manifestUrl: String? = null,
    val sharedItems: List<SharedPkgInfo> = emptyList(),
    val activeConnections: Int = 0,
    val totalBytesServed: Long = 0L,
    val clients: List<PkgClientTransferRecord> = emptyList(),
)

/**
 * Servidor HTTP/1.1 local em `java.net.ServerSocket` estritamente limitado aos arquivos `.pkg`
 * selecionados e autorizados pelo usuário na sessão atual.
 *
 * - Nunca mapeia URLs diretamente para diretórios do sistema de arquivos.
 * - Aceita apenas endereços e clientes da rede local (LAN / loopback).
 * - Suporta `GET`, `HEAD` e retomada parcial via `Range: bytes=...` (`206 Partial Content`, `416`).
 * - Revoga os endpoints HTTP e encerra conexões ativas imediatamente em [stop] ou [close].
 */
class LocalPkgHttpServer(
    private val maxConcurrentClients: Int = DEFAULT_MAX_CONCURRENT_CLIENTS,
    private val hostResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
    /** Gancho opcional para testes simularem queda de conexão após determinado número de bytes enviados. */
    internal var transferFaultInjector: ((alias: String, bytesSentSoFar: Long) -> Boolean)? = null,
) : Closeable {

    private sealed interface PkgByteSource {
        val sourceKey: String
        val sourceLabel: String
        fun isAvailable(): Boolean
        fun streamRange(
            startOffset: Long,
            length: Long,
            out: OutputStream,
            onChunkSent: (Int) -> Unit,
        )

        class LocalFile(
            val file: File,
            val allowedRoot: File?,
            override val sourceLabel: String,
        ) : PkgByteSource {
            override val sourceKey: String = "LOCAL:${file.path}"

            override fun isAvailable(): Boolean {
                if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
                if (Files.isSymbolicLink(file.toPath())) return false
                if (!file.isFile) return false
                if (allowedRoot != null) {
                    val cleanRoot = allowedRoot.canonicalPath
                    val cleanFile = runCatching { file.canonicalPath }.getOrNull() ?: return false
                    if (cleanFile != cleanRoot && !cleanFile.startsWith(cleanRoot + File.separator)) {
                        return false
                    }
                }
                return true
            }

            override fun streamRange(
                startOffset: Long,
                length: Long,
                out: OutputStream,
                onChunkSent: (Int) -> Unit,
            ) {
                if (!isAvailable()) throw IOException("Package file unavailable")
                if (length <= 0L) return
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(startOffset)
                    val buf = ByteArray(STREAM_CHUNK_BYTES)
                    var remaining = length
                    while (remaining > 0L) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val read = raf.read(buf, 0, toRead)
                        if (read < 0) throw IOException("Unexpected EOF while streaming package")
                        if (read == 0) continue
                        out.write(buf, 0, read)
                        remaining -= read
                        onChunkSent(read)
                    }
                }
            }
        }

        class SafDocument(
            val uri: String,
            val documents: ModuleDocuments,
            override val sourceLabel: String,
        ) : PkgByteSource {
            override val sourceKey: String = "SAF:$uri"

            override fun isAvailable(): Boolean = runCatching {
                documents.open(uri).close()
                true
            }.getOrDefault(false)

            override fun streamRange(
                startOffset: Long,
                length: Long,
                out: OutputStream,
                onChunkSent: (Int) -> Unit,
            ) {
                if (length <= 0L) return
                documents.open(uri).use { input ->
                    skipFully(input, startOffset)
                    val buf = ByteArray(STREAM_CHUNK_BYTES)
                    var remaining = length
                    while (remaining > 0L) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val read = input.read(buf, 0, toRead)
                        if (read < 0) throw IOException("Unexpected EOF on SAF stream")
                        if (read == 0) continue
                        out.write(buf, 0, read)
                        remaining -= read
                        onChunkSent(read)
                    }
                }
            }
        }
    }

    private class AuthorizedEntry(
        val id: String,
        val alias: String,
        val originalName: String,
        val sizeBytes: Long,
        val modifiedEpochSec: Long,
        val etag: String,
        val source: PkgByteSource,
        val bytesServed: AtomicLong = AtomicLong(0L),
    )

    private class ActiveSession(
        val sessionId: String,
        val serverSocket: ServerSocket,
        val advertisedHost: String,
        val boundPort: Int,
        val baseUrl: String,
        val manifestUrl: String,
        val itemsInOrder: List<AuthorizedEntry>,
        val itemsByAlias: Map<String, AuthorizedEntry>,
        val stoppedDeferred: CompletableDeferred<Unit> = CompletableDeferred(),
    ) {
        val stopping = AtomicBoolean(false)
        val clientSockets = ConcurrentHashMap.newKeySet<Socket>()
        val workerPool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "cdk-pkg-http-$boundPort").apply { isDaemon = true }
        }
    }

    private val lock = Any()
    private val configuredEntries = LinkedHashMap<String, AuthorizedEntry>()
    private var activeSession: ActiveSession? = null
    private var lastAdvertisedHost: String = "127.0.0.1"
    private val activeConnectionsCount = AtomicInteger(0)
    private val totalBytesServedCounter = AtomicLong(0L)
    private val clientRecords = ArrayDeque<PkgClientTransferRecord>()
    private val clientPermits = Semaphore(maxConcurrentClients.coerceIn(1, 8), true)

    private val _state = MutableStateFlow(PkgServerSnapshot())
    val state: StateFlow<PkgServerSnapshot> = _state.asStateFlow()

    val isRunning: Boolean
        get() = synchronized(lock) { activeSession != null }

    fun addLocalFiles(files: List<File>, allowedRoot: File? = null): PkgAddOutcome {
        val cleanRoot = allowedRoot?.canonicalFile
        val added = ArrayList<SharedPkgInfo>()
        val conflicts = ArrayList<PkgAliasConflict>()

        synchronized(lock) {
            ensureEditableLocked()
            for (rawFile in files) {
                if (Files.isSymbolicLink(rawFile.toPath())) {
                    throw PkgServerException(PkgServerErrorKind.OUTSIDE_ROOT, detail = rawFile.name)
                }
                if (cleanRoot != null) {
                    verifyNoSymlinksUnderRoot(rawFile, cleanRoot)
                }
                val canonical = rawFile.canonicalFile
                if (cleanRoot != null) {
                    val inside = canonical.path == cleanRoot.path ||
                        canonical.path.startsWith(cleanRoot.path + File.separator)
                    if (!inside) {
                        throw PkgServerException(PkgServerErrorKind.OUTSIDE_ROOT, detail = rawFile.path)
                    }
                }
                val cleanName = validatePkgFileName(canonical.name)
                if (!canonical.exists() || !canonical.isFile || Files.isSymbolicLink(canonical.toPath())) {
                    throw PkgServerException(PkgServerErrorKind.ONLY_PKG_ALLOWED, detail = cleanName)
                }
                val sourceKey = "LOCAL:${canonical.path}"
                if (configuredEntries.values.any { it.source.sourceKey == sourceKey }) {
                    continue
                }
                val alias = allocateUniqueAliasLocked(cleanName)
                if (alias != cleanName) {
                    conflicts += PkgAliasConflict(originalName = cleanName, assignedAlias = alias)
                }
                val size = canonical.length().coerceAtLeast(0L)
                val modSec = (canonical.lastModified().coerceAtLeast(0L)) / 1000L
                val id = shortId()
                val relLabel = if (cleanRoot != null && canonical.path.startsWith(cleanRoot.path + File.separator)) {
                    "Local:/" + canonical.path.removePrefix(cleanRoot.path + File.separator)
                        .replace(File.separatorChar, '/')
                } else {
                    "Local:/${canonical.name}"
                }
                val entry = AuthorizedEntry(
                    id = id,
                    alias = alias,
                    originalName = cleanName,
                    sizeBytes = size,
                    modifiedEpochSec = modSec,
                    etag = "\"pkg-$id-$size-$modSec\"",
                    source = PkgByteSource.LocalFile(canonical, cleanRoot, relLabel),
                )
                configuredEntries[id] = entry
                added += entry.toInfo(baseUrl = null)
            }
            publishSnapshotLocked()
        }
        return PkgAddOutcome(addedItems = added, conflictsResolved = conflicts)
    }

    fun addSafPackage(
        uri: String,
        displayName: String,
        knownSizeBytes: Long? = null,
        documents: ModuleDocuments,
    ): PkgAddOutcome {
        if (!uri.startsWith("content://") || uri.any { it < ' ' || it == '\u007F' }) {
            throw PkgServerException(PkgServerErrorKind.ONLY_PKG_ALLOWED, detail = displayName)
        }
        val cleanName = validatePkgFileName(displayName)
        val measuredSize = if (knownSizeBytes != null && knownSizeBytes >= 0L) {
            try {
                documents.open(uri).close()
            } catch (e: Throwable) {
                throw PkgServerException(PkgServerErrorKind.ONLY_PKG_ALLOWED, detail = cleanName, cause = e)
            }
            knownSizeBytes
        } else {
            try {
                documents.open(uri).use(::countStreamBytes)
            } catch (e: Throwable) {
                throw PkgServerException(PkgServerErrorKind.ONLY_PKG_ALLOWED, detail = cleanName, cause = e)
            }
        }

        val added = ArrayList<SharedPkgInfo>()
        val conflicts = ArrayList<PkgAliasConflict>()
        synchronized(lock) {
            ensureEditableLocked()
            val sourceKey = "SAF:$uri"
            if (configuredEntries.values.none { it.source.sourceKey == sourceKey }) {
                val alias = allocateUniqueAliasLocked(cleanName)
                if (alias != cleanName) {
                    conflicts += PkgAliasConflict(originalName = cleanName, assignedAlias = alias)
                }
                val id = shortId()
                val nowSec = System.currentTimeMillis() / 1000L
                val entry = AuthorizedEntry(
                    id = id,
                    alias = alias,
                    originalName = cleanName,
                    sizeBytes = measuredSize,
                    modifiedEpochSec = nowSec,
                    etag = "\"pkg-$id-$measuredSize\"",
                    source = PkgByteSource.SafDocument(uri, documents, "USB/SAF:/$cleanName"),
                )
                configuredEntries[id] = entry
                added += entry.toInfo(baseUrl = null)
                publishSnapshotLocked()
            }
        }
        return PkgAddOutcome(addedItems = added, conflictsResolved = conflicts)
    }

    fun removeAuthorizedItems(ids: Set<String>): Int {
        if (ids.isEmpty()) return 0
        synchronized(lock) {
            ensureEditableLocked()
            var removed = 0
            for (id in ids) {
                if (configuredEntries.remove(id) != null) {
                    removed++
                }
            }
            if (removed > 0) publishSnapshotLocked()
            return removed
        }
    }

    fun clearAuthorizedItems() {
        synchronized(lock) {
            ensureEditableLocked()
            if (configuredEntries.isNotEmpty()) {
                configuredEntries.clear()
                publishSnapshotLocked()
            }
        }
    }

    fun start(
        advertisedHost: String = "127.0.0.1",
        requestedPort: Int = DEFAULT_PORT,
    ): PkgServerSnapshot {
        if (requestedPort != 0 && requestedPort !in MIN_USER_PORT..MAX_USER_PORT) {
            throw PkgServerException(PkgServerErrorKind.INVALID_PORT, detail = requestedPort.toString())
        }
        val cleanHost = advertisedHost.trim()
        if (cleanHost.isEmpty() || cleanHost.any { it <= ' ' || it == '\u007F' }) {
            throw PkgServerException(PkgServerErrorKind.NON_LOCAL_HOST, detail = advertisedHost)
        }
        val resolvedAddresses = try {
            hostResolver(cleanHost)
        } catch (e: IOException) {
            throw PkgServerException(PkgServerErrorKind.NON_LOCAL_HOST, detail = cleanHost, cause = e)
        }
        if (resolvedAddresses.isEmpty() || !resolvedAddresses.all(FtpFileClient::isLocalNetworkAddress)) {
            throw PkgServerException(PkgServerErrorKind.NON_LOCAL_HOST, detail = cleanHost)
        }
        val bindAddress = resolvedAddresses.first()

        synchronized(lock) {
            if (activeSession != null) {
                throw PkgServerException(PkgServerErrorKind.SERVER_RUNNING_MODIFY)
            }
            if (configuredEntries.isEmpty()) {
                throw PkgServerException(PkgServerErrorKind.NO_PACKAGES_TO_SERVE)
            }

            val serverSocket = ServerSocket()
            try {
                serverSocket.reuseAddress = true
                serverSocket.bind(InetSocketAddress(bindAddress, requestedPort), ACCEPT_BACKLOG)
            } catch (e: BindException) {
                runCatching { serverSocket.close() }
                throw PkgServerException(PkgServerErrorKind.PORT_IN_USE, detail = requestedPort.toString(), cause = e)
            } catch (e: IOException) {
                runCatching { serverSocket.close() }
                throw PkgServerException(PkgServerErrorKind.BIND_FAILED, detail = e.message, cause = e)
            }

            val boundPort = serverSocket.localPort
            val hostForUrl = formatHostForUrl(bindAddress, cleanHost)
            val baseUrl = "http://$hostForUrl:$boundPort"
            val manifestUrl = "$baseUrl/packages.json"
            val itemsSnapshot = configuredEntries.values.toList()
            itemsSnapshot.forEach { it.bytesServed.set(0L) }
            totalBytesServedCounter.set(0L)
            activeConnectionsCount.set(0)
            clientRecords.clear()
            lastAdvertisedHost = cleanHost

            val session = ActiveSession(
                sessionId = shortId(),
                serverSocket = serverSocket,
                advertisedHost = cleanHost,
                boundPort = boundPort,
                baseUrl = baseUrl,
                manifestUrl = manifestUrl,
                itemsInOrder = itemsSnapshot,
                itemsByAlias = itemsSnapshot.associateBy { it.alias },
            )
            activeSession = session
            publishSnapshotLocked()

            session.workerPool.execute { acceptLoop(session) }
            return _state.value
        }
    }

    /** Aguarda o encerramento da sessão ativa (usado para integrar com `host.tasks.runProgressTask`). */
    suspend fun awaitSessionStopped() {
        val deferred = synchronized(lock) { activeSession?.stoppedDeferred } ?: return
        deferred.await()
    }

    /**
     * Para imediatamente o servidor HTTP, fecha conexões ativas e revoga todos os endpoints
     * publicados na rede. Se [clearAuthorizedList] for `true`, também limpa a seleção em memória.
     */
    fun stop(clearAuthorizedList: Boolean = false) {
        val sessionToStop: ActiveSession?
        synchronized(lock) {
            sessionToStop = activeSession
            activeSession = null
            if (clearAuthorizedList) {
                configuredEntries.clear()
                clientRecords.clear()
                totalBytesServedCounter.set(0L)
            }
            activeConnectionsCount.set(0)
            publishSnapshotLocked()
        }
        if (sessionToStop != null) {
            sessionToStop.stopping.set(true)
            runCatching { sessionToStop.serverSocket.close() }
            for (sock in sessionToStop.clientSockets.toList()) {
                runCatching { sock.close() }
            }
            sessionToStop.clientSockets.clear()
            sessionToStop.workerPool.shutdownNow()
            // A blocked accept can briefly retain the listening socket after close.
            try {
                sessionToStop.workerPool.awaitTermination(250, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            sessionToStop.stoppedDeferred.complete(Unit)
        }
    }

    override fun close() {
        stop(clearAuthorizedList = true)
    }

    private fun acceptLoop(session: ActiveSession) {
        try {
            while (!session.stopping.get() && !session.serverSocket.isClosed) {
                val client = try {
                    session.serverSocket.accept()
                } catch (_: IOException) {
                    if (session.stopping.get() || session.serverSocket.isClosed) break
                    continue
                }
                if (session.stopping.get()) {
                    runCatching { client.close() }
                    break
                }
                session.clientSockets.add(client)
                try {
                    session.workerPool.execute {
                        try {
                            handleClientConnection(session, client)
                        } finally {
                            session.clientSockets.remove(client)
                            runCatching { client.close() }
                        }
                    }
                } catch (_: Throwable) {
                    session.clientSockets.remove(client)
                    runCatching { client.close() }
                }
            }
        } finally {
            session.stoppedDeferred.complete(Unit)
        }
    }

    private fun handleClientConnection(session: ActiveSession, socket: Socket) {
        val remoteIp = socket.inetAddress
        val remoteLabel = remoteIp?.hostAddress ?: "unknown"

        if (remoteIp == null || !FtpFileClient.isLocalNetworkAddress(remoteIp)) {
            recordCompletedClientEvent(
                session = session,
                remoteAddress = remoteLabel,
                method = "CONNECT",
                targetLabel = remoteLabel,
                status = PkgClientTransferStatus.BLOCKED,
                httpStatus = 403,
            )
            runCatching {
                socket.soTimeout = HEADER_READ_TIMEOUT_MS
                BufferedOutputStream(socket.getOutputStream()).use { out ->
                    writeSimpleResponse(out, 403, "Forbidden", "Access denied")
                }
            }
            return
        }

        val acquired = try {
            clientPermits.tryAcquire(PERMIT_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) {
            runCatching {
                BufferedOutputStream(socket.getOutputStream()).use { out ->
                    writeSimpleResponse(out, 503, "Service Unavailable", "Server busy")
                }
            }
            return
        }

        activeConnectionsCount.incrementAndGet()
        publishSnapshot()
        try {
            socket.soTimeout = HEADER_READ_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val out = BufferedOutputStream(socket.getOutputStream(), STREAM_CHUNK_BYTES)

            val request = readHttpRequest(input) ?: return
            val method = request.method
            if (method != "GET" && method != "HEAD") {
                writeSimpleResponse(
                    out = out,
                    code = 405,
                    reason = "Method Not Allowed",
                    bodyText = "Only GET and HEAD are supported",
                    extraHeaders = listOf("Allow" to "GET, HEAD"),
                )
                return
            }

            val rawTarget = request.rawTarget
            if (!isSafeRawRequestTarget(rawTarget)) {
                recordCompletedClientEvent(
                    session = session,
                    remoteAddress = remoteLabel,
                    method = method,
                    targetLabel = sanitizeLogTarget(rawTarget),
                    status = PkgClientTransferStatus.BLOCKED,
                    httpStatus = 403,
                )
                writeSimpleResponse(out, 403, "Forbidden", "Forbidden path")
                return
            }

            val rawPath = rawTarget.substringBefore('?')
            when {
                rawPath == "/" || rawPath == "/index.html" -> {
                    val htmlBytes = buildHtmlIndex(session).toByteArray(Charsets.UTF_8)
                    writeHeaders(
                        out = out,
                        code = 200,
                        reason = "OK",
                        headers = listOf(
                            "Content-Type" to "text/html; charset=utf-8",
                            "Content-Length" to htmlBytes.size.toString(),
                            "Cache-Control" to "no-store",
                            "X-Content-Type-Options" to "nosniff",
                            "Connection" to "close",
                        ),
                    )
                    if (method == "GET") {
                        out.write(htmlBytes)
                    }
                    out.flush()
                }

                rawPath == "/packages.json" -> {
                    val jsonBytes = buildJsonManifest(session).toByteArray(Charsets.UTF_8)
                    writeHeaders(
                        out = out,
                        code = 200,
                        reason = "OK",
                        headers = listOf(
                            "Content-Type" to "application/json; charset=utf-8",
                            "Content-Length" to jsonBytes.size.toString(),
                            "Cache-Control" to "no-store",
                            "X-Content-Type-Options" to "nosniff",
                            "Connection" to "close",
                        ),
                    )
                    if (method == "GET") {
                        out.write(jsonBytes)
                    }
                    out.flush()
                }

                rawPath.startsWith("/pkg/") -> {
                    val encodedSegment = rawPath.removePrefix("/pkg/")
                    if (encodedSegment.isEmpty() || '/' in encodedSegment) {
                        recordCompletedClientEvent(
                            session = session,
                            remoteAddress = remoteLabel,
                            method = method,
                            targetLabel = sanitizeLogTarget(rawPath),
                            status = PkgClientTransferStatus.BLOCKED,
                            httpStatus = 403,
                        )
                        writeSimpleResponse(out, 403, "Forbidden", "Unauthorized item")
                        return
                    }
                    val decodedAlias = decodeSinglePathSegment(encodedSegment)
                    if (decodedAlias == null) {
                        recordCompletedClientEvent(
                            session = session,
                            remoteAddress = remoteLabel,
                            method = method,
                            targetLabel = sanitizeLogTarget(rawPath),
                            status = PkgClientTransferStatus.BLOCKED,
                            httpStatus = 403,
                        )
                        writeSimpleResponse(out, 403, "Forbidden", "Invalid package name")
                        return
                    }

                    val authorized = session.itemsByAlias[decodedAlias]
                    if (authorized == null) {
                        recordCompletedClientEvent(
                            session = session,
                            remoteAddress = remoteLabel,
                            method = method,
                            targetLabel = decodedAlias,
                            status = PkgClientTransferStatus.BLOCKED,
                            httpStatus = 403,
                        )
                        writeSimpleResponse(out, 403, "Forbidden", "Package not authorized in session")
                        return
                    }

                    if (!authorized.source.isAvailable()) {
                        writeSimpleResponse(out, 404, "Not Found", "Authorized file missing")
                        return
                    }

                    socket.soTimeout = STREAM_WRITE_TIMEOUT_MS
                    serveAuthorizedPackage(
                        session = session,
                        socket = socket,
                        out = out,
                        remoteLabel = remoteLabel,
                        method = method,
                        requestHeaders = request.headers,
                        entry = authorized,
                    )
                }

                else -> {
                    recordCompletedClientEvent(
                        session = session,
                        remoteAddress = remoteLabel,
                        method = method,
                        targetLabel = sanitizeLogTarget(rawPath),
                        status = PkgClientTransferStatus.BLOCKED,
                        httpStatus = 403,
                    )
                    writeSimpleResponse(out, 403, "Forbidden", "Only authorized session packages are served")
                }
            }
        } catch (_: IOException) {
            // Conexão encerrada pelo cliente ou durante stop().
        } finally {
            activeConnectionsCount.decrementAndGet()
            clientPermits.release()
            publishSnapshot()
        }
    }

    private fun serveAuthorizedPackage(
        session: ActiveSession,
        socket: Socket,
        out: BufferedOutputStream,
        remoteLabel: String,
        method: String,
        requestHeaders: Map<String, String>,
        entry: AuthorizedEntry,
    ) {
        val totalSize = entry.sizeBytes
        val rawRange = requestHeaders["range"]
        val ifRange = requestHeaders["if-range"]?.trim()
        val effectiveRange = if (rawRange != null && ifRange != null && ifRange != entry.etag) {
            null
        } else {
            rawRange
        }

        val rangePlan = if (effectiveRange == null) {
            RangePlan.Full(totalSize)
        } else {
            parseByteRange(effectiveRange, totalSize)
        }

        when (rangePlan) {
            is RangePlan.Unsatisfiable -> {
                writeHeaders(
                    out = out,
                    code = 416,
                    reason = "Range Not Satisfiable",
                    headers = listOf(
                        "Content-Range" to "bytes */$totalSize",
                        "Accept-Ranges" to "bytes",
                        "Content-Length" to "0",
                        "ETag" to entry.etag,
                        "Cache-Control" to "no-store",
                        "Connection" to "close",
                    ),
                )
                out.flush()
                return
            }

            is RangePlan.Full, is RangePlan.Partial -> {
                val isPartial = rangePlan is RangePlan.Partial
                val start = if (rangePlan is RangePlan.Partial) rangePlan.start else 0L
                val end = if (rangePlan is RangePlan.Partial) rangePlan.end else (totalSize - 1L)
                val partLength = if (totalSize == 0L && !isPartial) 0L else (end - start + 1L)
                val statusCode = if (isPartial) 206 else 200
                val reason = if (isPartial) "Partial Content" else "OK"
                val rangeLabel = if (isPartial) "$start-$end/$totalSize" else null

                val responseHeaders = buildList {
                    add("Content-Type" to "application/octet-stream")
                    add("Content-Length" to partLength.toString())
                    add("Accept-Ranges" to "bytes")
                    if (isPartial) {
                        add("Content-Range" to "bytes $start-$end/$totalSize")
                    }
                    add("Content-Disposition" to "attachment; filename=\"${sanitizeAsciiFilename(entry.alias)}\"")
                    add("ETag" to entry.etag)
                    add("Cache-Control" to "no-store")
                    add("X-Content-Type-Options" to "nosniff")
                    add("Connection" to "close")
                }

                writeHeaders(out, statusCode, reason, responseHeaders)
                out.flush()

                if (method == "HEAD") {
                    recordCompletedClientEvent(
                        session = session,
                        remoteAddress = remoteLabel,
                        method = "HEAD",
                        targetLabel = entry.alias,
                        status = PkgClientTransferStatus.HEAD_PROBE,
                        httpStatus = statusCode,
                        bytesSent = 0L,
                        expectedBytes = partLength,
                        resolvedRange = rangeLabel,
                    )
                    return
                }

                val recordId = shortId()
                var sentForRequest = 0L
                var lastUiPublishMillis = 0L

                upsertClientRecord(
                    session = session,
                    record = PkgClientTransferRecord(
                        id = recordId,
                        remoteAddress = remoteLabel,
                        method = "GET",
                        targetLabel = entry.alias,
                        status = PkgClientTransferStatus.IN_PROGRESS,
                        httpStatus = statusCode,
                        bytesSent = 0L,
                        expectedBytes = partLength,
                        resolvedRange = rangeLabel,
                    ),
                )

                try {
                    if (partLength > 0L) {
                        entry.source.streamRange(
                            startOffset = start,
                            length = partLength,
                            out = out,
                            onChunkSent = { chunkBytes ->
                                sentForRequest += chunkBytes
                                entry.bytesServed.addAndGet(chunkBytes.toLong())
                                totalBytesServedCounter.addAndGet(chunkBytes.toLong())

                                if (transferFaultInjector?.invoke(entry.alias, sentForRequest) == true) {
                                    runCatching { out.flush() }
                                    runCatching { socket.close() }
                                    throw IOException("Injected transfer interruption")
                                }

                                val now = System.currentTimeMillis()
                                if (now - lastUiPublishMillis >= PROGRESS_PUBLISH_THROTTLE_MS) {
                                    lastUiPublishMillis = now
                                    upsertClientRecord(
                                        session = session,
                                        record = PkgClientTransferRecord(
                                            id = recordId,
                                            remoteAddress = remoteLabel,
                                            method = "GET",
                                            targetLabel = entry.alias,
                                            status = PkgClientTransferStatus.IN_PROGRESS,
                                            httpStatus = statusCode,
                                            bytesSent = sentForRequest,
                                            expectedBytes = partLength,
                                            resolvedRange = rangeLabel,
                                        ),
                                    )
                                }
                            },
                        )
                    }
                    out.flush()

                    val completedStatus = if (isPartial) {
                        PkgClientTransferStatus.PARTIAL_RANGE_SERVED
                    } else {
                        PkgClientTransferStatus.HTTP_DELIVERED
                    }
                    upsertClientRecord(
                        session = session,
                        record = PkgClientTransferRecord(
                            id = recordId,
                            remoteAddress = remoteLabel,
                            method = "GET",
                            targetLabel = entry.alias,
                            status = completedStatus,
                            httpStatus = statusCode,
                            bytesSent = sentForRequest,
                            expectedBytes = partLength,
                            resolvedRange = rangeLabel,
                            resumableViaRange = false,
                            httpDeliveredOnly = true,
                            consoleInstallConfirmed = false,
                        ),
                    )
                } catch (e: IOException) {
                    upsertClientRecord(
                        session = session,
                        record = PkgClientTransferRecord(
                            id = recordId,
                            remoteAddress = remoteLabel,
                            method = "GET",
                            targetLabel = entry.alias,
                            status = PkgClientTransferStatus.INTERRUPTED,
                            httpStatus = statusCode,
                            bytesSent = sentForRequest,
                            expectedBytes = partLength,
                            resolvedRange = rangeLabel,
                            resumableViaRange = true,
                            httpDeliveredOnly = true,
                            consoleInstallConfirmed = false,
                        ),
                    )
                    throw e
                }
            }
        }
    }

    private fun recordCompletedClientEvent(
        session: ActiveSession,
        remoteAddress: String,
        method: String,
        targetLabel: String,
        status: PkgClientTransferStatus,
        httpStatus: Int,
        bytesSent: Long = 0L,
        expectedBytes: Long = 0L,
        resolvedRange: String? = null,
    ) {
        upsertClientRecord(
            session = session,
            record = PkgClientTransferRecord(
                id = shortId(),
                remoteAddress = remoteAddress,
                method = method,
                targetLabel = targetLabel,
                status = status,
                httpStatus = httpStatus,
                bytesSent = bytesSent,
                expectedBytes = expectedBytes,
                resolvedRange = resolvedRange,
                resumableViaRange = status == PkgClientTransferStatus.INTERRUPTED,
            ),
        )
    }

    private fun upsertClientRecord(session: ActiveSession, record: PkgClientTransferRecord) {
        synchronized(lock) {
            if (activeSession !== session && !session.stopping.get()) return
            val existingIdx = clientRecords.indexOfFirst { it.id == record.id }
            if (existingIdx >= 0) {
                clientRecords[existingIdx] = record
            } else {
                while (clientRecords.size >= MAX_CLIENT_RECORDS) {
                    val removableIdx = clientRecords.indexOfFirst { it.status != PkgClientTransferStatus.IN_PROGRESS }
                    if (removableIdx >= 0) {
                        clientRecords.removeAt(removableIdx)
                    } else {
                        clientRecords.removeFirst()
                    }
                }
                clientRecords.addLast(record)
            }
            publishSnapshotLocked()
        }
    }

    private fun buildJsonManifest(session: ActiveSession): String = buildJsonObject {
        put("sessionId", session.sessionId)
        put("packageCount", session.itemsInOrder.size)
        put("httpDeliveryOnly", true)
        put(
            "packages",
            buildJsonArray {
                for (item in session.itemsInOrder) {
                    add(
                        buildJsonObject {
                            put("alias", item.alias)
                            put("sizeBytes", item.sizeBytes)
                            put("etag", item.etag)
                            put("url", "${session.baseUrl}/pkg/${encodePathSegment(item.alias)}")
                        },
                    )
                }
            },
        )
    }.toString()

    private fun buildHtmlIndex(session: ActiveSession): String = buildString {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        append("<title>CellDroidKit PKG Server</title></head><body>")
        append("<h1>CellDroidKit PKG Server</h1><ul>")
        for (item in session.itemsInOrder) {
            val href = "/pkg/${encodePathSegment(item.alias)}"
            append("<li><a href=\"").append(href).append("\">")
            append(escapeHtml(item.alias))
            append("</a> (").append(item.sizeBytes).append(" B)</li>")
        }
        append("</ul></body></html>")
    }

    private fun ensureEditableLocked() {
        if (activeSession != null) {
            throw PkgServerException(PkgServerErrorKind.SERVER_RUNNING_MODIFY)
        }
    }

    private fun allocateUniqueAliasLocked(cleanName: String): String {
        val existingLower = configuredEntries.values.mapTo(HashSet()) { it.alias.lowercase(Locale.ROOT) }
        if (cleanName.lowercase(Locale.ROOT) !in existingLower) return cleanName
        val dotIdx = cleanName.lastIndexOf('.')
        val stem = if (dotIdx > 0) cleanName.substring(0, dotIdx) else cleanName
        val ext = if (dotIdx > 0) cleanName.substring(dotIdx) else ".pkg"
        var counter = 2
        while (true) {
            val candidate = "${stem}_$counter$ext"
            if (candidate.lowercase(Locale.ROOT) !in existingLower) return candidate
            counter++
        }
    }

    private fun publishSnapshot() {
        synchronized(lock) {
            publishSnapshotLocked()
        }
    }

    private fun publishSnapshotLocked() {
        val session = activeSession
        val baseUrl = session?.baseUrl
        val items = (session?.itemsInOrder ?: configuredEntries.values.toList()).map { it.toInfo(baseUrl) }
        _state.value = PkgServerSnapshot(
            isRunning = session != null,
            sessionId = session?.sessionId,
            advertisedHost = session?.advertisedHost ?: lastAdvertisedHost,
            boundPort = session?.boundPort ?: 0,
            baseUrl = baseUrl,
            manifestUrl = session?.manifestUrl,
            sharedItems = items,
            activeConnections = activeConnectionsCount.get().coerceAtLeast(0),
            totalBytesServed = totalBytesServedCounter.get(),
            clients = clientRecords.toList(),
        )
    }

    private fun AuthorizedEntry.toInfo(baseUrl: String?): SharedPkgInfo = SharedPkgInfo(
        id = id,
        alias = alias,
        originalName = originalName,
        sourceLabel = source.sourceLabel,
        sizeBytes = sizeBytes,
        etag = etag,
        downloadUrl = baseUrl?.let { "$it/pkg/${encodePathSegment(alias)}" },
        bytesServed = bytesServed.get(),
    )

    private data class ParsedHttpRequest(
        val method: String,
        val rawTarget: String,
        val headers: Map<String, String>,
    )

    private sealed interface RangePlan {
        data class Full(val totalSize: Long) : RangePlan
        data class Partial(val start: Long, val end: Long) : RangePlan
        data object Unsatisfiable : RangePlan
    }

    companion object {
        const val DEFAULT_PORT = 8088
        const val MIN_USER_PORT = 1024
        const val MAX_USER_PORT = 65535
        private const val DEFAULT_MAX_CONCURRENT_CLIENTS = 4
        private const val ACCEPT_BACKLOG = 16
        private const val PERMIT_WAIT_SECONDS = 5L
        private const val HEADER_READ_TIMEOUT_MS = 15_000
        private const val STREAM_WRITE_TIMEOUT_MS = 30_000
        private const val STREAM_CHUNK_BYTES = 64 * 1024
        private const val MAX_REQUEST_LINE_BYTES = 4096
        private const val MAX_HEADER_LINE_BYTES = 4096
        private const val MAX_HEADER_COUNT = 64
        private const val MAX_CLIENT_RECORDS = 48
        private const val PROGRESS_PUBLISH_THROTTLE_MS = 120L

        fun validatePkgFileName(rawName: String): String {
            val clean = try {
                DualPaneFileManager.validateEntryName(rawName)
            } catch (e: VfsException) {
                throw PkgServerException(PkgServerErrorKind.ONLY_PKG_ALLOWED, detail = rawName, cause = e)
            }
            if (clean.length <= 4 || !clean.lowercase(Locale.ROOT).endsWith(".pkg")) {
                throw PkgServerException(PkgServerErrorKind.ONLY_PKG_ALLOWED, detail = clean)
            }
            return clean
        }

        private fun verifyNoSymlinksUnderRoot(target: File, cleanRoot: File) {
            val normalizedTarget = target.toPath().normalize()
            val normalizedRoot = cleanRoot.toPath().normalize()
            if (!normalizedTarget.startsWith(normalizedRoot)) {
                throw PkgServerException(PkgServerErrorKind.OUTSIDE_ROOT, detail = target.path)
            }
            var cursor = normalizedRoot
            val relCount = normalizedTarget.nameCount - normalizedRoot.nameCount
            for (i in 0 until relCount) {
                val seg = normalizedTarget.getName(normalizedRoot.nameCount + i)
                cursor = cursor.resolve(seg)
                if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cursor)) {
                    throw PkgServerException(PkgServerErrorKind.OUTSIDE_ROOT, detail = seg.toString())
                }
            }
        }

        internal fun isSafeRawRequestTarget(rawTarget: String): Boolean {
            if (rawTarget.isEmpty() || rawTarget.length > 2048) return false
            if (!rawTarget.startsWith('/')) return false
            if (rawTarget.any { it < ' ' || it == '\u007F' || it == '\\' }) return false
            val pathPart = rawTarget.substringBefore('?')
            val lower = pathPart.lowercase(Locale.ROOT)
            if (".." in lower) return false
            if (
                "%2f" in lower ||
                "%5c" in lower ||
                "%00" in lower ||
                "%2e%2e" in lower ||
                ".%2e" in lower ||
                "%2e." in lower
            ) {
                return false
            }
            return true
        }

        internal fun decodeSinglePathSegment(encoded: String): String? {
            val out = ByteArrayOutputStream(encoded.length)
            var i = 0
            while (i < encoded.length) {
                val ch = encoded[i]
                if (ch == '%') {
                    if (i + 2 >= encoded.length) return null
                    val hi = Character.digit(encoded[i + 1], 16)
                    val lo = Character.digit(encoded[i + 2], 16)
                    if (hi < 0 || lo < 0) return null
                    val byteVal = (hi shl 4) or lo
                    if (byteVal == 0) return null
                    out.write(byteVal)
                    i += 3
                } else {
                    if (ch.code > 0x7F) {
                        val utf = ch.toString().toByteArray(Charsets.UTF_8)
                        out.write(utf)
                    } else {
                        out.write(ch.code)
                    }
                    i++
                }
            }
            val decoded = out.toByteArray().toString(Charsets.UTF_8)
            if (decoded.isEmpty() || decoded.length > 255) return null
            if (decoded == "." || decoded == ".." || ".." in decoded) return null
            if (decoded.any { it == '/' || it == '\\' || it < ' ' || it == '\u007F' }) return null
            return decoded
        }

        internal fun encodePathSegment(segment: String): String {
            val bytes = segment.toByteArray(Charsets.UTF_8)
            return buildString(bytes.size * 2) {
                for (b in bytes) {
                    val v = b.toInt() and 0xFF
                    val c = v.toChar()
                    val unreserved = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') ||
                        c == '-' || c == '_' || c == '.' || c == '~'
                    if (unreserved) {
                        append(c)
                    } else {
                        append('%')
                        append(UPPER_HEX[v ushr 4])
                        append(UPPER_HEX[v and 0x0F])
                    }
                }
            }
        }

        private fun parseByteRange(rangeHeader: String, totalSize: Long): RangePlan {
            val trimmed = rangeHeader.trim()
            if (!trimmed.lowercase(Locale.ROOT).startsWith("bytes=")) {
                return RangePlan.Unsatisfiable
            }
            val spec = trimmed.substring(6).trim()
            if (spec.isEmpty()) return RangePlan.Unsatisfiable
            // Multi-range não usa multipart/byteranges: conforme RFC 9110 §14.2, se todos os sub-ranges
            // forem sintaticamente válidos podemos entregar 200 completo; se malformado, 416.
            if (',' in spec) {
                return RangePlan.Unsatisfiable
            }
            if (totalSize <= 0L) return RangePlan.Unsatisfiable

            val dashIdx = spec.indexOf('-')
            if (dashIdx < 0) return RangePlan.Unsatisfiable
            val startPart = spec.substring(0, dashIdx).trim()
            val endPart = spec.substring(dashIdx + 1).trim()

            return if (startPart.isEmpty()) {
                // Sufixo: bytes=-N
                val suffixLength = endPart.toLongOrNull() ?: return RangePlan.Unsatisfiable
                if (suffixLength <= 0L) return RangePlan.Unsatisfiable
                val count = minOf(suffixLength, totalSize)
                RangePlan.Partial(start = totalSize - count, end = totalSize - 1L)
            } else {
                val start = startPart.toLongOrNull() ?: return RangePlan.Unsatisfiable
                if (start < 0L || start >= totalSize) return RangePlan.Unsatisfiable
                if (endPart.isEmpty()) {
                    RangePlan.Partial(start = start, end = totalSize - 1L)
                } else {
                    val requestedEnd = endPart.toLongOrNull() ?: return RangePlan.Unsatisfiable
                    if (requestedEnd < start) return RangePlan.Unsatisfiable
                    val clampedEnd = minOf(requestedEnd, totalSize - 1L)
                    RangePlan.Partial(start = start, end = clampedEnd)
                }
            }
        }

        private fun readHttpRequest(input: InputStream): ParsedHttpRequest? {
            val requestLine = readAsciiLine(input, MAX_REQUEST_LINE_BYTES) ?: return null
            if (requestLine.isEmpty()) return null
            val firstSpace = requestLine.indexOf(' ')
            val secondSpace = if (firstSpace > 0) requestLine.indexOf(' ', firstSpace + 1) else -1
            if (firstSpace <= 0 || secondSpace <= firstSpace + 1) return null

            val method = requestLine.substring(0, firstSpace).trim().uppercase(Locale.ROOT)
            val target = requestLine.substring(firstSpace + 1, secondSpace).trim()
            val version = requestLine.substring(secondSpace + 1).trim()
            if (!version.startsWith("HTTP/1.")) return null

            val headers = LinkedHashMap<String, String>()
            var headerCount = 0
            while (true) {
                val line = readAsciiLine(input, MAX_HEADER_LINE_BYTES) ?: break
                if (line.isEmpty()) break
                if (++headerCount > MAX_HEADER_COUNT) throw IOException("Too many HTTP headers")
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    if (key.isNotEmpty()) {
                        headers[key] = value
                    }
                }
            }
            return ParsedHttpRequest(method = method, rawTarget = target, headers = headers)
        }

        private fun readAsciiLine(input: InputStream, maxBytes: Int): String? {
            val buf = ByteArrayOutputStream(128)
            var sawAny = false
            while (true) {
                val b = input.read()
                if (b < 0) {
                    return if (sawAny) buf.toByteArray().toString(Charsets.ISO_8859_1) else null
                }
                sawAny = true
                if (b == '\n'.code) {
                    val arr = buf.toByteArray()
                    val len = if (arr.isNotEmpty() && arr[arr.lastIndex] == '\r'.code.toByte()) {
                        arr.size - 1
                    } else {
                        arr.size
                    }
                    return String(arr, 0, len, Charsets.ISO_8859_1)
                }
                if (buf.size() >= maxBytes) {
                    throw IOException("HTTP line exceeds limit")
                }
                buf.write(b)
            }
        }

        private fun writeHeaders(
            out: OutputStream,
            code: Int,
            reason: String,
            headers: List<Pair<String, String>>,
        ) {
            val sb = StringBuilder(256)
            sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            for ((k, v) in headers) {
                sb.append(k).append(": ").append(v).append("\r\n")
            }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        }

        private fun writeSimpleResponse(
            out: OutputStream,
            code: Int,
            reason: String,
            bodyText: String,
            extraHeaders: List<Pair<String, String>> = emptyList(),
        ) {
            val bodyBytes = bodyText.toByteArray(Charsets.UTF_8)
            val headers = buildList {
                add("Content-Type" to "text/plain; charset=utf-8")
                add("Content-Length" to bodyBytes.size.toString())
                add("Cache-Control" to "no-store")
                add("X-Content-Type-Options" to "nosniff")
                addAll(extraHeaders)
                add("Connection" to "close")
            }
            writeHeaders(out, code, reason, headers)
            out.write(bodyBytes)
            out.flush()
        }

        private fun skipFully(input: InputStream, bytesToSkip: Long) {
            var remaining = bytesToSkip
            var discardBuf: ByteArray? = null
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                } else {
                    val buf = discardBuf ?: ByteArray(16 * 1024).also { discardBuf = it }
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n < 0) throw IOException("EOF before reaching requested Range start")
                    remaining -= n
                }
            }
        }

        private fun countStreamBytes(input: InputStream): Long {
            val buf = ByteArray(STREAM_CHUNK_BYTES)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
            }
            return total
        }

        private fun formatHostForUrl(address: InetAddress, rawHost: String): String {
            val trimmed = rawHost.trim()
            if (':' in trimmed && !trimmed.startsWith('[')) {
                return "[${trimmed.substringBefore('%')}]"
            }
            if (address is Inet6Address && ':' in (address.hostAddress ?: "")) {
                return "[${(address.hostAddress ?: "::1").substringBefore('%')}]"
            }
            return trimmed
        }

        private fun sanitizeAsciiFilename(name: String): String = buildString(name.length) {
            for (ch in name) {
                when {
                    ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "._- ()" -> append(ch)
                    else -> append('_')
                }
            }
        }.ifBlank { "package.pkg" }

        private fun sanitizeLogTarget(rawTarget: String): String =
            rawTarget.take(96).map { if (it < ' ' || it == '\u007F') '?' else it }.joinToString("")

        private fun escapeHtml(text: String): String = buildString(text.length + 16) {
            for (ch in text) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(ch)
                }
            }
        }

        private fun shortId(): String = UUID.randomUUID().toString().replace("-", "").take(12)

        private const val UPPER_HEX = "0123456789ABCDEF"
    }
}
