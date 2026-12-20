package dev.celldroid.kit.crypto

import dev.celldroid.core.crypto.BinaryKeyBundleParser
import dev.celldroid.core.crypto.EcCurveParams
import dev.celldroid.core.crypto.GenericEcdsa160
import dev.celldroid.core.crypto.KeyCapability
import dev.celldroid.core.crypto.KeyParseErrorKind
import dev.celldroid.core.crypto.KeyParseException
import dev.celldroid.core.crypto.ScetoolKeyEntry
import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UserKeySet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UserKeyVaultTest {
    private fun hexBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private val syntheticCurve = EcCurveParams(
        name = "test-secp160r1",
        p = hexBytes("ffffffffffffffffffffffffffffffff7fffffff"),
        a = hexBytes("ffffffffffffffffffffffffffffffff7ffffffc"),
        b = hexBytes("1c97befc54bd7a8b65acf89f81d4d4adc565fa45"),
        n = hexBytes("0100000000000000000001f4c8f927aed3ca752257"),
        gx = hexBytes("4a96b5688ef573284664698968c38bb913cbfc82"),
        gy = hexBytes("23a628553168947d59dcc912042351377ac5fb32"),
    )

    @Test
    fun sequentialImportsDeepCopyWithoutZeroingExistingKeysOrCurves() {
        val vault = InMemoryUserKeyVault()
        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val pub = GenericEcdsa160.derivePublicKey(syntheticCurve, priv)
        val keysOnly = UserKeySet(
            scetoolKeys = listOf(
                ScetoolKeyEntry(
                    name = "app_entry",
                    erk = ByteArray(32) { (0x10 + it).toByte() },
                    riv = ByteArray(16) { (0x40 + it).toByte() },
                    pub = pub,
                    priv = priv,
                    ctype = 7,
                ),
            ),
        )
        val (keysText, _) = ScetoolKeyParser.serialize(keysOnly)
        val (_, curvesText) = ScetoolKeyParser.serialize(UserKeySet(curves = mapOf(7 to syntheticCurve)))

        vault.saveRawPayload(keysText, null)
        val afterCurves = vault.saveRawPayload("", curvesText)
        assertEquals(1, afterCurves.scetoolEntryCount)
        assertEquals(1, afterCurves.curveCount)
        assertTrue(KeyCapability.SIGN_SELF in afterCurves.capabilities)

        val loaded = vault.load()!!
        try {
            val entry = loaded.scetoolKeys.single()
            assertTrue(entry.erk!!.any { it != 0.toByte() })
            assertTrue(entry.riv!!.any { it != 0.toByte() })
            assertTrue(entry.priv!!.any { it != 0.toByte() })
        } finally {
            loaded.clear()
        }
    }

    @Test
    fun explicitMissingCtypeInVaultDoesNotFallbackToUnrelatedCurve() {
        val vault = InMemoryUserKeyVault()
        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val pub = GenericEcdsa160.derivePublicKey(syntheticCurve, priv)
        val keysOnly = UserKeySet(
            scetoolKeys = listOf(
                ScetoolKeyEntry(
                    name = "app_entry_wrong_ctype",
                    erk = ByteArray(32) { (0x10 + it).toByte() },
                    riv = ByteArray(16) { (0x40 + it).toByte() },
                    pub = pub,
                    priv = priv,
                    ctype = 42,
                ),
            ),
        )
        val (keysText, _) = ScetoolKeyParser.serialize(keysOnly)
        val (_, curvesText) = ScetoolKeyParser.serialize(UserKeySet(curves = mapOf(7 to syntheticCurve)))

        val status = vault.saveRawPayload(keysText, curvesText)
        assertFalse(KeyCapability.SIGN_SELF in status.capabilities)
        val loaded = vault.load()!!
        try {
            assertNull(loaded.findSelfSigningKey())
        } finally {
            loaded.clear()
        }
    }

    @Test
    fun mergedVaultExceedingFourMibIsRejectedBeforeReplacingExistingVault() {
        val vault = InMemoryUserKeyVault()
        val erkHex = "11".repeat(32)
        val rivHex = "22".repeat(16)
        val pubHex = "33".repeat(40)
        val privHex = "44".repeat(21)

        fun buildPayload(prefix: String, count: Int): String = buildString(count * 260) {
            for (i in 0 until count) {
                append('[').append(prefix).append('_').append(i).append("]\n")
                append("type=SELF\n")
                append("revision=0x0010\n")
                append("version=0x0001000000000000\n")
                append("self_type=APP\n")
                append("ctype=7\n")
                append("erk=").append(erkHex).append('\n')
                append("riv=").append(rivHex).append('\n')
                append("pub=").append(pubHex).append('\n')
                append("priv=").append(privHex).append("\n\n")
            }
        }

        // Batch 1 is ~2.8 MiB (< 4 MiB limit), so initial import succeeds.
        val batch1 = buildPayload("valid_batch_a", 11_000)
        assertTrue(batch1.length < ScetoolKeyParser.MAX_INPUT_CHARS)
        val initialStatus = vault.saveRawPayload(batch1, null)
        assertEquals(11_000, initialStatus.scetoolEntryCount)

        // Batch 2 is also ~2.8 MiB individually (< 4 MiB), but merging Batch 1 + Batch 2 exceeds 4 MiB.
        val batch2 = buildPayload("overflow_batch_b", 11_000)
        assertTrue(batch2.length < ScetoolKeyParser.MAX_INPUT_CHARS)
        try {
            vault.saveRawPayload(batch2, null)
            fail("Esperava KeyParseException(KEYS_TOO_LARGE) ao ultrapassar 4 MiB após mesclagem")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.KEYS_TOO_LARGE, e.kind)
        }

        // Existing vault contents and status must remain completely intact.
        assertEquals(11_000, vault.status().scetoolEntryCount)
        val preserved = vault.load()!!
        try {
            assertEquals(11_000, preserved.scetoolKeys.size)
            assertEquals("valid_batch_a_0", preserved.scetoolKeys.first().name)
            assertFalse(preserved.scetoolKeys.any { it.name.startsWith("overflow_batch_b") })
        } finally {
            preserved.clear()
        }

        // Corrupted vault rejects imports until clear() is invoked
        vault.corrupted = true
        assertTrue(vault.status().corrupted)
        assertNull(vault.load())
        try {
            vault.saveRawPayload("idps=00112233445566778899aabbccddeeff", null)
            fail("Esperava IllegalStateException com cofre corrompido")
        } catch (_: IllegalStateException) {
        }
        vault.clear()
        assertFalse(vault.status().corrupted)
        assertTrue(vault.saveRawPayload("idps=00112233445566778899aabbccddeeff", null).hasIdps)
    }

    @Test
    fun saveKeySetMergesWithExistingAndEnforcesVaultGuards() {
        val vault = InMemoryUserKeyVault()
        vault.saveRawPayload("idps=00112233445566778899aabbccddeeff", null)

        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val pub = GenericEcdsa160.derivePublicKey(syntheticCurve, priv)
        val rec = ByteArray(BinaryKeyBundleParser.CURVE_RECORD_BYTES)
        syntheticCurve.p.copyInto(rec, 0)
        syntheticCurve.a.copyInto(rec, 20)
        syntheticCurve.b.copyInto(rec, 40)
        syntheticCurve.n.copyInto(rec, 60 + (21 - syntheticCurve.n.size))
        syntheticCurve.gx.copyInto(rec, 81)
        syntheticCurve.gy.copyInto(rec, 101)
        val table = ByteArray(BinaryKeyBundleParser.STANDARD_CURVES_TABLE_BYTES) { 0xFF.toByte() }
        rec.map { ((it.toInt() and 0xFF) xor 0xFF).toByte() }.toByteArray()
            .copyInto(table, 7 * BinaryKeyBundleParser.CURVE_RECORD_BYTES)
        val ctypeBuf = ByteArray(4).also { it[3] = 7 }

        val parsed = BinaryKeyBundleParser.parseBinaryEntries(
            mapOf(
                "curves" to table,
                "app-key-0001" to ByteArray(32) { (0x10 + it).toByte() },
                "app-iv-0001" to ByteArray(16) { (0x40 + it).toByte() },
                "app-pub-0001" to pub,
                "app-priv-0001" to priv,
                "app-ctype-0001" to ctypeBuf,
            ),
        )
        try {
            val st = vault.saveKeySet(parsed)
            assertTrue(st.hasIdps)
            assertEquals(1, st.scetoolEntryCount)
            assertEquals(1, st.curveCount)
            assertTrue(KeyCapability.DECRYPT_SELF in st.capabilities)
            assertTrue(KeyCapability.SIGN_SELF in st.capabilities)
        } finally {
            parsed.clear()
        }

        vault.corrupted = true
        val blocked = UserKeySet(idps = ByteArray(16) { 0x55 })
        try {
            vault.saveKeySet(blocked)
            fail("Esperava IllegalStateException ao importar em cofre corrompido")
        } catch (_: IllegalStateException) {
            // esperado
        } finally {
            blocked.clear()
        }
    }

    @Test
    fun sequentialMergeDropsIncompatiblePrivateKeyBeforeAdvertisingSignCapability() {
        val vault = InMemoryUserKeyVault()
        val priv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val validPub = GenericEcdsa160.derivePublicKey(syntheticCurve, priv)
        val badPriv = ByteArray(21) { if (it == 0) 0 else (0x11 + it).toByte() }

        // First import key entry without curves: priv cannot be checked yet
        val keyOnly = UserKeySet(
            scetoolKeys = listOf(
                ScetoolKeyEntry(
                    name = "seq_mismatch",
                    erk = ByteArray(32) { (0x10 + it).toByte() },
                    riv = ByteArray(16) { (0x40 + it).toByte() },
                    pub = validPub,
                    priv = badPriv,
                    ctype = 7,
                ),
            ),
        )
        val (kTxt, _) = ScetoolKeyParser.serialize(keyOnly)
        val (_, cTxt) = ScetoolKeyParser.serialize(UserKeySet(curves = mapOf(7 to syntheticCurve)))
        vault.saveRawPayload(kTxt, null)

        // Importing the matching curve later must sanitize and drop only the mismatched priv
        val mergedStatus = vault.saveRawPayload("", cTxt)
        assertTrue(KeyCapability.DECRYPT_SELF in mergedStatus.capabilities)
        assertFalse(KeyCapability.SIGN_SELF in mergedStatus.capabilities)
        val loaded = vault.load()!!
        try {
            val entry = loaded.scetoolKeys.single()
            assertNull(entry.priv)
            assertTrue(entry.canDecrypt())
        } finally {
            loaded.clear()
        }
    }
}
