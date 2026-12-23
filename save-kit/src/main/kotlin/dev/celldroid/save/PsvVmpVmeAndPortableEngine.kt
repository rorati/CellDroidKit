package dev.celldroid.save

import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.CharBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.ceil

data class PsvInspection(
    val saveType: Int,
    val formatKind: SaveFormatKind,
    val mainName: String,
    val fileCount: Int,
    val totalPayloadBytes: Long,
    val entries: List<SaveEntryInfo>,
)

class Classic2DerivedImageKeys(
    derivedMetaKey16: ByteArray,
    derivedDataKey16: ByteArray,
) {
    private val metaBytes: ByteArray
    private val dataBytes: ByteArray

    init {
        checkSave(derivedMetaKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        checkSave(derivedDataKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        metaBytes = derivedMetaKey16.copyOf()
        dataBytes = derivedDataKey16.copyOf()
    }

    val derivedMetaKey16: ByteArray get() = metaBytes.copyOf()
    val derivedDataKey16: ByteArray get() = dataBytes.copyOf()

    fun clear() {
        metaBytes.fill(0)
        dataBytes.fill(0)
    }

    override fun toString(): String = "Classic2DerivedImageKeys(secrets=[REDACTED])"
}

class PortableCryptoKeys(
    kirk7Keys: Map<Int, ByteArray>,
    sdHashKey2_16: ByteArray,
    sdHashKey3_16: ByteArray,
    sdHashKey4_16: ByteArray,
    sdHashKey5_16: ByteArray,
    sdHashKey6_16: ByteArray,
    sdHashKey7_16: ByteArray,
    kirk5FuseKey16: ByteArray? = null,
) {
    private val kirk7Map = LinkedHashMap<Int, ByteArray>(REQUIRED_KIRK7_SEEDS.size)
    private val hash2Bytes: ByteArray
    private val hash3Bytes: ByteArray
    private val hash4Bytes: ByteArray
    private val hash5Bytes: ByteArray
    private val hash6Bytes: ByteArray
    private val hash7Bytes: ByteArray
    private var kirk5Bytes: ByteArray?

    init {
        try {
            for (seed in REQUIRED_KIRK7_SEEDS) {
                val raw = kirk7Keys[seed] ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                checkSave(raw.size == 16, SaveErrorCode.INVALID_INPUT)
                kirk7Map[seed] = raw.copyOf()
            }
            checkSave(sdHashKey2_16.size == 16, SaveErrorCode.INVALID_INPUT)
            checkSave(sdHashKey3_16.size == 16, SaveErrorCode.INVALID_INPUT)
            checkSave(sdHashKey4_16.size == 16, SaveErrorCode.INVALID_INPUT)
            checkSave(sdHashKey5_16.size == 16, SaveErrorCode.INVALID_INPUT)
            checkSave(sdHashKey6_16.size == 16, SaveErrorCode.INVALID_INPUT)
            checkSave(sdHashKey7_16.size == 16, SaveErrorCode.INVALID_INPUT)
            if (kirk5FuseKey16 != null) {
                checkSave(kirk5FuseKey16.size == 16, SaveErrorCode.INVALID_INPUT)
            }
            hash2Bytes = sdHashKey2_16.copyOf()
            hash3Bytes = sdHashKey3_16.copyOf()
            hash4Bytes = sdHashKey4_16.copyOf()
            hash5Bytes = sdHashKey5_16.copyOf()
            hash6Bytes = sdHashKey6_16.copyOf()
            hash7Bytes = sdHashKey7_16.copyOf()
            kirk5Bytes = kirk5FuseKey16?.copyOf()
        } catch (t: Throwable) {
            kirk7Map.values.forEach { it.fill(0) }
            kirk7Map.clear()
            throw t
        }
    }

    fun kirk7Key(seed: Int): ByteArray =
        kirk7Map[seed]?.copyOf() ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)

    val sdHashKey2_16: ByteArray get() = hash2Bytes.copyOf()
    val sdHashKey3_16: ByteArray get() = hash3Bytes.copyOf()
    val sdHashKey4_16: ByteArray get() = hash4Bytes.copyOf()
    val sdHashKey5_16: ByteArray get() = hash5Bytes.copyOf()
    val sdHashKey6_16: ByteArray get() = hash6Bytes.copyOf()
    val sdHashKey7_16: ByteArray get() = hash7Bytes.copyOf()
    val kirk5FuseKey16: ByteArray? get() = kirk5Bytes?.copyOf()
    val hasKirk5FuseKey: Boolean get() = kirk5Bytes != null

    fun clear() {
        kirk7Map.values.forEach { it.fill(0) }
        hash2Bytes.fill(0)
        hash3Bytes.fill(0)
        hash4Bytes.fill(0)
        hash5Bytes.fill(0)
        hash6Bytes.fill(0)
        hash7Bytes.fill(0)
        kirk5Bytes?.fill(0)
        kirk5Bytes = null
    }

    fun withoutKirk5FuseKey(): PortableCryptoKeys {
        val copiedKirk7 = LinkedHashMap<Int, ByteArray>(kirk7Map.size)
        var h2: ByteArray? = null
        var h3: ByteArray? = null
        var h4: ByteArray? = null
        var h5: ByteArray? = null
        var h6: ByteArray? = null
        var h7: ByteArray? = null
        return try {
            for ((seed, raw) in kirk7Map) {
                copiedKirk7[seed] = raw.copyOf()
            }
            h2 = hash2Bytes.copyOf()
            h3 = hash3Bytes.copyOf()
            h4 = hash4Bytes.copyOf()
            h5 = hash5Bytes.copyOf()
            h6 = hash6Bytes.copyOf()
            h7 = hash7Bytes.copyOf()
            PortableCryptoKeys(
                kirk7Keys = copiedKirk7,
                sdHashKey2_16 = h2,
                sdHashKey3_16 = h3,
                sdHashKey4_16 = h4,
                sdHashKey5_16 = h5,
                sdHashKey6_16 = h6,
                sdHashKey7_16 = h7,
                kirk5FuseKey16 = null,
            )
        } finally {
            copiedKirk7.values.forEach { it.fill(0) }
            copiedKirk7.clear()
            h2?.fill(0)
            h3?.fill(0)
            h4?.fill(0)
            h5?.fill(0)
            h6?.fill(0)
            h7?.fill(0)
        }
    }

    fun toCompactBinaryBundle(includeKirk5: Boolean = true): ByteArray {
        val k5 = if (includeKirk5) kirk5Bytes else null
        val totalSize = 8 + (REQUIRED_KIRK7_SEEDS.size * 16) + (6 * 16) + (if (k5 != null) 16 else 0)
        val out = ByteArray(totalSize)
        COMPACT_BUNDLE_MAGIC.toByteArray(StandardCharsets.US_ASCII).copyInto(out, 0)
        var pos = 8
        for (seed in REQUIRED_KIRK7_SEEDS) {
            val keyBytes = kirk7Map[seed] ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            keyBytes.copyInto(out, pos)
            pos += 16
        }
        hash2Bytes.copyInto(out, pos); pos += 16
        hash3Bytes.copyInto(out, pos); pos += 16
        hash4Bytes.copyInto(out, pos); pos += 16
        hash5Bytes.copyInto(out, pos); pos += 16
        hash6Bytes.copyInto(out, pos); pos += 16
        hash7Bytes.copyInto(out, pos); pos += 16
        k5?.copyInto(out, pos)
        return out
    }

    override fun toString(): String =
        "PortableCryptoKeys(kirk7Count=${kirk7Map.size}, hasKirk5FuseKey=${kirk5Bytes != null}, secrets=[REDACTED])"

    companion object {
        val REQUIRED_KIRK7_SEEDS = intArrayOf(
            0x03, 0x04, 0x05, 0x0C, 0x0D, 0x0E, 0x10, 0x11, 0x12, 0x53, 0x57, 0x64,
        )
        const val COMPACT_BUNDLE_MAGIC = "CDKKIRK1"
        const val MAX_BUNDLE_BYTES = 64 * 1024

        private const val RAW_BUNDLE_NO_KIRK5_BYTES = 18 * 16 // 288
        private const val RAW_BUNDLE_WITH_KIRK5_BYTES = 19 * 16 // 304
        private const val MAGIC_BUNDLE_NO_KIRK5_BYTES = 8 + RAW_BUNDLE_NO_KIRK5_BYTES // 296
        private const val MAGIC_BUNDLE_WITH_KIRK5_BYTES = 8 + RAW_BUNDLE_WITH_KIRK5_BYTES // 312

        private val REQUIRED_KIRK7_SEED_SET: Set<Int> = REQUIRED_KIRK7_SEEDS.toSet()

        private val KIRK7_NAMED_REGEX = Regex(
            """^kirk7(?:_(?:0x)?([0-9a-f]{1,2})|\s*\[(?:0x)?([0-9a-f]{1,2})\])$""",
        )
        private val KIRK7_BARE_SEED_REGEX = Regex("""^(?:0x)?([0-9a-f]{1,2})$""")

        fun fromKirkBundle(bundleBytes: ByteArray, fuseId16: ByteArray? = null): PortableCryptoKeys {
            checkSave(bundleBytes.isNotEmpty() && bundleBytes.size <= MAX_BUNDLE_BYTES, SaveErrorCode.INVALID_INPUT)
            if (fuseId16 != null) {
                checkSave(fuseId16.size == 16, SaveErrorCode.INVALID_INPUT)
            }

            if (startsWithMagic(bundleBytes)) {
                checkSave(
                    bundleBytes.size == MAGIC_BUNDLE_NO_KIRK5_BYTES ||
                        bundleBytes.size == MAGIC_BUNDLE_WITH_KIRK5_BYTES,
                    SaveErrorCode.INVALID_INPUT,
                )
                return parseBinarySlots(
                    bundleBytes = bundleBytes,
                    startOffset = 8,
                    hasEmbeddedKirk5 = bundleBytes.size == MAGIC_BUNDLE_WITH_KIRK5_BYTES,
                    fuseId16 = fuseId16,
                )
            }

            if ((bundleBytes.size == RAW_BUNDLE_NO_KIRK5_BYTES || bundleBytes.size == RAW_BUNDLE_WITH_KIRK5_BYTES) &&
                !looksLikeStructuredTextBundle(bundleBytes)
            ) {
                return parseBinarySlots(
                    bundleBytes = bundleBytes,
                    startOffset = 0,
                    hasEmbeddedKirk5 = bundleBytes.size == RAW_BUNDLE_WITH_KIRK5_BYTES,
                    fuseId16 = fuseId16,
                )
            }

            return parseStructuredTextBundle(bundleBytes, fuseId16)
        }

        private fun looksLikeStructuredTextBundle(bytes: ByteArray): Boolean {
            if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) {
                return true
            }
            if (bytes.size >= 2 &&
                ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                    (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
            ) {
                return true
            }
            if (bytes.isEmpty()) return false
            for (raw in bytes) {
                if (raw == 0.toByte()) return false
            }

            val chars = try {
                decodeCharsetCharsStrict(bytes, 0, bytes.size, StandardCharsets.UTF_8)
            } catch (_: SaveKitException) {
                return false
            }

            return try {
                for (ch in chars) {
                    val code = ch.code
                    val isDisallowedControl =
                        (code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r' && ch != '\u000B' && ch != '\u000C') ||
                            code == 0x7F ||
                            code in 0x80..0x9F
                    if (isDisallowedControl) return false
                }
                true
            } finally {
                chars.fill('\u0000')
            }
        }

        private fun startsWithMagic(buf: ByteArray): Boolean {
            if (buf.size < COMPACT_BUNDLE_MAGIC.length) return false
            for (i in COMPACT_BUNDLE_MAGIC.indices) {
                if ((buf[i].toInt() and 0xFF) != COMPACT_BUNDLE_MAGIC[i].code) return false
            }
            return true
        }

        private fun parseBinarySlots(
            bundleBytes: ByteArray,
            startOffset: Int,
            hasEmbeddedKirk5: Boolean,
            fuseId16: ByteArray?,
        ): PortableCryptoKeys {
            val kirk7Map = LinkedHashMap<Int, ByteArray>(REQUIRED_KIRK7_SEEDS.size)
            val sdHashes = ArrayList<ByteArray>(6)
            var bundleKirk5: ByteArray? = null
            try {
                var pos = startOffset
                for (seed in REQUIRED_KIRK7_SEEDS) {
                    kirk7Map[seed] = bundleBytes.copyOfRange(pos, pos + 16)
                    pos += 16
                }
                repeat(6) {
                    sdHashes += bundleBytes.copyOfRange(pos, pos + 16)
                    pos += 16
                }
                if (hasEmbeddedKirk5) {
                    bundleKirk5 = bundleBytes.copyOfRange(pos, pos + 16)
                }
                val effectiveKirk5 = fuseId16 ?: bundleKirk5
                return PortableCryptoKeys(
                    kirk7Keys = kirk7Map,
                    sdHashKey2_16 = sdHashes[0],
                    sdHashKey3_16 = sdHashes[1],
                    sdHashKey4_16 = sdHashes[2],
                    sdHashKey5_16 = sdHashes[3],
                    sdHashKey6_16 = sdHashes[4],
                    sdHashKey7_16 = sdHashes[5],
                    kirk5FuseKey16 = effectiveKirk5,
                )
            } finally {
                kirk7Map.values.forEach { it.fill(0) }
                sdHashes.forEach { it.fill(0) }
                bundleKirk5?.fill(0)
            }
        }

        private fun <K> putOrVerifyEqual(
            map: MutableMap<K, ByteArray>,
            key: K,
            decoded: ByteArray,
        ) {
            val existing = map[key]
            if (existing == null) {
                map[key] = decoded
                return
            }
            val matches = MessageDigest.isEqual(existing, decoded)
            decoded.fill(0)
            if (!matches) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }
        }

        private fun parseStructuredTextBundle(
            bundleBytes: ByteArray,
            fuseId16: ByteArray?,
        ): PortableCryptoKeys {
            val textChars = decodeBundleCharsStrict(bundleBytes)
            val parsedAllKirk7 = LinkedHashMap<Int, ByteArray>(REQUIRED_KIRK7_SEEDS.size)
            val parsedSdHashes = LinkedHashMap<Int, ByteArray>(6)
            val parsedKirk5 = LinkedHashMap<Int, ByteArray>(1)

            try {
                var cursor = 0
                val totalChars = textChars.size
                while (cursor < totalChars) {
                    val lineStartRaw = cursor
                    while (cursor < totalChars && textChars[cursor] != '\n' && textChars[cursor] != '\r') {
                        cursor++
                    }
                    val lineEndRaw = cursor
                    if (cursor < totalChars) {
                        if (textChars[cursor] == '\r' && cursor + 1 < totalChars && textChars[cursor + 1] == '\n') {
                            cursor += 2
                        } else {
                            cursor += 1
                        }
                    }

                    var start = lineStartRaw
                    var end = lineEndRaw
                    if (start < end && textChars[start] == '\uFEFF') {
                        start++
                    }
                    start = trimStartIndex(textChars, start, end)
                    end = trimEndIndex(textChars, start, end)
                    if (start >= end) continue
                    if (textChars[start] == '#' ||
                        textChars[start] == ';' ||
                        (start + 1 < end && textChars[start] == '/' && textChars[start + 1] == '/')
                    ) {
                        continue
                    }

                    end = findInlineCommentCut(textChars, start, end)
                    start = trimStartIndex(textChars, start, end)
                    end = trimEndIndex(textChars, start, end)
                    if (start >= end) continue
                    if (textChars[start] == '[' && textChars[end - 1] == ']') continue

                    var eqIdx = -1
                    for (i in start until end) {
                        if (textChars[i] == '=') {
                            eqIdx = i
                            break
                        }
                    }

                    var leftStart: Int
                    var leftEnd: Int
                    val rightStart: Int
                    val rightEnd: Int
                    if (eqIdx >= 0) {
                        checkSave(eqIdx > start, SaveErrorCode.INVALID_INPUT)
                        leftStart = trimStartIndex(textChars, start, eqIdx)
                        leftEnd = trimEndIndex(textChars, leftStart, eqIdx)
                        rightStart = trimStartIndex(textChars, eqIdx + 1, end)
                        rightEnd = trimEndIndex(textChars, rightStart, end)
                    } else {
                        var wsIdx = -1
                        for (i in start until end) {
                            if (textChars[i] == ' ' || textChars[i] == '\t') {
                                wsIdx = i
                                break
                            }
                        }
                        checkSave(wsIdx > start, SaveErrorCode.INVALID_INPUT)
                        leftStart = trimStartIndex(textChars, start, wsIdx)
                        leftEnd = trimEndIndex(textChars, leftStart, wsIdx)
                        if (leftEnd > leftStart && textChars[leftEnd - 1] == ':') {
                            leftEnd = trimEndIndex(textChars, leftStart, leftEnd - 1)
                        }
                        rightStart = trimStartIndex(textChars, wsIdx + 1, end)
                        rightEnd = trimEndIndex(textChars, rightStart, end)
                    }
                    checkSave(leftStart < leftEnd && rightStart < rightEnd, SaveErrorCode.INVALID_INPUT)

                    val leftLen = leftEnd - leftStart
                    if (leftLen > 32) continue
                    val lowerLeft = asciiLowercaseString(textChars, leftStart, leftLen)

                    val sdHashIdx = resolveSdHashKeyIndex(lowerLeft)
                    if (sdHashIdx != null) {
                        val decoded = decodeFixed16BytesStrictFromChars(textChars, rightStart, rightEnd)
                        putOrVerifyEqual(parsedSdHashes, sdHashIdx, decoded)
                        continue
                    }

                    if (lowerLeft == "kirk5_fuse_key" || lowerLeft == "kirk5_key" || lowerLeft == "fuse_key") {
                        val decoded = decodeFixed16BytesStrictFromChars(textChars, rightStart, rightEnd)
                        putOrVerifyEqual(parsedKirk5, 0, decoded)
                        continue
                    }

                    val namedMatch = KIRK7_NAMED_REGEX.matchEntire(lowerLeft)
                    val bareMatch = if (namedMatch == null) KIRK7_BARE_SEED_REGEX.matchEntire(lowerLeft) else null
                    val seedHex = when {
                        namedMatch != null -> namedMatch.groupValues[1].ifEmpty { namedMatch.groupValues[2] }
                        bareMatch != null -> bareMatch.groupValues[1]
                        else -> null
                    }
                    if (seedHex != null) {
                        val seed = seedHex.toInt(16)
                        if (seed in REQUIRED_KIRK7_SEED_SET || namedMatch != null) {
                            val decoded = decodeFixed16BytesStrictFromChars(textChars, rightStart, rightEnd)
                            putOrVerifyEqual(parsedAllKirk7, seed, decoded)
                        } else {
                            val decoded = decodeFixed16BytesFromChars(textChars, rightStart, rightEnd)
                            if (decoded != null) {
                                putOrVerifyEqual(parsedAllKirk7, seed, decoded)
                            } else if (seed in parsedAllKirk7) {
                                throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                            }
                        }
                    }
                }

                checkSave(
                    REQUIRED_KIRK7_SEEDS.all { it in parsedAllKirk7 } &&
                        (2..7).all { it in parsedSdHashes },
                    SaveErrorCode.INVALID_INPUT,
                )

                val effectiveKirk5 = fuseId16 ?: parsedKirk5[0]
                return PortableCryptoKeys(
                    kirk7Keys = parsedAllKirk7,
                    sdHashKey2_16 = parsedSdHashes.getValue(2),
                    sdHashKey3_16 = parsedSdHashes.getValue(3),
                    sdHashKey4_16 = parsedSdHashes.getValue(4),
                    sdHashKey5_16 = parsedSdHashes.getValue(5),
                    sdHashKey6_16 = parsedSdHashes.getValue(6),
                    sdHashKey7_16 = parsedSdHashes.getValue(7),
                    kirk5FuseKey16 = effectiveKirk5,
                )
            } finally {
                textChars.fill('\u0000')
                parsedAllKirk7.values.forEach { it.fill(0) }
                parsedSdHashes.values.forEach { it.fill(0) }
                parsedKirk5.values.forEach { it.fill(0) }
            }
        }

        private fun asciiLowercaseString(chars: CharArray, start: Int, len: Int): String {
            val out = CharArray(len)
            return try {
                for (i in 0 until len) {
                    val c = chars[start + i]
                    out[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
                }
                String(out)
            } finally {
                out.fill('\u0000')
            }
        }

        private fun resolveSdHashKeyIndex(lowerName: String): Int? = when (lowerName) {
            "sd_hash_key_2", "sd_hash_key2", "sdhashkey2", "sdhashkey_2", "hash198c" -> 2
            "sd_hash_key_3", "sd_hash_key3", "sdhashkey3", "sdhashkey_3", "key199c" -> 3
            "sd_hash_key_4", "sd_hash_key4", "sdhashkey4", "sdhashkey_4", "key19ac" -> 4
            "sd_hash_key_5", "sd_hash_key5", "sdhashkey5", "sdhashkey_5", "hash19bc" -> 5
            "sd_hash_key_6", "sd_hash_key6", "sdhashkey6", "sdhashkey_6", "key19cc" -> 6
            "sd_hash_key_7", "sd_hash_key7", "sdhashkey7", "sdhashkey_7", "key19dc" -> 7
            else -> null
        }

        private fun decodeBundleCharsStrict(rawBytes: ByteArray): CharArray {
            if (rawBytes.size >= 2 && rawBytes[0] == 0xFF.toByte() && rawBytes[1] == 0xFE.toByte()) {
                checkSave(rawBytes.size >= 4 && (rawBytes.size - 2) % 2 == 0, SaveErrorCode.INVALID_INPUT)
                return decodeCharsetCharsStrict(rawBytes, 2, rawBytes.size - 2, StandardCharsets.UTF_16LE)
            }
            if (rawBytes.size >= 2 && rawBytes[0] == 0xFE.toByte() && rawBytes[1] == 0xFF.toByte()) {
                checkSave(rawBytes.size >= 4 && (rawBytes.size - 2) % 2 == 0, SaveErrorCode.INVALID_INPUT)
                return decodeCharsetCharsStrict(rawBytes, 2, rawBytes.size - 2, StandardCharsets.UTF_16BE)
            }
            val offset = if (rawBytes.size >= 3 &&
                rawBytes[0] == 0xEF.toByte() &&
                rawBytes[1] == 0xBB.toByte() &&
                rawBytes[2] == 0xBF.toByte()
            ) {
                3
            } else {
                0
            }
            checkSave(offset < rawBytes.size, SaveErrorCode.INVALID_INPUT)
            for (i in offset until rawBytes.size) {
                if (rawBytes[i] == 0.toByte()) {
                    throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                }
            }
            return decodeCharsetCharsStrict(rawBytes, offset, rawBytes.size - offset, StandardCharsets.UTF_8)
        }

        private fun decodeCharsetCharsStrict(
            bytes: ByteArray,
            offset: Int,
            length: Int,
            charset: Charset,
        ): CharArray {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val maxChars = maxOf(1, ceil(length * decoder.maxCharsPerByte().toDouble()).toInt())
            val backing = CharArray(maxChars)
            val outBuf = CharBuffer.wrap(backing)
            val inBuf = ByteBuffer.wrap(bytes, offset, length)
            return try {
                val cr = decoder.decode(inBuf, outBuf, true)
                if (cr.isError || cr.isOverflow) {
                    throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                }
                val flushCr = decoder.flush(outBuf)
                if (flushCr.isError || flushCr.isOverflow) {
                    throw SaveKitException(SaveErrorCode.INVALID_INPUT)
                }
                backing.copyOf(outBuf.position())
            } catch (e: CharacterCodingException) {
                throw SaveKitException(SaveErrorCode.INVALID_INPUT, cause = e)
            } finally {
                backing.fill('\u0000')
                decoder.reset()
            }
        }

        private fun trimStartIndex(chars: CharArray, start: Int, end: Int): Int {
            var i = start
            while (i < end && chars[i].isWhitespace()) i++
            return i
        }

        private fun trimEndIndex(chars: CharArray, start: Int, end: Int): Int {
            var i = end
            while (i > start && chars[i - 1].isWhitespace()) i--
            return i
        }

        private fun findInlineCommentCut(chars: CharArray, start: Int, end: Int): Int {
            for (i in start until end) {
                val ch = chars[i]
                if (ch == ';' || ch == '#') return i
                if (ch == '/' && i + 1 < end && chars[i + 1] == '/') return i
            }
            return end
        }

        private fun decodeFixed16BytesStrictFromChars(chars: CharArray, start: Int, end: Int): ByteArray =
            decodeFixed16BytesFromChars(chars, start, end) ?: throw SaveKitException(SaveErrorCode.INVALID_INPUT)

        private fun decodeFixed16BytesFromChars(chars: CharArray, start: Int, end: Int): ByteArray? {
            var uStart = trimStartIndex(chars, start, end)
            var uEnd = trimEndIndex(chars, uStart, end)
            if (uEnd - uStart >= 2 &&
                ((chars[uStart] == '{' && chars[uEnd - 1] == '}') ||
                    (chars[uStart] == '[' && chars[uEnd - 1] == ']'))
            ) {
                uStart = trimStartIndex(chars, uStart + 1, uEnd - 1)
                uEnd = trimEndIndex(chars, uStart, uEnd - 1)
            }
            if (uStart >= uEnd) return null

            var hasComma = false
            for (i in uStart until uEnd) {
                if (chars[i] == ',') {
                    hasComma = true
                    break
                }
            }

            val scratch = CharArray(32)
            var scratchLen = 0
            return try {
                if (hasComma) {
                    var segStart = uStart
                    while (true) {
                        var commaIdx = -1
                        for (k in segStart until uEnd) {
                            if (chars[k] == ',') {
                                commaIdx = k
                                break
                            }
                        }
                        val isLastPart = commaIdx < 0
                        val segEnd = if (isLastPart) uEnd else commaIdx
                        var tStart = trimStartIndex(chars, segStart, segEnd)
                        val tEnd = trimEndIndex(chars, tStart, segEnd)
                        if (tStart >= tEnd) {
                            if (isLastPart && scratchLen > 0) break
                            return null
                        }
                        if (tEnd - tStart >= 2 &&
                            chars[tStart] == '0' &&
                            (chars[tStart + 1] == 'x' || chars[tStart + 1] == 'X')
                        ) {
                            tStart = trimStartIndex(chars, tStart + 2, tEnd)
                        }
                        val hexLen = tEnd - tStart
                        if (hexLen <= 0) return null
                        for (k in tStart until tEnd) {
                            if (!isHexDigit(chars[k])) return null
                        }
                        if (hexLen == 1) {
                            if (scratchLen + 2 > 32) return null
                            scratch[scratchLen++] = '0'
                            scratch[scratchLen++] = chars[tStart]
                        } else if (hexLen % 2 == 0) {
                            if (scratchLen + hexLen > 32) return null
                            for (k in tStart until tEnd) {
                                scratch[scratchLen++] = chars[k]
                            }
                        } else {
                            return null
                        }
                        if (isLastPart) break
                        segStart = commaIdx + 1
                    }
                } else {
                    var i = uStart
                    while (i < uEnd) {
                        val ch = chars[i]
                        if (ch == '0' && i + 1 < uEnd && (chars[i + 1] == 'x' || chars[i + 1] == 'X')) {
                            i += 2
                            continue
                        }
                        if (ch == ' ' || ch == '\t' || ch == ':' || ch == '-') {
                            i++
                            continue
                        }
                        if (!isHexDigit(ch)) return null
                        if (scratchLen >= 32) return null
                        scratch[scratchLen++] = ch
                        i++
                    }
                }

                if (scratchLen != 32) return null
                ByteArray(16) { idx ->
                    val hi = hexNibble(scratch[idx * 2])
                    val lo = hexNibble(scratch[idx * 2 + 1])
                    ((hi shl 4) or lo).toByte()
                }
            } finally {
                scratch.fill('\u0000')
            }
        }

        private fun isHexDigit(ch: Char): Boolean =
            ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

        private fun hexNibble(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
        }
    }
}

data class PortableListedFileInfo(
    val slotIndex: Int,
    val fileName: String,
    val hasNonZeroMac: Boolean,
    val existsOnDisk: Boolean,
    val sizeOnDiskBytes: Long,
    val isPgdContainer: Boolean,
)

data class PortableSaveInspection(
    val title: String?,
    val subTitle: String?,
    val detail: String?,
    val savedataDirectory: String?,
    val dataMode: Int,
    val sfoMacSubMode: Int,
    val requiresGameKey: Boolean,
    val isConsoleFuseBound: Boolean,
    val hasSavedataFileList: Boolean,
    val hasSavedataParams: Boolean,
    val hasPgdFiles: Boolean,
    val pgdFileNames: List<String>,
    val listedFiles: List<PortableListedFileInfo>,
)

object PsvVmpVmeAndPortableEngine {
    const val VMP_TOTAL_BYTES = 131_200
    const val VMP_PAYLOAD_OFFSET = 0x80
    const val PSV_TYPE_CLASSIC_1 = 1
    const val PSV_TYPE_CLASSIC_2 = 2
    const val PSV_TYPE1_DATA_OFFSET = 0x84
    const val PSV_TYPE2_MAIN_DIR_OFFSET = 0x64
    const val PSV_TYPE2_MAIN_DIR_BYTES = 0x38
    const val PSV_TYPE2_FILE_INFO_OFFSET = 0x9C
    const val PSV_TYPE2_FILE_INFO_BYTES = 0x3C

    const val VME_SEGMENT_BYTES = 16_384
    const val VME_DATA_SEGMENTS = 528
    const val VM2_EXACT_BYTES = VME_DATA_SEGMENTS.toLong() * VME_SEGMENT_BYTES
    const val VME_EXACT_BYTES = (VME_DATA_SEGMENTS + 1L) * VME_SEGMENT_BYTES
    const val VME_FOOTER_HASHES_BYTES = VME_DATA_SEGMENTS * 20

    const val PORTABLE_FILE_LIST_ENTRIES = 99
    const val PORTABLE_FILE_LIST_ENTRY_BYTES = 32
    const val PORTABLE_FILE_LIST_TOTAL_BYTES = PORTABLE_FILE_LIST_ENTRIES * PORTABLE_FILE_LIST_ENTRY_BYTES
    const val PORTABLE_SAVEDATA_PARAMS_BYTES = 128

    private const val VMP_MAGIC = "\u0000PMV"
    private const val PSV_MAGIC = "\u0000VSP"
    private const val PGD_MAGIC = "\u0000PGD"
    private const val MCFS_SUPERBLOCK_SUFFIX = " Memory Card Format "

    // =========================================================================
    // 1. VMP (131,200 B, "\0PMV")
    // =========================================================================

    fun extractVmpToMcr(vmpBytes: ByteArray): ByteArray {
        checkSave(vmpBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        checkSave(
            vmpBytes.size == VMP_TOTAL_BYTES && startsWithAscii(vmpBytes, 0, VMP_MAGIC),
            SaveErrorCode.INVALID_FORMAT,
        )
        val dataOffset = ByteBuffer.wrap(vmpBytes).order(LITTLE_ENDIAN).getInt(0x04)
        checkSave(dataOffset == VMP_PAYLOAD_OFFSET, SaveErrorCode.CORRUPT_HEADER)
        checkSave(
            vmpBytes[VMP_PAYLOAD_OFFSET] == 'M'.code.toByte() &&
                vmpBytes[VMP_PAYLOAD_OFFSET + 1] == 'C'.code.toByte(),
            SaveErrorCode.CORRUPT_HEADER,
        )
        return vmpBytes.copyOfRange(VMP_PAYLOAD_OFFSET, VMP_TOTAL_BYTES)
    }

    fun createAndSignVmp(
        mcrBytes: ByteArray,
        key16: ByteArray,
        iv16: ByteArray,
        deterministicHeaderSalt20: ByteArray? = null,
    ): ByteArray {
        checkSave(
            mcrBytes.size == Classic1CardEngine.CARD_RAW_BYTES &&
                mcrBytes[0] == 'M'.code.toByte() &&
                mcrBytes[1] == 'C'.code.toByte(),
            SaveErrorCode.INVALID_FORMAT,
        )
        validateSymmetricKeyAndIv(key16, iv16, deterministicHeaderSalt20)

        val out = ByteArray(VMP_TOTAL_BYTES)
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        VMP_MAGIC.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        buf.putInt(0x04, VMP_PAYLOAD_OFFSET)
        buf.putInt(0x08, 0x0000000C)

        val headerSalt = deterministicHeaderSalt20?.copyOf() ?: ByteArray(20).also(SecureRandom()::nextBytes)
        try {
            headerSalt.copyInto(out, 0x0C)
            mcrBytes.copyInto(out, VMP_PAYLOAD_OFFSET)
            val sig20 = computeClassic1ContainerHmac(
                containerWithZeroedSig = out,
                headerSalt20 = headerSalt,
                key16 = key16,
                iv16 = iv16,
            )
            try {
                sig20.copyInto(out, 0x20)
            } finally {
                sig20.fill(0)
            }
            return out
        } finally {
            headerSalt.fill(0)
        }
    }

    fun verifyVmp(vmpBytes: ByteArray, key16: ByteArray, iv16: ByteArray): Boolean {
        checkSave(vmpBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        extractVmpToMcr(vmpBytes)
        validateSymmetricKeyAndIv(key16, iv16, null)
        val headerSalt = vmpBytes.copyOfRange(0x0C, 0x20)
        val storedSig = vmpBytes.copyOfRange(0x20, 0x34)
        val workCopy = vmpBytes.copyOf()
        workCopy.fill(0, 0x20, 0x34)
        return try {
            val expectedSig = computeClassic1ContainerHmac(workCopy, headerSalt, key16, iv16)
            try {
                MessageDigest.isEqual(storedSig, expectedSig)
            } finally {
                expectedSig.fill(0)
            }
        } finally {
            headerSalt.fill(0)
            storedSig.fill(0)
            workCopy.fill(0)
        }
    }

    // =========================================================================
    // 2. PSV ("\0VSP", Type 1 Classic 1 & Type 2 Classic 2)
    // =========================================================================

    fun inspectPsv(psvBytes: ByteArray): PsvInspection {
        checkSave(psvBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        checkSave(psvBytes.size >= 0x84 && startsWithAscii(psvBytes, 0, PSV_MAGIC), SaveErrorCode.INVALID_FORMAT)
        val buf = ByteBuffer.wrap(psvBytes).order(LITTLE_ENDIAN)
        val saveType = buf.getInt(0x3C)
        return when (saveType) {
            PSV_TYPE_CLASSIC_1 -> {
                val saveSize = buf.getInt(0x40)
                val dataOffset = buf.getInt(0x44)
                checkSave(
                    dataOffset >= PSV_TYPE1_DATA_OFFSET &&
                        saveSize in Classic1CardEngine.BLOCK_BYTES..(15 * Classic1CardEngine.BLOCK_BYTES) &&
                        saveSize % Classic1CardEngine.BLOCK_BYTES == 0 &&
                        dataOffset.toLong() + saveSize <= psvBytes.size.toLong(),
                    SaveErrorCode.CORRUPT_HEADER,
                )
                val saveName = Classic2ContainerTools.readAsciiNullTerminated(psvBytes, 0x64, 20)
                checkSave(saveName.isNotEmpty(), SaveErrorCode.CORRUPT_HEADER)
                SavePathSafety.validateRelative(saveName)
                PsvInspection(
                    saveType = PSV_TYPE_CLASSIC_1,
                    formatKind = SaveFormatKind.PSV_TYPE1,
                    mainName = saveName,
                    fileCount = 1,
                    totalPayloadBytes = saveSize.toLong(),
                    entries = listOf(
                        SaveEntryInfo(
                            relativePath = saveName,
                            sizeBytes = saveSize.toLong(),
                            isProtected = false,
                            isDirectory = false,
                        ),
                    ),
                )
            }
            PSV_TYPE_CLASSIC_2 -> {
                checkSave(psvBytes.size >= PSV_TYPE2_FILE_INFO_OFFSET, SaveErrorCode.CORRUPT_HEADER)
                val numFiles = buf.getInt(0x60)
                checkSave(
                    numFiles in 0..4096 &&
                        PSV_TYPE2_FILE_INFO_OFFSET.toLong() + numFiles.toLong() * PSV_TYPE2_FILE_INFO_BYTES <= psvBytes.size.toLong(),
                    SaveErrorCode.CORRUPT_HEADER,
                )
                val dirName = Classic2ContainerTools.readAsciiNullTerminated(psvBytes, PSV_TYPE2_MAIN_DIR_OFFSET + 0x18, 32)
                Classic2ContainerTools.validateEntryName(dirName)
                val entries = ArrayList<SaveEntryInfo>(numFiles)
                var totalPayload = 0L
                for (i in 0 until numFiles) {
                    val infoPos = PSV_TYPE2_FILE_INFO_OFFSET + i * PSV_TYPE2_FILE_INFO_BYTES
                    val fSize = buf.getInt(infoPos + 0x10)
                    val fOffset = buf.getInt(infoPos + 0x38)
                    val fName = Classic2ContainerTools.readAsciiNullTerminated(psvBytes, infoPos + 0x18, 32)
                    Classic2ContainerTools.validateEntryName(fName)
                    checkSave(
                        fSize >= 0 &&
                            (fSize == 0 || (fOffset >= PSV_TYPE2_FILE_INFO_OFFSET && fOffset.toLong() + fSize <= psvBytes.size.toLong())),
                        SaveErrorCode.CORRUPT_HEADER,
                    )
                    totalPayload += fSize
                    entries.add(SaveEntryInfo("$dirName/$fName", fSize.toLong(), isProtected = false, isDirectory = false))
                }
                PsvInspection(
                    saveType = PSV_TYPE_CLASSIC_2,
                    formatKind = SaveFormatKind.PSV_TYPE2,
                    mainName = dirName,
                    fileCount = numFiles,
                    totalPayloadBytes = totalPayload,
                    entries = entries,
                )
            }
            else -> throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
        }
    }

    fun extractClassic1SaveFromPsv(psvBytes: ByteArray): ByteArray = extractPs1PsvToMcs(psvBytes)

    fun extractClassic2SaveFromPsv(psvBytes: ByteArray): ByteArray = extractPs2PsvToPsu(psvBytes)

    fun extractPs1PsvToMcs(psvBytes: ByteArray): ByteArray {
        val info = inspectPsv(psvBytes)
        checkSave(info.saveType == PSV_TYPE_CLASSIC_1, SaveErrorCode.INVALID_FORMAT)
        val buf = ByteBuffer.wrap(psvBytes).order(LITTLE_ENDIAN)
        val saveSize = buf.getInt(0x40)
        val dataOffset = buf.getInt(0x44)
        checkSave(
            psvBytes[dataOffset] == 'S'.code.toByte() && psvBytes[dataOffset + 1] == 'C'.code.toByte(),
            SaveErrorCode.CORRUPT_HEADER,
        )

        val mcs = ByteArray(Classic1CardEngine.FRAME_BYTES + saveSize)
        mcs[0] = 0x51.toByte()
        ByteBuffer.wrap(mcs).order(LITTLE_ENDIAN).putInt(4, saveSize)
        mcs[8] = 0xFF.toByte()
        mcs[9] = 0xFF.toByte()
        val nameBytes = info.mainName.toByteArray(Charsets.US_ASCII)
        nameBytes.copyInto(mcs, 0x0A, 0, minOf(20, nameBytes.size))
        Classic1CardEngine.updateFrameXor(mcs, 0)
        psvBytes.copyInto(mcs, Classic1CardEngine.FRAME_BYTES, dataOffset, dataOffset + saveSize)
        return mcs
    }

    fun extractPs2PsvToPsu(psvBytes: ByteArray): ByteArray {
        val info = inspectPsv(psvBytes)
        checkSave(info.saveType == PSV_TYPE_CLASSIC_2, SaveErrorCode.INVALID_FORMAT)
        val buf = ByteBuffer.wrap(psvBytes).order(LITTLE_ENDIAN)
        val dirCreated = Classic2Timestamp.decode(psvBytes, PSV_TYPE2_MAIN_DIR_OFFSET)
        val dirModified = Classic2Timestamp.decode(psvBytes, PSV_TYPE2_MAIN_DIR_OFFSET + 0x08)
        val dirMode = buf.getInt(PSV_TYPE2_MAIN_DIR_OFFSET + 0x14) and 0xFFFF

        val files = ArrayList<Classic2SaveFile>(info.fileCount)
        for (i in 0 until info.fileCount) {
            val infoPos = PSV_TYPE2_FILE_INFO_OFFSET + i * PSV_TYPE2_FILE_INFO_BYTES
            val fCreated = Classic2Timestamp.decode(psvBytes, infoPos)
            val fModified = Classic2Timestamp.decode(psvBytes, infoPos + 0x08)
            val fSize = buf.getInt(infoPos + 0x10)
            val fMode = buf.getInt(infoPos + 0x14) and 0xFFFF
            val fName = Classic2ContainerTools.readAsciiNullTerminated(psvBytes, infoPos + 0x18, 32)
            val fPos = buf.getInt(infoPos + 0x38)
            val data = if (fSize == 0) ByteArray(0) else psvBytes.copyOfRange(fPos, fPos + fSize)
            files.add(
                Classic2SaveFile(
                    name = fName,
                    bytes = data,
                    mode = if (fMode == 0) Classic2ContainerTools.DEFAULT_FILE_MODE else fMode,
                    created = fCreated,
                    modified = fModified,
                ),
            )
        }
        val archive = Classic2SaveArchive(
            dirName = info.mainName,
            files = files,
            mode = if (dirMode == 0) Classic2ContainerTools.DEFAULT_DIR_MODE else dirMode,
            created = dirCreated,
            modified = dirModified,
        )
        return Classic2ContainerTools.writePsu(archive)
    }

    fun signPs1Psv(
        mcsBytes: ByteArray,
        key16: ByteArray,
        iv16: ByteArray,
        deterministicHeaderSalt20: ByteArray? = null,
    ): ByteArray {
        Classic1CardEngine.validateMcsBytes(mcsBytes)
        validateSymmetricKeyAndIv(key16, iv16, deterministicHeaderSalt20)
        val saveSize = mcsBytes.size - Classic1CardEngine.FRAME_BYTES
        val saveName = Classic2ContainerTools.readAsciiNullTerminated(mcsBytes, 0x0A, 20)
        checkSave(saveName.isNotEmpty(), SaveErrorCode.INVALID_FORMAT)

        val out = ByteArray(PSV_TYPE1_DATA_OFFSET + saveSize)
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        PSV_MAGIC.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        buf.putInt(0x04, 0)
        buf.putInt(0x38, 0x14)
        buf.putInt(0x3C, PSV_TYPE_CLASSIC_1)
        buf.putInt(0x40, saveSize)
        buf.putInt(0x44, PSV_TYPE1_DATA_OFFSET)
        buf.putInt(0x48, 0x200)
        buf.putInt(0x5C, 0x9003)
        buf.putInt(0x60, saveSize)
        saveName.toByteArray(Charsets.US_ASCII).copyInto(out, 0x64)
        mcsBytes.copyInto(out, PSV_TYPE1_DATA_OFFSET, Classic1CardEngine.FRAME_BYTES, mcsBytes.size)

        signPsvBufferInPlace(out, PSV_TYPE_CLASSIC_1, key16, iv16, deterministicHeaderSalt20)
        return out
    }

    fun signPs2Psv(
        psuBytes: ByteArray,
        ps2Key16: ByteArray,
        iv16: ByteArray,
        deterministicHeaderSalt20: ByteArray? = null,
    ): ByteArray {
        val archive = Classic2ContainerTools.readPsu(psuBytes)
        validateSymmetricKeyAndIv(ps2Key16, iv16, deterministicHeaderSalt20)

        val numFiles = archive.files.size
        val dataStart = PSV_TYPE2_FILE_INFO_OFFSET + numFiles * PSV_TYPE2_FILE_INFO_BYTES
        var totalSize = dataStart.toLong()
        val fileOffsets = IntArray(numFiles)
        val filePayloads = Array(numFiles) { idx ->
            val raw = archive.files[idx].bytes
            fileOffsets[idx] = totalSize.toInt()
            totalSize += raw.size
            checkSave(totalSize <= Classic2ContainerTools.MAX_ANTI_BOMB_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            raw
        }

        val out = ByteArray(totalSize.toInt())
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        PSV_MAGIC.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        buf.putInt(0x04, 0)
        buf.putInt(0x38, 0x2C)
        buf.putInt(0x3C, PSV_TYPE_CLASSIC_2)

        val fileIndexByName = archive.files.withIndex().associate { (i, f) -> f.name.lowercase() to i }
        val iconSysIdx = fileIndexByName["icon.sys"]
        val parsedIconSys = iconSysIdx?.let { idx ->
            runCatching { Classic2McfsEngine.parseIconSys(filePayloads[idx]) }.getOrNull()
        }
        if (iconSysIdx != null) {
            buf.putInt(0x40, fileOffsets[iconSysIdx])
            buf.putInt(0x44, filePayloads[iconSysIdx].size)
        }
        fun putIconRef(posField: Int, sizeField: Int, iconName: String?) {
            if (iconName.isNullOrEmpty()) return
            val idx = fileIndexByName[iconName.lowercase()] ?: return
            buf.putInt(posField, fileOffsets[idx])
            buf.putInt(sizeField, filePayloads[idx].size)
        }
        putIconRef(0x48, 0x4C, parsedIconSys?.normalIconFile)
        putIconRef(0x50, 0x54, parsedIconSys?.copyIconFile)
        putIconRef(0x58, 0x5C, parsedIconSys?.deleteIconFile)
        buf.putInt(0x60, numFiles)

        // Main directory record at +0x64 (56 bytes)
        archive.created.encode().copyInto(out, PSV_TYPE2_MAIN_DIR_OFFSET)
        archive.modified.encode().copyInto(out, PSV_TYPE2_MAIN_DIR_OFFSET + 0x08)
        buf.putInt(PSV_TYPE2_MAIN_DIR_OFFSET + 0x10, numFiles + 2)
        buf.putInt(PSV_TYPE2_MAIN_DIR_OFFSET + 0x14, archive.mode)
        archive.dirName.toByteArray(Charsets.US_ASCII).copyInto(out, PSV_TYPE2_MAIN_DIR_OFFSET + 0x18)

        // File descriptors starting at +0x9C (60 bytes each) + payloads
        for (i in 0 until numFiles) {
            val f = archive.files[i]
            val pos = PSV_TYPE2_FILE_INFO_OFFSET + i * PSV_TYPE2_FILE_INFO_BYTES
            f.created.encode().copyInto(out, pos)
            f.modified.encode().copyInto(out, pos + 0x08)
            buf.putInt(pos + 0x10, filePayloads[i].size)
            buf.putInt(pos + 0x14, f.mode)
            f.name.toByteArray(Charsets.US_ASCII).copyInto(out, pos + 0x18)
            buf.putInt(pos + 0x38, fileOffsets[i])
            filePayloads[i].copyInto(out, fileOffsets[i])
        }

        signPsvBufferInPlace(out, PSV_TYPE_CLASSIC_2, ps2Key16, iv16, deterministicHeaderSalt20)
        return out
    }

    fun verifyPsv(psvBytes: ByteArray, key16: ByteArray, iv16: ByteArray): Boolean {
        checkSave(psvBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val info = inspectPsv(psvBytes)
        validateSymmetricKeyAndIv(key16, iv16, null)
        val headerSalt = psvBytes.copyOfRange(0x08, 0x1C)
        val storedSig = psvBytes.copyOfRange(0x1C, 0x30)
        val workCopy = psvBytes.copyOf()
        workCopy.fill(0, 0x1C, 0x30)
        return try {
            val expected = when (info.saveType) {
                PSV_TYPE_CLASSIC_1 -> computeClassic1ContainerHmac(workCopy, headerSalt, key16, iv16)
                PSV_TYPE_CLASSIC_2 -> computeClassic2PsvHmac(workCopy, headerSalt, key16, iv16)
                else -> throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
            }
            try {
                MessageDigest.isEqual(storedSig, expected)
            } finally {
                expected.fill(0)
            }
        } finally {
            headerSalt.fill(0)
            storedSig.fill(0)
            workCopy.fill(0)
        }
    }

    private fun signPsvBufferInPlace(
        psvOut: ByteArray,
        saveType: Int,
        key16: ByteArray,
        iv16: ByteArray,
        deterministicHeaderSalt20: ByteArray?,
    ) {
        val headerSalt = deterministicHeaderSalt20?.copyOf() ?: ByteArray(20).also(SecureRandom()::nextBytes)
        try {
            headerSalt.copyInto(psvOut, 0x08)
            psvOut.fill(0, 0x1C, 0x30)
            val sig20 = when (saveType) {
                PSV_TYPE_CLASSIC_1 -> computeClassic1ContainerHmac(psvOut, headerSalt, key16, iv16)
                PSV_TYPE_CLASSIC_2 -> computeClassic2PsvHmac(psvOut, headerSalt, key16, iv16)
                else -> throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
            }
            try {
                sig20.copyInto(psvOut, 0x1C)
            } finally {
                sig20.fill(0)
            }
        } finally {
            headerSalt.fill(0)
        }
    }

    // =========================================================================
    // 3. VME (8,667,136 B = 0x844000 = 529 * 16 KiB, no eid_root_key)
    // =========================================================================

    fun encryptVm2ToVme(
        vm2File: File,
        vmeFile: File,
        vmcKey16: ByteArray,
        progress: SaveProgressListener? = null,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        checkSave(vmcKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        val srcPath = SavePathSafety.checked(vm2File)
        val dstPath = SavePathSafety.checked(vmeFile)
        checkSave(srcPath != dstPath, SaveErrorCode.INVALID_INPUT)

        val srcIdentity = SaveFileIdentity.read(vm2File)
        checkSave(srcIdentity.sizeBytes == VM2_EXACT_BYTES, SaveErrorCode.INVALID_FORMAT)

        val keyCopy = vmcKey16.copyOf()
        val zeroIv = IvParameterSpec(ByteArray(16))
        val plainSeg = ByteArray(VME_SEGMENT_BYTES)
        val encSeg = ByteArray(VME_SEGMENT_BYTES)
        val footerPlain = ByteArray(VME_SEGMENT_BYTES)

        try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            val secretKey = SecretKeySpec(keyCopy, "AES")
            val sha1 = MessageDigest.getInstance("SHA-1")

            FileChannel.open(srcPath, READ, NOFOLLOW_LINKS).use { inCh ->
                createNew(vmeFile) { out ->
                    for (seg in 0 until VME_DATA_SEGMENTS) {
                        cancel.check()
                        val bb = ByteBuffer.wrap(plainSeg)
                        var pos = seg.toLong() * VME_SEGMENT_BYTES
                        while (bb.hasRemaining()) {
                            val r = inCh.read(bb, pos)
                            checkSave(r > 0, SaveErrorCode.IO_ERROR)
                            pos += r
                        }
                        if (seg == 0) {
                            val suffix = String(plainSeg, 8, MCFS_SUPERBLOCK_SUFFIX.length, Charsets.US_ASCII)
                            checkSave(suffix == MCFS_SUPERBLOCK_SUFFIX, SaveErrorCode.INVALID_FORMAT)
                        }
                        sha1.reset()
                        val digest = sha1.digest(plainSeg)
                        digest.copyInto(footerPlain, seg * 20)

                        cipher.init(Cipher.ENCRYPT_MODE, secretKey, zeroIv)
                        cipher.doFinal(plainSeg, 0, VME_SEGMENT_BYTES, encSeg, 0)
                        out.write(encSeg)
                        progress?.onProgress((seg + 1L) * VME_SEGMENT_BYTES, VME_EXACT_BYTES)
                    }

                    cipher.init(Cipher.ENCRYPT_MODE, secretKey, zeroIv)
                    cipher.doFinal(footerPlain, 0, VME_SEGMENT_BYTES, encSeg, 0)
                    out.write(encSeg)
                    progress?.onProgress(VME_EXACT_BYTES, VME_EXACT_BYTES)
                }
                checkSave(srcIdentity == SaveFileIdentity.read(vm2File), SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        } finally {
            keyCopy.fill(0)
            plainSeg.fill(0)
            encSeg.fill(0)
            footerPlain.fill(0)
        }
    }

    fun decryptVmeToVm2(
        vmeFile: File,
        vm2File: File,
        vmcKey16: ByteArray,
        progress: SaveProgressListener? = null,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        checkSave(vmcKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        val srcPath = SavePathSafety.checked(vmeFile)
        val dstPath = SavePathSafety.checked(vm2File)
        checkSave(srcPath != dstPath, SaveErrorCode.INVALID_INPUT)

        val srcIdentity = SaveFileIdentity.read(vmeFile)
        checkSave(srcIdentity.sizeBytes == VME_EXACT_BYTES, SaveErrorCode.INVALID_FORMAT)

        val keyCopy = vmcKey16.copyOf()
        val zeroIv = IvParameterSpec(ByteArray(16))
        val encSeg = ByteArray(VME_SEGMENT_BYTES)
        val plainSeg = ByteArray(VME_SEGMENT_BYTES)
        val footerEnc = ByteArray(VME_SEGMENT_BYTES)
        val footerPlain = ByteArray(VME_SEGMENT_BYTES)

        try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            val secretKey = SecretKeySpec(keyCopy, "AES")
            val sha1 = MessageDigest.getInstance("SHA-1")

            FileChannel.open(srcPath, READ, NOFOLLOW_LINKS).use { inCh ->
                // Read and decrypt 16 KiB SHA-1 footer at +0x840000 first
                val footerBb = ByteBuffer.wrap(footerEnc)
                var fPos = VM2_EXACT_BYTES
                while (footerBb.hasRemaining()) {
                    val r = inCh.read(footerBb, fPos)
                    checkSave(r > 0, SaveErrorCode.IO_ERROR)
                    fPos += r
                }
                cipher.init(Cipher.DECRYPT_MODE, secretKey, zeroIv)
                cipher.doFinal(footerEnc, 0, VME_SEGMENT_BYTES, footerPlain, 0)

                // Verify trailing zero padding in decrypted footer to distinguish wrong key early
                for (p in VME_FOOTER_HASHES_BYTES until VME_SEGMENT_BYTES) {
                    if (footerPlain[p] != 0.toByte()) {
                        throw SaveKitException(SaveErrorCode.KEY_MISMATCH)
                    }
                }

                createNew(vm2File) { out ->
                    for (seg in 0 until VME_DATA_SEGMENTS) {
                        cancel.check()
                        val bb = ByteBuffer.wrap(encSeg)
                        var pos = seg.toLong() * VME_SEGMENT_BYTES
                        while (bb.hasRemaining()) {
                            val r = inCh.read(bb, pos)
                            checkSave(r > 0, SaveErrorCode.IO_ERROR)
                            pos += r
                        }
                        cipher.init(Cipher.DECRYPT_MODE, secretKey, zeroIv)
                        cipher.doFinal(encSeg, 0, VME_SEGMENT_BYTES, plainSeg, 0)

                        if (seg == 0) {
                            val suffix = String(plainSeg, 8, MCFS_SUPERBLOCK_SUFFIX.length, Charsets.US_ASCII)
                            if (suffix != MCFS_SUPERBLOCK_SUFFIX) {
                                throw SaveKitException(SaveErrorCode.KEY_MISMATCH)
                            }
                        }

                        sha1.reset()
                        val actualHash = sha1.digest(plainSeg)
                        val expectedHash = footerPlain.copyOfRange(seg * 20, (seg + 1) * 20)
                        checkSave(MessageDigest.isEqual(actualHash, expectedHash), SaveErrorCode.INTEGRITY_FAILED)

                        out.write(plainSeg)
                        progress?.onProgress((seg + 1L) * VME_SEGMENT_BYTES, VM2_EXACT_BYTES)
                    }
                }
                checkSave(srcIdentity == SaveFileIdentity.read(vmeFile), SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        } finally {
            keyCopy.fill(0)
            encSeg.fill(0)
            plainSeg.fill(0)
            footerEnc.fill(0)
            footerPlain.fill(0)
        }
    }

    fun deriveClassic2ImageKeysFromKlicensee(
        klicensee16: ByteArray,
        metaKey16: ByteArray,
        dataKey16: ByteArray,
    ): Classic2DerivedImageKeys {
        checkSave(
            klicensee16.size == 16 && metaKey16.size == 16 && dataKey16.size == 16,
            SaveErrorCode.INVALID_INPUT,
        )
        val klicCopy = klicensee16.copyOf()
        val metaKeyCopy = metaKey16.copyOf()
        val dataKeyCopy = dataKey16.copyOf()
        val zeroIv = ByteArray(16)
        var derivedMeta: ByteArray? = null
        var derivedData: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            val ivSpec = IvParameterSpec(zeroIv)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(metaKeyCopy, "AES"), ivSpec)
            derivedMeta = cipher.doFinal(klicCopy)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dataKeyCopy, "AES"), ivSpec)
            derivedData = cipher.doFinal(klicCopy)
            Classic2DerivedImageKeys(derivedMeta, derivedData)
        } finally {
            klicCopy.fill(0)
            metaKeyCopy.fill(0)
            dataKeyCopy.fill(0)
            zeroIv.fill(0)
            derivedMeta?.fill(0)
            derivedData?.fill(0)
        }
    }

    // =========================================================================
    // 4. Portable SAVEDATA (Modes 0, 1/3/5 + PARAM.SFO MAC Sub-modes 2/4/6)
    // =========================================================================

    fun inspectPortableSave(dir: File): PortableSaveInspection = io {
        val root = SavePathSafety.checked(dir)
        checkSave(Files.isDirectory(root, NOFOLLOW_LINKS), SaveErrorCode.INVALID_INPUT)
        val sfoFile = SavePathSafety.resolve(dir, "PARAM.SFO")
        checkSave(Files.isRegularFile(sfoFile.toPath(), NOFOLLOW_LINKS), SaveErrorCode.INVALID_FORMAT)
        val sfoBytes = readBoundedBytes(sfoFile, 1_048_576)
        val doc = SaveSfoDocument.parse(sfoBytes)
        checkSave(doc.category == "MS", SaveErrorCode.INVALID_FORMAT)

        val rawFileList = doc.raw("SAVEDATA_FILE_LIST")
        if (rawFileList != null) {
            checkSave(rawFileList.size == PORTABLE_FILE_LIST_TOTAL_BYTES, SaveErrorCode.CORRUPT_HEADER)
        }
        val rawParams = doc.raw("SAVEDATA_PARAMS")
        if (rawParams != null) {
            checkSave(rawParams.size == PORTABLE_SAVEDATA_PARAMS_BYTES, SaveErrorCode.CORRUPT_HEADER)
        }

        val modeFlag = rawParams?.get(0)?.toInt()?.and(0xFF) ?: 0
        val (dataMode, sfoSubMode, fuseBound) = decodePortableModeByte(modeFlag, rawParams)

        val listed = mutableListOf<PortableListedFileInfo>()
        val pgdSet = LinkedHashSet<String>()
        if (rawFileList != null) {
            for (slot in 0 until PORTABLE_FILE_LIST_ENTRIES) {
                val off = slot * PORTABLE_FILE_LIST_ENTRY_BYTES
                val fName = Classic2ContainerTools.readAsciiNullTerminated(rawFileList, off, 13)
                if (fName.isEmpty()) continue
                SavePathSafety.validateRelative(fName)
                checkSave('/' !in fName, SaveErrorCode.PATH_TRAVERSAL)
                var nonZeroMac = false
                for (m in 0 until 16) {
                    if (rawFileList[off + 13 + m] != 0.toByte()) {
                        nonZeroMac = true
                        break
                    }
                }
                val f = SavePathSafety.resolve(dir, fName)
                val exists = Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS)
                val fSize = if (exists) SaveFileIdentity.read(f).sizeBytes else 0L
                val isPgd = exists && hasPgdHeader(f, fSize)
                if (isPgd) pgdSet.add(fName)
                listed.add(
                    PortableListedFileInfo(
                        slotIndex = slot,
                        fileName = fName,
                        hasNonZeroMac = nonZeroMac,
                        existsOnDisk = exists,
                        sizeOnDiskBytes = fSize,
                        isPgdContainer = isPgd,
                    ),
                )
            }
        }

        // Also scan top-level files in directory for any unlisted "\0PGD" payloads
        Files.newDirectoryStream(root).use { stream ->
            for (p in stream) {
                checkSave(!Files.isSymbolicLink(p), SaveErrorCode.SYMLINK_REJECTED)
                if (Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    val f = p.toFile()
                    val sz = SaveFileIdentity.read(f).sizeBytes
                    if (hasPgdHeader(f, sz)) {
                        pgdSet.add(f.name)
                    }
                }
            }
        }

        PortableSaveInspection(
            title = doc.title,
            subTitle = doc.subTitle,
            detail = doc.detail,
            savedataDirectory = doc.savedataDirectory,
            dataMode = dataMode,
            sfoMacSubMode = sfoSubMode,
            requiresGameKey = dataMode == 3 || dataMode == 5,
            isConsoleFuseBound = fuseBound,
            hasSavedataFileList = rawFileList != null,
            hasSavedataParams = rawParams != null,
            hasPgdFiles = pgdSet.isNotEmpty(),
            pgdFileNames = pgdSet.toList(),
            listedFiles = listed,
        )
    }

    fun encryptPortableData(
        sourceDir: File,
        destDir: File,
        mode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray? = null,
        protectedFileNames: Set<String> = setOf("DATA.BIN"),
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        checkSave(mode in setOf(0, 1, 3, 5), SaveErrorCode.INVALID_INPUT)
        if (mode == 3 || mode == 5) {
            checkSave(gameKey16 != null, SaveErrorCode.MISSING_KEY)
            checkSave(gameKey16!!.size == 16, SaveErrorCode.INVALID_INPUT)
        } else if (gameKey16 != null) {
            checkSave(gameKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        }

        val srcRoot = SavePathSafety.checked(sourceDir)
        checkSave(Files.isDirectory(srcRoot, NOFOLLOW_LINKS), SaveErrorCode.INVALID_INPUT)
        val dstRoot = prepareFreshOutputDir(srcRoot, destDir)

        val sfoFile = SavePathSafety.resolve(sourceDir, "PARAM.SFO")
        val doc = SaveSfoDocument.parse(readBoundedBytes(sfoFile, 1_048_576))
        checkSave(doc.category == "MS", SaveErrorCode.INVALID_FORMAT)
        checkSave(
            doc.formatOf("SAVEDATA_FILE_LIST") == SaveSfoDocument.FORMAT_UTF8_SPECIAL &&
                doc.formatOf("SAVEDATA_PARAMS") == SaveSfoDocument.FORMAT_UTF8_SPECIAL,
            SaveErrorCode.INVALID_FORMAT,
        )

        val gameKeyCopy = gameKey16?.copyOf()
        val effectiveGameKey = if (mode == 3 || mode == 5) gameKeyCopy else null
        try {
            val sourceFiles = listRegularFilesSorted(sourceDir).filter { it.name != "PARAM.SFO" }
            val fileListBytes = ByteArray(PORTABLE_FILE_LIST_TOTAL_BYTES)
            var listSlot = 0

            for (srcFile in sourceFiles) {
                cancel.check()
                val name = srcFile.name
                val destFile = SavePathSafety.resolve(dstRoot.toFile(), name)
                val shouldEncrypt = mode != 0 && name in protectedFileNames

                if (shouldEncrypt) {
                    checkSave(listSlot < PORTABLE_FILE_LIST_ENTRIES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    val asciiName = name.toByteArray(Charsets.US_ASCII)
                    checkSave(asciiName.size <= 12, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    val plain = readBoundedBytes(srcFile, Classic2ContainerTools.MAX_ANTI_BOMB_BYTES)
                    val (encryptedOnDisk, fileMac16) = try {
                        encryptPortablePayloadAndMac(
                            plain = plain,
                            oddMode = mode,
                            keys = keys,
                            gameKey16 = effectiveGameKey,
                        )
                    } finally {
                        plain.fill(0)
                    }
                    try {
                        createNew(destFile) { out -> out.write(encryptedOnDisk) }
                        val entryOff = listSlot * PORTABLE_FILE_LIST_ENTRY_BYTES
                        asciiName.copyInto(fileListBytes, entryOff)
                        fileMac16.copyInto(fileListBytes, entryOff + 13)
                        listSlot++
                    } finally {
                        fileMac16.fill(0)
                    }
                } else {
                    val raw = readBoundedBytes(srcFile, Classic2ContainerTools.MAX_ANTI_BOMB_BYTES)
                    createNew(destFile) { out -> out.write(raw) }
                    if (mode == 0 && name in protectedFileNames && listSlot < PORTABLE_FILE_LIST_ENTRIES) {
                        val asciiName = name.toByteArray(Charsets.US_ASCII)
                        if (asciiName.size <= 12) {
                            asciiName.copyInto(fileListBytes, listSlot * PORTABLE_FILE_LIST_ENTRY_BYTES)
                            listSlot++
                        }
                    }
                }
            }

            doc.setRawFixed("SAVEDATA_FILE_LIST", fileListBytes)
            val paramsBytes = buildPortableSavedataParams(
                doc = doc,
                oddMode = mode,
                keys = keys,
            )
            try {
                doc.setRawFixed("SAVEDATA_PARAMS", paramsBytes)
            } finally {
                paramsBytes.fill(0)
            }

            val destSfo = SavePathSafety.resolve(dstRoot.toFile(), "PARAM.SFO")
            createNew(destSfo) { out -> out.write(doc.toBytes()) }
        } finally {
            gameKeyCopy?.fill(0)
        }
    }

    fun decryptPortableData(
        sourceDir: File,
        destDir: File,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray? = null,
        requireFuseKeyVerification: Boolean = false,
        cancel: SaveCancellationToken = SaveCancellationToken { false },
    ) = io {
        val inspection = inspectPortableSave(sourceDir)
        if (inspection.hasPgdFiles) {
            throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT, detail = "PGD DRM container detected in SAVEDATA.")
        }
        val oddMode = inspection.dataMode
        if (oddMode == 3 || oddMode == 5) {
            checkSave(gameKey16 != null, SaveErrorCode.MISSING_KEY)
            checkSave(gameKey16!!.size == 16, SaveErrorCode.INVALID_INPUT)
        } else if (gameKey16 != null) {
            checkSave(gameKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        }
        if (oddMode == 0 && requireFuseKeyVerification) {
            if (!keys.hasKirk5FuseKey) {
                throw SaveKitException(SaveErrorCode.MISSING_KEY)
            }
            throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
        }

        val srcRoot = SavePathSafety.checked(sourceDir)
        val dstRoot = prepareFreshOutputDir(srcRoot, destDir)

        val sfoFile = SavePathSafety.resolve(sourceDir, "PARAM.SFO")
        val doc = SaveSfoDocument.parse(readBoundedBytes(sfoFile, 1_048_576))
        val rawFileList = doc.raw("SAVEDATA_FILE_LIST")
        val rawParams = doc.raw("SAVEDATA_PARAMS")

        val gameKeyCopy = gameKey16?.copyOf()
        val effectiveGameKey = if (oddMode == 3 || oddMode == 5) gameKeyCopy else null
        val expectedMacsByFile = LinkedHashMap<String, ByteArray>()
        try {
            if (oddMode != 0) {
                checkSave(
                    rawParams != null && rawParams.size == PORTABLE_SAVEDATA_PARAMS_BYTES &&
                        rawFileList != null && rawFileList.size == PORTABLE_FILE_LIST_TOTAL_BYTES,
                    SaveErrorCode.CORRUPT_HEADER,
                )
                verifyPortableSavedataParams(
                    doc = doc,
                    storedParams128 = rawParams!!,
                    oddMode = oddMode,
                    isFuseBound = inspection.isConsoleFuseBound,
                    keys = keys,
                    requireFuseKeyVerification = requireFuseKeyVerification,
                )
            }

            if (rawFileList != null && oddMode != 0) {
                for (info in inspection.listedFiles) {
                    if (info.hasNonZeroMac) {
                        val off = info.slotIndex * PORTABLE_FILE_LIST_ENTRY_BYTES + 13
                        expectedMacsByFile[info.fileName] = rawFileList.copyOfRange(off, off + 16)
                    }
                }
            }

            for (srcFile in listRegularFilesSorted(sourceDir)) {
                cancel.check()
                val name = srcFile.name
                val destFile = SavePathSafety.resolve(dstRoot.toFile(), name)
                val expectedMac = expectedMacsByFile[name]
                if (oddMode != 0 && expectedMac != null) {
                    val encBytes = readBoundedBytes(srcFile, Classic2ContainerTools.MAX_ANTI_BOMB_BYTES)
                    val plain = decryptPortablePayloadAndVerifyMac(
                        encryptedOnDisk = encBytes,
                        expectedMac16 = expectedMac,
                        oddMode = oddMode,
                        keys = keys,
                        gameKey16 = effectiveGameKey,
                    )
                    try {
                        createNew(destFile) { out -> out.write(plain) }
                    } finally {
                        plain.fill(0)
                    }
                } else if (name != "PARAM.SFO") {
                    val raw = readBoundedBytes(srcFile, Classic2ContainerTools.MAX_ANTI_BOMB_BYTES)
                    createNew(destFile) { out -> out.write(raw) }
                }
            }

            // Write updated Mode-0 unlocked PARAM.SFO in the decrypted output folder
            if (rawFileList != null && doc.formatOf("SAVEDATA_FILE_LIST") == SaveSfoDocument.FORMAT_UTF8_SPECIAL) {
                val cleanList = rawFileList.copyOf()
                for (slot in 0 until PORTABLE_FILE_LIST_ENTRIES) {
                    cleanList.fill(0, slot * PORTABLE_FILE_LIST_ENTRY_BYTES + 13, (slot + 1) * PORTABLE_FILE_LIST_ENTRY_BYTES)
                }
                doc.setRawFixed("SAVEDATA_FILE_LIST", cleanList)
            }
            if (rawParams != null && doc.formatOf("SAVEDATA_PARAMS") == SaveSfoDocument.FORMAT_UTF8_SPECIAL) {
                doc.setRawFixed("SAVEDATA_PARAMS", ByteArray(PORTABLE_SAVEDATA_PARAMS_BYTES))
            }
            val destSfo = SavePathSafety.resolve(dstRoot.toFile(), "PARAM.SFO")
            createNew(destSfo) { out -> out.write(doc.toBytes()) }
        } finally {
            expectedMacsByFile.values.forEach { it.fill(0) }
            rawFileList?.fill(0)
            rawParams?.fill(0)
            gameKeyCopy?.fill(0)
        }
    }

    // =========================================================================
    // Internal Cryptographic Primitives (ZERO hardcoded proprietary keys)
    // =========================================================================

    private fun validateSymmetricKeyAndIv(
        key16: ByteArray,
        iv16: ByteArray,
        headerSalt20: ByteArray?,
    ) {
        checkSave(key16.size == 16 && iv16.size == 16, SaveErrorCode.INVALID_INPUT)
        if (headerSalt20 != null) checkSave(headerSalt20.size == 20, SaveErrorCode.INVALID_INPUT)
    }

    internal fun computeClassic1ContainerHmac(
        containerWithZeroedSig: ByteArray,
        headerSalt20: ByteArray,
        key16: ByteArray,
        iv16: ByteArray,
    ): ByteArray {
        checkSave(
            key16.size == 16 && iv16.size == 16 && headerSalt20.size == 20,
            SaveErrorCode.INVALID_INPUT,
        )
        val keyCopy = key16.copyOf()
        val ivCopy = iv16.copyOf()
        val salt64 = ByteArray(64)
        val work16 = headerSalt20.copyOfRange(0, 16)
        var dec16: ByteArray? = null
        var enc16: ByteArray? = null

        return try {
            val secretKey = SecretKeySpec(keyCopy, "AES")
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey)
            dec16 = cipher.doFinal(work16)
            for (i in 0 until 16) {
                salt64[i] = (dec16[i].toInt() xor ivCopy[i].toInt()).toByte()
            }

            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            enc16 = cipher.doFinal(work16)
            for (i in 0 until 4) {
                salt64[16 + i] = (enc16[i].toInt() xor headerSalt20[16 + i].toInt()).toByte()
            }

            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(salt64, "HmacSHA1"))
            mac.doFinal(containerWithZeroedSig)
        } finally {
            keyCopy.fill(0)
            ivCopy.fill(0)
            salt64.fill(0)
            work16.fill(0)
            dec16?.fill(0)
            enc16?.fill(0)
        }
    }

    internal fun computeClassic2PsvHmac(
        containerWithZeroedSig: ByteArray,
        headerSalt20: ByteArray,
        ps2Key16: ByteArray,
        iv16: ByteArray,
    ): ByteArray {
        checkSave(
            ps2Key16.size == 16 && iv16.size == 16 && headerSalt20.size == 20,
            SaveErrorCode.INVALID_INPUT,
        )
        val keyCopy = ps2Key16.copyOf()
        val ivCopy = iv16.copyOf()
        val salt64 = ByteArray(64)
        var dec64: ByteArray? = null

        return try {
            headerSalt20.copyInto(salt64, 0, 0, 20)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyCopy, "AES"), IvParameterSpec(ivCopy))
            dec64 = cipher.doFinal(salt64)
            dec64.fill(0, 20, 64)

            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(dec64, "HmacSHA1"))
            mac.doFinal(containerWithZeroedSig)
        } finally {
            keyCopy.fill(0)
            ivCopy.fill(0)
            salt64.fill(0)
            dec64?.fill(0)
        }
    }

    private fun kirkCmd4(key16: ByteArray, data: ByteArray): ByteArray {
        checkSave(key16.size == 16 && data.size % 16 == 0, SaveErrorCode.INVALID_INPUT)
        val keyCopy = key16.copyOf()
        val zeroIv = ByteArray(16)
        return try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyCopy, "AES"), IvParameterSpec(zeroIv))
            cipher.doFinal(data)
        } finally {
            keyCopy.fill(0)
            zeroIv.fill(0)
        }
    }

    private fun kirkCmd7(key16: ByteArray, data: ByteArray): ByteArray {
        checkSave(key16.size == 16 && data.size % 16 == 0, SaveErrorCode.INVALID_INPUT)
        val keyCopy = key16.copyOf()
        val zeroIv = ByteArray(16)
        return try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyCopy, "AES"), IvParameterSpec(zeroIv))
            cipher.doFinal(data)
        } finally {
            keyCopy.fill(0)
            zeroIv.fill(0)
        }
    }

    private fun kirkCmd5(fuseKey16: ByteArray, data: ByteArray): ByteArray {
        checkSave(fuseKey16.size == 16 && data.size % 16 == 0, SaveErrorCode.INVALID_INPUT)
        val keyCopy = fuseKey16.copyOf()
        val zeroIv = ByteArray(16)
        return try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyCopy, "AES"), IvParameterSpec(zeroIv))
            cipher.doFinal(data)
        } finally {
            keyCopy.fill(0)
            zeroIv.fill(0)
        }
    }

    private class SdCtx1 {
        var mode: Int = 0
        val key = ByteArray(16)
        val pad = ByteArray(16)
        var padSize: Int = 0

        fun clear() {
            mode = 0
            padSize = 0
            key.fill(0)
            pad.fill(0)
        }
    }

    private class SdCtx2 {
        var mode: Int = 0
        var counter: Int = 0
        val buf = ByteArray(16)

        fun clear() {
            mode = 0
            counter = 0
            buf.fill(0)
        }
    }

    private fun getModeSeed(mode: Int): Int = when (mode) {
        1 -> 0x03
        2 -> 0x05
        3 -> 0x0C
        4 -> 0x0D
        5 -> 0x10
        6 -> 0x11
        else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
    }

    private fun sdSetIndex(ctx: SdCtx1, mode: Int) {
        getModeSeed(mode)
        ctx.clear()
        ctx.mode = mode
    }

    private fun sdRemoveValue(
        ctx: SdCtx1,
        data: ByteArray,
        keys: PortableCryptoKeys,
        offset: Int = 0,
        length: Int = data.size - offset,
    ) {
        checkSave(offset >= 0 && length >= 0 && offset + length <= data.size, SaveErrorCode.INVALID_INPUT)
        if (length == 0) return
        val seed = getModeSeed(ctx.mode)
        val total = ctx.padSize + length
        if (total <= 16) {
            data.copyInto(ctx.pad, destinationOffset = ctx.padSize, startIndex = offset, endIndex = offset + length)
            ctx.padSize = total
            return
        }

        val newPadSize = (total and 0x0F).let { if (it == 0) 16 else it }
        val processLen = total - newPadSize
        val seedKey = keys.kirk7Key(seed)
        val chunkBuf = ByteArray(minOf(0x800, processLen))
        try {
            var remainingToProcess = processLen
            var dataPos = offset
            var pendingPad = ctx.padSize
            while (remainingToProcess > 0) {
                val chunkLen = minOf(0x800, remainingToProcess)
                var written = 0
                if (pendingPad > 0) {
                    ctx.pad.copyInto(chunkBuf, destinationOffset = 0, startIndex = 0, endIndex = pendingPad)
                    written = pendingPad
                    pendingPad = 0
                }
                val fromData = chunkLen - written
                if (fromData > 0) {
                    data.copyInto(chunkBuf, destinationOffset = written, startIndex = dataPos, endIndex = dataPos + fromData)
                    dataPos += fromData
                }
                xorInPlace16(chunkBuf, ctx.key)
                val slice = if (chunkLen == chunkBuf.size) chunkBuf else chunkBuf.copyOfRange(0, chunkLen)
                val enc = try {
                    kirkCmd4(seedKey, slice)
                } finally {
                    if (slice !== chunkBuf) slice.fill(0)
                }
                try {
                    enc.copyInto(ctx.key, destinationOffset = 0, startIndex = chunkLen - 16, endIndex = chunkLen)
                } finally {
                    enc.fill(0)
                }
                remainingToProcess -= chunkLen
            }
            ctx.pad.fill(0)
            data.copyInto(ctx.pad, destinationOffset = 0, startIndex = dataPos, endIndex = dataPos + newPadSize)
            ctx.padSize = newPadSize
        } finally {
            seedKey.fill(0)
            chunkBuf.fill(0)
        }
    }

    private fun sdGetLastIndex(
        ctx: SdCtx1,
        gameKey16: ByteArray?,
        keys: PortableCryptoKeys,
    ): ByteArray {
        val mode = ctx.mode
        val seed = getModeSeed(mode)
        if (gameKey16 != null) checkSave(gameKey16.size == 16, SaveErrorCode.INVALID_INPUT)

        val seedKey = keys.kirk7Key(seed)
        val zeros16 = ByteArray(16)
        var lBlock: ByteArray? = null
        var subKey1: ByteArray? = null
        var subKey: ByteArray? = null
        val block = ByteArray(16)
        var res: ByteArray? = null
        var succeeded = false

        try {
            lBlock = kirkCmd4(seedKey, zeros16)
            subKey1 = gf128Double(lBlock)
            if (ctx.padSize < 16) {
                subKey = gf128Double(subKey1)
                ctx.pad[ctx.padSize] = 0x80.toByte()
                if (ctx.padSize + 1 < 16) {
                    ctx.pad.fill(0, ctx.padSize + 1, 16)
                }
            } else {
                subKey = subKey1.copyOf()
            }

            for (i in 0 until 16) {
                block[i] = (ctx.pad[i].toInt() xor subKey[i].toInt() xor ctx.key[i].toInt()).toByte()
            }
            res = kirkCmd4(seedKey, block)

            if (mode == 3 || mode == 4) {
                val hk2 = keys.sdHashKey2_16
                try {
                    xorInPlace16(res, hk2)
                } finally {
                    hk2.fill(0)
                }
            } else if (mode == 5 || mode == 6) {
                val hk5 = keys.sdHashKey5_16
                try {
                    xorInPlace16(res, hk5)
                } finally {
                    hk5.fill(0)
                }
            }

            if (mode == 2 || mode == 4 || mode == 6) {
                val fuseKey = keys.kirk5FuseKey16 ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
                val cmd5Out = try {
                    kirkCmd5(fuseKey, res)
                } finally {
                    fuseKey.fill(0)
                }
                val nextRes = try {
                    kirkCmd4(seedKey, cmd5Out)
                } finally {
                    cmd5Out.fill(0)
                }
                res.fill(0)
                res = nextRes
            }

            if (gameKey16 != null) {
                xorInPlace16(res, gameKey16)
                val nextRes = kirkCmd4(seedKey, res)
                res.fill(0)
                res = nextRes
            }

            succeeded = true
            return res
        } finally {
            if (!succeeded) {
                res?.fill(0)
            }
            ctx.clear()
            seedKey.fill(0)
            zeros16.fill(0)
            lBlock?.fill(0)
            subKey1?.fill(0)
            subKey?.fill(0)
            block.fill(0)
        }
    }

    internal fun sdMac(
        data: ByteArray,
        mode: Int,
        gameKey16: ByteArray?,
        keys: PortableCryptoKeys,
    ): ByteArray {
        val ctx1 = SdCtx1()
        return try {
            sdSetIndex(ctx1, mode)
            sdRemoveValue(ctx1, data, keys)
            sdGetLastIndex(ctx1, gameKey16, keys)
        } finally {
            ctx1.clear()
        }
    }

    private fun sdCreateList(
        ctx2: SdCtx2,
        encMode: Int,
        genMode: Int,
        header16: ByteArray,
        gameKey16: ByteArray?,
        keys: PortableCryptoKeys,
        deterministicSeed12: ByteArray? = null,
    ) {
        checkSave(encMode in setOf(1, 3, 5), SaveErrorCode.INVALID_INPUT)
        checkSave(genMode == 1 || genMode == 2, SaveErrorCode.INVALID_INPUT)
        checkSave(header16.size == 16, SaveErrorCode.INVALID_INPUT)
        if (gameKey16 != null) checkSave(gameKey16.size == 16, SaveErrorCode.INVALID_INPUT)
        if (deterministicSeed12 != null) checkSave(deterministicSeed12.size == 12, SaveErrorCode.INVALID_INPUT)

        ctx2.clear()
        ctx2.mode = encMode
        ctx2.counter = 1

        if (genMode == 1) {
            val buf16 = ByteArray(16)
            val random12 = deterministicSeed12?.copyOf() ?: ByteArray(12).also(SecureRandom()::nextBytes)
            try {
                random12.copyInto(buf16, 0, 0, 12)
                when (encMode) {
                    1 -> {
                        val k04 = keys.kirk7Key(0x04)
                        val enc = try { kirkCmd4(k04, buf16) } finally { k04.fill(0) }
                        try { enc.copyInto(buf16, 0, 0, 16) } finally { enc.fill(0) }
                    }
                    3 -> {
                        val hk3 = keys.sdHashKey3_16
                        try { xorInPlace16(buf16, hk3) } finally { hk3.fill(0) }
                        val k0E = keys.kirk7Key(0x0E)
                        val enc = try { kirkCmd4(k0E, buf16) } finally { k0E.fill(0) }
                        try { enc.copyInto(buf16, 0, 0, 16) } finally { enc.fill(0) }
                        val hk4 = keys.sdHashKey4_16
                        try { xorInPlace16(buf16, hk4) } finally { hk4.fill(0) }
                    }
                    5 -> {
                        val hk6 = keys.sdHashKey6_16
                        try { xorInPlace16(buf16, hk6) } finally { hk6.fill(0) }
                        val k12 = keys.kirk7Key(0x12)
                        val enc = try { kirkCmd4(k12, buf16) } finally { k12.fill(0) }
                        try { enc.copyInto(buf16, 0, 0, 16) } finally { enc.fill(0) }
                        val hk7 = keys.sdHashKey7_16
                        try { xorInPlace16(buf16, hk7) } finally { hk7.fill(0) }
                    }
                }
                buf16.copyInto(header16, 0, 0, 16)
                buf16.copyInto(ctx2.buf, 0, 0, 16)
                if (gameKey16 != null) {
                    xorInPlace16(ctx2.buf, gameKey16)
                }
            } finally {
                random12.fill(0)
                buf16.fill(0)
            }
        } else {
            header16.copyInto(ctx2.buf, 0, 0, 16)
            if (gameKey16 != null) {
                xorInPlace16(ctx2.buf, gameKey16)
            }
        }
    }

    private fun sdSetMember(
        ctx2: SdCtx2,
        alignedData: ByteArray,
        keys: PortableCryptoKeys,
    ) {
        checkSave(alignedData.size % 16 == 0, SaveErrorCode.INVALID_INPUT)
        var offset = 0
        while (offset < alignedData.size) {
            val chunkLen = minOf(0x800, alignedData.size - offset)
            cryptMember(ctx2, alignedData, offset, chunkLen, keys)
            offset += chunkLen
        }
    }

    private fun cryptMember(
        ctx2: SdCtx2,
        alignedData: ByteArray,
        offset: Int,
        chunkLen: Int,
        keys: PortableCryptoKeys,
    ) {
        if (chunkLen == 0) return
        checkSave(chunkLen % 16 == 0, SaveErrorCode.INVALID_INPUT)

        val work16 = ctx2.buf.copyOf()
        val prevBlock16 = ByteArray(16)
        val counterBuf = ByteArray(chunkLen)
        var streamKey: ByteArray? = null
        var stream: ByteArray? = null

        try {
            val finalSeed = when (ctx2.mode) {
                1 -> {
                    val k04 = keys.kirk7Key(0x04)
                    val dec = try { kirkCmd7(k04, work16) } finally { k04.fill(0) }
                    try { dec.copyInto(work16, 0, 0, 16) } finally { dec.fill(0) }
                    0x53
                }
                3 -> {
                    val hk4 = keys.sdHashKey4_16
                    try { xorInPlace16(work16, hk4) } finally { hk4.fill(0) }
                    val k0E = keys.kirk7Key(0x0E)
                    val dec = try { kirkCmd7(k0E, work16) } finally { k0E.fill(0) }
                    try { dec.copyInto(work16, 0, 0, 16) } finally { dec.fill(0) }
                    val hk3 = keys.sdHashKey3_16
                    try { xorInPlace16(work16, hk3) } finally { hk3.fill(0) }
                    0x57
                }
                5 -> {
                    val hk7 = keys.sdHashKey7_16
                    try { xorInPlace16(work16, hk7) } finally { hk7.fill(0) }
                    val k12 = keys.kirk7Key(0x12)
                    val dec = try { kirkCmd7(k12, work16) } finally { k12.fill(0) }
                    try { dec.copyInto(work16, 0, 0, 16) } finally { dec.fill(0) }
                    val hk6 = keys.sdHashKey6_16
                    try { xorInPlace16(work16, hk6) } finally { hk6.fill(0) }
                    0x64
                }
                else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
            }

            if (ctx2.counter != 1) {
                work16.copyInto(prevBlock16, 0, 0, 12)
                ByteBuffer.wrap(prevBlock16).order(LITTLE_ENDIAN).putInt(12, ctx2.counter - 1)
            }

            val counterView = ByteBuffer.wrap(counterBuf).order(LITTLE_ENDIAN)
            var pos = 0
            while (pos < chunkLen) {
                work16.copyInto(counterBuf, pos, 0, 12)
                counterView.putInt(pos + 12, ctx2.counter++)
                pos += 16
            }

            streamKey = keys.kirk7Key(finalSeed)
            stream = kirkCmd7(streamKey, counterBuf)
            xorInPlace16(stream, prevBlock16)

            for (i in 0 until chunkLen) {
                alignedData[offset + i] = (alignedData[offset + i].toInt() xor stream[i].toInt()).toByte()
            }
        } finally {
            work16.fill(0)
            prevBlock16.fill(0)
            counterBuf.fill(0)
            streamKey?.fill(0)
            stream?.fill(0)
        }
    }

    private fun encryptPortablePayloadAndMac(
        plain: ByteArray,
        oddMode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
        deterministicSeed12: ByteArray? = null,
    ): Pair<ByteArray, ByteArray> {
        val alignedLen = ((plain.size + 15) / 16) * 16
        val tmp = ByteArray(alignedLen)
        val header16 = ByteArray(16)
        val ctx1 = SdCtx1()
        val ctx2 = SdCtx2()

        return try {
            if (plain.isNotEmpty()) {
                plain.copyInto(tmp, 0, 0, plain.size)
            }
            sdCreateList(ctx2, oddMode, 1, header16, gameKey16, keys, deterministicSeed12)
            sdSetIndex(ctx1, oddMode)
            sdRemoveValue(ctx1, header16, keys)
            if (alignedLen > 0) {
                sdSetMember(ctx2, tmp, keys)
                if (plain.size < alignedLen) {
                    tmp.fill(0, plain.size, alignedLen)
                }
                sdRemoveValue(ctx1, tmp, keys)
            }
            val fileMac16 = sdGetLastIndex(ctx1, gameKey16, keys)
            val onDisk = ByteArray(16 + plain.size)
            header16.copyInto(onDisk, 0, 0, 16)
            if (plain.isNotEmpty()) {
                tmp.copyInto(onDisk, 16, 0, plain.size)
            }
            onDisk to fileMac16
        } finally {
            ctx1.clear()
            ctx2.clear()
            tmp.fill(0)
            header16.fill(0)
        }
    }

    private fun decryptPortablePayloadAndVerifyMac(
        encryptedOnDisk: ByteArray,
        expectedMac16: ByteArray,
        oddMode: Int,
        keys: PortableCryptoKeys,
        gameKey16: ByteArray?,
    ): ByteArray {
        checkSave(encryptedOnDisk.size >= 16, SaveErrorCode.INVALID_FORMAT)
        val plainLen = encryptedOnDisk.size - 16
        val alignedLen = ((plainLen + 15) / 16) * 16
        val header16 = encryptedOnDisk.copyOfRange(0, 16)
        val tmp = ByteArray(alignedLen)
        val ctx1 = SdCtx1()
        val ctx2 = SdCtx2()
        var computedMac: ByteArray? = null

        return try {
            if (plainLen > 0) {
                encryptedOnDisk.copyInto(tmp, 0, 16, encryptedOnDisk.size)
            }
            sdSetIndex(ctx1, oddMode)
            sdCreateList(ctx2, oddMode, 2, header16, gameKey16, keys)
            sdRemoveValue(ctx1, header16, keys)
            if (alignedLen > 0) {
                sdRemoveValue(ctx1, tmp, keys)
            }
            computedMac = sdGetLastIndex(ctx1, gameKey16, keys)
            if (!MessageDigest.isEqual(computedMac, expectedMac16)) {
                throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
            }
            if (alignedLen > 0) {
                sdSetMember(ctx2, tmp, keys)
            }
            tmp.copyOfRange(0, plainLen)
        } finally {
            computedMac?.fill(0)
            ctx1.clear()
            ctx2.clear()
            header16.fill(0)
            tmp.fill(0)
        }
    }

    private fun decodePortableModeByte(modeByte: Int, rawParams: ByteArray?): Triple<Int, Int, Boolean> {
        if (modeByte == 0) return Triple(0, 0, false)
        val hasFuseHash = if (rawParams != null && rawParams.size >= 0x30) {
            var allZero = true
            var allOne = true
            for (i in 0x20 until 0x30) {
                val b = rawParams[i]
                if (b != 0.toByte()) allZero = false
                if (b != 0x01.toByte()) allOne = false
            }
            !(allZero || allOne)
        } else {
            false
        }
        val isConsoleFuseBound = ((modeByte and 0x02) != 0) || hasFuseHash
        return when {
            (modeByte and 0x40) != 0 -> Triple(5, 6, isConsoleFuseBound)
            (modeByte and 0x20) != 0 -> Triple(3, 4, isConsoleFuseBound)
            (modeByte and 0x10) != 0 -> Triple(1, 2, isConsoleFuseBound)
            (modeByte and 0x0F) == 5 -> Triple(5, 6, isConsoleFuseBound)
            (modeByte and 0x0F) == 3 -> Triple(3, 4, isConsoleFuseBound)
            (modeByte and 0x0F) == 1 -> Triple(1, 2, isConsoleFuseBound)
            else -> throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT)
        }
    }

    private fun encodePortableModeByte(oddMode: Int): Byte = when (oddMode) {
        0 -> 0
        1 -> 0x01.toByte()
        3 -> 0x21.toByte()
        5 -> 0x41.toByte()
        else -> throw SaveKitException(SaveErrorCode.INVALID_INPUT)
    }

    private fun padZeroTo16(bytes: ByteArray): ByteArray {
        if (bytes.size % 16 == 0) return bytes.copyOf()
        val aligned = ((bytes.size + 15) / 16) * 16
        return ByteArray(aligned).also { bytes.copyInto(it, 0, 0, bytes.size) }
    }

    private fun buildPortableSavedataParams(
        doc: SaveSfoDocument,
        oddMode: Int,
        keys: PortableCryptoKeys,
    ): ByteArray {
        if (oddMode == 0) return ByteArray(PORTABLE_SAVEDATA_PARAMS_BYTES)
        val evenMode = oddMode + 1
        val workingParams = ByteArray(PORTABLE_SAVEDATA_PARAMS_BYTES)
        var sfoStep1: ByteArray? = null
        var sfoStep4: ByteArray? = null
        var sfoStep5: ByteArray? = null
        var mac20: ByteArray? = null
        var mac70: ByteArray? = null
        var mac10: ByteArray? = null

        try {
            // 1. Zero all 128 B of SAVEDATA_PARAMS and serialize 16-byte aligned SFO
            doc.setRawFixed("SAVEDATA_PARAMS", workingParams)
            sfoStep1 = padZeroTo16(doc.toBytes())

            // 2. +0x20..0x2F (even sub-mode 2/4/6 via CMD 5 if fuse key present, else 0x01 filler)
            if (keys.hasKirk5FuseKey) {
                mac20 = sdMac(sfoStep1, evenMode, null, keys)
                mac20.copyInto(workingParams, 0x20)
            } else {
                workingParams.fill(0x01.toByte(), 0x20, 0x30)
            }

            // 3. Mode byte at +0x00 (0x01 / 0x21 / 0x41 without setting 0x02)
            workingParams[0] = encodePortableModeByte(oddMode)

            // 4. For modes 3 and 5: +0x70..0x7F (oddMode 3/5 over SFO with steps 2+3)
            if (oddMode == 3 || oddMode == 5) {
                doc.setRawFixed("SAVEDATA_PARAMS", workingParams)
                sfoStep4 = padZeroTo16(doc.toBytes())
                mac70 = sdMac(sfoStep4, oddMode, null, keys)
                mac70.copyInto(workingParams, 0x70)
            }

            // 5. +0x10..0x1F (mode 1 over SFO with steps 2+3+4)
            doc.setRawFixed("SAVEDATA_PARAMS", workingParams)
            sfoStep5 = padZeroTo16(doc.toBytes())
            mac10 = sdMac(sfoStep5, 1, null, keys)
            mac10.copyInto(workingParams, 0x10)

            return workingParams
        } finally {
            sfoStep1?.fill(0)
            sfoStep4?.fill(0)
            sfoStep5?.fill(0)
            mac20?.fill(0)
            mac70?.fill(0)
            mac10?.fill(0)
        }
    }

    private fun matchesPortableSfoMac(
        sfoBytes: ByteArray,
        mode: Int,
        expected16: ByteArray,
        keys: PortableCryptoKeys,
    ): Boolean {
        val exactMac = sdMac(sfoBytes, mode, null, keys)
        try {
            if (MessageDigest.isEqual(exactMac, expected16)) return true
        } finally {
            exactMac.fill(0)
        }
        if (sfoBytes.size % 16 != 0) {
            val padded = padZeroTo16(sfoBytes)
            val paddedMac = try {
                sdMac(padded, mode, null, keys)
            } finally {
                padded.fill(0)
            }
            try {
                if (MessageDigest.isEqual(paddedMac, expected16)) return true
            } finally {
                paddedMac.fill(0)
            }
        }
        return false
    }

    private fun verifyPortableSavedataParams(
        doc: SaveSfoDocument,
        storedParams128: ByteArray,
        oddMode: Int,
        isFuseBound: Boolean,
        keys: PortableCryptoKeys,
        requireFuseKeyVerification: Boolean,
    ) {
        val evenMode = oddMode + 1
        val sfoCopy = SaveSfoDocument.parse(doc.toBytes())
        val paramsFor10 = storedParams128.copyOf()
        val paramsFor70 = storedParams128.copyOf()
        val zeroParams = ByteArray(PORTABLE_SAVEDATA_PARAMS_BYTES)
        val expected10 = storedParams128.copyOfRange(0x10, 0x20)
        val expected70 = storedParams128.copyOfRange(0x70, 0x80)
        val expected20 = storedParams128.copyOfRange(0x20, 0x30)
        var sfoFor10: ByteArray? = null
        var sfoFor70: ByteArray? = null
        var sfoFor20: ByteArray? = null

        try {
            // 1. Always verify +0x10..0x1F (mode 1 with +0x10..0x1F zeroed and +0x00/+0x20/+0x70 preserved)
            paramsFor10.fill(0, 0x10, 0x20)
            sfoCopy.setRawFixed("SAVEDATA_PARAMS", paramsFor10)
            sfoFor10 = sfoCopy.toBytes()
            checkSave(matchesPortableSfoMac(sfoFor10, 1, expected10, keys), SaveErrorCode.KEY_MISMATCH)

            // 2. For mode 3/5, always verify +0x70..0x7F (oddMode with +0x10..0x1F and +0x70..0x7F zeroed)
            if (oddMode == 3 || oddMode == 5) {
                paramsFor70.fill(0, 0x10, 0x20)
                paramsFor70.fill(0, 0x70, 0x80)
                sfoCopy.setRawFixed("SAVEDATA_PARAMS", paramsFor70)
                sfoFor70 = sfoCopy.toBytes()
                checkSave(matchesPortableSfoMac(sfoFor70, oddMode, expected70, keys), SaveErrorCode.KEY_MISMATCH)
            }

            // 3. Verify +0x20..0x2F (even sub-mode 2/4/6 over SFO with all 128 B of SAVEDATA_PARAMS zeroed)
            val modeHasFuseBit = (storedParams128[0].toInt() and 0x02) != 0
            val mustVerifyFuse = requireFuseKeyVerification || modeHasFuseBit
            if (mustVerifyFuse) {
                if (!keys.hasKirk5FuseKey) {
                    throw SaveKitException(SaveErrorCode.MISSING_KEY)
                }
                if (!isFuseBound) {
                    throw SaveKitException(SaveErrorCode.INTEGRITY_FAILED)
                }
                sfoCopy.setRawFixed("SAVEDATA_PARAMS", zeroParams)
                sfoFor20 = sfoCopy.toBytes()
                checkSave(matchesPortableSfoMac(sfoFor20, evenMode, expected20, keys), SaveErrorCode.KEY_MISMATCH)
            } else if (keys.hasKirk5FuseKey && isFuseBound) {
                sfoCopy.setRawFixed("SAVEDATA_PARAMS", zeroParams)
                sfoFor20 = sfoCopy.toBytes()
                checkSave(matchesPortableSfoMac(sfoFor20, evenMode, expected20, keys), SaveErrorCode.KEY_MISMATCH)
            }
        } finally {
            paramsFor10.fill(0)
            paramsFor70.fill(0)
            zeroParams.fill(0)
            expected10.fill(0)
            expected70.fill(0)
            expected20.fill(0)
            sfoFor10?.fill(0)
            sfoFor70?.fill(0)
            sfoFor20?.fill(0)
        }
    }

    private fun xorInPlace16(target: ByteArray, mask16: ByteArray) {
        for (i in 0 until 16) {
            target[i] = (target[i].toInt() xor mask16[i].toInt()).toByte()
        }
    }

    /** RFC 4493 AES-128-CMAC in pure JCA (`AES/ECB/NoPadding`). */
    internal fun aes128Cmac(key16: ByteArray, message: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"))
        val l = cipher.doFinal(ByteArray(16))
        val k1 = gf128Double(l)
        val k2 = gf128Double(k1)

        val nBlocks = if (message.isEmpty()) 1 else (message.size + 15) / 16
        val completeLastBlock = message.isNotEmpty() && (message.size % 16 == 0)

        val x = ByteArray(16)
        val y = ByteArray(16)
        val last = ByteArray(16)

        try {
            if (completeLastBlock) {
                val off = (nBlocks - 1) * 16
                for (i in 0 until 16) {
                    last[i] = (message[off + i].toInt() xor k1[i].toInt()).toByte()
                }
            } else {
                val off = (nBlocks - 1) * 16
                val rem = message.size - off
                for (i in 0 until rem) {
                    last[i] = message[off + i]
                }
                last[rem] = 0x80.toByte()
                for (i in 0 until 16) {
                    last[i] = (last[i].toInt() xor k2[i].toInt()).toByte()
                }
            }

            for (blk in 0 until nBlocks - 1) {
                val off = blk * 16
                for (i in 0 until 16) {
                    y[i] = (x[i].toInt() xor message[off + i].toInt()).toByte()
                }
                cipher.doFinal(y, 0, 16, x, 0)
            }
            for (i in 0 until 16) {
                y[i] = (x[i].toInt() xor last[i].toInt()).toByte()
            }
            return cipher.doFinal(y)
        } finally {
            l.fill(0)
            k1.fill(0)
            k2.fill(0)
            x.fill(0)
            y.fill(0)
            last.fill(0)
        }
    }

    private fun gf128Double(block16: ByteArray): ByteArray {
        val out = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) {
            val b = block16[i].toInt() and 0xFF
            out[i] = ((b shl 1) or carry).toByte()
            carry = (b ushr 7) and 1
        }
        if (carry != 0) {
            out[15] = (out[15].toInt() xor 0x87).toByte()
        }
        return out
    }

    private fun hasPgdHeader(file: File, size: Long): Boolean {
        if (size < 16L) return false
        val head = ByteArray(4)
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            DataInputStream(input).readFully(head)
        }
        return startsWithAscii(head, 0, PGD_MAGIC)
    }

    private fun prepareFreshOutputDir(srcRoot: Path, destDir: File): Path {
        val dst = SavePathSafety.checked(destDir)
        checkSave(dst != srcRoot && !dst.startsWith(srcRoot) && !srcRoot.startsWith(dst), SaveErrorCode.INVALID_INPUT)
        if (Files.exists(dst, NOFOLLOW_LINKS)) {
            checkSave(Files.isDirectory(dst, NOFOLLOW_LINKS), SaveErrorCode.FILE_EXISTS)
            Files.newDirectoryStream(dst).use { stream ->
                checkSave(!stream.iterator().hasNext(), SaveErrorCode.FILE_EXISTS)
            }
        } else {
            Files.createDirectories(dst)
        }
        return dst
    }

    private fun listRegularFilesSorted(dir: File): List<File> {
        val root = SavePathSafety.checked(dir)
        val out = mutableListOf<File>()
        Files.newDirectoryStream(root).use { stream ->
            for (p in stream) {
                checkSave(!Files.isSymbolicLink(p), SaveErrorCode.SYMLINK_REJECTED)
                if (Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    out.add(p.toFile())
                }
            }
        }
        return out.sortedBy { it.name }
    }

    private fun readBoundedBytes(file: File, maxBytes: Int): ByteArray {
        val size = SaveFileIdentity.read(file).sizeBytes
        checkSave(size in 0L..maxBytes.toLong(), SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val out = ByteArray(size.toInt())
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            DataInputStream(input).readFully(out)
            checkSave(input.read() == -1, SaveErrorCode.FILE_IDENTITY_MISMATCH)
        }
        return out
    }

    private fun startsWithAscii(buf: ByteArray, offset: Int, expected: String): Boolean {
        if (offset + expected.length > buf.size) return false
        for (i in expected.indices) {
            if ((buf[offset + i].toInt() and 0xFF) != expected[i].code) return false
        }
        return true
    }
}
