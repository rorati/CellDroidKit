package dev.celldroid.kit.crypto

import dev.celldroid.core.crypto.KeyVaultCorruptedException
import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.core.crypto.UserKeyVaultStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Implementação em memória para testes unitários JVM (sem AndroidKeyStore). */
class InMemoryUserKeyVault : UserKeyVault {
    var corrupted: Boolean = false
    private var rawKeys: String? = null
    private var rawCurves: String? = null
    private val _statusFlow = MutableStateFlow(UserKeyVaultStatus())
    val statusFlow: StateFlow<UserKeyVaultStatus> = _statusFlow.asStateFlow()

    override fun status(): UserKeyVaultStatus {
        val next = if (corrupted) UserKeyVaultStatus(corrupted = true) else _statusFlow.value
        _statusFlow.value = next
        return next
    }

    override fun load(): UserKeySet? {
        if (corrupted) return null
        val keys = rawKeys ?: return null
        return runCatching { ScetoolKeyParser.parse(keys, rawCurves) }.getOrNull()
    }

    override fun saveRawPayload(rawText: String, curvesText: String?): UserKeyVaultStatus {
        val existing = load()
        var incoming: UserKeySet? = null
        var merged: UserKeySet? = null
        try {
            if (corrupted || (rawKeys != null && existing == null)) {
                throw KeyVaultCorruptedException("Cofre de chaves corrompido ou ilegível.")
            }
            val parsed = ScetoolKeyParser.parse(rawText, curvesText).also { incoming = it }
            val combined = AndroidUserKeyVault.mergeKeySets(existing, parsed, curvesText).also { merged = it }
            val (k, c) = AndroidUserKeyVault.serializeAndValidateMerged(combined)
            rawKeys = k
            rawCurves = c.ifBlank { null }
            val st = combined.status()
            _statusFlow.value = st
            return st
        } finally {
            existing?.clear()
            incoming?.clear()
            merged?.clear()
        }
    }

    override fun saveKeySet(incoming: UserKeySet): UserKeyVaultStatus {
        val existing = load()
        var merged: UserKeySet? = null
        try {
            if (corrupted || (rawKeys != null && existing == null)) {
                throw KeyVaultCorruptedException("Cofre de chaves corrompido ou ilegível.")
            }
            val combined = AndroidUserKeyVault.mergeKeySets(existing, incoming, null).also { merged = it }
            val (k, c) = AndroidUserKeyVault.serializeAndValidateMerged(combined)
            rawKeys = k
            rawCurves = c.ifBlank { null }
            val st = combined.status()
            _statusFlow.value = st
            return st
        } finally {
            existing?.clear()
            merged?.clear()
        }
    }

    override fun clear() {
        corrupted = false
        rawKeys = null
        rawCurves = null
        _statusFlow.value = UserKeyVaultStatus()
    }
}
