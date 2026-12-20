package dev.celldroid.themeeditor

import dev.celldroid.api.HostStringProvider
import dev.celldroid.api.UiSeverity
import dev.celldroid.core.format.PkgMetadataEntry
import dev.celldroid.core.service.PkgArchive
import dev.celldroid.core.service.PkgVerifier
import dev.celldroid.core.theme.P3tThemeTools
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class P3tEngineAndMediaTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dummyStrings = object : HostStringProvider {
        override fun get(key: String, vararg args: Any): String = key
        override fun has(key: String): Boolean = true
    }

    @Test
    fun blankProjectCompilesAndMatchesCorePkgP3tThemeTools() {
        val workspace = tmp.newFolder("ws_blank")
        val blank = P3tCxmlEngine.createBlankProject(
            workspaceDir = workspace,
            name = "Tema Aurora",
            author = "Equipe CellDroidKit",
            version = "1.2",
        )
        assertEquals(ThemeProjectOrigin.BLANK, blank.origin)
        assertTrue(blank.assets.size >= 8)

        val draftStore = ThemeDraftStore(workspace)
        val p3tBytes = P3tCxmlEngine.compileProject(blank, blobResolver = { slot ->
            requireNotNull(draftStore.readProjectBlobOrNull(blank.projectId, slot))
        })
        val verify = P3tCxmlEngine.verifyRebuiltP3t(p3tBytes, "aurora.p3t", blank) { slot ->
            requireNotNull(draftStore.readProjectBlobOrNull(blank.projectId, slot))
        }
        assertTrue(verify.details.joinToString(), verify.passed)
        assertTrue(verify.structured)
        assertTrue(verify.metadataMatches)
        assertEquals(blank.assets.size, verify.verifiedAssetCount)

        // Valida com o leitor independente P3tThemeTools do core-pkg
        val p3tFile = tmp.newFile("aurora.p3t").apply { writeBytes(p3tBytes) }
        val coreInspection = P3tThemeTools.inspect(p3tFile)
        assertEquals("Tema Aurora", coreInspection.metadata.name)
        assertEquals("Equipe CellDroidKit", coreInspection.metadata.author)
        assertEquals("1.2", coreInspection.metadata.version)
        assertTrue(coreInspection.compressed)
        assertEquals(blank.assets.size, coreInspection.assets.size)

        val extractDir = tmp.newFolder("core_extract")
        val coreExtract = P3tThemeTools.extract(p3tFile, extractDir)
        assertEquals(blank.assets.size, coreExtract.extractedFiles)
        assertTrue(coreExtract.totalBytesWritten > 0L)
    }

    @Test
    fun rebuildPreservesUntouchedAssetsCustomCxmlNodesNumericTablesAndAccentedMetadata() {
        val workspace = tmp.newFolder("ws_rich")
        val draftStore = ThemeDraftStore(workspace)

        // Monta um tema rico com GIM, VAG, PNG, nós desconhecidos (<font>, <color>, <anim>), ID_REF e tabelas int/float.
        val base = P3tCxmlEngine.createBlankProject(workspace, name = "Original", author = "Autor A", version = "1.0")
        val gimPayload = buildSyntheticGim(width = 64, height = 64)
        val blobsDir = P3tCxmlEngine.prepareProjectBlobsDir(workspace, base.projectId)
        P3tCxmlEngine.writeBlobSafely(blobsDir, "custom_tex.gim", gimPayload)
        val gimSha = ThemeAssetValidator.sha256Hex(gimPayload)
        val gimSlot = ThemeAssetSlot(
            slotId = "slot_gim_tex",
            displayName = "custom_tex.gim",
            logicalId = "tex_anim",
            elementTag = "anim",
            attrName = "tex",
            category = ThemeAssetCategory.OTHER,
            formatKind = "GIM",
            blobFileName = "custom_tex.gim",
            originalBlobFileName = "custom_tex.gim",
            originalStoredFileName = "custom_tex.gim",
            originalSha256 = gimSha,
            currentSha256 = gimSha,
            sizeBytes = gimPayload.size,
            compressInP3t = false,
            state = ThemeAssetState.ORIGINAL,
        )

        val extraFontNode = CxmlElementSnapshot(
            nodeId = "custom_font",
            tag = "font",
            attributes = listOf(
                CxmlAttrSnapshot(name = "selection", type = CxmlAttrSnapshot.TYPE_INT, intValue = 2, rawSize = 4),
            ),
        )
        val extraAnimNode = CxmlElementSnapshot(
            nodeId = "custom_anim",
            tag = "anim",
            attributes = listOf(
                CxmlAttrSnapshot(name = "id", type = CxmlAttrSnapshot.TYPE_ID, stringValue = "anim_main"),
                CxmlAttrSnapshot(name = "target", type = CxmlAttrSnapshot.TYPE_ID_REF, stringValue = "icon_user"),
                CxmlAttrSnapshot(name = "speed", type = CxmlAttrSnapshot.TYPE_FLOAT, intValue = java.lang.Float.floatToIntBits(1.5f), rawSize = 4),
                CxmlAttrSnapshot(name = "vec_i", type = CxmlAttrSnapshot.TYPE_INT_ARRAY, intValue = 0, rawSize = 2),
                CxmlAttrSnapshot(name = "vec_f", type = CxmlAttrSnapshot.TYPE_FLOAT_ARRAY, intValue = 0, rawSize = 2),
                CxmlAttrSnapshot(name = "tex", type = CxmlAttrSnapshot.TYPE_FILE, slotId = gimSlot.slotId),
            ),
        )
        val richInitial = base.copy(
            assets = base.assets + gimSlot,
            tree = base.tree.copy(
                root = base.tree.root.copy(children = base.tree.root.children + listOf(extraFontNode, extraAnimNode)),
                intArrayTableHex = "0000000a00000014",
                floatArrayTableHex = "3f80000040000000",
            ),
        )

        val initialP3t = P3tCxmlEngine.compileProject(richInitial, blobResolver = { slot ->
            requireNotNull(draftStore.readProjectBlobOrNull(richInitial.projectId, slot))
        })

        // Reimporta o P3T compilado como um novo projeto e aplica edições parciais.
        val imported = P3tCxmlEngine.importP3tToProject(initialP3t, "rich.p3t", workspace)
        assertEquals(ThemeProjectOrigin.STRUCTURED_P3T, imported.origin)
        assertEquals("0000000a00000014", imported.tree.intArrayTableHex)
        assertEquals("3f80000040000000", imported.tree.floatArrayTableHex)

        val iconToModify = imported.assets.first { it.logicalId == "icon_user" }
        val iconToRemove = imported.assets.first { it.logicalId == "icon_network" }
        val untouchedSlots = imported.assets.filter { it.slotId != iconToModify.slotId && it.slotId != iconToRemove.slotId }

        val modifiedPng = PurePngCodec.generateTemplateIconPng(128, 128, accentRgb = 0xE11D48)
        val importedBlobs = P3tCxmlEngine.prepareProjectBlobsDir(workspace, imported.projectId)
        P3tCxmlEngine.writeBlobSafely(importedBlobs, "icon_user_mod.png", modifiedPng)
        val addedSound = PurePngCodec.generateTemplateSoundVag("se_decide", 44100)
        P3tCxmlEngine.writeBlobSafely(importedBlobs, "se_decide_new.vag", addedSound)

        val addedSoundSlot = ThemeAssetSlot(
            slotId = "slot_added_se",
            displayName = "se_decide.vag",
            logicalId = "se_decide",
            elementTag = "se",
            attrName = "src",
            category = ThemeAssetCategory.SOUND,
            formatKind = "VAG",
            blobFileName = "se_decide_new.vag",
            currentSha256 = ThemeAssetValidator.sha256Hex(addedSound),
            sizeBytes = addedSound.size,
            compressInP3t = true,
            state = ThemeAssetState.ADDED,
        )

        val editedMeta = ThemeMetadata(
            name = "Edição Café & Ação — São Paulo",
            author = "Estúdio Atlântico",
            version = "2.5-rc1",
            genre = "Arte & Música",
            comment = "Preservação integral de nós CXML e acentuação UTF-8",
            url = "https://example.org/temas/cafe",
        )
        val editedProject = imported.copy(
            metadata = editedMeta,
            assets = imported.assets
                .filterNot { it.slotId == iconToRemove.slotId }
                .map { slot ->
                    if (slot.slotId == iconToModify.slotId) {
                        slot.copy(
                            blobFileName = "icon_user_mod.png",
                            currentSha256 = ThemeAssetValidator.sha256Hex(modifiedPng),
                            sizeBytes = modifiedPng.size,
                            state = ThemeAssetState.MODIFIED,
                        )
                    } else {
                        slot
                    }
                } + addedSoundSlot,
            removedOriginalNames = listOf("icon/${iconToRemove.displayName}"),
        )

        val rebuiltBytes = P3tCxmlEngine.compileProject(editedProject, blobResolver = { slot ->
            requireNotNull(draftStore.readProjectBlobOrNull(editedProject.projectId, slot))
        })
        val verification = P3tCxmlEngine.verifyRebuiltP3t(rebuiltBytes, "rebuilt.p3t", editedProject) { slot ->
            requireNotNull(draftStore.readProjectBlobOrNull(editedProject.projectId, slot))
        }
        assertTrue(verification.details.joinToString(), verification.passed)
        assertEquals(untouchedSlots.size, verification.untouchedPreservedCount)

        // Reabre o resultado em um terceiro projeto para inspecionar a árvore CXML completa.
        val reopened = P3tCxmlEngine.importP3tToProject(rebuiltBytes, "rebuilt.p3t", workspace)
        assertEquals(editedMeta, reopened.metadata)
        assertEquals("0000000a00000014", reopened.tree.intArrayTableHex)
        assertEquals("3f80000040000000", reopened.tree.floatArrayTableHex)
        assertTrue(reopened.tree.root.children.any { it.tag == "font" })
        val animReopened = reopened.tree.root.children.firstOrNull { it.tag == "anim" }
        assertNotNull(animReopened)
        assertTrue(
            animReopened!!.attributes.any {
                it.type == CxmlAttrSnapshot.TYPE_ID_REF && it.stringValue == "icon_user"
            },
        )
        assertFalse(reopened.assets.any { it.currentSha256 == iconToRemove.originalSha256 })
        assertTrue(reopened.assets.any { it.currentSha256 == ThemeAssetValidator.sha256Hex(modifiedPng) })
        assertTrue(reopened.assets.any { it.currentSha256 == ThemeAssetValidator.sha256Hex(addedSound) })
        for (orig in untouchedSlots) {
            assertTrue(
                "Recurso intocado ${orig.displayName} deve preservar SHA-256",
                reopened.assets.any { it.currentSha256 == orig.originalSha256 },
            )
        }
    }

    @Test
    fun fallbackRawP3tConvertsToStructuredOnRebuildAndFailsDirectReadyPack() {
        val rawFallbackBytes = buildRawUnstructuredP3t()
        val rawFile = tmp.newFile("legacy_raw.p3t").apply { writeBytes(rawFallbackBytes) }

        val inspection = P3tCxmlEngine.inspect(rawFile)
        assertFalse(inspection.structured)
        assertEquals(2, inspection.assets.size)

        // Empacotamento direto de P3T pronto deve recusar arquivo não-estruturado.
        val directPkg = File(tmp.root, "should_not_exist.pkg")
        try {
            ThemePkgInstallerBuilder.buildFromReadyP3t(rawFile, directPkg, packager = testThemePackager)
            fail("Deveria recusar empacotamento direto de P3T não-estruturado")
        } catch (_: ReadyP3tNotStructuredException) {
            assertFalse(directPkg.exists())
        }

        // Importar no projeto converte para árvore CXML estruturada; reconstruir habilita instalação PKG!
        val ws = tmp.newFolder("ws_fallback")
        val draftStore = ThemeDraftStore(ws)
        val project = P3tCxmlEngine.importP3tFileToProject(rawFile, ws)
        assertEquals(ThemeProjectOrigin.FALLBACK_P3T, project.origin)
        assertEquals(2, project.assets.size)

        val rebuiltP3t = File(tmp.root, "converted_structured.p3t")
        val rebuiltPkg = File(tmp.root, "converted_structured.pkg")
        val pkgResult = ThemePkgInstallerBuilder.buildFromRebuiltProject(
            packager = testThemePackager,
            project = project,
            blobResolver = { slot -> requireNotNull(draftStore.readProjectBlobOrNull(project.projectId, slot)) },
            outputP3tFile = rebuiltP3t,
            outputPkgFile = rebuiltPkg,
            finalized = false,
        )
        assertTrue(pkgResult.rebuiltFromProject)
        assertTrue(pkgResult.verification!!.passed)
        assertTrue(P3tCxmlEngine.inspect(rebuiltP3t).structured)

        // P3tThemeTools.buildThemeInstallerPkg do core-pkg também aceita o P3T reconstruído!
        val corePkgOut = File(tmp.root, "core_from_converted.pkg")
        val corePack = P3tThemeTools.buildThemeInstallerPkg(rebuiltP3t, corePkgOut, finalized = false)
        assertTrue(corePack.totalSize > 0L)
    }

    @Test
    fun pkgInstallerDebugAndFinalizedHanPassCorePkgVerifierAndDifferentiateRebuildFromReadyPack() {
        val ws = tmp.newFolder("ws_pkg")
        val store = ThemeDraftStore(ws)
        val project = P3tCxmlEngine.createBlankProject(ws, name = "Tema Horizonte", author = "QA", version = "1.0")

        // 1. Modo Padrão (Debug) via reconstrução do projeto
        val debugP3t = File(tmp.root, "horizonte_dbg.p3t")
        val debugPkg = File(tmp.root, "horizonte_dbg.pkg")
        val debugRes = ThemePkgInstallerBuilder.buildFromRebuiltProject(
            packager = testThemePackager,
            project = project,
            blobResolver = { s -> requireNotNull(store.readProjectBlobOrNull(project.projectId, s)) },
            outputP3tFile = debugP3t,
            outputPkgFile = debugPkg,
            finalized = false,
        )
        assertTrue(debugRes.rebuiltFromProject)
        val debugVerify = PkgVerifier().verify(debugPkg, verifyHanSignature = true)
        assertTrue(debugVerify.checks.joinToString(), debugVerify.isValid)

        // 2. Modo Finalizado (HAN) via reconstrução do projeto
        val hanP3t = File(tmp.root, "horizonte_han.p3t")
        val hanPkg = File(tmp.root, "horizonte_han.pkg")
        val customCid = "UP0001-THEM00001_00-HORIZONTEHAN0001"
        val hanRes = ThemePkgInstallerBuilder.buildFromRebuiltProject(
            packager = testThemePackager,
            project = project,
            blobResolver = { s -> requireNotNull(store.readProjectBlobOrNull(project.projectId, s)) },
            outputP3tFile = hanP3t,
            outputPkgFile = hanPkg,
            customContentId = customCid,
            finalized = true,
        )
        assertEquals(customCid, hanRes.contentId)
        val hanVerify = PkgVerifier().verify(hanPkg, verifyHanSignature = true)
        assertTrue(hanVerify.checks.joinToString(), hanVerify.isValid)
        assertEquals(true, hanVerify.hanSignatureValid)

        PkgArchive.open(hanPkg).use { archive ->
            assertEquals(customCid, archive.header.contentId)
            assertTrue(archive.header.isRetail)
            assertEquals(0x09, archive.metadataValue(PkgMetadataEntry.TYPE_CONTENT_TYPE)?.intValue)
            val themeItem = archive.findItem("dev_hdd0/theme/horizonte_han.p3t")
            assertNotNull(themeItem)
            assertEquals("../../dev_hdd0/theme/horizonte_han.p3t", themeItem!!.rawName)
            assertArrayEquals(hanP3t.readBytes(), archive.readItemBytes(themeItem))
        }

        // 3. Empacotamento direto de P3T pronto: bytes do P3T permanecem bit-a-bit intocados
        val readyOriginalBytes = debugP3t.readBytes()
        val readyPkg = File(tmp.root, "direct_ready.pkg")
        val readyRes = ThemePkgInstallerBuilder.buildFromReadyP3t(
            packager = testThemePackager,
            readyP3tFile = debugP3t,
            outputPkgFile = readyPkg,
            finalized = true,
        )
        assertFalse(readyRes.rebuiltFromProject)
        assertEquals(null, readyRes.verification)
        val readyVerify = PkgVerifier().verify(readyPkg, verifyHanSignature = true)
        assertTrue(readyVerify.checks.joinToString(), readyVerify.isValid)
        assertEquals(true, readyVerify.hanSignatureValid)

        PkgArchive.open(readyPkg).use { archive ->
            val entry = requireNotNull(archive.findItem("dev_hdd0/theme/horizonte_dbg.p3t"))
            assertArrayEquals(readyOriginalBytes, archive.readItemBytes(entry))
        }
    }

    @Test
    fun transparencyAndInvalidDimensionsValidationAndFlattenFix() {
        // 1. Fundo com transparência = ERRO bloqueante; flattenAlpha = true corrige para RGB opaco válido.
        val rgbaIconBytes = PurePngCodec.generateTemplateIconPng(width = 1280, height = 720, accentRgb = 0x2563EB)
        val bgAlphaReport = ThemeAssetValidator.validate(rgbaIconBytes, ThemeAssetCategory.BACKGROUND, attrName = "hd")
        assertTrue(bgAlphaReport.hasTransparentPixels)
        assertTrue(bgAlphaReport.hasBlockingError)
        assertTrue(bgAlphaReport.issues.any { it.messageKey == "val.alphaBgError" && it.severity == UiSeverity.ERROR })

        val decodedRgba = PurePngCodec.decode(rgbaIconBytes)
        val flattened = PurePngCodec.transform(
            source = decodedRgba,
            targetWidth = 1280,
            targetHeight = 720,
            flattenAlpha = true,
            matteColorRgb = 0x101820,
        )
        assertFalse(flattened.hasAlphaChannel)
        assertFalse(flattened.hasTransparentPixels)
        val flattenedBytes = PurePngCodec.encode(flattened, includeAlpha = false)
        val bgFixedReport = ThemeAssetValidator.validate(flattenedBytes, ThemeAssetCategory.BACKGROUND, attrName = "hd")
        assertFalse(bgFixedReport.hasBlockingError)
        assertTrue(bgFixedReport.issues.any { it.messageKey == "val.alphaOk" && it.severity == UiSeverity.SUCCESS })

        // 2. Ícone 100% transparente = AVISO (val.alphaInvisibleWarn) e ícone sem alfa = AVISO (val.alphaIconWarn).
        val invisiblePng = PurePngCodec.encode(
            PngImage(width = 128, height = 128, pixelsArgb = IntArray(128 * 128) { 0x00000000 }, hasAlphaChannel = true),
            includeAlpha = true,
        )
        val invReport = ThemeAssetValidator.validate(invisiblePng, ThemeAssetCategory.ICON)
        assertTrue(invReport.isFullyTransparent)
        assertFalse(invReport.hasBlockingError)
        assertTrue(invReport.issues.any { it.messageKey == "val.alphaInvisibleWarn" && it.severity == UiSeverity.WARNING })

        val opaqueIconPng = PurePngCodec.generateTemplateWallpaperPng(width = 128, height = 128)
        val opaqueIconReport = ThemeAssetValidator.validate(opaqueIconPng, ThemeAssetCategory.ICON)
        assertFalse(opaqueIconReport.hasBlockingError)
        assertTrue(opaqueIconReport.issues.any { it.messageKey == "val.alphaIconWarn" && it.severity == UiSeverity.WARNING })

        // 3. Dimensões não recomendadas (WARNING) vs dimensões fora dos limites (ERROR).
        val nonStandardIcon = PurePngCodec.generateTemplateIconPng(width = 96, height = 96)
        val nonStdReport = ThemeAssetValidator.validate(nonStandardIcon, ThemeAssetCategory.ICON)
        assertFalse(nonStdReport.hasBlockingError)
        assertTrue(nonStdReport.issues.any { it.messageKey == "val.dimensionsNonStandard" && it.severity == UiSeverity.WARNING })

        val tinyIcon = PurePngCodec.generateTemplateIconPng(width = 8, height = 8)
        val tinyReport = ThemeAssetValidator.validate(tinyIcon, ThemeAssetCategory.ICON)
        assertTrue(tinyReport.hasBlockingError)
        assertTrue(tinyReport.issues.any { it.messageKey == "val.dimensionsInvalid" && it.severity == UiSeverity.ERROR })

        // 4. Cabeçalho IHDR com dimensão 0x128 ou 9000x9000 e arquivos truncados/corrompidos.
        val zeroWidthHeader = ByteBuffer.allocate(33).order(ByteOrder.BIG_ENDIAN).apply {
            put(PurePngCodec.PNG_SIGNATURE)
            putInt(13)
            put("IHDR".toByteArray(Charsets.US_ASCII))
            putInt(0) // width inválido
            putInt(128)
        }.array()
        val zeroHeaderReport = ThemeAssetValidator.validate(zeroWidthHeader, ThemeAssetCategory.ICON)
        assertTrue(zeroHeaderReport.hasBlockingError)
        assertTrue(zeroHeaderReport.issues.any { it.messageKey == "val.dimensionsInvalid" })

        val truncatedPng = rgbaIconBytes.copyOf(rgbaIconBytes.size - 10)
        assertTrue(ThemeAssetValidator.validate(truncatedPng, ThemeAssetCategory.ICON).hasBlockingError)

        val truncatedJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        assertTrue(ThemeAssetValidator.validate(truncatedJpeg, ThemeAssetCategory.BACKGROUND).hasBlockingError)

        val truncatedVag = PurePngCodec.generateTemplateSoundVag().copyOf(40)
        assertTrue(ThemeAssetValidator.validate(truncatedVag, ThemeAssetCategory.SOUND).hasBlockingError)
    }

    @Test
    fun missingAssetsAndInterruptedDraftDetectionAndRecovery() {
        val ws = tmp.newFolder("ws_drafts")
        val store = ThemeDraftStore(ws)
        val project = P3tCxmlEngine.createBlankProject(ws, name = "Tema Rascunho", author = "Dev", version = "1.0")

        // 1. Modifica um ícone mantendo o originalBlobFileName para testar fallback em corrupção de interrupção.
        val targetSlot = project.assets.first { it.category == ThemeAssetCategory.ICON }
        val modBytes = PurePngCodec.generateTemplateIconPng(128, 128, accentRgb = 0x10B981)
        val blobsDir = P3tCxmlEngine.prepareProjectBlobsDir(ws, project.projectId)
        P3tCxmlEngine.writeBlobSafely(blobsDir, "edited_icon.png", modBytes)
        val editedProject = project.copy(
            assets = project.assets.map { s ->
                if (s.slotId == targetSlot.slotId) {
                    s.copy(
                        blobFileName = "edited_icon.png",
                        currentSha256 = ThemeAssetValidator.sha256Hex(modBytes),
                        sizeBytes = modBytes.size,
                        state = ThemeAssetState.MODIFIED,
                    )
                } else {
                    s
                }
            },
        )

        val cleanSummary = store.saveDraft(
            project = editedProject,
            blobResolver = { s -> store.readProjectBlobOrNull(editedProject.projectId, s) },
            draftIdOverride = "draft_alpha",
        )
        assertEquals(DraftHealthStatus.CLEAN, cleanSummary.health)

        // 2. Simula interrupção abrupta durante salvamento (.saving.lock + manifest.json.tmp + blob editado corrompido).
        val draftDir = File(cleanSummary.directoryPath)
        val finalManifest = File(draftDir, ThemeDraftStore.MANIFEST_FILE)
        val tmpManifest = File(draftDir, ThemeDraftStore.MANIFEST_TMP_FILE)
        assertTrue(finalManifest.renameTo(tmpManifest))
        File(draftDir, ThemeDraftStore.SAVING_LOCK_FILE).writeText("123456789")
        File(File(draftDir, ThemeDraftStore.BLOBS_DIR), "edited_icon.png").writeBytes(byteArrayOf(1, 2, 3))

        val interruptedList = store.findInterruptedDrafts()
        assertEquals(1, interruptedList.size)
        assertEquals(DraftHealthStatus.INTERRUPTED, interruptedList.single().health)

        // Recupera o projeto interrompido: restaura manifesto do .tmp e faz fallback automático para o blob original!
        val recoveredFromInterrupt = store.loadOrRecoverDraft("draft_alpha")
        assertEquals(ThemeProjectOrigin.DRAFT, recoveredFromInterrupt.origin)
        val recoveredIcon = recoveredFromInterrupt.assets.first { it.slotId == targetSlot.slotId }
        assertEquals(ThemeAssetState.ORIGINAL, recoveredIcon.state)
        assertEquals(targetSlot.originalSha256, recoveredIcon.currentSha256)
        assertFalse(File(draftDir, ThemeDraftStore.SAVING_LOCK_FILE).exists())

        // 3. Simula recurso completamente ausente (apagando blob sem backup alternativo).
        val draftBeta = store.saveDraft(
            project = project,
            blobResolver = { s -> store.readProjectBlobOrNull(project.projectId, s) },
            draftIdOverride = "draft_missing",
        )
        val betaDir = File(draftBeta.directoryPath)
        val removedSlot = project.assets.last()
        assertTrue(File(File(betaDir, ThemeDraftStore.BLOBS_DIR), removedSlot.blobFileName).delete())

        val missingSummary = store.listDrafts().first { it.draftId == "draft_missing" }
        assertEquals(DraftHealthStatus.MISSING_ASSETS, missingSummary.health)

        val loadedWithMissing = store.loadOrRecoverDraft("draft_missing")
        val missingSlot = loadedWithMissing.assets.first { it.slotId == removedSlot.slotId }
        assertEquals(ThemeAssetState.MISSING, missingSlot.state)

        val auditWithMissing = ThemeProjectAuditor.audit(
            project = loadedWithMissing,
            blobResolver = { s -> store.readProjectBlobOrNull(loadedWithMissing.projectId, s) },
            strings = dummyStrings,
        )
        assertTrue(auditWithMissing.hasBlockingErrors)
        assertTrue(auditWithMissing.checks.any { it.detail == "val.missingAssetError" && it.severity == UiSeverity.ERROR })
    }

    // ------------------------------------------------------------------------- Synthetic Fixtures

    private fun buildSyntheticGim(width: Int, height: Int): ByteArray {
        val bodySize = 48
        val total = 16 + bodySize
        val out = ByteArray(total)
        "MIG.00.1GIM\u0000".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(16, 2)
        bb.putInt(20, bodySize)
        bb.putShort(40, width.toShort())
        bb.putShort(42, height.toShort())
        return out
    }

    private fun buildRawUnstructuredP3t(): ByteArray {
        val png = PurePngCodec.generateTemplateIconPng(64, 64, 0x38BDF8)
        val vag = PurePngCodec.generateTemplateSoundVag("se_raw", 22050)
        val payload = ByteArrayOutputStream().apply {
            write(ByteArray(12))
            write(png)
            write(ByteArray(8))
            write(vag)
        }.toByteArray()

        val total = ByteArray(P3tCxmlEngine.HEADER_SIZE + payload.size)
        ByteBuffer.wrap(total, 0, P3tCxmlEngine.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(P3tCxmlEngine.MAGIC)
            putInt(0x00000110)
            putInt(64); putInt(0) // tree vazia (não estruturado)
            putInt(64); putInt(0) // ids vazia
            putInt(64); putInt(0) // strings vazia
            putInt(64); putInt(0) // int arrays vazia
            putInt(64); putInt(0) // float arrays vazia
            putInt(64); putInt(payload.size) // files com assinaturas brutas
        }
        payload.copyInto(total, P3tCxmlEngine.HEADER_SIZE)
        return total
    }
}

internal val testThemePackager = dev.celldroid.api.ThemePackageService { source, output, id, finalized ->
    P3tThemeTools.buildThemeInstallerPkg(source, output, id, finalized)
}
