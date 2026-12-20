package dev.celldroid.filespkg

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalPkgHttpServerTest {

    private fun awaitClients(status: PkgClientTransferStatus) = runBlocking {
        withTimeout(5_000) {
            server.state.first { snapshot -> snapshot.clients.any { it.status == status } }.clients
        }
    }

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var rootDir: File
    private lateinit var safDocs: FakeModuleDocuments
    private lateinit var server: LocalPkgHttpServer

    @Before
    fun setUp() {
        rootDir = tmp.newFolder("pkg_server_root")
        safDocs = FakeModuleDocuments(tmp.newFolder("saf_stage"))
        server = LocalPkgHttpServer()
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) {
            server.close()
        }
    }

    private data class RawHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    /** Cliente HTTP/1.1 independente sobre `java.net.Socket` puro (sem cache nem retentativa implícita). */
    private fun rawHttpRequest(
        port: Int,
        method: String,
        rawTarget: String,
        headers: Map<String, String> = emptyMap(),
    ): RawHttpResponse {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 10_000
            val req = buildString {
                append(method).append(' ').append(rawTarget).append(" HTTP/1.1\r\n")
                append("Host: 127.0.0.1:").append(port).append("\r\n")
                for ((k, v) in headers) {
                    append(k).append(": ").append(v).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            val out = sock.getOutputStream()
            out.write(req.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            val input = sock.getInputStream()
            val statusLine = readHeaderLine(input) ?: error("EOF waiting for HTTP status line")
            val parts = statusLine.split(' ', limit = 3)
            val statusCode = parts[1].toInt()

            val respHeaders = LinkedHashMap<String, String>()
            while (true) {
                val line = readHeaderLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    respHeaders[key] = value
                }
            }

            val bodyBuf = ByteArrayOutputStream()
            val chunk = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                bodyBuf.write(chunk, 0, n)
            }
            return RawHttpResponse(
                statusCode = statusCode,
                headers = respHeaders,
                body = bodyBuf.toByteArray(),
            )
        }
    }

    private fun readHeaderLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        var any = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (any) out.toByteArray().toString(Charsets.ISO_8859_1) else null
            any = true
            if (b == '\n'.code) {
                val arr = out.toByteArray()
                val len = if (arr.isNotEmpty() && arr.last() == '\r'.code.toByte()) arr.size - 1 else arr.size
                return String(arr, 0, len, Charsets.ISO_8859_1)
            }
            out.write(b)
        }
    }

    @Test
    fun servesLocalAndSafPackagesOverGetAndHeadWithExactBytesAndManifest() {
        val localPkgBytes = syntheticPkgBytes(220_000, seed = 101)
        val safPkgBytes = syntheticPkgBytes(145_500, seed = 202)
        val localFile = File(rootDir, "local_bundle.pkg").apply { writeBytes(localPkgBytes) }
        val safTree = safDocs.createRootTree("USB_PKG")
        val safUri = safDocs.seedFile(safTree, "usb_addon.pkg", safPkgBytes)

        val addLocal = server.addLocalFiles(listOf(localFile), allowedRoot = rootDir)
        assertEquals(1, addLocal.addedItems.size)
        val addSaf = server.addSafPackage(safUri, "usb_addon.pkg", knownSizeBytes = null, documents = safDocs)
        assertEquals(1, addSaf.addedItems.size)

        val started = server.start(advertisedHost = "127.0.0.1", requestedPort = 0)
        assertTrue(started.isRunning)
        assertTrue(started.boundPort > 0)

        // HEAD não deve trafegar corpo, mas deve informar tamanho exato e suporte a Range
        val headResp = rawHttpRequest(started.boundPort, "HEAD", "/pkg/local_bundle.pkg")
        assertEquals(200, headResp.statusCode)
        assertEquals("bytes", headResp.headers["accept-ranges"])
        assertEquals(localPkgBytes.size.toString(), headResp.headers["content-length"])
        assertEquals(0, headResp.body.size)

        // GET completo do pacote local e do pacote USB/SAF
        val getLocal = rawHttpRequest(started.boundPort, "GET", "/pkg/local_bundle.pkg")
        assertEquals(200, getLocal.statusCode)
        assertArrayEquals(localPkgBytes, getLocal.body)
        assertEquals(sha256HexOf(localPkgBytes), sha256HexOf(getLocal.body))

        val getSaf = rawHttpRequest(started.boundPort, "GET", "/pkg/usb_addon.pkg")
        assertEquals(200, getSaf.statusCode)
        assertArrayEquals(safPkgBytes, getSaf.body)
        assertEquals(sha256HexOf(safPkgBytes), sha256HexOf(getSaf.body))

        // Manifesto JSON lista somente os 2 itens autorizados
        val manifestResp = rawHttpRequest(started.boundPort, "GET", "/packages.json")
        assertEquals(200, manifestResp.statusCode)
        val json = Json.parseToJsonElement(manifestResp.body.toString(Charsets.UTF_8)).jsonObject
        assertEquals(2, json["packageCount"]!!.jsonPrimitive.int)
        assertTrue(json["httpDeliveryOnly"]!!.jsonPrimitive.content.toBoolean())
        val pkgs = json["packages"]!!.jsonArray
        assertEquals(
            listOf("local_bundle.pkg", "usb_addon.pkg"),
            pkgs.map { it.jsonObject["alias"]!!.jsonPrimitive.content },
        )
        assertEquals(localPkgBytes.size.toLong(), pkgs[0].jsonObject["sizeBytes"]!!.jsonPrimitive.long)
    }

    @Test
    fun supportsByteRangesSuffixRangesIfRangeAnd416NotSatisfiable() {
        val payload = syntheticPkgBytes(180_000, seed = 33)
        val pkgFile = File(rootDir, "ranged_title.pkg").apply { writeBytes(payload) }
        server.addLocalFiles(listOf(pkgFile), allowedRoot = rootDir)
        val snap = server.start("127.0.0.1", 0)
        val port = snap.boundPort

        // Intervalo fechado bytes=1000-4999
        val midRange = rawHttpRequest(port, "GET", "/pkg/ranged_title.pkg", mapOf("Range" to "bytes=1000-4999"))
        assertEquals(206, midRange.statusCode)
        assertEquals("bytes 1000-4999/${payload.size}", midRange.headers["content-range"])
        assertEquals("4000", midRange.headers["content-length"])
        assertArrayEquals(payload.copyOfRange(1000, 5000), midRange.body)

        // HEAD com Range
        val headRange = rawHttpRequest(port, "HEAD", "/pkg/ranged_title.pkg", mapOf("Range" to "bytes=1000-4999"))
        assertEquals(206, headRange.statusCode)
        assertEquals("4000", headRange.headers["content-length"])
        assertEquals(0, headRange.body.size)

        // Sufixo bytes=-2048
        val suffixRange = rawHttpRequest(port, "GET", "/pkg/ranged_title.pkg", mapOf("Range" to "bytes=-2048"))
        assertEquals(206, suffixRange.statusCode)
        assertArrayEquals(payload.copyOfRange(payload.size - 2048, payload.size), suffixRange.body)

        // If-Range divergente do ETag atual deve entregar 200 completo (RFC 9110)
        val mismatchedIfRange = rawHttpRequest(
            port = port,
            method = "GET",
            rawTarget = "/pkg/ranged_title.pkg",
            headers = mapOf("Range" to "bytes=0-99", "If-Range" to "\"stale-etag\""),
        )
        assertEquals(200, mismatchedIfRange.statusCode)
        assertArrayEquals(payload, mismatchedIfRange.body)

        // Intervalos inválidos / fora do tamanho devem retornar 416 Range Not Satisfiable
        for (badRange in listOf("bytes=180000-", "bytes=900-200", "bytes=-0", "items=0-10")) {
            val bad = rawHttpRequest(port, "GET", "/pkg/ranged_title.pkg", mapOf("Range" to badRange))
            assertEquals("Esperava 416 para $badRange", 416, bad.statusCode)
            assertEquals("bytes */${payload.size}", bad.headers["content-range"])
            assertEquals(0, bad.body.size)
        }
    }

    @Test
    fun handlesMidTransferInterruptionAndExactRangeResumptionWhileDistinguishingConsoleInstall() {
        val original = syntheticPkgBytes(260_000, seed = 77)
        val pkgFile = File(rootDir, "large_patch.pkg").apply { writeBytes(original) }
        server.addLocalFiles(listOf(pkgFile), allowedRoot = rootDir)
        val port = server.start("127.0.0.1", 0).boundPort

        // Injeta queda de conexão após o primeiro bloco enviado
        var faultFired = false
        server.transferFaultInjector = { alias, sent ->
            if (!faultFired && alias == "large_patch.pkg" && sent >= 64 * 1024L) {
                faultFired = true
                true
            } else {
                false
            }
        }

        val interrupted = rawHttpRequest(port, "GET", "/pkg/large_patch.pkg")
        server.transferFaultInjector = null

        assertTrue("Primeira conexão deve ter sido interrompida antes do fim", interrupted.body.size in 1 until original.size)
        assertArrayEquals(original.copyOfRange(0, interrupted.body.size), interrupted.body)

        // The client sees EOF before the worker publishes its final transfer record.
        val afterInterruptRecords = awaitClients(PkgClientTransferStatus.INTERRUPTED)
        assertTrue(
            "Servidor deve registrar transferência interrompida e retomável via Range",
            afterInterruptRecords.any {
                it.status == PkgClientTransferStatus.INTERRUPTED && it.resumableViaRange
            },
        )

        // Retomada via Range a partir do deslocamento exato já recebido
        val resumeOffset = interrupted.body.size
        val resumed = rawHttpRequest(
            port = port,
            method = "GET",
            rawTarget = "/pkg/large_patch.pkg",
            headers = mapOf("Range" to "bytes=$resumeOffset-"),
        )
        assertEquals(206, resumed.statusCode)
        assertEquals(
            "bytes $resumeOffset-${original.size - 1}/${original.size}",
            resumed.headers["content-range"],
        )

        val reconstructed = interrupted.body + resumed.body
        assertEquals(original.size, reconstructed.size)
        assertArrayEquals(original, reconstructed)
        assertEquals(sha256HexOf(original), sha256HexOf(reconstructed))

        // Download completo adicional verifica diferenciação explícita entre entrega HTTP e instalação no Console
        val completeGet = rawHttpRequest(port, "GET", "/pkg/large_patch.pkg")
        assertEquals(200, completeGet.statusCode)
        assertArrayEquals(original, completeGet.body)

        val deliveredRecord = awaitClients(PkgClientTransferStatus.HTTP_DELIVERED).last { it.status == PkgClientTransferStatus.HTTP_DELIVERED }
        assertTrue(
            "Entrega HTTP deve marcar httpDeliveredOnly = true",
            deliveredRecord.httpDeliveredOnly,
        )
        assertFalse(
            "Servir o arquivo via HTTP nunca deve afirmar instalação confirmada no Console",
            deliveredRecord.consoleInstallConfirmed,
        )
    }

    @Test
    fun resolvesDuplicatePackageNamesAcrossFoldersWithoutCollision() {
        val dirA = File(rootDir, "disc_a").apply { mkdirs() }
        val dirB = File(rootDir, "disc_b").apply { mkdirs() }
        val bytesA = syntheticPkgBytes(12_345, seed = 1)
        val bytesB = syntheticPkgBytes(23_456, seed = 2)
        val pkgA = File(dirA, "content.pkg").apply { writeBytes(bytesA) }
        val pkgB = File(dirB, "content.pkg").apply { writeBytes(bytesB) }

        val firstAdd = server.addLocalFiles(listOf(pkgA), allowedRoot = rootDir)
        assertTrue(firstAdd.conflictsResolved.isEmpty())
        assertEquals("content.pkg", firstAdd.addedItems.single().alias)

        val secondAdd = server.addLocalFiles(listOf(pkgB), allowedRoot = rootDir)
        assertEquals(1, secondAdd.conflictsResolved.size)
        assertEquals("content.pkg", secondAdd.conflictsResolved.single().originalName)
        assertEquals("content_2.pkg", secondAdd.conflictsResolved.single().assignedAlias)

        val port = server.start("127.0.0.1", 0).boundPort
        val respA = rawHttpRequest(port, "GET", "/pkg/content.pkg")
        val respB = rawHttpRequest(port, "GET", "/pkg/content_2.pkg")
        assertEquals(200, respA.statusCode)
        assertEquals(200, respB.statusCode)
        assertArrayEquals(bytesA, respA.body)
        assertArrayEquals(bytesB, respB.body)
    }

    @Test
    fun blocksUnauthorizedSiblingFilesPathTraversalAndNonLocalHosts() {
        val authorizedBytes = syntheticPkgBytes(8192, seed = 9)
        val authorizedFile = File(rootDir, "shared_only.pkg").apply { writeBytes(authorizedBytes) }
        File(rootDir, "unshared_sibling.pkg").writeBytes(syntheticPkgBytes(4096, seed = 10))
        File(rootDir, "notes.txt").writeText("private-notes")
        val outsidePkg = tmp.newFile("outside_root.pkg").apply { writeBytes(syntheticPkgBytes(1024, seed = 11)) }

        // Rejeita arquivo fora de allowedRoot ao tentar adicionar
        try {
            server.addLocalFiles(listOf(outsidePkg), allowedRoot = rootDir)
            fail("Arquivo fora da raiz autorizada deve ser rejeitado")
        } catch (e: PkgServerException) {
            assertEquals(PkgServerErrorKind.OUTSIDE_ROOT, e.kind)
        }

        // Rejeita extensão diferente de .pkg
        try {
            server.addLocalFiles(listOf(File(rootDir, "notes.txt")), allowedRoot = rootDir)
            fail("Arquivo não-.pkg não pode entrar na lista do servidor")
        } catch (e: PkgServerException) {
            assertEquals(PkgServerErrorKind.ONLY_PKG_ALLOWED, e.kind)
        }

        server.addLocalFiles(listOf(authorizedFile), allowedRoot = rootDir)

        // Rejeita bind em host público fora da rede local
        try {
            server.start(advertisedHost = "8.8.8.8", requestedPort = 0)
            fail("Host público deve ser rejeitado")
        } catch (e: PkgServerException) {
            assertEquals(PkgServerErrorKind.NON_LOCAL_HOST, e.kind)
        }

        val port = server.start("127.0.0.1", 0).boundPort

        val unauthorizedProbes = listOf(
            "/pkg/unshared_sibling.pkg",
            "/unshared_sibling.pkg",
            "/pkg/notes.txt",
            "/notes.txt",
            "/pkg/../outside_root.pkg",
            "/pkg/%2e%2e/outside_root.pkg",
            "/pkg/..%2foutside_root.pkg",
            "/pkg/shared_only.pkg/extra",
            "/etc/passwd",
        )
        for (probe in unauthorizedProbes) {
            val resp = rawHttpRequest(port, "GET", probe)
            assertEquals("Esperava 403 Forbidden para $probe", 403, resp.statusCode)
        }

        // Método não suportado (POST)
        val postResp = rawHttpRequest(port, "POST", "/pkg/shared_only.pkg")
        assertEquals(405, postResp.statusCode)

        assertTrue(
            "Tentativas não autorizadas devem ficar registradas como BLOCKED",
            server.state.value.clients.any { it.status == PkgClientTransferStatus.BLOCKED },
        )
    }

    @Test
    fun detectsPortInUseInvalidPortsMutationLockAndRevokesAccessOnStop() {
        val pkgFile = File(rootDir, "session_item.pkg").apply { writeBytes(syntheticPkgBytes(4096, seed = 19)) }

        // Iniciar sem pacotes deve falhar
        try {
            server.start("127.0.0.1", 0)
            fail("Iniciar servidor sem pacotes deve falhar")
        } catch (e: PkgServerException) {
            assertEquals(PkgServerErrorKind.NO_PACKAGES_TO_SERVE, e.kind)
        }

        server.addLocalFiles(listOf(pkgFile), allowedRoot = rootDir)

        // Portas inválidas
        for (invalidPort in listOf(-1, 80, 1023, 65536)) {
            try {
                server.start("127.0.0.1", invalidPort)
                fail("Porta inválida $invalidPort deveria falhar")
            } catch (e: PkgServerException) {
                assertEquals(PkgServerErrorKind.INVALID_PORT, e.kind)
            }
        }

        // Porta já ocupada
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { occupied ->
            try {
                server.start("127.0.0.1", occupied.localPort)
                fail("Porta ocupada ${occupied.localPort} deveria lançar PORT_IN_USE")
            } catch (e: PkgServerException) {
                assertEquals(PkgServerErrorKind.PORT_IN_USE, e.kind)
            }
        }

        // Sessão iniciada bloqueia mutação da lista até parar
        val snap = server.start("127.0.0.1", 0)
        val activePort = snap.boundPort
        try {
            server.clearAuthorizedItems()
            fail("Mutação durante sessão ativa deveria falhar")
        } catch (e: PkgServerException) {
            assertEquals(PkgServerErrorKind.SERVER_RUNNING_MODIFY, e.kind)
        }

        assertEquals(200, rawHttpRequest(activePort, "HEAD", "/pkg/session_item.pkg").statusCode)

        // Parar encerra imediatamente o socket de escuta e revoga o acesso HTTP
        server.stop()
        assertFalse(server.isRunning)
        assertFalse(server.state.value.isRunning)
        try {
            Socket("127.0.0.1", activePort).close()
            fail("Conexão TCP deveria ser recusada após stop()")
        } catch (_: ConnectException) {
            // Esperado: porta fechada.
        }
    }
}
