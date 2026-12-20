package dev.celldroid.kit.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.celldroid.core.crypto.BinaryKeyBundleParser
import dev.celldroid.core.crypto.KeyParseErrorKind
import dev.celldroid.core.crypto.KeyParseException
import dev.celldroid.core.crypto.KeyVaultCorruptedException
import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.kit.R
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Cofre local criptografado para chaves fornecidas pelo usuário usando AES-256-GCM com chave
 * mestra no `AndroidKeyStore`. Armazena somente o blob cifrado em `noBackupFilesDir`.
 * Nunca imprime ou registra o conteúdo das chaves.
 */
class AndroidUserKeyVault(
    private val context: Context,
) : UserKeyVault {
    private val lock = Any()
    private val vaultFile: File
        get() = File(context.noBackupFilesDir, VAULT_FILE_NAME)

    private val _statusFlow = MutableStateFlow(computeStatusSafe())
    val statusFlow: StateFlow<UserKeyVaultStatus> = _statusFlow.asStateFlow()

    override fun status(): UserKeyVaultStatus = synchronized(lock) {
        computeStatusSafe().also { _statusFlow.value = it }
    }

    override fun load(): UserKeySet? = synchronized(lock) {
        val file = vaultFile
        if (!file.isFile || file.length() < MIN_BLOB_SIZE.toLong()) return null
        var decrypted: ByteArray? = null
        return try {
            val blob = file.readBytes()
            val iv = blob.copyOfRange(0, GCM_IV_BYTES)
            val ciphertext = blob.copyOfRange(GCM_IV_BYTES, blob.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            decrypted = cipher.doFinal(ciphertext)
            val bb = ByteBuffer.wrap(decrypted)
            val keysLen = bb.int
            val curvesLen = bb.int
            if (keysLen < 0 || curvesLen < 0 || keysLen.toLong() + curvesLen.toLong() + 8L > decrypted.size.toLong()) {
                return null
            }
            val keysBytes = ByteArray(keysLen).also { bb.get(it) }
            val curvesBytes = ByteArray(curvesLen).also { bb.get(it) }
            val keysText = String(keysBytes, Charsets.UTF_8)
            val curvesText = if (curvesBytes.isNotEmpty()) String(curvesBytes, Charsets.UTF_8) else null
            keysBytes.fill(0)
            curvesBytes.fill(0)
            ScetoolKeyParser.parse(keysText, curvesText)
        } catch (_: Exception) {
            null
        } finally {
            decrypted?.fill(0)
        }
    }

    override fun saveRawPayload(rawText: String, curvesText: String?): UserKeyVaultStatus = synchronized(lock) {
        val existing = load()
        var parsed: UserKeySet? = null
        var merged: UserKeySet? = null
        var keysBytes: ByteArray? = null
        var curvesBytes: ByteArray? = null
        var plain: ByteArray? = null
        var encrypted: ByteArray? = null
        return try {
            if (vaultFile.isFile && existing == null) {
                throw KeyVaultCorruptedException(context.getString(R.string.keys_error_vault_corrupted))
            }
            val incoming = ScetoolKeyParser.parse(rawText, curvesText).also { parsed = it }
            saveMergedLocked(existing, incoming, curvesText)
        } finally {
            existing?.clear()
            parsed?.clear()
        }
    }

    override fun saveKeySet(incoming: UserKeySet): UserKeyVaultStatus = synchronized(lock) {
        val existing = load()
        try {
            if (vaultFile.isFile && existing == null) {
                throw KeyVaultCorruptedException(context.getString(R.string.keys_error_vault_corrupted))
            }
            saveMergedLocked(existing, incoming, newCurvesText = null)
        } finally {
            existing?.clear()
        }
    }

    private fun saveMergedLocked(
        existing: UserKeySet?,
        incoming: UserKeySet,
        newCurvesText: String?,
    ): UserKeyVaultStatus {
        var merged: UserKeySet? = null
        var keysBytes: ByteArray? = null
        var curvesBytes: ByteArray? = null
        var plain: ByteArray? = null
        var encrypted: ByteArray? = null
        try {
            val combined = mergeWithExisting(existing, incoming, newCurvesText).also { merged = it }
            val (serializedKeys, serializedCurves) = serializeAndValidateMerged(
                merged = combined,
                keysTooLargeMsg = context.getString(R.string.keys_error_parse_keys_too_large),
                curvesTooLargeMsg = context.getString(R.string.keys_error_parse_curves_too_large),
            )
            val kBytes = serializedKeys.toByteArray(Charsets.UTF_8).also { keysBytes = it }
            val cBytes = serializedCurves.toByteArray(Charsets.UTF_8).also { curvesBytes = it }
            val plainBuf = ByteArray(8 + kBytes.size + cBytes.size).also { plain = it }
            val bb = ByteBuffer.wrap(plainBuf)
            bb.putInt(kBytes.size)
            bb.putInt(cBytes.size)
            bb.put(kBytes)
            bb.put(cBytes)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val iv = cipher.iv
            val encBuf = cipher.doFinal(plainBuf).also { encrypted = it }

            val parent = context.noBackupFilesDir.apply { mkdirs() }
            val tmp = File.createTempFile("user_keys_vault_", ".tmp", parent)
            try {
                tmp.outputStream().use { fos ->
                    fos.write(iv)
                    fos.write(encBuf)
                    fos.fd.sync()
                }
                moveAtomically(tmp, vaultFile)
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
            val nextStatus = combined.status()
            _statusFlow.value = nextStatus
            return nextStatus
        } finally {
            keysBytes?.fill(0)
            curvesBytes?.fill(0)
            plain?.fill(0)
            encrypted?.fill(0)
            merged?.clear()
        }
    }

    private fun moveAtomically(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    override fun clear() = synchronized(lock) {
        val file = vaultFile
        if (file.isFile) {
            runCatching {
                val zeros = ByteArray(minOf(file.length(), 4096L).toInt())
                file.writeBytes(zeros)
            }
            runCatching { file.delete() }
        }
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        }
        _statusFlow.value = UserKeyVaultStatus()
    }

    private fun mergeWithExisting(
        existing: UserKeySet?,
        incoming: UserKeySet,
        newCurvesText: String?,
    ): UserKeySet = mergeKeySets(existing, incoming, newCurvesText)

    private fun computeStatusSafe(): UserKeyVaultStatus {
        val file = vaultFile
        if (!file.isFile) return UserKeyVaultStatus()
        val loaded = load() ?: return UserKeyVaultStatus(corrupted = true)
        return try {
            loaded.status()
        } finally {
            loaded.clear()
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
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
        const val VAULT_FILE_NAME = "user_keys_vault.bin"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "celldroid_user_keys_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val MIN_BLOB_SIZE = GCM_IV_BYTES + 16 + 8

        internal fun mergeKeySets(
            existing: UserKeySet?,
            incoming: UserKeySet,
            newCurvesText: String?,
        ): UserKeySet {
            val mergedEntries = LinkedHashMap<String, dev.celldroid.core.crypto.ScetoolKeyEntry>()
            existing?.scetoolKeys?.forEach { mergedEntries.put(it.name, it.deepCopy())?.clear() }
            incoming.scetoolKeys.forEach { mergedEntries.put(it.name, it.deepCopy())?.clear() }

            val mergedCurves = LinkedHashMap<Int, dev.celldroid.core.crypto.EcCurveParams>()
            existing?.curves?.forEach { (k, v) -> mergedCurves.put(k, v.deepCopy())?.clear() }
            if (!newCurvesText.isNullOrBlank() || incoming.curves.isNotEmpty()) {
                incoming.curves.forEach { (k, v) -> mergedCurves.put(k, v.deepCopy())?.clear() }
            }

            val mergedNpdrm = LinkedHashMap<String, ByteArray>()
            existing?.npdrmKeys?.forEach { (k, v) -> mergedNpdrm.put(k, v.clone())?.fill(0) }
            incoming.npdrmKeys.forEach { (k, v) -> mergedNpdrm.put(k, v.clone())?.fill(0) }

            val mergedKlics = LinkedHashMap<String, ByteArray>()
            existing?.klics?.forEach { (k, v) -> mergedKlics.put(k, v.clone())?.fill(0) }
            incoming.klics.forEach { (k, v) -> mergedKlics.put(k, v.clone())?.fill(0) }

            val mergedRaps = LinkedHashMap<String, ByteArray>()
            existing?.rapFiles?.forEach { (k, v) -> mergedRaps.put(k, v.clone())?.fill(0) }
            incoming.rapFiles.forEach { (k, v) -> mergedRaps.put(k, v.clone())?.fill(0) }

            val sanitizedEntries = mergedEntries.values.map { entry ->
                BinaryKeyBundleParser.sanitizeEntryPrivateKey(entry, mergedCurves)
            }

            val mergedIdps = incoming.idps?.clone() ?: existing?.idps?.clone()
            return UserKeySet(
                scetoolKeys = sanitizedEntries,
                curves = mergedCurves,
                npdrmKeys = mergedNpdrm,
                klics = mergedKlics,
                idps = mergedIdps,
                rapFiles = mergedRaps,
            )
        }

        internal fun serializeAndValidateMerged(
            merged: UserKeySet,
            keysTooLargeMsg: String = "Arquivo de chaves excede o limite de 4 MB.",
            curvesTooLargeMsg: String = "Arquivo de curvas excede o limite de 4 MB.",
        ): Pair<String, String> {
            val (serializedKeys, serializedCurves) = ScetoolKeyParser.serialize(merged)
            if (serializedKeys.length > ScetoolKeyParser.MAX_INPUT_CHARS) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.KEYS_TOO_LARGE,
                    message = keysTooLargeMsg,
                )
            }
            if (serializedCurves.length > ScetoolKeyParser.MAX_INPUT_CHARS) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.CURVES_TOO_LARGE,
                    message = curvesTooLargeMsg,
                )
            }
            ScetoolKeyParser.parse(serializedKeys, serializedCurves.ifBlank { null }).clear()
            return serializedKeys to serializedCurves
        }
    }
}
