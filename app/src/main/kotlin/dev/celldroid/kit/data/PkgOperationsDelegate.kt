package dev.celldroid.kit.data

import android.content.Intent
import android.net.Uri
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgSummaryUi
import dev.celldroid.kit.storage.FileDescriptorByteSource
import dev.celldroid.kit.storage.SafExtractionTarget
import dev.celldroid.kit.storage.SafFat32SplitOutputSink
import dev.celldroid.kit.storage.SafOutputSink
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.SafSplitStyle
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.core.crypto.FileDigestResult
import dev.celldroid.core.crypto.FileHashCalculator
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.format.PkgContentClassifier
import dev.celldroid.core.format.PkgLicenseRequirement
import dev.celldroid.core.io.CompositeByteSource
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.Fat32Splitter
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.license.EdatContentPkgPlanner
import dev.celldroid.core.license.ExdataPkgPlanner
import dev.celldroid.core.license.LicensePkgMode
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.FolderValidationResult
import dev.celldroid.core.project.FolderValidator
import dev.celldroid.core.project.PkgFolderMetadataInferrer
import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.self.SelfInspector
import dev.celldroid.core.service.MergeOptions
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PackResult
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgBatchListener
import dev.celldroid.core.service.PkgBatchProcessor
import dev.celldroid.core.service.PkgBatchReport
import dev.celldroid.core.service.PkgBatchResignTask
import dev.celldroid.core.service.PkgBatchUnpackTask
import dev.celldroid.core.service.PkgBatchVerifyTask
import dev.celldroid.core.service.PkgCompatibilityAudit
import dev.celldroid.core.service.PkgCompatibilityAuditor
import dev.celldroid.core.service.PkgDiff
import dev.celldroid.core.service.PkgDiffReport
import dev.celldroid.core.service.PkgExecutionProfile
import dev.celldroid.core.service.PkgInspection
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgMergePlan
import dev.celldroid.core.service.PkgMergeResult
import dev.celldroid.core.service.PkgMerger
import dev.celldroid.core.service.PkgMultiPartPackResult
import dev.celldroid.core.service.PkgMultiPartPacker
import dev.celldroid.core.service.PkgPackPlan
import dev.celldroid.core.service.PkgPackPlanner
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgPatcher
import dev.celldroid.core.service.PkgResigner
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerificationReport
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.PkgWorkloadStats
import dev.celldroid.core.service.ResignResult
import dev.celldroid.core.service.TargetUnpackResult
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.service.UnpackFolderNaming
import dev.celldroid.core.service.UnpackPreset
import dev.celldroid.core.service.UnpackResult
import dev.celldroid.core.sfo.SfoCatalog
import dev.celldroid.core.sfo.SfoPatchTransforms
import dev.celldroid.kit.R
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.storage.PkgStudioSubdir
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

/** O núcleo valida a origem antes da primeira reserva ou escrita. Uma falha anterior não toca no destino. */
internal class DeferredOutputSink(sinkFactory: () -> ChunkedOutputSink) : ChunkedOutputSink {
    private val pending = lazy(sinkFactory)
    private val sink get() = pending.value
    private val opened get() = if (pending.isInitialized()) sink else null
    override val bytesWritten get() = opened?.bytesWritten ?: 0L
    override val writtenFiles get() = opened?.writtenFiles.orEmpty()
    override val writtenLabels get() = opened?.writtenLabels.orEmpty()
    override val outputDescription get() = opened?.outputDescription.orEmpty()
    override fun preallocate(expectedBytes: Long) = sink.preallocate(expectedBytes)
    override fun write(data: ByteArray, offset: Int, length: Int) = sink.write(data, offset, length)
    override fun writeDirect(buffer: ByteBuffer) = sink.writeDirect(buffer)
    override fun seekAndPatch(offset: Long, data: ByteArray) = sink.seekAndPatch(offset, data)
    override fun close() { opened?.close() }
    override fun deleteAllOutputs() { opened?.deleteAllOutputs() }
}

internal inline fun <T> openAllSourcesSafely(
    parts: List<T>,
    open: (T) -> Pair<String, SeekableByteSource>,
): List<Pair<String, SeekableByteSource>> {
    val sources = ArrayList<Pair<String, SeekableByteSource>>(parts.size)
    try {
        for (part in parts) sources.add(open(part))
        return sources
    } catch (t: Throwable) {
        sources.forEach { runCatching { it.second.close() } }
        throw t
    }
}

internal class PkgOperationsDelegate(
    private val runtime: WorkspaceRuntime,
    private val sdkLanDelegate: SdkAndLanDelegate,
) {
    private val _inspection = MutableStateFlow<RealPkgInspectionState?>(null)
    val inspection: StateFlow<RealPkgInspectionState?> = _inspection.asStateFlow()

    private val _packageAudit = MutableStateFlow<PkgCompatibilityAudit?>(null)
    val packageAudit: StateFlow<PkgCompatibilityAudit?> = _packageAudit.asStateFlow()

    private val _packageHashes = MutableStateFlow<FileDigestResult?>(null)
    val packageHashes: StateFlow<FileDigestResult?> = _packageHashes.asStateFlow()

    private val _hashesByPath = MutableStateFlow<Map<String, FileDigestResult>>(emptyMap())
    val hashesByPath: StateFlow<Map<String, FileDigestResult>> = _hashesByPath.asStateFlow()

    private val _integrityStates = MutableStateFlow<Map<String, PkgIntegrityState>>(emptyMap())
    val integrityStates: StateFlow<Map<String, PkgIntegrityState>> = _integrityStates.asStateFlow()

    private val _lastVerification = MutableStateFlow<PkgVerificationReport?>(null)
    val lastVerification: StateFlow<PkgVerificationReport?> = _lastVerification.asStateFlow()

    private val _verificationsByPath = MutableStateFlow<Map<String, PkgVerificationReport>>(emptyMap())
    val verificationsByPath: StateFlow<Map<String, PkgVerificationReport>> = _verificationsByPath.asStateFlow()

    private val _folderDraft = MutableStateFlow<PkgFolderDraft?>(null)
    val folderDraft: StateFlow<PkgFolderDraft?> = _folderDraft.asStateFlow()

    private suspend fun <T> runPkgTask(
        title: String,
        detail: String,
        stage: TaskStage,
        totalBytes: Long = 0L,
        outputPath: String = "",
        block: dev.celldroid.kit.service.PkgTaskBlock<T>,
    ): T = runtime.runGovernedTask(
        title = title,
        detail = detail,
        stage = stage,
        totalBytes = totalBytes,
        outputPath = outputPath,
        source = "PKG Studio",
        block = block,
    )

    // ------------------------------------------------------------------ Inspeção

    private fun str(resId: Int, fallback: String, vararg args: Any): String =
        runtime.appContext?.getString(resId, *args) ?: fallback

    private fun safUriLength(uri: Uri): Long {
        val ctx = runtime.appContext ?: return 0L
        return runCatching {
            androidx.documentfile.provider.DocumentFile.fromSingleUri(ctx, uri)?.length()?.takeIf { it > 0L } ?: 0L
        }.getOrDefault(0L)
    }

    suspend fun inspectPackage(file: File): RealPkgInspectionState = withContext(runtime.ioDispatcher) {
        if (!file.exists() && MultiPartPkgSource.discoverParts(file).isEmpty()) {
            throw IOException("Arquivo não encontrado: ${file.name}")
        }
        val (state, audit) = MultiPartPkgSource.openAuto(file).use { source ->
            val built = buildInspectionState(source, file.name, file.absolutePath, localFile = file)
            val audited = buildAuditForSource(built.inspection, source)
            built to audited
        }
        coroutineContext.ensureActive()
        _packageHashes.value = null
        _lastVerification.value = null
        _packageAudit.value = audit
        _inspection.value = state
        recordRecentIfDurable(file.absolutePath)
        state
    }

    suspend fun inspectPackage(
        source: SeekableByteSource,
        displayName: String,
        displayPath: String,
    ): RealPkgInspectionState = withContext(runtime.ioDispatcher) {
        val state = buildInspectionState(source, displayName, displayPath, localFile = null)
        val audited = buildAuditForSource(state.inspection, source)
        coroutineContext.ensureActive()
        _packageHashes.value = null
        _lastVerification.value = null
        _packageAudit.value = audited
        _inspection.value = state
        recordRecentIfDurable(displayPath)
        state
    }

    private suspend fun recordRecentIfDurable(path: String) {
        val local = File(path)
        val durable = if (path.startsWith("content://")) {
            runtime.appContext != null && runtime.storageAccessManager.isUriPersistedForRead(Uri.parse(path))
        } else local.isAbsolute && local.isFile
        if (durable) runtime.preferencesStore.recordRecentPackage(path)
    }

    fun clearInspection() {
        _inspection.value = null
        _packageAudit.value = null
        _packageHashes.value = null
        _lastVerification.value = null
    }

    private fun buildAuditForSource(inspection: PkgInspection, source: SeekableByteSource): PkgCompatibilityAudit {
        val ebootInspection = runCatching {
            val ebootItem = inspection.items.firstOrNull {
                !it.isDirectory && it.path.equals("USRDIR/EBOOT.BIN", ignoreCase = true)
            } ?: return@runCatching null
            PkgArchive.open(source, runtime.engine(), ownsSource = false).use { archive ->
                val prefix = archive.readItemPrefix(ebootItem, SelfInspector.DEFAULT_PREFIX_BYTES)
                SelfInspector.inspect(prefix, ebootItem.size)
            }
        }.getOrNull()
        return PkgCompatibilityAuditor.audit(inspection, ebootInspection)
    }

    private fun buildInspectionState(
        source: SeekableByteSource,
        displayName: String,
        displayPath: String,
        localFile: File?,
    ): RealPkgInspectionState {
        val inspection = PkgInspector(runtime.engine()).inspect(source)
        val partCount = when (source) {
            is MultiPartPkgSource -> source.parts.size
            is CompositeByteSource -> source.parts.size
            else -> inspection.partCount
        }
        val licenseMatch = findLocalMatchingLicense(inspection, localFile)
        return RealPkgInspectionState(
            summary = mapSummaryImpl(inspection, displayName, displayPath, partCount),
            icon0Bytes = inspection.icon0,
            pic1Bytes = inspection.pic1,
            sfo = inspection.sfo,
            inspection = inspection,
            sourcePath = displayPath,
            engineLabel = runtime.cryptoProvider.activeEngineLabel(runtime.threads),
            licenseMatch = licenseMatch,
        )
    }

    private fun findLocalMatchingLicense(inspection: PkgInspection, pkgFile: File?): LocalLicenseMatch {
        val cid = inspection.header.contentId.trim()
        if (cid.isEmpty()) return LocalLicenseMatch(found = false)
        val candidateDirs = buildList<File> {
            pkgFile?.parentFile?.let { parent ->
                add(parent)
                add(File(parent, "exdata"))
            }
            val root = File(runtime.preferencesStore.preferences.value.defaultOutputDir)
            add(CellDroidWorkspaceDirs.pkgStudioSubdir(root, PkgStudioSubdir.LICENSES))
            add(File(CellDroidWorkspaceDirs.pkgStudioDir(root), "exdata"))
        }.distinctBy { dir -> runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath } }

        val targetRap = "$cid.rap"
        val targetRif = "$cid.rif"
        for (dir in candidateDirs) {
            if (!dir.isDirectory) continue
            val hit = dir.listFiles()?.firstOrNull { f ->
                f.isFile && (f.name.equals(targetRap, ignoreCase = true) || f.name.equals(targetRif, ignoreCase = true))
            }
            if (hit != null) {
                return LocalLicenseMatch(
                    found = true,
                    fileName = hit.name,
                    path = hit.absolutePath,
                    kind = hit.extension.uppercase(Locale.ROOT),
                )
            }
        }
        return LocalLicenseMatch(found = false)
    }

    suspend fun auditCurrentPackage(): PkgCompatibilityAudit? = withContext(runtime.ioDispatcher) {
        val state = _inspection.value ?: return@withContext null
        val path = state.sourcePath
        val ebootItem = state.inspection.items.firstOrNull {
            !it.isDirectory && it.path.equals("USRDIR/EBOOT.BIN", ignoreCase = true)
        }
        val ebootInspection = if (ebootItem == null) {
            null
        } else {
            runCatching {
                val isLocal = File(path).isAbsolute
                if (isLocal) {
                    sdkLanDelegate.inspectPkgBinaryEntry(File(path), ebootItem.path)
                } else {
                    val src = openInspectedSource(state)
                    src.use { sdkLanDelegate.inspectPkgBinaryEntry(it, ebootItem.path) }
                }
            }.getOrNull()
        }
        PkgCompatibilityAuditor.audit(state.inspection, ebootInspection).also { _packageAudit.value = it }
    }

    private fun openInspectedSource(state: RealPkgInspectionState): SeekableByteSource {
        val path = state.sourcePath
        if (File(path).isAbsolute) return MultiPartPkgSource.openAuto(File(path))
        val context = runtime.requireContext()
        val uri = Uri.parse(path)
        val sourceTreeUri = SafSourceOpener.sourceTreeUri(context, uri)
        return SafSourceOpener.openSingleOrSplitSource(context, uri, sourceTreeUri, state.summary.fileName).first
    }

    suspend fun computeCurrentPackageHashes(): FileDigestResult {
        val state = _inspection.value ?: throw IOException("Nenhum pacote aberto para calcular hash.")
        val srcPath = state.sourcePath
        return runPkgTask(
            title = str(R.string.task_title_hash, "Calcular SHA-256 / SHA-1"),
            detail = state.summary.fileName,
            stage = TaskStage.VERIFYING,
            totalBytes = state.summary.totalSizeBytes,
            outputPath = srcPath,
        ) { listener, token ->
            val governor = runtime.configuredGovernor()
            governor.applyDirectMemoryBudget(runtime.engine())
            val maxThreads = if (governor.policy == dev.celldroid.core.service.PkgPerformancePolicy.ECO) {
                1
            } else {
                (governor.threadCeiling ?: runtime.threads).coerceAtLeast(1)
            }
            openInspectedSource(state).use { source ->
                val result = FileHashCalculator.compute(source, runtime.engine(), token, listener, state.summary.fileName, maxThreads)
                _hashesByPath.update { it + (srcPath to result) }
                if (_inspection.value?.sourcePath == srcPath) _packageHashes.value = result
                result
            }
        }
    }

    // ------------------------------------------------------------------ Verificação

    suspend fun verifyPackage(file: File, verifyHanSignature: Boolean = true): PkgVerificationReport {
        val key = file.absolutePath
        _integrityStates.update { it + (key to PkgIntegrityState.CHECKING) }
        return try {
            val totalSize = withContext(runtime.ioDispatcher) { runtime.packageSize(file) }
            val report = runPkgTask(
                title = str(R.string.task_title_verify, "Verificar integridade"),
                detail = file.name,
                stage = TaskStage.VERIFYING,
                totalBytes = totalSize,
                outputPath = key,
            ) { listener, token ->
                PkgVerifier(runtime.engine(), governor = runtime.configuredGovernor()).verify(
                    file, verifyHanSignature, listener, token,
                )
            }
            _verificationsByPath.update { it + (key to report) }
            if (_inspection.value?.sourcePath == key) {
                _lastVerification.value = report
            }
            _integrityStates.update {
                it + (key to if (report.isValid) PkgIntegrityState.VALID else PkgIntegrityState.INVALID)
            }
            report
        } catch (t: Throwable) {
            _integrityStates.update { it + (key to PkgIntegrityState.UNCHECKED) }
            throw t
        }
    }

    suspend fun verifyPackageUri(
        docUri: Uri,
        displayName: String,
        treeUri: Uri? = null,
        verifyHanSignature: Boolean = true,
    ): PkgVerificationReport {
        val key = docUri.toString()
        _integrityStates.update { it + (key to PkgIntegrityState.CHECKING) }
        return try {
            val ctx = runtime.requireContext()
            val estBytes = withContext(runtime.ioDispatcher) { safUriLength(docUri) }
            val report = runPkgTask(
                title = str(R.string.task_title_verify, "Verificar integridade"),
                detail = displayName,
                stage = TaskStage.VERIFYING,
                totalBytes = estBytes,
                outputPath = key,
            ) { listener, token ->
                SafSourceOpener.openSingleOrSplitSource(ctx, docUri, treeUri, displayName).first.use { source ->
                    PkgVerifier(runtime.engine(), governor = runtime.configuredGovernor()).verify(
                        source, verifyHanSignature, listener, token,
                    )
                }
            }
            _verificationsByPath.update { it + (key to report) }
            if (_inspection.value?.sourcePath == key) {
                _lastVerification.value = report
            }
            _integrityStates.update {
                it + (key to if (report.isValid) PkgIntegrityState.VALID else PkgIntegrityState.INVALID)
            }
            report
        } catch (t: Throwable) {
            _integrityStates.update { it + (key to PkgIntegrityState.UNCHECKED) }
            throw t
        }
    }

    // ------------------------------------------------------------------ Extração

    suspend fun unpackPackage(
        pkgFile: File,
        outDir: File,
        selectedPaths: Set<String>? = null,
        preset: UnpackPreset = UnpackPreset.ALL,
    ): UnpackResult {
        val writeManifest = runtime.preferencesStore.preferences.value.saveRepackManifest
        val totalSize = withContext(runtime.ioDispatcher) { runtime.packageSize(pkgFile) }
        return runPkgTask(
            title = if (selectedPaths == null && preset == UnpackPreset.ALL) {
                str(R.string.task_title_extract, "Extrair pacote")
            } else {
                str(R.string.task_title_extract_sel, "Extrair seleção")
            },
            detail = pkgFile.name,
            stage = TaskStage.UNPACKING,
            totalBytes = totalSize,
            outputPath = outDir.absolutePath,
        ) { listener, token ->
            PkgArchive.open(pkgFile, runtime.engine()).use { archive ->
                val effectivePaths = selectedPaths ?: PkgUnpacker.filterPathsForPreset(archive.items, preset)?.also {
                    if (it.isEmpty()) throw IOException("Nenhum arquivo correspondente ao filtro selecionado neste PKG.")
                }
                val required = archive.items
                    .filter { !it.isDirectory }
                    .filter { item -> effectivePaths == null || effectivePaths.any { s -> matchesSelection(item.path, item.rawName, s) } }
                    .sumOf { it.size }
                runtime.ensureFreeSpace(outDir, required)
                PkgUnpacker(runtime.engine(), governor = runtime.configuredGovernor()).unpack(
                    archive, outDir, effectivePaths, writeManifest, listener, token,
                )
            }
        }
    }

    suspend fun unpackPackageFileToSafTree(
        pkgFile: File,
        targetTreeUri: Uri,
        folderName: String,
        selectedPaths: Set<String>? = null,
        preset: UnpackPreset = UnpackPreset.ALL,
    ): TargetUnpackResult {
        val ctx = runtime.requireContext()
        val writeManifest = runtime.preferencesStore.preferences.value.saveRepackManifest
        val totalSize = withContext(runtime.ioDispatcher) { runtime.packageSize(pkgFile) }
        return runPkgTask(
            title = str(R.string.task_title_extract, "Extrair pacote"),
            detail = pkgFile.name,
            stage = TaskStage.UNPACKING,
            totalBytes = totalSize,
            outputPath = folderName,
        ) { listener, token ->
            PkgArchive.open(pkgFile, runtime.engine()).use { archive ->
                val effectivePaths = selectedPaths ?: PkgUnpacker.filterPathsForPreset(archive.items, preset)?.also {
                    if (it.isEmpty()) throw IOException("Nenhum arquivo correspondente ao filtro selecionado neste PKG.")
                }
                val target = SafExtractionTarget(ctx, targetTreeUri, folderName)
                PkgUnpacker(runtime.engine(), governor = runtime.configuredGovernor()).unpackToTarget(
                    archive, target, effectivePaths, writeManifest, listener, token,
                )
            }
        }
    }

    suspend fun unpackPackageUriToSafTree(
        docUri: Uri,
        displayName: String,
        targetTreeUri: Uri,
        folderName: String,
        selectedPaths: Set<String>? = null,
        sourceTreeUri: Uri? = null,
        preset: UnpackPreset = UnpackPreset.ALL,
    ): TargetUnpackResult {
        val ctx = runtime.requireContext()
        val writeManifest = runtime.preferencesStore.preferences.value.saveRepackManifest
        val estBytes = withContext(runtime.ioDispatcher) { safUriLength(docUri) }
        return runPkgTask(
            title = str(R.string.task_title_extract, "Extrair pacote"),
            detail = displayName,
            stage = TaskStage.UNPACKING,
            totalBytes = estBytes,
            outputPath = folderName,
        ) { listener, token ->
            SafSourceOpener.openSingleOrSplitSource(ctx, docUri, sourceTreeUri, displayName).first.use { source ->
                PkgArchive.open(source, runtime.engine(), ownsSource = false).use { archive ->
                    val effectivePaths = selectedPaths ?: PkgUnpacker.filterPathsForPreset(archive.items, preset)?.also {
                        if (it.isEmpty()) throw IOException("Nenhum arquivo correspondente ao filtro selecionado neste PKG.")
                    }
                    val target = SafExtractionTarget(ctx, targetTreeUri, folderName)
                    PkgUnpacker(runtime.engine(), governor = runtime.configuredGovernor()).unpackToTarget(
                        archive, target, effectivePaths, writeManifest, listener, token,
                    )
                }
            }
        }
    }

    private fun matchesSelection(path: String, rawName: String, selection: String): Boolean {
        val s = selection.trim('/')
        return rawName == selection || path == s || path.startsWith("$s/")
    }

    // ------------------------------------------------------------------ Empacotamento e Conversão

    suspend fun loadFolderDraft(sourceDir: File): PkgFolderDraft = withContext(runtime.ioDispatcher) {
        val manifest = RepackManifest.readFrom(sourceDir)
        val profile = if (manifest?.isCustomPath == true) FolderProfile.CUSTOM_PATH else FolderValidator.detectProfile(sourceDir)
        val validation = FolderValidator.validate(sourceDir, profile)
        val sfo = validation.sfo
        val inferred = runCatching { PkgFolderMetadataInferrer.infer(sourceDir, sfo, manifest) }.getOrNull()
        val isCustom = profile == FolderProfile.CUSTOM_PATH
        val contentId = manifest?.contentId?.takeIf { it.isNotBlank() }
            ?: sfo?.getString("CONTENT_ID")?.takeIf { it.isNotBlank() }
            ?: if (isCustom) dev.celldroid.kit.model.ContentIdValidator.CUSTOM_PATH_DEFAULT_CONTENT_ID else inferred?.contentId
        val titleId = sfo?.titleId?.takeIf { it.isNotBlank() }
            ?: inferred?.titleId?.takeIf { it.isNotBlank() }
            ?: contentId?.let(::titleIdFromContentIdImpl).orEmpty()
        runtime.loadTelemetry()
        var workload: PkgWorkloadStats? = null
        val plan = PkgPackPlanner.planFolder(sourceDir, PackOptions(
            contentId = contentId,
            profile = profile,
            validation = validation,
            installDirectory = inferred?.installDirectory,
        )) { workload = it }
        val draft = PkgFolderDraft(
            sourceDir = sourceDir,
            folderProfile = profile,
            packProfile = if (isCustom) PkgPackProfile.CUSTOM_HDD_PATH else PkgPackProfile.STANDARD_APP,
            validation = validation,
            manifest = manifest,
            sfo = sfo,
            suggestedContentId = contentId,
            title = sfo?.title?.takeIf { it.isNotBlank() } ?: inferred?.title ?: sourceDir.name,
            titleId = titleId,
            appVersion = sfo?.appVer ?: sfo?.version ?: "",
            categoryLabel = if (isCustom) PkgPackProfile.CUSTOM_HDD_PATH.title else SfoCatalog.categoryLabel(sfo?.category),
            suggestedOutputMode = when {
                manifest != null -> if (manifest.isFinalized) PkgOutputMode.FINALIZED_HAN else PkgOutputMode.DEBUG_STANDARD
                inferred?.contentProfile?.prefersFinalized == true -> PkgOutputMode.FINALIZED_HAN
                else -> PkgOutputMode.DEBUG_STANDARD
            },
            hasIcon0 = File(sourceDir, "ICON0.PNG").isFile,
            plan = plan,
            workload = workload,
            executionProfile = workload?.let { previewProfile(it, runtime.preferencesStore.preferences.value.defaultOutputDir) },
            inferredMetadata = inferred,
        )
        _folderDraft.value = draft
        draft
    }

    private fun previewProfile(stats: PkgWorkloadStats, outputDir: String): PkgExecutionProfile {
        val shared = stats.isSharedStorage || PkgWorkloadStats.isSharedStoragePath(File(outputDir))
        return runtime.configuredGovernor().preview(stats.copy(isSharedStorage = shared), runtime.engine())
    }

    suspend fun previewPack(
        draft: PkgFolderDraft,
        profile: PkgPackProfile,
        mode: PkgOutputMode,
        outputDir: String,
        splitFat32: Boolean,
    ): Pair<PkgPackPlan?, PkgExecutionProfile?> = withContext(runtime.ioDispatcher) {
        val finalized = mode == PkgOutputMode.FINALIZED_HAN
        var workload = draft.workload
        val plan = if (profile == draft.packProfile) draft.plan else {
            val folderProfile = if (profile == PkgPackProfile.CUSTOM_HDD_PATH) FolderProfile.CUSTOM_PATH else FolderProfile.STANDARD
            workload = null
            PkgPackPlanner.planFolder(draft.sourceDir, PackOptions(
                profile = folderProfile, finalized = finalized, contentId = draft.suggestedContentId,
            )) { workload = it }
        }
        plan?.copy(finalized = finalized) to workload?.let {
            previewProfile(it.copy(finalized = finalized, splitFat32 = splitFat32), outputDir)
        }
    }

    suspend fun packFolder(
        sourceDir: File,
        outputFile: File,
        request: PkgPackRequest = PkgPackRequest(),
    ): PackResult {
        val options = toPackOptions(request)
        val hasCustomTarget = options.profile == FolderProfile.CUSTOM_PATH &&
            !options.customHddTargetPath.isNullOrBlank() &&
            !File(sourceDir, FolderValidator.CUSTOM_ROOT).isDirectory
        val inferred = withContext(runtime.ioDispatcher) {
            if (!hasCustomTarget) runCatching { PkgFolderMetadataInferrer.infer(sourceDir) }.getOrNull() else null
        }
        val finalOptions = options.copy(
            contentType = options.contentType ?: inferred?.contentType,
            packageType = options.packageType ?: inferred?.packageType,
            installDirectory = options.installDirectory ?: inferred?.installDirectory,
        )
        return runPkgTask(
            title = if (finalOptions.finalized == true) {
                str(R.string.task_title_pack_finalized, "Empacotar (Finalizado)")
            } else {
                str(R.string.task_title_pack_standard, "Empacotar (Padrão)")
            },
            detail = sourceDir.name,
            stage = TaskStage.PACKING,
            outputPath = outputFile.absolutePath,
        ) { listener, token ->
            if (hasCustomTarget) {
                PkgPacker(runtime.engine(), governor = runtime.configuredGovernor()).pack(
                    sourceDir, outputFile, finalOptions, listener, token,
                )
            } else {
                val validation = validationForPack(sourceDir, finalOptions)
                runtime.ensureFreeSpace(
                    outputFile.absoluteFile.parentFile ?: outputFile.absoluteFile,
                    validation.totalBytes + PACK_OVERHEAD_BYTES,
                )
                PkgPacker(runtime.engine(), governor = runtime.configuredGovernor()).pack(
                    sourceDir, outputFile, finalOptions.copy(validation = validation), listener, token,
                )
            }
        }
    }

    suspend fun packMultiPartFolder(
        sourceDir: File,
        outputBaseFile: File,
        request: PkgPackRequest = PkgPackRequest(),
        maxPkgBytes: Long = dev.celldroid.core.service.PkgFolderChunkPlanner.DEFAULT_MAX_PKG_BYTES,
    ): PkgMultiPartPackResult {
        val options = toPackOptions(request)
        return runPkgTask(
            title = str(R.string.task_title_pack_multipart, "Criar pacotes divididos FAT32"),
            detail = sourceDir.name,
            stage = TaskStage.PACKING,
            outputPath = outputBaseFile.absolutePath,
        ) { listener, token ->
            val validation = validationForPack(sourceDir, options)
            runtime.ensureFreeSpace(
                outputBaseFile.absoluteFile.parentFile ?: outputBaseFile.absoluteFile,
                validation.totalBytes + PACK_OVERHEAD_BYTES * 2,
            )
            PkgMultiPartPacker(runtime.engine(), governor = runtime.configuredGovernor()).packMultiPart(
                sourceDir = sourceDir,
                outputBaseFile = outputBaseFile,
                options = options,
                maxPkgBytes = maxPkgBytes,
                listener = { bp ->
                    listener.onProgress(
                        TaskProgress(
                            TaskStage.PACKING,
                            (bp.overallFraction * validation.totalBytes.coerceAtLeast(1L)).toLong(),
                            validation.totalBytes.coerceAtLeast(1L),
                            bp.currentLabel,
                            bp.completedTasks,
                            bp.totalTasks,
                        ),
                    )
                },
                cancellation = token,
            )
        }
    }

    suspend fun packAtomicEdatOrLicense(
        files: List<File>,
        outputFile: File,
        kind: AtomicPackageKind,
        finalized: Boolean,
        userId: String = "00000001",
    ): PackResult {
        require(files.isNotEmpty()) { "Selecione ao menos um arquivo." }
        return runPkgTask(
            title = str(R.string.task_title_pack_atomic, "Criar pacote"),
            detail = files.first().name,
            stage = TaskStage.PACKING,
            outputPath = outputFile.absolutePath,
        ) { listener, token ->
            val (entries, options) = when (kind) {
                AtomicPackageKind.AVATAR_EDAT -> {
                    val plan = EdatContentPkgPlanner.planAvatarPkg(files.first(), finalized = finalized)
                    plan.entries to plan.options
                }
                AtomicPackageKind.THEME_EDAT -> {
                    val plan = EdatContentPkgPlanner.planEncryptedThemePkg(files.first(), finalized = finalized)
                    plan.entries to plan.options
                }
                AtomicPackageKind.LICENSE_NATIVE, AtomicPackageKind.LICENSE_CUSTOM_EXDATA -> {
                    val raps = files.filter { it.extension.equals("rap", true) }
                    val rifs = files.filter { it.extension.equals("rif", true) }
                    val actDat = files.firstOrNull { it.name.equals("act.dat", true) }
                    val extras = files.filterNot { it in raps || it in rifs || it == actDat }
                    val mode = if (kind == AtomicPackageKind.LICENSE_NATIVE) {
                        LicensePkgMode.NATIVE_ACTIVE_USER
                    } else {
                        LicensePkgMode.USER_EXDATA_CUSTOM_PATH
                    }
                    val plan = ExdataPkgPlanner.buildExdataEntries(
                        rapFiles = raps,
                        rifFiles = rifs,
                        actDatFile = actDat,
                        extraExdataFiles = extras,
                        userId = userId,
                        mode = mode,
                    )
                    plan.entries to plan.suggestedOptions.copy(finalized = finalized)
                }
            }
            PkgPacker(runtime.engine(), governor = runtime.configuredGovernor()).packEntries(
                entries, outputFile, options, listener, token,
            )
        }
    }

    suspend fun packFolderToSafTree(
        sourceDir: File,
        outputTreeUri: Uri,
        outputName: String,
        request: PkgPackRequest = PkgPackRequest(),
    ): PackResult {
        val ctx = runtime.requireContext()
        val options = toPackOptions(request)
        val hasCustomTarget = options.profile == FolderProfile.CUSTOM_PATH &&
            !options.customHddTargetPath.isNullOrBlank() &&
            !File(sourceDir, FolderValidator.CUSTOM_ROOT).isDirectory
        return runPkgTask(
            title = if (options.finalized == true) {
                str(R.string.task_title_pack_finalized, "Empacotar (Finalizado)")
            } else {
                str(R.string.task_title_pack_standard, "Empacotar (Padrão)")
            },
            detail = sourceDir.name,
            stage = TaskStage.PACKING,
            outputPath = outputName,
        ) { listener, token ->
            val sink = createSafPkgSink(ctx, outputTreeUri, outputName, request.splitFat32, request.maxPartBytes)
            val resolvedOptions = if (hasCustomTarget) {
                options
            } else {
                val validation = validationForPack(sourceDir, options)
                options.copy(validation = validation)
            }
            PkgPacker(runtime.engine(), governor = runtime.configuredGovernor()).packToSink(
                sourceDir, sink, resolvedOptions, listener, token,
            )
        }
    }

    private fun validationForPack(sourceDir: File, options: PackOptions): FolderValidationResult {
        val manifest = if (options.useManifest) RepackManifest.readFrom(sourceDir) else null
        val profile = options.profile
            ?: if (manifest?.isCustomPath == true) FolderProfile.CUSTOM_PATH else FolderValidator.detectProfile(sourceDir)
        // O conteúdo pode ter sido editado após a prévia, inclusive sem alterar o tamanho.
        return FolderValidator.validate(sourceDir, profile)
    }

    suspend fun resignPackage(
        sourceFile: File,
        outputFile: File,
        targetMode: PkgOutputMode,
        splitFat32: Boolean = false,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): ResignResult {
        val finalized = targetMode == PkgOutputMode.FINALIZED_HAN
        val size = withContext(runtime.ioDispatcher) { runtime.packageSize(sourceFile) }
        return runPkgTask(
            title = if (finalized) {
                str(R.string.task_title_convert_finalized, "Converter para Modo Finalizado")
            } else {
                str(R.string.task_title_convert_standard, "Converter para Modo Padrão")
            },
            detail = sourceFile.name,
            stage = TaskStage.SIGNING,
            totalBytes = size,
            outputPath = outputFile.absolutePath,
        ) { listener, token ->
            runtime.ensureFreeSpace(
                outputFile.absoluteFile.parentFile ?: outputFile.absoluteFile,
                size + PACK_OVERHEAD_BYTES,
            )
            PkgResigner(runtime.engine(), governor = runtime.configuredGovernor()).resign(
                sourceFile = sourceFile,
                outputFile = outputFile,
                finalized = finalized,
                splitFat32 = splitFat32,
                maxPartBytes = maxPartBytes,
                listener = listener,
                cancellation = token,
            )
        }
    }

    suspend fun resignPackageFileToSafTree(
        sourceFile: File,
        outputTreeUri: Uri,
        outputName: String,
        targetMode: PkgOutputMode,
        splitFat32: Boolean = false,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): ResignResult {
        val ctx = runtime.requireContext()
        val finalized = targetMode == PkgOutputMode.FINALIZED_HAN
        val size = withContext(runtime.ioDispatcher) { runtime.packageSize(sourceFile) }
        return runPkgTask(
            title = if (finalized) {
                str(R.string.task_title_convert_finalized, "Converter para Finalizado")
            } else {
                str(R.string.task_title_convert_standard, "Converter para Padrão")
            },
            detail = sourceFile.name,
            stage = TaskStage.SIGNING,
            totalBytes = size,
            outputPath = outputName,
        ) { listener, token ->
            PkgArchive.open(sourceFile, runtime.engine()).use { archive ->
                val sink = createSafPkgSink(ctx, outputTreeUri, outputName, splitFat32, maxPartBytes)
                PkgResigner(runtime.engine(), governor = runtime.configuredGovernor()).resign(
                    archive, sink, finalized, splitFat32, isSharedStorage = true, listener = listener, cancellation = token,
                )
            }
        }
    }

    suspend fun resignPackageUriToSafTree(
        docUri: Uri,
        displayName: String,
        outputTreeUri: Uri,
        outputName: String,
        targetMode: PkgOutputMode,
        splitFat32: Boolean = false,
        sourceTreeUri: Uri? = null,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): ResignResult {
        val ctx = runtime.requireContext()
        val finalized = targetMode == PkgOutputMode.FINALIZED_HAN
        val estBytes = withContext(runtime.ioDispatcher) { safUriLength(docUri) }
        return runPkgTask(
            title = if (finalized) {
                str(R.string.task_title_convert_finalized, "Converter para Finalizado")
            } else {
                str(R.string.task_title_convert_standard, "Converter para Padrão")
            },
            detail = displayName,
            stage = TaskStage.SIGNING,
            totalBytes = estBytes,
            outputPath = outputName,
        ) { listener, token ->
            SafSourceOpener.openSingleOrSplitSource(ctx, docUri, sourceTreeUri, displayName).first.use { source ->
                PkgArchive.open(source, runtime.engine(), ownsSource = false).use { archive ->
                    val sink = createSafPkgSink(ctx, outputTreeUri, outputName, splitFat32, maxPartBytes)
                    PkgResigner(runtime.engine(), governor = runtime.configuredGovernor()).resign(
                        archive, sink, finalized, splitFat32, isSharedStorage = true, listener = listener, cancellation = token,
                    )
                }
            }
        }
    }

    private fun createSafPkgSink(
        context: android.content.Context,
        outputTreeUri: Uri,
        outputName: String,
        splitFat32: Boolean,
        maxPartBytes: Long,
    ): ChunkedOutputSink = DeferredOutputSink {
        if (splitFat32) {
            SafFat32SplitOutputSink(context, outputTreeUri, outputName, maxPartBytes, SafSplitStyle.PKG_666XX)
        } else {
            SafOutputSink(context, outputTreeUri, outputName)
        }
    }

    suspend fun patchPackage(
        sourceFile: File,
        outputFile: File,
        replacements: List<PkgVirtualEntry> = emptyList(),
        removals: Set<String> = emptySet(),
    ): PackResult = runPkgTask(
        title = str(R.string.task_title_patch, "Aplicar alterações ao PKG"), detail = sourceFile.name,
        stage = TaskStage.PACKING, outputPath = outputFile.absolutePath,
    ) { listener, token ->
        require(replacements.isNotEmpty() || removals.isNotEmpty()) { "Escolha uma alteração para aplicar." }
        require(sourceFile.canonicalFile != outputFile.canonicalFile) { "Escolha um destino diferente da origem." }
        requireNewOutput(outputFile)
        val patcher = PkgPatcher(runtime.engine(), governor = runtime.configuredGovernor())
        patcher.checkOutputSize = { bytes -> runtime.ensureFreeSpace(outputFile.absoluteFile.parentFile!!, bytes) }
        patcher.patch(sourceFile, outputFile, replacements, removals, listener = listener, cancellation = token)
    }

    private fun requireNewOutput(output: File) {
        require(Files.notExists(output.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "O destino já existe ou está inacessível. Escolha outro nome para ${output.name}."
        }
    }

    suspend fun comparePackages(pkgA: File, pkgB: File): PkgDiffReport = withContext(runtime.ioDispatcher) {
        PkgDiff.compare(pkgA, pkgB, runtime.engine())
    }

    suspend fun comparePackageRefs(
        firstPathOrUri: String,
        secondPathOrUri: String,
        firstTreeUri: Uri? = null,
        secondTreeUri: Uri? = null,
    ): PkgDiffReport = withContext(runtime.ioDispatcher) {
        fun openArchive(ref: String, treeUri: Uri?): PkgArchive {
            if (!ref.startsWith("content://")) {
                return PkgArchive.open(File(ref), runtime.engine())
            }
            val ctx = runtime.requireContext()
            val uri = Uri.parse(ref)
            val name = SafSourceOpener.queryDisplayName(ctx, uri)
            val (src, _) = SafSourceOpener.openSingleOrSplitSource(ctx, uri, treeUri, name)
            return PkgArchive.open(src, runtime.engine(), ownsSource = true)
        }
        openArchive(firstPathOrUri, firstTreeUri).use { a ->
            openArchive(secondPathOrUri, secondTreeUri).use { b ->
                PkgDiff.compare(a, b)
            }
        }
    }

    suspend fun planMergePackages(
        sourcePackages: List<File>,
        options: MergeOptions = MergeOptions(),
    ): PkgMergePlan = withContext(runtime.ioDispatcher) {
        PkgMerger(runtime.engine(), governor = runtime.configuredGovernor()).planMerge(sourcePackages, options)
    }

    suspend fun mergePackages(
        sourcePackages: List<File>,
        outputFile: File,
        options: MergeOptions = MergeOptions(),
    ): PkgMergeResult {
        val totalInputBytes = withContext(runtime.ioDispatcher) {
            sourcePackages.sumOf { runtime.packageSize(it) }
        }
        return runPkgTask(
            title = if (options.finalized) {
                str(R.string.task_title_merge_finalized, "Mesclar pacotes (Finalizado)")
            } else {
                str(R.string.task_title_merge_standard, "Mesclar pacotes (Padrão)")
            },
            detail = "${sourcePackages.size} pacotes → ${outputFile.name}",
            stage = TaskStage.PACKING,
            totalBytes = totalInputBytes,
            outputPath = outputFile.absolutePath,
        ) { listener, token ->
            val merger = PkgMerger(runtime.engine(), governor = runtime.configuredGovernor())
            val plan = merger.planMerge(sourcePackages, options)
            runtime.ensureFreeSpace(
                outputFile.absoluteFile.parentFile ?: outputFile.absoluteFile,
                plan.estimatedTotalSize + PACK_OVERHEAD_BYTES,
            )
            merger.merge(
                sourcePackages = sourcePackages,
                outputFile = outputFile,
                options = options,
                listener = listener,
                cancellation = token,
            )
        }
    }

    suspend fun mergePackagesToSafTree(
        sourcePackages: List<File>,
        outputTreeUri: Uri,
        outputName: String,
        options: MergeOptions = MergeOptions(),
    ): PkgMergeResult {
        val ctx = runtime.requireContext()
        val totalInputBytes = withContext(runtime.ioDispatcher) {
            sourcePackages.sumOf { runtime.packageSize(it) }
        }
        return runPkgTask(
            title = if (options.finalized) {
                str(R.string.task_title_merge_finalized, "Mesclar pacotes (Finalizado)")
            } else {
                str(R.string.task_title_merge_standard, "Mesclar pacotes (Padrão)")
            },
            detail = "${sourcePackages.size} pacotes → $outputName",
            stage = TaskStage.PACKING,
            totalBytes = totalInputBytes,
            outputPath = outputName,
        ) { listener, token ->
            val merger = PkgMerger(runtime.engine(), governor = runtime.configuredGovernor())
            val sinkFactory = { createSafPkgSink(ctx, outputTreeUri, outputName, options.splitFat32, options.maxPartBytes) }
            merger.merge(
                sourcePackages = sourcePackages,
                outputFile = File(outputName),
                options = options,
                listener = listener,
                cancellation = token,
                sinkFactory = sinkFactory,
            )
        }
    }

    // ------------------------------------------------------------------ Lote

    private fun packagesIn(dir: File): List<File> {
        val files = dir.listFiles { file -> file.extension.equals("pkg", ignoreCase = true) && file.isFile }
            ?: throw IOException("Não foi possível listar a pasta de origem.")
        require(files.isNotEmpty()) { "Nenhum arquivo .pkg nesta pasta." }
        return files.sortedBy { it.name }
    }

    private fun batchProgress(files: List<File>, stage: TaskStage, listener: TaskProgressListener): PkgBatchListener {
        val offsets = LongArray(files.size + 1)
        files.forEachIndexed { index, file -> offsets[index + 1] = offsets[index] + file.length() }
        return PkgBatchListener { progress ->
            val done = progress.completedTasks + progress.failedTasks
            val label = if (done == files.size) "" else "${done + 1}/${files.size} · ${progress.currentLabel}"
            val bytes = offsets[done] + if (done == files.size) 0L else {
                val size = offsets[done + 1] - offsets[done]
                (size * (progress.task?.fraction?.toDouble() ?: 0.0)).toLong()
            }
            listener.onProgress(TaskProgress(stage, bytes, offsets.last(), label, done, files.size))
        }
    }

    suspend fun batchVerifyFolder(dir: File): PkgBatchReport<PkgVerificationReport> = runPkgTask(
        title = str(R.string.task_title_batch_verify, "Verificar lote"), detail = dir.name, stage = TaskStage.VERIFYING,
    ) { listener, token ->
        val files = packagesIn(dir)
        PkgBatchProcessor(runtime.engine(), governor = runtime.configuredGovernor()).batchVerify(
            files.map { PkgBatchVerifyTask(it) },
            listener = batchProgress(files, TaskStage.VERIFYING, listener), cancellation = token,
        )
    }

    suspend fun batchResignFolder(
        dir: File,
        outputDir: File,
        targetMode: PkgOutputMode,
    ): PkgBatchReport<ResignResult> = runPkgTask(
        title = str(R.string.task_title_batch_convert, "Converter lote"), detail = dir.name,
        stage = TaskStage.SIGNING, outputPath = outputDir.absolutePath,
    ) { listener, token ->
        require(dir.canonicalFile != outputDir.canonicalFile) { "Escolha outra pasta para a saída." }
        val files = packagesIn(dir)
        val names = HashSet<String>()
        val tasks = files.map { file ->
            require(names.add(file.name.lowercase(Locale.ROOT))) {
                "Há nomes que diferem apenas por maiúsculas e minúsculas. Renomeie ${file.name} antes da conversão."
            }
            token.throwIfCancelled()
            val output = File(outputDir, file.name)
            requireNewOutput(output)
            PkgBatchResignTask(file, output, targetMode == PkgOutputMode.FINALIZED_HAN)
        }
        runtime.ensureFreeSpace(outputDir, files.sumOf { it.length() } + PACK_OVERHEAD_BYTES)
        PkgBatchProcessor(runtime.engine(), governor = runtime.configuredGovernor()).batchResign(
            tasks, listener = batchProgress(files, TaskStage.SIGNING, listener), cancellation = token,
        )
    }

    suspend fun batchUnpackFolder(
        dir: File,
        outputDir: File,
        preset: UnpackPreset = UnpackPreset.ALL,
        naming: UnpackFolderNaming = UnpackFolderNaming.PACKAGE_NAME,
        cumulativeIntoSingleFolder: Boolean = false,
    ): PkgBatchReport<UnpackResult> = runPkgTask(
        title = str(R.string.task_title_batch_extract, "Extrair vários pacotes"),
        detail = dir.name,
        stage = TaskStage.UNPACKING,
        outputPath = outputDir.absolutePath,
    ) { listener, token ->
        val files = packagesIn(dir)
        val writeManifest = runtime.preferencesStore.preferences.value.saveRepackManifest
        val tasks = files.map { file ->
            PkgBatchUnpackTask(
                sourceFile = file,
                preset = preset,
                naming = naming,
                writeManifest = writeManifest,
            )
        }
        runtime.ensureFreeSpace(outputDir, files.sumOf { it.length() })
        PkgBatchProcessor(runtime.engine(), governor = runtime.configuredGovernor()).batchUnpack(
            tasks = tasks,
            defaultOutputRoot = outputDir,
            cumulativeOutputDir = if (cumulativeIntoSingleFolder) outputDir else null,
            listener = batchProgress(files, TaskStage.UNPACKING, listener),
            cancellation = token,
        )
    }

    // ------------------------------------------------------------------ FAT32 PKG e compartilhamento

    suspend fun splitFat32(
        source: File,
        outputBase: File = source,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
        deleteSourceAfter: Boolean = false,
    ): List<File> {
        val total = withContext(runtime.ioDispatcher) { source.length() }
        return runPkgTask(
            title = str(R.string.task_title_fat32_split, "Dividir para FAT32"),
            detail = source.name,
            stage = TaskStage.SPLITTING,
            totalBytes = total,
            outputPath = outputBase.absolutePath,
        ) { listener, token ->
            runtime.configuredGovernor().applyDirectMemoryBudget(runtime.engine())
            runtime.ensureFreeSpace(outputBase.absoluteFile.parentFile ?: outputBase.absoluteFile, total)
            val parts = Fat32Splitter.splitFile(source, outputBase, maxPartBytes, listener, token)
            token.throwIfCancelled()
            if (deleteSourceAfter) {
                val srcCanonical = runCatching { source.canonicalFile }.getOrElse { source.absoluteFile }
                val overlaps = parts.any { part ->
                    runCatching { part.canonicalFile }.getOrElse { part.absoluteFile } == srcCanonical
                }
                if (!overlaps) {
                    source.delete()
                }
            }
            parts
        }
    }

    suspend fun joinFat32(
        firstPart: File,
        destination: File = defaultJoinDestinationImpl(firstPart),
    ): File {
        val (parts, total) = withContext(runtime.ioDispatcher) {
            val found = MultiPartPkgSource.discoverParts(firstPart)
            if (found.isEmpty()) throw IOException("Nenhuma parte .66600 encontrada para ${firstPart.name}")
            found to found.sumOf { it.length() }
        }
        return runPkgTask(
            title = str(R.string.task_title_fat32_join, "Juntar partes FAT32"),
            detail = firstPart.name,
            stage = TaskStage.JOINING,
            totalBytes = total,
            outputPath = destination.absolutePath,
        ) { listener, token ->
            runtime.configuredGovernor().applyDirectMemoryBudget(runtime.engine())
            runtime.ensureFreeSpace(destination.absoluteFile.parentFile ?: destination.absoluteFile, total)
            Fat32Splitter.joinParts(parts, destination, listener, token)
        }
    }

    suspend fun splitPkgToSafTree(
        sourceFile: File?,
        sourceUri: Uri?,
        sourceName: String,
        outputTreeUri: Uri,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): List<String> {
        val ctx = runtime.requireContext()
        val estBytes = withContext(runtime.ioDispatcher) {
            sourceFile?.length() ?: sourceUri?.let(::safUriLength) ?: 0L
        }
        return runPkgTask(
            title = str(R.string.task_title_fat32_split, "Dividir para FAT32"),
            detail = sourceName,
            stage = TaskStage.SPLITTING,
            totalBytes = estBytes,
            outputPath = sourceName,
        ) { listener, token ->
            runtime.configuredGovernor().applyDirectMemoryBudget(runtime.engine())
            if (dev.celldroid.kit.storage.StorageAccessManager.isSplitPartName(sourceName)) {
                throw IOException("O arquivo '$sourceName' já é uma parte dividida (.66600+). Use o modo Unir.")
            }
            if (sourceUri != null) {
                val sourceParentTree = SafSourceOpener.sourceTreeUri(ctx, sourceUri)
                if (sourceParentTree != null && sourceParentTree == outputTreeUri) {
                    throw IOException("Escolha uma pasta SAF de destino diferente da pasta do arquivo de origem.")
                }
                val outTreeDoc = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, outputTreeUri)
                val existingFirst = outTreeDoc?.findFile("$sourceName.66600")
                if (existingFirst != null && existingFirst.uri == sourceUri) {
                    throw IOException("A saída colidiria com o próprio arquivo de origem em SAF.")
                }
            }
            val source = when {
                sourceFile != null -> FileByteSource(sourceFile)
                sourceUri != null -> FileDescriptorByteSource.openFromUri(ctx.contentResolver, sourceUri)
                else -> throw IOException("Selecione um arquivo de origem.")
            }
            source.use {
                val sink = SafFat32SplitOutputSink(ctx, outputTreeUri, sourceName, maxPartBytes, SafSplitStyle.PKG_666XX)
                Fat32Splitter.splitSource(it, sourceName, sink, listener, token)
                sink.writtenLabels
            }
        }
    }

    suspend fun joinSafPkgPartsToTree(
        partTreeUri: Uri,
        firstPartName: String,
        outputTreeUri: Uri,
        outputFileName: String,
        sourceDocUri: Uri? = null,
    ): String {
        val ctx = runtime.requireContext()
        return runPkgTask(
            title = str(R.string.task_title_fat32_join, "Juntar partes FAT32"),
            detail = firstPartName,
            stage = TaskStage.JOINING,
            outputPath = outputFileName,
        ) { listener, token ->
            runtime.configuredGovernor().applyDirectMemoryBudget(runtime.engine())
            val docsUris: List<Pair<String, Uri>> = if (sourceDocUri != null) {
                val uris = SafSourceOpener.siblingPartUris(ctx, sourceDocUri, partTreeUri, firstPartName)
                uris.mapIndexed { i, uri ->
                    (SafSourceOpener.queryDisplayName(ctx, uri).ifBlank { "$firstPartName.$i" }) to uri
                }
            } else {
                val tree = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, partTreeUri)
                    ?: throw IOException("Pasta SAF de origem inválida.")
                val docs = SafSourceOpener.collectSequentialParts(tree, firstPartName, SafSplitStyle.PKG_666XX)
                docs.map { (it.name ?: "parte") to it.uri }
            }
            if (docsUris.isEmpty()) throw IOException("Nenhuma parte .66600 encontrada em SAF para '$firstPartName'.")
            val outTreeDoc = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, outputTreeUri)
            val existingOutUri = outTreeDoc?.findFile(outputFileName)?.uri
            require(existingOutUri == null || docsUris.none { it.second == existingOutUri }) {
                "Escolha um destino diferente das partes de origem."
            }
            val parts = openAllSourcesSafely(docsUris) { (name, uri) ->
                token.throwIfCancelled()
                name to FileDescriptorByteSource.openFromUri(ctx.contentResolver, uri)
            }
            try {
                val sink = DeferredOutputSink { SafOutputSink(ctx, outputTreeUri, outputFileName) }
                Fat32Splitter.joinSources(parts, sink, listener, token)
                sink.outputDescription
            } finally {
                parts.forEach { runCatching { it.second.close() } }
            }
        }
    }

    fun buildShareOrInstallIntent(
        pkgFile: File,
        contentId: String,
        titleId: String,
        isFat32Split: Boolean = false,
        partsCount: Int = 1,
    ): Intent {
        val bridge = runtime.webmanBridge ?: throw IllegalStateException("Integração de envio indisponível")
        val detectedParts = if (!isFat32Split && StorageAccessManager.isSplitPartName(pkgFile.name)) {
            MultiPartPkgSource.discoverParts(pkgFile)
        } else {
            emptyList()
        }
        val effectiveSplit = isFat32Split || detectedParts.size > 1
        val effectivePartsCount = when {
            isFat32Split -> partsCount
            detectedParts.size > 1 -> detectedParts.size
            else -> partsCount
        }
        return bridge.buildInstallOrShareIntent(pkgFile, contentId, titleId, effectiveSplit, effectivePartsCount)
    }

    fun buildShareOrInstallIntent(summary: PkgSummaryUi): Intent {
        if (!summary.filePath.startsWith("content://")) {
            return buildShareOrInstallIntent(
                File(summary.filePath), summary.contentId, summary.titleId,
                summary.isMultiPartFat32, summary.fat32PartsCount,
            )
        }
        val bridge = runtime.webmanBridge ?: throw IllegalStateException("Integração de envio indisponível")
        val ctx = runtime.requireContext()
        val uri = Uri.parse(summary.filePath)
        val uris = if (summary.isMultiPartFat32) {
            val tree = SafSourceOpener.sourceTreeUri(ctx, uri)
                ?: throw IOException("Selecione a pasta de origem para enviar todas as partes.")
            SafSourceOpener.siblingPartUris(ctx, uri, tree, summary.fileName).also {
                if (it.size != summary.fat32PartsCount) throw IOException("O conjunto de partes mudou.")
            }
        } else listOf(uri)
        return bridge.buildInstallOrShareIntentFromUris(
            uris, summary.fileName, summary.filePath, summary.contentId, summary.titleId,
            summary.isMultiPartFat32, summary.fat32PartsCount,
        )
    }
}
