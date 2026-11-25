package dev.kc4ca.doomshared.ui

import androidx.compose.ui.graphics.Color

/**
 * Hook-status card palette (owner request): ACTIVE = success green,
 * PENDING/BROKEN = alert red — deliberately NOT the monet primary so the
 * state reads at a glance on any wallpaper. Both members of each pair are
 * M3-style container tones tuned per light/dark adaptive theme:
 *
 *  - light green container 0xFFCDEEC8 / on 0xFF1E3B1E (muted sage)
 *  - dark  green container 0xFF233918 / on 0xFFC8EEA4 (deep moss, high-contrast mint content)
 *  - light red   container 0xFFFFDAD5 / on 0xFF93000A (M3 errorContainer pair)
 *  - dark  red   container 0xFF5C1414 / on 0xFFFFDAD5 (elevated dark error)
 *
 * Accent chips/buttons keep a solid status tone with white content.
 */
object StatusColors {
    // Active (green)
    val lightGreen = Color(0xFFCDEEC8)
    val lightOnGreen = Color(0xFF1E3B1E)
    val lightGreenAccent = Color(0xFF2E6B30)
    val darkGreen = Color(0xFF233918)
    val darkOnGreen = Color(0xFFC8EEA4)
    val darkGreenAccent = Color(0xFF8CCB6C)

    // Pending/broken (red)
    val lightRed = Color(0xFFFFDAD5)
    val lightOnRed = Color(0xFF93000A)
    val lightRedAccent = Color(0xFFBA1A1A)
    val darkRed = Color(0xFF5C1414)
    val darkOnRed = Color(0xFFFFDAD5)
    val darkRedAccent = Color(0xFFE67373)

    // Accent content stays white in both themes for crisp contrast.
    val onAccent = Color(0xFFFFFFFF)
}
