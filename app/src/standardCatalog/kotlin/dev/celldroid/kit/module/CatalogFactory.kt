package dev.celldroid.kit.module

import android.content.Context
import java.io.File

internal fun catalogClient(context: Context, verifier: CdkSignatureVerifier): GithubReleaseCatalogClient =
    CatalogFactory.createCatalogClient(context, verifier)

object CatalogFactory {
    fun createCatalogClient(context: Context, verifier: CdkSignatureVerifier): GithubReleaseCatalogClient =
        GithubReleaseCatalogClient(
            verifier = verifier,
            cacheDir = File(context.noBackupFilesDir, GithubReleaseCatalogClient.CACHE_DIR_NAME),
            legacyCacheDir = File(context.cacheDir, GithubReleaseCatalogClient.CACHE_DIR_NAME),
        )
}
