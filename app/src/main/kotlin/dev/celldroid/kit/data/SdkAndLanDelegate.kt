package dev.celldroid.kit.data

import android.net.Uri
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.storage.FileDescriptorByteSource
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.net.LanLoaderClient
import dev.celldroid.core.net.LanLogEntry
import dev.celldroid.core.net.LanLogReceiver
import dev.celldroid.core.net.LanSendResult
import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.self.BinaryInspection
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.FselfBuilder
import dev.celldroid.core.self.FselfExtractResult
import dev.celldroid.core.self.FselfExtractor
import dev.celldroid.core.self.SelfBuildOptions
import dev.celldroid.core.self.SelfInspector
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.sfo.SfoFiles
import dev.celldroid.core.sfo.SfoTemplateFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class SdkAndLanDelegate(
    private val runtime: WorkspaceRuntime,
) {
    private val lanLogLock = Any()
    private val lanLogLifecycleLock = Any()
    private val lanLogRing = ArrayDeque<LanLogEntry>(MAX_LAN_LOG_LINES)
    private var lanLogReceiver: LanLogReceiver? = null

    private val _lanLogs = MutableStateFlow<List<LanLogEntry>>(emptyList())
    val lanLogs: StateFlow<List<LanLogEntry>> = _lanLogs.asStateFlow()

    private val _isLanLogRunning = MutableStateFlow(false)
    val isLanLogRunning: StateFlow<Boolean> = _isLanLogRunning.asStateFlow()

    private val _lanLogBoundPort = MutableStateFlow(LanLogReceiver.DEFAULT_PORT)
    val lanLogBoundPort: StateFlow<Int> = _lanLogBoundPort.asStateFlow()

    private val _lanLogError = MutableStateFlow<String?>(null)
    val lanLogError: StateFlow<String?> = _lanLogError.asStateFlow()

    suspend fun inspectBinaryFile(file: File): BinaryInspection = withContext(runtime.ioDispatcher) {
        SelfInspector.inspectFile(file, engine = runtime.engine())
    }

    suspend fun inspectPkgBinaryEntry(pkgFile: File, entryPath: String): BinaryInspection = withContext(runtime.ioDispatcher) {
        MultiPartPkgSource.openAuto(pkgFile).use { source ->
            inspectPkgBinaryEntry(source, entryPath)
        }
    }

    suspend fun inspectPkgBinaryEntry(source: SeekableByteSource, entryPath: String): BinaryInspection = withContext(runtime.ioDispatcher) {
        PkgArchive.open(source, runtime.engine()).use { archive ->
            val item = archive.items.firstOrNull {
                !it.isDirectory && (it.rawName == entryPath || runCatching { it.path }.getOrNull() == entryPath)
            } ?: throw IOException("Item não encontrado no pacote: $entryPath")
            val prefix = archive.readItemPrefix(item, SelfInspector.DEFAULT_PREFIX_BYTES)
            SelfInspector.inspect(prefix, item.size)
        }
    }

    suspend fun buildFself(
        elfFile: File,
        outputFile: File,
        options: SelfBuildOptions,
    ): BinaryInspection = withContext(runtime.ioDispatcher) {
        FselfBuilder.buildFile(elfFile, outputFile, options, engine = runtime.engine())
    }

    suspend fun extractFselfToElf(inputFile: File, outputFile: File): FselfExtractResult = withContext(runtime.ioDispatcher) {
        FselfExtractor.extractFile(inputFile, outputFile)
    }

    suspend fun extractFselfUriToElf(inputUri: Uri, outputFile: File): FselfExtractResult = withContext(runtime.ioDispatcher) {
        val ctx = runtime.requireContext()
        FileDescriptorByteSource.openFromUri(ctx.contentResolver, inputUri).use { source ->
            FselfExtractor.extractFromSource(source, outputFile)
        }
    }

    suspend fun extractPkgBinaryToElf(
        pkgFile: File?,
        pkgUri: Uri?,
        entryPath: String,
        outputFile: File,
        treeUri: Uri? = null,
    ): FselfExtractResult = withContext(runtime.ioDispatcher) {
        val (source, closeSource) = when {
            pkgFile != null -> MultiPartPkgSource.openAuto(pkgFile) to true
            pkgUri != null -> {
                val ctx = runtime.requireContext()
                SafSourceOpener.openSingleOrSplitSource(ctx, pkgUri, treeUri).first to true
            }
            else -> throw IOException("Nenhum pacote especificado para extração do executável.")
        }
        var tmpBin: File? = null
        var openedArchive = false
        try {
            val tmpDir = outputFile.absoluteFile.parentFile ?: File(runtime.preferencesStore.preferences.value.defaultOutputDir)
            if (!tmpDir.exists() && !tmpDir.mkdirs()) throw IOException("Não foi possível criar a pasta de saída.")
            val binFile = File.createTempFile("pkg_bin_", ".self", tmpDir)
            tmpBin = binFile
            openedArchive = true
            PkgArchive.open(source, runtime.engine(), ownsSource = closeSource).use { archive ->
                val item = archive.items.firstOrNull {
                    !it.isDirectory && (it.rawName == entryPath || runCatching { it.path }.getOrNull() == entryPath)
                } ?: throw IOException("Item não encontrado no pacote: $entryPath")
                val buf = ByteArray(64 * 1024)
                FileOutputStream(binFile).use { fos ->
                    var pos = 0L
                    while (pos < item.size) {
                        val want = minOf(buf.size.toLong(), item.size - pos).toInt()
                        archive.readItemData(item, pos, buf, 0, want)
                        fos.write(buf, 0, want)
                        pos += want.toLong()
                    }
                }
            }
            FselfExtractor.extractFile(binFile, outputFile)
        } finally {
            if (!openedArchive && closeSource) {
                runCatching { source.close() }
            }
            tmpBin?.delete()
        }
    }

    suspend fun createHomebrewProject(request: HomebrewProjectRequest): HomebrewProjectResult = withContext(runtime.ioDispatcher) {
        val cleanTitle = request.title.trim()
        require(cleanTitle.isNotEmpty()) { "Informe o título do projeto." }
        val cleanTitleId = ContentIdGenerator.sanitizeTitleId(request.titleId)
        val cleanAppVer = request.appVer.trim().ifEmpty { "01.00" }
        val verCheck = ContentIdValidator.validateAppVersion(cleanAppVer)
        require(verCheck.isValid) { verCheck.errorMessage ?: "Versão inválida (use 00.00)." }
        if (!request.executableFile.isFile) {
            throw IOException("Executável não encontrado: ${request.executableFile.name}")
        }

        val resolvedCid = request.contentId?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.also { cid ->
            require(ContentIdGenerator.isValid(cid)) {
                "Content ID inválido (esperado XX0000-XXXXXXXXX_00-XXXXXXXXXXXXXXXX)."
            }
        } ?: ContentIdGenerator.generate(cleanTitleId, label = cleanTitle)

        if (!request.projectDir.isDirectory && !request.projectDir.mkdirs()) {
            throw IOException("Não foi possível criar a pasta do projeto: ${request.projectDir.name}")
        }
        val usrDir = File(request.projectDir, "USRDIR")
        if (!usrDir.isDirectory && !usrDir.mkdirs()) {
            throw IOException("Não foi possível criar USRDIR.")
        }
        val ebootFile = File(usrDir, "EBOOT.BIN")

        val engine = runtime.engine()
        val inspectedSrc = SelfInspector.inspectFile(request.executableFile, engine = engine)
        val ebootInspection = when (inspectedSrc.kind) {
            BinaryKind.ELF64 -> FselfBuilder.buildFile(
                request.executableFile,
                ebootFile,
                SelfBuildOptions(npdrm = request.npdrmFself, contentId = resolvedCid),
                engine = engine,
            )
            BinaryKind.FSELF, BinaryKind.SELF -> {
                if (request.executableFile.canonicalFile != ebootFile.canonicalFile) {
                    request.executableFile.copyTo(ebootFile, overwrite = true)
                }
                inspectedSrc
            }
            BinaryKind.UNKNOWN -> throw IllegalArgumentException(
                "Formato binário inválido: selecione um arquivo ELF64 PPC64, FSELF ou SELF.",
            )
        }

        val sfoDoc = SfoTemplateFactory.homebrewApp(
            title = cleanTitle,
            titleId = cleanTitleId,
            appVer = cleanAppVer,
            version = cleanAppVer,
            category = request.category.trim().uppercase().ifEmpty { "HG" },
        )
        val sfoFile = File(request.projectDir, "PARAM.SFO")
        SfoFiles.writeAtomic(sfoFile, sfoDoc, backup = false)

        request.icon0File?.takeIf { it.isFile }?.let { icon ->
            val targetIcon = File(request.projectDir, "ICON0.PNG")
            if (icon.canonicalFile != targetIcon.canonicalFile) {
                icon.copyTo(targetIcon, overwrite = true)
            }
        }

        RepackManifest(
            contentId = resolvedCid,
            isFinalized = request.finalizedPackage,
        ).writeTo(request.projectDir)

        HomebrewProjectResult(
            projectDir = request.projectDir,
            sfoFile = sfoFile,
            ebootFile = ebootFile,
            contentId = resolvedCid,
            binaryInspection = ebootInspection,
        )
    }

    suspend fun sendExecutableOverLan(
        host: String,
        port: Int,
        file: File,
        arguments: List<String>,
        compressWithZlib: Boolean,
        onProgress: (TaskProgress) -> Unit,
        cancellation: AtomicCancellationToken,
    ): LanSendResult = withContext(runtime.ioDispatcher) {
        val cleanHost = host.trim()
        val safePort = if (port in 1..65535) port else LanLoaderClient.DEFAULT_PORT
        runtime.preferencesStore.updatePreferences {
            it.copy(consoleHost = cleanHost, lanLoaderPort = safePort)
        }
        LanLoaderClient.sendFile(
            host = cleanHost,
            file = file,
            port = safePort,
            arguments = arguments,
            compressWithZlib = compressWithZlib,
            progressListener = { p -> onProgress(p) },
            cancellation = cancellation,
        )
    }

    suspend fun startLanLogReceiverAsync(port: Int) = withContext(runtime.ioDispatcher) {
        startLanLogReceiver(port)
    }

    suspend fun stopLanLogReceiverAsync() = withContext(runtime.ioDispatcher) {
        stopLanLogReceiver()
    }

    fun startLanLogReceiver(port: Int) {
        val safePort = if (port in 1..65535) port else LanLogReceiver.DEFAULT_PORT
        synchronized(lanLogLifecycleLock) {
            val prev = synchronized(lanLogLock) {
                lanLogReceiver.also { lanLogReceiver = null }
            }
            prev?.stop()
            _lanLogError.value = null
            val receiver = LanLogReceiver(requestedPort = safePort)
            synchronized(lanLogLock) { lanLogReceiver = receiver }
            try {
                receiver.startBatched(
                    onBatch = { batch ->
                        synchronized(lanLogLock) {
                            for (entry in batch) {
                                if (lanLogRing.size >= MAX_LAN_LOG_LINES) {
                                    lanLogRing.removeFirst()
                                }
                                lanLogRing.addLast(entry)
                            }
                            _lanLogs.value = ArrayList(lanLogRing)
                        }
                    },
                    onError = { err ->
                        synchronized(lanLogLock) {
                            if (lanLogReceiver === receiver) {
                                _lanLogError.value = err.message ?: "Erro no receptor UDP."
                                _isLanLogRunning.value = false
                            }
                        }
                    },
                )
                _lanLogBoundPort.value = receiver.boundPort
                synchronized(lanLogLock) {
                    _isLanLogRunning.value = receiver.isRunning && _lanLogError.value == null
                }
            } catch (t: Throwable) {
                synchronized(lanLogLock) { lanLogReceiver = null }
                _lanLogError.value = t.message ?: "Não foi possível abrir a porta UDP $safePort."
                _isLanLogRunning.value = false
            }
        }
    }

    fun stopLanLogReceiver() {
        synchronized(lanLogLifecycleLock) {
            val prev = synchronized(lanLogLock) {
                lanLogReceiver.also { lanLogReceiver = null }
            }
            prev?.stop()
            _isLanLogRunning.value = false
        }
    }

    fun clearLanLogs() {
        synchronized(lanLogLock) {
            lanLogRing.clear()
            _lanLogs.value = emptyList()
        }
        _lanLogError.value = null
    }

    suspend fun exportLanLogs(outputDir: File): File = withContext(runtime.ioDispatcher) {
        if (!outputDir.isDirectory && !outputDir.mkdirs()) {
            throw IOException("Não foi possível criar a pasta de saída.")
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        val lineStamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        val outFile = File(outputDir, "sdk_log_$stamp.txt")
        val lines = _lanLogs.value.joinToString("\n") { entry ->
            "[${lineStamp.format(Date(entry.timestampMs))}] ${entry.sourceAddress}  ${entry.message}"
        }
        outFile.writeText(lines + "\n", Charsets.UTF_8)
        outFile
    }

    private companion object {
        const val MAX_LAN_LOG_LINES = 1500
    }
}
