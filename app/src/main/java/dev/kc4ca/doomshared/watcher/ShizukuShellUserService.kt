package dev.kc4ca.doomshared.watcher

import android.os.Process
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running in Shizuku's process (UID 2000 ADB
 * on rootless devices, or UID 0 when Shizuku is started via root).
 *
 * Strictly zero `su` invocation — relies solely on the UID granted by Shizuku.
 */
@Keep
class ShizukuShellUserService @Keep constructor() : IPrivilegedShellService.Stub() {

    private val streaming = AtomicBoolean(false)
    @Volatile private var logcatProcess: java.lang.Process? = null
    @Volatile private var readerThread: Thread? = null

    override fun startEventsStream(callback: ILogLineCallback?) {
        stopEventsStream()
        callback ?: return
        streaming.set(true)

        val thread = Thread({
            var closeReason = "stopped"
            try {
                val proc = ProcessBuilder(
                    "logcat", "-b", "events", "-T", "1",
                    "wm_create_activity:I",
                    "wm_new_intent:I",
                    "wm_finish_activity:I",
                    "sysui_multi_action:I",
                    "*:S",
                ).redirectErrorStream(true).start()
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
                logcatProcess?.destroy()
                logcatProcess = null
                runCatching { callback.onStreamClosed(closeReason) }
            }
        }, "doomshared-shizuku-logcat").apply { isDaemon = true }

        readerThread = thread
        thread.start()
    }

    override fun stopEventsStream() {
        streaming.set(false)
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
        stopEventsStream()
        Thread {
            runCatching { Thread.sleep(50) }
            exitProcess(0)
        }.apply { isDaemon = true }.start()
    }

    private companion object {
        val PKG_REGEX = Regex("""^[a-zA-Z0-9._]+$""")
    }
}
