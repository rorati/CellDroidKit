package dev.celldroid.trophytools

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

data class PngImageInfo(
    val width: Int,
    val height: Int,
    val bitDepth: Int,
    val colorType: Int,
    val interlaced: Boolean,
    val sizeBytes: Int,
) {
    val hasAlpha: Boolean get() = colorType == 4 || colorType == 6
}

data class PngValidationResult(
    val valid: Boolean,
    val info: PngImageInfo? = null,
    val errorCode: String? = null,
)

/**
 * Validador completo de estrutura PNG (assinatura, chunks, IHDR, CRC-32, stream zlib IDAT e IEND)
 * e gerador puro JVM de ícones PNG RGBA sem uso de `java.awt`.
 */
object PngTools {
    const val RECOMMENDED_ICON0_WIDTH = 320
    const val RECOMMENDED_ICON0_HEIGHT = 176
    const val RECOMMENDED_TROPHY_WIDTH = 240
    const val RECOMMENDED_TROPHY_HEIGHT = 240
    const val MAX_DIMENSION = 4096
    const val MAX_PNG_BYTES = 8 * 1024 * 1024
    private const val MAX_INFLATED_VERIFY_BYTES = 32 * 1024 * 1024

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    fun validate(bytes: ByteArray): PngValidationResult {
        if (bytes.size < 33) {
            return PngValidationResult(valid = false, errorCode = "png_truncated")
        }
        if (bytes.size > MAX_PNG_BYTES) {
            return PngValidationResult(valid = false, errorCode = "png_too_large")
        }
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i]) {
                return PngValidationResult(valid = false, errorCode = "png_bad_signature")
            }
        }

        var cursor = 8
        var ihdrInfo: PngImageInfo? = null
        var seenIdat = false
        var seenIend = false
        var chunkIndex = 0
        val idatCompressed = ByteArrayOutputStream()

        while (cursor < bytes.size) {
            if (seenIend) {
                return PngValidationResult(valid = false, errorCode = "png_trailing_data")
            }
            if (cursor + 12 > bytes.size) {
                return PngValidationResult(valid = false, errorCode = "png_truncated")
            }
            val length = readIntBe(bytes, cursor)
            if (length < 0 || cursor.toLong() + 12L + length.toLong() > bytes.size.toLong()) {
                return PngValidationResult(valid = false, errorCode = "png_truncated")
            }
            val typeOffset = cursor + 4
            val dataOffset = cursor + 8
            val crcOffset = dataOffset + length

            for (i in 0 until 4) {
                val c = bytes[typeOffset + i].toInt() and 0xFF
                val isAlpha = (c in 65..90) || (c in 97..122)
                if (!isAlpha) {
                    return PngValidationResult(valid = false, errorCode = "png_bad_chunk")
                }
            }
            val chunkType = String(bytes, typeOffset, 4, Charsets.US_ASCII)

            val crc = CRC32()
            crc.update(bytes, typeOffset, 4 + length)
            val expectedCrc = crc.value.toInt()
            val actualCrc = readIntBe(bytes, crcOffset)
            if (expectedCrc != actualCrc) {
                return PngValidationResult(valid = false, errorCode = "png_bad_crc")
            }

            if (chunkIndex == 0 && chunkType != "IHDR") {
                return PngValidationResult(valid = false, errorCode = "png_missing_ihdr")
            }

            when (chunkType) {
                "IHDR" -> {
                    if (chunkIndex != 0 || length != 13) {
                        return PngValidationResult(valid = false, errorCode = "png_bad_ihdr")
                    }
                    val width = readIntBe(bytes, dataOffset)
                    val height = readIntBe(bytes, dataOffset + 4)
                    val bitDepth = bytes[dataOffset + 8].toInt() and 0xFF
                    val colorType = bytes[dataOffset + 9].toInt() and 0xFF
                    val compression = bytes[dataOffset + 10].toInt() and 0xFF
                    val filter = bytes[dataOffset + 11].toInt() and 0xFF
                    val interlace = bytes[dataOffset + 12].toInt() and 0xFF

                    if (width !in 1..MAX_DIMENSION || height !in 1..MAX_DIMENSION ||
                        width.toLong() * height.toLong() > 8_388_608L
                    ) {
                        return PngValidationResult(valid = false, errorCode = "png_bad_dimensions")
                    }
                    if (!isAllowedBitDepthAndColor(bitDepth, colorType) ||
                        compression != 0 || filter != 0 || interlace !in 0..1
                    ) {
                        return PngValidationResult(valid = false, errorCode = "png_bad_ihdr")
                    }
                    ihdrInfo = PngImageInfo(
                        width = width,
                        height = height,
                        bitDepth = bitDepth,
                        colorType = colorType,
                        interlaced = interlace == 1,
                        sizeBytes = bytes.size,
                    )
                }

                "IDAT" -> {
                    if (length > 0) {
                        seenIdat = true
                        idatCompressed.write(bytes, dataOffset, length)
                    }
                }

                "IEND" -> {
                    if (length != 0) {
                        return PngValidationResult(valid = false, errorCode = "png_bad_iend")
                    }
                    seenIend = true
                }
            }

            cursor = crcOffset + 4
            chunkIndex++
        }

        val info = ihdrInfo ?: return PngValidationResult(valid = false, errorCode = "png_missing_ihdr")
        if (!seenIdat) {
            return PngValidationResult(valid = false, errorCode = "png_missing_idat")
        }
        if (!seenIend) {
            return PngValidationResult(valid = false, errorCode = "png_missing_iend")
        }
        if (!verifyZlibStream(idatCompressed.toByteArray())) {
            return PngValidationResult(valid = false, errorCode = "png_bad_zlib")
        }
        return PngValidationResult(valid = true, info = info)
    }

    private fun verifyZlibStream(compressed: ByteArray): Boolean {
        if (compressed.size < 2) return false
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val scratch = ByteArray(16 * 1024)
            var totalInflated = 0L
            while (!inflater.finished()) {
                val n = inflater.inflate(scratch)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) return false
                    break
                }
                totalInflated += n
                if (totalInflated > MAX_INFLATED_VERIFY_BYTES) return false
            }
            inflater.finished() && totalInflated > 0L
        } catch (_: DataFormatException) {
            false
        } finally {
            inflater.end()
        }
    }

    private fun isAllowedBitDepthAndColor(bitDepth: Int, colorType: Int): Boolean = when (colorType) {
        0 -> bitDepth in setOf(1, 2, 4, 8, 16)
        2 -> bitDepth in setOf(8, 16)
        3 -> bitDepth in setOf(1, 2, 4, 8)
        4 -> bitDepth in setOf(8, 16)
        6 -> bitDepth in setOf(8, 16)
        else -> false
    }

    fun generateBannerPng(width: Int = RECOMMENDED_ICON0_WIDTH, height: Int = RECOMMENDED_ICON0_HEIGHT, rgb: Int = 0x2B5B84): ByteArray =
        encodeRgbaPng(width, height) { x, y ->
            val border = x < 4 || x >= width - 4 || y < 4 || y >= height - 4
            val stripe = (x + y) % 48 < 24
            val baseR = (rgb ushr 16) and 0xFF
            val baseG = (rgb ushr 8) and 0xFF
            val baseB = rgb and 0xFF
            val delta = if (border) 42 else if (stripe) 8 else 0
            val r = (baseR + delta).coerceIn(0, 255)
            val g = (baseG + delta).coerceIn(0, 255)
            val b = (baseB + delta).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

    fun generateTrophyIconPng(width: Int = RECOMMENDED_TROPHY_WIDTH, height: Int = RECOMMENDED_TROPHY_HEIGHT, accentRgb: Int): ByteArray =
        encodeRgbaPng(width, height) { x, y ->
            val cx = width / 2
            val cy = height / 2
            val dx = x - cx
            val dy = y - cy
            val radius = minOf(width, height) * 38 / 100
            val distSq = dx * dx + dy * dy
            val outerSq = radius * radius
            val innerSq = ((radius - 8).coerceAtLeast(1)) * ((radius - 8).coerceAtLeast(1))
            when {
                distSq > outerSq -> {
                    val darkR = ((accentRgb ushr 16) and 0xFF) / 5
                    val darkG = ((accentRgb ushr 8) and 0xFF) / 5
                    val darkB = (accentRgb and 0xFF) / 5
                    (0xFF shl 24) or (darkR shl 16) or (darkG shl 8) or darkB
                }
                distSq >= innerSq -> {
                    val hiR = (((accentRgb ushr 16) and 0xFF) + 45).coerceAtMost(255)
                    val hiG = (((accentRgb ushr 8) and 0xFF) + 45).coerceAtMost(255)
                    val hiB = ((accentRgb and 0xFF) + 45).coerceAtMost(255)
                    (0xFF shl 24) or (hiR shl 16) or (hiG shl 8) or hiB
                }
                else -> (0xFF shl 24) or (accentRgb and 0xFFFFFF)
            }
        }

    data class DecodedRgbaImage(
        val width: Int,
        val height: Int,
        val argbPixels: IntArray,
    )

    /**
     * Decodifica PNG 8-bit não entrelaçado (Grayscale, RGB, Grayscale+Alpha ou RGBA) em pixels ARGB
     * usando apenas JVM padrão (sem `java.awt` nem `android.*`).
     */
    fun decodeRgba8PureJvm(bytes: ByteArray): DecodedRgbaImage? {
        val validation = validate(bytes)
        val info = validation.info ?: return null
        if (!validation.valid || info.interlaced || info.bitDepth != 8) return null
        val channels = when (info.colorType) {
            0 -> 1
            2 -> 3
            4 -> 2
            6 -> 4
            else -> return null
        }

        val idatCompressed = ByteArrayOutputStream()
        var cursor = 8
        while (cursor + 12 <= bytes.size) {
            val len = readIntBe(bytes, cursor)
            if (len < 0 || cursor.toLong() + 12L + len.toLong() > bytes.size.toLong()) return null
            val type = String(bytes, cursor + 4, 4, Charsets.US_ASCII)
            if (type == "IDAT" && len > 0) {
                idatCompressed.write(bytes, cursor + 8, len)
            } else if (type == "IEND") {
                break
            }
            cursor += 12 + len
        }

        val bpp = channels
        val rowBytes = info.width * bpp
        val expectedInflated = info.height.toLong() * (1L + rowBytes.toLong())
        if (expectedInflated <= 0L || expectedInflated > MAX_INFLATED_VERIFY_BYTES.toLong()) return null

        val raw = inflateExact(idatCompressed.toByteArray(), expectedInflated.toInt()) ?: return null
        val prevRow = ByteArray(rowBytes)
        val curRow = ByteArray(rowBytes)
        val pixels = IntArray(info.width * info.height)

        var inOff = 0
        for (y in 0 until info.height) {
            val filterType = raw[inOff++].toInt() and 0xFF
            for (i in 0 until rowBytes) {
                val xByte = raw[inOff++].toInt() and 0xFF
                val a = if (i >= bpp) curRow[i - bpp].toInt() and 0xFF else 0
                val b = prevRow[i].toInt() and 0xFF
                val c = if (i >= bpp) prevRow[i - bpp].toInt() and 0xFF else 0
                val recon = when (filterType) {
                    0 -> xByte
                    1 -> (xByte + a) and 0xFF
                    2 -> (xByte + b) and 0xFF
                    3 -> (xByte + ((a + b) ushr 1)) and 0xFF
                    4 -> (xByte + paethPredictor(a, b, c)) and 0xFF
                    else -> return null
                }
                curRow[i] = recon.toByte()
            }

            val rowPxBase = y * info.width
            for (x in 0 until info.width) {
                val base = x * bpp
                val argb = when (info.colorType) {
                    0 -> {
                        val g = curRow[base].toInt() and 0xFF
                        (0xFF shl 24) or (g shl 16) or (g shl 8) or g
                    }
                    2 -> {
                        val r = curRow[base].toInt() and 0xFF
                        val g = curRow[base + 1].toInt() and 0xFF
                        val bl = curRow[base + 2].toInt() and 0xFF
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
                    }
                    4 -> {
                        val g = curRow[base].toInt() and 0xFF
                        val al = curRow[base + 1].toInt() and 0xFF
                        (al shl 24) or (g shl 16) or (g shl 8) or g
                    }
                    else -> {
                        val r = curRow[base].toInt() and 0xFF
                        val g = curRow[base + 1].toInt() and 0xFF
                        val bl = curRow[base + 2].toInt() and 0xFF
                        val al = curRow[base + 3].toInt() and 0xFF
                        (al shl 24) or (r shl 16) or (g shl 8) or bl
                    }
                }
                pixels[rowPxBase + x] = argb
            }
            System.arraycopy(curRow, 0, prevRow, 0, rowBytes)
        }
        return DecodedRgbaImage(info.width, info.height, pixels)
    }

    /**
     * Redimensiona um PNG 8-bit puro JVM (sem `java.awt` nem `android.*`), com opção de recorte
     * proporcional (`crop = true`) ou ajuste centralizado com transparência (`crop = false`).
     */
    fun resizePngPureJvm(
        bytes: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
        crop: Boolean = true,
    ): ByteArray? {
        require(targetWidth in 1..MAX_DIMENSION && targetHeight in 1..MAX_DIMENSION) {
            "Dimensões de destino inválidas"
        }
        val src = decodeRgba8PureJvm(bytes) ?: return null
        if (src.width == targetWidth && src.height == targetHeight) return bytes.copyOf()

        val sx = targetWidth.toFloat() / src.width.toFloat()
        val sy = targetHeight.toFloat() / src.height.toFloat()
        val scale = if (crop) maxOf(sx, sy) else minOf(sx, sy)
        val scaledW = (src.width * scale).coerceAtLeast(1f)
        val scaledH = (src.height * scale).coerceAtLeast(1f)
        val offsetX = (targetWidth - scaledW) / 2f
        val offsetY = (targetHeight - scaledH) / 2f

        return encodeRgbaPng(targetWidth, targetHeight) { dx, dy ->
            val fx = (dx + 0.5f - offsetX) / scale - 0.5f
            val fy = (dy + 0.5f - offsetY) / scale - 0.5f
            if (!crop && (fx < -0.5f || fy < -0.5f || fx >= src.width - 0.5f || fy >= src.height - 0.5f)) {
                0x00000000
            } else {
                sampleBilinear(src, fx, fy)
            }
        }
    }

    private fun sampleBilinear(src: DecodedRgbaImage, fx: Float, fy: Float): Int {
        val clampedX = fx.coerceIn(0f, (src.width - 1).toFloat())
        val clampedY = fy.coerceIn(0f, (src.height - 1).toFloat())
        val x0 = clampedX.toInt()
        val y0 = clampedY.toInt()
        val x1 = (x0 + 1).coerceAtMost(src.width - 1)
        val y1 = (y0 + 1).coerceAtMost(src.height - 1)
        val tx = clampedX - x0
        val ty = clampedY - y0

        val c00 = src.argbPixels[y0 * src.width + x0]
        val c10 = src.argbPixels[y0 * src.width + x1]
        val c01 = src.argbPixels[y1 * src.width + x0]
        val c11 = src.argbPixels[y1 * src.width + x1]

        fun lerpChannel(shift: Int): Int {
            val v00 = (c00 ushr shift) and 0xFF
            val v10 = (c10 ushr shift) and 0xFF
            val v01 = (c01 ushr shift) and 0xFF
            val v11 = (c11 ushr shift) and 0xFF
            val top = v00 + (v10 - v00) * tx
            val bot = v01 + (v11 - v01) * tx
            return (top + (bot - top) * ty).toInt().coerceIn(0, 255)
        }

        val a = lerpChannel(24)
        val r = lerpChannel(16)
        val g = lerpChannel(8)
        val b = lerpChannel(0)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun paethPredictor(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = kotlin.math.abs(p - a)
        val pb = kotlin.math.abs(p - b)
        val pc = kotlin.math.abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun inflateExact(compressed: ByteArray, expectedBytes: Int): ByteArray? {
        if (compressed.size < 2) return null
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val out = ByteArray(expectedBytes)
            var offset = 0
            while (offset < expectedBytes && !inflater.finished()) {
                val n = inflater.inflate(out, offset, expectedBytes - offset)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) return null
                    break
                }
                offset += n
            }
            if (offset == expectedBytes) out else null
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }

    private inline fun encodeRgbaPng(
        width: Int,
        height: Int,
        pixelArgb: (x: Int, y: Int) -> Int,
    ): ByteArray {
        require(width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION) { "Dimensões PNG inválidas" }
        val rowStride = 1 + width * 4
        val rawScanlines = ByteArray(height * rowStride)
        for (y in 0 until height) {
            val rowOffset = y * rowStride
            rawScanlines[rowOffset] = 0 // Filter type None
            for (x in 0 until width) {
                val argb = pixelArgb(x, y)
                val pxOff = rowOffset + 1 + x * 4
                rawScanlines[pxOff] = ((argb ushr 16) and 0xFF).toByte()
                rawScanlines[pxOff + 1] = ((argb ushr 8) and 0xFF).toByte()
                rawScanlines[pxOff + 2] = (argb and 0xFF).toByte()
                rawScanlines[pxOff + 3] = ((argb ushr 24) and 0xFF).toByte()
            }
        }

        val compressed = deflateBytes(rawScanlines)
        val out = ByteArrayOutputStream(64 + compressed.size)
        out.write(PNG_SIGNATURE)

        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(width)
            putInt(height)
            put(8.toByte()) // 8-bit
            put(6.toByte()) // RGBA
            put(0.toByte()) // Deflate
            put(0.toByte()) // Standard filter
            put(0.toByte()) // Non-interlaced
        }.array()

        writeChunk(out, "IHDR", ihdr)
        writeChunk(out, "IDAT", compressed)
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun deflateBytes(raw: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        return try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) out.write(buf, 0, count)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        require(typeBytes.size == 4)
        val lenBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array()
        out.write(lenBytes)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        val crcBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc.value.toInt()).array()
        out.write(crcBytes)
    }

    private fun readIntBe(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)
}
