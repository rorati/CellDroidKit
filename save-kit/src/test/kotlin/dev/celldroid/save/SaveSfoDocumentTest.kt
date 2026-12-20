package dev.celldroid.save

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class SaveSfoDocumentTest {
    private fun fixture(): ByteArray {
        val data = ByteArray(1280) { (it % 71).toByte() }
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x46535000).putInt(0x101).putInt(112).putInt(192).putInt(5)
        var key = 112
        var offset = 0
        fun field(name: String, format: Int, size: Int) {
            b.putShort((key - 112).toShort()).putShort(format.toShort()).putInt(size).putInt(size).putInt(offset)
            (name + "\u0000").toByteArray().copyInto(data, key)
            key += name.length + 1
            offset += size
        }
        field("TITLE", 0x204, 24)
        field("PARAMS", 4, 1024)
        field("PARAMS2", 4, 12)
        field("UNKNOWN", 0x999, 8)
        field("ATTRIBUTE", 0x404, 4)
        data[1242] = 0
        b.putInt(1260, 3)
        return data
    }

    @Test fun preservesOpaqueFields() {
        val data = fixture()
        val doc = SaveSfoDocument.parse(data)
        assertArrayEquals(data, doc.toBytes())
        assertTrue(doc.isCopyProtected)
        doc.title = "Example"
        val edited = SaveSfoDocument.parse(doc.toBytes())
        assertEquals("Example", edited.title)
        assertArrayEquals(data.copyOfRange(216, 1240), edited.raw("PARAMS"))
        assertArrayEquals(data.copyOfRange(1240, 1252), edited.raw("PARAMS2"))
        assertArrayEquals(data.copyOfRange(216, data.size), edited.toBytes().copyOfRange(216, data.size))
    }

    @Test fun rejectsUnknownOwnerLayoutBeforeRedaction() {
        val bytes = fixture()
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(40, 1023)
        val doc = SaveSfoDocument.parse(bytes)
        val error = assertThrows(SaveKitException::class.java) { doc.redactForAnonymousExport() }
        assertEquals(SaveErrorCode.INVALID_FORMAT, error.code)
        assertArrayEquals(bytes, doc.toBytes())
    }

    @Test fun rejectsOverflow() {
        val data = fixture()
        val doc = SaveSfoDocument.parse(data)
        assertThrows(SaveKitException::class.java) { doc.title = "x".repeat(24) }
        assertArrayEquals(data, doc.toBytes())
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(32, Int.MAX_VALUE)
        assertThrows(SaveKitException::class.java) { SaveSfoDocument.parse(data) }
    }

    private fun buildAccountFixture(
        includeTopAccountId: Boolean,
        topAccountRaw: ByteArray = ByteArray(16),
        paramsAccountAscii: String? = null,
    ): ByteArray {
        val entries = mutableListOf<Triple<String, Int, ByteArray>>()
        if (includeTopAccountId) {
            entries += Triple("ACCOUNT_ID", 0x0004, topAccountRaw)
        }
        val params = ByteArray(1024)
        val pb = ByteBuffer.wrap(params).order(ByteOrder.LITTLE_ENDIAN)
        pb.putInt(0x18, 1)
        pb.putInt(0x2C, 1)
        params[0x1C] = 0x5A
        paramsAccountAscii?.toByteArray(Charsets.US_ASCII)?.copyInto(params, 0x30)
        entries += Triple("PARAMS", 0x0004, params)

        val keyTable = entries.joinToString("") { it.first + "\u0000" }.toByteArray(Charsets.US_ASCII)
        val paddedKeyLen = ((keyTable.size + 3) / 4) * 4
        val keysOffset = 20 + entries.size * 16
        val dataOffset = keysOffset + paddedKeyLen
        val totalData = entries.sumOf { it.third.size }
        val out = ByteArray(dataOffset + totalData)
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, 0x46535000).putInt(4, 0x101).putInt(8, keysOffset).putInt(12, dataOffset).putInt(16, entries.size)
        keyTable.copyInto(out, keysOffset)
        var kPos = 0
        var dPos = 0
        entries.forEachIndexed { idx, (name, fmt, bytes) ->
            val slot = 20 + idx * 16
            b.putShort(slot, kPos.toShort()).putShort(slot + 2, fmt.toShort())
                .putInt(slot + 4, bytes.size).putInt(slot + 8, bytes.size).putInt(slot + 12, dPos)
            bytes.copyInto(out, dataOffset + dPos)
            kPos += name.length + 1
            dPos += bytes.size
        }
        return out
    }

    @Test fun handlesHalfUnboundZeroAccountAndFallbackOnlyWhenKeyAbsent() {
        val halfUnbound = SaveSfoDocument.parse(
            buildAccountFixture(
                includeTopAccountId = true,
                topAccountRaw = ByteArray(16),
                paramsAccountAscii = "0123456789abcdef",
            ),
        )
        assertTrue(halfUnbound.hasAccountIdField)
        assertNull(halfUnbound.topAccountIdAsciiHex)
        assertNull(halfUnbound.accountIdAsciiHex)
        assertFalse(halfUnbound.isAccountBound)
        assertEquals("0123456789abcdef", halfUnbound.paramsAccountIdAsciiHex)
        assertTrue(halfUnbound.hasResidualParamsAccountId)
        val extracted = halfUnbound.extractOwnerProfile("half", "Half")!!
        assertNull(extracted.accountIdAsciiHex)
        extracted.clear()

        val allAsciiZero = SaveSfoDocument.parse(
            buildAccountFixture(
                includeTopAccountId = true,
                topAccountRaw = "0".repeat(16).toByteArray(Charsets.US_ASCII),
                paramsAccountAscii = "0".repeat(16),
            ),
        )
        assertNull(allAsciiZero.topAccountIdAsciiHex)
        assertNull(allAsciiZero.accountIdAsciiHex)
        assertFalse(allAsciiZero.isAccountBound)
        assertFalse(allAsciiZero.hasResidualParamsAccountId)

        val fallbackWhenAbsent = SaveSfoDocument.parse(
            buildAccountFixture(
                includeTopAccountId = false,
                paramsAccountAscii = "fedcba9876543210",
            ),
        )
        assertFalse(fallbackWhenAbsent.hasAccountIdField)
        assertEquals("fedcba9876543210", fallbackWhenAbsent.accountIdAsciiHex)
        assertTrue(fallbackWhenAbsent.isAccountBound)

        halfUnbound.redactForAnonymousExport()
        val redacted = SaveSfoDocument.parse(halfUnbound.toBytes())
        assertNull(redacted.topAccountIdAsciiHex)
        assertNull(redacted.paramsAccountIdAsciiHex)
        assertFalse(redacted.hasResidualParamsAccountId)
        assertNull(redacted.extractOwnerProfile("check", "check"))
    }

    @Test fun rejectsZeroCapacityUtf8AccountIdAtomicallyBeforeMutatingParams() {
        val entries = listOf(
            Triple("ACCOUNT_ID", 0x0204, ByteArray(0)),
            Triple(
                "PARAMS",
                0x0004,
                ByteArray(1024).also { arr ->
                    val pb = ByteBuffer.wrap(arr).order(ByteOrder.LITTLE_ENDIAN)
                    pb.putInt(0x18, 5)
                    pb.putInt(0x2C, 5)
                    arr[0x1C] = 0x7A
                    "0123456789abcdef".toByteArray(Charsets.US_ASCII).copyInto(arr, 0x30)
                },
            ),
        )
        val keyTable = entries.joinToString("") { it.first + "\u0000" }.toByteArray(Charsets.US_ASCII)
        val paddedKeyLen = ((keyTable.size + 3) / 4) * 4
        val keysOffset = 20 + entries.size * 16
        val dataOffset = keysOffset + paddedKeyLen
        val out = ByteArray(dataOffset + entries.sumOf { it.third.size })
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, 0x46535000).putInt(4, 0x101).putInt(8, keysOffset).putInt(12, dataOffset).putInt(16, entries.size)
        keyTable.copyInto(out, keysOffset)
        var kPos = 0
        var dPos = 0
        entries.forEachIndexed { idx, (name, fmt, bytes) ->
            val slot = 20 + idx * 16
            b.putShort(slot, kPos.toShort()).putShort(slot + 2, fmt.toShort())
                .putInt(slot + 4, bytes.size).putInt(slot + 8, bytes.size).putInt(slot + 12, dPos)
            bytes.copyInto(out, dataOffset + dPos)
            kPos += name.length + 1
            dPos += bytes.size
        }
        val doc = SaveSfoDocument.parse(out)
        val err = assertThrows(SaveKitException::class.java) { doc.redactForAnonymousExport() }
        assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
        assertArrayEquals(out, doc.toBytes())
        assertEquals(5u, doc.paramsUserId1)
        assertEquals(0x7A.toByte(), doc.paramsPsid!![0])
        assertEquals("0123456789abcdef", doc.paramsAccountIdAsciiHex)
    }
}
