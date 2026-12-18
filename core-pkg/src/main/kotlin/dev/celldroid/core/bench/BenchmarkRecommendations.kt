package dev.celldroid.core.bench

import dev.celldroid.core.service.PkgPerformancePolicy
import java.util.Locale
import kotlin.math.abs

private fun Number.fmt() = String.format(Locale.forLanguageTag("pt-BR"), "%.1f", toDouble())

private fun BenchmarkCaseResult.rates(): String {
    val efficiency = if (cpuTimeMs > 0) "${cpuEfficiencyMbPerCpuSec.fmt()} MB/CPU-s" else "CPU sem leitura"
    return "${throughputMbPerSec.fmt()} MB/s · $efficiency"
}

private fun BenchmarkCaseResult.temperature(): String =
    if (batteryTempAfterC != null && batteryTempBeforeC != null) {
        "Δ bateria ${(batteryTempAfterC - batteryTempBeforeC).fmt()} °C"
    } else "temperatura indisponível"

internal fun recommendations(results: List<BenchmarkCaseResult>): List<String> = buildList {
    val usable = results.filter { it.error == null && it.verifiedValid != false && it.throughputMbPerSec > 0 }
    val failures = results.count { it.error != null }
    if (failures > 0) add("Casos com falha excluídos da comparação — $failures.")
    if (usable.isEmpty()) return@buildList

    // Compare somente pares com mesma carga, operação e parâmetros, com peso igual por par.
    val internal = usable.filter { it.storageKind == BenchmarkStorageKind.INTERNAL_APP.id }
        .associateBy { it.id.substringBeforeLast('-') }
    val ratios = usable.filter { it.storageKind == BenchmarkStorageKind.EXTERNAL_FUSE.id }.mapNotNull { ext ->
        val local = internal[ext.id.substringBeforeLast('-')] ?: return@mapNotNull null
        ext.throughputMbPerSec / local.throughputMbPerSec
    }
    if (ratios.isNotEmpty()) {
        val diff = 100 * (ratios.average() - 1)
        val direction = if (diff < 0) "menor" else "maior"
        add("No armazenamento compartilhado, a velocidade foi ${abs(diff).fmt()}% $direction que no interno em média (${ratios.size} pares).")
    }

    for ((cipher, mode) in listOf("AES-CTR" to "Finalizado", "SHA-1" to "Padrão")) {
        val candidates = usable.filter { it.category == "threads" && it.id.startsWith("cpu-$cipher-") }
        val peak = candidates.maxOfOrNull { it.throughputMbPerSec } ?: continue
        // Entre os perfis até 5% do pico, prefira o mais eficiente se houver tempo de CPU mensurável.
        val best = candidates.filter { it.throughputMbPerSec >= peak * 0.95 }
            .maxWith(compareBy<BenchmarkCaseResult> { it.cpuEfficiencyMbPerCpuSec }.thenBy { it.throughputMbPerSec })
        add("Modo $mode · use ${best.cryptoThreads} × CPU para conciliar velocidade e eficiência (${best.rates()}).")
    }

    for ((operation, verb) in mapOf("PACK" to "Empacotar", "UNPACK" to "Extrair", "VERIFY" to "Verificar")) {
        val rows = usable.filter { it.operation == operation }
        rows.filter { it.category == "chunk" }.maxByOrNull { it.throughputMbPerSec }?.let {
            add("$verb · melhor bloco de ${it.chunkSizeBytes / MB} MB (${it.rates()}).")
        }
        for (storage in BenchmarkStorageKind.entries) {
            rows.filter { it.category == "io" && it.storageKind == storage.id }.maxByOrNull { it.throughputMbPerSec }?.let {
                add("$verb · ${storage.label} · melhor E/S × ${it.smallIoThreads} (${it.rates()}).")
            }
        }
    }

    for ((category, label) in mapOf("policy-sequential" to "Sequencial", "policy-small" to "Arquivos pequenos")) {
        val rows = usable.filter { it.category == category }.sortedByDescending { it.cpuEfficiencyMbPerCpuSec }
        for (row in rows) {
            val policy = PkgPerformancePolicy.valueOf(row.policy).shortLabel
            add("$label · $policy · ${row.rates()} · ${row.avgActiveCores.fmt()} núcleos · " +
                "Δ RSS ${((row.rssAfterKb - row.rssBeforeKb) / 1024.0).fmt()} MB · ${row.temperature()}.")
        }
    }
    if (usable.none { it.category == "chunk" || it.category.startsWith("policy-") }) {
        val seq = usable.firstOrNull { it.category == "sequential" }
        val small = usable.firstOrNull { it.category == "small" && it.operation == "PACK" }
        if (seq != null && small != null) {
            add("Empacotamento sequencial · ${seq.rates()}. Arquivos pequenos · ${small.rates()}. " +
                "Use a varredura para ajustar os blocos e a E/S.")
        }
    }
}
