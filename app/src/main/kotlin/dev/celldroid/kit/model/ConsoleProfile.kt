package dev.celldroid.kit.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/**
 * Perfil de Console salvo pelo usuário (persistido em JSON via DataStore),
 * compatível com o modelo multi-console do wMANdroid.
 */
@Immutable
@Serializable
data class ConsoleProfile(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = DEFAULT_PORT,
    val adminPassword: String = "",
    val isActive: Boolean = false,
) {
    /** URL base sem barra final, ex.: `http://192.168.1.100` ou `http://192.168.1.100:8080`. */
    val baseUrl: String
        get() = if (port == DEFAULT_PORT) "http://$host" else "http://$host:$port"

    companion object {
        const val DEFAULT_PORT = 80
    }
}

/** Chave única de conexão para detectar troca de console, endpoint ou credencial admin. */
fun ConsoleProfile.connectionKey(): String = "$id|$baseUrl|$adminPassword"

fun defaultConsoleNameForHost(
    host: String,
    fallbackName: String = "Meu Console",
): String {
    val lastSegment = host.substringAfterLast('.').trim()
    return if (host.contains('.') && lastSegment.isNotBlank()) {
        "Console ($lastSegment)"
    } else {
        fallbackName
    }
}
