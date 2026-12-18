package dev.celldroid.core

import dev.celldroid.core.bench.*
import dev.celldroid.core.service.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PkgDeviceBenchmarkTest {
    @get:Rule val tmp = TemporaryFolder()
    private val local by lazy { tmp.newFolder("interno") }
    private val external by lazy { tmp.newFolder("externo") }
    private val source by lazy {
        val input = tmp.newFolder("projeto")
        File(input, "dev_hdd0").mkdir()
        File(input, "dev_hdd0/teste.bin").writeBytes(ByteArray(32768) { it.toByte() })
        PkgPacker().pack(input, File(tmp.root, "origem.pkg"),
            PackOptions(contentId = "CUSTOM-BENCHMARK_00-0000000000000000", finalized = false)).outputFiles.single()
    }

    private fun bench(files: List<File> = listOf(source)) = PkgDeviceBenchmark(
        internalWorkDir = local, externalWorkDir = external, realPkgFiles = files, syntheticScaleFactor = 32,
        hardwareStateProvider = HardwareStateProvider {
            JvmHardwareStateProvider.snapshot(it).copy(topology = CpuTopology(4, 2, 2))
        },
    )

    private fun runSuite(mode: BenchmarkSuiteMode): List<BenchmarkCaseResult> {
        val original = source.readBytes()
        val steps = mutableListOf<String>()
        var expected = 0
        val report = bench().run(mode) { completed, total, _, last ->
            expected = total
            if (last != null) steps += last.id
            assertEquals(steps.size, completed)
        }
        assertArrayEquals(original, source.readBytes())
        assertClean()
        assertEquals(expected, steps.distinct().size)
        assertEquals(steps, report.results.map { it.id })
        assertTrue(report.recommendations.isNotEmpty())
        assertEquals(report, Json.decodeFromString<BenchmarkReport>(Json.encodeToString(report)))
        report.results.forEach {
            assertNull(it.id, it.error)
            assertTrue(it.id, it.bytesProcessed > 0 && it.throughputMbPerSec > 0)
            if (it.operation != "UNPACK") assertEquals(it.id, true, it.verifiedValid)
        }
        return report.results
    }

    private fun assertClean() {
        assertTrue(local.listFiles()!!.isEmpty())
        assertTrue(external.listFiles()!!.isEmpty())
    }

    @Test fun quick() {
        val rows = runSuite(BenchmarkSuiteMode.QUICK)
        assertEquals(listOf("VERIFY", "UNPACK", "REPACK", "PACK", "PACK", "UNPACK"), rows.map { it.operation })
        assertTrue(rows.all { it.storageKind == "internal" })
    }

    @Test fun full() {
        val rows = runSuite(BenchmarkSuiteMode.FULL)
        assertEquals(26, rows.size)
        assertEquals(2, rows.count { it.operation == "REPACK" })
        assertEquals(1, rows.count { it.operation == "RESIGN" })
        assertEquals(7, rows.count { it.storageKind == "external" })
        val policies = rows.filter { it.category.startsWith("policy-") }
        assertEquals(8, policies.size)
        policies.forEach { assertEquals(it.id, 0L, it.pooledDirectBytesBefore) }
    }

    @Test fun sweep() {
        val rows = runSuite(BenchmarkSuiteMode.SWEEP)
        assertEquals(6, rows.count { it.category == "threads" })
        assertEquals(2, rows.count { it.category == "jvm" })
        for (storage in BenchmarkStorageKind.entries) for (op in listOf("PACK", "UNPACK")) {
            val io = rows.filter { it.category == "io" && it.storageKind == storage.id && it.operation == op }
            assertEquals(listOf(1, 2, 4, 6, 8), io.map { it.smallIoThreads })
        }
        for (op in listOf("PACK", "UNPACK", "VERIFY")) {
            val chunks = rows.filter { it.category == "chunk" && it.operation == op }
            if (op == "PACK") chunks.forEach { assertEquals(it.id, 0L, it.pooledDirectBytesBefore) }
            assertEquals(listOf(1, 2, 4, 8), chunks.map { it.chunkSizeBytes / 1048576 })
        }
    }

    @Test fun invalidFileDoesNotStopNextCases() {
        val invalid = tmp.newFile("invalido.pkg")
        val rows = bench(listOf(source, invalid)).run(BenchmarkSuiteMode.QUICK).results
        assertTrue(rows.take(3).all { it.error != null })
        assertTrue(rows.drop(3).all { it.error == null })
        assertTrue(invalid.isFile)
        assertClean()
    }

    @Test fun samplesOnlyMeasuredOperationsAndPreservesExistingFiles() {
        val preserved = File(local, "fora.pkg").apply { writeText("preservar") }
        var sample = 0L
        val report = PkgDeviceBenchmark(
            internalWorkDir = local, syntheticScaleFactor = 32,
            sampler = BenchmarkSystemSampler {
                sample++
                BenchmarkSample(sample * 50, sample * 1024, 240, 30f + sample, ThermalLevel.NOMINAL, 500, 1024)
            },
        ).run(BenchmarkSuiteMode.QUICK)
        assertEquals(6L, sample)
        assertEquals("preservar", preserved.readText())
        assertEquals(listOf(preserved), local.listFiles()!!.toList())
        report.results.forEach {
            assertEquals(50L, it.cpuTimeMs)
            assertEquals(1024L, it.rssAfterKb - it.rssBeforeKb)
            assertEquals(it.bytesProcessed * 20.0 / 1048576, it.cpuEfficiencyMbPerCpuSec, 1e-6)
            assertEquals(1f, it.batteryTempAfterC!! - it.batteryTempBeforeC!!, 0f)
        }
    }

    @Test fun cancellationCleansIntermediateFiles() {
        val token = AtomicCancellationToken()
        assertThrows(TaskCancelledException::class.java) {
            bench().run(BenchmarkSuiteMode.QUICK, token) { _, _, _, last ->
                if (last?.operation == "UNPACK") token.cancel()
            }
        }
        assertClean()
    }
}
