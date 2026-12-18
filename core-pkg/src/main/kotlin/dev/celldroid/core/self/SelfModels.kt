package dev.celldroid.core.self

class SelfFormatException(message: String) : IllegalArgumentException(message)

enum class BinaryKind(val displayName: String) {
    FSELF("FSELF (Desenvolvimento)"),
    SELF("SELF (Assinado)"),
    ELF64("ELF64 PPC64/SPU"),
    UNKNOWN("Formato não reconhecido"),
}

data class SelfBuildOptions(
    val npdrm: Boolean = false,
    val contentId: String? = null,
    val drmType: Int = DEFAULT_DRM_TYPE,
    val appType: Int = DEFAULT_APP_TYPE,
) {
    companion object {
        const val DEFAULT_DRM_TYPE = 2
        const val DEFAULT_APP_TYPE = 1
    }
}

data class SelfSectionInfo(
    val index: Int,
    val offset: Long,
    val size: Long,
    val compressed: Boolean,
    val encrypted: Boolean,
)

data class SelfControlInfo(
    val blockType: Int,
    val size: Int,
    val hasNext: Boolean,
    val digest1Hex: String? = null,
    val digest2Hex: String? = null,
    val npdrmContentId: String? = null,
    val npdrmDrmType: Int? = null,
    val npdrmAppType: Int? = null,
)

data class BinaryInspection(
    val kind: BinaryKind,
    val totalSize: Long,
    val isTruncatedPrefix: Boolean,
    val headerLength: Long? = null,
    val elfFileSize: Long? = null,
    val flags: Int? = null,
    val metadataOffset: Long? = null,
    val authId: Long? = null,
    val vendorId: Int? = null,
    val selfType: Int? = null,
    val appVersion: Long? = null,
    val elfMachine: Int? = null,
    val elfType: Int? = null,
    val entryPoint: Long? = null,
    val programHeaderCount: Int = 0,
    val sectionHeaderCount: Int = 0,
    val sections: List<SelfSectionInfo> = emptyList(),
    val controlInfos: List<SelfControlInfo> = emptyList(),
    val npdrmContentId: String? = null,
    val elfDigestHex: String? = null,
    val elfDigestVerified: Boolean? = null,
    val elfMachineLabel: String = "Desconhecida",
    val elfTypeLabel: String = "Desconhecido",
    val selfTypeLabel: String? = null,
) {
    val isValidBinary: Boolean get() = kind != BinaryKind.UNKNOWN
    val isFself: Boolean get() = kind == BinaryKind.FSELF
    val isNpdrm: Boolean get() = controlInfos.any { it.blockType == 3 } || !npdrmContentId.isNullOrBlank()
}

data class FselfExtractResult(
    val elfSize: Long,
    val decompressedSections: Int,
    val usedZlib: Boolean,
    val reconstructedFromSections: Boolean,
)
