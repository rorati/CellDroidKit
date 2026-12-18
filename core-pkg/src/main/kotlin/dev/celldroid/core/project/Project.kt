package dev.celldroid.core.project

import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoParser
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

/**
 * Manifesto de reempacotamento salvo como `.celldroid.json` (com leitura legada de `.pkgstudio.json`)
 * na raiz da pasta extraída. Preserva os parâmetros do pacote original para um reempacotamento fiel.
 */
@Serializable
data class RepackManifest(
    val contentId: String,
    val contentType: Int = 0x05,
    val drmType: Int = 0x03,
    val packageType: Int = 0x0E,
    val pkgType: Int = 0x0001,
    val isFinalized: Boolean = false,
    val isCustomPath: Boolean = false,
    val installDirectory: String? = null,
    /** Flags por caminho relativo (separador `/`, relativo à raiz da pasta extraída). */
    val itemFlags: Map<String, Int> = emptyMap(),
) {
    fun toJson(): String = JSON.encodeToString(this)

    fun writeTo(folder: File): File {
        val f = File(folder, FILE_NAME)
        f.writeText(toJson(), Charsets.UTF_8)
        return f
    }

    companion object {
        const val FILE_NAME = ".celldroid.json"
        const val LEGACY_FILE_NAME = ".pkgstudio.json"

        val JSON = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun fromJson(text: String): RepackManifest = JSON.decodeFromString(serializer(), text)

        fun readFrom(folder: File): RepackManifest? {
            val primary = File(folder, FILE_NAME)
            if (primary.isFile) {
                return runCatching { fromJson(primary.readText(Charsets.UTF_8)) }.getOrNull()
            }
            val legacy = File(folder, LEGACY_FILE_NAME)
            if (legacy.isFile) {
                return runCatching { fromJson(legacy.readText(Charsets.UTF_8)) }.getOrNull()
            }
            return null
        }
    }
}

/** Perfil de estrutura da pasta de origem. */
enum class FolderProfile(val label: String) {
    /** Conteúdo instalável padrão: `PARAM.SFO` obrigatório na raiz. */
    STANDARD("Perfil Padrão"),

    /** Instalação em caminho customizado do HD interno (`dev_hdd0/...`). */
    CUSTOM_PATH("Caminho Customizado (HD interno)"),
}

enum class ValidationSeverity { ERROR, WARNING, INFO }

data class ValidationIssue(val severity: ValidationSeverity, val message: String, val path: String? = null)

data class FolderValidationResult(
    val profile: FolderProfile,
    val issues: List<ValidationIssue>,
    val sfo: SfoDocument?,
    val fileCount: Int,
    val directoryCount: Int,
    val totalBytes: Long,
) {
    val isValid: Boolean get() = issues.none { it.severity == ValidationSeverity.ERROR }
    val errors: List<ValidationIssue> get() = issues.filter { it.severity == ValidationSeverity.ERROR }
}

internal data class ScannedFolderEntry(
    val file: File,
    val relPath: String,
    val isDirectory: Boolean,
    val size: Long,
)

internal data class FolderScanResult(
    val validation: FolderValidationResult,
    val entries: List<ScannedFolderEntry>,
)

/** Valida uma pasta de origem antes do empacotamento. */
object FolderValidator {
    const val CUSTOM_ROOT = "dev_hdd0"
    private val CONTENT_ID = Regex("^[A-Z0-9]{6}-[A-Z0-9]{9}_[0-9]{2}-[A-Z0-9_]{16}$")

    /** Detecta o perfil: `dev_hdd0/` na raiz indica Caminho Customizado. */
    fun detectProfile(folder: File): FolderProfile =
        if (File(folder, CUSTOM_ROOT).isDirectory) FolderProfile.CUSTOM_PATH else FolderProfile.STANDARD

    fun isValidContentId(contentId: String): Boolean = CONTENT_ID.matches(contentId)

    fun validate(folder: File, profile: FolderProfile = detectProfile(folder), contentId: String? = null): FolderValidationResult =
        scan(folder, profile, contentId, collectEntries = false).validation

    internal fun scan(
        folder: File,
        profile: FolderProfile = detectProfile(folder),
        contentId: String? = null,
        collectEntries: Boolean = true,
    ): FolderScanResult {
        val issues = ArrayList<ValidationIssue>()
        if (!folder.isDirectory) {
            issues += ValidationIssue(ValidationSeverity.ERROR, "Pasta de origem não encontrada")
            return FolderScanResult(FolderValidationResult(profile, issues, null, 0, 0, 0), emptyList())
        }
        val entries = if (collectEntries) ArrayList<ScannedFolderEntry>() else mutableListOf()
        var files = 0
        var dirs = 0
        var bytes = 0L
        var hasCustomFiles = false
        var hasCustomRoot = false
        var hasSfo = false
        var hasIcon = false
        fun shouldCollect(rel: String, isDir: Boolean): Boolean =
            collectEntries && (profile != FolderProfile.CUSTOM_PATH ||
                (if (isDir) rel == CUSTOM_ROOT || rel.startsWith("$CUSTOM_ROOT/") else rel.startsWith("$CUSTOM_ROOT/")))

        fun visit(dir: File, prefix: String) {
            val children = dir.listFiles()
            if (children == null) {
                issues += ValidationIssue(ValidationSeverity.ERROR, "Não foi possível listar a pasta", prefix)
                return
            }
            if (collectEntries && children.size > 1) children.sortBy { it.name }
            for (child in children) {
                if (prefix.isEmpty() && (child.name == RepackManifest.FILE_NAME || child.name == RepackManifest.LEGACY_FILE_NAME)) continue
                val rel = prefix + child.name
                if (rel.toByteArray(Charsets.UTF_8).size > 255) {
                    issues += ValidationIssue(ValidationSeverity.WARNING, "Caminho muito longo", rel)
                }
                if (profile == FolderProfile.CUSTOM_PATH && prefix.isEmpty() && rel != CUSTOM_ROOT && rel != "PARAM.SFO") {
                    issues += ValidationIssue(ValidationSeverity.WARNING, "Item fora de dev_hdd0/ será ignorado", rel)
                }
                val attrs = runCatching { Files.readAttributes(child.toPath(), BasicFileAttributes::class.java) }.getOrNull()
                if (attrs?.isDirectory ?: child.isDirectory) {
                    dirs++
                    if (rel == CUSTOM_ROOT) hasCustomRoot = true
                    if (shouldCollect(rel, isDir = true)) {
                        entries += ScannedFolderEntry(child, rel, isDirectory = true, size = 0L)
                    }
                    visit(child, "$rel/")
                } else if (attrs?.isRegularFile ?: child.isFile) {
                    val size = attrs?.size() ?: child.length()
                    files++
                    bytes += size
                    if (shouldCollect(rel, isDir = false)) {
                        entries += ScannedFolderEntry(child, rel, isDirectory = false, size = size)
                    }
                    if (rel.startsWith("$CUSTOM_ROOT/")) hasCustomFiles = true
                    if (rel == "PARAM.SFO") hasSfo = true
                    if (rel == "ICON0.PNG") hasIcon = true
                }
            }
        }
        visit(folder, "")

        val sfoFile = File(folder, "PARAM.SFO")
        var sfo: SfoDocument? = null
        if (hasSfo) {
            sfo = runCatching { SfoParser.parse(sfoFile.readBytes()) }.getOrElse {
                issues += ValidationIssue(ValidationSeverity.ERROR, "PARAM.SFO inválido: ${it.message}", "PARAM.SFO")
                null
            }
        }

        when (profile) {
            FolderProfile.STANDARD -> {
                if (!hasSfo) {
                    issues += ValidationIssue(ValidationSeverity.ERROR, "PARAM.SFO obrigatório na raiz da pasta", "PARAM.SFO")
                }
                if (sfo != null && sfo.titleId.isNullOrBlank()) {
                    issues += ValidationIssue(ValidationSeverity.WARNING, "PARAM.SFO sem ID do título", "PARAM.SFO")
                }
                if (!hasIcon) {
                    issues += ValidationIssue(ValidationSeverity.INFO, "ICON0.PNG ausente (ícone não será exibido)", "ICON0.PNG")
                }
            }
            FolderProfile.CUSTOM_PATH -> {
                if (!hasCustomRoot) {
                    issues += ValidationIssue(ValidationSeverity.ERROR, "Pasta dev_hdd0/ obrigatória no Caminho Customizado", CUSTOM_ROOT)
                } else if (!hasCustomFiles) {
                    issues += ValidationIssue(ValidationSeverity.ERROR, "dev_hdd0/ não contém arquivos", CUSTOM_ROOT)
                }
            }
        }
        if (contentId != null && !isValidContentId(contentId)) {
            issues += ValidationIssue(ValidationSeverity.ERROR, "Content ID inválido (formato XX0000-XXXXXXXXX_00-XXXXXXXXXXXXXXXX)")
        }
        if (files == 0) issues += ValidationIssue(ValidationSeverity.ERROR, "A pasta não contém arquivos")
        return FolderScanResult(FolderValidationResult(profile, issues, sfo, files, dirs, bytes), entries)
    }
}
