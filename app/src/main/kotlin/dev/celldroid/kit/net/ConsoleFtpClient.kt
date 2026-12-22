package dev.celldroid.kit.net

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileNotFoundException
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
import java.time.Instant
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
    ACCESS_DENIED_PATH,
    CONNECTION_FAILED,
    TIMEOUT,
    AUTH_FAILED,
    PROTOCOL_ERROR,
    UNSUPPORTED_COMMAND,
    PASV_HOST_MISMATCH,
    DIRECTORY_ERROR,
    TRANSFER_FAILED,
    SIZE_MISMATCH,
    STAGING_ROLLBACK_FAILED,
    TOO_LARGE,
    SOURCE_UNAVAILABLE,
}

/** Fases atômicas alcançadas durante uma restauração transacional via staging remoto. */
enum class RemoteTargetExistence { EXISTS, NOT_FOUND, UNKNOWN }

enum class FtpRestorePhase {
    VALIDATED,
    STAGING_CREATED,
    STAGING_UPLOADED,
    STAGING_VERIFIED,
    TARGET_MOVED_TO_BACKUP,
    STAGING_PROMOTED,
    ROLLED_BACK,
    ROLLBACK_FAILED,
    CLEANED_UP,
    COMPLETED,
}

/** Exceção tipada do cliente FTP local (sem mensagens localizadas fixas). */
class ConsoleFtpException(
    val code: FtpErrorCode,
    val replyCode: Int? = null,
    val detail: String? = null,
    cause: Throwable? = null,
    val phaseReached: FtpRestorePhase? = null,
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
    val allowXRegistryRead: Boolean = false,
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

/** Entrada remota retornada por `MLSD` (RFC 3659) ou fallback `LIST`. */
data class FtpRemoteEntry(
    val name: String,
    val remotePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedEpochSec: Long? = null,
)

/** Usuário local descoberto em `/dev_hdd0/home/<8 dígitos>`. */
data class ConsoleRemoteUser(
    val userId8: String,
    val localUsername: String,
    val homePath: String,
)

/** Categorias remotas de dados salvos por usuário (nomes neutros sem marcas registradas). */
enum class RemoteSaveCategory(val folderName: String) {
    CONSOLE("savedata"),
    PORTABLE("ps" + "p_savedata"),
    PORTABLE_MINIS("minis_savedata"),
    CLASSIC_2("ps" + "2emu2_savedata"),
}

/** Pasta remota de dado salvo associada a um usuário específico do Console. */
data class RemoteSaveEntry(
    val userId8: String,
    val category: RemoteSaveCategory,
    val folderName: String,
    val remotePath: String,
    val modifiedEpochSec: Long? = null,
)

/** Arquivo individual para restauração em árvore dentro de um diretório remoto via staging. */
data class FtpRestoreItem(
    val relativePath: String,
    val sizeBytes: Long,
    val modifiedEpochSec: Long? = null,
    val openInputStream: () -> InputStream,
) {
    companion object {
        fun fromFile(
            file: File,
            relativePath: String = file.name,
            modifiedEpochSec: Long? = if (file.isFile) file.lastModified() / 1000L else null,
        ): FtpRestoreItem = FtpRestoreItem(
            relativePath = relativePath,
            sizeBytes = if (file.isFile) file.length() else -1L,
            modifiedEpochSec = modifiedEpochSec,
            openInputStream = {
                if (!file.isFile) {
                    throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, detail = relativePath)
                }
                file.inputStream()
            },
        )
    }
}

/** Resultado da restauração transacional de diretório via staging + swap `RNFR`/`RNTO`. */
data class FtpRestoreResult(
    val remoteTargetDir: String,
    val stagingDir: String,
    val backupDir: String?,
    val restoredFiles: List<String>,
    val totalBytesSent: Long,
    val hadExistingTarget: Boolean,
    val mfmtAppliedCount: Int,
    val backupCleanedUp: Boolean,
    val phaseReached: FtpRestorePhase,
)

/**
 * Cliente FTP puro em Kotlin (RFC 959 / RFC 2428 / RFC 3659) restrito à rede local (LAN), com
 * modo binário (`TYPE I`), `EPSV` com fallback para `PASV` anti-bounce (conectando o socket de
 * dados imediatamente antes do comando de transferência), allowlist estrita de caminhos,
 * limite de 1 sessão ativa por Console e restauração transacional em staging com rollback.
 */
class ConsoleFtpClient(
    private val hostResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
) {
    suspend fun uploadFiles(
        config: FtpTargetConfig,
        files: List<FtpUploadItem>,
        onProgress: ((FtpProgress) -> Unit)? = null,
    ): FtpUploadResult = withContext(Dispatchers.IO) {
        val validatedConfig = validateTargetConfig(config)
        val defaultRemoteDir = normalizeAndValidateRemoteDir(config.remoteDir)
        enforceRemotePathAllowlist(defaultRemoteDir, FtpAccessMode.WRITE_UPLOAD)

        val validatedItems = files.map { item ->
            val cleanName = validateRemoteFileName(item.remoteFileName)
            val targetDir = item.remoteDir?.let(::normalizeAndValidateRemoteDir) ?: defaultRemoteDir
            enforceRemotePathAllowlist(targetDir, FtpAccessMode.WRITE_UPLOAD)
            ValidatedUploadItem(
                remoteFileName = cleanName,
                remoteDir = targetDir,
                sizeBytes = item.sizeBytes.coerceAtLeast(0L),
                openInputStream = item.openInputStream,
            )
        }

        val serverAddress = resolveAndVerifyLocalAddress(validatedConfig.cleanHost)
        if (validatedItems.isEmpty()) {
            return@withContext FtpUploadResult(
                uploadedFiles = emptyList(),
                totalBytesSent = 0L,
                remoteDir = defaultRemoteDir,
            )
        }

        withHostSession(validatedConfig, serverAddress) { session ->
            val totalBytes = validatedItems.sumOf { it.sizeBytes }
            val totalFiles = validatedItems.size
            val uploaded = ArrayList<String>(totalFiles)
            var overallBytesSent = 0L

            for ((index, item) in validatedItems.withIndex()) {
                currentCoroutineContext().ensureActive()
                session.ensureAndChangeDirectory(item.remoteDir)

                suspend fun requireAbsent(name: String) {
                    val reply = session.sendCommand("SIZE $name")
                    if (session.probeFile(item.remoteDir, name, reply) != RemoteTargetExistence.NOT_FOUND) {
                        throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, reply.code, name)
                    }
                }

                if (!config.overwriteExisting) {
                    requireAbsent(item.remoteFileName)
                } else if (session.probeFile(item.remoteDir, item.remoteFileName) == RemoteTargetExistence.UNKNOWN) {
                    throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR)
                }
                val temporary = ".cdk_tmp_${UUID.randomUUID()}"
                requireAbsent(temporary)

                try {
                    val fileBytesSent = session.storeStream(
                        remoteFileName = temporary,
                        expectedSizeBytes = item.sizeBytes,
                        pendingDeleteOnAbort = temporary,
                        openInputStream = item.openInputStream,
                        displayFileName = item.remoteFileName,
                        onBytesProgress = { sentInFile ->
                            onProgress?.invoke(
                                FtpProgress(
                                    bytesSent = overallBytesSent + sentInFile,
                                    totalBytes = totalBytes,
                                    fileName = item.remoteFileName,
                                    fileIndex = index,
                                    totalFiles = totalFiles,
                                    fileBytesSent = sentInFile,
                                    fileTotalBytes = item.sizeBytes,
                                ),
                            )
                        },
                    )
                    overallBytesSent += fileBytesSent

                    if (!config.overwriteExisting) requireAbsent(item.remoteFileName)
                    val from = session.sendCommand("RNFR $temporary")
                    if (from.code != 350) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, from.code)
                    var to = session.sendCommand("RNTO ${item.remoteFileName}")
                    if (to.code !in 200..299 && config.overwriteExisting) {
                        if (session.probeFile(item.remoteDir, item.remoteFileName) == RemoteTargetExistence.EXISTS) {
                            val backup = ".cdk_bak_${UUID.randomUUID()}"
                            requireAbsent(backup)
                            var backupMayExist = false
                            var backupCreated = false
                            var promoted = false
                            try {
                                val bakFrom = session.sendCommand("RNFR ${item.remoteFileName}")
                                if (bakFrom.code != 350) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, bakFrom.code)
                                backupMayExist = true
                                val bakTo = session.sendCommand("RNTO $backup")
                                if (bakTo.code !in 200..299) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, bakTo.code)
                                backupCreated = true
                                val retryFrom = session.sendCommand("RNFR $temporary")
                                if (retryFrom.code != 350) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, retryFrom.code)
                                to = session.sendCommand("RNTO ${item.remoteFileName}")
                                if (to.code !in 200..299) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, to.code)
                                promoted = true
                                session.clearPendingTemporary()
                            } catch (primary: Throwable) {
                                if (!promoted && (backupCreated || backupMayExist)) {
                                    val original = try {
                                        currentCoroutineContext().ensureActive()
                                        primary
                                    } catch (cancelled: CancellationException) {
                                        cancelled
                                    }
                                    withContext(NonCancellable) {
                                        session.closeQuietly()
                                        val recovery = FtpSession(validatedConfig, serverAddress)
                                        try {
                                            recovery.connectAndLogin()
                                            recovery.restoreFileBackup(item.remoteDir, item.remoteFileName, backup, backupCreated)
                                            runCatching { recovery.sendCommand("DELE $temporary") }
                                        } catch (failure: Throwable) {
                                            throw ConsoleFtpException(
                                                FtpErrorCode.STAGING_ROLLBACK_FAILED, detail = backup, cause = failure,
                                            ).also { it.addSuppressed(original) }
                                        } finally {
                                            recovery.closeQuietly()
                                        }
                                    }
                                    throw original
                                }
                                throw primary
                            } finally {
                                if (promoted) withContext(NonCancellable) {
                                    runCatching { session.sendCommand("DELE $backup") }
                                }
                            }
                        }
                    }
                    if (to.code !in 200..299) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, to.code)
                    session.clearPendingTemporary()
                } finally {
                    session.cleanupPendingTemporaryOnFailure(temporary)
                }
                uploaded += item.remoteFileName
            }

            FtpUploadResult(
                uploadedFiles = uploaded,
                totalBytesSent = overallBytesSent,
                remoteDir = defaultRemoteDir,
            )
        }
    }

    suspend fun probeRemoteDirectoryExistence(config: FtpTargetConfig, remoteDir: String): RemoteTargetExistence =
        probeRemote(config, remoteDir, null)

    suspend fun probeRemoteFileExistence(
        config: FtpTargetConfig, remoteDir: String, fileName: String,
    ): RemoteTargetExistence = probeRemote(config, remoteDir, validateRemoteFileName(fileName))

    private suspend fun probeRemote(
        config: FtpTargetConfig, remoteDir: String, name: String?,
    ): RemoteTargetExistence = withContext(Dispatchers.IO) {
        val dir = normalizeAndValidateRemoteDir(remoteDir)
        enforceRemotePathAllowlist(if (name == null) dir else "$dir/$name", FtpAccessMode.READ)
        val target = validateTargetConfig(config)
        try {
            withHostSession(target, resolveAndVerifyLocalAddress(target.cleanHost)) { session ->
                val directory = session.probeDirectory(dir)
                if (directory != RemoteTargetExistence.EXISTS || name == null) return@withHostSession directory
                session.probeFile(dir, name)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            RemoteTargetExistence.UNKNOWN
        }
    }

    /**
     * Lista um diretório remoto permitido usando `MLSD` (RFC 3659) com fallback seguro para `LIST`.
     */
    suspend fun listDirectory(
        config: FtpTargetConfig,
        remotePath: String,
        strict: Boolean = false,
        maxEntries: Int = MAX_DIRECTORY_ENTRIES,
    ): List<FtpRemoteEntry> = withContext(Dispatchers.IO) {
        if (maxEntries < 0) {
            throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "maxEntries < 0")
        }
        val validatedConfig = validateTargetConfig(config)
        val cleanDir = normalizeAndValidateRemoteDir(remotePath)
        enforceRemotePathAllowlist(cleanDir, FtpAccessMode.READ, allowXRegistryRead = false)
        val serverAddress = resolveAndVerifyLocalAddress(validatedConfig.cleanHost)

        withHostSession(validatedConfig, serverAddress) { session ->
            session.listDirectoryEntries(
                remoteDir = cleanDir,
                allowMissingAsEmpty = false,
                strict = strict,
                maxEntries = maxEntries,
            )
        }
    }

    /**
     * Baixa um arquivo remoto permitido via `RETR` com cancelamento imediato e limite opcional [maxBytes].
     */
    suspend fun downloadFile(
        config: FtpTargetConfig,
        remotePath: String,
        outputStream: OutputStream,
        maxBytes: Long? = null,
        onProgress: ((FtpProgress) -> Unit)? = null,
    ): Long = withContext(Dispatchers.IO) {
        if (maxBytes != null && maxBytes < 0L) {
            throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "maxBytes < 0")
        }
        val validatedConfig = validateTargetConfig(config)
        val cleanPath = normalizeAndValidateRemoteDir(remotePath)
        enforceRemotePathAllowlist(
            normalizedPath = cleanPath,
            mode = FtpAccessMode.READ,
            allowXRegistryRead = config.allowXRegistryRead,
        )
        val (parentDir, fileName) = splitParentAndName(cleanPath)
        val serverAddress = resolveAndVerifyLocalAddress(validatedConfig.cleanHost)

        withHostSession(validatedConfig, serverAddress) { session ->
            session.retrieveToStream(
                parentDir = parentDir,
                fileName = fileName,
                outputStream = outputStream,
                maxBytes = maxBytes,
                onProgress = onProgress,
            )
        }
    }

    /**
     * Baixa um arquivo remoto permitido integralmente em memória respeitando [maxBytes] e
     * zerando todos os buffers intermediários em `finally`.
     */
    suspend fun downloadBytes(
        config: FtpTargetConfig,
        remotePath: String,
        maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
    ): ByteArray = withContext(Dispatchers.IO) {
        if (maxBytes < 0L || maxBytes > MAX_IN_MEMORY_DOWNLOAD_BYTES) {
            throw ConsoleFtpException(FtpErrorCode.TOO_LARGE, detail = "maxBytes=$maxBytes")
        }
        val out = ZeroingFtpByteSink(minOf(maxBytes, 64L * 1024L).toInt().coerceAtLeast(256))
        var succeeded = false
        try {
            downloadFile(
                config = config,
                remotePath = remotePath,
                outputStream = out,
                maxBytes = maxBytes,
                onProgress = null,
            )
            val result = out.copyBytes()
            succeeded = true
            result
        } finally {
            out.wipe()
            if (!succeeded) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    /**
     * Leitura opt-in explícita de `/dev_flash2/etc/xRegistry.sys` (somente leitura, bloqueada por padrão),
     * zerando todos os buffers intermediários em `finally`.
     */
    suspend fun downloadXRegistrySys(
        config: FtpTargetConfig,
        maxBytes: Long = MAX_XREGISTRY_BYTES,
    ): ByteArray = withContext(Dispatchers.IO) {
        if (maxBytes < 0L || maxBytes > MAX_XREGISTRY_BYTES) {
            throw ConsoleFtpException(FtpErrorCode.TOO_LARGE, detail = "maxBytes=$maxBytes")
        }
        val out = ZeroingFtpByteSink(minOf(maxBytes, 64L * 1024L).toInt().coerceAtLeast(256))
        var succeeded = false
        try {
            downloadFile(
                config = config.copy(allowXRegistryRead = true),
                remotePath = XREGISTRY_REMOTE_PATH,
                outputStream = out,
                maxBytes = maxBytes,
                onProgress = null,
            )
            val result = out.copyBytes()
            succeeded = true
            result
        } finally {
            out.wipe()
            if (!succeeded) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    /**
     * Baixa `/dev_hdd0/home/<8 dígitos>/exdata/act.dat` em modo estritamente somente leitura,
     * limitando o tamanho a [DEFAULT_MAX_ACT_DAT_BYTES] (64 KiB) e mapeando FTP 550 para
     * [FtpErrorCode.SOURCE_UNAVAILABLE].
     */
    suspend fun downloadUserActDat(
        config: FtpTargetConfig,
        userId8: String,
        maxBytes: Long = DEFAULT_MAX_ACT_DAT_BYTES,
    ): ByteArray = withContext(Dispatchers.IO) {
        val cleanUserId = validateUserId8(userId8)
        if (maxBytes < 1L) {
            throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "maxBytes=$maxBytes")
        }
        if (maxBytes > DEFAULT_MAX_ACT_DAT_BYTES) {
            throw ConsoleFtpException(FtpErrorCode.TOO_LARGE, detail = "maxBytes=$maxBytes")
        }
        val validatedConfig = validateTargetConfig(config.copy(allowXRegistryRead = false))
        val cleanPath = normalizeAndValidateRemoteDir("$HOME_ROOT_DIR/$cleanUserId/exdata/$ACT_DAT_FILE_NAME")
        enforceRemotePathAllowlist(
            normalizedPath = cleanPath,
            mode = FtpAccessMode.READ_ACT_DAT,
            allowXRegistryRead = false,
        )
        val (parentDir, fileName) = splitParentAndName(cleanPath)
        val serverAddress = resolveAndVerifyLocalAddress(validatedConfig.cleanHost)

        val out = ZeroingFtpByteSink(minOf(maxBytes, 8_192L).toInt().coerceAtLeast(256))
        var succeeded = false
        try {
            withHostSession(validatedConfig, serverAddress) { session ->
                session.retrieveRequiredSmallFile(
                    parentDir = parentDir,
                    fileName = fileName,
                    outputStream = out,
                    maxBytes = maxBytes,
                    accessMode = FtpAccessMode.READ_ACT_DAT,
                )
            }
            val result = out.copyBytes()
            succeeded = true
            result
        } finally {
            out.wipe()
            if (!succeeded) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    /**
     * Descobre os usuários locais do Console em `/dev_hdd0/home/<8 dígitos>` e lê `localusername`.
     */
    suspend fun listConsoleUsers(
        config: FtpTargetConfig,
    ): List<ConsoleRemoteUser> = withContext(Dispatchers.IO) {
        val validatedConfig = validateTargetConfig(config)
        val serverAddress = resolveAndVerifyLocalAddress(validatedConfig.cleanHost)

        withHostSession(validatedConfig, serverAddress) { session ->
            val entries = session.listDirectoryEntries(HOME_ROOT_DIR, allowMissingAsEmpty = true)
            val userDirs = entries
                .filter { it.isDirectory && USER_ID8_REGEX.matches(it.name) }
                .sortedBy { it.name }

            val users = ArrayList<ConsoleRemoteUser>(userDirs.size)
            for (dir in userDirs) {
                currentCoroutineContext().ensureActive()
                val userId = dir.name
                val homePath = "$HOME_ROOT_DIR/$userId"
                val usernameBuf = ZeroingFtpByteSink(64)
                val parsedName = try {
                    val found = session.tryRetrieveOptionalSmallFile(
                        parentDir = homePath,
                        fileName = LOCAL_USERNAME_FILE,
                        outputStream = usernameBuf,
                        maxBytes = MAX_LOCAL_USERNAME_BYTES,
                    )
                    if (found) {
                        val rawBytes = usernameBuf.copyBytes()
                        try {
                            rawBytes.toString(Charsets.UTF_8)
                                .trim { it <= ' ' || it == '\u0000' }
                                .ifEmpty { userId }
                        } finally {
                            rawBytes.fill(0)
                        }
                    } else {
                        userId
                    }
                } finally {
                    usernameBuf.wipe()
                }
                users += ConsoleRemoteUser(
                    userId8 = userId,
                    localUsername = parsedName,
                    homePath = homePath,
                )
            }
            users
        }
    }

    /**
     * Lista todas as pastas de dados salvos de um usuário (`savedata`, portátil, minis e clássico 2).
     */
    suspend fun listRemoteSaves(
        config: FtpTargetConfig,
        userId8: String,
    ): List<RemoteSaveEntry> = withContext(Dispatchers.IO) {
        val cleanUserId = validateUserId8(userId8)
        val validatedConfig = validateTargetConfig(config)
        val serverAddress = resolveAndVerifyLocalAddress(validatedConfig.cleanHost)

        withHostSession(validatedConfig, serverAddress) { session ->
            val results = ArrayList<RemoteSaveEntry>()
            for (category in RemoteSaveCategory.entries) {
                currentCoroutineContext().ensureActive()
                val categoryDir = "$HOME_ROOT_DIR/$cleanUserId/${category.folderName}"
                val entries = session.listDirectoryEntries(categoryDir, allowMissingAsEmpty = true)
                for (entry in entries) {
                    if (!entry.isDirectory) continue
                    results += RemoteSaveEntry(
                        userId8 = cleanUserId,
                        category = category,
                        folderName = entry.name,
                        remotePath = entry.remotePath,
                        modifiedEpochSec = entry.modifiedEpochSec,
                    )
                }
            }
            results.sortedWith(compareBy<RemoteSaveEntry> { it.category.ordinal }.thenBy { it.folderName })
        }
    }

    /**
     * Lista cartões de memória virtuais presentes em `/dev_hdd0/savedata/vmc`.
     */
    suspend fun listRemoteVmcs(
        config: FtpTargetConfig,
    ): List<FtpRemoteEntry> = withContext(Dispatchers.IO) {
        val validatedConfig = validateTargetConfig(config)
        val serverAddress = resolveAndVerifyLocalAddress(validatedConfig.cleanHost)

        withHostSession(validatedConfig, serverAddress) { session ->
            session.listDirectoryEntries(VMC_ROOT_DIR, allowMissingAsEmpty = true)
                .sortedBy { it.name }
        }
    }

    /**
     * Restaura um diretório completo no Console via staging em `/dev_hdd0/tmp/cdk_stg_<stagingId>/`:
     * 1. Envia todos os arquivos para o staging (fora de `/dev_hdd0/home`, evitando mutações
     *    silenciosas de `PARAM.SFO` quando `unlock_savedata` estiver ativo no servidor FTP).
     * 2. Verifica `SIZE` de 100% dos arquivos no staging e aplica `MFMT` opcionalmente.
     * 3. Faz swap atômico `RNFR remoteTargetDir → RNTO /dev_hdd0/tmp/cdk_bak_<stagingId>` +
     *    `RNFR staging → RNTO remoteTargetDir`, executando rollback imediato caso o 2º `RNTO` falhe.
     * 4. Remove com `DELE` seguido de `RMD` apenas arquivos/pastas dentro do staging ou backup
     *    comprovadamente criados nesta chamada.
     */
    suspend fun restoreDirectoryStaged(
        config: FtpTargetConfig,
        remoteTargetDir: String,
        files: List<FtpRestoreItem>,
        stagingId: String = generateStagingId(),
        onProgress: ((FtpProgress) -> Unit)? = null,
        onPhaseChanged: ((FtpRestorePhase) -> Unit)? = null,
        onBeforeSwap: (suspend (stagingDir: String, backupDir: String) -> Unit)? = null,
    ): FtpRestoreResult = withContext(Dispatchers.IO) {
        val validatedConfig = validateTargetConfig(config)
        val cleanTargetDir = normalizeAndValidateRemoteDir(remoteTargetDir)
        enforceRemotePathAllowlist(cleanTargetDir, FtpAccessMode.RESTORE_TARGET_DIR)
        val cleanStagingId = validateStagingId(stagingId)

        if (files.isEmpty()) {
            throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "Empty restore file list")
        }

        val seenRelPaths = HashSet<String>(files.size)
        val validatedFiles = files.map { item ->
            val cleanRel = normalizeAndValidateRelativePath(item.relativePath)
            if (!seenRelPaths.add(cleanRel)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "Duplicate path: $cleanRel")
            }
            if (item.sizeBytes < 0L) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "Invalid size for $cleanRel")
            }
            ValidatedRestoreItem(
                relativePath = cleanRel,
                sizeBytes = item.sizeBytes,
                modifiedEpochSec = item.modifiedEpochSec,
                openInputStream = item.openInputStream,
            )
        }

        val stagingDir = "$STAGING_DIR_PREFIX$cleanStagingId"
        val backupDir = "$BACKUP_DIR_PREFIX$cleanStagingId"
        enforceRemotePathAllowlist(stagingDir, FtpAccessMode.WRITE_UPLOAD)
        enforceRemotePathAllowlist(backupDir, FtpAccessMode.WRITE_UPLOAD)

        val serverAddress = resolveAndVerifyLocalAddress(validatedConfig.cleanHost)
        var phase = FtpRestorePhase.VALIDATED
        fun advancePhase(next: FtpRestorePhase) {
            phase = next
            onPhaseChanged?.invoke(next)
        }
        advancePhase(FtpRestorePhase.VALIDATED)

        withHostSession(validatedConfig, serverAddress) { session ->
            var stagingCreatedByCall = false
            var stagingPromotedToTarget = false
            var backupCreatedByCall = false
            var backupMayExist = false
            val createdStagingDirs = LinkedHashSet<String>()
            val uploadedStagingFiles = LinkedHashSet<String>()

            suspend fun cleanupOwnedStagingIfPresent() {
                if (!stagingCreatedByCall || stagingPromotedToTarget) return
                if (session.isClosed) {
                    if (runCatching { session.connectAndLogin() }.isFailure) return
                }
                for (filePath in uploadedStagingFiles.reversed()) {
                    val (dir, name) = splitParentAndName(filePath)
                    runCatching {
                        if (session.changeDirectory(dir)) {
                            session.sendCommand("DELE $name")
                        }
                    }
                }
                val dirsDeepestFirst = createdStagingDirs.sortedByDescending { it.count { ch -> ch == '/' } }
                for (dir in dirsDeepestFirst) {
                    if (!dir.startsWith(stagingDir)) continue
                    runCatching {
                        session.changeDirectory(TMP_ROOT_DIR)
                        session.sendCommand("RMD $dir")
                    }
                }
            }

            try {
                // Garante `/dev_hdd0/tmp` e o diretório pai do destino antes de iniciar o staging.
                session.ensureAndChangeDirectory(TMP_ROOT_DIR)
                val (targetParentDir, _) = splitParentAndName(cleanTargetDir)
                session.ensureAndChangeDirectory(targetParentDir)

                // Recusa colisão caso staging ou backup já existam (nunca toca em pastas pré-existentes).
                if (session.probeDirectory(stagingDir) != RemoteTargetExistence.NOT_FOUND) {
                    throw ConsoleFtpException(
                        FtpErrorCode.DIRECTORY_ERROR,
                        detail = "Staging directory already exists: $stagingDir",
                        phaseReached = phase,
                    )
                }
                if (session.probeDirectory(backupDir) != RemoteTargetExistence.NOT_FOUND) {
                    throw ConsoleFtpException(
                        FtpErrorCode.DIRECTORY_ERROR,
                        detail = "Backup directory already exists: $backupDir",
                        phaseReached = phase,
                    )
                }

                val mkdStaging = session.sendCommand("MKD $stagingDir")
                if (mkdStaging.code != 257 && mkdStaging.code != 250) {
                    throw ConsoleFtpException(
                        FtpErrorCode.DIRECTORY_ERROR,
                        replyCode = mkdStaging.code,
                        detail = stagingDir,
                        phaseReached = phase,
                    )
                }
                stagingCreatedByCall = true
                createdStagingDirs += stagingDir
                advancePhase(FtpRestorePhase.STAGING_CREATED)

                val totalBytes = validatedFiles.sumOf { it.sizeBytes }
                val totalFiles = validatedFiles.size
                var overallBytesSent = 0L

                for ((index, item) in validatedFiles.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val fullStagingFile = "$stagingDir/${item.relativePath}"
                    val (fileStagingDir, fileName) = splitParentAndName(fullStagingFile)
                    if (fileStagingDir != stagingDir) {
                        val relSubdirs = item.relativePath.split('/').dropLast(1)
                        var currentSub = stagingDir
                        for (seg in relSubdirs) {
                            currentSub = "$currentSub/$seg"
                            if (currentSub !in createdStagingDirs) {
                                val mkdSub = session.sendCommand("MKD $currentSub")
                                if (mkdSub.code != 257 && mkdSub.code != 250 && mkdSub.code != 550 && mkdSub.code != 521) {
                                    throw ConsoleFtpException(
                                        FtpErrorCode.DIRECTORY_ERROR,
                                        replyCode = mkdSub.code,
                                        detail = currentSub,
                                        phaseReached = phase,
                                    )
                                }
                                createdStagingDirs += currentSub
                            }
                        }
                    }

                    if (!session.changeDirectory(fileStagingDir)) {
                        throw ConsoleFtpException(
                            FtpErrorCode.DIRECTORY_ERROR,
                            detail = fileStagingDir,
                            phaseReached = phase,
                        )
                    }

                    uploadedStagingFiles += fullStagingFile
                    val sent = session.storeStream(
                        remoteFileName = fileName,
                        expectedSizeBytes = item.sizeBytes,
                        pendingDeleteOnAbort = null,
                        openInputStream = item.openInputStream,
                        displayFileName = item.relativePath,
                        onBytesProgress = { sentInFile ->
                            onProgress?.invoke(
                                FtpProgress(
                                    bytesSent = overallBytesSent + sentInFile,
                                    totalBytes = totalBytes,
                                    fileName = item.relativePath,
                                    fileIndex = index,
                                    totalFiles = totalFiles,
                                    fileBytesSent = sentInFile,
                                    fileTotalBytes = item.sizeBytes,
                                ),
                            )
                        },
                    )
                    overallBytesSent += sent
                }
                advancePhase(FtpRestorePhase.STAGING_UPLOADED)

                // Verifica SIZE de 100% dos arquivos enviados e aplica MFMT opcional.
                var mfmtSupported = true
                var mfmtAppliedCount = 0
                for (item in validatedFiles) {
                    currentCoroutineContext().ensureActive()
                    val fullStagingFile = "$stagingDir/${item.relativePath}"
                    val (fileStagingDir, fileName) = splitParentAndName(fullStagingFile)
                    if (!session.changeDirectory(fileStagingDir)) {
                        throw ConsoleFtpException(
                            FtpErrorCode.DIRECTORY_ERROR,
                            detail = fileStagingDir,
                            phaseReached = phase,
                        )
                    }
                    val sizeReply = session.sendCommand("SIZE $fileName")
                    val remoteSize = if (sizeReply.code == 213) {
                        parseSizeReplyBytes(sizeReply.message)
                    } else {
                        null
                    }
                    if (remoteSize == null || remoteSize != item.sizeBytes) {
                        throw ConsoleFtpException(
                            FtpErrorCode.SIZE_MISMATCH,
                            replyCode = sizeReply.code,
                            detail = "${item.relativePath}: expected=${item.sizeBytes}, actual=$remoteSize",
                            phaseReached = phase,
                        )
                    }

                    val mtime = item.modifiedEpochSec
                    if (mtime != null && mtime > 0L && mfmtSupported) {
                        val stamp = formatMfmtTimestampUtc(mtime)
                        val mfmtReply = session.sendCommand("MFMT $stamp $fileName")
                        if (mfmtReply.code in 200..299) {
                            mfmtAppliedCount++
                        } else if (mfmtReply.code in setOf(500, 501, 502, 504)) {
                            mfmtSupported = false
                        }
                    }
                }
                advancePhase(FtpRestorePhase.STAGING_VERIFIED)

                // Verifica se o diretório alvo já existe e posiciona o CWD fora das pastas em swap.
                val hadExistingTarget = when (session.probeDirectory(cleanTargetDir)) {
                    RemoteTargetExistence.EXISTS -> true
                    RemoteTargetExistence.NOT_FOUND -> false
                    RemoteTargetExistence.UNKNOWN -> throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR)
                }
                if (!session.changeDirectory(TMP_ROOT_DIR)) throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR)
                onBeforeSwap?.invoke(stagingDir, backupDir)

                if (hadExistingTarget) {
                    val bakFrom = session.sendCommand("RNFR $cleanTargetDir")
                    if (bakFrom.code != 350) {
                        throw ConsoleFtpException(
                            FtpErrorCode.TRANSFER_FAILED,
                            replyCode = bakFrom.code,
                            detail = "RNFR target failed",
                            phaseReached = phase,
                        )
                    }
                    backupMayExist = true
                    val bakTo = session.sendCommand("RNTO $backupDir")
                    if (bakTo.code !in 200..299) {
                        throw ConsoleFtpException(
                            FtpErrorCode.TRANSFER_FAILED,
                            replyCode = bakTo.code,
                            detail = "RNTO backup failed",
                            phaseReached = phase,
                        )
                    }
                    backupCreatedByCall = true
                    advancePhase(FtpRestorePhase.TARGET_MOVED_TO_BACKUP)
                }

                val promoteFrom = session.sendCommand("RNFR $stagingDir")
                if (promoteFrom.code != 350) {
                    throw ConsoleFtpException(
                        FtpErrorCode.TRANSFER_FAILED,
                        replyCode = promoteFrom.code,
                        detail = "RNFR staging failed",
                        phaseReached = phase,
                    )
                }
                val promoteTo = session.sendCommand("RNTO $cleanTargetDir")
                if (promoteTo.code !in 200..299) {
                    throw ConsoleFtpException(
                        FtpErrorCode.TRANSFER_FAILED,
                        replyCode = promoteTo.code,
                        detail = "RNTO target failed",
                        phaseReached = phase,
                    )
                }
                stagingPromotedToTarget = true
                advancePhase(FtpRestorePhase.STAGING_PROMOTED)

                // Limpa com DELE + RMD apenas o backup comprovadamente criado nesta chamada.
                var backupCleaned = !backupCreatedByCall
                if (backupCreatedByCall) {
                    backupCleaned = runCatching {
                        session.deleteOwnedTempTreeRecursive(backupDir, requiredPrefix = BACKUP_DIR_PREFIX)
                    }.getOrDefault(false)
                    if (backupCleaned) {
                        advancePhase(FtpRestorePhase.CLEANED_UP)
                    }
                }

                advancePhase(FtpRestorePhase.COMPLETED)
                FtpRestoreResult(
                    remoteTargetDir = cleanTargetDir,
                    stagingDir = stagingDir,
                    backupDir = if (hadExistingTarget) backupDir else null,
                    restoredFiles = validatedFiles.map { it.relativePath },
                    totalBytesSent = overallBytesSent,
                    hadExistingTarget = hadExistingTarget,
                    mfmtAppliedCount = mfmtAppliedCount,
                    backupCleanedUp = backupCleaned,
                    phaseReached = phase,
                )
            } catch (e: Throwable) {
                if ((backupCreatedByCall || backupMayExist) && !stagingPromotedToTarget) {
                    withContext(NonCancellable) reconcile@{
                        // Uma resposta atrasada pode contaminar a sessão mesmo com o socket aberto.
                        session.closeQuietly()
                        val recovery = FtpSession(validatedConfig, serverAddress)
                        try {
                            recovery.connectAndLogin()
                            val target = recovery.probeDirectory(cleanTargetDir)
                            val backup = recovery.probeDirectory(backupDir)
                            if (!backupCreatedByCall && target == RemoteTargetExistence.EXISTS &&
                                backup == RemoteTargetExistence.NOT_FOUND
                            ) return@reconcile
                            if (target != RemoteTargetExistence.NOT_FOUND ||
                                backup != RemoteTargetExistence.EXISTS ||
                                !recovery.changeDirectory(TMP_ROOT_DIR) ||
                                recovery.sendCommand("RNFR $backupDir").code != 350 ||
                                recovery.sendCommand("RNTO $cleanTargetDir").code !in 200..299 ||
                                recovery.probeDirectory(cleanTargetDir) != RemoteTargetExistence.EXISTS
                            ) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED)
                        } catch (failure: Throwable) {
                            runCatching { advancePhase(FtpRestorePhase.ROLLBACK_FAILED) }
                            throw ConsoleFtpException(
                                FtpErrorCode.STAGING_ROLLBACK_FAILED, detail = backupDir,
                                cause = failure, phaseReached = phase,
                            ).also { it.addSuppressed(e) }
                        } finally {
                            recovery.closeQuietly()
                        }
                        advancePhase(FtpRestorePhase.ROLLED_BACK)
                    }
                }
                if (e is CancellationException) throw e
                currentCoroutineContext().ensureActive()
                if (e is IOException) cleanupOwnedStagingIfPresent()
                throw when (e) {
                    is ConsoleFtpException -> ConsoleFtpException(e.code, e.replyCode, e.detail, e, phase)
                    is SocketTimeoutException -> ConsoleFtpException(FtpErrorCode.TIMEOUT, cause = e, phaseReached = phase)
                    is IOException -> ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, cause = e, phaseReached = phase)
                    else -> e
                }
            }
        }
    }

    private suspend fun <T> withHostSession(
        validatedConfig: ValidatedTargetConfig,
        serverAddress: InetAddress,
        block: suspend (FtpSession) -> T,
    ): T {
        val mutex = mutexForAddress(serverAddress)
        return mutex.withLock {
            coroutineScope {
                val session = FtpSession(
                    config = validatedConfig,
                    serverAddress = serverAddress,
                )
                val cancelWatcher = launch(
                    context = Dispatchers.Unconfined,
                    start = CoroutineStart.UNDISPATCHED,
                ) {
                    try {
                        awaitCancellation()
                    } finally {
                        session.closeQuietly()
                    }
                }
                try {
                    currentCoroutineContext().ensureActive()
                    session.connectAndLogin()
                    val result = block(session)
                    if (!session.isClosed) {
                        runCatching { session.sendCommand("QUIT") }
                    }
                    result
                } catch (e: CancellationException) {
                    session.closeQuietly()
                    throw e
                } catch (e: ConsoleFtpException) {
                    if (e.code != FtpErrorCode.STAGING_ROLLBACK_FAILED) currentCoroutineContext().ensureActive()
                    throw e
                } catch (e: SocketTimeoutException) {
                    currentCoroutineContext().ensureActive()
                    throw ConsoleFtpException(FtpErrorCode.TIMEOUT, cause = e)
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, cause = e)
                } finally {
                    cancelWatcher.cancel()
                    session.closeQuietly()
                }
            }
        }
    }

    private fun validateTargetConfig(config: FtpTargetConfig): ValidatedTargetConfig {
        val cleanHost = validateHost(config.host)
        if (config.port !in 1..65535 || config.connectTimeoutMs <= 0 || config.readTimeoutMs <= 0) {
            throw ConsoleFtpException(FtpErrorCode.INVALID_TARGET)
        }
        val cleanUser = validateCredential(config.username, allowBlank = false)
        val cleanPass = validateCredential(config.password, allowBlank = true)
        return ValidatedTargetConfig(
            cleanHost = cleanHost,
            port = config.port,
            cleanUser = cleanUser,
            cleanPass = cleanPass,
            connectTimeoutMs = config.connectTimeoutMs,
            readTimeoutMs = config.readTimeoutMs,
        )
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

    /**
     * Sessão FTP reutilizável dentro de uma operação atômica sob mutex do Console.
     * Sempre conecta o socket de dados imediatamente após `EPSV`/`PASV` (compatível com o
     * `accept()` bloqueante do webMAN MOD em `ftp.h:858`) e fecha a sessão inteira em caso
     * de falha ou cancelamento no meio de uma transferência para jamais reusar canal dessincronizado.
     */
    private inner class FtpSession(
        private val config: ValidatedTargetConfig,
        private val serverAddress: InetAddress,
    ) {
        private val controlSocketRef = AtomicReference<Socket?>(null)
        private val dataSocketRef = AtomicReference<Socket?>(null)
        private val pendingTemporaryRef = AtomicReference<String?>(null)

        private var reader: BufferedReader? = null
        private var writer: BufferedWriter? = null
        private var currentDir: String? = null
        private var epsvSupported: Boolean = true
        private var mlsdSupported: Boolean = true

        val isClosed: Boolean
            get() = controlSocketRef.get()?.isClosed != false

        suspend fun connectAndLogin() {
            closeQuietly()
            currentCoroutineContext().ensureActive()
            val controlSocket = Socket()
            controlSocketRef.set(controlSocket)
            currentCoroutineContext().ensureActive()
            controlSocket.soTimeout = config.readTimeoutMs
            try {
                controlSocket.connect(InetSocketAddress(serverAddress, config.port), config.connectTimeoutMs)
            } catch (e: SocketTimeoutException) {
                closeQuietly()
                currentCoroutineContext().ensureActive()
                throw ConsoleFtpException(FtpErrorCode.TIMEOUT, cause = e)
            } catch (e: IOException) {
                closeQuietly()
                currentCoroutineContext().ensureActive()
                throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, cause = e)
            }

            val r = BufferedReader(InputStreamReader(controlSocket.getInputStream(), Charsets.UTF_8))
            val w = BufferedWriter(OutputStreamWriter(controlSocket.getOutputStream(), Charsets.UTF_8))
            reader = r
            writer = w
            currentDir = null

            val greeting = readReply(r)
            if (greeting.code != 220) {
                closeQuietly()
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, replyCode = greeting.code)
            }

            authenticate(w, r, config.cleanUser, config.cleanPass)

            val typeReply = sendCommand("TYPE I")
            if (typeReply.code !in 200..299) {
                closeQuietly()
                throw ConsoleFtpException(FtpErrorCode.PROTOCOL_ERROR, replyCode = typeReply.code)
            }
        }

        fun clearPendingTemporary() {
            pendingTemporaryRef.set(null)
        }

        suspend fun cleanupPendingTemporaryOnFailure(temporary: String) {
            val socket = controlSocketRef.get()
            val w = writer
            val r = reader
            if (pendingTemporaryRef.getAndSet(null) != null && socket != null && !socket.isClosed && w != null && r != null) {
                runCatching {
                    w.write("DELE $temporary\r\n")
                    w.flush()
                    readReply(r)
                }
            }
        }

        fun closeQuietly() {
            runCatching { dataSocketRef.getAndSet(null)?.close() }
            val socket = controlSocketRef.getAndSet(null)
            reader = null
            writer = null
            currentDir = null
            if (socket != null) {
                pendingTemporaryRef.getAndSet(null)?.let { tempName ->
                    runCatching {
                        socket.getOutputStream().write("DELE $tempName\r\n".toByteArray())
                    }
                }
                runCatching { socket.close() }
            }
        }

        private fun isExplicitNonAbsence550(message: String): Boolean =
            listOf("denied", "permission", "forbidden", "locked", "busy", "read-only", "readonly",
                "not ready", "i/o error", "io error", "quota").any { message.contains(it, ignoreCase = true) }

        private suspend fun corroborateMissing(dir: String, name: String, reply: FtpReply): RemoteTargetExistence {
            if (reply.code != 550 || isExplicitNonAbsence550(reply.message)) return RemoteTargetExistence.UNKNOWN
            if (isExdataSubtree(dir) || (dir.startsWith("$HOME_ROOT_DIR/") && name.equals("exdata", ignoreCase = true))) {
                return RemoteTargetExistence.UNKNOWN
            }
            val previous = currentDir
            return try {
                val entries = try {
                    listDirectoryEntriesStrict(dir)
                } finally {
                    if (previous != null && !isClosed && !changeDirectory(previous)) {
                        throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR)
                    }
                }
                if (entries.none { it.name == name }) RemoteTargetExistence.NOT_FOUND else RemoteTargetExistence.UNKNOWN
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (e is ConsoleFtpException && e.code == FtpErrorCode.PASV_HOST_MISMATCH) throw e
                RemoteTargetExistence.UNKNOWN
            }
        }

        suspend fun probeFile(dir: String, name: String, size: FtpReply? = null): RemoteTargetExistence {
            val reply = size ?: sendCommand("SIZE $name")
            return if (reply.code == 213 && parseSizeReplyBytes(reply.message) != null) {
                RemoteTargetExistence.EXISTS
            } else corroborateMissing(dir, name, reply)
        }

        suspend fun restoreFileBackup(dir: String, name: String, backup: String, confirmed: Boolean) {
            if (!changeDirectory(dir)) throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR)
            val target = probeFile(dir, name)
            val saved = probeFile(dir, backup)
            if (!confirmed && target == RemoteTargetExistence.EXISTS && saved == RemoteTargetExistence.NOT_FOUND) return
            if (target != RemoteTargetExistence.NOT_FOUND || saved != RemoteTargetExistence.EXISTS ||
                sendCommand("RNFR $backup").code != 350 || sendCommand("RNTO $name").code !in 200..299 ||
                probeFile(dir, name) != RemoteTargetExistence.EXISTS
            ) throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED)
        }

        private suspend fun corroborateDirectory(dir: String, reply: FtpReply): RemoteTargetExistence {
            if (dir == "/") return RemoteTargetExistence.UNKNOWN
            val (parent, name) = splitParentAndName(dir)
            return corroborateMissing(parent, name, reply)
        }

        suspend fun probeDirectory(dir: String): RemoteTargetExistence {
            val reply = sendCommand("CWD $dir")
            return when (reply.code) {
                250 -> {
                    currentDir = dir
                    RemoteTargetExistence.EXISTS
                }
                550 -> corroborateDirectory(dir, reply)
                else -> RemoteTargetExistence.UNKNOWN
            }
        }

        suspend fun changeDirectory(remoteDir: String): Boolean {
            if (currentDir == remoteDir) return true
            val reply = sendCommand("CWD $remoteDir")
            return if (reply.code == 250) {
                currentDir = remoteDir
                true
            } else {
                false
            }
        }

        suspend fun ensureAndChangeDirectory(remoteDir: String) {
            if (changeDirectory(remoteDir)) return

            val segments = remoteDir.split('/').filter { it.isNotEmpty() }
            var prefix = ""
            for ((index, segment) in segments.withIndex()) {
                currentCoroutineContext().ensureActive()
                prefix = "$prefix/$segment"
                val isLast = index == segments.lastIndex
                if (!isLast && changeDirectory(prefix)) {
                    continue
                }
                val mkdReply = sendCommand("MKD $prefix")
                if (mkdReply.code != 257 && mkdReply.code != 250 && mkdReply.code != 550 && mkdReply.code != 521) {
                    throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR, replyCode = mkdReply.code)
                }
                if (!changeDirectory(prefix)) {
                    val cwdReply = sendCommand("CWD $prefix")
                    if (cwdReply.code != 250) {
                        throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR, replyCode = cwdReply.code)
                    }
                    currentDir = prefix
                }
            }
        }

        suspend fun listDirectoryEntries(
            remoteDir: String,
            allowMissingAsEmpty: Boolean,
            strict: Boolean = false,
            maxEntries: Int = MAX_DIRECTORY_ENTRIES,
        ): List<FtpRemoteEntry> {
            if (maxEntries < 0) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "maxEntries < 0")
            }
            return fetchAndParseDirectoryEntries(
                remoteDir = remoteDir,
                allowMissingAsEmpty = allowMissingAsEmpty,
                strict = strict,
                maxEntries = maxEntries,
            )
        }

        private suspend fun listDirectoryEntriesStrict(remoteDir: String): List<FtpRemoteEntry> =
            listDirectoryEntries(
                remoteDir = remoteDir,
                allowMissingAsEmpty = false,
                strict = true,
                maxEntries = MAX_DIRECTORY_ENTRIES,
            )

        private suspend fun fetchAndParseDirectoryEntries(
            remoteDir: String,
            allowMissingAsEmpty: Boolean,
            strict: Boolean,
            maxEntries: Int,
        ): List<FtpRemoteEntry> {
            if (maxEntries < 0) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "maxEntries < 0")
            }
            val effectiveMaxEntries = maxEntries.coerceIn(0, MAX_DIRECTORY_ENTRIES)
            if (isExdataSubtree(remoteDir)) {
                throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = remoteDir)
            }
            val cwdReply = sendCommand("CWD $remoteDir")
            if (cwdReply.code != 250) {
                if (allowMissingAsEmpty && cwdReply.code == 550 &&
                    corroborateDirectory(remoteDir, cwdReply) == RemoteTargetExistence.NOT_FOUND
                ) return emptyList()
                throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR, replyCode = cwdReply.code, detail = remoteDir)
            }
            currentDir = remoteDir

            if (mlsdSupported) {
                when (
                    val mlsdOutcome = tryReadListingWithCommand(
                        command = "MLSD",
                        strict = strict,
                        effectiveMaxEntries = effectiveMaxEntries,
                    ) { parseMlsdLineStrict(it, remoteDir) }
                ) {
                    is ListingCommandOutcome.Entries -> return mlsdOutcome.entries
                    ListingCommandOutcome.UnsupportedCommand -> {
                        // Servidor não suporta MLSD: reconecta canal limpo para evitar PASV órfão e usa LIST.
                        mlsdSupported = false
                        connectAndLogin()
                        val retryCwd = sendCommand("CWD $remoteDir")
                        if (retryCwd.code != 250) {
                            throw ConsoleFtpException(
                                FtpErrorCode.DIRECTORY_ERROR,
                                replyCode = retryCwd.code,
                                detail = remoteDir,
                            )
                        }
                        currentDir = remoteDir
                    }
                }
            }

            return when (
                val listOutcome = tryReadListingWithCommand(
                    command = "LIST",
                    strict = strict,
                    effectiveMaxEntries = effectiveMaxEntries,
                ) { parseUnixListLineStrict(it, remoteDir) }
            ) {
                is ListingCommandOutcome.Entries -> listOutcome.entries
                ListingCommandOutcome.UnsupportedCommand ->
                    throw ConsoleFtpException(FtpErrorCode.UNSUPPORTED_COMMAND, detail = "MLSD/LIST unsupported")
            }
        }

        private suspend fun tryReadListingWithCommand(
            command: String,
            strict: Boolean,
            effectiveMaxEntries: Int,
            parse: (String) -> ParsedListingLine,
        ): ListingCommandOutcome {
            val dataSocket = openConnectedPassiveDataSocket()
            var transferCompleted = false
            try {
                val cmdReply = sendCommand(command)
                if (cmdReply.code in setOf(500, 501, 502, 504)) {
                    dataSocketRef.compareAndSet(dataSocket, null)
                    runCatching { dataSocket.close() }
                    return ListingCommandOutcome.UnsupportedCommand
                }
                if (cmdReply.code != 150 && cmdReply.code != 125) {
                    throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR, replyCode = cmdReply.code, detail = command)
                }

                val entries = ArrayList<FtpRemoteEntry>(minOf(effectiveMaxEntries, 64))
                var ignoredSpecialCount = 0
                var totalReadLines = 0
                val closeDataImmediately = {
                    dataSocketRef.compareAndSet(dataSocket, null)
                    runCatching { dataSocket.close() }
                    Unit
                }
                val lineReader = BoundedUtf8ListingReader(
                    input = dataSocket.getInputStream(),
                    maxLineBytes = MAX_LISTING_LINE_BYTES,
                    onAbortClose = closeDataImmediately,
                )

                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = lineReader.readLine() ?: break
                    totalReadLines++
                    when (val parsed = parse(line)) {
                        is ParsedListingLine.Entry -> {
                            if (entries.size >= effectiveMaxEntries) {
                                closeDataImmediately()
                                throw ConsoleFtpException(
                                    FtpErrorCode.TOO_LARGE,
                                    detail = "Too many directory entries",
                                )
                            }
                            entries += parsed.entry
                        }
                        ParsedListingLine.IgnoredSpecial -> {
                            if (++ignoredSpecialCount > MAX_IGNORED_LISTING_LINES) {
                                closeDataImmediately()
                                throw ConsoleFtpException(
                                    FtpErrorCode.TOO_LARGE,
                                    detail = "Too many ignored directory listing lines",
                                )
                            }
                        }
                        ParsedListingLine.Unrecognized -> {
                            if (strict) {
                                closeDataImmediately()
                                throw ConsoleFtpException(
                                    FtpErrorCode.DIRECTORY_ERROR,
                                    detail = "Unrecognized directory listing entry",
                                )
                            }
                            if (totalReadLines > MAX_DIRECTORY_ENTRIES) {
                                closeDataImmediately()
                                throw ConsoleFtpException(
                                    FtpErrorCode.TOO_LARGE,
                                    detail = "Too many directory entries",
                                )
                            }
                        }
                    }
                }

                closeDataImmediately()

                val doneReply = readCurrentReply()
                if (doneReply.code !in 200..299) {
                    throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR, replyCode = doneReply.code, detail = command)
                }
                transferCompleted = true
                return ListingCommandOutcome.Entries(entries)
            } finally {
                dataSocketRef.compareAndSet(dataSocket, null)
                runCatching { dataSocket.close() }
                if (!transferCompleted) {
                    // Fecha a sessão inteira ao abortar listagem em voo ou PASV não consumido para jamais contaminar comandos seguintes.
                    closeQuietly()
                }
            }
        }

        suspend fun tryRetrieveOptionalSmallFile(
            parentDir: String,
            fileName: String,
            outputStream: OutputStream,
            maxBytes: Long,
        ): Boolean {
            when (probeDirectory(parentDir)) {
                RemoteTargetExistence.NOT_FOUND -> return false
                RemoteTargetExistence.UNKNOWN -> throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR)
                RemoteTargetExistence.EXISTS -> Unit
            }
            val sizeReply = sendCommand("SIZE $fileName")
            if (sizeReply.code == 550) {
                if (probeFile(parentDir, fileName, sizeReply) == RemoteTargetExistence.NOT_FOUND) return false
                throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, sizeReply.code)
            }
            if (sizeReply.code == 213) {
                val remoteSize = parseSizeReplyBytes(sizeReply.message)
                if (remoteSize != null && remoteSize > maxBytes) {
                    throw ConsoleFtpException(FtpErrorCode.TOO_LARGE, detail = "$fileName ($remoteSize B)")
                }
            }
            return try {
                retrieveInCurrentDirectory(
                    fileName = fileName,
                    knownSize = if (sizeReply.code == 213) parseSizeReplyBytes(sizeReply.message) else null,
                    outputStream = outputStream,
                    maxBytes = maxBytes,
                    onProgress = null,
                )
                true
            } catch (e: ConsoleFtpException) {
                if (e.replyCode == 550) {
                    // Reconecta sessão limpa caso o socket PASV tenha sido abortado por 550.
                    connectAndLogin()
                    if (!changeDirectory(parentDir) ||
                        probeFile(parentDir, fileName) != RemoteTargetExistence.NOT_FOUND
                    ) throw e
                    false
                } else {
                    throw e
                }
            }
        }

        suspend fun retrieveRequiredSmallFile(
            parentDir: String,
            fileName: String,
            outputStream: OutputStream,
            maxBytes: Long,
            accessMode: FtpAccessMode = FtpAccessMode.READ,
        ): Long {
            val effectiveMaxBytes = if (accessMode == FtpAccessMode.READ_ACT_DAT) {
                minOf(maxBytes, DEFAULT_MAX_ACT_DAT_BYTES)
            } else {
                maxBytes
            }
            if (currentDir != parentDir) {
                val cwdReply = sendCommand("CWD $parentDir")
                when (cwdReply.code) {
                    250 -> currentDir = parentDir
                    550 -> throw ConsoleFtpException(
                        FtpErrorCode.SOURCE_UNAVAILABLE,
                        replyCode = 550,
                        detail = fileName,
                    )
                    else -> throw ConsoleFtpException(
                        FtpErrorCode.DIRECTORY_ERROR,
                        replyCode = cwdReply.code,
                        detail = parentDir,
                    )
                }
            }
            val sizeReply = sendCommand("SIZE $fileName")
            val knownSize = when (sizeReply.code) {
                213 -> parseSizeReplyBytes(sizeReply.message)
                550 -> throw ConsoleFtpException(
                    FtpErrorCode.SOURCE_UNAVAILABLE,
                    replyCode = 550,
                    detail = fileName,
                )
                else -> null
            }
            if (knownSize != null && knownSize > effectiveMaxBytes) {
                throw ConsoleFtpException(
                    FtpErrorCode.TOO_LARGE,
                    detail = "$fileName: $knownSize > $effectiveMaxBytes",
                )
            }
            return retrieveInCurrentDirectory(
                fileName = fileName,
                knownSize = knownSize,
                outputStream = outputStream,
                maxBytes = effectiveMaxBytes,
                onProgress = null,
                accessMode = accessMode,
            )
        }

        suspend fun retrieveToStream(
            parentDir: String,
            fileName: String,
            outputStream: OutputStream,
            maxBytes: Long?,
            onProgress: ((FtpProgress) -> Unit)?,
            accessMode: FtpAccessMode = FtpAccessMode.READ,
        ): Long {
            if (accessMode != FtpAccessMode.READ_ACT_DAT && isExdataSubtree("$parentDir/$fileName")) {
                throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = "$parentDir/$fileName")
            }
            if (!changeDirectory(parentDir)) {
                throw ConsoleFtpException(FtpErrorCode.DIRECTORY_ERROR, detail = parentDir)
            }
            val effectiveMaxBytes = if (accessMode == FtpAccessMode.READ_ACT_DAT) {
                if (maxBytes != null) minOf(maxBytes, DEFAULT_MAX_ACT_DAT_BYTES) else DEFAULT_MAX_ACT_DAT_BYTES
            } else {
                maxBytes
            }
            val sizeReply = sendCommand("SIZE $fileName")
            val knownSize = when (sizeReply.code) {
                213 -> parseSizeReplyBytes(sizeReply.message)
                550 -> throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, replyCode = 550, detail = fileName)
                else -> null
            }
            if (effectiveMaxBytes != null && knownSize != null && knownSize > effectiveMaxBytes) {
                throw ConsoleFtpException(
                    FtpErrorCode.TOO_LARGE,
                    detail = "$fileName: $knownSize > $effectiveMaxBytes",
                )
            }
            return retrieveInCurrentDirectory(
                fileName = fileName,
                knownSize = knownSize,
                outputStream = outputStream,
                maxBytes = effectiveMaxBytes,
                onProgress = onProgress,
                accessMode = accessMode,
            )
        }

        private suspend fun retrieveInCurrentDirectory(
            fileName: String,
            knownSize: Long?,
            outputStream: OutputStream,
            maxBytes: Long?,
            onProgress: ((FtpProgress) -> Unit)?,
            accessMode: FtpAccessMode = FtpAccessMode.READ,
        ): Long {
            val effectiveMaxBytes = if (accessMode == FtpAccessMode.READ_ACT_DAT ||
                fileName.equals(ACT_DAT_FILE_NAME, ignoreCase = true)
            ) {
                if (maxBytes != null) minOf(maxBytes, DEFAULT_MAX_ACT_DAT_BYTES) else DEFAULT_MAX_ACT_DAT_BYTES
            } else {
                maxBytes
            }
            if (effectiveMaxBytes != null && knownSize != null && knownSize > effectiveMaxBytes) {
                throw ConsoleFtpException(
                    FtpErrorCode.TOO_LARGE,
                    detail = "$fileName: $knownSize > $effectiveMaxBytes",
                )
            }
            val dataSocket = openConnectedPassiveDataSocket()
            var completed = false
            try {
                val retrReply = sendCommand("RETR $fileName")
                if (retrReply.code == 550) {
                    throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, replyCode = 550, detail = fileName)
                }
                if (retrReply.code != 150 && retrReply.code != 125) {
                    throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, replyCode = retrReply.code, detail = fileName)
                }

                val totalExpected = knownSize ?: -1L
                onProgress?.invoke(
                    FtpProgress(
                        bytesSent = 0L,
                        totalBytes = totalExpected.coerceAtLeast(0L),
                        fileName = fileName,
                        fileIndex = 0,
                        totalFiles = 1,
                        fileBytesSent = 0L,
                        fileTotalBytes = totalExpected.coerceAtLeast(0L),
                    ),
                )

                val buffer = ByteArray(BUFFER_SIZE)
                var totalRead = 0L
                try {
                    val dataIn = dataSocket.getInputStream()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = dataIn.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        currentCoroutineContext().ensureActive()
                        if (effectiveMaxBytes != null && totalRead + read > effectiveMaxBytes) {
                            throw ConsoleFtpException(
                                FtpErrorCode.TOO_LARGE,
                                detail = "$fileName exceeded $effectiveMaxBytes bytes",
                            )
                        }
                        outputStream.write(buffer, 0, read)
                        totalRead += read
                        onProgress?.invoke(
                            FtpProgress(
                                bytesSent = totalRead,
                                totalBytes = if (totalExpected >= 0L) totalExpected else totalRead,
                                fileName = fileName,
                                fileIndex = 0,
                                totalFiles = 1,
                                fileBytesSent = totalRead,
                                fileTotalBytes = if (totalExpected >= 0L) totalExpected else totalRead,
                            ),
                        )
                    }
                    outputStream.flush()
                } finally {
                    buffer.fill(0)
                }
                dataSocketRef.compareAndSet(dataSocket, null)
                runCatching { dataSocket.close() }

                currentCoroutineContext().ensureActive()
                val doneReply = readCurrentReply()
                if (doneReply.code == 550) {
                    throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, replyCode = 550, detail = fileName)
                }
                if (doneReply.code !in 200..299) {
                    throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, replyCode = doneReply.code, detail = fileName)
                }
                if (knownSize != null && totalRead != knownSize) {
                    throw ConsoleFtpException(
                        FtpErrorCode.SIZE_MISMATCH,
                        detail = "$fileName: expected=$knownSize, actual=$totalRead",
                    )
                }
                completed = true
                return totalRead
            } finally {
                dataSocketRef.compareAndSet(dataSocket, null)
                runCatching { dataSocket.close() }
                if (!completed) {
                    closeQuietly()
                }
            }
        }

        suspend fun storeStream(
            remoteFileName: String,
            expectedSizeBytes: Long,
            pendingDeleteOnAbort: String?,
            openInputStream: () -> InputStream,
            displayFileName: String,
            onBytesProgress: (Long) -> Unit,
        ): Long {
            val inputStream = try {
                openInputStream()
            } catch (e: ConsoleFtpException) {
                throw e
            } catch (e: FileNotFoundException) {
                throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, detail = displayFileName, cause = e)
            } catch (e: IOException) {
                throw ConsoleFtpException(FtpErrorCode.SOURCE_UNAVAILABLE, detail = displayFileName, cause = e)
            }

            return inputStream.use { source ->
                val dataSocket = openConnectedPassiveDataSocket()
                var completed = false
                var fileBytesSent = 0L
                try {
                    val storReply = sendCommand("STOR $remoteFileName")
                    if (storReply.code != 150 && storReply.code != 125) {
                        throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, replyCode = storReply.code)
                    }
                    if (pendingDeleteOnAbort != null) {
                        pendingTemporaryRef.set(pendingDeleteOnAbort)
                    }
                    onBytesProgress(0L)

                    val buffer = ByteArray(BUFFER_SIZE)
                    val dataOut = dataSocket.getOutputStream()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = source.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        currentCoroutineContext().ensureActive()
                        dataOut.write(buffer, 0, read)
                        fileBytesSent += read
                        onBytesProgress(fileBytesSent)
                    }
                    dataOut.flush()
                    dataSocketRef.compareAndSet(dataSocket, null)
                    runCatching { dataSocket.close() }

                    currentCoroutineContext().ensureActive()
                    val doneReply = readCurrentReply()
                    if (doneReply.code !in 200..299 || (expectedSizeBytes > 0 && fileBytesSent != expectedSizeBytes)) {
                        throw ConsoleFtpException(FtpErrorCode.TRANSFER_FAILED, replyCode = doneReply.code)
                    }
                    completed = true
                    fileBytesSent
                } finally {
                    dataSocketRef.compareAndSet(dataSocket, null)
                    runCatching { dataSocket.close() }
                    if (!completed) {
                        // Preserva a limpeza de arquivo temporário em uploadFiles quando aplicável.
                        if (pendingDeleteOnAbort != null) {
                            cleanupPendingTemporaryOnFailure(pendingDeleteOnAbort)
                        }
                        closeQuietly()
                    }
                }
            }
        }

        /**
         * Remove recursivamente uma árvore temporária comprovadamente criada pelo CellDroidKit
         * (`/dev_hdd0/tmp/cdk_stg_*` ou `/dev_hdd0/tmp/cdk_bak_*`), apagando todos os arquivos
         * com `DELE` antes de remover os diretórios vazios com `RMD`.
         */
        suspend fun deleteOwnedTempTreeRecursive(
            rootTempDir: String,
            requiredPrefix: String,
            depth: Int = 0,
        ): Boolean {
            if (depth > 16 || !rootTempDir.startsWith(requiredPrefix) || rootTempDir.length <= requiredPrefix.length) {
                return false
            }
            val entries = listDirectoryEntries(rootTempDir, allowMissingAsEmpty = true)
            for (entry in entries) {
                if (entry.isDirectory) {
                    if (!deleteOwnedTempTreeRecursive(entry.remotePath, requiredPrefix, depth + 1)) {
                        return false
                    }
                } else {
                    if (!changeDirectory(rootTempDir)) return false
                    val delReply = sendCommand("DELE ${entry.name}")
                    if (delReply.code !in 200..299 &&
                        corroborateMissing(rootTempDir, entry.name, delReply) != RemoteTargetExistence.NOT_FOUND
                    ) {
                        return false
                    }
                }
            }
            changeDirectory(TMP_ROOT_DIR)
            val rmdReply = sendCommand("RMD $rootTempDir")
            return rmdReply.code in 200..299 ||
                corroborateDirectory(rootTempDir, rmdReply) == RemoteTargetExistence.NOT_FOUND
        }

        /**
         * Negocia `EPSV` (fallback `PASV` em `202`/`500`..`504`) e conecta o socket TCP de dados
         * IMEDIATAMENTE antes de qualquer comando `MLSD`/`LIST`/`RETR`/`STOR`.
         */
        private suspend fun openConnectedPassiveDataSocket(): Socket {
            val w = writer ?: throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, detail = "Closed session")
            val r = reader ?: throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, detail = "Closed session")

            val (endpoint, usedEpsv) = try {
                negotiatePassiveEndpoint(
                    writer = w,
                    reader = r,
                    serverAddress = serverAddress,
                    tryEpsv = epsvSupported,
                )
            } catch (t: Throwable) {
                closeQuietly()
                throw t
            }
            epsvSupported = usedEpsv

            val dataSocket = Socket()
            dataSocketRef.set(dataSocket)
            try {
                currentCoroutineContext().ensureActive()
                dataSocket.soTimeout = config.readTimeoutMs
                dataSocket.connect(endpoint, config.connectTimeoutMs)
                currentCoroutineContext().ensureActive()
                return dataSocket
            } catch (e: CancellationException) {
                dataSocketRef.compareAndSet(dataSocket, null)
                runCatching { dataSocket.close() }
                closeQuietly()
                throw e
            } catch (e: SocketTimeoutException) {
                dataSocketRef.compareAndSet(dataSocket, null)
                runCatching { dataSocket.close() }
                closeQuietly()
                currentCoroutineContext().ensureActive()
                throw ConsoleFtpException(FtpErrorCode.TIMEOUT, cause = e)
            } catch (e: IOException) {
                dataSocketRef.compareAndSet(dataSocket, null)
                runCatching { dataSocket.close() }
                closeQuietly()
                currentCoroutineContext().ensureActive()
                throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, cause = e)
            }
        }

        suspend fun sendCommand(command: String): FtpReply {
            val w = writer ?: throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, detail = "Closed session")
            val r = reader ?: throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, detail = "Closed session")
            return this@ConsoleFtpClient.sendCommand(w, r, command)
        }

        private suspend fun readCurrentReply(): FtpReply {
            val r = reader ?: throw ConsoleFtpException(FtpErrorCode.CONNECTION_FAILED, detail = "Closed session")
            return readReply(r)
        }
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

    private data class ValidatedTargetConfig(
        val cleanHost: String,
        val port: Int,
        val cleanUser: String,
        val cleanPass: String,
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int,
    )

    private data class ValidatedUploadItem(
        val remoteFileName: String,
        val remoteDir: String,
        val sizeBytes: Long,
        val openInputStream: () -> InputStream,
    )

    private data class ValidatedRestoreItem(
        val relativePath: String,
        val sizeBytes: Long,
        val modifiedEpochSec: Long?,
        val openInputStream: () -> InputStream,
    )

    internal class ZeroingFtpByteSink(initialSize: Int = 4096) : OutputStream(), AutoCloseable {
        private var buf = ByteArray(initialSize.coerceAtLeast(16))
        private var count = 0

        val size: Int get() = count

        override fun write(b: Int) {
            ensureCapacity(count + 1)
            buf[count++] = b.toByte()
        }

        override fun write(src: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off + len > src.size) {
                throw IndexOutOfBoundsException("off=$off len=$len size=${src.size}")
            }
            if (len == 0) return
            ensureCapacity(count + len)
            src.copyInto(buf, destinationOffset = count, startIndex = off, endIndex = off + len)
            count += len
        }

        fun copyBytes(): ByteArray = buf.copyOf(count)

        fun wipe() {
            buf.fill(0)
            count = 0
        }

        override fun close() = wipe()

        private fun ensureCapacity(needed: Int) {
            if (needed <= buf.size) return
            var nextSize = buf.size
            while (nextSize < needed) {
                nextSize = if (nextSize > Int.MAX_VALUE / 2) needed else nextSize * 2
            }
            val old = buf
            val grown = ByteArray(nextSize)
            old.copyInto(grown, destinationOffset = 0, startIndex = 0, endIndex = count)
            old.fill(0)
            buf = grown
        }
    }

    private sealed class ListingCommandOutcome {
        data object UnsupportedCommand : ListingCommandOutcome()
        data class Entries(val entries: List<FtpRemoteEntry>) : ListingCommandOutcome()
    }

    private class BoundedUtf8ListingReader(
        private val input: InputStream,
        private val maxLineBytes: Int = MAX_LISTING_LINE_BYTES,
        private val onAbortClose: () -> Unit,
    ) {
        private val chunk = ByteArray(8_192)
        private var chunkPos = 0
        private var chunkLimit = 0
        private var lineBuf = ByteArray(512)
        private var skipNextLf = false
        private var eof = false

        suspend fun readLine(): String? {
            if (eof) return null
            var lineLen = 0
            while (true) {
                if (chunkPos >= chunkLimit) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(chunk)
                    if (read < 0) {
                        eof = true
                        return if (lineLen == 0) {
                            null
                        } else {
                            val out = String(lineBuf, 0, lineLen, Charsets.UTF_8)
                            lineBuf.fill(0, 0, lineLen)
                            out
                        }
                    }
                    if (read == 0) continue
                    chunkPos = 0
                    chunkLimit = read
                }

                val b = chunk[chunkPos++].toInt() and 0xFF
                if (skipNextLf) {
                    skipNextLf = false
                    if (b == '\n'.code) {
                        continue
                    }
                }
                if (b == '\r'.code) {
                    skipNextLf = true
                    val out = String(lineBuf, 0, lineLen, Charsets.UTF_8)
                    if (lineLen > 0) lineBuf.fill(0, 0, lineLen)
                    return out
                }
                if (b == '\n'.code) {
                    val out = String(lineBuf, 0, lineLen, Charsets.UTF_8)
                    if (lineLen > 0) lineBuf.fill(0, 0, lineLen)
                    return out
                }
                if (lineLen >= maxLineBytes) {
                    if (lineLen > 0) lineBuf.fill(0, 0, lineLen)
                    onAbortClose()
                    throw ConsoleFtpException(
                        FtpErrorCode.TOO_LARGE,
                        detail = "Directory listing line too long",
                    )
                }
                if (lineLen == lineBuf.size) {
                    val nextCap = minOf(lineBuf.size * 2, maxLineBytes)
                    val grown = ByteArray(nextCap)
                    lineBuf.copyInto(grown, 0, 0, lineLen)
                    lineBuf.fill(0)
                    lineBuf = grown
                }
                lineBuf[lineLen++] = b.toByte()
            }
        }
    }

    internal enum class FtpAccessMode {
        READ,
        READ_ACT_DAT,
        WRITE_UPLOAD,
        RESTORE_TARGET_DIR,
    }

    companion object {
        const val DEFAULT_FTP_PORT = 21
        const val DEFAULT_ANONYMOUS_USER = "anonymous"
        const val DEFAULT_ANONYMOUS_PASS = "celldroidkit@local"
        const val WMTMP_DIR = ConsoleIsoFtpFolder.WMTMP_DIR
        const val HOME_ROOT_DIR = "/dev_hdd0/home"
        const val VMC_ROOT_DIR = "/dev_hdd0/savedata/vmc"
        const val TMP_ROOT_DIR = "/dev_hdd0/tmp"
        const val STAGING_DIR_PREFIX = "/dev_hdd0/tmp/cdk_stg_"
        const val BACKUP_DIR_PREFIX = "/dev_hdd0/tmp/cdk_bak_"
        const val XREGISTRY_REMOTE_PATH = "/dev_flash2/etc/xRegistry.sys"

        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_READ_TIMEOUT_MS = 30_000
        const val BUFFER_SIZE = 64 * 1024
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 32L * 1024L * 1024L
        const val MAX_IN_MEMORY_DOWNLOAD_BYTES = 64L * 1024L * 1024L
        const val MAX_XREGISTRY_BYTES = 4L * 1024L * 1024L
        const val DEFAULT_MAX_ACT_DAT_BYTES = 65_536L

        private const val MAX_LOCAL_USERNAME_BYTES = 256L
        private const val LOCAL_USERNAME_FILE = "localusername"
        private const val ACT_DAT_FILE_NAME = "act.dat"
        private const val MAX_DIRECTORY_ENTRIES = 10_000
        private const val MAX_LISTING_LINE_BYTES = 16 * 1024
        private const val MAX_IGNORED_LISTING_LINES = 64
        private const val MAX_REPLY_LINES = 64

        private val PASV_REGEX = Regex("""(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3}),(\d{1,3})""")
        private val USER_ID8_REGEX = Regex("""^\d{8}$""")
        private val ACT_DAT_REMOTE_PATH_REGEX = Regex("""^/dev_hdd0/home/\d{8}/exdata/act\.dat$""")
        private val STAGING_ID_REGEX = Regex("""^[A-Za-z0-9_-]{4,48}$""")
        private val UNIX_LIST_REGEX = Regex(
            """^([d-])([rwxstST-]{9})\s+\d+\s+\S+\s+\S+\s+(\d+)\s+([A-Za-z]{3})\s+(\d{1,2})\s+(\d{2}:\d{2}|\d{4})\s+(.+)$""",
        )
        private val TOTAL_LIST_HEADER_REGEX = Regex("""^total\s+\d+$""", RegexOption.IGNORE_CASE)
        private val MFMT_UTC_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.ROOT)

        private val ALLOWED_ISO_DIRS: Set<String> =
            ConsoleIsoFtpFolder.entries.map { it.remotePath }.toSet() + WMTMP_DIR
        private val ALLOWED_SAVE_CATEGORIES: Set<String> =
            RemoteSaveCategory.entries.map { it.folderName }.toSet()

        private val hostMutexes = ConcurrentHashMap<String, Mutex>()

        private fun mutexForAddress(address: InetAddress): Mutex =
            hostMutexes.computeIfAbsent(address.hostAddress ?: address.toString()) { Mutex() }

        /** Informa se já existe uma sessão/transferência FTP ativa para o endereço do Console. */
        fun isSessionActiveForHost(hostAddress: String): Boolean =
            hostMutexes[hostAddress.trim()]?.isLocked == true

        fun generateStagingId(): String =
            UUID.randomUUID().toString().replace("-", "").take(16)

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
            if (segments.any { it == "." || it == ".." || ".." in it }) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH)
            }
            return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
        }

        internal fun normalizeAndValidateRelativePath(relativePath: String): String {
            if (hasControlChars(relativePath)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT)
            }
            val trimmed = relativePath.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('/') || trimmed.endsWith('/') || '\\' in trimmed) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH)
            }
            val segments = trimmed.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." || ".." in it }) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH)
            }
            return segments.joinToString("/")
        }

        internal fun validateUserId8(userId8: String): String {
            if (hasControlChars(userId8)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT)
            }
            val clean = userId8.trim()
            if (!USER_ID8_REGEX.matches(clean)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH, detail = "Invalid userId8")
            }
            return clean
        }

        internal fun validateStagingId(stagingId: String): String {
            if (hasControlChars(stagingId)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT)
            }
            val clean = stagingId.trim()
            if (!STAGING_ID_REGEX.matches(clean)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "Invalid stagingId")
            }
            return clean
        }

        /**
         * Valida estritamente a allowlist de caminhos remotos do Console:
         * - Bloqueia `/dev_blind`, `/dev_flash*` (exceto leitura opt-in de `/dev_flash2/etc/xRegistry.sys`)
         *   e qualquer volume/pasta fora dos prefixos autorizados.
         */
        internal fun enforceRemotePathAllowlist(
            normalizedPath: String,
            mode: FtpAccessMode,
            allowXRegistryRead: Boolean = false,
        ) {
            if (hasControlChars(normalizedPath)) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_INPUT, detail = "Control char in path")
            }
            if (!normalizedPath.startsWith('/') || '\\' in normalizedPath) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH, detail = normalizedPath)
            }
            val rawParts = normalizedPath.split('/')
            if (rawParts.drop(1).any { it == "." || it == ".." || ".." in it }) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH, detail = normalizedPath)
            }
            if (normalizedPath == "/") {
                throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = normalizedPath)
            }
            if (
                normalizedPath == "/dev_blind" ||
                normalizedPath.startsWith("/dev_blind/") ||
                normalizedPath == "/dev_flash" ||
                normalizedPath.startsWith("/dev_flash/") ||
                normalizedPath == "/dev_flash3" ||
                normalizedPath.startsWith("/dev_flash3/") ||
                normalizedPath == "/dev_rewrite" ||
                normalizedPath.startsWith("/dev_rewrite/")
            ) {
                throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = normalizedPath)
            }

            if (normalizedPath == XREGISTRY_REMOTE_PATH) {
                if (mode == FtpAccessMode.READ && allowXRegistryRead) return
                throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = normalizedPath)
            }
            if (normalizedPath == "/dev_flash2" || normalizedPath.startsWith("/dev_flash2/")) {
                throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = normalizedPath)
            }

            if (mode == FtpAccessMode.READ_ACT_DAT) {
                if (ACT_DAT_REMOTE_PATH_REGEX.matches(normalizedPath)) return
                throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = normalizedPath)
            }

            val segments = normalizedPath.split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty() || segments[0] != "dev_hdd0") {
                throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = normalizedPath)
            }

            when (mode) {
                FtpAccessMode.READ_ACT_DAT -> Unit
                FtpAccessMode.RESTORE_TARGET_DIR -> {
                    // Destino de restore em staging deve ser uma pasta específica de save ou subpasta em vmc.
                    val isUserSaveFolder = segments.size == 5 &&
                        segments[1] == "home" &&
                        USER_ID8_REGEX.matches(segments[2]) &&
                        segments[3] in ALLOWED_SAVE_CATEGORIES &&
                        segments[4].isNotEmpty()
                    val isVmcSubTarget = segments.size == 4 &&
                        segments[1] == "savedata" &&
                        segments[2] == "vmc" &&
                        segments[3].isNotEmpty()
                    if (!isUserSaveFolder && !isVmcSubTarget) {
                        throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = normalizedPath)
                    }
                }
                FtpAccessMode.READ, FtpAccessMode.WRITE_UPLOAD -> {
                    // Raiz /dev_hdd0 permitida somente em uploadFiles legado (arquivos diretos sem subpastas do sistema).
                    if (segments.size == 1 && mode == FtpAccessMode.WRITE_UPLOAD) return

                    // Pastas ISO e wmtmp existentes.
                    if (ALLOWED_ISO_DIRS.any { normalizedPath == it || normalizedPath.startsWith("$it/") }) {
                        return
                    }

                    // /dev_hdd0/home (somente leitura da listagem de usuários) e /dev_hdd0/home/<8 dígitos>(/...).
                    if (normalizedPath == HOME_ROOT_DIR && mode == FtpAccessMode.READ) {
                        return
                    }
                    if (segments.size >= 3 && segments[1] == "home" && USER_ID8_REGEX.matches(segments[2])) {
                        // Subárvore exdata: bloqueada para todos os modos genéricos (exige READ_ACT_DAT dedicado).
                        if (segments.size >= 4 && segments[3].equals("exdata", ignoreCase = true)) {
                            throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = normalizedPath)
                        }
                        return
                    }

                    // /dev_hdd0/savedata/vmc(/...).
                    if (normalizedPath == VMC_ROOT_DIR || normalizedPath.startsWith("$VMC_ROOT_DIR/")) {
                        return
                    }

                    // /dev_hdd0/tmp/cdk_stg_<id>(/...) e /dev_hdd0/tmp/cdk_bak_<id>(/...).
                    if (segments.size >= 3 && segments[1] == "tmp") {
                        val tmpChild = segments[2]
                        val stgSuffix = tmpChild.removePrefix("cdk_stg_")
                        if (tmpChild.startsWith("cdk_stg_") && STAGING_ID_REGEX.matches(stgSuffix)) {
                            return
                        }
                        val bakSuffix = tmpChild.removePrefix("cdk_bak_")
                        if (tmpChild.startsWith("cdk_bak_") && STAGING_ID_REGEX.matches(bakSuffix)) {
                            return
                        }
                    }

                    throw ConsoleFtpException(FtpErrorCode.ACCESS_DENIED_PATH, detail = normalizedPath)
                }
            }
        }

        internal fun isExdataSubtree(normalizedPath: String): Boolean {
            val segments = normalizedPath.split('/').filter { it.isNotEmpty() }
            return segments.size >= 4 &&
                segments[0] == "dev_hdd0" &&
                segments[1] == "home" &&
                segments[3].equals("exdata", ignoreCase = true)
        }

        internal fun splitParentAndName(normalizedPath: String): Pair<String, String> {
            val slashIdx = normalizedPath.lastIndexOf('/')
            if (slashIdx < 0 || slashIdx == normalizedPath.lastIndex) {
                throw ConsoleFtpException(FtpErrorCode.INVALID_REMOTE_PATH, detail = normalizedPath)
            }
            val parent = if (slashIdx == 0) "/" else normalizedPath.substring(0, slashIdx)
            val name = validateRemoteFileName(normalizedPath.substring(slashIdx + 1))
            return parent to name
        }

        internal fun parseSizeReplyBytes(replyMessage: String): Long? =
            replyMessage.substringAfter(' ', "").trim().toLongOrNull()?.takeIf { it >= 0L }

        internal fun formatMfmtTimestampUtc(epochSec: Long): String =
            LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSec), ZoneOffset.UTC)
                .format(MFMT_UTC_FORMATTER)

        internal fun parseMlsdModifyTimestampUtc(value: String): Long? {
            if (value.length < 14 || !value.take(14).all { it in '0'..'9' }) return null
            return runCatching {
                LocalDateTime.parse(value.substring(0, 14), MFMT_UTC_FORMATTER)
                    .toInstant(ZoneOffset.UTC)
                    .epochSecond
            }.getOrNull()
        }

        private sealed class ParsedListingLine {
            data class Entry(val entry: FtpRemoteEntry) : ParsedListingLine()
            data object IgnoredSpecial : ParsedListingLine()
            data object Unrecognized : ParsedListingLine()
        }

        private fun parseMlsdLineStrict(rawLine: String, parentDir: String): ParsedListingLine {
            if (rawLine.isBlank()) return ParsedListingLine.IgnoredSpecial
            if (hasControlChars(rawLine)) return ParsedListingLine.Unrecognized
            val spaceIdx = rawLine.indexOf(' ')
            if (spaceIdx <= 0 || spaceIdx == rawLine.lastIndex) return ParsedListingLine.Unrecognized
            val factsPart = rawLine.substring(0, spaceIdx)
            if (!factsPart.endsWith(';')) return ParsedListingLine.Unrecognized
            val rawName = rawLine.substring(spaceIdx + 1)
            if (rawName.isBlank() || '/' in rawName || '\\' in rawName) {
                return ParsedListingLine.Unrecognized
            }

            var typeValue = ""
            var sizeValue = 0L
            var modifyEpoch: Long? = null
            var hasFact = false

            for (fact in factsPart.split(';')) {
                if (fact.isEmpty()) continue
                val eq = fact.indexOf('=')
                if (eq <= 0) return ParsedListingLine.Unrecognized
                hasFact = true
                val key = fact.substring(0, eq).trim().lowercase(Locale.ROOT)
                val value = fact.substring(eq + 1).trim()
                when (key) {
                    "type" -> typeValue = value.lowercase(Locale.ROOT)
                    "size", "sizd" -> sizeValue = value.toLongOrNull()?.coerceAtLeast(0L) ?: return ParsedListingLine.Unrecognized
                    "modify" -> modifyEpoch = parseMlsdModifyTimestampUtc(value)
                }
            }

            if (!hasFact) return ParsedListingLine.Unrecognized
            val knownType = typeValue == "file" ||
                typeValue == "dir" ||
                typeValue == "cdir" ||
                typeValue == "pdir" ||
                typeValue.startsWith("os.")
            if (!knownType) return ParsedListingLine.Unrecognized
            if (typeValue == "cdir" || typeValue == "pdir" || rawName == "." || rawName == "..") {
                return ParsedListingLine.IgnoredSpecial
            }
            val isDir = typeValue == "dir"
            val base = if (parentDir == "/") "" else parentDir
            return ParsedListingLine.Entry(
                FtpRemoteEntry(
                    name = rawName,
                    remotePath = "$base/$rawName",
                    isDirectory = isDir,
                    sizeBytes = sizeValue,
                    modifiedEpochSec = modifyEpoch,
                ),
            )
        }

        private fun parseUnixListLineStrict(rawLine: String, parentDir: String): ParsedListingLine {
            val clean = rawLine.trimStart()
            if (clean.isEmpty()) return ParsedListingLine.IgnoredSpecial
            if (hasControlChars(clean)) return ParsedListingLine.Unrecognized
            if (TOTAL_LIST_HEADER_REGEX.matches(clean.trimEnd())) return ParsedListingLine.IgnoredSpecial
            val match = UNIX_LIST_REGEX.matchEntire(clean) ?: return ParsedListingLine.Unrecognized
            val isDir = match.groupValues[1] == "d"
            val size = match.groupValues[3].toLongOrNull()?.coerceAtLeast(0L) ?: return ParsedListingLine.Unrecognized
            val name = match.groupValues[7]
            if (name == "." || name == "..") return ParsedListingLine.IgnoredSpecial
            if (name.isBlank() || '/' in name || '\\' in name) return ParsedListingLine.Unrecognized
            val base = if (parentDir == "/") "" else parentDir
            return ParsedListingLine.Entry(
                FtpRemoteEntry(
                    name = name,
                    remotePath = "$base/$name",
                    isDirectory = isDir,
                    sizeBytes = size,
                    modifiedEpochSec = null,
                ),
            )
        }

        /**
         * Faz parse de uma linha `MLSD` conforme RFC 3659 e `ftp.h:985` do webMAN MOD:
         * `type=dir;sizd=0;modify=20261219171800;UNIX.mode=0777;UNIX.uid=root;UNIX.gid=root; folder`
         */
        internal fun parseMlsdLine(rawLine: String, parentDir: String): FtpRemoteEntry? =
            (parseMlsdLineStrict(rawLine, parentDir) as? ParsedListingLine.Entry)?.entry

        internal fun parseUnixListLine(rawLine: String, parentDir: String): FtpRemoteEntry? =
            (parseUnixListLineStrict(rawLine, parentDir) as? ParsedListingLine.Entry)?.entry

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
