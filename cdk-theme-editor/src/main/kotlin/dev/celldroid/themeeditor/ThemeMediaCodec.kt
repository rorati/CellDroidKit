package dev.celldroid.themeeditor

import dev.celldroid.api.UiSeverity
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class PngImage(
    val width: Int,
    val height: Int,
    val pixelsArgb: IntArray,
    val hasAlphaChannel: Boolean,
) {
    init {
        require(width in 1..PurePngCodec.MAX_DIMENSION && height in 1..PurePngCodec.MAX_DIMENSION) {
            "Dimensões PNG inválidas: ${width}x$height"
        }
        require(pixelsArgb.size == width * height) {
            "Buffer de pixels incompatível com ${width}x$height"
        }
    }

    val hasTransparentPixels: Boolean by lazy {
        hasAlphaChannel && pixelsArgb.any { (it ushr 24) < 255 }
    }

    val isFullyTransparent: Boolean by lazy {
        hasAlphaChannel && pixelsArgb.isNotEmpty() && pixelsArgb.all { (it ushr 24) == 0 }
    }
}

/**
 * Codec e processador PNG 100% Kotlin/JVM puro (sem java.awt e sem android.graphics),
 * usado para inspeção de transparência, recorte, ajuste tonal, geração de modelos e testes JVM.
 */
object PurePngCodec {
    const val MAX_DIMENSION = 4096
    const val MAX_PIXELS = 8_388_608L
    private const val MAX_PNG_BYTES = 32 * 1024 * 1024

    val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun isPngPrefix(bytes: ByteArray): Boolean =
        bytes.size >= PNG_SIGNATURE.size && PNG_SIGNATURE.indices.all { bytes[it] == PNG_SIGNATURE[it] }

    /** Lê apenas o cabeçalho IHDR, mesmo se Width/Height forem inválidos (ex.: 0 ou > 4096). */
    fun peekHeaderDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 24 || !isPngPrefix(bytes)) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val ihdrLen = bb.getInt(8)
        if (ihdrLen != 13) return null
        if (bytes[12] != 'I'.code.toByte() || bytes[13] != 'H'.code.toByte() ||
            bytes[14] != 'D'.code.toByte() || bytes[15] != 'R'.code.toByte()
        ) return null
        return bb.getInt(16) to bb.getInt(20)
    }

    fun decode(bytes: ByteArray): PngImage {
        require(bytes.size in 33..MAX_PNG_BYTES) { "Tamanho PNG fora dos limites" }
        require(isPngPrefix(bytes)) { "Assinatura PNG ausente" }

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        var pos = 8
        var width = -1
        var height = -1
        var bitDepth = -1
        var colorType = -1
        var palette: ByteArray? = null
        var trns: ByteArray? = null
        val idatStream = ByteArrayOutputStream()
        var sawIhdr = false
        var sawIend = false

        while (pos < bytes.size) {
            require(bytes.size - pos >= 12) { "Chunk PNG truncado" }
            val len = bb.getInt(pos)
            require(len >= 0 && len <= bytes.size - pos - 12) { "Comprimento de chunk PNG inválido" }
            val typePos = pos + 4
            val dataPos = pos + 8
            val crcPos = dataPos + len
            val type = String(bytes, typePos, 4, Charsets.US_ASCII)

            val isCritical = type[0].isUpperCase()
            if (isCritical || type == "tRNS") {
                val crc = CRC32()
                crc.update(bytes, typePos, 4 + len)
                val expectedCrc = bb.getInt(crcPos).toLong() and 0xFFFFFFFFL
                require(crc.value == expectedCrc) { "CRC inválido no chunk PNG $type" }
            }

            if (!sawIhdr) {
                require(type == "IHDR" && len == 13) { "Chunk IHDR ausente ou inválido" }
                width = bb.getInt(dataPos)
                height = bb.getInt(dataPos + 4)
                require(width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION &&
                    width.toLong() * height.toLong() <= MAX_PIXELS
                ) { "Dimensões PNG fora dos limites: ${width}x$height" }
                bitDepth = bytes[dataPos + 8].toInt() and 0xFF
                colorType = bytes[dataPos + 9].toInt() and 0xFF
                val compression = bytes[dataPos + 10].toInt() and 0xFF
                val filter = bytes[dataPos + 11].toInt() and 0xFF
                val interlace = bytes[dataPos + 12].toInt() and 0xFF
                require(compression == 0 && filter == 0 && interlace == 0) {
                    "Modo PNG não suportado (interlace=$interlace)"
                }
                validateColorAndDepth(colorType, bitDepth)
                sawIhdr = true
            } else {
                when (type) {
                    "PLTE" -> {
                        require(len in 3..768 && len % 3 == 0) { "Paleta PLTE inválida" }
                        palette = bytes.copyOfRange(dataPos, dataPos + len)
                    }
                    "tRNS" -> {
                        trns = bytes.copyOfRange(dataPos, dataPos + len)
                    }
                    "IDAT" -> {
                        if (len > 0) idatStream.write(bytes, dataPos, len)
                    }
                    "IEND" -> {
                        require(len == 0) { "Chunk IEND inválido" }
                        sawIend = true
                        pos = crcPos + 4
                        break
                    }
                }
            }
            pos = crcPos + 4
        }

        require(sawIhdr && sawIend) { "Fluxo PNG incompleto (IEND ausente)" }
        if (colorType == 3) require(palette != null) { "PNG indexado sem PLTE" }

        val channels = when (colorType) {
            0 -> 1
            2 -> 3
            3 -> 1
            4 -> 2
            6 -> 4
            else -> throw IllegalArgumentException("ColorType PNG inválido: $colorType")
        }
        val bitsPerPixel = channels * bitDepth
        val bytesPerPixel = maxOf(1, (bitsPerPixel + 7) / 8)
        val stride = (width * bitsPerPixel + 7) / 8
        val expectedRawBytes = (stride + 1L) * height.toLong()
        require(expectedRawBytes <= MAX_PIXELS * 8L + MAX_DIMENSION) { "Buffer PNG descomprimido excessivo" }

        val rawScanlines = inflateExact(idatStream.toByteArray(), expectedRawBytes.toInt())
        val pixels = IntArray(width * height)
        val prevRow = ByteArray(stride)
        val currRow = ByteArray(stride)

        var srcOffset = 0
        for (y in 0 until height) {
            val filterType = rawScanlines[srcOffset++].toInt() and 0xFF
            System.arraycopy(rawScanlines, srcOffset, currRow, 0, stride)
            srcOffset += stride
            unfilterRow(filterType, currRow, prevRow, bytesPerPixel)
            decodeRowToArgb(
                row = currRow,
                width = width,
                bitDepth = bitDepth,
                colorType = colorType,
                palette = palette,
                trns = trns,
                out = pixels,
                outOffset = y * width,
            )
            System.arraycopy(currRow, 0, prevRow, 0, stride)
        }

        val hasAlpha = colorType == 4 || colorType == 6 || trns != null
        return PngImage(width = width, height = height, pixelsArgb = pixels, hasAlphaChannel = hasAlpha)
    }

    fun encode(image: PngImage, includeAlpha: Boolean = image.hasAlphaChannel): ByteArray {
        val w = image.width
        val h = image.height
        val channels = if (includeAlpha) 4 else 3
        val stride = w * channels
        val raw = ByteArray((stride + 1) * h)
        var dst = 0
        val px = image.pixelsArgb
        for (y in 0 until h) {
            // Filtro Sub (1) comprime gradientes e áreas sólidas significativamente melhor.
            raw[dst++] = 1
            var prevR = 0
            var prevG = 0
            var prevB = 0
            var prevA = 0
            val rowStart = y * w
            for (x in 0 until w) {
                val argb = px[rowStart + x]
                val a = (argb ushr 24) and 0xFF
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                raw[dst++] = (r - prevR).toByte()
                raw[dst++] = (g - prevG).toByte()
                raw[dst++] = (b - prevB).toByte()
                prevR = r
                prevG = g
                prevB = b
                if (includeAlpha) {
                    raw[dst++] = (a - prevA).toByte()
                    prevA = a
                }
            }
        }

        val compressed = deflateBytes(raw)
        val out = ByteArrayOutputStream(64 + compressed.size)
        out.write(PNG_SIGNATURE)

        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(w)
            putInt(h)
            put(8.toByte())
            put((if (includeAlpha) 6 else 2).toByte())
            put(0.toByte())
            put(0.toByte())
            put(0.toByte())
        }.array()
        writeChunk(out, "IHDR", ihdr)
        writeChunk(out, "IDAT", compressed)
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    fun transform(
        source: PngImage,
        targetWidth: Int,
        targetHeight: Int,
        fitMode: FitMode = FitMode.CROP,
        anchor: CropAnchor = CropAnchor.CENTER,
        trimPercent: Int = 0,
        brightness: Int = 0,
        contrast: Int = 0,
        flattenAlpha: Boolean = false,
        matteColorRgb: Int = 0x141824,
    ): PngImage {
        require(targetWidth in 1..MAX_DIMENSION && targetHeight in 1..MAX_DIMENSION &&
            targetWidth.toLong() * targetHeight.toLong() <= MAX_PIXELS
        ) { "Dimensão de destino inválida: ${targetWidth}x$targetHeight" }

        val clampedTrim = trimPercent.coerceIn(0, 45)
        val trimFactor = (100 - clampedTrim) / 100.0
        val trimmedW = (source.width * trimFactor).roundToInt().coerceIn(1, source.width)
        val trimmedH = (source.height * trimFactor).roundToInt().coerceIn(1, source.height)
        val trimX = anchorOffset(source.width - trimmedW, anchor, horizontal = true)
        val trimY = anchorOffset(source.height - trimmedH, anchor, horizontal = false)

        val outPixels = IntArray(targetWidth * targetHeight)
        val keepAlpha = source.hasAlphaChannel && !flattenAlpha
        val bgArgb = (0xFF shl 24) or (matteColorRgb and 0xFFFFFF)

        if (fitMode == FitMode.CROP) {
            val targetAspect = targetWidth.toDouble() / targetHeight.toDouble()
            val srcAspect = trimmedW.toDouble() / trimmedH.toDouble()
            val cropW: Int
            val cropH: Int
            if (srcAspect > targetAspect) {
                cropH = trimmedH
                cropW = (trimmedH * targetAspect).roundToInt().coerceIn(1, trimmedW)
            } else {
                cropW = trimmedW
                cropH = (trimmedW / targetAspect).roundToInt().coerceIn(1, trimmedH)
            }
            val cropX = trimX + anchorOffset(trimmedW - cropW, anchor, horizontal = true)
            val cropY = trimY + anchorOffset(trimmedH - cropH, anchor, horizontal = false)
            resampleBilinear(
                src = source,
                srcX = cropX,
                srcY = cropY,
                srcW = cropW,
                srcH = cropH,
                dst = outPixels,
                dstStride = targetWidth,
                dstX = 0,
                dstY = 0,
                dstW = targetWidth,
                dstH = targetHeight,
            )
        } else {
            val fill = if (keepAlpha) 0x00000000 else bgArgb
            outPixels.fill(fill)
            val scale = minOf(targetWidth.toDouble() / trimmedW, targetHeight.toDouble() / trimmedH)
            val drawW = (trimmedW * scale).roundToInt().coerceIn(1, targetWidth)
            val drawH = (trimmedH * scale).roundToInt().coerceIn(1, targetHeight)
            val dstX = anchorOffset(targetWidth - drawW, anchor, horizontal = true)
            val dstY = anchorOffset(targetHeight - drawH, anchor, horizontal = false)
            resampleBilinear(
                src = source,
                srcX = trimX,
                srcY = trimY,
                srcW = trimmedW,
                srcH = trimmedH,
                dst = outPixels,
                dstStride = targetWidth,
                dstX = dstX,
                dstY = dstY,
                dstW = drawW,
                dstH = drawH,
            )
        }

        val bDelta = (brightness.coerceIn(-100, 100) * 255) / 100
        val cClamped = contrast.coerceIn(-100, 100)
        val cFactor = (259.0 * (cClamped + 255.0)) / (255.0 * (259.0 - cClamped))
        val matteR = (matteColorRgb ushr 16) and 0xFF
        val matteG = (matteColorRgb ushr 8) and 0xFF
        val matteB = matteColorRgb and 0xFF

        if (bDelta != 0 || cClamped != 0 || flattenAlpha || !keepAlpha) {
            for (i in outPixels.indices) {
                val px = outPixels[i]
                var a = (px ushr 24) and 0xFF
                var r = (px ushr 16) and 0xFF
                var g = (px ushr 8) and 0xFF
                var b = px and 0xFF

                if (cClamped != 0 || bDelta != 0) {
                    r = (((r - 128) * cFactor) + 128.0 + bDelta).roundToInt().coerceIn(0, 255)
                    g = (((g - 128) * cFactor) + 128.0 + bDelta).roundToInt().coerceIn(0, 255)
                    b = (((b - 128) * cFactor) + 128.0 + bDelta).roundToInt().coerceIn(0, 255)
                }
                if (!keepAlpha) {
                    if (a < 255) {
                        val inv = 255 - a
                        r = (r * a + matteR * inv) / 255
                        g = (g * a + matteG * inv) / 255
                        b = (b * a + matteB * inv) / 255
                    }
                    a = 255
                }
                outPixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        return PngImage(
            width = targetWidth,
            height = targetHeight,
            pixelsArgb = outPixels,
            hasAlphaChannel = keepAlpha,
        )
    }

    /** Gera ícone PNG RGBA com transparência real ao redor de um emblema suave. */
    fun generateTemplateIconPng(width: Int = 128, height: Int = 128, accentRgb: Int = 0x3F8CFF): ByteArray {
        val pixels = IntArray(width * height)
        val cx = (width - 1) / 2.0
        val cy = (height - 1) / 2.0
        val radius = minOf(width, height) * 0.40
        val inner = radius * 0.58
        val baseR = (accentRgb ushr 16) and 0xFF
        val baseG = (accentRgb ushr 8) and 0xFF
        val baseB = accentRgb and 0xFF

        for (y in 0 until height) {
            val dy = y - cy
            val light = 1.0 - (y.toDouble() / height.coerceAtLeast(1)) * 0.28
            for (x in 0 until width) {
                val dx = x - cx
                val dist = sqrt(dx * dx + dy * dy)
                val alpha = when {
                    dist >= radius + 1.0 -> 0
                    dist > radius - 1.0 -> (((radius + 1.0 - dist) * 0.5) * 255.0).roundToInt().coerceIn(0, 255)
                    else -> 242
                }
                if (alpha == 0) {
                    pixels[y * width + x] = 0
                } else {
                    val highlight = if (abs(dist - inner) < radius * 0.09) 42 else 0
                    val r = (baseR * light + highlight).roundToInt().coerceIn(0, 255)
                    val g = (baseG * light + highlight).roundToInt().coerceIn(0, 255)
                    val b = (baseB * light + highlight).roundToInt().coerceIn(0, 255)
                    pixels[y * width + x] = (alpha shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return encode(PngImage(width, height, pixels, hasAlphaChannel = true), includeAlpha = true)
    }

    /** Gera papel de parede PNG RGB opaco (sem canal alfa) com gradiente limpo. */
    fun generateTemplateWallpaperPng(
        width: Int = 1920,
        height: Int = 1080,
        topRgb: Int = 0x101A2E,
        bottomRgb: Int = 0x264B7A,
    ): ByteArray {
        val pixels = IntArray(width * height)
        val r0 = (topRgb ushr 16) and 0xFF
        val g0 = (topRgb ushr 8) and 0xFF
        val b0 = topRgb and 0xFF
        val r1 = (bottomRgb ushr 16) and 0xFF
        val g1 = (bottomRgb ushr 8) and 0xFF
        val b1 = bottomRgb and 0xFF
        val denomY = (height - 1).coerceAtLeast(1)
        val denomX = (width - 1).coerceAtLeast(1)
        val xWave = IntArray(width) { x -> ((x * 24) / denomX) - 12 }

        for (y in 0 until height) {
            val baseR = r0 + ((r1 - r0) * y) / denomY
            val baseG = g0 + ((g1 - g0) * y) / denomY
            val baseB = b0 + ((b1 - b0) * y) / denomY
            val rowOffset = y * width
            for (x in 0 until width) {
                val w = xWave[x]
                val r = (baseR + w).coerceIn(0, 255)
                val g = (baseG + w).coerceIn(0, 255)
                val b = (baseB + w).coerceIn(0, 255)
                pixels[rowOffset + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return encode(PngImage(width, height, pixels, hasAlphaChannel = false), includeAlpha = false)
    }

    /** Gera efeito sonoro VAG ADPCM válido (cabeçalho de 48 bytes + 4 blocos de 16 bytes). */
    fun generateTemplateSoundVag(name: String = "se_cursor", sampleRateHz: Int = 22050): ByteArray {
        val adpcmSize = 64
        val out = ByteArray(48 + adpcmSize)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        "VAGp".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        bb.putInt(4, 3)
        bb.putInt(8, 0)
        bb.putInt(12, adpcmSize)
        bb.putInt(16, sampleRateHz.coerceIn(8000, 48000))
        val safeAscii = name.filter { it.code in 32..126 }.take(15).toByteArray(Charsets.US_ASCII)
        safeAscii.copyInto(out, 32)
        // 4 blocos ADPCM suaves (o último bloco marca fim de stream com flag 0x07).
        for (block in 0 until 4) {
            val base = 48 + block * 16
            out[base] = 0x0C
            out[base + 1] = if (block == 3) 0x07 else 0x00
            for (i in 2 until 16) {
                out[base + i] = if (block < 2) 0x1F else 0x00
            }
        }
        return out
    }

    private fun anchorOffset(slack: Int, anchor: CropAnchor, horizontal: Boolean): Int {
        if (slack <= 0) return 0
        return if (horizontal) {
            when (anchor) {
                CropAnchor.LEFT -> 0
                CropAnchor.RIGHT -> slack
                else -> slack / 2
            }
        } else {
            when (anchor) {
                CropAnchor.TOP -> 0
                CropAnchor.BOTTOM -> slack
                else -> slack / 2
            }
        }
    }

    private fun resampleBilinear(
        src: PngImage,
        srcX: Int,
        srcY: Int,
        srcW: Int,
        srcH: Int,
        dst: IntArray,
        dstStride: Int,
        dstX: Int,
        dstY: Int,
        dstW: Int,
        dstH: Int,
    ) {
        val spx = src.pixelsArgb
        val sw = src.width
        val maxSrcX = (srcX + srcW - 1).coerceIn(0, src.width - 1)
        val maxSrcY = (srcY + srcH - 1).coerceIn(0, src.height - 1)

        for (y in 0 until dstH) {
            val fy = if (dstH <= 1) srcY.toDouble() else srcY + (y + 0.5) * srcH / dstH - 0.5
            val y0 = fy.toInt().coerceIn(srcY, maxSrcY)
            val y1 = (y0 + 1).coerceIn(srcY, maxSrcY)
            val wy = (fy - y0).coerceIn(0.0, 1.0)
            val invWy = 1.0 - wy
            val dstRow = (dstY + y) * dstStride + dstX

            for (x in 0 until dstW) {
                val fx = if (dstW <= 1) srcX.toDouble() else srcX + (x + 0.5) * srcW / dstW - 0.5
                val x0 = fx.toInt().coerceIn(srcX, maxSrcX)
                val x1 = (x0 + 1).coerceIn(srcX, maxSrcX)
                val wx = (fx - x0).coerceIn(0.0, 1.0)
                val invWx = 1.0 - wx

                val c00 = spx[y0 * sw + x0]
                val c10 = spx[y0 * sw + x1]
                val c01 = spx[y1 * sw + x0]
                val c11 = spx[y1 * sw + x1]

                val w00 = invWx * invWy
                val w10 = wx * invWy
                val w01 = invWx * wy
                val w11 = wx * wy

                val a = (
                    ((c00 ushr 24) and 0xFF) * w00 +
                        ((c10 ushr 24) and 0xFF) * w10 +
                        ((c01 ushr 24) and 0xFF) * w01 +
                        ((c11 ushr 24) and 0xFF) * w11
                    ).roundToInt().coerceIn(0, 255)
                val r = (
                    ((c00 ushr 16) and 0xFF) * w00 +
                        ((c10 ushr 16) and 0xFF) * w10 +
                        ((c01 ushr 16) and 0xFF) * w01 +
                        ((c11 ushr 16) and 0xFF) * w11
                    ).roundToInt().coerceIn(0, 255)
                val g = (
                    ((c00 ushr 8) and 0xFF) * w00 +
                        ((c10 ushr 8) and 0xFF) * w10 +
                        ((c01 ushr 8) and 0xFF) * w01 +
                        ((c11 ushr 8) and 0xFF) * w11
                    ).roundToInt().coerceIn(0, 255)
                val b = (
                    (c00 and 0xFF) * w00 +
                        (c10 and 0xFF) * w10 +
                        (c01 and 0xFF) * w01 +
                        (c11 and 0xFF) * w11
                    ).roundToInt().coerceIn(0, 255)
                dst[dstRow + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun validateColorAndDepth(colorType: Int, bitDepth: Int) {
        val valid = when (colorType) {
            0 -> bitDepth in listOf(1, 2, 4, 8, 16)
            2 -> bitDepth in listOf(8, 16)
            3 -> bitDepth in listOf(1, 2, 4, 8)
            4 -> bitDepth in listOf(8, 16)
            6 -> bitDepth in listOf(8, 16)
            else -> false
        }
        require(valid) { "Combinação PNG inválida: colorType=$colorType bitDepth=$bitDepth" }
    }

    private fun unfilterRow(filterType: Int, curr: ByteArray, prev: ByteArray, bpp: Int) {
        when (filterType) {
            0 -> Unit
            1 -> for (i in bpp until curr.size) {
                curr[i] = ((curr[i].toInt() and 0xFF) + (curr[i - bpp].toInt() and 0xFF)).toByte()
            }
            2 -> for (i in curr.indices) {
                curr[i] = ((curr[i].toInt() and 0xFF) + (prev[i].toInt() and 0xFF)).toByte()
            }
            3 -> for (i in curr.indices) {
                val left = if (i >= bpp) curr[i - bpp].toInt() and 0xFF else 0
                val up = prev[i].toInt() and 0xFF
                curr[i] = ((curr[i].toInt() and 0xFF) + ((left + up) ushr 1)).toByte()
            }
            4 -> for (i in curr.indices) {
                val a = if (i >= bpp) curr[i - bpp].toInt() and 0xFF else 0
                val b = prev[i].toInt() and 0xFF
                val c = if (i >= bpp) prev[i - bpp].toInt() and 0xFF else 0
                val p = a + b - c
                val pa = abs(p - a)
                val pb = abs(p - b)
                val pc = abs(p - c)
                val pr = when {
                    pa <= pb && pa <= pc -> a
                    pb <= pc -> b
                    else -> c
                }
                curr[i] = ((curr[i].toInt() and 0xFF) + pr).toByte()
            }
            else -> throw IllegalArgumentException("Filtro PNG inválido: $filterType")
        }
    }

    private fun decodeRowToArgb(
        row: ByteArray,
        width: Int,
        bitDepth: Int,
        colorType: Int,
        palette: ByteArray?,
        trns: ByteArray?,
        out: IntArray,
        outOffset: Int,
    ) {
        when (colorType) {
            6 -> {
                val step = if (bitDepth == 16) 8 else 4
                for (x in 0 until width) {
                    val o = x * step
                    val r = row[o].toInt() and 0xFF
                    val g = row[o + (step / 4)].toInt() and 0xFF
                    val b = row[o + 2 * (step / 4)].toInt() and 0xFF
                    val a = row[o + 3 * (step / 4)].toInt() and 0xFF
                    out[outOffset + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            2 -> {
                val step = if (bitDepth == 16) 6 else 3
                val trR = if (trns != null && trns.size >= 6) trns[0].toInt() and 0xFF else -1
                val trG = if (trns != null && trns.size >= 6) trns[2].toInt() and 0xFF else -1
                val trB = if (trns != null && trns.size >= 6) trns[4].toInt() and 0xFF else -1
                for (x in 0 until width) {
                    val o = x * step
                    val r = row[o].toInt() and 0xFF
                    val g = row[o + (step / 3)].toInt() and 0xFF
                    val b = row[o + 2 * (step / 3)].toInt() and 0xFF
                    val a = if (r == trR && g == trG && b == trB) 0 else 255
                    out[outOffset + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            4 -> {
                val step = if (bitDepth == 16) 4 else 2
                for (x in 0 until width) {
                    val o = x * step
                    val v = row[o].toInt() and 0xFF
                    val a = row[o + (step / 2)].toInt() and 0xFF
                    out[outOffset + x] = (a shl 24) or (v shl 16) or (v shl 8) or v
                }
            }
            0 -> {
                val trGray = if (trns != null && trns.size >= 2) trns[1].toInt() and 0xFF else -1
                for (x in 0 until width) {
                    val rawSample = readPackedSample(row, x, bitDepth)
                    val maxSample = if (bitDepth == 16) 255 else (1 shl bitDepth) - 1
                    val v = (rawSample * 255) / maxSample.coerceAtLeast(1)
                    val a = if (rawSample == trGray) 0 else 255
                    out[outOffset + x] = (a shl 24) or (v shl 16) or (v shl 8) or v
                }
            }
            3 -> {
                val pal = requireNotNull(palette)
                val palEntries = pal.size / 3
                for (x in 0 until width) {
                    val idx = readPackedSample(row, x, bitDepth)
                    require(idx in 0 until palEntries) { "Índice de paleta fora dos limites: $idx" }
                    val r = pal[idx * 3].toInt() and 0xFF
                    val g = pal[idx * 3 + 1].toInt() and 0xFF
                    val b = pal[idx * 3 + 2].toInt() and 0xFF
                    val a = if (trns != null && idx < trns.size) trns[idx].toInt() and 0xFF else 255
                    out[outOffset + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
    }

    private fun readPackedSample(row: ByteArray, x: Int, bitDepth: Int): Int = when (bitDepth) {
        16 -> row[x * 2].toInt() and 0xFF
        8 -> row[x].toInt() and 0xFF
        4 -> {
            val byteVal = row[x / 2].toInt() and 0xFF
            if (x % 2 == 0) (byteVal ushr 4) and 0x0F else byteVal and 0x0F
        }
        2 -> {
            val byteVal = row[x / 4].toInt() and 0xFF
            val shift = 6 - (x % 4) * 2
            (byteVal ushr shift) and 0x03
        }
        1 -> {
            val byteVal = row[x / 8].toInt() and 0xFF
            val shift = 7 - (x % 8)
            (byteVal ushr shift) and 0x01
        }
        else -> throw IllegalArgumentException("bitDepth inválido: $bitDepth")
    }

    private fun inflateExact(compressed: ByteArray, expectedSize: Int): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(compressed)
            val out = ByteArray(expectedSize)
            var offset = 0
            while (offset < expectedSize && !inflater.finished()) {
                val n = inflater.inflate(out, offset, expectedSize - offset)
                require(n > 0 || inflater.finished()) { "Dados IDAT truncados" }
                offset += n
            }
            require(offset == expectedSize) { "Scanlines PNG incompletas ($offset != $expectedSize)" }
            return out
        } catch (e: DataFormatException) {
            throw IllegalArgumentException("Fluxo zlib do PNG corrompido", e)
        } finally {
            inflater.end()
        }
    }

    private fun deflateBytes(raw: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream(minOf(raw.size, 64 * 1024).coerceAtLeast(256))
            val buf = ByteArray(16 * 1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val lenBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array()
        out.write(lenBytes)
        out.write(typeBytes)
        if (data.isNotEmpty()) out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        if (data.isNotEmpty()) crc.update(data)
        val crcBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc.value.toInt()).array()
        out.write(crcBytes)
    }
}

object ThemeAssetValidator {
    private val JPG_PREFIX = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val VAG_PREFIX = "VAGp".toByteArray(Charsets.US_ASCII)
    private val GIM_LE = "MIG.".toByteArray(Charsets.US_ASCII)
    private val GIM_BE = ".GIM".toByteArray(Charsets.US_ASCII)

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun detectFormatKind(bytes: ByteArray): String = when {
        PurePngCodec.isPngPrefix(bytes) -> "PNG"
        matchesPrefix(bytes, JPG_PREFIX) -> "JPEG"
        matchesPrefix(bytes, GIM_LE) || matchesPrefix(bytes, GIM_BE) -> "GIM"
        matchesPrefix(bytes, VAG_PREFIX) -> "VAG"
        else -> "UNKNOWN"
    }

    fun extensionForKind(kind: String): String = when (kind.uppercase()) {
        "PNG" -> "png"
        "JPEG" -> "jpg"
        "GIM" -> "gim"
        "VAG" -> "vag"
        else -> "bin"
    }

    fun validate(
        bytes: ByteArray,
        category: ThemeAssetCategory,
        attrName: String = "",
        isOriginalUntouched: Boolean = false,
    ): AssetValidationReport {
        val kind = detectFormatKind(bytes)
        val issues = mutableListOf<AssetIssue>()

        if (bytes.isEmpty()) {
            return AssetValidationReport(
                formatKind = "UNKNOWN",
                validFormat = false,
                issues = listOf(AssetIssue("format", "val.formatInvalid", "0 B", UiSeverity.ERROR)),
            )
        }

        // Verifica compatibilidade entre formato e categoria do recurso.
        val compatibleKind = when (category) {
            ThemeAssetCategory.SOUND -> kind == "VAG"
            ThemeAssetCategory.PREVIEW, ThemeAssetCategory.ICON, ThemeAssetCategory.POINTER ->
                kind == "PNG" || kind == "GIM" || kind == "JPEG"
            ThemeAssetCategory.BACKGROUND -> kind == "JPEG" || kind == "PNG" || kind == "GIM"
            ThemeAssetCategory.OTHER -> kind != "UNKNOWN"
        }
        if (!compatibleKind) {
            return AssetValidationReport(
                formatKind = kind,
                validFormat = false,
                issues = listOf(AssetIssue("format", "val.formatInvalid", "$kind -> $category", UiSeverity.ERROR)),
            )
        }

        return when (kind) {
            "PNG" -> validatePng(bytes, category, attrName, issues)
            "JPEG" -> validateJpeg(bytes, category, attrName, isOriginalUntouched, issues)
            "GIM" -> validateGim(bytes, issues)
            "VAG" -> validateVag(bytes, issues)
            else -> AssetValidationReport(
                formatKind = kind,
                validFormat = false,
                issues = listOf(AssetIssue("format", "val.formatInvalid", kind, UiSeverity.ERROR)),
            )
        }
    }

    private fun validatePng(
        bytes: ByteArray,
        category: ThemeAssetCategory,
        attrName: String,
        issues: MutableList<AssetIssue>,
    ): AssetValidationReport {
        val headerDims = PurePngCodec.peekHeaderDimensions(bytes)
        if (headerDims != null) {
            val (hw, hh) = headerDims
            if (hw <= 0 || hh <= 0 || hw > PurePngCodec.MAX_DIMENSION || hh > PurePngCodec.MAX_DIMENSION ||
                hw.toLong() * hh.toLong() > PurePngCodec.MAX_PIXELS
            ) {
                issues += AssetIssue("dimensions", "val.dimensionsInvalid", "${hw}x$hh", UiSeverity.ERROR)
                return AssetValidationReport(
                    formatKind = "PNG",
                    validFormat = false,
                    widthPx = hw,
                    heightPx = hh,
                    issues = issues,
                )
            }
        }

        val decoded = runCatching { PurePngCodec.decode(bytes) }.getOrElse { err ->
            // Se o cabeçalho IHDR existe com dimensões válidas mas o resto foi truncado (ex.: fixture sintético sem IEND).
            issues += AssetIssue("format", "val.formatInvalid", err.message.orEmpty(), UiSeverity.ERROR)
            return AssetValidationReport(
                formatKind = "PNG",
                validFormat = false,
                widthPx = headerDims?.first,
                heightPx = headerDims?.second,
                issues = issues,
            )
        }

        issues += AssetIssue("format", "val.formatOk", "PNG ${decoded.width}×${decoded.height}", UiSeverity.SUCCESS)
        checkImageDimensions(decoded.width, decoded.height, category, attrName, issues)

        when (category) {
            ThemeAssetCategory.BACKGROUND -> {
                if (decoded.hasTransparentPixels) {
                    issues += AssetIssue("alpha", "val.alphaBgError", "RGBA", UiSeverity.ERROR)
                } else {
                    issues += AssetIssue("alpha", "val.alphaOk", "RGB", UiSeverity.SUCCESS)
                }
            }
            ThemeAssetCategory.PREVIEW, ThemeAssetCategory.ICON, ThemeAssetCategory.POINTER -> {
                when {
                    decoded.isFullyTransparent ->
                        issues += AssetIssue("alpha", "val.alphaInvisibleWarn", "0", UiSeverity.WARNING)
                    !decoded.hasAlphaChannel ->
                        issues += AssetIssue("alpha", "val.alphaIconWarn", "RGB", UiSeverity.WARNING)
                    else ->
                        issues += AssetIssue("alpha", "val.alphaOk", "RGBA", UiSeverity.SUCCESS)
                }
            }
            else -> Unit
        }

        return AssetValidationReport(
            formatKind = "PNG",
            validFormat = true,
            widthPx = decoded.width,
            heightPx = decoded.height,
            hasAlphaChannel = decoded.hasAlphaChannel,
            hasTransparentPixels = decoded.hasTransparentPixels,
            isFullyTransparent = decoded.isFullyTransparent,
            issues = issues,
        )
    }

    private fun validateJpeg(
        bytes: ByteArray,
        category: ThemeAssetCategory,
        attrName: String,
        isOriginalUntouched: Boolean,
        issues: MutableList<AssetIssue>,
    ): AssetValidationReport {
        val hasEoi = bytes.size >= 4 &&
            bytes[bytes.size - 2] == 0xFF.toByte() &&
            bytes[bytes.size - 1] == 0xD9.toByte()
        if (!hasEoi) {
            issues += AssetIssue("format", "val.formatInvalid", "JPEG EOI", UiSeverity.ERROR)
            return AssetValidationReport(formatKind = "JPEG", validFormat = false, issues = issues)
        }

        val dims = inspectJpegDimensions(bytes)
        if (dims == null) {
            if (isOriginalUntouched) {
                issues += AssetIssue("format", "val.formatOk", "JPEG", UiSeverity.INFO)
                return AssetValidationReport(formatKind = "JPEG", validFormat = true, issues = issues)
            }
            issues += AssetIssue("format", "val.formatInvalid", "JPEG SOF", UiSeverity.ERROR)
            return AssetValidationReport(formatKind = "JPEG", validFormat = false, issues = issues)
        }

        val (w, h) = dims
        if (w !in 1..PurePngCodec.MAX_DIMENSION || h !in 1..PurePngCodec.MAX_DIMENSION ||
            w.toLong() * h.toLong() > PurePngCodec.MAX_PIXELS
        ) {
            issues += AssetIssue("dimensions", "val.dimensionsInvalid", "${w}x$h", UiSeverity.ERROR)
            return AssetValidationReport(formatKind = "JPEG", validFormat = false, widthPx = w, heightPx = h, issues = issues)
        }

        issues += AssetIssue("format", "val.formatOk", "JPEG ${w}×$h", UiSeverity.SUCCESS)
        checkImageDimensions(w, h, category, attrName, issues)
        if (category in setOf(ThemeAssetCategory.ICON, ThemeAssetCategory.POINTER, ThemeAssetCategory.PREVIEW)) {
            issues += AssetIssue("alpha", "val.alphaIconWarn", "JPEG", UiSeverity.WARNING)
        } else {
            issues += AssetIssue("alpha", "val.alphaOk", "JPEG", UiSeverity.SUCCESS)
        }
        return AssetValidationReport(
            formatKind = "JPEG",
            validFormat = true,
            widthPx = w,
            heightPx = h,
            issues = issues,
        )
    }

    private fun validateGim(bytes: ByteArray, issues: MutableList<AssetIssue>): AssetValidationReport {
        if (bytes.size < 32) {
            issues += AssetIssue("format", "val.formatInvalid", "GIM < 32 B", UiSeverity.ERROR)
            return AssetValidationReport(formatKind = "GIM", validFormat = false, issues = issues)
        }
        val order = if (bytes[0] == 'M'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        val declaredTotal = 16L + (ByteBuffer.wrap(bytes).order(order).getInt(20).toLong() and 0xFFFFFFFFL)
        if (declaredTotal < 32L || declaredTotal > bytes.size.toLong()) {
            issues += AssetIssue("format", "val.formatInvalid", "GIM $declaredTotal B", UiSeverity.ERROR)
            return AssetValidationReport(formatKind = "GIM", validFormat = false, issues = issues)
        }
        issues += AssetIssue("format", "val.formatOk", "GIM (${bytes.size} B)", UiSeverity.SUCCESS)
        return AssetValidationReport(formatKind = "GIM", validFormat = true, issues = issues)
    }

    private fun validateVag(bytes: ByteArray, issues: MutableList<AssetIssue>): AssetValidationReport {
        if (bytes.size < 64) {
            issues += AssetIssue("format", "val.formatInvalid", "VAG < 64 B", UiSeverity.ERROR)
            return AssetValidationReport(formatKind = "VAG", validFormat = false, issues = issues)
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val dataSize = bb.getInt(12).toLong() and 0xFFFFFFFFL
        val sampleRate = bb.getInt(16)
        if (dataSize <= 0L || 48L + dataSize > bytes.size.toLong() || sampleRate !in 4000..96000) {
            issues += AssetIssue("format", "val.formatInvalid", "VAG ${sampleRate}Hz", UiSeverity.ERROR)
            return AssetValidationReport(formatKind = "VAG", validFormat = false, issues = issues)
        }
        // Cada bloco ADPCM de 16 bytes decodifica 28 amostras PCM mono.
        val samples = (dataSize / 16L) * 28L
        val durationMs = (samples * 1000L) / sampleRate.toLong()
        issues += AssetIssue("format", "val.formatOk", "VAG ${sampleRate} Hz · ${durationMs} ms", UiSeverity.SUCCESS)
        return AssetValidationReport(
            formatKind = "VAG",
            validFormat = true,
            sampleRateHz = sampleRate,
            durationMs = durationMs,
            issues = issues,
        )
    }

    private fun checkImageDimensions(
        width: Int,
        height: Int,
        category: ThemeAssetCategory,
        attrName: String,
        issues: MutableList<AssetIssue>,
    ) {
        val attrLower = attrName.lowercase()
        when (category) {
            ThemeAssetCategory.PREVIEW -> {
                if (width !in 16..512 || height !in 16..512) {
                    issues += AssetIssue("dimensions", "val.dimensionsInvalid", "${width}×$height", UiSeverity.ERROR)
                } else if (width != 64 || height != 64) {
                    issues += AssetIssue("dimensions", "val.dimensionsNonStandard", "${width}×$height (64×64)", UiSeverity.WARNING)
                } else {
                    issues += AssetIssue("dimensions", "val.dimensionsOk", "64×64", UiSeverity.SUCCESS)
                }
            }
            ThemeAssetCategory.ICON -> {
                if (width !in 16..512 || height !in 16..512) {
                    issues += AssetIssue("dimensions", "val.dimensionsInvalid", "${width}×$height", UiSeverity.ERROR)
                } else if ((width == 128 && height == 128) || (width == 64 && height == 64)) {
                    issues += AssetIssue("dimensions", "val.dimensionsOk", "${width}×$height", UiSeverity.SUCCESS)
                } else {
                    issues += AssetIssue("dimensions", "val.dimensionsNonStandard", "${width}×$height (128×128)", UiSeverity.WARNING)
                }
            }
            ThemeAssetCategory.POINTER -> {
                if (width !in 16..256 || height !in 16..256) {
                    issues += AssetIssue("dimensions", "val.dimensionsInvalid", "${width}×$height", UiSeverity.ERROR)
                } else if ((width == 48 && height == 48) || (width == 64 && height == 64)) {
                    issues += AssetIssue("dimensions", "val.dimensionsOk", "${width}×$height", UiSeverity.SUCCESS)
                } else {
                    issues += AssetIssue("dimensions", "val.dimensionsNonStandard", "${width}×$height (64×64)", UiSeverity.WARNING)
                }
            }
            ThemeAssetCategory.BACKGROUND -> {
                if (width !in 64..3840 || height !in 64..2160) {
                    issues += AssetIssue("dimensions", "val.dimensionsInvalid", "${width}×$height", UiSeverity.ERROR)
                } else {
                    val standardSd = (width == 640 && height == 480) || (width == 720 && height in listOf(480, 576))
                    val standardHd = (width == 1920 && height == 1080) || (width == 1280 && height == 720)
                    val ok = when (attrLower) {
                        "sd" -> standardSd
                        "hd" -> standardHd
                        else -> standardHd || standardSd
                    }
                    if (ok) {
                        issues += AssetIssue("dimensions", "val.dimensionsOk", "${width}×$height", UiSeverity.SUCCESS)
                    } else {
                        issues += AssetIssue("dimensions", "val.dimensionsNonStandard", "${width}×$height", UiSeverity.WARNING)
                    }
                }
            }
            else -> {
                issues += AssetIssue("dimensions", "val.dimensionsOk", "${width}×$height", UiSeverity.SUCCESS)
            }
        }
    }

    fun inspectJpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 11 || !matchesPrefix(bytes, JPG_PREFIX)) return null
        var pos = 2
        while (pos + 4 < bytes.size) {
            if (bytes[pos] != 0xFF.toByte()) {
                pos++
                continue
            }
            while (pos < bytes.size && bytes[pos] == 0xFF.toByte()) pos++
            if (pos >= bytes.size) break
            val marker = bytes[pos].toInt() and 0xFF
            pos++
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (marker == 0xD9 || marker == 0xDA) break
            if (pos + 2 > bytes.size) break
            val segLen = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > bytes.size) break
            val isSof = marker in listOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)
            if (isSof && segLen >= 7) {
                val h = ((bytes[pos + 3].toInt() and 0xFF) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
                val w = ((bytes[pos + 5].toInt() and 0xFF) shl 8) or (bytes[pos + 6].toInt() and 0xFF)
                return w to h
            }
            pos += segLen
        }
        return null
    }

    private fun matchesPrefix(data: ByteArray, magic: ByteArray): Boolean =
        data.size >= magic.size && magic.indices.all { data[it] == magic[it] }
}
