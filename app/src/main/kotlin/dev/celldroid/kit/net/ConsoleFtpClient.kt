package dev.celldroid.kit.net

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pastas remotas padrão do servidor FTP webMAN MOD para imagens ISO e capas temporárias. */
enum class ConsoleIsoFtpFolder(val remotePath: String) {
    PS3ISO("/dev_hdd0/PS3ISO"),
    PS2ISO("/dev_hdd0/PS2ISO"),
    PSXISO("/dev_hdd0/PSXISO"),
    PSPISO("/dev_hdd0/PSPISO"),
    BDISO("/dev_hdd0/BDISO"),
    DVDISO("/dev_hdd0/DVDISO"),
    ;

    companion object {
        const val WMTMP_DIR = "/dev_hdd0/tmp/wmtmp"
    }
}

/** Códigos de erro tipados do cliente FTP local para tradução na camada de interface. */
enum class FtpErrorCode {
    INVALID_TARGET,
    NON_LOCAL_HOST,
    INVALID_INPUT,
    INVALID_REMOTE_PATH,
    CONNECTION_FAILED,
    TIMEOUT,
    AUTH_FAILED,
    PROTOCOL_ERROR,
    PASV_HOST_MISMATCH,
    DIRECTORY_ERROR,
    TRANSFER_FAILED,
    SOURCE_UNAVAILABLE,
}

/** Exceção tipada do cliente FTP local (sem mensagens localizadas fixas). */
class ConsoleFtpException(
    val code: FtpErrorCode,
    val replyCode: Int? = null,
    val detail: String? = null,
    cause: Throwable? = null,
) : IOException(formatMessage(code, replyCode, detail), cause) {
    companion object {
        private fun formatMessage(code: FtpErrorCode, replyCode: Int?, detail: String?): String = buildString {
            append("FTP ")
            append(code.name)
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

data class FtpTargetConfig(
    val host: String,
    val port: Int = ConsoleFtpClient.DEFAULT_FTP_PORT,
    val username: String = ConsoleFtpClient.DEFAULT_ANONYMOUS_USER,
    val password: String = ConsoleFtpClient.DEFAULT_ANONYMOUS_PASS,
    val remoteDir: String = ConsoleIsoFtpFolder.PS3ISO.remotePath,
    val connectTimeoutMs: Int = ConsoleFtpClient.DEFAULT_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int = ConsoleFtpClient.DEFAULT_READ_TIMEOUT_MS,
    val overwriteExisting: Boolean = false,
)

data class FtpUploadItem(
    val remoteFileName: String,
    val sizeBytes: Long,
    val remoteDir: String? = null,
    val openInputStream: () -> InputStream,
) {
    companion object {
        fun fromFile(
            file: File,
            remoteFileName: String = file.name,
            remoteDir: String? = null,
        ): FtpUploadItem = FtpUploadItem(
            remoteFileName = remoteFileName,
            sizeBytes = if (file.isFile) file.length() else -1L,
            remoteDir = remoteDir,
            openInputStream = {
                if (!file.isFile) {
                    throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, detail = remoteFileName)
                }
                file.inputStream()
            },
        )
    }
}

data class FtpProgress(
    val bytesSent: Long,
    val totalBytes: Long,
    val fileName: String,
    val fileIndex: Int,
    val totalFiles: Int,
    val fileBytesSent: Long,
    val fileTotalBytes: Long,
)

data class FtpUploadResult(
    val uploadedFiles: List<String>,
    val totalBytesSent: Long,
    val remoteDir: String,
)

/**
 * Cliente FTP puro em Kotlin (RFC 959 / RFC 2428) restrito à rede local (LAN), com suporte a
 * modo binário (`TYPE I`), `EPSV` com fallback para `PASV` anti-bounce, criação segura de diretórios
 * (`MKD`) e cancelamento cooperativo imediato com fechamento dos sockets de controle e dados.
 */
class ConsoleFtpClient(
    private val hostResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
) {
    suspend fun uploadFiles(
        config: FtpTargetConfig,
        files: List<FtpUploadItem>,
        onProgress: ((FtpProgress) -> Unit)? = null,
    ): FtpUploadResult = withContext(Dispatchers.IO) {
        val cleanHost = validateHost(config.host)
        if (config.port !in 1..65535 || config.connectTimeoutMs <= 0 || config.readTimeoutMs <= 0) {
            throw ConsoleFtpException(FtpErrorCode.INVALID_TARGET)
        }
        val cleanUser = validateCredential(config.username, allowBlank = false)
        val cleanPass = validateCredential(config.password, allowBlank = true)
        val defaultRemoteDir = normalizeAndValidateRemoteDir(config.remoteDir)

        val validatedItems = files.map { item ->
            val cleanName = validateRemoteFileName(item.remoteFileName)
            val targetDir = item.remoteDir?.let(::normalizeAndValidateRemoteDir) ?: defaultRemoteDir
            ValidatedUploadItem(
                remoteFileName = cleanName,
                remoteDir = targetDir,
                sizeBytes = item.sizeBytes.coerceAtLeast(0L),
                openInputStream = item.openInputStream,
            )
        }

        val serverAddress = resolveAndVerifyLocalAddress(cleanHost)
        if (validatedItems.isEmpty()) {
            return@withContext FtpUploadResult(
                uploadedFiles = emptyList(),
                totalBytesSent = 0L,
                remoteDir = defaultRemoteDir,
            )
        }

        val controlSocketRef = AtomicReference<Socket?>(null)
        val dataSocketRef = AtomicReference<Socket?>(null)

        val pendingTemporary = AtomicReference<String?>(null)

        fun closeSocketsQuietly() {
            runCatching { dataSocketRef.getAndSet(null)?.close() }
            val socket = controlSocketRef.getAndSet(null) ?: return
            pendingTemporary.getAndSet(null)?.let { name ->
                runCatching {
                    socket.getOutputStream().write("DELE $name\r\n".toByteArray())
                }
            }
            runCatching { socket.close() }
        }

        val cancelWatcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                closeSocketsQuietly()
            }
        }

        try {
            currentCoroutineContext().ensureActive()

            val controlSocket = Socket()
            controlSocketRef.set(controlSocket)
            currentCoroutineContext().ensureActive()
            controlSocket.soTimeout = config.readTimeoutMs
            try {
                controlSocket.connect(InetSocketAddress(serverAddress, config.port), config.connectTimeoutMs)
            } catch (e: SocketTimeoutException) {
                currentCoroutineContext().ensureActive()
                throw ConsoleFtpException(FtpErrorCode.TIMEOUT, cause = e)
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, cause = e)
            }

            val reader = BufferedReader(InputStreamReader(controlSocket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(controlSocket.getOutputStream(), Charsets.UTF_8))

            val greeting = readReply(reader)
            if (greeting.code != 220) {
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, replyCode = greeting.code)
            }

            authenticate(writer, reader, cleanUser, cleanPass)

            val typeReply = sendCommand(writer, reader, "TYPE I")
            if (typeReply.code !in 200..299) {
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, replyCode = typeReply.code)
            }

            val totalBytes = validatedItems.sumOf { it.sizeBytes }
            val totalFiles = validatedItems.size
            val uploaded = ArrayList<String>(totalFiles)
            val buffer = ByteArray(BUFFER_SIZE)
            var overallBytesSent = 0L
            var currentDir: String? = null
            var epsvSupported = true

            for ((index, item) in validatedItems.withIndex()) {
                currentCoroutineContext().ensureActive()

                if (currentDir != item.remoteDir) {
                    ensureAndChangeDirectory(writer, reader, item.remoteDir)
                    currentDir = item.remoteDir
                }

                suspend fun requireAbsent(name: String) {
                    val reply = sendCommand(writer, reader, "SIZE $name")
                    if (reply.code != 550) {
                        throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, reply.code, name)
                    }
                }
                if (!config.overwriteExisting) requireAbsent(item.remoteFileName)
                val temporary = ".cdk_tmp_${java.util.UUID.randomUUID()}"
                requireAbsent(temporary)
                try {
                    val inputStream = try {
                        item.openInputStream()
                    } catch (e: ConsoleFtpException) {
                        throw e
                    } catch (e: FileNotFoundException) {
                        throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, detail = item.remoteFileName, cause = e)
                    } catch (e: IOException) {
                        throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, detail = item.remoteFileName, cause = e)
                    }

                    inputStream.use { source ->
                        val (dataEndpoint, usedEpsv) = negotiatePassiveEndpoint(
                            writer = writer,
                            reader = reader,
                            serverAddress = serverAddress,
                            tryEpsv = epsvSupported,
                        )
                        epsvSupported = usedEpsv

                        val dataSocket = Socket()
                        dataSocketRef.set(dataSocket)
                        currentCoroutineContext().ensureActive()
                        dataSocket.soTimeout = config.readTimeoutMs

                        var fileBytesSent = 0L
                        try {
                            dataSocket.connect(dataEndpoint, config.connectTimeoutMs)
                            currentCoroutineContext().ensureActive()

                            val storReply = sendCommand(writer, reader, "STOR $temporary")
                            if (storReply.code != 150 && storReply.code != 125) {
                                throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, replyCode = storReply.code)
                            }

                            pendingTemporary.set(temporary)
                            onProgress?.invoke(
                                FtpProgress(
                                    bytesSent = overallBytesSent,
                                    totalBytes = totalBytes,
                                    fileName = item.remoteFileName,
                                    fileIndex = index,
                                    totalFiles = totalFiles,
                                    fileBytesSent = 0L,
                                    fileTotalBytes = item.sizeBytes,
                                ),
                            )

                            val dataOut = dataSocket.getOutputStream()
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = source.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue
                                currentCoroutineContext().ensureActive()
                                dataOut.write(buffer, 0, read)
                                fileBytesSent += read
                                overallBytesSent += read
                                onProgress?.invoke(
                                    FtpProgress(
                                        bytesSent = overallBytesSent,
                                        totalBytes = totalBytes,
                                        fileName = item.remoteFileName,
                                        fileIndex = index,
                                        totalFiles = totalFiles,
                                        fileBytesSent = fileBytesSent,
                                        fileTotalBytes = item.sizeBytes,
                                    ),
                                )
                            }
                            dataOut.flush()
                        } finally {
                            dataSocketRef.compareAndSet(dataSocket, null)
                            runCatching { dataSocket.close() }
                        }

                        currentCoroutineContext().ensureActive()
                        val doneReply = readReply(reader)
                        if (doneReply.code !in 200..299 || item.sizeBytes > 0 && fileBytesSent != item.sizeBytes) {
                            throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, replyCode = doneReply.code)
                        }
                    }

                    if (!config.overwriteExisting) requireAbsent(item.remoteFileName)
                    val from = sendCommand(writer, reader, "RNFR $temporary")
                    if (from.code != 350) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, from.code)
                    var to = sendCommand(writer, reader, "RNTO ${item.remoteFileName}")
                    if (to.code !in 200..299 && config.overwriteExisting) {
                        val sizeReply = sendCommand(writer, reader, "SIZE ${item.remoteFileName}")
                        if (sizeReply.code == 213) {
                            val backup = ".cdk_bak_${java.util.UUID.randomUUID()}"
                            requireAbsent(backup)
                            val bakFrom = sendCommand(writer, reader, "RNFR ${item.remoteFileName}")
                            if (bakFrom.code != 350) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, bakFrom.code)
                            val bakTo = sendCommand(writer, reader, "RNTO $backup")
                            if (bakTo.code !in 200..299) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, bakTo.code)
                            var promoted = false
                            try {
                                val retryFrom = sendCommand(writer, reader, "RNFR $temporary")
                                if (retryFrom.code != 350) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, retryFrom.code)
                                to = sendCommand(writer, reader, "RNTO ${item.remoteFileName}")
                                if (to.code in 200..299) {
                                    promoted = true
                                    pendingTemporary.set(null)
                                }
                            } finally {
                                if (promoted) {
                                    runCatching { sendCommand(writer, reader, "DELE $backup") }
                                } else {
                                    runCatching {
                                        val restoreFrom = sendCommand(writer, reader, "RNFR $backup")
                                        if (restoreFrom.code == 350) {
                                            sendCommand(writer, reader, "RNTO ${item.remoteFileName}")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (to.code !in 200..299) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, to.code)
                    pendingTemporary.set(null)
                } finally {
                    if (pendingTemporary.getAndSet(null) != null && !controlSocket.isClosed) {
                        // A pending transfer reply may still be queued. No further commands follow on failure.
                        runCatching {
                            writer.write("DELE $temporary\r\n")
                            writer.flush()
                            readReply(reader)
                        }
                    }
                }
                uploaded += item.remoteFileName
            }

            runCatching {
                sendCommand(writer, reader, "QUIT")
            }

            FtpUploadResult(
                uploadedFiles = uploaded,
                totalBytesSent = overallBytesSent,
                remoteDir = defaultRemoteDir,
            )
        } catch (e: CancellationException) {
            closeSocketsQuietly()
            throw e
        } catch (e: ConsoleFtpException) {
            currentCoroutineContext().ensureActive()
            throw e
        } catch (e: SocketTimeoutException) {
            currentCoroutineContext().ensureActive()
            throw ConsoleFtpException(FtpErrorCode.TIMEOUT, cause = e)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, cause = e)
        } finally {
            cancelWatcher.cancel()
            closeSocketsQuietly()
        }
    }

    private fun resolveAndVerifyLocalAddress(host: String): InetAddress {
        val addresses = try {
            hostResolver(host)
        } catch (e: UnknownHostException) {
            throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, cause = e)
        } catch (e: IOException) {
            throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, cause = e)
        }
        if (addresses.isEmpty() || !addresses.all { isLocalNetworkAddress(it) }) {
            throw ConsoleFtpException(FtpErrorCode.NON_LOCAL_HOST)
        }
        return addresses.first()
    }

    private suspend fun authenticate(
        writer: BufferedWriter,
        reader: BufferedReader,
        username: String,
        password: String,
    ) {
        val userReply = sendCommand(writer, reader, "USER $username")
        when (userReply.code) {
            230 -> return
            331 -> {
                val passReply = sendCommand(writer, reader, "PASS $password")
                if (passReply.code != 230 && passReply.code != 202) {
                    throw ConsoleFtpException(FtpErrorCode.AUTH_FAILED, replyCode = passReply.code)
                }
            }
            else -> throw ConsoleFtpException(FtpErrorCode.AUTH_FAILED, replyCode = userReply.code)
        }
    }

    private suspend fun ensureAndChangeDirectory(
        writer: BufferedWriter,
        reader: BufferedReader,
        remoteDir: String,
    ) {
        val directCwd = sendCommand(writer, reader, "CWD $remoteDir")
        if (directCwd.code == 250) return

        val segments = remoteDir.split('/').filter { it.isNotEmpty() }
        var prefix = ""
        for ((index, segment) in segments.withIndex()) {
            currentCoroutineContext().ensureActive()
            prefix = "$prefix/$segment"
            val isLast = index == segments.lastIndex
            if (!isLast) {
                val probe = sendCommand(writer, reader, "CWD $prefix")
                if (probe.code == 250) continue
            }
            val mkdReply = sendCommand(writer, reader, "MKD $prefix")
            if (mkdReply.code != 257 && mkdReply.code != 250 && mkdReply.code != 550 && mkdReply.code != 521) {
                throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR, replyCode = mkdReply.code)
            }
            val cwdReply = sendCommand(writer, reader, "CWD $prefix")
            if (cwdReply.code != 250) {
                throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR, replyCode = cwdReply.code)
            }
        }
    }

    private suspend fun negotiatePassiveEndpoint(
        writer: BufferedWriter,
        reader: BufferedReader,
        serverAddress: InetAddress,
        tryEpsv: Boolean,
    ): Pair<InetSocketAddress, Boolean> {
        if (tryEpsv) {
            val epsvReply = sendCommand(writer, reader, "EPSV")
            if (epsvReply.code == 229) {
                val endpoint = parseEpsvEndpoint(epsvReply.message, serverAddress, hostResolver)
                return endpoint to true
            }
        }
        val pasvReply = sendCommand(writer, reader, "PASV")
        if (pasvReply.code != 227) {
            throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, replyCode = pasvReply.code)
        }
        val endpoint = parsePasvEndpoint(pasvReply.message, serverAddress)
        return endpoint to false
    }

    private suspend fun sendCommand(
        writer: BufferedWriter,
        reader: BufferedReader,
        command: String,
    ): FtpReply {
        currentCoroutineContext().ensureActive()
        writer.write(command)
        writer.write("\r\n")
        writer.flush()
        return readReply(reader)
    }

    private suspend fun readReply(reader: BufferedReader): FtpReply {
        currentCoroutineContext().ensureActive()
        val firstLine = reader.readLine()
            ?: throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "EOF")
        if (firstLine.length < 3) {
            throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Short reply")
        }
        val code = firstLine.substring(0, 3).toIntOrNull()
            ?: throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Invalid reply code")
        if (firstLine.length == 3 || firstLine[3] == ' ') {
            return FtpReply(code, firstLine)
        }
        if (firstLine[3] != '-') {
            throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Malformed reply")
        }
        val prefix = firstLine.substring(0, 3)
        val combined = StringBuilder(firstLine)
        var linesRead = 1
        while (true) {
            currentCoroutineContext().ensureActive()
            val next = reader.readLine()
                ?: throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "EOF in multiline reply")
            linesRead++
            if (linesRead > MAX_REPLY_LINES) {
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Reply too long")
            }
            combined.append('\n').append(next)
            if (next == prefix || (next.length >= 4 && next.startsWith(prefix) && next[3] == ' ')) {
                return FtpReply(code, combined.toString())
            }
        }
    }

    private data class FtpReply(
        val code: Int,
        val message: String,
    )

    private data class ValidatedUploadItem(
        val remoteFileName: String,
        val remoteDir: String,
        val sizeBytes: Long,
        val openInputStream: () -> InputStream,
    )

    companion object {
        const val DEFAULT_FTP_PORT = 21
        const val DEFAULT_ANONYMOUS_USER = "anonymous"
        const val DEFAULT_ANONYMOUS_PASS = "celldroidkit@local"
        const val WMTMP_DIR = ConsoleIsoFtpFolder.WMTMP_DIR
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_READ_TIMEOUT_MS = 30_000
        const val BUFFER_SIZE = 64 * 1024

        private const val MAX_REPLY_LINES = 64
        private val PASV_REGEX = Regex("""(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3})""")

        fun isLocalNetworkAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isMulticastAddress) return false
            if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
            // IPv6 ULA (fc00::/7).
            return address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC
        }

        internal fun hasControlChars(value: String): Boolean =
            value.any { it < ' ' || it == '\u007F' }

        internal fun validateHost(host: String): String {
            if (hasControlChars(host)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT)
            }
            val clean = host.trim()
            if (clean.isEmpty() || clean.any { it.isWhitespace() }) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_TARGET)
            }
            return clean
        }

        internal fun validateCredential(value: String, allowBlank: Boolean): String {
            if (hasControlChars(value)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT)
            }
            if (!allowBlank && value.isBlank()) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT)
            }
            return value
        }

        internal fun validateRemoteFileName(fileName: String): String {
            if (hasControlChars(fileName)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT)
            }
            val clean = fileName.trim()
            if (
                clean.isEmpty() ||
                '/' in clean ||
                '\\' in clean ||
                clean == "." ||
                clean == ".." ||
                ".." in clean
            ) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH)
            }
            return clean
        }

        internal fun normalizeAndValidateRemoteDir(remoteDir: String): String {
            if (hasControlChars(remoteDir)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT)
            }
            val trimmed = remoteDir.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith('/') || '\\' in trimmed) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH)
            }
            val segments = trimmed.split('/').filter { it.isNotEmpty() }
            if (segments.any { it == "." || it == ".." }) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH)
            }
            return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
        }

        internal fun parsePasvEndpoint(replyMessage: String, expectedHost: InetAddress): InetSocketAddress {
            val match = PASV_REGEX.find(replyMessage)
                ?: throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Invalid PASV reply")
            val octets = (1..6).map { idx ->
                val value = match.groupValues[idx].toIntOrNull()
                    ?: throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Invalid PASV number")
                if (value !in 0..255) {
                    throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Out-of-range PASV number")
                }
                value
            }
            val pasvAddress = InetAddress.getByAddress(
                byteArrayOf(octets[0].toByte(), octets[1].toByte(), octets[2].toByte(), octets[3].toByte()),
            )
            if (pasvAddress != expectedHost) {
                throw ConsoleFtpException(FtpErrorCode.PASV_HOST_MISMATCH)
            }
            val port = (octets[4] shl 8) or octets[5]
            if (port !in 1..65535) {
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Invalid PASV port")
            }
            return InetSocketAddress(expectedHost, port)
        }

        internal fun parseEpsvEndpoint(
            replyMessage: String,
            expectedHost: InetAddress,
            hostResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
        ): InetSocketAddress {
            val openIdx = replyMessage.indexOf('(')
            val closeIdx = if (openIdx >= 0) replyMessage.indexOf(')', openIdx + 1) else -1
            if (openIdx < 0 || closeIdx < 0) {
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Invalid EPSV reply")
            }
            val payload = replyMessage.substring(openIdx + 1, closeIdx)
            if (payload.length < 5) {
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Short EPSV payload")
            }
            val delimiter = payload[0]
            if (delimiter.code !in 33..126 || payload.last() != delimiter) {
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Invalid EPSV delimiter")
            }
            val parts = payload.substring(1, payload.length - 1).split(delimiter)
            if (parts.size != 3) {
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Invalid EPSV fields")
            }
            val addrPart = parts[1]
            if (addrPart.isNotEmpty()) {
                val resolved = runCatching { hostResolver(addrPart) }.getOrNull()
                if (resolved == null || resolved.isEmpty() || !resolved.all { it == expectedHost }) {
                    throw ConsoleFtpException(FtpErrorCode.PASV_HOST_MISMATCH)
                }
            }
            val port = parts[2].toIntOrNull()
            if (port == null || port !in 1..65535) {
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, detail = "Invalid EPSV port")
            }
            return InetSocketAddress(expectedHost, port)
        }
    }
}
