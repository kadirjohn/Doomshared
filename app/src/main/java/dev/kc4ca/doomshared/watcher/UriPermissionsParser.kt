package dev.kc4ca.doomshared.watcher

/**
 * Pure parser for `dumpsys activity permissions` output.
 *
 * Example block (Android 17, verified live on xuanyuan & Pixel 9):
 * ```
 *   * UID 10415 holds:
 *     UriPermission{cce02bc content://media/external/images/media/12339 [user 0]}
 *       targetUserId=0 sourcePkg=com.android.providers.media.module targetPkg=com.whatsapp
 *       mode=0x1 owned=0x0 global=0x1 persistable=0x0 persisted=0x0
 * ```
 */
object UriPermissionsParser {

    data class UriGrant(
        val uri: String,
        val userId: Int,
        val sourcePkg: String,
        val targetPkg: String,
        val mode: Int,
        val persisted: Boolean,
    ) {
        /** True for live, non-persisted MediaStore item grants (excluding Photo Picker). */
        fun isLiveMediaItemGrant(): Boolean {
            if (persisted) return false
            if ((mode and 0x1) == 0) return false
            if (!uri.startsWith("content://")) return false
            // Exclude photo-picker URIs (`content://media/picker/...`).
            if (uri.contains("/picker/")) return false
            // Match `content://media/...` or `content://0@media/...`.
            val afterScheme = uri.removePrefix("content://")
            val authority = afterScheme.substringBefore('/').substringAfter('@')
            if (authority != "media") return false
            return uri.contains("/images/media/") || uri.contains("/video/media/")
        }

        fun matchesMime(mimeType: String): Boolean = when {
            mimeType.startsWith("image/") -> uri.contains("/images/media/")
            mimeType.startsWith("video/") -> uri.contains("/video/media/")
            else -> false
        }
    }

    private val HEADER_REGEX = Regex(
        """UriPermission\{[0-9a-fA-F]+\s+(content://[^\s}]+)(?:\s+\[user\s+(\d+)\])?.*?\}""",
    )
    private val SOURCE_PKG_REGEX = Regex("""sourcePkg=(\S+)""")
    private val TARGET_PKG_REGEX = Regex("""targetPkg=(\S+)""")
    private val USER_ID_REGEX = Regex("""targetUserId=(\d+)""")
    private val MODE_REGEX = Regex("""mode=0x([0-9a-fA-F]+)""")
    private val PERSISTED_REGEX = Regex("""persisted=0x([0-9a-fA-F]+)""")

    fun parse(dump: String): List<UriGrant> {
        val result = ArrayList<UriGrant>()
        var currentUri: String? = null
        var currentUserId = 0
        var sourcePkg = ""
        var targetPkg = ""
        var mode = 0
        var persisted = false

        fun flush() {
            val uri = currentUri ?: return
            if (targetPkg.isNotEmpty()) {
                result.add(
                    UriGrant(
                        uri = uri,
                        userId = currentUserId,
                        sourcePkg = sourcePkg,
                        targetPkg = targetPkg,
                        mode = mode,
                        persisted = persisted,
                    ),
                )
            }
            currentUri = null
            currentUserId = 0
            sourcePkg = ""
            targetPkg = ""
            mode = 0
            persisted = false
        }

        dump.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("UriPermission{")) {
                flush()
                val m = HEADER_REGEX.find(line)
                if (m != null) {
                    currentUri = m.groupValues[1]
                    currentUserId = m.groupValues[2].toIntOrNull() ?: 0
                }
            } else if (line.startsWith("* UID ")) {
                flush()
            } else if (currentUri != null) {
                USER_ID_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let {
                    currentUserId = it
                }
                SOURCE_PKG_REGEX.find(line)?.groupValues?.get(1)?.let {
                    sourcePkg = it
                }
                TARGET_PKG_REGEX.find(line)?.groupValues?.get(1)?.let {
                    targetPkg = it
                }
                MODE_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull(16)?.let {
                    mode = it
                }
                PERSISTED_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull(16)?.let {
                    persisted = it != 0
                }
            }
        }
        flush()
        return result
    }
}
