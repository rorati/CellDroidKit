package dev.celldroid.kit.data

import android.content.Context
import android.net.Uri
import dev.celldroid.kit.integration.WebmanBridge
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgSummaryUi
import dev.celldroid.kit.model.PkgTreeNodeUi
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.model.SfoValueType
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.service.PkgTaskBlock
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.storage.resolveOrCreateSafSubdir
import dev.celldroid.kit.storage.writeSafTextFile
import dev.celldroid.core.catalog.CatalogPackageEntry
import dev.celldroid.core.catalog.PkgCatalogExporter
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.HardwareStateProvider
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgExecutionProfile
import dev.celldroid.core.service.PkgInspection
import dev.celldroid.core.service.PkgPerformanceGovernor
import dev.celldroid.core.service.ScannedLibraryItem
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.sfo.SfoCatalog
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoFormat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.Locale

internal const val PACK_OVERHEAD_BYTES: Long = 4L * 1024 * 1024

internal class WorkspaceRuntime(
    val preferencesStore: PkgPreferencesStore,
    val storageAccessManager: StorageAccessManager,
    val cryptoProvider: PkgCryptoProvider,
    val taskCoordinator: PkgTaskCoordinator,
    val webmanBridge: WebmanBridge?,
    val ioDispatcher: CoroutineDispatcher,
    val hardwareStateProvider: HardwareStateProvider,
    val appContext: Context?,
) {
    private val _activeExecutionProfile = MutableStateFlow<PkgExecutionProfile?>(null)
    val activeExecutionProfile: StateFlow<PkgExecutionProfile?> = _activeExecutionProfile.asStateFlow()

    val performanceGovernor = PkgPerformanceGovernor(
        hardwareProvider = hardwareStateProvider,
        onProfileSelected = { _activeExecutionProfile.value = it },
    )

    val threads: Int get() = preferencesStore.preferences.value.nativeThreads
    fun engine(): PkgCryptoEngine = cryptoProvider.engineFor(threads)

    private val telemetryLock = Mutex()
    private var loadedTelemetry = false
    private val _telemetrySamples = MutableStateFlow(0L)
    val telemetrySamples: StateFlow<Long> = _telemetrySamples.asStateFlow()

    suspend fun loadTelemetry() = telemetryLock.withLock {
        if (!loadedTelemetry) {
            val json = try { preferencesStore.readTelemetryJson() } catch (_: IOException) { return@withLock }
            json?.let(performanceGovernor::importTelemetryJson)
            _telemetrySamples.value = performanceGovernor.telemetrySamples
            loadedTelemetry = true
        }
    }

    suspend fun resetTelemetry() = telemetryLock.withLock {
        preferencesStore.saveTelemetryJson(null)
        performanceGovernor.resetTelemetry()
        loadedTelemetry = true
        _telemetrySamples.value = 0
    }

    // O coordenador mantém a tarefa em E/S mesmo se a tela original já saiu da composição.
    suspend fun <T> runGovernedTask(
        title: String,
        detail: String,
        stage: TaskStage,
        totalBytes: Long = 0L,
        outputPath: String = "",
        source: String = "",
        block: PkgTaskBlock<T>,
    ): T = taskCoordinator.run(title, detail, stage, totalBytes, outputPath, source) { listener, token ->
        loadTelemetry()
        try {
            block(listener, token)
        } finally {
            withContext(NonCancellable) {
                telemetryLock.withLock {
                    val count = performanceGovernor.telemetrySamples
                    if (count != _telemetrySamples.value) {
                        _telemetrySamples.value = count
                        // Uma falha nas preferências não invalida o arquivo já gravado.
                        try {
                            preferencesStore.saveTelemetryJson(performanceGovernor.exportTelemetryJson())
                        } catch (_: IOException) { /* Nova tentativa após a próxima amostra. */ }
                    }
                }
            }
        }
    }

    fun configuredGovernor(): PkgPerformanceGovernor {
        val prefs = preferencesStore.preferences.value
        performanceGovernor.policy = prefs.performancePolicy
        performanceGovernor.threadCeiling = prefs.nativeThreads
        return performanceGovernor
    }

    fun hardwareSummary(isDebugBuild: Boolean): String {
        val provider = hardwareStateProvider
        if (provider is AndroidHardwareStateProvider) {
            return provider.formatHardwareSummary(engine(), isDebugBuild)
        }
        val snap = provider.snapshot(engine())
        val topo = if (snap.topology.isHeterogeneous) {
            "${snap.topology.totalCores} núcleos (${snap.topology.performanceCores} perf + ${snap.topology.efficiencyCores} efic)"
        } else {
            "${snap.topology.totalCores} núcleos"
        }
        val availGb = snap.availableMemoryBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        return "$topo · ${String.format(Locale.ROOT, "%.1f GB livres", availGb)}"
    }

    fun requireContext(): Context =
        checkNotNull(appContext) { "Contexto Android indisponível para operações SAF." }

    fun ensureFreeSpace(directory: File, requiredBytes: Long) {
        val check = storageAccessManager.checkFreeSpace(directory, requiredBytes)
        if (!check.hasEnoughSpace) {
            throw IOException(
                "Espaço insuficiente: necessário ${formatByteSize(check.requiredBytes)}, " +
                    "disponível ${formatByteSize(check.availableBytes)}",
            )
        }
    }

    fun packageSize(file: File): Long {
        if (file.isFile && !StorageAccessManager.isSplitPartName(file.name)) return file.length()
        return MultiPartPkgSource.discoverParts(file).sumOf { it.length() }.takeIf { it > 0 } ?: file.length()
    }
}

internal fun toPackOptions(request: PkgPackRequest): PackOptions = PackOptions(
    contentId = request.contentId?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
    finalized = request.outputMode?.let { it == PkgOutputMode.FINALIZED_HAN },
    profile = request.packProfile?.let {
        if (it == PkgPackProfile.CUSTOM_HDD_PATH) FolderProfile.CUSTOM_PATH else FolderProfile.STANDARD
    },
    itemFlags = request.itemFlags,
    splitFat32 = request.splitFat32,
    maxPartBytes = request.maxPartBytes,
    useManifest = request.useManifest,
    installDirectory = request.installDirectory?.trim()?.takeIf { it.isNotEmpty() },
    clampMinSystemVersion = request.clampMinSystemVersion?.trim()?.takeIf { it.isNotEmpty() },
    customHddTargetPath = request.customHddTargetPath?.trim()?.takeIf { it.isNotEmpty() },
    autoSignExecutables = request.autoSignExecutables,
    fileOverrides = request.fileOverrides,
)

internal fun buildCatalogEntryId(index: Int, item: ScannedLibraryItem): String {
    val raw = item.contentId.ifBlank { item.titleId.ifBlank { item.fileName.substringBeforeLast('.') } }
    val clean = buildString(raw.length) {
        for (ch in raw) {
            if (ch.isLetterOrDigit() || ch == '_' || ch == '-') append(ch) else append('_')
        }
    }.trim('_').ifEmpty { "pkg" }.take(40)
    return "${clean}_${index + 1}"
}

internal fun buildCatalogEntry(
    id: String,
    item: ScannedLibraryItem,
    sha256: String?,
    hasCover: Boolean,
): CatalogPackageEntry = CatalogPackageEntry(
    id = id,
    fileName = item.fileName,
    title = item.title,
    titleId = item.titleId,
    contentId = item.contentId,
    sizeBytes = item.sizeBytes,
    region = PkgCatalogExporter.inferRegion(item.contentId),
    appVer = item.appVersion.takeIf { it.isNotBlank() },
    homebrewCategory = PkgCatalogExporter.inferHomebrewCategory(item.title, null),
    sha256 = sha256,
    hasCover = hasCover,
)

internal fun writeOutputText(
    localOutDir: File,
    safTreeUri: Uri?,
    fileName: String,
    mimeType: String,
    content: String,
    requireContext: () -> Context,
): String {
    if (safTreeUri != null) {
        val ctx = requireContext()
        val dir = resolveOrCreateSafSubdir(ctx, safTreeUri, "")
        return writeSafTextFile(ctx, dir, fileName, mimeType, content)
    }
    if (!localOutDir.isDirectory && !localOutDir.mkdirs()) {
        throw IOException("Não foi possível criar ${localOutDir.name}.")
    }
    val out = File(localOutDir, fileName)
    out.writeText(content, Charsets.UTF_8)
    return out.absolutePath
}

internal fun detectLocalIpv4Address(): String {
    val candidates = ArrayList<Pair<Int, String>>()
    val ifaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return "127.0.0.1"
    for (iface in Collections.list(ifaces)) {
        if (!runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)) continue
        val name = iface.name.lowercase()
        val ifaceScore = when {
            name.startsWith("wlan") -> 0
            name.startsWith("eth") -> 1
            name.startsWith("ap") || name.startsWith("swlan") -> 2
            else -> 3
        }
        for (addr in Collections.list(iface.inetAddresses)) {
            if (addr !is Inet4Address || addr.isLoopbackAddress) continue
            val host = addr.hostAddress ?: continue
            val raw = addr.address
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            val isPrivate = (b0 == 192 && b1 == 168) || b0 == 10 || (b0 == 172 && b1 in 16..31)
            val rank = ifaceScore * 10 + if (isPrivate) 0 else 5
            candidates += rank to host
        }
    }
    return candidates.minByOrNull { it.first }?.second ?: "127.0.0.1"
}

private val GUIDED_SFO_KEYS = setOf(
    "TITLE", "TITLE_ID", "CATEGORY", "APP_VER", "VERSION", "PARENTAL_LEVEL", "CONTENT_ID", "ATTRIBUTE",
    "RESOLUTION", "SOUND_FORMAT", "BOOTABLE",
)

internal fun parseCommandArgumentsImpl(raw: String): List<String> {
    if (raw.isBlank()) return emptyList()
    val out = ArrayList<String>()
    val cur = StringBuilder()
    var inQuotes = false
    for (ch in raw) {
        when {
            ch == '"' -> inQuotes = !inQuotes
            ch.isWhitespace() && !inQuotes -> {
                if (cur.isNotEmpty()) {
                    out += cur.toString()
                    cur.setLength(0)
                }
            }
            else -> cur.append(ch)
        }
    }
    if (cur.isNotEmpty()) out += cur.toString()
    return out
}

internal fun titleIdFromContentIdImpl(contentId: String): String =
    if (contentId.length >= 16 && contentId[6] == '-') contentId.substring(7, 16) else ""

internal fun defaultJoinDestinationImpl(part: File): File {
    val name = part.name
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0 && StorageAccessManager.isSplitPartName(name)) name.substring(0, dot) else name
    return File(part.absoluteFile.parentFile, if (base == name) "$name.joined" else base)
}

internal fun mapSummaryImpl(
    inspection: PkgInspection,
    fileName: String,
    filePath: String,
    partCount: Int = inspection.partCount,
): PkgSummaryUi {
    val sfo = inspection.sfo
    val contentId = inspection.header.contentId
    val isCustom = inspection.isCustomPath
    val entries = inspection.items.map { item ->
        val path = runCatching { item.path }.getOrDefault(item.rawName)
        PkgTreeNodeUi(
            path = path,
            name = path.substringAfterLast('/'),
            isDirectory = item.isDirectory,
            sizeBytes = item.size,
            flagsHex = String.format(Locale.ROOT, "0x%08X", item.entry.flags),
        )
    }
    return PkgSummaryUi(
        id = filePath,
        fileName = fileName,
        filePath = filePath,
        title = sfo?.title?.takeIf { it.isNotBlank() } ?: contentId.ifBlank { fileName },
        titleId = sfo?.titleId?.takeIf { it.isNotBlank() } ?: titleIdFromContentIdImpl(contentId),
        contentId = contentId,
        categoryLabel = if (isCustom && sfo == null) PkgPackProfile.CUSTOM_HDD_PATH.title else SfoCatalog.categoryLabel(sfo?.category),
        appVersion = sfo?.appVer ?: sfo?.version ?: "",
        outputMode = if (inspection.header.isRetail) PkgOutputMode.FINALIZED_HAN else PkgOutputMode.DEBUG_STANDARD,
        packProfile = if (isCustom) PkgPackProfile.CUSTOM_HDD_PATH else PkgPackProfile.STANDARD_APP,
        totalSizeBytes = inspection.sourceSize,
        itemCount = inspection.items.size,
        isMultiPartFat32 = partCount > 1,
        fat32PartsCount = partCount.coerceAtLeast(1),
        hasRepackManifest = false,
        entries = entries,
    )
}

internal fun toSfoFieldsImpl(doc: SfoDocument): List<SfoFieldUi> = doc.entries.map { e ->
    SfoFieldUi(
        key = e.key,
        friendlyLabel = SfoCatalog.keyLabel(e.key),
        value = e.stringValue ?: e.intValue?.toString() ?: "",
        type = when (e.format) {
            SfoFormat.INT32 -> SfoValueType.INT32
            SfoFormat.UTF8_SPECIAL -> SfoValueType.UTF8_SPECIAL
            else -> SfoValueType.UTF8
        },
        maxLength = e.maxLength,
        isGuided = e.key in GUIDED_SFO_KEYS || e.key.startsWith("TITLE"),
    )
}

/** Aplica os campos editados ao documento, preservando o espaço reservado de cada chave e removendo chaves excluídas. */
internal fun applySfoFieldsImpl(doc: SfoDocument, fields: List<SfoFieldUi>): SfoDocument {
    val keptKeys = fields.map { it.key }.toSet()
    val base = SfoDocument(doc.entries.filter { it.key in keptKeys }, doc.formatVersion)
    return fields.fold(base) { acc, f ->
        when (f.type) {
            SfoValueType.INT32 -> {
                val v = f.value.trim().let { s ->
                    if (s.startsWith("0x", ignoreCase = true)) s.substring(2).toLong(16).toInt() else s.toLong().toInt()
                }
                acc.withInt(f.key, v)
            }
            SfoValueType.UTF8_SPECIAL -> {
                val bytes = f.value.toByteArray(Charsets.UTF_8)
                acc.with(SfoEntry(f.key, SfoFormat.UTF8_SPECIAL, bytes, maxOf(bytes.size, acc[f.key]?.maxLength ?: 0)))
            }
            SfoValueType.UTF8 -> acc.withString(f.key, f.value)
        }
    }
}
