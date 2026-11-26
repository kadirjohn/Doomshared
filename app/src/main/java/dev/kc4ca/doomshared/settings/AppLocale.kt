package dev.kc4ca.doomshared.settings

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * Per-app language controller synced with Android 13+ system App Languages
 * (`LocaleManager` + `locales_config.xml`), with a Prefs-backed fallback for
 * Android 12 (API 31–32).
 */
object AppLocale {

    const val TAG_EN = "en"
    const val TAG_TR = "tr"

    /** Returns "en" or "tr" matching the app's currently active UI language. */
    fun currentTag(context: Context): String {
        if (Build.VERSION.SDK_INT >= 33) {
            val appLocales = context.getSystemService(LocaleManager::class.java)?.applicationLocales
            if (appLocales != null && !appLocales.isEmpty) {
                val lang = appLocales[0]?.language.orEmpty()
                return if (lang.equals(TAG_TR, ignoreCase = true)) TAG_TR else TAG_EN
            }
        } else {
            val saved = Prefs.get(context).appLocale
            if (saved == TAG_EN || saved == TAG_TR) return saved
        }
        val sysLang = context.resources.configuration.locales[0]?.language.orEmpty()
        return if (sysLang.equals(TAG_TR, ignoreCase = true)) TAG_TR else TAG_EN
    }

    /** Apply per-app language immediately (syncs with OS App Languages on API 33+). */
    fun apply(activity: Activity, tag: String) {
        val normalized = if (tag.equals(TAG_TR, ignoreCase = true)) TAG_TR else TAG_EN
        Prefs.get(activity).appLocale = normalized
        if (Build.VERSION.SDK_INT >= 33) {
            val lm = activity.getSystemService(LocaleManager::class.java)
            if (lm != null) {
                lm.applicationLocales = LocaleList.forLanguageTags(normalized)
                return
            }
        }
        activity.recreate()
    }

    /** Context wrapper for Android 12 (API 31–32); API 33+ is handled natively by OS. */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        val saved = Prefs.get(base).appLocale
        if (saved != TAG_EN && saved != TAG_TR) return base
        val locale = Locale.forLanguageTag(saved)
        val config = Configuration(base.resources.configuration)
        config.setLocales(LocaleList(locale))
        return base.createConfigurationContext(config)
    }
}
