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
 * Directory layout: cacheDir/share/<sessionId>.<ext|mp4>
 */
class ShareCopyManager(private val context: Context) {

    val shareDir: File get() = File(context.cacheDir, "share").apply { mkdirs() }

    data class CopyResult(
        val file: File,
        /** content URI served through our FileProvider. */
        val uri: Uri,
        val mime: String,
        val sizeBytes: Long,
        val sha256: String,
    )

    /**
     * Copy source into app-private storage. Returns null on ANY failure
     * (unreadable, no space, IO) — caller falls back to sharing the original.
     */
    fun prepare(sessionId: String, source: MediaIdentity): CopyResult? {
        val ext = when {
            source.mimeType.startsWith("image/") -> if (source.mimeType == "image/png") "png" else "jpg"
            source.mimeType == "video/mp4" -> "mp4"
            else -> "bin"
        }
        val target = File(shareDir, "$sessionId.$ext")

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
        CleanupScheduler.scheduleCopyCleanup(context, sessionId, keepMs)
    }

    /**
     * Whether a finished copy for this session exists on disk (used as the
     * auto-delete precondition: deleting the source while the receiver may
     * still stream the original uri would break the share).
     */
    fun copyExists(sessionId: String): Boolean =
        shareDir.listFiles()?.any { it.isFile && it.name.startsWith("$sessionId.") } == true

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
