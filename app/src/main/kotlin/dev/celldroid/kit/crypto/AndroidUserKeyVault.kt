package dev.celldroid.kit.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.VisibleForTesting
import dev.celldroid.core.crypto.KeyParseErrorKind
import dev.celldroid.core.crypto.KeyParseException
import dev.celldroid.core.crypto.KeyVaultCorruptedException
import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.kit.R
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal interface UserKeyBlobCipher {
    fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray>
    fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray
    fun deleteKey()
}

/** Motivos tipados para bloqueio ou falha de recuperação transacional entre cofres locais. */
enum class VaultRecoveryErrorReason {
    UNRESOLVED_JOURNAL_BARRIER,
    JOURNAL_CORRUPTED,
    BACKUP_MISSING_OR_CORRUPTED,
    RESTORE_IO_FAILED,
    ROLLBACK_FAILED,
}

/**
 * Exceção tipada lançada quando existe recuperação transacional (`vault_tx.journal`) pendente ou
 * inconclusiva entre os cofres locais, bloqueando novas mutações para preservar os backups.
 */
class VaultRecoveryPendingException(
    val reason: VaultRecoveryErrorReason,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Coordenador determinístico entre cofres (`main -> save` lock order) e diário persistente
 * de recuperação transacional para garantir atomicidade contra concorrência e falhas abruptas.
 */
internal object CrossVaultCoordinator {
    const val JOURNAL_FILE_NAME = "vault_tx.journal"
    const val JOURNAL_PTR_FILE_NAME = "vault_tx.ptr"
    const val ABORT_SENTINEL_FILE_NAME = "vault_tx.abort"
    const val MAIN_STAGED_FILE_NAME = "user_keys_vault.staged"
    const val MAIN_BACKUP_FILE_NAME = "user_keys_vault.bak"
    val SAVE_STAGED_FILE_NAME = "save_tools_vault" + ".staged"
    val SAVE_BACKUP_FILE_NAME = "save_tools_vault" + ".bak"

    const val STATE_PREPARED: Byte = 1
    const val STATE_PROMOTING: Byte = 2
    const val STATE_ABORTING: Byte = 3
    const val STATE_COMMITTED: Byte = 4
    const val STATE_ROLLED_BACK: Byte = 5
    private const val JOURNAL_MAGIC = 0x5654584A // "VTXJ"
    private const val JOURNAL_VERSION = 2
    private const val SHA256_BYTES = 32
    private val ABORT_SENTINEL_MAGIC_BYTES = byteArrayOf(0x56, 0x54, 0x58, 0x41, 0x0A) // "VTXA\n"
    internal const val DEFAULT_RECOVERY_PENDING_MESSAGE =
        "Recuperação transacional pendente entre os cofres locais; operação bloqueada para preservar os backups."
    private const val JOURNAL_CORRUPTED_MESSAGE =
        "Falha na recuperação transacional dos cofres: diário de transação ausente ou corrompido."
    private const val BACKUP_CORRUPTED_MESSAGE =
        "Falha na recuperação transacional dos cofres: arquivo de backup ausente ou corrompido."
    private const val RESTORE_VERIFICATION_MESSAGE =
        "Falha ao restaurar ou verificar a integridade dos cofres locais."
    private const val ABORT_PERSIST_FAILED_MESSAGE =
        "Falha ao persistir o estado de aborto transacional entre os cofres locais."

    private val mainVaultLock = ReentrantLock()
    private val saveVaultLock = ReentrantLock()
    private val mainStatusRefreshers = ConcurrentHashMap<String, () -> Unit>()
    private val saveStatusRefreshers = ConcurrentHashMap<String, () -> Unit>()
    private val failedRecoveryByDir = ConcurrentHashMap<String, VaultRecoveryPendingException>()
    private val failedVaultIdentities = ConcurrentHashMap<Int, VaultRecoveryPendingException>()

    class SimulatedCrashError(message: String = "Queda simulada de processo entre cofres.") : Error(message)

    @VisibleForTesting
    @Volatile
    var onAfterJournalPreparedForTest: (() -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onAfterFirstVaultMoveForTest: (() -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onBeforeRollbackRestoreForTest: (() -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onBeforeWriteJournalStateForTest: ((Byte) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onAfterJournalCommittedForTest: (() -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onAfterJournalRolledBackForTest: (() -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onAfterFirstBackupDeletedForTest: (() -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onAfterBothBackupsDeletedForTest: (() -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onSyncDirectoryForTest: ((File) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onAtomicMoveForTest: ((File, File) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var onBeforeDeleteControlFileForTest: ((File) -> Unit)? = null

    @VisibleForTesting
    internal fun resetTestHooksForTest() {
        onAfterJournalPreparedForTest = null
        onAfterFirstVaultMoveForTest = null
        onBeforeRollbackRestoreForTest = null
        onBeforeWriteJournalStateForTest = null
        onAfterJournalCommittedForTest = null
        onAfterJournalRolledBackForTest = null
        onAfterFirstBackupDeletedForTest = null
        onAfterBothBackupsDeletedForTest = null
        onSyncDirectoryForTest = null
        onAtomicMoveForTest = null
        onBeforeDeleteControlFileForTest = null
    }

    internal fun clearInMemoryLatchesForSimulatedProcessRestartForTest() {
        failedRecoveryByDir.clear()
        failedVaultIdentities.clear()
    }

    internal fun readJournalStateForTest(file: File): Byte? = readJournalOrNull(file)?.state

    class JournalRecord(
        val state: Byte,
        val mainExisted: Boolean,
        val mainPreSize: Long,
        val mainStagedSize: Long,
        val mainTargetPath: String,
        val mainStagedPath: String,
        val mainBackupPath: String,
        val mainStagedSha256: ByteArray,
        val mainBackupSha256: ByteArray,
        val saveExisted: Boolean,
        val savePreSize: Long,
        val saveStagedSize: Long,
        val saveTargetPath: String,
        val saveStagedPath: String,
        val saveBackupPath: String,
        val saveStagedSha256: ByteArray,
        val saveBackupSha256: ByteArray,
    ) {
        fun withState(nextState: Byte): JournalRecord = JournalRecord(
            state = nextState,
            mainExisted = mainExisted,
            mainPreSize = mainPreSize,
            mainStagedSize = mainStagedSize,
            mainTargetPath = mainTargetPath,
            mainStagedPath = mainStagedPath,
            mainBackupPath = mainBackupPath,
            mainStagedSha256 = mainStagedSha256,
            mainBackupSha256 = mainBackupSha256,
            saveExisted = saveExisted,
            savePreSize = savePreSize,
            saveStagedSize = saveStagedSize,
            saveTargetPath = saveTargetPath,
            saveStagedPath = saveStagedPath,
            saveBackupPath = saveBackupPath,
            saveStagedSha256 = saveStagedSha256,
            saveBackupSha256 = saveBackupSha256,
        )
    }

    fun <R> withMainVaultLock(block: () -> R): R {
        check(!saveVaultLock.isHeldByCurrentThread || mainVaultLock.isHeldByCurrentThread) {
            "Violação da hierarquia de bloqueio: save -> main"
        }
        return mainVaultLock.withLock(block)
    }

    fun <R> withSaveVaultLock(block: () -> R): R = saveVaultLock.withLock(block)

    fun <R> withCrossVaultLocks(block: () -> R): R =
        withMainVaultLock {
            withSaveVaultLock(block)
        }

    fun canonicalPath(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

    fun registerMainStatusRefresher(canonicalVaultPath: String, refresher: () -> Unit) {
        mainStatusRefreshers[canonicalVaultPath] = refresher
    }

    fun registerSaveStatusRefresher(canonicalVaultPath: String, refresher: () -> Unit) {
        saveStatusRefreshers[canonicalVaultPath] = refresher
    }

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256TwoParts(part1: ByteArray, part2: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").apply {
            update(part1)
            update(part2)
        }.digest()

    fun syncDirectoryStrict(dir: File?) {
        if (dir == null || !dir.isDirectory) {
            throw IOException("Diretório do cofre ausente ou inválido para sincronização durável.")
        }
        try {
            onSyncDirectoryForTest?.invoke(dir)
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { ch ->
                ch.force(true)
            }
        } catch (crash: SimulatedCrashError) {
            throw crash
        } catch (io: IOException) {
            throw io
        } catch (t: Throwable) {
            throw IOException("Falha ao sincronizar diretório do cofre.", t)
        }
    }

    private fun syncDirectoryBestEffort(dir: File?) {
        if (dir == null || !dir.isDirectory) return
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { ch ->
                ch.force(true)
            }
        }
    }

    fun moveAtomically(from: File, to: File) {
        val parent = (to.parentFile ?: to.absoluteFile.parentFile)?.apply { mkdirs() }
        onAtomicMoveForTest?.invoke(from, to)
        Files.move(
            from.toPath(),
            to.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
        syncDirectoryStrict(parent)
    }

    fun writeSyncedFile(target: File, part1: ByteArray, part2: ByteArray? = null) {
        val parent = (target.parentFile ?: target.absoluteFile.parentFile ?: File(".")).apply { mkdirs() }
        val tmp = File.createTempFile("vault_io_", ".tmp", parent)
        try {
            tmp.outputStream().use { fos ->
                fos.write(part1)
                if (part2 != null) {
                    fos.write(part2)
                }
                fos.fd.sync()
            }
            moveAtomically(tmp, target)
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw t
        }
    }

    private fun writeAbortSentinelInDirBestEffort(dir: File) {
        runCatching { dir.mkdirs() }
        val abortFile = File(dir, ABORT_SENTINEL_FILE_NAME)
        val syncedAtomically = runCatching {
            writeSyncedFile(abortFile, ABORT_SENTINEL_MAGIC_BYTES)
            true
        }.getOrDefault(false)
        if (!syncedAtomically) {
            runCatching {
                abortFile.outputStream().use { fos ->
                    fos.write(ABORT_SENTINEL_MAGIC_BYTES)
                    fos.fd.sync()
                }
                syncDirectoryBestEffort(dir)
            }
        }
    }

    fun writeAbortSentinelBestEffort(mainDir: File, saveDir: File) {
        writeAbortSentinelInDirBestEffort(mainDir)
        if (canonicalPath(saveDir) != canonicalPath(mainDir)) {
            writeAbortSentinelInDirBestEffort(saveDir)
        }
    }

    fun scrubAndDelete(file: File) {
        if (!file.exists()) return
        val parent = file.parentFile ?: file.absoluteFile.parentFile
        if (file.isFile) {
            runCatching {
                val scrubLen = minOf(file.length(), 65_536L).toInt()
                if (scrubLen > 0) {
                    file.outputStream().use { fos ->
                        fos.write(ByteArray(scrubLen))
                        fos.fd.sync()
                    }
                }
            }
        }
        Files.deleteIfExists(file.toPath())
        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Falha ao remover arquivo temporário/backup do cofre: ${file.name}")
        }
        syncDirectoryStrict(parent)
    }

    fun deleteControlFileVerified(file: File) {
        val path = file.toPath()
        if (!file.exists() && !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        onBeforeDeleteControlFileForTest?.invoke(file)
        Files.deleteIfExists(path)
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Falha ao remover arquivo de controle transacional: ${file.name}")
        }
        syncDirectoryStrict(file.parentFile ?: file.absoluteFile.parentFile)
    }

    fun writeJournalSync(mainDir: File, saveDir: File, record: JournalRecord): Pair<File, File?> {
        onBeforeWriteJournalStateForTest?.invoke(record.state)
        mainDir.mkdirs()
        saveDir.mkdirs()
        val bodyBaos = ByteArrayOutputStream(320)
        DataOutputStream(bodyBaos).use { out ->
            out.writeInt(JOURNAL_MAGIC)
            out.writeInt(JOURNAL_VERSION)
            out.writeByte(record.state.toInt())
            out.writeBoolean(record.mainExisted)
            out.writeLong(record.mainPreSize)
            out.writeLong(record.mainStagedSize)
            out.writeUTF(record.mainTargetPath)
            out.writeUTF(record.mainStagedPath)
            out.writeUTF(record.mainBackupPath)
            out.write(record.mainStagedSha256)
            out.write(record.mainBackupSha256)
            out.writeBoolean(record.saveExisted)
            out.writeLong(record.savePreSize)
            out.writeLong(record.saveStagedSize)
            out.writeUTF(record.saveTargetPath)
            out.writeUTF(record.saveStagedPath)
            out.writeUTF(record.saveBackupPath)
            out.write(record.saveStagedSha256)
            out.write(record.saveBackupSha256)
            out.flush()
        }
        val bodyBytes = bodyBaos.toByteArray()
        val crcValue = CRC32().apply { update(bodyBytes) }.value.toInt()
        val fullBytes = ByteBuffer.allocate(bodyBytes.size + 4)
            .put(bodyBytes)
            .putInt(crcValue)
            .array()

        val journalFile = File(mainDir, JOURNAL_FILE_NAME)
        writeSyncedFile(journalFile, fullBytes)

        val ptrFile = if (canonicalPath(mainDir) != canonicalPath(saveDir)) {
            File(saveDir, JOURNAL_PTR_FILE_NAME).also { ptr ->
                if (record.state == STATE_PREPARED || !ptr.isFile) {
                    writeSyncedFile(ptr, journalFile.absolutePath.toByteArray(Charsets.UTF_8))
                }
            }
        } else {
            null
        }
        return journalFile to ptrFile
    }

    fun cleanupCompletedTransactionArtifactsLocked(
        mainDir: File,
        saveDir: File,
        mainStaged: File?,
        saveStaged: File?,
        mainBackup: File?,
        saveBackup: File?,
        ptrFile: File?,
        journalFile: File?,
        fireCleanupTestHooks: Boolean = true,
    ) {
        val distinctDirs = canonicalPath(saveDir) != canonicalPath(mainDir)
        mainBackup?.let(::scrubAndDelete)
        if (fireCleanupTestHooks) {
            onAfterFirstBackupDeletedForTest?.invoke()
        }
        saveBackup?.let(::scrubAndDelete)
        if (fireCleanupTestHooks) {
            onAfterBothBackupsDeletedForTest?.invoke()
        }
        mainStaged?.let(::scrubAndDelete)
        saveStaged?.let(::scrubAndDelete)

        deleteControlFileVerified(File(mainDir, ABORT_SENTINEL_FILE_NAME))
        if (distinctDirs) {
            deleteControlFileVerified(File(saveDir, ABORT_SENTINEL_FILE_NAME))
        }

        ptrFile?.let(::deleteControlFileVerified)
        val savePtr = File(saveDir, JOURNAL_PTR_FILE_NAME)
        if (ptrFile == null || canonicalPath(ptrFile) != canonicalPath(savePtr)) {
            deleteControlFileVerified(savePtr)
        }

        journalFile?.let(::deleteControlFileVerified)
        val mainJournal = File(mainDir, JOURNAL_FILE_NAME)
        if (journalFile == null || canonicalPath(journalFile) != canonicalPath(mainJournal)) {
            deleteControlFileVerified(mainJournal)
        }

        syncDirectoryStrict(saveDir)
        syncDirectoryStrict(mainDir)
    }

    fun hasPendingRecoveryArtifacts(dir: File): Boolean {
        if (!dir.isDirectory) return false
        return File(dir, JOURNAL_FILE_NAME).exists() ||
            File(dir, JOURNAL_PTR_FILE_NAME).exists() ||
            File(dir, ABORT_SENTINEL_FILE_NAME).exists() ||
            File(dir, MAIN_STAGED_FILE_NAME).isFile ||
            File(dir, MAIN_BACKUP_FILE_NAME).isFile ||
            File(dir, SAVE_STAGED_FILE_NAME).isFile ||
            File(dir, SAVE_BACKUP_FILE_NAME).isFile
    }

    fun hasJournalMarkerOnDisk(dir: File): Boolean =
        dir.isDirectory && (
            File(dir, JOURNAL_FILE_NAME).exists() ||
                File(dir, JOURNAL_PTR_FILE_NAME).exists() ||
                File(dir, ABORT_SENTINEL_FILE_NAME).exists()
            )

    fun isRecoveryBlocked(dir: File): Boolean =
        failedRecoveryByDir.containsKey(canonicalPath(dir)) || hasJournalMarkerOnDisk(dir)

    fun ensureVaultInstanceAllowed(vaultInstance: Any) {
        val latched = failedVaultIdentities[System.identityHashCode(vaultInstance)] ?: return
        throw VaultRecoveryPendingException(
            reason = latched.reason,
            message = latched.message ?: DEFAULT_RECOVERY_PENDING_MESSAGE,
            cause = latched,
        )
    }

    fun ensureMutationAllowedInDir(dir: File) {
        failedRecoveryByDir[canonicalPath(dir)]?.let { latched ->
            throw VaultRecoveryPendingException(
                reason = latched.reason,
                message = latched.message ?: DEFAULT_RECOVERY_PENDING_MESSAGE,
                cause = latched,
            )
        }
        if (hasJournalMarkerOnDisk(dir)) {
            throw VaultRecoveryPendingException(
                reason = VaultRecoveryErrorReason.UNRESOLVED_JOURNAL_BARRIER,
                message = DEFAULT_RECOVERY_PENDING_MESSAGE,
            )
        }
    }

    fun latchRecoveryFailure(
        dirs: Iterable<File?>,
        error: Throwable,
        defaultReason: VaultRecoveryErrorReason = VaultRecoveryErrorReason.ROLLBACK_FAILED,
    ): VaultRecoveryPendingException {
        val pending = error as? VaultRecoveryPendingException ?: VaultRecoveryPendingException(
            reason = defaultReason,
            message = RESTORE_VERIFICATION_MESSAGE,
            cause = error,
        )
        for (d in dirs) {
            if (d != null) {
                failedRecoveryByDir[canonicalPath(d)] = pending
            }
        }
        return pending
    }

    fun latchVaultInstancesFailure(
        vaults: Iterable<Any?>,
        dirs: Iterable<File?>,
        error: Throwable,
    ): VaultRecoveryPendingException {
        val pending = latchRecoveryFailure(dirs, error, VaultRecoveryErrorReason.ROLLBACK_FAILED)
        for (v in vaults) {
            if (v != null) {
                failedVaultIdentities[System.identityHashCode(v)] = pending
            }
        }
        return pending
    }

    fun matchesExpectedPreState(
        target: File,
        existed: Boolean,
        expectedSize: Long,
        expectedSha256: ByteArray,
    ): Boolean =
        if (!existed) {
            !target.exists()
        } else {
            target.isFile &&
                expectedSize >= 0L &&
                target.length() == expectedSize &&
                fileSha256Matches(target, expectedSha256)
        }

    fun matchesExpectedPostState(
        target: File,
        expectedSize: Long,
        expectedSha256: ByteArray,
    ): Boolean =
        target.isFile &&
            expectedSize > 0L &&
            target.length() == expectedSize &&
            fileSha256Matches(target, expectedSha256)

    fun verifyTargetPreStateLocked(
        target: File,
        existed: Boolean,
        expectedSize: Long,
        expectedSha256: ByteArray,
    ) {
        if (!matchesExpectedPreState(target, existed, expectedSize, expectedSha256)) {
            throw VaultRecoveryPendingException(
                reason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
                message = RESTORE_VERIFICATION_MESSAGE,
            )
        }
    }

    fun verifyTargetPostStateLocked(
        target: File,
        expectedSize: Long,
        expectedSha256: ByteArray,
    ) {
        if (!matchesExpectedPostState(target, expectedSize, expectedSha256)) {
            throw VaultRecoveryPendingException(
                reason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
                message = RESTORE_VERIFICATION_MESSAGE,
            )
        }
    }

    private fun persistAbortingOrThrowLocked(
        record: JournalRecord,
        mainDir: File,
        saveDir: File,
    ) {
        try {
            writeJournalSync(mainDir, saveDir, record.withState(STATE_ABORTING))
        } catch (crash: SimulatedCrashError) {
            throw crash
        } catch (abortWriteErr: Throwable) {
            writeAbortSentinelBestEffort(mainDir, saveDir)
            throw latchRecoveryFailure(
                dirs = listOf(mainDir, saveDir),
                error = VaultRecoveryPendingException(
                    reason = VaultRecoveryErrorReason.ROLLBACK_FAILED,
                    message = ABORT_PERSIST_FAILED_MESSAGE,
                    cause = abortWriteErr,
                ),
            )
        }
    }

    fun rollbackPreparedTransactionAndVerifyLocked(
        record: JournalRecord,
        mainDir: File,
        saveDir: File,
    ) {
        if (record.state != STATE_ABORTING) {
            persistAbortingOrThrowLocked(record, mainDir, saveDir)
        }
        try {
            onBeforeRollbackRestoreForTest?.invoke()
        } catch (crash: SimulatedCrashError) {
            throw crash
        } catch (hookErr: Throwable) {
            throw latchRecoveryFailure(
                dirs = listOf(mainDir, saveDir),
                error = hookErr,
                defaultReason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
            )
        }

        val mainTarget = File(record.mainTargetPath)
        val mainBackup = File(record.mainBackupPath)
        val saveTarget = File(record.saveTargetPath)
        val saveBackup = File(record.saveBackupPath)

        var firstError: Throwable? = null
        try {
            restoreAndVerifyVaultToPreStateIfNeededLocked(
                target = mainTarget,
                backup = mainBackup,
                existed = record.mainExisted,
                expectedPreSize = record.mainPreSize,
                expectedBackupSha256 = record.mainBackupSha256,
            )
        } catch (crash: SimulatedCrashError) {
            throw crash
        } catch (t: Throwable) {
            firstError = t
        }
        try {
            restoreAndVerifyVaultToPreStateIfNeededLocked(
                target = saveTarget,
                backup = saveBackup,
                existed = record.saveExisted,
                expectedPreSize = record.savePreSize,
                expectedBackupSha256 = record.saveBackupSha256,
            )
        } catch (crash: SimulatedCrashError) {
            throw crash
        } catch (t: Throwable) {
            if (firstError == null) {
                firstError = t
            } else {
                firstError.addSuppressed(t)
            }
        }
        if (firstError != null) {
            throw latchRecoveryFailure(
                dirs = listOf(mainDir, saveDir),
                error = firstError,
                defaultReason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
            )
        }

        verifyTargetPreStateLocked(mainTarget, record.mainExisted, record.mainPreSize, record.mainBackupSha256)
        verifyTargetPreStateLocked(saveTarget, record.saveExisted, record.savePreSize, record.saveBackupSha256)

        try {
            writeJournalSync(mainDir, saveDir, record.withState(STATE_ROLLED_BACK))
        } catch (crash: SimulatedCrashError) {
            throw crash
        } catch (rbPersistErr: Throwable) {
            throw latchRecoveryFailure(
                dirs = listOf(mainDir, saveDir),
                error = VaultRecoveryPendingException(
                    reason = VaultRecoveryErrorReason.ROLLBACK_FAILED,
                    message = RESTORE_VERIFICATION_MESSAGE,
                    cause = rbPersistErr,
                ),
            )
        }
        onAfterJournalRolledBackForTest?.invoke()
    }

    fun recoverPendingJournalIfNeeded(dir: File) {
        failedRecoveryByDir[canonicalPath(dir)]?.let { latched ->
            throw VaultRecoveryPendingException(
                reason = latched.reason,
                message = latched.message ?: DEFAULT_RECOVERY_PENDING_MESSAGE,
                cause = latched,
            )
        }
        if (!hasPendingRecoveryArtifacts(dir)) return
        if (saveVaultLock.isHeldByCurrentThread && !mainVaultLock.isHeldByCurrentThread) {
            ensureMutationAllowedInDir(dir)
            throw IllegalStateException("Violação da hierarquia de bloqueio: save -> main")
        }
        withCrossVaultLocks {
            recoverPendingJournalLocked(dir)
        }
    }

    internal fun recoverPendingJournalLocked(dir: File) {
        failedRecoveryByDir[canonicalPath(dir)]?.let { latched ->
            throw VaultRecoveryPendingException(
                reason = latched.reason,
                message = latched.message ?: DEFAULT_RECOVERY_PENDING_MESSAGE,
                cause = latched,
            )
        }
        if (!hasPendingRecoveryArtifacts(dir)) return
        val directJournal = File(dir, JOURNAL_FILE_NAME)
        val ptrFile = File(dir, JOURNAL_PTR_FILE_NAME)
        val directAbort = File(dir, ABORT_SENTINEL_FILE_NAME)
        if (!directJournal.exists() && !ptrFile.exists()) {
            if (directAbort.exists()) {
                throw latchRecoveryFailure(
                    dirs = listOf(dir),
                    error = VaultRecoveryPendingException(
                        reason = VaultRecoveryErrorReason.JOURNAL_CORRUPTED,
                        message = JOURNAL_CORRUPTED_MESSAGE,
                    ),
                )
            }
            cleanOrphanArtifactsInDir(dir)
            return
        }

        val resolvedJournal = when {
            directJournal.exists() -> {
                if (!directJournal.isFile) {
                    throw latchRecoveryFailure(
                        dirs = listOf(dir),
                        error = VaultRecoveryPendingException(
                            reason = VaultRecoveryErrorReason.JOURNAL_CORRUPTED,
                            message = JOURNAL_CORRUPTED_MESSAGE,
                        ),
                    )
                }
                directJournal
            }
            else -> {
                val targetPath = if (ptrFile.isFile) {
                    runCatching { ptrFile.readText(Charsets.UTF_8).trim() }.getOrNull()
                } else {
                    null
                }
                val targetFile = targetPath?.takeIf { it.isNotEmpty() }?.let(::File)
                if (targetFile == null || !targetFile.isFile) {
                    throw latchRecoveryFailure(
                        dirs = listOf(dir, targetFile?.parentFile),
                        error = VaultRecoveryPendingException(
                            reason = VaultRecoveryErrorReason.JOURNAL_CORRUPTED,
                            message = JOURNAL_CORRUPTED_MESSAGE,
                        ),
                    )
                }
                targetFile
            }
        }

        val record = readJournalOrNull(resolvedJournal) ?: throw latchRecoveryFailure(
            dirs = listOf(dir, resolvedJournal.parentFile),
            error = VaultRecoveryPendingException(
                reason = VaultRecoveryErrorReason.JOURNAL_CORRUPTED,
                message = JOURNAL_CORRUPTED_MESSAGE,
            ),
        )

        val mainTarget = File(record.mainTargetPath)
        val mainStaged = File(record.mainStagedPath)
        val mainBackup = File(record.mainBackupPath)
        val saveTarget = File(record.saveTargetPath)
        val saveStaged = File(record.saveStagedPath)
        val saveBackup = File(record.saveBackupPath)
        val mainDir = mainTarget.parentFile ?: resolvedJournal.parentFile ?: dir
        val saveDir = saveTarget.parentFile ?: dir
        val abortSentinelPresent = directAbort.exists() ||
            File(mainDir, ABORT_SENTINEL_FILE_NAME).exists() ||
            File(saveDir, ABORT_SENTINEL_FILE_NAME).exists()

        failedRecoveryByDir[canonicalPath(mainDir)]?.let { latched ->
            val pending = latchRecoveryFailure(listOf(dir, mainDir, saveDir), latched)
            throw VaultRecoveryPendingException(pending.reason, pending.message ?: DEFAULT_RECOVERY_PENDING_MESSAGE, pending)
        }
        failedRecoveryByDir[canonicalPath(saveDir)]?.let { latched ->
            val pending = latchRecoveryFailure(listOf(dir, mainDir, saveDir), latched)
            throw VaultRecoveryPendingException(pending.reason, pending.message ?: DEFAULT_RECOVERY_PENDING_MESSAGE, pending)
        }

        try {
            when {
                record.state == STATE_COMMITTED && !abortSentinelPresent -> {
                    // Conclusão direta permitida EXCLUSIVAMENTE quando STATE_COMMITTED foi persistido
                    // de forma durável e ambos os destinos correspondem aos hashes/tamanhos pós-transação.
                    verifyTargetPostStateLocked(mainTarget, record.mainStagedSize, record.mainStagedSha256)
                    verifyTargetPostStateLocked(saveTarget, record.saveStagedSize, record.saveStagedSha256)
                }
                record.state == STATE_ROLLED_BACK -> {
                    // Estado terminal STATE_ROLLED_BACK: verifica pré-estado de ambos os destinos
                    // (ou restaura se algum destino divergir e o backup correspondente estiver íntegro)
                    // e conclui a limpeza idempotente mesmo se .bak já tiver sido removido.
                    restoreAndVerifyVaultToPreStateIfNeededLocked(
                        target = mainTarget,
                        backup = mainBackup,
                        existed = record.mainExisted,
                        expectedPreSize = record.mainPreSize,
                        expectedBackupSha256 = record.mainBackupSha256,
                    )
                    restoreAndVerifyVaultToPreStateIfNeededLocked(
                        target = saveTarget,
                        backup = saveBackup,
                        existed = record.saveExisted,
                        expectedPreSize = record.savePreSize,
                        expectedBackupSha256 = record.saveBackupSha256,
                    )
                    verifyTargetPreStateLocked(mainTarget, record.mainExisted, record.mainPreSize, record.mainBackupSha256)
                    verifyTargetPreStateLocked(saveTarget, record.saveExisted, record.savePreSize, record.saveBackupSha256)
                }
                else -> {
                    // STATE_PREPARED, STATE_PROMOTING, STATE_ABORTING ou presença de vault_tx.abort
                    // recuperam ESTRITAMENTE via ROLLBACK ao pré-estado (jamais avançando transação incompleta).
                    rollbackPreparedTransactionAndVerifyLocked(
                        record = record,
                        mainDir = mainDir,
                        saveDir = saveDir,
                    )
                }
            }

            cleanupCompletedTransactionArtifactsLocked(
                mainDir = mainDir,
                saveDir = saveDir,
                mainStaged = mainStaged,
                saveStaged = saveStaged,
                mainBackup = mainBackup,
                saveBackup = saveBackup,
                ptrFile = ptrFile,
                journalFile = resolvedJournal,
                fireCleanupTestHooks = true,
            )
            failedRecoveryByDir.remove(canonicalPath(dir))
            resolvedJournal.parentFile?.let { failedRecoveryByDir.remove(canonicalPath(it)) }
            failedRecoveryByDir.remove(canonicalPath(mainDir))
            failedRecoveryByDir.remove(canonicalPath(saveDir))

            mainStatusRefreshers[canonicalPath(mainTarget)]?.invoke()
            saveStatusRefreshers[canonicalPath(saveTarget)]?.invoke()
        } catch (crash: SimulatedCrashError) {
            throw crash
        } catch (t: Throwable) {
            val latched = latchRecoveryFailure(
                dirs = listOf(dir, resolvedJournal.parentFile, mainDir, saveDir),
                error = t,
                defaultReason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
            )
            mainStatusRefreshers[canonicalPath(mainTarget)]?.invoke()
            saveStatusRefreshers[canonicalPath(saveTarget)]?.invoke()
            throw latched
        }
    }

    private fun restoreAndVerifyVaultToPreStateIfNeededLocked(
        target: File,
        backup: File,
        existed: Boolean,
        expectedPreSize: Long,
        expectedBackupSha256: ByteArray,
    ) {
        if (!existed) {
            if (!target.exists()) return
            try {
                if (target.isFile) {
                    scrubAndDelete(target)
                }
                if (target.exists()) {
                    throw VaultRecoveryPendingException(
                        reason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
                        message = RESTORE_VERIFICATION_MESSAGE,
                    )
                }
                syncDirectoryStrict(target.parentFile ?: target.absoluteFile.parentFile)
            } catch (crash: SimulatedCrashError) {
                throw crash
            } catch (e: VaultRecoveryPendingException) {
                throw e
            } catch (io: Throwable) {
                throw VaultRecoveryPendingException(
                    reason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
                    message = RESTORE_VERIFICATION_MESSAGE,
                    cause = io,
                )
            }
            return
        }

        if (matchesExpectedPreState(
                target = target,
                existed = true,
                expectedSize = expectedPreSize,
                expectedSha256 = expectedBackupSha256,
            )
        ) {
            var existingTargetBytes: ByteArray? = null
            val verifiedInPlace = try {
                val diskBytes = target.readBytes().also { existingTargetBytes = it }
                diskBytes.size.toLong() == expectedPreSize &&
                    MessageDigest.isEqual(sha256(diskBytes), expectedBackupSha256)
            } catch (_: Throwable) {
                false
            } finally {
                existingTargetBytes?.fill(0)
            }
            if (verifiedInPlace) {
                return
            }
        }

        if (!backup.isFile ||
            expectedPreSize < 0L ||
            backup.length() != expectedPreSize ||
            !fileSha256Matches(backup, expectedBackupSha256)
        ) {
            throw VaultRecoveryPendingException(
                reason = VaultRecoveryErrorReason.BACKUP_MISSING_OR_CORRUPTED,
                message = BACKUP_CORRUPTED_MESSAGE,
            )
        }
        var backupBytes: ByteArray? = null
        var targetBytes: ByteArray? = null
        try {
            val refBytes = backup.readBytes().also { backupBytes = it }
            if (refBytes.size.toLong() != expectedPreSize ||
                !MessageDigest.isEqual(sha256(refBytes), expectedBackupSha256)
            ) {
                throw VaultRecoveryPendingException(
                    reason = VaultRecoveryErrorReason.BACKUP_MISSING_OR_CORRUPTED,
                    message = BACKUP_CORRUPTED_MESSAGE,
                )
            }
            writeSyncedFile(target, refBytes)
            if (!target.isFile || target.length() != expectedPreSize) {
                throw VaultRecoveryPendingException(
                    reason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
                    message = RESTORE_VERIFICATION_MESSAGE,
                )
            }
            val verifiedBytes = target.readBytes().also { targetBytes = it }
            if (!MessageDigest.isEqual(verifiedBytes, refBytes) ||
                verifiedBytes.size.toLong() != expectedPreSize ||
                !MessageDigest.isEqual(sha256(verifiedBytes), expectedBackupSha256)
            ) {
                throw VaultRecoveryPendingException(
                    reason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
                    message = RESTORE_VERIFICATION_MESSAGE,
                )
            }
        } catch (crash: SimulatedCrashError) {
            throw crash
        } catch (e: VaultRecoveryPendingException) {
            throw e
        } catch (io: Throwable) {
            throw VaultRecoveryPendingException(
                reason = VaultRecoveryErrorReason.RESTORE_IO_FAILED,
                message = RESTORE_VERIFICATION_MESSAGE,
                cause = io,
            )
        } finally {
            backupBytes?.fill(0)
            targetBytes?.fill(0)
        }
    }

    private fun cleanOrphanArtifactsInDir(dir: File) {
        scrubAndDelete(File(dir, MAIN_STAGED_FILE_NAME))
        scrubAndDelete(File(dir, MAIN_BACKUP_FILE_NAME))
        scrubAndDelete(File(dir, SAVE_STAGED_FILE_NAME))
        scrubAndDelete(File(dir, SAVE_BACKUP_FILE_NAME))
        syncDirectoryStrict(dir)
    }

    private fun fileSha256Matches(file: File, expectedSha256: ByteArray): Boolean {
        if (!file.isFile || expectedSha256.size != SHA256_BYTES) return false
        val buf = ByteArray(8192)
        return try {
            runCatching {
                val md = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) md.update(buf, 0, n)
                    }
                }
                MessageDigest.isEqual(md.digest(), expectedSha256)
            }.getOrDefault(false)
        } finally {
            buf.fill(0)
        }
    }

    private fun isValidJournalState(state: Byte): Boolean =
        state == STATE_PREPARED ||
            state == STATE_PROMOTING ||
            state == STATE_ABORTING ||
            state == STATE_COMMITTED ||
            state == STATE_ROLLED_BACK

    private fun readJournalOrNull(file: File): JournalRecord? = runCatching {
        if (!file.isFile || file.length() !in 64L..65_536L) return null
        val allBytes = file.readBytes()
        if (allBytes.size < 32) return null
        val bodyLen = allBytes.size - 4
        val storedCrc = ByteBuffer.wrap(allBytes, bodyLen, 4).int
        val actualCrc = CRC32().apply { update(allBytes, 0, bodyLen) }.value.toInt()
        if (storedCrc != actualCrc) return null

        DataInputStream(ByteArrayInputStream(allBytes, 0, bodyLen)).use { input ->
            val magic = input.readInt()
            val version = input.readInt()
            if (magic != JOURNAL_MAGIC || version != JOURNAL_VERSION) return null
            val state = input.readByte()
            if (!isValidJournalState(state)) return null
            val mainExisted = input.readBoolean()
            val mainPreSize = input.readLong()
            val mainStagedSize = input.readLong()
            val mainTargetPath = input.readUTF()
            val mainStagedPath = input.readUTF()
            val mainBackupPath = input.readUTF()
            val mainStagedSha = ByteArray(SHA256_BYTES).also(input::readFully)
            val mainBackupSha = ByteArray(SHA256_BYTES).also(input::readFully)
            val saveExisted = input.readBoolean()
            val savePreSize = input.readLong()
            val saveStagedSize = input.readLong()
            val saveTargetPath = input.readUTF()
            val saveStagedPath = input.readUTF()
            val saveBackupPath = input.readUTF()
            val saveStagedSha = ByteArray(SHA256_BYTES).also(input::readFully)
            val saveBackupSha = ByteArray(SHA256_BYTES).also(input::readFully)
            if (input.available() != 0) return null
            if (mainStagedSize <= 0L || saveStagedSize <= 0L) return null
            if ((mainExisted && mainPreSize < 0L) || (!mainExisted && mainPreSize != -1L)) return null
            if ((saveExisted && savePreSize < 0L) || (!saveExisted && savePreSize != -1L)) return null
            if (mainTargetPath.isBlank() || mainStagedPath.isBlank() || mainBackupPath.isBlank()) return null
            if (saveTargetPath.isBlank() || saveStagedPath.isBlank() || saveBackupPath.isBlank()) return null
            JournalRecord(
                state = state,
                mainExisted = mainExisted,
                mainPreSize = mainPreSize,
                mainStagedSize = mainStagedSize,
                mainTargetPath = mainTargetPath,
                mainStagedPath = mainStagedPath,
                mainBackupPath = mainBackupPath,
                mainStagedSha256 = mainStagedSha,
                mainBackupSha256 = mainBackupSha,
                saveExisted = saveExisted,
                savePreSize = savePreSize,
                saveStagedSize = saveStagedSize,
                saveTargetPath = saveTargetPath,
                saveStagedPath = saveStagedPath,
                saveBackupPath = saveBackupPath,
                saveStagedSha256 = saveStagedSha,
                saveBackupSha256 = saveBackupSha,
            )
        }
    }.getOrNull()
}

/**
 * Cofre local criptografado para chaves fornecidas pelo usuário usando AES-256-GCM com chave
 * mestra no `AndroidKeyStore`. Armazena somente o blob cifrado em `noBackupFilesDir`.
 * Nunca imprime ou registra o conteúdo das chaves.
 */
class AndroidUserKeyVault internal constructor(
    private val context: Context?,
    private val noBackupDirProvider: () -> File,
    private val blobCipher: UserKeyBlobCipher,
) : UserKeyVault {
    constructor(context: Context) : this(
        context = context,
        noBackupDirProvider = { context.noBackupFilesDir },
        blobCipher = AndroidKeystoreUserKeyCipher(),
    )

    private val vaultFile: File
        get() = File(noBackupDirProvider(), VAULT_FILE_NAME)

    private val sharedHandle: VaultSharedHandle

    init {
        tryRecoverJournalQuietly()
        val canonicalKey = CrossVaultCoordinator.canonicalPath(vaultFile)
        val handle = CrossVaultCoordinator.withMainVaultLock {
            val currentStatus = computeStatusUnlocked()
            val existing = sharedHandles[canonicalKey]
            if (existing != null) {
                existing.statusFlow.value = currentStatus
                existing
            } else {
                VaultSharedHandle(initialStatus = currentStatus).also { created ->
                    sharedHandles.putIfAbsent(canonicalKey, created)
                }.let { sharedHandles[canonicalKey]!! }
            }
        }
        sharedHandle = handle
        CrossVaultCoordinator.registerMainStatusRefresher(canonicalKey) {
            handle.statusFlow.value = computeStatusUnlocked()
        }
    }

    internal fun vaultDir(): File = noBackupDirProvider()

    private val _statusFlow: MutableStateFlow<UserKeyVaultStatus>
        get() = sharedHandle.statusFlow

    val statusFlow: StateFlow<UserKeyVaultStatus>
        get() = _statusFlow.asStateFlow()

    private fun tryRecoverJournalQuietly() {
        runCatching { CrossVaultCoordinator.recoverPendingJournalIfNeeded(noBackupDirProvider()) }
    }

    private fun ensureJournalRecovered() {
        CrossVaultCoordinator.ensureVaultInstanceAllowed(this)
        val dir = noBackupDirProvider()
        CrossVaultCoordinator.recoverPendingJournalIfNeeded(dir)
        CrossVaultCoordinator.ensureMutationAllowedInDir(dir)
    }

    override fun status(): UserKeyVaultStatus {
        tryRecoverJournalQuietly()
        return CrossVaultCoordinator.withMainVaultLock {
            computeStatusUnlocked().also { _statusFlow.value = it }
        }
    }

    override fun load(): UserKeySet? {
        tryRecoverJournalQuietly()
        return CrossVaultCoordinator.withMainVaultLock {
            loadUnlocked()
        }
    }

    private fun loadUnlocked(): UserKeySet? {
        if (CrossVaultCoordinator.isRecoveryBlocked(noBackupDirProvider())) return null
        val file = vaultFile
        if (!file.isFile || file.length() < MIN_BLOB_SIZE.toLong()) return null
        var decrypted: ByteArray? = null
        return try {
            val blob = file.readBytes()
            val iv = blob.copyOfRange(0, GCM_IV_BYTES)
            val ciphertext = blob.copyOfRange(GCM_IV_BYTES, blob.size)
            decrypted = blobCipher.decrypt(iv, ciphertext)
            val bb = ByteBuffer.wrap(decrypted)
            val keysLen = bb.int
            val curvesLen = bb.int
            if (keysLen < 0 || curvesLen < 0 || keysLen.toLong() + curvesLen.toLong() + 8L > decrypted.size.toLong()) {
                return null
            }
            val keysBytes = ByteArray(keysLen).also { bb.get(it) }
            val curvesBytes = ByteArray(curvesLen).also { bb.get(it) }
            val keysText = String(keysBytes, Charsets.UTF_8)
            val curvesText = if (curvesBytes.isNotEmpty()) String(curvesBytes, Charsets.UTF_8) else null
            keysBytes.fill(0)
            curvesBytes.fill(0)
            ScetoolKeyParser.parse(keysText, curvesText, allowUnprefixedHexCtype = false)
        } catch (_: Exception) {
            null
        } finally {
            decrypted?.fill(0)
        }
    }

    override fun saveRawPayload(rawText: String, curvesText: String?): UserKeyVaultStatus =
        saveRawPayload(
            rawText = rawText,
            curvesText = curvesText,
            allowUnprefixedHexCtype = ScetoolKeyParser.hasExplicitDataKeysMarkers(rawText),
        )

    fun saveRawPayload(
        rawText: String,
        curvesText: String? = null,
        allowUnprefixedHexCtype: Boolean,
    ): UserKeyVaultStatus {
        ensureJournalRecovered()
        return CrossVaultCoordinator.withMainVaultLock {
            CrossVaultCoordinator.ensureMutationAllowedInDir(noBackupDirProvider())
            val existing = loadUnlocked()
            var parsed: UserKeySet? = null
            try {
                if (vaultFile.isFile && existing == null) {
                    throw KeyVaultCorruptedException(corruptedVaultMsg())
                }
                val effectiveAllowHexCtype = allowUnprefixedHexCtype ||
                    ScetoolKeyParser.hasExplicitDataKeysMarkers(rawText)
                val incoming = ScetoolKeyParser.parse(
                    keysText = rawText,
                    curvesText = curvesText,
                    allowUnprefixedHexCtype = effectiveAllowHexCtype,
                ).also { parsed = it }
                saveMergedLocked(existing, incoming, curvesText)
            } finally {
                existing?.clear()
                parsed?.clear()
            }
        }
    }

    override fun saveKeySet(incoming: UserKeySet): UserKeyVaultStatus {
        ensureJournalRecovered()
        return CrossVaultCoordinator.withMainVaultLock {
            CrossVaultCoordinator.ensureMutationAllowedInDir(noBackupDirProvider())
            val existing = loadUnlocked()
            try {
                if (vaultFile.isFile && existing == null) {
                    throw KeyVaultCorruptedException(corruptedVaultMsg())
                }
                saveMergedLocked(existing, incoming, newCurvesText = null)
            } finally {
                existing?.clear()
            }
        }
    }

    internal class StagedMainVaultCommit(
        val dir: File,
        val targetFile: File,
        val stagedFile: File,
        val backupFile: File,
        val existed: Boolean,
        val preSize: Long,
        val stagedSize: Long,
        val stagedSha256: ByteArray,
        val backupSha256: ByteArray,
        val previousStatus: UserKeyVaultStatus,
        val nextStatus: UserKeyVaultStatus,
    )

    internal fun stageIncomingKeySetLocked(incoming: UserKeySet): StagedMainVaultCommit {
        CrossVaultCoordinator.ensureVaultInstanceAllowed(this)
        val dir = noBackupDirProvider().apply { mkdirs() }
        CrossVaultCoordinator.ensureMutationAllowedInDir(dir)
        val target = vaultFile
        val existing = loadUnlocked()
        if (target.isFile && existing == null) {
            throw KeyVaultCorruptedException(corruptedVaultMsg())
        }
        var merged: UserKeySet? = null
        var keysBytes: ByteArray? = null
        var curvesBytes: ByteArray? = null
        var plain: ByteArray? = null
        var ivBuf: ByteArray? = null
        var encBuf: ByteArray? = null
        val stagedFile = File(dir, CrossVaultCoordinator.MAIN_STAGED_FILE_NAME)
        val backupFile = File(dir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
        try {
            val prevStatus = existing?.status() ?: UserKeyVaultStatus()
            val combined = mergeWithExisting(existing, incoming, newCurvesText = null).also { merged = it }
            val (serializedKeys, serializedCurves) = serializeAndValidateMerged(
                merged = combined,
                keysTooLargeMsg = keysTooLargeMsg(),
                curvesTooLargeMsg = curvesTooLargeMsg(),
            )
            val kBytes = serializedKeys.toByteArray(Charsets.UTF_8).also { keysBytes = it }
            val cBytes = serializedCurves.toByteArray(Charsets.UTF_8).also { curvesBytes = it }
            val plainBuf = ByteArray(8 + kBytes.size + cBytes.size).also { plain = it }
            val bb = ByteBuffer.wrap(plainBuf)
            bb.putInt(kBytes.size)
            bb.putInt(cBytes.size)
            bb.put(kBytes)
            bb.put(cBytes)

            val (iv, encrypted) = blobCipher.encrypt(plainBuf)
            ivBuf = iv
            encBuf = encrypted

            val stagedSize = (iv.size + encrypted.size).toLong()
            CrossVaultCoordinator.writeSyncedFile(stagedFile, iv, encrypted)
            check(stagedFile.isFile && stagedFile.length() == stagedSize) {
                "Falha ao preparar arquivo temporário do cofre principal."
            }
            val stagedSha = CrossVaultCoordinator.sha256TwoParts(iv, encrypted)

            val existed = target.isFile
            val preSize: Long
            val backupSha = if (existed) {
                val currentBytes = target.readBytes()
                try {
                    preSize = currentBytes.size.toLong()
                    CrossVaultCoordinator.writeSyncedFile(backupFile, currentBytes)
                    check(backupFile.isFile && backupFile.length() == preSize) {
                        "Falha ao preparar backup do cofre principal."
                    }
                    CrossVaultCoordinator.sha256(currentBytes)
                } finally {
                    currentBytes.fill(0)
                }
            } else {
                preSize = -1L
                CrossVaultCoordinator.scrubAndDelete(backupFile)
                ByteArray(32)
            }

            return StagedMainVaultCommit(
                dir = dir,
                targetFile = target,
                stagedFile = stagedFile,
                backupFile = backupFile,
                existed = existed,
                preSize = preSize,
                stagedSize = stagedSize,
                stagedSha256 = stagedSha,
                backupSha256 = backupSha,
                previousStatus = prevStatus,
                nextStatus = combined.status(),
            )
        } catch (t: Throwable) {
            runCatching { CrossVaultCoordinator.scrubAndDelete(stagedFile) }
            runCatching { CrossVaultCoordinator.scrubAndDelete(backupFile) }
            throw t
        } finally {
            existing?.clear()
            merged?.clear()
            keysBytes?.fill(0)
            curvesBytes?.fill(0)
            plain?.fill(0)
            ivBuf?.fill(0)
            encBuf?.fill(0)
        }
    }

    internal fun applyCommittedStatusLocked(status: UserKeyVaultStatus) {
        _statusFlow.value = status
    }

    internal class EncryptedRollbackSnapshot(
        val existed: Boolean,
        val encryptedBlob: ByteArray?,
        val previousStatus: UserKeyVaultStatus,
    ) : AutoCloseable {
        fun clear() {
            encryptedBlob?.fill(0)
        }

        override fun close() = clear()
    }

    internal fun prevalidateIncomingKeySet(incoming: UserKeySet) {
        ensureJournalRecovered()
        CrossVaultCoordinator.withMainVaultLock {
            CrossVaultCoordinator.ensureMutationAllowedInDir(noBackupDirProvider())
            val existing = loadUnlocked()
            var merged: UserKeySet? = null
            try {
                if (vaultFile.isFile && existing == null) {
                    throw KeyVaultCorruptedException(corruptedVaultMsg())
                }
                val combined = mergeWithExisting(existing, incoming, newCurvesText = null).also { merged = it }
                serializeAndValidateMerged(
                    merged = combined,
                    keysTooLargeMsg = keysTooLargeMsg(),
                    curvesTooLargeMsg = curvesTooLargeMsg(),
                )
            } finally {
                existing?.clear()
                merged?.clear()
            }
        }
    }

    internal fun captureEncryptedRollbackSnapshot(): EncryptedRollbackSnapshot {
        ensureJournalRecovered()
        return CrossVaultCoordinator.withMainVaultLock {
            CrossVaultCoordinator.ensureMutationAllowedInDir(noBackupDirProvider())
            val file = vaultFile
            if (!file.isFile) {
                return@withMainVaultLock EncryptedRollbackSnapshot(
                    existed = false,
                    encryptedBlob = null,
                    previousStatus = UserKeyVaultStatus(),
                )
            }
            val existing = loadUnlocked()
                ?: throw KeyVaultCorruptedException(corruptedVaultMsg())
            val prevStatus = try {
                existing.status()
            } finally {
                existing.clear()
            }
            EncryptedRollbackSnapshot(
                existed = true,
                encryptedBlob = file.readBytes(),
                previousStatus = prevStatus,
            )
        }
    }

    internal fun restoreEncryptedRollbackSnapshot(snapshot: EncryptedRollbackSnapshot) =
        CrossVaultCoordinator.withMainVaultLock {
            CrossVaultCoordinator.ensureVaultInstanceAllowed(this)
            val parent = noBackupDirProvider().apply { mkdirs() }
            CrossVaultCoordinator.ensureMutationAllowedInDir(parent)
            CrossVaultCoordinator.onBeforeRollbackRestoreForTest?.invoke()
            val file = vaultFile
            val blob = snapshot.encryptedBlob
            if (!snapshot.existed || blob == null) {
                CrossVaultCoordinator.scrubAndDelete(file)
                check(!file.exists()) { "Falha ao restaurar estado ausente do cofre principal." }
                _statusFlow.value = UserKeyVaultStatus()
                return@withMainVaultLock
            }
            val tmp = File.createTempFile("user_keys_rollback_", ".tmp", parent)
            var verifiedBytes: ByteArray? = null
            try {
                tmp.outputStream().use { fos ->
                    fos.write(blob)
                    fos.fd.sync()
                }
                moveAtomically(tmp, file)
                check(file.isFile) { "Arquivo do cofre principal ausente após restauração." }
                val diskBytes = file.readBytes().also { verifiedBytes = it }
                check(MessageDigest.isEqual(diskBytes, blob)) {
                    "Falha na verificação byte a byte ao restaurar cofre principal."
                }
                _statusFlow.value = snapshot.previousStatus
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            } finally {
                verifiedBytes?.fill(0)
            }
        }

    private fun saveMergedLocked(
        existing: UserKeySet?,
        incoming: UserKeySet,
        newCurvesText: String?,
    ): UserKeyVaultStatus {
        var merged: UserKeySet? = null
        var keysBytes: ByteArray? = null
        var curvesBytes: ByteArray? = null
        var plain: ByteArray? = null
        var encrypted: ByteArray? = null
        try {
            val combined = mergeWithExisting(existing, incoming, newCurvesText).also { merged = it }
            val (serializedKeys, serializedCurves) = serializeAndValidateMerged(
                merged = combined,
                keysTooLargeMsg = keysTooLargeMsg(),
                curvesTooLargeMsg = curvesTooLargeMsg(),
            )
            val kBytes = serializedKeys.toByteArray(Charsets.UTF_8).also { keysBytes = it }
            val cBytes = serializedCurves.toByteArray(Charsets.UTF_8).also { curvesBytes = it }
            val plainBuf = ByteArray(8 + kBytes.size + cBytes.size).also { plain = it }
            val bb = ByteBuffer.wrap(plainBuf)
            bb.putInt(kBytes.size)
            bb.putInt(cBytes.size)
            bb.put(kBytes)
            bb.put(cBytes)

            val (iv, encBuf) = blobCipher.encrypt(plainBuf)
            encrypted = encBuf

            val parent = noBackupDirProvider().apply { mkdirs() }
            val tmp = File.createTempFile("user_keys_vault_", ".tmp", parent)
            try {
                tmp.outputStream().use { fos ->
                    fos.write(iv)
                    fos.write(encBuf)
                    fos.fd.sync()
                }
                moveAtomically(tmp, vaultFile)
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
            val nextStatus = combined.status()
            _statusFlow.value = nextStatus
            return nextStatus
        } finally {
            keysBytes?.fill(0)
            curvesBytes?.fill(0)
            plain?.fill(0)
            encrypted?.fill(0)
            merged?.clear()
        }
    }

    private fun moveAtomically(from: File, to: File) =
        CrossVaultCoordinator.moveAtomically(from, to)

    override fun clear() {
        ensureJournalRecovered()
        CrossVaultCoordinator.withMainVaultLock {
            CrossVaultCoordinator.ensureMutationAllowedInDir(noBackupDirProvider())
            CrossVaultCoordinator.scrubAndDelete(vaultFile)
            blobCipher.deleteKey()
            _statusFlow.value = UserKeyVaultStatus()
        }
    }

    private fun mergeWithExisting(
        existing: UserKeySet?,
        incoming: UserKeySet,
        newCurvesText: String?,
    ): UserKeySet = mergeKeySets(existing, incoming, newCurvesText)

    private fun computeStatusUnlocked(): UserKeyVaultStatus {
        val dir = noBackupDirProvider()
        if (CrossVaultCoordinator.isRecoveryBlocked(dir)) return UserKeyVaultStatus(corrupted = true)
        val file = vaultFile
        if (!file.isFile) return UserKeyVaultStatus()
        val loaded = loadUnlocked() ?: return UserKeyVaultStatus(corrupted = true)
        return try {
            loaded.status()
        } finally {
            loaded.clear()
        }
    }

    private fun corruptedVaultMsg(): String =
        context?.getString(R.string.keys_error_vault_corrupted) ?: "Cofre de chaves corrompido ou ilegível."

    private fun keysTooLargeMsg(): String =
        context?.getString(R.string.keys_error_parse_keys_too_large) ?: "Arquivo de chaves excede o limite de 4 MB."

    private fun curvesTooLargeMsg(): String =
        context?.getString(R.string.keys_error_parse_curves_too_large) ?: "Arquivo de curvas excede o limite de 4 MB."

    private class AndroidKeystoreUserKeyCipher : UserKeyBlobCipher {
        override fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            return cipher.iv to cipher.doFinal(plain)
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(ciphertext)
        }

        override fun deleteKey() {
            runCatching {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
            }
        }

        private fun getOrCreateSecretKey(): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            return gen.generateKey()
        }
    }

    companion object {
        const val VAULT_FILE_NAME = "user_keys_vault.bin"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "celldroid_user_keys_v1"
        internal const val TRANSFORMATION = "AES/GCM/NoPadding"
        internal const val GCM_IV_BYTES = 12
        internal const val GCM_TAG_BITS = 128
        private const val MIN_BLOB_SIZE = GCM_IV_BYTES + 16 + 8

        private class VaultSharedHandle(initialStatus: UserKeyVaultStatus) {
            val statusFlow = MutableStateFlow(initialStatus)
        }

        private val sharedHandles = ConcurrentHashMap<String, VaultSharedHandle>()

        fun mergeKeySets(
            existing: UserKeySet?,
            incoming: UserKeySet,
            newCurvesText: String? = null,
        ): UserKeySet = ScetoolKeyParser.mergeKeySets(
            existing = existing,
            incoming = incoming,
            newCurvesText = newCurvesText,
        )

        internal fun serializeAndValidateMerged(
            merged: UserKeySet,
            keysTooLargeMsg: String = "Arquivo de chaves excede o limite de 4 MB.",
            curvesTooLargeMsg: String = "Arquivo de curvas excede o limite de 4 MB.",
        ): Pair<String, String> {
            val (serializedKeys, serializedCurves) = ScetoolKeyParser.serialize(merged)
            if (serializedKeys.length > ScetoolKeyParser.MAX_INPUT_CHARS) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.KEYS_TOO_LARGE,
                    message = keysTooLargeMsg,
                )
            }
            if (serializedCurves.length > ScetoolKeyParser.MAX_INPUT_CHARS) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.CURVES_TOO_LARGE,
                    message = curvesTooLargeMsg,
                )
            }
            ScetoolKeyParser.parse(
                keysText = serializedKeys,
                curvesText = serializedCurves.ifBlank { null },
                allowUnprefixedHexCtype = false,
            ).clear()
            return serializedKeys to serializedCurves
        }
    }
}
