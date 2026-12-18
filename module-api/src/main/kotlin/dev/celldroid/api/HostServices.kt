package dev.celldroid.api

import kotlinx.coroutines.flow.StateFlow

/** Strings localizadas do módulo (carregadas de `i18n/<locale>.json`). */
interface HostStringProvider {
    fun get(key: String, vararg args: Any): String
    fun has(key: String): Boolean
}

/** Primitivas criptográficas oferecidas pelo host (nativas quando disponíveis). */
interface HostCryptoService {
    val isNativeActive: Boolean
    fun sha1(data: ByteArray): ByteArray
    fun sha256(data: ByteArray): ByteArray
    fun aes128Cmac(key16: ByteArray, data: ByteArray): ByteArray
    fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean
}

/** Acesso limitado a arquivos/URIs escolhidos pelo usuário. */
interface HostStorageService {
    val defaultOutputDir: String
    fun resolveDisplayName(uriOrPath: String): String
    fun readBytes(uriOrPath: String, maxBytes: Int = 8 * 1024 * 1024): ByteArray
    fun readText(uriOrPath: String, maxBytes: Int = 2 * 1024 * 1024): String
    fun isWritableDir(path: String): Boolean
}

/** Execução de tarefas longas com progresso exibido pelo host. */
interface HostTaskService {
    val activeTaskSummary: StateFlow<String?>
    suspend fun <T> runProgressTask(
        title: String,
        detail: String,
        block: suspend (onProgress: (Float?, String) -> Unit) -> T,
    ): T
}

/** Utilitários de mídia independentes de plataforma. */
interface HostMediaService {
    fun inspectPngDimensions(bytes: ByteArray): Pair<Int, Int>?
    fun encodeBase64(bytes: ByteArray): String
    fun decodeBase64(encoded: String): ByteArray
}

/** Rede local mediada pelo host (limites de tamanho e concorrência aplicados por ele). */
interface HostNetworkService {
    suspend fun httpGet(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 2 * 1024 * 1024,
    ): Pair<Int, ByteArray>

    fun localLanAddresses(): List<String>
}

/** Preferências isoladas por módulo. */
interface HostPreferencesService {
    fun getString(key: String, defaultValue: String = ""): String
    fun putString(key: String, value: String)
    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean
    fun putBoolean(key: String, value: Boolean)
}

/** Agregador de serviços entregue a cada módulo em [CellModule.createScreen]. */
interface HostServices {
    val localeTag: StateFlow<String>
    val strings: HostStringProvider
    val crypto: HostCryptoService
    val storage: HostStorageService
    val tasks: HostTaskService
    val media: HostMediaService
    val network: HostNetworkService
    val preferences: HostPreferencesService
}
