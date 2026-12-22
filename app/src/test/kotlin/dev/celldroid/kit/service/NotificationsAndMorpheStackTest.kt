package dev.celldroid.kit.service

import android.app.NotificationManager
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.ui.unit.dp
import dev.celldroid.core.net.ConsoleProbeResult
import dev.celldroid.core.net.ConsoleWebmanException
import dev.celldroid.core.service.JvmHardwareStateProvider
import dev.celldroid.core.service.TaskStage
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.data.IsoOperationsDelegate
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.PreferencesCorruptionException
import dev.celldroid.kit.data.WorkspaceRuntime
import dev.celldroid.kit.data.runGovernedTask
import dev.celldroid.kit.R
import dev.celldroid.kit.di.AppContainer
import dev.celldroid.kit.di.CatalogUiMessage
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.net.FtpTargetConfig
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.ActiveInputSource
import dev.celldroid.kit.ui.components.CompactPushBannerQueue
import dev.celldroid.kit.ui.components.CompactPushState
import dev.celldroid.kit.ui.components.DEFAULT_COMPACT_PUSH_DURATION_MS
import dev.celldroid.kit.ui.components.FileOrUrlInput
import dev.celldroid.kit.ui.components.computeStackedBannerOffsetDp
import dev.celldroid.kit.ui.components.enforceFailClosedLocalUriSanitization
import dev.celldroid.kit.ui.components.sanitizeInlineLocalUris
import dev.celldroid.kit.ui.components.sanitizeSelectedFileLabel
import dev.celldroid.kit.ui.modules.FileOrUrlInputSessionStore
import dev.celldroid.kit.ui.modules.ModuleCardStatus
import dev.celldroid.kit.ui.modules.ModuleHubItemUi
import dev.celldroid.kit.ui.modules.moduleItemStableKey
import dev.celldroid.kit.ui.modules.moduleRowStableKey
import dev.celldroid.kit.ui.navigation.shouldConsumeExternalUriOnLoadError
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationsAndMorpheStackTest {

    @Test
    fun rapidEnqueuePlacesLatestOnFrontAndFreezesCoveredRemainingTime() {
        val snapshots = mutableListOf<List<CompactPushState>>()
        val queue = CompactPushBannerQueue { updated -> snapshots += updated }

        val b1 = CompactPushState(title = "Primeiro", body = "Item 1")
        queue.enqueue(b1)
        assertEquals(b1.id, queue.front?.id)
        assertEquals(DEFAULT_COMPACT_PUSH_DURATION_MS, queue.front?.remainingMs)

        // Avança 600ms apenas no banner da frente (b1 -> 2000ms).
        queue.tick(elapsedMs = 600L, frontPaused = false)
        assertEquals(2_000L, queue.front?.remainingMs)

        // Enfileira b2 e b3 rapidamente: b3 vai para a frente (índice 0), b2 fica em 1 e b1 em 2 com 2000ms congelados.
        val b2 = CompactPushState(title = "Segundo", body = "Item 2")
        val b3 = CompactPushState(title = "Terceiro", body = "Item 3")
        queue.enqueue(b2)
        queue.enqueue(b3)

        assertEquals(listOf(b3.id, b2.id, b1.id), queue.items.map { it.id })
        assertEquals(listOf(2_600L, 2_600L, 2_000L), queue.items.map { it.remainingMs })

        // Tick de 1000ms desconta somente b3 (frente); b2 e b1 permanecem congelados.
        queue.tick(elapsedMs = 1_000L, frontPaused = false)
        assertEquals(listOf(1_600L, 2_600L, 2_000L), queue.items.map { it.remainingMs })
        assertTrue(snapshots.isNotEmpty())
    }

    @Test
    fun frontExpiryAndManualDismissPromoteCoveredBannerWithExactRemainingTime() {
        val queue = CompactPushBannerQueue()
        val b1 = CompactPushState(title = "Base", body = "Um", remainingMs = 1_800L)
        val b2 = CompactPushState(title = "Meio", body = "Dois", remainingMs = 2_200L)
        val b3 = CompactPushState(title = "Topo", body = "Três", remainingMs = 900L)

        queue.enqueue(b1)
        queue.tick(elapsedMs = 300L) // b1 agora tem 1500ms restantes
        queue.enqueue(b2)
        queue.tick(elapsedMs = 200L) // b2 agora tem 2000ms restantes; b1 segue em 1500ms
        queue.enqueue(b3)

        assertEquals(listOf(900L, 2_000L, 1_500L), queue.items.map { it.remainingMs })

        // Expiração natural de b3 promove b2 com exatamente 2000ms.
        queue.tick(elapsedMs = 900L)
        assertEquals(listOf(b2.id, b1.id), queue.items.map { it.id })
        assertEquals(listOf(2_000L, 1_500L), queue.items.map { it.remainingMs })

        // Dispensa manual de b2 promove b1 com exatamente 1500ms.
        queue.dismiss(b2.id)
        assertEquals(listOf(b1.id), queue.items.map { it.id })
        assertEquals(1_500L, queue.front?.remainingMs)

        // Expiração final esvazia a fila.
        queue.tick(elapsedMs = 1_500L)
        assertTrue(queue.isEmpty)
        assertNull(queue.front)
    }

    @Test
    fun frontPausedStopsCountdownAndDedupKeyReplacesWithoutDuplicatesAndRespectsCap() {
        val queue = CompactPushBannerQueue(maxSize = 5)
        val first = CompactPushState(title = "Módulo", body = "Versão 1", dedupKey = "mod_state")
        val other = CompactPushState(title = "Outro aviso", body = "Detalhe")
        queue.enqueue(first)
        queue.enqueue(other)

        // Pausado durante toque/arrasto na frente: nada desconta.
        queue.tick(elapsedMs = 1_200L, frontPaused = true)
        assertEquals(2_600L, queue.front?.remainingMs)

        queue.tick(elapsedMs = 500L, frontPaused = false)
        assertEquals(2_100L, queue.front?.remainingMs)

        // Novo evento com mesmo dedupKey atualiza texto, renova tempo e sobe para a frente sem duplicar.
        val updated = CompactPushState(title = "Módulo", body = "Versão 2", dedupKey = "mod_state")
        queue.enqueue(updated)
        assertEquals(2, queue.size)
        assertEquals(updated.id, queue.front?.id)
        assertEquals("Versão 2", queue.front?.body)
        assertEquals(2_600L, queue.front?.remainingMs)
        assertEquals(2_100L, queue.items[1].remainingMs)

        // Mesmo título + corpo sem dedupKey também agrupa sem empilhar cópias idênticas.
        val duplicatePlain = CompactPushState(title = "Outro aviso", body = "Detalhe")
        queue.enqueue(duplicatePlain)
        assertEquals(2, queue.size)
        assertEquals(duplicatePlain.id, queue.front?.id)

        // Limite máximo da pilha (maxSize = 5) descarta os mais antigos cobertos.
        for (idx in 1..6) {
            queue.enqueue(CompactPushState(title = "Evento $idx", body = "Corpo $idx", dedupKey = "ev_$idx"))
        }
        assertEquals(5, queue.size)
        assertEquals("Evento 6", queue.front?.title)
        assertEquals(listOf("ev_6", "ev_5", "ev_4", "ev_3", "ev_2"), queue.items.map { it.dedupKey })

        queue.clearAll()
        assertTrue(queue.isEmpty)
    }

    @Test
    fun unexpectedDisconnectEmitsOnlyOnPollingDropAndNeverOnManualOrBackgroundOrInitialFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val shouldFail = AtomicBoolean(true)
            val blockPoll = AtomicBoolean(false)
            val pollEntered = CompletableDeferred<Unit>()
            val releasePoll = CompletableDeferred<Unit>()
            val profile = ConsoleProfile(
                id = "ps3-main",
                name = "Sala",
                host = "192.168.1.55",
                port = 80,
                isActive = true,
            )
            val unexpectedDrops = CopyOnWriteArrayList<String>()

            val manager = ConsoleConnectionManager(
                context = null,
                scope = scope,
                pingFn = { _, _ ->
                    if (shouldFail.get()) {
                        Result.failure(ConsoleWebmanException.Offline())
                    } else {
                        Result.success(Unit)
                    }
                },
                probeFn = { host, port ->
                    if (blockPoll.get()) {
                        pollEntered.complete(Unit)
                        releasePoll.await()
                    }
                    if (shouldFail.get()) {
                        Result.failure(ConsoleWebmanException.Timeout())
                    } else {
                        Result.success(ConsoleProbeResult(host, port, "1.47.50", 54, 59))
                    }
                },
                discoverFn = { null },
                pollIntervalMs = 25L,
            )

            val collectJob = scope.launch {
                manager.unexpectedDisconnectEvents.collect { host -> unexpectedDrops += host }
            }
            delay(20L)

            // 1. Falha inicial de conexão manual nunca emite desconexão inesperada.
            val failedConnect = manager.testAndConnectProfile(
                initialProfile = profile,
                readDeviceNameWhenBlank = false,
                notifyMessage = "",
                onStageChange = {},
                onPersistConsole = {},
            )
            assertTrue(failedConnect.isFailure)
            manager.selectProfile(profile)
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Offline }
            }
            delay(40L)
            assertTrue(unexpectedDrops.isEmpty())

            // 2. Conectado -> suspendForBackground() nunca emite desconexão inesperada.
            shouldFail.set(false)
            manager.selectProfile(profile)
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            }
            manager.suspendForBackground()
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            delay(40L)
            assertTrue(unexpectedDrops.isEmpty())

            // 3. Conectado -> disconnectManually() nunca emite desconexão inesperada (mesmo com probe em voo).
            manager.onForeground(profile, wmanInstalled = false, allowAutoScan = false) { true }
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            }
            blockPoll.set(true)
            withTimeout(2_000L) { pollEntered.await() }
            shouldFail.set(true)
            manager.disconnectManually()
            releasePoll.complete(Unit)
            delay(40L)
            assertEquals(ConsoleConnectionState.Disconnected, manager.state.value)
            assertTrue(unexpectedDrops.isEmpty())

            // 4. Queda inesperada durante polling ativo emite exatamente uma vez ao ir para Offline.
            blockPoll.set(false)
            shouldFail.set(false)
            manager.selectProfile(profile)
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Connected }
            }
            shouldFail.set(true)
            withTimeout(2_000L) {
                manager.state.first { it is ConsoleConnectionState.Offline }
            }
            withTimeout(2_000L) {
                while (unexpectedDrops.isEmpty()) delay(10L)
            }
            assertEquals(listOf("192.168.1.55"), unexpectedDrops.toList())

            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun friendlyConnectionErrorUsesPs3AcrossSupportedLocales() {
        val original = Locale.getDefault()
        try {
            for (locale in listOf(Locale("pt", "BR"), Locale("es", "ES"), Locale.US)) {
                Locale.setDefault(locale)
                val samples = listOf(
                    ConsoleConnectionManager.friendlyConnectionError(SocketTimeoutException(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(UnknownHostException(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(IOException(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(ConsoleWebmanException.Offline(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(ConsoleWebmanException.Timeout(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(ConsoleWebmanException.Network(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(ConsoleWebmanException.AdminRequired(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(ConsoleWebmanException.InvalidAdminPassword(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(ConsoleWebmanException.Forbidden(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(ConsoleWebmanException.Busy(), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(ConsoleWebmanException.NotFound("/cpursx.ps3"), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(ConsoleWebmanException.Http(500), showTechnicalDetails = false),
                    ConsoleConnectionManager.friendlyConnectionError(
                        ConsoleWebmanException.BadResponse("raw https://internal.example/error", "raw detail"),
                        showTechnicalDetails = false,
                    ),
                    ConsoleConnectionManager.friendlyConnectionError(
                        ConsoleWebmanException.InvalidAddress("http://192.168.1.99:80/secret"),
                        showTechnicalDetails = false,
                    ),
                    ConsoleConnectionManager.friendlyConnectionError(
                        IllegalStateException("raw internal https://api.github.com/repos/test"),
                        showTechnicalDetails = false,
                    ),
                    ConsoleConnectionManager.friendlyConnectionError(null, showTechnicalDetails = false),
                )
                for (msg in samples) {
                    assertTrue("Esperado 'PS3' em [$locale]: $msg", msg.contains("PS3"))
                    assertFalse("Não deve conter 'console/consola' em [$locale]: $msg", msg.lowercase(Locale.ROOT).contains("consol"))
                    assertFalse("Não deve vazar URL ou detalhe bruto em [$locale]: $msg", msg.contains("http"))
                }
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun notificationSanitizerStripsPathsUrisIpsAndTokensAndContainerRulesMatchSpec() {
        assertEquals(
            "UP0001-TEST00000.pkg",
            PkgTaskService.sanitizeLeafItemName("/storage/emulated/0/CellDroidKit/UP0001-TEST00000.pkg"),
        )
        assertEquals(
            "UP0001-TEST00000.pkg",
            PkgTaskService.sanitizeLeafItemName("/storage/emulated/0/Meus Jogos/UP0001-TEST00000.pkg"),
        )
        assertEquals(
            "update.pkg",
            PkgTaskService.sanitizeLeafItemName(
                "content://com.android.externalstorage.documents/document/primary%3ADownload%2Fupdate.pkg",
            ),
        )
        val sanitizedError = PkgTaskService.sanitizeTaskNotificationText(
            "Falha ao enviar /storage/emulated/0/Jogos/disc.iso para 192.168.1.77:21 Bearer ghp_secretToken123",
        )
        assertEquals("Falha ao enviar disc.iso para PS3", sanitizedError)
        assertFalse(sanitizedError.contains("192.168."))
        assertFalse(sanitizedError.contains("/storage/"))
        assertFalse(sanitizedError.contains("ghp_"))

        // Cooldown monotônico de 30s da aba Módulos.
        assertTrue(AppContainer.shouldAutoRefreshModulesCatalog(hasAttemptedOnce = false, lastAttemptElapsedMs = 0L, nowElapsedMs = 0L))
        assertFalse(AppContainer.shouldAutoRefreshModulesCatalog(hasAttemptedOnce = true, lastAttemptElapsedMs = 10_000L, nowElapsedMs = 39_999L))
        assertTrue(AppContainer.shouldAutoRefreshModulesCatalog(hasAttemptedOnce = true, lastAttemptElapsedMs = 10_000L, nowElapsedMs = 40_000L))

        val ftpTask = PkgTaskUi(
            id = "t1",
            title = "FTP",
            detail = "game.iso",
            stage = TaskStage.PREPARING,
            state = PkgTaskState.RUNNING,
            bytesProcessed = 10L,
            totalBytes = 100L,
            source = "ISO Tools",
            requiresConsoleSession = true,
        )
        val localPackTask = ftpTask.copy(
            id = "t2",
            title = "Empacotar PS3 download import lan",
            detail = "pacote.pkg",
            stage = TaskStage.PACKING,
            source = "PKG Studio",
            requiresConsoleSession = false,
        )
        assertTrue(AppContainer.isActiveTransferTask(ftpTask))
        assertFalse(AppContainer.isActiveTransferTask(localPackTask))

        assertFalse(
            AppContainer.isViewingTaskOnScreen(
                isAppInForeground = false,
                isTasksPanelOpen = true,
                activeRoute = "pkg_studio",
                activeModuleId = null,
                task = localPackTask,
                handledByPkgStudio = true,
            ),
        )
        assertTrue(
            AppContainer.isViewingTaskOnScreen(
                isAppInForeground = true,
                isTasksPanelOpen = false,
                activeRoute = "pkg_studio",
                activeModuleId = null,
                task = localPackTask,
                handledByPkgStudio = true,
            ),
        )
        assertFalse(
            AppContainer.isViewingTaskOnScreen(
                isAppInForeground = true,
                isTasksPanelOpen = false,
                activeRoute = "main_tabs",
                activeModuleId = null,
                task = localPackTask,
                handledByPkgStudio = true,
            ),
        )
    }

    @Test
    fun booleanNotificationGatingAndForegroundSuppressionOnlyPersistWhenActuallyPosted() {
        var postCalls = 0
        // 1. Em primeiro plano na tela de atualização do app -> suprime e não persiste.
        val suppressedAppVer = CompactNotificationManager.reconcileAppUpdateNotification(
            latestVersion = "1.4.1",
            lastNotifiedVersion = null,
            isViewingAppUpdateInForeground = AppContainer.isViewingAppUpdateInForeground(
                isAppInForeground = true,
                activeRoute = "app_update",
            ),
            silent = false,
            enabled = true,
            postFn = { _, _, _ ->
                postCalls++
                true
            },
        )
        assertNull(suppressedAppVer)
        assertEquals(0, postCalls)

        // 2. Permissão negada ou notificações desativadas (postFn retorna false) -> não persiste lastNotifiedAppVersion.
        val blockedAppVer = CompactNotificationManager.reconcileAppUpdateNotification(
            latestVersion = "1.4.1",
            lastNotifiedVersion = null,
            isViewingAppUpdateInForeground = false,
            silent = false,
            enabled = false,
            postFn = { _, _, _ ->
                postCalls++
                false
            },
        )
        assertNull(blockedAppVer)
        assertEquals(1, postCalls)

        // 3. Permissão concedida (postFn retorna true) -> persiste "1.4.1" e deduplica chamadas seguintes.
        val persistedAppVer = CompactNotificationManager.reconcileAppUpdateNotification(
            latestVersion = "1.4.1",
            lastNotifiedVersion = blockedAppVer,
            isViewingAppUpdateInForeground = false,
            silent = false,
            enabled = true,
            postFn = { _, _, _ ->
                postCalls++
                true
            },
        )
        assertEquals("1.4.1", persistedAppVer)
        assertEquals(2, postCalls)

        val dedupedAppVer = CompactNotificationManager.reconcileAppUpdateNotification(
            latestVersion = "1.4.1",
            lastNotifiedVersion = persistedAppVer,
            isViewingAppUpdateInForeground = false,
            silent = false,
            enabled = true,
            postFn = { _, _, _ ->
                postCalls++
                true
            },
        )
        assertEquals("1.4.1", dedupedAppVer)
        assertEquals(2, postCalls)
    }

    @Test
    fun groupedModuleNotificationsGatePersistenceShrinkSilentlyAndCancelWhenEmpty() {
        val postedSnapshots = mutableListOf<Triple<List<String>, Set<String>, Boolean>>()
        var cancelCalls = 0
        var allowPost = false

        val modA = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 2, "Módulo A")
        val modB = CompactNotificationManager.PendingModuleUpdateItem("mod-b", 3, "Módulo B")

        // 1. Aba Módulos visível em primeiro plano -> suprime notificação e não persiste marcadores.
        val onModulesTab = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA, modB),
            installedVersions = mapOf("mod-a" to 1, "mod-b" to 2),
            persistedNotified = emptySet(),
            previousActiveMarkers = emptySet(),
            isViewingModulesTabInForeground = AppContainer.isViewingModulesTabInForeground(
                isAppInForeground = true,
                activeRoute = "main_tabs",
                hasSubScreen = false,
                currentTabOrdinal = 1,
                modulesTabOrdinal = 1,
            ),
            hasActiveShadeNotification = false,
            silent = false,
            enabled = true,
            postFn = { titles, ids, silent, _ ->
                postedSnapshots += Triple(titles, ids, silent)
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertTrue(postedSnapshots.isEmpty())
        assertTrue(onModulesTab.persistedNotified.isEmpty())

        // 2. Fora da aba Módulos, mas postFn retorna false (sem permissão) -> não persiste marcadores.
        val blocked = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA, modB),
            installedVersions = mapOf("mod-a" to 1, "mod-b" to 2),
            persistedNotified = emptySet(),
            previousActiveMarkers = emptySet(),
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = false,
            silent = false,
            enabled = true,
            postFn = { titles, ids, silent, _ ->
                if (allowPost) postedSnapshots += Triple(titles, ids, silent)
                allowPost
            },
            cancelFn = { cancelCalls++ },
        )
        assertTrue(blocked.persistedNotified.isEmpty())
        assertTrue(postedSnapshots.isEmpty())

        // 3. Permissão liberada -> publica agrupada (silent = false) e persiste {"mod-a:2", "mod-b:3"}.
        allowPost = true
        val initialPosted = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA, modB),
            installedVersions = mapOf("mod-a" to 1, "mod-b" to 2),
            persistedNotified = blocked.persistedNotified,
            previousActiveMarkers = blocked.activeNotificationMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = false,
            silent = false,
            enabled = true,
            postFn = { titles, ids, silent, _ ->
                postedSnapshots += Triple(titles, ids, silent)
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertEquals(setOf("mod-a:2", "mod-b:3"), initialPosted.persistedNotified)
        assertEquals(1, postedSnapshots.size)
        assertEquals(listOf("Módulo A", "Módulo B"), postedSnapshots.last().first)
        assertEquals(setOf("mod-a", "mod-b"), postedSnapshots.last().second)
        assertFalse(postedSnapshots.last().third)

        // 4. Módulo A é atualizado (pendentes encolhem para apenas Módulo B) -> reconstrói silenciosamente (silent = true).
        val afterShrink = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modB),
            installedVersions = mapOf("mod-a" to 2, "mod-b" to 2),
            persistedNotified = initialPosted.persistedNotified,
            previousActiveMarkers = initialPosted.activeNotificationMarkers,
            isViewingModulesTabInForeground = true,
            hasActiveShadeNotification = true,
            silent = false,
            enabled = true,
            postFn = { titles, ids, silent, _ ->
                postedSnapshots += Triple(titles, ids, silent)
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertEquals(setOf("mod-b:3"), afterShrink.persistedNotified)
        assertEquals(2, postedSnapshots.size)
        assertEquals(listOf("Módulo B"), postedSnapshots.last().first)
        assertEquals(setOf("mod-b"), postedSnapshots.last().second)
        assertTrue("Reconstrução ao encolher deve ser silenciosa", postedSnapshots.last().third)
        assertEquals(0, cancelCalls)

        // 5. Módulo B também é atualizado (pendentes vazios) -> cancela completamente a notificação.
        val afterEmpty = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = emptyList(),
            installedVersions = mapOf("mod-a" to 2, "mod-b" to 3),
            persistedNotified = afterShrink.persistedNotified,
            previousActiveMarkers = afterShrink.activeNotificationMarkers,
            isViewingModulesTabInForeground = true,
            hasActiveShadeNotification = true,
            silent = false,
            enabled = true,
            postFn = { titles, ids, silent, _ ->
                postedSnapshots += Triple(titles, ids, silent)
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertTrue(afterEmpty.persistedNotified.isEmpty())
        assertTrue(afterEmpty.activeNotificationMarkers.isEmpty())
        assertEquals(1, cancelCalls)
        assertEquals(2, postedSnapshots.size)
    }

    @Test
    fun requiresConsoleSessionPropagatesThroughCoordinatorAndCorrelatesDisconnectSuppression() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var fakeNow = 100_000L
            val coordinator = PkgTaskCoordinator(
                scope = scope,
                preferencesStore = InMemoryPkgPreferencesStore(),
                clock = { fakeNow },
            )

            // Tarefa local com palavras-chave antigas mas sem sessão de PS3 nunca suprime desconexão.
            val localKeywordStarted = CompletableDeferred<PkgTaskUi>()
            val releaseLocal = CompletableDeferred<Unit>()
            val localDeferred = coordinator.enqueue(
                title = "Import download PS3 LAN",
                detail = "archive.pkg",
                source = "downloads-updates",
                requiresConsoleSession = false,
            ) { _, _ ->
                coordinator.activeTask.value?.let(localKeywordStarted::complete)
                releaseLocal.await()
            }
            val runningLocal = withTimeout(2_000L) { localKeywordStarted.await() }
            assertFalse(runningLocal.requiresConsoleSession)
            assertFalse(AppContainer.shouldSuppressPs3DisconnectNotification(activeTask = runningLocal, nowEpochMs = fakeNow))
            releaseLocal.complete(Unit)
            withTimeout(2_000L) { localDeferred.await() }

            // Tarefa explícita de sessão PS3 em execução E recém-falhada por queda suprime notificação duplicada.
            val connectedAt = 105_000L
            fakeNow = 110_000L
            val sessionStarted = CompletableDeferred<PkgTaskUi>()
            val failSession = CompletableDeferred<Unit>()
            val sessionDeferred = coordinator.enqueue(
                title = "Enviar save",
                detail = "BLES00001",
                source = "Save Tools",
                requiresConsoleSession = true,
            ) { _, _ ->
                coordinator.activeTask.value?.let(sessionStarted::complete)
                failSession.await()
                fakeNow = 112_000L
                throw IOException("Conexão FTP encerrada")
            }
            val runningSession = withTimeout(2_000L) { sessionStarted.await() }
            assertTrue(runningSession.requiresConsoleSession)
            assertTrue(
                AppContainer.shouldSuppressPs3DisconnectNotification(
                    activeTask = runningSession,
                    nowEpochMs = fakeNow,
                    lastConnectedEpochMs = connectedAt,
                ),
            )

            failSession.complete(Unit)
            runCatching { withTimeout(2_000L) { sessionDeferred.await() } }
            val finishedFailed = coordinator.lastFinishedTask.value
            assertEquals(PkgTaskState.FAILED, finishedFailed?.state)
            assertEquals(true, finishedFailed?.requiresConsoleSession)

            // Poll detecta queda poucos segundos após a falha da tarefa vinculada -> continua suprimindo!
            assertTrue(
                AppContainer.shouldSuppressPs3DisconnectNotification(
                    activeTask = null,
                    lastFinishedTask = finishedFailed,
                    nowEpochMs = 125_000L,
                    lastConnectedEpochMs = connectedAt,
                ),
            )

            // Fora da janela de correlação ou após reconectar em nova sessão -> volta a notificar desconexão.
            assertFalse(
                AppContainer.shouldSuppressPs3DisconnectNotification(
                    activeTask = null,
                    lastFinishedTask = finishedFailed,
                    nowEpochMs = 150_000L,
                    lastConnectedEpochMs = connectedAt,
                ),
            )
            assertFalse(
                AppContainer.shouldSuppressPs3DisconnectNotification(
                    activeTask = null,
                    lastFinishedTask = finishedFailed,
                    nowEpochMs = 120_000L,
                    lastConnectedEpochMs = 115_000L,
                ),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sanitizeInlineLocalUrisStripsAbsolutePathsAndFileOrUrlInputPreservesIndependentSources() {
        val fallback = "Arquivo selecionado"
        assertEquals(
            "UP0001-TEST00000.pkg",
            sanitizeInlineLocalUris("/storage/emulated/0/CellDroidKit/UP0001-TEST00000.pkg", fallback),
        )
        assertEquals(
            "lista_publica.pkglist",
            sanitizeInlineLocalUris("/storage/emulated/0/Meus Downloads/lista_publica.pkglist", fallback),
        )
        assertEquals(
            "PARAM.SFO",
            sanitizeInlineLocalUris("/data/user/0/dev.celldroid.kit/cache/saf_imports/PARAM.SFO", fallback),
        )
        assertEquals(
            fallback,
            sanitizeInlineLocalUris("/storage/emulated/0/", fallback),
        )
        assertEquals(
            "Falha ao ler corrupt.pkg e (temp.bin).",
            sanitizeInlineLocalUris(
                "Falha ao ler /storage/emulated/0/Download/corrupt.pkg e (/data/data/dev.celldroid.kit/files/temp.bin).",
                fallback,
            ),
        )
        assertEquals(
            "https://example.com/storage/emulated/0/catalog.json",
            sanitizeInlineLocalUris("https://example.com/storage/emulated/0/catalog.json", fallback),
        )
        assertEquals(
            "/dev_hdd0/game/BLES00001/PARAM.SFO",
            sanitizeInlineLocalUris("/dev_hdd0/game/BLES00001/PARAM.SFO", fallback),
        )

        // FileOrUrlInput mantém URL e arquivo local independentes ao alternar origem ativa.
        var state = FileOrUrlInput().onUrlEdited("https://example.com/list.json")
        assertEquals(ActiveInputSource.URL, state.activeSource)
        assertEquals("https://example.com/list.json", state.effectiveValue)

        state = state.withExternalValue("content://com.android.providers.downloads.documents/document/9876")
        assertEquals(ActiveInputSource.FILE, state.activeSource)
        assertEquals("https://example.com/list.json", state.url)
        assertEquals("content://com.android.providers.downloads.documents/document/9876", state.effectiveValue)

        state = state.onActiveSourceSelected(ActiveInputSource.URL)
        assertEquals(ActiveInputSource.URL, state.activeSource)
        assertEquals("https://example.com/list.json", state.effectiveValue)
        assertEquals("content://com.android.providers.downloads.documents/document/9876", state.localRef)

        state = state.onLocalFileRemoved()
        assertNull(state.localRef)
        assertEquals(ActiveInputSource.URL, state.activeSource)

        // Offset dinâmico de empilhamento mantém peek visível mesmo quando o banner da frente cresce.
        assertEquals(0.dp, computeStackedBannerOffsetDp(frontHeightDp = 148.dp, rearHeightDp = 78.dp, depth = 0))
        assertEquals(78.dp, computeStackedBannerOffsetDp(frontHeightDp = 148.dp, rearHeightDp = 78.dp, depth = 1))
        assertEquals(85.dp, computeStackedBannerOffsetDp(frontHeightDp = 148.dp, rearHeightDp = 78.dp, depth = 2))
    }

    @Test
    fun dismissedModuleUpdatesNotificationNeverResurrectsOnShrinkAndClearsSessionMarkers() {
        val modA = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 2, "Módulo A")
        val modB = CompactNotificationManager.PendingModuleUpdateItem("mod-b", 3, "Módulo B")
        var postCalls = 0
        var cancelCalls = 0

        // M1-R: notificação foi dispensada pelo usuário (!hasActiveShadeNotification), mesmo com marcadores de sessão anteriores.
        val afterDismissWithoutShrink = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA, modB),
            installedVersions = mapOf("mod-a" to 1, "mod-b" to 2),
            persistedNotified = setOf("mod-a:2", "mod-b:3"),
            previousActiveMarkers = setOf("mod-a:2", "mod-b:3"),
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = false,
            silent = false,
            enabled = true,
            postFn = { _, _, _, _ ->
                postCalls++
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertEquals(0, postCalls)
        assertEquals(0, cancelCalls)
        assertEquals(setOf("mod-a:2", "mod-b:3"), afterDismissWithoutShrink.persistedNotified)
        assertTrue(afterDismissWithoutShrink.activeNotificationMarkers.isEmpty())

        // Mesmo quando a lista encolhe (mod-a atualizado -> shrunkFromPersisted && shrunkFromSession), sem notificação ativa nada ressuscita!
        val afterShrinkWhileDismissed = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modB),
            installedVersions = mapOf("mod-a" to 2, "mod-b" to 2),
            persistedNotified = setOf("mod-a:2", "mod-b:3"),
            previousActiveMarkers = setOf("mod-a:2", "mod-b:3"),
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = false,
            silent = false,
            enabled = true,
            postFn = { _, _, _, _ ->
                postCalls++
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertEquals(0, postCalls)
        assertEquals(0, cancelCalls)
        assertEquals(setOf("mod-b:3"), afterShrinkWhileDismissed.persistedNotified)
        assertTrue(afterShrinkWhileDismissed.activeNotificationMarkers.isEmpty())
    }

    @Test
    fun blockedIndividualNotificationChannelReturnsFalseAndPreservesDedupMarkers() {
        val postedChannels = mutableListOf<String>()
        var updatesChannelImportance = NotificationManager.IMPORTANCE_NONE
        var silentChannelImportance = NotificationManager.IMPORTANCE_NONE

        val manager = CompactNotificationManager(
            context = null,
            sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            hasNotificationServiceProvider = { true },
            appNotificationsEnabledProvider = { true },
            permissionGrantedProvider = { true },
            channelImportanceProvider = { _, channelId ->
                when (channelId) {
                    CompactNotificationManager.CHANNEL_UPDATES -> updatesChannelImportance
                    CompactNotificationManager.CHANNEL_ALERTS_SILENT -> silentChannelImportance
                    else -> NotificationManager.IMPORTANCE_DEFAULT
                }
            },
            testNotifyIntercept = { _, channelId, _, _, _ ->
                postedChannels += channelId
            },
        )

        // M2-R: canal celldroid_updates individualmente bloqueado (IMPORTANCE_NONE) -> notify retorna false e não consome dedup!
        val blockedAppVer = CompactNotificationManager.reconcileAppUpdateNotification(
            latestVersion = "1.4.2",
            lastNotifiedVersion = null,
            isViewingAppUpdateInForeground = false,
            silent = false,
            enabled = true,
            postFn = manager::notifyAppUpdateAvailable,
        )
        assertNull(blockedAppVer)
        assertTrue(postedChannels.isEmpty())

        val modA = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 2, "Módulo A")
        val blockedModOutcome = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1),
            persistedNotified = emptySet(),
            previousActiveMarkers = emptySet(),
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = false,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = {},
        )
        assertTrue(blockedModOutcome.persistedNotified.isEmpty())
        assertTrue(blockedModOutcome.activeNotificationMarkers.isEmpty())
        assertTrue(postedChannels.isEmpty())

        // Modo silencioso também respeita IMPORTANCE_NONE no canal silencioso.
        assertFalse(manager.notifyAppUpdateAvailable("1.4.2", silent = true, enabled = true))
        assertTrue(postedChannels.isEmpty())

        // Usuário reativa o canal celldroid_updates -> publica e persiste marcadores de deduplicação.
        updatesChannelImportance = NotificationManager.IMPORTANCE_DEFAULT
        val deliveredAppVer = CompactNotificationManager.reconcileAppUpdateNotification(
            latestVersion = "1.4.2",
            lastNotifiedVersion = blockedAppVer,
            isViewingAppUpdateInForeground = false,
            silent = false,
            enabled = true,
            postFn = manager::notifyAppUpdateAvailable,
        )
        assertEquals("1.4.2", deliveredAppVer)
        assertEquals(listOf(CompactNotificationManager.CHANNEL_UPDATES), postedChannels)

        val deliveredModOutcome = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1),
            persistedNotified = blockedModOutcome.persistedNotified,
            previousActiveMarkers = blockedModOutcome.activeNotificationMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = false,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = {},
        )
        assertEquals(setOf("mod-a:2"), deliveredModOutcome.persistedNotified)
        assertEquals(2, postedChannels.size)
    }

    @Test
    fun foregroundModulesTabRebuildOnlyIncludesPreviouslyNotifiedItemsWithoutDoubleAlertingNewOnes() {
        val postedSnapshots = mutableListOf<Triple<List<String>, Set<String>, Boolean>>()
        var cancelCalls = 0

        val modA = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 2, "Módulo A")
        val modB = CompactNotificationManager.PendingModuleUpdateItem("mod-b", 3, "Módulo B")
        val modC = CompactNotificationManager.PendingModuleUpdateItem("mod-c", 2, "Módulo C")

        // Estado inicial: A e C já haviam sido notificados fora da aba Módulos.
        val initialPersisted = setOf("mod-a:2", "mod-c:2")
        val initialActive = setOf("mod-a:2", "mod-c:2")

        // 1. Usuário abre aba Módulos com notificação ativa de [A, C] e descobre nova atualização B:
        //    B NÃO é adicionado silenciosamente à notificação nem marcado em persistedNotified.
        val discoveredBOnTab = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA, modB, modC),
            installedVersions = mapOf("mod-a" to 1, "mod-b" to 2, "mod-c" to 1),
            persistedNotified = initialPersisted,
            previousActiveMarkers = initialActive,
            isViewingModulesTabInForeground = true,
            hasActiveShadeNotification = true,
            silent = false,
            enabled = true,
            postFn = { titles, ids, silent, _ ->
                postedSnapshots += Triple(titles, ids, silent)
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertTrue(postedSnapshots.isEmpty())
        assertEquals(setOf("mod-a:2", "mod-c:2"), discoveredBOnTab.persistedNotified)
        assertEquals(setOf("mod-a:2", "mod-c:2"), discoveredBOnTab.activeNotificationMarkers)

        // 2. Usuário atualiza C ainda na aba Módulos enquanto B segue não notificado:
        //    reconstrói silenciosamente SOMENTE com [Módulo A] (sem incluir B!).
        val shrunkCOnTab = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA, modB),
            installedVersions = mapOf("mod-a" to 1, "mod-b" to 2, "mod-c" to 2),
            persistedNotified = discoveredBOnTab.persistedNotified,
            previousActiveMarkers = discoveredBOnTab.activeNotificationMarkers,
            isViewingModulesTabInForeground = true,
            hasActiveShadeNotification = true,
            silent = false,
            enabled = true,
            postFn = { titles, ids, silent, _ ->
                postedSnapshots += Triple(titles, ids, silent)
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertEquals(1, postedSnapshots.size)
        assertEquals(listOf("Módulo A"), postedSnapshots.single().first)
        assertEquals(setOf("mod-a"), postedSnapshots.single().second)
        assertTrue(postedSnapshots.single().third)
        assertEquals(setOf("mod-a:2"), shrunkCOnTab.persistedNotified)
        assertEquals(setOf("mod-a:2"), shrunkCOnTab.activeNotificationMarkers)

        // 3. Ao sair da aba Módulos com B ainda pendente, B gera alerta uma única vez e é persistido.
        val afterLeavingTab = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA, modB),
            installedVersions = mapOf("mod-a" to 1, "mod-b" to 2, "mod-c" to 2),
            persistedNotified = shrunkCOnTab.persistedNotified,
            previousActiveMarkers = shrunkCOnTab.activeNotificationMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = true,
            silent = false,
            enabled = true,
            postFn = { titles, ids, silent, _ ->
                postedSnapshots += Triple(titles, ids, silent)
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertEquals(2, postedSnapshots.size)
        assertEquals(listOf("Módulo A", "Módulo B"), postedSnapshots.last().first)
        assertFalse(postedSnapshots.last().third)
        assertEquals(setOf("mod-a:2", "mod-b:3"), afterLeavingTab.persistedNotified)

        // 4. Se todos os itens previamente notificados forem atualizados na aba Módulos restando apenas item novo D não notificado,
        //    cancela a notificação antiga sem adicionar D silenciosamente.
        val modD = CompactNotificationManager.PendingModuleUpdateItem("mod-d", 4, "Módulo D")
        val allNotifiedClearedOnTab = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modD),
            installedVersions = mapOf("mod-a" to 2, "mod-b" to 3, "mod-c" to 2, "mod-d" to 1),
            persistedNotified = afterLeavingTab.persistedNotified,
            previousActiveMarkers = afterLeavingTab.activeNotificationMarkers,
            isViewingModulesTabInForeground = true,
            hasActiveShadeNotification = true,
            silent = false,
            enabled = true,
            postFn = { titles, ids, silent, _ ->
                postedSnapshots += Triple(titles, ids, silent)
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertEquals(1, cancelCalls)
        assertEquals(2, postedSnapshots.size)
        assertTrue(allNotifiedClearedOnTab.persistedNotified.isEmpty())
        assertTrue(allNotifiedClearedOnTab.activeNotificationMarkers.isEmpty())
    }

    @Test
    fun runGovernedTaskAndIsoOperationsPropagateRequiresConsoleSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val tempDir = Files.createTempDirectory("m7r_iso_ftp_test").toFile()
        try {
            val prefsStore = InMemoryPkgPreferencesStore()
            val coordinator = PkgTaskCoordinator(scope = scope, preferencesStore = prefsStore)
            val runtime = WorkspaceRuntime(
                preferencesStore = prefsStore,
                storageAccessManager = StorageAccessManager(ContextWrapper(null)),
                cryptoProvider = PkgCryptoProvider(),
                taskCoordinator = coordinator,
                webmanBridge = null,
                ioDispatcher = Dispatchers.IO,
                hardwareStateProvider = JvmHardwareStateProvider,
                appContext = null,
            )
            val isoDelegate = IsoOperationsDelegate(runtime)

            // 1. runGovernedTask padrão (false) e explícito (true) propagam requiresConsoleSession ao coordenador.
            var observedDefaultFlag: Boolean? = null
            runtime.runGovernedTask(
                title = "Tarefa local",
                detail = "local.pkg",
                stage = TaskStage.PACKING,
                source = "PKG Studio",
                requiresConsoleSession = false,
            ) { _, _ ->
                observedDefaultFlag = coordinator.activeTask.value?.requiresConsoleSession
            }
            assertEquals(false, observedDefaultFlag)
            assertEquals(false, coordinator.lastFinishedTask.value?.requiresConsoleSession)

            var observedSessionFlag: Boolean? = null
            runtime.runGovernedTask(
                title = "Tarefa HTTP PS3",
                detail = "remote",
                stage = TaskStage.PREPARING,
                source = "ISO Tools",
                requiresConsoleSession = true,
            ) { _, _ ->
                observedSessionFlag = coordinator.activeTask.value?.requiresConsoleSession
            }
            assertEquals(true, observedSessionFlag)
            assertEquals(true, coordinator.lastFinishedTask.value?.requiresConsoleSession)

            // 2. runIsoTask padrão mantém requiresConsoleSession = false; uploadIsoToConsoleFtp marca requiresConsoleSession = true!
            var observedLocalIsoFlag: Boolean? = null
            isoDelegate.runIsoTask(
                title = "Hash ISO",
                detail = "disc.iso",
                stage = TaskStage.VERIFYING,
            ) { _, _ ->
                observedLocalIsoFlag = coordinator.activeTask.value?.requiresConsoleSession
            }
            assertEquals(false, observedLocalIsoFlag)

            val fakeIso = File(tempDir, "game.iso").apply { writeBytes(ByteArray(32)) }
            ServerSocket(0).use { server ->
                val port = server.localPort
                val acceptJob = scope.launch(Dispatchers.IO) {
                    runCatching { server.accept().close() }
                }
                val ftpFailure = runCatching {
                    isoDelegate.uploadIsoToConsoleFtp(
                        file = fakeIso,
                        config = FtpTargetConfig(
                            host = "127.0.0.1",
                            port = port,
                            remoteDir = "/dev_hdd0/PS3ISO",
                            connectTimeoutMs = 1_000,
                            readTimeoutMs = 1_000,
                        ),
                    )
                }
                assertTrue(ftpFailure.isFailure)
                acceptJob.cancel()
            }
            val finishedFtpTask = coordinator.lastFinishedTask.value
            assertEquals("FTP", finishedFtpTask?.title)
            assertEquals("ISO Tools", finishedFtpTask?.source)
            assertEquals(true, finishedFtpTask?.requiresConsoleSession)
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun sanitizeInlineLocalUrisHandlesSpacesInDirectoriesAndMultiplePathsAndSessionStoreSurvivesScroll() {
        val fallback = "Arquivo selecionado"

        // M9-R1: espaços em diretórios dentro de mensagem composta + preservação de texto intermediário entre múltiplos caminhos.
        assertEquals(
            "Falha ao ler lista.json",
            sanitizeInlineLocalUris(
                "Falha ao ler /storage/emulated/0/Meus Downloads/Privado/lista.json",
                fallback,
            ),
        )
        assertEquals(
            "Falha ao copiar lista.json para lista_bkp.json hoje.",
            sanitizeInlineLocalUris(
                "Falha ao copiar /storage/emulated/0/Meus Downloads/Privado/lista.json para /storage/emulated/0/Backup Local/Jogos/lista_bkp.json hoje.",
                fallback,
            ),
        )
        assertEquals(
            "a.pkg e b.pkg",
            sanitizeInlineLocalUris(
                "/storage/emulated/0/Meus Downloads/a.pkg e /storage/emulated/0/Outra Pasta/b.pkg",
                fallback,
            ),
        )
        assertEquals(
            "Erro em 'Lista Final.json' e (temp.bin).",
            sanitizeInlineLocalUris(
                "Erro em '/storage/emulated/0/Meus Downloads/Lista Final.json' e (/data/user/0/dev.celldroid.kit/cache/Pasta Temp/temp.bin).",
                fallback,
            ),
        )

        // M9-R2: FileOrUrlInputSessionStore no nível da tela preserva fonte inativa e nome resolvido ao virtualizar LazyColumn.
        val store = FileOrUrlInputSessionStore()
        val afterUrl = store.onUrlEdited("catalog.source", "", "https://example.com/catalog.json")
        assertEquals("https://example.com/catalog.json", afterUrl.url)
        assertEquals(ActiveInputSource.URL, afterUrl.activeSource)

        val pickedUri = "content://com.android.providers.downloads.documents/document/4242"
        val afterExternalPick = store.syncFromModule("catalog.source", pickedUri)
        assertEquals(ActiveInputSource.FILE, afterExternalPick.activeSource)
        assertEquals("https://example.com/catalog.json", afterExternalPick.url)
        assertEquals(pickedUri, afterExternalPick.localRef)

        store.cacheResolvedDisplayName("catalog.source", pickedUri, "catalogo_local.json")

        // Simula saída e retorno do item no LazyColumn: o módulo só entrega effectiveValue (pickedUri),
        // mas o store mantém url inativa, localDisplayName e activeSource intactos.
        val afterScrollBack = store.readResolved("catalog.source", pickedUri)
        assertEquals("https://example.com/catalog.json", afterScrollBack.url)
        assertEquals(pickedUri, afterScrollBack.localRef)
        assertEquals("catalogo_local.json", afterScrollBack.localDisplayName)
        assertEquals(ActiveInputSource.FILE, afterScrollBack.activeSource)
    }

    @Test
    fun sanitizeInlineLocalUrisHandlesAdversarialFoldersColonsCommasAndFailsClosed() {
        val fallback = "Arquivo selecionado"

        // Os 4 casos adversariais exatos exigidos em M9-R1:
        assertEquals(
            "Erro lista.json",
            sanitizeInlineLocalUris("Erro /storage/emulated/0/Jogos para PC/Privado/lista.json", fallback),
        )
        assertEquals(
            "Erro lista.json",
            sanitizeInlineLocalUris("Erro /storage/emulated/0/Backups (2026)/Privado/lista.json", fallback),
        )
        val colonSanitized = sanitizeInlineLocalUris("Falha:/storage/emulated/0/Pessoal/lista.json", fallback)
        assertEquals("Falha: lista.json", colonSanitized)
        assertFalse(colonSanitized.contains("/storage/"))
        assertFalse(colonSanitized.contains("Pessoal"))

        val commaPair = sanitizeInlineLocalUris("De /sdcard/a.pkg,/sdcard/b.pkg", fallback)
        assertEquals("De a.pkg,b.pkg", commaPair)
        assertFalse(commaPair.contains("/sdcard/"))

        // Múltiplos caminhos com pastas complexas, delimitadores colados e fail-closed sem expor diretórios:
        val multiComplex = sanitizeInlineLocalUris(
            "Origem:/mnt/media_rw/USB (Jogos para PS3)/a.pkg;/data/user/0/dev.celldroid.kit/files/Backups (2026)/b.pkg|file:///storage/emulated/0/Jogos para PC/c.pkg",
            fallback,
        )
        assertEquals("Origem: a.pkg;b.pkg|c.pkg", multiComplex)
        for (forbidden in listOf("/storage/", "/sdcard/", "/data/", "/mnt/", "file://", "content://")) {
            assertFalse("Não pode vazar '$forbidden' em: $multiComplex", multiComplex.contains(forbidden))
        }

        val gluedFragment = sanitizeInlineLocalUris(
            "prefixo_colado/storage/emulated/0/Pasta Secreta/chave.bin e content://",
            fallback,
        )
        for (forbidden in listOf("/storage/", "/sdcard/", "/data/", "/mnt/", "file://", "content://", "Pasta Secreta")) {
            assertFalse("Fail-closed não pode vazar '$forbidden' em: $gluedFragment", gluedFragment.contains(forbidden))
        }

        assertEquals(
            "Cache em cache.bin e (patch.pkg).",
            sanitizeInlineLocalUris(
                "Cache em /storage/emulated/0/Android/data/dev.celldroid.kit/files/cache.bin e (/mnt/sdcard/Jogos para PC/patch.pkg).",
                fallback,
            ),
        )
        assertEquals(
            "Erro em Makefile (temp.bin).",
            sanitizeInlineLocalUris(
                "Erro em /storage/emulated/0/Download/Makefile (/data/data/dev.celldroid.kit/files/temp.bin).",
                fallback,
            ),
        )
    }

    @Test
    fun silentRebuildFailureCancelsStaleShadeNotificationAndRecoversRemainingAfterUnblock() {
        var silentChannelImportance = NotificationManager.IMPORTANCE_LOW
        var shadeVisible = false
        var shadeBody: String? = null
        val postedEvents = mutableListOf<Triple<String, String, Boolean>>()
        var cancelCalls = 0

        val manager = CompactNotificationManager(
            context = null,
            sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            hasNotificationServiceProvider = { true },
            appNotificationsEnabledProvider = { true },
            permissionGrantedProvider = { true },
            channelImportanceProvider = { _, channelId ->
                when (channelId) {
                    CompactNotificationManager.CHANNEL_ALERTS_SILENT -> silentChannelImportance
                    else -> NotificationManager.IMPORTANCE_DEFAULT
                }
            },
            testNotifyIntercept = { _, channelId, _, body, silent ->
                shadeVisible = true
                shadeBody = body
                postedEvents += Triple(channelId, body, silent)
            },
        )
        val cancelShade: () -> Unit = {
            cancelCalls++
            shadeVisible = false
            shadeBody = null
        }

        val modA = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 2, "Módulo A")
        val modC = CompactNotificationManager.PendingModuleUpdateItem("mod-c", 2, "Módulo C")

        // 1. A+C publicados no canal normal (celldroid_updates).
        val step1 = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA, modC),
            installedVersions = mapOf("mod-a" to 1, "mod-c" to 1),
            persistedNotified = emptySet(),
            publishedShadeMarkers = emptySet(),
            pendingSilentRebuildMarkers = emptySet(),
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = shadeVisible,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = cancelShade,
        )
        assertTrue(shadeVisible)
        assertEquals("Módulo A, Módulo C", shadeBody)
        assertEquals(setOf("mod-a:2", "mod-c:2"), step1.persistedNotified)
        assertEquals(setOf("mod-a:2", "mod-c:2"), step1.publishedShadeMarkers)
        assertTrue(step1.pendingSilentRebuildMarkers.isEmpty())

        // 2. Usuário bloqueia o canal silencioso e atualiza o Módulo C.
        silentChannelImportance = NotificationManager.IMPORTANCE_NONE
        val step2BlockedShrink = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1, "mod-c" to 2),
            persistedNotified = step1.persistedNotified,
            publishedShadeMarkers = step1.publishedShadeMarkers,
            pendingSilentRebuildMarkers = step1.pendingSilentRebuildMarkers,
            isViewingModulesTabInForeground = true,
            hasActiveShadeNotification = shadeVisible,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = cancelShade,
        )
        // M14: cancelFn() chamado imediatamente para não deixar "A+C" desatualizado na gaveta!
        assertEquals(1, cancelCalls)
        assertFalse(shadeVisible)
        assertNull(shadeBody)
        assertTrue(step2BlockedShrink.activeNotificationMarkers.isEmpty())
        assertTrue(step2BlockedShrink.publishedShadeMarkers.isEmpty())
        assertEquals(setOf("mod-a:2"), step2BlockedShrink.pendingSilentRebuildMarkers)

        // Enquanto o canal silencioso continuar bloqueado, A permanece rastreado para refresh pendente.
        val step2StillBlocked = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1, "mod-c" to 2),
            persistedNotified = step2BlockedShrink.persistedNotified,
            publishedShadeMarkers = step2BlockedShrink.publishedShadeMarkers,
            pendingSilentRebuildMarkers = step2BlockedShrink.pendingSilentRebuildMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = shadeVisible,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = cancelShade,
        )
        assertFalse(shadeVisible)
        assertEquals(setOf("mod-a:2"), step2StillBlocked.pendingSilentRebuildMarkers)

        // 3. Usuário desbloqueia o canal silencioso -> próxima reconciliação restaura A de forma limpa sem perdê-lo!
        silentChannelImportance = NotificationManager.IMPORTANCE_LOW
        val step3Recovered = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1, "mod-c" to 2),
            persistedNotified = step2StillBlocked.persistedNotified,
            publishedShadeMarkers = step2StillBlocked.publishedShadeMarkers,
            pendingSilentRebuildMarkers = step2StillBlocked.pendingSilentRebuildMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = shadeVisible,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = cancelShade,
        )
        assertTrue(shadeVisible)
        assertEquals("Módulo A", shadeBody)
        assertEquals(CompactNotificationManager.CHANNEL_ALERTS_SILENT, postedEvents.last().first)
        assertTrue(postedEvents.last().third)
        assertEquals(setOf("mod-a:2"), step3Recovered.publishedShadeMarkers)
        assertEquals(setOf("mod-a:2"), step3Recovered.activeNotificationMarkers)
        assertTrue(step3Recovered.pendingSilentRebuildMarkers.isEmpty())
    }

    @Test
    fun newerModuleVersionAfterOlderHistoryPerformsZeroRedundantSilentRebuilds() {
        var postCalls = 0
        var cancelCalls = 0

        val modAv2 = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 2, "Módulo A")
        val modAv3 = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 3, "Módulo A")

        // 1. A:2 descoberto e notificado (instalado v1).
        val first = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modAv2),
            installedVersions = mapOf("mod-a" to 1),
            persistedNotified = emptySet(),
            publishedShadeMarkers = emptySet(),
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = false,
            silent = false,
            enabled = true,
            postFn = { _, _, _, _ ->
                postCalls++
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertEquals(1, postCalls)
        assertEquals(setOf("mod-a:2"), first.persistedNotified)
        assertEquals(setOf("mod-a:2"), first.publishedShadeMarkers)

        // 2. A:3 descoberto enquanto A:2 ainda consta no histórico (instalado v1 < 2 < 3).
        val second = CompactNotificationManager.reconcileModuleUpdateNotifications(
            updatableActive = listOf(modAv3),
            installedVersions = mapOf("mod-a" to 1),
            persistedNotified = first.persistedNotified,
            publishedShadeMarkers = first.publishedShadeMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = true,
            silent = false,
            enabled = true,
            postFn = { _, _, _, _ ->
                postCalls++
                true
            },
            cancelFn = { cancelCalls++ },
        )
        assertEquals(2, postCalls)
        assertEquals(setOf("mod-a:2", "mod-a:3"), second.persistedNotified)
        assertEquals(setOf("mod-a:3"), second.publishedShadeMarkers)

        // 3. M15: reconciliações repetidas com os mesmos dados realizam ZERO reconstruções silenciosas!
        var state = second
        repeat(5) { idx ->
            state = CompactNotificationManager.reconcileModuleUpdateNotifications(
                updatableActive = listOf(modAv3),
                installedVersions = mapOf("mod-a" to 1),
                persistedNotified = state.persistedNotified,
                publishedShadeMarkers = if (idx == 4) emptySet() else state.publishedShadeMarkers,
                isViewingModulesTabInForeground = idx % 2 == 1,
                hasActiveShadeNotification = true,
                silent = false,
                enabled = true,
                postFn = { _, _, _, _ ->
                    postCalls++
                    true
                },
                cancelFn = { cancelCalls++ },
            )
            assertEquals("Zero silent rebuilds na repetição $idx", 2, postCalls)
            assertEquals(0, cancelCalls)
            assertEquals(setOf("mod-a:3"), state.publishedShadeMarkers)
        }
    }

    @Test
    fun moduleBannerOpenActionChecksLiveRegistryAfterReEnableAndBlocksIfReDisabledOrCorrupt() {
        var liveReady = true
        var liveRegistryDisabled = setOf("trophy-tools")
        val stalePrefsDisabled = setOf("trophy-tools")
        var liveCorruptIds = emptySet<String>()
        val opened = mutableListOf<String>()
        val blocked = mutableListOf<String>()

        val bannerOpenCallback: () -> Boolean = {
            AppContainer.dispatchModuleBannerOpenAction(
                moduleId = "trophy-tools",
                isDisabledStateReadyLive = { liveReady },
                liveRegistryDisabledIds = { liveRegistryDisabled },
                liveFallbackPrefsDisabledIds = { stalePrefsDisabled },
                liveCorruptModuleIds = { liveCorruptIds },
                onOpenModuleHost = { opened += it },
                onBlockedModule = { blocked += it },
            )
        }

        // M4-R1: após reativar o módulo no registro vivo (mesmo com snapshot antigo em stalePrefsDisabled), "Abrir" abre o módulo!
        liveRegistryDisabled = emptySet()
        assertTrue(bannerOpenCallback())
        assertEquals(listOf("trophy-tools"), opened)
        assertTrue(blocked.isEmpty())

        // Se o módulo voltar a ser desativado antes do toque em "Abrir", a checagem viva bloqueia a abertura.
        liveRegistryDisabled = setOf("trophy-tools")
        assertFalse(bannerOpenCallback())
        assertEquals(listOf("trophy-tools"), opened)
        assertEquals(listOf("trophy-tools"), blocked)

        // Se o módulo estiver marcado como corrompido no registro vivo, também bloqueia a abertura.
        liveRegistryDisabled = emptySet()
        liveCorruptIds = setOf("trophy-tools")
        assertFalse(bannerOpenCallback())
        assertEquals(listOf("trophy-tools", "trophy-tools"), blocked)
    }

    @Test
    fun moduleOperationFailuresPopulateOperationErrorResourceAndCoordinateBannerByTab() {
        val container = AppContainer(
            context = ContextWrapper(null),
            preferencesStoreOverride = InMemoryPkgPreferencesStore(),
            initialLocaleTag = "pt-BR",
            startBackgroundCollectors = false,
        )
        val holder = container.modulesCatalogStateHolder

        // 1. Falha de instalação/atualização com aba Módulos visível -> popula Resource (nunca null!) e suprime banner flutuante duplicado.
        holder.setOperationError(null)
        val showPushOnModulesTab = holder.reportModuleInstallOrUpdateFailure(
            moduleTitle = "Trophy Tools",
            isViewingModulesTabInForeground = true,
        )
        assertFalse(showPushOnModulesTab)
        assertEquals(
            CatalogUiMessage.Resource(R.string.cdk_download_failed, listOf("Trophy Tools")),
            holder.state.value.operationError,
        )
        assertEquals(1L, holder.state.value.operationErrorSeq)

        // 2. Falha de importação de arquivo local fora da aba Módulos -> popula Resource e autoriza banner flutuante único.
        holder.setOperationError(null)
        val showPushAwayFromModules = holder.reportModuleImportFailure(
            isViewingModulesTabInForeground = false,
        )
        assertTrue(showPushAwayFromModules)
        assertEquals(
            CatalogUiMessage.Resource(R.string.cdk_import_failed),
            holder.state.value.operationError,
        )
        assertEquals(2L, holder.state.value.operationErrorSeq)

        // 3. Falha de importação via URI SAF na aba Módulos -> mantém Resource populado e incrementa operationErrorSeq para auto-scroll.
        holder.setOperationError(null)
        val showPushUriOnModules = holder.reportModuleImportFailure(
            isViewingModulesTabInForeground = true,
        )
        assertFalse(showPushUriOnModules)
        assertEquals(
            CatalogUiMessage.Resource(R.string.cdk_import_failed),
            holder.state.value.operationError,
        )
        assertEquals(3L, holder.state.value.operationErrorSeq)
    }

    @Test
    fun sanitizeInlineLocalUrisHandlesCommaAndApostropheDirsRemoteSubpathsAndAndroidCompositePrefixes() {
        val fallback = "Arquivo selecionado"

        // M9-R1: os 3 casos exatos de vírgulas e apóstrofos dentro de nomes de pastas + par separado por vírgula.
        assertEquals(
            "a.pkg",
            sanitizeInlineLocalUris("/storage/emulated/0/Fotos, família/Privado/a.pkg", fallback),
        )
        assertEquals(
            "a.pkg",
            sanitizeInlineLocalUris("/storage/emulated/0/João,José/Segredo/a.pkg", fallback),
        )
        assertEquals(
            "a.pkg",
            sanitizeInlineLocalUris("/storage/emulated/0/João's/Segredo/a.pkg", fallback),
        )
        assertEquals(
            "De a.pkg,b.pkg",
            sanitizeInlineLocalUris("De /sdcard/a.pkg,/sdcard/b.pkg", fallback),
        )
        assertEquals(
            "Erro em 'a.pkg' hoje",
            sanitizeInlineLocalUris("Erro em '/storage/emulated/0/João's/Segredo/a.pkg' hoje", fallback),
        )

        // B7: preserva caminhos remotos completos (/dev_hdd0/.../data/..., /dev_ps2disc/..., https://...) nas duas passagens.
        assertEquals(
            "/dev_hdd0/game/BLES00001/data/PARAM.SFO",
            sanitizeInlineLocalUris("/dev_hdd0/game/BLES00001/data/PARAM.SFO", fallback),
        )
        assertEquals(
            "/dev_ps2disc/PS2_GAME/data/SYSTEM.CNF",
            sanitizeInlineLocalUris("/dev_ps2disc/PS2_GAME/data/SYSTEM.CNF", fallback),
        )
        assertEquals(
            "Enviado a.pkg para /dev_hdd0/game/BLES00001/data/PARAM.SFO",
            sanitizeInlineLocalUris(
                "Enviado /Android/data/org.foo/files/a.pkg para /dev_hdd0/game/BLES00001/data/PARAM.SFO",
                fallback,
            ),
        )

        // B7: prefixos compostos locais /Android/data/, /Android/obb/ e /Android/media/.
        assertEquals(
            "a.pkg",
            sanitizeInlineLocalUris("/Android/data/org.foo/files/a.pkg", fallback),
        )
        assertEquals(
            "main.obb",
            sanitizeInlineLocalUris("/Android/obb/org.foo/main.obb", fallback),
        )
        assertEquals(
            "clip.mp4",
            sanitizeInlineLocalUris("/Android/media/org.foo/clip.mp4", fallback),
        )

        // Fail-closed: fronteiras ambíguas ou sobras relativas nunca vazam estrutura de pastas locais.
        val ambiguousSemicolon = sanitizeInlineLocalUris(
            "/storage/emulated/0/Pasta;Secreta/Privado/a.pkg",
            fallback,
        )
        for (secret in listOf("/storage/", "Pasta", "Secreta", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $ambiguousSemicolon", ambiguousSemicolon.contains(secret))
        }
        val leftoverRelative = sanitizeInlineLocalUris(
            "De /sdcard/a.pkg,pasta_local/b.pkg",
            fallback,
        )
        assertFalse("Não pode vazar pasta relativa em: $leftoverRelative", leftoverRelative.contains("pasta_local"))
        assertTrue(leftoverRelative.startsWith("De a.pkg,"))
    }

    @Test
    fun moduleUpdatesNotificationCountsUniqueHighlightIdsForPluralAndDeduplicatesBodyTitles() {
        // B8: 2 IDs distintos com o mesmo título localizado -> contagem = 2 (plural) e título único no corpo.
        val duplicateTitleContent = CompactNotificationManager.buildModuleUpdatesNotificationContent(
            moduleTitles = listOf("Ferramentas de Save", "Ferramentas de Save"),
            highlightIds = setOf("mod-save-primary", "mod-save-legacy"),
            oneTitle = "Atualização de módulo disponível",
            manyTitleFormatter = { count -> "$count atualizações de módulos disponíveis" },
        )
        assertEquals(2, duplicateTitleContent?.count)
        assertEquals(true, duplicateTitleContent?.isPlural)
        assertEquals("2 atualizações de módulos disponíveis", duplicateTitleContent?.title)
        assertEquals("Ferramentas de Save", duplicateTitleContent?.body)
        assertEquals(setOf("mod-save-primary", "mod-save-legacy"), duplicateTitleContent?.highlightIds)

        // Verifica integração direta em notifyModuleUpdatesAvailable via interceptador.
        val intercepted = mutableListOf<Pair<String, String>>()
        val manager = CompactNotificationManager(
            context = null,
            sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            hasNotificationServiceProvider = { true },
            appNotificationsEnabledProvider = { true },
            permissionGrantedProvider = { true },
            channelImportanceProvider = { _, _ -> NotificationManager.IMPORTANCE_DEFAULT },
            testNotifyIntercept = { _, _, title, body, _ ->
                intercepted += title to body
            },
        )
        assertTrue(
            manager.notifyModuleUpdatesAvailable(
                moduleTitles = listOf("Ferramentas de Save", "Ferramentas de Save"),
                highlightIds = setOf("mod-save-primary", "mod-save-legacy"),
                silent = false,
                enabled = true,
            ),
        )
        assertEquals(listOf("2" to "Ferramentas de Save"), intercepted)

        // 1 ID único segue usando forma singular.
        val singleContent = CompactNotificationManager.buildModuleUpdatesNotificationContent(
            moduleTitles = listOf("Ferramentas de Save"),
            highlightIds = setOf("mod-save-primary"),
            oneTitle = "Atualização de módulo disponível",
            manyTitleFormatter = { count -> "$count atualizações de módulos disponíveis" },
        )
        assertEquals(1, singleContent?.count)
        assertEquals(false, singleContent?.isPlural)
        assertEquals("Atualização de módulo disponível", singleContent?.title)
        assertEquals("Ferramentas de Save", singleContent?.body)
    }

    @Test
    fun resumeReconcileRecoversPendingSilentRebuildWithoutResurrectingDismissedNotifications() {
        var silentChannelImportance = NotificationManager.IMPORTANCE_LOW
        var shadeVisible = false
        var shadeBody: String? = null
        val postedEvents = mutableListOf<Triple<String, String, Boolean>>()
        var cancelCalls = 0

        val manager = CompactNotificationManager(
            context = null,
            sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            hasNotificationServiceProvider = { true },
            appNotificationsEnabledProvider = { true },
            permissionGrantedProvider = { true },
            channelImportanceProvider = { _, channelId ->
                when (channelId) {
                    CompactNotificationManager.CHANNEL_ALERTS_SILENT -> silentChannelImportance
                    else -> NotificationManager.IMPORTANCE_DEFAULT
                }
            },
            testNotifyIntercept = { _, channelId, _, body, silent ->
                shadeVisible = true
                shadeBody = body
                postedEvents += Triple(channelId, body, silent)
            },
        )
        val cancelShade: () -> Unit = {
            cancelCalls++
            shadeVisible = false
            shadeBody = null
        }

        val container = AppContainer(
            context = ContextWrapper(null),
            preferencesStoreOverride = InMemoryPkgPreferencesStore(),
            initialLocaleTag = "pt-BR",
            startBackgroundCollectors = false,
        )
        val holder = container.modulesCatalogStateHolder

        val modA = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 2, "Módulo A")
        val modC = CompactNotificationManager.PendingModuleUpdateItem("mod-c", 2, "Módulo C")

        // 1. Publicação inicial de A+C na gaveta.
        val initial = CompactNotificationManager.reconcileModuleUpdatesOnResume(
            updatableActive = listOf(modA, modC),
            installedVersions = mapOf("mod-a" to 1, "mod-c" to 1),
            persistedNotified = emptySet(),
            publishedShadeMarkers = holder.state.value.publishedModuleShadeMarkers,
            pendingSilentRebuildMarkers = holder.state.value.pendingModuleSilentRebuildMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = shadeVisible,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = cancelShade,
        )
        holder.updateModuleNotificationTracking(
            publishedShadeMarkers = initial.publishedShadeMarkers,
            pendingSilentRebuildMarkers = initial.pendingSilentRebuildMarkers,
        )
        assertTrue(shadeVisible)
        assertEquals(1, postedEvents.size)

        // 2. Canal silencioso bloqueado quando C é atualizado -> falha de reconstrução silenciosa preserva pendingSilentRebuildMarkers.
        silentChannelImportance = NotificationManager.IMPORTANCE_NONE
        val failedRebuild = CompactNotificationManager.reconcileModuleUpdatesOnResume(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1, "mod-c" to 2),
            persistedNotified = initial.persistedNotified,
            publishedShadeMarkers = holder.state.value.publishedModuleShadeMarkers,
            pendingSilentRebuildMarkers = holder.state.value.pendingModuleSilentRebuildMarkers,
            isViewingModulesTabInForeground = true,
            hasActiveShadeNotification = shadeVisible,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = cancelShade,
        )
        holder.updateModuleNotificationTracking(
            publishedShadeMarkers = failedRebuild.publishedShadeMarkers,
            pendingSilentRebuildMarkers = failedRebuild.pendingSilentRebuildMarkers,
        )
        assertFalse(shadeVisible)
        assertEquals(setOf("mod-a:2"), holder.state.value.pendingModuleSilentRebuildMarkers)

        // 3. ON_RESUME após desbloquear o canal silencioso -> recupera silenciosamente A e limpa pendingSilentRebuildMarkers.
        silentChannelImportance = NotificationManager.IMPORTANCE_LOW
        val recoveredOnResume = CompactNotificationManager.reconcileModuleUpdatesOnResume(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1, "mod-c" to 2),
            persistedNotified = failedRebuild.persistedNotified,
            publishedShadeMarkers = holder.state.value.publishedModuleShadeMarkers,
            pendingSilentRebuildMarkers = holder.state.value.pendingModuleSilentRebuildMarkers,
            isViewingModulesTabInForeground = true,
            hasActiveShadeNotification = shadeVisible,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = cancelShade,
        )
        holder.updateModuleNotificationTracking(
            publishedShadeMarkers = recoveredOnResume.publishedShadeMarkers,
            pendingSilentRebuildMarkers = recoveredOnResume.pendingSilentRebuildMarkers,
        )
        assertTrue(shadeVisible)
        assertEquals("Módulo A", shadeBody)
        assertTrue(postedEvents.last().third)
        assertEquals(setOf("mod-a:2"), holder.state.value.publishedModuleShadeMarkers)
        assertTrue(holder.state.value.pendingModuleSilentRebuildMarkers.isEmpty())

        // 4. Usuário dispensa voluntariamente a notificação na gaveta -> ON_RESUME seguinte NUNCA ressuscita!
        shadeVisible = false
        shadeBody = null
        val postsBeforeDismissResume = postedEvents.size
        val afterVoluntaryDismissResume = CompactNotificationManager.reconcileModuleUpdatesOnResume(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1, "mod-c" to 2),
            persistedNotified = recoveredOnResume.persistedNotified,
            publishedShadeMarkers = holder.state.value.publishedModuleShadeMarkers,
            pendingSilentRebuildMarkers = holder.state.value.pendingModuleSilentRebuildMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = shadeVisible,
            silent = false,
            enabled = true,
            postFn = manager::notifyModuleUpdatesAvailable,
            cancelFn = cancelShade,
        )
        holder.updateModuleNotificationTracking(
            publishedShadeMarkers = afterVoluntaryDismissResume.publishedShadeMarkers,
            pendingSilentRebuildMarkers = afterVoluntaryDismissResume.pendingSilentRebuildMarkers,
        )
        assertEquals(postsBeforeDismissResume, postedEvents.size)
        assertFalse(shadeVisible)
        assertTrue(holder.state.value.publishedModuleShadeMarkers.isEmpty())
        assertTrue(holder.state.value.pendingModuleSilentRebuildMarkers.isEmpty())

        // M4-R2: visibilidade efetiva da aba Módulos considera overlays/diálogos e dispensa banners duplicados.
        assertFalse(
            AppContainer.isViewingModulesTabInForeground(
                isAppInForeground = true,
                activeRoute = "main_tabs",
                hasSubScreen = false,
                currentTabOrdinal = 1,
                modulesTabOrdinal = 1,
                hasBlockingOverlay = true,
            ),
        )
        val pushQueue = CompactPushBannerQueue()
        pushQueue.enqueue(CompactPushState(title = "T1", body = "Err mod", dedupKey = "module_err_mod-a"))
        pushQueue.enqueue(CompactPushState(title = "T2", body = "Err imp", dedupKey = "module_import_err"))
        pushQueue.enqueue(CompactPushState(title = "T3", body = "Err pref", dedupKey = "preferences_save_failed"))
        pushQueue.enqueue(CompactPushState(title = "PS3", body = "Conectado", dedupKey = "console_connected"))
        AppContainer.dismissDuplicateModuleOperationBanners(pushQueue)
        assertEquals(listOf("console_connected"), pushQueue.items.map { it.dedupKey })
    }

    @Test
    fun sanitizerHandlesHashDirsUrlCommasDoctorCommasAdversarialTokensAndProtectedRemoteSpans() {
        val fallback = "Arquivo selecionado"

        // M9-R1 #1: '#' e '?' em pastas locais de caminhos absolutos nunca truncam antes do nome final do arquivo.
        assertEquals(
            "a.pkg",
            sanitizeSelectedFileLabel("/storage/emulated/0/Fotos#2026/Privado/a.pkg", fallback),
        )
        val hashDirInline = sanitizeInlineLocalUris("/storage/emulated/0/Fotos#2026/Privado/a.pkg", fallback)
        assertEquals("a.pkg", hashDirInline)
        for (secret in listOf("/storage/", "Fotos", "2026", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $hashDirInline", hashDirInline.contains(secret))
        }

        // M9-R1 #2: vírgula após URL remota seguida de caminho local (/storage, file://, content://) nunca engole o caminho local.
        val urlCommaAbs = sanitizeInlineLocalUris(
            "De https://example.org/a.pkg,/storage/emulated/0/Privado/b.pkg",
            fallback,
        )
        assertEquals("De https://example.org/a.pkg,b.pkg", urlCommaAbs)
        for (secret in listOf("/storage/", "emulated", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $urlCommaAbs", urlCommaAbs.contains(secret))
        }

        val urlCommaFileUri = sanitizeInlineLocalUris(
            "De https://example.org/a.pkg,file:///storage/emulated/0/Privado/b.pkg",
            fallback,
        )
        assertEquals("De https://example.org/a.pkg,b.pkg", urlCommaFileUri)
        for (secret in listOf("file://", "/storage/", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $urlCommaFileUri", urlCommaFileUri.contains(secret))
        }

        val urlCommaContentUri = sanitizeInlineLocalUris(
            "De https://example.org/a.pkg,content://com.android.externalstorage.documents/document/primary%3APrivado%2Fb.pkg",
            fallback,
        )
        assertEquals("De https://example.org/a.pkg,b.pkg", urlCommaContentUri)
        for (secret in listOf("content://", "primary", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $urlCommaContentUri", urlCommaContentUri.contains(secret))
        }

        // M9-R1 #3: abreviação/sobrenome com ponto antes de vírgula (Dr.Silva, família) nunca encerra o caminho cedo nem vaza pastas.
        val doctorComma = sanitizeInlineLocalUris(
            "/storage/emulated/0/Dr.Silva, família/Privado/a.pkg",
            fallback,
        )
        assertEquals("a.pkg", doctorComma)
        for (secret in listOf("/storage/", "Dr.Silva", "Silva", "família", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $doctorComma", doctorComma.contains(secret))
        }
        val doctorLowerComma = sanitizeInlineLocalUris(
            "/storage/emulated/0/dr.silva, família/Privado/a.pkg",
            fallback,
        )
        for (secret in listOf("/storage/", "dr.silva", "silva", "família", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $doctorLowerComma", doctorLowerComma.contains(secret))
        }

        // M9-R1 #4: apóstrofo interno e ')' imediatamente antes de '/' em fragmento relativo fail-closed nunca vazam prefixos.
        val relativeApostrophe = sanitizeInlineLocalUris(
            "De /sdcard/a.pkg,João's/Privado/b.pkg",
            fallback,
        )
        assertEquals("De a.pkg,$fallback", relativeApostrophe)
        for (secret in listOf("/sdcard/", "João", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $relativeApostrophe", relativeApostrophe.contains(secret))
        }

        val relativeUnmatchedParen = sanitizeInlineLocalUris(
            "De /sdcard/a.pkg,Privado)/Segredo/b.pkg",
            fallback,
        )
        assertEquals("De a.pkg,$fallback", relativeUnmatchedParen)
        for (secret in listOf("/sdcard/", "Privado", "Segredo", "b.pkg")) {
            assertFalse("Não pode vazar '$secret' em: $relativeUnmatchedParen", relativeUnmatchedParen.contains(secret))
        }

        // B7: todos os 4 casos exatos de intervalos remotos protegidos precedidos por '(', ':' etc.
        assertEquals(
            "Erro (/dev_hdd0/game/BLES00001/data/PARAM.SFO).",
            sanitizeInlineLocalUris("Erro (/dev_hdd0/game/BLES00001/data/PARAM.SFO).", fallback),
        )
        assertEquals(
            "Destino:/dev_ps2disc/PS2_GAME/data/SYSTEM.CNF",
            sanitizeInlineLocalUris("Destino:/dev_ps2disc/PS2_GAME/data/SYSTEM.CNF", fallback),
        )
        assertEquals(
            "URL:https://example.org/data/a.pkg",
            sanitizeInlineLocalUris("URL:https://example.org/data/a.pkg", fallback),
        )
        assertEquals(
            "De a.pkg para (https://example.org/test)",
            sanitizeInlineLocalUris("De /sdcard/a.pkg para (https://example.org/test)", fallback),
        )
    }

    @Test
    fun disablingModuleNotificationsAlwaysCancelsShadeEvenWhenNewUpdateIsPresent() {
        val modA = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 2, "Módulo A")
        val modB = CompactNotificationManager.PendingModuleUpdateItem("mod-b", 3, "Módulo B")

        for (viewingModulesTab in listOf(true, false)) {
            var postCalls = 0
            var cancelCalls = 0

            val outcome = CompactNotificationManager.reconcileModuleUpdatesOnResume(
                updatableActive = listOf(modA, modB),
                installedVersions = mapOf("mod-a" to 1, "mod-b" to 2),
                persistedNotified = setOf("mod-a:2"),
                publishedShadeMarkers = setOf("mod-a:2"),
                pendingSilentRebuildMarkers = emptySet(),
                isViewingModulesTabInForeground = viewingModulesTab,
                hasActiveShadeNotification = true,
                silent = false,
                enabled = false,
                postFn = { _, _, _, _ ->
                    postCalls++
                    false
                },
                cancelFn = { cancelCalls++ },
            )

            assertEquals("cancelFn deve ser chamado (viewingModulesTab=$viewingModulesTab)", 1, cancelCalls)
            assertEquals("postFn não deve ser chamado com enabled=false", 0, postCalls)
            assertTrue(outcome.activeNotificationMarkers.isEmpty())
            assertTrue(outcome.publishedShadeMarkers.isEmpty())
            assertEquals(setOf("mod-a:2"), outcome.persistedNotified)
            assertEquals(setOf("mod-a:2"), outcome.pendingSilentRebuildMarkers)
        }
    }

    @Test
    fun inMemoryNotificationMarkersPreventRepostAfterPersistenceFailureAndRetryOnNextResume() = runBlocking {
        val store = InMemoryPkgPreferencesStore()
        val container = AppContainer(
            context = ContextWrapper(null),
            preferencesStoreOverride = store,
            initialLocaleTag = "pt-BR",
            startBackgroundCollectors = false,
        )
        val holder = container.modulesCatalogStateHolder

        // --- Parte 1: notifiedModuleUpdates ---
        val modA = CompactNotificationManager.PendingModuleUpdateItem("mod-a", 2, "Módulo A")
        var modulePostCalls = 0
        var shadeActive = false

        // 1. Publicação confirmada, mas gravação em DataStore falha (store continua vazio).
        val firstReconcile = CompactNotificationManager.reconcileModuleUpdatesOnResume(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1),
            persistedNotified = store.preferences.value.notifiedModuleUpdates +
                holder.state.value.inMemoryNotifiedModuleMarkers,
            publishedShadeMarkers = holder.state.value.publishedModuleShadeMarkers,
            pendingSilentRebuildMarkers = holder.state.value.pendingModuleSilentRebuildMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = shadeActive,
            silent = false,
            enabled = true,
            postFn = { _, _, _, _ ->
                modulePostCalls++
                shadeActive = true
                true
            },
            cancelFn = { shadeActive = false },
        )
        holder.updateModuleNotificationTracking(
            publishedShadeMarkers = firstReconcile.publishedShadeMarkers,
            pendingSilentRebuildMarkers = firstReconcile.pendingSilentRebuildMarkers,
            inMemoryNotifiedModuleMarkers = firstReconcile.persistedNotified,
        )
        assertEquals(1, modulePostCalls)
        assertEquals(setOf("mod-a:2"), holder.state.value.inMemoryNotifiedModuleMarkers)
        assertTrue(store.preferences.value.notifiedModuleUpdates.isEmpty())

        // 2. Usuário dispensa a notificação e ocorre próximo ON_RESUME: NÃO republica, mantém marcador em memória e retenta persistir!
        shadeActive = false
        val secondReconcile = CompactNotificationManager.reconcileModuleUpdatesOnResume(
            updatableActive = listOf(modA),
            installedVersions = mapOf("mod-a" to 1),
            persistedNotified = store.preferences.value.notifiedModuleUpdates +
                holder.state.value.inMemoryNotifiedModuleMarkers,
            publishedShadeMarkers = holder.state.value.publishedModuleShadeMarkers,
            pendingSilentRebuildMarkers = holder.state.value.pendingModuleSilentRebuildMarkers,
            isViewingModulesTabInForeground = false,
            hasActiveShadeNotification = shadeActive,
            silent = false,
            enabled = true,
            postFn = { _, _, _, _ ->
                modulePostCalls++
                shadeActive = true
                true
            },
            cancelFn = { shadeActive = false },
        )
        holder.updateModuleNotificationTracking(
            publishedShadeMarkers = secondReconcile.publishedShadeMarkers,
            pendingSilentRebuildMarkers = secondReconcile.pendingSilentRebuildMarkers,
            inMemoryNotifiedModuleMarkers = secondReconcile.persistedNotified,
        )
        assertEquals("Não deve republicar notificação dispensada", 1, modulePostCalls)
        assertFalse(shadeActive)
        assertEquals(setOf("mod-a:2"), holder.state.value.inMemoryNotifiedModuleMarkers)
        assertTrue(secondReconcile.persistedNotified != store.preferences.value.notifiedModuleUpdates)
        store.updatePreferences { it.copy(notifiedModuleUpdates = secondReconcile.persistedNotified) }
        assertEquals(setOf("mod-a:2"), store.preferences.value.notifiedModuleUpdates)

        // --- Parte 2: lastNotifiedAppVersion ---
        var appPostCalls = 0
        val firstAppNotified = CompactNotificationManager.reconcileAppUpdateNotification(
            latestVersion = "1.4.1",
            lastNotifiedVersion = holder.resolveEffectiveLastNotifiedAppVersion(
                latestVersion = "1.4.1",
                persistedLastNotified = store.preferences.value.lastNotifiedAppVersion,
            ),
            isViewingAppUpdateInForeground = false,
            silent = false,
            enabled = true,
            postFn = { _, _, _ ->
                appPostCalls++
                true
            },
        )
        holder.updateInMemoryLastNotifiedAppVersion(firstAppNotified)
        assertEquals(1, appPostCalls)
        assertEquals("1.4.1", holder.state.value.inMemoryLastNotifiedAppVersion)
        assertNull(store.preferences.value.lastNotifiedAppVersion)

        // Próximo ON_RESUME após falha de escrita e dispensa da notificação: NÃO republica e retenta persistir!
        val secondAppNotified = CompactNotificationManager.reconcileAppUpdateNotification(
            latestVersion = "1.4.1",
            lastNotifiedVersion = holder.resolveEffectiveLastNotifiedAppVersion(
                latestVersion = "1.4.1",
                persistedLastNotified = store.preferences.value.lastNotifiedAppVersion,
            ),
            isViewingAppUpdateInForeground = false,
            silent = false,
            enabled = true,
            postFn = { _, _, _ ->
                appPostCalls++
                true
            },
        )
        holder.updateInMemoryLastNotifiedAppVersion(secondAppNotified)
        assertEquals("Não deve republicar atualização do app já notificada em memória", 1, appPostCalls)
        assertEquals("1.4.1", holder.state.value.inMemoryLastNotifiedAppVersion)
        assertTrue(secondAppNotified != store.preferences.value.lastNotifiedAppVersion)
        store.updatePreferences { it.copy(lastNotifiedAppVersion = secondAppNotified) }
        assertEquals("1.4.1", store.preferences.value.lastNotifiedAppVersion)
    }

    @Test
    fun moduleRowAndItemStableKeysNeverCollideOnDelimiterCraftedPairs() {
        fun stubItem(id: String, corruptRawDirName: String? = null) = ModuleHubItemUi(
            id = id,
            title = id,
            description = "",
            iconName = "extension",
            installedVersion = null,
            catalogVersion = "1.0.0",
            sizeBytes = null,
            supportedExtensions = emptyList(),
            status = if (corruptRawDirName != null) ModuleCardStatus.CORRUPT else ModuleCardStatus.AVAILABLE,
            isCorrupt = corruptRawDirName != null,
            corruptRawDirName = corruptRawDirName,
        )

        // B10: par exato ["a!", "a!0|corrupt:z!"] vs ["a!|corrupt:a!0", "z!"] (tanto id normal quanto corruptRawDirName).
        val normalRowA = listOf(stubItem("a!"), stubItem("a!0|corrupt:z!"))
        val normalRowB = listOf(stubItem("a!|corrupt:a!0"), stubItem("z!"))
        assertNotEquals(moduleRowStableKey(normalRowA), moduleRowStableKey(normalRowB))

        val corruptRowA = listOf(
            stubItem("m1", corruptRawDirName = "a!"),
            stubItem("m2", corruptRawDirName = "a!0|corrupt:z!"),
        )
        val corruptRowB = listOf(
            stubItem("m1", corruptRawDirName = "a!|corrupt:a!0"),
            stubItem("m2", corruptRawDirName = "z!"),
        )
        assertNotEquals(moduleRowStableKey(corruptRowA), moduleRowStableKey(corruptRowB))

        // Também garante ausência de colisão entre id normal "corrupt:foo" e corruptRawDirName "foo".
        assertNotEquals(
            moduleItemStableKey(stubItem("corrupt:foo")),
            moduleItemStableKey(stubItem("foo", corruptRawDirName = "foo")),
        )
    }

    @Test
    fun wave6cTransientUriLoadErrorAndSanitizerApostropheSpaceCasesMatchSpec() {
        // M3: URI externa pendente só é consumida em erro de carga permanente (PreferencesCorruptionException),
        // preservando a URI durante IOException transitória ou ausência de erro.
        assertFalse(shouldConsumeExternalUriOnLoadError(IOException("Falha transitória de leitura")))
        assertFalse(shouldConsumeExternalUriOnLoadError(null))
        assertTrue(shouldConsumeExternalUriOnLoadError(PreferencesCorruptionException("JSON corrompido")))

        val fallback = "Arquivo selecionado"

        // M9-R1 Caso 1: apóstrofo interno em URI content:// nunca trunca antes do nome final.
        val contentApostropheUri = "content://com.android.externalstorage.documents/document/primary%3AO'Brien%2FPrivado%2Fb.pkg"
        assertEquals("b.pkg", sanitizeSelectedFileLabel(contentApostropheUri, fallback))
        val sanitizedContentApostrophe = sanitizeInlineLocalUris(contentApostropheUri, fallback)
        assertEquals("b.pkg", sanitizedContentApostrophe)
        for (secret in listOf("content://", "primary", "O'Brien", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $sanitizedContentApostrophe", sanitizedContentApostrophe.contains(secret))
        }

        // M9-R1 Caso 2: caminho relativo multi-palavra com apóstrofo e espaço após vírgula colada substitui o segmento inteiro.
        val commaRelativeMultiWord = sanitizeInlineLocalUris(
            "De /sdcard/a.pkg,João's Fotos/Privado/b.pkg",
            fallback,
        )
        assertEquals("De a.pkg,$fallback", commaRelativeMultiWord)
        for (secret in listOf("/sdcard/", "João", "Fotos", "Privado", "b.pkg")) {
            assertFalse("Não pode vazar '$secret' em: $commaRelativeMultiWord", commaRelativeMultiWord.contains(secret))
        }

        // M9-R1 Caso 3: pasta local com ponto/extensão conhecida seguida de espaço + subcaminho relativo nunca vaza pastas intermediárias.
        val zipNamedFolderPath = sanitizeInlineLocalUris(
            "/sdcard/Privado.zip Fotos/Segredo/a.pkg",
            fallback,
        )
        assertTrue(zipNamedFolderPath == "a.pkg" || zipNamedFolderPath == fallback)
        for (secret in listOf("/sdcard/", "Privado", "Fotos", "Segredo")) {
            assertFalse("Não pode vazar '$secret' em: $zipNamedFolderPath", zipNamedFolderPath.contains(secret))
        }

        // B7 Caso 4: URL remota com apóstrofo interno e subcaminho /data/ permanece intacta.
        assertEquals(
            "URL:https://example.org/O'Brien/data/a.pkg",
            sanitizeInlineLocalUris("URL:https://example.org/O'Brien/data/a.pkg", fallback),
        )

        // B7 Caso 5: caminho remoto de PS3 com espaços em nome de pasta e subcaminho /data/ entre parênteses permanece intacto.
        assertEquals(
            "Erro (/dev_hdd0/game/Meu Jogo/data/PARAM.SFO).",
            sanitizeInlineLocalUris("Erro (/dev_hdd0/game/Meu Jogo/data/PARAM.SFO).", fallback),
        )

        // Casos compostos adicionais exigidos (M9-R1 + B7):
        assertEquals(
            "Erro (/dev_hdd0/game/O'Brien's Game/data/PARAM.SFO).",
            sanitizeInlineLocalUris("Erro (/dev_hdd0/game/O'Brien's Game/data/PARAM.SFO).", fallback),
        )
        val mixedRemoteAndLocal = sanitizeInlineLocalUris(
            "Erro em /dev_hdd0/game/Meu Jogo/PARAM.SFO e /sdcard/Privado/a.pkg",
            fallback,
        )
        assertEquals("Erro em /dev_hdd0/game/Meu Jogo/PARAM.SFO e a.pkg", mixedRemoteAndLocal)
        assertFalse(mixedRemoteAndLocal.contains("/sdcard/"))
        assertFalse(mixedRemoteAndLocal.contains("Privado"))

        assertEquals(
            "De a.pkg para (https://example.org/test)",
            sanitizeInlineLocalUris("De /sdcard/a.pkg para (https://example.org/test)", fallback),
        )
        assertEquals(
            "De a.pkg para b.pkg",
            sanitizeInlineLocalUris("De /sdcard/a.pkg para /sdcard/b.pkg", fallback),
        )
    }

    @Test
    fun wave7cContentUriCommasMultiSpaceRelativePathsAndConsolePathCommasMatchSpec() {
        val fallback = "Arquivo selecionado"

        // Astra QA-3 R7 Caso 1 (M9-R1 #1): vírgula interna em URI content:// nunca trunca nem vaza pastas/%2F.
        val contentCommaUri =
            "content://com.android.externalstorage.documents/document/primary%3AJoao,Jose%2FPrivado%2Fb.pkg"
        assertEquals("b.pkg", sanitizeSelectedFileLabel(contentCommaUri, fallback))
        val sanitizedContentComma = sanitizeInlineLocalUris(contentCommaUri, fallback)
        assertEquals("b.pkg", sanitizedContentComma)
        for (secret in listOf("content://", "primary", "Joao", "Jose", "Privado", "%2F", "%2f")) {
            assertFalse("Não pode vazar '$secret' em: $sanitizedContentComma", sanitizedContentComma.contains(secret))
        }

        // Astra QA-3 R7 Caso 2 (M9-R1 #2): múltiplos espaços consecutivos em caminho relativo multi-palavra após vírgula.
        val multiSpaceRelative = sanitizeInlineLocalUris(
            "De /sdcard/a.pkg,João's  Fotos/Privado/b.pkg",
            fallback,
        )
        assertEquals("De a.pkg,$fallback", multiSpaceRelative)
        for (secret in listOf("/sdcard/", "João", "Fotos", "Privado", "b.pkg")) {
            assertFalse("Não pode vazar '$secret' em: $multiSpaceRelative", multiSpaceRelative.contains(secret))
        }

        // Astra QA-3 R7 Caso 3 (B7): vírgula interna em diretório remoto de console com /data/ permanece intacta.
        assertEquals(
            "Erro (/dev_hdd0/game/Meu Jogo, Parte 2/data/PARAM.SFO).",
            sanitizeInlineLocalUris("Erro (/dev_hdd0/game/Meu Jogo, Parte 2/data/PARAM.SFO).", fallback),
        )

        // Casos de borda relacionados exigidos:
        val fileUriComma = sanitizeInlineLocalUris(
            "file:///storage/emulated/0/Joao,Jose/Privado/b.pkg",
            fallback,
        )
        assertEquals("b.pkg", fileUriComma)
        for (secret in listOf("file://", "/storage/", "Joao", "Jose", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $fileUriComma", fileUriComma.contains(secret))
        }

        val multiSpaceAbsPath = sanitizeInlineLocalUris(
            "/sdcard/João's  Fotos/Privado/b.pkg",
            fallback,
        )
        assertEquals("b.pkg", multiSpaceAbsPath)
        for (secret in listOf("/sdcard/", "João", "Fotos", "Privado")) {
            assertFalse("Não pode vazar '$secret' em: $multiSpaceAbsPath", multiSpaceAbsPath.contains(secret))
        }

        val remoteCommaSpaceLocal = sanitizeInlineLocalUris(
            "De /dev_hdd0/game/BLES00001/PARAM.SFO, /sdcard/Privado/a.pkg",
            fallback,
        )
        assertEquals("De /dev_hdd0/game/BLES00001/PARAM.SFO, a.pkg", remoteCommaSpaceLocal)
        assertFalse(remoteCommaSpaceLocal.contains("/sdcard/"))
        assertFalse(remoteCommaSpaceLocal.contains("Privado"))

        val remoteCommaGluedLocal = sanitizeInlineLocalUris(
            "De /dev_hdd0/game/BLES00001/PARAM.SFO,/sdcard/Privado/a.pkg",
            fallback,
        )
        assertEquals("De /dev_hdd0/game/BLES00001/PARAM.SFO,a.pkg", remoteCommaGluedLocal)
        assertFalse(remoteCommaGluedLocal.contains("/sdcard/"))
        assertFalse(remoteCommaGluedLocal.contains("Privado"))

        val contentCommaSplitLocal = sanitizeInlineLocalUris(
            "content://com.android.externalstorage.documents/document/primary%3APrivado%2Fa.pkg,/storage/emulated/0/Privado/b.pkg",
            fallback,
        )
        assertEquals("a.pkg,b.pkg", contentCommaSplitLocal)
        for (secret in listOf("content://", "/storage/", "Privado", "%2F")) {
            assertFalse("Não pode vazar '$secret' em: $contentCommaSplitLocal", contentCommaSplitLocal.contains(secret))
        }

        // Separação limpa de content:// seguido de URL remota, console remoto, parênteses e múltiplos content:// com vírgulas.
        assertEquals(
            "a.pkg, https://example.org/data/x.pkg",
            sanitizeInlineLocalUris(
                "content://com.android.externalstorage.documents/document/primary%3APrivado%2Fa.pkg, https://example.org/data/x.pkg",
                fallback,
            ),
        )
        assertEquals(
            "a.pkg,https://example.org/data/x.pkg",
            sanitizeInlineLocalUris(
                "content://com.android.externalstorage.documents/document/primary%3APrivado%2Fa.pkg,https://example.org/data/x.pkg",
                fallback,
            ),
        )
        assertEquals(
            "a.pkg,/dev_hdd0/game/BLES00001/PARAM.SFO",
            sanitizeInlineLocalUris(
                "content://com.android.externalstorage.documents/document/primary%3APrivado%2Fa.pkg,/dev_hdd0/game/BLES00001/PARAM.SFO",
                fallback,
            ),
        )
        assertEquals(
            "(b.pkg)",
            sanitizeInlineLocalUris(
                "(content://com.android.externalstorage.documents/document/primary%3AJoao,Jose%2FPrivado%2Fb.pkg)",
                fallback,
            ),
        )
        assertEquals(
            "a.pkg,b.pkg",
            sanitizeInlineLocalUris(
                "content://com.android.externalstorage.documents/document/primary%3AJoao,Jose%2FPrivado%2Fa.pkg,content://com.android.externalstorage.documents/document/primary%3AMaria,Pedro%2FPrivado%2Fb.pkg",
                fallback,
            ),
        )
        assertEquals(
            "De a.pkg,$fallback",
            sanitizeInlineLocalUris(
                "De content://com.android.externalstorage.documents/document/primary%3APrivado%2Fa.pkg,João's  Fotos/Privado/b.pkg",
                fallback,
            ),
        )
        assertEquals(
            "De /dev_hdd0/game/Meu Jogo, Parte 2/data/PARAM.SFO, a.pkg",
            sanitizeInlineLocalUris(
                "De /dev_hdd0/game/Meu Jogo, Parte 2/data/PARAM.SFO, /sdcard/Privado/a.pkg",
                fallback,
            ),
        )
    }

    @Test
    fun wave8bContentQuoteRelativeCommaMixedUriAndVersionFolderMatchSpec() {
        val fallback = "Arquivo selecionado"

        // Astra QA-3 R8 Caso 1 (MÉDIO): aspas simples internas após vírgula em URI content:// nunca truncam antes do nome final.
        val contentCommaQuotedUri =
            "content://com.android.externalstorage.documents/document/primary%3AJoao,'Jose'%2FPrivado%2Fb.pkg"
        assertEquals("b.pkg", sanitizeSelectedFileLabel(contentCommaQuotedUri, fallback))
        val sanitizedCommaQuoted = sanitizeInlineLocalUris(contentCommaQuotedUri, fallback)
        assertEquals("b.pkg", sanitizedCommaQuoted)
        for (secret in listOf("content://", "primary", "Joao", "Jose", "Privado", "%2F", "%2f")) {
            assertFalse("Não pode vazar '$secret' em: $sanitizedCommaQuoted", sanitizedCommaQuoted.contains(secret))
        }
        assertEquals(
            "Erro em 'b.pkg' hoje",
            sanitizeInlineLocalUris("Erro em '$contentCommaQuotedUri' hoje", fallback),
        )

        // Astra QA-3 R8 Caso 2 (MÉDIO): múltiplos espaços + vírgula interna em caminho relativo após vírgula.
        val relativeMultiSpaceInternalComma = sanitizeInlineLocalUris(
            "De /sdcard/a.pkg,João's  Fotos, Família/Privado/b.pkg",
            fallback,
        )
        assertEquals("De a.pkg,$fallback", relativeMultiSpaceInternalComma)
        for (secret in listOf("/sdcard/", "João", "Fotos", "Família", "Privado", "b.pkg")) {
            assertFalse(
                "Não pode vazar '$secret' em: $relativeMultiSpaceInternalComma",
                relativeMultiSpaceInternalComma.contains(secret),
            )
        }

        // Astra QA-3 R8 Caso 3 (BAIXO): URI content:// codificada (%3A/%2F) seguida de vírgula e caminho relativo com '/' bruto.
        val mixedEncodedContentAndRawRelative = sanitizeInlineLocalUris(
            "De content://com.android.externalstorage.documents/document/primary%3APrivado%2Fa.pkg,João's/Privado/b.pkg",
            fallback,
        )
        assertEquals("De a.pkg,$fallback", mixedEncodedContentAndRawRelative)
        for (secret in listOf("content://", "primary", "Privado", "João", "b.pkg")) {
            assertFalse(
                "Não pode vazar '$secret' em: $mixedEncodedContentAndRawRelative",
                mixedEncodedContentAndRawRelative.contains(secret),
            )
        }

        // Astra QA-3 R8 Caso 4 (BAIXO): pasta remota de console com versão numérica (2.0) antes de vírgula permanece intacta.
        assertEquals(
            "Erro (/dev_hdd0/game/Meu Jogo 2.0, Parte 2/data/PARAM.SFO).",
            sanitizeInlineLocalUris("Erro (/dev_hdd0/game/Meu Jogo 2.0, Parte 2/data/PARAM.SFO).", fallback),
        )

        // Casos de sanidade adicionais exigidos:
        val encodedZipFolderComma = sanitizeInlineLocalUris(
            "content://com.android.externalstorage.documents/document/primary%3Afoo.zip,bar%2FPrivado%2Fb.pkg",
            fallback,
        )
        assertEquals("b.pkg", encodedZipFolderComma)
        for (secret in listOf("content://", "primary", "foo.zip", "bar", "Privado", "%2F")) {
            assertFalse("Não pode vazar '$secret' em: $encodedZipFolderComma", encodedZipFolderComma.contains(secret))
        }

        assertEquals(
            "Erro em a.pkg, b.pkg, $fallback",
            enforceFailClosedLocalUriSanitization("Erro em a.pkg, b.pkg, Privado/segredo.bin", fallback),
        )
        assertEquals(
            "Erro em a.pkg, b.pkg, $fallback",
            sanitizeInlineLocalUris("Erro em /sdcard/a.pkg, b.pkg, Privado/segredo.bin", fallback),
        )
        assertEquals(
            "Erro em a.pkg, b.pkg, $fallback",
            sanitizeInlineLocalUris("Erro em /sdcard/a.pkg, /sdcard/b.pkg, Privado/segredo.bin", fallback),
        )

        assertEquals(
            "Erro (/dev_hdd0/game/v1.40, Edição Especial/data/PARAM.SFO).",
            sanitizeInlineLocalUris("Erro (/dev_hdd0/game/v1.40, Edição Especial/data/PARAM.SFO).", fallback),
        )
        assertEquals(
            "Erro (/dev_hdd0/game/v2.001, Edição Especial/data/PARAM.SFO).",
            sanitizeInlineLocalUris("Erro (/dev_hdd0/game/v2.001, Edição Especial/data/PARAM.SFO).", fallback),
        )

        assertEquals(
            "De game.001, game.002",
            sanitizeInlineLocalUris("De /sdcard/game.001, /sdcard/game.002", fallback),
        )
        assertEquals(
            "De game.001,game.002",
            sanitizeInlineLocalUris("De /sdcard/game.001,/sdcard/game.002", fallback),
        )
    }

    @Test
    fun wave9StandaloneRelativePathsBenignUiSlashesAndProtectedRemotesMatchSpec() {
        val fallback = "Arquivo selecionado"

        // Astra QA-3 R9 (M9-R1): caminhos relativos locais sem raiz absoluta/esquema passam pela API pública sanitizeInlineLocalUris.
        val mixedStandaloneList = sanitizeInlineLocalUris("Erro em a.pkg, b.pkg, Privado/segredo.bin", fallback)
        assertEquals("Erro em a.pkg, b.pkg, Arquivo selecionado", mixedStandaloneList)
        assertFalse(mixedStandaloneList.contains("Privado"))
        assertFalse(mixedStandaloneList.contains("segredo.bin"))

        val proseBeforeStandalone = sanitizeInlineLocalUris("Erro Privado/segredo.bin", fallback)
        assertEquals("Erro Arquivo selecionado", proseBeforeStandalone)
        assertFalse(proseBeforeStandalone.contains("Privado"))
        assertFalse(proseBeforeStandalone.contains("segredo.bin"))

        val multiWordCommaStandalone = sanitizeInlineLocalUris(
            "Erro em a.pkg, João's  Fotos, Família/Privado/b.pkg",
            fallback,
        )
        assertEquals("Erro em a.pkg, Arquivo selecionado", multiWordCommaStandalone)
        for (secret in listOf("João", "Fotos", "Família", "Privado", "b.pkg")) {
            assertFalse("Não pode vazar '$secret' em: $multiWordCommaStandalone", multiWordCommaStandalone.contains(secret))
        }

        val multiItemMultiWordStandalone = sanitizeInlineLocalUris(
            "Erro em a.pkg, b.pkg, João's  Fotos, Família/Privado/b.pkg",
            fallback,
        )
        assertEquals("Erro em a.pkg, b.pkg, Arquivo selecionado", multiItemMultiWordStandalone)
        for (secret in listOf("João", "Fotos", "Família", "Privado")) {
            assertFalse(
                "Não pode vazar '$secret' em: $multiItemMultiWordStandalone",
                multiItemMultiWordStandalone.contains(secret),
            )
        }

        assertEquals(
            "Arquivo selecionado",
            sanitizeInlineLocalUris("Pasta\\segredo.bin", fallback),
        )
        assertEquals(
            "Arquivo selecionado",
            sanitizeInlineLocalUris("Privado/Subpasta/item", fallback),
        )
        assertEquals(
            "Arquivo selecionado",
            sanitizeInlineLocalUris("backup/PARAM.SFO", fallback),
        )

        // Preservação integral de strings benignas de interface com barras, datas, razões, taxas e extensões.
        val benignUi =
            "PS3/PS2 · ZIP/7Z · HTTP/HTTPS · Arquivo/URL · Ativo/Inativo · 24/03/2026 · 10/20 · 50 MB/s · .zip/.7z"
        assertEquals(benignUi, sanitizeInlineLocalUris(benignUi, fallback))
        val benignProseExtra = "sim/não · I/O · 2026/03/24"
        assertEquals(benignProseExtra, sanitizeInlineLocalUris(benignProseExtra, fallback))

        // Preservação integral de caminhos remotos de console e URLs sem nenhuma raiz local.
        assertEquals(
            "Erro (/dev_hdd0/game/Meu Jogo 2.0, Parte 2/data/PARAM.SFO).",
            sanitizeInlineLocalUris("Erro (/dev_hdd0/game/Meu Jogo 2.0, Parte 2/data/PARAM.SFO).", fallback),
        )
        assertEquals(
            "URL:https://example.org/O'Brien/data/a.pkg",
            sanitizeInlineLocalUris("URL:https://example.org/O'Brien/data/a.pkg", fallback),
        )
        assertEquals(
            "Destino:/dev_ps2disc/PS2_GAME/data/SYSTEM.CNF",
            sanitizeInlineLocalUris("Destino:/dev_ps2disc/PS2_GAME/data/SYSTEM.CNF", fallback),
        )
        assertEquals(
            "Erro (/dev_hdd0/game/Meu Jogo 2.0, Parte 2/USRDIR/PARAM.SFO).",
            sanitizeInlineLocalUris("Erro (/dev_hdd0/game/Meu Jogo 2.0, Parte 2/USRDIR/PARAM.SFO).", fallback),
        )
        assertEquals(
            "URL:https://example.org/O'Brien/releases/a.pkg",
            sanitizeInlineLocalUris("URL:https://example.org/O'Brien/releases/a.pkg", fallback),
        )
        assertEquals(
            "Destino:/dev_ps2disc/PS2_GAME/USRDIR/SYSTEM.CNF",
            sanitizeInlineLocalUris("Destino:/dev_ps2disc/PS2_GAME/USRDIR/SYSTEM.CNF", fallback),
        )
    }
}
