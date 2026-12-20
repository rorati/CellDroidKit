package dev.celldroid.save

import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class SaveZipBackupEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engine = SaveZipBackupEngine
    private val metadata = SaveBackupMetadata(SavePlatform.CLASSIC_1, "TEST", "slot")

    @Test fun sparseRoundTripAndLimits() {
        val root = temp.newFolder()
        val source = root.resolve("card")
        RandomAccessFile(source, "rw").use { it.setLength(64L shl 20) }
        root.resolve("empty").mkdir()
        val archive = temp.root.resolve("backup.zip")
        val manifest = engine.createBackupZip(root, archive, metadata)
        assertEquals(manifest, engine.verifyBackupZip(archive))
        val dest = temp.newFolder()
        assertEquals(manifest, engine.extractBackupZip(archive, dest))
        assertEquals(-1L, Files.mismatch(source.toPath(), dest.resolve("card").toPath()))
        assertTrue(dest.resolve("empty").isDirectory)
        val failure = assertThrows(SaveKitException::class.java) {
            engine.extractBackupZip(archive, temp.newFolder(), SaveZipLimits(maxTotalBytes = 1024))
        }
        assertEquals(SaveErrorCode.ZIP_BOMB, failure.code)
    }

    @Test fun rejectsUnsafeNames() {
        for (names in listOf(listOf("../file"), listOf("/abs"), listOf("a\\b"),
            listOf("a", "A"), listOf("a/b", "a"), listOf("a", "a/b"))) {
            val file = temp.newFile()
            ZipOutputStream(file.outputStream()).use { out ->
                names.forEach { out.putNextEntry(ZipEntry("files/$it")); out.closeEntry() }
            }
            assertEquals(SaveErrorCode.ZIP_SLIP, assertThrows(SaveKitException::class.java) {
                engine.inspectBackupZip(file)
            }.code)
        }
    }

    @Test fun preservesExternalFiles() {
        val root = temp.newFolder()
        root.resolve("file").writeBytes(ByteArray(128000))
        val archive = temp.newFile()
        archive.writeText("external")
        assertThrows(SaveKitException::class.java) { engine.createBackupZip(root, archive, metadata) }
        assertEquals("external", archive.readText())
        val target = temp.root.resolve("new.zip")
        var cancelled = false
        val error = assertThrows(SaveKitException::class.java) {
            engine.createBackupZip(root, target, metadata, progress = SaveProgressListener { _, _ ->
                Files.move(target.toPath(), temp.root.resolve("moved").toPath())
                target.writeText("replacement")
                cancelled = true
            }, cancel = SaveCancellationToken { cancelled })
        }
        assertEquals(SaveErrorCode.CANCELLED, error.code)
        assertEquals("replacement", target.readText())
    }
}
