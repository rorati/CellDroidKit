package dev.celldroid.backupcenter

import dev.celldroid.api.ModuleDocument
import dev.celldroid.api.ModuleDocuments
import dev.celldroid.save.SaveSfoDocument
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringWriter
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.xml.sax.InputSource

/** Provedor injetável de espaço livre para permitir simulação determinística em testes. */
fun interface AvailableSpaceProvider {
    fun availableBytes(uriOrPath: String, fallbackDir: File): Long
}

object DefaultAvailableSpaceProvider : AvailableSpaceProvider {
    override fun availableBytes(uriOrPath: String, fallbackDir: File): Long {
        val candidate = if (BackupPathSafety.isContentUri(uriOrPath) || uriOrPath.isBlank()) {
            fallbackDir
        } else {
            runCatching { BackupPathSafety.toLocalFileUnchecked(uriOrPath) }.getOrDefault(fallbackDir)
        }
        val existing = generateSequence(candidate.absoluteFile) { it.parentFile }
            .firstOrNull { it.exists() }
            ?: fallbackDir.absoluteFile
        return runCatching { Files.getFileStore(existing.toPath()).usableSpace }
            .recoverCatching { existing.usableSpace }
            .getOrDefault(Long.MAX_VALUE / 4)
            .coerceAtLeast(0L)
    }
}

/** Validação estrita de caminhos locais e relativos sem conversão indevida de URIs `content://`. */
object BackupPathSafety {
    const val CONTENT_SCHEME_PREFIX = "content://"
    private const val MAX_RELATIVE_PATH_LENGTH = 1024

    fun isContentUri(uriOrPath: String): Boolean =
        uriOrPath.trim().startsWith(CONTENT_SCHEME_PREFIX, ignoreCase = true)

    fun toLocalFileUnchecked(rawPathOrFileUri: String): File {
        val trimmed = rawPathOrFileUri.trim()
        if (trimmed.isEmpty()) {
            throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Empty path")
        }
        if (isContentUri(trimmed)) {
            throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Content URI cannot be converted to File")
        }
        if (trimmed.any { it.code < 0x20 || it == '\u007F' }) {
            throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Control character in path")
        }
        val file = if (trimmed.startsWith("file:", ignoreCase = true)) {
            runCatching { File(URI(trimmed)) }.getOrElse {
                throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Malformed file URI", it)
            }
        } else {
            File(trimmed)
        }
        if (!file.isAbsolute) {
            throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Path must be absolute")
        }
        val rawNormalized = file.toPath()
        for (part in rawNormalized) {
            if (part.toString() == "..") {
                throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Parent traversal segment rejected")
            }
        }
        return file
    }

    /** Valida que o alvo local não é link simbólico nem contém segmentos `..`. */
    fun requireSafeLocalRoot(rawPathOrFileUri: String, mustExist: Boolean): File {
        val file = toLocalFileUnchecked(rawPathOrFileUri)
        val path = file.toPath()
        if (Files.isSymbolicLink(path)) {
            throw BackupCenterException(BackupErrorCode.SYMLINK_REJECTED, file.name)
        }
        if (mustExist && !Files.exists(path, NOFOLLOW_LINKS)) {
            throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Path does not exist: ${file.name}")
        }
        return file.absoluteFile.normalize()
    }

    fun validateRelativePath(relativePath: String, maxDepth: Int = 32): List<String> {
        if (relativePath.isEmpty() || relativePath.length > MAX_RELATIVE_PATH_LENGTH) {
            throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "Invalid relative path length")
        }
        if (relativePath.startsWith('/') || relativePath.endsWith('/') ||
            relativePath.contains('\\') || relativePath.contains(':') ||
            relativePath.any { it.code < 0x20 || it == '\u007F' }
        ) {
            throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "Forbidden character in relative path")
        }
        val segments = relativePath.split('/')
        if (segments.size > maxDepth) {
            throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Directory depth limit exceeded")
        }
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "Illegal relative segment")
            }
        }
        return segments
    }

    /** Resolve um caminho relativo dentro de [rootDir], rejeitando qualquer link simbólico intermediário ou final. */
    fun resolveSafeChild(rootDir: File, relativePath: String, maxDepth: Int = 32): File {
        val segments = validateRelativePath(relativePath, maxDepth)
        val rootPath = rootDir.toPath().toAbsolutePath().normalize()
        if (Files.isSymbolicLink(rootPath)) {
            throw BackupCenterException(BackupErrorCode.SYMLINK_REJECTED, rootDir.name)
        }
        var current: Path = rootPath
        for (seg in segments) {
            current = current.resolve(seg)
            if (Files.isSymbolicLink(current)) {
                throw BackupCenterException(BackupErrorCode.SYMLINK_REJECTED, seg)
            }
        }
        val normalized = current.normalize()
        if (!normalized.startsWith(rootPath) || normalized == rootPath) {
            throw BackupCenterException(BackupErrorCode.ZIP_SLIP, "Resolved path escapes root")
        }
        return normalized.toFile()
    }

    /** Garante que origem e destino locais não se sobrepõem (evita recursão infinita ou destruição da origem). */
    fun ensureNonOverlapping(firstUriOrPath: String, secondUriOrPath: String) {
        if (firstUriOrPath.trim().equals(secondUriOrPath.trim(), ignoreCase = false)) {
            throw BackupCenterException(BackupErrorCode.OVERLAPPING_PATHS)
        }
        if (isContentUri(firstUriOrPath) || isContentUri(secondUriOrPath)) {
            val a = firstUriOrPath.trim().trimEnd('/')
            val b = secondUriOrPath.trim().trimEnd('/')
            if (a == b || a.startsWith("$b/") || b.startsWith("$a/")) {
                throw BackupCenterException(BackupErrorCode.OVERLAPPING_PATHS)
            }
            return
        }
        val firstFile = toLocalFileUnchecked(firstUriOrPath)
        val secondFile = toLocalFileUnchecked(secondUriOrPath)
        val firstPath = runCatching { firstFile.canonicalFile.toPath() }.getOrElse { firstFile.toPath().toAbsolutePath().normalize() }
        val secondPath = runCatching { secondFile.canonicalFile.toPath() }.getOrElse { secondFile.toPath().toAbsolutePath().normalize() }
        if (firstPath == secondPath || firstPath.startsWith(secondPath) || secondPath.startsWith(firstPath)) {
            throw BackupCenterException(BackupErrorCode.OVERLAPPING_PATHS)
        }
    }
}

/**
 * Filtro obrigatório e não desativável de segurança:
 * exclui tokens, credenciais, chaves privadas, licenças e material do cofre,
 * além de higienizar arquivos de configurações exportáveis.
 */
object BackupSecurityFilter {
    private const val P3TF_MAGIC_BE = 0x50335446
    private const val P3TF_MIN_HEADER_BYTES = 64

    private val PROTECTED_EXACT_NAMES: Set<String> = setOf(
        "act.dat",
        "games.conf",
        "gamekeys.txt",
        "curves",
        "vsh.curves",
        "ldr_curves",
        "keys",
        "netrc",
        ".netrc",
        "cookies.txt",
        ".env",
        "idps",
        "idps.bin",
        "idps.hex",
        "idps.txt",
        "psid",
        "psid.bin",
        "psid.hex",
        "psid.txt",
        "eid_root_key",
        "eid_root_key.bin",
        "erk.bin",
        "cdk_ed25519.pk8",
    )

    private val PROTECTED_EXTENSIONS: Set<String> = setOf(
        "rap",
        "rif",
        "p12",
        "pfx",
        "jks",
        "keystore",
        "pk8",
        "pem",
        "key",
        "priv",
        "token",
        "secret",
        "cred",
        "credentials",
        "savekeys",
    )

    private val PROTECTED_NAME_SUBSTRINGS: List<String> = listOf(
        "user_key_vault",
        "user_keys_vault",
        "save_profile_vault",
        "save_tools_vault",
        "cdk_save_keys",
        "key_vault",
        "keyvault",
        "keystore",
        "eid_root_key",
        "catalog_token",
        "github_token",
        "auth_token",
        "access_token",
        "refresh_token",
        "api_key",
        "private_key",
        "client_secret",
        "credential",
        "password",
        "passwd",
    )

    private val PROTECTED_PREFIXES: List<String> = listOf(
        ".env.",
        "idps_",
        "idps-",
        "psid_",
        "psid-",
        "vault_",
        "vault-",
        "token_",
        "token-",
        "secret_",
        "secret-",
    )

    private val SAVE_EXTENSIONS: Set<String> = setOf(
        "sfo", "pfd", "png", "psv", "vmp", "vme", "mcr", "mcd", "vm1", "gme",
        "mcs", "vm2", "mc2", "bin", "psu", "max", "cbs", "npo", "xps",
        "savepatch", "zip", "dat", "sav",
    )

    private val THEME_EXTENSIONS: Set<String> = setOf(
        "p3t", "xml", "png", "jpg", "jpeg", "gim", "vag", "raf", "qrc", "json", "txt", "cfg",
    )

    private val SETTINGS_EXTENSIONS: Set<String> = setOf(
        "json", "properties", "cfg", "conf", "ini", "xml", "toml", "yaml", "yml", "prefs",
    )

    private val SENSITIVE_SETTING_KEY_TOKENS: Set<String> = setOf(
        "token",
        "accesstoken",
        "refreshtoken",
        "catalogtoken",
        "githubtoken",
        "authtoken",
        "bearertoken",
        "bearer",
        "authorization",
        "apikey",
        "password",
        "adminpassword",
        "pwd",
        "passwd",
        "passphrase",
        "secret",
        "clientsecret",
        "privatekey",
        "signingkey",
        "masterkey",
        "vault",
        "userkeyvault",
        "saveprofilevault",
        "keystore",
        "credential",
        "credentials",
        "cookie",
        "cookies",
        "sessionid",
        "idps",
        "idpshex",
        "idpshex32",
        "psid",
        "psidhex",
        "psidhex32",
        "accountid",
        "accountidhex",
        "accountidhex16",
        "fuseid",
        "fuseidhex",
        "actdat",
        "securefileid",
        "portablegamekey",
        "kirkbundle",
        "eidrootkey",
        "rap",
        "rif",
    )

    /** Retorna `true` se o caminho/arquivo representa segredo, token, credencial ou material de cofre. */
    fun isProtectedSecretPath(relativePath: String): Boolean {
        val segments = relativePath.split('/')
        for (rawSegment in segments) {
            val lower = rawSegment.trim().lowercase(Locale.ROOT)
            if (lower.isEmpty()) continue
            if (lower == ".backup-center" || lower == "nobackup" || lower == "no_backup" || lower == "vault") {
                return true
            }
            if (lower in PROTECTED_EXACT_NAMES) return true
            if (PROTECTED_PREFIXES.any { lower.startsWith(it) }) return true
            if (PROTECTED_NAME_SUBSTRINGS.any { it in lower }) return true
            val ext = lower.substringAfterLast('.', "")
            if (ext.isNotEmpty() && ext in PROTECTED_EXTENSIONS) return true
        }
        return false
    }

    /** Avalia se uma chave de configuração JSON/properties/XML contém material sensível que deve ser omitido. */
    fun isSensitiveSettingKey(rawKey: String): Boolean {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) return false
        val normalized = buildString(trimmed.length) {
            for (ch in trimmed) {
                if (ch.isLetterOrDigit()) append(ch.lowercaseChar())
            }
        }
        if (normalized.isEmpty()) return false
        if (normalized in SENSITIVE_SETTING_KEY_TOKENS) return true
        val tokens = splitIdentifierTokens(trimmed)
        if (tokens.any { it in SENSITIVE_SETTING_KEY_TOKENS }) return true
        val joinedSuffixes = listOf(
            "token", "tokens", "password", "passwords", "passwd", "secret", "secrets",
            "credential", "credentials", "privatekey", "apikey", "keystore", "vault",
            "idps", "psid", "actdat", "securefileid",
        )
        return joinedSuffixes.any { suffix -> normalized.endsWith(suffix) }
    }

    private fun splitIdentifierTokens(raw: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        for (i in raw.indices) {
            val ch = raw[i]
            if (!ch.isLetterOrDigit()) {
                if (current.isNotEmpty()) {
                    result += current.toString().lowercase(Locale.ROOT)
                    current.clear()
                }
                continue
            }
            if (ch.isUpperCase() && current.isNotEmpty() && raw[i - 1].isLowerCase()) {
                result += current.toString().lowercase(Locale.ROOT)
                current.clear()
            }
            current.append(ch)
        }
        if (current.isNotEmpty()) {
            result += current.toString().lowercase(Locale.ROOT)
        }
        return result
    }

    /** Verifica se o caminho casa com algum padrão glob simples configurado pelo usuário (`*` e `?`). */
    fun matchesUserExcludePatterns(relativePath: String, patterns: List<String>): Boolean {
        if (patterns.isEmpty()) return false
        val fileName = relativePath.substringAfterLast('/')
        for (raw in patterns) {
            val pattern = raw.trim().replace('\\', '/').trim('/')
            if (pattern.isEmpty()) continue
            val target = if ('/' in pattern) relativePath else fileName
            if (wildcardMatchIgnoreCase(target, pattern)) return true
            if ('/' !in pattern && relativePath.split('/').any { wildcardMatchIgnoreCase(it, pattern) }) {
                return true
            }
        }
        return false
    }

    /** Verifica se um arquivo é compatível com a categoria do perfil selecionado. */
    fun isEligibleForProfileKind(
        kind: BackupProfileKind,
        relativePath: String,
        siblingPathsInSameFolder: Set<String>,
    ): Boolean {
        val fileName = relativePath.substringAfterLast('/')
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (kind) {
            BackupProfileKind.FOLDERS -> true
            BackupProfileKind.SAVES -> {
                val parentPrefix = if ('/' in relativePath) relativePath.substringBeforeLast('/') + "/" else ""
                val inSaveSlotFolder = ("${parentPrefix}PARAM.SFO" in siblingPathsInSameFolder) ||
                    ("${parentPrefix}PARAM.PFD" in siblingPathsInSameFolder) ||
                    siblingPathsInSameFolder.any { it.equals("${parentPrefix}PARAM.SFO", ignoreCase = true) }
                inSaveSlotFolder || ext in SAVE_EXTENSIONS
            }
            BackupProfileKind.THEMES -> ext in THEME_EXTENSIONS
            BackupProfileKind.SETTINGS -> ext in SETTINGS_EXTENSIONS
        }
    }

    /** Valida cabeçalho básico `P3TF` de arquivos compilados `.p3t` em perfis de temas. */
    fun validateThemeHeaderIfApplicable(relativePath: String, headerBytes: ByteArray, totalSize: Long): String? {
        if (!relativePath.lowercase(Locale.ROOT).endsWith(".p3t")) return null
        if (totalSize < P3TF_MIN_HEADER_BYTES || headerBytes.size < 8) {
            throw BackupCenterException(BackupErrorCode.UNSUPPORTED_THEME, relativePath)
        }
        val magic = ((headerBytes[0].toInt() and 0xFF) shl 24) or
            ((headerBytes[1].toInt() and 0xFF) shl 16) or
            ((headerBytes[2].toInt() and 0xFF) shl 8) or
            (headerBytes[3].toInt() and 0xFF)
        if (magic != P3TF_MAGIC_BE) {
            throw BackupCenterException(BackupErrorCode.UNSUPPORTED_THEME, relativePath)
        }
        val version = ((headerBytes[4].toInt() and 0xFF) shl 24) or
            ((headerBytes[5].toInt() and 0xFF) shl 16) or
            ((headerBytes[6].toInt() and 0xFF) shl 8) or
            (headerBytes[7].toInt() and 0xFF)
        return "P3TF v$version"
    }

    /** Extrai metadados somente-leitura não sensíveis de `PARAM.SFO` (nunca expõe `ACCOUNT_ID`). */
    fun inspectSaveSfoSummaryOrNull(relativePath: String, sfoBytes: ByteArray): String? {
        if (!relativePath.substringAfterLast('/').equals("PARAM.SFO", ignoreCase = true)) return null
        if (sfoBytes.size !in 20..(1 shl 20)) return null
        return runCatching {
            val doc = SaveSfoDocument.parse(sfoBytes)
            val parts = buildList {
                doc.title?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it.take(48)) }
                doc.savedataDirectory?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it.take(32)) }
                doc.category?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it.take(8)) }
            }
            parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        }.getOrNull()
    }

    data class ScrubbedBytesResult(
        val bytes: ByteArray,
        val removedSensitiveFields: Int,
    )

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    /**
     * Higieniza configurações exportáveis removendo campos de senhas, tokens, credenciais e material do cofre.
     * Nunca inclui valores removidos em logs ou exceções.
     */
    fun scrubExportableSettingsBytes(relativePath: String, rawBytes: ByteArray): ScrubbedBytesResult {
        val ext = relativePath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "json" -> scrubJsonSettings(rawBytes)
            "xml", "prefs" -> scrubXmlSettings(rawBytes)
            "properties", "cfg", "conf", "ini", "toml", "yaml", "yml" -> scrubKeyValueTextSettings(rawBytes)
            else -> ScrubbedBytesResult(rawBytes, 0)
        }
    }

    private fun scrubJsonSettings(rawBytes: ByteArray): ScrubbedBytesResult {
        val text = rawBytes.decodeToString()
        val parsed = try {
            Json.parseToJsonElement(text)
        } catch (e: Exception) {
            throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Malformed JSON settings file", e)
        }
        var removed = 0
        fun cleanElement(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> {
                val kept = LinkedHashMap<String, JsonElement>()
                for ((key, value) in element) {
                    if (isSensitiveSettingKey(key)) {
                        removed++
                    } else {
                        kept[key] = cleanElement(value)
                    }
                }
                JsonObject(kept)
            }
            is JsonArray -> JsonArray(element.map(::cleanElement))
            else -> element
        }
        val cleaned = cleanElement(parsed)
        if (removed == 0) {
            return ScrubbedBytesResult(rawBytes, 0)
        }
        val encoded = (prettyJson.encodeToString(JsonElement.serializer(), cleaned) + "\n").toByteArray(Charsets.UTF_8)
        return ScrubbedBytesResult(encoded, removed)
    }

    private fun scrubKeyValueTextSettings(rawBytes: ByteArray): ScrubbedBytesResult {
        val text = rawBytes.decodeToString()
        var removed = 0
        val keptLines = mutableListOf<String>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.startsWith(';') || trimmed.startsWith('[')) {
                keptLines += line
                continue
            }
            val sepIdx = trimmed.indexOfFirst { it == '=' || it == ':' }
            if (sepIdx > 0) {
                val key = trimmed.substring(0, sepIdx).trim()
                if (isSensitiveSettingKey(key)) {
                    removed++
                    continue
                }
            }
            keptLines += line
        }
        if (removed == 0) {
            return ScrubbedBytesResult(rawBytes, 0)
        }
        return ScrubbedBytesResult(keptLines.joinToString("\n").toByteArray(Charsets.UTF_8), removed)
    }

    private fun scrubXmlSettings(rawBytes: ByteArray): ScrubbedBytesResult {
        val text = rawBytes.decodeToString()
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isXIncludeAware = false
            isExpandEntityReferences = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val doc = try {
            factory.newDocumentBuilder().parse(InputSource(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))))
        } catch (e: Exception) {
            throw BackupCenterException(BackupErrorCode.INVALID_INPUT, "Malformed XML settings file", e)
        }
        var removed = 0
        fun walkElement(node: org.w3c.dom.Node) {
            val children = node.childNodes
            val toRemove = mutableListOf<org.w3c.dom.Node>()
            for (i in 0 until children.length) {
                val child = children.item(i)
                if (child.nodeType == org.w3c.dom.Node.ELEMENT_NODE) {
                    val attrs = child.attributes
                    val nameAttr = attrs?.getNamedItem("name")?.nodeValue
                        ?: attrs?.getNamedItem("key")?.nodeValue
                        ?: child.nodeName
                    if (isSensitiveSettingKey(nameAttr)) {
                        toRemove += child
                        removed++
                    } else {
                        walkElement(child)
                    }
                }
            }
            for (victim in toRemove) {
                node.removeChild(victim)
            }
        }
        doc.documentElement?.let(::walkElement)
        if (removed == 0) {
            return ScrubbedBytesResult(rawBytes, 0)
        }
        val writer = StringWriter()
        val transformer = TransformerFactory.newInstance().apply {
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        }.newTransformer().apply {
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
        }
        transformer.transform(DOMSource(doc), StreamResult(writer))
        return ScrubbedBytesResult(writer.toString().toByteArray(Charsets.UTF_8), removed)
    }

    private fun wildcardMatchIgnoreCase(text: String, pattern: String): Boolean {
        var ti = 0
        var pi = 0
        var starIdx = -1
        var matchIdx = 0
        while (ti < text.length) {
            if (pi < pattern.length && (pattern[pi] == '?' || pattern[pi].equals(text[ti], ignoreCase = true))) {
                ti++
                pi++
            } else if (pi < pattern.length && pattern[pi] == '*') {
                starIdx = pi++
                matchIdx = ti
            } else if (starIdx != -1) {
                pi = starIdx + 1
                ti = ++matchIdx
            } else {
                return false
            }
        }
        while (pi < pattern.length && pattern[pi] == '*') pi++
        return pi == pattern.length
    }
}

/** Metadados de um arquivo descoberto em diretório local ou árvore SAF. */
internal data class SourceTreeEntry(
    val relativePath: String,
    val sizeBytes: Long,
    val mtimeEpochMs: Long,
    val openStream: () -> InputStream,
)

/** Abstração unificada de leitura/gravação entre `java.io.File` local e `ModuleDocuments` (SAF). */
internal class BackupStorageGateway(
    private val documents: ModuleDocuments?,
    private val workTempDir: File,
) {
    private fun requireDocs(): ModuleDocuments =
        documents ?: throw BackupCenterException(BackupErrorCode.SAF_UNAVAILABLE)

    fun listTreeFiles(
        rootUriOrPath: String,
        limits: BackupZipLimits,
        cancel: BackupCancellationToken,
    ): List<SourceTreeEntry> {
        cancel.throwIfCancelled()
        return if (BackupPathSafety.isContentUri(rootUriOrPath)) {
            listSafTreeFiles(rootUriOrPath.trim(), limits, cancel)
        } else {
            listLocalTreeFiles(rootUriOrPath, limits, cancel)
        }
    }

    private fun listLocalTreeFiles(
        rawPath: String,
        limits: BackupZipLimits,
        cancel: BackupCancellationToken,
    ): List<SourceTreeEntry> {
        val root = BackupPathSafety.requireSafeLocalRoot(rawPath, mustExist = true)
        val rootPath = root.toPath()
        if (Files.isRegularFile(rootPath, NOFOLLOW_LINKS)) {
            val attrs = Files.readAttributes(rootPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (attrs.size() > limits.maxFileBytes) {
                throw BackupCenterException(BackupErrorCode.ZIP_BOMB, root.name)
            }
            BackupPathSafety.validateRelativePath(root.name, limits.maxDepth)
            return listOf(
                SourceTreeEntry(
                    relativePath = root.name,
                    sizeBytes = attrs.size(),
                    mtimeEpochMs = attrs.lastModifiedTime().toMillis(),
                    openStream = { Files.newInputStream(rootPath, NOFOLLOW_LINKS) },
                ),
            )
        }
        if (!Files.isDirectory(rootPath, NOFOLLOW_LINKS)) {
            throw BackupCenterException(BackupErrorCode.INVALID_PATH, root.name)
        }
        val entries = mutableListOf<SourceTreeEntry>()
        var totalBytes = 0L
        Files.walk(rootPath).use { stream ->
            val iterator = stream.iterator()
            while (iterator.hasNext()) {
                cancel.throwIfCancelled()
                val current = iterator.next()
                if (current == rootPath) continue
                if (Files.isSymbolicLink(current)) {
                    throw BackupCenterException(BackupErrorCode.SYMLINK_REJECTED, current.fileName?.toString())
                }
                val rel = rootPath.relativize(current).joinToString("/")
                BackupPathSafety.validateRelativePath(rel, limits.maxDepth)
                val attrs = Files.readAttributes(current, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (attrs.isDirectory) continue
                if (!attrs.isRegularFile) continue
                val size = attrs.size()
                if (size < 0L || size > limits.maxFileBytes || size > limits.maxTotalBytes - totalBytes) {
                    throw BackupCenterException(BackupErrorCode.ZIP_BOMB, rel)
                }
                totalBytes += size
                if (entries.size >= limits.maxEntries) {
                    throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Too many entries")
                }
                val resolvedFile = current
                entries += SourceTreeEntry(
                    relativePath = rel,
                    sizeBytes = size,
                    mtimeEpochMs = attrs.lastModifiedTime().toMillis(),
                    openStream = { Files.newInputStream(resolvedFile, NOFOLLOW_LINKS) },
                )
            }
        }
        return entries.sortedBy { it.relativePath }
    }

    private fun listSafTreeFiles(
        rootUri: String,
        limits: BackupZipLimits,
        cancel: BackupCancellationToken,
    ): List<SourceTreeEntry> {
        val docs = requireDocs()
        val entries = mutableListOf<SourceTreeEntry>()
        var totalBytes = 0L

        fun walk(dirUri: String, prefix: String, depth: Int) {
            cancel.throwIfCancelled()
            if (depth > limits.maxDepth) {
                throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Directory depth limit exceeded")
            }
            val children = try {
                docs.list(dirUri)
            } catch (e: BackupCenterException) {
                throw e
            } catch (e: Exception) {
                throw BackupCenterException(BackupErrorCode.IO_ERROR, "Failed to list SAF directory", e)
            }
            for (doc in children.sortedBy { it.name }) {
                cancel.throwIfCancelled()
                val rel = if (prefix.isEmpty()) doc.name else "$prefix/${doc.name}"
                BackupPathSafety.validateRelativePath(rel, limits.maxDepth)
                if (doc.directory) {
                    walk(doc.uri, rel, depth + 1)
                } else {
                    val size = doc.size.coerceAtLeast(0L)
                    if (size > limits.maxFileBytes || size > limits.maxTotalBytes - totalBytes) {
                        throw BackupCenterException(BackupErrorCode.ZIP_BOMB, rel)
                    }
                    totalBytes += size
                    if (entries.size >= limits.maxEntries) {
                        throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Too many entries")
                    }
                    entries += SourceTreeEntry(
                        relativePath = rel,
                        sizeBytes = size,
                        mtimeEpochMs = 0L,
                        openStream = { docs.open(doc.uri) },
                    )
                }
            }
        }

        walk(rootUri, "", 1)
        return entries.sortedBy { it.relativePath }
    }

    /** Lista arquivos existentes em um diretório de destino (retorna lista vazia se o diretório local ainda não existir). */
    fun listExistingTargetFiles(
        targetUriOrPath: String,
        limits: BackupZipLimits,
        cancel: BackupCancellationToken,
    ): List<SourceTreeEntry> {
        cancel.throwIfCancelled()
        if (BackupPathSafety.isContentUri(targetUriOrPath)) {
            return listSafTreeFiles(targetUriOrPath.trim(), limits, cancel)
        }
        val root = BackupPathSafety.requireSafeLocalRoot(targetUriOrPath, mustExist = false)
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) {
            return emptyList()
        }
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) {
            throw BackupCenterException(BackupErrorCode.INVALID_PATH, "Target is not a directory")
        }
        return listLocalTreeFiles(root.path, limits, cancel)
    }

    /** Lista pacotes `.cdkbak` ou `.zip` diretamente filhos de um diretório local ou SAF. */
    fun listDirectArchiveSiblings(dirUriOrPath: String): List<Pair<String, String>> {
        if (BackupPathSafety.isContentUri(dirUriOrPath)) {
            val docs = documents ?: return emptyList()
            return runCatching {
                docs.list(dirUriOrPath.trim())
                    .filter { !it.directory && (it.name.endsWith(".cdkbak", true) || it.name.endsWith(".zip", true)) }
                    .map { it.name to it.uri }
            }.getOrDefault(emptyList())
        }
        val dir = runCatching { BackupPathSafety.requireSafeLocalRoot(dirUriOrPath, mustExist = true) }.getOrNull()
            ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles().orEmpty()
            .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) &&
                (it.name.endsWith(".cdkbak", true) || it.name.endsWith(".zip", true))
            }
            .sortedBy { it.name }
            .map { it.name to it.absolutePath }
    }

    /**
     * Disponibiliza um arquivo `.cdkbak`/`.zip` como `File` local para leitura via `ZipFile`.
     * Se for URI SAF, copia sob demanda para um arquivo temporário gerenciado e marca `deleteOnClose = true`.
     */
    fun acquireReadableArchiveFile(archiveUriOrPath: String): Pair<File, Boolean> {
        if (BackupPathSafety.isContentUri(archiveUriOrPath)) {
            val docs = requireDocs()
            Files.createDirectories(workTempDir.toPath())
            val imported = try {
                docs.importFile(archiveUriOrPath.trim())
            } catch (e: Exception) {
                throw BackupCenterException(BackupErrorCode.MISSING_BASE_SNAPSHOT, "SAF archive unavailable", e)
            }
            return imported to true
        }
        val local = BackupPathSafety.requireSafeLocalRoot(archiveUriOrPath, mustExist = false)
        if (!local.isFile) {
            throw BackupCenterException(BackupErrorCode.MISSING_BASE_SNAPSHOT, local.name)
        }
        return local to false
    }

    /** Publica um arquivo `.cdkbak`/`.zip` recém-construído e verificado no destino local ou SAF. */
    fun publishVerifiedArchive(
        stagedArchive: File,
        destinationDirUriOrPath: String,
        fileName: String,
        cancel: BackupCancellationToken,
    ): String {
        cancel.throwIfCancelled()
        BackupPathSafety.validateRelativePath(fileName, maxDepth = 1)
        if (BackupPathSafety.isContentUri(destinationDirUriOrPath)) {
            val docs = requireDocs()
            val dirUri = destinationDirUriOrPath.trim()
            val existing = runCatching { docs.list(dirUri) }.getOrElse {
                throw BackupCenterException(BackupErrorCode.IO_ERROR, "Cannot access SAF destination", it)
            }.firstOrNull { it.name == fileName }
            if (existing != null) throw BackupCenterException(BackupErrorCode.CONFIRMATION_REQUIRED, fileName)
            val createdUri = docs.create(dirUri, fileName, directory = false)
            try {
                docs.writeNew(createdUri).use { out ->
                    Files.newInputStream(stagedArchive.toPath(), NOFOLLOW_LINKS).use { input ->
                        copyWithCancel(input, out, cancel)
                    }
                }
            } catch (e: Exception) {
                runCatching { docs.delete(createdUri) }
                if (e is BackupCenterException) throw e
                throw BackupCenterException(BackupErrorCode.IO_ERROR, "Failed writing archive to SAF", e)
            }
            return createdUri
        }
        val destDir = BackupPathSafety.requireSafeLocalRoot(destinationDirUriOrPath, mustExist = false)
        Files.createDirectories(destDir.toPath())
        val finalFile = BackupPathSafety.resolveSafeChild(destDir, fileName, maxDepth = 1)
        if (Files.exists(finalFile.toPath(), NOFOLLOW_LINKS)) {
            throw BackupCenterException(BackupErrorCode.CONFIRMATION_REQUIRED, fileName)
        }
        val temp = Files.createTempFile(destDir.toPath(), ".cdk-", ".part")
        try {
            Files.newOutputStream(temp, NOFOLLOW_LINKS).use { out ->
                Files.newInputStream(stagedArchive.toPath(), NOFOLLOW_LINKS).use { input ->
                    copyWithCancel(input, out, cancel)
                }
            }
            cancel.throwIfCancelled()
            Files.move(temp, finalFile.toPath())
        } finally {
            Files.deleteIfExists(temp)
        }
        return finalFile.absolutePath
    }

    /** Grava um arquivo restaurado (a partir de `stagedFile`) no destino local ou SAF. */
    fun writeRestoredFile(
        targetRootUriOrPath: String,
        relativePath: String,
        stagedFile: File,
        mtimeEpochMs: Long,
        cancel: BackupCancellationToken,
    ) {
        cancel.throwIfCancelled()
        if (BackupPathSafety.isContentUri(targetRootUriOrPath)) {
            writeSafRestoredFile(targetRootUriOrPath.trim(), relativePath, stagedFile, cancel)
            return
        }
        val targetRoot = BackupPathSafety.requireSafeLocalRoot(targetRootUriOrPath, mustExist = false)
        Files.createDirectories(targetRoot.toPath())
        val destFile = BackupPathSafety.resolveSafeChild(targetRoot, relativePath)
        destFile.parentFile?.let { Files.createDirectories(it.toPath()) }
        val tmpSibling = BackupPathSafety.resolveSafeChild(
            targetRoot,
            if ('/' in relativePath) {
                relativePath.substringBeforeLast('/') + "/.restore-${java.util.UUID.randomUUID()}.tmp"
            } else {
                ".restore-${java.util.UUID.randomUUID()}.tmp"
            },
        )
        try {
            Files.newOutputStream(tmpSibling.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { out ->
                Files.newInputStream(stagedFile.toPath(), NOFOLLOW_LINKS).use { input ->
                    copyWithCancel(input, out, cancel)
                }
            }
            if (mtimeEpochMs > 0L) {
                runCatching {
                    Files.getFileAttributeView(tmpSibling.toPath(), BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                        ?.setTimes(FileTime.fromMillis(mtimeEpochMs), null, null)
                }
            }
            if (Files.exists(destFile.toPath(), NOFOLLOW_LINKS) && !destFile.canWrite()) {
                destFile.setWritable(true, true)
            }
            try {
                Files.move(tmpSibling.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmpSibling.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(tmpSibling.toPath()) }
        }
    }

    private fun writeSafRestoredFile(
        rootUri: String,
        relativePath: String,
        stagedFile: File,
        cancel: BackupCancellationToken,
    ) {
        val docs = requireDocs()
        val segments = BackupPathSafety.validateRelativePath(relativePath)
        var currentDirUri = rootUri
        for (i in 0 until segments.lastIndex) {
            cancel.throwIfCancelled()
            val dirName = segments[i]
            val existingDir = docs.list(currentDirUri).firstOrNull { it.name == dirName }
            currentDirUri = when {
                existingDir == null -> docs.create(currentDirUri, dirName, directory = true)
                existingDir.directory -> existingDir.uri
                else -> {
                    docs.delete(existingDir.uri)
                    docs.create(currentDirUri, dirName, directory = true)
                }
            }
        }
        val leafName = segments.last()
        docs.list(currentDirUri).firstOrNull { it.name == leafName }?.let { existing ->
            docs.delete(existing.uri)
        }
        val leafUri = docs.create(currentDirUri, leafName, directory = false)
        try {
            docs.writeNew(leafUri).use { out ->
                Files.newInputStream(stagedFile.toPath(), NOFOLLOW_LINKS).use { input ->
                    copyWithCancel(input, out, cancel)
                }
            }
        } catch (e: Exception) {
            runCatching { docs.delete(leafUri) }
            if (e is BackupCenterException) throw e
            throw BackupCenterException(BackupErrorCode.IO_ERROR, "Failed writing SAF file: $leafName", e)
        }
    }

    /** Remove um arquivo relativo no destino local ou SAF, limpando diretórios locais vazios residuais. */
    fun deleteTargetFile(
        targetRootUriOrPath: String,
        relativePath: String,
        cancel: BackupCancellationToken,
    ): Boolean {
        cancel.throwIfCancelled()
        if (BackupPathSafety.isContentUri(targetRootUriOrPath)) {
            val docs = requireDocs()
            val segments = BackupPathSafety.validateRelativePath(relativePath)
            var currentUri = targetRootUriOrPath.trim()
            for (i in 0 until segments.lastIndex) {
                val child = docs.list(currentUri).firstOrNull { it.directory && it.name == segments[i] }
                    ?: return false
                currentUri = child.uri
            }
            val leaf = docs.list(currentUri).firstOrNull { !it.directory && it.name == segments.last() }
                ?: return false
            return docs.delete(leaf.uri)
        }
        val targetRoot = BackupPathSafety.requireSafeLocalRoot(targetRootUriOrPath, mustExist = false)
        if (!targetRoot.exists()) return false
        val targetFile = BackupPathSafety.resolveSafeChild(targetRoot, relativePath)
        if (!Files.exists(targetFile.toPath(), NOFOLLOW_LINKS)) return false
        if (!targetFile.canWrite()) targetFile.setWritable(true, true)
        val deleted = Files.deleteIfExists(targetFile.toPath())
        var parent = targetFile.parentFile
        val normalizedRoot = targetRoot.canonicalFile
        while (parent != null && parent.canonicalFile != normalizedRoot) {
            val remaining = parent.listFiles()
            if (remaining != null && remaining.isEmpty()) {
                Files.deleteIfExists(parent.toPath())
                parent = parent.parentFile
            } else {
                break
            }
        }
        return deleted
    }

    /** Remove um arquivo `.cdkbak` local ou documento SAF. */
    fun deleteArchive(archiveUriOrPath: String): Boolean {
        if (BackupPathSafety.isContentUri(archiveUriOrPath)) {
            val docs = requireDocs()
            return docs.delete(archiveUriOrPath.trim())
        }
        val file = BackupPathSafety.requireSafeLocalRoot(archiveUriOrPath, mustExist = false)
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return false
        if (!file.canWrite()) {
            file.setWritable(true, true)
        }
        return Files.deleteIfExists(file.toPath())
    }

    fun setLocalArchiveReadOnly(archiveUriOrPath: String, readOnly: Boolean) {
        if (BackupPathSafety.isContentUri(archiveUriOrPath)) return
        val file = runCatching { BackupPathSafety.requireSafeLocalRoot(archiveUriOrPath, mustExist = false) }.getOrNull()
            ?: return
        if (!file.isFile) return
        runCatching {
            if (readOnly) {
                file.setReadOnly()
            } else {
                file.setWritable(true, true)
            }
        }
    }

    companion object {
        fun copyWithCancel(
            input: InputStream,
            output: OutputStream?,
            cancel: BackupCancellationToken,
            maxBytes: Long = Long.MAX_VALUE,
            onChunk: ((Long) -> Unit)? = null,
        ): Pair<Long, String> {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                cancel.throwIfCancelled()
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Stream exceeded maxBytes")
                }
                digest.update(buffer, 0, n)
                output?.write(buffer, 0, n)
                onChunk?.invoke(total)
            }
            return total to digest.digest().toHexLower()
        }

        fun readLimitedBytes(input: InputStream, maxBytes: Int, cancel: BackupCancellationToken): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                cancel.throwIfCancelled()
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw BackupCenterException(BackupErrorCode.ZIP_BOMB, "Entry exceeds byte limit")
                }
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }

        fun readPrefixBytes(input: InputStream, maxPrefix: Int): ByteArray {
            val buf = ByteArray(maxPrefix)
            var offset = 0
            while (offset < maxPrefix) {
                val n = input.read(buf, offset, maxPrefix - offset)
                if (n < 0) break
                offset += n
            }
            return if (offset == maxPrefix) buf else buf.copyOf(offset)
        }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

        fun sha256File(file: File, cancel: BackupCancellationToken = BackupCancellationToken.NONE): String =
            Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
                copyWithCancel(input, null, cancel).second
            }

        fun ByteArray.toHexLower(): String = buildString(size * 2) {
            for (b in this@toHexLower) {
                val v = b.toInt() and 0xFF
                append(HEX_DIGITS[v ushr 4])
                append(HEX_DIGITS[v and 0x0F])
            }
        }

        private const val HEX_DIGITS = "0123456789abcdef"
    }
}
