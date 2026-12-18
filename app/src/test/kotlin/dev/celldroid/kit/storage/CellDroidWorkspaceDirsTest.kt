package dev.celldroid.kit.storage

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CellDroidWorkspaceDirsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun ensureWorkspaceStructureCreatesPkgStudioAndModulesSubfolders() {
        val root = File(tmp.root, "CellDroidKit")
        assertTrue(CellDroidWorkspaceDirs.ensureWorkspaceStructure(root))

        val pkgStudio = File(root, CellDroidWorkspaceDirs.PKG_STUDIO_DIR_NAME)
        assertTrue(pkgStudio.isDirectory)
        for (sub in PkgStudioSubdir.entries) {
            assertTrue("Expected subdir ${sub.dirName}", File(pkgStudio, sub.dirName).isDirectory)
        }
        assertFalse(PkgStudioSubdir.entries.any { it.dirName.equals("ISO", ignoreCase = true) })

        val modulesRoot = File(root, CellDroidWorkspaceDirs.MODULES_DIR_NAME)
        assertTrue(modulesRoot.isDirectory)
        assertEquals(
            File(modulesRoot, "_bad_id"),
            CellDroidWorkspaceDirs.moduleOutputDir(root, "../bad:id"),
        )
        assertFalse(CellDroidWorkspaceDirs.sanitizeDirName("...").contains('/'))
    }

    @Test
    fun migrateLegacyDefaultOutputDirMovesFromDownloadToStorageRoot() {
        assertEquals(
            "/storage/emulated/0/CellDroidKit",
            CellDroidWorkspaceDirs.migrateLegacyDefaultOutputDir("/storage/emulated/0/Download/CellDroidKit"),
        )
        assertEquals(
            "/sdcard/CellDroidKit",
            CellDroidWorkspaceDirs.migrateLegacyDefaultOutputDir("/sdcard/Download/CellDroidKit/"),
        )
        assertEquals(
            "/storage/emulated/0/CustomToolDir",
            CellDroidWorkspaceDirs.migrateLegacyDefaultOutputDir("/storage/emulated/0/CustomToolDir"),
        )
    }
}
