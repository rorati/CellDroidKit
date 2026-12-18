package dev.celldroid.core.updates

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.readBounded
import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.xml.SafeXmlParser
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory
import org.w3c.dom.Element

/** Descritor de um pacote `.pkg` listado no manifesto XML de atualizações. */
data class TitleUpdatePackage(
    val version: String,
    val sizeBytes: Long,
    val sha1Expected: String,
    val url: String,
    val minSystemVersion: String? = null,
    val drmType: String? = null,
)

/** Resultado do manifesto XML oficial de atualizações de um título. */
data class TitleUpdateManifest(
    val titleId: String,
    val status: String?,
    val tagName: String?,
    val titleNames: Map<String, String>,
    val packages: List<TitleUpdatePackage>,
) {
    val latestPackage: TitleUpdatePackage? get() = packages.lastOrNull()
    val totalUpdatesSizeBytes: Long get() = packages.sumOf { it.sizeBytes.coerceAtLeast(0L) }
    val displayTitle: String?
        get() = titleNames["TITLE"] ?: titleNames.values.firstOrNull { it.isNotBlank() }
}

/** Resultado da consulta de atualização online. */
sealed class TitleUpdateLookupResult {
    data class Available(val manifest: TitleUpdateManifest) : TitleUpdateLookupResult()
    data class UpToDateOrNotFound(val titleId: String, val httpCode: Int) : TitleUpdateLookupResult()
    data class Failure(val titleId: String, val message: String) : TitleUpdateLookupResult()
}

/** Resultado da verificação SHA-1 de um pacote de atualização baixado (SHA-1 sobre `size - 32` bytes). */
data class UpdateVerifyResult(
    val file: File,
    val expectedSizeBytes: Long,
    val actualSizeBytes: Long,
    val expectedSha1: String,
    val actualBodySha1: String,
    val actualFullSha1: String,
    val sizeMatches: Boolean,
    val sha1Matches: Boolean,
) {
    val valid: Boolean get() = sizeMatches && sha1Matches
}

/**
 * Consulta e verificação de pacotes de atualização oficiais por Title ID (`-ver.xml`).
 * Em conformidade com o protocolo de atualização, o campo `sha1sum` do XML cobre os primeiros
 * `fileSize - 32` bytes do arquivo (excluindo o bloco final de 32 bytes).
 */
object TitleUpdateChecker {
    private val TITLE_ID_PATTERN = Regex("^[A-Z]{4}[0-9]{5}$")
    private const val MAX_MANIFEST_BYTES = 1024 * 1024
    private const val STREAM_BUFFER_BYTES = 256 * 1024
    private const val SIGNATURE_TRAILER_BYTES = 32L
    private const val UPDATE_HOST_PREFIX = "https://a0.ww.np.dl." + "playstation" + ".net/tpl/np"

    fun normalizeTitleId(raw: String): String {
        val trimmed = raw.trim().uppercase(Locale.US)
        ContentIdGenerator.extractTitleId(trimmed)?.let { extracted ->
            if (TITLE_ID_PATTERN.matches(extracted)) return extracted
        }
        val compact = trimmed.replace("-", "").replace("_", "")
        require(TITLE_ID_PATTERN.matches(compact)) {
            "Title ID inválido para atualização: '$raw' (esperado formato AAAA00000)"
        }
        return compact
    }

    fun buildUpdateXmlUrl(titleId: String): String {
        val norm = normalizeTitleId(titleId)
        return "$UPDATE_HOST_PREFIX/$norm/$norm-ver.xml"
    }

    fun parseXml(xmlContent: String, fallbackTitleId: String = ""): TitleUpdateManifest {
        val doc = SafeXmlParser.parse(xmlContent, MAX_MANIFEST_BYTES)
        val root = doc.documentElement ?: throw IllegalArgumentException("XML sem elemento raiz")
        val parsedTitleId = root.getAttribute("titleid").trim().ifEmpty { fallbackTitleId }
        val status = root.getAttribute("status").trim().ifEmpty { null }

        val packages = ArrayList<TitleUpdatePackage>()
        val titleNames = LinkedHashMap<String, String>()
        var tagName: String? = null

        val tagNodes = root.getElementsByTagName("tag")
        for (i in 0 until tagNodes.length) {
            val tagEl = tagNodes.item(i) as? Element ?: continue
            if (tagName == null) tagName = tagEl.getAttribute("name").trim().ifEmpty { null }
            val pkgNodes = tagEl.getElementsByTagName("package")
            for (j in 0 until pkgNodes.length) {
                val pkgEl = pkgNodes.item(j) as? Element ?: continue
                parsePackageElement(pkgEl, titleNames)?.let { packages += it }
            }
        }

        if (packages.isEmpty()) {
            val pkgNodes = root.getElementsByTagName("package")
            for (j in 0 until pkgNodes.length) {
                val pkgEl = pkgNodes.item(j) as? Element ?: continue
                parsePackageElement(pkgEl, titleNames)?.let { packages += it }
            }
        }

        return TitleUpdateManifest(
            titleId = parsedTitleId,
            status = status,
            tagName = tagName,
            titleNames = titleNames,
            packages = packages,
        )
    }

    private fun parsePackageElement(pkgEl: Element, titleNames: MutableMap<String, String>): TitleUpdatePackage? {
        val url = pkgEl.getAttribute("url").trim()
        if (url.isEmpty()) return null
        val version = pkgEl.getAttribute("version").trim().ifEmpty { "01.00" }
        val sizeBytes = pkgEl.getAttribute("size").trim().toLongOrNull() ?: 0L
        val sha1 = pkgEl.getAttribute("sha1sum").trim().lowercase(Locale.US)
        val sysVer = pkgEl.getAttribute("ps3_system_ver").trim().ifEmpty { null }
        val drmType = pkgEl.getAttribute("drm_type").trim().ifEmpty { null }

        val paramsfoNodes = pkgEl.getElementsByTagName("paramsfo")
        for (i in 0 until paramsfoNodes.length) {
            val sfoEl = paramsfoNodes.item(i) as? Element ?: continue
            val children = sfoEl.childNodes
            for (k in 0 until children.length) {
                val child = children.item(k) as? Element ?: continue
                val text = child.textContent?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    titleNames.putIfAbsent(child.tagName, text)
                }
            }
        }

        return TitleUpdatePackage(
            version = version,
            sizeBytes = sizeBytes,
            sha1Expected = sha1,
            url = url,
            minSystemVersion = sysVer,
            drmType = drmType,
        )
    }

    fun checkUpdates(
        titleId: String,
        timeoutMs: Int = 10_000,
        transport: ((String) -> Pair<Int, String>)? = null,
    ): TitleUpdateLookupResult = lookup(titleId, timeoutMs, transport, null)

    /** A CA opcional substitui as âncoras do sistema apenas nesta consulta HTTPS. */
    fun checkUpdates(titleId: String, legacyRoot: X509Certificate, timeoutMs: Int = 10_000): TitleUpdateLookupResult =
        lookup(titleId, timeoutMs, null, legacyRoot)

    private fun lookup(
        titleId: String,
        timeoutMs: Int,
        transport: ((String) -> Pair<Int, String>)?,
        legacyRoot: X509Certificate?,
    ): TitleUpdateLookupResult {
        val norm = try {
            normalizeTitleId(titleId)
        } catch (_: IllegalArgumentException) {
            return TitleUpdateLookupResult.Failure(titleId, "Identificador de título inválido")
        }
        val url = buildUpdateXmlUrl(norm)
        return try {
            val (code, body) = if (transport != null) {
                transport(url)
            } else {
                executeHttpGet(url, timeoutMs, legacyRoot)
            }
            when {
                code == 404 -> TitleUpdateLookupResult.UpToDateOrNotFound(norm, code)
                code !in 200..299 -> TitleUpdateLookupResult.Failure(norm, "Servidor retornou código HTTP $code")
                body.length > MAX_MANIFEST_BYTES || body.toByteArray().size > MAX_MANIFEST_BYTES ->
                    TitleUpdateLookupResult.Failure(norm, "Manifesto de atualização muito grande")
                body.isBlank() -> TitleUpdateLookupResult.UpToDateOrNotFound(norm, code)
                else -> {
                    val manifest = parseXml(body, norm)
                    if (manifest.packages.isEmpty()) {
                        TitleUpdateLookupResult.UpToDateOrNotFound(norm, code)
                    } else {
                        TitleUpdateLookupResult.Available(manifest)
                    }
                }
            }
        } catch (e: Exception) {
            val message = when (e) {
                is java.util.concurrent.CancellationException -> throw e
                is SSLException, is java.security.GeneralSecurityException -> "Falha na validação da conexão segura"
                is SocketTimeoutException -> "Tempo esgotado na consulta de atualizações"
                is UnknownHostException -> "Servidor de atualizações não encontrado"
                is IOException -> "Não foi possível conectar ao servidor de atualizações"
                else -> "Manifesto de atualização inválido ou muito grande"
            }
            TitleUpdateLookupResult.Failure(norm, message)
        }
    }

    fun verifyDownloadedUpdatePkg(
        pkgFile: File,
        expected: TitleUpdatePackage,
        engine: PkgCryptoEngine = JvmPkgCryptoEngine(),
        cancellation: CancellationToken = CancellationToken.NONE,
        listener: TaskProgressListener? = null,
    ): UpdateVerifyResult {
        if (!pkgFile.isFile) throw IOException("Pacote de atualização não encontrado: ${pkgFile.name}")
        val fileLen = pkgFile.length()
        val bodyLimit = (fileLen - SIGNATURE_TRAILER_BYTES).coerceAtLeast(0L)
        val bodySha1 = engine.newStreamingSha1()
        val fullSha1 = engine.newStreamingSha1()
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var processed = 0L

        FileInputStream(pkgFile).use { fis ->
            while (true) {
                cancellation.throwIfCancelled()
                val read = fis.read(buffer)
                if (read <= 0) break
                fullSha1.update(buffer, 0, read)
                val bodyRemaining = (bodyLimit - processed).coerceAtLeast(0L)
                if (bodyRemaining > 0L) {
                    val bodyBytes = minOf(read.toLong(), bodyRemaining).toInt()
                    bodySha1.update(buffer, 0, bodyBytes)
                }
                processed += read.toLong()
                listener?.onProgress(
                    TaskProgress(
                        stage = TaskStage.VERIFYING,
                        bytesProcessed = processed,
                        totalBytes = fileLen,
                        currentItem = pkgFile.name,
                    ),
                )
            }
        }

        val actualBodyHex = bodySha1.doFinal().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val actualFullHex = fullSha1.doFinal().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val expectedNorm = expected.sha1Expected.trim().lowercase(Locale.US)
        val sizeMatches = expected.sizeBytes <= 0L || fileLen == expected.sizeBytes
        val sha1Matches = expectedNorm.isNotEmpty() && actualBodyHex == expectedNorm
        return UpdateVerifyResult(
            file = pkgFile,
            expectedSizeBytes = expected.sizeBytes,
            actualSizeBytes = fileLen,
            expectedSha1 = expectedNorm,
            actualBodySha1 = actualBodyHex,
            actualFullSha1 = actualFullHex,
            sizeMatches = sizeMatches,
            sha1Matches = sha1Matches,
        )
    }

    private fun executeHttpGet(urlString: String, timeoutMs: Int, legacyRoot: X509Certificate?): Pair<Int, String> {
        val conn = (URI.create(urlString).toURL().openConnection() as HttpsURLConnection).apply {
            val expectedHost = URI.create(UPDATE_HOST_PREFIX).host
            val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
            setHostnameVerifier { host, session -> host == expectedHost && verifier.verify(host, session) }
            if (legacyRoot != null) {
                require(legacyRoot.basicConstraints >= 0 && legacyRoot.issuerX500Principal == legacyRoot.subjectX500Principal)
                legacyRoot.checkValidity()
                legacyRoot.verify(legacyRoot.publicKey)
                val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("update-root", legacyRoot)
                }
                val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                factory.init(trustStore)
                sslSocketFactory = SSLContext.getInstance("TLS").apply {
                    init(null, factory.trustManagers, null)
                }.socketFactory
            }
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/xml, text/xml")
        }
        return try {
            val code = conn.responseCode
            val body = if (code in 200..299) {
                conn.inputStream.use { it.readBounded(MAX_MANIFEST_BYTES).decodeToString(throwOnInvalidSequence = true) }
            } else ""
            code to body
        } finally {
            conn.disconnect()
        }
    }
}
