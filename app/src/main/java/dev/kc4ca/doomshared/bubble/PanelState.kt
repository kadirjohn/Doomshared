package dev.kc4ca.doomshared.bubble

import android.content.Context

/**
 * Remembers the panel's last dock side + free position across sessions
 * (owner spec v0.2: "konum kaydetme"; v3 adds dock side).
 *
 * Storage: plain SharedPreferences of the app process; tiny, no remote
 * bridge needed (module never reads this).
 */
object PanelState {

    private const val PREFS = "doomshared_panel"
    private const val KEY_DOCK_LEFT = "dock_left"
    private const val KEY_LAST_X = "last_x"
    private const val KEY_LAST_Y = "last_y"
    private const val KEY_HAS_POS = "has_pos"

    fun isDockLeft(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DOCK_LEFT, false)

    /** Horizontal offset in pixels from the saved dock edge, then top offset. */
    fun lastPosition(context: Context): Pair<Int, Int>? {
        val sp = prefs(context)
        if (!sp.getBoolean(KEY_HAS_POS, false)) return null
        return sp.getInt(KEY_LAST_X, 0) to sp.getInt(KEY_LAST_Y, 0)
    }

    fun savePosition(context: Context, dockLeft: Boolean, edgeOffset: Int, top: Int) {
        prefs(context).edit()
            .putBoolean(KEY_DOCK_LEFT, dockLeft)
            .putInt(KEY_LAST_X, edgeOffset)
            .putInt(KEY_LAST_Y, top)
            .putBoolean(KEY_HAS_POS, true)
            .apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
