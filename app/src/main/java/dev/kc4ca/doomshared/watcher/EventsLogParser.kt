package dev.kc4ca.doomshared.watcher

/**
 * Pure parser for Android `logcat -b events` lines relevant to share-flow
 * observation (`wm_create_activity`, `wm_new_intent`, `wm_finish_activity`,
 * `sysui_multi_action`).
 *
 * Verified live on Android 17 (SDK 37) under both UID 0 (Root) and UID 2000
 * (Shizuku/ADB).
 */
object EventsLogParser {

    sealed interface Event {
        /** A system share chooser activity was created. */
        data class ChooserCreated(
            val userId: Int,
            val token: String,
            val componentPkg: String,
        ) : Event

        /** Chooser metrics event carrying the inner share MIME (e.g. `ACTION_SEND:image/png:`). */
        data class ChooserMime(
            val mimeType: String,
        ) : Event

        /** A target activity received explicit ACTION_SEND for media content. */
        data class SendCreated(
            val userId: Int,
            val token: String,
            val targetPkg: String,
            val mimeType: String,
            val dataPrefix: String,
        ) : Event

        /**
         * Another activity was created or received `wm_new_intent` (e.g.
         * singleTask targets like Telegram where `wm_new_intent` logs the
         * existing task's `ACTION_MAIN` instead of `ACTION_SEND`, or `ACTION_EDIT`).
         */
        data class ActivityLaunched(
            val userId: Int,
            val targetPkg: String,
            val action: String,
        ) : Event

        /** SystemUI metrics event carrying launched package (806) and caller (904). */
        data class ActivityCaller(
            val launchedPkg: String,
            val callerPkg: String,
        ) : Event

        /** An activity finished (used to detect chooser handoff or cancellation). */
        data class ActivityFinished(
            val token: String,
            val componentPkg: String,
        ) : Event
    }

    private const val ACTION_CHOOSER = "android.intent.action.CHOOSER"
    private const val ACTION_SEND = "android.intent.action.SEND"
    const val ACTION_EDIT = "android.intent.action.EDIT"
    private const val SEND_MIME_PREFIX = "android.intent.action.SEND:"

    fun parseLine(line: String): Event? {
        return when {
            line.contains("wm_create_activity:") -> parseActivityLaunch(line, "wm_create_activity:")
            line.contains("wm_new_intent:") -> parseActivityLaunch(line, "wm_new_intent:")
            line.contains("wm_finish_activity:") -> parseFinish(line)
            line.contains("sysui_multi_action:") -> parseSysuiMultiAction(line)
            else -> null
        }
    }

    /**
     * Format:
     *   wm_create_activity: [userId,token,taskId,component,action,mime,uri,flags]
     *   wm_new_intent:      [userId,token,taskId,component,action,mime,uri,flags]
     */
    private fun parseActivityLaunch(line: String, tag: String): Event? {
        val fields = extractBracketFields(line, tag) ?: return null
        if (fields.size < 7) return null

        val userId = fields[0].toIntOrNull() ?: return null
        val token = fields[1]
        val component = fields[3]
        val pkg = component.substringBefore('/').takeIf { it.isNotBlank() } ?: return null
        val action = fields[4]
        val mime = fields[5]
        val data = fields[6]

        return when (action) {
            ACTION_CHOOSER -> Event.ChooserCreated(
                userId = userId,
                token = token,
                componentPkg = pkg,
            )
            ACTION_SEND -> {
                if (!mime.startsWith("image/") && !mime.startsWith("video/")) return null
                if (data != "NULL" && !data.startsWith("content://")) return null
                Event.SendCreated(
                    userId = userId,
                    token = token,
                    targetPkg = pkg,
                    mimeType = mime,
                    dataPrefix = if (data == "NULL") "" else data,
                )
            }
            else -> Event.ActivityLaunched(
                userId = userId,
                targetPkg = pkg,
                action = action,
            )
        }
    }

    /**
     * Format:
     *   wm_finish_activity: [userId,token,taskId,component,reason]
     */
    private fun parseFinish(line: String): Event.ActivityFinished? {
        val fields = extractBracketFields(line, "wm_finish_activity:") ?: return null
        if (fields.size < 4) return null
        val token = fields[1]
        val pkg = fields[3].substringBefore('/').takeIf { it.isNotBlank() } ?: return null
        return Event.ActivityFinished(token = token, componentPkg = pkg)
    }

    /**
     * Format:
     *   sysui_multi_action: [k1,v1,k2,v2,...]
     * - Key 806 = PACKAGE_NAME (or `android.intent.action.SEND:<mime>:` for chooser metric 453)
     * - Key 904 = FIELD_CALLING_PACKAGE_NAME
     */
    private fun parseSysuiMultiAction(line: String): Event? {
        val fields = extractBracketFields(line, "sysui_multi_action:") ?: return null
        if (fields.size < 4 || fields.size % 2 != 0) return null

        var field806: String? = null
        var callerPkg: String? = null
        var i = 0
        while (i + 1 < fields.size) {
            when (fields[i]) {
                "806" -> field806 = fields[i + 1]
                "904" -> callerPkg = fields[i + 1]
            }
            i += 2
        }

        if (field806 != null && field806.startsWith(SEND_MIME_PREFIX)) {
            val mime = field806.removePrefix(SEND_MIME_PREFIX).substringBefore(':').trim()
            if (mime.startsWith("image/") || mime.startsWith("video/")) {
                return Event.ChooserMime(mimeType = mime)
            }
        }

        val launched = field806?.takeIf { it.contains('.') && !it.contains(':') } ?: return null
        val caller = callerPkg?.takeIf { it.contains('.') } ?: return null
        return Event.ActivityCaller(launchedPkg = launched, callerPkg = caller)
    }

    private fun extractBracketFields(line: String, tag: String): List<String>? {
        val tagIdx = line.indexOf(tag)
        if (tagIdx < 0) return null
        val start = line.indexOf('[', tagIdx + tag.length)
        val end = line.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return line.substring(start + 1, end).split(',').map { it.trim() }
    }
}
