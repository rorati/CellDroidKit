package dev.celldroid.kit.console

import dev.celldroid.core.net.ConsoleFanMode
import dev.celldroid.core.net.ConsoleProbeResult
import dev.celldroid.core.net.ConsoleWebmanException
import dev.celldroid.kit.model.ConsoleProfile
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
                onAutoDiscoveredConsole = { profile ->
                    discoveredProfile = profile
                    true
                },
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

            manager.onForeground(profile1, wmanInstalled = false) { true }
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
                onAutoDiscoveredConsole = {
                    discoveredProfile = it
                    true
                },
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
                onAutoDiscoveredConsole = {
                    autoSaved = it
                    true
                },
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
            offlineOnly.onForeground(activeProfile = saved, wmanInstalled = false) { true }
            val offline = withTimeout(2_000L) {
                offlineOnly.state.first { it is ConsoleConnectionState.Offline }
            } as ConsoleConnectionState.Offline
            assertEquals("192.168.1.10", offline.host)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun disconnectManuallyStopsPollingAndRefreshStatusOnceUpdatesExtendedFields() = runBlocking {
        val probeCalls = AtomicInteger(0)
        val shouldFail = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val profile = ConsoleProfile(id = "c1", name = "Sala", host = "192.168.1.55", port = 80, isActive = true)
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { host, port ->
                    probeCalls.incrementAndGet()
                    if (shouldFail.get()) {
                        Result.failure(ConsoleWebmanException.Timeout())
                    } else {
                        Result.success(
                            ConsoleProbeResult(
                                host = host,
                                port = port,
                                webmanVersion = "1.47.50",
                                cpuTempC = 64,
                                rsxTempC = 70,
                                fanPercent = 38,
                                fanMode = ConsoleFanMode.DYNAMIC,
                                fanTargetValue = 68,
                                freeHddText = "120 GB free",
                                freeRamKb = 98_304L,
                                uptime = "0d 00:45:10",
                                firmware = "4.91 CEX Cobra 8.5",
                            ),
                        )
                    }
                },
                discoverFn = { null },
                pollIntervalMs = 20_000L,
            )

            manager.selectProfile(profile)
            val initial = withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            } as ConsoleConnectionState.Connected
            assertEquals(38, initial.fanPercent)
            assertEquals("120 GB free", initial.freeHddText)
            assertEquals("4.91 CEX Cobra 8.5", initial.firmware)

            shouldFail.set(true)
            val failedRefresh = manager.refreshStatusOnce(profile)
            assertTrue(failedRefresh.isFailure)
            assertTrue(manager.state.value is ConsoleConnectionState.Connected)

            shouldFail.set(false)
            val okRefresh = manager.refreshStatusOnce(profile)
            assertTrue(okRefresh.isSuccess)
            assertEquals(98_304L, (manager.state.value as ConsoleConnectionState.Connected).freeRamKb)

            manager.disconnectManually()
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            val countAfterDisconnect = probeCalls.get()
            manager.onForeground(profile, wmanInstalled = false) { true }
            delay(60L)
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            assertEquals(countAfterDisconnect, probeCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun autoDiscoveryOnDifferentHostNeverLeaksSavedAdminPassword() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val leakedPassword = AtomicReference<String?>(null)
            val saved = ConsoleProfile(
                id = "saved-secret",
                name = "Principal",
                host = "192.168.1.10",
                port = 80,
                adminPassword = "super-secret-admin-pw",
                isActive = true,
            )
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { _, _ -> Result.failure(ConsoleWebmanException.Offline()) },
                deviceNameFn = { _, _, pwd ->
                    leakedPassword.set(pwd)
                    "Outro Console"
                },
                discoverFn = { port -> ConsoleProbeResult("192.168.1.88", port, "1.47.50", 50, 55) },
                pollIntervalMs = 5_000L,
            )

            var discovered: ConsoleProfile? = null
            manager.onForeground(
                activeProfile = saved,
                wmanInstalled = false,
                onAutoDiscoveredConsole = {
                    discovered = it
                    true
                },
            )
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            }
            assertEquals("", leakedPassword.get())
            assertEquals("", discovered?.adminPassword)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun statusSheetOpenSkipsOfflineTransitionAndRefreshStatusRecoversPolling() = runBlocking {
        val probeCalls = AtomicInteger(0)
        val shouldFail = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val profile = ConsoleProfile(id = "c-sheet", name = "Sala", host = "192.168.1.44", port = 80, isActive = true)
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { host, port ->
                    probeCalls.incrementAndGet()
                    if (shouldFail.get()) {
                        Result.failure(ConsoleWebmanException.Timeout())
                    } else {
                        Result.success(ConsoleProbeResult(host, port, "1.47.50", 57, 61))
                    }
                },
                discoverFn = { null },
                pollIntervalMs = 25L,
            )

            manager.selectProfile(profile)
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            }

            manager.setStatusSheetOpen(true)
            shouldFail.set(true)
            delay(90L)
            assertTrue(manager.state.value is ConsoleConnectionState.Connected)

            manager.setStatusSheetOpen(false)
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Offline }
            }

            shouldFail.set(false)
            val recovered = manager.refreshStatusOnce(profile)
            assertTrue(recovered.isSuccess)
            assertTrue(manager.state.value is ConsoleConnectionState.Connected)
            val callsAfterRecovery = probeCalls.get()
            delay(80L)
            assertTrue(probeCalls.get() > callsAfterRecovery)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun connectedEventsDeduplicateAcrossForegroundResumesAndSuspendPreventsLateRace() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val profile = ConsoleProfile(id = "c-dedup", name = "Sala", host = "192.168.1.33", port = 80, isActive = true)
            val events = CopyOnWriteArrayList<ConsoleConnectionState.Connected>()
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { host, port -> Result.success(ConsoleProbeResult(host, port, "1.47.50", 52, 57)) },
                discoverFn = { null },
                pollIntervalMs = 5_000L,
            )
            val collectJob = scope.launch {
                manager.connectedEvents.collect { events += it }
            }
            delay(20L)

            manager.onForeground(profile, wmanInstalled = false) { true }
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            }
            delay(30L)
            assertEquals(1, events.size)

            manager.suspendForBackground()
            manager.onForeground(profile, wmanInstalled = false) { true }
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            }
            delay(30L)
            assertEquals(1, events.size)

            manager.disconnectManually()
            manager.selectProfile(profile)
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            }
            delay(30L)
            assertEquals(2, events.size)
            collectJob.cancel()

            // Race check: suspendForBackground while probe is in flight must stay Disconnected
            val probeEntered = CompletableDeferred<Unit>()
            val releaseProbe = CompletableDeferred<Unit>()
            val racingManager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { host, port ->
                    probeEntered.complete(Unit)
                    releaseProbe.await()
                    Result.success(ConsoleProbeResult(host, port, "1.47.50", 52, 57))
                },
                discoverFn = { null },
                pollIntervalMs = 5_000L,
            )
            racingManager.selectProfile(profile)
            withTimeout(2_000L) { probeEntered.await() }
            racingManager.suspendForBackground()
            assertEquals(ConsoleConnectionState.Disconnected, racingManager.state.value)
            releaseProbe.complete(Unit)
            delay(60L)
            assertEquals(ConsoleConnectionState.Disconnected, racingManager.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshStatusOnceIgnoresStaleGenerationAndFailedPingPreservesActivePolling() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val profile1 = ConsoleProfile(id = "c-first", name = "Sala", host = "192.168.1.10", port = 80, isActive = true)
            val profile2 = ConsoleProfile(id = "c-second", name = "Quarto", host = "192.168.1.20", port = 80, isActive = false)
            val unreachable = ConsoleProfile(id = "c-dead", name = "Inativo", host = "192.168.1.99", port = 80, isActive = false)

            val gateProfile1Refresh = AtomicBoolean(false)
            val refreshEntered = CompletableDeferred<Unit>()
            val releaseRefresh = CompletableDeferred<Unit>()
            val nextProfile2Poll = AtomicReference<CompletableDeferred<Unit>?>(null)

            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                pingFn = { host, _ ->
                    if (host == unreachable.host) {
                        Result.failure(ConsoleWebmanException.Offline())
                    } else {
                        Result.success(Unit)
                    }
                },
                probeFn = { host, port ->
                    if (host == profile1.host && gateProfile1Refresh.get()) {
                        refreshEntered.complete(Unit)
                        releaseRefresh.await()
                        Result.success(ConsoleProbeResult(host, port, "1.47.50", 69, 71))
                    } else {
                        if (host == profile2.host) {
                            nextProfile2Poll.get()?.complete(Unit)
                        }
                        Result.success(ConsoleProbeResult(host, port, "1.47.50", 51, 56))
                    }
                },
                discoverFn = { null },
                pollIntervalMs = 25L,
            )

            manager.selectProfile(profile1)
            withTimeout(2_000L) {
                manager.state.first { (it as? ConsoleConnectionState.Connected)?.host == profile1.host }
            }

            // Start refreshStatusOnce for profile1, then switch to profile2 before probeFn returns.
            gateProfile1Refresh.set(true)
            val staleRefresh = async { manager.refreshStatusOnce(profile1) }
            withTimeout(2_000L) { refreshEntered.await() }

            manager.selectProfile(profile2)
            withTimeout(2_000L) {
                manager.state.first { (it as? ConsoleConnectionState.Connected)?.host == profile2.host }
            }

            releaseRefresh.complete(Unit)
            assertTrue(staleRefresh.await().isSuccess)
            val afterStale = manager.state.value as ConsoleConnectionState.Connected
            assertEquals(profile2.id, afterStale.profileId)
            assertEquals(profile2.host, afterStale.host)

            // Failed ping in testAndConnectProfile must NOT cancel profile2's connection or polling loop.
            val failedConnect = manager.testAndConnectProfile(
                initialProfile = unreachable,
                readDeviceNameWhenBlank = true,
                notifyMessage = "",
                onStageChange = {},
                onPersistConsole = {},
            )
            assertTrue(failedConnect.isFailure)
            val stillConnected = manager.state.value as ConsoleConnectionState.Connected
            assertEquals(profile2.id, stillConnected.profileId)
            assertEquals(profile2.host, stillConnected.host)

            val pollLatch = CompletableDeferred<Unit>()
            nextProfile2Poll.set(pollLatch)
            withTimeout(2_000L) {
                pollLatch.await()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun latePingFinishingAfterDisconnectOrProfileSwitchNeverOverridesState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val slowProfile = ConsoleProfile(id = "c-slow", name = "Lento", host = "192.168.1.77", port = 80, isActive = false)
            val newerProfile = ConsoleProfile(id = "c-newer", name = "Novo", host = "192.168.1.22", port = 80, isActive = true)

            val pingEnteredRef = AtomicReference(CompletableDeferred<Unit>())
            val releasePingRef = AtomicReference(CompletableDeferred<Unit>())
            val newerPollLatchRef = AtomicReference<CompletableDeferred<Unit>?>(null)
            val slowProbeCalls = AtomicInteger(0)
            val persistedIds = CopyOnWriteArrayList<String>()

            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                pingFn = { host, _ ->
                    if (host == slowProfile.host) {
                        pingEnteredRef.get().complete(Unit)
                        releasePingRef.get().await()
                    }
                    Result.success(Unit)
                },
                probeFn = { host, port ->
                    if (host == slowProfile.host) slowProbeCalls.incrementAndGet()
                    if (host == newerProfile.host) newerPollLatchRef.get()?.complete(Unit)
                    Result.success(ConsoleProbeResult(host, port, "1.47.50", 53, 58))
                },
                discoverFn = { null },
                pollIntervalMs = 25L,
            )

            // 1) Late ping finishing after disconnectManually() must NOT reconnect or clear manualDisconnected.
            val slowConnect1 = async {
                manager.testAndConnectProfile(
                    initialProfile = slowProfile,
                    readDeviceNameWhenBlank = false,
                    notifyMessage = "",
                    onStageChange = {},
                    onPersistConsole = { persistedIds += it.id },
                )
            }
            withTimeout(2_000L) { pingEnteredRef.get().await() }
            manager.disconnectManually()
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)

            releasePingRef.get().complete(Unit)
            assertTrue(slowConnect1.await().isFailure)
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            assertTrue(persistedIds.isEmpty())
            assertEquals(0, slowProbeCalls.get())

            // Proves manualDisconnected remained true (onForeground is a no-op while manually disconnected).
            manager.onForeground(slowProfile, wmanInstalled = false) { true }
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            assertEquals(0, slowProbeCalls.get())

            // 2) Late ping finishing after selectProfile(newerProfile) must NOT cancel newerProfile's polling.
            pingEnteredRef.set(CompletableDeferred())
            releasePingRef.set(CompletableDeferred())
            val slowConnect2 = async {
                manager.testAndConnectProfile(
                    initialProfile = slowProfile,
                    readDeviceNameWhenBlank = false,
                    notifyMessage = "",
                    onStageChange = {},
                    onPersistConsole = { persistedIds += it.id },
                )
            }
            withTimeout(2_000L) { pingEnteredRef.get().await() }

            manager.selectProfile(newerProfile)
            withTimeout(2_000L) {
                manager.state.first { (it as? ConsoleConnectionState.Connected)?.host == newerProfile.host }
            }

            releasePingRef.get().complete(Unit)
            assertTrue(slowConnect2.await().isFailure)
            val activeState = manager.state.value as ConsoleConnectionState.Connected
            assertEquals(newerProfile.id, activeState.profileId)
            assertEquals(newerProfile.host, activeState.host)
            assertTrue(persistedIds.isEmpty())
            assertEquals(0, slowProbeCalls.get())

            val newerPollLatch = CompletableDeferred<Unit>()
            newerPollLatchRef.set(newerPollLatch)
            withTimeout(2_000L) {
                newerPollLatch.await()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun allowAutoScanFalseSkipsSubnetDiscoveryWhileBackgroundCancelsActiveScan() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val discoverCalls = AtomicInteger(0)
            val saved = ConsoleProfile(id = "saved-no-scan", name = "Sala", host = "192.168.1.40", port = 80, isActive = true)
            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { _, _ -> Result.failure(ConsoleWebmanException.Offline()) },
                deviceNameFn = { _, _, _ -> "Console Mock" },
                discoverFn = { port ->
                    discoverCalls.incrementAndGet()
                    ConsoleProbeResult("192.168.1.88", port, "1.47.50", 52, 57)
                },
                pollIntervalMs = 5_000L,
            )

            // allowAutoScan = false with no saved profile stays Disconnected and never calls discoverFn.
            manager.onForeground(activeProfile = null, wmanInstalled = false, allowAutoScan = false) { true }
            delay(60L)
            assertEquals(0, discoverCalls.get())
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)

            // allowAutoScan = false with unreachable saved profile goes straight to Offline without discoverFn.
            manager.onForeground(activeProfile = saved, wmanInstalled = false, allowAutoScan = false) { true }
            val offline = withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Offline }
            } as ConsoleConnectionState.Offline
            assertEquals("192.168.1.40", offline.host)
            assertEquals(0, discoverCalls.get())

            // allowAutoScan = true (initial app launch) runs discoverFn.
            manager.onForeground(activeProfile = null, wmanInstalled = false, allowAutoScan = true) { true }
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            }
            assertEquals(1, discoverCalls.get())

            // Active scanLocalNetwork is cancelled immediately by suspendForBackground().
            val scanEntered = CompletableDeferred<Unit>()
            val scanCancelled = CompletableDeferred<Unit>()
            val scanningManager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                scanFn = { _, _, _ ->
                    scanEntered.complete(Unit)
                    try {
                        delay(30_000L)
                        "192.168.1" to emptyList()
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        scanCancelled.complete(Unit)
                        throw ce
                    }
                },
            )
            val scanJob = scope.launch { scanningManager.scanLocalNetwork() }
            withTimeout(2_000L) { scanEntered.await() }
            scanningManager.suspendForBackground()
            withTimeout(2_000L) { scanCancelled.await() }
            scanJob.join()
            assertTrue(scanJob.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun friendlyConnectionErrorSupportsPtEnAndEs() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("pt", "BR"))
            val ptMsg = ConsoleConnectionManager.friendlyConnectionError(java.net.SocketTimeoutException())
            assertTrue(ptMsg.contains("Tempo esgotado"))

            java.util.Locale.setDefault(java.util.Locale("en", "US"))
            val enMsg = ConsoleConnectionManager.friendlyConnectionError(java.net.SocketTimeoutException())
            assertTrue(enMsg.contains("Timeout"))

            java.util.Locale.setDefault(java.util.Locale("es"))
            val esMsg = ConsoleConnectionManager.friendlyConnectionError(java.net.SocketTimeoutException())
            assertTrue(esMsg.contains("Tiempo de espera agotado"))
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test
    fun autoDiscoveryAbortsConnectedStateAndEventsWhenPersistReturnsFalseOrThrows() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pollCalls = AtomicInteger(0)
            val saved = ConsoleProfile(
                id = "saved-offline",
                name = "Sala",
                host = "192.168.1.10",
                port = 80,
                isActive = true,
            )
            val observedStates = CopyOnWriteArrayList<ConsoleConnectionState>()
            val connectedEvents = CopyOnWriteArrayList<ConsoleConnectionState.Connected>()

            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                probeFn = { host, port ->
                    if (host == saved.host) {
                        Result.failure(ConsoleWebmanException.Offline())
                    } else {
                        pollCalls.incrementAndGet()
                        Result.success(ConsoleProbeResult(host, port, "1.47.50", 52, 57))
                    }
                },
                deviceNameFn = { _, _, _ -> "Console Descoberto" },
                discoverFn = { port ->
                    delay(20L)
                    ConsoleProbeResult("192.168.1.88", port, "1.47.50", 52, 57)
                },
                pollIntervalMs = 20L,
            )
            val stateJob = scope.launch { manager.state.collect { observedStates += it } }
            val eventJob = scope.launch { manager.connectedEvents.collect { connectedEvents += it } }
            delay(20L)

            // 1. Sem perfil salvo + onAutoDiscoveredConsole retorna false -> volta para Disconnected, zero Connected/eventos.
            val persistCalledFalse = CompletableDeferred<ConsoleProfile>()
            manager.onForeground(
                activeProfile = null,
                wmanInstalled = false,
                allowAutoScan = true,
                onAutoDiscoveredConsole = { discovered ->
                    persistCalledFalse.complete(discovered)
                    false
                },
            )
            assertEquals("192.168.1.88", withTimeout(2_000L) { persistCalledFalse.await() }.host)
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Disconnected }
            }
            delay(60L)
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            assertTrue(observedStates.none { it is ConsoleConnectionState.Connected })
            assertTrue(connectedEvents.isEmpty())
            assertEquals(0, pollCalls.get())

            // 2. Sem perfil salvo + onAutoDiscoveredConsole lança IOException -> volta para Disconnected, zero Connected/eventos.
            val persistThrew = CompletableDeferred<Unit>()
            manager.onForeground(
                activeProfile = null,
                wmanInstalled = false,
                allowAutoScan = true,
                onAutoDiscoveredConsole = {
                    persistThrew.complete(Unit)
                    throw IOException("DataStore write failed")
                },
            )
            withTimeout(2_000L) { persistThrew.await() }
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Disconnected }
            }
            delay(60L)
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            assertTrue(observedStates.none { it is ConsoleConnectionState.Connected })
            assertTrue(connectedEvents.isEmpty())
            assertEquals(0, pollCalls.get())

            // 3. Com perfil salvo inacessível + onAutoDiscoveredConsole lança IOException -> cai para Offline(saved.host).
            manager.onForeground(
                activeProfile = saved,
                wmanInstalled = false,
                allowAutoScan = true,
                onAutoDiscoveredConsole = { throw IOException("Disk full") },
            )
            val offline = withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Offline }
            } as ConsoleConnectionState.Offline
            delay(60L)
            assertEquals(saved.host, offline.host)
            assertTrue(observedStates.none { it is ConsoleConnectionState.Connected })
            assertTrue(connectedEvents.isEmpty())
            assertEquals(0, pollCalls.get())

            stateJob.cancel()
            eventJob.cancel()
        } finally {
            scope.cancel()
        }
    }
}
