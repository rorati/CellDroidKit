package dev.celldroid.kit.save

import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UnifiedKeyBundle
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.kit.crypto.AndroidUserKeyVault
import dev.celldroid.kit.crypto.CrossVaultCoordinator
import dev.celldroid.kit.crypto.UserKeyBlobCipher
import dev.celldroid.kit.crypto.VaultRecoveryErrorReason
import dev.celldroid.kit.crypto.VaultRecoveryPendingException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Testes de regressão da Onda 5B (Astra QA-2 R5: A5-01 e A5-02) para exclusão limpa de arquivos
 * de controle transacional sem truncamento/scrub e durabilidade estrita em estados terminais.
 */
class UnifiedKeysAndVaultTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        CrossVaultCoordinator.resetTestHooksForTest()
        CrossVaultCoordinator.clearInMemoryLatchesForSimulatedProcessRestartForTest()
    }

    private fun synthBytes(seed: Int, length: Int): ByteArray =
        ByteArray(length) { idx -> (((seed * 31) + (idx * 19) + 0x2B) and 0xFF).toByte() }

    private fun synthHex(seed: Int, byteLength: Int): String =
        synthBytes(seed, byteLength).joinToString("") { "%02X".format(it) }

    private fun kv(name: String, value: String): String = "$name = $value"

    @Test
    fun a501CleanupInterruptionsPreserveIntactCommittedJournalAndRecoverCleanly() {
        val cleanupStages = listOf(
            "after_first_backup_deleted",
            "after_both_backups_deleted",
            "before_ptr_deleted",
            "after_ptr_deleted_before_journal_deleted",
        )

        for (stage in cleanupStages) {
            val mainDir = tmp.newFolder("a501_committed_main_$stage")
            val saveDir = tmp.newFolder("a501_committed_save_$stage")
            val mainCipher = LocalUserKeyTestCipher()
            val saveCipher = LocalSaveTestCipher()
            val mainVault = AndroidUserKeyVault(null, { mainDir }, mainCipher)
            val saveVault = AndroidSaveProfileVault({ saveDir }, saveCipher)

            mainVault.saveRawPayload(kv("idps", synthHex(11, 16)), null)
            saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(12, 16))
            saveVault.saveActDat(synthBytes(13, 512))

            try {
                when (stage) {
                    "after_first_backup_deleted" -> {
                        CrossVaultCoordinator.onAfterFirstBackupDeletedForTest = {
                            throw CrossVaultCoordinator.SimulatedCrashError("Queda após 1º .bak em STATE_COMMITTED")
                        }
                    }
                    "after_both_backups_deleted" -> {
                        CrossVaultCoordinator.onAfterBothBackupsDeletedForTest = {
                            throw CrossVaultCoordinator.SimulatedCrashError("Queda após 2º .bak em STATE_COMMITTED")
                        }
                    }
                    "before_ptr_deleted" -> {
                        CrossVaultCoordinator.onBeforeDeleteControlFileForTest = { file ->
                            if (file.name == CrossVaultCoordinator.JOURNAL_PTR_FILE_NAME) {
                                throw CrossVaultCoordinator.SimulatedCrashError("Queda antes de remover vault_tx.ptr")
                            }
                        }
                    }
                    "after_ptr_deleted_before_journal_deleted" -> {
                        CrossVaultCoordinator.onBeforeDeleteControlFileForTest = { file ->
                            if (file.name == CrossVaultCoordinator.JOURNAL_FILE_NAME) {
                                throw CrossVaultCoordinator.SimulatedCrashError("Queda após remover .ptr e antes de remover .journal")
                            }
                        }
                    }
                }

                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(61, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(62, 16)).toByteArray(StandardCharsets.UTF_8)),
                    saveActDatBytes = synthBytes(63, 256),
                ).use { bundle ->
                    try {
                        importUnifiedKeyBundleAtomically(
                            bundle = bundle,
                            userKeyVault = mainVault,
                            saveVault = saveVault,
                            persistenceOrder = VaultPersistenceOrder.MAIN_FIRST,
                        )
                        fail("Esperava SimulatedCrashError no estágio $stage")
                    } catch (_: CrossVaultCoordinator.SimulatedCrashError) {
                        // esperado
                    }
                }
            } finally {
                CrossVaultCoordinator.resetTestHooksForTest()
            }

            val journalFile = File(mainDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
            val ptrFile = File(saveDir, CrossVaultCoordinator.JOURNAL_PTR_FILE_NAME)
            val mainBak = File(mainDir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
            val saveBak = File(saveDir, CrossVaultCoordinator.SAVE_BACKUP_FILE_NAME)

            // A5-01: O diário terminal JAMAIS pode ser sobrescrito com zeros antes do unlink
            assertJournalIntactWithState(journalFile, CrossVaultCoordinator.STATE_COMMITTED)

            when (stage) {
                "after_first_backup_deleted" -> {
                    assertFalse(mainBak.exists())
                    assertTrue(saveBak.isFile)
                    assertTrue(ptrFile.isFile)
                    assertPointerFileIntact(ptrFile, journalFile)
                }
                "after_both_backups_deleted" -> {
                    assertFalse(mainBak.exists())
                    assertFalse(saveBak.exists())
                    assertTrue(ptrFile.isFile)
                    assertPointerFileIntact(ptrFile, journalFile)
                }
                "before_ptr_deleted" -> {
                    assertFalse(mainBak.exists())
                    assertFalse(saveBak.exists())
                    assertTrue(ptrFile.isFile)
                    assertPointerFileIntact(ptrFile, journalFile)
                }
                "after_ptr_deleted_before_journal_deleted" -> {
                    assertFalse(mainBak.exists())
                    assertFalse(saveBak.exists())
                    assertFalse("vault_tx.ptr já deve ter sido removido antes de remover vault_tx.journal", ptrFile.exists())
                }
            }

            // Reinício simulado: encontra diário íntegro, valida pós-estado de ambos os cofres, conclui limpeza e desbloqueia mutações
            CrossVaultCoordinator.clearInMemoryLatchesForSimulatedProcessRestartForTest()
            val restartedMain = AndroidUserKeyVault(null, { mainDir }, mainCipher)
            val restartedSave = AndroidSaveProfileVault({ saveDir }, saveCipher)

            assertFalse("Cofre principal não pode ficar bloqueado após $stage", restartedMain.status().corrupted)
            assertFalse("Cofre de saves não pode ficar bloqueado após $stage", restartedSave.status().corrupted)
            assertFalse(journalFile.exists())
            assertFalse(ptrFile.exists())
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(mainDir))
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(saveDir))

            restartedMain.load()!!.useClear { loaded ->
                assertArrayEquals(synthBytes(61, 16), loaded.idps)
            }
            assertArrayEquals(synthBytes(62, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
            assertArrayEquals(synthBytes(63, 256), restartedSave.loadActDat())

            // Novas mutações devem funcionar normalmente em ambos os cofres
            restartedMain.saveRawPayload(kv("np_klic_key", synthHex(64, 16)), null)
            restartedSave.putFormatKey(SaveKeySlot.PSV_KEY_16, synthBytes(65, 16))
            UnifiedKeyBundle(
                mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(66, 16))),
                saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(67, 16)).toByteArray(StandardCharsets.UTF_8)),
            ).use { followUp ->
                importUnifiedKeyBundleAtomically(followUp, restartedMain, restartedSave)
            }
            restartedMain.load()!!.useClear { updated ->
                assertArrayEquals(synthBytes(66, 16), updated.idps)
                assertArrayEquals(synthBytes(64, 16), updated.npdrmKeys[UserKeySet.KEY_NP_KLIC_KEY])
            }
            assertArrayEquals(synthBytes(67, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
            assertArrayEquals(synthBytes(65, 16), restartedSave.getFormatKey(SaveKeySlot.PSV_KEY_16))
        }
    }

    @Test
    fun a501CleanupInterruptionsPreserveIntactRolledBackJournalAndRecoverCleanly() {
        val cleanupStages = listOf(
            "after_first_backup_deleted",
            "after_both_backups_deleted",
            "before_ptr_deleted",
            "after_ptr_deleted_before_journal_deleted",
        )

        for (stage in cleanupStages) {
            val mainDir = tmp.newFolder("a501_rb_main_$stage")
            val saveDir = tmp.newFolder("a501_rb_save_$stage")
            val mainCipher = LocalUserKeyTestCipher()
            val saveCipher = LocalSaveTestCipher()
            val mainVault = AndroidUserKeyVault(null, { mainDir }, mainCipher)
            val saveVault = AndroidSaveProfileVault({ saveDir }, saveCipher)

            mainVault.saveRawPayload(kv("idps", synthHex(21, 16)), null)
            saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(22, 16))
            saveVault.saveActDat(synthBytes(23, 512))

            try {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                    throw IllegalStateException("Falha simulada na promoção do 2º cofre ($stage)")
                }
                when (stage) {
                    "after_first_backup_deleted" -> {
                        CrossVaultCoordinator.onAfterFirstBackupDeletedForTest = {
                            throw CrossVaultCoordinator.SimulatedCrashError("Queda após 1º .bak em STATE_ROLLED_BACK")
                        }
                    }
                    "after_both_backups_deleted" -> {
                        CrossVaultCoordinator.onAfterBothBackupsDeletedForTest = {
                            throw CrossVaultCoordinator.SimulatedCrashError("Queda após 2º .bak em STATE_ROLLED_BACK")
                        }
                    }
                    "before_ptr_deleted" -> {
                        CrossVaultCoordinator.onBeforeDeleteControlFileForTest = { file ->
                            if (file.name == CrossVaultCoordinator.JOURNAL_PTR_FILE_NAME) {
                                throw CrossVaultCoordinator.SimulatedCrashError("Queda antes de remover vault_tx.ptr em rollback")
                            }
                        }
                    }
                    "after_ptr_deleted_before_journal_deleted" -> {
                        CrossVaultCoordinator.onBeforeDeleteControlFileForTest = { file ->
                            if (file.name == CrossVaultCoordinator.JOURNAL_FILE_NAME) {
                                throw CrossVaultCoordinator.SimulatedCrashError("Queda após remover .ptr e antes de remover .journal em rollback")
                            }
                        }
                    }
                }

                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(71, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(72, 16)).toByteArray(StandardCharsets.UTF_8)),
                    saveActDatBytes = synthBytes(73, 256),
                ).use { bundle ->
                    try {
                        importUnifiedKeyBundleAtomically(
                            bundle = bundle,
                            userKeyVault = mainVault,
                            saveVault = saveVault,
                            persistenceOrder = VaultPersistenceOrder.MAIN_FIRST,
                        )
                        fail("Esperava SimulatedCrashError no estágio de limpeza $stage")
                    } catch (_: CrossVaultCoordinator.SimulatedCrashError) {
                        // esperado
                    }
                }
            } finally {
                CrossVaultCoordinator.resetTestHooksForTest()
            }

            val journalFile = File(mainDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
            val ptrFile = File(saveDir, CrossVaultCoordinator.JOURNAL_PTR_FILE_NAME)
            val mainBak = File(mainDir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
            val saveBak = File(saveDir, CrossVaultCoordinator.SAVE_BACKUP_FILE_NAME)
            val saveStaged = File(saveDir, CrossVaultCoordinator.SAVE_STAGED_FILE_NAME)

            // A5-01: O diário STATE_ROLLED_BACK permanece 100% íntegro (magic + CRC32 válidos, sem zeroing)
            assertJournalIntactWithState(journalFile, CrossVaultCoordinator.STATE_ROLLED_BACK)

            when (stage) {
                "after_first_backup_deleted" -> {
                    assertFalse(mainBak.exists())
                    assertTrue(saveBak.isFile)
                    assertTrue(saveStaged.isFile)
                    assertTrue(ptrFile.isFile)
                    assertPointerFileIntact(ptrFile, journalFile)
                }
                "after_both_backups_deleted" -> {
                    assertFalse(mainBak.exists())
                    assertFalse(saveBak.exists())
                    assertTrue(saveStaged.isFile)
                    assertTrue(ptrFile.isFile)
                    assertPointerFileIntact(ptrFile, journalFile)
                }
                "before_ptr_deleted" -> {
                    assertFalse(mainBak.exists())
                    assertFalse(saveBak.exists())
                    assertFalse(saveStaged.exists())
                    assertTrue(ptrFile.isFile)
                    assertPointerFileIntact(ptrFile, journalFile)
                }
                "after_ptr_deleted_before_journal_deleted" -> {
                    assertFalse(mainBak.exists())
                    assertFalse(saveBak.exists())
                    assertFalse(saveStaged.exists())
                    assertFalse("vault_tx.ptr já deve ter sido removido antes do diário", ptrFile.exists())
                }
            }

            // Reinício simulado recupera de forma limpa sem travar os cofres
            CrossVaultCoordinator.clearInMemoryLatchesForSimulatedProcessRestartForTest()
            val restartedMain = AndroidUserKeyVault(null, { mainDir }, mainCipher)
            val restartedSave = AndroidSaveProfileVault({ saveDir }, saveCipher)

            assertFalse("Cofre principal não pode ficar bloqueado após rollback ($stage)", restartedMain.status().corrupted)
            assertFalse("Cofre de saves não pode ficar bloqueado após rollback ($stage)", restartedSave.status().corrupted)
            assertFalse(journalFile.exists())
            assertFalse(ptrFile.exists())
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(mainDir))
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(saveDir))

            restartedMain.load()!!.useClear { loaded ->
                assertArrayEquals(synthBytes(21, 16), loaded.idps)
            }
            assertArrayEquals(synthBytes(22, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
            assertArrayEquals(synthBytes(23, 512), restartedSave.loadActDat())

            // Confirma desbloqueio de novas mutações após recuperação
            restartedMain.saveRawPayload(kv("np_rif_key", synthHex(24, 16)), null)
            restartedSave.putFormatKey(SaveKeySlot.PSV_KEY_16, synthBytes(25, 16))
            assertArrayEquals(synthBytes(25, 16), restartedSave.getFormatKey(SaveKeySlot.PSV_KEY_16))
        }
    }

    @Test
    fun a501ControlFileUnlinkFailureLeavesJournalIntactAndLatchesUntilRecovered() {
        val dir = tmp.newFolder("a501_control_io_fail")
        val missingControl = File(dir, "absent_control.ptr")
        val hookCalled = AtomicBoolean(false)
        try {
            CrossVaultCoordinator.onBeforeDeleteControlFileForTest = { hookCalled.set(true) }
            CrossVaultCoordinator.deleteControlFileVerified(missingControl)
            assertFalse("Arquivo ausente deve ser ignorado sem acionar hook", hookCalled.get())
        } finally {
            CrossVaultCoordinator.resetTestHooksForTest()
        }

        val mainDir = tmp.newFolder("a501_unlink_io_main")
        val saveDir = tmp.newFolder("a501_unlink_io_save")
        val mainCipher = LocalUserKeyTestCipher()
        val saveCipher = LocalSaveTestCipher()
        val mainVault = AndroidUserKeyVault(null, { mainDir }, mainCipher)
        val saveVault = AndroidSaveProfileVault({ saveDir }, saveCipher)
        mainVault.saveRawPayload(kv("idps", synthHex(31, 16)), null)
        saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(32, 16))

        try {
            CrossVaultCoordinator.onBeforeDeleteControlFileForTest = { file ->
                if (file.name == CrossVaultCoordinator.JOURNAL_FILE_NAME) {
                    throw IOException("Falha simulada de E/S antes do unlink de vault_tx.journal")
                }
            }
            UnifiedKeyBundle(
                mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(81, 16))),
                saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(82, 16)).toByteArray(StandardCharsets.UTF_8)),
            ).use { bundle ->
                assertRecoveryPending {
                    importUnifiedKeyBundleAtomically(bundle, mainVault, saveVault)
                }
            }
        } finally {
            CrossVaultCoordinator.resetTestHooksForTest()
        }

        val journalFile = File(mainDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
        assertJournalIntactWithState(journalFile, CrossVaultCoordinator.STATE_COMMITTED)
        assertRecoveryPending { mainVault.saveRawPayload(kv("idps", synthHex(83, 16)), null) }
        assertRecoveryPending { saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(84, 16)) }

        CrossVaultCoordinator.clearInMemoryLatchesForSimulatedProcessRestartForTest()
        val recoveredMain = AndroidUserKeyVault(null, { mainDir }, mainCipher)
        val recoveredSave = AndroidSaveProfileVault({ saveDir }, saveCipher)
        assertFalse(journalFile.exists())
        assertFalse(recoveredMain.status().corrupted)
        assertFalse(recoveredSave.status().corrupted)
        recoveredMain.load()!!.useClear { loaded ->
            assertArrayEquals(synthBytes(81, 16), loaded.idps)
        }
        assertArrayEquals(synthBytes(82, 16), recoveredSave.getFormatKey(SaveKeySlot.VME_KEY_16))
    }

    @Test
    fun a502TerminalCommittedPersistenceFailuresPreserveArtifactsAndBlockNewMutations() {
        for (order in listOf(VaultPersistenceOrder.MAIN_FIRST, VaultPersistenceOrder.SAVE_FIRST)) {
            for (faultKind in listOf("sync_dir_failure", "atomic_move_not_supported")) {
                val mainDir = tmp.newFolder("a502_commit_${order.name}_$faultKind")
                val saveDir = tmp.newFolder("a502_commit_save_${order.name}_$faultKind")
                val mainCipher = LocalUserKeyTestCipher()
                val saveCipher = LocalSaveTestCipher()
                val mainVault = AndroidUserKeyVault(null, { mainDir }, mainCipher)
                val saveVault = AndroidSaveProfileVault({ saveDir }, saveCipher)

                mainVault.saveRawPayload(kv("idps", synthHex(41, 16)), null)
                saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(42, 16))
                saveVault.saveActDat(synthBytes(43, 512))

                val preMainBytes = File(mainDir, AndroidUserKeyVault.VAULT_FILE_NAME).readBytes()
                val preSaveBytes = File(saveDir, AndroidSaveProfileVault.VAULT_FILE_NAME).readBytes()
                val failArmed = AtomicBoolean(false)

                try {
                    CrossVaultCoordinator.onBeforeWriteJournalStateForTest = { nextState ->
                        if (nextState == CrossVaultCoordinator.STATE_COMMITTED) {
                            failArmed.set(true)
                        }
                    }
                    if (faultKind == "sync_dir_failure") {
                        CrossVaultCoordinator.onSyncDirectoryForTest = { dir ->
                            if (failArmed.compareAndSet(true, false)) {
                                throw IOException("Falha simulada em syncDirectoryStrict para ${dir.name} (STATE_COMMITTED)")
                            }
                        }
                    } else {
                        CrossVaultCoordinator.onAtomicMoveForTest = { from, to ->
                            if (failArmed.compareAndSet(true, false)) {
                                throw AtomicMoveNotSupportedException(
                                    from.absolutePath,
                                    to.absolutePath,
                                    "ATOMIC_MOVE não suportado simulado em STATE_COMMITTED",
                                )
                            }
                        }
                    }

                    UnifiedKeyBundle(
                        mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(91, 16))),
                        saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(92, 16)).toByteArray(StandardCharsets.UTF_8)),
                        saveActDatBytes = synthBytes(93, 256),
                    ).use { bundle ->
                        try {
                            importUnifiedKeyBundleAtomically(
                                bundle = bundle,
                                userKeyVault = mainVault,
                                saveVault = saveVault,
                                persistenceOrder = order,
                            )
                            fail("Esperava VaultRecoveryPendingException em STATE_COMMITTED ($order / $faultKind)")
                        } catch (pending: VaultRecoveryPendingException) {
                            if (faultKind == "sync_dir_failure") {
                                assertTrue(pending.cause is IOException)
                            } else {
                                assertTrue(pending.cause is AtomicMoveNotSupportedException)
                            }
                        }
                    }
                } finally {
                    CrossVaultCoordinator.resetTestHooksForTest()
                }

                // Backups (.bak), ponteiro (.ptr) e diário (.journal) DEVEM ser preservados sem executar limpeza!
                val journalFile = File(mainDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
                val ptrFile = File(saveDir, CrossVaultCoordinator.JOURNAL_PTR_FILE_NAME)
                val mainBak = File(mainDir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
                val saveBak = File(saveDir, CrossVaultCoordinator.SAVE_BACKUP_FILE_NAME)

                assertTrue("vault_tx.journal deve ser preservado ($order / $faultKind)", journalFile.isFile)
                assertTrue("vault_tx.ptr deve ser preservado ($order / $faultKind)", ptrFile.isFile)
                assertTrue("Backup do cofre principal deve ser preservado ($order / $faultKind)", mainBak.isFile)
                assertTrue("Backup do cofre de saves deve ser preservado ($order / $faultKind)", saveBak.isFile)
                assertArrayEquals(preMainBytes, mainBak.readBytes())
                assertArrayEquals(preSaveBytes, saveBak.readBytes())

                val expectedJournalState = if (faultKind == "atomic_move_not_supported") {
                    CrossVaultCoordinator.STATE_PROMOTING
                } else {
                    CrossVaultCoordinator.STATE_COMMITTED
                }
                assertJournalIntactWithState(journalFile, expectedJournalState)
                val preservedJournalBytes = journalFile.readBytes()

                // Novas mutações em AMBOS os cofres devem ser bloqueadas por VaultRecoveryPendingException
                assertTrue(mainVault.status().corrupted)
                assertTrue(saveVault.status().corrupted)
                assertNull(mainVault.load())
                assertNull(saveVault.loadSnapshot())
                assertRecoveryPending { mainVault.saveRawPayload(kv("idps", synthHex(51, 16)), null) }
                assertRecoveryPending { mainVault.clear() }
                assertRecoveryPending { saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(52, 16)) }
                assertRecoveryPending { saveVault.clear() }
                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(53, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(54, 16)).toByteArray(StandardCharsets.UTF_8)),
                ).use { blocked ->
                    assertRecoveryPending {
                        importUnifiedKeyBundleAtomically(blocked, mainVault, saveVault, persistenceOrder = order)
                    }
                }

                // Artefatos preservados permanecem intocados após tentativas bloqueadas
                assertArrayEquals(preservedJournalBytes, journalFile.readBytes())
                assertArrayEquals(preMainBytes, mainBak.readBytes())
                assertArrayEquals(preSaveBytes, saveBak.readBytes())

                // Após sanar falha transitória e simular reinício do processo, recupera sem perda silenciosa
                CrossVaultCoordinator.clearInMemoryLatchesForSimulatedProcessRestartForTest()
                val restartedMain = AndroidUserKeyVault(null, { mainDir }, mainCipher)
                val restartedSave = AndroidSaveProfileVault({ saveDir }, saveCipher)

                assertFalse(restartedMain.status().corrupted)
                assertFalse(restartedSave.status().corrupted)
                assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(mainDir))
                assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(saveDir))

                if (faultKind == "atomic_move_not_supported") {
                    // STATE_COMMITTED nunca substituiu o diário (permaneceu STATE_PROMOTING) -> reverte via .bak ao pré-estado!
                    restartedMain.load()!!.useClear { loaded ->
                        assertArrayEquals(synthBytes(41, 16), loaded.idps)
                    }
                    assertArrayEquals(synthBytes(42, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
                    assertArrayEquals(synthBytes(43, 512), restartedSave.loadActDat())
                } else {
                    // STATE_COMMITTED já estava íntegro no diário e ambos os alvos verificados -> conclui pós-estado!
                    restartedMain.load()!!.useClear { loaded ->
                        assertArrayEquals(synthBytes(91, 16), loaded.idps)
                    }
                    assertArrayEquals(synthBytes(92, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
                    assertArrayEquals(synthBytes(93, 256), restartedSave.loadActDat())
                }

                // Confirma desbloqueio de novas mutações
                restartedMain.saveRawPayload(kv("np_klic_key", synthHex(99, 16)), null)
                restartedSave.putFormatKey(SaveKeySlot.PSV_KEY_16, synthBytes(100, 16))
                assertArrayEquals(synthBytes(100, 16), restartedSave.getFormatKey(SaveKeySlot.PSV_KEY_16))
            }
        }
    }

    @Test
    fun a502TerminalRolledBackPersistenceFailuresAndStrictAtomicMovePreserveArtifactsAndBlockMutations() {
        // Validação direta de syncDirectoryStrict em diretório nulo/inexistente
        try {
            CrossVaultCoordinator.syncDirectoryStrict(null)
            fail("Esperava IOException para diretório nulo")
        } catch (_: IOException) {
            // esperado
        }
        try {
            CrossVaultCoordinator.syncDirectoryStrict(File(tmp.root, "missing_dir_for_sync"))
            fail("Esperava IOException para diretório inexistente")
        } catch (_: IOException) {
            // esperado
        }

        // Sem fallback não-atômico silencioso: AtomicMoveNotSupportedException na promoção do 2º cofre aciona rollback limpo
        run {
            val promoMainDir = tmp.newFolder("a502_promo_atomic_main")
            val promoSaveDir = tmp.newFolder("a502_promo_atomic_save")
            val promoMainCipher = LocalUserKeyTestCipher()
            val promoSaveCipher = LocalSaveTestCipher()
            val promoMain = AndroidUserKeyVault(null, { promoMainDir }, promoMainCipher)
            val promoSave = AndroidSaveProfileVault({ promoSaveDir }, promoSaveCipher)
            promoMain.saveRawPayload(kv("idps", synthHex(14, 16)), null)
            promoSave.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(15, 16))

            try {
                CrossVaultCoordinator.onAtomicMoveForTest = { from, to ->
                    if (to.name == AndroidSaveProfileVault.VAULT_FILE_NAME &&
                        from.name == CrossVaultCoordinator.SAVE_STAGED_FILE_NAME
                    ) {
                        throw AtomicMoveNotSupportedException(
                            from.absolutePath,
                            to.absolutePath,
                            "Promoção sem fallback não-atômico",
                        )
                    }
                }
                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(74, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(75, 16)).toByteArray(StandardCharsets.UTF_8)),
                ).use { b ->
                    try {
                        importUnifiedKeyBundleAtomically(b, promoMain, promoSave, VaultPersistenceOrder.MAIN_FIRST)
                        fail("Esperava propagação de AtomicMoveNotSupportedException sem fallback silencioso")
                    } catch (_: AtomicMoveNotSupportedException) {
                        // esperado
                    }
                }
            } finally {
                CrossVaultCoordinator.resetTestHooksForTest()
            }

            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(promoMainDir))
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(promoSaveDir))
            promoMain.load()!!.useClear { loaded ->
                assertArrayEquals(synthBytes(14, 16), loaded.idps)
            }
            assertArrayEquals(synthBytes(15, 16), promoSave.getFormatKey(SaveKeySlot.VME_KEY_16))
        }

        // Falhas em onSyncDirectoryForTest e AtomicMoveNotSupportedException durante persistência de STATE_ROLLED_BACK
        for (order in listOf(VaultPersistenceOrder.MAIN_FIRST, VaultPersistenceOrder.SAVE_FIRST)) {
            for (faultKind in listOf("sync_dir_failure", "atomic_move_not_supported")) {
                val mainDir = tmp.newFolder("a502_rb_${order.name}_$faultKind")
                val saveDir = tmp.newFolder("a502_rb_save_${order.name}_$faultKind")
                val mainCipher = LocalUserKeyTestCipher()
                val saveCipher = LocalSaveTestCipher()
                val mainVault = AndroidUserKeyVault(null, { mainDir }, mainCipher)
                val saveVault = AndroidSaveProfileVault({ saveDir }, saveCipher)

                mainVault.saveRawPayload(kv("idps", synthHex(45, 16)), null)
                saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(46, 16))
                saveVault.saveActDat(synthBytes(47, 512))

                val preMainBytes = File(mainDir, AndroidUserKeyVault.VAULT_FILE_NAME).readBytes()
                val preSaveBytes = File(saveDir, AndroidSaveProfileVault.VAULT_FILE_NAME).readBytes()
                val failArmed = AtomicBoolean(false)

                try {
                    CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                        throw IllegalStateException("Falha simulada na promoção do 2º cofre (${order.name})")
                    }
                    CrossVaultCoordinator.onBeforeWriteJournalStateForTest = { nextState ->
                        if (nextState == CrossVaultCoordinator.STATE_ROLLED_BACK) {
                            failArmed.set(true)
                        }
                    }
                    if (faultKind == "sync_dir_failure") {
                        CrossVaultCoordinator.onSyncDirectoryForTest = { dir ->
                            if (failArmed.compareAndSet(true, false)) {
                                throw IOException("Falha simulada em syncDirectoryStrict para ${dir.name} (STATE_ROLLED_BACK)")
                            }
                        }
                    } else {
                        CrossVaultCoordinator.onAtomicMoveForTest = { from, to ->
                            if (failArmed.compareAndSet(true, false)) {
                                throw AtomicMoveNotSupportedException(
                                    from.absolutePath,
                                    to.absolutePath,
                                    "ATOMIC_MOVE não suportado simulado em STATE_ROLLED_BACK",
                                )
                            }
                        }
                    }

                    UnifiedKeyBundle(
                        mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(95, 16))),
                        saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(96, 16)).toByteArray(StandardCharsets.UTF_8)),
                        saveActDatBytes = synthBytes(97, 256),
                    ).use { bundle ->
                        try {
                            importUnifiedKeyBundleAtomically(
                                bundle = bundle,
                                userKeyVault = mainVault,
                                saveVault = saveVault,
                                persistenceOrder = order,
                            )
                            fail("Esperava falha com VaultRecoveryPendingException suprimida em STATE_ROLLED_BACK")
                        } catch (primary: IllegalStateException) {
                            val suppressedPending = primary.suppressed
                                .filterIsInstance<VaultRecoveryPendingException>()
                                .singleOrNull()
                            assertNotNull(
                                "VaultRecoveryPendingException deve ser anexada à falha primária ($order / $faultKind)",
                                suppressedPending,
                            )
                            assertEquals(VaultRecoveryErrorReason.ROLLBACK_FAILED, suppressedPending!!.reason)
                            if (faultKind == "sync_dir_failure") {
                                assertTrue(hasCauseOfType<IOException>(suppressedPending))
                            } else {
                                assertTrue(hasCauseOfType<AtomicMoveNotSupportedException>(suppressedPending))
                            }
                        }
                    }
                } finally {
                    CrossVaultCoordinator.resetTestHooksForTest()
                }

                // Backups (.bak), ponteiro (.ptr) e diário (.journal) DEVEM permanecer preservados!
                val journalFile = File(mainDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
                val ptrFile = File(saveDir, CrossVaultCoordinator.JOURNAL_PTR_FILE_NAME)
                val mainBak = File(mainDir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
                val saveBak = File(saveDir, CrossVaultCoordinator.SAVE_BACKUP_FILE_NAME)

                assertTrue("vault_tx.journal deve ser preservado em falha de STATE_ROLLED_BACK", journalFile.isFile)
                assertTrue("vault_tx.ptr deve ser preservado em falha de STATE_ROLLED_BACK", ptrFile.isFile)
                assertTrue("Backup do cofre principal deve ser preservado", mainBak.isFile)
                assertTrue("Backup do cofre de saves deve ser preservado", saveBak.isFile)
                assertArrayEquals(preMainBytes, mainBak.readBytes())
                assertArrayEquals(preSaveBytes, saveBak.readBytes())

                val expectedJournalState = if (faultKind == "atomic_move_not_supported") {
                    CrossVaultCoordinator.STATE_ABORTING
                } else {
                    CrossVaultCoordinator.STATE_ROLLED_BACK
                }
                assertJournalIntactWithState(journalFile, expectedJournalState)
                val preservedJournalBytes = journalFile.readBytes()

                // Mutações bloqueadas em AMBOS os cofres por VaultRecoveryPendingException
                assertTrue(mainVault.status().corrupted)
                assertTrue(saveVault.status().corrupted)
                assertNull(mainVault.load())
                assertNull(saveVault.loadSnapshot())
                assertRecoveryPending { mainVault.saveRawPayload(kv("idps", synthHex(55, 16)), null) }
                assertRecoveryPending { mainVault.clear() }
                assertRecoveryPending { saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(56, 16)) }
                assertRecoveryPending { saveVault.clear() }
                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(57, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(58, 16)).toByteArray(StandardCharsets.UTF_8)),
                ).use { blocked ->
                    assertRecoveryPending {
                        importUnifiedKeyBundleAtomically(blocked, mainVault, saveVault, persistenceOrder = order)
                    }
                }

                assertArrayEquals(preservedJournalBytes, journalFile.readBytes())
                assertArrayEquals(preMainBytes, mainBak.readBytes())
                assertArrayEquals(preSaveBytes, saveBak.readBytes())

                // Reinício simulado conclui recuperação ao pré-estado sem qualquer perda silenciosa e desbloqueia mutações
                CrossVaultCoordinator.clearInMemoryLatchesForSimulatedProcessRestartForTest()
                val restartedMain = AndroidUserKeyVault(null, { mainDir }, mainCipher)
                val restartedSave = AndroidSaveProfileVault({ saveDir }, saveCipher)

                assertFalse(restartedMain.status().corrupted)
                assertFalse(restartedSave.status().corrupted)
                assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(mainDir))
                assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(saveDir))
                restartedMain.load()!!.useClear { loaded ->
                    assertArrayEquals(synthBytes(45, 16), loaded.idps)
                }
                assertArrayEquals(synthBytes(46, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
                assertArrayEquals(synthBytes(47, 512), restartedSave.loadActDat())

                restartedMain.saveRawPayload(kv("np_klic_key", synthHex(101, 16)), null)
                restartedSave.putFormatKey(SaveKeySlot.PSV_KEY_16, synthBytes(102, 16))
                assertArrayEquals(synthBytes(102, 16), restartedSave.getFormatKey(SaveKeySlot.PSV_KEY_16))
            }
        }
    }

    private fun assertJournalIntactWithState(journalFile: File, expectedState: Byte) {
        assertTrue("vault_tx.journal deve existir em disco", journalFile.isFile)
        val raw = journalFile.readBytes()
        assertTrue("vault_tx.journal não pode estar truncado (${raw.size} bytes)", raw.size >= 64)
        assertFalse("vault_tx.journal jamais pode estar zerado por scrubAndDelete", raw.all { it == 0.toByte() })

        val magic = ByteBuffer.wrap(raw, 0, 4).int
        assertEquals("Assinatura VTXJ inválida em vault_tx.journal", 0x5654584A, magic)

        val bodyLen = raw.size - 4
        val storedCrc = ByteBuffer.wrap(raw, bodyLen, 4).int
        val computedCrc = CRC32().apply { update(raw, 0, bodyLen) }.value.toInt()
        assertEquals("CRC32 de vault_tx.journal deve estar 100% íntegro", computedCrc, storedCrc)
        assertEquals(expectedState, CrossVaultCoordinator.readJournalStateForTest(journalFile))
    }

    private fun assertPointerFileIntact(ptrFile: File, expectedJournalFile: File) {
        val raw = ptrFile.readBytes()
        assertTrue("vault_tx.ptr não pode estar vazio", raw.isNotEmpty())
        assertFalse("vault_tx.ptr jamais pode estar zerado por scrubAndDelete", raw.all { it == 0.toByte() })
        assertEquals(expectedJournalFile.absolutePath, String(raw, StandardCharsets.UTF_8).trim())
    }

    private inline fun <reified T : Throwable> hasCauseOfType(root: Throwable?): Boolean {
        var cur = root
        val visited = HashSet<Throwable>()
        while (cur != null && visited.add(cur)) {
            if (cur is T) return true
            cur = cur.cause
        }
        return false
    }

    private fun assertRecoveryPending(block: () -> Any?) {
        try {
            block()
            fail("Esperava VaultRecoveryPendingException bloqueando mutação com recuperação pendente")
        } catch (_: VaultRecoveryPendingException) {
            // esperado
        }
    }

    private inline fun <R> UserKeySet.useClear(block: (UserKeySet) -> R): R =
        try {
            block(this)
        } finally {
            clear()
        }

    private class LocalUserKeyTestCipher : UserKeyBlobCipher {
        private val random = SecureRandom()
        private var key = SecretKeySpec(ByteArray(32) { (it * 13 + 7).toByte() }, "AES")

        override fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
            val iv = ByteArray(AndroidUserKeyVault.GCM_IV_BYTES).also(random::nextBytes)
            val cipher = Cipher.getInstance(AndroidUserKeyVault.TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(AndroidUserKeyVault.GCM_TAG_BITS, iv))
            return iv to cipher.doFinal(plain)
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(AndroidUserKeyVault.TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(AndroidUserKeyVault.GCM_TAG_BITS, iv))
            return cipher.doFinal(ciphertext)
        }

        override fun deleteKey() {
            key = SecretKeySpec(ByteArray(32).also(random::nextBytes), "AES")
        }
    }

    private class LocalSaveTestCipher : SaveVaultBlobCipher {
        private val random = SecureRandom()
        private var key = SecretKeySpec(ByteArray(32) { (it * 11 + 5).toByte() }, "AES")

        override fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
            val iv = ByteArray(AndroidSaveProfileVault.GCM_IV_BYTES).also(random::nextBytes)
            val cipher = Cipher.getInstance(AndroidSaveProfileVault.TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(AndroidSaveProfileVault.GCM_TAG_BITS, iv))
            return iv to cipher.doFinal(plain)
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(AndroidSaveProfileVault.TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(AndroidSaveProfileVault.GCM_TAG_BITS, iv))
            return cipher.doFinal(ciphertext)
        }

        override fun deleteKey() {
            key = SecretKeySpec(ByteArray(32).also(random::nextBytes), "AES")
        }
    }
}
