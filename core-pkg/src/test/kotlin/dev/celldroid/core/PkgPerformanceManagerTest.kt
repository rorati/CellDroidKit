package dev.celldroid.core

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.FolderValidator
import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.service.CpuTopology
import dev.celldroid.core.service.DirectBufferPool
import dev.celldroid.core.service.HardwareSnapshot
import dev.celldroid.core.service.HardwareStateProvider
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgOperationKind
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.service.PkgPatcher
import dev.celldroid.core.service.PkgPerformanceGovernor
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.core.service.PkgResigner
import dev.celldroid.core.service.PkgRuntimeMemory
import dev.celldroid.core.service.PkgUnpacker
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.PkgWorkloadClass
import dev.celldroid.core.service.PkgWorkloadStats
import dev.celldroid.core.service.ThermalLevel
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import kotlin.random.Random

class PkgPerformanceManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun cleanBufferPool() {
        PkgRuntimeMemory.releaseIdleBuffers()
        DirectBufferPool.maxPooledBytes = DirectBufferPool.DEFAULT_MAX_POOLED_BYTES
    }

    private class FakeEngine(
        override val isNative: Boolean = true,
        override val hasHardwareAes: Boolean = true,
        override val hasHardwareSha1: Boolean = true,
        override val configuredThreads: Int = 8,
    ) : PkgCryptoEngine by JvmPkgCryptoEngine() {
        override val engineName: String = if (isNative) "Nativo (Fake)" else "JVM"
        override val hardwareAcceleration: String? = if (hasHardwareAes) "ARMv8 AES+SHA1" else null
        override fun withThreads(threads: Int): PkgCryptoEngine =
            FakeEngine(isNative, hasHardwareAes, hasHardwareSha1, threads)
    }

    private fun bigLittleHardware(
        thermal: ThermalLevel = ThermalLevel.NOMINAL,
        availMb: Long = 4096L,
        lowRam: Boolean = false,
        powerSave: Boolean = false,
    ): HardwareSnapshot = HardwareSnapshot(
        topology = CpuTopology(totalCores = 8, performanceCores = 2, efficiencyCores = 6, maxFrequencyKhz = 2_400_000L),
        availableMemoryBytes = availMb * 1024L * 1024L,
        totalMemoryBytes = 8192L * 1024L * 1024L,
        isLowRamDevice = lowRam,
        thermalLevel = thermal,
        isPowerSaveMode = powerSave,
        isNativeEngine = true,
        hasHwAes = true,
        hasHwSha1 = true,
    )

    private val sharedSmallFiles = PkgWorkloadStats(
        PkgOperationKind.UNPACK, 48L shl 20, 2000, 2000, 65536, true, isSharedStorage = true,
    )

    @Test
    fun process32LimitsBuffersAndSharedExtractionEvenWithPlentyOfRam() {
        val hw = bigLittleHardware().copy(is64BitProcess = false)
        val engine = FakeEngine()
        val provider = HardwareStateProvider { hw }
        val governor = PkgPerformanceGovernor(hardwareProvider = provider)
        assertEquals(8L shl 20, hw.directMemoryBudgetBytes(PkgPerformancePolicy.AUTO))
        assertEquals(4L shl 20, hw.directMemoryBudgetBytes(PkgPerformancePolicy.ECO))
        for (limited in listOf(hw.copy(isLowRamDevice = true), hw.copy(availableMemoryBytes = 511L shl 20),
            hw.copy(thermalLevel = ThermalLevel.SEVERE))) {
            assertEquals(4L shl 20, limited.directMemoryBudgetBytes(PkgPerformancePolicy.AUTO))
        }
        val first = governor.plan(sharedSmallFiles, engine)
        assertEquals(1, first.smallIoThreads)
        governor.recordObservation(first, sharedSmallFiles.totalBytes, 1_000_000_000)
        assertEquals(2, governor.plan(sharedSmallFiles, engine).smallIoThreads)
        governor.policy = PkgPerformancePolicy.MAX_SPEED
        assertEquals(2, governor.plan(sharedSmallFiles, engine).smallIoThreads)
        val large = PkgWorkloadStats.forStreaming(PkgOperationKind.PACK, 96L shl 20, 1, true)
        for (size in listOf(null, 8 shl 20)) {
            val g = PkgPerformanceGovernor(hardwareProvider = provider, explicitChunkSize = size)
            repeat(2) {
                val profile = g.plan(large, engine)
                assertTrue(profile.chunkSize <= (2 shl 20))
                assertTrue(profile.directMemoryBytes <= (8L shl 20))
                g.recordObservation(profile, large.totalBytes, 1_000_000_000)
            }
        }
    }

    @Test
    fun portableCryptoSharesTwoOrFourCoresAndRespectsMemoryPressure() {
        val engine = FakeEngine(hasHardwareAes = false, hasHardwareSha1 = false)
        val large = PkgWorkloadStats.forStreaming(PkgOperationKind.PACK, 96L shl 20, 1, true)
        for (cores in listOf(2, 4)) {
            var hw = bigLittleHardware().copy(
                topology = CpuTopology(cores, cores, 0, 1_400_000L),
                totalMemoryBytes = (if (cores == 2) 2L else 3L) shl 30,
                availableMemoryBytes = 768L shl 20, hasHwAes = false, hasHwSha1 = false,
            )
            val governor = PkgPerformanceGovernor(hardwareProvider = HardwareStateProvider { hw })
            for ((free, budget) in listOf(255L to 4L, 767L to 8L, 768L to 12L)) {
                assertEquals(budget shl 20, hw.copy(availableMemoryBytes = free shl 20)
                    .directMemoryBudgetBytes(PkgPerformancePolicy.AUTO))
            }
            assertEquals(cores, governor.plan(large, engine).cryptoThreads)
            val first = governor.plan(sharedSmallFiles, engine)
            assertEquals(1, first.smallIoThreads)
            governor.recordObservation(first, sharedSmallFiles.totalBytes, 1_000_000_000)
            val next = governor.plan(sharedSmallFiles, engine)
            assertEquals(cores / 2, next.smallIoThreads)
            assertTrue(next.cryptoThreads + next.smallIoThreads <= cores)
            val local = governor.plan(sharedSmallFiles.copy(isSharedStorage = false), engine)
            assertTrue(local.cryptoThreads + local.smallIoThreads <= cores)
            hw = hw.copy(isLowRamDevice = true)
            assertEquals(1, governor.plan(sharedSmallFiles, engine).smallIoThreads)
            assertEquals(4L shl 20, hw.directMemoryBudgetBytes(PkgPerformancePolicy.AUTO))
            for (level in listOf(ThermalLevel.SEVERE, ThermalLevel.CRITICAL)) {
                hw = hw.copy(isLowRamDevice = false, thermalLevel = level)
                val throttled = governor.adaptForRuntime(next, engine)
                assertEquals(1, throttled.smallIoThreads)
                assertEquals(1, throttled.cryptoThreads)
                assertTrue(governor.plan(large, engine).cryptoThreads <= 2)
                if (level == ThermalLevel.CRITICAL) assertTrue(governor.plan(large, engine).directMemoryBytes <= (4L shl 20))
            }
        }
    }

    @Test
    fun sixGiBDeviceKeepsFullBudgetAndRestoresFastestSharedStorageProfile() {
        val hw = bigLittleHardware(availMb = 1450).copy(totalMemoryBytes = 6L shl 30)
        for (free in listOf(1280L, 1450L, 1535L, 1620L)) {
            assertEquals(32L shl 20, hw.copy(availableMemoryBytes = free shl 20)
                .directMemoryBudgetBytes(PkgPerformancePolicy.AUTO))
        }
        assertEquals(16L shl 20, hw.copy(totalMemoryBytes = 4L shl 30).directMemoryBudgetBytes(PkgPerformancePolicy.AUTO))
        val engine = FakeEngine()
        fun governor() = PkgPerformanceGovernor(hardwareProvider = HardwareStateProvider { hw })
        for ((duration, expected) in listOf(24_000_000_000L to 2, 9_000_000_000L to 4)) {
            val g = governor()
            val first = g.plan(sharedSmallFiles, engine)
            assertEquals(2, first.smallIoThreads)
            g.recordObservation(first, sharedSmallFiles.totalBytes, 14_500_000_000L)
            val second = g.plan(sharedSmallFiles, engine)
            assertEquals(4, second.smallIoThreads)
            g.recordObservation(second, sharedSmallFiles.totalBytes, duration)
            val restored = governor()
            restored.importTelemetryJson(g.exportTelemetryJson())
            assertEquals(expected, restored.plan(sharedSmallFiles, engine).smallIoThreads)
            restored.policy = PkgPerformancePolicy.MAX_SPEED
            assertEquals(4, restored.plan(sharedSmallFiles, engine).smallIoThreads)
        }
    }

    @Test
    fun telemetryRestoresBothCandidatesAndRejectsInvalidSnapshotsAtomically() {
        val engine = FakeEngine()
        fun governor() = PkgPerformanceGovernor(hardwareProvider = HardwareStateProvider { bigLittleHardware() })
        val stats = PkgWorkloadStats.forStreaming(PkgOperationKind.VERIFY, 64L shl 20, 5, true, isSharedStorage = true)
        val original = governor()
        original.recordObservation(original.plan(stats, engine), stats.totalBytes, 2_000_000_000)
        val restored = governor()
        restored.importTelemetryJson(original.exportTelemetryJson())
        assertEquals(1, restored.preview(stats, engine).candidateId)
        assertEquals(null, restored.lastProfile)
        restored.recordObservation(restored.plan(stats, engine), stats.totalBytes, 1_000_000_000)
        val snapshot = restored.exportTelemetryJson()
        original.importTelemetryJson(snapshot)
        assertEquals(2L, original.telemetrySamples)
        assertEquals(1, original.plan(stats, engine).candidateId)
        val invalid = listOf(
            "", "{", "{}",
            snapshot.replace("version\":1", "version\":2"),
            snapshot.replace("samples\":1", "samples\":-1"),
            snapshot.replace("candidate\":1", "candidate\":0"),
        )
        for (bad in invalid) {
            original.importTelemetryJson(bad)
            assertEquals(snapshot, original.exportTelemetryJson())
        }
        original.resetTelemetry()
        assertEquals(0L, original.telemetrySamples)
        assertEquals(0, original.plan(stats, engine).candidateId)
    }

    @Test
    fun detectsHomogeneousAndHeterogeneousTopologies() {
        val bigLittle = CpuTopology.fromFrequencies(
            8,
            listOf(2_000_000L, 2_000_000L, 2_000_000L, 2_000_000L, 2_000_000L, 2_000_000L, 2_400_000L, 2_400_000L),
        )
        assertTrue(bigLittle.isHeterogeneous)
        assertEquals(2, bigLittle.performanceCores)
        assertEquals(6, bigLittle.efficiencyCores)
        assertEquals(2_400_000L, bigLittle.maxFrequencyKhz)

        val homogeneous = CpuTopology.fromFrequencies(4, listOf(2_200_000L, 2_200_000L, 2_250_000L, 2_200_000L))
        assertFalse(homogeneous.isHeterogeneous)
        assertEquals(4, homogeneous.performanceCores)
        assertEquals(0, homogeneous.efficiencyCores)
    }

    @Test
    fun classifiesWorkloadsAccurately() {
        val tiny = PkgWorkloadStats(PkgOperationKind.PACK, totalBytes = 512L * 1024, fileCount = 5, smallFileCount = 5, maxFileBytes = 256L * 1024, finalized = false)
        assertEquals(PkgWorkloadClass.TINY_FAST, tiny.classify())

        val manySmall = PkgWorkloadStats(PkgOperationKind.PACK, totalBytes = 40L * 1024 * 1024, fileCount = 1200, smallFileCount = 1150, maxFileBytes = 512L * 1024, finalized = true)
        assertEquals(PkgWorkloadClass.MANY_SMALL_FILES, manySmall.classify())

        val largeSeq = PkgWorkloadStats(PkgOperationKind.PACK, totalBytes = 120L * 1024 * 1024, fileCount = 4, smallFileCount = 2, maxFileBytes = 118L * 1024 * 1024, finalized = true)
        assertEquals(PkgWorkloadClass.SEQUENTIAL_LARGE, largeSeq.classify())

        val verifyBig = PkgWorkloadStats.forStreaming(PkgOperationKind.VERIFY, totalBytes = 90L * 1024 * 1024, fileCount = 300, finalized = true)
        assertEquals(PkgWorkloadClass.SEQUENTIAL_LARGE, verifyBig.classify())

        val mixed = PkgWorkloadStats(PkgOperationKind.UNPACK, totalBytes = 25L * 1024 * 1024, fileCount = 25, smallFileCount = 12, maxFileBytes = 5L * 1024 * 1024, finalized = false)
        assertEquals(PkgWorkloadClass.MIXED, mixed.classify())
    }

    @Test
    fun selectsProfilesAccordingToPolicyRamTopologyAndThermalState() {
        var currentHw = bigLittleHardware(thermal = ThermalLevel.NOMINAL, availMb = 4096L)
        val governor = PkgPerformanceGovernor(
            policy = PkgPerformancePolicy.AUTO,
            hardwareProvider = HardwareStateProvider { currentHw },
        )
        val engine = FakeEngine()
        val largeStats = PkgWorkloadStats(PkgOperationKind.PACK, totalBytes = 96L * 1024 * 1024, fileCount = 4, smallFileCount = 2, maxFileBytes = 90L * 1024 * 1024, finalized = true)
        val smallStats = PkgWorkloadStats(PkgOperationKind.PACK, totalBytes = 48L * 1024 * 1024, fileCount = 800, smallFileCount = 790, maxFileBytes = 128L * 1024, finalized = false)

        // 1) AUTO com arquivo grande sequencial + RAM folgada escolhe 8 MB × 4 e 4 threads em HW AES.
        val seqAuto = governor.plan(largeStats, engine)
        assertEquals(8 * 1024 * 1024, seqAuto.chunkSize)
        assertEquals(4, seqAuto.bufferCount)
        assertEquals(4, seqAuto.cryptoThreads)
        assertEquals(0, seqAuto.smallIoThreads)

        // 2) MAX_SPEED libera os 8 núcleos.
        governor.policy = PkgPerformancePolicy.MAX_SPEED
        val seqMax = governor.plan(largeStats, engine)
        assertEquals(8, seqMax.cryptoThreads)
        assertEquals(8 * 1024 * 1024, seqMax.chunkSize)

        // 3) MANY_SMALL_FILES habilita E/S paralela (min=4) e evita oversubscription.
        governor.policy = PkgPerformancePolicy.AUTO
        val manyProfile = governor.plan(smallStats, engine)
        assertEquals(PkgWorkloadClass.MANY_SMALL_FILES, manyProfile.workloadClass)
        assertTrue(manyProfile.smallIoThreads >= 4)
        assertEquals(4, manyProfile.parallelSmallIoMin)
        assertEquals(512 * 1024, manyProfile.smallFileMaxBytes)

        // 4) Pouca RAM / aparelho low-ram limita buffers a <= 4-8 MB.
        currentHw = bigLittleHardware(availMb = 200L, lowRam = true)
        val lowRamProfile = governor.plan(largeStats, engine)
        assertTrue("Orçamento de RAM baixa excedido: ${lowRamProfile.directMemoryBytes}", lowRamProfile.directMemoryBytes <= 4L * 1024 * 1024)

        // 5) Adaptação térmica em tempo real (NOMINAL -> SEVERE -> CRITICAL).
        currentHw = bigLittleHardware(thermal = ThermalLevel.NOMINAL, availMb = 4096L)
        governor.policy = PkgPerformancePolicy.MAX_SPEED
        val hotStart = governor.plan(largeStats, engine)
        assertEquals(8, hotStart.cryptoThreads)

        currentHw = bigLittleHardware(thermal = ThermalLevel.SEVERE, availMb = 4096L)
        val throttled = governor.adaptForRuntime(hotStart, engine)
        assertTrue(throttled.cryptoThreads < hotStart.cryptoThreads)
        assertEquals(ThermalLevel.SEVERE, throttled.thermalLevel)

        currentHw = bigLittleHardware(thermal = ThermalLevel.CRITICAL, availMb = 4096L)
        val critical = governor.adaptForRuntime(throttled, engine)
        assertTrue(critical.cryptoThreads <= 2)
        assertEquals(ThermalLevel.CRITICAL, critical.thermalLevel)

        // 6) ECO reduz threads e buffers e desliga pré-alocação agressiva.
        currentHw = bigLittleHardware(thermal = ThermalLevel.NOMINAL, availMb = 4096L)
        governor.policy = PkgPerformancePolicy.ECO
        val eco = governor.plan(largeStats, engine)
        assertTrue(eco.cryptoThreads <= 2)
        assertTrue(eco.directMemoryBytes <= 8L * 1024 * 1024)
        assertFalse(eco.usePreallocation)
    }

    @Test
    fun sharedStorageSerializesOnlyExtractionEvenAfterProfilingAndThermalChanges() {
        for (path in listOf("/storage/emulated/0/a", "/sdcard", "/mnt/user/0/a", "\\storage\\self\\primary\\a")) {
            assertTrue(path, PkgWorkloadStats.isSharedStoragePath(File(path)))
        }
        for (path in listOf("/data/user/0/a", "/sdcard2/a", "/storage/emulated2/a", "/sdcard/../data/a")) {
            assertFalse(path, PkgWorkloadStats.isSharedStoragePath(File(path)))
        }
        val engine = FakeEngine()
        var hw = bigLittleHardware()
        val provider = HardwareStateProvider { hw }
        val governor = PkgPerformanceGovernor(hardwareProvider = provider)
        val unpack = PkgWorkloadStats(
            PkgOperationKind.UNPACK, 48L * 1024 * 1024, 2000, 2000, 65536, false, isSharedStorage = true,
        )
        val primary = governor.plan(unpack, engine)
        assertEquals(2, primary.smallIoThreads)
        governor.recordObservation(primary, unpack.totalBytes, 300_000_000)
        val secondary = governor.plan(unpack, engine)
        assertEquals(1, secondary.candidateId)
        assertEquals(4, secondary.smallIoThreads)
        val internal = governor.plan(unpack.copy(isSharedStorage = false), engine)
        assertEquals(0, internal.candidateId)
        assertEquals(6, internal.smallIoThreads)
        assertEquals(6, governor.plan(unpack.copy(operation = PkgOperationKind.PACK), engine).smallIoThreads)
        hw = bigLittleHardware(thermal = ThermalLevel.SEVERE)
        assertEquals(1, governor.adaptForRuntime(secondary, engine).smallIoThreads)
        for (threads in listOf(1, 2, 4, 6, 8)) {
            val sweep = PkgPerformanceGovernor(
                policy = PkgPerformancePolicy.MAX_SPEED, hardwareProvider = provider, ioThreadOverride = threads,
            )
            val profile = sweep.plan(unpack, engine)
            assertEquals(threads, profile.smallIoThreads)
            assertEquals(threads, sweep.adaptForRuntime(profile, engine).smallIoThreads)
        }
    }

    @Test
    fun sequentialCandidatesMatchOperationAndCipher() {
        val engine = FakeEngine()
        val mb = 1024 * 1024
        fun checkCandidates(
            op: PkgOperationKind,
            size: Int,
            primary: Pair<Int, Int>,
            alternate: Pair<Int, Int>,
            finalized: Boolean = true,
        ) {
            val governor = PkgPerformanceGovernor(hardwareProvider = HardwareStateProvider { bigLittleHardware() })
            val stats = PkgWorkloadStats.forStreaming(op, size.toLong() * mb, 2, finalized)
            for ((index, expected) in listOf(primary, alternate).withIndex()) {
                val p = governor.plan(stats, engine)
                assertEquals(index, p.candidateId)
                assertEquals(expected.first * mb, p.chunkSize)
                assertEquals(expected.second, p.bufferCount)
                assertEquals(
                    when {
                        op != PkgOperationKind.RESIGN && finalized -> if (index == 0) 4 else 7
                        !finalized -> if (index == 0) 6 else 4
                        else -> 6
                    },
                    p.cryptoThreads,
                )
                assertEquals(p, governor.adaptForRuntime(p, engine))
                governor.recordObservation(p, stats.totalBytes, 150_000_000)
            }
        }
        checkCandidates(PkgOperationKind.PACK, 48, 8 to 4, 4 to 4)
        checkCandidates(PkgOperationKind.PATCH, 64, 8 to 4, 4 to 4)
        checkCandidates(PkgOperationKind.PACK, 32, 4 to 4, 4 to 4, finalized = false)
        checkCandidates(PkgOperationKind.UNPACK, 16, 4 to 4, 8 to 4)
        checkCandidates(PkgOperationKind.VERIFY, 4, 2 to 3, 1 to 2)
        checkCandidates(PkgOperationKind.VERIFY, 64, 8 to 3, 4 to 3)
        val governor = PkgPerformanceGovernor(hardwareProvider = HardwareStateProvider { bigLittleHardware() })
        val mixed = governor.plan(PkgWorkloadStats.forStreaming(PkgOperationKind.PACK, 8L * mb, 48, true), engine)
        assertEquals(PkgWorkloadClass.MIXED, mixed.workloadClass)
        assertEquals(2 * mb, mixed.chunkSize)
        assertEquals(3, mixed.bufferCount)
    }

    @Test
    fun planningEcoImmediatelyTrimsIdleBuffersBeforeProfileNotification() {
        val mb = 1024 * 1024
        val engine = FakeEngine()
        val stats = PkgWorkloadStats.forStreaming(PkgOperationKind.PACK, 64L * mb, 1, true)
        val governor = PkgPerformanceGovernor(hardwareProvider = HardwareStateProvider { bigLittleHardware() })
        governor.plan(stats, engine)
        PkgRuntimeMemory.releaseIdleBuffers()
        val retained = List(3) { ByteBuffer.allocateDirect(8 * mb) }
        retained.forEach(DirectBufferPool::release)
        assertEquals(24L * mb, PkgRuntimeMemory.pooledDirectBytes())
        governor.policy = PkgPerformancePolicy.ECO
        governor.onProfileSelected = { assertEquals(8L * mb, PkgRuntimeMemory.pooledDirectBytes()) }
        governor.plan(stats, engine)
        assertEquals(8L * mb, DirectBufferPool.maxPooledBytes)
    }

    @Test
    fun onlineTelemetryExploresAndLocksFastestCandidateWithReevaluation() {
        val hw = bigLittleHardware(thermal = ThermalLevel.NOMINAL, availMb = 4096L)
        val governor = PkgPerformanceGovernor(
            policy = PkgPerformancePolicy.AUTO,
            hardwareProvider = HardwareStateProvider { hw },
        )
        val engine = FakeEngine()
        val stats = PkgWorkloadStats(PkgOperationKind.PACK, totalBytes = 64L * 1024 * 1024, fileCount = 2, smallFileCount = 1, maxFileBytes = 63L * 1024 * 1024, finalized = true)

        // Primeiro plano é candidato 0 (8 MB).
        val p0 = governor.plan(stats, engine)
        assertEquals(0, p0.candidateId)
        governor.recordObservation(p0, 64L * 1024 * 1024, 500_000_000L) // ~128 MB/s

        // Segundo plano explora candidato 1 (4 MB).
        val p1 = governor.plan(stats, engine)
        assertEquals(1, p1.candidateId)
        governor.recordObservation(p1, 64L * 1024 * 1024, 250_000_000L) // ~256 MB/s (vencedor)

        // Agora trava no candidato 1 (mais rápido).
        val chosen = governor.plan(stats, engine)
        assertEquals(1, chosen.candidateId)

        // Se o candidato 1 degrada > 25% abaixo do pico, marca para reavaliar candidato 0.
        governor.recordObservation(p1, 64L * 1024 * 1024, 900_000_000L) // ~71 MB/s
        val reeval = governor.plan(stats, engine)
        assertEquals(0, reeval.candidateId)
    }

    @Test
    fun directBufferPoolEnforcesBudgetAndTrimsOnMemoryPressure() {
        DirectBufferPool.maxPooledBytes = 4L * 1024 * 1024
        val b1 = ByteBuffer.allocateDirect(2 * 1024 * 1024)
        val b2 = ByteBuffer.allocateDirect(2 * 1024 * 1024)
        val b3 = ByteBuffer.allocateDirect(2 * 1024 * 1024)
        DirectBufferPool.release(b1)
        DirectBufferPool.release(b2)
        assertEquals(4L * 1024 * 1024, PkgRuntimeMemory.pooledDirectBytes())

        // Terceiro buffer força evicção para manter teto de 4 MB.
        DirectBufferPool.release(b3)
        assertEquals(4L * 1024 * 1024, PkgRuntimeMemory.pooledDirectBytes())

        PkgRuntimeMemory.trimBuffersTo(2L * 1024 * 1024)
        assertEquals(2L * 1024 * 1024, PkgRuntimeMemory.pooledDirectBytes())

        PkgRuntimeMemory.releaseIdleBuffers()
        assertEquals(0L, PkgRuntimeMemory.pooledDirectBytes())
    }

    @Test
    fun roundTripWithGovernorCoalescedManySmallFilesAndEmptyEntries() {
        val governor = PkgPerformanceGovernor(policy = PkgPerformancePolicy.AUTO)
        val sfoBytes = SfoWriter.write(SfoTemplateFactory.homebrewApp("Teste Adaptativo", "TEST00099"))
        val srcDir = tmp.newFolder("many_small")
        File(srcDir, "PARAM.SFO").writeBytes(sfoBytes)
        val emptyDir = File(srcDir, "USRDIR/vazio")
        emptyDir.mkdirs()
        File(srcDir, "USRDIR/zero.dat").writeBytes(ByteArray(0))

        val expectedContent = HashMap<String, ByteArray>()
        val rng = Random(42)
        for (i in 0 until 120) {
            val data = rng.nextBytes(1024 + (i % 7) * 513)
            val rel = "USRDIR/assets/a_${i.toString().padStart(3, '0')}.bin"
            val f = File(srcDir, rel)
            f.parentFile.mkdirs()
            f.writeBytes(data)
            expectedContent[rel] = data
        }

        val contentId = "UP0001-TEST00099_00-0000000000000099"
        val debugPkg = File(tmp.root, "many_debug.pkg")
        val packRes = PkgPacker(governor = governor).pack(
            srcDir,
            debugPkg,
            PackOptions(contentId = contentId, finalized = false),
        )
        assertNotNull(packRes.executionProfile)
        assertTrue(packRes.executionProfile!!.shortSummary().contains("thread"))

        val hanPkg = File(tmp.root, "many_han.pkg")
        val resignRes = PkgResigner(governor = governor).resign(debugPkg, hanPkg, finalized = true)
        assertNotNull(resignRes.executionProfile)

        val verifyRes = PkgVerifier(governor = governor).verify(hanPkg, verifyHanSignature = true)
        assertTrue(verifyRes.checks.toString(), verifyRes.isValid)
        assertEquals(true, verifyRes.hanSignatureValid)
        assertNotNull(verifyRes.executionProfile)

        val patchedPkg = File(tmp.root, "many_patched.pkg")
        val newZero = byteArrayOf(1, 2, 3, 4, 5)
        val patchRes = PkgPatcher(governor = governor).patch(
            hanPkg,
            patchedPkg,
            replacements = listOf(PkgVirtualEntry.FromBytes("USRDIR/zero.dat", newZero)),
        )
        assertNotNull(patchRes.executionProfile)
        assertTrue(PkgVerifier(governor = governor).verify(patchedPkg, verifyHanSignature = true).isValid)

        val outDir = tmp.newFolder("unpacked_many")
        val unpackRes = PkgUnpacker(governor = governor).unpack(patchedPkg, outDir, writeManifest = false)
        assertNotNull(unpackRes.executionProfile)
        assertTrue(File(outDir, "USRDIR/vazio").isDirectory)
        assertArrayEquals(newZero, File(outDir, "USRDIR/zero.dat").readBytes())
        assertArrayEquals(sfoBytes, File(outDir, "PARAM.SFO").readBytes())
        for ((rel, bytes) in expectedContent) {
            assertArrayEquals("Divergência em $rel", bytes, File(outDir, rel).readBytes())
        }
    }

    @Test
    fun moderateThermalKeepsSixThreadsForDebugXorAndAllowsTelemetryExploration() {
        var currentHw = bigLittleHardware(thermal = ThermalLevel.MODERATE, availMb = 4096L)
        val governor = PkgPerformanceGovernor(
            policy = PkgPerformancePolicy.AUTO,
            hardwareProvider = HardwareStateProvider { currentHw },
        )
        val engine = FakeEngine()
        val mb = 1024L * 1024L

        val dbgPack = PkgWorkloadStats.forStreaming(PkgOperationKind.PACK, 64L * mb, 2, finalized = false)
        val dbgProfile = governor.plan(dbgPack, engine)
        assertEquals(6, dbgProfile.cryptoThreads)
        assertEquals(8 * 1024 * 1024, dbgProfile.chunkSize)

        val resignProfile = governor.plan(PkgWorkloadStats.forStreaming(PkgOperationKind.RESIGN, 64L * mb, 2, finalized = true), engine)
        assertEquals(6, resignProfile.cryptoThreads)

        val ctrStats = PkgWorkloadStats.forStreaming(PkgOperationKind.PACK, 64L * mb, 2, finalized = true)
        val ctrFirst = governor.plan(ctrStats, engine)
        assertEquals(0, ctrFirst.candidateId)
        assertEquals(4, ctrFirst.cryptoThreads)
        governor.recordObservation(ctrFirst, ctrStats.totalBytes, 150_000_000L)
        val ctrSecond = governor.plan(ctrStats, engine)
        assertEquals(1, ctrSecond.candidateId)

        val smallPack = PkgWorkloadStats(PkgOperationKind.PACK, 48L * mb, 800, 800, 128 * 1024, finalized = false)
        assertEquals(6, governor.plan(smallPack, engine).smallIoThreads)

        currentHw = bigLittleHardware(thermal = ThermalLevel.SEVERE, availMb = 4096L)
        val severeCtr = governor.plan(ctrStats, engine)
        assertEquals(0, severeCtr.candidateId)
        assertEquals(2, severeCtr.cryptoThreads)
        val severeDbg = governor.plan(dbgPack, engine)
        assertTrue(severeDbg.cryptoThreads < dbgProfile.cryptoThreads)
    }

    @Test
    fun singlePassFolderScanMatchesStandardAndCustomPathValidation() {
        val sfoBytes = SfoWriter.write(SfoTemplateFactory.homebrewApp("Teste Scan Único", "TEST00077"))

        // 1) Pasta STANDARD
        val stdDir = tmp.newFolder("scan_std")
        File(stdDir, "PARAM.SFO").writeBytes(sfoBytes)
        File(stdDir, "USRDIR/sub").mkdirs()
        File(stdDir, "USRDIR/sub/big.bin").writeBytes(ByteArray(70_000) { (it and 0xff).toByte() })
        File(stdDir, "USRDIR/small.bin").writeBytes(byteArrayOf(9, 8, 7, 6))
        RepackManifest(contentId = "UP0001-TEST00077_00-0000000000000077").writeTo(stdDir)

        val stdOutSingle = File(tmp.root, "std_single.pkg")
        val stdOutCached = File(tmp.root, "std_cached.pkg")
        val stdVal = FolderValidator.validate(stdDir, FolderProfile.STANDARD)
        assertTrue(stdVal.isValid)
        val rSingle = PkgPacker().pack(stdDir, stdOutSingle, PackOptions(validation = null))
        val rCached = PkgPacker().pack(stdDir, stdOutCached, PackOptions(validation = stdVal))
        assertEquals(rCached.itemCount, rSingle.itemCount)
        assertEquals(rCached.totalSize, rSingle.totalSize)
        assertTrue(PkgVerifier().verify(stdOutSingle).isValid)

        val inspectSingle = dev.celldroid.core.service.PkgInspector().inspect(stdOutSingle).items.map { it.path to it.size }
        val inspectCached = dev.celldroid.core.service.PkgInspector().inspect(stdOutCached).items.map { it.path to it.size }
        assertEquals(inspectCached, inspectSingle)

        // 2) Pasta CUSTOM_PATH com arquivo extra fora de dev_hdd0 e .pkgstudio.json
        val customDir = tmp.newFolder("scan_custom")
        File(customDir, "dev_hdd0/game/TEST").mkdirs()
        File(customDir, "dev_hdd0/game/TEST/file.txt").writeText("conteudo-custom")
        File(customDir, "EXTRA.TXT").writeText("fora-de-dev_hdd0")
        RepackManifest(
            contentId = "UP0001-TEST00077_00-0000000000000077",
            isCustomPath = true,
        ).writeTo(customDir)

        val customVal = FolderValidator.validate(customDir, FolderProfile.CUSTOM_PATH)
        assertTrue(customVal.isValid)
        assertTrue(customVal.issues.any { it.path == "EXTRA.TXT" })

        val customSingle = File(tmp.root, "custom_single.pkg")
        val customCached = File(tmp.root, "custom_cached.pkg")
        PkgPacker().pack(customDir, customSingle, PackOptions(validation = null))
        PkgPacker().pack(customDir, customCached, PackOptions(validation = customVal))

        val itemsCustomSingle = dev.celldroid.core.service.PkgInspector().inspect(customSingle).items.map { it.rawName to it.size }
        val itemsCustomCached = dev.celldroid.core.service.PkgInspector().inspect(customCached).items.map { it.rawName to it.size }
        assertEquals(itemsCustomCached, itemsCustomSingle)
        assertFalse(itemsCustomSingle.any {
            it.first.contains("EXTRA.TXT") ||
                it.first.contains(RepackManifest.FILE_NAME) ||
                it.first.contains(RepackManifest.LEGACY_FILE_NAME)
        })

        // 3) Compatibilidade de leitura legada .pkgstudio.json
        val legacyDir = tmp.newFolder("scan_legacy")
        File(legacyDir, "PARAM.SFO").writeBytes(sfoBytes)
        File(legacyDir, "USRDIR").mkdirs()
        File(legacyDir, "USRDIR/data.bin").writeBytes(byteArrayOf(1, 2, 3))
        File(legacyDir, RepackManifest.LEGACY_FILE_NAME).writeText(
            RepackManifest(contentId = "UP0001-TEST00077_00-0000000000000077", isFinalized = true).toJson(),
            Charsets.UTF_8,
        )
        val readLegacy = RepackManifest.readFrom(legacyDir)
        assertNotNull(readLegacy)
        assertEquals(true, readLegacy?.isFinalized)
        val legacyVal = FolderValidator.validate(legacyDir, FolderProfile.STANDARD)
        assertTrue(legacyVal.isValid)
        val legacyPkg = File(tmp.root, "legacy_repack.pkg")
        PkgPacker().pack(legacyDir, legacyPkg)
        val legacyItems = dev.celldroid.core.service.PkgInspector().inspect(legacyPkg).items.map { it.path }
        assertFalse(legacyItems.any { it.contains(RepackManifest.LEGACY_FILE_NAME) })
    }
}
