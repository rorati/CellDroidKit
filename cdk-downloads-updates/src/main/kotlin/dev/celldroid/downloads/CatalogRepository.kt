package dev.celldroid.downloads

import dev.celldroid.api.ModuleSqlDatabase
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Contrato de persistência paginada para catálogos grandes (100k+ itens sem manter tudo em RAM). */
interface CatalogRepository : AutoCloseable {
    fun openImportSession(source: CatalogSourceRecord, replaceSource: Boolean = true): CatalogImportSession
    fun query(query: CatalogQuery): CatalogPageResult
    fun listSources(): List<CatalogSourceRecord>
    fun totalCount(): Int
    fun removeSource(sourceId: String)
    fun clearAll()
    fun getItemById(id: String): AuthorizedCatalogItem?
    fun getItemsByIds(ids: Collection<String>): List<AuthorizedCatalogItem>
    fun updateItemAvailability(id: String, sizeBytes: Long, resumeCapability: ResumeCapability)
    override fun close() {}
}

interface CatalogImportSession : AutoCloseable {
    val acceptedCount: Int
    val duplicateCount: Int
    /** Persiste um lote no staging e retorna quantas duplicatas foram detectadas nesse lote. */
    fun addBatch(items: List<AuthorizedCatalogItem>): Int
    fun commit(finalFormat: CatalogFormat, updatedAtMillis: Long)
    fun rollback()
    override fun close() {
        rollback()
    }
}

private const val SIZE_100_MIB = 100L * 1024L * 1024L
private const val SIZE_1_GIB = 1024L * 1024L * 1024L
private const val SIZE_4_GIB = 4L * 1024L * 1024L * 1024L

internal fun matchesSizeFilter(sizeBytes: Long, filter: CatalogSizeFilter): Boolean = when (filter) {
    CatalogSizeFilter.ALL -> true
    CatalogSizeFilter.UNKNOWN -> sizeBytes < 0L
    CatalogSizeFilter.UNDER_100M -> sizeBytes in 0L until SIZE_100_MIB
    CatalogSizeFilter.BETWEEN_100M_1G -> sizeBytes in SIZE_100_MIB until SIZE_1_GIB
    CatalogSizeFilter.BETWEEN_1G_4G -> sizeBytes in SIZE_1_GIB until SIZE_4_GIB
    CatalogSizeFilter.OVER_4G -> sizeBytes >= SIZE_4_GIB
}

// ======================================================================
// 1. Repositório SQLite (via ModuleSqlDatabase fornecido pelo host Android)
// ======================================================================

class SqliteCatalogRepository(
    private val db: ModuleSqlDatabase,
) : CatalogRepository {

    init {
        ensureSchema()
    }

    private fun ensureSchema() {
        db.execSql(DDL_SOURCES)
        db.execSql(DDL_ITEMS)
        db.execSql(DDL_STAGE)
        db.execSql(DDL_META)
        INDEX_STATEMENTS.forEach { db.execSql(it) }
    }

    override fun openImportSession(source: CatalogSourceRecord, replaceSource: Boolean): CatalogImportSession {
        db.execSql("DELETE FROM catalog_items_stage WHERE source_id = ?", listOf(source.id))
        return SqliteImportSession(source, replaceSource)
    }

    private inner class SqliteImportSession(
        private val source: CatalogSourceRecord,
        private val replaceSource: Boolean,
    ) : CatalogImportSession {
        private var finished = false
        private var stagedInserted = 0
        private var intraDuplicates = 0
        private var crossDuplicates = 0

        override val acceptedCount: Int get() = if (finished) stagedInserted - crossDuplicates else stagedInserted
        override val duplicateCount: Int get() = intraDuplicates + crossDuplicates

        override fun addBatch(items: List<AuthorizedCatalogItem>): Int {
            if (finished || items.isEmpty()) return 0
            val rows = ArrayList<List<Any?>>(items.size)
            for (item in items) {
                val dedupKey = StreamingCatalogParser.normalizeDedupKey(item.url)
                rows += listOf(
                    item.id,
                    source.id,
                    dedupKey,
                    item.title,
                    item.title.lowercase(Locale.ROOT),
                    item.titleId,
                    item.contentId,
                    item.region.name,
                    item.type.name,
                    item.version,
                    item.sizeBytes,
                    item.url,
                    item.fileName,
                    item.fileName.lowercase(Locale.ROOT),
                    item.origin,
                    item.origin.lowercase(Locale.ROOT),
                    item.distribution,
                    encodeVerification(item.verification),
                    item.resumeCapability.name,
                )
            }
            val before = db.queryScalarLong(
                "SELECT COUNT(*) FROM catalog_items_stage WHERE source_id = ?",
                listOf(source.id),
            )
            db.inTransaction {
                db.executeBatch(SQL_INSERT_STAGE, rows)
            }
            val after = db.queryScalarLong(
                "SELECT COUNT(*) FROM catalog_items_stage WHERE source_id = ?",
                listOf(source.id),
            )
            val added = (after - before).toInt().coerceAtLeast(0)
            val dups = (items.size - added).coerceAtLeast(0)
            stagedInserted += added
            intraDuplicates += dups
            return dups
        }

        override fun commit(finalFormat: CatalogFormat, updatedAtMillis: Long) {
            if (finished) return
            db.inTransaction {
                val beforeSourceCount = if (replaceSource) {
                    db.execSql("DELETE FROM catalog_items WHERE source_id = ?", listOf(source.id))
                    0L
                } else {
                    db.queryScalarLong("SELECT COUNT(*) FROM catalog_items WHERE source_id = ?", listOf(source.id))
                }
                val beforeTotal = db.queryScalarLong("SELECT COUNT(*) FROM catalog_items")
                db.execSql(SQL_PROMOTE_STAGE, listOf(source.id))
                val afterTotal = db.queryScalarLong("SELECT COUNT(*) FROM catalog_items")
                val insertedGlobal = (afterTotal - beforeTotal).toInt().coerceAtLeast(0)
                crossDuplicates = (stagedInserted - insertedGlobal).coerceAtLeast(0)

                val sourceItemCount = (beforeSourceCount + insertedGlobal).toInt()
                db.execSql(
                    SQL_UPSERT_SOURCE,
                    listOf(source.id, source.label, source.location, finalFormat.name, sourceItemCount, updatedAtMillis),
                )
                db.execSql("DELETE FROM catalog_items_stage WHERE source_id = ?", listOf(source.id))
            }
            finished = true
        }

        override fun rollback() {
            if (finished) return
            finished = true
            runCatching {
                db.execSql("DELETE FROM catalog_items_stage WHERE source_id = ?", listOf(source.id))
            }
        }
    }

    override fun query(query: CatalogQuery): CatalogPageResult {
        val pageSize = query.pageSize.coerceIn(1, CatalogQuery.MAX_PAGE_SIZE)
        val whereClauses = ArrayList<String>(6)
        val bindArgs = ArrayList<Any?>(10)

        if (query.region != CatalogRegion.ALL) {
            whereClauses += "region = ?"
            bindArgs += query.region.name
        }
        if (query.type != CatalogContentType.ALL) {
            whereClauses += "type = ?"
            bindArgs += query.type.name
        }
        if (!query.sourceId.isNullOrBlank()) {
            whereClauses += "source_id = ?"
            bindArgs += query.sourceId
        }
        when (query.sizeFilter) {
            CatalogSizeFilter.ALL -> Unit
            CatalogSizeFilter.UNKNOWN -> whereClauses += "size_bytes < 0"
            CatalogSizeFilter.UNDER_100M -> whereClauses += "size_bytes >= 0 AND size_bytes < $SIZE_100_MIB"
            CatalogSizeFilter.BETWEEN_100M_1G -> whereClauses += "size_bytes >= $SIZE_100_MIB AND size_bytes < $SIZE_1_GIB"
            CatalogSizeFilter.BETWEEN_1G_4G -> whereClauses += "size_bytes >= $SIZE_1_GIB AND size_bytes < $SIZE_4_GIB"
            CatalogSizeFilter.OVER_4G -> whereClauses += "size_bytes >= $SIZE_4_GIB"
        }

        val term = query.search.trim().lowercase(Locale.ROOT)
        if (term.isNotEmpty()) {
            val like = "%$term%"
            whereClauses += "(title_norm LIKE ? OR LOWER(title_id) LIKE ? OR LOWER(content_id) LIKE ? OR file_name_norm LIKE ? OR origin_norm LIKE ?)"
            repeat(5) { bindArgs += like }
        }

        val whereSql = if (whereClauses.isEmpty()) "" else " WHERE " + whereClauses.joinToString(" AND ")
        val orderSql = when (query.sort) {
            CatalogSortOrder.NAME_ASC -> " ORDER BY title_norm ASC, id ASC"
            CatalogSortOrder.NAME_DESC -> " ORDER BY title_norm DESC, id ASC"
            CatalogSortOrder.SIZE_DESC -> " ORDER BY size_bytes DESC, title_norm ASC"
            CatalogSortOrder.SIZE_ASC -> " ORDER BY CASE WHEN size_bytes < 0 THEN 1 ELSE 0 END ASC, size_bytes ASC, title_norm ASC"
            CatalogSortOrder.CATEGORY_ASC -> " ORDER BY type ASC, title_norm ASC"
        }

        val totalCatalog = totalCount()
        val totalMatching = db.queryScalarLong("SELECT COUNT(*) FROM catalog_items$whereSql", bindArgs).toInt()
        val maxPage = if (totalMatching <= 0) 0 else (totalMatching - 1) / pageSize
        val safePage = query.page.coerceIn(0, maxPage)
        val offset = safePage * pageSize

        val pageArgs = ArrayList<Any?>(bindArgs.size + 2).apply {
            addAll(bindArgs)
            add(pageSize)
            add(offset)
        }
        val rows = db.query(
            "SELECT $ITEM_COLUMNS FROM catalog_items$whereSql$orderSql LIMIT ? OFFSET ?",
            pageArgs,
        )
        return CatalogPageResult(
            items = rows.map(::rowToItem),
            totalMatching = totalMatching,
            totalCatalog = totalCatalog,
            page = safePage,
            pageSize = pageSize,
        )
    }

    override fun listSources(): List<CatalogSourceRecord> {
        val rows = db.query(
            "SELECT id, label, location, format, item_count, updated_at FROM catalog_sources ORDER BY updated_at DESC, label ASC",
        )
        return rows.map { row ->
            CatalogSourceRecord(
                id = row[0]?.toString().orEmpty(),
                label = row[1]?.toString().orEmpty(),
                location = row[2]?.toString().orEmpty(),
                format = CatalogFormat.entries.firstOrNull { it.name == row[3]?.toString() } ?: CatalogFormat.UNKNOWN,
                itemCount = row[4].asInt(),
                updatedAtMillis = row[5].asLong(),
            )
        }
    }

    override fun totalCount(): Int =
        db.queryScalarLong("SELECT COUNT(*) FROM catalog_items").toInt()

    override fun removeSource(sourceId: String) {
        db.inTransaction {
            db.execSql("DELETE FROM catalog_items WHERE source_id = ?", listOf(sourceId))
            db.execSql("DELETE FROM catalog_items_stage WHERE source_id = ?", listOf(sourceId))
            db.execSql("DELETE FROM catalog_sources WHERE id = ?", listOf(sourceId))
        }
    }

    override fun clearAll() {
        db.inTransaction {
            db.execSql("DELETE FROM catalog_items")
            db.execSql("DELETE FROM catalog_items_stage")
            db.execSql("DELETE FROM catalog_sources")
        }
    }

    override fun getItemById(id: String): AuthorizedCatalogItem? =
        db.query("SELECT $ITEM_COLUMNS FROM catalog_items WHERE id = ? LIMIT 1", listOf(id))
            .firstOrNull()?.let(::rowToItem)

    override fun getItemsByIds(ids: Collection<String>): List<AuthorizedCatalogItem> {
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<AuthorizedCatalogItem>(ids.size)
        for (chunk in ids.chunked(500)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val rows = db.query("SELECT $ITEM_COLUMNS FROM catalog_items WHERE id IN ($placeholders)", chunk)
            rows.mapTo(out, ::rowToItem)
        }
        return out
    }

    override fun updateItemAvailability(id: String, sizeBytes: Long, resumeCapability: ResumeCapability) {
        db.execSql(
            "UPDATE catalog_items SET size_bytes = ?, resume_capability = ? WHERE id = ?",
            listOf(sizeBytes, resumeCapability.name, id),
        )
    }

    override fun close() {
        db.close()
    }

    private fun rowToItem(row: List<Any?>): AuthorizedCatalogItem = AuthorizedCatalogItem(
        id = row[0]?.toString().orEmpty(),
        sourceId = row[1]?.toString().orEmpty(),
        title = row[2]?.toString().orEmpty(),
        titleId = row[3]?.toString().orEmpty(),
        contentId = row[4]?.toString().orEmpty(),
        region = CatalogRegion.entries.firstOrNull { it.name == row[5]?.toString() } ?: CatalogRegion.GLOBAL,
        type = CatalogContentType.entries.firstOrNull { it.name == row[6]?.toString() } ?: CatalogContentType.OTHER,
        version = row[7]?.toString().orEmpty(),
        sizeBytes = row[8].asLong(-1L),
        url = row[9]?.toString().orEmpty(),
        fileName = row[10]?.toString().orEmpty(),
        origin = row[11]?.toString().orEmpty(),
        distribution = row[12]?.toString().orEmpty(),
        verification = decodeVerification(row[13]?.toString()),
        resumeCapability = ResumeCapability.entries.firstOrNull { it.name == row[14]?.toString() }
            ?: ResumeCapability.UNKNOWN,
    )

    private fun encodeVerification(v: ExpectedVerification?): String? {
        if (v == null) return null
        return jsonCodec.encodeToString(ExpectedVerification.serializer(), v)
    }

    private fun decodeVerification(raw: String?): ExpectedVerification? {
        if (raw.isNullOrBlank()) return null
        return runCatching { jsonCodec.decodeFromString(ExpectedVerification.serializer(), raw) }.getOrNull()
    }

    private fun Any?.asLong(default: Long = 0L): Long = when (this) {
        is Number -> this.toLong()
        is String -> this.toLongOrNull() ?: default
        else -> default
    }

    private fun Any?.asInt(default: Int = 0): Int = asLong(default.toLong()).toInt()

    companion object {
        private val jsonCodec = Json { ignoreUnknownKeys = true }

        private const val ITEM_COLUMNS =
            "id, source_id, title, title_id, content_id, region, type, version, size_bytes, url, file_name, origin, distribution, verification_json, resume_capability"

        internal const val DDL_SOURCES = """
            CREATE TABLE IF NOT EXISTS catalog_sources (
                id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                location TEXT NOT NULL,
                format TEXT NOT NULL,
                item_count INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """

        internal const val DDL_ITEMS = """
            CREATE TABLE IF NOT EXISTS catalog_items (
                id TEXT PRIMARY KEY,
                source_id TEXT NOT NULL,
                dedup_key TEXT NOT NULL,
                title TEXT NOT NULL,
                title_norm TEXT NOT NULL,
                title_id TEXT NOT NULL,
                content_id TEXT NOT NULL,
                region TEXT NOT NULL,
                type TEXT NOT NULL,
                version TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                url TEXT NOT NULL,
                file_name TEXT NOT NULL,
                file_name_norm TEXT NOT NULL,
                origin TEXT NOT NULL,
                origin_norm TEXT NOT NULL,
                distribution TEXT NOT NULL,
                verification_json TEXT,
                resume_capability TEXT NOT NULL
            )
        """

        internal const val DDL_STAGE = """
            CREATE TABLE IF NOT EXISTS catalog_items_stage (
                id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                dedup_key TEXT NOT NULL,
                title TEXT NOT NULL,
                title_norm TEXT NOT NULL,
                title_id TEXT NOT NULL,
                content_id TEXT NOT NULL,
                region TEXT NOT NULL,
                type TEXT NOT NULL,
                version TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                url TEXT NOT NULL,
                file_name TEXT NOT NULL,
                file_name_norm TEXT NOT NULL,
                origin TEXT NOT NULL,
                origin_norm TEXT NOT NULL,
                distribution TEXT NOT NULL,
                verification_json TEXT,
                resume_capability TEXT NOT NULL,
                PRIMARY KEY (source_id, dedup_key)
            )
        """

        internal const val DDL_META = """
            CREATE TABLE IF NOT EXISTS catalog_meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
        """

        internal val INDEX_STATEMENTS: List<String> = listOf(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_items_dedup ON catalog_items(dedup_key)",
            "CREATE INDEX IF NOT EXISTS idx_items_title_norm ON catalog_items(title_norm)",
            "CREATE INDEX IF NOT EXISTS idx_items_title_id ON catalog_items(title_id)",
            "CREATE INDEX IF NOT EXISTS idx_items_content_id ON catalog_items(content_id)",
            "CREATE INDEX IF NOT EXISTS idx_items_source_id ON catalog_items(source_id)",
            "CREATE INDEX IF NOT EXISTS idx_items_cat_reg_size ON catalog_items(type, region, size_bytes)",
            "CREATE INDEX IF NOT EXISTS idx_items_url ON catalog_items(url)",
        )

        internal const val SQL_INSERT_STAGE = """
            INSERT OR IGNORE INTO catalog_items_stage (
                id, source_id, dedup_key, title, title_norm, title_id, content_id,
                region, type, version, size_bytes, url, file_name, file_name_norm,
                origin, origin_norm, distribution, verification_json, resume_capability
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """

        internal const val SQL_PROMOTE_STAGE = """
            INSERT OR IGNORE INTO catalog_items (
                id, source_id, dedup_key, title, title_norm, title_id, content_id,
                region, type, version, size_bytes, url, file_name, file_name_norm,
                origin, origin_norm, distribution, verification_json, resume_capability
            )
            SELECT
                id, source_id, dedup_key, title, title_norm, title_id, content_id,
                region, type, version, size_bytes, url, file_name, file_name_norm,
                origin, origin_norm, distribution, verification_json, resume_capability
            FROM catalog_items_stage
            WHERE source_id = ?
        """

        internal const val SQL_UPSERT_SOURCE = """
            INSERT OR REPLACE INTO catalog_sources (id, label, location, format, item_count, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
        """
    }
}

// ======================================================================
// 2. Repositório Indexado em Disco (Fallback JVM puro de baixa RAM)
// ======================================================================

/**
 * Fallback persistente em disco de baixa memória RAM quando o host não oferece [ModuleSqlDatabaseService].
 *
 * Mantém os registros completos exclusivamente em arquivos binários por fonte (`sources/<id>.bin`),
 * mantendo em memória apenas um índice primitivo compacto (~20 bytes/item, zero objetos `AuthorizedCatalogItem`
 * para 100k+ entradas). Consultas de página materializam somente os itens da página solicitada via
 * [RandomAccessFile].
 */
class DiskIndexedCatalogRepository(
    private val baseDir: File,
) : CatalogRepository {

    private val lock = Any()
    private val jsonCodec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val sourcesDir = File(baseDir, "sources")
    private val metaFile = File(baseDir, "sources-meta.json")

    private val sources = LinkedHashMap<String, CatalogSourceRecord>()
    private val sourceFiles = HashMap<String, File>()
    private val sourceOrdinals = HashMap<String, Int>()
    private val ordinalToSourceId = ArrayList<String>()

    // Arrays primitivos compactos em RAM (~24 bytes por entrada => ~2,4 MiB para 100.000 itens)
    private var count: Int = 0
    private var offsets = LongArray(64)
    private var lengths = IntArray(64)
    private var sizes = LongArray(64)
    private var types = ByteArray(64)
    private var regions = ByteArray(64)
    private var sourceOrds = ShortArray(64)
    private var idHashes = LongArray(64)

    init {
        Files.createDirectories(sourcesDir.toPath())
        reloadFromDiskLocked()
    }

    override fun openImportSession(source: CatalogSourceRecord, replaceSource: Boolean): CatalogImportSession {
        return DiskImportSession(source, replaceSource)
    }

    private inner class DiskImportSession(
        private val source: CatalogSourceRecord,
        private val replaceSource: Boolean,
    ) : CatalogImportSession {
        private val stageBin = File(sourcesDir, "${safeSourceFileName(source.id)}.stage.bin")
        private val stageIdx = File(sourcesDir, "${safeSourceFileName(source.id)}.stage.idx")
        private val dataOut = DataOutputStream(BufferedOutputStream(FileOutputStream(stageBin, false), 64 * 1024))
        private val idxOut = DataOutputStream(BufferedOutputStream(FileOutputStream(stageIdx, false), 32 * 1024))
        private var currentOffset = 0L
        private var finished = false
        private val rowBuffer = ByteArrayOutputStream(512)
        private val rowData = DataOutputStream(rowBuffer)

        // Conjunto primitivo de hashes de URL (64 bits FNV + colisão verificada em disco) para dedup sem reter URLs
        private val existingHashes = buildExistingUrlHashes(excludeSourceId = if (replaceSource) source.id else null)
        private val stagedHashes = CompactLongSet(1024)

        override var acceptedCount: Int = 0
            private set
        override var duplicateCount: Int = 0
            private set

        override fun addBatch(items: List<AuthorizedCatalogItem>): Int {
            if (finished || items.isEmpty()) return 0
            var batchDups = 0
            for (item in items) {
                val dedupKey = StreamingCatalogParser.normalizeDedupKey(item.url)
                val h = StreamingCatalogParser.fnv1a64(dedupKey)
                if (existingHashes.contains(h) || !stagedHashes.add(h)) {
                    batchDups++
                    duplicateCount++
                    continue
                }
                val encoded = encodeRecordBytes(item, source.id)
                dataOut.write(encoded)
                idxOut.writeLong(currentOffset)
                idxOut.writeInt(encoded.size)
                idxOut.writeLong(item.sizeBytes)
                idxOut.writeByte(item.type.ordinal)
                idxOut.writeByte(item.region.ordinal)
                idxOut.writeLong(StreamingCatalogParser.fnv1a64(item.id))
                currentOffset += encoded.size
                acceptedCount++
            }
            return batchDups
        }

        private fun encodeRecordBytes(item: AuthorizedCatalogItem, srcId: String): ByteArray {
            rowBuffer.reset()
            rowData.writeUTF(item.title.lowercase(Locale.ROOT).take(256))
            rowData.writeUTF(item.titleId.lowercase(Locale.ROOT))
            rowData.writeUTF(item.contentId.lowercase(Locale.ROOT))
            rowData.writeUTF(item.fileName.lowercase(Locale.ROOT).take(256))
            rowData.writeUTF(item.origin.lowercase(Locale.ROOT).take(128))
            rowData.writeLong(StreamingCatalogParser.fnv1a64(StreamingCatalogParser.normalizeDedupKey(item.url)))
            rowData.writeUTF(item.id)
            rowData.writeUTF(srcId)
            rowData.writeUTF(item.title)
            rowData.writeUTF(item.titleId)
            rowData.writeUTF(item.contentId)
            rowData.writeByte(item.region.ordinal)
            rowData.writeByte(item.type.ordinal)
            rowData.writeUTF(item.version)
            rowData.writeLong(item.sizeBytes)
            rowData.writeUTF(item.url)
            rowData.writeUTF(item.fileName)
            rowData.writeUTF(item.origin)
            rowData.writeUTF(item.distribution)
            rowData.writeUTF(item.verification?.let { jsonCodec.encodeToString(ExpectedVerification.serializer(), it) }.orEmpty())
            rowData.writeByte(item.resumeCapability.ordinal)
            rowData.flush()
            return rowBuffer.toByteArray()
        }

        override fun commit(finalFormat: CatalogFormat, updatedAtMillis: Long) {
            if (finished) return
            finished = true
            dataOut.flush()
            dataOut.close()
            idxOut.flush()
            idxOut.close()

            val finalBin = File(sourcesDir, "${safeSourceFileName(source.id)}.bin")
            val finalIdx = File(sourcesDir, "${safeSourceFileName(source.id)}.idx")

            synchronized(lock) {
                replaceFileAtomically(stageBin, finalBin)
                replaceFileAtomically(stageIdx, finalIdx)
                sources[source.id] = source.copy(
                    format = finalFormat,
                    itemCount = acceptedCount,
                    updatedAtMillis = updatedAtMillis,
                )
                saveSourcesMetaLocked()
                rebuildIndexLocked()
            }
        }

        override fun rollback() {
            if (finished) return
            finished = true
            runCatching { dataOut.close() }
            runCatching { idxOut.close() }
            runCatching { stageBin.delete() }
            runCatching { stageIdx.delete() }
        }
    }

    override fun query(query: CatalogQuery): CatalogPageResult = synchronized(lock) {
        val pageSize = query.pageSize.coerceIn(1, CatalogQuery.MAX_PAGE_SIZE)
        val term = query.search.trim().lowercase(Locale.ROOT)
        val filterSourceOrd = query.sourceId?.takeIf { it.isNotBlank() }?.let { sourceOrdinals[it] ?: -2 }

        val matched = IntArrayBuilder(minOf(count, 1024))
        val regionOrdFilter = if (query.region == CatalogRegion.ALL) -1 else query.region.ordinal
        val typeOrdFilter = if (query.type == CatalogContentType.ALL) -1 else query.type.ordinal

        if (term.isEmpty()) {
            for (i in 0 until count) {
                if (regionOrdFilter >= 0 && (regions[i].toInt() and 0xFF) != regionOrdFilter) continue
                if (typeOrdFilter >= 0 && (types[i].toInt() and 0xFF) != typeOrdFilter) continue
                if (filterSourceOrd != null && sourceOrds[i].toInt() != filterSourceOrd) continue
                if (!matchesSizeFilter(sizes[i], query.sizeFilter)) continue
                matched.add(i)
            }
        } else {
            // Busca em streaming pelos arquivos binários das fontes sem alocar lista completa de objetos
            val rafCache = HashMap<Int, RandomAccessFile>()
            try {
                for (i in 0 until count) {
                    if (regionOrdFilter >= 0 && (regions[i].toInt() and 0xFF) != regionOrdFilter) continue
                    if (typeOrdFilter >= 0 && (types[i].toInt() and 0xFF) != typeOrdFilter) continue
                    if (filterSourceOrd != null && sourceOrds[i].toInt() != filterSourceOrd) continue
                    if (!matchesSizeFilter(sizes[i], query.sizeFilter)) continue
                    val raf = openRafForOrd(sourceOrds[i].toInt(), rafCache) ?: continue
                    if (matchesSearchTerm(raf, offsets[i], lengths[i], term)) {
                        matched.add(i)
                    }
                }
            } finally {
                rafCache.values.forEach { runCatching { it.close() } }
            }
        }

        val matchingIndices = matched.toArray()
        val totalMatching = matchingIndices.size

        // Ordena apenas quando necessário; NAME_ASC/NAME_DESC usam prefixos lidos em streaming
        if (totalMatching > 1) {
            when (query.sort) {
                CatalogSortOrder.SIZE_DESC -> sortByPrimitiveKey(matchingIndices) { idx ->
                    val s = sizes[idx]
                    if (s < 0L) Long.MIN_VALUE else s
                }.also { matchingIndices.reverse() }
                CatalogSortOrder.SIZE_ASC -> sortByPrimitiveKey(matchingIndices) { idx ->
                    val s = sizes[idx]
                    if (s < 0L) Long.MAX_VALUE else s
                }
                CatalogSortOrder.CATEGORY_ASC -> sortByPrimitiveKey(matchingIndices) { idx ->
                    (types[idx].toLong() and 0xFFL)
                }
                CatalogSortOrder.NAME_ASC, CatalogSortOrder.NAME_DESC -> {
                    val sortKeys = readTitleSortKeys(matchingIndices)
                    val order = Array(matchingIndices.size) { it }
                    val descending = query.sort == CatalogSortOrder.NAME_DESC
                    order.sortWith { a, b ->
                        val cmp = sortKeys[a].compareTo(sortKeys[b])
                        if (descending) -cmp else cmp
                    }
                    val sorted = IntArray(matchingIndices.size)
                    for (k in order.indices) sorted[k] = matchingIndices[order[k]]
                    System.arraycopy(sorted, 0, matchingIndices, 0, sorted.size)
                }
            }
        }

        val maxPage = if (totalMatching <= 0) 0 else (totalMatching - 1) / pageSize
        val safePage = query.page.coerceIn(0, maxPage)
        val start = safePage * pageSize
        val end = minOf(totalMatching, start + pageSize)
        val pageItems = ArrayList<AuthorizedCatalogItem>((end - start).coerceAtLeast(0))

        val rafCache = HashMap<Int, RandomAccessFile>()
        try {
            for (k in start until end) {
                val idx = matchingIndices[k]
                val raf = openRafForOrd(sourceOrds[idx].toInt(), rafCache) ?: continue
                pageItems += readItemAt(raf, offsets[idx], lengths[idx])
            }
        } finally {
            rafCache.values.forEach { runCatching { it.close() } }
        }

        CatalogPageResult(
            items = pageItems,
            totalMatching = totalMatching,
            totalCatalog = count,
            page = safePage,
            pageSize = pageSize,
        )
    }

    override fun listSources(): List<CatalogSourceRecord> = synchronized(lock) {
        sources.values.sortedByDescending { it.updatedAtMillis }
    }

    override fun totalCount(): Int = synchronized(lock) { count }

    override fun removeSource(sourceId: String) = synchronized(lock) {
        if (sources.remove(sourceId) != null) {
            File(sourcesDir, "${safeSourceFileName(sourceId)}.bin").delete()
            File(sourcesDir, "${safeSourceFileName(sourceId)}.idx").delete()
            saveSourcesMetaLocked()
            rebuildIndexLocked()
        }
    }

    override fun clearAll() = synchronized(lock) {
        sources.clear()
        sourcesDir.listFiles().orEmpty().forEach { it.delete() }
        if (metaFile.exists()) metaFile.delete()
        count = 0
        sourceFiles.clear()
        sourceOrdinals.clear()
        ordinalToSourceId.clear()
    }

    override fun getItemById(id: String): AuthorizedCatalogItem? = synchronized(lock) {
        val targetHash = StreamingCatalogParser.fnv1a64(id)
        val rafCache = HashMap<Int, RandomAccessFile>()
        try {
            for (i in 0 until count) {
                if (idHashes[i] != targetHash) continue
                val raf = openRafForOrd(sourceOrds[i].toInt(), rafCache) ?: continue
                val candidate = readItemAt(raf, offsets[i], lengths[i])
                if (candidate.id == id) return candidate
            }
        } finally {
            rafCache.values.forEach { runCatching { it.close() } }
        }
        null
    }

    override fun getItemsByIds(ids: Collection<String>): List<AuthorizedCatalogItem> = synchronized(lock) {
        if (ids.isEmpty()) return emptyList()
        val idSet = ids.toHashSet()
        val hashSet = CompactLongSet(maxOf(16, idSet.size * 2))
        idSet.forEach { hashSet.add(StreamingCatalogParser.fnv1a64(it)) }
        val result = ArrayList<AuthorizedCatalogItem>(idSet.size)
        val rafCache = HashMap<Int, RandomAccessFile>()
        try {
            for (i in 0 until count) {
                if (!hashSet.contains(idHashes[i])) continue
                val raf = openRafForOrd(sourceOrds[i].toInt(), rafCache) ?: continue
                val item = readItemAt(raf, offsets[i], lengths[i])
                if (item.id in idSet) {
                    result += item
                    if (result.size == idSet.size) break
                }
            }
        } finally {
            rafCache.values.forEach { runCatching { it.close() } }
        }
        result
    }

    override fun updateItemAvailability(id: String, sizeBytes: Long, resumeCapability: ResumeCapability) {
        synchronized(lock) {
            val targetHash = StreamingCatalogParser.fnv1a64(id)
            for (i in 0 until count) {
                if (idHashes[i] == targetHash) {
                    sizes[i] = sizeBytes
                    break
                }
            }
        }
    }

    private fun buildExistingUrlHashes(excludeSourceId: String?): CompactLongSet = synchronized(lock) {
        val set = CompactLongSet(maxOf(1024, count * 2))
        val rafCache = HashMap<Int, RandomAccessFile>()
        try {
            for (i in 0 until count) {
                val ord = sourceOrds[i].toInt()
                val srcId = ordinalToSourceId.getOrNull(ord)
                if (excludeSourceId != null && srcId == excludeSourceId) continue
                val raf = openRafForOrd(ord, rafCache) ?: continue
                raf.seek(offsets[i])
                val data = ByteArray(lengths[i])
                raf.readFully(data)
                val dis = DataInputStream(data.inputStream())
                dis.readUTF() // title_norm
                dis.readUTF() // titleId_norm
                dis.readUTF() // contentId_norm
                dis.readUTF() // fileName_norm
                dis.readUTF() // origin_norm
                set.add(dis.readLong())
            }
        } finally {
            rafCache.values.forEach { runCatching { it.close() } }
        }
        set
    }

    private fun reloadFromDiskLocked() {
        sources.clear()
        if (metaFile.isFile) {
            val raw = runCatching { metaFile.readText(StandardCharsets.UTF_8) }.getOrNull()
            if (!raw.isNullOrBlank()) {
                val list = runCatching {
                    jsonCodec.decodeFromString(ListSerializer(CatalogSourceRecord.serializer()), raw)
                }.getOrDefault(emptyList())
                for (src in list) {
                    val bin = File(sourcesDir, "${safeSourceFileName(src.id)}.bin")
                    val idx = File(sourcesDir, "${safeSourceFileName(src.id)}.idx")
                    if (bin.isFile && idx.isFile) {
                        sources[src.id] = src
                    }
                }
            }
        }
        rebuildIndexLocked()
    }

    private fun rebuildIndexLocked() {
        count = 0
        sourceFiles.clear()
        sourceOrdinals.clear()
        ordinalToSourceId.clear()

        var totalRows = 0
        for (srcId in sources.keys) {
            val idxFile = File(sourcesDir, "${safeSourceFileName(srcId)}.idx")
            if (idxFile.isFile) totalRows += (idxFile.length() / IDX_ENTRY_BYTES).toInt()
        }
        ensureCapacity(totalRows)

        for (srcId in sources.keys) {
            val safeName = safeSourceFileName(srcId)
            val binFile = File(sourcesDir, "$safeName.bin")
            val idxFile = File(sourcesDir, "$safeName.idx")
            if (!binFile.isFile || !idxFile.isFile) continue
            val ord = ordinalToSourceId.size
            ordinalToSourceId += srcId
            sourceOrdinals[srcId] = ord
            sourceFiles[srcId] = binFile

            DataInputStream(BufferedInputStream(FileInputStream(idxFile), 32 * 1024)).use { dis ->
                val entries = (idxFile.length() / IDX_ENTRY_BYTES).toInt()
                for (e in 0 until entries) {
                    val off = dis.readLong()
                    val len = dis.readInt()
                    val sz = dis.readLong()
                    val typeB = dis.readByte()
                    val regB = dis.readByte()
                    val idH = dis.readLong()
                    offsets[count] = off
                    lengths[count] = len
                    sizes[count] = sz
                    types[count] = typeB
                    regions[count] = regB
                    sourceOrds[count] = ord.toShort()
                    idHashes[count] = idH
                    count++
                }
            }
        }
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= offsets.size) return
        val newCap = maxOf(needed, offsets.size * 2)
        offsets = offsets.copyOf(newCap)
        lengths = lengths.copyOf(newCap)
        sizes = sizes.copyOf(newCap)
        types = types.copyOf(newCap)
        regions = regions.copyOf(newCap)
        sourceOrds = sourceOrds.copyOf(newCap)
        idHashes = idHashes.copyOf(newCap)
    }

    private fun saveSourcesMetaLocked() {
        val temp = File(baseDir, "sources-meta.tmp")
        val content = jsonCodec.encodeToString(ListSerializer(CatalogSourceRecord.serializer()), sources.values.toList())
        temp.writeText(content, StandardCharsets.UTF_8)
        replaceFileAtomically(temp, metaFile)
    }

    private fun openRafForOrd(ord: Int, cache: MutableMap<Int, RandomAccessFile>): RandomAccessFile? {
        cache[ord]?.let { return it }
        val srcId = ordinalToSourceId.getOrNull(ord) ?: return null
        val file = sourceFiles[srcId] ?: return null
        if (!file.isFile) return null
        return RandomAccessFile(file, "r").also { cache[ord] = it }
    }

    private fun matchesSearchTerm(raf: RandomAccessFile, offset: Long, len: Int, term: String): Boolean {
        raf.seek(offset)
        val data = ByteArray(len)
        raf.readFully(data)
        val dis = DataInputStream(data.inputStream())
        val titleNorm = dis.readUTF()
        val tidNorm = dis.readUTF()
        val cidNorm = dis.readUTF()
        val fileNorm = dis.readUTF()
        val originNorm = dis.readUTF()
        return term in titleNorm || term in tidNorm || term in cidNorm || term in fileNorm || term in originNorm
    }

    private fun readTitleSortKeys(indices: IntArray): Array<String> {
        val keys = Array(indices.size) { "" }
        val rafCache = HashMap<Int, RandomAccessFile>()
        try {
            for (k in indices.indices) {
                val idx = indices[k]
                val raf = openRafForOrd(sourceOrds[idx].toInt(), rafCache) ?: continue
                raf.seek(offsets[idx])
                val utfLen = raf.readUnsignedShort()
                val buf = ByteArray(minOf(utfLen, 64))
                raf.readFully(buf)
                keys[k] = String(buf, StandardCharsets.UTF_8).lowercase(Locale.ROOT)
            }
        } finally {
            rafCache.values.forEach { runCatching { it.close() } }
        }
        return keys
    }

    private fun readItemAt(raf: RandomAccessFile, offset: Long, len: Int): AuthorizedCatalogItem {
        raf.seek(offset)
        val data = ByteArray(len)
        raf.readFully(data)
        val dis = DataInputStream(data.inputStream())
        dis.readUTF() // title_norm
        dis.readUTF() // titleId_norm
        dis.readUTF() // contentId_norm
        dis.readUTF() // fileName_norm
        dis.readUTF() // origin_norm
        dis.readLong() // url dedup hash
        val id = dis.readUTF()
        val srcId = dis.readUTF()
        val title = dis.readUTF()
        val titleId = dis.readUTF()
        val contentId = dis.readUTF()
        val regionOrd = dis.readByte().toInt() and 0xFF
        val typeOrd = dis.readByte().toInt() and 0xFF
        val version = dis.readUTF()
        val sizeBytes = dis.readLong()
        val url = dis.readUTF()
        val fileName = dis.readUTF()
        val origin = dis.readUTF()
        val distribution = dis.readUTF()
        val verificationJson = dis.readUTF()
        val resumeOrd = dis.readByte().toInt() and 0xFF
        val verification = if (verificationJson.isNotEmpty()) {
            runCatching { jsonCodec.decodeFromString(ExpectedVerification.serializer(), verificationJson) }.getOrNull()
        } else {
            null
        }
        return AuthorizedCatalogItem(
            id = id,
            title = title,
            titleId = titleId,
            contentId = contentId,
            region = CatalogRegion.entries.getOrElse(regionOrd) { CatalogRegion.GLOBAL },
            type = CatalogContentType.entries.getOrElse(typeOrd) { CatalogContentType.OTHER },
            version = version,
            sizeBytes = sizeBytes,
            url = url,
            fileName = fileName,
            origin = origin,
            distribution = distribution,
            verification = verification,
            resumeCapability = ResumeCapability.entries.getOrElse(resumeOrd) { ResumeCapability.UNKNOWN },
            sourceId = srcId,
        )
    }

    private fun sortByPrimitiveKey(indices: IntArray, keyFn: (Int) -> Long) {
        val keys = LongArray(indices.size) { keyFn(indices[it]) }
        quickSortPaired(indices, keys, 0, indices.lastIndex)
    }

    private fun quickSortPaired(indices: IntArray, keys: LongArray, left: Int, right: Int) {
        var i = left
        var j = right
        val pivot = keys[(left + right) ushr 1]
        while (i <= j) {
            while (keys[i] < pivot) i++
            while (keys[j] > pivot) j--
            if (i <= j) {
                val ti = indices[i]; indices[i] = indices[j]; indices[j] = ti
                val tk = keys[i]; keys[i] = keys[j]; keys[j] = tk
                i++; j--
            }
        }
        if (left < j) quickSortPaired(indices, keys, left, j)
        if (i < right) quickSortPaired(indices, keys, i, right)
    }

    private fun safeSourceFileName(sourceId: String): String =
        java.lang.Long.toUnsignedString(StreamingCatalogParser.fnv1a64(sourceId), 16)

    private fun replaceFileAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: IOException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private class IntArrayBuilder(initialCapacity: Int) {
        private var data = IntArray(maxOf(16, initialCapacity))
        private var size = 0

        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = v
        }

        fun toArray(): IntArray = data.copyOf(size)
    }

    /** Tabela hash open-addressed primitiva (`Long`) para deduplicação com memória mínima (~16 bytes/chave). */
    private class CompactLongSet(initialCapacity: Int) {
        private var table: LongArray
        private var used: Int = 0
        private var hasZero: Boolean = false

        init {
            var cap = 16
            while (cap < initialCapacity) cap = cap shl 1
            table = LongArray(cap)
        }

        fun contains(rawValue: Long): Boolean {
            if (rawValue == 0L) return hasZero
            val mask = table.size - 1
            var idx = mix(rawValue) and mask
            while (true) {
                val cur = table[idx]
                if (cur == 0L) return false
                if (cur == rawValue) return true
                idx = (idx + 1) and mask
            }
        }

        fun add(rawValue: Long): Boolean {
            if (rawValue == 0L) {
                if (hasZero) return false
                hasZero = true
                return true
            }
            if ((used + 1) * 10 >= table.size * 7) rehash()
            val mask = table.size - 1
            var idx = mix(rawValue) and mask
            while (true) {
                val cur = table[idx]
                if (cur == 0L) {
                    table[idx] = rawValue
                    used++
                    return true
                }
                if (cur == rawValue) return false
                idx = (idx + 1) and mask
            }
        }

        private fun rehash() {
            val old = table
            table = LongArray(old.size * 2)
            used = 0
            for (v in old) {
                if (v != 0L) add(v)
            }
        }

        private fun mix(x: Long): Int {
            var z = x
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            z = z xor (z ushr 31)
            return z.toInt()
        }
    }

    companion object {
        // offset(8) + len(4) + size(8) + type(1) + region(1) + idHash(8) = 30 bytes
        private const val IDX_ENTRY_BYTES = 30
    }
}

internal interface OptionalMultiDocBridge {
    suspend fun pickMultiple(): List<String>
    fun openLocalFileStream(path: String): java.io.InputStream
    fun querySize(uriOrPath: String): Long
}

internal object OptionalHostBridge {
    fun resolveMultiPicker(host: dev.celldroid.api.HostServices): OptionalMultiDocBridge? = try {
        MultiDocBridgeFactory.wrapOrNull(host)
    } catch (_: LinkageError) {
        null
    } catch (_: ClassNotFoundException) {
        null
    }

    fun openSqliteRepository(host: dev.celldroid.api.HostServices, dbName: String): CatalogRepository? = try {
        SqliteRepoBridgeFactory.openOrNull(host, dbName)
    } catch (_: LinkageError) {
        null
    } catch (_: ClassNotFoundException) {
        null
    }
}

private object MultiDocBridgeFactory {
    fun wrapOrNull(host: dev.celldroid.api.HostServices): OptionalMultiDocBridge? {
        val picker = host as? dev.celldroid.api.ModuleMultiDocumentPicker ?: return null
        return object : OptionalMultiDocBridge {
            override suspend fun pickMultiple(): List<String> = picker.pickMultiple()
            override fun openLocalFileStream(path: String): java.io.InputStream = picker.openLocalFileStream(path)
            override fun querySize(uriOrPath: String): Long = picker.querySize(uriOrPath)
        }
    }
}

private object SqliteRepoBridgeFactory {
    fun openOrNull(host: dev.celldroid.api.HostServices, dbName: String): CatalogRepository? {
        val svc = host as? dev.celldroid.api.ModuleSqlDatabaseService ?: return null
        val db = runCatching { svc.openDatabase(dbName) }.getOrNull() ?: return null
        return SqliteCatalogRepository(db)
    }
}
