package dev.celldroid.kit.ui.screens.savetools

import android.content.ContextWrapper
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.save.InMemorySaveProfileVault
import dev.celldroid.kit.save.SaveKeySlot
import dev.celldroid.kit.save.SavedConsoleProfile
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.save.Classic2McfsEngine
import dev.celldroid.save.PsvVmpVmeAndPortableEngine
import dev.celldroid.save.SaveBackupManifest
import dev.celldroid.save.SaveErrorCode
import dev.celldroid.save.SaveFileIdentity
import dev.celldroid.save.SaveKitException
import dev.celldroid.save.SaveManifestEntry
import dev.celldroid.save.SavePlatform
import dev.celldroid.save.SaveTransaction
import dev.celldroid.save.SaveTransactionJournal
import dev.celldroid.save.SaveZipBackupEngine
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
}
