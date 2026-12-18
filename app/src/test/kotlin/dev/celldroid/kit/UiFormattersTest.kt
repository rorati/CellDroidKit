package dev.celldroid.kit

import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgSummaryUi
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.model.SfoValueType
import dev.celldroid.kit.ui.components.decodeImageBitmapOrNull
import dev.celldroid.kit.ui.components.defaultResignOutputFile
import dev.celldroid.kit.ui.components.defaultUnpackFolder
import dev.celldroid.kit.ui.components.formatEta
import dev.celldroid.kit.ui.components.formatSpeedMb
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.core.sfo.SfoEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class UiFormattersTest {
    @Test
    fun formatsEtaAndSpeedCleanly() {
        assertEquals("—", formatEta(null))
        assertEquals("—", formatEta(-1))
        assertEquals("42s", formatEta(42))
        assertEquals("3m 05s", formatEta(185))
        assertEquals("1h 05m", formatEta(3900))

        assertEquals("—", formatSpeedMb(0.0))
        assertEquals("512 KB/s", formatSpeedMb(512.0 * 1024.0))
        assertEquals("120.5 MB/s", formatSpeedMb(120.5 * 1024.0 * 1024.0))
    }

    @Test
    fun buildsUnpackFolderAndResignOutputNames() {
        val summary = PkgSummaryUi(
            id = "1",
            fileName = "meu pacote.pkg",
            filePath = "/tmp/meu pacote.pkg",
            title = "App",
            titleId = "HOME/001",
            contentId = "UP0001-HOME00001_00-0000000000000000",
            categoryLabel = "Aplicativo",
            appVersion = "01.00",
            outputMode = PkgOutputMode.DEBUG_STANDARD,
            packProfile = PkgPackProfile.STANDARD_APP,
            totalSizeBytes = 1024L,
            itemCount = 1,
        )
        assertEquals(File("/out", "HOME_001_extraido"), defaultUnpackFolder("/out", summary))
        assertEquals(
            File("/out", "jogo_finalizado.pkg"),
            defaultResignOutputFile("/out", File("/in/jogo.pkg.66600"), PkgOutputMode.FINALIZED_HAN),
        )
        assertEquals(
            File("/out", "jogo_padrao.pkg"),
            defaultResignOutputFile("/out", File("/in/jogo.pkg"), PkgOutputMode.DEBUG_STANDARD),
        )
    }

    @Test
    fun applySfoFieldsRemovesDeletedKeys() {
        val doc = SfoDocument(
            listOf(
                SfoEntry.string("TITLE", "Teste", 128),
                SfoEntry.string("EXTRA_KEY", "abc", 16),
                SfoEntry.int32("PARENTAL_LEVEL", 1),
            ),
        )
        val remainingFields = listOf(
            SfoFieldUi("TITLE", "Título", "Teste Novo", SfoValueType.UTF8, 128, true),
            SfoFieldUi("PARENTAL_LEVEL", "Classificação", "3", SfoValueType.INT32, 4, true),
        )
        val updated = RealPkgWorkspaceRepository.applySfoFields(doc, remainingFields)
        assertEquals("Teste Novo", updated.title)
        assertEquals(3, updated.parentalLevel)
        assertNull(updated["EXTRA_KEY"])
    }

    @Test
    fun decodeImageBitmapHandlesNullOrEmptySafely() {
        assertNull(decodeImageBitmapOrNull(null))
        assertNull(decodeImageBitmapOrNull(ByteArray(0)))
    }
}
