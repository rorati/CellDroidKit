package dev.celldroid.kit.module

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import dev.celldroid.api.UiSeverity
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.modules.diffStatusLabelRes
import dev.celldroid.kit.ui.modules.resolveModuleIcon
import dev.celldroid.kit.ui.modules.severityLabelRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RichSlotUiHelpersTest {
    @Test
    fun resolveModuleIconCoversSmokeAndDiagnosticIcons() {
        val requested = listOf(
            "science",
            "language",
            "link",
            "pause",
            "image_search",
            "add_comment",
            "delete_sweep",
        )
        val resolved = requested.map { name -> resolveModuleIcon(name) }
        resolved.forEach { icon ->
            assertNotEquals(Icons.Rounded.Extension, icon)
        }
        assertEquals(requested.size, resolved.distinct().size)
        assertEquals(Icons.Rounded.Extension, resolveModuleIcon("unknown_custom_icon"))
    }

    @Test
    fun diffStatusLabelResLocalizesKnownStatusesAndIgnoresUnknown() {
        assertEquals(R.string.rich_diff_unchanged, diffStatusLabelRes("UNCHANGED"))
        assertEquals(R.string.rich_diff_unchanged, diffStatusLabelRes(" unchanged "))
        assertEquals(R.string.rich_diff_added, diffStatusLabelRes("added"))
        assertEquals(R.string.rich_diff_removed, diffStatusLabelRes("REMOVED"))
        assertEquals(R.string.rich_diff_modified, diffStatusLabelRes("Modified"))
        assertNull(diffStatusLabelRes("CUSTOM_STATUS"))
    }

    @Test
    fun severityLabelResMapsAllSeverities() {
        assertEquals(R.string.rich_audit_severity_info, severityLabelRes(UiSeverity.INFO))
        assertEquals(R.string.rich_audit_severity_success, severityLabelRes(UiSeverity.SUCCESS))
        assertEquals(R.string.rich_audit_severity_warning, severityLabelRes(UiSeverity.WARNING))
        assertEquals(R.string.rich_audit_severity_error, severityLabelRes(UiSeverity.ERROR))
    }
}
