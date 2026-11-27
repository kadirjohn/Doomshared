package dev.kc4ca.doomshared.watcher

import android.os.Process
import androidx.annotation.Keep
import dev.kc4ca.doomshared.util.Broadcasts
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running in Shizuku's process (UID 2000 ADB
 * on rootless devices, or UID 0 when Shizuku is started via root).
 *
 * Supports two isolated modes:
 * 1. **Daemon mode (`startDaemonWatcher`)**: Runs [EventsLogParser] +
 *    [ShareStreamTracker] right inside Shizuku's independent process (never
 *    frozen by Android, ZERO Foreground Service / ZERO ongoing notification)
 *    and wakes Doomshared via authenticated `am broadcast` only when a share
 *    resolves.
 * 2. **Stream mode (`startEventsStream`)**: Streams raw event lines back over
 *    AIDL to [ShareWatcherService] (fallback FGS mode).
 *
 * Strictly zero `su` invocation — relies solely on the UID granted by Shizuku.
 */
@Keep
class ShizukuShellUserService @Keep constructor() : IPrivilegedShellService.Stub() {

    private val streaming = AtomicBoolean(false)
    private val daemonActive = AtomicBoolean(false)
    @Volatile private var logcatProcess: java.lang.Process? = null
    @Volatile private var readerThread: Thread? = null

    override fun startEventsStream(callback: ILogLineCallback?) {
        stopAllLoops()
        callback ?: return
        streaming.set(true)

        val thread = Thread({
            var closeReason = "stopped"
            try {
                val proc = spawnEventsLogcat()
                logcatProcess = proc

                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    while (streaming.get()) {
                        val line = reader.readLine() ?: break
                        try {
                            callback.onLogLine(line)
                        } catch (_: Throwable) {
                            closeReason = "callback_dead"
                            break
                        }
                    }
                }
                if (streaming.get()) {
                    closeReason = "eof(exit=${runCatching { proc.waitFor() }.getOrDefault(-1)})"
                }
            } catch (t: Throwable) {
                closeReason = "error:${t.message ?: t.javaClass.simpleName}"
            } finally {
                streaming.set(false)
                runCatching { logcatProcess?.destroy() }
                logcatProcess = null
                runCatching { callback.onStreamClosed(closeReason) }
            }
        }, "doomshared-shizuku-logcat").apply { isDaemon = true }

        readerThread = thread
        thread.start()
    }

    override fun stopEventsStream() {
        streaming.set(false)
        if (!daemonActive.get()) {
            killReader()
        }
    }

    override fun startDaemonWatcher(appPackage: String?, secretToken: String?) {
        val pkg = appPackage?.takeIf { PKG_REGEX.matches(it) } ?: return
        val token = secretToken?.takeIf { it.isNotBlank() && it.length <= 128 } ?: return

        stopAllLoops()
        daemonActive.set(true)

        val tracker = ShareStreamTracker(
            snapshotGrants = { UriPermissionsParser.parse(dumpActivityPermissions()) },
            // When sysui_multi_action didn't identify the caller yet, let the
            // app process verify MediaStore owner_package_name upon wake-up.
            isSystemUiOwnedMedia = { true },
            onShareResolved = { resolved ->
                notifyAppDaemonShare(pkg, token, resolved)
            },
        )

        val thread = Thread({
            var backoffMs = 1_500L
            while (daemonActive.get()) {
                try {
                    val proc = spawnEventsLogcat()
                    logcatProcess = proc
                    backoffMs = 1_500L

                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (daemonActive.get()) {
                            val line = reader.readLine() ?: break
                            val event = EventsLogParser.parseLine(line) ?: continue
                            runCatching { tracker.onEvent(event) }
                        }
                    }
                    runCatching { proc.waitFor() }
                } catch (_: Throwable) {
                    // Retry below if daemon is still active.
                } finally {
                    runCatching { logcatProcess?.destroy() }
                    logcatProcess = null
                }

                if (daemonActive.get()) {
                    try {
                        Thread.sleep(backoffMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                    backoffMs = (backoffMs * 2).coerceAtMost(10_000L)
                }
            }
        }, "doomshared-shizuku-daemon").apply { isDaemon = true }

        readerThread = thread
        thread.start()
    }

    override fun stopDaemonWatcher() {
        daemonActive.set(false)
        if (!streaming.get()) {
            killReader()
        }
    }

    override fun isDaemonRunning(): Boolean = daemonActive.get()

    private fun notifyAppDaemonShare(
        appPackage: String,
        secretToken: String,
        resolved: ShareStreamTracker.ResolvedShare,
    ) {
        runCatching {
            val proc = ProcessBuilder(
                "am", "broadcast",
                "-a", Broadcasts.ACTION_WATCHER_SHARE_RESOLVED,
                "-n", "$appPackage/dev.kc4ca.doomshared.watcher.WatcherEventReceiver",
                "--include-stopped-packages",
                "--es", Broadcasts.EXTRA_SESSION_ID, resolved.sessionId,
                "--es", Broadcasts.EXTRA_SOURCE_URI, resolved.uri,
                "--es", Broadcasts.EXTRA_MIME, resolved.mimeType,
                "--ez", Broadcasts.EXTRA_IS_VIDEO, resolved.isVideo.toString(),
                "--es", Broadcasts.EXTRA_TARGET_PKG, resolved.targetPackage,
                "--ez", Broadcasts.EXTRA_VERIFY_OWNER, (!resolved.callerVerified).toString(),
                "--es", Broadcasts.EXTRA_WATCHER_TOKEN, secretToken,
            ).redirectErrorStream(true).start()
            proc.inputStream.bufferedReader().readText()
            proc.waitFor()
        }
    }

    private fun spawnEventsLogcat(): java.lang.Process = ProcessBuilder(
        "logcat", "-b", "events", "-T", "1",
        "wm_create_activity:I",
        "wm_new_intent:I",
        "wm_finish_activity:I",
        "sysui_multi_action:I",
        "*:S",
    ).redirectErrorStream(true).start()

    private fun stopAllLoops() {
        streaming.set(false)
        daemonActive.set(false)
        killReader()
    }

    private fun killReader() {
        runCatching { logcatProcess?.destroy() }
        logcatProcess = null
        readerThread?.interrupt()
        readerThread = null
    }

    override fun dumpActivityPermissions(): String = runCatching {
        val proc = ProcessBuilder("dumpsys", "activity", "permissions")
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        out
    }.getOrDefault("")

    override fun grantManageMedia(packageName: String?): Boolean {
        val pkg = packageName?.takeIf { PKG_REGEX.matches(it) } ?: return false
        return runCatching {
            val proc = ProcessBuilder("appops", "set", pkg, "MANAGE_MEDIA", "allow")
                .redirectErrorStream(true)
                .start()
            proc.inputStream.bufferedReader().readText()
            proc.waitFor() == 0
        }.getOrDefault(false)
    }

    override fun getUid(): Int = Process.myUid()

    override fun destroy() {
        stopAllLoops()
        Thread {
            runCatching { Thread.sleep(50) }
            exitProcess(0)
        }.apply { isDaemon = true }.start()
    }

    private companion object {
        val PKG_REGEX = Regex("""^[a-zA-Z0-9._]+$""")
    }
}
