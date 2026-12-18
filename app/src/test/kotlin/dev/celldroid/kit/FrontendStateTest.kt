package dev.celldroid.kit

import dev.celldroid.kit.data.AndroidHardwareStateProvider
import dev.celldroid.kit.data.FakePkgFrontendRepository
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.SfoValueType
import dev.celldroid.kit.model.ThemeMode
import dev.celldroid.core.crypto.PkgCryptoConstants
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FrontendStateTest {
    @Test
    fun defaultsUseDarkThemeAndDynamicColorEnabled() = runTest {
        val repo = FakePkgFrontendRepository(scope = this, stepDelayMs = 0L, simulationSteps = 3)
        assertEquals(ThemeMode.DARK, repo.preferences.value.themeMode)
        assertTrue(repo.preferences.value.dynamicColor)
        assertFalse(repo.storagePermission.value.isReady)

        repo.grantDemoAllFilesAccess()
        assertTrue(repo.storagePermission.value.isReady)
    }

    @Test
    fun inspectorSelectionAndIntegrityVerificationWork() = runTest {
        val repo = FakePkgFrontendRepository(scope = this, stepDelayMs = 10L, simulationSteps = 4)
        val firstPkg = repo.packages.value.first()
        repo.selectPackage(firstPkg.id)
        repo.selectAllFilesInCurrentPackage()
        assertTrue(repo.selectedTreePaths.value.isNotEmpty())
        assertTrue(repo.selectedTreePaths.value.none { path ->
            firstPkg.entries.first { it.path == path }.isDirectory
        })

        repo.verifyCurrentPackageIntegrity()
        assertEquals(PkgIntegrityState.CHECKING, repo.integrityStates.value[firstPkg.id])
        advanceUntilIdle()
        assertEquals(PkgIntegrityState.VALID, repo.integrityStates.value[firstPkg.id])
        assertEquals(PkgTaskState.COMPLETED, repo.taskHistory.value.first().state)
    }

    @Test
    fun packAndCancelTaskCleanUpActiveStateAndRecordHistory() = runTest {
        val repo = FakePkgFrontendRepository(scope = this, stepDelayMs = 100L, simulationSteps = 5)
        repo.startSimulatedPack(
            sourceFolder = "/storage/emulated/0/Download/projeto",
            outputFileName = "teste_han.pkg",
            contentId = ContentIdValidator.suggestContentId("HOME00001", PkgPackProfile.STANDARD_APP),
            profile = PkgPackProfile.STANDARD_APP,
            outputMode = PkgOutputMode.FINALIZED_HAN,
            splitFat32 = true,
        )

        assertNotNull(repo.activeTask.value)
        advanceTimeBy(150L)
        assertNotNull(repo.activeTask.value)

        repo.cancelActiveTask()
        assertNull(repo.activeTask.value)
        assertEquals(PkgTaskState.CANCELLED, repo.taskHistory.value.first().state)
    }

    @Test
    fun sfoEditingAndFat32SimulationUpdateStateCorrectly() = runTest {
        val repo = FakePkgFrontendRepository(scope = this, stepDelayMs = 0L, simulationSteps = 2)
        repo.updateSfoField("TITLE", "Novo Título Editado")
        repo.addCustomSfoField("ATTRIBUTE", "32", SfoValueType.INT32)
        assertEquals("Novo Título Editado", repo.sfoFields.value.first { it.key == "TITLE" }.value)
        assertTrue(repo.sfoFields.value.any { it.key == "ATTRIBUTE" && !it.isGuided })

        val notice = repo.saveSfoChanges()
        assertTrue(notice.contains(".bak"))
        assertEquals(notice, repo.sfoSavedNotice.value)

        repo.startSimulatedFat32Operation(
            isSplit = true,
            inputPath = "/storage/emulated/0/Download/grande.pkg",
            partSizeBytes = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
        )
        advanceUntilIdle()
        assertTrue(repo.taskHistory.value.first().outputPath.endsWith(".66600"))
    }

    @Test
    fun selectProcessAbiMatchesProcessBitnessAndFallbacks() {
        assertEquals(
            "arm64-v8a",
            AndroidHardwareStateProvider.selectProcessAbi(true, arrayOf("arm64-v8a"), arrayOf("armeabi-v7a")),
        )
        assertEquals(
            "armeabi-v7a",
            AndroidHardwareStateProvider.selectProcessAbi(false, arrayOf("arm64-v8a"), arrayOf("armeabi-v7a")),
        )
        assertEquals(
            "arm64-v8a",
            AndroidHardwareStateProvider.selectProcessAbi(true, emptyArray(), emptyArray()),
        )
        assertEquals(
            "armeabi-v7a",
            AndroidHardwareStateProvider.selectProcessAbi(false, null, null),
        )
    }
}
