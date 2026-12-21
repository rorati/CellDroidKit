package dev.celldroid.kit.ui.i18n

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import dev.celldroid.kit.model.AppLanguage
import java.util.Locale

/**
 * Gerenciador de idioma interno do CellDroidKit (`Sistema`, `Português (Brasil)`, `English` e `Español`),
 * aplicando a configuração no `attachBaseContext` e sincronizando com o `LocaleManager` no Android 13+.
 */
object CellDroidLocale {
    private const val PREFS_NAME = "celldroid_locale_sync"
    private const val KEY_LANGUAGE = "app_language"

    fun readPersistedLanguage(context: Context): AppLanguage {
        val appCtx = context.applicationContext ?: context
        val raw = runCatching {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LANGUAGE, null)
        }.getOrNull()
        return raw?.let { runCatching { AppLanguage.valueOf(it) }.getOrNull() } ?: AppLanguage.SYSTEM
    }

    fun writePersistedLanguage(context: Context, language: AppLanguage) {
        val appCtx = context.applicationContext ?: context
        runCatching {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LANGUAGE, language.name)
                .commit()
        }
    }

    fun resolveSystemLocale(): Locale = runCatching {
        val list = Resources.getSystem().configuration.locales
        if (!list.isEmpty) list[0] else Locale.getDefault()
    }.getOrElse { Locale.getDefault() }

    /**
     * Retorna o nome legível do idioma atual do sistema Android no idioma ativo do app,
     * para exibição ao lado de "Padrão do sistema".
     */
    fun formatSystemLanguageDisplayName(displayLocale: Locale): String {
        val sys = resolveSystemLocale()
        val lang = sys.language.lowercase(Locale.ROOT)
        val country = sys.country.uppercase(Locale.ROOT)
        val displayLang = displayLocale.language.lowercase(Locale.ROOT)
        if (lang == "pt" && country == "BR") {
            return when (displayLang) {
                "pt" -> "Português do Brasil"
                "es" -> "Portugués de Brasil"
                else -> "Portuguese (Brazil)"
            }
        }
        val rawName = runCatching {
            sys.getDisplayName(displayLocale).takeIf { it.isNotBlank() }
                ?: sys.getDisplayLanguage(displayLocale)
        }.getOrNull().orEmpty().trim()
        if (rawName.isEmpty()) return sys.toLanguageTag()
        return rawName.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(displayLocale) else ch.toString()
        }
    }

    fun resolveLocale(language: AppLanguage): Locale = when (language) {
        AppLanguage.PT_BR -> Locale.forLanguageTag("pt-BR")
        AppLanguage.EN_US -> Locale.US
        AppLanguage.ES -> Locale.forLanguageTag("es")
        AppLanguage.SYSTEM -> {
            val sys = resolveSystemLocale()
            when {
                sys.language.equals("pt", ignoreCase = true) -> Locale.forLanguageTag("pt-BR")
                sys.language.equals("es", ignoreCase = true) -> Locale.forLanguageTag("es")
                else -> Locale.US
            }
        }
    }

    fun wrapContext(base: Context): Context {
        val persisted = readPersistedLanguage(base)
        if (persisted == AppLanguage.SYSTEM) {
            return base
        }
        val targetLocale = resolveLocale(persisted)
        Locale.setDefault(targetLocale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(targetLocale)
        config.setLocales(LocaleList(targetLocale))
        return base.createConfigurationContext(config)
    }

    /** Persiste o idioma escolhido, sincroniza com o sistema (API 33+) e retorna a tag ativa. */
    fun applyLanguage(context: Context, language: AppLanguage): String {
        writePersistedLanguage(context, language)
        val resolved = resolveLocale(language)
        Locale.setDefault(resolved)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val manager = context.getSystemService(LocaleManager::class.java)
                val list = when (language) {
                    AppLanguage.SYSTEM -> LocaleList.getEmptyLocaleList()
                    AppLanguage.PT_BR -> LocaleList.forLanguageTags("pt-BR")
                    AppLanguage.EN_US -> LocaleList.forLanguageTags("en")
                    AppLanguage.ES -> LocaleList.forLanguageTags("es")
                }
                manager?.applicationLocales = list
            }
        }
        return resolved.toLanguageTag()
    }
}
