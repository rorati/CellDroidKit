package dev.celldroid.core.crypto

import java.util.Arrays

/** Capacidades desbloqueadas dinamicamente pelas chaves importadas pelo usuário. */
enum class KeyCapability {
    SIGN_SELF,
    DECRYPT_SELF,
    ENCRYPT_EDAT,
    DECRYPT_EDAT,
    CREATE_C00_EDAT,
}

/** Parâmetros de curva elíptica sobre corpo primo `y^2 = x^3 + ax + b (mod p)`. */
class EcCurveParams(
    val name: String,
    val p: ByteArray,
    val a: ByteArray,
    val b: ByteArray,
    val n: ByteArray,
    val gx: ByteArray,
    val gy: ByteArray,
) {
    fun coordinateByteLength(): Int = n.size.coerceAtLeast(20)

    fun deepCopy(): EcCurveParams = EcCurveParams(
        name = name,
        p = p.clone(),
        a = a.clone(),
        b = b.clone(),
        n = n.clone(),
        gx = gx.clone(),
        gy = gy.clone(),
    )

    fun clear() {
        p.fill(0)
        a.fill(0)
        b.fill(0)
        n.fill(0)
        gx.fill(0)
        gy.fill(0)
    }

    override fun equals(other: Any?): Boolean =
        other is EcCurveParams &&
            name == other.name &&
            p.contentEquals(other.p) &&
            a.contentEquals(other.a) &&
            b.contentEquals(other.b) &&
            n.contentEquals(other.n) &&
            gx.contentEquals(other.gx) &&
            gy.contentEquals(other.gy)

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + p.contentHashCode()
        result = 31 * result + a.contentHashCode()
        result = 31 * result + b.contentHashCode()
        result = 31 * result + n.contentHashCode()
        result = 31 * result + gx.contentHashCode()
        result = 31 * result + gy.contentHashCode()
        return result
    }

    override fun toString(): String = "EcCurveParams(name=$name, orderBits=${n.size * 8})"
}

/** Entrada individual de chave de assinatura/cifra de executáveis fornecida pelo usuário. */
class ScetoolKeyEntry(
    val name: String,
    val keyType: String = "SELF",
    val revision: String? = null,
    val version: String? = null,
    val selfType: String? = null,
    val erk: ByteArray? = null,
    val riv: ByteArray? = null,
    val pub: ByteArray? = null,
    val priv: ByteArray? = null,
    val ctype: Int? = null,
) {
    fun canDecrypt(): Boolean =
        erk != null && (erk.size == 16 || erk.size == 32) &&
            riv != null && riv.size == 16

    fun canSign(): Boolean =
        canDecrypt() && priv != null && priv.isNotEmpty()

    fun deepCopy(): ScetoolKeyEntry = ScetoolKeyEntry(
        name = name,
        keyType = keyType,
        revision = revision,
        version = version,
        selfType = selfType,
        erk = erk?.clone(),
        riv = riv?.clone(),
        pub = pub?.clone(),
        priv = priv?.clone(),
        ctype = ctype,
    )

    fun clear() {
        erk?.fill(0)
        riv?.fill(0)
        pub?.fill(0)
        priv?.fill(0)
    }

    override fun toString(): String =
        "ScetoolKeyEntry(name=$name, keyType=$keyType, hasErk=${erk != null}, hasRiv=${riv != null}, hasPriv=${priv != null}, ctype=$ctype)"
}

/** Conjunto completo de chaves carregadas em memória a partir do cofre do usuário. */
class UserKeySet(
    val scetoolKeys: List<ScetoolKeyEntry> = emptyList(),
    val curves: Map<Int, EcCurveParams> = emptyMap(),
    val npdrmKeys: Map<String, ByteArray> = emptyMap(),
    val klics: Map<String, ByteArray> = emptyMap(),
    val idps: ByteArray? = null,
    val rapFiles: Map<String, ByteArray> = emptyMap(),
) {
    fun capabilities(): Set<KeyCapability> {
        val caps = linkedSetOf<KeyCapability>()
        val hasDecryptSelf = scetoolKeys.any { it.canDecrypt() }
        val hasSignSelf = scetoolKeys.any { entry ->
            entry.canSign() && if (entry.ctype != null) {
                entry.ctype in curves
            } else {
                curves.size == 1
            }
        }
        if (hasDecryptSelf) caps += KeyCapability.DECRYPT_SELF
        if (hasSignSelf) caps += KeyCapability.SIGN_SELF

        val hasEdatKey = npdrmKeys[KEY_EDAT_DEV_KLIC]?.size == 16 ||
            npdrmKeys[KEY_NP_KLIC_KEY]?.size == 16 ||
            npdrmKeys[KEY_NP_RIF_KEY]?.size == 16 ||
            npdrmKeys[KEY_EDAT_SD_KEY]?.size == 16 ||
            klics.values.any { it.size == 16 } ||
            rapFiles.values.any { it.size == 16 }
        if (hasEdatKey) {
            caps += KeyCapability.ENCRYPT_EDAT
            caps += KeyCapability.DECRYPT_EDAT
        }

        val hasC00Key = npdrmKeys[KEY_EDAT_C00_SEED]?.size == 16 ||
            npdrmKeys[KEY_NP_KLIC_KEY]?.size == 16 ||
            npdrmKeys[KEY_EDAT_DEV_KLIC]?.size == 16 ||
            klics.values.any { it.size == 16 }
        if (hasC00Key) caps += KeyCapability.CREATE_C00_EDAT
        return caps
    }

    fun findSelfSigningKey(preferredSelfType: String? = null): Pair<ScetoolKeyEntry, EcCurveParams>? {
        val candidates = scetoolKeys.filter { it.canSign() }
        val ordered = if (preferredSelfType.isNullOrBlank()) {
            candidates
        } else {
            candidates.sortedByDescending { it.selfType.equals(preferredSelfType, ignoreCase = true) }
        }
        for (entry in ordered) {
            val curve = if (entry.ctype != null) curves[entry.ctype] else curves.values.singleOrNull()
            if (curve != null) return entry to curve
        }
        return null
    }

    fun findSelfDecryptKey(preferredSelfType: String? = null): ScetoolKeyEntry? {
        val candidates = scetoolKeys.filter { it.canDecrypt() }
        if (preferredSelfType.isNullOrBlank()) return candidates.firstOrNull()
        return candidates.firstOrNull { it.selfType.equals(preferredSelfType, ignoreCase = true) }
            ?: candidates.firstOrNull()
    }

    fun resolveContentKey(contentId: String, preferC00: Boolean = false): ByteArray? {
        val normalizedId = contentId.trim().uppercase()
        klics[normalizedId]?.takeIf { it.size == 16 }?.let { return it.clone() }
        rapFiles[normalizedId]?.takeIf { it.size == 16 }?.let { return it.clone() }
        if (preferC00) {
            npdrmKeys[KEY_EDAT_C00_SEED]?.takeIf { it.size == 16 }?.let { return it.clone() }
        }
        npdrmKeys[KEY_EDAT_DEV_KLIC]?.takeIf { it.size == 16 }?.let { return it.clone() }
        npdrmKeys[KEY_NP_KLIC_KEY]?.takeIf { it.size == 16 }?.let { return it.clone() }
        npdrmKeys[KEY_NP_RIF_KEY]?.takeIf { it.size == 16 }?.let { return it.clone() }
        npdrmKeys[KEY_EDAT_SD_KEY]?.takeIf { it.size == 16 }?.let { return it.clone() }
        return null
    }

    fun status(): UserKeyVaultStatus = UserKeyVaultStatus(
        hasKeys = scetoolKeys.isNotEmpty() || npdrmKeys.isNotEmpty() || klics.isNotEmpty() || rapFiles.isNotEmpty() || idps != null,
        scetoolEntryCount = scetoolKeys.size,
        curveCount = curves.size,
        hasNpdrmKeys = npdrmKeys.isNotEmpty() || klics.isNotEmpty() || rapFiles.isNotEmpty(),
        rapCount = rapFiles.size,
        hasIdps = idps != null && idps.isNotEmpty(),
        capabilities = capabilities(),
    )

    fun clear() {
        scetoolKeys.forEach { it.clear() }
        curves.values.forEach { it.clear() }
        npdrmKeys.values.forEach { Arrays.fill(it, 0.toByte()) }
        klics.values.forEach { Arrays.fill(it, 0.toByte()) }
        rapFiles.values.forEach { Arrays.fill(it, 0.toByte()) }
        idps?.fill(0)
    }

    override fun toString(): String {
        val st = status()
        return "UserKeySet(entries=${st.scetoolEntryCount}, curves=${st.curveCount}, npdrm=${st.hasNpdrmKeys}, raps=${st.rapCount}, idps=${st.hasIdps}, caps=${st.capabilities})"
    }

    companion object {
        const val KEY_NP_KLIC_KEY = "np_klic_key"
        const val KEY_NP_RIF_KEY = "np_rif_key"
        const val KEY_EDAT_DEV_KLIC = "edat_dev_klic"
        const val KEY_EDAT_C00_SEED = "edat_c00_seed"
        const val KEY_EDAT_SD_KEY = "edat_sd_key"
    }
}

data class UserKeyVaultStatus(
    val hasKeys: Boolean = false,
    val scetoolEntryCount: Int = 0,
    val curveCount: Int = 0,
    val hasNpdrmKeys: Boolean = false,
    val rapCount: Int = 0,
    val hasIdps: Boolean = false,
    val capabilities: Set<KeyCapability> = emptySet(),
    val corrupted: Boolean = false,
)

/** Exceção tipada quando o cofre local de chaves está corrompido ou ilegível. */
class KeyVaultCorruptedException(message: String) : IllegalStateException(message)

/** Contrato de armazenamento seguro para chaves fornecidas pelo usuário. */
interface UserKeyVault {
    fun status(): UserKeyVaultStatus
    fun load(): UserKeySet?
    fun saveRawPayload(rawText: String, curvesText: String? = null): UserKeyVaultStatus
    fun saveKeySet(incoming: UserKeySet): UserKeyVaultStatus
    fun clear()
}
