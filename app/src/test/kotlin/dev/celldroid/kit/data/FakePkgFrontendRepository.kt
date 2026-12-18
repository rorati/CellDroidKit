package dev.celldroid.kit.data

import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgSummaryUi
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.PkgTreeNodeUi
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.model.SfoValueType
import dev.celldroid.kit.model.StoragePermissionState
import dev.celldroid.kit.model.ThemeMode
import dev.celldroid.core.service.TaskStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Base de testes interativa do front-end.
 * Simula inspeção, extração total/seletiva, verificação, montagem, edição de PARAM.SFO
 * e divisão/união FAT32 para validar fluxos de tela e fila de tarefas antes da ligação ao motor nativo.
 */
class FakePkgFrontendRepository(
    private val scope: CoroutineScope,
    private val stepDelayMs: Long = 140L,
    private val simulationSteps: Int = 8,
) {
    private val taskSeq = AtomicLong(1L)
    private var activeJob: Job? = null

    private val _preferences = MutableStateFlow(AppPreferences())
    val preferences: StateFlow<AppPreferences> = _preferences.asStateFlow()

    private val _storagePermission = MutableStateFlow(
        StoragePermissionState(hasAllFilesAccess = false, safFallbackTreeUri = null),
    )
    val storagePermission: StateFlow<StoragePermissionState> = _storagePermission.asStateFlow()

    private val _packages = MutableStateFlow(buildDemoPackages())
    val packages: StateFlow<List<PkgSummaryUi>> = _packages.asStateFlow()

    private val _selectedPackageId = MutableStateFlow(_packages.value.first().id)
    val selectedPackageId: StateFlow<String> = _selectedPackageId.asStateFlow()

    private val _selectedTreePaths = MutableStateFlow<Set<String>>(emptySet())
    val selectedTreePaths: StateFlow<Set<String>> = _selectedTreePaths.asStateFlow()

    private val _integrityStates = MutableStateFlow<Map<String, PkgIntegrityState>>(emptyMap())
    val integrityStates: StateFlow<Map<String, PkgIntegrityState>> = _integrityStates.asStateFlow()

    private val _sfoFields = MutableStateFlow(buildInitialSfoFields())
    val sfoFields: StateFlow<List<SfoFieldUi>> = _sfoFields.asStateFlow()

    private val _sfoSavedNotice = MutableStateFlow<String?>(null)
    val sfoSavedNotice: StateFlow<String?> = _sfoSavedNotice.asStateFlow()

    private val _activeTask = MutableStateFlow<PkgTaskUi?>(null)
    val activeTask: StateFlow<PkgTaskUi?> = _activeTask.asStateFlow()

    private val _taskHistory = MutableStateFlow<List<PkgTaskUi>>(emptyList())
    val taskHistory: StateFlow<List<PkgTaskUi>> = _taskHistory.asStateFlow()

    fun selectPackage(id: String) {
        if (_packages.value.any { it.id == id }) {
            _selectedPackageId.value = id
            _selectedTreePaths.value = emptySet()
        }
    }

    fun toggleTreePathSelection(path: String) {
        _selectedTreePaths.update { current ->
            if (path in current) current - path else current + path
        }
    }

    fun clearTreeSelection() {
        _selectedTreePaths.value = emptySet()
    }

    fun selectAllFilesInCurrentPackage() {
        val currentPkg = currentPackage()
        _selectedTreePaths.value = currentPkg.entries.filter { !it.isDirectory }.map { it.path }.toSet()
    }

    fun currentPackage(): PkgSummaryUi =
        _packages.value.firstOrNull { it.id == _selectedPackageId.value } ?: _packages.value.first()

    fun setThemeMode(mode: ThemeMode) {
        _preferences.update { it.copy(themeMode = mode) }
    }

    fun setDynamicColor(enabled: Boolean) {
        _preferences.update { it.copy(dynamicColor = enabled) }
    }

    fun setNativeThreads(threads: Int) {
        _preferences.update { it.copy(nativeThreads = threads.coerceIn(1, 16)) }
    }

    fun setBackupSfoOnSave(enabled: Boolean) {
        _preferences.update { it.copy(backupSfoOnSave = enabled) }
    }

    fun setSaveRepackManifest(enabled: Boolean) {
        _preferences.update { it.copy(saveRepackManifest = enabled) }
    }

    fun setDefaultOutputDir(path: String) {
        if (path.isNotBlank()) {
            _preferences.update { it.copy(defaultOutputDir = path.trim()) }
        }
    }

    fun grantDemoAllFilesAccess() {
        _storagePermission.update { it.copy(hasAllFilesAccess = true) }
    }

    fun setDemoSafFallback(uri: String?) {
        _storagePermission.update { it.copy(safFallbackTreeUri = uri) }
    }

    fun verifyCurrentPackageIntegrity() {
        val pkg = currentPackage()
        _integrityStates.update { it + (pkg.id to PkgIntegrityState.CHECKING) }
        launchSimulatedTask(
            title = "Verificar integridade: ${pkg.fileName}",
            stage = TaskStage.VERIFYING,
            totalBytes = pkg.totalSizeBytes,
            outputPath = pkg.filePath,
            onCompleted = {
                _integrityStates.update { it + (pkg.id to PkgIntegrityState.VALID) }
            },
        )
    }

    fun startSimulatedUnpack(selectiveOnly: Boolean) {
        val pkg = currentPackage()
        val chosen = _selectedTreePaths.value
        val files = if (selectiveOnly && chosen.isNotEmpty()) {
            pkg.entries.filter { it.path in chosen }
        } else {
            pkg.entries.filter { !it.isDirectory }
        }
        val total = files.sumOf { it.sizeBytes }.coerceAtLeast(pkg.totalSizeBytes)
        val outDir = "${_preferences.value.defaultOutputDir}/${pkg.titleId}_extraido"
        val label = if (selectiveOnly && chosen.isNotEmpty()) {
            "Extrair ${files.size} itens de ${pkg.fileName}"
        } else {
            "Desembalar ${pkg.fileName}"
        }
        launchSimulatedTask(
            title = label,
            stage = TaskStage.UNPACKING,
            totalBytes = total,
            outputPath = outDir,
        )
    }

    fun startSimulatedPack(
        sourceFolder: String,
        outputFileName: String,
        contentId: String,
        profile: PkgPackProfile,
        outputMode: PkgOutputMode,
        splitFat32: Boolean,
    ) {
        val safeName = outputFileName.trim().ifEmpty { "pacote_gerado.pkg" }
        val outPath = "${_preferences.value.defaultOutputDir}/$safeName" + if (splitFat32) ".66600" else ""
        val simulatedBytes = if (splitFat32) 4_850_000_000L else 128_000_000L
        launchSimulatedTask(
            title = "Montar $safeName (${outputMode.badge})",
            stage = TaskStage.PACKING,
            totalBytes = simulatedBytes,
            outputPath = outPath,
            detailPrefix = "${profile.title} • $contentId • origem: $sourceFolder",
        )
    }

    fun startSimulatedFat32Operation(isSplit: Boolean, inputPath: String, partSizeBytes: Long) {
        val fileName = inputPath.substringAfterLast('/').ifEmpty { "arquivo.pkg" }
        val totalBytes = 4_850_000_000L
        val title = if (isSplit) "Dividir $fileName para FAT32" else "Unir partes de $fileName"
        val outPath = if (isSplit) {
            "${_preferences.value.defaultOutputDir}/$fileName.66600"
        } else {
            "${_preferences.value.defaultOutputDir}/unido_$fileName"
        }
        launchSimulatedTask(
            title = title,
            stage = if (isSplit) TaskStage.SPLITTING else TaskStage.JOINING,
            totalBytes = totalBytes,
            outputPath = outPath,
            detailPrefix = "Tamanho alvo por parte: $partSizeBytes bytes",
        )
    }

    fun updateSfoField(key: String, newValue: String) {
        _sfoFields.update { list ->
            list.map { field -> if (field.key == key) field.copy(value = newValue) else field }
        }
    }

    fun addCustomSfoField(key: String, value: String, type: SfoValueType) {
        val cleanKey = key.trim().uppercase().replace(' ', '_')
        if (cleanKey.isEmpty()) return
        _sfoFields.update { list ->
            val filtered = list.filterNot { it.key == cleanKey }
            filtered + SfoFieldUi(
                key = cleanKey,
                friendlyLabel = cleanKey,
                value = value,
                type = type,
                isGuided = false,
            )
        }
    }

    fun removeSfoField(key: String) {
        _sfoFields.update { list -> list.filterNot { it.key == key && !it.isGuided } }
    }

    fun saveSfoChanges(): String {
        val backupText = if (_preferences.value.backupSfoOnSave) " (backup .bak salvo)" else ""
        val notice = "PARAM.SFO salvo na base de testes$backupText."
        _sfoSavedNotice.value = notice
        return notice
    }

    fun clearSfoNotice() {
        _sfoSavedNotice.value = null
    }

    fun cancelActiveTask() {
        activeJob?.cancel()
        val current = _activeTask.value ?: return
        val cancelled = current.copy(
            state = PkgTaskState.CANCELLED,
            detail = "Cancelado pelo usuário; arquivos parciais removidos.",
        )
        _activeTask.value = null
        _taskHistory.update { listOf(cancelled) + it }
    }

    private fun launchSimulatedTask(
        title: String,
        stage: TaskStage,
        totalBytes: Long,
        outputPath: String,
        detailPrefix: String = "",
        onCompleted: (() -> Unit)? = null,
    ) {
        activeJob?.cancel()
        val id = "task-${taskSeq.getAndIncrement()}"
        val steps = simulationSteps.coerceAtLeast(1)
        val initial = PkgTaskUi(
            id = id,
            title = title,
            detail = detailPrefix.ifEmpty { "Preparando leitura em streaming…" },
            stage = stage,
            state = PkgTaskState.RUNNING,
            bytesProcessed = 0L,
            totalBytes = totalBytes,
            speedMbPerSec = 0f,
            outputPath = outputPath,
        )
        _activeTask.value = initial

        activeJob = scope.launch {
            try {
                for (step in 1..steps) {
                    if (stepDelayMs > 0L) delay(stepDelayMs)
                    val processed = (totalBytes * step) / steps
                    val speed = 115f + (step % 4) * 14f
                    _activeTask.update { cur ->
                        cur?.copy(
                            bytesProcessed = processed,
                            speedMbPerSec = speed,
                            detail = if (detailPrefix.isNotEmpty()) {
                                "$detailPrefix • bloco $step/$steps"
                            } else {
                                "Processando bloco $step de $steps…"
                            },
                        )
                    }
                }
                val done = (_activeTask.value ?: initial).copy(
                    state = PkgTaskState.COMPLETED,
                    bytesProcessed = totalBytes,
                    detail = "Concluído com sucesso em $outputPath",
                )
                _activeTask.value = null
                _taskHistory.update { listOf(done) + it }
                onCompleted?.invoke()
            } catch (_: CancellationException) {
                // Cancelamento já tratado em cancelActiveTask() ou substituição de tarefa
            }
        }
    }

    private fun buildInitialSfoFields(): List<SfoFieldUi> = listOf(
        SfoFieldUi("TITLE", "Título no Console", "Gerenciador de Mídia", SfoValueType.UTF8, 128, isGuided = true),
        SfoFieldUi("TITLE_ID", "Title ID", "HOME00001", SfoValueType.UTF8, 16, isGuided = true),
        SfoFieldUi("CATEGORY", "Categoria", "HG", SfoValueType.UTF8, 4, isGuided = true),
        SfoFieldUi("APP_VER", "Versão do aplicativo", "01.00", SfoValueType.UTF8, 8, isGuided = true),
        SfoFieldUi("VERSION", "Versão do pacote", "01.00", SfoValueType.UTF8, 8, isGuided = true),
        SfoFieldUi("SYSTEM_VER", "Firmware mínimo", "03.5500", SfoValueType.UTF8, 8, isGuided = true),
        SfoFieldUi("PARENTAL_LEVEL", "Classificação indicativa", "1", SfoValueType.INT32, 4, isGuided = true),
        SfoFieldUi("RESOLUTION", "Resoluções suportadas (bitmask)", "63", SfoValueType.INT32, 4, isGuided = false),
        SfoFieldUi("SOUND_FORMAT", "Formatos de áudio (bitmask)", "279", SfoValueType.INT32, 4, isGuided = false),
    )

    private fun buildDemoPackages(): List<PkgSummaryUi> = listOf(
        PkgSummaryUi(
            id = "pkg_demo_app",
            fileName = "aplicativo_homebrew.pkg",
            filePath = "/storage/emulated/0/Download/aplicativo_homebrew.pkg",
            title = "Gerenciador de Mídia",
            titleId = "HOME00001",
            contentId = ContentIdValidator.suggestContentId("HOME00001", PkgPackProfile.STANDARD_APP),
            categoryLabel = "Aplicativo do Console",
            appVersion = "01.00",
            outputMode = PkgOutputMode.DEBUG_STANDARD,
            packProfile = PkgPackProfile.STANDARD_APP,
            totalSizeBytes = 8_304_112L,
            itemCount = 4,
            hasRepackManifest = true,
            entries = listOf(
                PkgTreeNodeUi("ICON0.PNG", "ICON0.PNG", false, 14_019L, "0x80000003"),
                PkgTreeNodeUi("PARAM.SFO", "PARAM.SFO", false, 1_040L, "0x80000003"),
                PkgTreeNodeUi("USRDIR", "USRDIR", true, 0L, "0x80000004"),
                PkgTreeNodeUi("USRDIR/EBOOT.BIN", "EBOOT.BIN", false, 8_288_432L, "0x80000001"),
            ),
        ),
        PkgSummaryUi(
            id = "pkg_demo_game",
            fileName = "pacote_jogo_finalizado.pkg",
            filePath = "/storage/emulated/0/Download/pacote_jogo_finalizado.pkg",
            title = "Aventura Sombria",
            titleId = "NPUB30373",
            contentId = "UP2054-NPUB30373_00-AVENTURAGAME0001",
            categoryLabel = "Jogo / Aplicativo",
            appVersion = "01.02",
            outputMode = PkgOutputMode.FINALIZED_HAN,
            packProfile = PkgPackProfile.STANDARD_APP,
            totalSizeBytes = 98_499_264L,
            itemCount = 8,
            isMultiPartFat32 = false,
            fat32PartsCount = 1,
            hasRepackManifest = false,
            entries = listOf(
                PkgTreeNodeUi("PARAM.SFO", "PARAM.SFO", false, 1_112L, "0x80000003"),
                PkgTreeNodeUi("ICON0.PNG", "ICON0.PNG", false, 10_889L, "0x80000003"),
                PkgTreeNodeUi("PIC1.PNG", "PIC1.PNG", false, 646_151L, "0x80000003"),
                PkgTreeNodeUi("SND0.AT3", "SND0.AT3", false, 2_240_984L, "0x80000003"),
                PkgTreeNodeUi("USRDIR", "USRDIR", true, 0L, "0x80000004"),
                PkgTreeNodeUi("USRDIR/EBOOT.BIN", "EBOOT.BIN", false, 3_877_504L, "0x80000001"),
                PkgTreeNodeUi("USRDIR/dados.pak", "dados.pak", false, 91_722_624L, "0x80000003"),
            ),
        ),
        PkgSummaryUi(
            id = "pkg_demo_custom",
            fileName = "tema_hdd_custom.pkg",
            filePath = "/storage/emulated/0/Download/tema_hdd_custom.pkg",
            title = "Tema Visual (HD Interno)",
            titleId = "XMBMANPLS",
            contentId = ContentIdValidator.CUSTOM_PATH_DEFAULT_CONTENT_ID,
            categoryLabel = "Caminho Customizado (HD interno)",
            appVersion = "01.00",
            outputMode = PkgOutputMode.DEBUG_STANDARD,
            packProfile = PkgPackProfile.CUSTOM_HDD_PATH,
            totalSizeBytes = 753_296L,
            itemCount = 6,
            hasRepackManifest = true,
            entries = listOf(
                PkgTreeNodeUi("dev_hdd0", "dev_hdd0", true, 0L, "0x80000004"),
                PkgTreeNodeUi("dev_hdd0/game", "game", true, 0L, "0x80000004"),
                PkgTreeNodeUi("dev_hdd0/game/XMBMANPLS", "XMBMANPLS", true, 0L, "0x80000004"),
                PkgTreeNodeUi("dev_hdd0/game/XMBMANPLS/USRDIR/IMAGES/fundo.png", "fundo.png", false, 27_085L, "0x80000003"),
                PkgTreeNodeUi("dev_hdd0/game/XMBMANPLS/USRDIR/IMAGES/icone.png", "icone.png", false, 13_211L, "0x80000003"),
            ),
        ),
    )
}
