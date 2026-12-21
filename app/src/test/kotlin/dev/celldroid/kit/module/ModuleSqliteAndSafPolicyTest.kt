package dev.celldroid.kit.module

import android.content.ContextWrapper
import dev.celldroid.api.ModuleMultiDocumentPicker
import dev.celldroid.api.ModuleSqlDatabaseService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModuleSqliteAndSafPolicyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun sqliteServiceRejectsUnsafeDatabaseNames() {
        val service = ModuleSqliteDatabaseServiceImpl(ContextWrapper(null), "downloads-updates")
        for (bad in listOf("", "../escape", "a/b", "UPPER", "name.db", "a".repeat(33))) {
            try {
                service.openDatabase(bad)
                fail("Nome inseguro deveria ter sido rejeitado: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun hostServicesImplementsOptionalApiV2MultiPickerAndSqlInterfaces() {
        val types = HostServicesImpl::class.java.interfaces.toSet()
        assertTrue(ModuleMultiDocumentPicker::class.java in types)
        assertTrue(ModuleSqlDatabaseService::class.java in types)
        assertTrue(HostServicesImpl.isSharedStoragePath("/storage/emulated/0/Download/catalog.tsv"))
        assertTrue(!HostServicesImpl.isSharedStoragePath("/storage/emulated/0/Android/data/evil/file.tsv"))
    }
}
