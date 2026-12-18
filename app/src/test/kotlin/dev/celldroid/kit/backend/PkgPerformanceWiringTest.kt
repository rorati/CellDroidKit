package dev.celldroid.kit.backend

import android.content.ContextWrapper
import dev.celldroid.core.service.CpuTopology
import dev.celldroid.core.service.DirectBufferPool
import dev.celldroid.core.service.HardwareSnapshot
import dev.celldroid.core.service.HardwareStateProvider
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.core.service.ThermalLevel
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.PkgPackRequest
import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random

class PkgPerformanceWiringTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: InMemoryPkgPreferencesStore
    private lateinit var repo: RealPkgWorkspaceRepository

    private val highEndHardware = HardwareSnapshot(
        topology = CpuTopology(
            totalCores = 8,
            performanceCores = 4,
            efficiencyCores = 4,
            maxFrequencyKhz = 2_400_000L,
        ),
        availableMemoryBytes = 4L shl 30,
        totalMemoryBytes = 8L shl 30,
        isLowRamDevice = false,
        thermalLevel = ThermalLevel.NOMINAL,
        isPowerSaveMode = false,
        isNativeEngine = true,
        hasHwAes = true,
        hasHwSha1 = true,
    )

    @Before
    fun setUp() {
        store = InMemoryPkgPreferencesStore()
        val coordinator = PkgTaskCoordinator(scope, store)
        repo = RealPkgWorkspaceRepository(
            preferencesStore = store,
            storageAccessManager = StorageAccessManager(ContextWrapper(null)),
            cryptoProvider = PkgCryptoProvider(),
            taskCoordinator = coordinator,
            hardwareStateProvider = HardwareStateProvider { highEndHardware },
        )
    }

    @After
    fun tearDown() {
        DirectBufferPool.maxPooledBytes = DirectBufferPool.DEFAULT_MAX_POOLED_BYTES
        DirectBufferPool.clear()
        scope.cancel()
    }

    private fun largeWorkloadDraftDir(): File {
        val dir = tmp.newFolder("perf_large_src")
        val doc = SfoDocument(
            listOf(
                SfoEntry.string("TITLE", "Performance Wired App", 128),
                SfoEntry.string("TITLE_ID", "PERF00001", 16),
                SfoEntry.string("CATEGORY", "HG", 4),
                SfoEntry.string("APP_VER", "01.00", 8),
                SfoEntry.string("CONTENT_ID", "UP0001-PERF00001_00-0000000000000001", 48),
            ),
        )
        File(dir, "PARAM.SFO").writeBytes(SfoWriter.write(doc))
        File(dir, "USRDIR").mkdirs()
        // Sparse 64 MB file exits TINY_FAST in previewPack without allocating 64 MB of real payload.
        RandomAccessFile(File(dir, "USRDIR/big.dat"), "rw").use { it.setLength(64L shl 20) }
        return dir
    }

    private fun compactBuildableDir(): File {
        val dir = tmp.newFolder("perf_build_src")
        val doc = SfoDocument(
            listOf(
                SfoEntry.string("TITLE", "Performance Build", 128),
                SfoEntry.string("TITLE_ID", "PERF00002", 16),
                SfoEntry.string("CATEGORY", "HG", 4),
                SfoEntry.string("APP_VER", "01.00", 8),
                SfoEntry.string("CONTENT_ID", "UP0001-PERF00002_00-0000000000000001", 48),
            ),
        )
        File(dir, "PARAM.SFO").writeBytes(SfoWriter.write(doc))
        File(dir, "USRDIR").mkdirs()
        File(dir, "USRDIR/EBOOT.BIN").writeBytes(Random(7).nextBytes(64_000))
        return dir
    }

    @Test
    fun performancePoliciesAndThreadCeilingDriveNonTrivialExecutionProfile() = runBlocking {
        val dir = largeWorkloadDraftDir()
        val draft = repo.loadFolderDraft(dir)

        store.updatePreferences {
            it.copy(performancePolicy = PkgPerformancePolicy.MAX_SPEED, nativeThreads = 8)
        }
        val (_, maxProfile) = repo.previewPack(
            draft = draft,
            profile = PkgPackProfile.STANDARD_APP,
            mode = PkgOutputMode.FINALIZED_HAN,
            outputDir = tmp.root.absolutePath,
            splitFat32 = false,
        )
        assertNotNull(maxProfile)
        assertEquals(PkgPerformancePolicy.MAX_SPEED, maxProfile!!.policy)

        store.updatePreferences {
            it.copy(performancePolicy = PkgPerformancePolicy.MAX_SPEED, nativeThreads = 2)
        }
        val (_, cappedProfile) = repo.previewPack(
            draft = draft,
            profile = PkgPackProfile.STANDARD_APP,
            mode = PkgOutputMode.FINALIZED_HAN,
            outputDir = tmp.root.absolutePath,
            splitFat32 = false,
        )
        assertNotNull(cappedProfile)
        assertTrue(
            "Expected threadCeiling=2 to strictly reduce cryptoThreads (${cappedProfile!!.cryptoThreads} < ${maxProfile.cryptoThreads})",
            cappedProfile.cryptoThreads <= 2 && cappedProfile.cryptoThreads < maxProfile.cryptoThreads,
        )

        store.updatePreferences {
            it.copy(performancePolicy = PkgPerformancePolicy.BALANCED, nativeThreads = 6)
        }
        val (_, balancedProfile) = repo.previewPack(
            draft = draft,
            profile = PkgPackProfile.STANDARD_APP,
            mode = PkgOutputMode.FINALIZED_HAN,
            outputDir = tmp.root.absolutePath,
            splitFat32 = false,
        )
        assertEquals(PkgPerformancePolicy.BALANCED, balancedProfile!!.policy)

        store.updatePreferences {
            it.copy(performancePolicy = PkgPerformancePolicy.AUTO, nativeThreads = 6)
        }
        val (_, autoProfile) = repo.previewPack(
            draft = draft,
            profile = PkgPackProfile.STANDARD_APP,
            mode = PkgOutputMode.FINALIZED_HAN,
            outputDir = tmp.root.absolutePath,
            splitFat32 = false,
        )
        assertEquals(PkgPerformancePolicy.AUTO, autoProfile!!.policy)

        store.updatePreferences {
            it.copy(performancePolicy = PkgPerformancePolicy.ECO, nativeThreads = 2)
        }
        val (_, ecoProfile) = repo.previewPack(
            draft = draft,
            profile = PkgPackProfile.STANDARD_APP,
            mode = PkgOutputMode.FINALIZED_HAN,
            outputDir = tmp.root.absolutePath,
            splitFat32 = false,
        )
        assertNotNull(ecoProfile)
        assertEquals(PkgPerformancePolicy.ECO, ecoProfile!!.policy)
        assertTrue(ecoProfile.cryptoThreads <= 2)
        assertTrue(
            "Expected ECO directMemoryBytes (${ecoProfile.directMemoryBytes}) < MAX_SPEED (${maxProfile.directMemoryBytes})",
            ecoProfile.directMemoryBytes < maxProfile.directMemoryBytes,
        )
    }

    @Test
    fun packResignAndFat32ApplyClampedDirectMemoryBudgetFromSelectedPolicy() = runBlocking {
        val dir = compactBuildableDir()
        val outMax = File(tmp.root, "max.pkg")
        store.updatePreferences {
            it.copy(performancePolicy = PkgPerformancePolicy.MAX_SPEED, nativeThreads = 8)
        }
        repo.packFolder(
            sourceDir = dir,
            outputFile = outMax,
            request = PkgPackRequest(contentId = "UP0001-PERF00002_00-0000000000000001"),
        )
        assertEquals(PkgPerformancePolicy.MAX_SPEED, repo.activeExecutionProfile.value?.policy)
        val maxPoolAfterPack = DirectBufferPool.maxPooledBytes

        val resigned = File(tmp.root, "resigned.pkg")
        store.updatePreferences {
            it.copy(performancePolicy = PkgPerformancePolicy.BALANCED, nativeThreads = 4)
        }
        repo.resignPackage(outMax, resigned, PkgOutputMode.FINALIZED_HAN)
        assertEquals(PkgPerformancePolicy.BALANCED, repo.activeExecutionProfile.value?.policy)

        val largeInput = tmp.newFile("fat_budget_input.pkg").apply {
            writeBytes(Random(9).nextBytes(260_000))
        }
        store.updatePreferences {
            it.copy(performancePolicy = PkgPerformancePolicy.ECO, nativeThreads = 2)
        }
        val parts = repo.splitFat32(
            source = largeInput,
            outputBase = File(tmp.root, "split_out.pkg"),
            maxPartBytes = 100_000L,
            deleteSourceAfter = false,
        )
        assertTrue(parts.size >= 3)
        val ecoPoolAfterFat32 = DirectBufferPool.maxPooledBytes
        val expectedEcoClamped = highEndHardware
            .directMemoryBudgetBytes(PkgPerformancePolicy.ECO)
            .coerceIn(2L shl 20, DirectBufferPool.DEFAULT_MAX_POOLED_BYTES)
        assertTrue(
            "Expected ECO FAT32 pool ($ecoPoolAfterFat32) < MAX_SPEED pack pool ($maxPoolAfterPack)",
            ecoPoolAfterFat32 < maxPoolAfterPack,
        )
        assertEquals(expectedEcoClamped, ecoPoolAfterFat32)

        val joinedOut = File(tmp.root, "rejoined.pkg")
        repo.joinFat32(parts.first(), joinedOut)
        assertEquals(expectedEcoClamped, DirectBufferPool.maxPooledBytes)
    }
}
