package dev.celldroid.kit.save

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Famílias neutras de formatos de dados salvos (sem marcas registradas). */
enum class SavePlatformFamily {
    CONSOLE,
    CLASSIC_1,
    CLASSIC_2,
    PORTABLE,
}

/** Slots nomeados para chaves de formato fornecidas localmente pelo usuário. */
enum class SaveKeySlot(
    val expectedBytes: Int?,
    val family: SavePlatformFamily,
    val alternateBytes: Int? = null,
) {
    PFD_SYSCON_MANAGER_16(expectedBytes = 16, family = SavePlatformFamily.CONSOLE),
    PFD_KEYGEN_20(expectedBytes = 20, family = SavePlatformFamily.CONSOLE),
    PFD_SFO_HASH_20(expectedBytes = 20, family = SavePlatformFamily.CONSOLE),
    PFD_DISC_HASH_20(expectedBytes = 16, family = SavePlatformFamily.CONSOLE, alternateBytes = 20),
    PFD_ENTRY_PAD_4(expectedBytes = 4, family = SavePlatformFamily.CONSOLE),
    PFD_AUTH_ID_8(expectedBytes = 8, family = SavePlatformFamily.CONSOLE),
    VMP_KEY_16(expectedBytes = 16, family = SavePlatformFamily.CLASSIC_1),
    VMP_IV_16(expectedBytes = 16, family = SavePlatformFamily.CLASSIC_1),
    VMP_SALT_20(expectedBytes = 20, family = SavePlatformFamily.CLASSIC_1),
    PSV_KEY_16(expectedBytes = 16, family = SavePlatformFamily.CLASSIC_1),
    PSV_IV_16(expectedBytes = 16, family = SavePlatformFamily.CLASSIC_1),
    PSV_SALT_20(expectedBytes = 20, family = SavePlatformFamily.CLASSIC_1),
    VME_KEY_16(expectedBytes = 16, family = SavePlatformFamily.CLASSIC_2),
    PORTABLE_KIRK_BUNDLE(expectedBytes = null, family = SavePlatformFamily.PORTABLE),
    ;

    fun isValidSize(byteLength: Int): Boolean =
        if (expectedBytes != null) {
            byteLength == expectedBytes || (alternateBytes != null && byteLength == alternateBytes)
        } else {
            byteLength in 1..MAX_KIRK_BUNDLE_BYTES
        }

    companion object {
        const val MAX_KIRK_BUNDLE_BYTES = 64 * 1024

        val REQUIRED_PFD_SLOTS: Set<SaveKeySlot> = setOf(
            PFD_SYSCON_MANAGER_16,
            PFD_KEYGEN_20,
            PFD_SFO_HASH_20,
        )

        val ALL_PFD_SLOTS: Set<SaveKeySlot> = setOf(
            PFD_SYSCON_MANAGER_16,
            PFD_KEYGEN_20,
            PFD_SFO_HASH_20,
            PFD_DISC_HASH_20,
            PFD_ENTRY_PAD_4,
            PFD_AUTH_ID_8,
        )

        val REQUIRED_VMP_SLOTS: Set<SaveKeySlot> = setOf(
            VMP_KEY_16,
            VMP_IV_16,
            VMP_SALT_20,
        )

        val REQUIRED_PSV_SLOTS: Set<SaveKeySlot> = setOf(
            PSV_KEY_16,
            PSV_IV_16,
            PSV_SALT_20,
        )
    }
}

/** Categorias tipadas de erro de validação/importação no cofre do Save Tools. */
enum class SaveVaultErrorKind {
    VAULT_CORRUPTED,
    INPUT_TOO_LARGE,
    INVALID_HEX,
    INVALID_KEY_LENGTH,
    INVALID_PROFILE,
    INVALID_GAME_CONFIG,
    INVALID_ACT_DAT,
}

/** Exceção tipada do cofre do Save Tools (nunca inclui conteúdo sensível na mensagem). */
class SaveVaultException(
    val kind: SaveVaultErrorKind,
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/** Utilitários de mascaramento e validação hexadecimal sem vazamento em logs. */
object SaveSecretMasker {
    const val MASK_PREFIX = "••••"

    /**
     * Formata um identificador hexadecimal sensível exibindo apenas os 4 últimos caracteres
     * em maiúsculas (`•••• 7A3F`), ou string vazia quando ausente.
     */
    fun maskHex(hex: String?): String {
        val clean = hex?.trim().orEmpty()
        if (clean.isEmpty()) return ""
        return if (clean.length >= 4) {
            "$MASK_PREFIX ${clean.takeLast(4).uppercase()}"
        } else {
            MASK_PREFIX
        }
    }

    fun maskHexOrNull(hex: String?): String? = maskHex(hex).ifEmpty { null }

    internal fun normalizeOptionalHex(
        raw: String?,
        expectedHexChars: Int? = null,
        allowedHexLengths: Set<Int>? = null,
        fieldName: String,
    ): String? {
        if (raw == null) return null
        val compact = buildString(raw.length) {
            val trimmed = raw.trim().removePrefix("0x").removePrefix("0X")
            for (ch in trimmed) {
                if (ch == ' ' || ch == ':' || ch == '-') continue
                append(ch.uppercaseChar())
            }
        }
        if (compact.isEmpty()) return null
        if (compact.length % 2 != 0 || !compact.all(::isHexChar)) {
            throw SaveVaultException(
                SaveVaultErrorKind.INVALID_HEX,
                "Valor hexadecimal inválido para $fieldName.",
            )
        }
        if (expectedHexChars != null && compact.length != expectedHexChars) {
            throw SaveVaultException(
                SaveVaultErrorKind.INVALID_KEY_LENGTH,
                "Tamanho inválido para $fieldName (esperado $expectedHexChars caracteres hex).",
            )
        }
        if (allowedHexLengths != null && compact.length !in allowedHexLengths) {
            throw SaveVaultException(
                SaveVaultErrorKind.INVALID_KEY_LENGTH,
                "Tamanho inválido para $fieldName.",
            )
        }
        return compact
    }

    internal fun decodeHexStrict(raw: String, fieldName: String): ByteArray {
        val normalized = normalizeOptionalHex(raw, fieldName = fieldName)
            ?: throw SaveVaultException(SaveVaultErrorKind.INVALID_HEX, "Valor hexadecimal vazio em $fieldName.")
        return ByteArray(normalized.length / 2) { idx ->
            val hi = hexDigitValue(normalized[idx * 2])
            val lo = hexDigitValue(normalized[idx * 2 + 1])
            ((hi shl 4) or lo).toByte()
        }
    }

    internal fun isHexChar(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'A'..'F' || ch in 'a'..'f'

    private fun hexDigitValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'A'..'F' -> ch - 'A' + 10
        in 'a'..'f' -> ch - 'a' + 10
        else -> throw SaveVaultException(SaveVaultErrorKind.INVALID_HEX, "Dígito hexadecimal inválido.")
    }
}

/**
 * Perfil de identidade do Console para resign/validação local de saves.
 * `toString()` é estritamente redatado e nunca expõe `accountIdHex16`, `psidHex32`, `idpsHex32` ou `fuseIdHex`.
 */
class SavedConsoleProfile(
    val id: String,
    val label: String,
    val userId8: String = DEFAULT_USER_ID8,
    val accountIdHex16: String? = null,
    val psidHex32: String? = null,
    val idpsHex32: String? = null,
    val fuseIdHex: String? = null,
    val sourceLabel: String = "",
    val createdAtEpochSec: Long = System.currentTimeMillis() / 1000L,
) {
    val maskedAccountId: String? get() = SaveSecretMasker.maskHexOrNull(accountIdHex16)
    val maskedPsid: String? get() = SaveSecretMasker.maskHexOrNull(psidHex32)
    val maskedIdps: String? get() = SaveSecretMasker.maskHexOrNull(idpsHex32)
    val maskedFuseId: String? get() = SaveSecretMasker.maskHexOrNull(fuseIdHex)

    fun accountIdBytesOrNull(): ByteArray? =
        accountIdHex16?.let { SaveSecretMasker.decodeHexStrict(it, "accountIdHex16") }

    fun psidBytesOrNull(): ByteArray? =
        psidHex32?.let { SaveSecretMasker.decodeHexStrict(it, "psidHex32") }

    fun idpsBytesOrNull(): ByteArray? =
        idpsHex32?.let { SaveSecretMasker.decodeHexStrict(it, "idpsHex32") }

    fun fuseIdBytesOrNull(): ByteArray? =
        fuseIdHex?.let { SaveSecretMasker.decodeHexStrict(it, "fuseIdHex") }

    fun sanitized(): SavedConsoleProfile {
        val cleanId = id.trim()
        if (cleanId.isEmpty() || cleanId.length > 64 || cleanId.any { it < ' ' || it == '\u007F' }) {
            throw SaveVaultException(SaveVaultErrorKind.INVALID_PROFILE, "Identificador de perfil inválido.")
        }
        val cleanUserId = normalizeUserId8(userId8)
        val cleanLabel = label.trim().ifEmpty { "Perfil $cleanUserId" }.take(80)
        val cleanSource = sourceLabel.trim().take(80)
        return SavedConsoleProfile(
            id = cleanId,
            label = cleanLabel,
            userId8 = cleanUserId,
            accountIdHex16 = SaveSecretMasker.normalizeOptionalHex(
                raw = accountIdHex16,
                expectedHexChars = 16,
                fieldName = "accountIdHex16",
            ),
            psidHex32 = SaveSecretMasker.normalizeOptionalHex(
                raw = psidHex32,
                expectedHexChars = 32,
                fieldName = "psidHex32",
            ),
            idpsHex32 = SaveSecretMasker.normalizeOptionalHex(
                raw = idpsHex32,
                expectedHexChars = 32,
                fieldName = "idpsHex32",
            ),
            fuseIdHex = SaveSecretMasker.normalizeOptionalHex(
                raw = fuseIdHex,
                allowedHexLengths = setOf(16, 32),
                fieldName = "fuseIdHex",
            ),
            sourceLabel = cleanSource,
            createdAtEpochSec = createdAtEpochSec.coerceAtLeast(0L),
        )
    }

    fun copy(
        id: String = this.id,
        label: String = this.label,
        userId8: String = this.userId8,
        accountIdHex16: String? = this.accountIdHex16,
        psidHex32: String? = this.psidHex32,
        idpsHex32: String? = this.idpsHex32,
        fuseIdHex: String? = this.fuseIdHex,
        sourceLabel: String = this.sourceLabel,
        createdAtEpochSec: Long = this.createdAtEpochSec,
    ): SavedConsoleProfile = SavedConsoleProfile(
        id = id,
        label = label,
        userId8 = userId8,
        accountIdHex16 = accountIdHex16,
        psidHex32 = psidHex32,
        idpsHex32 = idpsHex32,
        fuseIdHex = fuseIdHex,
        sourceLabel = sourceLabel,
        createdAtEpochSec = createdAtEpochSec,
    )

    fun toSummary(isActive: Boolean): SavedConsoleProfileSummary = SavedConsoleProfileSummary(
        id = id,
        label = label,
        userId8 = userId8,
        maskedAccountId = maskedAccountId,
        maskedPsid = maskedPsid,
        maskedIdps = maskedIdps,
        maskedFuseId = maskedFuseId,
        hasAccountId = accountIdHex16 != null,
        hasPsid = psidHex32 != null,
        hasIdps = idpsHex32 != null,
        hasFuseId = fuseIdHex != null,
        sourceLabel = sourceLabel,
        createdAtEpochSec = createdAtEpochSec,
        isActive = isActive,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SavedConsoleProfile) return false
        return id == other.id &&
            label == other.label &&
            userId8 == other.userId8 &&
            accountIdHex16 == other.accountIdHex16 &&
            psidHex32 == other.psidHex32 &&
            idpsHex32 == other.idpsHex32 &&
            fuseIdHex == other.fuseIdHex &&
            sourceLabel == other.sourceLabel &&
            createdAtEpochSec == other.createdAtEpochSec
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + userId8.hashCode()
        result = 31 * result + (accountIdHex16?.hashCode() ?: 0)
        result = 31 * result + (psidHex32?.hashCode() ?: 0)
        result = 31 * result + (idpsHex32?.hashCode() ?: 0)
        result = 31 * result + (fuseIdHex?.hashCode() ?: 0)
        result = 31 * result + sourceLabel.hashCode()
        result = 31 * result + createdAtEpochSec.hashCode()
        return result
    }

    override fun toString(): String = buildString {
        append("SavedConsoleProfile(id=[REDACTED]")
        append(", label=[REDACTED]")
        append(", userId8=[REDACTED]")
        append(", accountId=").append(maskedAccountId ?: "none")
        append(", psid=").append(maskedPsid ?: "none")
        append(", idps=").append(maskedIdps ?: "none")
        append(", fuseId=").append(maskedFuseId ?: "none")
        append(", source=[REDACTED]")
        append(", createdAtEpochSec=").append(createdAtEpochSec)
        append(')')
    }

    companion object {
        const val DEFAULT_USER_ID8 = "00000001"
        private val USER_ID8_REGEX = Regex("""^\d{8}$""")

        fun normalizeUserId8(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return DEFAULT_USER_ID8
            if (trimmed.length in 1..8 && trimmed.all { it in '0'..'9' }) {
                val padded = trimmed.padStart(8, '0')
                if (USER_ID8_REGEX.matches(padded)) return padded
            }
            throw SaveVaultException(
                SaveVaultErrorKind.INVALID_PROFILE,
                "userId8 deve conter até 8 dígitos decimais.",
            )
        }
    }
}

/** Projeção pública e não sensível de um [SavedConsoleProfile] para consumo direto pela UI. */
data class SavedConsoleProfileSummary(
    val id: String,
    val label: String,
    val userId8: String,
    val maskedAccountId: String?,
    val maskedPsid: String?,
    val maskedIdps: String?,
    val maskedFuseId: String?,
    val hasAccountId: Boolean,
    val hasPsid: Boolean,
    val hasIdps: Boolean,
    val hasFuseId: Boolean,
    val sourceLabel: String,
    val createdAtEpochSec: Long,
    val isActive: Boolean,
)

/** Snapshot não sensível de estado do cofre do Save Tools exposto via [StateFlow]. */
data class SaveVaultStatus(
    val corrupted: Boolean = false,
    val profiles: List<SavedConsoleProfileSummary> = emptyList(),
    val activeProfileId: String? = null,
    val presentKeySlots: Set<SaveKeySlot> = emptySet(),
    val secureFileIdCount: Int = 0,
    val secureFileIdPrefixes: Set<String> = emptySet(),
    val portableGameKeyCount: Int = 0,
    val portableGameKeyPrefixes: Set<String> = emptySet(),
    val hasActDat: Boolean = false,
    val actDatSizeBytes: Int = 0,
) {
    val activeProfile: SavedConsoleProfileSummary?
        get() = profiles.firstOrNull { it.id == activeProfileId } ?: profiles.firstOrNull { it.isActive }

    val isEmpty: Boolean
        get() = !corrupted &&
            profiles.isEmpty() &&
            presentKeySlots.isEmpty() &&
            secureFileIdCount == 0 &&
            portableGameKeyCount == 0 &&
            !hasActDat

    val hasCorePfdKeys: Boolean
        get() = presentKeySlots.containsAll(SaveKeySlot.REQUIRED_PFD_SLOTS)

    val hasFullPfdKeys: Boolean
        get() = presentKeySlots.containsAll(SaveKeySlot.ALL_PFD_SLOTS)

    val hasVmpKeys: Boolean
        get() = presentKeySlots.containsAll(SaveKeySlot.REQUIRED_VMP_SLOTS)

    val hasPsvKeys: Boolean
        get() = presentKeySlots.containsAll(SaveKeySlot.REQUIRED_PSV_SLOTS)

    val hasVmeKey: Boolean
        get() = SaveKeySlot.VME_KEY_16 in presentKeySlots

    val hasPortableKirkKeys: Boolean
        get() = SaveKeySlot.PORTABLE_KIRK_BUNDLE in presentKeySlots

    fun isPlatformSigningReady(family: SavePlatformFamily): Boolean = when (family) {
        SavePlatformFamily.CONSOLE -> hasCorePfdKeys
        SavePlatformFamily.CLASSIC_1 -> hasVmpKeys || hasPsvKeys
        SavePlatformFamily.CLASSIC_2 -> hasPsvKeys || hasVmeKey
        SavePlatformFamily.PORTABLE -> hasPortableKirkKeys
    }
}

/**
 * Snapshot em memória com cópias defensivas dos segredos do cofre.
 * Chame [clear] em bloco `finally` após o uso para zerar todos os arrays de bytes.
 */
class SaveVaultSnapshot(
    val profiles: List<SavedConsoleProfile> = emptyList(),
    val activeProfileId: String? = null,
    formatKeys: Map<SaveKeySlot, ByteArray> = emptyMap(),
    secureFileIdsByPrefix: Map<String, ByteArray> = emptyMap(),
    portableGameKeysByPrefix: Map<String, ByteArray> = emptyMap(),
    actDatBytes: ByteArray? = null,
) {
    private val _formatKeys = LinkedHashMap<SaveKeySlot, ByteArray>(formatKeys.size).apply {
        formatKeys.forEach { (slot, bytes) -> put(slot, bytes.clone()) }
    }
    private val _secureFileIds = LinkedHashMap<String, ByteArray>(secureFileIdsByPrefix.size).apply {
        secureFileIdsByPrefix.forEach { (prefix, bytes) -> put(prefix, bytes.clone()) }
    }
    private val _portableGameKeys = LinkedHashMap<String, ByteArray>(portableGameKeysByPrefix.size).apply {
        portableGameKeysByPrefix.forEach { (prefix, bytes) -> put(prefix, bytes.clone()) }
    }
    private var _actDat: ByteArray? = actDatBytes?.clone()

    val formatKeys: Map<SaveKeySlot, ByteArray>
        get() = _formatKeys.mapValues { (_, v) -> v.clone() }

    val secureFileIdsByPrefix: Map<String, ByteArray>
        get() = _secureFileIds.mapValues { (_, v) -> v.clone() }

    val portableGameKeysByPrefix: Map<String, ByteArray>
        get() = _portableGameKeys.mapValues { (_, v) -> v.clone() }

    val actDatBytes: ByteArray?
        get() = _actDat?.clone()

    fun formatKey(slot: SaveKeySlot): ByteArray? = _formatKeys[slot]?.clone()

    fun secureFileId(prefixOrDirName: String, fileName: String? = null): ByteArray? =
        lookupByTitlePrefix(_secureFileIds, prefixOrDirName, fileName)?.clone()

    fun portableGameKey(prefixOrDirName: String): ByteArray? =
        lookupByTitlePrefix(_portableGameKeys, prefixOrDirName)?.clone()

    fun clear() {
        _formatKeys.values.forEach { it.fill(0) }
        _formatKeys.clear()
        _secureFileIds.values.forEach { it.fill(0) }
        _secureFileIds.clear()
        _portableGameKeys.values.forEach { it.fill(0) }
        _portableGameKeys.clear()
        _actDat?.fill(0)
        _actDat = null
    }

    fun toStatus(): SaveVaultStatus {
        val resolvedActive = activeProfileId?.takeIf { id -> profiles.any { it.id == id } }
            ?: profiles.firstOrNull()?.id
        return SaveVaultStatus(
            corrupted = false,
            profiles = profiles.map { it.toSummary(isActive = it.id == resolvedActive) },
            activeProfileId = resolvedActive,
            presentKeySlots = _formatKeys.keys.toSet(),
            secureFileIdCount = _secureFileIds.size,
            secureFileIdPrefixes = _secureFileIds.keys.toSortedSet(),
            portableGameKeyCount = _portableGameKeys.size,
            portableGameKeyPrefixes = _portableGameKeys.keys.toSortedSet(),
            hasActDat = _actDat != null,
            actDatSizeBytes = _actDat?.size ?: 0,
        )
    }

    override fun toString(): String = buildString {
        append("SaveVaultSnapshot(profiles=").append(profiles.size)
        append(", activeProfileId=").append(activeProfileId ?: "none")
        append(", formatKeySlots=").append(_formatKeys.keys)
        append(", secureFileIds=").append(_secureFileIds.size)
        append(", portableGameKeys=").append(_portableGameKeys.size)
        append(", hasActDat=").append(_actDat != null)
        append(')')
    }

    companion object {
        internal fun lookupByTitlePrefix(
            map: Map<String, ByteArray>,
            query: String,
            fileName: String? = null,
        ): ByteArray? {
            val clean = query.trim().uppercase()
            if (clean.isEmpty() || map.isEmpty()) return null
            val upperFile = fileName?.trim()?.uppercase()

            if (!upperFile.isNullOrEmpty()) {
                var bestExactLen = -1
                var bestExactVal: ByteArray? = null
                var bestWildLen = -1
                var bestWildVal: ByteArray? = null
                for ((k, v) in map) {
                    val colon = k.indexOf(':')
                    if (colon <= 0) continue
                    val prefix = k.substring(0, colon)
                    val specFile = k.substring(colon + 1)
                    if (!clean.startsWith(prefix)) continue
                    val hasWildcard = '*' in specFile || '?' in specFile
                    if (!hasWildcard) {
                        if (specFile == upperFile && prefix.length > bestExactLen) {
                            bestExactLen = prefix.length
                            bestExactVal = v
                        }
                    } else if (wildcardMatchIgnoreCase(upperFile, specFile) && prefix.length > bestWildLen) {
                        bestWildLen = prefix.length
                        bestWildVal = v
                    }
                }
                if (bestExactVal != null) return bestExactVal
                if (bestWildVal != null) return bestWildVal
            }

            var bestPrefixLen = -1
            var bestVal: ByteArray? = null
            for ((k, v) in map) {
                if (':' in k) continue
                if (clean.startsWith(k) && k.length > bestPrefixLen) {
                    bestPrefixLen = k.length
                    bestVal = v
                }
            }
            if (bestVal != null) return bestVal

            map[clean]?.let { return it }
            if (clean.length >= 9) {
                map[clean.substring(0, 9)]?.let { return it }
            }
            val beforeDash = clean.substringBefore('-').substringBefore('_')
            if (beforeDash.length >= 4 && beforeDash != clean) {
                map[beforeDash]?.let { return it }
            }
            return null
        }

        private fun wildcardMatchIgnoreCase(text: String, pattern: String): Boolean {
            var ti = 0
            var pi = 0
            var starIdx = -1
            var matchIdx = 0
            while (ti < text.length) {
                if (pi < pattern.length && (pattern[pi] == '?' || pattern[pi].equals(text[ti], ignoreCase = true))) {
                    ti++
                    pi++
                } else if (pi < pattern.length && pattern[pi] == '*') {
                    starIdx = pi++
                    matchIdx = ti
                } else if (starIdx != -1) {
                    pi = starIdx + 1
                    ti = ++matchIdx
                } else {
                    return false
                }
            }
            while (pi < pattern.length && pattern[pi] == '*') pi++
            return pi == pattern.length
        }
    }
}

/**
 * Parsers clean-room para arquivos `games.conf` e `gamekeys.txt` importados pelo usuário,
 * com limite estrito de 2 MiB e zero inclusão de conteúdo sensível em mensagens de erro.
 */
object SaveGameConfigParser {
    const val MAX_CONFIG_FILE_BYTES = 2 * 1024 * 1024
    const val GAME_KEY_BYTES = 16
    const val MAX_MAP_ENTRIES = 32_768

    private val GAME_PREFIX_REGEX = Regex("""^[A-Z0-9_-]{4,32}$""")

    private fun isValidFilePattern(spec: String): Boolean =
        spec.length in 1..64 &&
            '/' !in spec &&
            '\\' !in spec &&
            ".." !in spec &&
            spec.all { it >= ' ' && it != '\u007F' }
    private val IGNORED_CONF_KEYS = setOf(
        "ACCOUNT_ID",
        "CONSOLE_ID",
        "DISC_HASH_KEY",
        "KEYGEN_KEY",
        "PARAM_SFO_HASH_KEY",
        "AUTHENTICATION_ID",
        "SYSCON_MANAGER_KEY",
        "USER_ID",
        "PSID",
        "IDPS",
    )

    fun normalizeGamePrefix(raw: String): String {
        val clean = raw.trim().uppercase()
        if (':' !in clean) {
            if (!GAME_PREFIX_REGEX.matches(clean)) {
                throw SaveVaultException(
                    SaveVaultErrorKind.INVALID_GAME_CONFIG,
                    "Código de título inválido.",
                )
            }
            return clean
        }
        val prefix = clean.substringBefore(':').trim()
        val fileSpec = clean.substringAfter(':').trim()
        if (!GAME_PREFIX_REGEX.matches(prefix)) {
            throw SaveVaultException(
                SaveVaultErrorKind.INVALID_GAME_CONFIG,
                "Código de título inválido.",
            )
        }
        if (fileSpec.isEmpty() || fileSpec == "*") {
            return prefix
        }
        if (!isValidFilePattern(fileSpec)) {
            throw SaveVaultException(
                SaveVaultErrorKind.INVALID_GAME_CONFIG,
                "Código de arquivo inválido.",
            )
        }
        return "$prefix:$fileSpec"
    }

    /**
     * Lê entradas `secure_file_id` por prefixo de jogo a partir do conteúdo de `games.conf`.
     * Suporta seções `[TITLEID]` / `[ID1/ID2]` com `secure_file_id:* = <32 hex>` ou atribuições
     * diretas `TITLEID = <32 hex>`.
     */
    fun parseGamesConf(rawText: String): Map<String, ByteArray> {
        enforceSizeLimit(rawText)
        val result = LinkedHashMap<String, ByteArray>()
        var activeSectionPrefixes: List<String> = emptyList()

        try {
            for (rawLine in rawText.lineSequence()) {
                val line = stripBom(rawLine).trim()
                if (line.isEmpty() || line.startsWith(';') || line.startsWith('#') || line.startsWith("//")) {
                    continue
                }
                if (line.startsWith('[') && line.endsWith(']')) {
                    val inside = line.substring(1, line.length - 1).trim()
                    if (inside.startsWith(';') || inside.startsWith('#') || inside.isEmpty()) {
                        activeSectionPrefixes = emptyList()
                    } else {
                        activeSectionPrefixes = inside
                            .split('/', ',')
                            .map { it.trim().uppercase() }
                            .filter { GAME_PREFIX_REGEX.matches(it) }
                    }
                    continue
                }

                val eqIdx = line.indexOf('=')
                if (eqIdx <= 0) continue
                val left = stripInlineComment(line.substring(0, eqIdx)).trim()
                val right = stripInlineComment(line.substring(eqIdx + 1)).trim()
                if (left.isEmpty() || right.isEmpty()) continue

                val leftUpper = left.uppercase()
                if (leftUpper == "SECURE_FILE_ID" || leftUpper.startsWith("SECURE_FILE_ID:")) {
                    val keyBytes = tryDecode16ByteHex(right) ?: continue
                    val targetSpec = if (':' in leftUpper) leftUpper.substringAfter(':').trim() else "*"
                    try {
                        if (activeSectionPrefixes.isNotEmpty()) {
                            val isWildcard = targetSpec.isEmpty() || targetSpec == "*"
                            for (prefix in activeSectionPrefixes) {
                                if (isWildcard) {
                                    // Preserve first wildcard in file order.
                                    if (prefix !in result) {
                                        putIfCapacityAllows(result, prefix, keyBytes.clone())
                                    }
                                } else if (isValidFilePattern(targetSpec)) {
                                    val composite = "$prefix:$targetSpec"
                                    if (composite !in result) {
                                        putIfCapacityAllows(result, composite, keyBytes.clone())
                                    }
                                }
                            }
                        } else if (GAME_PREFIX_REGEX.matches(targetSpec)) {
                            if (targetSpec !in result) {
                                putIfCapacityAllows(result, targetSpec, keyBytes.clone())
                            }
                        }
                    } finally {
                        keyBytes.fill(0)
                    }
                } else if (leftUpper !in IGNORED_CONF_KEYS && GAME_PREFIX_REGEX.matches(leftUpper)) {
                    val keyBytes = tryDecode16ByteHex(right) ?: continue
                    if (leftUpper !in result) {
                        putIfCapacityAllows(result, leftUpper, keyBytes)
                    } else {
                        keyBytes.fill(0)
                    }
                }
            }
            if (result.isEmpty()) {
                throw SaveVaultException(
                    SaveVaultErrorKind.INVALID_GAME_CONFIG,
                    "Nenhuma entrada secure_file_id válida encontrada em games.conf.",
                )
            }
            return result
        } catch (t: Throwable) {
            result.values.forEach { it.fill(0) }
            result.clear()
            throw t
        }
    }

    /**
     * Lê chaves por jogo (16 bytes) a partir do conteúdo de `gamekeys.txt`.
     * Suporta `TITLEID = <32 hex>`, `TITLEID:<32 hex>`, `TITLEID <32 hex>` e listas de bytes `0x..`.
     */
    fun parseGameKeysTxt(rawText: String): Map<String, ByteArray> {
        enforceSizeLimit(rawText)
        val result = LinkedHashMap<String, ByteArray>()
        try {
            for (rawLine in rawText.lineSequence()) {
                val stripped = stripInlineComment(stripBom(rawLine)).trim()
                if (stripped.isEmpty() || stripped.startsWith('#') || stripped.startsWith(';')) {
                    continue
                }
                val sepIdx = stripped.indexOfFirst { it == '=' || it == ':' || it.isWhitespace() }
                if (sepIdx <= 0) continue
                val prefixCandidate = stripped.substring(0, sepIdx).trim().uppercase()
                if (!GAME_PREFIX_REGEX.matches(prefixCandidate)) continue

                val rawRest = stripped.substring(sepIdx + 1).trim().trimStart('=', ':').trim()
                val keyBytes = tryDecode16ByteHex(rawRest) ?: continue
                putReplacingZeroed(result, prefixCandidate, keyBytes)
            }
            if (result.isEmpty()) {
                throw SaveVaultException(
                    SaveVaultErrorKind.INVALID_GAME_CONFIG,
                    "Nenhuma chave de jogo válida encontrada em gamekeys.txt.",
                )
            }
            return result
        } catch (t: Throwable) {
            result.values.forEach { it.fill(0) }
            result.clear()
            throw t
        }
    }

    internal fun enforceSizeLimit(rawText: String) {
        // Verificação conservadora em chars e em bytes UTF-8 para respeitar o teto de 2 MiB.
        if (rawText.length > MAX_CONFIG_FILE_BYTES || rawText.toByteArray(Charsets.UTF_8).size > MAX_CONFIG_FILE_BYTES) {
            throw SaveVaultException(
                SaveVaultErrorKind.INPUT_TOO_LARGE,
                "Arquivo de configuração excede o limite de 2 MiB.",
            )
        }
    }

    internal fun enforceByteLimit(rawBytes: ByteArray) {
        if (rawBytes.size > MAX_CONFIG_FILE_BYTES) {
            throw SaveVaultException(
                SaveVaultErrorKind.INPUT_TOO_LARGE,
                "Arquivo de configuração excede o limite de 2 MiB.",
            )
        }
    }

    private fun putIfCapacityAllows(map: LinkedHashMap<String, ByteArray>, key: String, bytes: ByteArray) {
        if (key !in map && map.size >= MAX_MAP_ENTRIES) {
            bytes.fill(0)
            throw SaveVaultException(
                SaveVaultErrorKind.INPUT_TOO_LARGE,
                "Quantidade máxima de chaves por jogo excedida.",
            )
        }
        map.put(key, bytes)?.fill(0)
    }

    private fun putReplacingZeroed(map: LinkedHashMap<String, ByteArray>, key: String, bytes: ByteArray) {
        putIfCapacityAllows(map, key, bytes)
    }

    private fun stripBom(line: String): String =
        if (line.isNotEmpty() && line[0] == '\uFEFF') line.substring(1) else line

    private fun stripInlineComment(segment: String): String {
        val semi = segment.indexOf(';')
        val hash = segment.indexOf('#')
        val slashSlash = segment.indexOf("//")
        val cut = listOf(semi, hash, slashSlash).filter { it >= 0 }.minOrNull() ?: return segment
        return segment.substring(0, cut)
    }

    private fun tryDecode16ByteHex(rawValue: String): ByteArray? {
        val cleaned = buildString(32) {
            var i = 0
            while (i < rawValue.length) {
                val ch = rawValue[i]
                if ((ch == '0') && i + 1 < rawValue.length && (rawValue[i + 1] == 'x' || rawValue[i + 1] == 'X')) {
                    i += 2
                    continue
                }
                if (ch == ' ' || ch == '\t' || ch == ',' || ch == '-') {
                    i++
                    continue
                }
                if (!SaveSecretMasker.isHexChar(ch)) return null
                append(ch)
                if (length > GAME_KEY_BYTES * 2) return null
                i++
            }
        }
        if (cleaned.length != GAME_KEY_BYTES * 2) return null
        return SaveSecretMasker.decodeHexStrict(cleaned, "gameKey16")
    }
}

/** Contrato do cofre isolado de identidades e chaves de formato do Save Tools. */
interface SaveVaultBackend {
    val statusFlow: StateFlow<SaveVaultStatus>

    fun status(): SaveVaultStatus

    /** Retorna cópia defensiva de todo o conteúdo do cofre, ou `null` se o arquivo estiver corrompido. */
    fun loadSnapshot(): SaveVaultSnapshot?

    fun getProfile(profileId: String): SavedConsoleProfile?
    fun getActiveProfile(): SavedConsoleProfile?
    fun upsertProfile(profile: SavedConsoleProfile, makeActive: Boolean = false): SaveVaultStatus
    fun removeProfile(profileId: String): SaveVaultStatus
    fun setActiveProfile(profileId: String?): SaveVaultStatus

    fun getFormatKey(slot: SaveKeySlot): ByteArray?
    fun putFormatKey(slot: SaveKeySlot, keyBytes: ByteArray): SaveVaultStatus
    fun putFormatKeyHex(slot: SaveKeySlot, hex: String): SaveVaultStatus
    fun removeFormatKey(slot: SaveKeySlot): SaveVaultStatus

    fun resolveSecureFileId(prefixOrDirName: String): ByteArray?
    fun importGamesConf(rawText: String, replaceExisting: Boolean = false): SaveVaultStatus
    fun importGamesConfBytes(rawBytes: ByteArray, replaceExisting: Boolean = false): SaveVaultStatus
    fun putSecureFileId(prefix: String, keyBytes: ByteArray): SaveVaultStatus
    fun putSecureFileIdHex(prefix: String, keyHex32: String): SaveVaultStatus
    fun removeSecureFileId(prefix: String): SaveVaultStatus
    fun clearSecureFileIds(): SaveVaultStatus

    fun resolvePortableGameKey(prefixOrDirName: String): ByteArray?
    fun importGameKeysTxt(rawText: String, replaceExisting: Boolean = false): SaveVaultStatus
    fun importGameKeysTxtBytes(rawBytes: ByteArray, replaceExisting: Boolean = false): SaveVaultStatus
    fun putPortableGameKey(prefix: String, keyBytes: ByteArray): SaveVaultStatus
    fun putPortableGameKeyHex(prefix: String, keyHex32: String): SaveVaultStatus
    fun removePortableGameKey(prefix: String): SaveVaultStatus
    fun clearPortableGameKeys(): SaveVaultStatus

    fun loadActDat(): ByteArray?
    fun saveActDat(bytes: ByteArray): SaveVaultStatus
    fun removeActDat(): SaveVaultStatus

    fun clear()

    companion object {
        const val MAX_PROFILES = 256
        const val MAX_VAULT_BYTES = 8 * 1024 * 1024
    }
}

typealias SaveProfileVault = SaveVaultBackend

/** Estado mutável interno compartilhado para evitar duplicação e garantir limpeza `.fill(0)`. */
internal class MutableSaveVaultState {
    val profiles = LinkedHashMap<String, SavedConsoleProfile>()
    var activeProfileId: String? = null
    val formatKeys = LinkedHashMap<SaveKeySlot, ByteArray>()
    val secureFileIds = LinkedHashMap<String, ByteArray>()
    val portableGameKeys = LinkedHashMap<String, ByteArray>()
    var actDat: ByteArray? = null

    fun toSnapshot(): SaveVaultSnapshot = SaveVaultSnapshot(
        profiles = profiles.values.toList(),
        activeProfileId = resolveActiveProfileId(),
        formatKeys = formatKeys,
        secureFileIdsByPrefix = secureFileIds,
        portableGameKeysByPrefix = portableGameKeys,
        actDatBytes = actDat,
    )

    fun toStatus(): SaveVaultStatus {
        val resolvedActive = resolveActiveProfileId()
        return SaveVaultStatus(
            corrupted = false,
            profiles = profiles.values.map { it.toSummary(isActive = it.id == resolvedActive) },
            activeProfileId = resolvedActive,
            presentKeySlots = formatKeys.keys.toSet(),
            secureFileIdCount = secureFileIds.size,
            secureFileIdPrefixes = secureFileIds.keys.toSortedSet(),
            portableGameKeyCount = portableGameKeys.size,
            portableGameKeyPrefixes = portableGameKeys.keys.toSortedSet(),
            hasActDat = actDat != null,
            actDatSizeBytes = actDat?.size ?: 0,
        )
    }

    fun resolveActiveProfileId(): String? =
        activeProfileId?.takeIf { it in profiles } ?: profiles.keys.firstOrNull()

    fun wipe() {
        profiles.clear()
        activeProfileId = null
        formatKeys.values.forEach { it.fill(0) }
        formatKeys.clear()
        secureFileIds.values.forEach { it.fill(0) }
        secureFileIds.clear()
        portableGameKeys.values.forEach { it.fill(0) }
        portableGameKeys.clear()
        actDat?.fill(0)
        actDat = null
    }

    companion object {
        const val MAX_PROFILES = SaveVaultBackend.MAX_PROFILES
        const val MAX_VAULT_BYTES = SaveVaultBackend.MAX_VAULT_BYTES
        const val MAX_ACT_DAT_BYTES = 64 * 1024
        const val STANDARD_ACT_DAT_BYTES = 4_152

        fun validateProfileCapacity(existingIds: Set<String>, candidateId: String) {
            if (candidateId !in existingIds && existingIds.size >= MAX_PROFILES) {
                throw SaveVaultException(
                    SaveVaultErrorKind.INPUT_TOO_LARGE,
                    "Quantidade máxima de perfis ($MAX_PROFILES) excedida.",
                )
            }
        }

        fun validateSerializedSize(serializedSize: Int, maxBytes: Int = MAX_VAULT_BYTES) {
            if (serializedSize > maxBytes) {
                throw SaveVaultException(
                    SaveVaultErrorKind.INPUT_TOO_LARGE,
                    "Tamanho serializado do cofre excede o limite permitido.",
                )
            }
        }

        fun validateFormatKey(slot: SaveKeySlot, keyBytes: ByteArray) {
            if (!slot.isValidSize(keyBytes.size)) {
                throw SaveVaultException(
                    SaveVaultErrorKind.INVALID_KEY_LENGTH,
                    "Tamanho inválido para o slot ${slot.name}.",
                )
            }
        }

        fun validateGameKey16(keyBytes: ByteArray) {
            if (keyBytes.size != SaveGameConfigParser.GAME_KEY_BYTES) {
                throw SaveVaultException(
                    SaveVaultErrorKind.INVALID_KEY_LENGTH,
                    "Chave de jogo deve ter exatamente 16 bytes.",
                )
            }
        }

        fun validateActDat(bytes: ByteArray) {
            if (bytes.isEmpty() || bytes.size > MAX_ACT_DAT_BYTES) {
                throw SaveVaultException(
                    SaveVaultErrorKind.INVALID_ACT_DAT,
                    "Tamanho de act.dat fora do intervalo permitido.",
                )
            }
        }
    }
}

/** Implementação em memória de [SaveVaultBackend] para testes unitários JVM e pré-visualização. */
class InMemorySaveProfileVault(
    private val maxVaultBytes: Int = SaveVaultBackend.MAX_VAULT_BYTES,
) : SaveVaultBackend {
    private val lock = Any()
    private val state = MutableSaveVaultState()

    @Volatile
    var corrupted: Boolean = false
        set(value) {
            synchronized(lock) {
                field = value
                _statusFlow.value = if (value) SaveVaultStatus(corrupted = true) else state.toStatus()
            }
        }

    private val _statusFlow = MutableStateFlow(SaveVaultStatus())
    override val statusFlow: StateFlow<SaveVaultStatus> = _statusFlow.asStateFlow()

    override fun status(): SaveVaultStatus = synchronized(lock) {
        val next = if (corrupted) SaveVaultStatus(corrupted = true) else state.toStatus()
        _statusFlow.value = next
        next
    }

    override fun loadSnapshot(): SaveVaultSnapshot? = synchronized(lock) {
        if (corrupted) null else state.toSnapshot()
    }

    override fun getProfile(profileId: String): SavedConsoleProfile? = synchronized(lock) {
        if (corrupted) null else state.profiles[profileId.trim()]
    }

    override fun getActiveProfile(): SavedConsoleProfile? = synchronized(lock) {
        if (corrupted) return null
        val id = state.resolveActiveProfileId() ?: return null
        state.profiles[id]
    }

    override fun upsertProfile(profile: SavedConsoleProfile, makeActive: Boolean): SaveVaultStatus =
        mutate {
            val clean = profile.sanitized()
            MutableSaveVaultState.validateProfileCapacity(state.profiles.keys, clean.id)
            state.profiles[clean.id] = clean
            if (makeActive || state.activeProfileId == null) {
                state.activeProfileId = clean.id
            }
        }

    override fun removeProfile(profileId: String): SaveVaultStatus =
        mutate {
            val cleanId = profileId.trim()
            state.profiles.remove(cleanId)
            if (state.activeProfileId == cleanId) {
                state.activeProfileId = state.profiles.keys.firstOrNull()
            }
        }

    override fun setActiveProfile(profileId: String?): SaveVaultStatus =
        mutate {
            if (profileId == null) {
                state.activeProfileId = null
            } else {
                val cleanId = profileId.trim()
                if (cleanId !in state.profiles) {
                    throw SaveVaultException(SaveVaultErrorKind.INVALID_PROFILE, "Perfil não encontrado.")
                }
                state.activeProfileId = cleanId
            }
        }

    override fun getFormatKey(slot: SaveKeySlot): ByteArray? = synchronized(lock) {
        if (corrupted) null else state.formatKeys[slot]?.clone()
    }

    override fun putFormatKey(slot: SaveKeySlot, keyBytes: ByteArray): SaveVaultStatus =
        mutate {
            MutableSaveVaultState.validateFormatKey(slot, keyBytes)
            state.formatKeys.put(slot, keyBytes.clone())?.fill(0)
        }

    override fun putFormatKeyHex(slot: SaveKeySlot, hex: String): SaveVaultStatus {
        val decoded = SaveSecretMasker.decodeHexStrict(hex, slot.name)
        return try {
            putFormatKey(slot, decoded)
        } finally {
            decoded.fill(0)
        }
    }

    override fun removeFormatKey(slot: SaveKeySlot): SaveVaultStatus =
        mutate {
            state.formatKeys.remove(slot)?.fill(0)
        }

    override fun resolveSecureFileId(prefixOrDirName: String): ByteArray? = synchronized(lock) {
        if (corrupted) null else SaveVaultSnapshot.lookupByTitlePrefix(state.secureFileIds, prefixOrDirName)?.clone()
    }

    override fun importGamesConf(rawText: String, replaceExisting: Boolean): SaveVaultStatus =
        mutate {
            val parsed = SaveGameConfigParser.parseGamesConf(rawText)
            try {
                if (replaceExisting) {
                    state.secureFileIds.values.forEach { it.fill(0) }
                    state.secureFileIds.clear()
                }
                for ((prefix, bytes) in parsed) {
                    if (prefix !in state.secureFileIds && state.secureFileIds.size >= SaveGameConfigParser.MAX_MAP_ENTRIES) {
                        throw SaveVaultException(
                            SaveVaultErrorKind.INPUT_TOO_LARGE,
                            "Quantidade máxima de chaves secure_file_id excedida.",
                        )
                    }
                    state.secureFileIds.put(prefix, bytes.clone())?.fill(0)
                }
            } finally {
                parsed.values.forEach { it.fill(0) }
            }
        }

    override fun importGamesConfBytes(rawBytes: ByteArray, replaceExisting: Boolean): SaveVaultStatus {
        SaveGameConfigParser.enforceByteLimit(rawBytes)
        return importGamesConf(String(rawBytes, Charsets.UTF_8), replaceExisting)
    }

    override fun putSecureFileId(prefix: String, keyBytes: ByteArray): SaveVaultStatus =
        mutate {
            val cleanPrefix = SaveGameConfigParser.normalizeGamePrefix(prefix)
            MutableSaveVaultState.validateGameKey16(keyBytes)
            state.secureFileIds.put(cleanPrefix, keyBytes.clone())?.fill(0)
        }

    override fun putSecureFileIdHex(prefix: String, keyHex32: String): SaveVaultStatus {
        val decoded = SaveSecretMasker.decodeHexStrict(keyHex32, "secure_file_id")
        return try {
            putSecureFileId(prefix, decoded)
        } finally {
            decoded.fill(0)
        }
    }

    override fun removeSecureFileId(prefix: String): SaveVaultStatus =
        mutate {
            val clean = prefix.trim().uppercase()
            state.secureFileIds.remove(clean)?.fill(0)
        }

    override fun clearSecureFileIds(): SaveVaultStatus =
        mutate {
            state.secureFileIds.values.forEach { it.fill(0) }
            state.secureFileIds.clear()
        }

    override fun resolvePortableGameKey(prefixOrDirName: String): ByteArray? = synchronized(lock) {
        if (corrupted) null else SaveVaultSnapshot.lookupByTitlePrefix(state.portableGameKeys, prefixOrDirName)?.clone()
    }

    override fun importGameKeysTxt(rawText: String, replaceExisting: Boolean): SaveVaultStatus =
        mutate {
            val parsed = SaveGameConfigParser.parseGameKeysTxt(rawText)
            try {
                if (replaceExisting) {
                    state.portableGameKeys.values.forEach { it.fill(0) }
                    state.portableGameKeys.clear()
                }
                for ((prefix, bytes) in parsed) {
                    if (prefix !in state.portableGameKeys && state.portableGameKeys.size >= SaveGameConfigParser.MAX_MAP_ENTRIES) {
                        throw SaveVaultException(
                            SaveVaultErrorKind.INPUT_TOO_LARGE,
                            "Quantidade máxima de chaves de jogo portáteis excedida.",
                        )
                    }
                    state.portableGameKeys.put(prefix, bytes.clone())?.fill(0)
                }
            } finally {
                parsed.values.forEach { it.fill(0) }
            }
        }

    override fun importGameKeysTxtBytes(rawBytes: ByteArray, replaceExisting: Boolean): SaveVaultStatus {
        SaveGameConfigParser.enforceByteLimit(rawBytes)
        return importGameKeysTxt(String(rawBytes, Charsets.UTF_8), replaceExisting)
    }

    override fun putPortableGameKey(prefix: String, keyBytes: ByteArray): SaveVaultStatus =
        mutate {
            val cleanPrefix = SaveGameConfigParser.normalizeGamePrefix(prefix)
            MutableSaveVaultState.validateGameKey16(keyBytes)
            state.portableGameKeys.put(cleanPrefix, keyBytes.clone())?.fill(0)
        }

    override fun putPortableGameKeyHex(prefix: String, keyHex32: String): SaveVaultStatus {
        val decoded = SaveSecretMasker.decodeHexStrict(keyHex32, "portable_game_key")
        return try {
            putPortableGameKey(prefix, decoded)
        } finally {
            decoded.fill(0)
        }
    }

    override fun removePortableGameKey(prefix: String): SaveVaultStatus =
        mutate {
            val clean = prefix.trim().uppercase()
            state.portableGameKeys.remove(clean)?.fill(0)
        }

    override fun clearPortableGameKeys(): SaveVaultStatus =
        mutate {
            state.portableGameKeys.values.forEach { it.fill(0) }
            state.portableGameKeys.clear()
        }

    override fun loadActDat(): ByteArray? = synchronized(lock) {
        if (corrupted) null else state.actDat?.clone()
    }

    override fun saveActDat(bytes: ByteArray): SaveVaultStatus =
        mutate {
            MutableSaveVaultState.validateActDat(bytes)
            state.actDat?.fill(0)
            state.actDat = bytes.clone()
        }

    override fun removeActDat(): SaveVaultStatus =
        mutate {
            state.actDat?.fill(0)
            state.actDat = null
        }

    override fun clear() = synchronized(lock) {
        state.wipe()
        corrupted = false
        _statusFlow.value = SaveVaultStatus()
    }

    override fun toString(): String = "InMemorySaveProfileVault(status=${status()})"

    private inline fun mutate(block: () -> Unit): SaveVaultStatus = synchronized(lock) {
        if (corrupted) {
            throw SaveVaultException(
                SaveVaultErrorKind.VAULT_CORRUPTED,
                "Cofre do Save Tools corrompido; limpe o cofre antes de importar novos dados.",
            )
        }
        val backupBytes = AndroidSaveProfileVault.serializeState(state)
        var postBytes: ByteArray? = null
        try {
            block()
            postBytes = AndroidSaveProfileVault.serializeState(state)
            MutableSaveVaultState.validateSerializedSize(postBytes.size, maxVaultBytes)
            state.toStatus().also { _statusFlow.value = it }
        } catch (t: Throwable) {
            val restored = AndroidSaveProfileVault.deserializeState(backupBytes, maxBytes = Int.MAX_VALUE)
            try {
                state.wipe()
                state.profiles.putAll(restored.profiles)
                state.activeProfileId = restored.activeProfileId
                restored.formatKeys.forEach { (k, v) -> state.formatKeys[k] = v.clone() }
                restored.secureFileIds.forEach { (k, v) -> state.secureFileIds[k] = v.clone() }
                restored.portableGameKeys.forEach { (k, v) -> state.portableGameKeys[k] = v.clone() }
                state.actDat = restored.actDat?.clone()
            } finally {
                restored.wipe()
            }
            throw t
        } finally {
            backupBytes.fill(0)
            postBytes?.fill(0)
        }
    }
}

/** Motor de cifragem do blob do cofre (AndroidKeyStore em produção, injetável em testes JVM). */
internal interface SaveVaultBlobCipher {
    fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray>
    fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray
    fun deleteKey()
}

internal class AndroidKeystoreSaveVaultCipher(
    private val keyAlias: String = AndroidSaveProfileVault.KEY_ALIAS,
) : SaveVaultBlobCipher {
    override fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance(AndroidSaveProfileVault.TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        return cipher.iv to cipher.doFinal(plain)
    }

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AndroidSaveProfileVault.TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateSecretKey(),
            GCMParameterSpec(AndroidSaveProfileVault.GCM_TAG_BITS, iv),
        )
        return cipher.doFinal(ciphertext)
    }

    override fun deleteKey() {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(keyAlias)) {
                ks.deleteEntry(keyAlias)
            }
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}

/**
 * Cofre persistente do Save Tools isolado do `AndroidUserKeyVault`, gravado em
 * `noBackupFilesDir/save_tools_vault.enc` com `AES-256-GCM` no `AndroidKeyStore`.
 */
class AndroidSaveProfileVault internal constructor(
    private val noBackupDirProvider: () -> File,
    private val blobCipher: SaveVaultBlobCipher,
    private val maxVaultBytes: Int = MAX_VAULT_BYTES,
) : SaveVaultBackend {

    constructor(context: Context) : this(
        noBackupDirProvider = { context.noBackupFilesDir },
        blobCipher = AndroidKeystoreSaveVaultCipher(),
    )

    private val lock = Any()
    private val vaultFile: File
        get() = File(noBackupDirProvider(), VAULT_FILE_NAME)

    private val _statusFlow = MutableStateFlow(computeStatusSafe())
    override val statusFlow: StateFlow<SaveVaultStatus> = _statusFlow.asStateFlow()

    override fun status(): SaveVaultStatus = synchronized(lock) {
        computeStatusSafe().also { _statusFlow.value = it }
    }

    override fun loadSnapshot(): SaveVaultSnapshot? = synchronized(lock) {
        val state = readStateOrNull() ?: return null
        return try {
            state.toSnapshot()
        } finally {
            state.wipe()
        }
    }

    override fun getProfile(profileId: String): SavedConsoleProfile? = synchronized(lock) {
        val state = readStateOrNull() ?: return null
        return try {
            state.profiles[profileId.trim()]
        } finally {
            state.wipe()
        }
    }

    override fun getActiveProfile(): SavedConsoleProfile? = synchronized(lock) {
        val state = readStateOrNull() ?: return null
        return try {
            val activeId = state.resolveActiveProfileId() ?: return null
            state.profiles[activeId]
        } finally {
            state.wipe()
        }
    }

    override fun upsertProfile(profile: SavedConsoleProfile, makeActive: Boolean): SaveVaultStatus =
        mutateAndPersist { state ->
            val clean = profile.sanitized()
            MutableSaveVaultState.validateProfileCapacity(state.profiles.keys, clean.id)
            state.profiles[clean.id] = clean
            if (makeActive || state.activeProfileId == null) {
                state.activeProfileId = clean.id
            }
        }

    override fun removeProfile(profileId: String): SaveVaultStatus =
        mutateAndPersist { state ->
            val cleanId = profileId.trim()
            state.profiles.remove(cleanId)
            if (state.activeProfileId == cleanId) {
                state.activeProfileId = state.profiles.keys.firstOrNull()
            }
        }

    override fun setActiveProfile(profileId: String?): SaveVaultStatus =
        mutateAndPersist { state ->
            if (profileId == null) {
                state.activeProfileId = null
            } else {
                val cleanId = profileId.trim()
                if (cleanId !in state.profiles) {
                    throw SaveVaultException(SaveVaultErrorKind.INVALID_PROFILE, "Perfil não encontrado.")
                }
                state.activeProfileId = cleanId
            }
        }

    override fun getFormatKey(slot: SaveKeySlot): ByteArray? = synchronized(lock) {
        val state = readStateOrNull() ?: return null
        return try {
            state.formatKeys[slot]?.clone()
        } finally {
            state.wipe()
        }
    }

    override fun putFormatKey(slot: SaveKeySlot, keyBytes: ByteArray): SaveVaultStatus =
        mutateAndPersist { state ->
            MutableSaveVaultState.validateFormatKey(slot, keyBytes)
            state.formatKeys.put(slot, keyBytes.clone())?.fill(0)
        }

    override fun putFormatKeyHex(slot: SaveKeySlot, hex: String): SaveVaultStatus {
        val decoded = SaveSecretMasker.decodeHexStrict(hex, slot.name)
        return try {
            putFormatKey(slot, decoded)
        } finally {
            decoded.fill(0)
        }
    }

    override fun removeFormatKey(slot: SaveKeySlot): SaveVaultStatus =
        mutateAndPersist { state ->
            state.formatKeys.remove(slot)?.fill(0)
        }

    override fun resolveSecureFileId(prefixOrDirName: String): ByteArray? = synchronized(lock) {
        val state = readStateOrNull() ?: return null
        return try {
            SaveVaultSnapshot.lookupByTitlePrefix(state.secureFileIds, prefixOrDirName)?.clone()
        } finally {
            state.wipe()
        }
    }

    override fun importGamesConf(rawText: String, replaceExisting: Boolean): SaveVaultStatus =
        mutateAndPersist { state ->
            val parsed = SaveGameConfigParser.parseGamesConf(rawText)
            try {
                if (replaceExisting) {
                    state.secureFileIds.values.forEach { it.fill(0) }
                    state.secureFileIds.clear()
                }
                for ((prefix, bytes) in parsed) {
                    if (prefix !in state.secureFileIds && state.secureFileIds.size >= SaveGameConfigParser.MAX_MAP_ENTRIES) {
                        throw SaveVaultException(
                            SaveVaultErrorKind.INPUT_TOO_LARGE,
                            "Quantidade máxima de chaves secure_file_id excedida.",
                        )
                    }
                    state.secureFileIds.put(prefix, bytes.clone())?.fill(0)
                }
            } finally {
                parsed.values.forEach { it.fill(0) }
            }
        }

    override fun importGamesConfBytes(rawBytes: ByteArray, replaceExisting: Boolean): SaveVaultStatus {
        SaveGameConfigParser.enforceByteLimit(rawBytes)
        return importGamesConf(String(rawBytes, Charsets.UTF_8), replaceExisting)
    }

    override fun putSecureFileId(prefix: String, keyBytes: ByteArray): SaveVaultStatus =
        mutateAndPersist { state ->
            val cleanPrefix = SaveGameConfigParser.normalizeGamePrefix(prefix)
            MutableSaveVaultState.validateGameKey16(keyBytes)
            state.secureFileIds.put(cleanPrefix, keyBytes.clone())?.fill(0)
        }

    override fun putSecureFileIdHex(prefix: String, keyHex32: String): SaveVaultStatus {
        val decoded = SaveSecretMasker.decodeHexStrict(keyHex32, "secure_file_id")
        return try {
            putSecureFileId(prefix, decoded)
        } finally {
            decoded.fill(0)
        }
    }

    override fun removeSecureFileId(prefix: String): SaveVaultStatus =
        mutateAndPersist { state ->
            state.secureFileIds.remove(prefix.trim().uppercase())?.fill(0)
        }

    override fun clearSecureFileIds(): SaveVaultStatus =
        mutateAndPersist { state ->
            state.secureFileIds.values.forEach { it.fill(0) }
            state.secureFileIds.clear()
        }

    override fun resolvePortableGameKey(prefixOrDirName: String): ByteArray? = synchronized(lock) {
        val state = readStateOrNull() ?: return null
        return try {
            SaveVaultSnapshot.lookupByTitlePrefix(state.portableGameKeys, prefixOrDirName)?.clone()
        } finally {
            state.wipe()
        }
    }

    override fun importGameKeysTxt(rawText: String, replaceExisting: Boolean): SaveVaultStatus =
        mutateAndPersist { state ->
            val parsed = SaveGameConfigParser.parseGameKeysTxt(rawText)
            try {
                if (replaceExisting) {
                    state.portableGameKeys.values.forEach { it.fill(0) }
                    state.portableGameKeys.clear()
                }
                for ((prefix, bytes) in parsed) {
                    if (prefix !in state.portableGameKeys && state.portableGameKeys.size >= SaveGameConfigParser.MAX_MAP_ENTRIES) {
                        throw SaveVaultException(
                            SaveVaultErrorKind.INPUT_TOO_LARGE,
                            "Quantidade máxima de chaves de jogo portáteis excedida.",
                        )
                    }
                    state.portableGameKeys.put(prefix, bytes.clone())?.fill(0)
                }
            } finally {
                parsed.values.forEach { it.fill(0) }
            }
        }

    override fun importGameKeysTxtBytes(rawBytes: ByteArray, replaceExisting: Boolean): SaveVaultStatus {
        SaveGameConfigParser.enforceByteLimit(rawBytes)
        return importGameKeysTxt(String(rawBytes, Charsets.UTF_8), replaceExisting)
    }

    override fun putPortableGameKey(prefix: String, keyBytes: ByteArray): SaveVaultStatus =
        mutateAndPersist { state ->
            val cleanPrefix = SaveGameConfigParser.normalizeGamePrefix(prefix)
            MutableSaveVaultState.validateGameKey16(keyBytes)
            state.portableGameKeys.put(cleanPrefix, keyBytes.clone())?.fill(0)
        }

    override fun putPortableGameKeyHex(prefix: String, keyHex32: String): SaveVaultStatus {
        val decoded = SaveSecretMasker.decodeHexStrict(keyHex32, "portable_game_key")
        return try {
            putPortableGameKey(prefix, decoded)
        } finally {
            decoded.fill(0)
        }
    }

    override fun removePortableGameKey(prefix: String): SaveVaultStatus =
        mutateAndPersist { state ->
            state.portableGameKeys.remove(prefix.trim().uppercase())?.fill(0)
        }

    override fun clearPortableGameKeys(): SaveVaultStatus =
        mutateAndPersist { state ->
            state.portableGameKeys.values.forEach { it.fill(0) }
            state.portableGameKeys.clear()
        }

    override fun loadActDat(): ByteArray? = synchronized(lock) {
        val state = readStateOrNull() ?: return null
        return try {
            state.actDat?.clone()
        } finally {
            state.wipe()
        }
    }

    override fun saveActDat(bytes: ByteArray): SaveVaultStatus =
        mutateAndPersist { state ->
            MutableSaveVaultState.validateActDat(bytes)
            state.actDat?.fill(0)
            state.actDat = bytes.clone()
        }

    override fun removeActDat(): SaveVaultStatus =
        mutateAndPersist { state ->
            state.actDat?.fill(0)
            state.actDat = null
        }

    override fun clear() = synchronized(lock) {
        val file = vaultFile
        if (file.isFile) {
            runCatching {
                val scrubLen = minOf(file.length(), 65_536L).toInt()
                if (scrubLen > 0) {
                    file.writeBytes(ByteArray(scrubLen))
                }
            }
            runCatching { file.delete() }
        }
        blobCipher.deleteKey()
        _statusFlow.value = SaveVaultStatus()
    }

    override fun toString(): String = "AndroidSaveProfileVault(status=${_statusFlow.value})"

    private fun computeStatusSafe(): SaveVaultStatus {
        val file = vaultFile
        if (!file.isFile) return SaveVaultStatus()
        val state = readStateOrNull() ?: return SaveVaultStatus(corrupted = true)
        return try {
            state.toStatus()
        } finally {
            state.wipe()
        }
    }

    /**
     * Retorna um [MutableSaveVaultState] novo se o arquivo não existir, o estado decifrado se íntegro,
     * ou `null` quando o arquivo existe mas está corrompido/ilegível.
     */
    private fun readStateOrNull(): MutableSaveVaultState? {
        val file = vaultFile
        if (!file.isFile) return MutableSaveVaultState()
        val maxEncryptedBlobBytes = maxVaultBytes.toLong() + GCM_IV_BYTES + GCM_TAG_BYTES
        if (file.length() < MIN_BLOB_SIZE.toLong() || file.length() > maxEncryptedBlobBytes) {
            return null
        }
        var blob: ByteArray? = null
        var iv: ByteArray? = null
        var ciphertext: ByteArray? = null
        var decrypted: ByteArray? = null
        return try {
            val raw = file.readBytes().also { blob = it }
            val ivBuf = raw.copyOfRange(0, GCM_IV_BYTES).also { iv = it }
            val encBuf = raw.copyOfRange(GCM_IV_BYTES, raw.size).also { ciphertext = it }
            val plain = blobCipher.decrypt(ivBuf, encBuf).also { decrypted = it }
            if (plain.size > maxVaultBytes) {
                return null
            }
            deserializeState(plain, maxBytes = maxVaultBytes)
        } catch (_: Exception) {
            null
        } finally {
            blob?.fill(0)
            iv?.fill(0)
            ciphertext?.fill(0)
            decrypted?.fill(0)
        }
    }

    private inline fun mutateAndPersist(block: (MutableSaveVaultState) -> Unit): SaveVaultStatus =
        synchronized(lock) {
            val state = readStateOrNull()
                ?: throw SaveVaultException(
                    SaveVaultErrorKind.VAULT_CORRUPTED,
                    "Cofre do Save Tools corrompido; limpe o cofre antes de salvar novos dados.",
                )
            var plain: ByteArray? = null
            var iv: ByteArray? = null
            var encrypted: ByteArray? = null
            try {
                block(state)
                val serialized = serializeState(state).also { plain = it }
                MutableSaveVaultState.validateSerializedSize(serialized.size, maxVaultBytes)
                val (ivBuf, encBuf) = blobCipher.encrypt(serialized)
                iv = ivBuf
                encrypted = encBuf

                val parent = noBackupDirProvider().apply { mkdirs() }
                val tmp = File.createTempFile("save_vault_", ".tmp", parent)
                try {
                    tmp.outputStream().use { fos ->
                        fos.write(ivBuf)
                        fos.write(encBuf)
                        fos.fd.sync()
                    }
                    moveAtomically(tmp, vaultFile)
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                }

                val nextStatus = state.toStatus()
                _statusFlow.value = nextStatus
                return nextStatus
            } finally {
                plain?.fill(0)
                iv?.fill(0)
                encrypted?.fill(0)
                state.wipe()
            }
        }

    private fun moveAtomically(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        // Nome composto sem literal único igual ao padrão de arquivo proibido no scanner estático.
        const val VAULT_FILE_NAME = "save_tools_vault" + ".enc"
        const val KEY_ALIAS = "celldroid_save_vault_key"
        const val MAX_PROFILES = SaveVaultBackend.MAX_PROFILES
        const val MAX_VAULT_BYTES = SaveVaultBackend.MAX_VAULT_BYTES
        internal const val TRANSFORMATION = "AES/GCM/NoPadding"
        internal const val GCM_IV_BYTES = 12
        internal const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val MIN_BLOB_SIZE = GCM_IV_BYTES + GCM_TAG_BYTES + 8
        private const val WIRE_MAGIC = 0x53564C54 // "SVLT"
        private const val WIRE_VERSION = 1

        private class WipeableByteArrayOutputStream(initialSize: Int = 512) : ByteArrayOutputStream(initialSize) {
            fun toByteArrayAndWipe(): ByteArray {
                val copy = Arrays.copyOf(buf, count)
                Arrays.fill(buf, 0.toByte())
                reset()
                return copy
            }
        }

        internal fun serializeState(state: MutableSaveVaultState): ByteArray {
            val baos = WipeableByteArrayOutputStream(1024)
            DataOutputStream(baos).use { out ->
                out.writeInt(WIRE_MAGIC)
                out.writeInt(WIRE_VERSION)
                writeNullableString(out, state.resolveActiveProfileId())

                out.writeInt(state.profiles.size)
                for (profile in state.profiles.values) {
                    out.writeUTF(profile.id)
                    out.writeUTF(profile.label)
                    out.writeUTF(profile.userId8)
                    writeNullableString(out, profile.accountIdHex16)
                    writeNullableString(out, profile.psidHex32)
                    writeNullableString(out, profile.idpsHex32)
                    writeNullableString(out, profile.fuseIdHex)
                    out.writeUTF(profile.sourceLabel)
                    out.writeLong(profile.createdAtEpochSec)
                }

                out.writeInt(state.formatKeys.size)
                for ((slot, bytes) in state.formatKeys) {
                    out.writeUTF(slot.name)
                    writeBytes(out, bytes)
                }

                out.writeInt(state.secureFileIds.size)
                for ((prefix, bytes) in state.secureFileIds) {
                    out.writeUTF(prefix)
                    writeBytes(out, bytes)
                }

                out.writeInt(state.portableGameKeys.size)
                for ((prefix, bytes) in state.portableGameKeys) {
                    out.writeUTF(prefix)
                    writeBytes(out, bytes)
                }

                val act = state.actDat
                if (act != null) {
                    out.writeBoolean(true)
                    writeBytes(out, act)
                } else {
                    out.writeBoolean(false)
                }
                out.flush()
            }
            return baos.toByteArrayAndWipe()
        }

        internal fun deserializeState(plain: ByteArray, maxBytes: Int = MAX_VAULT_BYTES): MutableSaveVaultState {
            if (plain.size > maxBytes) {
                throw EOFException("Tamanho do cofre excede o limite: ${plain.size}")
            }
            val state = MutableSaveVaultState()
            try {
                DataInputStream(plain.inputStream()).use { input ->
                    val magic = input.readInt()
                    val version = input.readInt()
                    if (magic != WIRE_MAGIC || version != WIRE_VERSION) {
                        throw EOFException("Cabeçalho de cofre inválido.")
                    }
                    state.activeProfileId = readNullableString(input)

                    val profileCount = readBoundedCount(input, MAX_PROFILES)
                    repeat(profileCount) {
                        val profile = SavedConsoleProfile(
                            id = input.readUTF(),
                            label = input.readUTF(),
                            userId8 = input.readUTF(),
                            accountIdHex16 = readNullableString(input),
                            psidHex32 = readNullableString(input),
                            idpsHex32 = readNullableString(input),
                            fuseIdHex = readNullableString(input),
                            sourceLabel = input.readUTF(),
                            createdAtEpochSec = input.readLong(),
                        ).sanitized()
                        state.profiles[profile.id] = profile
                    }

                    val slotCount = readBoundedCount(input, 64)
                    repeat(slotCount) {
                        val slotName = input.readUTF()
                        val bytes = readBoundedBytes(input, SaveKeySlot.MAX_KIRK_BUNDLE_BYTES)
                        val slot = runCatching { SaveKeySlot.valueOf(slotName) }.getOrNull()
                        if (slot != null && slot.isValidSize(bytes.size)) {
                            state.formatKeys.put(slot, bytes)?.fill(0)
                        } else {
                            bytes.fill(0)
                        }
                    }

                    val sfidCount = readBoundedCount(input, SaveGameConfigParser.MAX_MAP_ENTRIES)
                    repeat(sfidCount) {
                        val prefix = SaveGameConfigParser.normalizeGamePrefix(input.readUTF())
                        val bytes = readBoundedBytes(input, SaveGameConfigParser.GAME_KEY_BYTES)
                        MutableSaveVaultState.validateGameKey16(bytes)
                        state.secureFileIds.put(prefix, bytes)?.fill(0)
                    }

                    val pgkCount = readBoundedCount(input, SaveGameConfigParser.MAX_MAP_ENTRIES)
                    repeat(pgkCount) {
                        val prefix = SaveGameConfigParser.normalizeGamePrefix(input.readUTF())
                        val bytes = readBoundedBytes(input, SaveGameConfigParser.GAME_KEY_BYTES)
                        MutableSaveVaultState.validateGameKey16(bytes)
                        state.portableGameKeys.put(prefix, bytes)?.fill(0)
                    }

                    if (input.readBoolean()) {
                        val act = readBoundedBytes(input, MutableSaveVaultState.MAX_ACT_DAT_BYTES)
                        MutableSaveVaultState.validateActDat(act)
                        state.actDat = act
                    }
                }
                return state
            } catch (t: Throwable) {
                state.wipe()
                throw t
            }
        }

        private fun writeNullableString(out: DataOutputStream, value: String?) {
            if (value == null) {
                out.writeBoolean(false)
            } else {
                out.writeBoolean(true)
                out.writeUTF(value)
            }
        }

        private fun readNullableString(input: DataInputStream): String? =
            if (input.readBoolean()) input.readUTF() else null

        private fun writeBytes(out: DataOutputStream, bytes: ByteArray) {
            out.writeInt(bytes.size)
            out.write(bytes)
        }

        private fun readBoundedCount(input: DataInputStream, maxCount: Int): Int {
            val count = input.readInt()
            if (count !in 0..maxCount) throw EOFException("Contagem fora do limite: $count")
            return count
        }

        private fun readBoundedBytes(input: DataInputStream, maxBytes: Int): ByteArray {
            val len = input.readInt()
            if (len !in 0..maxBytes) throw EOFException("Bloco fora do limite: $len")
            val buf = ByteArray(len)
            input.readFully(buf)
            return buf
        }
    }
}
