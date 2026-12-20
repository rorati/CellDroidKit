package dev.celldroid.save

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.*
import java.nio.file.StandardOpenOption.*
import java.util.UUID
import kotlinx.serialization.*
import kotlinx.serialization.json.Json

@Serializable
data class SaveTransaction(
    val id: String = UUID.randomUUID().toString(),
    val kind: String,
    val phase: String = "STARTED",
    val targetIdentifier: String,
    val backupZipPath: String? = null,
    val stagingPath: String? = null,
    val backupRemotePath: String? = null,
    val createdAtEpochSec: Long = System.currentTimeMillis() / 1000,
    val updatedAtEpochSec: Long = createdAtEpochSec,
    val errorCode: SaveErrorCode? = null
)

data class JournalPendingReport(
    val pending: List<SaveTransaction>,
    val corruptedIds: List<String>,
)

class SaveTransactionJournal(private val directory: File) {
    private val root = io { Files.createDirectories(SavePathSafety.checked(directory)) }
    private val codec = Json { encodeDefaults = true }

    private fun path(id: String): Path {
        checkSave(id.length in 1..128 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' },
            SaveErrorCode.INVALID_INPUT)
        return SavePathSafety.resolve(directory, "$id.json").toPath()
    }

    private fun sync() {
        // Alguns provedores permitem sincronizar arquivos, mas recusam diretórios.
        try {
            FileChannel.open(root, READ, NOFOLLOW_LINKS).use { it.force(true) }
        } catch (_: UnsupportedOperationException) {
            return
        } catch (_: AccessDeniedException) {
            return
        } catch (_: java.io.IOException) {
            return
        }
    }

    private fun load(id: String): SaveTransaction {
        val target = path(id)
        return try {
            readRecord(target, id)
        } catch (failure: Exception) {
            val backup = root.resolve("$id.json.bak")
            if (!Files.isRegularFile(backup, NOFOLLOW_LINKS)) throw failure
            readRecord(backup, id)
        }
    }

    private fun readRecord(file: Path, id: String): SaveTransaction {
        FileChannel.open(file, READ, NOFOLLOW_LINKS).use { channel ->
            checkSave(channel.size() in 1L..65536L, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            val buffer = ByteBuffer.allocate(channel.size().toInt())
            while (buffer.hasRemaining()) checkSave(channel.read(buffer) > 0)
            return codec.decodeFromString<SaveTransaction>(buffer.array().decodeToString()).also {
                checkSave(it.id == id, SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        }
    }

    private fun store(record: SaveTransaction, replace: Boolean): SaveTransaction {
        val target = path(record.id)
        val bytes = codec.encodeToString(record).toByteArray()
        checkSave(bytes.size <= 65536, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val temp = root.resolve(".${UUID.randomUUID()}.tmp")
        val backup = root.resolve("${record.id}.json.bak")
        try {
            FileChannel.open(temp, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            if (replace) {
                try {
                    Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    // Não sobrescrever uma cópia válida com um registro corrompido.
                    if (Files.exists(target, NOFOLLOW_LINKS) &&
                        runCatching { readRecord(target, record.id) }.isSuccess) {
                        Files.move(target, backup, REPLACE_EXISTING)
                        sync()
                    }
                    Files.move(temp, target, REPLACE_EXISTING)
                }
                sync()
                Files.deleteIfExists(backup)
            } else {
                if (Files.exists(backup, NOFOLLOW_LINKS)) throw FileAlreadyExistsException(backup.toString())
                try {
                    Files.createLink(target, temp)
                } catch (e: Exception) {
                    if (e !is java.io.IOException && e !is UnsupportedOperationException && e !is SecurityException) throw e
                    if (!Files.notExists(target, NOFOLLOW_LINKS)) throw FileAlreadyExistsException(target.toString())
                    Files.move(temp, target)
                }
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        sync()
        return record
    }

    @Synchronized fun create(record: SaveTransaction) = io { store(record, false) }

    @Synchronized fun listPendingReport(): JournalPendingReport = io {
        val pending = mutableListOf<SaveTransaction>()
        val corrupted = mutableListOf<String>()
        val ids = Files.newDirectoryStream(root).use { stream ->
            stream.mapNotNull {
                val name = it.fileName.toString()
                when {
                    name.endsWith(".json.bak") -> name.removeSuffix(".json.bak")
                    name.endsWith(".json") -> name.removeSuffix(".json")
                    else -> null
                }
            }.toSortedSet()
        }
        for (id in ids) {
            try {
                val record = load(id)
                if (record.phase != "COMPLETED") pending += record
            } catch (e: Exception) {
                if (e !is SaveKitException && e !is IllegalArgumentException && e !is java.io.IOException) throw e
                corrupted += id
            }
        }
        JournalPendingReport(pending.sortedBy { it.createdAtEpochSec }, corrupted)
    }

    @Synchronized fun listPending(): List<SaveTransaction> = listPendingReport().pending

    @Synchronized fun markPhase(id: String, phase: String, errorCode: SaveErrorCode? = null) = io {
        val previous = load(id)
        store(previous.copy(phase = phase, updatedAtEpochSec = System.currentTimeMillis() / 1000,
            errorCode = errorCode), true)
    }

    fun complete(id: String) = markPhase(id, "COMPLETED")

    @Synchronized fun discard(id: String) = io {
        val target = path(id)
        Files.deleteIfExists(root.resolve("$id.json.bak"))
        Files.deleteIfExists(target)
        sync()
    }
}
