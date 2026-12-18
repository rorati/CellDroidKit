package dev.celldroid.core.service

import dev.celldroid.core.crypto.EcdsaSignature
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgConstants
import dev.celldroid.core.format.PkgFooter
import dev.celldroid.core.format.PkgFormatException
import dev.celldroid.core.io.ByteArrayByteSource
import dev.celldroid.core.io.FileByteSource
import dev.celldroid.core.io.MultiPartPkgSource
import dev.celldroid.core.io.SeekableByteSource
import java.io.File

enum class CheckStatus { PASSED, FAILED, WARNING, SKIPPED }

data class VerificationCheck(
    val id: String,
    val label: String,
    val status: CheckStatus,
    val detail: String = "",
)

data class PkgVerificationReport(
    val checks: List<VerificationCheck>,
    /** null quando a verificação HAN não foi solicitada ou não se aplica. */
    val hanSignatureValid: Boolean?,
    val executionProfile: PkgExecutionProfile? = null,
) {
    val isValid: Boolean get() = checks.none { it.status == CheckStatus.FAILED }
    fun check(id: String): VerificationCheck? = checks.firstOrNull { it.id == id }
}

/**
 * Verificação de integridade em streaming (blocos de 1–8 MB): estrutura, digest do cabeçalho,
 * trailer de metadados, rodapé e (opcionalmente) assinaturas ECDSA HAN.
 */
class PkgVerifier(
    private val engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
    private val chunkSize: Int = DEFAULT_CHUNK,
    private val governor: PkgPerformanceGovernor? = null,
) {
    init {
        require(chunkSize in MIN_CHUNK..MAX_CHUNK) { "Tamanho de bloco deve estar entre 1 e 8 MB" }
    }

    fun verify(
        file: File,
        verifyHanSignature: Boolean = false,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PkgVerificationReport {
        val checks = ArrayList<VerificationCheck>()
        val archive = try {
            PkgArchive.open(file, engine)
        } catch (e: PkgFormatException) {
            checks += VerificationCheck(ID_STRUCTURE, "Estrutura", CheckStatus.FAILED, e.message ?: "Formato inválido")
            return PkgVerificationReport(checks, null)
        }
        archive.use { return verify(it, verifyHanSignature, listener, cancellation) }
    }

    fun verify(
        source: SeekableByteSource,
        verifyHanSignature: Boolean = false,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PkgVerificationReport {
        val checks = ArrayList<VerificationCheck>()
        val archive = try {
            PkgArchive.open(source, engine, ownsSource = false)
        } catch (e: PkgFormatException) {
            checks += VerificationCheck(ID_STRUCTURE, "Estrutura", CheckStatus.FAILED, e.message ?: "Formato inválido")
            return PkgVerificationReport(checks, null)
        }
        archive.use { return verify(it, verifyHanSignature, listener, cancellation) }
    }

    fun verify(
        archive: PkgArchive,
        verifyHanSignature: Boolean = false,
        listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE,
    ): PkgVerificationReport {
        val checks = ArrayList<VerificationCheck>()
        val h = archive.header
        val src = archive.source
        val hb = archive.headerBytes
        val h80 = hb.copyOfRange(0, 0x80)
        val hdrSha = engine.sha1(h80)
        val hanResults = ArrayList<Boolean>()

        // 1) Estrutura
        val structureProblems = ArrayList<String>()
        if (src.size < h.totalSize) structureProblems += "arquivo menor que o tamanho declarado (${src.size} < ${h.totalSize})"
        if (src.size > h.totalSize) structureProblems += "bytes extras após o fim declarado"
        archive.items.forEach { item ->
            runCatching { item.path }.onFailure { structureProblems += "caminho inseguro: ${item.rawName}" }
        }
        val footerSize = h.footerSize
        if (footerSize < PkgConstants.FOOTER_SIZE) structureProblems += "rodapé menor que 0x60 bytes ($footerSize)"
        checks += if (structureProblems.isEmpty()) {
            VerificationCheck(
                ID_STRUCTURE, "Estrutura", CheckStatus.PASSED,
                "${archive.items.size} itens, ${archive.metadata.size} metadados" +
                    (if (archive.partCount > 1) ", ${archive.partCount} partes" else ""),
            )
        } else {
            VerificationCheck(ID_STRUCTURE, "Estrutura", CheckStatus.FAILED, structureProblems.joinToString("; "))
        }

        if (h.hasExtendedHeader) {
            checks += VerificationCheck(
                ID_EXT_HEADER, "Cabeçalho estendido",
                if (archive.extHeader != null) CheckStatus.PASSED else CheckStatus.WARNING,
                if (archive.extHeader != null) "Presente entre 0xC0 e 0x${h.metadataOffset.toString(16)}" else "Assinatura ausente",
            )
        }

        // 2) Cabeçalho
        var headerCmacKey: ByteArray? = null
        if (h.isRetail) {
            headerCmacKey = cmacKeyMatching(h80, h.headerDigestOrCmac)
            val cmacOk = headerCmacKey != null
            val tailOk = hdrSha.copyOfRange(12, 20).contentEquals(h.headerSha1Tail)
            checks += VerificationCheck(
                ID_HEADER, "Digest do cabeçalho",
                if (cmacOk && tailOk) CheckStatus.PASSED else CheckStatus.FAILED,
                "CMAC ${ok(cmacOk)}, SHA-1 ${ok(tailOk)}",
            )
            if (verifyHanSignature) hanResults += hanVerify(hdrSha, h.headerEcdsa)
        } else if (h.isDebug) {
            val digOk = hdrSha.copyOfRange(3, 19).contentEquals(h.headerDigestOrCmac)
            checks += VerificationCheck(
                ID_HEADER, "Digest do cabeçalho",
                if (digOk) CheckStatus.PASSED else CheckStatus.FAILED,
                "SHA-1 ${ok(digOk)}",
            )
        } else {
            checks += VerificationCheck(ID_HEADER, "Digest do cabeçalho", CheckStatus.WARNING, "Revisão desconhecida 0x${h.revision.toString(16)}")
        }

        // 3) Trailer de metadados
        val mdStart = h.metadataOffset.toLong()
        val mdEnd = archive.metadataBlockEnd
        val trailerEnd = mdEnd + PkgConstants.METADATA_TRAILER_SIZE
        if (trailerEnd <= h.dataOffset && mdEnd - mdStart <= 64 * 1024) {
            val md = src.readBytesAt(mdStart, (mdEnd - mdStart).toInt())
            val trailer = src.readBytesAt(mdEnd, PkgConstants.METADATA_TRAILER_SIZE)
            val mdSha = engine.sha1(md)
            if (h.isRetail) {
                val cmacOk = cmacMatches(md, trailer.copyOfRange(0, 16))
                val tailOk = mdSha.copyOfRange(12, 20).contentEquals(trailer.copyOfRange(0x38, 0x40))
                checks += VerificationCheck(
                    ID_METADATA, "Trailer de metadados",
                    if (cmacOk && tailOk) CheckStatus.PASSED else CheckStatus.FAILED,
                    "CMAC ${ok(cmacOk)}, SHA-1 ${ok(tailOk)}",
                )
                if (verifyHanSignature) hanResults += hanVerify(mdSha, trailer.copyOfRange(0x10, 0x38))
            } else {
                val digOk = mdSha.copyOfRange(3, 19).contentEquals(trailer.copyOfRange(0, 16))
                checks += VerificationCheck(
                    ID_METADATA, "Trailer de metadados",
                    if (digOk) CheckStatus.PASSED else CheckStatus.FAILED,
                    "SHA-1 ${ok(digOk)}",
                )
            }
        } else {
            checks += VerificationCheck(ID_METADATA, "Trailer de metadados", CheckStatus.SKIPPED, "Layout sem trailer padrão")
        }

        // 4) Rodapé (streaming do arquivo inteiro)
        val total = minOf(h.totalSize, src.size)
        var executionProfile: PkgExecutionProfile? = null
        if (total >= PkgConstants.FOOTER_SIZE && src.size >= h.totalSize) {
            val footerRaw = src.readBytesAt(h.totalSize - PkgConstants.FOOTER_SIZE, PkgConstants.FOOTER_SIZE)
            val footer = PkgFooter(footerRaw)
            // A chave que validou o cabeçalho é a única calculada no arquivo inteiro (metade do
            // trabalho de CMAC); sem correspondência no cabeçalho, ambas são testadas.
            val keys = if (h.isRetail) headerCmacKey?.let { listOf(it) } ?: cmacKeys() else emptyList()
            val profile = governor?.plan(
                PkgWorkloadStats.forStreaming(
                    PkgOperationKind.VERIFY, h.totalSize, archive.items.size, h.isRetail,
                    isSharedStorage = when (src) {
                        is FileByteSource -> PkgWorkloadStats.isSharedStoragePath(src.file)
                        is MultiPartPkgSource -> src.parts.any { PkgWorkloadStats.isSharedStoragePath(it) }
                        is ByteArrayByteSource -> false
                        else -> true
                    },
                ),
                engine,
            ) ?: PkgPerformanceGovernor.staticProfile(PkgOperationKind.VERIFY, chunkSize, engine)
            executionProfile = profile
            val streamStartNanos = System.nanoTime()
            val stream = streamFooterDigests(
                archive = archive,
                endA = h.totalSize - 0x60,
                endB = h.totalSize - 0x20,
                keys = keys,
                streamChunkSize = profile.chunkSize,
                streamBufferCount = profile.bufferCount.coerceIn(2, 3),
                listener = listener,
                cancellation = cancellation,
            )
            governor?.recordObservation(profile, h.totalSize - 0x20, System.nanoTime() - streamStartNanos)
            val shaA = stream.partialSha1
            val cmacA = stream.partialCmacs
            val shaB = stream.fileSha1
            val fileShaOk = shaB.contentEquals(footer.fileSha1)
            if (h.isRetail) {
                val cmacOk = cmacA.any { it.contentEquals(footer.cmac) }
                val tailOk = shaA?.copyOfRange(12, 20)?.contentEquals(footer.sha1Tail) == true
                val pass = cmacOk && tailOk && fileShaOk
                checks += VerificationCheck(
                    ID_FOOTER, "Rodapé",
                    if (pass) CheckStatus.PASSED else CheckStatus.FAILED,
                    "CMAC ${ok(cmacOk)}, SHA-1 parcial ${ok(tailOk)}, SHA-1 do arquivo ${ok(fileShaOk)}",
                )
                if (verifyHanSignature && shaA != null) hanResults += hanVerify(shaA, footer.ecdsa)
            } else {
                val tailZero = footer.fileSha1.all { it == 0.toByte() }
                checks += when {
                    fileShaOk -> VerificationCheck(ID_FOOTER, "Rodapé", CheckStatus.PASSED, "SHA-1 do arquivo ${ok(true)}")
                    tailZero -> VerificationCheck(ID_FOOTER, "Rodapé", CheckStatus.SKIPPED, "Rodapé sem hash (gerado sem SHA-1)")
                    else -> VerificationCheck(ID_FOOTER, "Rodapé", CheckStatus.FAILED, "SHA-1 do arquivo ${ok(false)}")
                }
            }
        } else {
            checks += VerificationCheck(ID_FOOTER, "Rodapé", CheckStatus.FAILED, "Arquivo truncado")
        }

        // 5) Assinatura HAN
        var han: Boolean? = null
        if (verifyHanSignature) {
            if (h.isRetail && hanResults.isNotEmpty()) {
                han = hanResults.all { it }
                checks += VerificationCheck(
                    ID_HAN, "Assinatura HAN ECDSA-160",
                    if (han) CheckStatus.PASSED else CheckStatus.WARNING,
                    if (han) "Assinaturas válidas" else "Assinatura não corresponde à chave HAN (pode ser assinatura oficial)",
                )
            } else {
                checks += VerificationCheck(ID_HAN, "Assinatura HAN ECDSA-160", CheckStatus.SKIPPED, "Aplicável apenas ao Modo Finalizado")
            }
        }
        return PkgVerificationReport(checks, han, executionProfile)
    }

    private class FooterDigests(val partialSha1: ByteArray?, val partialCmacs: List<ByteArray>, val fileSha1: ByteArray)

    /**
     * Streaming do arquivo até [endB] com SHA-1 (e CMAC até [endA] para cada chave) sobre
     * `DirectByteBuffer`s: a leitura do próximo bloco (thread do pipeline) se sobrepõe ao hash do
     * atual, e os CMACs rodam em paralelo ao SHA-1 no mesmo buffer (somente leitura).
     */
    private fun streamFooterDigests(
        archive: PkgArchive,
        endA: Long,
        endB: Long,
        keys: List<ByteArray>,
        streamChunkSize: Int,
        streamBufferCount: Int,
        listener: TaskProgressListener?,
        cancellation: CancellationToken,
    ): FooterDigests {
        val sha = engine.newStreamingSha1()
        val cmacs = keys.map { engine.newStreamingAes128Cmac(it) }
        var shaA: ByteArray? = null
        var cmacA: List<ByteArray> = emptyList()
        var pos = 0L
        val progress = ProgressThrottle(listener)
        val hashers = if (cmacs.isNotEmpty()) StageExecutor("verify-cmac", cmacs.size) else null
        try {
            DirectBufferPipeline(streamChunkSize, bufferCount = streamBufferCount, cancellation = cancellation).run(
                produce = { pipeline ->
                    var readPos = 0L
                    while (readPos < endB) {
                        cancellation.throwIfCancelled()
                        // Para exatamente em endA para capturar os digests parciais.
                        val limit = if (readPos < endA) endA else endB
                        val batch = pipeline.acquire()
                        val n = minOf(batch.buffer.capacity().toLong(), limit - readPos).toInt()
                        archive.readDirect(readPos, batch.buffer, n)
                        batch.rel = readPos
                        batch.length = n
                        readPos += n
                        pipeline.emit(batch)
                    }
                },
                transform = {},
                consume = { batch ->
                    cancellation.throwIfCancelled()
                    val n = batch.length
                    val beforeA = batch.rel < endA
                    val tasks = if (beforeA && hashers != null && n >= PkgSignedOutput.PARALLEL_THRESHOLD) {
                        cmacs.map { c -> hashers.submit { c.updateDirect(batch.view(), n) } }
                    } else {
                        if (beforeA) cmacs.forEach { it.updateDirect(batch.view(), n) }
                        emptyList()
                    }
                    var failure: Throwable? = null
                    try {
                        sha.updateDirect(batch.view(), n)
                    } catch (t: Throwable) {
                        failure = t
                    }
                    for (task in tasks) {
                        try {
                            task.await()
                        } catch (t: Throwable) {
                            if (failure == null) failure = t
                        }
                    }
                    failure?.let { throw it }
                    pos = batch.rel + n
                    if (pos == endA) {
                        shaA = sha.snapshotDigest()
                        cmacA = cmacs.map { it.doFinal() }
                    }
                    progress.report(pos, force = pos == endB) { TaskProgress(TaskStage.VERIFYING, pos, endB, "rodapé") }
                },
            )
        } finally {
            hashers?.close()
        }
        return FooterDigests(shaA, cmacA, sha.doFinal())
    }

    private fun cmacKeys(): List<ByteArray> = listOf(PkgCryptoConstants.GPKG_KEY_PS3, PkgCryptoConstants.GPKG_KEY_PSP)

    private fun cmacKeyMatching(data: ByteArray, expected: ByteArray): ByteArray? =
        cmacKeys().firstOrNull { engine.aes128Cmac(it, data).contentEquals(expected) }

    private fun cmacMatches(data: ByteArray, expected: ByteArray): Boolean = cmacKeyMatching(data, expected) != null

    private fun hanVerify(hash: ByteArray, sig40: ByteArray): Boolean =
        engine.hanEcdsaVerify(hash, EcdsaSignature(sig40.copyOfRange(0, 20), sig40.copyOfRange(20, 40)))

    private fun ok(b: Boolean) = if (b) "OK" else "divergente"

    companion object {
        const val MIN_CHUNK = 1 * 1024 * 1024
        const val MAX_CHUNK = 8 * 1024 * 1024
        const val DEFAULT_CHUNK = 4 * 1024 * 1024

        const val ID_STRUCTURE = "structure"
        const val ID_EXT_HEADER = "ext_header"
        const val ID_HEADER = "header"
        const val ID_METADATA = "metadata"
        const val ID_FOOTER = "footer"
        const val ID_HAN = "han_signature"
    }
}
