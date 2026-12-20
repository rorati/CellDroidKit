package dev.celldroid.kit.storage

import android.os.Environment
import java.io.File

/** Subpastas dedicadas dentro da pasta do PKG Studio na raiz do armazenamento interno. */
enum class PkgStudioSubdir(val dirName: String) {
    PACKAGES("Packages"),
    EXTRACTED("Extracted"),
    FAT32("FAT32"),
    SFO("SFO"),
    PROJECTS("Projects"),
    MEDIA("Media"),
    LOGS("Logs"),
    LICENSES("Licenses"),
}

/** Subpastas dedicadas dentro da pasta do ISO Tools na raiz do armazenamento interno. */
enum class IsoToolsSubdir(val dirName: String) {
    ISOS("ISOs"),
    EXTRACTED("Extracted"),
    FAT32("FAT32"),
    CONVERTED("Converted"),
    SIDECARS("Sidecars"),
}

/** Subpastas dedicadas dentro da pasta do Save Tools na raiz do armazenamento interno. */
enum class SaveToolsSubdir(val dirName: String) {
    BACKUPS("Backups"),
    EXPORTED("Exportados"),
    CARDS("Cartoes"),
    PATCHES("Patches"),
}

/**
 * Estrutura padrão de pastas do CellDroidKit na raiz do armazenamento interno (`/CellDroidKit`),
 * separando subpastas próprias para cada ferramenta incluída no app ou módulo externo.
 */
object CellDroidWorkspaceDirs {
    const val ROOT_DIR_NAME = "CellDroidKit"
    const val LEGACY_DOWNLOAD_SUBPATH = "/Download/CellDroidKit"
    const val PKG_STUDIO_DIR_NAME = "PKG Studio"
    const val ISO_TOOLS_DIR_NAME = "ISO Tools"
    const val SAVE_TOOLS_DIR_NAME = "Save Tools"
    const val MODULES_DIR_NAME = "Modules"

    private const val FALLBACK_STORAGE_ROOT = "/storage/emulated/0"

    fun externalStorageRoot(): File =
        runCatching { Environment.getExternalStorageDirectory() }
            .getOrNull()
            ?.takeIf { it.path.isNotBlank() }
            ?: File(FALLBACK_STORAGE_ROOT)

    fun defaultRootDir(): File = File(externalStorageRoot(), ROOT_DIR_NAME)

    fun sanitizeDirName(name: String): String {
        val cleaned = buildString(name.length) {
            for (ch in name.trim()) {
                if (ch in setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|', '\u0000')) {
                    append('_')
                } else {
                    append(ch)
                }
            }
        }.trim().trim('.')
        return cleaned.ifBlank { "Tool" }
    }

    fun toolDir(rootDir: File, toolName: String): File = File(rootDir, sanitizeDirName(toolName))

    fun pkgStudioDir(rootDir: File): File = File(rootDir, PKG_STUDIO_DIR_NAME)

    fun pkgStudioSubdir(rootDir: File, subdir: PkgStudioSubdir): File =
        File(pkgStudioDir(rootDir), subdir.dirName)

    fun ensurePkgStudioSubdir(rootDir: File, subdir: PkgStudioSubdir): File =
        pkgStudioSubdir(rootDir, subdir).apply { mkdirs() }

    fun isoToolsDir(rootDir: File): File = File(rootDir, ISO_TOOLS_DIR_NAME)

    fun isoToolsSubdir(rootDir: File, subdir: IsoToolsSubdir): File =
        File(isoToolsDir(rootDir), subdir.dirName)

    fun ensureIsoToolsSubdir(rootDir: File, subdir: IsoToolsSubdir): File =
        isoToolsSubdir(rootDir, subdir).apply { mkdirs() }

    fun saveToolsDir(rootDir: File): File = File(rootDir, SAVE_TOOLS_DIR_NAME)

    fun saveToolsSubdir(rootDir: File, subdir: SaveToolsSubdir): File =
        File(saveToolsDir(rootDir), subdir.dirName)

    fun ensureSaveToolsSubdir(rootDir: File, subdir: SaveToolsSubdir): File =
        saveToolsSubdir(rootDir, subdir).apply { mkdirs() }

    fun moduleOutputDir(rootDir: File, moduleId: String): File =
        File(File(rootDir, MODULES_DIR_NAME), sanitizeDirName(moduleId))

    fun ensureWorkspaceStructure(rootDir: File): Boolean = runCatching {
        if (!rootDir.isDirectory && !rootDir.mkdirs()) return false
        val studioDir = pkgStudioDir(rootDir)
        if (!studioDir.isDirectory && !studioDir.mkdirs()) return false
        for (subdir in PkgStudioSubdir.entries) {
            val child = pkgStudioSubdir(rootDir, subdir)
            if (!child.isDirectory && !child.mkdirs()) return false
        }
        val isoDir = isoToolsDir(rootDir)
        if (!isoDir.isDirectory && !isoDir.mkdirs()) return false
        for (subdir in IsoToolsSubdir.entries) {
            val child = isoToolsSubdir(rootDir, subdir)
            if (!child.isDirectory && !child.mkdirs()) return false
        }
        val saveDir = saveToolsDir(rootDir)
        if (!saveDir.isDirectory && !saveDir.mkdirs()) return false
        for (subdir in SaveToolsSubdir.entries) {
            val child = saveToolsSubdir(rootDir, subdir)
            if (!child.isDirectory && !child.mkdirs()) return false
        }
        val modulesDir = File(rootDir, MODULES_DIR_NAME)
        if (!modulesDir.isDirectory && !modulesDir.mkdirs()) return false
        true
    }.getOrDefault(false)

    fun migrateLegacyDefaultOutputDir(path: String): String {
        val trimmed = path.trim().trimEnd('/')
        if (trimmed.isEmpty()) return defaultRootDir().absolutePath
        if (trimmed.endsWith(LEGACY_DOWNLOAD_SUBPATH, ignoreCase = true)) {
            val prefix = trimmed.dropLast(LEGACY_DOWNLOAD_SUBPATH.length)
            return if (prefix.isBlank()) {
                defaultRootDir().absolutePath
            } else {
                File(prefix, ROOT_DIR_NAME).path
            }
        }
        return path.trim()
    }
}
