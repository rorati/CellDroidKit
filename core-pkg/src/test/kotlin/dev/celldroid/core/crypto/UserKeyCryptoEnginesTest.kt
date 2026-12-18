package dev.celldroid.core.crypto

import dev.celldroid.core.license.EdatCryptoEngine
import dev.celldroid.core.license.EdatEncryptOptions
import dev.celldroid.core.license.NpdHeaderInspector
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.SelfInspector
import dev.celldroid.core.self.SelfSignOptions
import dev.celldroid.core.self.SelfSignerEngine
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.CancellationToken
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Testes com chaves sintéticas geradas matematicamente em tempo de execução (curva pública padrão
 * secp160r1 e bytes determinísticos gerados via código). Nenhuma chave real é embutida.
 */
class UserKeyCryptoEnginesTest {
    private val syntheticCurve = EcCurveParams(
        name = "test-secp160r1",
        p = bytesFromChunks("ffffffff", "ffffffff", "ffffffff", "ffffffff", "7fffffff"),
        a = bytesFromChunks("ffffffff", "ffffffff", "ffffffff", "ffffffff", "7ffffffc"),
        b = bytesFromChunks("1c97befc", "54bd7a8b", "65acf89f", "81d4d4ad", "c565fa45"),
        n = bytesFromChunks("0100000000000000000001f4c8f927aed3ca752257"),
        gx = bytesFromChunks("4a96b568", "8ef57328", "46646989", "68c38bb9", "13cbfc82"),
        gy = bytesFromChunks("23a62855", "3168947d", "59dcc912", "04235137", "7ac5fb32"),
    )

    private fun buildSyntheticKeySet(): UserKeySet {
        val erk = ByteArray(32) { (0x11 + it).toByte() }
        val riv = ByteArray(16) { (0x51 + it).toByte() }
        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val pub = GenericEcdsa160.derivePublicKey(syntheticCurve, priv)
        val devKlic = ByteArray(16) { (0x71 + it).toByte() }
        val c00Seed = ByteArray(16) { (0x91 + it).toByte() }
        return UserKeySet(
            scetoolKeys = listOf(
                ScetoolKeyEntry(
                    name = "synth_app_entry",
                    keyType = "SELF",
                    selfType = "APP",
                    erk = erk,
                    riv = riv,
                    pub = pub,
                    priv = priv,
                    ctype = 7,
                ),
            ),
            curves = mapOf(7 to syntheticCurve),
            npdrmKeys = mapOf(
                UserKeySet.KEY_EDAT_DEV_KLIC to devKlic,
                UserKeySet.KEY_EDAT_C00_SEED to c00Seed,
            ),
        )
    }

    @Test
    fun parserRoundTripsAndNeverExposesSecretsInToString() {
        val original = buildSyntheticKeySet()
        val (keysText, curvesText) = ScetoolKeyParser.serialize(original)
        val parsed = ScetoolKeyParser.parse(keysText, curvesText)
        assertEquals(1, parsed.scetoolKeys.size)
        assertEquals(1, parsed.curves.size)
        assertTrue(parsed.capabilities().contains(KeyCapability.SIGN_SELF))
        assertTrue(parsed.capabilities().contains(KeyCapability.ENCRYPT_EDAT))
        assertTrue(parsed.capabilities().contains(KeyCapability.CREATE_C00_EDAT))
        assertFalse(parsed.toString().contains("111213"))
        assertFalse(parsed.scetoolKeys.first().toString().contains("111213"))
        parsed.clear()
        assertTrue(parsed.scetoolKeys.first().erk!!.all { it == 0.toByte() })
    }

    @Test
    fun genericEcdsaSignVerifyAndRejectsTamperedDigest() {
        val keySet = buildSyntheticKeySet()
        val entry = keySet.scetoolKeys.first()
        val digest = JvmPkgCryptoEngine().sha1("hello celldroid".toByteArray())
        val sig = GenericEcdsa160.sign(syntheticCurve, entry.priv!!, digest, SecureRandom())
        assertTrue(GenericEcdsa160.verify(syntheticCurve, entry.pub!!, digest, sig))
        val altered = digest.clone().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        assertFalse(GenericEcdsa160.verify(syntheticCurve, entry.pub!!, altered, sig))
    }

    @Test
    fun selfSignerRoundTripsRejectsTamperingAndCleansUpOnCancel() {
        val dir = Files.createTempDirectory("cd_self_test").toFile()
        try {
            val elf = File(dir, "input.elf")
            val elfBytes = ByteArray(1024)
            elfBytes[0] = 0x7F; elfBytes[1] = 'E'.code.toByte(); elfBytes[2] = 'L'.code.toByte(); elfBytes[3] = 'F'.code.toByte()
            SecureRandom().nextBytes(elfBytes.also { it[0] = 0x7F })
            elfBytes[0] = 0x7F; elfBytes[1] = 'E'.code.toByte(); elfBytes[2] = 'L'.code.toByte(); elfBytes[3] = 'F'.code.toByte()
            elf.writeBytes(elfBytes)

            val keySet = buildSyntheticKeySet()
            val signer = SelfSignerEngine()
            val outSelf = File(dir, "EBOOT.BIN")
            val signRes = signer.signElfToSelf(elf, outSelf, keySet, SelfSignOptions(preferredSelfType = "APP"))
            assertEquals(elfBytes.size.toLong(), signRes.payloadSize)
            assertEquals("synth_app_entry", signRes.keyEntryName)
            val inspected = SelfInspector.inspectFile(outSelf)
            assertEquals(BinaryKind.SELF, inspected.kind)

            val decrypted = File(dir, "out.elf")
            signer.decryptSelfToElf(outSelf, decrypted, keySet)
            assertArrayEquals(elfBytes, decrypted.readBytes())

            // Tampering test
            val tampered = File(dir, "tampered.bin")
            val raw = outSelf.readBytes()
            raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xAA).toByte()
            tampered.writeBytes(raw)
            try {
                signer.decryptSelfToElf(tampered, File(dir, "bad.elf"), keySet)
                fail("Esperava SecurityException em SELF adulterado")
            } catch (_: SecurityException) {
                assertFalse(File(dir, "bad.elf").exists())
            }

            // Missing key test
            try {
                signer.signElfToSelf(elf, File(dir, "nokey.bin"), UserKeySet())
                fail("Esperava IllegalStateException sem chaves")
            } catch (_: IllegalStateException) {
                assertFalse(File(dir, "nokey.bin").exists())
            }

            // Missing curve must fail closed when signature verification is required
            val curveLessSet = UserKeySet(
                scetoolKeys = listOf(keySet.scetoolKeys.first().deepCopy()),
                curves = emptyMap(),
            )
            try {
                signer.decryptSelfToElf(outSelf, File(dir, "nocurve.elf"), curveLessSet, SelfSignOptions(verifySignatureOnDecrypt = true))
                fail("Esperava SecurityException sem curva para verificação")
            } catch (_: SecurityException) {
                assertFalse(File(dir, "nocurve.elf").exists())
            }

            // Cancel test
            val cancelToken = AtomicCancellationToken().apply { cancel() }
            val cancelledOut = File(dir, "cancelled.bin")
            try {
                signer.signElfToSelf(
                    elf,
                    cancelledOut,
                    keySet,
                    cancellation = cancelToken,
                )
                fail("Esperava cancelamento")
            } catch (_: Exception) {
                assertFalse(cancelledOut.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun edatEngineRoundTripsVerifiesNpdHeaderRejectsTamperingAndBuildsC00() {
        val dir = Files.createTempDirectory("cd_edat_test").toFile()
        try {
            val plain = File(dir, "data.bin")
            val plainBytes = ByteArray(40_000) { (it * 31 + 7).toByte() }
            plain.writeBytes(plainBytes)

            val keySet = buildSyntheticKeySet()
            val engine = EdatCryptoEngine()
            val enc = File(dir, "data.edat")
            val encRes = engine.encrypt(
                plain,
                enc,
                keySet,
                EdatEncryptOptions(contentId = "UP0001-TEST00001_00-0000000000000001", version = 3, isSdat = false),
            )
            assertEquals(3, encRes.blockCount)
            val npd = NpdHeaderInspector.inspectFile(enc)
            assertEquals("UP0001-TEST00001_00-0000000000000001", npd.contentId)
            assertEquals(plainBytes.size.toLong(), npd.payloadSize)
            assertFalse(npd.isSdat)

            val dec = File(dir, "data_dec.bin")
            engine.decrypt(enc, dec, keySet)
            assertArrayEquals(plainBytes, dec.readBytes())

            // Tampering
            val bad = File(dir, "bad.edat")
            val raw = enc.readBytes()
            raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0x0F).toByte()
            bad.writeBytes(raw)
            try {
                engine.decrypt(bad, File(dir, "bad.bin"), keySet)
                fail("Esperava SecurityException em EDAT adulterado")
            } catch (_: SecurityException) {
                assertFalse(File(dir, "bad.bin").exists())
            }

            // C00 round-trip with BOTH edat_dev_klic and edat_c00_seed present
            val c00 = File(dir, "C00.EDAT")
            engine.createC00Edat("UP0001-TEST00001_00-0000000000000001", c00, keySet)
            assertTrue(c00.isFile && c00.length() > 128L)
            val c00Info = NpdHeaderInspector.inspectFile(c00)
            assertEquals(16L, c00Info.payloadSize)
            val c00Dec = File(dir, "C00_dec.bin")
            engine.decrypt(c00, c00Dec, keySet)
            assertEquals(16L, c00Dec.length())

            // Non-overlapping CTR keystream across identical plaintext blocks (regression test)
            val repeatedPlain = File(dir, "repeat.bin")
            repeatedPlain.writeBytes(ByteArray(0x8000) { 0x5A })
            val repeatedEnc = File(dir, "repeat.edat")
            engine.encrypt(
                repeatedPlain,
                repeatedEnc,
                keySet,
                EdatEncryptOptions(contentId = "UP0001-TEST00001_00-0000000000000001", version = 3, blockSize = 0x4000),
            )
            val encRaw = repeatedEnc.readBytes()
            val dataStart = NpdHeaderInspector.HEADER_SIZE + 2 * 16
            val block0 = encRaw.copyOfRange(dataStart, dataStart + 0x4000)
            val block1 = encRaw.copyOfRange(dataStart + 0x4000, dataStart + 0x8000)
            assertFalse("Blocos CTR idênticos indicam sobreposição de nonce!", block0.contentEquals(block1))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun explicitMissingCtypeFailsClosedAndParserThrowsTypedKeyParseException() {
        val validSet = buildSyntheticKeySet()
        val entryWithMissingCurve = ScetoolKeyEntry(
            name = "missing_curve_entry",
            keyType = "SELF",
            selfType = "APP",
            erk = validSet.scetoolKeys.first().erk!!.clone(),
            riv = validSet.scetoolKeys.first().riv!!.clone(),
            pub = validSet.scetoolKeys.first().pub!!.clone(),
            priv = validSet.scetoolKeys.first().priv!!.clone(),
            ctype = 99,
        )
        val mismatchedSet = UserKeySet(
            scetoolKeys = listOf(entryWithMissingCurve),
            curves = mapOf(7 to syntheticCurve),
        )
        assertEquals(null, mismatchedSet.findSelfSigningKey())
        assertFalse(KeyCapability.SIGN_SELF in mismatchedSet.capabilities())

        val dir = Files.createTempDirectory("cd_ctype_failclosed").toFile()
        try {
            val elf = File(dir, "in.elf")
            val elfBytes = ByteArray(128) { it.toByte() }.also {
                it[0] = 0x7F
                it[1] = 'E'.code.toByte()
                it[2] = 'L'.code.toByte()
                it[3] = 'F'.code.toByte()
            }
            elf.writeBytes(elfBytes)
            val signer = SelfSignerEngine()
            val signed = File(dir, "signed.self")
            signer.signElfToSelf(elf, signed, validSet)

            try {
                signer.decryptSelfToElf(
                    signed,
                    File(dir, "out.elf"),
                    mismatchedSet,
                    SelfSignOptions(verifySignatureOnDecrypt = true),
                )
                fail("Esperava SecurityException quando ctype explícito não existe nas curvas")
            } catch (_: SecurityException) {
                assertFalse(File(dir, "out.elf").exists())
            }
        } finally {
            dir.deleteRecursively()
        }

        fun assertParseError(expected: KeyParseErrorKind, block: () -> Unit) {
            try {
                block()
                fail("Esperava KeyParseException($expected)")
            } catch (e: KeyParseException) {
                assertEquals(expected, e.kind)
                assertTrue(IllegalArgumentException::class.java.isInstance(e))
            }
        }

        assertParseError(KeyParseErrorKind.INVALID_HEX) {
            ScetoolKeyParser.parse("idps=ZZZZ")
        }
        assertParseError(KeyParseErrorKind.INVALID_RAP_LENGTH) {
            ScetoolKeyParser.parse("rap:UP0001-TEST00001_00-0000000000000001=0011")
        }
        assertParseError(KeyParseErrorKind.INVALID_KLIC_LENGTH) {
            ScetoolKeyParser.parse("klic:UP0001-TEST00001_00-0000000000000001=0011")
        }
        assertParseError(KeyParseErrorKind.INVALID_KEY_LENGTH) {
            ScetoolKeyParser.parse("${UserKeySet.KEY_EDAT_DEV_KLIC}=0011")
        }
        assertParseError(KeyParseErrorKind.INVALID_CTYPE) {
            ScetoolKeyParser.parse("[bad_ctype]\nerk=00112233445566778899aabbccddeeff\nriv=00112233445566778899aabbccddeeff\nctype=abc")
        }
        assertParseError(KeyParseErrorKind.INVALID_CTYPE) {
            ScetoolKeyParser.parse("[neg_ctype]\nerk=00112233445566778899aabbccddeeff\nriv=00112233445566778899aabbccddeeff\nctype=-1")
        }
        assertParseError(KeyParseErrorKind.INVALID_CTYPE) {
            ScetoolKeyParser.parse("[bad_hex_ctype]\nerk=00112233445566778899aabbccddeeff\nriv=00112233445566778899aabbccddeeff\nctype=0xZZ")
        }
        val hexCtypeParsed = ScetoolKeyParser.parse(
            "[hex_ctype]\nerk=00112233445566778899aabbccddeeff\nriv=00112233445566778899aabbccddeeff\nctype=0x07",
        )
        assertEquals(7, hexCtypeParsed.scetoolKeys.single().ctype)

        // ctype == null must accept a single curve, and reject ambiguously when >1 curves exist
        val nullCtypeEntry = ScetoolKeyEntry(
            name = "null_ctype_entry",
            keyType = "SELF",
            selfType = "APP",
            erk = validSet.scetoolKeys.first().erk!!.clone(),
            riv = validSet.scetoolKeys.first().riv!!.clone(),
            pub = validSet.scetoolKeys.first().pub!!.clone(),
            priv = validSet.scetoolKeys.first().priv!!.clone(),
            ctype = null,
        )
        val singleCurveSet = UserKeySet(
            scetoolKeys = listOf(nullCtypeEntry.deepCopy()),
            curves = mapOf(7 to syntheticCurve.deepCopy()),
        )
        assertTrue(KeyCapability.SIGN_SELF in singleCurveSet.capabilities())
        assertEquals("test-secp160r1", singleCurveSet.findSelfSigningKey()?.second?.name)

        val multiCurveSet = UserKeySet(
            scetoolKeys = listOf(nullCtypeEntry.deepCopy()),
            curves = mapOf(
                7 to syntheticCurve.deepCopy(),
                8 to syntheticCurve.deepCopy(),
            ),
        )
        assertFalse(KeyCapability.SIGN_SELF in multiCurveSet.capabilities())
        assertEquals(null, multiCurveSet.findSelfSigningKey())

        val ambigDir = Files.createTempDirectory("cd_ambig_ctype").toFile()
        try {
            val elf = File(ambigDir, "in.elf")
            val elfBytes = ByteArray(128) { it.toByte() }.also {
                it[0] = 0x7F
                it[1] = 'E'.code.toByte()
                it[2] = 'L'.code.toByte()
                it[3] = 'F'.code.toByte()
            }
            elf.writeBytes(elfBytes)
            val signer = SelfSignerEngine()
            val signed = File(ambigDir, "signed.self")
            signer.signElfToSelf(elf, signed, validSet)
            try {
                signer.decryptSelfToElf(
                    signed,
                    File(ambigDir, "ambig.elf"),
                    multiCurveSet,
                    SelfSignOptions(verifySignatureOnDecrypt = true),
                )
                fail("Esperava SecurityException quando ctype == null e há múltiplas curvas")
            } catch (_: SecurityException) {
                assertFalse(File(ambigDir, "ambig.elf").exists())
            }
        } finally {
            ambigDir.deleteRecursively()
        }
    }

    private fun bytesFromChunks(vararg chunks: String): ByteArray {
        val hex = chunks.joinToString("")
        return ScetoolKeyParser.decodeHexStrict(hex)
    }
}
