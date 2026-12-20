package app.inkhome.i18n

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import java.util.Locale

enum class AppLanguagePreference {
    SYSTEM,
    RUSSIAN,
    ENGLISH
}

enum class ResolvedLanguage {
    RU,
    EN
}

/**
 * Process-wide active UI language helper usable both in Android Views and pure-JVM unit tests.
 *
 * Defaults to [ResolvedLanguage.RU] before Android initialization so legacy JVM unit tests
 * run deterministically; on Android, [AppLanguageStore.apply] sets the resolved language from
 * user preference + OS locale at activity attach/create time.
 */
object I18n {
    @Volatile
    var activeLanguage: ResolvedLanguage = ResolvedLanguage.RU
        private set

    val isRussian: Boolean
        get() = activeLanguage == ResolvedLanguage.RU

    fun tr(ru: String, en: String): String = if (isRussian) ru else en

    fun resolve(
        preference: AppLanguagePreference,
        systemLocale: Locale = Locale.getDefault()
    ): ResolvedLanguage = when (preference) {
        AppLanguagePreference.RUSSIAN -> ResolvedLanguage.RU
        AppLanguagePreference.ENGLISH -> ResolvedLanguage.EN
        AppLanguagePreference.SYSTEM -> {
            val lang = systemLocale.language.lowercase(Locale.ROOT)
            if (lang == "ru") ResolvedLanguage.RU else ResolvedLanguage.EN
        }
    }

    internal fun setActiveLanguage(language: ResolvedLanguage) {
        activeLanguage = language
    }
}

object AppLanguageStore {
    private const val PREFS_NAME = "inkhome_language"
    private const val KEY_PREFERENCE = "language"

    fun loadPreference(context: Context): AppLanguagePreference {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PREFERENCE, null)
        return AppLanguagePreference.entries.firstOrNull { it.name == raw }
            ?: AppLanguagePreference.SYSTEM
    }

    fun savePreference(context: Context, preference: AppLanguagePreference) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PREFERENCE, preference.name)
            .commit()
        val resolved = I18n.resolve(preference, systemOsLocale())
        I18n.setActiveLanguage(resolved)
    }

    fun systemOsLocale(): Locale = runCatching {
        val cfg = Resources.getSystem().configuration
        cfg.locales.takeIf { !it.isEmpty }?.get(0) ?: Locale.getDefault()
    }.getOrElse { Locale.getDefault() }

    fun apply(base: Context): Context {
        val pref = loadPreference(base)
        val resolved = I18n.resolve(pref, systemOsLocale())
        I18n.setActiveLanguage(resolved)
        val locale = if (resolved == ResolvedLanguage.RU) Locale.forLanguageTag("ru") else Locale.ENGLISH
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }

    fun shortBadge(preference: AppLanguagePreference): String = when (preference) {
        AppLanguagePreference.SYSTEM -> if (I18n.isRussian) "Язык: Авто" else "Lang: Auto"
        AppLanguagePreference.RUSSIAN -> "Русский"
        AppLanguagePreference.ENGLISH -> "English"
    }

    fun optionLabels(): Array<String> = arrayOf(
        I18n.tr("Как в системе (RU / EN)", "System default (RU / EN)"),
        "Русский",
        "English"
    )
}
