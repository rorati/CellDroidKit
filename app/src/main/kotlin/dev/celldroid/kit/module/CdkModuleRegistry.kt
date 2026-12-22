package dev.celldroid.kit.module

import android.content.Context
import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.CellModule
import dev.celldroid.api.ModuleManifest
import dev.celldroid.runtime.CLASSES_DEX_ENTRY
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.I18N_EN_US_ENTRY
import dev.celldroid.runtime.I18N_PREFIX
import dev.celldroid.runtime.I18N_PT_BR_ENTRY
import dev.celldroid.runtime.ID_REGEX
import dev.celldroid.runtime.SIG_BLOB_SIZE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** Instalação de módulo detectada em estado corrompido (com teto criptográfico quando provável). */
data class CorruptModuleInstall(
    val moduleId: String,
    val highestVerifiedVersionCode: Int?,
    val rawDirName: String = moduleId,
)

/**
 * Registro de módulos instalados. O boot lê apenas manifestos ([refreshInstalled]); nenhum
 * `DexClassLoader` é criado até [loadModule]. Cada carga revalida assinatura e digest do DEX.
 */
class CdkModuleRegistry(
    private val context: Context,
    private val installer: CdkModuleInstaller,
    private val verifier: CdkSignatureVerifier,
    private val hostClassLoader: ClassLoader = CdkModuleRegistry::class.java.classLoader!!,
    private val dexLoaderFactory: (File, ClassLoader) -> ClassLoader = { dexJar, parent ->
        dalvik.system.DexClassLoader(dexJar.absolutePath, null, null, parent)
    },
    initialDisabledStateReady: Boolean = false,
) {
    private class LoadedModule(
        val record: InstalledModuleRecord,
        val classLoader: ClassLoader,
        val instance: CellModule,
    )

    private data class ModuleInstallKey(
        val moduleId: String,
        val installDirPath: String,
    )

    private data class ModuleStringsCacheKey(
        val moduleId: String,
        val installDirPath: String,
        val localeTag: String,
    )

    private val lock = Any()
    private val bootstrapLock = Any()
    private val bootstrapReady = CompletableDeferred<Unit>()
    private var bootstrapJob: Job? = null

    @Volatile
    private var bootstrapCompleted = false

    private var lastDisabledSequence: Long = -1L
    private var persistedDisabledIds: Set<String> = emptySet()
    private val pendingLocalDisabledIds = LinkedHashSet<String>()
    private val awaitingCollectorConfirmDisableIds = LinkedHashSet<String>()
    private val loaded = LinkedHashMap<String, LoadedModule>()

    /** Diretórios de versão cujo DEX foi mapeado nesta sessão (não podem ser apagados agora). */
    private val sessionLoadedDirs = HashSet<String>()
    private val verifiedRecordsById = LinkedHashMap<String, InstalledModuleRecord>()
    private val i18nBundlesByInstall = HashMap<ModuleInstallKey, Map<String, Map<String, String>>>()
    private val stringsCache = HashMap<ModuleStringsCacheKey, Map<String, String>>()

    @Volatile
    private var refreshedOnce = false

    private val _installedModules = MutableStateFlow<List<InstalledModuleRecord>>(emptyList())
    val installedModules: StateFlow<List<InstalledModuleRecord>> = _installedModules.asStateFlow()

    private val _corruptModules = MutableStateFlow<List<CorruptModuleInstall>>(emptyList())
    val corruptModules: StateFlow<List<CorruptModuleInstall>> = _corruptModules.asStateFlow()

    private val _disabledModuleIds = MutableStateFlow<Set<String>>(emptySet())
    val disabledModuleIds: StateFlow<Set<String>> = _disabledModuleIds.asStateFlow()

    private val _isDisabledStateReady = MutableStateFlow(initialDisabledStateReady)
    val isDisabledStateReady: StateFlow<Boolean> = _isDisabledStateReady.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private val stringMapSerializer = MapSerializer(String.serializer(), String.serializer())

    suspend fun awaitDisabledStateReady() {
        _isDisabledStateReady.first { it }
    }

    /**
     * Inicia `cleanupPendingGc()` + `refreshInstalled()` fora da main thread (`Dispatchers.IO`)
     * e conclui [bootstrapReady] mesmo em falhas não-fatais de I/O para evitar deadlocks.
     */
    fun startBootstrapAsync(scope: CoroutineScope): Job = synchronized(bootstrapLock) {
        if (bootstrapReady.isCompleted) {
            return CompletableDeferred(Unit)
        }
        bootstrapJob?.takeIf { it.isActive }?.let { return it }
        scope.launch(Dispatchers.IO) {
            runBootstrapOnce(forceRefresh = true)
        }.also { job ->
            bootstrapJob = job
            job.invokeOnCompletion { cause ->
                if (!bootstrapReady.isCompleted && cause !is CancellationException) {
                    bootstrapReady.complete(Unit)
                }
            }
        }
    }

    /** Aguarda o término do bootstrap inicial; se nunca iniciado, dispara-o em `Dispatchers.IO`. */
    suspend fun awaitBootstrapReady() {
        if (bootstrapReady.isCompleted) return
        val activeJob = synchronized(bootstrapLock) {
            if (bootstrapReady.isCompleted) return
            bootstrapJob?.takeIf { it.isActive }
        }
        if (activeJob != null) {
            activeJob.join()
            if (bootstrapReady.isCompleted) return
        }
        withContext(Dispatchers.IO) {
            runBootstrapOnce(forceRefresh = true)
        }
        bootstrapReady.await()
    }

    private fun runBootstrapOnce(forceRefresh: Boolean) {
        synchronized(lock) {
            ensureBootstrappedLocked(forceRefresh = forceRefresh)
        }
    }

    private fun ensureBootstrappedLocked(forceRefresh: Boolean) {
        if (bootstrapCompleted) return
        try {
            val cleaned = runCatching { installer.cleanupPendingGc(sessionLoadedDirs) }.getOrDefault(0)
            if (forceRefresh || !refreshedOnce || cleaned > 0) {
                runCatching { refreshInstalledLocked() }
            }
        } finally {
            bootstrapCompleted = true
            bootstrapReady.complete(Unit)
        }
    }

    /** Lê `current.json` e revalida `manifest.json`/`manifest.sig` de cada módulo, publicando em [installedModules] e [corruptModules]. */
    fun refreshInstalled(): List<InstalledModuleRecord> = synchronized(lock) {
        refreshInstalledLocked()
    }

    private fun refreshInstalledLocked(): List<InstalledModuleRecord> {
        val scan = installer.scanInstalled()
        val records = scan.installed
        val corrupt = scan.corrupt
        verifiedRecordsById.clear()
        val activeInstallKeys = HashSet<ModuleInstallKey>(records.size)
        for (record in records) {
            verifiedRecordsById[record.manifest.id] = record
            activeInstallKeys += ModuleInstallKey(record.manifest.id, record.installDirPath)
            runCatching { preloadModuleI18nLocked(record) }
        }
        val staleLoadedIds = loaded.entries
            .filter { (id, mod) -> verifiedRecordsById[id]?.installDirPath != mod.record.installDirPath }
            .map { it.key }
        for (staleId in staleLoadedIds) {
            val removed = loaded.remove(staleId) ?: continue
            runCatching { removed.instance.onUnload() }
        }
        i18nBundlesByInstall.keys.retainAll(activeInstallKeys)
        stringsCache.keys.removeAll { key -> ModuleInstallKey(key.moduleId, key.installDirPath) !in activeInstallKeys }
        _installedModules.value = records
        _corruptModules.value = corrupt
        refreshedOnce = true
        return records
    }

    /** Executa coleta diferida respeitando os diretórios mapeados nesta sessão. */
    fun cleanupPendingGc(): Int = synchronized(lock) {
        installer.cleanupPendingGc(sessionLoadedDirs)
    }

    fun isLoaded(moduleId: String): Boolean = synchronized(lock) { moduleId.trim() in loaded }

    // ---- Desativação e reativação sem desinstalar ----

    fun isDisabled(moduleId: String): Boolean = moduleId.trim() in _disabledModuleIds.value

    private fun updateDisabledModuleIdsLocked(): Set<String> {
        val combined = persistedDisabledIds + pendingLocalDisabledIds + awaitingCollectorConfirmDisableIds
        _disabledModuleIds.value = combined
        return combined
    }

    fun syncDisabledModules(ids: Set<String>, sequence: Long = Long.MAX_VALUE) {
        val normalized = normalizeModuleIds(ids)
        synchronized(lock) {
            if (sequence != Long.MAX_VALUE && sequence < lastDisabledSequence) {
                return
            }
            if (sequence != Long.MAX_VALUE) {
                lastDisabledSequence = maxOf(lastDisabledSequence, sequence)
            }
            persistedDisabledIds = normalized
            awaitingCollectorConfirmDisableIds.removeAll(normalized)
            val effectiveDisabled = updateDisabledModuleIdsLocked()
            _isDisabledStateReady.value = true
            for (disabledId in effectiveDisabled) {
                val removed = loaded.remove(disabledId) ?: continue
                runCatching { removed.instance.onUnload() }
            }
        }
    }

    fun markPendingLocalDisable(moduleId: String) {
        val cleanId = moduleId.trim()
        if (cleanId.isEmpty()) return
        synchronized(lock) {
            pendingLocalDisabledIds.add(cleanId)
            awaitingCollectorConfirmDisableIds.remove(cleanId)
            updateDisabledModuleIdsLocked()
            val removed = loaded.remove(cleanId)
            if (removed != null) {
                runCatching { removed.instance.onUnload() }
            }
        }
    }

    fun confirmPendingLocalDisablePersisted(moduleId: String, confirmedSequence: Long? = null) {
        val cleanId = moduleId.trim()
        if (cleanId.isEmpty()) return
        synchronized(lock) {
            if (confirmedSequence != null && confirmedSequence > 0L) {
                pendingLocalDisabledIds.remove(cleanId)
                awaitingCollectorConfirmDisableIds.remove(cleanId)
                if (confirmedSequence >= lastDisabledSequence) {
                    lastDisabledSequence = confirmedSequence
                    persistedDisabledIds = persistedDisabledIds + cleanId
                }
                val effectiveDisabled = updateDisabledModuleIdsLocked()
                if (cleanId in effectiveDisabled) {
                    val removed = loaded.remove(cleanId)
                    if (removed != null) {
                        runCatching { removed.instance.onUnload() }
                    }
                }
            } else {
                if (pendingLocalDisabledIds.remove(cleanId)) {
                    if (cleanId !in persistedDisabledIds) {
                        awaitingCollectorConfirmDisableIds.add(cleanId)
                    }
                    updateDisabledModuleIdsLocked()
                }
            }
        }
    }

    fun disableModule(moduleId: String) {
        markPendingLocalDisable(moduleId)
    }

    fun prepareEnableModuleStatic(moduleId: String): InstalledModuleRecord = synchronized(lock) {
        val cleanId = moduleId.trim()
        val record = try {
            installer.readVerifiedOrThrowIfCorrupt(cleanId)
        } catch (e: CdkSecurityException) {
            reclassifyOnVerificationFailureLocked(cleanId)
            throw e
        } ?: throw IllegalStateException("Módulo não instalado: $cleanId")
        val manifest = validateInstalledStaticLocked(record, reclassifyOnFailure = true)
        val verifiedRecord = record.copy(manifest = manifest)
        pendingLocalDisabledIds.add(cleanId)
        updateDisabledModuleIdsLocked()
        verifiedRecordsById[cleanId] = verifiedRecord
        preloadModuleI18nLocked(verifiedRecord)
        if (_corruptModules.value.any { it.moduleId == cleanId }) {
            _corruptModules.value = _corruptModules.value.filterNot { it.moduleId == cleanId }
        }
        if (_installedModules.value.none { it.manifest.id == cleanId }) {
            _installedModules.value = (_installedModules.value + verifiedRecord).sortedBy { it.manifest.id }
        }
        verifiedRecord
    }

    fun commitEnableModuleAfterPersist(
        moduleId: String,
        verifiedRecord: InstalledModuleRecord,
        confirmedSequence: Long? = null,
    ) {
        val cleanId = moduleId.trim()
        if (cleanId.isEmpty() || verifiedRecord.manifest.id != cleanId) {
            throw IllegalArgumentException("Registro inválido para ativação do módulo: $moduleId")
        }
        synchronized(lock) {
            if (_corruptModules.value.any { it.moduleId == cleanId }) {
                throw CdkSecurityException("Instalação do módulo $cleanId está corrompida")
            }
            val currentVerified = verifiedRecordsById[cleanId]
            val effectiveRecord = when {
                currentVerified == null -> {
                    val diskRecord = try {
                        installer.readVerifiedOrThrowIfCorrupt(cleanId)
                    } catch (e: CdkSecurityException) {
                        reclassifyOnVerificationFailureLocked(cleanId)
                        throw e
                    } ?: throw IllegalStateException("Módulo não instalado: $cleanId")
                    if (diskRecord.installDirPath == verifiedRecord.installDirPath) verifiedRecord else diskRecord
                }
                currentVerified.installDirPath != verifiedRecord.installDirPath &&
                    currentVerified.manifest.versionCode >= verifiedRecord.manifest.versionCode -> currentVerified
                else -> verifiedRecord
            }
            verifiedRecordsById[cleanId] = effectiveRecord
            preloadModuleI18nLocked(effectiveRecord)
            pendingLocalDisabledIds.remove(cleanId)
            awaitingCollectorConfirmDisableIds.remove(cleanId)
            persistedDisabledIds = persistedDisabledIds - cleanId
            if (confirmedSequence != null && confirmedSequence > 0L) {
                lastDisabledSequence = maxOf(lastDisabledSequence, confirmedSequence)
            }
            updateDisabledModuleIdsLocked()
        }
    }

    fun enableModule(moduleId: String): InstalledModuleRecord = synchronized(lock) {
        val verifiedRecord = prepareEnableModuleStatic(moduleId)
        commitEnableModuleAfterPersist(moduleId, verifiedRecord)
        verifiedRecord
    }

    // ---- Instalação (atalhos que mantêm o estado coerente) ----

    fun install(
        cdkFile: File,
        expectedModuleId: String? = null,
        expectedVersionCode: Int? = null,
        allowRepairCorruptInstall: Boolean = false,
    ): InstalledModuleRecord = installFromFile(
        cdkFile = cdkFile,
        expectedModuleId = expectedModuleId,
        expectedVersionCode = expectedVersionCode,
        allowRepairCorruptInstall = allowRepairCorruptInstall,
    )

    fun installFromFile(
        cdkFile: File,
        expectedModuleId: String? = null,
        expectedVersionCode: Int? = null,
        allowRepairCorruptInstall: Boolean = false,
    ): InstalledModuleRecord = synchronized(lock) {
        ensureBootstrappedLocked(forceRefresh = false)
        afterInstall(
            installer.installFromFile(
                cdkFile = cdkFile,
                checkUpdate = ::checkReplacement,
                expectedModuleId = expectedModuleId,
                expectedVersionCode = expectedVersionCode,
                allowRepairCorruptInstall = allowRepairCorruptInstall,
            ),
        )
    }

    fun installFromStream(
        input: InputStream,
        fileName: String = "module.cdk",
        expectedModuleId: String? = null,
        expectedVersionCode: Int? = null,
        allowRepairCorruptInstall: Boolean = false,
    ): InstalledModuleRecord = synchronized(lock) {
        ensureBootstrappedLocked(forceRefresh = false)
        afterInstall(
            installer.installFromStream(
                input = input,
                fileName = fileName,
                checkUpdate = ::checkReplacement,
                expectedModuleId = expectedModuleId,
                expectedVersionCode = expectedVersionCode,
                allowRepairCorruptInstall = allowRepairCorruptInstall,
            ),
        )
    }

    private fun checkReplacement(record: InstalledModuleRecord) {
        val manifest = validateInstalledStaticLocked(record, reclassifyOnFailure = false)
        // Módulo desativado (ou estado de desativação ainda não sincronizado): valida apenas
        // estaticamente assinatura, identidade, faixa de API e SHA-256 do DEX, sem abrir
        // DexClassLoader, instanciar a classe ou invocar onUnload().
        if (!_isDisabledStateReady.value || isDisabled(record.manifest.id)) {
            return
        }
        val candidate = instantiateValidatedRecord(record.copy(manifest = manifest))
        candidate.instance.onUnload()
    }

    private fun afterInstall(record: InstalledModuleRecord): InstalledModuleRecord {
        val id = record.manifest.id
        val previous = loaded.remove(id)
        if (previous != null) {
            runCatching { previous.instance.onUnload() }
        }
        i18nBundlesByInstall.keys.removeAll { it.moduleId == id && it.installDirPath != record.installDirPath }
        stringsCache.keys.removeAll { it.moduleId == id && it.installDirPath != record.installDirPath }
        refreshInstalledLocked()
        return record
    }

    // ---- Carga ----

    fun loadModule(moduleId: String): CellModule = synchronized(lock) {
        val cleanId = moduleId.trim()
        if (!_isDisabledStateReady.value) {
            throw IllegalStateException("Estado de ativação de módulos ainda não sincronizado: $cleanId")
        }
        ensureBootstrappedLocked(forceRefresh = false)
        if (isDisabled(cleanId)) {
            throw IllegalStateException("Módulo desativado: $cleanId")
        }
        val record = try {
            installer.readVerifiedOrThrowIfCorrupt(cleanId)
        } catch (e: CdkSecurityException) {
            reclassifyOnVerificationFailureLocked(cleanId)
            throw e
        } ?: run {
            val staleLoaded = loaded.remove(cleanId)
            if (staleLoaded != null) {
                runCatching { staleLoaded.instance.onUnload() }
            }
            throw IllegalStateException("Módulo não instalado: $cleanId")
        }

        val existing = loaded[cleanId]
        if (existing != null && existing.record.installDirPath == record.installDirPath) {
            validateInstalledStaticLocked(existing.record, reclassifyOnFailure = true)
            return existing.instance
        }
        if (existing != null) {
            loaded.remove(cleanId)
            runCatching { existing.instance.onUnload() }
        }

        val module = loadRecord(record)
        loaded[cleanId] = module
        module.instance
    }

    private fun loadRecord(record: InstalledModuleRecord): LoadedModule {
        val manifest = validateInstalledStaticLocked(record, reclassifyOnFailure = true)
        return instantiateValidatedRecord(record.copy(manifest = manifest))
    }

    internal fun validateInstalledStatic(record: InstalledModuleRecord): ModuleManifest = synchronized(lock) {
        validateInstalledStaticLocked(record, reclassifyOnFailure = true)
    }

    private fun validateInstalledStaticLocked(
        record: InstalledModuleRecord,
        reclassifyOnFailure: Boolean,
    ): ModuleManifest {
        val moduleId = record.manifest.id
        val installDir = File(record.installDirPath)
        val dexJar = File(record.dexJarPath)
        return try {
            val manifest = revalidate(moduleId, installDir, dexJar)
            if (manifest.versionCode != record.manifest.versionCode || manifest.version != record.manifest.version) {
                throw CdkSecurityException("Manifesto instalado diverge da versão registrada para $moduleId")
            }
            if (manifest.minApiVersion !in 1..CELLDROID_MODULE_API_VERSION ||
                manifest.maxApiVersion < manifest.minApiVersion
            ) {
                throw CdkSecurityException(
                    "Módulo instalado incompatível com a API do host: requer ${manifest.minApiVersion}..${manifest.maxApiVersion}, host oferece $CELLDROID_MODULE_API_VERSION",
                )
            }
            manifest
        } catch (e: CdkSecurityException) {
            if (reclassifyOnFailure) {
                reclassifyOnVerificationFailureLocked(moduleId)
            }
            throw e
        }
    }

    private fun reclassifyOnVerificationFailureLocked(moduleId: String) {
        val removed = loaded.remove(moduleId)
        if (removed != null) {
            runCatching { removed.instance.onUnload() }
        }
        runCatching { refreshInstalledLocked() }
    }

    private fun instantiateValidatedRecord(record: InstalledModuleRecord): LoadedModule {
        val manifest = record.manifest
        val moduleId = manifest.id
        val installDir = File(record.installDirPath)
        val dexJar = File(record.dexJarPath)
        val parent = FilteringApiClassLoader(hostClassLoader, moduleId)
        // A partir daqui o DEX pode estar mapeado: o diretório só pode sair via GC diferido.
        sessionLoadedDirs += installDir.absolutePath
        val classLoader = try {
            dexLoaderFactory(dexJar, parent)
        } catch (e: Throwable) {
            throw CdkSecurityException("Falha ao abrir o código do módulo $moduleId", e)
        }
        val instance = try {
            instantiate(manifest, classLoader)
        } catch (e: CdkSecurityException) {
            throw e
        } catch (e: Throwable) {
            throw CdkSecurityException("Falha ao iniciar o módulo $moduleId", e)
        }
        if (instance.id != manifest.id) {
            runCatching { instance.onUnload() }
            throw CdkSecurityException("Módulo declara id divergente do manifesto")
        }
        if (instance.apiVersion !in 1..CELLDROID_MODULE_API_VERSION ||
            instance.apiVersion !in manifest.minApiVersion..manifest.maxApiVersion
        ) {
            runCatching { instance.onUnload() }
            throw CdkSecurityException(
                "Módulo usa API ${instance.apiVersion}, host oferece $CELLDROID_MODULE_API_VERSION",
            )
        }
        return LoadedModule(record, classLoader, instance)
    }

    private fun revalidate(moduleId: String, installDir: File, dexJar: File): ModuleManifest {
        val manifestFile = File(installDir, CdkModuleInstaller.MANIFEST_FILE)
        val sigFile = File(installDir, CdkModuleInstaller.SIGNATURE_FILE)
        if (!manifestFile.isFile || !sigFile.isFile || !dexJar.isFile) {
            throw CdkSecurityException("Instalação do módulo $moduleId incompleta")
        }
        if (sigFile.length() != SIG_BLOB_SIZE.toLong()) {
            throw CdkSecurityException("Assinatura instalada com tamanho inválido")
        }
        val manifest = verifier.verifyInstalledManifest(manifestFile.readBytes(), sigFile.readBytes(), moduleId)

        val digest = manifest.files[CLASSES_DEX_ENTRY]
            ?: throw CdkSecurityException("Manifesto instalado não declara $CLASSES_DEX_ENTRY")
        val actual = sha256OfDexInJar(dexJar, digest.sizeBytes)
        if (!MessageDigest.isEqual(actual, hexToBytes(digest.sha256))) {
            throw CdkSecurityException("SHA-256 divergente no código instalado de $moduleId")
        }
        if (dexJar.canWrite()) {
            installer.protectReadOnly(dexJar)
            if (dexJar.canWrite()) throw CdkSecurityException("code.dex.jar gravável: carga recusada")
        }
        return manifest
    }

    /** O JAR instalado deve conter exatamente uma entrada `classes.dex`, do tamanho declarado. */
    private fun sha256OfDexInJar(dexJar: File, expectedSize: Long): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        try {
            ZipFile(dexJar).use { zipFile ->
                val entries = zipFile.entries().toList()
                if (entries.size != 1 || entries[0].name != CLASSES_DEX_ENTRY) {
                    throw CdkSecurityException("code.dex.jar com estrutura ZIP inválida")
                }
            }
            var found = false
            ZipInputStream(BufferedInputStream(dexJar.inputStream())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name != CLASSES_DEX_ENTRY || found) {
                        throw CdkSecurityException("code.dex.jar com conteúdo inesperado")
                    }
                    found = true
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > expectedSize) throw CdkSecurityException("classes.dex maior que o declarado")
                        sha.update(buffer, 0, n)
                    }
                    if (total != expectedSize) throw CdkSecurityException("classes.dex com tamanho divergente")
                    zip.closeEntry()
                }
            }
            if (!found) throw CdkSecurityException("code.dex.jar sem classes.dex")
        } catch (e: CdkSecurityException) {
            throw e
        } catch (e: Exception) {
            throw CdkSecurityException("code.dex.jar corrompido ou ilegível", e)
        }
        return sha.digest()
    }

    private fun instantiate(manifest: ModuleManifest, classLoader: ClassLoader): CellModule {
        val cls = Class.forName(manifest.entryClass, true, classLoader)
        if (!CellModule::class.java.isAssignableFrom(cls)) {
            throw CdkSecurityException("Classe de entrada não implementa o contrato de módulo")
        }
        // `object` Kotlin: usa a instância única; senão, construtor público sem argumentos.
        val singleton = runCatching { cls.getDeclaredField("INSTANCE") }.getOrNull()
            ?.takeIf { Modifier.isStatic(it.modifiers) && cls.isAssignableFrom(it.type) }
        val instance = singleton?.get(null) ?: cls.getConstructor().newInstance()
        return instance as CellModule
    }

    // ---- Descarga e remoção ----

    fun unloadModule(moduleId: String) {
        synchronized(lock) {
            val cleanId = moduleId.trim()
            val module = loaded.remove(cleanId) ?: return
            runCatching { module.instance.onUnload() }
        }
    }

    /**
     * Remove o módulo normalizado (verificado ou corrompido com id válido em [ID_REGEX]):
     * rejeita qualquer `moduleId` que mude após `trim()` ou viole [ID_REGEX], descarrega se ativo,
     * apaga `current.json` após gravar e verificar `.uninstalling`, e atualiza [installedModules]
     * e [corruptModules].
     */
    fun uninstall(moduleId: String): Boolean = synchronized(lock) {
        if (moduleId != moduleId.trim() || !ID_REGEX.matches(moduleId)) {
            throw CdkSecurityException("Identificador de módulo inválido: $moduleId")
        }
        val removed = loaded.remove(moduleId)
        if (removed != null) {
            runCatching { removed.instance.onUnload() }
        }
        val existed = installer.uninstallModuleFiles(moduleId, sessionLoadedDirs)
        verifiedRecordsById.remove(moduleId)
        i18nBundlesByInstall.keys.removeAll { it.moduleId == moduleId }
        stringsCache.keys.removeAll { it.moduleId == moduleId }
        val removedPending = pendingLocalDisabledIds.remove(moduleId)
        val removedAwaiting = awaitingCollectorConfirmDisableIds.remove(moduleId)
        val removedPersisted = moduleId in persistedDisabledIds
        if (removedPersisted) {
            persistedDisabledIds = persistedDisabledIds - moduleId
        }
        if (removedPending || removedAwaiting || removedPersisted) {
            updateDisabledModuleIdsLocked()
        }
        refreshInstalledLocked()
        existed
    }

    /**
     * Remove uma entrada corrompida pelo nome exato do diretório em `modules/` (sem `trim()`).
     * Se [rawDirName] corresponder a um identificador válido normalizado ([ID_REGEX]), delega a [uninstall];
     * caso contrário remove apenas `File(modulesRoot, rawDirName)` e atualiza [installedModules] e [corruptModules].
     */
    fun removeCorruptEntryExact(rawDirName: String): Boolean = synchronized(lock) {
        if (rawDirName == rawDirName.trim() && ID_REGEX.matches(rawDirName)) {
            return@synchronized uninstall(rawDirName)
        }
        val removed = installer.removeCorruptEntryExact(rawDirName)
        refreshInstalledLocked()
        removed
    }

    fun uninstallModule(moduleId: String) {
        uninstall(moduleId)
    }

    // ---- Consultas ----

    fun findInstalledForExtension(extension: String): InstalledModuleRecord? = synchronized(lock) {
        if (!_isDisabledStateReady.value) return null
        ensureBootstrappedLocked(forceRefresh = false)
        val wanted = normalizeExtension(extension)
        if (wanted.isEmpty()) return null
        val records = if (refreshedOnce) _installedModules.value else refreshInstalledLocked()
        val disabled = _disabledModuleIds.value
        records.firstOrNull { record ->
            record.manifest.id !in disabled &&
                record.manifest.supportedExtensions.any { normalizeExtension(it) == wanted }
        }
    }

    /**
     * Strings de `i18n/<locale>.json` com fallback: idioma exato → mesmo idioma em outra região →
     * `en-US` → `pt-BR`. Chaves ausentes no locale pedido herdam dos fallbacks.
     *
     * Servido a partir do cache em memória populado fora da thread principal em [refreshInstalled],
     * [install] e [enableModule], evitando releitura de disco e reverificação Ed25519 em recomposições.
     */
    fun readModuleStrings(moduleId: String, localeTag: String): Map<String, String> {
        val cleanId = moduleId.trim()
        if (cleanId.isEmpty()) return emptyMap()
        val requested = localeTag.trim().replace('_', '-')
        synchronized(lock) {
            val cachedRecord = verifiedRecordsById[cleanId]
            if (cachedRecord != null) {
                return resolveStringsFromMemoryLocked(cachedRecord, requested)
            }
            if (refreshedOnce) {
                return emptyMap()
            }
        }
        val fallbackRecord = installer.cachedRecordOrNull(cleanId)
            ?: installer.readCurrentRecord(cleanId)
            ?: return emptyMap()
        return synchronized(lock) {
            val effective = verifiedRecordsById.getOrPut(cleanId) { fallbackRecord }
            preloadModuleI18nLocked(effective)
            resolveStringsFromMemoryLocked(effective, requested)
        }
    }

    private fun preloadModuleI18nLocked(record: InstalledModuleRecord) {
        val installKey = ModuleInstallKey(record.manifest.id, record.installDirPath)
        val bundle = i18nBundlesByInstall.getOrPut(installKey) {
            val i18nDir = File(record.installDirPath, I18N_PREFIX.removeSuffix("/"))
            val map = LinkedHashMap<String, Map<String, String>>()
            for (file in i18nDir.listFiles().orEmpty()) {
                if (!file.isFile || !file.name.endsWith(".json")) continue
                val tag = file.name.removeSuffix(".json")
                if (isSafeLocaleTag(tag)) {
                    map[tag] = loadStringsFile(file)
                }
            }
            map
        }
        val prewarmLocales = LinkedHashSet<String>()
        prewarmLocales += DEFAULT_PREWARM_LOCALES
        runCatching { Locale.getDefault().toLanguageTag().trim().replace('_', '-') }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.let(prewarmLocales::add)
        prewarmLocales += bundle.keys
        for (locale in prewarmLocales) {
            resolveStringsWithBundleLocked(record.manifest.id, record.installDirPath, locale, bundle)
        }
    }

    private fun resolveStringsFromMemoryLocked(
        record: InstalledModuleRecord,
        requestedLocale: String,
    ): Map<String, String> {
        val cacheKey = ModuleStringsCacheKey(record.manifest.id, record.installDirPath, requestedLocale)
        stringsCache[cacheKey]?.let { return it }
        val installKey = ModuleInstallKey(record.manifest.id, record.installDirPath)
        val bundle = i18nBundlesByInstall[installKey] ?: run {
            preloadModuleI18nLocked(record)
            i18nBundlesByInstall[installKey].orEmpty()
        }
        return resolveStringsWithBundleLocked(record.manifest.id, record.installDirPath, requestedLocale, bundle)
    }

    private fun resolveStringsWithBundleLocked(
        moduleId: String,
        installDirPath: String,
        requestedLocale: String,
        bundle: Map<String, Map<String, String>>,
    ): Map<String, String> {
        val cacheKey = ModuleStringsCacheKey(moduleId, installDirPath, requestedLocale)
        stringsCache[cacheKey]?.let { return it }

        val available = bundle.keys
        val chain = buildList {
            if (isSafeLocaleTag(requestedLocale)) {
                available.firstOrNull { it.equals(requestedLocale, ignoreCase = true) }?.let(::add)
                val language = requestedLocale.substringBefore('-')
                available.firstOrNull { it.substringBefore('-').equals(language, ignoreCase = true) }?.let(::add)
            }
            available.firstOrNull { it.equals(EN_US_TAG, ignoreCase = true) }?.let(::add)
            available.firstOrNull { it.equals(PT_BR_TAG, ignoreCase = true) }?.let(::add)
        }.distinct()

        val merged = LinkedHashMap<String, String>()
        for (tag in chain.asReversed()) {
            merged.putAll(bundle[tag].orEmpty())
        }
        stringsCache[cacheKey] = merged
        return merged
    }

    private fun loadStringsFile(file: File): Map<String, String> {
        if (!file.isFile || file.length() > MAX_I18N_BYTES) return emptyMap()
        return runCatching { json.decodeFromString(stringMapSerializer, file.readText(Charsets.UTF_8)) }
            .getOrDefault(emptyMap())
    }

    companion object {
        private const val MAX_I18N_BYTES = 512L * 1024
        private val EN_US_TAG = I18N_EN_US_ENTRY.removePrefix(I18N_PREFIX).removeSuffix(".json")
        private val PT_BR_TAG = I18N_PT_BR_ENTRY.removePrefix(I18N_PREFIX).removeSuffix(".json")
        private val DEFAULT_PREWARM_LOCALES = listOf("pt-BR", "en-US", "es")

        internal fun normalizeExtension(extension: String): String =
            extension.trim().removePrefix(".").lowercase()

        private fun normalizeModuleIds(ids: Set<String>): Set<String> {
            if (ids.isEmpty()) return emptySet()
            val out = LinkedHashSet<String>(ids.size)
            for (raw in ids) {
                val clean = raw.trim()
                if (clean.isNotEmpty()) out += clean
            }
            return out
        }

        private fun isSafeLocaleTag(tag: String): Boolean =
            tag.isNotEmpty() && tag.length <= 35 && !tag.startsWith("-") &&
                tag.all { (it.isLetterOrDigit() && it.code < 128) || it == '-' }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = ((Character.digit(hex[2 * i], 16) shl 4) or Character.digit(hex[2 * i + 1], 16)).toByte()
            }
            return out
        }
    }
}
