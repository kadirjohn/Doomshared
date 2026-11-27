package dev.kc4ca.doomshared.settings

import android.content.Context
import android.content.SharedPreferences

/**
 * App-side settings.
 *
 * Storage: a normal SharedPreferences file whose NAME matches what the module
 * opens with XposedInterface.getRemotePreferences — on libxposed frameworks the
 * app-side file "doomshared_remote" is mirrored to the module at runtime, so
 * the module reads live values without any binder plumbing of ours.
 *
 * App components read via [get]; the hook never writes (single writer: app).
 */
class Prefs private constructor(ctx: Context) {

    private val sp: SharedPreferences =
        ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /** Manual mode: bubble shown after target opens. Default ON. */
    var bubbleManualMode: Boolean
        get() = sp.getBoolean(KEY_BUBBLE, true)
        set(v) = sp.edit().putBoolean(KEY_BUBBLE, v).apply()

    /** Auto mode (screenshots). Default OFF. */
    var autoScreenshots: Boolean
        get() = sp.getBoolean(KEY_AUTO_SCREENSHOT, false)
        set(v) = sp.edit().putBoolean(KEY_AUTO_SCREENSHOT, v).apply()

    /** Auto mode (screen recordings). Default OFF. */
    var autoRecordings: Boolean
        get() = sp.getBoolean(KEY_AUTO_VIDEO, false)
        set(v) = sp.edit().putBoolean(KEY_AUTO_VIDEO, v).apply()

    /** Hold threshold ms for bubble (UX setting, default 500). */
    var holdThresholdMs: Long
        get() = sp.getLong(KEY_HOLD_MS, 500)
        set(v) = sp.edit().putLong(KEY_HOLD_MS, v).apply()

    /** Bubble auto-dismiss timeout ms (UX setting, default 10s). */
    var bubbleTimeoutMs: Long
        get() = sp.getLong(KEY_BUBBLE_TIMEOUT_MS, 10_000)
        set(v) = sp.edit().putLong(KEY_BUBBLE_TIMEOUT_MS, v).apply()

    /** How long temp share copy is kept after target opened (default 60s). */
    var copyKeepMs: Long
        get() = sp.getLong(KEY_COPY_KEEP_MS, 60_000)
        set(v) = sp.edit().putLong(KEY_COPY_KEEP_MS, v).apply()

    /** Last hook heartbeat from module (epoch ms), for settings diagnostics. */
    var lastHookHeartbeat: Long
        get() = sp.getLong(KEY_HOOK_HEARTBEAT, 0)
        set(v) = sp.edit().putLong(KEY_HOOK_HEARTBEAT, v).apply()

    /** Whether module confirmed hook installed (module writes via remote prefs). */
    var hookActive: Boolean
        get() = sp.getBoolean(KEY_HOOK_ACTIVE, false)
        set(v) = sp.edit().putBoolean(KEY_HOOK_ACTIVE, v).apply()

    /**
     * Panel size preference, percent of the density-adjusted default
     * (handoff §1). Default 100 = the automatic default; existing installs
     * keep their untouched preference as 100.
     */
    var panelScalePercent: Int
        get() = sp.getInt(KEY_PANEL_SCALE, 100)
        set(v) = sp.edit().putInt(KEY_PANEL_SCALE, v).apply()

    /** Icon size preference, percent of the panel-relative default (handoff §1). */
    var iconScalePercent: Int
        get() = sp.getInt(KEY_ICON_SCALE, 100)
        set(v) = sp.edit().putInt(KEY_ICON_SCALE, v).apply()

    /** Active capture-observation mode (LSPOSED | ROOT | SHIZUKU). */
    var captureMode: dev.kc4ca.doomshared.mode.CaptureMode
        get() = dev.kc4ca.doomshared.mode.CaptureMode.fromPref(
            sp.getString(KEY_CAPTURE_MODE, dev.kc4ca.doomshared.mode.CaptureMode.LSPOSED.prefValue),
        )
        set(v) = sp.edit().putString(KEY_CAPTURE_MODE, v.prefValue).apply()

    /** Maximum number of debug log files retained (default 12). */
    var debugMaxFiles: Int
        get() = sp.getInt(KEY_DEBUG_MAX_FILES, dev.kc4ca.doomshared.debug.DebugLog.DEFAULT_MAX_FILES)
            .coerceIn(5, 200)
        set(v) = sp.edit().putInt(KEY_DEBUG_MAX_FILES, v.coerceIn(5, 200)).apply()

    /** Rely on full auto mode: hides and disables the manual Delete bubble. */
    var fullAutoMode: Boolean
        get() = sp.getBoolean(KEY_FULL_AUTO_MODE, false)
        set(v) = sp.edit().putBoolean(KEY_FULL_AUTO_MODE, v).apply()

    /** Remembers manual Delete bubble state before fullAutoMode forced it off. */
    var bubbleBeforeFullAuto: Boolean
        get() = sp.getBoolean(KEY_BUBBLE_BEFORE_FULL_AUTO, true)
        set(v) = sp.edit().putBoolean(KEY_BUBBLE_BEFORE_FULL_AUTO, v).apply()

    /** Saved per-app language tag ("en" | "tr" | "") for API 31–32 fallback. */
    var appLocale: String
        get() = sp.getString(KEY_APP_LOCALE, "") ?: ""
        set(v) = sp.edit().putString(KEY_APP_LOCALE, v).apply()

    /** Whether capture-time debug logging is enabled. Default OFF. */
    var debugLoggingEnabled: Boolean
        get() = sp.getBoolean(KEY_DEBUG_LOGGING, false)
        set(v) = sp.edit().putBoolean(KEY_DEBUG_LOGGING, v).apply()

    /**
     * Shizuku mode: run watcher inside Shizuku's notification-free daemon
     * process (no Foreground Service). Default ON.
     */
    var shizukuDaemonMode: Boolean
        get() = sp.getBoolean(KEY_SHIZUKU_DAEMON_MODE, true)
        set(v) = sp.edit().putBoolean(KEY_SHIZUKU_DAEMON_MODE, v).apply()

    /**
     * Shizuku fallback mode (Option 1): use Foreground Service with muted
     * watcher notification channel. Mutually exclusive with [shizukuDaemonMode].
     */
    var shizukuHideNotifFallback: Boolean
        get() = sp.getBoolean(KEY_SHIZUKU_HIDE_NOTIF, false)
        set(v) = sp.edit().putBoolean(KEY_SHIZUKU_HIDE_NOTIF, v).apply()

    /** Per-install random 128-bit secret authenticating Shizuku daemon broadcasts. */
    val watcherToken: String
        get() {
            val existing = sp.getString(KEY_WATCHER_TOKEN, null)
            if (!existing.isNullOrBlank()) return existing
            val fresh = java.util.UUID.randomUUID().toString()
            sp.edit().putString(KEY_WATCHER_TOKEN, fresh).apply()
            return fresh
        }

    companion object {
        /** MUST match the name the module opens with getRemotePreferences. */
        const val FILE_NAME = "doomshared_remote"

        const val KEY_BUBBLE = "bubble_manual_mode"
        const val KEY_AUTO_SCREENSHOT = "auto_screenshots"
        const val KEY_AUTO_VIDEO = "auto_recordings"
        const val KEY_HOLD_MS = "hold_threshold_ms"
        const val KEY_BUBBLE_TIMEOUT_MS = "bubble_timeout_ms"
        const val KEY_COPY_KEEP_MS = "copy_keep_ms"
        const val KEY_HOOK_HEARTBEAT = "hook_heartbeat"
        const val KEY_HOOK_ACTIVE = "hook_active"
        const val KEY_PANEL_SCALE = "panel_scale_percent"
        const val KEY_ICON_SCALE = "icon_scale_percent"
        const val KEY_CAPTURE_MODE = "capture_mode"
        const val KEY_DEBUG_MAX_FILES = "debug_max_files"
        const val KEY_FULL_AUTO_MODE = "full_auto_mode"
        const val KEY_BUBBLE_BEFORE_FULL_AUTO = "bubble_before_full_auto"
        const val KEY_APP_LOCALE = "app_locale"
        const val KEY_DEBUG_LOGGING = "debug_logging_enabled"
        const val KEY_SHIZUKU_DAEMON_MODE = "shizuku_daemon_mode"
        const val KEY_SHIZUKU_HIDE_NOTIF = "shizuku_hide_notif_fallback"
        const val KEY_WATCHER_TOKEN = "watcher_secret_token"

        @Volatile private var instance: Prefs? = null

        fun get(ctx: Context): Prefs =
            instance ?: synchronized(this) {
                instance ?: Prefs(ctx.applicationContext).also { instance = it }
            }
    }
}
