package dev.celldroid.themeeditor

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Motor CXML P3TF completo em Kotlin/JVM puro para leitura, inspeção, extração,
 * criação de temas estruturados em branco, conversão de P3T bruto em árvore CXML
 * e reconstrução fiel preservando nós, tabelas numéricas e recursos não editados.
 */
object P3tCxmlEngine {
    const val MAGIC: Int = 0x50335446 // "P3TF"
    const val HEADER_SIZE: Int = 64
    const val MAX_P3T_BYTES: Int = 64 * 1024 * 1024
    private const val MAX_ASSETS: Int = 4096
    private const val MAX_ELEMENTS: Int = 16384
    private const val MAX_ATTR_BUDGET: Int = 65536
    private const val MAX_STRING_LEN: Int = 4096

    private val METADATA_KEYS = listOf("name", "author", "version", "genre", "comment", "url")
    private val PNG_END = byteArrayOf(0, 0, 0, 0, 73, 69, 78, 68, -82, 66, 96, -126)
    private val JPG_PREFIX = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val JPG_END = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    private val VAG_PREFIX = "VAGp".toByteArray(Charsets.US_ASCII)
    private val GIM_LE = "MIG.".toByteArray(Charsets.US_ASCII)
    private val GIM_BE = ".GIM".toByteArray(Charsets.US_ASCII)

    fun readP3tFile(file: File): ByteArray {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw IOException("Arquivo P3T não encontrado ou inválido: ${file.name}")
        }
        val len = file.length()
        require(len in HEADER_SIZE.toLong()..MAX_P3T_BYTES.toLong()) {
            "Tamanho do arquivo P3T fora dos limites suportados ($len B)"
        }
        val out = ByteArray(len.toInt())
        DataInputStream(Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)).use { input ->
            input.readFully(out)
            require(input.read() == -1) { "Tamanho do arquivo P3T mudou durante a leitura" }
        }
        return out
    }

    fun inspect(file: File): P3tInspectionReport = inspectBytes(readP3tFile(file), file.name)

    fun inspectBytes(raw: ByteArray, fileName: String = "theme.p3t"): P3tInspectionReport =
        parseInternal(raw, fileName).inspection

    fun createBlankProject(
        workspaceDir: File,
        name: String = "Tema Personalizado",
        author: String = "CellDroidKit",
        version: String = "1.0",
    ): ThemeProjectState {
        val projectId = "proj-" + UUID.randomUUID().toString().take(8)
        val blobsDir = prepareProjectBlobsDir(workspaceDir, projectId)

        val slots = ArrayList<ThemeAssetSlot>()
        fun registerGenerated(
            logicalId: String,
            displayName: String,
            elementTag: String,
            attrName: String,
            category: ThemeAssetCategory,
            bytes: ByteArray,
        ): String {
            val slotId = "slot_${slots.size + 1}_$logicalId"
            val kind = ThemeAssetValidator.detectFormatKind(bytes)
            val ext = ThemeAssetValidator.extensionForKind(kind)
            val blobName = "${sanitizeToken(slotId)}.$ext"
            writeBlobSafely(blobsDir, blobName, bytes)
            val sha = ThemeAssetValidator.sha256Hex(bytes)
            slots += ThemeAssetSlot(
                slotId = slotId,
                displayName = displayName,
                logicalId = logicalId,
                elementTag = elementTag,
                attrName = attrName,
                category = category,
                formatKind = kind,
                blobFileName = blobName,
                originalBlobFileName = blobName,
                originalStoredFileName = "$logicalId.$ext",
                originalSha256 = sha,
                currentSha256 = sha,
                sizeBytes = bytes.size,
                compressInP3t = true,
                state = ThemeAssetState.ORIGINAL,
            )
            return slotId
        }

        val previewSlot = registerGenerated(
            logicalId = "preview_icon",
            displayName = "preview_icon.png",
            elementTag = "info",
            attrName = "icon",
            category = ThemeAssetCategory.PREVIEW,
            bytes = PurePngCodec.generateTemplateIconPng(width = 64, height = 64, accentRgb = 0x4A90E2),
        )
        val iconUserSlot = registerGenerated(
            logicalId = "icon_user",
            displayName = "icon_user.png",
            elementTag = "icon",
            attrName = "src",
            category = ThemeAssetCategory.ICON,
            bytes = PurePngCodec.generateTemplateIconPng(width = 128, height = 128, accentRgb = 0x3F8CFF),
        )
        val iconSettingSlot = registerGenerated(
            logicalId = "icon_setting",
            displayName = "icon_setting.png",
            elementTag = "icon",
            attrName = "src",
            category = ThemeAssetCategory.ICON,
            bytes = PurePngCodec.generateTemplateIconPng(width = 128, height = 128, accentRgb = 0x2BB673),
        )
        val iconGameSlot = registerGenerated(
            logicalId = "icon_game",
            displayName = "icon_game.png",
            elementTag = "icon",
            attrName = "src",
            category = ThemeAssetCategory.ICON,
            bytes = PurePngCodec.generateTemplateIconPng(width = 128, height = 128, accentRgb = 0xF59E0B),
        )
        val iconNetworkSlot = registerGenerated(
            logicalId = "icon_network",
            displayName = "icon_network.png",
            elementTag = "icon",
            attrName = "src",
            category = ThemeAssetCategory.ICON,
            bytes = PurePngCodec.generateTemplateIconPng(width = 128, height = 128, accentRgb = 0x8B5CF6),
        )
        val bgHdSlot = registerGenerated(
            logicalId = "bg_default_hd",
            displayName = "bg_default_hd.png",
            elementTag = "bgimage",
            attrName = "hd",
            category = ThemeAssetCategory.BACKGROUND,
            bytes = PurePngCodec.generateTemplateWallpaperPng(width = 1280, height = 720, topRgb = 0x101A2E, bottomRgb = 0x264B7A),
        )
        val bgSdSlot = registerGenerated(
            logicalId = "bg_default_sd",
            displayName = "bg_default_sd.png",
            elementTag = "bgimage",
            attrName = "sd",
            category = ThemeAssetCategory.BACKGROUND,
            bytes = PurePngCodec.generateTemplateWallpaperPng(width = 640, height = 480, topRgb = 0x142038, bottomRgb = 0x2D568C),
        )
        val seCursorSlot = registerGenerated(
            logicalId = "se_cursor",
            displayName = "se_cursor.vag",
            elementTag = "se",
            attrName = "src",
            category = ThemeAssetCategory.SOUND,
            bytes = PurePngCodec.generateTemplateSoundVag(name = "se_cursor", sampleRateHz = 22050),
        )
        val pointerSlot = registerGenerated(
            logicalId = "pointer_arrow",
            displayName = "pointer_arrow.png",
            elementTag = "pointer",
            attrName = "src",
            category = ThemeAssetCategory.POINTER,
            bytes = PurePngCodec.generateTemplateIconPng(width = 64, height = 64, accentRgb = 0xEC4899),
        )

        val meta = ThemeMetadata(
            name = name.trim().ifEmpty { "Tema Personalizado" },
            author = author.trim(),
            version = version.trim().ifEmpty { "1.0" },
            genre = "Custom",
            comment = "Criado no Editor de temas",
            url = "",
        )

        val infoNode = CxmlElementSnapshot(
            nodeId = "node_info",
            tag = "info",
            attributes = buildMetadataAttributes(meta) + listOf(
                CxmlAttrSnapshot(name = "icon", type = CxmlAttrSnapshot.TYPE_FILE, slotId = previewSlot),
            ),
        )
        val iconTableNode = CxmlElementSnapshot(
            nodeId = "node_icontable",
            tag = "icontable",
            children = listOf(
                iconElementSnapshot("node_icon_user", "icon_user", iconUserSlot),
                iconElementSnapshot("node_icon_setting", "icon_setting", iconSettingSlot),
                iconElementSnapshot("node_icon_game", "icon_game", iconGameSlot),
                iconElementSnapshot("node_icon_network", "icon_network", iconNetworkSlot),
            ),
        )
        val bgTableNode = CxmlElementSnapshot(
            nodeId = "node_bgimagetable",
            tag = "bgimagetable",
            children = listOf(
                CxmlElementSnapshot(
                    nodeId = "node_bg_0",
                    tag = "bgimage",
                    attributes = listOf(
                        CxmlAttrSnapshot(name = "id", type = CxmlAttrSnapshot.TYPE_ID, stringValue = "bg_default"),
                        CxmlAttrSnapshot(name = "hd", type = CxmlAttrSnapshot.TYPE_FILE, slotId = bgHdSlot),
                        CxmlAttrSnapshot(name = "sd", type = CxmlAttrSnapshot.TYPE_FILE, slotId = bgSdSlot),
                    ),
                ),
            ),
        )
        val seTableNode = CxmlElementSnapshot(
            nodeId = "node_setable",
            tag = "setable",
            children = listOf(
                CxmlElementSnapshot(
                    nodeId = "node_se_cursor",
                    tag = "se",
                    attributes = listOf(
                        CxmlAttrSnapshot(name = "id", type = CxmlAttrSnapshot.TYPE_ID, stringValue = "se_cursor"),
                        CxmlAttrSnapshot(name = "src", type = CxmlAttrSnapshot.TYPE_FILE, slotId = seCursorSlot),
                    ),
                ),
            ),
        )
        val pointerTableNode = CxmlElementSnapshot(
            nodeId = "node_pointertable",
            tag = "pointertable",
            children = listOf(
                CxmlElementSnapshot(
                    nodeId = "node_pointer_arrow",
                    tag = "pointer",
                    attributes = listOf(
                        CxmlAttrSnapshot(name = "id", type = CxmlAttrSnapshot.TYPE_ID, stringValue = "pointer_arrow"),
                        CxmlAttrSnapshot(name = "base_x", type = CxmlAttrSnapshot.TYPE_INT, intValue = 8, rawSize = 4),
                        CxmlAttrSnapshot(name = "base_y", type = CxmlAttrSnapshot.TYPE_INT, intValue = 8, rawSize = 4),
                        CxmlAttrSnapshot(name = "src", type = CxmlAttrSnapshot.TYPE_FILE, slotId = pointerSlot),
                    ),
                ),
            ),
        )
        val colorNode = CxmlElementSnapshot(
            nodeId = "node_color",
            tag = "color",
            attributes = listOf(
                CxmlAttrSnapshot(name = "selection", type = CxmlAttrSnapshot.TYPE_INT, intValue = 3, rawSize = 4),
            ),
        )

        val root = CxmlElementSnapshot(
            nodeId = "node_root",
            tag = "theme",
            attributes = listOf(
                CxmlAttrSnapshot(name = "version", type = CxmlAttrSnapshot.TYPE_STRING, stringValue = meta.version),
            ),
            children = listOf(infoNode, colorNode, iconTableNode, bgTableNode, seTableNode, pointerTableNode),
        )

        val stem = sanitizeFileStem(meta.name)
        return ThemeProjectState(
            projectId = projectId,
            origin = ThemeProjectOrigin.BLANK,
            sourceFileName = "$stem.p3t",
            metadata = meta,
            originalMetadata = meta,
            tree = CxmlTreeModel(version = CxmlTreeModel.DEFAULT_CXML_VERSION, root = root),
            assets = slots,
            selectedSlotId = slots.firstOrNull()?.slotId,
        )
    }

    fun importP3tFileToProject(file: File, workspaceDir: File): ThemeProjectState =
        importP3tToProject(readP3tFile(file), file.name, workspaceDir)

    fun importP3tToProject(raw: ByteArray, fileName: String, workspaceDir: File): ThemeProjectState {
        val parsed = parseInternal(raw, fileName)
        val projectId = "proj-" + UUID.randomUUID().toString().take(8)
        val blobsDir = prepareProjectBlobsDir(workspaceDir, projectId)

        val slots = ArrayList<ThemeAssetSlot>(parsed.extractedAssets.size)
        val slotIdByParsedKey = HashMap<String, String>(parsed.extractedAssets.size)

        for ((index, asset) in parsed.extractedAssets.withIndex()) {
            val slotId = "slot_${index + 1}_${sanitizeToken(asset.logicalId)}"
            val ext = ThemeAssetValidator.extensionForKind(asset.info.kind)
            val origBlobName = "${slotId}_orig.$ext"
            writeBlobSafely(blobsDir, origBlobName, asset.bytes)
            slotIdByParsedKey[asset.slotRefKey] = slotId
            slots += ThemeAssetSlot(
                slotId = slotId,
                displayName = asset.info.name,
                logicalId = asset.logicalId,
                elementTag = asset.elementTag,
                attrName = asset.attrName,
                category = asset.info.category,
                formatKind = asset.info.kind,
                blobFileName = origBlobName,
                originalBlobFileName = origBlobName,
                originalStoredFileName = asset.info.name,
                originalSha256 = asset.info.sha256,
                currentSha256 = asset.info.sha256,
                sizeBytes = asset.bytes.size,
                compressInP3t = asset.info.compressed,
                state = ThemeAssetState.ORIGINAL,
            )
        }

        val effectiveVersion = if (parsed.inspection.version > 0) {
            parsed.inspection.version
        } else {
            CxmlTreeModel.DEFAULT_CXML_VERSION
        }

        val treeModel = if (parsed.structured && parsed.rootNode != null) {
            CxmlTreeModel(
                version = effectiveVersion,
                root = remapTreeSlotIds(parsed.rootNode, slotIdByParsedKey),
                intArrayTableHex = bytesToHex(parsed.intArrayTableBytes),
                floatArrayTableHex = bytesToHex(parsed.floatArrayTableBytes),
            )
        } else {
            buildSynthesizedTreeForFallback(effectiveVersion, parsed.inspection.metadata, slots)
        }

        val origin = if (parsed.structured) ThemeProjectOrigin.STRUCTURED_P3T else ThemeProjectOrigin.FALLBACK_P3T
        return ThemeProjectState(
            projectId = projectId,
            origin = origin,
            sourceFileName = fileName.ifBlank { "theme.p3t" },
            metadata = parsed.inspection.metadata,
            originalMetadata = parsed.inspection.metadata,
            tree = treeModel,
            assets = slots,
            selectedSlotId = slots.firstOrNull()?.slotId,
        )
    }

    fun extractToDirectory(
        raw: ByteArray,
        fileName: String,
        outputDir: File,
        onProgress: ((done: Int, total: Int, currentName: String) -> Unit)? = null,
    ): P3tExtractReport {
        val parsed = parseInternal(raw, fileName)
        Files.createDirectories(outputDir.toPath())
        val baseCanonical = outputDir.canonicalFile
        val writtenNames = ArrayList<String>(parsed.extractedAssets.size)
        var totalBytes = 0L
        for ((idx, item) in parsed.extractedAssets.withIndex()) {
            val safeName = sanitizeOutputFileName(item.info.name, fallback = "asset_${idx + 1}.bin")
            val target = File(baseCanonical, safeName).canonicalFile
            require(target.parentFile == baseCanonical && !Files.isSymbolicLink(target.toPath())) {
                "Caminho de destino inválido na extração: $safeName"
            }
            Files.write(
                target.toPath(),
                item.bytes,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            )
            writtenNames += safeName
            totalBytes += item.bytes.size.toLong()
            onProgress?.invoke(idx + 1, parsed.extractedAssets.size, safeName)
        }
        return P3tExtractReport(
            extractedCount = writtenNames.size,
            totalBytesWritten = totalBytes,
            outputDirectoryPath = baseCanonical.absolutePath,
            extractedFileNames = writtenNames,
        )
    }

    /**
     * Sincroniza a árvore CXML com os metadados e recursos ativos do projeto e compila o binário P3TF.
     */
    fun compileProject(
        state: ThemeProjectState,
        blobResolver: (ThemeAssetSlot) -> ByteArray,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): ByteArray {
        val metaErrors = state.metadata.validate()
        require(metaErrors.isEmpty()) {
            "Metadados inválidos para compilação P3T: ${metaErrors.keys.joinToString()}"
        }
        require(state.assets.isNotEmpty()) {
            "O tema precisa conter ao menos um recurso válido para ser compilado"
        }

        val activeBySlotId = state.assets.associateBy { it.slotId }
        val synchronizedRoot = synchronizeTreeWithProject(state.tree.root, state.metadata, state.assets, activeBySlotId)

        // 1. Achata a árvore em pré-ordem calculando o offset exato de cada elemento em `tree`.
        val flatNodes = ArrayList<FlatNode>()
        fun flatten(snapshot: CxmlElementSnapshot, parentIndex: Int): Int {
            require(flatNodes.size < MAX_ELEMENTS) { "Árvore CXML excede o limite de elementos" }
            val myIndex = flatNodes.size
            val activeAttrs = snapshot.attributes.filter { attr ->
                attr.type != CxmlAttrSnapshot.TYPE_FILE || attr.slotId == null || attr.slotId in activeBySlotId
            }
            flatNodes += FlatNode(
                snapshot = snapshot.copy(attributes = activeAttrs),
                parentIndex = parentIndex,
            )
            val childIndices = ArrayList<Int>(snapshot.children.size)
            for (child in snapshot.children) {
                childIndices += flatten(child, myIndex)
            }
            flatNodes[myIndex].childIndices = childIndices
            return myIndex
        }
        flatten(synchronizedRoot, parentIndex = -1)

        var treeCursor = 0
        for (node in flatNodes) {
            node.treeOffset = treeCursor
            treeCursor += 28 + node.snapshot.attributes.size * 16
        }
        val treeSize = treeCursor

        // Vincula ponteiros de irmãos e filhos.
        for (node in flatNodes) {
            val kids = node.childIndices
            if (kids.isNotEmpty()) {
                node.firstChildOffset = flatNodes[kids.first()].treeOffset
                node.lastChildOffset = flatNodes[kids.last()].treeOffset
                for (i in kids.indices) {
                    val child = flatNodes[kids[i]]
                    child.prevSiblingOffset = if (i > 0) flatNodes[kids[i - 1]].treeOffset else -1
                    child.nextSiblingOffset = if (i < kids.lastIndex) flatNodes[kids[i + 1]].treeOffset else -1
                }
            }
        }

        // 2. Constrói StringTable deduplicada e IdTable com ponteiros de entidade de 4 bytes.
        val stringPool = LinkedHashMap<String, Int>()
        val stringTableStream = ByteArrayOutputStream()
        fun internString(text: String): Int = stringPool.getOrPut(text) {
            val off = stringTableStream.size()
            val utf8 = text.toByteArray(Charsets.UTF_8)
            require(utf8.size < MAX_STRING_LEN) { "Texto CXML excede $MAX_STRING_LEN bytes" }
            stringTableStream.write(utf8)
            stringTableStream.write(0)
            off
        }

        val idOffsetsByName = LinkedHashMap<String, Int>()
        val idTableStream = ByteArrayOutputStream()
        fun writeIdEntry(entityOffset: Int, idText: String): Int {
            val safeId = idText.ifBlank { "id_${idOffsetsByName.size + 1}" }
            val off = idTableStream.size()
            val header = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(entityOffset).array()
            val utf8 = safeId.toByteArray(Charsets.UTF_8)
            require(utf8.size < MAX_STRING_LEN) { "Identificador CXML muito longo" }
            idTableStream.write(header)
            idTableStream.write(utf8)
            idTableStream.write(0)
            return off
        }

        // Primeiro passe para registrar todas as definições TYPE_ID com o offset do elemento dono.
        for (node in flatNodes) {
            internString(node.snapshot.tag)
            for (attr in node.snapshot.attributes) {
                internString(attr.name)
                if (attr.type == CxmlAttrSnapshot.TYPE_ID) {
                    val key = attr.stringValue.ifBlank { node.snapshot.nodeId }
                    if (key !in idOffsetsByName) {
                        idOffsetsByName[key] = writeIdEntry(node.treeOffset, key)
                    }
                } else if (attr.type == CxmlAttrSnapshot.TYPE_STRING) {
                    internString(attr.stringValue)
                }
            }
        }
        // Segundo passe para garantir entradas de TYPE_ID_REF que apontem para IDs externos.
        for (node in flatNodes) {
            for (attr in node.snapshot.attributes) {
                if (attr.type == CxmlAttrSnapshot.TYPE_ID_REF) {
                    val refKey = attr.stringValue.ifBlank { node.snapshot.nodeId }
                    if (refKey !in idOffsetsByName) {
                        idOffsetsByName[refKey] = writeIdEntry(0, refKey)
                    }
                }
            }
        }

        // 3. Constrói FileTable (deduplicando caso dois atributos referenciem o mesmo slotId).
        val fileSliceBySlotId = LinkedHashMap<String, Pair<Int, Int>>()
        val fileTableStream = ByteArrayOutputStream()
        val totalSlots = state.assets.size.coerceAtLeast(1)

        for ((idx, slot) in state.assets.withIndex()) {
            onProgress?.invoke(idx.toFloat() / totalSlots.toFloat(), slot.displayName)
            val rawBytes = blobResolver(slot)
            require(rawBytes.isNotEmpty()) { "Recurso vazio ou ausente: ${slot.displayName}" }
            val storedBytes = if (slot.compressInP3t) deflateZlib(rawBytes) else rawBytes
            // Alinha cada entrada da fileTable a 4 bytes para leitura rápida.
            val pad = (4 - (fileTableStream.size() and 3)) and 3
            repeat(pad) { fileTableStream.write(0) }
            val offset = fileTableStream.size()
            fileTableStream.write(storedBytes)
            fileSliceBySlotId[slot.slotId] = offset to storedBytes.size
        }

        // 4. Serializa a TreeTable.
        val treeBytes = ByteArray(treeSize)
        val treeBb = ByteBuffer.wrap(treeBytes).order(ByteOrder.BIG_ENDIAN)
        for (node in flatNodes) {
            check(treeBb.position() == node.treeOffset) { "Desalinhamento interno ao serializar árvore CXML" }
            val parentOffset = if (node.parentIndex >= 0) flatNodes[node.parentIndex].treeOffset else -1
            treeBb.putInt(internString(node.snapshot.tag))
            treeBb.putInt(node.snapshot.attributes.size)
            treeBb.putInt(parentOffset)
            treeBb.putInt(node.prevSiblingOffset)
            treeBb.putInt(node.nextSiblingOffset)
            treeBb.putInt(node.firstChildOffset)
            treeBb.putInt(node.lastChildOffset)

            for (attr in node.snapshot.attributes) {
                treeBb.putInt(internString(attr.name))
                treeBb.putInt(attr.type)
                when (attr.type) {
                    CxmlAttrSnapshot.TYPE_INT, CxmlAttrSnapshot.TYPE_FLOAT,
                    CxmlAttrSnapshot.TYPE_INT_ARRAY, CxmlAttrSnapshot.TYPE_FLOAT_ARRAY -> {
                        treeBb.putInt(attr.intValue)
                        treeBb.putInt(attr.rawSize)
                    }
                    CxmlAttrSnapshot.TYPE_STRING -> {
                        val strOff = internString(attr.stringValue)
                        val strLen = attr.stringValue.toByteArray(Charsets.UTF_8).size
                        treeBb.putInt(strOff)
                        treeBb.putInt(strLen)
                    }
                    CxmlAttrSnapshot.TYPE_FILE -> {
                        val slotId = attr.slotId
                        if (slotId == null) {
                            treeBb.putInt(0)
                            treeBb.putInt(0)
                        } else {
                            val (fOff, fLen) = fileSliceBySlotId.getValue(slotId)
                            treeBb.putInt(fOff)
                            treeBb.putInt(fLen)
                        }
                    }
                    CxmlAttrSnapshot.TYPE_ID, CxmlAttrSnapshot.TYPE_ID_REF -> {
                        val key = attr.stringValue.ifBlank { node.snapshot.nodeId }
                        val idOff = idOffsetsByName.getValue(key)
                        val idLen = key.toByteArray(Charsets.UTF_8).size
                        treeBb.putInt(idOff)
                        treeBb.putInt(idLen)
                    }
                    else -> {
                        treeBb.putInt(attr.intValue)
                        treeBb.putInt(attr.rawSize)
                    }
                }
            }
        }

        val idTableBytes = idTableStream.toByteArray()
        val stringTableBytes = stringTableStream.toByteArray()
        val intArrayBytes = hexToBytes(state.tree.intArrayTableHex)
        val floatArrayBytes = hexToBytes(state.tree.floatArrayTableHex)
        val fileTableBytes = fileTableStream.toByteArray()

        // 5. Monta o contêiner P3TF respeitando ordem estrita e alinhamento de 16 bytes por tabela.
        val out = ByteArrayOutputStream(
            HEADER_SIZE + treeBytes.size + idTableBytes.size + stringTableBytes.size +
                intArrayBytes.size + floatArrayBytes.size + fileTableBytes.size + 128,
        )
        out.write(ByteArray(HEADER_SIZE)) // placeholder do cabeçalho

        fun appendSection(section: ByteArray): Pair<Int, Int> {
            if (section.isEmpty()) return out.size() to 0
            val pad = (16 - (out.size() and 15)) and 15
            if (pad > 0) out.write(ByteArray(pad))
            val start = out.size()
            out.write(section)
            return start to section.size
        }

        val (treeOff, treeLen) = appendSection(treeBytes)
        val (idsOff, idsLen) = appendSection(idTableBytes)
        val (strOff, strLen) = appendSection(stringTableBytes)
        val (intArrOff, intArrLen) = appendSection(intArrayBytes)
        val (fltArrOff, fltArrLen) = appendSection(floatArrayBytes)
        val (filesOff, filesLen) = appendSection(fileTableBytes)

        val compiled = out.toByteArray()
        require(compiled.size <= MAX_P3T_BYTES) { "Arquivo P3T compilado excede o limite de $MAX_P3T_BYTES bytes" }
        val cxmlVersion = if (state.tree.version > 0) state.tree.version else CxmlTreeModel.DEFAULT_CXML_VERSION

        ByteBuffer.wrap(compiled, 0, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(MAGIC)
            putInt(cxmlVersion)
            putInt(treeOff)
            putInt(treeLen)
            putInt(idsOff)
            putInt(idsLen)
            putInt(strOff)
            putInt(strLen)
            putInt(intArrOff)
            putInt(intArrLen)
            putInt(fltArrOff)
            putInt(fltArrLen)
            putInt(filesOff)
            putInt(filesLen)
        }
        onProgress?.invoke(1f, state.sourceFileName)
        return compiled
    }

    /**
     * Reabre o binário P3T reconstruído e confirma metadados, estrutura CXML, recursos editados
     * e preservação bit-a-bit (SHA-256) de todos os itens originais não editados.
     */
    fun verifyRebuiltP3t(
        rebuiltBytes: ByteArray,
        fileName: String,
        project: ThemeProjectState,
        blobResolver: (ThemeAssetSlot) -> ByteArray,
    ): P3tBuildVerificationResult {
        val reopened = parseInternal(rebuiltBytes, fileName)
        val details = ArrayList<String>()

        if (!reopened.structured) {
            details += "A árvore CXML reaberta não foi reconhecida como estruturada."
        }

        val actualMeta = reopened.inspection.metadata
        val expectedMeta = ThemeMetadata(
            name = project.metadata.name.trim(),
            author = project.metadata.author.trim(),
            version = project.metadata.version.trim(),
            genre = project.metadata.genre.trim(),
            comment = project.metadata.comment.trim(),
            url = project.metadata.url.trim(),
        )
        val metaMatches = actualMeta == expectedMeta
        if (!metaMatches) {
            details += "Metadados divergentes após reabertura: esperado=$expectedMeta obtido=$actualMeta"
        }

        val expectedDigests = project.assets.map { slot ->
            ThemeAssetValidator.sha256Hex(blobResolver(slot))
        }
        val reopenedDigests = reopened.extractedAssets.map { it.info.sha256 }

        val remainingActual = reopenedDigests.toMutableList()
        var matchedAssets = 0
        for ((idx, expectedSha) in expectedDigests.withIndex()) {
            val foundAt = remainingActual.indexOf(expectedSha)
            if (foundAt >= 0) {
                remainingActual.removeAt(foundAt)
                matchedAssets++
            } else {
                details += "SHA-256 do recurso '${project.assets[idx].displayName}' não encontrado no P3T reaberto."
            }
        }

        var untouchedPreserved = 0
        for (slot in project.assets) {
            if (slot.state == ThemeAssetState.ORIGINAL && slot.originalSha256 != null) {
                if (slot.originalSha256 in reopenedDigests) {
                    untouchedPreserved++
                } else {
                    details += "Item original intocado '${slot.displayName}' não preservou seu SHA-256 original."
                }
            }
        }
        val expectedUntouched = project.assets.count { it.state == ThemeAssetState.ORIGINAL && it.originalSha256 != null }

        val passed = reopened.structured &&
            metaMatches &&
            matchedAssets == project.assets.size &&
            reopened.extractedAssets.size == project.assets.size &&
            untouchedPreserved == expectedUntouched &&
            details.isEmpty()

        return P3tBuildVerificationResult(
            passed = passed,
            structured = reopened.structured,
            metadataMatches = metaMatches,
            expectedAssetCount = project.assets.size,
            verifiedAssetCount = matchedAssets,
            untouchedPreservedCount = untouchedPreserved,
            preservedNodeCount = reopened.inspection.preservedNodeCount,
            details = details,
        )
    }

    // ------------------------------------------------------------------------- Internals

    private class FlatNode(
        val snapshot: CxmlElementSnapshot,
        val parentIndex: Int,
    ) {
        var childIndices: List<Int> = emptyList()
        var treeOffset: Int = 0
        var prevSiblingOffset: Int = -1
        var nextSiblingOffset: Int = -1
        var firstChildOffset: Int = -1
        var lastChildOffset: Int = -1
    }

    private data class TableSlice(val start: Int, val length: Int) {
        val end: Int get() = start + length

        fun checkRange(relative: Int, size: Int): Int {
            require(relative >= 0 && size >= 0 && relative.toLong() + size.toLong() <= length.toLong()) {
                "Referência CXML fora dos limites da tabela ($relative + $size > $length)"
            }
            return start + relative
        }

        fun readCString(raw: ByteArray, relative: Int): String {
            val at = checkRange(relative, 1)
            var stop = at
            while (stop < end && stop - at < MAX_STRING_LEN && raw[stop].toInt() != 0) {
                stop++
            }
            require(stop < end && raw[stop].toInt() == 0) { "String CXML não terminada em zero" }
            return String(raw, at, stop - at, Charsets.UTF_8)
        }
    }

    private data class ParsedRawElement(
        val offsetInTree: Int,
        val nodeId: String,
        val tag: String,
        val parentOffset: Int,
        val prevSiblingOffset: Int,
        val nextSiblingOffset: Int,
        val firstChildOffset: Int,
        val lastChildOffset: Int,
        val attributes: List<CxmlAttrSnapshot>,
    )

    private class ExtractedRawAsset(
        val slotRefKey: String,
        val logicalId: String,
        val elementTag: String,
        val attrName: String,
        val info: P3tAssetEntryInfo,
        val bytes: ByteArray,
    )

    private class ParsedP3t(
        val inspection: P3tInspectionReport,
        val structured: Boolean,
        val rootNode: CxmlElementSnapshot?,
        val extractedAssets: List<ExtractedRawAsset>,
        val intArrayTableBytes: ByteArray,
        val floatArrayTableBytes: ByteArray,
    )

    private fun parseInternal(raw: ByteArray, fileName: String): ParsedP3t {
        require(raw.size in HEADER_SIZE..MAX_P3T_BYTES) { "Tamanho do arquivo P3T inválido (${raw.size} B)" }
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        require(bb.getInt(0) == MAGIC) { "Assinatura P3TF ausente no cabeçalho" }
        val version = bb.getInt(4)

        var lastEnd = HEADER_SIZE
        fun readTable(headerPos: Int): TableSlice {
            val start = bb.getInt(headerPos)
            val size = bb.getInt(headerPos + 4)
            require(
                start >= 0 && size >= 0 &&
                    start.toLong() + size.toLong() <= raw.size.toLong() &&
                    (size == 0 || start >= lastEnd),
            ) {
                "Tabela P3TF fora dos limites no cabeçalho (offset=$headerPos)"
            }
            if (size > 0) lastEnd = start + size
            return TableSlice(start, size)
        }

        val tree = readTable(8)
        val ids = readTable(16)
        val strings = readTable(24)
        val intArrays = readTable(32)
        val floatArrays = readTable(40)
        val files = readTable(48)

        val infoFields = LinkedHashMap<String, String>()
        val rawElements = ArrayList<ParsedRawElement>()
        val extracted = ArrayList<ExtractedRawAsset>()
        val usedNames = HashSet<String>()
        var anyCompressed = false
        var remainingBudget = MAX_P3T_BYTES

        fun registerAsset(
            slotRefKey: String,
            payloadBytes: ByteArray,
            offsetInPayload: Int,
            zipped: Boolean,
            elementTag: String,
            attrKey: String,
            logicalId: String?,
        ) {
            require(extracted.size < MAX_ASSETS && payloadBytes.size <= remainingBudget) {
                "Quantidade ou volume de recursos do tema excede o limite de segurança"
            }
            remainingBudget -= payloadBytes.size
            val kind = ThemeAssetValidator.detectFormatKind(payloadBytes)
            val ext = ThemeAssetValidator.extensionForKind(kind)
            val baseStem = sanitizeToken(logicalId ?: attrKey).ifBlank { "asset_${extracted.size + 1}" }
            var candidateName = "$baseStem.$ext"
            var disambiguator = extracted.size
            while (!usedNames.add(candidateName.lowercase())) {
                candidateName = "${baseStem}_${++disambiguator}.$ext"
            }
            val category = ThemeAssetCategory.classify(elementTag, attrKey, logicalId, kind)
            val sha = ThemeAssetValidator.sha256Hex(payloadBytes)
            val entryInfo = P3tAssetEntryInfo(
                name = candidateName,
                role = elementTag,
                kind = kind,
                category = category,
                sizeBytes = payloadBytes.size,
                offsetInPayload = offsetInPayload,
                compressed = zipped,
                sha256 = sha,
            )
            extracted += ExtractedRawAsset(
                slotRefKey = slotRefKey,
                logicalId = baseStem,
                elementTag = elementTag,
                attrName = attrKey,
                info = entryInfo,
                bytes = payloadBytes,
            )
        }

        var cursor = tree.start
        var themeRoot = false
        var attrBudget = MAX_ATTR_BUDGET

        while (cursor < tree.end) {
            require(rawElements.size < MAX_ELEMENTS && tree.end - cursor >= 28) {
                "Árvore CXML corrompida ou truncada"
            }
            val elemRelOffset = cursor - tree.start
            val tag = strings.readCString(raw, bb.getInt(cursor))
            if (elemRelOffset == 0) {
                themeRoot = tag == "theme" || tag == "p3t"
            }
            val attrCount = bb.getInt(cursor + 4)
            val parentOff = bb.getInt(cursor + 8)
            val prevOff = bb.getInt(cursor + 12)
            val nextOff = bb.getInt(cursor + 16)
            val firstChildOff = bb.getInt(cursor + 20)
            val lastChildOff = bb.getInt(cursor + 24)
            cursor += 28

            require(attrCount in 0..minOf(256, (tree.end - cursor) / 16)) {
                "Contagem de atributos CXML inválida ($attrCount)"
            }
            attrBudget -= attrCount
            require(attrBudget >= 0) { "Excesso de atributos na árvore CXML" }

            var elementId: String? = null
            val pendingAttrs = ArrayList<CxmlAttrSnapshot>(attrCount)
            val fileRefs = ArrayList<Triple<Int, String, Pair<Int, Int>>>()

            for (attrIdx in 0 until attrCount) {
                val attrName = strings.readCString(raw, bb.getInt(cursor))
                val attrType = bb.getInt(cursor + 4)
                val attrVal = bb.getInt(cursor + 8)
                val attrSize = bb.getInt(cursor + 12)
                cursor += 16

                when (attrType) {
                    CxmlAttrSnapshot.TYPE_STRING -> {
                        val str = strings.readCString(raw, attrVal)
                        if (tag == "info" && attrName in METADATA_KEYS) {
                            infoFields[attrName] = str
                        }
                        pendingAttrs += CxmlAttrSnapshot(
                            name = attrName,
                            type = attrType,
                            rawSize = attrSize,
                            stringValue = str,
                        )
                    }
                    CxmlAttrSnapshot.TYPE_FILE -> {
                        if (attrSize != 0) {
                            val absPos = files.checkRange(attrVal, attrSize)
                            val refKey = "f_${rawElements.size}_$attrIdx"
                            fileRefs += Triple(attrIdx, refKey, absPos to attrSize)
                            pendingAttrs += CxmlAttrSnapshot(
                                name = attrName,
                                type = attrType,
                                intValue = attrVal,
                                rawSize = attrSize,
                                slotId = refKey,
                            )
                        } else {
                            pendingAttrs += CxmlAttrSnapshot(
                                name = attrName,
                                type = attrType,
                                intValue = 0,
                                rawSize = 0,
                                slotId = null,
                            )
                        }
                    }
                    CxmlAttrSnapshot.TYPE_ID -> {
                        ids.checkRange(attrVal, 5)
                        val idStr = ids.readCString(raw, attrVal + 4)
                        elementId = idStr
                        pendingAttrs += CxmlAttrSnapshot(
                            name = attrName,
                            type = attrType,
                            rawSize = attrSize,
                            stringValue = idStr,
                        )
                    }
                    CxmlAttrSnapshot.TYPE_ID_REF -> {
                        ids.checkRange(attrVal, 5)
                        val refStr = ids.readCString(raw, attrVal + 4)
                        pendingAttrs += CxmlAttrSnapshot(
                            name = attrName,
                            type = attrType,
                            rawSize = attrSize,
                            stringValue = refStr,
                        )
                    }
                    else -> {
                        pendingAttrs += CxmlAttrSnapshot(
                            name = attrName,
                            type = attrType,
                            intValue = attrVal,
                            rawSize = attrSize,
                        )
                    }
                }
            }

            for ((attrIdx, refKey, slice) in fileRefs) {
                val (absStart, storedLen) = slice
                val attrName = pendingAttrs[attrIdx].name
                val zipped = looksLikeZlib(raw, absStart, storedLen)
                val payload = if (zipped) {
                    inflateZlib(raw, absStart, storedLen, remainingBudget)
                } else {
                    raw.copyOfRange(absStart, absStart + storedLen)
                }
                anyCompressed = anyCompressed || zipped
                val logical = when {
                    tag == "info" -> if (elementId != null) "${elementId}_$attrName" else "preview_$attrName"
                    elementId != null && fileRefs.size > 1 -> "${elementId}_$attrName"
                    elementId != null -> elementId
                    else -> "${tag}_$attrName"
                }
                registerAsset(
                    slotRefKey = refKey,
                    payloadBytes = payload,
                    offsetInPayload = absStart - HEADER_SIZE,
                    zipped = zipped,
                    elementTag = tag,
                    attrKey = attrName,
                    logicalId = logical,
                )
            }

            rawElements += ParsedRawElement(
                offsetInTree = elemRelOffset,
                nodeId = "n_${rawElements.size}",
                tag = tag,
                parentOffset = parentOff,
                prevSiblingOffset = prevOff,
                nextSiblingOffset = nextOff,
                firstChildOffset = firstChildOff,
                lastChildOffset = lastChildOff,
                attributes = pendingAttrs,
            )
        }

        val recognizedStructuredAssets = extracted.any { it.info.kind != "UNKNOWN" }
        val structured = themeRoot && version > 0 && recognizedStructuredAssets

        if (extracted.isEmpty()) {
            val scanStart = if (files.length > 0) files.start else HEADER_SIZE
            val scanLen = if (files.length > 0) files.length else (raw.size - scanStart)
            require(scanLen > 0) { "Nenhum recurso reconhecido no arquivo P3T" }
            val zipped = looksLikeZlib(raw, scanStart, scanLen)
            val data = if (zipped) inflateZlib(raw, scanStart, scanLen, remainingBudget) else raw
            anyCompressed = anyCompressed || zipped
            val baseOffset = if (zipped) 0 else scanStart
            val endOffset = if (zipped) data.size else (scanStart + scanLen)
            var foundIdx = 0
            scanRawSignatures(data, baseOffset, endOffset) { pos, len, ext ->
                val slice = data.copyOfRange(pos, pos + len)
                val role = when (ext) {
                    "vag" -> "se"
                    else -> "recurso"
                }
                val id = "scanned_${++foundIdx}"
                registerAsset(
                    slotRefKey = "scan_$foundIdx",
                    payloadBytes = slice,
                    offsetInPayload = (scanStart - HEADER_SIZE) + (pos - baseOffset),
                    zipped = zipped,
                    elementTag = role,
                    attrKey = "src",
                    logicalId = id,
                )
            }
        }

        require(extracted.isNotEmpty()) { "Nenhum recurso reconhecido no arquivo P3T" }

        val defaultName = fileName.substringAfterLast('/').substringBeforeLast('.').ifBlank { "Tema" }
        val metadata = ThemeMetadata(
            name = infoFields["name"]?.takeIf { it.isNotBlank() } ?: defaultName,
            author = infoFields["author"].orEmpty(),
            version = infoFields["version"]?.takeIf { it.isNotBlank() } ?: "1.0",
            genre = infoFields["genre"].orEmpty(),
            comment = infoFields["comment"].orEmpty(),
            url = infoFields["url"].orEmpty(),
        )

        val rootSnapshot = if (rawElements.isNotEmpty()) assembleElementHierarchy(rawElements) else null
        val preservedCount = rootSnapshot?.countNodes() ?: 0

        val intArrayBytes = if (intArrays.length > 0) {
            raw.copyOfRange(intArrays.start, intArrays.end)
        } else {
            ByteArray(0)
        }
        val floatArrayBytes = if (floatArrays.length > 0) {
            raw.copyOfRange(floatArrays.start, floatArrays.end)
        } else {
            ByteArray(0)
        }

        val report = P3tInspectionReport(
            fileName = fileName,
            version = version,
            structured = structured,
            compressed = anyCompressed,
            totalFileSizeBytes = raw.size.toLong(),
            preservedNodeCount = preservedCount,
            metadata = metadata,
            assets = extracted.map { it.info },
        )
        return ParsedP3t(
            inspection = report,
            structured = structured,
            rootNode = rootSnapshot,
            extractedAssets = extracted,
            intArrayTableBytes = intArrayBytes,
            floatArrayTableBytes = floatArrayBytes,
        )
    }

    private fun assembleElementHierarchy(elements: List<ParsedRawElement>): CxmlElementSnapshot {
        val byOffset = elements.associateBy { it.offsetInTree }
        val childrenByOffset = LinkedHashMap<Int, MutableList<Int>>(elements.size)
        for (el in elements) childrenByOffset[el.offsetInTree] = ArrayList()

        val attached = HashSet<Int>()
        val rootOffset = elements.first().offsetInTree
        attached += rootOffset

        // Primeiro tenta reconstruir pelos ponteiros firstChildOffset -> nextSiblingOffset.
        for (el in elements) {
            var childOff = el.firstChildOffset
            var guard = 0
            while (childOff >= 0 && guard++ < elements.size) {
                val child = byOffset[childOff] ?: break
                if (child.offsetInTree != rootOffset && attached.add(child.offsetInTree)) {
                    childrenByOffset.getValue(el.offsetInTree).add(child.offsetInTree)
                }
                if (childOff == el.lastChildOffset) break
                childOff = child.nextSiblingOffset
            }
        }

        // Em seguida aproveita parentOffset para nós ainda não anexados.
        for (el in elements.drop(1)) {
            if (el.offsetInTree in attached) continue
            val parent = byOffset[el.parentOffset]
            val targetParent = if (parent != null && parent.offsetInTree != el.offsetInTree) {
                parent.offsetInTree
            } else {
                rootOffset
            }
            attached += el.offsetInTree
            childrenByOffset.getValue(targetParent).add(el.offsetInTree)
        }

        val visiting = HashSet<Int>()
        fun buildNode(offset: Int): CxmlElementSnapshot {
            val raw = byOffset.getValue(offset)
            if (!visiting.add(offset)) {
                return CxmlElementSnapshot(nodeId = raw.nodeId, tag = raw.tag, attributes = raw.attributes)
            }
            val kids = childrenByOffset[offset].orEmpty().map { buildNode(it) }
            visiting.remove(offset)
            return CxmlElementSnapshot(
                nodeId = raw.nodeId,
                tag = raw.tag,
                attributes = raw.attributes,
                children = kids,
            )
        }

        return buildNode(rootOffset)
    }

    private fun remapTreeSlotIds(
        node: CxmlElementSnapshot,
        slotIdByParsedKey: Map<String, String>,
    ): CxmlElementSnapshot = node.copy(
        attributes = node.attributes.map { attr ->
            if (attr.type == CxmlAttrSnapshot.TYPE_FILE && attr.slotId != null) {
                attr.copy(slotId = slotIdByParsedKey[attr.slotId])
            } else {
                attr
            }
        },
        children = node.children.map { remapTreeSlotIds(it, slotIdByParsedKey) },
    )

    private fun buildSynthesizedTreeForFallback(
        version: Int,
        metadata: ThemeMetadata,
        slots: List<ThemeAssetSlot>,
    ): CxmlTreeModel {
        val previewSlot = slots.firstOrNull { it.category == ThemeAssetCategory.PREVIEW }
        val infoAttrs = buildMetadataAttributes(metadata).toMutableList()
        if (previewSlot != null) {
            infoAttrs += CxmlAttrSnapshot(name = "icon", type = CxmlAttrSnapshot.TYPE_FILE, slotId = previewSlot.slotId)
        }
        val children = ArrayList<CxmlElementSnapshot>()
        children += CxmlElementSnapshot(nodeId = "synth_info", tag = "info", attributes = infoAttrs)

        for (slot in slots) {
            if (slot.slotId == previewSlot?.slotId) continue
            children += createElementForAddedSlot(slot)
        }
        val root = CxmlElementSnapshot(
            nodeId = "synth_root",
            tag = "theme",
            attributes = listOf(
                CxmlAttrSnapshot(name = "version", type = CxmlAttrSnapshot.TYPE_STRING, stringValue = metadata.version),
            ),
            children = children,
        )
        return CxmlTreeModel(version = version, root = root)
    }

    private fun synchronizeTreeWithProject(
        root: CxmlElementSnapshot,
        metadata: ThemeMetadata,
        assets: List<ThemeAssetSlot>,
        activeBySlotId: Map<String, ThemeAssetSlot>,
    ): CxmlElementSnapshot {
        // 1. Garante que a raiz seja reconhecida como estruturada ("theme" ou "p3t").
        val safeRootTag = if (root.tag == "theme" || root.tag == "p3t") root.tag else "theme"

        // 2. Remove elementos-folha que dependiam exclusivamente de um recurso removido pelo usuário.
        val referencedBeforePrune = HashSet<String>()
        fun collectReferencedSlots(node: CxmlElementSnapshot) {
            node.attributes.forEach { attr ->
                if (attr.type == CxmlAttrSnapshot.TYPE_FILE && attr.slotId != null && attr.slotId in activeBySlotId) {
                    referencedBeforePrune += attr.slotId
                }
            }
            node.children.forEach(::collectReferencedSlots)
        }
        collectReferencedSlots(root)

        fun pruneRemovedLeafNodes(node: CxmlElementSnapshot, isRoot: Boolean): CxmlElementSnapshot? {
            val hadFileAttr = node.attributes.any { it.type == CxmlAttrSnapshot.TYPE_FILE && it.slotId != null }
            val filteredAttrs = node.attributes.mapNotNull { attr ->
                if (attr.type == CxmlAttrSnapshot.TYPE_FILE && attr.slotId != null && attr.slotId !in activeBySlotId) {
                    null
                } else {
                    attr
                }
            }
            val prunedChildren = node.children.mapNotNull { pruneRemovedLeafNodes(it, isRoot = false) }
            val stillHasFileAttr = filteredAttrs.any { it.type == CxmlAttrSnapshot.TYPE_FILE && it.slotId != null }
            if (!isRoot && node.tag != "info" && hadFileAttr && !stillHasFileAttr && prunedChildren.isEmpty()) {
                return null
            }
            return node.copy(attributes = filteredAttrs, children = prunedChildren)
        }

        val prunedRoot = pruneRemovedLeafNodes(root.copy(tag = safeRootTag), isRoot = true)
            ?: CxmlElementSnapshot(nodeId = root.nodeId, tag = safeRootTag)

        // 3. Atualiza ou cria o nó <info> com os metadados vigentes, preservando quaisquer atributos extras.
        val unreferencedPreview = assets.firstOrNull {
            it.category == ThemeAssetCategory.PREVIEW && it.slotId !in referencedBeforePrune
        }

        var infoUpdated = false
        val updatedChildren = prunedRoot.children.map { child ->
            if (!infoUpdated && child.tag == "info") {
                infoUpdated = true
                val updatedInfo = mergeMetadataIntoInfoNode(child, metadata, unreferencedPreview)
                if (unreferencedPreview != null) referencedBeforePrune += unreferencedPreview.slotId
                updatedInfo
            } else {
                child
            }
        }.toMutableList()

        if (!infoUpdated) {
            val infoAttrs = buildMetadataAttributes(metadata).toMutableList()
            if (unreferencedPreview != null) {
                infoAttrs += CxmlAttrSnapshot(
                    name = "icon",
                    type = CxmlAttrSnapshot.TYPE_FILE,
                    slotId = unreferencedPreview.slotId,
                )
                referencedBeforePrune += unreferencedPreview.slotId
            }
            updatedChildren.add(0, CxmlElementSnapshot(nodeId = "auto_info", tag = "info", attributes = infoAttrs))
        }

        // 4. Anexa novos elementos CXML para quaisquer recursos ADDED ainda não referenciados na árvore.
        for (slot in assets) {
            if (slot.slotId in referencedBeforePrune) continue
            val newElem = createElementForAddedSlot(slot)
            val targetContainerTag = when (slot.category) {
                ThemeAssetCategory.ICON -> "icontable"
                ThemeAssetCategory.BACKGROUND -> "bgimagetable"
                ThemeAssetCategory.SOUND -> "setable"
                ThemeAssetCategory.POINTER -> "pointertable"
                else -> null
            }
            val containerIdx = if (targetContainerTag != null) {
                updatedChildren.indexOfFirst { it.tag == targetContainerTag }
            } else {
                -1
            }
            if (containerIdx >= 0) {
                val container = updatedChildren[containerIdx]
                updatedChildren[containerIdx] = container.copy(children = container.children + newElem)
            } else {
                updatedChildren += newElem
            }
            referencedBeforePrune += slot.slotId
        }

        return prunedRoot.copy(children = updatedChildren)
    }

    private fun mergeMetadataIntoInfoNode(
        infoNode: CxmlElementSnapshot,
        metadata: ThemeMetadata,
        extraPreview: ThemeAssetSlot?,
    ): CxmlElementSnapshot {
        val desired = mapOf(
            "name" to metadata.name.trim(),
            "author" to metadata.author.trim(),
            "version" to metadata.version.trim(),
            "genre" to metadata.genre.trim(),
            "comment" to metadata.comment.trim(),
            "url" to metadata.url.trim(),
        )
        val seenKeys = HashSet<String>()
        val merged = ArrayList<CxmlAttrSnapshot>(infoNode.attributes.size + 6)

        for (attr in infoNode.attributes) {
            if (attr.type == CxmlAttrSnapshot.TYPE_STRING && attr.name in METADATA_KEYS) {
                seenKeys += attr.name
                val nextValue = desired[attr.name].orEmpty()
                if (nextValue.isNotEmpty() || attr.name == "name" || attr.name == "version") {
                    merged += attr.copy(stringValue = nextValue)
                }
            } else {
                merged += attr
            }
        }
        for (key in METADATA_KEYS) {
            if (key in seenKeys) continue
            val v = desired[key].orEmpty()
            if (v.isNotEmpty() || key == "name" || key == "version") {
                merged += CxmlAttrSnapshot(name = key, type = CxmlAttrSnapshot.TYPE_STRING, stringValue = v)
            }
        }
        if (extraPreview != null && merged.none { it.type == CxmlAttrSnapshot.TYPE_FILE && it.slotId == extraPreview.slotId }) {
            val attrName = extraPreview.attrName.ifBlank { "icon" }
            merged += CxmlAttrSnapshot(name = attrName, type = CxmlAttrSnapshot.TYPE_FILE, slotId = extraPreview.slotId)
        }
        return infoNode.copy(attributes = merged)
    }

    private fun buildMetadataAttributes(metadata: ThemeMetadata): List<CxmlAttrSnapshot> = buildList {
        add(CxmlAttrSnapshot(name = "name", type = CxmlAttrSnapshot.TYPE_STRING, stringValue = metadata.name.trim()))
        if (metadata.author.isNotBlank()) {
            add(CxmlAttrSnapshot(name = "author", type = CxmlAttrSnapshot.TYPE_STRING, stringValue = metadata.author.trim()))
        }
        add(CxmlAttrSnapshot(name = "version", type = CxmlAttrSnapshot.TYPE_STRING, stringValue = metadata.version.trim()))
        if (metadata.genre.isNotBlank()) {
            add(CxmlAttrSnapshot(name = "genre", type = CxmlAttrSnapshot.TYPE_STRING, stringValue = metadata.genre.trim()))
        }
        if (metadata.comment.isNotBlank()) {
            add(CxmlAttrSnapshot(name = "comment", type = CxmlAttrSnapshot.TYPE_STRING, stringValue = metadata.comment.trim()))
        }
        if (metadata.url.isNotBlank()) {
            add(CxmlAttrSnapshot(name = "url", type = CxmlAttrSnapshot.TYPE_STRING, stringValue = metadata.url.trim()))
        }
    }

    private fun iconElementSnapshot(nodeId: String, logicalId: String, slotId: String): CxmlElementSnapshot =
        CxmlElementSnapshot(
            nodeId = nodeId,
            tag = "icon",
            attributes = listOf(
                CxmlAttrSnapshot(name = "id", type = CxmlAttrSnapshot.TYPE_ID, stringValue = logicalId),
                CxmlAttrSnapshot(name = "src", type = CxmlAttrSnapshot.TYPE_FILE, slotId = slotId),
            ),
        )

    private fun createElementForAddedSlot(slot: ThemeAssetSlot): CxmlElementSnapshot {
        val tag = when (slot.category) {
            ThemeAssetCategory.PREVIEW -> "info"
            ThemeAssetCategory.ICON -> "icon"
            ThemeAssetCategory.BACKGROUND -> "bgimage"
            ThemeAssetCategory.SOUND -> "se"
            ThemeAssetCategory.POINTER -> "pointer"
            ThemeAssetCategory.OTHER -> slot.elementTag.ifBlank { "resource" }
        }
        val fileAttr = slot.attrName.ifBlank {
            if (slot.category == ThemeAssetCategory.BACKGROUND) "hd" else "src"
        }
        val safeId = sanitizeToken(slot.logicalId).ifBlank { slot.slotId }
        val attrs = buildList {
            if (tag != "info") {
                add(CxmlAttrSnapshot(name = "id", type = CxmlAttrSnapshot.TYPE_ID, stringValue = safeId))
            }
            if (tag == "pointer") {
                add(CxmlAttrSnapshot(name = "base_x", type = CxmlAttrSnapshot.TYPE_INT, intValue = 8, rawSize = 4))
                add(CxmlAttrSnapshot(name = "base_y", type = CxmlAttrSnapshot.TYPE_INT, intValue = 8, rawSize = 4))
            }
            add(CxmlAttrSnapshot(name = fileAttr, type = CxmlAttrSnapshot.TYPE_FILE, slotId = slot.slotId))
        }
        return CxmlElementSnapshot(
            nodeId = "added_${slot.slotId}",
            tag = tag,
            attributes = attrs,
        )
    }

    private fun scanRawSignatures(
        data: ByteArray,
        start: Int,
        end: Int,
        onFound: (pos: Int, length: Int, ext: String) -> Unit,
    ) {
        val bb = ByteBuffer.wrap(data)
        var pos = start
        val unterminated = HashSet<String>()
        while (pos < end) {
            val ext = detectSignatureExtAt(data, pos, end)
            if (ext == null || ext in unterminated) {
                pos++
                continue
            }
            val size = when (ext) {
                "png", "jpg" -> {
                    val marker = if (ext == "png") PNG_END else JPG_END
                    var stop = pos + if (ext == "png") PurePngCodec.PNG_SIGNATURE.size else JPG_PREFIX.size
                    while (stop <= end - marker.size && !matchesAt(data, stop, end, marker)) stop++
                    if (stop > end - marker.size) {
                        unterminated += ext
                        0L
                    } else {
                        (stop + marker.size - pos).toLong()
                    }
                }
                "vag" -> if (end - pos >= 48) {
                    48L + (bb.order(ByteOrder.BIG_ENDIAN).getInt(pos + 12).toLong() and 0xFFFFFFFFL)
                } else {
                    0L
                }
                else -> if (end - pos >= 32) {
                    val order = if (data[pos] == 'M'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
                    16L + (bb.order(order).getInt(pos + 20).toLong() and 0xFFFFFFFFL)
                } else {
                    0L
                }
            }
            if (size > 0L && (ext != "gim" || size >= 32L) && pos.toLong() + size <= end.toLong()) {
                onFound(pos, size.toInt(), ext)
                pos += size.toInt()
            } else {
                pos++
            }
        }
    }

    private fun detectSignatureExtAt(data: ByteArray, pos: Int, end: Int): String? = when {
        matchesAt(data, pos, end, PurePngCodec.PNG_SIGNATURE) -> "png"
        matchesAt(data, pos, end, JPG_PREFIX) -> "jpg"
        matchesAt(data, pos, end, GIM_LE) || matchesAt(data, pos, end, GIM_BE) -> "gim"
        matchesAt(data, pos, end, VAG_PREFIX) -> "vag"
        else -> null
    }

    private fun matchesAt(data: ByteArray, pos: Int, end: Int, magic: ByteArray): Boolean =
        magic.size <= end - pos && magic.indices.all { data[pos + it] == magic[it] }

    private fun looksLikeZlib(data: ByteArray, start: Int, length: Int): Boolean {
        if (length < 2) return false
        val cmf = data[start].toInt() and 0xFF
        val flg = data[start + 1].toInt() and 0xFF
        return (cmf and 0x0F) == 8 && cmf <= 0x78 && ((cmf shl 8) + flg) % 31 == 0
    }

    private fun inflateZlib(data: ByteArray, start: Int, size: Int, maxOutBytes: Int): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(data, start, size)
            val out = ByteArrayOutputStream(minOf(maxOutBytes, maxOf(256, size * 2)))
            val buf = ByteArray(32 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                require(n > 0 || inflater.finished()) { "Fluxo zlib do recurso P3T truncado" }
                require(n <= maxOutBytes - out.size()) { "Recurso descomprimido do tema excede o limite de segurança" }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } catch (e: DataFormatException) {
            throw IllegalArgumentException("Fluxo comprimido do tema está corrompido", e)
        } finally {
            inflater.end()
        }
    }

    private fun deflateZlib(raw: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream(minOf(raw.size, 64 * 1024).coerceAtLeast(128))
            val buf = ByteArray(16 * 1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    internal fun prepareProjectBlobsDir(workspaceDir: File, projectId: String): File {
        val safeId = sanitizeToken(projectId).ifBlank { "project" }
        val dir = File(File(workspaceDir, "projects"), "$safeId/blobs")
        Files.createDirectories(dir.toPath())
        return dir
    }

    internal fun writeBlobSafely(blobsDir: File, blobFileName: String, bytes: ByteArray): File {
        Files.createDirectories(blobsDir.toPath())
        val base = blobsDir.canonicalFile
        val safeName = sanitizeOutputFileName(blobFileName, fallback = "blob.bin")
        val target = File(base, safeName).canonicalFile
        require(target.parentFile == base && !Files.isSymbolicLink(target.toPath())) {
            "Nome de blob inválido: $blobFileName"
        }
        Files.write(
            target.toPath(),
            bytes,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        return target
    }

    internal fun sanitizeToken(raw: String): String = buildString(minOf(raw.length, 80)) {
        for (ch in raw) {
            if (length >= 80) break
            when {
                ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-' -> append(ch)
                ch == ' ' || ch == '.' -> append('_')
            }
        }
    }.trim('_')

    internal fun sanitizeFileStem(raw: String): String =
        sanitizeToken(raw).take(48).ifBlank { "custom_theme" }

    internal fun sanitizeOutputFileName(raw: String, fallback: String): String {
        val cleaned = raw.replace('\\', '/').substringAfterLast('/').trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return fallback
        val dot = cleaned.lastIndexOf('.')
        val stem = if (dot > 0) cleaned.substring(0, dot) else cleaned
        val ext = if (dot > 0 && dot < cleaned.lastIndex) cleaned.substring(dot + 1) else ""
        val safeStem = sanitizeToken(stem).ifBlank { fallback.substringBeforeLast('.') }
        val safeExt = ext.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }.take(12)
        return if (safeExt.isNotEmpty()) "$safeStem.$safeExt" else safeStem
    }

    private fun bytesToHex(bytes: ByteArray): String =
        if (bytes.isEmpty()) "" else bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.isEmpty()) return ByteArray(0)
        require(clean.length % 2 == 0) { "Tabela hexadecimal com tamanho ímpar" }
        return ByteArray(clean.length / 2) { idx ->
            val pos = idx * 2
            clean.substring(pos, pos + 2).toInt(16).toByte()
        }
    }
}
