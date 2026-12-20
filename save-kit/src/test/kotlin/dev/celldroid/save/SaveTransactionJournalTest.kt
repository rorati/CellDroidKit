package dev.celldroid.save

import org.junit.Assert.*
import org.junit.*
import org.junit.rules.TemporaryFolder

class SaveTransactionJournalTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun isolatesCorruptionAndRecoversMissingOrInvalidPrimary() {
        val dir = temp.newFolder()
        val journal = SaveTransactionJournal(dir)
        val record = journal.create(SaveTransaction(kind = "RESTORE", targetIdentifier = "slot"))
        val primary = dir.resolve("${record.id}.json")
        val backup = dir.resolve("${record.id}.json.bak")
        assertTrue(primary.renameTo(backup))
        dir.resolve("bad.json").writeText("broken")
        assertEquals(JournalPendingReport(listOf(record), listOf("bad")), journal.listPendingReport())
        assertThrows(SaveKitException::class.java) { journal.create(record) }
        primary.writeText("broken")
        assertEquals(listOf(record), journal.listPending())
        journal.complete(record.id)
        assertFalse(backup.exists())
        assertTrue(journal.listPending().isEmpty())
        assertTrue(dir.listFiles()!!.none { it.extension == "tmp" })
    }

    @Test fun recoversAfterRestart() {
        val dir = temp.newFolder()
        val journal = SaveTransactionJournal(dir)
        val record = journal.create(SaveTransaction(kind = "RESTORE", targetIdentifier = "slot"))
        assertThrows(SaveKitException::class.java) { journal.create(record) }
        val next = journal.markPhase(record.id, "STAGED", SaveErrorCode.IO_ERROR)
        val restarted = SaveTransactionJournal(dir)
        assertEquals(listOf(next), restarted.listPending())
        restarted.complete(record.id)
        assertTrue(SaveTransactionJournal(dir).listPending().isEmpty())
        restarted.discard(record.id)
        assertTrue(dir.listFiles()!!.isEmpty())
    }
}
