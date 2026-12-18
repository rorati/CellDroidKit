package dev.celldroid.kit.backend

import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.SafSplitStyle
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.storage.validateRelativeSafPath
import dev.celldroid.core.service.PkgPathTraversalException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.IOException

class StorageAccessManagerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun downloadsRequireReadableRawAbsolutePaths() {
        val file = tmp.newFile("arquivo.pkg")
        assertEquals(file, StorageAccessManager.readableDownload("raw:${file.absolutePath}"))
        assertNull(StorageAccessManager.readableDownload(file.absolutePath))
        assertNull(StorageAccessManager.readableDownload("raw:relativo.pkg"))
        assertNull(StorageAccessManager.readableDownload("raw:${file.absolutePath}.ausente"))
        assertNull(StorageAccessManager.readableDownload("42"))
    }

    @Test
    fun documentIdsMapHomeAndRejectMalformedVolumesAndTraversal() {
        fun path(id: String) = StorageAccessManager.documentIdToFile(id)?.path
        assertEquals("/storage/emulated/0/Documents", path("home:"))
        assertEquals("/storage/emulated/0/Documents/a/b.pkg", path("HoMe:a/b.pkg"))
        assertEquals("/storage/emulated/0/a.pkg", path("PRIMARY:a.pkg"))
        assertEquals("/storage/A_1-B/a.pkg", path("A_1-B:a.pkg"))
        for (bad in listOf(":/x", "abc", "../sd:x", "a.b:x", "á:x", "a b:x", "primary:../x", "home:dir/../x")) {
            assertNull(bad, path(bad))
        }
    }

    @Test
    fun nestedSplitDocumentsUseTheActualParent() {
        assertEquals("A:raiz/sub", SafSourceOpener.parentDocumentId("A:raiz/sub/a.pkg.66600", "A:raiz"))
        assertEquals("A:", SafSourceOpener.parentDocumentId("A:a.pkg.66600", "A:"))
        assertEquals("raiz", SafSourceOpener.parentDocumentId("opaco", "raiz"))
        val style = SafSplitStyle.PKG_666XX
        val names = listOf("a.pkg.66600", "A.PKG.66601", "a.pkg.66602")
        assertEquals(names, SafSourceOpener.sequentialPartNames(names.reversed(), names[1], style))
        assertThrows(IOException::class.java) {
            SafSourceOpener.sequentialPartNames(listOf(names.first(), names.last()), names.first(), style)
        }
        assertThrows(IOException::class.java) {
            SafSourceOpener.sequentialPartNames(listOf("a.iso.1"), "a.iso", SafSplitStyle.ISO_DOT_INDEX)
        }
    }

    @Test
    fun isolatedDotsAreRejectedWithoutBlockingHiddenFiles() {
        for (path in listOf(".", "./x", "a/.", "a/./b", "a\\..\\b", "..")) {
            assertThrows(PkgPathTraversalException::class.java) { validateRelativeSafPath(path) }
        }
        assertEquals("a/.config", validateRelativeSafPath("a/.config"))
    }
}
