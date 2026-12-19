package dev.celldroid.kit.backend

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import dev.celldroid.kit.data.DataStorePkgPreferencesStore
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.data.PkgHistoryCodec
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.model.AppLanguage
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ColorPalettePreset
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.ThemeMode
import dev.celldroid.kit.model.defaultNativeThreads
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.core.service.TaskStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferencesStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun telemetryPersistsIndependentlyOfTaskHistoryAndPreferences() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val disk = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "test.preferences_pb") }
            val persistent = DataStorePkgPreferencesStore(disk, scope)
            for (store in listOf(InMemoryPkgPreferencesStore(), persistent)) {
                assertNull(store.readTelemetryJson())
                val json = """{"version":1,"observations":[]}"""
                store.saveTelemetryJson(json)
                store.updatePreferences { it.copy(dynamicColor = false) }
                store.clearTaskHistory()
                val reader = if (store === persistent) DataStorePkgPreferencesStore(disk, scope) else store
                assertEquals(json, reader.readTelemetryJson())
                reader.saveTelemetryJson(null)
                assertNull(store.readTelemetryJson())
            }
        } finally {
            scope.cancel()
        }
    }

    private fun task(i: Int, state: PkgTaskState = PkgTaskState.COMPLETED) = PkgTaskUi(
        id = "task-$i",
        title = "Tarefa $i",
        detail = "Detalhe ação ç $i",
        stage = TaskStage.PACKING,
        state = state,
        bytesProcessed = i * 1000L,
        totalBytes = 100_000L,
        speedMbPerSec = 1.5f,
        outputPath = "/saida/$i.pkg",
        startedAtMillis = 1_000L + i,
        durationMillis = 4_200L + i,
    )

    @Test
    fun historyCodecRoundTripsDurationAndDefaultsLegacyEntriesToZero() {
        val encoded = PkgHistoryCodec.encodeHistory(listOf(task(1)))
        val decoded = PkgHistoryCodec.decodeHistory(encoded).single()
        assertEquals(4_201L, decoded.durationMillis)

        val legacyJson = """[{"id":"old","title":"Legacy","detail":"a.pkg","stage":"PACKING","state":"COMPLETED","bytesProcessed":10,"totalBytes":10}]"""
        val legacyDecoded = PkgHistoryCodec.decodeHistory(legacyJson).single()
        assertEquals(0L, legacyDecoded.durationMillis)
    }

    @Test
    fun defaultPreferences() {
        val store = InMemoryPkgPreferencesStore()
        val prefs = store.preferences.value
        assertEquals(AppPreferences(), prefs)
        assertEquals(ThemeMode.DARK, prefs.themeMode)
        assertEquals(PkgPerformancePolicy.AUTO, prefs.performancePolicy)
        assertTrue(prefs.backupSfoOnSave)
        assertTrue(prefs.saveRepackManifest)
        assertEquals(defaultNativeThreads(), prefs.nativeThreads)
        assertTrue(prefs.nativeThreads in 2..16)
        assertNull(store.safTreeUri.value)
        assertTrue(store.recentPackagePaths.value.isEmpty())
        assertTrue(store.recentIsoPaths.value.isEmpty())
        assertTrue(store.taskHistory.value.isEmpty())
    }

    @Test
    fun updatePreferencesAndSanitizeThreads() = runBlocking {
        val store = InMemoryPkgPreferencesStore()
        store.updatePreferences {
            it.copy(
                themeMode = ThemeMode.LIGHT,
                nativeThreads = 99,
                performancePolicy = PkgPerformancePolicy.MAX_SPEED,
                backupSfoOnSave = false,
            )
        }
        val p = store.preferences.value
        assertEquals(ThemeMode.LIGHT, p.themeMode)
        assertEquals(16, p.nativeThreads)
        assertEquals(PkgPerformancePolicy.MAX_SPEED, p.performancePolicy)
        assertEquals(false, p.backupSfoOnSave)
        assertEquals("", p.consoleHost)
        assertEquals(4299, p.lanLoaderPort)
        assertEquals(18194, p.lanLogPort)

        store.updatePreferences {
            it.copy(consoleHost = "  192.168.1.40  ", lanLoaderPort = 99999, lanLogPort = 0)
        }
        val lan = store.preferences.value
        assertEquals("192.168.1.40", lan.consoleHost)
        assertEquals(4299, lan.lanLoaderPort)
        assertEquals(18194, lan.lanLogPort)
        store.setSafTreeUri("content://arvore")
        assertEquals("content://arvore", store.safTreeUri.value)
        store.setSafTreeUri(null)
        assertNull(store.safTreeUri.value)
    }

    @Test
    fun recentPackagesLimitedTo15WithoutDuplicates() = runBlocking {
        val store = InMemoryPkgPreferencesStore()
        repeat(20) { store.recordRecentPackage("/pkgs/p$it.pkg") }
        store.recordRecentPackage("/pkgs/p10.pkg")
        store.recordRecentPackage("  ")
        val recent = store.recentPackagePaths.value
        assertEquals(PkgPreferencesStore.MAX_RECENT_PACKAGES, recent.size)
        assertEquals("/pkgs/p10.pkg", recent.first())
        assertEquals("/pkgs/p19.pkg", recent[1])
        assertEquals(recent.size, recent.toSet().size)
        assertTrue("/pkgs/p0.pkg" !in recent)
        store.removeRecentPackage("/pkgs/p10.pkg")
        assertEquals("/pkgs/p19.pkg", store.recentPackagePaths.value.first())
    }

    @Test
    fun recentIsosLimitedTo15PersistAndStayIndependentFromPackages() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val disk = PreferenceDataStoreFactory.create(scope = scope) {
                File(tmp.root, "recent_isos.preferences_pb")
            }
            val persistent = DataStorePkgPreferencesStore(disk, scope)
            for (store in listOf(InMemoryPkgPreferencesStore(), persistent)) {
                store.recordRecentPackage("/pkgs/keep.pkg")
                repeat(20) { store.addRecentIsoPath("/isos/disc$it.iso") }
                store.addRecentIsoPath("  /isos/disc10.iso  ")
                store.addRecentIsoPath("   ")

                val reader = if (store === persistent) DataStorePkgPreferencesStore(disk, scope) else store
                val recent = withTimeout(2_000L) {
                    reader.recentIsoPaths.first { it.firstOrNull() == "/isos/disc10.iso" }
                }
                assertEquals(PkgPreferencesStore.MAX_RECENT_ISOS, recent.size)
                assertEquals("/isos/disc10.iso", recent.first())
                assertEquals("/isos/disc19.iso", recent[1])
                assertEquals(recent.size, recent.toSet().size)
                assertTrue("/isos/disc0.iso" !in recent)

                store.removeRecentIsoPath("/isos/disc10.iso")
                val afterRemove = withTimeout(2_000L) {
                    reader.recentIsoPaths.first { it.firstOrNull() == "/isos/disc19.iso" }
                }
                assertEquals(PkgPreferencesStore.MAX_RECENT_ISOS - 1, afterRemove.size)
                assertEquals("/isos/disc19.iso", afterRemove.first())

                store.clearRecentIsoPaths()
                val afterClear = withTimeout(2_000L) {
                    reader.recentIsoPaths.first { it.isEmpty() }
                }
                assertTrue(afterClear.isEmpty())

                val pkgs = withTimeout(2_000L) {
                    reader.recentPackagePaths.first { it.contains("/pkgs/keep.pkg") }
                }
                assertEquals(listOf("/pkgs/keep.pkg"), pkgs)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun taskHistoryLimitedTo30AndSerializedAsJson() = runBlocking {
        val store = InMemoryPkgPreferencesStore()
        repeat(35) { store.recordTaskHistory(task(it, if (it % 3 == 0) PkgTaskState.FAILED else PkgTaskState.COMPLETED)) }
        val history = store.taskHistory.value
        assertEquals(PkgPreferencesStore.MAX_TASK_HISTORY, history.size)
        assertEquals("task-34", history.first().id)
        assertEquals("task-5", history.last().id)
        assertEquals(task(34), history.first())

        val json = store.lastHistoryJson
        assertTrue(json.trim().startsWith("["))
        assertTrue(json.contains("\"state\":\"COMPLETED\""))
        val decoded = PkgHistoryCodec.decodeHistory(json)
        assertEquals(history, decoded)

        store.clearTaskHistory()
        assertTrue(store.taskHistory.value.isEmpty())
    }

    @Test
    fun codecToleratesInvalidJson() {
        assertTrue(PkgHistoryCodec.decodeHistory("não é json").isEmpty())
        assertTrue(PkgHistoryCodec.decodeHistory(null).isEmpty())
        assertEquals(listOf("a", "b"), PkgHistoryCodec.decodeStrings(PkgHistoryCodec.encodeStrings(listOf("a", "b"))))
    }

    @Test
    fun ioFailureFallsBackToDefaultsForAllReaders() = runBlocking {
        val disk = object : DataStore<Preferences> {
            override val data = flow<Preferences> { throw IOException("Falha de leitura") }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                error("Somente leitura")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = DataStorePkgPreferencesStore(disk, scope)
            assertNull(store.readTelemetryJson())
            assertEquals(AppPreferences(), store.preferences.value)
            assertNull(store.safTreeUri.value)
            assertTrue(store.recentPackagePaths.value.isEmpty())
            assertTrue(store.recentIsoPaths.value.isEmpty())
            assertTrue(store.taskHistory.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hubPaletteUpdateNotificationLanguageAndConsolePreferencesPersist() = runBlocking {
        val defaults = AppPreferences()
        assertEquals(ColorPalettePreset.CONSOLE, defaults.colorPalette)
        assertEquals(AppLanguage.SYSTEM, defaults.appLanguage)
        assertEquals("/storage/emulated/0/CellDroidKit", defaults.defaultOutputDir)
        assertEquals(80, defaults.consolePort)
        assertFalse(defaults.onboardingCompleted)
        assertFalse(defaults.showWmanShortcut)
        assertTrue(defaults.autoCheckAppUpdates)
        assertTrue(defaults.completionNotificationsEnabled)
        assertFalse(defaults.silentCompletionNotifications)
        assertFalse(defaults.pureBlack)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val disk = PreferenceDataStoreFactory.create(scope = scope) {
                File(tmp.root, "hub_prefs.preferences_pb")
            }
            val persistent = DataStorePkgPreferencesStore(disk, scope)
            for (store in listOf(InMemoryPkgPreferencesStore(), persistent)) {
                store.updatePreferences {
                    it.copy(
                        colorPalette = ColorPalettePreset.TEAL,
                        appLanguage = AppLanguage.EN_US,
                        defaultOutputDir = "/storage/emulated/0/Download/CellDroidKit",
                        consoleHost = "http://192.168.1.44:8080/",
                        consolePort = 8080,
                        onboardingCompleted = true,
                        showWmanShortcut = true,
                        autoCheckAppUpdates = false,
                        completionNotificationsEnabled = false,
                        silentCompletionNotifications = true,
                        pureBlack = true,
                    )
                }
                val reader = if (store === persistent) DataStorePkgPreferencesStore(disk, scope) else store
                val updated = withTimeout(2_000L) {
                    reader.preferences.first { it.colorPalette == ColorPalettePreset.TEAL }
                }
                assertEquals(ColorPalettePreset.TEAL, updated.colorPalette)
                assertEquals(AppLanguage.EN_US, updated.appLanguage)
                assertEquals("/storage/emulated/0/CellDroidKit", updated.defaultOutputDir)
                assertEquals("192.168.1.44", updated.consoleHost)
                assertEquals(8080, updated.consolePort)
                assertTrue(updated.onboardingCompleted)
                assertTrue(updated.showWmanShortcut)
                assertFalse(updated.autoCheckAppUpdates)
                assertFalse(updated.completionNotificationsEnabled)
                assertTrue(updated.silentCompletionNotifications)
                assertTrue(updated.pureBlack)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun multiConsoleUpsertActiveSwitchRemovalAndLegacyMigrationWork() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val disk = PreferenceDataStoreFactory.create(scope = scope) {
                File(tmp.root, "multi_console_prefs.preferences_pb")
            }
            val persistent = DataStorePkgPreferencesStore(disk, scope)
            for (store in listOf(InMemoryPkgPreferencesStore(), persistent)) {
                val c1 = ConsoleProfile(id = "c1", name = "Sala", host = "http://192.168.1.10:80/", port = 80, isActive = true)
                val c2 = ConsoleProfile(id = "c2", name = "Quarto", host = "192.168.1.20", port = 8080, isActive = true)

                store.upsertConsole(c1)
                store.upsertConsole(c2)
                val reader = if (store === persistent) DataStorePkgPreferencesStore(disk, scope) else store
                val afterUpsert = withTimeout(2_000L) {
                    reader.preferences.first { it.consoles.size == 2 }
                }
                assertEquals("c2", afterUpsert.activeConsoleId)
                assertEquals("192.168.1.20", afterUpsert.activeConsole?.host)
                assertEquals(8080, afterUpsert.activeConsole?.port)
                assertEquals("192.168.1.10", afterUpsert.consoles.first { it.id == "c1" }.host)
                assertFalse(afterUpsert.consoles.first { it.id == "c1" }.isActive)

                store.setActiveConsole("c1")
                val afterSelect = withTimeout(2_000L) {
                    reader.preferences.first { it.activeConsoleId == "c1" }
                }
                assertEquals("192.168.1.10", afterSelect.consoleHost)
                assertEquals(80, afterSelect.consolePort)
                assertTrue(afterSelect.consoles.first { it.id == "c1" }.isActive)

                store.removeConsole("c1")
                val afterRemoveOne = withTimeout(2_000L) {
                    reader.preferences.first { it.consoles.size == 1 }
                }
                assertEquals("c2", afterRemoveOne.activeConsoleId)
                assertEquals("192.168.1.20", afterRemoveOne.activeConsole?.host)

                store.removeConsole("c2")
                val afterRemoveAll = withTimeout(2_000L) {
                    reader.preferences.first { it.consoles.isEmpty() }
                }
                assertNull(afterRemoveAll.activeConsole)
                assertNull(afterRemoveAll.activeConsoleId)
                assertEquals("", afterRemoveAll.consoleHost)

                store.updatePreferences {
                    it.copy(
                        consoles = emptyList(),
                        activeConsoleId = null,
                        consoleHost = "192.168.1.77",
                        consolePort = 8088,
                    )
                }
                val migrated = withTimeout(2_000L) {
                    reader.preferences.first { it.consoles.isNotEmpty() }
                }
                assertEquals("192.168.1.77", migrated.activeConsole?.host)
                assertEquals(8088, migrated.activeConsole?.port)

                val loadedDirectly = reader.awaitLoadedPreferences()
                assertEquals("192.168.1.77", loadedDirectly.activeConsole?.host)
                assertEquals(8088, loadedDirectly.activeConsole?.port)
            }
        } finally {
            scope.cancel()
        }
    }
}
