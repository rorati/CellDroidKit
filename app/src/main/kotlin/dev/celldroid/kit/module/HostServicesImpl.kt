package dev.celldroid.kit.module

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import dev.celldroid.api.HostCryptoService
import dev.celldroid.api.HostMediaService
import dev.celldroid.api.HostNetworkService
import dev.celldroid.api.HostPreferencesService
import dev.celldroid.api.ModuleMultiDocumentPicker
import dev.celldroid.api.ModuleServicesV2
import dev.celldroid.api.ModuleDocuments
import dev.celldroid.api.ModuleSqlDatabase
import dev.celldroid.api.ModuleSqlDatabaseService
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import dev.celldroid.api.HostStorageService
import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.HostTaskService
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskStage
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.Base64
import java.util.Locale

/**
 * Serviços do host entregues a um módulo. Tudo é limitado ao [moduleId]: preferências isoladas,
 * strings do próprio módulo, leitura restrita ao armazenamento compartilhado (nunca aos dados
 * privados do app) e HTTP externo sob demanda para downloads.
 */
class HostServicesImpl(
    private val context: Context,
    private val moduleId: String,
    private val cryptoProvider: PkgCryptoProvider,
    private val storageAccessManager: StorageAccessManager,
    private val taskCoordinator: PkgTaskCoordinator?,
    private val signatureVerifier: CdkSignatureVerifier,
    scope: CoroutineScope,
    override val localeTag: StateFlow<String>,
    /** Carrega as strings do módulo para um locale (ex.: `registry::readModuleStrings` parcial). */
    private val stringsLoader: (String) -> Map<String, String>,
    private val outputDirPath: String,
    private val sharedPreferences: SharedPreferences =
        context.getSharedPreferences(preferencesName(moduleId), Context.MODE_PRIVATE),
    private val pickDocument: suspend (Boolean) -> String? = { null },
    private val pickMultipleDocuments: suspend () -> List<String> = { emptyList() },
    private val inspectPackage: (File) -> Unit = { error("PKG Studio") },
    private val moduleDisplayName: String = moduleId,
) : ModuleServicesV2,
    ModuleMultiDocumentPicker,
    ModuleSqlDatabaseService,
    dev.celldroid.api.ThemePackageService {
    override fun packTheme(source: File, output: File, contentId: String, finalized: Boolean) {
        require(moduleId == "theme-editor")
        val root = File(outputDirPath).canonicalFile.toPath()
        val input = source.canonicalFile
        require(input.toPath().startsWith(root) || isSharedStoragePath(input.path))
        require(output.canonicalFile.toPath().startsWith(root) && !output.exists())
        require(output.extension.equals("pkg", true))
        dev.celldroid.core.theme.P3tThemeTools.buildThemeInstallerPkg(input, output, contentId, finalized)
    }


    private val documentsImpl: ModuleDocumentsImpl by lazy {
        ModuleDocumentsImpl(context, File(outputDirPath), moduleId, pickDocument, pickMultipleDocuments)
    }

    override val documents: ModuleDocuments
        get() = documentsImpl

    private val sqlDatabaseService: ModuleSqliteDatabaseServiceImpl by lazy {
        ModuleSqliteDatabaseServiceImpl(context, moduleId)
    }

    override suspend fun pickMultiple(): List<String> = documentsImpl.pickMultiple()

    override fun openLocalFileStream(path: String): InputStream {
        val rawPath = if (path.startsWith("file://")) Uri.parse(path).path.orEmpty() else path
        if (rawPath.isBlank()) throw SecurityException("Caminho vazio")
        val canonical = File(rawPath).canonicalFile
        val inOutput = canonical.toPath().startsWith(File(outputDirPath).canonicalFile.toPath())
        if (!inOutput && !isSharedStoragePath(canonical.path)) {
            throw SecurityException("Módulos só podem acessar o armazenamento compartilhado")
        }
        if (!canonical.isFile) throw IOException("Arquivo não encontrado: ${canonical.name}")
        return canonical.inputStream()
    }

    override fun querySize(uriOrPath: String): Long = documentsImpl.queryDocumentSize(uriOrPath)

    override fun openDatabase(name: String): ModuleSqlDatabase = sqlDatabaseService.openDatabase(name)

    override fun openPackage(path: String) {
        val file = File(path).canonicalFile
        require(file.isFile && file.extension.equals("pkg", true))
        require(isSharedStoragePath(file.path) || file.toPath().startsWith(File(outputDirPath).canonicalFile.toPath()))
        inspectPackage(file)
    }

    override fun resizePng(bytes: ByteArray, width: Int, height: Int, crop: Boolean): ByteArray {
        require(width in 1..4096 && height in 1..4096 && width * height <= 8_388_608)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        require(options.outWidth > 0 && options.outHeight > 0)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (options.outWidth.toLong() * options.outHeight / options.inSampleSize / options.inSampleSize > 8_388_608) {
            options.inSampleSize *= 2
        }
        val src = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        try {
            val dst = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val sx = width.toFloat() / src.width
                val sy = height.toFloat() / src.height
                val scale = if (crop) maxOf(sx, sy) else minOf(sx, sy)
                val x = (width - src.width * scale) / 2
                val y = (height - src.height * scale) / 2
                Canvas(dst).drawBitmap(src, null, RectF(x, y, width - x, height - y), Paint(Paint.FILTER_BITMAP_FLAG))
                return ByteArrayOutputStream().use {
                    check(dst.compress(Bitmap.CompressFormat.PNG, 100, it))
                    it.toByteArray()
                }
            } finally {
                dst.recycle()
            }
        } finally {
            src.recycle()
        }
    }

    override suspend fun <T> streamHttp(
        url: String,
        headers: Map<String, String>,
        consume: suspend (Int, Map<String, String>, InputStream) -> T,
    ): T = withContext(Dispatchers.IO) {
        require(moduleId == "downloads-updates")
        networkPermits.withPermit {
            var target = URL(url)
            val initialAddresses = runCatching { InetAddress.getAllByName(target.host) }.getOrNull()
            val initialIsLocal = initialAddresses?.isNotEmpty() == true && initialAddresses.all(::isLocalNetworkAddress)
            val visitedUrls = LinkedHashSet<String>()

            for (hop in 0..5) {
                if (target.userInfo != null || target.host.isNullOrBlank()) {
                    throw SecurityException("REDIRECT_BLOCKED: invalid target")
                }
                val currentUrlStr = target.toString()
                if (!visitedUrls.add(currentUrlStr)) {
                    throw SecurityException("REDIRECT_LOOP")
                }
                val addresses = InetAddress.getAllByName(target.host)
                val targetIsLocal = addresses.isNotEmpty() && addresses.all(::isLocalNetworkAddress)
                if (hop > 0 && !initialIsLocal && addresses.any(::isLocalNetworkAddress)) {
                    throw SecurityException("SSRF_REDIRECT_BLOCKED")
                }
                when (target.protocol.lowercase(Locale.ROOT)) {
                    "https" -> Unit
                    "http" -> {
                        if (!targetIsLocal) {
                            throw SecurityException("PUBLIC_HTTP_REJECTED")
                        }
                    }
                    else -> throw SecurityException("REDIRECT_BLOCKED: unsupported scheme")
                }
                validateTargetPathAndQuery(target)

                val connection = target.openConnection() as HttpURLConnection
                if (hop == 0 && connection is javax.net.ssl.HttpsURLConnection) connection.configureManifestTls(context)
                try {
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = 15000
                    connection.readTimeout = 30000
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    headers.forEach { (key, value) ->
                        require(key.lowercase(Locale.ROOT) in setOf("range", "if-range", "if-modified-since",
                            "if-none-match", "user-agent", "accept", "accept-encoding"))
                        connection.setRequestProperty(key, value)
                    }
                    val status = connection.responseCode
                    if (status in listOf(301, 302, 303, 307, 308)) {
                        val rawLocation = connection.getHeaderField("Location")?.trim().orEmpty()
                        if (rawLocation.isEmpty() || rawLocation.any { it.isISOControl() }) {
                            throw SecurityException("REDIRECT_BLOCKED: missing location")
                        }
                        val next = URL(target, rawLocation)
                        if (target.protocol.equals("https", true) && !next.protocol.equals("https", true)) {
                            throw SecurityException("REDIRECT_BLOCKED: downgrade")
                        }
                        val nextStr = next.toString()
                        if (nextStr in visitedUrls) {
                            throw SecurityException("REDIRECT_LOOP")
                        }
                        target = next
                        continue
                    }
                    val fields = connection.headerFields.entries.mapNotNull { (key, values) ->
                        key?.lowercase(Locale.ROOT)?.let { it to values.joinToString(", ") }
                    }.toMap()
                    val body = if (status >= 400) connection.errorStream else connection.inputStream
                    return@withPermit (body ?: byteArrayOf().inputStream()).use { consume(status, fields, it) }
                } finally {
                    connection.disconnect()
                }
            }
            throw SecurityException("REDIRECT_LOOP")
        }
    }

    private fun validateTargetPathAndQuery(target: URL) {
        val pathName = target.path.orEmpty().substringAfterLast('/').lowercase(Locale.ROOT)
        if (pathName in FORBIDDEN_EXACT_NAMES) {
            throw SecurityException("REDIRECT_BLOCKED: forbidden file")
        }
        val ext = pathName.substringAfterLast('.', "")
        if (ext in FORBIDDEN_EXTENSIONS) {
            throw SecurityException("REDIRECT_BLOCKED: forbidden extension")
        }
        val query = target.query.orEmpty()
        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                val key = pair.substringBefore('=').trim().lowercase(Locale.ROOT)
                if (key in FORBIDDEN_QUERY_KEYS) {
                    throw SecurityException("REDIRECT_BLOCKED: forbidden query key")
                }
            }
        }
    }


    init {
        require(moduleId.isNotEmpty() && moduleId.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) {
            "Id de módulo inválido"
        }
    }

    override val strings: HostStringProvider = ModuleStrings()
    override val crypto: HostCryptoService = Crypto()
    override val storage: HostStorageService = Storage()
    override val tasks: HostTaskService = Tasks(scope)
    override val media: HostMediaService = Media
    override val network: HostNetworkService = Network()
    override val preferences: HostPreferencesService = Preferences()

    // ---- Strings ----

    private inner class ModuleStrings : HostStringProvider {
        @Volatile
        private var cached: Pair<String, Map<String, String>>? = null

        private fun current(): Map<String, String> {
            val tag = localeTag.value
            cached?.let { (cachedTag, map) -> if (cachedTag == tag) return map }
            val map = runCatching { stringsLoader(tag) }.getOrDefault(emptyMap())
            cached = tag to map
            return map
        }

        override fun get(key: String, vararg args: Any): String {
            val template = current()[key] ?: return key
            if (args.isEmpty()) return template
            val locale = runCatching { Locale.forLanguageTag(localeTag.value) }.getOrDefault(Locale.ROOT)
            return runCatching { String.format(locale, template, *args) }.getOrDefault(template)
        }

        override fun has(key: String): Boolean = current().containsKey(key)
    }

    // ---- Criptografia ----

    private inner class Crypto : HostCryptoService {
        override val isNativeActive: Boolean
            get() = cryptoProvider.isNativeAvailable()

        override fun sha1(data: ByteArray): ByteArray = cryptoProvider.engineFor(1).sha1(data)

        override fun sha256(data: ByteArray): ByteArray = cryptoProvider.engineFor(1).sha256(data)

        override fun aes128Cmac(key16: ByteArray, data: ByteArray): ByteArray {
            require(key16.size == 16) { "AES-128 requer chave de 16 bytes" }
            return cryptoProvider.engineFor(1).aes128Cmac(key16, data)
        }

        override fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean =
            runCatching { signatureVerifier.verify(publicKey32, message, signature64) }.getOrDefault(false)
    }

    // ---- Armazenamento ----

    private inner class Storage : HostStorageService {
        override val defaultOutputDir: String
            get() = outputDirPath

        override fun resolveDisplayName(uriOrPath: String): String {
            if (isContentUri(uriOrPath)) {
                val uri = checkedContentUri(uriOrPath)
                val name = runCatching {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                }.getOrNull()
                return name ?: uri.lastPathSegment.orEmpty()
            }
            return checkedSharedFile(uriOrPath).name
        }

        override fun readBytes(uriOrPath: String, maxBytes: Int): ByteArray {
            val limit = maxBytes.coerceIn(0, MAX_READ_BYTES)
            return openChecked(uriOrPath).use { readLimited(it, limit.toLong()) }
        }

        override fun readText(uriOrPath: String, maxBytes: Int): String =
            readBytes(uriOrPath, maxBytes.coerceAtMost(MAX_TEXT_BYTES)).toString(Charsets.UTF_8)

        override fun isWritableDir(path: String): Boolean = runCatching {
            val dir = checkedSharedFile(path)
            dir.isDirectory && dir.canWrite()
        }.getOrDefault(false)

        private fun openChecked(uriOrPath: String): InputStream {
            if (isContentUri(uriOrPath)) {
                val uri = checkedContentUri(uriOrPath)
                storageAccessManager.resolveFileFromUriOrNull(uri)?.let { file ->
                    return checkedSharedFile(file.path).inputStream()
                }
                return context.contentResolver.openInputStream(uri)
                    ?: throw IOException("Não foi possível abrir o documento")
            }
            val file = checkedSharedFile(uriOrPath)
            if (!file.isFile) throw IOException("Arquivo não encontrado: ${file.name}")
            return file.inputStream()
        }

        private fun isContentUri(value: String) = value.startsWith(ContentResolver.SCHEME_CONTENT + "://")

        private fun checkedContentUri(value: String): Uri {
            val uri = Uri.parse(value)
            val authority = uri.authority.orEmpty()
            val ownPackage = context.packageName.orEmpty()
            // Provedores do próprio app (ex.: FileProvider) dariam acesso a dados privados.
            if (ownPackage.isNotEmpty() && (authority == ownPackage || authority.startsWith("$ownPackage."))) {
                throw SecurityException("Módulos não podem ler documentos internos do app")
            }
            return uri
        }

        private fun checkedSharedFile(pathOrFileUri: String): File {
            val path = if (pathOrFileUri.startsWith("file://")) Uri.parse(pathOrFileUri).path.orEmpty() else pathOrFileUri
            if (path.isBlank()) throw SecurityException("Caminho vazio")
            val canonical = File(path).canonicalFile
            if (!isSharedStoragePath(canonical.path)) {
                throw SecurityException("Módulos só podem acessar o armazenamento compartilhado")
            }
            return canonical
        }
    }

    // ---- Tarefas ----

    private inner class Tasks(scope: CoroutineScope) : HostTaskService {
        override val activeTaskSummary: StateFlow<String?> =
            taskCoordinator?.activeTask
                ?.map { task -> task?.let { if (it.detail.isBlank()) it.title else "${it.title} · ${it.detail}" } }
                ?.stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)
                ?: MutableStateFlow(null)

        override suspend fun <T> runProgressTask(
            title: String,
            detail: String,
            block: suspend (onProgress: (Float?, String) -> Unit) -> T,
        ): T {
            val coordinator = taskCoordinator
                ?: return withContext(Dispatchers.Default) { block { _, _ -> } }
            return coordinator.run(
                title = title,
                detail = detail,
                stage = TaskStage.PREPARING,
                source = moduleDisplayName.ifBlank { moduleId },
            ) { listener, _ ->
                block { fraction, message ->
                    val determinate = fraction != null
                    val scaled = ((fraction ?: 0f).coerceIn(0f, 1f) * PROGRESS_SCALE).toLong()
                    listener.onProgress(
                        TaskProgress(
                            stage = TaskStage.PREPARING,
                            bytesProcessed = if (determinate) scaled else 0L,
                            totalBytes = if (determinate) PROGRESS_SCALE else 0L,
                            currentItem = message,
                        ),
                    )
                }
            }
        }
    }

    // ---- Mídia ----

    private object Media : HostMediaService {
        private val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )

        override fun inspectPngDimensions(bytes: ByteArray): Pair<Int, Int>? {
            if (bytes.size < 24) return null
            for (i in PNG_SIGNATURE.indices) if (bytes[i] != PNG_SIGNATURE[i]) return null
            // Primeiro chunk obrigatório: IHDR.
            if (bytes[12] != 'I'.code.toByte() || bytes[13] != 'H'.code.toByte() ||
                bytes[14] != 'D'.code.toByte() || bytes[15] != 'R'.code.toByte()
            ) return null
            val width = readIntBe(bytes, 16)
            val height = readIntBe(bytes, 20)
            if (width <= 0 || height <= 0) return null
            return width to height
        }

        override fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

        override fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded.trim())

        private fun readIntBe(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    }

    // ---- Rede local ----

    private inner class Network : HostNetworkService {
        override suspend fun httpGet(url: String, headers: Map<String, String>, maxBytes: Int): Pair<Int, ByteArray> =
            networkPermits.withPermit {
                withContext(Dispatchers.IO) {
                    val target = URL(url)
                    if (target.protocol != "http" && target.protocol != "https") {
                        throw SecurityException("Protocolo não permitido para módulos")
                    }
                    val addresses = InetAddress.getAllByName(target.host)
                    if (addresses.isEmpty() || !addresses.all { isLocalNetworkAddress(it) }) {
                        throw SecurityException("Módulos só podem acessar endereços da rede local")
                    }
                    val connection = target.openConnection() as HttpURLConnection
                    try {
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = 10_000
                        connection.readTimeout = 20_000
                        connection.useCaches = false
                        headers.forEach { (k, v) ->
                            if (k.isNotBlank() &&
                                k.none { it < ' ' || it == '\u007F' } &&
                                v.none { it < ' ' || it == '\u007F' }
                            ) {
                                connection.setRequestProperty(k, v)
                            }
                        }
                        connection.setRequestProperty("Connection", "close")
                        val code = connection.responseCode
                        val stream = if (code >= 400) connection.errorStream else connection.inputStream
                        val body = stream?.use { readLimited(it, maxBytes.coerceIn(0, MAX_HTTP_BYTES).toLong()) } ?: ByteArray(0)
                        code to body
                    } finally {
                        connection.disconnect()
                    }
                }
            }

        override fun localLanAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
                .distinct()
        }.getOrDefault(emptyList())
    }

    // ---- Preferências isoladas ----

    private inner class Preferences : HostPreferencesService {
        override fun getString(key: String, defaultValue: String): String =
            runCatching { sharedPreferences.getString(key, defaultValue) }.getOrNull() ?: defaultValue

        override fun putString(key: String, value: String) {
            require(key.length <= MAX_PREF_KEY && value.length <= MAX_PREF_VALUE) { "Preferência grande demais" }
            sharedPreferences.edit().putString(key, value).apply()
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            runCatching { sharedPreferences.getBoolean(key, defaultValue) }.getOrDefault(defaultValue)

        override fun putBoolean(key: String, value: Boolean) {
            require(key.length <= MAX_PREF_KEY) { "Preferência grande demais" }
            sharedPreferences.edit().putBoolean(key, value).apply()
        }
    }

    companion object {
        private const val MAX_READ_BYTES = 64 * 1024 * 1024
        private const val MAX_TEXT_BYTES = 16 * 1024 * 1024
        private const val MAX_HTTP_BYTES = 2 * 1024 * 1024
        private const val MAX_PREF_KEY = 256
        private const val MAX_PREF_VALUE = 64 * 1024
        private const val PROGRESS_SCALE = 10_000L

        private val FORBIDDEN_EXTENSIONS = setOf(
            "rap", "rif", "keys", "savekeys", "p12", "pk8", "jks", "keystore", "pfd",
        )
        private val FORBIDDEN_EXACT_NAMES = setOf(
            "act.dat", "idps.hex", "global.conf", "games.conf", "gamekeys.txt",
        )
        private val FORBIDDEN_QUERY_KEYS = setOf(
            "token", "access_token", "auth", "authorization", "password", "passwd", "pwd",
            "secret", "session", "sessionid", "cookie", "rap", "zrif", "rif", "klic",
            "klicensee", "idps", "act_dat", "account_id", "np_ticket",
        )

        /** Limite global de requisições simultâneas de todos os módulos. */
        private val networkPermits = Semaphore(2)

        fun preferencesName(moduleId: String): String = "cdk_module_$moduleId"

        private val SHARED_STORAGE_PREFIXES = listOf("/storage/", "/sdcard/", "/mnt/media_rw/")

        internal fun isSharedStoragePath(canonicalPath: String): Boolean =
            SHARED_STORAGE_PREFIXES.any { canonicalPath.startsWith(it) } &&
                !canonicalPath.contains("/Android/data/") && !canonicalPath.contains("/Android/obb/")

        internal fun isLocalNetworkAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isMulticastAddress) return false
            if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
            // IPv6 ULA (fc00::/7).
            return address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC
        }

        private fun readLimited(input: InputStream, limit: Long): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > limit) throw IOException("Conteúdo excede o limite de $limit bytes")
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }
}
