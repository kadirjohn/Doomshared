package dev.kc4ca.doomshared.settings

import android.content.Context
import android.content.SharedPreferences

/**
 * App-side settings, read by app components. The module reads its own remote
 * preferences via libxposed; shared keys are kept in sync names.
 */
class Prefs private constructor(ctx: Context) {

    private val sp: SharedPreferences =
        ctx.getSharedPreferences("doomshared", Context.MODE_PRIVATE)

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

    /** Whether module confirmed hook installed (any of SystemUI/Resolver). */
    var hookActive: Boolean
        get() = sp.getBoolean(KEY_HOOK_ACTIVE, false)
        set(v) = sp.edit().putBoolean(KEY_HOOK_ACTIVE, v).apply()

    companion object {
        private const val KEY_BUBBLE = "bubble_manual_mode"
        private const val KEY_AUTO_SCREENSHOT = "auto_screenshots"
        private const val KEY_AUTO_VIDEO = "auto_recordings"
        private const val KEY_HOLD_MS = "hold_threshold_ms"
        private const val KEY_BUBBLE_TIMEOUT_MS = "bubble_timeout_ms"
        private const val KEY_COPY_KEEP_MS = "copy_keep_ms"
        private const val KEY_HOOK_HEARTBEAT = "hook_heartbeat"
        private const val KEY_HOOK_ACTIVE = "hook_active"

        @Volatile private var instance: Prefs? = null

        fun get(ctx: Context): Prefs =
            instance ?: synchronized(this) {
                instance ?: Prefs(ctx.applicationContext).also { instance = it }
            }
    }
}
