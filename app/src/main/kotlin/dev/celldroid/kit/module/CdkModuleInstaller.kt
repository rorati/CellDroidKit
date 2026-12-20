package dev.celldroid.kit.module

import android.content.Context
import dev.celldroid.api.ModuleManifest
import dev.celldroid.runtime.CLASSES_DEX_ENTRY
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.I18N_PREFIX
import dev.celldroid.runtime.SIG_BLOB_SIZE
import dev.celldroid.runtime.VerifiedCdkArchive
import dev.celldroid.runtime.encodeSignatureBlob
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Módulo instalado (somente metadados; nenhum DEX é carregado para montá-lo). */
@Serializable
data class InstalledModuleRecord(
    val manifest: ModuleManifest,
    val installDirPath: String,
    val dexJarPath: String,
    val installedAtEpochMs: Long,
)

/** Diretório de versão aguardando remoção no próximo início do app. */
@Serializable
private data class PendingGcEntry(val path: String)

/** Ponteiro `current.json` de `modules/<id>/` para a versão ativa. */
@Serializable
private data class CurrentPointer(
    val versionDir: String,
    val installedAtEpochMs: Long,
)

/**
 * Instala módulos `.cdk` verificados em `noBackupFilesDir/modules/<id>/<versionCode>-<version>/`.
 *
 * Layout de cada versão: `manifest.json`, `manifest.sig`, `i18n/<locale>.json` e `code.dex.jar`
 * (ZIP com o `classes.dex` verificado, somente leitura `0444`, exigência de carregamento dinâmico
 * de código no Android 14+). `current.json` aponta para a versão ativa. Versões substituídas não
 * são apagadas na sessão corrente (um DEX mapeado em memória cujo arquivo some pode gerar
 * `SIGBUS`): vão para `pending_gc.json` e são removidas por [cleanupPendingGc] no próximo início.
 */
class CdkModuleInstaller(
    private val context: Context,
    private val verifier: CdkSignatureVerifier,
    private val maxArchiveBytes: Long = 16L * 1024 * 1024L,
    private val modulesRootDir: File = File(context.noBackupFilesDir, "modules"),
    private val stagingRootDir: File = File(context.cacheDir, "cdk_staging"),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val pendingSerializer = ListSerializer(PendingGcEntry.serializer())

    val rootDir: File get() = modulesRootDir

    // ---- Instalação ----

    fun installFromFile(
        cdkFile: File,
        checkUpdate: ((InstalledModuleRecord) -> Unit)? = null,
    ): InstalledModuleRecord {
        val verified = verifier.verifyCdkFile(cdkFile, maxArchiveBytes)
        return synchronized(lock) { writeInstall(verified, checkUpdate) }
    }

    /** Copia [input] para staging (com teto de [maxArchiveBytes]), verifica e instala. */
    fun installFromStream(
        input: InputStream,
        fileName: String = "module.cdk",
        checkUpdate: ((InstalledModuleRecord) -> Unit)? = null,
    ): InstalledModuleRecord {
        if (!stagingRootDir.isDirectory && !stagingRootDir.mkdirs()) {
            throw IOException("Não foi possível criar a pasta temporária de módulos")
        }
        val suffix = if (fileName.endsWith(".cdk", ignoreCase = true)) ".cdk" else ".tmp"
        val staging = File.createTempFile("stage-", suffix, stagingRootDir)
        try {
            FileOutputStream(staging).use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > maxArchiveBytes) {
                        throw CdkSecurityException("Arquivo de módulo excede o limite de $maxArchiveBytes bytes")
                    }
                    out.write(buffer, 0, n)
                }
                out.flush()
                out.fd.sync()
            }
            return installFromFile(staging, checkUpdate)
        } finally {
            staging.delete()
        }
    }

    private fun writeInstall(
        verified: VerifiedCdkArchive,
        checkUpdate: ((InstalledModuleRecord) -> Unit)?,
    ): InstalledModuleRecord {
        val manifest = verified.manifest
        val moduleDir = File(modulesRootDir, manifest.id)
        if (!moduleDir.isDirectory && !moduleDir.mkdirs()) {
            throw IOException("Não foi possível criar a pasta do módulo ${manifest.id}")
        }
        ensureInside(moduleDir)
        val versionName = versionDirName(manifest)
        val targetDir = File(moduleDir, versionName)
        val previous = readCurrentPointer(moduleDir)
        val now = clock()

        val reuseExisting = targetDir.isDirectory && isIdenticalInstall(targetDir, verified)
        if (previous != null && checkUpdate != null && !(reuseExisting && previous.versionDir == versionName)) {
            val current = readCurrentRecord(manifest.id)
            if (current != null && manifest.versionCode <= current.manifest.versionCode) {
                throw CdkSecurityException("A atualização precisa de uma versão mais recente")
            }
        }
        if (!reuseExisting) {
            val tempDir = File(moduleDir, ".tmp-${System.nanoTime()}")
            try {
                writeVersionContents(tempDir, verified)
                if (targetDir.exists()) {
                    // Mesmo nome de versão com conteúdo diferente: o diretório antigo pode estar
                    // mapeado nesta sessão, então é apenas renomeado e removido depois.
                    val trash = File(moduleDir, ".trash-${System.nanoTime()}")
                    moveAtomically(targetDir, trash)
                    addPendingGc(trash)
                }
                moveAtomically(tempDir, targetDir)
            } finally {
                if (tempDir.exists()) tempDir.deleteRecursively()
            }
        } else {
            protectReadOnly(File(targetDir, DEX_JAR_NAME))
        }

        val candidate = InstalledModuleRecord(
            manifest = manifest,
            installDirPath = targetDir.absolutePath,
            dexJarPath = File(targetDir, DEX_JAR_NAME).absolutePath,
            installedAtEpochMs = now,
        )
        // The old pointer stays authoritative until the replacement entry point is usable.
        if (previous != null && previous.versionDir != versionName && checkUpdate != null) {
            try {
                checkUpdate(candidate)
            } catch (failure: Throwable) {
                addPendingGc(targetDir)
                throw failure
            }
        }
        writeCurrentPointer(moduleDir, CurrentPointer(versionName, now))
        removePendingGc(targetDir)
        if (previous != null && previous.versionDir != versionName) {
            val oldDir = File(moduleDir, previous.versionDir)
            if (oldDir.exists()) addPendingGc(oldDir)
        }
        return candidate
    }

    private fun writeVersionContents(dir: File, verified: VerifiedCdkArchive) {
        if (!dir.mkdirs()) throw IOException("Não foi possível preparar a pasta de instalação")
        writeFileSynced(File(dir, MANIFEST_FILE), verified.manifestBytes)
        writeFileSynced(
            File(dir, SIGNATURE_FILE),
            encodeSignatureBlob(verified.signatureBlob.keyId, verified.signatureBlob.signature64),
        )
        val canonicalDir = dir.canonicalFile
        for ((name, bytes) in verified.i18nFiles) {
            if (!name.startsWith(I18N_PREFIX) || !name.endsWith(".json")) continue
            val target = File(dir, name)
            if (!target.canonicalPath.startsWith(canonicalDir.path + File.separator)) {
                throw CdkSecurityException("Caminho de tradução inválido: $name")
            }
            target.parentFile?.mkdirs()
            writeFileSynced(target, bytes)
        }

        val dexJar = File(dir, DEX_JAR_NAME)
        val tmpJar = File(dir, "$DEX_JAR_NAME.tmp")
        FileOutputStream(tmpJar).use { fos ->
            ZipOutputStream(fos).use { zip ->
                val entry = ZipEntry(CLASSES_DEX_ENTRY)
                entry.time = 0L
                zip.putNextEntry(entry)
                zip.write(verified.dexBytes)
                zip.closeEntry()
                zip.finish()
                fos.flush()
                fos.fd.sync()
            }
        }
        moveAtomically(tmpJar, dexJar)
        protectReadOnly(dexJar)
    }

    /**
     * Android 14+ recusa carregar código de arquivos graváveis. Aplica `0444` via `Os.chmod` e,
     * se o arquivo ainda for gravável (ex.: testes JVM com `android.system.Os` simulado), recorre
     * às permissões POSIX do NIO. Falha se não conseguir proteger o arquivo.
     */
    fun protectReadOnly(dexJar: File) {
        runCatching { android.system.Os.chmod(dexJar.absolutePath, 0x124) }
        if (dexJar.canWrite()) {
            runCatching {
                Files.setPosixFilePermissions(
                    dexJar.toPath(),
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ),
                )
            }
            dexJar.setReadOnly()
        }
        if (dexJar.canWrite()) throw CdkSecurityException("Falha ao proteger code.dex.jar como somente leitura (0444)")
    }

    private fun isIdenticalInstall(dir: File, verified: VerifiedCdkArchive): Boolean = runCatching {
        val manifest = File(dir, MANIFEST_FILE)
        val sig = File(dir, SIGNATURE_FILE)
        val dexJar = File(dir, DEX_JAR_NAME)
        if (!manifest.isFile || !sig.isFile || !dexJar.isFile || dexJar.length() <= 0L) return@runCatching false
        if (sig.length() != SIG_BLOB_SIZE.toLong()) return@runCatching false
        val dexDigest = verified.manifest.files[CLASSES_DEX_ENTRY] ?: return@runCatching false
        val expectedSig = encodeSignatureBlob(verified.signatureBlob.keyId, verified.signatureBlob.signature64)
        manifest.readBytes().contentEquals(verified.manifestBytes) &&
            sig.readBytes().contentEquals(expectedSig) &&
            dexJarMatchesDigest(dexJar, dexDigest.sha256, dexDigest.sizeBytes)
    }.getOrDefault(false)

    private fun dexJarMatchesDigest(dexJar: File, expectedSha256: String, expectedSize: Long): Boolean {
        if (expectedSize <= 0L || expectedSha256.length != 64) return false
        val sha = MessageDigest.getInstance("SHA-256")
        var found = false
        ZipInputStream(BufferedInputStream(dexJar.inputStream())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name != CLASSES_DEX_ENTRY || found) return false
                found = true
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > expectedSize) return false
                    sha.update(buffer, 0, n)
                }
                if (total != expectedSize) return false
                zip.closeEntry()
            }
        }
        if (!found) return false
        val actualHex = sha.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return actualHex.equals(expectedSha256, ignoreCase = true)
    }

    // ---- Leitura rápida (sem DEX) ----

    /** Lê somente `current.json` e `manifest.json` de cada `modules/<id>/`. */
    fun readInstalledRecords(): List<InstalledModuleRecord> {
        val dirs = modulesRootDir.listFiles() ?: return emptyList()
        return dirs.asSequence()
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .mapNotNull { readCurrentRecord(it.name) }
            .sortedBy { it.manifest.id }
            .toList()
    }

    /** Registro da versão ativa de [moduleId], ou `null` se não instalado/ilegível. */
    fun readCurrentRecord(moduleId: String): InstalledModuleRecord? {
        if (!isSafeName(moduleId)) return null
        val moduleDir = File(modulesRootDir, moduleId)
        val pointer = readCurrentPointer(moduleDir) ?: return null
        val versionDir = File(moduleDir, pointer.versionDir)
        val manifest = runCatching {
            val file = File(versionDir, MANIFEST_FILE)
            if (file.length() > MAX_MANIFEST_READ_BYTES) return null
            json.decodeFromString(ModuleManifest.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        if (manifest.id != moduleId) return null
        return InstalledModuleRecord(
            manifest = manifest,
            installDirPath = versionDir.absolutePath,
            dexJarPath = File(versionDir, DEX_JAR_NAME).absolutePath,
            installedAtEpochMs = pointer.installedAtEpochMs,
        )
    }

    /** Remove o ponteiro `current.json`; o diretório de versão fica a cargo do chamador. */
    fun removeCurrentPointer(moduleId: String) {
        if (!isSafeName(moduleId)) return
        synchronized(lock) { File(File(modulesRootDir, moduleId), CURRENT_FILE).delete() }
    }

    /** Remove imediatamente uma versão que não foi carregada nesta sessão. */
    fun deleteVersionDirNow(dirPath: String) {
        synchronized(lock) {
            val dir = File(dirPath)
            if (!isInsideRoot(dir)) throw CdkSecurityException("Caminho fora da pasta de módulos")
            dir.deleteRecursively()
            removePendingGc(dir)
            deleteModuleDirIfEmpty(dir.parentFile)
        }
    }

    // ---- Coleta diferida ----

    fun scheduleGc(dirPath: String) {
        synchronized(lock) { addPendingGc(File(dirPath)) }
    }

    /**
     * Apaga os diretórios pendentes (chamar no `Application.onCreate()`, antes de qualquer carga),
     * além de instalações temporárias interrompidas e do staging. Nunca apaga uma versão que
     * `current.json` aponte como ativa. Retorna quantos diretórios foram removidos.
     */
    fun cleanupPendingGc(): Int = synchronized(lock) {
        var removed = 0
        val active = activeVersionDirs()
        val remaining = mutableListOf<PendingGcEntry>()
        for (entry in readPendingGc()) {
            val dir = File(entry.path)
            if (!isInsideRoot(dir)) continue
            if (dir.canonicalPath in active) continue
            if (!dir.exists()) {
                deleteModuleDirIfEmpty(dir.parentFile)
                continue
            }
            if (dir.deleteRecursively()) {
                removed++
                deleteModuleDirIfEmpty(dir.parentFile)
            } else {
                remaining += entry
            }
        }
        writePendingGc(remaining)

        modulesRootDir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { moduleDir ->
            moduleDir.listFiles()?.filter { it.isDirectory && it.name.startsWith(".tmp-") }?.forEach {
                if (it.deleteRecursively()) removed++
            }
            deleteModuleDirIfEmpty(moduleDir)
        }
        // Staging antigo (instalações interrompidas); arquivos recentes podem estar em uso.
        val staleBefore = clock() - STAGING_STALE_MS
        stagingRootDir.listFiles()?.filter { it.lastModified() < staleBefore }?.forEach { it.deleteRecursively() }
        removed
    }

    fun pendingGcPaths(): List<String> = synchronized(lock) { readPendingGc().map { it.path } }

    private fun activeVersionDirs(): Set<String> =
        modulesRootDir.listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .mapNotNull { dir -> readCurrentPointer(dir)?.let { File(dir, it.versionDir).canonicalPath } }
            .toSet()

    private fun addPendingGc(dir: File) {
        if (!isInsideRoot(dir)) throw CdkSecurityException("Caminho fora da pasta de módulos")
        val path = dir.absolutePath
        val entries = readPendingGc()
        if (entries.none { it.path == path }) writePendingGc(entries + PendingGcEntry(path))
    }

    private fun removePendingGc(dir: File) {
        val path = dir.absolutePath
        val entries = readPendingGc()
        if (entries.any { it.path == path }) writePendingGc(entries.filterNot { it.path == path })
    }

    private fun readPendingGc(): List<PendingGcEntry> {
        val file = File(modulesRootDir, PENDING_GC_FILE)
        if (!file.isFile) return emptyList()
        return runCatching { json.decodeFromString(pendingSerializer, file.readText(Charsets.UTF_8)) }
            .getOrDefault(emptyList())
    }

    private fun writePendingGc(entries: List<PendingGcEntry>) {
        val file = File(modulesRootDir, PENDING_GC_FILE)
        if (entries.isEmpty()) {
            file.delete()
            return
        }
        modulesRootDir.mkdirs()
        writeAtomically(file, json.encodeToString(pendingSerializer, entries).toByteArray(Charsets.UTF_8))
    }

    // ---- Ponteiro current.json ----

    private fun readCurrentPointer(moduleDir: File): CurrentPointer? {
        val file = File(moduleDir, CURRENT_FILE)
        if (!file.isFile || file.length() > 4096) return null
        val pointer = runCatching {
            json.decodeFromString(CurrentPointer.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        return pointer.takeIf { isSafeName(it.versionDir) }
    }

    private fun writeCurrentPointer(moduleDir: File, pointer: CurrentPointer) {
        writeAtomically(
            File(moduleDir, CURRENT_FILE),
            json.encodeToString(CurrentPointer.serializer(), pointer).toByteArray(Charsets.UTF_8),
        )
    }

    // ---- Utilitários de arquivo ----

    private fun writeFileSynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        writeFileSynced(tmp, bytes)
        moveAtomically(tmp, file)
    }

    private fun moveAtomically(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            if (!from.renameTo(to)) throw IOException("Falha ao mover ${from.name} para ${to.name}", e)
        }
    }

    private fun deleteModuleDirIfEmpty(moduleDir: File?) {
        if (moduleDir == null || !isInsideRoot(moduleDir) || moduleDir.canonicalPath == modulesRootDir.canonicalPath) return
        val children = moduleDir.listFiles() ?: return
        if (children.isEmpty()) moduleDir.delete()
    }

    private fun isInsideRoot(dir: File): Boolean {
        val root = modulesRootDir.canonicalPath + File.separator
        return dir.canonicalPath.startsWith(root)
    }

    private fun ensureInside(dir: File) {
        if (!isInsideRoot(dir)) throw CdkSecurityException("Caminho fora da pasta de módulos")
    }

    companion object {
        const val MANIFEST_FILE = "manifest.json"
        const val SIGNATURE_FILE = "manifest.sig"
        const val DEX_JAR_NAME = "code.dex.jar"
        const val CURRENT_FILE = "current.json"
        const val PENDING_GC_FILE = "pending_gc.json"
        private const val MAX_MANIFEST_READ_BYTES = 256L * 1024
        private const val MAX_VERSION_NAME = 64
        private const val STAGING_STALE_MS = 10L * 60 * 1000

        /** Nome de arquivo simples (sem separadores, sem `.`/`..`, sem iniciar com ponto). */
        internal fun isSafeName(name: String): Boolean =
            name.isNotEmpty() && name.length <= 128 && !name.startsWith(".") &&
                name.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' || it == '.' }

        /** `<versionCode>-<version>` com caracteres fora de `[A-Za-z0-9._-]` trocados por `_`. */
        internal fun versionDirName(manifest: ModuleManifest): String {
            val safeVersion = manifest.version.map { c ->
                if ((c.isLetterOrDigit() && c.code < 128) || c == '.' || c == '-' || c == '_') c else '_'
            }.joinToString("").take(MAX_VERSION_NAME)
            return "${manifest.versionCode}-$safeVersion"
        }
    }
}
