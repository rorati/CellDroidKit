package dev.celldroid.kit.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/** Compare the actual archive to the installed app before handing it to the system installer. */
internal object UpdatePackageVerifier {
    @Suppress("DEPRECATION")
    fun accepts(context: Context, file: File, version: String): Boolean {
        if (!file.isFile || !file.canonicalFile.toPath().startsWith(context.cacheDir.canonicalFile.toPath())) return false
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val current = pm.getPackageInfo(context.packageName, flags)
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
        fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
        fun PackageInfo.signers() = (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners
            else signatures)?.toSet().orEmpty()
        val installedKeys = current.signers()
        val info = archive.applicationInfo ?: return false
        return archive.packageName == current.packageName && archive.versionName == version &&
            archive.code() > current.code() && (info.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0 &&
            installedKeys.isNotEmpty() && installedKeys == archive.signers()
    }
}
