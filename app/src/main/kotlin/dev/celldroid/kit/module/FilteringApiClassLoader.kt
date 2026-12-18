package dev.celldroid.kit.module

import java.net.URL
import java.util.Collections
import java.util.Enumeration

/**
 * Pai do `DexClassLoader` de cada módulo: expõe ao módulo apenas a API pública do contrato e as
 * bibliotecas-base (JDK, Kotlin, coroutines, serialization, DOM/SAX) que o host já carrega.
 *
 * O pai da superclasse é `null` (boot classpath), mas [loadClass] decide pela lista permitida
 * **antes** de qualquer delegação: classes do framework (`android.app.*`, `android.content.*`),
 * `dalvik.*` e as classes internas do app (`dev.celldroid.kit.*`, `dev.celldroid.core.*`) nunca
 * chegam ao módulo por este caminho, nem mesmo as que vivem no boot classpath.
 *
 * Observação: isto reduz o acoplamento acidental, mas não é uma sandbox contra código hostil
 * (reflexão continua disponível em `java.*`). A confiança vem da assinatura Ed25519 do módulo.
 */
class FilteringApiClassLoader(private val hostClassLoader: ClassLoader) : ClassLoader(null) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (!isAllowed(name)) throw ClassNotFoundException("Classe não disponível para módulos: $name")
        return hostClassLoader.loadClass(name)
    }

    override fun findClass(name: String): Class<*> =
        throw ClassNotFoundException("Classe não disponível para módulos: $name")

    // Recursos do host (assets, META-INF etc.) também não são expostos aos módulos.
    override fun getResource(name: String): URL? = null

    override fun getResources(name: String): Enumeration<URL> = Collections.emptyEnumeration()

    companion object {
        const val BUILD_VERSION_CLASS: String = "android.os.Build\$VERSION"

        val ALLOWED_PREFIXES: List<String> = listOf(
            "java.",
            "javax.",
            "kotlin.",
            "kotlinx.coroutines.",
            "kotlinx.serialization.",
            "org.w3c.dom.",
            "org.xml.sax.",
            "dev.celldroid.api.",
        )

        fun isAllowed(name: String): Boolean {
            if (name.isEmpty() || name.length > 512) return false
            if (name == BUILD_VERSION_CLASS) return true
            return ALLOWED_PREFIXES.any { name.startsWith(it) }
        }
    }
}
