package dev.kc4ca.doomshared.bubble

/**
 * The three visual states of the delete-confirm bubble (handoff §3).
 *
 *  FREE       — user parked the bubble mid-screen: a full circle, icon dead
 *               center, no flat cut.
 *  DOCK_LEFT  — flush against the left screen edge: left side flat and
 *               zero-inset, inner (right) end rounded.
 *  DOCK_RIGHT — mirrored: right side flat against the edge, inner (left)
 *               end rounded.
 *
 * The physical position decides the shape (offset 0 = docked; positive
 * offset = free). Switching shapes must keep the visible bubble CENTER
 * roughly constant.
 */
enum class PanelShape { FREE, DOCK_LEFT, DOCK_RIGHT }
