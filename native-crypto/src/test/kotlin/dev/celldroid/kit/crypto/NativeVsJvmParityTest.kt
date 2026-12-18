package dev.celldroid.kit.crypto

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.crypto.PkgCryptoConstants.hexToBytes
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.crypto.StreamingAes128Cmac
import dev.celldroid.core.crypto.StreamingSha1
import dev.celldroid.core.crypto.StreamingSha256
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

class NativeVsJvmParityTest {
    private val jvm = JvmPkgCryptoEngine()
    private lateinit var native: NativeCryptoEngine

    @Before
    fun loadNativeEngine() {
        assumeTrue("Biblioteca nativa indisponível", NativeCryptoEngine.isLoaded())
        native = checkNotNull(NativeCryptoEngine.createOrNull(threads = 4))
    }

    @Test
    fun sha1() {
        val data = bytes(LARGE + 16)
        for (length in listOf(0, 3, 64, 77, LARGE)) {
            assertArrayEquals(jvm.sha1(data, 7, length), native.sha1(data, 7, length))
        }
    }

    @Test
    fun sha256AndStreamingMatchJvm() {
        val data = bytes(LARGE + 333)
        for (length in listOf(0, 3, 55, 56, 64, 77, LARGE)) {
            assertArrayEquals(jvm.sha256(data, 7, length), native.sha256(data, 7, length))
        }
        val factories = listOf<Pair<String, () -> StreamingSha256>>(
            jvm.engineName to { jvm.newStreamingSha256() },
            native.engineName to { native.newStreamingSha256() },
            "C11-SHA256" to { NativeStreamingSha256() },
        )
        for ((name, factory) in factories) {
            val streaming = factory()
            val reference = jvm.newStreamingSha256()
            var offset = 0
            var step = 1
            var useDirect = false
            while (offset < data.size) {
                val n = minOf(step, data.size - offset)
                if (useDirect) {
                    val buffer = ByteBuffer.allocateDirect(n + 9)
                    buffer.position(4)
                    buffer.put(data, offset, n)
                    buffer.position(4).limit(4 + n + 2)
                    streaming.updateDirect(buffer, n)
                    assertEquals(name, 4, buffer.position())
                    assertEquals(name, 4 + n + 2, buffer.limit())
                } else {
                    streaming.update(data, offset, n)
                }
                reference.update(data, offset, n)
                offset += n
                step = step * 5 + 3
                useDirect = !useDirect
                assertArrayEquals(name, reference.snapshotDigest(), streaming.snapshotDigest())
            }
            assertArrayEquals(name, jvm.sha256(data), streaming.doFinal())
            streaming.update("abc".encodeToByteArray())
            assertArrayEquals(
                hexToBytes("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),
                streaming.doFinal(),
            )
        }
        val readOnly = ByteBuffer.wrap(data).asReadOnlyBuffer()
        for ((_, factory) in factories) {
            val viaReadOnly = factory().apply { updateDirect(readOnly, 1000) }.doFinal()
            assertArrayEquals(jvm.sha256(data, 0, 1000), viaReadOnly)
            assertEquals(0, readOnly.position())
        }
    }

    @Test
    fun debugKeystreamArraysAndDirectBuffers() {
        val qa = bytes(16)
        for ((block, length) in listOf(0x12_3456_789AL to 37, 0x6F_1234_5678L to LARGE)) {
            assertXorParity(length,
                array = { data, offset -> xorDebugKeystream(qa, block, data, offset, length) },
                direct = { buffer -> xorDebugKeystreamDirect(qa, block, buffer, length) },
            )
        }
    }

    @Test
    fun aesCtrArraysAndDirectBuffersIncludingCounterWrap() {
        val key = bytes(16)
        val iv = bytes(16).reversedArray()
        val nearWrap = hexToBytes("fffffffffffffffffffffffffffffff0")
        for ((counter, block, length) in listOf(
            Triple(iv, 0x12_3456_789AL, 37),
            Triple(iv, 0x6F_1234_5678L, LARGE),
            Triple(nearWrap, 14L, LARGE), // carry durante o incremento
            Triple(nearWrap, 17L, 37), // carry na soma do bloco inicial
        )) {
            assertXorParity(length,
                array = { data, offset -> xorAes128Ctr(key, counter, block, data, offset, length) },
                direct = { buffer -> xorAes128CtrDirect(key, counter, block, buffer, length) },
            )
        }
    }

    @Test
    fun cmacAcrossBlockBoundariesAndRealHeader() {
        val data = bytes(90)
        val key = bytes(16)
        for (length in listOf(0, 7, 16, 32, 49)) {
            assertArrayEquals(jvm.aes128Cmac(key, data, 5, length), native.aes128Cmac(key, data, 5, length))
        }

        val header = realHeader()
        val expected = hexToBytes("de0ed73506728e700e190fbf2023f8fe")
        val headerKey = PkgCryptoConstants.GPKG_KEY_PS3
        assertArrayEquals(expected, jvm.aes128Cmac(headerKey, header))
        assertArrayEquals(expected, native.aes128Cmac(headerKey, header))
    }

    @Test
    fun streamingSha1ArraysDirectAndSnapshotMatchJvm() {
        val data = bytes(LARGE + 333)
        // Fluxo do motor (C11 com hardware ou provedor da plataforma) e o fluxo C11 explícito.
        val factories = listOf<Pair<String, () -> StreamingSha1>>(
            jvm.engineName to { jvm.newStreamingSha1() },
            native.engineName to { native.newStreamingSha1() },
            "C11" to { NativeStreamingSha1() },
        )
        for ((name, factory) in factories) {
            val streaming = factory()
            val reference = jvm.newStreamingSha1()
            var offset = 0
            var step = 1
            var useDirect = false
            while (offset < data.size) {
                val n = minOf(step, data.size - offset)
                if (useDirect) {
                    val buffer = ByteBuffer.allocateDirect(n + 9)
                    buffer.position(4)
                    buffer.put(data, offset, n)
                    buffer.position(4).limit(4 + n + 2)
                    streaming.updateDirect(buffer, n)
                    assertEquals(name, 4, buffer.position())
                    assertEquals(name, 4 + n + 2, buffer.limit())
                } else {
                    streaming.update(data, offset, n)
                }
                reference.update(data, offset, n)
                offset += n
                step = step * 5 + 3
                useDirect = !useDirect
                assertArrayEquals(name, reference.snapshotDigest(), streaming.snapshotDigest())
            }
            assertArrayEquals(name, jvm.sha1(data), streaming.doFinal())
            // Reiniciado após doFinal.
            streaming.update("abc".encodeToByteArray())
            assertArrayEquals(hexToBytes("a9993e364706816aba3e25717850c26c9cd0d89d"), streaming.doFinal())
        }
        // Buffer de heap somente leitura também é aceito (caminho de cópia).
        val readOnly = ByteBuffer.wrap(data).asReadOnlyBuffer()
        for ((_, factory) in factories) {
            val viaReadOnly = factory().apply { updateDirect(readOnly, 1000) }.doFinal()
            assertArrayEquals(jvm.sha1(data, 0, 1000), viaReadOnly)
            assertEquals(0, readOnly.position())
        }
    }

    @Test
    fun streamingCmacAcrossCutsDirectBuffersAndRealHeader() {
        val data = bytes(LARGE + 21)
        val key = bytes(16)
        val expectedLarge = jvm.aes128Cmac(key, data)
        assertArrayEquals(expectedLarge, native.aes128Cmac(key, data))
        val factories = listOf<Pair<String, () -> StreamingAes128Cmac>>(
            jvm.engineName to { jvm.newStreamingAes128Cmac(key) },
            native.engineName to { native.newStreamingAes128Cmac(key) },
            "C11" to { NativeStreamingAes128Cmac(key) },
        )
        for ((name, factory) in factories) {
            val cmac = factory()
            // Todos os cortes em duas partes de até 49 bytes (cruzando fronteiras de 16 bytes).
            for (length in listOf(0, 1, 15, 16, 17, 32, 33, 48, 49)) {
                val expected = jvm.aes128Cmac(key, data, 3, length)
                for (cut in 0..length) {
                    cmac.update(data, 3, cut)
                    cmac.update(data, 3 + cut, length - cut)
                    assertArrayEquals("$name $length/$cut", expected, cmac.doFinal())
                }
            }
            // Fatias grandes alternando array e buffer direto (zero cópia no nativo).
            var offset = 0
            var step = 7
            var useDirect = false
            while (offset < data.size) {
                val n = minOf(step, data.size - offset)
                if (useDirect) {
                    val buffer = ByteBuffer.allocateDirect(n + 3)
                    buffer.put(data, offset, n).flip()
                    cmac.updateDirect(buffer)
                    assertEquals(0, buffer.position())
                    assertEquals(n, buffer.limit())
                } else {
                    cmac.update(data, offset, n)
                }
                offset += n
                step = step * 3 + 5
                useDirect = !useDirect
            }
            assertArrayEquals(name, expectedLarge, cmac.doFinal())
        }

        val header = realHeader()
        val headerCmac = NativeStreamingAes128Cmac(PkgCryptoConstants.GPKG_KEY_PS3)
        listOf(1, 15, 16, 17, 31, 48).fold(0) { offset, n ->
            val count = minOf(n, header.size - offset)
            headerCmac.update(header, offset, count)
            offset + count
        }.let { consumed -> headerCmac.update(header, consumed, header.size - consumed) }
        assertArrayEquals(hexToBytes("de0ed73506728e700e190fbf2023f8fe"), headerCmac.doFinal())
    }

    @Test
    fun hanSignaturesVerifyAcrossEngines() {
        val hash = jvm.sha1(bytes(103))
        val otherHash = hash.clone().apply { this[0] = this[0].inc() }
        val nativeSignature = native.hanEcdsaSign(hash)
        val jvmSignature = jvm.hanEcdsaSign(hash)
        assertTrue(jvm.hanEcdsaVerify(hash, nativeSignature))
        assertTrue(native.hanEcdsaVerify(hash, jvmSignature))
        assertFalse(jvm.hanEcdsaVerify(otherHash, nativeSignature))
        assertFalse(native.hanEcdsaVerify(otherHash, jvmSignature))
    }

    @Test
    fun xorDualDirectMatchesJvmAcrossAllFourModes() {
        val keyA = bytes(16)
        val keyB = bytes(16).reversedArray()
        val ivA = hexToBytes("fffffffffffffffffffffffffffffff8")
        val ivB = hexToBytes("30c81c46a35ce411fffffffffffedcba")

        val combos = listOf(
            listOf(keyA, null, keyB, ivB),      // Debug -> CTR
            listOf(keyA, ivA, keyB, null),      // CTR -> Debug
            listOf(keyA, null, keyB, null),     // Debug -> Debug
            listOf(keyA, ivA, keyB, ivB),       // CTR -> CTR
            listOf(keyA, null, keyA, null),     // identidade Debug
            listOf(keyA, ivA, keyA, ivA),       // identidade CTR
        )
        val cases = listOf(
            0x12_3456_789AL to 37,              // bloco alto + cauda parcial
            4L to LARGE + 29,                   // grande (> 1 MiB, 4 threads) + carry + cauda
        )
        for ((startBlock, length) in cases) {
            val prefix = 11
            val suffix = 7
            val input = bytes(prefix + length + suffix)
            for (combo in combos) {
                val srcKey = combo[0] as ByteArray
                val srcIv = combo[1] as ByteArray?
                val dstKey = combo[2] as ByteArray
                val dstIv = combo[3] as ByteArray?

                val jvmBuf = ByteBuffer.allocateDirect(input.size).apply {
                    put(input)
                    position(prefix)
                    limit(prefix + length)
                }
                val natBuf = ByteBuffer.allocateDirect(input.size).apply {
                    put(input)
                    position(prefix)
                    limit(prefix + length)
                }
                jvm.xorDualDirect(srcKey, srcIv, dstKey, dstIv, startBlock, jvmBuf, length)
                native.xorDualDirect(srcKey, srcIv, dstKey, dstIv, startBlock, natBuf, length)

                assertEquals(prefix, natBuf.position())
                assertEquals(prefix + length, natBuf.limit())

                val jvmOut = ByteArray(input.size).also { jvmBuf.clear(); jvmBuf.get(it) }
                val natOut = ByteArray(input.size).also { natBuf.clear(); natBuf.get(it) }
                assertArrayEquals("Parity failed for len=$length", jvmOut, natOut)
                if (srcIv == null && dstIv == null && srcKey.contentEquals(dstKey) ||
                    (srcIv != null && dstIv != null && srcKey.contentEquals(dstKey) && srcIv.contentEquals(dstIv))
                ) {
                    assertArrayEquals(input, natOut)
                }
            }
        }
    }

    @Test
    fun aes128CbcSectorsMatchesJvmAcrossMultiThreadAndDirectBuffers() {
        val key = hexToBytes("2b7e151628aed2a6abf7158809cf4f3c")
        val sectorCounts = listOf(0, 1, 7, 65)
        for (count in sectorCounts) {
            val offset = 19
            val input = bytes(offset + count * 2048 + 13)
            val jvmArr = input.clone()
            val natArr = input.clone()
            val startLba = 0x123456L

            jvm.aes128CbcSectors(key, startLba, jvmArr, offset, count, encrypt = true, threads = 1)
            native.aes128CbcSectors(key, startLba, natArr, offset, count, encrypt = true, threads = 4)
            assertArrayEquals("CBC encrypt array mismatch for sectors=$count", jvmArr, natArr)

            val jvmBuf = ByteBuffer.allocateDirect(input.size).apply {
                put(input)
                position(offset)
                limit(offset + count * 2048)
            }
            val natBuf = ByteBuffer.allocateDirect(input.size).apply {
                put(input)
                position(offset)
                limit(offset + count * 2048)
            }
            jvm.aes128CbcSectorsDirect(key, startLba, jvmBuf, count, encrypt = true, threads = 1)
            native.aes128CbcSectorsDirect(key, startLba, natBuf, count, encrypt = true, threads = 4)
            assertEquals(offset, natBuf.position())
            assertEquals(offset + count * 2048, natBuf.limit())

            val jvmCipher = ByteArray(input.size).also { jvmBuf.clear(); jvmBuf.get(it) }
            val natCipher = ByteArray(input.size).also { natBuf.clear(); natBuf.get(it) }
            assertArrayEquals("CBC encrypt direct mismatch for sectors=$count", jvmCipher, natCipher)
            assertArrayEquals("CBC array vs direct mismatch for sectors=$count", jvmArr, natCipher)

            jvmBuf.limit(offset + count * 2048).position(offset)
            natBuf.limit(offset + count * 2048).position(offset)
            jvm.aes128CbcSectorsDirect(key, startLba, jvmBuf, count, encrypt = false, threads = 1)
            native.aes128CbcSectorsDirect(key, startLba, natBuf, count, encrypt = false, threads = 4)
            native.aes128CbcSectors(key, startLba, natArr, offset, count, encrypt = false, threads = 4)
            val jvmPlain = ByteArray(input.size).also { jvmBuf.clear(); jvmBuf.get(it) }
            val natPlain = ByteArray(input.size).also { natBuf.clear(); natBuf.get(it) }
            assertArrayEquals("CBC decrypt direct round-trip failed for sectors=$count", input, natPlain)
            assertArrayEquals("CBC decrypt JVM round-trip failed for sectors=$count", input, jvmPlain)
            assertArrayEquals("CBC decrypt array round-trip failed for sectors=$count", input, natArr)
        }
    }

    @Test
    fun largeArrayPayloadsUseSlicedWorkBufferAndMatchJvmWithFourThreads() {
        val key = bytes(16)
        val iv = hexToBytes("ffffffffffffffffffffffffffffff00")
        // > 512 KiB e fora do alinhamento de 16 B / 256 KiB: várias fatias nativas + cauda parcial.
        for (length in listOf(524_288 + 1, 2 * 262_144 + 4_099, 1_048_576 + 15)) {
            assertXorParity(length,
                array = { data, offset -> xorAes128Ctr(key, iv, 250L, data, offset, length) },
                direct = { buffer -> xorAes128CtrDirect(key, iv, 250L, buffer, length) },
            )
            assertXorParity(length,
                array = { data, offset -> xorDebugKeystream(key, 0x7FFF_FFFFL, data, offset, length) },
                direct = { buffer -> xorDebugKeystreamDirect(key, 0x7FFF_FFFFL, buffer, length) },
            )
        }
        // CBC: 129 (128 + 1), 256 (duas fatias exatas) e 300 setores (fatias + resto), 4 threads.
        for (count in listOf(129, 256, 300)) {
            val offset = 5
            val input = bytes(offset + count * 2048 + 3)
            val expected = input.clone().also { jvm.aes128CbcSectors(key, 0xABCDEFL, it, offset, count, true, 1) }
            val actual = input.clone().also { native.aes128CbcSectors(key, 0xABCDEFL, it, offset, count, true, 4) }
            assertArrayEquals("CBC array sectors=$count", expected, actual)
            val direct = ByteBuffer.allocateDirect(input.size).apply {
                put(input)
                position(offset)
                limit(offset + count * 2048)
            }
            native.aes128CbcSectorsDirect(key, 0xABCDEFL, direct, count, encrypt = true, threads = 4)
            val directOut = ByteArray(input.size).also { direct.clear(); direct.get(it) }
            assertArrayEquals("CBC direct sectors=$count", expected, directOut)
            native.aes128CbcSectors(key, 0xABCDEFL, actual, offset, count, encrypt = false, threads = 4)
            assertArrayEquals("CBC round-trip sectors=$count", input, actual)
        }
    }

    @Test
    fun ed25519AgreesWithJdkProvider() {
        val generator = try {
            java.security.KeyPairGenerator.getInstance("Ed25519")
        } catch (_: java.security.NoSuchAlgorithmException) {
            null
        }
        assumeTrue("Provedor Ed25519 do JDK indisponível", generator != null)
        val random = Random(8032)
        repeat(24) { round ->
            val pair = requireNotNull(generator).generateKeyPair()
            // X.509 SubjectPublicKeyInfo de Ed25519: os 32 últimos bytes são a chave pública bruta.
            val encoded = pair.public.encoded
            val publicKey = encoded.copyOfRange(encoded.size - 32, encoded.size)
            val message = random.nextBytes(random.nextInt(0, 2_000))
            val signer = java.security.Signature.getInstance("Ed25519")
            signer.initSign(pair.private)
            signer.update(message)
            val signature = signer.sign()
            assertEquals(64, signature.size)
            assertTrue("round $round", native.ed25519Verify(publicKey, message, signature))

            val index = random.nextInt(64)
            val tampered = signature.clone().also { it[index] = (it[index].toInt() xor 0x10).toByte() }
            val verifier = java.security.Signature.getInstance("Ed25519")
            verifier.initVerify(pair.public)
            verifier.update(message)
            val jdkResult = try {
                verifier.verify(tampered)
            } catch (_: java.security.SignatureException) {
                false
            }
            assertEquals("round $round", jdkResult, native.ed25519Verify(publicKey, message, tampered))
        }
    }

    private fun assertXorParity(
        length: Int,
        array: PkgCryptoEngine.(ByteArray, Int) -> Unit,
        direct: PkgCryptoEngine.(ByteBuffer) -> Unit,
    ) {
        val offset = 9
        val input = bytes(offset + length + 11)
        val expected = input.clone().also { jvm.array(it, offset) }
        val nativeArray = input.clone().also { native.array(it, offset) }
        assertArrayEquals(expected, nativeArray)
        for (engine in listOf(jvm, native)) {
            val buffer = ByteBuffer.allocateDirect(input.size)
            buffer.put(input).limit(offset + length).position(offset)
            engine.direct(buffer)
            assertEquals(engine.engineName, offset, buffer.position())
            assertEquals(engine.engineName, offset + length, buffer.limit())
            buffer.clear()
            val actual = ByteArray(input.size)
            buffer.get(actual)
            assertArrayEquals(engine.engineName, expected, actual)
        }
    }

    private fun bytes(length: Int) = Random(319).nextBytes(length)

    private fun realHeader(): ByteArray {
        val header = ByteArray(0x80)
        hexToBytes("7f504b4780000001000000c000000008000000c0000000270000000005defac000000000000001800000000005def8e0")
            .copyInto(header)
        "UP2054-NPUB30373_00-LIMBOGAMEPACK001".toByteArray(Charsets.US_ASCII).copyInto(header, 0x30)
        hexToBytes("7edc1d10095a981d6348afec31375567").copyInto(header, 0x60)
        hexToBytes("ce7e0e4f99cdef3ae06b2e4a8dc49de0").copyInto(header, 0x70)
        return header
    }

    private companion object {
        const val LARGE = 1_572_864
    }
}
