package dev.celldroid.kit.data

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.kit.crypto.NativeCryptoEngine
import java.util.concurrent.ConcurrentHashMap

/**
 * Seleciona o motor criptográfico: nativo (C11, multithread) quando a biblioteca está disponível,
 * senão o motor JVM puro. Os motores são reutilizados por quantidade de threads.
 */
class PkgCryptoProvider(
    private val nativeFactory: (Int) -> PkgCryptoEngine? = { threads -> NativeCryptoEngine.createOrNull(threads) },
) {
    private val engines = ConcurrentHashMap<Int, PkgCryptoEngine>()
    private val jvmEngine: PkgCryptoEngine by lazy { JvmPkgCryptoEngine() }

    fun engineFor(threads: Int): PkgCryptoEngine {
        val t = threads.coerceIn(1, MAX_THREADS)
        return engines.getOrPut(t) {
            runCatching { nativeFactory(t) }.getOrNull() ?: jvmEngine
        }
    }

    fun isNativeAvailable(): Boolean = runCatching { nativeFactory(1) != null }.getOrDefault(false)

    /** Aceleração por hardware do motor ativo (ex.: "ARMv8 AES+SHA1"), ou `null` sem aceleração. */
    fun hardwareAcceleration(threads: Int): String? = engineFor(threads).hardwareAcceleration

    /**
     * Rótulo legível do motor ativo, por exemplo "Nativo (C11 · ARMv8 HW) · 4 threads" (instruções
     * de hardware ativas), "Nativo (C11) · 4 threads" (caminho portátil) ou "JVM".
     */
    fun activeEngineLabel(threads: Int): String {
        val engine = engineFor(threads)
        return if (engine === jvmEngine) {
            engine.engineName
        } else {
            val t = threads.coerceIn(1, MAX_THREADS)
            "${engine.engineName} · $t ${if (t == 1) "thread" else "threads"}"
        }
    }

    companion object {
        const val MAX_THREADS = 16
    }
}
