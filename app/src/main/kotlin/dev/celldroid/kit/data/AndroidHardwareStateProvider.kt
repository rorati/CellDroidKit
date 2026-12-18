package dev.celldroid.kit.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import dev.celldroid.kit.BuildConfig
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.service.CpuTopology
import dev.celldroid.core.service.HardwareSnapshot
import dev.celldroid.core.service.HardwareStateProvider
import dev.celldroid.core.service.ThermalLevel
import java.util.Locale

/**
 * Coleta o estado real do aparelho (topologia de núcleos, memória livre, modo de economia
 * e nível térmico) para orientar o governador adaptativo do `:core-pkg`.
 */
class AndroidHardwareStateProvider(context: Context) : HardwareStateProvider {
    private val appContext = context.applicationContext
    private val activityManager by lazy {
        appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    }
    private val powerManager by lazy {
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }

    override fun snapshot(engine: PkgCryptoEngine): HardwareSnapshot {
        val topology = CpuTopology.detect()
        val am = activityManager
        val pm = powerManager

        val memInfo = ActivityManager.MemoryInfo()
        var availMem = 512L * 1024 * 1024
        var totalMem = 2048L * 1024 * 1024
        var isLowRam = false
        if (am != null) {
            runCatching {
                am.getMemoryInfo(memInfo)
                if (memInfo.availMem > 0L) availMem = memInfo.availMem
                if (memInfo.totalMem > 0L) totalMem = memInfo.totalMem
                isLowRam = am.isLowRamDevice || memInfo.lowMemory
            }
        }

        val powerSave = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            runCatching { mapThermalStatus(pm.currentThermalStatus) }.getOrDefault(ThermalLevel.NOMINAL)
        } else {
            ThermalLevel.NOMINAL
        }

        return HardwareSnapshot(
            topology = topology,
            is64BitProcess = android.os.Process.is64Bit(),
            availableMemoryBytes = availMem,
            totalMemoryBytes = totalMem,
            isLowRamDevice = isLowRam,
            thermalLevel = thermal,
            isPowerSaveMode = powerSave,
            isNativeEngine = engine.isNative,
            hasHwAes = engine.hasHardwareAes,
            hasHwSha1 = engine.hasHardwareSha1,
        )
    }

    fun formatHardwareSummary(engine: PkgCryptoEngine, isDebugBuild: Boolean): String {
        val snap = snapshot(engine)
        val topoText = if (snap.topology.isHeterogeneous) {
            "${snap.topology.totalCores} núcleos (${snap.topology.performanceCores} perf + ${snap.topology.efficiencyCores} efic)"
        } else {
            "${snap.topology.totalCores} núcleos"
        }
        val availGb = snap.availableMemoryBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val totalGb = snap.totalMemoryBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val memText = String.format(Locale.ROOT, "%.1f/%.1f GB RAM", availGb, totalGb)
        val thermalText = "Térmica ${snap.thermalLevel.label.lowercase(Locale.ROOT)}"
        val abiText = activeAbiLabel(snap.is64BitProcess)
        val buildText = "v${BuildConfig.VERSION_NAME} ${if (isDebugBuild) "Debug" else "Release"}"
        return buildString {
            append(topoText)
            append(" · ")
            append(abiText)
            append(" · ")
            append(memText)
            append(" · ")
            append(thermalText)
            if (snap.isPowerSaveMode) append(" · Economia")
            append(" · ")
            append(buildText)
        }
    }

    private fun activeAbiLabel(is64Bit: Boolean): String {
        val abi = activeProcessAbi(is64Bit)
        return if (is64Bit) "64 bits ($abi)" else "32 bits ($abi)"
    }

    /** ABI efetiva do processo em execução (`arm64-v8a`, `armeabi-v7a`, etc.). */
    fun activeProcessAbi(is64Bit: Boolean = android.os.Process.is64Bit()): String {
        val abis64 = runCatching { Build.SUPPORTED_64_BIT_ABIS }.getOrNull()
        val abis32 = runCatching { Build.SUPPORTED_32_BIT_ABIS }.getOrNull()
        return selectProcessAbi(is64Bit, abis64, abis32)
    }

    companion object {
        internal fun selectProcessAbi(
            is64Bit: Boolean,
            supported64BitAbis: Array<String>?,
            supported32BitAbis: Array<String>?,
        ): String {
            val candidates = if (is64Bit) supported64BitAbis else supported32BitAbis
            return candidates?.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: if (is64Bit) "arm64-v8a" else "armeabi-v7a"
        }
    }

    private fun mapThermalStatus(status: Int): ThermalLevel = when (status) {
        PowerManager.THERMAL_STATUS_NONE,
        PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.NOMINAL
        PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
        PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
        PowerManager.THERMAL_STATUS_CRITICAL,
        PowerManager.THERMAL_STATUS_EMERGENCY,
        PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalLevel.CRITICAL
        else -> ThermalLevel.NOMINAL
    }
}
