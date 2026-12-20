package dev.celldroid.kit

import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards ensuring developer/debug diagnostics stay hidden when `BuildConfig.DEBUG == false`. */
class DebugReleaseAuditTest {
    private val appMain = ProjectSources.root.resolve("app/src/main/kotlin/dev/celldroid/kit")

    @Test
    fun performanceAndAboutAndHostScreensGateTechnicalDetailsBehindBuildConfigDebug() {
        val performance = appMain.resolve("ui/screens/performance/PerformanceScreen.kt").readText()
        assertTrue(
            "activeExecutionProfile summary must be gated by BuildConfig.DEBUG",
            performance.contains("if (BuildConfig.DEBUG && activeExecutionProfile != null)"),
        )
        assertTrue(
            "engine label in PerformanceScreen must be gated by BuildConfig.DEBUG",
            performance.contains("if (BuildConfig.DEBUG) {\n                                stringResource(R.string.settings_engine, engineLabel)"),
        )

        val pkgStudioHost = appMain.resolve("ui/screens/pkgstudio/PkgStudioHostScreen.kt").readText()
        assertTrue(
            "nativeThreads suffix in PkgStudioHostScreen subtitle must be gated by BuildConfig.DEBUG",
            pkgStudioHost.contains("if (BuildConfig.DEBUG) {\n                            \"\${stringResource(preferences.performancePolicy.labelRes)} · \${preferences.nativeThreads}t\""),
        )

        val isoToolsHost = appMain.resolve("ui/screens/isotools/IsoToolsHostScreen.kt").readText()
        assertTrue(
            "nativeThreads suffix in IsoToolsHostScreen subtitle must be gated by BuildConfig.DEBUG",
            isoToolsHost.contains("if (BuildConfig.DEBUG) {\n                                \"\${stringResource(preferences.performancePolicy.labelRes)} · \${preferences.nativeThreads}t\""),
        )

        val saveToolsHostFile = ProjectSources.root.resolve(
            "app/src/withSaveTools/kotlin/dev/celldroid/kit/ui/screens/savetools/SaveToolsHostScreen.kt",
        )
        if (saveToolsHostFile.isFile) {
            val saveToolsHost = saveToolsHostFile.readText()
            assertTrue(
                "nativeThreads suffix in SaveToolsHostScreen subtitle must be gated by BuildConfig.DEBUG",
                saveToolsHost.contains("if (BuildConfig.DEBUG) {\n                                    \"\${stringResource(preferences.performancePolicy.labelRes)} · \${preferences.nativeThreads}t\""),
            )
        }

        val about = appMain.resolve("ui/screens/settings/AboutScreen.kt").readText()
        assertTrue(
            "Diagnostics copy tile in AboutScreen must be gated by BuildConfig.DEBUG",
            about.contains("if (BuildConfig.DEBUG) {\n                        AboutLinkTile(\n                            icon = Icons.Rounded.ContentCopy"),
        )
        assertTrue(
            "7-tap build details dialog in AboutScreen must be gated by BuildConfig.DEBUG",
            about.contains("if (BuildConfig.DEBUG) {\n        CellDroidAnimatedDialog("),
        )

        val hub = appMain.resolve("ui/screens/hub/HubHomeScreen.kt").readText()
        assertTrue(
            "Debug subtitle in HubHomeScreen must be gated by BuildConfig.DEBUG",
            hub.contains("if (BuildConfig.DEBUG) {\n                            stringResource(R.string.hub_hero_subtitle_debug, debugEngineLabel)"),
        )
    }
}
