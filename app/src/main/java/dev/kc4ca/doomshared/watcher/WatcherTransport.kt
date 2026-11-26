package dev.kc4ca.doomshared.watcher

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import dev.kc4ca.doomshared.BuildConfig
import dev.kc4ca.doomshared.mode.CaptureMode
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated privileged shell transport for [ShareWatcherService].
 *
 * - [RootWatcherTransport]: strictly uses `su 0`, never touches Shizuku.
 * - [ShizukuWatcherTransport]: strictly uses Shizuku UserService Binder IPC,
 *   never invokes `su`.
 */
interface WatcherTransport {
    val mode: CaptureMode
    fun start(
        onLine: (String) -> Unit,
        onStateChanged: (connected: Boolean, uid: Int, detail: String?) -> Unit,
    )
    fun dumpActivityPermissions(): String
    fun grantManageMedia(packageName: String): Boolean
    fun stop()
}

/** Root-only transport (`su 0`). Zero Shizuku API calls. */
class RootWatcherTransport : WatcherTransport {
    override val mode: CaptureMode = CaptureMode.ROOT

    private val running = AtomicBoolean(false)
    @Volatile private var streamProcess: java.lang.Process? = null
    @Volatile private var workerThread: Thread? = null

    override fun start(
        onLine: (String) -> Unit,
        onStateChanged: (connected: Boolean, uid: Int, detail: String?) -> Unit,
    ) {
        stop()
        running.set(true)

        val thread = Thread({
            var backoffMs = 1_500L
            while (running.get()) {
                if (!verifyRoot()) {
                    onStateChanged(false, -1, "root_denied")
                    sleepInterruptibly(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                    continue
                }

                backoffMs = 1_500L
                try {
                    val proc = ProcessBuilder(
                        "su", "0", "logcat", "-b", "events", "-T", "1",
                        "wm_create_activity:I",
                        "wm_new_intent:I",
                        "wm_finish_activity:I",
                        "sysui_multi_action:I",
                        "*:S",
                    ).redirectErrorStream(true).start()
                    streamProcess = proc
                    onStateChanged(true, 0, "root_connected")
                    Log.i(TAG, "[ROOT] events logcat stream started")

                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (running.get()) {
                            val line = reader.readLine() ?: break
                            onLine(line)
                        }
                    }
                    val exit = runCatching { proc.waitFor() }.getOrDefault(-1)
                    Log.w(TAG, "[ROOT] events logcat stream ended (exit=$exit)")
                } catch (t: Throwable) {
                    Log.w(TAG, "[ROOT] stream error: ${t.message}")
                } finally {
                    runCatching { streamProcess?.destroy() }
                    streamProcess = null
                }

                if (running.get()) {
                    onStateChanged(false, -1, "reconnecting")
                    sleepInterruptibly(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                }
            }
        }, "doomshared-root-watcher").apply { isDaemon = true }

        workerThread = thread
        thread.start()
    }

    override fun dumpActivityPermissions(): String = runCatching {
        val proc = ProcessBuilder("su", "0", "dumpsys", "activity", "permissions")
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        out
    }.getOrDefault("")

    override fun grantManageMedia(packageName: String): Boolean {
        if (!PKG_REGEX.matches(packageName)) return false
        return runCatching {
            val proc = ProcessBuilder("su", "0", "appops", "set", packageName, "MANAGE_MEDIA", "allow")
                .redirectErrorStream(true)
                .start()
            proc.inputStream.bufferedReader().readText()
            proc.waitFor() == 0
        }.getOrDefault(false)
    }

    override fun stop() {
        running.set(false)
        runCatching { streamProcess?.destroy() }
        streamProcess = null
        workerThread?.interrupt()
        workerThread = null
    }

    private fun verifyRoot(): Boolean = runCatching {
        val proc = ProcessBuilder("su", "0", "id")
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        out.contains("uid=0")
    }.getOrDefault(false)

    private fun sleepInterruptibly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // Stop requested.
        }
    }

    private companion object {
        const val TAG = "Doomshared.RootTr"
        val PKG_REGEX = Regex("""^[a-zA-Z0-9._]+$""")
    }
}

/** Shizuku-only transport (`Shizuku.bindUserService`). Zero `su` calls. */
class ShizukuWatcherTransport(private val context: Context) : WatcherTransport {
    override val mode: CaptureMode = CaptureMode.SHIZUKU

    private val running = AtomicBoolean(false)
    @Volatile private var remote: IPrivilegedShellService? = null
    @Volatile private var bound = false
    @Volatile private var lineHandler: ((String) -> Unit)? = null
    @Volatile private var stateHandler: ((Boolean, Int, String?) -> Unit)? = null

    private val serviceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_watcher")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val logCallback = object : ILogLineCallback.Stub() {
        override fun onLogLine(line: String?) {
            if (!running.get() || line == null) return
            lineHandler?.invoke(line)
        }

        override fun onStreamClosed(reason: String?) {
            Log.w(TAG, "[SHIZUKU] remote stream closed: $reason")
            if (running.get()) {
                stateHandler?.invoke(false, -1, reason ?: "stream_closed")
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (!running.get()) return
            if (binder == null || !binder.pingBinder()) {
                stateHandler?.invoke(false, -1, "invalid_binder")
                return
            }
            val svc = IPrivilegedShellService.Stub.asInterface(binder)
            remote = svc
            val uid = runCatching { svc.uid }.getOrDefault(-1)
            Log.i(TAG, "[SHIZUKU] UserService connected (uid=$uid)")
            runCatching {
                svc.startEventsStream(logCallback)
                stateHandler?.invoke(true, uid, "shizuku_connected")
            }.onFailure {
                Log.w(TAG, "[SHIZUKU] failed to start stream: ${it.message}")
                stateHandler?.invoke(false, -1, it.message)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "[SHIZUKU] UserService disconnected")
            remote = null
            bound = false
            if (running.get()) {
                stateHandler?.invoke(false, -1, "disconnected")
            }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        if (running.get()) tryBind()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "[SHIZUKU] binder dead")
        remote = null
        bound = false
        if (running.get()) {
            stateHandler?.invoke(false, -1, "shizuku_dead")
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (running.get() && grantResult == PackageManager.PERMISSION_GRANTED) {
            tryBind()
        } else if (running.get()) {
            stateHandler?.invoke(false, -1, "permission_denied")
        }
    }

    override fun start(
        onLine: (String) -> Unit,
        onStateChanged: (connected: Boolean, uid: Int, detail: String?) -> Unit,
    ) {
        stop()
        running.set(true)
        lineHandler = onLine
        stateHandler = onStateChanged

        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        }

        tryBind()
    }

    private fun tryBind() {
        if (!running.get() || bound) return
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            stateHandler?.invoke(false, -1, "shizuku_not_running")
            return
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            stateHandler?.invoke(false, -1, "shizuku_too_old")
            return
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            stateHandler?.invoke(false, -1, "permission_required")
            return
        }
        runCatching {
            bound = true
            Shizuku.bindUserService(serviceArgs, connection)
        }.onFailure {
            bound = false
            Log.w(TAG, "[SHIZUKU] bindUserService failed: ${it.message}")
            stateHandler?.invoke(false, -1, it.message)
        }
    }

    override fun dumpActivityPermissions(): String = runCatching {
        remote?.dumpActivityPermissions().orEmpty()
    }.getOrDefault("")

    override fun grantManageMedia(packageName: String): Boolean = runCatching {
        remote?.grantManageMedia(packageName) == true
    }.getOrDefault(false)

    override fun stop() {
        running.set(false)
        runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
        runCatching { remote?.stopEventsStream() }
        runCatching { remote?.destroy() }
        if (bound) {
            runCatching { Shizuku.unbindUserService(serviceArgs, connection, true) }
        }
        remote = null
        bound = false
        lineHandler = null
        stateHandler = null
    }

    private companion object {
        const val TAG = "Doomshared.ShizukuTr"
    }
}
