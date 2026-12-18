package dev.celldroid.core.io

import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.service.PkgPathTraversalException
import dev.celldroid.core.service.PkgPaths
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Collections

/** Canal de escrita aberto para um arquivo extraído (local ou SAF). */
interface ExtractionFileHandle : Closeable {
    fun write(buffer: ByteBuffer): Int

    fun writeFully(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            write(buffer)
        }
    }
}

/**
 * Destino abstrato de extração de pacotes PKG ou imagens ISO, desacoplado de `java.io.File`
 * para suportar volumes USB OTG / FAT32 via Storage Access Framework.
 */
interface ExtractionTarget {
    val isSharedStorage: Boolean

    /** Valida todos os caminhos antes de escrever qualquer byte. */
    fun prepare(items: List<Pair<String, Boolean>>, includeManifest: Boolean)

    fun ensureDirectory(relativePath: String)

    fun openFile(relativePath: String, expectedSize: Long): ExtractionFileHandle

    fun writeManifest(json: String)

    fun cleanupPartial()
}

private class FileExtractionHandle(private val fos: FileOutputStream) : ExtractionFileHandle {
    private val channel: FileChannel = fos.channel

    override fun write(buffer: ByteBuffer): Int = channel.write(buffer)

    override fun close() {
        fos.close()
    }
}

/** Implementação padrão sobre diretório local em `File`. */
class DirectoryExtractionTarget(
    val rootDir: File,
    override val isSharedStorage: Boolean = false,
) : ExtractionTarget {
    private val canonicalBase: File = rootDir.canonicalFile
    private val paths = PkgPaths.ExtractionPaths(canonicalBase)
    private val ensuredDirs = HashSet<File>().apply { add(canonicalBase) }
    private val dirLock = Any()

    val createdFiles: MutableList<File> = Collections.synchronizedList(ArrayList())
    val createdDirectories: MutableList<File> = Collections.synchronizedList(ArrayList())
    @Volatile
    var manifestFile: File? = null
        private set

    override fun prepare(items: List<Pair<String, Boolean>>, includeManifest: Boolean) {
        for ((relPath, isDir) in items) {
            paths.resolve(relPath, isDir)
        }
        if (includeManifest) {
            paths.resolve(RepackManifest.FILE_NAME, false)
        }
    }

    override fun ensureDirectory(relativePath: String) {
        val clean = relativePath.trim('/')
        if (clean.isEmpty()) return
        val dir = paths.resolve(clean, true)
        mkdirsTracked(dir)
    }

    override fun openFile(relativePath: String, expectedSize: Long): ExtractionFileHandle {
        val file = paths.resolve(relativePath, false)
        file.parentFile?.let { mkdirsTracked(it) }
        createdFiles += file
        return FileExtractionHandle(FileOutputStream(file))
    }

    override fun writeManifest(json: String) {
        val target = paths.resolve(RepackManifest.FILE_NAME, false)
        target.parentFile?.let { mkdirsTracked(it) }
        target.writeText(json, Charsets.UTF_8)
        manifestFile = target
        createdFiles += target
    }

    override fun cleanupPartial() {
        synchronized(createdFiles) {
            createdFiles.distinct().forEach { runCatching { it.delete() } }
        }
        synchronized(createdDirectories) {
            createdDirectories.asReversed().forEach { d ->
                runCatching {
                    if (d.isDirectory && d.list()?.isEmpty() == true) d.delete()
                }
            }
        }
    }

    private fun mkdirsTracked(dir: File) {
        synchronized(dirLock) {
            if (dir in ensuredDirs) return
            val chain = ArrayList<File>()
            var cur = dir
            while (cur !in ensuredDirs) {
                chain += cur
                cur = cur.parentFile ?: throw PkgPathTraversalException("Pasta fora do destino")
            }
            for (d in chain.asReversed()) {
                if (d.mkdir()) {
                    createdDirectories += d
                } else {
                    paths.checkExisting(d.toPath())
                    if (!d.isDirectory) throw IOException("Não foi possível criar a pasta ${d.name}")
                }
                ensuredDirs += d
            }
        }
    }
}
