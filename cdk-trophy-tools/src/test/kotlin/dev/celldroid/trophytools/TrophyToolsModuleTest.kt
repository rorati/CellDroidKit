package dev.celldroid.trophytools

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
import dev.celldroid.api.PagedModuleController
import dev.celldroid.api.UiNode
import dev.celldroid.api.UiSeverity
import dev.celldroid.core.trophy.TrophyConfigMetadata
import dev.celldroid.core.trophy.TrophyDefinition
import dev.celldroid.core.trophy.TrophyTrpInputEntry
import dev.celldroid.core.trophy.TrophyTrpTools
import dev.celldroid.runtime.CdkArchiveVerifier
import dev.celldroid.runtime.CdkTrustedKey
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import dev.celldroid.core.trophy.TrophyGrade as CoreTrophyGrade

class TrophyToolsModuleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val workDir by lazy { tmp.newFolder("work") }
    private val safRootDir by lazy { tmp.newFolder("saf_root") }
    private var activeController: PagedModuleController? = null

    @Volatile
    private var nextSafPickUri: String? = null

    private fun loadBundle(tag: String): Map<String, String> {
        val stream = javaClass.getResourceAsStream("/i18n/$tag.json")
            ?: error("Recurso ausente: /i18n/$tag.json")
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.mapValues { it.value.jsonPrimitive.content }
    }

    private val localeFlow = MutableStateFlow("pt-BR")

    private val testStrings = object : HostStringProvider {
        private val bundles = mapOf(
            "pt-BR" to loadBundle("pt-BR"),
            "en-US" to loadBundle("en-US"),
            "es" to loadBundle("es"),
        )

        override fun get(key: String, vararg args: Any): String {
            val map = bundles[localeFlow.value] ?: bundles.getValue("pt-BR")
            val tpl = map[key] ?: return key
            return if (args.isEmpty()) tpl else String.format(Locale.ROOT, tpl, *args)
        }

        override fun has(key: String): Boolean {
            val map = bundles[localeFlow.value] ?: bundles.getValue("pt-BR")
            return key in map
        }
    }

    private val fakeDocuments = object : ModuleDocuments {
        private val uriToFile = LinkedHashMap<String, File>()

        fun registerTree(dir: File): String {
            val uri = "content://saf.test/tree/${dir.name}-${UUID.randomUUID()}"
            uriToFile[uri] = dir
            return uri
        }

        fun registerFile(file: File): String {
            val uri = "content://saf.test/doc/${file.name}"
            uriToFile[uri] = file
            return uri
        }

        fun resolveRegisteredFile(uri: String): File =
            uriToFile[uri] ?: error("URI SAF não registrada: $uri")

        override suspend fun pick(directory: Boolean): String? = nextSafPickUri

        override fun list(uri: String): List<ModuleDocument> {
            val dir = resolveRegisteredFile(uri)
            return dir.listFiles().orEmpty().map { f ->
                val childUri = uriToFile.entries.firstOrNull { it.value == f }?.key
                    ?: registerFile(f)
                ModuleDocument(childUri, f.name, f.isDirectory, if (f.isFile) f.length() else 0L)
            }
        }

        override fun open(uri: String): InputStream = resolveRegisteredFile(uri).inputStream()

        override fun create(parent: String, name: String, directory: Boolean): String {
            val parentDir = resolveRegisteredFile(parent)
            val child = File(parentDir, name)
            require(!child.exists()) { "Documento SAF já existe: $name" }
            if (directory) {
                check(child.mkdirs()) { "Falha ao criar pasta SAF: $name" }
            } else {
                child.parentFile?.mkdirs()
                check(child.createNewFile()) { "Falha ao criar arquivo SAF: $name" }
            }
            val childUri = "$parent/$name"
            uriToFile[childUri] = child
            return childUri
        }

        override fun writeNew(uri: String): OutputStream = resolveRegisteredFile(uri).outputStream()

        override fun rename(uri: String, name: String): String {
            val src = resolveRegisteredFile(uri)
            val dst = File(src.parentFile, name)
            check(src.renameTo(dst))
            val newUri = "content://saf.test/doc/$name"
            uriToFile[newUri] = dst
            return newUri
        }

        override fun delete(uri: String): Boolean = resolveRegisteredFile(uri).deleteRecursively()

        override fun importFile(uri: String): File {
            val src = resolveRegisteredFile(uri)
            val copy = File(workDir, "imported-${UUID.randomUUID()}-${src.name}")
            src.copyTo(copy, overwrite = true)
            return copy
        }
    }

    private val fakeHost = object : ModuleServicesV2 {
        override val localeTag = localeFlow
        override val strings: HostStringProvider = testStrings
        override val documents: ModuleDocuments = fakeDocuments

        override fun resizePng(bytes: ByteArray, width: Int, height: Int, crop: Boolean): ByteArray =
            PngTools.resizePngPureJvm(bytes, width, height, crop)
                ?: error("Falha ao redimensionar PNG no mock")

        override fun openPackage(path: String) = Unit

        override suspend fun <T> streamHttp(
            url: String,
            headers: Map<String, String>,
            consume: suspend (status: Int, headers: Map<String, String>, body: InputStream) -> T,
        ): T = error("Rede não utilizada por trophy-tools")

        override val crypto = object : HostCryptoService {
            override val isNativeActive: Boolean = false
            override fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
            override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
            override fun aes128Cmac(key16: ByteArray, data: ByteArray): ByteArray = error("CMAC não usado")
            override fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean = false
        }

        override val storage = object : HostStorageService {
            override val defaultOutputDir: String get() = workDir.absolutePath
            override fun resolveDisplayName(uriOrPath: String): String =
                if (uriOrPath.startsWith("content://")) {
                    uriToName(uriOrPath)
                } else {
                    File(uriOrPath).name
                }

            override fun readBytes(uriOrPath: String, maxBytes: Int): ByteArray =
                if (uriOrPath.startsWith("content://")) {
                    fakeDocuments.open(uriOrPath).use { it.readBytes() }
                } else {
                    File(uriOrPath).readBytes()
                }

            override fun readText(uriOrPath: String, maxBytes: Int): String =
                readBytes(uriOrPath, maxBytes).toString(Charsets.UTF_8)

            override fun isWritableDir(path: String): Boolean = File(path).isDirectory && File(path).canWrite()

            private fun uriToName(uri: String): String =
                runCatching { fakeDocuments.resolveRegisteredFile(uri).name }
                    .getOrDefault(uri.substringAfterLast('/'))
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
            override fun inspectPngDimensions(bytes: ByteArray): Pair<Int, Int>? =
                PngTools.validate(bytes).info?.let { it.width to it.height }

            override fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
            override fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)
        }

        override val network = object : HostNetworkService {
            override suspend fun httpGet(url: String, headers: Map<String, String>, maxBytes: Int): Pair<Int, ByteArray> =
                error("Rede não usada")

            override fun localLanAddresses(): List<String> = emptyList()
        }

        override val preferences = object : HostPreferencesService {
            private val map = LinkedHashMap<String, Any>()
            override fun getString(key: String, defaultValue: String): String = (map[key] as? String) ?: defaultValue
            override fun putString(key: String, value: String) {
                map[key] = value
            }
            override fun getBoolean(key: String, defaultValue: Boolean): Boolean = (map[key] as? Boolean) ?: defaultValue
            override fun putBoolean(key: String, value: Boolean) {
                map[key] = value
            }
        }
    }

    @After
    fun tearDown() {
        activeController?.onDispose()
        activeController = null
        nextSafPickUri = null
    }

    private fun awaitIdle(ctrl: PagedModuleController) = runBlocking {
        withTimeout(15_000) {
            ctrl.state.first { !it.isBusy }
        }
    }

    // ------------------------------------------------------------------ 1. Interoperabilidade com TrophyTrpTools

    @Test
    fun interoperabilityRoundTripBetweenTrophyTrpToolsAndTrpArchiveEngine() {
        val coreMeta = TrophyConfigMetadata(
            npCommId = "NPWR77889_00",
            trophySetVersion = "01.00",
            titleName = "Coração Áureo — Edição Atlântica",
            titleDetail = "Conquistas com acentuação: São Paulo, Español ¡Éxito! & Crônicas",
            trophies = listOf(
                TrophyDefinition(
                    id = 0,
                    grade = CoreTrophyGrade.PLATINUM,
                    hidden = false,
                    name = "Mestre Absoluto",
                    detail = "Conquiste todos os desafios do projeto.",
                    groupId = 0,
                ),
                TrophyDefinition(
                    id = 1,
                    grade = CoreTrophyGrade.SILVER,
                    hidden = true,
                    name = "Segredo das Águas",
                    detail = "Descubra a passagem submersa sem falhar.",
                    groupId = 0,
                ),
            ),
        )
        val sfmBytes = TrophyTrpTools.encodeConfigSfm(coreMeta).toByteArray(Charsets.UTF_8)
        val icon0 = PngTools.generateBannerPng(320, 176, 0x1E4D6B)
        val trop000 = PngTools.generateTrophyIconPng(240, 240, TrophyGrade.PLATINUM.accentRgb)
        val trop001 = PngTools.generateTrophyIconPng(240, 240, TrophyGrade.SILVER.accentRgb)
        val unknownBlob = ByteArray(1537) { idx -> ((idx * 37 + 11) and 0xFF).toByte() }

        val sourceTrp = File(tmp.root, "FROM_CORE_TOOLS.TRP")
        val builtByCore = TrophyTrpTools.build(
            entries = listOf(
                TrophyTrpInputEntry("TROPCONF.SFM", sfmBytes),
                TrophyTrpInputEntry("ICON0.PNG", icon0),
                TrophyTrpInputEntry("TROP000.PNG", trop000),
                TrophyTrpInputEntry("TROP001.PNG", trop001),
                TrophyTrpInputEntry("CUSTOM_NOTE.BIN", unknownBlob),
            ),
            outputFile = sourceTrp,
            version = 2,
        )
        assertNotNull(builtByCore.headerSha1Hex)

        // Abre no motor do módulo Trophy Tools e valida SHA-1, acentuação e entrada desconhecida
        val opened = TrpArchiveEngine.openTrp(sourceTrp, tmp.newFolder("staging_interop"))
        assertEquals(true, opened.sourceSha1Valid)
        assertEquals(builtByCore.headerSha1Hex, opened.sourceHeaderSha1Hex)
        assertEquals("NPWR77889_00", opened.npCommId)
        assertEquals("Coração Áureo — Edição Atlântica", opened.defaultTitle.name)
        assertEquals(2, opened.trophies.size)
        assertEquals(1, opened.preservedEntries.size)
        assertEquals("CUSTOM_NOTE.BIN", opened.preservedEntries.single().name)

        // Edita o projeto: adiciona grupo extra, traduções pt-BR (17) e es-ES (03), novo troféu e reordena
        val edited = opened
            .copy(padIdsToThreeDigits = true)
            .addGroup(name = "Expansão Amazônia", detail = "Missões inéditas na floresta")
            .addLanguage("17")
            .addLanguage("03")
            .withTitle("17", "Coração Áureo — Edição Brasil", "Tradução completa em português.")
            .withTitle("03", "Corazón Áureo — Edición Ibérica", "Traducción completa al español.")
            .addTrophy(
                name = "Explorador Noturno",
                detail = "Atravesse a trilha sob neblina intensa.",
                grade = TrophyGrade.GOLD,
                hidden = false,
                groupId = 1,
                linkToPlatinum = true,
            )
            .moveTrophy(index = 2, delta = -1, renumberIds = true)

        val validation = TrophyValidationAndDiff.validateProject(edited, testStrings)
        assertTrue("Projeto editado deve passar na validação: ${validation.checks}", validation.canBuild)

        // Reconstrói em novo arquivo .TRP e compara contra o projeto
        val rebuiltTrp = File(tmp.root, "REBUILT_BY_MODULE.TRP")
        val buildSummary = TrpArchiveEngine.buildProjectToTrp(edited, rebuiltTrp, allowOverwrite = false)
        assertEquals(true, buildSummary.header.sha1Valid)

        val comparison = TrophyValidationAndDiff.reopenAndCompare(edited, rebuiltTrp, tmp.newFolder("staging_cmp"), testStrings)
        assertTrue("Reabertura deve bater 100% com o projeto: ${comparison.checks}", comparison.matchesProject)
        assertTrue(comparison.diffs.any { it.path == "CUSTOM_NOTE.BIN" && it.status == "UNCHANGED" })
        assertTrue(comparison.diffs.any { it.path == "TROP_17.SFM" && it.status == "ADDED" })
        assertTrue(comparison.diffs.any { it.path == "GR001.PNG" && it.status == "ADDED" })

        // Valida leitura, metadados e extração do arquivo reconstruído usando TrophyTrpTools do core-pkg
        val inspectedByCore = TrophyTrpTools.inspect(rebuiltTrp)
        assertEquals(buildSummary.header.headerSha1Hex, inspectedByCore.headerSha1Hex)
        val coreCfg = requireNotNull(inspectedByCore.configMetadata)
        assertEquals("NPWR77889_00", coreCfg.npCommId)
        assertEquals("Coração Áureo — Edição Atlântica", coreCfg.titleName)
        assertEquals(3, coreCfg.trophies.size)
        // Como movemos o troféu Ouro (índice 2 -> índice 1) com renumeração contígua, ID 1 agora é Ouro no grupo 1
        assertEquals(CoreTrophyGrade.GOLD, coreCfg.trophies[1].grade)
        assertEquals(1, coreCfg.trophies[1].groupId)
        assertEquals("Explorador Noturno", coreCfg.trophies[1].name)

        // Entrada desconhecida preservada intacta ao ler e extrair com TrophyTrpTools
        assertArrayEquals(unknownBlob, TrophyTrpTools.readEntryBytes(rebuiltTrp, "CUSTOM_NOTE.BIN"))
        val extractedByCoreDir = tmp.newFolder("core_extract_verify")
        val extractRes = TrophyTrpTools.extractAll(rebuiltTrp, extractedByCoreDir)
        assertEquals(inspectedByCore.entryCount, extractRes.extractedFiles)
        assertArrayEquals(unknownBlob, File(extractedByCoreDir, "CUSTOM_NOTE.BIN").readBytes())
        assertTrue(File(extractedByCoreDir, "TROP_17.SFM").readText(Charsets.UTF_8).contains("Edição Brasil"))
        assertTrue(File(extractedByCoreDir, "TROP_03.SFM").readText(Charsets.UTF_8).contains("Edición Ibérica"))
    }

    // ------------------------------------------------------------------ 2. Duplicatas, PNGs inválidos e truncamento

    @Test
    fun duplicatesInvalidImagesTruncatedFilesAndXxeAreRejectedOrFlagged() {
        // 2.1 XML com XXE / DOCTYPE rejeitado imediatamente
        val xxeXml = """<?xml version="1.0" encoding="UTF-8"?><!DOCTYPE trophyconf [<!ENTITY xxe "boom">]><trophyconf version="1.1"></trophyconf>"""
        assertThrows(IllegalArgumentException::class.java) {
            TrophySfmCodec.parseSfmXml(xxeXml)
        }

        // 2.2 SFM com IDs duplicados, grupo inexistente, múltiplos Platinas e PNG corrompido
        val duplicateSfm = """
            <?xml version="1.0" encoding="UTF-8"?>
            <trophyconf version="1.1">
             <npcommid>NPWR11111_00</npcommid>
             <trophyset-version>01.00</trophyset-version>
             <title-name>Conjunto de Teste</title-name>
             <title-detail>Teste de duplicatas</title-detail>
             <custom-vendor flag="kept">valor</custom-vendor>
             <trophy id="000" gid="000" hidden="no" ttype="P"><name>Platina A</name><detail>A</detail></trophy>
             <trophy id="000" gid="099" hidden="no" ttype="P"><name>Platina Duplicada</name><detail>B</detail></trophy>
            </trophyconf>
        """.trimIndent()
        val parsed = TrophySfmCodec.parseSfmXml(duplicateSfm)
        assertEquals(listOf("""<custom-vendor flag="kept">valor</custom-vendor>"""), parsed.unknownElementsXml)

        val badPng = PngTools.generateTrophyIconPng(240, 240, 0xCC8844).also {
            it[it.size - 18] = (it[it.size - 18].toInt() xor 0xFF).toByte() // Corrompe CRC/dados
        }
        assertFalse(PngTools.validate(badPng).valid)
        assertEquals("png_bad_crc", PngTools.validate(badPng).errorCode)
        assertEquals("png_truncated", PngTools.validate(ByteArray(12)).errorCode)
        assertEquals("png_bad_signature", PngTools.validate(ByteArray(48) { 0x42 }).errorCode)

        val brokenProject = TrophyProject(
            sourceName = "BROKEN.TRP",
            npCommId = "INVALID_ID",
            trophySetVersion = "1.0",
            defaultTitle = TrophyLocalizedText("Conjunto de Teste", "Detalhe"),
            trophies = parsed.trophies.map { t ->
                TrophyEntryDef(t.id, t.grade, t.hidden, t.groupId, t.platinumLinkId, TrophyLocalizedText(t.name, t.detail))
            },
            icon0Bytes = PngTools.generateBannerPng(),
            trophyIcons = mapOf(0 to badPng),
        )
        val report = TrophyValidationAndDiff.validateProject(brokenProject, testStrings)
        assertFalse(report.canBuild)
        val errorIds = report.checks.filter { it.severity == UiSeverity.ERROR }.map { it.id }.toSet()
        assertTrue("meta.npcommid" in errorIds)
        assertTrue("meta.setver" in errorIds)
        assertTrue("trophy.duplicates" in errorIds)
        assertTrue("trophy.platinum.count" in errorIds)
        assertTrue("trophy.groupref.0" in errorIds)
        assertTrue("png.trophy.0" in errorIds)

        // Normalizar IDs e corrigir campos resolve duplicatas
        val fixed = brokenProject
            .withMetadata(npCommId = "NPWR11111_00", trophySetVersion = "01.00")
            .updateTrophyAt(index = 1, grade = TrophyGrade.BRONZE, groupId = 0)
            .renumberTrophiesContiguous()
            .withTrophyIcon(0, PngTools.generateTrophyIconPng(240, 240, TrophyGrade.PLATINUM.accentRgb))
            .withTrophyIcon(1, PngTools.generateTrophyIconPng(240, 240, TrophyGrade.BRONZE.accentRgb))
        assertEquals(listOf(0, 1), fixed.trophies.map { it.id })
        assertTrue(TrophyValidationAndDiff.validateProject(fixed, testStrings).canBuild)

        // 2.3 Redimensionamento PNG puro JVM
        val oversized = PngTools.generateTrophyIconPng(360, 280, 0x55AA77)
        val resized240 = requireNotNull(PngTools.resizePngPureJvm(oversized, 240, 240, crop = true))
        val resizedInfo = requireNotNull(PngTools.validate(resized240).info)
        assertEquals(240, resizedInfo.width)
        assertEquals(240, resizedInfo.height)

        // 2.4 TRP truncado e TRP com entrada duplicada na tabela binária
        val validTrp = File(tmp.root, "VALID_FOR_TRUNC.TRP")
        TrpArchiveEngine.buildProjectToTrp(fixed, validTrp)
        val truncatedHeader = File(tmp.root, "TRUNC_HDR.TRP").apply {
            writeBytes(validTrp.readBytes().copyOf(24))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TrpArchiveEngine.inspectHeaderAndEntries(truncatedHeader)
        }
        val truncatedPayload = File(tmp.root, "TRUNC_DATA.TRP").apply {
            val full = validTrp.readBytes()
            writeBytes(full.copyOf(full.size - 32))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TrpArchiveEngine.inspectHeaderAndEntries(truncatedPayload)
        }

        // Adulterar 1 byte do payload deve acusar sha1Valid == false
        val tamperedSha1 = File(tmp.root, "TAMPERED_SHA1.TRP").apply {
            writeBytes(validTrp.readBytes())
        }
        RandomAccessFile(tamperedSha1, "rw").use { raf ->
            raf.seek(raf.length() - 4)
            val b = raf.read()
            raf.seek(raf.length() - 4)
            raf.write(b xor 0x55)
        }
        val tamperedHeader = TrpArchiveEngine.inspectHeaderAndEntries(tamperedSha1)
        assertEquals(false, tamperedHeader.sha1Valid)
    }

    // ------------------------------------------------------------------ 3. Proibição estrita de arquivos de conta

    @Test
    fun accountAchievementFilesAreBlockedAcrossCodecEngineAndController() {
        val forbiddenNames = listOf("TROPUSR.DAT", "troptrns.dat", "TROPCONF.SYSM", "TROPSTATE.DAT")
        for (name in forbiddenNames) {
            assertTrue(TrophySfmCodec.isForbiddenAccountFile(name))
            assertThrows(TrophyAccountFileForbiddenException::class.java) {
                TrophySfmCodec.ensureNotAccountUnlockFile(name)
            }
            assertThrows(TrophyAccountFileForbiddenException::class.java) {
                TrpArchiveEngine.sanitizeEntryName(name)
            }
            val fakeAccountFile = File(tmp.root, name).apply { writeBytes(ByteArray(128)) }
            assertThrows(TrophyAccountFileForbiddenException::class.java) {
                TrpArchiveEngine.openProject(fakeAccountFile)
            }
        }

        // Verifica que o controlador UI bloqueia abertura de TROPUSR.DAT e registra erro sem carregar projeto
        val forbiddenFile = File(tmp.root, "TROPUSR.DAT").apply { writeBytes(ByteArray(128) { 0x11 }) }
        val originalBytes = forbiddenFile.readBytes()
        val ctrl = TrophyToolsCdkModule().createScreen(fakeHost) as PagedModuleController
        activeController = ctrl
        ctrl.onAction("project.pathInput", mapOf("value" to forbiddenFile.absolutePath))
        ctrl.onAction("project.openPath")
        awaitIdle(ctrl)

        val banner = ctrl.state.value.banner
        assertNotNull(banner)
        assertEquals(UiSeverity.ERROR, banner?.severity)
        assertArrayEquals("Arquivo de conta jamais deve ser modificado", originalBytes, forbiddenFile.readBytes())
    }

    // ------------------------------------------------------------------ 4. SFM binário assinado + backup verificável

    @Test
    fun binarySignedSfmIsReadOnlyAndOverwriteCreatesVerifiedBackup() {
        val binaryEsfm = "ESFM\u0000\u0001\u0002\u0003PAYLOAD_ASSINADO_OPACO".toByteArray(Charsets.ISO_8859_1)
        val icon0 = PngTools.generateBannerPng()
        val signedTrp = File(tmp.root, "SIGNED.TRP")
        TrophyTrpTools.build(
            entries = listOf(
                TrophyTrpInputEntry("TROPCONF.SFM", binaryEsfm),
                TrophyTrpInputEntry("ICON0.PNG", icon0),
            ),
            outputFile = signedTrp,
        )

        val openedSigned = TrpArchiveEngine.openTrp(signedTrp)
        assertTrue(openedSigned.readOnlySignedConfig)
        assertThrows(IllegalStateException::class.java) {
            openedSigned.addTrophy(name = "Bloqueado")
        }
        val extractedSignedDir = tmp.newFolder("extracted_signed")
        TrpArchiveEngine.extractProjectToDirectory(openedSigned, extractedSignedDir)
        assertArrayEquals(binaryEsfm, File(extractedSignedDir, "TROPCONF.SFM").readBytes())

        // Teste de proteção de sobrescrita e backup .bak verificável
        val own = TrophyProject.createBlankOwnProject("Projeto A", "Versão 1", "Troféu 1", "Detalhe 1")
        val targetOut = File(tmp.root, "OWN_TARGET.TRP")
        TrpArchiveEngine.buildProjectToTrp(own, targetOut, allowOverwrite = false)
        val v1Hash = TrophyHashUtils.sha256Hex(targetOut)

        val ownV2 = own.addTrophy("Troféu 2", "Detalhe 2", TrophyGrade.GOLD)
        assertThrows(IllegalArgumentException::class.java) {
            TrpArchiveEngine.buildProjectToTrp(ownV2, targetOut, allowOverwrite = false)
        }
        assertEquals(v1Hash, TrophyHashUtils.sha256Hex(targetOut))

        val overwriteSummary = TrpArchiveEngine.buildProjectToTrp(ownV2, targetOut, allowOverwrite = true)
        assertNotNull(overwriteSummary.backupFile)
        assertEquals(v1Hash, overwriteSummary.backupSha256Hex)
        assertEquals(v1Hash, TrophyHashUtils.sha256Hex(requireNotNull(overwriteSummary.backupFile)))
    }

    // ------------------------------------------------------------------ 5. Fluxo completo UI PagedModuleController + SAF

    @Test
    fun pagedControllerEndToEndWorkflowUndoRedoSafAndDistinctActions() {
        val module = TrophyToolsCdkModule()
        assertEquals("trophy-tools", module.id)
        assertEquals(2, module.apiVersion)

        val ctrl = module.createScreen(fakeHost) as PagedModuleController
        activeController = ctrl
        assertEquals(4, ctrl.pageTitles.size)
        assertEquals(ctrl.page(0).value, ctrl.state.value)

        // Cria projeto em branco
        ctrl.onAction("project.newBlank")
        assertNull(ctrl.state.value.banner)

        // Verifica que os IDs de ações interativas dentro de cada página são distintos
        for (pageIdx in 0 until 4) {
            val spec = ctrl.page(pageIdx).value
            val buttonIds = spec.nodes.flatMap { node ->
                when (node) {
                    is UiNode.ActionButtonRow -> node.actions.map { it.id }
                    is UiNode.CardGroup -> node.children.filterIsInstance<UiNode.ActionButtonRow>()
                        .flatMap { it.actions.map { a -> a.id } }
                    is UiNode.MediaCanvasCardSlot -> node.actions.map { it.id }
                    else -> emptyList()
                }
            }
            assertEquals("IDs duplicados na página $pageIdx: $buttonIds", buttonIds.distinct(), buttonIds)
        }

        // Edita metadados com acentuação e aplica
        ctrl.onAction("project.metaNpCommId", mapOf("value" to "NPWR54321_00"))
        ctrl.onAction("project.metaSetVersion", mapOf("value" to "01.10"))
        ctrl.onAction("project.metaTitleName", mapOf("value" to "Odisseia Estelar — Capítulo Único"))
        ctrl.onAction("project.metaTitleDetail", mapOf("value" to "Conjunto autoral com traduções e grupos."))
        ctrl.onAction("project.applyMeta")

        // Adiciona idioma 17 (pt-BR) e edita título traduzido
        ctrl.onAction("project.selectAddLangCandidate", mapOf("optionId" to "17"))
        ctrl.onAction("project.addLanguage")
        ctrl.onAction("project.metaTitleName", mapOf("value" to "Odisseia Estelar (BR)"))
        ctrl.onAction("project.applyMeta")

        // Adiciona grupo extra no Editor (modo GROUPS)
        ctrl.onAction("editor.selectTarget", mapOf("optionId" to "GROUPS"))
        ctrl.onAction("editor.fieldNewGroupName", mapOf("value" to "Expansão Nebulosa"))
        ctrl.onAction("editor.fieldNewGroupDetail", mapOf("value" to "Desafios adicionais"))
        ctrl.onAction("editor.addGroup")

        // Volta ao modo TROPHIES, adiciona troféu Ouro, move para o topo e testa Undo / Redo
        ctrl.onAction("editor.selectTarget", mapOf("optionId" to "TROPHIES"))
        ctrl.onAction("editor.fieldNewTrophyName", mapOf("value" to " Vitória Relâmpago "))
        ctrl.onAction("editor.fieldNewTrophyDetail", mapOf("value" to "Vença em menos de 3 minutos."))
        ctrl.onAction("editor.selectNewTrophyGrade", mapOf("optionId" to "G"))
        ctrl.onAction("editor.addTrophy")
        ctrl.onAction("editor.moveUp")

        // Testa Desfazer e Refazer
        ctrl.onAction("history.undo")
        ctrl.onAction("history.redo")

        // Testa filtros na página 1 (Troféus)
        ctrl.onAction("trophies.filterGrade", mapOf("optionId" to "G"))
        val filteredTrophiesTree = ctrl.page(1).value.nodes
            .filterIsInstance<UiNode.VirtualTreeViewerSlot>()
            .single { it.id == "tree.trophies" }
        assertEquals(1, filteredTrophiesTree.items.size)
        assertTrue(filteredTrophiesTree.items.single().name.contains("Vitória Relâmpago"))
        ctrl.onAction("trophies.filterGrade", mapOf("optionId" to "ALL"))

        // Extrai seleção via SAF e reconstrói novo arquivo TRP
        val safTreeUri = fakeDocuments.registerTree(safRootDir)
        nextSafPickUri = safTreeUri
        ctrl.onAction("export.selectEntriesTree", mapOf("selected" to "TROPCONF.SFM,TROP_17.SFM", "query" to ""))
        ctrl.onAction("export.extractSelectedSaf")
        awaitIdle(ctrl)
        val safExtractedFolder = safRootDir.listFiles().orEmpty().single { it.isDirectory }
        assertTrue(File(safExtractedFolder, "TROPCONF.SFM").isFile)
        assertTrue(File(safExtractedFolder, "TROP_17.SFM").isFile)

        ctrl.onAction("export.fieldOutputName", mapOf("value" to "ODISSEIA-OUT.TRP"))
        ctrl.onAction("export.buildNewTrp")
        awaitIdle(ctrl)

        val builtTrp = File(workDir, "ODISSEIA-OUT.TRP")
        assertTrue("Arquivo TRP reconstruído deve existir", builtTrp.isFile)

        // Exporta TRP completo também via SAF
        nextSafPickUri = safTreeUri
        ctrl.onAction("export.exportTrpSaf")
        awaitIdle(ctrl)
        assertTrue(safRootDir.listFiles().orEmpty().any { it.isFile && it.name.endsWith(".trp", ignoreCase = true) })

        // Confere com TrophyTrpTools do core-pkg
        val coreInspect = TrophyTrpTools.inspect(builtTrp)
        assertEquals("NPWR54321_00", coreInspect.configMetadata?.npCommId)
        assertEquals(2, coreInspect.configMetadata?.trophies?.size)
        assertEquals(CoreTrophyGrade.GOLD, coreInspect.configMetadata?.trophies?.first()?.grade)
    }

    // ------------------------------------------------------------------ 6. Recursos i18n e assinatura .cdk

    @Test
    fun i18nBundlesHaveIdenticalKeysPlaceholdersAndZeroTrademarks() {
        val forbiddenRegex = Regex(
            """(?<![A-Za-z0-9])(sony|playstation|ps[1-5x]|psn|psp|psvita|vita|dualshock|sixaxis)(?![A-Za-z0-9])""",
            RegexOption.IGNORE_CASE,
        )
        val forbiddenEmbutido = Regex("""embutid[oa]s?|incrustad[oa]s?|embebid[oa]s?""", RegexOption.IGNORE_CASE)
        val placeholderRegex = Regex("""%\d+\$[-+0-9.]*[a-zA-Z]""")

        val pt = loadBundle("pt-BR")
        val en = loadBundle("en-US")
        val es = loadBundle("es")

        assertEquals(pt.keys, en.keys)
        assertEquals(pt.keys, es.keys)

        for ((tag, map) in listOf("pt-BR" to pt, "en-US" to en, "es" to es)) {
            assertEquals("Trophy Tools", map["module.name"])
            for ((key, value) in map) {
                assertTrue("$tag:$key vazio", value.isNotBlank())
                assertFalse("$tag:$key contém marca proibida: $value", forbiddenRegex.containsMatchIn(value))
                assertFalse("$tag:$key contém termo proibido: $value", forbiddenEmbutido.containsMatchIn(value))
                val expectedPlaceholders = placeholderRegex.findAll(pt.getValue(key)).map { it.value }.sorted().toList()
                val actualPlaceholders = placeholderRegex.findAll(value).map { it.value }.sorted().toList()
                assertEquals("Placeholders divergentes em $tag:$key", expectedPlaceholders, actualPlaceholders)
            }
        }
    }

    @Test
    fun signedCdkArchiveMatchesManifestContract() {
        val archiveFile = File(System.getProperty("cdk.trophy.archive", ""))
        assumeTrue(archiveFile.isFile)
        val pubFile = File(System.getProperty("cdk.trusted.pubkey", ""))
        assumeTrue(pubFile.isFile)
        val raw = pubFile.readBytes()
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
        val verified = CdkArchiveVerifier.verifyCdkFile(archiveFile, listOf(trusted))
        assertEquals("trophy-tools", verified.manifest.id)
        assertEquals(2, verified.manifest.minApiVersion)
        assertEquals(2, verified.manifest.maxApiVersion)
        assertEquals(TrophyToolsCdkModule::class.java.name, verified.manifest.entryClass)
        assertEquals(listOf("trp", "sfm"), verified.manifest.supportedExtensions)
    }
}
