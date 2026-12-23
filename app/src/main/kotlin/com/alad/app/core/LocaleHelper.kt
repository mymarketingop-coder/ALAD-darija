package com.alad.app.core

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** In-app interface language. "" follows the phone. */
object LocaleHelper {
    private fun prefs(c: Context) = c.getSharedPreferences("alad_ui", Context.MODE_PRIVATE)

    fun get(c: Context): String = prefs(c).getString("lang", "") ?: ""

    fun set(c: Context, lang: String) {
        prefs(c).edit().putString("lang", lang).commit()
    }

    fun wrap(base: Context): Context {
        val lang = get(base)
        if (lang.isEmpty()) return base
        val locale = Locale.forLanguageTag(lang)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }
}
