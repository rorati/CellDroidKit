package dev.celldroid.kit.module

import android.content.Context
import androidx.annotation.VisibleForTesting
import dev.celldroid.api.ModuleManifest
import dev.celldroid.runtime.CLASSES_DEX_ENTRY
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.I18N_PREFIX
import dev.celldroid.runtime.ID_REGEX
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
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.EnumSet
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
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

/** Resultado atômico de varredura de módulos instalados e corrompidos em uma única passagem. */
internal data class InstalledScanResult(
    val installed: List<InstalledModuleRecord>,
    val corrupt: List<CorruptModuleInstall>,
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
    private val verifiedRecordsCache = HashMap<String, InstalledModuleRecord>()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val pendingSerializer = ListSerializer(PendingGcEntry.serializer())

    @VisibleForTesting
    @Volatile
    internal var onListModuleDirForTest: ((File, String) -> Array<File>?)? = null

    val rootDir: File get() = modulesRootDir

    // ---- Instalação ----

    fun install(
        cdkFile: File,
        expectedModuleId: String? = null,
        expectedVersionCode: Int? = null,
        allowRepairCorruptInstall: Boolean = false,
        checkUpdate: ((InstalledModuleRecord) -> Unit)? = null,
    ): InstalledModuleRecord = installFromFile(
        cdkFile = cdkFile,
        checkUpdate = checkUpdate,
        expectedModuleId = expectedModuleId,
        expectedVersionCode = expectedVersionCode,
        allowRepairCorruptInstall = allowRepairCorruptInstall,
    )

    fun installFromFile(
        cdkFile: File,
        checkUpdate: ((InstalledModuleRecord) -> Unit)? = null,
        expectedModuleId: String? = null,
        expectedVersionCode: Int? = null,
        allowRepairCorruptInstall: Boolean = false,
    ): InstalledModuleRecord {
        val verified = verifier.verifyCdkFile(cdkFile, maxArchiveBytes)
        validateExpectedIdentity(verified.manifest, expectedModuleId, expectedVersionCode)
        return synchronized(lock) {
            writeInstall(
                verified = verified,
                checkUpdate = checkUpdate,
                allowRepairCorruptInstall = allowRepairCorruptInstall,
            )
        }
    }

    /** Copia [input] para staging (com teto de [maxArchiveBytes]), verifica e instala. */
    fun installFromStream(
        input: InputStream,
        fileName: String = "module.cdk",
        checkUpdate: ((InstalledModuleRecord) -> Unit)? = null,
        expectedModuleId: String? = null,
        expectedVersionCode: Int? = null,
        allowRepairCorruptInstall: Boolean = false,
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
            return installFromFile(
                cdkFile = staging,
                checkUpdate = checkUpdate,
                expectedModuleId = expectedModuleId,
                expectedVersionCode = expectedVersionCode,
                allowRepairCorruptInstall = allowRepairCorruptInstall,
            )
        } finally {
            staging.delete()
        }
    }

    private fun validateExpectedIdentity(
        manifest: ModuleManifest,
        expectedModuleId: String?,
        expectedVersionCode: Int?,
    ) {
        if (expectedModuleId != null) {
            val wantedId = expectedModuleId.trim()
            if (wantedId.isEmpty() || manifest.id != wantedId) {
                throw CdkSecurityException(
                    "Identificador do módulo divergente: manifesto declara '${manifest.id}', esperado '$wantedId'",
                )
            }
        }
        if (expectedVersionCode != null && manifest.versionCode != expectedVersionCode) {
            throw CdkSecurityException(
                "Versão do módulo divergente: manifesto declara versionCode ${manifest.versionCode}, esperado $expectedVersionCode",
            )
        }
    }

    private sealed interface InstalledModuleState {
        data object NotInstalled : InstalledModuleState

        data object Uninstalling : InstalledModuleState

        data class VerifiedActive(
            val pointer: CurrentPointer,
            val record: InstalledModuleRecord,
        ) : InstalledModuleState

        data class Corrupt(
            val reason: String,
            val pointer: CurrentPointer? = null,
        ) : InstalledModuleState
    }

    private fun writeInstall(
        verified: VerifiedCdkArchive,
        checkUpdate: ((InstalledModuleRecord) -> Unit)?,
        allowRepairCorruptInstall: Boolean,
    ): InstalledModuleRecord {
        val manifest = verified.manifest
        val priorState = inspectInstalledState(manifest.id)
        val previous: CurrentPointer?
        val current: InstalledModuleRecord?
        when (priorState) {
            InstalledModuleState.NotInstalled,
            InstalledModuleState.Uninstalling -> {
                previous = null
                current = null
            }
            is InstalledModuleState.VerifiedActive -> {
                if (allowRepairCorruptInstall) {
                    val verifiedCeiling = highestVerifiedVersionCodeInDir(File(modulesRootDir, manifest.id), manifest.id)
                        ?: throw CdkSecurityException(
                            "Estado instalado de ${manifest.id} sem teto criptograficamente verificável; desinstale o módulo antes de reinstalar",
                        )
                    if (manifest.versionCode < verifiedCeiling) {
                        throw CdkSecurityException("A atualização precisa de uma versão mais recente")
                    }
                }
                previous = priorState.pointer
                current = priorState.record
            }
            is InstalledModuleState.Corrupt -> {
                if (!allowRepairCorruptInstall) {
                    throw CdkSecurityException(
                        "Estado instalado corrompido ou ilegível para ${manifest.id}: ${priorState.reason}",
                    )
                }
                val verifiedCeiling = highestVerifiedVersionCodeInDir(File(modulesRootDir, manifest.id), manifest.id)
                    ?: throw CdkSecurityException(
                        "Estado instalado de ${manifest.id} sem versão criptograficamente verificável (${priorState.reason}); desinstale o módulo antes de reinstalar",
                    )
                if (manifest.versionCode < verifiedCeiling) {
                    throw CdkSecurityException("A atualização precisa de uma versão mais recente")
                }
                previous = priorState.pointer
                current = null
            }
        }

        val moduleDir = File(modulesRootDir, manifest.id)
        if (!moduleDir.isDirectory && !moduleDir.mkdirs()) {
            throw IOException("Não foi possível criar a pasta do módulo ${manifest.id}")
        }
        ensureInside(moduleDir)
        if (priorState !is InstalledModuleState.Uninstalling) {
            cleanupUninstallMarkersInModuleDir(moduleDir)
        }
        val now = clock()

        if (current != null && manifest.versionCode < current.manifest.versionCode) {
            throw CdkSecurityException("A atualização precisa de uma versão mais recente")
        }
        val identicalActive = current != null && isIdenticalInstall(File(current.installDirPath), verified)
        if (current != null && !allowRepairCorruptInstall && checkUpdate != null && !identicalActive) {
            if (manifest.versionCode <= current.manifest.versionCode) {
                throw CdkSecurityException("A atualização precisa de uma versão mais recente")
            }
        }

        // Sempre instala em um diretório único e imutável (mesmo ao reparar ou reinstalar a mesma versão).
        val versionName = allocateUniqueVersionDirName(moduleDir, manifest)
        val targetDir = File(moduleDir, versionName)
        val tempDir = File(moduleDir, ".tmp-${UUID.randomUUID().toString().replace("-", "").take(12)}")
        try {
            writeVersionContents(tempDir, verified)
            moveAtomically(tempDir, targetDir)
        } finally {
            if (Files.exists(tempDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                deleteTreeForce(tempDir)
            }
        }

        val candidate = InstalledModuleRecord(
            manifest = manifest,
            installDirPath = targetDir.absolutePath,
            dexJarPath = File(targetDir, DEX_JAR_NAME).absolutePath,
            installedAtEpochMs = now,
        )
        // O ponteiro antigo permanece autoritativo até que a versão substituta seja validada isoladamente.
        val shouldValidateReplacement = checkUpdate != null &&
            (previous != null || priorState is InstalledModuleState.Corrupt)
        if (shouldValidateReplacement) {
            try {
                checkUpdate!!(candidate)
            } catch (failure: Throwable) {
                runCatching { addPendingGc(targetDir) }
                throw failure
            }
        }
        // Ponto de commit: troca atômica de current.json. Só após o commit agenda GC dos diretórios anteriores.
        writeCurrentPointer(moduleDir, CurrentPointer(versionName, now))
        verifiedRecordsCache[manifest.id] = candidate
        cleanupUninstallMarkersInModuleDir(moduleDir)
        runCatching { removePendingGc(targetDir) }
        if (previous != null && previous.versionDir != versionName) {
            val oldDir = File(moduleDir, previous.versionDir)
            if (Files.exists(oldDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                runCatching { addPendingGc(oldDir) }
            }
        }
        moduleDir.listFiles().orEmpty()
            .filter {
                (it.isDirectory || Files.isSymbolicLink(it.toPath())) &&
                    it.name != versionName &&
                    it.name != CURRENT_FILE &&
                    !isAtomicTempFileFor(it.name, CURRENT_FILE) &&
                    it.name != UNINSTALL_MARKER_FILE &&
                    !isUninstallMarkerTempName(it.name) &&
                    !it.name.startsWith(".tmp-")
            }
            .forEach { orphan -> runCatching { addPendingGc(orphan) } }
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
        ZipFile(dexJar).use { zipFile ->
            val entries = zipFile.entries().toList()
            if (entries.size != 1 || entries[0].name != CLASSES_DEX_ENTRY) return false
        }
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

    /** Lê `current.json` e revalida `manifest.json` + `manifest.sig` de cada `modules/<id>/`. */
    fun readInstalledRecords(): List<InstalledModuleRecord> = synchronized(lock) {
        val dirs = modulesRootDir.listFiles()
        if (dirs == null) {
            verifiedRecordsCache.clear()
            return emptyList()
        }
        val records = dirs.asSequence()
            .filter {
                it.isDirectory &&
                    !it.name.startsWith(".") &&
                    it.name != PENDING_GC_FILE &&
                    it.name != "$PENDING_GC_FILE.tmp" &&
                    !isAtomicTempFileFor(it.name, PENDING_GC_FILE)
            }
            .mapNotNull { readCurrentRecordLocked(it.name) }
            .sortedBy { it.manifest.id }
            .toList()
        verifiedRecordsCache.clear()
        for (record in records) {
            verifiedRecordsCache[record.manifest.id] = record
        }
        records
    }

    /**
     * Inspeciona cada entrada de `modules/` uma única vez sob o mesmo lock, retornando
     * módulos verificados e instalações corrompidas sem reexecutar Ed25519 em duplicidade.
     */
    internal fun scanInstalled(): InstalledScanResult = synchronized(lock) {
        val entries = modulesRootDir.listFiles()
        if (entries == null) {
            verifiedRecordsCache.clear()
            return InstalledScanResult(installed = emptyList(), corrupt = emptyList())
        }
        val installed = ArrayList<InstalledModuleRecord>()
        val corrupt = ArrayList<CorruptModuleInstall>()
        for (entry in entries) {
            if (entry.name == PENDING_GC_FILE ||
                entry.name == "$PENDING_GC_FILE.tmp" ||
                isAtomicTempFileFor(entry.name, PENDING_GC_FILE) ||
                entry.name.startsWith(".")
            ) {
                continue
            }
            when (val state = inspectInstalledState(entry.name)) {
                is InstalledModuleState.VerifiedActive -> installed += state.record
                is InstalledModuleState.Corrupt -> {
                    corrupt += CorruptModuleInstall(
                        moduleId = entry.name,
                        highestVerifiedVersionCode = highestVerifiedVersionCodeInDir(entry, entry.name),
                        rawDirName = entry.name,
                    )
                }
                InstalledModuleState.NotInstalled,
                InstalledModuleState.Uninstalling -> Unit
            }
        }
        installed.sortBy { it.manifest.id }
        corrupt.sortBy { it.moduleId }
        verifiedRecordsCache.clear()
        for (record in installed) {
            verifiedRecordsCache[record.manifest.id] = record
        }
        InstalledScanResult(installed = installed, corrupt = corrupt)
    }

    /** Lista instalações corrompidas separadas de [readInstalledRecords], mantendo o bloqueio de downgrade intacto. */
    fun listCorruptInstalls(verifiedModuleIds: Set<String> = emptySet()): List<CorruptModuleInstall> = synchronized(lock) {
        val entries = modulesRootDir.listFiles() ?: return emptyList()
        entries.asSequence()
            .filter {
                it.name != PENDING_GC_FILE &&
                    it.name != "$PENDING_GC_FILE.tmp" &&
                    !isAtomicTempFileFor(it.name, PENDING_GC_FILE) &&
                    !it.name.startsWith(".") &&
                    !(it.isDirectory && it.name in verifiedModuleIds)
            }
            .filter { inspectInstalledState(it.name) is InstalledModuleState.Corrupt }
            .map { entry ->
                CorruptModuleInstall(
                    moduleId = entry.name,
                    highestVerifiedVersionCode = highestVerifiedVersionCodeInDir(entry, entry.name),
                    rawDirName = entry.name,
                )
            }
            .sortedBy { it.moduleId }
            .toList()
    }

    /** Registro da versão ativa verificada de [moduleId], ou `null` se não instalado/ilegível/inválido. */
    fun readCurrentRecord(moduleId: String): InstalledModuleRecord? = synchronized(lock) {
        readCurrentRecordLocked(moduleId)
    }

    private fun readCurrentRecordLocked(moduleId: String): InstalledModuleRecord? {
        val record = (inspectInstalledState(moduleId) as? InstalledModuleState.VerifiedActive)?.record
        if (record != null) {
            verifiedRecordsCache[moduleId] = record
        } else {
            verifiedRecordsCache.remove(moduleId)
        }
        return record
    }

    /** Último registro verificado em memória para [moduleId] sem reler disco nem reexecutar Ed25519. */
    internal fun cachedRecordOrNull(moduleId: String): InstalledModuleRecord? = synchronized(lock) {
        verifiedRecordsCache[moduleId]
    }

    /**
     * Retorna o registro ativo verificado de [moduleId], `null` quando genuinamente não instalado,
     * ou lança [CdkSecurityException] quando há evidência de instalação corrompida/adulterada.
     */
    internal fun readVerifiedOrThrowIfCorrupt(moduleId: String): InstalledModuleRecord? = synchronized(lock) {
        when (val state = inspectInstalledState(moduleId)) {
            InstalledModuleState.NotInstalled,
            InstalledModuleState.Uninstalling -> {
                verifiedRecordsCache.remove(moduleId)
                null
            }
            is InstalledModuleState.VerifiedActive -> {
                verifiedRecordsCache[moduleId] = state.record
                state.record
            }
            is InstalledModuleState.Corrupt -> {
                verifiedRecordsCache.remove(moduleId)
                throw CdkSecurityException(
                    "Instalação do módulo $moduleId corrompida ou adulterada: ${state.reason}",
                )
            }
        }
    }

    /** Diretório de versão referenciado por `current.json` (mesmo quando corrompido, para desinstalação). */
    internal fun readActiveVersionDirPathOrNull(moduleId: String): String? = synchronized(lock) {
        if (!isSafeName(moduleId)) return null
        val moduleDir = File(modulesRootDir, moduleId)
        val pointer = readCurrentPointer(moduleDir) ?: return null
        val versionDir = File(moduleDir, pointer.versionDir)
        if (!isInsideRoot(versionDir)) return null
        versionDir.absolutePath
    }

    private fun inspectInstalledState(moduleId: String): InstalledModuleState {
        if (!isSafeName(moduleId)) {
            return InstalledModuleState.Corrupt("Identificador de módulo inválido: $moduleId")
        }
        val moduleDir = File(modulesRootDir, moduleId)
        val moduleDirPath = moduleDir.toPath()
        if (Files.isSymbolicLink(moduleDirPath)) {
            return InstalledModuleState.Corrupt("Entrada inválida no diretório de módulos para $moduleId")
        }
        if (!moduleDir.exists()) return InstalledModuleState.NotInstalled
        if (!moduleDir.isDirectory) {
            return InstalledModuleState.Corrupt("Entrada inválida no diretório de módulos para $moduleId")
        }
        if (!isInsideRoot(moduleDir)) {
            return InstalledModuleState.Corrupt("Caminho fora da pasta de módulos para $moduleId")
        }

        val children = moduleDir.listFiles()
            ?: return InstalledModuleState.Corrupt("Não foi possível ler a pasta do módulo $moduleId")
        val uninstallMarker = File(moduleDir, UNINSTALL_MARKER_FILE)
        val remainingEntries = children.filter { child ->
            val childIsSymlink = Files.isSymbolicLink(child.toPath())
            child.name != CURRENT_FILE &&
                !(!childIsSymlink && isAtomicTempFileFor(child.name, CURRENT_FILE)) &&
                child.name != UNINSTALL_MARKER_FILE &&
                !(!childIsSymlink && isUninstallMarkerTempName(child.name)) &&
                !child.name.startsWith(".tmp-") &&
                !child.name.startsWith(".trash-")
        }

        val currentFile = File(moduleDir, CURRENT_FILE)
        if (Files.isSymbolicLink(currentFile.toPath())) {
            return InstalledModuleState.Corrupt("Ponteiro current.json inválido para $moduleId")
        }
        if (!Files.exists(currentFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(uninstallMarker.toPath())) {
                return InstalledModuleState.Corrupt("Marcador .uninstalling inválido em $moduleId")
            }
            if (!Files.exists(uninstallMarker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return if (remainingEntries.isEmpty()) {
                    InstalledModuleState.NotInstalled
                } else {
                    InstalledModuleState.Corrupt("Ponteiro current.json ausente em instalação existente de $moduleId")
                }
            }
            val markerDirs = readUninstallMarkerDirs(uninstallMarker)
                ?: return InstalledModuleState.Corrupt("Marcador .uninstalling inválido em $moduleId")
            val allRemainingListed = remainingEntries.all { entry ->
                (entry.isDirectory || Files.isSymbolicLink(entry.toPath())) && entry.name in markerDirs
            }
            return if (allRemainingListed) {
                InstalledModuleState.Uninstalling
            } else {
                InstalledModuleState.Corrupt(
                    "Diretório não listado em .uninstalling sem current.json em $moduleId",
                )
            }
        }
        val pointer = readCurrentPointer(moduleDir)
            ?: return InstalledModuleState.Corrupt("Ponteiro current.json ilegível ou inválido para $moduleId")

        val versionDir = File(moduleDir, pointer.versionDir)
        if (!isInsideRoot(versionDir) || !versionDir.isDirectory || Files.isSymbolicLink(versionDir.toPath())) {
            return InstalledModuleState.Corrupt("Diretório da versão ativa ausente para $moduleId", pointer)
        }
        val manifestFile = File(versionDir, MANIFEST_FILE)
        val sigFile = File(versionDir, SIGNATURE_FILE)
        val dexJarFile = File(versionDir, DEX_JAR_NAME)
        if (!manifestFile.isFile || !sigFile.isFile || !dexJarFile.isFile || dexJarFile.length() <= 0L) {
            return InstalledModuleState.Corrupt("Manifesto, assinatura ou código ausente em $moduleId", pointer)
        }
        if (manifestFile.length() <= 0L || manifestFile.length() > MAX_MANIFEST_READ_BYTES ||
            sigFile.length() != SIG_BLOB_SIZE.toLong()
        ) {
            return InstalledModuleState.Corrupt("Tamanho inválido no manifesto ou assinatura de $moduleId", pointer)
        }
        val verifiedManifest = try {
            verifier.verifyInstalledManifest(manifestFile.readBytes(), sigFile.readBytes(), moduleId)
        } catch (e: Exception) {
            return InstalledModuleState.Corrupt(
                e.message ?: "Assinatura ou manifesto instalado inválido para $moduleId",
                pointer,
            )
        }
        if (!matchesVersionDirForManifest(pointer.versionDir, verifiedManifest)) {
            return InstalledModuleState.Corrupt("Versão ativa divergente do ponteiro current.json em $moduleId", pointer)
        }
        val dexDigest = verifiedManifest.files[CLASSES_DEX_ENTRY]
            ?: return InstalledModuleState.Corrupt(
                "Manifesto instalado não declara $CLASSES_DEX_ENTRY em $moduleId",
                pointer,
            )
        val dexMatches = runCatching {
            dexJarMatchesDigest(dexJarFile, dexDigest.sha256, dexDigest.sizeBytes)
        }.getOrDefault(false)
        if (!dexMatches) {
            return InstalledModuleState.Corrupt(
                "Integridade ou SHA-256 inválido em $DEX_JAR_NAME do módulo $moduleId",
                pointer,
            )
        }
        return InstalledModuleState.VerifiedActive(
            pointer = pointer,
            record = InstalledModuleRecord(
                manifest = verifiedManifest,
                installDirPath = versionDir.absolutePath,
                dexJarPath = dexJarFile.absolutePath,
                installedAtEpochMs = pointer.installedAtEpochMs,
            ),
        )
    }

    /**
     * Retorna o maior `versionCode` criptograficamente provado em [moduleDir] para [moduleId], ou `null`
     * se não existir nenhuma versão verificável OU se houver qualquer entrada não coletada cuja
     * assinatura/manifesto não possa ser verificada (impedindo downgrade silencioso sobre versão corrompida).
     */
    fun highestVerifiedVersionCodeInDir(
        moduleDir: File,
        moduleId: String = moduleDir.name,
    ): Int? = synchronized(lock) {
        if (!isSafeName(moduleId)) return null
        if (!moduleDir.isDirectory || !isInsideRoot(moduleDir)) return null
        val children = moduleDir.listFiles() ?: return null
        val pendingGcCanonical = readPendingGc()
            .mapNotNull { entry -> runCatching { File(entry.path).canonicalPath }.getOrNull() }
            .toSet()
        val uncollected = children.filter { child ->
            val childIsSymlink = Files.isSymbolicLink(child.toPath())
            child.name != CURRENT_FILE &&
                !(!childIsSymlink && isAtomicTempFileFor(child.name, CURRENT_FILE)) &&
                child.name != UNINSTALL_MARKER_FILE &&
                !(!childIsSymlink && isUninstallMarkerTempName(child.name)) &&
                !child.name.startsWith(".tmp-") &&
                !child.name.startsWith(".trash-") &&
                runCatching { child.canonicalPath }.getOrNull() !in pendingGcCanonical
        }
        if (uncollected.isEmpty()) return null
        var highest: Int? = null
        for (entry in uncollected) {
            if (!entry.isDirectory || Files.isSymbolicLink(entry.toPath())) return null
            val mf = File(entry, MANIFEST_FILE)
            val sf = File(entry, SIGNATURE_FILE)
            if (!mf.isFile || !sf.isFile || mf.length() <= 0L || mf.length() > MAX_MANIFEST_READ_BYTES ||
                sf.length() != SIG_BLOB_SIZE.toLong()
            ) {
                return null
            }
            val verifiedManifest = try {
                verifier.verifyInstalledManifest(mf.readBytes(), sf.readBytes(), moduleId)
            } catch (_: Exception) {
                return null
            }
            if (!matchesVersionDirForManifest(entry.name, verifiedManifest)) {
                return null
            }
            highest = if (highest == null) verifiedManifest.versionCode else maxOf(highest, verifiedManifest.versionCode)
        }
        highest
    }

    /** Remove o ponteiro `current.json` verificando o resultado; lança [IOException] se permanecer em disco. */
    fun removeCurrentPointer(moduleId: String) {
        validateNormalizedModuleId(moduleId)
        synchronized(lock) {
            val moduleDir = File(modulesRootDir, moduleId)
            if (Files.exists(moduleDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                ensureInside(moduleDir)
            }
            val currentFile = File(moduleDir, CURRENT_FILE)
            deletePointerOrThrowLocked(currentFile, moduleId)
            verifiedRecordsCache.remove(moduleId)
        }
    }

    private fun deletePointerOrThrowLocked(currentFile: File, moduleId: String) {
        val path = currentFile.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        val deleted = runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
        if (!deleted || Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Não foi possível remover current.json do módulo $moduleId")
        }
    }

    /**
     * Desinstala [moduleId] normalizado (rejeita qualquer identificador que mude após `trim()`
     * ou não atenda a [ID_REGEX]).
     */
    fun uninstall(moduleId: String): Boolean = uninstallModuleFiles(moduleId, emptySet())

    /**
     * Remove uma entrada corrompida pelo nome exato do diretório em `modules/` (sem `trim()`).
     * Se [rawDirName] for um identificador de módulo válido segundo [ID_REGEX], delega a [uninstall];
     * caso contrário remove recursivamente apenas `File(modulesRootDir, rawDirName)` sem jamais tocar
     * diretórios irmãos válidos como `"mod-a"`.
     */
    fun removeCorruptEntryExact(rawDirName: String): Boolean {
        validateRawEntrySegment(rawDirName)
        if (rawDirName == rawDirName.trim() && ID_REGEX.matches(rawDirName)) {
            return uninstall(rawDirName)
        }
        return synchronized(lock) {
            if (!Files.exists(modulesRootDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return@synchronized false
            val rootReal = runCatching { modulesRootDir.toPath().toRealPath() }.getOrNull()
                ?: throw CdkSecurityException("Pasta raiz de módulos inválida")
            val target = File(modulesRootDir, rawDirName)
            val targetPath = target.toPath()
            if (!isLexicallyInsideRoot(target)) {
                throw CdkSecurityException("Caminho fora da pasta de módulos: $rawDirName")
            }
            if (Files.isSymbolicLink(targetPath)) {
                if (!deleteTreeForce(target)) {
                    throw IOException("Não foi possível remover a entrada corrompida: $rawDirName")
                }
                return@synchronized true
            }
            if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) return@synchronized false
            if (!isInsideRoot(target)) {
                throw CdkSecurityException("Caminho inválido para remoção exata: $rawDirName")
            }
            val canonicalTarget = target.canonicalFile
            if (canonicalTarget.parentFile != rootReal.toFile() || canonicalTarget.name != rawDirName) {
                throw CdkSecurityException("Caminho inválido para remoção exata: $rawDirName")
            }
            if (!deleteTreeForce(target)) {
                throw IOException("Não foi possível remover a entrada corrompida: $rawDirName")
            }
            true
        }
    }

    private fun validateNormalizedModuleId(moduleId: String) {
        if (moduleId != moduleId.trim() || !ID_REGEX.matches(moduleId)) {
            throw CdkSecurityException("Identificador de módulo inválido: $moduleId")
        }
    }

    private fun validateRawEntrySegment(rawDirName: String) {
        if (rawDirName.isEmpty() ||
            rawDirName == "." ||
            rawDirName == ".." ||
            rawDirName == PENDING_GC_FILE ||
            rawDirName == "$PENDING_GC_FILE.tmp" ||
            rawDirName.contains('/') ||
            rawDirName.contains('\\') ||
            rawDirName.contains('\u0000')
        ) {
            throw CdkSecurityException("Entrada de diretório inválida: $rawDirName")
        }
    }

    /**
     * Desinstala [moduleId] de forma recuperável (tanto instalações verificadas quanto corrompidas):
     * grava e verifica marcador `.uninstalling` atômico vinculado aos diretórios exatos ANTES de apagar
     * `current.json`, exige que `current.json` realmente saia do disco, e remove/agenda os diretórios.
     */
    internal fun uninstallModuleFiles(moduleId: String, sessionLoadedDirs: Set<String>): Boolean {
        validateNormalizedModuleId(moduleId)
        return synchronized(lock) {
            if (!Files.exists(modulesRootDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                verifiedRecordsCache.remove(moduleId)
                return@synchronized false
            }
            val moduleDir = File(modulesRootDir, moduleId)
            val moduleDirPath = moduleDir.toPath()
            if (!isLexicallyInsideRoot(moduleDir)) {
                throw CdkSecurityException("Caminho fora da pasta de módulos")
            }
            if (!Files.exists(moduleDirPath, LinkOption.NOFOLLOW_LINKS)) {
                verifiedRecordsCache.remove(moduleId)
                return@synchronized false
            }
            if (Files.isSymbolicLink(moduleDirPath)) {
                if (!deleteTreeForce(moduleDir)) {
                    throw IOException("Entrada inválida não pôde ser removida para o módulo $moduleId")
                }
                verifiedRecordsCache.remove(moduleId)
                return@synchronized true
            }
            ensureInside(moduleDir)
            if (!Files.isDirectory(moduleDirPath, LinkOption.NOFOLLOW_LINKS)) {
                if (!deleteTreeForce(moduleDir)) {
                    throw IOException("Entrada inválida não pôde ser removida para o módulo $moduleId")
                }
                verifiedRecordsCache.remove(moduleId)
                return@synchronized true
            }

            val currentFile = File(moduleDir, CURRENT_FILE)
            val markerFile = File(moduleDir, UNINSTALL_MARKER_FILE)
            val markerTmpName = "$UNINSTALL_MARKER_FILE.tmp"
            val initialChildren = listModuleDir(moduleDir, "initial")
                ?: throw IOException("Não foi possível listar arquivos do módulo $moduleId")
            val previousMarkerBytes = if (
                !Files.isSymbolicLink(markerFile.toPath()) &&
                Files.isRegularFile(markerFile.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                runCatching { markerFile.readBytes() }.getOrNull()
            } else {
                null
            }
            val existingMarkerDirs = readUninstallMarkerDirs(markerFile).orEmpty()
            val candidateChildren = initialChildren
                .filter {
                    it.name != CURRENT_FILE &&
                        !isAtomicTempFileFor(it.name, CURRENT_FILE) &&
                        it.name != UNINSTALL_MARKER_FILE &&
                        !isUninstallMarkerTempName(it.name)
                }
            val targetDirNames = buildSet {
                addAll(existingMarkerDirs)
                candidateChildren
                    .filter { (it.isDirectory || Files.isSymbolicLink(it.toPath())) && isSafeMarkerEntryName(it.name) }
                    .forEach { add(it.name) }
            }

            if (candidateChildren.isNotEmpty() || targetDirNames.isNotEmpty()) {
                val expectedMarkerBytes = encodeUninstallMarker(targetDirNames)
                try {
                    writeAtomically(markerFile, expectedMarkerBytes)
                } catch (e: IOException) {
                    throw IOException("Não foi possível persistir marcador de desinstalação para $moduleId", e)
                }
                val verifiedMarkerDirs = readUninstallMarkerDirs(markerFile)
                if (!Files.isRegularFile(markerFile.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    verifiedMarkerDirs == null ||
                    verifiedMarkerDirs != targetDirNames
                ) {
                    if (previousMarkerBytes == null) {
                        if (isLexicallyInsideRoot(markerFile)) {
                            runCatching { deleteTreeForce(markerFile) }
                        }
                    } else {
                        runCatching { writeAtomically(markerFile, previousMarkerBytes) }
                    }
                    throw IOException("Falha ao verificar marcador de desinstalação para $moduleId")
                }
            }

            try {
                deletePointerOrThrowLocked(currentFile, moduleId)
            } catch (e: Throwable) {
                if (Files.exists(currentFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    if (previousMarkerBytes == null) {
                        if (isLexicallyInsideRoot(markerFile)) {
                            runCatching { deleteTreeForce(markerFile) }
                        }
                    } else {
                        runCatching { writeAtomically(markerFile, previousMarkerBytes) }
                    }
                }
                throw e
            }

            verifiedRecordsCache.remove(moduleId)
            val mappedCanonical = sessionLoadedDirs
                .mapNotNull { path -> runCatching { File(path).canonicalPath }.getOrNull() }
                .toSet()

            val legacyMarkerTmp = File(moduleDir, markerTmpName)
            if (Files.exists(legacyMarkerTmp.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                isLexicallyInsideRoot(legacyMarkerTmp)
            ) {
                runCatching { deleteTreeForce(legacyMarkerTmp) }
            }

            val postListing = listModuleDir(moduleDir, "post")
            val postListingFailed = postListing == null
            val postChildren = postListing?.toList() ?: candidateChildren
            for (child in postChildren) {
                if (child.name == UNINSTALL_MARKER_FILE) continue
                if (isUninstallMarkerTempName(child.name)) {
                    if (isLexicallyInsideRoot(child)) {
                        runCatching { deleteTreeForce(child) }
                    }
                    continue
                }
                if (!isLexicallyInsideRoot(child)) {
                    throw CdkSecurityException("Caminho fora da pasta de módulos")
                }
                val isSymlink = Files.isSymbolicLink(child.toPath())
                val childCanonical = if (isSymlink) null else runCatching { child.canonicalPath }.getOrNull()
                val wasMapped = !isSymlink && (
                    child.absolutePath in sessionLoadedDirs ||
                        (childCanonical != null && childCanonical in mappedCanonical)
                    )
                if (wasMapped) {
                    runCatching { addPendingGc(child) }
                } else {
                    val deletedNow = deleteTreeForce(child)
                    if (deletedNow) {
                        runCatching { removePendingGc(child) }
                    } else {
                        runCatching { addPendingGc(child) }
                    }
                }
            }

            val finalChildren = listModuleDir(moduleDir, "final")
            if (!postListingFailed && finalChildren != null) {
                val hasRemainingEntries = finalChildren
                    .any { it.name != UNINSTALL_MARKER_FILE && !isUninstallMarkerTempName(it.name) }
                if (!hasRemainingEntries) {
                    cleanupUninstallMarkersInModuleDir(moduleDir)
                    deleteModuleDirIfEmpty(moduleDir)
                }
            }
            true
        }
    }

    /** Remove imediatamente uma versão que não foi carregada nesta sessão. */
    fun deleteVersionDirNow(dirPath: String) {
        synchronized(lock) {
            val dir = File(dirPath)
            if (!isLexicallyInsideRoot(dir)) throw CdkSecurityException("Caminho fora da pasta de módulos")
            if (Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS) && !deleteTreeForce(dir)) {
                runCatching { addPendingGc(dir) }
                throw IOException("Não foi possível remover o diretório de versão ${dir.name}")
            }
            removePendingGc(dir)
            val parent = dir.parentFile
            if (parent != null && isInsideRoot(parent)) {
                val marker = File(parent, UNINSTALL_MARKER_FILE)
                if (!Files.exists(File(parent, CURRENT_FILE).toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    Files.exists(marker.toPath(), LinkOption.NOFOLLOW_LINKS)
                ) {
                    val parentChildren = listModuleDir(parent, "deleteVersionDirNow")
                    if (parentChildren != null &&
                        parentChildren.none { it.name != UNINSTALL_MARKER_FILE && !isUninstallMarkerTempName(it.name) }
                    ) {
                        cleanupUninstallMarkersInModuleDir(parent)
                    }
                }
            }
            deleteModuleDirIfEmpty(parent)
        }
    }

    // ---- Coleta diferida ----

    fun scheduleGc(dirPath: String) {
        synchronized(lock) { addPendingGc(File(dirPath)) }
    }

    /**
     * Apaga os diretórios pendentes em background antes da carga de DEX, além de instalações
     * temporárias interrompidas e do staging. Nunca apaga uma versão ativa nem diretórios não
     * listados em `.uninstalling` quando `current.json` está ausente. Retorna quantos diretórios
     * foram removidos.
     */
    fun cleanupPendingGc(excludeDirs: Set<String> = emptySet()): Int = synchronized(lock) {
        var removed = 0
        val active = activeVersionDirs()
        val mappedCanonical = excludeDirs
            .mapNotNull { path -> runCatching { File(path).canonicalPath }.getOrNull() }
            .toSet()
        val remaining = mutableListOf<PendingGcEntry>()
        for (entry in readPendingGc()) {
            val dir = File(entry.path)
            if (!isLexicallyInsideRoot(dir)) continue
            val isSymlink = Files.isSymbolicLink(dir.toPath())
            val dirCanonical = if (isSymlink) null else runCatching { dir.canonicalPath }.getOrNull()
            if (dirCanonical != null &&
                active.any { it == dirCanonical || it.startsWith(dirCanonical + File.separator) }
            ) {
                continue
            }
            if (dirCanonical != null &&
                mappedCanonical.any { it == dirCanonical || it.startsWith(dirCanonical + File.separator) }
            ) {
                remaining += entry
                continue
            }
            val parentModuleDir = dir.parentFile
            if (!isSymlink &&
                parentModuleDir != null &&
                isInsideRoot(parentModuleDir) &&
                !Files.exists(File(parentModuleDir, CURRENT_FILE).toPath(), LinkOption.NOFOLLOW_LINKS) &&
                inspectInstalledState(parentModuleDir.name) is InstalledModuleState.Corrupt
            ) {
                remaining += entry
                continue
            }
            if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                deleteModuleDirIfEmpty(parentModuleDir)
                continue
            }
            if (deleteTreeForce(dir)) {
                removed++
                deleteModuleDirIfEmpty(parentModuleDir)
            } else {
                remaining += entry
            }
        }
        runCatching { writePendingGc(remaining) }

        modulesRootDir.listFiles()
            ?.filter {
                it.isDirectory &&
                    !Files.isSymbolicLink(it.toPath()) &&
                    !it.name.startsWith(".") &&
                    it.name != PENDING_GC_FILE &&
                    it.name != "$PENDING_GC_FILE.tmp" &&
                    !isAtomicTempFileFor(it.name, PENDING_GC_FILE) &&
                    isInsideRoot(it)
            }
            ?.forEach { moduleDir ->
                val currentFile = File(moduleDir, CURRENT_FILE)
                val markerFile = File(moduleDir, UNINSTALL_MARKER_FILE)
                val state = inspectInstalledState(moduleDir.name)

                if (!Files.exists(currentFile.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    Files.exists(markerFile.toPath(), LinkOption.NOFOLLOW_LINKS)
                ) {
                    if (state is InstalledModuleState.Uninstalling) {
                        val markerDirs = readUninstallMarkerDirs(markerFile).orEmpty()
                        moduleDir.listFiles().orEmpty()
                            .filter {
                                val isSymlink = Files.isSymbolicLink(it.toPath())
                                (it.isDirectory || isSymlink) && (
                                    it.name in markerDirs ||
                                        it.name.startsWith(".tmp-") ||
                                        it.name.startsWith(".trash-")
                                    )
                            }
                            .forEach { child ->
                                if (!isLexicallyInsideRoot(child)) return@forEach
                                val isSymlink = Files.isSymbolicLink(child.toPath())
                                val childCanonical = if (isSymlink) null else runCatching { child.canonicalPath }.getOrNull()
                                if (!isSymlink && childCanonical != null && childCanonical in mappedCanonical) {
                                    runCatching { addPendingGc(child) }
                                    return@forEach
                                }
                                if (deleteTreeForce(child)) {
                                    removed++
                                    runCatching { removePendingGc(child) }
                                } else {
                                    runCatching { addPendingGc(child) }
                                }
                            }
                        val afterCleanupChildren = listModuleDir(moduleDir, "cleanupPendingGc")
                        if (afterCleanupChildren != null &&
                            afterCleanupChildren.none { it.name != UNINSTALL_MARKER_FILE && !isUninstallMarkerTempName(it.name) }
                        ) {
                            cleanupUninstallMarkersInModuleDir(moduleDir)
                        }
                        deleteModuleDirIfEmpty(moduleDir)
                    }
                    return@forEach
                }

                val activeState = state as? InstalledModuleState.VerifiedActive
                if (Files.exists(markerFile.toPath(), LinkOption.NOFOLLOW_LINKS) && activeState != null) {
                    val markerDirs = readUninstallMarkerDirs(markerFile)
                    if (markerDirs == null || activeState.pointer.versionDir !in markerDirs) {
                        cleanupUninstallMarkersInModuleDir(moduleDir)
                    }
                }

                val activeCanonical = activeState?.let { runCatching { File(it.record.installDirPath).canonicalPath }.getOrNull() }
                moduleDir.listFiles()?.filter { it.isDirectory || Files.isSymbolicLink(it.toPath()) }?.forEach { child ->
                    if (!isLexicallyInsideRoot(child)) return@forEach
                    if (child.name == CURRENT_FILE ||
                        child.name == UNINSTALL_MARKER_FILE ||
                        isUninstallMarkerTempName(child.name)
                    ) {
                        return@forEach
                    }
                    val isSymlink = Files.isSymbolicLink(child.toPath())
                    val childCanonical = if (isSymlink) null else runCatching { child.canonicalPath }.getOrNull()
                    if (!isSymlink && childCanonical != null && childCanonical in mappedCanonical) return@forEach
                    val isTempOrTrash = child.name.startsWith(".tmp-") || child.name.startsWith(".trash-")
                    val isSupersededInactive = activeCanonical != null && (isSymlink || childCanonical != activeCanonical)
                    if (isTempOrTrash || isSupersededInactive) {
                        if (deleteTreeForce(child)) {
                            removed++
                            runCatching { removePendingGc(child) }
                        }
                    }
                }
                if (state is InstalledModuleState.NotInstalled) {
                    deleteModuleDirIfEmpty(moduleDir)
                }
            }
        // Staging antigo (instalações interrompidas); arquivos recentes podem estar em uso.
        if (!Files.isSymbolicLink(stagingRootDir.toPath()) &&
            Files.isDirectory(stagingRootDir.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            val staleBefore = clock() - STAGING_STALE_MS
            stagingRootDir.listFiles()?.filter { it.lastModified() < staleBefore }?.forEach { deleteTreeForce(it) }
        }
        removed
    }

    fun pendingGcPaths(): List<String> = synchronized(lock) { readPendingGc().map { it.path } }

    private fun activeVersionDirs(): Set<String> =
        modulesRootDir.listFiles().orEmpty()
            .filter {
                it.isDirectory &&
                    !Files.isSymbolicLink(it.toPath()) &&
                    !it.name.startsWith(".") &&
                    isInsideRoot(it)
            }
            .mapNotNull { dir ->
                readCurrentPointer(dir)?.let { pointer ->
                    val versionDir = File(dir, pointer.versionDir)
                    if (!isInsideRoot(versionDir)) null else runCatching { versionDir.canonicalPath }.getOrNull()
                }
            }
            .toSet()

    private fun addPendingGc(dir: File) {
        if (!isLexicallyInsideRoot(dir)) throw CdkSecurityException("Caminho fora da pasta de módulos")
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
        if (!isDirectModulesRootDir(modulesRootDir)) return emptyList()
        val file = File(modulesRootDir, PENDING_GC_FILE)
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return runCatching { json.decodeFromString(pendingSerializer, file.readText(Charsets.UTF_8)) }
            .getOrDefault(emptyList())
    }

    private fun writePendingGc(entries: List<PendingGcEntry>) {
        val file = File(modulesRootDir, PENDING_GC_FILE)
        if (entries.isEmpty()) {
            if (isDirectModulesRootDir(modulesRootDir) &&
                (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file.toPath()))
            ) {
                runCatching { Files.deleteIfExists(file.toPath()) }
            }
            return
        }
        modulesRootDir.mkdirs()
        writeAtomically(file, json.encodeToString(pendingSerializer, entries).toByteArray(Charsets.UTF_8))
    }

    // ---- Ponteiro current.json ----

    private fun readCurrentPointer(moduleDir: File): CurrentPointer? {
        if (!isInsideRoot(moduleDir)) return null
        val file = File(moduleDir, CURRENT_FILE)
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val size = runCatching { Files.size(file.toPath()) }.getOrDefault(-1L)
        if (size <= 0L || size > 4096L) return null
        val pointer = runCatching {
            json.decodeFromString(CurrentPointer.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        return pointer.takeIf { isSafeName(it.versionDir) && it.versionDir != CURRENT_FILE }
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
        val parent = file.parentFile
            ?: throw CdkSecurityException("Caminho inválido para gravação atômica")
        val validParent = isDirectModulesRootDir(parent) || (
            isStrictlyInsideRootWithoutSymlinkAncestors(parent, allowLeafSymlink = false) &&
                Files.isDirectory(parent.toPath(), LinkOption.NOFOLLOW_LINKS)
            )
        if (!validParent || !isStrictlyInsideRootWithoutSymlinkAncestors(file, allowLeafSymlink = true)) {
            throw CdkSecurityException("Caminho fora da pasta de módulos para gravação atômica")
        }

        val parentPath = parent.toPath()
        var tmpPath: Path? = null
        var channel: FileChannel? = null
        for (attempt in 0 until 64) {
            val token = UUID.randomUUID().toString().replace("-", "").take(12)
            val candidate = parentPath.resolve("${file.name}.$token.tmp")
            try {
                channel = FileChannel.open(
                    candidate,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS,
                )
                tmpPath = candidate
                break
            } catch (_: FileAlreadyExistsException) {
                // Colisão ou arquivo pré-existente; gera novo sufixo aleatório.
            }
        }
        val createdTmp = tmpPath
            ?: throw IOException("Não foi possível criar arquivo temporário exclusivo para ${file.name}")
        val openChannel = channel
            ?: throw IOException("Não foi possível abrir canal temporário para ${file.name}")

        val targetPath = file.toPath()
        try {
            openChannel.use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) {
                    ch.write(buf)
                }
                ch.force(true)
            }
            if (!isDirectModulesRootDir(parent) &&
                !isStrictlyInsideRootWithoutSymlinkAncestors(parent, allowLeafSymlink = false)
            ) {
                throw CdkSecurityException("Ancestral inválido detectado antes da troca atômica")
            }
            if (Files.isSymbolicLink(targetPath)) {
                Files.deleteIfExists(targetPath)
            }
            try {
                Files.move(
                    createdTmp,
                    targetPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                if (Files.isSymbolicLink(targetPath)) {
                    Files.deleteIfExists(targetPath)
                }
                if (!createdTmp.toFile().renameTo(file)) {
                    throw IOException("Falha ao mover ${createdTmp.fileName} para ${file.name}", e)
                }
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(createdTmp) }
            throw t
        }
    }

    private fun moveAtomically(from: File, to: File) {
        val toPath = to.toPath()
        if (Files.isSymbolicLink(toPath)) {
            Files.deleteIfExists(toPath)
        }
        try {
            Files.move(from.toPath(), toPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            if (Files.isSymbolicLink(toPath)) {
                Files.deleteIfExists(toPath)
            }
            if (!from.renameTo(to)) throw IOException("Falha ao mover ${from.name} para ${to.name}", e)
        }
    }

    private fun cleanupUninstallMarkersInModuleDir(moduleDir: File) {
        if (!isInsideRoot(moduleDir)) return
        val candidates = buildList {
            add(File(moduleDir, UNINSTALL_MARKER_FILE))
            add(File(moduleDir, "$UNINSTALL_MARKER_FILE.tmp"))
            listModuleDir(moduleDir, "cleanupMarkers")?.forEach { entry ->
                if (isAtomicTempFileFor(entry.name, UNINSTALL_MARKER_FILE)) {
                    add(entry)
                }
            }
        }
        for (candidate in candidates) {
            if (Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                isLexicallyInsideRoot(candidate)
            ) {
                runCatching { deleteTreeForce(candidate) }
            }
        }
    }

    private fun encodeUninstallMarker(dirNames: Set<String>): ByteArray =
        dirNames.sorted()
            .joinToString("\n", postfix = if (dirNames.isEmpty()) "" else "\n") { "$UNINSTALL_DIR_PREFIX$it" }
            .toByteArray(Charsets.UTF_8)

    private fun readUninstallMarkerDirs(markerFile: File): Set<String>? {
        if (Files.isSymbolicLink(markerFile.toPath()) ||
            !Files.isRegularFile(markerFile.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            return null
        }
        val size = runCatching { Files.size(markerFile.toPath()) }.getOrDefault(-1L)
        if (size < 0L || size > MAX_UNINSTALL_MARKER_BYTES) return null
        val text = runCatching { markerFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val out = LinkedHashSet<String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty()) continue
            if (!line.startsWith(UNINSTALL_DIR_PREFIX)) return null
            val dirName = line.substring(UNINSTALL_DIR_PREFIX.length)
            if (!isSafeMarkerEntryName(dirName)) return null
            out += dirName
        }
        return out
    }

    private fun listModuleDir(moduleDir: File, phase: String): Array<File>? {
        val override = onListModuleDirForTest
        return if (override != null) {
            override(moduleDir, phase)
        } else {
            moduleDir.listFiles()
        }
    }

    private fun deleteTreeForce(target: File): Boolean {
        val targetPath = target.toPath()
        if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) return true
        if (Files.isSymbolicLink(targetPath)) {
            val unlinked = runCatching { Files.deleteIfExists(targetPath); true }.getOrElse {
                runCatching { targetPath.parent?.toFile()?.setWritable(true) }
                runCatching { Files.deleteIfExists(targetPath); true }.getOrDefault(false)
            }
            return unlinked && !Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
        }
        var allDeleted = true
        runCatching {
            Files.walkFileTree(
                targetPath,
                EnumSet.noneOf(FileVisitOption::class.java),
                Int.MAX_VALUE,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || Files.isSymbolicLink(dir)) {
                            val unlinked = runCatching { Files.deleteIfExists(dir); true }.getOrElse {
                                runCatching { dir.parent?.toFile()?.setWritable(true) }
                                runCatching { Files.deleteIfExists(dir); true }.getOrDefault(false)
                            }
                            if (!unlinked || Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                                allDeleted = false
                            }
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        runCatching { dir.toFile().setWritable(true) }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || Files.isSymbolicLink(file)) {
                            val unlinked = runCatching { Files.deleteIfExists(file); true }.getOrElse {
                                runCatching { file.parent?.toFile()?.setWritable(true) }
                                runCatching { Files.deleteIfExists(file); true }.getOrDefault(false)
                            }
                            if (!unlinked || Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                                allDeleted = false
                            }
                            return FileVisitResult.CONTINUE
                        }
                        val deleted = runCatching { Files.deleteIfExists(file); true }.getOrElse {
                            runCatching { file.parent?.toFile()?.setWritable(true) }
                            runCatching { file.toFile().setWritable(true) }
                            runCatching { Files.deleteIfExists(file); true }.getOrDefault(false)
                        }
                        if (!deleted || Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                            allDeleted = false
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException?): FileVisitResult {
                        if (Files.isSymbolicLink(file)) {
                            val unlinked = runCatching { Files.deleteIfExists(file); true }.getOrElse {
                                runCatching { file.parent?.toFile()?.setWritable(true) }
                                runCatching { Files.deleteIfExists(file); true }.getOrDefault(false)
                            }
                            if (!unlinked || Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                                allDeleted = false
                            }
                        } else {
                            val deleted = runCatching {
                                file.parent?.toFile()?.setWritable(true)
                                file.toFile().setWritable(true)
                                Files.deleteIfExists(file)
                                true
                            }.getOrDefault(false)
                            if (!deleted || Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                                allDeleted = false
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null) {
                            allDeleted = false
                        }
                        val deleted = runCatching { Files.deleteIfExists(dir); true }.getOrElse {
                            runCatching { dir.parent?.toFile()?.setWritable(true) }
                            if (!Files.isSymbolicLink(dir)) {
                                runCatching { dir.toFile().setWritable(true) }
                            }
                            runCatching { Files.deleteIfExists(dir); true }.getOrDefault(false)
                        }
                        if (!deleted || Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                            allDeleted = false
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }.onFailure {
            allDeleted = false
        }
        return allDeleted && !Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
    }

    private fun deleteModuleDirIfEmpty(moduleDir: File?) {
        if (moduleDir == null || !isInsideRoot(moduleDir)) return
        val path = moduleDir.toPath()
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return
        val children = listModuleDir(moduleDir, "deleteModuleDirIfEmpty") ?: return
        if (children.isEmpty()) {
            runCatching { Files.deleteIfExists(path) }
        }
    }

    private fun hasNoDotOrInvalidRawSegments(file: File): Boolean {
        val rawPathStr = file.path
        if (rawPathStr.isEmpty() || '\u0000' in rawPathStr) return false
        for (rawSeg in rawPathStr.split('/', '\\')) {
            if (rawSeg.isEmpty()) continue
            if (rawSeg == "." || rawSeg == "..") return false
        }
        val absRaw = runCatching { file.toPath().toAbsolutePath() }.getOrNull() ?: return false
        if (absRaw.root == null) return false
        for (i in 0 until absRaw.nameCount) {
            val seg = absRaw.getName(i).toString()
            if (seg.isEmpty() || seg == "." || seg == ".." ||
                '/' in seg || '\\' in seg || '\u0000' in seg
            ) {
                return false
            }
        }
        return true
    }

    private fun extractStrictRelativeSegments(entryAbsRaw: Path, prefix: Path): List<Path>? {
        val entryRoot = entryAbsRaw.root ?: return null
        val prefixRoot = prefix.root ?: return null
        if (entryRoot != prefixRoot) return null
        val prefixCount = prefix.nameCount
        val entryCount = entryAbsRaw.nameCount
        if (entryCount <= prefixCount) return null
        for (i in 0 until prefixCount) {
            val prefixSeg = prefix.getName(i).toString()
            if (prefixSeg.isEmpty() || prefixSeg == "." || prefixSeg == "..") return null
            if (entryAbsRaw.getName(i) != prefix.getName(i)) return null
        }
        return (prefixCount until entryCount).map { entryAbsRaw.getName(it) }
    }

    private fun isDirectModulesRootDir(dir: File): Boolean {
        if (!hasNoDotOrInvalidRawSegments(dir)) return false
        val rootReal = runCatching { modulesRootDir.toPath().toRealPath() }.getOrNull() ?: return false
        if (!Files.isDirectory(rootReal, LinkOption.NOFOLLOW_LINKS)) return false
        val rootAbsNorm = runCatching { modulesRootDir.toPath().toAbsolutePath().normalize() }.getOrNull() ?: return false
        val canMatchRootAbsNorm = rootAbsNorm == rootReal ||
            runCatching { rootAbsNorm.toRealPath() == rootReal }.getOrDefault(false)
        val dirAbsRaw = runCatching { dir.toPath().toAbsolutePath() }.getOrNull() ?: return false
        if (dirAbsRaw != rootReal && (!canMatchRootAbsNorm || dirAbsRaw != rootAbsNorm)) {
            return false
        }
        val dirPath = dir.toPath()
        if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        return runCatching { dirPath.toRealPath() == rootReal }.getOrDefault(false)
    }

    private fun isStrictlyInsideRootWithoutSymlinkAncestors(
        entry: File,
        allowLeafSymlink: Boolean,
    ): Boolean {
        val rawPathStr = entry.path
        if (rawPathStr.isEmpty() || '\u0000' in rawPathStr) return false
        if (!hasNoDotOrInvalidRawSegments(entry)) return false

        val rootReal = runCatching { modulesRootDir.toPath().toRealPath() }.getOrNull() ?: return false
        if (!Files.isDirectory(rootReal, LinkOption.NOFOLLOW_LINKS)) return false
        val rootAbsNorm = runCatching { modulesRootDir.toPath().toAbsolutePath().normalize() }.getOrNull() ?: return false
        val canMatchRootAbsNorm = rootAbsNorm == rootReal ||
            runCatching { rootAbsNorm.toRealPath() == rootReal }.getOrDefault(false)

        val entryAbsRaw = runCatching { entry.toPath().toAbsolutePath() }.getOrNull() ?: return false
        val segments = extractStrictRelativeSegments(entryAbsRaw, rootReal)
            ?: (if (canMatchRootAbsNorm) extractStrictRelativeSegments(entryAbsRaw, rootAbsNorm) else null)
            ?: return false
        if (segments.isEmpty()) return false

        var cur = rootReal
        for (i in segments.indices) {
            val segPath = segments[i]
            val seg = segPath.toString()
            if (seg.isEmpty() || seg == "." || seg == ".." ||
                '/' in seg || '\\' in seg || '\u0000' in seg
            ) {
                return false
            }
            cur = cur.resolve(segPath)
            if (i < segments.lastIndex) {
                if (Files.isSymbolicLink(cur)) return false
                if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isDirectory(cur, LinkOption.NOFOLLOW_LINKS)
                ) {
                    return false
                }
            } else {
                if (!allowLeafSymlink && Files.isSymbolicLink(cur)) return false
            }
        }

        if (!Files.isSymbolicLink(cur) && Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
            val realInside = runCatching {
                val real = cur.toRealPath()
                real.startsWith(rootReal) && real != rootReal
            }.getOrDefault(false)
            if (!realInside) return false
        }
        return true
    }

    private fun isInsideRoot(dir: File): Boolean =
        isStrictlyInsideRootWithoutSymlinkAncestors(dir, allowLeafSymlink = false)

    private fun isLexicallyInsideRoot(entry: File): Boolean =
        isStrictlyInsideRootWithoutSymlinkAncestors(entry, allowLeafSymlink = true)

    private fun ensureInside(dir: File) {
        if (!isInsideRoot(dir)) throw CdkSecurityException("Caminho fora da pasta de módulos")
    }

    private fun allocateUniqueVersionDirName(moduleDir: File, manifest: ModuleManifest): String {
        repeat(64) {
            val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
            val candidate = "v${manifest.versionCode}-$suffix"
            if (!Files.exists(File(moduleDir, candidate).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return candidate
            }
        }
        throw IOException("Não foi possível alocar pasta exclusiva de versão para ${manifest.id}")
    }

    companion object {
        const val MANIFEST_FILE = "manifest.json"
        const val SIGNATURE_FILE = "manifest.sig"
        const val DEX_JAR_NAME = "code.dex.jar"
        const val CURRENT_FILE = "current.json"
        const val PENDING_GC_FILE = "pending_gc.json"
        const val UNINSTALL_MARKER_FILE = ".uninstalling"
        private const val UNINSTALL_DIR_PREFIX = "dir="
        private const val MAX_UNINSTALL_MARKER_BYTES = 64L * 1024
        private const val MAX_MANIFEST_READ_BYTES = 256L * 1024
        private const val MAX_VERSION_NAME = 64
        private const val STAGING_STALE_MS = 10L * 60 * 1000

        /** Nome de arquivo simples (sem separadores, sem `.`/`..`, sem iniciar com ponto). */
        internal fun isSafeName(name: String): Boolean =
            name.isNotEmpty() && name.length <= 128 && !name.startsWith(".") &&
                name.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' || it == '.' }

        private fun isSafeMarkerEntryName(name: String): Boolean =
            name.isNotEmpty() &&
                name.length <= 128 &&
                name != "." &&
                name != ".." &&
                name != CURRENT_FILE &&
                name != "$CURRENT_FILE.tmp" &&
                !isAtomicTempFileFor(name, CURRENT_FILE) &&
                name != UNINSTALL_MARKER_FILE &&
                !isUninstallMarkerTempName(name) &&
                !name.contains('/') &&
                !name.contains('\\') &&
                name.none { it < ' ' || it == '\u007F' }

        private fun isAtomicTempFileFor(name: String, baseName: String): Boolean {
            val prefix = "$baseName."
            val suffix = ".tmp"
            if (name.length != prefix.length + 12 + suffix.length) return false
            if (!name.startsWith(prefix) || !name.endsWith(suffix)) return false
            val token = name.substring(prefix.length, name.length - suffix.length)
            return token.length == 12 && token.all { (it in '0'..'9') || (it in 'a'..'f') }
        }

        private fun isUninstallMarkerTempName(name: String): Boolean =
            name == "$UNINSTALL_MARKER_FILE.tmp" || isAtomicTempFileFor(name, UNINSTALL_MARKER_FILE)

        /** `<versionCode>-<version>` legado com caracteres fora de `[A-Za-z0-9._-]` trocados por `_`. */
        internal fun versionDirName(manifest: ModuleManifest): String {
            val safeVersion = manifest.version.map { c ->
                if ((c.isLetterOrDigit() && c.code < 128) || c == '.' || c == '-' || c == '_') c else '_'
            }.joinToString("").take(MAX_VERSION_NAME)
            return "${manifest.versionCode}-$safeVersion"
        }

        /** Aceita tanto o formato único imutável `v<versionCode>-<token>` quanto o formato legado `<versionCode>-<version>`. */
        internal fun matchesVersionDirForManifest(dirName: String, manifest: ModuleManifest): Boolean {
            if (!isSafeName(dirName)) return false
            val prefix = "v${manifest.versionCode}-"
            if (dirName.startsWith(prefix)) {
                val token = dirName.substring(prefix.length)
                return token.length >= 8 && token.all { (it in '0'..'9') || (it in 'a'..'f') || (it in 'A'..'F') }
            }
            return dirName == versionDirName(manifest)
        }
    }
}
