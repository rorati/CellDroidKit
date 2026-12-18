package dev.celldroid.core

import dev.celldroid.core.project.RepackManifest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
import java.util.Random

internal object PkgTestSupport {
    const val CONTENT_ID = "UP0001-TEST00001_00-0000000000000001"

    fun rnd(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }

    fun relFiles(root: File): Map<String, File> = root.walkTopDown()
        .filter { it != root && it.name != RepackManifest.FILE_NAME }
        .associateBy { it.relativeTo(root).invariantSeparatorsPath }

    /** Compara a árvore extraída com o mapa esperado (caminho -> bytes; `null` = pasta). */
    fun assertTree(expected: Map<String, ByteArray?>, actual: File) {
        val a = relFiles(actual)
        assertEquals(expected.keys.sorted(), a.keys.sorted())
        for ((k, bytes) in expected) {
            if (bytes == null) assertTrue("$k deveria ser pasta", a.getValue(k).isDirectory)
            else assertArrayEquals("Conteúdo divergente em $k", bytes, a.getValue(k).readBytes())
        }
    }
}
