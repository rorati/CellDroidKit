package dev.celldroid.core.project

import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.license.NpdHeaderInspector
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.SelfInspector
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoParser
import java.io.File
import java.nio.ByteBuffer

/** Subtipo semântico inferido para empacotamento automático de uma pasta de projeto. */
enum class PkgFolderContentProfile(
    val contentType: Int,
    val defaultPackageType: Int,
    val prefersFinalized: Boolean = false,
) {
    GAME_OR_APP_EXEC(contentType = 0x05, defaultPackageType = 0x0E),
    HDD_GAME_PATCH(contentType = 0x05, defaultPackageType = 0x10),
    DISC_GAME_PATCH(contentType = 0x04, defaultPackageType = 0x10),
    GAME_DATA_DLC(contentType = 0x04, defaultPackageType = 0x0E),
    CLASSIC_1(contentType = 0x06, defaultPackageType = 0x0E),
    CLASSIC_2(contentType = 0x14, defaultPackageType = 0x0E),
    PORTABLE_MINIS(contentType = 0x0E, defaultPackageType = 0x0E),
    PORTABLE_REMASTER(contentType = 0x0F, defaultPackageType = 0x0E),
    MENU_WEB_LINK(contentType = 0x19, defaultPackageType = 0x0E, prefersFinalized = true),
    THEME_EDAT(contentType = 0x0D, defaultPackageType = 0x0E, prefersFinalized = true),
    AVATAR_EDAT(contentType = 0x10, defaultPackageType = 0x0E),
    CUSTOM_HDD_INSTALLER(contentType = 0x09, defaultPackageType = 0x0E),
}

enum class ContentIdSource {
    MANIFEST,
    PARAM_SFO,
    C00_PARAM_SFO,
    EBOOT_NPDRM,
    AUX_SELF_OR_SPRX,
    EDAT_HEADER,
    AUTO_GENERATED,
}

data class InferredFolderPkgMetadata(
    val contentProfile: PkgFolderContentProfile,
    val contentId: String,
    val contentIdSource: ContentIdSource,
    val title: String?,
    val titleId: String?,
    val category: String?,
    val appVer: String?,
    val packageVer: String?,
    val systemVer: String?,
    val contentType: Int,
    val packageType: Int,
    val installDirectory: String?,
    val hasNonNpdrmDiscEboot: Boolean,
    val hasRawElf64Eboot: Boolean,
    val hasC00Folder: Boolean,
    val hasTrophiesFolder: Boolean,
)

/**
 * Infere automaticamente Content ID, tipo de conteúdo/pacote, `InstallDirectory` e avisos
 * estruturais (`USRDIR/EBOOT.BIN` de disco, `C00/`, `TROPDIR/`) a partir de uma pasta local em O(1).
 */
object PkgFolderMetadataInferrer {
    private val EXEC_CATEGORIES = setOf("HG", "AV", "AM", "AP", "AT", "CB", "AS", "HM", "SF")
    private val INSTALL_DIR_SAFE = Regex("^[A-Za-z0-9._-]{10,63}$")
    private const val MAX_NPDRM_SCAN_FILES = 64

    fun infer(
        sourceDir: File,
        preloadedSfo: SfoDocument? = null,
        manifest: RepackManifest? = null,
    ): InferredFolderPkgMetadata {
        if (manifest?.isCustomPath == true || FolderValidator.detectProfile(sourceDir) == FolderProfile.CUSTOM_PATH) {
            val cid = manifest?.contentId?.takeIf(ContentIdGenerator::isValid)
                ?: ContentIdGenerator.generate("CUST00001", label = sourceDir.name)
            return InferredFolderPkgMetadata(
                contentProfile = PkgFolderContentProfile.CUSTOM_HDD_INSTALLER,
                contentId = cid,
                contentIdSource = if (manifest != null) ContentIdSource.MANIFEST else ContentIdSource.AUTO_GENERATED,
                title = sourceDir.name,
                titleId = ContentIdGenerator.extractTitleId(cid),
                category = null,
                appVer = null,
                packageVer = null,
                systemVer = null,
                contentType = manifest?.contentType ?: PkgFolderContentProfile.CUSTOM_HDD_INSTALLER.contentType,
                packageType = manifest?.packageType ?: PkgFolderContentProfile.CUSTOM_HDD_INSTALLER.defaultPackageType,
                installDirectory = manifest?.installDirectory,
                hasNonNpdrmDiscEboot = false,
                hasRawElf64Eboot = false,
                hasC00Folder = false,
                hasTrophiesFolder = false,
            )
        }

        val rootSfo = preloadedSfo ?: readSfoOrNull(File(sourceDir, "PARAM.SFO"))
        val c00Sfo = readSfoOrNull(File(sourceDir, "C00/PARAM.SFO"))
        val effectiveTitle = c00Sfo?.title?.takeIf { it.isNotBlank() } ?: rootSfo?.title?.takeIf { it.isNotBlank() }
        val category = rootSfo?.category?.trim()?.uppercase()
        val titleId = rootSfo?.titleId?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
            ?: ContentIdGenerator.sanitizeTitleId(sourceDir.name.take(9))
        val appVer = rootSfo?.appVer?.trim()?.takeIf { it.isNotEmpty() }
        val pkgVer = rootSfo?.version?.trim()?.takeIf { it.isNotEmpty() }
        val sysVer = rootSfo?.systemVer?.trim()?.takeIf { it.isNotEmpty() }

        val ebootFile = File(sourceDir, "USRDIR/EBOOT.BIN")
        val ebootInfo = if (ebootFile.isFile) {
            runCatching { SelfInspector.inspectFile(ebootFile) }.getOrNull()
        } else {
            null
        }
        val hasDiscSelfEboot = ebootInfo?.kind == BinaryKind.SELF &&
            !ebootInfo.isNpdrm &&
            category != null &&
            category != "DG"
        val hasRawElfEboot = ebootInfo?.kind == BinaryKind.ELF64

        val (resolvedCid, cidSource) = resolveContentId(
            sourceDir = sourceDir,
            manifest = manifest,
            rootSfo = rootSfo,
            c00Sfo = c00Sfo,
            ebootCid = ebootInfo?.npdrmContentId,
            titleId = titleId,
            title = effectiveTitle,
        )

        val profile = when (category) {
            "GD" -> if (appVer != null) PkgFolderContentProfile.DISC_GAME_PATCH else PkgFolderContentProfile.GAME_DATA_DLC
            "1P" -> PkgFolderContentProfile.CLASSIC_1
            "2P", "2G" -> PkgFolderContentProfile.CLASSIC_2
            "MN" -> PkgFolderContentProfile.PORTABLE_MINIS
            "PE" -> PkgFolderContentProfile.PORTABLE_REMASTER
            "WT" -> PkgFolderContentProfile.MENU_WEB_LINK
            in EXEC_CATEGORIES -> if (category == "HG" && appVer != null && appVer != "01.00") {
                PkgFolderContentProfile.HDD_GAME_PATCH
            } else {
                PkgFolderContentProfile.GAME_OR_APP_EXEC
            }
            else -> PkgFolderContentProfile.GAME_OR_APP_EXEC
        }

        val folderName = sourceDir.name.trim()
        val installDir = manifest?.installDirectory?.takeIf { it.isNotBlank() }
            ?: if (profile == PkgFolderContentProfile.GAME_DATA_DLC &&
                folderName.length > 9 &&
                INSTALL_DIR_SAFE.matches(folderName)
            ) {
                folderName
            } else {
                null
            }

        return InferredFolderPkgMetadata(
            contentProfile = profile,
            contentId = resolvedCid,
            contentIdSource = cidSource,
            title = effectiveTitle,
            titleId = titleId,
            category = category,
            appVer = appVer,
            packageVer = pkgVer,
            systemVer = sysVer,
            contentType = manifest?.contentType ?: profile.contentType,
            packageType = manifest?.packageType ?: profile.defaultPackageType,
            installDirectory = installDir,
            hasNonNpdrmDiscEboot = hasDiscSelfEboot,
            hasRawElf64Eboot = hasRawElfEboot,
            hasC00Folder = File(sourceDir, "C00").isDirectory,
            hasTrophiesFolder = File(sourceDir, "TROPDIR").isDirectory || File(sourceDir, "USRDIR/TROPDIR").isDirectory,
        )
    }

    /** Codifica o TLV `0x0A` (`TYPE_INSTALL_DIRECTORY`) alinhado a 4 bytes (mínimo 32 bytes). */
    fun encodeInstallDirectoryMetadata(directoryName: String): PkgMetadataEntry {
        val clean = directoryName.trim()
        val ascii = clean.toByteArray(Charsets.US_ASCII)
        require(ascii.isNotEmpty() && ascii.size < 64 && ascii.none { it == 0.toByte() || it == '/'.code.toByte() }) {
            "Nome de pasta de instalação inválido: $directoryName"
        }
        val paddedLen = maxOf(0x20, (ascii.size + 1 + 3) and 3.inv())
        val buf = ByteBuffer.allocate(paddedLen)
        buf.put(ascii)
        return PkgMetadataEntry(PkgMetadataEntry.TYPE_INSTALL_DIRECTORY, buf.array())
    }

    private fun resolveContentId(
        sourceDir: File,
        manifest: RepackManifest?,
        rootSfo: SfoDocument?,
        c00Sfo: SfoDocument?,
        ebootCid: String?,
        titleId: String,
        title: String?,
    ): Pair<String, ContentIdSource> {
        manifest?.contentId?.trim()?.takeIf(ContentIdGenerator::isValid)?.let {
            return it to ContentIdSource.MANIFEST
        }
        rootSfo?.getString("CONTENT_ID")?.trim()?.takeIf(ContentIdGenerator::isValid)?.let {
            return alignCidTitleId(it, titleId) to ContentIdSource.PARAM_SFO
        }
        c00Sfo?.getString("CONTENT_ID")?.trim()?.takeIf(ContentIdGenerator::isValid)?.let {
            return alignCidTitleId(it, titleId) to ContentIdSource.C00_PARAM_SFO
        }
        ebootCid?.trim()?.takeIf(ContentIdGenerator::isValid)?.let {
            return alignCidTitleId(it, titleId) to ContentIdSource.EBOOT_NPDRM
        }
        scanNpdrmFilesForContentId(sourceDir)?.let { (foundCid, source) ->
            return alignCidTitleId(foundCid, titleId) to source
        }
        return ContentIdGenerator.generate(titleId, label = title ?: sourceDir.name) to ContentIdSource.AUTO_GENERATED
    }

    private fun alignCidTitleId(rawCid: String, sanitizedTitleId: String): String =
        "${rawCid.substring(0, 7)}$sanitizedTitleId${rawCid.substring(16)}"

    private fun scanNpdrmFilesForContentId(root: File): Pair<String, ContentIdSource>? {
        var visited = 0
        val queue = ArrayDeque<File>()
        queue.add(root)
        while (queue.isNotEmpty() && visited < MAX_NPDRM_SCAN_FILES) {
            val current = queue.removeFirst()
            val children = current.listFiles()?.sortedBy { it.name } ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    queue.addLast(child)
                    continue
                }
                val ext = child.extension.lowercase()
                if (ext !in setOf("edat", "sdat", "self", "sprx")) continue
                visited++
                if (ext == "edat" || ext == "sdat") {
                    val cid = NpdHeaderInspector.inspectFileOrNull(child)?.contentId
                    if (ContentIdGenerator.isValid(cid)) return cid!! to ContentIdSource.EDAT_HEADER
                } else {
                    val cid = runCatching { SelfInspector.inspectFile(child).npdrmContentId }.getOrNull()
                    if (ContentIdGenerator.isValid(cid)) return cid!! to ContentIdSource.AUX_SELF_OR_SPRX
                }
                if (visited >= MAX_NPDRM_SCAN_FILES) break
            }
        }
        return null
    }

    private fun readSfoOrNull(file: File): SfoDocument? =
        if (file.isFile && file.length() <= 1024L * 1024L) {
            runCatching { SfoParser.parse(file.readBytes()) }.getOrNull()
        } else {
            null
        }
}
