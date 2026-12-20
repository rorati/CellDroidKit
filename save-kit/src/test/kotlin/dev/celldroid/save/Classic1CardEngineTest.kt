package dev.celldroid.save

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.charset.Charset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Classic1CardEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private fun buildSyntheticMcs(
        fileName: String = "BASLUS-01234SAVE01",
        title: String = "ＲＰＧ　セーブ１",
        blocks: Int = 1,
        iconFrames: Int = 3,
    ): ByteArray {
        val payloadBytes = blocks * Classic1CardEngine.BLOCK_BYTES
        val mcs = ByteArray(Classic1CardEngine.FRAME_BYTES + payloadBytes)
        val b = ByteBuffer.wrap(mcs).order(LITTLE_ENDIAN)

        // 128 B directory frame
        mcs[0] = 0x51.toByte()
        b.putInt(4, payloadBytes)
        mcs[8] = 0xFF.toByte()
        mcs[9] = 0xFF.toByte()
        fileName.toByteArray(Charsets.US_ASCII).copyInto(mcs, 0x0A)
        Classic1CardEngine.updateFrameXor(mcs, 0)

        // Data block 0 ("SC" + icon flags + Shift-JIS title + 16-color BGR555 palette + 16x16 4-bpp frames)
        val dOff = Classic1CardEngine.FRAME_BYTES
        mcs[dOff] = 'S'.code.toByte()
        mcs[dOff + 1] = 'C'.code.toByte()
        mcs[dOff + 2] = (0x10 or iconFrames.coerceIn(1, 3)).toByte()
        mcs[dOff + 3] = blocks.toByte()

        val sjis = title.toByteArray(Charset.forName("Shift_JIS"))
        sjis.copyInto(mcs, dOff + 4, 0, minOf(63, sjis.size))

        // Palette: color 0 = 0x0000 (transparent), color 1 = pure red (0x001F), color 2 = pure blue (0x7C00)
        b.putShort(dOff + 0x60 + 0, 0x0000.toShort())
        b.putShort(dOff + 0x60 + 2, 0x001F.toShort())
        b.putShort(dOff + 0x60 + 4, 0x7C00.toShort())

        for (frame in 0 until iconFrames) {
            val fOff = dOff + 0x80 + frame * 128
            // Pixel 0 = color 1 (low nibble), Pixel 1 = color 2 (high nibble) on frame 0; swapped on frame 1
            mcs[fOff] = if (frame % 2 == 0) 0x21.toByte() else 0x12.toByte()
        }

        for (i in 0x200 until payloadBytes) {
            mcs[dOff + i] = ((i * 13 + blocks) and 0xFF).toByte()
        }
        return mcs
    }

    @Test
    fun emptyCardMultiBlockInjectInspectDeleteUndeleteAndHeaderEdit() {
        var card = Classic1CardEngine.createEmptyCard()
        assertEquals(131_072, card.size)

        val cardFile = temp.newFile("test.mcr").apply { writeBytes(card) }
        assertEquals(SaveFormatKind.CLASSIC1_CARD, SaveDirectoryDetector.detectFile(cardFile))

        val initialInfo = Classic1CardEngine.inspectCard(card)
        assertTrue(initialInfo.headerXorValid)
        assertEquals(15, initialInfo.freeSlots)
        assertEquals(0, initialInfo.usedSlots)

        // Inject 3-block save (24 KiB) with 3 animated icon frames and Shift-JIS title
        val multiMcs = buildSyntheticMcs(
            fileName = "BASLUS-00777SLOT01",
            title = "ＲＰＧ　セーブ１",
            blocks = 3,
            iconFrames = 3,
        )
        val mcsFile = temp.newFile("single.mcs").apply { writeBytes(multiMcs) }
        assertEquals(SaveFormatKind.CLASSIC1_SINGLE, SaveDirectoryDetector.detectFile(mcsFile))

        card = Classic1CardEngine.injectSlotMcs(card, multiMcs)
        // Reject duplicate injection
        assertEquals(
            SaveErrorCode.FILE_EXISTS,
            assertThrows(SaveKitException::class.java) {
                Classic1CardEngine.injectSlotMcs(card, multiMcs)
            }.code,
        )

        val afterInject = Classic1CardEngine.inspectCard(card)
        assertEquals(12, afterInject.freeSlots)
        assertEquals(3, afterInject.usedSlots)
        val slot0 = afterInject.slots[0]
        assertEquals(Classic1SlotState.USED_FIRST, slot0.state)
        assertEquals(Classic1SlotState.USED_MIDDLE, afterInject.slots[1].state)
        assertEquals(Classic1SlotState.USED_LAST, afterInject.slots[2].state)
        assertEquals(listOf(0, 1, 2), slot0.linkedSlots)
        assertEquals("BA", slot0.region)
        assertEquals("SLUS-00777", slot0.productCode)
        assertEquals("SLOT01", slot0.identifier)
        assertEquals("RPG セーブ1", slot0.title)
        assertTrue(slot0.xorValid)
        assertEquals(3, slot0.iconFramesArgb.size)
        assertEquals(256, slot0.iconFramesArgb[0].size)
        // Pixel 0 = opaque red (0xFFFF0000), Pixel 1 = opaque blue (0xFF0000FF), Pixel 2 = transparent (0x00000000)
        assertEquals(0xFFFF0000.toInt(), slot0.iconFramesArgb[0][0])
        assertEquals(0xFF0000FF.toInt(), slot0.iconFramesArgb[0][1])
        assertEquals(0x00000000, slot0.iconFramesArgb[0][2])
        assertEquals(0xFF0000FF.toInt(), slot0.iconFramesArgb[1][0])

        val extracted = Classic1CardEngine.extractSlotMcs(card, 0)
        assertArrayEquals(multiMcs, extracted)

        // Delete multi-block chain (0xA1 -> 0xA2 -> 0xA3) and verify recoverable state
        val deletedCard = Classic1CardEngine.deleteSlot(card, 0)
        val deletedInfo = Classic1CardEngine.inspectCard(deletedCard)
        assertEquals(3, deletedInfo.recoverableDeletedSlots)
        assertEquals(Classic1SlotState.DELETED_FIRST, deletedInfo.slots[0].state)
        assertEquals(Classic1SlotState.DELETED_MIDDLE, deletedInfo.slots[1].state)
        assertEquals(Classic1SlotState.DELETED_LAST, deletedInfo.slots[2].state)
        assertTrue(deletedInfo.slots[0].isRecoverable)

        // Undelete and verify exact restoration
        val restoredCard = Classic1CardEngine.undeleteSlot(deletedCard, 0)
        assertArrayEquals(multiMcs, Classic1CardEngine.extractSlotMcs(restoredCard, 0))

        // Update slot header (re-region BA -> BE)
        val updatedCard = Classic1CardEngine.updateSlotHeader(restoredCard, 0, "BE", "SLES-00777", "EU01")
        val updatedSlot = Classic1CardEngine.inspectCard(updatedCard).slots[0]
        assertEquals("BE", updatedSlot.region)
        assertEquals("SLES-00777", updatedSlot.productCode)
        assertEquals("EU01", updatedSlot.identifier)
        assertTrue(updatedSlot.xorValid)
    }

    @Test
    fun gmeAndSingleSaveFormatConversionsRoundTrip() {
        val singleMcs = buildSyntheticMcs(fileName = "BISLPS-00100DATA", title = "Test Save", blocks = 1, iconFrames = 1)
        val card = Classic1CardEngine.injectSlotMcs(Classic1CardEngine.createEmptyCard(), singleMcs)

        val gme = Classic1CardEngine.convertMcrToGme(card, mapOf(0 to "Slot zero note"))
        assertEquals(134_976, gme.size)
        val gmeFile = temp.newFile("card.gme").apply { writeBytes(gme) }
        assertEquals(SaveFormatKind.CLASSIC1_CARD, SaveDirectoryDetector.detectFile(gmeFile))

        val gmeInfo = Classic1CardEngine.inspectCard(gme)
        assertTrue(gmeInfo.isGmeContainer)
        assertEquals("Slot zero note", gmeInfo.gmeComments[0])
        assertArrayEquals(singleMcs, Classic1CardEngine.extractSlotMcs(gme, 0))
        assertArrayEquals(card, Classic1CardEngine.convertGmeToMcr(gme))

        // .mcs -> 54-byte AR single format (.psx / .ps1) -> .mcb -> .mcs
        val ar54 = Classic1CardEngine.convertSingleFormat(
            singleMcs,
            Classic1SingleFormat.MCS,
            Classic1SingleFormat.HEADER_54_AR,
        )
        assertEquals(54 + 8_192, ar54.size)
        val arFile = temp.newFile("save.ar54").apply { writeBytes(ar54) }
        assertEquals(SaveFormatKind.CLASSIC1_SINGLE, SaveDirectoryDetector.detectFile(arFile))

        val mcb = Classic1CardEngine.convertSingleFormat(
            ar54,
            Classic1SingleFormat.HEADER_54_AR,
            Classic1SingleFormat.MCB,
        )
        val roundTrippedMcs = Classic1CardEngine.convertSingleFormat(
            mcb,
            Classic1SingleFormat.MCB,
            Classic1SingleFormat.MCS,
        )
        assertArrayEquals(singleMcs, roundTrippedMcs)

        assertEquals(Classic1SingleFormat.MCS, Classic1SingleFormat.fromFileName("SLOT1.MCS"))
        assertEquals(Classic1SingleFormat.MCB, Classic1SingleFormat.fromFileName("SLOT1.mcb"))
    }
}
