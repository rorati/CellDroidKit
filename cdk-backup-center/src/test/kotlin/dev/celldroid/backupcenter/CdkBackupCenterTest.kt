package dev.celldroid.backupcenter

import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.HostCryptoService
import dev.celldroid.api.HostMediaService
import dev.celldroid.api.HostNetworkService
import dev.celldroid.api.HostPreferencesService
import dev.celldroid.api.HostServices
import dev.celldroid.api.HostStorageService
import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.HostTaskService
import dev.celldroid.api.ModuleDocument
import dev.celldroid.api.ModuleDocuments
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.ModuleServicesV2
import dev.celldroid.api.PagedModuleController
import dev.celldroid.api.UiNode
import dev.celldroid.api.UiSeverity
import dev.celldroid.runtime.CdkArchiveVerifier
import dev.celldroid.runtime.CdkTrustedKey
import dev.celldroid.save.SaveBackupMetadata
import dev.celldroid.save.SavePlatform
import dev.celldroid.save.SaveZipBackupEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CdkBackupCenterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val workDir by lazy { tmp.newFolder("work") }
    private var activeController: BackupCenterController? = null

    @Test
    fun publishingNeverDeletesAnExistingArchive() {
        val docs = FakeSafDocuments(workDir)
        val storage = BackupStorageGateway(docs, workDir)
        val folder = tmp.newFolder("archives")
        val tree = docs.createRootTree("archives")
        val previous = byteArrayOf(1, 2, 3)
        val name = "previous.cdkbak"
        File(folder, name).writeBytes(previous)
        val remote = docs.putFile(tree, name, previous)
        val staged = tmp.newFile("new.cdkbak").apply { writeBytes(byteArrayOf(4)) }
        for (destination in listOf(folder.absolutePath, tree)) {
            try {
                storage.publishVerifiedArchive(staged, destination, name, BackupCancellationToken.NONE)
                fail("Existing archive replaced")
            } catch (e: BackupCenterException) {
                assertEquals(BackupErrorCode.CONFIRMATION_REQUIRED, e.code)
            }
        }
        assertArrayEquals(previous, File(folder, name).readBytes())
        assertArrayEquals(previous, docs.open(remote).use { it.readBytes() })
    }

    @After
    fun tearDown() {
        activeController?.onDispose()
        activeController = null
    }

    // ------------------------------------------------------------------ Helpers

    private fun loadBundle(tag: String): Map<String, String> {
        val stream = requireNotNull(javaClass.getResourceAsStream("/i18n/$tag.json")) {
            "Recurso ausente: /i18n/$tag.json"
        }
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.mapValues { it.value.jsonPrimitive.content }
    }

    private fun readTreeMap(root: File): Map<String, ByteArray> {
        if (!root.exists()) return emptyMap()
        val result = sortedMapOf<String, ByteArray>()
        root.walkTopDown()
            .filter { it.isFile }
            .forEach { file ->
                val rel = file.relativeTo(root).invariantSeparatorsPath
                result[rel] = file.readBytes()
            }
        return result
    }

    private fun assertTreesByteIdentical(expected: Map<String, ByteArray>, actualRoot: File) {
        val actual = readTreeMap(actualRoot)
        assertEquals("Conjunto de caminhos divergente", expected.keys, actual.keys)
        for ((path, expBytes) in expected) {
            assertArrayEquals("Bytes divergentes em $path", expBytes, actual.getValue(path))
        }
    }

    private fun buildSyntheticSfoBytes(title: String, dirName: String, category: String = "SD"): ByteArray {
        val keyTable = "CATEGORY\u0000SAVEDATA_DIRECTORY\u0000TITLE\u0000".toByteArray(Charsets.UTF_8)
        val paddedKeyLen = (keyTable.size + 3) and -4
        val catVal = (category + "\u0000").toByteArray(Charsets.UTF_8).copyOf(4)
        val dirVal = (dirName + "\u0000").toByteArray(Charsets.UTF_8).copyOf(32)
        val titleVal = (title + "\u0000").toByteArray(Charsets.UTF_8).copyOf(64)
        val headerAndIndex = 20 + 3 * 16
        val dataOffset = headerAndIndex + paddedKeyLen
        val total = dataOffset + catVal.size + dirVal.size + titleVal.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46535000)
            putInt(0x00000101)
            putInt(headerAndIndex)
            putInt(dataOffset)
            putInt(3)
            // 0: CATEGORY
            putShort(0).putShort(0x0204).putInt(category.length + 1).putInt(4).putInt(0)
            // 1: SAVEDATA_DIRECTORY
            putShort(9).putShort(0x0204).putInt(dirName.length + 1).putInt(32).putInt(4)
            // 2: TITLE
            putShort(28).putShort(0x0204).putInt(title.length + 1).putInt(64).putInt(36)
            put(keyTable)
            position(dataOffset)
            put(catVal)
            put(dirVal)
            put(titleVal)
        }.array()
    }

    private fun buildValidP3tStub(version: Int = 1, extraBytes: Int = 128): ByteArray {
        val buf = ByteBuffer.allocate(64 + extraBytes).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(0x50335446) // "P3TF"
        buf.putInt(version)
        for (i in 8 until 64 + extraBytes) {
            buf.put((i and 0x7F).toByte())
        }
        return buf.array()
    }

    private fun expectBackupError(expected: BackupErrorCode, block: () -> Unit): BackupCenterException {
        try {
            block()
            fail("Esperava BackupCenterException($expected), mas nenhuma exceção foi lançada")
            throw AssertionError()
        } catch (e: BackupCenterException) {
            assertEquals("Código de erro inesperado: ${e.message}", expected, e.code)
            return e
        }
    }

    /** Implementação em memória de [ModuleDocuments] (SAF) para testes determinísticos sem Android. */
    private class FakeSafDocuments(
        private val tempImportDir: File,
        private val onWriteCallback: ((String, Int) -> Unit)? = null,
    ) : ModuleDocuments {
        private data class Node(
            val uri: String,
            var name: String,
            val directory: Boolean,
            var bytes: ByteArray = ByteArray(0),
            val children: MutableList<String> = mutableListOf(),
        )

        private val seq = AtomicLong(1L)
        private val nodes = ConcurrentHashMap<String, Node>()
        private var writeCounter = 0
        var nextPickedDirectoryUri: String? = null
        var nextPickedFileUri: String? = null

        fun createRootTree(treeName: String): String {
            val uri = "content://fake.saf/tree/$treeName-${seq.getAndIncrement()}"
            nodes[uri] = Node(uri = uri, name = treeName, directory = true)
            return uri
        }

        fun putFile(parentUri: String, relativePath: String, data: ByteArray): String {
            val parts = relativePath.split('/').filter { it.isNotEmpty() }
            var cur = parentUri
            for (i in 0 until parts.lastIndex) {
                val seg = parts[i]
                val existing = list(cur).firstOrNull { it.directory && it.name == seg }
                cur = existing?.uri ?: create(cur, seg, directory = true)
            }
            val leafName = parts.last()
            list(cur).firstOrNull { it.name == leafName }?.let { delete(it.uri) }
            val fileUri = create(cur, leafName, directory = false)
            writeNew(fileUri).use { it.write(data) }
            return fileUri
        }

        fun readAllTreeBytes(rootUri: String): Map<String, ByteArray> {
            val out = sortedMapOf<String, ByteArray>()
            fun walk(dirUri: String, prefix: String) {
                for (doc in list(dirUri)) {
                    val rel = if (prefix.isEmpty()) doc.name else "$prefix/${doc.name}"
                    if (doc.directory) {
                        walk(doc.uri, rel)
                    } else {
                        out[rel] = open(doc.uri).use { it.readBytes() }
                    }
                }
            }
            walk(rootUri, "")
            return out
        }

        override suspend fun pick(directory: Boolean): String? =
            if (directory) nextPickedDirectoryUri else nextPickedFileUri

        override fun list(uri: String): List<ModuleDocument> {
            val dir = nodes[uri] ?: error("URI SAF ausente: $uri")
            check(dir.directory) { "Não é pasta SAF: $uri" }
            return dir.children.mapNotNull { childUri ->
                nodes[childUri]?.let { n ->
                    ModuleDocument(n.uri, n.name, n.directory, n.bytes.size.toLong())
                }
            }
        }

        override fun open(uri: String): InputStream {
            val node = nodes[uri] ?: error("Arquivo SAF ausente: $uri")
            check(!node.directory) { "Não é arquivo: $uri" }
            return ByteArrayInputStream(node.bytes.copyOf())
        }

        override fun create(parent: String, name: String, directory: Boolean): String {
            val p = nodes[parent] ?: error("Pai SAF ausente: $parent")
            check(p.directory)
            check(p.children.none { nodes[it]?.name == name }) { "Documento duplicado: $name" }
            val childUri = "$parent/${seq.getAndIncrement()}-$name"
            nodes[childUri] = Node(uri = childUri, name = name, directory = directory)
            p.children += childUri
            return childUri
        }

        override fun writeNew(uri: String): OutputStream {
            val node = nodes[uri] ?: error("Destino SAF ausente: $uri")
            check(!node.directory)
            val idx = ++writeCounter
            onWriteCallback?.invoke(node.name, idx)
            return object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    node.bytes = toByteArray()
                }
            }
        }

        override fun rename(uri: String, name: String): String {
            val node = nodes[uri] ?: error("URI ausente: $uri")
            node.name = name
            return uri
        }

        override fun delete(uri: String): Boolean {
            val victim = nodes.remove(uri) ?: return false
            victim.children.toList().forEach { delete(it) }
            nodes.values.forEach { it.children.remove(uri) }
            return true
        }

        override fun importFile(uri: String): File {
            val data = open(uri).use { it.readBytes() }
            Files.createDirectories(tempImportDir.toPath())
            val imported = Files.createTempFile(tempImportDir.toPath(), "saf-import-", ".tmp").toFile()
            imported.writeBytes(data)
            return imported
        }
    }

    private fun buildFakeHost(
        outDir: File,
        safDocs: ModuleDocuments,
        initialLocale: String = "pt-BR",
    ): ModuleServicesV2 {
        val localeFlow = MutableStateFlow(initialLocale)
        val prefsMap = ConcurrentHashMap<String, String>()
        val boolPrefs = ConcurrentHashMap<String, Boolean>()
        return object : ModuleServicesV2 {
            override val documents: ModuleDocuments = safDocs
            override val localeTag = localeFlow
            override val strings = object : HostStringProvider {
                override fun get(key: String, vararg args: Any): String {
                    val bundle = loadBundle(localeFlow.value)
                    val template = bundle[key] ?: error("Chave i18n não encontrada (${localeFlow.value}): $key")
                    if (args.isEmpty()) return template
                    return String.format(Locale.forLanguageTag(localeFlow.value), template, *args)
                }

                override fun has(key: String): Boolean = key in loadBundle(localeFlow.value)
            }
            override val storage = object : HostStorageService {
                override val defaultOutputDir: String get() = outDir.absolutePath
                override fun resolveDisplayName(uriOrPath: String): String = uriOrPath.substringAfterLast('/')
                override fun readBytes(uriOrPath: String, maxBytes: Int): ByteArray = File(uriOrPath).readBytes()
                override fun readText(uriOrPath: String, maxBytes: Int): String = File(uriOrPath).readText()
                override fun isWritableDir(path: String): Boolean = File(path).canWrite()
            }
            override val tasks = object : HostTaskService {
                override val activeTaskSummary = MutableStateFlow<String?>(null)
                override suspend fun <T> runProgressTask(
                    title: String,
                    detail: String,
                    block: suspend (onProgress: (Float?, String) -> Unit) -> T,
                ): T = block { _, _ -> }
            }
            override val media = object : HostMediaService {
                override fun inspectPngDimensions(bytes: ByteArray): Pair<Int, Int>? = 64 to 64
                override fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
                override fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)
            }
            override val preferences = object : HostPreferencesService {
                override fun getString(key: String, defaultValue: String): String = prefsMap[key] ?: defaultValue
                override fun putString(key: String, value: String) {
                    prefsMap[key] = value
                }
                override fun getBoolean(key: String, defaultValue: Boolean): Boolean = boolPrefs[key] ?: defaultValue
                override fun putBoolean(key: String, value: Boolean) {
                    boolPrefs[key] = value
                }
            }
            override val crypto: HostCryptoService get() = error("crypto unused")
            override val network: HostNetworkService get() = error("network unused")
            override fun resizePng(bytes: ByteArray, width: Int, height: Int, crop: Boolean): ByteArray = bytes
            override fun openPackage(path: String) {}
            override suspend fun <T> streamHttp(
                url: String,
                headers: Map<String, String>,
                consume: suspend (status: Int, headers: Map<String, String>, body: InputStream) -> T,
            ): T = error("streamHttp unused")
        }
    }

    // ------------------------------------------------------------------ 1. Backup completo, incremental, alterações/exclusões e rollback

    @Test
    fun fullAndIncrementalChainRestoresExactTreeAndSupportsRollback() {
        var nowMs = 1_700_000_000_000L
        val engine = BackupCenterEngine(workDir = workDir, clock = { nowMs })
        val src = tmp.newFolder("src-folders")
        val dst = tmp.newFolder("dst-backups")
        val restoreDir = tmp.newFolder("restore-target")

        src.resolve("readme.txt").writeText("versao-inicial")
        src.resolve("nested/data.bin").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(4096) { (it * 13).toByte() })
        }
        src.resolve("to-remove.txt").writeText("sera-removido")
        src.resolve("cache.tmp").writeText("ignorado-por-padrao")

        val profile = engine.saveProfile(
            BackupProfile(
                id = "",
                name = "Projetos Locais",
                kind = BackupProfileKind.FOLDERS,
                sourceUriOrPath = src.absolutePath,
                destinationUriOrPath = dst.absolutePath,
                mode = BackupMode.INCREMENTAL,
                retentionMaxCount = 5,
                excludePatterns = listOf("*.tmp"),
            ),
        )

        // Primeiro backup em perfil INCREMENTAL faz bootstrap automático de base FULL.
        val est0 = engine.estimateSpace(profile.id)
        assertEquals(BackupMode.FULL, est0.effectiveMode)
        assertEquals(3, est0.includedFiles)
        assertEquals(1, est0.excludedPatternFiles)

        val snap0 = engine.createBackup(profile.id)
        assertEquals(BackupMode.FULL, snap0.mode)
        assertEquals(3, snap0.fileCount)
        assertEquals(3, snap0.storedFileCount)
        val treeAtSnap0 = readTreeMap(src).filterKeys { !it.endsWith(".tmp") }

        // Evolui a origem: modifica data.bin, remove to-remove.txt e cria novo.txt; readme.txt fica intocado.
        nowMs += 60_000L
        src.resolve("nested/data.bin").writeBytes(ByteArray(2048) { (it xor 0x5A).toByte() })
        assertTrue(src.resolve("to-remove.txt").delete())
        src.resolve("subdir/novo.txt").apply {
            parentFile.mkdirs()
            writeText("adicionado-no-inc-1")
        }
        val treeAtSnap1 = readTreeMap(src).filterKeys { !it.endsWith(".tmp") }

        val est1 = engine.estimateSpace(profile.id)
        assertEquals(BackupMode.INCREMENTAL, est1.effectiveMode)
        assertEquals(snap0.snapshotId, est1.baseSnapshotId)
        assertEquals(3, est1.includedFiles)
        assertEquals(2, est1.newOrModifiedFiles)
        assertEquals(1, est1.unchangedSkippedFiles)
        assertEquals(1, est1.deletedSinceBaseFiles)

        val snap1 = engine.createBackup(profile.id)
        assertEquals(BackupMode.INCREMENTAL, snap1.mode)
        assertEquals(snap0.snapshotId, snap1.baseSnapshotId)
        assertEquals(snap0.snapshotId, snap1.parentSnapshotId)
        assertEquals(3, snap1.fileCount)
        // Somente os 2 arquivos novos/modificados são gravados fisicamente em snap1!
        assertEquals(2, snap1.storedFileCount)
        assertEquals(1, snap1.deletedCount)

        val verifyRep = engine.verifySnapshot(snap1.snapshotId)
        assertEquals(listOf(snap0.snapshotId, snap1.snapshotId), verifyRep.verifiedChainIds)
        assertEquals(3, verifyRep.verifiedFiles)

        // Prepara um destino já populado com alterações, exclusões e arquivo extra.
        restoreDir.resolve("readme.txt").writeText("corrompido-localmente")
        restoreDir.resolve("extra/intruso.txt").apply {
            parentFile.mkdirs()
            writeText("arquivo-extra-antes-do-restore")
        }
        val preRestoreMutatedTree = readTreeMap(restoreDir)

        val plan = engine.previewRestore(
            snapshotIdOrPath = snap1.snapshotId,
            targetPathOrUri = restoreDir.absolutePath,
            selectedPaths = null,
            deleteExtraneous = true,
        )
        assertTrue(plan.willModifyExistingTarget)
        assertEquals(3, plan.filesToWrite)
        assertEquals(1, plan.filesToDelete)

        // Sem confirmação explícita de sobrescrita deve recusar sem alterar o destino.
        expectBackupError(BackupErrorCode.CONFIRMATION_REQUIRED) {
            engine.executeRestore(plan, confirmedOverwrite = false)
        }
        assertTreesByteIdentical(preRestoreMutatedTree, restoreDir)

        // Com confirmação, cria rollback verificável e restaura exatamente a árvore de snap1.
        val execResult = engine.executeRestore(plan, confirmedOverwrite = true)
        assertEquals(3, execResult.restoredFiles)
        assertEquals(1, execResult.deletedFiles)
        assertNotNull(execResult.rollbackPoint)
        assertTreesByteIdentical(treeAtSnap1, restoreDir)

        // Recuperar versão anterior reverte para exatamente preRestoreMutatedTree!
        val rollbackId = execResult.rollbackPoint!!.rollbackId
        val rbRes = engine.rollbackToPreviousVersion(rollbackId)
        assertEquals(2, rbRes.restoredFiles)
        assertTreesByteIdentical(preRestoreMutatedTree, restoreDir)

        // Também valida restauração completa do snapshot base snap0.
        val plan0 = engine.previewRestore(snap0.snapshotId, restoreDir.absolutePath, deleteExtraneous = true)
        engine.executeRestore(plan0, confirmedOverwrite = true)
        assertTreesByteIdentical(treeAtSnap0, restoreDir)
    }

    // ------------------------------------------------------------------ 2. Exclusão de segredos, cofre e higienização de configurações

    @Test
    fun excludesSecretsVaultFilesAndScrubsExportableSettingsWithoutLeaks() {
        val engine = BackupCenterEngine(workDir = workDir)
        val settingsSrc = tmp.newFolder("src-settings")
        val dst = tmp.newFolder("dst-settings")
        val outRestore = tmp.newFolder("restored-settings")

        // Arquivos proibidos que jamais podem entrar no backup.
        settingsSrc.resolve("act.dat").writeBytes(ByteArray(128) { 1 })
        settingsSrc.resolve("idps.bin").writeBytes(ByteArray(16) { 2 })
        settingsSrc.resolve("psid.txt").writeText("segredo-local")
        settingsSrc.resolve("content.rap").writeBytes(ByteArray(16) { 3 })
        settingsSrc.resolve("license.rif").writeBytes(ByteArray(16) { 4 })
        settingsSrc.resolve("save_tools_vault.enc").writeBytes(ByteArray(64) { 5 })
        settingsSrc.resolve("vault/private.json").apply {
            parentFile.mkdirs()
            writeText("""{"theme":"dark"}""")
        }

        // Arquivos exportáveis contendo mistura de preferências legítimas e credenciais sensíveis.
        settingsSrc.resolve("app-settings.json").writeText(
            """
            {
              "themeMode": "expressive",
              "maxThreads": 4,
              "githubToken": "tok-should-be-removed",
              "nested": {
                "keepLanguage": "pt-BR",
                "adminPassword": "pwd-should-be-removed",
                "userKeyVault": "vault-should-be-removed"
              }
            }
            """.trimIndent(),
        )
        settingsSrc.resolve("network.properties").writeText(
            """
            # Preferências de rede
            host.port=8080
            catalog_token=secret-catalog-value
            ftp.timeoutSec=20
            api_key=secret-api-value
            """.trimIndent(),
        )
        settingsSrc.resolve("prefs.xml").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <map>
              <string name="ui_density">compact</string>
              <string name="auth_token">xml-secret-token</string>
              <string name="idps_hex">xml-secret-id</string>
            </map>
            """.trimIndent(),
        )

        val profile = engine.saveProfile(
            BackupProfile(
                id = "",
                name = "Preferências",
                kind = BackupProfileKind.SETTINGS,
                sourceUriOrPath = settingsSrc.absolutePath,
                destinationUriOrPath = dst.absolutePath,
                mode = BackupMode.FULL,
            ),
        )

        val est = engine.estimateSpace(profile.id)
        assertEquals(3, est.includedFiles)
        assertEquals(7, est.excludedProtectedFiles)
        assertEquals(7, est.sanitizedSettingsFields)

        val snap = engine.createBackup(profile.id)
        val archiveFile = File(snap.archivePathOrUri)

        // Inspeciona o ZIP bruto para provar que nenhum segredo nem valor sensível foi armazenado.
        ZipFile(archiveFile).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertFalse(names.any { "act.dat" in it || "idps" in it || ".rap" in it || ".rif" in it || "vault" in it })
            for (entry in zip.entries()) {
                val content = zip.getInputStream(entry).readBytes().decodeToString()
                assertFalse(content.contains("tok-should-be-removed"))
                assertFalse(content.contains("pwd-should-be-removed"))
                assertFalse(content.contains("vault-should-be-removed"))
                assertFalse(content.contains("secret-catalog-value"))
                assertFalse(content.contains("secret-api-value"))
                assertFalse(content.contains("xml-secret-token"))
                assertFalse(content.contains("xml-secret-id"))
            }
        }

        val plan = engine.previewRestore(snap.snapshotId, outRestore.absolutePath)
        engine.executeRestore(plan, confirmedOverwrite = false)

        val restoredJson = outRestore.resolve("app-settings.json").readText()
        assertTrue(restoredJson.contains("expressive"))
        assertTrue(restoredJson.contains("pt-BR"))
        assertFalse(restoredJson.contains("githubToken"))
        assertFalse(restoredJson.contains("adminPassword"))

        val restoredProps = outRestore.resolve("network.properties").readText()
        assertTrue(restoredProps.contains("host.port=8080"))
        assertFalse(restoredProps.contains("catalog_token"))

        val restoredXml = outRestore.resolve("prefs.xml").readText()
        assertTrue(restoredXml.contains("ui_density"))
        assertFalse(restoredXml.contains("auth_token"))
    }

    // ------------------------------------------------------------------ 3. Proteção de bases incrementais, base ausente e retenção

    @Test
    fun protectsIncrementalBasesOnManualDeleteAndRetentionAndDetectsMissingBase() {
        var clockMs = 1_700_100_000_000L
        val engine = BackupCenterEngine(workDir = workDir, clock = { clockMs })
        val src = tmp.newFolder("src-ret")
        val dst = tmp.newFolder("dst-ret")

        src.resolve("base.txt").writeText("conteudo-base")
        val profile = engine.saveProfile(
            BackupProfile(
                id = "",
                name = "Cadeia Protegida",
                kind = BackupProfileKind.FOLDERS,
                sourceUriOrPath = src.absolutePath,
                destinationUriOrPath = dst.absolutePath,
                mode = BackupMode.INCREMENTAL,
                retentionMaxCount = 1,
                retentionMaxDays = 1,
            ),
        )

        val s0 = engine.createBackup(profile.id, applyRetentionAfter = false)
        assertEquals(BackupMode.FULL, s0.mode)

        clockMs += 2 * 86_400_000L // +2 dias
        src.resolve("inc1.txt").writeText("delta-1")
        val s1 = engine.createBackup(profile.id, applyRetentionAfter = false)
        assertEquals(BackupMode.INCREMENTAL, s1.mode)

        clockMs += 2 * 86_400_000L // +4 dias
        src.resolve("inc2.txt").writeText("delta-2")
        val s2 = engine.createBackup(profile.id, applyRetentionAfter = false)
        assertEquals(BackupMode.INCREMENTAL, s2.mode)

        // Exclusão manual de s0 ou s1 deve falhar com BASE_SNAPSHOT_PROTECTED.
        expectBackupError(BackupErrorCode.BASE_SNAPSHOT_PROTECTED) {
            engine.deleteSnapshot(s0.snapshotId)
        }
        expectBackupError(BackupErrorCode.BASE_SNAPSHOT_PROTECTED) {
            engine.deleteSnapshot(s1.snapshotId)
        }
        assertTrue(File(s0.archivePathOrUri).isFile)
        assertTrue(File(s1.archivePathOrUri).isFile)

        // Política de retenção agressiva (maxCount=1, maxDays=1) deve proteger s0 e s1 porque s2 depende deles!
        val retProtected = engine.applyRetention(profile.id, clockMs)
        assertTrue(retProtected.deletedSnapshotIds.isEmpty())
        assertEquals(setOf(s0.snapshotId, s1.snapshotId), retProtected.protectedBaseSnapshotIds.toSet())
        assertEquals(3, engine.listSnapshots(profile.id).size)

        // Quando um novo backup FULL independente (s3) é criado, a cadeia antiga torna-se obsoleta e pode ser recolhida!
        clockMs += 86_400_000L
        val s3 = engine.createBackup(profile.id, modeOverride = BackupMode.FULL, applyRetentionAfter = false)
        val retCleaned = engine.applyRetention(profile.id, clockMs)
        assertEquals(setOf(s0.snapshotId, s1.snapshotId, s2.snapshotId), retCleaned.deletedSnapshotIds.toSet())
        assertEquals(listOf(s3.snapshotId), retCleaned.keptSnapshotIds)
        assertTrue(retCleaned.reclaimedBytes > 0L)

        // Simula base ausente em nova cadeia incremental (s3 -> s4) removendo fisicamente o arquivo de s3.
        clockMs += 60_000L
        src.resolve("inc4.txt").writeText("delta-4")
        val s4 = engine.createBackup(profile.id, modeOverride = BackupMode.INCREMENTAL, applyRetentionAfter = false)
        val s3File = File(s3.archivePathOrUri)
        s3File.setWritable(true, true)
        assertTrue(s3File.delete())

        val targetMissingTest = tmp.newFolder("target-missing-base")
        expectBackupError(BackupErrorCode.MISSING_BASE_SNAPSHOT) {
            engine.verifySnapshot(s4.snapshotId)
        }
        expectBackupError(BackupErrorCode.MISSING_BASE_SNAPSHOT) {
            engine.previewRestore(s4.snapshotId, targetMissingTest.absolutePath)
        }
        assertTrue(targetMissingTest.listFiles().isNullOrEmpty())
    }

    // ------------------------------------------------------------------ 4. Restauração seletiva, temas P3TF e integração Save Tools

    @Test
    fun selectiveRestoreThemesValidationAndSaveToolsBidirectionalInterop() {
        val engine = BackupCenterEngine(workDir = workDir)
        val savesSrc = tmp.newFolder("saves-src")
        val backupsDst = tmp.newFolder("saves-backups")

        // Cria dois slots de save com PARAM.SFO sintético.
        val slotA = savesSrc.resolve("NPAA00001-SLOT01").apply { mkdirs() }
        slotA.resolve("PARAM.SFO").writeBytes(buildSyntheticSfoBytes("Aventura Alfa", "NPAA00001-SLOT01"))
        slotA.resolve("USR-DATA").writeBytes(ByteArray(256) { (it + 1).toByte() })

        val slotB = savesSrc.resolve("NPBB00002-SLOT02").apply { mkdirs() }
        slotB.resolve("PARAM.SFO").writeBytes(buildSyntheticSfoBytes("Corrida Beta", "NPBB00002-SLOT02"))
        slotB.resolve("PROGRESS.SAV").writeBytes(ByteArray(128) { (it + 7).toByte() })

        val saveProfile = engine.saveProfile(
            BackupProfile(
                id = "",
                name = "Meus Saves",
                kind = BackupProfileKind.SAVES,
                sourceUriOrPath = savesSrc.absolutePath,
                destinationUriOrPath = backupsDst.absolutePath,
                mode = BackupMode.FULL,
            ),
        )
        val saveSnap = engine.createBackup(saveProfile.id)
        val entries = engine.listSnapshotEntries(saveSnap.snapshotId)
        assertEquals(4, entries.size)
        val sfoMeta = entries.first { it.relativePath == "NPAA00001-SLOT01/PARAM.SFO" }.metaSummary
        assertNotNull(sfoMeta)
        assertTrue(sfoMeta!!.contains("Aventura Alfa"))

        // Restauração seletiva apenas do slot B em um diretório já contendo um arquivo intocado.
        val selectiveTarget = tmp.newFolder("selective-target")
        selectiveTarget.resolve("keep-me.txt").writeText("nao-tocar")
        val selectedOnlyB = setOf("NPBB00002-SLOT02/PARAM.SFO", "NPBB00002-SLOT02/PROGRESS.SAV")
        val selectivePlan = engine.previewRestore(
            snapshotIdOrPath = saveSnap.snapshotId,
            targetPathOrUri = selectiveTarget.absolutePath,
            selectedPaths = selectedOnlyB,
            deleteExtraneous = true, // Em modo seletivo jamais deve apagar keep-me.txt!
        )
        assertTrue(selectivePlan.isSelectiveSubset)
        assertFalse(selectivePlan.deleteExtraneous)
        assertFalse(selectivePlan.willModifyExistingTarget)

        engine.executeRestore(selectivePlan, confirmedOverwrite = false)
        assertEquals("nao-tocar", selectiveTarget.resolve("keep-me.txt").readText())
        assertFalse(selectiveTarget.resolve("NPAA00001-SLOT01").exists())
        assertArrayEquals(
            slotB.resolve("PROGRESS.SAV").readBytes(),
            selectiveTarget.resolve("NPBB00002-SLOT02/PROGRESS.SAV").readBytes(),
        )

        // Exporta o slot A do snapshot para ZIP compatível com Save Tools e valida com SaveZipBackupEngine!
        val exportedZipPath = engine.exportSaveToolsZip(
            snapshotIdOrPath = saveSnap.snapshotId,
            slotSubfolder = "NPAA00001-SLOT01",
        )
        val exportedZipFile = File(exportedZipPath)
        assertTrue(exportedZipFile.isFile)
        val verifiedBySaveKit = SaveZipBackupEngine.verifyBackupZip(exportedZipFile)
        assertEquals("NPAA00001-SLOT01", verifiedBySaveKit.slotName)
        assertEquals(2, verifiedBySaveKit.fileCount)

        // Caminho inverso: cria um ZIP pelo SaveZipBackupEngine e verifica/restaura pela Central de Backups!
        val externalSaveZip = File(tmp.newFolder("ext-savezip"), "slot-b.zip")
        SaveZipBackupEngine.createBackupZip(
            sourceDir = slotB,
            zipFile = externalSaveZip,
            metadata = SaveBackupMetadata(SavePlatform.CONSOLE, "NPBB00002", "NPBB00002-SLOT02"),
        )
        val importedRec = engine.importArchiveToHistory(externalSaveZip.absolutePath)
        val extVerify = engine.verifySnapshot(importedRec.snapshotId)
        assertTrue(extVerify.isSaveToolsCompatibleZip)
        val extRestoreDir = tmp.newFolder("ext-savezip-restored")
        val extPlan = engine.previewRestore(importedRec.snapshotId, extRestoreDir.absolutePath)
        assertTrue(extPlan.isSaveToolsCompatibleZip)
        engine.executeRestore(extPlan, confirmedOverwrite = false)
        assertTreesByteIdentical(readTreeMap(slotB), extRestoreDir)

        // Valida perfil de temas: aceita P3TF válido e rejeita .p3t corrompido com UNSUPPORTED_THEME.
        val themeDir = tmp.newFolder("themes-src")
        themeDir.resolve("clean.p3t").writeBytes(buildValidP3tStub(version = 2))
        val themeProfile = engine.saveProfile(
            BackupProfile(
                id = "",
                name = "Temas",
                kind = BackupProfileKind.THEMES,
                sourceUriOrPath = themeDir.absolutePath,
                destinationUriOrPath = backupsDst.absolutePath,
            ),
        )
        val themeSnap = engine.createBackup(themeProfile.id)
        assertEquals("P3TF v2", engine.listSnapshotEntries(themeSnap.snapshotId).single().metaSummary)

        themeDir.resolve("broken.p3t").writeBytes("NOT_A_THEME_HEADER_AT_ALL_0123456789".toByteArray())
        expectBackupError(BackupErrorCode.UNSUPPORTED_THEME) {
            engine.createBackup(themeProfile.id)
        }
    }

    // ------------------------------------------------------------------ 5. Corrupção, Zip-Slip, falta de espaço, SAF e cancelamento

    @Test
    fun rejectsCorruptedArchiveZipSlipInsufficientSpaceAndRecoversOnMidRestoreCancel() {
        var freeBytes = Long.MAX_VALUE / 8
        val engine = BackupCenterEngine(
            workDir = workDir,
            spaceProvider = AvailableSpaceProvider { _, _ -> freeBytes },
        )
        val src = tmp.newFolder("src-edge")
        val dst = tmp.newFolder("dst-edge")
        src.resolve("alpha.bin").writeBytes(ByteArray(2048) { 0x11 })
        src.resolve("beta.bin").writeBytes(ByteArray(2048) { 0x22 })
        src.resolve("gamma.bin").writeBytes(ByteArray(2048) { 0x33 })

        val profile = engine.saveProfile(
            BackupProfile(
                id = "",
                name = "Borda",
                kind = BackupProfileKind.FOLDERS,
                sourceUriOrPath = src.absolutePath,
                destinationUriOrPath = dst.absolutePath,
            ),
        )

        // 5a. Falta de espaço bloqueia backup antes de criar pacote.
        freeBytes = 512L
        assertFalse(engine.estimateSpace(profile.id).hasEnoughSpace)
        expectBackupError(BackupErrorCode.INSUFFICIENT_SPACE) {
            engine.createBackup(profile.id)
        }
        assertTrue(dst.listFiles().isNullOrEmpty())

        // Restaura espaço livre e cria backup válido.
        freeBytes = 500L shl 20
        val validSnap = engine.createBackup(profile.id)

        // 5b. Cancelamento durante criação de backup não deixa artefatos parciais.
        var progressCalls = 0
        var cancelDuringBackup = false
        val backupToken = BackupCancellationToken { cancelDuringBackup }
        expectBackupError(BackupErrorCode.CANCELLED) {
            engine.createBackup(
                profileId = profile.id,
                progress = BackupProgressListener { _, _ ->
                    progressCalls++
                    if (progressCalls >= 2) cancelDuringBackup = true
                },
                cancel = backupToken,
            )
        }
        assertEquals(1, dst.listFiles().orEmpty().size)

        // 5c. Pacote adulterado (corrupção de bytes no payload) é rejeitado sem tocar no destino.
        val corruptedCopy = File(tmp.newFolder("corrupt"), "tampered.cdkbak")
        ZipFile(File(validSnap.archivePathOrUri)).use { zf ->
            ZipOutputStream(corruptedCopy.outputStream()).use { zos ->
                for (entry in zf.entries()) {
                    zos.putNextEntry(ZipEntry(entry.name))
                    val raw = zf.getInputStream(entry).readBytes()
                    if (entry.name.endsWith("alpha.bin")) {
                        raw[0] = (raw[0].toInt() xor 0xFF).toByte()
                    }
                    zos.write(raw)
                    zos.closeEntry()
                }
            }
        }
        val untouchedTarget = tmp.newFolder("untouched-target").apply {
            resolve("keep.txt").writeText("intacto")
        }
        expectBackupError(BackupErrorCode.CORRUPTED_ARCHIVE) {
            engine.verifySnapshot(corruptedCopy.absolutePath)
        }
        expectBackupError(BackupErrorCode.CORRUPTED_ARCHIVE) {
            engine.previewRestore(corruptedCopy.absolutePath, untouchedTarget.absolutePath)
        }
        assertEquals(mapOf("keep.txt" to "intacto"), readTreeMap(untouchedTarget).mapValues { it.value.decodeToString() })

        // 5d. Zip-Slip fora de payload/ é bloqueado com ZIP_SLIP.
        val slipZip = File(tmp.newFolder("slip"), "evil.cdkbak")
        ZipOutputStream(slipZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("payload/../escape.txt"))
            zos.write("boom".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry(BackupCenterEngine.MANIFEST_ENTRY_NAME))
            zos.write("{}".toByteArray())
            zos.closeEntry()
        }
        expectBackupError(BackupErrorCode.ZIP_SLIP) {
            engine.verifySnapshot(slipZip.absolutePath)
        }

        // 5e. Prévia obsoleta (STALE_RESTORE_PREVIEW) quando o destino muda entre preview e execute.
        val staleTarget = tmp.newFolder("stale-target").apply {
            resolve("alpha.bin").writeBytes(ByteArray(16) { 9 })
        }
        val stalePlan = engine.previewRestore(validSnap.snapshotId, staleTarget.absolutePath)
        staleTarget.resolve("concurrent.txt").writeText("mudou-depois-da-previa")
        expectBackupError(BackupErrorCode.STALE_RESTORE_PREVIEW) {
            engine.executeRestore(stalePlan, confirmedOverwrite = true)
        }

        // 5f. SAF completo + cancelamento no meio da gravação da restauração reverte automaticamente o destino!
        var cancelSafRestore = false
        val safTempDir = tmp.newFolder("saf-temp")
        val safDocs = FakeSafDocuments(safTempDir) { leafName, _ ->
            // Dispara cancelamento exatamente ao gravar o segundo arquivo no destino SAF, após o primeiro já ter sido alterado!
            if (leafName == "beta.bin") {
                cancelSafRestore = true
            }
        }
        val safSrcUri = safDocs.createRootTree("saf-source")
        safDocs.putFile(safSrcUri, "alpha.bin", "novo-alpha".toByteArray())
        safDocs.putFile(safSrcUri, "beta.bin", "novo-beta".toByteArray())

        val safArchiveDirUri = safDocs.createRootTree("saf-archives")
        val safTargetUri = safDocs.createRootTree("saf-target")
        safDocs.putFile(safTargetUri, "alpha.bin", "original-alpha-antes-falha".toByteArray())
        safDocs.putFile(safTargetUri, "preservado.txt", "permanece".toByteArray())
        val expectedPreFailureSafState = safDocs.readAllTreeBytes(safTargetUri)

        val safEngine = BackupCenterEngine(workDir = tmp.newFolder("saf-work"), documents = safDocs)
        val safProf = safEngine.saveProfile(
            BackupProfile(
                id = "",
                name = "Perfil SAF",
                kind = BackupProfileKind.FOLDERS,
                sourceUriOrPath = safSrcUri,
                destinationUriOrPath = safArchiveDirUri,
            ),
        )
        val safSnap = safEngine.createBackup(safProf.id)
        val safPlan = safEngine.previewRestore(safSnap.snapshotId, safTargetUri)
        expectBackupError(BackupErrorCode.CANCELLED) {
            safEngine.executeRestore(
                plan = safPlan,
                confirmedOverwrite = true,
                cancel = BackupCancellationToken { cancelSafRestore },
            )
        }

        // Confirma que a reversão automática restaurou byte a byte o estado original de safTargetUri!
        val actualAfterRollback = safDocs.readAllTreeBytes(safTargetUri)
        assertEquals(expectedPreFailureSafState.keys, actualAfterRollback.keys)
        for ((k, exp) in expectedPreFailureSafState) {
            assertArrayEquals("Rollback falhou para $k", exp, actualAfterRollback.getValue(k))
        }
    }

    // ------------------------------------------------------------------ 6. Controlador PagedModuleController e fluxo de UI

    @Test
    fun pagedControllerExposesThreeStablePagesDistinctActionsAndEndToEndFlow() = runBlocking {
        val safDocs = FakeSafDocuments(tmp.newFolder("ctrl-saf"))
        val hostOut = tmp.newFolder("ctrl-out")
        val host = buildFakeHost(hostOut, safDocs)
        val module = BackupCenterCdkModule()
        assertEquals("backup-center", module.id)
        assertEquals(CELLDROID_MODULE_API_VERSION, module.apiVersion)
        assertEquals(2, module.apiVersion)

        val controller = module.createScreen(host) as BackupCenterController
        activeController = controller
        assertTrue(controller is PagedModuleController)
        assertEquals(listOf("Perfis", "Histórico", "Restaurar"), controller.pageTitles)
        assertEquals(controller.page(0).value, controller.state.value)

        // Garante que não há nenhum ParamTableEditorSlot (não duplica o editor do Save Tools) e que IDs de ação entre abas não colidem.
        val perPageActionIds = (0 until 3).map { pageIdx ->
            val spec = controller.page(pageIdx).value
            assertFalse(spec.nodes.any { it is UiNode.ParamTableEditorSlot })
            collectActionIds(spec)
        }
        for (i in perPageActionIds.indices) {
            assertTrue("Página $i sem ações", perPageActionIds[i].isNotEmpty())
            for (j in i + 1 until perPageActionIds.size) {
                val overlap = (perPageActionIds[i] intersect perPageActionIds[j]) - setOf("task.cancel", "banner.dismiss")
                assertTrue("IDs de ação colidem entre páginas $i e $j: $overlap", overlap.isEmpty())
            }
        }

        // Fluxo completo pela UI: cria perfil -> estima -> faz backup -> verifica -> prévia de diff -> confirma restore -> rollback!
        val srcDir = tmp.newFolder("ui-src").apply {
            resolve("doc.txt").writeText("versao-backup")
        }
        val dstDir = tmp.newFolder("ui-dst")
        val targetDir = tmp.newFolder("ui-restore").apply {
            resolve("doc.txt").writeText("versao-anterior-local")
        }

        controller.onAction("prof.fieldName", mapOf("value" to "Documentos UI"))
        controller.onAction("prof.fieldSource", mapOf("value" to srcDir.absolutePath))
        controller.onAction("prof.fieldDestination", mapOf("value" to dstDir.absolutePath))
        controller.onAction("prof.save")
        assertEquals(1, controller.engine.listProfiles().size)

        controller.onAction("bak.estimate")
        withTimeout(15_000) { controller.state.first { !it.isBusy } }
        assertTrue(controller.page(0).value.nodes.flattenCards().any { it is UiNode.MetricRow })

        controller.onAction("bak.run")
        withTimeout(15_000) { controller.state.first { !it.isBusy } }
        assertEquals(1, controller.engine.listSnapshots().size)

        controller.onPageSelected(1)
        controller.onAction("hist.verifySelected")
        withTimeout(15_000) { controller.page(1).first { !it.isBusy } }
        val verifyAudits = controller.page(1).value.nodes.filterIsInstance<UiNode.AuditDiffViewSlot>()
        assertTrue(verifyAudits.isNotEmpty())
        assertTrue(verifyAudits.single().checks.all { it.severity != UiSeverity.ERROR })

        controller.onPageSelected(2)
        controller.onAction("rest.fieldTarget", mapOf("value" to targetDir.absolutePath))
        controller.onAction("rest.previewDiff")
        withTimeout(15_000) { controller.page(2).first { !it.isBusy } }
        val diffAudit = controller.page(2).value.nodes.filterIsInstance<UiNode.AuditDiffViewSlot>().single()
        assertEquals(1, diffAudit.diffs.size)
        assertEquals("MODIFIED", diffAudit.diffs.single().status)

        // Primeiro clique em rest.execute pede confirmação explícita no banner sem sobrescrever ainda.
        controller.onAction("rest.execute")
        assertEquals("versao-anterior-local", targetDir.resolve("doc.txt").readText())
        assertEquals("rest.confirmExecute", controller.page(2).value.banner?.action?.id)

        // Confirmação executa a restauração e registra o ponto de rollback.
        controller.onAction("rest.confirmExecute")
        withTimeout(15_000) { controller.page(2).first { !it.isBusy } }
        assertEquals("versao-backup", targetDir.resolve("doc.txt").readText())
        assertEquals(1, controller.engine.listRollbacks().size)

        // Recupera a versão anterior pela UI.
        controller.onAction("rb.requestRollback")
        assertEquals("rb.confirmRollback", controller.page(2).value.banner?.action?.id)
        controller.onAction("rb.confirmRollback")
        withTimeout(15_000) { controller.page(2).first { !it.isBusy } }
        assertEquals("versao-anterior-local", targetDir.resolve("doc.txt").readText())
    }

    private fun List<UiNode>.flattenCards(): List<UiNode> = flatMap { node ->
        if (node is UiNode.CardGroup) listOf(node) + node.children.flattenCards() else listOf(node)
    }

    private fun collectActionIds(spec: ModuleScreenSpec): Set<String> {
        val ids = LinkedHashSet<String>()
        spec.banner?.action?.id?.takeIf { it.isNotBlank() }?.let { ids += it }
        spec.primaryActions.forEach { if (it.id.isNotBlank()) ids += it.id }
        for (node in spec.nodes.flattenCards()) {
            when (node) {
                is UiNode.ActionButtonRow -> node.actions.forEach { if (it.id.isNotBlank()) ids += it.id }
                is UiNode.ToggleRow -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.TextFieldRow -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.ChipSelectorRow -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.EmptyState -> node.action?.id?.takeIf { it.isNotBlank() }?.let { ids += it }
                is UiNode.VirtualTreeViewerSlot -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.ParamTableEditorSlot -> if (node.actionId.isNotBlank()) ids += node.actionId
                is UiNode.MediaCanvasCardSlot -> node.actions.forEach { if (it.id.isNotBlank()) ids += it.id }
                is UiNode.LiveConsoleSlot -> {
                    if (node.actionId.isNotBlank()) ids += node.actionId
                    node.actions.forEach { if (it.id.isNotBlank()) ids += it.id }
                }
                is UiNode.SectionHeader,
                is UiNode.CardGroup,
                is UiNode.TextBlock,
                is UiNode.MetricRow,
                is UiNode.ProgressRow,
                is UiNode.AuditDiffViewSlot,
                -> Unit
            }
        }
        return ids
    }

    // ------------------------------------------------------------------ 7. Traduções, placeholders, zero marcas proibidas e assinatura .cdk

    @Test
    fun localesHaveIdenticalKeysPlaceholdersAndZeroForbiddenTerms() {
        val placeholderRegex = Regex("""%\d+\$[-+0-9.]*[a-zA-Z]""")
        val forbiddenEmbutidoRegex = Regex("""embutid[oa]s?|incrustad[oa]s?|embebid[oa]s?""", RegexOption.IGNORE_CASE)
        val forbiddenBrandTokens = setOf(
            "so" + "ny",
            "play" + "station",
            "p" + "s1",
            "p" + "s2",
            "p" + "s3",
            "p" + "s4",
            "p" + "s5",
            "p" + "sx",
            "p" + "sn",
            "p" + "sp",
            "p" + "sv" + "ita",
            "vi" + "ta",
            "dual" + "shock",
            "six" + "axis",
        )

        val pt = loadBundle("pt-BR")
        val en = loadBundle("en-US")
        val es = loadBundle("es")

        assertEquals("Chaves divergentes entre pt-BR e en-US", pt.keys, en.keys)
        assertEquals("Chaves divergentes entre pt-BR e es", pt.keys, es.keys)
        assertTrue(pt.size >= 140)

        for (code in BackupErrorCode.entries) {
            assertTrue("Falta título para erro $code", "err.${code.name}.title" in pt)
            assertTrue("Falta descrição para erro $code", "err.${code.name}.body" in pt)
        }
        for (kind in BackupProfileKind.entries) {
            assertTrue("kind.${kind.name}" in pt)
            assertTrue("kindHint.${kind.name}" in pt)
            assertTrue("defaultProfile.${kind.name}" in pt)
        }
        for (mode in BackupMode.entries) {
            assertTrue("mode.${mode.name}" in pt)
        }

        for ((tag, bundle) in listOf("pt-BR" to pt, "en-US" to en, "es" to es)) {
            for ((key, text) in bundle) {
                assertTrue("$tag:$key vazio", text.isNotBlank())
                assertFalse("$tag:$key contém termo embutido proibido", forbiddenEmbutidoRegex.containsMatchIn(text))
                assertFalse("$tag:$key contém UserKeyVault", text.contains("UserKeyVault", ignoreCase = true))

                val words = text.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
                for (w in words) {
                    assertFalse("$tag:$key contém marca registrada proibida: $w", w in forbiddenBrandTokens)
                }

                val expectedPlaceholders = placeholderRegex.findAll(pt.getValue(key)).map { it.value }.sorted().toList()
                val actualPlaceholders = placeholderRegex.findAll(text).map { it.value }.sorted().toList()
                assertEquals("Placeholders divergentes em $tag:$key", expectedPlaceholders, actualPlaceholders)
            }
        }
    }

    @Test
    fun signedCdkArchiveVerifiesWhenPresent() {
        val archive = File(System.getProperty("cdk.backup.archive", ""))
        assumeTrue(archive.isFile)
        val pubKeyFile = File(System.getProperty("cdk.trusted.pubkey", ""))
        assumeTrue(pubKeyFile.isFile)
        val raw = pubKeyFile.readBytes()
        val key = when (raw.size) {
            32, 44 -> raw
            else -> {
                val text = raw.decodeToString().lines().filterNot { it.startsWith("-----") }.joinToString("").trim()
                if (text.length == 64) {
                    ByteArray(32) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                } else {
                    Base64.getDecoder().decode(text)
                }
            }
        }
        require(key.size == 32 || key.size == 44)
        val trusted = CdkTrustedKey.fromPublicKey(key.copyOfRange(key.size - 32, key.size))
        val verified = CdkArchiveVerifier.verifyCdkFile(
            cdkFile = archive,
            trustedKeys = listOf(trusted),
            hostApiVersion = CELLDROID_MODULE_API_VERSION,
        )
        assertEquals("backup-center", verified.manifest.id)
        assertEquals(2, verified.manifest.minApiVersion)
        assertEquals(2, verified.manifest.maxApiVersion)
        assertEquals(BackupCenterCdkModule::class.java.name, verified.manifest.entryClass)
        assertTrue("i18n/pt-BR.json" in verified.i18nFiles)
        assertTrue("i18n/en-US.json" in verified.i18nFiles)
        assertTrue("i18n/es.json" in verified.i18nFiles)
    }
}
