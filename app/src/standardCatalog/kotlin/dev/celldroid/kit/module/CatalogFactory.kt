package dev.celldroid.kit.module

import android.content.Context

internal fun catalogClient(context: Context, verifier: CdkSignatureVerifier) =
    GithubReleaseCatalogClient(context, verifier)
