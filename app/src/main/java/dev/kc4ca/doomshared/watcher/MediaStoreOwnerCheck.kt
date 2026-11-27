package dev.kc4ca.doomshared.watcher

import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/**
 * Shared MediaStore ownership check used when `sysui_multi_action` caller
 * metadata hasn't landed yet (very fast tap or OEM ROM).
 */
internal object MediaStoreOwnerCheck {

    fun isSystemUiOwnedMedia(context: Context, uriString: String): Boolean = runCatching {
        val uri = Uri.parse(uriString)
        context.contentResolver.query(
            uri,
            arrayOf(
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DATE_ADDED,
            ),
            null, null, null,
        )?.use { c ->
            if (!c.moveToFirst()) return@use false
            val owner = c.getString(0)
            if (owner == ShareStreamTracker.SYSTEMUI_PACKAGE) return@use true
            if (owner.isNullOrBlank()) {
                val relPath = c.getString(1).orEmpty().lowercase()
                val dateAddedSec = c.getLong(2)
                val ageSec = (System.currentTimeMillis() / 1000L) - dateAddedSec
                val isCaptureDir = relPath.contains("screenshot") || relPath.contains("screenrecord")
                return@use isCaptureDir && ageSec in -5..120
            }
            false
        } ?: false
    }.getOrDefault(false)
}
