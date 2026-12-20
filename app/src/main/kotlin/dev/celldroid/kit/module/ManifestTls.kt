package dev.celldroid.kit.module

import android.content.Context
import dev.celldroid.kit.R
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Pin the exact server certificate only for the canonical update manifest, never a catalog, redirect or package. */
internal fun HttpsURLConnection.configureManifestTls(context: Context) {
    val title = url.path.substringAfter("/tpl/np/", "").substringBefore('/')
    if (title.length != 9) return
    val canonical = runCatching { dev.celldroid.core.updates.TitleUpdateChecker.buildUpdateXmlUrl(title) }.getOrNull()
    if (url.toExternalForm() != canonical) return

    val endpoint = context.resources.openRawResource(R.raw.manifest_endpoint).use {
        CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
    }
    endpoint.checkValidity()
    // The legacy endpoint has no SAN. Bind this certificate to this one host only.
    // Fail closed on rotation, expiration, or any other peer.
    val expectedHost = url.host
    hostnameVerifier = javax.net.ssl.HostnameVerifier { name, session ->
        name == expectedHost && runCatching {
            endpoint.checkValidity()
            endpoint == session.peerCertificates.firstOrNull()
        }.getOrDefault(false)
    }
    val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("manifest-endpoint", endpoint)
    }
    val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    managers.init(trust)
    sslSocketFactory = SSLContext.getInstance("TLS").apply {
        init(null, managers.trustManagers, null)
    }.socketFactory
}
