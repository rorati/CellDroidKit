package dev.celldroid.core

import dev.celldroid.core.io.SingleFileOutputSink
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputIdentityTest {
    @Test fun rejectsReplacementWhileChannelIsOpen() {
        val dir = Files.createTempDirectory("identity").toFile()
        try {
            val target = dir.resolve("output")
            val sink = SingleFileOutputSink(target, failIfExists = true)
            sink.write(byteArrayOf(1))
            Files.move(target.toPath(), dir.resolve("original").toPath())
            target.writeText("replacement")
            assertTrue(runCatching { sink.close() }.exceptionOrNull() is IOException)
            sink.deleteAllOutputs()
            assertEquals("replacement", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
