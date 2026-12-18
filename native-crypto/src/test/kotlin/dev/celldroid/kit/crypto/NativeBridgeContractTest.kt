package dev.celldroid.kit.crypto

import dev.celldroid.core.crypto.EcdsaSignature
import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoConstants.hexToBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.ByteBuffer

class NativeBridgeContractTest {
    @Test
    fun factoryReflectsLibraryAvailability() {
        val engine = NativeCryptoEngine.createOrNull()
        if (NativeCryptoEngine.isLoaded()) {
            assertNotNull(engine)
        } else {
            assertNull(engine)
            assertNull(NativeCryptoEngine.createOrNull(threads = 4))
        }
    }

    @Test
    fun rejectsInvalidThreadCountsEvenWithoutLibrary() {
        assertThrows(IllegalArgumentException::class.java) { NativeCryptoEngine.createOrNull(0) }
        assertThrows(IllegalArgumentException::class.java) { NativeCryptoEngine.createOrNull(-1) }
    }

    @Test
    fun validatesInputSizesAndArrayRangesWithoutNativeCode() {
        val data = ByteArray(16)
        NativeCryptoEngine.requireBlockSized(data, "A chave")
        NativeCryptoEngine.requireSha1(ByteArray(20))
        NativeCryptoEngine.requireStartBlock(Long.MAX_VALUE)
        NativeCryptoEngine.requireArrayRange(data, data.size, 0)

        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoEngine.requireBlockSized(ByteArray(15), "A chave")
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoEngine.requireSha1(ByteArray(21))
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoEngine.requireStartBlock(-1)
        }
        for ((offset, length) in listOf(-1 to 1, 0 to -1, 17 to 0, 1 to Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                NativeCryptoEngine.requireArrayRange(data, offset, length)
            }
        }
    }

    @Test
    fun validatesDirectBufferRangeWithoutMovingPosition() {
        val direct = ByteBuffer.allocateDirect(32)
        direct.position(3)
        direct.limit(20)
        assertEquals(3, NativeCryptoEngine.directOffset(direct, 17))
        assertEquals(3, direct.position())
        assertEquals(20, direct.limit())

        for (length in listOf(-1, 18, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                NativeCryptoEngine.directOffset(direct, length)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoEngine.directOffset(direct.asReadOnlyBuffer(), 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoEngine.directOffset(ByteBuffer.allocate(32), 0)
        }
    }

    @Test
    fun describesHardwareWithoutTrademarks() {
        assertNull(NativeCryptoEngine.describeHardware(0))
        assertNull(NativeCryptoEngine.describeHardware(NativeCryptoEngine.HW_AES, NativeCryptoEngine.HW_ARCH_NONE))
        assertEquals("ARMv8 AES", NativeCryptoEngine.describeHardware(NativeCryptoEngine.HW_AES))
        assertEquals("ARMv8 SHA1", NativeCryptoEngine.describeHardware(NativeCryptoEngine.HW_SHA1))
        assertEquals("ARMv8 SHA2", NativeCryptoEngine.describeHardware(NativeCryptoEngine.HW_SHA2))
        assertEquals("ARMv8 AES+SHA1", NativeCryptoEngine.describeHardware(3))
        assertEquals(
            "ARMv8 AES+SHA1+SHA2",
            NativeCryptoEngine.describeHardware(
                NativeCryptoEngine.HW_AES or NativeCryptoEngine.HW_SHA1 or NativeCryptoEngine.HW_SHA2,
            ),
        )
        assertEquals("x86_64 AES", NativeCryptoEngine.describeHardware(NativeCryptoEngine.HW_AES, NativeCryptoEngine.HW_ARCH_X86_64))
        if (!NativeCryptoEngine.isLoaded()) assertNull(NativeCryptoEngine.hardwareSummary())
    }

    @Test
    fun streamingContextsValidateStateAndRangesWhenLoaded() {
        assumeTrue(NativeCryptoEngine.isLoaded())
        val engine = requireNotNull(NativeCryptoEngine.createOrNull(2))
        assertEquals(NativeCryptoEngine.hardwareSummary(), engine.hardwareAcceleration)
        val expectedName = when {
            engine.hardwareAcceleration == null -> "Nativo (C11)"
            NativeCryptoEngine.hardwareArch() == NativeCryptoEngine.HW_ARCH_ARM64 -> "Nativo (C11 · ARMv8 HW)"
            NativeCryptoEngine.hardwareArch() == NativeCryptoEngine.HW_ARCH_X86_64 -> "Nativo (C11 · x86_64 HW)"
            else -> "Nativo (C11 · HW)"
        }
        assertEquals(expectedName, engine.engineName)

        val size = NativeCryptoBridge.streamContextSize()
        assertTrue(size in 64..4096)
        val uninitialized = ByteBuffer.allocateDirect(size)
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.streamUpdateArray(uninitialized, ByteArray(4), 0, 4)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.streamFinal(uninitialized, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.streamInit(ByteBuffer.allocateDirect(8), null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.streamInit(ByteBuffer.allocateDirect(size), ByteArray(15))
        }
        val context = ByteBuffer.allocateDirect(size)
        NativeCryptoBridge.streamInit(context, null)
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.streamUpdateArray(context, ByteArray(4), 2, 3)
        }
        val data = ByteBuffer.allocateDirect(16).apply { limit(8) }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.streamUpdateDirect(context, data, 4, 5)
        }
        // Somente leitura é aceito para hash (o buffer não é alterado).
        NativeCryptoBridge.streamUpdateDirect(context, data.asReadOnlyBuffer(), 0, 8)
        assertArrayEquals(engine.sha1(ByteArray(8)), NativeCryptoBridge.streamFinal(context, false))

        assertThrows(IllegalArgumentException::class.java) { engine.newStreamingAes128Cmac(ByteArray(8)) }
        assertThrows(IllegalArgumentException::class.java) {
            engine.newStreamingSha1().updateDirect(ByteBuffer.allocateDirect(4), 5)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.newStreamingSha1().update(ByteArray(4), 3, 2)
        }
        // Fluxos C11 explícitos validam do mesmo modo.
        assertThrows(IllegalArgumentException::class.java) { NativeStreamingSha1().updateDirect(ByteBuffer.allocateDirect(4), 5) }
        assertThrows(IllegalArgumentException::class.java) { NativeStreamingSha1().update(ByteArray(4), 3, 2) }
        assertThrows(IllegalArgumentException::class.java) { NativeStreamingSha256().updateDirect(ByteBuffer.allocateDirect(4), 5) }
        assertThrows(IllegalArgumentException::class.java) { NativeStreamingSha256().update(ByteArray(4), 3, 2) }
        assertThrows(IllegalArgumentException::class.java) { NativeStreamingAes128Cmac(ByteArray(15)) }
    }

    @Test
    fun nativeMethodsMatchVectorsAndOperateOnDirectSliceWhenLoaded() {
        assumeTrue(NativeCryptoEngine.isLoaded())
        val engine = requireNotNull(NativeCryptoEngine.createOrNull(4))
        val hash = engine.sha1("!abc?".encodeToByteArray(), 1, 3)
        assertArrayEquals(hexToBytes("a9993e364706816aba3e25717850c26c9cd0d89d"), hash)
        val hash256 = engine.sha256("!abc?".encodeToByteArray(), 1, 3)
        assertArrayEquals(hexToBytes("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), hash256)
        val key = hexToBytes("2b7e151628aed2a6abf7158809cf4f3c")
        assertArrayEquals(
            hexToBytes("bb1d6929e95937287fa37d129b756746"),
            engine.aes128Cmac(key, byteArrayOf(), 0, 0),
        )

        val iv = hexToBytes("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
        val plaintext = hexToBytes("6bc1bee22e409f96e93d7e117393172a")
        val expected = hexToBytes("874d6191b620e3261bef6864990db6ce")
        val parent = ByteBuffer.allocateDirect(32)
        parent.position(5)
        val slice = parent.slice()
        slice.position(3)
        slice.mark()
        slice.put(plaintext)
        slice.reset()
        slice.limit(19)
        engine.xorAes128CtrDirect(key, iv, 0, slice, 16)
        assertEquals(3, slice.position())
        assertEquals(19, slice.limit())
        slice.reset()
        val actual = ByteArray(16)
        slice.duplicate().get(actual)
        assertArrayEquals(expected, actual)
        assertEquals(0.toByte(), parent.get(7))
        assertEquals(0.toByte(), parent.get(24))

        val array = byteArrayOf(99) + plaintext + byteArrayOf(88)
        engine.xorAes128Ctr(key, iv, 0, array, 1, plaintext.size)
        assertArrayEquals(byteArrayOf(99) + expected + byteArrayOf(88), array)
        engine.xorDebugKeystream(key, 123, actual, 0, actual.size)
        engine.xorDebugKeystreamDirect(key, 123, slice, actual.size)
        assertArrayEquals(actual, ByteArray(16).also { slice.duplicate().get(it) })

        val signature = engine.hanEcdsaSign(hash)
        assertTrue(engine.hanEcdsaVerify(hash, signature))
        assertFalse(engine.hanEcdsaVerify(ByteArray(20), signature))
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.digest(null, byteArrayOf(), 1, Int.MAX_VALUE)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.xorDirect(key, iv, 0, slice.asReadOnlyBuffer(), 0, 1, 1)
        }
    }

    @Test
    fun hanMontgomeryMatchesIndependentVectorAndJvmInBothDirections() {
        assumeTrue(NativeCryptoEngine.isLoaded())
        val native = requireNotNull(NativeCryptoEngine.createOrNull(2))
        val jvm = JvmPkgCryptoEngine()
        val hash = jvm.sha1("abc".encodeToByteArray())
        val vector = EcdsaSignature(
            hexToBytes("241e5b27c77aa6727db0194d0a40f396b1fad4f3"),
            hexToBytes("a59aa9aa70807df8371a6abc150ae48f0b572a8c"),
        )
        assertTrue(native.hanEcdsaVerify(hash, vector))
        assertTrue(jvm.hanEcdsaVerify(hash, vector))
        val order = hexToBytes("fffffffffffffffeffffb5ae3c523e63944f2127")
        val edges = listOf(ByteArray(20), order, ByteArray(20) { -1 })
        for (scalar in edges) {
            assertFalse(native.hanEcdsaVerify(hash, vector.copy(r = scalar)))
            assertFalse(native.hanEcdsaVerify(hash, vector.copy(s = scalar)))
        }
        for (digest in edges + hash + List(16) { jvm.sha1(byteArrayOf(it.toByte())) }) {
            assertTrue(jvm.hanEcdsaVerify(digest, native.hanEcdsaSign(digest)))
            assertTrue(native.hanEcdsaVerify(digest, jvm.hanEcdsaSign(digest)))
        }
    }

    @Test
    fun xorDualDirectValidatesParametersAndPreservesBufferBoundsWhenLoaded() {
        assumeTrue(NativeCryptoEngine.isLoaded())
        val engine = requireNotNull(NativeCryptoEngine.createOrNull(4))
        val keyA = hexToBytes("2b7e151628aed2a6abf7158809cf4f3c")
        val keyB = hexToBytes("3829e373960d103e1290ac2b12e9e40a")
        val ivA = hexToBytes("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
        val bad = ByteArray(15)

        val buf = ByteBuffer.allocateDirect(32)
        buf.position(4).limit(24)

        assertThrows(IllegalArgumentException::class.java) {
            engine.xorDualDirect(bad, ivA, keyB, null, 0, buf, 16)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.xorDualDirect(keyA, bad, keyB, null, 0, buf, 16)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.xorDualDirect(keyA, ivA, bad, null, 0, buf, 16)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.xorDualDirect(keyA, null, keyB, bad, 0, buf, 16)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.xorDualDirect(keyA, ivA, keyB, null, -1, buf, 16)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.xorDualDirect(keyA, ivA, keyB, null, 0, buf.asReadOnlyBuffer(), 16)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.xorDualDirect(keyA, ivA, keyB, null, 0, ByteBuffer.allocate(32), 16)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.xorDualDirect(keyA, ivA, keyB, null, 0, buf, 21)
        }

        val payload = ByteArray(16) { (it * 7 + 3).toByte() }
        buf.duplicate().put(payload)
        engine.xorDualDirect(keyA, ivA, keyB, null, 42L, buf, 16)
        assertEquals(4, buf.position())
        assertEquals(24, buf.limit())
        engine.xorDualDirect(keyB, null, keyA, ivA, 42L, buf, 16)
        assertEquals(4, buf.position())
        assertEquals(24, buf.limit())
        val restored = ByteArray(16)
        buf.duplicate().get(restored)
        assertArrayEquals(payload, restored)
    }

    @Test
    fun aes128CbcSectorsValidatesParametersAndPreservesBufferBounds() {
        assumeTrue(NativeCryptoEngine.isLoaded())
        val engine = requireNotNull(NativeCryptoEngine.createOrNull(4))
        val key = hexToBytes("2b7e151628aed2a6abf7158809cf4f3c")
        val badKey = ByteArray(15)
        val arr = ByteArray(4096)

        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectors(badKey, 0L, arr, 0, 1, encrypt = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectors(key, 0L, arr, -1, 1, encrypt = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectors(key, 0L, arr, 0, -1, encrypt = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectors(key, 0L, arr, 2049, 1, encrypt = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectors(key, 0L, arr, 0, 1, encrypt = true, threads = 0)
        }

        val buf = ByteBuffer.allocateDirect(4096 + 32)
        buf.position(16).limit(16 + 4096)
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectorsDirect(badKey, 0L, buf, 1, encrypt = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectorsDirect(key, 0L, buf.asReadOnlyBuffer(), 1, encrypt = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectorsDirect(key, 0L, ByteBuffer.allocate(4096), 1, encrypt = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectorsDirect(key, 0L, buf, 3, encrypt = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectorsDirect(key, 0L, buf, 1, encrypt = true, threads = 0)
        }

        val payload = ByteArray(4096) { (it * 13 + 7).toByte() }
        buf.duplicate().put(payload)
        engine.aes128CbcSectorsDirect(key, 77L, buf, 2, encrypt = true, threads = 2)
        assertEquals(16, buf.position())
        assertEquals(16 + 4096, buf.limit())
        engine.aes128CbcSectorsDirect(key, 77L, buf, 2, encrypt = false, threads = 2)
        assertEquals(16, buf.position())
        assertEquals(16 + 4096, buf.limit())
        val restored = ByteArray(4096)
        buf.duplicate().get(restored)
        assertArrayEquals(payload, restored)
    }

    @Test
    fun aes128CbcSectorsNativeValidationRejectsReadOnlyLimitAndNegativeLba() {
        assumeTrue(NativeCryptoEngine.isLoaded())
        val engine = requireNotNull(NativeCryptoEngine.createOrNull(4))
        val key = hexToBytes("2b7e151628aed2a6abf7158809cf4f3c")

        // Chamadas diretas à ponte: exercitam a validação em C, sem as checagens do motor Kotlin.
        val buf = ByteBuffer.allocateDirect(4 * 2048)
        buf.limit(2 * 2048) // limit menor que a capacidade
        val readOnly = buf.asReadOnlyBuffer()
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(key, 0L, readOnly, 0, 1, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(key, 0L, buf, 0, 3, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(key, 0L, buf, 2048, 2, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(key, -1L, buf, 0, 1, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(key, Long.MIN_VALUE, buf, 0, 1, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(key, 0L, buf, -1, 1, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(key, 0L, buf, 0, Int.MAX_VALUE / 2048 + 1, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(key, 0L, buf, 0, 1, true, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(ByteArray(15), 0L, buf, 0, 1, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsDirect(key, 0L, ByteBuffer.allocate(4096), 0, 1, true, 2)
        }
        // Dentro do limit: aceito e reversível, sem alterar position/limit.
        val payload = ByteArray(2 * 2048) { (it * 5 + 1).toByte() }
        buf.duplicate().put(payload)
        NativeCryptoBridge.aes128CbcSectorsDirect(key, 9L, buf, 0, 2, true, 2)
        NativeCryptoBridge.aes128CbcSectorsDirect(key, 9L, buf, 0, 2, false, 2)
        assertEquals(0, buf.position())
        assertEquals(2 * 2048, buf.limit())
        assertArrayEquals(payload, ByteArray(payload.size).also { buf.duplicate().get(it) })

        val arr = ByteArray(4 * 2048)
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsArray(key, -1L, arr, 0, 1, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsArray(key, 0L, arr, 2049, 4, true, 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoBridge.aes128CbcSectorsArray(key, 0L, arr, 0, Int.MAX_VALUE / 2048 + 1, true, 2)
        }
        // O motor Kotlin também rejeita LBA negativo antes de chegar ao C.
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectors(key, -1L, arr, 0, 1, encrypt = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            engine.aes128CbcSectorsDirect(key, -1L, ByteBuffer.allocateDirect(2048), 1, encrypt = true)
        }
    }

    @Test
    fun arrayMethodsProcessLargePayloadsInSlicesWithFourThreads() {
        assumeTrue(NativeCryptoEngine.isLoaded())
        val engine = requireNotNull(NativeCryptoEngine.createOrNull(4))
        val jvm = JvmPkgCryptoEngine()
        val key = hexToBytes("2b7e151628aed2a6abf7158809cf4f3c")
        val iv = hexToBytes("fffffffffffffffffffffffffffffff0")

        // > 512 KiB, não múltiplo de 16 nem de 256 KiB: atravessa várias fatias e termina em cauda parcial.
        val length = 3 * 262_144 + 12_345
        val input = ByteArray(length + 23) { (it * 31 + 7).toByte() }
        val expected = input.clone().also { jvm.xorAes128Ctr(key, iv, 3L, it, 11, length) }
        val viaBridge = input.clone().also { NativeCryptoBridge.xorArray(key, iv, 3L, it, 11, length, 4) }
        assertArrayEquals(expected, viaBridge)
        val debugExpected = input.clone().also { jvm.xorDebugKeystream(key, 77L, it, 5, length) }
        val debugActual = input.clone().also { NativeCryptoBridge.xorArray(key, null, 77L, it, 5, length, 4) }
        assertArrayEquals(debugExpected, debugActual)

        // 300 setores = 600 KiB: duas fatias de 128 setores + 44, LBA avançando entre fatias.
        val sectors = 300
        val cbcInput = ByteArray(17 + sectors * 2048 + 9) { (it * 13 + 3).toByte() }
        val cbcExpected = cbcInput.clone().also { jvm.aes128CbcSectors(key, 0x1234L, it, 17, sectors, true, 1) }
        val cbcActual = cbcInput.clone().also {
            NativeCryptoBridge.aes128CbcSectorsArray(key, 0x1234L, it, 17, sectors, true, 4)
        }
        assertArrayEquals(cbcExpected, cbcActual)
        engine.aes128CbcSectors(key, 0x1234L, cbcActual, 17, sectors, encrypt = false, threads = 4)
        assertArrayEquals(cbcInput, cbcActual)
    }

    @Test
    fun ed25519ValidatesSizesWithoutNativeCode() {
        NativeCryptoEngine.requireEd25519Sizes(ByteArray(32), ByteArray(64))
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoEngine.requireEd25519Sizes(ByteArray(31), ByteArray(64))
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoEngine.requireEd25519Sizes(ByteArray(32), ByteArray(65))
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeCryptoEngine.verifyEd25519(ByteArray(33), ByteArray(0), ByteArray(64))
        }
    }

    @Test
    fun ed25519MatchesRfc8032VectorsAndRejectsTampering() {
        assumeTrue(NativeCryptoEngine.isLoaded())
        val engine = requireNotNull(NativeCryptoEngine.createOrNull(2))
        for ((name, vector) in ED25519_VECTORS) {
            val (publicKey, message, signature) = vector
            assertTrue(name, engine.ed25519Verify(publicKey, message, signature))
            assertTrue(name, NativeCryptoEngine.verifyEd25519(publicKey, message, signature))
            assertTrue(name, NativeCryptoBridge.ed25519Verify(publicKey, message, signature))

            for (bit in 0 until 256 step 7) {
                val tampered = publicKey.flipBit(bit)
                assertFalse("$name chave bit $bit", engine.ed25519Verify(tampered, message, signature))
            }
            for (bit in 0 until 512 step 5) {
                val tampered = signature.flipBit(bit)
                assertFalse("$name assinatura bit $bit", engine.ed25519Verify(publicKey, message, tampered))
            }
            if (message.isNotEmpty()) {
                for (bit in 0 until message.size * 8) {
                    assertFalse("$name mensagem bit $bit", engine.ed25519Verify(publicKey, message.flipBit(bit), signature))
                }
            }
            assertFalse(name, engine.ed25519Verify(publicKey, message + 0.toByte(), signature))

            // Maleabilidade: S + L satisfaz a equação módulo L, mas não é canônico (S >= L).
            val s = signature.copyOfRange(32, 64)
            val malleable = signature.copyOfRange(0, 32) + addLittleEndian(s, ED25519_ORDER)
            assertFalse("$name S + L", engine.ed25519Verify(publicKey, message, malleable))
            assertFalse("$name S = L", engine.ed25519Verify(publicKey, message, signature.copyOfRange(0, 32) + ED25519_ORDER))
            assertFalse("$name S = 2^256-1", engine.ed25519Verify(publicKey, message, signature.copyOfRange(0, 32) + ByteArray(32) { -1 }))
        }

        // Pequena ordem e codificação não canônica (y >= p).
        val identity = ByteArray(32).also { it[0] = 1 }
        assertFalse(engine.ed25519Verify(identity, "x".encodeToByteArray(), identity + ByteArray(32)))
        val nonCanonical = ByteArray(32) { -1 }.also { it[0] = 0xee.toByte(); it[31] = 0x7f } // p + 1
        val (pk, msg, sig) = ED25519_VECTORS.getValue("TEST 1")
        assertFalse(engine.ed25519Verify(nonCanonical, msg, sig))
        assertFalse(engine.ed25519Verify(pk, msg, nonCanonical + sig.copyOfRange(32, 64)))

        assertThrows(IllegalArgumentException::class.java) { engine.ed25519Verify(ByteArray(31), msg, sig) }
        assertThrows(IllegalArgumentException::class.java) { engine.ed25519Verify(pk, msg, ByteArray(63)) }
        assertThrows(IllegalArgumentException::class.java) { NativeCryptoBridge.ed25519Verify(ByteArray(33), msg, sig) }
        assertThrows(IllegalArgumentException::class.java) { NativeCryptoBridge.ed25519Verify(pk, msg, ByteArray(65)) }
    }

    private fun ByteArray.flipBit(bit: Int): ByteArray =
        clone().also { it[bit / 8] = (it[bit / 8].toInt() xor (1 shl (bit % 8))).toByte() }

    private fun addLittleEndian(a: ByteArray, b: ByteArray): ByteArray {
        val out = ByteArray(a.size)
        var carry = 0
        for (i in a.indices) {
            val sum = (a[i].toInt() and 0xff) + (b[i].toInt() and 0xff) + carry
            out[i] = sum.toByte()
            carry = sum shr 8
        }
        return out
    }

    private companion object {
        /** L = 2^252 + 27742317777372353535851937790883648493 (little-endian). */
        val ED25519_ORDER = hexToBytes("edd3f55c1a631258d69cf7a2def9de14" + "00".repeat(15) + "10")

        /** RFC 8032 §7.1: chave pública, mensagem e assinatura. */
        val ED25519_VECTORS: Map<String, Triple<ByteArray, ByteArray, ByteArray>> = linkedMapOf(
            "TEST 1" to Triple(
                hexToBytes("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"),
                ByteArray(0),
                hexToBytes(
                    "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
                ),
            ),
            "TEST 2" to Triple(
                hexToBytes("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"),
                hexToBytes("72"),
                hexToBytes(
                    "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
                ),
            ),
            "TEST 3" to Triple(
                hexToBytes("fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025"),
                hexToBytes("af82"),
                hexToBytes(
                    "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
                ),
            ),
            "TEST SHA(abc)" to Triple(
                hexToBytes("ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf"),
                hexToBytes(
                    "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
                ),
                hexToBytes(
                    "dc2a4459e7369633a52b1bf277839a00201009a3efbf3ecb69bea2186c26b58909351fc9ac90b3ecfdfbc7c66431e0303dca179c138ac17ad9bef1177331a704",
                ),
            ),
        )
    }
}
