package dev.kc4ca.doomshared.settings

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.view.ContextThemeWrapper
import java.util.Locale

/**
 * Per-app language controller synced with Android 13+ system App Languages
 * (`LocaleManager` + `locales_config.xml`), with a zero-flash Prefs-backed
 * configuration wrapper for Android 12 (API 31–32).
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

    /**
     * Persist and apply the chosen per-app language WITHOUT recreating the
     * Activity (zero black flash).
     *
     * - API 33+ (Android 13–17): writes directly to [LocaleManager.setApplicationLocales],
     *   updating Android System Settings → App Languages immediately and
     *   delivering `onConfigurationChanged` to activities declaring
     *   `android:configChanges="locale|layoutDirection"`.
     * - API 31–32 (Android 12): persists to [Prefs.appLocale] and relies on
     *   in-place Compose configuration override (plus [wrap] on next launch).
     */
    fun apply(context: Context, tag: String): String {
        val normalized = if (tag.equals(TAG_TR, ignoreCase = true)) TAG_TR else TAG_EN
        Prefs.get(context).appLocale = normalized
        if (Build.VERSION.SDK_INT >= 33) {
            context.getSystemService(LocaleManager::class.java)?.applicationLocales =
                LocaleList.forLanguageTags(normalized)
        }
        return normalized
    }

    /** Context wrapper for Android 12 (API 31–32) activity startup; API 33+ is OS-managed. */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        val saved = Prefs.get(base).appLocale
        if (saved != TAG_EN && saved != TAG_TR) return base
        return createLocalizedContext(base, saved)
    }

    /**
     * Produces a localized Context for instant in-place Compose recomposition
     * on Android 12 (and immediately during the 1-frame handoff on API 33+
     * before `onConfigurationChanged` lands).
     */
    fun createLocalizedContext(base: Context, tag: String): Context {
        val normalized = if (tag.equals(TAG_TR, ignoreCase = true)) TAG_TR else TAG_EN
        val locale = Locale.forLanguageTag(normalized)
        val config = Configuration(base.resources.configuration)
        config.setLocales(LocaleList(locale))
        return ContextThemeWrapper(base, base.theme).apply {
            applyOverrideConfiguration(config)
        }
    }

    /** Safely unwrap [ContextThemeWrapper] chains back to the host [Activity]. */
    tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
}
