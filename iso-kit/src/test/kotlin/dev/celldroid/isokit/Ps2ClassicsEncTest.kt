package dev.celldroid.isokit

import dev.celldroid.core.io.*
import dev.celldroid.core.service.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Ps2ClassicsEncTest {
    @get:Rule val temp = TemporaryFolder()
    private fun file(name: String) = File(temp.root, name)

    @Test fun groupsAndTail() {
        val key = kotlin.random.Random(57).nextBytes(16)
        val bytes = kotlin.random.Random(21).nextBytes(512 * 16384 + 2048)
        val enc = file("image.enc")
        Ps2ClassicsEncEngine.encrypt(ByteArrayByteSource(bytes), newSink(enc), key, "TEST-0001")
        FileByteSource(enc).use { src ->
            val header = Ps2ClassicsEncEngine.inspectHeader(src)
            assertEquals(514, header.segmentCount)
            assertEquals("TEST-0001", header.contentId)
            Ps2ClassicsEncEngine.decrypt(src, newSink(file("plain")), key)
        }
        assertArrayEquals(bytes, file("plain").readBytes())
    }

    @Test fun tamperingAndWrongKey() {
        val key = kotlin.random.Random(41).nextBytes(16)
        val enc = file("image.enc")
        Ps2ClassicsEncEngine.encrypt(ByteArrayByteSource(ByteArray(4096)), newSink(enc), key, "TEST")
        val data = enc.readBytes()
        fun reject(k: ByteArray) {
            assertThrows(IllegalArgumentException::class.java) {
                Ps2ClassicsEncEngine.decrypt(ByteArrayByteSource(data), newSink(file("out")), k)
            }
            assertFalse(file("out").exists())
        }
        reject(key.reversedArray())
        for (i in listOf(16, 16384, 32768, data.lastIndex)) {
            data[i]++
            reject(key)
            data[i]--
        }
    }

    @Test fun pairConfigOnce() {
        val config = temp.newFile("a.config").apply { writeText("config") }
        val iso = temp.newFile("disc.iso")
        val paired = Ps2ClassicsEncEngine.copyOrPairConfig(config, iso)
        assertEquals(paired, Ps2ClassicsEncEngine.findMatchingConfig(iso, null))
        assertThrows(Exception::class.java) { Ps2ClassicsEncEngine.copyOrPairConfig(config, iso) }
        assertEquals("config", paired.readText())
    }
}
