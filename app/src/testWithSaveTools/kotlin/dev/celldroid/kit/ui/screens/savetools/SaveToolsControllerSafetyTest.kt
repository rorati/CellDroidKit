package dev.celldroid.kit.ui.screens.savetools

import android.content.ContextWrapper
import android.database.Cursor
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.save.InMemorySaveProfileVault
import dev.celldroid.kit.save.SaveKeySlot
import dev.celldroid.kit.save.SavedConsoleProfile
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.save.Classic2McfsEngine
import dev.celldroid.save.PfdKeyMaterial
import dev.celldroid.save.PsvVmpVmeAndPortableEngine
import dev.celldroid.save.SaveBackupManifest
import dev.celldroid.save.SaveErrorCode
import dev.celldroid.save.SaveFileIdentity
import dev.celldroid.save.SaveKitException
import dev.celldroid.save.SaveManifestEntry
import dev.celldroid.save.SaveOwnerProfile
import dev.celldroid.save.SavePfdEngine
import dev.celldroid.save.SavePlatform
import dev.celldroid.save.SaveSfoDocument
import dev.celldroid.save.SaveTransaction
import dev.celldroid.save.SaveTransactionJournal
import dev.celldroid.save.SaveZipBackupEngine
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveToolsControllerSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun projectRoot(): File =
        generateSequence(File(".").canonicalFile) { it.parentFile }
            .first { it.resolve("settings.gradle.kts").isFile && it.resolve("app").isDirectory }

    @Test
    fun c01ReplaceDirectoryAtomicallyStagesOnSameFsRollsBackAndPreservesJournalOnRollbackFailure() {
        val journalDir = tmp.newFolder("journal")
        val journal = SaveTransactionJournal(journalDir)
        val workspace = tmp.newFolder("workspace")

        val targetDir = File(workspace, "BLES00001-SAVE").apply { mkdirs() }
        File(targetDir, "DATA.BIN").writeText("original-v1")
        File(targetDir, "sub").mkdirs()
        File(targetDir, "sub/NESTED.BIN").writeText("nested-v1")

        val stagedV2 = tmp.newFolder("staged_v2")
        File(stagedV2, "DATA.BIN").writeText("updated-v2")
        File(stagedV2, "sub").mkdirs()
        File(stagedV2, "sub/NESTED.BIN").writeText("nested-v2")

        val txOk = journal.create(SaveTransaction(kind = "TEST_SWAP_OK", targetIdentifier = targetDir.absolutePath))
        SaveToolsController.replaceDirectoryContentsAtomicallyOnDisk(
            stagedSource = stagedV2,
            targetDir = targetDir,
            journal = journal,
            txId = txOk.id,
        )
        journal.complete(txOk.id)
        journal.discard(txOk.id)

        assertEquals("updated-v2", File(targetDir, "DATA.BIN").readText())
        assertEquals("nested-v2", File(targetDir, "sub/NESTED.BIN").readText())
        assertTrue(workspace.listFiles().orEmpty().none { it.name.endsWith(".bak") || it.name.startsWith(".cdk_stg_") })

        // Simula falha após mover original -> .bak: deve restaurar .bak -> targetDir e marcar ROLLED_BACK no journal.
        val stagedV3 = tmp.newFolder("staged_v3")
        File(stagedV3, "DATA.BIN").writeText("broken-v3")
        val txRollback = journal.create(
            SaveTransaction(kind = "TEST_SWAP_ROLLBACK", targetIdentifier = targetDir.absolutePath),
        )
        try {
            SaveToolsController.replaceDirectoryContentsAtomicallyOnDisk(
                stagedSource = stagedV3,
                targetDir = targetDir,
                journal = journal,
                txId = txRollback.id,
                beforePromoteHook = {
                    throw SaveKitException(SaveErrorCode.IO_ERROR)
                },
            )
            fail("Deveria ter falhado durante beforePromoteHook")
        } catch (expected: SaveKitException) {
            assertEquals(SaveErrorCode.IO_ERROR, expected.code)
        }

        assertEquals("updated-v2", File(targetDir, "DATA.BIN").readText())
        assertEquals("nested-v2", File(targetDir, "sub/NESTED.BIN").readText())
        val pendingAfterRollback = journal.listPendingReport().pending
        val rolledBackRecord = pendingAfterRollback.first { it.id == txRollback.id }
        assertEquals("ROLLED_BACK", rolledBackRecord.phase)
        journal.discard(txRollback.id)

        // Simula falha dupla (swap falha e rollback também falha): preserva .bak em disco e ROLLBACK_FAILED no journal.
        val txRollbackFail = journal.create(
            SaveTransaction(kind = "TEST_ROLLBACK_FAIL", targetIdentifier = targetDir.absolutePath),
        )
        try {
            SaveToolsController.replaceDirectoryContentsAtomicallyOnDisk(
                stagedSource = stagedV3,
                targetDir = targetDir,
                journal = journal,
                txId = txRollbackFail.id,
                beforePromoteHook = {
                    // Remove o .bak irmão para forçar falha de rollback após sabotar a promoção.
                    workspace.listFiles().orEmpty()
                        .filter { it.name.endsWith(".bak") }
                        .forEach { it.deleteRecursively() }
                    workspace.listFiles().orEmpty()
                        .filter { it.name.startsWith(".cdk_stg_") }
                        .forEach { it.deleteRecursively() }
                },
            )
            fail("Deveria falhar quando staging e .bak desaparecem antes da promoção")
        } catch (_: Throwable) {
            // Esperado.
        }
        val preserved = journal.listPendingReport().pending.first { it.id == txRollbackFail.id }
        assertEquals("ROLLBACK_FAILED", preserved.phase)
        assertEquals(SaveErrorCode.IO_ERROR, preserved.errorCode)
    }

    @Test
    fun c03BackupSingleFileUsesIsolatedTempDirVerifiesZipAndNeverDeletesSiblingStaging() {
        val stagingParent = tmp.newFolder("card_bak_shared")
        val bystanderDir = File(stagingParent, "concurrent_job").apply { mkdirs() }
        val bystanderFile = File(bystanderDir, "keep_alive.bin").apply { writeText("must-survive") }

        val cardFile = tmp.newFile("Classic1_Test.mcr")
        cardFile.writeBytes(ByteArray(131_072) { (it and 0x7F).toByte() })
        val backupsDir = tmp.newFolder("backups")

        val zipFile = SaveToolsController.backupSingleFileAsVerifiedZipOnDisk(
            file = cardFile,
            platform = SavePlatform.CLASSIC_1,
            stagingParentDir = stagingParent,
            backupsDir = backupsDir,
        )

        assertTrue(zipFile.isFile)
        val manifest = SaveZipBackupEngine.verifyBackupZip(zipFile)
        assertEquals(1, manifest.fileCount)
        assertEquals("Classic1_Test.mcr", manifest.files.single().relativePath)
        assertTrue("Diretório concorrente no mesmo pai de staging não pode ser apagado", bystanderFile.isFile)
        assertTrue(
            "Diretório temporário cdk_single_bak_ deve ser limpo ao finalizar",
            stagingParent.listFiles().orEmpty().none { it.name.startsWith("cdk_single_bak_") },
        )
    }

    @Test
    fun c06AndC07HttpParsersEnforcePositiveIdleAndUnlockSavedataDisabled() {
        // C06: somente XMB positivo com telemetria retorna IDLE; erros, vazio ou HTML ambíguo = UNKNOWN (bloqueado).
        assertEquals(
            ActiveGameState.IDLE,
            SaveToolsController.parseActiveGameStateFromCpursxHtml(
                200,
                "<html><body>CPU: 56°C | RSX: 49°C<br>MEM: 2048 KB (XMB)</body></html>",
            ),
        )
        assertEquals(
            ActiveGameState.RUNNING,
            SaveToolsController.parseActiveGameStateFromCpursxHtml(
                200,
                "<html><body>CPU: 65°C<br>MEM: 480 KB<br><a title=\"Play\" href=\"#\">BLES00001</a></body></html>",
            ),
        )
        assertEquals(ActiveGameState.UNKNOWN, SaveToolsController.parseActiveGameStateFromCpursxHtml(-1, ""))
        assertEquals(ActiveGameState.UNKNOWN, SaveToolsController.parseActiveGameStateFromCpursxHtml(500, "Error"))
        assertEquals(ActiveGameState.UNKNOWN, SaveToolsController.parseActiveGameStateFromCpursxHtml(200, ""))
        assertEquals(
            ActiveGameState.UNKNOWN,
            SaveToolsController.parseActiveGameStateFromCpursxHtml(200, "<html><body>Welcome</body></html>"),
        )

        // C07: unlock_savedata em /setup: checked => ENABLED, presente sem checked => DISABLED, ausente/erro => UNKNOWN.
        assertEquals(
            SaveToolsController.UnlockSavedataState.ENABLED,
            SaveToolsController.parseUnlockSavedataFromSetupHtml(
                200,
                """<form><label><input type="checkbox" name="up" value="1" checked="checked"/> Unlock savedata</label></form>""",
            ),
        )
        assertEquals(
            SaveToolsController.UnlockSavedataState.DISABLED,
            SaveToolsController.parseUnlockSavedataFromSetupHtml(
                200,
                """<form><label><input type="checkbox" name="up" value="1"/> Unlock savedata</label></form>""",
            ),
        )
        assertEquals(
            SaveToolsController.UnlockSavedataState.UNKNOWN,
            SaveToolsController.parseUnlockSavedataFromSetupHtml(200, "<html><body>No setup form</body></html>"),
        )
        assertEquals(
            SaveToolsController.UnlockSavedataState.UNKNOWN,
            SaveToolsController.parseUnlockSavedataFromSetupHtml(400, "400 ADMIN Disabled"),
        )
        assertEquals(
            SaveToolsController.UnlockSavedataState.UNKNOWN,
            SaveToolsController.parseUnlockSavedataFromSetupHtml(-1, ""),
        )
    }

    @Test
    fun c08UnifiedMaxDepth32Allows32AndExplicitlyRejects33WithoutSilentTruncation() {
        assertEquals(32, SaveToolsController.MAX_SAVE_TREE_DEPTH)

        val valid32Root = tmp.newFolder("depth32")
        var cursor32 = valid32Root
        for (level in 1..31) {
            cursor32 = File(cursor32, "d$level").apply { mkdirs() }
        }
        File(cursor32, "leaf.bin").writeText("depth-32-ok")

        val copied32 = File(tmp.newFolder("out32"), "copy")
        val inv = SaveToolsController.copyDirectoryTreeVerifiedOnDisk(valid32Root, copied32)
        assertEquals(1, inv.size)

        val tooDeep33Root = tmp.newFolder("depth33")
        var cursor33 = tooDeep33Root
        for (level in 1..32) {
            cursor33 = File(cursor33, "d$level").apply { mkdirs() }
        }
        File(cursor33, "overflow.bin").writeText("depth-33-blocked")

        try {
            SaveToolsController.computeDirectoryInventoryOnDisk(tooDeep33Root)
            fail("Árvore com 33 níveis deveria ser rejeitada com SIZE_LIMIT_EXCEEDED")
        } catch (expected: SaveKitException) {
            assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, expected.code)
        }
    }

    @Test
    fun m01AndM03SessionStateRedactsSecretsAndActiveProfileNeverBorrowsFieldsFromOtherProfiles() {
        val state = SaveToolsSessionState(
            hasManualTitleKey = true,
            maskedManualTitleKey = "•••• C4D2",
        )
        val rendered = state.toString()
        assertTrue(rendered.contains("secrets=[REDACTED]"))
        assertFalse(
            "SaveToolsSessionState não pode expor campo manualTitleKeyHex",
            SaveToolsSessionState::class.java.declaredFields.any { it.name == "manualTitleKeyHex" },
        )

        val vault = InMemorySaveProfileVault()
        vault.putFormatKey(SaveKeySlot.PFD_SYSCON_MANAGER_16, ByteArray(16) { 0x11 })
        vault.putFormatKey(SaveKeySlot.PFD_KEYGEN_20, ByteArray(20) { 0x22 })
        vault.putFormatKey(SaveKeySlot.PFD_SFO_HASH_20, ByteArray(20) { 0x33 })

        val richOtherProfile = SavedConsoleProfile(
            id = "p-other",
            label = "Outro",
            userId8 = "00000001",
            accountIdHex16 = "11".repeat(8),
            psidHex32 = "22".repeat(16),
            idpsHex32 = "33".repeat(16),
        )
        val minimalActiveProfile = SavedConsoleProfile(
            id = "p-active",
            label = "Ativo Sem IDPS",
            userId8 = "00000002",
            accountIdHex16 = null,
            psidHex32 = null,
            idpsHex32 = null,
        )
        vault.upsertProfile(richOtherProfile, makeActive = false)
        vault.upsertProfile(minimalActiveProfile, makeActive = true)

        val snapshot = vault.loadSnapshot()!!
        try {
            val keys = SaveToolsController.buildPfdKeyMaterialFromVaultSnapshot(snapshot)
            val owner = SaveToolsController.buildActiveOwnerProfileFromVaultSnapshot(snapshot)!!
            try {
                assertNull("IDPS nunca deve ser emprestado de outro perfil", keys.consoleId16)
                assertEquals("p-active", owner.id)
                assertNull("AccountID nunca deve ser emprestado de outro perfil", owner.accountIdAsciiHex)
                assertNull("PSID nunca deve ser emprestado de outro perfil", owner.psid)
                assertNull("IDPS do owner nunca deve ser emprestado de outro perfil", owner.idps)
            } finally {
                keys.clear()
                owner.clear()
            }
        } finally {
            snapshot.clear()
        }
    }

    @Test
    fun m06BlankVm2WithEccMatchesExact8650752BytesForVmeEncryption() {
        val vm2File = File(tmp.newFolder("vme_test"), "blank.VM2")
        val vmeFile = File(tmp.newFolder("vme_out"), "SCEVMC0.VME")
        Classic2McfsEngine.createCard(vm2File, sizeMib = 8, withEcc = true)
        assertEquals(
            PsvVmpVmeAndPortableEngine.VM2_EXACT_BYTES,
            SaveFileIdentity.read(vm2File).sizeBytes,
        )
        val key = ByteArray(16) { (0x41 + it).toByte() }
        PsvVmpVmeAndPortableEngine.encryptVm2ToVme(vm2File = vm2File, vmeFile = vmeFile, vmcKey16 = key)
        assertTrue(vmeFile.isFile && vmeFile.length() > PsvVmpVmeAndPortableEngine.VM2_EXACT_BYTES)
    }

    @Test
    fun m11AndM13BoundedFileReadRejectsOversizedInputAndAutoBackupResolvesFolderVsSingleFile() {
        val oversized = tmp.newFile("big.psv")
        oversized.writeBytes(ByteArray(1024))
        try {
            SaveToolsController.readRegularFileBytesBoundedOnDisk(oversized, maxBytes = 512L)
            fail("Leitura acima do limite deveria lançar SIZE_LIMIT_EXCEEDED")
        } catch (expected: SaveKitException) {
            assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, expected.code)
        }

        val cardsDir = tmp.newFolder("cards")
        val exportedDir = tmp.newFolder("exported")
        val cardZip = File(tmp.root, "AutoCard_Classic1_Card.mcr_20261219.zip")
        val cardManifest = SaveBackupManifest(
            schemaVersion = 1,
            platform = SavePlatform.CLASSIC_1,
            titleId = "CLASSIC1",
            slotName = "Classic1_Card.mcr",
            createdAtEpochSec = 1_700_000_000L,
            fileCount = 1,
            totalBytes = 131_072L,
            files = listOf(
                SaveManifestEntry(
                    relativePath = "Classic1_Card.mcr",
                    sizeBytes = 131_072L,
                    sha256 = "00".repeat(32),
                    mtimeEpochMs = 1_700_000_000_000L,
                ),
            ),
        )
        val singleDest = SaveToolsController.resolveRestoreDestinationPure(
            zipFile = cardZip,
            manifest = cardManifest,
            explicitTargetParent = null,
            session = SaveToolsSessionState(),
            cardsDir = cardsDir,
            exportedDir = exportedDir,
        )
        assertTrue(singleDest is SaveToolsController.ResolvedRestoreDestination.SingleFile)
        assertEquals(File(cardsDir, "Classic1_Card.mcr").absolutePath, singleDest.targetFileOrDir.absolutePath)

        val folderZip = File(tmp.root, "Auto_BLES00001_20261219.zip")
        val folderManifest = SaveBackupManifest(
            schemaVersion = 1,
            platform = SavePlatform.CONSOLE,
            titleId = "BLES00001",
            slotName = "BLES00001-SAVE",
            createdAtEpochSec = 1_700_000_000L,
            fileCount = 2,
            totalBytes = 2048L,
            files = listOf(
                SaveManifestEntry("PARAM.SFO", 1024L, "11".repeat(32), 1_700_000_000_000L),
                SaveManifestEntry("DATA.BIN", 1024L, "22".repeat(32), 1_700_000_000_000L),
            ),
        )
        val folderDest = SaveToolsController.resolveRestoreDestinationPure(
            zipFile = folderZip,
            manifest = folderManifest,
            explicitTargetParent = null,
            session = SaveToolsSessionState(),
            cardsDir = cardsDir,
            exportedDir = exportedDir,
        )
        assertTrue(folderDest is SaveToolsController.ResolvedRestoreDestination.SaveFolder)
        assertEquals(File(exportedDir, "BLES00001-SAVE").absolutePath, folderDest.targetFileOrDir.absolutePath)
    }

    @Test
    fun heliumI18nParityCtaMaxLength18AndSpanishTypoFixes() {
        val root = projectRoot()
        val saveRes = root.resolve("app/src/withSaveTools/res")
        val mainRes = root.resolve("app/src/main/res")
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val placeholderRegex = Regex("""%\d+\$[-+0-9.]*[a-zA-Z]""")

        fun readStrings(xmlFile: File): Map<String, String> {
            val nodes = parser.parse(xmlFile).getElementsByTagName("string")
            val out = LinkedHashMap<String, String>(nodes.length)
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                val key = node.attributes.getNamedItem("name").nodeValue
                assertFalse("Chave duplicada em ${xmlFile.path}: $key", key in out)
                out[key] = node.textContent
            }
            return out
        }

        val mainKeys = readStrings(mainRes.resolve("values/strings.xml")).keys
        val en = readStrings(saveRes.resolve("values/strings.xml"))
        val pt = readStrings(saveRes.resolve("values-pt-rBR/strings.xml"))
        val es = readStrings(saveRes.resolve("values-es/strings.xml"))

        assertEquals("Paridade de chaves EN vs pt-BR", en.keys, pt.keys)
        assertEquals("Paridade de chaves EN vs ES", en.keys, es.keys)
        assertTrue("Zero duplicatas com main/res", en.keys.intersect(mainKeys).isEmpty())

        for (key in en.keys) {
            val phEn = placeholderRegex.findAll(en.getValue(key)).map { it.value }.sorted().toList()
            val phPt = placeholderRegex.findAll(pt.getValue(key)).map { it.value }.sorted().toList()
            val phEs = placeholderRegex.findAll(es.getValue(key)).map { it.value }.sorted().toList()
            assertEquals("Placeholders divergentes em pt-BR ($key)", phEn, phPt)
            assertEquals("Placeholders divergentes em ES ($key)", phEn, phEs)
        }

        assertTrue(es.getValue("save_keys_msg_invalid").contains("hexadecimales"))
        assertFalse(es.getValue("save_keys_msg_invalid").contains("hexadecimais"))
        assertEquals("Reconstruir PFD", pt.getValue("save_pfd_rebuild_cta"))
        assertEquals("Reconstruir PFD", es.getValue("save_pfd_rebuild_cta"))

        // L01: snackbar de chave descoberta não interpola chave nem máscara.
        assertFalse(en.getValue("save_msg_elf_key_found").contains("%"))
        assertFalse(pt.getValue("save_msg_elf_key_found").contains("%"))
        assertFalse(es.getValue("save_msg_elf_key_found").contains("%"))

        val ctaKeys = en.keys.filter { key ->
            key.endsWith("_cta") ||
                key in setOf(
                    "save_confirm_proceed",
                    "save_tx_dismiss_all",
                    "save_keys_slot_pick_bin",
                    "save_keys_import_games_conf",
                    "save_keys_import_gamekeys",
                    "save_keys_clear_all",
                    "save_backup_restore_1tap",
                )
        }
        val overlong = mutableListOf<String>()
        for (key in ctaKeys) {
            val ptVal = pt.getValue(key)
            val esVal = es.getValue(key)
            if (ptVal.length > 18) overlong += "pt-BR:$key (${ptVal.length}) = \"$ptVal\""
            if (esVal.length > 18) overlong += "es:$key (${esVal.length}) = \"$esVal\""
        }
        assertTrue("Rótulos CTA > 18 caracteres:\n" + overlong.joinToString("\n"), overlong.isEmpty())

        // Fix2B i18n & copy checks
        assertTrue(pt.getValue("save_sfo_dir_line").contains("Classificação:\u00A0"))
        assertEquals("Reassinar e converter região", pt.getValue("save_resign_card_title"))
        assertEquals("Remover trava de cópia", pt.getValue("save_resign_unlock_toggle"))
        assertEquals("Remove copy lock", en.getValue("save_pfd_unlock_cta"))
        assertTrue(pt.getValue("save_backup_usb_hint").contains("contêiner .PSV"))
        assertTrue(pt.getValue("save_hub_subtitle").contains("reassinatura"))
        assertEquals("Chaves prontas", pt.getValue("save_req_keys_ready"))
        assertEquals("Keys ready", en.getValue("save_req_keys_ready"))
        assertEquals("Claves listas", es.getValue("save_req_keys_ready"))

        val forbiddenInternalTerms = listOf(
            "PagedBitSet",
            "Data Inspector BE/LE",
            "Undo/Redo",
            "host_account_id",
            "host_psid",
            "host_username",
            "buckets",
        )
        for (term in forbiddenInternalTerms) {
            for ((lang, map) in listOf("en" to en, "pt-BR" to pt, "es" to es)) {
                val leaked = map.entries.firstOrNull { (_, v) -> v.contains(term, ignoreCase = false) }
                assertNull("Jargão interno \"$term\" vazou em $lang:${leaked?.key}", leaked)
            }
        }
    }

    @Test
    fun fix2bTrustedPrefixNormalizationElfPrefixesAndInternalPathRedaction() {
        // Carbon CRITICAL-1: somente prefixos exatos /sdcard e /storage/self/primary são convertidos,
        // sem tocar em outros prefixos nem resolver symlinks em subcaminhos do usuário.
        assertEquals(
            "/storage/emulated/0",
            SaveToolsController.normalizeTrustedStoragePrefix(File("/sdcard")).path,
        )
        assertEquals(
            "/storage/emulated/0/Download/TESTSAVE0001",
            SaveToolsController.normalizeTrustedStoragePrefix(File("/sdcard/Download/TESTSAVE0001")).path,
        )
        assertEquals(
            "/storage/emulated/0",
            SaveToolsController.normalizeTrustedStoragePrefix(File("/storage/self/primary")).path,
        )
        assertEquals(
            "/storage/emulated/0/Saves/EBOOT.ELF",
            SaveToolsController.normalizeTrustedStoragePrefix(File("/storage/self/primary/Saves/EBOOT.ELF")).path,
        )
        assertEquals(
            "/sdcard_ext/Saves",
            SaveToolsController.normalizeTrustedStoragePrefix(File("/sdcard_ext/Saves")).path,
        )

        val realSubdir = tmp.newFolder("real_save")
        File(realSubdir, "DATA.BIN").writeText("payload")
        val userSymlink = File(tmp.root, "user_symlink_dir")
        val symlinkCreated = runCatching {
            java.nio.file.Files.createSymbolicLink(userSymlink.toPath(), realSubdir.toPath())
            true
        }.getOrDefault(false)
        if (symlinkCreated) {
            val normalizedUserSymlink = SaveToolsController.normalizeTrustedStoragePrefix(userSymlink)
            assertEquals(
                "Subcaminhos com symlink do usuário NÃO podem ser resolvidos por normalizeTrustedStoragePrefix",
                userSymlink.absolutePath,
                normalizedUserSymlink.path,
            )
        }

        // Carbon MEDIUM-1: prefixos alfanuméricos [A-Z0-9_-]{4,32} alinhados com SaveGameConfigParser.
        assertEquals("TESTSAVE0001", SaveToolsController.extractVaultTitlePrefix("TESTSAVE0001"))
        assertEquals("TESTSAVE0001", SaveToolsController.extractVaultTitlePrefix("testsave0001-slot1"))
        assertEquals("MY_CUSTOM_SAVE_0001", SaveToolsController.extractVaultTitlePrefix("MY_CUSTOM_SAVE_0001"))
        assertEquals("BLES00001", SaveToolsController.extractVaultTitlePrefix("BLES00001-SAVE00"))

        // Carbon MEDIUM-4: zero vazamento de /data/user/0/... ou /data/data/...
        val rawNoSuchFile = "java.nio.file.NoSuchFileException: /data/user/0/dev.celldroid.kit/cache/savetools/card_bak/Classic2_8M.VM2"
        val sanitized1 = SaveToolsController.sanitizeInternalStoragePaths(rawNoSuchFile)
        assertFalse(sanitized1.contains("/data/user/"))
        assertFalse(sanitized1.contains("/data/data/"))
        assertTrue(sanitized1.contains("Classic2_8M.VM2"))

        val rawDataData = "IO error at /data/data/dev.celldroid.kit/files/savetools/transactions/tx1.json"
        val sanitized2 = SaveToolsController.sanitizeInternalStoragePaths(rawDataData)
        assertFalse(sanitized2.contains("/data/data/"))
        assertTrue(sanitized2.contains("tx1.json"))

        assertEquals(
            "Classic2_8M.VM2",
            SaveToolsController.displayPathForUi(
                File("/data/user/0/dev.celldroid.kit/files/savetools/Cartoes/Classic2_8M.VM2"),
            ),
        )

        // Neon MEDIUM-12: formatação de caminhos exibindo nome da pasta de save primeiro.
        val formattedOpen = formatSavePathForDisplay(
            "/storage/emulated/0/Download/CellDroidKit/Save Tools/Exportados/TESTSAVE0001",
            showLeafFirst = true,
        )
        assertTrue(formattedOpen.startsWith("TESTSAVE0001 · Download/"))
        assertFalse(formattedOpen.contains("/storage/emulated/0"))
    }

    @Test
    fun fix3bM01SymlinkAncestorRejectedAcrossDiskOperations() {
        val realParent = tmp.newFolder("m01_real_parent")
        val realSaveDir = File(realParent, "BLES00001-SAVE").apply { mkdirs() }
        File(realSaveDir, "DATA.BIN").writeText("original-payload")
        val realCard = File(realParent, "Classic1_Card.mcr").apply {
            writeBytes(ByteArray(131_072) { (it and 0x7F).toByte() })
        }

        val cleanStageSource = tmp.newFolder("m01_clean_stage")
        File(cleanStageSource, "DATA.BIN").writeText("staged-payload")
        val cleanOutDir = tmp.newFolder("m01_clean_out")
        val cleanBackupsDir = tmp.newFolder("m01_clean_backups")
        val cleanCardStageParent = tmp.newFolder("m01_card_stage_parent")

        val symlinkParent = File(tmp.root, "m01_symlink_parent")
        Files.createSymbolicLink(symlinkParent.toPath(), realParent.toPath())
        assertTrue(Files.isSymbolicLink(symlinkParent.toPath()))

        fun assertSymlinkRejected(label: String, block: () -> Unit) {
            try {
                block()
                fail("Esperava SYMLINK_REJECTED em $label")
            } catch (expected: SaveKitException) {
                assertEquals("Código incorreto em $label", SaveErrorCode.SYMLINK_REJECTED, expected.code)
            }
        }

        assertSymlinkRejected("replaceDirectoryContentsAtomicallyOnDisk(targetDir)") {
            SaveToolsController.replaceDirectoryContentsAtomicallyOnDisk(
                stagedSource = cleanStageSource,
                targetDir = File(symlinkParent, "BLES00001-SAVE"),
            )
        }
        assertSymlinkRejected("replaceDirectoryContentsAtomicallyOnDisk(stagedSource)") {
            SaveToolsController.replaceDirectoryContentsAtomicallyOnDisk(
                stagedSource = File(symlinkParent, "BLES00001-SAVE"),
                targetDir = File(cleanOutDir, "target_replace"),
            )
        }

        assertSymlinkRejected("copyDirectoryTreeVerifiedOnDisk(src)") {
            SaveToolsController.copyDirectoryTreeVerifiedOnDisk(
                src = File(symlinkParent, "BLES00001-SAVE"),
                dst = File(cleanOutDir, "copy_from_symlink"),
            )
        }
        assertSymlinkRejected("copyDirectoryTreeVerifiedOnDisk(dst)") {
            SaveToolsController.copyDirectoryTreeVerifiedOnDisk(
                src = cleanStageSource,
                dst = File(symlinkParent, "copy_into_symlink"),
            )
        }

        assertSymlinkRejected("computeDirectoryInventoryOnDisk") {
            SaveToolsController.computeDirectoryInventoryOnDisk(File(symlinkParent, "BLES00001-SAVE"))
        }

        assertSymlinkRejected("backupSingleFileAsVerifiedZipOnDisk(file)") {
            SaveToolsController.backupSingleFileAsVerifiedZipOnDisk(
                file = File(symlinkParent, "Classic1_Card.mcr"),
                platform = SavePlatform.CLASSIC_1,
                stagingParentDir = cleanCardStageParent,
                backupsDir = cleanBackupsDir,
            )
        }
        assertSymlinkRejected("backupSingleFileAsVerifiedZipOnDisk(stagingParentDir)") {
            SaveToolsController.backupSingleFileAsVerifiedZipOnDisk(
                file = realCard,
                platform = SavePlatform.CLASSIC_1,
                stagingParentDir = File(symlinkParent, "card_stage"),
                backupsDir = cleanBackupsDir,
            )
        }
        assertSymlinkRejected("backupSingleFileAsVerifiedZipOnDisk(backupsDir)") {
            SaveToolsController.backupSingleFileAsVerifiedZipOnDisk(
                file = realCard,
                platform = SavePlatform.CLASSIC_1,
                stagingParentDir = cleanCardStageParent,
                backupsDir = File(symlinkParent, "backups_sub"),
            )
        }
    }

    @Test
    fun fix3bM02ExactSafInventoryAndResidualPruning() {
        val digestSfo = SaveToolsController.FileDigestEntry(sizeBytes = 512L, sha256Lower = "aa".repeat(32))
        val digestData = SaveToolsController.FileDigestEntry(sizeBytes = 4096L, sha256Lower = "bb".repeat(32))
        val digestResidual = SaveToolsController.FileDigestEntry(sizeBytes = 128L, sha256Lower = "cc".repeat(32))

        val expected = linkedMapOf(
            "PARAM.SFO" to digestSfo,
            "DATA.BIN" to digestData,
        )

        // Correspondência exata deve passar sem exceção.
        SaveToolsController.verifyExactSafInventory(expected, LinkedHashMap(expected))

        fun assertIntegrityFailed(label: String, actual: Map<String, SaveToolsController.FileDigestEntry>) {
            try {
                SaveToolsController.verifyExactSafInventory(expected, actual)
                fail("Esperava INTEGRITY_FAILED em $label")
            } catch (err: SaveKitException) {
                assertEquals("Código incorreto em $label", SaveErrorCode.INTEGRITY_FAILED, err.code)
            }
        }

        // Entrada residual extra deve falhar com INTEGRITY_FAILED.
        assertIntegrityFailed(
            "residual-extra",
            expected + ("OLD_RESIDUAL.BIN" to digestResidual),
        )
        // Entrada ausente deve falhar com INTEGRITY_FAILED.
        assertIntegrityFailed(
            "missing-entry",
            mapOf("PARAM.SFO" to digestSfo),
        )
        // Digest divergente deve falhar com INTEGRITY_FAILED.
        assertIntegrityFailed(
            "mismatched-digest",
            mapOf(
                "PARAM.SFO" to digestSfo,
                "DATA.BIN" to digestData.copy(sha256Lower = "dd".repeat(32)),
            ),
        )
        // Tamanho divergente deve falhar com INTEGRITY_FAILED.
        assertIntegrityFailed(
            "mismatched-size",
            mapOf(
                "PARAM.SFO" to digestSfo,
                "DATA.BIN" to digestData.copy(sizeBytes = 4097L),
            ),
        )

        // Poda de entradas residuais inesperadas na árvore SAF antes da validação final.
        val localDir = tmp.newFolder("m02_local_dir")
        File(localDir, "PARAM.SFO").writeText("sfo-v2")
        File(localDir, "SUB").mkdirs()
        File(localDir, "SUB/NESTED.BIN").writeText("nested-v2")

        val safMirror = tmp.newFolder("m02_saf_mirror")
        File(safMirror, "PARAM.SFO").writeText("sfo-v2")
        File(safMirror, "OLD_RESIDUAL.BIN").writeText("stale-root-file")
        File(safMirror, "SUB").mkdirs()
        File(safMirror, "SUB/NESTED.BIN").writeText("nested-v2")
        File(safMirror, "SUB/STALE.BIN").writeText("stale-nested-file")
        File(safMirror, "OLD_DIR").mkdirs()
        File(safMirror, "OLD_DIR/GHOST.BIN").writeText("stale-dir-file")

        SaveToolsController.pruneUnexpectedSafEntries(
            safDir = DocumentFile.fromFile(safMirror),
            localDir = localDir,
            depth = 1,
        )

        assertTrue(File(safMirror, "PARAM.SFO").isFile)
        assertTrue(File(safMirror, "SUB/NESTED.BIN").isFile)
        assertFalse(File(safMirror, "OLD_RESIDUAL.BIN").exists())
        assertFalse(File(safMirror, "SUB/STALE.BIN").exists())
        assertFalse(File(safMirror, "OLD_DIR").exists())
    }

    @Test
    fun fix3bM03CpursxMountedDiscOnXmbIsIdleWhilePlayTimerAndAbortAreRunning() {
        val playExt = charArrayOf('p', 's', '3').concatToString()
        val xmbWithMountedDiscHtml =
            """<html><body>CPU: 58°C | RSX: 51°C<br>MEM: 12345 KB (XMB)<br><a href="/play.$playExt">/dev_bdvd</a></body></html>"""
        assertEquals(
            ActiveGameState.IDLE,
            SaveToolsController.parseActiveGameStateFromCpursxHtml(200, xmbWithMountedDiscHtml),
        )

        val playTimerHtml =
            """<html><body>CPU: 65°C | RSX: 59°C<br>MEM: 12345 KB (XMB)<br><a title="Play" href="#">00:14:22</a></body></html>"""
        assertEquals(
            ActiveGameState.RUNNING,
            SaveToolsController.parseActiveGameStateFromCpursxHtml(200, playTimerHtml),
        )

        val abortGameHtml =
            """<html><body>CPU: 64°C<br>MEM: 12345 KB (XMB)<br><a href="/mount?abort_game=1">Abort</a></body></html>"""
        assertEquals(
            ActiveGameState.RUNNING,
            SaveToolsController.parseActiveGameStateFromCpursxHtml(200, abortGameHtml),
        )

        val memWithoutXmbHtml =
            """<html><body>CPU: 66°C | RSX: 61°C<br>MEM: 12345 KB</body></html>"""
        assertEquals(
            ActiveGameState.RUNNING,
            SaveToolsController.parseActiveGameStateFromCpursxHtml(200, memWithoutXmbHtml),
        )
    }

    @Test
    fun fix3bM06StrictAdminDisabledTriggerProtectsPasswordAttemptLimit() = runBlocking {
        val filesDir = tmp.newFolder("m06_files")
        val cacheDir = tmp.newFolder("m06_cache")
        val outDir = tmp.newFolder("m06_out")
        val journalDir = tmp.newFolder("m06_journal")
        val testContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
            override fun getCacheDir(): File = cacheDir
        }
        val store = InMemoryPkgPreferencesStore()
        store.updatePreferences { it.copy(defaultOutputDir = outDir.absolutePath) }
        val console = ConsoleProfile(
            id = "c-m06",
            name = "Console",
            host = "192.168.1.50",
            adminPassword = "secret",
        )

        suspend fun withTestController(
            transport: suspend (ConsoleProfile, String) -> Pair<Int, String>,
            block: suspend (SaveToolsController) -> Unit,
        ) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val controller = SaveToolsController(
                    context = testContext,
                    scope = scope,
                    preferencesStore = store,
                    storageAccessManager = StorageAccessManager(testContext),
                    consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                    taskCoordinator = PkgTaskCoordinator(scope, store),
                    saveVault = InMemorySaveProfileVault(),
                    ioDispatcher = Dispatchers.Unconfined,
                    journalDir = journalDir,
                    httpGetTransport = transport,
                    stringResolver = { _, _ -> "localized" },
                )
                block(controller)
            } finally {
                scope.cancel()
            }
        }

        // 1) HTTP 400 com "ADMIN Invalid password" NÃO pode chamar /admin...?enable (protege o limite de 3 tentativas).
        val invalidPwdCalls = mutableListOf<String>()
        withTestController(
            transport = { _, pathAndQuery ->
                invalidPwdCalls += pathAndQuery
                400 to "400 ADMIN Invalid password"
            },
        ) { controller ->
            assertEquals(
                SaveToolsController.UnlockSavedataState.UNKNOWN,
                controller.probeConsoleUnlockSavedataHttp(console),
            )
            assertEquals(
                null to null,
                controller.fetchConsoleIdpsAndPsidHttp(console),
            )
        }
        assertEquals(2, invalidPwdCalls.size)
        assertTrue(
            "Nenhuma ativação admin deve ocorrer em erro de senha inválida",
            invalidPwdCalls.none { it.contains("?enable&pwd=") },
        )

        // 2) HTTP 400 com "ADMIN Disabled" chama /admin...?enable&pwd=... exatamente uma vez e reexecuta a rota.
        val disabledCalls = mutableListOf<String>()
        var adminEnabled = false
        withTestController(
            transport = { _, pathAndQuery ->
                disabledCalls += pathAndQuery
                when {
                    pathAndQuery.contains("?enable&pwd=secret") -> {
                        adminEnabled = true
                        200 to "ADMIN Enabled"
                    }
                    pathAndQuery.startsWith("/setup.") -> {
                        if (!adminEnabled) {
                            400 to "400 ADMIN Disabled"
                        } else {
                            200 to """<form><label><input type="checkbox" name="up" value="1"/> Unlock savedata</label></form>"""
                        }
                    }
                    pathAndQuery.startsWith("/setidps.") -> {
                        if (!adminEnabled) {
                            400 to "400 ADMIN Disabled"
                        } else {
                            200 to """<form><input name="idps1" value="0000000100850009"/><input name="idps2" value="1000000000000001"/><input name="psid1" value="2000000000000002"/><input name="psid2" value="3000000000000003"/></form>"""
                        }
                    }
                    else -> 404 to "Not Found"
                }
            },
        ) { controller ->
            assertEquals(
                SaveToolsController.UnlockSavedataState.DISABLED,
                controller.probeConsoleUnlockSavedataHttp(console),
            )
            assertEquals(3, disabledCalls.size)
            assertEquals(1, disabledCalls.count { it.contains("?enable&pwd=secret") })

            adminEnabled = false
            disabledCalls.clear()

            val (idps, psid) = controller.fetchConsoleIdpsAndPsidHttp(console)
            assertEquals("00000001008500091000000000000001", idps)
            assertEquals("20000000000000023000000000000003", psid)
            assertEquals(3, disabledCalls.size)
            assertEquals(1, disabledCalls.count { it.contains("?enable&pwd=secret") })
        }
    }

    @Test
    fun fix4HtmlAttributeParserRejectsDataPrefixedAttributesAndInventoryPruningWorks() {
        val html = """<form><input data-name="idps1" value="AAAAAAAAAAAAAAAA"><input name="idps1" data-value="AAAAAAAAAAAAAAAA" value="BBBBBBBBBBBBBBBB"><input name = 'idps2' value = '1122334455667788'></form>"""
        assertEquals("BBBBBBBBBBBBBBBB", SaveToolsController.extractHtmlInputHex(html, "idps1"))
        assertEquals("1122334455667788", SaveToolsController.extractHtmlInputHex(html, "idps2"))
        assertEquals(null, SaveToolsController.extractHtmlInputHex(html, "psid1"))
        assertEquals(
            null,
            SaveToolsController.extractHtmlInputHex("""<input data-x=abc/name=idps1 value=AAAAAAAAAAAAAAAA>""", "idps1"),
        )
        assertEquals(
            "1122334455667788",
            SaveToolsController.extractHtmlInputHex("""<input name=idps1 value=1122334455667788/>""", "idps1"),
        )

        val digest = SaveToolsController.FileDigestEntry(sizeBytes = 6L, sha256Lower = "ab".repeat(32))
        val expected = linkedMapOf(
            "PARAM.SFO" to digest,
            "SUB/NESTED.BIN" to digest,
            ".cdk_tmp_legit" to digest,
        )
        val safMirror = tmp.newFolder("fix4_saf_inventory")
        File(safMirror, "PARAM.SFO").writeText("sfo-v2")
        File(safMirror, ".cdk_tmp_legit").writeText("legit1")
        File(safMirror, ".cdk_bak_stale").writeText("stale1")
        File(safMirror, "SUB").mkdirs()
        File(safMirror, "SUB/NESTED.BIN").writeText("nested")
        File(safMirror, "SUB/STALE.BIN").writeText("stale!")
        File(safMirror, "GHOST_DIR").mkdirs()
        File(safMirror, "GHOST_DIR/OLD.BIN").writeText("ghost!")

        SaveToolsController.pruneUnexpectedSafEntriesFromInventory(
            safDir = DocumentFile.fromFile(safMirror),
            expectedInventory = expected,
        )
        assertTrue(File(safMirror, "PARAM.SFO").isFile)
        assertTrue(File(safMirror, ".cdk_tmp_legit").isFile)
        assertTrue(File(safMirror, "SUB/NESTED.BIN").isFile)
        assertFalse(File(safMirror, ".cdk_bak_stale").exists())
        assertFalse(File(safMirror, "SUB/STALE.BIN").exists())
        assertFalse(File(safMirror, "GHOST_DIR").exists())
    }

    @Test
    fun fix4JournalDirSymlinkIsRejectedWithoutCanonicalMasking() {
        val realParent = tmp.newFolder("fix4_real_journal_parent")
        val linkParent = tmp.root.toPath().resolve("fix4_link_journal_parent")
        Files.createSymbolicLink(linkParent, realParent.toPath())
        val symlinkJournalDir = linkParent.resolve("transactions").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val testContext = object : ContextWrapper(null) {
                override fun getFilesDir(): File = tmp.newFolder("fix4_files")
                override fun getCacheDir(): File = tmp.newFolder("fix4_cache")
            }
            val store = InMemoryPkgPreferencesStore()
            val controller = SaveToolsController(
                context = testContext,
                scope = scope,
                preferencesStore = store,
                storageAccessManager = StorageAccessManager(testContext),
                consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                taskCoordinator = PkgTaskCoordinator(scope, store),
                saveVault = InMemorySaveProfileVault(),
                ioDispatcher = Dispatchers.Unconfined,
                journalDir = symlinkJournalDir,
            )
            try {
                controller.journal
                fail("Esperava SYMLINK_REJECTED para journalDir com symlink ancestral")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SYMLINK_REJECTED, err.code)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun d4bKeylessMediaStageAllowsUnlistedIconAndRejectsProtectedTampering() {
        val origDir = tmp.newFolder("d4b_orig")
        val prepDir = tmp.newFolder("d4b_prep")
        val sfoBytes = byteArrayOf(0x00, 0x50, 0x53, 0x46, 0x01, 0x01, 0x00, 0x00)
        val dataBytes = ByteArray(32) { (0x20 + it).toByte() }
        val origIcon = ByteArray(64) { 0x11 }
        val newIcon = ByteArray(64) { 0x22 }

        // Minimal valid PFD v4 header with capacity=57, num_reserved=114, num_used=2 (PARAM.SFO + DATA.BIN)
        val pfdBytes = ByteArray(dev.celldroid.save.SavePfdEngine.PFD_FILE_BYTES)
        val buf = java.nio.ByteBuffer.wrap(pfdBytes).order(java.nio.ByteOrder.BIG_ENDIAN)
        buf.putLong(0x00, dev.celldroid.save.SavePfdEngine.PFD_MAGIC_BE)
        buf.putLong(0x08, 4L)
        buf.putLong(0x60, 57L)
        buf.putLong(0x68, 114L)
        buf.putLong(0x70, 2L)
        for (b in 0 until 57) buf.putLong(0x78 + b * 8, 114L)
        val entryTableOff = 0x60 + 24 + 57 * 8
        fun bucketOf(name: String): Int {
            var hash = 0UL
            for (ch in name.toByteArray(Charsets.US_ASCII)) {
                hash = (hash shl 5) - hash + (ch.toInt() and 0xFF).toULong()
            }
            return (hash % 57UL).toInt()
        }
        val bSfo = bucketOf("PARAM.SFO")
        val bData = bucketOf("DATA.BIN")
        fun linkEntry(slot: Int, name: String, bucket: Int, size: Long) {
            val prev = buf.getLong(0x78 + bucket * 8)
            buf.putLong(0x78 + bucket * 8, slot.toLong())
            val pos = entryTableOff + slot * 272
            buf.putLong(pos, prev)
            name.toByteArray(Charsets.US_ASCII).copyInto(pfdBytes, pos + 8)
            buf.putLong(pos + 0x108, size)
        }
        linkEntry(0, "PARAM.SFO", bSfo, sfoBytes.size.toLong())
        linkEntry(1, "DATA.BIN", bData, dataBytes.size.toLong())

        File(origDir, "PARAM.PFD").writeBytes(pfdBytes)
        File(origDir, "PARAM.SFO").writeBytes(sfoBytes)
        File(origDir, "DATA.BIN").writeBytes(dataBytes)
        File(origDir, "ICON0.PNG").writeBytes(origIcon)

        // Valid stage: only unlisted ICON0.PNG changes
        File(prepDir, "PARAM.PFD").writeBytes(pfdBytes)
        File(prepDir, "PARAM.SFO").writeBytes(sfoBytes)
        File(prepDir, "DATA.BIN").writeBytes(dataBytes)
        File(prepDir, "ICON0.PNG").writeBytes(newIcon)
        SaveToolsController.verifyKeylessUnprotectedMediaStage(origDir, prepDir)

        // Tampered PARAM.PFD rejected
        File(prepDir, "PARAM.PFD").writeBytes(pfdBytes.copyOf().also { it[0x10] = 0x7F })
        try {
            SaveToolsController.verifyKeylessUnprotectedMediaStage(origDir, prepDir)
            fail("Esperava INTEGRITY_FAILED ao mutar PARAM.PFD")
        } catch (err: SaveKitException) {
            assertEquals(SaveErrorCode.INTEGRITY_FAILED, err.code)
        }
        File(prepDir, "PARAM.PFD").writeBytes(pfdBytes)

        // Tampered PARAM.SFO rejected
        File(prepDir, "PARAM.SFO").writeBytes(sfoBytes.copyOf().also { it[7] = 0x09 })
        try {
            SaveToolsController.verifyKeylessUnprotectedMediaStage(origDir, prepDir)
            fail("Esperava INTEGRITY_FAILED ao mutar PARAM.SFO")
        } catch (err: SaveKitException) {
            assertEquals(SaveErrorCode.INTEGRITY_FAILED, err.code)
        }
        File(prepDir, "PARAM.SFO").writeBytes(sfoBytes)

        // Tampered protected file rejected
        File(prepDir, "DATA.BIN").writeBytes(dataBytes.copyOf().also { it[0] = 0x55 })
        try {
            SaveToolsController.verifyKeylessUnprotectedMediaStage(origDir, prepDir)
            fail("Esperava INTEGRITY_FAILED ao mutar arquivo listado no PFD")
        } catch (err: SaveKitException) {
            assertEquals(SaveErrorCode.INTEGRITY_FAILED, err.code)
        }
    }

    @Test
    fun waveCB02B03AndM03ZeroReflectionNoResIdLeakAndBoundedDirStream() = runBlocking {
        // B02: SaveToolsController de produção não pode conter reflexão sobre RawDocumentFile / mFile.
        val controllerSrc = projectRoot()
            .resolve("app/src/withSaveTools/kotlin/dev/celldroid/kit/ui/screens/savetools/SaveToolsController.kt")
            .readText()
        assertFalse("RAW_DOCUMENT_FILE_CLASS_NAME deve ser removido", controllerSrc.contains("RAW_DOCUMENT_FILE_CLASS_NAME"))
        assertFalse("Reflexão getDeclaredField(\"mFile\") deve ser removida", controllerSrc.contains("getDeclaredField(\"mFile\")"))

        // B03: Fallback padrão de stringResolver nunca pode vazar 'res#' nem argumentos crus quando Resources falha.
        val filesDir = tmp.newFolder("b03_files")
        val cacheDir = tmp.newFolder("b03_cache")
        val outDir = tmp.newFolder("b03_out")
        val journalDir = tmp.newFolder("b03_journal")
        val brokenResContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
            override fun getCacheDir(): File = cacheDir
        }
        val fallbackText = SaveToolsController.resolveAndroidStringSafe(
            context = brokenResContext,
            resId = 0x7F120001,
            args = arrayOf("RAW_ARG_SECRET_999"),
        )
        assertTrue(fallbackText.isNotBlank())
        assertFalse("Fallback jamais pode conter res#", fallbackText.contains("res#", ignoreCase = true))
        assertFalse("Fallback jamais pode expor argumentos crus", fallbackText.contains("RAW_ARG_SECRET_999"))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = InMemoryPkgPreferencesStore()
            store.updatePreferences { it.copy(defaultOutputDir = outDir.absolutePath) }
            val controller = SaveToolsController(
                context = brokenResContext,
                scope = scope,
                preferencesStore = store,
                storageAccessManager = StorageAccessManager(brokenResContext),
                consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                taskCoordinator = PkgTaskCoordinator(scope, store),
                saveVault = InMemorySaveProfileVault(),
                ioDispatcher = Dispatchers.IO,
                journalDir = journalDir,
            )
            val (uiErr, _) = controller.formatErrorForUi(
                SaveKitException(SaveErrorCode.IO_ERROR),
                isDebugBuild = false,
            )
            assertFalse(uiErr.contains("res#", ignoreCase = true))

            // M03: Diretório local com mais de MAX_LIBRARY_DIR_ENTRIES (4096) é barrado imediatamente em streaming.
            val hugeDir = tmp.newFolder("m03_huge_dir")
            for (i in 0..4_100) {
                File(hugeDir, "entry_$i.tmp").createNewFile()
            }
            controller.openSaveLibraryFolder(hugeDir)
            var waited = 0
            while (controller.session.value.library.isScanning && waited < 200) {
                kotlinx.coroutines.delay(15L)
                waited++
            }
            assertFalse(controller.session.value.library.isScanning)
            assertFalse("Diretório acima de 4096 entradas não deve carregar biblioteca", controller.session.value.library.isLoaded)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cR01PruneAndValidationFailClosedWithoutDeletingNamelessMissingUriOrIndeterminateDocs() {
        val backingDir = tmp.newFolder("cr01_saf_backing")
        val validSfo = File(backingDir, "PARAM.SFO").apply { writeText("sfo-ok") }
        val staleSibling = File(backingDir, "OLD_STALE.BIN").apply { writeText("stale") }
        val sfoDigest = SaveToolsController.computeFileDigestOnDisk(validSfo)
        val expectedInventory = mapOf("PARAM.SFO" to sfoDigest)

        class BrokenSafFile(
            private val docName: String?,
            private val reportIsFile: Boolean,
            private val reportIsDir: Boolean,
            private val missingUri: Boolean = false,
            val deleteCalled: AtomicBoolean = AtomicBoolean(false),
        ) : File(backingDir, "broken_placeholder") {
            override fun getName(): String? = docName
            override fun isDirectory(): Boolean = reportIsDir
            override fun isFile(): Boolean = reportIsFile
            override fun lastModified(): Long = 0L
            override fun length(): Long = 0L
            override fun canRead(): Boolean = !missingUri
            override fun canWrite(): Boolean = true
            override fun delete(): Boolean {
                deleteCalled.set(true)
                return true
            }
            override fun exists(): Boolean = true
            override fun listFiles(): Array<File>? = emptyArray()
            override fun renameTo(dest: File): Boolean = false
        }

        // Wrapper cujo hasValidSafDocumentUriDefault passa (delegando para DocumentFile.fromFile) mas muta nome/tipo:
        val dummyBackingFile = tmp.newFile("cr01_dummy.bin").apply { writeText("x") }
        val realRawDoc = DocumentFile.fromFile(dummyBackingFile)

        val malformedCases = listOf(
            "null-name" to BrokenSafFile(docName = null, reportIsFile = true, reportIsDir = false),
            "blank-name" to BrokenSafFile(docName = "   ", reportIsFile = true, reportIsDir = false),
            "missing-uri" to BrokenSafFile(docName = "MISSING_URI.BIN", reportIsFile = true, reportIsDir = false, missingUri = true),
            "indeterminate-type" to BrokenSafFile(docName = "UNKNOWN_TYPE.BIN", reportIsFile = false, reportIsDir = false),
        )
        assertTrue(SaveToolsController.hasValidSafDocumentUriDefault(realRawDoc))
        assertTrue(SaveToolsController.hasValidSafDocumentUriDefault(DocumentFile.fromFile(malformedCases[0].second)))
        assertFalse(SaveToolsController.hasValidSafDocumentUriDefault(DocumentFile.fromFile(malformedCases[2].second)))

        for ((label, brokenChild) in malformedCases) {
            val compositeDir = DocumentFile.fromFile(
                object : File(backingDir.path) {
                    override fun listFiles(): Array<File>? = arrayOf(validSfo, staleSibling, brokenChild)
                    override fun delete(): Boolean = false
                    override fun renameTo(dest: File): Boolean = false
                },
            )
            try {
                SaveToolsController.pruneUnexpectedSafEntriesFromInventory(
                    safDir = compositeDir,
                    expectedInventory = expectedInventory,
                )
                fail("pruneUnexpectedSafEntriesFromInventory deveria falhar fechado em $label")
            } catch (err: SaveKitException) {
                assertEquals("Código esperado em $label", SaveErrorCode.IO_ERROR, err.code)
            }
            assertFalse("Documento malformado ($label) jamais pode ser apagado", brokenChild.deleteCalled.get())
            assertTrue("Irmão legítimo/residual não deve ser apagado antes da pré-validação ($label)", staleSibling.isFile)

            try {
                SaveToolsController.pruneUnexpectedSafEntries(
                    safDir = compositeDir,
                    localDir = backingDir,
                )
                fail("pruneUnexpectedSafEntries deveria falhar fechado em $label")
            } catch (err: SaveKitException) {
                assertEquals("Código esperado em pruneUnexpectedSafEntries ($label)", SaveErrorCode.IO_ERROR, err.code)
            }
            assertFalse("Documento malformado ($label) jamais pode ser apagado em pruneUnexpectedSafEntries", brokenChild.deleteCalled.get())
        }
    }

    @Test
    fun aR04A05M07AndQa3M7rHexLowercasePfdAuxSubdirsExactCasingAndConsoleSessionFlag() = runBlocking {
        val sfid = ByteArray(16) { (0x29 + it).toByte() }
        val pfdKeys = PfdKeyMaterial(
            sysconManagerKey16 = ByteArray(16) { (0x11 + it * 3).toByte() },
            keygenKey20 = ByteArray(20) { (0x22 + it * 5).toByte() },
            sfoHashKey20 = ByteArray(20) { (0x33 + it * 7).toByte() },
            discHashKey20 = ByteArray(20) { (0x44 + it * 9).toByte() },
            consoleId16 = ByteArray(16) { (0x55 + it * 3).toByte() },
            authId8 = ByteArray(8) { (0x66 + it * 11).toByte() },
            entryPaddingConstants4 = ByteArray(4) { (0x0B + it * 2).toByte() },
            secureFileIdsByPrefix = mapOf("BLES00888" to sfid),
        )

        // Constrói save com nomes físicos em minúsculas (param.sfo, param.pfd, savedata.dat, extra.bin) + subpastas auxiliares!
        val plainSrc = tmp.newFolder("ar05_plain_src")
        File(plainSrc, "param.sfo").writeBytes(buildMinimalConsoleSfo("BLES00888-SAVE", copyProtected = true))
        val origProtectedPlain = ByteArray(128) { (it * 7 + 3).toByte() }
        File(plainSrc, "savedata.dat").writeBytes(origProtectedPlain)
        val origUnprotected = ByteArray(64) { (0x40 + it).toByte() }
        File(plainSrc, "extra.bin").writeBytes(origUnprotected)
        val auxSub1 = File(plainSrc, "aux_sub").apply { mkdirs() }
        val auxReplayBytes = ByteArray(257) { (0xA5 xor it).toByte() }
        File(auxSub1, "replay.bin").writeBytes(auxReplayBytes)
        val auxNested = File(auxSub1, "deep_cache").apply { mkdirs() }
        val auxNestedBytes = "nested-aux-payload-byte-for-byte".encodeToByteArray()
        File(auxNested, "state.dat").writeBytes(auxNestedBytes)
        File(plainSrc, "empty_aux_dir").mkdirs()

        // 1) A-R05 + M-R07: encryptAndUpdatePfd, unlockCopyProtection e resignSave preservam subpastas e casing exato!
        val encryptedDir = File(tmp.newFolder("ar05_enc_parent"), "BLES00888-SAVE")
        SavePfdEngine.encryptAndUpdatePfd(
            sourceDir = plainSrc,
            destDir = encryptedDir,
            keys = pfdKeys,
            protectedFileNames = setOf("savedata.dat", "extra.bin"),
            version = 4,
        )
        // Renomeia PARAM.PFD -> param.pfd e restaura arquivos planos para testar preservação de param.pfd minúsculo
        // e manutenção de extra.bin listado no PFD (com discHash) para re-assinatura hexSaveInPlace!
        val signedLowerDir = File(tmp.newFolder("ar05_signed_parent"), "BLES00888-SAVE")
        val tmpLowerPfd = File(encryptedDir, "param.pfd.tmp")
        assertTrue(File(encryptedDir, "PARAM.PFD").renameTo(tmpLowerPfd))
        assertTrue(tmpLowerPfd.renameTo(File(encryptedDir, "param.pfd")))
        File(plainSrc, "savedata.dat").copyTo(File(encryptedDir, "savedata.dat"), overwrite = true)
        File(plainSrc, "extra.bin").copyTo(File(encryptedDir, "extra.bin"), overwrite = true)
        SavePfdEngine.encryptAndUpdatePfd(
            sourceDir = encryptedDir,
            destDir = signedLowerDir,
            keys = pfdKeys,
            protectedFileNames = setOf("savedata.dat"),
            version = 4,
        )
        assertEquals(
            listOf("aux_sub", "empty_aux_dir", "extra.bin", "param.pfd", "param.sfo", "savedata.dat"),
            signedLowerDir.listFiles()!!.map { it.name }.sorted(),
        )
        assertArrayEquals(auxReplayBytes, File(signedLowerDir, "aux_sub/replay.bin").readBytes())
        assertArrayEquals(auxNestedBytes, File(signedLowerDir, "aux_sub/deep_cache/state.dat").readBytes())
        assertTrue(File(signedLowerDir, "empty_aux_dir").isDirectory)

        val unlockedLowerDir = File(tmp.newFolder("ar05_unlocked_parent"), "BLES00888-SAVE")
        SavePfdEngine.unlockCopyProtection(signedLowerDir, unlockedLowerDir, pfdKeys)
        assertEquals(
            listOf("aux_sub", "empty_aux_dir", "extra.bin", "param.pfd", "param.sfo", "savedata.dat"),
            unlockedLowerDir.listFiles()!!.map { it.name }.sorted(),
        )
        assertFalse(SaveSfoDocument.parse(File(unlockedLowerDir, "param.sfo").readBytes()).isCopyProtected)
        assertArrayEquals(auxReplayBytes, File(unlockedLowerDir, "aux_sub/replay.bin").readBytes())
        assertArrayEquals(auxNestedBytes, File(unlockedLowerDir, "aux_sub/deep_cache/state.dat").readBytes())
        assertTrue(File(unlockedLowerDir, "empty_aux_dir").isDirectory)
        assertTrue(SavePfdEngine.verifyDirectory(unlockedLowerDir, pfdKeys).isFullyVerified)

        val newOwnerIdps = ByteArray(16) { 0x77 }
        val owner = SaveOwnerProfile(
            id = "owner-ar05",
            label = "Owner AR05",
            userId = 3u,
            accountIdAsciiHex = "1122334455667788",
            psid = ByteArray(16) { 0x33 },
            idps = newOwnerIdps,
        )
        val resignedLowerDir = File(tmp.newFolder("ar05_resigned_parent"), "BLES00888-SAVE")
        SavePfdEngine.resignSave(unlockedLowerDir, resignedLowerDir, owner, pfdKeys, unlockCopyProtection = true)
        assertEquals(
            listOf("aux_sub", "empty_aux_dir", "extra.bin", "param.pfd", "param.sfo", "savedata.dat"),
            resignedLowerDir.listFiles()!!.map { it.name }.sorted(),
        )
        assertArrayEquals(auxReplayBytes, File(resignedLowerDir, "aux_sub/replay.bin").readBytes())
        assertArrayEquals(auxNestedBytes, File(resignedLowerDir, "aux_sub/deep_cache/state.dat").readBytes())
        assertTrue(File(resignedLowerDir, "empty_aux_dir").isDirectory)

        val verifyOwnerKeys = PfdKeyMaterial(
            sysconManagerKey16 = pfdKeys.sysconManagerKey16,
            keygenKey20 = pfdKeys.keygenKey20,
            sfoHashKey20 = pfdKeys.sfoHashKey20,
            discHashKey20 = pfdKeys.discHashKey20,
            consoleId16 = newOwnerIdps,
            authId8 = pfdKeys.authId8,
            entryPaddingConstants4 = pfdKeys.entryPaddingConstants4,
            secureFileIdsByPrefix = mapOf("BLES00888" to sfid),
        )
        assertTrue(SavePfdEngine.verifyDirectory(resignedLowerDir, verifyOwnerKeys).isFullyVerified)

        // Symlink dentro de subpasta auxiliar é rejeitado imediatamente com SYMLINK_REJECTED!
        val symlinkSaveDir = File(tmp.newFolder("ar05_symlink_test"), "BLES00888-SAVE")
        SaveToolsController.copyDirectoryTreeVerifiedOnDisk(resignedLowerDir, symlinkSaveDir)
        val outsideSecret = tmp.newFile("outside_secret.bin").apply { writeText("secret") }
        val auxLink = File(symlinkSaveDir, "aux_sub/evil_link.bin")
        if (runCatching { Files.createSymbolicLink(auxLink.toPath(), outsideSecret.toPath()); true }.getOrDefault(false)) {
            val rejectedOut = File(tmp.newFolder("ar05_symlink_out"), "BLES00888-SAVE")
            try {
                SavePfdEngine.resignSave(symlinkSaveDir, rejectedOut, owner, verifyOwnerKeys)
                fail("Symlink em subpasta auxiliar deveria lançar SYMLINK_REJECTED")
            } catch (expected: SaveKitException) {
                assertEquals(SaveErrorCode.SYMLINK_REJECTED, expected.code)
            }
        }

        // 2) A-R04 + QA3R2-M7-R via SaveToolsController:
        val filesDir = tmp.newFolder("ar04_files")
        val cacheDir = tmp.newFolder("ar04_cache")
        val outDir = tmp.newFolder("ar04_out")
        val journalDir = tmp.newFolder("ar04_journal")
        val testContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
            override fun getCacheDir(): File = cacheDir
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = InMemoryPkgPreferencesStore()
            store.updatePreferences { it.copy(defaultOutputDir = outDir.absolutePath) }
            val vault = InMemorySaveProfileVault()
            vault.putFormatKey(SaveKeySlot.PFD_SYSCON_MANAGER_16, verifyOwnerKeys.sysconManagerKey16)
            vault.putFormatKey(SaveKeySlot.PFD_KEYGEN_20, verifyOwnerKeys.keygenKey20)
            vault.putFormatKey(SaveKeySlot.PFD_SFO_HASH_20, verifyOwnerKeys.sfoHashKey20)
            vault.putFormatKey(SaveKeySlot.PFD_DISC_HASH_20, verifyOwnerKeys.discHashKey20!!)
            vault.putFormatKey(SaveKeySlot.PFD_ENTRY_PAD_4, verifyOwnerKeys.entryPaddingConstants4!!)
            vault.putFormatKey(SaveKeySlot.PFD_AUTH_ID_8, verifyOwnerKeys.authId8!!)
            vault.putSecureFileId("BLES00888", sfid)
            vault.upsertProfile(
                SavedConsoleProfile(
                    id = "owner-ar04",
                    label = "Owner AR04",
                    userId8 = "00000003",
                    accountIdHex16 = "1122334455667788",
                    psidHex32 = "33".repeat(16),
                    idpsHex32 = "77".repeat(16),
                ),
                makeActive = true,
            )

            val coordinator = PkgTaskCoordinator(scope, store)
            val controller = SaveToolsController(
                context = testContext,
                scope = scope,
                preferencesStore = store,
                storageAccessManager = StorageAccessManager(testContext),
                consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                taskCoordinator = coordinator,
                saveVault = vault,
                ioDispatcher = Dispatchers.IO,
                journalDir = journalDir,
                httpGetTransport = { _, _ ->
                    200 to """<form><input name="idps1" value="0000000100850009"/><input name="idps2" value="1000000000000001"/><input name="psid1" value="2000000000000002"/><input name="psid2" value="3000000000000003"/></form>"""
                },
                stringResolver = { _, _ -> "localized" },
            )

            suspend fun waitIdle() {
                var spins = 0
                while ((controller.session.value.isBusy || controller.session.value.isInspecting) && spins < 300) {
                    kotlinx.coroutines.delay(15L)
                    spins++
                }
            }

            // A-R04: Editar param.sfo no Hex Editor em pasta com param.pfd em minúsculas DEVE re-assinar param.pfd!
            val hexSaveDir = File(tmp.newFolder("ar04_hex_dir"), "BLES00888-SAVE")
            SaveToolsController.copyDirectoryTreeVerifiedOnDisk(resignedLowerDir, hexSaveDir)
            val pfdBeforeHex = File(hexSaveDir, "param.pfd").readBytes()
            val sfoTarget = File(hexSaveDir, "param.sfo")
            val titleOffset = sfoTarget.readBytes().let { raw ->
                val needle = "Test Title".encodeToByteArray()
                (0..raw.size - needle.size).first { idx ->
                    needle.indices.all { k -> raw[idx + k] == needle[k] }
                }.toLong()
            }

            controller.openLocalSaveFolder(hexSaveDir)
            waitIdle()
            controller.openHexEditorSubScreen(sfoTarget, initialOffset = titleOffset)
            waitIdle()
            controller.hexWriteBytesAt(titleOffset, "48657854") // "HexT"
            waitIdle()
            controller.hexSaveInPlace()
            assertTrue("hexSaveInPlace deve pedir confirmação", controller.session.value.pendingConfirmation != null)
            controller.confirmPendingOverwrite()
            waitIdle()

            assertTrue("param.pfd minúsculo deve ser preservado", File(hexSaveDir, "param.pfd").isFile)
            assertFalse("param.pfd deve ter sido re-assinado após edição hex", File(hexSaveDir, "param.pfd").readBytes().contentEquals(pfdBeforeHex))
            assertTrue(
                "Diretório com param.pfd minúsculo deve permanecer criptograficamente válido após hexSaveInPlace",
                SavePfdEngine.verifyDirectory(hexSaveDir, verifyOwnerKeys).isFullyVerified,
            )
            assertArrayEquals("Subpasta auxiliar preservada após hexSaveInPlace", auxReplayBytes, File(hexSaveDir, "aux_sub/replay.bin").readBytes())

            // Conflito de caixa (param.pfd + PARAM.PFD) deve ser recusado sem sobrescrever!
            val conflictDir = File(tmp.newFolder("ar04_conflict"), "BLES00888-SAVE")
            SaveToolsController.copyDirectoryTreeVerifiedOnDisk(hexSaveDir, conflictDir)
            File(conflictDir, "PARAM.PFD").writeBytes(File(conflictDir, "param.pfd").readBytes())
            if (conflictDir.listFiles()!!.count { it.name.equals("PARAM.PFD", ignoreCase = true) } == 2) {
                controller.openHexEditorSubScreen(File(conflictDir, "param.sfo"), initialOffset = titleOffset)
                waitIdle()
                controller.hexSaveInPlace()
                assertNull("Conflito de caixa param.pfd + PARAM.PFD deve bloquear confirmação", controller.session.value.pendingConfirmation)
            }

            // QA3R2-M7-R: Operação local -> requiresConsoleSession = false; Operação remota PS3 -> requiresConsoleSession = true!
            controller.backupFolderToZip(hexSaveDir)
            waitIdle()
            assertEquals(false, coordinator.lastFinishedTask.value?.requiresConsoleSession)

            val remoteConsole = ConsoleProfile(id = "con-m7r", name = "PS3", host = "127.0.0.1", port = 8080)
            controller.captureConsoleProfileOverNetwork(remoteConsole)
            waitIdle()
            assertEquals(true, coordinator.lastFinishedTask.value?.requiresConsoleSession)
        } finally {
            scope.cancel()
            owner.clear()
            pfdKeys.clear()
            verifyOwnerKeys.clear()
        }
    }

    @Test
    fun wave3cCR01SafCursorMidSubtreeExceptionExtraErrorAndExtraLoadingAbortWithZeroDeletions() {
        val safBacking = tmp.newFolder("w3c_cr01_saf_tree")
        val sfoFile = File(safBacking, "PARAM.SFO").apply { writeText("sfo-v2") }
        val staleRootEarly = File(safBacking, "STALE_ROOT_EARLY.BIN").apply { writeText("stale-root") }
        val subEarly = File(safBacking, "AA_SUB_FIRST").apply { mkdirs() }
        val staleSubEarly = File(subEarly, "STALE_EARLY.BIN").apply { writeText("stale-sub-early") }
        val subFail = File(safBacking, "ZZ_SUB_FAIL").apply { mkdirs() }
        val keepInSubFail = File(subFail, "PAYLOAD.BIN").apply { writeText("important-payload") }
        val staleInSubFail = File(subFail, "OLD_EXTRA.BIN").apply { writeText("stale-in-zz") }

        val localExpectedDir = tmp.newFolder("w3c_cr01_local_expected")
        File(localExpectedDir, "PARAM.SFO").writeText("sfo-v2")
        File(localExpectedDir, "ZZ_SUB_FAIL").mkdirs()
        File(localExpectedDir, "ZZ_SUB_FAIL/PAYLOAD.BIN").writeText("important-payload")

        val expectedInventory = SaveToolsController.computeDirectoryInventoryOnDisk(localExpectedDir)
        val expectedDirs = SaveToolsController.collectDirectoryRelPathsOnDisk(localExpectedDir)
        val dummyContext = ContextWrapper(null)

        data class CursorRow(
            val docId: String,
            val displayName: String,
            val mimeType: String,
            val sizeBytes: Long,
            val backingDoc: DocumentFile,
        )

        fun buildProxyCursor(
            rows: List<CursorRow>,
            throwAtMoveIndex: Int = -1,
            closedCounter: AtomicInteger,
        ): Cursor {
            var pos = -1
            var isClosed = false
            return Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "moveToNext" -> {
                        val nextIdx = pos + 1
                        if (throwAtMoveIndex >= 0 && nextIdx == throwAtMoveIndex) {
                            throw IllegalStateException("Simulated SAF provider mid-subtree failure")
                        }
                        if (nextIdx < rows.size) {
                            pos = nextIdx
                            true
                        } else {
                            pos = rows.size
                            false
                        }
                    }
                    "isNull" -> false
                    "getString" -> {
                        val r = rows[pos]
                        when (args[0] as Int) {
                            0 -> r.docId
                            1 -> r.displayName
                            2 -> r.mimeType
                            else -> null
                        }
                    }
                    "getLong" -> {
                        val r = rows[pos]
                        when (args[0] as Int) {
                            3 -> r.sizeBytes
                            4 -> 1_700_000_000_000L
                            else -> 0L
                        }
                    }
                    "getInt" -> 0
                    "close" -> {
                        if (!isClosed) {
                            isClosed = true
                            closedCounter.incrementAndGet()
                        }
                        null
                    }
                    "isClosed" -> isClosed
                    "getExtras" -> null
                    "getCount" -> rows.size
                    "getPosition" -> pos
                    else -> when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Long.TYPE -> 0L
                        else -> null
                    }
                }
            } as Cursor
        }

        val docMap = HashMap<String, DocumentFile>()
        fun rowsForDirectory(dir: File, prefixId: String): List<CursorRow> {
            val children = dir.listFiles().orEmpty().sortedBy { it.name }
            return children.map { child ->
                val id = "$prefixId/${child.name}"
                val doc = DocumentFile.fromFile(child)
                docMap[id] = doc
                CursorRow(
                    docId = id,
                    displayName = child.name,
                    mimeType = if (child.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream",
                    sizeBytes = if (child.isFile) child.length() else 0L,
                    backingDoc = doc,
                )
            }
        }

        val rootDoc = DocumentFile.fromFile(safBacking)
        val closedCursors = AtomicInteger(0)

        fun assertAllSafFilesUntouched(scenario: String) {
            assertTrue("PARAM.SFO intacto ($scenario)", sfoFile.isFile)
            assertTrue("STALE_ROOT_EARLY.BIN não pode ser apagado antes de validar toda a subárvore ($scenario)", staleRootEarly.isFile)
            assertTrue("AA_SUB_FIRST/STALE_EARLY.BIN não pode ser apagado quando irmão posterior falha ($scenario)", staleSubEarly.isFile)
            assertTrue("ZZ_SUB_FAIL/PAYLOAD.BIN intacto ($scenario)", keepInSubFail.isFile)
            assertTrue("ZZ_SUB_FAIL/OLD_EXTRA.BIN intacto ($scenario)", staleInSubFail.isFile)
        }

        // 1) Exceção no meio da iteração do cursor de ZZ_SUB_FAIL -> aborta com IO_ERROR e ZERO exclusões!
        val midThrowOpener: (
            android.content.Context,
            android.net.Uri?,
            DocumentFile,
            android.os.CancellationSignal?,
            ((() -> Unit) -> Unit),
        ) -> Pair<Iterator<SaveToolsController.SafQueriedEntry>, java.io.Closeable>? = { ctx, _, dir, _, _ ->
            val name = dir.name.orEmpty()
            val backingDir = when (name) {
                safBacking.name -> safBacking
                "AA_SUB_FIRST" -> subEarly
                "ZZ_SUB_FAIL" -> subFail
                else -> throw IllegalStateException("Unexpected dir: $name")
            }
            val rows = rowsForDirectory(backingDir, name)
            val cursor = buildProxyCursor(
                rows = rows,
                throwAtMoveIndex = if (name == "ZZ_SUB_FAIL") 1 else -1,
                closedCounter = closedCursors,
            )
            SaveToolsController.openSafChildrenIteratorFromCursor(
                cursor = cursor,
                context = ctx,
                buildChildUriString = { id -> "content://saf.test/tree/root/document/$id" },
                resolveBackingDocument = { id -> docMap[id] },
            )
        }

        try {
            SaveToolsController.pruneUnexpectedSafEntriesFromInventory(
                safDir = rootDoc,
                expectedInventory = expectedInventory,
                expectedDirRelPaths = expectedDirs,
                context = dummyContext,
                queryOpener = midThrowOpener,
            )
            fail("Esperava IO_ERROR quando o cursor lança exceção no meio da subárvore")
        } catch (err: SaveKitException) {
            assertEquals(SaveErrorCode.IO_ERROR, err.code)
        }
        assertAllSafFilesUntouched("mid-subtree-exception-inventory")

        try {
            SaveToolsController.pruneUnexpectedSafEntries(
                safDir = rootDoc,
                localDir = localExpectedDir,
                context = dummyContext,
                queryOpener = midThrowOpener,
            )
            fail("Esperava IO_ERROR em pruneUnexpectedSafEntries quando o cursor falha")
        } catch (err: SaveKitException) {
            assertEquals(SaveErrorCode.IO_ERROR, err.code)
        }
        assertAllSafFilesUntouched("mid-subtree-exception-local")

        // 2) EXTRA_LOADING == true sinalizado pelo provedor na subpasta -> aborta com IO_ERROR e ZERO exclusões!
        val extraLoadingOpener: (
            android.content.Context,
            android.net.Uri?,
            DocumentFile,
            android.os.CancellationSignal?,
            ((() -> Unit) -> Unit),
        ) -> Pair<Iterator<SaveToolsController.SafQueriedEntry>, java.io.Closeable>? = { ctx, _, dir, _, _ ->
            val name = dir.name.orEmpty()
            val backingDir = when (name) {
                safBacking.name -> safBacking
                "AA_SUB_FIRST" -> subEarly
                else -> subFail
            }
            val cursor = buildProxyCursor(rowsForDirectory(backingDir, name), closedCounter = closedCursors)
            SaveToolsController.openSafChildrenIteratorFromCursor(
                cursor = cursor,
                context = ctx,
                buildChildUriString = { id -> "content://saf.test/tree/root/document/$id" },
                resolveBackingDocument = { id -> docMap[id] },
                readExtraLoading = { name == "ZZ_SUB_FAIL" },
            )
        }
        try {
            SaveToolsController.pruneUnexpectedSafEntriesFromInventory(
                safDir = rootDoc,
                expectedInventory = expectedInventory,
                expectedDirRelPaths = expectedDirs,
                context = dummyContext,
                queryOpener = extraLoadingOpener,
            )
            fail("Esperava IO_ERROR quando cursor sinaliza EXTRA_LOADING=true")
        } catch (err: SaveKitException) {
            assertEquals(SaveErrorCode.IO_ERROR, err.code)
        }
        assertAllSafFilesUntouched("extra-loading")

        // 3) EXTRA_ERROR não-vazio sinalizado pelo provedor (na abertura e ao final de linhas parciais) -> ZERO exclusões!
        for (errorOnlyAtEnd in listOf(false, true)) {
            val extraErrorOpener: (
                android.content.Context,
                android.net.Uri?,
                DocumentFile,
                android.os.CancellationSignal?,
                ((() -> Unit) -> Unit),
            ) -> Pair<Iterator<SaveToolsController.SafQueriedEntry>, java.io.Closeable>? = { ctx, _, dir, _, _ ->
                val name = dir.name.orEmpty()
                val backingDir = when (name) {
                    safBacking.name -> safBacking
                    "AA_SUB_FIRST" -> subEarly
                    else -> subFail
                }
                val rows = rowsForDirectory(backingDir, name)
                val cursor = buildProxyCursor(rows, closedCounter = closedCursors)
                SaveToolsController.openSafChildrenIteratorFromCursor(
                    cursor = cursor,
                    context = ctx,
                    buildChildUriString = { id -> "content://saf.test/tree/root/document/$id" },
                    resolveBackingDocument = { id -> docMap[id] },
                    readExtraError = { c ->
                        if (name == "ZZ_SUB_FAIL" && (!errorOnlyAtEnd || c.position >= rows.size)) {
                            "Provider incomplete listing"
                        } else {
                            null
                        }
                    },
                )
            }
            try {
                SaveToolsController.pruneUnexpectedSafEntriesFromInventory(
                    safDir = rootDoc,
                    expectedInventory = expectedInventory,
                    expectedDirRelPaths = expectedDirs,
                    context = dummyContext,
                    queryOpener = extraErrorOpener,
                )
                fail("Esperava IO_ERROR quando cursor sinaliza EXTRA_ERROR (atEnd=$errorOnlyAtEnd)")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            }
            assertAllSafFilesUntouched("extra-error-$errorOnlyAtEnd")
        }
        assertTrue("Todos os cursores abertos devem ser fechados", closedCursors.get() >= 8)

        // 4) Controle positivo: quando toda a subárvore valida limpa via cursor, a poda remove apenas os inesperados!
        val cleanOpener: (
            android.content.Context,
            android.net.Uri?,
            DocumentFile,
            android.os.CancellationSignal?,
            ((() -> Unit) -> Unit),
        ) -> Pair<Iterator<SaveToolsController.SafQueriedEntry>, java.io.Closeable>? = { ctx, _, dir, _, _ ->
            val name = dir.name.orEmpty()
            val backingDir = when (name) {
                safBacking.name -> safBacking
                "AA_SUB_FIRST" -> subEarly
                else -> subFail
            }
            val cursor = buildProxyCursor(rowsForDirectory(backingDir, name), closedCounter = closedCursors)
            SaveToolsController.openSafChildrenIteratorFromCursor(
                cursor = cursor,
                context = ctx,
                buildChildUriString = { id -> "content://saf.test/tree/root/document/$id" },
                resolveBackingDocument = { id -> docMap[id] },
            )
        }
        SaveToolsController.pruneUnexpectedSafEntriesFromInventory(
            safDir = rootDoc,
            expectedInventory = expectedInventory,
            expectedDirRelPaths = expectedDirs,
            context = dummyContext,
            queryOpener = cleanOpener,
        )
        assertTrue(sfoFile.isFile)
        assertTrue(keepInSubFail.isFile)
        assertFalse(staleRootEarly.exists())
        assertFalse(subEarly.exists())
        assertFalse(staleInSubFail.exists())
    }

    @Test
    fun wave3cAR05Global4096EntryBudgetRejectsEarlyInSavePfdEngineAndController() {
        val sfid = ByteArray(16) { (0x31 + it).toByte() }
        val pfdKeys = PfdKeyMaterial(
            sysconManagerKey16 = ByteArray(16) { (0x11 + it * 3).toByte() },
            keygenKey20 = ByteArray(20) { (0x22 + it * 5).toByte() },
            sfoHashKey20 = ByteArray(20) { (0x33 + it * 7).toByte() },
            discHashKey20 = ByteArray(20) { (0x44 + it * 9).toByte() },
            consoleId16 = ByteArray(16) { (0x55 + it * 3).toByte() },
            authId8 = ByteArray(8) { (0x66 + it * 11).toByte() },
            entryPaddingConstants4 = ByteArray(4) { (0x0B + it * 2).toByte() },
            secureFileIdsByPrefix = mapOf("BLES00888" to sfid),
        )
        try {
            val overflowDir = tmp.newFolder("w3c_ar05_overflow")
            File(overflowDir, "PARAM.SFO").writeBytes(buildMinimalConsoleSfo("BLES00888-SAVE", copyProtected = false))
            File(overflowDir, "SAVEDATA.DAT").writeBytes(ByteArray(32) { 0x12 })
            val auxSub = File(overflowDir, "AUX_MANY").apply { mkdirs() }
            // 3 entradas na raiz (PARAM.SFO, SAVEDATA.DAT, AUX_MANY) + 4094 arquivos vazios = 4097 (> 4096)!
            for (i in 0 until 4_094) {
                File(auxSub, "empty_$i.bin").createNewFile()
            }

            val rejectedPfdDest = File(tmp.newFolder("w3c_ar05_pfd_out"), "OUT_SAVE")
            try {
                SavePfdEngine.encryptAndUpdatePfd(
                    sourceDir = overflowDir,
                    destDir = rejectedPfdDest,
                    keys = pfdKeys,
                    protectedFileNames = setOf("SAVEDATA.DAT"),
                    version = 4,
                )
                fail("SavePfdEngine deveria rejeitar >4096 entradas com SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
            assertFalse("Diretório de saída não deve ser populado após rejeição precoce", rejectedPfdDest.exists())

            try {
                SaveToolsController.computeDirectoryInventoryOnDisk(overflowDir)
                fail("computeDirectoryInventoryOnDisk deveria rejeitar >4096 entradas com SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }

            try {
                SaveToolsController.collectDirectoryRelPathsOnDisk(overflowDir)
                fail("collectDirectoryRelPathsOnDisk deveria rejeitar >4096 entradas com SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }

            val rejectedCopyDest = File(tmp.newFolder("w3c_ar05_copy_out"), "COPY_SAVE")
            try {
                SaveToolsController.copyDirectoryTreeVerifiedOnDisk(overflowDir, rejectedCopyDest)
                fail("copyDirectoryTreeVerifiedOnDisk deveria rejeitar >4096 entradas com SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
            assertFalse("copyDirectoryTreeVerifiedOnDisk não deve criar destino ao estourar orçamento", rejectedCopyDest.exists())
        } finally {
            pfdKeys.clear()
        }
    }

    @Test
    fun wave3cQa3B6LibraryZeroAndPluralCountersAcrossEnPtBrAndEs() {
        val root = projectRoot()
        val saveRes = root.resolve("app/src/withSaveTools/res")
        val openTabSrc = root
            .resolve("app/src/withSaveTools/kotlin/dev/celldroid/kit/ui/screens/savetools/SaveOpenTabScreen.kt")
            .readText()
        assertFalse(
            "SaveOpenTabScreen não pode usar .split(\" · \") para quebrar linha de resumo",
            openTabSrc.contains(".split(\" · \")"),
        )

        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        fun readStrings(xmlFile: File): Map<String, String> {
            val nodes = parser.parse(xmlFile).getElementsByTagName("string")
            val map = LinkedHashMap<String, String>(nodes.length)
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                map[n.attributes.getNamedItem("name").nodeValue] = n.textContent
            }
            return map
        }
        fun readPlurals(xmlFile: File): Map<String, Map<String, String>> {
            val nodes = parser.parse(xmlFile).getElementsByTagName("plurals")
            val out = LinkedHashMap<String, Map<String, String>>(nodes.length)
            for (i in 0 until nodes.length) {
                val pNode = nodes.item(i)
                val pName = pNode.attributes.getNamedItem("name").nodeValue
                val items = LinkedHashMap<String, String>()
                val children = pNode.childNodes
                for (j in 0 until children.length) {
                    val c = children.item(j)
                    if (c.nodeName == "item") {
                        val qty = c.attributes.getNamedItem("quantity").nodeValue
                        assertFalse("quantity=\"zero\" não funciona em pt-BR/EN/ES no Android ($pName)", qty == "zero")
                        items[qty] = c.textContent
                    }
                }
                out[pName] = items
            }
            return out
        }

        val enStrings = readStrings(saveRes.resolve("values/strings.xml"))
        val ptStrings = readStrings(saveRes.resolve("values-pt-rBR/strings.xml"))
        val esStrings = readStrings(saveRes.resolve("values-es/strings.xml"))
        val enPlurals = readPlurals(saveRes.resolve("values/strings.xml"))
        val ptPlurals = readPlurals(saveRes.resolve("values-pt-rBR/strings.xml"))
        val esPlurals = readPlurals(saveRes.resolve("values-es/strings.xml"))

        assertEquals(enStrings.keys, ptStrings.keys)
        assertEquals(enStrings.keys, esStrings.keys)
        assertEquals(enPlurals.keys, ptPlurals.keys)
        assertEquals(enPlurals.keys, esPlurals.keys)

        // Nenhum save_lib_* em string ou plurals pode conter "(s)".
        for ((lang, sMap) in listOf("en" to enStrings, "pt-BR" to ptStrings, "es" to esStrings)) {
            for ((k, v) in sMap) {
                if (k.startsWith("save_lib_")) {
                    assertFalse("Proibido '(s)' em $lang:$k = \"$v\"", v.contains("(s)", ignoreCase = true))
                }
            }
        }
        for ((lang, pMap) in listOf("en" to enPlurals, "pt-BR" to ptPlurals, "es" to esPlurals)) {
            for ((pKey, qMap) in pMap) {
                assertTrue("Plural $lang:$pKey deve ter 'one'", "one" in qMap)
                assertTrue("Plural $lang:$pKey deve ter 'other'", "other" in qMap)
                for ((qty, v) in qMap) {
                    assertFalse("Proibido '(s)' em $lang:$pKey[$qty] = \"$v\"", v.contains("(s)", ignoreCase = true))
                }
            }
        }

        // Simula fielmente a regra CLDR do Android (onde pt-BR mapeia 0 e 1 para "one", enquanto EN e ES mapeiam apenas 1 para "one"),
        // provando que o branch explícito count == 0 evita "0 aberto" / "0 bloqueado" / "0 selecionado" em pt-BR!
        fun resolveCounterAsUi(
            lang: String,
            locale: Locale,
            strings: Map<String, String>,
            plurals: Map<String, Map<String, String>>,
            zeroKey: String,
            pluralKey: String,
            count: Int,
        ): String {
            if (count == 0) return strings.getValue(zeroKey)
            val cldrQty = when (lang) {
                "pt-BR" -> if (count == 0 || count == 1) "one" else "other"
                else -> if (count == 1) "one" else "other"
            }
            val pattern = plurals.getValue(pluralKey).getValue(cldrQty)
            return formatLibraryCounterText(
                count = count,
                zeroText = strings.getValue(zeroKey),
                onePattern = plurals.getValue(pluralKey).getValue("one"),
                otherPattern = plurals.getValue(pluralKey).getValue("other"),
                locale = locale,
            ).also { formatted ->
                assertEquals(String.format(locale, pattern, count), formatted)
            }
        }

        // EN: 0, 1, 2 nos 4 contadores + with_key / without_key
        assertEquals("0 saves", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 0))
        assertEquals("1 save", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 1))
        assertEquals("2 saves", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 2))
        assertEquals("0 unlocked", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 0))
        assertEquals("1 unlocked", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 1))
        assertEquals("2 unlocked", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 2))
        assertEquals("0 locked", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 0))
        assertEquals("1 locked", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 1))
        assertEquals("2 locked", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 2))
        assertEquals("0 selected", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_selected_count_zero", "save_lib_selected_count", 0))
        assertEquals("1 selected", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_selected_count_zero", "save_lib_selected_count", 1))
        assertEquals("2 selected", resolveCounterAsUi("en", Locale.US, enStrings, enPlurals, "save_lib_selected_count_zero", "save_lib_selected_count", 2))
        assertEquals("0 with key", String.format(Locale.US, enStrings.getValue("save_lib_summary_with_key"), 0))
        assertEquals("2 missing key", String.format(Locale.US, enStrings.getValue("save_lib_summary_without_key"), 2))

        // pt-BR: 0, 1, 2 nos 4 contadores + with_key / without_key
        val ptLocale = Locale.forLanguageTag("pt-BR")
        assertEquals("0 saves", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 0))
        assertEquals("1 save", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 1))
        assertEquals("2 saves", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 2))
        assertEquals("0 abertos", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 0))
        assertEquals("1 aberto", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 1))
        assertEquals("2 abertos", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 2))
        assertEquals("0 bloqueados", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 0))
        assertEquals("1 bloqueado", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 1))
        assertEquals("2 bloqueados", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 2))
        assertEquals("0 selecionados", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_selected_count_zero", "save_lib_selected_count", 0))
        assertEquals("1 selecionado", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_selected_count_zero", "save_lib_selected_count", 1))
        assertEquals("2 selecionados", resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_selected_count_zero", "save_lib_selected_count", 2))
        assertEquals("3 com chave", String.format(ptLocale, ptStrings.getValue("save_lib_summary_with_key"), 3))
        assertEquals("0 sem chave", String.format(ptLocale, ptStrings.getValue("save_lib_summary_without_key"), 0))

        // ES: 0, 1, 2 nos 4 contadores + with_key / without_key
        val esLocale = Locale.forLanguageTag("es")
        assertEquals("0 guardados", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 0))
        assertEquals("1 guardado", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 1))
        assertEquals("2 guardados", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 2))
        assertEquals("0 desbloqueados", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 0))
        assertEquals("1 desbloqueado", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 1))
        assertEquals("2 desbloqueados", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 2))
        assertEquals("0 bloqueados", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 0))
        assertEquals("1 bloqueado", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 1))
        assertEquals("2 bloqueados", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 2))
        assertEquals("0 seleccionados", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_selected_count_zero", "save_lib_selected_count", 0))
        assertEquals("1 seleccionado", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_selected_count_zero", "save_lib_selected_count", 1))
        assertEquals("2 seleccionados", resolveCounterAsUi("es", esLocale, esStrings, esPlurals, "save_lib_selected_count_zero", "save_lib_selected_count", 2))
        assertEquals("1 con clave", String.format(esLocale, esStrings.getValue("save_lib_summary_with_key"), 1))
        assertEquals("2 sin clave", String.format(esLocale, esStrings.getValue("save_lib_summary_without_key"), 2))

        val ptZeroSummary = composeLibrarySummarySegments(
            savesSegment = resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_saves_zero", "save_lib_summary_saves", 5),
            withKeySegment = String.format(ptLocale, ptStrings.getValue("save_lib_summary_with_key"), 5),
            withoutKeySegment = String.format(ptLocale, ptStrings.getValue("save_lib_summary_without_key"), 0),
            unlockedSegment = resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_unlocked_zero", "save_lib_summary_unlocked", 0),
            lockedSegment = resolveCounterAsUi("pt-BR", ptLocale, ptStrings, ptPlurals, "save_lib_summary_locked_zero", "save_lib_summary_locked", 1),
        )
        assertEquals("5 saves · 5 com chave · 0 sem chave · 0 abertos · 1 bloqueado", ptZeroSummary)
    }

    @Test
    fun wave4cA401CursorConfirmedDirectoryNeverDeletedOnTransientFalseOrMismatchedBackingDoc() = runBlocking {
        val safRoot = tmp.newFolder("w4c_a401_saf_root")
        val validSfo = File(safRoot, "PARAM.SFO").apply { writeBytes(buildMinimalConsoleSfo("BLES00901-SAVE", copyProtected = false)) }
        val realProtectedSubDir = File(safRoot, "SUB_PROTECTED").apply { mkdirs() }
        val realCriticalChild = File(realProtectedSubDir, "CRITICAL_SAVE.BIN").apply { writeText("must-never-be-deleted") }

        val localExpectedWithoutSub = tmp.newFolder("w4c_a401_expected").apply {
            File(this, "PARAM.SFO").writeBytes(validSfo.readBytes())
        }
        val expectedInventory = SaveToolsController.computeDirectoryInventoryOnDisk(localExpectedWithoutSub)

        val dirDeleteCalled = AtomicBoolean(false)
        val childDeleteCalled = AtomicBoolean(false)

        class ControlledSafNodeFile(
            backingTarget: File,
            private val docName: String,
            private val isDirProvider: () -> Boolean,
            private val isFileProvider: () -> Boolean,
            private val deleteTracker: AtomicBoolean,
        ) : File(backingTarget.path) {
            override fun getName(): String = docName
            override fun isDirectory(): Boolean = isDirProvider()
            override fun isFile(): Boolean = isFileProvider()
            override fun canRead(): Boolean = true
            override fun canWrite(): Boolean = true
            override fun exists(): Boolean = true
            override fun delete(): Boolean {
                deleteTracker.set(true)
                return true
            }
            override fun renameTo(dest: File): Boolean = false
        }

        val dummyCtx = ContextWrapper(null)

        fun singleRowCursor(docId: String, name: String, mimeType: String): Cursor {
            var pos = -1
            return Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "moveToNext" -> {
                        if (pos < 0) {
                            pos = 0
                            true
                        } else {
                            pos = 1
                            false
                        }
                    }
                    "isNull" -> false
                    "getString" -> when (args[0] as Int) {
                        0 -> docId
                        1 -> name
                        2 -> mimeType
                        else -> null
                    }
                    "getLong" -> 0L
                    "getInt" -> 0
                    "close" -> null
                    "isClosed" -> pos >= 1
                    "getExtras" -> null
                    "getCount" -> 1
                    "getPosition" -> pos
                    else -> when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Long.TYPE -> 0L
                        else -> null
                    }
                }
            } as Cursor
        }

        data class ModeSpec(
            val label: String,
            val cursorMime: String,
            val backingIsDir: () -> Boolean,
            val backingIsFile: () -> Boolean,
        )

        val transientFlipCalls = AtomicInteger(0)
        val modes = listOf(
            // 1) Cursor confirma diretório (MIME_TYPE_DIR), mas DocumentFile.isDirectory retorna false transitoriamente (ambos false):
            ModeSpec(
                label = "transient-false-both",
                cursorMime = DocumentsContract.Document.MIME_TYPE_DIR,
                backingIsDir = { false },
                backingIsFile = { false },
            ),
            // 2) Cursor confirma diretório, DocumentFile.isDirectory passa na 1ª checagem e falha transitoriamente na 2ª checagem:
            ModeSpec(
                label = "transient-false-on-second-check",
                cursorMime = DocumentsContract.Document.MIME_TYPE_DIR,
                backingIsDir = { transientFlipCalls.incrementAndGet() == 1 },
                backingIsFile = { false },
            ),
            // 3) Tipo divergente: cursor confirma diretório (MIME_TYPE_DIR), mas DocumentFile reporta arquivo (isFile=true, isDirectory=false):
            ModeSpec(
                label = "mismatched-cursor-dir-doc-file",
                cursorMime = DocumentsContract.Document.MIME_TYPE_DIR,
                backingIsDir = { false },
                backingIsFile = { true },
            ),
            // 4) Tipo divergente inverso: cursor reporta arquivo, mas DocumentFile subjacente é diretório (isDirectory=true):
            ModeSpec(
                label = "mismatched-cursor-file-doc-dir",
                cursorMime = "application/octet-stream",
                backingIsDir = { true },
                backingIsFile = { false },
            ),
        )

        for (mode in modes) {
            dirDeleteCalled.set(false)
            childDeleteCalled.set(false)

            val protectedSubDoc = DocumentFile.fromFile(
                ControlledSafNodeFile(
                    backingTarget = realProtectedSubDir,
                    docName = "SUB_PROTECTED",
                    isDirProvider = mode.backingIsDir,
                    isFileProvider = mode.backingIsFile,
                    deleteTracker = dirDeleteCalled,
                ),
            )
            val criticalChildDoc = DocumentFile.fromFile(
                ControlledSafNodeFile(
                    backingTarget = realCriticalChild,
                    docName = "CRITICAL_SAVE.BIN",
                    isDirProvider = { false },
                    isFileProvider = { true },
                    deleteTracker = childDeleteCalled,
                ),
            )
            val sfoDoc = DocumentFile.fromFile(validSfo)

            fun buildEntryForSub(): SaveToolsController.SafQueriedEntry {
                transientFlipCalls.set(0)
                val (iter, closeable) = SaveToolsController.openSafChildrenIteratorFromCursor(
                    cursor = singleRowCursor("sub_id", "SUB_PROTECTED", mode.cursorMime),
                    context = dummyCtx,
                    buildChildUriString = { "content://saf.test/tree/root/document/$it" },
                    resolveBackingDocument = { protectedSubDoc },
                )
                return closeable.use { iter.next() }
            }

            // a) deleteSafConfirmedFileStrict jamais pode apagar diretório nem tipo divergente/transitório:
            try {
                SaveToolsController.deleteSafConfirmedFileStrict(buildEntryForSub())
                fail("deleteSafConfirmedFileStrict deveria abortar com IO_ERROR em ${mode.label}")
            } catch (err: SaveKitException) {
                assertEquals("Código esperado em deleteSafConfirmedFileStrict (${mode.label})", SaveErrorCode.IO_ERROR, err.code)
            }
            assertFalse("Diretório jamais pode ser apagado em ${mode.label}", dirDeleteCalled.get())
            assertFalse("Subárvore jamais pode ser apagada em ${mode.label}", childDeleteCalled.get())

            val queryOpener: (
                android.content.Context,
                android.net.Uri?,
                DocumentFile,
                android.os.CancellationSignal?,
                ((() -> Unit) -> Unit),
            ) -> Pair<Iterator<SaveToolsController.SafQueriedEntry>, Closeable>? = { ctx, _, dir, _, _ ->
                transientFlipCalls.set(0)
                when (dir.name) {
                    safRoot.name -> {
                        var idx = -1
                        val rows = listOf(
                            Triple("sfo_id", "PARAM.SFO", "application/octet-stream"),
                            Triple("sub_id", "SUB_PROTECTED", mode.cursorMime),
                        )
                        val c = Proxy.newProxyInstance(
                            Cursor::class.java.classLoader,
                            arrayOf(Cursor::class.java),
                        ) { _, m, a ->
                            when (m.name) {
                                "moveToNext" -> (++idx) < rows.size
                                "isNull" -> false
                                "getString" -> when (a[0] as Int) {
                                    0 -> rows[idx].first
                                    1 -> rows[idx].second
                                    2 -> rows[idx].third
                                    else -> null
                                }
                                "getLong" -> 0L
                                "getInt" -> 0
                                "close" -> null
                                "isClosed" -> idx >= rows.size
                                "getExtras" -> null
                                "getCount" -> rows.size
                                "getPosition" -> idx
                                else -> when (m.returnType) {
                                    java.lang.Boolean.TYPE -> false
                                    java.lang.Integer.TYPE -> 0
                                    java.lang.Long.TYPE -> 0L
                                    else -> null
                                }
                            }
                        } as Cursor
                        SaveToolsController.openSafChildrenIteratorFromCursor(
                            cursor = c,
                            context = ctx,
                            buildChildUriString = { "content://saf.test/tree/root/document/$it" },
                            resolveBackingDocument = { id -> if (id == "sfo_id") sfoDoc else protectedSubDoc },
                        )
                    }
                    "SUB_PROTECTED" -> {
                        SaveToolsController.openSafChildrenIteratorFromCursor(
                            cursor = singleRowCursor("child_id", "CRITICAL_SAVE.BIN", "application/octet-stream"),
                            context = ctx,
                            buildChildUriString = { "content://saf.test/tree/root/document/$it" },
                            resolveBackingDocument = { criticalChildDoc },
                        )
                    }
                    else -> throw IllegalStateException("Unexpected dir ${dir.name}")
                }
            }

            // b) deleteSafTreeRecursiveOnSaf jamais pode cair em delete() direto quando isDirectory falha:
            try {
                SaveToolsController.deleteSafTreeRecursiveOnSaf(
                    node = protectedSubDoc,
                    context = dummyCtx,
                    expectedDirEntry = buildEntryForSub(),
                    queryOpener = queryOpener,
                )
                fail("deleteSafTreeRecursiveOnSaf deveria abortar com IO_ERROR em ${mode.label}")
            } catch (err: SaveKitException) {
                assertEquals("Código esperado em deleteSafTreeRecursiveOnSaf (${mode.label})", SaveErrorCode.IO_ERROR, err.code)
            }
            assertFalse("Diretório intacto após deleteSafTreeRecursiveOnSaf (${mode.label})", dirDeleteCalled.get())
            assertFalse("Subárvore intacta após deleteSafTreeRecursiveOnSaf (${mode.label})", childDeleteCalled.get())

            // c) Poda por inventário e poda contra diretório local abortam com IO_ERROR e ZERO deleções:
            val rootDoc = DocumentFile.fromFile(safRoot)
            try {
                SaveToolsController.pruneUnexpectedSafEntriesFromInventory(
                    safDir = rootDoc,
                    expectedInventory = expectedInventory,
                    context = dummyCtx,
                    queryOpener = queryOpener,
                )
                fail("pruneUnexpectedSafEntriesFromInventory deveria abortar com IO_ERROR em ${mode.label}")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            }
            assertFalse(dirDeleteCalled.get())
            assertFalse(childDeleteCalled.get())

            try {
                SaveToolsController.pruneUnexpectedSafEntries(
                    safDir = rootDoc,
                    localDir = localExpectedWithoutSub,
                    context = dummyCtx,
                    queryOpener = queryOpener,
                )
                fail("pruneUnexpectedSafEntries deveria abortar com IO_ERROR em ${mode.label}")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            }
            assertFalse(dirDeleteCalled.get())
            assertFalse(childDeleteCalled.get())

            // d) writeLocalFileToSafDir tentando gravar arquivo homônimo sobre SUB_PROTECTED aborta com IO_ERROR e ZERO deleções:
            val filesDir = tmp.newFolder()
            val cacheDir = tmp.newFolder()
            val outDir = tmp.newFolder()
            val journalDir = tmp.newFolder()
            val ctx = object : ContextWrapper(null) {
                override fun getFilesDir(): File = filesDir
                override fun getCacheDir(): File = cacheDir
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = InMemoryPkgPreferencesStore()
                store.updatePreferences { it.copy(defaultOutputDir = outDir.absolutePath) }
                val controller = SaveToolsController(
                    context = ctx,
                    scope = scope,
                    preferencesStore = store,
                    storageAccessManager = StorageAccessManager(ctx),
                    consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                    taskCoordinator = PkgTaskCoordinator(scope, store),
                    saveVault = InMemorySaveProfileVault(),
                    ioDispatcher = Dispatchers.IO,
                    journalDir = journalDir,
                    safDocInputOpener = { _, d ->
                        File(safRoot, d.name!!).inputStream()
                    },
                    safDocOutputOpener = { _, d ->
                        File(safRoot, d.name!!).outputStream()
                    },
                    safFileCreator = { _, _, exactName ->
                        val created = File(safRoot, exactName).apply { writeBytes(ByteArray(0)) }
                        DocumentFile.fromFile(created)
                    },
                    safChildrenQueryOpener = { cCtx, tUri, d, sig, reg ->
                        if (d.name == safRoot.name) {
                            transientFlipCalls.set(0)
                            val dynamicFiles = safRoot.listFiles().orEmpty()
                                .filter { it.name.startsWith(".cdk_") }
                            var idx = -1
                            val staticRows = listOf(
                                Triple("sfo_id", "PARAM.SFO", "application/octet-stream") to sfoDoc,
                                Triple("sub_id", "SUB_PROTECTED", mode.cursorMime) to protectedSubDoc,
                            )
                            val dynRows = dynamicFiles.map { f ->
                                Triple("dyn_${f.name}", f.name, "application/octet-stream") to DocumentFile.fromFile(f)
                            }
                            val allRows = staticRows + dynRows
                            val cur = Proxy.newProxyInstance(
                                Cursor::class.java.classLoader,
                                arrayOf(Cursor::class.java),
                            ) { _, m, a ->
                                when (m.name) {
                                    "moveToNext" -> (++idx) < allRows.size
                                    "isNull" -> false
                                    "getString" -> when (a[0] as Int) {
                                        0 -> allRows[idx].first.first
                                        1 -> allRows[idx].first.second
                                        2 -> allRows[idx].first.third
                                        else -> null
                                    }
                                    "getLong" -> 0L
                                    "getInt" -> 0
                                    "close" -> null
                                    "isClosed" -> idx >= allRows.size
                                    "getExtras" -> null
                                    "getCount" -> allRows.size
                                    "getPosition" -> idx
                                    else -> when (m.returnType) {
                                        java.lang.Boolean.TYPE -> false
                                        java.lang.Integer.TYPE -> 0
                                        java.lang.Long.TYPE -> 0L
                                        else -> null
                                    }
                                }
                            } as Cursor
                            SaveToolsController.openSafChildrenIteratorFromCursor(
                                cursor = cur,
                                context = cCtx,
                                buildChildUriString = { "content://saf.test/tree/root/document/$it" },
                                resolveBackingDocument = { id -> allRows.first { it.first.first == id }.second },
                            )
                        } else {
                            queryOpener(cCtx, tUri, d, sig, reg)
                        }
                    },
                    stringResolver = { _, _ -> "localized" },
                )
                val replacementLocalFile = File(tmp.newFolder(), "SUB_PROTECTED").apply { writeText("new-file-payload") }
                try {
                    controller.writeLocalFileToSafDir(replacementLocalFile, rootDoc, "SUB_PROTECTED")
                    fail("writeLocalFileToSafDir deveria abortar com IO_ERROR em ${mode.label}")
                } catch (err: SaveKitException) {
                    assertEquals(SaveErrorCode.IO_ERROR, err.code)
                }
                assertFalse("Diretório SUB_PROTECTED jamais pode ser deletado (${mode.label})", dirDeleteCalled.get())
                assertFalse("Filho CRITICAL_SAVE.BIN jamais pode ser deletado (${mode.label})", childDeleteCalled.get())
                assertTrue(realProtectedSubDir.isDirectory)
                assertEquals("must-never-be-deleted", realCriticalChild.readText())
                // Limpa eventuais .cdk_tmp_* criados antes da falha do alvo:
                safRoot.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") }.forEach { it.delete() }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun wave4cB401CancellationBetweenIoInspectionAndContinuationResumptionCleansUpStagingDir() = runBlocking {
        val safBackingRoot = tmp.newFolder("w4c_b401_saf_root")
        val standaloneSafSave = File(safBackingRoot, "BLES00555-STANDALONE").apply { mkdirs() }
        File(standaloneSafSave, "PARAM.SFO").writeBytes(buildMinimalConsoleSfo("BLES00555-STANDALONE", copyProtected = false))
        File(standaloneSafSave, "SAVEDATA.DAT").writeBytes(ByteArray(128) { (0x21 + it).toByte() })

        val consoleFolderName = String(byteArrayOf(0x50, 0x53, 0x33), Charsets.US_ASCII)
        val safLibRoot = tmp.newFolder("w4c_b401_saf_lib")
        val libSaveDir = File(File(File(safLibRoot, consoleFolderName), "SAVEDATA").apply { mkdirs() }, "BLES00555-LIBSAVE").apply { mkdirs() }
        File(libSaveDir, "PARAM.SFO").writeBytes(buildMinimalConsoleSfo("BLES00555-LIBSAVE", copyProtected = false))
        File(libSaveDir, "SAVEDATA.DAT").writeBytes(ByteArray(128) { (0x41 + it).toByte() })

        val filesDir = tmp.newFolder("w4c_b401_files")
        val cacheDir = tmp.newFolder("w4c_b401_cache")
        val outDir = tmp.newFolder("w4c_b401_out")
        val journalDir = tmp.newFolder("w4c_b401_journal")
        val testContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
            override fun getCacheDir(): File = cacheDir
        }

        val safOpenCacheRoot = File(SaveToolsController.canonicalAppDir(cacheDir), "savetools/saf_open")
        val armCancelOnResumption = AtomicBoolean(false)
        val capturedStageBeforeResumption = AtomicReference<File?>(null)
        val resumptionInterceptedLatch = AtomicReference(CountDownLatch(1))
        val controllerRef = AtomicReference<SaveToolsController?>(null)

        val interceptingScopeDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (armCancelOnResumption.get()) {
                    val existingStages = safOpenCacheRoot.listFiles().orEmpty().filter { it.isDirectory }
                    if (existingStages.isNotEmpty() && armCancelOnResumption.compareAndSet(true, false)) {
                        val stage = existingStages.single()
                        capturedStageBeforeResumption.set(stage)
                        // Cancela a sessão exatamente ENTRE o término do bloco withContext(ioDispatcher)
                        // e a execução da continuação da coroutine externa!
                        controllerRef.get()?.endSession()
                        resumptionInterceptedLatch.get().countDown()
                    }
                }
                Dispatchers.Default.dispatch(context, block)
            }
        }

        val safKeyDirect = "content://usb.simulated/tree/b401_direct"
        val safKeyLib = "content://usb.simulated/tree/b401_lib"
        val rawDocFieldCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Field>()
        fun rawFileOf(doc: DocumentFile): File {
            val f = rawDocFieldCache.computeIfAbsent(doc.javaClass) { cls ->
                cls.getDeclaredField("mFile").apply { isAccessible = true }
            }
            return f.get(doc) as File
        }

        val scope = CoroutineScope(SupervisorJob() + interceptingScopeDispatcher)
        try {
            val store = InMemoryPkgPreferencesStore()
            store.updatePreferences { it.copy(defaultOutputDir = outDir.absolutePath) }
            val controller = SaveToolsController(
                context = testContext,
                scope = scope,
                preferencesStore = store,
                storageAccessManager = StorageAccessManager(testContext),
                consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                taskCoordinator = PkgTaskCoordinator(scope, store),
                saveVault = InMemorySaveProfileVault(),
                ioDispatcher = Dispatchers.IO,
                journalDir = journalDir,
                safTreeResolver = { _, _, key ->
                    when (key) {
                        safKeyDirect -> DocumentFile.fromFile(standaloneSafSave)
                        safKeyLib -> DocumentFile.fromFile(safLibRoot)
                        else -> null
                    }
                },
                safDocInputOpener = { _, doc -> rawFileOf(doc).inputStream() },
                safDocOutputOpener = { _, doc -> rawFileOf(doc).outputStream() },
                stringResolver = { _, _ -> "localized" },
            )
            controllerRef.set(controller)

            // 1) openSafTreeInternal cancelado na janela de retomada do withContext(ioDispatcher):
            capturedStageBeforeResumption.set(null)
            resumptionInterceptedLatch.set(CountDownLatch(1))
            armCancelOnResumption.set(true)
            controller.openSafTreeKeyForTest(safKeyDirect)
            assertTrue(
                "Deveria interceptar a retomada logo após criar o diretório de staging em openSafTreeInternal",
                resumptionInterceptedLatch.get().await(5, TimeUnit.SECONDS),
            )
            val directStage = capturedStageBeforeResumption.get()
            assertTrue("Diretório temporário saf_tree_* deveria ter sido criado", directStage != null)
            withTimeout(5_000L) {
                while (directStage!!.exists() || safOpenCacheRoot.listFiles().orEmpty().isNotEmpty()) {
                    delay(15L)
                }
            }
            assertFalse("Diretório saf_tree_* deve ser limpo após cancelamento na retomada", directStage!!.exists())
            assertNull(controller.activeInspectionTempDirForTest())
            assertNull(controller.session.value.openSave)

            // 2) openLibrarySave (ramo SAF) cancelado na janela de retomada do withContext(ioDispatcher):
            controller.openSaveLibrarySafKeyForTest(safKeyLib)
            withTimeout(5_000L) {
                while (!controller.session.value.library.isLoaded || controller.session.value.library.isScanning) {
                    delay(15L)
                }
            }
            val libItem = controller.session.value.library.items.single()
            capturedStageBeforeResumption.set(null)
            resumptionInterceptedLatch.set(CountDownLatch(1))
            armCancelOnResumption.set(true)
            controller.openLibrarySave(libItem)
            assertTrue(
                "Deveria interceptar a retomada logo após criar o diretório de staging em openLibrarySave",
                resumptionInterceptedLatch.get().await(5, TimeUnit.SECONDS),
            )
            val libStage = capturedStageBeforeResumption.get()
            assertTrue("Diretório temporário saf_lib_* deveria ter sido criado", libStage != null)
            withTimeout(5_000L) {
                while (libStage!!.exists() || safOpenCacheRoot.listFiles().orEmpty().isNotEmpty()) {
                    delay(15L)
                }
            }
            assertFalse("Diretório saf_lib_* deve ser limpo após cancelamento na retomada", libStage!!.exists())
            assertTrue(safOpenCacheRoot.listFiles().orEmpty().isEmpty())
            assertNull(controller.activeInspectionTempDirForTest())
            assertNull(controller.session.value.openSave)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun wave4cB402AndR4M4SystemBackOnTab0EndsSessionAndFailingPreferencesStoreEmitsRecoverableError() = runBlocking {
        // Verificação estrutural do BackHandler incondicional em SaveToolsHostScreen.kt:
        val hostScreenSrc = projectRoot()
            .resolve("app/src/withSaveTools/kotlin/dev/celldroid/kit/ui/screens/savetools/SaveToolsHostScreen.kt")
            .readText()
        assertTrue(
            "SaveToolsHostScreen deve interceptar System Back na aba 0 via BackHandler(enabled = true, onBack = ::handleBackAction)",
            hostScreenSrc.contains("BackHandler(enabled = true, onBack = ::handleBackAction)"),
        )

        val filesDir = tmp.newFolder("w4c_b402_files")
        val cacheDir = tmp.newFolder("w4c_b402_cache")
        val outDir = tmp.newFolder("w4c_b402_out")
        val journalDir = tmp.newFolder("w4c_b402_journal")
        val testContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
            override fun getCacheDir(): File = cacheDir
        }

        val safStandaloneDir = tmp.newFolder("w4c_b402_standalone_saf")
        File(safStandaloneDir, "PARAM.SFO").writeBytes(buildMinimalConsoleSfo("BLES00666-SAVE", copyProtected = false))
        val safKey = "content://usb.simulated/tree/b402_standalone"

        val localLibRoot = tmp.newFolder("w4c_r4m4_local_lib")
        val localLibSave = File(File(localLibRoot, "SAVEDATA").apply { mkdirs() }, "BLES00666-LIB").apply { mkdirs() }
        File(localLibSave, "PARAM.SFO").writeBytes(buildMinimalConsoleSfo("BLES00666-LIB", copyProtected = false))

        val backingStore = InMemoryPkgPreferencesStore()
        backingStore.updatePreferences { it.copy(defaultOutputDir = outDir.absolutePath) }
        val failUpdateWithIo = AtomicBoolean(false)
        val failUpdateWithCancel = AtomicBoolean(false)

        val wrappedStore = object : PkgPreferencesStore by backingStore {
            override suspend fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
                if (failUpdateWithCancel.get()) {
                    throw CancellationException("Simulated cancellation during updatePreferences")
                }
                if (failUpdateWithIo.get()) {
                    throw IOException("Disk full persisting preferences")
                }
                backingStore.updatePreferences(transform)
            }
        }

        val uncaughtErrors = CopyOnWriteArrayList<Throwable>()
        val handler = CoroutineExceptionHandler { _, throwable ->
            uncaughtErrors += throwable
        }
        val rawFieldCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Field>()
        fun rawFile(doc: DocumentFile): File {
            val f = rawFieldCache.computeIfAbsent(doc.javaClass) { cls ->
                cls.getDeclaredField("mFile").apply { isAccessible = true }
            }
            return f.get(doc) as File
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        try {
            val controller = SaveToolsController(
                context = testContext,
                scope = scope,
                preferencesStore = wrappedStore,
                storageAccessManager = StorageAccessManager(testContext),
                consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                taskCoordinator = PkgTaskCoordinator(scope, wrappedStore),
                saveVault = InMemorySaveProfileVault(),
                ioDispatcher = Dispatchers.IO,
                journalDir = journalDir,
                safTreeResolver = { _, _, key -> if (key == safKey) DocumentFile.fromFile(safStandaloneDir) else null },
                safDocInputOpener = { _, doc -> rawFile(doc).inputStream() },
                safDocOutputOpener = { _, doc -> rawFile(doc).outputStream() },
                stringResolver = { _, _ -> "recoverable-error" },
            )

            val emittedEvents = CopyOnWriteArrayList<SaveToolsEvent>()
            val collectJob = launch { controller.events.collect { emittedEvents += it } }
            try {
                // --- B4-02: System Back na aba 0 com save avulso aberto encerra sessão (igual ao botão Voltar do topo),
                // preservando navegação temporária para telas auxiliares (Keys, Connect, Tasks)! ---
                controller.openSafTreeKeyForTest(safKey)
                withTimeout(5_000L) {
                    while (controller.session.value.isInspecting || controller.session.value.openSave == null) {
                        delay(15L)
                    }
                }
                controller.setManualTitleKeyHex("00112233445566778899AABBCCDDEEFF")
                val stagedTemp = controller.activeInspectionTempDirForTest()
                assertTrue("Save SAF avulso deve manter staging ativo", stagedTemp != null && stagedTemp.isDirectory)
                assertTrue(controller.session.value.hasManualTitleKey)
                assertFalse(controller.session.value.library.isLoaded)

                // 1) Navegação temporária para tela auxiliar (DisposableEffect.onDispose chama apenas clearManualTitleKey):
                val genBeforeAuxNav = controller.currentSessionGenerationForTest()
                controller.clearManualTitleKey()
                assertFalse(controller.session.value.hasManualTitleKey)
                assertTrue("Save aberto deve permanecer preservado em navegação auxiliar", controller.session.value.openSave != null)
                assertTrue("Diretório temporário deve permanecer preservado em navegação auxiliar", stagedTemp!!.exists())
                assertEquals(genBeforeAuxNav, controller.currentSessionGenerationForTest())

                // 2) System Back fora da aba 0 apenas volta para a aba OPEN sem encerrar a sessão:
                controller.selectTab(SaveToolsTab.EDIT)
                var leftSaveTools = false
                executeSaveToolsBackAction(
                    hasKeysCtaDialog = false,
                    hasPendingConfirmation = false,
                    hasActivePicker = false,
                    hasDeferredPermissionDialog = false,
                    activeSubScreen = controller.session.value.activeSubScreen,
                    currentPage = SaveToolsTab.EDIT.ordinal,
                    hasOpenSave = controller.session.value.openSave != null,
                    isLibraryLoaded = controller.session.value.library.isLoaded,
                    onDismissKeysCtaDialog = {},
                    onDismissOverwriteConfirmation = controller::dismissOverwriteConfirmation,
                    onDismissActivePicker = {},
                    onDismissDeferredPermissionDialog = {},
                    onCloseSubScreen = controller::closeSubScreen,
                    onSelectOpenTab = { controller.selectTab(SaveToolsTab.OPEN) },
                    onCloseOpenSave = controller::closeOpenSave,
                    onEndSessionAndLeave = {
                        controller.endSession()
                        leftSaveTools = true
                    },
                )
                assertFalse(leftSaveTools)
                assertEquals(SaveToolsTab.OPEN, controller.session.value.activeTab)
                assertTrue(controller.session.value.openSave != null)

                // 3) System Back na aba 0 com save avulso aberto (sem biblioteca) chama controller.endSession() e sai:
                controller.setManualTitleKeyHex("FFEEDDCCBBAA99887766554433221100")
                executeSaveToolsBackAction(
                    hasKeysCtaDialog = false,
                    hasPendingConfirmation = false,
                    hasActivePicker = false,
                    hasDeferredPermissionDialog = false,
                    activeSubScreen = controller.session.value.activeSubScreen,
                    currentPage = 0,
                    hasOpenSave = controller.session.value.openSave != null,
                    isLibraryLoaded = controller.session.value.library.isLoaded,
                    onDismissKeysCtaDialog = {},
                    onDismissOverwriteConfirmation = controller::dismissOverwriteConfirmation,
                    onDismissActivePicker = {},
                    onDismissDeferredPermissionDialog = {},
                    onCloseSubScreen = controller::closeSubScreen,
                    onSelectOpenTab = { controller.selectTab(SaveToolsTab.OPEN) },
                    onCloseOpenSave = controller::closeOpenSave,
                    onEndSessionAndLeave = {
                        controller.endSession()
                        leftSaveTools = true
                    },
                )
                assertTrue("System Back na aba 0 deve acionar saída do Save Tools", leftSaveTools)
                assertEquals(genBeforeAuxNav + 1L, controller.currentSessionGenerationForTest())
                assertNull("openSave deve ser limpo por endSession()", controller.session.value.openSave)
                assertFalse("Chave manual deve ser zerada por endSession()", controller.session.value.hasManualTitleKey)
                assertNull("inspectionTempDir deve ser liberado por endSession()", controller.activeInspectionTempDirForTest())
                assertFalse("Staging temporário deve ser removido do disco por endSession()", stagedTemp.exists())

                // --- R4-M4: Falha em preferencesStore.updatePreferences emite erro recuperável sem derrubar coroutine! ---
                emittedEvents.clear()
                failUpdateWithIo.set(true)

                // a) openSaveLibraryFolder persiste lastSaveLibraryUriOrPath com falha de IO -> carrega biblioteca + emite erro recuperável + zero crash!
                controller.openSaveLibraryFolder(localLibRoot)
                withTimeout(5_000L) {
                    while (!controller.session.value.library.isLoaded || controller.session.value.library.isScanning) {
                        delay(15L)
                    }
                }
                assertEquals(1, controller.session.value.library.items.size)
                withTimeout(5_000L) {
                    while (emittedEvents.isEmpty()) delay(15L)
                }
                assertTrue(emittedEvents.any { it is SaveToolsEvent.ShowSnackbar })
                assertTrue("Nenhuma exceção não tratada pode escapar para o CoroutineExceptionHandler", uncaughtErrors.isEmpty())

                // b) clearSaveLibrary (~linha 1059) com falha de IO -> limpa estado da UI, emite erro recuperável e zero crash!
                emittedEvents.clear()
                controller.clearSaveLibrary()
                assertFalse(controller.session.value.library.isLoaded)
                withTimeout(5_000L) {
                    while (emittedEvents.isEmpty()) delay(15L)
                }
                assertTrue(emittedEvents.any { it is SaveToolsEvent.ShowSnackbar })
                assertTrue("clearSaveLibrary não pode causar uncaught exception", uncaughtErrors.isEmpty())

                // c) CancellationException em updatePreferences deve ser relançada limpo (sem emitir erro falso nem uncaught crash):
                failUpdateWithIo.set(false)
                failUpdateWithCancel.set(true)
                emittedEvents.clear()
                controller.clearSaveLibrary()
                delay(80L)
                assertTrue("CancellationException não deve gerar snackbar de erro", emittedEvents.isEmpty())
                assertTrue("CancellationException não deve escapar como uncaught exception", uncaughtErrors.isEmpty())
            } finally {
                collectJob.cancel()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun wave5cB1PersistPreferencesSafelyReturnsFalseAndEmitsPreferencesSaveFailedNeverGeneric() = runBlocking {
        val filesDir = tmp.newFolder("w5c_b1_files")
        val cacheDir = tmp.newFolder("w5c_b1_cache")
        val outDir = tmp.newFolder("w5c_b1_out")
        val journalDir = tmp.newFolder("w5c_b1_journal")
        val testContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
            override fun getCacheDir(): File = cacheDir
        }

        val backingStore = InMemoryPkgPreferencesStore()
        backingStore.updatePreferences {
            it.copy(
                defaultOutputDir = outDir.absolutePath,
                lastSaveLibraryUriOrPath = "dir:/prior/committed/root",
            )
        }
        val failPrefsWithIo = AtomicBoolean(false)
        val wrappedStore = object : PkgPreferencesStore by backingStore {
            override suspend fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
                if (failPrefsWithIo.get()) {
                    throw IOException("Simulated preferences disk full")
                }
                backingStore.updatePreferences(transform)
            }
            override suspend fun addRecentSavePath(path: String) {
                if (failPrefsWithIo.get()) {
                    throw IOException("Simulated addRecentSavePath IO failure")
                }
                backingStore.addRecentSavePath(path)
            }
            override suspend fun removeRecentSavePath(path: String) {
                if (failPrefsWithIo.get()) {
                    throw IOException("Simulated removeRecentSavePath IO failure")
                }
                backingStore.removeRecentSavePath(path)
            }
            override suspend fun clearRecentSavePaths() {
                if (failPrefsWithIo.get()) {
                    throw IOException("Simulated clearRecentSavePaths IO failure")
                }
                backingStore.clearRecentSavePaths()
            }
        }

        val resolvedResIds = CopyOnWriteArrayList<Int>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val controller = SaveToolsController(
                context = testContext,
                scope = scope,
                preferencesStore = wrappedStore,
                storageAccessManager = StorageAccessManager(testContext),
                consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                taskCoordinator = PkgTaskCoordinator(scope, wrappedStore),
                saveVault = InMemorySaveProfileVault(),
                ioDispatcher = Dispatchers.IO,
                journalDir = journalDir,
                stringResolver = { resId, _ ->
                    resolvedResIds += resId
                    when (resId) {
                        R.string.preferences_save_failed -> "PREFS_SAVE_FAILED"
                        R.string.save_err_generic -> "SAVE_ERR_GENERIC"
                        else -> "OTHER_$resId"
                    }
                },
            )

            val emittedSnackbars = CopyOnWriteArrayList<String>()
            val collectJob = launch {
                controller.events.collect { ev ->
                    if (ev is SaveToolsEvent.ShowSnackbar) {
                        emittedSnackbars += ev.message
                    }
                }
            }
            try {
                // 1) Sucesso direto em persistPreferencesSafely retorna true sem emitir erro.
                assertTrue(controller.persistPreferencesSafelyForTest { })
                delay(30L)
                assertTrue(emittedSnackbars.isEmpty())

                // 2) IOException direto em persistPreferencesSafely retorna false e emite R.string.preferences_save_failed (jamais save_err_generic!).
                resolvedResIds.clear()
                emittedSnackbars.clear()
                val okOnIo = controller.persistPreferencesSafelyForTest {
                    throw IOException("Disk full")
                }
                assertFalse("persistPreferencesSafely deve retornar false em IOException", okOnIo)
                withTimeout(3_000L) {
                    while (emittedSnackbars.isEmpty()) delay(15L)
                }
                assertEquals(listOf("PREFS_SAVE_FAILED"), emittedSnackbars.toList())
                assertTrue(R.string.preferences_save_failed in resolvedResIds)
                assertFalse("Jamais pode usar R.string.save_err_generic", R.string.save_err_generic in resolvedResIds)

                // 3) CancellationException continua sendo relançada sem emitir snackbar.
                resolvedResIds.clear()
                emittedSnackbars.clear()
                try {
                    controller.persistPreferencesSafelyForTest {
                        throw CancellationException("Cancelled")
                    }
                    fail("Esperava CancellationException")
                } catch (_: CancellationException) {
                    // Esperado.
                }
                delay(30L)
                assertTrue(emittedSnackbars.isEmpty())
                assertFalse(R.string.save_err_generic in resolvedResIds)

                // 4) Call sites reais sob falha de IO (openRecentSavePath ausente + openSaveLibraryFolder + clearRecentSaves):
                failPrefsWithIo.set(true)
                resolvedResIds.clear()
                emittedSnackbars.clear()

                val missingFile = File(tmp.root, "non_existent_recent_save_9999.bin")
                controller.openRecentSavePath(missingFile.absolutePath)
                withTimeout(3_000L) {
                    while (emittedSnackbars.isEmpty()) delay(15L)
                }
                delay(40L)
                assertEquals(
                    "openRecentSavePath ausente com falha em removeRecentSavePath deve emitir apenas preferences_save_failed (sem save_err_generic duplicado)",
                    listOf("PREFS_SAVE_FAILED"),
                    emittedSnackbars.toList(),
                )
                assertFalse(R.string.save_err_generic in resolvedResIds)

                val localLibRoot = tmp.newFolder("w5c_b1_lib")
                val localLibSave = File(File(localLibRoot, "SAVEDATA").apply { mkdirs() }, "BLES00505-LIB").apply { mkdirs() }
                File(localLibSave, "PARAM.SFO").writeBytes(buildMinimalConsoleSfo("BLES00505-LIB", copyProtected = false))

                resolvedResIds.clear()
                emittedSnackbars.clear()
                controller.openSaveLibraryFolder(localLibRoot)
                withTimeout(5_000L) {
                    while (!controller.session.value.library.isLoaded || controller.session.value.library.isScanning) {
                        delay(15L)
                    }
                }
                withTimeout(3_000L) {
                    while (emittedSnackbars.isEmpty()) delay(15L)
                }
                assertEquals(1, controller.session.value.library.items.size)
                assertEquals("dir:/prior/committed/root", backingStore.preferences.value.lastSaveLibraryUriOrPath)
                assertEquals(listOf("PREFS_SAVE_FAILED"), emittedSnackbars.toList())
                assertTrue(R.string.preferences_save_failed in resolvedResIds)
                assertFalse(R.string.save_err_generic in resolvedResIds)
            } finally {
                collectJob.cancel()
            }
        } finally {
            scope.cancel()
        }
    }

    private fun buildMinimalConsoleSfo(dirName: String, copyProtected: Boolean): ByteArray {
        data class Entry(val key: String, val fmt: Int, val len: Int, val cap: Int, val data: ByteArray)
        fun utf8(k: String, v: String, cap: Int): Entry {
            val raw = ByteArray(cap)
            val b = v.encodeToByteArray()
            b.copyInto(raw, 0)
            return Entry(k, 0x0204, b.size + 1, cap, raw)
        }
        fun u32(k: String, v: Int): Entry {
            val raw = ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(v).array()
            return Entry(k, 0x0404, 4, 4, raw)
        }
        val params = ByteArray(1024).also { ByteBuffer.wrap(it).order(LITTLE_ENDIAN).putInt(0x18, 1) }
        val entries = listOf(
            Entry("ACCOUNT_ID", 0x0004, 16, 16, ByteArray(16)),
            u32("ATTRIBUTE", if (copyProtected) 1 else 0),
            utf8("CATEGORY", "SD", 4),
            utf8("DETAIL", "Detail", 32),
            Entry("PARAMS", 0x0004, 1024, 1024, params),
            utf8("SAVEDATA_DIRECTORY", dirName, 64),
            utf8("SUB_TITLE", "Sub", 32),
            utf8("TITLE", "Test Title", 64),
        )
        val kt = ByteArrayOutputStream()
        val kOff = IntArray(entries.size)
        entries.forEachIndexed { i, e ->
            kOff[i] = kt.size()
            kt.write((e.key + "\u0000").toByteArray(Charsets.US_ASCII))
        }
        while (kt.size() % 4 != 0) kt.write(0)
        val kb = kt.toByteArray()
        val ks = 20 + entries.size * 16
        val ds = ks + kb.size
        val out = ByteArray(ds + entries.sumOf { it.cap })
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        buf.putInt(0, 0x46535000)
        buf.putInt(4, 0x00000101)
        buf.putInt(8, ks)
        buf.putInt(12, ds)
        buf.putInt(16, entries.size)
        kb.copyInto(out, ks)
        var rel = 0
        entries.forEachIndexed { i, e ->
            val p = 20 + i * 16
            buf.putShort(p, kOff[i].toShort())
            buf.putShort(p + 2, e.fmt.toShort())
            buf.putInt(p + 4, e.len)
            buf.putInt(p + 8, e.cap)
            buf.putInt(p + 12, rel)
            e.data.copyInto(out, ds + rel)
            rel += e.cap
        }
        return out
    }
}
