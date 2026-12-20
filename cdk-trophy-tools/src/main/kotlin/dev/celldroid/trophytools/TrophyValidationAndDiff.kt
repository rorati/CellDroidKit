package dev.celldroid.trophytools

import dev.celldroid.api.AuditCheckItem
import dev.celldroid.api.DiffSlotEntry
import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.UiSeverity
import java.io.File
import java.util.Locale

data class TrophyValidationReport(
    val canBuild: Boolean,
    val checks: List<AuditCheckItem>,
)

data class TrophyComparisonReport(
    val matchesProject: Boolean,
    val checks: List<AuditCheckItem>,
    val diffs: List<DiffSlotEntry>,
)

/**
 * Validação completa de metadados, IDs, referências de grupos/ícones, limites UTF-8,
 * imagens PNG e comparação estrutural/binária após reconstrução e reabertura.
 */
object TrophyValidationAndDiff {
    const val MAX_TROPHY_ID = 127
    const val MAX_GROUP_ID = 999
    const val MAX_TITLE_UTF8_BYTES = 128
    const val MAX_DESCR_UTF8_BYTES = 1024

    val NP_COMM_ID_REGEX: Regex = Regex("^[A-Z0-9]{9}_[0-9]{2}$")
    val SET_VERSION_REGEX: Regex = Regex("^[0-9]{2}\\.[0-9]{2}$")

    fun isValidNpCommId(value: String): Boolean = NP_COMM_ID_REGEX.matches(value.trim())

    fun isValidSetVersion(value: String): Boolean = SET_VERSION_REGEX.matches(value.trim())

    fun validateProject(project: TrophyProject, strings: HostStringProvider): TrophyValidationReport {
        val checks = ArrayList<AuditCheckItem>()
        var hasBlockingError = false

        fun addCheck(id: String, label: String, detail: String, severity: UiSeverity, blocking: Boolean = false) {
            if (blocking && severity == UiSeverity.ERROR) hasBlockingError = true
            checks += AuditCheckItem(id = id, label = label, detail = detail, severity = severity)
        }

        // 1. Cabeçalho / SHA-1 de origem
        when (project.sourceSha1Valid) {
            true -> addCheck(
                "trp.sha1",
                strings.get("audit.sha1.label"),
                strings.get("audit.sha1.valid", project.sourceHeaderSha1Hex?.take(16).orEmpty()),
                UiSeverity.SUCCESS,
            )
            false -> addCheck(
                "trp.sha1",
                strings.get("audit.sha1.label"),
                strings.get(
                    "audit.sha1.mismatch",
                    project.sourceHeaderSha1Hex?.take(12).orEmpty(),
                    project.sourceComputedSha1Hex?.take(12).orEmpty(),
                ),
                UiSeverity.WARNING,
            )
            null -> addCheck(
                "trp.version",
                strings.get("audit.version.label"),
                "TRP v${project.trpVersion}",
                UiSeverity.INFO,
            )
        }

        if (project.readOnlySignedConfig) {
            addCheck(
                "sfm.signed",
                strings.get("audit.signed.label"),
                strings.get("audit.signed.detail"),
                UiSeverity.INFO,
            )
        } else {
            // 2. NPCommID e versão do conjunto
            if (isValidNpCommId(project.npCommId)) {
                addCheck(
                    "meta.npcommid",
                    "NPCommID",
                    project.npCommId,
                    UiSeverity.SUCCESS,
                )
            } else {
                addCheck(
                    "meta.npcommid",
                    "NPCommID",
                    strings.get("audit.npcommid.invalid", project.npCommId),
                    UiSeverity.ERROR,
                    blocking = true,
                )
            }

            if (isValidSetVersion(project.trophySetVersion)) {
                addCheck(
                    "meta.setver",
                    strings.get("audit.setver.label"),
                    project.trophySetVersion,
                    UiSeverity.SUCCESS,
                )
            } else {
                addCheck(
                    "meta.setver",
                    strings.get("audit.setver.label"),
                    strings.get("audit.setver.invalid", project.trophySetVersion),
                    UiSeverity.ERROR,
                    blocking = true,
                )
            }

            val allLangs = listOf(TrophyLanguageCatalog.DEFAULT_LANG_ID) + project.availableLanguages
            for (lang in allLangs) {
                val title = project.titleFor(lang)
                val titleBytes = title.name.toByteArray(Charsets.UTF_8).size
                val detailBytes = title.detail.toByteArray(Charsets.UTF_8).size
                if (title.name.isBlank() || titleBytes > MAX_TITLE_UTF8_BYTES) {
                    addCheck(
                        "meta.title.$lang",
                        strings.get("audit.title.label", lang),
                        strings.get("audit.text.bounds", titleBytes, MAX_TITLE_UTF8_BYTES),
                        UiSeverity.ERROR,
                        blocking = true,
                    )
                }
                if (detailBytes > MAX_DESCR_UTF8_BYTES) {
                    addCheck(
                        "meta.detail.$lang",
                        strings.get("audit.titledetail.label", lang),
                        strings.get("audit.text.bounds", detailBytes, MAX_DESCR_UTF8_BYTES),
                        UiSeverity.ERROR,
                        blocking = true,
                    )
                }
            }

            // 3. Grupos e duplicatas de grupos
            val seenGroups = HashSet<Int>()
            for (g in project.groups) {
                if (g.id !in 1..MAX_GROUP_ID) {
                    addCheck(
                        "group.range.${g.id}",
                        strings.get("audit.group.label", g.id),
                        strings.get("audit.group.range", g.id),
                        UiSeverity.ERROR,
                        blocking = true,
                    )
                }
                if (!seenGroups.add(g.id)) {
                    addCheck(
                        "group.dup.${g.id}",
                        strings.get("audit.group.label", g.id),
                        strings.get("audit.group.duplicate", g.id),
                        UiSeverity.ERROR,
                        blocking = true,
                    )
                }
                for (lang in allLangs) {
                    val gt = g.textFor(lang)
                    val nb = gt.name.toByteArray(Charsets.UTF_8).size
                    val db = gt.detail.toByteArray(Charsets.UTF_8).size
                    if (gt.name.isBlank() || nb > MAX_TITLE_UTF8_BYTES || db > MAX_DESCR_UTF8_BYTES) {
                        addCheck(
                            "group.text.${g.id}.$lang",
                            strings.get("audit.group.label", g.id),
                            strings.get("audit.group.text_invalid", lang),
                            UiSeverity.ERROR,
                            blocking = true,
                        )
                    }
                }
            }

            // 4. Troféus: contagem, IDs, duplicatas, Platina e referências de grupo
            if (project.trophies.isEmpty()) {
                addCheck(
                    "trophy.empty",
                    strings.get("audit.trophies.label"),
                    strings.get("audit.trophies.empty"),
                    UiSeverity.ERROR,
                    blocking = true,
                )
            } else {
                val seenIds = HashSet<Int>()
                val duplicateIds = LinkedHashSet<Int>()
                for (t in project.trophies) {
                    if (t.id !in 0..MAX_TROPHY_ID) {
                        addCheck(
                            "trophy.range.${t.id}",
                            strings.get("audit.trophy.label", t.id),
                            strings.get("audit.trophy.range", t.id, MAX_TROPHY_ID),
                            UiSeverity.ERROR,
                            blocking = true,
                        )
                    }
                    if (!seenIds.add(t.id)) {
                        duplicateIds += t.id
                    }
                    if (t.groupId != 0 && t.groupId !in seenGroups) {
                        addCheck(
                            "trophy.groupref.${t.id}",
                            strings.get("audit.trophy.label", t.id),
                            strings.get("audit.trophy.missing_group", t.id, t.groupId),
                            UiSeverity.ERROR,
                            blocking = true,
                        )
                    }
                    if (t.platinumLinkId != null && t.platinumLinkId >= 0) {
                        val targetPlat = project.trophies.firstOrNull { it.id == t.platinumLinkId }
                        if (targetPlat == null || targetPlat.grade != TrophyGrade.PLATINUM) {
                            addCheck(
                                "trophy.pidref.${t.id}",
                                strings.get("audit.trophy.label", t.id),
                                strings.get("audit.trophy.bad_pid", t.id, t.platinumLinkId),
                                UiSeverity.ERROR,
                                blocking = true,
                            )
                        }
                    }
                    for (lang in allLangs) {
                        val tt = t.textFor(lang)
                        val nb = tt.name.toByteArray(Charsets.UTF_8).size
                        val db = tt.detail.toByteArray(Charsets.UTF_8).size
                        if (tt.name.isBlank() || nb > MAX_TITLE_UTF8_BYTES || db > MAX_DESCR_UTF8_BYTES) {
                            addCheck(
                                "trophy.text.${t.id}.$lang",
                                strings.get("audit.trophy.label", t.id),
                                strings.get("audit.trophy.text_invalid", lang),
                                UiSeverity.ERROR,
                                blocking = true,
                            )
                        }
                    }
                }
                if (duplicateIds.isNotEmpty()) {
                    addCheck(
                        "trophy.duplicates",
                        strings.get("audit.trophies.label"),
                        strings.get("audit.trophy.duplicates", duplicateIds.joinToString(", ")),
                        UiSeverity.ERROR,
                        blocking = true,
                    )
                } else {
                    val sortedIds = seenIds.sorted()
                    val expectedIds = (0 until project.trophies.size).toList()
                    if (sortedIds != expectedIds) {
                        addCheck(
                            "trophy.sequence",
                            strings.get("audit.trophies.label"),
                            strings.get("audit.trophy.non_contiguous"),
                            UiSeverity.WARNING,
                        )
                    } else {
                        addCheck(
                            "trophy.ids.ok",
                            strings.get("audit.trophies.label"),
                            strings.get("audit.trophy.ids_ok", project.trophies.size),
                            UiSeverity.SUCCESS,
                        )
                    }
                }

                if (project.platinumCount > 1) {
                    addCheck(
                        "trophy.platinum.count",
                        strings.get("grade.platinum"),
                        strings.get("audit.trophy.multi_platinum", project.platinumCount),
                        UiSeverity.ERROR,
                        blocking = true,
                    )
                }
            }
        }

        // 5. Validação de imagens PNG (ICON0.PNG, GRxxx.PNG, TROPxxx.PNG)
        fun checkPngSlot(
            slotId: String,
            entryName: String,
            bytes: ByteArray?,
            recWidth: Int,
            recHeight: Int,
            required: Boolean,
        ) {
            if (bytes == null) {
                if (required) {
                    addCheck(
                        slotId,
                        entryName,
                        strings.get("audit.png.missing", entryName),
                        UiSeverity.WARNING,
                    )
                }
                return
            }
            val res = PngTools.validate(bytes)
            if (!res.valid || res.info == null) {
                addCheck(
                    slotId,
                    entryName,
                    strings.get("audit.png.invalid", entryName, res.errorCode ?: "png_invalid"),
                    UiSeverity.ERROR,
                    blocking = true,
                )
                return
            }
            val info = res.info
            if (info.width != recWidth || info.height != recHeight) {
                addCheck(
                    slotId,
                    entryName,
                    strings.get("audit.png.dimensions_warn", info.width, info.height, recWidth, recHeight),
                    UiSeverity.WARNING,
                )
            } else {
                addCheck(
                    slotId,
                    entryName,
                    "${info.width}×${info.height} PNG (${bytes.size} B)",
                    UiSeverity.SUCCESS,
                )
            }
        }

        checkPngSlot(
            slotId = "png.icon0",
            entryName = "ICON0.PNG",
            bytes = project.icon0Bytes,
            recWidth = PngTools.RECOMMENDED_ICON0_WIDTH,
            recHeight = PngTools.RECOMMENDED_ICON0_HEIGHT,
            required = true,
        )

        for (g in project.groups) {
            val gEntry = TrophyProject.groupIconEntryName(g.id)
            checkPngSlot(
                slotId = "png.group.${g.id}",
                entryName = gEntry,
                bytes = project.groupIcons[g.id],
                recWidth = PngTools.RECOMMENDED_ICON0_WIDTH,
                recHeight = PngTools.RECOMMENDED_ICON0_HEIGHT,
                required = true,
            )
        }

        var validTrophyIcons = 0
        for (t in project.trophies) {
            val tEntry = TrophyProject.trophyIconEntryName(t.id)
            val iconBytes = project.trophyIcons[t.id]
            if (iconBytes == null) {
                addCheck(
                    "png.trophy.${t.id}",
                    tEntry,
                    strings.get("audit.png.missing", tEntry),
                    UiSeverity.WARNING,
                )
            } else {
                val res = PngTools.validate(iconBytes)
                if (!res.valid || res.info == null) {
                    addCheck(
                        "png.trophy.${t.id}",
                        tEntry,
                        strings.get("audit.png.invalid", tEntry, res.errorCode ?: "png_invalid"),
                        UiSeverity.ERROR,
                        blocking = true,
                    )
                } else if (res.info.width != PngTools.RECOMMENDED_TROPHY_WIDTH ||
                    res.info.height != PngTools.RECOMMENDED_TROPHY_HEIGHT
                ) {
                    addCheck(
                        "png.trophy.${t.id}",
                        tEntry,
                        strings.get(
                            "audit.png.dimensions_warn",
                            res.info.width,
                            res.info.height,
                            PngTools.RECOMMENDED_TROPHY_WIDTH,
                            PngTools.RECOMMENDED_TROPHY_HEIGHT,
                        ),
                        UiSeverity.WARNING,
                    )
                } else {
                    validTrophyIcons++
                }
            }
        }
        if (validTrophyIcons > 0 && validTrophyIcons == project.trophies.size) {
            addCheck(
                "png.trophies.all",
                strings.get("audit.png.trophies_ok_label"),
                strings.get("audit.png.trophies_ok_detail", validTrophyIcons),
                UiSeverity.SUCCESS,
            )
        }

        // 6. Entradas desconhecidas preservadas e limite de nome TRP (< 32 bytes)
        val materialized = TrpArchiveEngine.materializeEntries(project)
        if (materialized.isEmpty()) {
            addCheck(
                "trp.entries.empty",
                "TROPHY.TRP",
                strings.get("audit.entries.empty"),
                UiSeverity.ERROR,
                blocking = true,
            )
        }
        for (entry in materialized) {
            val nb = entry.name.toByteArray(Charsets.UTF_8).size
            if (nb >= TrpArchiveEngine.ENTRY_NAME_BYTES) {
                addCheck(
                    "trp.name.${entry.name}",
                    entry.name,
                    strings.get("audit.entry.name_too_long", nb),
                    UiSeverity.ERROR,
                    blocking = true,
                )
            }
        }
        if (project.preservedEntries.isNotEmpty()) {
            addCheck(
                "trp.preserved",
                strings.get("audit.preserved.label"),
                strings.get("audit.preserved.detail", project.preservedEntries.size),
                UiSeverity.INFO,
            )
        }

        return TrophyValidationReport(
            canBuild = !hasBlockingError,
            checks = checks,
        )
    }

    /**
     * Reabre [trpFile] do disco e compara tanto com o estado atual de [project]
     * (garantindo fidelidade de reconstrução, metadados, traduções, imagens e entradas desconhecidas)
     * quanto com o snapshot original de abertura (`baselineSnapshots`), exibindo as diferenças.
     */
    fun reopenAndCompare(
        project: TrophyProject,
        trpFile: File,
        stagingDir: File?,
        strings: HostStringProvider,
    ): TrophyComparisonReport {
        val reopenedHeader = TrpArchiveEngine.inspectHeaderAndEntries(trpFile)
        val reopenedProject = TrpArchiveEngine.openTrp(trpFile, stagingDir)
        val expectedEntries = TrpArchiveEngine.materializeEntries(project)
        val actualEntries = TrpArchiveEngine.materializeEntries(reopenedProject)

        val checks = ArrayList<AuditCheckItem>()
        var allMatched = true

        fun record(id: String, label: String, detail: String, ok: Boolean) {
            if (!ok) allMatched = false
            checks += AuditCheckItem(
                id = id,
                label = label,
                detail = detail,
                severity = if (ok) UiSeverity.SUCCESS else UiSeverity.ERROR,
            )
        }

        val sha1Ok = reopenedHeader.version < 2 || reopenedHeader.sha1Valid == true
        record(
            id = "cmp.sha1",
            label = strings.get("audit.sha1.label"),
            detail = if (reopenedHeader.version >= 2) {
                reopenedHeader.headerSha1Hex?.take(16).orEmpty()
            } else {
                "TRP v1"
            },
            ok = sha1Ok,
        )

        record(
            id = "cmp.count",
            label = strings.get("cmp.entries.label"),
            detail = "${reopenedHeader.entryCount} / ${expectedEntries.size}",
            ok = reopenedHeader.entryCount == expectedEntries.size,
        )

        if (!project.readOnlySignedConfig && !reopenedProject.readOnlySignedConfig) {
            val metaMatches = project.npCommId == reopenedProject.npCommId &&
                project.trophySetVersion == reopenedProject.trophySetVersion &&
                project.defaultTitle == reopenedProject.defaultTitle &&
                project.availableLanguages == reopenedProject.availableLanguages &&
                project.groups == reopenedProject.groups &&
                project.trophies == reopenedProject.trophies
            record(
                id = "cmp.metadata",
                label = strings.get("cmp.metadata.label"),
                detail = if (metaMatches) {
                    strings.get("cmp.metadata.match", reopenedProject.trophies.size, reopenedProject.groups.size)
                } else {
                    strings.get("cmp.metadata.mismatch")
                },
                ok = metaMatches,
            )
        }

        // Verifica preservação 100% byte-a-byte de todas as entradas desconhecidas do projeto
        val actualHashes = LinkedHashMap<String, EntryDigestSnapshot>()
        RandomAccessFileHashReader.collectEntryDigests(trpFile, reopenedHeader.entries).forEach { snap ->
            actualHashes[snap.name.uppercase(Locale.ROOT)] = snap
        }

        if (project.preservedEntries.isNotEmpty()) {
            val allPreservedIntact = project.preservedEntries.all { p ->
                val actual = actualHashes[p.name.uppercase(Locale.ROOT)]
                actual != null && actual.sizeBytes == p.sizeBytes && actual.sha256Hex == p.sha256Hex
            }
            record(
                id = "cmp.preserved",
                label = strings.get("audit.preserved.label"),
                detail = if (allPreservedIntact) {
                    strings.get("cmp.preserved.ok", project.preservedEntries.size)
                } else {
                    strings.get("cmp.preserved.fail")
                },
                ok = allPreservedIntact,
            )
        }

        // Verifica hashes de todas as entradas materializadas do projeto contra o arquivo reaberto
        val expectedMap = expectedEntries.associateBy { it.name.uppercase(Locale.ROOT) }
        val projectRoundTripExact = expectedMap.all { (upper, exp) ->
            val act = actualHashes[upper]
            act != null && act.sizeBytes == exp.sizeBytes && act.sha256Hex == exp.sha256Hex()
        } && actualHashes.size == expectedMap.size

        record(
            id = "cmp.roundtrip",
            label = strings.get("cmp.roundtrip.label"),
            detail = if (projectRoundTripExact) {
                strings.get("cmp.roundtrip.ok")
            } else {
                strings.get("cmp.roundtrip.diff")
            },
            ok = projectRoundTripExact,
        )

        // Monta tabela de diffs: se o projeto tem baselineSnapshots de um arquivo aberto originalmente,
        // mostra o que mudou entre o arquivo original e o arquivo reconstruído; se também houver diferença
        // entre o projeto em memória e o arquivo comparado, inclui todos os itens!
        val referenceMap: Map<String, EntryDigestSnapshot> = if (project.baselineSnapshots.isNotEmpty() && projectRoundTripExact) {
            project.baselineSnapshots
        } else {
            expectedEntries.associate { e ->
                e.name.uppercase(Locale.ROOT) to EntryDigestSnapshot(e.name, e.sizeBytes, e.sha256Hex())
            }
        }

        val allKeys = LinkedHashSet<String>().apply {
            addAll(referenceMap.keys)
            addAll(actualHashes.keys)
        }

        val diffs = allKeys.map { key ->
            val left = referenceMap[key]
            val right = actualHashes[key]
            when {
                left != null && right == null -> DiffSlotEntry(
                    path = left.name,
                    status = "REMOVED",
                    leftSummary = "${left.sizeBytes} B · ${left.sha256Hex.take(10)}",
                    rightSummary = "",
                )
                left == null && right != null -> DiffSlotEntry(
                    path = right.name,
                    status = "ADDED",
                    leftSummary = "",
                    rightSummary = "${right.sizeBytes} B · ${right.sha256Hex.take(10)}",
                )
                left != null && right != null && left.sha256Hex == right.sha256Hex && left.sizeBytes == right.sizeBytes -> DiffSlotEntry(
                    path = right.name,
                    status = "UNCHANGED",
                    leftSummary = "${left.sizeBytes} B · ${left.sha256Hex.take(10)}",
                    rightSummary = "${right.sizeBytes} B · ${right.sha256Hex.take(10)}",
                )
                else -> DiffSlotEntry(
                    path = right?.name ?: left?.name.orEmpty(),
                    status = "MODIFIED",
                    leftSummary = left?.let { "${it.sizeBytes} B · ${it.sha256Hex.take(10)}" }.orEmpty(),
                    rightSummary = right?.let { "${it.sizeBytes} B · ${it.sha256Hex.take(10)}" }.orEmpty(),
                )
            }
        }

        return TrophyComparisonReport(
            matchesProject = allMatched && actualEntries.size == expectedEntries.size,
            checks = checks,
            diffs = diffs,
        )
    }

    private object RandomAccessFileHashReader {
        fun collectEntryDigests(trpFile: File, entries: List<TrpRawEntryMeta>): List<EntryDigestSnapshot> {
            val buf = ByteArray(64 * 1024)
            java.io.RandomAccessFile(trpFile, "r").use { raf ->
                return entries.map { meta ->
                    raf.seek(meta.offset)
                    val md = java.security.MessageDigest.getInstance("SHA-256")
                    var remaining = meta.sizeBytes
                    while (remaining > 0L) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n <= 0) throw java.io.IOException("Entrada truncada ao comparar: ${meta.name}")
                        md.update(buf, 0, n)
                        remaining -= n.toLong()
                    }
                    val hex = with(TrophyHashUtils) { md.digest().toHexLower() }
                    EntryDigestSnapshot(meta.name, meta.sizeBytes, hex)
                }
            }
        }
    }
}
