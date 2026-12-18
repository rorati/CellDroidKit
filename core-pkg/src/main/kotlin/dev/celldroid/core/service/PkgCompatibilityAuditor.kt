package dev.celldroid.core.service

import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.format.PkgRevision
import dev.celldroid.core.self.BinaryInspection
import dev.celldroid.core.self.BinaryKind

enum class AuditSeverity {
    OK,
    WARNING,
    ERROR,
}

data class PkgAuditCheck(
    val title: String,
    val detail: String,
    val severity: AuditSeverity,
    val code: String = "",
)

data class PkgCompatibilityAudit(
    val overallSeverity: AuditSeverity,
    val headline: String,
    val minSystemVersion: String?,
    val appVersion: String?,
    val executableSummary: String?,
    val exceedsFat32SingleFile: Boolean,
    val checks: List<PkgAuditCheck>,
)

/**
 * Auditoria estrutural pré-instalação de um pacote inspecionado em O(1).
 */
object PkgCompatibilityAuditor {

    fun audit(
        inspection: PkgInspection,
        ebootInspection: BinaryInspection? = null,
    ): PkgCompatibilityAudit {
        val checks = ArrayList<PkgAuditCheck>(6)
        val sfo = inspection.sfo
        val minSysVer = sfo?.getString("PS3_SYSTEM_VER")?.trim()?.takeIf { it.isNotEmpty() }
            ?: sfo?.systemVer?.trim()?.takeIf { it.isNotEmpty() }
        val appVer = sfo?.appVer?.trim()?.takeIf { it.isNotEmpty() }
        val category = sfo?.category?.trim()?.uppercase().orEmpty()

        // 1. Modo / Revisão do pacote
        when (inspection.header.revisionKind) {
            PkgRevision.RETAIL -> checks += PkgAuditCheck(
                title = "Modo Finalizado",
                detail = "Assinatura AES-CTR/CMAC compatível com HAN, HEN e CFW.",
                severity = AuditSeverity.OK,
                code = CODE_MODE_FINALIZED,
            )
            PkgRevision.DEBUG -> checks += PkgAuditCheck(
                title = "Modo Padrão",
                detail = "Pacote de desenvolvimento compatível com HEN e CFW (não instala em HAN puro).",
                severity = AuditSeverity.OK,
                code = CODE_MODE_STANDARD,
            )
            PkgRevision.UNKNOWN -> checks += PkgAuditCheck(
                title = "Revisão desconhecida",
                detail = "Revisão de cabeçalho 0x${inspection.header.revision.toString(16)} não reconhecida.",
                severity = AuditSeverity.ERROR,
                code = CODE_MODE_UNKNOWN,
            )
        }

        // 2. Metadados PARAM.SFO
        when {
            sfo != null -> {
                val tid = sfo.titleId?.trim().orEmpty()
                val label = buildString {
                    append(sfo.title?.trim()?.takeIf { it.isNotEmpty() } ?: "Sem título")
                    if (tid.isNotEmpty()) append(" · $tid")
                    if (!appVer.isNullOrEmpty()) append(" · v$appVer")
                }
                checks += PkgAuditCheck(
                    title = "PARAM.SFO íntegro",
                    detail = label,
                    severity = AuditSeverity.OK,
                    code = CODE_SFO_OK,
                )
            }
            inspection.isCustomPath -> checks += PkgAuditCheck(
                title = "Caminho customizado (HDD)",
                detail = "Pacote direcionado a pastas internas sem exigir PARAM.SFO.",
                severity = AuditSeverity.WARNING,
                code = CODE_CUSTOM_PATH,
            )
            inspection.contentType in setOf(0x0B, 0x0D, 0x10) -> checks += PkgAuditCheck(
                title = "Pacote atômico sem PARAM.SFO",
                detail = "Pacote de licença, avatar ou tema assinado não exige PARAM.SFO.",
                severity = AuditSeverity.OK,
                code = CODE_ATOMIC_NO_SFO,
            )
            else -> checks += PkgAuditCheck(
                title = "PARAM.SFO ausente ou inválido",
                detail = "Pacotes padrão exigem PARAM.SFO válido na raiz para instalar corretamente.",
                severity = AuditSeverity.ERROR,
                code = CODE_SFO_MISSING,
            )
        }

        // 3. Firmware mínimo
        if (minSysVer != null) {
            checks += PkgAuditCheck(
                title = "Versão mínima de sistema",
                detail = "Exige sistema ${formatSystemVersion(minSysVer)} ($minSysVer) ou superior.",
                severity = AuditSeverity.OK,
                code = CODE_MIN_SYS_VER,
            )
        }

        // 4. Executável EBOOT.BIN
        val ebootItem = inspection.items.firstOrNull {
            !it.isDirectory && it.path.equals("USRDIR/EBOOT.BIN", ignoreCase = true)
        }
        val executableSummary: String? = if (ebootItem != null) {
            if (category == "GD") {
                checks += PkgAuditCheck(
                    title = "Dados de jogo com EBOOT.BIN",
                    detail = "Categoria GD com USRDIR/EBOOT.BIN: verifique se é uma atualização real ou se a categoria deveria ser HG.",
                    severity = AuditSeverity.WARNING,
                    code = CODE_GD_HAS_EBOOT,
                )
            }
            when (ebootInspection?.kind) {
                BinaryKind.FSELF -> {
                    if (ebootInspection.elfDigestVerified == false) {
                        checks += PkgAuditCheck(
                            title = "EBOOT.BIN com digest inválido",
                            detail = "FSELF detectado, mas o digest SHA-1 do ELF interno não confere.",
                            severity = AuditSeverity.ERROR,
                            code = CODE_EBOOT_BAD_DIGEST,
                        )
                        "FSELF (digest divergente)"
                    } else {
                        val suffix = if (ebootInspection.isNpdrm) "FSELF NPDRM" else "FSELF"
                        checks += PkgAuditCheck(
                            title = "Executável $suffix pronto",
                            detail = "USRDIR/EBOOT.BIN (${ebootInspection.elfMachineLabel}) validado para HEN/CFW.",
                            severity = AuditSeverity.OK,
                            code = if (ebootInspection.isNpdrm) CODE_EBOOT_FSELF_NPDRM else CODE_EBOOT_FSELF,
                        )
                        "$suffix · ${ebootInspection.elfMachineLabel}"
                    }
                }
                BinaryKind.SELF -> {
                    if (!ebootInspection.isNpdrm && category.isNotEmpty() && category != "DG" && !inspection.isCustomPath) {
                        checks += PkgAuditCheck(
                            title = "EBOOT.BIN de disco em pacote instalável",
                            detail = "USRDIR/EBOOT.BIN está no formato SELF de disco (sem bloco NPDRM) e pode não iniciar pela pasta game/.",
                            severity = AuditSeverity.WARNING,
                            code = CODE_EBOOT_DISC_SELF,
                        )
                    } else {
                        checks += PkgAuditCheck(
                            title = "Executável SELF assinado",
                            detail = "USRDIR/EBOOT.BIN no formato SELF (${ebootInspection.elfMachineLabel}).",
                            severity = AuditSeverity.OK,
                            code = CODE_EBOOT_SELF,
                        )
                    }
                    "SELF · ${ebootInspection.elfMachineLabel}"
                }
                BinaryKind.ELF64 -> {
                    checks += PkgAuditCheck(
                        title = "EBOOT.BIN não convertido",
                        detail = "O arquivo está em ELF64 bruto; converta para FSELF antes de instalar no console.",
                        severity = AuditSeverity.WARNING,
                        code = CODE_EBOOT_ELF64,
                    )
                    "ELF64 bruto (requer FSELF)"
                }
                BinaryKind.UNKNOWN -> {
                    checks += PkgAuditCheck(
                        title = "EBOOT.BIN não identificado",
                        detail = "Cabeçalho do executável não reconhecido ou formato corrompido.",
                        severity = AuditSeverity.WARNING,
                        code = CODE_EBOOT_UNKNOWN,
                    )
                    "Binário desconhecido"
                }
                null -> {
                    checks += PkgAuditCheck(
                        title = "EBOOT.BIN presente",
                        detail = "USRDIR/EBOOT.BIN encontrado (${ebootItem.size} bytes).",
                        severity = AuditSeverity.OK,
                        code = CODE_EBOOT_PRESENT,
                    )
                    "Presente (${ebootItem.size} B)"
                }
            }
        } else {
            val expectsExecutable = category.startsWith("HG") ||
                category.startsWith("DG") ||
                category.startsWith("AP") ||
                category.startsWith("HM")
            if (expectsExecutable && !inspection.isCustomPath) {
                checks += PkgAuditCheck(
                    title = "Sem USRDIR/EBOOT.BIN",
                    detail = "Categoria $category sem EBOOT.BIN; verifique se é apenas atualização/dados ou pacote incompleto.",
                    severity = AuditSeverity.WARNING,
                    code = CODE_EBOOT_MISSING,
                )
            } else if (!inspection.isCustomPath) {
                checks += PkgAuditCheck(
                    title = "Sem executável principal",
                    detail = "Pacote de conteúdo, mídia, dados ou tema sem EBOOT.BIN.",
                    severity = AuditSeverity.OK,
                    code = CODE_NO_EXEC_EXPECTED,
                )
            }
            null
        }

        // 5. Ícone e mídia
        if (inspection.icon0 != null) {
            checks += PkgAuditCheck(
                title = "Ícone presente",
                detail = if (inspection.pic1 != null) "ICON0.PNG e PIC1.PNG disponíveis." else "ICON0.PNG disponível.",
                severity = AuditSeverity.OK,
                code = if (inspection.pic1 != null) CODE_ICON_AND_PIC1 else CODE_ICON_ONLY,
            )
        } else if (!inspection.isCustomPath && inspection.contentType !in setOf(0x0B, 0x0D, 0x10)) {
            checks += PkgAuditCheck(
                title = "Sem ICON0.PNG",
                detail = "Nenhum ícone personalizado foi incluído; o sistema exibirá ícone padrão.",
                severity = AuditSeverity.WARNING,
                code = CODE_ICON_MISSING,
            )
        }

        // 5b. Recursos opcionais detectados (C00 / TROPDIR)
        if (inspection.hasC00) {
            checks += PkgAuditCheck(
                title = "Pasta C00 incluída",
                detail = "Contém conteúdo ou ativação complementar na subpasta C00/.",
                severity = AuditSeverity.OK,
                code = CODE_C00_PRESENT,
            )
        }
        if (inspection.hasTropdir) {
            checks += PkgAuditCheck(
                title = "Troféus incluídos",
                detail = "Contém conjunto de troféus (TROPDIR/).",
                severity = AuditSeverity.OK,
                code = CODE_TROPDIR_PRESENT,
            )
        }

        // 6. Compatibilidade FAT32
        val exceedsFat32 = !inspection.isSplit && inspection.sourceSize > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE
        when {
            inspection.isSplit -> checks += PkgAuditCheck(
                title = "Divisão FAT32 ativa",
                detail = "Conjunto dividido em ${inspection.partCount} partes compatíveis com pendrive FAT32.",
                severity = AuditSeverity.OK,
                code = CODE_FAT32_SPLIT,
            )
            exceedsFat32 -> checks += PkgAuditCheck(
                title = "Maior que 4 GiB",
                detail = "Excede o limite do FAT32 em arquivo único; use Dividir FAT32 antes de copiar para USB FAT32.",
                severity = AuditSeverity.WARNING,
                code = CODE_FAT32_EXCEEDS,
            )
            else -> checks += PkgAuditCheck(
                title = "Compatível com FAT32",
                detail = "Tamanho inferior a 4 GiB; pode ser copiado diretamente em arquivo único.",
                severity = AuditSeverity.OK,
                code = CODE_FAT32_OK,
            )
        }

        val overall = when {
            checks.any { it.severity == AuditSeverity.ERROR } -> AuditSeverity.ERROR
            checks.any { it.severity == AuditSeverity.WARNING } -> AuditSeverity.WARNING
            else -> AuditSeverity.OK
        }
        val headline = when (overall) {
            AuditSeverity.OK -> "Pronto para uso"
            AuditSeverity.WARNING -> "Atenção recomendada"
            AuditSeverity.ERROR -> "Problemas detectados"
        }

        return PkgCompatibilityAudit(
            overallSeverity = overall,
            headline = headline,
            minSystemVersion = minSysVer,
            appVersion = appVer,
            executableSummary = executableSummary,
            exceedsFat32SingleFile = exceedsFat32,
            checks = checks,
        )
    }

    const val CODE_MODE_FINALIZED = "MODE_FINALIZED"
    const val CODE_MODE_STANDARD = "MODE_STANDARD"
    const val CODE_MODE_UNKNOWN = "MODE_UNKNOWN"
    const val CODE_SFO_OK = "SFO_OK"
    const val CODE_CUSTOM_PATH = "CUSTOM_PATH"
    const val CODE_ATOMIC_NO_SFO = "ATOMIC_NO_SFO"
    const val CODE_SFO_MISSING = "SFO_MISSING"
    const val CODE_MIN_SYS_VER = "MIN_SYS_VER"
    const val CODE_GD_HAS_EBOOT = "GD_HAS_EBOOT"
    const val CODE_EBOOT_BAD_DIGEST = "EBOOT_BAD_DIGEST"
    const val CODE_EBOOT_FSELF_NPDRM = "EBOOT_FSELF_NPDRM"
    const val CODE_EBOOT_FSELF = "EBOOT_FSELF"
    const val CODE_EBOOT_DISC_SELF = "EBOOT_DISC_SELF"
    const val CODE_EBOOT_SELF = "EBOOT_SELF"
    const val CODE_EBOOT_ELF64 = "EBOOT_ELF64"
    const val CODE_EBOOT_UNKNOWN = "EBOOT_UNKNOWN"
    const val CODE_EBOOT_PRESENT = "EBOOT_PRESENT"
    const val CODE_EBOOT_MISSING = "EBOOT_MISSING"
    const val CODE_NO_EXEC_EXPECTED = "NO_EXEC_EXPECTED"
    const val CODE_ICON_AND_PIC1 = "ICON_AND_PIC1"
    const val CODE_ICON_ONLY = "ICON_ONLY"
    const val CODE_ICON_MISSING = "ICON_MISSING"
    const val CODE_C00_PRESENT = "C00_PRESENT"
    const val CODE_TROPDIR_PRESENT = "TROPDIR_PRESENT"
    const val CODE_FAT32_SPLIT = "FAT32_SPLIT"
    const val CODE_FAT32_EXCEEDS = "FAT32_EXCEEDS"
    const val CODE_FAT32_OK = "FAT32_OK"

    private fun formatSystemVersion(raw: String): String {
        val trimmed = raw.trim()
        val dot = trimmed.indexOf('.')
        if (dot <= 0) return trimmed
        val major = trimmed.substring(0, dot).trimStart('0').ifEmpty { "0" }
        val minorRaw = trimmed.substring(dot + 1)
        val minor = if (minorRaw.length >= 2) minorRaw.substring(0, 2) else minorRaw.padEnd(2, '0')
        return "$major.$minor"
    }
}
