package dev.celldroid.core.net

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsoleWebmanClientTest {

    @Test
    fun sanitizeHostCleansSchemesPortsAndWhitespace() {
        assertEquals("192.168.1.42", ConsoleWebmanClient.sanitizeHost("  http://192.168.1.42:80/cpursx.ps3 "))
        assertEquals("10.0.0.5", ConsoleWebmanClient.sanitizeHost("https://10.0.0.5/"))
        assertEquals("::1", ConsoleWebmanClient.sanitizeHost("[::1]:8080"))
        assertEquals("192.168.1.1", ConsoleWebmanClient.sanitizeHost(" 192.168.1.1\n\t "))
        assertEquals("", ConsoleWebmanClient.sanitizeHost("192.168.1.1\n10.0.0.1"))
        assertEquals("", ConsoleWebmanClient.sanitizeHost("192.168. 1.1"))
        assertEquals("", ConsoleWebmanClient.sanitizeHost("   "))
    }

    @Test
    fun pingHitsLightweightEndpointWithConnectionCloseAndValidatesResponse() = runBlocking {
        val paths = CopyOnWriteArrayList<String>()
        val connectionHeader = AtomicReference<String?>(null)
        val serveValid = AtomicBoolean(true)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/") { exchange ->
                paths += exchange.requestURI.toString()
                connectionHeader.set(exchange.requestHeaders.getFirst("Connection"))
                val html = if (serveValid.get()) {
                    "<html><body>webMAN 1.47.50<br>CPU: 55°C RSX: 61°C</body></html>"
                } else {
                    "<html><body><h1>Welcome to nginx</h1></body></html>"
                }.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, html.size.toLong())
                exchange.responseBody.use { it.write(html) }
            }
            server.start()

            ConsoleWebmanClient.ping("127.0.0.1", server.address.port).getOrThrow()
            assertEquals(listOf("/cpursx_ps3"), paths)
            assertEquals("close", connectionHeader.get()?.lowercase())

            serveValid.set(false)
            val err = ConsoleWebmanClient.ping("127.0.0.1", server.address.port).exceptionOrNull()
            assertTrue(err is ConsoleWebmanException.BadResponse)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun getStatusParsesCelsiusFahrenheitLiteAndAdminVsUserFooter() = runBlocking {
        val connectionHeader = AtomicReference<String?>(null)
        val paths = CopyOnWriteArrayList<String>()
        val bodyRef = AtomicReference(
            """
            <html><body>
            <b>webMAN 1.47.50 [Lite]</b><br>
            <font>CPU: 56°C · RSX: 62&deg;C</font>
            <hr>webMAN 1.47.50 - Simple Web Server
            </body></html>
            """.trimIndent(),
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/") { exchange ->
                paths += exchange.requestURI.toString()
                connectionHeader.set(exchange.requestHeaders.getFirst("Connection"))
                val html = bodyRef.get().toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, html.size.toLong())
                exchange.responseBody.use { it.write(html) }
            }
            server.start()

            val liteAdmin = ConsoleWebmanClient.getStatus("127.0.0.1", server.address.port).getOrThrow()
            assertEquals(listOf("/cpursx.ps3"), paths)
            assertEquals("127.0.0.1", liteAdmin.host)
            assertEquals(server.address.port, liteAdmin.port)
            assertEquals("1.47.50", liteAdmin.webmanVersion)
            assertEquals(56, liteAdmin.cpuTempC)
            assertEquals(62, liteAdmin.rsxTempC)
            assertTrue(liteAdmin.isLiteEdition)
            assertTrue(liteAdmin.isAdmin)
            assertEquals("close", connectionHeader.get()?.lowercase())

            bodyRef.set(
                """
                <html><body>
                <b>webMAN 1.47.50<br>
                <font>CPU: 140°F | RSX: 149&deg;F</font>
                <hr>webMAN 1.47.50 - Simple Web Server [USER]
                </body></html>
                """.trimIndent(),
            )
            val fahrenheitUser = ConsoleWebmanClient.probe("127.0.0.1", server.address.port).getOrThrow()
            assertEquals(60, fahrenheitUser.cpuTempC)
            assertEquals(65, fahrenheitUser.rsxTempC)
            assertFalse(fahrenheitUser.isLiteEdition)
            assertFalse(fahrenheitUser.isAdmin)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun getStatusRejectsNonWebmanServerAndHttpErrors() = runBlocking {
        val nonWebman = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val errorServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            nonWebman.createContext("/") { exchange ->
                val html = "<html><body><h1>Welcome to nginx</h1></body></html>".toByteArray()
                exchange.sendResponseHeaders(200, html.size.toLong())
                exchange.responseBody.use { it.write(html) }
            }
            nonWebman.start()

            errorServer.createContext("/") { exchange ->
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            }
            errorServer.start()

            assertTrue(ConsoleWebmanClient.getStatus("127.0.0.1", nonWebman.address.port).isFailure)
            assertTrue(ConsoleWebmanClient.getStatus("127.0.0.1", errorServer.address.port).exceptionOrNull() is ConsoleWebmanException.NotFound)
            assertNull(ConsoleWebmanClient.parseStatusBody("127.0.0.1", 80, "<html>plain page</html>"))
        } finally {
            nonWebman.stop(0)
            errorServer.stop(0)
        }
    }

    @Test
    fun getDeviceNameReadsBinaryXRegistryAndFallsBackWithOnDemandAdminRetry() = runBlocking {
        val xregBytes = buildSyntheticXRegistry("Console da Sala")
        val binaryServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val fallbackServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val adminEnabled = AtomicBoolean(false)
        val seenPaths = CopyOnWriteArrayList<String>()
        try {
            binaryServer.createContext("/") { exchange ->
                seenPaths += exchange.requestURI.rawPath
                if (exchange.requestURI.rawPath == "/dev_flash2/etc/xRegistry.sys") {
                    exchange.sendResponseHeaders(200, xregBytes.size.toLong())
                    exchange.responseBody.use { it.write(xregBytes) }
                } else {
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                }
            }
            binaryServer.start()

            assertEquals("Console da Sala", ConsoleWebmanClient.getDeviceName("127.0.0.1", binaryServer.address.port))
            assertTrue("/dev_flash2/etc/xRegistry.sys" in seenPaths)

            seenPaths.clear()
            fallbackServer.createContext("/") { exchange ->
                val uri = exchange.requestURI.toString()
                seenPaths += uri
                when {
                    uri.startsWith("/dev_flash2/etc/xRegistry.sys") -> {
                        exchange.sendResponseHeaders(404, -1)
                        exchange.close()
                    }
                    uri.startsWith("/cpursx.ps3") -> {
                        val footer = if (adminEnabled.get()) "" else " [USER]"
                        val html = "<html><body><b>webMAN 1.47.50<br>CPU: 50°C RSX: 55°C<hr>webMAN 1.47.50 - Simple Web Server$footer</body></html>".toByteArray()
                        exchange.sendResponseHeaders(200, html.size.toLong())
                        exchange.responseBody.use { it.write(html) }
                    }
                    uri.startsWith("/admin.ps3?enable&pwd=secret") -> {
                        adminEnabled.set(true)
                        val html = "<html><body>[ADMIN] Enabled<hr>webMAN 1.47.50</body></html>".toByteArray()
                        exchange.sendResponseHeaders(200, html.size.toLong())
                        exchange.responseBody.use { it.write(html) }
                    }
                    uri.startsWith("/xmb.ps3\$xregistry") -> {
                        if (!adminEnabled.get()) {
                            val err = "ADMIN Disabled".toByteArray()
                            exchange.sendResponseHeaders(400, err.size.toLong())
                            exchange.responseBody.use { it.write(err) }
                        } else {
                            val ok = "=> Sala VIP<br>".toByteArray()
                            exchange.sendResponseHeaders(200, ok.size.toLong())
                            exchange.responseBody.use { it.write(ok) }
                        }
                    }
                    else -> {
                        exchange.sendResponseHeaders(404, -1)
                        exchange.close()
                    }
                }
            }
            fallbackServer.start()

            val nickname = ConsoleWebmanClient.getDeviceName("127.0.0.1", fallbackServer.address.port, "secret")
            assertEquals("Sala VIP", nickname)
            assertTrue(seenPaths.any { it.startsWith("/admin.ps3?enable&pwd=secret") })
        } finally {
            binaryServer.stop(0)
            fallbackServer.stop(0)
        }
    }

    @Test
    fun sendConnectNotificationHitsPopupEndpointWithCloseHeader() = runBlocking {
        val capturedPath = AtomicReference<String?>(null)
        val connectionHeader = AtomicReference<String?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/") { exchange ->
                capturedPath.set(exchange.requestURI.toString())
                connectionHeader.set(exchange.requestHeaders.getFirst("Connection"))
                val ok = "OK".toByteArray()
                exchange.sendResponseHeaders(200, ok.size.toLong())
                exchange.responseBody.use { it.write(ok) }
            }
            server.start()

            ConsoleWebmanClient.sendConnectNotification("127.0.0.1", server.address.port, "CellDroidKit conectado").getOrThrow()
            val path = capturedPath.get().orEmpty()
            assertTrue(path.startsWith("/popup.ps3?"))
            assertTrue(path.contains("CellDroidKit"))
            assertTrue(path.endsWith("&icon=5&snd=8"))
            assertEquals("close", connectionHeader.get()?.lowercase())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun parseStatusBodyExtractsFanHddRamUptimeAndSanitizesFirmware() {
        val html = """
            <html><body>
            <b>webMAN 1.47.50<br>
            <font>CPU: 67°C MAX: 68°C<br>RSX: 76°C</font>
            <a href="/cpursx.ps3?mode">FAN SPEED: 42% (0x6B)</a>
            <a href="/dev_hdd0">HDD: 214.5 GB free</a>
            MEM: 102,400 KB (XMB)
            <a href="/cpursx.ps3"><label title="Startup">Up</label> 0d 01:23:45</a>
            <a href="/setup.ps3">NOR FW: 4.91 CEX Cobra 8.5 PS3<br></a>
            <hr>webMAN 1.47.50 - Simple Web Server [USER]
            </body></html>
        """.trimIndent()
        val parsed = ConsoleWebmanClient.parseStatusBody("192.168.1.50", 80, html)!!
        assertEquals(67, parsed.cpuTempC)
        assertEquals(76, parsed.rsxTempC)
        assertEquals(42, parsed.fanPercent)
        assertEquals(ConsoleFanMode.DYNAMIC, parsed.fanMode)
        assertEquals(68, parsed.fanTargetValue)
        assertEquals("214.5 GB free", parsed.freeHddText)
        assertEquals(102_400L, parsed.freeRamKb)
        assertEquals("0d 01:23:45", parsed.uptime)
        assertEquals("4.91 CEX Cobra 8.5", parsed.firmware)
        assertFalse(parsed.firmware!!.contains("PS3", ignoreCase = true))
        assertFalse(parsed.isAdmin)
    }

    @Test
    fun scanSubnetRejectsInvalidPrefixAndInvalidPortSafely() = runBlocking {
        assertTrue(ConsoleWebmanClient.scanSubnet("invalid", "127.0.0.1", 80).isEmpty())
        assertTrue(ConsoleWebmanClient.scanSubnet("192.168", "127.0.0.1", 80).isEmpty())
        assertTrue(ConsoleWebmanClient.scanSubnet("192.168.1.999", "127.0.0.1", 80).isEmpty())
        assertTrue(ConsoleWebmanClient.scanSubnet("192.168.1", "192.168.1.2", 0).isEmpty())
        assertTrue(ConsoleWebmanClient.scanSubnet("192.168.1", "192.168.1.2", 70000).isEmpty())
    }

    private fun buildSyntheticXRegistry(nickname: String): ByteArray {
        val bytes = ByteArray(0x10200)
        val offString = 0x0100
        val keyBytes = "/setting/system/nickname".toByteArray(Charsets.UTF_8)
        val keyLenPos = offString + 0x12
        bytes[keyLenPos] = ((keyBytes.size ushr 8) and 0xFF).toByte()
        bytes[keyLenPos + 1] = (keyBytes.size and 0xFF).toByte()
        System.arraycopy(keyBytes, 0, bytes, keyLenPos + 3, keyBytes.size)

        val entry = 0x10000
        val valBytes = nickname.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        bytes[entry] = 0
        bytes[entry + 1] = 1
        bytes[entry + 2] = ((offString ushr 8) and 0xFF).toByte()
        bytes[entry + 3] = (offString and 0xFF).toByte()
        bytes[entry + 6] = ((valBytes.size ushr 8) and 0xFF).toByte()
        bytes[entry + 7] = (valBytes.size and 0xFF).toByte()
        bytes[entry + 8] = 2
        System.arraycopy(valBytes, 0, bytes, entry + 9, valBytes.size)

        val nextEntry = entry + 9 + valBytes.size + 1
        bytes[nextEntry + 2] = 0xCC.toByte()
        bytes[nextEntry + 3] = 0xDD.toByte()
        return bytes
    }
}
