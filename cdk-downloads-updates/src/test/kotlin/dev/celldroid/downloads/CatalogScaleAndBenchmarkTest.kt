package dev.celldroid.downloads

import dev.celldroid.api.ModuleSqlDatabase
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CatalogScaleAndBenchmarkTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------------
    // 1. Escala e Benchmarks (20k, 50k, 100k registros) — Zero Truncamento
    // ------------------------------------------------------------------

    @Test
    fun benchmarkScale20k50kAnd100kRecordsWithLowRamAndFastPagination() {
        val counts = listOf(20_000, 50_000, 100_000)
        println("=== BENCHMARK StreamingCatalogParser + DiskIndexedCatalogRepository ===")
        println(String.format(Locale.ROOT, "%-8s | %-10s | %-10s | %-11s | %-10s | %-10s", "Rows", "File MiB", "Import ms", "Rows/s", "Page ms", "Heap Δ MiB"))

        for (total in counts) {
            val catalogFile = tmp.newFile("bench_${total}.tsv")
            catalogFile.bufferedWriter(StandardCharsets.UTF_8, 64 * 1024).use { writer ->
                writer.write("Title ID\tRegion\tName\tPKG direct link\tRAP\tContent ID\tFile Size\tCategory\n")
                for (i in 0 until total) {
                    val reg = when (i % 4) {
                        0 -> "US"
                        1 -> "EU"
                        2 -> "JP"
                        else -> "ALL"
                    }
                    val cat = when (i % 5) {
                        0 -> "GAME"
                        1 -> "DLC"
                        2 -> "DEMO"
                        3 -> "THEME"
                        else -> "AVATAR"
                    }
                    val tid = String.format(Locale.ROOT, "HB%02d%05d", i % 99, i % 99_999)
                    val size = (i.toLong() + 1L) * 1024L * 128L
                    writer.write("$tid\t$reg\tCatalog Item #$i\thttps://cdn.example.org/pkgs/item_$i.pkg\tNONE\t\t$size\t$cat\n")
                }
            }
            val fileBytes = catalogFile.length()

            val repoDir = tmp.newFolder("bench_repo_$total")
            val repo = DiskIndexedCatalogRepository(repoDir)
            val src = CatalogSourceRecord(
                id = "bench_$total",
                label = "bench_$total.tsv",
                location = catalogFile.absolutePath,
            )

            forceGc()
            val heapBefore = usedHeapBytes()
            val startNs = System.nanoTime()
            val session = repo.openImportSession(src, replaceSource = true)
            val report = catalogFile.inputStream().buffered(64 * 1024).use { input ->
                StreamingCatalogParser.parseStream(
                    input = input,
                    originLabel = src.label,
                    sourceId = src.id,
                    totalBytesHint = fileBytes,
                    config = CatalogImportConfig(maxFileBytes = CatalogImportConfig.LIMIT_128_MIB),
                    onBatch = { batch -> session.addBatch(batch) },
                )
            }
            session.commit(report.format, System.currentTimeMillis())
            val importMs = (System.nanoTime() - startNs) / 1_000_000L

            assertEquals("Todos os $total registros devem ser importados sem truncamento", total, repo.totalCount())
            assertEquals(CatalogImportErrorCode.NONE, report.errorCode)
            assertEquals(total, session.acceptedCount)
            assertEquals(0, report.rejected)
            assertEquals(0, session.duplicateCount)

            val queryStartNs = System.nanoTime()
            val page0 = repo.query(CatalogQuery(page = 0, pageSize = 50, sort = CatalogSortOrder.SIZE_DESC))
            val pageMid = repo.query(CatalogQuery(page = total / 100, pageSize = 50, sort = CatalogSortOrder.SIZE_DESC))
            val filtered = repo.query(
                CatalogQuery(
                    region = CatalogRegion.USA,
                    type = CatalogContentType.AVATAR,
                    page = 0,
                    pageSize = 50,
                    sort = CatalogSortOrder.SIZE_ASC,
                ),
            )
            val queryMs = (System.nanoTime() - queryStartNs) / 1_000_000L
            forceGc()
            val heapAfter = usedHeapBytes()

            assertEquals(50, page0.items.size)
            assertEquals(total, page0.totalMatching)
            assertEquals(50, pageMid.items.size)
            assertTrue(filtered.totalMatching > 0)
            assertTrue(filtered.items.size <= 50)
            assertTrue(filtered.items.all { it.region == CatalogRegion.USA && it.type == CatalogContentType.AVATAR })

            val fileMiB = fileBytes / (1024.0 * 1024.0)
            val rowsPerSec = if (importMs > 0L) (total * 1000L) / importMs else total.toLong()
            val heapDeltaMiB = (heapAfter - heapBefore) / (1024.0 * 1024.0)
            println(
                String.format(
                    Locale.ROOT,
                    "%-8d | %10.2f | %10d | %11d | %10d | %10.2f",
                    total, fileMiB, importMs, rowsPerSec, queryMs, heapDeltaMiB,
                ),
            )

            // Verifica recarga offline em uma nova instância do repositório
            if (total == 20_000) {
                val reloaded = DiskIndexedCatalogRepository(repoDir)
                assertEquals(total, reloaded.totalCount())
                val reloadedPage = reloaded.query(CatalogQuery(page = 0, pageSize = 50, sort = CatalogSortOrder.SIZE_DESC))
                assertEquals(50, reloadedPage.items.size)
            }
            repo.close()
        }
    }

    // ------------------------------------------------------------------
    // 2. Arquivos > 4 MiB e Limite Configurável
    // ------------------------------------------------------------------

    @Test
    fun streamsFileLargerThan4MiBAndEnforcesConfiguredLimit() {
        val bigFile = tmp.newFile("over_4mib.tsv")
        bigFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
            writer.write("Title ID\tRegion\tName\tPKG direct link\tRAP\tFile Size\n")
            var idx = 0
            while (bigFile.length() < 5L * 1024L * 1024L) {
                writer.write("HBMG00001\tALL\tLarge Catalog Package Entry Number $idx with extra metadata padding\thttps://cdn.example.org/big/pkg_$idx.pkg\tNONE\t1048576\n")
                if (idx % 200 == 0) writer.flush()
                idx++
            }
        }
        assertTrue("Arquivo de teste deve exceder 4 MiB", bigFile.length() > 4L * 1024L * 1024L)

        var imported = 0
        val okReport = bigFile.inputStream().use { input ->
            StreamingCatalogParser.parseStream(
                input = input,
                originLabel = bigFile.name,
                config = CatalogImportConfig(maxFileBytes = CatalogImportConfig.DEFAULT_MAX_CATALOG_BYTES),
            ) { batch ->
                imported += batch.size
                0
            }
        }
        assertEquals(CatalogImportErrorCode.NONE, okReport.errorCode)
        assertTrue(imported > 10_000)

        // Com limite de 1 MiB, o arquivo de 5 MiB deve falhar explicitamente com FILE_TOO_LARGE
        val limitedReport = bigFile.inputStream().use { input ->
            StreamingCatalogParser.parseStream(
                input = input,
                originLabel = bigFile.name,
                config = CatalogImportConfig(maxFileBytes = 1024L * 1024L),
            ) { 0 }
        }
        assertEquals(CatalogImportErrorCode.FILE_TOO_LARGE, limitedReport.errorCode)
    }

    // ------------------------------------------------------------------
    // 3. Compatibilidade NoPayStation, PKGi, BOM, CRLF, JSON Streaming, Categorias e Header Inválido
    // ------------------------------------------------------------------

    @Test
    fun parsesNpsPkgiSemicolonJsonStreamingBomCrlfAvatarsAndUnrecognizedHeader() {
        val sha256 = "a".repeat(64)
        val sha1 = "b".repeat(40)

        // 3.1 NPS TSV com colunas embaralhadas, BOM, CRLF, MISSING, RAP neutro vs proibido, Download .RAP file
        val npsShuffled = "\uFEFF" + listOf(
            "File Size\tName\tPKG direct link\tDownload .RAP file\tSHA256\tSHA1\tTitle ID\tCategory\tRegion\tRAP",
            "102400\tAvatar Livre\thttps://cdn.example.org/avatar_free.pkg\t\t$sha256\t$sha1\tNPUB90001\tAvatars\tUS\tNOT REQUIRED",
            "204800\tLink Ausente\tMISSING\t\t\t\tNPUB90002\tJogos\tUS\tNONE",
            "307200\tCom RAP Proibido\thttps://cdn.example.org/bad1.pkg\thttps://cdn.example.org/item.rap\t\t\tNPUB90003\tGames\tEU\tNONE",
            "409600\tChave Hex Proibida\thttps://cdn.example.org/bad2.pkg\t\t\t\tNPUB90004\tComplementos\tJP\t0123456789ABCDEF0123456789ABCDEF",
            "512000\tTema Público\thttps://cdn.example.org/theme.pkg\t\t\t\tNPJB90005\tTemas\tJP\t00000000000000000000000000000000",
        ).joinToString("\r\n")

        val npsReport = AuthorizedCatalogParser.parse(npsShuffled, "nps_shuffled.tsv")
        assertEquals(CatalogFormat.NPS_TSV, npsReport.format)
        assertEquals(2, npsReport.items.size)
        assertEquals(3, npsReport.rejectedCount)
        assertEquals(1, npsReport.missingOrInvalidUrlRejected)
        assertEquals(2, npsReport.forbiddenLicenseRejected)
        assertEquals(CatalogContentType.AVATAR, npsReport.items[0].type)
        assertEquals(HashAlgorithm.SHA256, npsReport.items[0].verification?.algorithm)
        assertEquals(HashAlgorithm.SHA1, npsReport.items[0].verification?.secondaryVerification?.algorithm)
        assertEquals(CatalogContentType.THEME, npsReport.items[1].type)

        // 3.2 PKGi 8 colunas sem cabeçalho
        val pkgi = listOf(
            "UP0001-NPUB90111_00-FREEAVATAR000001,0,PKGi Free Avatar,Public avatar,,https://cdn.example.org/pkgi_av.pkg,65536,$sha256",
            "UP0001-NPUB90112_00-LOCKEDDLC0000001,0,Locked DLC,Desc,F0E1D2C3B4A5968778695A4B3C2D1E0F,https://cdn.example.org/pkgi_dlc.pkg,65536,",
        ).joinToString("\n")
        val pkgiReport = AuthorizedCatalogParser.parse(pkgi, "pkgi_avatars.txt")
        assertEquals(CatalogFormat.PKGI_CSV, pkgiReport.format)
        assertEquals(1, pkgiReport.items.size)
        assertEquals(1, pkgiReport.forbiddenLicenseRejected)
        assertEquals(CatalogContentType.AVATAR, pkgiReport.items.single().type)

        // 3.3 CSV com ponto-e-vírgula, aspas escapadas e linha com aspas não fechadas
        val semiCsv = listOf(
            "title;url;type;size",
            "\"Item \"\"Aspas\"\"\";https://cdn.example.org/quoted.pkg;Atualizações;4096",
            "\"Quebrado;https://cdn.example.org/broken.pkg;DLC;1024",
            "\"Valido Depois\";https://cdn.example.org/after.pkg;Complementos;2048",
        ).joinToString("\n")
        val semiReport = AuthorizedCatalogParser.parse(semiCsv, "lista.csv")
        assertEquals(2, semiReport.items.size)
        assertEquals(1, semiReport.malformedRowRejected)
        assertEquals("Item \"Aspas\"", semiReport.items[0].title)
        assertEquals(CatalogContentType.UPDATE, semiReport.items[0].type)
        assertEquals(CatalogContentType.DLC, semiReport.items[1].type)

        // 3.4 Streaming JSON com wrapper "data" e categoria inferida pelo nome do arquivo
        val jsonText = """
            {"source": "Portal Aberto", "data": [
              {"name": "Profile Icon 1", "url": "https://cdn.example.org/icon1.pkg", "size": 1000},
              {"name": "HTTP Inseguro", "url": "http://cdn.example.org/http_bad.pkg", "size": 1000}
            ]}
        """.trimIndent()
        val jsonReport = AuthorizedCatalogParser.parse(jsonText, "avatars.json")
        assertEquals(CatalogFormat.JSON, jsonReport.format)
        assertEquals("Portal Aberto", jsonReport.originLabel)
        assertEquals(1, jsonReport.items.size)
        assertEquals(CatalogContentType.AVATAR, jsonReport.items.single().type)
        assertEquals(1, jsonReport.publicHttpRejectedCount)

        // 3.5 Cabeçalho não reconhecido -> UNRECOGNIZED_HEADER
        val badHeader = "foo,bar,baz\n1,2,3\n4,5,6\n"
        val badReport = AuthorizedCatalogParser.parse(badHeader, "unknown.csv")
        assertEquals(CatalogImportErrorCode.UNRECOGNIZED_HEADER, badReport.errorCode)
        assertTrue(badReport.items.isEmpty())
    }

    // ------------------------------------------------------------------
    // 4. Deduplicação Multi-Fonte, Cancelamento, Rollback e Preservação
    // ------------------------------------------------------------------

    @Test
    fun deduplicatesAcrossSourcesAndPreservesPreviousCatalogOnCancel() {
        val repoDir = tmp.newFolder("dedup_cancel_repo")
        val repo = DiskIndexedCatalogRepository(repoDir)

        val src1Csv = """
            title,url,type,size
            Item Um,https://cdn.example.org/one.pkg,GAME,1000
            Item Um Dup,https://cdn.example.org/one.pkg,GAME,1000
            Item Dois,https://cdn.example.org/two.pkg,DEMO,2000
        """.trimIndent()
        val s1 = repo.openImportSession(CatalogSourceRecord("s1", "s1.csv", "s1.csv"))
        val r1 = StreamingCatalogParser.parseStream(ByteArrayInputStream(src1Csv.toByteArray()), "s1.csv", "s1") {
            s1.addBatch(it)
        }
        s1.commit(r1.format, 100L)
        assertEquals(2, repo.totalCount())
        assertEquals(1, s1.duplicateCount)

        // Segunda fonte mescla sem apagar s1 e remove duplicata cruzada
        val src2Csv = """
            title,url,type,size
            Item Dois Repetido,https://cdn.example.org/two.pkg,DEMO,2000
            Item Tres,https://cdn.example.org/three.pkg,THEME,3000
        """.trimIndent()
        val s2 = repo.openImportSession(CatalogSourceRecord("s2", "s2.csv", "s2.csv"))
        val r2 = StreamingCatalogParser.parseStream(ByteArrayInputStream(src2Csv.toByteArray()), "s2.csv", "s2") {
            s2.addBatch(it)
        }
        s2.commit(r2.format, 200L)
        assertEquals(3, repo.totalCount())
        assertEquals(1, s2.duplicateCount)

        // Importação cancelada no meio não altera os 3 itens existentes
        var cancelFlag = false
        val sCancel = repo.openImportSession(CatalogSourceRecord("s1", "s1.csv", "s1.csv"), replaceSource = true)
        val rCancel = StreamingCatalogParser.parseStream(
            input = ByteArrayInputStream(src1Csv.toByteArray()),
            originLabel = "s1.csv",
            sourceId = "s1",
            isCancelled = { cancelFlag },
        ) { batch ->
            cancelFlag = true
            sCancel.addBatch(batch)
        }
        assertTrue(rCancel.cancelled)
        assertEquals(CatalogImportErrorCode.CANCELLED, rCancel.errorCode)
        sCancel.rollback()
        assertEquals(3, repo.totalCount())
        repo.close()
    }

    // ------------------------------------------------------------------
    // 5. Política de Redirecionamento, Retry HTTP, HTTPS Check, Disponibilidade e Hash Duplo
    // ------------------------------------------------------------------

    @Test
    fun redirectsRetryHttpsProbeAvailabilityAndDualHashVerification() = runBlocking {
        // Redirecionamentos seguros vs bloqueados
        assertTrue(
            AuthorizedContentPolicy.validateRedirect(
                "https://cdn.example.org/a.pkg",
                "https://mirror.example.org/b.pkg",
            ).allowed,
        )
        assertEquals(
            UrlRejectReason.INVALID_REDIRECT,
            AuthorizedContentPolicy.validateRedirect(
                "https://cdn.example.org/a.pkg",
                "http://mirror.example.org/b.pkg",
            ).reason,
        )
        assertEquals(
            UrlRejectReason.SSRF_REDIRECT_BLOCKED,
            AuthorizedContentPolicy.validateRedirect(
                "https://cdn.example.org/a.pkg",
                "https://192.168.1.10/secret.pkg",
            ).reason,
        )
        assertEquals(
            UrlRejectReason.REDIRECT_LOOP,
            AuthorizedContentPolicy.validateRedirect(
                "https://cdn.example.org/a.pkg",
                "https://cdn.example.org/a.pkg",
                visitedUrls = setOf("https://cdn.example.org/a.pkg"),
            ).reason,
        )
        assertEquals(
            UrlRejectReason.FORBIDDEN_FILE_OR_EXTENSION,
            AuthorizedContentPolicy.validateRedirect(
                "https://cdn.example.org/a.pkg",
                "https://cdn.example.org/keys.rap",
            ).reason,
        )

        // Retry automático recuperando de IOException e HTTP 503 na 3ª tentativa
        var attempts = 0
        val retryValue = HttpRetryExecutor.execute(maxAttempts = 3, retryDelayMs = 0L) {
            attempts++
            when (attempts) {
                1 -> throw IOException("Reset")
                2 -> throw RetryableHttpStatusException(503)
                else -> "OK"
            }
        }
        assertEquals("OK", retryValue)
        assertEquals(3, attempts)

        // Verificação de disponibilidade HTTPS e sonda de pacote com Range
        val ws = ModuleWorkspacePaths(tmp.newFolder("probe_ws"))
        val fakeClient = object : HttpStreamClient {
            override suspend fun <T> stream(
                url: String,
                headers: Map<String, String>,
                allowHttpsPromotion: Boolean,
                consume: suspend (Int, Map<String, String>, java.io.InputStream) -> T,
            ): T {
                return when {
                    url == "https://public.example.org/list.tsv" -> consume(200, emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    url == "https://cdn.example.org/pkg.pkg" -> consume(
                        206,
                        mapOf("content-range" to "bytes 0-0/1048576", "accept-ranges" to "bytes"),
                        ByteArrayInputStream(byteArrayOf(0)),
                    )
                    else -> consume(404, emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
            }
        }
        val engine = DownloadQueueEngine(ws, TransferQueuePersistence(ws), fakeClient, retryDelayMs = 0L)
        val httpsCheck = engine.checkHttpsAvailability("http://public.example.org/list.tsv")
        assertTrue(httpsCheck.upgradedFromHttp)
        assertTrue(httpsCheck.available)
        assertEquals(200, httpsCheck.httpStatus)

        val avail = engine.probePackageAvailability(
            AuthorizedCatalogItem(
                id = "item1",
                title = "Pkg",
                url = "https://cdn.example.org/pkg.pkg",
                fileName = "pkg.pkg",
            ),
        )
        assertTrue(avail.available)
        assertEquals(1_048_576L, avail.sizeBytes)
        assertEquals(ResumeCapability.SUPPORTED, avail.resumeCapability)

        // Hash duplo SHA-256 + SHA-1 em uma única passada
        val dataFile = tmp.newFile("dual_hash.bin").apply { writeBytes("payload-integrity-check".toByteArray()) }
        val sha256 = digestHex("SHA-256", dataFile.readBytes())
        val sha1 = digestHex("SHA-1", dataFile.readBytes())
        val dualOk = PackageFileVerifier.verifyFile(
            file = dataFile,
            targetFileName = dataFile.name,
            expectedTotalBytes = dataFile.length(),
            verification = ExpectedVerification(
                algorithm = HashAlgorithm.SHA256,
                hexDigest = sha256,
                secondaryVerification = ExpectedVerification(HashAlgorithm.SHA1, sha1),
            ),
        )
        assertTrue(dualOk.ok)
        assertTrue(dualOk.verifiedHashSummary.orEmpty().contains("SHA-256"))
        assertTrue(dualOk.verifiedHashSummary.orEmpty().contains("SHA-1"))

        val dualBadSecondary = PackageFileVerifier.verifyFile(
            file = dataFile,
            targetFileName = dataFile.name,
            expectedTotalBytes = dataFile.length(),
            verification = ExpectedVerification(
                algorithm = HashAlgorithm.SHA256,
                hexDigest = sha256,
                secondaryVerification = ExpectedVerification(HashAlgorithm.SHA1, "0".repeat(40)),
            ),
        )
        assertFalse(dualBadSecondary.ok)
        assertEquals(TransferErrorCode.CONTENT_VERIFICATION_FAILED, dualBadSecondary.errorCode)
    }

    // ------------------------------------------------------------------
    // 6. SqliteCatalogRepository (harness SQL/transacional em JVM)
    // ------------------------------------------------------------------

    @Test
    fun sqliteRepositoryCreatesSchemaIndexesUsesBatchTransactionsAndRollsBack() {
        val db = RecordingModuleSqlDatabase()
        val repo = SqliteCatalogRepository(db)

        // Verifica criação de todas as tabelas e 7 índices obrigatórios
        assertTrue(db.executedSql.any { it.contains("CREATE TABLE IF NOT EXISTS catalog_items") })
        assertTrue(db.executedSql.any { it.contains("CREATE TABLE IF NOT EXISTS catalog_items_stage") })
        assertTrue(db.executedSql.any { it.contains("CREATE TABLE IF NOT EXISTS catalog_sources") })
        listOf(
            "idx_items_dedup",
            "idx_items_title_norm",
            "idx_items_title_id",
            "idx_items_content_id",
            "idx_items_source_id",
            "idx_items_cat_reg_size",
            "idx_items_url",
        ).forEach { idxName ->
            assertTrue("Índice ausente: $idxName", db.executedSql.any { it.contains(idxName) })
        }

        // Batch chunking + commit transacional
        val session = repo.openImportSession(CatalogSourceRecord("src1", "src1.tsv", "src1.tsv"))
        val sampleItems = (1..3).map { i ->
            AuthorizedCatalogItem(
                id = "id_$i",
                title = "Item $i",
                titleId = "HB000000$i",
                region = CatalogRegion.USA,
                type = CatalogContentType.GAME,
                sizeBytes = i * 1000L,
                url = "https://cdn.example.org/item_$i.pkg",
                fileName = "item_$i.pkg",
                sourceId = "src1",
            )
        }
        session.addBatch(sampleItems)
        assertEquals(1, db.batchCalls)
        assertEquals(3, db.stageRows.size)
        session.commit(CatalogFormat.NPS_TSV, 1234L)
        assertEquals(3, db.committedRows.size)
        assertEquals(0, db.stageRows.size)
        assertTrue(db.transactionsCommitted >= 2)

        // Rollback preserva registros anteriores
        val badSession = repo.openImportSession(CatalogSourceRecord("src1", "src1.tsv", "src1.tsv"))
        badSession.addBatch(listOf(sampleItems[0].copy(id = "temp", url = "https://cdn.example.org/temp.pkg")))
        badSession.rollback()
        assertEquals(0, db.stageRows.size)
        assertEquals(3, db.committedRows.size)

        // Verifica geração de SQL paginado LIMIT ? OFFSET ?
        val page = repo.query(CatalogQuery(search = "item", region = CatalogRegion.USA, type = CatalogContentType.GAME, page = 0, pageSize = 50))
        assertNotNull(page)
        assertTrue(db.queriedSql.any { it.contains("LIMIT ? OFFSET ?") })
    }

    private fun usedHeapBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    private fun forceGc() {
        System.gc()
        Thread.sleep(30)
    }

    private fun digestHex(algorithm: String, bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }

    /** Harness leve de [ModuleSqlDatabase] para testar SQL, índices, lotes e rollback em JVM pura. */
    private class RecordingModuleSqlDatabase : ModuleSqlDatabase {
        val executedSql = mutableListOf<String>()
        val queriedSql = mutableListOf<String>()
        var batchCalls = 0
        var transactionsCommitted = 0
        val stageRows = LinkedHashMap<String, List<Any?>>()
        val committedRows = LinkedHashMap<String, List<Any?>>()
        val sources = LinkedHashMap<String, List<Any?>>()

        override fun execSql(sql: String, bindArgs: List<Any?>) {
            val clean = sql.trimStart()
            executedSql += clean
            when {
                clean.startsWith("DELETE FROM catalog_items_stage WHERE source_id") -> {
                    val srcId = bindArgs.firstOrNull()?.toString()
                    stageRows.entries.removeIf { it.value[1] == srcId }
                }
                clean.startsWith("DELETE FROM catalog_items WHERE source_id") -> {
                    val srcId = bindArgs.firstOrNull()?.toString()
                    committedRows.entries.removeIf { it.value[1] == srcId }
                }
                clean.startsWith("INSERT OR IGNORE INTO catalog_items ") ||
                    clean.startsWith("INSERT OR IGNORE INTO catalog_items(") -> {
                    val srcId = bindArgs.firstOrNull()?.toString()
                    stageRows.values.filter { it[1] == srcId }.forEach { row ->
                        val dedupKey = row[2].toString()
                        committedRows.putIfAbsent(dedupKey, row)
                    }
                }
                clean.startsWith("INSERT OR REPLACE INTO catalog_sources") -> {
                    sources[bindArgs[0].toString()] = bindArgs
                }
            }
        }

        override fun executeBatch(sql: String, rows: List<List<Any?>>) {
            batchCalls++
            executedSql += sql
            if (sql.contains("INTO catalog_items_stage")) {
                for (row in rows) {
                    val key = "${row[1]}|${row[2]}"
                    stageRows.putIfAbsent(key, row)
                }
            }
        }

        override fun query(sql: String, bindArgs: List<Any?>): List<List<Any?>> {
            queriedSql += sql
            return when {
                sql.contains("FROM catalog_sources") -> sources.values.toList()
                sql.contains("FROM catalog_items") -> committedRows.values.take(50).map { row ->
                    listOf(row[0], row[1], row[3], row[5], row[6], row[7], row[8], row[9], row[10], row[11], row[12], row[14], row[16], row[17], row[18])
                }
                else -> emptyList()
            }
        }

        override fun queryScalarLong(sql: String, bindArgs: List<Any?>): Long {
            queriedSql += sql
            return when {
                sql.contains("FROM catalog_items_stage WHERE source_id") -> {
                    val srcId = bindArgs.firstOrNull()?.toString()
                    stageRows.values.count { it[1] == srcId }.toLong()
                }
                sql.contains("FROM catalog_items WHERE source_id") -> {
                    val srcId = bindArgs.firstOrNull()?.toString()
                    committedRows.values.count { it[1] == srcId }.toLong()
                }
                sql.contains("FROM catalog_items") -> committedRows.size.toLong()
                else -> 0L
            }
        }

        override fun <T> inTransaction(block: () -> T): T {
            val backupStage = LinkedHashMap(stageRows)
            val backupCommitted = LinkedHashMap(committedRows)
            val backupSources = LinkedHashMap(sources)
            return try {
                val out = block()
                transactionsCommitted++
                out
            } catch (e: Throwable) {
                stageRows.clear(); stageRows.putAll(backupStage)
                committedRows.clear(); committedRows.putAll(backupCommitted)
                sources.clear(); sources.putAll(backupSources)
                throw e
            }
        }

        override fun close() {}
    }
}
