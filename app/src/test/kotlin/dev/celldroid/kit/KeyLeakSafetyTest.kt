package dev.celldroid.kit

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyLeakSafetyTest {
    private val root = ProjectSources.root

    private val requiredGitignoreEntries = listOf(
        "local.properties",
        "keys",
        "*.keys",
        "data/keys",
        "*curves*",
        "idps.hex",
        "psid.hex",
        "act.dat",
        "*.rap",
        "*.rif",
        "eid*",
    )

    private val forbiddenFileNameRegex = Regex(
        """^(keys|idps\.hex|psid\.hex|act\.dat)$|\.(keys|rap|rif|pk8|p12|jks|keystore|pass)$|^eid|curves""",
        RegexOption.IGNORE_CASE,
    )

    private val forbiddenHeaderMarkers = listOf(
        "[lv0]",
        "[lv1]",
        "[lv2]",
        "[app-key-",
        "[npdrm-key-",
        "BEGIN PRIVATE KEY",
        "BEGIN RSA PRIVATE KEY",
        "BEGIN EC PRIVATE KEY",
        "BEGIN OPENSSH PRIVATE KEY",
    )

    private val hexAssignmentRegex = Regex(
        """^\s*(?:(?:erk|riv|pub|priv|klic|idps|psid|np_klic_key|np_rif_key|edat_dev_klic|edat_c00_seed|edat_sd_key)|(?:klic|rap):[A-Za-z0-9_-]+)\s*=\s*[0-9A-Fa-f]{32,}\s*$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
    )

    @Test
    fun gitignoreCoversAllSensitiveKeyPatterns() {
        val gitignore = root.resolve(".gitignore")
        assertTrue(".gitignore ausente", gitignore.isFile)
        val lines = gitignore.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('#') }.toSet()
        val missing = requiredGitignoreEntries.filterNot { it in lines }
        assertTrue("Entradas obrigatórias ausentes no .gitignore: $missing", missing.isEmpty())
        if (root.resolve(".git").isDirectory) {
            val tracked = runCatching {
                val p = ProcessBuilder("git", "ls-files", "--error-unmatch", "local.properties")
                    .directory(root)
                    .redirectErrorStream(true)
                    .start()
                p.waitFor() == 0
            }.getOrDefault(false)
            assertFalse("local.properties não pode estar rastreado no Git", tracked)
        }
    }

    @Test
    fun manifestAndBackupRulesExcludeUserKeyVault() {
        val appDir = root.resolve("app/src/main")
        val manifest = appDir.resolve("AndroidManifest.xml").readText()
        assertTrue(manifest.contains("""android:allowBackup="false""""))
        assertTrue(manifest.contains("""android:fullBackupContent="@xml/backup_rules""""))
        assertTrue(manifest.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))

        val backupRules = appDir.resolve("res/xml/backup_rules.xml").readText()
        val extractionRules = appDir.resolve("res/xml/data_extraction_rules.xml").readText()
        assertTrue(backupRules.contains("user_keys_vault"))
        assertTrue(extractionRules.contains("user_keys_vault"))
        assertTrue(extractionRules.contains("<cloud-backup>"))
        assertTrue(extractionRules.contains("<device-transfer>"))
    }

    @Test
    fun repositoryContainsNoSensitiveKeyFilesOrDumps() {
        val skipDirs = setOf(".git", ".gradle", ".kotlin", "build", ".cxx", ".externalNativeBuild", ".idea")
        val violations = mutableListOf<String>()

        root.walkTopDown()
            .onEnter { dir -> dir.name !in skipDirs }
            .filter { it.isFile }
            .forEach { file ->
                val rel = file.relativeTo(root).invariantSeparatorsPath
                if (forbiddenFileNameRegex.containsMatchIn(file.name)) {
                    violations += "Arquivo sensível proibido: $rel"
                }
                if (rel.startsWith("referencias-ferramentas-pkg")) {
                    violations += "Referência externa dentro do repositório: $rel"
                }
                val ext = file.extension.lowercase()
                val shouldScanText = ext in setOf("kt", "java", "c", "h", "cpp", "xml", "json", "txt", "cfg", "ini", "md", "gradle", "kts", "pro") &&
                    file.length() <= 2 * 1024 * 1024 &&
                    file.name != "KeyLeakSafetyTest.kt"
                if (shouldScanText) {
                    val content = runCatching { file.readText() }.getOrDefault("")
                    for (marker in forbiddenHeaderMarkers) {
                        assertFalse("Marcador de dump de chave ($marker) encontrado em $rel", content.contains(marker, ignoreCase = false))
                    }
                    if (hexAssignmentRegex.containsMatchIn(content)) {
                        violations += "Dump hexadecimal de chave detectado em: $rel"
                    }
                }
            }

        assertTrue("Violações de vazamento de chaves:\n" + violations.joinToString("\n"), violations.isEmpty())
    }
}
