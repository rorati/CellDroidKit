package dev.celldroid.kit.integration

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import dev.celldroid.core.io.MultiPartPkgSource
import java.io.File

/**
 * Contrato de integração com o app webMAN MOD para Android: envia um Pacote PKG gerado para
 * instalação remota no Console, com fallback para o compartilhamento padrão do sistema.
 */
object WebmanBridgeContract {
    const val ACTION_INSTALL_PKG = "com.webman.android.action.INSTALL_PKG"
    const val WMAN_PACKAGE_NAME = "com.webman.android"

    const val EXTRA_PKG_CONTENT_ID = "com.webman.android.extra.PKG_CONTENT_ID"
    const val EXTRA_PKG_TITLE_ID = "com.webman.android.extra.PKG_TITLE_ID"
    const val EXTRA_PKG_PATH = "com.webman.android.extra.PKG_PATH"
    const val EXTRA_IS_FAT32_SPLIT = "com.webman.android.extra.IS_FAT32_SPLIT"
    const val EXTRA_FAT32_PARTS_COUNT = "com.webman.android.extra.FAT32_PARTS_COUNT"

    const val PKG_MIME_TYPE = "application/octet-stream"
    const val CHOOSER_TITLE = "Enviar Pacote PKG"

    fun fileProviderAuthority(packageName: String): String = "$packageName.fileprovider"

    internal fun isShareableFile(file: File, privateRoots: List<File>): Boolean {
        val path = file.canonicalPath
        if (privateRoots.any { path.startsWith(it.canonicalPath + File.separator) }) return true
        if (!path.startsWith("/storage/")) return false
        val lower = path.lowercase()
        return listOf("/android/data", "/android/obb").none { lower.endsWith(it) || "$it/" in lower }
    }

    /** Extras enviados ao receptor (função pura, verificável em testes JVM). */
    fun buildExtras(
        pkgPath: String,
        contentId: String,
        titleId: String,
        isFat32Split: Boolean,
        partsCount: Int,
    ): Map<String, Any> = linkedMapOf(
        EXTRA_PKG_CONTENT_ID to contentId,
        EXTRA_PKG_TITLE_ID to titleId,
        EXTRA_PKG_PATH to pkgPath,
        EXTRA_IS_FAT32_SPLIT to isFat32Split,
        EXTRA_FAT32_PARTS_COUNT to if (isFat32Split) partsCount.coerceAtLeast(1) else 1,
    )

    /**
     * Monta a Intent de instalação via webMAN MOD (quando há receptor instalado) ou um seletor de
     * compartilhamento. Para pacotes divididos, todas as partes `.666NN` recebem permissão de leitura.
     */
    fun buildInstallOrShareIntent(
        context: Context,
        pkgFile: File,
        contentId: String,
        titleId: String,
        isFat32Split: Boolean,
        partsCount: Int,
    ): Intent {
        val authority = fileProviderAuthority(context.packageName)
        val files = if (isFat32Split) {
            MultiPartPkgSource.discoverParts(pkgFile).ifEmpty { listOf(pkgFile) }
        } else {
            listOf(pkgFile)
        }
        val privateRoots = listOf(context.filesDir, context.cacheDir)
        val uris: List<Uri> = files.map { f ->
            val canonical = f.canonicalFile
            require(isShareableFile(canonical, privateRoots) && canonical.isFile) {
                "Arquivo indisponível ou fora das pastas compartilháveis do CellDroidKit."
            }
            try {
                FileProvider.getUriForFile(context, authority, canonical)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("O arquivo está fora das pastas compartilháveis do CellDroidKit: ${f.name}", e)
            }
        }
        return buildInstallOrShareIntentFromUris(
            context, uris, pkgFile.name, pkgFile.absolutePath, contentId, titleId, isFat32Split, partsCount,
        )
    }

    fun buildInstallOrShareIntentFromUris(
        context: Context,
        uris: List<Uri>,
        displayName: String,
        pkgPath: String,
        contentId: String,
        titleId: String,
        isFat32Split: Boolean,
        partsCount: Int,
    ): Intent {
        require(uris.isNotEmpty() && uris.all { it.scheme == "content" && !it.authority.isNullOrBlank() }) {
            "Selecione documentos válidos para compartilhar."
        }
        require(if (isFat32Split) uris.size >= partsCount else uris.size == 1) { "Há partes ausentes no pacote." }
        val extras = buildExtras(pkgPath, contentId, titleId, isFat32Split, uris.size)

        val install = Intent(ACTION_INSTALL_PKG)
            .setDataAndType(uris.first(), PKG_MIME_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .applyExtras(extras)
        install.clipData = clipDataFor(uris)
        if (hasReceiver(context, install)) return install

        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND)
                .setType(PKG_MIME_TYPE)
                .putExtra(Intent.EXTRA_STREAM, uris.first())
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType(PKG_MIME_TYPE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        send.putExtra(Intent.EXTRA_TITLE, displayName)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .applyExtras(extras)
        send.clipData = clipDataFor(uris)
        return Intent.createChooser(send, CHOOSER_TITLE).apply {
            clipData = send.clipData
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun clipDataFor(uris: List<Uri>): ClipData {
        val clip = ClipData.newRawUri("pkg", uris.first())
        uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        return clip
    }

    private fun hasReceiver(context: Context, intent: Intent): Boolean = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0)).isNotEmpty()
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0).isNotEmpty()
        }
    }.getOrDefault(false)

    fun isWmanInstalled(context: Context): Boolean = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(WMAN_PACKAGE_NAME, PackageManager.PackageInfoFlags.of(0))
            true
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(WMAN_PACKAGE_NAME, 0)
            true
        }
    }.getOrElse {
        buildLaunchWmanIntent(context) != null
    }

    fun buildLaunchWmanIntent(context: Context): Intent? = runCatching {
        context.packageManager.getLaunchIntentForPackage(WMAN_PACKAGE_NAME)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }.getOrNull()

    private fun Intent.applyExtras(extras: Map<String, Any>): Intent = apply {
        extras.forEach { (key, value) ->
            when (value) {
                is String -> putExtra(key, value)
                is Boolean -> putExtra(key, value)
                is Int -> putExtra(key, value)
                else -> putExtra(key, value.toString())
            }
        }
    }
}

/** Instância ligada ao contexto do app, usada pelo repositório real. */
class WebmanBridge(private val context: Context) {
    fun buildInstallOrShareIntent(
        pkgFile: File,
        contentId: String,
        titleId: String,
        isFat32Split: Boolean,
        partsCount: Int,
    ): Intent = WebmanBridgeContract.buildInstallOrShareIntent(
        context.applicationContext ?: context, pkgFile, contentId, titleId, isFat32Split, partsCount,
    )

    fun buildInstallOrShareIntentFromUris(
        uris: List<Uri>,
        displayName: String,
        pkgPath: String,
        contentId: String,
        titleId: String,
        isFat32Split: Boolean,
        partsCount: Int,
    ): Intent = WebmanBridgeContract.buildInstallOrShareIntentFromUris(
        context.applicationContext ?: context, uris, displayName, pkgPath, contentId, titleId, isFat32Split, partsCount,
    )

    fun isWmanInstalled(): Boolean =
        WebmanBridgeContract.isWmanInstalled(context.applicationContext ?: context)

    fun buildLaunchWmanIntent(): Intent? =
        WebmanBridgeContract.buildLaunchWmanIntent(context.applicationContext ?: context)
}
