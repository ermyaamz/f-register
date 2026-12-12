package app.tether.ui

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * Settings › Language: the phone's language, or English, Persian or Turkish, whatever the phone is set to. Android 13 and
 * later keep the choice per app (LocaleManager), the same as Settings › Apps › Tether › Language, so the two always
 * agree and every screen, notification and dialog follows. Older Android gets it through [wrap] in the app's screens.
 * The languages offered are those in res/xml/locales_config.xml.
 */
object Language {
    /** Language tags offered, after "same as the phone" (""). */
    val TAGS = listOf("en", "fa", "tr")
    private const val PREF = "ui_language"

    /** "" for the phone's language, else a tag from [TAGS]. */
    fun get(ctx: Context): String =
        if (Build.VERSION.SDK_INT >= 33) ctx.getSystemService(LocaleManager::class.java).applicationLocales.let { l ->
            if (l.isEmpty) "" else l[0].language
        }
        else ctx.getSharedPreferences("app", Context.MODE_PRIVATE).getString(PREF, "") ?: ""

    fun set(ctx: Context, tag: String) {
        if (Build.VERSION.SDK_INT >= 33) {
            // Android recreates the open screens in the new language.
            ctx.getSystemService(LocaleManager::class.java).applicationLocales =
                if (tag.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
        } else {
            ctx.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putString(PREF, tag).apply()
        }
    }

    /** Before Android 13: a context in the chosen language, for a screen's attachBaseContext. */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        val tag = get(base).ifEmpty { return base }
        val locale = Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocales(LocaleList(locale))
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }

    /** A language's name in that language (English, فارسی): how people find their own in a list. */
    fun nativeName(tag: String): String = Locale.forLanguageTag(tag).let { it.getDisplayLanguage(it) }
        .replaceFirstChar { c -> c.titlecase(Locale.forLanguageTag(tag)) }
}
