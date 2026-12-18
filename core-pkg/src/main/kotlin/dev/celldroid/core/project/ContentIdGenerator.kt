package dev.celldroid.core.project

/**
 * Geração e validação de Content ID (`XX0000-XXXXXXXXX_00-XXXXXXXXXXXXXXXX`, 36 caracteres):
 * prefixo de serviço (6), ID do título (9), código de versão (2 dígitos) e rótulo (16).
 */
object ContentIdGenerator {
    const val LENGTH = 36
    const val DEFAULT_TITLE_ID = "PKGS00001"
    const val DEFAULT_SERVICE_PREFIX = "UP0001"

    private val NOT_ALNUM = Regex("[^A-Z0-9]")
    private val NOT_LABEL = Regex("[^A-Z0-9_]")
    private val NOT_DIGIT = Regex("[^0-9]")

    fun isValid(contentId: String?): Boolean = contentId != null && FolderValidator.isValidContentId(contentId)

    /** ID do título (9 caracteres) de um Content ID válido; `null` caso contrário. */
    fun extractTitleId(contentId: String?): String? = if (isValid(contentId)) contentId!!.substring(7, 16) else null

    /** Normaliza para exatamente 9 caracteres `[A-Z0-9]` (completa com `0`; vazio = [DEFAULT_TITLE_ID]). */
    fun sanitizeTitleId(raw: String): String {
        val clean = NOT_ALNUM.replace(raw.uppercase(), "").take(9)
        return if (clean.isEmpty()) DEFAULT_TITLE_ID else clean.padEnd(9, '0')
    }

    /** Sempre devolve um Content ID válido de 36 caracteres. */
    fun generate(
        titleId: String,
        label: String = "",
        servicePrefix: String = DEFAULT_SERVICE_PREFIX,
        versionCode: String = "00",
    ): String {
        val prefix = NOT_ALNUM.replace(servicePrefix.uppercase(), "").take(6).padEnd(6, '0')
        val version = NOT_DIGIT.replace(versionCode, "").takeLast(2).padStart(2, '0')
        val tail = NOT_LABEL.replace(label.uppercase().replace(' ', '_').replace('-', '_'), "").take(16).padEnd(16, '0')
        val id = "$prefix-${sanitizeTitleId(titleId)}_$version-$tail"
        check(id.length == LENGTH && isValid(id)) { "Content ID gerado inválido: $id" }
        return id
    }
}
