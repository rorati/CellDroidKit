package dev.celldroid.kit.console

import dev.celldroid.core.net.ConsoleProbeResult
import dev.celldroid.core.net.ConsoleWebmanException
import dev.celldroid.kit.model.ConsoleProfile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsoleConnectionManagerTest {

    @Test
    fun autoDiscoveryConnectsWhenWmanInstalledAndSuspendsInBackground() = runBlocking {
        val probeCalls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { host, port ->
                    probeCalls.incrementAndGet()
                    Result.success(ConsoleProbeResult(host, port, "1.47.50", 54, 60))
                },
                deviceNameFn = { _, _, _ -> "Console da Sala" },
                discoverFn = { port ->
                    ConsoleProbeResult("192.168.1.88", port, "1.47.50", 54, 60)
                },
                pollIntervalMs = 20L,
            )

            var discoveredProfile: ConsoleProfile? = null
            manager.onForeground(
                activeProfile = null,
                wmanInstalled = true,
                onAutoDiscoveredConsole = { profile -> discoveredProfile = profile },
            )

            val connected = withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            } as ConsoleConnectionState.Connected
            assertEquals("wifi-192.168.1.88:80", connected.profileId)
            assertEquals("Console da Sala", connected.name)
            assertEquals("192.168.1.88", connected.host)
            assertTrue(connected.autoDetected)
            assertEquals("Console da Sala", discoveredProfile?.name)
            assertEquals("192.168.1.88", discoveredProfile?.host)

            manager.suspendForBackground()
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            val snapshotAfterSuspend = probeCalls.get()
            delay(80L)
            assertEquals(snapshotAfterSuspend, probeCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testAndConnectProfileExecutesStagesPersistsAndHonorsLitePopupRule() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val notifyMessages = CopyOnWriteArrayList<String>()
            var liteMode = false
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                pingFn = { _, _ -> Result.success(Unit) },
                probeFn = { host, port ->
                    Result.success(
                        ConsoleProbeResult(
                            host = host,
                            port = port,
                            webmanVersion = "1.47.50",
                            cpuTempC = 52,
                            rsxTempC = 58,
                            isAdmin = true,
                            isLiteEdition = liteMode,
                        ),
                    )
                },
                deviceNameFn = { _, _, _ -> "Sala Principal" },
                notifyConnectFn = { _, _, msg ->
                    notifyMessages += msg
                    Result.success(Unit)
                },
                discoverFn = { null },
                pollIntervalMs = 5_000L,
            )

            val stages = CopyOnWriteArrayList<ConnectTestStage>()
            var persisted: ConsoleProfile? = null
            val initial = ConsoleProfile(
                id = "c1",
                name = "",
                host = "192.168.1.99",
                port = 8080,
                adminPassword = "pw",
                isActive = true,
            )
            val outcome = manager.testAndConnectProfile(
                initialProfile = initial,
                readDeviceNameWhenBlank = true,
                notifyMessage = "CellDroidKit conectado",
                onStageChange = { stages += it },
                onPersistConsole = { persisted = it },
            ).getOrThrow()

            assertEquals(
                listOf(
                    ConnectTestStage.CONNECTING,
                    ConnectTestStage.READING_NAME,
                    ConnectTestStage.LOADING_STATUS,
                ),
                stages.toList(),
            )
            assertEquals("Sala Principal", persisted?.name)
            assertEquals("Sala Principal", outcome.profile.name)
            val connected = manager.state.value as ConsoleConnectionState.Connected
            assertEquals("c1", connected.profileId)
            assertEquals("192.168.1.99", connected.host)
            assertEquals(8080, connected.port)

            delay(60L)
            assertEquals(listOf("CellDroidKit conectado"), notifyMessages.toList())

            notifyMessages.clear()
            liteMode = true
            manager.testAndConnectProfile(
                initialProfile = initial.copy(id = "c2", name = "Edição Lite"),
                readDeviceNameWhenBlank = false,
                notifyMessage = "CellDroidKit conectado",
                onStageChange = {},
                onPersistConsole = {},
            ).getOrThrow()
            delay(60L)
            assertTrue(notifyMessages.isEmpty())
            val liteConnected = manager.state.value as ConsoleConnectionState.Connected
            assertTrue(liteConnected.isLiteEdition)
            assertFalse(liteConnected.autoDetected)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun offlineSelectAndRemoveProfileUpdateConnectionStateCleanly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val profile1 = ConsoleProfile(id = "p1", name = "Quarto", host = "192.168.1.10", isActive = true)
            val profile2 = ConsoleProfile(id = "p2", name = "Sala", host = "192.168.1.20", isActive = true)
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { host, port ->
                    if (host == "192.168.1.20") {
                        Result.success(ConsoleProbeResult(host, port, "1.47.50", 51, 56))
                    } else {
                        Result.failure(ConsoleWebmanException.Offline())
                    }
                },
                discoverFn = { null },
                pollIntervalMs = 5_000L,
            )

            manager.onForeground(profile1, wmanInstalled = false) {}
            val offline = withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Offline }
            } as ConsoleConnectionState.Offline
            assertEquals("192.168.1.10", offline.host)
            assertTrue(offline.message.isNotBlank())

            manager.selectProfile(profile2)
            val connected = withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            } as ConsoleConnectionState.Connected
            assertEquals("p2", connected.profileId)
            assertEquals("Sala", connected.name)

            manager.onConsoleRemoved(remainingActive = null)
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun scanLocalNetworkStreamsDiscoveredConsolesAndHandlesWifiRequired() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val offlineManager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                scanFn = { _, _, _ -> null },
            )
            assertTrue(offlineManager.scanLocalNetwork() is NetworkScanOutcome.WifiRequired)

            val progressList = CopyOnWriteArrayList<NetworkScanProgress>()
            val streamed = CopyOnWriteArrayList<DiscoveredConsole>()
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                deviceNameFn = { host, _, _ -> if (host.endsWith(".50")) "Sala Principal" else "" },
                scanFn = { port, onProgress, onFound ->
                    onProgress(NetworkScanProgress(128, 253, "192.168.1"))
                    val first = ConsoleProbeResult("192.168.1.50", port, "1.47.50", 54, 60)
                    onFound(first)
                    val second = ConsoleProbeResult("192.168.1.60", port, "1.47.50", 55, 61, isLiteEdition = true)
                    onProgress(NetworkScanProgress(253, 253, "192.168.1"))
                    "192.168.1" to listOf(first, second)
                },
            )

            val outcome = manager.scanLocalNetwork(
                port = 80,
                onProgress = { progressList += it },
                onFound = { streamed += it },
            ) as NetworkScanOutcome.Completed

            assertEquals("192.168.1", outcome.subnetPrefix)
            assertEquals(2, progressList.size)
            assertEquals(2, streamed.size)
            assertEquals(2, outcome.consoles.size)
            assertEquals("Sala Principal", outcome.consoles[0].name)
            assertEquals("Console (60)", outcome.consoles[1].name)
            assertTrue(outcome.consoles[1].isLiteEdition)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun foregroundWithoutSavedProfileAutoDiscoversEvenWithoutCompanionApp() = runBlocking {
        val probeCalls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { host, port ->
                    probeCalls.incrementAndGet()
                    Result.success(ConsoleProbeResult(host, port, "1.47.50", 53, 59))
                },
                deviceNameFn = { _, _, _ -> "Console Wi-Fi" },
                discoverFn = { port -> ConsoleProbeResult("192.168.1.77", port, "1.47.50", 53, 59) },
                pollIntervalMs = 20L,
            )

            var discoveredProfile: ConsoleProfile? = null
            manager.onForeground(
                activeProfile = null,
                wmanInstalled = false,
                onAutoDiscoveredConsole = { discoveredProfile = it },
            )

            val connected = withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            } as ConsoleConnectionState.Connected
            assertEquals("192.168.1.77", connected.host)
            assertEquals("Console Wi-Fi", connected.name)
            assertTrue(connected.autoDetected)
            assertEquals("Console Wi-Fi", discoveredProfile?.name)

            manager.suspendForBackground()
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            val pausedCount = probeCalls.get()
            delay(80L)
            assertEquals(pausedCount, probeCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun unreachableSavedProfileTriggersAutoDiscoveryAndPreservesOfflineFallback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val saved = ConsoleProfile(
                id = "saved-1",
                name = "Console Antigo",
                host = "192.168.1.10",
                port = 80,
                isActive = true,
            )
            val observedStates = CopyOnWriteArrayList<ConsoleConnectionState>()
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { _, _ -> Result.failure(ConsoleWebmanException.Offline()) },
                deviceNameFn = { _, _, _ -> "Console Novo" },
                discoverFn = { port ->
                    delay(40L)
                    ConsoleProbeResult("192.168.1.88", port, "1.47.50", 51, 56)
                },
                pollIntervalMs = 5_000L,
            )
            val collectorJob = scope.launch {
                manager.state.collect { observedStates += it }
            }

            var autoSaved: ConsoleProfile? = null
            manager.onForeground(
                activeProfile = saved,
                wmanInstalled = false,
                onAutoDiscoveredConsole = { autoSaved = it },
            )

            val connected = withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            } as ConsoleConnectionState.Connected
            collectorJob.cancel()

            assertTrue(observedStates.any { it is ConsoleConnectionState.Scanning })
            assertEquals("192.168.1.88", connected.host)
            assertEquals("Console Novo", connected.name)
            assertTrue(connected.autoDetected)
            assertEquals("wifi-192.168.1.88:80", autoSaved?.id)

            manager.suspendForBackground()

            val offlineOnly = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { _, _ -> Result.failure(ConsoleWebmanException.Offline()) },
                discoverFn = { null },
                pollIntervalMs = 5_000L,
            )
            offlineOnly.onForeground(activeProfile = saved, wmanInstalled = false) {}
            val offline = withTimeout(2_000L) {
                offlineOnly.state.first { it is ConsoleConnectionState.Offline }
            } as ConsoleConnectionState.Offline
            assertEquals("192.168.1.10", offline.host)
        } finally {
            scope.cancel()
        }
    }
}
