package dev.celldroid.kit.data

import android.net.Uri
import dev.celldroid.kit.media.MediaGenerateResult
import dev.celldroid.kit.media.MediaScaleMode
import dev.celldroid.kit.media.PackageMediaGenerator
import dev.celldroid.kit.media.PackageMediaPreset
import dev.celldroid.kit.storage.resolveOrCreateSafSubdir
import dev.celldroid.kit.storage.writeSafBytesFile
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoFiles
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoXml
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal class SfoAndMediaDelegate(
    private val runtime: WorkspaceRuntime,
) {
    private val _sfoEditor = MutableStateFlow<SfoEditorState?>(null)
    val sfoEditor: StateFlow<SfoEditorState?> = _sfoEditor.asStateFlow()

    fun editInspectedSfo(state: RealPkgInspectionState) {
        val source = File(state.sourcePath)
        require(source.isAbsolute) { "Escolha um pacote local." }
        val doc = requireNotNull(state.sfo) { "PARAM.SFO indisponível." }
        val entry = state.summary.entries.firstOrNull { !it.isDirectory && it.path.equals("PARAM.SFO", true) }
            ?: throw IOException("PARAM.SFO não encontrado no pacote.")
        _sfoEditor.value = SfoEditorState(File(source, entry.path), doc, toSfoFieldsImpl(doc), source)
    }

    fun clearPackageEditor() {
        _sfoEditor.update { if (it?.packageSource != null) null else it }
    }

    suspend fun loadSfo(sfoFile: File): SfoEditorState = withContext(runtime.ioDispatcher) {
        if (!sfoFile.isFile) throw IOException("Arquivo de parâmetros não encontrado: ${sfoFile.name}")
        val doc = SfoParser.parse(sfoFile.readBytes())
        val state = SfoEditorState(sfoFile, doc, toSfoFieldsImpl(doc))
        _sfoEditor.value = state
        state
    }

    /** Grava [document] com backup `.bak` opcional e escrita atômica via arquivo temporário. */
    suspend fun saveSfo(sfoFile: File, document: SfoDocument): SfoSaveResult = withContext(runtime.ioDispatcher) {
        val res = SfoFiles.writeAtomic(
            file = sfoFile,
            document = document,
            backup = runtime.preferencesStore.preferences.value.backupSfoOnSave,
        )
        _sfoEditor.value = SfoEditorState(sfoFile, document, toSfoFieldsImpl(document))
        SfoSaveResult(res.file, res.backupFile, res.bytesWritten)
    }

    suspend fun importSfoXml(xmlFile: File): SfoEditorState = withContext(runtime.ioDispatcher) {
        if (!xmlFile.isFile) throw IOException("Arquivo XML não encontrado: ${xmlFile.name}")
        val doc = SfoXml.parse(xmlFile.readBytes())
        val current = _sfoEditor.value
        val next = if (current != null) {
            current.copy(document = doc, fields = toSfoFieldsImpl(doc))
        } else {
            val defaultSfo = File(runtime.preferencesStore.preferences.value.defaultOutputDir, "PARAM.SFO")
            SfoEditorState(defaultSfo, doc, toSfoFieldsImpl(doc))
        }
        _sfoEditor.value = next
        next
    }

    suspend fun exportSfoXml(document: SfoDocument, outputFile: File): File = withContext(runtime.ioDispatcher) {
        val dir = outputFile.absoluteFile.parentFile ?: throw IOException("Pasta de destino inválida")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Não foi possível criar a pasta de destino")
        val temp = File(dir, ".${outputFile.name}.tmp")
        try {
            temp.writeText(SfoXml.toXml(document), Charsets.UTF_8)
            if (!temp.renameTo(outputFile)) {
                outputFile.delete()
                if (!temp.renameTo(outputFile)) throw IOException("Não foi possível salvar ${outputFile.name}")
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
        outputFile
    }

    suspend fun createSfoFromPreset(
        kind: SfoPresetKind,
        title: String,
        titleId: String,
        appVer: String = "01.00",
        version: String = "01.00",
        systemVersion: String = SfoTemplateFactory.DEFAULT_SYSTEM_VERSION,
        destinationFile: File? = null,
    ): SfoEditorState = withContext(runtime.ioDispatcher) {
        val doc = SfoTemplateFactory.createPreset(
            kind = kind,
            title = title,
            titleId = titleId,
            appVer = appVer,
            version = version,
            systemVersion = systemVersion,
        )
        val outFile = destinationFile ?: File(runtime.preferencesStore.preferences.value.defaultOutputDir, "PARAM.SFO")
        val state = SfoEditorState(outFile, doc, toSfoFieldsImpl(doc))
        _sfoEditor.value = state
        state
    }

    suspend fun generatePackageMedia(
        sourceFile: File?,
        sourceUri: Uri?,
        preset: PackageMediaPreset,
        scaleMode: MediaScaleMode,
        localOutputDir: File?,
        safTreeUri: Uri?,
    ): MediaGenerateResult = withContext(runtime.ioDispatcher) {
        val ctx = runtime.requireContext()
        if (safTreeUri != null) {
            PackageMediaGenerator.generateToSafTree(ctx, sourceFile, sourceUri, preset, scaleMode, safTreeUri)
        } else {
            val dir = localOutputDir ?: File(runtime.preferencesStore.preferences.value.defaultOutputDir)
            PackageMediaGenerator.generateToFile(ctx, sourceFile, sourceUri, preset, scaleMode, dir)
        }
    }

    suspend fun exportInspectionMedia(
        bytes: ByteArray,
        fileName: String,
        localOutputDir: File?,
        safTreeUri: Uri?,
    ): String = withContext(runtime.ioDispatcher) {
        require(bytes.isNotEmpty()) { "Mídia vazia para exportação." }
        if (safTreeUri != null) {
            val ctx = runtime.requireContext()
            val tree = resolveOrCreateSafSubdir(ctx, safTreeUri, "")
            writeSafBytesFile(ctx, tree, fileName, "image/png", bytes)
        } else {
            val dir = localOutputDir ?: File(runtime.preferencesStore.preferences.value.defaultOutputDir)
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Não foi possível criar ${dir.name}")
            val out = File(dir, fileName)
            out.writeBytes(bytes)
            out.absolutePath
        }
    }
}
