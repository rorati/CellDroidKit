package dev.celldroid.core

import dev.celldroid.core.PkgTestSupport.CONTENT_ID
import dev.celldroid.core.PkgTestSupport.rnd
import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgBatchItemStatus
import dev.celldroid.core.service.PkgBatchListener
import dev.celldroid.core.service.PkgBatchPackTask
import dev.celldroid.core.service.PkgBatchProcessor
import dev.celldroid.core.service.PkgBatchProgress
import dev.celldroid.core.service.PkgBatchResignTask
import dev.celldroid.core.service.PkgBatchVerifyTask
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.sfo.SfoFiles
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PkgBatchAndTemplatesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun entries(seed: Long) = listOf(
        PkgVirtualEntry.FromBytes("PARAM.SFO", SfoTemplateFactory.homebrewAppBytes("App $seed", "TEST0000$seed")),
        PkgVirtualEntry.FromBytes("USRDIR/dados.bin", rnd(300_000, seed)),
    )

    @Test
    fun batchPackIsolatesFailuresAndAggregatesProgress() {
        val tasks = listOf(
            PkgBatchPackTask(File(tmp.root, "a.pkg"), PackOptions(contentId = CONTENT_ID), entries = entries(1)),
            PkgBatchPackTask(File(tmp.root, "b.pkg"), PackOptions(), entries = entries(2)), // sem Content ID: falha
            PkgBatchPackTask(File(tmp.root, "c.pkg"), PackOptions(contentId = CONTENT_ID, finalized = true), entries = entries(3)),
        )
        val events = ArrayList<PkgBatchProgress>()
        val report = PkgBatchProcessor().batchPack(tasks, listener = PkgBatchListener { events += it })
        assertEquals(listOf(PkgBatchItemStatus.SUCCEEDED, PkgBatchItemStatus.FAILED, PkgBatchItemStatus.SUCCEEDED), report.items.map { it.status })
        assertEquals(2, report.successCount)
        assertEquals(1, report.failureCount)
        assertFalse(report.cancelled)
        assertTrue(report.items[1].error is IllegalArgumentException)
        assertFalse(File(tmp.root, "b.pkg").exists())
        assertEquals(1f, events.last().overallFraction, 0.0001f)
        assertTrue(events.any { it.task != null && it.taskIndex == 2 })

        val stopped = PkgBatchProcessor().batchPack(
            tasks.map { it.copy(outputFile = File(tmp.root, "s-" + it.outputFile.name)) }, stopOnError = true,
        )
        assertEquals(listOf(PkgBatchItemStatus.SUCCEEDED, PkgBatchItemStatus.FAILED, PkgBatchItemStatus.SKIPPED), stopped.items.map { it.status })

        val outputs = report.items.mapNotNull { it.result?.outputFiles?.single() }
        val verify = PkgBatchProcessor().batchVerify(outputs.map { PkgBatchVerifyTask(it) } + PkgBatchVerifyTask(File(tmp.root, "inexistente.pkg")))
        assertEquals(listOf(PkgBatchItemStatus.SUCCEEDED, PkgBatchItemStatus.SUCCEEDED, PkgBatchItemStatus.FAILED), verify.items.map { it.status })

        val resign = PkgBatchProcessor().batchResign(listOf(PkgBatchResignTask(outputs[0], File(tmp.root, "a-han.pkg"), finalized = true)))
        assertTrue(resign.allSucceeded)
    }

    @Test
    fun batchCancellationStopsCurrentAndRemainingTasks() {
        val token = AtomicCancellationToken()
        val tasks = (1..3).map { PkgBatchPackTask(File(tmp.root, "x$it.pkg"), PackOptions(contentId = CONTENT_ID), entries = entries(it.toLong())) }
        val report = PkgBatchProcessor().batchPack(
            tasks,
            listener = PkgBatchListener { p -> if (p.taskIndex == 1 && p.task != null) token.cancel() },
            cancellation = token,
        )
        assertTrue(report.cancelled)
        assertEquals(PkgBatchItemStatus.SUCCEEDED, report.items[0].status)
        assertEquals(PkgBatchItemStatus.CANCELLED, report.items[1].status)
        assertEquals(PkgBatchItemStatus.CANCELLED, report.items[2].status)
        assertTrue(File(tmp.root, "x1.pkg").exists())
        assertFalse(File(tmp.root, "x2.pkg").exists())
        assertFalse(File(tmp.root, "x3.pkg").exists())

        val pre = AtomicCancellationToken().apply { cancel() }
        val none = PkgBatchProcessor().batchPack(tasks, cancellation = pre)
        assertTrue(none.items.all { it.status == PkgBatchItemStatus.CANCELLED })
    }

    @Test
    fun sfoTemplatesAreValidAndRoundTrip() {
        val doc = SfoTemplateFactory.homebrewApp("Meu App", "abcd-1234")
        val parsed = SfoParser.parse(SfoWriter.write(doc))
        assertEquals(doc, parsed)
        assertEquals("Meu App", parsed.title)
        assertEquals("ABCD12340", parsed.titleId)
        assertEquals("HG", parsed.category)
        assertEquals(1, parsed.getInt("BOOTABLE"))
        assertEquals(63, parsed.resolution)
        assertEquals(279, parsed.soundFormat)
        assertEquals("01.00", parsed.appVer)

        val data = SfoParser.parse(SfoWriter.write(SfoTemplateFactory.gameData("Dados", "TEST00002", appVer = "01.05")))
        assertEquals("GD", data.category)
        assertEquals(0, data.getInt("BOOTABLE"))
        assertEquals("01.05", data.appVer)

        assertThrows(IllegalArgumentException::class.java) { SfoTemplateFactory.homebrewApp("", "TEST00001") }
        assertThrows(IllegalArgumentException::class.java) { SfoTemplateFactory.homebrewApp("x", "TEST00001", appVer = "1.0") }
        assertThrows(IllegalArgumentException::class.java) { SfoTemplateFactory.custom(emptyList()) }
    }

    @Test
    fun contentIdGeneratorAlwaysProducesValidIds() {
        val id = ContentIdGenerator.generate("TEST00001")
        assertEquals("UP0001-TEST00001_00-0000000000000000", id)
        assertTrue(ContentIdGenerator.isValid(id))
        assertEquals("TEST00001", ContentIdGenerator.extractTitleId(id))
        assertNull(ContentIdGenerator.extractTitleId("inválido"))
        assertFalse(ContentIdGenerator.isValid(null))

        val custom = ContentIdGenerator.generate("ab-12", label = "Meu tema v2!", servicePrefix = "ep9000", versionCode = "7")
        assertEquals(36, custom.length)
        assertEquals("EP9000-AB1200000_07-MEU_TEMA_V200000", custom)
        assertTrue(ContentIdGenerator.isValid(custom))
        assertEquals("PKGS00001", ContentIdGenerator.sanitizeTitleId("!!!"))
        assertEquals("ABCDEFGHI", ContentIdGenerator.sanitizeTitleId("abcdefghijkl"))
        assertTrue(ContentIdGenerator.isValid(ContentIdGenerator.generate("", label = "x".repeat(40))))
    }

    @Test
    fun sfoAtomicWriteKeepsBackup() {
        val file = File(tmp.root, "PARAM.SFO")
        val first = SfoFiles.writeAtomic(file, SfoTemplateFactory.homebrewApp("Um", "TEST00001"))
        assertNull(first.backupFile)
        val second = SfoFiles.writeAtomic(file, SfoTemplateFactory.homebrewApp("Dois", "TEST00001"))
        assertEquals("Um", SfoFiles.read(second.backupFile!!).title)
        assertEquals("Dois", SfoFiles.read(file).title)
        assertEquals(file.length().toInt(), second.bytesWritten)
        assertFalse(tmp.root.listFiles()!!.any { it.name.endsWith(".tmp") })
    }
}
