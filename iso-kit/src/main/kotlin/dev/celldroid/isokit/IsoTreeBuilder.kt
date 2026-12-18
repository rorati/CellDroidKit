package dev.celldroid.isokit

import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.sfo.SfoParser
import java.io.File
import java.io.IOException
import java.util.IdentityHashMap

sealed class IsoTreeInput {
    abstract val isoPath: String

    data class Directory(override val isoPath: String) : IsoTreeInput()

    data class FromFile(override val isoPath: String, val file: File) : IsoTreeInput()

    class FromBytes(override val isoPath: String, val bytes: ByteArray) : IsoTreeInput() {
        override fun equals(other: Any?): Boolean =
            this === other || (other is FromBytes && isoPath == other.isoPath && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = isoPath.hashCode() * 31 + bytes.contentHashCode()
    }
}

/**
 * Construtor seletivo por árvore hierárquica de caminhos (`IsoTreeInput`): permite montar
 * imagens ISO escolhendo arquivos individuais ou mesclando bytes em memória sem copiar
 * arquivos gigantes para uma pasta temporária.
 */
object IsoTreeBuilder {
    fun buildToFile(
        inputs: List<IsoTreeInput>,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        volumeIdOverride: String? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): IsoBuildResult = buildToSink(
        inputs = inputs,
        sinkFactory = {
            if (splitFat32) {
                IsoSplitOutputSink(outputFile, maxPartBytes)
            } else {
                SingleFileOutputSink(outputFile)
            }
        },
        volumeIdOverride = volumeIdOverride,
        listener = listener,
        cancellation = cancellation,
    )

    fun buildToSink(
        inputs: List<IsoTreeInput>,
        outputSink: ChunkedOutputSink,
        volumeIdOverride: String? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): IsoBuildResult {
        var delegated = false
        try {
            return buildToSink(
                inputs = inputs,
                sinkFactory = {
                    delegated = true
                    outputSink
                },
                volumeIdOverride = volumeIdOverride,
                listener = listener,
                cancellation = cancellation,
            )
        } catch (t: Throwable) {
            if (!delegated) {
                runCatching { outputSink.deleteAllOutputs() }
            }
            throw t
        }
    }

    fun buildToSink(
        inputs: List<IsoTreeInput>,
        sinkFactory: () -> ChunkedOutputSink,
        volumeIdOverride: String? = null,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): IsoBuildResult {
        listener?.onProgress(TaskProgress(TaskStage.PREPARING, 0L, 0L, "validando árvore"))
        cancellation.throwIfCancelled()
        val byPath = LinkedHashMap<String, IsoTreeInput>()
        for (input in inputs) {
            val clean = normalizeIsoPath(input.isoPath)
            val prev = byPath[clean]
            if (prev != null) {
                if (prev is IsoTreeInput.Directory && input is IsoTreeInput.Directory) continue
                throw IllegalArgumentException("Caminho duplicado na árvore ISO: $clean")
            }
            byPath[clean] = when (input) {
                is IsoTreeInput.Directory -> IsoTreeInput.Directory(clean)
                is IsoTreeInput.FromFile -> {
                    if (!input.file.isFile) throw IOException("Arquivo não encontrado para ISO: ${input.file.name}")
                    IsoTreeInput.FromFile(clean, input.file)
                }
                is IsoTreeInput.FromBytes -> IsoTreeInput.FromBytes(clean, input.bytes)
            }
        }

        // Cria pastas pais ausentes e detecta conflito arquivo/pasta
        val expanded = LinkedHashMap<String, IsoTreeInput>(byPath)
        for (path in byPath.keys) {
            var idx = path.lastIndexOf('/')
            while (idx > 0) {
                val parent = path.substring(0, idx)
                val existing = expanded[parent]
                if (existing == null) {
                    expanded[parent] = IsoTreeInput.Directory(parent)
                } else if (existing !is IsoTreeInput.Directory) {
                    throw IllegalArgumentException("Conflito arquivo/pasta em $parent")
                }
                idx = parent.lastIndexOf('/')
            }
        }

        val sorted = expanded.values.sortedBy { it.isoPath }
        val sfoInput = sorted.firstOrNull { it !is IsoTreeInput.Directory && it.isoPath.equals(DISC_SFO_PATH, ignoreCase = true) }
            ?: sorted.firstOrNull { it !is IsoTreeInput.Directory && it.isoPath.equals("PARAM.SFO", ignoreCase = true) }

        val sfo = sfoInput?.let { item ->
            val sfoBytes = when (item) {
                is IsoTreeInput.FromFile -> {
                    require(item.file.length() <= IsoInspector.MAX_SFO_BYTES.toLong()) {
                        "PARAM.SFO excede limite máximo permitido (${item.file.length()} bytes)"
                    }
                    item.file.readBytes()
                }
                is IsoTreeInput.FromBytes -> {
                    require(item.bytes.size <= IsoInspector.MAX_SFO_BYTES) {
                        "PARAM.SFO excede limite máximo permitido (${item.bytes.size} bytes)"
                    }
                    item.bytes
                }
                is IsoTreeInput.Directory -> error("unreachable")
            }
            SfoParser.parse(sfoBytes)
        }

        val memoryBytesByEntry = IdentityHashMap<IsoFolderEntry, ByteArray>(sorted.count { it is IsoTreeInput.FromBytes })
        val sentinelFile = File(".")
        val isoEntries = sorted.map { item ->
            when (item) {
                is IsoTreeInput.Directory -> IsoFolderEntry(item.isoPath, sentinelFile, true, 0L)
                is IsoTreeInput.FromFile -> IsoFolderEntry(item.isoPath, item.file, false, item.file.length())
                is IsoTreeInput.FromBytes -> {
                    val entry = IsoFolderEntry(item.isoPath, sentinelFile, false, item.bytes.size.toLong())
                    memoryBytesByEntry[entry] = item.bytes
                    entry
                }
            }
        }

        cancellation.throwIfCancelled()
        val outputSink = sinkFactory()
        return IsoBuilder.buildEntriesToSink(
            entries = isoEntries,
            sfo = sfo,
            outputSink = outputSink,
            volumeIdOverride = volumeIdOverride,
            listener = listener,
            cancellation = cancellation,
            memoryBytesProvider = { entry -> memoryBytesByEntry[entry] },
        )
    }

    fun normalizeIsoPath(raw: String): String {
        val clean = raw.replace('\\', '/').trim().trim('/')
        require(clean.isNotEmpty()) { "Caminho vazio na árvore ISO" }
        require('\u0000' !in clean) { "Caminho contém caractere nulo" }
        require(!(clean.length >= 2 && clean[1] == ':')) { "Caminho com prefixo de unidade não permitido: $raw" }
        val parts = clean.split('/')
        require(parts.none { it.isEmpty() || it == "." || it == ".." }) { "Caminho inválido na árvore ISO: $raw" }
        return parts.joinToString("/")
    }
}
