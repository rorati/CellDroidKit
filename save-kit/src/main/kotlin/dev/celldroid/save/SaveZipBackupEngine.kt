package dev.celldroid.save

import java.io.*
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.zip.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import dev.celldroid.save.SaveErrorCode.*

data class SaveBackupMetadata(val platform: SavePlatform, val titleId: String, val slotName: String)
@Serializable data class SaveManifestEntry(
    val relativePath: String, val sizeBytes: Long, val sha256: String, val mtimeEpochMs: Long
)
@Serializable data class SaveBackupManifest(
    val schemaVersion: Int, val platform: SavePlatform, val titleId: String, val slotName: String,
    val createdAtEpochSec: Long, val fileCount: Int, val totalBytes: Long, val files: List<SaveManifestEntry>
)
data class SaveZipLimits(
    val maxEntries: Int = 4096, val maxDepth: Int = 32,
    val maxFileBytes: Long = 512L shl 20, val maxTotalBytes: Long = 2L shl 30
)

internal fun <T> createNew(file: File, block: (OutputStream) -> T): T {
    val path = SavePathSafety.checked(file)
    var key: Any? = null
    try {
        return Files.newOutputStream(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { output ->
            key = SaveFileIdentity.read(file).fileKey
            val result = block(output)
            checkSave(key == SaveFileIdentity.read(file).fileKey, FILE_IDENTITY_MISMATCH)
            result
        }
    } catch (e: Exception) {
        runCatching {
            if (key != null && SaveFileIdentity.read(file).fileKey == key) Files.delete(path)
        }
        throw e
    }
}

object SaveZipBackupEngine {
    private const val MANIFEST = "manifest.json"
    private const val MAX_JSON = 4 shl 20
    private const val PREFIX = "files/"

    private class Paths(private val limits: SaveZipLimits) {
        private val names = mutableMapOf<String, String>()
        private val files = mutableSetOf<String>()
        private val explicit = mutableSetOf<String>()

        fun add(name: String, directory: Boolean) {
            try {
                SavePathSafety.validateRelative(name)
            } catch (_: SaveKitException) {
                throw SaveKitException(ZIP_SLIP)
            }
            checkSave(name.length <= 1024 && name.count { it == '/' } < limits.maxDepth, ZIP_BOMB)
            checkSave(explicit.add(name), ZIP_SLIP)
            checkSave(explicit.size <= limits.maxEntries, ZIP_BOMB)
            var path = ""
            for (part in name.split('/')) {
                path = if (path.isEmpty()) part else "$path/$part"
                val k = path.lowercase()
                checkSave(k !in files && (names[k] == null || names[k] == path), ZIP_SLIP)
                if (path == name && !directory) {
                    checkSave(k !in names, ZIP_SLIP)
                    files.add(k)
                }
                names[k] = path
            }
        }
    }

    private fun transfer(input: InputStream, output: OutputStream?, expected: Long,
                         cancel: SaveCancellationToken, progress: (Long) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var count = 0L
        while (true) {
            cancel.check()
            val n = input.read(buffer)
            if (n < 0) break
            count += n
            checkSave(count <= expected, ZIP_BOMB)
            digest.update(buffer, 0, n)
            output?.write(buffer, 0, n)
            progress(count)
        }
        checkSave(count == expected, INTEGRITY_FAILED)
        return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    fun createBackupZip(sourceDir: File, zipFile: File, metadata: SaveBackupMetadata,
                        limits: SaveZipLimits = SaveZipLimits(),
                        progress: SaveProgressListener? = null,
                        cancel: SaveCancellationToken = SaveCancellationToken { false }): SaveBackupManifest = io {
        val root = SavePathSafety.checked(sourceDir)
        checkSave(Files.isDirectory(root, NOFOLLOW_LINKS) && !SavePathSafety.checked(zipFile).startsWith(root), INVALID_INPUT)
        val paths = Paths(limits)
        val sources = linkedMapOf<String, SaveFileIdentity?>()
        var total = 0L
        Files.walk(root).use { stream ->
            stream.iterator().forEach { p ->
                cancel.check()
                if (p != root) {
                    val name = root.relativize(p).joinToString("/")
                    checkSave(!Files.isSymbolicLink(p), SYMLINK_REJECTED)
                    val directory = Files.isDirectory(p, NOFOLLOW_LINKS)
                    paths.add(name, directory)
                    sources[name] = if (directory) null else SaveFileIdentity.read(p.toFile()).also {
                        checkSave(it.sizeBytes <= limits.maxFileBytes && it.sizeBytes <= limits.maxTotalBytes - total, ZIP_BOMB)
                        total += it.sizeBytes
                    }
                }
            }
        }
        createNew(zipFile) { out ->
            ZipOutputStream(out.buffered()).use { zip ->
                val entries = mutableListOf<SaveManifestEntry>()
                var done = 0L
                for ((name, identity) in sources) {
                    cancel.check()
                    if (identity == null) {
                        zip.putNextEntry(ZipEntry("$PREFIX$name/"))
                        zip.closeEntry()
                        continue
                    }
                    val file = SavePathSafety.resolve(sourceDir, name)
                    zip.setLevel(if (identity.sizeBytes <= (16L shl 20)) 6 else 3)
                    zip.putNextEntry(ZipEntry(PREFIX + name).apply { time = identity.mtimeEpochMs })
                    val hash = Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
                        transfer(input, zip, identity.sizeBytes, cancel) { progress?.onProgress(done + it, total) }
                    }
                    zip.closeEntry()
                    checkSave(identity == SaveFileIdentity.read(file), FILE_IDENTITY_MISMATCH)
                    done += identity.sizeBytes
                    entries.add(SaveManifestEntry(name, identity.sizeBytes, hash, identity.mtimeEpochMs))
                }
                val manifest = SaveBackupManifest(1, metadata.platform, metadata.titleId, metadata.slotName,
                    System.currentTimeMillis() / 1000, entries.size, total, entries)
                val json = Json.encodeToString(manifest).toByteArray()
                checkSave(json.size <= MAX_JSON, SIZE_LIMIT_EXCEEDED)
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(json)
                zip.closeEntry()
                manifest
            }
        }
    }

    fun inspectBackupZip(zipFile: File, limits: SaveZipLimits = SaveZipLimits()) =
        read(zipFile, limits, null, false, null, SaveCancellationToken { false })

    fun verifyBackupZip(zipFile: File, limits: SaveZipLimits = SaveZipLimits(),
                        progress: SaveProgressListener? = null,
                        cancel: SaveCancellationToken = SaveCancellationToken { false }) =
        read(zipFile, limits, null, true, progress, cancel)

    fun extractBackupZip(zipFile: File, destDir: File, limits: SaveZipLimits = SaveZipLimits(),
                         progress: SaveProgressListener? = null,
                         cancel: SaveCancellationToken = SaveCancellationToken { false }) =
        read(zipFile, limits, destDir, true, progress, cancel)

    private fun read(file: File, limits: SaveZipLimits, dest: File?, verify: Boolean,
                     progress: SaveProgressListener?, cancel: SaveCancellationToken): SaveBackupManifest = io {
        cancel.check()
        val identity = SaveFileIdentity.read(file)
        ZipFile(file).use { zip ->
            checkSave(zip.size().toLong() <= limits.maxEntries.toLong() + 1, ZIP_BOMB)
            val paths = Paths(limits)
            val entries = linkedMapOf<String, ZipEntry>()
            var manifestEntry: ZipEntry? = null
            var total = 0L
            for (entry in zip.entries()) {
                cancel.check()
                if (entry.name == MANIFEST) {
                    checkSave(manifestEntry == null, ZIP_SLIP)
                    manifestEntry = entry
                    continue
                }
                checkSave(entry.name.startsWith(PREFIX), ZIP_SLIP)
                val name = entry.name.removePrefix(PREFIX).removeSuffix("/")
                paths.add(name, entry.isDirectory)
                checkSave(entry.size in 0..limits.maxFileBytes && entry.size <= limits.maxTotalBytes - total, ZIP_BOMB)
                checkSave(!entry.isDirectory || entry.size == 0L)
                total += entry.size
                entries[name] = entry
            }
            val header = manifestEntry ?: throw SaveKitException(INVALID_FORMAT)
            checkSave(header.size in 0L..MAX_JSON.toLong(), ZIP_BOMB)
            val json = ByteArray(header.size.toInt())
            DataInputStream(zip.getInputStream(header)).use {
                it.readFully(json)
                checkSave(it.read() == -1, ZIP_BOMB)
            }
            checkSave(CRC32().apply { update(json) }.value == header.crc, INTEGRITY_FAILED)
            val manifest = Json.decodeFromString<SaveBackupManifest>(json.decodeToString(throwOnInvalidSequence = true))
            val records = manifest.files.associateBy { it.relativePath }
            checkSave(manifest.schemaVersion == 1 && manifest.totalBytes == total &&
                manifest.fileCount == manifest.files.size && records.size == manifest.fileCount &&
                records.size == entries.values.count { !it.isDirectory })
            for ((name, entry) in entries) {
                if (!entry.isDirectory) checkSave(records[name]?.sizeBytes == entry.size, INTEGRITY_FAILED)
            }
            if (dest != null) Files.createDirectories(SavePathSafety.checked(dest))
            var done = 0L
            if (verify) for ((name, entry) in entries) {
                cancel.check()
                val target = dest?.let { SavePathSafety.resolve(it, name) }
                if (entry.isDirectory) {
                    if (target != null) Files.createDirectories(target.toPath())
                    continue
                }
                val record = records.getValue(name)
                fun copy(output: OutputStream?) {
                    val crc = CRC32()
                    val hash = CheckedInputStream(zip.getInputStream(entry), crc).use { input ->
                        transfer(input, output, entry.size, cancel) { progress?.onProgress(done + it, total) }
                    }
                    checkSave(crc.value == entry.crc && hash == record.sha256, INTEGRITY_FAILED)
                }
                if (target == null) copy(null) else {
                    Files.createDirectories(target.parentFile.toPath())
                    createNew(target) {
                        val original = SaveFileIdentity.read(target)
                        copy(it)
                        checkSave(original.fileKey == SaveFileIdentity.read(target).fileKey, FILE_IDENTITY_MISMATCH)
                        Files.getFileAttributeView(target.toPath(), java.nio.file.attribute.BasicFileAttributeView::class.java,
                            NOFOLLOW_LINKS).setTimes(FileTime.fromMillis(record.mtimeEpochMs), null, null)
                    }
                }
                done += entry.size
            }
            checkSave(identity == SaveFileIdentity.read(file), FILE_IDENTITY_MISMATCH)
            manifest
        }
    }
}
