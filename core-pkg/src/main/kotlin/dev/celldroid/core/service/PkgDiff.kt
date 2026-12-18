package dev.celldroid.core.service

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.format.PkgHeader
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.core.sfo.SfoParser
import java.io.File

/** Mudança de um campo (valores já formatados para exibição). */
data class PkgFieldChange(val field: String, val before: String, val after: String)

data class PkgSfoChanges(
    val added: Map<String, String> = emptyMap(),
    val removed: Map<String, String> = emptyMap(),
    val modified: List<PkgFieldChange> = emptyList(),
) {
    val isEmpty: Boolean get() = added.isEmpty() && removed.isEmpty() && modified.isEmpty()
}

data class PkgItemSizeChange(val path: String, val before: Long, val after: Long)

data class PkgItemFlagsChange(val path: String, val before: Int, val after: Int)

data class PkgItemChanges(
    val added: List<String> = emptyList(),
    val removed: List<String> = emptyList(),
    val sizeChanged: List<PkgItemSizeChange> = emptyList(),
    val flagsChanged: List<PkgItemFlagsChange> = emptyList(),
    val unchangedCount: Int = 0,
) {
    val isEmpty: Boolean get() = added.isEmpty() && removed.isEmpty() && sizeChanged.isEmpty() && flagsChanged.isEmpty()
}

data class PkgDiffReport(
    val headerChanges: List<PkgFieldChange>,
    val sfoChanges: PkgSfoChanges,
    val itemChanges: PkgItemChanges,
) {
    val hasDifferences: Boolean get() = headerChanges.isNotEmpty() || !sfoChanges.isEmpty || !itemChanges.isEmpty
}

/**
 * Comparador estrutural em O(1) relativo ao tamanho dos pacotes: lê apenas cabeçalho, tabela de
 * itens e `PARAM.SFO`. Itens são comparados por caminho, tamanho e flags (conteúdo de mesmo
 * tamanho não é lido; use a verificação de integridade para isso).
 */
object PkgDiff {
    const val FIELD_MODE = "Modo"
    const val FIELD_CONTENT_ID = "Content ID"
    const val FIELD_TOTAL_SIZE = "Tamanho total"
    const val FIELD_ITEM_COUNT = "Quantidade de itens"

    fun compare(pkgA: File, pkgB: File, engine: PkgCryptoEngine = JvmPkgCryptoEngine()): PkgDiffReport =
        PkgArchive.open(pkgA, engine).use { a -> PkgArchive.open(pkgB, engine).use { b -> compare(a, b) } }

    fun compare(a: PkgArchive, b: PkgArchive): PkgDiffReport =
        PkgDiffReport(headerChanges(a.header, b.header), sfoChanges(readSfo(a), readSfo(b)), itemChanges(a, b))

    fun modeLabel(header: PkgHeader): String = when {
        header.isRetail -> "Modo Finalizado (0x8000)"
        header.isDebug -> "Modo Padrão (0x0000)"
        else -> "Revisão 0x${header.revision.toString(16)}"
    }

    private fun headerChanges(a: PkgHeader, b: PkgHeader): List<PkgFieldChange> = buildList {
        if (a.revision != b.revision) add(PkgFieldChange(FIELD_MODE, modeLabel(a), modeLabel(b)))
        if (a.contentId != b.contentId) add(PkgFieldChange(FIELD_CONTENT_ID, a.contentId, b.contentId))
        if (a.totalSize != b.totalSize) add(PkgFieldChange(FIELD_TOTAL_SIZE, a.totalSize.toString(), b.totalSize.toString()))
        if (a.itemCount != b.itemCount) add(PkgFieldChange(FIELD_ITEM_COUNT, a.itemCount.toString(), b.itemCount.toString()))
    }

    private fun readSfo(archive: PkgArchive): SfoDocument? {
        val item = archive.items.firstOrNull { !it.isDirectory && it.rawName.equals("PARAM.SFO", ignoreCase = true) } ?: return null
        return runCatching { SfoParser.parse(archive.readItemBytes(item, PkgInspector.MAX_SFO)) }.getOrNull()
    }

    private fun display(e: SfoEntry): String = e.stringValue ?: e.intValue?.toString() ?: "${e.length} bytes"

    private fun sfoChanges(a: SfoDocument?, b: SfoDocument?): PkgSfoChanges {
        val ea = a?.entries?.associateBy { it.key } ?: emptyMap()
        val eb = b?.entries?.associateBy { it.key } ?: emptyMap()
        val added = eb.filterKeys { it !in ea }.mapValues { display(it.value) }.toSortedMap()
        val removed = ea.filterKeys { it !in eb }.mapValues { display(it.value) }.toSortedMap()
        val modified = ea.keys.filter { it in eb }.sorted().mapNotNull { k ->
            val x = ea.getValue(k)
            val y = eb.getValue(k)
            if (x.format == y.format && x.data.contentEquals(y.data)) null else PkgFieldChange(k, display(x), display(y))
        }
        return PkgSfoChanges(added, removed, modified)
    }

    private fun key(item: PkgItem): String = runCatching { item.path }.getOrDefault(item.rawName)

    private fun itemChanges(a: PkgArchive, b: PkgArchive): PkgItemChanges {
        val ia = a.items.associateBy(::key)
        val ib = b.items.associateBy(::key)
        val sizes = ArrayList<PkgItemSizeChange>()
        val flags = ArrayList<PkgItemFlagsChange>()
        var unchanged = 0
        for ((path, x) in ia) {
            val y = ib[path] ?: continue
            var same = true
            if (x.size != y.size) {
                sizes += PkgItemSizeChange(path, x.size, y.size)
                same = false
            }
            if (x.entry.flags != y.entry.flags) {
                flags += PkgItemFlagsChange(path, x.entry.flags, y.entry.flags)
                same = false
            }
            if (same) unchanged++
        }
        return PkgItemChanges(
            added = ib.keys.filter { it !in ia }.sorted(),
            removed = ia.keys.filter { it !in ib }.sorted(),
            sizeChanged = sizes.sortedBy { it.path },
            flagsChanged = flags.sortedBy { it.path },
            unchangedCount = unchanged,
        )
    }
}
