package dev.celldroid.kit.model

data class ValidationResult(
    val isValid: Boolean,
    val errorMessage: String? = null,
)

object ContentIdValidator {
    val contentIdRegex = Regex("""^[A-Z0-9]{6}-[A-Z0-9]{9}_[0-9]{2}-[A-Z0-9_]{16}$""")
    val titleIdRegex = Regex("""^[A-Z0-9]{9}$""")
    val appVerRegex = Regex("""^[0-9]{2}\.[0-9]{2}$""")
    val unsafeFileNameCharRegex = Regex("""[^A-Za-z0-9._-]""")

    /** Lista completa validada automaticamente por RegexIcuCompatibilityTest. */
    val allPatterns: List<Regex> = listOf(
        contentIdRegex,
        titleIdRegex,
        appVerRegex,
        unsafeFileNameCharRegex,
    )

    fun sanitizeFileStem(raw: String, fallback: String = "pacote"): String {
        val clean = raw.trim().replace(unsafeFileNameCharRegex, "_")
        return clean.ifBlank { fallback }
    }

    const val CUSTOM_PATH_DEFAULT_CONTENT_ID = "CUSTOM-INSTALLER_00-0000000000000000"

    fun validateContentId(input: String): ValidationResult {
        val trimmed = input.trim().uppercase()
        if (trimmed.isEmpty()) {
            return ValidationResult(false, "Informe um Content ID de 36 caracteres.")
        }
        if (trimmed.length != 36) {
            return ValidationResult(
                false,
                "O Content ID deve ter exatamente 36 caracteres (atual: ${trimmed.length}).",
            )
        }
        if (!contentIdRegex.matches(trimmed)) {
            return ValidationResult(
                false,
                "Formato esperado: XXYYYY-ZZZZNNNNN_00-PPPPPPPPPPPPPPPP.",
            )
        }
        return ValidationResult(true)
    }

    fun validateTitleId(input: String): ValidationResult {
        val trimmed = input.trim().uppercase()
        if (trimmed.isEmpty()) {
            return ValidationResult(false, "Informe o Title ID (9 caracteres).")
        }
        if (!titleIdRegex.matches(trimmed)) {
            return ValidationResult(false, "Use exatamente 9 letras ou dígitos maiúsculos (ex.: NPUB30373 ou TEST0PAD1).")
        }
        return ValidationResult(true)
    }

    fun validateAppVersion(input: String): ValidationResult {
        val trimmed = input.trim()
        if (!appVerRegex.matches(trimmed)) {
            return ValidationResult(false, "Use o formato XX.YY (ex.: 01.00).")
        }
        return ValidationResult(true)
    }

    fun suggestContentId(
        titleId: String,
        profile: PkgPackProfile,
        regionPrefix: String = "UP0001",
        productSuffix: String = "0000000000000000",
    ): String {
        if (profile == PkgPackProfile.CUSTOM_HDD_PATH) {
            return CUSTOM_PATH_DEFAULT_CONTENT_ID
        }
        val safePrefix = regionPrefix.uppercase().filter { it.isLetterOrDigit() }.padEnd(6, '0').take(6)
        val safeTitle = titleId.uppercase().filter { it.isLetterOrDigit() }.padEnd(9, '0').take(9)
        val safeSuffix = productSuffix.uppercase().filter { it.isLetterOrDigit() || it == '_' }.padEnd(16, '0').take(16)
        return "$safePrefix-${safeTitle}_00-$safeSuffix"
    }
}
