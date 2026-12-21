package dev.celldroid.kit.model

/**
 * Regras puras para ordenação personalizada dos módulos na tela inicial e na aba Módulos.
 */
object ModuleOrderRules {
    const val BUILTIN_PKG_STUDIO_ID = "builtin-pkg-studio"
    const val BUILTIN_ISO_TOOLS_ID = "builtin-iso-tools"
    const val BUILTIN_SAVE_TOOLS_ID = "builtin-save-tools"

    fun normalizeSavedOrder(order: List<String>): List<String> {
        if (order.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>(order.size)
        for (raw in order) {
            val clean = raw.trim()
            if (clean.isNotEmpty()) {
                seen += clean
            }
        }
        return seen.toList()
    }

    /**
     * Ordena [items] usando [idOf] conforme [savedOrder].
     * Itens ainda não presentes em [savedOrder] são acrescentados ao fim mantendo sua ordem relativa.
     */
    fun <T> sortBySavedOrder(
        items: List<T>,
        savedOrder: List<String>,
        idOf: (T) -> String,
    ): List<T> {
        if (savedOrder.isEmpty() || items.size <= 1) return items
        val rank = HashMap<String, Int>(savedOrder.size)
        savedOrder.forEachIndexed { index, id ->
            rank.putIfAbsent(id, index)
        }
        val ordered = ArrayList<Pair<Int, T>>(items.size)
        val trailing = ArrayList<T>()
        for (item in items) {
            val idx = rank[idOf(item)]
            if (idx != null) {
                ordered += idx to item
            } else {
                trailing += item
            }
        }
        ordered.sortBy { it.first }
        return buildList(items.size) {
            ordered.forEach { add(it.second) }
            addAll(trailing)
        }
    }

    /**
     * Remove apenas [moduleId] da ordem personalizada sem reorganizar os demais itens.
     */
    fun removeModuleId(savedOrder: List<String>, moduleId: String): List<String> =
        savedOrder.filterNot { it == moduleId }

    /**
     * Acrescenta [moduleId] ao fim da ordem personalizada quando o usuário já personalizou a lista.
     */
    fun appendIfCustomized(savedOrder: List<String>, moduleId: String): List<String> {
        if (savedOrder.isEmpty()) return emptyList()
        val clean = moduleId.trim()
        if (clean.isEmpty() || clean in savedOrder) return savedOrder
        return savedOrder + clean
    }
}
