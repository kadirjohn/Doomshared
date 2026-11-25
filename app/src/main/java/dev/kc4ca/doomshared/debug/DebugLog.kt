package dev.kc4ca.doomshared.debug

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owner-requested capture-time debug log: when a screenshot share session
 * starts, the app tails its own logcat into a file for a short window
 * (~30s by default), so force-closes and odd hooks around the share are
 * inspectable afterwards. Crash stacks (uncaught exceptions in THIS
 * process) land in the same file.
 *
 * Files live under filesDir/debug/ (app data). The newest session stays
 * put; older ones are pruned to a small cap. A copy can be exported to the
 * Downloads folder on the owner's request from settings.
 */
object DebugLog {

    private const val TAG = "Doomshared.Debug"
    private const val DIR = "debug"
    private const val MAX_FILES = 12
    private const val DEFAULT_WINDOW_MS = 30_000L
    private const val LOGCAT_LINES = 3000

    private val handler = Handler(Looper.getMainLooper())
    private var windowRunnable: Runnable? = null

    data class Session(
        val sessionId: String,
        val file: File,
        val startedAt: Long,
    ) : java.io.Serializable

    /** Begin/refresh the capture window for a share session. */
    fun beginSession(context: Context, sessionId: String, windowMs: Long = DEFAULT_WINDOW_MS) {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        pruneOld(dir)

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "share-$stamp-$sessionId.log")
        file.writeText("Doomshared debug log — session $sessionId — ${Date()}\n\n")
        activeFileRef = file

        // Tail our own process logcat into the file ON A WORKER; this
        // captures module-side forwarded events, deletion, and any crash
        // that follows during the window.
        Thread {
            tailLogcat(file)
        }.apply { isDaemon = true }.start()

        // Crash capture for the app process lands in the same file.
        CrashCatcher.install(file)

        scheduleEnd(windowMs)
        Log.i(TAG, "debug session started: ${file.name}")
    }

    private fun tailLogcat(file: File, appendMarker: Boolean = false) {
        if (appendMarker) file.appendText("\n--- window end dump ---\n")
        runCatching {
            val p = ProcessBuilder("logcat", "-d", "-t", "$LOGCAT_LINES")
                .redirectErrorStream(false)
                .start()
            val filtered = p.inputStream.bufferedReader().readLines()
                .filter {
                    it.contains("Doomshared", ignoreCase = true) ||
                        it.contains("FATAL EXCEPTION", ignoreCase = true) ||
                        it.contains("AndroidRuntime", ignoreCase = true) ||
                        it.contains("ChoosERActivity", ignoreCase = true) ||
                        it.contains("Force finishing", ignoreCase = true)
                }
            val keep = filtered.takeLast(LOGCAT_LINES)
            if (keep.isNotEmpty()) {
                file.appendText(keep.joinToString("\n") + "\n")
            }
            p.waitFor()
        }.onFailure {
            // Root not required for `logcat -d` here (no -b events); failures
            // (e.g. restricted shell) are logged but never break the share.
            runCatching { file.appendText("logcat tail failed: ${it.message}\n") }
            Log.w(TAG, "logcat tail failed: ${it.message}")
        }
    }

    private fun scheduleEnd(windowMs: Long) {
        windowRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            // Second dump at window end: catches everything that happened
            // DURING the share (deletion result, chooser, any crash after).
            activeFileRef?.let { f ->
                Thread { tailLogcat(f, appendMarker = true) }
                    .apply { isDaemon = true }.start()
            }
            Log.i(TAG, "debug window ended")
            windowRunnable = null
        }
        windowRunnable = r
        handler.postDelayed(r, windowMs)
    }

    @Volatile private var activeFileRef: File? = null

    /** List saved debug logs, newest first. */
    fun savedLogs(context: Context): List<File> {
        val dir = File(context.filesDir, DIR)
        return dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    /**
     * One-tap export: hand the file to the system share sheet via our
     * FileProvider — save to Downloads or send it straight to a chat.
     * (Writing public Downloads directly is restricted for apps targeting
     * 29+; the share intent is the clean path.)
     */
    fun shareFile(context: Context, file: File, mime: String = "text/plain"): Boolean =
        runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.shareprovider",
                file,
            )
            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mime
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                android.content.Intent.createChooser(send, file.name).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            Log.i(TAG, "shared ${file.name}")
            true
        }.getOrDefault(false)

    /** Legacy single-file export (kept for the settings summary row). */
    fun export(context: Context, file: File): Boolean = shareFile(context, file)

    /** Delete one saved log (or all when [file] is null). */
    fun delete(context: Context, file: File?) {
        if (file != null) file.delete() else File(context.filesDir, DIR).deleteRecursively()
    }

    /**
     * Zip the selected logs into cache and return the zip file (settings
     * page shares it through the system sheet). Returns null on failure.
     */
    fun zipSelected(context: Context, files: List<File>): File? = runCatching {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val zip = File(context.cacheDir, "doomshared-logs-$stamp.zip")
        java.util.zip.ZipOutputStream(zip.outputStream().buffered()).use { zos ->
            files.forEach { f ->
                zos.putNextEntry(java.util.zip.ZipEntry(f.name))
                f.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        zip
    }.getOrNull()

    private fun pruneOld(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        if (files.size > MAX_FILES) {
            files.sortedBy { it.lastModified() }
                .take(files.size - MAX_FILES)
                .forEach { it.delete() }
        }
    }
}

/**
 * Uncaught-exception capture: writes the crashing thread's stack into the
 * active debug file before rethrowing to the previous handler (so the
 * system still shows the force-close / produces its own tombstone).
 */
object CrashCatcher {
    @Volatile private var installed = false
    @Volatile private var activeFile: java.io.File? = null

    fun install(file: java.io.File) {
        if (!installed) {
            installed = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                runCatching {
                    activeFile?.appendText(
                        "\n!!! FATAL ${Date()}\nthread=${t.name}\n" +
                            e.stackTraceToString() + "\n",
                    )
                }
                previous?.uncaughtException(t, e)
            }
        }
        activeFile = file
    }
}
