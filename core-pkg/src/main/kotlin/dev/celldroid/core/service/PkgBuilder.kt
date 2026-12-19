package dev.celldroid.core.service

import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgHeader
import dev.celldroid.core.format.PkgItemEntry
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.io.Fat32SplitOutputSink
import dev.celldroid.core.io.OutputFileIdentity
import dev.celldroid.core.io.SingleFileOutputSink
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/** Origem dos dados de um item a ser gravado. */
internal sealed class BuildSource {
    abstract val size: Long

    object Directory : BuildSource() {
        override val size: Long = 0L
    }

    class FromStream(
        override val size: Long,
        val openStream: () -> java.io.InputStream,
        val isSelfOrEdatHint: Boolean = false,
    ) : BuildSource()

    class FromFile(val file: File, override val size: Long = file.length()) : BuildSource()

    class FromBytes(val bytes: ByteArray) : BuildSource() {
        override val size: Long get() = bytes.size.toLong()
    }

    /** Dados copiados (e re-criptografados quando necessário) de um item de outro pacote. */
    class FromArchive(val archive: PkgArchive, val item: PkgItem) : BuildSource() {
        override val size: Long get() = item.size
    }
}

/** Item da tabela a gravar: [name] é o nome no pacote (com `../../` no Caminho Customizado). */
internal class BuildItem(val name: String, val label: String, val source: BuildSource, val flags: Int) {
    val isDir: Boolean get() = source is BuildSource.Directory
    val size: Long = source.size
    val nameBytes: ByteArray = name.toByteArray(Charsets.UTF_8)
    var nameOffset = 0
    var dataOffset = 0L
}

/** Parâmetros já resolvidos de um pacote a gravar. */
internal class BuildSpec(
    val items: List<BuildItem>,
    val contentId: String,
    val finalized: Boolean,
    val pkgType: Int,
    /** Metadados na ordem final; `PACKAGE_SIZE` e `MAKE_PACKAGE_VERSION` são atualizados no layout. */
    val metadataTemplate: List<PkgMetadataEntry>,
    /** Digest de QA a preservar (patch); `null` = derivado do conteúdo + sal aleatório. */
    val qaDigest: ByteArray? = null,
    /** RIV a preservar (patch); `null` = aleatório. */
    val riv: ByteArray? = null,
)

/** Layout exato do pacote: offsets de nomes/dados e tamanhos finais (sem escrever nada). */
internal class BuildLayout(
    val metadata: List<PkgMetadataEntry>,
    val metadataBlock: ByteArray,
    val dataSize: Long,
    val dataOffset: Long,
    val totalSize: Long,
)

/** Resultado interno da gravação em streaming com o perfil efetivamente utilizado. */
internal data class BuildWriteResult(
    val files: List<File>,
    val header: PkgHeader,
    val profile: PkgExecutionProfile,
    val labels: List<String> = files.map { it.name },
    val fileIdentities: Map<File, OutputFileIdentity> = emptyMap(),
)

/**
 * Motor comum de gravação em streaming (empacotador, entradas virtuais, patcher): layout,
 * cabeçalho assinado, pipeline de 3 estágios (leitura -> criptografia -> gravação + SHA-1/CMAC)
 * e rodapé, com pré-alocação da saída e limpeza completa em falha/cancelamento.
 */
internal object PkgBuilder {
    /** Itens de outro pacote a partir deste tamanho recebem buffers dedicados (conversão no estágio 2). */
    const val DEDICATED_ARCHIVE_MIN: Long = 256L * 1024
    private const val GOVERNOR_RECHECK_BYTES: Long = 32L * 1024 * 1024
    private const val SMALL_READ_BYTES: Int = 64 * 1024
    private val ZERO_16 = ByteArray(16)

    fun align16(v: Long): Long = (v + 15) and 15L.inv()

    fun standardMetadata(drmType: Int, contentType: Int, packageType: Int): List<PkgMetadataEntry> = listOf(
        PkgMetadataEntry.int32(PkgMetadataEntry.TYPE_DRM_TYPE, drmType),
        PkgMetadataEntry.int32(PkgMetadataEntry.TYPE_CONTENT_TYPE, contentType),
        PkgMetadataEntry.int32(PkgMetadataEntry.TYPE_PACKAGE_TYPE, packageType),
        PkgMetadataEntry.int64(PkgMetadataEntry.TYPE_PACKAGE_SIZE, 0L),
        PkgMetadataEntry.int32(PkgMetadataEntry.TYPE_MAKE_PACKAGE_VERSION, 0),
    )

    /** Calcula offsets (mutando [BuildItem.nameOffset]/[BuildItem.dataOffset]) e tamanhos finais. */
    fun layout(spec: BuildSpec): BuildLayout {
        val items = spec.items
        var cursor = items.size.toLong() * PkgConstants.ITEM_ENTRY_SIZE
        for (e in items) {
            require(cursor <= Int.MAX_VALUE) { "Tabela de nomes muito grande" }
            e.nameOffset = cursor.toInt()
            cursor += align16(e.nameBytes.size.toLong())
        }
        for (e in items) {
            e.dataOffset = cursor
            cursor += align16(e.size)
        }
        val dataSize = cursor
        val version = if (spec.finalized) PkgPacker.MAKE_VERSION_FINALIZED else PkgPacker.MAKE_VERSION_DEBUG
        val metadata = spec.metadataTemplate.map { m ->
            when (m.type) {
                PkgMetadataEntry.TYPE_PACKAGE_SIZE -> PkgMetadataEntry.int64(m.type, dataSize)
                PkgMetadataEntry.TYPE_MAKE_PACKAGE_VERSION -> {
                    val value = m.value
                    PkgMetadataEntry(m.type, value.copyOf(maxOf(4, value.size)).also { ByteBuffer.wrap(it).putInt(version) })
                }
                else -> m
            }
        }.toMutableList()
        if (metadata.none { it.type == PkgMetadataEntry.TYPE_PACKAGE_SIZE }) {
            metadata += PkgMetadataEntry.int64(PkgMetadataEntry.TYPE_PACKAGE_SIZE, dataSize)
        }
        if (metadata.none { it.type == PkgMetadataEntry.TYPE_MAKE_PACKAGE_VERSION }) {
            metadata += PkgMetadataEntry.int32(PkgMetadataEntry.TYPE_MAKE_PACKAGE_VERSION, version)
        }
        val mdLength = PkgMetadataEntry.encodedLength(metadata)
        val block = ByteBuffer.allocate(align16(mdLength.toLong()).toInt())
        metadata.forEach { block.put(it.encode()) }
        val dataOffset = PkgConstants.HEADER_SIZE.toLong() + block.capacity() + PkgConstants.METADATA_TRAILER_SIZE
        val totalSize = dataOffset + dataSize + PkgConstants.FOOTER_SIZE
        return BuildLayout(metadata, block.array(), dataSize, dataOffset, totalSize)
    }

    fun write(
        spec: BuildSpec,
        outputFile: File,
        splitFat32: Boolean,
        maxPartBytes: Long,
        engine: PkgCryptoEngine,
        chunkSize: Int,
        random: SecureRandom,
        listener: TaskProgressListener?,
        cancellation: CancellationToken,
        operation: PkgOperationKind = PkgOperationKind.PACK,
        governor: PkgPerformanceGovernor? = null,
        sharedSource: Boolean = false,
        checkOutputSize: ((Long) -> Unit)? = null,
        sinkFactory: (() -> ChunkedOutputSink)? = null,
        failIfOutputExists: Boolean = false,
    ): BuildWriteResult {
        val startNanos = System.nanoTime()
        val items = spec.items
        if (items.isEmpty()) throw IllegalArgumentException("Nenhum item para empacotar")
        require(spec.contentId.toByteArray(Charsets.US_ASCII).size <= 36) { "Content ID excede 36 caracteres" }
        val layout = layout(spec)
        val finalized = spec.finalized
        val totalSize = layout.totalSize
        checkOutputSize?.invoke(totalSize)
        cancellation.throwIfCancelled()

        val stats = PkgWorkloadStats.fromBuildItems(
            operation, items, finalized, splitFat32,
            isSharedStorage = sharedSource || (sinkFactory != null) || PkgWorkloadStats.isSharedStoragePath(outputFile),
        )
        var currentProfile = governor?.plan(stats, engine)
            ?: PkgPerformanceGovernor.staticProfile(operation, chunkSize, engine)
        val currentSmallIoThreads = AtomicInteger(currentProfile.smallIoThreads)

        // ---- Tabela e nomes (texto claro), codificados direto nos arrays finais.
        val table = ByteArray(items.size * PkgConstants.ITEM_ENTRY_SIZE)
        val tableBuf = ByteBuffer.wrap(table)
        for (e in items) PkgItemEntry.encodeInto(tableBuf, e.nameOffset, e.nameBytes.size, e.dataOffset, e.size, e.flags)
        val names = ByteArray(items.sumOf { align16(it.nameBytes.size.toLong()) }.toInt())
        for (e in items) e.nameBytes.copyInto(names, e.nameOffset - table.size)

        val qa = spec.qaDigest?.copyOf(16) ?: MessageDigest.getInstance("SHA-1").run {
            update(spec.contentId.toByteArray(Charsets.US_ASCII))
            update(table)
            items.forEach { update(it.nameBytes) }
            update(ByteArray(8).also { random.nextBytes(it) })
            digest()
        }.copyOf(16)
        val riv = spec.riv?.copyOf(16) ?: ByteArray(16).also { random.nextBytes(it) }

        val base = PkgHeader(
            revision = if (finalized) PkgConstants.REVISION_RETAIL else PkgConstants.REVISION_DEBUG,
            pkgType = spec.pkgType,
            metadataOffset = PkgConstants.HEADER_SIZE,
            metadataCount = layout.metadata.size,
            headerSize = if (finalized) PkgConstants.HEADER_SIZE else 0x80,
            itemCount = items.size,
            totalSize = totalSize,
            dataOffset = layout.dataOffset,
            dataSize = layout.dataSize,
            contentId = spec.contentId,
            qaDigest = qa,
            pkgDataRiv = riv,
        )
        listener?.onProgress(TaskProgress(TaskStage.SIGNING, 0, totalSize, "cabeçalho"))
        val signature = engine.signPkgBlock(base.toBytes0x80(), finalized, base.pkgType)
        val header = base.copy(
            headerDigestOrCmac = signature.copyOfRange(0, 16),
            headerEcdsa = signature.copyOfRange(16, 56),
            headerSha1Tail = signature.copyOfRange(56, 64),
        )
        val trailer = engine.signPkgBlock(layout.metadataBlock, finalized, base.pkgType)
        cancellation.throwIfCancelled()

        val sink: ChunkedOutputSink = sinkFactory?.invoke() ?: if (splitFat32) {
            Fat32SplitOutputSink(outputFile, maxPartBytes, failIfExists = failIfOutputExists)
        } else {
            SingleFileOutputSink(outputFile, failIfExists = failIfOutputExists)
        }
        var activeEngine = engine.withThreads(currentProfile.cryptoThreads)
        var activeCipher = PkgDataCipher(header, activeEngine)
        var bytesSinceAdapt = 0L
        val output = PkgSignedOutput(sink, engine, finalized, base.pkgType)
        try {
            if (currentProfile.usePreallocation) sink.preallocate(totalSize)
            output.write(header.toBytes())
            output.write(layout.metadataBlock)
            output.write(trailer)

            val progress = ProgressThrottle(listener)
            DirectBufferPipeline(currentProfile.chunkSize, currentProfile.bufferCount, cancellation = cancellation).run(
                produce = {
                    produceData(
                        pipeline = it,
                        items = items,
                        table = table,
                        names = names,
                        finalized = finalized,
                        dataSize = layout.dataSize,
                        cancellation = cancellation,
                        smallFileMaxBytes = currentProfile.smallFileMaxBytes,
                        parallelSmallIoMin = currentProfile.parallelSmallIoMin,
                        smallIoThreadsProvider = { currentSmallIoThreads.get() },
                    )
                },
                transform = { batch ->
                    if (governor != null) {
                        bytesSinceAdapt += batch.length
                        if (bytesSinceAdapt >= GOVERNOR_RECHECK_BYTES) {
                            bytesSinceAdapt = 0L
                            val adapted = governor.adaptForRuntime(currentProfile, engine)
                            if (adapted !== currentProfile) {
                                currentProfile = adapted
                                currentSmallIoThreads.set(adapted.smallIoThreads)
                                activeEngine = engine.withThreads(adapted.cryptoThreads)
                                activeCipher = PkgDataCipher(header, activeEngine)
                            }
                        }
                    }
                    val segment = batch.attachment as? ArchiveSegment
                    if (segment == null) {
                        activeCipher.xorDirect(batch.rel, batch.view(), batch.length, batch.psp)
                    } else {
                        segment.convert(activeCipher, activeEngine, batch)
                    }
                },
                consume = { batch ->
                    cancellation.throwIfCancelled()
                    output.writeDirect(batch.view())
                    progress.report(sink.bytesWritten) {
                        TaskProgress(TaskStage.PACKING, sink.bytesWritten, totalSize, batch.label, batch.index, items.size)
                    }
                },
            )

            listener?.onProgress(TaskProgress(TaskStage.SIGNING, sink.bytesWritten, totalSize, "rodapé"))
            cancellation.throwIfCancelled()
            output.writeFooter()
            cancellation.throwIfCancelled()
            check(sink.bytesWritten == totalSize) { "Tamanho final inconsistente (${sink.bytesWritten} != $totalSize)" }
            sink.close()
            governor?.recordObservation(currentProfile, totalSize, System.nanoTime() - startNanos)
            listener?.onProgress(TaskProgress(TaskStage.FINALIZING, totalSize, totalSize, "", items.size, items.size))
            return BuildWriteResult(
                files = sink.writtenFiles,
                header = header,
                profile = currentProfile,
                labels = sink.writtenLabels,
                fileIdentities = sink.writtenFileIdentities,
            )
        } catch (t: Throwable) {
            sink.deleteAllOutputs()
            throw t
        } finally {
            output.close()
        }
    }

    /**
     * Trecho de um item de outro pacote em buffer dedicado: o estágio 2 converte da cifra de
     * origem (em [sourceRel]) para a de destino (em `batch.rel`). No mesmo offset usa
     * [PkgDataCipher.xorDualDirect] (identidade = cópia pura, sem criptografia).
     */
    private class ArchiveSegment(val archive: PkgArchive, val sourceRel: Long, val sourcePsp: Boolean) {
        fun convert(target: PkgDataCipher, activeEngine: PkgCryptoEngine, batch: DirectBufferPipeline.Batch) {
            val source = if (archive.engine === activeEngine) archive.cipher else PkgDataCipher(archive.header, activeEngine)
            if (sourceRel == batch.rel) {
                source.xorDualDirect(target, batch.rel, batch.view(), batch.length, sourcePsp, batch.psp)
            } else {
                source.xorDirect(sourceRel, batch.view(), batch.length, sourcePsp)
                target.xorDirect(batch.rel, batch.view(), batch.length, batch.psp)
            }
        }
    }

    private class PendingFileRead(val file: File, val offset: Int, val size: Int, val label: String)

    private fun readSmallFileInto(view: ByteBuffer, r: PendingFileRead, readScratch: ThreadLocal<ByteArray>) {
        view.limit(r.offset + r.size)
        view.position(r.offset)
        if (r.size <= SMALL_READ_BYTES) {
            val tmp = readScratch.get()
            var remaining = r.size
            FileInputStream(r.file).use { input ->
                while (remaining > 0) {
                    val got = input.read(tmp, 0, minOf(remaining, tmp.size))
                    if (got < 0) throw IOException("Arquivo alterado durante o empacotamento: ${r.label}")
                    view.put(tmp, 0, got)
                    remaining -= got
                }
            }
        } else {
            FileInputStream(r.file).use { input ->
                val channel = input.channel
                while (view.hasRemaining()) {
                    if (channel.read(view) < 0) {
                        throw IOException("Arquivo alterado durante o empacotamento: ${r.label}")
                    }
                }
            }
        }
    }

    /**
     * Estágio 1: preenche continuamente os buffers com a tabela, os nomes alinhados, os dados
     * consecutivos e o padding de 16 bytes. Um buffer compartilhado é despachado quando enche,
     * quando a chave muda (`usePspKey`) ou no fim. Arquivos pequenos são agrupados e lidos em
     * paralelo direto nas respectivas fatias antes da emissão; itens grandes de outro pacote usam
     * buffers dedicados (bytes cifrados crus, convertidos no estágio 2).
     */
    private fun produceData(
        pipeline: DirectBufferPipeline,
        items: List<BuildItem>,
        table: ByteArray,
        names: ByteArray,
        finalized: Boolean,
        dataSize: Long,
        cancellation: CancellationToken,
        smallFileMaxBytes: Int,
        parallelSmallIoMin: Int,
        smallIoThreadsProvider: () -> Int,
    ) {
        var rel = 0L
        var batch: DirectBufferPipeline.Batch? = null
        val pendingReads = ArrayList<PendingFileRead>()
        val readScratch = ThreadLocal.withInitial { ByteArray(SMALL_READ_BYTES) }
        var smallReader: StageExecutor? = null
        var smallReaderThreads = 0

        fun drainPendingReads(b: DirectBufferPipeline.Batch) {
            val count = pendingReads.size
            if (count == 0) return
            val ioThreads = smallIoThreadsProvider()
            if (ioThreads <= 1 || count < parallelSmallIoMin) {
                val view = b.buffer
                try {
                    for (i in 0 until count) {
                        cancellation.throwIfCancelled()
                        readSmallFileInto(view, pendingReads[i], readScratch)
                    }
                } finally {
                    view.limit(view.capacity())
                }
            } else {
                if (smallReader == null || smallReaderThreads != ioThreads) {
                    smallReader?.close()
                    smallReader = StageExecutor("pack-read", ioThreads)
                    smallReaderThreads = ioThreads
                }
                val pool = smallReader!!
                val workers = minOf(ioThreads, count)
                val futures = ArrayList<Future<Unit>>(workers)
                for (w in 0 until workers) {
                    val from = w * count / workers
                    val to = (w + 1) * count / workers
                    if (from >= to) continue
                    val shared = b.buffer.duplicate()
                    futures += pool.submit {
                        for (i in from until to) {
                            cancellation.throwIfCancelled()
                            readSmallFileInto(shared, pendingReads[i], readScratch)
                        }
                    }
                }
                var firstError: Throwable? = null
                for (f in futures) {
                    try {
                        f.await()
                    } catch (t: Throwable) {
                        if (firstError == null) firstError = t
                    }
                }
                firstError?.let { throw it }
            }
            pendingReads.clear()
        }

        fun flush() {
            val b = batch ?: return
            batch = null
            if (b.length == 0) {
                b.transform = false
            } else {
                drainPendingReads(b)
            }
            pipeline.emit(b)
        }

        fun room(psp: Boolean, label: String, index: Int, minFree: Int = 1): DirectBufferPipeline.Batch {
            var b = batch
            if (b != null && (b.psp != psp || b.buffer.capacity() - b.length < minFree)) {
                flush()
                b = null
            }
            if (b == null) {
                cancellation.throwIfCancelled()
                b = pipeline.acquire()
                b.rel = rel
                b.psp = psp
                b.transform = true
                batch = b
            }
            b.label = label
            b.index = index
            return b
        }

        fun putBytes(bytes: ByteArray, psp: Boolean, label: String, index: Int, length: Int = bytes.size) {
            var off = 0
            while (off < length) {
                val b = room(psp, label, index)
                val n = minOf(length - off, b.buffer.capacity() - b.length)
                b.buffer.position(b.length)
                b.buffer.put(bytes, off, n)
                b.length += n
                off += n
                rel += n
            }
        }

        fun putZeros(count: Int, psp: Boolean, label: String, index: Int) {
            var left = count
            while (left > 0) {
                val b = room(psp, label, index)
                val n = minOf(left, b.buffer.capacity() - b.length)
                b.buffer.position(b.length)
                var written = 0
                while (written < n) {
                    val step = minOf(n - written, ZERO_16.size)
                    b.buffer.put(ZERO_16, 0, step)
                    written += step
                }
                b.length += n
                left -= n
                rel += n
            }
        }

        try {
            putBytes(table, false, "", 0)
            putBytes(names, false, "", 0)
            for ((index, e) in items.withIndex()) {
                if (e.isDir) continue
                cancellation.throwIfCancelled()
                check(rel == e.dataOffset) { "Layout inconsistente em ${e.name}" }
                val psp = finalized && PkgItemEntry.usesPspKey(e.flags)
                when (val src = e.source) {
                    is BuildSource.FromBytes -> putBytes(src.bytes, psp, e.label, index)
                    is BuildSource.FromStream -> java.io.DataInputStream(src.openStream()).use { input ->
                        var remaining = src.size
                        val chunk = ByteArray(minOf(remaining, 128L * 1024).toInt())
                        while (remaining > 0) {
                            cancellation.throwIfCancelled()
                            val length = minOf(remaining, chunk.size.toLong()).toInt()
                            input.readFully(chunk, 0, length)
                            putBytes(chunk, psp, e.label, index, length)
                            remaining -= length
                        }
                        if (input.read() != -1) throw IOException("Tamanho alterado: ${e.label}")
                    }
                    is BuildSource.FromFile -> if (e.size > 0L) {
                        if (e.size <= smallFileMaxBytes) {
                            val sizeInt = e.size.toInt()
                            val b = room(psp, e.label, index, minFree = sizeInt)
                            pendingReads += PendingFileRead(src.file, b.length, sizeInt, e.label)
                            b.length += sizeInt
                            rel += sizeInt
                        } else {
                            var remaining = e.size
                            FileInputStream(src.file).use { input ->
                                val channel = input.channel
                                while (remaining > 0) {
                                    val b = room(psp, e.label, index)
                                    val want = minOf((b.buffer.capacity() - b.length).toLong(), remaining).toInt()
                                    val buf = b.buffer
                                    buf.limit(b.length + want)
                                    buf.position(b.length)
                                    try {
                                        while (buf.hasRemaining()) {
                                            if (channel.read(buf) < 0) {
                                                throw IOException("Arquivo alterado durante o empacotamento: ${e.label}")
                                            }
                                        }
                                    } finally {
                                        buf.limit(buf.capacity())
                                    }
                                    b.length += want
                                    rel += want
                                    remaining -= want
                                }
                            }
                        }
                    }
                    is BuildSource.FromArchive -> copyArchiveItem(src, psp, e, index, pipeline, cancellation, { flush() }, { room(psp, e.label, index) }) {
                        rel += it
                    }
                    BuildSource.Directory -> Unit
                }
                val pad = (align16(e.size) - e.size).toInt()
                if (pad > 0) putZeros(pad, psp, e.label, index)
            }
            flush()
            check(rel == dataSize) { "Tamanho de dados inconsistente" }
        } finally {
            readScratch.remove()
            smallReader?.close()
        }
    }

    private inline fun copyArchiveItem(
        src: BuildSource.FromArchive,
        psp: Boolean,
        e: BuildItem,
        index: Int,
        pipeline: DirectBufferPipeline,
        cancellation: CancellationToken,
        flush: () -> Unit,
        room: () -> DirectBufferPipeline.Batch,
        advance: (Int) -> Unit,
    ) {
        val archive = src.archive
        val item = src.item
        val sourcePsp = archive.header.isRetail && item.entry.usesPspKey
        val sourceBase = item.entry.dataOffset
        val absBase = archive.header.dataOffset + sourceBase
        var position = 0L
        if (item.size >= DEDICATED_ARCHIVE_MIN) {
            flush()
            while (position < item.size) {
                cancellation.throwIfCancelled()
                val b = pipeline.acquire()
                val n = minOf(b.buffer.capacity().toLong(), item.size - position).toInt()
                archive.readDirect(absBase + position, b.buffer, n)
                b.length = n
                b.rel = e.dataOffset + position
                b.psp = psp
                b.transform = true
                b.label = e.label
                b.index = index
                b.attachment = ArchiveSegment(archive, sourceBase + position, sourcePsp)
                pipeline.emit(b)
                position += n
                advance(n)
            }
            return
        }
        while (position < item.size) {
            val b = room()
            val n = minOf((b.buffer.capacity() - b.length).toLong(), item.size - position).toInt()
            val buf = b.buffer
            buf.limit(b.length + n)
            buf.position(b.length)
            try {
                archive.readDirect(absBase + position, buf.duplicate(), n)
                // Decifra no estágio 1; o estágio 2 aplica a cifra de destino ao lote inteiro.
                archive.cipher.xorDirect(sourceBase + position, buf, n, sourcePsp)
            } finally {
                buf.clear()
            }
            b.length += n
            position += n
            advance(n)
        }
    }

    /** Detecta SELF/SPRX/EDAT/SDAT por nome + assinatura; demais arquivos usam o tipo comum. */
    fun detectFlags(fileName: String, magic: () -> ByteArray?): Int {
        val n = fileName.substringAfterLast('/').lowercase()
        val selfCandidate = n == "eboot.bin" || n.endsWith(".self") || n.endsWith(".sprx")
        val edatCandidate = n.endsWith(".edat") || n.endsWith(".sdat")
        if (!selfCandidate && !edatCandidate) return PkgItemEntry.DEFAULT_FILE_FLAGS
        val m = magic() ?: return PkgItemEntry.DEFAULT_FILE_FLAGS
        if (m.size < 4) return PkgItemEntry.DEFAULT_FILE_FLAGS
        val head = m.copyOf(4)
        return when {
            selfCandidate && head.contentEquals(SELF_MAGIC) -> PkgItemEntry.DEFAULT_SELF_FLAGS
            edatCandidate && head.contentEquals(EDAT_MAGIC) -> PkgItemEntry.DEFAULT_EDAT_FLAGS
            else -> PkgItemEntry.DEFAULT_FILE_FLAGS
        }
    }

    fun detectFileFlags(file: File): Int = detectFlags(file.name) {
        if (file.length() < 4) {
            null
        } else {
            val magic = ByteArray(4)
            FileInputStream(file).use { if (it.read(magic) != 4) null else magic }
        }
    }

    fun detectBytesFlags(path: String, bytes: ByteArray): Int = detectFlags(path) { bytes.copyOf(minOf(4, bytes.size)) }

    private val SELF_MAGIC = byteArrayOf(0x53, 0x43, 0x45, 0x00)
    private val EDAT_MAGIC = byteArrayOf(0x4E, 0x50, 0x44, 0x00)
}
