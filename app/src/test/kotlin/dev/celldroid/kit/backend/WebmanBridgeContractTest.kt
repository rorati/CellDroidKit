package dev.celldroid.kit.backend

import dev.celldroid.kit.integration.WebmanBridgeContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WebmanBridgeContractTest {

    @Test
    fun contractConstants() {
        assertEquals("com.webman.android.action.INSTALL_PKG", WebmanBridgeContract.ACTION_INSTALL_PKG)
        val extras = listOf(
            WebmanBridgeContract.EXTRA_PKG_CONTENT_ID,
            WebmanBridgeContract.EXTRA_PKG_TITLE_ID,
            WebmanBridgeContract.EXTRA_PKG_PATH,
            WebmanBridgeContract.EXTRA_IS_FAT32_SPLIT,
            WebmanBridgeContract.EXTRA_FAT32_PARTS_COUNT,
        )
        assertEquals(extras.size, extras.toSet().size)
        assertTrue(extras.all { it.startsWith("com.webman.android.extra.") })
        assertEquals("dev.celldroid.kit.fileprovider", WebmanBridgeContract.fileProviderAuthority("dev.celldroid.kit"))
    }

    @Test
    fun buildExtrasForSingleAndSplitPackages() {
        val single = WebmanBridgeContract.buildExtras("/x/a.pkg", "UP0001-PKGS00001_00-0000000000000001", "PKGS00001", false, 7)
        assertEquals("UP0001-PKGS00001_00-0000000000000001", single[WebmanBridgeContract.EXTRA_PKG_CONTENT_ID])
        assertEquals("PKGS00001", single[WebmanBridgeContract.EXTRA_PKG_TITLE_ID])
        assertEquals("/x/a.pkg", single[WebmanBridgeContract.EXTRA_PKG_PATH])
        assertEquals(false, single[WebmanBridgeContract.EXTRA_IS_FAT32_SPLIT])
        assertEquals(1, single[WebmanBridgeContract.EXTRA_FAT32_PARTS_COUNT])

        val split = WebmanBridgeContract.buildExtras("/x/a.pkg.66600", "C", "T", true, 3)
        assertEquals(true, split[WebmanBridgeContract.EXTRA_IS_FAT32_SPLIT])
        assertEquals(3, split[WebmanBridgeContract.EXTRA_FAT32_PARTS_COUNT])
    }

    @Test
    fun backendSourcesContainNoForbiddenTrademarks() {
        val forbidden = Regex("""\b(sony|playstation|ps[1-5x]|psn|psp|psvita|vita|dualshock|sixaxis)\b""", RegexOption.IGNORE_CASE)
        val base = listOf(File("src/main/kotlin/dev/celldroid/kit"), File("app/src/main/kotlin/dev/celldroid/kit"))
            .first { it.isDirectory }
        val files = listOf("storage", "service", "integration", "data", "di")
            .map { File(base, it) }
            .filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertTrue(files.isNotEmpty())
        val violations = files.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line -> forbidden.find(line)?.let { "${f.name}:${i + 1}: ${it.value}" } }
        }
        assertTrue("Marcas proibidas no backend:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun canonicalRootsExcludeSiblingDirectoriesAndPrivateExternalStorage() {
        val roots = listOf(File("/data/app/files"), File("/data/app/cache"))
        fun allowed(path: String) = WebmanBridgeContract.isShareableFile(File(path), roots)
        assertTrue(allowed("/data/app/files/p.pkg"))
        assertTrue(allowed("/data/app/cache/p.pkg"))
        assertTrue(allowed("/storage/ABCD-1234/sub/p.pkg"))
        assertTrue(allowed("/storage/emulated/0/Android/media/app/p.pkg"))
        assertTrue(allowed("/storage/emulated/0/Android/database/p.pkg"))
        for (bad in listOf(
            "/data/app/files2/p.pkg", "/data/app/cache/../secret", "/storage2/a.pkg",
            "/storage/../data/app/private", "/storage/emulated/0/Android/data/app/p.pkg",
            "/storage/emulated/0/Android/OBB/app/p.pkg", "/storage/ABCD-1234/android/data/app/p.pkg",
        )) assertTrue(bad, !allowed(bad))
    }

    @Test
    fun wmanPackageNameConstantMatchesBridgeContract() {
        assertEquals("com.webman.android", WebmanBridgeContract.WMAN_PACKAGE_NAME)
    }
}
