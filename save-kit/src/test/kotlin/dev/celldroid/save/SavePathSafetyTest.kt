package dev.celldroid.save

import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavePathSafetyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun onlyExactAndroidMountsAreTrusted() {
        for (name in listOf("/data/data", "/data/user/0", "/data/user/101", "/sdcard",
            "/storage/self", "/storage/self/primary")) {
            val path = Paths.get(name)
            assertTrue(name, SavePathSafety.isTrustedAndroidMountPrefix(path))
            assertFalse(name, SavePathSafety.isTrustedAndroidMountPrefix(path.resolve("evil")))
        }
        for (name in listOf("sdcard", "/sdcard2", "/data/user", "/data/user/-1", "/data/user/0x",
            "/data/user/0/dev.celldroid.kit/link", "/storage/emulated/0", "/tmp/link")) {
            assertFalse(name, SavePathSafety.isTrustedAndroidMountPrefix(Paths.get(name)))
        }
    }

    @Test fun rejectsUserLinksAtLeafAndInAncestors() {
        val root = temp.root.toPath()
        val dir = temp.newFolder("save").toPath()
        val data = Files.createFile(dir.resolve("data"))
        val staging = Files.createSymbolicLink(root.resolve("staging"), dir)
        val link = Files.createSymbolicLink(dir.resolve("link"), data)
        for (path in listOf(staging, staging.resolve("."), staging.resolve("data"), link)) {
            val error = assertThrows(SaveKitException::class.java) { SavePathSafety.checked(path.toFile()) }
            assertEquals(SaveErrorCode.SYMLINK_REJECTED, error.code)
        }
        assertEquals(data, SavePathSafety.checked(data.toFile()))
    }
}
