package dev.celldroid.isokit

import dev.celldroid.core.io.*
import dev.celldroid.core.service.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class ClassicEncHeader(val contentId: String, val imageSize: Long, val segmentCount: Int, val segmentSize: Int)
data class ClassicEncResult(val header: ClassicEncHeader, val outputBytes: Long)

/**
 * External-key profile. Callers supply working keys. No device key derivation.
 * A metadata sector precedes each group of up to 512 ciphertext sectors.
 * This profile authenticates the header and sector indices using HMAC-SHA1.
 */
object Ps2ClassicsEncEngine {
    private const val BLOCK = 0x4000
    private const val GROUP = BLOCK / 32
    private const val MAGIC = 0x50533200
    private const val LIMG = 0x4c494d47

    private fun cipher(key: ByteArray, encrypt: Boolean) = Cipher.getInstance("AES/CBC/NoPadding").apply {
        require(key.size == 16)
        init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
            IvParameterSpec(ByteArray(16)))
    }
    private fun auth(key: ByteArray) = Mac.getInstance("HmacSHA1").apply {
        require(key.size == 16)
        init(SecretKeySpec(key, "HmacSHA1"))
    }
    private fun Mac.tag(index: Int, bytes: ByteArray): ByteArray {
        update(ByteBuffer.allocate(4).putInt(index).array())
        return doFinal(bytes)
    }

    private fun layout(id: String, size: Long): ClassicEncHeader {
        require(id.length in 1..48 && id.all { it.code in 33..126 })
        require(size in 1..(16L shl 30))
        return ClassicEncHeader(id, size, ((size + BLOCK - 1) / BLOCK).toInt() + 1, BLOCK)
    }

    fun inspectHeader(encSource: SeekableByteSource): ClassicEncHeader {
        val raw = encSource.readBytesAt(0, BLOCK)
        val h = ByteBuffer.wrap(raw)
        require(h.int == MAGIC && h.getInt(0x84) == BLOCK)
        val info = layout(String(raw, 16, 48, Charsets.US_ASCII).trimEnd('\u0000'), h.getLong(0x88) - BLOCK)
        val groups = (info.segmentCount + GROUP - 1) / GROUP
        require(encSource.size == (1L + groups + info.segmentCount) * BLOCK)
        return info
    }

    private fun footer(size: Long): ByteArray {
        val sector = if (size % 2352 == 0L && size % 2048 != 0L) 2352 else 2048
        return ByteBuffer.allocate(BLOCK).putInt(LIMG).putInt(if (sector == 2048) 1 else 2)
            .putInt((size / sector).toInt()).putInt(sector).array()
    }

    fun encrypt(source: SeekableByteSource, sink: ChunkedOutputSink, discKey16: ByteArray, contentId: String,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE,
        klicKey16: ByteArray = discKey16, fallbackConfigKey16: ByteArray? = null) = sink.finishOutput {
        cancellation.throwIfCancelled()
        val info = layout(contentId, source.size)
        val dataCipher = cipher(discKey16, true)
        val metaCipher = cipher(fallbackConfigKey16 ?: klicKey16, true)
        val mac = auth(klicKey16)
        val header = ByteBuffer.allocate(BLOCK).putInt(MAGIC).putInt(1).putInt(1).putInt(1)
            .put(contentId.toByteArray()).putInt(0x84, BLOCK).putLong(0x88, source.size + BLOCK).array()
        mac.tag(-1, header).copyInto(header, 0x100)
        sink.write(header)
        for (base in 0 until info.segmentCount step GROUP) {
            val meta = ByteArray(BLOCK)
            val metaAt = sink.bytesWritten
            sink.write(meta)
            for (i in base until minOf(base + GROUP, info.segmentCount)) {
                cancellation.throwIfCancelled()
                val pos = i.toLong() * BLOCK
                val plain = if (i == info.segmentCount - 1) footer(source.size) else ByteArray(BLOCK).also {
                    source.readFullyAt(pos, it, 0, minOf(source.size - pos, BLOCK.toLong()).toInt())
                }
                val encrypted = dataCipher.doFinal(plain)
                val at = (i - base) * 32
                mac.tag(i, encrypted).copyInto(meta, at)
                ByteBuffer.wrap(meta).putInt(at + 20, i)
                sink.write(encrypted)
                if (i % 64 == 0 || i == info.segmentCount - 1) listener.report(minOf(pos + BLOCK, source.size), source.size, "ENC")
            }
            sink.seekAndPatch(metaAt, metaCipher.doFinal(meta))
        }
        ClassicEncResult(info, sink.bytesWritten)
    }

    fun decrypt(encSource: SeekableByteSource, sink: ChunkedOutputSink, discKey16: ByteArray,
        listener: TaskProgressListener? = null, cancellation: CancellationToken = CancellationToken.NONE,
        klicKey16: ByteArray = discKey16, fallbackConfigKey16: ByteArray? = null) = sink.finishOutput {
        cancellation.throwIfCancelled()
        val info = inspectHeader(encSource)
        val dataCipher = cipher(discKey16, false)
        val metaCipher = cipher(fallbackConfigKey16 ?: klicKey16, false)
        val mac = auth(klicKey16)
        val header = encSource.readBytesAt(0, BLOCK)
        val tag = header.copyOfRange(0x100, 0x114)
        header.fill(0, 0x100, 0x114)
        require(MessageDigest.isEqual(tag, mac.tag(-1, header))) { "Header authentication failed" }
        var pos = BLOCK.toLong()
        for (base in 0 until info.segmentCount step GROUP) {
            val meta = metaCipher.doFinal(encSource.readBytesAt(pos, BLOCK))
            pos += BLOCK
            val used = minOf(GROUP, info.segmentCount - base)
            for (local in 0 until used) {
                cancellation.throwIfCancelled()
                val i = base + local
                val encrypted = encSource.readBytesAt(pos, BLOCK)
                pos += BLOCK
                val at = local * 32
                require(MessageDigest.isEqual(meta.copyOfRange(at, at + 20), mac.tag(i, encrypted)) &&
                    ByteBuffer.wrap(meta).getInt(at + 20) == i && ByteBuffer.wrap(meta).getLong(at + 24) == 0L) {
                    "Segment authentication failed"
                }
                val plain = dataCipher.doFinal(encrypted)
                if (i == info.segmentCount - 1) require(plain.contentEquals(footer(info.imageSize)))
                else sink.write(plain, 0, minOf(info.imageSize - sink.bytesWritten, BLOCK.toLong()).toInt())
                if (i % 64 == 0 || i == info.segmentCount - 1) listener.report(pos, encSource.size, "ENC")
            }
            require((used * 32 until BLOCK).all { meta[it].toInt() == 0 })
        }
        ClassicEncResult(info, sink.bytesWritten)
    }

    fun findMatchingConfig(isoOrEncFile: File, serial: String?): File? {
        val names = mutableListOf(isoOrEncFile.name, isoOrEncFile.nameWithoutExtension)
        if (!serial.isNullOrBlank()) {
            checkLeaf(serial)
            names += serial
            val id = serial.filter(Char::isLetterOrDigit)
            if (id.length == 9) names += id.take(4) + "_" + id.substring(4, 7) + "." + id.takeLast(2)
        }
        return names.firstNotNullOfOrNull { sibling(isoOrEncFile, "$it.CONFIG") }
    }

    fun copyOrPairConfig(configSource: File, targetImageFile: File, listener: TaskProgressListener? = null,
        cancellation: CancellationToken = CancellationToken.NONE): File {
        checkSafePath(configSource)
        checkSafePath(targetImageFile)
        require(configSource.isFile && targetImageFile.isFile)
        val target = File(targetImageFile.parentFile, targetImageFile.name + ".CONFIG")
        val out = newSink(target)
        out.finishOutput {
            FileByteSource(configSource).use { src ->
                src.chunks(0, src.size, cancellation) {
                    out.write(it)
                    listener.report(out.bytesWritten, src.size, "CONFIG")
                }
            }
        }
        return target
    }
}
