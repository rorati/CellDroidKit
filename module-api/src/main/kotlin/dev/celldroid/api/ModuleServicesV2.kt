package dev.celldroid.api

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Optional capability of API 2 hosts. API 1 binaries keep their existing interface. */
interface ModuleServicesV2 : HostServices {
    val documents: ModuleDocuments
    /** Returns a PNG suitable for preview/export. width/height are bounded by the host. */
    fun resizePng(bytes: ByteArray, width: Int, height: Int, crop: Boolean): ByteArray
    /** Dispatches the selected local package to the built-in inspector. */
    fun openPackage(path: String)
    /** HTTP response stream is valid only for the duration of consume. */
    suspend fun <T> streamHttp(
        url: String,
        headers: Map<String, String> = emptyMap(),
        consume: suspend (status: Int, headers: Map<String, String>, body: InputStream) -> T,
    ): T
}

data class ModuleDocument(val uri: String, val name: String, val directory: Boolean, val size: Long)

/** Calls except pick run on the caller's IO dispatcher. Never turn a content URI into a File. */
interface ModuleDocuments {
    suspend fun pick(directory: Boolean): String?
    fun list(uri: String): List<ModuleDocument>
    fun open(uri: String): InputStream
    /** Creates a new child only. Do not overwrite existing documents. */
    fun create(parent: String, name: String, directory: Boolean): String
    fun writeNew(uri: String): OutputStream
    fun rename(uri: String, name: String): String
    fun delete(uri: String): Boolean
    /** Copy the selected file into module storage, caller deletes it when finished. */
    fun importFile(uri: String): File
}

/** Each page has its own spec. The host renders all pages in a HorizontalPager. */
interface PagedModuleController : ModuleScreenController {
    val pageTitles: List<String>
    fun page(index: Int): kotlinx.coroutines.flow.StateFlow<ModuleScreenSpec>
    fun onPageSelected(index: Int) {}
}

/** The host owns package generation. Modules never receive signing material. */
fun interface ThemePackageService {
    fun packTheme(source: File, output: File, contentId: String, finalized: Boolean)
}
