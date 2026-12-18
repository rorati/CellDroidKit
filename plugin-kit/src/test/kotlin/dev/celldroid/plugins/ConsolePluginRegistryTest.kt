package dev.celldroid.plugins

import dev.celldroid.core.crypto.HashManifestKind
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.license.RapTools
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
import dev.celldroid.core.trophy.TrophyTrpInputEntry
import dev.celldroid.core.updates.TitleUpdateLookupResult
import dev.celldroid.isokit.IsoKit
import dev.celldroid.isokit.IsoKitConfig
import dev.celldroid.pkgkit.PkgKit
import dev.celldroid.pkgkit.PkgKitConfig
import java.io.File
import java.nio.ByteBuffer
import java.util.regex.Pattern
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConsolePluginRegistryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun taskCancellationIsReportedAsCoroutineCancellation() {
        val exception = assertThrows(CancellationException::class.java) {
            runBlocking { runCancellablePluginOp<Unit>(Dispatchers.IO) { _, _ -> throw TaskCancelledException() } }
        }
        assertTrue(generateSequence<Throwable>(exception) { it.cause }.any { it is TaskCancelledException })
    }

    private fun createRegistry(): ConsolePluginRegistry {
        val pkgKit = PkgKit(PkgKitConfig(preferNativeCrypto = false, threads = 2), Dispatchers.IO) { JvmPkgCryptoEngine() }
        val isoKit = IsoKit(IsoKitConfig(JvmPkgCryptoEngine(), cryptoThreads = 2), Dispatchers.IO)
        return ConsolePluginRegistry.createDefaultSuite(pkgKit, isoKit, Dispatchers.IO)
    }

    @Test
    fun registryRegistersAllEightPluginsAndMatchesExtensions() {
        val registry = createRegistry()
        assertEquals(8, registry.all().size)
        assertEquals(ConsolePluginId.entries.size, registry.descriptors().size)

        for (id in ConsolePluginId.entries) {
            assertNotNull(registry.byId(id))
            assertNotNull(registry.findByStableId(id.stableId))
        }

        assertTrue(registry.findByExtension("rap").any { it is LicensePlugin })
        assertTrue(registry.findByExtension("ird").any { it is IsoSuitePlugin })
        assertTrue(registry.findByExtension("7z").any { it is MultiArchivePlugin })
        assertTrue(registry.findByExtension("p3t").any { it is ThemeAndMediaPlugin })
        assertTrue(registry.findByExtension("trp").any { it is TrophyPlugin })
        assertTrue(registry.findByExtension("ncl").any { it is ChecksumAndCheatPlugin })
        assertTrue(registry.findByExtension("pkg").any { it is PkgSuitePlugin })
    }

    @Test
    fun pluginsExecuteEndToEndAndRespectTrademarkSafety() = runBlocking {
        val registry = createRegistry()

        // License + Exdata via LicensePlugin
        val licPlugin = registry.requirePlugin<LicensePlugin>()
        val cid = "UP0001-NPUB31001_00-PLUGINTEST000001"
        val rap = licPlugin.createRapFromHex(cid, "00112233445566778899AABBCCDDEEFF")
        val rapDir = tmp.newFolder("raps")
        val rapFile = licPlugin.writeRap(rap, rapDir)
        assertEquals(16L, rapFile.length())
        val exPlan = licPlugin.planExdataPackage(rapFiles = listOf(rapFile), userId = "00000001")
        val exPkg = File(tmp.root, "exdata.pkg")
        val flowEvents = licPlugin.buildExdataPackageFlow(exPlan, exPkg).toList()
        assertTrue(flowEvents.last() is PluginExecutionEvent.Completed)
        assertTrue(registry.requirePlugin<PkgSuitePlugin>().verify(exPkg).isValid)

        // Update plugin check
        val updPlugin = registry.requirePlugin<TitleUpdatePlugin>()
        val notFound = updPlugin.checkUpdates("BLUS30001") { 404 to "" }
        assertTrue(notFound is TitleUpdateLookupResult.UpToDateOrNotFound)

        // Theme + Trophy + Cheats + Checksums
        val themePlugin = registry.requirePlugin<ThemeAndMediaPlugin>()
        val p3tFile = File(tmp.root, "plugin.p3t")
        val pngHeader = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x01, 0x40, 0x00, 0x00, 0x00, 0xB0.toByte(),
            0x08, 0x06,
        )
        val words = "theme\u0000icon\u0000src\u0000".toByteArray()
        val theme = ByteBuffer.allocate(160 + pngHeader.size)
        theme.putInt(0x50335446).putInt(0x110).putInt(64).putInt(72)
        theme.putInt(144).putInt(0).putInt(144).putInt(words.size)
        theme.putInt(48, 160).putInt(52, pngHeader.size)
        theme.position(64)
        theme.putInt(0).putInt(0).putInt(-1).putInt(-1).putInt(-1).putInt(28).putInt(28)
        theme.putInt(6).putInt(1).putInt(0).putInt(-1).putInt(-1).putInt(-1).putInt(-1)
        theme.putInt(11).putInt(6).putInt(0).putInt(pngHeader.size)
        theme.position(144)
        theme.put(words)
        theme.position(160)
        theme.put(pngHeader)
        p3tFile.writeBytes(theme.array())
        assertEquals("plugin", themePlugin.inspectTheme(p3tFile).metadata.name)
        assertEquals(1, themePlugin.extractTheme(p3tFile, tmp.newFolder()).extractedFiles)
        val installer = File(tmp.root, "theme.pkg")
        themePlugin.buildThemeInstallerPkg(p3tFile, installer)
        assertTrue(registry.requirePlugin<PkgSuitePlugin>().verify(installer).isValid)

        val trophyPlugin = registry.requirePlugin<TrophyPlugin>()
        val trpFile = File(tmp.root, "TROPHY.TRP")
        val trpInsp = trophyPlugin.build(listOf(TrophyTrpInputEntry("ICON0.PNG", pngHeader)), trpFile)
        assertEquals(1, trpInsp.entryCount)

        val checksumPlugin = registry.requirePlugin<ChecksumAndCheatPlugin>()
        val sfvFile = File(tmp.root, "check.sfv")
        checksumPlugin.generateManifest(listOf(exPkg), tmp.root, sfvFile, HashManifestKind.SFV)
        assertTrue(checksumPlugin.verifyDirectory(sfvFile, tmp.root).allMatched)
        val (doc, valReport) = checksumPlugin.parseNcl("# Game: Teste\n# TitleID: NPUB31001\n[Modo Livre]\n1\n00112233 00000001")
        assertTrue(valReport.valid)
        assertEquals("NPUB31001", doc.titleId)

        // Auditoria de marcas registradas no codigo fonte do modulo plugin-kit
        val forbidden = Regex("\\b(sony|playstation|ps[1-5x]|psn|psp|psvita|vita|dualshock|sixaxis)\\b", RegexOption.IGNORE_CASE)
        val pluginSrcDir = listOf(
            File("src/main/kotlin"),
            File("plugin-kit/src/main/kotlin"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("Diretório fonte do plugin-kit não encontrado", pluginSrcDir)
        pluginSrcDir!!.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { kt ->
            val text = kt.readText(Charsets.UTF_8)
            val match = forbidden.find(text)
            assertTrue("Marca proibida '${match?.value}' encontrada em ${kt.name}", match == null)
        }
        // Validacao de compilacao ICU/JVM dos padroes Regex usados nos novos modulos
        listOf(
            "^[A-Z]{4}[0-9]{5}$",
            "^[0-9A-Fa-f]{1,8}$",
            "^\\[(.+?)\\]$",
            "^(MD5|SHA-?1|SHA-?256)\\s*\\((.+)\\)\\s*=\\s*([0-9A-Fa-f]{8,64})$",
            "^INDEX\\s+(\\d+)\\s+(\\d+):(\\d+):(\\d+)$",
        ).forEach { pattern -> Pattern.compile(pattern) }
        assertEquals(cid, RapTools.parseRap(cid, rap.keyBytes).contentId)
        assertTrue(SfoWriter.write(SfoTemplateFactory.homebrewApp("T", "NPUB31001")).isNotEmpty())
        assertTrue(PackOptions().useManifest)
        assertTrue(PkgVirtualEntry.Directory("dev_hdd0").path == "dev_hdd0")
    }
}
