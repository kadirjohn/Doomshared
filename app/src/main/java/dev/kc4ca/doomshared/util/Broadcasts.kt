package dev.kc4ca.doomshared.util

/**
 * Intent contract between the Vector module (running inside SystemUI /
 * IntentResolver processes) and the app.
 *
 * All module→app extras are validated by [dev.kc4ca.doomshared.share.ShareFlowActivity]:
 * sender package must be the system (uid match happens implicitly — receivers
 * are not exported; module calls through Xposed with system uid).
 */
object Broadcasts {
    const val ACTION_SHARE_STARTED = "dev.kc4ca.doomshared.SHARE_STARTED"

    /** Module observed that a capture Share action is starting. */
    const val ACTION_SYSTEM_SERVER_STARTED = "dev.kc4ca.doomshared.SYSTEM_SERVER_STARTED"

    const val EXTRA_SESSION_ID = "session_id"
    const val EXTRA_SOURCE_URI = "source_uri"
    const val EXTRA_USER_HASH = "user_hash"
    const val EXTRA_VOLUME = "volume"
    const val EXTRA_MIME = "mime_type"
    const val EXTRA_KIND = "capture_kind"          // "screenshot" | "recording"
    const val EXTRA_HOOK_TARGET = "hook_target"     // systemui | intentresolver
}
