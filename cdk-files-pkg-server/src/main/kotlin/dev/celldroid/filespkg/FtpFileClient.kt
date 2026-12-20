package dev.celldroid.filespkg

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class FtpFailureKind {
    INVALID_TARGET,
    NON_LOCAL_HOST,
    INVALID_NAME,
    INVALID_PATH,
    PROTECTED_PATH,
    CONNECTION_FAILED,
    TIMEOUT,
    AUTH_FAILED,
    PROTOCOL_ERROR,
    PASV_HOST_MISMATCH,
    NOT_FOUND,
    NAME_CONFLICT,
    TRANSFER_FAILED,
    SIZE_MISMATCH,
    ROLLBACK_FAILED,
    TOO_LARGE,
}

class FtpClientException(
    val kind: FtpFailureKind,
    val replyCode: Int? = null,
    val detail: String? = null,
    cause: Throwable? = null,
) : IOException(buildMessage(kind, replyCode, detail), cause) {
    companion object {
        private fun buildMessage(kind: FtpFailureKind, replyCode: Int?, detail: String?): String = buildString {
            append("FTP ")
            append(kind.name)
            if (replyCode != null) {
                append(" (")
                append(replyCode)
                append(')')
            }
            if (!detail.isNullOrBlank()) {
                append(": ")
                append(detail)
            }
        }
    }
}

/**
 * Configuração de conexão FTP na rede local.
 * [toString] omite a senha para nunca registrar segredos em logs ou diagnósticos.
 */
data class FtpEndpointConfig(
    val host: String,
    val port: Int = FtpFileClient.DEFAULT_PORT,
    val username: String = FtpFileClient.DEFAULT_USER,
    val password: String = FtpFileClient.DEFAULT_PASS,
    val connectTimeoutMs: Int = FtpFileClient.DEFAULT_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int = FtpFileClient.DEFAULT_READ_TIMEOUT_MS,
) {
    override fun toString(): String =
        "FtpEndpointConfig(host=$host, port=$port, username=$username, password=***)"
}

data class FtpRemoteItem(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedEpochSec: Long? = null,
)

data class FtpTransferProgress(
    val bytesTransferred: Long,
    val totalBytes: Long,
    val itemName: String,
)

data class FtpDownloadOutcome(
    val bytesTransferred: Long,
    val totalRemoteBytes: Long,
    val sha256Hex: String,
    val resumedFromOffset: Boolean,
)

data class FtpUploadOutcome(
    val remotePath: String,
    val bytesSent: Long,
    val sha256Hex: String,
    val replacedExisting: Boolean,
)

/**
 * Cliente FTP puro em JVM (`java.net.Socket`) restrito a endereços da rede local (LAN/loopback),
 * com limite de 1 sessão ativa por endereço do Console, modo binário (`TYPE I`), `EPSV` com
 * fallback `PASV` anti-bounce, listagem `MLSD` com fallback `LIST`, retomada opcional via `REST`
 * e escrita transacional via arquivo temporário + backup verificável com rollback em falha.
 */
class FtpFileClient(
    private val hostResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
) {
    suspend fun listDirectory(
        config: FtpEndpointConfig,
        remoteDir: String,
    ): List<FtpRemoteItem> = withContext(Dispatchers.IO) {
        val validated = validateConfig(config)
        val cleanDir = normalizeRemotePath(remoteDir)
        enforceConsolePathSafety(cleanDir, writeAccess = false)
        val address = resolveLocalHost(validated.host)

        withConsoleSession(validated, address) { session ->
            val raw = session.listEntries(cleanDir)
            raw.filterNot { item ->
                cleanDir == "/" && isProtectedSystemRootSegment(item.name)
            }.sortedWith(compareBy<FtpRemoteItem> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
        }
    }

    suspend fun createDirectory(
        config: FtpEndpointConfig,
        parentDir: String,
        folderName: String,
    ): String = withContext(Dispatchers.IO) {
        val validated = validateConfig(config)
        val cleanParent = normalizeRemotePath(parentDir)
        val cleanName = validateSimpleName(folderName)
        val targetPath = joinRemotePath(cleanParent, cleanName)
        enforceConsolePathSafety(targetPath, writeAccess = true)
        val address = resolveLocalHost(validated.host)

        withConsoleSession(validated, address) { session ->
            val existing = session.listEntries(cleanParent)
            if (existing.any { it.name.equals(cleanName, ignoreCase = false) }) {
                throw FtpClientException(FtpFailureKind.NAME_CONFLICT, detail = cleanName)
            }
            val mkd = session.command("MKD $targetPath")
            if (mkd.code != 257 && mkd.code != 250) {
                throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = mkd.code, detail = cleanName)
            }
            if (!session.changeDir(targetPath)) {
                throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, detail = targetPath)
            }
            targetPath
        }
    }

    suspend fun renameEntry(
        config: FtpEndpointConfig,
        parentDir: String,
        oldName: String,
        newName: String,
        overwriteConfirmed: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        val validated = validateConfig(config)
        val cleanParent = normalizeRemotePath(parentDir)
        val cleanOld = validateSimpleName(oldName)
        val cleanNew = validateSimpleName(newName)
        val oldPath = joinRemotePath(cleanParent, cleanOld)
        val newPath = joinRemotePath(cleanParent, cleanNew)
        enforceConsolePathSafety(oldPath, writeAccess = true)
        enforceConsolePathSafety(newPath, writeAccess = true)
        if (cleanOld == cleanNew) return@withContext newPath

        val address = resolveLocalHost(validated.host)
        withConsoleSession(validated, address) { session ->
            val entries = session.listEntries(cleanParent)
            if (entries.none { it.name == cleanOld }) {
                throw FtpClientException(FtpFailureKind.NOT_FOUND, detail = cleanOld)
            }
            val conflicting = entries.firstOrNull { it.name == cleanNew }
            if (conflicting != null) {
                if (!overwriteConfirmed || conflicting.isDirectory) {
                    throw FtpClientException(FtpFailureKind.NAME_CONFLICT, detail = cleanNew)
                }
            }
            if (!session.changeDir(cleanParent)) {
                throw FtpClientException(FtpFailureKind.NOT_FOUND, detail = cleanParent)
            }

            if (conflicting == null) {
                session.renameInCurrentDir(cleanOld, cleanNew)
            } else {
                val backupName = ".cdk_bak_${shortToken()}"
                session.renameInCurrentDir(cleanNew, backupName)
                var promoted = false
                try {
                    session.renameInCurrentDir(cleanOld, cleanNew)
                    promoted = true
                } catch (err: Throwable) {
                    withContext(NonCancellable) {
                        session.closeQuietly()
                        val recovery = Session(validated, address)
                        try {
                            recovery.connectAndLogin()
                            if (!recovery.changeDir(cleanParent)) {
                                throw FtpClientException(FtpFailureKind.ROLLBACK_FAILED, detail = cleanParent)
                            }
                            recovery.renameInCurrentDir(backupName, cleanNew)
                        } catch (rbErr: Throwable) {
                            throw FtpClientException(FtpFailureKind.ROLLBACK_FAILED, detail = backupName, cause = rbErr)
                                .also { it.addSuppressed(err) }
                        } finally {
                            recovery.closeQuietly()
                        }
                    }
                    throw err
                }
                if (promoted) {
                    withContext(NonCancellable) {
                        runCatching { session.command("DELE $backupName") }
                    }
                }
            }
            newPath
        }
    }

    suspend fun deletePaths(
        config: FtpEndpointConfig,
        remotePaths: List<String>,
        onProgress: ((Int, Int, String) -> Unit)? = null,
    ): Int = withContext(Dispatchers.IO) {
        if (remotePaths.isEmpty()) return@withContext 0
        val validated = validateConfig(config)
        val normalized = remotePaths.map { path ->
            normalizeRemotePath(path).also { clean ->
                enforceConsolePathSafety(clean, writeAccess = true)
                if (clean.count { it == '/' } < 2) {
                    throw FtpClientException(FtpFailureKind.PROTECTED_PATH, detail = clean)
                }
            }
        }
        val address = resolveLocalHost(validated.host)

        withConsoleSession(validated, address) { session ->
            var removedCount = 0
            for ((idx, target) in normalized.withIndex()) {
                currentCoroutineContext().ensureActive()
                val (parent, name) = splitParentAndName(target)
                onProgress?.invoke(idx, normalized.size, name)
                val parentEntries = session.listEntries(parent)
                val entry = parentEntries.firstOrNull { it.name == name }
                    ?: throw FtpClientException(FtpFailureKind.NOT_FOUND, detail = name)
                if (entry.isDirectory) {
                    session.deleteDirectoryRecursive(target, depth = 0)
                } else {
                    session.deleteSingleFile(parent, name)
                }
                removedCount++
                onProgress?.invoke(idx + 1, normalized.size, name)
            }
            removedCount
        }
    }

    suspend fun downloadFileToStream(
        config: FtpEndpointConfig,
        remotePath: String,
        resumeOffset: Long = 0L,
        maxBytes: Long? = null,
        openOutput: (resumed: Boolean) -> OutputStream,
        onProgress: ((FtpTransferProgress) -> Unit)? = null,
    ): FtpDownloadOutcome = withContext(Dispatchers.IO) {
        require(resumeOffset >= 0L) { "resumeOffset < 0" }
        val validated = validateConfig(config)
        val cleanPath = normalizeRemotePath(remotePath)
        enforceConsolePathSafety(cleanPath, writeAccess = false)
        val (parentDir, fileName) = splitParentAndName(cleanPath)
        val address = resolveLocalHost(validated.host)

        withConsoleSession(validated, address) { session ->
            if (!session.changeDir(parentDir)) {
                throw FtpClientException(FtpFailureKind.NOT_FOUND, detail = parentDir)
            }
            val sizeReply = session.command("SIZE $fileName")
            val knownSize = when (sizeReply.code) {
                213 -> parseSizeReply(sizeReply.message)
                550 -> {
                    val listing = session.listEntries(parentDir)
                    val found = listing.firstOrNull { it.name == fileName && !it.isDirectory }
                        ?: throw FtpClientException(FtpFailureKind.NOT_FOUND, replyCode = 550, detail = fileName)
                    if (!session.changeDir(parentDir)) {
                        throw FtpClientException(FtpFailureKind.NOT_FOUND, detail = parentDir)
                    }
                    found.sizeBytes
                }
                else -> null
            }

            if (maxBytes != null && knownSize != null && knownSize > maxBytes) {
                throw FtpClientException(FtpFailureKind.TOO_LARGE, detail = "$fileName ($knownSize B)")
            }
            if (knownSize != null && resumeOffset == knownSize && resumeOffset > 0L) {
                return@withConsoleSession FtpDownloadOutcome(
                    bytesTransferred = 0L,
                    totalRemoteBytes = knownSize,
                    sha256Hex = emptySha256Hex(),
                    resumedFromOffset = true,
                )
            }

            val effectiveOffset = if (knownSize != null && resumeOffset > knownSize) 0L else resumeOffset
            val dataSocket = session.openPassiveDataSocket()
            var completed = false
            try {
                var resumed = false
                if (effectiveOffset > 0L) {
                    val restReply = session.command("REST $effectiveOffset")
                    if (restReply.code == 350) {
                        resumed = true
                    } else if (restReply.code !in setOf(500, 501, 502, 504)) {
                        throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, replyCode = restReply.code, detail = "REST")
                    }
                }

                val retr = session.command("RETR $fileName")
                if (retr.code == 550) {
                    throw FtpClientException(FtpFailureKind.NOT_FOUND, replyCode = 550, detail = fileName)
                }
                if (retr.code != 150 && retr.code != 125) {
                    throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = retr.code, detail = fileName)
                }

                val digest = MessageDigest.getInstance("SHA-256")
                val baseOffset = if (resumed) effectiveOffset else 0L
                val expectedTotal = knownSize ?: -1L
                var transferred = 0L

                openOutput(resumed).use { out ->
                    val buf = ByteArray(IO_BUFFER_BYTES)
                    val input = dataSocket.getInputStream()
                    onProgress?.invoke(
                        FtpTransferProgress(baseOffset, expectedTotal.coerceAtLeast(baseOffset), fileName),
                    )
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read == 0) continue
                        if (maxBytes != null && baseOffset + transferred + read > maxBytes) {
                            throw FtpClientException(FtpFailureKind.TOO_LARGE, detail = fileName)
                        }
                        digest.update(buf, 0, read)
                        out.write(buf, 0, read)
                        transferred += read
                        onProgress?.invoke(
                            FtpTransferProgress(
                                bytesTransferred = baseOffset + transferred,
                                totalBytes = if (expectedTotal >= 0L) expectedTotal else baseOffset + transferred,
                                itemName = fileName,
                            ),
                        )
                    }
                    out.flush()
                }
                session.clearDataSocket(dataSocket)

                val done = session.readReply()
                if (done.code !in 200..299) {
                    throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = done.code, detail = fileName)
                }
                if (knownSize != null && baseOffset + transferred != knownSize) {
                    throw FtpClientException(
                        FtpFailureKind.SIZE_MISMATCH,
                        detail = "$fileName: expected=$knownSize, actual=${baseOffset + transferred}",
                    )
                }
                completed = true
                FtpDownloadOutcome(
                    bytesTransferred = transferred,
                    totalRemoteBytes = knownSize ?: (baseOffset + transferred),
                    sha256Hex = digest.digest().toHexLower(),
                    resumedFromOffset = resumed,
                )
            } finally {
                session.clearDataSocket(dataSocket)
                if (!completed) {
                    session.closeQuietly()
                }
            }
        }
    }

    suspend fun uploadStreamVerified(
        config: FtpEndpointConfig,
        targetDir: String,
        fileName: String,
        expectedSize: Long,
        overwriteConfirmed: Boolean,
        openInput: () -> InputStream,
        onProgress: ((FtpTransferProgress) -> Unit)? = null,
    ): FtpUploadOutcome = withContext(Dispatchers.IO) {
        val validated = validateConfig(config)
        val cleanDir = normalizeRemotePath(targetDir)
        val cleanName = validateSimpleName(fileName)
        val fullTargetPath = joinRemotePath(cleanDir, cleanName)
        enforceConsolePathSafety(fullTargetPath, writeAccess = true)
        val address = resolveLocalHost(validated.host)

        withConsoleSession(validated, address) { session ->
            session.ensureDirectoryChain(cleanDir)
            val beforeEntries = session.listEntries(cleanDir)
            val existing = beforeEntries.firstOrNull { it.name == cleanName }
            if (existing != null) {
                if (!overwriteConfirmed || existing.isDirectory) {
                    throw FtpClientException(FtpFailureKind.NAME_CONFLICT, detail = cleanName)
                }
            }
            if (!session.changeDir(cleanDir)) {
                throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, detail = cleanDir)
            }

            val token = shortToken()
            val tempName = ".cdk_part_$token"
            val digest = MessageDigest.getInstance("SHA-256")
            var sentBytes = 0L

            try {
                openInput().use { source ->
                    val dataSocket = session.openPassiveDataSocket()
                    var storOk = false
                    try {
                        val stor = session.command("STOR $tempName")
                        if (stor.code != 150 && stor.code != 125) {
                            throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = stor.code, detail = cleanName)
                        }
                        session.markPendingTemp(tempName)
                        val buf = ByteArray(IO_BUFFER_BYTES)
                        val out = dataSocket.getOutputStream()
                        onProgress?.invoke(FtpTransferProgress(0L, expectedSize.coerceAtLeast(0L), cleanName))
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = source.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                            sentBytes += n
                            onProgress?.invoke(
                                FtpTransferProgress(
                                    bytesTransferred = sentBytes,
                                    totalBytes = if (expectedSize >= 0L) expectedSize else sentBytes,
                                    itemName = cleanName,
                                ),
                            )
                        }
                        out.flush()
                        session.clearDataSocket(dataSocket)

                        val done = session.readReply()
                        if (done.code !in 200..299) {
                            throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = done.code, detail = cleanName)
                        }
                        storOk = true
                    } finally {
                        session.clearDataSocket(dataSocket)
                        if (!storOk) {
                            session.cleanupPendingTemp()
                            session.closeQuietly()
                        }
                    }
                }

                if (expectedSize >= 0L && sentBytes != expectedSize) {
                    throw FtpClientException(
                        FtpFailureKind.SIZE_MISMATCH,
                        detail = "$cleanName: expected=$expectedSize, sent=$sentBytes",
                    )
                }

                val remoteStagingSize = session.verifyFileSizeInDir(cleanDir, tempName)
                if (remoteStagingSize != sentBytes) {
                    throw FtpClientException(
                        FtpFailureKind.SIZE_MISMATCH,
                        detail = "$cleanName: staged=$remoteStagingSize, sent=$sentBytes",
                    )
                }

                if (!session.changeDir(cleanDir)) {
                    throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, detail = cleanDir)
                }

                if (existing == null) {
                    session.renameInCurrentDir(tempName, cleanName)
                    session.clearPendingTemp()
                } else {
                    val backupName = ".cdk_bak_$token"
                    session.renameInCurrentDir(cleanName, backupName)
                    var promoted = false
                    try {
                        val backupVerified = session.verifyFileSizeInDir(cleanDir, backupName)
                        if (backupVerified < 0L) {
                            throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, detail = backupName)
                        }
                        if (!session.changeDir(cleanDir)) {
                            throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, detail = cleanDir)
                        }
                        session.renameInCurrentDir(tempName, cleanName)
                        val promotedSize = session.verifyFileSizeInDir(cleanDir, cleanName)
                        if (promotedSize != sentBytes) {
                            throw FtpClientException(FtpFailureKind.SIZE_MISMATCH, detail = cleanName)
                        }
                        promoted = true
                        session.clearPendingTemp()
                    } catch (primary: Throwable) {
                        withContext(NonCancellable) {
                            session.closeQuietly()
                            val recovery = Session(validated, address)
                            try {
                                recovery.connectAndLogin()
                                if (!recovery.changeDir(cleanDir)) {
                                    throw FtpClientException(FtpFailureKind.ROLLBACK_FAILED, detail = cleanDir)
                                }
                                runCatching { recovery.command("DELE $cleanName") }
                                runCatching { recovery.command("DELE $tempName") }
                                recovery.renameInCurrentDir(backupName, cleanName)
                            } catch (rbFailure: Throwable) {
                                throw FtpClientException(
                                    FtpFailureKind.ROLLBACK_FAILED,
                                    detail = backupName,
                                    cause = rbFailure,
                                ).also { it.addSuppressed(primary) }
                            } finally {
                                recovery.closeQuietly()
                            }
                        }
                        throw primary
                    }
                    if (promoted) {
                        withContext(NonCancellable) {
                            if (session.changeDir(cleanDir)) {
                                runCatching { session.command("DELE $backupName") }
                            }
                        }
                    }
                }

                val finalRemoteSize = session.verifyFileSizeInDir(cleanDir, cleanName)
                if (finalRemoteSize != sentBytes) {
                    throw FtpClientException(
                        FtpFailureKind.SIZE_MISMATCH,
                        detail = "$cleanName: final=$finalRemoteSize, sent=$sentBytes",
                    )
                }

                FtpUploadOutcome(
                    remotePath = fullTargetPath,
                    bytesSent = sentBytes,
                    sha256Hex = digest.digest().toHexLower(),
                    replacedExisting = existing != null,
                )
            } finally {
                session.cleanupPendingTemp()
            }
        }
    }

    private suspend fun <T> withConsoleSession(
        config: ValidatedConfig,
        address: InetAddress,
        block: suspend (Session) -> T,
    ): T {
        val mutex = hostMutexes.computeIfAbsent(address.hostAddress ?: address.toString()) { Mutex() }
        return mutex.withLock {
            coroutineScope {
                val session = Session(config, address)
                val cancelGuard = launch(context = Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        session.closeQuietly()
                    }
                }
                try {
                    currentCoroutineContext().ensureActive()
                    session.connectAndLogin()
                    val value = block(session)
                    if (!session.isClosed) {
                        runCatching { session.command("QUIT") }
                    }
                    value
                } catch (e: CancellationException) {
                    session.closeQuietly()
                    throw e
                } catch (e: FtpClientException) {
                    throw e
                } catch (e: SocketTimeoutException) {
                    currentCoroutineContext().ensureActive()
                    throw FtpClientException(FtpFailureKind.TIMEOUT, cause = e)
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, cause = e)
                } finally {
                    cancelGuard.cancel()
                    session.closeQuietly()
                }
            }
        }
    }

    private fun resolveLocalHost(host: String): InetAddress {
        val addresses = try {
            hostResolver(host)
        } catch (e: UnknownHostException) {
            throw FtpClientException(FtpFailureKind.CONNECTION_FAILED, cause = e)
        } catch (e: IOException) {
            throw FtpClientException(FtpFailureKind.CONNECTION_FAILED, cause = e)
        }
        if (addresses.isEmpty() || !addresses.all(::isLocalNetworkAddress)) {
            throw FtpClientException(FtpFailureKind.NON_LOCAL_HOST, detail = host)
        }
        return addresses.first()
    }

    private data class ValidatedConfig(
        val host: String,
        val port: Int,
        val user: String,
        val pass: String,
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int,
    )

    private data class FtpReply(val code: Int, val message: String)

    private inner class Session(
        private val config: ValidatedConfig,
        private val serverAddress: InetAddress,
    ) {
        private val controlRef = AtomicReference<Socket?>(null)
        private val dataRef = AtomicReference<Socket?>(null)
        private val pendingTempRef = AtomicReference<String?>(null)

        private var reader: BufferedReader? = null
        private var writer: BufferedWriter? = null
        private var currentDir: String? = null
        private var epsvSupported = true
        private var mlsdSupported = true

        val isClosed: Boolean
            get() = controlRef.get()?.isClosed != false

        suspend fun connectAndLogin() {
            closeQuietly()
            currentCoroutineContext().ensureActive()
            val socket = Socket()
            controlRef.set(socket)
            socket.soTimeout = config.readTimeoutMs
            try {
                socket.connect(InetSocketAddress(serverAddress, config.port), config.connectTimeoutMs)
            } catch (e: SocketTimeoutException) {
                closeQuietly()
                currentCoroutineContext().ensureActive()
                throw FtpClientException(FtpFailureKind.TIMEOUT, cause = e)
            } catch (e: IOException) {
                closeQuietly()
                currentCoroutineContext().ensureActive()
                throw FtpClientException(FtpFailureKind.CONNECTION_FAILED, cause = e)
            }

            val r = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val w = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            reader = r
            writer = w
            currentDir = null

            val banner = readReplyFrom(r)
            if (banner.code != 220) {
                closeQuietly()
                throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, replyCode = banner.code)
            }

            val userReply = sendTo(w, r, "USER ${config.user}")
            when (userReply.code) {
                230 -> Unit
                331 -> {
                    val passReply = sendTo(w, r, "PASS ${config.pass}")
                    if (passReply.code != 230 && passReply.code != 202) {
                        closeQuietly()
                        throw FtpClientException(FtpFailureKind.AUTH_FAILED, replyCode = passReply.code)
                    }
                }
                else -> {
                    closeQuietly()
                    throw FtpClientException(FtpFailureKind.AUTH_FAILED, replyCode = userReply.code)
                }
            }

            val binReply = command("TYPE I")
            if (binReply.code !in 200..299) {
                closeQuietly()
                throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, replyCode = binReply.code)
            }
        }

        fun markPendingTemp(tempName: String) {
            pendingTempRef.set(tempName)
        }

        fun clearPendingTemp() {
            pendingTempRef.set(null)
        }

        suspend fun cleanupPendingTemp() {
            val temp = pendingTempRef.getAndSet(null) ?: return
            val sock = controlRef.get()
            val w = writer
            val r = reader
            if (sock != null && !sock.isClosed && w != null && r != null) {
                runCatching {
                    w.write("DELE $temp\r\n")
                    w.flush()
                    readReplyFrom(r)
                }
            }
        }

        fun clearDataSocket(socket: Socket) {
            dataRef.compareAndSet(socket, null)
            runCatching { socket.close() }
        }

        fun closeQuietly() {
            runCatching { dataRef.getAndSet(null)?.close() }
            val sock = controlRef.getAndSet(null)
            reader = null
            writer = null
            currentDir = null
            if (sock != null) {
                pendingTempRef.getAndSet(null)?.let { temp ->
                    runCatching { sock.getOutputStream().write("DELE $temp\r\n".toByteArray(Charsets.UTF_8)) }
                }
                runCatching { sock.close() }
            }
        }

        suspend fun changeDir(remoteDir: String): Boolean {
            if (currentDir == remoteDir) return true
            val reply = command("CWD $remoteDir")
            return if (reply.code == 250) {
                currentDir = remoteDir
                true
            } else {
                false
            }
        }

        suspend fun ensureDirectoryChain(remoteDir: String) {
            if (changeDir(remoteDir)) return
            val parts = remoteDir.split('/').filter { it.isNotEmpty() }
            var cursor = ""
            for (part in parts) {
                currentCoroutineContext().ensureActive()
                cursor = "$cursor/$part"
                if (changeDir(cursor)) continue
                enforceConsolePathSafety(cursor, writeAccess = true)
                val mkd = command("MKD $cursor")
                if (mkd.code != 257 && mkd.code != 250 && mkd.code != 550 && mkd.code != 521) {
                    throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = mkd.code, detail = cursor)
                }
                if (!changeDir(cursor)) {
                    throw FtpClientException(FtpFailureKind.NOT_FOUND, detail = cursor)
                }
            }
        }

        suspend fun renameInCurrentDir(fromName: String, toName: String) {
            val rnfr = command("RNFR $fromName")
            if (rnfr.code != 350) {
                throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = rnfr.code, detail = fromName)
            }
            val rnto = command("RNTO $toName")
            if (rnto.code !in 200..299) {
                throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = rnto.code, detail = toName)
            }
        }

        suspend fun verifyFileSizeInDir(dir: String, name: String): Long {
            if (!changeDir(dir)) return -1L
            val sizeReply = command("SIZE $name")
            if (sizeReply.code == 213) {
                parseSizeReply(sizeReply.message)?.let { return it }
            }
            val listed = listEntries(dir)
            return listed.firstOrNull { !it.isDirectory && it.name == name }?.sizeBytes ?: -1L
        }

        suspend fun deleteSingleFile(parentDir: String, name: String) {
            if (!changeDir(parentDir)) {
                throw FtpClientException(FtpFailureKind.NOT_FOUND, detail = parentDir)
            }
            val del = command("DELE $name")
            if (del.code !in 200..299) {
                throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = del.code, detail = name)
            }
        }

        suspend fun deleteDirectoryRecursive(dirPath: String, depth: Int) {
            if (depth > MAX_RECURSION_DEPTH) {
                throw FtpClientException(FtpFailureKind.TOO_LARGE, detail = dirPath)
            }
            enforceConsolePathSafety(dirPath, writeAccess = true)
            val children = listEntries(dirPath)
            for (child in children) {
                currentCoroutineContext().ensureActive()
                if (child.isDirectory) {
                    deleteDirectoryRecursive(child.path, depth + 1)
                } else {
                    deleteSingleFile(dirPath, child.name)
                }
            }
            val (parent, _) = splitParentAndName(dirPath)
            changeDir(parent)
            val rmd = command("RMD $dirPath")
            if (rmd.code !in 200..299) {
                throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = rmd.code, detail = dirPath)
            }
        }

        suspend fun listEntries(remoteDir: String): List<FtpRemoteItem> {
            val cwd = command("CWD $remoteDir")
            if (cwd.code != 250) {
                throw FtpClientException(FtpFailureKind.NOT_FOUND, replyCode = cwd.code, detail = remoteDir)
            }
            currentDir = remoteDir

            if (mlsdSupported) {
                val mlsdLines = tryReadListing("MLSD")
                if (mlsdLines != null) {
                    return mlsdLines.mapNotNull { parseMlsdEntry(it, remoteDir) }
                }
                mlsdSupported = false
                connectAndLogin()
                if (!changeDir(remoteDir)) {
                    throw FtpClientException(FtpFailureKind.NOT_FOUND, detail = remoteDir)
                }
            }

            val listLines = tryReadListing("LIST")
                ?: throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "MLSD/LIST")
            return listLines.mapNotNull { parseUnixListEntry(it, remoteDir) }
        }

        private suspend fun tryReadListing(cmd: String): List<String>? {
            val dataSocket = openPassiveDataSocket()
            var finished = false
            try {
                val reply = command(cmd)
                if (reply.code in setOf(500, 501, 502, 504)) {
                    clearDataSocket(dataSocket)
                    return null
                }
                if (reply.code != 150 && reply.code != 125) {
                    throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = reply.code, detail = cmd)
                }
                val lines = ArrayList<String>()
                BufferedReader(InputStreamReader(dataSocket.getInputStream(), Charsets.UTF_8)).use { dr ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val line = dr.readLine() ?: break
                        if (lines.size >= MAX_DIRECTORY_ENTRIES) {
                            throw FtpClientException(FtpFailureKind.TOO_LARGE, detail = cmd)
                        }
                        lines += line
                    }
                }
                clearDataSocket(dataSocket)
                val done = readReply()
                if (done.code !in 200..299) {
                    throw FtpClientException(FtpFailureKind.TRANSFER_FAILED, replyCode = done.code, detail = cmd)
                }
                finished = true
                return lines
            } finally {
                clearDataSocket(dataSocket)
                if (!finished && cmd != "MLSD") {
                    closeQuietly()
                }
            }
        }

        suspend fun openPassiveDataSocket(): Socket {
            val w = writer ?: throw FtpClientException(FtpFailureKind.CONNECTION_FAILED)
            val r = reader ?: throw FtpClientException(FtpFailureKind.CONNECTION_FAILED)

            val endpoint = try {
                if (epsvSupported) {
                    val epsv = sendTo(w, r, "EPSV")
                    if (epsv.code == 229) {
                        parseEpsvReply(epsv.message, serverAddress, hostResolver)
                    } else {
                        epsvSupported = false
                        val pasv = sendTo(w, r, "PASV")
                        if (pasv.code != 227) {
                            throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, replyCode = pasv.code)
                        }
                        parsePasvReply(pasv.message, serverAddress)
                    }
                } else {
                    val pasv = sendTo(w, r, "PASV")
                    if (pasv.code != 227) {
                        throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, replyCode = pasv.code)
                    }
                    parsePasvReply(pasv.message, serverAddress)
                }
            } catch (t: Throwable) {
                closeQuietly()
                throw t
            }

            val sock = Socket()
            dataRef.set(sock)
            try {
                currentCoroutineContext().ensureActive()
                sock.soTimeout = config.readTimeoutMs
                sock.connect(endpoint, config.connectTimeoutMs)
                currentCoroutineContext().ensureActive()
                return sock
            } catch (e: CancellationException) {
                clearDataSocket(sock)
                closeQuietly()
                throw e
            } catch (e: SocketTimeoutException) {
                clearDataSocket(sock)
                closeQuietly()
                currentCoroutineContext().ensureActive()
                throw FtpClientException(FtpFailureKind.TIMEOUT, cause = e)
            } catch (e: IOException) {
                clearDataSocket(sock)
                closeQuietly()
                currentCoroutineContext().ensureActive()
                throw FtpClientException(FtpFailureKind.CONNECTION_FAILED, cause = e)
            }
        }

        suspend fun command(line: String): FtpReply {
            val w = writer ?: throw FtpClientException(FtpFailureKind.CONNECTION_FAILED)
            val r = reader ?: throw FtpClientException(FtpFailureKind.CONNECTION_FAILED)
            return sendTo(w, r, line)
        }

        suspend fun readReply(): FtpReply {
            val r = reader ?: throw FtpClientException(FtpFailureKind.CONNECTION_FAILED)
            return readReplyFrom(r)
        }
    }

    private suspend fun sendTo(writer: BufferedWriter, reader: BufferedReader, cmd: String): FtpReply {
        currentCoroutineContext().ensureActive()
        writer.write(cmd)
        writer.write("\r\n")
        writer.flush()
        return readReplyFrom(reader)
    }

    private suspend fun readReplyFrom(reader: BufferedReader): FtpReply {
        currentCoroutineContext().ensureActive()
        val first = reader.readLine() ?: throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "EOF")
        if (first.length < 3) throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "Short reply")
        val code = first.substring(0, 3).toIntOrNull()
            ?: throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "Invalid code")
        if (first.length == 3 || first[3] == ' ') return FtpReply(code, first)
        if (first[3] != '-') throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "Invalid separator")

        val prefix = first.substring(0, 3)
        val combined = StringBuilder(first)
        var count = 1
        while (true) {
            currentCoroutineContext().ensureActive()
            val next = reader.readLine() ?: throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "EOF")
            if (++count > MAX_REPLY_LINES) {
                throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "Reply overflow")
            }
            combined.append('\n').append(next)
            if (next == prefix || (next.length >= 4 && next.startsWith(prefix) && next[3] == ' ')) {
                return FtpReply(code, combined.toString())
            }
        }
    }

    private fun validateConfig(config: FtpEndpointConfig): ValidatedConfig {
        if (hasControlChars(config.host) || hasControlChars(config.username) || hasControlChars(config.password)) {
            throw FtpClientException(FtpFailureKind.INVALID_TARGET)
        }
        val cleanHost = config.host.trim()
        if (cleanHost.isEmpty() || cleanHost.any { it.isWhitespace() }) {
            throw FtpClientException(FtpFailureKind.INVALID_TARGET)
        }
        if (config.port !in 1..65535 || config.connectTimeoutMs <= 0 || config.readTimeoutMs <= 0) {
            throw FtpClientException(FtpFailureKind.INVALID_TARGET)
        }
        val cleanUser = config.username.trim().ifEmpty { DEFAULT_USER }
        return ValidatedConfig(
            host = cleanHost,
            port = config.port,
            user = cleanUser,
            pass = config.password,
            connectTimeoutMs = config.connectTimeoutMs,
            readTimeoutMs = config.readTimeoutMs,
        )
    }

    companion object {
        const val DEFAULT_PORT = 21
        const val DEFAULT_USER = "anonymous"
        const val DEFAULT_PASS = "celldroidkit@local"
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_READ_TIMEOUT_MS = 30_000
        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val MAX_DIRECTORY_ENTRIES = 10_000
        private const val MAX_REPLY_LINES = 64
        private const val MAX_RECURSION_DEPTH = 24

        private val PASV_REGEX = Regex("""(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3})""")
        private val UNIX_LIST_REGEX = Regex(
            """^([dl-])([rwxstST-]{9})\s+\d+\s+\S+\s+\S+\s+(\d+)\s+([A-Za-z]{3})\s+(\d{1,2})\s+(\d{2}:\d{2}|\d{4})\s+(.+)$""",
        )
        private val TOTAL_HEADER_REGEX = Regex("""^total\s+\d+$""", RegexOption.IGNORE_CASE)
        private val USB_UNIT_REGEX = Regex("""^dev_usb\d{3}$""")
        private val UTC_TIMESTAMP_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.ROOT)

        private val PROTECTED_ROOT_SEGMENTS = setOf(
            "dev_blind",
            "dev_flash",
            "dev_flash2",
            "dev_flash3",
            "dev_rewrite",
        )
        private val ALLOWED_ROOT_SEGMENTS = setOf(
            "dev_hdd0",
            "dev_hdd1",
            "dev_sd",
            "dev_ms",
            "dev_cf",
            "dev_bdvd",
        )
        private val READ_ONLY_ROOT_SEGMENTS = setOf("dev_bdvd")

        private val hostMutexes = ConcurrentHashMap<String, Mutex>()

        internal fun hasControlChars(value: String): Boolean =
            value.any { it < ' ' || it == '\u007F' }

        fun isLocalNetworkAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isMulticastAddress) return false
            if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
            return address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC
        }

        internal fun isProtectedSystemRootSegment(segment: String): Boolean =
            segment.lowercase(Locale.ROOT) in PROTECTED_ROOT_SEGMENTS

        fun validateSimpleName(name: String): String {
            if (hasControlChars(name)) {
                throw FtpClientException(FtpFailureKind.INVALID_NAME)
            }
            val clean = name.trim()
            if (
                clean.isEmpty() ||
                clean.length > 255 ||
                '/' in clean ||
                '\\' in clean ||
                clean == "." ||
                clean == ".." ||
                ".." in clean
            ) {
                throw FtpClientException(FtpFailureKind.INVALID_NAME, detail = clean)
            }
            return clean
        }

        fun normalizeRemotePath(remotePath: String): String {
            if (hasControlChars(remotePath)) {
                throw FtpClientException(FtpFailureKind.INVALID_PATH)
            }
            val trimmed = remotePath.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith('/') || '\\' in trimmed) {
                throw FtpClientException(FtpFailureKind.INVALID_PATH, detail = trimmed)
            }
            val segments = trimmed.split('/').filter { it.isNotEmpty() }
            if (segments.any { it == "." || it == ".." || ".." in it }) {
                throw FtpClientException(FtpFailureKind.INVALID_PATH, detail = trimmed)
            }
            return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
        }

        fun joinRemotePath(parentDir: String, childName: String): String {
            val cleanParent = normalizeRemotePath(parentDir)
            val cleanChild = validateSimpleName(childName)
            return if (cleanParent == "/") "/$cleanChild" else "$cleanParent/$cleanChild"
        }

        fun splitParentAndName(normalizedPath: String): Pair<String, String> {
            val idx = normalizedPath.lastIndexOf('/')
            if (idx < 0 || idx == normalizedPath.lastIndex) {
                throw FtpClientException(FtpFailureKind.INVALID_PATH, detail = normalizedPath)
            }
            val parent = if (idx == 0) "/" else normalizedPath.substring(0, idx)
            val name = validateSimpleName(normalizedPath.substring(idx + 1))
            return parent to name
        }

        fun enforceConsolePathSafety(normalizedPath: String, writeAccess: Boolean) {
            if (normalizedPath == "/") {
                if (writeAccess) {
                    throw FtpClientException(FtpFailureKind.PROTECTED_PATH, detail = normalizedPath)
                }
                return
            }
            val segments = normalizedPath.split('/').filter { it.isNotEmpty() }
            val root = segments.first().lowercase(Locale.ROOT)
            if (root in PROTECTED_ROOT_SEGMENTS) {
                throw FtpClientException(FtpFailureKind.PROTECTED_PATH, detail = normalizedPath)
            }
            val allowedUnit = root in ALLOWED_ROOT_SEGMENTS || USB_UNIT_REGEX.matches(root)
            if (!allowedUnit) {
                throw FtpClientException(FtpFailureKind.PROTECTED_PATH, detail = normalizedPath)
            }
            if (writeAccess) {
                if (root in READ_ONLY_ROOT_SEGMENTS) {
                    throw FtpClientException(FtpFailureKind.PROTECTED_PATH, detail = normalizedPath)
                }
                if (root == "dev_hdd0" && segments.getOrNull(1)?.equals("vsh", ignoreCase = true) == true) {
                    throw FtpClientException(FtpFailureKind.PROTECTED_PATH, detail = normalizedPath)
                }
            }
        }

        internal fun parseSizeReply(replyMessage: String): Long? =
            replyMessage.substringAfter(' ', "").trim().toLongOrNull()?.takeIf { it >= 0L }

        internal fun parseMlsdEntry(rawLine: String, parentDir: String): FtpRemoteItem? {
            if (rawLine.isBlank() || hasControlChars(rawLine)) return null
            val spaceIdx = rawLine.indexOf(' ')
            if (spaceIdx <= 0 || spaceIdx == rawLine.lastIndex) return null
            val factsPart = rawLine.substring(0, spaceIdx)
            if (!factsPart.endsWith(';')) return null
            val rawName = rawLine.substring(spaceIdx + 1)
            if (rawName.isBlank() || rawName == "." || rawName == ".." || '/' in rawName || '\\' in rawName) {
                return null
            }

            var typeValue = ""
            var sizeValue = 0L
            var modifyEpoch: Long? = null
            var anyFact = false

            for (fact in factsPart.split(';')) {
                if (fact.isEmpty()) continue
                val eq = fact.indexOf('=')
                if (eq <= 0) return null
                anyFact = true
                val key = fact.substring(0, eq).trim().lowercase(Locale.ROOT)
                val value = fact.substring(eq + 1).trim()
                when (key) {
                    "type" -> typeValue = value.lowercase(Locale.ROOT)
                    "size", "sizd" -> sizeValue = value.toLongOrNull()?.coerceAtLeast(0L) ?: return null
                    "modify" -> modifyEpoch = parseUtcTimestamp(value)
                }
            }
            if (!anyFact) return null
            if (typeValue == "cdir" || typeValue == "pdir" || typeValue.contains("slink")) return null
            if (typeValue != "file" && typeValue != "dir") return null

            val isDir = typeValue == "dir"
            val base = if (parentDir == "/") "" else parentDir
            return FtpRemoteItem(
                name = rawName,
                path = "$base/$rawName",
                isDirectory = isDir,
                sizeBytes = if (isDir) 0L else sizeValue,
                modifiedEpochSec = modifyEpoch,
            )
        }

        internal fun parseUnixListEntry(rawLine: String, parentDir: String): FtpRemoteItem? {
            val clean = rawLine.trimStart()
            if (clean.isEmpty() || hasControlChars(clean)) return null
            if (TOTAL_HEADER_REGEX.matches(clean.trimEnd())) return null
            val match = UNIX_LIST_REGEX.matchEntire(clean) ?: return null
            val kindChar = match.groupValues[1]
            if (kindChar == "l") return null
            val isDir = kindChar == "d"
            val size = match.groupValues[3].toLongOrNull()?.coerceAtLeast(0L) ?: return null
            val name = match.groupValues[7]
            if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name) return null
            val base = if (parentDir == "/") "" else parentDir
            return FtpRemoteItem(
                name = name,
                path = "$base/$name",
                isDirectory = isDir,
                sizeBytes = if (isDir) 0L else size,
                modifiedEpochSec = null,
            )
        }

        private fun parseUtcTimestamp(value: String): Long? {
            if (value.length < 14 || !value.take(14).all { it in '0'..'9' }) return null
            return runCatching {
                LocalDateTime.parse(value.substring(0, 14), UTC_TIMESTAMP_FORMAT)
                    .toInstant(ZoneOffset.UTC)
                    .epochSecond
            }.getOrNull()
        }

        internal fun parsePasvReply(replyMessage: String, expectedHost: InetAddress): InetSocketAddress {
            val match = PASV_REGEX.find(replyMessage)
                ?: throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "PASV")
            val nums = (1..6).map { idx ->
                val v = match.groupValues[idx].toIntOrNull()
                    ?: throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "PASV")
                if (v !in 0..255) throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "PASV")
                v
            }
            val addr = InetAddress.getByAddress(
                byteArrayOf(nums[0].toByte(), nums[1].toByte(), nums[2].toByte(), nums[3].toByte()),
            )
            if (addr != expectedHost) {
                throw FtpClientException(FtpFailureKind.PASV_HOST_MISMATCH)
            }
            val port = (nums[4] shl 8) or nums[5]
            if (port !in 1..65535) throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "PASV port")
            return InetSocketAddress(expectedHost, port)
        }

        internal fun parseEpsvReply(
            replyMessage: String,
            expectedHost: InetAddress,
            resolver: (String) -> Array<InetAddress>,
        ): InetSocketAddress {
            val open = replyMessage.indexOf('(')
            val close = if (open >= 0) replyMessage.indexOf(')', open + 1) else -1
            if (open < 0 || close < 0) throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "EPSV")
            val payload = replyMessage.substring(open + 1, close)
            if (payload.length < 5) throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "EPSV")
            val delim = payload[0]
            if (delim.code !in 33..126 || payload.last() != delim) {
                throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "EPSV")
            }
            val fields = payload.substring(1, payload.length - 1).split(delim)
            if (fields.size != 3) throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "EPSV")
            val hostField = fields[1]
            if (hostField.isNotEmpty()) {
                val resolved = runCatching { resolver(hostField) }.getOrNull()
                if (resolved == null || resolved.isEmpty() || !resolved.all { it == expectedHost }) {
                    throw FtpClientException(FtpFailureKind.PASV_HOST_MISMATCH)
                }
            }
            val port = fields[2].toIntOrNull()
            if (port == null || port !in 1..65535) {
                throw FtpClientException(FtpFailureKind.PROTOCOL_ERROR, detail = "EPSV port")
            }
            return InetSocketAddress(expectedHost, port)
        }

        private fun shortToken(): String = UUID.randomUUID().toString().replace("-", "").take(12)

        private fun emptySha256Hex(): String =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }
}

internal fun ByteArray.toHexLower(): String = buildString(size * 2) {
    for (b in this@toHexLower) {
        val v = b.toInt() and 0xFF
        append(HEX_DIGITS[v ushr 4])
        append(HEX_DIGITS[v and 0x0F])
    }
}

private const val HEX_DIGITS = "0123456789abcdef"
