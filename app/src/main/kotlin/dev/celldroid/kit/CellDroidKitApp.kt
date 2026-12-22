package dev.celldroid.kit

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import dev.celldroid.kit.di.AppContainer
import dev.celldroid.core.service.PkgRuntimeMemory

class CellDroidKitApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = runCatching { am?.isLowRamDevice == true }.getOrDefault(false)
        val is64Bit = android.os.Process.is64Bit()
        val poolBudget = when {
            !is64Bit && isLowRam -> 4L * 1024 * 1024
            !is64Bit || isLowRam -> 8L * 1024 * 1024
            else -> 32L * 1024 * 1024
        }
        PkgRuntimeMemory.configurePoolBudget(poolBudget)
        container = AppContainer(this)
        container.cdkModuleRegistry.startBootstrapAsync(container.appScope)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> PkgRuntimeMemory.releaseIdleBuffers()
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> PkgRuntimeMemory.trimBuffersTo(
                (if (android.os.Process.is64Bit()) 8L else 4L) * 1024 * 1024,
            )
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        PkgRuntimeMemory.releaseIdleBuffers()
    }
}
