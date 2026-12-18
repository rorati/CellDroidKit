package dev.celldroid.plugins

import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.CancellationToken
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.isokit.IsoKit
import dev.celldroid.isokit.IsoKitEvent
import dev.celldroid.pkgkit.PkgKit
import dev.celldroid.pkgkit.PkgKitEvent
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

enum class ConsolePluginCategory(val label: String) {
    LICENSES("Licenças e Ativação"),
    UPDATES("Atualizações"),
    ISO_AND_DISC("Imagens ISO e Disco"),
    ARCHIVES("Arquivos Compactados"),
    THEMES_AND_MEDIA("Temas e Mídia"),
    TROPHIES("Troféus"),
    INTEGRITY_AND_CHEATS("Checksums e Trapaças"),
    PACKAGES("Pacotes Instaláveis"),
}

enum class ConsolePluginId(
    val stableId: String,
    val displayTitle: String,
    val category: ConsolePluginCategory,
) {
    LICENSE_MANAGER("license-manager", "Gerenciador de Licenças", ConsolePluginCategory.LICENSES),
    TITLE_UPDATES("title-updates", "Verificador de Atualizações", ConsolePluginCategory.UPDATES),
    MULTI_ARCHIVE("multi-archive", "Extrator Multi-Formato", ConsolePluginCategory.ARCHIVES),
    THEME_AND_MEDIA("theme-and-media", "Temas e Mídia de Pacotes", ConsolePluginCategory.THEMES_AND_MEDIA),
    TROPHY_INSPECTOR("trophy-trp", "Inspetor de Troféus", ConsolePluginCategory.TROPHIES),
    CHECKSUM_AND_CHEATS("checksum-and-cheats", "Verificador em Lote e Trapaças", ConsolePluginCategory.INTEGRITY_AND_CHEATS),
    PKG_SUITE("pkg-suite", "Suíte de Pacotes", ConsolePluginCategory.PACKAGES),
    ISO_SUITE("iso-suite", "Suíte de Imagens ISO", ConsolePluginCategory.ISO_AND_DISC),
}

data class ConsolePluginDescriptor(
    val id: ConsolePluginId,
    val stableId: String = id.stableId,
    val title: String = id.displayTitle,
    val subtitle: String,
    val version: String = "1.0.0",
    val category: ConsolePluginCategory = id.category,
    val supportedExtensions: Set<String> = emptySet(),
    val capabilities: Set<String> = emptySet(),
)

interface ConsolePlugin {
    val descriptor: ConsolePluginDescriptor
}

sealed class PluginExecutionEvent<out T> {
    data class Progress(
        val stage: String,
        val bytesProcessed: Long,
        val totalBytes: Long,
        val currentItem: String? = null,
    ) : PluginExecutionEvent<Nothing>() {
        companion object {
            fun from(p: TaskProgress): Progress = Progress(
                stage = p.stage.name,
                bytesProcessed = p.bytesProcessed,
                totalBytes = p.totalBytes,
                currentItem = p.currentItem,
            )
        }
    }

    data class Completed<T>(val value: T) : PluginExecutionEvent<T>()
    data class Failed(val error: Throwable) : PluginExecutionEvent<Nothing>()
}

/**
 * Registro central modular para aplicativos hospedeiros descobrirem e consumirem os plugins
 * de forma desacoplada sem depender de UI.
 */
class ConsolePluginRegistry(plugins: List<ConsolePlugin>) {
    private val ordered = plugins.toList()
    private val byIdMap = ordered.associateBy { it.descriptor.id }
    private val byStableIdMap = ordered.associateBy { it.descriptor.stableId }

    init {
        require(byIdMap.size == ordered.size) { "Plugins duplicados detectados no registro" }
    }

    fun all(): List<ConsolePlugin> = ordered

    fun descriptors(): List<ConsolePluginDescriptor> = ordered.map { it.descriptor }

    fun byId(id: ConsolePluginId): ConsolePlugin =
        byIdMap[id] ?: throw NoSuchElementException("Plugin não registrado: ${id.stableId}")

    fun findByStableId(stableId: String): ConsolePlugin? = byStableIdMap[stableId]

    fun byCategory(category: ConsolePluginCategory): List<ConsolePlugin> =
        ordered.filter { it.descriptor.category == category }

    fun findByExtension(extensionOrFileName: String): List<ConsolePlugin> {
        val ext = extensionOrFileName.substringAfterLast('.').lowercase()
        if (ext.isEmpty()) return emptyList()
        return ordered.filter { ext in it.descriptor.supportedExtensions }
    }

    fun findSupportingFile(file: File): List<ConsolePlugin> {
        val nameLower = file.name.lowercase()
        val ext = nameLower.substringAfterLast('.', "")
        val multiSuffix = if (nameLower.endsWith(".iso.0") || nameLower.contains(".iso.")) "iso" else ext
        return ordered.filter { plugin ->
            ext in plugin.descriptor.supportedExtensions || multiSuffix in plugin.descriptor.supportedExtensions
        }
    }

    inline fun <reified T : ConsolePlugin> requirePlugin(): T =
        all().filterIsInstance<T>().firstOrNull()
            ?: throw NoSuchElementException("Plugin do tipo ${T::class.java.simpleName} não registrado")

    companion object {
        fun createDefaultSuite(
            pkgKit: PkgKit = PkgKit(),
            isoKit: IsoKit = IsoKit(),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): ConsolePluginRegistry = ConsolePluginRegistry(
            listOf(
                LicensePlugin(pkgKit, ioDispatcher),
                TitleUpdatePlugin(ioDispatcher),
                MultiArchivePlugin(ioDispatcher),
                ThemeAndMediaPlugin(ioDispatcher),
                TrophyPlugin(ioDispatcher = ioDispatcher),
                ChecksumAndCheatPlugin(ioDispatcher),
                PkgSuitePlugin(pkgKit),
                IsoSuitePlugin(isoKit),
            ),
        )
    }
}

@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
internal suspend fun <T> runCancellablePluginOp(
    ioDispatcher: CoroutineDispatcher,
    onProgress: ((PluginExecutionEvent.Progress) -> Unit)? = null,
    block: (CancellationToken, TaskProgressListener?) -> T,
): T = withContext(ioDispatcher) {
    val token = AtomicCancellationToken()
    val handle = currentCoroutineContext()[Job]?.invokeOnCompletion(
        onCancelling = true,
        invokeImmediately = true,
    ) { cause ->
        if (cause != null) token.cancel()
    }
    val listener = onProgress?.let { cb -> TaskProgressListener { p -> cb(PluginExecutionEvent.Progress.from(p)) } }
    try {
        block(token, listener)
    } catch (e: TaskCancelledException) {
        throw CancellationException(e.message ?: "Operação cancelada").apply { initCause(e) }
    } finally {
        handle?.dispose()
    }
}

internal fun <T> pluginEventFlow(
    ioDispatcher: CoroutineDispatcher,
    block: suspend (onProgress: (PluginExecutionEvent.Progress) -> Unit) -> T,
): Flow<PluginExecutionEvent<T>> = channelFlow {
    try {
        val value = block { progress -> trySend(progress) }
        send(PluginExecutionEvent.Completed(value))
    } catch (e: CancellationException) {
        if (!currentCoroutineContext().isActive) throw e
        send(PluginExecutionEvent.Failed(e))
    } catch (t: Throwable) {
        send(PluginExecutionEvent.Failed(t))
    }
}.buffer(64, BufferOverflow.DROP_OLDEST)

internal fun <T> Flow<PkgKitEvent<T>>.toPluginEvents(): Flow<PluginExecutionEvent<T>> = map { ev ->
    when (ev) {
        is PkgKitEvent.Progress -> PluginExecutionEvent.Progress(
            ev.progress.stage.name,
            ev.progress.bytesProcessed,
            ev.progress.totalBytes,
            ev.progress.currentItem,
        )
        is PkgKitEvent.Completed -> PluginExecutionEvent.Completed(ev.result)
        is PkgKitEvent.Failed -> PluginExecutionEvent.Failed(ev.error)
        is PkgKitEvent.Cancelled -> PluginExecutionEvent.Failed(CancellationException("Operação cancelada"))
    }
}

internal fun <T> Flow<IsoKitEvent<T>>.isoToPluginEvents(): Flow<PluginExecutionEvent<T>> = map { ev ->
    when (ev) {
        is IsoKitEvent.ProgressUpdate -> PluginExecutionEvent.Progress(
            ev.progress.stage.name,
            ev.progress.bytesProcessed,
            ev.progress.totalBytes,
            ev.progress.currentItem,
        )
        is IsoKitEvent.Completed -> PluginExecutionEvent.Completed(ev.result)
        is IsoKitEvent.Failed -> PluginExecutionEvent.Failed(ev.error)
    }
}
