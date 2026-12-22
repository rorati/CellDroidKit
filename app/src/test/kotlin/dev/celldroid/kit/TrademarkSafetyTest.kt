package dev.celldroid.kit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class TrademarkSafetyTest {
    // O sublinhado também delimita termos em nomes de chaves e caminhos.
    // Siglas autorizadas na Seção 5.9: PS1, PS2, PS3, PSP.
    private val forbiddenTrademarkRegex = Regex(
        """(?<![A-Za-z0-9])(sony|playstation|ps[45x]|psn|psvita|vita|dualshock|sixaxis)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    @Test
    fun optionalModuleLabelsAreLocalizedAndBrandSafe() {
        val modules = listOf("trophy-tools", "downloads-updates", "files-pkg-server", "backup-center", "theme-editor")
        for (id in modules) {
            val dir = ProjectSources.root.resolve("cdk-$id/src/main/resources/i18n")
            val labels = listOf("pt-BR", "en-US", "es").map { tag ->
                val file = dir.resolve("$tag.json").let {
                    if (tag == "es" && !it.isFile) dir.resolve("es-ES.json") else it
                }
                val obj = kotlinx.serialization.json.Json.parseToJsonElement(file.readText()) as kotlinx.serialization.json.JsonObject
                assertTrue("$id $tag", obj.isNotEmpty())
                obj.forEach { (key, value) ->
                    val text = (value as kotlinx.serialization.json.JsonPrimitive).content
                    assertTrue("$id $tag $key", text.isNotBlank())
                    assertFalse("$id $tag $key", forbiddenTrademarkRegex.containsMatchIn(text))
                }
                obj.keys
            }
            assertEquals(id, labels[0], labels[1])
            assertEquals(id, labels[0], labels[2])
        }
    }

    private val backend = setOf(
        "core-pkg", "core-runtime", "iso-kit", "pkg-kit", "plugin-kit", "native-crypto", "cdk-smoke-module",
    )

    private val pkgStudioPlatformStringKeys = setOf(
        "pkg_type_platform_c3_game",
        "pkg_type_platform_c3_update",
        "pkg_type_platform_c3_dlc",
        "pkg_type_platform_c2",
        "pkg_type_platform_c1",
        "pkg_type_platform_p_game",
        "pkg_type_platform_p_minis",
        "pkg_type_platform_p_remaster",
        "pkg_platform_chip_c3",
        "pkg_platform_chip_c2",
        "pkg_platform_chip_c1",
        "pkg_platform_chip_p",
        "pkg_platform_chip_unknown",
    )
    private val isoToolsPlatformStringKeys = setOf(
        "iso_platform_chip_c3",
        "iso_platform_chip_c2",
        "iso_platform_chip_c1",
        "iso_platform_chip_p",
        "iso_platform_chip_unknown",
        "iso_ftp_folder_c3",
        "iso_ftp_folder_c2",
        "iso_ftp_folder_c1",
        "iso_ftp_folder_p",
    )
    private val allPlatformStringKeys = pkgStudioPlatformStringKeys + isoToolsPlatformStringKeys
    private val stringKeyAttrRegex = Regex("""name="([A-Za-z0-9_]+)"""")

    // Somente identificadores de formato. Nunca autorizar a linha inteira ou um texto explicativo.
    private val systemKeys = setOf("PS3_SYSTEM_VER", "PSP_SYSTEM_VER")
    private val discPaths = mapOf(
        "DISC_ROOT_DIR" to "PS3_GAME",
        "DISC_SFO_PATH" to "PS3_GAME/PARAM.SFO",
        "DISC_ICON_PATH" to "PS3_GAME/ICON0.PNG",
        "DISC_PIC1_PATH" to "PS3_GAME/PIC1.PNG",
        "DISC_EBOOT_PATH" to "PS3_GAME/USRDIR/EBOOT.BIN",
        "DISC_SFB_PATH" to "PS3_DISC.SFB",
    )

    private fun isProtocolLiteral(file: String, value: String, before: String, after: String): Boolean {
        return when (file) {
            "SfoTemplateFactory.kt" -> value in systemKeys && before.endsWith("SfoEntry.string(")
            "Sfo.kt" -> value in systemKeys &&
                (before.endsWith("getString(") || (before.isBlank() && after.startsWith(" to ")))
            "SfoXml.kt" -> value in systemKeys && before.endsWith("key == ")
            "PkgCompatibilityAuditor.kt" -> value in systemKeys && before.endsWith("sfo?.getString(")
            "IsoExtractorAndMaintenance.kt" -> value in systemKeys && before.trim() == "private const val TARGET_SFO_KEY ="
            "IsoFormatModels.kt" -> discPaths.any { (name, path) ->
                value == path && before.trim() == "internal const val $name ="
            }
            "TitleUpdateChecker.kt" -> when (value) {
                "ps3_system_ver" -> before.endsWith("pkgEl.getAttribute(")
                "playstation" -> before.trim() == "private const val UPDATE_HOST_PREFIX = \"https://a0.ww.np.dl.\" +" &&
                    after.trim() == "+ \".net/tpl/np\""
                else -> false
            }
            "ConsoleWebmanClient.kt" -> mapOf(
                "PING_ENDPOINT" to "/cpursx_ps3",
                "STATUS_ENDPOINT" to "/cpursx.ps3",
                "XREGISTRY_NICKNAME_ENDPOINT" to "/xmb.ps3\$xregistry(/setting/system/nickname)",
                "ADMIN_ENABLE_PREFIX" to "/admin.ps3?enable&pwd=",
                "POPUP_PREFIX" to "/popup.ps3?",
            ).any { (name, expected) ->
                value == expected && before.trim() == "private const val $name ="
            } || (value == """href="/cpursx\.ps3\?mode"[^>]*>(.*?)</a>""") ||
                (value == """href="/setup\.ps3">([^<]*)<br>""")
            else -> false
        }
    }

    @Test
    fun protocolExceptionsCannotBeUsedAsMessages() {
        assertTrue(isProtocolLiteral("SfoTemplateFactory.kt", "PS3_SYSTEM_VER", "SfoEntry.string(", ","))
        assertFalse(isProtocolLiteral("SfoTemplateFactory.kt", "PS3_SYSTEM_VER", "error(", ")"))
        assertFalse(isProtocolLiteral("IsoFormatModels.kt", "PS3_GAME", "val title = ", ""))
        assertFalse(isProtocolLiteral("TitleUpdateChecker.kt", "playstation", "throw Exception(", ")"))
        assertTrue(forbiddenTrademarkRegex.containsMatchIn("Código PS4_GAME inválido"))
        assertTrue(forbiddenTrademarkRegex.containsMatchIn("PlayStation"))
        assertFalse(forbiddenTrademarkRegex.containsMatchIn("PS3"))
        assertFalse(forbiddenTrademarkRegex.containsMatchIn("PS2"))
        assertFalse(forbiddenTrademarkRegex.containsMatchIn("PS1"))
        assertFalse(forbiddenTrademarkRegex.containsMatchIn("PSP"))
    }

    @Test
    fun uiAndResourcesContainNoForbiddenTrademarks() {
        val violations = mutableListOf<String>()
        val audited = mutableSetOf<String>()
        fun checkText(file: File, text: String, line: Int) {
            val match = forbiddenTrademarkRegex.find(text) ?: return
            violations += "$file:$line: " + match.value
        }

        for (module in ProjectSources.modules) {
            // Inclui variantes e recursos de módulos Kotlin sem pasta res.
            module.walkTopDown().onEnter { it.name !in setOf("build", ".gradle", ".git") }.filter { file ->
                file.isFile && ((file.name == "strings.xml" && file.parentFile?.name?.startsWith("values") == true) ||
                    (file.extension == "json" && "/resources/i18n/" in file.invariantSeparatorsPath))
            }.forEach { file ->
                file.readLines().forEachIndexed { i, line ->
                    checkText(file, line, i + 1)
                }
            }

            for (file in ProjectSources.kotlinFiles(module)) {
                audited += file.name
                val source = file.readText()
                // Inclui o app inteiro (ui, model, data, bench, storage, media, integration,
                // service e module) e todo o module-api, sem exceções de protocolo.
                if (module.name !in backend) {
                    source.lineSequence().forEachIndexed { i, line ->
                        if (!line.trimStart().startsWith("//") && !line.trimStart().startsWith('*')) {
                            checkText(file, line, i + 1)
                        }
                    }
                }
                // No backend, identificadores como GPKG_KEY_PSP e enums não são texto.
                // Abrange mensagens, títulos, subtítulos e exceções, inclusive multilinha.
                for (literal in KotlinStrings.literals(source)) {
                    val value = KotlinStrings.decode(literal.value)
                    if (!forbiddenTrademarkRegex.containsMatchIn(value)) continue
                    val start = literal.range.first
                    val before = source.substring(source.lastIndexOf('\n', start) + 1, start)
                    val after = source.substring(literal.range.last + 1).substringBefore('\n')
                    if (module.name in backend && isProtocolLiteral(file.name, value, before, after)) continue
                    checkText(file, value, 1 + source.take(start).count { it == '\n' })
                }
            }
        }

        val requiredFiles = setOf(
            "PackageActions.kt", "PkgDiffSheet.kt", "InspectorScreen.kt", "PkgStudioNavGraph.kt",
            "PkgStudioHostScreen.kt", "PkgModifyScreen.kt", "PkgStudioController.kt", "PackerScreen.kt", "PkgMergeSheet.kt",
            "SfoEditorScreen.kt", "Fat32Screen.kt",
            "IsoToolsController.kt", "IsoToolsHostScreen.kt", "IsoOpenTabScreen.kt", "IsoCreateTabScreen.kt",
            "IsoConvertTabScreen.kt", "IsoSplitTabScreen.kt", "IsoDiffAndAuditSheets.kt",
            "SafStorageSupport.kt", "PackageMediaGenerator.kt", "SfoTemplateFactory.kt", "PkgSigning.kt",
            "TitleUpdateChecker.kt", "IsoInspector.kt", "LibraryScanner.kt",
        )
        assertTrue("Arquivos ausentes da auditoria: " + (requiredFiles - audited), audited.containsAll(requiredFiles))
        assertTrue("Marcas proibidas:\n" + violations.joinToString("\n"), violations.isEmpty())
    }

    @Test
    fun localizedResourcesHaveTheSameKeysAndPlaceholders() {
        val res = ProjectSources.root.resolve("app/src/main/res")
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val placeholder = Regex("""%\d+\$[-+0-9.]*[a-zA-Z]""")
        fun read(folder: String): Map<String, List<String>> {
            val strings = parser.parse(res.resolve("$folder/strings.xml")).getElementsByTagName("string")
            val formats = mutableMapOf<String, List<String>>()
            for (index in 0 until strings.length) {
                val node = strings.item(index)
                val key = node.attributes.getNamedItem("name").nodeValue
                assertFalse("Chave duplicada: $key", key in formats)
                if (key == "app_name") assertEquals("CellDroidKit", node.textContent)
                assertFalse(key, forbiddenTrademarkRegex.containsMatchIn(node.textContent))
                formats[key] = placeholder.findAll(node.textContent).map { it.value }.sorted().toList()
            }
            assertTrue("app_name" in formats)
            assertTrue("Chaves de plataforma do PKG Studio ausentes", pkgStudioPlatformStringKeys.all { it in formats })
            assertTrue("Chaves de plataforma do ISO Tools ausentes", isoToolsPlatformStringKeys.all { it in formats })
            return formats
        }
        assertEquals(read("values"), read("values-pt-rBR"))
        assertEquals(read("values"), read("values-es"))
        val mainKeys = read("values").keys
        val saveToolsRes = ProjectSources.root.resolve("app/src/withSaveTools/res")
        if (saveToolsRes.isDirectory) {
            fun readSaveTools(folder: String): Map<String, List<String>> {
                val xml = saveToolsRes.resolve("$folder/strings.xml")
                if (!xml.isFile) return emptyMap()
                val strings = parser.parse(xml).getElementsByTagName("string")
                val formats = mutableMapOf<String, List<String>>()
                for (index in 0 until strings.length) {
                    val node = strings.item(index)
                    val key = node.attributes.getNamedItem("name").nodeValue
                    assertFalse("Chave duplicada em withSaveTools/$folder: $key", key in formats)
                    assertFalse("Chave duplicada entre main e withSaveTools: $key", key in mainKeys)
                    assertFalse("Marca proibida em withSaveTools/$folder:$key", forbiddenTrademarkRegex.containsMatchIn(node.textContent))
                    formats[key] = placeholder.findAll(node.textContent).map { it.value }.sorted().toList()
                }
                return formats
            }
            val saveEn = readSaveTools("values")
            assertEquals(saveEn, readSaveTools("values-pt-rBR"))
            assertEquals(saveEn, readSaveTools("values-es"))
        }
        val locales = parser.parse(res.resolve("xml/locales_config.xml")).getElementsByTagName("locale")
        val tags = (0 until locales.length).map { locales.item(it).attributes.getNamedItem("android:name").nodeValue }
        assertEquals(setOf("en", "pt-BR", "es"), tags.toSet())
    }

    @Test
    fun pkgStudioTrademarkExceptionIsStrictlyScoped() {
        val appModule = ProjectSources.modules.first { it.name == "app" }
        val pkgKeyRefRegex = Regex("""R\.string\.(pkg_type_platform_[a-z0-9_]+|pkg_platform_chip_[a-z0-9_]+)""")
        val pkgHelperCallRegex = Regex("""\b(pkgTypeLabelRes|pkgPlatformChipLabelRes)\b""")
        val allowedPkgHelperFiles = setOf("LocalizedLabels.kt", "InspectorScreen.kt")
        val isoKeyRefRegex = Regex("""R\.string\.(iso_platform_chip_[a-z0-9_]+|iso_ftp_folder_c[123]|iso_ftp_folder_p)""")
        val isoHelperCallRegex = Regex(
            """\b(isoPlatformChipLabelRes|inferIsoPlatformChipLabelRes|classicImageKindLabelRes|isoFtpFolderLabelRes)\b""",
        )
        for (file in ProjectSources.kotlinFiles(appModule)) {
            val content = file.readText()
            if (pkgKeyRefRegex.containsMatchIn(content) || isoKeyRefRegex.containsMatchIn(content)) {
                assertEquals("Uso fora de LocalizedLabels.kt: ${file.name}", "LocalizedLabels.kt", file.name)
            }
            if (pkgHelperCallRegex.containsMatchIn(content)) {
                assertTrue("Plataforma exibida fora do PKG Studio em ${file.name}", file.name in allowedPkgHelperFiles)
            }
            if (isoHelperCallRegex.containsMatchIn(content)) {
                val allowedInIsoTools = file.name == "LocalizedLabels.kt" ||
                    "/ui/screens/isotools/" in file.invariantSeparatorsPath
                assertTrue("Plataforma exibida fora do ISO Tools em ${file.name}", allowedInIsoTools)
            }
        }
    }

    @Test
    fun noForbiddenEmbutidoAndNoIsoInPkgStudioUi() {
        val appDir = ProjectSources.modules.first { it.name == "app" }
        val res = appDir.resolve("src/main/res")
        val embutidoRegex = Regex("""embutid[oa]s?|incrustad[oa]s?|embebid[oa]s?""", RegexOption.IGNORE_CASE)
        val isoWordRegex = Regex("""(?<![A-Za-z0-9_])\.?iso(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        for (folder in listOf("values", "values-pt-rBR", "values-es")) {
            val strings = parser.parse(res.resolve("$folder/strings.xml")).getElementsByTagName("string")
            for (i in 0 until strings.length) {
                val node = strings.item(i)
                val key = node.attributes.getNamedItem("name").nodeValue
                val text = node.textContent
                assertFalse("Palavra proibida em $folder:$key", embutidoRegex.containsMatchIn(key) || embutidoRegex.containsMatchIn(text))
                val allowedIsoKeyPrefix = key.startsWith("iso_") ||
                    key.startsWith("hub_iso_tools_") ||
                    key.startsWith("pick_iso_") ||
                    key.startsWith("pick_disc_")
                if (!allowedIsoKeyPrefix) {
                    assertFalse("ISO não deve aparecer fora das chaves do ISO Tools ($folder:$key)", isoWordRegex.containsMatchIn(text))
                }
            }
        }
        appDir.resolve("src/main/AndroidManifest.xml").readLines().forEachIndexed { idx, line ->
            if (!line.contains("android:pathPattern")) {
                assertFalse("Manifest não deve mencionar ISO fora de pathPattern (linha ${idx + 1})", isoWordRegex.containsMatchIn(line))
            }
        }
        val navGraphText = appDir.resolve("src/main/kotlin/dev/celldroid/kit/ui/navigation/PkgStudioNavGraph.kt").readText()
        assertTrue(
            "PkgStudioNavGraph deve rotear extensões do ISO Tools para ROUTE_ISO_TOOLS",
            navGraphText.contains("container.isoToolsController.canHandleExternalExtension(ext, displayName)") &&
                navGraphText.contains("navigateSingleTop(ROUTE_ISO_TOOLS)"),
        )

        val pkgStudioUiDirs = listOf("pkgstudio", "inspector", "packer", "sfo", "fat32")
        for (sub in pkgStudioUiDirs) {
            val dir = appDir.resolve("src/main/kotlin/dev/celldroid/kit/ui/screens/$sub")
            if (!dir.isDirectory) continue
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                val txt = file.readText()
                assertFalse("Termo proibido em ${file.name}", embutidoRegex.containsMatchIn(txt))
                assertFalse("Menção a ISO na UI do PKG Studio em ${file.name}", isoWordRegex.containsMatchIn(txt))
            }
        }

        val isoToolsDir = appDir.resolve("src/main/kotlin/dev/celldroid/kit/ui/screens/isotools")
        assertTrue("Diretório isotools ausente", isoToolsDir.isDirectory)
        isoToolsDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            assertFalse("Termo proibido em ${file.name}", embutidoRegex.containsMatchIn(file.readText()))
        }

        val saveToolsRes = appDir.resolve("src/withSaveTools/res")
        if (saveToolsRes.isDirectory) {
            for (folder in listOf("values", "values-pt-rBR", "values-es")) {
                val xml = saveToolsRes.resolve("$folder/strings.xml")
                if (!xml.isFile) continue
                val strings = parser.parse(xml).getElementsByTagName("string")
                for (i in 0 until strings.length) {
                    val node = strings.item(i)
                    val key = node.attributes.getNamedItem("name").nodeValue
                    val text = node.textContent
                    assertFalse("Palavra proibida em withSaveTools/$folder:$key", embutidoRegex.containsMatchIn(key) || embutidoRegex.containsMatchIn(text))
                    assertFalse("ISO não deve aparecer no Save Tools (withSaveTools/$folder:$key)", isoWordRegex.containsMatchIn(text))
                    assertFalse("UserKeyVault não deve aparecer na UI (withSaveTools/$folder:$key)", text.contains("UserKeyVault", ignoreCase = true))
                }
            }
        }
        val saveToolsUiDir = appDir.resolve("src/withSaveTools/kotlin")
        if (saveToolsUiDir.isDirectory) {
            saveToolsUiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                assertFalse("Termo proibido em ${file.name}", embutidoRegex.containsMatchIn(file.readText()))
            }
        }
    }
}
