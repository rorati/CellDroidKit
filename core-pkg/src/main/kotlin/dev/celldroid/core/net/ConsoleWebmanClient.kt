package dev.celldroid.core.net

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private const val PING_ENDPOINT = "/cpursx_ps3"
private const val STATUS_ENDPOINT = "/cpursx.ps3"
private const val XREGISTRY_SYS_PATH = "/dev_flash2/etc/xRegistry.sys"
private const val XREGISTRY_NICKNAME_ENDPOINT = "/xmb.ps3\$xregistry(/setting/system/nickname)"
private const val ADMIN_ENABLE_PREFIX = "/admin.ps3?enable&pwd="
private const val POPUP_PREFIX = "/popup.ps3?"

enum class ConsoleFanMode {
    DYNAMIC,
    MANUAL,
    AUTO,
    SYSCON,
    LEGACY,
}

data class ConsoleProbeResult(
    val host: String,
    val port: Int,
    val webmanVersion: String?,
    val cpuTempC: Int?,
    val rsxTempC: Int?,
    val isAdmin: Boolean = false,
    val isLiteEdition: Boolean = false,
    val fanPercent: Int? = null,
    val fanMode: ConsoleFanMode? = null,
    val fanTargetValue: Int? = null,
    val freeHddText: String? = null,
    val freeRamKb: Long? = null,
    val uptime: String? = null,
    val firmware: String? = null,
)

private fun trMsg(pt: String, en: String, es: String = en): String =
    when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
        "pt" -> pt
        "es" -> es
        else -> en
    }

/** Exceções tipadas do cliente HTTP webMAN MOD, espelhando o comportamento do wMANdroid. */
sealed class ConsoleWebmanException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {
    class Offline(cause: Throwable? = null) : ConsoleWebmanException(
        trMsg(
            "Console não encontrado na rede. Verifique se ele está ligado, na mesma rede Wi-Fi, e se o IP está correto.",
            "Console not found on the network. Check that it is on, on the same Wi-Fi network, and that the IP address is correct.",
            "Consola no encontrada en la red. Comprueba que esté encendida, en la misma red Wi-Fi y que la dirección IP sea correcta.",
        ),
        cause,
    )

    class Timeout(cause: Throwable? = null) : ConsoleWebmanException(
        trMsg(
            "O console demorou demais para responder.",
            "The console took too long to respond.",
            "La consola tardó demasiado en responder.",
        ),
        cause,
    )

    class Network(cause: Throwable? = null) : ConsoleWebmanException(
        trMsg(
            "A conexão com o console foi interrompida.",
            "The connection to the console was interrupted.",
            "Se interrumpió la conexión con la consola.",
        ),
        cause,
    )

    class AdminRequired : ConsoleWebmanException(
        trMsg(
            "Este comando exige o modo Admin do webMAN MOD. Configure a senha admin nas opções avançadas do console.",
            "This command requires webMAN MOD Admin mode. Set the Admin password in the console's advanced options.",
            "Este comando requiere el modo Admin de webMAN MOD. Configura la contraseña admin en las opciones avanzadas de la consola.",
        ),
    )

    class InvalidAdminPassword : ConsoleWebmanException(
        trMsg(
            "Senha Admin do webMAN MOD incorreta ou recusada pelo console.",
            "The console rejected the webMAN MOD Admin password.",
            "La consola rechazó la contraseña Admin de webMAN MOD.",
        ),
    )

    class Forbidden : ConsoleWebmanException(
        trMsg(
            "O webMAN MOD bloqueou o acesso deste aparelho (acesso remoto restrito nas configurações do webMAN MOD).",
            "webMAN MOD blocked this device. Check the remote access settings in webMAN MOD.",
            "webMAN MOD bloqueó este dispositivo. Revisa los ajustes de acceso remoto en webMAN MOD.",
        ),
    )

    class Busy : ConsoleWebmanException(
        trMsg("O webMAN MOD está ocupado.", "webMAN MOD is busy.", "webMAN MOD está ocupado."),
    )

    class NotFound(val path: String) : ConsoleWebmanException(
        trMsg(
            "Recurso não encontrado ou comando indisponível nesta versão do webMAN MOD.",
            "The resource was not found or the command is unavailable in this version of webMAN MOD.",
            "No se encontró el recurso o el comando no está disponible en esta versión de webMAN MOD.",
        ),
    )

    class Http(val code: Int) : ConsoleWebmanException(
        trMsg(
            "O console respondeu com erro HTTP $code.",
            "The console returned HTTP error $code.",
            "La consola devolvió el error HTTP $code.",
        ),
    )

    class BadResponse(
        detail: String,
        val serverDetail: String? = null,
    ) : ConsoleWebmanException(detail)

    class InvalidAddress(address: String) : ConsoleWebmanException(
        trMsg(
            "Endereço do console inválido (${address.substringBefore('?')}).",
            "Invalid console address (${address.substringBefore('?')}).",
            "Dirección de consola no válida (${address.substringBefore('?')}).",
        ),
    )
}

/**
 * Cliente HTTP descartável (`Connection: close` nos comandos e leitura única) compatível com
 * os fluxos de conexão do wMANdroid (ping, status, leitura de apelido via xRegistry e popup na TV),
 * respeitando o limite de concorrência do servidor webMAN MOD (`MAX_WWW_THREADS = 8`).
 */
object ConsoleWebmanClient {
    const val DEFAULT_PORT = 80
    private const val MAX_BODY_BYTES = 256 * 1024
    private const val DEFAULT_STATUS_BYTES = 64 * 1024
    private const val DATA_START = 0x10000
    private const val STRING_HEADER = 0x12
    private const val END_MARKER = 0xCCDD
    private const val MAX_XREG_ENTRIES = 8192
    private const val UNRESERVED_HEX = "0123456789ABCDEF"
    private const val MAX_GLOBAL_HTTP_REQUESTS = 4
    private const val MAX_HOST_HTTP_REQUESTS = 2
    private val globalHttpSemaphore = Semaphore(MAX_GLOBAL_HTTP_REQUESTS)
    private val hostHttpSemaphores = ConcurrentHashMap<String, Semaphore>()

    private fun hostSemaphore(cleanHost: String, port: Int): Semaphore =
        hostHttpSemaphores.computeIfAbsent("$cleanHost:$port") { Semaphore(MAX_HOST_HTTP_REQUESTS) }

    private val TEMP_C_REGEX = Regex(
        """CPU:\s*(-?\d+)\s*(?:°|&deg;|&#176;|\uFFFD)?\s*C.*?RSX:\s*(-?\d+)\s*(?:°|&deg;|&#176;|\uFFFD)?\s*C""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val TEMP_F_REGEX = Regex(
        """CPU:\s*(-?\d+)\s*(?:°|&deg;|&#176;|\uFFFD)?\s*F.*?RSX:\s*(-?\d+)\s*(?:°|&deg;|&#176;|\uFFFD)?\s*F""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val VERSION_FOOTER_REGEX = Regex(
        """webMAN\s+([^<>]+?)\s+-\s+Simple Web Server""",
        RegexOption.IGNORE_CASE,
    )
    private val VERSION_HEADER_REGEX = Regex(
        """<b>webMAN\s+([^<]+)<br>""",
        RegexOption.IGNORE_CASE,
    )
    private val EDITION_LITE_REGEX = Regex("""\[Lite\]""", RegexOption.IGNORE_CASE)
    private val USER_FOOTER_REGEX = Regex("""Simple Web Server[^<\n]*\[USER\]""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val FAN_MODE_SLICE_REGEX = Regex(
        """CPU:\s*-?\d+\s*(?:°|&deg;|&#176;|\uFFFD)?\s*[CF]\s*(.*?)<br>\s*RSX:""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val FAN_LINK_REGEX = Regex(
        """href="/cpursx\.ps3\?mode"[^>]*>(.*?)</a>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val FAN_SPEED_REGEX = Regex("""(\d+)\s*%\s*\(0x([0-9A-Fa-f]+)\)""")
    private val FAN_SLIDER_REGEX = Regex("""<input\s+type="range"\s+value="(\d+)"""", RegexOption.IGNORE_CASE)
    private val MODE_DYNAMIC_REGEX = Regex("""MAX:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val MODE_MANUAL_REGEX = Regex("""\[FAN:\s*(\d+)\s*%""", RegexOption.IGNORE_CASE)
    private val MEM_KB_REGEX = Regex("""MEM:\s*([\d.,'\s\u00A0]+?)\s*KB""", RegexOption.IGNORE_CASE)
    private val HDD_FREE_REGEX = Regex("""href="/dev_hdd0"[^>]*>\s*HDD:\s*([^<]+)</a>""", RegexOption.IGNORE_CASE)
    private val UPTIME_REGEX = Regex(
        """<label\s+title="Startup">.*?</label>\s*([^<]+)</a>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val FIRMWARE_REGEX = Regex("""href="/setup\.ps3">([^<]*)<br>""", RegexOption.IGNORE_CASE)
    private val WHITESPACE_RUN_REGEX = Regex("""\s+""")
    private val SAFE_FW_TOKEN_REGEX = Regex("""^[0-9]+(?:\.[0-9]+)*[A-Za-z]?$|^CEX$|^DEX$|^PEX$|^D-PEX$|^CFW$|^OFW$|^HFW$|^HEN$|^Cobra$|^Mamba$|^Beta$|^Lite$|^Full$|^NAND$|^NOR$""", RegexOption.IGNORE_CASE)

    fun sanitizeHost(raw: String): String {
        val cleaned = raw.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore('/')
            .trim()
        if (cleaned.isEmpty() || cleaned.any { it.isWhitespace() || it == '\u0000' }) return ""
        return if (cleaned.startsWith('[')) {
            cleaned.substringBefore(']').removePrefix("[").trim()
        } else {
            cleaned.substringBefore(':').trim()
        }
    }

    suspend fun ping(
        host: String,
        port: Int = DEFAULT_PORT,
        connectTimeoutMs: Int = 1_500,
        readTimeoutMs: Int = 2_000,
    ): Result<Unit> = resultOf {
        val text = getText(
            host = host,
            port = port,
            pathWithQuery = PING_ENDPOINT,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            maxBytes = DEFAULT_STATUS_BYTES,
        )
        if (!looksLikeWebman(text)) {
            throw ConsoleWebmanException.BadResponse(
                trMsg(
                    "O dispositivo respondeu, mas não parece ser um console com webMAN MOD.",
                    "The device responded, but its response did not identify webMAN MOD.",
                    "El dispositivo respondió, pero no parece ser una consola con webMAN MOD.",
                ),
            )
        }
    }

    suspend fun getStatus(
        host: String,
        port: Int = DEFAULT_PORT,
        connectTimeoutMs: Int = 1_500,
        readTimeoutMs: Int = 2_500,
    ): Result<ConsoleProbeResult> = resultOf {
        val cleanHost = sanitizeHost(host)
        val body = getText(
            host = cleanHost,
            port = port,
            pathWithQuery = STATUS_ENDPOINT,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            maxBytes = DEFAULT_STATUS_BYTES,
        )
        parseStatusBody(cleanHost, port, body) ?: throw ConsoleWebmanException.BadResponse(
            trMsg(
                "O dispositivo respondeu, mas não parece ser um console com webMAN MOD.",
                "The device responded, but its response did not identify webMAN MOD.",
            ),
        )
    }

    suspend fun probe(
        host: String,
        port: Int = DEFAULT_PORT,
        connectTimeoutMs: Int = 1_200,
        readTimeoutMs: Int = 1_500,
    ): Result<ConsoleProbeResult> = getStatus(host, port, connectTimeoutMs, readTimeoutMs)

    suspend fun getDeviceName(
        host: String,
        port: Int = DEFAULT_PORT,
        adminPassword: String = "",
    ): String? {
        for (attempt in 1..2) {
            try {
                val bytes = withAdminRetry(host, port, adminPassword) {
                    getBytes(
                        host = host,
                        port = port,
                        pathWithQuery = XREGISTRY_SYS_PATH,
                        forceClose = true,
                        connectTimeoutMs = 2_500,
                        readTimeoutMs = 6_000,
                        maxBytes = MAX_BODY_BYTES,
                    )
                }
                extractXRegistryNickname(bytes)?.let { return it }
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: ConsoleWebmanException) {
                if (isFatal(e)) return null
                if (!isTransientXmbError(e) || attempt >= 2) break
            } catch (_: Exception) {
                break
            }
            delay(200L)
        }
        for (attempt in 1..2) {
            try {
                val text = withAdminRetry(host, port, adminPassword) {
                    getText(
                        host = host,
                        port = port,
                        pathWithQuery = XREGISTRY_NICKNAME_ENDPOINT,
                        connectTimeoutMs = 2_000,
                        readTimeoutMs = 3_000,
                        maxBytes = DEFAULT_STATUS_BYTES,
                    )
                }
                val after = text.substringAfter("=>", missingDelimiterValue = "")
                return if (after.isEmpty()) {
                    null
                } else {
                    stripSimpleHtml(after.substringBefore("<"))
                        .trim()
                        .takeIf { it.isNotBlank() && !it.startsWith("0 (0x") }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: ConsoleWebmanException) {
                if (isFatal(e)) return null
                if (!isTransientXmbError(e) || attempt >= 2) return null
            } catch (_: Exception) {
                return null
            }
            delay(200L)
        }
        return null
    }

    suspend fun sendConnectNotification(
        host: String,
        port: Int = DEFAULT_PORT,
        message: String = trMsg("CellDroidKit conectado", "CellDroidKit connected", "CellDroidKit conectado"),
    ): Result<Unit> = resultOf {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return@resultOf
        val endpoint = "$POPUP_PREFIX${encodeComponent(trimmed)}&icon=5&snd=8"
        getText(
            host = host,
            port = port,
            pathWithQuery = endpoint,
            connectTimeoutMs = 1_500,
            readTimeoutMs = 2_000,
            maxBytes = 16 * 1024,
        )
    }

    internal fun looksLikeWebman(body: String): Boolean {
        val lower = body.lowercase()
        return TEMP_C_REGEX.containsMatchIn(body) ||
            TEMP_F_REGEX.containsMatchIn(body) ||
            "webman" in lower ||
            "simple web server" in lower ||
            ("cpu:" in lower && "rsx:" in lower)
    }

    internal fun parseStatusBody(host: String, port: Int, body: String): ConsoleProbeResult? {
        if (!looksLikeWebman(body)) return null

        val tempsC = TEMP_C_REGEX.find(body)
        val tempsF = if (tempsC == null) TEMP_F_REGEX.find(body) else null
        val cpu = tempsC?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: tempsF?.groupValues?.getOrNull(1)?.toIntOrNull()?.let(::fahrenheitToCelsius)
        val rsx = tempsC?.groupValues?.getOrNull(2)?.toIntOrNull()
            ?: tempsF?.groupValues?.getOrNull(2)?.toIntOrNull()?.let(::fahrenheitToCelsius)
        val version = VERSION_FOOTER_REGEX.find(body)?.groupValues?.getOrNull(1)?.trim()
            ?: VERSION_HEADER_REGEX.find(body)?.groupValues?.getOrNull(1)?.trim()
        val isLite = EDITION_LITE_REGEX.containsMatchIn(body)
        val hasVersionFooter = VERSION_FOOTER_REGEX.containsMatchIn(body) || "simple web server" in body.lowercase()
        val isAdmin = hasVersionFooter && !USER_FOOTER_REGEX.containsMatchIn(body)

        val modeText = FAN_MODE_SLICE_REGEX.find(body)?.groupValues?.getOrNull(1).orEmpty()
        var fanTarget: Int? = null
        val fanMode: ConsoleFanMode? = when {
            modeText.contains("2 Mode", ignoreCase = true) -> ConsoleFanMode.LEGACY
            modeText.contains("(AUTO)", ignoreCase = true) -> ConsoleFanMode.AUTO
            MODE_DYNAMIC_REGEX.containsMatchIn(modeText) -> {
                fanTarget = MODE_DYNAMIC_REGEX.find(modeText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ConsoleFanMode.DYNAMIC
            }
            MODE_MANUAL_REGEX.containsMatchIn(modeText) -> {
                fanTarget = MODE_MANUAL_REGEX.find(modeText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ConsoleFanMode.MANUAL
            }
            modeText.contains("SYSCON", ignoreCase = true) -> ConsoleFanMode.SYSCON
            else -> null
        }
        if (fanMode == ConsoleFanMode.MANUAL && fanTarget == null) {
            fanTarget = FAN_SLIDER_REGEX.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }

        val fanLinkText = FAN_LINK_REGEX.find(body)?.groupValues?.getOrNull(1).orEmpty()
        val fanPercent = FAN_SPEED_REGEX.find(fanLinkText)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: FAN_SPEED_REGEX.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val freeRamKb = MEM_KB_REGEX.find(body)?.groupValues?.getOrNull(1)
            ?.filter { it.isDigit() }?.toLongOrNull()
        val freeHddText = HDD_FREE_REGEX.find(body)?.groupValues?.getOrNull(1)
            ?.let(::stripSimpleHtml)?.takeIf { it.isNotBlank() }
        val uptime = UPTIME_REGEX.find(body)?.groupValues?.getOrNull(1)
            ?.let(::stripSimpleHtml)?.takeIf { it.isNotBlank() }
        val firmware = FIRMWARE_REGEX.find(body)?.groupValues?.getOrNull(1)
            ?.let(::sanitizeFirmwareText)?.takeIf { it.isNotBlank() }

        return ConsoleProbeResult(
            host = host,
            port = port,
            webmanVersion = version?.takeIf { it.isNotBlank() },
            cpuTempC = cpu,
            rsxTempC = rsx,
            isAdmin = isAdmin,
            isLiteEdition = isLite,
            fanPercent = fanPercent,
            fanMode = fanMode,
            fanTargetValue = fanTarget,
            freeHddText = freeHddText,
            freeRamKb = freeRamKb,
            uptime = uptime,
            firmware = firmware,
        )
    }

    suspend fun discoverOnSubnet(
        subnetPrefix: String,
        localIp: String,
        port: Int = DEFAULT_PORT,
        maxConcurrency: Int = 24,
        portTimeoutMs: Int = 350,
    ): ConsoleProbeResult? = withContext(Dispatchers.IO) {
        val cleanPrefix = subnetPrefix.trim().trimEnd('.')
        val octets = cleanPrefix.split('.')
        if (octets.size != 3 || octets.any { it.toIntOrNull() !in 0..255 }) return@withContext null
        if (port !in 1..65535) return@withContext null

        val connectSem = Semaphore(maxConcurrency.coerceIn(1, 32))
        val httpSem = Semaphore(2)
        val found = CompletableDeferred<ConsoleProbeResult?>()
        val won = AtomicBoolean(false)

        coroutineScope {
            val scannerJob = launch {
                val jobs = (1..254).mapNotNull { hostOctet ->
                    val candidate = "$cleanPrefix.$hostOctet"
                    if (candidate == localIp) return@mapNotNull null
                    async {
                        if (!isActive || won.get()) return@async
                        val open = connectSem.withPermit {
                            if (!isActive || won.get()) return@withPermit false
                            runCatching {
                                Socket().use { sock ->
                                    sock.connect(InetSocketAddress(candidate, port), portTimeoutMs)
                                }
                                true
                            }.getOrDefault(false)
                        }
                        if (!open || !isActive || won.get()) return@async
                        val probeResult = httpSem.withPermit {
                            if (!isActive || won.get()) null else getStatus(candidate, port).getOrNull()
                        }
                        if (probeResult != null && won.compareAndSet(false, true)) {
                            found.complete(probeResult)
                        }
                    }
                }
                jobs.awaitAll()
                if (won.compareAndSet(false, true)) {
                    found.complete(null)
                }
            }
            try {
                found.await()
            } finally {
                scannerJob.cancel()
            }
        }
    }

    suspend fun scanSubnet(
        subnetPrefix: String,
        localIp: String,
        port: Int = DEFAULT_PORT,
        maxConcurrency: Int = 24,
        portTimeoutMs: Int = 350,
        onProgress: (scanned: Int, total: Int) -> Unit = { _, _ -> },
        onFound: suspend (ConsoleProbeResult) -> Unit = {},
    ): List<ConsoleProbeResult> = withContext(Dispatchers.IO) {
        val cleanPrefix = subnetPrefix.trim().trimEnd('.')
        val octets = cleanPrefix.split('.')
        if (octets.size != 3 || octets.any { it.toIntOrNull() !in 0..255 }) return@withContext emptyList()
        if (port !in 1..65535) return@withContext emptyList()

        val candidates = (1..254).map { "$cleanPrefix.$it" }.filter { it != localIp }
        val total = candidates.size
        val connectSem = Semaphore(maxConcurrency.coerceIn(1, 32))
        val httpSem = Semaphore(2)
        val scannedCount = AtomicInteger(0)
        val foundList = CopyOnWriteArrayList<ConsoleProbeResult>()
        val seen = ConcurrentHashMap.newKeySet<String>()

        coroutineScope {
            val jobs = candidates.map { candidate ->
                async {
                    try {
                        if (!isActive) return@async
                        val open = connectSem.withPermit {
                            if (!isActive) return@withPermit false
                            runCatching {
                                Socket().use { sock ->
                                    sock.connect(InetSocketAddress(candidate, port), portTimeoutMs)
                                }
                                true
                            }.getOrDefault(false)
                        }
                        if (!open || !isActive) return@async
                        val probeResult = httpSem.withPermit {
                            if (!isActive) null else getStatus(candidate, port, connectTimeoutMs = 1_000, readTimeoutMs = 1_500).getOrNull()
                        }
                        if (probeResult != null && seen.add("${probeResult.host}:${probeResult.port}")) {
                            foundList += probeResult
                            onFound(probeResult)
                        }
                    } finally {
                        if (isActive) {
                            onProgress(scannedCount.incrementAndGet(), total)
                        }
                    }
                }
            }
            jobs.awaitAll()
        }
        foundList.sortedBy { it.host.substringAfterLast('.').toIntOrNull() ?: 0 }
    }

    internal fun extractXRegistryNickname(bytes: ByteArray): String? {
        var entry = DATA_START
        var guard = 0
        var lastMatch: Pair<Int, Int>? = null
        while (entry + 9 <= bytes.size && guard++ < MAX_XREG_ENTRIES) {
            val flags = u16(bytes, entry)
            val offString = u16(bytes, entry + 2)
            val lenData = u16(bytes, entry + 6)
            val type = u8(bytes, entry + 8)
            val dataOffset = entry + 9
            if (offString == END_MARKER) break
            if (flags == 0 && offString == 0 && lenData == 0 && type == 0) break

            val isActiveEntry = type != 0 && lenData > 0
            val keyLenPos = offString + STRING_HEADER
            if (isActiveEntry && keyLenPos + 3 <= bytes.size) {
                val keyLen = u16(bytes, keyLenPos)
                val name = cString(bytes, keyLenPos + 3, keyLen)
                if (name == "/setting/system/nickname" && dataOffset + lenData <= bytes.size) {
                    lastMatch = dataOffset to lenData
                }
            }
            entry = dataOffset + lenData + 1
        }
        val (offset, len) = lastMatch ?: return null
        return cString(bytes, offset, len).trim().ifBlank { null }
    }

    private suspend fun <T> withAdminRetry(
        host: String,
        port: Int,
        adminPassword: String,
        block: suspend () -> T,
    ): T = try {
        block()
    } catch (e: ConsoleWebmanException.AdminRequired) {
        if (adminPassword.isBlank()) throw e
        activateAdmin(host, port, adminPassword)
        block()
    }

    private suspend fun activateAdmin(
        host: String,
        port: Int,
        adminPassword: String,
    ) {
        val status = getStatus(host, port).getOrNull()
        if (status?.isAdmin == true) return
        if (adminPassword.isBlank()) throw ConsoleWebmanException.AdminRequired()
        try {
            getText(
                host = host,
                port = port,
                pathWithQuery = ADMIN_ENABLE_PREFIX + encodeComponent(adminPassword),
                connectTimeoutMs = 1_500,
                readTimeoutMs = 2_500,
                maxBytes = DEFAULT_STATUS_BYTES,
            )
        } catch (_: ConsoleWebmanException.AdminRequired) {
            throw ConsoleWebmanException.InvalidAdminPassword()
        } catch (_: ConsoleWebmanException.BadResponse) {
            throw ConsoleWebmanException.InvalidAdminPassword()
        }
        if (getStatus(host, port).getOrNull()?.isAdmin != true) {
            throw ConsoleWebmanException.InvalidAdminPassword()
        }
    }

    private suspend fun getText(
        host: String,
        port: Int,
        pathWithQuery: String,
        forceClose: Boolean = false,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxBytes: Int,
    ): String = String(
        getBytes(host, port, pathWithQuery, forceClose, connectTimeoutMs, readTimeoutMs, maxBytes),
        Charsets.UTF_8,
    )

    private suspend fun getBytes(
        host: String,
        port: Int,
        pathWithQuery: String,
        forceClose: Boolean = false,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxBytes: Int,
    ): ByteArray {
        val cleanHost = sanitizeHost(host)
        if (cleanHost.isEmpty() || port !in 1..65535) {
            throw ConsoleWebmanException.InvalidAddress(host.ifBlank { trMsg("desconhecido", "unknown", "desconocido") })
        }
        val authorityHost = if (':' in cleanHost) "[$cleanHost]" else cleanHost
        val normalized = if (pathWithQuery.startsWith("/")) pathWithQuery else "/$pathWithQuery"
        val url = runCatching {
            URI.create("http://$authorityHost:$port$normalized").toURL()
        }.getOrElse {
            throw ConsoleWebmanException.InvalidAddress(cleanHost)
        }
        return globalHttpSemaphore.withPermit {
            hostSemaphore(cleanHost, port).withPermit {
                coroutineScope {
                    val connRef = AtomicReference<HttpURLConnection?>(null)
                    val cancelled = AtomicBoolean(false)
                    val cancelWatcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.set(true)
                            runCatching { connRef.getAndSet(null)?.disconnect() }
                        }
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            val connection = (url.openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                connectTimeout = connectTimeoutMs
                                readTimeout = readTimeoutMs
                                useCaches = false
                                instanceFollowRedirects = false
                                if (forceClose || !normalized.startsWith("/dev_")) {
                                    setRequestProperty("Connection", "close")
                                }
                            }
                            connRef.set(connection)
                            if (cancelled.get()) {
                                runCatching { connRef.getAndSet(null)?.disconnect() }
                                throw CancellationException("HTTP request cancelled")
                            }
                            ensureActive()
                            val code = connection.responseCode
                            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                            val bytes = stream?.use { readLimited(it, maxBytes) { ensureActive() } } ?: ByteArray(0)
                            when (code) {
                                in 200..299 -> bytes
                                400 -> {
                                    val clean = stripSimpleHtml(String(bytes, Charsets.UTF_8))
                                    val adminDisabled = clean.lineSequence().any { line ->
                                        val status = line.trim().trimEnd('!', '.')
                                        status.equals("ADMIN Disabled", ignoreCase = true) ||
                                            status.equals("ADMIN Desativado", ignoreCase = true) ||
                                            status.equals("ERROR ADMIN Disabled", ignoreCase = true) ||
                                            status.equals("ERRO ADMIN Desativado", ignoreCase = true)
                                    }
                                    if (adminDisabled) throw ConsoleWebmanException.AdminRequired()
                                    if (clean.isNotBlank()) {
                                        throw ConsoleWebmanException.BadResponse(
                                            trMsg("O console recusou o comando.", "The console rejected the command.", "La consola rechazó el comando."),
                                            serverDetail = clean.take(180),
                                        )
                                    }
                                    throw ConsoleWebmanException.Http(400)
                                }
                                403 -> throw ConsoleWebmanException.Forbidden()
                                404 -> throw ConsoleWebmanException.NotFound(normalized)
                                503 -> throw ConsoleWebmanException.Busy()
                                else -> throw ConsoleWebmanException.Http(code)
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: ConsoleWebmanException) {
                        if (cancelled.get()) throw CancellationException("HTTP request cancelled", e)
                        ensureActive()
                        throw e
                    } catch (e: IOException) {
                        if (cancelled.get()) throw CancellationException("HTTP request cancelled", e)
                        ensureActive()
                        throw mapIoException(e)
                    } finally {
                        val activeConn = connRef.getAndSet(null)
                        cancelWatcher.cancel()
                        runCatching { activeConn?.disconnect() }
                    }
                }
            }
        }
    }

    private inline fun readLimited(
        stream: java.io.InputStream,
        maxBytes: Int,
        checkActive: () -> Unit = {},
    ): ByteArray {
        val out = ByteArrayOutputStream(minOf(8192, maxBytes))
        val buf = ByteArray(4096)
        var total = 0
        while (total < maxBytes) {
            checkActive()
            val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (read <= 0) break
            checkActive()
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    private fun mapIoException(e: IOException): ConsoleWebmanException = when (e) {
        is ConsoleWebmanException -> e
        is ConnectException,
        is NoRouteToHostException,
        is UnknownHostException,
        is PortUnreachableException,
        -> ConsoleWebmanException.Offline(e)
        is SocketTimeoutException ->
            if (e.message?.contains("connect", ignoreCase = true) == true) {
                ConsoleWebmanException.Offline(e)
            } else {
                ConsoleWebmanException.Timeout(e)
            }
        is InterruptedIOException -> ConsoleWebmanException.Timeout(e)
        else -> ConsoleWebmanException.Network(e)
    }

    private fun isFatal(e: ConsoleWebmanException): Boolean =
        e is ConsoleWebmanException.Offline || e is ConsoleWebmanException.Forbidden || e is ConsoleWebmanException.InvalidAddress

    private fun isTransientXmbError(e: ConsoleWebmanException): Boolean =
        e is ConsoleWebmanException.Busy || e is ConsoleWebmanException.Network || e is ConsoleWebmanException.Timeout

    private fun sanitizeFirmwareText(raw: String): String {
        var cleaned = stripSimpleHtml(raw).replace('\u00A0', ' ')
        val colon = cleaned.indexOf(':')
        if (colon in 0..20) {
            cleaned = cleaned.substring(colon + 1)
        }
        val tokens = cleaned.split(WHITESPACE_RUN_REGEX)
            .map { it.trim(',', ';', '(', ')') }
            .filter { it.isNotBlank() && SAFE_FW_TOKEN_REGEX.matches(it) }
            .filterNot { it.equals("NAND", ignoreCase = true) || it.equals("NOR", ignoreCase = true) }
        return tokens.joinToString(" ").trim()
    }

    private fun stripSimpleHtml(raw: String): String =
        HTML_TAG_REGEX.replace(raw, " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun encodeComponent(value: String): String = buildString {
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val i = b.toInt() and 0xFF
            val c = i.toChar()
            val unreserved = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == '~'
            if (b >= 0 && unreserved) {
                append(c)
            } else {
                append('%')
                append(UNRESERVED_HEX[(i ushr 4) and 0x0F])
                append(UNRESERVED_HEX[i and 0x0F])
            }
        }
    }

    private fun fahrenheitToCelsius(f: Int): Int = ((f - 32) * 5) / 9

    private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

    private fun u16(b: ByteArray, i: Int): Int = (u8(b, i) shl 8) or u8(b, i + 1)

    private fun cString(b: ByteArray, offset: Int, maxLen: Int): String {
        if (offset < 0 || offset >= b.size) return ""
        val end = (offset + maxLen).coerceAtMost(b.size)
        var i = offset
        while (i < end && b[i] != 0.toByte()) i++
        return String(b, offset, i - offset, Charsets.UTF_8)
    }

    private inline fun <T> resultOf(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }
}
