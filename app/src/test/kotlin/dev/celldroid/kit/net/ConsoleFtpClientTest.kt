package dev.celldroid.kit.net

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConsoleFtpClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun folderConstantsExposeExpectedRemotePaths() {
        assertEquals("/dev_hdd0/PS3ISO", ConsoleIsoFtpFolder.PS3ISO.remotePath)
        assertEquals("/dev_hdd0/PS2ISO", ConsoleIsoFtpFolder.PS2ISO.remotePath)
        assertEquals("/dev_hdd0/PSXISO", ConsoleIsoFtpFolder.PSXISO.remotePath)
        assertEquals("/dev_hdd0/PSPISO", ConsoleIsoFtpFolder.PSPISO.remotePath)
        assertEquals("/dev_hdd0/BDISO", ConsoleIsoFtpFolder.BDISO.remotePath)
        assertEquals("/dev_hdd0/DVDISO", ConsoleIsoFtpFolder.DVDISO.remotePath)
        assertEquals("/dev_hdd0/tmp/wmtmp", ConsoleFtpClient.WMTMP_DIR)
        assertEquals("/dev_hdd0/tmp/wmtmp", ConsoleIsoFtpFolder.WMTMP_DIR)
    }

    @Test
    fun uploadsSingleFileUsingPasvFallbackMkdAndQuit() = runBlocking {
        FakeLoopbackFtpServer(
            supportEpsv = false,
            existingDirs = mutableSetOf("/dev_hdd0"),
        ).use { server ->
            val payload = ByteArray(150_000) { idx -> ((idx * 31) and 0xFF).toByte() }
            val isoFile = File(tmp.root, "game.iso").apply { writeBytes(payload) }

            val progressEvents = mutableListOf<FtpProgress>()
            val client = ConsoleFtpClient()
            val result = client.uploadFiles(
                config = FtpTargetConfig(
                    host = "127.0.0.1",
                    port = server.port,
                    remoteDir = ConsoleIsoFtpFolder.PS3ISO.remotePath,
                ),
                files = listOf(FtpUploadItem.fromFile(isoFile)),
                onProgress = { progressEvents += it },
            )

            assertEquals(listOf("game.iso"), result.uploadedFiles)
            assertEquals(payload.size.toLong(), result.totalBytesSent)
            assertEquals("/dev_hdd0/PS3ISO", result.remoteDir)
            assertArrayEquals(payload, server.storedFiles["/dev_hdd0/PS3ISO/game.iso"])

            assertTrue("Expected USER command", server.commands.contains("USER anonymous"))
            assertTrue("Expected PASS command", server.commands.contains("PASS celldroidkit@local"))
            assertTrue("Expected TYPE I command", server.commands.contains("TYPE I"))
            assertTrue("Expected MKD command", server.commands.contains("MKD /dev_hdd0/PS3ISO"))
            assertTrue("Expected PASV fallback command", server.commands.contains("PASV"))
            assertTrue("Expected STOR command", server.commands.any { it.startsWith("STOR .cdk_tmp_") })
            assertTrue(server.commands.contains("SIZE game.iso"))
            assertTrue(server.commands.any { it.startsWith("RNFR .cdk_tmp_") })
            assertTrue(server.commands.contains("RNTO game.iso"))
            assertTrue("Expected QUIT command", server.commands.contains("QUIT"))

            assertTrue(progressEvents.size >= 3)
            assertEquals(0L, progressEvents.first().bytesSent)
            assertEquals(payload.size.toLong(), progressEvents.last().bytesSent)
            assertEquals(payload.size.toLong(), progressEvents.last().totalBytes)
            assertEquals("game.iso", progressEvents.last().fileName)
            for (i in 1 until progressEvents.size) {
                assertTrue(progressEvents[i].bytesSent >= progressEvents[i - 1].bytesSent)
            }
        }
    }

    @Test
    fun uploadsMultiFileIsoAndSidecarsWithAccurateProgressAndMkd550Tolerance() = runBlocking {
        FakeLoopbackFtpServer(
            supportEpsv = true,
            existingDirs = mutableSetOf("/dev_hdd0"),
            mkdAlwaysReturns550AndCreatesDir = true,
        ).use { server ->
            val isoBytes = ByteArray(140_000) { (it and 0x7F).toByte() }
            val coverBytes = ByteArray(8_192) { ((it * 7) and 0xFF).toByte() }
            val cfgBytes = "CONFIG_DATA_01".encodeToByteArray()

            val items = listOf(
                FtpUploadItem(
                    remoteFileName = "title.iso",
                    sizeBytes = isoBytes.size.toLong(),
                    openInputStream = { ByteArrayInputStream(isoBytes) },
                ),
                FtpUploadItem(
                    remoteFileName = "title.JPG",
                    sizeBytes = coverBytes.size.toLong(),
                    remoteDir = ConsoleFtpClient.WMTMP_DIR,
                    openInputStream = { ByteArrayInputStream(coverBytes) },
                ),
                FtpUploadItem(
                    remoteFileName = "title.iso.CONFIG",
                    sizeBytes = cfgBytes.size.toLong(),
                    openInputStream = { ByteArrayInputStream(cfgBytes) },
                ),
            )

            val events = mutableListOf<FtpProgress>()
            val totalExpected = (isoBytes.size + coverBytes.size + cfgBytes.size).toLong()
            val result = ConsoleFtpClient().uploadFiles(
                config = FtpTargetConfig(
                    host = "127.0.0.1",
                    port = server.port,
                    username = "console",
                    password = "secret",
                    remoteDir = ConsoleIsoFtpFolder.PS2ISO.remotePath,
                ),
                files = items,
                onProgress = { events += it },
            )

            assertEquals(listOf("title.iso", "title.JPG", "title.iso.CONFIG"), result.uploadedFiles)
            assertEquals(totalExpected, result.totalBytesSent)
            assertArrayEquals(isoBytes, server.storedFiles["/dev_hdd0/PS2ISO/title.iso"])
            assertArrayEquals(coverBytes, server.storedFiles["/dev_hdd0/tmp/wmtmp/title.JPG"])
            assertArrayEquals(cfgBytes, server.storedFiles["/dev_hdd0/PS2ISO/title.iso.CONFIG"])
            assertTrue(server.commands.contains("USER console"))
            assertTrue(server.commands.contains("PASS secret"))
            assertTrue(server.commands.contains("EPSV"))

            assertEquals(totalExpected, events.last().bytesSent)
            assertEquals(totalExpected, events.last().totalBytes)
            assertEquals(2, events.last().fileIndex)
            assertEquals(3, events.last().totalFiles)
            assertEquals(cfgBytes.size.toLong(), events.last().fileBytesSent)
            assertEquals(cfgBytes.size.toLong(), events.last().fileTotalBytes)
            assertTrue(events.any { it.fileName == "title.iso" })
            assertTrue(events.any { it.fileName == "title.JPG" })
            assertTrue(events.any { it.fileName == "title.iso.CONFIG" })
        }
    }

    @Test
    fun rejectsCrlfInjectionAndPathTraversalInInputs() = runBlocking {
        val client = ConsoleFtpClient()
        val baseConfig = FtpTargetConfig(host = "127.0.0.1", port = 2121)

        val badNames = listOf(
            "game.iso\r\nDELE other.iso",
            "game.iso\nQUIT",
            "game\u0000.iso",
            "game\u007F.iso",
        )
        for (badName in badNames) {
            assertFtpError(FtpErrorCode.INVALID_INPUT) {
                client.uploadFiles(
                    config = baseConfig,
                    files = listOf(
                        FtpUploadItem(badName, 4L) { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) },
                    ),
                )
            }
        }

        val badPaths = listOf(
            "../evil.iso",
            "sub/game.iso",
            "sub\\game.iso",
            "/abs.iso",
            "..",
            ".",
            "a..b.iso",
        )
        for (badPath in badPaths) {
            assertFtpError(FtpErrorCode.INVALID_REMOTE_PATH) {
                client.uploadFiles(
                    config = baseConfig,
                    files = listOf(
                        FtpUploadItem(badPath, 4L) { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) },
                    ),
                )
            }
        }

        assertFtpError(FtpErrorCode.INVALID_INPUT) {
            client.uploadFiles(
                config = baseConfig.copy(username = "anon\r\nQUIT"),
                files = emptyList(),
            )
        }
        assertFtpError(FtpErrorCode.INVALID_INPUT) {
            client.uploadFiles(
                config = baseConfig.copy(password = "pass\n"),
                files = emptyList(),
            )
        }
        assertFtpError(FtpErrorCode.INVALID_INPUT) {
            client.uploadFiles(
                config = baseConfig.copy(remoteDir = "/dev_hdd0/PS3ISO\r\nCWD /"),
                files = emptyList(),
            )
        }
        assertFtpError(FtpErrorCode.INVALID_REMOTE_PATH) {
            client.uploadFiles(
                config = baseConfig.copy(remoteDir = "/dev_hdd0/../etc"),
                files = emptyList(),
            )
        }
    }

    @Test
    fun rejectsNonLocalIpAddressesAndAcceptsLocalRanges() = runBlocking {
        val publicHosts = listOf("8.8.8.8", "1.1.1.1", "0.0.0.0", "224.0.0.1")
        val client = ConsoleFtpClient()
        for (host in publicHosts) {
            assertFtpError(FtpErrorCode.NON_LOCAL_HOST) {
                client.uploadFiles(
                    config = FtpTargetConfig(host = host, port = 21),
                    files = emptyList(),
                )
            }
        }

        // Mixed DNS resolution containing both private and public address must be rejected.
        val mixedResolverClient = ConsoleFtpClient(
            hostResolver = {
                arrayOf(
                    InetAddress.getByName("192.168.1.50"),
                    InetAddress.getByName("8.8.8.8"),
                )
            },
        )
        assertFtpError(FtpErrorCode.NON_LOCAL_HOST) {
            mixedResolverClient.uploadFiles(
                config = FtpTargetConfig(host = "dual-record.local", port = 21),
                files = emptyList(),
            )
        }

        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("192.168.1.25")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("10.0.0.2")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("172.16.0.10")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("169.254.1.1")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("::1")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("fd12:3456:789a::1")))
        assertFalse(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("8.8.8.8")))
    }

    @Test
    fun rejectsPasvHostMismatchToPreventFtpBounce() = runBlocking {
        FakeLoopbackFtpServer(
            supportEpsv = false,
            existingDirs = mutableSetOf("/dev_hdd0", "/dev_hdd0/PS3ISO"),
            overridePasvHost = "192,168,1,99",
        ).use { server ->
            val client = ConsoleFtpClient()
            assertFtpError(FtpErrorCode.PASV_HOST_MISMATCH) {
                client.uploadFiles(
                    config = FtpTargetConfig(
                        host = "127.0.0.1",
                        port = server.port,
                        remoteDir = ConsoleIsoFtpFolder.PS3ISO.remotePath,
                    ),
                    files = listOf(
                        FtpUploadItem("bounce.iso", 8L) { ByteArrayInputStream(ByteArray(8)) },
                    ),
                )
            }
        }
    }

    @Test
    fun cancellationClosesSocketsPromptlyDuringBlockedIo() = runBlocking {
        val storReached = CountDownLatch(1)
        val serverSawDisconnect = CountDownLatch(1)
        FakeLoopbackFtpServer(
            supportEpsv = false,
            existingDirs = mutableSetOf("/dev_hdd0", "/dev_hdd0/PS3ISO"),
            stallOnStor = true,
            onStorReached = { storReached.countDown() },
            onClientDisconnected = { serverSawDisconnect.countDown() },
        ).use { server ->
            val client = ConsoleFtpClient()
            var cancelled = false
            val job = launch(Dispatchers.IO) {
                try {
                    client.uploadFiles(
                        config = FtpTargetConfig(
                            host = "127.0.0.1",
                            port = server.port,
                            remoteDir = ConsoleIsoFtpFolder.PS3ISO.remotePath,
                            readTimeoutMs = 15_000,
                        ),
                        files = listOf(
                            FtpUploadItem("stalled.iso", 4L) { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) },
                        ),
                    )
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }

            assertTrue("Server did not reach STOR in time", storReached.await(3, TimeUnit.SECONDS))
            job.cancel()
            withTimeout(2_000L) {
                job.join()
            }
            assertTrue("Upload coroutine should finish with CancellationException", cancelled)
            assertTrue(
                "Control socket should close promptly after cancellation",
                serverSawDisconnect.await(2, TimeUnit.SECONDS),
            )
        }
    }

    @Test fun preservesExistingTargetAndCleansOnlyPartialUpload() = runBlocking {
        for (existing in listOf(true, false)) {
            FakeLoopbackFtpServer().use { server ->
                val target = "/dev_hdd0/game.iso"
                val original = byteArrayOf(7)
                if (existing) server.storedFiles[target] = original
                val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = "/dev_hdd0")
                assertFtpError(FtpErrorCode.TRANSFER_FAILED) {
                    ConsoleFtpClient().uploadFiles(config, listOf(FtpUploadItem("game.iso", 10L) {
                        byteArrayOf(1).inputStream()
                    }))
                }
                assertTrue(server.commands.none { it.startsWith("RNTO ") || it == "DELE game.iso" })
                if (existing) {
                    assertArrayEquals(original, server.storedFiles[target])
                    assertTrue(server.commands.none { it.startsWith("STOR ") || it.startsWith("DELE ") })
                } else {
                    val tempName = server.commands.single { it.startsWith("STOR ") }.removePrefix("STOR ")
                    assertTrue(server.commands.contains("DELE $tempName"))
                    assertTrue(server.storedFiles.isEmpty())
                }
            }
        }
    }

    @Test fun overwriteExistingUsesBackupRenameAndDeletesBackupOnSuccess() = runBlocking {
        FakeLoopbackFtpServer(refuseRntoOverExisting = true).use { server ->
            val target = "/dev_hdd0/game.iso"
            server.storedFiles[target] = byteArrayOf(7, 7)
            val replacement = byteArrayOf(1, 2, 3, 4)
            val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = "/dev_hdd0", overwriteExisting = true)
            ConsoleFtpClient().uploadFiles(config, listOf(FtpUploadItem("game.iso", replacement.size.toLong()) {
                replacement.inputStream()
            }))
            assertArrayEquals(replacement, server.storedFiles[target])
            assertTrue(server.commands.none { it == "DELE game.iso" })
            val backupCmd = server.commands.single { it.startsWith("RNTO .cdk_bak_") }
            val backupName = backupCmd.removePrefix("RNTO ")
            assertTrue(server.commands.contains("DELE $backupName"))
            assertEquals(setOf(target), server.storedFiles.keys)
        }
    }

    @Test fun overwriteExistingRestoresOriginalWhenSecondRenameFails() = runBlocking {
        FakeLoopbackFtpServer(refuseRntoOverExisting = true, failTmpRntoAfterBackup = true).use { server ->
            val target = "/dev_hdd0/game.iso"
            val original = byteArrayOf(7, 7)
            server.storedFiles[target] = original
            val replacement = byteArrayOf(1, 2, 3, 4)
            val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = "/dev_hdd0", overwriteExisting = true)
            assertFtpError(FtpErrorCode.TRANSFER_FAILED) {
                ConsoleFtpClient().uploadFiles(config, listOf(FtpUploadItem("game.iso", replacement.size.toLong()) {
                    replacement.inputStream()
                }))
            }
            assertArrayEquals(original, server.storedFiles[target])
            assertEquals(setOf(target), server.storedFiles.keys)
            val tempName = server.commands.single { it.startsWith("STOR .cdk_tmp_") }.removePrefix("STOR ")
            assertTrue(server.commands.contains("DELE $tempName"))
            assertTrue(server.commands.none { it == "DELE game.iso" })
        }
    }

    private suspend fun assertFtpError(expected: FtpErrorCode, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected ConsoleFtpException($expected)")
        } catch (e: ConsoleFtpException) {
            assertEquals(expected, e.code)
        }
    }

    private class FakeLoopbackFtpServer(
        private val supportEpsv: Boolean = false,
        private val existingDirs: MutableSet<String> = mutableSetOf("/dev_hdd0"),
        private val mkdAlwaysReturns550AndCreatesDir: Boolean = false,
        private val overridePasvHost: String? = null,
        private val stallOnStor: Boolean = false,
        private val onStorReached: (() -> Unit)? = null,
        private val onClientDisconnected: (() -> Unit)? = null,
        private val refuseRntoOverExisting: Boolean = false,
        private val failTmpRntoAfterBackup: Boolean = false,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        private val activeSockets = CopyOnWriteArrayList<Closeable>()

        val port: Int get() = serverSocket.localPort
        val commands = CopyOnWriteArrayList<String>()
        val storedFiles = ConcurrentHashMap<String, ByteArray>()

        private val thread = Thread({
            while (!closed.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                activeSockets += client
                handleClient(client)
            }
        }, "fake-ftp-server").apply {
            isDaemon = true
            start()
        }

        private fun handleClient(socket: Socket) {
            var renameFrom = ""
            var currentDir = "/"
            var dataServer: ServerSocket? = null
            try {
                socket.soTimeout = 5_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

                fun send(line: String) {
                    writer.write(line)
                    writer.write("\r\n")
                    writer.flush()
                }

                send("220-Fake Loopback FTP")
                send("220 Ready")

                while (!closed.get()) {
                    val line = reader.readLine() ?: break
                    commands += line
                    val verb = line.substringBefore(' ').uppercase()
                    val arg = if (' ' in line) line.substringAfter(' ') else ""
                    when (verb) {
                        "USER" -> send("331 Password required")
                        "PASS" -> send("230 Logged in")
                        "TYPE" -> send("200 Type set to $arg")
                        "CWD" -> {
                            val normalized = normalizePath(arg)
                            if (normalized in existingDirs) {
                                currentDir = normalized
                                send("250 Directory changed")
                            } else {
                                send("550 Directory not found")
                            }
                        }
                        "MKD" -> {
                            val normalized = normalizePath(arg)
                            existingDirs += normalized
                            if (mkdAlwaysReturns550AndCreatesDir) {
                                send("550 File exists")
                            } else {
                                send("257 \"$normalized\" created")
                            }
                        }
                        "EPSV" -> {
                            if (!supportEpsv) {
                                send("502 Command not implemented")
                            } else {
                                runCatching { dataServer?.close() }
                                val created = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).also {
                                    activeSockets += it
                                }
                                dataServer = created
                                send("229 Entering Extended Passive Mode (|||${created.localPort}|)")
                            }
                        }
                        "PASV" -> {
                            runCatching { dataServer?.close() }
                            val created = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).also {
                                activeSockets += it
                            }
                            dataServer = created
                            val p = created.localPort
                            val p1 = (p shr 8) and 0xFF
                            val p2 = p and 0xFF
                            val hostPart = overridePasvHost ?: "127,0,0,1"
                            send("227 Entering Passive Mode ($hostPart,$p1,$p2)")
                        }
                        "SIZE" -> send(storedFiles["$currentDir/$arg"]?.let { "213 ${it.size}" } ?: "550 Missing")
                        "RNFR" -> {
                            renameFrom = "$currentDir/$arg"
                            send("350 Ready")
                        }
                        "RNTO" -> {
                            val destKey = "$currentDir/$arg"
                            val sourceName = renameFrom.substringAfterLast('/')
                            if (failTmpRntoAfterBackup && sourceName.startsWith(".cdk_tmp_") && arg == "game.iso" && storedFiles.keys.any { it.contains(".cdk_bak_") }) {
                                send("550 Rename failed")
                            } else if (refuseRntoOverExisting && storedFiles.containsKey(destKey)) {
                                send("550 File exists")
                            } else {
                                storedFiles[destKey] = requireNotNull(storedFiles.remove(renameFrom))
                                send("250 Renamed")
                            }
                        }
                        "DELE" -> {
                            storedFiles.remove("$currentDir/$arg")
                            send("250 Deleted")
                        }
                        "STOR" -> {
                            if (stallOnStor) {
                                onStorReached?.invoke()
                                // Block reading control line until client closes the socket.
                                while (!closed.get()) {
                                    if (reader.readLine() == null) break
                                }
                                break
                            }
                            val ds = dataServer
                            if (ds == null) {
                                send("425 Use PASV first")
                            } else {
                                send("150 Opening binary data connection")
                                ds.soTimeout = 5_000
                                val data = ds.accept()
                                activeSockets += data
                                val bytes = ByteArrayOutputStream()
                                data.use { conn ->
                                    conn.getInputStream().copyTo(bytes)
                                }
                                runCatching { ds.close() }
                                dataServer = null
                                val key = if (currentDir == "/") "/$arg" else "$currentDir/$arg"
                                storedFiles[key] = bytes.toByteArray()
                                send("226 Transfer complete")
                            }
                        }
                        "QUIT" -> {
                            send("221 Goodbye")
                            break
                        }
                        else -> send("502 Unknown command")
                    }
                }
            } catch (_: Exception) {
                // Socket closed by client or test teardown.
            } finally {
                runCatching { dataServer?.close() }
                runCatching { socket.close() }
                onClientDisconnected?.invoke()
            }
        }

        private fun normalizePath(path: String): String {
            val parts = path.trim().split('/').filter { it.isNotEmpty() }
            return if (parts.isEmpty()) "/" else "/" + parts.joinToString("/")
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { serverSocket.close() }
                activeSockets.forEach { runCatching { it.close() } }
                runCatching { thread.join(1_500) }
            }
        }
    }
}
