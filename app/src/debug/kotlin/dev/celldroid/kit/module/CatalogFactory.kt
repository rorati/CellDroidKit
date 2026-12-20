package dev.celldroid.kit.module

import android.content.Context
import java.io.File
import java.net.URI

/** Local, signed release assets staged via run-as. Signature and digest verification stay active. */
internal fun catalogClient(context: Context, verifier: CdkSignatureVerifier): GithubReleaseCatalogClient {
    val root = File(context.filesDir, "qa-catalog")
    if (!root.isDirectory) return GithubReleaseCatalogClient(context, verifier)
    val transport = CdkHttpTransport { request ->
        val name = URI(request.url).path.substringAfterLast('/')
        val file = File(root, name)
        if ((name == "catalog.json" || name == "catalog.sig" || name.endsWith(".cdk")) &&
            file.isFile && file.canonicalFile.parentFile == root.canonicalFile
        ) {
            CdkHttpResponse(200, body = file.inputStream(), contentLength = file.length())
        } else {
            CdkHttpResponse(404)
        }
    }
    return GithubReleaseCatalogClient(verifier, File(context.cacheDir, "qa"), transport = transport)
}
