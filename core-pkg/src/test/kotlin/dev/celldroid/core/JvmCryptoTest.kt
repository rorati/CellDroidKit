package dev.celldroid.core

import dev.celldroid.core.crypto.Aes128Cmac
import dev.celldroid.core.crypto.EcdsaSignature
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoConstants.hexToBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class JvmCryptoTest {
    private val engine = JvmPkgCryptoEngine()

    @Test
    fun cmacRfc4493Vectors() {
        val key = hexToBytes("2b7e151628aed2a6abf7158809cf4f3c")
        val msg = hexToBytes(
            "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e5130c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710",
        )
        assertEquals("bb1d6929e95937287fa37d129b756746", engine.aes128Cmac(key, ByteArray(0)).hex())
        assertEquals("070a16b46b4d4144f79bdd9dd04a287c", engine.aes128Cmac(key, msg, 0, 16).hex())
        assertEquals("dfa66747de9ae63030ca32611497c827", engine.aes128Cmac(key, msg, 0, 40).hex())
        assertEquals("51f0bebf7e3b9d92fc49741779363cfe", engine.aes128Cmac(key, msg, 0, 64).hex())
        // Streaming em pedaços irregulares produz o mesmo resultado
        val c = Aes128Cmac(key)
        c.update(msg, 0, 7); c.update(msg, 7, 9); c.update(msg, 16, 30); c.update(msg, 46, 18)
        assertEquals("51f0bebf7e3b9d92fc49741779363cfe", c.doFinal().hex())
    }

    @Test
    fun retailHeaderCmacRealVector() {
        // Primeiros 0x80 bytes de um pacote Finalizado real; CMAC esperado em hdr[0x80..0x90].
        val hdr = ByteArray(0x80)
        val fields = hexToBytes(
            "7f504b4780000001000000c000000008000000c0000000270000000005defac000000000000001800000000005def8e0",
        )
        fields.copyInto(hdr)
        "UP2054-NPUB30373_00-LIMBOGAMEPACK001".toByteArray().copyInto(hdr, 0x30)
        hexToBytes("7edc1d10095a981d6348afec31375567").copyInto(hdr, 0x60)
        hexToBytes("ce7e0e4f99cdef3ae06b2e4a8dc49de0").copyInto(hdr, 0x70)
        assertEquals("de0ed73506728e700e190fbf2023f8fe", engine.aes128Cmac(PkgCryptoConstants.GPKG_KEY_PS3, hdr).hex())
        assertEquals("a37631382fb3668c", engine.sha1(hdr).copyOfRange(12, 20).hex())
    }

    @Test
    fun debugKeystreamMatchesReferenceAndIsSeekable() {
        val qa = hexToBytes("be15a66fe91c5463be22cbbe401b6e32")
        val data = ByteArray(16 * 50).also { Random(5).nextBytes(it) }
        val full = data.clone().also { engine.xorDebugKeystream(qa, 0, it) }
        // Referência: SHA-1(qa[0..8] qa[0..8] qa[8..16] qa[8..16] 0*24 be64(i))[0..16]
        val sha = MessageDigest.getInstance("SHA-1")
        for (i in 0 until 50) {
            val buf = ByteArray(64)
            qa.copyInto(buf, 0, 0, 8); qa.copyInto(buf, 8, 0, 8); qa.copyInto(buf, 16, 8, 16); qa.copyInto(buf, 24, 8, 16)
            for (b in 0 until 8) buf[56 + b] = (i.toLong() ushr (56 - 8 * b)).toByte()
            val ks = sha.digest(buf)
            for (j in 0 until 16) assertEquals((data[i * 16 + j].toInt() xor ks[j].toInt()).toByte(), full[i * 16 + j])
        }
        // Acesso aleatório a partir do bloco 17
        val part = data.copyOfRange(17 * 16, 30 * 16).also { engine.xorDebugKeystream(qa, 17, it) }
        assertArrayEquals(full.copyOfRange(17 * 16, 30 * 16), part)
    }

    @Test
    fun aesCtrMatchesJceAndIsSeekable() {
        val key = PkgCryptoConstants.GPKG_KEY_PS3
        val iv = hexToBytes("fffffffffffffffffffffffffffffff0") // força carry de 128 bits
        val data = ByteArray(16 * 100 + 5).also { Random(9).nextBytes(it) }
        val jce = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }.doFinal(data)
        val ours = data.clone().also { engine.xorAes128Ctr(key, iv, 0, it) }
        assertArrayEquals(jce, ours)
        val part = data.copyOfRange(16 * 33, data.size).also { engine.xorAes128Ctr(key, iv, 33, it) }
        assertArrayEquals(jce.copyOfRange(16 * 33, data.size), part)
        // Decriptar = encriptar
        engine.xorAes128Ctr(key, iv, 0, ours)
        assertArrayEquals(data, ours)
    }

    @Test
    fun counterAdditionCarries() {
        val r = JvmPkgCryptoEngine.addCounter(hexToBytes("00000000000000000000ffffffffffff"), 1)
        assertEquals("00000000000000000001000000000000", r.hex())
    }

    @Test
    fun hanEcdsaSignAndVerify() {
        val hash = engine.sha1("conteúdo de teste".toByteArray())
        val sig = engine.hanEcdsaSign(hash)
        assertEquals(40, sig.toBytes40().size)
        assertTrue(engine.hanEcdsaVerify(hash, sig))
        val other = engine.sha1("outro".toByteArray())
        assertFalse(engine.hanEcdsaVerify(other, sig))
        val tampered = EcdsaSignature(sig.r, sig.s.clone().also { it[19] = (it[19] + 1).toByte() })
        assertFalse(engine.hanEcdsaVerify(hash, tampered))
        // Duas assinaturas do mesmo hash usam nonces diferentes e ambas verificam.
        val sig2 = engine.hanEcdsaSign(hash)
        assertFalse(sig == sig2)
        assertTrue(engine.hanEcdsaVerify(hash, sig2))
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
