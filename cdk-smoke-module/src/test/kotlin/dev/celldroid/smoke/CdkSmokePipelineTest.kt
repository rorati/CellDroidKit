package dev.celldroid.smoke

import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.CdkFileDigest
import dev.celldroid.api.HostCryptoService
import dev.celldroid.api.HostMediaService
import dev.celldroid.api.HostNetworkService
import dev.celldroid.api.HostPreferencesService
import dev.celldroid.api.HostServices
import dev.celldroid.api.HostStorageService
import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.HostTaskService
import dev.celldroid.api.ModuleManifest
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.UiNode
import dev.celldroid.runtime.CLASSES_DEX_ENTRY
import dev.celldroid.runtime.CdkArchiveVerifier
import dev.celldroid.runtime.CdkSecurityException
import dev.celldroid.runtime.CdkTrustedKey
import dev.celldroid.runtime.Ed25519JvmVerifier
import dev.celldroid.runtime.I18N_EN_US_ENTRY
import dev.celldroid.runtime.I18N_PT_BR_ENTRY
import dev.celldroid.runtime.MANIFEST_ENTRY
import dev.celldroid.runtime.SIG_ENTRY
import dev.celldroid.runtime.computeKeyId
import dev.celldroid.runtime.encodeSignatureBlob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.NamedParameterSpec
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class CdkSmokePipelineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { encodeDefaults = true }

    // ------------------------------------------------------------------
    // Contrato do módulo e dos 5 Rich Slots
    // ------------------------------------------------------------------

    @Test
    fun smokeModuleInstantiatesAndExercisesHostServicesAndFiveRichSlots() {
        val module = SmokeTestModule::class.java.getDeclaredConstructor().newInstance()
        assertEquals("smoke-diagnostic", module.id)
        assertEquals(CELLDROID_MODULE_API_VERSION, module.apiVersion)

        val host = FakeHostServices(loadResourceStrings(I18N_PT_BR_ENTRY), nativeCrypto = true)
        val controller = module.createScreen(host, "content://samples/probe.cdktest")
        val spec = controller.state.value

        assertNotNull(spec.banner)
        assertEquals("Diagnóstico de Módulo Dinâmico", spec.title)
        assertTrue("host.strings.get deve ser consultado", host.stringsQueried.isNotEmpty())
        assertTrue("host.crypto.sha256 deve ser exercitado", host.sha256Calls > 0)
        assertTrue("host.media.encodeBase64 deve ser exercitado", host.encodeBase64Calls > 0)
        assertTrue(host.prefsReadKeys.contains(SmokeTestModule.PREF_VERBOSE_KEY))

        // Nós básicos obrigatórios
        assertTrue(spec.nodes.any { it is UiNode.SectionHeader })
        assertTrue(spec.nodes.any { it is UiNode.CardGroup })
        assertTrue(spec.nodes.any { it is UiNode.MetricRow })
        assertTrue(spec.nodes.any { it is UiNode.ToggleRow })
        assertTrue(spec.nodes.any { it is UiNode.TextFieldRow })
        assertTrue(spec.nodes.any { it is UiNode.ChipSelectorRow })
        assertTrue(spec.nodes.any { it is UiNode.ProgressRow })
        assertTrue(spec.nodes.any { it is UiNode.ActionButtonRow })

        // Todos os 5 Rich Slots presentes e preenchidos
        val tree = spec.nodes.filterIsInstance<UiNode.VirtualTreeViewerSlot>().single()
        val params = spec.nodes.filterIsInstance<UiNode.ParamTableEditorSlot>().single()
        val media = spec.nodes.filterIsInstance<UiNode.MediaCanvasCardSlot>().single()
        val audit = spec.nodes.filterIsInstance<UiNode.AuditDiffViewSlot>().single()
        val console = spec.nodes.filterIsInstance<UiNode.LiveConsoleSlot>().single()

        assertTrue(tree.items.size >= 4)
        assertTrue(params.rows.size >= 3)
        assertEquals(3, params.bitflagChips.size)
        assertEquals(1, media.widthPx)
        assertEquals(1, media.heightPx)
        assertEquals("PNG", media.formatLabel)
        assertNotNull(media.imageBase64)
        val pngBytes = Base64.getDecoder().decode(media.imageBase64!!)
        assertArrayEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            pngBytes.copyOfRange(0, 8),
        )
        assertTrue(audit.checks.isNotEmpty())
        assertTrue(audit.diffs.isNotEmpty())
        assertTrue(console.lines.isNotEmpty())
        assertTrue(console.isRunning)

        // Métricas refletem native crypto e launchUri
        val metrics = spec.nodes.filterIsInstance<UiNode.MetricRow>()
        assertTrue(metrics.any { it.value == "Nativo ativo" })
        assertTrue(metrics.any { it.value == "content://samples/probe.cdktest" })

        controller.onDispose()
        module.onUnload()
    }

    @Test
    fun smokeControllerHandlesAllInteractiveActionsAndDispose() {
        val host = FakeHostServices(loadResourceStrings(I18N_PT_BR_ENTRY), nativeCrypto = false)
        val controller = SmokeTestModule().createScreen(host)

        // Toggle persiste via host.preferences
        controller.onAction(SmokeTestModule.ACTION_TOGGLE_VERBOSE, mapOf("checked" to "true"))
        assertTrue(host.preferences.getBoolean(SmokeTestModule.PREF_VERBOSE_KEY, false))
        assertTrue(controller.state.value.nodes.filterIsInstance<UiNode.ToggleRow>().single().checked)

        // Campo de texto com validação regex compatível com ICU
        controller.onAction(SmokeTestModule.ACTION_TEXT_NOTE, mapOf("value" to "tag-[ok]_{01}"))
        assertNull(controller.state.value.nodes.filterIsInstance<UiNode.TextFieldRow>().single().errorText)
        controller.onAction(SmokeTestModule.ACTION_TEXT_NOTE, mapOf("value" to "invalido!@#"))
        assertNotNull(controller.state.value.nodes.filterIsInstance<UiNode.TextFieldRow>().single().errorText)

        // Chip selector filtra checks de auditoria
        controller.onAction(SmokeTestModule.ACTION_CHIP_FILTER, mapOf("selected" to SmokeTestModule.FILTER_CRYPTO))
        val filteredAudit = controller.state.value.nodes.filterIsInstance<UiNode.AuditDiffViewSlot>().single()
        assertTrue(filteredAudit.checks.isNotEmpty())
        assertTrue(filteredAudit.checks.all { it.id.startsWith("crypto.") })

        // Rich Slot 1: VirtualTreeViewerSlot (busca + seleção)
        controller.onAction(SmokeTestModule.ACTION_TREE, mapOf("searchQuery" to "payload"))
        val treeAfterSearch = controller.state.value.nodes.filterIsInstance<UiNode.VirtualTreeViewerSlot>().single()
        assertEquals("payload", treeAfterSearch.searchQuery)
        assertTrue(treeAfterSearch.items.all { it.path.contains("payload", ignoreCase = true) })

        controller.onAction(SmokeTestModule.ACTION_TREE, mapOf("path" to "DATA/payload.bin"))
        val treeAfterSelect = controller.state.value.nodes.filterIsInstance<UiNode.VirtualTreeViewerSlot>().single()
        assertTrue("DATA/payload.bin" in treeAfterSelect.selectedPaths)

        // Rich Slot 2: ParamTableEditorSlot (edição de linha, bitflag chips e guidedMode)
        controller.onAction(
            SmokeTestModule.ACTION_PARAMS,
            mapOf("key" to SmokeTestModule.PARAM_KEY_TITLE, "value" to "Novo Pacote"),
        )
        controller.onAction(
            SmokeTestModule.ACTION_PARAMS,
            mapOf("bitflagId" to SmokeTestModule.FLAG_MEDIA_ID, "selected" to "true"),
        )
        controller.onAction(SmokeTestModule.ACTION_PARAMS, mapOf("event" to "toggle_guided"))
        val paramsAfter = controller.state.value.nodes.filterIsInstance<UiNode.ParamTableEditorSlot>().single()
        assertEquals("Novo Pacote", paramsAfter.rows.first { it.key == SmokeTestModule.PARAM_KEY_TITLE }.value)
        assertEquals("0x07", paramsAfter.rows.first { it.key == SmokeTestModule.PARAM_KEY_FLAGS }.value)
        assertFalse(paramsAfter.guidedMode)

        // Rich Slot 4: AuditDiffViewSlot reflete alteração no parâmetro
        val diffsAfter = controller.state.value.nodes.filterIsInstance<UiNode.AuditDiffViewSlot>().single().diffs
        assertTrue(diffsAfter.any { it.path == "PARAMS/MODULE_TITLE" && it.status == "MODIFIED" })

        // Rich Slot 3: MediaCanvasCardSlot ação de inspeção
        controller.onAction(SmokeTestModule.ACTION_MEDIA_INSPECT)

        // Rich Slot 5: LiveConsoleSlot (ping, stop, clear)
        controller.onAction(SmokeTestModule.ACTION_CONSOLE, mapOf("event" to "ping", "message" to "heartbeat"))
        assertTrue(
            controller.state.value.nodes.filterIsInstance<UiNode.LiveConsoleSlot>().single()
                .lines.any { it.message.contains("heartbeat") },
        )
        controller.onAction(SmokeTestModule.ACTION_CONSOLE, mapOf("event" to "stop"))
        assertFalse(controller.state.value.nodes.filterIsInstance<UiNode.LiveConsoleSlot>().single().isRunning)
        controller.onAction(SmokeTestModule.ACTION_CONSOLE, mapOf("event" to "clear"))
        assertTrue(controller.state.value.nodes.filterIsInstance<UiNode.LiveConsoleSlot>().single().lines.isEmpty())

        // Reset e execução de diagnóstico
        controller.onAction(SmokeTestModule.ACTION_RESET)
        assertFalse(host.preferences.getBoolean(SmokeTestModule.PREF_VERBOSE_KEY, true))
        controller.onAction(SmokeTestModule.ACTION_RUN_DIAGNOSTIC)

        // Dispose interrompe console e ignora ações posteriores
        controller.onDispose()
        val stateAfterDispose = controller.state.value
        assertFalse(stateAfterDispose.nodes.filterIsInstance<UiNode.LiveConsoleSlot>().single().isRunning)
        controller.onAction(SmokeTestModule.ACTION_TOGGLE_VERBOSE, mapOf("checked" to "true"))
        assertEquals(stateAfterDispose, controller.state.value)
    }

    @Test
    fun smokeScreenSpecRoundTripsThroughJsonSerialization() {
        val host = FakeHostServices(loadResourceStrings(I18N_EN_US_ENTRY), nativeCrypto = true)
        val controller = SmokeTestModule().createScreen(host)
        val spec = controller.state.value

        val encoded = json.encodeToString(ModuleScreenSpec.serializer(), spec)
        val decoded = json.decodeFromString(ModuleScreenSpec.serializer(), encoded)
        assertEquals(spec, decoded)

        val types = Json.parseToJsonElement(encoded).jsonObject["nodes"]!!.jsonArray
            .map { it.jsonObject["type"]!!.jsonPrimitive.content }
            .toSet()
        for (slotType in listOf(
            "virtual_tree_viewer",
            "param_table_editor",
            "media_canvas_card",
            "audit_diff_view",
            "live_console",
        )) {
            assertTrue("Tipo $slotType ausente no JSON serializado", slotType in types)
        }
    }

    @Test
    fun i18nBundlesHaveExactKeyParityAndNoAndroidImports() {
        val pt = loadResourceStrings(I18N_PT_BR_ENTRY)
        val en = loadResourceStrings(I18N_EN_US_ENTRY)
        assertEquals("Chaves de pt-BR.json e en-US.json devem coincidir exatamente", pt.keys, en.keys)
        for (requiredKey in listOf("module.name", "module.description", "smoke.title", "smoke.subtitle")) {
            assertTrue("Chave obrigatória ausente: $requiredKey", requiredKey in pt)
            assertTrue("Valor vazio para $requiredKey em pt-BR", pt.getValue(requiredKey).isNotBlank())
            assertTrue("Valor vazio para $requiredKey em en-US", en.getValue(requiredKey).isNotBlank())
        }

        val sourceRoot = locateMainSourceRoot()
        val forbidden = Regex("^\\s*import\\s+(android|androidx)\\.", RegexOption.MULTILINE)
        val offenders = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { forbidden.containsMatchIn(it.readText()) }
            .map { it.name }
            .toList()
        assertTrue("Imports Android/Compose proibidos em: $offenders", offenders.isEmpty())
    }

    // ------------------------------------------------------------------
    // Verificação do arquivo `.cdk` real gerado por `packageCdk`
    // ------------------------------------------------------------------

    @Test
    fun realPackagedCdkArchiveVerifiesAndRejectsSecurityTamperings() {
        val cdkFile = locateRealSmokeArchive()
        val pubKeyFile = locateTrustedPublicKeyFile()
        assumeTrue(
            "Ignorando verificação física: .cdk ou chave pública real ausente neste ambiente",
            cdkFile != null && cdkFile.isFile && pubKeyFile != null && pubKeyFile.isFile,
        )

        val trustedPublic32 = loadEd25519PublicKey32(pubKeyFile!!)
        val trustedKey = CdkTrustedKey.fromPublicKey(trustedPublic32)
        val trustedKeys = listOf(trustedKey)

        // 0. Arquivo .cdk real verifica integralmente com Ed25519JvmVerifier
        val verified = CdkArchiveVerifier.verifyCdkFile(
            cdkFile = cdkFile!!,
            trustedKeys = trustedKeys,
            hostApiVersion = CELLDROID_MODULE_API_VERSION,
            ed25519Verifier = Ed25519JvmVerifier,
        )
        assertEquals("smoke-diagnostic", verified.manifest.id)
        assertEquals("1.0.0", verified.manifest.version)
        assertEquals(1, verified.manifest.versionCode)
        assertEquals("dev.celldroid.smoke.SmokeTestModule", verified.manifest.entryClass)
        assertTrue("classes.dex não pode estar vazio", verified.dexBytes.size >= 8)
        assertArrayEquals(byteArrayOf(0x64, 0x65, 0x78, 0x0A), verified.dexBytes.copyOfRange(0, 4))
        assertTrue(I18N_PT_BR_ENTRY in verified.i18nFiles)
        assertTrue(I18N_EN_US_ENTRY in verified.i18nFiles)

        val originalEntries = readAllZipEntries(cdkFile)
        assertAllSevenSecurityRejections(
            originalEntries = originalEntries,
            trustedKeys = trustedKeys,
            realArchiveFile = cdkFile,
        )
    }

    // ------------------------------------------------------------------
    // Teste independente em memória (garantido mesmo sem chave .pk8 em CI)
    // ------------------------------------------------------------------

    @Test
    fun inMemorySignedCdkArchiveVerifiesAndRejectsAllSevenTamperings() {
        val keyPair = generateEd25519KeyPair()
        val pub32 = rawEd25519PublicKey(keyPair.public.encoded)
        val trustedKeys = listOf(CdkTrustedKey.fromPublicKey(pub32))

        val ptBytes = loadResourceBytes(I18N_PT_BR_ENTRY)
        val enBytes = loadResourceBytes(I18N_EN_US_ENTRY)
        val fakeDex = byteArrayOf(0x64, 0x65, 0x78, 0x0A, 0x30, 0x33, 0x35, 0x00) + ByteArray(512) { it.toByte() }
        val payloadFiles = linkedMapOf(
            CLASSES_DEX_ENTRY to fakeDex,
            I18N_PT_BR_ENTRY to ptBytes,
            I18N_EN_US_ENTRY to enBytes,
        )
        val manifest = ModuleManifest(
            id = "smoke-diagnostic",
            version = "1.0.0",
            versionCode = 1,
            minApiVersion = 1,
            maxApiVersion = 1,
            entryClass = "dev.celldroid.smoke.SmokeTestModule",
            displayNameKey = "module.name",
            descriptionKey = "module.description",
            iconName = "science",
            supportedExtensions = listOf("cdktest"),
            permissions = emptyList(),
            files = payloadFiles.mapValues { (_, data) -> CdkFileDigest(sha256Hex(data), data.size.toLong()) },
        )
        val manifestBytes = json.encodeToString(ModuleManifest.serializer(), manifest).toByteArray(Charsets.UTF_8)
        val sigBlob = encodeSignatureBlob(computeKeyId(pub32), ed25519Sign(keyPair.private, manifestBytes))
        val entries = buildList<Pair<String, ByteArray?>> {
            add(MANIFEST_ENTRY to manifestBytes)
            add(SIG_ENTRY to sigBlob)
            payloadFiles.forEach { (k, v) -> add(k to v) }
        }
        val validZip = writeZip("inmemory-valid.cdk", entries)

        val verified = CdkArchiveVerifier.verifyCdkFile(
            cdkFile = validZip,
            trustedKeys = trustedKeys,
            hostApiVersion = CELLDROID_MODULE_API_VERSION,
            ed25519Verifier = Ed25519JvmVerifier,
        )
        assertEquals("smoke-diagnostic", verified.manifest.id)
        assertArrayEquals(fakeDex, verified.dexBytes)

        assertAllSevenSecurityRejections(
            originalEntries = entries,
            trustedKeys = trustedKeys,
            realArchiveFile = validZip,
        )
    }

    // ------------------------------------------------------------------
    // Matriz das 7 rejeições obrigatórias de segurança
    // ------------------------------------------------------------------

    private fun assertAllSevenSecurityRejections(
        originalEntries: List<Pair<String, ByteArray?>>,
        trustedKeys: List<CdkTrustedKey>,
        realArchiveFile: File,
    ) {
        // 1. Adulteração de 1 bit em manifest.json
        val tamperedManifestEntries = originalEntries.map { (name, data) ->
            if (name == MANIFEST_ENTRY && data != null) name to flipBit(data, 8 * 10 + 1) else name to data
        }
        assertSecurityRejected(
            file = writeZip("tampered-manifest.cdk", tamperedManifestEntries),
            trustedKeys = trustedKeys,
            expectedFragment = "Assinatura do manifesto inválida",
        )

        // 2. Adulteração de 1 bit em manifest.sig
        val tamperedSigEntries = originalEntries.map { (name, data) ->
            if (name == SIG_ENTRY && data != null) name to flipBit(data, 8 * 40 + 3) else name to data
        }
        assertSecurityRejected(
            file = writeZip("tampered-sig.cdk", tamperedSigEntries),
            trustedKeys = trustedKeys,
            expectedFragment = "Assinatura do manifesto inválida",
        )

        // 3. Adulteração de 1 bit em classes.dex
        val tamperedDexEntries = originalEntries.map { (name, data) ->
            if (name == CLASSES_DEX_ENTRY && data != null) name to flipBit(data, 8 * 8 + 2) else name to data
        }
        assertSecurityRejected(
            file = writeZip("tampered-dex.cdk", tamperedDexEntries),
            trustedKeys = trustedKeys,
            expectedFragment = "SHA-256 divergente em classes.dex",
        )

        // 4. ZIP híbrido com arquivo extra não declarado no manifesto
        val extraFileEntries = originalEntries + ("undeclared-extra.bin" to byteArrayOf(0x13, 0x37, 0x42))
        assertSecurityRejected(
            file = writeZip("hybrid-extra.cdk", extraFileEntries),
            trustedKeys = trustedKeys,
            expectedFragment = "não declarado",
        )

        // 5. ZIP com entrada duplicada (classes.dey -> classes.dex no cabeçalho local e central)
        val dexBytes = originalEntries.first { it.first == CLASSES_DEX_ENTRY }.second!!
        val dupZip = writeZip("duplicate-entry.cdk", originalEntries + ("classes.dey" to dexBytes))
        val dupBytes = dupZip.readBytes()
        val marker = "classes.dey".toByteArray(Charsets.UTF_8)
        val replacement = CLASSES_DEX_ENTRY.toByteArray(Charsets.UTF_8)
        var replacedCount = 0
        var idx = 0
        while (idx <= dupBytes.size - marker.size) {
            if (dupBytes.copyOfRange(idx, idx + marker.size).contentEquals(marker)) {
                replacement.copyInto(dupBytes, idx)
                replacedCount++
                idx += marker.size
            } else {
                idx++
            }
        }
        assertEquals("Esperava 2 ocorrências de classes.dey (local + central)", 2, replacedCount)
        dupZip.writeBytes(dupBytes)
        assertSecurityRejected(
            file = dupZip,
            trustedKeys = trustedKeys,
            expectedFragment = "Entrada duplicada",
        )

        // 6. Path traversal (../evil.txt)
        val traversalEntries = originalEntries + ("../evil.txt" to "escape".toByteArray(Charsets.UTF_8))
        assertSecurityRejected(
            file = writeZip("path-traversal.cdk", traversalEntries),
            trustedKeys = trustedKeys,
            expectedFragment = "Caminho de entrada inválido",
        )

        // 7a. minApiVersion incompatível verificado com hostApiVersion = 0 no arquivo real
        assertSecurityRejected(
            file = realArchiveFile,
            trustedKeys = trustedKeys,
            expectedFragment = "incompatível",
            hostApiVersion = 0,
        )

        // 7b. minApiVersion = 99 re-assinado com chave de teste e verificado contra host API v1
        val manifestBytes = originalEntries.first { it.first == MANIFEST_ENTRY }.second!!
        val parsedManifest = json.decodeFromString(ModuleManifest.serializer(), manifestBytes.toString(Charsets.UTF_8))
        val futureManifest = parsedManifest.copy(minApiVersion = 99, maxApiVersion = 99)
        val futureManifestBytes = json.encodeToString(ModuleManifest.serializer(), futureManifest).toByteArray(Charsets.UTF_8)
        val testKeyPair = generateEd25519KeyPair()
        val testPub32 = rawEd25519PublicKey(testKeyPair.public.encoded)
        val futureSig = encodeSignatureBlob(computeKeyId(testPub32), ed25519Sign(testKeyPair.private, futureManifestBytes))
        val futureEntries = originalEntries.map { (name, data) ->
            when (name) {
                MANIFEST_ENTRY -> name to futureManifestBytes
                SIG_ENTRY -> name to futureSig
                else -> name to data
            }
        }
        assertSecurityRejected(
            file = writeZip("incompatible-api.cdk", futureEntries),
            trustedKeys = listOf(CdkTrustedKey.fromPublicKey(testPub32)),
            expectedFragment = "incompatível",
            hostApiVersion = CELLDROID_MODULE_API_VERSION,
        )
    }

    // ------------------------------------------------------------------
    // Utilitários de teste
    // ------------------------------------------------------------------

    private fun assertSecurityRejected(
        file: File,
        trustedKeys: List<CdkTrustedKey>,
        expectedFragment: String,
        hostApiVersion: Int = CELLDROID_MODULE_API_VERSION,
    ) {
        try {
            CdkArchiveVerifier.verifyCdkFile(
                cdkFile = file,
                trustedKeys = trustedKeys,
                hostApiVersion = hostApiVersion,
                ed25519Verifier = Ed25519JvmVerifier,
            )
            fail("Esperava CdkSecurityException contendo '$expectedFragment' para ${file.name}")
        } catch (e: CdkSecurityException) {
            val msg = e.message.orEmpty()
            assertTrue("Mensagem inesperada para ${file.name}: $msg", msg.contains(expectedFragment, ignoreCase = true))
        }
    }

    private fun locateRealSmokeArchive(): File? {
        val candidates = buildList {
            System.getProperty("cdk.smoke.archive")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File("build/cdk/dist/smoke-diagnostic-1.0.0.cdk"))
            add(File("cdk-smoke-module/build/cdk/dist/smoke-diagnostic-1.0.0.cdk"))
        }
        return candidates.firstOrNull { it.isFile }
    }

    private fun locateTrustedPublicKeyFile(): File? {
        val candidates = buildList {
            System.getProperty("cdk.trusted.pubkey")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File(System.getProperty("user.home"), ".local/share/celldroidkit/signing/cdk_ed25519.pub"))
        }
        return candidates.firstOrNull { it.isFile }
    }

    private fun locateMainSourceRoot(): File {
        val userDir = File(System.getProperty("user.dir"))
        return listOf(
            File(userDir, "src/main/kotlin"),
            File(userDir, "cdk-smoke-module/src/main/kotlin"),
        ).firstOrNull { it.isDirectory }
            ?: error("Diretório src/main/kotlin de cdk-smoke-module não encontrado a partir de $userDir")
    }

    private fun loadEd25519PublicKey32(file: File): ByteArray {
        val rawBytes = file.readBytes()
        if (rawBytes.size == 32) return rawBytes
        if (rawBytes.size == 44 && rawBytes.copyOfRange(0, 12).contentEquals(ED25519_SPKI_PREFIX)) {
            return rawBytes.copyOfRange(12, 44)
        }
        val text = rawBytes.toString(Charsets.UTF_8).trim()
        if (text.length == 64 && text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return ByteArray(32) { i -> text.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        }
        val b64 = text.lines()
            .filterNot { it.startsWith("-----") }
            .joinToString("")
            .trim()
        val der = Base64.getDecoder().decode(b64)
        require(der.size == 44 && der.copyOfRange(0, 12).contentEquals(ED25519_SPKI_PREFIX)) {
            "Formato de chave pública Ed25519 não reconhecido em ${file.absolutePath}"
        }
        return der.copyOfRange(12, 44)
    }

    private fun readAllZipEntries(file: File): List<Pair<String, ByteArray?>> {
        val result = mutableListOf<Pair<String, ByteArray?>>()
        ZipInputStream(file.inputStream().buffered(), Charsets.UTF_8).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val data = if (entry.isDirectory) null else zip.readBytes()
                result += entry.name to data
                zip.closeEntry()
            }
        }
        return result
    }

    private fun writeZip(prefix: String, entries: List<Pair<String, ByteArray?>>): File {
        val file = tmp.newFile("${System.nanoTime()}-$prefix")
        ZipOutputStream(FileOutputStream(file), Charsets.UTF_8).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                if (data != null) zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun loadResourceBytes(path: String): ByteArray =
        requireNotNull(javaClass.classLoader.getResourceAsStream(path)) {
            "Recurso não encontrado no classpath: $path"
        }.use { it.readBytes() }

    private fun loadResourceStrings(path: String): Map<String, String> {
        val raw = loadResourceBytes(path).toString(Charsets.UTF_8)
        val obj = Json.parseToJsonElement(raw).jsonObject
        return obj.mapValues { (_, v) -> v.jsonPrimitive.content }
    }

    private fun generateEd25519KeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("Ed25519")
        generator.initialize(NamedParameterSpec.ED25519)
        return generator.generateKeyPair()
    }

    private fun rawEd25519PublicKey(spkiEncoded: ByteArray): ByteArray =
        spkiEncoded.copyOfRange(spkiEncoded.size - 32, spkiEncoded.size)

    private fun ed25519Sign(privateKey: PrivateKey, message: ByteArray): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(privateKey)
            update(message)
            sign()
        }

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }

    private fun flipBit(data: ByteArray, bit: Int): ByteArray =
        data.copyOf().also { it[bit / 8] = (it[bit / 8].toInt() xor (1 shl (bit % 8))).toByte() }

    // ------------------------------------------------------------------
    // Fake HostServices em memória
    // ------------------------------------------------------------------

    private class FakeHostServices(
        private val bundle: Map<String, String>,
        nativeCrypto: Boolean,
    ) : HostServices {
        val stringsQueried = mutableSetOf<String>()
        var sha256Calls = 0
        var encodeBase64Calls = 0
        val prefsReadKeys = mutableSetOf<String>()

        private val stringPrefs = mutableMapOf<String, String>()
        private val boolPrefs = mutableMapOf<String, Boolean>()

        override val localeTag: StateFlow<String> = MutableStateFlow("pt-BR")

        override val strings: HostStringProvider = object : HostStringProvider {
            override fun get(key: String, vararg args: Any): String {
                stringsQueried.add(key)
                val template = bundle[key] ?: return key
                return if (args.isEmpty()) template else String.format(Locale.US, template, *args)
            }

            override fun has(key: String): Boolean = key in bundle
        }

        override val crypto: HostCryptoService = object : HostCryptoService {
            override val isNativeActive: Boolean = nativeCrypto
            override fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
            override fun sha256(data: ByteArray): ByteArray {
                sha256Calls++
                return MessageDigest.getInstance("SHA-256").digest(data)
            }

            override fun aes128Cmac(key16: ByteArray, data: ByteArray): ByteArray = ByteArray(16)
            override fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean =
                Ed25519JvmVerifier.verify(publicKey32, message, signature64)
        }

        override val storage: HostStorageService = object : HostStorageService {
            override val defaultOutputDir: String = "/tmp/celldroid-smoke"
            override fun resolveDisplayName(uriOrPath: String): String = uriOrPath.substringAfterLast('/')
            override fun readBytes(uriOrPath: String, maxBytes: Int): ByteArray = ByteArray(0)
            override fun readText(uriOrPath: String, maxBytes: Int): String = ""
            override fun isWritableDir(path: String): Boolean = true
        }

        override val tasks: HostTaskService = object : HostTaskService {
            override val activeTaskSummary: StateFlow<String?> = MutableStateFlow(null)
            override suspend fun <T> runProgressTask(
                title: String,
                detail: String,
                block: suspend (onProgress: (Float?, String) -> Unit) -> T,
            ): T = block { _, _ -> }
        }

        override val media: HostMediaService = object : HostMediaService {
            override fun inspectPngDimensions(bytes: ByteArray): Pair<Int, Int>? {
                if (bytes.size < 24) return null
                val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
                if (!bytes.copyOfRange(0, 8).contentEquals(sig)) return null
                val w = ((bytes[16].toInt() and 0xFF) shl 24) or
                    ((bytes[17].toInt() and 0xFF) shl 16) or
                    ((bytes[18].toInt() and 0xFF) shl 8) or
                    (bytes[19].toInt() and 0xFF)
                val h = ((bytes[20].toInt() and 0xFF) shl 24) or
                    ((bytes[21].toInt() and 0xFF) shl 16) or
                    ((bytes[22].toInt() and 0xFF) shl 8) or
                    (bytes[23].toInt() and 0xFF)
                return w to h
            }

            override fun encodeBase64(bytes: ByteArray): String {
                encodeBase64Calls++
                return Base64.getEncoder().encodeToString(bytes)
            }

            override fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)
        }

        override val network: HostNetworkService = object : HostNetworkService {
            override suspend fun httpGet(
                url: String,
                headers: Map<String, String>,
                maxBytes: Int,
            ): Pair<Int, ByteArray> = 200 to ByteArray(0)

            override fun localLanAddresses(): List<String> = listOf("127.0.0.1")
        }

        override val preferences: HostPreferencesService = object : HostPreferencesService {
            override fun getString(key: String, defaultValue: String): String {
                prefsReadKeys.add(key)
                return stringPrefs[key] ?: defaultValue
            }

            override fun putString(key: String, value: String) {
                stringPrefs[key] = value
            }

            override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
                prefsReadKeys.add(key)
                return boolPrefs[key] ?: defaultValue
            }

            override fun putBoolean(key: String, value: Boolean) {
                boolPrefs[key] = value
            }
        }
    }

    companion object {
        private val ED25519_SPKI_PREFIX = byteArrayOf(
            0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65,
            0x70, 0x03, 0x21, 0x00,
        )
    }
}
