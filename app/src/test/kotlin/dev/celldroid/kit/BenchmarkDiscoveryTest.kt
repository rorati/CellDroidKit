package dev.celldroid.kit

import dev.celldroid.kit.bench.BenchmarkFiles
import dev.celldroid.kit.bench.BenchmarkUiState
import dev.celldroid.kit.bench.discoverPackages
import dev.celldroid.core.bench.BenchmarkReport
import dev.celldroid.core.bench.BenchmarkSuiteMode
import dev.celldroid.core.bench.PkgDeviceBenchmark
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BenchmarkDiscoveryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun findsOnlyReadableSinglePackagesOnce() {
        val first = tmp.newFile("um.pkg")
        val second = tmp.newFile("dois.PKG")
        tmp.newFile("parte.pkg.66600")
        tmp.newFolder("pasta.pkg")
        val found = discoverPackages(listOf(tmp.root, File(tmp.root, "."), File(tmp.root, "ausente")))
        assertEquals(listOf(first, second).map { it.canonicalFile }.sorted(), found.sorted())
    }

    @Test fun publishesReadableReportsAndReplacesOnlyStatusOnCancellation() {
        val files = BenchmarkFiles(tmp.root)
        val suite = BenchmarkSuiteMode.QUICK
        val state = BenchmarkUiState(isRunning = true, suite = suite)
        val status = File(tmp.root, "status.json")
        fun readState() = Json.parseToJsonElement(status.readText()).jsonObject.getValue("state").jsonPrimitive.content
        files.writeStatus("running", state)
        assertEquals("running", readState())
        val report = PkgDeviceBenchmark(internalWorkDir = tmp.newFolder("work"), syntheticScaleFactor = 32).run(suite)
        val saved = files.publish(report)
        assertTrue(saved.name.startsWith("report_"))
        files.writeStatus("completed", state.copy(isRunning = false, reportFilePath = saved.absolutePath))
        assertEquals("completed", readState())
        files.writeStatus("cancelled", state.copy(isRunning = false))
        assertEquals("cancelled", readState())
        val data = File(tmp.root, "latest.json").readText()
        assertEquals(saved.readText(), data)
        assertEquals(report, Json.decodeFromString<BenchmarkReport>(data))
        assertTrue(tmp.root.listFiles()!!.none { it.extension == "tmp" })
    }
}
