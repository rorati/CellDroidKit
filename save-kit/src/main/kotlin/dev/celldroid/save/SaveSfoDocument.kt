package dev.celldroid.save

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

class SaveOwnerProfile(
    val id: String,
    val label: String,
    val userId: UInt? = null,
    val accountIdAsciiHex: String? = null,
    psid: ByteArray? = null,
    idps: ByteArray? = null,
) {
    private var psidBytes: ByteArray? = psid?.copyOf()
    private var idpsBytes: ByteArray? = idps?.copyOf()

    init {
        checkSave(id.isNotBlank(), SaveErrorCode.INVALID_INPUT)
        if (accountIdAsciiHex != null) {
            checkSave(
                accountIdAsciiHex.length == 16 && accountIdAsciiHex.all {
                    it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
                },
                SaveErrorCode.INVALID_INPUT,
            )
        }
        if (psidBytes != null) checkSave(psidBytes!!.size == 16, SaveErrorCode.INVALID_INPUT)
        if (idpsBytes != null) checkSave(idpsBytes!!.size == 16, SaveErrorCode.INVALID_INPUT)
    }

    val psid: ByteArray? get() = psidBytes?.copyOf()
    val idps: ByteArray? get() = idpsBytes?.copyOf()

    fun clear() {
        psidBytes?.fill(0)
        psidBytes = null
        idpsBytes?.fill(0)
        idpsBytes = null
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SaveOwnerProfile) return false
        return id == other.id &&
            label == other.label &&
            userId == other.userId &&
            accountIdAsciiHex == other.accountIdAsciiHex &&
            psidBytes.contentEquals(other.psidBytes) &&
            idpsBytes.contentEquals(other.idpsBytes)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + (userId?.hashCode() ?: 0)
        result = 31 * result + (accountIdAsciiHex?.hashCode() ?: 0)
        result = 31 * result + (psidBytes?.contentHashCode() ?: 0)
        result = 31 * result + (idpsBytes?.contentHashCode() ?: 0)
        return result
    }

    override fun toString(): String = buildString {
        append("SaveOwnerProfile(id=[REDACTED]")
        append(", label=[REDACTED]")
        append(", userId=").append(if (userId != null) "[REDACTED]" else "none")
        append(", accountId=").append(if (accountIdAsciiHex != null) "[REDACTED]" else "none")
        append(", psid=").append(if (psidBytes != null) "[REDACTED]" else "none")
        append(", idps=").append(if (idpsBytes != null) "[REDACTED]" else "none")
        append(')')
    }
}

/** Layout-preserving metadata editor. Unknown fields remain opaque. */
class SaveSfoDocument private constructor(private val bytes: ByteArray) {
    private val buffer = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
    private data class Field(val index: Int, val format: Int, val start: Int, val capacity: Int)
    private val fields = mutableMapOf<String, Field>()

    companion object {
        const val FORMAT_UTF8_SPECIAL = 0x0004
        const val FORMAT_UTF8 = 0x0204
        const val FORMAT_INT32 = 0x0404
        const val PARAMS_BLOCK_BYTES = 1024
        const val PARAMS_USER_ID_1_OFFSET = 0x18
        const val PARAMS_PSID_OFFSET = 0x1C
        const val PARAMS_USER_ID_2_OFFSET = 0x2C
        const val PARAMS_ACCOUNT_ID_OFFSET = 0x30
        const val ACCOUNT_ID_ASCII_BYTES = 16
        const val PSID_BYTES = 16

        fun parse(bytes: ByteArray): SaveSfoDocument {
            checkSave(bytes.size <= 1048576, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            return SaveSfoDocument(bytes.copyOf())
        }

        private fun isHexAscii(ch: Char): Boolean =
            ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
    }

    init {
        checkSave(bytes.size >= 20 && buffer.getInt(0) == 0x46535000, SaveErrorCode.CORRUPT_HEADER)
        val keys = buffer.getInt(8)
        val data = buffer.getInt(12)
        val count = buffer.getInt(16)
        checkSave(count >= 0 && 20L + count * 16L <= keys && keys <= data && data <= bytes.size)
        repeat(count) {
            val index = 20 + it * 16
            val key = keys + (buffer.getShort(index).toInt() and 65535)
            var end = key
            while (end < data && bytes[end] != 0.toByte() && end - key < 256) end++
            checkSave(end in (key + 1) until data && bytes[end] == 0.toByte())
            val name = String(bytes, key, end - key, Charsets.US_ASCII)
            val length = buffer.getInt(index + 4)
            val capacity = buffer.getInt(index + 8)
            val offset = buffer.getInt(index + 12)
            checkSave(length in 0..capacity && offset >= 0 && data.toLong() + offset + capacity <= bytes.size,
                SaveErrorCode.OUT_OF_BOUNDS)
            checkSave(name !in fields)
            fields[name] = Field(index, buffer.getShort(index + 2).toInt() and 65535, data + offset, capacity)
        }
        var last = data
        for (field in fields.values.filter { it.capacity > 0 }.sortedBy { it.start }) {
            checkSave(field.start >= last)
            last = field.start + field.capacity
        }
    }

    fun toBytes() = bytes.copyOf()
    fun listKeys(): List<String> = fields.keys.toList()
    fun formatOf(name: String): Int? = fields[name]?.format

    fun raw(name: String): ByteArray? = fields[name]?.let {
        bytes.copyOfRange(it.start, it.start + buffer.getInt(it.index + 4))
    }

    fun setRawFixed(name: String, value: ByteArray) {
        val field = fields[name] ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        checkSave(field.format == FORMAT_UTF8_SPECIAL && value.size <= field.capacity, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        bytes.fill(0, field.start, field.start + field.capacity)
        value.copyInto(bytes, field.start)
        buffer.putInt(field.index + 4, value.size)
    }

    private fun text(name: String): String? {
        val field = fields[name] ?: return null
        checkSave(field.format == FORMAT_UTF8)
        return raw(name)!!.toString(Charsets.UTF_8).substringBefore('\u0000')
    }

    private fun edit(name: String, value: String?) {
        val field = fields[name] ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        checkSave(field.format == FORMAT_UTF8 && value != null && '\u0000' !in value)
        val encoded = value!!.toByteArray()
        checkSave(encoded.size < field.capacity, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        bytes.fill(0, field.start, field.start + field.capacity)
        encoded.copyInto(bytes, field.start)
        buffer.putInt(field.index + 4, encoded.size + 1)
    }

    private fun number(name: String): UInt? = fields[name]?.let {
        checkSave(it.format == FORMAT_INT32 && buffer.getInt(it.index + 4) == 4)
        buffer.getInt(it.start).toUInt()
    }

    private fun editNumber(name: String, value: UInt) {
        val field = fields[name] ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        checkSave(field.format == FORMAT_INT32 && field.capacity >= 4)
        buffer.putInt(field.start, value.toInt())
        buffer.putInt(field.index + 4, 4)
    }

    var title: String?
        get() = text("TITLE")
        set(value) = edit("TITLE", value)
    var subTitle: String?
        get() = text("SUB_TITLE")
        set(value) = edit("SUB_TITLE", value)
    var detail: String?
        get() = text("DETAIL")
        set(value) = edit("DETAIL", value)
    val category get() = text("CATEGORY")
    val savedataDirectory get() = text("SAVEDATA_DIRECTORY")
    val savedataListParam get() = raw("SAVEDATA_LIST_PARAM")
    val parentalLevel get() = number("PARENTAL_LEVEL")
    val attribute get() = number("ATTRIBUTE")
    val isCopyProtected get() = attribute?.and(1u) == 1u

    fun setParentalLevel(level: UInt) {
        checkSave(level <= 11u, SaveErrorCode.INVALID_INPUT)
        editNumber("PARENTAL_LEVEL", level)
    }

    fun setCopyProtected(protected: Boolean) {
        val current = number("ATTRIBUTE") ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        val updated = if (protected) (current or 1u) else (current and 1u.inv())
        editNumber("ATTRIBUTE", updated)
    }

    fun setSavedataDirectory(dirName: String) {
        checkSave(dirName.isNotEmpty() && '/' !in dirName, SaveErrorCode.INVALID_INPUT)
        SavePathSafety.validateRelative(dirName)
        edit("SAVEDATA_DIRECTORY", dirName)
    }

    private fun paramsFieldOrNull(): Field? = fields["PARAMS"]?.takeIf {
        it.format == FORMAT_UTF8_SPECIAL &&
            buffer.getInt(it.index + 4) == PARAMS_BLOCK_BYTES &&
            it.capacity >= PARAMS_BLOCK_BYTES
    }

    private fun requireParamsField(): Field =
        paramsFieldOrNull() ?: throw SaveKitException(SaveErrorCode.INVALID_FORMAT)

    val hasParamsBlock: Boolean get() = paramsFieldOrNull() != null

    val paramsUserId1: UInt?
        get() = paramsFieldOrNull()?.let { buffer.getInt(it.start + PARAMS_USER_ID_1_OFFSET).toUInt() }

    val paramsUserId2: UInt?
        get() = paramsFieldOrNull()?.let { buffer.getInt(it.start + PARAMS_USER_ID_2_OFFSET).toUInt() }

    val paramsPsid: ByteArray?
        get() = paramsFieldOrNull()?.let {
            bytes.copyOfRange(it.start + PARAMS_PSID_OFFSET, it.start + PARAMS_PSID_OFFSET + PSID_BYTES)
        }

    val paramsAccountIdAsciiHex: String?
        get() = paramsFieldOrNull()?.let {
            decodeAccountIdSlice(bytes, it.start + PARAMS_ACCOUNT_ID_OFFSET, ACCOUNT_ID_ASCII_BYTES)
        }

    val hasAccountIdField: Boolean get() = "ACCOUNT_ID" in fields

    val topAccountIdAsciiHex: String?
        get() {
            val topField = fields["ACCOUNT_ID"] ?: return null
            val len = buffer.getInt(topField.index + 4)
            return when (topField.format) {
                FORMAT_UTF8_SPECIAL -> if (len >= ACCOUNT_ID_ASCII_BYTES) {
                    decodeAccountIdSlice(bytes, topField.start, ACCOUNT_ID_ASCII_BYTES)
                } else {
                    null
                }
                FORMAT_UTF8 -> {
                    val s = text("ACCOUNT_ID")?.trim().orEmpty()
                    s.takeIf { it.length == ACCOUNT_ID_ASCII_BYTES && it.all(::isHexAscii) && !it.all { ch -> ch == '0' } }
                }
                else -> null
            }
        }

    val accountIdAsciiHex: String?
        get() = if (hasAccountIdField) topAccountIdAsciiHex else paramsAccountIdAsciiHex

    val isAccountBound: Boolean get() = accountIdAsciiHex != null

    val hasResidualParamsAccountId: Boolean
        get() = hasAccountIdField && topAccountIdAsciiHex == null && paramsAccountIdAsciiHex != null

    fun setParamsUserIds(userId1: UInt, userId2: UInt = userId1) {
        val params = requireParamsField()
        buffer.putInt(params.start + PARAMS_USER_ID_1_OFFSET, userId1.toInt())
        buffer.putInt(params.start + PARAMS_USER_ID_2_OFFSET, userId2.toInt())
    }

    fun setParamsPsid(psid16: ByteArray?) {
        val params = requireParamsField()
        val pos = params.start + PARAMS_PSID_OFFSET
        if (psid16 == null) {
            bytes.fill(0, pos, pos + PSID_BYTES)
        } else {
            checkSave(psid16.size == PSID_BYTES, SaveErrorCode.INVALID_INPUT)
            val copy = psid16.copyOf()
            try {
                copy.copyInto(bytes, pos)
            } finally {
                copy.fill(0)
            }
        }
    }

    fun setAccountIdAsciiHex(accountIdHex16: String?) {
        if (accountIdHex16 != null) {
            checkSave(
                accountIdHex16.length == ACCOUNT_ID_ASCII_BYTES && accountIdHex16.all(::isHexAscii),
                SaveErrorCode.INVALID_INPUT,
            )
        }
        val params = paramsFieldOrNull()
        val topField = fields["ACCOUNT_ID"]
        checkSave(params != null || topField != null, SaveErrorCode.INVALID_FORMAT)

        val encoded = accountIdHex16?.toByteArray(Charsets.US_ASCII)
        try {
            if (topField != null) {
                when (topField.format) {
                    FORMAT_UTF8_SPECIAL -> checkSave(topField.capacity >= ACCOUNT_ID_ASCII_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    FORMAT_UTF8 -> if (encoded == null) {
                        checkSave(topField.capacity >= 1, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    } else {
                        checkSave(topField.capacity > ACCOUNT_ID_ASCII_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    }
                    else -> throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
                }
            }
            if (params != null) {
                val pos = params.start + PARAMS_ACCOUNT_ID_OFFSET
                bytes.fill(0, pos, pos + ACCOUNT_ID_ASCII_BYTES)
                encoded?.copyInto(bytes, pos)
            }
            if (topField != null) {
                when (topField.format) {
                    FORMAT_UTF8_SPECIAL -> {
                        bytes.fill(0, topField.start, topField.start + topField.capacity)
                        encoded?.copyInto(bytes, topField.start)
                        buffer.putInt(topField.index + 4, minOf(ACCOUNT_ID_ASCII_BYTES, topField.capacity))
                    }
                    FORMAT_UTF8 -> {
                        if (encoded == null) {
                            bytes.fill(0, topField.start, topField.start + topField.capacity)
                            buffer.putInt(topField.index + 4, 1)
                        } else {
                            bytes.fill(0, topField.start, topField.start + topField.capacity)
                            encoded.copyInto(bytes, topField.start)
                            buffer.putInt(topField.index + 4, ACCOUNT_ID_ASCII_BYTES + 1)
                        }
                    }
                }
            }
        } finally {
            encoded?.fill(0)
        }
    }

    fun extractOwnerProfile(id: String, label: String): SaveOwnerProfile? {
        val params = paramsFieldOrNull()
        val topField = fields["ACCOUNT_ID"]
        if (params == null && topField == null) return null

        val uid1 = paramsUserId1
        val uid2 = paramsUserId2
        val resolvedUid = when {
            uid1 != null && uid1 != 0u -> uid1
            uid2 != null && uid2 != 0u -> uid2
            else -> null
        }
        val rawPsid = paramsPsid
        val nonZeroPsid = rawPsid?.takeIf { arr -> arr.any { it != 0.toByte() } }
        if (nonZeroPsid == null) rawPsid?.fill(0)
        val resolvedAccount = accountIdAsciiHex

        if (resolvedUid == null && resolvedAccount == null && nonZeroPsid == null) {
            return null
        }
        return try {
            SaveOwnerProfile(
                id = id,
                label = label,
                userId = resolvedUid,
                accountIdAsciiHex = resolvedAccount,
                psid = nonZeroPsid,
                idps = null,
            )
        } finally {
            nonZeroPsid?.fill(0)
        }
    }

    fun applyOwnerProfile(profile: SaveOwnerProfile) {
        val params = paramsFieldOrNull()
        val topField = fields["ACCOUNT_ID"]
        checkSave(params != null || topField != null, SaveErrorCode.INVALID_FORMAT)
        if (params != null) {
            val uid = profile.userId ?: 0u
            setParamsUserIds(uid, uid)
            val psidCopy = profile.psid
            try {
                setParamsPsid(psidCopy)
            } finally {
                psidCopy?.fill(0)
            }
        }
        setAccountIdAsciiHex(profile.accountIdAsciiHex)
    }

    fun redactForAnonymousExport() {
        checkSave("PARAMS" !in fields || paramsFieldOrNull() != null, SaveErrorCode.INVALID_FORMAT)
        if (paramsFieldOrNull() != null || "ACCOUNT_ID" in fields) {
            setAccountIdAsciiHex(null)
        }
        if (paramsFieldOrNull() != null) {
            setParamsUserIds(0u, 0u)
            setParamsPsid(null)
        }
        checkSave(extractOwnerProfile("check", "check") == null && paramsAccountIdAsciiHex == null, SaveErrorCode.INVALID_FORMAT)
    }

    private fun decodeAccountIdSlice(buf: ByteArray, start: Int, len: Int): String? {
        if (start < 0 || start + len > buf.size) return null
        var allZero = true
        for (i in 0 until len) {
            if (buf[start + i] != 0.toByte()) {
                allZero = false
                break
            }
        }
        if (allZero) return null
        val s = String(buf, start, len, Charsets.US_ASCII)
        return s.takeIf { it.length == ACCOUNT_ID_ASCII_BYTES && it.all(::isHexAscii) && !it.all { ch -> ch == '0' } }
    }
}
