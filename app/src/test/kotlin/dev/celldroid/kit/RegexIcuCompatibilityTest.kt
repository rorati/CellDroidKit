package dev.celldroid.kit

import dev.celldroid.kit.model.ContentIdValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Raiz comum para testes executados no diretório do projeto ou no módulo app. */
internal object ProjectSources {
    val root = generateSequence(File(".").canonicalFile) { it.parentFile }
        .first { it.resolve("settings.gradle.kts").isFile && it.resolve("app").isDirectory }
    private val required = setOf("app", "core-pkg", "native-crypto", "iso-kit", "pkg-kit", "plugin-kit")
    private val optional = setOf("core-runtime", "module-api", "cdk-smoke-module", "save-kit", "cdk-save-module")
    val modules = root.listFiles().orEmpty().filter {
        it.isDirectory && (it.name in required || it.name in optional ||
            it.resolve("build.gradle.kts").isFile || it.resolve("build.gradle").isFile)
    }.also { dirs ->
        val missing = required - dirs.map { it.name }
        check(missing.isEmpty()) { "Módulos ausentes: $missing" }
    }

    fun kotlinFiles(module: File) = listOf("src/main/kotlin", "src/withSaveTools/kotlin", "src/withoutSaveTools/kotlin")
        .map { module.resolve(it) }
        .filter { it.isDirectory }
        .flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }.also { files ->
            check(module.name !in required || files.isNotEmpty()) { "Nenhum Kotlin em $module" }
        }
}

/** Ignora comentários e caracteres, preservando a posição e o valor real dos literais Kotlin. */
internal object KotlinStrings {
    private val token = Regex(
        "//[^\\n]*|/\\*[\\s\\S]*?\\*/|'(?:\\\\.|[^'\\\\])'|" +
            "\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"",
    )
    private val escape = Regex("""\\(u[0-9A-Fa-f]{4}|.)""")

    fun literals(source: String) = token.findAll(source).filter { it.value.startsWith('"') }

    fun decode(literal: String): String {
        if (literal.startsWith("\"\"\"")) return literal.drop(3).dropLast(3)
        return escape.replace(literal.drop(1).dropLast(1)) {
            when (val code = it.groupValues[1]) {
                "n" -> "\n"
                "t" -> "\t"
                "r" -> "\r"
                "b" -> "\b"
                else -> if (code.length == 5) code.drop(1).toInt(16).toChar().toString() else code
            }
        }
    }
}

class RegexIcuCompatibilityTest {
    private val quantifier = Regex("""\{\d+(,\d*)?\}""")
    private val constructor = Regex("""\bRegex\s*\(\s*(?:pattern\s*=\s*)?""")
    private val extension = Regex("""\s*\.\s*toRegex\s*\(""")

    private fun patterns(source: String): Map<Int, String> {
        val starts = constructor.findAll(source).map { it.range.last + 1 }.toSet()
        return KotlinStrings.literals(source)
            .filter { it.range.first in starts || extension.matchesAt(source, it.range.last + 1) }
            .associate { it.range.first to KotlinStrings.decode(it.value) }
    }

    private fun lint(pattern: String): List<String> {
        val problems = mutableListOf<String>()
        var i = 0
        var inClass = false
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '\\' -> {
                    if (pattern.startsWith("\\x{", i)) problems += "\\x{...} na posição $i (use \\uXXXX)"
                    i += 2
                    continue
                }
                inClass && c == ']' -> inClass = false
                !inClass && c == '[' -> {
                    inClass = true
                    if (pattern.getOrNull(i + 1) == '^') i++
                    if (pattern.getOrNull(i + 1) == ']') problems += "']' logo após '[' na posição $i"
                }
                c == ']' -> problems += "']' sem escape na posição $i"
                c == '{' -> {
                    val m = if (inClass || i == 0) null else quantifier.matchAt(pattern, i)
                    if (m == null) problems += "'{' sem escape na posição $i" else {
                        i += m.value.length
                        continue
                    }
                }
                c == '}' -> problems += "'}' sem escape na posição $i"
            }
            i++
        }
        return problems
    }

    @Test
    fun lintDetectsKnownBadPatterns() {
        assertTrue(lint("""\{img:"x"}""").isNotEmpty())
        assertTrue(lint("""\[([A-Z]{4}\d{5})]""").isNotEmpty())
        assertTrue(lint("""\x{FFFD}""").isNotEmpty())
        assertTrue(lint("[{}]").isNotEmpty())
        assertTrue(lint("""\{img:"x"\}""").isEmpty())
        assertTrue(lint("""\[([A-Z]{4}\d{5})\]""").isEmpty())
    }

    @Test
    fun extractsEscapedRawAndExtensionPatterns() {
        val source = "Regex(\"\\\\d{2}\\\"\", RegexOption.IGNORE_CASE)\n" +
            "Regex(\n \"\"\"\\[abc\\]\"\"\")\n" +
            "\"\\\\s+\".toRegex(RegexOption.MULTILINE)\n" +
            "\"\"\"abc\"\"\".toRegex() // Regex(\"bad]\")"
        assertEquals(listOf("\\d{2}\"", "\\[abc\\]", "\\s+", "abc"), patterns(source).values.toList())
    }

    @Test
    fun allFrontendPatternsAreRegistered() {
        val validator = ProjectSources.kotlinFiles(ProjectSources.root.resolve("app"))
            .single { it.name == "ContentIdValidator.kt" }
        val registered = ContentIdValidator.allPatterns.map { it.pattern }
        assertTrue(registered.isNotEmpty())
        assertEquals(patterns(validator.readText()).values.sorted(), registered.sorted())
    }

    @Test
    fun allModuleRegexesAreIcuSafe() {
        val failures = mutableListOf<String>()
        fun validate(origin: String, pattern: String) {
            lint(pattern).forEach { failures += "$origin: $pattern → $it" }
            runCatching { Regex(pattern) }.onFailure { failures += "$origin: $pattern → ${it.message}" }
        }
        ContentIdValidator.allPatterns.forEach { validate("ContentIdValidator", it.pattern) }
        for (module in ProjectSources.modules) {
            for (file in ProjectSources.kotlinFiles(module)) {
                val source = file.readText()
                patterns(source).forEach { (offset, pattern) ->
                    val line = source.take(offset).count { it == '\n' } + 1
                    validate("$file:$line", pattern)
                }
            }
        }
        assertTrue("Regexes incompatíveis com ICU:\n" + failures.joinToString("\n"), failures.isEmpty())
    }
}
