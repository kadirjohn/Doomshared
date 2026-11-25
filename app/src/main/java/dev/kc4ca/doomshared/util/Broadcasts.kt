package dev.kc4ca.doomshared.util

/**
 * Intent contract between the Vector module (running inside SystemUI /
 * IntentResolver processes) and the app.
 *
 * The session ID travels on the outer chooser intent and ties the target
 * callback to the exact capture share that created it.
 */
object Broadcasts {
    const val ACTION_SHARE_STARTED = "dev.kc4ca.doomshared.SHARE_STARTED"
    const val ACTION_TARGET_OPENED = "dev.kc4ca.doomshared.TARGET_OPENED"
    const val EXTRA_CHOOSER_SESSION = "dev.kc4ca.doomshared.extra.CHOOSER_SESSION"
    const val RESOLVER_PACKAGE = "com.android.intentresolver"

    /** Module observed that a capture Share action is starting. */
    const val ACTION_SYSTEM_SERVER_STARTED = "dev.kc4ca.doomshared.SYSTEM_SERVER_STARTED"

    /** Redesign-A2 live-hook ping: the module's hooks just landed. */
    const val ACTION_HOOK_PING = "dev.kc4ca.doomshared.HOOK_PING"

    const val EXTRA_SESSION_ID = "session_id"
    const val EXTRA_SOURCE_URI = "source_uri"
    const val EXTRA_USER_HASH = "user_hash"
    const val EXTRA_VOLUME = "volume"
    const val EXTRA_MIME = "mime_type"
    const val EXTRA_KIND = "capture_kind"          // "screenshot" | "recording"
    const val EXTRA_HOOK_TARGET = "hook_target"     // systemui | intentresolver

    /** Redesign B5: set on the target-opened signal when the copy was served. */
    const val EXTRA_COPY_SERVED = "copy_served"
}
