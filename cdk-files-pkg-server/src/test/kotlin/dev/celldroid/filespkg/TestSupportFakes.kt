package dev.celldroid.filespkg

import dev.celldroid.api.HostCryptoService
import dev.celldroid.api.HostMediaService
import dev.celldroid.api.HostNetworkService
import dev.celldroid.api.HostPreferencesService
import dev.celldroid.api.HostStorageService
import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.HostTaskService
import dev.celldroid.api.ModuleDocument
import dev.celldroid.api.ModuleDocuments
import dev.celldroid.api.ModuleServicesV2
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Simulador em memória de `ModuleDocuments` (USB/SAF) sem converter `content://` em `File`.
 */
class FakeModuleDocuments(
    private val tempImportRoot: File,
) : ModuleDocuments {

    private class Node(
        val uri: String,
        var parentUri: String?,
        var name: String,
        val isDirectory: Boolean,
        var bytes: ByteArray = ByteArray(0),
        var freshlyCreated: Boolean = false,
    )

    private val lock = Any()
    private val nodes = LinkedHashMap<String, Node>()
    var nextPickedDirectoryUri: String? = null
    var nextPickedFileUri: String? = null

    fun createRootTree(label: String = "USB_DRIVE"): String = synchronized(lock) {
        val uri = "content://fake.usb.documents/tree/${UUID.randomUUID()}/$label"
        nodes[uri] = Node(uri = uri, parentUri = null, name = label, isDirectory = true)
        uri
    }

    fun seedFile(parentUri: String, name: String, content: ByteArray): String = synchronized(lock) {
        val parent = requireNotNull(nodes[parentUri]) { "Parent SAF URI missing: $parentUri" }
        require(parent.isDirectory)
        val uri = "content://fake.usb.documents/doc/${UUID.randomUUID()}/$name"
        nodes[uri] = Node(
            uri = uri,
            parentUri = parentUri,
            name = name,
            isDirectory = false,
            bytes = content.copyOf(),
            freshlyCreated = false,
        )
        uri
    }

    fun readRawBytes(uri: String): ByteArray = synchronized(lock) {
        requireNotNull(nodes[uri]) { "Missing SAF URI: $uri" }.bytes.copyOf()
    }

    fun displayNameOf(uri: String): String? = synchronized(lock) {
        nodes[uri]?.name
    }

    override suspend fun pick(directory: Boolean): String? =
        if (directory) nextPickedDirectoryUri else nextPickedFileUri

    override fun list(uri: String): List<ModuleDocument> = synchronized(lock) {
        val dir = requireNotNull(nodes[uri]) { "Unknown SAF folder URI: $uri" }
        require(dir.isDirectory) { "Not a directory: $uri" }
        nodes.values.filter { it.parentUri == uri }.map { child ->
            ModuleDocument(
                uri = child.uri,
                name = child.name,
                directory = child.isDirectory,
                size = if (child.isDirectory) 0L else child.bytes.size.toLong(),
            )
        }
    }

    override fun open(uri: String): InputStream = synchronized(lock) {
        val node = requireNotNull(nodes[uri]) { "Unknown SAF document URI: $uri" }
        require(!node.isDirectory) { "Cannot open directory as stream: $uri" }
        ByteArrayInputStream(node.bytes.copyOf())
    }

    override fun create(parent: String, name: String, directory: Boolean): String = synchronized(lock) {
        val parentNode = requireNotNull(nodes[parent]) { "Unknown parent URI: $parent" }
        require(parentNode.isDirectory)
        require(nodes.values.none { it.parentUri == parent && it.name == name }) {
            "SAF duplicate child: $name"
        }
        val uri = "content://fake.usb.documents/doc/${UUID.randomUUID()}/$name"
        nodes[uri] = Node(
            uri = uri,
            parentUri = parent,
            name = name,
            isDirectory = directory,
            freshlyCreated = !directory,
        )
        uri
    }

    override fun writeNew(uri: String): OutputStream {
        synchronized(lock) {
            val node = requireNotNull(nodes[uri]) { "Unknown SAF URI: $uri" }
            require(!node.isDirectory && node.freshlyCreated) { "writeNew only allowed once on fresh document" }
            node.freshlyCreated = false
        }
        return object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                synchronized(lock) {
                    nodes[uri]?.bytes = toByteArray()
                }
            }
        }
    }

    override fun rename(uri: String, name: String): String = synchronized(lock) {
        val old = requireNotNull(nodes.remove(uri)) { "Unknown SAF URI: $uri" }
        require(nodes.values.none { it.parentUri == old.parentUri && it.name == name }) {
            "SAF rename conflict: $name"
        }
        val newUri = "content://fake.usb.documents/doc/${UUID.randomUUID()}/$name"
        nodes[newUri] = Node(
            uri = newUri,
            parentUri = old.parentUri,
            name = name,
            isDirectory = old.isDirectory,
            bytes = old.bytes,
            freshlyCreated = old.freshlyCreated,
        )
        nodes.values.filter { it.parentUri == uri }.forEach { child ->
            child.parentUri = newUri
        }
        newUri
    }

    override fun delete(uri: String): Boolean = synchronized(lock) {
        val target = nodes[uri] ?: return@synchronized false
        fun removeTree(targetUri: String) {
            val children = nodes.values.filter { it.parentUri == targetUri }.map { it.uri }
            children.forEach(::removeTree)
            nodes.remove(targetUri)
        }
        removeTree(target.uri)
        true
    }

    override fun importFile(uri: String): File {
        val data = open(uri).use { it.readBytes() }
        val ext = displayNameOf(uri)?.substringAfterLast('.', "")?.ifBlank { "bin" } ?: "bin"
        tempImportRoot.mkdirs()
        return File.createTempFile("import-", ".$ext", tempImportRoot).also { it.writeBytes(data) }
    }
}

/**
 * Servidor FTP simulado do Console em `java.net.ServerSocket` (`127.0.0.1:0`) com suporte real a:
 * `USER`, `PASS`, `TYPE I`, `CWD`, `PWD`, `EPSV`, `PASV`, `MLSD`, `LIST`, `SIZE`, `REST`,
 * `RETR`, `STOR`, `MKD`, `RMD`, `DELE`, `RNFR`/`RNTO` e `QUIT`, além de injeção controlada de falhas.
 */
class SimulatedConsoleFtpServer(
    private val expectedUser: String = "anonymous",
    private val expectedPassword: String? = null,
) : Closeable {

    private class FsNode(
        val isDirectory: Boolean,
        var bytes: ByteArray = ByteArray(0),
    )

    private val fsLock = Any()
    private val fs = LinkedHashMap<String, FsNode>()
    private val running = AtomicBoolean(true)
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val clientSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "sim-ftp-test").apply { isDaemon = true }
    }

    val port: Int = serverSocket.localPort

    @Volatile var supportEpsv: Boolean = true
    @Volatile var supportMlsd: Boolean = true
    @Volatile var supportSize: Boolean = true
    @Volatile var supportRest: Boolean = true
    @Volatile var pasvAdvertisedIpOverride: String? = null
    @Volatile var retrCutAfterBytesOnce: Int? = null
    @Volatile var failNextPromoteRntoToName: String? = null

    val activeCommandSessions = AtomicInteger(0)
    val maxObservedConcurrentSessions = AtomicInteger(0)

    init {
        synchronized(fsLock) {
            fs["/"] = FsNode(isDirectory = true)
            fs["/dev_hdd0"] = FsNode(isDirectory = true)
            fs["/dev_hdd0/packages"] = FsNode(isDirectory = true)
            fs["/dev_hdd0/GAMES"] = FsNode(isDirectory = true)
            fs["/dev_usb000"] = FsNode(isDirectory = true)
            fs["/dev_flash"] = FsNode(isDirectory = true)
            fs["/dev_blind"] = FsNode(isDirectory = true)
        }
        executor.execute { acceptLoop() }
    }

    fun putFile(remotePath: String, content: ByteArray) = synchronized(fsLock) {
        val clean = normalize(remotePath)
        ensureParentDirsLocked(clean)
        fs[clean] = FsNode(isDirectory = false, bytes = content.copyOf())
    }

    fun putDirectory(remotePath: String) = synchronized(fsLock) {
        val clean = normalize(remotePath)
        ensureParentDirsLocked(clean)
        fs[clean] = FsNode(isDirectory = true)
    }

    fun readFile(remotePath: String): ByteArray? = synchronized(fsLock) {
        fs[normalize(remotePath)]?.takeIf { !it.isDirectory }?.bytes?.copyOf()
    }

    fun exists(remotePath: String): Boolean = synchronized(fsLock) {
        normalize(remotePath) in fs
    }

    fun listRawNames(dirPath: String): List<String> = synchronized(fsLock) {
        val cleanDir = normalize(dirPath)
        fs.keys.filter { key ->
            key != cleanDir && parentOf(key) == cleanDir
        }.map { it.substringAfterLast('/') }.sorted()
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket.close() }
        clientSockets.forEach { runCatching { it.close() } }
        clientSockets.clear()
        executor.shutdownNow()
    }

    private fun acceptLoop() {
        while (running.get() && !serverSocket.isClosed) {
            val sock = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            clientSockets.add(sock)
            executor.execute {
                try {
                    handleSession(sock)
                } finally {
                    clientSockets.remove(sock)
                    runCatching { sock.close() }
                }
            }
        }
    }

    private fun handleSession(control: Socket) {
        val concurrent = activeCommandSessions.incrementAndGet()
        maxObservedConcurrentSessions.accumulateAndGet(concurrent, ::maxOf)
        var passiveListener: ServerSocket? = null
        try {
            control.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(control.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(control.getOutputStream(), Charsets.UTF_8))

            fun reply(code: Int, text: String) {
                writer.write("$code $text\r\n")
                writer.flush()
            }

            reply(220, "Simulated Console FTP Ready")

            var pendingUser: String? = null
            var authenticated = false
            var cwd = "/"
            var restOffset = 0L
            var rnfrSourcePath: String? = null

            while (running.get() && !control.isClosed) {
                val line = reader.readLine() ?: break
                val space = line.indexOf(' ')
                val cmd = (if (space < 0) line else line.substring(0, space)).uppercase(Locale.ROOT)
                val arg = if (space < 0) "" else line.substring(space + 1)

                when (cmd) {
                    "USER" -> {
                        pendingUser = arg
                        if (expectedPassword == null && arg == expectedUser) {
                            authenticated = true
                            reply(230, "Login OK")
                        } else {
                            reply(331, "Password required")
                        }
                    }

                    "PASS" -> {
                        if (pendingUser == expectedUser && (expectedPassword == null || arg == expectedPassword)) {
                            authenticated = true
                            reply(230, "Login OK")
                        } else {
                            reply(530, "Authentication failed")
                        }
                    }

                    "QUIT" -> {
                        reply(221, "Bye")
                        break
                    }

                    else -> {
                        if (!authenticated) {
                            reply(530, "Not logged in")
                            continue
                        }
                        when (cmd) {
                            "TYPE" -> reply(200, "Binary mode set")
                            "PWD" -> reply(257, "\"$cwd\" is current directory")
                            "CWD" -> {
                                val target = resolveInCwd(cwd, arg)
                                val ok = synchronized(fsLock) { fs[target]?.isDirectory == true }
                                if (ok) {
                                    cwd = target
                                    reply(250, "Directory changed to $cwd")
                                } else {
                                    reply(550, "Directory not found")
                                }
                            }

                            "EPSV" -> {
                                if (!supportEpsv) {
                                    reply(502, "EPSV disabled")
                                } else {
                                    runCatching { passiveListener?.close() }
                                    val ds = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
                                    ds.soTimeout = 10_000
                                    passiveListener = ds
                                    reply(229, "Entering Extended Passive Mode (|||${ds.localPort}|)")
                                }
                            }

                            "PASV" -> {
                                runCatching { passiveListener?.close() }
                                val ds = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
                                ds.soTimeout = 10_000
                                passiveListener = ds
                                val ipStr = pasvAdvertisedIpOverride ?: "127.0.0.1"
                                val ipParts = ipStr.split('.')
                                val p1 = ds.localPort ushr 8
                                val p2 = ds.localPort and 0xFF
                                reply(
                                    227,
                                    "Entering Passive Mode (${ipParts[0]},${ipParts[1]},${ipParts[2]},${ipParts[3]},$p1,$p2)",
                                )
                            }

                            "MLSD" -> {
                                if (!supportMlsd) {
                                    reply(502, "MLSD not implemented")
                                } else {
                                    val ds = passiveListener
                                    if (ds == null) {
                                        reply(425, "Use PASV or EPSV first")
                                        continue
                                    }
                                    passiveListener = null
                                    val listing = synchronized(fsLock) { buildMlsdListingLocked(cwd) }
                                    ds.use { listener ->
                                        reply(150, "Opening data connection for MLSD")
                                        listener.accept().use { dataSock ->
                                            dataSock.getOutputStream().write(listing.toByteArray(Charsets.UTF_8))
                                            dataSock.getOutputStream().flush()
                                        }
                                    }
                                    reply(226, "MLSD complete")
                                }
                            }

                            "LIST" -> {
                                val ds = passiveListener
                                if (ds == null) {
                                    reply(425, "Use PASV or EPSV first")
                                    continue
                                }
                                passiveListener = null
                                val listing = synchronized(fsLock) { buildUnixListLocked(cwd) }
                                ds.use { listener ->
                                    reply(150, "Opening data connection for LIST")
                                    listener.accept().use { dataSock ->
                                        dataSock.getOutputStream().write(listing.toByteArray(Charsets.UTF_8))
                                        dataSock.getOutputStream().flush()
                                    }
                                }
                                reply(226, "LIST complete")
                            }

                            "SIZE" -> {
                                if (!supportSize) {
                                    reply(502, "SIZE disabled")
                                } else {
                                    val target = resolveInCwd(cwd, arg)
                                    val size = synchronized(fsLock) {
                                        fs[target]?.takeIf { !it.isDirectory }?.bytes?.size
                                    }
                                    if (size == null) reply(550, "Not found") else reply(213, size.toString())
                                }
                            }

                            "REST" -> {
                                if (!supportRest) {
                                    restOffset = 0L
                                    reply(502, "REST not supported")
                                } else {
                                    val off = arg.trim().toLongOrNull()
                                    if (off == null || off < 0L) {
                                        reply(501, "Bad REST offset")
                                    } else {
                                        restOffset = off
                                        reply(350, "Restarting at $off")
                                    }
                                }
                            }

                            "RETR" -> {
                                val ds = passiveListener
                                if (ds == null) {
                                    reply(425, "Use PASV or EPSV first")
                                    continue
                                }
                                passiveListener = null
                                val target = resolveInCwd(cwd, arg)
                                val data = synchronized(fsLock) {
                                    fs[target]?.takeIf { !it.isDirectory }?.bytes?.copyOf()
                                }
                                val startAt = restOffset.toInt()
                                restOffset = 0L
                                if (data == null) {
                                    runCatching { ds.close() }
                                    reply(550, "File not found")
                                    continue
                                }
                                val cutLimit = retrCutAfterBytesOnce
                                if (cutLimit != null) {
                                    retrCutAfterBytesOnce = null
                                }
                                var aborted = false
                                ds.use { listener ->
                                    reply(150, "Opening binary data connection")
                                    listener.accept().use { dataSock ->
                                        val sliceStart = startAt.coerceIn(0, data.size)
                                        val remaining = data.size - sliceStart
                                        val toWrite = if (cutLimit != null && cutLimit < remaining) {
                                            aborted = true
                                            cutLimit
                                        } else {
                                            remaining
                                        }
                                        if (toWrite > 0) {
                                            dataSock.getOutputStream().write(data, sliceStart, toWrite)
                                            dataSock.getOutputStream().flush()
                                        }
                                    }
                                }
                                if (aborted) {
                                    reply(426, "Connection closed; transfer aborted")
                                } else {
                                    reply(226, "Transfer complete")
                                }
                            }

                            "STOR" -> {
                                val ds = passiveListener
                                if (ds == null) {
                                    reply(425, "Use PASV or EPSV first")
                                    continue
                                }
                                passiveListener = null
                                val target = resolveInCwd(cwd, arg)
                                val parentDir = parentOf(target)
                                val parentExists = synchronized(fsLock) { fs[parentDir]?.isDirectory == true }
                                if (!parentExists) {
                                    runCatching { ds.close() }
                                    reply(550, "Parent directory missing")
                                    continue
                                }
                                val received = ByteArrayOutputStream()
                                ds.use { listener ->
                                    reply(150, "Opening binary data connection for STOR")
                                    listener.accept().use { dataSock ->
                                        dataSock.getInputStream().copyTo(received)
                                    }
                                }
                                synchronized(fsLock) {
                                    fs[target] = FsNode(isDirectory = false, bytes = received.toByteArray())
                                }
                                reply(226, "Upload complete")
                            }

                            "MKD" -> {
                                val target = resolveInCwd(cwd, arg)
                                val created = synchronized(fsLock) {
                                    val p = parentOf(target)
                                    if (target in fs || fs[p]?.isDirectory != true) {
                                        false
                                    } else {
                                        fs[target] = FsNode(isDirectory = true)
                                        true
                                    }
                                }
                                if (created) reply(257, "\"$target\" created") else reply(550, "MKD failed")
                            }

                            "RMD" -> {
                                val target = resolveInCwd(cwd, arg)
                                val removed = synchronized(fsLock) {
                                    val node = fs[target]
                                    val hasChildren = fs.keys.any { it != target && parentOf(it) == target }
                                    if (node == null || !node.isDirectory || hasChildren || target == "/") {
                                        false
                                    } else {
                                        fs.remove(target)
                                        true
                                    }
                                }
                                if (removed) reply(250, "RMD OK") else reply(550, "RMD failed")
                            }

                            "DELE" -> {
                                val target = resolveInCwd(cwd, arg)
                                val removed = synchronized(fsLock) {
                                    val node = fs[target]
                                    if (node == null || node.isDirectory) {
                                        false
                                    } else {
                                        fs.remove(target)
                                        true
                                    }
                                }
                                if (removed) reply(250, "DELE OK") else reply(550, "DELE failed")
                            }

                            "RNFR" -> {
                                val target = resolveInCwd(cwd, arg)
                                val exists = synchronized(fsLock) { target in fs }
                                if (exists) {
                                    rnfrSourcePath = target
                                    reply(350, "Ready for RNTO")
                                } else {
                                    reply(550, "RNFR target missing")
                                }
                            }

                            "RNTO" -> {
                                val from = rnfrSourcePath
                                rnfrSourcePath = null
                                if (from == null) {
                                    reply(503, "RNFR required first")
                                    continue
                                }
                                val to = resolveInCwd(cwd, arg)
                                val failTarget = failNextPromoteRntoToName
                                if (failTarget != null && to.substringAfterLast('/') == failTarget &&
                                    from.substringAfterLast('/').startsWith(".cdk_part_")
                                ) {
                                    failNextPromoteRntoToName = null
                                    reply(550, "Simulated promotion RNTO failure")
                                    continue
                                }
                                val ok = synchronized(fsLock) {
                                    val node = fs.remove(from)
                                    if (node == null) {
                                        false
                                    } else {
                                        fs[to] = node
                                        if (node.isDirectory) {
                                            val descendants = fs.keys.filter { it.startsWith("$from/") }
                                            for (d in descendants) {
                                                val childNode = fs.remove(d)!!
                                                fs[to + d.removePrefix(from)] = childNode
                                            }
                                        }
                                        true
                                    }
                                }
                                if (ok) reply(250, "Rename OK") else reply(550, "Rename failed")
                            }

                            else -> reply(502, "Unsupported command $cmd")
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // Cliente encerrou a conexão.
        } finally {
            runCatching { passiveListener?.close() }
            activeCommandSessions.decrementAndGet()
        }
    }

    private fun buildMlsdListingLocked(dir: String): String = buildString {
        append("type=cdir; .\r\n")
        append("type=pdir; ..\r\n")
        for ((path, node) in fs) {
            if (path == dir || parentOf(path) != dir) continue
            val name = path.substringAfterLast('/')
            if (node.isDirectory) {
                append("type=dir;modify=20261220100000; ").append(name).append("\r\n")
            } else {
                append("type=file;size=").append(node.bytes.size)
                    .append(";modify=20261220100000; ").append(name).append("\r\n")
            }
        }
    }

    private fun buildUnixListLocked(dir: String): String = buildString {
        append("total 4\r\n")
        for ((path, node) in fs) {
            if (path == dir || parentOf(path) != dir) continue
            val name = path.substringAfterLast('/')
            val kind = if (node.isDirectory) 'd' else '-'
            val size = if (node.isDirectory) 4096 else node.bytes.size
            append("${kind}rwxr-xr-x 1 owner group $size Dec 20 10:00 $name\r\n")
        }
    }

    private fun ensureParentDirsLocked(path: String) {
        val parts = path.split('/').filter { it.isNotEmpty() }.dropLast(1)
        var cur = ""
        fs.putIfAbsent("/", FsNode(isDirectory = true))
        for (p in parts) {
            cur = "$cur/$p"
            fs.putIfAbsent(cur, FsNode(isDirectory = true))
        }
    }

    private fun resolveInCwd(cwd: String, arg: String): String {
        val trimmed = arg.trim()
        return if (trimmed.startsWith('/')) normalize(trimmed)
        else normalize(if (cwd == "/") "/$trimmed" else "$cwd/$trimmed")
    }

    private fun normalize(path: String): String {
        val segs = ArrayList<String>()
        for (part in path.split('/')) {
            when {
                part.isEmpty() || part == "." -> Unit
                part == ".." -> if (segs.isNotEmpty()) segs.removeAt(segs.lastIndex)
                else -> segs += part
            }
        }
        return if (segs.isEmpty()) "/" else "/" + segs.joinToString("/")
    }

    private fun parentOf(path: String): String {
        if (path == "/") return "/"
        val idx = path.lastIndexOf('/')
        return if (idx <= 0) "/" else path.substring(0, idx)
    }
}

/**
 * Implementação de `ModuleServicesV2` para testes unitários do módulo `files-pkg-server`,
 * carregando os arquivos JSON reais de `src/main/resources/i18n/<tag>.json`.
 */
class FakeModuleServicesV2(
    private val workspaceDir: File,
    override val documents: FakeModuleDocuments = FakeModuleDocuments(workspaceDir),
    private val lanAddresses: List<String> = listOf("127.0.0.1"),
) : ModuleServicesV2 {

    override val localeTag = MutableStateFlow("pt-BR")
    val openedPackages = ArrayList<String>()
    val prefsMap = ConcurrentHashMap<String, String>()
    val prefsBool = ConcurrentHashMap<String, Boolean>()
    val activeTaskTitles = ConcurrentHashMap.newKeySet<String>()

    private fun loadBundle(tag: String): Map<String, String> {
        val normalized = when {
            tag.startsWith("pt", ignoreCase = true) -> "pt-BR"
            tag.startsWith("es", ignoreCase = true) -> "es"
            else -> "en-US"
        }
        val text = javaClass.getResource("/i18n/$normalized.json")!!.readText(Charsets.UTF_8)
        return Json.parseToJsonElement(text).jsonObject.mapValues { it.value.jsonPrimitive.content }
    }

    override val strings: HostStringProvider = object : HostStringProvider {
        override fun get(key: String, vararg args: Any): String {
            val map = loadBundle(localeTag.value)
            val template = map[key] ?: return key
            if (args.isEmpty()) return template
            val loc = Locale.forLanguageTag(localeTag.value)
            return String.format(loc, template, *args)
        }

        override fun has(key: String): Boolean = key in loadBundle(localeTag.value)
    }

    override val storage: HostStorageService = object : HostStorageService {
        override val defaultOutputDir: String get() = workspaceDir.canonicalPath
        override fun resolveDisplayName(uriOrPath: String): String {
            if (uriOrPath.startsWith("content://")) {
                return documents.displayNameOf(uriOrPath) ?: uriOrPath.substringAfterLast('/')
            }
            return File(uriOrPath).name
        }
        override fun readBytes(uriOrPath: String, maxBytes: Int): ByteArray = File(uriOrPath).readBytes()
        override fun readText(uriOrPath: String, maxBytes: Int): String = File(uriOrPath).readText()
        override fun isWritableDir(path: String): Boolean = File(path).isDirectory && File(path).canWrite()
    }

    override val tasks: HostTaskService = object : HostTaskService {
        override val activeTaskSummary = MutableStateFlow<String?>(null)
        override suspend fun <T> runProgressTask(
            title: String,
            detail: String,
            block: suspend (onProgress: (Float?, String) -> Unit) -> T,
        ): T {
            val key = "$title|$detail"
            activeTaskTitles.add(key)
            activeTaskSummary.value = "$title · $detail"
            try {
                return block { _, msg ->
                    activeTaskSummary.value = "$title · $msg"
                }
            } finally {
                activeTaskTitles.remove(key)
                if (activeTaskTitles.isEmpty()) {
                    activeTaskSummary.value = null
                }
            }
        }
    }

    override val media: HostMediaService = object : HostMediaService {
        override fun inspectPngDimensions(bytes: ByteArray): Pair<Int, Int>? = 1 to 1
        override fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
        override fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)
    }

    override val crypto: HostCryptoService = object : HostCryptoService {
        override val isNativeActive: Boolean = false
        override fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
        override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
        override fun aes128Cmac(key16: ByteArray, data: ByteArray): ByteArray = ByteArray(16)
        override fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean = false
    }

    override val network: HostNetworkService = object : HostNetworkService {
        override suspend fun httpGet(url: String, headers: Map<String, String>, maxBytes: Int): Pair<Int, ByteArray> =
            error("Unused in files-pkg-server")
        override fun localLanAddresses(): List<String> = lanAddresses
    }

    override val preferences: HostPreferencesService = object : HostPreferencesService {
        override fun getString(key: String, defaultValue: String): String = prefsMap[key] ?: defaultValue
        override fun putString(key: String, value: String) {
            prefsMap[key] = value
        }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = prefsBool[key] ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) {
            prefsBool[key] = value
        }
    }

    override fun resizePng(bytes: ByteArray, width: Int, height: Int, crop: Boolean): ByteArray = bytes

    override fun openPackage(path: String) {
        val f = File(path).canonicalFile
        require(f.isFile && f.extension.equals("pkg", ignoreCase = true))
        openedPackages += f.path
    }

    override suspend fun <T> streamHttp(
        url: String,
        headers: Map<String, String>,
        consume: suspend (status: Int, headers: Map<String, String>, body: InputStream) -> T,
    ): T = error("streamHttp unused in files-pkg-server")
}

internal fun sha256HexOf(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

internal fun syntheticPkgBytes(size: Int, seed: Int = 7): ByteArray {
    val out = ByteArray(size)
    // Cabeçalho sintético de pacote (\u007FPKG) seguido de padrão determinístico não trivial.
    if (size >= 4) {
        out[0] = 0x7F
        out[1] = 'P'.code.toByte()
        out[2] = 'K'.code.toByte()
        out[3] = 'G'.code.toByte()
    }
    var state = seed * 1_103_515_245 + 12_345
    for (i in 4 until size) {
        state = state * 1_664_525 + 1_013_904_223
        out[i] = (state ushr 16).toByte()
    }
    return out
}
