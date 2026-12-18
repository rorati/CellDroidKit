package dev.celldroid.core

import dev.celldroid.core.net.LanLoaderClient
import dev.celldroid.core.net.LanLogEntry
import dev.celldroid.core.net.LanLogReceiver
import dev.celldroid.core.net.LanSendRequest
import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.TaskCancelledException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LanToolsTest {
    @Test
    fun prepareTransferHandlesZlibAndZipBypassAndArgsLimit() {
        val compressible = ("PSL1GHT_TEST_PAYLOAD_".repeat(500)).toByteArray()
        val prep = LanLoaderClient.prepareTransfer("dir/sub/test.self", compressible, listOf("-v", "--net"), compressWithZlib = true)
        assertTrue(prep.compressed)
        val bb = ByteBuffer.wrap(prep.header).order(ByteOrder.BIG_ENDIAN)
        assertEquals('H'.code.toByte(), prep.header[0])
        assertEquals('A'.code.toByte(), prep.header[1])
        assertEquals('X'.code.toByte(), prep.header[2])
        assertEquals('X'.code.toByte(), prep.header[3])
        assertEquals(0.toByte(), prep.header[4])
        assertEquals(5.toByte(), prep.header[5])
        assertEquals(prep.argsBytes.size, bb.getShort(6).toInt() and 0xFFFF)
        assertEquals(prep.payloadToSend.size, bb.getInt(8))
        assertEquals(compressible.size, bb.getInt(12))
        assertEquals("test.self\u0000-v\u0000--net\u0000", prep.argsBytes.toString(Charsets.UTF_8))

        val zipPayload = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + ByteArray(256)
        val zipPrep = LanLoaderClient.prepareTransfer("bundle.zip", zipPayload, emptyList(), compressWithZlib = true)
        assertFalse(zipPrep.compressed)
        val zipBb = ByteBuffer.wrap(zipPrep.header).order(ByteOrder.BIG_ENDIAN)
        assertEquals(zipPayload.size, zipBb.getInt(8))
        assertEquals(0, zipBb.getInt(12))

        val tooLongArgs = listOf("a".repeat(1030))
        assertThrows(IllegalArgumentException::class.java) {
            LanLoaderClient.encodeArgs("app.self", tooLongArgs)
        }
    }

    @Test(timeout = 8000)
    fun largePayloadBypassesCompressionAndBlockedWritesAreInterrupted() {
        val bytes = ByteArray(16 * 1024 * 1024 + 1)
        val prepared = LanLoaderClient.prepareTransfer("large", bytes, emptyList(), true)
        assertFalse(prepared.compressed)
        assertTrue(prepared.payloadToSend === bytes)
        val host = "127.0.0.1"
        ServerSocket(0, 1, InetAddress.getByName(host)).use { server ->
            val req = LanSendRequest(host, server.localPort, "large", bytes, writeTimeoutMs = 150)
            assertThrows(java.net.SocketTimeoutException::class.java) { LanLoaderClient.send(req) }
            server.accept().close()
            val token = AtomicCancellationToken()
            val worker = java.util.concurrent.FutureTask { LanLoaderClient.send(req.copy(writeTimeoutMs = 10_000), cancellation = token) }
            Thread(worker).apply { isDaemon = true }.start()
            server.accept().use {
                token.cancel()
                val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { worker.get(3, TimeUnit.SECONDS) }
                assertTrue(error.cause is TaskCancelledException)
            }
        }
    }

    @Test
    fun sendTransfersExactHaxxPacketOverLoopbackAndSupportsCancel() {
        val payload = ByteArray(16_384) { ((it * 7) and 0x7F).toByte() }
        val received = ByteArrayOutputStream()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val serverLatch = CountDownLatch(1)
            var headerBytes = ByteArray(0)
            var trailerArgs = ByteArray(0)
            val t = Thread {
                server.accept().use { sock ->
                    val dis = DataInputStream(sock.getInputStream())
                    val hdr = ByteArray(16)
                    dis.readFully(hdr)
                    headerBytes = hdr
                    val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
                    val argsLen = bb.getShort(6).toInt() and 0xFFFF
                    val sentLen = bb.getInt(8)
                    val sent = ByteArray(sentLen)
                    dis.readFully(sent)
                    received.write(sent)
                    val args = ByteArray(argsLen)
                    dis.readFully(args)
                    trailerArgs = args
                }
                serverLatch.countDown()
            }
            t.start()

            var progressSeen = 0
            val res = LanLoaderClient.send(
                request = LanSendRequest(
                    host = "127.0.0.1",
                    port = server.localPort,
                    fileName = "/sdcard/app.self",
                    payloadBytes = payload,
                    arguments = listOf("arg1"),
                    compressWithZlib = true,
                ),
                progressListener = { progressSeen++ },
            )
            assertTrue(serverLatch.await(5, TimeUnit.SECONDS))
            assertTrue(progressSeen >= 2)
            assertTrue(res.compressed)
            assertEquals("app.self", res.fileName)
            val bb = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
            val uncompressedLen = bb.getInt(12)
            assertEquals(payload.size, uncompressedLen)

            val inflater = Inflater()
            inflater.setInput(received.toByteArray())
            val out = ByteArray(uncompressedLen)
            val inflatedLen = inflater.inflate(out)
            inflater.end()
            assertEquals(payload.size, inflatedLen)
            assertTrue(payload.contentEquals(out))
            assertEquals("app.self\u0000arg1\u0000", trailerArgs.toString(Charsets.UTF_8))
        }

        val token = AtomicCancellationToken().apply { cancel() }
        assertThrows(TaskCancelledException::class.java) {
            LanLoaderClient.send(
                request = LanSendRequest(
                    host = "127.0.0.1",
                    port = 4299,
                    fileName = "a.self",
                    payloadBytes = payload,
                ),
                cancellation = token,
            )
        }
    }

    @Test
    fun udpReceiverCapturesDatagramsAndStopsCleanly() {
        val entries = CopyOnWriteArrayList<LanLogEntry>()
        val latch = CountDownLatch(2)
        LanLogReceiver(requestedPort = 0).use { receiver ->
            receiver.start(
                onEntry = { entry ->
                    entries += entry
                    latch.countDown()
                },
            )
            assertTrue(receiver.isRunning)
            assertTrue(receiver.boundPort > 0)

            val msg = "linha 1 sdk\nlinha 2 net_printf\n".toByteArray(Charsets.UTF_8)
            DatagramSocket().use { sender ->
                val pkt = DatagramPacket(msg, msg.size, InetAddress.getByName("127.0.0.1"), receiver.boundPort)
                sender.send(pkt)
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("linha 1 sdk", "linha 2 net_printf"), entries.map { it.message })
            receiver.stop()
            assertFalse(receiver.isRunning)
            repeat(3) {
                receiver.start(onEntry = {})
                assertTrue(receiver.isRunning)
                receiver.stop()
            }
        }
    }

    @Test
    fun sendFileStreamsUncompressedZipAndCompressedOverLoopback() {
        val workDir = Files.createTempDirectory("lantest_stream").toFile()
        try {
            val rawBytes = ByteArray(150_000) { ((it * 31 + 7) and 0xFF).toByte() }
            val zipBytes = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + ByteArray(80_000) { (it and 0xFF).toByte() }
            val compressibleBytes = ("PSL1GHT_STREAM_TEST_".repeat(10_000)).toByteArray()

            data class Case(val name: String, val payload: ByteArray, val compress: Boolean, val expectCompressed: Boolean)
            val cases = listOf(
                Case("raw.self", rawBytes, compress = false, expectCompressed = false),
                Case("bundle.zip", zipBytes, compress = true, expectCompressed = false),
                Case("big.self", compressibleBytes, compress = true, expectCompressed = true),
            )

            for (c in cases) {
                val file = File(workDir, c.name).apply { writeBytes(c.payload) }
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                    val latch = CountDownLatch(1)
                    var receivedHdr = ByteArray(0)
                    var receivedBody = ByteArray(0)
                    var receivedArgs = ByteArray(0)
                    Thread {
                        server.accept().use { sock ->
                            val dis = DataInputStream(sock.getInputStream())
                            val hdr = ByteArray(16)
                            dis.readFully(hdr)
                            receivedHdr = hdr
                            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
                            val argsLen = bb.getShort(6).toInt() and 0xFFFF
                            val sentLen = bb.getInt(8)
                            val body = ByteArray(sentLen)
                            dis.readFully(body)
                            receivedBody = body
                            val args = ByteArray(argsLen)
                            dis.readFully(args)
                            receivedArgs = args
                        }
                        latch.countDown()
                    }.start()

                    var progressCount = 0
                    val res = LanLoaderClient.sendFile(
                        host = "127.0.0.1",
                        file = file,
                        port = server.localPort,
                        arguments = listOf("--test"),
                        compressWithZlib = c.compress,
                        progressListener = { progressCount++ },
                    )
                    assertTrue(latch.await(5, TimeUnit.SECONDS))
                    assertTrue(progressCount >= 2)
                    assertEquals(c.expectCompressed, res.compressed)
                    assertEquals("${c.name}\u0000--test\u0000", receivedArgs.toString(Charsets.UTF_8))

                    val bb = ByteBuffer.wrap(receivedHdr).order(ByteOrder.BIG_ENDIAN)
                    val uncompressedLen = bb.getInt(12)
                    if (c.expectCompressed) {
                        assertEquals(c.payload.size, uncompressedLen)
                        val inflater = Inflater()
                        inflater.setInput(receivedBody)
                        val inflated = ByteArray(uncompressedLen)
                        val outLen = inflater.inflate(inflated)
                        inflater.end()
                        assertEquals(c.payload.size, outLen)
                        assertTrue(c.payload.contentEquals(inflated))
                    } else {
                        assertEquals(0, uncompressedLen)
                        assertTrue(c.payload.contentEquals(receivedBody))
                    }
                }
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun udpReceiverBatchedCapturesBurstsAndFlushes() {
        val entries = CopyOnWriteArrayList<LanLogEntry>()
        val expectedCount = 80
        val latch = CountDownLatch(expectedCount)
        LanLogReceiver(requestedPort = 0).use { receiver ->
            receiver.startBatched(
                onBatch = { batch ->
                    entries.addAll(batch)
                    repeat(batch.size) { latch.countDown() }
                },
                flushIntervalMs = 25L,
                maxBatchSize = 16,
            )
            DatagramSocket().use { sender ->
                val addr = InetAddress.getByName("127.0.0.1")
                for (i in 0 until expectedCount) {
                    val msg = "burst-$i\n".toByteArray(Charsets.UTF_8)
                    sender.send(DatagramPacket(msg, msg.size, addr, receiver.boundPort))
                }
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertEquals((0 until expectedCount).map { "burst-$it" }, entries.map { it.message })
        }
    }
}
