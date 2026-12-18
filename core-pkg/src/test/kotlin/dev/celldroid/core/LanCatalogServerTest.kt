package dev.celldroid.core

import dev.celldroid.core.catalog.CatalogPackageEntry
import dev.celldroid.core.catalog.CatalogTabTarget
import dev.celldroid.core.catalog.HomebrewCategory
import dev.celldroid.core.crypto.FileHashCalculator
import dev.celldroid.core.net.LanCatalogServer
import dev.celldroid.core.net.LanServedPackage
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LanCatalogServerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun limitsCountAndBytesOfHeadersWithExplicitBind() {
        val server = LanCatalogServer()
        try {
            val state = server.start(0, "127.0.0.1", CatalogTabTarget.HOMEBREW, emptyList(), bindAddress = "127.0.0.1")
            fun request(headers: String): String = Socket("127.0.0.1", state.boundPort).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().write("GET / HTTP/1.1\r\n$headers\r\n".toByteArray())
                socket.getInputStream().bufferedReader().readLine()
            }
            assertTrue(request("X: value\r\n".repeat(64)).contains(" 200 "))
            assertTrue(request("X: value\r\n".repeat(65)).contains(" 431 "))
            assertTrue(request("X:" + "a".repeat(4094) + "\r\n").contains(" 200 "))
            assertTrue(request("X:" + "a".repeat(4095) + "\r\n").contains(" 431 "))
        } finally {
            server.stop()
        }
    }

    @Test
    fun servesCatalogSourcesCoversRangesAndBlocksTraversal() {
        val pkgBytes = ByteArray(4096) { ((it * 13) xor 0x3C).toByte() }
        val pkgFile = File(tmp.root, "App Teste.pkg").apply { writeBytes(pkgBytes) }
        val sha256 = FileHashCalculator.computeSha256(pkgFile)
        val coverBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)

        val entry = CatalogPackageEntry(
            id = "pkg_1",
            fileName = pkgFile.name,
            title = "App Teste",
            titleId = "TEST00001",
            contentId = "UP0001-TEST00001_00-0000000000000001",
            sizeBytes = pkgBytes.size.toLong(),
            region = "USA",
            appVer = "01.00",
            homebrewCategory = HomebrewCategory.UTILITIES,
            sha256 = sha256,
            hasCover = true,
        )

        val server = LanCatalogServer()
        try {
            val state = server.start(
                port = 0,
                advertisedHost = "127.0.0.1",
                tab = CatalogTabTarget.HOMEBREW,
                packages = listOf(LanServedPackage(entry, pkgFile, coverBytes)),
                bindAddress = InetAddress.getByName("127.0.0.1"),
            )
            assertTrue(state.isRunning)
            assertTrue(state.boundPort > 0)
            val baseUrl = "http://127.0.0.1:${state.boundPort}"

            // 1. Página inicial HTML
            val indexConn = URI.create("$baseUrl/").toURL().openConnection() as HttpURLConnection
            assertEquals(200, indexConn.responseCode)
            val indexHtml = indexConn.inputStream.bufferedReader().readText()
            assertTrue(indexHtml.contains("App Teste"))

            // 2. pkg-manager-sources.json
            val srcConn = URI.create("$baseUrl/pkg-manager-sources.json").toURL().openConnection() as HttpURLConnection
            assertEquals(200, srcConn.responseCode)
            val srcJson = Json.parseToJsonElement(srcConn.inputStream.bufferedReader().readText()).jsonObject
            assertEquals("$baseUrl/HOMEBREW.json", srcJson["homebrew"]!!.jsonPrimitive.content)

            // 3. HOMEBREW.json
            val catConn = URI.create("$baseUrl/HOMEBREW.json").toURL().openConnection() as HttpURLConnection
            assertEquals(200, catConn.responseCode)
            val catData = Json.parseToJsonElement(catConn.inputStream.bufferedReader().readText()).jsonObject["DATA"]!!.jsonObject
            val pkgUrl = "$baseUrl/files/pkg_1/App%20Teste.pkg"
            val itemObj = catData[pkgUrl]!!.jsonObject
            assertEquals(sha256, itemObj["sha256"]!!.jsonPrimitive.content)

            // 4. Capa PNG
            val coverConn = URI.create("$baseUrl/covers/pkg_1.png").toURL().openConnection() as HttpURLConnection
            assertEquals(200, coverConn.responseCode)
            assertArrayEquals(coverBytes, coverConn.inputStream.readBytes())

            // 5. HEAD no arquivo
            val headConn = (URI.create(pkgUrl).toURL().openConnection() as HttpURLConnection).apply { requestMethod = "HEAD" }
            assertEquals(200, headConn.responseCode)
            assertEquals("bytes", headConn.getHeaderField("Accept-Ranges"))
            assertEquals(pkgBytes.size.toLong(), headConn.contentLengthLong)
            assertEquals(0, headConn.inputStream.readBytes().size)

            // 6. GET com Range 206 Partial Content
            val rangeConn = (URI.create(pkgUrl).toURL().openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=100-163")
            }
            assertEquals(206, rangeConn.responseCode)
            assertEquals("bytes 100-163/${pkgBytes.size}", rangeConn.getHeaderField("Content-Range"))
            assertArrayEquals(pkgBytes.copyOfRange(100, 164), rangeConn.inputStream.readBytes())

            // 7. Range inválido -> 416
            val badRangeConn = (URI.create(pkgUrl).toURL().openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=999999-")
            }
            assertEquals(416, badRangeConn.responseCode)
            assertEquals("bytes */${pkgBytes.size}", badRangeConn.getHeaderField("Content-Range"))

            // 8. Traversal bruto sobre socket -> 404
            Socket("127.0.0.1", state.boundPort).use { sock ->
                val out = sock.getOutputStream()
                out.write("GET /files/../../etc/passwd HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                val firstLine = sock.getInputStream().bufferedReader().readLine()
                assertTrue(firstLine, firstLine.contains("404"))
            }
            val unsafe = entry.copy(fileName = "app\r\nInjected: yes\u0001.pkg")
            val restarted = server.start(0, "127.0.0.1", CatalogTabTarget.HOMEBREW,
                listOf(LanServedPackage(unsafe, pkgFile)), "127.0.0.1")
            val url = URI.create("http://127.0.0.1:${restarted.boundPort}/files/pkg_1/app.pkg")
            val conn = (url.toURL().openConnection() as HttpURLConnection).apply { requestMethod = "HEAD" }
            assertEquals(200, conn.responseCode)
            assertTrue(conn.getHeaderField("Injected") == null)
            assertFalse(conn.getHeaderField("Content-Disposition").any { it.isISOControl() })
            conn.disconnect()
        } finally {
            server.stop()
        }
        assertFalse(server.state.value.isRunning)
    }
}
