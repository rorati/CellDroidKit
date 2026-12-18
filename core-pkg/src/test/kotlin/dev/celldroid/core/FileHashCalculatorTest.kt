package dev.celldroid.core.crypto

import dev.celldroid.core.io.ByteArrayByteSource
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.TaskCancelledException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

class FileHashCalculatorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun computesStandardSha256Sha1AndMd5Vectors() {
        val emptyRes = FileHashCalculator.compute(ByteArrayByteSource(ByteArray(0)), JvmPkgCryptoEngine())
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", emptyRes.sha256Hex)
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", emptyRes.sha1Hex)
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", emptyRes.md5Hex)

        val abcRes = FileHashCalculator.compute(ByteArrayByteSource("abc".toByteArray(Charsets.US_ASCII)), JvmPkgCryptoEngine())
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", abcRes.sha256Hex)
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", abcRes.sha1Hex)
        assertEquals("900150983cd24fb0d6963f7d28e17f72", abcRes.md5Hex)
    }

    @Test
    fun multiChunkFileMatchesSingleSha256AndComparesExpectedStrings() {
        val file = File(tmp.root, "amostra.bin")
        file.writeBytes(ByteArray(2 * 1024 * 1024 + 333) { ((it * 17) xor 0x5A).toByte() })

        val digest = FileHashCalculator.compute(file, JvmPkgCryptoEngine())
        assertEquals(file.length(), digest.bytesHashed)
        assertEquals(digest.sha256Hex, FileHashCalculator.computeSha256(file))

        val exactUpper = FileHashCalculator.compareExpectedHash(digest, digest.sha256Hex.uppercase())
        assertNotNull(exactUpper)
        assertTrue(exactUpper!!.matched)
        assertEquals("SHA-256", exactUpper.algorithm)

        val shaLine = FileHashCalculator.compareExpectedHash(digest, "sha256: ${digest.sha256Hex}  amostra.bin")
        assertTrue(shaLine!!.matched)

        val engine = JvmPkgCryptoEngine()
        assertEquals(digest.sha256Hex, FileHashCalculator.computeSha256(file, engine))
        assertEquals(digest.sha256Hex, FileHashCalculator.computeSha256(file.inputStream(), engine))
        val smallStream = "abc".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            FileHashCalculator.computeSha256(ByteArrayInputStream(smallStream), engine),
        )
        val directSha256 = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(directSha256, digest.sha256Hex)

        val sha1Match = FileHashCalculator.compareExpectedHash(digest, "${digest.sha1Hex} *amostra.bin")
        assertTrue(sha1Match!!.matched)
        assertEquals("SHA-1", sha1Match.algorithm)

        val md5Mismatch = FileHashCalculator.compareExpectedHash(digest, "0".repeat(32))
        assertFalse(md5Mismatch!!.matched)
        assertEquals("MD5", md5Mismatch.algorithm)

        assertNull(FileHashCalculator.compareExpectedHash(digest, "nao-eh-hex"))
    }

    @Test(expected = TaskCancelledException::class)
    fun cancellationAbortsHashing() {
        val token = AtomicCancellationToken().apply { cancel() }
        FileHashCalculator.compute(ByteArrayByteSource(ByteArray(128)), JvmPkgCryptoEngine(), token)
    }
}
