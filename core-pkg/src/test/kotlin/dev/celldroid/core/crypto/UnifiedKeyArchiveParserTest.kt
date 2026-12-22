package dev.celldroid.core.crypto

import dev.celldroid.core.license.EdatCryptoEngine
import dev.celldroid.core.license.EdatEncryptOptions
import dev.celldroid.core.self.SelfSignerEngine
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import net.lingala.zip4j.io.outputstream.ZipOutputStream as Zip4jOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.AesVersion
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Testes unitários 100% sintéticos para pacotes unificados `.zip`/`.7z`, desbloqueio automático
 * com senha padrão, limites de segurança e compatibilidade `data/keys` em [ScetoolKeyParser].
 */
class UnifiedKeyArchiveParserTest {
    @get:Rule
    val temp = TemporaryFolder()

    // Curva pública padrão secp160r1 (parâmetros públicos de referência matemática)
    private val secp160r1 = EcCurveParams(
        name = "test-secp160r1",
        p = decodeChunks("ffffffff", "ffffffff", "ffffffff", "ffffffff", "7fffffff"),
        a = decodeChunks("ffffffff", "ffffffff", "ffffffff", "ffffffff", "7ffffffc"),
        b = decodeChunks("1c97befc", "54bd7a8b", "65acf89f", "81d4d4ad", "c565fa45"),
        n = decodeChunks("0100000000000000000001f4c8f927aed3ca752257"),
        gx = decodeChunks("4a96b568", "8ef57328", "46646989", "68c38bb9", "13cbfc82"),
        gy = decodeChunks("23a62855", "3168947d", "59dcc912", "04235137", "7ac5fb32"),
    )

    private fun decodeChunks(vararg parts: String): ByteArray =
        ScetoolKeyParser.decodeHexStrict(parts.joinToString(""))

    private fun synthBytes(seed: Int, length: Int): ByteArray =
        ByteArray(length) { idx -> (((seed * 37) + (idx * 13) + 0x11) and 0xFF).toByte() }

    private fun synthHex(seed: Int, byteLength: Int): String =
        synthBytes(seed, byteLength).joinToString("") { "%02x".format(it) }

    private fun kv(key: String, value: String): String = "$key=$value"

    private fun buildCurvesTableXor(entries: Map<Int, EcCurveParams>): ByteArray {
        val table = ByteArray(BinaryKeyBundleParser.STANDARD_CURVES_TABLE_BYTES) { 0xFF.toByte() }
        for ((idx, curve) in entries) {
            val rec = ByteArray(BinaryKeyBundleParser.CURVE_RECORD_BYTES)
            curve.p.copyInto(rec, 0)
            curve.a.copyInto(rec, 20)
            curve.b.copyInto(rec, 40)
            curve.n.copyInto(rec, 60 + (21 - curve.n.size))
            curve.gx.copyInto(rec, 81)
            curve.gy.copyInto(rec, 101)
            for (i in rec.indices) {
                rec[i] = ((rec[i].toInt() and 0xFF) xor 0xFF).toByte()
            }
            rec.copyInto(table, idx * BinaryKeyBundleParser.CURVE_RECORD_BYTES)
        }
        return table
    }

    private fun buildSyntheticDataKeysText(pubHex: String, privHex: String): String = buildString {
        appendLine("# Synthetic data-keys payload")
        appendLine("[np_klic_key]")
        appendLine("type=NPDRM")
        appendLine(kv("key", synthHex(10, 16)))
        appendLine()
        appendLine("[NP_RIF_KEY]")
        appendLine("type=NPDRM")
        appendLine(kv("erk", synthHex(11, 16)))
        appendLine()
        appendLine("[Np_Klic_Free]")
        appendLine("type=NPDRM")
        appendLine(kv("key", synthHex(12, 16)))
        appendLine()
        appendLine("[appldr]")
        appendLine("type=SELF")
        appendLine("self_type=APP")
        appendLine("revision=0001")
        appendLine("version=0001000000000000")
        appendLine("ctype=0c")
        appendLine(kv("erk", synthHex(21, 32)))
        appendLine(kv("riv", synthHex(22, 16)))
        appendLine(kv("pub", pubHex))
        appendLine(kv("priv", privHex))
        appendLine()
        appendLine("[appldr]")
        appendLine("type=SELF")
        appendLine("self_type=APP")
        appendLine("revision=0004")
        appendLine("version=0002000000000000")
        appendLine("ctype=1a")
        appendLine(kv("erk", synthHex(23, 32)))
        appendLine(kv("riv", synthHex(24, 16)))
        appendLine()
        appendLine("[isoldr]")
        appendLine("type=SELF")
        appendLine("self_type=ISO")
        appendLine("revision=0002")
        appendLine("ctype=0c")
        appendLine(kv("erk", synthHex(25, 32)))
        appendLine(kv("riv", synthHex(26, 16)))
        appendLine()
        appendLine("[" + "lv1ldr]")
        appendLine("type=SELF")
        appendLine("self_type=LV1")
        appendLine("revision=0000")
        appendLine("ctype=20")
        appendLine(kv("erk", synthHex(27, 32)))
        appendLine(kv("riv", synthHex(28, 16)))
        appendLine()
        appendLine("[" + "lv2ldr]")
        appendLine("type=SELF")
        appendLine("self_type=LV2")
        appendLine("revision=0001")
        appendLine("ctype=08")
        appendLine(kv("erk", synthHex(29, 32)))
        appendLine(kv("riv", synthHex(30, 16)))
    }

    private fun buildFullSyntheticArchiveEntries(): LinkedHashMap<String, ByteArray> {
        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val pub = GenericEcdsa160.derivePublicKey(secp160r1, priv)
        val pubHex = pub.joinToString("") { "%02x".format(it) }
        val privHex = priv.joinToString("") { "%02x".format(it) }
        val ctype12Be = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(12).array()

        val globalConf = buildString {
            appendLine("[global]")
            appendLine(kv("user_id", "00000000"))
            appendLine(kv("console_id", "00".repeat(16)))
            appendLine(kv("syscon_manager_key", synthHex(41, 16)))
            appendLine(kv("keygen_key", synthHex(42, 20)))
            appendLine(kv("savegame_param_sfo_key", synthHex(43, 20)))
        }
        val gamesConf = buildString {
            appendLine("[BLES00101]")
            appendLine(kv("secure_file_id:*", synthHex(51, 16)))
        }
        val gameKeysTxt = buildString {
            appendLine(kv("ULUS10101", synthHex(61, 16)))
        }
        val mixedTxt = buildString {
            appendLine(kv("idps", synthHex(71, 16)))
            appendLine(kv("rap:UP0001-TEST00001_00-0000000000000001", synthHex(72, 16)))
            appendLine(kv("edat_c00_seed", synthHex(73, 16)))
            appendLine(kv("vme_key", synthHex(74, 16)))
        }

        return linkedMapOf(
            "bundle/ldr_curves" to buildCurvesTableXor(mapOf(12 to secp160r1)),
            "bundle/app-key-0009" to synthBytes(81, 32),
            "bundle/app-iv-0009" to synthBytes(82, 16),
            "bundle/app-pub-0009" to pub,
            "bundle/app-priv-0009" to priv,
            "bundle/app-ctype-0009" to ctype12Be,
            "bundle/data/keys" to buildSyntheticDataKeysText(pubHex, privHex).toByteArray(StandardCharsets.UTF_8),
            "bundle/extra/mixed_slots.ini" to mixedTxt.toByteArray(StandardCharsets.UTF_8),
            "bundle/saves/global.conf" to globalConf.toByteArray(StandardCharsets.UTF_8),
            "bundle/saves/games.conf" to gamesConf.toByteArray(StandardCharsets.UTF_8),
            "bundle/saves/gamekeys.txt" to gameKeysTxt.toByteArray(StandardCharsets.UTF_8),
            "bundle/exdata/act.dat" to synthBytes(91, 4_152),
            "bundle/README.txt" to "Synthetic test archive readme".toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun createPlainZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((path, data) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun createEncryptedZipBytes(
        entries: Map<String, ByteArray>,
        password: String,
        method: EncryptionMethod = EncryptionMethod.AES,
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        Zip4jOutputStream(baos, password.toCharArray()).use { zos ->
            for ((path, data) in entries) {
                val params = ZipParameters().apply {
                    setFileNameInZip(path)
                    setCompressionMethod(CompressionMethod.DEFLATE)
                    setEncryptFiles(true)
                    setEncryptionMethod(method)
                    if (method == EncryptionMethod.AES) {
                        setAesKeyStrength(AesKeyStrength.KEY_STRENGTH_256)
                    }
                }
                zos.putNextEntry(params)
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun createPlainSevenZBytes(entries: Map<String, ByteArray>): ByteArray {
        val channel = SeekableInMemoryByteChannel()
        SevenZOutputFile(channel).use { szOut ->
            for ((path, data) in entries) {
                val entry = SevenZArchiveEntry().apply {
                    name = path
                    isDirectory = false
                    size = data.size.toLong()
                }
                szOut.putArchiveEntry(entry)
                if (data.isNotEmpty()) {
                    szOut.write(data)
                }
                szOut.closeArchiveEntry()
            }
            szOut.finish()
        }
        return channel.array().copyOf(channel.size().toInt())
    }

    @Test
    fun magicSignaturesAndDefaultPasswordAreAccurate() {
        assertEquals("celldroidk", BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD)
        val sevenZHeader = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0x00, 0x04)
        assertTrue(BinaryKeyBundleParser.isSevenZipMagic(sevenZHeader))
        assertFalse(BinaryKeyBundleParser.isSevenZipMagic(byteArrayOf(0x37, 0x7A, 0xBC.toByte())))
        assertFalse(BinaryKeyBundleParser.isZipMagic(sevenZHeader))

        val zipHeader = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        assertTrue(BinaryKeyBundleParser.isZipMagic(zipHeader))
        assertFalse(BinaryKeyBundleParser.isSevenZipMagic(zipHeader))
    }

    @Test
    fun scetoolDataKeysFormatPreservesDuplicateSectionsMapsNpdrmAndParsesHexCtypeSafely() {
        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val pub = GenericEcdsa160.derivePublicKey(secp160r1, priv)
        val dataKeysText = buildSyntheticDataKeysText(
            pubHex = pub.joinToString("") { "%02x".format(it) },
            privHex = priv.joinToString("") { "%02x".format(it) },
        )

        val parsed = ScetoolKeyParser.parse(dataKeysText, allowUnprefixedHexCtype = true)
        try {
            assertArrayEquals(synthBytes(10, 16), parsed.npdrmKeys[UserKeySet.KEY_NP_KLIC_KEY])
            assertArrayEquals(synthBytes(11, 16), parsed.npdrmKeys[UserKeySet.KEY_NP_RIF_KEY])
            assertArrayEquals(synthBytes(12, 16), parsed.npdrmKeys[UserKeySet.KEY_EDAT_DEV_KLIC])

            val appldrEntries = parsed.scetoolKeys.filter { it.name == "appldr" }
            assertEquals(2, appldrEntries.size)
            val rev1 = appldrEntries.first { it.revision == "0001" }
            val rev4 = appldrEntries.first { it.revision == "0004" }
            assertEquals(12, rev1.ctype)
            assertEquals(26, rev4.ctype)
            assertEquals(32, parsed.scetoolKeys.first { it.name == "lv1ldr" }.ctype)
            assertEquals(8, parsed.scetoolKeys.first { it.name == "lv2ldr" }.ctype)

            // Round-trip via mergeKeySets + serialize + parse (internal vault mode: allowUnprefixedHexCtype = false)
            val curveSet = UserKeySet(curves = mapOf(12 to secp160r1.deepCopy()))
            val merged = ScetoolKeyParser.mergeKeySets(curveSet, parsed)
            curveSet.clear()
            try {
                assertEquals(5, merged.scetoolKeys.size)
                assertTrue(KeyCapability.SIGN_SELF in merged.capabilities())
                val (serKeys, serCurves) = ScetoolKeyParser.serialize(merged)
                val reloaded = ScetoolKeyParser.parse(serKeys, serCurves, allowUnprefixedHexCtype = false)
                try {
                    assertEquals(2, reloaded.scetoolKeys.count { it.name == "appldr" })
                    assertEquals(12, reloaded.scetoolKeys.first { it.name == "appldr" && it.revision == "0001" }.ctype)
                    assertEquals(26, reloaded.scetoolKeys.first { it.name == "appldr" && it.revision == "0004" }.ctype)
                    assertEquals(32, reloaded.scetoolKeys.first { it.name == "lv1ldr" }.ctype)
                } finally {
                    reloaded.clear()
                }
            } finally {
                merged.clear()
            }
        } finally {
            parsed.clear()
        }

        // A05: 2-digit decimal ctype=20 (even with unprefixed revision) stays decimal 20 across save/reload!
        val decimal20Payload = buildString {
            appendLine("[np_sig]")
            appendLine("type=SELF")
            appendLine("revision=0001")
            appendLine("ctype=20")
            appendLine(kv("erk", synthHex(90, 16)))
            appendLine(kv("riv", synthHex(91, 16)))
        }
        val parsedDec20 = ScetoolKeyParser.parse(decimal20Payload, allowUnprefixedHexCtype = false)
        try {
            assertEquals(20, parsedDec20.scetoolKeys.single().ctype)
            val (serDec20, _) = ScetoolKeyParser.serialize(parsedDec20)
            val reloadedDec20 = ScetoolKeyParser.parse(serDec20, allowUnprefixedHexCtype = false)
            try {
                assertEquals(20, reloadedDec20.scetoolKeys.single().ctype)
            } finally {
                reloadedDec20.clear()
            }
        } finally {
            parsedDec20.clear()
        }

        // Legacy decimal ctype=42 remains decimal, and unprefixed hex letters fail when allowUnprefixedHexCtype=false.
        val legacyDec = ScetoolKeyParser.parse(
            "[legacy_entry]\n${kv("erk", synthHex(90, 16))}\n${kv("riv", synthHex(91, 16))}\nctype=42",
        )
        try {
            assertEquals(42, legacyDec.scetoolKeys.single().ctype)
        } finally {
            legacyDec.clear()
        }

        assertParseFailure(KeyParseErrorKind.INVALID_CTYPE) {
            ScetoolKeyParser.parse(
                "[unprefixed_hex]\n${kv("erk", synthHex(90, 16))}\n${kv("riv", synthHex(91, 16))}\nctype=0c",
                allowUnprefixedHexCtype = false,
            )
        }

        assertParseFailure(KeyParseErrorKind.INVALID_CTYPE) {
            ScetoolKeyParser.parse(
                "[invalid_ctype]\n${kv("erk", synthHex(90, 16))}\n${kv("riv", synthHex(91, 16))}\nctype=abc",
            )
        }
    }

    @Test
    fun passwordlessZipSevenZAndDirectoryUnlockAllFiveCapabilitiesAndRouteSavePayloads() {
        val entries = buildFullSyntheticArchiveEntries()
        val zipBytes = createPlainZipBytes(entries)
        val sevenZBytes = createPlainSevenZBytes(entries)

        val dirRoot = temp.newFolder("unified_dir_bundle")
        for ((relPath, data) in entries) {
            val f = File(dirRoot, relPath)
            f.parentFile?.mkdirs()
            f.writeBytes(data)
        }

        // B06: Legacy parseDirectory shares traversal/depth/symlink checks and keeps UserKeySet contract
        val legacyDirSet = BinaryKeyBundleParser.parseDirectory(dirRoot)
        try {
            assertEquals(1, legacyDirSet.curves.size)
            assertEquals(1, legacyDirSet.scetoolKeys.size)
            assertTrue(KeyCapability.SIGN_SELF in legacyDirSet.capabilities())
        } finally {
            legacyDirSet.clear()
        }

        val bundles = listOf(
            "zip" to BinaryKeyBundleParser.parseArchiveUnified(zipBytes),
            "7z" to BinaryKeyBundleParser.parseArchiveUnified(sevenZBytes),
            "dir" to BinaryKeyBundleParser.parseDirectoryUnified(dirRoot),
        )

        try {
            for ((label, bundle) in bundles) {
                assertFalse("Bundle vazio ($label)", bundle.isEmpty())
                val ks = bundle.mainKeys
                assertNotNull("mainKeys ausente ($label)", ks)
                assertEquals(
                    "Esperava todas as 5 capacidades ($label)",
                    KeyCapability.entries.toSet(),
                    ks!!.capabilities(),
                )
                assertEquals(2, ks.scetoolKeys.count { it.name == "appldr" })
                assertEquals(1, bundle.saveGlobalConfPayloads.size)
                assertEquals(1, bundle.saveGamesConfPayloads.size)
                assertEquals(1, bundle.saveGameKeysPayloads.size)
                assertEquals(1, bundle.saveBatchFormatPayloads.size)
                assertArrayEquals(synthBytes(91, 4_152), bundle.saveActDatBytes)

                // Verify functional SELF and EDAT/C00 crypto round-trip using unlocked UserKeySet
                val workDir = temp.newFolder("crypto_verify_$label")
                val elf = File(workDir, "boot.elf")
                val elfPayload = synthBytes(5, 256).also {
                    it[0] = 0x7F; it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte()
                }
                elf.writeBytes(elfPayload)
                val signedSelf = File(workDir, "boot.self")
                val decElf = File(workDir, "boot_out.elf")
                val signer = SelfSignerEngine()
                signer.signElfToSelf(elf, signedSelf, ks)
                signer.decryptSelfToElf(signedSelf, decElf, ks)
                assertArrayEquals(elfPayload, decElf.readBytes())

                val edatEngine = EdatCryptoEngine()
                val rawBin = File(workDir, "raw.bin").apply { writeBytes(synthBytes(6, 512)) }
                val outEdat = File(workDir, "out.edat")
                val decBin = File(workDir, "dec.bin")
                val cid = "UP0001-TEST00001_00-0000000000000001"
                edatEngine.encrypt(rawBin, outEdat, ks, EdatEncryptOptions(contentId = cid))
                edatEngine.decrypt(outEdat, decBin, ks)
                assertArrayEquals(rawBin.readBytes(), decBin.readBytes())

                val c00File = File(workDir, "c00.edat")
                edatEngine.createC00Edat(cid, c00File, ks)
                assertTrue(c00File.length() > 128L)
            }
        } finally {
            for ((_, bundle) in bundles) {
                val actRef = bundle.saveActDatBytes
                val globalRefs = bundle.saveGlobalConfPayloads
                val gamesRefs = bundle.saveGamesConfPayloads
                val gameKeysRefs = bundle.saveGameKeysPayloads
                val batchRefs = bundle.saveBatchFormatPayloads
                bundle.clear()
                if (actRef != null) {
                    assertTrue(actRef.all { it == 0.toByte() })
                }
                assertTrue(globalRefs.all { arr -> arr.all { it == 0.toByte() } })
                assertTrue(gamesRefs.all { arr -> arr.all { it == 0.toByte() } })
                assertTrue(gameKeysRefs.all { arr -> arr.all { it == 0.toByte() } })
                assertTrue(batchRefs.all { arr -> arr.all { it == 0.toByte() } })
            }
        }
    }

    @Test
    fun encryptedZipSupportsAutoDefaultPasswordCustomPasswordAndWrongPasswordErrors() {
        val entries = buildFullSyntheticArchiveEntries()

        for (encMethod in listOf(EncryptionMethod.AES, EncryptionMethod.ZIP_STANDARD)) {
            val defaultProtected = createEncryptedZipBytes(
                entries = entries,
                password = BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD,
                method = encMethod,
            )
            BinaryKeyBundleParser.parseArchiveUnified(defaultProtected, password = null).use { unlocked ->
                assertEquals(KeyCapability.entries.toSet(), unlocked.mainKeys!!.capabilities())
                assertEquals(1, unlocked.saveGlobalConfPayloads.size)
            }

            val customProtected = createEncryptedZipBytes(
                entries = entries,
                password = "other_custom_pass_2026",
                method = encMethod,
            )
            try {
                BinaryKeyBundleParser.parseArchiveUnified(customProtected, password = null).close()
                fail("Esperava PASSWORD_REQUIRED para ZIP com senha diferente da padrão ($encMethod)")
            } catch (e: KeyParseException) {
                assertEquals(KeyParseErrorKind.PASSWORD_REQUIRED, e.kind)
                assertFalse(e.message.orEmpty().contains("other_custom_pass_2026"))
            }

            val wrongPw = "wrong_attempt_123".toCharArray()
            try {
                BinaryKeyBundleParser.parseArchiveUnified(customProtected, password = wrongPw).close()
                fail("Esperava WRONG_PASSWORD para senha incorreta ($encMethod)")
            } catch (e: KeyParseException) {
                assertEquals(KeyParseErrorKind.WRONG_PASSWORD, e.kind)
            } finally {
                wrongPw.fill('\u0000')
            }

            val rightPw = "other_custom_pass_2026".toCharArray()
            try {
                BinaryKeyBundleParser.parseArchiveUnified(customProtected, password = rightPw).use { unlocked ->
                    assertEquals(KeyCapability.entries.toSet(), unlocked.mainKeys!!.capabilities())
                    assertArrayEquals(synthBytes(91, 4_152), unlocked.saveActDatBytes)
                }
            } finally {
                rightPw.fill('\u0000')
            }
        }
    }

    @Test
    fun encryptedSevenZWithEncryptedHeadersAutoUnlocksDefaultAndRejectsWrongPassword() {
        val sevenZBin = findSevenZipCli()
        assumeTrue("7z CLI não encontrado no PATH; pulando teste de cifragem 7z -mhe=on", sevenZBin != null)

        val entries = buildFullSyntheticArchiveEntries()
        val staging = temp.newFolder("sevenz_src")
        for ((relPath, data) in entries) {
            val f = File(staging, relPath)
            f.parentFile?.mkdirs()
            f.writeBytes(data)
        }

        val archiveDefault = File(temp.root, "synth_default.7z")
        runSevenZipCreate(sevenZBin!!, staging, archiveDefault, BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD)
        val defaultBytes = archiveDefault.readBytes()
        assertTrue(BinaryKeyBundleParser.isSevenZipMagic(defaultBytes))

        BinaryKeyBundleParser.parseArchiveUnified(defaultBytes, password = null).use { bundle ->
            assertEquals(KeyCapability.entries.toSet(), bundle.mainKeys!!.capabilities())
            assertEquals(1, bundle.saveGlobalConfPayloads.size)
            assertEquals(1, bundle.saveGamesConfPayloads.size)
            assertEquals(1, bundle.saveGameKeysPayloads.size)
            assertArrayEquals(synthBytes(91, 4_152), bundle.saveActDatBytes)
        }

        val archiveCustom = File(temp.root, "synth_custom.7z")
        runSevenZipCreate(sevenZBin, staging, archiveCustom, "custom7zSecret!")
        val customBytes = archiveCustom.readBytes()

        try {
            BinaryKeyBundleParser.parseArchiveUnified(customBytes, password = null).close()
            fail("Esperava PASSWORD_REQUIRED para 7z com cabeçalhos cifrados e senha customizada")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.PASSWORD_REQUIRED, e.kind)
        }

        try {
            BinaryKeyBundleParser.parseArchiveUnified(customBytes, password = "incorrect".toCharArray()).close()
            fail("Esperava WRONG_PASSWORD para senha incorreta em 7z -mhe=on")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.WRONG_PASSWORD, e.kind)
        }

        BinaryKeyBundleParser.parseArchiveUnified(customBytes, password = "custom7zSecret!".toCharArray()).use { bundle ->
            assertEquals(KeyCapability.entries.toSet(), bundle.mainKeys!!.capabilities())
        }
    }

    @Test
    fun rejectsTraversalSymlinksEntryOverflowAndDecompressionBombs() {
        // 1. Path traversal in .zip and .7z
        val zipTraversal = createPlainZipBytes(mapOf("../escape/app-key-0001" to ByteArray(32)))
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(zipTraversal).close()
        }

        val sevenZTraversal = createPlainSevenZBytes(mapOf("nested/../../escape/app-key-0001" to ByteArray(32)))
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(sevenZTraversal).close()
        }

        // 2. Unix symlink in .zip Central Directory
        val zipSymlink = ByteArrayOutputStream().also { baos ->
            ZipArchiveOutputStream(baos).use { zos ->
                val linkEntry = ZipArchiveEntry("bundle/link_target").apply {
                    unixMode = 0xA1FF // S_IFLNK | 0777
                }
                zos.putArchiveEntry(linkEntry)
                zos.write("/etc/passwd".toByteArray(StandardCharsets.UTF_8))
                zos.closeArchiveEntry()
            }
        }.toByteArray()
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(zipSymlink).close()
        }

        // 3. Unix symlink attribute in .7z
        val sevenZSymlink = run {
            val ch = SeekableInMemoryByteChannel()
            SevenZOutputFile(ch).use { sz ->
                val entry = SevenZArchiveEntry().apply {
                    name = "bundle/link_7z"
                    hasWindowsAttributes = true
                    windowsAttributes = 0xA1FF shl 16
                    val targetBytes = "target".toByteArray(StandardCharsets.UTF_8)
                    size = targetBytes.size.toLong()
                    sz.putArchiveEntry(this)
                    sz.write(targetBytes)
                    sz.closeArchiveEntry()
                }
                sz.finish()
            }
            ch.array().copyOf(ch.size().toInt())
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(sevenZSymlink).close()
        }

        // 4. Symlink inside directory for parseDirectoryUnified
        val dirWithLink = temp.newFolder("dir_with_symlink")
        val targetFile = File(temp.root, "outside_secret.txt").apply { writeText("ignored") }
        val createdLink = runCatching {
            Files.createSymbolicLink(File(dirWithLink, "linked.txt").toPath(), targetFile.toPath())
            true
        }.getOrDefault(false)
        if (createdLink) {
            assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
                BinaryKeyBundleParser.parseDirectoryUnified(dirWithLink).close()
            }
            assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
                BinaryKeyBundleParser.parseDirectory(dirWithLink).clear()
            }
        }

        // 5. Decompression bomb (> 4 MiB single file) in both .zip and .7z
        val oversizedData = ByteArray(BinaryKeyBundleParser.MAX_SINGLE_FILE_BYTES + 4096)
        val zipBomb = createPlainZipBytes(mapOf("unrecognized_bomb.bin" to oversizedData))
        assertParseFailure(KeyParseErrorKind.BUNDLE_TOO_LARGE) {
            BinaryKeyBundleParser.parseArchiveUnified(zipBomb).close()
        }
        val sevenZBomb = createPlainSevenZBytes(mapOf("unrecognized_bomb.bin" to oversizedData))
        assertParseFailure(KeyParseErrorKind.BUNDLE_TOO_LARGE) {
            BinaryKeyBundleParser.parseArchiveUnified(sevenZBomb).close()
        }

        // 6. Entry count > MAX_ENTRY_COUNT (512)
        val tooMany = LinkedHashMap<String, ByteArray>()
        for (i in 0..BinaryKeyBundleParser.MAX_ENTRY_COUNT) {
            tooMany["item_$i.txt"] = byteArrayOf(0x30)
        }
        val manyZip = createPlainZipBytes(tooMany)
        assertParseFailure(KeyParseErrorKind.BUNDLE_TOO_LARGE) {
            BinaryKeyBundleParser.parseArchiveUnified(manyZip).close()
        }

        // 7. Oversized act.dat (> 64 KB)
        val hugeActZip = createPlainZipBytes(
            mapOf("act.dat" to ByteArray(BinaryKeyBundleParser.MAX_ACT_DAT_BYTES + 1) { 0x01 }),
        )
        assertParseFailure(KeyParseErrorKind.BUNDLE_TOO_LARGE) {
            BinaryKeyBundleParser.parseArchiveUnified(hugeActZip).close()
        }
    }

    @Test
    fun idpsExactLengthMaskingZipIntegrityAndSpacedCurveDetectionWorkCorrectly() {
        // A06: IDPS must be exact 16 bytes on parse and merge; rejected buffers are zeroed immediately
        assertParseFailure(KeyParseErrorKind.INVALID_KEY_LENGTH) {
            ScetoolKeyParser.parse(kv("idps", "0011223344556677")).clear()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_KEY_LENGTH) {
            ScetoolKeyParser.parse(kv("idps", synthHex(1, 20))).clear()
        }

        val validExistingIdps = synthBytes(77, 16)
        val existingSet = UserKeySet(idps = validExistingIdps.clone())
        val badShortIdps = ByteArray(8) { 0x5A }
        val badLongIdps = ByteArray(20) { 0x6B }
        try {
            val mergedAfterShort = ScetoolKeyParser.mergeKeySets(existingSet, UserKeySet(idps = badShortIdps))
            try {
                assertTrue("Buffer inválido curto deve ser zerado", badShortIdps.all { it == 0.toByte() })
                assertArrayEquals(validExistingIdps, mergedAfterShort.idps)
            } finally {
                mergedAfterShort.clear()
            }

            val mergedAfterLong = ScetoolKeyParser.mergeKeySets(existingSet, UserKeySet(idps = badLongIdps))
            try {
                assertTrue("Buffer inválido longo deve ser zerado", badLongIdps.all { it == 0.toByte() })
                assertArrayEquals(validExistingIdps, mergedAfterLong.idps)
            } finally {
                mergedAfterLong.clear()
            }
        } finally {
            existingSet.clear()
        }

        // M09: Hex sequences (short, medium, long) in section names and license fields are masked
        val secretHexShort = "a1b2"
        val secretHexMed = "deadbeefcafebabe"
        try {
            ScetoolKeyParser.parse("[sec_$secretHexShort]\n${kv("erk", synthHex(1, 16))}\n${kv("riv", synthHex(2, 16))}\nctype=xyz")
            fail("Esperava INVALID_CTYPE")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.INVALID_CTYPE, e.kind)
            assertFalse(e.detail.orEmpty().contains(secretHexShort, ignoreCase = true))
            assertFalse(e.message.orEmpty().contains(secretHexShort, ignoreCase = true))
        }
        try {
            ScetoolKeyParser.parse("rap:$secretHexMed=0011")
            fail("Esperava INVALID_RAP_LENGTH")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.INVALID_RAP_LENGTH, e.kind)
            assertFalse(e.detail.orEmpty().contains(secretHexMed, ignoreCase = true))
            assertFalse(e.message.orEmpty().contains(secretHexMed, ignoreCase = true))
        }
        try {
            ScetoolKeyParser.parse("klic:$secretHexMed=0011")
            fail("Esperava INVALID_KLIC_LENGTH")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.INVALID_KLIC_LENGTH, e.kind)
            assertFalse(e.detail.orEmpty().contains(secretHexMed, ignoreCase = true))
            assertFalse(e.message.orEmpty().contains(secretHexMed, ignoreCase = true))
        }

        // M10: Plain ZIP with corrupted payload CRC or Data Descriptor size must throw INVALID_BINARY_BUNDLE, NOT PASSWORD_REQUIRED / WRONG_PASSWORD
        val plainPayload = synthBytes(8, 32)
        val plainZip = ByteArrayOutputStream().also { baos ->
            ZipOutputStream(baos).use { zos ->
                val ze = ZipEntry("app-key-0001").apply { method = ZipEntry.DEFLATED }
                zos.putNextEntry(ze)
                zos.write(plainPayload)
                zos.closeEntry()
            }
        }.toByteArray()
        val cdOffset = plainZip.indices.first { idx ->
            idx + 3 < plainZip.size &&
                plainZip[idx] == 0x50.toByte() &&
                plainZip[idx + 1] == 0x4B.toByte() &&
                plainZip[idx + 2] == 0x01.toByte() &&
                plainZip[idx + 3] == 0x02.toByte()
        }
        // 1) Flip byte inside 16-byte Data Descriptor CRC-32 (cdOffset - 12 .. cdOffset - 9) so CRC verification fails
        val crcCorruptedPlainZip = plainZip.clone().also { bytes ->
            bytes[cdOffset - 10] = (bytes[cdOffset - 10].toInt() xor 0xFF).toByte()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(crcCorruptedPlainZip, password = null).close()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(crcCorruptedPlainZip, password = "wrong".toCharArray()).close()
        }
        // 2) Flip byte inside Data Descriptor uncompressedSize (cdOffset - 2) so local-vs-CD integrity check fails
        val ddSizeCorruptedPlainZip = plainZip.clone().also { bytes ->
            bytes[cdOffset - 2] = (bytes[cdOffset - 2].toInt() xor 0xFF).toByte()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(ddSizeCorruptedPlainZip, password = null).close()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(ddSizeCorruptedPlainZip, password = "wrong".toCharArray()).close()
        }

        // M11: Corrupted Central Directory and Local-vs-Central header mismatch must fail closed
        val brokenCdZip = plainZip.clone().also { bytes ->
            // Corrupt End of Central Directory signature at tail
            for (i in (bytes.size - 22).coerceAtLeast(4) until bytes.size) {
                bytes[i] = 0
            }
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(brokenCdZip, password = null).close()
        }

        val mismatchedHeaderZip = createPlainZipBytes(mapOf("app-key-0001" to synthBytes(8, 32))).also { bytes ->
            // Mutate only Local File Header filename ("app-key-0001" -> "app-key-0002") leaving Central Directory intact
            val nameOffset = 30
            assertEquals('1'.code.toByte(), bytes[nameOffset + 11])
            bytes[nameOffset + 11] = '2'.code.toByte()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(mismatchedHeaderZip, password = null).close()
        }

        // M12: Textual curve file with spaces around '=' and comments is recognized cleanly
        val spacedCurvesText = buildString {
            appendLine("# Spaced curve definition")
            appendLine("[ctype_12]")
            appendLine("name = spaced-secp160r1 ; inline comment")
            appendLine("ctype = 12")
            appendLine("p = ${secp160r1.p.joinToString("") { "%02x".format(it) }}")
            appendLine("a = ${secp160r1.a.joinToString("") { "%02x".format(it) }}")
            appendLine("b = ${secp160r1.b.joinToString("") { "%02x".format(it) }}")
            appendLine("n = ${secp160r1.n.joinToString("") { "%02x".format(it) }}")
            appendLine("gx = ${secp160r1.gx.joinToString("") { "%02x".format(it) }}")
            appendLine("gy = ${secp160r1.gy.joinToString("") { "%02x".format(it) }}")
        }
        BinaryKeyBundleParser.parseEntriesUnified(
            mapOf("curves" to spacedCurvesText.toByteArray(StandardCharsets.UTF_8)),
        ).use { curveBundle ->
            assertNotNull(curveBundle.mainKeys)
            assertEquals(secp160r1.p.toList(), curveBundle.mainKeys!!.curves[12]?.p?.toList())
        }

        // B06: Deep nested directory (depth 4) works identically in parseDirectory and parseDirectoryUnified
        val deepRoot = temp.newFolder("deep_dir_bundle")
        val deepSub = File(deepRoot, "a/b/c/d").apply { mkdirs() }
        File(deepSub, "curves").writeBytes(buildCurvesTableXor(mapOf(12 to secp160r1)))
        File(deepSub, "app-key-0009").writeBytes(synthBytes(81, 32))
        File(deepSub, "app-iv-0009").writeBytes(synthBytes(82, 16))
        BinaryKeyBundleParser.parseDirectory(deepRoot).let { ks ->
            try {
                assertEquals(1, ks.curves.size)
                assertEquals(1, ks.scetoolKeys.size)
            } finally {
                ks.clear()
            }
        }
        BinaryKeyBundleParser.parseDirectoryUnified(deepRoot).use { ub ->
            assertEquals(1, ub.mainKeys!!.curves.size)
            assertEquals(1, ub.mainKeys!!.scetoolKeys.size)
        }
    }

    @Test
    fun staticDiagnosticCategoriesNeverLeakShortOrEmbeddedHexFragments() {
        // B-R01: Even 2-char or 3-char hex runs inside unknown identifiers must never appear in detail or message
        for (secretFrag in listOf("a1b", "7f", "f0a", "2b")) {
            try {
                ScetoolKeyParser.parse(
                    "[custom_${secretFrag}_sec]\n${kv("erk", synthHex(1, 16))}\n${kv("riv", synthHex(2, 16))}\nctype=invalid",
                )
                fail("Esperava INVALID_CTYPE")
            } catch (e: KeyParseException) {
                assertEquals(KeyParseErrorKind.INVALID_CTYPE, e.kind)
                assertEquals("secao", e.detail)
                assertFalse(e.detail.orEmpty().contains(secretFrag, ignoreCase = true))
                assertFalse(e.message.orEmpty().contains(secretFrag, ignoreCase = true))
                assertFalse(e.message.orEmpty().contains("custom", ignoreCase = true))
            }

            try {
                ScetoolKeyParser.parse("rap:title_${secretFrag}_tag=0011")
                fail("Esperava INVALID_RAP_LENGTH")
            } catch (e: KeyParseException) {
                assertEquals(KeyParseErrorKind.INVALID_RAP_LENGTH, e.kind)
                assertEquals("RAP", e.detail)
                assertFalse(e.detail.orEmpty().contains(secretFrag, ignoreCase = true))
                assertFalse(e.message.orEmpty().contains(secretFrag, ignoreCase = true))
            }

            try {
                ScetoolKeyParser.parse("klic:title_${secretFrag}_tag=0011")
                fail("Esperava INVALID_KLIC_LENGTH")
            } catch (e: KeyParseException) {
                assertEquals(KeyParseErrorKind.INVALID_KLIC_LENGTH, e.kind)
                assertEquals("KLicensee", e.detail)
                assertFalse(e.detail.orEmpty().contains(secretFrag, ignoreCase = true))
                assertFalse(e.message.orEmpty().contains(secretFrag, ignoreCase = true))
            }
        }

        try {
            BinaryKeyBundleParser.parseBinaryEntries(mapOf("foo3e-key-0001" to ByteArray(5) { 0x11 }))
            fail("Esperava INVALID_KEY_LENGTH")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.INVALID_KEY_LENGTH, e.kind)
            assertEquals("SELF-key", e.detail)
            assertFalse(e.message.orEmpty().contains("3e", ignoreCase = true))
            assertFalse(e.message.orEmpty().contains("foo", ignoreCase = true))
        }

        assertEquals("chave", ScetoolKeyParser.sanitizeDiagnosticCategory("unknown_a1b", fallback = "tainted_f2"))
        assertEquals("np_klic_key", ScetoolKeyParser.sanitizeDiagnosticCategory("NP_KLIC_KEY", fallback = "chave"))
    }

    @Test
    fun textualCurvesWithUtf8BomAccentedCommentAnd121MultipleSizeParseAsText() {
        // B-R02: UTF-8 BOM + accented comment + exact multiple of 121 bytes must be recognized as text curves first
        val baseBody = buildString {
            appendLine("# Definição sintética de curva elíptica — parâmetros públicos")
            appendLine("[ctype_12]")
            appendLine("name = bom-accented-secp160r1")
            appendLine("ctype = 12")
            appendLine("p = ${secp160r1.p.joinToString("") { "%02x".format(it) }}")
            appendLine("a = ${secp160r1.a.joinToString("") { "%02x".format(it) }}")
            appendLine("b = ${secp160r1.b.joinToString("") { "%02x".format(it) }}")
            appendLine("n = ${secp160r1.n.joinToString("") { "%02x".format(it) }}")
            appendLine("gx = ${secp160r1.gx.joinToString("") { "%02x".format(it) }}")
            appendLine("gy = ${secp160r1.gy.joinToString("") { "%02x".format(it) }}")
        }
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val baseBytes = bom + baseBody.toByteArray(StandardCharsets.UTF_8)
        val rem = (baseBytes.size + 2) % BinaryKeyBundleParser.CURVE_RECORD_BYTES
        val padCount = if (rem == 0) 0 else (BinaryKeyBundleParser.CURVE_RECORD_BYTES - rem)
        val paddedBytes = baseBytes + ("#" + "x".repeat(padCount) + "\n").toByteArray(StandardCharsets.UTF_8)

        assertEquals(0, paddedBytes.size % BinaryKeyBundleParser.CURVE_RECORD_BYTES)
        assertTrue((paddedBytes.size / BinaryKeyBundleParser.CURVE_RECORD_BYTES) in 1..BinaryKeyBundleParser.MAX_CURVE_RECORDS)
        assertFalse(BinaryKeyBundleParser.isBinaryCurveTableCandidate(paddedBytes))

        BinaryKeyBundleParser.parseEntriesUnified(mapOf("curves" to paddedBytes)).use { bundle ->
            assertNotNull(bundle.mainKeys)
            assertArrayEquals(secp160r1.p, bundle.mainKeys!!.curves[12]?.p)
        }

        val zipBytes = createPlainZipBytes(mapOf("ldr_curves" to paddedBytes))
        BinaryKeyBundleParser.parseArchiveUnified(zipBytes, password = null).use { bundle ->
            assertNotNull(bundle.mainKeys)
            assertArrayEquals(secp160r1.gx, bundle.mainKeys!!.curves[12]?.gx)
        }
    }

    @Test
    fun directoryDepthConstantAllowsDepthFiveAndRejectsDepthSix() {
        // B-R03: MAX_DIRECTORY_DEPTH == 5 accepts 5 nested subdirectories and rejects depth > 5
        assertEquals(5, BinaryKeyBundleParser.MAX_DIRECTORY_DEPTH)

        val depth5Root = temp.newFolder("depth_five_ok")
        val sub5 = File(depth5Root, "d1/d2/d3/d4/d5").apply { mkdirs() }
        File(sub5, "app-key-0009").writeBytes(synthBytes(81, 32))
        File(sub5, "app-iv-0009").writeBytes(synthBytes(82, 16))

        BinaryKeyBundleParser.parseDirectory(depth5Root).let { ks ->
            try {
                assertEquals(1, ks.scetoolKeys.size)
            } finally {
                ks.clear()
            }
        }
        BinaryKeyBundleParser.parseDirectoryUnified(depth5Root).use { ub ->
            assertEquals(1, ub.mainKeys!!.scetoolKeys.size)
        }

        val depth6Root = temp.newFolder("depth_six_rejected")
        val sub6 = File(depth6Root, "d1/d2/d3/d4/d5/d6").apply { mkdirs() }
        File(sub6, "app-key-0009").writeBytes(synthBytes(81, 32))
        File(sub6, "app-iv-0009").writeBytes(synthBytes(82, 16))

        assertParseFailure(KeyParseErrorKind.BUNDLE_TOO_LARGE) {
            BinaryKeyBundleParser.parseDirectory(depth6Root).clear()
        }
        assertParseFailure(KeyParseErrorKind.BUNDLE_TOO_LARGE) {
            BinaryKeyBundleParser.parseDirectoryUnified(depth6Root).close()
        }
    }

    @Test
    fun mixedZipWithEncryptedAndCorruptedPlainEntryThrowsInvalidBinaryBundleNotPasswordError() {
        // M-R04: ZIP error classification must strictly use the current entry's own encryption state
        fun buildMixedZip(encryptedFirst: Boolean, password: String): ByteArray {
            val baos = ByteArrayOutputStream()
            Zip4jOutputStream(baos, password.toCharArray()).use { zos ->
                fun putEnc() {
                    val p = ZipParameters().apply {
                        fileNameInZip = "enc/app-key-0001"
                        compressionMethod = CompressionMethod.DEFLATE
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.AES
                        aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                    }
                    zos.putNextEntry(p)
                    zos.write(synthBytes(41, 32))
                    zos.closeEntry()
                }
                fun putPlain() {
                    val p = ZipParameters().apply {
                        fileNameInZip = "plain/app-iv-0001"
                        compressionMethod = CompressionMethod.DEFLATE
                        isEncryptFiles = false
                        encryptionMethod = EncryptionMethod.NONE
                    }
                    zos.putNextEntry(p)
                    zos.write(synthBytes(42, 16))
                    zos.closeEntry()
                }
                if (encryptedFirst) {
                    putEnc()
                    putPlain()
                } else {
                    putPlain()
                    putEnc()
                }
            }
            return baos.toByteArray()
        }

        fun findAllLocalHeaders(zip: ByteArray): List<Int> = zip.indices.filter { i ->
            i + 3 < zip.size &&
                zip[i] == 0x50.toByte() &&
                zip[i + 1] == 0x4B.toByte() &&
                zip[i + 2] == 0x03.toByte() &&
                zip[i + 3] == 0x04.toByte()
        }

        fun findFirstCentralHeader(zip: ByteArray): Int = zip.indices.first { i ->
            i + 3 < zip.size &&
                zip[i] == 0x50.toByte() &&
                zip[i + 1] == 0x4B.toByte() &&
                zip[i + 2] == 0x01.toByte() &&
                zip[i + 3] == 0x02.toByte()
        }

        // Case 1: Entry 0 encrypted (default password), Entry 1 plain with corrupted Data Descriptor CRC
        val mixedEncFirst = buildMixedZip(
            encryptedFirst = true,
            password = BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD,
        )
        BinaryKeyBundleParser.parseArchiveUnified(mixedEncFirst, password = null).use { ok ->
            assertEquals(1, ok.mainKeys!!.scetoolKeys.size)
        }
        val cdStart1 = findFirstCentralHeader(mixedEncFirst)
        val corruptedPlainSecond = mixedEncFirst.clone().also { bytes ->
            // Flip CRC byte inside Entry 1's trailing 16-byte Data Descriptor right before Central Directory
            bytes[cdStart1 - 10] = (bytes[cdStart1 - 10].toInt() xor 0xFF).toByte()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(corruptedPlainSecond, password = null).close()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(
                corruptedPlainSecond,
                password = BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD.toCharArray(),
            ).close()
        }

        // Also corrupt Entry 1's raw deflate stream directly so inflate/CRC throws IOException/ZipException
        val lfhOffsets1 = findAllLocalHeaders(mixedEncFirst)
        assertEquals(2, lfhOffsets1.size)
        val deflateCorruptedSecond = mixedEncFirst.clone().also { bytes ->
            val entry1DataApprox = lfhOffsets1[1] + 30 + "plain/app-iv-0001".length
            bytes[entry1DataApprox] = (bytes[entry1DataApprox].toInt() xor 0xFF).toByte()
            bytes[entry1DataApprox + 1] = (bytes[entry1DataApprox + 1].toInt() xor 0xFF).toByte()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(deflateCorruptedSecond, password = null).close()
        }

        // Case 2: Entry 0 plain with corrupted Data Descriptor CRC, Entry 1 encrypted (custom password)
        val mixedPlainFirst = buildMixedZip(encryptedFirst = false, password = "custom_mix_pw")
        val lfhOffsets2 = findAllLocalHeaders(mixedPlainFirst)
        assertEquals(2, lfhOffsets2.size)
        val corruptedPlainFirst = mixedPlainFirst.clone().also { bytes ->
            // Entry 0's Data Descriptor sits right before Entry 1's Local File Header
            val ddCrcByte = lfhOffsets2[1] - 10
            bytes[ddCrcByte] = (bytes[ddCrcByte].toInt() xor 0xFF).toByte()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(corruptedPlainFirst, password = null).close()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(corruptedPlainFirst, password = charArrayOf()).close()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(corruptedPlainFirst, password = "wrong".toCharArray()).close()
        }
    }

    @Test
    fun zipDirectoryMetadataNormalizedEncryptedSizesAndStrictWinZipAe2CrcChecks() {
        // M-R05 (1): Valid explicit directory entry works; tampered directory metadata in Central Directory fails
        val zipWithDir = ByteArrayOutputStream().also { baos ->
            ZipArchiveOutputStream(baos).use { zos ->
                val dirEntry = ZipArchiveEntry("bundle/").apply {
                    method = ZipEntry.STORED
                    size = 0
                    crc = 0
                }
                zos.putArchiveEntry(dirEntry)
                zos.closeArchiveEntry()
                val fileBytes = synthBytes(81, 32)
                val fileEntry = ZipArchiveEntry("bundle/app-key-0001").apply {
                    method = ZipEntry.DEFLATED
                }
                zos.putArchiveEntry(fileEntry)
                zos.write(fileBytes)
                zos.closeArchiveEntry()
                val ivBytes = synthBytes(82, 16)
                val ivEntry = ZipArchiveEntry("bundle/app-iv-0001").apply {
                    method = ZipEntry.DEFLATED
                }
                zos.putArchiveEntry(ivEntry)
                zos.write(ivBytes)
                zos.closeArchiveEntry()
            }
        }.toByteArray()

        BinaryKeyBundleParser.parseArchiveUnified(zipWithDir, password = null).use { ok ->
            assertEquals(1, ok.mainKeys!!.scetoolKeys.size)
        }

        val firstCd = zipWithDir.indices.first { i ->
            i + 3 < zipWithDir.size &&
                zipWithDir[i] == 0x50.toByte() &&
                zipWithDir[i + 1] == 0x4B.toByte() &&
                zipWithDir[i + 2] == 0x01.toByte() &&
                zipWithDir[i + 3] == 0x02.toByte()
        }
        // Central Directory CRC is at +16..+19, uncompressedSize is at +24..+27
        val badDirCrcZip = zipWithDir.clone().also { it[firstCd + 16] = 0x42 }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(badDirCrcZip, password = null).close()
        }
        val badDirSizeZip = zipWithDir.clone().also { it[firstCd + 24] = 0x04 }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(badDirSizeZip, password = null).close()
        }

        // M-R05 (2): Tampering Central Directory compressedSize on encrypted ZipCrypto & WinZip AES entries must fail
        for (method in listOf(EncryptionMethod.ZIP_STANDARD, EncryptionMethod.AES)) {
            val encZip = createEncryptedZipBytes(
                entries = mapOf(
                    "app-key-0001" to synthBytes(81, 32),
                    "app-iv-0001" to synthBytes(82, 16),
                ),
                password = BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD,
                method = method,
            )
            val cdIdx = encZip.indices.first { i ->
                i + 3 < encZip.size &&
                    encZip[i] == 0x50.toByte() &&
                    encZip[i + 1] == 0x4B.toByte() &&
                    encZip[i + 2] == 0x01.toByte() &&
                    encZip[i + 3] == 0x02.toByte()
            }
            // Mutate Central Directory compressedSize (+20..+23) by +1
            val mutatedCompSize = encZip.clone().also { bytes ->
                bytes[cdIdx + 20] = ((bytes[cdIdx + 20].toInt() + 1) and 0xFF).toByte()
            }
            assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
                BinaryKeyBundleParser.parseArchiveUnified(mutatedCompSize, password = null).close()
            }
        }

        // M-R05 (3): WinZip AE-1 requires real CRC (crc == 0 rejected!), whereas WinZip AE-2 requires crc == 0
        val ae1Zip = ByteArrayOutputStream().also { baos ->
            Zip4jOutputStream(baos, BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD.toCharArray()).use { zos ->
                for ((path, payload) in mapOf("app-key-0001" to synthBytes(81, 32), "app-iv-0001" to synthBytes(82, 16))) {
                    val p = ZipParameters().apply {
                        fileNameInZip = path
                        compressionMethod = CompressionMethod.DEFLATE
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.AES
                        aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        aesVersion = AesVersion.ONE
                    }
                    zos.putNextEntry(p)
                    zos.write(payload)
                    zos.closeEntry()
                }
            }
        }.toByteArray()

        BinaryKeyBundleParser.parseArchiveUnified(ae1Zip, password = null).use { ok ->
            assertEquals(1, ok.mainKeys!!.scetoolKeys.size)
        }

        val ae1Cd = ae1Zip.indices.first { i ->
            i + 3 < ae1Zip.size &&
                ae1Zip[i] == 0x50.toByte() &&
                ae1Zip[i + 1] == 0x4B.toByte() &&
                ae1Zip[i + 2] == 0x01.toByte() &&
                ae1Zip[i + 3] == 0x02.toByte()
        }
        val ae1ZeroedCdCrc = ae1Zip.clone().also { bytes ->
            for (k in 0..3) bytes[ae1Cd + 16 + k] = 0
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(ae1ZeroedCdCrc, password = null).close()
        }
        // Zeroing BOTH Data Descriptor CRC and Central Directory CRC on WinZip AE-1 must also throw INVALID_BINARY_BUNDLE
        val ae1SecondLfh = ae1Zip.indices.drop(1).first { i ->
            i + 3 < ae1Zip.size &&
                ae1Zip[i] == 0x50.toByte() &&
                ae1Zip[i + 1] == 0x4B.toByte() &&
                ae1Zip[i + 2] == 0x03.toByte() &&
                ae1Zip[i + 3] == 0x04.toByte()
        }
        val ae1ZeroedBothCrcs = ae1Zip.clone().also { bytes ->
            for (k in 0..3) {
                bytes[ae1SecondLfh - 12 + k] = 0
                bytes[ae1Cd + 16 + k] = 0
            }
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(ae1ZeroedBothCrcs, password = null).close()
        }
    }

    @Test
    fun zipLocalVsCentralCompressionMethodAndWinZipAesMetadataMismatchesAreRejected() {
        val sampleEntries = linkedMapOf(
            "app-key-0001" to synthBytes(81, 32),
            "app-iv-0001" to synthBytes(82, 16),
        )

        fun firstLocalHeaderOffset(zip: ByteArray): Int = zip.indices.first { i ->
            i + 3 < zip.size &&
                zip[i] == 0x50.toByte() &&
                zip[i + 1] == 0x4B.toByte() &&
                zip[i + 2] == 0x03.toByte() &&
                zip[i + 3] == 0x04.toByte()
        }

        fun firstCentralHeaderOffset(zip: ByteArray): Int = zip.indices.first { i ->
            i + 3 < zip.size &&
                zip[i] == 0x50.toByte() &&
                zip[i + 1] == 0x4B.toByte() &&
                zip[i + 2] == 0x01.toByte() &&
                zip[i + 3] == 0x02.toByte()
        }

        fun readLe16(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

        fun writeLe16(bytes: ByteArray, offset: Int, value: Int) {
            bytes[offset] = (value and 0xFF).toByte()
            bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        fun findCentralAesExtraOffset(zip: ByteArray, cdOffset: Int): Int {
            val nameLen = readLe16(zip, cdOffset + 28)
            val extraLen = readLe16(zip, cdOffset + 30)
            var pos = cdOffset + 46 + nameLen
            val end = pos + extraLen
            while (pos + 4 <= end) {
                val headerId = readLe16(zip, pos)
                val dataSize = readLe16(zip, pos + 2)
                if (headerId == 0x9901 && dataSize == 7 && pos + 11 <= end) {
                    return pos
                }
                pos += 4 + dataSize
            }
            fail("Campo extra WinZip AES (0x9901) não encontrado no diretório central")
            return -1
        }

        // 1. Plain DEFLATE ZIP with Central Directory compression method exclusively altered DEFLATE (8) -> STORE (0)
        val plainDeflateZip = createPlainZipBytes(sampleEntries)
        BinaryKeyBundleParser.parseArchiveUnified(plainDeflateZip, password = null).use { ok ->
            assertEquals(1, ok.mainKeys!!.scetoolKeys.size)
        }
        val deflateLfh = firstLocalHeaderOffset(plainDeflateZip)
        val deflateCd = firstCentralHeaderOffset(plainDeflateZip)
        assertEquals(ZipEntry.DEFLATED, readLe16(plainDeflateZip, deflateLfh + 8))
        assertEquals(ZipEntry.DEFLATED, readLe16(plainDeflateZip, deflateCd + 10))
        val cdDeflateToStoreZip = plainDeflateZip.clone().also { bytes ->
            writeLe16(bytes, deflateCd + 10, ZipEntry.STORED)
        }
        assertEquals(ZipEntry.DEFLATED, readLe16(cdDeflateToStoreZip, deflateLfh + 8))
        assertEquals(ZipEntry.STORED, readLe16(cdDeflateToStoreZip, deflateCd + 10))
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(cdDeflateToStoreZip, password = null).close()
        }

        // 2. Plain STORE ZIP with Central Directory compression method exclusively altered STORE (0) -> DEFLATE (8)
        val plainStoreZip = ByteArrayOutputStream().also { baos ->
            ZipArchiveOutputStream(baos).use { zos ->
                for ((name, payload) in sampleEntries) {
                    val crc = java.util.zip.CRC32().apply { update(payload) }.value
                    val entry = ZipArchiveEntry(name).apply {
                        method = ZipEntry.STORED
                        size = payload.size.toLong()
                        compressedSize = payload.size.toLong()
                        setCrc(crc)
                    }
                    zos.putArchiveEntry(entry)
                    zos.write(payload)
                    zos.closeArchiveEntry()
                }
            }
        }.toByteArray()
        BinaryKeyBundleParser.parseArchiveUnified(plainStoreZip, password = null).use { ok ->
            assertEquals(1, ok.mainKeys!!.scetoolKeys.size)
        }
        val storeLfh = firstLocalHeaderOffset(plainStoreZip)
        val storeCd = firstCentralHeaderOffset(plainStoreZip)
        assertEquals(ZipEntry.STORED, readLe16(plainStoreZip, storeLfh + 8))
        assertEquals(ZipEntry.STORED, readLe16(plainStoreZip, storeCd + 10))
        val cdStoreToDeflateZip = plainStoreZip.clone().also { bytes ->
            writeLe16(bytes, storeCd + 10, ZipEntry.DEFLATED)
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(cdStoreToDeflateZip, password = null).close()
        }

        // 3. ZipCrypto encrypted ZIP with Central Directory compression method exclusively altered DEFLATE (8) -> STORE (0)
        val zipCryptoBytes = createEncryptedZipBytes(
            entries = sampleEntries,
            password = BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD,
            method = EncryptionMethod.ZIP_STANDARD,
        )
        val zcCd = firstCentralHeaderOffset(zipCryptoBytes)
        assertEquals(ZipEntry.DEFLATED, readLe16(zipCryptoBytes, zcCd + 10))
        val zcCdDeflateToStore = zipCryptoBytes.clone().also { bytes ->
            writeLe16(bytes, zcCd + 10, ZipEntry.STORED)
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(zcCdDeflateToStore, password = null).close()
        }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(
                zcCdDeflateToStore,
                password = BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD.toCharArray(),
            ).close()
        }

        // 4. WinZip AES (99) method and 0x9901 extra-field metadata mismatches between Local and Central headers
        val aesAe2Zip = createEncryptedZipBytes(
            entries = sampleEntries,
            password = BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD,
            method = EncryptionMethod.AES,
        )
        val aesLfh = firstLocalHeaderOffset(aesAe2Zip)
        val aesCd = firstCentralHeaderOffset(aesAe2Zip)
        val aesCdTlv = findCentralAesExtraOffset(aesAe2Zip, aesCd)
        assertEquals(99, readLe16(aesAe2Zip, aesLfh + 8))
        assertEquals(99, readLe16(aesAe2Zip, aesCd + 10))
        assertEquals(2, readLe16(aesAe2Zip, aesCdTlv + 4)) // AE-2
        assertEquals(3, aesAe2Zip[aesCdTlv + 8].toInt() and 0xFF) // AES-256
        assertEquals(ZipEntry.DEFLATED, readLe16(aesAe2Zip, aesCdTlv + 9)) // actual DEFLATE

        // 4a. Central Directory raw method altered 99 -> DEFLATE (8)
        val aesCdMethod8 = aesAe2Zip.clone().also { writeLe16(it, aesCd + 10, ZipEntry.DEFLATED) }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(aesCdMethod8, password = null).close()
        }

        // 4b. Local File Header raw method altered 99 -> DEFLATE (8) while keeping 0x9901 extra field
        val aesLocalMethod8 = aesAe2Zip.clone().also { writeLe16(it, aesLfh + 8, ZipEntry.DEFLATED) }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(aesLocalMethod8, password = null).close()
        }

        // 4c. Central Directory 0x9901 vendor version altered AE-2 (2) -> AE-1 (1)
        val aesCdVersionMismatch = aesAe2Zip.clone().also { writeLe16(it, aesCdTlv + 4, 1) }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(aesCdVersionMismatch, password = null).close()
        }

        // 4d. Central Directory 0x9901 strength altered AES-256 (3) -> AES-128 (1)
        val aesCdStrengthMismatch = aesAe2Zip.clone().also { it[aesCdTlv + 8] = 1 }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(aesCdStrengthMismatch, password = null).close()
        }

        // 4e. Central Directory 0x9901 actual compression method altered DEFLATE (8) -> STORE (0)
        val aesCdActualCompMismatch = aesAe2Zip.clone().also { writeLe16(it, aesCdTlv + 9, ZipEntry.STORED) }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(aesCdActualCompMismatch, password = null).close()
        }

        // 4f. WinZip AE-1 with Central Directory 0x9901 vendor version altered AE-1 (1) -> AE-2 (2)
        val aesAe1Zip = ByteArrayOutputStream().also { baos ->
            Zip4jOutputStream(baos, BinaryKeyBundleParser.DEFAULT_ARCHIVE_PASSWORD.toCharArray()).use { zos ->
                for ((path, payload) in sampleEntries) {
                    val p = ZipParameters().apply {
                        fileNameInZip = path
                        compressionMethod = CompressionMethod.DEFLATE
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.AES
                        aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        aesVersion = AesVersion.ONE
                    }
                    zos.putNextEntry(p)
                    zos.write(payload)
                    zos.closeEntry()
                }
            }
        }.toByteArray()
        val ae1Cd = firstCentralHeaderOffset(aesAe1Zip)
        val ae1CdTlv = findCentralAesExtraOffset(aesAe1Zip, ae1Cd)
        assertEquals(1, readLe16(aesAe1Zip, ae1CdTlv + 4))
        val ae1MutatedToAe2InCd = aesAe1Zip.clone().also { writeLe16(it, ae1CdTlv + 4, 2) }
        assertParseFailure(KeyParseErrorKind.INVALID_BINARY_BUNDLE) {
            BinaryKeyBundleParser.parseArchiveUnified(ae1MutatedToAe2InCd, password = null).close()
        }
    }

    private fun assertParseFailure(expected: KeyParseErrorKind, block: () -> Unit) {
        try {
            block()
            fail("Esperava KeyParseException($expected)")
        } catch (e: KeyParseException) {
            assertEquals(expected, e.kind)
        }
    }

    private fun findSevenZipCli(): String? {
        for (candidate in listOf("7z", "7zz", "7za")) {
            val ok = runCatching {
                val proc = ProcessBuilder(candidate, "i")
                    .redirectErrorStream(true)
                    .start()
                proc.inputStream.readBytes()
                proc.waitFor() == 0
            }.getOrDefault(false)
            if (ok) return candidate
        }
        return null
    }

    private fun runSevenZipCreate(bin: String, sourceDir: File, outArchive: File, password: String) {
        val proc = ProcessBuilder(
            bin,
            "a",
            "-t7z",
            "-mhe=on",
            "-mx=1",
            "-p$password",
            outArchive.absolutePath,
            ".",
        )
            .directory(sourceDir)
            .redirectErrorStream(true)
            .start()
        val out = String(proc.inputStream.readBytes(), StandardCharsets.UTF_8)
        val code = proc.waitFor()
        assertTrue("Falha ao criar 7z de teste (exit=$code): $out", code == 0 && outArchive.isFile)
    }
}
