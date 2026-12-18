package dev.celldroid.kit.data

import android.net.Uri
import dev.celldroid.kit.media.MediaGenerateResult
import dev.celldroid.kit.media.MediaScaleMode
import dev.celldroid.kit.media.PackageMediaGenerator
import dev.celldroid.kit.media.PackageMediaPreset
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.storage.PkgStudioSubdir
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.resolveOrCreateSafSubdir
import dev.celldroid.kit.storage.writeSafBytesFile
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoFiles
import dev.celldroid.core.sfo.SfoParser
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.core.sfo.SfoWriter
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
        val doc = requireNotNull(state.sfo) { "PARAM.SFO indisponível." }
        if (!state.sourcePath.startsWith("content://") && File(state.sourcePath).isAbsolute) {
            val source = File(state.sourcePath)
            val entry = state.summary.entries.firstOrNull { !it.isDirectory && it.path.equals("PARAM.SFO", true) }
                ?: throw IOException("PARAM.SFO não encontrado no pacote.")
            _sfoEditor.value = SfoEditorState(File(source, entry.path), doc, toSfoFieldsImpl(doc), source)
        } else {
            val sfoDir = CellDroidWorkspaceDirs.ensurePkgStudioSubdir(
                File(runtime.preferencesStore.preferences.value.defaultOutputDir),
                PkgStudioSubdir.SFO,
            )
            val stem = state.summary.titleId.ifBlank { "PARAM" }.replace('/', '_').replace('\\', '_')
            val outFile = File(sfoDir, "${stem}_PARAM.SFO")
            _sfoEditor.value = SfoEditorState(outFile, doc, toSfoFieldsImpl(doc), packageSource = null)
        }
    }

    fun clearPackageEditor() {
        _sfoEditor.update { if (it?.packageSource != null) null else it }
    }

    suspend fun loadSfo(sfoFile: File): SfoEditorState = withContext(runtime.ioDispatcher) {
        val doc = SfoFiles.read(sfoFile)
        val state = SfoEditorState(sfoFile, doc, toSfoFieldsImpl(doc))
        _sfoEditor.value = state
        state
    }

    suspend fun loadSfoFromUri(uri: Uri, displayName: String): SfoEditorState = withContext(runtime.ioDispatcher) {
        val ctx = runtime.requireContext()
        val bytes = SafSourceOpener.readBytesLimited(ctx, uri, SfoFiles.MAX_SFO_BYTES.toInt())
        val doc = SfoParser.parse(bytes)
        val sfoDir = CellDroidWorkspaceDirs.ensurePkgStudioSubdir(
            File(runtime.preferencesStore.preferences.value.defaultOutputDir),
            PkgStudioSubdir.SFO,
        )
        val safeName = displayName.replace('/', '_').replace('\\', '_').ifBlank { "PARAM.SFO" }
        val fallbackFile = File(sfoDir, safeName)
        val state = SfoEditorState(fallbackFile, doc, toSfoFieldsImpl(doc), packageSource = null, safUri = uri)
        _sfoEditor.value = state
        state
    }

    suspend fun saveSfoToUri(
        uri: Uri,
        fallbackFile: File,
        document: SfoDocument,
    ): Pair<SfoSaveResult, Boolean> = withContext(runtime.ioDispatcher) {
        val ctx = runtime.requireContext()
        val bytes = SfoWriter.write(document)
        val wroteSaf = runCatching {
            ctx.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: return@runCatching false
            true
        }.getOrDefault(false)
        if (wroteSaf) {
            val state = SfoEditorState(fallbackFile, document, toSfoFieldsImpl(document), packageSource = null, safUri = uri)
            _sfoEditor.value = state
            return@withContext SfoSaveResult(fallbackFile, null, bytes.size) to true
        }
        val res = SfoFiles.writeAtomic(
            file = fallbackFile,
            document = document,
            backup = runtime.preferencesStore.preferences.value.backupSfoOnSave,
        )
        _sfoEditor.value = SfoEditorState(res.file, document, toSfoFieldsImpl(document), packageSource = null, safUri = null)
        SfoSaveResult(res.file, res.backupFile, res.bytesWritten) to false
    }

    suspend fun importSfoXmlFromUri(uri: Uri, displayName: String): SfoEditorState = withContext(runtime.ioDispatcher) {
        val ctx = runtime.requireContext()
        val bytes = SafSourceOpener.readBytesLimited(ctx, uri, 2 * 1024 * 1024)
        val doc = SfoXml.parse(bytes)
        val sfoDir = CellDroidWorkspaceDirs.ensurePkgStudioSubdir(
            File(runtime.preferencesStore.preferences.value.defaultOutputDir),
            PkgStudioSubdir.SFO,
        )
        val stem = displayName.substringBeforeLast('.').replace('/', '_').replace('\\', '_').ifBlank { "PARAM" }
        val defaultSfo = File(sfoDir, "$stem.SFO")
        val state = SfoEditorState(defaultSfo, doc, toSfoFieldsImpl(doc), packageSource = null, safUri = null)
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
        val next = if (current != null && current.packageSource == null && current.safUri == null) {
            current.copy(document = doc, fields = toSfoFieldsImpl(doc))
        } else {
            val sfoDir = CellDroidWorkspaceDirs.ensurePkgStudioSubdir(
                File(runtime.preferencesStore.preferences.value.defaultOutputDir),
                PkgStudioSubdir.SFO,
            )
            val defaultSfo = File(sfoDir, "PARAM.SFO")
            SfoEditorState(defaultSfo, doc, toSfoFieldsImpl(doc), packageSource = null, safUri = null)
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
        val outFile = destinationFile ?: File(
            CellDroidWorkspaceDirs.ensurePkgStudioSubdir(
                File(runtime.preferencesStore.preferences.value.defaultOutputDir),
                PkgStudioSubdir.SFO,
            ),
            "PARAM.SFO",
        )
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
            val dir = localOutputDir ?: CellDroidWorkspaceDirs.ensurePkgStudioSubdir(
                File(runtime.preferencesStore.preferences.value.defaultOutputDir),
                PkgStudioSubdir.MEDIA,
            )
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
            val dir = localOutputDir ?: CellDroidWorkspaceDirs.ensurePkgStudioSubdir(
                File(runtime.preferencesStore.preferences.value.defaultOutputDir),
                PkgStudioSubdir.MEDIA,
            )
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Não foi possível criar ${dir.name}")
            val out = uniqueMediaFile(dir, fileName)
            val tmp = File(dir, ".${out.name}.tmp")
            try {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(out)) {
                    out.writeBytes(bytes)
                    tmp.delete()
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            out.absolutePath
        }
    }

    private fun uniqueMediaFile(dir: File, requestedName: String): File {
        val clean = requestedName.replace('/', '_').replace('\\', '_').ifBlank { "media.png" }
        val first = File(dir, clean)
        if (!first.exists()) return first
        val dot = clean.lastIndexOf('.')
        val stem = if (dot > 0) clean.substring(0, dot) else clean
        val ext = if (dot > 0) clean.substring(dot) else ""
        var idx = 2
        while (true) {
            val next = File(dir, "${stem}_$idx$ext")
            if (!next.exists()) return next
            idx++
        }
    }
}
