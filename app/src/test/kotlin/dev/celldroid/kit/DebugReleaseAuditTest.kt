package dev.celldroid.kit

import dev.celldroid.build.CdkReleasePubKeyValidator
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Guards ensuring developer/debug diagnostics stay hidden when `BuildConfig.DEBUG == false`. */
class DebugReleaseAuditTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val root = ProjectSources.root
    private val appMain = root.resolve("app/src/main/kotlin/dev/celldroid/kit")

    private val githubTokenRegex = GithubTokenDetector.tokenRegex

    @Test
    fun performanceAndAboutAndHostScreensGateTechnicalDetailsBehindBuildConfigDebug() {
        val performance = appMain.resolve("ui/screens/performance/PerformanceScreen.kt").readText()
        assertTrue(
            "activeExecutionProfile summary must be gated by BuildConfig.DEBUG",
            performance.contains("if (BuildConfig.DEBUG && activeExecutionProfile != null)"),
        )
        assertTrue(
            "engine label in PerformanceScreen must be gated by BuildConfig.DEBUG",
            performance.contains("if (BuildConfig.DEBUG) {\n                                stringResource(R.string.settings_engine, engineLabel)"),
        )

        val pkgStudioHost = appMain.resolve("ui/screens/pkgstudio/PkgStudioHostScreen.kt").readText()
        assertTrue(
            "nativeThreads suffix in PkgStudioHostScreen subtitle must be gated by BuildConfig.DEBUG",
            pkgStudioHost.contains("if (BuildConfig.DEBUG) {\n                            \"\${stringResource(preferences.performancePolicy.labelRes)} · \${preferences.nativeThreads}t\""),
        )

        val isoToolsHost = appMain.resolve("ui/screens/isotools/IsoToolsHostScreen.kt").readText()
        assertTrue(
            "nativeThreads suffix in IsoToolsHostScreen subtitle must be gated by BuildConfig.DEBUG",
            isoToolsHost.contains("if (BuildConfig.DEBUG) {\n                                \"\${stringResource(preferences.performancePolicy.labelRes)} · \${preferences.nativeThreads}t\""),
        )

        val saveToolsHostFile = ProjectSources.root.resolve(
            "app/src/withSaveTools/kotlin/dev/celldroid/kit/ui/screens/savetools/SaveToolsHostScreen.kt",
        )
        if (saveToolsHostFile.isFile) {
            val saveToolsHost = saveToolsHostFile.readText()
            assertTrue(
                "nativeThreads suffix in SaveToolsHostScreen subtitle must be gated by BuildConfig.DEBUG",
                saveToolsHost.contains("if (BuildConfig.DEBUG) {\n                                    \"\${stringResource(preferences.performancePolicy.labelRes)} · \${preferences.nativeThreads}t\""),
            )
        }

        val about = appMain.resolve("ui/screens/settings/AboutScreen.kt").readText()
        assertTrue(
            "Diagnostics copy tile in AboutScreen must be gated by BuildConfig.DEBUG",
            about.contains("if (BuildConfig.DEBUG) {\n                        AboutLinkTile(\n                            icon = Icons.Rounded.ContentCopy"),
        )
        assertTrue(
            "7-tap build details dialog in AboutScreen must be gated by BuildConfig.DEBUG",
            about.contains("if (BuildConfig.DEBUG) {\n        CellDroidAnimatedDialog("),
        )

        val hub = appMain.resolve("ui/screens/hub/HubHomeScreen.kt").readText()
        assertTrue(
            "Debug subtitle in HubHomeScreen must be gated by BuildConfig.DEBUG",
            hub.contains("if (BuildConfig.DEBUG) {\n                            stringResource(R.string.hub_hero_subtitle_debug, debugEngineLabel)"),
        )
    }

    private fun verifyCatalogSourceSetLayout(
        standardFactoryFile: File,
        optionalDebugFactoryFile: File,
        gradleKts: String,
    ) {
        assertTrue("standardCatalog CatalogFactory.kt deve existir", standardFactoryFile.isFile)
        val standardFactory = standardFactoryFile.readText()
        assertTrue(
            "standardCatalog deve persistir catálogo durável em noBackupFilesDir",
            standardFactory.contains("context.noBackupFilesDir"),
        )
        assertFalse(
            "standardCatalog não pode referenciar qa-catalog",
            standardFactory.contains("qa-catalog"),
        )
        assertFalse(
            "standardCatalog não pode ler token privado",
            standardFactory.contains("readCatalogToken") || standardFactory.contains("KEY_CATALOG_TOKEN"),
        )
        assertFalse(
            "standardCatalog não pode conter tokens do GitHub",
            githubTokenRegex.containsMatchIn(standardFactory),
        )

        // src/debug/kotlin/dev/celldroid/kit/module/CatalogFactory.kt é gitignored: inspeciona somente se existir localmente.
        if (optionalDebugFactoryFile.isFile) {
            val debugFactory = optionalDebugFactoryFile.readText()
            assertTrue(
                "debug CatalogFactory.kt deve declarar object CatalogFactory em dev.celldroid.kit.module",
                debugFactory.contains("package dev.celldroid.kit.module") &&
                    debugFactory.contains("object CatalogFactory"),
            )
            assertFalse(
                "debug CatalogFactory.kt nunca pode conter token do GitHub fixo",
                githubTokenRegex.containsMatchIn(debugFactory),
            )
        }

        // Em checkouts limpos (sem src/debug/.../CatalogFactory.kt), o Gradle deve usar src/standardCatalog/kotlin como fallback.
        val debugFallbackRegex = Regex(
            """if\s*\(\s*!file\(\s*"src/debug/kotlin/dev/celldroid/kit/module/CatalogFactory\.kt"\s*\)\.isFile\s*\)\s*\{\s*getByName\(\s*"debug"\s*\)\.kotlin\.srcDir\(\s*"src/standardCatalog/kotlin"\s*\)\s*\}""",
        )
        assertTrue(
            "app/build.gradle.kts deve fazer fallback de debug para src/standardCatalog/kotlin quando CatalogFactory debug estiver ausente",
            debugFallbackRegex.containsMatchIn(gradleKts),
        )
    }

    @Test
    fun catalogSourceSetSeparationAndReleaseTokenGuardsStayIntact() {
        val standardFactoryFile = root.resolve(
            "app/src/standardCatalog/kotlin/dev/celldroid/kit/module/CatalogFactory.kt",
        )
        val debugFactoryFile = root.resolve(
            "app/src/debug/kotlin/dev/celldroid/kit/module/CatalogFactory.kt",
        )
        val gradleKts = root.resolve("app/build.gradle.kts").readText()

        verifyCatalogSourceSetLayout(
            standardFactoryFile = standardFactoryFile,
            optionalDebugFactoryFile = debugFactoryFile,
            gradleKts = gradleKts,
        )
        // Simula checkout limpo onde o arquivo gitignored de debug não existe.
        verifyCatalogSourceSetLayout(
            standardFactoryFile = standardFactoryFile,
            optionalDebugFactoryFile = File(tmp.root, "absent/src/debug/kotlin/dev/celldroid/kit/module/CatalogFactory.kt"),
            gradleKts = gradleKts,
        )

        val appContainer = appMain.resolve("di/AppContainer.kt").readText()
        val readTokenSnippet = appContainer.substringAfter("fun readCatalogToken", missingDelimiterValue = "").take(320)
        assertTrue(
            "AppContainer.readCatalogToken() deve ser protegido por BuildConfig.DEBUG e retornar null em Release",
            readTokenSnippet.contains("BuildConfig.DEBUG") && readTokenSnippet.contains("null"),
        )

        val releaseSourceDirs = listOf(
            root.resolve("app/src/main"),
            root.resolve("app/src/standardCatalog"),
            root.resolve("app/src/release"),
            root.resolve("app/src/withSaveTools"),
            root.resolve("app/src/withoutSaveTools"),
        ).filter(File::isDirectory)

        for (dir in releaseSourceDirs) {
            dir.walkTopDown()
                .filter { it.isFile && it.extension.lowercase() in setOf("kt", "java", "xml", "json", "pro") }
                .forEach { file ->
                    val rel = file.relativeTo(root).invariantSeparatorsPath
                    val text = file.readText()
                    assertFalse("qa-catalog proibido em código de release ($rel)", text.contains("qa-catalog"))
                    assertFalse("Token do GitHub detectado em código de release ($rel)", githubTokenRegex.containsMatchIn(text))
                }
        }
    }

    private val commentOrStringRegex = Regex(
        "//[^\\n]*|/\\*[\\s\\S]*?\\*/|'(?:\\\\.|[^'\\\\])'|" +
            "\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"",
    )

    private fun stripKotlinComments(source: String): String {
        return commentOrStringRegex.replace(source) { match ->
            val v = match.value
            if (v.startsWith("//") || v.startsWith("/*")) " " else v
        }
    }

    private fun extractBalancedBraceBodies(source: String, headerRegex: Regex): List<String> {
        val out = mutableListOf<String>()
        for (match in headerRegex.findAll(source)) {
            var depth = 1
            var idx = match.range.last + 1
            while (idx < source.length && depth > 0) {
                when (source[idx]) {
                    '{' -> depth++
                    '}' -> depth--
                }
                idx++
            }
            if (depth == 0) {
                out += source.substring(match.range.last + 1, idx - 1)
            }
        }
        return out
    }

    private fun hasActiveReleasePubKeyCallSites(rawGradleKts: String): Boolean {
        val code = stripKotlinComments(rawGradleKts)
        val actualCallRegex = Regex(
            """(?<!fun\s)\b(?:dev\s*\.\s*celldroid\s*\.\s*build\s*\.\s*)?CdkReleasePubKeyValidator\s*\.\s*verifyReleaseCdkPubKeyOrThrow\s*\(""",
        )

        val whenReadyBlocks = extractBalancedBraceBodies(
            code,
            Regex("""gradle\s*\.\s*taskGraph\s*\.\s*whenReady\s*\{"""),
        )
        val hasWhenReadyCall = whenReadyBlocks.any { block ->
            block.contains("""contains("Release")""") && actualCallRegex.containsMatchIn(block)
        }

        val preReleaseBlocks = extractBalancedBraceBodies(
            code,
            Regex("""tasks\s*\.\s*matching\s*\{\s*it\.name\s*==\s*"preReleaseBuild"\s*\}\s*\.\s*configureEach\s*\{"""),
        )
        val hasPreReleaseDoFirstCall = preReleaseBlocks.any { block ->
            extractBalancedBraceBodies(block, Regex("""\bdoFirst\s*\{"""))
                .any { doFirstBody -> actualCallRegex.containsMatchIn(doFirstBody) }
        }

        return hasWhenReadyCall && hasPreReleaseDoFirstCall
    }

    private val spkiEd25519Prefix = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65,
        0x70, 0x03, 0x21, 0x00,
    )

    @Test
    fun appBuildGradleEnforcesValidEd25519PublicKeyAndStandardCatalogOnRelease() {
        val gradleKts = root.resolve("app/build.gradle.kts").readText()
        val validatorSourceFile = root.resolve("buildSrc/src/main/kotlin/dev/celldroid/build/CdkReleasePubKeyValidator.kt")
        assertTrue(
            "Validador CdkReleasePubKeyValidator deve existir em buildSrc",
            validatorSourceFile.isFile,
        )
        assertTrue(
            "Build release deve desativar debuggable",
            gradleKts.contains("isDebuggable = false"),
        )
        assertTrue(
            "SourceSet release deve apontar para src/standardCatalog/kotlin",
            gradleKts.contains("""getByName("release").kotlin.srcDir("src/standardCatalog/kotlin")"""),
        )
        val releaseOrMainInlineDebugRegex = Regex(
            """(?:getByName|named)\(\s*"(?:release|main)"\s*\)[^\n]*src/debug""",
        )
        val releaseOrMainPropertyDebugRegex = Regex(
            """(?m)^\s*(?:release|main)\s*\.[^\n]*src/debug""",
        )
        val releaseOrMainBlockHeaderRegex = Regex(
            """(?:(?:getByName|named)\(\s*"(?:release|main)"\s*\)|\b(?:release|main))\s*\{""",
        )
        fun hasDebugInReleaseOrMainBlocks(source: String): Boolean {
            return extractBalancedBraceBodies(source, releaseOrMainBlockHeaderRegex)
                .any { it.contains("src/debug") }
        }
        assertFalse(
            "SourceSets release e main nunca podem incluir src/debug",
            releaseOrMainInlineDebugRegex.containsMatchIn(gradleKts) ||
                releaseOrMainPropertyDebugRegex.containsMatchIn(gradleKts) ||
                hasDebugInReleaseOrMainBlocks(gradleKts),
        )
        assertTrue(
            "app/build.gradle.kts deve delegar inspeção Ed25519 para CdkReleasePubKeyValidator e referenciar buildSrc.jar nos testes",
            gradleKts.contains("cdk_ed25519.pub") &&
                gradleKts.contains("CdkReleasePubKeyValidator.inspectEd25519PubKey") &&
                gradleKts.contains("buildSrc/build/libs/buildSrc.jar"),
        )
        assertFalse(
            "app/build.gradle.kts não deve manter cópias inline duplicadas do validador Ed25519",
            gradleKts.contains("fun inspectEd25519PubKey") || gradleKts.contains("fun verifyReleaseCdkPubKeyOrThrow"),
        )
        assertTrue(
            "app/build.gradle.kts deve invocar CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(...) tanto em gradle.taskGraph.whenReady quanto em preReleaseBuild.doFirst",
            hasActiveReleasePubKeyCallSites(gradleKts),
        )
        // Prova negativa: apenas chamadas comentadas ou ausentes em um dos dois blocos devem reprovar na auditoria.
        assertFalse(
            hasActiveReleasePubKeyCallSites(
                "gradle.taskGraph.whenReady { // CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(f) }",
            ),
        )
        assertFalse(
            hasActiveReleasePubKeyCallSites(
                """
                gradle.taskGraph.whenReady { if (task.name.contains("Release")) CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(f) }
                """.trimIndent(),
            ),
        )
        assertFalse(
            "app/build.gradle.kts não pode conter tokens do GitHub",
            githubTokenRegex.containsMatchIn(gradleKts),
        )
    }

    @Test
    fun ed25519ReleasePubKeyValidationRejectsMissingInvalidAllZeroAndAcceptsValidKey() {
        // 1. Arquivo ausente
        val missingFile = File(tmp.root, "missing_cdk_ed25519.pub")
        val missingInspection = CdkReleasePubKeyValidator.inspectEd25519PubKey(missingFile)
        assertEquals("", missingInspection.hex)
        assertNotNull(missingInspection.error)
        try {
            CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(missingFile, "/hint/cdk_ed25519.pub")
            fail("Chave pública ausente deveria falhar")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("/hint/cdk_ed25519.pub"))
        }

        // 2. Arquivo vazio / apenas cabeçalhos PEM
        val emptyPem = File(tmp.root, "empty.pub").apply {
            writeText("-----BEGIN PUBLIC KEY-----\n-----END PUBLIC KEY-----\n")
        }
        assertNotNull(CdkReleasePubKeyValidator.inspectEd25519PubKey(emptyPem).error)
        try {
            CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(emptyPem)
            fail("PEM vazio deveria falhar")
        } catch (_: IllegalStateException) {
        }

        // 3. Base64 malformado
        val badBase64Pem = File(tmp.root, "bad_b64.pub").apply {
            writeText("-----BEGIN PUBLIC KEY-----\n@@@not-base64@@@\n-----END PUBLIC KEY-----\n")
        }
        assertNotNull(CdkReleasePubKeyValidator.inspectEd25519PubKey(badBase64Pem).error)
        try {
            CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(badBase64Pem)
            fail("Base64 inválido deveria falhar")
        } catch (_: IllegalStateException) {
        }

        // 4. Prefixo SPKI incorreto e comprimentos DER incorretos (43 e 45 bytes)
        val wrongSpkiPem = File(tmp.root, "wrong_spki.pub").apply {
            val badDer = ByteArray(44) { 0x01 }
            writeText("-----BEGIN PUBLIC KEY-----\n${Base64.getEncoder().encodeToString(badDer)}\n-----END PUBLIC KEY-----\n")
        }
        val shortDerPem = File(tmp.root, "short_der.pub").apply {
            val shortDer = spkiEd25519Prefix + ByteArray(31) { 0x42 }
            writeText("-----BEGIN PUBLIC KEY-----\n${Base64.getEncoder().encodeToString(shortDer)}\n-----END PUBLIC KEY-----\n")
        }
        val longDerPem = File(tmp.root, "long_der.pub").apply {
            val longDer = spkiEd25519Prefix + ByteArray(33) { 0x42 }
            writeText("-----BEGIN PUBLIC KEY-----\n${Base64.getEncoder().encodeToString(longDer)}\n-----END PUBLIC KEY-----\n")
        }
        for (badSpkiFile in listOf(wrongSpkiPem, shortDerPem, longDerPem)) {
            assertNotNull(CdkReleasePubKeyValidator.inspectEd25519PubKey(badSpkiFile).error)
            try {
                CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(badSpkiFile)
                fail("SPKI inválido (${badSpkiFile.name}) deveria falhar")
            } catch (_: IllegalStateException) {
            }
        }

        // 5. Chave Ed25519 com 32 bytes todos zerados (prefixo SPKI válido + 32 zeros)
        val allZeroPem = File(tmp.root, "all_zero.pub").apply {
            val zeroDer = spkiEd25519Prefix + ByteArray(32) { 0x00 }
            writeText("-----BEGIN PUBLIC KEY-----\n${Base64.getEncoder().encodeToString(zeroDer)}\n-----END PUBLIC KEY-----\n")
        }
        val zeroInspection = CdkReleasePubKeyValidator.inspectEd25519PubKey(allZeroPem)
        assertNotNull("Chave pública toda zerada deve ser rejeitada", zeroInspection.error)
        try {
            CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(allZeroPem)
            fail("Chave Ed25519 zerada deveria falhar")
        } catch (_: IllegalStateException) {
        }

        // 6. Chave Ed25519 SPKI PEM válida
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val spkiBytes = pair.public.encoded
        val expectedHex = spkiBytes.copyOfRange(12, 44).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val validPem = File(tmp.root, "valid_cdk_ed25519.pub").apply {
            writeText(
                "-----BEGIN PUBLIC KEY-----\n" +
                    Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(spkiBytes) +
                    "\n-----END PUBLIC KEY-----\n",
            )
        }
        val validInspection = CdkReleasePubKeyValidator.inspectEd25519PubKey(validPem)
        assertNull(validInspection.error)
        assertEquals(expectedHex, validInspection.hex)
        assertEquals(expectedHex, CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(validPem))
    }

    @Test
    fun releaseApkEntriesExcludeQaCatalogPrivateKeysAndGithubTokensWhenBuilt() {
        // Verifica vetores sintéticos em ASCII/UTF-8, UTF-16LE e UTF-16BE no scanner compartilhado de APK.
        val syntheticApkBytes = ByteArrayOutputStream().also { bos ->
            ZipOutputStream(bos).use { zip ->
                zip.putNextEntry(ZipEntry("resources.arsc"))
                zip.write(byteArrayOf(0x00, 0x01) + ("ghu" + "_" + "1234567890abcdef1234567890abcdef").toByteArray(StandardCharsets.UTF_16LE))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("assets/meta.bin"))
                zip.write(("ghr" + "_" + "abcdef1234567890abcdef1234567890").toByteArray(StandardCharsets.UTF_16BE))
                zip.closeEntry()
            }
        }.toByteArray()
        val syntheticApkFile = File(tmp.root, "synthetic-audit.apk").apply { writeBytes(syntheticApkBytes) }
        assertEquals(
            listOf("resources.arsc", "assets/meta.bin"),
            GithubTokenDetector.findEntriesWithTokensInZip(syntheticApkFile),
        )

        val releaseApkDir = root.resolve("app/build/outputs/apk/release")
        if (!releaseApkDir.isDirectory) return
        val apks = releaseApkDir.walkTopDown().filter { it.isFile && it.extension.equals("apk", ignoreCase = true) }.toList()
        if (apks.isEmpty()) return

        val forbiddenSuffixes = listOf(".pk8", ".p12", ".jks", ".keystore", ".pass")
        for (apk in apks) {
            val tokenHits = GithubTokenDetector.findEntriesWithTokensInZip(apk)
            assertTrue("Token do GitHub encontrado em ${apk.name}: $tokenHits", tokenHits.isEmpty())

            ZipFile(apk).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val nameLower = entry.name.lowercase()
                    assertFalse("Entrada qa-catalog proibida no APK release (${entry.name})", nameLower.contains("qa-catalog"))
                    assertFalse("DebugProbesKt.bin proibido no APK release", nameLower.endsWith("debugprobeskt.bin"))
                    for (suffix in forbiddenSuffixes) {
                        assertFalse("Material de assinatura ($suffix) proibido no APK release: ${entry.name}", nameLower.endsWith(suffix))
                    }
                    if (!entry.isDirectory) {
                        zip.getInputStream(entry).use { stream ->
                            val buf = ByteArray(64 * 1024)
                            var carry = ""
                            while (true) {
                                val n = stream.read(buf)
                                if (n < 0) break
                                val chunk = carry + String(buf, 0, n, StandardCharsets.ISO_8859_1)
                                assertFalse(
                                    "Referência qa-catalog encontrada em ${apk.name}!${entry.name}",
                                    chunk.contains("qa-catalog"),
                                )
                                assertFalse(
                                    "Chave privada PEM encontrada em ${apk.name}!${entry.name}",
                                    chunk.contains("BEGIN " + "PRIVATE KEY"),
                                )
                                carry = if (chunk.length > 160) chunk.takeLast(160) else chunk
                            }
                        }
                    }
                }
            }
        }
    }
}
