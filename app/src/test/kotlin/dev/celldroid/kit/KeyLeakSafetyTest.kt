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
        "referencias-ps3arch/",
        "SAVEDATA/",
        "savedata-usb/",
        "real_saves/",
        "PARAM.PFD",
        "PARAM.SFO",
        "*.pfd",
        "*.savekeys",
        "CDK_SAVE_KEYS*",
        "global.conf",
        "saves_report.json",
    )

    private val forbiddenFileNameRegex = Regex(
        """^(keys|idps\.hex|psid\.hex|act\.dat|games\.conf|global\.conf|saves_report\.json|gamekeys\.txt|save_tools_vault\.enc|param\.pfd|param\.sfo)$|\.(keys|rap|rif|pk8|p12|jks|keystore|pass|pfd|savekeys)$|^eid|^cdk_save_keys|curves""",
        RegexOption.IGNORE_CASE,
    )

    private val forbiddenDirectoryNames = setOf(
        "save_tools",
        "savedata",
        "savedata-usb",
        "referencias-ps3arch",
        "real_saves",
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
        """^\s*(?:(?:(?:erk|riv|pub|priv|klic|idps|psid|np_klic_key|np_rif_key|edat_dev_klic|edat_c00_seed|edat_sd_key|secure_file_id|syscon_manager_key|keygen_key|param_sfo_hash_key|savegame_param_sfo_key|disc_hash_key|fallback_disc_hash_key|console_id|pfd_syscon_manager_16|pfd_keygen_20|pfd_sfo_hash_20|pfd_disc_hash_20|vmp_key|vmp_key_16|vmp_iv|vmp_iv_16|vmp_salt|vmp_salt_20|vmp_seed|psv_key|psv_key_16|psv_iv|psv_iv_16|psv_salt|psv_salt_20|psv_seed|vme_key|vme_key_16|vmc_key|kirk_bundle|portable_bundle|portable_kirk_bundle)|(?:klic|rap):[A-Za-z0-9_-]+|secure_file_id:[A-Za-z0-9_.*?/-]+)\s*=\s*(?:(?:0[xX])?[0-9A-Fa-f][ \t,:-]*){32,}|(?:authentication_id|auth_id|pfd_auth_id_8)\s*=\s*(?:(?:0[xX])?[0-9A-Fa-f][ \t,:-]*){16,}|(?:pfd_entry_pad|entry_pad|pfd_entry_pad_4)\s*=\s*(?:(?:0[xX])?[0-9A-Fa-f][ \t,:-]*){8,})(?:(?:;|#|//).*)?$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
    )

    private fun hasForbiddenSaveToolsDirectory(relativePath: String): Boolean {
        val segments = relativePath.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        return segments.dropLast(1).any { it.lowercase() in forbiddenDirectoryNames }
    }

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
        assertTrue(backupRules.contains("save_tools_vault.enc"))
        assertTrue(extractionRules.contains("save_tools_vault.enc"))
        assertTrue(extractionRules.contains("<cloud-backup>"))
        assertTrue(extractionRules.contains("<device-transfer>"))
    }

    @Test
    fun repositoryContainsNoSensitiveKeyFilesOrDumps() {
        val skipDirs = setOf(".git", ".gradle", ".kotlin", "build", ".cxx", ".externalNativeBuild", ".idea")
        val violations = mutableListOf<String>()

        root.walkTopDown()
            .onEnter { dir ->
                if (dir.name in skipDirs) {
                    false
                } else {
                    if (dir != root && dir.name.lowercase() in forbiddenDirectoryNames) {
                        val relDir = dir.relativeTo(root).invariantSeparatorsPath
                        violations += "Diretório sensível proibido (${dir.name}/): $relDir"
                    }
                    true
                }
            }
            .filter { it.isFile }
            .forEach { file ->
                val rel = file.relativeTo(root).invariantSeparatorsPath
                if (forbiddenFileNameRegex.containsMatchIn(file.name)) {
                    violations += "Arquivo sensível proibido: $rel"
                }
                if (hasForbiddenSaveToolsDirectory(rel)) {
                    violations += "Arquivo dentro de diretório proibido save_tools/: $rel"
                }
                if (rel.startsWith("referencias-ferramentas-pkg")) {
                    violations += "Referência externa dentro do repositório: $rel"
                }
                val ext = file.extension.lowercase()
                val shouldScanText = ext in setOf("kt", "java", "c", "h", "cpp", "xml", "json", "txt", "cfg", "conf", "ini", "md", "gradle", "kts", "pro") &&
                    file.length() <= 2 * 1024 * 1024 &&
                    file.name != "KeyLeakSafetyTest.kt"
                if (shouldScanText) {
                    val content = runCatching { file.readText() }.getOrDefault("")
                    if (rel.startsWith("cdk-") && "/src/main/" in rel &&
                        listOf("HAN_EC_PRIV", "GPKG_KEY_CONSOLE").any { it in content }
                    ) {
                        violations += "Material de assinatura embutido em módulo: $rel"
                    }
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

    @Test
    fun saveToolsLeakPatternsDetectForbiddenFilesDirsAndAssignments() {
        assertTrue(forbiddenFileNameRegex.containsMatchIn("games.conf"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("GAMES.CONF"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("global.conf"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("saves_report.json"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("gamekeys.txt"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("save_tools_vault.enc"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("PARAM.PFD"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("PARAM.SFO"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("backup.pfd"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("my.savekeys"))
        assertTrue(forbiddenFileNameRegex.containsMatchIn("CDK_SAVE_KEYS.conf"))
        assertFalse(forbiddenFileNameRegex.containsMatchIn("SaveProfileVault.kt"))
        assertFalse(forbiddenFileNameRegex.containsMatchIn("SavePfdEngine.kt"))
        assertFalse(forbiddenFileNameRegex.containsMatchIn("SaveSfoDocument.kt"))

        assertTrue(hasForbiddenSaveToolsDirectory("save_tools/games.conf"))
        assertTrue(hasForbiddenSaveToolsDirectory("app/src/main/assets/save_tools/dump.bin"))
        assertTrue(hasForbiddenSaveToolsDirectory("SAVEDATA/SLOT01/data.bin"))
        assertTrue(hasForbiddenSaveToolsDirectory("savedata-usb/SLOT01/data.bin"))
        assertTrue(hasForbiddenSaveToolsDirectory("referencias-ps3arch/note.md"))
        assertTrue(hasForbiddenSaveToolsDirectory("real_saves/test/file.bin"))
        assertFalse(hasForbiddenSaveToolsDirectory("app/src/main/kotlin/dev/celldroid/kit/save/SaveProfileVault.kt"))

        val fakeHex = "a5".repeat(16)
        assertTrue(hexAssignmentRegex.containsMatchIn("secure_file_id = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("  secure_file_id:* = $fakeHex  "))
        assertTrue(hexAssignmentRegex.containsMatchIn("secure_file_id:DATA00 = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("secure_file_id:SLOT?.SAV = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("syscon_manager_key = $fakeHex ; comment"))
        assertTrue(hexAssignmentRegex.containsMatchIn("fallback_disc_hash_key = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("vme_key = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("vme_key_16 = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("vmp_key_16 = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("vmp_iv_16 = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("vmp_salt_20 = ${"c7".repeat(20)}"))
        assertTrue(hexAssignmentRegex.containsMatchIn("psv_key_16 = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("psv_iv_16 = $fakeHex"))
        assertTrue(hexAssignmentRegex.containsMatchIn("psv_salt_20 = ${"d8".repeat(20)}"))
        assertTrue(hexAssignmentRegex.containsMatchIn("portable_kirk_bundle = ${"e9".repeat(16)}"))
        assertTrue(hexAssignmentRegex.containsMatchIn("authentication_id = ${"b6".repeat(8)}"))
        assertTrue(hexAssignmentRegex.containsMatchIn("pfd_entry_pad = 0x0B, 0x0F, 0x0E, 0x0A"))
        // Negative cases: benign config lines or truncated/non-hex placeholders must not match
        assertFalse(hexAssignmentRegex.containsMatchIn("title = \"Adventure Save\""))
        assertFalse(hexAssignmentRegex.containsMatchIn("vme_key_16 = placeholder_not_hex"))
        assertFalse(hexAssignmentRegex.containsMatchIn("pfd_entry_pad = 1234"))
        assertFalse(hexAssignmentRegex.containsMatchIn("authentication_id = 01020304"))
        assertFalse(hexAssignmentRegex.containsMatchIn("secure_file_id = short"))
    }
}
