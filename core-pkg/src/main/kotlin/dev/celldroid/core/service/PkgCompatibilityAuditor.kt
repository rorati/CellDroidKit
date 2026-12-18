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
            )
            PkgRevision.DEBUG -> checks += PkgAuditCheck(
                title = "Modo Padrão",
                detail = "Pacote de desenvolvimento compatível com HEN e CFW (não instala em HAN puro).",
                severity = AuditSeverity.OK,
            )
            PkgRevision.UNKNOWN -> checks += PkgAuditCheck(
                title = "Revisão desconhecida",
                detail = "Revisão de cabeçalho 0x${inspection.header.revision.toString(16)} não reconhecida.",
                severity = AuditSeverity.ERROR,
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
                )
            }
            inspection.isCustomPath -> checks += PkgAuditCheck(
                title = "Caminho customizado (HDD)",
                detail = "Pacote direcionado a pastas internas sem exigir PARAM.SFO.",
                severity = AuditSeverity.WARNING,
            )
            else -> checks += PkgAuditCheck(
                title = "PARAM.SFO ausente ou inválido",
                detail = "Pacotes padrão exigem PARAM.SFO válido na raiz para instalar corretamente.",
                severity = AuditSeverity.ERROR,
            )
        }

        // 3. Firmware mínimo
        if (minSysVer != null) {
            checks += PkgAuditCheck(
                title = "Versão mínima de sistema",
                detail = "Exige sistema ${formatSystemVersion(minSysVer)} ($minSysVer) ou superior.",
                severity = AuditSeverity.OK,
            )
        }

        // 4. Executável EBOOT.BIN
        val ebootItem = inspection.items.firstOrNull {
            !it.isDirectory && it.path.equals("USRDIR/EBOOT.BIN", ignoreCase = true)
        }
        val executableSummary: String? = if (ebootItem != null) {
            when (ebootInspection?.kind) {
                BinaryKind.FSELF -> {
                    if (ebootInspection.elfDigestVerified == false) {
                        checks += PkgAuditCheck(
                            title = "EBOOT.BIN com digest inválido",
                            detail = "FSELF detectado, mas o digest SHA-1 do ELF interno não confere.",
                            severity = AuditSeverity.ERROR,
                        )
                        "FSELF (digest divergente)"
                    } else {
                        val suffix = if (ebootInspection.isNpdrm) "FSELF NPDRM" else "FSELF"
                        checks += PkgAuditCheck(
                            title = "Executável $suffix pronto",
                            detail = "USRDIR/EBOOT.BIN (${ebootInspection.elfMachineLabel}) validado para HEN/CFW.",
                            severity = AuditSeverity.OK,
                        )
                        "$suffix · ${ebootInspection.elfMachineLabel}"
                    }
                }
                BinaryKind.SELF -> {
                    checks += PkgAuditCheck(
                        title = "Executável SELF assinado",
                        detail = "USRDIR/EBOOT.BIN no formato SELF (${ebootInspection.elfMachineLabel}).",
                        severity = AuditSeverity.OK,
                    )
                    "SELF · ${ebootInspection.elfMachineLabel}"
                }
                BinaryKind.ELF64 -> {
                    checks += PkgAuditCheck(
                        title = "EBOOT.BIN não convertido",
                        detail = "O arquivo está em ELF64 bruto; converta para FSELF antes de instalar no console.",
                        severity = AuditSeverity.WARNING,
                    )
                    "ELF64 bruto (requer FSELF)"
                }
                BinaryKind.UNKNOWN -> {
                    checks += PkgAuditCheck(
                        title = "EBOOT.BIN não identificado",
                        detail = "Cabeçalho do executável não reconhecido ou formato corrompido.",
                        severity = AuditSeverity.WARNING,
                    )
                    "Binário desconhecido"
                }
                null -> {
                    checks += PkgAuditCheck(
                        title = "EBOOT.BIN presente",
                        detail = "USRDIR/EBOOT.BIN encontrado (${ebootItem.size} bytes).",
                        severity = AuditSeverity.OK,
                    )
                    "Presente (${ebootItem.size} B)"
                }
            }
        } else {
            val expectsExecutable = category.startsWith("HG") ||
                category.startsWith("GD") ||
                category.startsWith("DG") ||
                category.startsWith("AP") ||
                category.startsWith("HM")
            if (expectsExecutable && !inspection.isCustomPath) {
                checks += PkgAuditCheck(
                    title = "Sem USRDIR/EBOOT.BIN",
                    detail = "Categoria $category sem EBOOT.BIN; verifique se é apenas atualização/dados ou pacote incompleto.",
                    severity = AuditSeverity.WARNING,
                )
            } else if (!inspection.isCustomPath) {
                checks += PkgAuditCheck(
                    title = "Sem executável principal",
                    detail = "Pacote de conteúdo, mídia, dados ou tema sem EBOOT.BIN.",
                    severity = AuditSeverity.OK,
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
            )
        } else if (!inspection.isCustomPath) {
            checks += PkgAuditCheck(
                title = "Sem ICON0.PNG",
                detail = "Nenhum ícone personalizado foi incluído; o sistema exibirá ícone padrão.",
                severity = AuditSeverity.WARNING,
            )
        }

        // 6. Compatibilidade FAT32
        val exceedsFat32 = !inspection.isSplit && inspection.sourceSize > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE
        when {
            inspection.isSplit -> checks += PkgAuditCheck(
                title = "Divisão FAT32 ativa",
                detail = "Conjunto dividido em ${inspection.partCount} partes compatíveis com pendrive FAT32.",
                severity = AuditSeverity.OK,
            )
            exceedsFat32 -> checks += PkgAuditCheck(
                title = "Maior que 4 GiB",
                detail = "Excede o limite do FAT32 em arquivo único; use Dividir FAT32 antes de copiar para USB FAT32.",
                severity = AuditSeverity.WARNING,
            )
            else -> checks += PkgAuditCheck(
                title = "Compatível com FAT32",
                detail = "Tamanho inferior a 4 GiB; pode ser copiado diretamente em arquivo único.",
                severity = AuditSeverity.OK,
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
