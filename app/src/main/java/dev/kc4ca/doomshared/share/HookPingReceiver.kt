package dev.kc4ca.doomshared.share

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.util.Broadcasts

/**
 * Live-hook heartbeat (redesign A2): the Vector module's remote-prefs
 * editors are read-only on this framework, so the module cannot record its
 * heartbeat through prefs. Instead the module PINGS this receiver from both
 * hooked processes right after its hooks land — SystemUI boot, SystemUI
 * restart, and the resolver's first injection.
 *
 * The receiver only ever writes OUR OWN prefs (no session, no deletion);
 * a forged ping can at worst mark the hook "active" in the settings UI.
 */
class HookPingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Broadcasts.ACTION_HOOK_PING) return
        val target = intent.getStringExtra(Broadcasts.EXTRA_HOOK_TARGET) ?: "unknown"
        Prefs.get(context).apply {
            hookActive = true
            lastHookHeartbeat = System.currentTimeMillis()
        }
        Log.i(TAG, "hook ping received from=$target")
    }

    private companion object {
        const val TAG = "Doomshared.HookPing"
    }
}
