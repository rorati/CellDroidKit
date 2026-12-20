package dev.celldroid.api

/**
 * Versão do contrato binário entre o host CellDroid e os módulos `.cdk`.
 *
 * Incrementar somente quando houver mudança incompatível em [CellModule],
 * [ModuleScreenController], [HostServices] ou no esquema de [ModuleScreenSpec].
 */
const val CELLDROID_MODULE_API_VERSION: Int = 2

object CdkApiContract {
    const val CELLDROID_MODULE_API_VERSION: Int = dev.celldroid.api.CELLDROID_MODULE_API_VERSION
}
