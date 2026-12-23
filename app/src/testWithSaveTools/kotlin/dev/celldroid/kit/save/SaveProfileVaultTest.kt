package dev.celldroid.kit.save

import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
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

class SaveProfileVaultTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun maskingAndToStringNeverExposeRawProfileOrKeySecrets() {
        val rawAccount = "0011223344557a3f"
        val rawPsid = "11223344556677889900aabbccdd9e1b"
        val rawIdps = "fedcba98765432100123456789abc4d2"
        val rawFuse = "aa55aa55bb66cc88"

        assertEquals("•••• 7A3F", SaveSecretMasker.maskHex(rawAccount))
        assertEquals("•••• 9E1B", SaveSecretMasker.maskHex(rawPsid))
        assertEquals("", SaveSecretMasker.maskHex(null))
        assertEquals("••••", SaveSecretMasker.maskHex("ab"))

        val profile = SavedConsoleProfile(
            id = "p-main",
            label = "Sala",
            userId8 = "1",
            accountIdHex16 = rawAccount,
            psidHex32 = rawPsid,
            idpsHex32 = rawIdps,
            fuseIdHex = rawFuse,
            sourceLabel = "xRegistry.sys",
            createdAtEpochSec = 1_700_000_000L,
        ).sanitized()

        assertEquals("00000001", profile.userId8)
        assertEquals("•••• 7A3F", profile.maskedAccountId)
        assertEquals("•••• 9E1B", profile.maskedPsid)
        assertEquals("•••• C4D2", profile.maskedIdps)
        assertEquals("•••• CC88", profile.maskedFuseId)

        val profileStr = profile.toString()
        assertFalse(profileStr.contains("p-main"))
        assertFalse(profileStr.contains("Sala"))
        assertFalse(profileStr.contains("00000001"))
        assertFalse(profileStr.contains("xRegistry.sys"))
        assertFalse(profileStr.contains("001122334455", ignoreCase = true))
        assertFalse(profileStr.contains("112233445566", ignoreCase = true))
        assertFalse(profileStr.contains("FEDCBA987654", ignoreCase = true))
        assertFalse(profileStr.contains("AA55AA55BB66", ignoreCase = true))
        assertTrue(profileStr.contains("•••• 7A3F"))

        val vault = InMemorySaveProfileVault()
        vault.upsertProfile(profile, makeActive = true)
        vault.putFormatKey(SaveKeySlot.VME_KEY_16, ByteArray(16) { (0x30 + it).toByte() })
        vault.putSecureFileId("BLES00123", ByteArray(16) { (0x50 + it).toByte() })

        val snapshot = vault.loadSnapshot()!!
        try {
            val snapText = snapshot.toString()
            val vaultText = vault.toString()
            for (rendered in listOf(snapText, vaultText)) {
                assertFalse(rendered.contains("001122334455", ignoreCase = true))
                assertFalse(rendered.contains("112233445566", ignoreCase = true))
                assertFalse(rendered.contains("30313233", ignoreCase = true))
                assertFalse(rendered.contains("50515253", ignoreCase = true))
            }
        } finally {
            snapshot.clear()
        }
    }

    @Test
    fun profileCrudFormatKeySlotsAndStatusFlowTrackCapabilities() {
        val vault = InMemorySaveProfileVault()
        assertTrue(vault.statusFlow.value.isEmpty)

        val p1 = SavedConsoleProfile(
            id = "u1",
            label = "Jogador 1",
            userId8 = "1",
            accountIdHex16 = "0102030405060708",
        )
        val p2 = SavedConsoleProfile(
            id = "u2",
            label = "Jogador 2",
            userId8 = "00000002",
            psidHex32 = "AA".repeat(16),
            idpsHex32 = "BB".repeat(16),
        )

        vault.upsertProfile(p1)
        assertEquals("u1", vault.statusFlow.value.activeProfileId)
        assertEquals("00000001", vault.getActiveProfile()?.userId8)

        vault.upsertProfile(p2, makeActive = true)
        assertEquals("u2", vault.statusFlow.value.activeProfileId)
        assertEquals(2, vault.statusFlow.value.profiles.size)

        vault.setActiveProfile("u1")
        assertEquals("u1", vault.getActiveProfile()?.id)

        vault.removeProfile("u1")
        assertEquals("u2", vault.getActiveProfile()?.id)
        assertEquals(1, vault.statusFlow.value.profiles.size)

        // Preenche todos os 15 slots de chaves de formato e valida tamanhos estritos.
        assertEquals(15, SaveKeySlot.entries.size)
        for (slot in SaveKeySlot.entries) {
            val len = slot.expectedBytes ?: 96
            val fakeKey = ByteArray(len) { idx -> ((slot.ordinal * 17 + idx) and 0xFF).toByte() }
            vault.putFormatKey(slot, fakeKey)
            assertArrayEquals(fakeKey, vault.getFormatKey(slot))
        }

        val fullStatus = vault.statusFlow.value
        assertTrue(fullStatus.hasCorePfdKeys)
        assertTrue(fullStatus.hasFullPfdKeys)
        assertTrue(fullStatus.hasVmpKeys)
        assertTrue(fullStatus.hasPsvKeys)
        assertTrue(fullStatus.hasPs2PsvKeys)
        assertTrue(fullStatus.hasVmeKey)
        assertTrue(fullStatus.hasPortableKirkKeys)
        for (family in SavePlatformFamily.entries) {
            assertTrue(fullStatus.isPlatformSigningReady(family))
        }

        // Aceita disc_hash_key tanto de 16 B quanto de 20 B, rejeitando tamanhos inválidos.
        val dhk16 = ByteArray(16) { (0x51 + it).toByte() }
        vault.putFormatKey(SaveKeySlot.PFD_DISC_HASH_20, dhk16)
        assertArrayEquals(dhk16, vault.getFormatKey(SaveKeySlot.PFD_DISC_HASH_20))
        val dhk20 = ByteArray(20) { (0x61 + it).toByte() }
        vault.putFormatKey(SaveKeySlot.PFD_DISC_HASH_20, dhk20)
        assertArrayEquals(dhk20, vault.getFormatKey(SaveKeySlot.PFD_DISC_HASH_20))
        for (invalidLen in listOf(15, 24)) {
            try {
                vault.putFormatKey(SaveKeySlot.PFD_DISC_HASH_20, ByteArray(invalidLen))
                fail("Esperava SaveVaultException(INVALID_KEY_LENGTH) para tamanho $invalidLen")
            } catch (e: SaveVaultException) {
                assertEquals(SaveVaultErrorKind.INVALID_KEY_LENGTH, e.kind)
            }
        }

        // Rejeita tamanho incorreto para slot fixo.
        try {
            vault.putFormatKey(SaveKeySlot.PFD_ENTRY_PAD_4, ByteArray(8))
            fail("Esperava SaveVaultException(INVALID_KEY_LENGTH)")
        } catch (e: SaveVaultException) {
            assertEquals(SaveVaultErrorKind.INVALID_KEY_LENGTH, e.kind)
        }

        vault.removeFormatKey(SaveKeySlot.PORTABLE_KIRK_BUNDLE)
        assertFalse(vault.statusFlow.value.hasPortableKirkKeys)
        assertNull(vault.getFormatKey(SaveKeySlot.PORTABLE_KIRK_BUNDLE))

        // Valida prontidão VMP e PSV Classic 1/Classic 2 sem exigir salt20 e com chave separada PSV_PS2_KEY_16.
        val classicVault = InMemorySaveProfileVault()
        classicVault.putFormatKey(SaveKeySlot.VMP_KEY_16, ByteArray(16) { (0x11 + it).toByte() })
        assertFalse(classicVault.statusFlow.value.hasVmpKeys)
        classicVault.putFormatKey(SaveKeySlot.VMP_IV_16, ByteArray(16) { (0x22 + it).toByte() })
        assertTrue(classicVault.statusFlow.value.hasVmpKeys)
        assertTrue(classicVault.statusFlow.value.isPlatformSigningReady(SavePlatformFamily.CLASSIC_1))
        assertFalse(classicVault.statusFlow.value.isPlatformSigningReady(SavePlatformFamily.CLASSIC_2))

        classicVault.clear()
        classicVault.putFormatKey(SaveKeySlot.PSV_KEY_16, ByteArray(16) { (0x33 + it).toByte() })
        classicVault.putFormatKey(SaveKeySlot.PSV_IV_16, ByteArray(16) { (0x44 + it).toByte() })
        assertTrue(classicVault.statusFlow.value.hasPsvKeys)
        assertFalse(classicVault.statusFlow.value.hasPs2PsvKeys)
        assertTrue(classicVault.statusFlow.value.isPlatformSigningReady(SavePlatformFamily.CLASSIC_1))
        assertFalse(classicVault.statusFlow.value.isPlatformSigningReady(SavePlatformFamily.CLASSIC_2))

        classicVault.putFormatKey(SaveKeySlot.PSV_PS2_KEY_16, ByteArray(16) { (0x55 + it).toByte() })
        assertTrue(classicVault.statusFlow.value.hasPs2PsvKeys)
        assertTrue(classicVault.statusFlow.value.isPlatformSigningReady(SavePlatformFamily.CLASSIC_2))
    }

    @Test
    fun importsAndIndividuallyRemovesGamesConfAndGameKeysTxtWithinTwoMibLimit() {
        val vault = InMemorySaveProfileVault()
        val keyA = ByteArray(16) { (0x10 + it).toByte() }
        val keyB = ByteArray(16) { (0x40 + it).toByte() }
        val keyP1 = ByteArray(16) { (0x70 + it).toByte() }
        val keyP2 = ByteArray(16) { (0x90 + it).toByte() }

        fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

        val gamesConfText = buildString {
            appendLine("; Lista local de chaves por jogo")
            appendLine("[BLES00111/BLUS30111]")
            append("secure_file_id").append(":* = ").appendLine(toHex(keyA))
            appendLine()
            appendLine("[NPUB30999]")
            append("secure_file_id").append(" = ").appendLine(toHex(keyB))
        }

        val statusAfterConf = vault.importGamesConf(gamesConfText)
        assertEquals(3, statusAfterConf.secureFileIdCount)
        assertEquals(setOf("BLES00111", "BLUS30111", "NPUB30999"), statusAfterConf.secureFileIdPrefixes)

        // Resolve tanto pelo prefixo exato quanto pelo nome completo da pasta do save.
        assertArrayEquals(keyA, vault.resolveSecureFileId("BLES00111"))
        assertArrayEquals(keyA, vault.resolveSecureFileId("bles00111-save01"))
        assertArrayEquals(keyB, vault.resolveSecureFileId("NPUB30999AUTO"))

        // Exclusão individual sem afetar os demais títulos.
        val afterRemoveOne = vault.removeSecureFileId("BLUS30111")
        assertEquals(2, afterRemoveOne.secureFileIdCount)
        assertNull(vault.resolveSecureFileId("BLUS30111"))
        assertArrayEquals(keyA, vault.resolveSecureFileId("BLES00111"))

        // D8: paridade com SavePfdEngine.parseGamesConf (1º wildcard preservado, :ARQUIVO e prefixo longo sem separador)
        val k1 = ByteArray(16) { (0x11 + it).toByte() }
        val k2 = ByteArray(16) { (0x21 + it).toByte() }
        val k3 = ByteArray(16) { (0x31 + it).toByte() }
        val k4 = ByteArray(16) { (0x41 + it).toByte() }
        val k5 = ByteArray(16) { (0x51 + it).toByte() }
        val k6 = ByteArray(16) { (0x61 + it).toByte() }
        val d8Conf = buildString {
            appendLine("[BLUS31564]")
            append("secure_file_id").append(":* = ").appendLine(toHex(k1))
            append("secure_file_id").append(":* = ").appendLine(toHex(k2))
            append("secure_file_id").append(":SPECIAL.BIN = ").appendLine(toHex(k3))
            append("secure_file_id").append(":SAVE DATA.BIN = ").appendLine(toHex(k5))
            append("secure_file_id").append(":../EVIL.BIN = ").appendLine(toHex(k6))
            appendLine("[BLUS31564REPLAY]")
            append("secure_file_id").append(":* = ").appendLine(toHex(k4))
        }
        val d8Vault = InMemorySaveProfileVault()
        d8Vault.importGamesConf(d8Conf, replaceExisting = true)
        val d8Snap = d8Vault.loadSnapshot()!!
        val engineMap = dev.celldroid.save.SavePfdEngine.parseGamesConf(d8Conf)
        try {
            assertArrayEquals(k1, d8Snap.secureFileId("BLUS31564ML00000000", "DATA"))
            assertArrayEquals(k3, d8Snap.secureFileId("BLUS31564ML00000000", "SPECIAL.BIN"))
            assertArrayEquals(k5, d8Snap.secureFileId("BLUS31564ML00000000", "SAVE DATA.BIN"))
            assertArrayEquals(k4, d8Snap.secureFileId("BLUS31564REPLAY00000000", "DATA"))
            assertFalse("BLUS31564:../EVIL.BIN" in d8Snap.secureFileIdsByPrefix)
            assertFalse("BLUS31564:../EVIL.BIN" in engineMap)
            assertEquals(engineMap.keys, d8Snap.secureFileIdsByPrefix.keys)
            for (k in engineMap.keys) {
                assertArrayEquals(engineMap[k], d8Snap.secureFileIdsByPrefix[k])
            }
        } finally {
            d8Snap.clear()
            engineMap.values.forEach { it.fill(0) }
        }

        val p2Formatted = keyP2.joinToString(", ") { "0x%02x".format(it) }
        val gameKeysText = buildString {
            appendLine("# Chaves portáteis por jogo")
            append("ULUS10041 = ").appendLine(toHex(keyP1))
            append("ULES00555: ").appendLine(p2Formatted)
        }

        val statusAfterPortable = vault.importGameKeysTxt(gameKeysText)
        assertEquals(2, statusAfterPortable.portableGameKeyCount)
        assertArrayEquals(keyP1, vault.resolvePortableGameKey("ULUS10041DATA00"))
        assertArrayEquals(keyP2, vault.resolvePortableGameKey("ULES00555"))

        vault.removePortableGameKey("ULUS10041")
        assertNull(vault.resolvePortableGameKey("ULUS10041"))
        assertArrayEquals(keyP2, vault.resolvePortableGameKey("ULES00555"))

        // Limite estrito de 2 MiB sem vazar conteúdo na mensagem de erro.
        val oversized = "A".repeat(SaveGameConfigParser.MAX_CONFIG_FILE_BYTES + 16)
        try {
            vault.importGamesConf(oversized)
            fail("Esperava SaveVaultException(INPUT_TOO_LARGE)")
        } catch (e: SaveVaultException) {
            assertEquals(SaveVaultErrorKind.INPUT_TOO_LARGE, e.kind)
            assertFalse(e.message.orEmpty().contains("AAAA"))
        }
        try {
            vault.importGameKeysTxtBytes(ByteArray(SaveGameConfigParser.MAX_CONFIG_FILE_BYTES + 1))
            fail("Esperava SaveVaultException(INPUT_TOO_LARGE)")
        } catch (e: SaveVaultException) {
            assertEquals(SaveVaultErrorKind.INPUT_TOO_LARGE, e.kind)
        }
    }

    @Test
    fun defensiveCopiesSnapshotZeroingActDatAndClearWorkCorrectly() {
        val vault = InMemorySaveProfileVault()
        val originalKey = ByteArray(16) { (it + 1).toByte() }
        val actDat = ByteArray(MutableSaveVaultState.STANDARD_ACT_DAT_BYTES) { ((it * 13 + 7) and 0xFF).toByte() }

        vault.putFormatKey(SaveKeySlot.VMP_KEY_16, originalKey)
        vault.saveActDat(actDat)
        assertTrue(vault.statusFlow.value.hasActDat)
        assertEquals(MutableSaveVaultState.STANDARD_ACT_DAT_BYTES, vault.statusFlow.value.actDatSizeBytes)

        // Mutação do array original passado pelo chamador ou do array retornado não afeta o cofre.
        val expectedKey = originalKey.clone()
        originalKey.fill(0)
        val fetched = vault.getFormatKey(SaveKeySlot.VMP_KEY_16)!!
        assertArrayEquals(expectedKey, fetched)
        fetched.fill(0)
        assertArrayEquals(expectedKey, vault.getFormatKey(SaveKeySlot.VMP_KEY_16))

        // Snapshot clear() zera os buffers internos do snapshot sem apagar o cofre.
        val snapshot = vault.loadSnapshot()!!
        val snapshotActRef = snapshot.actDatBytes!!
        assertArrayEquals(actDat, snapshotActRef)
        snapshot.clear()
        assertNull(snapshot.formatKey(SaveKeySlot.VMP_KEY_16))
        assertNull(snapshot.actDatBytes)
        assertArrayEquals(expectedKey, vault.getFormatKey(SaveKeySlot.VMP_KEY_16))

        // clear() do cofre apaga tudo e restaura status vazio.
        vault.clear()
        assertTrue(vault.statusFlow.value.isEmpty)
        assertNull(vault.getFormatKey(SaveKeySlot.VMP_KEY_16))
        assertNull(vault.loadActDat())
    }

    @Test
    fun androidSaveProfileVaultEncryptsWithAesGcmDetectsTamperingAndScrubsOnClear() {
        val dir = tmp.newFolder("nobackup")
        val cipher = JvmAes256GcmTestCipher()

        val writerVault = AndroidSaveProfileVault(
            noBackupDirProvider = { dir },
            blobCipher = cipher,
        )
        val secretMarker = "CAFEBABE12345678"
        writerVault.upsertProfile(
            SavedConsoleProfile(
                id = "console-1",
                label = "Principal",
                userId8 = "00000001",
                accountIdHex16 = secretMarker,
                idpsHex32 = "DEADBEEF".repeat(4),
            ),
            makeActive = true,
        )
        val pfdKey = ByteArray(16) { (0xA0 + it).toByte() }
        writerVault.putFormatKey(SaveKeySlot.PFD_SYSCON_MANAGER_16, pfdKey)
        writerVault.putSecureFileId("BCES00100", ByteArray(16) { (0xB0 + it).toByte() })
        writerVault.saveActDat(ByteArray(128) { 0x5A.toByte() })

        val vaultFile = File(dir, AndroidSaveProfileVault.VAULT_FILE_NAME)
        assertTrue(vaultFile.isFile)
        val encryptedOnDisk = vaultFile.readBytes()
        assertFalse(String(encryptedOnDisk, Charsets.ISO_8859_1).contains(secretMarker))

        // Nova instância lê e decifra perfeitamente o estado salvo.
        val readerVault = AndroidSaveProfileVault(
            noBackupDirProvider = { dir },
            blobCipher = cipher,
        )
        val status = readerVault.status()
        assertFalse(status.corrupted)
        assertEquals("console-1", status.activeProfileId)
        assertEquals("•••• 5678", status.activeProfile?.maskedAccountId)
        assertArrayEquals(pfdKey, readerVault.getFormatKey(SaveKeySlot.PFD_SYSCON_MANAGER_16))
        assertNotNull(readerVault.resolveSecureFileId("BCES00100-SAVE"))
        assertEquals(128, readerVault.loadActDat()?.size)

        // Adulteração de 1 bit no blob GCM invalida a autenticação e marca como corrompido.
        encryptedOnDisk[encryptedOnDisk.lastIndex] = (encryptedOnDisk.last().toInt() xor 0x01).toByte()
        vaultFile.writeBytes(encryptedOnDisk)

        val corruptedStatus = readerVault.status()
        assertTrue(corruptedStatus.corrupted)
        assertNull(readerVault.loadSnapshot())
        try {
            readerVault.putFormatKey(SaveKeySlot.VME_KEY_16, ByteArray(16))
            fail("Esperava SaveVaultException(VAULT_CORRUPTED)")
        } catch (e: SaveVaultException) {
            assertEquals(SaveVaultErrorKind.VAULT_CORRUPTED, e.kind)
        }

        // clear() apaga o arquivo corrompido, invalida a chave mestra e restaura o cofre limpo.
        readerVault.clear()
        assertFalse(vaultFile.exists())
        assertTrue(cipher.deleteCalled)
        assertFalse(readerVault.status().corrupted)
    }

    @Test
    fun enforcesMaxProfiles256AndMaxVaultBytesBeforeEncryptingOrReplacingVaultFile() {
        assertEquals(256, SaveVaultBackend.MAX_PROFILES)
        assertEquals(8 * 1024 * 1024, SaveVaultBackend.MAX_VAULT_BYTES)
        assertEquals(SaveVaultBackend.MAX_PROFILES, AndroidSaveProfileVault.MAX_PROFILES)
        assertEquals(SaveVaultBackend.MAX_VAULT_BYTES, AndroidSaveProfileVault.MAX_VAULT_BYTES)

        // 1. Limite de 256 perfis compartilhado entre escrita e leitura (em memória e persistido).
        val dir = tmp.newFolder("nobackup_limits")
        val cipher = JvmAes256GcmTestCipher()
        val vault = AndroidSaveProfileVault(
            noBackupDirProvider = { dir },
            blobCipher = cipher,
        )

        for (i in 1..SaveVaultBackend.MAX_PROFILES) {
            vault.upsertProfile(
                SavedConsoleProfile(
                    id = "prof-$i",
                    label = "Perfil $i",
                    userId8 = (i % 99_999_999).coerceAtLeast(1).toString(),
                ),
                makeActive = i == 1,
            )
        }
        assertEquals(SaveVaultBackend.MAX_PROFILES, vault.status().profiles.size)

        // Atualizar um perfil já existente no limite 256 continua permitido.
        vault.upsertProfile(
            SavedConsoleProfile(
                id = "prof-256",
                label = "Perfil 256 Atualizado",
                userId8 = "00000256",
            ),
        )
        assertEquals("Perfil 256 Atualizado", vault.getProfile("prof-256")?.label)

        // Inserir um 257º perfil novo deve lançar INPUT_TOO_LARGE sem corromper o arquivo em disco.
        val vaultFile = File(dir, AndroidSaveProfileVault.VAULT_FILE_NAME)
        val diskBytesBeforeOverflow = vaultFile.readBytes()
        try {
            vault.upsertProfile(
                SavedConsoleProfile(
                    id = "prof-257",
                    label = "Excedente",
                    userId8 = "00000257",
                ),
            )
            fail("Esperava SaveVaultException(INPUT_TOO_LARGE) ao ultrapassar 256 perfis")
        } catch (e: SaveVaultException) {
            assertEquals(SaveVaultErrorKind.INPUT_TOO_LARGE, e.kind)
        }
        assertArrayEquals(diskBytesBeforeOverflow, vaultFile.readBytes())

        // Reabertura lê perfeitamente os 256 perfis sem marcar corrompido.
        val reopened = AndroidSaveProfileVault(
            noBackupDirProvider = { dir },
            blobCipher = cipher,
        )
        assertFalse(reopened.status().corrupted)
        assertEquals(SaveVaultBackend.MAX_PROFILES, reopened.status().profiles.size)

        // 2. Valida tamanho serializado <= maxVaultBytes ANTES de cifrar/substituir o arquivo do cofre.
        val boundedDir = tmp.newFolder("nobackup_size_cap")
        val countingCipher = CountingAes256GcmTestCipher()
        val boundedVault = AndroidSaveProfileVault(
            noBackupDirProvider = { boundedDir },
            blobCipher = countingCipher,
            maxVaultBytes = 2_048,
        )
        boundedVault.upsertProfile(
            SavedConsoleProfile(id = "ok-1", label = "Inicial", userId8 = "1"),
            makeActive = true,
        )
        val boundedFile = File(boundedDir, AndroidSaveProfileVault.VAULT_FILE_NAME)
        val validDiskSnapshot = boundedFile.readBytes()
        val encryptCallsBefore = countingCipher.encryptCalls

        try {
            boundedVault.saveActDat(ByteArray(4_096) { 0x3C.toByte() })
            fail("Esperava SaveVaultException(INPUT_TOO_LARGE) ao exceder MAX_VAULT_BYTES")
        } catch (e: SaveVaultException) {
            assertEquals(SaveVaultErrorKind.INPUT_TOO_LARGE, e.kind)
        }
        // Nenhuma cifragem extra foi executada e o arquivo anterior permanece intacto.
        assertEquals(encryptCallsBefore, countingCipher.encryptCalls)
        assertArrayEquals(validDiskSnapshot, boundedFile.readBytes())
        assertFalse(boundedVault.status().corrupted)
        assertEquals("ok-1", boundedVault.getActiveProfile()?.id)
    }

    private class CountingAes256GcmTestCipher : SaveVaultBlobCipher {
        private val delegate = JvmAes256GcmTestCipher()
        var encryptCalls: Int = 0
            private set

        override fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
            encryptCalls++
            return delegate.encrypt(plain)
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray =
            delegate.decrypt(iv, ciphertext)

        override fun deleteKey() = delegate.deleteKey()
    }

    private class JvmAes256GcmTestCipher : SaveVaultBlobCipher {
        private val random = SecureRandom()
        private var secretKey = SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")
        var deleteCalled: Boolean = false
            private set

        override fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
            val iv = ByteArray(AndroidSaveProfileVault.GCM_IV_BYTES).also(random::nextBytes)
            val cipher = Cipher.getInstance(AndroidSaveProfileVault.TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                secretKey,
                GCMParameterSpec(AndroidSaveProfileVault.GCM_TAG_BITS, iv),
            )
            return iv to cipher.doFinal(plain)
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(AndroidSaveProfileVault.TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey,
                GCMParameterSpec(AndroidSaveProfileVault.GCM_TAG_BITS, iv),
            )
            return cipher.doFinal(ciphertext)
        }

        override fun deleteKey() {
            deleteCalled = true
            secretKey = SecretKeySpec(ByteArray(32).also(random::nextBytes), "AES")
        }
    }
}
