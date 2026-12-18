package dev.celldroid.pkgkit

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.MergeOptions
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgBatchItemStatus
import dev.celldroid.core.service.PkgBatchPackTask
import dev.celldroid.core.service.PkgBatchVerifyTask
import dev.celldroid.core.service.PkgDiff
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.sfo.SfoWriter
import java.io.File
import java.util.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PkgKitTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** Motor JVM explícito: os testes de unidade não dependem da biblioteca nativa. */
    private val kit = PkgKit(PkgKitConfig(threads = 2), Dispatchers.IO) { JvmPkgCryptoEngine() }

    private fun rnd(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }

    private fun file(name: String, bytes: ByteArray) = File(tmp.root, name).apply { writeBytes(bytes) }

    @Test
    fun engineInfoFallsBackToJvm() {
        val info = kit.engineInfo()
        assertFalse(info.isNative)
        assertTrue(info.displayLabel.isNotBlank())
        assertEquals(1, info.threads)
        assertFalse(PkgKit(PkgKitConfig(preferNativeCrypto = false)).engineInfo().isNative)
        // Fábrica padrão: sem a biblioteca no host, cai de forma transparente no motor JVM.
        assertTrue(PkgKit().engineInfo().engineName.isNotBlank())
    }

    @Test
    fun standardHomebrewPresetGeneratesSfoAndContentId() = runBlocking {
        val icon = file("icon.png", rnd(2000, 1))
        val preset = PkgKitPreset.StandardHomebrew(
            title = "Meu Utilitário",
            titleId = "util-0001",
            icon0 = icon,
            extraFiles = listOf(PkgVirtualEntry.FromBytes("USRDIR/EBOOT.BIN", rnd(5000, 2))),
        )
        val plan = kit.planPreset(preset)
        assertTrue(plan.issues.toString(), plan.isValid)
        val out = File(tmp.root, "app.pkg")
        val stages = ArrayList<TaskStage>()
        val result = kit.packPreset(preset, out) { stages += it.stage }
        assertEquals(plan.estimatedTotalSize, out.length())
        assertEquals(FolderProfile.STANDARD, result.profile)
        assertTrue(TaskStage.FINALIZING in stages)

        val ins = kit.inspect(out)
        assertEquals("UP0001-UTIL00010_00-0000000000000000", ins.header.contentId)
        assertEquals("Meu Utilitário", ins.sfo!!.title)
        assertEquals("UTIL00010", ins.sfo!!.titleId)
        assertArrayEquals(icon.readBytes(), ins.icon0)
        assertTrue(kit.verify(out).isValid)
        assertNotNull(kit.lastExecutionProfile())
    }

    @Test
    fun themeAndCustomPresetsInstallUnderInternalDrive() = runBlocking {
        val theme = file("visual.p3t", rnd(100_000, 3))
        val themeOut = File(tmp.root, "tema.pkg")
        kit.packPreset(PkgKitPreset.ThemeInstaller(listOf(theme), mode = PkgKitMode.FINALIZED_HAN), themeOut)
        val report = kit.verify(themeOut)
        assertTrue(report.checks.toString(), report.isValid)
        assertEquals(true, report.hanSignatureValid)
        val dest = tmp.newFolder("tema")
        kit.unpack(themeOut, dest, writeManifest = false)
        assertArrayEquals(theme.readBytes(), File(dest, "dev_hdd0/theme/visual.p3t").readBytes())

        val cfg = "x=1".toByteArray()
        val customOut = File(tmp.root, "custom.pkg")
        val res = kit.packPreset(
            PkgKitPreset.CustomHddPath(listOf(PkgVirtualEntry.FromBytes("dev_hdd0/tmp/kit/config.txt", cfg))),
            customOut,
        )
        assertEquals(FolderProfile.CUSTOM_PATH, res.profile)
        assertEquals(PkgKitPreset.DEFAULT_CUSTOM_CONTENT_ID, kit.inspect(customOut).header.contentId)
        assertTrue(kit.inspect(customOut).isCustomPath)
    }

    @Test
    fun folderRepackPatchAndDiff() = runBlocking {
        val folder = tmp.newFolder("pasta")
        File(folder, "PARAM.SFO").writeBytes(SfoWriter.write(kit.createHomebrewSfo("Pasta", "TEST00001")))
        File(folder, "USRDIR").mkdirs()
        File(folder, "USRDIR/dados.bin").writeBytes(rnd(400_000, 4))
        val contentId = kit.generateContentId("TEST00001", label = "kit")
        assertTrue(kit.validateContentId(contentId))
        val pkg = File(tmp.root, "pasta.pkg")
        kit.packPreset(PkgKitPreset.FolderRepack(folder, contentIdOverride = contentId), pkg)

        val patched = File(tmp.root, "patch.pkg")
        val newSfo = SfoWriter.write(kit.createHomebrewSfo("Pasta Atualizada", "TEST00001", appVer = "01.01"))
        kit.patchPackage(pkg, patched, replacements = listOf(PkgVirtualEntry.FromBytes("PARAM.SFO", newSfo)), mode = PkgKitMode.FINALIZED_HAN)
        assertTrue(kit.verify(patched).isValid)
        val diff = kit.diff(pkg, patched)
        assertTrue(diff.hasDifferences)
        assertTrue(diff.headerChanges.any { it.field == PkgDiff.FIELD_MODE })
        assertEquals(setOf("APP_VER", "TITLE"), diff.sfoChanges.modified.map { it.field }.toSet())

        val han = File(tmp.root, "han.pkg")
        assertTrue(kit.resign(pkg, han, PkgKitMode.FINALIZED_HAN).header.isRetail)
        val parts = kit.splitFat32(han, File(tmp.root, "partes.pkg"), maxPartBytes = 150_000)
        assertTrue(parts.size >= 3)
        val joined = kit.joinFat32(parts, File(tmp.root, "junto.pkg"))
        assertArrayEquals(han.readBytes(), joined.readBytes())
    }

    @Test
    fun flowEmitsProgressThenCompletedOrFailed() = runBlocking {
        val entries = listOf(
            PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(kit.createHomebrewSfo("Flow", "TEST00001"))),
            PkgVirtualEntry.FromBytes("USRDIR/a.bin", rnd(3 * 1024 * 1024, 5)),
        )
        val ok = kit.packEntriesFlow(entries, File(tmp.root, "flow.pkg"), PackOptions(contentId = kit.generateContentId("TEST00001"))).toList()
        assertTrue(ok.first() is PkgKitEvent.Progress)
        val done = ok.last()
        assertTrue(done is PkgKitEvent.Completed)
        assertEquals(File(tmp.root, "flow.pkg").length(), (done as PkgKitEvent.Completed).result.totalSize)

        val failed = kit.packEntriesFlow(entries, File(tmp.root, "falha.pkg")).toList().last()
        assertTrue(failed is PkgKitEvent.Failed)
        assertTrue((failed as PkgKitEvent.Failed).error is IllegalArgumentException)
    }

    @Test
    fun coroutineCancellationRemovesPartialOutput() = runBlocking {
        val big = file("grande.bin", rnd(48 * 1024 * 1024, 6))
        val entries = listOf(
            PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(kit.createHomebrewSfo("Cancelar", "TEST00001"))),
            PkgVirtualEntry.FromFile("USRDIR/grande.bin", big),
        )
        val out = File(tmp.root, "cancelado.pkg")
        val started = CompletableDeferred<Unit>()
        val job = async(Dispatchers.Default) {
            kit.packEntries(entries, out, PackOptions(contentId = kit.generateContentId("TEST00001"), finalized = true)) {
                if (it.stage == TaskStage.PACKING) started.complete(Unit)
            }
        }
        withTimeout(60_000) { started.await() }
        job.cancel()
        try {
            job.await()
            fail("A operação deveria ter sido cancelada")
        } catch (_: CancellationException) {
            // esperado
        }
        assertFalse("Saída parcial deveria ser removida", out.exists())

        // Cancelar a coleta do Flow também cancela a operação e limpa a saída.
        val flowOut = File(tmp.root, "flow-cancelado.pkg")
        val first = kit.packEntriesFlow(entries, flowOut, PackOptions(contentId = kit.generateContentId("TEST00001")))
            .first { it is PkgKitEvent.Progress && it.progress.stage == TaskStage.PACKING }
        assertNotNull(first)
        assertFalse(flowOut.exists())
    }

    @Test
    fun batchAndSfoHelpers() = runBlocking {
        val sfoBytes = SfoWriter.write(kit.createHomebrewSfo("Lote", "TEST00001"))
        val tasks = (1..2).map {
            PkgBatchPackTask(
                File(tmp.root, "lote$it.pkg"),
                PackOptions(contentId = kit.generateContentId("TEST0000$it")),
                entries = listOf(PkgVirtualEntry.FromBytes("PARAM.SFO", sfoBytes), PkgVirtualEntry.FromBytes("USRDIR/x", rnd(1000, it.toLong()))),
            )
        }
        var lastFraction = 0f
        val report = kit.batchPack(tasks) { lastFraction = it.overallFraction }
        assertTrue(report.allSucceeded)
        assertEquals(1f, lastFraction, 0.0001f)
        val verify = kit.batchVerify(report.items.map { PkgBatchVerifyTask(it.result!!.outputFiles.single()) })
        assertTrue(verify.items.all { it.status == PkgBatchItemStatus.SUCCEEDED })

        val sfoFile = File(tmp.root, "PARAM.SFO")
        kit.writeSfoAtomic(sfoFile, kit.createHomebrewSfo("Primeiro", "TEST00001"))
        val res = kit.writeSfoAtomic(sfoFile, kit.readSfo(sfoFile).withString("TITLE", "Segundo"))
        assertNotNull(res.backupFile)
        assertEquals("Segundo", kit.readSfo(sfoFile).title)
        assertEquals("Primeiro", kit.readSfo(res.backupFile!!).title)
    }

    @Test
    fun mergePackagesAndFlowWork() = runBlocking {
        val cid = kit.generateContentId("TEST00002")
        val p1 = File(tmp.root, "p1.pkg")
        val p2 = File(tmp.root, "p2.pkg")
        kit.packEntries(
            listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(kit.createHomebrewSfo("Merge", "TEST00002", appVer = "01.00"))),
                PkgVirtualEntry.FromBytes("USRDIR/a.bin", rnd(1024, 10)),
            ),
            p1,
            PackOptions(contentId = cid),
        )
        kit.packEntries(
            listOf(
                PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(kit.createHomebrewSfo("Merge", "TEST00002", appVer = "01.10"))),
                PkgVirtualEntry.FromBytes("USRDIR/b.bin", rnd(1024, 11)),
            ),
            p2,
            PackOptions(contentId = cid),
        )
        val merged = File(tmp.root, "merged_flow.pkg")
        val plan = kit.planMerge(listOf(p1, p2), MergeOptions(finalized = true))
        val events = kit.mergePackagesFlow(listOf(p1, p2), merged, MergeOptions(finalized = true)).toList()
        val done = events.last() as PkgKitEvent.Completed
        assertEquals(plan.estimatedTotalSize, done.result.totalSize)
        assertTrue(kit.verify(merged).isValid)
        assertEquals("01.10", kit.inspect(merged).sfo?.appVer)
    }
}
