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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.zip.ZipInputStream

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
) {
    private class LoadedModule(
        val record: InstalledModuleRecord,
        val classLoader: ClassLoader,
        val instance: CellModule,
    )

    private val lock = Any()
    private val loaded = LinkedHashMap<String, LoadedModule>()

    /** Diretórios de versão cujo DEX foi mapeado nesta sessão (não podem ser apagados agora). */
    private val sessionLoadedDirs = HashSet<String>()
    private val stringsCache = HashMap<String, Map<String, String>>()

    @Volatile
    private var refreshedOnce = false

    private val _installedModules = MutableStateFlow<List<InstalledModuleRecord>>(emptyList())
    val installedModules: StateFlow<List<InstalledModuleRecord>> = _installedModules.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private val stringMapSerializer = MapSerializer(String.serializer(), String.serializer())

    /** Lê somente `current.json`/`manifest.json` de cada módulo e publica em [installedModules]. */
    fun refreshInstalled(): List<InstalledModuleRecord> {
        val records = installer.readInstalledRecords()
        _installedModules.value = records
        refreshedOnce = true
        return records
    }

    /** Chamar em `Application.onCreate()`, antes de qualquer carga de módulo. */
    fun cleanupPendingGc(): Int = installer.cleanupPendingGc()

    fun isLoaded(moduleId: String): Boolean = synchronized(lock) { moduleId in loaded }

    // ---- Instalação (atalhos que mantêm o estado coerente) ----

    fun installFromFile(cdkFile: File): InstalledModuleRecord = synchronized(lock) {
        afterInstall(installer.installFromFile(cdkFile, ::checkReplacement))
    }

    fun installFromStream(input: InputStream, fileName: String = "module.cdk"): InstalledModuleRecord =
        synchronized(lock) { afterInstall(installer.installFromStream(input, fileName, ::checkReplacement)) }

    private fun checkReplacement(record: InstalledModuleRecord) {
        val candidate = loadRecord(record)
        candidate.instance.onUnload()
    }

    private fun afterInstall(record: InstalledModuleRecord): InstalledModuleRecord {
        val previous = synchronized(lock) { loaded[record.manifest.id] }
        if (previous != null && previous.record.installDirPath != record.installDirPath) {
            unloadModule(record.manifest.id)
        }
        synchronized(lock) { stringsCache.keys.removeAll { it.startsWith(record.manifest.id + "|") } }
        refreshInstalled()
        return record
    }

    // ---- Carga ----

    fun loadModule(moduleId: String): CellModule = synchronized(lock) {
        loaded[moduleId]?.let { return it.instance }

        val record = installer.readCurrentRecord(moduleId)
            ?: throw IllegalStateException("Módulo não instalado: $moduleId")
        val module = loadRecord(record)
        loaded[moduleId] = module
        module.instance
    }

    private fun loadRecord(record: InstalledModuleRecord): LoadedModule {
        val moduleId = record.manifest.id
        val installDir = File(record.installDirPath)
        val dexJar = File(record.dexJarPath)

        val manifest = revalidate(moduleId, installDir, dexJar)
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
        return LoadedModule(record.copy(manifest = manifest), classLoader, instance)
    }

    private fun revalidate(moduleId: String, installDir: File, dexJar: File): ModuleManifest {
        val manifestFile = File(installDir, CdkModuleInstaller.MANIFEST_FILE)
        val sigFile = File(installDir, CdkModuleInstaller.SIGNATURE_FILE)
        if (!manifestFile.isFile || !sigFile.isFile || !dexJar.isFile) {
            throw CdkSecurityException("Instalação do módulo $moduleId incompleta")
        }
        if (sigFile.length() > 1024) throw CdkSecurityException("Assinatura instalada com tamanho inválido")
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
        val module = synchronized(lock) { loaded.remove(moduleId) } ?: return
        runCatching { module.instance.onUnload() }
    }

    /**
     * Remove o módulo: descarrega, apaga `current.json` e, se o DEX foi mapeado nesta sessão,
     * agenda o diretório em `pending_gc.json`; caso contrário apaga já.
     */
    fun uninstallModule(moduleId: String) {
        unloadModule(moduleId)
        val record = installer.readCurrentRecord(moduleId)
        installer.removeCurrentPointer(moduleId)
        if (record != null) {
            val wasMapped = synchronized(lock) { record.installDirPath in sessionLoadedDirs }
            if (wasMapped) installer.scheduleGc(record.installDirPath) else installer.deleteVersionDirNow(record.installDirPath)
        }
        synchronized(lock) { stringsCache.keys.removeAll { it.startsWith("$moduleId|") } }
        refreshInstalled()
    }

    // ---- Consultas ----

    fun findInstalledForExtension(extension: String): InstalledModuleRecord? {
        val wanted = normalizeExtension(extension)
        if (wanted.isEmpty()) return null
        val records = if (refreshedOnce) _installedModules.value else refreshInstalled()
        return records.firstOrNull { record ->
            record.manifest.supportedExtensions.any { normalizeExtension(it) == wanted }
        }
    }

    /**
     * Strings de `i18n/<locale>.json` com fallback: idioma exato → mesmo idioma em outra região →
     * `en-US` → `pt-BR`. Chaves ausentes no locale pedido herdam dos fallbacks.
     */
    fun readModuleStrings(moduleId: String, localeTag: String): Map<String, String> {
        val record = installer.readCurrentRecord(moduleId) ?: return emptyMap()
        val i18nDir = File(record.installDirPath, I18N_PREFIX.removeSuffix("/"))
        val cacheKey = "$moduleId|${record.installDirPath}|$localeTag"
        synchronized(lock) { stringsCache[cacheKey]?.let { return it } }

        val available = i18nDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".json") }
            .map { it.name.removeSuffix(".json") }
        val requested = localeTag.trim().replace('_', '-')
        val chain = buildList {
            if (isSafeLocaleTag(requested)) {
                available.firstOrNull { it.equals(requested, ignoreCase = true) }?.let(::add)
                val language = requested.substringBefore('-')
                available.firstOrNull { it.substringBefore('-').equals(language, ignoreCase = true) }?.let(::add)
            }
            add(I18N_EN_US_ENTRY.removePrefix(I18N_PREFIX).removeSuffix(".json"))
            add(I18N_PT_BR_ENTRY.removePrefix(I18N_PREFIX).removeSuffix(".json"))
        }.distinct()

        val merged = LinkedHashMap<String, String>()
        for (tag in chain.asReversed()) merged.putAll(loadStringsFile(File(i18nDir, "$tag.json")))
        synchronized(lock) { stringsCache[cacheKey] = merged }
        return merged
    }

    private fun loadStringsFile(file: File): Map<String, String> {
        if (!file.isFile || file.length() > MAX_I18N_BYTES) return emptyMap()
        return runCatching { json.decodeFromString(stringMapSerializer, file.readText(Charsets.UTF_8)) }
            .getOrDefault(emptyMap())
    }

    companion object {
        private const val MAX_I18N_BYTES = 512L * 1024

        internal fun normalizeExtension(extension: String): String =
            extension.trim().removePrefix(".").lowercase()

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
