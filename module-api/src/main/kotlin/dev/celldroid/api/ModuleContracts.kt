package dev.celldroid.api

import kotlinx.coroutines.flow.StateFlow

/** Ponto de entrada de um módulo; a classe é indicada em [ModuleManifest.entryClass]. */
interface CellModule {
    val id: String
    val apiVersion: Int
    fun createScreen(host: HostServices, launchUri: String? = null): ModuleScreenController
    fun onUnload() {}
}

/** Controlador de uma tela declarativa renderizada pelo host. */
interface ModuleScreenController {
    val state: StateFlow<ModuleScreenSpec>
    fun onAction(actionId: String, payload: Map<String, String> = emptyMap())
    fun onDispose() {}
}
