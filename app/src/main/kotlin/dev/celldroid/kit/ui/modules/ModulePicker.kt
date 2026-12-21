package dev.celldroid.kit.ui.modules

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ModulePicker {
    private var pending: CompletableDeferred<String?>? = null
    private var pendingMultiple: CompletableDeferred<List<String>>? = null
    lateinit var launch: (Boolean) -> Unit
    lateinit var launchMultiple: () -> Unit

    fun finish(uri: Uri?) {
        pending?.complete(uri?.toString())
        pending = null
    }

    fun finishMultiple(uris: List<Uri>) {
        pendingMultiple?.complete(uris.map { it.toString() })
        pendingMultiple = null
    }

    suspend fun pick(directory: Boolean): String? = withContext(Dispatchers.Main.immediate) {
        if (pending != null || pendingMultiple != null) return@withContext null
        val reply = CompletableDeferred<String?>()
        pending = reply
        try {
            launch(directory)
        } catch (e: Exception) {
            finish(null)
            throw e
        }
        reply.await()
    }

    suspend fun pickMultiple(): List<String> = withContext(Dispatchers.Main.immediate) {
        if (pending != null || pendingMultiple != null) return@withContext emptyList()
        val reply = CompletableDeferred<List<String>>()
        pendingMultiple = reply
        try {
            launchMultiple()
        } catch (e: Exception) {
            finishMultiple(emptyList())
            throw e
        }
        reply.await()
    }
}

@Composable
internal fun rememberModulePicker(): ModulePicker {
    val picker = remember { ModulePicker() }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), picker::finish)
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), picker::finishMultiple)
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), picker::finish)
    DisposableEffect(picker, file, files, tree) {
        picker.launch = { if (it) tree.launch(null) else file.launch(arrayOf("*/*")) }
        picker.launchMultiple = { files.launch(arrayOf("*/*")) }
        onDispose {
            picker.finish(null)
            picker.finishMultiple(emptyList())
        }
    }
    return picker
}
