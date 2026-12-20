package dev.celldroid.save

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.charset.Charset

enum class Classic1SlotState {
    FREE,
    USED_FIRST,
    USED_MIDDLE,
    USED_LAST,
    DELETED_FIRST,
    DELETED_MIDDLE,
    DELETED_LAST,
    RESERVED,
    ;

    val isFree: Boolean get() = this == FREE
    val isUsed: Boolean get() = this == USED_FIRST || this == USED_MIDDLE || this == USED_LAST
    val isDeletedRecoverable: Boolean
        get() = this == DELETED_FIRST || this == DELETED_MIDDLE || this == DELETED_LAST
}

enum class Classic1SingleFormat {
    MCS,
    MCB,
    HEADER_54_AR,
    RAW_BLOCKS,
    ;

    companion object {
        private val EXT_AR_X = byteArrayOf(0x70, 0x73, 0x78)
        private val EXT_CLASSIC_1 = byteArrayOf(0x70, 0x73, 0x31)

        fun fromFileName(fileName: String): Classic1SingleFormat? {
            val ext = fileName.substringAfterLast('.', "").lowercase().toByteArray(Charsets.US_ASCII)
            return when {
                ext.contentEquals("mcs".toByteArray(Charsets.US_ASCII)) -> MCS
                ext.contentEquals("mcb".toByteArray(Charsets.US_ASCII)) -> MCB
                ext.contentEquals(EXT_AR_X) -> HEADER_54_AR
                ext.contentEquals(EXT_CLASSIC_1) -> HEADER_54_AR
                else -> null
            }
        }
    }
}

class Classic1SlotInfo(
    val slotIndex: Int,
    val state: Classic1SlotState,
    val rawStatusCode: Int,
    val dataSizeBytes: Int,
    val nextSlotIndex: Int?,
    val linkedSlots: List<Int>,
    val fileName: String,
    val region: String,
    val productCode: String,
    val identifier: String,
    val title: String,
    val xorValid: Boolean,
    val iconFramesArgb: List<IntArray>,
) {
    val isRecoverable: Boolean get() = state == Classic1SlotState.DELETED_FIRST
}

data class Classic1CardInfo(
    val isGmeContainer: Boolean,
    val headerXorValid: Boolean,
    val freeSlots: Int,
    val usedSlots: Int,
    val recoverableDeletedSlots: Int,
    val slots: List<Classic1SlotInfo>,
    val gmeComments: Map<Int, String> = emptyMap(),
)

object Classic1CardEngine {
    const val CARD_RAW_BYTES = 131_072
    const val BLOCK_BYTES = 8_192
    const val FRAME_BYTES = 128
    const val SLOT_COUNT = 15
    const val GME_HEADER_BYTES = 3_904
    const val GME_TOTAL_BYTES = GME_HEADER_BYTES + CARD_RAW_BYTES
    const val AR_SINGLE_HEADER_BYTES = 54
    const val ICON_SIDE = 16
    const val ICON_PIXELS = ICON_SIDE * ICON_SIDE

    private const val GME_MAGIC = "123-456-STD\u0000"
    private val SHIFT_JIS: Charset = Charset.forName("Shift_JIS")

    fun createEmptyCard(): ByteArray {
        val card = ByteArray(CARD_RAW_BYTES)
        writeHeaderFrame(card, 0)
        for (slot in 0 until SLOT_COUNT) {
            val frameOffset = (slot + 1) * FRAME_BYTES
            card[frameOffset] = 0xA0.toByte()
            card[frameOffset + 8] = 0xFF.toByte()
            card[frameOffset + 9] = 0xFF.toByte()
            updateFrameXor(card, frameOffset)
        }
        for (broken in 16..35) {
            val frameOffset = broken * FRAME_BYTES
            card[frameOffset] = 0xFF.toByte()
            card[frameOffset + 1] = 0xFF.toByte()
            card[frameOffset + 2] = 0xFF.toByte()
            card[frameOffset + 3] = 0xFF.toByte()
            card[frameOffset + 8] = 0xFF.toByte()
            card[frameOffset + 9] = 0xFF.toByte()
            updateFrameXor(card, frameOffset)
        }
        for (unused in 36..62) {
            card.fill(0xFF.toByte(), unused * FRAME_BYTES, (unused + 1) * FRAME_BYTES)
        }
        writeHeaderFrame(card, 63 * FRAME_BYTES)
        return card
    }

    fun inspectCard(bytes: ByteArray): Classic1CardInfo {
        val (isGme, baseOffset) = resolveCardOffset(bytes)
        val buf = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        val headerValid = bytes[baseOffset] == 'M'.code.toByte() &&
            bytes[baseOffset + 1] == 'C'.code.toByte() &&
            verifyFrameXor(bytes, baseOffset)

        val rawStatuses = IntArray(SLOT_COUNT)
        val nextPointers = IntArray(SLOT_COUNT)
        for (slot in 0 until SLOT_COUNT) {
            val frame = baseOffset + (slot + 1) * FRAME_BYTES
            rawStatuses[slot] = bytes[frame].toInt() and 0xFF
            val ptr = buf.getShort(frame + 8).toInt() and 0xFFFF
            nextPointers[slot] = if (ptr == 0xFFFF) -1 else ptr
        }

        val gmeComments = if (isGme) extractGmeComments(bytes) else emptyMap()
        val slots = ArrayList<Classic1SlotInfo>(SLOT_COUNT)
        for (slot in 0 until SLOT_COUNT) {
            val frame = baseOffset + (slot + 1) * FRAME_BYTES
            val code = rawStatuses[slot]
            val state = mapSlotState(code)
            val dataSize = buf.getInt(frame + 4)
            val nextIdx = nextPointers[slot].takeIf { it in 0 until SLOT_COUNT }
            val xorOk = verifyFrameXor(bytes, frame)

            val rawName = readAsciiNullTerminated(bytes, frame + 0x0A, 20)
            val (region, productCode, identifier) = splitSaveFileName(rawName)

            val isHead = state == Classic1SlotState.USED_FIRST || state == Classic1SlotState.DELETED_FIRST
            val chain = if (isHead) collectChainOrNull(slot, state, rawStatuses, nextPointers) ?: listOf(slot) else emptyList()

            val dataBlockOffset = baseOffset + (slot + 1) * BLOCK_BYTES
            val hasScHeader = isHead &&
                bytes[dataBlockOffset] == 'S'.code.toByte() &&
                bytes[dataBlockOffset + 1] == 'C'.code.toByte()

            val title = if (hasScHeader) decodeShiftJisTitle(bytes, dataBlockOffset + 4, 64) else ""
            val icons = if (hasScHeader) decodeSlotIconsArgb(bytes, dataBlockOffset) else emptyList()

            slots.add(
                Classic1SlotInfo(
                    slotIndex = slot,
                    state = state,
                    rawStatusCode = code,
                    dataSizeBytes = if (dataSize >= 0) dataSize else 0,
                    nextSlotIndex = nextIdx,
                    linkedSlots = chain,
                    fileName = rawName,
                    region = region,
                    productCode = productCode,
                    identifier = identifier,
                    title = title,
                    xorValid = xorOk,
                    iconFramesArgb = icons,
                ),
            )
        }

        return Classic1CardInfo(
            isGmeContainer = isGme,
            headerXorValid = headerValid,
            freeSlots = slots.count { it.state.isFree },
            usedSlots = slots.count { it.state.isUsed },
            recoverableDeletedSlots = slots.count { it.state.isDeletedRecoverable },
            slots = slots,
            gmeComments = gmeComments,
        )
    }

    fun extractSlotMcs(card: ByteArray, slotIndex: Int): ByteArray {
        checkSave(slotIndex in 0 until SLOT_COUNT, SaveErrorCode.OUT_OF_BOUNDS)
        val (_, baseOffset) = resolveCardOffset(card)
        val info = inspectCard(card)
        val slot = info.slots[slotIndex]
        checkSave(slot.state == Classic1SlotState.USED_FIRST, SaveErrorCode.INVALID_INPUT)
        val chain = collectValidatedActiveChain(info, slotIndex)
        val payloadBytes = chain.size * BLOCK_BYTES

        val out = ByteArray(FRAME_BYTES + payloadBytes)
        val srcFrame = baseOffset + (slotIndex + 1) * FRAME_BYTES
        card.copyInto(out, 0, srcFrame, srcFrame + FRAME_BYTES)
        out[0] = 0x51.toByte()
        out[1] = 0
        out[2] = 0
        out[3] = 0
        ByteBuffer.wrap(out).order(LITTLE_ENDIAN).putInt(4, payloadBytes)
        out[8] = 0xFF.toByte()
        out[9] = 0xFF.toByte()
        updateFrameXor(out, 0)

        chain.forEachIndexed { idx, blockSlot ->
            val srcData = baseOffset + (blockSlot + 1) * BLOCK_BYTES
            card.copyInto(out, FRAME_BYTES + idx * BLOCK_BYTES, srcData, srcData + BLOCK_BYTES)
        }
        return out
    }

    fun injectSlotMcs(card: ByteArray, mcsBytes: ByteArray): ByteArray {
        validateMcsBytes(mcsBytes)
        val blocksNeeded = (mcsBytes.size - FRAME_BYTES) / BLOCK_BYTES
        val fileName = readAsciiNullTerminated(mcsBytes, 0x0A, 20)
        checkSave(fileName.isNotEmpty(), SaveErrorCode.INVALID_FORMAT)

        val (_, baseOffset) = resolveCardOffset(card)
        val info = inspectCard(card)
        checkSave(
            info.slots.none { it.state == Classic1SlotState.USED_FIRST && it.fileName == fileName },
            SaveErrorCode.FILE_EXISTS,
        )
        val targetSlots = info.slots.filter { it.state.isFree }.map { it.slotIndex }.take(blocksNeeded)
        checkSave(targetSlots.size == blocksNeeded, SaveErrorCode.SIZE_LIMIT_EXCEEDED)

        val out = card.copyOf()
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        targetSlots.forEachIndexed { idx, slotIdx ->
            val framePos = baseOffset + (slotIdx + 1) * FRAME_BYTES
            out.fill(0, framePos, framePos + FRAME_BYTES)
            if (idx == 0) {
                mcsBytes.copyInto(out, framePos, 0, FRAME_BYTES)
                out[framePos] = 0x51.toByte()
                buf.putInt(framePos + 4, blocksNeeded * BLOCK_BYTES)
            } else {
                out[framePos] = (if (idx == blocksNeeded - 1) 0x53 else 0x52).toByte()
            }
            val nextPtr = if (idx + 1 < blocksNeeded) targetSlots[idx + 1] else 0xFFFF
            buf.putShort(framePos + 8, nextPtr.toShort())
            updateFrameXor(out, framePos)

            val dataPos = baseOffset + (slotIdx + 1) * BLOCK_BYTES
            val mcsDataOffset = FRAME_BYTES + idx * BLOCK_BYTES
            mcsBytes.copyInto(out, dataPos, mcsDataOffset, mcsDataOffset + BLOCK_BYTES)
        }
        return out
    }

    fun deleteSlot(card: ByteArray, slotIndex: Int): ByteArray {
        checkSave(slotIndex in 0 until SLOT_COUNT, SaveErrorCode.OUT_OF_BOUNDS)
        val (_, baseOffset) = resolveCardOffset(card)
        val info = inspectCard(card)
        val chain = collectValidatedActiveChain(info, slotIndex)
        val out = card.copyOf()

        chain.forEachIndexed { idx, s ->
            val framePos = baseOffset + (s + 1) * FRAME_BYTES
            val deletedCode = when {
                idx == 0 -> 0xA1
                idx == chain.lastIndex -> 0xA3
                else -> 0xA2
            }
            out[framePos] = deletedCode.toByte()
            updateFrameXor(out, framePos)
        }
        return out
    }

    fun undeleteSlot(card: ByteArray, slotIndex: Int): ByteArray {
        checkSave(slotIndex in 0 until SLOT_COUNT, SaveErrorCode.OUT_OF_BOUNDS)
        val (_, baseOffset) = resolveCardOffset(card)
        val info = inspectCard(card)
        val head = info.slots[slotIndex]
        checkSave(head.state == Classic1SlotState.DELETED_FIRST, SaveErrorCode.INVALID_INPUT)
        checkSave(
            info.slots.none { it.state == Classic1SlotState.USED_FIRST && it.fileName == head.fileName },
            SaveErrorCode.FILE_EXISTS,
        )

        val chain = collectValidatedDeletedChain(info, slotIndex)
        val out = card.copyOf()
        chain.forEachIndexed { idx, s ->
            val framePos = baseOffset + (s + 1) * FRAME_BYTES
            val restoredCode = when {
                idx == 0 -> 0x51
                idx == chain.lastIndex -> 0x53
                else -> 0x52
            }
            out[framePos] = restoredCode.toByte()
            updateFrameXor(out, framePos)
        }
        return out
    }

    fun updateSlotHeader(
        card: ByteArray,
        slotIndex: Int,
        regionCode: String,
        productCode: String,
        identifier: String,
    ): ByteArray {
        checkSave(slotIndex in 0 until SLOT_COUNT, SaveErrorCode.OUT_OF_BOUNDS)
        checkSave(
            regionCode.length == 2 && productCode.length in 1..10 && identifier.length <= 8,
            SaveErrorCode.INVALID_INPUT,
        )
        val combined = regionCode + productCode + identifier
        checkSave(
            combined.length in 3..20 && combined.all { it.code in 0x20..0x7E },
            SaveErrorCode.INVALID_INPUT,
        )
        val (_, baseOffset) = resolveCardOffset(card)
        val info = inspectCard(card)
        val slot = info.slots[slotIndex]
        checkSave(
            slot.state == Classic1SlotState.USED_FIRST || slot.state == Classic1SlotState.DELETED_FIRST,
            SaveErrorCode.INVALID_INPUT,
        )
        checkSave(
            info.slots.none {
                it.slotIndex != slotIndex && it.state == Classic1SlotState.USED_FIRST && it.fileName == combined
            },
            SaveErrorCode.FILE_EXISTS,
        )

        val out = card.copyOf()
        val framePos = baseOffset + (slotIndex + 1) * FRAME_BYTES
        out.fill(0, framePos + 0x0A, framePos + 0x1F)
        combined.toByteArray(Charsets.US_ASCII).copyInto(out, framePos + 0x0A)
        updateFrameXor(out, framePos)
        return out
    }

    fun convertGmeToMcr(gmeBytes: ByteArray): ByteArray {
        checkSave(
            gmeBytes.size == GME_TOTAL_BYTES && startsWithAscii(gmeBytes, 0, GME_MAGIC),
            SaveErrorCode.INVALID_FORMAT,
        )
        checkSave(
            gmeBytes[GME_HEADER_BYTES] == 'M'.code.toByte() && gmeBytes[GME_HEADER_BYTES + 1] == 'C'.code.toByte(),
            SaveErrorCode.CORRUPT_HEADER,
        )
        return gmeBytes.copyOfRange(GME_HEADER_BYTES, GME_TOTAL_BYTES)
    }

    fun convertMcrToGme(mcrBytes: ByteArray, comments: Map<Int, String> = emptyMap()): ByteArray {
        checkSave(
            mcrBytes.size == CARD_RAW_BYTES && mcrBytes[0] == 'M'.code.toByte() && mcrBytes[1] == 'C'.code.toByte(),
            SaveErrorCode.INVALID_FORMAT,
        )
        val info = inspectCard(mcrBytes)
        val out = ByteArray(GME_TOTAL_BYTES)
        GME_MAGIC.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        out[0x12] = 0x01
        out[0x14] = 0x01
        for (slot in 0 until SLOT_COUNT) {
            out[0x16 + slot] = info.slots[slot].rawStatusCode.toByte()
            val comment = comments[slot]?.take(255).orEmpty()
            if (comment.isNotEmpty()) {
                val encoded = comment.toByteArray(Charsets.US_ASCII)
                encoded.copyInto(out, 0x40 + slot * 256, 0, minOf(255, encoded.size))
            }
        }
        mcrBytes.copyInto(out, GME_HEADER_BYTES)
        return out
    }

    fun convertSingleFormat(
        bytes: ByteArray,
        sourceFormat: Classic1SingleFormat,
        targetFormat: Classic1SingleFormat,
        defaultFileName: String = "BASLUS-00000SAVE",
    ): ByteArray {
        checkSave(bytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val mcs = when (sourceFormat) {
            Classic1SingleFormat.MCS, Classic1SingleFormat.MCB -> {
                validateMcsBytes(bytes)
                bytes.copyOf()
            }
            Classic1SingleFormat.HEADER_54_AR -> {
                val payload = bytes.size - AR_SINGLE_HEADER_BYTES
                checkSave(
                    payload in BLOCK_BYTES..(SLOT_COUNT * BLOCK_BYTES) && payload % BLOCK_BYTES == 0,
                    SaveErrorCode.INVALID_FORMAT,
                )
                checkSave(
                    bytes[AR_SINGLE_HEADER_BYTES] == 'S'.code.toByte() &&
                        bytes[AR_SINGLE_HEADER_BYTES + 1] == 'C'.code.toByte(),
                    SaveErrorCode.CORRUPT_HEADER,
                )
                val name = readAsciiNullTerminated(bytes, 0, 20).ifEmpty { defaultFileName }
                buildMcsFromNameAndPayload(name, bytes, AR_SINGLE_HEADER_BYTES, payload)
            }
            Classic1SingleFormat.RAW_BLOCKS -> {
                checkSave(
                    bytes.size in BLOCK_BYTES..(SLOT_COUNT * BLOCK_BYTES) && bytes.size % BLOCK_BYTES == 0,
                    SaveErrorCode.INVALID_FORMAT,
                )
                checkSave(
                    bytes[0] == 'S'.code.toByte() && bytes[1] == 'C'.code.toByte(),
                    SaveErrorCode.CORRUPT_HEADER,
                )
                buildMcsFromNameAndPayload(defaultFileName, bytes, 0, bytes.size)
            }
        }

        return when (targetFormat) {
            Classic1SingleFormat.MCS, Classic1SingleFormat.MCB -> mcs
            Classic1SingleFormat.HEADER_54_AR -> {
                val payload = mcs.size - FRAME_BYTES
                val out = ByteArray(AR_SINGLE_HEADER_BYTES + payload)
                val nameBytes = readAsciiNullTerminated(mcs, 0x0A, 20).toByteArray(Charsets.US_ASCII)
                nameBytes.copyInto(out, 0, 0, minOf(20, nameBytes.size))
                val titleAscii = decodeShiftJisTitle(mcs, FRAME_BYTES + 4, 64)
                    .filter { it.code in 0x20..0x7E }
                    .take(29)
                    .toByteArray(Charsets.US_ASCII)
                titleAscii.copyInto(out, 20)
                mcs.copyInto(out, AR_SINGLE_HEADER_BYTES, FRAME_BYTES, mcs.size)
                out
            }
            Classic1SingleFormat.RAW_BLOCKS -> mcs.copyOfRange(FRAME_BYTES, mcs.size)
        }
    }

    private fun buildMcsFromNameAndPayload(
        fileName: String,
        src: ByteArray,
        payloadOffset: Int,
        payloadLength: Int,
    ): ByteArray {
        checkSave(fileName.length in 1..20 && fileName.all { it.code in 0x20..0x7E }, SaveErrorCode.INVALID_INPUT)
        val out = ByteArray(FRAME_BYTES + payloadLength)
        out[0] = 0x51.toByte()
        ByteBuffer.wrap(out).order(LITTLE_ENDIAN).putInt(4, payloadLength)
        out[8] = 0xFF.toByte()
        out[9] = 0xFF.toByte()
        fileName.toByteArray(Charsets.US_ASCII).copyInto(out, 0x0A)
        updateFrameXor(out, 0)
        src.copyInto(out, FRAME_BYTES, payloadOffset, payloadOffset + payloadLength)
        return out
    }

    internal fun validateMcsBytes(mcsBytes: ByteArray) {
        checkSave(mcsBytes.size <= MAX_CONTAINER_BYTES, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val payload = mcsBytes.size - FRAME_BYTES
        checkSave(
            payload in BLOCK_BYTES..(SLOT_COUNT * BLOCK_BYTES) && payload % BLOCK_BYTES == 0,
            SaveErrorCode.INVALID_FORMAT,
        )
        val state = mcsBytes[0].toInt() and 0xFF
        checkSave(state == 0x51 || state == 0xA1, SaveErrorCode.CORRUPT_HEADER)
        val declaredSize = ByteBuffer.wrap(mcsBytes).order(LITTLE_ENDIAN).getInt(4)
        checkSave(declaredSize == payload, SaveErrorCode.CORRUPT_HEADER)
        checkSave(
            mcsBytes[FRAME_BYTES] == 'S'.code.toByte() && mcsBytes[FRAME_BYTES + 1] == 'C'.code.toByte(),
            SaveErrorCode.CORRUPT_HEADER,
        )
    }

    private fun resolveCardOffset(bytes: ByteArray): Pair<Boolean, Int> {
        return when {
            bytes.size == CARD_RAW_BYTES &&
                bytes[0] == 'M'.code.toByte() &&
                bytes[1] == 'C'.code.toByte() -> false to 0
            bytes.size == GME_TOTAL_BYTES &&
                startsWithAscii(bytes, 0, GME_MAGIC) &&
                bytes[GME_HEADER_BYTES] == 'M'.code.toByte() &&
                bytes[GME_HEADER_BYTES + 1] == 'C'.code.toByte() -> true to GME_HEADER_BYTES
            else -> throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
        }
    }

    private fun extractGmeComments(bytes: ByteArray): Map<Int, String> {
        val result = LinkedHashMap<Int, String>()
        for (slot in 0 until SLOT_COUNT) {
            val s = readAsciiNullTerminated(bytes, 0x40 + slot * 256, 256).trim()
            if (s.isNotEmpty()) result[slot] = s
        }
        return result
    }

    private fun writeHeaderFrame(card: ByteArray, offset: Int) {
        card.fill(0, offset, offset + FRAME_BYTES)
        card[offset] = 'M'.code.toByte()
        card[offset + 1] = 'C'.code.toByte()
        updateFrameXor(card, offset)
    }

    internal fun updateFrameXor(buf: ByteArray, offset: Int) {
        var xor = 0
        for (i in 0 until FRAME_BYTES - 1) {
            xor = xor xor (buf[offset + i].toInt() and 0xFF)
        }
        buf[offset + FRAME_BYTES - 1] = xor.toByte()
    }

    private fun verifyFrameXor(buf: ByteArray, offset: Int): Boolean {
        var xor = 0
        for (i in 0 until FRAME_BYTES) {
            xor = xor xor (buf[offset + i].toInt() and 0xFF)
        }
        return xor == 0
    }

    private fun mapSlotState(code: Int): Classic1SlotState = when (code) {
        0xA0 -> Classic1SlotState.FREE
        0x51 -> Classic1SlotState.USED_FIRST
        0x52 -> Classic1SlotState.USED_MIDDLE
        0x53 -> Classic1SlotState.USED_LAST
        0xA1 -> Classic1SlotState.DELETED_FIRST
        0xA2 -> Classic1SlotState.DELETED_MIDDLE
        0xA3 -> Classic1SlotState.DELETED_LAST
        else -> Classic1SlotState.RESERVED
    }

    private fun collectChainOrNull(
        headSlot: Int,
        headState: Classic1SlotState,
        rawStatuses: IntArray,
        nextPointers: IntArray,
    ): List<Int>? {
        val midCode = if (headState == Classic1SlotState.USED_FIRST) 0x52 else 0xA2
        val endCode = if (headState == Classic1SlotState.USED_FIRST) 0x53 else 0xA3
        val chain = mutableListOf(headSlot)
        var cur = headSlot
        while (true) {
            val next = nextPointers[cur]
            if (next == -1) return chain
            if (next !in 0 until SLOT_COUNT || next in chain) return null
            val nextCode = rawStatuses[next]
            if (nextCode != midCode && nextCode != endCode) return null
            chain.add(next)
            if (nextCode == endCode) {
                return if (nextPointers[next] == -1) chain else null
            }
            cur = next
        }
    }

    private fun collectValidatedActiveChain(info: Classic1CardInfo, headSlot: Int): List<Int> {
        val slot = info.slots[headSlot]
        checkSave(slot.state == Classic1SlotState.USED_FIRST, SaveErrorCode.INVALID_INPUT)
        val rawStatuses = IntArray(SLOT_COUNT) { info.slots[it].rawStatusCode }
        val nextPointers = IntArray(SLOT_COUNT) { info.slots[it].nextSlotIndex ?: -1 }
        return collectChainOrNull(headSlot, Classic1SlotState.USED_FIRST, rawStatuses, nextPointers)
            ?: throw SaveKitException(SaveErrorCode.CORRUPT_HEADER)
    }

    private fun collectValidatedDeletedChain(info: Classic1CardInfo, headSlot: Int): List<Int> {
        val slot = info.slots[headSlot]
        checkSave(slot.state == Classic1SlotState.DELETED_FIRST, SaveErrorCode.INVALID_INPUT)
        val rawStatuses = IntArray(SLOT_COUNT) { info.slots[it].rawStatusCode }
        val nextPointers = IntArray(SLOT_COUNT) { info.slots[it].nextSlotIndex ?: -1 }
        return collectChainOrNull(headSlot, Classic1SlotState.DELETED_FIRST, rawStatuses, nextPointers)
            ?: throw SaveKitException(SaveErrorCode.CORRUPT_HEADER)
    }

    private fun splitSaveFileName(name: String): Triple<String, String, String> {
        if (name.isEmpty()) return Triple("", "", "")
        val region = name.take(2)
        val product = if (name.length > 2) name.substring(2, minOf(12, name.length)) else ""
        val id = if (name.length > 12) name.substring(12) else ""
        return Triple(region, product, id)
    }

    internal fun decodeShiftJisTitle(buf: ByteArray, offset: Int, maxLen: Int): String {
        var end = 0
        while (end < maxLen) {
            val b0 = buf[offset + end].toInt() and 0xFF
            if (b0 == 0) break
            val isLead = (b0 in 0x81..0x9F) || (b0 in 0xE0..0xFC)
            if (isLead) {
                if (end + 1 >= maxLen || buf[offset + end + 1] == 0.toByte()) break
                end += 2
            } else {
                end += 1
            }
        }
        if (end == 0) return ""
        return normalizeFullWidthTitle(String(buf, offset, end, SHIFT_JIS).trim())
    }

    private fun normalizeFullWidthTitle(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '\u3000' -> append(' ')
                in '\uFF01'..'\uFF5E' -> append((ch.code - 0xFEE0).toChar())
                else -> append(ch)
            }
        }
    }.trim()

    private fun decodeSlotIconsArgb(buf: ByteArray, blockOffset: Int): List<IntArray> {
        val flag = buf[blockOffset + 2].toInt() and 0xFF
        val frameCount = when (flag) {
            0x11 -> 1
            0x12 -> 2
            0x13 -> 3
            else -> (flag and 0x0F).coerceIn(1, 3)
        }
        val orderBuf = ByteBuffer.wrap(buf).order(LITTLE_ENDIAN)
        val palette = IntArray(16) { idx ->
            val bgr555 = orderBuf.getShort(blockOffset + 0x60 + idx * 2).toInt() and 0xFFFF
            bgr555ToArgb(bgr555)
        }
        return List(frameCount) { frameIdx ->
            val framePos = blockOffset + 0x80 + frameIdx * 128
            val pixels = IntArray(ICON_PIXELS)
            for (byteIdx in 0 until 128) {
                val packed = buf[framePos + byteIdx].toInt() and 0xFF
                pixels[byteIdx * 2] = palette[packed and 0x0F]
                pixels[byteIdx * 2 + 1] = palette[(packed ushr 4) and 0x0F]
            }
            pixels
        }
    }

    internal fun bgr555ToArgb(bgr555: Int): Int {
        if (bgr555 == 0) return 0x00000000
        val r5 = bgr555 and 0x1F
        val g5 = (bgr555 ushr 5) and 0x1F
        val b5 = (bgr555 ushr 10) and 0x1F
        val r8 = (r5 shl 3) or (r5 ushr 2)
        val g8 = (g5 shl 3) or (g5 ushr 2)
        val b8 = (b5 shl 3) or (b5 ushr 2)
        return (0xFF shl 24) or (r8 shl 16) or (g8 shl 8) or b8
    }

    private fun readAsciiNullTerminated(buf: ByteArray, offset: Int, maxLen: Int): String {
        var len = 0
        while (len < maxLen && offset + len < buf.size && buf[offset + len] != 0.toByte()) {
            len++
        }
        return String(buf, offset, len, Charsets.US_ASCII)
    }

    private fun startsWithAscii(buf: ByteArray, offset: Int, expected: String): Boolean {
        if (offset + expected.length > buf.size) return false
        for (i in expected.indices) {
            if ((buf[offset + i].toInt() and 0xFF) != expected[i].code) return false
        }
        return true
    }
}
