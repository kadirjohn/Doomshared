package dev.kc4ca.doomshared.copy

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.kc4ca.doomshared.cleanup.CleanupScheduler
import dev.kc4ca.doomshared.session.MediaIdentity
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Prepares and owns the app-private temp share copy.
 *
 * The copy is the safety net: the receiver keeps reading OUR file while the
 * gallery source can be permanently deleted. Copy failure ⇒ plain share flow,
 * source preserved — never a broken share.
 *
 * Directory layout (redesign B3): cacheDir/share/<sessionId>/<DISPLAY_NAME> —
 * the target app sees the real capture name ("Screenshot_….png"), not a UUID.
 */
class ShareCopyManager(private val context: Context) {

    val shareDir: File get() = File(context.cacheDir, "share").apply { mkdirs() }

    /** Per-session copy directory (B3): cacheDir/share/<sessionId>. */
    fun sessionDir(sessionId: String): File = File(shareDir, sessionId).apply { mkdirs() }

    data class CopyResult(
        val file: File,
        /** content URI served through our FileProvider. */
        val uri: Uri,
        val mime: String,
        val sizeBytes: Long,
        val sha256: String,
    )

    /**
     * The MediaStore display name of the source capture (B3). Falls back to
     * a synthetic name when the column is unreadable — a share must never
     * break over cosmetics.
     */
    fun displayName(source: MediaIdentity): String = runCatching {
        context.contentResolver.query(
            source.uri, arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0) ?: fallbackName(source) else fallbackName(source)
        } ?: fallbackName(source)
    }.getOrDefault(fallbackName(source))

    private fun fallbackName(source: MediaIdentity): String {
        val ext = when {
            source.mimeType == "image/png" -> "png"
            source.mimeType.startsWith("image/") -> "jpg"
            source.mimeType == "video/mp4" -> "mp4"
            else -> "bin"
        }
        return "Doomshared.${ext}"
    }

    /** Sanitize for a single path segment (no separators, no ".."). */
    private fun safeName(raw: String): String {
        val cleaned = raw.replace('/', '_').replace('\\', '_').trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "Doomshared" else cleaned
    }

    /**
     * Copy source into app-private storage. Returns null on ANY failure
     * (unreadable, no space, IO) — caller falls back to sharing the original.
     */
    fun prepare(sessionId: String, source: MediaIdentity): CopyResult? {
        val dir = sessionDir(sessionId)
        val target = File(dir, safeName(displayName(source)))

        return try {
            val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(
                source.uri, "r",
            ) ?: return null.also { Log.w(TAG, "openFileDescriptor returned null for ${source.uri}") }

            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L

            pfd.use { fd ->
                FileInputStream(fd.fileDescriptor).use { input ->
                    FileOutputStream(target).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                            copied += n
                            if (copied > MAX_COPY_BYTES) {
                                throw FileTooLarge()
                            }
                        }
                    }
                }
            }

            // Free-space guard: keep a headroom for system operation.
            val statFs = android.os.StatFs(context.cacheDir.path)
            if (statFs.availableBytes < MIN_FREE_AFTER_BYTES) {
                // We already copied; we're below headroom → roll back (be strict).
                throw LowSpace()
            }

            val shareUri = FileProviderUri.forFile(context, target)

            // Verify readability of the copy before declaring it usable.
            if (!verifyReadable(target, digest.digest())) {
                target.delete()
                return null
            }

            Log.i(TAG, "copy ready $sessionId: $copied bytes")
            CopyResult(
                file = target,
                uri = shareUri,
                mime = source.mimeType,
                sizeBytes = copied,
                sha256 = digest.digest().joinToString("") { "%02x".format(it) },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "copy failed for $sessionId: ${t.message}")
            target.delete()
            null
        }
    }

    private fun verifyReadable(file: File, expectedDigest: ByteArray): Boolean {
        val d = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                d.update(buf, 0, n)
            }
        }
        return d.digest().contentEquals(expectedDigest)
    }

    /** Schedule cleanup of a copy once the receiver no longer needs it. */
    fun scheduleCleanup(sessionId: String, keepMs: Long) {
        CleanupScheduler.scheduleCopyCleanup(context, sessionId, keepMs, copyUriFor(sessionId)?.toString())
    }

    /**
     * Whether a finished copy for this session exists on disk (used as the
     * auto-delete precondition: deleting the source while the receiver may
     * still stream the original uri would break the share).
     * Directory layout (B3): cacheDir/share/<sessionId>/<name>.
     */
    fun copyExists(sessionId: String): Boolean =
        File(shareDir, sessionId).listFiles()?.any { it.isFile } == true

    /** The served copy URI for a session, if prepared (B4). */
    fun copyUriFor(sessionId: String): Uri? {
        val f = File(shareDir, sessionId).listFiles()?.firstOrNull { it.isFile } ?: return null
        return runCatching { FileProviderUri.forFile(context, f) }.getOrNull()
    }

    private class FileTooLarge : Exception("copy exceeds MAX_COPY_BYTES")
    private class LowSpace : Exception("low free space after copy")

    companion object {
        private const val TAG = "Doomshared.Copy"
        private const val MAX_COPY_BYTES = 4L * 1024 * 1024 * 1024 // 4 GiB safety cap
        private const val MIN_FREE_AFTER_BYTES = 256L * 1024 * 1024 // 256 MiB headroom
    }
}

/** Tiny helper so CopyManager doesn't need the FileProvider class imported at top level. */
internal object FileProviderUri {
    fun forFile(context: Context, file: File): Uri =
        androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.shareprovider",
            file,
        )
}
