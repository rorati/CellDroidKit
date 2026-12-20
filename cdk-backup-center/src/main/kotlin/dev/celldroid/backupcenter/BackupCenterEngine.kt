package dev.celldroid.backupcenter

import dev.celldroid.api.ModuleDocuments
import dev.celldroid.save.SaveBackupMetadata
import dev.celldroid.save.SaveCancellationToken
import dev.celldroid.save.SaveDirectoryDetector
import dev.celldroid.save.SaveErrorCode
import dev.celldroid.save.SaveFormatKind
import dev.celldroid.save.SaveKitException
import dev.celldroid.save.SavePfdEngine
import dev.celldroid.save.SavePlatform
import dev.celldroid.save.SaveProgressListener
import dev.celldroid.save.SaveZipBackupEngine
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Motor transacional da Central de Backups:
 * - Perfis tipados (pastas, saves, temas e configurações exportáveis higienizadas)
 * - Estimativa de espaço com validação prévia
 * - Backups completos e incrementais encadeados com deduplicação SHA-256
 * - Proteção estrita das bases incrementais na exclusão manual e na retenção configurável
 * - Verificação criptográfica completa (manifesto, CRC32, SHA-256 e cadeia base)
 * - Prévia de diferenças assinada por digest, restauração seletiva ou completa, ponto de rollback verificável
 *   e recuperação automática em caso de falha ou cancelamento durante a aplicação
 * - Interoperabilidade com pacotes `.zip` do Save Tools sem duplicar seu editor
 */
class BackupCenterEngine(
    private val workDir: File,
    documents: ModuleDocuments? = null,
    private val spaceProvider: AvailableSpaceProvider = DefaultAvailableSpaceProvider,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val limits: BackupZipLimits = BackupZipLimits(),
) {
    private val stateLock = Any()
    private val stateFile = File(workDir, STATE_FILE_NAME)
    private val stagingDir = File(workDir, "staging")
    private val rollbacksDir = File(workDir, "rollbacks")
    private val exportsDir = File(workDir, "exports")
    private val defaultBackupsDir = File(workDir, "archives")
    private val storage = BackupStorageGateway(documents, stagingDir)

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    init {
        Files.createDirectories(workDir.toPath())
        Files.createDirectories(stagingDir.toPath())
        Files.createDirectories(rollbacksDir.toPath())
        Files.createDirectories(exportsDir.toPath())
        Files.createDirectories(defaultBackupsDir.toPath())
    }

    fun defaultArchivesDirectory(): File = defaultBackupsDir
    fun defaultExportsDirectory(): File = exportsDir

    // ------------------------------------------------------------------ Estado persistente e perfis

    fun loadState(): BackupCenterPersistentState = synchronized(stateLock) {
        readStateLocked()
    }

    fun listProfiles(): List<BackupProfile> = loadState().profiles

    fun activeProfile(): BackupProfile? {
        val current = loadState()
        return current.profiles.firstOrNull { it.id == current.activeProfileId }
            ?: current.profiles.firstOrNull()
    }

    fun selectActiveProfile(profileId: String): BackupProfile = synchronized(stateLock) {
        val current = readStateLocked()
        val found = current.profiles.firstOrNull { it.id == profileId }
            ?: throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Unknown profile")
        writeStateLocked(current.copy(activeProfileId = found.id))
        found
    }

    fun saveProfile(draft: BackupProfile): BackupProfile = synchronized(stateLock) {
        val name = draft.name.trim()
        if (name.isEmpty() || name.length > 96) {
            throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Invalid profile name")
        }
        if (draft.retentionMaxCount !in 0..1_000 || draft.retentionMaxDays !in 0..3_650) {
            throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Invalid retention limits")
        }
        val source = draft.sourceUriOrPath.trim()
        val destination = draft.destinationUriOrPath.trim().ifEmpty { defaultBackupsDir.absolutePath }
        if (source.isNotEmpty() && !BackupPathSafety.isContentUri(source)) {
            BackupPathSafety.toLocalFileUnchecked(source)
        }
        if (!BackupPathSafety.isContentUri(destination)) {
            BackupPathSafety.toLocalFileUnchecked(destination)
        }
        if (source.isNotEmpty()) {
            BackupPathSafety.ensureNonOverlapping(source, destination)
        }

        val cleanedPatterns = draft.excludePatterns
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= 128 }
            .distinct()
            .take(64)

        val now = clock()
        val current = readStateLocked()
        val existing = current.profiles.firstOrNull { it.id == draft.id && draft.id.isNotBlank() }
        val resolvedId = existing?.id ?: draft.id.trim().takeIf { isValidSlugId(it) } ?: "prof-${shortUuid()}"
        val saved = BackupProfile(
            id = resolvedId,
            name = name,
            kind = draft.kind,
            sourceUriOrPath = source,
            destinationUriOrPath = destination,
            mode = draft.mode,
            retentionMaxCount = draft.retentionMaxCount,
            retentionMaxDays = draft.retentionMaxDays,
            excludePatterns = cleanedPatterns,
            createdAtEpochMs = existing?.createdAtEpochMs?.takeIf { it > 0L } ?: now,
            updatedAtEpochMs = now,
        )
        val updatedList = if (existing != null) {
            current.profiles.map { if (it.id == resolvedId) saved else it }
        } else {
            current.profiles + saved
        }
        writeStateLocked(current.copy(activeProfileId = saved.id, profiles = updatedList))
        saved
    }

    fun deleteProfile(profileId: String, deleteUnprotectedArchives: Boolean = false) = synchronized(stateLock) {
        val current = readStateLocked()
        val remainingProfiles = current.profiles.filterNot { it.id == profileId }
        val remainingSnapshots = if (!deleteUnprotectedArchives) {
            current.snapshots
        } else {
            val otherProfileSnapshots = current.snapshots.filterNot { it.profileId == profileId }
            val targetSnapshots = current.snapshots.filter { it.profileId == profileId }
            for (snap in targetSnapshots) {
                if (!isSnapshotProtectedBase(snap.snapshotId, otherProfileSnapshots)) {
                    runCatching { storage.deleteArchive(snap.archivePathOrUri) }
                }
            }
            otherProfileSnapshots
        }
        val nextActive = current.activeProfileId
            ?.takeIf { id -> remainingProfiles.any { it.id == id } }
            ?: remainingProfiles.firstOrNull()?.id
        writeStateLocked(
            current.copy(
                activeProfileId = nextActive,
                profiles = remainingProfiles,
                snapshots = remainingSnapshots,
            ),
        )
    }

    // ------------------------------------------------------------------ Estimativa de espaço e varredura

    fun estimateSpace(
        profileId: String,
        modeOverride: BackupMode? = null,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): SpaceEstimateReport {
        val profile = requireProfile(profileId)
        return scanAndEstimateInternal(profile, modeOverride ?: profile.mode, null, cancel).estimate
    }

    fun estimateSpaceForProfile(
        profile: BackupProfile,
        modeOverride: BackupMode? = null,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): SpaceEstimateReport =
        scanAndEstimateInternal(profile, modeOverride ?: profile.mode, null, cancel).estimate

    // ------------------------------------------------------------------ Criação de backup (completo e incremental)

    fun createBackup(
        profileId: String,
        modeOverride: BackupMode? = null,
        applyRetentionAfter: Boolean = true,
        progress: BackupProgressListener? = null,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): BackupHistoryRecord {
        val profile = requireProfile(profileId)
        val requestedMode = modeOverride ?: profile.mode
        progress?.onProgress(0.05f, profile.name)
        val prepared = scanAndEstimateInternal(profile, requestedMode, progress, cancel)
        if (!prepared.estimate.hasEnoughSpace) {
            throw BackupCenterException(
                BackupErrorCode.INSUFFICIENT_SPACE,
                "Required=${prepared.estimate.requiredBytesWithMargin}, available=${prepared.estimate.availableDestinationBytes}",
            )
        }

        val now = clock()
        val snapshotId = generateSnapshotId(now)
        val modeTag = if (prepared.estimate.effectiveMode == BackupMode.FULL) "full" else "inc"
        val slug = slugify(profile.name).ifEmpty { "backup" }
        val archiveFileName = "$slug-$modeTag-$snapshotId.cdkbak"

        val parentManifest = prepared.parentManifest
        val baseSnapshotId = if (prepared.estimate.effectiveMode == BackupMode.INCREMENTAL && parentManifest != null) {
            parentManifest.baseSnapshotId ?: parentManifest.snapshotId
        } else {
            null
        }
        val parentSnapshotId = if (prepared.estimate.effectiveMode == BackupMode.INCREMENTAL) {
            parentManifest?.snapshotId
        } else {
            null
        }

        val stagedArchive = File(stagingDir, ".stage-$snapshotId-${UUID.randomUUID()}.cdkbak")
        var publishedLocation: String? = null
        try {
            val manifestEntries = ArrayList<BackupEntryRecord>(prepared.candidates.size)
            var storedCount = 0
            var storedBytes = 0L
            var logicalBytes = 0L
            val totalToWrite = prepared.estimate.bytesToStore.coerceAtLeast(1L)
            var writtenSoFar = 0L

            Files.newOutputStream(stagedArchive.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { rawOut ->
                ZipOutputStream(rawOut.buffered(), Charsets.UTF_8).use { zip ->
                    for (item in prepared.candidates) {
                        cancel.throwIfCancelled()
                        val shouldStoreHere = prepared.estimate.effectiveMode == BackupMode.FULL ||
                            item.changeKind != BackupChangeKind.UNCHANGED ||
                            item.reusedSnapshotId == null

                        if (!shouldStoreHere) {
                            val reusedId = requireNotNull(item.reusedSnapshotId)
                            logicalBytes += item.effectiveSizeBytes
                            manifestEntries += BackupEntryRecord(
                                relativePath = item.relativePath,
                                sizeBytes = item.effectiveSizeBytes,
                                sha256 = item.sha256,
                                mtimeEpochMs = item.mtimeEpochMs,
                                changeKind = BackupChangeKind.UNCHANGED,
                                storedInSnapshotId = reusedId,
                                sanitizedSecretsCount = item.sanitizedCount,
                                metaSummary = item.metaSummary,
                            )
                            continue
                        }

                        val entryName = PAYLOAD_PREFIX + item.relativePath
                        zip.setLevel(if (item.effectiveSizeBytes <= (16L shl 20)) 6 else 3)
                        val zipEntry = ZipEntry(entryName).apply {
                            if (item.mtimeEpochMs > 0L) {
                                time = item.mtimeEpochMs
                            }
                        }
                        zip.putNextEntry(zipEntry)
                        val (actualBytes, actualSha) = if (item.scrubbedOverride != null) {
                            BackupStorageGateway.copyWithCancel(
                                input = ByteArrayInputStream(item.scrubbedOverride),
                                output = zip,
                                cancel = cancel,
                                maxBytes = limits.maxFileBytes,
                            ) { chunkTotal ->
                                val pct = 0.25f + 0.55f * ((writtenSoFar + chunkTotal).toFloat() / totalToWrite.toFloat()).coerceIn(0f, 1f)
                                progress?.onProgress(pct, item.relativePath)
                            }
                        } else {
                            item.openStream().use { srcStream ->
                                BackupStorageGateway.copyWithCancel(
                                    input = srcStream,
                                    output = zip,
                                    cancel = cancel,
                                    maxBytes = limits.maxFileBytes,
                                ) { chunkTotal ->
                                    val pct = 0.25f + 0.55f * ((writtenSoFar + chunkTotal).toFloat() / totalToWrite.toFloat()).coerceIn(0f, 1f)
                                    progress?.onProgress(pct, item.relativePath)
                                }
                            }
                        }
                        zip.closeEntry()

                        if (actualBytes + logicalBytes > limits.maxTotalBytes) {
                            throw BackupCenterException(BackupErrorCode.ZIP_BOMB, item.relativePath)
                        }
                        writtenSoFar += actualBytes
                        storedCount++
                        storedBytes += actualBytes
                        logicalBytes += actualBytes

                        manifestEntries += BackupEntryRecord(
                            relativePath = item.relativePath,
                            sizeBytes = actualBytes,
                            sha256 = actualSha,
                            mtimeEpochMs = item.mtimeEpochMs,
                            changeKind = if (prepared.estimate.effectiveMode == BackupMode.FULL) {
                                BackupChangeKind.ADDED
                            } else {
                                item.changeKind
                            },
                            storedInSnapshotId = snapshotId,
                            sanitizedSecretsCount = item.sanitizedCount,
                            metaSummary = item.metaSummary,
                        )
                    }

                    val requiredIds = if (prepared.estimate.effectiveMode == BackupMode.FULL || parentManifest == null) {
                        listOf(snapshotId)
                    } else {
                        val inherited = parentManifest.requiredSnapshotIds.ifEmpty { listOf(parentManifest.snapshotId) }
                        (inherited + snapshotId).distinct()
                    }

                    val manifest = BackupSnapshotManifest(
                        schemaVersion = BackupSnapshotManifest.CURRENT_SCHEMA_VERSION,
                        snapshotId = snapshotId,
                        profileId = profile.id,
                        profileName = profile.name,
                        profileKind = profile.kind,
                        mode = prepared.estimate.effectiveMode,
                        createdAtEpochMs = now,
                        baseSnapshotId = baseSnapshotId,
                        parentSnapshotId = parentSnapshotId,
                        requiredSnapshotIds = requiredIds,
                        fileCount = manifestEntries.size,
                        storedFileCount = storedCount,
                        totalLogicalBytes = logicalBytes,
                        storedPayloadBytes = storedBytes,
                        excludedProtectedCount = prepared.estimate.excludedProtectedFiles,
                        excludedPatternCount = prepared.estimate.excludedPatternFiles,
                        sanitizedFieldCount = prepared.estimate.sanitizedSettingsFields,
                        deletedPaths = prepared.deletedPaths,
                        entries = manifestEntries,
                    )

                    val manifestBytes = json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
                    if (manifestBytes.size > limits.maxManifestBytes) {
                        throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Manifest exceeds byte limit")
                    }
                    zip.putNextEntry(ZipEntry(MANIFEST_ENTRY_NAME).apply { time = now })
                    zip.write(manifestBytes)
                    zip.closeEntry()
                }
            }

            progress?.onProgress(0.85f, archiveFileName)
            val verifiedStaged = verifySingleCdkbakArchive(stagedArchive, cancel)
            val archiveSize = stagedArchive.length()
            val archiveSha256 = BackupStorageGateway.sha256File(stagedArchive, cancel)

            progress?.onProgress(0.93f, archiveFileName)
            publishedLocation = storage.publishVerifiedArchive(
                stagedArchive = stagedArchive,
                destinationDirUriOrPath = profile.destinationUriOrPath,
                fileName = archiveFileName,
                cancel = cancel,
            )

            val historyRecord = BackupHistoryRecord(
                snapshotId = snapshotId,
                profileId = profile.id,
                profileName = profile.name,
                profileKind = profile.kind,
                mode = verifiedStaged.mode,
                createdAtEpochMs = now,
                archivePathOrUri = publishedLocation,
                archiveFileName = archiveFileName,
                archiveSizeBytes = archiveSize,
                archiveSha256 = archiveSha256,
                baseSnapshotId = verifiedStaged.baseSnapshotId,
                parentSnapshotId = verifiedStaged.parentSnapshotId,
                requiredSnapshotIds = verifiedStaged.requiredSnapshotIds,
                fileCount = verifiedStaged.fileCount,
                storedFileCount = verifiedStaged.storedFileCount,
                deletedCount = verifiedStaged.deletedPaths.size,
                totalLogicalBytes = verifiedStaged.totalLogicalBytes,
                storedPayloadBytes = verifiedStaged.storedPayloadBytes,
                excludedProtectedCount = verifiedStaged.excludedProtectedCount,
                sanitizedFieldCount = verifiedStaged.sanitizedFieldCount,
                lastVerifiedAtEpochMs = now,
                lastVerificationOk = true,
            )

            synchronized(stateLock) {
                val current = readStateLocked()
                val nextSnapshots = (current.snapshots.filterNot { it.snapshotId == snapshotId } + historyRecord)
                    .sortedByDescending { it.createdAtEpochMs }
                writeStateLocked(current.copy(snapshots = nextSnapshots))
                syncProtectedArchiveReadOnlyFlags(nextSnapshots)
            }

            if (applyRetentionAfter && (profile.retentionMaxCount > 0 || profile.retentionMaxDays > 0)) {
                applyRetention(profile.id, now)
            }
            progress?.onProgress(1f, archiveFileName)
            return historyRecord
        } finally {
            runCatching { Files.deleteIfExists(stagedArchive.toPath()) }
        }
    }

    // ------------------------------------------------------------------ Histórico, importação e verificação

    fun listSnapshots(profileId: String? = null): List<BackupHistoryRecord> {
        val all = loadState().snapshots.sortedByDescending { it.createdAtEpochMs }
        return if (profileId.isNullOrBlank()) all else all.filter { it.profileId == profileId }
    }

    fun listRollbacks(profileId: String? = null): List<RollbackPointRecord> {
        val all = loadState().rollbacks.sortedByDescending { it.createdAtEpochMs }
        return if (profileId.isNullOrBlank()) all else all.filter { it.profileId == profileId }
    }

    fun listSnapshotEntries(
        snapshotIdOrPath: String,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): List<BackupEntryRecord> {
        val ref = resolveArchiveReference(snapshotIdOrPath)
        return withAcquiredArchive(ref.archivePathOrUri) { file ->
            inspectArchiveManifestOnly(file, cancel).manifest.entries
        }
    }

    fun importArchiveToHistory(
        archivePathOrUri: String,
        assignToProfileId: String? = null,
        progress: BackupProgressListener? = null,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): BackupHistoryRecord {
        val report = verifySnapshot(archivePathOrUri, progress, cancel)
        return withAcquiredArchive(archivePathOrUri) { file ->
            val inspected = inspectArchiveManifestOnly(file, cancel)
            val manifest = inspected.manifest
            val sha = BackupStorageGateway.sha256File(file, cancel)
            val size = file.length()
            val targetProfile = assignToProfileId?.let { id -> loadState().profiles.firstOrNull { it.id == id } }
            val fileName = if (BackupPathSafety.isContentUri(archivePathOrUri)) {
                "${manifest.snapshotId}.cdkbak"
            } else {
                file.name
            }
            val record = BackupHistoryRecord(
                snapshotId = manifest.snapshotId,
                profileId = targetProfile?.id ?: manifest.profileId,
                profileName = targetProfile?.name ?: manifest.profileName,
                profileKind = manifest.profileKind,
                mode = manifest.mode,
                createdAtEpochMs = manifest.createdAtEpochMs,
                archivePathOrUri = archivePathOrUri.trim(),
                archiveFileName = fileName,
                archiveSizeBytes = size,
                archiveSha256 = sha,
                baseSnapshotId = manifest.baseSnapshotId,
                parentSnapshotId = manifest.parentSnapshotId,
                requiredSnapshotIds = report.verifiedChainIds,
                fileCount = manifest.fileCount,
                storedFileCount = manifest.storedFileCount,
                deletedCount = manifest.deletedPaths.size,
                totalLogicalBytes = manifest.totalLogicalBytes,
                storedPayloadBytes = manifest.storedPayloadBytes,
                excludedProtectedCount = manifest.excludedProtectedCount,
                sanitizedFieldCount = manifest.sanitizedFieldCount,
                lastVerifiedAtEpochMs = clock(),
                lastVerificationOk = true,
            )
            synchronized(stateLock) {
                val current = readStateLocked()
                val next = (current.snapshots.filterNot { it.snapshotId == record.snapshotId } + record)
                    .sortedByDescending { it.createdAtEpochMs }
                writeStateLocked(current.copy(snapshots = next))
                syncProtectedArchiveReadOnlyFlags(next)
            }
            record
        }
    }

    fun verifySnapshot(
        snapshotIdOrPath: String,
        progress: BackupProgressListener? = null,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): SnapshotVerificationReport {
        val ref = resolveArchiveReference(snapshotIdOrPath)
        try {
            val verified = verifyFullChainAndAcquire(ref, progress, cancel)
            try {
                val now = clock()
                if (ref.historyRecord != null) {
                    updateVerificationStatus(ref.historyRecord.snapshotId, now, ok = true)
                }
                return SnapshotVerificationReport(
                    snapshotId = verified.targetManifest.snapshotId,
                    archivePathOrUri = ref.archivePathOrUri,
                    mode = verified.targetManifest.mode,
                    verifiedChainIds = verified.chainOrder,
                    verifiedFiles = verified.targetManifest.fileCount,
                    verifiedStoredBlobs = verified.totalVerifiedBlobs,
                    verifiedLogicalBytes = verified.targetManifest.totalLogicalBytes,
                    excludedProtectedCount = verified.targetManifest.excludedProtectedCount,
                    sanitizedFieldCount = verified.targetManifest.sanitizedFieldCount,
                    isSaveToolsCompatibleZip = verified.isSaveToolsZip,
                )
            } finally {
                verified.close()
            }
        } catch (e: BackupCenterException) {
            if (ref.historyRecord != null &&
                (e.code == BackupErrorCode.CORRUPTED_ARCHIVE || e.code == BackupErrorCode.MISSING_BASE_SNAPSHOT)
            ) {
                updateVerificationStatus(ref.historyRecord.snapshotId, clock(), ok = false)
            }
            throw e
        }
    }

    // ------------------------------------------------------------------ Retenção e proteção de bases incrementais

    fun isSnapshotProtectedBase(
        snapshotId: String,
        remainingSnapshots: Iterable<BackupHistoryRecord> = loadState().snapshots,
    ): Boolean = remainingSnapshots.any { other ->
        other.snapshotId != snapshotId && (
            other.baseSnapshotId == snapshotId ||
                other.parentSnapshotId == snapshotId ||
                snapshotId in other.requiredSnapshotIds
            )
    }

    fun deleteSnapshot(snapshotId: String) = synchronized(stateLock) {
        val current = readStateLocked()
        val victim = current.snapshots.firstOrNull { it.snapshotId == snapshotId }
            ?: throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Unknown snapshot: $snapshotId")
        if (isSnapshotProtectedBase(snapshotId, current.snapshots)) {
            throw BackupCenterException(BackupErrorCode.BASE_SNAPSHOT_PROTECTED, snapshotId)
        }
        storage.deleteArchive(victim.archivePathOrUri)
        val remaining = current.snapshots.filterNot { it.snapshotId == snapshotId }
        writeStateLocked(current.copy(snapshots = remaining))
        syncProtectedArchiveReadOnlyFlags(remaining)
    }

    fun applyRetention(profileId: String, nowEpochMs: Long = clock()): RetentionCleanupResult = synchronized(stateLock) {
        val current = readStateLocked()
        val profile = current.profiles.firstOrNull { it.id == profileId }
            ?: throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Unknown profile: $profileId")
        val profileSnapshots = current.snapshots
            .filter { it.profileId == profileId }
            .sortedByDescending { it.createdAtEpochMs }

        if (profileSnapshots.isEmpty() || (profile.retentionMaxCount <= 0 && profile.retentionMaxDays <= 0)) {
            return RetentionCleanupResult(
                deletedSnapshotIds = emptyList(),
                protectedBaseSnapshotIds = emptyList(),
                keptSnapshotIds = profileSnapshots.map { it.snapshotId },
                reclaimedBytes = 0L,
            )
        }

        val maxAgeMs = if (profile.retentionMaxDays > 0) profile.retentionMaxDays.toLong() * 86_400_000L else Long.MAX_VALUE
        val desiredKeepIds = LinkedHashSet<String>()
        profileSnapshots.forEachIndexed { index, snap ->
            val withinCount = profile.retentionMaxCount <= 0 || index < profile.retentionMaxCount
            val withinDays = profile.retentionMaxDays <= 0 || (nowEpochMs - snap.createdAtEpochMs) <= maxAgeMs
            if (withinCount && withinDays) {
                desiredKeepIds += snap.snapshotId
            }
        }
        // Mantém ao menos o snapshot mais recente do perfil para nunca deixar o perfil sem nenhum ponto de recuperação.
        if (desiredKeepIds.isEmpty()) {
            desiredKeepIds += profileSnapshots.first().snapshotId
        }

        val byId = current.snapshots.associateBy { it.snapshotId }
        val otherProfileSnapshots = current.snapshots.filterNot { it.profileId == profileId }
        val finalKeepIds = LinkedHashSet<String>(desiredKeepIds)
        val queue = ArrayDeque<String>()
        finalKeepIds.forEach { queue.addLast(it) }
        otherProfileSnapshots.forEach { queue.addLast(it.snapshotId) }

        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val snap = byId[id] ?: continue
            val deps = buildList {
                snap.baseSnapshotId?.let { add(it) }
                snap.parentSnapshotId?.let { add(it) }
                addAll(snap.requiredSnapshotIds)
            }
            for (depId in deps) {
                if (depId in byId && finalKeepIds.add(depId)) {
                    queue.addLast(depId)
                }
            }
        }

        val protectedIds = mutableListOf<String>()
        val deletedIds = mutableListOf<String>()
        val keptIds = mutableListOf<String>()
        var reclaimedBytes = 0L

        for (snap in profileSnapshots) {
            if (snap.snapshotId in finalKeepIds) {
                keptIds += snap.snapshotId
                if (snap.snapshotId !in desiredKeepIds) {
                    protectedIds += snap.snapshotId
                }
            } else {
                val deleted = runCatching { storage.deleteArchive(snap.archivePathOrUri) }.getOrDefault(false)
                if (deleted || !archiveStillExists(snap.archivePathOrUri)) {
                    deletedIds += snap.snapshotId
                    reclaimedBytes += snap.archiveSizeBytes.coerceAtLeast(0L)
                } else {
                    keptIds += snap.snapshotId
                }
            }
        }

        val deletedSet = deletedIds.toSet()
        val updatedAllSnapshots = current.snapshots.filterNot { it.snapshotId in deletedSet }
        writeStateLocked(current.copy(snapshots = updatedAllSnapshots))
        syncProtectedArchiveReadOnlyFlags(updatedAllSnapshots)

        RetentionCleanupResult(
            deletedSnapshotIds = deletedIds,
            protectedBaseSnapshotIds = protectedIds,
            keptSnapshotIds = keptIds,
            reclaimedBytes = reclaimedBytes,
        )
    }

    // ------------------------------------------------------------------ Prévia de diferenças, restauração seletiva e rollback

    fun previewRestore(
        snapshotIdOrPath: String,
        targetPathOrUri: String,
        selectedPaths: Set<String>? = null,
        deleteExtraneous: Boolean = false,
        progress: BackupProgressListener? = null,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): RestorePreviewPlan {
        val trimmedTarget = targetPathOrUri.trim()
        if (trimmedTarget.isEmpty()) {
            throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Empty restore target")
        }
        val ref = resolveArchiveReference(snapshotIdOrPath)
        BackupPathSafety.ensureNonOverlapping(ref.archivePathOrUri, trimmedTarget)

        val verified = verifyFullChainAndAcquire(ref, progress, cancel)
        val manifest = try {
            verified.targetManifest
        } finally {
            verified.close()
        }

        val snapshotByPath = manifest.entries.associateBy { it.relativePath }
        if (selectedPaths != null) {
            if (selectedPaths.isEmpty()) {
                throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Selective restore set is empty")
            }
            val unknown = selectedPaths.firstOrNull { it !in snapshotByPath }
            if (unknown != null) {
                throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Entry not in snapshot: $unknown")
            }
        }
        val effectiveSelected: Set<String> = selectedPaths ?: snapshotByPath.keys
        val isSelective = selectedPaths != null && effectiveSelected.size < snapshotByPath.size
        val effectiveDeleteExtraneous = deleteExtraneous && !isSelective

        val rawExisting = storage.listExistingTargetFiles(trimmedTarget, limits, cancel)
        val existingHashes = LinkedHashMap<String, Pair<Long, String>>()
        var preRestoreBytes = 0L
        for (existing in rawExisting) {
            cancel.throwIfCancelled()
            if (BackupSecurityFilter.isProtectedSecretPath(existing.relativePath)) {
                continue
            }
            val (sz, sha) = existing.openStream().use { stream ->
                BackupStorageGateway.copyWithCancel(stream, null, cancel, limits.maxFileBytes)
            }
            existingHashes[existing.relativePath] = sz to sha
            preRestoreBytes += sz
        }

        val allPaths = (snapshotByPath.keys + existingHashes.keys).sorted()
        val diffs = ArrayList<RestoreDiffItem>(allPaths.size)
        var filesToWrite = 0
        var filesToDelete = 0
        var unchangedCount = 0
        var bytesToRestore = 0L
        var willModifyExisting = false

        for (path in allPaths) {
            val snapEntry = snapshotByPath[path]
            val targetEntry = existingHashes[path]
            when {
                snapEntry != null && targetEntry == null -> {
                    val selected = path in effectiveSelected
                    if (selected) {
                        filesToWrite++
                        bytesToRestore += snapEntry.sizeBytes
                    }
                    diffs += RestoreDiffItem(
                        relativePath = path,
                        changeKind = BackupChangeKind.ADDED,
                        selectedForAction = selected,
                        targetSizeBytes = null,
                        targetSha256 = null,
                        snapshotSizeBytes = snapEntry.sizeBytes,
                        snapshotSha256 = snapEntry.sha256,
                        metaSummary = snapEntry.metaSummary,
                    )
                }
                snapEntry != null && targetEntry != null -> {
                    val (tSize, tSha) = targetEntry
                    val same = tSize == snapEntry.sizeBytes && tSha == snapEntry.sha256
                    val kind = if (same) BackupChangeKind.UNCHANGED else BackupChangeKind.MODIFIED
                    val selected = !same && (path in effectiveSelected)
                    if (same) {
                        unchangedCount++
                    } else if (selected) {
                        filesToWrite++
                        bytesToRestore += snapEntry.sizeBytes
                        willModifyExisting = true
                    }
                    diffs += RestoreDiffItem(
                        relativePath = path,
                        changeKind = kind,
                        selectedForAction = selected,
                        targetSizeBytes = tSize,
                        targetSha256 = tSha,
                        snapshotSizeBytes = snapEntry.sizeBytes,
                        snapshotSha256 = snapEntry.sha256,
                        metaSummary = snapEntry.metaSummary,
                    )
                }
                snapEntry == null && targetEntry != null -> {
                    val (tSize, tSha) = targetEntry
                    val shouldDelete = effectiveDeleteExtraneous
                    if (shouldDelete) {
                        filesToDelete++
                        willModifyExisting = true
                    }
                    diffs += RestoreDiffItem(
                        relativePath = path,
                        changeKind = BackupChangeKind.REMOVED,
                        selectedForAction = shouldDelete,
                        targetSizeBytes = tSize,
                        targetSha256 = tSha,
                        snapshotSizeBytes = null,
                        snapshotSha256 = null,
                    )
                }
            }
        }

        val targetAvailable = spaceProvider.availableBytes(trimmedTarget, workDir)
        val workAvailable = spaceProvider.availableBytes(workDir.absolutePath, workDir)
        val requiredTargetBytes = bytesToRestore + maxOf(128L * 1024L, bytesToRestore / 10L)
        val requiredWorkBytes = bytesToRestore + preRestoreBytes + 128L * 1024L
        val enoughSpace = (bytesToRestore == 0L && filesToDelete == 0) ||
            (targetAvailable >= requiredTargetBytes && workAvailable >= requiredWorkBytes)

        val planDigest = computeRestorePlanDigest(
            snapshotId = manifest.snapshotId,
            targetPathOrUri = trimmedTarget,
            selectedPaths = effectiveSelected,
            deleteExtraneous = effectiveDeleteExtraneous,
            snapshotEntries = manifest.entries,
            existingTargetHashes = existingHashes,
        )

        return RestorePreviewPlan(
            planDigest = planDigest,
            snapshotId = manifest.snapshotId,
            profileId = ref.historyRecord?.profileId ?: manifest.profileId,
            archivePathOrUri = ref.archivePathOrUri,
            targetPathOrUri = trimmedTarget,
            selectedPaths = effectiveSelected,
            isSelectiveSubset = isSelective,
            deleteExtraneous = effectiveDeleteExtraneous,
            totalSnapshotFiles = manifest.fileCount,
            filesToWrite = filesToWrite,
            filesToDelete = filesToDelete,
            unchangedFiles = unchangedCount,
            bytesToRestore = bytesToRestore,
            preRestoreBackupBytes = preRestoreBytes,
            requiredBytesWithMargin = maxOf(requiredTargetBytes, requiredWorkBytes),
            availableTargetBytes = targetAvailable,
            availableWorkBytes = workAvailable,
            hasEnoughSpace = enoughSpace,
            willModifyExistingTarget = willModifyExisting,
            verifiedChainIds = verified.chainOrder,
            diffs = diffs,
            isSaveToolsCompatibleZip = verified.isSaveToolsZip,
        )
    }

    fun executeRestore(
        plan: RestorePreviewPlan,
        confirmedOverwrite: Boolean,
        progress: BackupProgressListener? = null,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): RestoreExecutionResult {
        cancel.throwIfCancelled()
        if (plan.willModifyExistingTarget && !confirmedOverwrite) {
            throw BackupCenterException(BackupErrorCode.CONFIRMATION_REQUIRED)
        }
        if (!plan.hasEnoughSpace) {
            throw BackupCenterException(BackupErrorCode.INSUFFICIENT_SPACE)
        }

        // Revalida o destino e a cadeia imediatamente antes de aplicar para detectar alterações concorrentes.
        val freshPlan = previewRestore(
            snapshotIdOrPath = plan.snapshotId.takeIf { id -> loadState().snapshots.any { it.snapshotId == id } }
                ?: plan.archivePathOrUri,
            targetPathOrUri = plan.targetPathOrUri,
            selectedPaths = if (plan.isSelectiveSubset) plan.selectedPaths else null,
            deleteExtraneous = plan.deleteExtraneous,
            progress = null,
            cancel = cancel,
        )
        if (freshPlan.planDigest != plan.planDigest) {
            throw BackupCenterException(BackupErrorCode.STALE_RESTORE_PREVIEW)
        }
        if (freshPlan.willModifyExistingTarget && !confirmedOverwrite) {
            throw BackupCenterException(BackupErrorCode.CONFIRMATION_REQUIRED)
        }
        if (!freshPlan.hasEnoughSpace) {
            throw BackupCenterException(BackupErrorCode.INSUFFICIENT_SPACE)
        }

        if (freshPlan.filesToWrite == 0 && freshPlan.filesToDelete == 0) {
            progress?.onProgress(1f, plan.targetPathOrUri)
            return RestoreExecutionResult(
                snapshotId = plan.snapshotId,
                targetPathOrUri = plan.targetPathOrUri,
                restoredFiles = 0,
                deletedFiles = 0,
                restoredBytes = 0L,
                rollbackPoint = null,
            )
        }

        val ref = resolveArchiveReference(
            plan.snapshotId.takeIf { id -> loadState().snapshots.any { it.snapshotId == id } } ?: plan.archivePathOrUri,
        )
        val stageSessionDir = File(stagingDir, "restore-${UUID.randomUUID()}")
        Files.createDirectories(stageSessionDir.toPath())

        try {
            // Fase 1: extrai e verifica todos os blobs necessários para staging ANTES de tocar no destino.
            val stagedFiles = LinkedHashMap<String, Pair<File, BackupEntryRecord>>()
            val verified = verifyFullChainAndAcquire(ref, null, cancel)
            try {
                val manifest = verified.targetManifest
                val itemsToWrite = freshPlan.diffs.filter {
                    it.selectedForAction && (it.changeKind == BackupChangeKind.ADDED || it.changeKind == BackupChangeKind.MODIFIED)
                }
                val entriesByPath = manifest.entries.associateBy { it.relativePath }
                var stagedIdx = 0
                val totalWriteCount = itemsToWrite.size.coerceAtLeast(1)
                for (diff in itemsToWrite) {
                    cancel.throwIfCancelled()
                    val record = entriesByPath[diff.relativePath]
                        ?: throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, diff.relativePath)
                    val holder = verified.chainById[record.storedInSnapshotId]
                        ?: throw BackupCenterException(BackupErrorCode.MISSING_BASE_SNAPSHOT, record.storedInSnapshotId)
                    val outStaged = File(stageSessionDir, "blob-${stagedIdx++}.bin")
                    extractSingleVerifiedEntryFromArchive(
                        archiveFile = holder.localFile,
                        isSaveToolsZip = holder.isSaveToolsZip,
                        record = record,
                        outputFile = outStaged,
                        cancel = cancel,
                    )
                    stagedFiles[record.relativePath] = outStaged to record
                    progress?.onProgress(0.45f * (stagedIdx.toFloat() / totalWriteCount.toFloat()), record.relativePath)
                }
            } finally {
                verified.close()
            }

            // Fase 2: cria e verifica ponto de recuperação (rollback) do estado atual do destino antes de sobrescrever/excluir.
            progress?.onProgress(0.55f, plan.targetPathOrUri)
            val preExistingTargetEntries = storage.listExistingTargetFiles(plan.targetPathOrUri, limits, cancel)
                .filterNot { BackupSecurityFilter.isProtectedSecretPath(it.relativePath) }
            val preExistingPathSet = preExistingTargetEntries.mapTo(HashSet()) { it.relativePath }

            val rollbackPoint = createVerifiedPreRestoreRollback(
                profileId = plan.profileId,
                targetPathOrUri = plan.targetPathOrUri,
                restoredSnapshotId = plan.snapshotId,
                existingEntries = preExistingTargetEntries,
                cancel = cancel,
            )

            // Fase 3: aplica transacionalmente no destino; em caso de falha ou cancelamento no meio, reverte automaticamente!
            var mutatedTarget = false
            val newlyCreatedPaths = mutableListOf<String>()
            var restoredCount = 0
            var deletedCount = 0
            var restoredBytes = 0L

            try {
                val totalOps = (stagedFiles.size + freshPlan.filesToDelete).coerceAtLeast(1)
                var doneOps = 0

                for ((relPath, pair) in stagedFiles) {
                    cancel.throwIfCancelled()
                    val (stagedBlob, record) = pair
                    val existedBefore = relPath in preExistingPathSet
                    mutatedTarget = true
                    if (!existedBefore) {
                        newlyCreatedPaths += relPath
                    }
                    storage.writeRestoredFile(
                        targetRootUriOrPath = plan.targetPathOrUri,
                        relativePath = relPath,
                        stagedFile = stagedBlob,
                        mtimeEpochMs = record.mtimeEpochMs,
                        cancel = cancel,
                    )
                    restoredCount++
                    restoredBytes += record.sizeBytes
                    doneOps++
                    progress?.onProgress(0.60f + 0.30f * (doneOps.toFloat() / totalOps.toFloat()), relPath)
                }

                if (freshPlan.deleteExtraneous) {
                    val toDelete = freshPlan.diffs.filter {
                        it.selectedForAction && it.changeKind == BackupChangeKind.REMOVED
                    }
                    for (victim in toDelete) {
                        cancel.throwIfCancelled()
                        if (BackupSecurityFilter.isProtectedSecretPath(victim.relativePath)) continue
                        mutatedTarget = true
                        if (storage.deleteTargetFile(plan.targetPathOrUri, victim.relativePath, cancel)) {
                            deletedCount++
                        }
                        doneOps++
                        progress?.onProgress(0.60f + 0.30f * (doneOps.toFloat() / totalOps.toFloat()), victim.relativePath)
                    }
                }

                // Fase 4: verificação pós-restauração dos bytes gravados no destino.
                progress?.onProgress(0.95f, plan.targetPathOrUri)
                verifyTargetMatchesRestoredEntries(plan.targetPathOrUri, stagedFiles.values.map { it.second }, cancel)
            } catch (failure: Throwable) {
                if (mutatedTarget) {
                    recoverTargetFromRollbackArchive(
                        rollback = rollbackPoint,
                        newlyCreatedPaths = newlyCreatedPaths,
                    )
                } else {
                    runCatching { Files.deleteIfExists(File(rollbackPoint.archivePath).toPath()) }
                }
                if (failure is BackupCenterException) throw failure
                throw BackupCenterException(BackupErrorCode.IO_ERROR, "Restore failed and target was rolled back", failure)
            }

            synchronized(stateLock) {
                val current = readStateLocked()
                val combined = (listOf(rollbackPoint) + current.rollbacks).distinctBy { it.rollbackId }
                val keptRollbacks = combined.take(MAX_RETAINED_ROLLBACKS)
                val evicted = combined.drop(MAX_RETAINED_ROLLBACKS)
                for (old in evicted) {
                    runCatching { Files.deleteIfExists(File(old.archivePath).toPath()) }
                }
                writeStateLocked(current.copy(rollbacks = keptRollbacks))
            }

            progress?.onProgress(1f, plan.targetPathOrUri)
            return RestoreExecutionResult(
                snapshotId = plan.snapshotId,
                targetPathOrUri = plan.targetPathOrUri,
                restoredFiles = restoredCount,
                deletedFiles = deletedCount,
                restoredBytes = restoredBytes,
                rollbackPoint = rollbackPoint,
            )
        } finally {
            deleteRecursivelyQuiet(stageSessionDir)
        }
    }

    /** Recupera explicitamente a versão anterior gravada em um [RollbackPointRecord] verificável. */
    fun rollbackToPreviousVersion(
        rollbackId: String,
        deleteExtraneous: Boolean = true,
        progress: BackupProgressListener? = null,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): RestoreExecutionResult {
        val rollback = loadState().rollbacks.firstOrNull { it.rollbackId == rollbackId }
            ?: throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Unknown rollback point: $rollbackId")
        val rollbackFile = File(rollback.archivePath)
        if (!rollbackFile.isFile) {
            throw BackupCenterException(BackupErrorCode.MISSING_BASE_SNAPSHOT, rollback.rollbackId)
        }
        val actualSha = BackupStorageGateway.sha256File(rollbackFile, cancel)
        if (actualSha != rollback.archiveSha256) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, rollback.rollbackId)
        }
        val manifest = verifySingleCdkbakArchive(rollbackFile, cancel, allowEmptyEntries = true)
        if (manifest.entries.isEmpty()) {
            // O destino estava vazio antes da restauração anterior: remove os arquivos não protegidos atuais.
            val currentFiles = storage.listExistingTargetFiles(rollback.targetPathOrUri, limits, cancel)
                .filterNot { BackupSecurityFilter.isProtectedSecretPath(it.relativePath) }
            var deleted = 0
            for (entry in currentFiles) {
                cancel.throwIfCancelled()
                if (storage.deleteTargetFile(rollback.targetPathOrUri, entry.relativePath, cancel)) {
                    deleted++
                }
            }
            progress?.onProgress(1f, rollback.targetPathOrUri)
            return RestoreExecutionResult(
                snapshotId = rollback.rollbackId,
                targetPathOrUri = rollback.targetPathOrUri,
                restoredFiles = 0,
                deletedFiles = deleted,
                restoredBytes = 0L,
                rollbackPoint = null,
            )
        }

        val plan = previewRestore(
            snapshotIdOrPath = rollback.archivePath,
            targetPathOrUri = rollback.targetPathOrUri,
            selectedPaths = null,
            deleteExtraneous = deleteExtraneous,
            progress = progress,
            cancel = cancel,
        )
        return executeRestore(
            plan = plan,
            confirmedOverwrite = true,
            progress = progress,
            cancel = cancel,
        )
    }

    // ------------------------------------------------------------------ Integração Save Tools (exportação ZIP compatível)

    /**
     * Exporta um snapshot de saves (ou uma subpasta de slot dentro dele) como pacote `.zip` compatível
     * com `SaveZipBackupEngine` do Save Tools, sem alterar nem editar `PARAM.SFO` ou dados do save.
     */
    fun exportSaveToolsZip(
        snapshotIdOrPath: String,
        destinationDirUriOrPath: String? = null,
        slotSubfolder: String? = null,
        progress: BackupProgressListener? = null,
        cancel: BackupCancellationToken = BackupCancellationToken.NONE,
    ): String {
        val ref = resolveArchiveReference(snapshotIdOrPath)
        val stageRoot = File(stagingDir, "savetools-export-${UUID.randomUUID()}")
        val extractedSlotDir = File(stageRoot, "slot")
        Files.createDirectories(extractedSlotDir.toPath())

        try {
            val verified = verifyFullChainAndAcquire(ref, progress, cancel)
            val chosenSlotName: String
            try {
                val manifest = verified.targetManifest
                val normalizedPrefix = slotSubfolder?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
                val relevantEntries = if (normalizedPrefix != null) {
                    manifest.entries.filter { it.relativePath.startsWith("$normalizedPrefix/") }
                } else {
                    manifest.entries
                }
                if (relevantEntries.isEmpty()) {
                    throw BackupCenterException(BackupErrorCode.EMPTY_SOURCE, "No save entries to export")
                }

                // Se a árvore tem exatamente uma subpasta raiz com PARAM.SFO, extrai essa subpasta como raiz do slot.
                val autoSingleRoot = if (normalizedPrefix == null) {
                    val topDirs = relevantEntries
                        .mapNotNull { it.relativePath.substringBefore('/', "").takeIf { seg -> seg.isNotEmpty() && '/' in it.relativePath } }
                        .distinct()
                    topDirs.singleOrNull()?.takeIf { singleDir ->
                        relevantEntries.all { it.relativePath.startsWith("$singleDir/") }
                    }
                } else {
                    normalizedPrefix
                }

                chosenSlotName = autoSingleRoot?.substringAfterLast('/')
                    ?: slugify(manifest.profileName).uppercase(Locale.ROOT).ifEmpty { "SAVESLOT" }

                for (record in relevantEntries) {
                    cancel.throwIfCancelled()
                    val relInsideSlot = if (autoSingleRoot != null) {
                        record.relativePath.removePrefix("$autoSingleRoot/")
                    } else {
                        record.relativePath
                    }
                    val targetFile = BackupPathSafety.resolveSafeChild(extractedSlotDir, relInsideSlot, limits.maxDepth)
                    targetFile.parentFile?.let { Files.createDirectories(it.toPath()) }
                    val holder = verified.chainById[record.storedInSnapshotId]
                        ?: throw BackupCenterException(BackupErrorCode.MISSING_BASE_SNAPSHOT, record.storedInSnapshotId)
                    extractSingleVerifiedEntryFromArchive(
                        archiveFile = holder.localFile,
                        isSaveToolsZip = holder.isSaveToolsZip,
                        record = record,
                        outputFile = targetFile,
                        cancel = cancel,
                    )
                    if (record.mtimeEpochMs > 0L) {
                        runCatching {
                            Files.setLastModifiedTime(targetFile.toPath(), FileTime.fromMillis(record.mtimeEpochMs))
                        }
                    }
                }
            } finally {
                verified.close()
            }

            val detected = runCatching { SaveDirectoryDetector.detect(extractedSlotDir) }.getOrDefault(SaveFormatKind.UNKNOWN)
            val platform = if (detected == SaveFormatKind.PORTABLE_FOLDER) SavePlatform.PORTABLE else SavePlatform.CONSOLE
            val titleId = chosenSlotName.substringBefore('-').take(16).ifBlank { chosenSlotName.take(16) }
            val stagedZip = File(stageRoot, "$chosenSlotName-savetools.zip")

            val saveCancel = SaveCancellationToken { cancel.isCancelled() }
            val saveProgress = SaveProgressListener { done, total ->
                val pct = if (total > 0L) 0.5f + 0.4f * (done.toFloat() / total.toFloat()) else null
                progress?.onProgress(pct, chosenSlotName)
            }

            try {
                SaveZipBackupEngine.createBackupZip(
                    sourceDir = extractedSlotDir,
                    zipFile = stagedZip,
                    metadata = SaveBackupMetadata(platform, titleId, chosenSlotName),
                    progress = saveProgress,
                    cancel = saveCancel,
                )
                SaveZipBackupEngine.verifyBackupZip(stagedZip, cancel = saveCancel)
            } catch (e: SaveKitException) {
                throw mapSaveKitException(e)
            }

            val destDir = destinationDirUriOrPath?.trim()?.takeIf { it.isNotEmpty() } ?: exportsDir.absolutePath
            val fileName = "${slugify(chosenSlotName).ifEmpty { "saveslot" }}-savetools-${shortUuid()}.zip"
            val published = storage.publishVerifiedArchive(stagedZip, destDir, fileName, cancel)
            progress?.onProgress(1f, fileName)
            return published
        } finally {
            deleteRecursivelyQuiet(stageRoot)
        }
    }

    // ================================================================== Internos

    private data class CandidateEntry(
        val relativePath: String,
        val effectiveSizeBytes: Long,
        val sha256: String,
        val mtimeEpochMs: Long,
        val changeKind: BackupChangeKind,
        val reusedSnapshotId: String?,
        val sanitizedCount: Int,
        val metaSummary: String?,
        val scrubbedOverride: ByteArray?,
        val openStream: () -> InputStream,
    )

    private data class PreparedScan(
        val estimate: SpaceEstimateReport,
        val parentManifest: BackupSnapshotManifest?,
        val candidates: List<CandidateEntry>,
        val deletedPaths: List<String>,
    )

    private data class ArchiveReference(
        val archivePathOrUri: String,
        val historyRecord: BackupHistoryRecord?,
    )

    private data class InspectedArchive(
        val manifest: BackupSnapshotManifest,
        val isSaveToolsZip: Boolean,
    )

    private class AcquiredChainNode(
        val snapshotId: String,
        val archivePathOrUri: String,
        val localFile: File,
        val deleteOnClose: Boolean,
        val manifest: BackupSnapshotManifest,
        val isSaveToolsZip: Boolean,
    ) {
        fun close() {
            if (deleteOnClose) {
                runCatching { Files.deleteIfExists(localFile.toPath()) }
            }
        }
    }

    private class VerifiedChainSession(
        val targetManifest: BackupSnapshotManifest,
        val isSaveToolsZip: Boolean,
        val chainOrder: List<String>,
        val chainById: Map<String, AcquiredChainNode>,
        val totalVerifiedBlobs: Int,
    ) {
        fun close() {
            chainById.values.forEach { it.close() }
        }
    }

    private fun requireProfile(profileId: String): BackupProfile =
        loadState().profiles.firstOrNull { it.id == profileId }
            ?: throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Unknown profile: $profileId")

    private fun scanAndEstimateInternal(
        profile: BackupProfile,
        requestedMode: BackupMode,
        progress: BackupProgressListener?,
        cancel: BackupCancellationToken,
    ): PreparedScan {
        val src = profile.sourceUriOrPath.trim()
        val dst = profile.destinationUriOrPath.trim()
        if (src.isEmpty() || dst.isEmpty()) {
            throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Source and destination are required")
        }
        BackupPathSafety.ensureNonOverlapping(src, dst)

        val rawEntries = storage.listTreeFiles(src, limits, cancel)
        var excludedProtected = 0
        var excludedPattern = 0
        val nonSecretEntries = ArrayList<SourceTreeEntry>(rawEntries.size)
        for (entry in rawEntries) {
            if (BackupSecurityFilter.isProtectedSecretPath(entry.relativePath)) {
                excludedProtected++
                continue
            }
            if (BackupSecurityFilter.matchesUserExcludePatterns(entry.relativePath, profile.excludePatterns)) {
                excludedPattern++
                continue
            }
            nonSecretEntries += entry
        }

        val siblingSet = nonSecretEntries.mapTo(HashSet(nonSecretEntries.size)) { it.relativePath }
        val eligibleEntries = nonSecretEntries.filter { entry ->
            BackupSecurityFilter.isEligibleForProfileKind(profile.kind, entry.relativePath, siblingSet)
        }
        if (eligibleEntries.isEmpty()) {
            throw BackupCenterException(BackupErrorCode.EMPTY_SOURCE, profile.name)
        }

        val priorSnapshots = listSnapshots(profile.id)
        val parentHistory = if (requestedMode == BackupMode.INCREMENTAL) priorSnapshots.firstOrNull() else null
        val effectiveMode = if (requestedMode == BackupMode.INCREMENTAL && parentHistory != null) {
            BackupMode.INCREMENTAL
        } else {
            BackupMode.FULL
        }

        val parentManifest: BackupSnapshotManifest? = if (effectiveMode == BackupMode.INCREMENTAL && parentHistory != null) {
            val verifiedParent = verifyFullChainAndAcquire(
                ArchiveReference(parentHistory.archivePathOrUri, parentHistory),
                null,
                cancel,
            )
            try {
                verifiedParent.targetManifest
            } finally {
                verifiedParent.close()
            }
        } else {
            null
        }
        val parentByPath = parentManifest?.entries?.associateBy { it.relativePath }.orEmpty()

        val candidates = ArrayList<CandidateEntry>(eligibleEntries.size)
        var sanitizedTotal = 0
        var logicalTotal = 0L
        var bytesToStore = 0L
        var newOrModified = 0
        var unchangedSkipped = 0

        eligibleEntries.forEachIndexed { idx, entry ->
            cancel.throwIfCancelled()
            progress?.onProgress(
                0.05f + 0.18f * ((idx + 1).toFloat() / eligibleEntries.size.toFloat()),
                entry.relativePath,
            )

            var scrubbedOverride: ByteArray? = null
            var sanitizedFields = 0
            var metaSummary: String? = null
            val effectiveSize: Long
            val sha256: String

            when {
                profile.kind == BackupProfileKind.SETTINGS -> {
                    val rawBytes = entry.openStream().use { stream ->
                        BackupStorageGateway.readLimitedBytes(stream, limits.maxSettingsFileBytes, cancel)
                    }
                    val scrubbed = BackupSecurityFilter.scrubExportableSettingsBytes(entry.relativePath, rawBytes)
                    scrubbedOverride = scrubbed.bytes
                    sanitizedFields = scrubbed.removedSensitiveFields
                    sanitizedTotal += sanitizedFields
                    effectiveSize = scrubbed.bytes.size.toLong()
                    sha256 = BackupStorageGateway.sha256Hex(scrubbed.bytes)
                }
                profile.kind == BackupProfileKind.THEMES && entry.relativePath.lowercase(Locale.ROOT).endsWith(".p3t") -> {
                    val prefix = entry.openStream().use { stream ->
                        BackupStorageGateway.readPrefixBytes(stream, 64)
                    }
                    val (sz, hash) = entry.openStream().use { stream ->
                        BackupStorageGateway.copyWithCancel(stream, null, cancel, limits.maxFileBytes)
                    }
                    metaSummary = BackupSecurityFilter.validateThemeHeaderIfApplicable(entry.relativePath, prefix, sz)
                    effectiveSize = sz
                    sha256 = hash
                }
                profile.kind == BackupProfileKind.SAVES &&
                    entry.relativePath.substringAfterLast('/').equals("PARAM.SFO", ignoreCase = true) &&
                    entry.sizeBytes in 20L..(1L shl 20) -> {
                    val sfoBytes = entry.openStream().use { stream ->
                        BackupStorageGateway.readLimitedBytes(stream, 1 shl 20, cancel)
                    }
                    metaSummary = BackupSecurityFilter.inspectSaveSfoSummaryOrNull(entry.relativePath, sfoBytes)
                    effectiveSize = sfoBytes.size.toLong()
                    sha256 = BackupStorageGateway.sha256Hex(sfoBytes)
                }
                profile.kind == BackupProfileKind.SAVES &&
                    entry.relativePath.substringAfterLast('/').equals("PARAM.PFD", ignoreCase = true) &&
                    entry.sizeBytes in 32L..65_536L -> {
                    val pfdBytes = entry.openStream().use { stream ->
                        BackupStorageGateway.readLimitedBytes(stream, 65_536, cancel)
                    }
                    metaSummary = runCatching {
                        val info = SavePfdEngine.inspect(pfdBytes)
                        "PFD v${info.version} (${info.numUsed}/${info.numReserved})"
                    }.getOrNull()
                    effectiveSize = pfdBytes.size.toLong()
                    sha256 = BackupStorageGateway.sha256Hex(pfdBytes)
                }
                else -> {
                    val (sz, hash) = entry.openStream().use { stream ->
                        BackupStorageGateway.copyWithCancel(stream, null, cancel, limits.maxFileBytes)
                    }
                    effectiveSize = sz
                    sha256 = hash
                }
            }

            if (effectiveSize > limits.maxTotalBytes - logicalTotal) {
                throw BackupCenterException(BackupErrorCode.ZIP_BOMB, entry.relativePath)
            }
            logicalTotal += effectiveSize

            val prev = parentByPath[entry.relativePath]
            val changeKind: BackupChangeKind
            val reusedId: String?
            if (effectiveMode == BackupMode.INCREMENTAL && prev != null) {
                if (prev.sizeBytes == effectiveSize && prev.sha256 == sha256) {
                    changeKind = BackupChangeKind.UNCHANGED
                    reusedId = prev.storedInSnapshotId
                    unchangedSkipped++
                } else {
                    changeKind = BackupChangeKind.MODIFIED
                    reusedId = null
                    newOrModified++
                    bytesToStore += effectiveSize
                }
            } else {
                changeKind = BackupChangeKind.ADDED
                reusedId = null
                newOrModified++
                bytesToStore += effectiveSize
            }

            candidates += CandidateEntry(
                relativePath = entry.relativePath,
                effectiveSizeBytes = effectiveSize,
                sha256 = sha256,
                mtimeEpochMs = entry.mtimeEpochMs,
                changeKind = changeKind,
                reusedSnapshotId = reusedId,
                sanitizedCount = sanitizedFields,
                metaSummary = metaSummary,
                scrubbedOverride = scrubbedOverride,
                openStream = entry.openStream,
            )
        }

        val currentPathSet = candidates.mapTo(HashSet(candidates.size)) { it.relativePath }
        val deletedPaths = if (effectiveMode == BackupMode.INCREMENTAL) {
            parentByPath.keys.filter { it !in currentPathSet }.sorted()
        } else {
            emptyList()
        }

        val estimatedArchiveBytes = bytesToStore + 32_768L + (candidates.size.toLong() * 320L)
        val requiredWithMargin = estimatedArchiveBytes + maxOf(131_072L, bytesToStore / 10L)
        val destAvailable = spaceProvider.availableBytes(dst, workDir)
        val workAvailable = spaceProvider.availableBytes(workDir.absolutePath, workDir)
        val hasEnoughSpace = destAvailable >= requiredWithMargin && workAvailable >= estimatedArchiveBytes

        val report = SpaceEstimateReport(
            profileKind = profile.kind,
            effectiveMode = effectiveMode,
            baseSnapshotId = parentManifest?.let { it.baseSnapshotId ?: it.snapshotId },
            includedFiles = candidates.size,
            newOrModifiedFiles = newOrModified,
            unchangedSkippedFiles = unchangedSkipped,
            deletedSinceBaseFiles = deletedPaths.size,
            excludedProtectedFiles = excludedProtected,
            excludedPatternFiles = excludedPattern,
            sanitizedSettingsFields = sanitizedTotal,
            totalLogicalBytes = logicalTotal,
            bytesToStore = bytesToStore,
            estimatedArchiveBytes = estimatedArchiveBytes,
            requiredBytesWithMargin = requiredWithMargin,
            availableDestinationBytes = minOf(destAvailable, workAvailable),
            hasEnoughSpace = hasEnoughSpace,
        )

        return PreparedScan(
            estimate = report,
            parentManifest = parentManifest,
            candidates = candidates,
            deletedPaths = deletedPaths,
        )
    }

    private fun resolveArchiveReference(snapshotIdOrPath: String): ArchiveReference {
        val trimmed = snapshotIdOrPath.trim()
        if (trimmed.isEmpty()) {
            throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Empty snapshot reference")
        }
        val state = loadState()
        val byId = state.snapshots.firstOrNull { it.snapshotId == trimmed }
        if (byId != null) {
            return ArchiveReference(byId.archivePathOrUri, byId)
        }
        val byPath = state.snapshots.firstOrNull { it.archivePathOrUri == trimmed }
        return ArchiveReference(trimmed, byPath)
    }

    private inline fun <T> withAcquiredArchive(archivePathOrUri: String, block: (File) -> T): T {
        val (file, deleteOnClose) = storage.acquireReadableArchiveFile(archivePathOrUri)
        return try {
            block(file)
        } finally {
            if (deleteOnClose) {
                runCatching { Files.deleteIfExists(file.toPath()) }
            }
        }
    }

    private fun verifyFullChainAndAcquire(
        targetRef: ArchiveReference,
        progress: BackupProgressListener?,
        cancel: BackupCancellationToken,
    ): VerifiedChainSession {
        cancel.throwIfCancelled()
        val acquiredMap = LinkedHashMap<String, AcquiredChainNode>()
        try {
            val (targetFile, targetTemp) = storage.acquireReadableArchiveFile(targetRef.archivePathOrUri)
            if (targetRef.historyRecord != null && targetRef.historyRecord.archiveSha256.isNotBlank()) {
                val outerSha = BackupStorageGateway.sha256File(targetFile, cancel)
                if (outerSha != targetRef.historyRecord.archiveSha256) {
                    if (targetTemp) runCatching { Files.deleteIfExists(targetFile.toPath()) }
                    throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, targetRef.historyRecord.archiveFileName)
                }
            }

            val inspectedTarget = try {
                inspectAndVerifySingleArchive(
                    file = targetFile,
                    cancel = cancel,
                    allowEmptyEntries = false,
                )
            } catch (t: Throwable) {
                if (targetTemp) runCatching { Files.deleteIfExists(targetFile.toPath()) }
                throw t
            }

            val targetManifest = inspectedTarget.manifest
            acquiredMap[targetManifest.snapshotId] = AcquiredChainNode(
                snapshotId = targetManifest.snapshotId,
                archivePathOrUri = targetRef.archivePathOrUri,
                localFile = targetFile,
                deleteOnClose = targetTemp,
                manifest = targetManifest,
                isSaveToolsZip = inspectedTarget.isSaveToolsZip,
            )

            val requiredIds = buildList {
                addAll(targetManifest.requiredSnapshotIds)
                targetManifest.baseSnapshotId?.let { add(it) }
                targetManifest.parentSnapshotId?.let { add(it) }
                targetManifest.entries.forEach { add(it.storedInSnapshotId) }
                add(targetManifest.snapshotId)
            }.distinct()

            val stateSnapshotsById = loadState().snapshots.associateBy { it.snapshotId }
            var siblingIndexCache: Map<String, String>? = null

            fun findSiblingBySnapshotId(wantedId: String): String? {
                if (siblingIndexCache == null) {
                    val parentDir = inferParentDirectoryOrNull(targetRef.archivePathOrUri)
                    val discovered = HashMap<String, String>()
                    if (parentDir != null) {
                        for ((_, siblingRef) in storage.listDirectArchiveSiblings(parentDir)) {
                            if (siblingRef == targetRef.archivePathOrUri) continue
                            runCatching {
                                withAcquiredArchive(siblingRef) { sibFile ->
                                    val m = inspectArchiveManifestOnly(sibFile, cancel).manifest
                                    discovered[m.snapshotId] = siblingRef
                                }
                            }
                        }
                    }
                    siblingIndexCache = discovered
                }
                return siblingIndexCache?.get(wantedId)
            }

            var verifiedBlobs = targetManifest.storedFileCount
            requiredIds.forEachIndexed { index, reqId ->
                cancel.throwIfCancelled()
                progress?.onProgress(
                    0.85f * ((index + 1).toFloat() / requiredIds.size.toFloat()),
                    reqId,
                )
                if (reqId in acquiredMap) return@forEachIndexed
                val historyRec = stateSnapshotsById[reqId]
                val resolvedPathOrUri = historyRec?.archivePathOrUri
                    ?: findSiblingBySnapshotId(reqId)
                    ?: throw BackupCenterException(BackupErrorCode.MISSING_BASE_SNAPSHOT, reqId)

                val (ancFile, ancTemp) = storage.acquireReadableArchiveFile(resolvedPathOrUri)
                try {
                    if (historyRec != null && historyRec.archiveSha256.isNotBlank()) {
                        val outerSha = BackupStorageGateway.sha256File(ancFile, cancel)
                        if (outerSha != historyRec.archiveSha256) {
                            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, historyRec.archiveFileName)
                        }
                    }
                    val ancInspected = inspectAndVerifySingleArchive(ancFile, cancel, allowEmptyEntries = false)
                    if (ancInspected.manifest.snapshotId != reqId) {
                        throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Snapshot ID mismatch: $reqId")
                    }
                    verifiedBlobs += ancInspected.manifest.storedFileCount
                    acquiredMap[reqId] = AcquiredChainNode(
                        snapshotId = reqId,
                        archivePathOrUri = resolvedPathOrUri,
                        localFile = ancFile,
                        deleteOnClose = ancTemp,
                        manifest = ancInspected.manifest,
                        isSaveToolsZip = ancInspected.isSaveToolsZip,
                    )
                } catch (t: Throwable) {
                    if (ancTemp) runCatching { Files.deleteIfExists(ancFile.toPath()) }
                    throw t
                }
            }

            // Confirma que cada entrada lógica do snapshot alvo existe fisicamente no ancestral declarado com o mesmo hash.
            for (entry in targetManifest.entries) {
                val holder = acquiredMap[entry.storedInSnapshotId]
                    ?: throw BackupCenterException(BackupErrorCode.MISSING_BASE_SNAPSHOT, entry.storedInSnapshotId)
                val storedRecord = holder.manifest.entries.firstOrNull {
                    it.relativePath == entry.relativePath && it.storedInSnapshotId == holder.snapshotId
                } ?: throw BackupCenterException(
                    BackupErrorCode.CORRUPTED_ARCHIVE,
                    "Missing blob ${entry.relativePath} in ${holder.snapshotId}",
                )
                if (storedRecord.sizeBytes != entry.sizeBytes || storedRecord.sha256 != entry.sha256) {
                    throw BackupCenterException(
                        BackupErrorCode.CORRUPTED_ARCHIVE,
                        "Chain hash mismatch for ${entry.relativePath}",
                    )
                }
            }

            progress?.onProgress(1f, targetManifest.snapshotId)
            return VerifiedChainSession(
                targetManifest = targetManifest,
                isSaveToolsZip = inspectedTarget.isSaveToolsZip,
                chainOrder = requiredIds,
                chainById = acquiredMap,
                totalVerifiedBlobs = verifiedBlobs,
            )
        } catch (t: Throwable) {
            acquiredMap.values.forEach { it.close() }
            throw t
        }
    }

    private fun inspectArchiveManifestOnly(
        file: File,
        cancel: BackupCancellationToken,
    ): InspectedArchive {
        cancel.throwIfCancelled()
        if (!file.isFile || file.length() <= 0L) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, file.name)
        }
        try {
            ZipFile(file).use { zip ->
                if (zip.size() > limits.maxEntries + 2) {
                    throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Too many entries")
                }
                val cdkManifestEntry = zip.getEntry(MANIFEST_ENTRY_NAME)
                if (cdkManifestEntry != null) {
                    val manifest = readAndValidateCdkbakManifest(zip, cdkManifestEntry, cancel, allowEmptyEntries = true)
                    return InspectedArchive(manifest, isSaveToolsZip = false)
                }
                if (zip.getEntry(SAVE_TOOLS_MANIFEST_ENTRY) != null) {
                    val saveManifest = try {
                        SaveZipBackupEngine.inspectBackupZip(file)
                    } catch (e: SaveKitException) {
                        throw mapSaveKitException(e)
                    }
                    return InspectedArchive(convertSaveToolsManifest(file, saveManifest), isSaveToolsZip = true)
                }
                throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Unknown archive format")
            }
        } catch (e: BackupCenterException) {
            throw e
        } catch (e: ZipException) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, file.name, e)
        } catch (e: EOFException) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, file.name, e)
        } catch (e: IOException) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, file.name, e)
        }
    }

    private fun verifySingleCdkbakArchive(
        file: File,
        cancel: BackupCancellationToken,
        allowEmptyEntries: Boolean = false,
    ): BackupSnapshotManifest {
        val inspected = inspectAndVerifySingleArchive(file, cancel, allowEmptyEntries)
        if (inspected.isSaveToolsZip) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Expected .cdkbak format")
        }
        return inspected.manifest
    }

    private fun inspectAndVerifySingleArchive(
        file: File,
        cancel: BackupCancellationToken,
        allowEmptyEntries: Boolean,
    ): InspectedArchive {
        cancel.throwIfCancelled()
        if (!file.isFile || file.length() <= 0L) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, file.name)
        }
        try {
            ZipFile(file).use { zip ->
                if (zip.size() > limits.maxEntries + 2) {
                    throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Too many entries")
                }
                val hasCdkManifest = zip.getEntry(MANIFEST_ENTRY_NAME) != null
                val hasSaveManifest = zip.getEntry(SAVE_TOOLS_MANIFEST_ENTRY) != null

                if (!hasCdkManifest && hasSaveManifest) {
                    val saveCancel = SaveCancellationToken { cancel.isCancelled() }
                    val saveManifest = try {
                        SaveZipBackupEngine.verifyBackupZip(file, cancel = saveCancel)
                    } catch (e: SaveKitException) {
                        throw mapSaveKitException(e)
                    }
                    val converted = convertSaveToolsManifest(file, saveManifest)
                    return InspectedArchive(converted, isSaveToolsZip = true)
                }

                // Validação estrutural completa do ZIP `.cdkbak`: sem duplicatas, sem colisões de caixa, sem caminhos fora de `payload/`.
                val seenExact = HashSet<String>()
                val caseMap = HashMap<String, String>()
                val filePathsLower = HashSet<String>()
                val payloadZipEntries = LinkedHashMap<String, ZipEntry>()
                var manifestZipEntry: ZipEntry? = null
                var declaredHeaderTotal = 0L

                val entriesEnum = zip.entries()
                while (entriesEnum.hasMoreElements()) {
                    cancel.throwIfCancelled()
                    val entry = entriesEnum.nextElement()
                    val rawName = entry.name
                    if (!seenExact.add(rawName)) {
                        throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "Duplicate ZIP entry: $rawName")
                    }
                    if (rawName == MANIFEST_ENTRY_NAME) {
                        if (entry.isDirectory) {
                            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Manifest is directory")
                        }
                        manifestZipEntry = entry
                        continue
                    }
                    if (!rawName.startsWith(PAYLOAD_PREFIX)) {
                        throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "Unexpected ZIP entry: $rawName")
                    }
                    val rel = rawName.removePrefix(PAYLOAD_PREFIX).removeSuffix("/")
                    if (rel.isEmpty()) continue
                    val segments = BackupPathSafety.validateRelativePath(rel, limits.maxDepth)

                    var prefix = ""
                    for (seg in segments) {
                        prefix = if (prefix.isEmpty()) seg else "$prefix/$seg"
                        val lower = prefix.lowercase(Locale.ROOT)
                        if (lower in filePathsLower) {
                            throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "File/directory collision: $rel")
                        }
                        val prevCase = caseMap[lower]
                        if (prevCase != null && prevCase != prefix) {
                            throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "Case collision: $rel")
                        }
                        if (prefix == rel && !entry.isDirectory) {
                            if (lower in caseMap) {
                                throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "Duplicate path collision: $rel")
                            }
                            filePathsLower += lower
                        }
                        caseMap[lower] = prefix
                    }

                    if (entry.isDirectory) {
                        if (entry.size > 0L) {
                            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Non-empty directory entry")
                        }
                        continue
                    }
                    if (entry.size > limits.maxFileBytes) {
                        throw BackupCenterException(BackupErrorCode.ZIP_BOMB, rel)
                    }
                    if (entry.size > 0L) {
                        if (entry.size > limits.maxTotalBytes - declaredHeaderTotal) {
                            throw BackupCenterException(BackupErrorCode.ZIP_BOMB, rel)
                        }
                        declaredHeaderTotal += entry.size
                    }
                    payloadZipEntries[rel] = entry
                }

                val mEntry = manifestZipEntry
                    ?: throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Missing $MANIFEST_ENTRY_NAME")
                val manifest = readAndValidateCdkbakManifest(
                    zip = zip,
                    manifestEntry = mEntry,
                    cancel = cancel,
                    allowEmptyEntries = allowEmptyEntries || payloadZipEntries.isEmpty(),
                )
                if (!allowEmptyEntries && !manifest.isPreRestoreRollback && manifest.entries.isEmpty()) {
                    throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Empty snapshot manifest")
                }

                val expectedStored = manifest.entries
                    .filter { it.storedInSnapshotId == manifest.snapshotId }
                    .associateBy { it.relativePath }
                if (expectedStored.size != manifest.storedFileCount || expectedStored.keys != payloadZipEntries.keys) {
                    throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Payload entries mismatch manifest")
                }

                var actualStreamedTotal = 0L
                for ((rel, zipEntry) in payloadZipEntries) {
                    cancel.throwIfCancelled()
                    val record = expectedStored.getValue(rel)
                    val remainingBudget = (limits.maxTotalBytes - actualStreamedTotal).coerceAtLeast(0L)
                    val entryMax = minOf(limits.maxFileBytes, remainingBudget)
                    val crc = CRC32()
                    val (count, sha) = CheckedInputStream(zip.getInputStream(zipEntry), crc).use { stream ->
                        BackupStorageGateway.copyWithCancel(stream, null, cancel, entryMax)
                    }
                    if (count != record.sizeBytes || sha != record.sha256) {
                        throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Integrity mismatch for $rel")
                    }
                    if (zipEntry.crc != -1L && crc.value != zipEntry.crc) {
                        throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "CRC32 mismatch for $rel")
                    }
                    actualStreamedTotal += count
                }
                if (actualStreamedTotal != manifest.storedPayloadBytes) {
                    throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Stored payload total mismatch")
                }

                return InspectedArchive(manifest, isSaveToolsZip = false)
            }
        } catch (e: BackupCenterException) {
            throw e
        } catch (e: ZipException) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, file.name, e)
        } catch (e: EOFException) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, file.name, e)
        } catch (e: IOException) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, file.name, e)
        }
    }

    private fun readAndValidateCdkbakManifest(
        zip: ZipFile,
        manifestEntry: ZipEntry,
        cancel: BackupCancellationToken,
        allowEmptyEntries: Boolean,
    ): BackupSnapshotManifest {
        if (manifestEntry.size > limits.maxManifestBytes) {
            throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Manifest too large")
        }
        val crc = CRC32()
        val manifestBytes = CheckedInputStream(zip.getInputStream(manifestEntry), crc).use { stream ->
            BackupStorageGateway.readLimitedBytes(stream, limits.maxManifestBytes, cancel)
        }
        if (manifestEntry.crc != -1L && crc.value != manifestEntry.crc) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Manifest CRC32 mismatch")
        }
        val manifest = try {
            json.decodeFromString(
                BackupSnapshotManifest.serializer(),
                manifestBytes.decodeToString(throwOnInvalidSequence = true),
            )
        } catch (e: Exception) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Malformed manifest JSON", e)
        }

        if (manifest.schemaVersion != BackupSnapshotManifest.CURRENT_SCHEMA_VERSION ||
            manifest.snapshotId.isBlank() ||
            manifest.fileCount != manifest.entries.size
        ) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Invalid manifest counters")
        }
        if (!allowEmptyEntries && !manifest.isPreRestoreRollback && manifest.entries.isEmpty()) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Snapshot has no entries")
        }

        val uniquePaths = HashSet<String>(manifest.entries.size)
        var sumLogical = 0L
        var sumStored = 0L
        var countStored = 0
        for (entry in manifest.entries) {
            BackupPathSafety.validateRelativePath(entry.relativePath, limits.maxDepth)
            if (BackupSecurityFilter.isProtectedSecretPath(entry.relativePath)) {
                throw BackupCenterException(
                    BackupErrorCode.CORRUPTED_ARCHIVE,
                    "Archive contains forbidden secret path",
                )
            }
            if (!uniquePaths.add(entry.relativePath.lowercase(Locale.ROOT))) {
                throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "Duplicate manifest path: ${entry.relativePath}")
            }
            if (entry.sizeBytes < 0L || entry.sizeBytes > limits.maxFileBytes || !isSha256Hex(entry.sha256)) {
                throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Invalid entry record: ${entry.relativePath}")
            }
            if (entry.sizeBytes > limits.maxTotalBytes - sumLogical) {
                throw BackupCenterException(BackupErrorCode.ZIP_BOMB, entry.relativePath)
            }
            sumLogical += entry.sizeBytes
            if (entry.storedInSnapshotId == manifest.snapshotId) {
                countStored++
                sumStored += entry.sizeBytes
            }
        }
        if (sumLogical != manifest.totalLogicalBytes ||
            countStored != manifest.storedFileCount ||
            sumStored != manifest.storedPayloadBytes
        ) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Manifest byte totals do not match entries")
        }
        if (manifest.mode == BackupMode.INCREMENTAL &&
            (manifest.baseSnapshotId.isNullOrBlank() || manifest.parentSnapshotId.isNullOrBlank())
        ) {
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Incremental manifest missing base/parent")
        }
        return manifest
    }

    private fun convertSaveToolsManifest(
        file: File,
        saveManifest: dev.celldroid.save.SaveBackupManifest,
    ): BackupSnapshotManifest {
        val fileHashPrefix = BackupStorageGateway.sha256File(file).take(12)
        val snapId = "savetools-${slugify(saveManifest.slotName).ifEmpty { "slot" }}-$fileHashPrefix"
        val entries = saveManifest.files.map { item ->
            BackupPathSafety.validateRelativePath(item.relativePath, limits.maxDepth)
            if (BackupSecurityFilter.isProtectedSecretPath(item.relativePath)) {
                throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Protected path inside ZIP")
            }
            BackupEntryRecord(
                relativePath = item.relativePath,
                sizeBytes = item.sizeBytes,
                sha256 = item.sha256.lowercase(Locale.ROOT),
                mtimeEpochMs = item.mtimeEpochMs,
                changeKind = BackupChangeKind.ADDED,
                storedInSnapshotId = snapId,
            )
        }
        return BackupSnapshotManifest(
            schemaVersion = BackupSnapshotManifest.CURRENT_SCHEMA_VERSION,
            snapshotId = snapId,
            profileId = "savetools-import",
            profileName = saveManifest.slotName.ifBlank { file.nameWithoutExtension },
            profileKind = BackupProfileKind.SAVES,
            mode = BackupMode.FULL,
            createdAtEpochMs = saveManifest.createdAtEpochSec * 1_000L,
            requiredSnapshotIds = listOf(snapId),
            fileCount = entries.size,
            storedFileCount = entries.size,
            totalLogicalBytes = saveManifest.totalBytes,
            storedPayloadBytes = saveManifest.totalBytes,
            entries = entries,
        )
    }

    private fun extractSingleVerifiedEntryFromArchive(
        archiveFile: File,
        isSaveToolsZip: Boolean,
        record: BackupEntryRecord,
        outputFile: File,
        cancel: BackupCancellationToken,
    ) {
        val entryName = (if (isSaveToolsZip) SAVE_TOOLS_FILES_PREFIX else PAYLOAD_PREFIX) + record.relativePath
        try {
            ZipFile(archiveFile).use { zip ->
                val zipEntry = zip.getEntry(entryName)
                    ?: throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Missing payload: ${record.relativePath}")
                val crc = CRC32()
                Files.newOutputStream(outputFile.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { out ->
                    val (count, sha) = CheckedInputStream(zip.getInputStream(zipEntry), crc).use { input ->
                        BackupStorageGateway.copyWithCancel(input, out, cancel, limits.maxFileBytes)
                    }
                    if (count != record.sizeBytes || sha != record.sha256) {
                        throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "Corrupted payload: ${record.relativePath}")
                    }
                    if (zipEntry.crc != -1L && crc.value != zipEntry.crc) {
                        throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, "CRC32 mismatch: ${record.relativePath}")
                    }
                }
            }
        } catch (e: BackupCenterException) {
            runCatching { Files.deleteIfExists(outputFile.toPath()) }
            throw e
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(outputFile.toPath()) }
            throw BackupCenterException(BackupErrorCode.CORRUPTED_ARCHIVE, record.relativePath, e)
        }
    }

    private fun createVerifiedPreRestoreRollback(
        profileId: String,
        targetPathOrUri: String,
        restoredSnapshotId: String,
        existingEntries: List<SourceTreeEntry>,
        cancel: BackupCancellationToken,
    ): RollbackPointRecord {
        val now = clock()
        val rollbackId = "rb-${TIMESTAMP_FMT.format(Instant.ofEpochMilli(now))}-${shortUuid()}"
        val rollbackFile = File(rollbacksDir, "$rollbackId.cdkbak")
        val records = ArrayList<BackupEntryRecord>(existingEntries.size)
        var totalBytes = 0L

        try {
            Files.newOutputStream(rollbackFile.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { rawOut ->
                ZipOutputStream(rawOut.buffered(), Charsets.UTF_8).use { zip ->
                    for (entry in existingEntries) {
                        cancel.throwIfCancelled()
                        zip.setLevel(if (entry.sizeBytes <= (16L shl 20)) 6 else 3)
                        zip.putNextEntry(
                            ZipEntry(PAYLOAD_PREFIX + entry.relativePath).apply {
                                if (entry.mtimeEpochMs > 0L) time = entry.mtimeEpochMs
                            },
                        )
                        val (sz, sha) = entry.openStream().use { input ->
                            BackupStorageGateway.copyWithCancel(input, zip, cancel, limits.maxFileBytes)
                        }
                        zip.closeEntry()
                        totalBytes += sz
                        records += BackupEntryRecord(
                            relativePath = entry.relativePath,
                            sizeBytes = sz,
                            sha256 = sha,
                            mtimeEpochMs = entry.mtimeEpochMs,
                            changeKind = BackupChangeKind.ADDED,
                            storedInSnapshotId = rollbackId,
                        )
                    }
                    val manifest = BackupSnapshotManifest(
                        schemaVersion = BackupSnapshotManifest.CURRENT_SCHEMA_VERSION,
                        snapshotId = rollbackId,
                        profileId = profileId,
                        profileName = "Rollback",
                        profileKind = BackupProfileKind.FOLDERS,
                        mode = BackupMode.FULL,
                        createdAtEpochMs = now,
                        requiredSnapshotIds = listOf(rollbackId),
                        fileCount = records.size,
                        storedFileCount = records.size,
                        totalLogicalBytes = totalBytes,
                        storedPayloadBytes = totalBytes,
                        entries = records,
                        isPreRestoreRollback = true,
                        restoredFromSnapshotId = restoredSnapshotId,
                    )
                    val manifestBytes = json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
                    zip.putNextEntry(ZipEntry(MANIFEST_ENTRY_NAME).apply { time = now })
                    zip.write(manifestBytes)
                    zip.closeEntry()
                }
            }

            verifySingleCdkbakArchive(rollbackFile, cancel, allowEmptyEntries = true)
            val archiveSha = BackupStorageGateway.sha256File(rollbackFile, cancel)
            return RollbackPointRecord(
                rollbackId = rollbackId,
                profileId = profileId,
                targetPathOrUri = targetPathOrUri,
                createdAtEpochMs = now,
                restoredSnapshotId = restoredSnapshotId,
                archivePath = rollbackFile.absolutePath,
                archiveSha256 = archiveSha,
                archiveSizeBytes = rollbackFile.length(),
                fileCount = records.size,
                totalBytes = totalBytes,
            )
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(rollbackFile.toPath()) }
            throw t
        }
    }

    private fun recoverTargetFromRollbackArchive(
        rollback: RollbackPointRecord,
        newlyCreatedPaths: List<String>,
    ) {
        val noCancel = BackupCancellationToken.NONE
        val recoveryStage = File(stagingDir, "recover-${UUID.randomUUID()}")
        try {
            Files.createDirectories(recoveryStage.toPath())
            for (addedPath in newlyCreatedPaths.asReversed()) {
                runCatching { storage.deleteTargetFile(rollback.targetPathOrUri, addedPath, noCancel) }
            }
            val rollbackFile = File(rollback.archivePath)
            if (!rollbackFile.isFile) return
            val manifest = verifySingleCdkbakArchive(rollbackFile, noCancel, allowEmptyEntries = true)
            manifest.entries.forEachIndexed { idx, record ->
                val tmp = File(recoveryStage, "rec-$idx.bin")
                extractSingleVerifiedEntryFromArchive(rollbackFile, isSaveToolsZip = false, record, tmp, noCancel)
                storage.writeRestoredFile(
                    targetRootUriOrPath = rollback.targetPathOrUri,
                    relativePath = record.relativePath,
                    stagedFile = tmp,
                    mtimeEpochMs = record.mtimeEpochMs,
                    cancel = noCancel,
                )
            }
        } finally {
            deleteRecursivelyQuiet(recoveryStage)
        }
    }

    private fun verifyTargetMatchesRestoredEntries(
        targetPathOrUri: String,
        expectedEntries: List<BackupEntryRecord>,
        cancel: BackupCancellationToken,
    ) {
        if (expectedEntries.isEmpty()) return
        val currentTarget = storage.listExistingTargetFiles(targetPathOrUri, limits, cancel)
            .associateBy { it.relativePath }
        for (expected in expectedEntries) {
            cancel.throwIfCancelled()
            val found = currentTarget[expected.relativePath]
                ?: throw BackupCenterException(BackupErrorCode.IO_ERROR, "Missing restored file: ${expected.relativePath}")
            val (sz, sha) = found.openStream().use { input ->
                BackupStorageGateway.copyWithCancel(input, null, cancel, limits.maxFileBytes)
            }
            if (sz != expected.sizeBytes || sha != expected.sha256) {
                throw BackupCenterException(BackupErrorCode.IO_ERROR, "Post-restore hash mismatch: ${expected.relativePath}")
            }
        }
    }

    private fun computeRestorePlanDigest(
        snapshotId: String,
        targetPathOrUri: String,
        selectedPaths: Set<String>,
        deleteExtraneous: Boolean,
        snapshotEntries: List<BackupEntryRecord>,
        existingTargetHashes: Map<String, Pair<Long, String>>,
    ): String {
        val canonical = buildString {
            append("snap=").append(snapshotId).append('\n')
            append("target=").append(targetPathOrUri).append('\n')
            append("delete=").append(deleteExtraneous).append('\n')
            append("selected=").append(selectedPaths.sorted().joinToString(",")).append('\n')
            for (e in snapshotEntries.sortedBy { it.relativePath }) {
                append("S:").append(e.relativePath).append(':').append(e.sizeBytes).append(':').append(e.sha256).append('\n')
            }
            for ((path, pair) in existingTargetHashes.entries.sortedBy { it.key }) {
                append("T:").append(path).append(':').append(pair.first).append(':').append(pair.second).append('\n')
            }
        }
        return BackupStorageGateway.sha256Hex(canonical.toByteArray(Charsets.UTF_8))
    }

    private fun updateVerificationStatus(snapshotId: String, epochMs: Long, ok: Boolean) = synchronized(stateLock) {
        val current = readStateLocked()
        val updated = current.snapshots.map { snap ->
            if (snap.snapshotId == snapshotId) {
                snap.copy(lastVerifiedAtEpochMs = epochMs, lastVerificationOk = ok)
            } else {
                snap
            }
        }
        writeStateLocked(current.copy(snapshots = updated))
    }

    private fun syncProtectedArchiveReadOnlyFlags(snapshots: List<BackupHistoryRecord>) {
        for (snap in snapshots) {
            val isProtected = isSnapshotProtectedBase(snap.snapshotId, snapshots)
            storage.setLocalArchiveReadOnly(snap.archivePathOrUri, readOnly = isProtected)
        }
    }

    private fun archiveStillExists(archivePathOrUri: String): Boolean {
        if (BackupPathSafety.isContentUri(archivePathOrUri)) return true
        val f = runCatching { BackupPathSafety.requireSafeLocalRoot(archivePathOrUri, mustExist = false) }.getOrNull()
            ?: return false
        return Files.exists(f.toPath(), NOFOLLOW_LINKS)
    }

    private fun inferParentDirectoryOrNull(archivePathOrUri: String): String? {
        if (BackupPathSafety.isContentUri(archivePathOrUri)) return null
        val file = runCatching { BackupPathSafety.toLocalFileUnchecked(archivePathOrUri) }.getOrNull() ?: return null
        return file.parentFile?.takeIf { it.isDirectory }?.absolutePath
    }

    private fun readStateLocked(): BackupCenterPersistentState {
        if (!stateFile.isFile) return BackupCenterPersistentState()
        return runCatching {
            val raw = stateFile.readText(Charsets.UTF_8)
            json.decodeFromString(BackupCenterPersistentState.serializer(), raw)
        }.getOrDefault(BackupCenterPersistentState())
    }

    private fun writeStateLocked(next: BackupCenterPersistentState) {
        Files.createDirectories(workDir.toPath())
        val tmp = File(workDir, ".$STATE_FILE_NAME.${UUID.randomUUID()}.tmp")
        try {
            val encoded = json.encodeToString(BackupCenterPersistentState.serializer(), next)
            Files.write(tmp.toPath(), encoded.toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE)
            try {
                Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    private fun mapSaveKitException(e: SaveKitException): BackupCenterException {
        val mapped = when (e.code) {
            SaveErrorCode.ZIP_SLIP, SaveErrorCode.PATH_TRAVERSAL -> BackupErrorCode.ZIP_SLIP
            SaveErrorCode.ZIP_BOMB, SaveErrorCode.SIZE_LIMIT_EXCEEDED -> BackupErrorCode.ZIP_BOMB
            SaveErrorCode.SYMLINK_REJECTED -> BackupErrorCode.SYMLINK_REJECTED
            SaveErrorCode.CANCELLED -> BackupErrorCode.CANCELLED
            else -> BackupErrorCode.CORRUPTED_ARCHIVE
        }
        return BackupCenterException(mapped, e.code.name, e)
    }

    private fun deleteRecursivelyQuiet(root: File) {
        if (!root.exists()) return
        runCatching {
            Files.walk(root.toPath()).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p ->
                    runCatching { Files.deleteIfExists(p) }
                }
            }
        }
    }

    companion object {
        const val MANIFEST_ENTRY_NAME = "backup-manifest.json"
        const val PAYLOAD_PREFIX = "payload/"
        private const val SAVE_TOOLS_MANIFEST_ENTRY = "manifest.json"
        private const val SAVE_TOOLS_FILES_PREFIX = "files/"
        private const val STATE_FILE_NAME = "backup-center-state.json"
        private const val MAX_RETAINED_ROLLBACKS = 10

        private val TIMESTAMP_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC)

        private fun generateSnapshotId(epochMs: Long): String =
            "snap-${TIMESTAMP_FMT.format(Instant.ofEpochMilli(epochMs))}-${shortUuid()}"

        private fun shortUuid(): String =
            UUID.randomUUID().toString().replace("-", "").take(8).lowercase(Locale.ROOT)

        private fun slugify(raw: String): String = buildString {
            var prevDash = false
            for (ch in raw.trim().lowercase(Locale.ROOT)) {
                when {
                    ch in 'a'..'z' || ch in '0'..'9' -> {
                        append(ch)
                        prevDash = false
                    }
                    !prevDash && isNotEmpty() -> {
                        append('-')
                        prevDash = true
                    }
                }
                if (length >= 28) break
            }
        }.trim('-')

        private fun isValidSlugId(value: String): Boolean =
            value.length in 3..48 && value.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

        private fun isSha256Hex(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
    }
}
