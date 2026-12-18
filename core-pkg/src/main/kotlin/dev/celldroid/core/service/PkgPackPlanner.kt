package dev.celldroid.core.service

import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.ValidationIssue
import dev.celldroid.core.project.ValidationSeverity
import java.io.File

/** Estimativa (dry-run) de um empacotamento: tamanho final exato sem escrever nada em disco. */
data class PkgPackPlan(
    val profile: FolderProfile,
    val resolvedContentId: String?,
    val finalized: Boolean,
    val itemCount: Int,
    val fileCount: Int,
    val directoryCount: Int,
    /** Soma dos tamanhos dos arquivos. */
    val contentBytes: Long,
    /** Área de dados: tabela + nomes + arquivos, alinhados a 16 bytes. */
    val dataSize: Long,
    /** Tamanho final exato do pacote (soma de todas as partes, se dividido). */
    val estimatedTotalSize: Long,
    /** `true` se o pacote único não cabe em um arquivo FAT32 (máx. 4 GiB - 1). */
    val exceedsFat32Limit: Boolean,
    /** Partes necessárias com o tamanho de parte das opções (1 quando não é preciso dividir). */
    val recommendedFat32Parts: Int,
    val issues: List<ValidationIssue>,
) {
    val isValid: Boolean get() = issues.none { it.severity == ValidationSeverity.ERROR }
    val errors: List<ValidationIssue> get() = issues.filter { it.severity == ValidationSeverity.ERROR }

    /** `true` quando a divisão FAT32 deve ser ativada para gravar em cartões/pendrives FAT32. */
    val shouldSplitFat32: Boolean get() = exceedsFat32Limit
}

/**
 * Planejador dry-run: resolve opções e itens exatamente como [PkgPacker] (mesmo layout), sem
 * ler o conteúdo dos arquivos (só os metadados do sistema de arquivos) e sem escrever nada.
 */
object PkgPackPlanner {
    /** Maior arquivo possível em FAT32. */
    const val FAT32_MAX_FILE_SIZE: Long = 0xFFFFFFFFL

    fun planFolder(sourceDir: File, options: PackOptions = PackOptions()): PkgPackPlan =
        plan(PackResolver.resolveFolder(sourceDir, options, detectFlags = false), options)

    /** Informa a carga real ao governador sem uma segunda coleta de arquivos. */
    fun planFolder(sourceDir: File, options: PackOptions, onWorkload: (PkgWorkloadStats) -> Unit): PkgPackPlan {
        val resolved = PackResolver.resolveFolder(sourceDir, options, detectFlags = false)
        val result = plan(resolved, options)
        if (result.itemCount > 0) {
            onWorkload(PkgWorkloadStats.fromBuildItems(
                PkgOperationKind.PACK, resolved.items, resolved.finalized, options.splitFat32,
                PkgWorkloadStats.isSharedStoragePath(sourceDir),
            ))
        }
        return result
    }

    fun planEntries(entries: List<PkgVirtualEntry>, options: PackOptions = PackOptions()): PkgPackPlan =
        plan(PackResolver.resolveEntries(entries, options, detectFlags = false), options)

    private fun plan(resolved: ResolvedPack, options: PackOptions): PkgPackPlan {
        val issues = resolved.issues.toMutableList()
        val items = resolved.items
        val layout = if (items.isEmpty()) null else PkgBuilder.layout(resolved.toSpec())
        val total = layout?.totalSize ?: 0L
        val exceeds = total > FAT32_MAX_FILE_SIZE
        val parts = if (exceeds || options.splitFat32) {
            if (total <= 0) 1 else ((total + options.maxPartBytes - 1) / options.maxPartBytes).toInt().coerceAtLeast(1)
        } else {
            1
        }
        if (exceeds && !options.splitFat32) {
            issues += ValidationIssue(
                ValidationSeverity.WARNING,
                "O pacote excede o limite de 4 GiB do FAT32: ative a divisão em $parts partes para cartões e pendrives FAT32",
            )
        }
        if (options.splitFat32 && parts > 100) {
            issues += ValidationIssue(ValidationSeverity.ERROR, "A saída excede o limite de 100 partes")
        }
        val files = items.filter { !it.isDir }
        return PkgPackPlan(
            profile = resolved.profile,
            resolvedContentId = resolved.contentId,
            finalized = resolved.finalized,
            itemCount = items.size,
            fileCount = files.size,
            directoryCount = items.size - files.size,
            contentBytes = files.sumOf { it.size },
            dataSize = layout?.dataSize ?: 0L,
            estimatedTotalSize = total,
            exceedsFat32Limit = exceeds,
            recommendedFat32Parts = parts,
            issues = issues,
        )
    }
}
