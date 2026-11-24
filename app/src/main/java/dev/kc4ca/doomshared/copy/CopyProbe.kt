package dev.kc4ca.doomshared.copy

import android.content.Context
import java.io.File

/**
 * Read-only probe: does the app-private temp copy for a session exist and is
 * it readable? Auto mode requires BOTH conditions before requesting deletion —
 * the copy is the receiver's continued-access guarantee.
 */
object CopyProbe {

    fun existsFor(context: Context, sessionId: String): Boolean {
        val dir = File(context.cacheDir, "share")
        if (!dir.isDirectory) return false
        // Copy files are named "<sessionId>.<ext>" — any extension matches.
        return dir.listFiles()?.any { f ->
            f.name.substringBeforeLast('.') == sessionId && f.canRead() && f.length() > 0
        } ?: false
    }
}
