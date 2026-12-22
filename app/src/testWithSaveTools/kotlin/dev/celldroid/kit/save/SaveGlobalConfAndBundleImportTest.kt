package dev.celldroid.kit.save

import dev.celldroid.core.crypto.BinaryKeyBundleParser
import dev.celldroid.core.crypto.EcCurveParams
import dev.celldroid.core.crypto.GenericEcdsa160
import dev.celldroid.core.crypto.KeyCapability
import dev.celldroid.core.crypto.KeyParseErrorKind
import dev.celldroid.core.crypto.KeyParseException
import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UnifiedKeyBundle
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.kit.crypto.AndroidUserKeyVault
import dev.celldroid.kit.crypto.CrossVaultCoordinator
import dev.celldroid.kit.crypto.InMemoryUserKeyVault
import dev.celldroid.kit.crypto.UserKeyBlobCipher
import dev.celldroid.kit.crypto.VaultRecoveryErrorReason
import dev.celldroid.kit.crypto.VaultRecoveryPendingException
import dev.celldroid.kit.net.ConsoleFtpClient
import dev.celldroid.kit.net.ConsoleFtpException
import dev.celldroid.kit.net.FtpErrorCode
import dev.celldroid.kit.net.FtpTargetConfig
import dev.celldroid.kit.ui.screens.savetools.UnifiedSaveBundleOutcome
import dev.celldroid.kit.ui.screens.settings.applyUnifiedKeyBundle
import dev.celldroid.kit.ui.screens.settings.enforceSafDirectoryDepthLimit
import dev.celldroid.kit.ui.screens.settings.importExternalKeysFileText
import dev.celldroid.kit.ui.screens.settings.sanitizeErrorDetail
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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
 * Testes unitários sintéticos para importação de `global.conf`, mesclagem de pacotes unificados
 * em [SaveProfileVault] e atomicidade entre [InMemoryUserKeyVault] e [SaveProfileVault].
 */
class SaveGlobalConfAndBundleImportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
        ((Character.digit(hex[i * 2], 16) shl 4) or Character.digit(hex[i * 2 + 1], 16)).toByte()
    }

    private val secp160r1 = EcCurveParams(
        name = "test-secp160r1",
        p = hexToBytes("ffffffffffffffffffffffffffffffff7fffffff"),
        a = hexToBytes("ffffffffffffffffffffffffffffffff7ffffffc"),
        b = hexToBytes("1c97befc54bd7a8b65acf89f81d4d4adc565fa45"),
        n = hexToBytes("0100000000000000000001f4c8f927aed3ca752257"),
        gx = hexToBytes("4a96b5688ef573284664698968c38bb913cbfc82"),
        gy = hexToBytes("23a628553168947d59dcc912042351377ac5fb32"),
    )

    private fun synthBytes(seed: Int, length: Int): ByteArray =
        ByteArray(length) { idx -> (((seed * 29) + (idx * 17) + 0x23) and 0xFF).toByte() }

    private fun synthHex(seed: Int, byteLength: Int): String =
        synthBytes(seed, byteLength).joinToString("") { "%02X".format(it) }

    private fun synthByteList(seed: Int, byteLength: Int): String =
        synthBytes(seed, byteLength).joinToString(", ") { "0x%02X".format(it) }

    private fun kv(name: String, value: String, comment: String? = null): String =
        if (comment != null) "$name = $value $comment" else "$name = $value"

    @Test
    fun globalConfMapsAllFormatSlotsSupportsByteListsAndCommentsAndNeverCreatesProfiles() {
        val fullGlobalConf = buildString {
            appendLine("; Synthetic global configuration")
            appendLine("[global]")
            appendLine(kv("user_id", "00000000", "; generic user id"))
            appendLine(kv("console_id", "00".repeat(16), "# zero console id"))
            appendLine(kv("account_id", ""))
            appendLine(kv("syscon_manager_key", synthHex(1, 16), "; inline semicolon"))
            appendLine(kv("keygen_key", synthHex(2, 20), "# inline hash"))
            appendLine(kv("savegame_param_sfo_key", synthHex(3, 20), "// inline slash"))
            appendLine(kv("fallback_disc_hash_key", synthHex(4, 16)))
            appendLine(kv("authentication_id", synthByteList(5, 8)))
            appendLine(kv("pfd_entry_pad", synthByteList(6, 4)))
            appendLine(kv("vmp_key", synthHex(7, 16)))
            appendLine(kv("vmp_iv", synthByteList(8, 16)))
            appendLine(kv("vmp_salt", synthHex(9, 20)))
            appendLine(kv("psv_key", synthHex(10, 16)))
            appendLine(kv("psv_iv", synthHex(11, 16)))
            appendLine(kv("psv_seed", synthHex(12, 20)))
            appendLine(kv("vme_key", synthHex(13, 16)))
            appendLine(kv("portable_bundle", synthHex(14, 48)))
        }

        val parsedSlots = parseGlobalConfFormatSlots(fullGlobalConf)
        try {
            assertEquals(14, parsedSlots.size)
            assertArrayEquals(synthBytes(1, 16), parsedSlots[SaveKeySlot.PFD_SYSCON_MANAGER_16])
            assertArrayEquals(synthBytes(5, 8), parsedSlots[SaveKeySlot.PFD_AUTH_ID_8])
            assertArrayEquals(synthBytes(6, 4), parsedSlots[SaveKeySlot.PFD_ENTRY_PAD_4])
            assertArrayEquals(synthBytes(8, 16), parsedSlots[SaveKeySlot.VMP_IV_16])
            assertArrayEquals(synthBytes(12, 20), parsedSlots[SaveKeySlot.PSV_SALT_20])
            assertArrayEquals(synthBytes(14, 48), parsedSlots[SaveKeySlot.PORTABLE_KIRK_BUNDLE])
        } finally {
            parsedSlots.values.forEach { it.fill(0) }
        }

        val memVault = InMemorySaveProfileVault()
        val androidDir = tmp.newFolder("android_global_conf")
        val androidVault = AndroidSaveProfileVault(
            noBackupDirProvider = { androidDir },
            blobCipher = LocalAesGcmTestCipher(),
        )

        for (vault in listOf<SaveProfileVault>(memVault, androidVault)) {
            val importedCount = vault.importGlobalConfBytes(fullGlobalConf.toByteArray(StandardCharsets.UTF_8))
            assertEquals(14, importedCount)
            val st = vault.status()
            assertTrue("Nenhum perfil falso pode ser criado a partir de global.conf", st.profiles.isEmpty())
            assertTrue(st.hasFullPfdKeys)
            assertTrue(st.hasVmpKeys)
            assertTrue(st.hasPsvKeys)
            assertTrue(st.hasVmeKey)
            assertTrue(st.hasPortableKirkKeys)
            assertArrayEquals(synthBytes(3, 20), vault.getFormatKey(SaveKeySlot.PFD_SFO_HASH_20))
            assertArrayEquals(synthBytes(6, 4), vault.getFormatKey(SaveKeySlot.PFD_ENTRY_PAD_4))
        }

        // global.conf containing ONLY empty/zero user_id and console_id imports 0 slots and creates 0 profiles
        val zeroIdentityOnly = buildString {
            appendLine("[global]")
            appendLine(kv("user_id", "00000000"))
            appendLine(kv("console_id", "00".repeat(16)))
            appendLine("disc_hash_key = ; empty optional slot")
        }
        val emptyVault = InMemorySaveProfileVault()
        assertEquals(0, emptyVault.importGlobalConfText(zeroIdentityOnly))
        assertTrue(emptyVault.status().isEmpty)
        assertTrue(emptyVault.status().profiles.isEmpty())
    }

    @Test
    fun unifiedSaveBundleMergesWithoutOverwritingAbsentEntriesAndFailsAtomicallyOnErrors() {
        val dir = tmp.newFolder("android_bundle_merge")
        val cipher = LocalAesGcmTestCipher()
        val androidVault = AndroidSaveProfileVault(
            noBackupDirProvider = { dir },
            blobCipher = cipher,
        )
        val memVault = InMemorySaveProfileVault()

        val initialProfile = SavedConsoleProfile(
            id = "existing-user",
            label = "Console Principal",
            userId8 = "00000007",
            accountIdHex16 = synthHex(101, 8),
            idpsHex32 = synthHex(102, 16),
            psidHex32 = synthHex(103, 16),
        )
        val existingVme = synthBytes(104, 16)
        val existingSfid = synthBytes(105, 16)
        val existingPgk = synthBytes(106, 16)
        val existingAct = synthBytes(107, 4_152)

        for (vault in listOf<SaveProfileVault>(memVault, androidVault)) {
            vault.upsertProfile(initialProfile, makeActive = true)
            vault.putFormatKey(SaveKeySlot.VME_KEY_16, existingVme)
            vault.putSecureFileId("BLES00001", existingSfid)
            vault.putPortableGameKey("ULUS10001", existingPgk)
            vault.saveActDat(existingAct)

            val partialGlobal = buildString {
                appendLine("[global]")
                appendLine(kv("user_id", ""))
                appendLine(kv("console_id", "00".repeat(16)))
                appendLine(kv("syscon_manager_key", synthHex(111, 16)))
                appendLine(kv("keygen_key", synthHex(112, 20)))
                appendLine(kv("param_sfo_hash_key", synthHex(113, 20)))
            }
            val partialGames = buildString {
                appendLine("[BLES00002/BLUS30002]")
                appendLine(kv("secure_file_id:*", synthHex(114, 16)))
            }
            val partialPortable = kv("ULES00002", synthHex(115, 16))
            val batchText = buildString {
                appendLine(kv("psv_key", synthHex(116, 16)))
                appendLine(kv("psv_iv", synthHex(117, 16)))
                appendLine(kv("psv_salt", synthHex(118, 20)))
            }

            val summary = vault.importUnifiedSaveBundle(
                globalConfTexts = listOf(partialGlobal),
                gamesConfTexts = listOf(partialGames),
                gameKeysTexts = listOf(partialPortable),
                batchFormatTexts = listOf(batchText),
                actDatBytes = null, // absent in bundle -> must preserve existingAct
            )

            assertEquals(6, summary.formatSlotCount)
            assertEquals(2, summary.secureFileIdCount)
            assertEquals(1, summary.portableGameKeyCount)
            assertFalse(summary.actDatImported)

            // Absent existing entries and profile must remain completely intact
            assertEquals(1, vault.status().profiles.size)
            assertEquals("existing-user", vault.getActiveProfile()?.id)
            assertArrayEquals(existingVme, vault.getFormatKey(SaveKeySlot.VME_KEY_16))
            assertArrayEquals(existingSfid, vault.resolveSecureFileId("BLES00001"))
            assertArrayEquals(existingPgk, vault.resolvePortableGameKey("ULUS10001"))
            assertArrayEquals(existingAct, vault.loadActDat())

            // Newly merged entries must also be present
            assertArrayEquals(synthBytes(111, 16), vault.getFormatKey(SaveKeySlot.PFD_SYSCON_MANAGER_16))
            assertArrayEquals(synthBytes(114, 16), vault.resolveSecureFileId("BLES00002"))
            assertArrayEquals(synthBytes(114, 16), vault.resolveSecureFileId("BLUS30002"))
            assertArrayEquals(synthBytes(115, 16), vault.resolvePortableGameKey("ULES00002"))
            assertTrue(vault.status().hasCorePfdKeys)
            assertTrue(vault.status().hasPsvKeys)

            // Atomic failure: valid globalConf + invalid batch slot length must NOT apply globalConf!
            val badSecretHex = synthHex(199, 16)
            try {
                vault.importUnifiedSaveBundle(
                    globalConfTexts = listOf(kv("vme_key", badSecretHex)),
                    batchFormatTexts = listOf(kv("pfd_entry_pad", "0102")), // 2 bytes instead of 4
                )
                fail("Esperava SaveVaultException(INVALID_KEY_LENGTH)")
            } catch (e: SaveVaultException) {
                assertEquals(SaveVaultErrorKind.INVALID_KEY_LENGTH, e.kind)
                assertFalse(e.message.orEmpty().contains(badSecretHex, ignoreCase = true))
            }
            assertArrayEquals(existingVme, vault.getFormatKey(SaveKeySlot.VME_KEY_16))

            // Atomic failure on invalid games.conf must also roll back cleanly
            try {
                vault.importUnifiedSaveBundle(
                    globalConfTexts = listOf(kv("vme_key", badSecretHex)),
                    gamesConfTexts = listOf("[BLES99999]\nno_valid_entries = nothing"),
                )
                fail("Esperava SaveVaultException(INVALID_GAME_CONFIG)")
            } catch (e: SaveVaultException) {
                assertEquals(SaveVaultErrorKind.INVALID_GAME_CONFIG, e.kind)
            }
            assertArrayEquals(existingVme, vault.getFormatKey(SaveKeySlot.VME_KEY_16))
        }
    }

    @Test
    fun unifiedArchiveEndToEndImportsAtomicallyAcrossMainAndSaveVaults() {
        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val pub = GenericEcdsa160.derivePublicKey(secp160r1, priv)
        val curvesTable = ByteArray(BinaryKeyBundleParser.STANDARD_CURVES_TABLE_BYTES) { 0xFF.toByte() }.also { table ->
            val rec = ByteArray(BinaryKeyBundleParser.CURVE_RECORD_BYTES)
            secp160r1.p.copyInto(rec, 0)
            secp160r1.a.copyInto(rec, 20)
            secp160r1.b.copyInto(rec, 40)
            secp160r1.n.copyInto(rec, 60 + (21 - secp160r1.n.size))
            secp160r1.gx.copyInto(rec, 81)
            secp160r1.gy.copyInto(rec, 101)
            for (i in rec.indices) rec[i] = ((rec[i].toInt() and 0xFF) xor 0xFF).toByte()
            rec.copyInto(table, 7 * BinaryKeyBundleParser.CURVE_RECORD_BYTES)
        }
        val ctype7 = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(7).array()

        val dataKeys = buildString {
            appendLine("[NP_klic_key]")
            appendLine(kv("key", synthHex(131, 16)))
            appendLine("[NP_rif_key]")
            appendLine(kv("key", synthHex(132, 16)))
            appendLine("[NP_klic_free]")
            appendLine(kv("key", synthHex(133, 16)))
            appendLine("[appldr]")
            appendLine("type=SELF")
            appendLine("self_type=APP")
            appendLine("revision=0001")
            appendLine("ctype=07")
            appendLine(kv("erk", synthHex(134, 32)))
            appendLine(kv("riv", synthHex(135, 16)))
            appendLine(kv("pub", pub.joinToString("") { "%02x".format(it) }))
            appendLine(kv("priv", priv.joinToString("") { "%02x".format(it) }))
            appendLine("[appldr]")
            appendLine("type=SELF")
            appendLine("self_type=APP")
            appendLine("revision=0004")
            appendLine("ctype=07")
            appendLine(kv("erk", synthHex(136, 32)))
            appendLine(kv("riv", synthHex(137, 16)))
        }

        val globalConf = buildString {
            appendLine("[global]")
            appendLine(kv("user_id", "00000000"))
            appendLine(kv("console_id", "00".repeat(16)))
            appendLine(kv("syscon_manager_key", synthHex(141, 16)))
            appendLine(kv("keygen_key", synthHex(142, 20)))
            appendLine(kv("savegame_param_sfo_key", synthHex(143, 20)))
        }
        val gamesConf = "[BCES00500]\n${kv("secure_file_id:*", synthHex(144, 16))}\n"
        val gameKeys = "${kv("UCUS98700", synthHex(145, 16))}\n"
        val batchSlots = "${kv("vme_key", synthHex(146, 16))}\n"
        val actDat = synthBytes(147, 4_152)

        val zipBaos = ByteArrayOutputStream()
        ZipOutputStream(zipBaos).use { zos ->
            val files = linkedMapOf(
                "curves" to curvesTable,
                "app-key-0001" to synthBytes(150, 32),
                "app-iv-0001" to synthBytes(151, 16),
                "app-pub-0001" to pub,
                "app-priv-0001" to priv,
                "app-ctype-0001" to ctype7,
                "data/keys" to dataKeys.toByteArray(StandardCharsets.UTF_8),
                "global.conf" to globalConf.toByteArray(StandardCharsets.UTF_8),
                "games.conf" to gamesConf.toByteArray(StandardCharsets.UTF_8),
                "gamekeys.txt" to gameKeys.toByteArray(StandardCharsets.UTF_8),
                "extra_slots.cfg" to batchSlots.toByteArray(StandardCharsets.UTF_8),
                "act.dat" to actDat,
            )
            for ((name, bytes) in files) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }

        val mainVault = InMemoryUserKeyVault()
        val saveVault = InMemorySaveProfileVault()

        BinaryKeyBundleParser.parseArchiveUnified(zipBaos.toByteArray(), password = null).use { bundle ->
            val result = importUnifiedKeyBundleAtomically(bundle, mainVault, saveVault)
            assertNotNull(result.mainVaultStatus)
            assertEquals(KeyCapability.entries.toSet(), result.mainVaultStatus!!.capabilities)
            assertEquals(4, result.saveSummary.formatSlotCount)
            assertEquals(1, result.saveSummary.secureFileIdCount)
            assertEquals(1, result.saveSummary.portableGameKeyCount)
            assertTrue(result.saveSummary.actDatImported)
        }

        val loadedMain = mainVault.load()!!
        try {
            assertEquals(2, loadedMain.scetoolKeys.count { it.name == "appldr" })
        } finally {
            loadedMain.clear()
        }
        assertTrue(saveVault.status().profiles.isEmpty())
        assertTrue(saveVault.status().hasCorePfdKeys)
        assertTrue(saveVault.status().hasVmeKey)
        assertArrayEquals(synthBytes(144, 16), saveVault.resolveSecureFileId("BCES00500-SAVE"))
        assertArrayEquals(synthBytes(145, 16), saveVault.resolvePortableGameKey("UCUS98700"))
        assertArrayEquals(actDat, saveVault.loadActDat())

        // Cross-vault atomicity: if mainVault is corrupted, saveVault must NOT be modified
        mainVault.corrupted = true
        val blockedSavePayload = kv("vme_key", synthHex(181, 16)).toByteArray(StandardCharsets.UTF_8)
        val blockedBundle = UnifiedKeyBundle(
            mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(180, 16))),
            saveGlobalConfPayloads = listOf(blockedSavePayload),
        )
        try {
            importUnifiedKeyBundleAtomically(blockedBundle, mainVault, saveVault)
            fail("Esperava falha quando mainVault está corrompido")
        } catch (_: IllegalStateException) {
            // esperado
        } finally {
            blockedBundle.clear()
        }
        assertTrue("Payload sensível deve ser zerado no clear()", blockedSavePayload.all { it == 0.toByte() })
        assertArrayEquals(synthBytes(146, 16), saveVault.getFormatKey(SaveKeySlot.VME_KEY_16))
    }

    @Test
    fun atomicImportRollsBackEncryptedVaultsInBothPersistenceOrdersAndPreservesDecimalCtype20() = runBlocking {
        val mainDir = tmp.newFolder("atomic_main_vault")
        val saveDir = tmp.newFolder("atomic_save_vault")
        val userCipher = LocalUserKeyTestCipher()
        val saveCipher = LocalAesGcmTestCipher()
        val realMainVault = AndroidUserKeyVault(
            context = null,
            noBackupDirProvider = { mainDir },
            blobCipher = userCipher,
        )
        val realSaveVault = AndroidSaveProfileVault(
            noBackupDirProvider = { saveDir },
            blobCipher = saveCipher,
        )

        // A05: Save entry with 2-digit decimal ctype=20 (and unprefixed revision=0001) and verify reload keeps 20
        val initialMainPayload = buildString {
            appendLine(kv("idps", synthHex(10, 16)))
            appendLine("[decimal_ctype_entry]")
            appendLine("type=SELF")
            appendLine("revision=0001")
            appendLine("ctype=20")
            appendLine(kv("erk", synthHex(11, 16)))
            appendLine(kv("riv", synthHex(12, 16)))
        }
        realMainVault.saveRawPayload(initialMainPayload, null)
        realMainVault.load()!!.useClear { loaded ->
            assertEquals(20, loaded.scetoolKeys.single().ctype)
            assertArrayEquals(synthBytes(10, 16), loaded.idps)
        }

        // Also test legacy persisted format (raw "ctype=20" without 0x prefix written directly into encrypted vault)
        run {
            val legacyRawKeys = "[legacy_persisted]\ntype=SELF\nrevision=0001\nctype=20\n" +
                "${kv("erk", synthHex(11, 16))}\n${kv("riv", synthHex(12, 16))}"
            val kBytes = legacyRawKeys.toByteArray(StandardCharsets.UTF_8)
            val plain = ByteBuffer.allocate(8 + kBytes.size).putInt(kBytes.size).putInt(0).put(kBytes).array()
            val (iv, enc) = userCipher.encrypt(plain)
            File(mainDir, AndroidUserKeyVault.VAULT_FILE_NAME).outputStream().use {
                it.write(iv)
                it.write(enc)
            }
            realMainVault.load()!!.useClear { legacyLoaded ->
                assertEquals(20, legacyLoaded.scetoolKeys.single().ctype)
            }
            // Restore initial state with IDPS + entry
            realMainVault.clear()
            realMainVault.saveRawPayload(initialMainPayload, null)
        }

        val initialVme = synthBytes(20, 16)
        val initialAct = synthBytes(21, 4_152)
        realSaveVault.putFormatKey(SaveKeySlot.VME_KEY_16, initialVme)
        realSaveVault.saveActDat(initialAct)
        val preMainStatus = realMainVault.status()
        val preSaveStatus = realSaveVault.status()

        // Order 1 (MAIN_FIRST): realMainVault commits to disk, then saveVault fails during write -> realMainVault rolls back!
        val failingSaveVault = object : SaveProfileVault by realSaveVault {
            override fun importUnifiedSaveBundle(bundle: UnifiedKeyBundle): SaveBundleImportSummary {
                throw IllegalStateException("Falha simulada na gravação do cofre 2 (saveVault)")
            }
        }
        UnifiedKeyBundle(
            mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(99, 16))),
            saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(98, 16)).toByteArray(StandardCharsets.UTF_8)),
            saveActDatBytes = synthBytes(97, 256),
        ).use { bundle1 ->
            try {
                importUnifiedKeyBundleAtomically(
                    bundle = bundle1,
                    userKeyVault = realMainVault,
                    saveVault = failingSaveVault,
                    persistenceOrder = VaultPersistenceOrder.MAIN_FIRST,
                )
                fail("Esperava falha simulada em MAIN_FIRST")
            } catch (_: IllegalStateException) {
                // esperado
            }
        }
        assertEquals(preMainStatus, realMainVault.statusFlow.value)
        assertEquals(preMainStatus, realMainVault.status())
        realMainVault.load()!!.useClear { afterRollbackMain ->
            assertArrayEquals("IDPS original deve ser restaurado após rollback", synthBytes(10, 16), afterRollbackMain.idps)
            assertEquals(20, afterRollbackMain.scetoolKeys.single().ctype)
        }
        assertArrayEquals(initialVme, realSaveVault.getFormatKey(SaveKeySlot.VME_KEY_16))
        assertArrayEquals(initialAct, realSaveVault.loadActDat())

        // Order 2 (SAVE_FIRST): realSaveVault commits to disk, then userKeyVault cancels/fails -> realSaveVault rolls back!
        val cancellingMainVault = object : UserKeyVault by realMainVault {
            override fun saveKeySet(incoming: UserKeySet): UserKeyVaultStatus {
                throw CancellationException("Cancelamento simulado na gravação do cofre 2 (mainVault)")
            }
        }
        UnifiedKeyBundle(
            mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(88, 16))),
            saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(87, 16)).toByteArray(StandardCharsets.UTF_8)),
            saveActDatBytes = synthBytes(86, 512),
        ).use { bundle2 ->
            try {
                importUnifiedKeyBundleAtomically(
                    bundle = bundle2,
                    userKeyVault = cancellingMainVault,
                    saveVault = realSaveVault,
                    persistenceOrder = VaultPersistenceOrder.SAVE_FIRST,
                )
                fail("Esperava CancellationException em SAVE_FIRST")
            } catch (_: CancellationException) {
                // esperado
            }
        }
        assertEquals(preSaveStatus, realSaveVault.statusFlow.value)
        assertEquals(preSaveStatus, realSaveVault.status())
        assertArrayEquals("VME original deve ser restaurada após rollback", initialVme, realSaveVault.getFormatKey(SaveKeySlot.VME_KEY_16))
        assertArrayEquals("act.dat original deve ser restaurado após rollback", initialAct, realSaveVault.loadActDat())
        realMainVault.load()!!.useClear { afterSaveFirstRollback ->
            assertArrayEquals(synthBytes(10, 16), afterSaveFirstRollback.idps)
        }

        // B07 & M09: UI sanitizer masks hex sequences and withoutSaveTools outcome reports skipped save items
        assertFalse(sanitizeErrorDetail("sec_deadbeef", "SELF").contains("deadbeef", ignoreCase = true))
        assertFalse(sanitizeErrorDetail("a1b2c3d4", "RAP").contains("a1b2", ignoreCase = true))

        val memOnlyMain = InMemoryUserKeyVault()
        UnifiedKeyBundle(
            mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(55, 16))),
            saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(56, 16)).toByteArray(StandardCharsets.UTF_8)),
            saveActDatBytes = synthBytes(57, 128),
        ).use { mixedBundle ->
            val outcome = applyUnifiedKeyBundle(
                bundle = mixedBundle,
                onImportKeySet = { runCatching { memOnlyMain.saveKeySet(it) } },
                onImportUnifiedSaveBundle = null,
            )
            assertFalse(outcome.saveVaultAvailable)
            assertEquals(1, outcome.mainEntryCount)
            assertEquals(0, outcome.saveItemCount)
            assertEquals(2, outcome.skippedSaveItemCount)
            assertTrue(memOnlyMain.status().hasIdps)
        }

        // Save-only bundle when saveVaultAvailable == false must also report skippedSaveItemCount (not INVALID_BINARY_BUNDLE)
        val memOnlyMain2 = InMemoryUserKeyVault()
        UnifiedKeyBundle(
            mainKeys = null,
            saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(58, 16)).toByteArray(StandardCharsets.UTF_8)),
            saveGamesConfPayloads = listOf("[BLES00101]\n${kv("secure_file_id:*", synthHex(59, 16))}".toByteArray(StandardCharsets.UTF_8)),
            saveActDatBytes = synthBytes(60, 128),
        ).use { saveOnlyBundle ->
            val outcome = applyUnifiedKeyBundle(
                bundle = saveOnlyBundle,
                onImportKeySet = { runCatching { memOnlyMain2.saveKeySet(it) } },
                onImportUnifiedSaveBundle = { b ->
                    UnifiedSaveBundleOutcome(
                        mainEntryCount = 0,
                        saveItemCount = 0,
                        skippedSaveItemCount = b.savePayloadCount(),
                        saveVaultAvailable = false,
                        mainVaultPersisted = true,
                    )
                },
            )
            assertFalse(outcome.saveVaultAvailable)
            assertEquals(0, outcome.mainEntryCount)
            assertEquals(0, outcome.saveItemCount)
            assertEquals(3, outcome.skippedSaveItemCount)
        }
    }

    @Test
    fun ftpClientDedicatesReadActDatModeBlocksGenericExdataAccessAndZeroesSink() = runBlocking {
        // A03: READ_ACT_DAT allows ONLY exact ^/dev_hdd0/home/\d{8}/exdata/act\.dat$
        ConsoleFtpClient.enforceRemotePathAllowlist(
            normalizedPath = "/dev_hdd0/home/00000001/exdata/act.dat",
            mode = ConsoleFtpClient.FtpAccessMode.READ_ACT_DAT,
            allowXRegistryRead = false,
        )
        for (deniedForActMode in listOf(
            "/dev_hdd0/home/00000001/exdata",
            "/dev_hdd0/home/00000001/exdata/other.dat",
            "/dev_hdd0/home/00000001/savedata/BLES00001/PARAM.SFO",
            ConsoleFtpClient.XREGISTRY_REMOTE_PATH,
        )) {
            try {
                ConsoleFtpClient.enforceRemotePathAllowlist(
                    normalizedPath = deniedForActMode,
                    mode = ConsoleFtpClient.FtpAccessMode.READ_ACT_DAT,
                    allowXRegistryRead = true,
                )
                fail("Esperava ACCESS_DENIED_PATH em READ_ACT_DAT para $deniedForActMode")
            } catch (e: ConsoleFtpException) {
                assertEquals(FtpErrorCode.ACCESS_DENIED_PATH, e.code)
            }
        }

        // Generic READ must reject /exdata/act.dat as well as /exdata
        for (exdataPath in listOf("/dev_hdd0/home/00000001/exdata", "/dev_hdd0/home/00000001/exdata/act.dat")) {
            try {
                ConsoleFtpClient.enforceRemotePathAllowlist(
                    normalizedPath = exdataPath,
                    mode = ConsoleFtpClient.FtpAccessMode.READ,
                    allowXRegistryRead = true,
                )
                fail("Esperava ACCESS_DENIED_PATH em READ para $exdataPath")
            } catch (e: ConsoleFtpException) {
                assertEquals(FtpErrorCode.ACCESS_DENIED_PATH, e.code)
            }
        }

        // Generic downloadFile, downloadBytes, listDirectory, probeRemoteFileExistence, probeRemoteDirectoryExistence
        // must all reject /exdata/... immediately without connecting or listing!
        val ftp = ConsoleFtpClient()
        val unreachableCfg = FtpTargetConfig(host = "127.0.0.1", port = 1, connectTimeoutMs = 200, readTimeoutMs = 200)
        val dummyOut = ByteArrayOutputStream()
        for (op in listOf<suspend () -> Any>(
            { ftp.downloadFile(unreachableCfg, "/dev_hdd0/home/00000001/exdata/act.dat", dummyOut) },
            { ftp.downloadBytes(unreachableCfg, "/dev_hdd0/home/00000001/exdata/act.dat") },
            { ftp.listDirectory(unreachableCfg, "/dev_hdd0/home/00000001/exdata") },
            { ftp.probeRemoteFileExistence(unreachableCfg, "/dev_hdd0/home/00000001/exdata", "act.dat") },
            { ftp.probeRemoteDirectoryExistence(unreachableCfg, "/dev_hdd0/home/00000001/exdata") },
        )) {
            try {
                op()
                fail("Esperava ACCESS_DENIED_PATH para operação genérica em exdata")
            } catch (e: ConsoleFtpException) {
                assertEquals(FtpErrorCode.ACCESS_DENIED_PATH, e.code)
            }
        }

        // M07: ZeroingFtpByteSink grows cleanly and wipes internal buffer on wipe/close
        val sink = ConsoleFtpClient.ZeroingFtpByteSink(initialSize = 16)
        val payload = synthBytes(33, 200)
        sink.write(payload, 0, payload.size)
        assertArrayEquals(payload, sink.copyBytes())
        sink.wipe()
        assertEquals(0, sink.size)
        assertEquals(0, sink.copyBytes().size)
    }

    @Test
    fun crossVaultLockBarrierPreventsRollbackOverwriteAndRecoversAfterSimulatedCrash() {
        // A-R02 (1): Concurrent write barrier — rollback on vault 2 failure must NEVER clobber concurrent independent updates
        val barrierDir = tmp.newFolder("barrier_shared_vaults")
        val mainCipher = LocalUserKeyTestCipher()
        val saveCipher = LocalAesGcmTestCipher()
        val mainVault = AndroidUserKeyVault(
            context = null,
            noBackupDirProvider = { barrierDir },
            blobCipher = mainCipher,
        )
        val saveVault = AndroidSaveProfileVault(
            noBackupDirProvider = { barrierDir },
            blobCipher = saveCipher,
        )

        mainVault.saveRawPayload(kv("idps", synthHex(10, 16)), null)
        saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(20, 16))

        val hookReached = CountDownLatch(1)
        val allowRollbackProceed = CountDownLatch(1)
        val concurrentMainDone = AtomicBoolean(false)
        val concurrentSaveDone = AtomicBoolean(false)
        val concurrentErr = AtomicReference<Throwable?>(null)

        val concurrentMainThread = Thread {
            try {
                hookReached.await(5, TimeUnit.SECONDS)
                mainVault.saveRawPayload(kv("np_klic_key", synthHex(77, 16)), null)
                concurrentMainDone.set(true)
            } catch (t: Throwable) {
                concurrentErr.compareAndSet(null, t)
            }
        }
        val concurrentSaveThread = Thread {
            try {
                hookReached.await(5, TimeUnit.SECONDS)
                saveVault.putFormatKey(SaveKeySlot.PSV_KEY_16, synthBytes(78, 16))
                concurrentSaveDone.set(true)
            } catch (t: Throwable) {
                concurrentErr.compareAndSet(null, t)
            }
        }
        concurrentMainThread.start()
        concurrentSaveThread.start()

        try {
            CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                hookReached.countDown()
                allowRollbackProceed.await(200, TimeUnit.MILLISECONDS)
                assertFalse("Mutação concorrente no cofre principal deve aguardar a trava", concurrentMainDone.get())
                assertFalse("Mutação concorrente no cofre de saves deve aguardar a trava", concurrentSaveDone.get())
                throw IllegalStateException("Falha simulada após troca do cofre 1")
            }

            UnifiedKeyBundle(
                mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(99, 16))),
                saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(98, 16)).toByteArray(StandardCharsets.UTF_8)),
            ).use { bundle ->
                try {
                    importUnifiedKeyBundleAtomically(
                        bundle = bundle,
                        userKeyVault = mainVault,
                        saveVault = saveVault,
                        persistenceOrder = VaultPersistenceOrder.MAIN_FIRST,
                    )
                    fail("Esperava falha simulada em MAIN_FIRST")
                } catch (_: IllegalStateException) {
                    // esperado
                }
            }
        } finally {
            CrossVaultCoordinator.onAfterFirstVaultMoveForTest = null
            hookReached.countDown()
            allowRollbackProceed.countDown()
        }

        concurrentMainThread.join(5_000)
        concurrentSaveThread.join(5_000)
        assertEquals(null, concurrentErr.get())
        assertTrue(concurrentMainDone.get())
        assertTrue(concurrentSaveDone.get())

        mainVault.load()!!.useClear { loaded ->
            assertArrayEquals("IDPS deve reverter para valor pré-transação", synthBytes(10, 16), loaded.idps)
            assertArrayEquals(
                "Atualização concorrente independente np_klic_key jamais pode ser sobrescrita pelo rollback",
                synthBytes(77, 16),
                loaded.npdrmKeys[UserKeySet.KEY_NP_KLIC_KEY],
            )
        }
        assertArrayEquals(synthBytes(20, 16), saveVault.getFormatKey(SaveKeySlot.VME_KEY_16))
        assertArrayEquals(synthBytes(78, 16), saveVault.getFormatKey(SaveKeySlot.PSV_KEY_16))

        // A-R02 / A4-02 (2a): Queda entre promoção do cofre 1 e cofre 2 (STATE_PROMOTING, mesmo com .staged íntegro)
        // deve recuperar ESTRITAMENTE via ROLLBACK (jamais avançando transação não confirmada)
        for (order in listOf(VaultPersistenceOrder.MAIN_FIRST, VaultPersistenceOrder.SAVE_FIRST)) {
            val crashDir = tmp.newFolder("crash_mid_promote_${order.name}")
            val crashMainCipher = LocalUserKeyTestCipher()
            val crashSaveCipher = LocalAesGcmTestCipher()
            val v1Main = AndroidUserKeyVault(null, { crashDir }, crashMainCipher)
            val v1Save = AndroidSaveProfileVault({ crashDir }, crashSaveCipher)
            v1Main.saveRawPayload(kv("idps", synthHex(30, 16)), null)
            v1Save.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(31, 16))

            try {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                    throw CrossVaultCoordinator.SimulatedCrashError("Crash simulado entre cofre 1 e cofre 2")
                }
                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(61, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(62, 16)).toByteArray(StandardCharsets.UTF_8)),
                    saveActDatBytes = synthBytes(63, 512),
                ).use { crashBundle ->
                    try {
                        importUnifiedKeyBundleAtomically(crashBundle, v1Main, v1Save, persistenceOrder = order)
                        fail("Esperava SimulatedCrashError")
                    } catch (_: CrossVaultCoordinator.SimulatedCrashError) {
                        // esperado: diário em STATE_PROMOTING e arquivos .staged/.bak permanecem em disco
                    }
                }
            } finally {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = null
            }

            val journalOnDisk = File(crashDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
            assertTrue("Diário de recuperação deve existir após queda abrupta", journalOnDisk.isFile)
            assertEquals(CrossVaultCoordinator.STATE_PROMOTING, CrossVaultCoordinator.readJournalStateForTest(journalOnDisk))

            // Simula reinicialização do processo criando novas instâncias dos cofres
            val restartedMain = AndroidUserKeyVault(null, { crashDir }, crashMainCipher)
            val restartedSave = AndroidSaveProfileVault({ crashDir }, crashSaveCipher)

            assertFalse("Diário deve ser removido após recuperação automática", journalOnDisk.exists())
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(crashDir))
            restartedMain.load()!!.useClear { recoveredMain ->
                assertArrayEquals("Transação incompleta jamais pode avançar; deve reverter ao pré-estado", synthBytes(30, 16), recoveredMain.idps)
            }
            assertArrayEquals(synthBytes(31, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
            assertNull(restartedSave.loadActDat())
        }

        // A-R02 / A4-02 (2b): Queda APÓS STATE_COMMITTED persistido e ambos os destinos verificados conclui limpeza pós-commit
        for (order in listOf(VaultPersistenceOrder.MAIN_FIRST, VaultPersistenceOrder.SAVE_FIRST)) {
            val committedCrashDir = tmp.newFolder("crash_after_committed_${order.name}")
            val crashMainCipher = LocalUserKeyTestCipher()
            val crashSaveCipher = LocalAesGcmTestCipher()
            val v1Main = AndroidUserKeyVault(null, { committedCrashDir }, crashMainCipher)
            val v1Save = AndroidSaveProfileVault({ committedCrashDir }, crashSaveCipher)
            v1Main.saveRawPayload(kv("idps", synthHex(30, 16)), null)
            v1Save.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(31, 16))

            try {
                CrossVaultCoordinator.onAfterJournalCommittedForTest = {
                    throw CrossVaultCoordinator.SimulatedCrashError("Crash simulado após STATE_COMMITTED antes da limpeza")
                }
                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(61, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(62, 16)).toByteArray(StandardCharsets.UTF_8)),
                    saveActDatBytes = synthBytes(63, 512),
                ).use { crashBundle ->
                    try {
                        importUnifiedKeyBundleAtomically(crashBundle, v1Main, v1Save, persistenceOrder = order)
                        fail("Esperava SimulatedCrashError")
                    } catch (_: CrossVaultCoordinator.SimulatedCrashError) {
                        // esperado: STATE_COMMITTED já persistido, limpeza pendente
                    }
                }
            } finally {
                CrossVaultCoordinator.onAfterJournalCommittedForTest = null
            }

            val committedJournal = File(committedCrashDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
            assertTrue(committedJournal.isFile)
            assertEquals(CrossVaultCoordinator.STATE_COMMITTED, CrossVaultCoordinator.readJournalStateForTest(committedJournal))
            assertTrue(File(committedCrashDir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME).delete())

            val restartedMain = AndroidUserKeyVault(null, { committedCrashDir }, crashMainCipher)
            val restartedSave = AndroidSaveProfileVault({ committedCrashDir }, crashSaveCipher)
            assertFalse(committedJournal.exists())
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(committedCrashDir))
            restartedMain.load()!!.useClear { recoveredMain ->
                assertArrayEquals(synthBytes(61, 16), recoveredMain.idps)
            }
            assertArrayEquals(synthBytes(62, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
            assertArrayEquals(synthBytes(63, 512), restartedSave.loadActDat())
        }

        // A-R02 (3): Crash recovery ROLLBACK — if staged vault 2 file was lost/truncated before replay, startup rolls back vault 1
        val rbCrashDir = tmp.newFolder("crash_rollback")
        val rbMainCipher = LocalUserKeyTestCipher()
        val rbSaveCipher = LocalAesGcmTestCipher()
        val rbMain = AndroidUserKeyVault(null, { rbCrashDir }, rbMainCipher)
        val rbSave = AndroidSaveProfileVault({ rbCrashDir }, rbSaveCipher)
        rbMain.saveRawPayload(kv("idps", synthHex(41, 16)), null)
        rbSave.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(42, 16))

        try {
            CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                throw CrossVaultCoordinator.SimulatedCrashError("Crash antes da gravação do cofre 2")
            }
            UnifiedKeyBundle(
                mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(91, 16))),
                saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(92, 16)).toByteArray(StandardCharsets.UTF_8)),
            ).use { b ->
                try {
                    importUnifiedKeyBundleAtomically(b, rbMain, rbSave, VaultPersistenceOrder.MAIN_FIRST)
                    fail("Esperava SimulatedCrashError")
                } catch (_: CrossVaultCoordinator.SimulatedCrashError) {
                    // esperado
                }
            }
        } finally {
            CrossVaultCoordinator.onAfterFirstVaultMoveForTest = null
        }

        // Simula perda/truncamento do arquivo staged do cofre 2 antes da reinicialização -> deve acionar rollback via .bak!
        assertTrue(File(rbCrashDir, CrossVaultCoordinator.SAVE_STAGED_FILE_NAME).delete())
        val recoveredAfterAbortMain = AndroidUserKeyVault(null, { rbCrashDir }, rbMainCipher)
        val recoveredAfterAbortSave = AndroidSaveProfileVault({ rbCrashDir }, rbSaveCipher)

        assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(rbCrashDir))
        recoveredAfterAbortMain.load()!!.useClear { loaded ->
            assertArrayEquals("Cofre 1 deve reverter ao estado anterior", synthBytes(41, 16), loaded.idps)
        }
        assertArrayEquals(synthBytes(42, 16), recoveredAfterAbortSave.getFormatKey(SaveKeySlot.VME_KEY_16))
    }

    @Test
    fun commitRemoteProfilesAndOptionalActDatCommitsOnceAtomicallyAndLeavesVaultUntouchedOnFailure() {
        // A-R03 (vault side)
        val dir = tmp.newFolder("atomic_remote_profiles")
        val encryptCounter = AtomicInteger(0)
        val baseCipher = LocalAesGcmTestCipher()
        val countingCipher = object : SaveVaultBlobCipher by baseCipher {
            override fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
                encryptCounter.incrementAndGet()
                return baseCipher.encrypt(plain)
            }
        }
        val androidVault = AndroidSaveProfileVault(
            noBackupDirProvider = { dir },
            blobCipher = countingCipher,
        )
        val memVault = InMemorySaveProfileVault()

        val initialActive = SavedConsoleProfile(
            id = "existing-active",
            label = "Perfil Inicial",
            userId8 = "00000001",
            accountIdHex16 = synthHex(1, 8),
            psidHex32 = synthHex(2, 16),
            idpsHex32 = synthHex(3, 16),
        )
        val initialAct = synthBytes(4, 4_152)

        for (vault in listOf<SaveProfileVault>(memVault, androidVault)) {
            vault.upsertProfile(initialActive, makeActive = true)
            vault.saveActDat(initialAct)
            val preStatus = vault.status()
            val preDiskBytes = if (vault === androidVault) {
                File(dir, AndroidSaveProfileVault.VAULT_FILE_NAME).readBytes()
            } else {
                null
            }

            val validFirst = SavedConsoleProfile(
                id = "remote-00000002",
                label = "Jogador 2",
                userId8 = "00000002",
                idpsHex32 = synthHex(5, 16),
            )
            val invalidSecond = SavedConsoleProfile(
                id = "remote-00000003",
                label = "Jogador 3",
                userId8 = "00000003",
                psidHex32 = "ZZZZ_NOT_HEX",
            )

            // 1. Invalid 2nd profile must NOT persist 1st profile or alter active profile
            try {
                vault.commitRemoteProfilesAndOptionalActDat(
                    profiles = listOf(validFirst, invalidSecond),
                    actDatBytes = synthBytes(6, 4_152),
                    activateProfileId = validFirst.id,
                )
                fail("Esperava SaveVaultException para psidHex32 inválido")
            } catch (_: SaveVaultException) {
                // esperado
            }
            assertEquals(preStatus, vault.status())
            assertEquals("existing-active", vault.getActiveProfile()?.id)
            assertArrayEquals(initialAct, vault.loadActDat())

            // 2. Empty act.dat must fail atomically leaving profiles untouched
            try {
                vault.commitRemoteProfilesAndOptionalActDat(
                    profiles = listOf(validFirst),
                    actDatBytes = ByteArray(0),
                    activateProfileId = validFirst.id,
                )
                fail("Esperava SaveVaultException(INVALID_ACT_DAT) para act.dat vazio")
            } catch (e: SaveVaultException) {
                assertEquals(SaveVaultErrorKind.INVALID_ACT_DAT, e.kind)
            }
            assertEquals(preStatus, vault.status())

            // 3. Oversized act.dat (> 64 KiB) must fail atomically leaving profiles untouched
            try {
                vault.commitRemoteProfilesAndOptionalActDat(
                    profiles = listOf(validFirst),
                    actDatBytes = ByteArray(65_537) { 0x11 },
                    activateProfileId = validFirst.id,
                )
                fail("Esperava SaveVaultException(INVALID_ACT_DAT) para act.dat acima de 64 KiB")
            } catch (e: SaveVaultException) {
                assertEquals(SaveVaultErrorKind.INVALID_ACT_DAT, e.kind)
            }
            assertEquals(preStatus, vault.status())

            // 4. Unknown activateProfileId must fail atomically leaving vault untouched
            try {
                vault.commitRemoteProfilesAndOptionalActDat(
                    profiles = listOf(validFirst),
                    actDatBytes = null,
                    activateProfileId = "missing-profile-id",
                )
                fail("Esperava SaveVaultException(INVALID_PROFILE) para activateProfileId inexistente")
            } catch (e: SaveVaultException) {
                assertEquals(SaveVaultErrorKind.INVALID_PROFILE, e.kind)
            }
            assertEquals(preStatus, vault.status())
            if (preDiskBytes != null) {
                assertArrayEquals(preDiskBytes, File(dir, AndroidSaveProfileVault.VAULT_FILE_NAME).readBytes())
            }

            // 5. Valid combined commit executes in ONE single encrypted write
            val writesBefore = encryptCounter.get()
            val validSecond = SavedConsoleProfile(
                id = "remote-00000003",
                label = "Jogador 3",
                userId8 = "00000003",
                accountIdHex16 = synthHex(7, 8),
                psidHex32 = synthHex(8, 16),
                idpsHex32 = synthHex(5, 16),
            )
            val newAct = synthBytes(9, 4_152)
            val committed = vault.commitRemoteProfilesAndOptionalActDat(
                profiles = listOf(validFirst, validSecond),
                actDatBytes = newAct,
                activateProfileId = validSecond.id,
            )
            if (vault === androidVault) {
                assertEquals("Deve realizar apenas UMA gravação cifrada atômica", writesBefore + 1, encryptCounter.get())
            }
            assertEquals(3, committed.profiles.size)
            assertEquals(validSecond.id, committed.activeProfileId)
            assertEquals(validSecond.id, vault.getActiveProfile()?.id)
            assertArrayEquals(newAct, vault.loadActDat())
        }
    }

    @Test
    fun externalStandaloneKeysFileUsesHexCtype32WhileInternalReloadKeepsDecimal20AndSafDepthUsesFive() = runBlocking {
        // M-R03: Standalone external `keys` file with ONLY SELF sections (no [np_klic_key] markers) and ctype=20
        val standaloneSelfKeys = buildString {
            appendLine("[appldr]")
            appendLine("type=SELF")
            appendLine("self_type=APP")
            appendLine("revision=0001")
            appendLine("ctype=20")
            appendLine(kv("erk", synthHex(51, 32)))
            appendLine(kv("riv", synthHex(52, 16)))
        }
        assertFalse(ScetoolKeyParser.hasExplicitDataKeysMarkers(standaloneSelfKeys))

        val dirDirect = tmp.newFolder("m_r03_direct")
        val cipherDirect = LocalUserKeyTestCipher()
        val vaultDirect = AndroidUserKeyVault(null, { dirDirect }, cipherDirect)
        importExternalKeysFileText(
            rawText = standaloneSelfKeys,
            asCurves = false,
            userKeyVault = vaultDirect,
        )
        vaultDirect.load()!!.useClear { loaded ->
            assertEquals("ctype=20 externo deve ser interpretado como 0x20 = 32", 32, loaded.scetoolKeys.single().ctype)
        }
        // Internal persisted reload via new vault instance keeps 32 (serialized as ctype=0x20)
        AndroidUserKeyVault(null, { dirDirect }, cipherDirect).load()!!.useClear { reloaded ->
            assertEquals(32, reloaded.scetoolKeys.single().ctype)
        }

        // Also test via onImportKeySet callback path (used when PkgStudioNavGraph invokes KeysSettingsScreen)
        val dirCallback = tmp.newFolder("m_r03_callback")
        val vaultCallback = AndroidUserKeyVault(null, { dirCallback }, LocalUserKeyTestCipher())
        importExternalKeysFileText(
            rawText = standaloneSelfKeys,
            asCurves = false,
            onImportKeySet = { ks -> runCatching { vaultCallback.saveKeySet(ks) } },
        )
        vaultCallback.load()!!.useClear { loaded ->
            assertEquals(32, loaded.scetoolKeys.single().ctype)
        }

        // Internal persisted reload strictly uses allowUnprefixedHexCtype = false -> legacy persisted ctype=20 stays decimal 20
        val dirLegacy = tmp.newFolder("m_r03_legacy_reload")
        val legacyCipher = LocalUserKeyTestCipher()
        val kBytes = standaloneSelfKeys.toByteArray(StandardCharsets.UTF_8)
        val plain = ByteBuffer.allocate(8 + kBytes.size).putInt(kBytes.size).putInt(0).put(kBytes).array()
        val (iv, enc) = legacyCipher.encrypt(plain)
        File(dirLegacy, AndroidUserKeyVault.VAULT_FILE_NAME).outputStream().use {
            it.write(iv)
            it.write(enc)
        }
        AndroidUserKeyVault(null, { dirLegacy }, legacyCipher).load()!!.useClear { legacyReloaded ->
            assertEquals("Reload interno do cofre deve preservar ctype decimal 20", 20, legacyReloaded.scetoolKeys.single().ctype)
        }

        // B-R03: SAF folder depth guard reuses BinaryKeyBundleParser.MAX_DIRECTORY_DEPTH (5)
        for (d in 0 until BinaryKeyBundleParser.MAX_DIRECTORY_DEPTH) {
            enforceSafDirectoryDepthLimit(d, "excedeu")
        }
        try {
            enforceSafDirectoryDepthLimit(BinaryKeyBundleParser.MAX_DIRECTORY_DEPTH, "excedeu")
            fail("Esperava KeyParseException(BUNDLE_TOO_LARGE) na profundidade ${BinaryKeyBundleParser.MAX_DIRECTORY_DEPTH}")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.BUNDLE_TOO_LARGE, e.kind)
        }
    }

    @Test
    fun ftpDownloadBytesAndDownloadXRegistrySysUseZeroingSinkOnSuccessAndFailure() = runBlocking {
        // M-R02: Verify downloadXRegistrySys / downloadBytes transfer and bounded failure via loopback mini-FTP
        val xRegPayload = synthBytes(84, 24_000)
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { controlServer ->
            val serverPort = controlServer.localPort
            val serverThread = Thread {
                repeat(2) {
                    val ctrl = runCatching { controlServer.accept() }.getOrNull() ?: return@Thread
                    ctrl.use { socket ->
                        socket.soTimeout = 3_000
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
                        fun reply(line: String) {
                            writer.write("$line\r\n")
                            writer.flush()
                        }
                        reply("220 MiniFTP Ready")
                        var passiveServer: ServerSocket? = null
                        try {
                            while (true) {
                                val cmdLine = reader.readLine() ?: break
                                val upper = cmdLine.uppercase()
                                when {
                                    upper.startsWith("USER ") -> reply("331 User OK")
                                    upper.startsWith("PASS ") -> reply("230 Logged in")
                                    upper.startsWith("TYPE ") -> reply("200 Binary")
                                    upper.startsWith("CWD ") -> reply("250 Directory changed")
                                    upper.startsWith("SIZE ") -> reply("213 ${xRegPayload.size}")
                                    upper == "EPSV" -> {
                                        passiveServer?.close()
                                        val ps = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
                                        passiveServer = ps
                                        reply("229 Entering Extended Passive Mode (|||${ps.localPort}|)")
                                    }
                                    upper.startsWith("RETR ") -> {
                                        val ps = passiveServer ?: break
                                        reply("150 Opening binary data connection")
                                        ps.accept().use { dataSock ->
                                            dataSock.getOutputStream().use { out ->
                                                out.write(xRegPayload)
                                                out.flush()
                                            }
                                        }
                                        ps.close()
                                        passiveServer = null
                                        reply("226 Transfer complete")
                                    }
                                    upper == "QUIT" -> {
                                        reply("221 Bye")
                                        break
                                    }
                                    else -> reply("502 Unsupported")
                                }
                            }
                        } finally {
                            runCatching { passiveServer?.close() }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val ftp = ConsoleFtpClient { arrayOf(InetAddress.getByName("127.0.0.1")) }
            val cfg = FtpTargetConfig(
                host = "127.0.0.1",
                port = serverPort,
                connectTimeoutMs = 2_000,
                readTimeoutMs = 2_000,
            )

            // Default downloadBytes without allowXRegistryRead blocks /dev_flash2/etc/xRegistry.sys
            try {
                ftp.downloadBytes(cfg, ConsoleFtpClient.XREGISTRY_REMOTE_PATH)
                fail("Esperava ACCESS_DENIED_PATH sem allowXRegistryRead")
            } catch (e: ConsoleFtpException) {
                assertEquals(FtpErrorCode.ACCESS_DENIED_PATH, e.code)
            }

            // Opt-in downloadXRegistrySys succeeds and returns exact payload
            val downloaded = ftp.downloadXRegistrySys(cfg)
            assertArrayEquals(xRegPayload, downloaded)
            downloaded.fill(0)

            // Exceeding maxBytes throws TOO_LARGE and wipes intermediate ZeroingFtpByteSink in finally
            try {
                ftp.downloadXRegistrySys(cfg, maxBytes = 1024L)
                fail("Esperava TOO_LARGE quando remoto excede maxBytes")
            } catch (e: ConsoleFtpException) {
                assertEquals(FtpErrorCode.TOO_LARGE, e.code)
            }

            serverThread.join(3_000)
        }
    }

    @Test
    fun rollbackRestoreFailurePreservesJournalAndBackupsAndBlocksMutationsAcrossBothVaults() {
        for (order in listOf(VaultPersistenceOrder.MAIN_FIRST, VaultPersistenceOrder.SAVE_FIRST)) {
            val mainDir = tmp.newFolder("rb_double_fail_main_${order.name}")
            val saveDir = tmp.newFolder("rb_double_fail_save_${order.name}")
            val mainCipher = LocalUserKeyTestCipher()
            val saveCipher = LocalAesGcmTestCipher()
            val mainVault = AndroidUserKeyVault(null, { mainDir }, mainCipher)
            val saveVault = AndroidSaveProfileVault({ saveDir }, saveCipher)

            mainVault.saveRawPayload(kv("idps", synthHex(15, 16)), null)
            saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(16, 16))
            saveVault.upsertProfile(
                SavedConsoleProfile(
                    id = "prof-rb",
                    label = "Perfil Inicial",
                    userId8 = "00000001",
                    idpsHex32 = synthHex(17, 16),
                ),
                makeActive = true,
            )

            val initialMainDisk = File(mainDir, AndroidUserKeyVault.VAULT_FILE_NAME).readBytes()
            val initialSaveDisk = File(saveDir, AndroidSaveProfileVault.VAULT_FILE_NAME).readBytes()

            try {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                    throw IllegalStateException("Falha simulada na promoção do 2º cofre (${order.name})")
                }
                CrossVaultCoordinator.onBeforeRollbackRestoreForTest = {
                    throw IOException("Falha simulada de E/S na restauração do 1º cofre (${order.name})")
                }
                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(95, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(96, 16)).toByteArray(StandardCharsets.UTF_8)),
                    saveActDatBytes = synthBytes(97, 256),
                ).use { bundle ->
                    try {
                        importUnifiedKeyBundleAtomically(bundle, mainVault, saveVault, persistenceOrder = order)
                        fail("Esperava falha de promoção/rollback em ${order.name}")
                    } catch (primary: IllegalStateException) {
                        assertTrue(
                            "Erro de recuperação pendente deve constar como suprimido na falha primária",
                            primary.suppressed.any { it is VaultRecoveryPendingException },
                        )
                    }
                }
            } finally {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = null
                CrossVaultCoordinator.onBeforeRollbackRestoreForTest = null
            }

            // vault_tx.journal, vault_tx.ptr e backups (.bak) DEVEM ser integralmente preservados!
            val journalFile = File(mainDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
            val ptrFile = File(saveDir, CrossVaultCoordinator.JOURNAL_PTR_FILE_NAME)
            val mainBak = File(mainDir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
            val saveBak = File(saveDir, CrossVaultCoordinator.SAVE_BACKUP_FILE_NAME)
            assertTrue("vault_tx.journal deve ser preservado após falha no rollback", journalFile.isFile)
            assertTrue("vault_tx.ptr deve ser preservado quando cofres usam diretórios distintos", ptrFile.isFile)
            assertTrue("Backup do cofre principal deve ser preservado", mainBak.isFile)
            assertTrue("Backup do cofre de saves deve ser preservado", saveBak.isFile)
            assertArrayEquals("Backup do cofre principal deve corresponder exatamente ao pré-estado", initialMainDisk, mainBak.readBytes())
            assertArrayEquals("Backup do cofre de saves deve corresponder exatamente ao pré-estado", initialSaveDisk, saveBak.readBytes())

            val journalSnapshot = journalFile.readBytes()
            val mainDiskAfterFailedRb = File(mainDir, AndroidUserKeyVault.VAULT_FILE_NAME).readBytes()
            val saveDiskAfterFailedRb = File(saveDir, AndroidSaveProfileVault.VAULT_FILE_NAME).readBytes()

            assertTrue(mainVault.status().corrupted)
            assertTrue(saveVault.status().corrupted)
            assertNull(mainVault.load())
            assertNull(saveVault.loadSnapshot())

            // Todas as mutações subsequentes em AMBOS os cofres devem ser bloqueadas com VaultRecoveryPendingException
            assertRecoveryPending { mainVault.saveRawPayload(kv("idps", synthHex(50, 16)), null) }
            assertRecoveryPending { mainVault.saveKeySet(ScetoolKeyParser.parse(kv("idps", synthHex(51, 16)))) }
            assertRecoveryPending { mainVault.clear() }
            assertRecoveryPending { saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(52, 16)) }
            assertRecoveryPending {
                saveVault.upsertProfile(SavedConsoleProfile(id = "blocked", label = "Bloqueado", userId8 = "00000002"))
            }
            assertRecoveryPending { saveVault.importGlobalConfText(kv("vme_key", synthHex(53, 16))) }
            assertRecoveryPending { saveVault.clear() }
            UnifiedKeyBundle(
                mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(54, 16))),
                saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(55, 16)).toByteArray(StandardCharsets.UTF_8)),
            ).use { nextBundle ->
                assertRecoveryPending {
                    importUnifiedKeyBundleAtomically(nextBundle, mainVault, saveVault, persistenceOrder = order)
                }
            }

            // Nenhum arquivo em disco pode ter sido sobrescrito ou apagado pelas tentativas bloqueadas
            assertArrayEquals(journalSnapshot, journalFile.readBytes())
            assertArrayEquals(initialMainDisk, mainBak.readBytes())
            assertArrayEquals(initialSaveDisk, saveBak.readBytes())
            assertArrayEquals(mainDiskAfterFailedRb, File(mainDir, AndroidUserKeyVault.VAULT_FILE_NAME).readBytes())
            assertArrayEquals(saveDiskAfterFailedRb, File(saveDir, AndroidSaveProfileVault.VAULT_FILE_NAME).readBytes())
        }
    }

    @Test
    fun startupRecoveryWithMissingOrCorruptedBackupPreservesArtifactsPropagatesErrorAndBlocksMutations() {
        for (mode in listOf("missing_backup", "corrupted_backup")) {
            val dir = tmp.newFolder("startup_recovery_$mode")
            val mainCipher = LocalUserKeyTestCipher()
            val saveCipher = LocalAesGcmTestCipher()
            val initialMain = AndroidUserKeyVault(null, { dir }, mainCipher)
            val initialSave = AndroidSaveProfileVault({ dir }, saveCipher)

            initialMain.saveRawPayload(kv("idps", synthHex(21, 16)), null)
            initialSave.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(22, 16))

            try {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                    throw CrossVaultCoordinator.SimulatedCrashError("Queda abrupta antes da promoção do 2º cofre ($mode)")
                }
                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(81, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(82, 16)).toByteArray(StandardCharsets.UTF_8)),
                ).use { crashBundle ->
                    try {
                        importUnifiedKeyBundleAtomically(crashBundle, initialMain, initialSave, VaultPersistenceOrder.MAIN_FIRST)
                        fail("Esperava SimulatedCrashError ($mode)")
                    } catch (_: CrossVaultCoordinator.SimulatedCrashError) {
                        // esperado
                    }
                }
            } finally {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = null
            }

            // Remove o .staged do 2º cofre para impedir replay e exigir restauração via backup (.bak)
            assertTrue(File(dir, CrossVaultCoordinator.SAVE_STAGED_FILE_NAME).delete())
            val journalFile = File(dir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
            val mainBak = File(dir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
            val saveBak = File(dir, CrossVaultCoordinator.SAVE_BACKUP_FILE_NAME)
            assertTrue(journalFile.isFile)
            assertTrue(mainBak.isFile)
            assertTrue(saveBak.isFile)

            if (mode == "missing_backup") {
                assertTrue(mainBak.delete())
            } else {
                val tampered = mainBak.readBytes().also { bytes ->
                    bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
                }
                mainBak.writeBytes(tampered)
            }
            val saveBakBytesBefore = saveBak.readBytes()
            val corruptedMainBakBytes = if (mainBak.isFile) mainBak.readBytes() else null

            // Recuperação de inicialização deve propagar VaultRecoveryPendingException(BACKUP_MISSING_OR_CORRUPTED)
            try {
                CrossVaultCoordinator.recoverPendingJournalIfNeeded(dir)
                fail("Esperava VaultRecoveryPendingException na recuperação com $mode")
            } catch (err: VaultRecoveryPendingException) {
                assertEquals(VaultRecoveryErrorReason.BACKUP_MISSING_OR_CORRUPTED, err.reason)
            }

            // Diário e artefatos remanescentes DEVEM permanecer preservados em disco
            assertTrue("vault_tx.journal deve ser preservado ($mode)", journalFile.isFile)
            assertTrue("Backup secundário remanescente deve ser preservado ($mode)", saveBak.isFile)
            assertArrayEquals(saveBakBytesBefore, saveBak.readBytes())
            if (corruptedMainBakBytes != null) {
                assertTrue("Backup principal corrompido não deve ser apagado ($mode)", mainBak.isFile)
                assertArrayEquals(corruptedMainBakBytes, mainBak.readBytes())
            }

            // Novas instâncias após reinicialização continuam bloqueando mutações em AMBOS os cofres
            val restartedMain = AndroidUserKeyVault(null, { dir }, mainCipher)
            val restartedSave = AndroidSaveProfileVault({ dir }, saveCipher)
            assertTrue(restartedMain.status().corrupted)
            assertTrue(restartedSave.status().corrupted)
            assertNull(restartedMain.load())
            assertNull(restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))

            assertRecoveryPending { CrossVaultCoordinator.recoverPendingJournalIfNeeded(dir) }
            assertRecoveryPending { restartedMain.saveRawPayload(kv("idps", synthHex(70, 16)), null) }
            assertRecoveryPending { restartedMain.saveKeySet(ScetoolKeyParser.parse(kv("idps", synthHex(71, 16)))) }
            assertRecoveryPending { restartedMain.clear() }
            assertRecoveryPending { restartedSave.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(72, 16)) }
            assertRecoveryPending {
                restartedSave.upsertProfile(SavedConsoleProfile(id = "p2", label = "Bloqueado", userId8 = "00000003"))
            }
            assertRecoveryPending { restartedSave.clear() }
            UnifiedKeyBundle(
                mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(73, 16))),
                saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(74, 16)).toByteArray(StandardCharsets.UTF_8)),
            ).use { blockedBundle ->
                assertRecoveryPending {
                    importUnifiedKeyBundleAtomically(blockedBundle, restartedMain, restartedSave)
                }
            }

            assertTrue("vault_tx.journal deve continuar preservado após bloqueios ($mode)", journalFile.isFile)
            assertTrue("Backup secundário deve continuar preservado após bloqueios ($mode)", saveBak.isFile)
        }
    }

    @Test
    fun a402AbortingPersistFailureNeverRollsForwardAndBlocksBothVaults() {
        // 1. Falha na promoção do 2º cofre + falha ao gravar STATE_ABORTING (com backup íntegro e com backup ausente)
        for (order in listOf(VaultPersistenceOrder.MAIN_FIRST, VaultPersistenceOrder.SAVE_FIRST)) {
            for (restartMode in listOf("rollback_with_backups", "rollback_without_sentinel", "locked_when_backup_missing")) {
                val mainDir = tmp.newFolder("a402_main_${order.name}_$restartMode")
                val saveDir = tmp.newFolder("a402_save_${order.name}_$restartMode")
                val mainCipher = LocalUserKeyTestCipher()
                val saveCipher = LocalAesGcmTestCipher()
                val mainVault = AndroidUserKeyVault(null, { mainDir }, mainCipher)
                val saveVault = AndroidSaveProfileVault({ saveDir }, saveCipher)

                mainVault.saveRawPayload(kv("idps", synthHex(18, 16)), null)
                saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(19, 16))
                saveVault.upsertProfile(
                    SavedConsoleProfile(
                        id = "prof-a402",
                        label = "Perfil A402",
                        userId8 = "00000001",
                        idpsHex32 = synthHex(20, 16),
                    ),
                    makeActive = true,
                )

                val initialMainDisk = File(mainDir, AndroidUserKeyVault.VAULT_FILE_NAME).readBytes()
                val initialSaveDisk = File(saveDir, AndroidSaveProfileVault.VAULT_FILE_NAME).readBytes()

                try {
                    CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                        throw IllegalStateException("Falha simulada na promoção do 2º cofre (${order.name})")
                    }
                    CrossVaultCoordinator.onBeforeWriteJournalStateForTest = { nextState ->
                        if (nextState == CrossVaultCoordinator.STATE_ABORTING) {
                            throw IOException("Falha simulada de E/S ao persistir STATE_ABORTING (${order.name})")
                        }
                    }

                    UnifiedKeyBundle(
                        mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(91, 16))),
                        saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(92, 16)).toByteArray(StandardCharsets.UTF_8)),
                        saveActDatBytes = synthBytes(93, 256),
                    ).use { abortedBundle ->
                        try {
                            importUnifiedKeyBundleAtomically(abortedBundle, mainVault, saveVault, persistenceOrder = order)
                            fail("Esperava falha de promoção + falha de STATE_ABORTING (${order.name})")
                        } catch (primary: IllegalStateException) {
                            val suppressedPending = primary.suppressed.filterIsInstance<VaultRecoveryPendingException>().singleOrNull()
                            assertNotNull(
                                "Falha ao persistir STATE_ABORTING jamais pode ser engolida; deve propagar VaultRecoveryPendingException suprimida",
                                suppressedPending,
                            )
                            assertEquals(VaultRecoveryErrorReason.ROLLBACK_FAILED, suppressedPending!!.reason)
                        }
                    }
                } finally {
                    CrossVaultCoordinator.onAfterFirstVaultMoveForTest = null
                    CrossVaultCoordinator.onBeforeWriteJournalStateForTest = null
                }

                val journalFile = File(mainDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
                val ptrFile = File(saveDir, CrossVaultCoordinator.JOURNAL_PTR_FILE_NAME)
                val mainAbort = File(mainDir, CrossVaultCoordinator.ABORT_SENTINEL_FILE_NAME)
                val saveAbort = File(saveDir, CrossVaultCoordinator.ABORT_SENTINEL_FILE_NAME)
                val mainBak = File(mainDir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
                val saveBak = File(saveDir, CrossVaultCoordinator.SAVE_BACKUP_FILE_NAME)
                val remainingStaged = if (order == VaultPersistenceOrder.MAIN_FIRST) {
                    File(saveDir, CrossVaultCoordinator.SAVE_STAGED_FILE_NAME)
                } else {
                    File(mainDir, CrossVaultCoordinator.MAIN_STAGED_FILE_NAME)
                }

                // Diário permanece não confirmado (STATE_PROMOTING), sentinela vault_tx.abort e todos os artefatos preservados!
                assertTrue("vault_tx.journal deve ser preservado", journalFile.isFile)
                assertEquals(CrossVaultCoordinator.STATE_PROMOTING, CrossVaultCoordinator.readJournalStateForTest(journalFile))
                assertTrue("vault_tx.ptr deve ser preservado", ptrFile.isFile)
                assertTrue("Sentinela vault_tx.abort deve ser gravada em mainDir", mainAbort.isFile)
                assertTrue("Sentinela vault_tx.abort deve ser gravada em saveDir", saveAbort.isFile)
                assertTrue("Backup principal deve ser preservado", mainBak.isFile)
                assertTrue("Backup de saves deve ser preservado", saveBak.isFile)
                assertTrue("Arquivo .staged não promovido deve ser preservado", remainingStaged.isFile)
                assertArrayEquals(initialMainDisk, mainBak.readBytes())
                assertArrayEquals(initialSaveDisk, saveBak.readBytes())

                // Barreira em memória bloqueia AMBOS os cofres imediatamente no processo atual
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
                ).use { nextBundle ->
                    assertRecoveryPending {
                        importUnifiedKeyBundleAtomically(nextBundle, mainVault, saveVault, persistenceOrder = order)
                    }
                }

                // Prepara condição de reinicialização conforme subcaso
                when (restartMode) {
                    "rollback_without_sentinel" -> {
                        // Mesmo se vault_tx.abort também não estivesse presente (apenas STATE_PROMOTING + .staged íntegro),
                        // a inicialização JAMAIS pode avançar a transação abortada!
                        assertTrue(mainAbort.delete())
                        assertTrue(saveAbort.delete())
                    }
                    "locked_when_backup_missing" -> {
                        val promotedVaultBak = if (order == VaultPersistenceOrder.MAIN_FIRST) mainBak else saveBak
                        assertTrue(promotedVaultBak.delete())
                    }
                }

                // Simula reinício frio do processo Android (limpando apenas travas voláteis em RAM)
                CrossVaultCoordinator.clearInMemoryLatchesForSimulatedProcessRestartForTest()

                if (restartMode != "locked_when_backup_missing") {
                    val restartedMain = AndroidUserKeyVault(null, { mainDir }, mainCipher)
                    val restartedSave = AndroidSaveProfileVault({ saveDir }, saveCipher)

                    assertFalse("Cofre principal deve recuperar sem corrupção ($restartMode)", restartedMain.status().corrupted)
                    assertFalse("Cofre de saves deve recuperar sem corrupção ($restartMode)", restartedSave.status().corrupted)
                    assertFalse("Todos os artefatos em mainDir devem ser limpos após rollback", CrossVaultCoordinator.hasPendingRecoveryArtifacts(mainDir))
                    assertFalse("Todos os artefatos em saveDir devem ser limpos após rollback", CrossVaultCoordinator.hasPendingRecoveryArtifacts(saveDir))
                    restartedMain.load()!!.useClear { loaded ->
                        assertArrayEquals("Importação abortada jamais pode ser aplicada ao cofre principal", synthBytes(18, 16), loaded.idps)
                    }
                    assertArrayEquals("Importação abortada jamais pode ser aplicada ao cofre de saves", synthBytes(19, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
                    assertNull("act.dat da importação abortada jamais pode ser aplicado", restartedSave.loadActDat())
                    assertEquals("prof-a402", restartedSave.getActiveProfile()?.id)
                } else {
                    try {
                        CrossVaultCoordinator.recoverPendingJournalIfNeeded(mainDir)
                        fail("Esperava VaultRecoveryPendingException(BACKUP_MISSING_OR_CORRUPTED) quando backup do cofre promovido falta")
                    } catch (err: VaultRecoveryPendingException) {
                        assertEquals(VaultRecoveryErrorReason.BACKUP_MISSING_OR_CORRUPTED, err.reason)
                    }

                    // Artefatos restantes permanecem preservados e AMBOS os cofres seguem bloqueados sem aplicar o pacote abortado
                    assertTrue(journalFile.isFile)
                    assertTrue(ptrFile.isFile)
                    assertTrue(mainAbort.isFile)
                    assertTrue(saveAbort.isFile)
                    assertTrue(remainingStaged.isFile)

                    val restartedMain = AndroidUserKeyVault(null, { mainDir }, mainCipher)
                    val restartedSave = AndroidSaveProfileVault({ saveDir }, saveCipher)
                    assertTrue(restartedMain.status().corrupted)
                    assertTrue(restartedSave.status().corrupted)
                    assertNull(restartedMain.load())
                    assertNull(restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
                    assertNull(restartedSave.loadActDat())
                    assertRecoveryPending { restartedMain.saveRawPayload(kv("idps", synthHex(60, 16)), null) }
                    assertRecoveryPending { restartedSave.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(61, 16)) }
                }
            }
        }
    }

    @Test
    fun a403DurableRolledBackTerminalStateAllowsIdempotentRestartableCleanup() {
        // 1. Queda simulada APÓS STATE_ROLLED_BACK persistido e 1º .bak apagado (e separadamente com AMBOS os .baks apagados)
        for (cleanupCrashPoint in listOf("after_first_bak_deleted", "after_both_baks_deleted")) {
            val mainDir = tmp.newFolder("a403_rb_main_$cleanupCrashPoint")
            val saveDir = tmp.newFolder("a403_rb_save_$cleanupCrashPoint")
            val mainCipher = LocalUserKeyTestCipher()
            val saveCipher = LocalAesGcmTestCipher()
            val mainVault = AndroidUserKeyVault(null, { mainDir }, mainCipher)
            val saveVault = AndroidSaveProfileVault({ saveDir }, saveCipher)

            mainVault.saveRawPayload(kv("idps", synthHex(31, 16)), null)
            saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(32, 16))
            saveVault.saveActDat(synthBytes(33, 512))

            try {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                    throw IllegalStateException("Falha simulada na promoção do 2º cofre ($cleanupCrashPoint)")
                }
                if (cleanupCrashPoint == "after_first_bak_deleted") {
                    CrossVaultCoordinator.onAfterFirstBackupDeletedForTest = {
                        throw CrossVaultCoordinator.SimulatedCrashError("Queda após STATE_ROLLED_BACK e remoção do 1º .bak")
                    }
                } else {
                    CrossVaultCoordinator.onAfterBothBackupsDeletedForTest = {
                        throw CrossVaultCoordinator.SimulatedCrashError("Queda após STATE_ROLLED_BACK e remoção de ambos os .baks")
                    }
                }

                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(94, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(95, 16)).toByteArray(StandardCharsets.UTF_8)),
                    saveActDatBytes = synthBytes(96, 256),
                ).use { bundle ->
                    try {
                        importUnifiedKeyBundleAtomically(
                            bundle = bundle,
                            userKeyVault = mainVault,
                            saveVault = saveVault,
                            persistenceOrder = VaultPersistenceOrder.MAIN_FIRST,
                        )
                        fail("Esperava SimulatedCrashError durante limpeza pós-STATE_ROLLED_BACK ($cleanupCrashPoint)")
                    } catch (_: CrossVaultCoordinator.SimulatedCrashError) {
                        // esperado: queda no meio da limpeza após gravação durável de STATE_ROLLED_BACK
                    }
                }
            } finally {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = null
                CrossVaultCoordinator.onAfterFirstBackupDeletedForTest = null
                CrossVaultCoordinator.onAfterBothBackupsDeletedForTest = null
            }

            val journalFile = File(mainDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
            val ptrFile = File(saveDir, CrossVaultCoordinator.JOURNAL_PTR_FILE_NAME)
            val mainBak = File(mainDir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
            val saveBak = File(saveDir, CrossVaultCoordinator.SAVE_BACKUP_FILE_NAME)
            val saveStaged = File(saveDir, CrossVaultCoordinator.SAVE_STAGED_FILE_NAME)

            assertTrue("vault_tx.journal deve ainda estar presente antes da retomada ($cleanupCrashPoint)", journalFile.isFile)
            assertEquals(
                "Estado terminal STATE_ROLLED_BACK deve ter sido persistido ANTES de apagar qualquer .bak",
                CrossVaultCoordinator.STATE_ROLLED_BACK,
                CrossVaultCoordinator.readJournalStateForTest(journalFile),
            )
            assertTrue("vault_tx.ptr ainda deve existir antes do término da limpeza", ptrFile.isFile)
            assertTrue("Arquivo .staged remanescente ainda deve existir antes do término da limpeza", saveStaged.isFile)
            assertFalse("1º .bak já deve ter sido apagado antes da queda ($cleanupCrashPoint)", mainBak.exists())
            if (cleanupCrashPoint == "after_first_bak_deleted") {
                assertTrue("2º .bak ainda deve existir quando a queda ocorre após o 1º .bak", saveBak.isFile)
            } else {
                assertFalse("2º .bak já deve ter sido apagado quando a queda ocorre após ambos os .baks", saveBak.exists())
            }

            // Simula reinicialização do processo: limpeza idempotente conclui sem exigir .bak já removido!
            CrossVaultCoordinator.clearInMemoryLatchesForSimulatedProcessRestartForTest()
            val restartedMain = AndroidUserKeyVault(null, { mainDir }, mainCipher)
            val restartedSave = AndroidSaveProfileVault({ saveDir }, saveCipher)

            assertFalse("Cofre principal deve estar íntegro e desbloqueado ($cleanupCrashPoint)", restartedMain.status().corrupted)
            assertFalse("Cofre de saves deve estar íntegro e desbloqueado ($cleanupCrashPoint)", restartedSave.status().corrupted)
            assertFalse(journalFile.exists())
            assertFalse(ptrFile.exists())
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(mainDir))
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(saveDir))

            restartedMain.load()!!.useClear { loaded ->
                assertArrayEquals(synthBytes(31, 16), loaded.idps)
            }
            assertArrayEquals(synthBytes(32, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
            assertArrayEquals(synthBytes(33, 512), restartedSave.loadActDat())

            // Confirma que ambos os cofres aceitam novas mutações normalmente após desbloqueio
            restartedMain.saveRawPayload(kv("np_klic_key", synthHex(34, 16)), null)
            restartedSave.putFormatKey(SaveKeySlot.PSV_KEY_16, synthBytes(35, 16))
            assertArrayEquals(synthBytes(35, 16), restartedSave.getFormatKey(SaveKeySlot.PSV_KEY_16))
        }

        // 2. STATE_ABORTING quando o destino JÁ corresponde ao hash/tamanho pré-transação e seu .bak foi removido
        for (abortingSubcase in listOf("unpromoted_second_vault_bak_removed", "both_already_pre_state_both_baks_removed")) {
            val mainDir = tmp.newFolder("a403_aborting_main_$abortingSubcase")
            val saveDir = tmp.newFolder("a403_aborting_save_$abortingSubcase")
            val mainCipher = LocalUserKeyTestCipher()
            val saveCipher = LocalAesGcmTestCipher()
            val mainVault = AndroidUserKeyVault(null, { mainDir }, mainCipher)
            val saveVault = AndroidSaveProfileVault({ saveDir }, saveCipher)

            mainVault.saveRawPayload(kv("idps", synthHex(41, 16)), null)
            saveVault.putFormatKey(SaveKeySlot.VME_KEY_16, synthBytes(42, 16))
            val preMainBytes = File(mainDir, AndroidUserKeyVault.VAULT_FILE_NAME).readBytes()

            try {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = {
                    throw IllegalStateException("Falha na promoção do 2º cofre ($abortingSubcase)")
                }
                CrossVaultCoordinator.onBeforeRollbackRestoreForTest = {
                    throw CrossVaultCoordinator.SimulatedCrashError("Queda logo após persistir STATE_ABORTING ($abortingSubcase)")
                }
                UnifiedKeyBundle(
                    mainKeys = ScetoolKeyParser.parse(kv("idps", synthHex(84, 16))),
                    saveGlobalConfPayloads = listOf(kv("vme_key", synthHex(85, 16)).toByteArray(StandardCharsets.UTF_8)),
                ).use { bundle ->
                    try {
                        importUnifiedKeyBundleAtomically(
                            bundle = bundle,
                            userKeyVault = mainVault,
                            saveVault = saveVault,
                            persistenceOrder = VaultPersistenceOrder.MAIN_FIRST,
                        )
                        fail("Esperava SimulatedCrashError em STATE_ABORTING ($abortingSubcase)")
                    } catch (_: CrossVaultCoordinator.SimulatedCrashError) {
                        // esperado
                    }
                }
            } finally {
                CrossVaultCoordinator.onAfterFirstVaultMoveForTest = null
                CrossVaultCoordinator.onBeforeRollbackRestoreForTest = null
            }

            val journalFile = File(mainDir, CrossVaultCoordinator.JOURNAL_FILE_NAME)
            val mainBak = File(mainDir, CrossVaultCoordinator.MAIN_BACKUP_FILE_NAME)
            val saveBak = File(saveDir, CrossVaultCoordinator.SAVE_BACKUP_FILE_NAME)
            assertEquals(CrossVaultCoordinator.STATE_ABORTING, CrossVaultCoordinator.readJournalStateForTest(journalFile))

            if (abortingSubcase == "unpromoted_second_vault_bak_removed") {
                // saveVault nunca foi sobrescrito (já bate com tamanho + SHA-256 pré-transação); apaga apenas saveBak
                assertTrue(saveBak.delete())
                assertTrue(mainBak.isFile)
            } else {
                // Simula queda após mainVault já ter sido restaurado para o pré-estado e ambos os .baks terem sido removidos
                File(mainDir, AndroidUserKeyVault.VAULT_FILE_NAME).writeBytes(preMainBytes)
                assertTrue(mainBak.delete())
                assertTrue(saveBak.delete())
            }

            CrossVaultCoordinator.clearInMemoryLatchesForSimulatedProcessRestartForTest()
            CrossVaultCoordinator.recoverPendingJournalIfNeeded(mainDir)

            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(mainDir))
            assertFalse(CrossVaultCoordinator.hasPendingRecoveryArtifacts(saveDir))

            val restartedMain = AndroidUserKeyVault(null, { mainDir }, mainCipher)
            val restartedSave = AndroidSaveProfileVault({ saveDir }, saveCipher)
            assertFalse(restartedMain.status().corrupted)
            assertFalse(restartedSave.status().corrupted)
            restartedMain.load()!!.useClear { loaded ->
                assertArrayEquals(synthBytes(41, 16), loaded.idps)
            }
            assertArrayEquals(synthBytes(42, 16), restartedSave.getFormatKey(SaveKeySlot.VME_KEY_16))
        }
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

    private class LocalAesGcmTestCipher : SaveVaultBlobCipher {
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
