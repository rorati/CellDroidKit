package dev.celldroid.kit.console

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.celldroid.core.net.ConsoleFanMode
import dev.celldroid.core.net.ConsoleProbeResult
import dev.celldroid.core.net.ConsoleWebmanClient
import dev.celldroid.core.net.ConsoleWebmanException
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.connectionKey
import dev.celldroid.kit.model.defaultConsoleNameForHost
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed interface ConsoleConnectionState {
    data object Disconnected : ConsoleConnectionState
    data object Scanning : ConsoleConnectionState
    data class Connecting(
        val host: String,
        val name: String = host,
    ) : ConsoleConnectionState
    data class Connected(
        val profileId: String,
        val name: String,
        val host: String,
        val port: Int,
        val webmanVersion: String?,
        val cpuTempC: Int?,
        val rsxTempC: Int?,
        val isLiteEdition: Boolean = false,
        val autoDetected: Boolean = false,
        val fanPercent: Int? = null,
        val fanMode: ConsoleFanMode? = null,
        val fanTargetValue: Int? = null,
        val freeHddText: String? = null,
        val freeRamKb: Long? = null,
        val uptime: String? = null,
        val firmware: String? = null,
        val confirmationEpoch: Long = 0L,
    ) : ConsoleConnectionState
    data class Offline(
        val host: String,
        val message: String,
    ) : ConsoleConnectionState
}

enum class ConnectTestStage {
    CONNECTING,
    READING_NAME,
    LOADING_STATUS,
}

data class ConnectProfileOutcome(
    val profile: ConsoleProfile,
    val status: ConsoleProbeResult?,
)

data class DiscoveredConsole(
    val host: String,
    val port: Int,
    val name: String,
    val webmanVersion: String?,
    val cpuTempC: Int?,
    val rsxTempC: Int?,
    val isLiteEdition: Boolean = false,
)

data class NetworkScanProgress(
    val scanned: Int,
    val total: Int,
    val subnetPrefix: String?,
)

sealed interface NetworkScanOutcome {
    data class Completed(
        val consoles: List<DiscoveredConsole>,
        val subnetPrefix: String,
    ) : NetworkScanOutcome

    data object WifiRequired : NetworkScanOutcome
}

/**
 * Gerencia a conexão multi-console com o servidor local webMAN MOD **exclusivamente com o app aberto**,
 * replicando o fluxo do wMANdroid (ping -> leitura de nome xRegistry -> status -> notificação TV -> polling).
 * Em segundo plano ([suspendForBackground]), toda varredura, socket e polling são encerrados imediatamente.
 */
class ConsoleConnectionManager(
    private val context: Context?,
    private val scope: CoroutineScope,
    private val pingFn: suspend (String, Int) -> Result<Unit> = { host, port ->
        ConsoleWebmanClient.ping(host, port)
    },
    private val probeFn: suspend (String, Int) -> Result<ConsoleProbeResult> = { host, port ->
        ConsoleWebmanClient.getStatus(host, port)
    },
    private val deviceNameFn: suspend (String, Int, String) -> String? = { host, port, pwd ->
        ConsoleWebmanClient.getDeviceName(host, port, pwd)
    },
    private val notifyConnectFn: suspend (String, Int, String) -> Result<Unit> = { host, port, msg ->
        ConsoleWebmanClient.sendConnectNotification(host, port, msg)
    },
    private val discoverFn: suspend (Int) -> ConsoleProbeResult? = { port ->
        discoverWifiConsole(context, port)
    },
    private val scanFn: suspend (
        port: Int,
        onProgress: (NetworkScanProgress) -> Unit,
        onFound: suspend (ConsoleProbeResult) -> Unit,
    ) -> Pair<String, List<ConsoleProbeResult>>? = { port, onProgress, onFound ->
        scanWifiSubnet(context, port, onProgress, onFound)
    },
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) {
    private val _state = MutableStateFlow<ConsoleConnectionState>(ConsoleConnectionState.Disconnected)
    val state: StateFlow<ConsoleConnectionState> = _state.asStateFlow()

    private val _connectedEvents = MutableSharedFlow<ConsoleConnectionState.Connected>(extraBufferCapacity = 4)
    val connectedEvents: SharedFlow<ConsoleConnectionState.Connected> = _connectedEvents.asSharedFlow()

    private val _unexpectedDisconnectEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val unexpectedDisconnectEvents: SharedFlow<String> = _unexpectedDisconnectEvents.asSharedFlow()

    private val stateLock = Any()

    private var suspendedInBackground = false

    private var manualDisconnected = false

    private var statusSheetOpen = false

    private var activeProfileKey: String? = null

    private var lastNotifiedConnectionKey: String? = null

    private var activeJob: Job? = null

    private val activeScanJobs = HashSet<Job>()

    private var stateGeneration: Long = 0L

    private var backgroundSuspendSeq: Long = 0L

    private var confirmationEpochSeq: Long = 0L

    private fun isGenerationActive(gen: Long): Boolean = synchronized(stateLock) {
        gen == stateGeneration && !suspendedInBackground && !manualDisconnected
    }

    fun setStatusSheetOpen(open: Boolean) {
        synchronized(stateLock) {
            statusSheetOpen = open
        }
    }

    fun onForeground(
        activeProfile: ConsoleProfile?,
        wmanInstalled: Boolean,
        allowAutoScan: Boolean = true,
        onAutoDiscoveredConsole: suspend (ConsoleProfile) -> Boolean,
    ) {
        synchronized(stateLock) {
            suspendedInBackground = false
            if (manualDisconnected) return
            val gen = ++stateGeneration
            activeJob?.cancel()
            if (activeProfile != null) {
                activeProfileKey = activeProfile.connectionKey()
                _state.value = ConsoleConnectionState.Connecting(activeProfile.host, activeProfile.name)
            }
            activeJob = scope.launch {
                var resolvedProfile = activeProfile
                var connectedResult: ConsoleProbeResult? = null
                var lastError: Throwable? = null
                var autoDetected = false

                if (activeProfile != null) {
                    val probe = probeFn(activeProfile.host, activeProfile.port)
                    connectedResult = probe.getOrNull()
                    lastError = probe.exceptionOrNull()
                }

                if (connectedResult == null && allowAutoScan && isGenerationActive(gen)) {
                    synchronized(stateLock) {
                        if (gen != stateGeneration || suspendedInBackground || manualDisconnected) return@launch
                        _state.value = ConsoleConnectionState.Scanning
                    }
                    val found = discoverFn(activeProfile?.port ?: ConsoleWebmanClient.DEFAULT_PORT)
                    if (found != null && isGenerationActive(gen)) {
                        val sameAsSaved = activeProfile != null &&
                            activeProfile.host == found.host &&
                            activeProfile.port == found.port
                        val discoveredProfile = if (sameAsSaved) {
                            activeProfile.copy(isActive = true)
                        } else {
                            val discoveredName = deviceNameFn(found.host, found.port, "")
                                ?.trim()
                                ?.takeIf { it.isNotBlank() }
                                ?: defaultConsoleNameForHost(found.host)
                            ConsoleProfile(
                                id = "wifi-${found.host}:${found.port}",
                                name = discoveredName,
                                host = found.host,
                                port = found.port,
                                adminPassword = "",
                                isActive = true,
                            )
                        }
                        if (isGenerationActive(gen)) {
                            val persisted = runCatching {
                                onAutoDiscoveredConsole(discoveredProfile)
                            }.onFailure { err ->
                                if (err is CancellationException) throw err
                                if (lastError == null) lastError = err
                            }.getOrDefault(false)
                            if (persisted && isGenerationActive(gen)) {
                                resolvedProfile = discoveredProfile
                                connectedResult = found
                                autoDetected = true
                            }
                        }
                    }
                }

                var shouldEmitConnected: ConsoleConnectionState.Connected? = null
                val finalProfile = resolvedProfile
                val finalResult = connectedResult
                synchronized(stateLock) {
                    if (gen != stateGeneration || suspendedInBackground || manualDisconnected) {
                        if (suspendedInBackground || manualDisconnected) {
                            _state.value = ConsoleConnectionState.Disconnected
                        }
                        return@launch
                    }
                    if (finalResult == null || finalProfile == null) {
                        _state.value = if (activeProfile != null) {
                            ConsoleConnectionState.Offline(
                                host = activeProfile.host,
                                message = friendlyConnectionError(lastError),
                            )
                        } else {
                            ConsoleConnectionState.Disconnected
                        }
                        return@launch
                    }
                    activeProfileKey = finalProfile.connectionKey()
                    val confirmedEpoch = ++confirmationEpochSeq
                    val connectedState = finalResult.toConnectedState(finalProfile, autoDetected, confirmedEpoch)
                    _state.value = connectedState
                    val connKey = finalProfile.connectionKey()
                    if (connKey != lastNotifiedConnectionKey) {
                        lastNotifiedConnectionKey = connKey
                        shouldEmitConnected = connectedState
                    }
                }
                shouldEmitConnected?.let { _connectedEvents.tryEmit(it) }
                if (finalProfile != null && finalResult != null) {
                    val activeEpoch = (_state.value as? ConsoleConnectionState.Connected)?.confirmationEpoch ?: 0L
                    runForegroundPollLoop(finalProfile, autoDetected, gen, activeEpoch)
                }
            }
        }
    }

    /**
     * Fluxo completo do `ConnectViewModel.testAndConnect()` do wMANdroid:
     * ping -> leitura opcional de nome via xRegistry -> persistência e ativação -> status completo ->
     * popup opcional na TV -> estado Conectado + polling em foreground.
     */
    suspend fun testAndConnectProfile(
        initialProfile: ConsoleProfile,
        readDeviceNameWhenBlank: Boolean,
        notifyMessage: String,
        onStageChange: (ConnectTestStage) -> Unit,
        onPersistConsole: suspend (ConsoleProfile) -> Unit,
    ): Result<ConnectProfileOutcome> {
        val (startGen, suspendSeqAtStart) = synchronized(stateLock) {
            stateGeneration to backgroundSuspendSeq
        }

        onStageChange(ConnectTestStage.CONNECTING)
        val pingResult = pingFn(initialProfile.host, initialProfile.port)
        if (pingResult.isFailure) {
            return Result.failure(
                pingResult.exceptionOrNull() ?: IOException(friendlyConnectionError(null)),
            )
        }

        val gen = synchronized(stateLock) {
            if (stateGeneration != startGen || backgroundSuspendSeq != suspendSeqAtStart) {
                return Result.failure(ConsoleWebmanException.BadResponse(cancelledConnectionMessage()))
            }
            suspendedInBackground = false
            manualDisconnected = false
            activeJob?.cancel()
            activeJob = null
            ++stateGeneration
        }

        val resolvedProfile = if (readDeviceNameWhenBlank) {
            onStageChange(ConnectTestStage.READING_NAME)
            val deviceName = runCatching {
                deviceNameFn(initialProfile.host, initialProfile.port, initialProfile.adminPassword)
            }.getOrNull()
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            val finalName = deviceName ?: defaultConsoleNameForHost(initialProfile.host)
            initialProfile.copy(name = finalName)
        } else {
            initialProfile
        }

        if (!isGenerationActive(gen)) {
            return Result.failure(ConsoleWebmanException.BadResponse(cancelledConnectionMessage()))
        }

        onStageChange(ConnectTestStage.LOADING_STATUS)
        runCatching {
            onPersistConsole(resolvedProfile)
        }.onFailure { err ->
            if (err is CancellationException) throw err
            return Result.failure(err)
        }

        val status = probeFn(resolvedProfile.host, resolvedProfile.port).getOrNull()
        if (status != null && !status.isLiteEdition && notifyMessage.isNotBlank() && isGenerationActive(gen)) {
            scope.launch {
                runCatching { notifyConnectFn(resolvedProfile.host, resolvedProfile.port, notifyMessage) }
            }
        }

        val baseProbeResult = status ?: ConsoleProbeResult(
            host = resolvedProfile.host,
            port = resolvedProfile.port,
            webmanVersion = null,
            cpuTempC = null,
            rsxTempC = null,
        )

        var emittedState: ConsoleConnectionState.Connected? = null
        synchronized(stateLock) {
            if (gen == stateGeneration && !suspendedInBackground && !manualDisconnected) {
                activeProfileKey = resolvedProfile.connectionKey()
                lastNotifiedConnectionKey = resolvedProfile.connectionKey()
                activeJob?.cancel()
                val confirmedEpoch = ++confirmationEpochSeq
                val connectedState = baseProbeResult.toConnectedState(
                    profile = resolvedProfile,
                    autoDetected = false,
                    confirmationEpoch = confirmedEpoch,
                )
                _state.value = connectedState
                emittedState = connectedState
                activeJob = scope.launch {
                    runForegroundPollLoop(
                        profile = resolvedProfile,
                        autoDetected = false,
                        gen = gen,
                        confirmationEpoch = confirmedEpoch,
                    )
                }
            }
        }
        val confirmedState = emittedState
            ?: return Result.failure(ConsoleWebmanException.BadResponse(cancelledConnectionMessage()))
        _connectedEvents.tryEmit(confirmedState)
        return Result.success(ConnectProfileOutcome(resolvedProfile, status))
    }

    fun selectProfile(profile: ConsoleProfile) {
        synchronized(stateLock) {
            manualDisconnected = false
            suspendedInBackground = false
            val gen = ++stateGeneration
            activeProfileKey = profile.connectionKey()
            activeJob?.cancel()
            _state.value = ConsoleConnectionState.Connecting(profile.host, profile.name)
            activeJob = scope.launch {
                val probe = probeFn(profile.host, profile.port)
                val result = probe.getOrNull()
                var shouldEmit: ConsoleConnectionState.Connected? = null
                synchronized(stateLock) {
                    if (gen != stateGeneration || suspendedInBackground || manualDisconnected) {
                        if (suspendedInBackground || manualDisconnected) {
                            _state.value = ConsoleConnectionState.Disconnected
                        }
                        return@launch
                    }
                    if (result == null) {
                        _state.value = ConsoleConnectionState.Offline(
                            host = profile.host,
                            message = friendlyConnectionError(probe.exceptionOrNull()),
                        )
                        return@launch
                    }
                    val confirmedEpoch = ++confirmationEpochSeq
                    val connectedState = result.toConnectedState(profile, autoDetected = false, confirmationEpoch = confirmedEpoch)
                    _state.value = connectedState
                    lastNotifiedConnectionKey = profile.connectionKey()
                    shouldEmit = connectedState
                }
                shouldEmit?.let { _connectedEvents.tryEmit(it) }
                if (result != null) {
                    val activeEpoch = shouldEmit?.confirmationEpoch
                        ?: (_state.value as? ConsoleConnectionState.Connected)?.confirmationEpoch
                        ?: 0L
                    runForegroundPollLoop(profile, autoDetected = false, gen = gen, confirmationEpoch = activeEpoch)
                }
            }
        }
    }

    fun onConsoleRemoved(remainingActive: ConsoleProfile?) {
        val toSelect = synchronized(stateLock) {
            if (remainingActive == null) {
                ++stateGeneration
                activeJob?.cancel()
                activeJob = null
                activeProfileKey = null
                lastNotifiedConnectionKey = null
                statusSheetOpen = false
                _state.value = ConsoleConnectionState.Disconnected
                null
            } else if (activeProfileKey != remainingActive.connectionKey()) {
                lastNotifiedConnectionKey = null
                if (!suspendedInBackground) {
                    remainingActive
                } else {
                    activeProfileKey = remainingActive.connectionKey()
                    null
                }
            } else {
                null
            }
        }
        if (toSelect != null) {
            selectProfile(toSelect)
        }
    }

    /** Desconecta manualmente até o usuário selecionar ou adicionar um Console novamente. */
    fun disconnectManually() {
        synchronized(stateLock) {
            ++stateGeneration
            manualDisconnected = true
            statusSheetOpen = false
            lastNotifiedConnectionKey = null
            activeJob?.cancel()
            activeJob = null
            _state.value = ConsoleConnectionState.Disconnected
        }
    }

    /** Atualiza uma vez o status do Console ativo (usado pela folha de status a cada 5s). */
    suspend fun refreshStatusOnce(profile: ConsoleProfile): Result<ConsoleProbeResult> {
        val expectedKey = profile.connectionKey()
        val (startGen, autoDetected, priorEpoch) = synchronized(stateLock) {
            val currentConnected = _state.value as? ConsoleConnectionState.Connected
            Triple(
                stateGeneration,
                currentConnected?.autoDetected ?: false,
                currentConnected?.confirmationEpoch,
            )
        }
        val refresh = probeFn(profile.host, profile.port)
        val result = refresh.getOrNull()
        if (result != null) {
            synchronized(stateLock) {
                if (
                    startGen == stateGeneration &&
                    (activeProfileKey == null || activeProfileKey == expectedKey) &&
                    !suspendedInBackground &&
                    !manualDisconnected
                ) {
                    activeProfileKey = expectedKey
                    val activeEpoch = (_state.value as? ConsoleConnectionState.Connected)?.confirmationEpoch
                        ?: priorEpoch
                        ?: ++confirmationEpochSeq
                    _state.value = result.toConnectedState(
                        profile = profile,
                        autoDetected = autoDetected,
                        confirmationEpoch = activeEpoch,
                    )
                    if (activeJob?.isActive != true) {
                        val gen = ++stateGeneration
                        activeJob = scope.launch {
                            runForegroundPollLoop(profile, autoDetected, gen, activeEpoch)
                        }
                    }
                }
            }
        }
        return refresh
    }

    /** Cancela imediatamente qualquer varredura de rede em andamento. */
    fun cancelNetworkScan() {
        val jobsToCancel = synchronized(stateLock) {
            activeScanJobs.toList().also { activeScanJobs.clear() }
        }
        jobsToCancel.forEach { it.cancel() }
    }

    /** Interrompe imediatamente conexões e varreduras quando o aplicativo vai para segundo plano. */
    fun suspendForBackground() {
        val scanJobsToCancel = synchronized(stateLock) {
            ++stateGeneration
            ++backgroundSuspendSeq
            suspendedInBackground = true
            activeJob?.cancel()
            activeJob = null
            val pendingScans = activeScanJobs.toList()
            activeScanJobs.clear()
            _state.value = ConsoleConnectionState.Disconnected
            pendingScans
        }
        scanJobsToCancel.forEach { it.cancel() }
    }

    suspend fun scanLocalNetwork(
        port: Int = ConsoleWebmanClient.DEFAULT_PORT,
        onProgress: (NetworkScanProgress) -> Unit = {},
        onFound: suspend (DiscoveredConsole) -> Unit = {},
    ): NetworkScanOutcome {
        val callerJob = currentCoroutineContext()[Job]
        if (callerJob != null) {
            synchronized(stateLock) {
                activeScanJobs.add(callerJob)
            }
        }
        try {
            val discovered = CopyOnWriteArrayList<DiscoveredConsole>()
            val seenKeys = ConcurrentHashMap.newKeySet<String>()

            suspend fun resolveDiscovered(probe: ConsoleProbeResult): DiscoveredConsole {
                val resolvedName = try {
                    deviceNameFn(probe.host, probe.port, "")
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    null
                } ?: defaultConsoleNameForHost(probe.host)
                return DiscoveredConsole(
                    host = probe.host,
                    port = probe.port,
                    name = resolvedName,
                    webmanVersion = probe.webmanVersion,
                    cpuTempC = probe.cpuTempC,
                    rsxTempC = probe.rsxTempC,
                    isLiteEdition = probe.isLiteEdition,
                )
            }

            val (prefix, results) = scanFn(port, onProgress) { probe ->
                val item = resolveDiscovered(probe)
                if (seenKeys.add("${item.host}:${item.port}")) {
                    discovered += item
                    onFound(item)
                }
            } ?: return NetworkScanOutcome.WifiRequired

            for (probe in results) {
                val key = "${probe.host}:${probe.port}"
                if (seenKeys.add(key)) {
                    val item = resolveDiscovered(probe)
                    discovered += item
                    onFound(item)
                }
            }

            return NetworkScanOutcome.Completed(
                consoles = discovered.sortedBy { it.host.substringAfterLast('.').toIntOrNull() ?: 0 },
                subnetPrefix = prefix,
            )
        } finally {
            if (callerJob != null) {
                synchronized(stateLock) {
                    activeScanJobs.remove(callerJob)
                }
            }
        }
    }

    private suspend fun runForegroundPollLoop(
        profile: ConsoleProfile,
        autoDetected: Boolean,
        gen: Long,
        confirmationEpoch: Long,
    ) {
        try {
            while (isGenerationActive(gen) && scope.isActive) {
                delay(pollIntervalMs)
                if (!isGenerationActive(gen)) break
                val refresh = probeFn(profile.host, profile.port)
                val result = refresh.getOrNull()
                var shouldStop = false
                var unexpectedOfflineHost: String? = null
                synchronized(stateLock) {
                    if (gen != stateGeneration || suspendedInBackground || manualDisconnected) {
                        shouldStop = true
                    } else if (result == null) {
                        if (!statusSheetOpen) {
                            val wasConnected = _state.value is ConsoleConnectionState.Connected
                            _state.value = ConsoleConnectionState.Offline(
                                host = profile.host,
                                message = friendlyConnectionError(refresh.exceptionOrNull()),
                            )
                            if (wasConnected) {
                                lastNotifiedConnectionKey = null
                                unexpectedOfflineHost = profile.host
                            }
                            shouldStop = true
                        }
                    } else {
                        _state.value = result.toConnectedState(profile, autoDetected, confirmationEpoch)
                    }
                }
                unexpectedOfflineHost?.let { _unexpectedDisconnectEvents.tryEmit(it) }
                if (shouldStop) break
            }
        } catch (ce: CancellationException) {
            throw ce
        }
    }

    private fun ConsoleProbeResult.toConnectedState(
        profile: ConsoleProfile,
        autoDetected: Boolean,
        confirmationEpoch: Long = 0L,
    ) = ConsoleConnectionState.Connected(
        profileId = profile.id,
        name = profile.name.ifBlank { profile.host },
        host = profile.host,
        port = profile.port,
        webmanVersion = webmanVersion,
        cpuTempC = cpuTempC,
        rsxTempC = rsxTempC,
        isLiteEdition = isLiteEdition,
        autoDetected = autoDetected,
        fanPercent = fanPercent,
        fanMode = fanMode,
        fanTargetValue = fanTargetValue,
        freeHddText = freeHddText,
        freeRamKb = freeRamKb,
        uptime = uptime,
        firmware = firmware,
        confirmationEpoch = confirmationEpoch,
    )

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 15_000L

        fun friendlyConnectionError(
            error: Throwable?,
            showTechnicalDetails: Boolean = BuildConfig.DEBUG,
        ): String {
            val lang = Locale.getDefault().language.lowercase(Locale.ROOT)
            return when (error) {
                is ConsoleWebmanException.Offline -> when (lang) {
                    "pt" -> "PS3 não encontrado na rede. Verifique se ele está ligado, na mesma rede Wi-Fi e se o IP está correto."
                    "es" -> "PS3 no encontrado en la red. Verifica si está encendido, en la misma red Wi-Fi y si la IP es correcta."
                    else -> "PS3 not found on the network. Check if it is on, on the same Wi-Fi network, and if the IP is correct."
                }
                is ConsoleWebmanException.Timeout, is SocketTimeoutException -> when (lang) {
                    "pt" -> "Tempo esgotado. Verifique se o PS3 está ligado, na mesma rede Wi-Fi e se o IP está correto."
                    "es" -> "Tiempo de espera agotado. Verifica si el PS3 está encendido, en la misma red Wi-Fi y si la IP es correcta."
                    else -> "Timeout. Check if the PS3 is on, on the same Wi-Fi network, and if the IP is correct."
                }
                is ConsoleWebmanException.Network -> when (lang) {
                    "pt" -> "A conexão com o PS3 foi interrompida."
                    "es" -> "Se interrumpió la conexión con el PS3."
                    else -> "The connection to the PS3 was interrupted."
                }
                is ConsoleWebmanException.AdminRequired -> when (lang) {
                    "pt" -> "Este comando exige o modo Admin do webMAN MOD no PS3."
                    "es" -> "Este comando requiere el modo Admin de webMAN MOD en el PS3."
                    else -> "This command requires webMAN MOD Admin mode on the PS3."
                }
                is ConsoleWebmanException.InvalidAdminPassword -> when (lang) {
                    "pt" -> "Senha Admin do webMAN MOD recusada pelo PS3."
                    "es" -> "El PS3 rechazó la contraseña Admin de webMAN MOD."
                    else -> "The PS3 rejected the webMAN MOD Admin password."
                }
                is ConsoleWebmanException.Forbidden -> when (lang) {
                    "pt" -> "O webMAN MOD no PS3 bloqueou o acesso deste aparelho. Confira as configurações de acesso remoto."
                    "es" -> "webMAN MOD en el PS3 bloqueó este dispositivo. Revisa los ajustes de acceso remoto."
                    else -> "webMAN MOD on the PS3 blocked this device. Check remote access settings."
                }
                is ConsoleWebmanException.Busy -> when (lang) {
                    "pt" -> "O webMAN MOD no PS3 está ocupado no momento."
                    "es" -> "webMAN MOD en el PS3 está ocupado en este momento."
                    else -> "webMAN MOD on the PS3 is currently busy."
                }
                is ConsoleWebmanException.NotFound -> when (lang) {
                    "pt" -> "Recurso ou comando indisponível nesta versão do webMAN MOD no PS3."
                    "es" -> "Recurso o comando no disponible en esta versión de webMAN MOD en el PS3."
                    else -> "Resource or command unavailable in this version of webMAN MOD on the PS3."
                }
                is ConsoleWebmanException.InvalidAddress, is UnknownHostException -> when (lang) {
                    "pt" -> "Endereço não encontrado. Confira se digitou o IP do PS3 corretamente."
                    "es" -> "Dirección no encontrada. Comprueba si escribiste correctamente la IP del PS3."
                    else -> "Address not found. Check if you entered the PS3 IP correctly."
                }
                is ConsoleWebmanException.Http -> {
                    val base = when (lang) {
                        "pt" -> "Resposta inesperada do webMAN MOD no PS3."
                        "es" -> "Respuesta inesperada de webMAN MOD en el PS3."
                        else -> "Unexpected response from webMAN MOD on the PS3."
                    }
                    if (showTechnicalDetails) "$base (HTTP ${error.code})" else base
                }
                is ConsoleWebmanException.BadResponse -> {
                    val base = when (lang) {
                        "pt" -> "Resposta inesperada do webMAN MOD no PS3."
                        "es" -> "Respuesta inesperada de webMAN MOD en el PS3."
                        else -> "Unexpected response from webMAN MOD on the PS3."
                    }
                    val tech = error.serverDetail?.trim()?.takeIf { it.isNotEmpty() }
                    if (showTechnicalDetails && tech != null) "$base ($tech)" else base
                }
                is IOException -> when (lang) {
                    "pt" -> "Não foi possível alcançar o PS3. Confira se ele está ligado na mesma rede Wi-Fi e com o webMAN MOD ativo."
                    "es" -> "No se pudo alcanzar el PS3. Comprueba si está encendido en la misma red Wi-Fi y con webMAN MOD activo."
                    else -> "Could not reach the PS3. Check if it's on the same Wi-Fi network with webMAN MOD active."
                }
                else -> {
                    val base = fallbackMessage(lang)
                    val tech = error?.javaClass?.simpleName?.takeIf { showTechnicalDetails && it.isNotBlank() }
                    if (tech != null) "$base ($tech)" else base
                }
            }
        }

        private fun fallbackMessage(lang: String): String = when (lang) {
            "pt" -> "Não foi possível conectar ao PS3. Verifique o IP e a rede Wi-Fi."
            "es" -> "No se pudo conectar al PS3. Verifica la IP y la red Wi-Fi."
            else -> "Could not connect to the PS3. Check the IP and Wi-Fi network."
        }

        private fun cancelledConnectionMessage(): String = when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
            "pt" -> "Conexão substituída ou cancelada."
            "es" -> "Conexión reemplazada o cancelada."
            else -> "Connection superseded or cancelled."
        }

        internal suspend fun discoverWifiConsole(context: Context?, port: Int): ConsoleProbeResult? {
            if (context != null && !isOnLocalWifiOrLan(context)) return null
            val localIp = findLocalPrivateIpv4() ?: return null
            val prefix = localIp.substringBeforeLast('.')
            if (prefix.count { it == '.' } != 2) return null
            return ConsoleWebmanClient.discoverOnSubnet(prefix, localIp, port)
        }

        internal suspend fun scanWifiSubnet(
            context: Context?,
            port: Int,
            onProgress: (NetworkScanProgress) -> Unit,
            onFound: suspend (ConsoleProbeResult) -> Unit,
        ): Pair<String, List<ConsoleProbeResult>>? {
            if (context != null && !isOnLocalWifiOrLan(context)) return null
            val localIp = findLocalPrivateIpv4() ?: return null
            val prefix = localIp.substringBeforeLast('.')
            if (prefix.count { it == '.' } != 2) return null
            onProgress(NetworkScanProgress(0, 253, prefix))
            val found = ConsoleWebmanClient.scanSubnet(
                subnetPrefix = prefix,
                localIp = localIp,
                port = port,
                onProgress = { scanned, total ->
                    onProgress(NetworkScanProgress(scanned, total, prefix))
                },
                onFound = onFound,
            )
            return prefix to found
        }

        private fun isOnLocalWifiOrLan(context: Context): Boolean = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }.getOrDefault(true)

        private fun findLocalPrivateIpv4(): String? = runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun")) continue
                val priority = if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")) 0 else 1
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates += priority to ip
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        }.getOrNull()
    }
}
