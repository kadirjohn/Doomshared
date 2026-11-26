package dev.kc4ca.doomshared.mode

/**
 * Active capture-observation engine.
 *
 * Strict isolation rule: ONLY the user-selected mode is allowed to produce
 * share sessions or run background watchers. There is NO silent fallback
 * between modes so behavior and testing remain 100% deterministic even when
 * LSPosed, Root, and Shizuku are all present on the same device.
 */
enum class CaptureMode(
    val prefValue: String,
    val logTag: String,
) {
    LSPOSED("lsposed", "LSPOSED"),
    ROOT("root", "ROOT"),
    SHIZUKU("shizuku", "SHIZUKU");

    companion object {
        fun fromPref(raw: String?): CaptureMode =
            entries.firstOrNull { it.prefValue == raw } ?: LSPOSED
    }
}
