package dev.celldroid.kit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.emptyPreferences
import java.io.IOException
import kotlinx.coroutines.flow.catch
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Preferências persistentes, recentes e histórico de tarefas do PKG Studio. */
interface PkgPreferencesStore {
    val preferences: StateFlow<AppPreferences>
    val safTreeUri: StateFlow<String?>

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
        )
    }

    fun upsertConsole(prefs: AppPreferences, profile: ConsoleProfile): AppPreferences {
        val current = sanitize(prefs)
        val cleanHost = dev.celldroid.core.net.ConsoleWebmanClient.sanitizeHost(profile.host)
        if (cleanHost.isEmpty()) return current
        val cleanPort = if (profile.port in 1..65535) profile.port else ConsoleProfile.DEFAULT_PORT
        val cleaned = profile.copy(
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
        val target = current.consoles.firstOrNull { it.id == id } ?: return current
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

    fun encodeStrings(values: List<String>): String = json.encodeToString(stringListSerializer, values)

    fun decodeStrings(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(stringListSerializer, text) }.getOrDefault(emptyList())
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
    @Volatile private var telemetry: String? = null
    override suspend fun readTelemetryJson(): String? = telemetry
    override suspend fun saveTelemetryJson(json: String?) { telemetry = json }

    private val _preferences = MutableStateFlow(PkgPreferencesRules.sanitize(initial))
    override val preferences: StateFlow<AppPreferences> = _preferences.asStateFlow()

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

    override suspend fun awaitLoadedPreferences(): AppPreferences = _preferences.value

    override suspend fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        _preferences.update { PkgPreferencesRules.sanitize(transform(it)) }
    }

    override suspend fun upsertConsole(profile: ConsoleProfile) {
        _preferences.update { PkgPreferencesRules.upsertConsole(it, profile) }
    }

    override suspend fun removeConsole(id: String) {
        _preferences.update { PkgPreferencesRules.removeConsole(it, id) }
    }

    override suspend fun setActiveConsole(id: String) {
        _preferences.update { PkgPreferencesRules.setActiveConsole(it, id) }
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

private val Context.pkgStudioDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pkg_studio_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** Implementação persistente sobre Jetpack DataStore (`pkg_studio_prefs`). */
class DataStorePkgPreferencesStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope,
) : PkgPreferencesStore {
    constructor(context: Context, scope: CoroutineScope) : this(context.applicationContext.pkgStudioDataStore, scope)

    private val safeData = dataStore.data.catch {
        if (it is IOException) emit(emptyPreferences()) else throw it
    }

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
        val SAF_TREE_URI = stringPreferencesKey("saf_tree_uri")
        val RECENT_PATHS = stringPreferencesKey("recent_package_paths")
        val RECENT_ISO_PATHS = stringPreferencesKey("recent_iso_paths")
        val RECENT_SAVE_PATHS = stringPreferencesKey("recent_save_paths")
        val TELEMETRY = stringPreferencesKey("performance_telemetry")
        val TASK_HISTORY = stringPreferencesKey("task_history_json")
    }

    override suspend fun readTelemetryJson(): String? = safeData.first()[Keys.TELEMETRY]

    override suspend fun saveTelemetryJson(json: String?) {
        dataStore.edit { p -> if (json == null) p.remove(Keys.TELEMETRY) else p[Keys.TELEMETRY] = json }
    }

    private val defaults = AppPreferences()

    override val preferences: StateFlow<AppPreferences> = safeData
        .map { p -> readPreferences(p) }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, defaults)

    override suspend fun awaitLoadedPreferences(): AppPreferences = readPreferences(safeData.first())

    override val safTreeUri: StateFlow<String?> = safeData
        .map { it[Keys.SAF_TREE_URI] }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, null)

    override val recentPackagePaths: StateFlow<List<String>> = safeData
        .map { it[Keys.RECENT_PATHS] }
        .distinctUntilChanged()
        .map { PkgHistoryCodec.decodeStrings(it) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val recentIsoPaths: StateFlow<List<String>> = safeData
        .map { it[Keys.RECENT_ISO_PATHS] }
        .distinctUntilChanged()
        .map { PkgHistoryCodec.decodeStrings(it) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val recentSavePaths: StateFlow<List<String>> = safeData
        .map { it[Keys.RECENT_SAVE_PATHS] }
        .distinctUntilChanged()
        .map { PkgHistoryCodec.decodeStrings(it) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val taskHistory: StateFlow<List<PkgTaskUi>> = safeData
        .map { it[Keys.TASK_HISTORY] }
        .distinctUntilChanged()
        .map { PkgHistoryCodec.decodeHistory(it) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun readPreferences(p: Preferences): AppPreferences = PkgPreferencesRules.sanitize(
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
        ),
    )

    override suspend fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        dataStore.edit { p ->
            writePreferences(p, PkgPreferencesRules.sanitize(transform(readPreferences(p))))
        }
    }

    override suspend fun upsertConsole(profile: ConsoleProfile) {
        dataStore.edit { p ->
            writePreferences(p, PkgPreferencesRules.upsertConsole(readPreferences(p), profile))
        }
    }

    override suspend fun removeConsole(id: String) {
        dataStore.edit { p ->
            writePreferences(p, PkgPreferencesRules.removeConsole(readPreferences(p), id))
        }
    }

    override suspend fun setActiveConsole(id: String) {
        dataStore.edit { p ->
            writePreferences(p, PkgPreferencesRules.setActiveConsole(readPreferences(p), id))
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
    }

    override suspend fun setSafTreeUri(uri: String?) {
        dataStore.edit { p -> if (uri == null) p.remove(Keys.SAF_TREE_URI) else p[Keys.SAF_TREE_URI] = uri }
    }

    override suspend fun recordRecentPackage(path: String) {
        dataStore.edit { p ->
            val next = PkgPreferencesRules.addRecent(PkgHistoryCodec.decodeStrings(p[Keys.RECENT_PATHS]), path)
            p[Keys.RECENT_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun removeRecentPackage(path: String) {
        dataStore.edit { p ->
            val next = PkgHistoryCodec.decodeStrings(p[Keys.RECENT_PATHS]).filter { it != path }
            p[Keys.RECENT_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun addRecentIsoPath(path: String) {
        dataStore.edit { p ->
            val next = PkgPreferencesRules.addRecentIso(PkgHistoryCodec.decodeStrings(p[Keys.RECENT_ISO_PATHS]), path)
            p[Keys.RECENT_ISO_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun removeRecentIsoPath(path: String) {
        val clean = path.trim()
        dataStore.edit { p ->
            val next = PkgHistoryCodec.decodeStrings(p[Keys.RECENT_ISO_PATHS]).filter { it != path && it != clean }
            p[Keys.RECENT_ISO_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun clearRecentIsoPaths() {
        dataStore.edit { p -> p.remove(Keys.RECENT_ISO_PATHS) }
    }

    override suspend fun addRecentSavePath(path: String) {
        dataStore.edit { p ->
            val next = PkgPreferencesRules.addRecentSave(PkgHistoryCodec.decodeStrings(p[Keys.RECENT_SAVE_PATHS]), path)
            p[Keys.RECENT_SAVE_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun removeRecentSavePath(path: String) {
        val clean = path.trim()
        dataStore.edit { p ->
            val next = PkgHistoryCodec.decodeStrings(p[Keys.RECENT_SAVE_PATHS]).filter { it != path && it != clean }
            p[Keys.RECENT_SAVE_PATHS] = PkgHistoryCodec.encodeStrings(next)
        }
    }

    override suspend fun clearRecentSavePaths() {
        dataStore.edit { p -> p.remove(Keys.RECENT_SAVE_PATHS) }
    }

    override suspend fun recordTaskHistory(task: PkgTaskUi) {
        dataStore.edit { p ->
            val next = PkgPreferencesRules.addHistory(PkgHistoryCodec.decodeHistory(p[Keys.TASK_HISTORY]), task)
            p[Keys.TASK_HISTORY] = PkgHistoryCodec.encodeHistory(next)
        }
    }

    override suspend fun clearTaskHistory() {
        dataStore.edit { p -> p.remove(Keys.TASK_HISTORY) }
    }
}
