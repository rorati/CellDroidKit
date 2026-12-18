package dev.celldroid.kit.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

enum class PackageMediaPreset(
    val fileName: String,
    val width: Int,
    val height: Int,
    val displayName: String,
) {
    ICON0("ICON0.PNG", 320, 176, "Ícone (ICON0 320×176)"),
    PIC1("PIC1.PNG", 1920, 1080, "Fundo (PIC1 1920×1080)"),
    PIC0("PIC0.PNG", 1000, 560, "Sobreposição (PIC0 1000×560)"),
}

enum class MediaScaleMode(val label: String) {
    CROP_CENTER("Preencher (recortar)"),
    FIT_CONTAIN("Ajustar (com bordas)"),
    STRETCH("Esticar"),
}

data class IntRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** Cálculos puros de enquadramento e amostragem para geração de artes sem dependências Android. */
object PackageMediaMath {
    fun computeSampleSize(srcWidth: Int, srcHeight: Int, reqWidth: Int, reqHeight: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
        var sample = 1
        val halfW = srcWidth / 2
        val halfH = srcHeight / 2
        while ((halfW / sample) >= reqWidth && (halfH / sample) >= reqHeight) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    /** Retorna o par `(srcRect, dstRect)` em pixels inteiros conforme [mode]. */
    fun computeDrawRects(
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
        mode: MediaScaleMode,
    ): Pair<IntRect, IntRect> {
        require(srcWidth > 0 && srcHeight > 0 && dstWidth > 0 && dstHeight > 0) {
            "Dimensões inválidas para enquadramento ($srcWidth×$srcHeight -> $dstWidth×$dstHeight)"
        }
        val fullSrc = IntRect(0, 0, srcWidth, srcHeight)
        val fullDst = IntRect(0, 0, dstWidth, dstHeight)
        return when (mode) {
            MediaScaleMode.STRETCH -> fullSrc to fullDst
            MediaScaleMode.CROP_CENTER -> {
                val targetAspect = dstWidth.toDouble() / dstHeight.toDouble()
                val srcAspect = srcWidth.toDouble() / srcHeight.toDouble()
                if (srcAspect > targetAspect) {
                    val cropW = (srcHeight.toDouble() * targetAspect).toInt().coerceIn(1, srcWidth)
                    val left = (srcWidth - cropW) / 2
                    IntRect(left, 0, left + cropW, srcHeight) to fullDst
                } else {
                    val cropH = (srcWidth.toDouble() / targetAspect).toInt().coerceIn(1, srcHeight)
                    val top = (srcHeight - cropH) / 2
                    IntRect(0, top, srcWidth, top + cropH) to fullDst
                }
            }
            MediaScaleMode.FIT_CONTAIN -> {
                val targetAspect = dstWidth.toDouble() / dstHeight.toDouble()
                val srcAspect = srcWidth.toDouble() / srcHeight.toDouble()
                if (srcAspect > targetAspect) {
                    val fitH = (dstWidth.toDouble() / srcAspect).toInt().coerceIn(1, dstHeight)
                    val top = (dstHeight - fitH) / 2
                    fullSrc to IntRect(0, top, dstWidth, top + fitH)
                } else {
                    val fitW = (dstHeight.toDouble() * srcAspect).toInt().coerceIn(1, dstWidth)
                    val left = (dstWidth - fitW) / 2
                    fullSrc to IntRect(left, 0, left + fitW, dstHeight)
                }
            }
        }
    }
}

data class MediaGenerateResult(
    val preset: PackageMediaPreset,
    val outputPath: String,
    val width: Int,
    val height: Int,
    val bytesWritten: Long,
)

/** Gerador local (on-device via `Bitmap` + `Canvas`) de `ICON0.PNG`, `PIC1.PNG` e `PIC0.PNG`. */
object PackageMediaGenerator {
    fun generateToFile(
        context: Context,
        sourceFile: File?,
        sourceUri: Uri?,
        preset: PackageMediaPreset,
        scaleMode: MediaScaleMode,
        outputDir: File,
        backgroundColor: Int = Color.BLACK,
    ): MediaGenerateResult {
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            throw IOException("Não foi possível criar a pasta de saída: ${outputDir.name}")
        }
        val destFile = File(outputDir, preset.fileName)
        val tmpFile = File.createTempFile(".${preset.fileName}.", ".tmp", outputDir)
        var rendered: Bitmap? = null
        try {
            rendered = renderBitmap(context, sourceFile, sourceUri, preset, scaleMode, backgroundColor)
            FileOutputStream(tmpFile).use { out ->
                check(rendered.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    "Falha ao codificar imagem PNG"
                }
            }
            replaceAtomically(tmpFile, destFile)
            return MediaGenerateResult(
                preset = preset,
                outputPath = destFile.absolutePath,
                width = preset.width,
                height = preset.height,
                bytesWritten = destFile.length(),
            )
        } finally {
            tmpFile.delete()
            rendered?.recycle()
        }
    }

    internal fun replaceAtomically(temporary: File, destination: File) {
        Files.move(
            temporary.toPath(), destination.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
        )
    }

    fun generateToSafTree(
        context: Context,
        sourceFile: File?,
        sourceUri: Uri?,
        preset: PackageMediaPreset,
        scaleMode: MediaScaleMode,
        treeUri: Uri,
        backgroundColor: Int = Color.BLACK,
    ): MediaGenerateResult {
        val tree = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("Pasta SAF inválida ou sem permissão persistida.")
        val original = tree.findFile(preset.fileName)
        if (original?.isDirectory == true) throw IOException("O destino é uma pasta.")
        val suffix = UUID.randomUUID()
        val doc = tree.createFile("image/png", if (original == null) preset.fileName else "tmp-$suffix.png")
            ?: throw IOException("Não foi possível criar ${preset.fileName} no destino SAF.")
        var rendered: Bitmap? = null
        var backupCreated = false
        try {
            rendered = renderBitmap(context, sourceFile, sourceUri, preset, scaleMode, backgroundColor)
            val stream = context.contentResolver.openOutputStream(doc.uri, "wt")
                ?: throw IOException("Não foi possível abrir ${preset.fileName} para escrita SAF.")
            stream.use { out ->
                check(rendered.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    "Falha ao codificar imagem PNG"
                }
            }
            val bytesWritten = doc.length()
            if (original != null) {
                // O SAF não garante substituição atômica. Mantenha o original até confirmar a troca.
                if (!original.renameTo("backup-$suffix.png")) {
                    throw IOException("O provedor não permite substituir a imagem com segurança.")
                }
                backupCreated = true
                if (!doc.renameTo(preset.fileName) || doc.name != preset.fileName) {
                    throw IOException("Não foi possível substituir a imagem no destino SAF.")
                }
                runCatching { original.delete() }
            }
            return MediaGenerateResult(
                preset = preset,
                outputPath = "SAF: ${preset.fileName}",
                width = preset.width,
                height = preset.height,
                bytesWritten = bytesWritten,
            )
        } catch (t: Throwable) {
            runCatching { doc.delete() }
            if (backupCreated && original != null && !runCatching { original.renameTo(preset.fileName) }.getOrDefault(false)) {
                throw IOException("Imagem original preservada em backup-$suffix.png.", t)
            }
            throw t
        } finally {
            rendered?.recycle()
        }
    }

    private fun renderBitmap(
        context: Context,
        sourceFile: File?,
        sourceUri: Uri?,
        preset: PackageMediaPreset,
        scaleMode: MediaScaleMode,
        backgroundColor: Int,
    ): Bitmap {
        require(sourceFile != null || sourceUri != null) { "Selecione uma imagem de origem." }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decodeOptions(context, sourceFile, sourceUri, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        require(rawW > 0 && rawH > 0) { "Arquivo de imagem inválido ou não suportado." }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = PackageMediaMath.computeSampleSize(rawW, rawH, preset.width * 2, preset.height * 2)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = decodeBitmap(context, sourceFile, sourceUri, decodeOpts)
            ?: throw IOException("Não foi possível decodificar a imagem selecionada.")
        return try {
            val outBitmap = Bitmap.createBitmap(preset.width, preset.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(outBitmap)
            if (preset != PackageMediaPreset.PIC0 || scaleMode == MediaScaleMode.FIT_CONTAIN) {
                canvas.drawColor(backgroundColor)
            } else {
                canvas.drawColor(Color.TRANSPARENT)
            }
            val (srcR, dstR) = PackageMediaMath.computeDrawRects(
                decoded.width, decoded.height, preset.width, preset.height, scaleMode,
            )
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                decoded,
                Rect(srcR.left, srcR.top, srcR.right, srcR.bottom),
                Rect(dstR.left, dstR.top, dstR.right, dstR.bottom),
                paint,
            )
            outBitmap
        } finally {
            decoded.recycle()
        }
    }

    private fun decodeOptions(context: Context, file: File?, uri: Uri?, opts: BitmapFactory.Options) {
        if (file != null) {
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } else if (uri != null) {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Não foi possível abrir a imagem selecionada.")
            input.use { BitmapFactory.decodeStream(it, null, opts) }
        }
    }

    private fun decodeBitmap(context: Context, file: File?, uri: Uri?, opts: BitmapFactory.Options): Bitmap? {
        if (file != null) {
            return BitmapFactory.decodeFile(file.absolutePath, opts)
        }
        if (uri != null) {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                return BitmapFactory.decodeStream(stream, null, opts)
            } ?: throw IOException("Não foi possível abrir a imagem selecionada.")
        }
        return null
    }
}
