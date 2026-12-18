package dev.celldroid.pkgkit

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.Fat32Splitter
import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.HardwareStateProvider
import dev.celldroid.core.service.JvmHardwareStateProvider
import dev.celldroid.core.service.MergeOptions
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PackResult
import dev.celldroid.core.service.PkgBatchListener
import dev.celldroid.core.service.PkgBatchPackTask
import dev.celldroid.core.service.PkgBatchProcessor
import dev.celldroid.core.service.PkgBatchProgress
import dev.celldroid.core.service.PkgBatchReport
import dev.celldroid.core.service.PkgBatchResignTask
import dev.celldroid.core.service.PkgBatchVerifyTask
import dev.celldroid.core.service.PkgDiff
import dev.celldroid.core.service.PkgDiffReport
import dev.celldroid.core.service.PkgExecutionProfile
import dev.celldroid.core.service.PkgInspection
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgMergePlan
import dev.celldroid.core.service.PkgMergeResult
import dev.celldroid.core.service.PkgMerger
import dev.celldroid.core.service.PkgPackPlan
import dev.celldroid.core.service.PkgPackPlanner
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgPatcher
import dev.celldroid.core.service.PkgPerformanceGovernor
import dev.celldroid.core.service.PkgResigner
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerificationReport
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.ResignResult
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.UnpackResult
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoFiles
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriteResult
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.kit.crypto.NativeCryptoEngine
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Fachada do PKG Studio para outros apps (ex.: o app do webMAN MOD): criar, inspecionar,
 * verificar, extrair, converter, aplicar patch e comparar Pacotes PKG, com corrotinas.
 *
 * Toda operação roda em [ioDispatcher]. Cancelar a corrotina (ou o coletor do `Flow`) cancela a
 * operação de forma cooperativa: os arquivos parciais são removidos antes de a
 * [CancellationException] ser relançada. Instâncias são seguras para uso concorrente (cada
 * chamada cria seus próprios serviços); o motor de criptografia é compartilhado e sem estado.
 */
class PkgKit(
    val config: PkgKitConfig = PkgKitConfig(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val hardwareStateProvider: HardwareStateProvider = JvmHardwareStateProvider,
    private val engineFactory: (Int) -> PkgCryptoEngine = defaultEngineFactory,
) {
    /** Motor resolvido sob demanda (a biblioteca nativa só é carregada no primeiro uso). */
    val engine: PkgCryptoEngine by lazy {
        if (config.preferNativeCrypto) engineFactory(config.threads) else JvmPkgCryptoEngine()
    }

    val performanceGovernor: PkgPerformanceGovernor = PkgPerformanceGovernor(
        policy = config.performancePolicy,
        threadCeiling = config.threads,
        hardwareProvider = hardwareStateProvider,
    )

    fun lastExecutionProfile(): PkgExecutionProfile? = performanceGovernor.lastProfile

    // ------------------------------------------------------------------ Motor

    fun engineInfo(): PkgKitEngineInfo {
        val e = engine
        val isNative = e is NativeCryptoEngine
        val threads = if (isNative) config.threads else 1
        val label = buildString {
            append(e.engineName)
            if (isNative) append(" · ").append(threads).append(if (threads == 1) " thread" else " threads")
        }
        return PkgKitEngineInfo(e.engineName, isNative, e.hardwareAcceleration, threads, label)
    }

    // ------------------------------------------------------------------ Planejamento (dry-run)

    suspend fun planFolder(sourceDir: File, options: PackOptions = PackOptions()): PkgPackPlan =
        withContext(ioDispatcher) { PkgPackPlanner.planFolder(sourceDir, options) }

    suspend fun planEntries(entries: List<PkgVirtualEntry>, options: PackOptions = PackOptions()): PkgPackPlan =
        withContext(ioDispatcher) { PkgPackPlanner.planEntries(entries, options) }

    /** Estimativa exata de uma receita, sem escrever nada. */
    suspend fun planPreset(preset: PkgKitPreset): PkgPackPlan = withContext(ioDispatcher) {
        when (val r = resolvePreset(preset)) {
            is ResolvedPreset.Folder -> PkgPackPlanner.planFolder(r.sourceDir, r.options)
            is ResolvedPreset.Entries -> PkgPackPlanner.planEntries(r.entries, r.options)
        }
    }

    // ------------------------------------------------------------------ Empacotamento

    suspend fun packFolder(
        sourceDir: File,
        outputFile: File,
        options: PackOptions = PackOptions(),
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): PackResult = cancellable(onProgress) { listener, token ->
        PkgPacker(engine, config.chunkSize, governor = performanceGovernor).pack(sourceDir, outputFile, options, listener, token)
    }

    fun packFolderFlow(sourceDir: File, outputFile: File, options: PackOptions = PackOptions()): Flow<PkgKitEvent<PackResult>> =
        eventFlow { packFolder(sourceDir, outputFile, options, it) }

    suspend fun packEntries(
        entries: List<PkgVirtualEntry>,
        outputFile: File,
        options: PackOptions = PackOptions(),
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): PackResult = cancellable(onProgress) { listener, token ->
        PkgPacker(engine, config.chunkSize, governor = performanceGovernor).packEntries(entries, outputFile, options, listener, token)
    }

    fun packEntriesFlow(
        entries: List<PkgVirtualEntry>,
        outputFile: File,
        options: PackOptions = PackOptions(),
    ): Flow<PkgKitEvent<PackResult>> = eventFlow { packEntries(entries, outputFile, options, it) }

    suspend fun packPreset(
        preset: PkgKitPreset,
        outputFile: File,
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): PackResult = when (val r = withContext(ioDispatcher) { resolvePreset(preset) }) {
        is ResolvedPreset.Folder -> packFolder(r.sourceDir, outputFile, r.options, onProgress)
        is ResolvedPreset.Entries -> packEntries(r.entries, outputFile, r.options, onProgress)
    }

    fun packPresetFlow(preset: PkgKitPreset, outputFile: File): Flow<PkgKitEvent<PackResult>> =
        eventFlow { packPreset(preset, outputFile, it) }

    // ------------------------------------------------------------------ Patch

    /**
     * Substitui/injeta ([replacements]) e remove ([removals]) caminhos de um pacote existente em
     * streaming, sem extraí-lo. [mode] nulo mantém o modo do original.
     */
    suspend fun patchPackage(
        sourceFile: File,
        outputFile: File,
        replacements: List<PkgVirtualEntry> = emptyList(),
        removals: Set<String> = emptySet(),
        mode: PkgKitMode? = null,
        splitFat32: Boolean = false,
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): PackResult = cancellable(onProgress) { listener, token ->
        PkgPatcher(engine, config.chunkSize, governor = performanceGovernor).patch(
            sourceFile, outputFile, replacements, removals, mode?.finalized, splitFat32,
            PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE, listener, token,
        )
    }

    fun patchPackageFlow(
        sourceFile: File,
        outputFile: File,
        replacements: List<PkgVirtualEntry> = emptyList(),
        removals: Set<String> = emptySet(),
        mode: PkgKitMode? = null,
        splitFat32: Boolean = false,
    ): Flow<PkgKitEvent<PackResult>> =
        eventFlow { patchPackage(sourceFile, outputFile, replacements, removals, mode, splitFat32, it) }

    // ------------------------------------------------------------------ Leitura, verificação, extração

    /** Inspeção O(1): cabeçalho, metadados, itens, `PARAM.SFO`, `ICON0.PNG` e `PIC1.PNG`. */
    suspend fun inspect(file: File): PkgInspection = withContext(ioDispatcher) { PkgInspector(engine).inspect(file) }

    suspend fun verify(
        file: File,
        verifyHanSignature: Boolean = true,
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): PkgVerificationReport = cancellable(onProgress) { listener, token ->
        PkgVerifier(engine, config.chunkSize, governor = performanceGovernor).verify(file, verifyHanSignature, listener, token)
    }

    /** Comparação estrutural O(1) (cabeçalho, itens e `PARAM.SFO`). */
    suspend fun diff(pkgA: File, pkgB: File): PkgDiffReport = withContext(ioDispatcher) { PkgDiff.compare(pkgA, pkgB, engine) }

    suspend fun planMerge(
        sourcePackages: List<File>,
        options: MergeOptions = MergeOptions(),
    ): PkgMergePlan = withContext(ioDispatcher) {
        PkgMerger(engine, config.chunkSize, governor = performanceGovernor).planMerge(sourcePackages, options)
    }

    suspend fun mergePackages(
        sourcePackages: List<File>,
        outputFile: File,
        options: MergeOptions = MergeOptions(),
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): PkgMergeResult = cancellable(onProgress) { listener, token ->
        PkgMerger(engine, config.chunkSize, governor = performanceGovernor).merge(
            sourcePackages = sourcePackages,
            outputFile = outputFile,
            options = options,
            listener = listener,
            cancellation = token,
        )
    }

    fun mergePackagesFlow(
        sourcePackages: List<File>,
        outputFile: File,
        options: MergeOptions = MergeOptions(),
    ): Flow<PkgKitEvent<PkgMergeResult>> =
        eventFlow { mergePackages(sourcePackages, outputFile, options, it) }

    suspend fun unpack(
        file: File,
        outDir: File,
        selectedPaths: Set<String>? = null,
        writeManifest: Boolean = true,
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): UnpackResult = cancellable(onProgress) { listener, token ->
        PkgUnpacker(engine, config.chunkSize, governor = performanceGovernor).unpack(file, outDir, selectedPaths, writeManifest, listener, token)
    }

    /** Converte entre Modo Padrão e Modo Finalizado sem extrair os itens. */
    suspend fun resign(
        sourceFile: File,
        outputFile: File,
        mode: PkgKitMode,
        splitFat32: Boolean = false,
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): ResignResult = cancellable(onProgress) { listener, token ->
        PkgResigner(engine, config.chunkSize, governor = performanceGovernor).resign(
            sourceFile, outputFile, mode.finalized, splitFat32, PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE, listener, token,
        )
    }

    suspend fun splitFat32(
        source: File,
        outputBase: File = source,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): List<File> = cancellable(onProgress) { listener, token ->
        Fat32Splitter.splitFile(source, outputBase, maxPartBytes, listener, token)
    }

    suspend fun joinFat32(
        parts: List<File>,
        destination: File,
        onProgress: ((PkgKitProgress) -> Unit)? = null,
    ): File = cancellable(onProgress) { listener, token ->
        Fat32Splitter.joinParts(parts, destination, listener, token)
    }

    // ------------------------------------------------------------------ Lote

    suspend fun batchPack(
        tasks: List<PkgBatchPackTask>,
        stopOnError: Boolean = false,
        onProgress: ((PkgBatchProgress) -> Unit)? = null,
    ): PkgBatchReport<PackResult> = cancellableBatch { token ->
        PkgBatchProcessor(engine, config.chunkSize, governor = performanceGovernor).batchPack(tasks, stopOnError, onProgress?.let { cb -> PkgBatchListener { p -> cb(p) } }, token)
    }

    suspend fun batchResign(
        tasks: List<PkgBatchResignTask>,
        stopOnError: Boolean = false,
        onProgress: ((PkgBatchProgress) -> Unit)? = null,
    ): PkgBatchReport<ResignResult> = cancellableBatch { token ->
        PkgBatchProcessor(engine, config.chunkSize, governor = performanceGovernor).batchResign(tasks, stopOnError, onProgress?.let { cb -> PkgBatchListener { p -> cb(p) } }, token)
    }

    suspend fun batchVerify(
        tasks: List<PkgBatchVerifyTask>,
        stopOnError: Boolean = false,
        onProgress: ((PkgBatchProgress) -> Unit)? = null,
    ): PkgBatchReport<PkgVerificationReport> = cancellableBatch { token ->
        PkgBatchProcessor(engine, config.chunkSize, governor = performanceGovernor).batchVerify(tasks, stopOnError, onProgress?.let { cb -> PkgBatchListener { p -> cb(p) } }, token)
    }

    // ------------------------------------------------------------------ PARAM.SFO e Content ID

    suspend fun readSfo(file: File): SfoDocument = withContext(ioDispatcher) { SfoFiles.read(file) }

    suspend fun writeSfoAtomic(file: File, document: SfoDocument, backup: Boolean = true): SfoWriteResult =
        withContext(ioDispatcher) { SfoFiles.writeAtomic(file, document, backup) }

    fun createHomebrewSfo(
        title: String,
        titleId: String,
        appVer: String = "01.00",
        version: String = "01.00",
        category: String = "HG",
    ): SfoDocument = SfoTemplateFactory.homebrewApp(title, titleId, appVer, version, category)

    fun generateContentId(
        titleId: String,
        label: String = "",
        servicePrefix: String = ContentIdGenerator.DEFAULT_SERVICE_PREFIX,
        versionCode: String = "00",
    ): String = ContentIdGenerator.generate(titleId, label, servicePrefix, versionCode)

    fun validateContentId(contentId: String?): Boolean = ContentIdGenerator.isValid(contentId)

    // ------------------------------------------------------------------ Receitas

    internal sealed class ResolvedPreset {
        class Folder(val sourceDir: File, val options: PackOptions) : ResolvedPreset()
        class Entries(val entries: List<PkgVirtualEntry>, val options: PackOptions) : ResolvedPreset()
    }

    internal fun resolvePreset(preset: PkgKitPreset): ResolvedPreset = when (preset) {
        is PkgKitPreset.StandardHomebrew -> {
            val titleId = ContentIdGenerator.sanitizeTitleId(preset.titleId)
            val contentId = preset.contentId ?: ContentIdGenerator.generate(titleId)
            val hasSfo = preset.extraFiles.any { runCatching { PkgVirtualEntry.normalizePath(it.path) }.getOrNull() == SFO }
            val entries = buildList<PkgVirtualEntry> {
                if (!hasSfo) {
                    add(PkgVirtualEntry.FromBytes(SFO, SfoWriter.write(SfoTemplateFactory.homebrewApp(preset.title, titleId, preset.appVer))))
                }
                preset.icon0?.let { add(PkgVirtualEntry.FromFile("ICON0.PNG", it)) }
                preset.pic1?.let { add(PkgVirtualEntry.FromFile("PIC1.PNG", it)) }
                addAll(preset.extraFiles)
            }
            ResolvedPreset.Entries(
                entries,
                PackOptions(
                    contentId = contentId,
                    finalized = preset.mode.finalized,
                    profile = FolderProfile.STANDARD,
                    splitFat32 = preset.splitFat32,
                ),
            )
        }
        is PkgKitPreset.CustomHddPath -> ResolvedPreset.Entries(
            preset.entries,
            PackOptions(
                contentId = preset.contentId,
                finalized = preset.mode.finalized,
                profile = FolderProfile.CUSTOM_PATH,
                splitFat32 = preset.splitFat32,
            ),
        )
        is PkgKitPreset.ThemeInstaller -> {
            val subdir = PkgVirtualEntry.normalizePath(preset.targetSubdir)
            require(subdir == HDD_ROOT || subdir.startsWith("$HDD_ROOT/")) { "O destino do tema deve ficar dentro de $HDD_ROOT/" }
            require(preset.themeFiles.isNotEmpty()) { "Nenhum arquivo de tema informado" }
            ResolvedPreset.Entries(
                preset.themeFiles.map { PkgVirtualEntry.FromFile("$subdir/${it.name}", it) },
                PackOptions(contentId = preset.contentId, finalized = preset.mode.finalized, profile = FolderProfile.CUSTOM_PATH),
            )
        }
        is PkgKitPreset.FolderRepack -> ResolvedPreset.Folder(
            preset.sourceDir,
            PackOptions(
                contentId = preset.contentIdOverride,
                finalized = preset.modeOverride?.finalized,
                splitFat32 = preset.splitFat32,
            ),
        )
    }

    // ------------------------------------------------------------------ Cancelamento e Flow

    /**
     * Executa [block] em [ioDispatcher] vinculando o `Job` da corrotina a um
     * [AtomicCancellationToken]: ao cancelar, o serviço para no próximo ponto de checagem, remove
     * as saídas parciais e a [CancellationException] é relançada.
     */
    @OptIn(InternalCoroutinesApi::class)
    private suspend fun <T> cancellable(
        onProgress: ((PkgKitProgress) -> Unit)?,
        block: (TaskProgressListener?, CancellationToken) -> T,
    ): T = withContext(ioDispatcher) {
        val token = AtomicCancellationToken()
        val job = currentCoroutineContext()[Job]
        // onCancelling = true: dispara já no início do cancelamento (o bloco ainda está rodando).
        val handle = job?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { token.cancel() }
        val listener = onProgress?.let { cb -> TaskProgressListener { cb(PkgKitProgress.from(it)) } }
        try {
            block(listener, token)
        } catch (e: TaskCancelledException) {
            throw CancellationException(e.message ?: "Operação cancelada").apply { initCause(e) }
        } finally {
            handle?.dispose()
        }
    }

    private suspend fun <R> cancellableBatch(block: (CancellationToken) -> PkgBatchReport<R>): PkgBatchReport<R> {
        val report = cancellable(null) { _, token -> block(token) }
        if (report.cancelled && !currentCoroutineContext().isActive) throw CancellationException("Lote cancelado")
        return report
    }

    /**
     * Converte uma operação `suspend` em `Flow` de [PkgKitEvent]. O progresso nunca bloqueia o
     * trabalho (eventos antigos são descartados se o coletor atrasar; o resultado final é sempre
     * entregue). Cancelar a coleta cancela a operação.
     */
    private fun <T> eventFlow(op: suspend (onProgress: (PkgKitProgress) -> Unit) -> T): Flow<PkgKitEvent<T>> = channelFlow<PkgKitEvent<T>> {
        val result: PkgKitEvent<T> = try {
            PkgKitEvent.Completed(op { p -> trySend(PkgKitEvent.Progress(p)) })
        } catch (e: CancellationException) {
            if (!isActive) throw e
            PkgKitEvent.Cancelled
        } catch (t: Throwable) {
            PkgKitEvent.Failed(t)
        }
        send(result)
    }.buffer(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    companion object {
        private const val SFO = "PARAM.SFO"
        private const val HDD_ROOT = "dev_hdd0"

        /** Motor nativo C11 (com aceleração por hardware quando disponível) ou, sem ele, o motor JVM. */
        val defaultEngineFactory: (Int) -> PkgCryptoEngine = { threads ->
            NativeCryptoEngine.createOrNull(threads) ?: JvmPkgCryptoEngine()
        }
    }
}
