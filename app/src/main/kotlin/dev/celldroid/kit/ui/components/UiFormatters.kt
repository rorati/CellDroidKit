package dev.celldroid.kit.ui.components

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgSummaryUi
import java.io.File
import java.util.Locale

fun formatEta(etaSeconds: Long?): String {
    if (etaSeconds == null || etaSeconds < 0L) return "—"
    val hours = etaSeconds / 3600L
    val mins = (etaSeconds % 3600L) / 60L
    val secs = etaSeconds % 60L
    return when {
        hours > 0L -> String.format(Locale.ROOT, "%dh %02dm", hours, mins)
        mins > 0L -> String.format(Locale.ROOT, "%dm %02ds", mins, secs)
        else -> "${secs}s"
    }
}

fun formatSpeedMb(speedBytesPerSec: Double): String {
    if (speedBytesPerSec <= 0.0) return "—"
    val kbPerSec = speedBytesPerSec / 1024.0
    if (kbPerSec < 1024.0) {
        return String.format(Locale.ROOT, "%.0f KB/s", kbPerSec)
    }
    val mbPerSec = kbPerSec / 1024.0
    return String.format(Locale.ROOT, "%.1f MB/s", mbPerSec)
}

fun defaultUnpackFolder(defaultOutputDir: String, summary: PkgSummaryUi): File {
    val raw = summary.titleId.ifBlank { summary.fileName.substringBeforeLast('.') }
    val base = ContentIdValidator.sanitizeFileStem(raw, "pacote")
    return File(defaultOutputDir, "${base}_extraido")
}

fun defaultResignOutputFile(
    defaultOutputDir: String,
    sourceFile: File,
    targetMode: PkgOutputMode,
): File {
    val cleanBase = stripSplitOrPkgSuffix(sourceFile.name)
    val suffix = if (targetMode == PkgOutputMode.FINALIZED_HAN) "_finalizado.pkg" else "_padrao.pkg"
    return File(defaultOutputDir, "$cleanBase$suffix")
}

internal fun stripSplitOrPkgSuffix(name: String): String {
    val lower = name.lowercase(Locale.ROOT)
    val dot = lower.lastIndexOf('.')
    val withoutSplit = if (dot > 0 && lower.substring(dot + 1).let { it.length == 5 && it.startsWith("666") && it.all(Char::isDigit) }) {
        name.substring(0, dot)
    } else {
        name
    }
    return if (withoutSplit.lowercase(Locale.ROOT).endsWith(".pkg")) {
        withoutSplit.dropLast(4)
    } else {
        withoutSplit
    }
}

fun decodeImageBitmapOrNull(bytes: ByteArray?): ImageBitmap? {
    if (bytes == null || bytes.isEmpty()) return null
    return runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}

fun decodeImageDimensionsOrNull(bytes: ByteArray?): Pair<Int, Int>? {
    if (bytes == null || bytes.isEmpty()) return null
    return runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
    }.getOrNull()
}

fun decodeImageBitmapSampledOrNull(
    bytes: ByteArray?,
    maxWidth: Int,
    maxHeight: Int,
): ImageBitmap? {
    if (bytes == null || bytes.isEmpty() || maxWidth <= 0 || maxHeight <= 0) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        val halfW = w / 2
        val halfH = h / 2
        while ((halfW / sample) >= maxWidth && (halfH / sample) >= maxHeight) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1) }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        bmp.asImageBitmap()
    }.getOrNull()
}
