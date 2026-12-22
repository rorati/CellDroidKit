package dev.celldroid.kit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.celldroid.kit.model.AppLanguage
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ColorPalettePreset
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.ModuleOrderRules
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.ThemeMode
import dev.celldroid.kit.model.defaultConsoleNameForHost
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.core.service.TaskStage
import dev.celldroid.runtime.ID_REGEX
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** Erro explícito de corrupção em preferências críticas (ex.: DataStore corrompido ou JSON inválido em `disabled_module_ids`). */
class PreferencesCorruptionException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Snapshot versionado de módulos desativados para sincronização monotônica sem regressão. */
data class DisabledModulesSnapshot(
    val ids: Set<String> = emptySet(),
    val sequence: Long = 0L,
)

/** Preferências persistentes, recentes e histórico de tarefas do PKG Studio. */
interface PkgPreferencesStore {
    val isLoaded: StateFlow<Boolean>
    val loadError: StateFlow<Throwable?>
    val preferences: StateFlow<AppPreferences>
    val disabledModulesSnapshot: StateFlow<DisabledModulesSnapshot>
    val safTreeUri: StateFlow<String?>

    /** Aguarda a primeira leitura válida das preferências persistidas. */
    suspend fun awaitInitialLoad()

    /** Aguarda e retorna as preferências reais persistidas em disco (evita o valor inicial padrão no boot frio). */
    suspend fun awaitLoadedPreferences(): AppPreferences

    /** Até [MAX_RECENT_PACKAGES] caminhos, mais recente primeiro, sem duplicatas. */
    val recentPackagePaths: StateFlow<List<String>>

    /** Até [MAX_RECENT_ISOS] caminhos de imagens ISO, mais recente primeiro, sem duplicatas. */
    val recentIsoPaths: StateFlow<List<String>>

    /** Até [MAX_RECENT_SAVES] caminhos de dados salvos ou cartões, mais recente primeiro, sem duplicatas. */
    val recentSavePaths: StateFlow<List<String>>

    /** Até [MAX_TASK_HISTORY] tarefas finalizadas, mais recente primeiro. */
    val taskHistory: StateFlow<List<PkgTaskUi>>

    suspend fun updatePreferences(transform: (AppPreferences) -> AppPreferences)
    suspend fun upsertConsole(profile: ConsoleProfile)
    suspend fun upsertAndActivateConsole(profile: ConsoleProfile)
    suspend fun removeConsole(id: String)
    suspend fun setActiveConsole(id: String)
    suspend fun setSafTreeUri(uri: String?)
    suspend fun recordRecentPackage(path: String)
    suspend fun removeRecentPackage(path: String)
    suspend fun addRecentIsoPath(path: String)
    suspend fun removeRecentIsoPath(path: String)
    suspend fun clearRecentIsoPaths()
    suspend fun addRecentSavePath(path: String)
    suspend fun removeRecentSavePath(path: String)
    suspend fun clearRecentSavePaths()
    suspend fun recordTaskHistory(task: PkgTaskUi)
    suspend fun clearTaskHistory()
    suspend fun readTelemetryJson(): String?
    suspend fun saveTelemetryJson(json: String?)

    companion object {
        const val MAX_RECENT_PACKAGES = 15
        const val MAX_RECENT_ISOS = 15
        const val MAX_RECENT_SAVES = 15
        const val MAX_TASK_HISTORY = 30
    }
}

/** Regras puras compartilhadas pelas implementações (testáveis na JVM). */
object PkgPreferencesRules {
    fun addRecent(current: List<String>, path: String): List<String> {
        val clean = path.trim()
        if (clean.isEmpty()) return current
        return (listOf(clean) + current.filter { it != clean }).take(PkgPreferencesStore.MAX_RECENT_PACKAGES)
    }

    fun addRecentIso(current: List<String>, path: String): List<String> {
        val clean = path.trim()
        if (clean.isEmpty()) return current
        return (listOf(clean) + current.filter { it != clean }).take(PkgPreferencesStore.MAX_RECENT_ISOS)
    }

    fun addRecentSave(current: List<String>, path: String): List<String> {
        val clean = path.trim()
        if (clean.isEmpty()) return current
        return (listOf(clean) + current.filter { it != clean }).take(PkgPreferencesStore.MAX_RECENT_SAVES)
    }

    fun addHistory(current: List<PkgTaskUi>, task: PkgTaskUi): List<PkgTaskUi> =
        (listOf(task) + current.filter { it.id != task.id }).take(PkgPreferencesStore.MAX_TASK_HISTORY)

    fun sanitize(prefs: AppPreferences): AppPreferences {
        val cleanLegacyHost = dev.celldroid.core.net.ConsoleWebmanClient.sanitizeHost(prefs.consoleHost)
        val cleanLegacyPort = if (prefs.consolePort in 1..65535) prefs.consolePort else ConsoleProfile.DEFAULT_PORT

        val sanitizedList = buildList {
            val seenIds = HashSet<String>()
            for (item in prefs.consoles) {
                val cleanHost = dev.celldroid.core.net.ConsoleWebmanClient.sanitizeHost(item.host)
                val cleanId = item.id.trim()
                if (cleanHost.isEmpty() || cleanId.isEmpty() || !seenIds.add(cleanId)) continue
                val cleanPort = if (item.port in 1..65535) item.port else ConsoleProfile.DEFAULT_PORT
                add(
                    item.copy(
                        id = cleanId,
                        name = item.name.trim().ifBlank { defaultConsoleNameForHost(cleanHost) },
                        host = cleanHost,
                        port = cleanPort,
                        adminPassword = item.adminPassword.trim().take(20),
                    ),
                )
            }
        }

        val migratedList = if (sanitizedList.isEmpty() && cleanLegacyHost.isNotEmpty()) {
            listOf(
                ConsoleProfile(
                    id = "legacy-$cleanLegacyHost:$cleanLegacyPort",
                    name = defaultConsoleNameForHost(cleanLegacyHost),
                    host = cleanLegacyHost,
                    port = cleanLegacyPort,
                    isActive = true,
                ),
            )
        } else {
            sanitizedList
        }

        val resolvedActiveId = prefs.activeConsoleId
            ?.takeIf { id -> migratedList.any { it.id == id } }
            ?: migratedList.firstOrNull { it.isActive }?.id
            ?: migratedList.firstOrNull()?.id

        val normalizedConsoles = migratedList.map { it.copy(isActive = it.id == resolvedActiveId) }
        val activeConsole = normalizedConsoles.firstOrNull { it.id == resolvedActiveId }

        return prefs.copy(
            defaultOutputDir = CellDroidWorkspaceDirs.migrateLegacyDefaultOutputDir(prefs.defaultOutputDir),
            nativeThreads = prefs.nativeThreads.coerceIn(1, 16),
            consoles = normalizedConsoles,
            activeConsoleId = resolvedActiveId,
            consoleHost = activeConsole?.host ?: "",
            consolePort = activeConsole?.port ?: ConsoleProfile.DEFAULT_PORT,
            lanLoaderPort = if (prefs.lanLoaderPort in 1..65535) prefs.lanLoaderPort else 4299,
            lanLogPort = if (prefs.lanLogPort in 1..65535) prefs.lanLogPort else 18194,
            moduleOrder = ModuleOrderRules.normalizeSavedOrder(prefs.moduleOrder),
            disabledModuleIds = sanitizeDisabledModuleIds(prefs.disabledModuleIds),
            lastNotifiedAppVersion = sanitizeOptionalString(prefs.lastNotifiedAppVersion, maxLength = 64),
            notifiedModuleUpdates = sanitizeStringSet(prefs.notifiedModuleUpdates, maxEntryLength = 160),
            lastSaveLibraryUriOrPath = sanitizeOptionalString(prefs.lastSaveLibraryUriOrPath, maxLength = 2048),
        )
    }

    fun sanitizeDisabledModuleIds(values: Set<String>): Set<String> {
        if (values.isEmpty()) return emptySet()
        if (values.size > PkgHistoryCodec.MAX_DISABLED_MODULE_IDS) {
            throw PreferencesCorruptionException(
                "disabled_module_ids excede o limite de ${PkgHistoryCodec.MAX_DISABLED_MODULE_IDS} entradas (${values.size})",
            )
        }
        val result = LinkedHashSet<String>(values.size)
        for (raw in values) {
            if (!ID_REGEX.matches(raw)) {
                throw PreferencesCorruptionException("Identificador inválido em disabled_module_ids: $raw")
            }
            result += raw
        }
        return result
    }

    private fun sanitizeStringSet(values: Set<String>, maxEntryLength: Int, maxEntries: Int = 256): Set<String> {
        if (values.isEmpty()) return emptySet()
        val result = LinkedHashSet<String>(values.size.coerceAtMost(maxEntries))
        for (raw in values) {
            val clean = raw.trim()
            if (clean.isEmpty() || clean.length > maxEntryLength) continue
            if (clean.any { it < ' ' || it == '\u007F' }) continue
            result += clean
            if (result.size >= maxEntries) break
        }
        return result
    }

    private fun sanitizeOptionalString(raw: String?, maxLength: Int): String? {
        val clean = raw?.trim() ?: return null
        if (clean.isEmpty() || clean.length > maxLength) return null
        if (clean.any { it < ' ' || it == '\u007F' }) return null
        return clean
    }

    fun upsertConsole(prefs: AppPreferences, profile: ConsoleProfile): AppPreferences {
        val current = sanitize(prefs)
        val cleanHost = dev.celldroid.core.net.ConsoleWebmanClient.sanitizeHost(profile.host)
        val cleanId = profile.id.trim()
        if (cleanHost.isEmpty() || cleanId.isEmpty()) return current
        val cleanPort = if (profile.port in 1..65535) profile.port else ConsoleProfile.DEFAULT_PORT
        val cleaned = profile.copy(
            id = cleanId,
            name = profile.name.trim().ifBlank { defaultConsoleNameForHost(cleanHost) },
            host = cleanHost,
            port = cleanPort,
            adminPassword = profile.adminPassword.trim().take(20),
        )
        val mutable = current.consoles.toMutableList()
        val idx = mutable.indexOfFirst { it.id == cleaned.id }
        if (idx >= 0) mutable[idx] = cleaned else mutable += cleaned
        val nextActiveId = if (current.activeConsoleId == null || cleaned.isActive) {
            cleaned.id
        } else {
            current.activeConsoleId
        }
        return sanitize(
            current.copy(
                consoles = mutable,
                activeConsoleId = nextActiveId,
                consoleHost = cleaned.host,
                consolePort = cleaned.port,
            ),
        )
    }

    fun removeConsole(prefs: AppPreferences, id: String): AppPreferences {
        val current = sanitize(prefs)
        val remaining = current.consoles.filterNot { it.id == id }
        val nextActiveId = if (current.activeConsoleId == id) remaining.firstOrNull()?.id else current.activeConsoleId
        val nextActive = remaining.firstOrNull { it.id == nextActiveId } ?: remaining.firstOrNull()
        return sanitize(
            current.copy(
                consoles = remaining,
                activeConsoleId = nextActive?.id,
                consoleHost = nextActive?.host ?: "",
                consolePort = nextActive?.port ?: ConsoleProfile.DEFAULT_PORT,
            ),
        )
    }

    fun setActiveConsole(prefs: AppPreferences, id: String): AppPreferences {
        val current = sanitize(prefs)
        val cleanId = id.trim()
        val target = current.consoles.firstOrNull { it.id == cleanId } ?: return current
        return sanitize(
            current.copy(
                activeConsoleId = target.id,
                consoleHost = target.host,
                consolePort = target.port,
            ),
        )
    }
}

/** Representação serializável de [PkgTaskUi] para o histórico em JSON. */
@Serializable
internal data class PkgTaskRecord(
    val id: String,
    val title: String,
    val detail: String,
    val stage: String,
    val state: String,
    val bytesProcessed: Long,
    val totalBytes: Long,
    val speedMbPerSec: Float = 0f,
    val outputPath: String = "",
    val startedAtMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val source: String = "",
) {
    fun toUi(): PkgTaskUi = PkgTaskUi(
        id = id,
        title = title,
        detail = detail,
        stage = runCatching { TaskStage.valueOf(stage) }.getOrDefault(TaskStage.FINALIZING),
        state = runCatching { PkgTaskState.valueOf(state) }.getOrDefault(PkgTaskState.FAILED),
        bytesProcessed = bytesProcessed,
        totalBytes = totalBytes,
        speedMbPerSec = speedMbPerSec,
        outputPath = outputPath,
        startedAtMillis = startedAtMillis,
        durationMillis = durationMillis,
        source = source,
    )

    companion object {
        fun from(task: PkgTaskUi) = PkgTaskRecord(
            id = task.id,
            title = task.title,
            detail = task.detail,
            stage = task.stage.name,
            state = task.state.name,
            bytesProcessed = task.bytesProcessed,
            totalBytes = task.totalBytes,
            speedMbPerSec = task.speedMbPerSec,
            outputPath = task.outputPath,
            startedAtMillis = task.startedAtMillis,
            durationMillis = task.durationMillis,
            source = task.source,
        )
    }
}

/** Codificação JSON do histórico de tarefas e da lista de recentes. */
object PkgHistoryCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val historySerializer = ListSerializer(PkgTaskRecord.serializer())
    private val stringListSerializer = ListSerializer(String.serializer())
    private val consoleListSerializer = ListSerializer(ConsoleProfile.serializer())

    fun encodeHistory(tasks: List<PkgTaskUi>): String =
        json.encodeToString(historySerializer, tasks.map(PkgTaskRecord::from))

    fun decodeHistory(text: String?): List<PkgTaskUi> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(historySerializer, text).map { it.toUi() } }.getOrDefault(emptyList())
    }

    private val strictJson = Json {
        isLenient = false
        ignoreUnknownKeys = false
        allowSpecialFloatingPointValues = false
    }

    fun encodeStrings(values: List<String>): String = json.encodeToString(stringListSerializer, values)

    fun decodeStrings(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(stringListSerializer, text) }.getOrDefault(emptyList())
    }

    const val MAX_DISABLED_MODULE_IDS = 256

    /**
     * Decodifica `disabled_module_ids` distinguindo chave ausente (`null` -> `null`, default vazio legítimo)
     * de chave presente porém malformada/corrompida (lança [PreferencesCorruptionException] sem retornar vazio).
     */
    fun decodeDisabledModuleIdsOrThrow(rawJson: String?): Set<String>? {
        if (rawJson == null) return null
        if (rawJson.isBlank()) {
            throw PreferencesCorruptionException("disabled_module_ids presente mas em branco")
        }
        val parsed = try {
            strictJson.parseToJsonElement(rawJson)
        } catch (e: SerializationException) {
            throw PreferencesCorruptionException("JSON malformado em disabled_module_ids", e)
        } catch (e: IllegalArgumentException) {
            throw PreferencesCorruptionException("JSON inválido em disabled_module_ids", e)
        }
        val array = parsed as? JsonArray
            ?: throw PreferencesCorruptionException("disabled_module_ids deve ser um array JSON")
        if (array.size > MAX_DISABLED_MODULE_IDS) {
            throw PreferencesCorruptionException(
                "disabled_module_ids excede o limite de $MAX_DISABLED_MODULE_IDS entradas (${array.size})",
            )
        }
        val out = LinkedHashSet<String>(array.size)
        for (element in array) {
            val primitive = element as? JsonPrimitive
                ?: throw PreferencesCorruptionException("Elemento não primitivo em disabled_module_ids")
            if (!primitive.isString) {
                throw PreferencesCorruptionException("Elemento não-string em disabled_module_ids")
            }
            val id = primitive.content
            if (!ID_REGEX.matches(id)) {
                throw PreferencesCorruptionException("Identificador inválido em disabled_module_ids: $id")
            }
            out += id
        }
        return out
    }

    fun encodeConsoles(consoles: List<ConsoleProfile>): String = json.encodeToString(consoleListSerializer, consoles)

    fun decodeConsoles(text: String?): List<ConsoleProfile> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(consoleListSerializer, text) }.getOrDefault(emptyList())
    }
}

/** Implementação em memória (testes JVM e pré-visualizações). */
class InMemoryPkgPreferencesStore(
    initial: AppPreferences = AppPreferences(),
) : PkgPreferencesStore {
    private val stateLock = Any()
    private var nextSnapshotSeq: Long = 1L

    @Volatile private var telemetry: String? = null
    override suspend fun readTelemetryJson(): String? = telemetry
    override suspend fun saveTelemetryJson(json: String?) { telemetry = json }

    private val _isLoaded = MutableStateFlow(true)
    override val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val _loadError = MutableStateFlow<Throwable?>(null)
    override val loadError: StateFlow<Throwable?> = _loadError.asStateFlow()

    private val sanitizedInitial = PkgPreferencesRules.sanitize(initial)
    private val _preferences = MutableStateFlow(sanitizedInitial)
    override val preferences: StateFlow<AppPreferences> = _preferences.asStateFlow()

    private val _disabledModulesSnapshot = MutableStateFlow(
        DisabledModulesSnapshot(ids = sanitizedInitial.disabledModuleIds, sequence = 1L),
    )
    override val disabledModulesSnapshot: StateFlow<DisabledModulesSnapshot> = _disabledModulesSnapshot.asStateFlow()

    private val _safTreeUri = MutableStateFlow<String?>(null)
    override val safTreeUri: StateFlow<String?> = _safTreeUri.asStateFlow()

    private val _recent = MutableStateFlow<List<String>>(emptyList())
    override val recentPackagePaths: StateFlow<List<String>> = _recent.asStateFlow()

    private val _recentIsos = MutableStateFlow<List<String>>(emptyList())
    override val recentIsoPaths: StateFlow<List<String>> = _recentIsos.asStateFlow()

    private val _recentSaves = MutableStateFlow<List<String>>(emptyList())
    override val recentSavePaths: StateFlow<List<String>> = _recentSaves.asStateFlow()

    private val _history = MutableStateFlow<List<PkgTaskUi>>(emptyList())
    override val taskHistory: StateFlow<List<PkgTaskUi>> = _history.asStateFlow()

    /** Último JSON gerado para o histórico (espelha o formato persistido no DataStore). */
    @Volatile
    var lastHistoryJson: String = PkgHistoryCodec.encodeHistory(emptyList())
        private set

    override suspend fun awaitInitialLoad() = Unit

    override suspend fun awaitLoadedPreferences(): AppPreferences = _preferences.value

    private fun applyMemoryMutation(computeNext: (AppPreferences) -> AppPreferences) {
        synchronized(stateLock) {
            val next = computeNext(_preferences.value)
            val seq = ++nextSnapshotSeq
            _preferences.value = next
            _disabledModulesSnapshot.value = DisabledModulesSnapshot(
                ids = next.disabledModuleIds,
                sequence = seq,
            )
        }
    }

    override suspend fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        applyMemoryMutation { PkgPreferencesRules.sanitize(transform(it)) }
    }

    override suspend fun upsertConsole(profile: ConsoleProfile) {
        applyMemoryMutation { PkgPreferencesRules.upsertConsole(it, profile) }
    }

    override suspend fun upsertAndActivateConsole(profile: ConsoleProfile) {
        applyMemoryMutation { cur ->
            PkgPreferencesRules.setActiveConsole(
                PkgPreferencesRules.upsertConsole(cur, profile),
                profile.id,
            )
        }
    }

    override suspend fun removeConsole(id: String) {
        applyMemoryMutation { PkgPreferencesRules.removeConsole(it, id) }
    }

    override suspend fun setActiveConsole(id: String) {
        applyMemoryMutation { PkgPreferencesRules.setActiveConsole(it, id) }
    }

    override suspend fun setSafTreeUri(uri: String?) {
        _safTreeUri.value = uri
    }

    override suspend fun recordRecentPackage(path: String) {
        _recent.update { PkgPreferencesRules.addRecent(it, path) }
    }

    override suspend fun removeRecentPackage(path: String) {
        _recent.update { list -> list.filter { it != path } }
    }

    override suspend fun addRecentIsoPath(path: String) {
        _recentIsos.update { PkgPreferencesRules.addRecentIso(it, path) }
    }

    override suspend fun removeRecentIsoPath(path: String) {
        val clean = path.trim()
        _recentIsos.update { list -> list.filter { it != path && it != clean } }
    }

    override suspend fun clearRecentIsoPaths() {
        _recentIsos.value = emptyList()
    }

    override suspend fun addRecentSavePath(path: String) {
        _recentSaves.update { PkgPreferencesRules.addRecentSave(it, path) }
    }

    override suspend fun removeRecentSavePath(path: String) {
        val clean = path.trim()
        _recentSaves.update { list -> list.filter { it != path && it != clean } }
    }

    override suspend fun clearRecentSavePaths() {
        _recentSaves.value = emptyList()
    }

    override suspend fun recordTaskHistory(task: PkgTaskUi) {
        val next = PkgPreferencesRules.addHistory(_history.value, task)
        lastHistoryJson = PkgHistoryCodec.encodeHistory(next)
        _history.value = PkgHistoryCodec.decodeHistory(lastHistoryJson)
    }

    override suspend fun clearTaskHistory() {
        lastHistoryJson = PkgHistoryCodec.encodeHistory(emptyList())
        _history.value = emptyList()
    }
}

/**
 * Nunca substitui arquivo corrompido por `emptyPreferences()`: propagar a exceção preserva
 * a barreira `isLoaded = false` (ou o último `disabledModuleIds` válido já carregado).
 */
private val Context.pkgStudioDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pkg_studio_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { ex -> throw ex },
)

internal fun createPkgPreferencesDataStore(
    scope: CoroutineScope,
    produceFile: () -> File,
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    corruptionHandler = ReplaceFileCorruptionHandler { ex -> throw ex },
    scope = scope,
    produceFile = produceFile,
)

/** Implementação persistente sobre Jetpack DataStore (`pkg_studio_prefs`). */
class DataStorePkgPreferencesStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope,
    private val initialRetryDelayMs: Long = DEFAULT_INITIAL_RETRY_DELAY_MS,
    private val maxRetryDelayMs: Long = DEFAULT_MAX_RETRY_DELAY_MS,
) : PkgPreferencesStore {
    constructor(context: Context, scope: CoroutineScope) : this(context.applicationContext.pkgStudioDataStore, scope)

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val DEFAULT_OUTPUT_DIR = stringPreferencesKey("default_output_dir")
        val NATIVE_THREADS = intPreferencesKey("native_threads")
        val PERFORMANCE_POLICY = stringPreferencesKey("performance_policy")
        val BACKUP_SFO = booleanPreferencesKey("backup_sfo_on_save")
        val SAVE_MANIFEST = booleanPreferencesKey("save_repack_manifest")
        val CONSOLES_JSON = stringPreferencesKey("consoles_json")
        val ACTIVE_CONSOLE_ID = stringPreferencesKey("active_console_id")
        val CONSOLE_HOST = stringPreferencesKey("console_host")
        val CONSOLE_PORT = intPreferencesKey("console_port")
        val LAN_LOADER_PORT = intPreferencesKey("lan_loader_port")
        val LAN_LOG_PORT = intPreferencesKey("lan_log_port")
        val COLOR_PALETTE = stringPreferencesKey("color_palette")
        val APP_LANGUAGE = stringPreferencesKey("app_language")
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val SHOW_WMAN_SHORTCUT = booleanPreferencesKey("show_wman_shortcut")
        val AUTO_CHECK_APP_UPDATES = booleanPreferencesKey("auto_check_app_updates")
        val COMPLETION_NOTIFICATIONS = booleanPreferencesKey("completion_notifications")
        val SILENT_COMPLETION_NOTIFICATIONS = booleanPreferencesKey("silent_completion_notifications")
        val PURE_BLACK = booleanPreferencesKey("pure_black")
        val MODULE_ORDER = stringPreferencesKey("module_order")
        val DISABLED_MODULE_IDS = stringPreferencesKey("disabled_module_ids")
        val LAST_NOTIFIED_APP_VERSION = stringPreferencesKey("last_notified_app_version")
        val NOTIFIED_MODULE_UPDATES = stringPreferencesKey("notified_module_updates")
        val LAST_SAVE_LIBRARY_URI_OR_PATH = stringPreferencesKey("last_save_library_uri_or_path")
        val SAF_TREE_URI = stringPreferencesKey("saf_tree_uri")
        val RECENT_PATHS = stringPreferencesKey("recent_package_paths")
        val RECENT_ISO_PATHS = stringPreferencesKey("recent_iso_paths")
        val RECENT_SAVE_PATHS = stringPreferencesKey("recent_save_paths")
        val TELEMETRY = stringPreferencesKey("performance_telemetry")
        val TASK_HISTORY = stringPreferencesKey("task_history_json")
        val INTERNAL_WRITE_SEQ = longPreferencesKey("__celldroid_write_seq")
    }

    private val stateLock = Any()
    private val defaults = AppPreferences()
    private val nextWriteSeq = AtomicLong(0L)

    private var highestAppliedSeq: Long = 0L
    private var nextDisabledSnapshotSeq: Long = 0L
    private var hasLoadedValidSnapshot: Boolean = false
    private var lastValidDisabledModuleIds: Set<String> = emptySet()

    @Volatile
    private var lastValidRawPreferences: Preferences? = null

    private val _isLoaded = MutableStateFlow(false)
    override val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val _loadError = MutableStateFlow<Throwable?>(null)
    override val loadError: StateFlow<Throwable?> = _loadError.asStateFlow()

    private val _preferences = MutableStateFlow(defaults)
    override val preferences: StateFlow<AppPreferences> = _preferences.asStateFlow()

    private val _disabledModulesSnapshot = MutableStateFlow(
        DisabledModulesSnapshot(ids = defaults.disabledModuleIds, sequence = 0L),
    )
    override val disabledModulesSnapshot: StateFlow<DisabledModulesSnapshot> = _disabledModulesSnapshot.asStateFlow()

    private val _safTreeUri = MutableStateFlow<String?>(null)
    override val safTreeUri: StateFlow<String?> = _safTreeUri.asStateFlow()

    private val _recentPackagePaths = MutableStateFlow<List<String>>(emptyList())
    override val recentPackagePaths: StateFlow<List<String>> = _recentPackagePaths.asStateFlow()

    private val _recentIsoPaths = MutableStateFlow<List<String>>(emptyList())
    override val recentIsoPaths: StateFlow<List<String>> = _recentIsoPaths.asStateFlow()

    private val _recentSavePaths = MutableStateFlow<List<String>>(emptyList())
    override val recentSavePaths: StateFlow<List<String>> = _recentSavePaths.asStateFlow()

    private val _taskHistory = MutableStateFlow<List<PkgTaskUi>>(emptyList())
    override val taskHistory: StateFlow<List<PkgTaskUi>> = _taskHistory.asStateFlow()

    init {
        scope.launch {
            var consecutiveFailures = 0
            while (currentCoroutineContext().isActive) {
                try {
                    dataStore.data.collect { raw ->
                        consecutiveFailures = 0
                        applySnapshotFromRead(raw)
                    }
                    break
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: IOException) {
                    // Nunca limpa disabledModuleIds nem destrava isLoaded em erro; retenta com backoff progressivo.
                    synchronized(stateLock) {
                        _loadError.value = error
                    }
                    val shift = consecutiveFailures.coerceAtMost(6)
                    consecutiveFailures++
                    val delayMs = (initialRetryDelayMs.coerceAtLeast(1L) shl shift)
                        .coerceAtMost(maxRetryDelayMs.coerceAtLeast(1L))
                    delay(delayMs)
                }
            }
        }
    }

    private fun applySnapshotFromRead(raw: Preferences) {
        synchronized(stateLock) {
            val rawSeq = raw[Keys.INTERNAL_WRITE_SEQ] ?: 0L
            nextWriteSeq.updateAndGet { cur -> maxOf(cur, rawSeq) }
            if (rawSeq < highestAppliedSeq) {
                val corruptErr = checkDisabledCorruption(raw)
                if (corruptErr != null) {
                    _loadError.value = corruptErr
                }
                // Leitura antiga retomando após escrita mais recente: nunca sobrescrever estado mais novo.
                return
            }
            if (rawSeq > 0L && rawSeq == highestAppliedSeq) {
                val corruptErr = checkDisabledCorruption(raw)
                if (corruptErr != null) {
                    _loadError.value = corruptErr
                    return
                }
                val decodedDisabled = runCatching {
                    PkgHistoryCodec.decodeDisabledModuleIdsOrThrow(raw[Keys.DISABLED_MODULE_IDS]).orEmpty()
                }
                val readErr = decodedDisabled.mapCatching { ids ->
                    readPreferences(raw, resolvedDisabledIds = ids)
                }.exceptionOrNull()
                if (readErr != null) {
                    _loadError.value = readErr
                } else {
                    _loadError.value = null
                }
                // Mesma escrita já aplicada em applySnapshotFromWrite: não incrementar sequence novamente.
                return
            }
            if (rawSeq == 0L && hasLoadedValidSnapshot && raw == lastValidRawPreferences) {
                val corruptErr = checkDisabledCorruption(raw)
                if (corruptErr != null) {
                    _loadError.value = corruptErr
                    return
                }
                val decodedDisabled = runCatching {
                    PkgHistoryCodec.decodeDisabledModuleIdsOrThrow(raw[Keys.DISABLED_MODULE_IDS]).orEmpty()
                }
                val readErr = decodedDisabled.mapCatching { ids ->
                    readPreferences(raw, resolvedDisabledIds = ids)
                }.exceptionOrNull()
                if (readErr != null) {
                    _loadError.value = readErr
                } else {
                    _loadError.value = null
                }
                return
            }
            if (applySnapshotLocked(raw)) {
                highestAppliedSeq = rawSeq
            }
        }
    }

    private fun applySnapshotFromWrite(updated: Preferences, committedSeq: Long) {
        synchronized(stateLock) {
            val effectiveSeq = maxOf(committedSeq, updated[Keys.INTERNAL_WRITE_SEQ] ?: 0L)
            nextWriteSeq.updateAndGet { cur -> maxOf(cur, effectiveSeq) }
            if (effectiveSeq > 0L && effectiveSeq <= highestAppliedSeq) {
                // Já aplicada por escrita mais recente ou pelo coletor de dataStore.data desta mesma escrita.
                return
            }
            if (applySnapshotLocked(updated)) {
                highestAppliedSeq = effectiveSeq
            }
        }
    }

    private fun checkDisabledCorruption(raw: Preferences): Throwable? {
        val decoded = runCatching {
            PkgHistoryCodec.decodeDisabledModuleIdsOrThrow(raw[Keys.DISABLED_MODULE_IDS])
        }
        val err = decoded.exceptionOrNull()
        if (err != null) return err
        return runCatching {
            PkgPreferencesRules.sanitizeDisabledModuleIds(decoded.getOrNull().orEmpty())
        }.exceptionOrNull()
    }

    private fun applySnapshotLocked(raw: Preferences): Boolean {
        val decodedDisabled = runCatching {
            PkgHistoryCodec.decodeDisabledModuleIdsOrThrow(raw[Keys.DISABLED_MODULE_IDS])
        }
        if (decodedDisabled.isFailure) {
            val err = decodedDisabled.exceptionOrNull()
                ?: PreferencesCorruptionException("JSON inválido em disabled_module_ids")
            _loadError.value = err
            if (hasLoadedValidSnapshot) {
                _preferences.value = readPreferences(raw, resolvedDisabledIds = lastValidDisabledModuleIds)
                _safTreeUri.value = raw[Keys.SAF_TREE_URI]
                _recentPackagePaths.value = PkgHistoryCodec.decodeStrings(raw[Keys.RECENT_PATHS])
                _recentIsoPaths.value = PkgHistoryCodec.decodeStrings(raw[Keys.RECENT_ISO_PATHS])
                _recentSavePaths.value = PkgHistoryCodec.decodeStrings(raw[Keys.RECENT_SAVE_PATHS])
                _taskHistory.value = PkgHistoryCodec.decodeHistory(raw[Keys.TASK_HISTORY])
            }
            return false
        }

        val cleanPrefs = try {
            readPreferences(raw, resolvedDisabledIds = decodedDisabled.getOrNull().orEmpty())
        } catch (err: PreferencesCorruptionException) {
            _loadError.value = err
            return false
        }
        val snapshotSeq = ++nextDisabledSnapshotSeq
        hasLoadedValidSnapshot = true
        lastValidDisabledModuleIds = cleanPrefs.disabledModuleIds
        lastValidRawPreferences = raw
        _loadError.value = null
        _preferences.value = cleanPrefs
        _disabledModulesSnapshot.value = DisabledModulesSnapshot(
            ids = cleanPrefs.disabledModuleIds,
            sequence = snapshotSeq,
        )
        _safTreeUri.value = raw[Keys.SAF_TREE_URI]
        _recentPackagePaths.value = PkgHistoryCodec.decodeStrings(raw[Keys.RECENT_PATHS])
        _recentIsoPaths.value = PkgHistoryCodec.decodeStrings(raw[Keys.RECENT_ISO_PATHS])
        _recentSavePaths.value = PkgHistoryCodec.decodeStrings(raw[Keys.RECENT_SAVE_PATHS])
        _taskHistory.value = PkgHistoryCodec.decodeHistory(raw[Keys.TASK_HISTORY])
        _isLoaded.value = true
        return true
    }

    private suspend fun runSerializedEdit(
        block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit,
    ): Preferences {
        var committedSeq = 0L
        val updated = dataStore.edit { p ->
            block(p)
            val prevSeq = p[Keys.INTERNAL_WRITE_SEQ] ?: 0L
            val assigned = maxOf(nextWriteSeq.incrementAndGet(), prevSeq + 1L)
            nextWriteSeq.updateAndGet { cur -> maxOf(cur, assigned) }
            committedSeq = assigned
            p[Keys.INTERNAL_WRITE_SEQ] = assigned
        }
        applySnapshotFromWrite(updated, committedSeq)
        return updated
    }

    override suspend fun awaitInitialLoad() {
        if (_isLoaded.value) return
        _isLoaded.first { it }
    }

    override suspend fun awaitLoadedPreferences(): AppPreferences {
        awaitInitialLoad()
        return _preferences.value
    }

    override suspend fun readTelemetryJson(): String? {
        val raw = try {
            dataStore.data.first().also(::applySnapshotFromRead)
        } catch (error: IOException) {
            synchronized(stateLock) {
                _loadError.value = error
                lastValidRawPreferences
            }
        }
        return (synchronized(stateLock) { lastValidRawPreferences } ?: raw)?.get(Keys.TELEMETRY)
    }

    override suspend fun saveTelemetryJson(json: String?) {
        runSerializedEdit { p ->
            if (json == null) p.remove(Keys.TELEMETRY) else p[Keys.TELEMETRY] = json
        }
    }

    private fun readPreferencesForMutation(p: Preferences): AppPreferences {
        val fallbackDisabled = synchronized(stateLock) {
            if (hasLoadedValidSnapshot) lastValidDisabledModuleIds else null
        }
        val resolvedDisabled = try {
            PkgHistoryCodec.decodeDisabledModuleIdsOrThrow(p[Keys.DISABLED_MODULE_IDS]).orEmpty()
        } catch (e: PreferencesCorruptionException) {
            fallbackDisabled ?: throw e
        }
        return readPreferences(p, resolvedDisabledIds = resolvedDisabled)
    }

    private fun readPreferences(
        p: Preferences,
        resolvedDisabledIds: Set<String>,
    ): AppPreferences = PkgPreferencesRules.sanitize(
        AppPreferences(
            themeMode = p[Keys.THEME_MODE]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: defaults.themeMode,
            dynamicColor = p[Keys.DYNAMIC_COLOR] ?: defaults.dynamicColor,
            defaultOutputDir = p[Keys.DEFAULT_OUTPUT_DIR] ?: defaults.defaultOutputDir,
            nativeThreads = p[Keys.NATIVE_THREADS] ?: defaults.nativeThreads,
            performancePolicy = p[Keys.PERFORMANCE_POLICY]?.let {
                runCatching { PkgPerformancePolicy.valueOf(it) }.getOrNull()
            } ?: defaults.performancePolicy,
            backupSfoOnSave = p[Keys.BACKUP_SFO] ?: defaults.backupSfoOnSave,
            saveRepackManifest = p[Keys.SAVE_MANIFEST] ?: defaults.saveRepackManifest,
            consoles = PkgHistoryCodec.decodeConsoles(p[Keys.CONSOLES_JSON]),
            activeConsoleId = p[Keys.ACTIVE_CONSOLE_ID],
            consoleHost = p[Keys.CONSOLE_HOST] ?: defaults.consoleHost,
            consolePort = p[Keys.CONSOLE_PORT] ?: defaults.consolePort,
            lanLoaderPort = p[Keys.LAN_LOADER_PORT] ?: defaults.lanLoaderPort,
            lanLogPort = p[Keys.LAN_LOG_PORT] ?: defaults.lanLogPort,
            colorPalette = p[Keys.COLOR_PALETTE]?.let {
                runCatching { ColorPalettePreset.valueOf(it) }.getOrNull()
            } ?: defaults.colorPalette,
            appLanguage = p[Keys.APP_LANGUAGE]?.let {
                runCatching { AppLanguage.valueOf(it) }.getOrNull()
            } ?: defaults.appLanguage,
            onboardingCompleted = p[Keys.ONBOARDING_COMPLETED] ?: defaults.onboardingCompleted,
            showWmanShortcut = p[Keys.SHOW_WMAN_SHORTCUT] ?: defaults.showWmanShortcut,
            autoCheckAppUpdates = p[Keys.AUTO_CHECK_APP_UPDATES] ?: defaults.autoCheckAppUpdates,
            completionNotificationsEnabled = p[Keys.COMPLETION_NOTIFICATIONS] ?: defaults.completionNotificationsEnabled,
            silentCompletionNotifications = p[Keys.SILENT_COMPLETION_NOTIFICATIONS] ?: defaults.silentCompletionNotifications,
            pureBlack = p[Keys.PURE_BLACK] ?: defaults.pureBlack,
            moduleOrder = PkgHistoryCodec.decodeStrings(p[Keys.MODULE_ORDER]),
            disabledModuleIds = resolvedDisabledIds,
            lastNotifiedAppVersion = p[Keys.LAST_NOTIFIED_APP_VERSION],
            notifiedModuleUpdates = PkgHistoryCodec.decodeStrings(p[Keys.NOTIFIED_MODULE_UPDATES]).toSet(),
            lastSaveLibraryUriOrPath = p[Keys.LAST_SAVE_LIBRARY_URI_OR_PATH],
        ),
    )

    override suspend fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        runSerializedEdit { p ->
            writePreferences(p, PkgPreferencesRules.sanitize(transform(readPreferencesForMutation(p))))
        }
    }

    override suspend fun upsertConsole(profile: ConsoleProfile) {
        runSerializedEdit { p ->
            writePreferences(p, PkgPreferencesRules.upsertConsole(readPreferencesForMutation(p), profile))
        }
    }

    override suspend fun upsertAndActivateConsole(profile: ConsoleProfile) {
        runSerializedEdit { p ->
            val cur = readPreferencesForMutation(p)
            writePreferences(
                p,
                PkgPreferencesRules.setActiveConsole(
                    PkgPreferencesRules.upsertConsole(cur, profile),
                    profile.id,
                ),
            )
        }
    }

    override suspend fun removeConsole(id: String) {
        runSerializedEdit { p ->
            writePreferences(p, PkgPreferencesRules.removeConsole(readPreferencesForMutation(p), id))
        }
    }

    override suspend fun setActiveConsole(id: String) {
        runSerializedEdit { p ->
            writePreferences(p, PkgPreferencesRules.setActiveConsole(readPreferencesForMutation(p), id))
        }
    }

    private fun writePreferences(p: androidx.datastore.preferences.core.MutablePreferences, next: AppPreferences) {
        p[Keys.THEME_MODE] = next.themeMode.name
        p[Keys.DYNAMIC_COLOR] = next.dynamicColor
        p[Keys.DEFAULT_OUTPUT_DIR] = next.defaultOutputDir
        p[Keys.NATIVE_THREADS] = next.nativeThreads
        p[Keys.PERFORMANCE_POLICY] = next.performancePolicy.name
        p[Keys.BACKUP_SFO] = next.backupSfoOnSave
        p[Keys.SAVE_MANIFEST] = next.saveRepackManifest
        p[Keys.CONSOLES_JSON] = PkgHistoryCodec.encodeConsoles(next.consoles.map { it.copy(isActive = false) })
        if (next.activeConsoleId != null) {
            p[Keys.ACTIVE_CONSOLE_ID] = next.activeConsoleId
        } else {
            p.remove(Keys.ACTIVE_CONSOLE_ID)
        }
        p[Keys.CONSOLE_HOST] = next.consoleHost
        p[Keys.CONSOLE_PORT] = next.consolePort
        p[Keys.LAN_LOADER_PORT] = next.lanLoaderPort
        p[Keys.LAN_LOG_PORT] = next.lanLogPort
        p[Keys.COLOR_PALETTE] = next.colorPalette.name
        p[Keys.APP_LANGUAGE] = next.appLanguage.name
        p[Keys.ONBOARDING_COMPLETED] = next.onboardingCompleted
        p[Keys.SHOW_WMAN_SHORTCUT] = next.showWmanShortcut
        p[Keys.AUTO_CHECK_APP_UPDATES] = next.autoCheckAppUpdates
        p[Keys.COMPLETION_NOTIFICATIONS] = next.completionNotificationsEnabled
        p[Keys.SILENT_COMPLETION_NOTIFICATIONS] = next.silentCompletionNotifications
        p[Keys.PURE_BLACK] = next.pureBlack
        if (next.moduleOrder.isNotEmpty()) {
            p[Keys.MODULE_ORDER] = PkgHistoryCodec.encodeStrings(next.moduleOrder)
        } else {
            p.remove(Keys.MODULE_ORDER)
        }
        if (next.disabledModuleIds.isNotEmpty()) {
            p[Keys.DISABLED_MODULE_IDS] = PkgHistoryCodec.encodeStrings(next.disabledModuleIds.toList())
        } else {
            p.remove(Keys.DISABLED_MODULE_IDS)
        }
        if (next.lastNotifiedAppVersion != null) {
            p[Keys.LAST_NOTIFIED_APP_VERSION] = next.lastNotifiedAppVersion
        } else {
            p.remove(Keys.LAST_NOTIFIED_APP_VERSION)
        }
        if (next.notifiedModuleUpdates.isNotEmpty()) {
            p[Keys.NOTIFIED_MODULE_UPDATES] = PkgHistoryCodec.encodeStrings(next.notifiedModuleUpdates.toList())
        } else {
            p.remove(Keys.NOTIFIED_MODULE_UPDATES)
        }
        if (next.lastSaveLibraryUriOrPath != null) {
            p[Keys.LAST_SAVE_LIBRARY_URI_OR_PATH] = next.lastSaveLibraryUriOrPath
        } else {
            p.remove(Keys.LAST_SAVE_LIBRARY_URI_OR_PATH)
        }
    }

    override suspend fun setSafTreeUri(uri: String?) {
        runSerializedEdit { p -> if (uri == null) p.remove(Keys.SAF_TREE_URI) else p[Keys.SAF_TREE_URI] = uri }
    }

    override suspend fun recordRecentPackage(path: String) {
        runSerializedEdit { p ->
            val next = PkgPreferencesRules.addRecent(PkgHistoryCodec.decodeStrings(p[Keys.RECENT_PATHS]), path)
            p[Keys.RECENT_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun removeRecentPackage(path: String) {
        runSerializedEdit { p ->
            val next = PkgHistoryCodec.decodeStrings(p[Keys.RECENT_PATHS]).filter { it != path }
            p[Keys.RECENT_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun addRecentIsoPath(path: String) {
        runSerializedEdit { p ->
            val next = PkgPreferencesRules.addRecentIso(PkgHistoryCodec.decodeStrings(p[Keys.RECENT_ISO_PATHS]), path)
            p[Keys.RECENT_ISO_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun removeRecentIsoPath(path: String) {
        val clean = path.trim()
        runSerializedEdit { p ->
            val next = PkgHistoryCodec.decodeStrings(p[Keys.RECENT_ISO_PATHS]).filter { it != path && it != clean }
            p[Keys.RECENT_ISO_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun clearRecentIsoPaths() {
        runSerializedEdit { p -> p.remove(Keys.RECENT_ISO_PATHS) }
    }

    override suspend fun addRecentSavePath(path: String) {
        runSerializedEdit { p ->
            val next = PkgPreferencesRules.addRecentSave(PkgHistoryCodec.decodeStrings(p[Keys.RECENT_SAVE_PATHS]), path)
            p[Keys.RECENT_SAVE_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun removeRecentSavePath(path: String) {
        val clean = path.trim()
        runSerializedEdit { p ->
            val next = PkgHistoryCodec.decodeStrings(p[Keys.RECENT_SAVE_PATHS]).filter { it != path && it != clean }
            p[Keys.RECENT_SAVE_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun clearRecentSavePaths() {
        runSerializedEdit { p -> p.remove(Keys.RECENT_SAVE_PATHS) }
    }

    override suspend fun recordTaskHistory(task: PkgTaskUi) {
        runSerializedEdit { p ->
            val next = PkgPreferencesRules.addHistory(PkgHistoryCodec.decodeHistory(p[Keys.TASK_HISTORY]), task)
            p[Keys.TASK_HISTORY] = PkgHistoryCodec.encodeHistory(next)
        }
    }

    override suspend fun clearTaskHistory() {
        runSerializedEdit { p -> p.remove(Keys.TASK_HISTORY) }
    }

    companion object {
        internal const val DEFAULT_INITIAL_RETRY_DELAY_MS = 20L
        internal const val DEFAULT_MAX_RETRY_DELAY_MS = 2_000L
    }
}
